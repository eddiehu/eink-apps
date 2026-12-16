package com.epod.podcasts.data

import android.content.ComponentCallbacks2
import com.epod.eink.system.NetworkMonitor
import com.epod.podcasts.api.AuthSession
import com.epod.podcasts.api.AuthStore
import com.epod.podcasts.api.EpisodePlayingStatus
import com.epod.podcasts.api.PocketCastsApi
import com.epod.podcasts.api.PodcastEpisodesSortOrder
import com.epod.podcasts.api.UpNextChangeEpisodeDto
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong
import kotlin.coroutines.cancellation.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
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
        initialSeekPositionMs: Long? = null,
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
    private val chapterExtractor: ChapterExtractor? = null,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val clockMs: () -> Long = { System.currentTimeMillis() },
    private val localMutationMutex: Mutex = Mutex(),
    private val feedBackfillMaxPoolEpisodes: Int = FEED_BACKFILL_MAX_POOL_EPISODES,
    private val feedBackfillPageSize: Int = FEED_BACKFILL_PAGE_SIZE,
) {
    private val syncMutex = Mutex()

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

    private val sessionEpoch = AtomicLong(0L)

    @Volatile
    private var artworkPrefetchJob: Job? = null

    @Volatile
    private var lastFullReconcileEpochMs: Long = 0L

    @Volatile
    private var lastSubscribedPodcastsSyncEpochMs: Long = 0L

    @Volatile
    private var localMutationVersion: Long = 0L

    @Volatile
    private var awaitingResumeReconcileForUuid: String? = null

    @Volatile
    private var activeDetailPodcastUuid: String? = null

    @Volatile
    private var protectedDetailEpisodeUuids: Set<String> = emptySet()

    private val triggerLock = Any()
    private var activeTriggerJob: Job? = null
    private var pendingTriggerDirty: Boolean = false
    private var pendingTriggerSilent: Boolean = true
    private var pendingTriggerForceFeed: Boolean = false
    private var pendingTriggerForceEpisodeReconcile: Boolean = false
    private val lastPrefetchedArtworkPodcastUuids = ConcurrentHashMap.newKeySet<String>()
    private val subscribedPodcastTitlesCache = ConcurrentHashMap<String, String>()

    private data class RawPodcastDetailSnapshot(
        val podcastUuid: String,
        val title: String,
        val author: String,
        val description: String,
        val sortOrder: PodcastEpisodesSortOrder,
        val episodes: List<PodcastDetailEpisode>,
        val latestEpisodeEpochMs: Long,
        val ownerUserUuid: String,
        val sessionEpoch: Long,
    )

    private val _detailMutationVersionFlow = MutableStateFlow(0L)
    val detailMutationVersionFlow: StateFlow<Long> = _detailMutationVersionFlow.asStateFlow()

    private val podcastDetailCacheLock = Any()
    private val podcastDetailLru = LinkedHashMap<String, RawPodcastDetailSnapshot>(8, 0.75f, true)

    private val interactionLock = Any()
    private val recentlyReplayedAtMs = ConcurrentHashMap<String, Long>()
    private val recentlyCompletedAtMs = ConcurrentHashMap<String, Pair<Long, Long>>()

    private val _syncStatusFlow = MutableStateFlow<SyncStatus>(
        appPreferences.lastSyncEpochMsFlow.value?.let { SyncStatus.Synced(it) } ?: SyncStatus.Idle,
    )
    val syncStatusFlow: StateFlow<SyncStatus> = _syncStatusFlow.asStateFlow()

    private val _isFeedSyncingFlow = MutableStateFlow(false)
    val isFeedSyncingFlow: StateFlow<Boolean> = _isFeedSyncingFlow.asStateFlow()

    private val _isSubscribedPodcastsSyncingFlow = MutableStateFlow(false)
    val isSubscribedPodcastsSyncingFlow: StateFlow<Boolean> =
        _isSubscribedPodcastsSyncingFlow.asStateFlow()

    val subscribedPodcastsFlow: StateFlow<List<SubscribedPodcastEntity>> =
        localStore.observeSubscribedPodcasts()
            .stateIn(scope, SharingStarted.Eagerly, emptyList())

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
        cachedSubscribedPodcastTitle = { podUuid ->
            subscribedPodcastTitlesCache[podUuid]
                ?: subscribedPodcastsFlow.value.firstOrNull { it.uuid == podUuid }?.title?.takeIf { it.isNotBlank() }
        },
        syncSubscribedPodcastsIfStaleLocked = {
            val result = syncSubscribedPodcastsLocked(force = false)
            if (result.isFailure && !authStore.isLoggedIn) {
                throw result.exceptionOrNull() ?: IllegalStateException("Session expired")
            }
        },
        playbackBridgeProvider = { playbackBridge },
        activeRecentlyCompleted = ::activeRecentlyCompleted,
        clearRecentlyCompleted = { uuid -> recentlyCompletedAtMs.remove(uuid) },
        isWithinReplayGrace = ::isWithinReplayGrace,
        clearReplayGrace = { uuid -> recentlyReplayedAtMs.remove(uuid) },
        currentSessionEpoch = { sessionEpoch.get() },
    )

    private val feedBackfillHelper = FeedBackfillHelper(
        api = api,
        authStore = authStore,
        localStore = localStore,
        networkMonitor = networkMonitor,
        scope = scope,
        ioDispatcher = ioDispatcher,
        currentSubscribedPodcasts = { subscribedPodcastsFlow.value },
        syncSubscribedPodcastsIfEmpty = { refreshSubscribedPodcasts(force = false) },
        currentSessionEpoch = { sessionEpoch.get() },
        isSessionValid = ::isSessionValidForMutation,
        activeRecentlyCompleted = ::activeRecentlyCompleted,
        clockMs = clockMs,
        maxPoolEpisodes = feedBackfillMaxPoolEpisodes,
        pageSize = feedBackfillPageSize,
    )

    val feedBackfillStateFlow: StateFlow<FeedBackfillState> = feedBackfillHelper.stateFlow

    val queueFlow: StateFlow<List<QueuedEpisodeEntity>> = localStore.observeQueue()
        .stateIn(scope, SharingStarted.Eagerly, emptyList())

    val feedFlow: StateFlow<List<FeedEpisodeEntity>> = localStore.observeFeed()
        .stateIn(scope, SharingStarted.Eagerly, emptyList())

    val nowPlayingFlow: StateFlow<QueuedEpisodeEntity?> = queueFlow
        .map { it.firstOrNull() }
        .stateIn(scope, SharingStarted.Eagerly, queueFlow.value.firstOrNull())

    init {
        chapterExtractor?.bindPersistenceMutexIfUnset(localMutationMutex)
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
                val hasOrphans = !authStore.isLoggedIn && hasPersistedUserDataLocked()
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
                    (trackedOwner == null && (hadOrphanDataBeforeLogin || hasPersistedUserDataLocked()))
                if (shouldPurge) {
                    purgeLocalSessionDataLocked()
                } else {
                    sessionEpoch.incrementAndGet()
                    synchronized(interactionLock) {
                        awaitingResumeReconcileForUuid = null
                        appPreferences.resetSyncState()
                    }
                    resetInMemorySyncCachesLocked()
                    localMutationMutex.withLock {
                        sessionEpoch.incrementAndGet()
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

    private suspend fun hasPersistedUserDataLocked(): Boolean =
        localStore.getQueue().isNotEmpty() ||
            localStore.getOutboxEntries().isNotEmpty() ||
            localStore.getFeed().isNotEmpty() ||
            localStore.getSubscribedPodcasts().isNotEmpty()

    private suspend fun hasResidualSessionStateLocked(): Boolean {
        return hadActiveSession ||
            lastActiveUserUuid != null ||
            appPreferences.getSessionOwnerUserUuid() != null ||
            feedBackfillHelper.stateFlow.value != FeedBackfillState() ||
            hasPersistedUserDataLocked()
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
        sessionEpoch.incrementAndGet()
        resetInMemorySyncCachesLocked()
        _isFeedSyncingFlow.value = false
        _isSubscribedPodcastsSyncingFlow.value = false
        activeDetailPodcastUuid = null
        protectedDetailEpisodeUuids = emptySet()
        chapterExtractor?.clearCache()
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
            chapterExtractor?.clearCache()
            localStore.clearAllUserData()
            sessionEpoch.incrementAndGet()
        }
        playbackBridge?.onActiveEpisodeChanged(null, autoPlay = false)
        downloadController.deleteAllDownloads()
        _syncStatusFlow.value = SyncStatus.Idle
    }

    private fun isSessionValidForMutation(expectedEpoch: Long, expectedSessionUuid: String?): Boolean {
        if (sessionEpoch.get() != expectedEpoch || !authStore.isLoggedIn) return false
        if (authStore.currentSession?.uuid != expectedSessionUuid) return false
        val ownerUuid = appPreferences.getSessionOwnerUserUuid()
        if (ownerUuid != null && !expectedSessionUuid.isNullOrBlank() && ownerUuid != expectedSessionUuid) {
            return false
        }
        return true
    }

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
        lastSubscribedPodcastsSyncEpochMs = 0L
        synchronized(interactionLock) {
            awaitingResumeReconcileForUuid = null
        }
        upNextReconciler.resetCaches()
        feedSyncHelper.resetCaches()
        feedBackfillHelper.reset()
        recentlyReplayedAtMs.clear()
        recentlyCompletedAtMs.clear()
        lastPrefetchedArtworkPodcastUuids.clear()
        subscribedPodcastTitlesCache.clear()
        clearPodcastDetailCache()
    }

    fun clearPodcastDetailCache() {
        synchronized(podcastDetailCacheLock) {
            podcastDetailLru.clear()
        }
    }

    fun trimMemory(level: Int) {
        if (level >= ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW) {
            clearPodcastDetailCache()
            chapterExtractor?.clearCache()
        }
    }

    fun setActiveDetailPodcastUuid(podcastUuid: String?) {
        activeDetailPodcastUuid = podcastUuid?.trim()?.takeIf { it.isNotEmpty() }
    }

    fun setProtectedDetailEpisodeUuids(episodeUuids: Set<String>) {
        protectedDetailEpisodeUuids = episodeUuids.mapNotNullTo(HashSet()) {
            it.trim().takeIf(String::isNotEmpty)
        }
    }

    fun latestCachedEpisodeEpochMsByPodcast(): Map<String, Long> =
        synchronized(podcastDetailCacheLock) {
            val out = LinkedHashMap<String, Long>(podcastDetailLru.size)
            for ((podUuid, snapshot) in podcastDetailLru) {
                if (snapshot.latestEpisodeEpochMs > 0L) {
                    out[podUuid] = snapshot.latestEpisodeEpochMs
                }
            }
            out
        }

    private fun patchCachedPodcastDetailEpisode(
        podcastUuid: String,
        episodeUuid: String,
        playedUpToMs: Long,
        playingStatus: Int,
        durationSec: Long,
    ) {
        val cleanPod = podcastUuid.trim()
        if (cleanPod.isEmpty() || episodeUuid.isBlank()) return
        synchronized(podcastDetailCacheLock) {
            val existing = podcastDetailLru[cleanPod] ?: return
            var changed = false
            val updatedEpisodes = existing.episodes.map { ep ->
                if (ep.uuid == episodeUuid) {
                    val resolvedDur = durationSec.takeIf { it > 0L } ?: ep.durationSec
                    if (ep.playedUpToMs != playedUpToMs ||
                        ep.playingStatus != playingStatus ||
                        ep.durationSec != resolvedDur
                    ) {
                        changed = true
                        ep.copy(
                            playedUpToMs = playedUpToMs,
                            playingStatus = playingStatus,
                            durationSec = resolvedDur,
                        )
                    } else {
                        ep
                    }
                } else {
                    ep
                }
            }
            if (changed) {
                podcastDetailLru[cleanPod] = existing.copy(episodes = updatedEpisodes)
            }
        }
    }

    fun isSubscribedPodcastsStale(nowMs: Long = clockMs()): Boolean =
        lastSubscribedPodcastsSyncEpochMs <= 0L ||
            (nowMs - lastSubscribedPodcastsSyncEpochMs) >= SUBSCRIBED_PODCASTS_TTL_MS

    fun refreshSubscribedPodcastsAsync(force: Boolean = false): Job =
        scope.launch(ioDispatcher) {
            refreshSubscribedPodcasts(force = force)
        }

    suspend fun refreshSubscribedPodcasts(force: Boolean = false): Result<List<SubscribedPodcastEntity>> =
        withContext(ioDispatcher) {
            if (!force && !isSubscribedPodcastsStale(clockMs())) {
                return@withContext Result.success(subscribedPodcastsFlow.value)
            }
            syncMutex.withLock {
                if (verifySessionOwnerOrPurgeLocked() == null) {
                    return@withLock Result.success(emptyList())
                }
                val nowMs = clockMs()
                if (!force && !isSubscribedPodcastsStale(nowMs)) {
                    return@withLock Result.success(subscribedPodcastsFlow.value)
                }
                if (!networkMonitor.isOnline) {
                    return@withLock Result.success(localStore.getSubscribedPodcasts())
                }
                syncSubscribedPodcastsLocked(force = force)
            }
        }

    private suspend fun syncSubscribedPodcastsLocked(force: Boolean): Result<List<SubscribedPodcastEntity>> {
        val nowMs = clockMs()
        if (!force && !isSubscribedPodcastsStale(nowMs)) {
            return Result.success(subscribedPodcastsFlow.value)
        }
        val session = authStore.currentSession ?: return Result.success(emptyList())
        if (!networkMonitor.isOnline) {
            return Result.success(localStore.getSubscribedPodcasts())
        }
        val expectedEpoch = sessionEpoch.get()
        val expectedSessionUuid = session.uuid
        _isSubscribedPodcastsSyncingFlow.value = true
        return try {
            val raw = api.fetchSubscribedPodcasts()
            val fetchedAtMs = clockMs()
            val entities = raw
                .filter { it.uuid.isNotBlank() }
                .distinctBy { it.uuid.trim() }
                .map { dto ->
                    SubscribedPodcastEntity(
                        uuid = dto.uuid.trim(),
                        title = dto.title?.trim().orEmpty(),
                        author = dto.author?.trim().orEmpty(),
                        thumbnailUrl = dto.thumbnailUrl?.trim()?.takeIf { it.isNotEmpty() },
                        syncedAtMs = fetchedAtMs,
                    )
                }
            val committed = localMutationMutex.withLock {
                if (!isSessionValidForMutation(expectedEpoch, expectedSessionUuid)) {
                    false
                } else {
                    localStore.replaceSubscribedPodcasts(entities)
                    subscribedPodcastTitlesCache.clear()
                    for (pod in entities) {
                        if (pod.title.isNotBlank()) {
                            subscribedPodcastTitlesCache[pod.uuid] = pod.title
                        }
                    }
                    // Always advance shared TTL even when the account follows 0 podcasts.
                    lastSubscribedPodcastsSyncEpochMs = fetchedAtMs
                    true
                }
            }
            Result.success(if (committed) entities else emptyList())
        } catch (ce: CancellationException) {
            throw ce
        } catch (t: Throwable) {
            if (!authStore.isLoggedIn) {
                purgeLocalSessionDataLocked()
            }
            Result.failure(t)
        } finally {
            _isSubscribedPodcastsSyncingFlow.value = false
        }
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

    fun loadMoreFeedEpisodes(retry: Boolean = false) {
        feedBackfillHelper.loadMore(retry = retry)
    }

    fun resetFeedBackfill() {
        feedBackfillHelper.reset()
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

    private data class QueueMutationOutcome(
        val indexedQueue: List<QueuedEpisodeEntity>,
        val activeChange: Triple<QueuedEpisodeEntity?, Boolean, Long?>?,
        val flushOutgoingOnActiveChange: Boolean = true,
        val triggerSync: Boolean = true,
        val reconcileDownloads: Boolean = true,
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
        startPositionMs: Long? = null,
    ): Boolean = withContext(ioDispatcher) {
        val initialSession = authStore.currentSession
        if (!authStore.isLoggedIn || initialSession == null) return@withContext false
        val expectedEpoch = sessionEpoch.get()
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
                        if (playbackBridge?.isActivelyPlaying(existingQueued!!.uuid) == true) {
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
            val baseTarget = candidate.resolveQueuedTarget(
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
            }
            if (clampedStartPosMs != null || isCompleted) {
                val patchedPosMs = if (clampedStartPosMs != null) clampedStartPosMs else 0L
                val patchedStatus = if (clampedStartPosMs != null) {
                    target.playingStatus
                } else {
                    EpisodePlayingStatus.NOT_PLAYED.code
                }
                patchCachedPodcastDetailEpisode(
                    podcastUuid = target.podcastUuid,
                    episodeUuid = target.uuid,
                    playedUpToMs = patchedPosMs,
                    playingStatus = patchedStatus,
                    durationSec = target.durationSec,
                )
                feedBackfillHelper.patchEpisodePlaybackState(
                    episodeUuid = target.uuid,
                    playedUpToMs = patchedPosMs,
                    playingStatus = patchedStatus,
                    durationSec = target.durationSec,
                )
                _detailMutationVersionFlow.value += 1L
            }
            localMutationVersion++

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
            playbackBridge?.onActiveEpisodeChanged(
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
            triggerSyncAsync(silent = false, forceFeed = false)
        }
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
    }

    private suspend fun commitUpNextReplaceAndSync(
        buildReorderedQueue: (List<QueuedEpisodeEntity>) -> List<QueuedEpisodeEntity>?,
    ): Boolean = withContext(ioDispatcher) {
        val initialSession = authStore.currentSession
        if (!authStore.isLoggedIn || initialSession == null) return@withContext false
        val expectedEpoch = sessionEpoch.get()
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
        triggerSyncAsync(silent = false, forceFeed = false)
        true
    }

    /**
     * Moves a non-active Up Next episode (index >= 1) by [delta] slots while leaving index 0
     * (Now Playing) untouched, coalescing pending Up Next outbox actions into a single
     * `UP_NEXT_REPLACE` (`action = 5`) snapshot.
     */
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

    /**
     * Commits a full drag-to-reorder permutation of Up Next tail items (indices `1..lastIndex`).
     * Preserves index `0` untouched and aborts (`false`) if index `0` or the live tail UUID set
     * diverged while the drag was in progress.
     */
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
        localMutationVersion++
    }

    private data class QueuedMarkPlayedOutcome(
        val wasIndexZero: Boolean,
        val nextNowPlaying: QueuedEpisodeEntity?,
        val remainingQueue: List<QueuedEpisodeEntity>,
    )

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
        }
        patchCachedPodcastDetailEpisode(
            podcastUuid = queuedMatch.podcastUuid,
            episodeUuid = queuedMatch.uuid,
            playedUpToMs = effectiveDurationSec * 1000L,
            playingStatus = EpisodePlayingStatus.COMPLETED.code,
            durationSec = effectiveDurationSec,
        )
        feedBackfillHelper.patchEpisodePlaybackState(
            episodeUuid = queuedMatch.uuid,
            playedUpToMs = effectiveDurationSec * 1000L,
            playingStatus = EpisodePlayingStatus.COMPLETED.code,
            durationSec = effectiveDurationSec,
        )
        _detailMutationVersionFlow.value += 1L
        localMutationVersion++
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
        pruneOrphanedCaches(outcome.remainingQueue)
        if (abortIfSessionInvalidated(expectedEpoch, expectedSessionUuid)) {
            return false
        }
        if (outcome.wasIndexZero) {
            playbackBridge?.onActiveEpisodeChanged(outcome.nextNowPlaying, autoPlay = autoPlayNext)
            if (abortIfSessionInvalidated(expectedEpoch, expectedSessionUuid)) {
                return false
            }
        }
        return true
    }

    /**
     * Marks any [candidate] played. If queued in Up Next, removes it from queue, deletes local
     * audio, and advances Now Playing when index 0; if not queued, records `EPISODE_MARK_PLAYED`
     * + updates `feed_episodes` without emitting `UP_NEXT_REMOVE`.
     */
    suspend fun markCandidatePlayed(
        candidate: QueueCandidate,
        autoPlayNext: Boolean = true,
    ): Boolean = withContext(ioDispatcher) {
        if (candidate.uuid.isBlank() || candidate.podcastUuid.isBlank()) return@withContext false
        val initialSession = authStore.currentSession
        if (!authStore.isLoggedIn || initialSession == null) return@withContext false
        val expectedEpoch = sessionEpoch.get()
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
                patchCachedPodcastDetailEpisode(
                    podcastUuid = candidate.podcastUuid,
                    episodeUuid = candidate.uuid,
                    playedUpToMs = effectiveDurationSec * 1000L,
                    playingStatus = EpisodePlayingStatus.COMPLETED.code,
                    durationSec = effectiveDurationSec,
                )
                feedBackfillHelper.patchEpisodePlaybackState(
                    episodeUuid = candidate.uuid,
                    playedUpToMs = effectiveDurationSec * 1000L,
                    playingStatus = EpisodePlayingStatus.COMPLETED.code,
                    durationSec = effectiveDurationSec,
                )
                _detailMutationVersionFlow.value += 1L
                localMutationVersion++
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
        triggerSyncAsync(silent = false, forceFeed = false)
        true
    }

    /**
     * Marks any [candidate] unplayed (`NOT_PLAYED`, position `0L`), enqueues `EPISODE_MARK_UNPLAYED`,
     * updates queue/feed rows and replay grace maps, and seeks the active index-0 player to `0L`.
     */
    suspend fun markCandidateUnplayed(candidate: QueueCandidate): Boolean = withContext(ioDispatcher) {
        if (candidate.uuid.isBlank() || candidate.podcastUuid.isBlank()) return@withContext false
        val initialSession = authStore.currentSession
        if (!authStore.isLoggedIn || initialSession == null) return@withContext false
        val expectedEpoch = sessionEpoch.get()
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
            patchCachedPodcastDetailEpisode(
                podcastUuid = candidate.podcastUuid,
                episodeUuid = candidate.uuid,
                playedUpToMs = 0L,
                playingStatus = EpisodePlayingStatus.NOT_PLAYED.code,
                durationSec = durationSec,
            )
            feedBackfillHelper.patchEpisodePlaybackState(
                episodeUuid = candidate.uuid,
                playedUpToMs = 0L,
                playingStatus = EpisodePlayingStatus.NOT_PLAYED.code,
                durationSec = durationSec,
            )
            _detailMutationVersionFlow.value += 1L
            localMutationVersion++
            indexZero
        } ?: return@withContext false

        if (abortIfSessionInvalidated(expectedEpoch, expectedSessionUuid)) {
            return@withContext false
        }
        if (isIndexZero) {
            playbackBridge?.onRemotePositionUpdated(
                episodeUuid = candidate.uuid,
                positionMs = 0L,
                forceWhilePlaying = true,
            )
            if (abortIfSessionInvalidated(expectedEpoch, expectedSessionUuid)) {
                return@withContext false
            }
        }
        triggerSyncAsync(silent = false, forceFeed = false)
        true
    }

    /**
     * Re-applies live local overlays to an already-cached podcast detail snapshot without performing
     * any network I/O. Returns `null` on LRU miss (or when logged out / session invalidated).
     */
    suspend fun reapplyCachedPodcastDetailOverlays(podcastUuid: String): PodcastDetailData? =
        fetchPodcastDetail(podcastUuid = podcastUuid, forceRefresh = false, allowNetwork = false)

    /**
     * Fetches full per-podcast metadata & user episode state in parallel, left-joining user state
     * onto the catalog (keeping archived/`isDeleted` episodes), caching the raw remote snapshot in
     * a 4-show LRU guarded by `sessionEpoch`, and re-applying live local overlays on every read.
     * Falls back cleanly to local `queue` + `feed` + `subscribed_podcasts` when offline.
     */
    suspend fun fetchPodcastDetail(
        podcastUuid: String,
        forceRefresh: Boolean = false,
        allowNetwork: Boolean = true,
    ): PodcastDetailData? = withContext(ioDispatcher) {
        val cleanUuid = podcastUuid.trim()
        val initialSession = authStore.currentSession
        if (cleanUuid.isEmpty() || !authStore.isLoggedIn || initialSession == null) {
            return@withContext null
        }
        val expectedEpoch = sessionEpoch.get()
        val expectedSessionUuid = initialSession.uuid
        if (!isSessionValidForMutation(expectedEpoch, expectedSessionUuid)) {
            return@withContext null
        }

        var rawSnapshot = if (!forceRefresh) {
            synchronized(podcastDetailCacheLock) {
                podcastDetailLru[cleanUuid]?.takeIf {
                    it.ownerUserUuid == expectedSessionUuid && it.sessionEpoch == expectedEpoch
                }
            }
        } else {
            null
        }

        if (rawSnapshot == null && !allowNetwork) {
            return@withContext null
        }

        if (rawSnapshot == null && networkMonitor.isOnline) {
            val (meta, userResp) = coroutineScope {
                val metaDeferred = async {
                    runCatching { api.fetchPodcastMetadata(cleanUuid, episodeUuid = null) }
                        .onFailure { if (it is CancellationException) throw it }
                        .getOrNull()
                }
                val userDeferred = async {
                    runCatching { api.fetchUserPodcastEpisodesResponse(cleanUuid) }
                        .onFailure { if (it is CancellationException) throw it }
                        .getOrNull()
                }
                metaDeferred.await() to userDeferred.await()
            }

            if (!isSessionValidForMutation(expectedEpoch, expectedSessionUuid)) {
                return@withContext null
            }

            if (meta != null) {
                val subscribed = localStore.getSubscribedPodcasts().firstOrNull { it.uuid == cleanUuid }
                val showTitle = meta.title?.trim()?.takeIf { it.isNotEmpty() }
                    ?: subscribed?.title?.takeIf { it.isNotBlank() }
                    ?: upNextReconciler.cachedPodcastTitle(cleanUuid).orEmpty()
                val showAuthor = meta.author?.trim()?.takeIf { it.isNotEmpty() }
                    ?: subscribed?.author.orEmpty()
                val showDescription = meta.description?.trim().orEmpty()
                val sortOrder = PodcastEpisodesSortOrder.fromCode(userResp?.episodesSortOrder)
                val userByUuid = userResp?.episodes.orEmpty().associateBy { it.uuid }
                val artUrl = subscribed?.thumbnailUrl?.takeIf { it.isNotBlank() }
                    ?: api.podcastArtworkUrl(cleanUuid)

                val catalogEpisodes = meta.episodes.orEmpty()
                    .filter { it.uuid.isNotBlank() }
                    .distinctBy { it.uuid }
                    .map { ep ->
                        val userState = userByUuid[ep.uuid]
                        val durationSec = userState?.durationSecOrNull?.takeIf { it > 0L }
                            ?: ep.duration?.takeIf { it.isFinite() && it >= 0.0 }?.toLong()
                            ?: 0L
                        val playedUpToMs = userState?.playedUpToMsOrNull ?: 0L
                        val playingStatus = EpisodePlayingStatus.fromCode(userState?.playingStatus).code
                        val publishedIso = ep.published?.trim().orEmpty()
                        PodcastDetailEpisode(
                            uuid = ep.uuid,
                            podcastUuid = cleanUuid,
                            podcastTitle = showTitle,
                            title = ep.title?.trim().orEmpty(),
                            enclosureUrl = ep.url?.trim().orEmpty(),
                            publishedIso = publishedIso,
                            publishedEpochMs = parsePublishedEpochMs(publishedIso),
                            durationSec = durationSec,
                            playedUpToMs = playedUpToMs,
                            playingStatus = playingStatus,
                            isArchived = userState?.isDeleted == true,
                            isStarred = userState?.starred == true,
                            artworkUrl = artUrl,
                        )
                    }

                val built = RawPodcastDetailSnapshot(
                    podcastUuid = cleanUuid,
                    title = showTitle,
                    author = showAuthor,
                    description = showDescription,
                    sortOrder = sortOrder,
                    episodes = catalogEpisodes,
                    latestEpisodeEpochMs = catalogEpisodes.maxOfOrNull { it.publishedEpochMs } ?: 0L,
                    ownerUserUuid = expectedSessionUuid,
                    sessionEpoch = expectedEpoch,
                )
                if (isSessionValidForMutation(expectedEpoch, expectedSessionUuid)) {
                    if (userResp != null) {
                        synchronized(podcastDetailCacheLock) {
                            if (isSessionValidForMutation(expectedEpoch, expectedSessionUuid)) {
                                podcastDetailLru[cleanUuid] = built
                                while (podcastDetailLru.size > MAX_PODCAST_DETAIL_LRU_ENTRIES) {
                                    val eldest = podcastDetailLru.entries.firstOrNull()?.key ?: break
                                    podcastDetailLru.remove(eldest)
                                }
                            }
                        }
                    }
                    rawSnapshot = built
                }
            }
        }

        localMutationMutex.withLock {
            if (!isSessionValidForMutation(expectedEpoch, expectedSessionUuid)) {
                return@withLock null
            }

            val subscribed = localStore.getSubscribedPodcasts().firstOrNull { it.uuid == cleanUuid }
            val artUrl = subscribed?.thumbnailUrl?.takeIf { it.isNotBlank() }
                ?: api.podcastArtworkUrl(cleanUuid)

            if (rawSnapshot == null) {
                return@withLock buildOfflinePodcastDetailFallback(
                    podcastUuid = cleanUuid,
                    subscribed = subscribed,
                    artUrl = artUrl,
                )
            }

            val overlaid = applyLiveOverlaysToPodcastDetail(
                episodes = rawSnapshot.episodes,
                sortOrder = rawSnapshot.sortOrder,
            )
            PodcastDetailData(
                podcastUuid = cleanUuid,
                title = rawSnapshot.title,
                author = rawSnapshot.author,
                description = rawSnapshot.description,
                artworkUrl = artUrl,
                sortOrder = rawSnapshot.sortOrder,
                episodes = overlaid,
                isFromOfflineFallback = false,
            )
        }
    }

    private suspend fun buildOfflinePodcastDetailFallback(
        podcastUuid: String,
        subscribed: SubscribedPodcastEntity?,
        artUrl: String,
    ): PodcastDetailData? {
        val matchingQueue = localStore.getQueue().filter { it.podcastUuid == podcastUuid }
        val matchingFeed = localStore.getFeed().filter { it.podcastUuid == podcastUuid }
        if (subscribed == null && matchingQueue.isEmpty() && matchingFeed.isEmpty()) {
            return null
        }
        val showTitle = subscribed?.title?.takeIf { it.isNotBlank() }
            ?: matchingQueue.firstOrNull { it.podcastTitle.isNotBlank() }?.podcastTitle
            ?: matchingFeed.firstOrNull { it.podcastTitle.isNotBlank() }?.podcastTitle
            ?: upNextReconciler.cachedPodcastTitle(podcastUuid).orEmpty()
        val showAuthor = subscribed?.author.orEmpty()

        val feedByUuid = matchingFeed.associateBy { it.uuid }
        val merged = LinkedHashMap<String, PodcastDetailEpisode>()
        for (q in matchingQueue) {
            val f = feedByUuid[q.uuid]
            val pubIso = q.publishedIso.ifBlank { f?.publishedIso.orEmpty() }
            val pubEpoch = f?.publishedEpochMs?.takeIf { it > 0L } ?: parsePublishedEpochMs(pubIso)
            merged[q.uuid] = PodcastDetailEpisode(
                uuid = q.uuid,
                podcastUuid = podcastUuid,
                podcastTitle = q.podcastTitle.ifBlank { showTitle },
                title = q.title.ifBlank { f?.title.orEmpty() },
                enclosureUrl = q.enclosureUrl.ifBlank { f?.enclosureUrl.orEmpty() },
                publishedIso = pubIso,
                publishedEpochMs = pubEpoch,
                durationSec = q.durationSec.takeIf { it > 0L } ?: f?.durationSec ?: 0L,
                playedUpToMs = q.playedUpToMs,
                playingStatus = q.playingStatus,
                isArchived = f?.isArchived ?: false,
                artworkUrl = q.artworkUrl ?: f?.artworkUrl ?: artUrl,
            )
        }
        for (f in matchingFeed) {
            if (f.uuid in merged) continue
            merged[f.uuid] = PodcastDetailEpisode(
                uuid = f.uuid,
                podcastUuid = podcastUuid,
                podcastTitle = f.podcastTitle.ifBlank { showTitle },
                title = f.title,
                enclosureUrl = f.enclosureUrl,
                publishedIso = f.publishedIso,
                publishedEpochMs = f.publishedEpochMs,
                durationSec = f.durationSec,
                playedUpToMs = f.playedUpToMs,
                playingStatus = f.playingStatus,
                isArchived = f.isArchived,
                artworkUrl = f.artworkUrl ?: artUrl,
            )
        }
        val overlaid = applyLiveOverlaysToPodcastDetail(
            episodes = merged.values.toList(),
            sortOrder = PodcastEpisodesSortOrder.DATE_NEWEST,
        )
        return PodcastDetailData(
            podcastUuid = podcastUuid,
            title = showTitle,
            author = showAuthor,
            description = "",
            artworkUrl = artUrl,
            sortOrder = PodcastEpisodesSortOrder.DATE_NEWEST,
            episodes = overlaid,
            isFromOfflineFallback = true,
        )
    }

    private suspend fun applyLiveOverlaysToPodcastDetail(
        episodes: List<PodcastDetailEpisode>,
        sortOrder: PodcastEpisodesSortOrder,
    ): List<PodcastDetailEpisode> {
        val nowMs = clockMs()
        val liveQueueByUuid = localStore.getQueue().associateBy { it.uuid }
        val liveFeedByUuid = localStore.getFeed().associateBy { it.uuid }
        val latestOutboxByUuid = LinkedHashMap<String, SyncOutboxEntity>()
        for (entry in localStore.getOutboxEntries()) {
            if (entry.type == OutboxActionType.EPISODE_PROGRESS ||
                entry.type == OutboxActionType.EPISODE_MARK_PLAYED ||
                entry.type == OutboxActionType.EPISODE_MARK_UNPLAYED
            ) {
                latestOutboxByUuid[entry.episodeUuid] = entry
            }
        }

        val updated = episodes.map { ep ->
            val pending = latestOutboxByUuid[ep.uuid]
            val queued = liveQueueByUuid[ep.uuid]
            val feed = liveFeedByUuid[ep.uuid]
            val completedEntry = activeRecentlyCompleted(ep.uuid, nowMs)
            val replayedGrace = isWithinReplayGrace(ep.uuid, nowMs)

            val resolvedDurationSec = listOf(
                pending?.durationSec ?: 0L,
                completedEntry?.second ?: 0L,
                queued?.durationSec ?: 0L,
                feed?.durationSec ?: 0L,
                ep.durationSec,
            ).firstOrNull { it > 0L } ?: 0L

            val (playedUpToMs, playingStatus) = when {
                pending != null -> when (pending.type) {
                    OutboxActionType.EPISODE_MARK_PLAYED ->
                        (resolvedDurationSec * 1000L) to EpisodePlayingStatus.COMPLETED.code
                    OutboxActionType.EPISODE_MARK_UNPLAYED ->
                        0L to EpisodePlayingStatus.NOT_PLAYED.code
                    else ->
                        (pending.positionSec.coerceAtLeast(0L) * 1000L) to
                            EpisodePlayingStatus.fromCode(pending.playingStatus).code
                }
                completedEntry != null ->
                    (resolvedDurationSec * 1000L) to EpisodePlayingStatus.COMPLETED.code
                queued != null ->
                    queued.playedUpToMs to queued.playingStatus
                replayedGrace ->
                    if (feed != null && feed.playingStatus != EpisodePlayingStatus.COMPLETED.code) {
                        feed.playedUpToMs to feed.playingStatus
                    } else {
                        0L to EpisodePlayingStatus.NOT_PLAYED.code
                    }
                feed != null ->
                    feed.playedUpToMs to feed.playingStatus
                else -> ep.playedUpToMs to ep.playingStatus
            }

            ep.copy(
                durationSec = resolvedDurationSec,
                playedUpToMs = playedUpToMs,
                playingStatus = playingStatus,
            )
        }
        return sortPodcastDetailEpisodes(updated, sortOrder)
    }

    private fun sortPodcastDetailEpisodes(
        episodes: List<PodcastDetailEpisode>,
        sortOrder: PodcastEpisodesSortOrder,
    ): List<PodcastDetailEpisode> {
        val comparator = when (sortOrder) {
            PodcastEpisodesSortOrder.TITLE_ASC ->
                compareBy<PodcastDetailEpisode>({ it.title.lowercase() }, { it.uuid })
            PodcastEpisodesSortOrder.TITLE_DESC ->
                compareByDescending<PodcastDetailEpisode>({ it.title.lowercase() }).thenBy { it.uuid }
            PodcastEpisodesSortOrder.DATE_OLDEST ->
                compareBy<PodcastDetailEpisode>({ it.publishedEpochMs }, { it.uuid })
            PodcastEpisodesSortOrder.DATE_NEWEST ->
                compareByDescending<PodcastDetailEpisode>({ it.publishedEpochMs }).thenBy { it.uuid }
            PodcastEpisodesSortOrder.LENGTH_ASC ->
                compareBy<PodcastDetailEpisode>({ it.durationSec }, { it.uuid })
            PodcastEpisodesSortOrder.LENGTH_DESC ->
                compareByDescending<PodcastDetailEpisode>({ it.durationSec }).thenBy { it.uuid }
        }
        return episodes.sortedWith(comparator)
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
        val expectedEpoch = sessionEpoch.get()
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
        pruneOrphanedCaches(outcome.indexedQueue)
        if (abortIfSessionInvalidated(expectedEpoch, expectedSessionUuid)) {
            return@withContext false
        }
        outcome.activeChange?.let { (nextHead, autoPlay, _) ->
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
        val expectedEpoch = sessionEpoch.get()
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

        triggerSyncAsync(silent = false, forceFeed = false)
        outcome.nextNowPlaying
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
            if (clampedPosMs > 0L) {
                feedBackfillHelper.patchEpisodePlaybackState(
                    episodeUuid = uuid,
                    playedUpToMs = clampedPosMs,
                    playingStatus = EpisodePlayingStatus.IN_PROGRESS.code,
                    durationSec = if (durationMs > 0L) durationMs / 1000L else 0L,
                )
            }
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
                val session = verifySessionOwnerOrPurgeLocked()
                if (session == null) {
                    return@withLock Result.success(Unit)
                }
                val expectedEpoch = sessionEpoch.get()
                val expectedSessionUuid = session.uuid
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
                            if (forceFeed) {
                                feedBackfillHelper.reset()
                            }
                            feedSyncHelper.syncFeedIfNeeded(
                                syncStartedMs = syncStartedMs,
                                force = forceFeed,
                                flushedOutbox = flushedOutbox,
                            )
                        }
                        if (!isSessionValidForMutation(expectedEpoch, expectedSessionUuid)) {
                            if (!authStore.isLoggedIn && hasResidualSessionStateLocked()) {
                                purgeLocalSessionDataLocked()
                            }
                            return@runCatching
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
                        if (forceFeed) {
                            feedBackfillHelper.reset()
                        }
                        feedSyncHelper.syncFeedIfNeeded(
                            syncStartedMs = syncStartedMs,
                            force = forceFeed,
                            flushedOutbox = flushedOutbox,
                        )
                    }

                    if (!isSessionValidForMutation(expectedEpoch, expectedSessionUuid)) {
                        if (!authStore.isLoggedIn && hasResidualSessionStateLocked()) {
                            purgeLocalSessionDataLocked()
                        }
                        return@runCatching
                    }

                    // Re-read authoritative queue under localMutationMutex after feed fetch so a concurrent
                    // local PLAY_NOW/PLAY_NEXT/PLAY_LAST/REMOVE during feed fetch is never pruned or stomped.
                    val (latestQueue, hadLocalMutationDuringTail) = localMutationMutex.withLock {
                        if (!isSessionValidForMutation(expectedEpoch, expectedSessionUuid)) {
                            return@withLock null
                        }
                        localStore.getQueue() to (localMutationVersion != mutationVersionBeforeTail)
                    } ?: run {
                        if (!authStore.isLoggedIn && hasResidualSessionStateLocked()) {
                            purgeLocalSessionDataLocked()
                        }
                        return@runCatching
                    }

                    // Prune in-memory podcast/episode metadata caches to active queue identifiers
                    upNextReconciler.pruneMetadataCachesToActiveQueue(latestQueue)

                    // 4. Prune removed/played audio files, chapters, show notes, and artwork; enqueue downloads for 0..N
                    downloadController.reconcileWithQueue(latestQueue)
                    pruneOrphanedCaches(latestQueue)
                    prefetchQueuedArtworkAsync(latestQueue)

                    if (!isSessionValidForMutation(expectedEpoch, expectedSessionUuid)) {
                        if (!authStore.isLoggedIn && hasResidualSessionStateLocked()) {
                            purgeLocalSessionDataLocked()
                        }
                        return@runCatching
                    }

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

                    if (!isSessionValidForMutation(expectedEpoch, expectedSessionUuid)) {
                        if (!authStore.isLoggedIn && hasResidualSessionStateLocked()) {
                            purgeLocalSessionDataLocked()
                        }
                        return@runCatching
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
        val activeEpisodeUuids = buildSet {
            for (ep in activeQueue) add(ep.uuid)
            addAll(protectedDetailEpisodeUuids)
        }
        localStore.pruneOrphanedMetadata(activeEpisodeUuids)
        val repo = artworkRepository ?: return
        val activePodcastUuids = buildSet {
            for (ep in activeQueue) {
                ep.podcastUuid.trim().takeIf { it.isNotEmpty() }?.let(::add)
            }
            for (ep in localStore.getFeed()) {
                ep.podcastUuid.trim().takeIf { it.isNotEmpty() }?.let(::add)
            }
            for (pod in localStore.getSubscribedPodcasts()) {
                pod.uuid.trim().takeIf { it.isNotEmpty() }?.let(::add)
            }
            activeDetailPodcastUuid?.let(::add)
        }
        repo.pruneOrphanedArtwork(activePodcastUuids)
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

        val expectedEpoch = sessionEpoch.get()
        artworkPrefetchJob?.cancel()
        artworkPrefetchJob = scope.launch(ioDispatcher) {
            val semaphore = Semaphore(MAX_CONCURRENT_ARTWORK_PREFETCHES)
            coroutineScope {
                for ((podUuid, artUrl) in targets) {
                    if (sessionEpoch.get() != expectedEpoch || !authStore.isLoggedIn || !networkMonitor.isOnline) {
                        break
                    }
                    launch {
                        semaphore.withPermit {
                            if (sessionEpoch.get() != expectedEpoch || !authStore.isLoggedIn || !networkMonitor.isOnline) {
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
        private val EPISODE_STATE_OUTBOX_TYPES = listOf(
            OutboxActionType.EPISODE_PROGRESS,
            OutboxActionType.EPISODE_MARK_PLAYED,
            OutboxActionType.EPISODE_MARK_UNPLAYED,
        )
        private val ALL_EPISODE_AND_UP_NEXT_ITEM_OUTBOX_TYPES = listOf(
            OutboxActionType.UP_NEXT_PLAY_NOW,
            OutboxActionType.UP_NEXT_PLAY_NEXT,
            OutboxActionType.UP_NEXT_PLAY_LAST,
            OutboxActionType.UP_NEXT_REMOVE,
            OutboxActionType.EPISODE_PROGRESS,
            OutboxActionType.EPISODE_MARK_PLAYED,
            OutboxActionType.EPISODE_MARK_UNPLAYED,
        )
        private const val MAX_CONCURRENT_ARTWORK_PREFETCHES = 2
        private const val REPLAY_RECONCILE_GRACE_MS = 2 * 60_000L
        internal const val RECONNECT_SYNC_DEBOUNCE_MS = 1_500L
        internal const val RESUME_RECONCILE_STALE_MS = 10_000L
        internal const val FULL_RECONCILE_TTL_MS = 5 * 60_000L
        internal const val FEED_SYNC_TTL_MS = 5 * 60_000L
        internal const val SUBSCRIBED_PODCASTS_TTL_MS = 5 * 60_000L
        internal const val MAX_PODCAST_DETAIL_LRU_ENTRIES = 4
        internal const val MAX_FEED_EPISODES = 500
        const val FEED_BACKFILL_MAX_POOL_EPISODES = 5_000
        const val FEED_BACKFILL_PAGE_SIZE = 50
        const val FEED_BACKFILL_CONCURRENCY = 6

        fun mergeFeedWithBackfill(
            roomFeed: List<FeedEpisodeEntity>,
            backfillEpisodes: List<FeedEpisodeEntity>,
        ): List<FeedEpisodeEntity> =
            com.epod.podcasts.data.mergeFeedWithBackfill(roomFeed, backfillEpisodes)
    }
}
