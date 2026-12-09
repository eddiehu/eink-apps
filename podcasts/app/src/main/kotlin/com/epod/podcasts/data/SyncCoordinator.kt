package com.epod.podcasts.data

import com.epod.eink.system.NetworkMonitor
import com.epod.podcasts.api.AuthSession
import com.epod.podcasts.api.AuthStore
import com.epod.podcasts.api.EpisodePlayingStatus
import com.epod.podcasts.api.PocketCastsApi
import java.util.concurrent.ConcurrentHashMap
import kotlin.coroutines.cancellation.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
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
    suspend fun onActiveEpisodeChanged(
        episode: QueuedEpisodeEntity?,
        autoPlay: Boolean,
        flushOutgoing: Boolean = true,
    )
    suspend fun onRemotePositionUpdated(
        episodeUuid: String,
        positionMs: Long,
        forceWhilePlaying: Boolean = false,
    )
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

    @Volatile
    private var lastFullReconcileEpochMs: Long = 0L

    @Volatile
    private var localMutationVersion: Long = 0L

    @Volatile
    private var awaitingResumeReconcileForUuid: String? = null

    private val triggerLock = Any()
    private var activeTriggerJob: Job? = null
    private var pendingTriggerDirty: Boolean = false
    private var pendingTriggerSilent: Boolean = true
    private var pendingTriggerForceFeed: Boolean = false
    private var pendingTriggerForceEpisodeReconcile: Boolean = false
    private val lastPrefetchedArtworkPodcastUuids = ConcurrentHashMap.newKeySet<String>()

    private val interactionLock = Any()
    private val recentlyReplayedAtMs = ConcurrentHashMap<String, Long>()
    private val recentlyCompletedAtMs = ConcurrentHashMap<String, Pair<Long, Long>>()

    private val _syncStatusFlow = MutableStateFlow<SyncStatus>(
        appPreferences.lastSyncEpochMsFlow.value?.let { SyncStatus.Synced(it) } ?: SyncStatus.Idle,
    )
    val syncStatusFlow: StateFlow<SyncStatus> = _syncStatusFlow.asStateFlow()

    private val _isFeedSyncingFlow = MutableStateFlow(false)
    val isFeedSyncingFlow: StateFlow<Boolean> = _isFeedSyncingFlow.asStateFlow()

    private val upNextReconciler = UpNextReconciler(
        api = api,
        localStore = localStore,
        appPreferences = appPreferences,
        downloadController = downloadController,
        localMutationMutex = localMutationMutex,
        clockMs = clockMs,
        playbackBridgeProvider = { playbackBridge },
        isWithinReplayGrace = ::isWithinReplayGrace,
        clearReplayGrace = { uuid -> recentlyReplayedAtMs.remove(uuid) },
        resolveFeedEpisodeToQueued = { feedEp ->
            feedEp.toQueueCandidate().resolveQueuedTarget(
                existingQueued = null,
                storedFeed = null,
                resetCompleted = false,
                nowMs = 0L,
            )
        },
    )

    private val feedSyncHelper = PodcastFeedSyncHelper(
        api = api,
        authStore = authStore,
        localStore = localStore,
        localMutationMutex = localMutationMutex,
        isFeedSyncingFlow = _isFeedSyncingFlow,
        clockMs = clockMs,
        cachedPodcastMetadataTitle = upNextReconciler::cachedPodcastTitle,
        playbackBridgeProvider = { playbackBridge },
        activeRecentlyCompleted = ::activeRecentlyCompleted,
        clearRecentlyCompleted = { uuid -> recentlyCompletedAtMs.remove(uuid) },
        isWithinReplayGrace = ::isWithinReplayGrace,
    )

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

        // Automatically flush offline outbox when MuditaOS Offline+ / Wi-Fi reconnects (debounced & TTL-respecting).
        var wasConnected = networkMonitor.isOnline
        var reconnectSyncJob: Job? = null
        scope.launch(ioDispatcher) {
            networkMonitor.networkStateFlow.collect { state ->
                val becameOnline = !wasConnected && state.isConnected
                wasConnected = state.isConnected
                if (becameOnline && authStore.isLoggedIn) {
                    artworkRepository?.clearFailureCooldowns()
                    lastPrefetchedArtworkPodcastUuids.clear()
                    reconnectSyncJob?.cancel()
                    reconnectSyncJob = scope.launch(ioDispatcher) {
                        delay(RECONNECT_SYNC_DEBOUNCE_MS)
                        if (networkMonitor.isOnline && authStore.isLoggedIn) {
                            triggerSyncAsync(silent = true)
                        }
                    }
                } else if (!state.isConnected && authStore.isLoggedIn) {
                    reconnectSyncJob?.cancel()
                    reconnectSyncJob = null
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
                    synchronized(interactionLock) {
                        awaitingResumeReconcileForUuid = null
                        appPreferences.resetSyncState()
                    }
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
        synchronized(interactionLock) {
            awaitingResumeReconcileForUuid = null
            appPreferences.resetSyncState()
        }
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
        synchronized(interactionLock) {
            awaitingResumeReconcileForUuid = null
        }
        upNextReconciler.resetCaches()
        feedSyncHelper.resetCaches()
        recentlyReplayedAtMs.clear()
        recentlyCompletedAtMs.clear()
        lastPrefetchedArtworkPodcastUuids.clear()
    }

    private fun clearAwaitingResumeReconcileIfMatches(expectedUuid: String?): Boolean {
        if (expectedUuid == null) return false
        return synchronized(interactionLock) {
            if (awaitingResumeReconcileForUuid == expectedUuid) {
                awaitingResumeReconcileForUuid = null
                true
            } else {
                false
            }
        }
    }

    fun recordLocalInteraction(timestampMs: Long = clockMs()) {
        synchronized(interactionLock) {
            if (!authStore.isLoggedIn) return
            awaitingResumeReconcileForUuid = null
            appPreferences.lastLocalInteractionEpochMs =
                maxOf(appPreferences.lastLocalInteractionEpochMs, timestampMs)
        }
    }

    fun onPlaybackResumeRequested(episodeUuid: String?) {
        if (!authStore.isLoggedIn) return
        val lastReconcile = lastFullReconcileEpochMs
        val isStale = lastReconcile <= 0L || (clockMs() - lastReconcile) >= RESUME_RECONCILE_STALE_MS
        if (networkMonitor.isOnline && isStale) {
            synchronized(interactionLock) {
                if (!authStore.isLoggedIn) return
                awaitingResumeReconcileForUuid = episodeUuid
            }
            triggerSyncAsync(silent = true, forceEpisodeReconcile = true)
        } else {
            recordLocalInteraction()
        }
    }

    fun triggerSyncAsync(
        silent: Boolean = false,
        forceFeed: Boolean = false,
        forceEpisodeReconcile: Boolean = false,
    ): Job {
        synchronized(triggerLock) {
            if (activeTriggerJob?.isActive == true) {
                pendingTriggerDirty = true
                if (!silent) pendingTriggerSilent = false
                if (forceFeed) pendingTriggerForceFeed = true
                if (forceEpisodeReconcile) pendingTriggerForceEpisodeReconcile = true
                return activeTriggerJob!!
            }
            pendingTriggerDirty = false
            pendingTriggerSilent = true
            pendingTriggerForceFeed = false
            pendingTriggerForceEpisodeReconcile = false
            val job = scope.launch(ioDispatcher) {
                var nextSilent = silent
                var nextForceFeed = forceFeed
                var nextForceReconcile = forceEpisodeReconcile
                while (true) {
                    syncNow(
                        silent = nextSilent,
                        forceFeed = nextForceFeed,
                        forceEpisodeReconcile = nextForceReconcile,
                    )
                    val shouldRerun = synchronized(triggerLock) {
                        if (pendingTriggerDirty) {
                            nextSilent = pendingTriggerSilent
                            nextForceFeed = pendingTriggerForceFeed
                            nextForceReconcile = pendingTriggerForceEpisodeReconcile
                            pendingTriggerDirty = false
                            pendingTriggerSilent = true
                            pendingTriggerForceFeed = false
                            pendingTriggerForceEpisodeReconcile = false
                            true
                        } else {
                            activeTriggerJob = null
                            false
                        }
                    }
                    if (!shouldRerun) break
                }
            }
            activeTriggerJob = job
            return job
        }
    }

    fun refreshFeedIfStaleAsync(): Job {
        return scope.launch(ioDispatcher) {
            syncMutex.withLock {
                if (verifySessionOwnerOrPurgeLocked() == null || !networkMonitor.isOnline) {
                    return@withLock
                }
                val nowMs = clockMs()
                if (feedSyncHelper.isFeedStale(nowMs)) {
                    runCatching {
                        feedSyncHelper.syncFeedIfNeeded(syncStartedMs = nowMs, force = false)
                    }.onFailure { err ->
                        if (err is CancellationException) throw err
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
                upNextReconciler.flushEpisodeOutbox(
                    awaitingResumeReconcileUuid = awaitingResumeReconcileForUuid,
                    lastSuccessfulSyncEpochMs = appPreferences.lastSyncEpochMsFlow.value ?: 0L,
                )
            }.onFailure { err ->
                if (err is CancellationException) throw err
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
            recordLocalInteraction(now)
            val target = candidate.resolveQueuedTarget(
                existingQueued = existingQueued,
                storedFeed = storedFeed,
                resetCompleted = true,
                nowMs = now,
            )
            recentlyCompletedAtMs.remove(target.uuid)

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
            val outboxType = when (placement) {
                QueuePlacement.PLAY_NOW -> OutboxActionType.UP_NEXT_PLAY_NOW
                QueuePlacement.PLAY_NEXT -> OutboxActionType.UP_NEXT_PLAY_NEXT
                QueuePlacement.PLAY_LAST -> OutboxActionType.UP_NEXT_PLAY_LAST
            }

            localStore.withTransaction {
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

                localStore.replaceQueue(indexed)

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
            }
            localMutationVersion++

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
            val now = clockMs()
            recordLocalInteraction(now)
            localStore.withTransaction {
                localStore.replaceQueue(remaining)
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
            }
            localMutationVersion++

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

            val now = clockMs()
            recordLocalInteraction(now)
            val effectiveDurationSec = finishedEpisode.durationSec.coerceAtLeast(
                finishedEpisode.playedUpToMs / 1000L,
            )
            recentlyCompletedAtMs[finishedEpisode.uuid] = now to effectiveDurationSec

            localStore.withTransaction {
                localStore.replaceQueue(remaining)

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
            }
            localMutationVersion++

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
            if (awaitingResumeReconcileForUuid != uuid) {
                recordLocalInteraction(now)
            }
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
        forceEpisodeReconcile: Boolean = false,
    ): Result<Unit> = withContext(ioDispatcher) {
        syncMutex.withLock {
            val resumeReconcileUuidAtStart = synchronized(interactionLock) {
                awaitingResumeReconcileForUuid
            }
            try {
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
                    val hadStructuralOutboxAtStart = localStore.getOutboxEntries().any {
                        it.type != OutboxActionType.EPISODE_PROGRESS
                    }

                    // 1. Flush episode progress & mark-played outbox actions first
                    val flushedOutbox = upNextReconciler.flushEpisodeOutbox(
                        awaitingResumeReconcileUuid = awaitingResumeReconcileForUuid,
                        lastSuccessfulSyncEpochMs = appPreferences.lastSyncEpochMsFlow.value ?: 0L,
                    )

                    // 2. Flush Up Next queue changes and merge authoritative server queue
                    val upNextOutcome = upNextReconciler.flushAndReconcileUpNext(
                        lastLocalInteractionMs = appPreferences.lastLocalInteractionEpochMs,
                        awaitingResumeReconcileUuid = awaitingResumeReconcileForUuid,
                    )
                    val queueAfterUpNext = upNextOutcome.queue

                    // 3. Enrich missing podcast titles/durations and reconcile remote playedUpTo positions
                    val hasMissingMetadata = queueAfterUpNext.any {
                        it.podcastUuid.isNotBlank() &&
                            (it.podcastTitle.isBlank() || it.durationSec <= 0L || it.enclosureUrl.isBlank())
                    }
                    val hasRemainingStructuralOutbox = localStore.getOutboxEntries().any {
                        it.type != OutboxActionType.EPISODE_PROGRESS
                    }
                    val canSkipEpisodeReconcile = silent &&
                        !forceEpisodeReconcile &&
                        upNextOutcome.wasNotModified &&
                        !hadStructuralOutboxAtStart &&
                        !hasMissingMetadata &&
                        !hasRemainingStructuralOutbox &&
                        lastFullReconcileEpochMs > 0L &&
                        (syncStartedMs - lastFullReconcileEpochMs) < FULL_RECONCILE_TTL_MS

                    if (canSkipEpisodeReconcile) {
                        clearAwaitingResumeReconcileIfMatches(resumeReconcileUuidAtStart)
                        if (includeFeed) {
                            feedSyncHelper.syncFeedIfNeeded(
                                syncStartedMs = syncStartedMs,
                                force = forceFeed,
                                flushedOutbox = flushedOutbox,
                            )
                        }
                        if (queueAfterUpNext.isNotEmpty()) {
                            prefetchQueuedArtworkAsync(queueAfterUpNext, onlyIfNewUncached = true)
                        }
                        if (_syncStatusFlow.value !is SyncStatus.Synced) {
                            _syncStatusFlow.value = SyncStatus.Synced(clockMs())
                        }
                        return@runCatching
                    }

                    val enrichOutcome = upNextReconciler.enrichAndReconcileEpisodes(
                        queue = queueAfterUpNext,
                        syncStartedMs = syncStartedMs,
                        flushedUncompletedProgressUuids = flushedOutbox.uncompletedProgressByUuid.keys,
                        remoteUpNextIsNewer = upNextOutcome.remoteUpNextIsNewer,
                        awaitingResumeReconcileUuidProvider = { awaitingResumeReconcileForUuid },
                        prefetchedRemoteEpisodesByPodcast = flushedOutbox.prefetchedRemoteEpisodesByPodcast,
                    )
                    val fullyReconciledQueue = enrichOutcome.queue
                    if (!enrichOutcome.hadPartialFetchFailure) {
                        lastFullReconcileEpochMs = clockMs()
                    }
                    val mutationVersionBeforeTail = localMutationVersion

                    if (resumeReconcileUuidAtStart != null) {
                        val stillMatched = clearAwaitingResumeReconcileIfMatches(resumeReconcileUuidAtStart)
                        if (stillMatched &&
                            fullyReconciledQueue.any { it.uuid == resumeReconcileUuidAtStart } &&
                            playbackBridge?.isActivelyPlaying(resumeReconcileUuidAtStart) == true
                        ) {
                            recordLocalInteraction(clockMs())
                        }
                    }

                    if (includeFeed) {
                        feedSyncHelper.syncFeedIfNeeded(
                            syncStartedMs = syncStartedMs,
                            force = forceFeed,
                            flushedOutbox = flushedOutbox,
                        )
                    }

                    // Re-read authoritative queue under localMutationMutex after feed fetch so a concurrent
                    // local PLAY_NOW/PLAY_NEXT/PLAY_LAST/REMOVE during feed fetch is never pruned or stomped.
                    val (latestQueue, hadLocalMutationDuringTail) = localMutationMutex.withLock {
                        localStore.getQueue() to (localMutationVersion != mutationVersionBeforeTail)
                    }

                    // Prune in-memory podcast/episode metadata caches to active queue identifiers
                    upNextReconciler.pruneMetadataCachesToActiveQueue(latestQueue)

                    // 4. Prune removed/played audio files, chapters, show notes, and artwork; enqueue downloads for 0..N
                    downloadController.reconcileWithQueue(latestQueue)
                    pruneOrphanedCaches(latestQueue)
                    prefetchQueuedArtworkAsync(latestQueue)

                    // 5. Notify playback engine if index 0 changed (stopping displaced/completed head, but never pausing a newly-started head)
                    //    or gained enriched metadata while paused — unless a local mutation during feed sync already updated playback.
                    if (!hadLocalMutationDuringTail) {
                        val newIndexZero = latestQueue.firstOrNull()
                        val headChanged = newIndexZero?.uuid != previousIndexZeroUuid
                        val newIndexZeroIsActivelyPlaying = newIndexZero != null &&
                            playbackBridge?.isActivelyPlaying(newIndexZero.uuid) == true
                        val anyActivelyPlaying = latestQueue.any {
                            playbackBridge?.isActivelyPlaying(it.uuid) == true
                        } || (previousIndexZeroUuid != null && playbackBridge?.isActivelyPlaying(previousIndexZeroUuid) == true)

                        val headMetadataEnriched = !anyActivelyPlaying &&
                            newIndexZero != null &&
                            previousHead != null &&
                            newIndexZero.uuid == previousHead.uuid &&
                            (
                                newIndexZero.enclosureUrl != previousHead.enclosureUrl ||
                                    newIndexZero.podcastTitle != previousHead.podcastTitle ||
                                    newIndexZero.title != previousHead.title ||
                                    newIndexZero.durationSec != previousHead.durationSec
                                )
                        if ((headChanged && !newIndexZeroIsActivelyPlaying) || headMetadataEnriched) {
                            playbackBridge?.onActiveEpisodeChanged(
                                episode = newIndexZero,
                                autoPlay = false,
                                flushOutgoing = false,
                            )
                        }
                    }

                    val finishedMs = clockMs()
                    appPreferences.setLastSyncEpochMs(finishedMs)
                    _syncStatusFlow.value = SyncStatus.Synced(finishedMs)
                }.onFailure { err ->
                    clearAwaitingResumeReconcileIfMatches(resumeReconcileUuidAtStart)
                    if (err is CancellationException) throw err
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
            } finally {
                clearAwaitingResumeReconcileIfMatches(resumeReconcileUuidAtStart)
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

    private fun prefetchQueuedArtworkAsync(
        queue: List<QueuedEpisodeEntity>,
        onlyIfNewUncached: Boolean = false,
    ) {
        val repo = artworkRepository ?: return
        if (!authStore.isLoggedIn || !networkMonitor.isOnline || queue.isEmpty()) return

        val targets = linkedMapOf<String, String?>()
        for (episode in queue) {
            val podUuid = episode.podcastUuid.trim()
            if (podUuid.isNotEmpty() &&
                podUuid !in targets &&
                !repo.hasCachedArtworkForCurrentMode(podUuid) &&
                !repo.isInFailureCooldown(podUuid)
            ) {
                targets[podUuid] = episode.artworkUrl
            }
        }
        if (targets.isEmpty()) return
        if (onlyIfNewUncached && targets.keys.all { it in lastPrefetchedArtworkPodcastUuids }) {
            return
        }
        lastPrefetchedArtworkPodcastUuids.addAll(targets.keys)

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
        private const val MAX_CONCURRENT_ARTWORK_PREFETCHES = 2
        private const val REPLAY_RECONCILE_GRACE_MS = 2 * 60_000L
        internal const val RECONNECT_SYNC_DEBOUNCE_MS = 1_500L
        internal const val RESUME_RECONCILE_STALE_MS = 10_000L
        internal const val FULL_RECONCILE_TTL_MS = 5 * 60_000L
        internal const val FEED_SYNC_TTL_MS = 5 * 60_000L
        internal const val MAX_FEED_EPISODES = 500
    }
}
