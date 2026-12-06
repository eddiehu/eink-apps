package com.epod.podcasts.data

import com.epod.podcasts.api.EpisodePlayingStatus
import com.epod.podcasts.api.EpisodeSyncRequest
import com.epod.podcasts.api.PocketCastsApi
import com.epod.podcasts.api.PocketCastsConstants
import com.epod.podcasts.api.PodcastCacheInfoDto
import com.epod.podcasts.api.UpNextChangeDto
import com.epod.podcasts.api.UpNextPayload
import com.epod.podcasts.api.UpNextSyncRequest
import com.epod.podcasts.api.UpNextSyncResult
import com.epod.podcasts.api.UserPodcastEpisodeDto
import com.epod.podcasts.api.normalizeServerTimestampMs
import kotlin.math.abs
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit

internal data class FlushedOutboxSnapshot(
    val uncompletedProgressByUuid: Map<String, SyncOutboxEntity> = emptyMap(),
    val completedDurationsByUuid: Map<String, Long> = emptyMap(),
    val prefetchedRemoteEpisodesByPodcast: Map<String, Map<String, UserPodcastEpisodeDto>> = emptyMap(),
)

internal data class UpNextReconcileOutcome(
    val queue: List<QueuedEpisodeEntity>,
    val wasNotModified: Boolean,
    val remoteServerModifiedMs: Long,
    val remoteUpNextIsNewer: Boolean,
)

/**
 * Encapsulates Pocket Casts episode outbox flushing, Up Next queue reconciliation,
 * metadata/progress enrichment, and replay of concurrent local queue mutations.
 */
internal class UpNextReconciler(
    private val api: PocketCastsApi,
    private val localStore: PodcastLocalStore,
    private val appPreferences: AppPreferences,
    private val downloadController: EpisodeDownloadController,
    private val localMutationMutex: Mutex,
    private val clockMs: () -> Long,
    private val playbackBridgeProvider: () -> PlaybackSyncBridge?,
    private val isWithinReplayGrace: (uuid: String, referenceMs: Long) -> Boolean,
    private val clearReplayGrace: (uuid: String) -> Unit,
    private val resolveFeedEpisodeToQueued: (FeedEpisodeEntity) -> QueuedEpisodeEntity,
) {
    private val podcastMetadataCache = mutableMapOf<String, PodcastCacheInfoDto?>()
    private val fullCatalogFetchedPodcasts = mutableSetOf<String>()
    private val episodeLookupAttemptedUuids = mutableSetOf<String>()

    fun cachedPodcastTitle(podcastUuid: String): String? =
        podcastMetadataCache[podcastUuid]?.title?.trim()?.takeIf { it.isNotEmpty() }

    fun resetCaches() {
        podcastMetadataCache.clear()
        fullCatalogFetchedPodcasts.clear()
        episodeLookupAttemptedUuids.clear()
    }

    fun pruneMetadataCachesToActiveQueue(activeQueue: List<QueuedEpisodeEntity>) {
        val activePodcastIds = activeQueue.mapNotNullTo(HashSet()) {
            it.podcastUuid.takeIf(String::isNotBlank)
        }
        val activeEpisodeIds = activeQueue.mapTo(HashSet()) { it.uuid }
        podcastMetadataCache.keys.retainAll(activePodcastIds)
        for ((podId, cachedMeta) in podcastMetadataCache.entries) {
            if (cachedMeta?.episodes != null && cachedMeta.episodes.any { it.uuid !in activeEpisodeIds }) {
                podcastMetadataCache[podId] = cachedMeta.copy(
                    episodes = cachedMeta.episodes.filter { it.uuid in activeEpisodeIds },
                )
            }
        }
        fullCatalogFetchedPodcasts.retainAll(activePodcastIds)
        episodeLookupAttemptedUuids.retainAll(activeEpisodeIds)
    }

    suspend fun flushEpisodeOutbox(): FlushedOutboxSnapshot {
        val outbox = localStore.getOutboxEntries().filter {
            it.type == OutboxActionType.EPISODE_PROGRESS || it.type == OutboxActionType.EPISODE_MARK_PLAYED
        }
        val uncompletedProgressByUuid = linkedMapOf<String, SyncOutboxEntity>()
        val completedDurationsByUuid = linkedMapOf<String, Long>()
        val prefetchedByPodcast = mutableMapOf<String, Map<String, UserPodcastEpisodeDto>>()
        for (entry in outbox) {
            val isCompletedEntry = entry.type == OutboxActionType.EPISODE_MARK_PLAYED ||
                entry.playingStatus == EpisodePlayingStatus.COMPLETED.code
            if (!isCompletedEntry &&
                entry.type == OutboxActionType.EPISODE_PROGRESS &&
                entry.podcastUuid.isNotBlank()
            ) {
                val nowMs = clockMs()
                val ageMs = nowMs - entry.clientModifiedMs
                if (ageMs >= STALE_OUTBOX_CHECK_AGE_MS && !isWithinReplayGrace(entry.episodeUuid, nowMs)) {
                    val remoteEpisodes = prefetchedByPodcast[entry.podcastUuid] ?: runCatching {
                        api.fetchUserPodcastEpisodes(entry.podcastUuid).associateBy { it.uuid }
                    }.onSuccess { fetched ->
                        prefetchedByPodcast[entry.podcastUuid] = fetched
                    }.getOrDefault(emptyMap())
                    val remoteEp = remoteEpisodes[entry.episodeUuid]
                    val remoteStatus = remoteEp?.let { EpisodePlayingStatus.fromCode(it.playingStatus) }
                    if (remoteStatus == EpisodePlayingStatus.COMPLETED) {
                        localMutationMutex.withLock {
                            localStore.deleteOutboxEntries(listOf(entry.id))
                        }
                        continue
                    }
                }
            }

            if (entry.podcastUuid.isNotBlank()) {
                api.updateEpisodeProgress(
                    EpisodeSyncRequest(
                        uuid = entry.episodeUuid,
                        podcast = entry.podcastUuid,
                        position = entry.positionSec,
                        duration = entry.durationSec,
                        status = entry.playingStatus,
                    ),
                )
            }
            if (isCompletedEntry) {
                uncompletedProgressByUuid.remove(entry.episodeUuid)
                completedDurationsByUuid[entry.episodeUuid] = entry.durationSec.coerceAtLeast(entry.positionSec)
            } else if (entry.type == OutboxActionType.EPISODE_PROGRESS) {
                completedDurationsByUuid.remove(entry.episodeUuid)
                uncompletedProgressByUuid[entry.episodeUuid] = entry
            }
            localMutationMutex.withLock {
                localStore.deleteOutboxEntries(listOf(entry.id))
            }
        }
        return FlushedOutboxSnapshot(
            uncompletedProgressByUuid = uncompletedProgressByUuid,
            completedDurationsByUuid = completedDurationsByUuid,
            prefetchedRemoteEpisodesByPodcast = prefetchedByPodcast,
        )
    }

    suspend fun flushAndReconcileUpNext(
        lastLocalInteractionMs: Long = 0L,
        awaitingResumeReconcileUuid: String? = null,
    ): UpNextReconcileOutcome {
        val upNextOutbox = localStore.getOutboxEntries().filter {
            it.type == OutboxActionType.UP_NEXT_PLAY_NOW ||
                it.type == OutboxActionType.UP_NEXT_PLAY_NEXT ||
                it.type == OutboxActionType.UP_NEXT_PLAY_LAST ||
                it.type == OutboxActionType.UP_NEXT_REMOVE
        }

        val changes = upNextOutbox.map { entry ->
            val actionCode = when (entry.type) {
                OutboxActionType.UP_NEXT_PLAY_NOW -> PocketCastsConstants.UP_NEXT_ACTION_PLAY_NOW
                OutboxActionType.UP_NEXT_PLAY_NEXT -> PocketCastsConstants.UP_NEXT_ACTION_PLAY_NEXT
                OutboxActionType.UP_NEXT_PLAY_LAST -> PocketCastsConstants.UP_NEXT_ACTION_PLAY_LAST
                OutboxActionType.UP_NEXT_REMOVE -> PocketCastsConstants.UP_NEXT_ACTION_REMOVE
                else -> PocketCastsConstants.UP_NEXT_ACTION_PLAY_NOW
            }
            UpNextChangeDto(
                action = actionCode,
                modified = entry.clientModifiedMs,
                uuid = entry.episodeUuid,
                title = entry.title?.takeIf { it.isNotBlank() },
                url = entry.enclosureUrl?.takeIf { it.isNotBlank() },
                published = entry.publishedIso?.takeIf { it.isNotBlank() },
                podcast = entry.podcastUuid.takeIf { it.isNotBlank() },
            )
        }

        val existingServerModified = appPreferences.upNextServerModified
        val syncRequest = UpNextSyncRequest(
            deviceTime = clockMs(),
            version = PocketCastsConstants.SYNC_API_VERSION,
            upNext = UpNextPayload(
                serverModified = existingServerModified,
                changes = changes,
            ),
        )

        val result = api.syncUpNext(syncRequest)
        if (upNextOutbox.isNotEmpty()) {
            localMutationMutex.withLock {
                localStore.deleteOutboxEntries(upNextOutbox.map { it.id })
            }
        }

        return when (result) {
            is UpNextSyncResult.NotModified -> UpNextReconcileOutcome(
                queue = localStore.getQueue(),
                wasNotModified = true,
                remoteServerModifiedMs = normalizeServerTimestampMs(existingServerModified),
                remoteUpNextIsNewer = false,
            )
            is UpNextSyncResult.Success -> {
                val response = result.response
                val remoteServerModifiedMs = normalizeServerTimestampMs(response.serverModified)
                val remoteUpNextIsNewer = remoteServerModifiedMs > 0L && remoteServerModifiedMs > lastLocalInteractionMs
                val reconciled = localMutationMutex.withLock {
                    val currentLocal = localStore.getQueue()
                    val shouldApplyServerList = existingServerModified == 0L ||
                        response.hasChanged(existingServerModified) ||
                        response.episodes != null

                    if (!shouldApplyServerList) {
                        return@withLock currentLocal
                    }

                    val localByUuid = currentLocal.associateBy { it.uuid }
                    val feedByUuid = localStore.getFeed().associateBy { it.uuid }
                    val currentOutbox = localStore.getOutboxEntries()

                    val concurrentlyRemovedUuids = currentOutbox
                        .filter {
                            it.type == OutboxActionType.UP_NEXT_REMOVE ||
                                it.type == OutboxActionType.EPISODE_MARK_PLAYED
                        }
                        .mapTo(mutableSetOf()) { it.episodeUuid }

                    val merged = response.episodes.orEmpty()
                        .filterNot { it.uuid in concurrentlyRemovedUuids }
                        .mapIndexed { idx, remoteEp ->
                            val prev = localByUuid[remoteEp.uuid]
                            val feedPrev = feedByUuid[remoteEp.uuid]
                            val podcastUuid = remoteEp.podcast?.trim()?.takeIf { it.isNotEmpty() }
                                ?: prev?.podcastUuid?.takeIf { it.isNotBlank() }
                                ?: feedPrev?.podcastUuid.orEmpty()
                            QueuedEpisodeEntity(
                                uuid = remoteEp.uuid,
                                queuePosition = idx,
                                podcastUuid = podcastUuid,
                                podcastTitle = prev?.podcastTitle?.takeIf { it.isNotBlank() }
                                    ?: feedPrev?.podcastTitle.orEmpty(),
                                title = remoteEp.title?.takeIf { it.isNotBlank() }
                                    ?: prev?.title?.takeIf { it.isNotBlank() }
                                    ?: feedPrev?.title.orEmpty(),
                                enclosureUrl = remoteEp.url?.takeIf { it.isNotBlank() }
                                    ?: prev?.enclosureUrl?.takeIf { it.isNotBlank() }
                                    ?: feedPrev?.enclosureUrl.orEmpty(),
                                publishedIso = remoteEp.published
                                    ?: prev?.publishedIso?.takeIf { it.isNotBlank() }
                                    ?: feedPrev?.publishedIso.orEmpty(),
                                durationSec = prev?.durationSec ?: feedPrev?.durationSec ?: 0L,
                                playedUpToMs = prev?.playedUpToMs ?: feedPrev?.playedUpToMs ?: 0L,
                                playingStatus = prev?.playingStatus
                                    ?: feedPrev?.playingStatus
                                    ?: EpisodePlayingStatus.NOT_PLAYED.code,
                                localModifiedAtMs = prev?.localModifiedAtMs ?: 0L,
                                downloadStatus = prev?.downloadStatus ?: DownloadStatus.PENDING,
                                downloadProgressPct = prev?.downloadProgressPct ?: 0,
                                localAudioPath = prev?.localAudioPath,
                                artworkUrl = prev?.artworkUrl
                                    ?: feedPrev?.artworkUrl
                                    ?: podcastUuid.takeIf { it.isNotBlank() }?.let {
                                        api.podcastArtworkUrl(it)
                                    },
                            )
                        }.toMutableList()

                    // Re-apply any concurrent local PLAY_NOW / PLAY_NEXT / PLAY_LAST actions queued while /up_next/sync was in flight
                    replayPendingUpNextMutations(
                        targetList = merged,
                        currentOutbox = currentOutbox,
                        removedUuids = concurrentlyRemovedUuids,
                        localByUuid = localByUuid,
                        feedByUuid = feedByUuid,
                    )

                    // Upstream safety invariant: if current head is actively playing right now, keep it at index 0
                    // unless the server's Up Next update is strictly newer than our last local interaction
                    // or we are reconciling a stale playback resume.
                    val playbackBridge = playbackBridgeProvider()
                    val activeLocal = currentLocal.firstOrNull()?.takeIf { playbackBridge?.isActivelyPlaying(it.uuid) == true }
                    if (activeLocal != null &&
                        !remoteUpNextIsNewer &&
                        activeLocal.uuid != awaitingResumeReconcileUuid &&
                        merged.firstOrNull()?.uuid != activeLocal.uuid &&
                        activeLocal.uuid !in concurrentlyRemovedUuids
                    ) {
                        merged.removeAll { it.uuid == activeLocal.uuid }
                        merged.add(0, activeLocal)
                        val alreadyQueuedPlayNow = currentOutbox.any {
                            it.episodeUuid == activeLocal.uuid && it.type == OutboxActionType.UP_NEXT_PLAY_NOW
                        }
                        if (!alreadyQueuedPlayNow) {
                            localStore.addOutboxEntry(
                                SyncOutboxEntity(
                                    type = OutboxActionType.UP_NEXT_PLAY_NOW,
                                    episodeUuid = activeLocal.uuid,
                                    podcastUuid = activeLocal.podcastUuid,
                                    title = activeLocal.title,
                                    enclosureUrl = activeLocal.enclosureUrl,
                                    publishedIso = activeLocal.publishedIso,
                                    clientModifiedMs = clockMs(),
                                ),
                            )
                        }
                    }

                    val indexed = merged.mapIndexed { idx, ep -> ep.copy(queuePosition = idx) }
                    localStore.replaceQueue(indexed)
                    indexed
                }

                if (response.serverModified != 0L) {
                    appPreferences.upNextServerModified = response.serverModified
                }
                UpNextReconcileOutcome(
                    queue = reconciled,
                    wasNotModified = false,
                    remoteServerModifiedMs = remoteServerModifiedMs,
                    remoteUpNextIsNewer = remoteUpNextIsNewer,
                )
            }
        }
    }

    suspend fun enrichAndReconcileEpisodes(
        queue: List<QueuedEpisodeEntity>,
        syncStartedMs: Long,
        flushedUncompletedProgressUuids: Set<String> = emptySet(),
        remoteUpNextIsNewer: Boolean = false,
        awaitingResumeReconcileUuidProvider: () -> String? = { null },
        prefetchedRemoteEpisodesByPodcast: Map<String, Map<String, UserPodcastEpisodeDto>> = emptyMap(),
    ): List<QueuedEpisodeEntity> {
        if (queue.isEmpty()) return emptyList()

        val uniquePodcasts = queue.map { it.podcastUuid }.filter { it.isNotBlank() }.distinct()
        val podcastsToFetch = uniquePodcasts.filterNot { it in prefetchedRemoteEpisodesByPodcast }
        val fetchSemaphore = Semaphore(MAX_CONCURRENT_PODCAST_FETCHES)
        val fetchedRemoteEpisodesByPodcast: Map<String, Map<String, UserPodcastEpisodeDto>> = coroutineScope {
            podcastsToFetch.map { podcastUuid ->
                async {
                    fetchSemaphore.withPermit {
                        val byEpisode = runCatching {
                            api.fetchUserPodcastEpisodes(podcastUuid).associateBy { it.uuid }
                        }.getOrDefault(emptyMap())
                        podcastUuid to byEpisode
                    }
                }
            }.awaitAll().toMap()
        }
        val remoteUserEpisodesByPodcast = prefetchedRemoteEpisodesByPodcast + fetchedRemoteEpisodesByPodcast

        // Resolve missing podcast/episode metadata outside localMutationMutex, handling sibling episodes cleanly
        val activeQueueUuids = queue.mapTo(HashSet(queue.size)) { it.uuid }
        for (ep in queue) {
            if (ep.podcastUuid.isBlank()) continue
            val needsMeta = ep.podcastTitle.isBlank() || ep.durationSec <= 0L || ep.enclosureUrl.isBlank()
            if (!needsMeta) continue

            var meta = podcastMetadataCache[ep.podcastUuid]
            if (meta == null &&
                ep.uuid !in episodeLookupAttemptedUuids &&
                ep.podcastUuid !in fullCatalogFetchedPodcasts
            ) {
                val singleMeta = runCatching { api.fetchPodcastMetadata(ep.podcastUuid, ep.uuid) }.getOrNull()
                if (singleMeta != null) {
                    episodeLookupAttemptedUuids.add(ep.uuid)
                    meta = singleMeta.copy(
                        episodes = singleMeta.episodes?.filter { it.uuid in activeQueueUuids },
                    )
                    podcastMetadataCache[ep.podcastUuid] = meta
                }
            }

            val metaEp = meta?.episodes?.firstOrNull { it.uuid == ep.uuid }
            val needsEpisodeFields = ep.durationSec <= 0L || ep.enclosureUrl.isBlank()
            if ((meta == null || (metaEp == null && needsEpisodeFields)) &&
                (ep.podcastUuid !in fullCatalogFetchedPodcasts || ep.uuid !in episodeLookupAttemptedUuids)
            ) {
                val fullMeta = runCatching { api.fetchPodcastMetadata(ep.podcastUuid, episodeUuid = null) }.getOrNull()
                if (fullMeta != null) {
                    fullCatalogFetchedPodcasts.add(ep.podcastUuid)
                    for (queued in queue) {
                        if (queued.podcastUuid == ep.podcastUuid) {
                            episodeLookupAttemptedUuids.add(queued.uuid)
                        }
                    }
                    val mergedEpisodes = (fullMeta.episodes.orEmpty() + meta?.episodes.orEmpty())
                        .filter { it.uuid in activeQueueUuids }
                        .distinctBy { it.uuid }
                    meta = fullMeta.copy(
                        title = fullMeta.title?.takeIf { it.isNotBlank() } ?: meta?.title,
                        episodes = mergedEpisodes,
                    )
                    podcastMetadataCache[ep.podcastUuid] = meta
                }
            }
        }

        var remotePositionSeek: Triple<String, Long, Boolean>? = null
        val remotelyCompletedUuids = mutableListOf<String>()
        val playbackBridge = playbackBridgeProvider()

        val reindexed = localMutationMutex.withLock {
            val currentQueue = localStore.getQueue()
            if (currentQueue.isEmpty()) return@withLock emptyList()
            val awaitingResumeReconcileUuid = awaitingResumeReconcileUuidProvider()

            val byUuid = currentQueue.associateBy { it.uuid }
            val feedByUuid = localStore.getFeed().associateBy { it.uuid }
            val currentOutbox = localStore.getOutboxEntries()

            val removedUuids = currentOutbox
                .filter {
                    it.type == OutboxActionType.UP_NEXT_REMOVE ||
                        it.type == OutboxActionType.EPISODE_MARK_PLAYED
                }
                .mapTo(mutableSetOf()) { it.episodeUuid }

            val pendingProgressUuids = currentOutbox
                .filter {
                    it.type == OutboxActionType.EPISODE_PROGRESS ||
                        it.type == OutboxActionType.EPISODE_MARK_PLAYED
                }
                .mapTo(mutableSetOf()) { it.episodeUuid }

            val orderedLive = currentQueue
                .filterNot { it.uuid in removedUuids }
                .toMutableList()

            replayPendingUpNextMutations(
                targetList = orderedLive,
                currentOutbox = currentOutbox,
                removedUuids = removedUuids,
                localByUuid = byUuid,
                feedByUuid = feedByUuid,
            )

            val updatedList = mutableListOf<QueuedEpisodeEntity>()
            for (live in orderedLive) {
                var podcastTitle = live.podcastTitle
                var durationSec = live.durationSec
                var enclosureUrl = live.enclosureUrl

                val meta = podcastMetadataCache[live.podcastUuid]
                if (meta != null) {
                    if (podcastTitle.isBlank() && !meta.title.isNullOrBlank()) {
                        podcastTitle = meta.title
                    }
                    val metaEp = meta.episodes?.firstOrNull { it.uuid == live.uuid }
                    if (durationSec <= 0L && metaEp?.duration != null && metaEp.duration > 0.0) {
                        durationSec = metaEp.duration.toLong()
                    }
                    if (enclosureUrl.isBlank() && !metaEp?.url.isNullOrBlank()) {
                        enclosureUrl = metaEp?.url.orEmpty()
                    }
                }

                val remoteState = remoteUserEpisodesByPodcast[live.podcastUuid]?.get(live.uuid)
                val remoteDurationSec = remoteState?.durationSecOrNull ?: 0L
                if (durationSec <= 0L && remoteDurationSec > 0L) {
                    durationSec = remoteDurationSec
                }

                val isActivelyPlaying = playbackBridge?.isActivelyPlaying(live.uuid) == true
                val remoteStatus = remoteState?.let { EpisodePlayingStatus.fromCode(it.playingStatus) }
                if (remoteStatus != null && remoteStatus != EpisodePlayingStatus.COMPLETED) {
                    clearReplayGrace(live.uuid)
                }
                val isWithinReplayGrace = isWithinReplayGrace(live.uuid, syncStartedMs)
                val hasNewerLocalProgress = live.uuid in pendingProgressUuids ||
                    live.uuid in flushedUncompletedProgressUuids ||
                    isWithinReplayGrace ||
                    live.localModifiedAtMs > syncStartedMs

                var playedUpToMs = live.playedUpToMs
                var playingStatus = live.playingStatus
                var localModifiedAtMs = live.localModifiedAtMs

                if (remoteState != null && remoteStatus != null && !hasNewerLocalProgress) {
                    if (remoteStatus == EpisodePlayingStatus.COMPLETED) {
                        remotelyCompletedUuids.add(live.uuid)
                        continue
                    }

                    val canApplyRemotePosition = !isActivelyPlaying || live.uuid == awaitingResumeReconcileUuid
                    if (canApplyRemotePosition) {
                        val remotePosMs = remoteState.playedUpToMsOrNull ?: 0L
                        val positionDiffers = abs(remotePosMs - playedUpToMs) > POSITION_RECONCILE_THRESHOLD_MS
                        if (positionDiffers) {
                            playedUpToMs = remotePosMs
                        }
                        if (updatedList.isEmpty()) {
                            if (!isActivelyPlaying) {
                                remotePositionSeek = Triple(live.uuid, playedUpToMs, false)
                            } else if (live.uuid == awaitingResumeReconcileUuid && positionDiffers) {
                                remotePositionSeek = Triple(live.uuid, remotePosMs, true)
                            }
                        }
                        playingStatus = remoteStatus.code
                        localModifiedAtMs = 0L
                    }
                } else if (!hasNewerLocalProgress) {
                    localModifiedAtMs = 0L
                }

                updatedList.add(
                    live.copy(
                        podcastTitle = podcastTitle,
                        durationSec = durationSec,
                        enclosureUrl = enclosureUrl,
                        playedUpToMs = playedUpToMs,
                        playingStatus = playingStatus,
                        localModifiedAtMs = localModifiedAtMs,
                    ),
                )
            }

            val indexed = updatedList.mapIndexed { idx, item -> item.copy(queuePosition = idx) }
            localStore.replaceQueue(indexed)

            for (completedUuid in remotelyCompletedUuids) {
                val prevEp = byUuid[completedUuid]
                val remoteDur = remoteUserEpisodesByPodcast[prevEp?.podcastUuid]?.get(completedUuid)?.durationSecOrNull
                    ?.takeIf { it > 0L }
                val completedDurationSec = remoteDur ?: prevEp?.durationSec ?: 0L
                localStore.updateFeedPlaybackState(
                    uuid = completedUuid,
                    playedUpToMs = completedDurationSec * 1000L,
                    durationSec = completedDurationSec,
                    playingStatus = EpisodePlayingStatus.COMPLETED.code,
                )
            }
            for (item in indexed) {
                val feedMatch = feedByUuid[item.uuid]
                if (feedMatch != null &&
                    (
                        feedMatch.playedUpToMs != item.playedUpToMs ||
                            feedMatch.playingStatus != item.playingStatus ||
                            (item.durationSec > 0L && feedMatch.durationSec != item.durationSec)
                        )
                ) {
                    localStore.updateFeedPlaybackState(
                        uuid = item.uuid,
                        playedUpToMs = item.playedUpToMs,
                        durationSec = item.durationSec,
                        playingStatus = item.playingStatus,
                    )
                }
            }

            indexed
        }

        for (completedUuid in remotelyCompletedUuids) {
            downloadController.deleteEpisodeFiles(completedUuid)
        }
        remotePositionSeek?.let { (uuid, posMs, forceWhilePlaying) ->
            playbackBridge?.onRemotePositionUpdated(uuid, posMs, forceWhilePlaying = forceWhilePlaying)
        }

        return reindexed
    }

    private fun replayPendingUpNextMutations(
        targetList: MutableList<QueuedEpisodeEntity>,
        currentOutbox: List<SyncOutboxEntity>,
        removedUuids: Set<String>,
        localByUuid: Map<String, QueuedEpisodeEntity>,
        feedByUuid: Map<String, FeedEpisodeEntity>,
    ) {
        for (pending in currentOutbox) {
            if (pending.episodeUuid in removedUuids) continue
            if (pending.type != OutboxActionType.UP_NEXT_PLAY_NOW &&
                pending.type != OutboxActionType.UP_NEXT_PLAY_NEXT &&
                pending.type != OutboxActionType.UP_NEXT_PLAY_LAST
            ) {
                continue
            }
            val resolved = targetList.firstOrNull { it.uuid == pending.episodeUuid }
                ?: localByUuid[pending.episodeUuid]
                ?: feedByUuid[pending.episodeUuid]?.let(resolveFeedEpisodeToQueued)
                ?: buildQueuedEpisodeFromOutboxSnapshot(pending)
            targetList.removeAll { it.uuid == resolved.uuid }
            when (pending.type) {
                OutboxActionType.UP_NEXT_PLAY_NOW -> targetList.add(0, resolved)
                OutboxActionType.UP_NEXT_PLAY_NEXT -> {
                    val insertIdx = if (targetList.isEmpty()) 0 else 1
                    targetList.add(insertIdx, resolved)
                }
                OutboxActionType.UP_NEXT_PLAY_LAST -> targetList.add(resolved)
                else -> Unit
            }
        }
    }

    private fun buildQueuedEpisodeFromOutboxSnapshot(entry: SyncOutboxEntity): QueuedEpisodeEntity =
        QueuedEpisodeEntity(
            uuid = entry.episodeUuid,
            queuePosition = 0,
            podcastUuid = entry.podcastUuid,
            title = entry.title.orEmpty(),
            enclosureUrl = entry.enclosureUrl.orEmpty(),
            publishedIso = entry.publishedIso.orEmpty(),
            durationSec = entry.durationSec,
            playedUpToMs = (entry.positionSec.coerceAtLeast(0L)) * 1000L,
            playingStatus = entry.playingStatus,
            artworkUrl = entry.podcastUuid.takeIf { it.isNotBlank() }?.let { api.podcastArtworkUrl(it) },
        )

    companion object {
        private const val POSITION_RECONCILE_THRESHOLD_MS = 2_000L
        private const val MAX_CONCURRENT_PODCAST_FETCHES = 4
        internal const val STALE_OUTBOX_CHECK_AGE_MS = 5_000L
    }
}
