package com.epod.podcasts.data

import android.content.ComponentCallbacks2
import com.epod.eink.system.NetworkMonitor
import com.epod.podcasts.api.AuthSession
import com.epod.podcasts.api.AuthStore
import com.epod.podcasts.api.ConditionalFetchResult
import com.epod.podcasts.api.EpisodePlayingStatus
import com.epod.podcasts.api.PocketCastsApi
import com.epod.podcasts.api.PodcastCacheInfoDto
import com.epod.podcasts.api.PodcastEpisodesResponse
import com.epod.podcasts.api.PodcastEpisodesSortOrder
import com.epod.podcasts.api.UpNextChangeEpisodeDto
import com.epod.podcasts.api.UserPodcastEpisodeDto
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
import kotlinx.coroutines.flow.update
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

    private val _detailMutationVersionFlow = MutableStateFlow(0L)
    val detailMutationVersionFlow: StateFlow<Long> = _detailMutationVersionFlow.asStateFlow()

    private val podcastDetailCacheLock = Any()
    private val persistedLatestEpisodeEpochByPodcast = HashMap<String, Long>()
    private val podcastCatalogCache = LinkedHashMap<String, CachedPodcastCatalog>(16, 0.75f, true)
    private val userEpisodeStateCache = LinkedHashMap<String, CachedUserPodcastState>(16, 0.75f, true)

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
        onCatalogsUpdatedFromFeed = { affectedPodcastUuids, feedEntities, expectedEpoch, expectedSessionUuid ->
            synchronized(podcastDetailCacheLock) {
                for (podUuid in affectedPodcastUuids) {
                    podcastCatalogCache.remove(podUuid)
                }
                if (isSessionValidForMutation(expectedEpoch, expectedSessionUuid)) {
                    for (ep in feedEntities) {
                        val podUuid = ep.podcastUuid.trim()
                        if (podUuid in affectedPodcastUuids && ep.publishedEpochMs > 0L) {
                            val prev = persistedLatestEpisodeEpochByPodcast[podUuid] ?: 0L
                            if (ep.publishedEpochMs > prev) {
                                persistedLatestEpisodeEpochByPodcast[podUuid] = ep.publishedEpochMs
                            }
                        }
                    }
                }
            }
        },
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
        isWithinReplayGrace = ::isWithinReplayGrace,
        clockMs = clockMs,
        persistCatalogFromBackfill = { catalog, episodes, expectedEpoch, expectedSessionUuid ->
            localMutationMutex.withLock {
                if (!isSessionValidForMutation(expectedEpoch, expectedSessionUuid)) {
                    return@withLock false
                }
                localStore.replacePodcastCatalog(catalog, episodes)
                recordPersistedLatestEpisodeEpochIfValid(
                    podcastUuid = catalog.podcastUuid,
                    epochMs = catalog.latestEpisodeEpochMs,
                    expectedEpoch = expectedEpoch,
                    expectedSessionUuid = expectedSessionUuid,
                )
                synchronized(podcastDetailCacheLock) {
                    podcastCatalogCache.remove(catalog.podcastUuid)
                }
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
                putCachedUserPodcastState(
                    podcastUuid = podUuid,
                    response = response,
                    fetchedAtMs = fetchedAtMs,
                    expectedEpoch = expectedEpoch,
                    expectedSessionUuid = expectedSessionUuid,
                )
                if (changed) {
                    synchronized(podcastDetailCacheLock) {
                        podcastCatalogCache.remove(podUuid)
                    }
                }
                changed
            }
        },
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
        // Lazily hydrate lightweight latestEpisodeEpochMs map from persisted SQLite catalogs without blocking Main.
        scope.launch(ioDispatcher) {
            val session = authStore.currentSession
            if (authStore.isLoggedIn && session != null && session.uuid.isNotBlank()) {
                val expectedEpoch = sessionEpoch.get()
                val catalogs = runCatching { localStore.getAllPodcastCatalogs() }.getOrNull().orEmpty()
                recordPersistedLatestEpisodeEpochsIfValid(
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

    private suspend fun hasResidualSessionStateLocked(): Boolean {
        return hadActiveSession ||
            lastActiveUserUuid != null ||
            appPreferences.getSessionOwnerUserUuid() != null ||
            feedBackfillHelper.stateFlow.value != FeedBackfillState() ||
            feedBackfillHelper.hasPendingLocalPatches() ||
            synchronized(podcastDetailCacheLock) {
                persistedLatestEpisodeEpochByPodcast.isNotEmpty() ||
                    podcastCatalogCache.isNotEmpty() ||
                    userEpisodeStateCache.isNotEmpty()
            } ||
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
            clearPersistedLatestEpisodeEpochsLocked()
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
        clearPersistedLatestEpisodeEpochsLocked()
        clearPodcastDetailCache()
    }

    private fun recordPersistedLatestEpisodeEpochIfValid(
        podcastUuid: String,
        epochMs: Long,
        expectedEpoch: Long,
        expectedSessionUuid: String?,
    ) {
        val cleanUuid = podcastUuid.trim()
        if (cleanUuid.isEmpty() || epochMs <= 0L) return
        synchronized(podcastDetailCacheLock) {
            if (!isSessionValidForMutation(expectedEpoch, expectedSessionUuid)) return
            val prev = persistedLatestEpisodeEpochByPodcast[cleanUuid] ?: 0L
            if (epochMs > prev) {
                persistedLatestEpisodeEpochByPodcast[cleanUuid] = epochMs
            }
        }
    }

    private fun recordPersistedLatestEpisodeEpochsIfValid(
        entries: Iterable<Pair<String, Long>>,
        expectedEpoch: Long,
        expectedSessionUuid: String?,
    ) {
        synchronized(podcastDetailCacheLock) {
            if (!isSessionValidForMutation(expectedEpoch, expectedSessionUuid)) return
            for ((rawUuid, epochMs) in entries) {
                val cleanUuid = rawUuid.trim()
                if (cleanUuid.isNotEmpty() && epochMs > 0L) {
                    val prev = persistedLatestEpisodeEpochByPodcast[cleanUuid] ?: 0L
                    if (epochMs > prev) {
                        persistedLatestEpisodeEpochByPodcast[cleanUuid] = epochMs
                    }
                }
            }
        }
    }

    private fun clearPersistedLatestEpisodeEpochsLocked() {
        synchronized(podcastDetailCacheLock) {
            persistedLatestEpisodeEpochByPodcast.clear()
        }
    }

    fun clearPodcastDetailCache() {
        synchronized(podcastDetailCacheLock) {
            podcastCatalogCache.clear()
            userEpisodeStateCache.clear()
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
            val out = LinkedHashMap<String, Long>(
                persistedLatestEpisodeEpochByPodcast.size + MAX_RAM_PODCAST_CATALOG_ENTRIES,
            )
            for ((podUuid, epochMs) in persistedLatestEpisodeEpochByPodcast) {
                if (epochMs > 0L) {
                    out[podUuid] = epochMs
                }
            }
            for ((podUuid, catalog) in podcastCatalogCache) {
                if (catalog.latestEpisodeEpochMs > 0L) {
                    val prev = out[podUuid] ?: 0L
                    if (catalog.latestEpisodeEpochMs > prev) {
                        out[podUuid] = catalog.latestEpisodeEpochMs
                    }
                }
            }
            out
        }

    internal fun buildCachedPodcastCatalogFromEntities(
        catalog: PodcastCatalogEntity,
        episodes: List<PodcastEpisodeEntity>,
        fallbackTitle: String = "",
        fallbackAuthor: String = "",
        fallbackArtUrl: String? = null,
        ramLoadedAtMs: Long,
        ownerUserUuid: String,
        sessionEpoch: Long,
    ): CachedPodcastCatalog {
        val cleanUuid = catalog.podcastUuid.trim()
        val showTitle = catalog.title.trim().takeIf { it.isNotEmpty() }
            ?: fallbackTitle.trim().takeIf { it.isNotEmpty() }
            ?: upNextReconciler.cachedPodcastTitle(cleanUuid).orEmpty()
        val showAuthor = catalog.author.trim().takeIf { it.isNotEmpty() }
            ?: fallbackAuthor.trim()
        val artUrl = catalog.artworkUrl?.trim()?.takeIf { it.isNotEmpty() }
            ?: fallbackArtUrl?.trim()?.takeIf { it.isNotEmpty() }
            ?: api.podcastArtworkUrl(cleanUuid)
        val detailEpisodes = episodes.map { ep ->
            PodcastDetailEpisode(
                uuid = ep.uuid,
                podcastUuid = cleanUuid,
                podcastTitle = showTitle,
                title = ep.title,
                enclosureUrl = ep.enclosureUrl,
                publishedIso = ep.publishedIso,
                publishedEpochMs = ep.publishedEpochMs,
                durationSec = ep.durationSec,
                playedUpToMs = ep.playedUpToMs,
                playingStatus = ep.playingStatus,
                isArchived = ep.isArchived,
                isStarred = ep.isStarred,
                artworkUrl = artUrl,
            )
        }
        val latestEpoch = maxOf(
            catalog.latestEpisodeEpochMs,
            detailEpisodes.maxOfOrNull { it.publishedEpochMs } ?: 0L,
        )
        return CachedPodcastCatalog(
            podcastUuid = cleanUuid,
            title = showTitle,
            author = showAuthor,
            description = catalog.description,
            artworkUrl = artUrl,
            episodes = detailEpisodes,
            latestEpisodeEpochMs = latestEpoch,
            catalogEtag = catalog.catalogEtag,
            catalogLastModified = catalog.catalogLastModified,
            diskFetchedAtMs = catalog.catalogFetchedAtMs,
            userStateFetchedAtMs = catalog.userStateFetchedAtMs,
            isDirty = catalog.isDirty,
            ramLoadedAtMs = ramLoadedAtMs,
            ownerUserUuid = ownerUserUuid,
            sessionEpoch = sessionEpoch,
        )
    }

    internal fun getCachedPodcastCatalog(
        podcastUuid: String,
        expectedEpoch: Long,
        expectedSessionUuid: String,
        nowMs: Long = clockMs(),
        allowStale: Boolean = false,
    ): CachedPodcastCatalog? {
        val cleanUuid = podcastUuid.trim()
        if (cleanUuid.isEmpty()) return null
        return synchronized(podcastDetailCacheLock) {
            if (!isSessionValidForMutation(expectedEpoch, expectedSessionUuid)) {
                return@synchronized null
            }
            val entry = podcastCatalogCache[cleanUuid] ?: return@synchronized null
            if (entry.ownerUserUuid != expectedSessionUuid || entry.sessionEpoch != expectedEpoch) {
                return@synchronized null
            }
            if (!allowStale && (nowMs - entry.ramLoadedAtMs) >= RAM_PODCAST_CATALOG_TTL_MS) {
                return@synchronized null
            }
            entry
        }
    }

    internal fun putCachedPodcastCatalog(catalog: CachedPodcastCatalog) {
        val cleanUuid = catalog.podcastUuid.trim()
        if (cleanUuid.isEmpty()) return
        synchronized(podcastDetailCacheLock) {
            if (!isSessionValidForMutation(catalog.sessionEpoch, catalog.ownerUserUuid)) {
                return
            }
            podcastCatalogCache[cleanUuid] = catalog
            while (podcastCatalogCache.size > MAX_RAM_PODCAST_CATALOG_ENTRIES) {
                val eldest = podcastCatalogCache.entries.firstOrNull()?.key ?: break
                podcastCatalogCache.remove(eldest)
            }
        }
    }

    internal fun getCachedUserPodcastState(
        podcastUuid: String,
        expectedEpoch: Long,
        expectedSessionUuid: String,
        nowMs: Long = clockMs(),
        allowStale: Boolean = false,
    ): CachedUserPodcastState? {
        val cleanUuid = podcastUuid.trim()
        if (cleanUuid.isEmpty()) return null
        return synchronized(podcastDetailCacheLock) {
            if (!isSessionValidForMutation(expectedEpoch, expectedSessionUuid)) {
                return@synchronized null
            }
            val entry = userEpisodeStateCache[cleanUuid] ?: return@synchronized null
            if (entry.ownerUserUuid != expectedSessionUuid || entry.sessionEpoch != expectedEpoch) {
                return@synchronized null
            }
            if (!allowStale && (!entry.isFromServer || (nowMs - entry.fetchedAtMs) >= RAM_USER_EPISODE_STATE_TTL_MS)) {
                return@synchronized null
            }
            entry
        }
    }

    internal fun putCachedUserPodcastState(
        podcastUuid: String,
        response: PodcastEpisodesResponse,
        fetchedAtMs: Long,
        expectedEpoch: Long,
        expectedSessionUuid: String,
    ): CachedUserPodcastState? {
        val cleanUuid = podcastUuid.trim()
        if (cleanUuid.isEmpty()) return null
        val byUuid = LinkedHashMap<String, UserPodcastEpisodeDto>()
        for (ep in response.episodes.orEmpty()) {
            val epUuid = ep.uuid.trim()
            if (epUuid.isNotEmpty()) {
                byUuid[epUuid] = ep
            }
        }
        val entry = CachedUserPodcastState(
            episodesByUuid = byUuid,
            fetchedAtMs = fetchedAtMs,
            ownerUserUuid = expectedSessionUuid,
            sessionEpoch = expectedEpoch,
            isFromServer = true,
        )
        synchronized(podcastDetailCacheLock) {
            if (!isSessionValidForMutation(expectedEpoch, expectedSessionUuid)) {
                return null
            }
            userEpisodeStateCache[cleanUuid] = entry
            while (userEpisodeStateCache.size > MAX_RAM_USER_EPISODE_STATE_ENTRIES) {
                val eldest = userEpisodeStateCache.entries.firstOrNull()?.key ?: break
                userEpisodeStateCache.remove(eldest)
            }
        }
        return entry
    }

    private fun patchCachedPodcastDetailEpisode(
        podcastUuid: String,
        episodeUuid: String,
        playedUpToMs: Long,
        playingStatus: Int,
        durationSec: Long,
    ) {
        val cleanPod = podcastUuid.trim()
        val cleanEp = episodeUuid.trim()
        if (cleanPod.isEmpty() || cleanEp.isEmpty()) return
        val session = authStore.currentSession
        val sessionUuid = session?.uuid?.takeIf { it.isNotBlank() }
        val currentEpoch = sessionEpoch.get()
        var sessionValid = false
        if (sessionUuid != null) {
            synchronized(podcastDetailCacheLock) {
                if (isSessionValidForMutation(currentEpoch, sessionUuid)) {
                    sessionValid = true
                    val existing = userEpisodeStateCache[cleanPod]?.takeIf {
                        it.ownerUserUuid == sessionUuid && it.sessionEpoch == currentEpoch
                    }
                    val existingEp = existing?.episodesByUuid?.get(cleanEp)
                    val resolvedDurSec = durationSec.takeIf { it > 0L }
                        ?: existingEp?.durationSecOrNull
                        ?: 0L
                    val updatedDto = UserPodcastEpisodeDto(
                        uuid = cleanEp,
                        duration = resolvedDurSec.takeIf { it > 0L }?.toDouble() ?: existingEp?.duration,
                        playingStatus = playingStatus,
                        playedUpTo = playedUpToMs.coerceAtLeast(0L) / 1000.0,
                        isDeleted = existingEp?.isDeleted,
                        starred = existingEp?.starred,
                    )
                    val updatedMap = LinkedHashMap<String, UserPodcastEpisodeDto>(
                        (existing?.episodesByUuid?.size ?: 0) + 1,
                    )
                    if (existing != null) {
                        updatedMap.putAll(existing.episodesByUuid)
                    }
                    updatedMap[cleanEp] = updatedDto
                    userEpisodeStateCache[cleanPod] = if (existing != null) {
                        existing.copy(episodesByUuid = updatedMap)
                    } else {
                        CachedUserPodcastState(
                            episodesByUuid = updatedMap,
                            fetchedAtMs = 0L,
                            ownerUserUuid = sessionUuid,
                            sessionEpoch = currentEpoch,
                            isFromServer = false,
                        )
                    }
                    while (userEpisodeStateCache.size > MAX_RAM_USER_EPISODE_STATE_ENTRIES) {
                        val eldest = userEpisodeStateCache.entries.firstOrNull()?.key ?: break
                        userEpisodeStateCache.remove(eldest)
                    }

                    // Keep RAM catalog entry coherent when present.
                    val cachedCatalog = podcastCatalogCache[cleanPod]?.takeIf {
                        it.ownerUserUuid == sessionUuid && it.sessionEpoch == currentEpoch
                    }
                    if (cachedCatalog != null) {
                        val idx = cachedCatalog.episodes.indexOfFirst { it.uuid == cleanEp }
                        if (idx >= 0) {
                            val ep = cachedCatalog.episodes[idx]
                            val nextDur = durationSec.takeIf { it > 0L } ?: ep.durationSec
                            val updatedEp = ep.copy(
                                playedUpToMs = playedUpToMs,
                                playingStatus = playingStatus,
                                durationSec = nextDur,
                            )
                            if (updatedEp != ep) {
                                val nextList = ArrayList(cachedCatalog.episodes)
                                nextList[idx] = updatedEp
                                podcastCatalogCache[cleanPod] = cachedCatalog.copy(episodes = nextList)
                            }
                        }
                    }
                }
            }
        }
        if (sessionValid && sessionUuid != null && isSessionValidForMutation(currentEpoch, sessionUuid)) {
            feedBackfillHelper.patchEpisodePlaybackState(
                episodeUuid = cleanEp,
                playedUpToMs = playedUpToMs,
                playingStatus = playingStatus,
                durationSec = durationSec,
                expectedSessionEpoch = currentEpoch,
                expectedSessionUuid = sessionUuid,
            )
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
            localStore.updateCatalogEpisodePlaybackState(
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
        pruneOrphanedCaches(outcome.remainingQueue, expectedEpoch, expectedSessionUuid)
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
     * any network I/O. When the session catalog LRU misses (e.g. after [trimMemory] or
     * [clearPodcastDetailCache]), overlays [fallbackDetail] directly if it is a non-empty full
     * catalog for [podcastUuid]. Returns `null` on miss without a usable fallback, or when logged
     * out / session invalidated.
     */
    suspend fun reapplyCachedPodcastDetailOverlays(
        podcastUuid: String,
        fallbackDetail: PodcastDetailData? = null,
    ): PodcastDetailData? {
        val cached = fetchPodcastDetail(podcastUuid = podcastUuid, forceRefresh = false, allowNetwork = false)
        if (cached != null) return cached
        val cleanUuid = podcastUuid.trim()
        if (fallbackDetail == null ||
            cleanUuid.isEmpty() ||
            fallbackDetail.podcastUuid != cleanUuid ||
            fallbackDetail.isFromOfflineFallback ||
            fallbackDetail.episodes.isEmpty()
        ) {
            return null
        }
        return withContext(ioDispatcher) {
            val initialSession = authStore.currentSession
            if (!authStore.isLoggedIn || initialSession == null) {
                return@withContext null
            }
            val expectedEpoch = sessionEpoch.get()
            val expectedSessionUuid = initialSession.uuid
            if (!isSessionValidForMutation(expectedEpoch, expectedSessionUuid)) {
                return@withContext null
            }
            val userState = getCachedUserPodcastState(
                podcastUuid = cleanUuid,
                expectedEpoch = expectedEpoch,
                expectedSessionUuid = expectedSessionUuid,
                nowMs = clockMs(),
                allowStale = true,
            )
            localMutationMutex.withLock {
                if (!isSessionValidForMutation(expectedEpoch, expectedSessionUuid)) {
                    return@withLock null
                }
                val joined = joinCatalogWithUserState(
                    catalogEpisodes = fallbackDetail.episodes,
                    userState = userState,
                )
                val overlaid = applyLiveOverlaysToPodcastDetail(
                    episodes = joined,
                    sortOrder = fallbackDetail.sortOrder,
                )
                fallbackDetail.copy(episodes = overlaid)
            }
        }
    }

    private suspend fun buildDetailDataFromCatalogLocked(
        catalog: CachedPodcastCatalog,
        userState: CachedUserPodcastState?,
    ): PodcastDetailData {
        val cleanUuid = catalog.podcastUuid
        val subscribed = localStore.getSubscribedPodcasts().firstOrNull { it.uuid == cleanUuid }
        val artUrl = catalog.artworkUrl?.takeIf { it.isNotBlank() }
            ?: subscribed?.thumbnailUrl?.takeIf { it.isNotBlank() }
            ?: api.podcastArtworkUrl(cleanUuid)
        val shouldApplyRamUserState = userState != null &&
            (!userState.isFromServer || userState.fetchedAtMs > catalog.userStateFetchedAtMs)
        val joined = if (shouldApplyRamUserState) {
            joinCatalogWithUserState(
                catalogEpisodes = catalog.episodes,
                userState = userState,
            )
        } else {
            catalog.episodes
        }
        val overlaid = applyLiveOverlaysToPodcastDetail(
            episodes = joined,
            sortOrder = PodcastEpisodesSortOrder.DATE_NEWEST,
        )
        val resolvedTitle = catalog.title.ifBlank { subscribed?.title.orEmpty() }
        val resolvedAuthor = catalog.author.ifBlank { subscribed?.author.orEmpty() }
        return PodcastDetailData(
            podcastUuid = cleanUuid,
            title = resolvedTitle,
            author = resolvedAuthor,
            description = catalog.description,
            artworkUrl = artUrl,
            sortOrder = PodcastEpisodesSortOrder.DATE_NEWEST,
            episodes = overlaid,
            isFromOfflineFallback = false,
        )
    }

    private suspend fun loadCatalogFromRamOrSqlite(
        cleanUuid: String,
        expectedEpoch: Long,
        expectedSessionUuid: String,
        preferRam: Boolean = true,
    ): CachedPodcastCatalog? {
        val nowMs = clockMs()
        if (preferRam) {
            getCachedPodcastCatalog(
                podcastUuid = cleanUuid,
                expectedEpoch = expectedEpoch,
                expectedSessionUuid = expectedSessionUuid,
                nowMs = nowMs,
                allowStale = false,
            )?.let { return it }
        }
        val persistedCatalog = localStore.getPodcastCatalog(cleanUuid) ?: return null
        val persistedEpisodes = localStore.getPodcastEpisodes(cleanUuid)
        if (!isSessionValidForMutation(expectedEpoch, expectedSessionUuid)) {
            return null
        }
        val subscribed = localStore.getSubscribedPodcasts().firstOrNull { it.uuid == cleanUuid }
        val loaded = buildCachedPodcastCatalogFromEntities(
            catalog = persistedCatalog,
            episodes = persistedEpisodes,
            fallbackTitle = subscribed?.title.orEmpty(),
            fallbackAuthor = subscribed?.author.orEmpty(),
            fallbackArtUrl = subscribed?.thumbnailUrl,
            ramLoadedAtMs = clockMs(),
            ownerUserUuid = expectedSessionUuid,
            sessionEpoch = expectedEpoch,
        )
        recordPersistedLatestEpisodeEpochIfValid(
            podcastUuid = cleanUuid,
            epochMs = loaded.latestEpisodeEpochMs,
            expectedEpoch = expectedEpoch,
            expectedSessionUuid = expectedSessionUuid,
        )
        putCachedPodcastCatalog(loaded)
        return loaded
    }

    /**
     * Reads show detail immediately from the 8-entry RAM hot cache or persistent Room SQLite
     * (`podcast_catalogs` + `podcast_episodes`) and applies live local overlays with zero network I/O.
     * Returns `null` only if the show has never been persisted or the session is invalid.
     */
    suspend fun getCachedPodcastDetailInstant(podcastUuid: String): PodcastDetailData? =
        withContext(ioDispatcher) {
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
            val catalog = loadCatalogFromRamOrSqlite(
                cleanUuid = cleanUuid,
                expectedEpoch = expectedEpoch,
                expectedSessionUuid = expectedSessionUuid,
                preferRam = true,
            ) ?: return@withContext null
            val userState = getCachedUserPodcastState(
                podcastUuid = cleanUuid,
                expectedEpoch = expectedEpoch,
                expectedSessionUuid = expectedSessionUuid,
                nowMs = clockMs(),
                allowStale = true,
            )
            localMutationMutex.withLock {
                if (!isSessionValidForMutation(expectedEpoch, expectedSessionUuid)) {
                    return@withLock null
                }
                buildDetailDataFromCatalogLocked(catalog = catalog, userState = userState)
            }
        }

    /**
     * Foreground-only Stale-While-Revalidate (SWR) entry point for a single podcast detail screen.
     *
     * Checks persistent `podcast_catalogs` staleness (`isDirty`, 24h catalog SWR window, 20m user
     * play-state SWR window), executes conditional CDN GET (`If-None-Match` / `If-Modified-Since`)
     * and `/user/podcast/episodes` in parallel only for stale components, persists diffs atomically
     * to SQLite, and returns the updated [PodcastDetailData] when changed (or when `forceRefresh` /
     * cold-open). Returns `null` when fresh (zero network) or when `304 Not Modified` + zero
     * user-state diff.
     */
    suspend fun revalidatePodcastDetailIfStale(
        podcastUuid: String,
        forceRefresh: Boolean = false,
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

        val existingCatalog = localStore.getPodcastCatalog(cleanUuid)
        val nowMs = clockMs()
        val needsCatalog = forceRefresh ||
            existingCatalog == null ||
            existingCatalog.isDirty ||
            existingCatalog.catalogFetchedAtMs <= 0L ||
            (nowMs - existingCatalog.catalogFetchedAtMs) >= DISK_PODCAST_CATALOG_SWR_MS
        val needsUserState = forceRefresh ||
            existingCatalog == null ||
            existingCatalog.userStateFetchedAtMs <= 0L ||
            (nowMs - existingCatalog.userStateFetchedAtMs) >= DISK_USER_EPISODE_STATE_SWR_MS

        if (!forceRefresh && !needsCatalog && !needsUserState) {
            return@withContext null
        }

        if (!networkMonitor.isOnline) {
            return@withContext if (existingCatalog == null) {
                fetchPodcastDetail(cleanUuid, forceRefresh = false, allowNetwork = true)
            } else {
                null
            }
        }

        val (fetchedMetaResult, fetchedUserResp) = coroutineScope {
            val metaDeferred = if (needsCatalog) {
                async {
                    val sendEtag = if (!forceRefresh) existingCatalog?.catalogEtag else null
                    val sendLastModified = if (!forceRefresh) existingCatalog?.catalogLastModified else null
                    runCatching {
                        api.fetchPodcastMetadataConditional(
                            podcastUuid = cleanUuid,
                            etag = sendEtag,
                            lastModified = sendLastModified,
                        )
                    }.onFailure { if (it is CancellationException) throw it }.getOrNull()
                }
            } else {
                null
            }
            val userDeferred = if (needsUserState) {
                async {
                    runCatching { api.fetchUserPodcastEpisodesResponse(cleanUuid) }
                        .onFailure { if (it is CancellationException) throw it }
                        .getOrNull()
                }
            } else {
                null
            }
            metaDeferred?.await() to userDeferred?.await()
        }

        if (!isSessionValidForMutation(expectedEpoch, expectedSessionUuid)) {
            return@withContext null
        }

        val fetchedAtMs = clockMs()
        localMutationMutex.withLock {
            if (!isSessionValidForMutation(expectedEpoch, expectedSessionUuid)) {
                return@withLock null
            }

            var catalogChanged = false
            var userStateChanged = false
            val subscribed = localStore.getSubscribedPodcasts().firstOrNull { it.uuid == cleanUuid }

            when (fetchedMetaResult) {
                is ConditionalFetchResult.NotModified -> {
                    if (existingCatalog != null) {
                        localStore.touchPodcastCatalogChecked(
                            podcastUuid = cleanUuid,
                            fetchedAtMs = fetchedAtMs,
                            etag = fetchedMetaResult.etag,
                            lastModified = fetchedMetaResult.lastModified,
                        )
                        synchronized(podcastDetailCacheLock) {
                            val ramEntry = podcastCatalogCache[cleanUuid]
                            if (ramEntry != null &&
                                ramEntry.ownerUserUuid == expectedSessionUuid &&
                                ramEntry.sessionEpoch == expectedEpoch
                            ) {
                                podcastCatalogCache[cleanUuid] = ramEntry.copy(
                                    diskFetchedAtMs = fetchedAtMs,
                                    isDirty = false,
                                    catalogEtag = fetchedMetaResult.etag?.takeIf { it.isNotBlank() }
                                        ?: ramEntry.catalogEtag,
                                    catalogLastModified = fetchedMetaResult.lastModified?.takeIf { it.isNotBlank() }
                                        ?: ramEntry.catalogLastModified,
                                    ramLoadedAtMs = fetchedAtMs,
                                )
                            }
                        }
                    }
                }
                is ConditionalFetchResult.Modified -> {
                    val (catalogEntity, episodeEntities) = FeedBackfillHelper.buildPersistedCatalogEntities(
                        podcastUuid = cleanUuid,
                        meta = fetchedMetaResult.value,
                        fallbackTitle = subscribed?.title.orEmpty(),
                        fallbackAuthor = subscribed?.author.orEmpty(),
                        fallbackArtUrl = subscribed?.thumbnailUrl,
                        artworkUrlProvider = { api.podcastArtworkUrl(it) },
                        etag = fetchedMetaResult.etag,
                        lastModified = fetchedMetaResult.lastModified,
                        fetchedAtMs = fetchedAtMs,
                    )
                    localStore.replacePodcastCatalog(catalogEntity, episodeEntities)
                    recordPersistedLatestEpisodeEpochIfValid(
                        podcastUuid = cleanUuid,
                        epochMs = catalogEntity.latestEpisodeEpochMs,
                        expectedEpoch = expectedEpoch,
                        expectedSessionUuid = expectedSessionUuid,
                    )
                    catalogChanged = true
                }
                null -> Unit
            }

            var cachedUserState: CachedUserPodcastState? = null
            if (fetchedUserResp != null) {
                val statesByUuid = LinkedHashMap<String, UserPodcastEpisodeDto>()
                for (ep in fetchedUserResp.episodes.orEmpty()) {
                    val clean = ep.uuid.trim()
                    if (clean.isNotEmpty()) statesByUuid[clean] = ep
                }
                if (localStore.applyUserPodcastEpisodeStates(cleanUuid, statesByUuid, fetchedAtMs)) {
                    userStateChanged = true
                }
                cachedUserState = putCachedUserPodcastState(
                    podcastUuid = cleanUuid,
                    response = fetchedUserResp,
                    fetchedAtMs = fetchedAtMs,
                    expectedEpoch = expectedEpoch,
                    expectedSessionUuid = expectedSessionUuid,
                )
            }

            if (catalogChanged || userStateChanged) {
                synchronized(podcastDetailCacheLock) {
                    podcastCatalogCache.remove(cleanUuid)
                }
            }

            val refreshAttemptedAndCompletelyFailed = forceRefresh &&
                fetchedMetaResult == null &&
                fetchedUserResp == null

            if (catalogChanged || userStateChanged || (forceRefresh && !refreshAttemptedAndCompletelyFailed) || existingCatalog == null) {
                val persistedCatalog = localStore.getPodcastCatalog(cleanUuid)
                if (persistedCatalog != null) {
                    val persistedEpisodes = localStore.getPodcastEpisodes(cleanUuid)
                    val loaded = buildCachedPodcastCatalogFromEntities(
                        catalog = persistedCatalog,
                        episodes = persistedEpisodes,
                        fallbackTitle = subscribed?.title.orEmpty(),
                        fallbackAuthor = subscribed?.author.orEmpty(),
                        fallbackArtUrl = subscribed?.thumbnailUrl,
                        ramLoadedAtMs = fetchedAtMs,
                        ownerUserUuid = expectedSessionUuid,
                        sessionEpoch = expectedEpoch,
                    )
                    putCachedPodcastCatalog(loaded)
                    if (catalogChanged || userStateChanged) {
                        _detailMutationVersionFlow.update { it + 1L }
                    }
                    return@withLock buildDetailDataFromCatalogLocked(
                        catalog = loaded,
                        userState = cachedUserState ?: getCachedUserPodcastState(
                            podcastUuid = cleanUuid,
                            expectedEpoch = expectedEpoch,
                            expectedSessionUuid = expectedSessionUuid,
                            nowMs = fetchedAtMs,
                            allowStale = true,
                        ),
                    )
                }
                val artUrl = subscribed?.thumbnailUrl?.takeIf { it.isNotBlank() }
                    ?: api.podcastArtworkUrl(cleanUuid)
                return@withLock buildOfflinePodcastDetailFallback(
                    podcastUuid = cleanUuid,
                    subscribed = subscribed,
                    artUrl = artUrl,
                )
            }
            null
        }
    }

    /**
     * Fetches full per-podcast metadata & user episode state backed by persistent SQLite
     * (`podcast_catalogs` + `podcast_episodes`) and a small 8-entry RAM hot cache.
     *
     * - Serves fresh persisted SQLite catalogs with zero network calls (including offline or after
     *   [trimMemory]).
     * - Revalidates stale catalogs/user-state conditionally when `allowNetwork && online`, never
     *   downgrading an existing persisted full catalog to [buildOfflinePodcastDetailFallback] on
     *   transient network errors.
     * - Falls back cleanly to local `queue` + `feed` + `subscribed_podcasts` only when uncached
     *   and offline / unreachable.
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

        if (!allowNetwork) {
            return@withContext getCachedPodcastDetailInstant(cleanUuid)
        }

        if (forceRefresh) {
            val hasPersistedCatalog = localStore.getPodcastCatalog(cleanUuid) != null
            if (networkMonitor.isOnline) {
                return@withContext revalidatePodcastDetailIfStale(cleanUuid, forceRefresh = true)
            }
            if (hasPersistedCatalog) {
                // Offline forced refresh: report refresh failure (null) so UI keeps its persisted catalog and can toast.
                return@withContext null
            }
            return@withContext localMutationMutex.withLock {
                if (!isSessionValidForMutation(expectedEpoch, expectedSessionUuid)) {
                    return@withLock null
                }
                val subscribed = localStore.getSubscribedPodcasts().firstOrNull { it.uuid == cleanUuid }
                val artUrl = subscribed?.thumbnailUrl?.takeIf { it.isNotBlank() }
                    ?: api.podcastArtworkUrl(cleanUuid)
                buildOfflinePodcastDetailFallback(
                    podcastUuid = cleanUuid,
                    subscribed = subscribed,
                    artUrl = artUrl,
                )
            }
        }

        val existingCatalog = localStore.getPodcastCatalog(cleanUuid)
        if (existingCatalog != null) {
            val nowMs = clockMs()
            val needsCatalog = existingCatalog.isDirty ||
                existingCatalog.catalogFetchedAtMs <= 0L ||
                (nowMs - existingCatalog.catalogFetchedAtMs) >= DISK_PODCAST_CATALOG_SWR_MS
            val needsUserState = existingCatalog.userStateFetchedAtMs <= 0L ||
                (nowMs - existingCatalog.userStateFetchedAtMs) >= DISK_USER_EPISODE_STATE_SWR_MS
            if ((!needsCatalog && !needsUserState) || !networkMonitor.isOnline) {
                return@withContext getCachedPodcastDetailInstant(cleanUuid)
            }
            val refreshed = revalidatePodcastDetailIfStale(cleanUuid, forceRefresh = false)
            return@withContext refreshed ?: getCachedPodcastDetailInstant(cleanUuid)
        }

        if (networkMonitor.isOnline) {
            return@withContext revalidatePodcastDetailIfStale(cleanUuid, forceRefresh = false)
        }

        localMutationMutex.withLock {
            if (!isSessionValidForMutation(expectedEpoch, expectedSessionUuid)) {
                return@withLock null
            }
            val subscribed = localStore.getSubscribedPodcasts().firstOrNull { it.uuid == cleanUuid }
            val artUrl = subscribed?.thumbnailUrl?.takeIf { it.isNotBlank() }
                ?: api.podcastArtworkUrl(cleanUuid)
            buildOfflinePodcastDetailFallback(
                podcastUuid = cleanUuid,
                subscribed = subscribed,
                artUrl = artUrl,
            )
        }
    }

    private fun joinCatalogWithUserState(
        catalogEpisodes: List<PodcastDetailEpisode>,
        userState: CachedUserPodcastState?,
    ): List<PodcastDetailEpisode> {
        val byUuid = userState?.episodesByUuid
        if (byUuid.isNullOrEmpty()) return catalogEpisodes
        return catalogEpisodes.map { ep ->
            val state = byUuid[ep.uuid] ?: return@map ep
            val durationSec = state.durationSecOrNull?.takeIf { it > 0L } ?: ep.durationSec
            val playedUpToMs = state.playedUpToMsOrNull ?: ep.playedUpToMs
            val playingStatus = EpisodePlayingStatus.fromCode(state.playingStatus).code
            ep.copy(
                durationSec = durationSec,
                playedUpToMs = playedUpToMs,
                playingStatus = playingStatus,
                isArchived = state.isDeleted ?: ep.isArchived,
                isStarred = state.starred ?: ep.isStarred,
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
        pruneOrphanedCaches(outcome.indexedQueue, expectedEpoch, expectedSessionUuid)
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
        expectedSessionEpoch: Long? = null,
    ) = withContext(ioDispatcher) {
        val clampedPosMs = positionMs.coerceAtLeast(0L)
        val initialSession = authStore.currentSession
        if (!authStore.isLoggedIn || initialSession == null) return@withContext
        val expectedEpoch = expectedSessionEpoch ?: sessionEpoch.get()
        val expectedSessionUuid = initialSession.uuid
        val committed = localMutationMutex.withLock {
            if (!isSessionValidForMutation(expectedEpoch, expectedSessionUuid)) {
                return@withLock false
            }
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
            if (clampedPosMs > 0L && expectedSessionUuid.isNotBlank()) {
                val durSec = if (durationMs > 0L) durationMs / 1000L else 0L
                val podUuid = localStore.getEpisode(uuid)?.podcastUuid
                    ?: localStore.getFeedEpisode(uuid)?.podcastUuid
                if (!podUuid.isNullOrBlank()) {
                    patchCachedPodcastDetailEpisode(
                        podcastUuid = podUuid,
                        episodeUuid = uuid,
                        playedUpToMs = clampedPosMs,
                        playingStatus = EpisodePlayingStatus.IN_PROGRESS.code,
                        durationSec = durSec,
                    )
                } else {
                    feedBackfillHelper.patchEpisodePlaybackState(
                        episodeUuid = uuid,
                        playedUpToMs = clampedPosMs,
                        playingStatus = EpisodePlayingStatus.IN_PROGRESS.code,
                        durationSec = durSec,
                        expectedSessionEpoch = expectedEpoch,
                        expectedSessionUuid = expectedSessionUuid,
                    )
                }
            }
            true
        }

        if (committed && flushRemote && isSessionValidForMutation(expectedEpoch, expectedSessionUuid)) {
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
            val hasPersistedCatalogs = synchronized(podcastDetailCacheLock) {
                persistedLatestEpisodeEpochByPodcast.isNotEmpty() ||
                    podcastCatalogCache.isNotEmpty() ||
                    userEpisodeStateCache.isNotEmpty()
            } || localStore.getAllPodcastCatalogs().isNotEmpty()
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
                synchronized(podcastDetailCacheLock) {
                    persistedLatestEpisodeEpochByPodcast.keys.retainAll(activePodcastUuids)
                    podcastCatalogCache.keys.retainAll(activePodcastUuids)
                    userEpisodeStateCache.keys.retainAll(activePodcastUuids)
                }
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
            com.epod.podcasts.data.mergeFeedWithBackfill(roomFeed, backfillEpisodes)
    }
}
