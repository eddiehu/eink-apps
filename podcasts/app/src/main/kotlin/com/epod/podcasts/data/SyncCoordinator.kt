package com.epod.podcasts.data

import com.epod.podcasts.api.AuthSession
import com.epod.podcasts.api.AuthStore
import com.epod.podcasts.api.EpisodePlayingStatus
import com.epod.podcasts.api.EpisodeSyncRequest
import com.epod.podcasts.api.PocketCastsApi
import com.epod.podcasts.api.PocketCastsConstants
import com.epod.podcasts.api.UpNextChangeDto
import com.epod.podcasts.api.UpNextPayload
import com.epod.podcasts.api.UpNextSyncRequest
import com.epod.podcasts.api.UpNextSyncResult
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

sealed interface SyncStatus {
    data object Idle : SyncStatus
    data object Syncing : SyncStatus
    data class Synced(val epochMs: Long) : SyncStatus
    data class Offline(val pendingActions: Int) : SyncStatus
    data class Error(val message: String) : SyncStatus
}

interface PlaybackSyncBridge {
    fun isActivelyPlaying(episodeUuid: String): Boolean
    suspend fun onActiveEpisodeChanged(episode: QueuedEpisodeEntity?, autoPlay: Boolean)
    suspend fun onRemotePositionUpdated(episodeUuid: String, positionMs: Long)
}

class SyncCoordinator(
    private val api: PocketCastsApi,
    private val authStore: AuthStore,
    private val localStore: PodcastLocalStore,
    private val appPreferences: AppPreferences,
    private val downloadController: EpisodeDownloadController,
    private val networkMonitor: NetworkMonitor,
    private val scope: CoroutineScope,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val clockMs: () -> Long = { System.currentTimeMillis() },
) {
    private val syncMutex = Mutex()
    private val localMutationMutex = Mutex()

    @Volatile
    var playbackBridge: PlaybackSyncBridge? = null

    private val _syncStatusFlow = MutableStateFlow<SyncStatus>(
        appPreferences.lastSyncEpochMsFlow.value?.let { SyncStatus.Synced(it) } ?: SyncStatus.Idle,
    )
    val syncStatusFlow: StateFlow<SyncStatus> = _syncStatusFlow.asStateFlow()

    val queueFlow: StateFlow<List<QueuedEpisodeEntity>> = localStore.observeQueue()
        .stateIn(scope, SharingStarted.Eagerly, emptyList())

    val nowPlayingFlow: StateFlow<QueuedEpisodeEntity?> = localStore.observeQueue()
        .map { it.firstOrNull() }
        .stateIn(scope, SharingStarted.Eagerly, null)

    init {
        // Automatically flush offline outbox when MuditaOS Offline+ / Wi-Fi reconnects.
        var wasConnected = networkMonitor.isOnline
        scope.launch(ioDispatcher) {
            networkMonitor.networkStateFlow.collect { state ->
                val becameOnline = !wasConnected && state.isConnected
                wasConnected = state.isConnected
                if (becameOnline && authStore.isLoggedIn) {
                    syncNow()
                } else if (!state.isConnected && authStore.isLoggedIn) {
                    val pending = localStore.getOutboxEntries().size
                    _syncStatusFlow.value = SyncStatus.Offline(pending)
                }
            }
        }
    }

    suspend fun signIn(email: String, password: String): Result<AuthSession> = withContext(ioDispatcher) {
        runCatching {
            val session = api.login(email, password)
            appPreferences.resetSyncState()
            syncNow().getOrThrow()
            session
        }
    }

    suspend fun signOut() = withContext(ioDispatcher) {
        syncMutex.withLock {
            playbackBridge?.onActiveEpisodeChanged(null, autoPlay = false)
            authStore.clear()
            appPreferences.resetSyncState()
            downloadController.deleteAllDownloads()
            localStore.clearAllUserData()
            _syncStatusFlow.value = SyncStatus.Idle
        }
    }

    fun triggerSyncAsync(): Job {
        return scope.launch(ioDispatcher) {
            syncNow()
        }
    }

    /**
     * Tap-to-play semantics matching Pocket Casts Up Next:
     * Given `[A, B, C, D]` (`A` at index 0) and user taps `C`:
     * `C` moves to index 0 (Now Playing) and `A` is bumped to index 1 (`[C, A, B, D]`).
     */
    suspend fun playEpisode(uuid: String) = withContext(ioDispatcher) {
        val targetEpisode = localMutationMutex.withLock {
            val currentQueue = localStore.getQueue()
            val chosen = currentQueue.firstOrNull { it.uuid == uuid } ?: return@withLock null
            if (currentQueue.firstOrNull()?.uuid == uuid) {
                return@withLock chosen
            }

            val reordered = buildList {
                add(chosen)
                for (ep in currentQueue) {
                    if (ep.uuid != uuid) add(ep)
                }
            }.mapIndexed { index, ep -> ep.copy(queuePosition = index) }

            localStore.replaceQueue(reordered)

            val now = clockMs()
            localStore.deleteOutboxForEpisode(
                episodeUuid = uuid,
                types = listOf(
                    OutboxActionType.UP_NEXT_PLAY_NOW,
                    OutboxActionType.UP_NEXT_PLAY_NEXT,
                    OutboxActionType.UP_NEXT_REMOVE,
                ),
            )
            localStore.addOutboxEntry(
                SyncOutboxEntity(
                    type = OutboxActionType.UP_NEXT_PLAY_NOW,
                    episodeUuid = chosen.uuid,
                    podcastUuid = chosen.podcastUuid,
                    title = chosen.title,
                    enclosureUrl = chosen.enclosureUrl,
                    publishedIso = chosen.publishedIso,
                    clientModifiedMs = now,
                ),
            )
            reordered.first()
        } ?: return@withContext

        playbackBridge?.onActiveEpisodeChanged(targetEpisode, autoPlay = true)
        downloadController.reconcileWithQueue(localStore.getQueue())
        triggerSyncAsync()
    }

    /**
     * Marks `uuid` as played (`EpisodePlayingStatus.COMPLETED = 3`), removes it from Up Next,
     * immediately deletes its local `.audio` / `.part` file, advances Now Playing to the new index 0,
     * records outbox mutations, and triggers immediate sync.
     */
    suspend fun markPlayedAndAdvance(
        uuid: String,
        autoPlayNext: Boolean,
    ): QueuedEpisodeEntity? = withContext(ioDispatcher) {
        val (wasIndexZero, nextNowPlaying, updatedQueue) = localMutationMutex.withLock {
            val currentQueue = localStore.getQueue()
            val finishedEpisode = currentQueue.firstOrNull { it.uuid == uuid }
                ?: return@withLock Triple(false, currentQueue.firstOrNull(), currentQueue)
            val wasFirst = currentQueue.firstOrNull()?.uuid == uuid

            val remaining = currentQueue
                .filterNot { it.uuid == uuid }
                .mapIndexed { idx, ep -> ep.copy(queuePosition = idx) }

            localStore.replaceQueue(remaining)

            val now = clockMs()
            val effectiveDurationSec = finishedEpisode.durationSec.coerceAtLeast(
                finishedEpisode.playedUpToMs / 1000L,
            )

            // Replace any stale progress/play-now outbox entries for this episode with final PLAYED + REMOVE
            localStore.deleteOutboxForEpisode(
                episodeUuid = uuid,
                types = OutboxActionType.entries,
            )
            localStore.addOutboxEntry(
                SyncOutboxEntity(
                    type = OutboxActionType.EPISODE_MARK_PLAYED,
                    episodeUuid = finishedEpisode.uuid,
                    podcastUuid = finishedEpisode.podcastUuid,
                    title = finishedEpisode.title,
                    enclosureUrl = finishedEpisode.enclosureUrl,
                    publishedIso = finishedEpisode.publishedIso,
                    positionSec = effectiveDurationSec,
                    durationSec = effectiveDurationSec,
                    playingStatus = EpisodePlayingStatus.COMPLETED.code,
                    clientModifiedMs = now,
                ),
            )
            localStore.addOutboxEntry(
                SyncOutboxEntity(
                    type = OutboxActionType.UP_NEXT_REMOVE,
                    episodeUuid = finishedEpisode.uuid,
                    podcastUuid = finishedEpisode.podcastUuid,
                    title = finishedEpisode.title,
                    enclosureUrl = finishedEpisode.enclosureUrl,
                    publishedIso = finishedEpisode.publishedIso,
                    clientModifiedMs = now + 1L,
                ),
            )

            Triple(wasFirst, remaining.firstOrNull(), remaining)
        }

        downloadController.deleteEpisodeFiles(uuid)
        downloadController.reconcileWithQueue(updatedQueue)

        if (wasIndexZero) {
            playbackBridge?.onActiveEpisodeChanged(nextNowPlaying, autoPlay = autoPlayNext)
        }

        triggerSyncAsync()
        nextNowPlaying
    }

    /**
     * Records local playback position immediately in SQLite and coalesces outbox progress entries.
     */
    suspend fun recordPlaybackProgress(
        uuid: String,
        positionMs: Long,
        durationMs: Long = 0L,
        flushRemote: Boolean = false,
    ) = withContext(ioDispatcher) {
        val clampedPosMs = positionMs.coerceAtLeast(0L)
        localMutationMutex.withLock {
            val existing = localStore.getEpisode(uuid) ?: return@withLock
            val now = clockMs()
            val durationSec = if (durationMs > 0L) {
                durationMs / 1000L
            } else {
                existing.durationSec
            }
            val status = if (clampedPosMs > 0L) {
                EpisodePlayingStatus.IN_PROGRESS.code
            } else {
                existing.playingStatus
            }

            localStore.updatePlaybackProgress(
                uuid = uuid,
                playedUpToMs = clampedPosMs,
                durationSec = durationSec,
                playingStatus = status,
                modifiedAtMs = now,
            )

            // Coalesce pending progress updates per episode so offline listening keeps the outbox compact.
            localStore.deleteOutboxForEpisode(uuid, listOf(OutboxActionType.EPISODE_PROGRESS))
            localStore.addOutboxEntry(
                SyncOutboxEntity(
                    type = OutboxActionType.EPISODE_PROGRESS,
                    episodeUuid = uuid,
                    podcastUuid = existing.podcastUuid,
                    title = existing.title,
                    enclosureUrl = existing.enclosureUrl,
                    publishedIso = existing.publishedIso,
                    positionSec = clampedPosMs / 1000L,
                    durationSec = durationSec,
                    playingStatus = status,
                    clientModifiedMs = now,
                ),
            )
        }

        if (flushRemote) {
            triggerSyncAsync()
        }
    }

    suspend fun syncNow(): Result<Unit> = withContext(ioDispatcher) {
        syncMutex.withLock {
            if (!authStore.isLoggedIn) {
                _syncStatusFlow.value = SyncStatus.Idle
                return@withLock Result.success(Unit)
            }
            if (!networkMonitor.isOnline) {
                val pending = localStore.getOutboxEntries().size
                _syncStatusFlow.value = SyncStatus.Offline(pending)
                return@withLock Result.success(Unit)
            }

            _syncStatusFlow.value = SyncStatus.Syncing
            val syncStartedMs = clockMs()

            runCatching {
                val previousIndexZeroUuid = localStore.getQueue().firstOrNull()?.uuid

                // 1. Flush episode progress & mark-played outbox actions first
                flushEpisodeOutbox()

                // 2. Flush Up Next queue changes and merge authoritative server queue
                val queueAfterUpNext = flushAndReconcileUpNext()

                // 3. Enrich missing podcast titles/durations and reconcile remote playedUpTo positions
                val fullyReconciledQueue = enrichAndReconcileEpisodes(queueAfterUpNext, syncStartedMs)

                // 4. Prune removed/played audio files and enqueue downloads for 0..N
                downloadController.reconcileWithQueue(fullyReconciledQueue)

                // 5. Notify playback engine if index 0 changed due to remote queue edits
                val newIndexZero = fullyReconciledQueue.firstOrNull()
                if (newIndexZero?.uuid != previousIndexZeroUuid &&
                    (previousIndexZeroUuid == null || playbackBridge?.isActivelyPlaying(previousIndexZeroUuid) != true)
                ) {
                    playbackBridge?.onActiveEpisodeChanged(newIndexZero, autoPlay = false)
                }

                val finishedMs = clockMs()
                appPreferences.setLastSyncEpochMs(finishedMs)
                _syncStatusFlow.value = SyncStatus.Synced(finishedMs)
            }.onFailure { err ->
                val pending = localStore.getOutboxEntries().size
                _syncStatusFlow.value = if (!networkMonitor.isOnline) {
                    SyncStatus.Offline(pending)
                } else {
                    SyncStatus.Error(err.message ?: "Sync failed")
                }
            }
        }
    }

    private suspend fun flushEpisodeOutbox() {
        val outbox = localStore.getOutboxEntries().filter {
            it.type == OutboxActionType.EPISODE_PROGRESS || it.type == OutboxActionType.EPISODE_MARK_PLAYED
        }
        for (entry in outbox) {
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
            localStore.deleteOutboxEntries(listOf(entry.id))
        }
    }

    private suspend fun flushAndReconcileUpNext(): List<QueuedEpisodeEntity> {
        val upNextOutbox = localStore.getOutboxEntries().filter {
            it.type == OutboxActionType.UP_NEXT_PLAY_NOW ||
                it.type == OutboxActionType.UP_NEXT_PLAY_NEXT ||
                it.type == OutboxActionType.UP_NEXT_REMOVE
        }

        val changes = upNextOutbox.map { entry ->
            val actionCode = when (entry.type) {
                OutboxActionType.UP_NEXT_PLAY_NOW -> PocketCastsConstants.UP_NEXT_ACTION_PLAY_NOW
                OutboxActionType.UP_NEXT_PLAY_NEXT -> PocketCastsConstants.UP_NEXT_ACTION_PLAY_NEXT
                OutboxActionType.UP_NEXT_REMOVE -> PocketCastsConstants.UP_NEXT_ACTION_REMOVE
                else -> PocketCastsConstants.UP_NEXT_ACTION_PLAY_NOW
            }
            UpNextChangeDto(
                action = actionCode,
                modified = entry.clientModifiedMs,
                uuid = entry.episodeUuid,
                title = entry.title,
                url = entry.enclosureUrl,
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
            localStore.deleteOutboxEntries(upNextOutbox.map { it.id })
        }

        return when (result) {
            is UpNextSyncResult.NotModified -> localStore.getQueue()
            is UpNextSyncResult.Success -> {
                val response = result.response
                val currentLocal = localStore.getQueue()
                val localByUuid = currentLocal.associateBy { it.uuid }

                val shouldApplyServerList = existingServerModified == 0L ||
                    response.hasChanged(existingServerModified) ||
                    response.episodes != null

                if (!shouldApplyServerList) {
                    return currentLocal
                }

                // Check for episodes removed during this sync cycle locally (e.g. concurrent markPlayed)
                val concurrentlyRemovedUuids = localStore.getOutboxEntries()
                    .filter { it.type == OutboxActionType.UP_NEXT_REMOVE }
                    .mapTo(mutableSetOf()) { it.episodeUuid }

                val merged = response.episodes.orEmpty()
                    .filterNot { it.uuid in concurrentlyRemovedUuids }
                    .mapIndexed { idx, remoteEp ->
                        val prev = localByUuid[remoteEp.uuid]
                        val podcastUuid = remoteEp.podcast ?: prev?.podcastUuid.orEmpty()
                        QueuedEpisodeEntity(
                            uuid = remoteEp.uuid,
                            queuePosition = idx,
                            podcastUuid = podcastUuid,
                            podcastTitle = prev?.podcastTitle.orEmpty(),
                            title = remoteEp.title?.takeIf { it.isNotBlank() } ?: prev?.title.orEmpty(),
                            enclosureUrl = remoteEp.url?.takeIf { it.isNotBlank() } ?: prev?.enclosureUrl.orEmpty(),
                            publishedIso = remoteEp.published ?: prev?.publishedIso.orEmpty(),
                            durationSec = prev?.durationSec ?: 0L,
                            playedUpToMs = prev?.playedUpToMs ?: 0L,
                            playingStatus = prev?.playingStatus ?: EpisodePlayingStatus.NOT_PLAYED.code,
                            localModifiedAtMs = prev?.localModifiedAtMs ?: 0L,
                            downloadStatus = prev?.downloadStatus ?: DownloadStatus.PENDING,
                            downloadProgressPct = prev?.downloadProgressPct ?: 0,
                            localAudioPath = prev?.localAudioPath,
                            artworkUrl = prev?.artworkUrl ?: podcastUuid.takeIf { it.isNotBlank() }?.let {
                                api.podcastArtworkUrl(it)
                            },
                            showNotesHtml = prev?.showNotesHtml,
                        )
                    }.toMutableList()

                // Upstream safety invariant: if an episode is actively playing right now, keep it at index 0.
                val activeLocal = currentLocal.firstOrNull { playbackBridge?.isActivelyPlaying(it.uuid) == true }
                if (activeLocal != null && merged.firstOrNull()?.uuid != activeLocal.uuid &&
                    activeLocal.uuid !in concurrentlyRemovedUuids
                ) {
                    merged.removeAll { it.uuid == activeLocal.uuid }
                    merged.add(0, activeLocal)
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

                val indexed = merged.mapIndexed { idx, ep -> ep.copy(queuePosition = idx) }
                localMutationMutex.withLock {
                    localStore.replaceQueue(indexed)
                }
                if (response.serverModified != 0L) {
                    appPreferences.upNextServerModified = response.serverModified
                }
                indexed
            }
        }
    }

    private suspend fun enrichAndReconcileEpisodes(
        queue: List<QueuedEpisodeEntity>,
        syncStartedMs: Long,
    ): List<QueuedEpisodeEntity> {
        if (queue.isEmpty()) return emptyList()

        val podcastMetadataCache = mutableMapOf<String, com.epod.podcasts.api.PodcastCacheInfoDto?>()
        val remoteUserEpisodesByPodcast = mutableMapOf<String, Map<String, com.epod.podcasts.api.UserPodcastEpisodeDto>>()

        val uniquePodcasts = queue.map { it.podcastUuid }.filter { it.isNotBlank() }.distinct()
        for (podcastUuid in uniquePodcasts) {
            remoteUserEpisodesByPodcast[podcastUuid] = runCatching {
                api.fetchUserPodcastEpisodes(podcastUuid).associateBy { it.uuid }
            }.getOrDefault(emptyMap())
        }

        val pendingOutboxEpisodes = localStore.getOutboxEntries()
            .filter {
                it.type == OutboxActionType.EPISODE_PROGRESS ||
                    it.type == OutboxActionType.EPISODE_MARK_PLAYED
            }
            .mapTo(mutableSetOf()) { it.episodeUuid }

        val updatedList = mutableListOf<QueuedEpisodeEntity>()
        val remotelyCompletedUuids = mutableListOf<QueuedEpisodeEntity>()

        for (ep in queue) {
            // Re-read freshest local snapshot so in-flight playback ticks aren't overwritten
            val latestLocal = localStore.getEpisode(ep.uuid) ?: ep
            var podcastTitle = latestLocal.podcastTitle
            var durationSec = latestLocal.durationSec
            var enclosureUrl = latestLocal.enclosureUrl

            if (latestLocal.podcastUuid.isNotBlank() &&
                (podcastTitle.isBlank() || durationSec <= 0L || enclosureUrl.isBlank())
            ) {
                val meta = podcastMetadataCache.getOrPut(latestLocal.podcastUuid) {
                    runCatching { api.fetchPodcastMetadata(latestLocal.podcastUuid, latestLocal.uuid) }.getOrNull()
                }
                if (meta != null) {
                    if (podcastTitle.isBlank() && !meta.title.isNullOrBlank()) {
                        podcastTitle = meta.title
                    }
                    val metaEp = meta.episodes?.firstOrNull { it.uuid == latestLocal.uuid }
                    if (durationSec <= 0L && metaEp?.duration != null && metaEp.duration > 0.0) {
                        durationSec = metaEp.duration.toLong()
                    }
                    if (enclosureUrl.isBlank() && !metaEp?.url.isNullOrBlank()) {
                        enclosureUrl = metaEp?.url.orEmpty()
                    }
                }
            }

            val remoteState = remoteUserEpisodesByPodcast[latestLocal.podcastUuid]?.get(latestLocal.uuid)
            if (durationSec <= 0L && (remoteState?.duration ?: 0L) > 0L) {
                durationSec = remoteState?.duration ?: 0L
            }

            val isActivelyPlaying = playbackBridge?.isActivelyPlaying(latestLocal.uuid) == true
            val hasNewerLocalProgress = latestLocal.uuid in pendingOutboxEpisodes ||
                latestLocal.localModifiedAtMs > syncStartedMs

            var playedUpToMs = latestLocal.playedUpToMs
            var playingStatus = latestLocal.playingStatus
            var localModifiedAtMs = latestLocal.localModifiedAtMs

            if (remoteState != null && !isActivelyPlaying && !hasNewerLocalProgress) {
                val remoteStatus = EpisodePlayingStatus.fromCode(remoteState.playingStatus)
                if (remoteStatus == EpisodePlayingStatus.COMPLETED) {
                    remotelyCompletedUuids.add(latestLocal)
                    continue
                }

                val remotePosMs = (remoteState.playedUpTo ?: 0L).coerceAtLeast(0L) * 1000L
                if (kotlin.math.abs(remotePosMs - playedUpToMs) > POSITION_RECONCILE_THRESHOLD_MS) {
                    playedUpToMs = remotePosMs
                    if (updatedList.isEmpty()) {
                        // Index 0 position changed remotely while paused -> seek player cleanly
                        playbackBridge?.onRemotePositionUpdated(latestLocal.uuid, remotePosMs)
                    }
                }
                playingStatus = remoteStatus.code
                localModifiedAtMs = 0L
            } else if (!hasNewerLocalProgress) {
                localModifiedAtMs = 0L
            }

            updatedList.add(
                latestLocal.copy(
                    podcastTitle = podcastTitle,
                    durationSec = durationSec,
                    enclosureUrl = enclosureUrl,
                    playedUpToMs = playedUpToMs,
                    playingStatus = playingStatus,
                    localModifiedAtMs = localModifiedAtMs,
                ),
            )
        }

        for (completed in remotelyCompletedUuids) {
            downloadController.deleteEpisodeFiles(completed.uuid)
        }

        val reindexed = updatedList.mapIndexed { idx, item -> item.copy(queuePosition = idx) }
        localMutationMutex.withLock {
            localStore.replaceQueue(reindexed)
        }
        return reindexed
    }

    companion object {
        private const val POSITION_RECONCILE_THRESHOLD_MS = 2_000L
    }
}
