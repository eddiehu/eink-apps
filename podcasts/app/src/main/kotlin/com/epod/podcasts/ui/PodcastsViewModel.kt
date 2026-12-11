package com.epod.podcasts.ui

import android.graphics.Bitmap
import android.net.Uri
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import com.epod.eink.preview.KompaktPreviewMode
import com.epod.eink.system.LauncherIconStyle
import com.epod.eink.system.MuditaDisplayMode
import com.epod.eink.system.NetworkMonitor
import com.epod.eink.ui.font.CustomFontState
import com.epod.eink.ui.font.CustomFontStore
import com.epod.eink.ui.font.EInkFontFamily
import com.epod.eink.ui.font.EInkFontSelection
import com.epod.eink.ui.font.EInkUiFontScale
import com.epod.eink.ui.theme.DarkColorTheme
import com.epod.eink.ui.theme.LightColorTheme
import com.epod.eink.ui.theme.NightModeSetting
import com.epod.podcasts.AppContainer
import com.epod.podcasts.api.AuthSession
import com.epod.podcasts.api.AuthStore
import com.epod.podcasts.api.EpisodePlayingStatus
import com.epod.podcasts.data.AppPreferences
import com.epod.podcasts.data.ChapterEntity
import com.epod.podcasts.data.ChapterExtractor
import com.epod.podcasts.data.DownloadStatus
import com.epod.podcasts.data.EpisodeDownloadController
import com.epod.podcasts.data.FeedEpisodeEntity
import com.epod.podcasts.data.ParsedShowNotes
import com.epod.podcasts.data.QueuedEpisodeEntity
import com.epod.podcasts.data.StorageStats
import com.epod.podcasts.data.SyncCoordinator
import com.epod.podcasts.data.SyncStatus
import com.epod.podcasts.playback.PlaybackState
import com.epod.podcasts.playback.PlayerController
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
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
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

enum class PodcastsHomeTab(val label: String) {
    FEED("Feed"),
    UP_NEXT("Up Next"),
}

enum class NowPlayingTopBarMode {
    Default,
    SpeedStrip,
    ConfirmMarkPlayed,
}

sealed interface AppRoute {
    data object Login : AppRoute
    data class Chapters(val episodeUuid: String) : AppRoute
    data object NowPlaying : AppRoute
    data class Description(val episodeUuid: String) : AppRoute
    data object Queue : AppRoute

    data class Settings(
        val returnTo: AppRoute = AppRoute.Queue,
    ) : AppRoute

    data class UiFontPicker(
        val returnTo: AppRoute = AppRoute.Queue,
    ) : AppRoute

    data class DevSettings(
        val returnTo: AppRoute = AppRoute.Queue,
    ) : AppRoute
}

internal fun sanitizePodcastsReturnRoute(route: AppRoute): AppRoute =
    if (route is AppRoute.Settings ||
        route is AppRoute.UiFontPicker ||
        route is AppRoute.DevSettings ||
        route == AppRoute.Login
    ) {
        AppRoute.Queue
    } else {
        route
    }

internal fun resolvePodcastsPushParent(route: AppRoute): AppRoute? = when (route) {
    is AppRoute.Settings -> sanitizePodcastsReturnRoute(route.returnTo)
    is AppRoute.UiFontPicker -> AppRoute.Settings(returnTo = sanitizePodcastsReturnRoute(route.returnTo))
    is AppRoute.DevSettings -> AppRoute.Settings(returnTo = sanitizePodcastsReturnRoute(route.returnTo))
    AppRoute.Login,
    AppRoute.Queue,
    AppRoute.NowPlaying,
    is AppRoute.Chapters,
    is AppRoute.Description -> null
}

internal fun isPodcastsRootRoute(route: AppRoute): Boolean = when (route) {
    AppRoute.Login,
    AppRoute.Queue,
    AppRoute.NowPlaying,
    is AppRoute.Chapters,
    is AppRoute.Description -> true
    is AppRoute.Settings,
    is AppRoute.UiFontPicker,
    is AppRoute.DevSettings -> false
}

data class LoginUiState(
    val isSubmitting: Boolean = false,
    val errorMessage: String? = null,
)

data class NotesChaptersUiState(
    val episodeUuid: String? = null,
    val podcastTitle: String = "",
    val episodeTitle: String = "",
    val isLoading: Boolean = false,
    val hasTransientFailure: Boolean = false,
    val showNotes: ParsedShowNotes = ParsedShowNotes("", emptyList()),
    val chapters: List<ChapterEntity> = emptyList(),
)

data class PodcastsUiState(
    val isLoggedIn: Boolean = false,
    val session: AuthSession? = null,
    val route: AppRoute = AppRoute.Login,
    val nightModeSetting: NightModeSetting = NightModeSetting.AUTO,
    val darkAppIcon: Boolean = false,
    val launcherIconStyle: LauncherIconStyle = LauncherIconStyle.WHITE,
    val nonEInkMode: Boolean = false,
    val lightColorTheme: LightColorTheme = LightColorTheme.WHITE,
    val darkColorTheme: DarkColorTheme = DarkColorTheme.BLACK,
    val uiFontSelection: EInkFontSelection = EInkFontSelection(),
    val uiFontScalePercent: Int = EInkUiFontScale.DEFAULT_PERCENT,
    val userFonts: List<EInkFontFamily> = emptyList(),
    val customFontGeneration: Long = 0L,
    val customFontFolderName: String? = null,
    val isScanningCustomFonts: Boolean = false,
    val wifiOnlyDownloads: Boolean = true,
    val playbackSpeed: Float = 1.0f,
    val kompaktPreviewMode: KompaktPreviewMode = KompaktPreviewMode.OFF,
    val muditaKompaktMode: Boolean = false,
    val muditaDisplayMode: MuditaDisplayMode = MuditaDisplayMode.DEFAULT,
    val queue: List<QueuedEpisodeEntity> = emptyList(),
    val feedEpisodes: List<FeedEpisodeEntity> = emptyList(),
    val selectedHomeTab: PodcastsHomeTab = PodcastsHomeTab.UP_NEXT,
    val isFeedLoading: Boolean = false,
    val nowPlayingEpisode: QueuedEpisodeEntity? = null,
    val playbackState: PlaybackState = PlaybackState(),
    val topBarMode: NowPlayingTopBarMode = NowPlayingTopBarMode.Default,
    val isSyncing: Boolean = false,
    val storageStats: StorageStats = StorageStats(0, 0L),
    val loginState: LoginUiState = LoginUiState(),
    val notesState: NotesChaptersUiState = NotesChaptersUiState(),
)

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
) : ViewModel() {

    private val _route = MutableStateFlow(
        if (!authStore.isLoggedIn) {
            AppRoute.Login
        } else if (syncCoordinator.queueFlow.value.isNotEmpty()) {
            AppRoute.NowPlaying
        } else {
            AppRoute.Queue
        },
    )
    private var hasUserNavigated = false

    private val _selectedHomeTab = MutableStateFlow(PodcastsHomeTab.UP_NEXT)
    private val _actionToastEvents = MutableSharedFlow<String>(extraBufferCapacity = 8)
    val actionToastEvents: SharedFlow<String> = _actionToastEvents.asSharedFlow()

    private val _topBarMode = MutableStateFlow(NowPlayingTopBarMode.Default)
    private var lastObservedEpisodeUuid: String? =
        playerController.playbackStateFlow.value.episodeUuid ?: syncCoordinator.nowPlayingFlow.value?.uuid

    private val _loginState = MutableStateFlow(LoginUiState())
    private val _notesState = MutableStateFlow(NotesChaptersUiState())
    private var chaptersObserverJob: Job? = null
    private var notesLoadJob: Job? = null
    private var artworkLoadJob: Job? = null

    private val initialPodcastUuid: String =
        playerController.playbackStateFlow.value.podcastUuid
            .ifBlank { syncCoordinator.nowPlayingFlow.value?.podcastUuid.orEmpty() }
    private val initialArtworkBitmap: Bitmap? =
        if (initialPodcastUuid.isNotBlank()) cachedArtworkLookup(initialPodcastUuid) else null

    private val _artworkBitmap = MutableStateFlow<Pair<String, Bitmap?>>(
        initialPodcastUuid to initialArtworkBitmap,
    )
    val artworkBitmapFlow: StateFlow<Bitmap?> = _artworkBitmap
        .map { it.second }
        .stateIn(viewModelScope, SharingStarted.Eagerly, initialArtworkBitmap)

    private data class ArtworkLoadKey(
        val podcastUuid: String,
        val fallbackArtUrl: String?,
        val nonEInkMode: Boolean,
        val retryNonce: Long,
    )

    private val _artworkRetryNonce = MutableStateFlow(0L)
    private var loadedArtworkPodcastUuid: String? =
        if (initialArtworkBitmap != null) initialPodcastUuid else null
    private var loadedArtworkColorMode: Boolean = appPreferences.nonEInkModeFlow.value
    private var inFlightArtworkKey: ArtworkLoadKey? = null

    private data class CoreSnapshot(
        val session: AuthSession?,
        val nightModeSetting: NightModeSetting,
        val wifiOnly: Boolean,
        val playbackSpeed: Float,
        val darkAppIcon: Boolean,
        val launcherIconStyle: LauncherIconStyle = LauncherIconStyle.WHITE,
        val nonEInkMode: Boolean = false,
        val lightColorTheme: LightColorTheme = LightColorTheme.WHITE,
        val darkColorTheme: DarkColorTheme = DarkColorTheme.BLACK,
    )

    private data class MediaSnapshot(
        val queue: List<QueuedEpisodeEntity>,
        val feedEpisodes: List<FeedEpisodeEntity>,
        val nowPlaying: QueuedEpisodeEntity?,
        val playbackState: PlaybackState,
        val storageStats: StorageStats,
    )

    private data class LocalUiSnapshot(
        val route: AppRoute,
        val selectedHomeTab: PodcastsHomeTab,
        val topBarMode: NowPlayingTopBarMode,
        val loginState: LoginUiState,
        val notesState: NotesChaptersUiState,
    )

    private data class ActiveMediaKey(
        val activeUuid: String?,
        val podcastUuid: String,
        val fallbackArtUrl: String?,
        val isLoggedIn: Boolean,
        val nonEInkMode: Boolean,
        val retryNonce: Long,
    )

    private val coreFlow = combine(
        combine(
            authStore.sessionFlow,
            appPreferences.nightModeSettingFlow,
            appPreferences.wifiOnlyDownloadsFlow,
            appPreferences.playbackSpeedFlow,
            appPreferences.darkAppIconFlow,
        ) { session, nightModeSetting, wifiOnly, speed, darkAppIcon ->
            CoreSnapshot(session, nightModeSetting, wifiOnly, speed, darkAppIcon)
        },
        appPreferences.launcherIconStyleFlow,
        appPreferences.nonEInkModeFlow,
        appPreferences.lightColorThemeFlow,
        appPreferences.darkColorThemeFlow,
    ) { core, launcherIconStyle, nonEInkMode, lightColorTheme, darkColorTheme ->
        core.copy(
            launcherIconStyle = launcherIconStyle,
            nonEInkMode = nonEInkMode,
            lightColorTheme = lightColorTheme,
            darkColorTheme = darkColorTheme,
        )
    }.distinctUntilChanged()

    private val mediaFlow = combine(
        syncCoordinator.queueFlow,
        syncCoordinator.nowPlayingFlow,
        syncCoordinator.feedFlow,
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

    private val localUiFlow = combine(
        _route,
        _selectedHomeTab,
        _topBarMode,
        _loginState,
        _notesState,
    ) { route, selectedHomeTab, topBarMode, loginState, notesState ->
        LocalUiSnapshot(route, selectedHomeTab, topBarMode, loginState, notesState)
    }.distinctUntilChanged()

    private val customFontStateFlow: StateFlow<CustomFontState> =
        customFontStore?.state ?: MutableStateFlow(CustomFontState())

    private val syncingFlagsFlow = combine(
        syncCoordinator.syncStatusFlow.map { it is SyncStatus.Syncing }.distinctUntilChanged(),
        syncCoordinator.isFeedSyncingFlow,
    ) { isSyncing, isFeedSyncing -> isSyncing to isFeedSyncing }.distinctUntilChanged()

    private val displayPrefsFlow = combine(
        appPreferences.kompaktPreviewModeFlow,
        appPreferences.muditaDisplayModeFlow,
        appPreferences.muditaKompaktModeFlow,
    ) { kompaktPreviewMode, muditaDisplayMode, muditaKompaktMode ->
        Triple(kompaktPreviewMode, muditaDisplayMode, muditaKompaktMode)
    }.distinctUntilChanged()

    private val initialNowPlaying = normalizeNowPlayingForUi(syncCoordinator.nowPlayingFlow.value)

    val uiState: StateFlow<PodcastsUiState> = combine(
        combine(
            coreFlow,
            mediaFlow,
            localUiFlow,
            displayPrefsFlow,
        ) { core, media, local, (kompaktPreviewMode, muditaDisplayMode, muditaKompaktMode) ->
            val isLoggedIn = core.session != null
            val effectiveRoute = if (!isLoggedIn) AppRoute.Login else local.route
            PodcastsUiState(
                isLoggedIn = isLoggedIn,
                session = core.session,
                route = effectiveRoute,
                nightModeSetting = core.nightModeSetting,
                darkAppIcon = core.darkAppIcon,
                launcherIconStyle = core.launcherIconStyle,
                nonEInkMode = core.nonEInkMode,
                lightColorTheme = core.lightColorTheme,
                darkColorTheme = core.darkColorTheme,
                wifiOnlyDownloads = core.wifiOnly,
                playbackSpeed = core.playbackSpeed,
                kompaktPreviewMode = kompaktPreviewMode,
                muditaKompaktMode = muditaKompaktMode,
                muditaDisplayMode = muditaDisplayMode,
                queue = media.queue,
                feedEpisodes = media.feedEpisodes,
                selectedHomeTab = local.selectedHomeTab,
                nowPlayingEpisode = media.nowPlaying,
                playbackState = media.playbackState,
                topBarMode = local.topBarMode,
                storageStats = media.storageStats,
                loginState = local.loginState,
                notesState = local.notesState,
            )
        },
        appPreferences.uiFontSelectionFlow,
        appPreferences.uiFontScalePercentFlow,
        customFontStateFlow,
        syncingFlagsFlow,
    ) { base, uiFontSelection, uiFontScalePercent, customFontState, (isSyncing, isFeedLoading) ->
        base.copy(
            uiFontSelection = uiFontSelection,
            uiFontScalePercent = uiFontScalePercent,
            userFonts = customFontState.userFonts,
            customFontGeneration = customFontState.generation,
            customFontFolderName = customFontState.folderName,
            isScanningCustomFonts = customFontState.isScanning,
            isSyncing = isSyncing,
            isFeedLoading = isFeedLoading,
        )
    }.stateIn(
        scope = viewModelScope,
        started = SharingStarted.Eagerly,
        initialValue = PodcastsUiState(
            isLoggedIn = authStore.isLoggedIn,
            session = authStore.currentSession,
            route = _route.value,
            nightModeSetting = appPreferences.nightModeSettingFlow.value,
            darkAppIcon = appPreferences.darkAppIconFlow.value,
            launcherIconStyle = appPreferences.launcherIconStyleFlow.value,
            nonEInkMode = appPreferences.nonEInkModeFlow.value,
            lightColorTheme = appPreferences.lightColorThemeFlow.value,
            darkColorTheme = appPreferences.darkColorThemeFlow.value,
            uiFontSelection = appPreferences.uiFontSelectionFlow.value,
            uiFontScalePercent = appPreferences.uiFontScalePercentFlow.value,
            userFonts = customFontStateFlow.value.userFonts,
            customFontGeneration = customFontStateFlow.value.generation,
            customFontFolderName = customFontStateFlow.value.folderName,
            isScanningCustomFonts = customFontStateFlow.value.isScanning,
            wifiOnlyDownloads = appPreferences.wifiOnlyDownloadsFlow.value,
            playbackSpeed = appPreferences.playbackSpeedFlow.value,
            kompaktPreviewMode = appPreferences.kompaktPreviewModeFlow.value,
            muditaKompaktMode = appPreferences.muditaKompaktModeFlow.value,
            muditaDisplayMode = appPreferences.muditaDisplayModeFlow.value,
            queue = normalizeQueueForUi(syncCoordinator.queueFlow.value),
            feedEpisodes = normalizeFeedForUi(syncCoordinator.feedFlow.value, initialNowPlaying?.uuid),
            selectedHomeTab = _selectedHomeTab.value,
            isFeedLoading = syncCoordinator.isFeedSyncingFlow.value,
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
                if (authStore.isLoggedIn && !hasUserNavigated && _route.value == AppRoute.Queue && queue.isNotEmpty()) {
                    _route.value = AppRoute.NowPlaying
                }
            }
        }

        // Reset Now Playing top bar mode whenever active episode changes; auto-load chapters/notes & artwork.
        viewModelScope.launch {
            combine(
                playerController.playbackStateFlow,
                syncCoordinator.nowPlayingFlow,
                authStore.sessionFlow,
                appPreferences.nonEInkModeFlow,
                _artworkRetryNonce,
            ) { playback, queueHead, session, nonEInkMode, retryNonce ->
                val activeUuid = playback.episodeUuid ?: queueHead?.uuid
                val podcastUuid = playback.podcastUuid.ifBlank { queueHead?.podcastUuid.orEmpty() }
                val fallbackArtUrl = queueHead?.takeIf { it.podcastUuid == podcastUuid }?.artworkUrl
                ActiveMediaKey(
                    activeUuid = activeUuid,
                    podcastUuid = podcastUuid,
                    fallbackArtUrl = fallbackArtUrl,
                    isLoggedIn = session != null,
                    nonEInkMode = nonEInkMode,
                    retryNonce = retryNonce,
                )
            }.distinctUntilChanged().collect { (activeUuid, podcastUuid, fallbackArtUrl, isLoggedIn, nonEInkMode, retryNonce) ->
                if (!isLoggedIn) {
                    lastObservedEpisodeUuid = null
                    hasUserNavigated = false
                    _route.value = AppRoute.Login
                    _selectedHomeTab.value = PodcastsHomeTab.UP_NEXT
                    _topBarMode.value = NowPlayingTopBarMode.Default
                    notesLoadJob?.cancel()
                    notesLoadJob = null
                    chaptersObserverJob?.cancel()
                    chaptersObserverJob = null
                    _notesState.value = NotesChaptersUiState()
                    artworkLoadJob?.cancel()
                    inFlightArtworkKey = null
                    loadedArtworkPodcastUuid = null
                    _artworkBitmap.value = "" to null
                    return@collect
                }
                if (activeUuid != lastObservedEpisodeUuid) {
                    lastObservedEpisodeUuid = activeUuid
                    _topBarMode.value = NowPlayingTopBarMode.Default
                    val currentRoute = _route.value
                    val nextEpisode = activeUuid?.let(::resolveEpisodeForUuid)
                    if (nextEpisode != null) {
                        when (currentRoute) {
                            is AppRoute.Chapters -> _route.value = AppRoute.Chapters(nextEpisode.uuid)
                            is AppRoute.Description -> _route.value = AppRoute.Description(nextEpisode.uuid)
                            else -> Unit
                        }
                        loadNotesAndChapters(nextEpisode)
                    } else {
                        notesLoadJob?.cancel()
                        notesLoadJob = null
                        chaptersObserverJob?.cancel()
                        chaptersObserverJob = null
                        _notesState.value = NotesChaptersUiState()
                        if (currentRoute is AppRoute.Chapters || currentRoute is AppRoute.Description) {
                            _route.value = AppRoute.Queue
                        }
                    }
                } else if (activeUuid != null && _notesState.value.episodeUuid != activeUuid) {
                    resolveEpisodeForUuid(activeUuid)?.let(::loadNotesAndChapters)
                }
                if (podcastUuid.isNotBlank()) {
                    val alreadyLoaded = podcastUuid == loadedArtworkPodcastUuid && nonEInkMode == loadedArtworkColorMode
                    if (!alreadyLoaded) {
                        val requestKey = ArtworkLoadKey(
                            podcastUuid = podcastUuid,
                            fallbackArtUrl = fallbackArtUrl,
                            nonEInkMode = nonEInkMode,
                            retryNonce = retryNonce,
                        )
                        if (requestKey != inFlightArtworkKey || artworkLoadJob?.isActive != true) {
                            artworkLoadJob?.cancel()
                            inFlightArtworkKey = requestKey
                            val cachedBmp = cachedArtworkLookup(podcastUuid)
                            if (cachedBmp != null) {
                                inFlightArtworkKey = null
                                loadedArtworkPodcastUuid = podcastUuid
                                loadedArtworkColorMode = nonEInkMode
                                _artworkBitmap.value = podcastUuid to cachedBmp
                            } else {
                                loadedArtworkPodcastUuid = null
                                _artworkBitmap.value = podcastUuid to null
                                artworkLoadJob = viewModelScope.launch {
                                    val bmp = runCatching { artworkLoader(podcastUuid, fallbackArtUrl) }.getOrNull()
                                    if (inFlightArtworkKey == requestKey) {
                                        inFlightArtworkKey = null
                                        if (bmp != null) {
                                            loadedArtworkPodcastUuid = podcastUuid
                                            loadedArtworkColorMode = nonEInkMode
                                        } else {
                                            loadedArtworkPodcastUuid = null
                                        }
                                        _artworkBitmap.value = podcastUuid to bmp
                                    }
                                }
                            }
                        }
                    }
                } else {
                    artworkLoadJob?.cancel()
                    inFlightArtworkKey = null
                    loadedArtworkPodcastUuid = null
                    _artworkBitmap.value = "" to null
                }
            }
        }

        // Retry missing artwork automatically when connectivity recovers or sync succeeds.
        networkMonitor?.let { monitor ->
            viewModelScope.launch {
                monitor.networkStateFlow.drop(1).collect { state ->
                    if (state.isConnected) {
                        retryMissingArtworkIfNeeded()
                    }
                }
            }
        }

        viewModelScope.launch {
            syncCoordinator.syncStatusFlow.drop(1).collect { status ->
                if (status is SyncStatus.Synced) {
                    retryMissingArtworkIfNeeded()
                }
            }
        }
    }

    private fun retryMissingArtworkIfNeeded() {
        if (!authStore.isLoggedIn || artworkLoadJob?.isActive == true) return
        val playback = playerController.playbackStateFlow.value
        val queueHead = syncCoordinator.nowPlayingFlow.value
        val podcastUuid = playback.podcastUuid.ifBlank { queueHead?.podcastUuid.orEmpty() }
        if (podcastUuid.isBlank()) return
        val currentColorMode = appPreferences.nonEInkModeFlow.value
        val alreadyLoaded = podcastUuid == loadedArtworkPodcastUuid &&
            currentColorMode == loadedArtworkColorMode
        if (!alreadyLoaded) {
            _artworkRetryNonce.update { it + 1L }
        }
    }

    // =========================================================================
    // Navigation & Lifecycle
    // =========================================================================

    fun onForegroundStart() {
        if (authStore.isLoggedIn) {
            syncCoordinator.triggerSyncAsync(silent = true, forceEpisodeReconcile = true)
            retryMissingArtworkIfNeeded()
        }
    }

    fun onBackgroundPollSync() {
        if (authStore.isLoggedIn) {
            syncCoordinator.triggerSyncAsync(silent = true)
        }
    }

    fun syncNow() {
        if (authStore.isLoggedIn) {
            syncCoordinator.triggerSyncAsync(silent = false, forceFeed = true)
            retryMissingArtworkIfNeeded()
        }
    }

    fun openQueue() {
        hasUserNavigated = true
        _topBarMode.value = NowPlayingTopBarMode.Default
        _route.value = AppRoute.Queue
    }

    fun openNowPlaying() {
        hasUserNavigated = true
        _route.value = AppRoute.NowPlaying
        retryMissingArtworkIfNeeded()
    }

    private fun returnToTarget(route: AppRoute): AppRoute = when (route) {
        is AppRoute.Settings -> route.returnTo
        is AppRoute.UiFontPicker -> route.returnTo
        is AppRoute.DevSettings -> route.returnTo
        else -> route
    }

    private fun sanitizeReturnRoute(route: AppRoute): AppRoute =
        sanitizePodcastsReturnRoute(route)

    fun openSettings() {
        hasUserNavigated = true
        _route.value = AppRoute.Settings(returnTo = returnToTarget(_route.value))
    }

    fun openUiFontPicker() {
        hasUserNavigated = true
        val returnTarget = returnToTarget(_route.value)
        _route.value = AppRoute.UiFontPicker(returnTo = returnTarget)
    }

    fun openDevSettings() {
        hasUserNavigated = true
        val returnTarget = returnToTarget(_route.value)
        refreshStorageStats()
        _route.value = AppRoute.DevSettings(returnTo = returnTarget)
    }

    fun openChapters() {
        val targetEpisode = currentActiveEpisode() ?: return
        hasUserNavigated = true
        _topBarMode.value = NowPlayingTopBarMode.Default
        _route.value = AppRoute.Chapters(episodeUuid = targetEpisode.uuid)
        ensureNotesAndChaptersLoaded(targetEpisode)
    }

    fun openDescription() {
        val targetEpisode = currentActiveEpisode() ?: return
        hasUserNavigated = true
        _topBarMode.value = NowPlayingTopBarMode.Default
        _route.value = AppRoute.Description(episodeUuid = targetEpisode.uuid)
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
        val current = _route.value
        return when (current) {
            AppRoute.Login -> false
            is AppRoute.Chapters, is AppRoute.Description -> {
                _route.value = AppRoute.NowPlaying
                true
            }
            is AppRoute.Settings -> {
                _route.value = sanitizeReturnRoute(current.returnTo)
                true
            }
            is AppRoute.UiFontPicker -> {
                _route.value = AppRoute.Settings(returnTo = sanitizeReturnRoute(current.returnTo))
                true
            }
            is AppRoute.DevSettings -> {
                _route.value = AppRoute.Settings(returnTo = sanitizeReturnRoute(current.returnTo))
                true
            }
            AppRoute.NowPlaying -> {
                if (_topBarMode.value != NowPlayingTopBarMode.Default) {
                    _topBarMode.value = NowPlayingTopBarMode.Default
                    true
                } else {
                    _route.value = AppRoute.Queue
                    true
                }
            }
            AppRoute.Queue -> false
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
                    val hasQueue = syncCoordinator.queueFlow.value.isNotEmpty() ||
                        withTimeoutOrNull(400L) {
                            syncCoordinator.queueFlow.first { it.isNotEmpty() }
                        } != null
                    _route.value = if (hasQueue) AppRoute.NowPlaying else AppRoute.Queue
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
            syncCoordinator.signOut()
            _route.value = AppRoute.Login
        }
    }

    // =========================================================================
    // Playback & Queue Actions
    // =========================================================================

    fun togglePlayPause() {
        playerController.togglePlayPause()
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
        if (tab == PodcastsHomeTab.FEED && authStore.isLoggedIn) {
            syncCoordinator.refreshFeedIfStaleAsync()
        }
    }

    fun onQueueEpisodeClicked(episode: QueuedEpisodeEntity) {
        hasUserNavigated = true
        val currentIndexZeroUuid = syncCoordinator.queueFlow.value.firstOrNull()?.uuid
        if (episode.uuid == currentIndexZeroUuid) {
            val pb = playerController.playbackStateFlow.value
            if (!pb.isPlaying && !pb.isBuffering) {
                playerController.play()
            }
            _route.value = AppRoute.NowPlaying
        } else {
            viewModelScope.launch {
                playerController.playEpisode(episode.uuid)
            }
            _route.value = AppRoute.NowPlaying
        }
    }

    fun onFeedEpisodeClicked(episode: FeedEpisodeEntity) {
        hasUserNavigated = true
        val head = syncCoordinator.queueFlow.value.firstOrNull()
        val storedFeed = syncCoordinator.feedFlow.value.firstOrNull { it.uuid == episode.uuid }
        val isCompleted = (head?.takeIf { it.uuid == episode.uuid }?.playingStatus
            ?: storedFeed?.playingStatus
            ?: episode.playingStatus) == EpisodePlayingStatus.COMPLETED.code
        if (head?.uuid == episode.uuid && !isCompleted) {
            val pb = playerController.playbackStateFlow.value
            if (!pb.isPlaying && !pb.isBuffering) {
                playerController.play()
            }
            _route.value = AppRoute.NowPlaying
        } else {
            viewModelScope.launch {
                playerController.playFeedEpisode(episode)
            }
            _route.value = AppRoute.NowPlaying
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
        _route.value = AppRoute.NowPlaying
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
                    )
                }
        }
    }
}
