package com.epod.podcasts.data

import com.epod.eink.system.NetworkMonitor
import com.epod.podcasts.api.AuthSession
import com.epod.podcasts.api.AuthStore
import com.epod.podcasts.api.EpisodePlayingStatus
import com.epod.podcasts.api.EpisodeSyncRequest
import com.epod.podcasts.api.NewReleaseEpisodeDto
import com.epod.podcasts.api.PocketCastsApi
import com.epod.podcasts.api.PocketCastsConstants
import com.epod.podcasts.api.PodcastCacheInfoDto
import com.epod.podcasts.api.UpNextChangeDto
import com.epod.podcasts.api.UpNextPayload
import com.epod.podcasts.api.UpNextSyncRequest
import com.epod.podcasts.api.UpNextSyncResult
import com.epod.podcasts.api.UserPodcastEpisodeDto
import java.util.concurrent.ConcurrentHashMap
import kotlin.coroutines.cancellation.CancellationException
import kotlin.math.abs
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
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
    suspend fun flushActiveEpisodeProgress(onlyIfLoadedUuid: String? = null) {}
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
    private val artworkRepository: MonochromeArtworkRepository? = null,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val clockMs: () -> Long = { System.currentTimeMillis() },
) {
    private val syncMutex = Mutex()
    private val localMutationMutex = Mutex()

    @Volatile
    var playbackBridge: PlaybackSyncBridge? = null

    @Volatile
    private var lastActiveUserUuid: String? =
        appPreferences.getSessionOwnerUserUuid()
            ?: authStore.currentSession?.uuid?.takeIf { it.isNotBlank() }?.also { sessionUuid ->
                appPreferences.setSessionOwnerUserUuid(sessionUuid)
            }

    @Volatile
    private var hadActiveSession: Boolean = authStore.currentSession != null

    @Volatile
    private var sessionEpoch: Long = 0L

    @Volatile
    private var artworkPrefetchJob: Job? = null

    private var lastFullReconcileEpochMs: Long = 0L
    private var lastFeedSyncEpochMs: Long = 0L
    private var lastPodcastListFetchEpochMs: Long = 0L
    private val podcastMetadataCache = mutableMapOf<String, PodcastCacheInfoDto?>()
    private val subscribedPodcastTitlesCache = mutableMapOf<String, String>()
    private val recentlyReplayedAtMs = ConcurrentHashMap<String, Long>()
    private val recentlyCompletedAtMs = ConcurrentHashMap<String, Pair<Long, Long>>()
    private val fullCatalogFetchedPodcasts = mutableSetOf<String>()
    private val episodeLookupAttemptedUuids = mutableSetOf<String>()

    private val _syncStatusFlow = MutableStateFlow<SyncStatus>(
        appPreferences.lastSyncEpochMsFlow.value?.let { SyncStatus.Synced(it) } ?: SyncStatus.Idle,
    )
    val syncStatusFlow: StateFlow<SyncStatus> = _syncStatusFlow.asStateFlow()

    private val _isFeedSyncingFlow = MutableStateFlow(false)
    val isFeedSyncingFlow: StateFlow<Boolean> = _isFeedSyncingFlow.asStateFlow()

    val queueFlow: StateFlow<List<QueuedEpisodeEntity>> = localStore.observeQueue()
        .stateIn(scope, SharingStarted.Eagerly, emptyList())

    val feedFlow: StateFlow<List<FeedEpisodeEntity>> = localStore.observeFeed()
        .stateIn(scope, SharingStarted.Eagerly, emptyList())

    val nowPlayingFlow: StateFlow<QueuedEpisodeEntity?> = queueFlow
        .map { it.firstOrNull() }
        .stateIn(scope, SharingStarted.Eagerly, queueFlow.value.firstOrNull())

    init {
        // Watch session state so 4xx refresh-token rejections, cold-start logged-out orphans, or account changes purge local user state.
        scope.launch(ioDispatcher) {
            authStore.sessionFlow.collect { session ->
                if (session == null) {
                    syncMutex.withLock {
                        if (!authStore.isLoggedIn && hasResidualSessionStateLocked()) {
                            purgeLocalSessionDataLocked()
                        }
                    }
                } else {
                    val trackedOwner = appPreferences.getSessionOwnerUserUuid() ?: lastActiveUserUuid
                    if (trackedOwner != null && session.uuid.isNotBlank() && trackedOwner != session.uuid) {
                        syncMutex.withLock {
                            val current = authStore.currentSession
                            val ownerNow = appPreferences.getSessionOwnerUserUuid() ?: lastActiveUserUuid
                            if (current != null &&
                                ownerNow != null &&
                                current.uuid.isNotBlank() &&
                                ownerNow != current.uuid
                            ) {
                                purgeLocalSessionDataLocked()
                                lastActiveUserUuid = current.uuid
                                appPreferences.setSessionOwnerUserUuid(current.uuid)
                                hadActiveSession = true
                            }
                        }
                    } else {
                        if (session.uuid.isNotBlank() && trackedOwner == null) {
                            syncMutex.withLock {
                                val current = authStore.currentSession
                                val ownerNow = appPreferences.getSessionOwnerUserUuid() ?: lastActiveUserUuid
                                if (current != null && ownerNow == null && current.uuid.isNotBlank()) {
                                    lastActiveUserUuid = current.uuid
                                    appPreferences.setSessionOwnerUserUuid(current.uuid)
                                }
                            }
                        } else if (session.uuid.isNotBlank()) {
                            lastActiveUserUuid = session.uuid
                        }
                        hadActiveSession = true
                    }
                }
            }
        }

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
            val (previousOwnerUuid, hadOrphanDataBeforeLogin) = syncMutex.withLock {
                val prevOwner = appPreferences.getSessionOwnerUserUuid() ?: lastActiveUserUuid
                val hasOrphans = !authStore.isLoggedIn && (
                    localStore.getQueue().isNotEmpty() ||
                        localStore.getOutboxEntries().isNotEmpty() ||
                        localStore.getFeed().isNotEmpty()
                    )
                if (hasOrphans) {
                    purgeLocalSessionDataLocked()
                }
                prevOwner to hasOrphans
            }
            val session = api.login(email, password)
            syncMutex.withLock {
                val trackedOwner = previousOwnerUuid
                    ?: appPreferences.getSessionOwnerUserUuid()
                    ?: lastActiveUserUuid
                val shouldPurge = (trackedOwner != null && session.uuid.isNotBlank() && trackedOwner != session.uuid) ||
                    (
                        trackedOwner == null && (
                            hadOrphanDataBeforeLogin ||
                                localStore.getQueue().isNotEmpty() ||
                                localStore.getOutboxEntries().isNotEmpty() ||
                                localStore.getFeed().isNotEmpty()
                            )
                        )
                if (shouldPurge) {
                    purgeLocalSessionDataLocked()
                } else {
                    appPreferences.resetSyncState()
                    resetInMemorySyncCachesLocked()
                    localMutationMutex.withLock {
                        sessionEpoch++
                    }
                }
                val normalizedUuid = session.uuid.takeIf { it.isNotBlank() }
                lastActiveUserUuid = normalizedUuid
                appPreferences.setSessionOwnerUserUuid(normalizedUuid)
                hadActiveSession = true
            }
            val syncResult = syncNow(silent = false, includeFeed = false)
            if (syncResult.isFailure && !authStore.isLoggedIn) {
                throw syncResult.exceptionOrNull()
                    ?: IllegalStateException("Session rejected during initial sync.")
            }
            refreshFeedIfStaleAsync()
            session
        }
    }

    suspend fun signOut() = withContext(ioDispatcher) {
        syncMutex.withLock {
            hadActiveSession = false
            lastActiveUserUuid = null
            authStore.clear()
            purgeLocalSessionDataLocked()
        }
    }

    private suspend fun hasResidualSessionStateLocked(): Boolean {
        return hadActiveSession ||
            lastActiveUserUuid != null ||
            appPreferences.getSessionOwnerUserUuid() != null ||
            localStore.getQueue().isNotEmpty() ||
            localStore.getOutboxEntries().isNotEmpty() ||
            localStore.getFeed().isNotEmpty()
    }

    private suspend fun verifySessionOwnerOrPurgeLocked(): AuthSession? {
        val session = authStore.currentSession
        if (session == null) {
            if (hasResidualSessionStateLocked()) {
                purgeLocalSessionDataLocked()
            } else {
                _syncStatusFlow.value = SyncStatus.Idle
            }
            return null
        }
        val trackedOwner = appPreferences.getSessionOwnerUserUuid() ?: lastActiveUserUuid
        if (trackedOwner != null && session.uuid.isNotBlank() && trackedOwner != session.uuid) {
            purgeLocalSessionDataLocked()
            lastActiveUserUuid = session.uuid
            appPreferences.setSessionOwnerUserUuid(session.uuid)
            hadActiveSession = true
        } else if (trackedOwner == null && session.uuid.isNotBlank()) {
            lastActiveUserUuid = session.uuid
            appPreferences.setSessionOwnerUserUuid(session.uuid)
            hadActiveSession = true
        }
        return session
    }

    private suspend fun purgeLocalSessionDataLocked() {
        hadActiveSession = false
        lastActiveUserUuid = null
        appPreferences.setSessionOwnerUserUuid(null)
        resetInMemorySyncCachesLocked()
        _isFeedSyncingFlow.value = false
        playbackBridge?.onActiveEpisodeChanged(null, autoPlay = false)
        artworkPrefetchJob?.cancel()
        artworkPrefetchJob = null
        appPreferences.resetSyncState()
        downloadController.deleteAllDownloads()
        artworkRepository?.clearCache()
        localMutationMutex.withLock {
            localStore.clearAllUserData()
            sessionEpoch++
        }
        playbackBridge?.onActiveEpisodeChanged(null, autoPlay = false)
        downloadController.deleteAllDownloads()
        _syncStatusFlow.value = SyncStatus.Idle
    }

    private fun isSessionValidForMutation(expectedEpoch: Long, expectedSessionUuid: String?): Boolean =
        sessionEpoch == expectedEpoch &&
            authStore.isLoggedIn &&
            authStore.currentSession?.uuid == expectedSessionUuid

    private suspend fun abortIfSessionInvalidated(
        expectedEpoch: Long,
        expectedSessionUuid: String?,
    ): Boolean {
        if (isSessionValidForMutation(expectedEpoch, expectedSessionUuid)) {
            return false
        }
        if (!authStore.isLoggedIn) {
            playbackBridge?.onActiveEpisodeChanged(null, autoPlay = false)
            downloadController.deleteAllDownloads()
        }
        return true
    }

    private fun resetInMemorySyncCachesLocked() {
        lastFullReconcileEpochMs = 0L
        lastFeedSyncEpochMs = 0L
        lastPodcastListFetchEpochMs = 0L
        podcastMetadataCache.clear()
        subscribedPodcastTitlesCache.clear()
        recentlyReplayedAtMs.clear()
        recentlyCompletedAtMs.clear()
        fullCatalogFetchedPodcasts.clear()
        episodeLookupAttemptedUuids.clear()
    }

    fun triggerSyncAsync(silent: Boolean = false, forceFeed: Boolean = false): Job {
        return scope.launch(ioDispatcher) {
            syncNow(silent = silent, forceFeed = forceFeed)
        }
    }

    fun refreshFeedIfStaleAsync(): Job {
        return scope.launch(ioDispatcher) {
            syncMutex.withLock {
                if (verifySessionOwnerOrPurgeLocked() == null || !networkMonitor.isOnline) {
                    return@withLock
                }
                val nowMs = clockMs()
                val shouldFetch = lastFeedSyncEpochMs <= 0L ||
                    (nowMs - lastFeedSyncEpochMs) >= FEED_SYNC_TTL_MS
                if (shouldFetch) {
                    runCatching {
                        syncFeedIfNeeded(syncStartedMs = nowMs, force = false)
                    }.onFailure {
                        if (!authStore.isLoggedIn) {
                            purgeLocalSessionDataLocked()
                        }
                    }
                }
            }
        }
    }

    fun flushProgressOutboxAsync(): Job {
        return scope.launch(ioDispatcher) {
            flushProgressOutbox()
        }
    }

    suspend fun flushProgressOutbox() = withContext(ioDispatcher) {
        syncMutex.withLock {
            if (verifySessionOwnerOrPurgeLocked() == null || !networkMonitor.isOnline) {
                return@withLock
            }
            runCatching {
                flushEpisodeOutbox()
            }.onFailure {
                if (!authStore.isLoggedIn) {
                    purgeLocalSessionDataLocked()
                }
            }
        }
    }

    private enum class QueuePlacement { PLAY_NOW, PLAY_NEXT, PLAY_LAST }

    private data class QueueCandidate(
        val uuid: String,
        val podcastUuid: String,
        val podcastTitle: String,
        val title: String,
        val enclosureUrl: String,
        val publishedIso: String,
        val durationSec: Long,
        val playedUpToMs: Long,
        val playingStatus: Int,
        val artworkUrl: String?,
    )

    private data class QueueMutationOutcome(
        val indexedQueue: List<QueuedEpisodeEntity>,
        val activeChange: Pair<QueuedEpisodeEntity?, Boolean>?,
    )

    private data class FlushedOutboxSnapshot(
        val uncompletedProgressByUuid: Map<String, SyncOutboxEntity> = emptyMap(),
        val completedDurationsByUuid: Map<String, Long> = emptyMap(),
    )

    private fun QueuedEpisodeEntity.toQueueCandidate(): QueueCandidate = QueueCandidate(
        uuid = uuid,
        podcastUuid = podcastUuid,
        podcastTitle = podcastTitle,
        title = title,
        enclosureUrl = enclosureUrl,
        publishedIso = publishedIso,
        durationSec = durationSec,
        playedUpToMs = playedUpToMs,
        playingStatus = playingStatus,
        artworkUrl = artworkUrl,
    )

    private fun FeedEpisodeEntity.toQueueCandidate(): QueueCandidate = QueueCandidate(
        uuid = uuid,
        podcastUuid = podcastUuid,
        podcastTitle = podcastTitle,
        title = title,
        enclosureUrl = enclosureUrl,
        publishedIso = publishedIso,
        durationSec = durationSec,
        playedUpToMs = playedUpToMs,
        playingStatus = playingStatus,
        artworkUrl = artworkUrl,
    )

    private fun QueueCandidate.resolveQueuedTarget(
        existingQueued: QueuedEpisodeEntity?,
        storedFeed: FeedEpisodeEntity?,
        resetCompleted: Boolean,
        nowMs: Long,
    ): QueuedEpisodeEntity {
        val rawStatus = existingQueued?.playingStatus ?: storedFeed?.playingStatus ?: playingStatus
        val rawPlayedUpToMs = existingQueued?.playedUpToMs ?: storedFeed?.playedUpToMs ?: playedUpToMs
        val rawDurationSec = existingQueued?.durationSec?.takeIf { it > 0L }
            ?: storedFeed?.durationSec?.takeIf { it > 0L }
            ?: durationSec
        val isCompleted = rawStatus == EpisodePlayingStatus.COMPLETED.code
        val shouldReset = resetCompleted && isCompleted
        return QueuedEpisodeEntity(
            uuid = uuid,
            queuePosition = existingQueued?.queuePosition ?: 0,
            podcastUuid = existingQueued?.podcastUuid?.takeIf { it.isNotBlank() }
                ?: storedFeed?.podcastUuid?.takeIf { it.isNotBlank() }
                ?: podcastUuid,
            podcastTitle = existingQueued?.podcastTitle?.takeIf { it.isNotBlank() }
                ?: storedFeed?.podcastTitle?.takeIf { it.isNotBlank() }
                ?: podcastTitle,
            title = existingQueued?.title?.takeIf { it.isNotBlank() }
                ?: storedFeed?.title?.takeIf { it.isNotBlank() }
                ?: title,
            enclosureUrl = existingQueued?.enclosureUrl?.takeIf { it.isNotBlank() }
                ?: storedFeed?.enclosureUrl?.takeIf { it.isNotBlank() }
                ?: enclosureUrl,
            publishedIso = existingQueued?.publishedIso?.takeIf { it.isNotBlank() }
                ?: storedFeed?.publishedIso?.takeIf { it.isNotBlank() }
                ?: publishedIso,
            durationSec = rawDurationSec,
            playedUpToMs = if (shouldReset) 0L else rawPlayedUpToMs,
            playingStatus = if (shouldReset) EpisodePlayingStatus.NOT_PLAYED.code else rawStatus,
            localModifiedAtMs = if (shouldReset) nowMs else (existingQueued?.localModifiedAtMs ?: 0L),
            downloadStatus = existingQueued?.downloadStatus ?: DownloadStatus.PENDING,
            downloadProgressPct = existingQueued?.downloadProgressPct ?: 0,
            localAudioPath = existingQueued?.localAudioPath,
            artworkUrl = existingQueued?.artworkUrl
                ?: storedFeed?.artworkUrl
                ?: artworkUrl
                ?: podcastUuid.takeIf { it.isNotBlank() }?.let { api.podcastArtworkUrl(it) },
        )
    }

    private suspend fun placeEpisode(
        candidate: QueueCandidate,
        placement: QueuePlacement,
        requireInQueue: Boolean = false,
    ): Boolean = withContext(ioDispatcher) {
        val initialSession = authStore.currentSession
        if (!authStore.isLoggedIn || initialSession == null) return@withContext false
        val expectedEpoch = sessionEpoch
        val expectedSessionUuid = initialSession.uuid

        when (placement) {
            QueuePlacement.PLAY_NOW -> playbackBridge?.flushActiveEpisodeProgress()
            QueuePlacement.PLAY_LAST -> playbackBridge?.flushActiveEpisodeProgress(onlyIfLoadedUuid = candidate.uuid)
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

            when (placement) {
                QueuePlacement.PLAY_NOW -> {
                    if (existingIdx == 0 && !isCompleted) {
                        return@withLock null
                    }
                }
                QueuePlacement.PLAY_NEXT -> {
                    if (existingIdx == 0) {
                        return@withLock null
                    }
                    if (currentQueue.size > 1 && existingIdx == 1 && !isCompleted) {
                        return@withLock null
                    }
                }
                QueuePlacement.PLAY_LAST -> {
                    if (currentQueue.size == 1 && existingIdx == 0) {
                        return@withLock null
                    }
                    if (existingIdx >= 1 && existingIdx == currentQueue.lastIndex && !isCompleted) {
                        return@withLock null
                    }
                }
            }

            val now = clockMs()
            val target = candidate.resolveQueuedTarget(
                existingQueued = existingQueued,
                storedFeed = storedFeed,
                resetCompleted = true,
                nowMs = now,
            )
            recentlyCompletedAtMs.remove(target.uuid)

            if (isCompleted) {
                recentlyReplayedAtMs[target.uuid] = now
                localStore.deleteOutboxForEpisode(
                    episodeUuid = target.uuid,
                    types = listOf(OutboxActionType.EPISODE_PROGRESS, OutboxActionType.EPISODE_MARK_PLAYED),
                )
                localStore.addOutboxEntry(
                    SyncOutboxEntity(
                        type = OutboxActionType.EPISODE_PROGRESS,
                        episodeUuid = target.uuid,
                        podcastUuid = target.podcastUuid,
                        title = target.title,
                        enclosureUrl = target.enclosureUrl,
                        publishedIso = target.publishedIso,
                        positionSec = 0L,
                        durationSec = target.durationSec,
                        playingStatus = EpisodePlayingStatus.NOT_PLAYED.code,
                        clientModifiedMs = now,
                    ),
                )
                localStore.updateFeedPlaybackState(
                    uuid = target.uuid,
                    playedUpToMs = 0L,
                    durationSec = target.durationSec,
                    playingStatus = EpisodePlayingStatus.NOT_PLAYED.code,
                )
            }

            val wasPlayingMovingHead = placement == QueuePlacement.PLAY_LAST &&
                existingIdx == 0 &&
                currentQueue.size > 1 &&
                playbackBridge?.isActivelyPlaying(target.uuid) == true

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
            localStore.replaceQueue(indexed)

            val outboxType = when (placement) {
                QueuePlacement.PLAY_NOW -> OutboxActionType.UP_NEXT_PLAY_NOW
                QueuePlacement.PLAY_NEXT -> OutboxActionType.UP_NEXT_PLAY_NEXT
                QueuePlacement.PLAY_LAST -> OutboxActionType.UP_NEXT_PLAY_LAST
            }
            localStore.deleteOutboxForEpisode(
                episodeUuid = target.uuid,
                types = listOf(
                    OutboxActionType.UP_NEXT_PLAY_NOW,
                    OutboxActionType.UP_NEXT_PLAY_NEXT,
                    OutboxActionType.UP_NEXT_PLAY_LAST,
                    OutboxActionType.UP_NEXT_REMOVE,
                ),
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

            val activeChange = when (placement) {
                QueuePlacement.PLAY_NOW -> indexed.firstOrNull() to true
                QueuePlacement.PLAY_NEXT -> if (currentQueue.isEmpty()) indexed.firstOrNull() to false else null
                QueuePlacement.PLAY_LAST -> when {
                    currentQueue.isEmpty() -> indexed.firstOrNull() to false
                    existingIdx == 0 -> indexed.firstOrNull() to wasPlayingMovingHead
                    else -> null
                }
            }
            QueueMutationOutcome(indexedQueue = indexed, activeChange = activeChange)
        } ?: return@withContext false

        if (abortIfSessionInvalidated(expectedEpoch, expectedSessionUuid)) {
            return@withContext false
        }
        outcome.activeChange?.let { (head, autoPlay) ->
            playbackBridge?.onActiveEpisodeChanged(head, autoPlay = autoPlay)
        }
        if (abortIfSessionInvalidated(expectedEpoch, expectedSessionUuid)) {
            return@withContext false
        }
        downloadController.reconcileWithQueue(outcome.indexedQueue)
        if (abortIfSessionInvalidated(expectedEpoch, expectedSessionUuid)) {
            return@withContext false
        }
        triggerSyncAsync(silent = false, forceFeed = false)
        true
    }

    /**
     * Tap-to-play semantics matching Pocket Casts Up Next:
     * Given `[A, B, C, D]` (`A` at index 0) and user taps `C`:
     * `C` moves to index 0 (Now Playing) and `A` is bumped to index 1 (`[C, A, B, D]`).
     */
    suspend fun playEpisode(uuid: String) {
        if (!authStore.isLoggedIn) return
        val candidate = localStore.getEpisode(uuid)?.toQueueCandidate() ?: return
        placeEpisode(candidate, QueuePlacement.PLAY_NOW, requireInQueue = true)
    }

    suspend fun playFeedEpisode(episode: FeedEpisodeEntity) {
        placeEpisode(episode.toQueueCandidate(), QueuePlacement.PLAY_NOW)
    }

    suspend fun playNext(episode: QueuedEpisodeEntity): Boolean =
        placeEpisode(episode.toQueueCandidate(), QueuePlacement.PLAY_NEXT, requireInQueue = true)

    suspend fun playFeedEpisodeNext(episode: FeedEpisodeEntity): Boolean =
        placeEpisode(episode.toQueueCandidate(), QueuePlacement.PLAY_NEXT)

    suspend fun playLast(episode: QueuedEpisodeEntity): Boolean =
        placeEpisode(episode.toQueueCandidate(), QueuePlacement.PLAY_LAST, requireInQueue = true)

    suspend fun playFeedEpisodeLast(episode: FeedEpisodeEntity): Boolean =
        placeEpisode(episode.toQueueCandidate(), QueuePlacement.PLAY_LAST)

    /**
     * Removes [episodeUuid] from Up Next without marking it played.
     * Deletes local audio files and updates Now Playing if index 0 was removed.
     */
    suspend fun removeFromUpNext(episodeUuid: String): Boolean = withContext(ioDispatcher) {
        val initialSession = authStore.currentSession
        if (!authStore.isLoggedIn || initialSession == null) return@withContext false
        val expectedEpoch = sessionEpoch
        val expectedSessionUuid = initialSession.uuid

        playbackBridge?.flushActiveEpisodeProgress(onlyIfLoadedUuid = episodeUuid)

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
            localStore.replaceQueue(remaining)

            val now = clockMs()
            localStore.deleteOutboxForEpisode(
                episodeUuid = episodeUuid,
                types = listOf(
                    OutboxActionType.UP_NEXT_PLAY_NOW,
                    OutboxActionType.UP_NEXT_PLAY_NEXT,
                    OutboxActionType.UP_NEXT_PLAY_LAST,
                    OutboxActionType.UP_NEXT_REMOVE,
                ),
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

            QueueMutationOutcome(
                indexedQueue = remaining,
                activeChange = if (wasFirst) remaining.firstOrNull() to false else null,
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
        pruneOrphanedCaches(outcome.indexedQueue)
        if (abortIfSessionInvalidated(expectedEpoch, expectedSessionUuid)) {
            return@withContext false
        }
        outcome.activeChange?.let { (nextHead, autoPlay) ->
            playbackBridge?.onActiveEpisodeChanged(nextHead, autoPlay = autoPlay)
        }
        if (abortIfSessionInvalidated(expectedEpoch, expectedSessionUuid)) {
            return@withContext false
        }
        triggerSyncAsync(silent = false, forceFeed = false)
        true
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
        val initialSession = authStore.currentSession
        if (!authStore.isLoggedIn || initialSession == null) return@withContext null
        val expectedEpoch = sessionEpoch
        val expectedSessionUuid = initialSession.uuid

        val result = localMutationMutex.withLock {
            if (!isSessionValidForMutation(expectedEpoch, expectedSessionUuid)) {
                return@withLock null
            }
            val currentQueue = localStore.getQueue()
            val finishedEpisode = currentQueue.firstOrNull { it.uuid == uuid }
                ?: return@withLock Triple(false, currentQueue.firstOrNull(), currentQueue)
            val wasFirst = currentQueue.firstOrNull()?.uuid == uuid

            val remaining = currentQueue
                .filterNot { it.uuid == uuid }
                .mapIndexed { idx, ep -> ep.copy(queuePosition = idx) }
            recentlyReplayedAtMs.remove(uuid)

            localStore.replaceQueue(remaining)

            val now = clockMs()
            val effectiveDurationSec = finishedEpisode.durationSec.coerceAtLeast(
                finishedEpisode.playedUpToMs / 1000L,
            )
            recentlyCompletedAtMs[finishedEpisode.uuid] = now to effectiveDurationSec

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
            localStore.updateFeedPlaybackState(
                uuid = finishedEpisode.uuid,
                playedUpToMs = effectiveDurationSec * 1000L,
                durationSec = effectiveDurationSec,
                playingStatus = EpisodePlayingStatus.COMPLETED.code,
            )

            Triple(wasFirst, remaining.firstOrNull(), remaining)
        } ?: return@withContext null

        val (wasIndexZero, nextNowPlaying, updatedQueue) = result
        if (abortIfSessionInvalidated(expectedEpoch, expectedSessionUuid)) {
            return@withContext null
        }

        downloadController.deleteEpisodeFiles(uuid)
        if (abortIfSessionInvalidated(expectedEpoch, expectedSessionUuid)) {
            return@withContext null
        }
        downloadController.reconcileWithQueue(updatedQueue)
        if (abortIfSessionInvalidated(expectedEpoch, expectedSessionUuid)) {
            return@withContext null
        }
        pruneOrphanedCaches(updatedQueue)
        if (abortIfSessionInvalidated(expectedEpoch, expectedSessionUuid)) {
            return@withContext null
        }

        if (wasIndexZero) {
            playbackBridge?.onActiveEpisodeChanged(nextNowPlaying, autoPlay = autoPlayNext)
            if (abortIfSessionInvalidated(expectedEpoch, expectedSessionUuid)) {
                return@withContext null
            }
        }

        triggerSyncAsync(silent = false, forceFeed = false)
        nextNowPlaying
    }

    /**
     * Records local playback position immediately in a single SQLite transaction and coalesces outbox progress entries.
     */
    suspend fun recordPlaybackProgress(
        uuid: String,
        positionMs: Long,
        durationMs: Long = 0L,
        flushRemote: Boolean = false,
    ) = withContext(ioDispatcher) {
        val clampedPosMs = positionMs.coerceAtLeast(0L)
        localMutationMutex.withLock {
            val now = clockMs()
            localStore.recordPlaybackProgressTransaction(
                uuid = uuid,
                positionMs = clampedPosMs,
                durationMs = durationMs,
                modifiedAtMs = now,
            )
        }

        if (flushRemote) {
            flushProgressOutboxAsync()
        }
    }

    suspend fun syncNow(
        silent: Boolean = false,
        includeFeed: Boolean = true,
        forceFeed: Boolean = false,
    ): Result<Unit> = withContext(ioDispatcher) {
        syncMutex.withLock {
            if (verifySessionOwnerOrPurgeLocked() == null) {
                return@withLock Result.success(Unit)
            }
            if (!networkMonitor.isOnline) {
                val pending = localStore.getOutboxEntries().size
                _syncStatusFlow.value = SyncStatus.Offline(pending)
                return@withLock Result.success(Unit)
            }

            if (!silent || _syncStatusFlow.value !is SyncStatus.Synced) {
                _syncStatusFlow.value = SyncStatus.Syncing
            }
            val syncStartedMs = clockMs()

            runCatching {
                val initialQueue = localStore.getQueue()
                val previousHead = initialQueue.firstOrNull()
                val previousIndexZeroUuid = previousHead?.uuid
                val hadPendingOutboxAtStart = localStore.getOutboxEntries().isNotEmpty()

                // 1. Flush episode progress & mark-played outbox actions first
                val flushedOutbox = flushEpisodeOutbox()

                // 2. Flush Up Next queue changes and merge authoritative server queue
                val (queueAfterUpNext, wasNotModified) = flushAndReconcileUpNext()

                // 3. Enrich missing podcast titles/durations and reconcile remote playedUpTo positions
                val hasMissingMetadata = queueAfterUpNext.any {
                    it.podcastUuid.isNotBlank() &&
                        (it.podcastTitle.isBlank() || it.durationSec <= 0L || it.enclosureUrl.isBlank())
                }
                val canSkipEpisodeReconcile = silent &&
                    wasNotModified &&
                    !hadPendingOutboxAtStart &&
                    !hasMissingMetadata &&
                    localStore.getOutboxEntries().isEmpty() &&
                    lastFullReconcileEpochMs > 0L &&
                    (syncStartedMs - lastFullReconcileEpochMs) < FULL_RECONCILE_TTL_MS

                if (canSkipEpisodeReconcile) {
                    if (includeFeed) {
                        syncFeedIfNeeded(
                            syncStartedMs = syncStartedMs,
                            force = forceFeed,
                            flushedOutbox = flushedOutbox,
                        )
                    }
                    if (queueAfterUpNext.isNotEmpty()) {
                        prefetchQueuedArtworkAsync(queueAfterUpNext)
                    }
                    if (_syncStatusFlow.value !is SyncStatus.Synced) {
                        _syncStatusFlow.value = SyncStatus.Synced(clockMs())
                    }
                    return@runCatching
                }

                val fullyReconciledQueue = enrichAndReconcileEpisodes(
                    queue = queueAfterUpNext,
                    syncStartedMs = syncStartedMs,
                    flushedUncompletedProgressUuids = flushedOutbox.uncompletedProgressByUuid.keys,
                )
                lastFullReconcileEpochMs = clockMs()

                if (includeFeed) {
                    syncFeedIfNeeded(
                        syncStartedMs = syncStartedMs,
                        force = forceFeed,
                        flushedOutbox = flushedOutbox,
                    )
                }

                // Prune in-memory podcast/episode metadata caches to active queue identifiers
                val activePodcastIds = fullyReconciledQueue.mapNotNullTo(HashSet()) {
                    it.podcastUuid.takeIf(String::isNotBlank)
                }
                val activeEpisodeIds = fullyReconciledQueue.mapTo(HashSet()) { it.uuid }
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

                // 4. Prune removed/played audio files, chapters, show notes, and artwork; enqueue downloads for 0..N
                downloadController.reconcileWithQueue(fullyReconciledQueue)
                pruneOrphanedCaches(fullyReconciledQueue)
                prefetchQueuedArtworkAsync(fullyReconciledQueue)

                // 5. Notify playback engine if index 0 changed or gained enriched metadata while paused
                val newIndexZero = fullyReconciledQueue.firstOrNull()
                val anyActivelyPlaying = fullyReconciledQueue.any {
                    playbackBridge?.isActivelyPlaying(it.uuid) == true
                } || (previousIndexZeroUuid != null && playbackBridge?.isActivelyPlaying(previousIndexZeroUuid) == true)

                if (!anyActivelyPlaying) {
                    val headChanged = newIndexZero?.uuid != previousIndexZeroUuid
                    val headMetadataEnriched = newIndexZero != null &&
                        previousHead != null &&
                        newIndexZero.uuid == previousHead.uuid &&
                        (
                            newIndexZero.enclosureUrl != previousHead.enclosureUrl ||
                                newIndexZero.podcastTitle != previousHead.podcastTitle ||
                                newIndexZero.title != previousHead.title ||
                                newIndexZero.durationSec != previousHead.durationSec
                            )
                    if (headChanged || headMetadataEnriched) {
                        playbackBridge?.onActiveEpisodeChanged(newIndexZero, autoPlay = false)
                    }
                }

                val finishedMs = clockMs()
                appPreferences.setLastSyncEpochMs(finishedMs)
                _syncStatusFlow.value = SyncStatus.Synced(finishedMs)
            }.onFailure { err ->
                if (!authStore.isLoggedIn) {
                    purgeLocalSessionDataLocked()
                } else {
                    val pending = localStore.getOutboxEntries().size
                    _syncStatusFlow.value = if (!networkMonitor.isOnline) {
                        SyncStatus.Offline(pending)
                    } else {
                        SyncStatus.Error(err.message ?: "Sync failed")
                    }
                }
            }
        }
    }

    private suspend fun pruneOrphanedCaches(activeQueue: List<QueuedEpisodeEntity>) {
        val activeEpisodeUuids = activeQueue.mapTo(mutableSetOf()) { it.uuid }
        val activePodcastUuids = activeQueue.mapNotNullTo(mutableSetOf()) {
            it.podcastUuid.takeIf(String::isNotBlank)
        }
        localStore.pruneOrphanedMetadata(activeEpisodeUuids)
        artworkRepository?.pruneOrphanedArtwork(activePodcastUuids)
    }

    private fun prefetchQueuedArtworkAsync(queue: List<QueuedEpisodeEntity>) {
        val repo = artworkRepository ?: return
        if (!authStore.isLoggedIn || !networkMonitor.isOnline || queue.isEmpty()) return

        val targets = linkedMapOf<String, String?>()
        for (episode in queue) {
            val podUuid = episode.podcastUuid.trim()
            if (podUuid.isNotEmpty() && podUuid !in targets && !repo.hasCachedArtworkForCurrentMode(podUuid)) {
                targets[podUuid] = episode.artworkUrl
            }
        }
        if (targets.isEmpty()) return

        val expectedEpoch = sessionEpoch
        artworkPrefetchJob?.cancel()
        artworkPrefetchJob = scope.launch(ioDispatcher) {
            val semaphore = Semaphore(MAX_CONCURRENT_ARTWORK_PREFETCHES)
            coroutineScope {
                for ((podUuid, artUrl) in targets) {
                    if (sessionEpoch != expectedEpoch || !authStore.isLoggedIn || !networkMonitor.isOnline) {
                        break
                    }
                    launch {
                        semaphore.withPermit {
                            if (sessionEpoch != expectedEpoch || !authStore.isLoggedIn || !networkMonitor.isOnline) {
                                return@withPermit
                            }
                            try {
                                repo.getArtworkPngBytes(podUuid, artUrl)
                            } catch (ce: CancellationException) {
                                throw ce
                            } catch (_: Throwable) {
                                // Best-effort offline artwork cache warming
                            }
                        }
                    }
                }
            }
        }
    }

    private suspend fun flushEpisodeOutbox(): FlushedOutboxSnapshot {
        val outbox = localStore.getOutboxEntries().filter {
            it.type == OutboxActionType.EPISODE_PROGRESS || it.type == OutboxActionType.EPISODE_MARK_PLAYED
        }
        val uncompletedProgressByUuid = linkedMapOf<String, SyncOutboxEntity>()
        val completedDurationsByUuid = linkedMapOf<String, Long>()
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
            val isCompletedEntry = entry.type == OutboxActionType.EPISODE_MARK_PLAYED ||
                entry.playingStatus == EpisodePlayingStatus.COMPLETED.code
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
        )
    }

    private suspend fun flushAndReconcileUpNext(): Pair<List<QueuedEpisodeEntity>, Boolean> {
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
            is UpNextSyncResult.NotModified -> localStore.getQueue() to true
            is UpNextSyncResult.Success -> {
                val response = result.response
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

                    // Upstream safety invariant: if current head is actively playing right now, keep it at index 0.
                    val activeLocal = currentLocal.firstOrNull()?.takeIf { playbackBridge?.isActivelyPlaying(it.uuid) == true }
                    if (activeLocal != null &&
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
                reconciled to false
            }
        }
    }

    private suspend fun enrichAndReconcileEpisodes(
        queue: List<QueuedEpisodeEntity>,
        syncStartedMs: Long,
        flushedUncompletedProgressUuids: Set<String> = emptySet(),
    ): List<QueuedEpisodeEntity> {
        if (queue.isEmpty()) return emptyList()

        val uniquePodcasts = queue.map { it.podcastUuid }.filter { it.isNotBlank() }.distinct()
        val fetchSemaphore = Semaphore(MAX_CONCURRENT_PODCAST_FETCHES)
        val remoteUserEpisodesByPodcast: Map<String, Map<String, UserPodcastEpisodeDto>> = coroutineScope {
            uniquePodcasts.map { podcastUuid ->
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

        var remotePositionSeek: Pair<String, Long>? = null
        val remotelyCompletedUuids = mutableListOf<String>()

        val reindexed = localMutationMutex.withLock {
            val currentQueue = localStore.getQueue()
            if (currentQueue.isEmpty()) return@withLock emptyList()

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
                if (durationSec <= 0L && (remoteState?.duration ?: 0L) > 0L) {
                    durationSec = remoteState?.duration ?: 0L
                }

                val isActivelyPlaying = playbackBridge?.isActivelyPlaying(live.uuid) == true
                val remoteStatus = remoteState?.let { EpisodePlayingStatus.fromCode(it.playingStatus) }
                if (remoteStatus != null && remoteStatus != EpisodePlayingStatus.COMPLETED) {
                    recentlyReplayedAtMs.remove(live.uuid)
                }
                val isWithinReplayGrace = isWithinReplayGrace(live.uuid, syncStartedMs)
                val hasNewerLocalProgress = live.uuid in pendingProgressUuids ||
                    live.uuid in flushedUncompletedProgressUuids ||
                    isWithinReplayGrace ||
                    live.localModifiedAtMs > syncStartedMs

                var playedUpToMs = live.playedUpToMs
                var playingStatus = live.playingStatus
                var localModifiedAtMs = live.localModifiedAtMs

                if (remoteState != null && remoteStatus != null && !isActivelyPlaying && !hasNewerLocalProgress) {
                    if (remoteStatus == EpisodePlayingStatus.COMPLETED) {
                        remotelyCompletedUuids.add(live.uuid)
                        continue
                    }

                    val remotePosMs = (remoteState.playedUpTo ?: 0L).coerceAtLeast(0L) * 1000L
                    if (abs(remotePosMs - playedUpToMs) > POSITION_RECONCILE_THRESHOLD_MS) {
                        playedUpToMs = remotePosMs
                        if (updatedList.isEmpty()) {
                            remotePositionSeek = live.uuid to remotePosMs
                        }
                    }
                    playingStatus = remoteStatus.code
                    localModifiedAtMs = 0L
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
                val remoteDur = remoteUserEpisodesByPodcast[prevEp?.podcastUuid]?.get(completedUuid)?.duration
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
        remotePositionSeek?.let { (uuid, posMs) ->
            playbackBridge?.onRemotePositionUpdated(uuid, posMs)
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
                ?: feedByUuid[pending.episodeUuid]?.toQueueCandidate()?.resolveQueuedTarget(
                    existingQueued = null,
                    storedFeed = null,
                    resetCompleted = false,
                    nowMs = 0L,
                )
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

    private suspend fun syncFeedIfNeeded(
        syncStartedMs: Long,
        force: Boolean,
        flushedOutbox: FlushedOutboxSnapshot = FlushedOutboxSnapshot(),
    ) {
        val nowMs = clockMs()
        val shouldFetch = force ||
            lastFeedSyncEpochMs <= 0L ||
            (nowMs - lastFeedSyncEpochMs) >= FEED_SYNC_TTL_MS
        if (!shouldFetch) return

        _isFeedSyncingFlow.value = true
        try {
            val rawReleases = api.fetchNewReleases()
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
                    ?: subscribedPodcastTitlesCache[podcastUuid]
                    ?: queueTitlesByPodcast[podcastUuid]
                    ?: podcastMetadataCache[podcastUuid]?.title?.trim()?.takeIf { it.isNotEmpty() }
                    ?: ""
            }

            val needsSubscribedPodcastList = validReleases.any { dto ->
                val podUuid = dto.resolvedPodcastUuid
                podUuid.isNotBlank() && resolveTitle(dto, podUuid).isBlank()
            }
            val listCheckMs = clockMs()
            if (needsSubscribedPodcastList &&
                (lastPodcastListFetchEpochMs <= 0L || (listCheckMs - lastPodcastListFetchEpochMs) >= FEED_SYNC_TTL_MS)
            ) {
                val podcasts = runCatching { api.fetchSubscribedPodcasts() }
                    .onFailure { err ->
                        if (err is CancellationException) throw err
                        if (!authStore.isLoggedIn) throw err
                    }
                    .getOrNull()
                if (podcasts != null) {
                    lastPodcastListFetchEpochMs = listCheckMs
                    for (pod in podcasts) {
                        val pUuid = pod.uuid.trim()
                        val pTitle = pod.title?.trim().orEmpty()
                        if (pUuid.isNotEmpty() && pTitle.isNotEmpty()) {
                            subscribedPodcastTitlesCache[pUuid] = pTitle
                        }
                    }
                }
            }

            localMutationMutex.withLock {
                val liveQueueByUuid = localStore.getQueue().associateBy { it.uuid }
                val outbox = localStore.getOutboxEntries()
                val pendingMarkPlayedByUuid = outbox
                    .filter { it.type == OutboxActionType.EPISODE_MARK_PLAYED }
                    .associateBy { it.episodeUuid }
                val pendingProgressByUuid = outbox
                    .filter { it.type == OutboxActionType.EPISODE_PROGRESS }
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
                        recentlyCompletedAtMs.remove(dto.uuid)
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
                    .take(MAX_FEED_EPISODES)

                localStore.replaceFeed(entities)
            }
            lastFeedSyncEpochMs = clockMs()
        } catch (ce: CancellationException) {
            throw ce
        } catch (t: Throwable) {
            if (!authStore.isLoggedIn) throw t
        } finally {
            _isFeedSyncingFlow.value = false
        }
    }

    private fun activeRecentlyCompleted(uuid: String, referenceMs: Long): Pair<Long, Long>? {
        val entry = recentlyCompletedAtMs[uuid] ?: return null
        val ageMs = referenceMs - entry.first
        return if (ageMs in 0L..REPLAY_RECONCILE_GRACE_MS || ageMs < 0L) {
            entry
        } else {
            recentlyCompletedAtMs.remove(uuid, entry)
            null
        }
    }

    private fun isWithinReplayGrace(uuid: String, referenceMs: Long): Boolean {
        val replayedAt = recentlyReplayedAtMs[uuid] ?: return false
        val ageMs = referenceMs - replayedAt
        return if (ageMs in 0L..REPLAY_RECONCILE_GRACE_MS || ageMs < 0L) {
            true
        } else {
            recentlyReplayedAtMs.remove(uuid, replayedAt)
            false
        }
    }

    companion object {
        private const val POSITION_RECONCILE_THRESHOLD_MS = 2_000L
        private const val MAX_CONCURRENT_PODCAST_FETCHES = 4
        private const val MAX_CONCURRENT_ARTWORK_PREFETCHES = 2
        private const val REPLAY_RECONCILE_GRACE_MS = 2 * 60_000L
        internal const val FULL_RECONCILE_TTL_MS = 5 * 60_000L
        internal const val FEED_SYNC_TTL_MS = 5 * 60_000L
        internal const val MAX_FEED_EPISODES = 500
    }
}
