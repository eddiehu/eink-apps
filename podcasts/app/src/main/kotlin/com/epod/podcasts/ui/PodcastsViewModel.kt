package com.epod.podcasts.ui

import android.graphics.Bitmap
import android.net.Uri
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import com.epod.eink.preview.KompaktPreviewMode
import com.epod.eink.storage.EInkAppearanceState
import com.epod.eink.system.LauncherIconStyle
import com.epod.eink.system.MuditaDisplayMode
import com.epod.eink.system.NetworkMonitor
import com.epod.eink.ui.font.CustomFontState
import com.epod.eink.ui.font.CustomFontStore
import com.epod.eink.ui.font.EInkFontSelection
import com.epod.eink.ui.theme.DarkColorTheme
import com.epod.eink.ui.theme.LightColorTheme
import com.epod.eink.ui.theme.NightModeSetting
import com.epod.podcasts.AppContainer
import com.epod.podcasts.api.AuthSession
import com.epod.podcasts.api.AuthStore
import com.epod.podcasts.data.db.AppPreferences
import com.epod.podcasts.data.db.FeedEpisodeEntity
import com.epod.podcasts.data.db.PodcastDetailEpisode
import com.epod.podcasts.data.db.PodcastsLayoutMode
import com.epod.podcasts.data.db.PodcastsSortOrder
import com.epod.podcasts.data.db.QueueCandidate
import com.epod.podcasts.data.db.QueuedEpisodeEntity
import com.epod.podcasts.data.db.SubscribedPodcastEntity
import com.epod.podcasts.data.db.parsePublishedEpochMs
import com.epod.podcasts.data.db.toQueueCandidate
import com.epod.podcasts.data.media.ChapterExtractor
import com.epod.podcasts.data.media.EpisodeDownloadController
import com.epod.podcasts.data.media.ParsedShowNotes
import com.epod.podcasts.data.sync.SyncCoordinator
import com.epod.podcasts.data.sync.SyncStatus
import com.epod.podcasts.playback.PlayerController
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

class PodcastsViewModel(
    private val authStore: AuthStore,
    private val appPreferences: AppPreferences,
    private val syncCoordinator: SyncCoordinator,
    private val downloadController: EpisodeDownloadController,
    private val chapterExtractor: ChapterExtractor,
    private val playerController: PlayerController,
    private val cachedArtworkLookup: (podcastUuid: String) -> Bitmap? = { null },
    private val artworkLoader: suspend (podcastUuid: String, fallbackUrl: String?) -> Bitmap? = { _, _ -> null },
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val defaultDispatcher: CoroutineDispatcher = Dispatchers.Default,
    private val customFontStore: CustomFontStore? = null,
    private val networkMonitor: NetworkMonitor? = null,
    private val cachedThumbnailLookup: (podcastUuid: String) -> Bitmap? = { null },
    private val thumbnailLoader: suspend (podcastUuid: String, fallbackUrl: String?) -> Bitmap? = { _, _ -> null },
    private val artworkVersionFlow: StateFlow<Long> = MutableStateFlow(0L),
    private val artworkRevalidator: suspend (podcastUuid: String, fallbackUrl: String?, force: Boolean) -> Boolean = { _, _, _ -> false },
) : ViewModel() {

    private val _actionToastEvents = MutableSharedFlow<String>(extraBufferCapacity = 8)
    val actionToastEvents: SharedFlow<String> = _actionToastEvents.asSharedFlow()

    private var lastObservedEpisodeUuid: String? =
        playerController.playbackStateFlow.value.episodeUuid ?: syncCoordinator.nowPlayingFlow.value?.uuid
    private var lastObservedSessionUuid: String? =
        authStore.currentSession?.uuid?.takeIf { it.isNotBlank() }

    private val _loginState = MutableStateFlow(LoginUiState())
    private val _notesState = MutableStateFlow(NotesChaptersUiState())

    private var chaptersObserverJob: Job? = null
    private var notesLoadJob: Job? = null

    private val detailController = PodcastDetailController(
        authStore = authStore,
        syncCoordinator = syncCoordinator,
        chapterExtractor = chapterExtractor,
        scope = viewModelScope,
        defaultDispatcher = defaultDispatcher,
        artworkRevalidator = artworkRevalidator,
        onShowToast = { msg -> _actionToastEvents.tryEmit(msg) },
    )

    private val artworkCoordinator = NowPlayingArtworkCoordinator(
        authStore = authStore,
        appPreferences = appPreferences,
        syncCoordinator = syncCoordinator,
        playerController = playerController,
        cachedArtworkLookup = cachedArtworkLookup,
        artworkLoader = artworkLoader,
        cachedThumbnailLookup = cachedThumbnailLookup,
        thumbnailLoader = thumbnailLoader,
        artworkVersionFlow = artworkVersionFlow,
        artworkRevalidator = artworkRevalidator,
        networkMonitor = networkMonitor,
        scope = viewModelScope,
    )

    private val navigation = PodcastsNavigationCoordinator(
        authStore = authStore,
        syncCoordinator = syncCoordinator,
        detailController = detailController,
        artworkCoordinator = artworkCoordinator,
        currentActiveEpisode = ::currentActiveEpisode,
        onEnsureNotesAndChaptersLoaded = ::ensureNotesAndChaptersLoaded,
        onRefreshStorageStats = ::refreshStorageStats,
    )

    private val queueMutations = PodcastsQueueMutationHelper(
        syncCoordinator = syncCoordinator,
        playerController = playerController,
        detailController = detailController,
        navigation = navigation,
        notesStateFlow = _notesState,
        scope = viewModelScope,
        onShowToast = { msg -> _actionToastEvents.tryEmit(msg) },
    )

    val artworkBitmapFlow: StateFlow<Bitmap?> = artworkCoordinator.artworkBitmapFlow

    private data class CoreSnapshot(
        val session: AuthSession?,
        val appearance: EInkAppearanceState,
        val playbackSpeed: Float,
    )

    private data class PodcastsLibrarySnapshot(
        val subscribedPodcasts: List<SubscribedPodcastEntity>,
        val isSubscribedPodcastsSyncing: Boolean,
        val layoutMode: PodcastsLayoutMode,
        val sortOrder: PodcastsSortOrder,
        val showTitles: Boolean,
    )

    private data class LocalUiSnapshot(
        val browseStack: List<BrowseRoute>,
        val overlayRoute: AppRoute?,
        val selectedHomeTab: PodcastsHomeTab,
        val topBarMode: NowPlayingTopBarMode,
        val loginState: LoginUiState,
        val notesState: NotesChaptersUiState,
    )

    private data class ActiveEpisodeKey(
        val activeUuid: String?,
        val isLoggedIn: Boolean,
        val sessionUuid: String?,
    )

    private data class SyncingFlags(
        val isSyncing: Boolean,
        val isFeedSyncing: Boolean,
        val isFeedLoadingMore: Boolean,
        val hasMoreFeedBackfill: Boolean,
        val feedBackfillError: String?,
    )

    private val coreFlow = combine(
        authStore.sessionFlow,
        appPreferences.appearanceStateFlow,
        appPreferences.playbackSpeedFlow,
    ) { session, appearance, speed ->
        CoreSnapshot(session, appearance, speed)
    }.distinctUntilChanged()

    private val mergedFeedFlow = combine(
        syncCoordinator.feedFlow,
        syncCoordinator.feedBackfillStateFlow,
    ) { roomFeed, backfill ->
        SyncCoordinator.mergeFeedWithBackfill(roomFeed, backfill.revealedEpisodes)
    }.distinctUntilChanged().flowOn(defaultDispatcher)

    private val mediaFlow = combine(
        syncCoordinator.queueFlow,
        syncCoordinator.nowPlayingFlow,
        mergedFeedFlow,
        playerController.playbackStateFlow,
        downloadController.storageStatsFlow,
    ) { queue, nowPlaying, feedEpisodes, playbackState, storageStats ->
        // Strip transient download/checkpoint fields from nowPlayingEpisode and index-0 checkpoint
        // timestamps from queue/feedEpisodes so 15s SQLite progress ticks and index-0 downloads never cause spurious recompositions.
        MediaSnapshot(
            queue = normalizeQueueForUi(queue),
            feedEpisodes = normalizeFeedForUi(feedEpisodes, nowPlaying?.uuid),
            nowPlaying = normalizeNowPlayingForUi(nowPlaying),
            playbackState = playbackState,
            storageStats = storageStats,
        )
    }.distinctUntilChanged().flowOn(defaultDispatcher)

    private val feedLatestEpochByPodcastFlow = mergedFeedFlow
        .map { feed ->
            val map = HashMap<String, Long>(feed.size.coerceAtLeast(8))
            for (ep in feed) {
                if (ep.podcastUuid.isNotBlank() && ep.publishedEpochMs > 0L) {
                    val prev = map[ep.podcastUuid] ?: 0L
                    if (ep.publishedEpochMs > prev) map[ep.podcastUuid] = ep.publishedEpochMs
                }
            }
            map as Map<String, Long>
        }
        .distinctUntilChanged()

    private val queueLatestEpochByPodcastFlow = syncCoordinator.queueFlow
        .map { queue ->
            queue.mapNotNull { ep ->
                if (ep.podcastUuid.isNotBlank() && ep.publishedIso.isNotBlank()) {
                    ep.podcastUuid to ep.publishedIso
                } else {
                    null
                }
            }
        }
        .distinctUntilChanged()
        .map { pairs ->
            val map = HashMap<String, Long>(pairs.size.coerceAtLeast(8))
            for ((podUuid, publishedIso) in pairs) {
                val epochMs = parsePublishedEpochMs(publishedIso)
                if (epochMs > 0L) {
                    val prev = map[podUuid] ?: 0L
                    if (epochMs > prev) map[podUuid] = epochMs
                }
            }
            map as Map<String, Long>
        }
        .distinctUntilChanged()

    @OptIn(ExperimentalCoroutinesApi::class)
    private val sortedSubscribedPodcastsFlow = appPreferences.podcastsSortOrderFlow
        .flatMapLatest { sortOrder ->
            when (sortOrder) {
                PodcastsSortOrder.ALPHABETICAL -> syncCoordinator.subscribedPodcastsFlow.map { podcasts ->
                    sortSubscribedPodcasts(
                        podcasts = podcasts,
                        sortOrder = PodcastsSortOrder.ALPHABETICAL,
                        latestEpisodeEpochByPodcast = emptyMap(),
                    )
                }
                PodcastsSortOrder.RECENTLY_UPDATED -> combine(
                    syncCoordinator.subscribedPodcastsFlow,
                    feedLatestEpochByPodcastFlow,
                    queueLatestEpochByPodcastFlow,
                    detailController.detailCacheNonceFlow
                        .map { syncCoordinator.latestCachedEpisodeEpochMsByPodcast() }
                        .distinctUntilChanged(),
                ) { podcasts, feedLatest, queueLatest, detailLatest ->
                    val merged = HashMap<String, Long>((podcasts.size * 2).coerceAtLeast(16))
                    for ((k, v) in feedLatest) merged[k] = v
                    for ((k, v) in queueLatest) {
                        val prev = merged[k] ?: 0L
                        if (v > prev) merged[k] = v
                    }
                    for ((k, v) in detailLatest) {
                        val prev = merged[k] ?: 0L
                        if (v > prev) merged[k] = v
                    }
                    sortSubscribedPodcasts(
                        podcasts = podcasts,
                        sortOrder = PodcastsSortOrder.RECENTLY_UPDATED,
                        latestEpisodeEpochByPodcast = merged,
                    )
                }
            }
        }
        .distinctUntilChanged()
        .flowOn(defaultDispatcher)

    private val podcastsLibraryFlow = combine(
        sortedSubscribedPodcastsFlow,
        syncCoordinator.isSubscribedPodcastsSyncingFlow,
        appPreferences.podcastsLayoutModeFlow,
        appPreferences.podcastsSortOrderFlow,
        appPreferences.podcastsShowTitlesFlow,
    ) { sorted, isSyncing, layoutMode, sortOrder, showTitles ->
        PodcastsLibrarySnapshot(sorted, isSyncing, layoutMode, sortOrder, showTitles)
    }.distinctUntilChanged()

    private val detailFlow = detailController.detailFlow(
        mergedFeedFlow = mergedFeedFlow,
        playbackStateFlow = playerController.playbackStateFlow,
    )

    private val localUiFlow = combine(
        combine(navigation.browseStackFlow, navigation.overlayRouteFlow) { stack, overlay -> stack to overlay },
        navigation.selectedHomeTabFlow,
        navigation.topBarModeFlow,
        _loginState,
        _notesState,
    ) { (stack, overlay), selectedHomeTab, topBarMode, loginState, notesState ->
        LocalUiSnapshot(stack, overlay, selectedHomeTab, topBarMode, loginState, notesState)
    }.distinctUntilChanged()

    private val customFontStateFlow: StateFlow<CustomFontState> =
        customFontStore?.state ?: MutableStateFlow(CustomFontState())

    private val syncingFlagsFlow = combine(
        syncCoordinator.syncStatusFlow.map { it is SyncStatus.Syncing }.distinctUntilChanged(),
        syncCoordinator.isFeedSyncingFlow,
        syncCoordinator.feedBackfillStateFlow.map {
            Triple(it.isLoading, it.hasMore, it.errorMessage)
        }.distinctUntilChanged(),
    ) { isSyncing, isFeedSyncing, (isLoadingMore, hasMore, errorMessage) ->
        SyncingFlags(
            isSyncing = isSyncing,
            isFeedSyncing = isFeedSyncing,
            isFeedLoadingMore = isLoadingMore,
            hasMoreFeedBackfill = hasMore,
            feedBackfillError = errorMessage,
        )
    }.distinctUntilChanged()

    private val initialBackfillState = syncCoordinator.feedBackfillStateFlow.value
    private val initialAppearance = appPreferences.appearanceStateFlow.value
    private val initialMergedFeed = SyncCoordinator.mergeFeedWithBackfill(
        syncCoordinator.feedFlow.value,
        initialBackfillState.revealedEpisodes,
    )
    private val initialNowPlaying = normalizeNowPlayingForUi(syncCoordinator.nowPlayingFlow.value)
    private val initialSubscribedPodcasts = sortSubscribedPodcasts(
        podcasts = syncCoordinator.subscribedPodcastsFlow.value,
        sortOrder = appPreferences.podcastsSortOrderFlow.value,
        feedEpisodes = initialMergedFeed,
        queue = syncCoordinator.queueFlow.value,
        cachedDetailLatestEpochByPodcast = syncCoordinator.latestCachedEpisodeEpochMsByPodcast(),
    )

    val uiState: StateFlow<PodcastsUiState> = combine(
        combine(
            coreFlow,
            mediaFlow,
            localUiFlow,
            artworkVersionFlow,
            podcastsLibraryFlow,
        ) { core, media, local, artworkVersion, library ->
            val isLoggedIn = core.session != null
            val effectiveRoute = navigation.computeEffectiveRoute(isLoggedIn, local.browseStack, local.overlayRoute)
            val app = core.appearance
            PodcastsUiState(
                isLoggedIn = isLoggedIn,
                session = core.session,
                route = effectiveRoute,
                browseStack = if (isLoggedIn) local.browseStack else listOf(AppRoute.Queue),
                nightModeSetting = app.nightModeSetting,
                darkAppIcon = app.darkAppIcon,
                launcherIconStyle = app.launcherIconStyle,
                nonEInkMode = app.nonEInkMode,
                lightColorTheme = app.lightColorTheme,
                darkColorTheme = app.darkColorTheme,
                uiFontSelection = app.uiFontSelection,
                uiFontScalePercent = app.uiFontScalePercent,
                wifiOnlyDownloads = app.wifiOnlyDownloads,
                playbackSpeed = core.playbackSpeed,
                kompaktPreviewMode = app.kompaktPreviewMode,
                muditaKompaktMode = app.muditaKompaktMode,
                muditaDisplayMode = app.muditaDisplayMode,
                artworkVersion = artworkVersion,
                queue = media.queue,
                feedEpisodes = media.feedEpisodes,
                subscribedPodcasts = library.subscribedPodcasts,
                isSubscribedPodcastsSyncing = library.isSubscribedPodcastsSyncing,
                podcastsLayoutMode = library.layoutMode,
                podcastsSortOrder = library.sortOrder,
                podcastsShowTitles = library.showTitles,
                selectedHomeTab = local.selectedHomeTab,
                nowPlayingEpisode = media.nowPlaying,
                playbackState = media.playbackState,
                topBarMode = local.topBarMode,
                storageStats = media.storageStats,
                loginState = local.loginState,
                notesState = local.notesState,
            )
        },
        customFontStateFlow,
        syncingFlagsFlow,
        detailFlow,
    ) { base, customFontState, syncingFlags, detail ->
        base.copy(
            userFonts = customFontState.userFonts,
            customFontGeneration = customFontState.generation,
            customFontFolderName = customFontState.folderName,
            isScanningCustomFonts = customFontState.isScanning,
            isSyncing = syncingFlags.isSyncing,
            isFeedLoading = syncingFlags.isFeedSyncing,
            isFeedLoadingMore = syncingFlags.isFeedLoadingMore,
            canLoadMoreFeed = syncingFlags.hasMoreFeedBackfill && base.feedEpisodes.isNotEmpty(),
            feedBackfillError = syncingFlags.feedBackfillError,
            podcastDetailState = detail.podcastDetail,
            episodeDetailState = detail.episodeDetail,
        )
    }.stateIn(
        scope = viewModelScope,
        started = SharingStarted.Eagerly,
        initialValue = PodcastsUiState(
            isLoggedIn = authStore.isLoggedIn,
            session = authStore.currentSession,
            route = navigation.computeEffectiveRoute(
                authStore.isLoggedIn,
                navigation.browseStackFlow.value,
                navigation.overlayRouteFlow.value,
            ),
            browseStack = navigation.browseStackFlow.value,
            nightModeSetting = initialAppearance.nightModeSetting,
            darkAppIcon = initialAppearance.darkAppIcon,
            launcherIconStyle = initialAppearance.launcherIconStyle,
            nonEInkMode = initialAppearance.nonEInkMode,
            lightColorTheme = initialAppearance.lightColorTheme,
            darkColorTheme = initialAppearance.darkColorTheme,
            uiFontSelection = initialAppearance.uiFontSelection,
            uiFontScalePercent = initialAppearance.uiFontScalePercent,
            userFonts = customFontStateFlow.value.userFonts,
            customFontGeneration = customFontStateFlow.value.generation,
            customFontFolderName = customFontStateFlow.value.folderName,
            isScanningCustomFonts = customFontStateFlow.value.isScanning,
            wifiOnlyDownloads = initialAppearance.wifiOnlyDownloads,
            playbackSpeed = appPreferences.playbackSpeedFlow.value,
            kompaktPreviewMode = initialAppearance.kompaktPreviewMode,
            muditaKompaktMode = initialAppearance.muditaKompaktMode,
            muditaDisplayMode = initialAppearance.muditaDisplayMode,
            artworkVersion = artworkVersionFlow.value,
            queue = normalizeQueueForUi(syncCoordinator.queueFlow.value),
            feedEpisodes = normalizeFeedForUi(initialMergedFeed, initialNowPlaying?.uuid),
            subscribedPodcasts = initialSubscribedPodcasts,
            isSubscribedPodcastsSyncing = syncCoordinator.isSubscribedPodcastsSyncingFlow.value,
            podcastsLayoutMode = appPreferences.podcastsLayoutModeFlow.value,
            podcastsSortOrder = appPreferences.podcastsSortOrderFlow.value,
            podcastsShowTitles = appPreferences.podcastsShowTitlesFlow.value,
            selectedHomeTab = navigation.selectedHomeTabFlow.value,
            isFeedLoading = syncCoordinator.isFeedSyncingFlow.value,
            isFeedLoadingMore = initialBackfillState.isLoading,
            canLoadMoreFeed = initialBackfillState.hasMore && initialMergedFeed.isNotEmpty(),
            feedBackfillError = initialBackfillState.errorMessage,
            nowPlayingEpisode = initialNowPlaying,
            playbackState = playerController.playbackStateFlow.value,
            isSyncing = syncCoordinator.syncStatusFlow.value is SyncStatus.Syncing,
            storageStats = downloadController.storageStatsFlow.value,
        ),
    )

    init {
        // Resolve initial route once DB emits queue if logged in on cold launch
        viewModelScope.launch {
            syncCoordinator.queueFlow.collect { queue ->
                navigation.maybeOpenNowPlayingOnColdQueueLoad(queue)
            }
        }

        // Refresh active PodcastDetail overlays from normalized media + detail mutations without ever hitting network.
        detailController.startOverlaySync(
            mediaFlow = mediaFlow,
            browseStackFlow = navigation.browseStackFlow,
            overlayRouteFlow = navigation.overlayRouteFlow,
        )

        // Reset Now Playing top bar mode whenever active episode changes; auto-load chapters/notes.
        viewModelScope.launch {
            combine(
                playerController.playbackStateFlow,
                syncCoordinator.nowPlayingFlow,
                authStore.sessionFlow,
            ) { playback, queueHead, session ->
                ActiveEpisodeKey(
                    activeUuid = playback.episodeUuid ?: queueHead?.uuid,
                    isLoggedIn = session != null,
                    sessionUuid = session?.uuid?.takeIf { it.isNotBlank() },
                )
            }.distinctUntilChanged().collect { (activeUuid, isLoggedIn, sessionUuid) ->
                if (!isLoggedIn) {
                    lastObservedSessionUuid = null
                    resetUiStateForAuthOrAccountChange()
                    return@collect
                }
                val previousSessionUuid = lastObservedSessionUuid
                if (previousSessionUuid != null && sessionUuid != null && previousSessionUuid != sessionUuid) {
                    lastObservedSessionUuid = sessionUuid
                    resetUiStateForAuthOrAccountChange()
                } else if (sessionUuid != null) {
                    lastObservedSessionUuid = sessionUuid
                }
                if (activeUuid != lastObservedEpisodeUuid) {
                    lastObservedEpisodeUuid = activeUuid
                    val nextEpisode = activeUuid?.let(::resolveEpisodeForUuid)
                    navigation.onActiveEpisodeChanged(nextEpisode?.uuid)
                    if (nextEpisode != null) {
                        loadNotesAndChapters(nextEpisode)
                    } else {
                        clearNotesAndChapters()
                    }
                } else if (activeUuid != null && _notesState.value.episodeUuid != activeUuid) {
                    resolveEpisodeForUuid(activeUuid)?.let(::loadNotesAndChapters)
                }
            }
        }

        artworkCoordinator.start()
    }

    // =========================================================================
    // Artwork, Lifecycle & Navigation
    // =========================================================================

    fun peekCachedThumbnailOrNull(podcastUuid: String): Bitmap? =
        artworkCoordinator.peekCachedThumbnailOrNull(podcastUuid)

    fun peekCachedArtwork(podcastUuid: String): Bitmap? =
        artworkCoordinator.peekCachedArtwork(podcastUuid)

    suspend fun loadThumbnailBitmap(podcastUuid: String, fallbackUrl: String?): Bitmap? =
        artworkCoordinator.loadThumbnailBitmap(podcastUuid, fallbackUrl)

    suspend fun loadArtworkBitmap(podcastUuid: String, fallbackUrl: String?): Bitmap? =
        artworkCoordinator.loadArtworkBitmap(podcastUuid, fallbackUrl)

    private fun clearNotesAndChapters() {
        notesLoadJob?.cancel()
        notesLoadJob = null
        chaptersObserverJob?.cancel()
        chaptersObserverJob = null
        _notesState.value = NotesChaptersUiState()
    }

    private fun resetUiStateForAuthOrAccountChange() {
        lastObservedEpisodeUuid = null
        navigation.resetForAuthOrAccountChange()
        clearNotesAndChapters()
        detailController.resetDetailStateOnAuthLoss()
        artworkCoordinator.reset()
    }

    fun onForegroundStart() {
        if (authStore.isLoggedIn) {
            syncCoordinator.triggerSyncAsync(silent = true, forceEpisodeReconcile = true)
            if (navigation.selectedHomeTabFlow.value == PodcastsHomeTab.PODCASTS) {
                syncCoordinator.refreshSubscribedPodcastsAsync(force = false)
            }
            artworkCoordinator.retryMissingArtworkIfNeeded()
        }
    }

    fun onBackgroundPollSync() {
        if (authStore.isLoggedIn) {
            syncCoordinator.triggerSyncAsync(silent = true)
        }
    }

    fun syncNow() {
        if (authStore.isLoggedIn) {
            if (navigation.selectedHomeTabFlow.value == PodcastsHomeTab.PODCASTS) {
                syncCoordinator.refreshSubscribedPodcastsAsync(force = true)
            } else {
                syncCoordinator.triggerSyncAsync(silent = false, forceFeed = true)
            }
            artworkCoordinator.retryMissingArtworkIfNeeded()
        }
    }

    fun collapsePlayerSheet() = navigation.collapsePlayerSheet()
    fun openNowPlaying() = navigation.openNowPlaying()
    fun openPodcastDetail(podcastUuid: String, fallbackTitle: String = "", fallbackAuthor: String = "") =
        navigation.openPodcastDetail(podcastUuid, fallbackTitle, fallbackAuthor)

    fun refreshPodcastDetail(podcastUuid: String) = detailController.refreshPodcastDetail(podcastUuid)
    fun togglePodcastDetailSortOrder() = detailController.togglePodcastDetailSortOrder()

    fun openEpisodeDetail(episode: QueuedEpisodeEntity) =
        navigation.openEpisodeDetail(episode.toQueueCandidate(), parsePublishedEpochMs(episode.publishedIso))

    fun openEpisodeDetail(episode: FeedEpisodeEntity) =
        navigation.openEpisodeDetail(episode.toQueueCandidate(), episode.publishedEpochMs)

    fun openEpisodeDetail(episode: PodcastDetailEpisode) =
        navigation.openEpisodeDetail(episode.toQueueCandidate(), episode.publishedEpochMs)

    fun openEpisodeDetail(candidate: QueueCandidate, publishedEpochMs: Long = 0L) =
        navigation.openEpisodeDetail(candidate, publishedEpochMs)

    fun openSettings() = navigation.openSettings()
    fun openAppearanceSettings() = navigation.openAppearanceSettings()
    fun openUiFontPicker() = navigation.openUiFontPicker()
    fun openDevSettings() = navigation.openDevSettings()
    fun openChapters() = navigation.openChapters()
    fun openDescription() = navigation.openDescription()
    fun resetTopBarMode() = navigation.resetTopBarMode()
    fun selectHomeTab(tab: PodcastsHomeTab) = navigation.selectHomeTab(tab)
    fun navigateBack(): Boolean = navigation.navigateBack()

    fun preloadNotesAndChaptersForActiveEpisode() {
        val targetEpisode = currentActiveEpisode() ?: return
        ensureNotesAndChaptersLoaded(targetEpisode)
    }

    private fun ensureNotesAndChaptersLoaded(episode: QueuedEpisodeEntity) {
        val current = _notesState.value
        if (current.episodeUuid != episode.uuid || (!current.isLoading && current.hasTransientFailure)) {
            loadNotesAndChapters(episode)
        }
    }

    // =========================================================================
    // Auth
    // =========================================================================

    fun signIn(email: String, password: String) {
        val trimmedEmail = email.trim()
        if (trimmedEmail.isBlank() || password.isEmpty()) {
            _loginState.value = LoginUiState(
                isSubmitting = false,
                errorMessage = "Enter both email and password.",
            )
            return
        }
        if (_loginState.value.isSubmitting) return

        viewModelScope.launch {
            _loginState.value = LoginUiState(isSubmitting = true, errorMessage = null)
            val result = syncCoordinator.signIn(trimmedEmail, password)
            result.fold(
                onSuccess = {
                    _loginState.value = LoginUiState(isSubmitting = false, errorMessage = null)
                    detailController.resetDetailStateOnAuthLoss()
                    val hasQueue = syncCoordinator.queueFlow.value.isNotEmpty() ||
                        withTimeoutOrNull(400L) {
                            syncCoordinator.queueFlow.first { it.isNotEmpty() }
                        } != null
                    navigation.onSignInSucceeded(hasQueue = hasQueue)
                },
                onFailure = { error ->
                    _loginState.value = LoginUiState(
                        isSubmitting = false,
                        errorMessage = error.message?.takeIf { it.isNotBlank() } ?: "Sign in failed. Check your credentials.",
                    )
                },
            )
        }
    }

    fun clearLoginError() {
        if (_loginState.value.errorMessage != null) {
            _loginState.update { it.copy(errorMessage = null) }
        }
    }

    fun signOut() {
        viewModelScope.launch {
            navigation.onSignOutStarted()
            clearNotesAndChapters()
            detailController.resetDetailStateOnAuthLoss()
            syncCoordinator.signOut()
            navigation.onSignOutCompleted()
        }
    }

    // =========================================================================
    // Playback & Queue Actions
    // =========================================================================

    fun togglePlayPause() = playerController.togglePlayPause()
    fun pauseActivePlayback() = playerController.pause()
    fun skipBack15s() = playerController.skipBack15s()
    fun skipForward30s() = playerController.skipForward30s()
    fun skipToNextChapter() = queueMutations.skipToNextChapter()
    fun skipToPreviousChapter() = queueMutations.skipToPreviousChapter()
    fun seekTo(positionMs: Long) = playerController.seekTo(positionMs)

    fun refreshPlaybackPosition() {
        viewModelScope.launch { playerController.readCurrentPositionMs() }
    }

    fun loadMoreFeedEpisodes(retry: Boolean = false) {
        if (!authStore.isLoggedIn) return
        syncCoordinator.loadMoreFeedEpisodes(retry = retry)
    }

    fun setPodcastsLayoutMode(mode: PodcastsLayoutMode) = appPreferences.setPodcastsLayoutMode(mode)
    fun setPodcastsSortOrder(order: PodcastsSortOrder) = appPreferences.setPodcastsSortOrder(order)
    fun setPodcastsShowTitles(show: Boolean) = appPreferences.setPodcastsShowTitles(show)

    fun onQueueEpisodeClicked(episode: QueuedEpisodeEntity) = openEpisodeDetail(episode)
    fun onFeedEpisodeClicked(episode: FeedEpisodeEntity) = openEpisodeDetail(episode)
    fun onPlayQueueEpisodeNow(episode: QueuedEpisodeEntity) = onPlayCandidateNow(episode.toQueueCandidate())
    fun onPlayFeedEpisodeNow(episode: FeedEpisodeEntity) = onPlayCandidateNow(episode.toQueueCandidate())
    fun onPlayCandidateNow(candidate: QueueCandidate, startPositionMs: Long? = null) =
        queueMutations.onPlayCandidateNow(candidate, startPositionMs)

    fun onPlayFeedNext(episode: FeedEpisodeEntity) = queueMutations.onPlayFeedNext(episode)
    fun onPlayFeedLast(episode: FeedEpisodeEntity) = queueMutations.onPlayFeedLast(episode)
    fun onPlayUpNextNext(episode: QueuedEpisodeEntity) = queueMutations.onPlayUpNextNext(episode)
    fun onPlayUpNextLast(episode: QueuedEpisodeEntity) = queueMutations.onPlayUpNextLast(episode)
    fun onRemoveFromUpNext(episode: QueuedEpisodeEntity) = queueMutations.onRemoveFromUpNext(episode)
    fun onMoveUpNextEpisodeBy(episode: QueuedEpisodeEntity, delta: Int) =
        queueMutations.onMoveUpNextEpisodeBy(episode, delta)

    fun onReorderUpNext(orderedTailUuids: List<String>, expectedHeadUuid: String?) =
        queueMutations.onReorderUpNext(orderedTailUuids, expectedHeadUuid)

    fun onPlayCandidateNext(candidate: QueueCandidate, alreadyQueued: Boolean = false) =
        queueMutations.onPlayCandidateNext(candidate, alreadyQueued)

    fun onPlayCandidateLast(candidate: QueueCandidate, alreadyQueued: Boolean = false) =
        queueMutations.onPlayCandidateLast(candidate, alreadyQueued)

    fun onRemoveCandidateFromUpNext(episodeUuid: String) =
        queueMutations.onRemoveCandidateFromUpNext(episodeUuid)

    fun onMarkCandidatePlayed(candidate: QueueCandidate) = queueMutations.onMarkCandidatePlayed(candidate)
    fun onMarkCandidateUnplayed(candidate: QueueCandidate) = queueMutations.onMarkCandidateUnplayed(candidate)

    fun onSpeedButtonClicked() = navigation.setTopBarMode(NowPlayingTopBarMode.SpeedStrip)
    fun onSpeedSelected(speed: Float) {
        playerController.setPlaybackSpeed(speed)
        navigation.setTopBarMode(NowPlayingTopBarMode.Default)
    }

    fun onMarkPlayedClicked() = navigation.setTopBarMode(NowPlayingTopBarMode.ConfirmMarkPlayed)
    fun onCancelMarkPlayed() = navigation.setTopBarMode(NowPlayingTopBarMode.Default)
    fun onConfirmMarkPlayed() = queueMutations.onConfirmMarkPlayed()
    fun seekToTimestampAndReturnToPlayer(positionMs: Long) =
        queueMutations.seekToTimestampAndReturnToPlayer(positionMs)

    // =========================================================================
    // Notes & Chapters
    // =========================================================================

    fun loadNotesAndChapters(episode: QueuedEpisodeEntity, forceRefreshRemote: Boolean = false) {
        notesLoadJob?.cancel()
        chaptersObserverJob?.cancel()

        _notesState.value = NotesChaptersUiState(
            episodeUuid = episode.uuid,
            podcastTitle = episode.podcastTitle,
            episodeTitle = episode.title,
            isLoading = true,
            hasTransientFailure = false,
            showNotes = _notesState.value.takeIf { it.episodeUuid == episode.uuid }?.showNotes
                ?: ParsedShowNotes("", emptyList()),
            chapters = _notesState.value.takeIf { it.episodeUuid == episode.uuid }?.chapters
                ?: emptyList(),
        )

        chaptersObserverJob = viewModelScope.launch {
            chapterExtractor.observeChapters(episode.uuid)
                .catch { emit(emptyList()) }
                .collect { liveChapters ->
                    _notesState.update { state ->
                        if (state.episodeUuid == episode.uuid) {
                            state.copy(chapters = liveChapters)
                        } else {
                            state
                        }
                    }
                }
        }

        notesLoadJob = viewModelScope.launch {
            val loaded = runCatching {
                chapterExtractor.loadNotesAndChapters(episode, forceRefreshRemote = forceRefreshRemote)
            }.getOrNull()
            _notesState.update { state ->
                if (state.episodeUuid == episode.uuid) {
                    if (loaded != null) {
                        state.copy(
                            isLoading = false,
                            hasTransientFailure = loaded.hasTransientFailure,
                            showNotes = loaded.showNotes,
                            chapters = loaded.chapters.ifEmpty { state.chapters },
                        )
                    } else {
                        state.copy(
                            isLoading = false,
                            hasTransientFailure = true,
                        )
                    }
                } else {
                    state
                }
            }
        }
    }

    // =========================================================================
    // Settings
    // =========================================================================

    fun setNightModeSetting(setting: NightModeSetting) = appPreferences.setNightModeSetting(setting)
    fun setDarkAppIcon(darkIcon: Boolean) = appPreferences.setDarkAppIcon(darkIcon)
    fun setLauncherIconStyle(style: LauncherIconStyle) = appPreferences.setLauncherIconStyle(style)
    fun setNonEInkMode(enabled: Boolean) = appPreferences.setNonEInkMode(enabled)
    fun setLightColorTheme(theme: LightColorTheme) = appPreferences.setLightColorTheme(theme)
    fun setDarkColorTheme(theme: DarkColorTheme) = appPreferences.setDarkColorTheme(theme)
    fun setUiFontSelection(selection: EInkFontSelection) = appPreferences.setUiFontSelection(selection)
    fun setUiFontScalePercent(percent: Int) = appPreferences.setUiFontScalePercent(percent)
    fun setWifiOnlyDownloads(wifiOnly: Boolean) = appPreferences.setWifiOnlyDownloads(wifiOnly)
    fun setKompaktPreviewMode(mode: KompaktPreviewMode) = appPreferences.setKompaktPreviewMode(mode)
    fun setMuditaKompaktMode(enabled: Boolean) = appPreferences.setMuditaKompaktMode(enabled)
    fun setMuditaDisplayMode(mode: MuditaDisplayMode) = appPreferences.setMuditaDisplayMode(mode)

    fun selectCustomFontFolder(treeUri: Uri) {
        val store = customFontStore ?: return
        viewModelScope.launch { store.selectFolder(treeUri) }
    }

    fun rescanCustomFontFolder() {
        val store = customFontStore ?: return
        viewModelScope.launch { store.rescanFolder() }
    }

    fun clearCustomFontFolder() {
        val store = customFontStore ?: return
        viewModelScope.launch { store.clearFolder() }
    }

    fun refreshStorageStats() {
        viewModelScope.launch(ioDispatcher) {
            downloadController.refreshStorageStats()
        }
    }

    private fun resolveEpisodeForUuid(targetUuid: String): QueuedEpisodeEntity? {
        return syncCoordinator.queueFlow.value.firstOrNull { it.uuid == targetUuid }
            ?: syncCoordinator.nowPlayingFlow.value?.takeIf { it.uuid == targetUuid }
            ?: playerController.playbackStateFlow.value
                .takeIf { it.episodeUuid == targetUuid }
                ?.let { pb ->
                    QueuedEpisodeEntity(
                        uuid = targetUuid,
                        queuePosition = 0,
                        podcastUuid = pb.podcastUuid,
                        podcastTitle = pb.podcastTitle,
                        title = pb.episodeTitle,
                    )
                }
    }

    private fun currentActiveEpisode(): QueuedEpisodeEntity? {
        val activeUuid = playerController.playbackStateFlow.value.episodeUuid
            ?: syncCoordinator.nowPlayingFlow.value?.uuid
            ?: syncCoordinator.queueFlow.value.firstOrNull()?.uuid
            ?: return null
        return resolveEpisodeForUuid(activeUuid)
    }

    class Factory(
        private val creator: () -> PodcastsViewModel,
    ) : ViewModelProvider.Factory {
        @Suppress("UNCHECKED_CAST")
        override fun <T : ViewModel> create(modelClass: Class<T>): T {
            return creator() as T
        }

        companion object {
            fun fromContainer(container: AppContainer): ViewModelProvider.Factory =
                Factory {
                    val artworkRepository = container.artworkRepository
                    PodcastsViewModel(
                        authStore = container.authStore,
                        appPreferences = container.appPreferences,
                        syncCoordinator = container.syncCoordinator,
                        downloadController = container.downloadController,
                        chapterExtractor = container.chapterExtractor,
                        playerController = container.playerController,
                        cachedArtworkLookup = artworkRepository::peekCachedBitmapOrNull,
                        artworkLoader = { podcastUuid, fallbackUrl ->
                            artworkRepository.getArtworkBitmap(podcastUuid, fallbackUrl)
                        },
                        customFontStore = container.customFontStore,
                        networkMonitor = container.networkMonitor,
                        cachedThumbnailLookup = artworkRepository::peekCachedThumbnailOrNull,
                        thumbnailLoader = { podcastUuid, fallbackUrl ->
                            artworkRepository.getThumbnailBitmap(podcastUuid, fallbackUrl)
                        },
                        artworkVersionFlow = artworkRepository.artworkVersionFlow,
                        artworkRevalidator = { podcastUuid, fallbackUrl, force ->
                            artworkRepository.revalidateArtworkIfStale(
                                podcastUuid = podcastUuid,
                                fallbackUrl = fallbackUrl,
                                force = force,
                            )
                        },
                    )
                }
        }
    }
}
