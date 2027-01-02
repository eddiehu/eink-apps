package com.epod.podcasts.data.sync

import com.epod.podcasts.api.AuthStore
import com.epod.podcasts.api.EpisodePlayingStatus
import com.epod.podcasts.api.NewReleaseEpisodeDto
import com.epod.podcasts.api.PocketCastsApi
import kotlin.coroutines.cancellation.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import com.epod.podcasts.data.db.FEED_REVERSE_CHRONO_COMPARATOR
import com.epod.podcasts.data.db.FeedEpisodeEntity
import com.epod.podcasts.data.db.OutboxActionType
import com.epod.podcasts.data.db.PodcastLocalStore
import com.epod.podcasts.data.db.parsePublishedEpochMs

/**
 * Encapsulates Pocket Casts New Releases feed sync, subscribed podcast title resolution,
 * and reconciliation with live local queue/outbox/recently-completed playback state.
 */
internal class PodcastFeedSyncHelper(
    private val api: PocketCastsApi,
    private val authStore: AuthStore,
    private val localStore: PodcastLocalStore,
    private val localMutationMutex: Mutex,
    private val isFeedSyncingFlow: MutableStateFlow<Boolean>,
    private val clockMs: () -> Long,
    private val cachedPodcastMetadataTitle: (podcastUuid: String) -> String?,
    private val cachedSubscribedPodcastTitle: (podcastUuid: String) -> String?,
    private val syncSubscribedPodcastsIfStaleLocked: suspend () -> Unit,
    private val playbackBridgeProvider: () -> PlaybackSyncBridge?,
    private val activeRecentlyCompleted: (uuid: String, referenceMs: Long) -> Pair<Long, Long>?,
    private val clearRecentlyCompleted: (uuid: String) -> Unit,
    private val isWithinReplayGrace: (uuid: String, referenceMs: Long) -> Boolean,
    private val clearReplayGrace: (uuid: String) -> Unit,
    private val currentSessionEpoch: () -> Long = { 0L },
    private val onCatalogsUpdatedFromFeed: (
        affectedPodcastUuids: Set<String>,
        feedEpisodes: List<FeedEpisodeEntity>,
        expectedEpoch: Long,
        expectedSessionUuid: String,
    ) -> Unit = { _, _, _, _ -> },
) {
    private var lastFeedSyncEpochMs: Long = 0L

    fun resetCaches() {
        lastFeedSyncEpochMs = 0L
    }

    fun isFeedStale(nowMs: Long): Boolean =
        lastFeedSyncEpochMs <= 0L || (nowMs - lastFeedSyncEpochMs) >= SyncCoordinator.FEED_SYNC_TTL_MS

    suspend fun syncFeedIfNeeded(
        syncStartedMs: Long,
        force: Boolean,
        flushedOutbox: FlushedOutboxSnapshot = FlushedOutboxSnapshot(),
    ) {
        val initialSession = authStore.currentSession
        if (!authStore.isLoggedIn || initialSession == null) return
        val expectedSessionEpoch = currentSessionEpoch()
        val expectedSessionUuid = initialSession.uuid
        fun isSessionCurrent(): Boolean =
            authStore.isLoggedIn &&
                currentSessionEpoch() == expectedSessionEpoch &&
                authStore.currentSession?.uuid == expectedSessionUuid

        val nowMs = clockMs()
        if (!force && !isFeedStale(nowMs)) return

        isFeedSyncingFlow.value = true
        try {
            val rawReleases = api.fetchNewReleases()
            if (!isSessionCurrent()) return
            val validReleases = rawReleases
                .filter { it.uuid.isNotBlank() && it.isDeleted != true }
                .distinctBy { it.uuid }

            val currentFeed = localStore.getFeed()
            val existingQueue = localStore.getQueue()
            val queueTitlesByPodcast = existingQueue
                .filter { it.podcastUuid.isNotBlank() && it.podcastTitle.isNotBlank() }
                .associate { it.podcastUuid to it.podcastTitle }
            val existingFeedByUuid = currentFeed.associateBy { it.uuid }

            fun resolveTitle(dto: NewReleaseEpisodeDto, podcastUuid: String): String {
                return dto.podcastTitle?.trim()?.takeIf { it.isNotEmpty() }
                    ?: cachedSubscribedPodcastTitle(podcastUuid)
                    ?: queueTitlesByPodcast[podcastUuid]
                    ?: cachedPodcastMetadataTitle(podcastUuid)
                    ?: ""
            }

            val needsSubscribedPodcastList = validReleases.any { dto ->
                val podUuid = dto.resolvedPodcastUuid
                podUuid.isNotBlank() && resolveTitle(dto, podUuid).isBlank()
            }
            if (needsSubscribedPodcastList) {
                syncSubscribedPodcastsIfStaleLocked()
                if (!isSessionCurrent()) return
            }

            val playbackBridge = playbackBridgeProvider()
            val committed = localMutationMutex.withLock {
                if (!isSessionCurrent()) return@withLock false
                val liveQueueByUuid = localStore.getQueue().associateBy { it.uuid }
                val outbox = localStore.getOutboxEntries()
                val pendingMarkPlayedByUuid = outbox
                    .filter { it.type == OutboxActionType.EPISODE_MARK_PLAYED }
                    .associateBy { it.episodeUuid }
                val pendingProgressByUuid = outbox
                    .filter {
                        it.type == OutboxActionType.EPISODE_PROGRESS ||
                            it.type == OutboxActionType.EPISODE_MARK_UNPLAYED
                    }
                    .associateBy { it.episodeUuid }

                val entities = validReleases.map { dto ->
                    val podcastUuid = dto.resolvedPodcastUuid
                    val resolvedTitle = resolveTitle(dto, podcastUuid)
                        .ifBlank { existingFeedByUuid[dto.uuid]?.podcastTitle.orEmpty() }
                    val publishedIso = dto.published?.trim().orEmpty()
                    val publishedEpochMs = parsePublishedEpochMs(publishedIso)
                    val dtoDurationSec = dto.duration?.takeIf { it.isFinite() && it >= 0.0 }?.toLong() ?: 0L
                    val dtoPlayedUpToMs = dto.playedUpTo
                        ?.takeIf { it.isFinite() && it >= 0.0 }
                        ?.let { (it * 1000.0).toLong() }
                        ?: 0L
                    val dtoPlayingStatus = EpisodePlayingStatus.fromCode(dto.playingStatus).code

                    val liveQueued = liveQueueByUuid[dto.uuid]
                    val pendingMarkPlayed = pendingMarkPlayedByUuid[dto.uuid]
                    val pendingProgress = pendingProgressByUuid[dto.uuid]
                    val isPendingPlayed = pendingMarkPlayed != null
                    val flushedProgress = flushedOutbox.uncompletedProgressByUuid[dto.uuid]
                    val flushedCompletedDuration = flushedOutbox.completedDurationsByUuid[dto.uuid]
                    val activeRecentlyCompleted = activeRecentlyCompleted(dto.uuid, syncStartedMs)

                    if (dtoPlayingStatus == EpisodePlayingStatus.COMPLETED.code) {
                        clearRecentlyCompleted(dto.uuid)
                    } else {
                        clearReplayGrace(dto.uuid)
                    }

                    val finalDurationSec = listOf(
                        pendingMarkPlayed?.durationSec ?: 0L,
                        pendingProgress?.durationSec ?: 0L,
                        flushedCompletedDuration ?: 0L,
                        activeRecentlyCompleted?.second ?: 0L,
                        flushedProgress?.durationSec ?: 0L,
                        liveQueued?.durationSec ?: 0L,
                        dtoDurationSec,
                    ).firstOrNull { it > 0L } ?: 0L

                    val (finalPlayedUpToMs, finalStatus) = when {
                        isPendingPlayed -> (finalDurationSec * 1000L) to EpisodePlayingStatus.COMPLETED.code
                        pendingProgress != null -> {
                            val posMs = (pendingProgress.positionSec.coerceAtLeast(0L)) * 1000L
                            val st = EpisodePlayingStatus.fromCode(pendingProgress.playingStatus).code
                            posMs to st
                        }
                        flushedCompletedDuration != null || activeRecentlyCompleted != null -> {
                            (finalDurationSec * 1000L) to EpisodePlayingStatus.COMPLETED.code
                        }
                        flushedProgress != null -> {
                            if (liveQueued != null &&
                                (
                                    liveQueued.localModifiedAtMs >= flushedProgress.clientModifiedMs ||
                                        playbackBridge?.isActivelyPlaying(dto.uuid) == true
                                    )
                            ) {
                                liveQueued.playedUpToMs to liveQueued.playingStatus
                            } else {
                                val posMs = (flushedProgress.positionSec.coerceAtLeast(0L)) * 1000L
                                val st = EpisodePlayingStatus.fromCode(flushedProgress.playingStatus).code
                                posMs to st
                            }
                        }
                        liveQueued != null &&
                            (
                                isWithinReplayGrace(liveQueued.uuid, syncStartedMs) ||
                                    liveQueued.localModifiedAtMs > syncStartedMs ||
                                    playbackBridge?.isActivelyPlaying(dto.uuid) == true
                                ) -> {
                            liveQueued.playedUpToMs to liveQueued.playingStatus
                        }
                        dtoPlayingStatus == EpisodePlayingStatus.COMPLETED.code &&
                            isWithinReplayGrace(dto.uuid, syncStartedMs) -> {
                            val existingFeed = existingFeedByUuid[dto.uuid]
                            if (existingFeed != null && existingFeed.playingStatus != EpisodePlayingStatus.COMPLETED.code) {
                                existingFeed.playedUpToMs to existingFeed.playingStatus
                            } else {
                                0L to EpisodePlayingStatus.NOT_PLAYED.code
                            }
                        }
                        else -> dtoPlayedUpToMs to dtoPlayingStatus
                    }

                    FeedEpisodeEntity(
                        uuid = dto.uuid,
                        podcastUuid = podcastUuid,
                        podcastTitle = resolvedTitle,
                        title = dto.title?.trim().orEmpty(),
                        enclosureUrl = dto.url?.trim().orEmpty(),
                        publishedIso = publishedIso,
                        publishedEpochMs = publishedEpochMs,
                        durationSec = finalDurationSec,
                        playedUpToMs = finalPlayedUpToMs,
                        playingStatus = finalStatus,
                        isArchived = dto.archived == true,
                        artworkUrl = podcastUuid.takeIf { it.isNotBlank() }?.let { api.podcastArtworkUrl(it) },
                    )
                }
                    .distinctBy { it.uuid }
                    .sortedWith(FEED_REVERSE_CHRONO_COMPARATOR)
                    .take(SyncCoordinator.MAX_FEED_EPISODES)

                localStore.replaceFeed(entities)
                val affectedCatalogPodcasts = localStore.upsertFeedReleasesIntoCachedCatalogs(entities)
                if (affectedCatalogPodcasts.isNotEmpty()) {
                    onCatalogsUpdatedFromFeed(
                        affectedCatalogPodcasts,
                        entities,
                        expectedSessionEpoch,
                        expectedSessionUuid,
                    )
                }
                true
            }
            if (committed && isSessionCurrent()) {
                lastFeedSyncEpochMs = clockMs()
            }
        } catch (ce: CancellationException) {
            throw ce
        } catch (t: Throwable) {
            if (!authStore.isLoggedIn) throw t
        } finally {
            isFeedSyncingFlow.value = false
        }
    }
}
