package com.epod.podcasts.data.sync

import com.epod.podcasts.api.AuthStore
import com.epod.podcasts.api.EpisodePlayingStatus
import com.epod.podcasts.api.PocketCastsApi
import com.epod.podcasts.api.UpNextChangeEpisodeDto
import com.epod.podcasts.data.db.DownloadStatus
import com.epod.podcasts.data.db.FeedEpisodeEntity
import com.epod.podcasts.data.db.OutboxActionType
import com.epod.podcasts.data.db.PodcastLocalStore
import com.epod.podcasts.data.db.QueueCandidate
import com.epod.podcasts.data.db.QueuedEpisodeEntity
import com.epod.podcasts.data.db.SyncOutboxEntity
import com.epod.podcasts.data.db.toQueueCandidate
import com.epod.podcasts.data.media.EpisodeDownloadController
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/**
 * Owns local queue placement, drag/step reordering (`UP_NEXT_REPLACE` coalescing),
 * mark played/unplayed, Up Next removal, and playback progress persistence transactions.
 *
 * Lock ordering invariant: acquires only [localMutationMutex] (and calls [detailCache],
 * which may acquire `podcastDetailCacheLock` underneath). Never acquires `syncMutex`.
 */
internal class PodcastQueueMutationDelegate(
    private val api: PocketCastsApi,
    private val authStore: AuthStore,
    private val localStore: PodcastLocalStore,
    private val downloadController: EpisodeDownloadController,
    private val ioDispatcher: CoroutineDispatcher,
    private val clockMs: () -> Long,
    private val localMutationMutex: Mutex,
    private val playbackBridgeProvider: () -> PlaybackSyncBridge?,
    private val currentSessionEpoch: () -> Long,
    private val isSessionValidForMutation: (expectedEpoch: Long, expectedSessionUuid: String?) -> Boolean,
    private val abortIfSessionInvalidated: suspend (expectedEpoch: Long, expectedSessionUuid: String?) -> Boolean,
    private val recordLocalInteraction: (timestampMs: Long) -> Unit,
    private val awaitingResumeReconcileUuidProvider: () -> String?,
    private val recentlyReplayedAtMs: ConcurrentHashMap<String, Long>,
    private val recentlyCompletedAtMs: ConcurrentHashMap<String, Pair<Long, Long>>,
    private val incrementLocalMutationVersion: () -> Unit,
    private val detailCache: PodcastDetailCacheDelegate,
    private val patchFeedBackfillPlaybackState: (
        episodeUuid: String,
        playedUpToMs: Long,
        playingStatus: Int,
        durationSec: Long,
        expectedSessionEpoch: Long,
        expectedSessionUuid: String,
    ) -> Unit,
    private val pruneOrphanedCaches: suspend (
        activeQueue: List<QueuedEpisodeEntity>,
        expectedEpoch: Long,
        expectedSessionUuid: String?,
    ) -> Unit,
    private val triggerSyncAsync: (silent: Boolean, forceFeed: Boolean) -> Unit,
    private val flushProgressOutboxAsync: () -> Unit,
) {
    private enum class QueuePlacement { PLAY_NOW, PLAY_NEXT, PLAY_LAST }

    private data class QueueMutationOutcome(
        val indexedQueue: List<QueuedEpisodeEntity>,
        val activeChange: Triple<QueuedEpisodeEntity?, Boolean, Long?>?,
        val flushOutgoingOnActiveChange: Boolean = true,
        val triggerSync: Boolean = true,
        val reconcileDownloads: Boolean = true,
    )

    private data class QueuedMarkPlayedOutcome(
        val wasIndexZero: Boolean,
        val nextNowPlaying: QueuedEpisodeEntity?,
        val remainingQueue: List<QueuedEpisodeEntity>,
    )

    fun resolveQueuedTarget(
        candidate: QueueCandidate,
        existingQueued: QueuedEpisodeEntity?,
        storedFeed: FeedEpisodeEntity?,
        resetCompleted: Boolean,
        nowMs: Long,
    ): QueuedEpisodeEntity {
        val rawStatus = existingQueued?.playingStatus ?: storedFeed?.playingStatus ?: candidate.playingStatus
        val rawPlayedUpToMs = existingQueued?.playedUpToMs ?: storedFeed?.playedUpToMs ?: candidate.playedUpToMs
        val rawDurationSec = existingQueued?.durationSec?.takeIf { it > 0L }
            ?: storedFeed?.durationSec?.takeIf { it > 0L }
            ?: candidate.durationSec
        val isCompleted = rawStatus == EpisodePlayingStatus.COMPLETED.code
        val shouldReset = resetCompleted && isCompleted
        return QueuedEpisodeEntity(
            uuid = candidate.uuid,
            queuePosition = existingQueued?.queuePosition ?: 0,
            podcastUuid = existingQueued?.podcastUuid?.takeIf { it.isNotBlank() }
                ?: storedFeed?.podcastUuid?.takeIf { it.isNotBlank() }
                ?: candidate.podcastUuid,
            podcastTitle = existingQueued?.podcastTitle?.takeIf { it.isNotBlank() }
                ?: storedFeed?.podcastTitle?.takeIf { it.isNotBlank() }
                ?: candidate.podcastTitle,
            title = existingQueued?.title?.takeIf { it.isNotBlank() }
                ?: storedFeed?.title?.takeIf { it.isNotBlank() }
                ?: candidate.title,
            enclosureUrl = existingQueued?.enclosureUrl?.takeIf { it.isNotBlank() }
                ?: storedFeed?.enclosureUrl?.takeIf { it.isNotBlank() }
                ?: candidate.enclosureUrl,
            publishedIso = existingQueued?.publishedIso?.takeIf { it.isNotBlank() }
                ?: storedFeed?.publishedIso?.takeIf { it.isNotBlank() }
                ?: candidate.publishedIso,
            durationSec = rawDurationSec,
            playedUpToMs = if (shouldReset) 0L else rawPlayedUpToMs,
            playingStatus = if (shouldReset) EpisodePlayingStatus.NOT_PLAYED.code else rawStatus,
            localModifiedAtMs = if (shouldReset) nowMs else (existingQueued?.localModifiedAtMs ?: 0L),
            downloadStatus = existingQueued?.downloadStatus ?: DownloadStatus.PENDING,
            downloadProgressPct = existingQueued?.downloadProgressPct ?: 0,
            localAudioPath = existingQueued?.localAudioPath,
            artworkUrl = existingQueued?.artworkUrl
                ?: storedFeed?.artworkUrl
                ?: candidate.artworkUrl
                ?: candidate.podcastUuid.takeIf { it.isNotBlank() }?.let { api.podcastArtworkUrl(it) },
        )
    }

    suspend fun playEpisode(uuid: String) {
        if (!authStore.isLoggedIn) return
        val candidate = localStore.getEpisode(uuid)?.toQueueCandidate() ?: return
        placeEpisode(candidate, QueuePlacement.PLAY_NOW, requireInQueue = true)
    }

    suspend fun playFeedEpisode(episode: FeedEpisodeEntity) {
        placeEpisode(episode.toQueueCandidate(), QueuePlacement.PLAY_NOW)
    }

    suspend fun playCandidateNow(
        candidate: QueueCandidate,
        startPositionMs: Long? = null,
    ): Boolean = placeEpisode(
        candidate = candidate,
        placement = QueuePlacement.PLAY_NOW,
        requireInQueue = false,
        startPositionMs = startPositionMs,
    )

    suspend fun playCandidateNext(candidate: QueueCandidate): Boolean =
        placeEpisode(candidate, QueuePlacement.PLAY_NEXT)

    suspend fun playCandidateLast(candidate: QueueCandidate): Boolean =
        placeEpisode(candidate, QueuePlacement.PLAY_LAST)

    suspend fun playNext(episode: QueuedEpisodeEntity): Boolean =
        placeEpisode(episode.toQueueCandidate(), QueuePlacement.PLAY_NEXT, requireInQueue = true)

    suspend fun playFeedEpisodeNext(episode: FeedEpisodeEntity): Boolean =
        placeEpisode(episode.toQueueCandidate(), QueuePlacement.PLAY_NEXT)

    suspend fun playLast(episode: QueuedEpisodeEntity): Boolean =
        placeEpisode(episode.toQueueCandidate(), QueuePlacement.PLAY_LAST, requireInQueue = true)

    suspend fun playFeedEpisodeLast(episode: FeedEpisodeEntity): Boolean =
        placeEpisode(episode.toQueueCandidate(), QueuePlacement.PLAY_LAST)

    suspend fun moveUpNextEpisodeBy(episodeUuid: String, delta: Int): Boolean {
        if (delta == 0 || episodeUuid.isBlank()) return false
        return commitUpNextReplaceAndSync { currentQueue ->
            if (currentQueue.size < 3) return@commitUpNextReplaceAndSync null
            val head = currentQueue[0]
            if (head.uuid == episodeUuid) return@commitUpNextReplaceAndSync null
            val tail = currentQueue.drop(1)
            val currentIdx = tail.indexOfFirst { it.uuid == episodeUuid }
            if (currentIdx < 0) return@commitUpNextReplaceAndSync null
            val targetIdx = (currentIdx + delta).coerceIn(0, tail.lastIndex)
            if (targetIdx == currentIdx) return@commitUpNextReplaceAndSync null

            val mutableTail = tail.toMutableList()
            val moved = mutableTail.removeAt(currentIdx)
            mutableTail.add(targetIdx, moved)
            (listOf(head) + mutableTail).mapIndexed { idx, ep ->
                ep.copy(queuePosition = idx)
            }
        }
    }

    suspend fun reorderUpNext(
        orderedTailUuids: List<String>,
        expectedHeadUuid: String? = null,
    ): Boolean = commitUpNextReplaceAndSync { currentQueue ->
        if (currentQueue.size < 2) return@commitUpNextReplaceAndSync null
        val head = currentQueue[0]
        if (expectedHeadUuid != null && head.uuid != expectedHeadUuid) {
            return@commitUpNextReplaceAndSync null
        }
        val liveTail = currentQueue.drop(1)
        if (orderedTailUuids.size != liveTail.size) return@commitUpNextReplaceAndSync null
        val liveTailByUuid = liveTail.associateBy { it.uuid }
        val orderedUnique = orderedTailUuids.toSet()
        if (orderedUnique.size != liveTail.size || orderedUnique != liveTailByUuid.keys) {
            return@commitUpNextReplaceAndSync null
        }
        if (orderedTailUuids == liveTail.map { it.uuid }) {
            return@commitUpNextReplaceAndSync null
        }

        val reorderedTail = orderedTailUuids.map { liveTailByUuid.getValue(it) }
        (listOf(head) + reorderedTail).mapIndexed { idx, ep ->
            ep.copy(queuePosition = idx)
        }
    }

    suspend fun markCandidatePlayed(
        candidate: QueueCandidate,
        autoPlayNext: Boolean = true,
    ): Boolean = withContext(ioDispatcher) {
        if (candidate.uuid.isBlank() || candidate.podcastUuid.isBlank()) return@withContext false
        val initialSession = authStore.currentSession
        if (!authStore.isLoggedIn || initialSession == null) return@withContext false
        val expectedEpoch = currentSessionEpoch()
        val expectedSessionUuid = initialSession.uuid

        var handledAsQueued = false
        val queuedResult = localMutationMutex.withLock {
            if (!isSessionValidForMutation(expectedEpoch, expectedSessionUuid)) {
                return@withLock null
            }
            val currentQueue = localStore.getQueue()
            val queuedMatch = currentQueue.firstOrNull { it.uuid == candidate.uuid }
            if (queuedMatch != null) {
                handledAsQueued = true
                markQueuedEpisodePlayedLocked(currentQueue, queuedMatch)
            } else {
                val now = clockMs()
                recordLocalInteraction(now)
                val storedFeed = localStore.getFeedEpisode(candidate.uuid)
                val effectiveDurationSec = (
                    storedFeed?.durationSec?.takeIf { it > 0L } ?: candidate.durationSec
                    ).coerceAtLeast(candidate.playedUpToMs / 1000L)
                recentlyReplayedAtMs.remove(candidate.uuid)
                recentlyCompletedAtMs[candidate.uuid] = now to effectiveDurationSec

                localStore.withTransaction {
                    replaceEpisodeStateOutboxLocked(
                        type = OutboxActionType.EPISODE_MARK_PLAYED,
                        episodeUuid = candidate.uuid,
                        podcastUuid = candidate.podcastUuid,
                        title = candidate.title,
                        enclosureUrl = candidate.enclosureUrl,
                        publishedIso = candidate.publishedIso,
                        playedUpToMs = effectiveDurationSec * 1000L,
                        durationSec = effectiveDurationSec,
                        playingStatus = EpisodePlayingStatus.COMPLETED.code,
                        clientModifiedMs = now,
                    )
                }
                detailCache.patchCachedPodcastDetailEpisode(
                    podcastUuid = candidate.podcastUuid,
                    episodeUuid = candidate.uuid,
                    playedUpToMs = effectiveDurationSec * 1000L,
                    playingStatus = EpisodePlayingStatus.COMPLETED.code,
                    durationSec = effectiveDurationSec,
                )
                detailCache.bumpDetailMutationVersion()
                incrementLocalMutationVersion()
                QueuedMarkPlayedOutcome(
                    wasIndexZero = false,
                    nextNowPlaying = null,
                    remainingQueue = currentQueue,
                )
            }
        } ?: return@withContext false

        if (abortIfSessionInvalidated(expectedEpoch, expectedSessionUuid)) {
            return@withContext false
        }
        if (handledAsQueued) {
            if (!finalizeQueuedEpisodeMarkedPlayed(
                    episodeUuid = candidate.uuid,
                    outcome = queuedResult,
                    autoPlayNext = autoPlayNext,
                    expectedEpoch = expectedEpoch,
                    expectedSessionUuid = expectedSessionUuid,
                )
            ) {
                return@withContext false
            }
        }
        triggerSyncAsync(false, false)
        true
    }

    suspend fun markCandidateUnplayed(candidate: QueueCandidate): Boolean = withContext(ioDispatcher) {
        if (candidate.uuid.isBlank() || candidate.podcastUuid.isBlank()) return@withContext false
        val initialSession = authStore.currentSession
        if (!authStore.isLoggedIn || initialSession == null) return@withContext false
        val expectedEpoch = currentSessionEpoch()
        val expectedSessionUuid = initialSession.uuid

        val isIndexZero = localMutationMutex.withLock {
            if (!isSessionValidForMutation(expectedEpoch, expectedSessionUuid)) {
                return@withLock null
            }
            val now = clockMs()
            recordLocalInteraction(now)
            recentlyReplayedAtMs[candidate.uuid] = now
            recentlyCompletedAtMs.remove(candidate.uuid)

            val currentQueue = localStore.getQueue()
            val existingQueued = currentQueue.firstOrNull { it.uuid == candidate.uuid }
            val indexZero = currentQueue.firstOrNull()?.uuid == candidate.uuid
            val storedFeed = localStore.getFeedEpisode(candidate.uuid)
            val durationSec = existingQueued?.durationSec?.takeIf { it > 0L }
                ?: storedFeed?.durationSec?.takeIf { it > 0L }
                ?: candidate.durationSec

            localStore.withTransaction {
                if (existingQueued != null) {
                    localStore.upsertEpisode(
                        existingQueued.copy(
                            playedUpToMs = 0L,
                            playingStatus = EpisodePlayingStatus.NOT_PLAYED.code,
                            localModifiedAtMs = now,
                        ),
                    )
                }
                replaceEpisodeStateOutboxLocked(
                    type = OutboxActionType.EPISODE_MARK_UNPLAYED,
                    episodeUuid = candidate.uuid,
                    podcastUuid = candidate.podcastUuid,
                    title = candidate.title,
                    enclosureUrl = candidate.enclosureUrl,
                    publishedIso = candidate.publishedIso,
                    playedUpToMs = 0L,
                    durationSec = durationSec,
                    playingStatus = EpisodePlayingStatus.NOT_PLAYED.code,
                    clientModifiedMs = now,
                )
            }
            detailCache.patchCachedPodcastDetailEpisode(
                podcastUuid = candidate.podcastUuid,
                episodeUuid = candidate.uuid,
                playedUpToMs = 0L,
                playingStatus = EpisodePlayingStatus.NOT_PLAYED.code,
                durationSec = durationSec,
            )
            detailCache.bumpDetailMutationVersion()
            incrementLocalMutationVersion()
            indexZero
        } ?: return@withContext false

        if (abortIfSessionInvalidated(expectedEpoch, expectedSessionUuid)) {
            return@withContext false
        }
        if (isIndexZero) {
            playbackBridgeProvider()?.onRemotePositionUpdated(
                episodeUuid = candidate.uuid,
                positionMs = 0L,
                forceWhilePlaying = true,
            )
            if (abortIfSessionInvalidated(expectedEpoch, expectedSessionUuid)) {
                return@withContext false
            }
        }
        triggerSyncAsync(false, false)
        true
    }

    suspend fun removeFromUpNext(episodeUuid: String): Boolean = withContext(ioDispatcher) {
        val initialSession = authStore.currentSession
        if (!authStore.isLoggedIn || initialSession == null) return@withContext false
        val expectedEpoch = currentSessionEpoch()
        val expectedSessionUuid = initialSession.uuid

        playbackBridgeProvider()?.flushActiveEpisodeProgress(onlyIfLoadedUuid = episodeUuid)

        val outcome = localMutationMutex.withLock {
            if (!isSessionValidForMutation(expectedEpoch, expectedSessionUuid)) {
                return@withLock null
            }
            val currentQueue = localStore.getQueue()
            val target = currentQueue.firstOrNull { it.uuid == episodeUuid } ?: return@withLock null
            recentlyReplayedAtMs.remove(episodeUuid)
            val wasFirst = currentQueue.firstOrNull()?.uuid == episodeUuid
            val remaining = currentQueue
                .filterNot { it.uuid == episodeUuid }
                .mapIndexed { idx, ep -> ep.copy(queuePosition = idx) }
            val now = clockMs()
            recordLocalInteraction(now)
            localStore.withTransaction {
                localStore.replaceQueue(remaining)
                localStore.deleteOutboxForEpisode(
                    episodeUuid = episodeUuid,
                    types = UP_NEXT_ITEM_OUTBOX_TYPES,
                )
                localStore.addOutboxEntry(
                    SyncOutboxEntity(
                        type = OutboxActionType.UP_NEXT_REMOVE,
                        episodeUuid = target.uuid,
                        podcastUuid = target.podcastUuid,
                        title = target.title,
                        enclosureUrl = target.enclosureUrl,
                        publishedIso = target.publishedIso,
                        clientModifiedMs = now,
                    ),
                )
            }
            incrementLocalMutationVersion()

            QueueMutationOutcome(
                indexedQueue = remaining,
                activeChange = if (wasFirst) Triple(remaining.firstOrNull(), false, null) else null,
            )
        } ?: return@withContext false

        if (abortIfSessionInvalidated(expectedEpoch, expectedSessionUuid)) {
            return@withContext false
        }
        downloadController.deleteEpisodeFiles(episodeUuid)
        if (abortIfSessionInvalidated(expectedEpoch, expectedSessionUuid)) {
            return@withContext false
        }
        downloadController.reconcileWithQueue(outcome.indexedQueue)
        if (abortIfSessionInvalidated(expectedEpoch, expectedSessionUuid)) {
            return@withContext false
        }
        pruneOrphanedCaches(outcome.indexedQueue, expectedEpoch, expectedSessionUuid)
        if (abortIfSessionInvalidated(expectedEpoch, expectedSessionUuid)) {
            return@withContext false
        }
        outcome.activeChange?.let { (nextHead, autoPlay, _) ->
            playbackBridgeProvider()?.onActiveEpisodeChanged(nextHead, autoPlay = autoPlay)
        }
        if (abortIfSessionInvalidated(expectedEpoch, expectedSessionUuid)) {
            return@withContext false
        }
        triggerSyncAsync(false, false)
        true
    }

    suspend fun markPlayedAndAdvance(
        uuid: String,
        autoPlayNext: Boolean,
    ): QueuedEpisodeEntity? = withContext(ioDispatcher) {
        val initialSession = authStore.currentSession
        if (!authStore.isLoggedIn || initialSession == null) return@withContext null
        val expectedEpoch = currentSessionEpoch()
        val expectedSessionUuid = initialSession.uuid

        val outcome = localMutationMutex.withLock {
            if (!isSessionValidForMutation(expectedEpoch, expectedSessionUuid)) {
                return@withLock null
            }
            val currentQueue = localStore.getQueue()
            val finishedEpisode = currentQueue.firstOrNull { it.uuid == uuid }
                ?: return@withLock QueuedMarkPlayedOutcome(
                    wasIndexZero = false,
                    nextNowPlaying = currentQueue.firstOrNull(),
                    remainingQueue = currentQueue,
                )
            markQueuedEpisodePlayedLocked(currentQueue, finishedEpisode)
        } ?: return@withContext null

        if (!finalizeQueuedEpisodeMarkedPlayed(
                episodeUuid = uuid,
                outcome = outcome,
                autoPlayNext = autoPlayNext,
                expectedEpoch = expectedEpoch,
                expectedSessionUuid = expectedSessionUuid,
            )
        ) {
            return@withContext null
        }

        triggerSyncAsync(false, false)
        outcome.nextNowPlaying
    }

    suspend fun recordPlaybackProgress(
        uuid: String,
        positionMs: Long,
        durationMs: Long = 0L,
        flushRemote: Boolean = false,
        expectedSessionEpoch: Long? = null,
    ) = withContext(ioDispatcher) {
        val clampedPosMs = positionMs.coerceAtLeast(0L)
        val initialSession = authStore.currentSession
        if (!authStore.isLoggedIn || initialSession == null) return@withContext
        val expectedEpoch = expectedSessionEpoch ?: currentSessionEpoch()
        val expectedSessionUuid = initialSession.uuid
        val committed = localMutationMutex.withLock {
            if (!isSessionValidForMutation(expectedEpoch, expectedSessionUuid)) {
                return@withLock false
            }
            val now = clockMs()
            if (awaitingResumeReconcileUuidProvider() != uuid) {
                recordLocalInteraction(now)
            }
            localStore.recordPlaybackProgressTransaction(
                uuid = uuid,
                positionMs = clampedPosMs,
                durationMs = durationMs,
                modifiedAtMs = now,
            )
            if (clampedPosMs > 0L && expectedSessionUuid.isNotBlank()) {
                val durSec = if (durationMs > 0L) durationMs / 1000L else 0L
                val podUuid = localStore.getEpisode(uuid)?.podcastUuid
                    ?: localStore.getFeedEpisode(uuid)?.podcastUuid
                if (!podUuid.isNullOrBlank()) {
                    detailCache.patchCachedPodcastDetailEpisode(
                        podcastUuid = podUuid,
                        episodeUuid = uuid,
                        playedUpToMs = clampedPosMs,
                        playingStatus = EpisodePlayingStatus.IN_PROGRESS.code,
                        durationSec = durSec,
                    )
                } else {
                    patchFeedBackfillPlaybackState(
                        uuid,
                        clampedPosMs,
                        EpisodePlayingStatus.IN_PROGRESS.code,
                        durSec,
                        expectedEpoch,
                        expectedSessionUuid,
                    )
                }
            }
            true
        }

        if (committed && flushRemote && isSessionValidForMutation(expectedEpoch, expectedSessionUuid)) {
            flushProgressOutboxAsync()
        }
    }

    private suspend fun placeEpisode(
        candidate: QueueCandidate,
        placement: QueuePlacement,
        requireInQueue: Boolean = false,
        startPositionMs: Long? = null,
    ): Boolean = withContext(ioDispatcher) {
        val initialSession = authStore.currentSession
        if (!authStore.isLoggedIn || initialSession == null) return@withContext false
        val expectedEpoch = currentSessionEpoch()
        val expectedSessionUuid = initialSession.uuid

        when (placement) {
            QueuePlacement.PLAY_NOW -> playbackBridgeProvider()?.flushActiveEpisodeProgress()
            QueuePlacement.PLAY_LAST -> playbackBridgeProvider()?.flushActiveEpisodeProgress(onlyIfLoadedUuid = candidate.uuid)
            QueuePlacement.PLAY_NEXT -> Unit
        }

        val outcome = localMutationMutex.withLock {
            if (!isSessionValidForMutation(expectedEpoch, expectedSessionUuid)) {
                return@withLock null
            }
            val currentQueue = localStore.getQueue()
            val existingIdx = currentQueue.indexOfFirst { it.uuid == candidate.uuid }
            val existingQueued = if (existingIdx >= 0) currentQueue[existingIdx] else null
            if (requireInQueue && existingQueued == null) {
                return@withLock null
            }

            val storedFeed = localStore.getFeedEpisode(candidate.uuid)
            val effectivePlayingStatus = existingQueued?.playingStatus
                ?: storedFeed?.playingStatus
                ?: candidate.playingStatus
            val isCompleted = effectivePlayingStatus == EpisodePlayingStatus.COMPLETED.code

            val effectiveDurationSec = existingQueued?.durationSec?.takeIf { it > 0L }
                ?: storedFeed?.durationSec?.takeIf { it > 0L }
                ?: candidate.durationSec
            val clampedStartPosMs: Long? = if (placement == QueuePlacement.PLAY_NOW && startPositionMs != null) {
                val durMs = effectiveDurationSec.coerceAtLeast(0L) * 1000L
                if (durMs > 0L) startPositionMs.coerceIn(0L, durMs) else startPositionMs.coerceAtLeast(0L)
            } else {
                null
            }

            when (placement) {
                QueuePlacement.PLAY_NOW -> {
                    if (existingIdx == 0 && !isCompleted && clampedStartPosMs == null) {
                        if (playbackBridgeProvider()?.isActivelyPlaying(existingQueued!!.uuid) == true) {
                            return@withLock null
                        }
                        return@withLock QueueMutationOutcome(
                            indexedQueue = currentQueue,
                            activeChange = Triple(existingQueued, true, null),
                            flushOutgoingOnActiveChange = false,
                            triggerSync = false,
                            reconcileDownloads = false,
                        )
                    }
                }
                QueuePlacement.PLAY_NEXT -> {
                    if (existingIdx == 0) return@withLock null
                    if (currentQueue.size > 1 && existingIdx == 1 && !isCompleted) return@withLock null
                }
                QueuePlacement.PLAY_LAST -> {
                    if (currentQueue.size == 1 && existingIdx == 0) return@withLock null
                    if (existingIdx >= 1 && existingIdx == currentQueue.lastIndex && !isCompleted) return@withLock null
                }
            }

            val now = clockMs()
            recordLocalInteraction(now)
            val baseTarget = resolveQueuedTarget(
                candidate = candidate,
                existingQueued = existingQueued,
                storedFeed = storedFeed,
                resetCompleted = true,
                nowMs = now,
            )
            val target = if (clampedStartPosMs != null) {
                val startStatus = if (clampedStartPosMs > 0L) {
                    EpisodePlayingStatus.IN_PROGRESS.code
                } else {
                    EpisodePlayingStatus.NOT_PLAYED.code
                }
                baseTarget.copy(
                    playedUpToMs = clampedStartPosMs,
                    playingStatus = startStatus,
                    localModifiedAtMs = now,
                )
            } else {
                baseTarget
            }
            recentlyCompletedAtMs.remove(target.uuid)

            val wasPlayingMovingHead = placement == QueuePlacement.PLAY_LAST &&
                existingIdx == 0 &&
                currentQueue.size > 1 &&
                playbackBridgeProvider()?.isActivelyPlaying(target.uuid) == true

            val reordered = when (placement) {
                QueuePlacement.PLAY_NOW -> listOf(target) + currentQueue.filterNot { it.uuid == target.uuid }
                QueuePlacement.PLAY_NEXT -> {
                    if (currentQueue.isEmpty()) {
                        listOf(target)
                    } else {
                        listOf(currentQueue[0], target) + currentQueue.drop(1).filterNot { it.uuid == target.uuid }
                    }
                }
                QueuePlacement.PLAY_LAST -> {
                    when {
                        currentQueue.isEmpty() -> listOf(target)
                        existingIdx == 0 -> currentQueue.drop(1) + target
                        else -> currentQueue.filterNot { it.uuid == target.uuid } + target
                    }
                }
            }
            val indexed = reordered.mapIndexed { index, ep -> ep.copy(queuePosition = index) }
            val outboxType = when (placement) {
                QueuePlacement.PLAY_NOW -> OutboxActionType.UP_NEXT_PLAY_NOW
                QueuePlacement.PLAY_NEXT -> OutboxActionType.UP_NEXT_PLAY_NEXT
                QueuePlacement.PLAY_LAST -> OutboxActionType.UP_NEXT_PLAY_LAST
            }
            val needsUpNextOutbox = !(placement == QueuePlacement.PLAY_NOW && existingIdx == 0 && !isCompleted)

            localStore.withTransaction {
                if (clampedStartPosMs != null) {
                    if (isCompleted) {
                        recentlyReplayedAtMs[target.uuid] = now
                    }
                    replaceEpisodeStateOutboxLocked(
                        type = OutboxActionType.EPISODE_PROGRESS,
                        episodeUuid = target.uuid,
                        podcastUuid = target.podcastUuid,
                        title = target.title,
                        enclosureUrl = target.enclosureUrl,
                        publishedIso = target.publishedIso,
                        playedUpToMs = clampedStartPosMs,
                        durationSec = target.durationSec,
                        playingStatus = target.playingStatus,
                        clientModifiedMs = now,
                    )
                } else if (isCompleted) {
                    recentlyReplayedAtMs[target.uuid] = now
                    replaceEpisodeStateOutboxLocked(
                        type = OutboxActionType.EPISODE_MARK_UNPLAYED,
                        episodeUuid = target.uuid,
                        podcastUuid = target.podcastUuid,
                        title = target.title,
                        enclosureUrl = target.enclosureUrl,
                        publishedIso = target.publishedIso,
                        playedUpToMs = 0L,
                        durationSec = target.durationSec,
                        playingStatus = EpisodePlayingStatus.NOT_PLAYED.code,
                        clientModifiedMs = now,
                    )
                }

                localStore.replaceQueue(indexed)

                if (needsUpNextOutbox) {
                    localStore.deleteOutboxForEpisode(
                        episodeUuid = target.uuid,
                        types = UP_NEXT_ITEM_OUTBOX_TYPES,
                    )
                    localStore.addOutboxEntry(
                        SyncOutboxEntity(
                            type = outboxType,
                            episodeUuid = target.uuid,
                            podcastUuid = target.podcastUuid,
                            title = target.title,
                            enclosureUrl = target.enclosureUrl,
                            publishedIso = target.publishedIso,
                            clientModifiedMs = now,
                        ),
                    )
                }
            }
            if (clampedStartPosMs != null || isCompleted) {
                val patchedPosMs = clampedStartPosMs ?: 0L
                val patchedStatus = if (clampedStartPosMs != null) {
                    target.playingStatus
                } else {
                    EpisodePlayingStatus.NOT_PLAYED.code
                }
                detailCache.patchCachedPodcastDetailEpisode(
                    podcastUuid = target.podcastUuid,
                    episodeUuid = target.uuid,
                    playedUpToMs = patchedPosMs,
                    playingStatus = patchedStatus,
                    durationSec = target.durationSec,
                )
                detailCache.bumpDetailMutationVersion()
            }
            incrementLocalMutationVersion()

            val activeChange = when (placement) {
                QueuePlacement.PLAY_NOW -> Triple(indexed.firstOrNull(), true, clampedStartPosMs)
                QueuePlacement.PLAY_NEXT -> if (currentQueue.isEmpty()) Triple(indexed.firstOrNull(), false, null) else null
                QueuePlacement.PLAY_LAST -> when {
                    currentQueue.isEmpty() -> Triple(indexed.firstOrNull(), false, null)
                    existingIdx == 0 -> Triple(indexed.firstOrNull(), wasPlayingMovingHead, null)
                    else -> null
                }
            }
            QueueMutationOutcome(
                indexedQueue = indexed,
                activeChange = activeChange,
                flushOutgoingOnActiveChange = !(placement == QueuePlacement.PLAY_NOW && existingIdx == 0),
                triggerSync = true,
                reconcileDownloads = true,
            )
        } ?: return@withContext false

        if (abortIfSessionInvalidated(expectedEpoch, expectedSessionUuid)) {
            return@withContext false
        }
        outcome.activeChange?.let { (head, autoPlay, seekPos) ->
            playbackBridgeProvider()?.onActiveEpisodeChanged(
                episode = head,
                autoPlay = autoPlay,
                flushOutgoing = outcome.flushOutgoingOnActiveChange,
                initialSeekPositionMs = seekPos,
            )
        }
        if (abortIfSessionInvalidated(expectedEpoch, expectedSessionUuid)) {
            return@withContext false
        }
        if (outcome.reconcileDownloads) {
            downloadController.reconcileWithQueue(outcome.indexedQueue)
            if (abortIfSessionInvalidated(expectedEpoch, expectedSessionUuid)) {
                return@withContext false
            }
        }
        if (outcome.triggerSync) {
            triggerSyncAsync(false, false)
        }
        true
    }

    private suspend fun replaceEpisodeStateOutboxLocked(
        type: OutboxActionType,
        episodeUuid: String,
        podcastUuid: String,
        title: String,
        enclosureUrl: String,
        publishedIso: String,
        playedUpToMs: Long,
        durationSec: Long,
        playingStatus: Int,
        clientModifiedMs: Long,
    ) {
        localStore.deleteOutboxForEpisode(
            episodeUuid = episodeUuid,
            types = EPISODE_STATE_OUTBOX_TYPES,
        )
        localStore.addOutboxEntry(
            SyncOutboxEntity(
                type = type,
                episodeUuid = episodeUuid,
                podcastUuid = podcastUuid,
                title = title,
                enclosureUrl = enclosureUrl,
                publishedIso = publishedIso,
                positionSec = playedUpToMs.coerceAtLeast(0L) / 1000L,
                durationSec = durationSec,
                playingStatus = playingStatus,
                clientModifiedMs = clientModifiedMs,
            ),
        )
        localStore.updateFeedPlaybackState(
            uuid = episodeUuid,
            playedUpToMs = playedUpToMs,
            durationSec = durationSec,
            playingStatus = playingStatus,
        )
        localStore.updateCatalogEpisodePlaybackState(
            uuid = episodeUuid,
            playedUpToMs = playedUpToMs,
            durationSec = durationSec,
            playingStatus = playingStatus,
        )
    }

    private suspend fun commitUpNextReplaceAndSync(
        buildReorderedQueue: (List<QueuedEpisodeEntity>) -> List<QueuedEpisodeEntity>?,
    ): Boolean = withContext(ioDispatcher) {
        val initialSession = authStore.currentSession
        if (!authStore.isLoggedIn || initialSession == null) return@withContext false
        val expectedEpoch = currentSessionEpoch()
        val expectedSessionUuid = initialSession.uuid

        val indexed = localMutationMutex.withLock {
            if (!isSessionValidForMutation(expectedEpoch, expectedSessionUuid)) {
                return@withLock null
            }
            val currentQueue = localStore.getQueue()
            val reindexed = buildReorderedQueue(currentQueue) ?: return@withLock null
            commitUpNextReplaceLocked(reindexed)
            reindexed
        } ?: return@withContext false

        if (abortIfSessionInvalidated(expectedEpoch, expectedSessionUuid)) {
            return@withContext false
        }
        downloadController.reconcileWithQueue(indexed)
        if (abortIfSessionInvalidated(expectedEpoch, expectedSessionUuid)) {
            return@withContext false
        }
        triggerSyncAsync(false, false)
        true
    }

    private suspend fun commitUpNextReplaceLocked(indexedQueue: List<QueuedEpisodeEntity>) {
        val now = clockMs()
        recordLocalInteraction(now)
        val snapshot = indexedQueue.map { ep ->
            UpNextChangeEpisodeDto(
                uuid = ep.uuid,
                title = ep.title.takeIf { it.isNotBlank() },
                url = ep.enclosureUrl.takeIf { it.isNotBlank() },
                podcast = ep.podcastUuid.takeIf { it.isNotBlank() },
                published = ep.publishedIso.takeIf { it.isNotBlank() },
            )
        }
        val payloadJson = UpNextReconciler.encodeUpNextReplacePayload(snapshot)
        localStore.withTransaction {
            localStore.replaceQueue(indexedQueue)
            localStore.deleteOutboxByTypes(UpNextReconciler.ALL_UP_NEXT_OUTBOX_TYPES)
            localStore.addOutboxEntry(
                SyncOutboxEntity(
                    type = OutboxActionType.UP_NEXT_REPLACE,
                    episodeUuid = indexedQueue.firstOrNull()?.uuid.orEmpty(),
                    podcastUuid = indexedQueue.firstOrNull()?.podcastUuid.orEmpty(),
                    clientModifiedMs = now,
                    payloadJson = payloadJson,
                ),
            )
        }
        incrementLocalMutationVersion()
    }

    private suspend fun markQueuedEpisodePlayedLocked(
        currentQueue: List<QueuedEpisodeEntity>,
        queuedMatch: QueuedEpisodeEntity,
    ): QueuedMarkPlayedOutcome {
        val wasFirst = currentQueue.firstOrNull()?.uuid == queuedMatch.uuid
        val remaining = currentQueue
            .filterNot { it.uuid == queuedMatch.uuid }
            .mapIndexed { idx, ep -> ep.copy(queuePosition = idx) }
        recentlyReplayedAtMs.remove(queuedMatch.uuid)
        val now = clockMs()
        recordLocalInteraction(now)
        val effectiveDurationSec = queuedMatch.durationSec.coerceAtLeast(
            queuedMatch.playedUpToMs / 1000L,
        )
        recentlyCompletedAtMs[queuedMatch.uuid] = now to effectiveDurationSec

        localStore.withTransaction {
            localStore.replaceQueue(remaining)
            // Replace any stale progress/play-now outbox entries for this episode with final PLAYED + REMOVE
            // (never deleting an unrelated UP_NEXT_REPLACE snapshot for the rest of the queue)
            localStore.deleteOutboxForEpisode(
                episodeUuid = queuedMatch.uuid,
                types = ALL_EPISODE_AND_UP_NEXT_ITEM_OUTBOX_TYPES,
            )
            localStore.addOutboxEntry(
                SyncOutboxEntity(
                    type = OutboxActionType.EPISODE_MARK_PLAYED,
                    episodeUuid = queuedMatch.uuid,
                    podcastUuid = queuedMatch.podcastUuid,
                    title = queuedMatch.title,
                    enclosureUrl = queuedMatch.enclosureUrl,
                    publishedIso = queuedMatch.publishedIso,
                    positionSec = effectiveDurationSec,
                    durationSec = effectiveDurationSec,
                    playingStatus = EpisodePlayingStatus.COMPLETED.code,
                    clientModifiedMs = now,
                ),
            )
            localStore.addOutboxEntry(
                SyncOutboxEntity(
                    type = OutboxActionType.UP_NEXT_REMOVE,
                    episodeUuid = queuedMatch.uuid,
                    podcastUuid = queuedMatch.podcastUuid,
                    title = queuedMatch.title,
                    enclosureUrl = queuedMatch.enclosureUrl,
                    publishedIso = queuedMatch.publishedIso,
                    clientModifiedMs = now + 1L,
                ),
            )
            localStore.updateFeedPlaybackState(
                uuid = queuedMatch.uuid,
                playedUpToMs = effectiveDurationSec * 1000L,
                durationSec = effectiveDurationSec,
                playingStatus = EpisodePlayingStatus.COMPLETED.code,
            )
            localStore.updateCatalogEpisodePlaybackState(
                uuid = queuedMatch.uuid,
                playedUpToMs = effectiveDurationSec * 1000L,
                durationSec = effectiveDurationSec,
                playingStatus = EpisodePlayingStatus.COMPLETED.code,
            )
        }
        detailCache.patchCachedPodcastDetailEpisode(
            podcastUuid = queuedMatch.podcastUuid,
            episodeUuid = queuedMatch.uuid,
            playedUpToMs = effectiveDurationSec * 1000L,
            playingStatus = EpisodePlayingStatus.COMPLETED.code,
            durationSec = effectiveDurationSec,
        )
        detailCache.bumpDetailMutationVersion()
        incrementLocalMutationVersion()
        return QueuedMarkPlayedOutcome(
            wasIndexZero = wasFirst,
            nextNowPlaying = remaining.firstOrNull(),
            remainingQueue = remaining,
        )
    }

    private suspend fun finalizeQueuedEpisodeMarkedPlayed(
        episodeUuid: String,
        outcome: QueuedMarkPlayedOutcome,
        autoPlayNext: Boolean,
        expectedEpoch: Long,
        expectedSessionUuid: String?,
    ): Boolean {
        if (abortIfSessionInvalidated(expectedEpoch, expectedSessionUuid)) {
            return false
        }
        downloadController.deleteEpisodeFiles(episodeUuid)
        if (abortIfSessionInvalidated(expectedEpoch, expectedSessionUuid)) {
            return false
        }
        downloadController.reconcileWithQueue(outcome.remainingQueue)
        if (abortIfSessionInvalidated(expectedEpoch, expectedSessionUuid)) {
            return false
        }
        pruneOrphanedCaches(outcome.remainingQueue, expectedEpoch, expectedSessionUuid)
        if (abortIfSessionInvalidated(expectedEpoch, expectedSessionUuid)) {
            return false
        }
        if (outcome.wasIndexZero) {
            playbackBridgeProvider()?.onActiveEpisodeChanged(outcome.nextNowPlaying, autoPlay = autoPlayNext)
            if (abortIfSessionInvalidated(expectedEpoch, expectedSessionUuid)) {
                return false
            }
        }
        return true
    }

    private companion object {
        val UP_NEXT_ITEM_OUTBOX_TYPES = listOf(
            OutboxActionType.UP_NEXT_PLAY_NOW,
            OutboxActionType.UP_NEXT_PLAY_NEXT,
            OutboxActionType.UP_NEXT_PLAY_LAST,
            OutboxActionType.UP_NEXT_REMOVE,
        )
        val EPISODE_STATE_OUTBOX_TYPES = listOf(
            OutboxActionType.EPISODE_PROGRESS,
            OutboxActionType.EPISODE_MARK_PLAYED,
            OutboxActionType.EPISODE_MARK_UNPLAYED,
        )
        val ALL_EPISODE_AND_UP_NEXT_ITEM_OUTBOX_TYPES = listOf(
            OutboxActionType.UP_NEXT_PLAY_NOW,
            OutboxActionType.UP_NEXT_PLAY_NEXT,
            OutboxActionType.UP_NEXT_PLAY_LAST,
            OutboxActionType.UP_NEXT_REMOVE,
            OutboxActionType.EPISODE_PROGRESS,
            OutboxActionType.EPISODE_MARK_PLAYED,
            OutboxActionType.EPISODE_MARK_UNPLAYED,
        )
    }
}
