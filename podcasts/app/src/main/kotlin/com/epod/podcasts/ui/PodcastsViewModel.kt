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
import com.epod.podcasts.data.AppPreferences
import com.epod.podcasts.data.ChapterExtractor
import com.epod.podcasts.data.DownloadStatus
import com.epod.podcasts.data.EpisodeDownloadController
import com.epod.podcasts.data.FeedEpisodeEntity
import com.epod.podcasts.data.ParsedShowNotes
import com.epod.podcasts.data.PodcastDetailEpisode
import com.epod.podcasts.data.PodcastsLayoutMode
import com.epod.podcasts.data.PodcastsSortOrder
import com.epod.podcasts.data.QueueCandidate
import com.epod.podcasts.data.QueuedEpisodeEntity
import com.epod.podcasts.data.SubscribedPodcastEntity
import com.epod.podcasts.data.SyncCoordinator
import com.epod.podcasts.data.SyncStatus
import com.epod.podcasts.data.parsePublishedEpochMs
import com.epod.podcasts.data.toQueueCandidate
import com.epod.podcasts.playback.PlaybackState
import com.epod.podcasts.playback.PlayerController
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineStart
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

    private val _browseStack = MutableStateFlow<List<BrowseRoute>>(listOf(AppRoute.Queue))
    private val _overlayRoute = MutableStateFlow<AppRoute?>(
        if (authStore.isLoggedIn && syncCoordinator.queueFlow.value.isNotEmpty()) {
            AppRoute.NowPlaying
        } else {
            null
        },
    )
    private var hasUserNavigated = false

    private val _selectedHomeTab = MutableStateFlow(PodcastsHomeTab.UP_NEXT)
    private val _actionToastEvents = MutableSharedFlow<String>(extraBufferCapacity = 8)
    val actionToastEvents: SharedFlow<String> = _actionToastEvents.asSharedFlow()

    private val _topBarMode = MutableStateFlow(NowPlayingTopBarMode.Default)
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
        combine(_browseStack, _overlayRoute) { stack, overlay -> stack to overlay },
        _selectedHomeTab,
        _topBarMode,
        _loginState,
        _notesState,
    ) { (stack, overlay), selectedHomeTab, topBarMode, loginState, notesState ->
        LocalUiSnapshot(stack, overlay, selectedHomeTab, topBarMode, loginState, notesState)
    }.distinctUntilChanged()

    private val customFontStateFlow: StateFlow<CustomFontState> =
        customFontStore?.state ?: MutableStateFlow(CustomFontState())

    private data class SyncingFlags(
        val isSyncing: Boolean,
        val isFeedSyncing: Boolean,
        val isFeedLoadingMore: Boolean,
        val hasMoreFeedBackfill: Boolean,
        val feedBackfillError: String?,
    )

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
            val effectiveRoute = computeEffectiveRoute(isLoggedIn, local.browseStack, local.overlayRoute)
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
            route = computeEffectiveRoute(authStore.isLoggedIn, _browseStack.value, _overlayRoute.value),
            browseStack = _browseStack.value,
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
            selectedHomeTab = _selectedHomeTab.value,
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
                if (authStore.isLoggedIn &&
                    !hasUserNavigated &&
                    _overlayRoute.value == null &&
                    _browseStack.value == listOf(AppRoute.Queue) &&
                    queue.isNotEmpty()
                ) {
                    _overlayRoute.value = AppRoute.NowPlaying
                }
            }
        }

        // Refresh active PodcastDetail overlays from normalized media + detail mutations without ever hitting network.
        detailController.startOverlaySync(
            mediaFlow = mediaFlow,
            browseStackFlow = _browseStack,
            overlayRouteFlow = _overlayRoute,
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
                    _topBarMode.value = NowPlayingTopBarMode.Default
                    val currentOverlay = _overlayRoute.value
                    val nextEpisode = activeUuid?.let(::resolveEpisodeForUuid)
                    if (nextEpisode != null) {
                        when (currentOverlay) {
                            is AppRoute.Chapters -> _overlayRoute.value = AppRoute.Chapters(nextEpisode.uuid)
                            is AppRoute.Description -> _overlayRoute.value = AppRoute.Description(nextEpisode.uuid)
                            else -> Unit
                        }
                        loadNotesAndChapters(nextEpisode)
                    } else {
                        notesLoadJob?.cancel()
                        notesLoadJob = null
                        chaptersObserverJob?.cancel()
                        chaptersObserverJob = null
                        _notesState.value = NotesChaptersUiState()
                        if (currentOverlay is AppRoute.Chapters || currentOverlay is AppRoute.Description) {
                            _overlayRoute.value = null
                        }
                    }
                } else if (activeUuid != null && _notesState.value.episodeUuid != activeUuid) {
                    resolveEpisodeForUuid(activeUuid)?.let(::loadNotesAndChapters)
                }
            }
        }

        artworkCoordinator.start()
    }

    // =========================================================================
    // Navigation & Lifecycle
    // =========================================================================

    fun peekCachedThumbnailOrNull(podcastUuid: String): Bitmap? =
        artworkCoordinator.peekCachedThumbnailOrNull(podcastUuid)

    fun peekCachedArtwork(podcastUuid: String): Bitmap? =
        artworkCoordinator.peekCachedArtwork(podcastUuid)

    suspend fun loadThumbnailBitmap(podcastUuid: String, fallbackUrl: String?): Bitmap? =
        artworkCoordinator.loadThumbnailBitmap(podcastUuid, fallbackUrl)

    suspend fun loadArtworkBitmap(podcastUuid: String, fallbackUrl: String?): Bitmap? =
        artworkCoordinator.loadArtworkBitmap(podcastUuid, fallbackUrl)

    private fun computeEffectiveRoute(
        isLoggedIn: Boolean,
        browseStack: List<BrowseRoute>,
        overlayRoute: AppRoute?,
    ): AppRoute = when {
        !isLoggedIn -> AppRoute.Login
        overlayRoute != null -> overlayRoute
        else -> browseStack.lastOrNull() ?: AppRoute.Queue
    }

    private fun currentEffectiveRoute(): AppRoute =
        computeEffectiveRoute(authStore.isLoggedIn, _browseStack.value, _overlayRoute.value)

    private fun resetUiStateForAuthOrAccountChange() {
        lastObservedEpisodeUuid = null
        hasUserNavigated = false
        _browseStack.value = listOf(AppRoute.Queue)
        _overlayRoute.value = null
        _selectedHomeTab.value = PodcastsHomeTab.UP_NEXT
        _topBarMode.value = NowPlayingTopBarMode.Default
        notesLoadJob?.cancel()
        notesLoadJob = null
        chaptersObserverJob?.cancel()
        chaptersObserverJob = null
        _notesState.value = NotesChaptersUiState()
        detailController.resetDetailStateOnAuthLoss()
        artworkCoordinator.reset()
    }

    fun onForegroundStart() {
        if (authStore.isLoggedIn) {
            syncCoordinator.triggerSyncAsync(silent = true, forceEpisodeReconcile = true)
            if (_selectedHomeTab.value == PodcastsHomeTab.PODCASTS) {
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
            if (_selectedHomeTab.value == PodcastsHomeTab.PODCASTS) {
                syncCoordinator.refreshSubscribedPodcastsAsync(force = true)
            } else {
                syncCoordinator.triggerSyncAsync(silent = false, forceFeed = true)
            }
            artworkCoordinator.retryMissingArtworkIfNeeded()
        }
    }

    fun collapsePlayerSheet() {
        hasUserNavigated = true
        _topBarMode.value = NowPlayingTopBarMode.Default
        _overlayRoute.value = null
    }

    fun openNowPlaying() {
        hasUserNavigated = true
        _overlayRoute.value = AppRoute.NowPlaying
        artworkCoordinator.retryMissingArtworkIfNeeded()
    }

    fun openPodcastDetail(
        podcastUuid: String,
        fallbackTitle: String = "",
        fallbackAuthor: String = "",
    ) {
        val cleanUuid = podcastUuid.trim()
        if (cleanUuid.isEmpty()) return
        hasUserNavigated = true
        _topBarMode.value = NowPlayingTopBarMode.Default
        _overlayRoute.value = null

        val currentStack = _browseStack.value
        val isReturningToExistingDetail =
            (currentStack.size >= 2 &&
                currentStack.last() is AppRoute.EpisodeDetail &&
                currentStack[currentStack.lastIndex - 1] == AppRoute.PodcastDetail(cleanUuid)) ||
            currentStack.lastOrNull() == AppRoute.PodcastDetail(cleanUuid)
        val nextStack = when {
            currentStack.size >= 2 &&
                currentStack.last() is AppRoute.EpisodeDetail &&
                currentStack[currentStack.lastIndex - 1] == AppRoute.PodcastDetail(cleanUuid) -> {
                // Pop EpisodeDetail to reveal PodcastDetail directly below on stack
                currentStack.dropLast(1)
            }
            currentStack.lastOrNull() == AppRoute.PodcastDetail(cleanUuid) -> currentStack
            else -> currentStack + AppRoute.PodcastDetail(cleanUuid)
        }
        _browseStack.value = nextStack
        detailController.updateProtectedDetailTargetsFromStack(nextStack)
        detailController.syncDetailStateWithBrowseStack(nextStack)
        detailController.onPodcastDetailOpened(
            podcastUuid = cleanUuid,
            isReturningToExistingDetail = isReturningToExistingDetail,
            fallbackTitle = fallbackTitle,
            fallbackAuthor = fallbackAuthor,
        )
    }

    fun refreshPodcastDetail(podcastUuid: String) {
        detailController.refreshPodcastDetail(podcastUuid)
    }

    fun togglePodcastDetailSortOrder() {
        detailController.togglePodcastDetailSortOrder()
    }

    fun openEpisodeDetail(episode: QueuedEpisodeEntity) {
        openEpisodeDetail(
            candidate = episode.toQueueCandidate(),
            publishedEpochMs = parsePublishedEpochMs(episode.publishedIso),
        )
    }

    fun openEpisodeDetail(episode: FeedEpisodeEntity) {
        openEpisodeDetail(
            candidate = episode.toQueueCandidate(),
            publishedEpochMs = episode.publishedEpochMs,
        )
    }

    fun openEpisodeDetail(episode: PodcastDetailEpisode) {
        openEpisodeDetail(
            candidate = episode.toQueueCandidate(),
            publishedEpochMs = episode.publishedEpochMs,
        )
    }

    fun openEpisodeDetail(
        candidate: QueueCandidate,
        publishedEpochMs: Long = 0L,
    ) {
        if (candidate.uuid.isBlank()) return
        hasUserNavigated = true
        _topBarMode.value = NowPlayingTopBarMode.Default
        _overlayRoute.value = null

        val targetRoute = AppRoute.EpisodeDetail(
            episodeUuid = candidate.uuid,
            podcastUuid = candidate.podcastUuid,
        )
        val currentStack = _browseStack.value
        val nextStack = if (currentStack.lastOrNull() == targetRoute) {
            currentStack
        } else {
            currentStack + targetRoute
        }
        _browseStack.value = nextStack
        detailController.updateProtectedDetailTargetsFromStack(nextStack)
        detailController.onEpisodeDetailOpened(candidate, publishedEpochMs)
    }

    private fun returnToTarget(route: AppRoute): AppRoute = when (route) {
        is AppRoute.Settings -> route.returnTo
        is AppRoute.AppearanceSettings -> route.returnTo
        is AppRoute.UiFontPicker -> route.returnTo
        is AppRoute.DevSettings -> route.returnTo
        else -> route
    }

    private fun sanitizeReturnRoute(route: AppRoute): AppRoute =
        sanitizePodcastsReturnRoute(route)

    fun openSettings() {
        hasUserNavigated = true
        _overlayRoute.value = AppRoute.Settings(returnTo = returnToTarget(currentEffectiveRoute()))
    }

    fun openAppearanceSettings() {
        hasUserNavigated = true
        val returnTarget = returnToTarget(currentEffectiveRoute())
        _overlayRoute.value = AppRoute.AppearanceSettings(returnTo = returnTarget)
    }

    fun openUiFontPicker() {
        hasUserNavigated = true
        val returnTarget = returnToTarget(currentEffectiveRoute())
        _overlayRoute.value = AppRoute.UiFontPicker(returnTo = returnTarget)
    }

    fun openDevSettings() {
        hasUserNavigated = true
        val returnTarget = returnToTarget(currentEffectiveRoute())
        refreshStorageStats()
        _overlayRoute.value = AppRoute.DevSettings(returnTo = returnTarget)
    }

    fun openChapters() {
        val targetEpisode = currentActiveEpisode() ?: return
        hasUserNavigated = true
        _topBarMode.value = NowPlayingTopBarMode.Default
        _overlayRoute.value = AppRoute.Chapters(episodeUuid = targetEpisode.uuid)
        ensureNotesAndChaptersLoaded(targetEpisode)
    }

    fun openDescription() {
        val targetEpisode = currentActiveEpisode() ?: return
        hasUserNavigated = true
        _topBarMode.value = NowPlayingTopBarMode.Default
        _overlayRoute.value = AppRoute.Description(episodeUuid = targetEpisode.uuid)
        ensureNotesAndChaptersLoaded(targetEpisode)
    }

    fun preloadNotesAndChaptersForActiveEpisode() {
        val targetEpisode = currentActiveEpisode() ?: return
        ensureNotesAndChaptersLoaded(targetEpisode)
    }

    fun resetTopBarMode() {
        if (_topBarMode.value != NowPlayingTopBarMode.Default) {
            _topBarMode.value = NowPlayingTopBarMode.Default
        }
    }

    private fun ensureNotesAndChaptersLoaded(episode: QueuedEpisodeEntity) {
        val current = _notesState.value
        if (current.episodeUuid != episode.uuid || (!current.isLoading && current.hasTransientFailure)) {
            loadNotesAndChapters(episode)
        }
    }

    /**
     * Handles Android system Back press. Returns `true` if handled internally, `false` to let system exit.
     */
    fun navigateBack(): Boolean {
        val current = currentEffectiveRoute()
        return when (current) {
            AppRoute.Login -> false
            is AppRoute.Chapters, is AppRoute.Description -> {
                _overlayRoute.value = AppRoute.NowPlaying
                true
            }
            is AppRoute.Settings -> {
                val sanitized = sanitizeReturnRoute(current.returnTo)
                _overlayRoute.value = when (sanitized) {
                    AppRoute.NowPlaying,
                    is AppRoute.Chapters,
                    is AppRoute.Description -> sanitized
                    else -> null
                }
                true
            }
            is AppRoute.AppearanceSettings -> {
                _overlayRoute.value = AppRoute.Settings(returnTo = sanitizeReturnRoute(current.returnTo))
                true
            }
            is AppRoute.UiFontPicker -> {
                _overlayRoute.value = AppRoute.Settings(returnTo = sanitizeReturnRoute(current.returnTo))
                true
            }
            is AppRoute.DevSettings -> {
                _overlayRoute.value = AppRoute.Settings(returnTo = sanitizeReturnRoute(current.returnTo))
                true
            }
            AppRoute.NowPlaying -> {
                if (_topBarMode.value != NowPlayingTopBarMode.Default) {
                    _topBarMode.value = NowPlayingTopBarMode.Default
                    true
                } else {
                    collapsePlayerSheet()
                    true
                }
            }
            is AppRoute.PodcastDetail,
            is AppRoute.EpisodeDetail,
            AppRoute.Queue -> {
                val stack = _browseStack.value
                if (stack.size > 1) {
                    val popped = stack.dropLast(1)
                    val newTop = popped.lastOrNull()
                    val resolvedEpisodeCandidate = if (newTop is AppRoute.EpisodeDetail) {
                        detailController.resolveCandidateForEpisodeIfNeeded(newTop.episodeUuid, newTop.podcastUuid)
                    } else {
                        null
                    }
                    _browseStack.value = popped
                    detailController.updateProtectedDetailTargetsFromStack(popped)
                    detailController.syncDetailStateWithBrowseStack(popped)
                    detailController.onBackToBrowseTop(newTop, resolvedEpisodeCandidate)
                    true
                } else {
                    false
                }
            }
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
                    hasUserNavigated = true
                    detailController.resetDetailStateOnAuthLoss()
                    val hasQueue = syncCoordinator.queueFlow.value.isNotEmpty() ||
                        withTimeoutOrNull(400L) {
                            syncCoordinator.queueFlow.first { it.isNotEmpty() }
                        } != null
                    _browseStack.value = listOf(AppRoute.Queue)
                    _overlayRoute.value = if (hasQueue) AppRoute.NowPlaying else null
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
            hasUserNavigated = false
            _selectedHomeTab.value = PodcastsHomeTab.UP_NEXT
            _topBarMode.value = NowPlayingTopBarMode.Default
            notesLoadJob?.cancel()
            notesLoadJob = null
            chaptersObserverJob?.cancel()
            chaptersObserverJob = null
            _notesState.value = NotesChaptersUiState()
            detailController.resetDetailStateOnAuthLoss()
            syncCoordinator.signOut()
            _browseStack.value = listOf(AppRoute.Queue)
            _overlayRoute.value = null
        }
    }

    // =========================================================================
    // Playback & Queue Actions
    // =========================================================================

    fun togglePlayPause() {
        playerController.togglePlayPause()
    }

    fun pauseActivePlayback() {
        playerController.pause()
    }

    fun skipBack15s() {
        playerController.skipBack15s()
    }

    fun skipForward30s() {
        playerController.skipForward30s()
    }

    fun skipToNextChapter() {
        val initialUuid = playerController.playbackStateFlow.value.episodeUuid
            ?: syncCoordinator.nowPlayingFlow.value?.uuid
            ?: return
        if (_notesState.value.episodeUuid != initialUuid || _notesState.value.chapters.isEmpty()) return
        viewModelScope.launch(start = CoroutineStart.UNDISPATCHED) {
            val livePosMs = playerController.readCurrentPositionMs().coerceAtLeast(0L)
            val activeUuid = playerController.playbackStateFlow.value.episodeUuid
                ?: syncCoordinator.nowPlayingFlow.value?.uuid
                ?: return@launch
            val notes = _notesState.value
            if (notes.episodeUuid != activeUuid || notes.chapters.isEmpty()) return@launch
            val targetMs = ChapterExtractor.nextChapterStartMs(notes.chapters, livePosMs) ?: return@launch
            playerController.seekTo(targetMs)
        }
    }

    fun skipToPreviousChapter() {
        val initialUuid = playerController.playbackStateFlow.value.episodeUuid
            ?: syncCoordinator.nowPlayingFlow.value?.uuid
            ?: return
        if (_notesState.value.episodeUuid != initialUuid || _notesState.value.chapters.isEmpty()) return
        viewModelScope.launch(start = CoroutineStart.UNDISPATCHED) {
            val livePosMs = playerController.readCurrentPositionMs().coerceAtLeast(0L)
            val activeUuid = playerController.playbackStateFlow.value.episodeUuid
                ?: syncCoordinator.nowPlayingFlow.value?.uuid
                ?: return@launch
            val notes = _notesState.value
            if (notes.episodeUuid != activeUuid || notes.chapters.isEmpty()) return@launch
            val targetMs = ChapterExtractor.previousChapterTargetMs(notes.chapters, livePosMs)
                ?: if (livePosMs > 0L) 0L else return@launch
            playerController.seekTo(targetMs)
        }
    }

    fun seekTo(positionMs: Long) {
        playerController.seekTo(positionMs)
    }

    fun refreshPlaybackPosition() {
        viewModelScope.launch {
            playerController.readCurrentPositionMs()
        }
    }

    fun selectHomeTab(tab: PodcastsHomeTab) {
        hasUserNavigated = true
        if (_selectedHomeTab.value == tab) return
        _selectedHomeTab.value = tab
        if (!authStore.isLoggedIn) return
        when (tab) {
            PodcastsHomeTab.PODCASTS -> syncCoordinator.refreshSubscribedPodcastsAsync(force = false)
            PodcastsHomeTab.FEED -> syncCoordinator.refreshFeedIfStaleAsync()
            PodcastsHomeTab.UP_NEXT -> Unit
        }
    }

    fun loadMoreFeedEpisodes(retry: Boolean = false) {
        if (!authStore.isLoggedIn) return
        syncCoordinator.loadMoreFeedEpisodes(retry = retry)
    }

    fun setPodcastsLayoutMode(mode: PodcastsLayoutMode) {
        appPreferences.setPodcastsLayoutMode(mode)
    }

    fun setPodcastsSortOrder(order: PodcastsSortOrder) {
        appPreferences.setPodcastsSortOrder(order)
    }

    fun setPodcastsShowTitles(show: Boolean) {
        appPreferences.setPodcastsShowTitles(show)
    }

    fun onQueueEpisodeClicked(episode: QueuedEpisodeEntity) {
        openEpisodeDetail(episode)
    }

    fun onFeedEpisodeClicked(episode: FeedEpisodeEntity) {
        openEpisodeDetail(episode)
    }

    fun onPlayQueueEpisodeNow(episode: QueuedEpisodeEntity) {
        onPlayCandidateNow(episode.toQueueCandidate())
    }

    fun onPlayFeedEpisodeNow(episode: FeedEpisodeEntity) {
        onPlayCandidateNow(episode.toQueueCandidate())
    }

    fun onPlayCandidateNow(
        candidate: QueueCandidate,
        startPositionMs: Long? = null,
    ) {
        if (candidate.uuid.isBlank()) return
        hasUserNavigated = true
        _topBarMode.value = NowPlayingTopBarMode.Default
        _overlayRoute.value = AppRoute.NowPlaying
        viewModelScope.launch {
            playerController.playCandidateNow(candidate, startPositionMs = startPositionMs)
        }
    }

    private inline fun runQueueMutation(
        toastText: String,
        crossinline block: suspend () -> Boolean,
    ) {
        viewModelScope.launch {
            if (block()) {
                _actionToastEvents.tryEmit(toastText)
            }
        }
    }

    fun onPlayFeedNext(episode: FeedEpisodeEntity) =
        runQueueMutation("Added to Play Next") { playerController.playFeedEpisodeNext(episode) }

    fun onPlayFeedLast(episode: FeedEpisodeEntity) =
        runQueueMutation("Added to Play Last") { playerController.playFeedEpisodeLast(episode) }

    fun onPlayUpNextNext(episode: QueuedEpisodeEntity) =
        runQueueMutation("Moved to Play Next") { playerController.playNext(episode) }

    fun onPlayUpNextLast(episode: QueuedEpisodeEntity) =
        runQueueMutation("Moved to Play Last") { playerController.playLast(episode) }

    fun onRemoveFromUpNext(episode: QueuedEpisodeEntity) =
        runQueueMutation("Removed from Up Next") { playerController.removeFromUpNext(episode.uuid) }

    fun onMoveUpNextEpisodeBy(episode: QueuedEpisodeEntity, delta: Int) {
        if (delta == 0) return
        viewModelScope.launch {
            playerController.moveUpNextEpisodeBy(episode.uuid, delta)
        }
    }

    fun onReorderUpNext(orderedTailUuids: List<String>, expectedHeadUuid: String?) {
        viewModelScope.launch {
            playerController.reorderUpNext(orderedTailUuids, expectedHeadUuid)
        }
    }

    fun onPlayCandidateNext(candidate: QueueCandidate, alreadyQueued: Boolean = false) =
        runQueueMutation(if (alreadyQueued) "Moved to Play Next" else "Added to Play Next") {
            playerController.playCandidateNext(candidate)
        }

    fun onPlayCandidateLast(candidate: QueueCandidate, alreadyQueued: Boolean = false) =
        runQueueMutation(if (alreadyQueued) "Moved to Play Last" else "Added to Play Last") {
            playerController.playCandidateLast(candidate)
        }

    fun onRemoveCandidateFromUpNext(episodeUuid: String) =
        runQueueMutation("Removed from Up Next") { playerController.removeFromUpNext(episodeUuid) }

    fun onMarkCandidatePlayed(candidate: QueueCandidate) {
        val pb = playerController.playbackStateFlow.value
        val autoPlayNext = (pb.isPlaying || pb.isBuffering) && pb.episodeUuid == candidate.uuid
        runQueueMutation("Marked as played") {
            val succeeded = playerController.markCandidatePlayed(candidate, autoPlayNext = autoPlayNext)
            if (succeeded) {
                detailController.onMarkCandidatePlayedSucceeded(candidate)
            }
            succeeded
        }
    }

    fun onMarkCandidateUnplayed(candidate: QueueCandidate) =
        runQueueMutation("Marked as unplayed") {
            val succeeded = playerController.markCandidateUnplayed(candidate)
            if (succeeded) {
                detailController.onMarkCandidateUnplayedSucceeded(candidate)
            }
            succeeded
        }

    // =========================================================================
    // Now Playing 3-State In-Place Top Bar
    // =========================================================================

    fun onSpeedButtonClicked() {
        _topBarMode.value = NowPlayingTopBarMode.SpeedStrip
    }

    fun onSpeedSelected(speed: Float) {
        playerController.setPlaybackSpeed(speed)
        _topBarMode.value = NowPlayingTopBarMode.Default
    }

    fun onMarkPlayedClicked() {
        _topBarMode.value = NowPlayingTopBarMode.ConfirmMarkPlayed
    }

    fun onCancelMarkPlayed() {
        _topBarMode.value = NowPlayingTopBarMode.Default
    }

    fun onConfirmMarkPlayed() {
        _topBarMode.value = NowPlayingTopBarMode.Default
        val pb = playerController.playbackStateFlow.value
        val autoPlayNext = pb.isPlaying || pb.isBuffering
        viewModelScope.launch {
            playerController.markCurrentPlayed(autoPlayNext = autoPlayNext)
        }
    }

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

    fun seekToTimestampAndReturnToPlayer(positionMs: Long) {
        playerController.seekTo(positionMs)
        val pb = playerController.playbackStateFlow.value
        if (!pb.isPlaying && !pb.isBuffering) {
            playerController.play()
        }
        hasUserNavigated = true
        _overlayRoute.value = AppRoute.NowPlaying
    }

    // =========================================================================
    // Settings
    // =========================================================================

    fun setNightModeSetting(setting: NightModeSetting) {
        appPreferences.setNightModeSetting(setting)
    }

    fun setDarkAppIcon(darkIcon: Boolean) {
        appPreferences.setDarkAppIcon(darkIcon)
    }

    fun setLauncherIconStyle(style: LauncherIconStyle) {
        appPreferences.setLauncherIconStyle(style)
    }

    fun setNonEInkMode(enabled: Boolean) {
        appPreferences.setNonEInkMode(enabled)
    }

    fun setLightColorTheme(theme: LightColorTheme) {
        appPreferences.setLightColorTheme(theme)
    }

    fun setDarkColorTheme(theme: DarkColorTheme) {
        appPreferences.setDarkColorTheme(theme)
    }

    fun setUiFontSelection(selection: EInkFontSelection) {
        appPreferences.setUiFontSelection(selection)
    }

    fun setUiFontScalePercent(percent: Int) {
        appPreferences.setUiFontScalePercent(percent)
    }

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

    fun setWifiOnlyDownloads(wifiOnly: Boolean) {
        appPreferences.setWifiOnlyDownloads(wifiOnly)
    }

    fun setKompaktPreviewMode(mode: KompaktPreviewMode) {
        appPreferences.setKompaktPreviewMode(mode)
    }

    fun setMuditaKompaktMode(enabled: Boolean) {
        appPreferences.setMuditaKompaktMode(enabled)
    }

    fun setMuditaDisplayMode(mode: MuditaDisplayMode) {
        appPreferences.setMuditaDisplayMode(mode)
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

    private fun normalizeNowPlayingForUi(episode: QueuedEpisodeEntity?): QueuedEpisodeEntity? =
        episode?.copy(
            playingStatus = 0,
            downloadStatus = DownloadStatus.PENDING,
            downloadProgressPct = 0,
            localAudioPath = null,
            playedUpToMs = 0L,
            localModifiedAtMs = 0L,
        )

    private fun normalizeQueueForUi(queue: List<QueuedEpisodeEntity>): List<QueuedEpisodeEntity> {
        if (queue.isEmpty()) return queue
        val head = queue[0]
        val normalizedHead = normalizeNowPlayingForUi(head)!!
        return if (normalizedHead != head) {
            if (queue.size == 1) listOf(normalizedHead) else listOf(normalizedHead) + queue.drop(1)
        } else {
            queue
        }
    }

    private fun normalizeFeedForUi(
        feed: List<FeedEpisodeEntity>,
        activeNowPlayingUuid: String?,
    ): List<FeedEpisodeEntity> {
        if (activeNowPlayingUuid == null || feed.isEmpty()) return feed
        var changed = false
        val mapped = feed.map { ep ->
            if (ep.uuid == activeNowPlayingUuid && (ep.playedUpToMs != 0L || ep.playingStatus != 0)) {
                changed = true
                ep.copy(playedUpToMs = 0L, playingStatus = 0)
            } else {
                ep
            }
        }
        return if (changed) mapped else feed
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
