package com.epod.podcasts.data.sync

import android.content.ComponentCallbacks2
import com.epod.eink.system.NetworkMonitor
import com.epod.podcasts.api.AuthSession
import com.epod.podcasts.api.AuthStore
import com.epod.podcasts.api.PocketCastsApi
import com.epod.podcasts.api.PodcastEpisodesResponse
import com.epod.podcasts.api.UserPodcastEpisodeDto
import com.epod.podcasts.data.db.AppPreferences
import com.epod.podcasts.data.db.FeedEpisodeEntity
import com.epod.podcasts.data.db.OutboxActionType
import com.epod.podcasts.data.db.PodcastCatalogEntity
import com.epod.podcasts.data.db.PodcastDetailData
import com.epod.podcasts.data.db.PodcastEpisodeEntity
import com.epod.podcasts.data.db.PodcastLocalStore
import com.epod.podcasts.data.db.QueueCandidate
import com.epod.podcasts.data.db.QueuedEpisodeEntity
import com.epod.podcasts.data.db.SubscribedPodcastEntity
import com.epod.podcasts.data.db.toQueueCandidate
import com.epod.podcasts.data.media.ChapterExtractor
import com.epod.podcasts.data.media.EpisodeDownloadController
import com.epod.podcasts.data.media.MonochromeArtworkRepository
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong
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
        initialSeekPositionMs: Long? = null,
    )
    suspend fun onRemotePositionUpdated(
        episodeUuid: String,
        positionMs: Long,
        forceWhilePlaying: Boolean = false,
    )
}

/**
 * Coordinates auth/session isolation, `syncNow` orchestration, trigger coalescing,
 * and orphaned-cache pruning across [UpNextReconciler], [PodcastFeedSyncHelper],
 * [FeedBackfillHelper], [PodcastDetailCacheDelegate], and [PodcastQueueMutationDelegate].
 *
 * Strictly enforces lock ordering: `syncMutex -> localMutationMutex -> podcastDetailCacheLock`.
 */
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

    private val upNextReconciler: UpNextReconciler = UpNextReconciler(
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
            queueMutationDelegate.resolveQueuedTarget(
                candidate = feedEp.toQueueCandidate(),
                existingQueued = null,
                storedFeed = null,
                resetCompleted = false,
                nowMs = 0L,
            )
        },
    )

    private val detailCacheDelegate: PodcastDetailCacheDelegate = PodcastDetailCacheDelegate(
        api = api,
        authStore = authStore,
        localStore = localStore,
        networkMonitor = networkMonitor,
        ioDispatcher = ioDispatcher,
        clockMs = clockMs,
        localMutationMutex = localMutationMutex,
        currentSessionEpoch = { sessionEpoch.get() },
        isSessionValidForMutation = ::isSessionValidForMutation,
        cachedPodcastTitleProvider = upNextReconciler::cachedPodcastTitle,
        activeRecentlyCompleted = ::activeRecentlyCompleted,
        isWithinReplayGrace = ::isWithinReplayGrace,
        patchFeedBackfillPlaybackState = { epUuid, posMs, status, durSec, epoch, sessionUuid ->
            feedBackfillHelper.patchEpisodePlaybackState(
                episodeUuid = epUuid,
                playedUpToMs = posMs,
                playingStatus = status,
                durationSec = durSec,
                expectedSessionEpoch = epoch,
                expectedSessionUuid = sessionUuid,
            )
        },
    )

    val detailMutationVersionFlow: StateFlow<Long> = detailCacheDelegate.detailMutationVersionFlow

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
        onCatalogsUpdatedFromFeed = detailCacheDelegate::onCatalogsUpdatedFromFeed,
    )

    private val feedBackfillHelper: FeedBackfillHelper = FeedBackfillHelper(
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
        isWithinReplayGrace = ::isWithinReplayGrace,
        clockMs = clockMs,
        persistCatalogFromBackfill = { catalog, episodes, expectedEpoch, expectedSessionUuid ->
            localMutationMutex.withLock {
                if (!isSessionValidForMutation(expectedEpoch, expectedSessionUuid)) {
                    return@withLock false
                }
                localStore.replacePodcastCatalog(catalog, episodes)
                detailCacheDelegate.recordPersistedLatestEpisodeEpochIfValid(
                    podcastUuid = catalog.podcastUuid,
                    epochMs = catalog.latestEpisodeEpochMs,
                    expectedEpoch = expectedEpoch,
                    expectedSessionUuid = expectedSessionUuid,
                )
                detailCacheDelegate.evictPodcastCatalog(catalog.podcastUuid)
                true
            }
        },
        persistUserStateFromBackfill = { podUuid, response, fetchedAtMs, expectedEpoch, expectedSessionUuid ->
            localMutationMutex.withLock {
                if (!isSessionValidForMutation(expectedEpoch, expectedSessionUuid)) {
                    return@withLock false
                }
                val statesByUuid = LinkedHashMap<String, UserPodcastEpisodeDto>()
                for (ep in response.episodes.orEmpty()) {
                    val clean = ep.uuid.trim()
                    if (clean.isNotEmpty()) statesByUuid[clean] = ep
                }
                val changed = localStore.applyUserPodcastEpisodeStates(podUuid, statesByUuid, fetchedAtMs)
                detailCacheDelegate.putCachedUserPodcastState(
                    podcastUuid = podUuid,
                    response = response,
                    fetchedAtMs = fetchedAtMs,
                    expectedEpoch = expectedEpoch,
                    expectedSessionUuid = expectedSessionUuid,
                )
                if (changed) {
                    detailCacheDelegate.evictPodcastCatalog(podUuid)
                }
                changed
            }
        },
        pageSize = feedBackfillPageSize,
    )

    private val queueMutationDelegate: PodcastQueueMutationDelegate = PodcastQueueMutationDelegate(
        api = api,
        authStore = authStore,
        localStore = localStore,
        downloadController = downloadController,
        ioDispatcher = ioDispatcher,
        clockMs = clockMs,
        localMutationMutex = localMutationMutex,
        playbackBridgeProvider = { playbackBridge },
        currentSessionEpoch = { sessionEpoch.get() },
        isSessionValidForMutation = ::isSessionValidForMutation,
        abortIfSessionInvalidated = ::abortIfSessionInvalidated,
        recordLocalInteraction = ::recordLocalInteraction,
        awaitingResumeReconcileUuidProvider = { awaitingResumeReconcileForUuid },
        recentlyReplayedAtMs = recentlyReplayedAtMs,
        recentlyCompletedAtMs = recentlyCompletedAtMs,
        incrementLocalMutationVersion = { localMutationVersion++ },
        detailCache = detailCacheDelegate,
        patchFeedBackfillPlaybackState = { epUuid, posMs, status, durSec, epoch, sessionUuid ->
            feedBackfillHelper.patchEpisodePlaybackState(
                episodeUuid = epUuid,
                playedUpToMs = posMs,
                playingStatus = status,
                durationSec = durSec,
                expectedSessionEpoch = epoch,
                expectedSessionUuid = sessionUuid,
            )
        },
        pruneOrphanedCaches = ::pruneOrphanedCaches,
        triggerSyncAsync = { silent, forceFeed -> triggerSyncAsync(silent = silent, forceFeed = forceFeed) },
        flushProgressOutboxAsync = { flushProgressOutboxAsync() },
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
        // Lazily hydrate lightweight latestEpisodeEpochMs map from persisted SQLite catalogs without blocking Main.
        scope.launch(ioDispatcher) {
            val session = authStore.currentSession
            if (authStore.isLoggedIn && session != null && session.uuid.isNotBlank()) {
                val expectedEpoch = sessionEpoch.get()
                val catalogs = runCatching { localStore.getAllPodcastCatalogs() }.getOrNull().orEmpty()
                detailCacheDelegate.recordPersistedLatestEpisodeEpochsIfValid(
                    entries = catalogs.map { it.podcastUuid to it.latestEpisodeEpochMs },
                    expectedEpoch = expectedEpoch,
                    expectedSessionUuid = session.uuid,
                )
            }
        }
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

    // =========================================================================
    // Auth & Session Isolation
    // =========================================================================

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
            localStore.getSubscribedPodcasts().isNotEmpty() ||
            localStore.getAllPodcastCatalogs().isNotEmpty()

    private suspend fun hasResidualSessionStateLocked(): Boolean =
        hadActiveSession ||
            lastActiveUserUuid != null ||
            appPreferences.getSessionOwnerUserUuid() != null ||
            feedBackfillHelper.stateFlow.value != FeedBackfillState() ||
            feedBackfillHelper.hasPendingLocalPatches() ||
            detailCacheDelegate.hasCachedState() ||
            hasPersistedUserDataLocked()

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
            detailCacheDelegate.clearPersistedLatestEpisodeEpochs()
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
        detailCacheDelegate.clearPersistedLatestEpisodeEpochs()
        detailCacheDelegate.clearPodcastDetailCache()
    }

    // =========================================================================
    // Detail Cache & Memory Delegation
    // =========================================================================

    fun clearPodcastDetailCache() = detailCacheDelegate.clearPodcastDetailCache()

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
        detailCacheDelegate.latestCachedEpisodeEpochMsByPodcast()

    internal fun buildCachedPodcastCatalogFromEntities(
        catalog: PodcastCatalogEntity,
        episodes: List<PodcastEpisodeEntity>,
        fallbackTitle: String = "",
        fallbackAuthor: String = "",
        fallbackArtUrl: String? = null,
        ramLoadedAtMs: Long,
        ownerUserUuid: String,
        sessionEpoch: Long,
    ): CachedPodcastCatalog = detailCacheDelegate.buildCachedPodcastCatalogFromEntities(
        catalog = catalog,
        episodes = episodes,
        fallbackTitle = fallbackTitle,
        fallbackAuthor = fallbackAuthor,
        fallbackArtUrl = fallbackArtUrl,
        ramLoadedAtMs = ramLoadedAtMs,
        ownerUserUuid = ownerUserUuid,
        sessionEpoch = sessionEpoch,
    )

    internal fun getCachedPodcastCatalog(
        podcastUuid: String,
        expectedEpoch: Long,
        expectedSessionUuid: String,
        nowMs: Long = clockMs(),
        allowStale: Boolean = false,
    ): CachedPodcastCatalog? = detailCacheDelegate.getCachedPodcastCatalog(
        podcastUuid = podcastUuid,
        expectedEpoch = expectedEpoch,
        expectedSessionUuid = expectedSessionUuid,
        nowMs = nowMs,
        allowStale = allowStale,
    )

    internal fun putCachedPodcastCatalog(catalog: CachedPodcastCatalog) =
        detailCacheDelegate.putCachedPodcastCatalog(catalog)

    internal fun getCachedUserPodcastState(
        podcastUuid: String,
        expectedEpoch: Long,
        expectedSessionUuid: String,
        nowMs: Long = clockMs(),
        allowStale: Boolean = false,
    ): CachedUserPodcastState? = detailCacheDelegate.getCachedUserPodcastState(
        podcastUuid = podcastUuid,
        expectedEpoch = expectedEpoch,
        expectedSessionUuid = expectedSessionUuid,
        nowMs = nowMs,
        allowStale = allowStale,
    )

    internal fun putCachedUserPodcastState(
        podcastUuid: String,
        response: PodcastEpisodesResponse,
        fetchedAtMs: Long,
        expectedEpoch: Long,
        expectedSessionUuid: String,
    ): CachedUserPodcastState? = detailCacheDelegate.putCachedUserPodcastState(
        podcastUuid = podcastUuid,
        response = response,
        fetchedAtMs = fetchedAtMs,
        expectedEpoch = expectedEpoch,
        expectedSessionUuid = expectedSessionUuid,
    )

    suspend fun reapplyCachedPodcastDetailOverlays(
        podcastUuid: String,
        fallbackDetail: PodcastDetailData? = null,
    ): PodcastDetailData? = detailCacheDelegate.reapplyCachedPodcastDetailOverlays(podcastUuid, fallbackDetail)

    suspend fun getCachedPodcastDetailInstant(podcastUuid: String): PodcastDetailData? =
        detailCacheDelegate.getCachedPodcastDetailInstant(podcastUuid)

    suspend fun revalidatePodcastDetailIfStale(
        podcastUuid: String,
        forceRefresh: Boolean = false,
    ): PodcastDetailData? = detailCacheDelegate.revalidatePodcastDetailIfStale(podcastUuid, forceRefresh)

    suspend fun fetchPodcastDetail(
        podcastUuid: String,
        forceRefresh: Boolean = false,
        allowNetwork: Boolean = true,
    ): PodcastDetailData? = detailCacheDelegate.fetchPodcastDetail(podcastUuid, forceRefresh, allowNetwork)

    // =========================================================================
    // Queue & Playback Mutation Delegation
    // =========================================================================

    suspend fun playEpisode(uuid: String) = queueMutationDelegate.playEpisode(uuid)
    suspend fun playFeedEpisode(episode: FeedEpisodeEntity) = queueMutationDelegate.playFeedEpisode(episode)
    suspend fun playCandidateNow(candidate: QueueCandidate, startPositionMs: Long? = null): Boolean =
        queueMutationDelegate.playCandidateNow(candidate, startPositionMs)

    suspend fun playCandidateNext(candidate: QueueCandidate): Boolean =
        queueMutationDelegate.playCandidateNext(candidate)

    suspend fun playCandidateLast(candidate: QueueCandidate): Boolean =
        queueMutationDelegate.playCandidateLast(candidate)

    suspend fun playNext(episode: QueuedEpisodeEntity): Boolean = queueMutationDelegate.playNext(episode)
    suspend fun playFeedEpisodeNext(episode: FeedEpisodeEntity): Boolean =
        queueMutationDelegate.playFeedEpisodeNext(episode)

    suspend fun playLast(episode: QueuedEpisodeEntity): Boolean = queueMutationDelegate.playLast(episode)
    suspend fun playFeedEpisodeLast(episode: FeedEpisodeEntity): Boolean =
        queueMutationDelegate.playFeedEpisodeLast(episode)

    suspend fun moveUpNextEpisodeBy(episodeUuid: String, delta: Int): Boolean =
        queueMutationDelegate.moveUpNextEpisodeBy(episodeUuid, delta)

    suspend fun reorderUpNext(orderedTailUuids: List<String>, expectedHeadUuid: String? = null): Boolean =
        queueMutationDelegate.reorderUpNext(orderedTailUuids, expectedHeadUuid)

    suspend fun markCandidatePlayed(candidate: QueueCandidate, autoPlayNext: Boolean = true): Boolean =
        queueMutationDelegate.markCandidatePlayed(candidate, autoPlayNext)

    suspend fun markCandidateUnplayed(candidate: QueueCandidate): Boolean =
        queueMutationDelegate.markCandidateUnplayed(candidate)

    suspend fun removeFromUpNext(episodeUuid: String): Boolean =
        queueMutationDelegate.removeFromUpNext(episodeUuid)

    suspend fun markPlayedAndAdvance(uuid: String, autoPlayNext: Boolean): QueuedEpisodeEntity? =
        queueMutationDelegate.markPlayedAndAdvance(uuid, autoPlayNext)

    suspend fun recordPlaybackProgress(
        uuid: String,
        positionMs: Long,
        durationMs: Long = 0L,
        flushRemote: Boolean = false,
        expectedSessionEpoch: Long? = null,
    ) = queueMutationDelegate.recordPlaybackProgress(
        uuid = uuid,
        positionMs = positionMs,
        durationMs = durationMs,
        flushRemote = flushRemote,
        expectedSessionEpoch = expectedSessionEpoch,
    )

    // =========================================================================
    // Subscribed Podcasts, Trigger Coalescing & Full Sync Orchestration
    // =========================================================================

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

    fun loadMoreFeedEpisodes(retry: Boolean = false) = feedBackfillHelper.loadMore(retry = retry)
    fun resetFeedBackfill() = feedBackfillHelper.reset()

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
                                clearPodcastDetailCache()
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
                            clearPodcastDetailCache()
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
                    pruneOrphanedCaches(latestQueue, expectedEpoch, expectedSessionUuid)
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

    private suspend fun pruneOrphanedCaches(
        activeQueue: List<QueuedEpisodeEntity>,
        expectedEpoch: Long,
        expectedSessionUuid: String?,
    ) {
        val activePodcastUuidsForArtwork: Set<String>? = localMutationMutex.withLock {
            if (!isSessionValidForMutation(expectedEpoch, expectedSessionUuid)) {
                return@withLock null
            }
            val liveQueue = localStore.getQueue()
            val activeEpisodeUuids = buildSet {
                for (ep in activeQueue) add(ep.uuid)
                for (ep in liveQueue) add(ep.uuid)
                addAll(protectedDetailEpisodeUuids)
            }
            localStore.pruneOrphanedMetadata(activeEpisodeUuids)

            val repo = artworkRepository
            val hasPersistedCatalogs = detailCacheDelegate.hasCachedState() ||
                localStore.getAllPodcastCatalogs().isNotEmpty()
            if (repo == null && !hasPersistedCatalogs) {
                return@withLock null
            }

            val subscribedPodcasts = localStore.getSubscribedPodcasts()
            val canPruneCatalogs = hasPersistedCatalogs &&
                (subscribedPodcasts.isNotEmpty() || lastSubscribedPodcastsSyncEpochMs > 0L)
            if (repo == null && !canPruneCatalogs) {
                return@withLock null
            }

            val activePodcastUuids = buildSet {
                for (ep in activeQueue) {
                    ep.podcastUuid.trim().takeIf { it.isNotEmpty() }?.let(::add)
                }
                for (ep in liveQueue) {
                    ep.podcastUuid.trim().takeIf { it.isNotEmpty() }?.let(::add)
                }
                for (ep in localStore.getFeed()) {
                    ep.podcastUuid.trim().takeIf { it.isNotEmpty() }?.let(::add)
                }
                for (pod in subscribedPodcasts) {
                    pod.uuid.trim().takeIf { it.isNotEmpty() }?.let(::add)
                }
                activeDetailPodcastUuid?.let(::add)
            }
            if (canPruneCatalogs) {
                localStore.pruneOrphanedPodcastCatalogs(activePodcastUuids)
                detailCacheDelegate.retainActivePodcasts(activePodcastUuids)
            }
            if (repo != null) activePodcastUuids else null
        }
        val repo = artworkRepository ?: return
        if (activePodcastUuidsForArtwork == null) return
        if (!isSessionValidForMutation(expectedEpoch, expectedSessionUuid)) return
        repo.pruneOrphanedArtwork(activePodcastUuidsForArtwork)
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
        private const val MAX_CONCURRENT_ARTWORK_PREFETCHES = 2
        private const val REPLAY_RECONCILE_GRACE_MS = 2 * 60_000L
        internal const val RECONNECT_SYNC_DEBOUNCE_MS = 1_500L
        internal const val RESUME_RECONCILE_STALE_MS = 10_000L
        internal const val FULL_RECONCILE_TTL_MS = 5 * 60_000L
        internal const val FEED_SYNC_TTL_MS = 5 * 60_000L
        internal const val SUBSCRIBED_PODCASTS_TTL_MS = 5 * 60_000L
        internal const val MAX_RAM_PODCAST_CATALOG_ENTRIES = 8
        internal const val RAM_PODCAST_CATALOG_TTL_MS = 3 * 60_000L
        internal const val MAX_RAM_USER_EPISODE_STATE_ENTRIES = 8
        internal const val RAM_USER_EPISODE_STATE_TTL_MS = 3 * 60_000L
        internal const val DISK_PODCAST_CATALOG_SWR_MS = 24 * 60 * 60_000L
        internal const val DISK_USER_EPISODE_STATE_SWR_MS = 20 * 60_000L
        internal const val DISK_ARTWORK_REVALIDATE_MS = 7 * 24 * 60 * 60_000L
        internal const val MAX_FEED_EPISODES = 500
        const val FEED_BACKFILL_MAX_POOL_EPISODES = 5_000
        const val FEED_BACKFILL_PAGE_SIZE = 50
        const val FEED_BACKFILL_CONCURRENCY = 6
        const val FEED_BACKFILL_USER_STATE_CONCURRENCY = 4

        fun mergeFeedWithBackfill(
            roomFeed: List<FeedEpisodeEntity>,
            backfillEpisodes: List<FeedEpisodeEntity>,
        ): List<FeedEpisodeEntity> =
            com.epod.podcasts.data.sync.mergeFeedWithBackfill(roomFeed, backfillEpisodes)
    }
}
