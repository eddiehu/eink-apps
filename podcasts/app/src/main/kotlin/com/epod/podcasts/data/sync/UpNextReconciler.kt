package com.epod.podcasts.data.sync

import com.epod.podcasts.api.EpisodePlayingStatus
import com.epod.podcasts.api.EpisodeSyncRequest
import com.epod.podcasts.api.PocketCastsApi
import com.epod.podcasts.api.PocketCastsApiClient
import com.epod.podcasts.api.PocketCastsApiException
import com.epod.podcasts.api.PocketCastsConstants
import com.epod.podcasts.api.PodcastCacheInfoDto
import com.epod.podcasts.api.UpNextChangeDto
import com.epod.podcasts.api.UpNextChangeEpisodeDto
import com.epod.podcasts.api.UpNextPayload
import com.epod.podcasts.api.UpNextSyncRequest
import com.epod.podcasts.api.UpNextSyncResult
import com.epod.podcasts.api.UserPodcastEpisodeDto
import com.epod.podcasts.api.normalizeServerTimestampMs
import java.io.IOException
import kotlin.coroutines.cancellation.CancellationException
import kotlin.math.abs
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import kotlinx.serialization.encodeToString
import com.epod.podcasts.data.db.AppPreferences
import com.epod.podcasts.data.db.DownloadStatus
import com.epod.podcasts.data.db.FeedEpisodeEntity
import com.epod.podcasts.data.db.OutboxActionType
import com.epod.podcasts.data.db.PodcastLocalStore
import com.epod.podcasts.data.db.QueuedEpisodeEntity
import com.epod.podcasts.data.db.SyncOutboxEntity
import com.epod.podcasts.data.media.EpisodeDownloadController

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

internal data class EpisodeEnrichOutcome(
    val queue: List<QueuedEpisodeEntity>,
    val hadPartialFetchFailure: Boolean = false,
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

    suspend fun flushEpisodeOutbox(
        awaitingResumeReconcileUuid: String? = null,
        lastSuccessfulSyncEpochMs: Long = 0L,
    ): FlushedOutboxSnapshot {
        val outbox = localStore.getOutboxEntries().filter {
            it.type == OutboxActionType.EPISODE_PROGRESS ||
                it.type == OutboxActionType.EPISODE_MARK_PLAYED ||
                it.type == OutboxActionType.EPISODE_MARK_UNPLAYED
        }
        val uncompletedProgressByUuid = linkedMapOf<String, SyncOutboxEntity>()
        val completedDurationsByUuid = linkedMapOf<String, Long>()
        val prefetchedByPodcast = mutableMapOf<String, Map<String, UserPodcastEpisodeDto>>()
        val failedPrefetchPodcasts = HashSet<String>()
        for (entry in outbox) {
            if (entry.podcastUuid.isBlank()) {
                // Retain entries missing podcastUuid for later backfill instead of silently deleting them.
                continue
            }

            val isCompletedEntry = entry.type == OutboxActionType.EPISODE_MARK_PLAYED ||
                entry.playingStatus == EpisodePlayingStatus.COMPLETED.code
            // Explicit EPISODE_MARK_UNPLAYED intentionally bypasses STALE_OUTBOX_CHECK_AGE_MS remote-COMPLETED
            // discard so an explicit offline "Mark Unplayed" is never silently dropped against remote COMPLETED.
            if (!isCompletedEntry && entry.type == OutboxActionType.EPISODE_PROGRESS) {
                val nowMs = clockMs()
                val ageMs = nowMs - entry.clientModifiedMs
                if (ageMs >= STALE_OUTBOX_CHECK_AGE_MS && !isWithinReplayGrace(entry.episodeUuid, nowMs)) {
                    if (entry.podcastUuid in failedPrefetchPodcasts) {
                        continue
                    }
                    var remoteEpisodes = prefetchedByPodcast[entry.podcastUuid]
                    if (remoteEpisodes == null) {
                        val fetchResult = runCatching {
                            api.fetchUserPodcastEpisodes(entry.podcastUuid).associateBy { it.uuid }
                        }.onFailure { if (it is CancellationException) throw it }
                        val fetched = fetchResult.getOrNull()
                        if (fetched == null) {
                            failedPrefetchPodcasts.add(entry.podcastUuid)
                            // Do not push stale progress when remote prefetch failed; retry safely later.
                            continue
                        }
                        prefetchedByPodcast[entry.podcastUuid] = fetched
                        remoteEpisodes = fetched
                    }
                    val remoteEp = remoteEpisodes[entry.episodeUuid]
                    val remoteStatus = remoteEp?.playingStatus?.let { EpisodePlayingStatus.fromCode(it) }
                    if (remoteStatus == EpisodePlayingStatus.COMPLETED) {
                        localMutationMutex.withLock {
                            localStore.deleteOutboxEntries(listOf(entry.id))
                        }
                        continue
                    }
                    if (remoteStatus == EpisodePlayingStatus.IN_PROGRESS) {
                        val remotePosMs = remoteEp.playedUpToMsOrNull
                        val localPosMs = entry.positionSec.coerceAtLeast(0L) * 1000L
                        val positionDiffers = remotePosMs != null &&
                            abs(remotePosMs - localPosMs) > POSITION_RECONCILE_THRESHOLD_MS
                        val predatesLastSyncOrAwaitingResume = entry.episodeUuid == awaitingResumeReconcileUuid ||
                            (lastSuccessfulSyncEpochMs > 0L && entry.clientModifiedMs <= lastSuccessfulSyncEpochMs)
                        if (positionDiffers && predatesLastSyncOrAwaitingResume) {
                            localMutationMutex.withLock {
                                localStore.deleteOutboxEntries(listOf(entry.id))
                            }
                            continue
                        }
                    }
                }
            }

            try {
                api.updateEpisodeProgress(
                    EpisodeSyncRequest(
                        uuid = entry.episodeUuid,
                        podcast = entry.podcastUuid,
                        position = entry.positionSec,
                        duration = entry.durationSec,
                        status = entry.playingStatus,
                    ),
                )
            } catch (e: PocketCastsApiException) {
                val isPermanentClientError = e.statusCode in 400..499 &&
                    e.statusCode != 401 &&
                    e.statusCode != 403 &&
                    e.statusCode != 408 &&
                    e.statusCode != 429
                if (isPermanentClientError) {
                    // Quarantine/drop permanent 4xx poison entry so subsequent outbox entries continue syncing.
                    localMutationMutex.withLock {
                        localStore.deleteOutboxEntries(listOf(entry.id))
                    }
                    continue
                }
                throw e
            }
            if (isCompletedEntry) {
                uncompletedProgressByUuid.remove(entry.episodeUuid)
                completedDurationsByUuid[entry.episodeUuid] = entry.durationSec.coerceAtLeast(entry.positionSec)
            } else if (entry.type == OutboxActionType.EPISODE_PROGRESS ||
                entry.type == OutboxActionType.EPISODE_MARK_UNPLAYED
            ) {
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
            it.type in ALL_UP_NEXT_OUTBOX_TYPES
        }

        val changes = upNextOutbox.mapNotNull { entry ->
            if (entry.type == OutboxActionType.UP_NEXT_REPLACE) {
                val snapshot = decodeUpNextReplacePayload(entry.payloadJson)
                    .orEmpty()
                    .filter { it.uuid.isNotBlank() }
                if (snapshot.isEmpty()) {
                    null
                } else {
                    UpNextChangeDto(
                        action = PocketCastsConstants.UP_NEXT_ACTION_REPLACE,
                        modified = entry.clientModifiedMs,
                        uuid = null,
                        episodes = snapshot,
                    )
                }
            } else {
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
        val sentOutboxIds = upNextOutbox.mapTo(HashSet(upNextOutbox.size)) { it.id }

        return when (result) {
            is UpNextSyncResult.NotModified -> {
                if (sentOutboxIds.isNotEmpty()) {
                    localMutationMutex.withLock {
                        localStore.deleteOutboxEntries(sentOutboxIds.toList())
                    }
                }
                UpNextReconcileOutcome(
                    queue = localStore.getQueue(),
                    wasNotModified = true,
                    remoteServerModifiedMs = normalizeServerTimestampMs(existingServerModified),
                    remoteUpNextIsNewer = false,
                )
            }
            is UpNextSyncResult.Success -> {
                val response = result.response
                val serverEpisodes = response.episodes
                    ?: throw IOException("Up Next sync response missing episodes list")
                val remoteServerModifiedMs = normalizeServerTimestampMs(response.serverModified)
                val remoteUpNextIsNewer = remoteServerModifiedMs > 0L && remoteServerModifiedMs > lastLocalInteractionMs
                val reconciled = localMutationMutex.withLock {
                    localStore.withTransaction {
                        val currentLocal = localStore.getQueue()
                        val shouldApplyServerList = existingServerModified == 0L ||
                            response.hasChanged(existingServerModified) ||
                            response.episodes != null

                        if (!shouldApplyServerList) {
                            if (sentOutboxIds.isNotEmpty()) {
                                localStore.deleteOutboxEntries(sentOutboxIds.toList())
                            }
                            return@withTransaction currentLocal
                        }

                        val localByUuid = currentLocal.associateBy { it.uuid }
                        val feedByUuid = localStore.getFeed().associateBy { it.uuid }
                        val currentOutbox = localStore.getOutboxEntries().filterNot { it.id in sentOutboxIds }

                        val merged = serverEpisodes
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

                        // Re-apply concurrent local UP_NEXT_REPLACE / PLAY_* / REMOVE / MARK_PLAYED chronologically
                        val activeHeadRemovedOrExcludedByOutbox = replayPendingUpNextMutations(
                            targetList = merged,
                            currentOutbox = currentOutbox,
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
                            activeLocal.uuid !in activeHeadRemovedOrExcludedByOutbox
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
                        if (sentOutboxIds.isNotEmpty()) {
                            localStore.deleteOutboxEntries(sentOutboxIds.toList())
                        }
                        indexed
                    }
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
    ): EpisodeEnrichOutcome {
        if (queue.isEmpty()) return EpisodeEnrichOutcome(emptyList(), hadPartialFetchFailure = false)

        val uniquePodcasts = queue.map { it.podcastUuid }.filter { it.isNotBlank() }.distinct()
        val podcastsToFetch = uniquePodcasts.filterNot { it in prefetchedRemoteEpisodesByPodcast }
        val fetchSemaphore = Semaphore(MAX_CONCURRENT_PODCAST_FETCHES)
        val fetchResults: List<Pair<String, Map<String, UserPodcastEpisodeDto>?>> = coroutineScope {
            podcastsToFetch.map { podcastUuid ->
                async {
                    fetchSemaphore.withPermit {
                        val byEpisode = runCatching {
                            api.fetchUserPodcastEpisodes(podcastUuid).associateBy { it.uuid }
                        }.onFailure { if (it is CancellationException) throw it }.getOrNull()
                        podcastUuid to byEpisode
                    }
                }
            }.awaitAll()
        }
        val hadPartialFetchFailure = fetchResults.any { it.second == null }
        val fetchedRemoteEpisodesByPodcast = fetchResults.associate { (podId, episodes) ->
            podId to episodes.orEmpty()
        }
        val remoteUserEpisodesByPodcast = prefetchedRemoteEpisodesByPodcast + fetchedRemoteEpisodesByPodcast

        // Resolve missing podcast/episode metadata outside localMutationMutex, handling sibling episodes cleanly
        val activeQueueUuids = queue.mapTo(HashSet(queue.size)) { it.uuid }
        val failedFullCatalogPodcasts = HashSet<String>()
        for (ep in queue) {
            if (ep.podcastUuid.isBlank()) continue
            val needsMeta = ep.podcastTitle.isBlank() || ep.durationSec <= 0L || ep.enclosureUrl.isBlank()
            if (!needsMeta) continue
            if (ep.podcastUuid in failedFullCatalogPodcasts) continue

            var meta = podcastMetadataCache[ep.podcastUuid]
            if (meta == null &&
                ep.uuid !in episodeLookupAttemptedUuids &&
                ep.podcastUuid !in fullCatalogFetchedPodcasts
            ) {
                val singleMeta = runCatching { api.fetchPodcastMetadata(ep.podcastUuid, ep.uuid) }
                    .onFailure { if (it is CancellationException) throw it }
                    .getOrNull()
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
                val fullMeta = runCatching { api.fetchPodcastMetadata(ep.podcastUuid, episodeUuid = null) }
                    .onFailure { if (it is CancellationException) throw it }
                    .getOrNull()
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
                } else {
                    failedFullCatalogPodcasts.add(ep.podcastUuid)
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

            val pendingProgressUuids = currentOutbox
                .filter {
                    it.type == OutboxActionType.EPISODE_PROGRESS ||
                        it.type == OutboxActionType.EPISODE_MARK_PLAYED ||
                        it.type == OutboxActionType.EPISODE_MARK_UNPLAYED
                }
                .mapTo(mutableSetOf()) { it.episodeUuid }

            val updatedList = mutableListOf<QueuedEpisodeEntity>()
            for (live in currentQueue) {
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
                val remoteStatus = remoteState?.playingStatus?.let { EpisodePlayingStatus.fromCode(it) }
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

                    val remotePosMs = remoteState.playedUpToMsOrNull
                    val canApplyRemotePosition = !isActivelyPlaying || live.uuid == awaitingResumeReconcileUuid
                    if (canApplyRemotePosition && remotePosMs != null) {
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
            localStore.withTransaction {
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
            }

            indexed
        }

        for (completedUuid in remotelyCompletedUuids) {
            downloadController.deleteEpisodeFiles(completedUuid)
        }
        remotePositionSeek?.let { (uuid, posMs, forceWhilePlaying) ->
            playbackBridge?.onRemotePositionUpdated(uuid, posMs, forceWhilePlaying = forceWhilePlaying)
        }

        return EpisodeEnrichOutcome(
            queue = reindexed,
            hadPartialFetchFailure = hadPartialFetchFailure,
        )
    }

    /**
     * Replays pending Up Next outbox entries chronologically `(clientModifiedMs ASC, id ASC)`,
     * applying `UP_NEXT_REPLACE`, `UP_NEXT_PLAY_*`, `UP_NEXT_REMOVE`, and `EPISODE_MARK_PLAYED`
     * in exact order. Returns the set of episode UUIDs whose latest pending outbox mutation
     * explicitly removed them.
     */
    private fun replayPendingUpNextMutations(
        targetList: MutableList<QueuedEpisodeEntity>,
        currentOutbox: List<SyncOutboxEntity>,
        localByUuid: Map<String, QueuedEpisodeEntity>,
        feedByUuid: Map<String, FeedEpisodeEntity>,
    ): Set<String> {
        val chronological = currentOutbox.sortedWith(
            compareBy<SyncOutboxEntity> { it.clientModifiedMs }.thenBy { it.id },
        )
        val removedSet = mutableSetOf<String>()
        for (pending in chronological) {
            when (pending.type) {
                OutboxActionType.UP_NEXT_REPLACE -> {
                    val snapshot = decodeUpNextReplacePayload(pending.payloadJson)
                        .orEmpty()
                        .filter { it.uuid.isNotBlank() }
                    if (snapshot.isNotEmpty()) {
                        val currentByUuid = targetList.associateBy { it.uuid }
                        val snapshotUuids = snapshot.mapTo(HashSet(snapshot.size)) { it.uuid }
                        for (existing in targetList) {
                            if (existing.uuid !in snapshotUuids) {
                                removedSet.add(existing.uuid)
                            }
                        }
                        val rebuilt = snapshot.mapIndexed { idx, dto ->
                            removedSet.remove(dto.uuid)
                            val base = currentByUuid[dto.uuid]
                                ?: localByUuid[dto.uuid]
                                ?: feedByUuid[dto.uuid]?.let(resolveFeedEpisodeToQueued)
                            if (base != null) {
                                base.copy(queuePosition = idx)
                            } else {
                                buildQueuedEpisodeFromChangeEpisodeDto(dto, idx)
                            }
                        }
                        targetList.clear()
                        targetList.addAll(rebuilt)
                    }
                }
                OutboxActionType.UP_NEXT_REMOVE, OutboxActionType.EPISODE_MARK_PLAYED -> {
                    targetList.removeAll { it.uuid == pending.episodeUuid }
                    removedSet.add(pending.episodeUuid)
                }
                OutboxActionType.UP_NEXT_PLAY_NOW,
                OutboxActionType.UP_NEXT_PLAY_NEXT,
                OutboxActionType.UP_NEXT_PLAY_LAST,
                -> {
                    val resolved = targetList.firstOrNull { it.uuid == pending.episodeUuid }
                        ?: localByUuid[pending.episodeUuid]
                        ?: feedByUuid[pending.episodeUuid]?.let(resolveFeedEpisodeToQueued)
                        ?: buildQueuedEpisodeFromOutboxSnapshot(pending)
                    removedSet.remove(resolved.uuid)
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
                else -> Unit
            }
        }
        return removedSet
    }

    private fun buildQueuedEpisodeFromChangeEpisodeDto(
        dto: UpNextChangeEpisodeDto,
        index: Int,
    ): QueuedEpisodeEntity {
        val podcastUuid = dto.podcast?.trim().orEmpty()
        return QueuedEpisodeEntity(
            uuid = dto.uuid,
            queuePosition = index,
            podcastUuid = podcastUuid,
            title = dto.title.orEmpty(),
            enclosureUrl = dto.url.orEmpty(),
            publishedIso = dto.published.orEmpty(),
            artworkUrl = podcastUuid.takeIf { it.isNotBlank() }?.let { api.podcastArtworkUrl(it) },
        )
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

        private val outboxJson = PocketCastsApiClient.defaultJson()

        internal val ALL_UP_NEXT_OUTBOX_TYPES: List<OutboxActionType> = listOf(
            OutboxActionType.UP_NEXT_PLAY_NOW,
            OutboxActionType.UP_NEXT_PLAY_NEXT,
            OutboxActionType.UP_NEXT_PLAY_LAST,
            OutboxActionType.UP_NEXT_REMOVE,
            OutboxActionType.UP_NEXT_REPLACE,
        )

        internal fun encodeUpNextReplacePayload(episodes: List<UpNextChangeEpisodeDto>): String =
            outboxJson.encodeToString(episodes)

        internal fun decodeUpNextReplacePayload(payloadJson: String?): List<UpNextChangeEpisodeDto>? {
            val raw = payloadJson?.takeIf { it.isNotBlank() } ?: return null
            return runCatching {
                outboxJson.decodeFromString<List<UpNextChangeEpisodeDto>>(raw)
            }.getOrNull()
        }
    }
}
