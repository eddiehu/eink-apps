package com.epod.podcasts

import android.content.res.Configuration
import android.graphics.Bitmap
import android.os.Bundle
import android.os.SystemClock
import android.view.autofill.AutofillManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Size
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.core.view.WindowInsetsControllerCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.repeatOnLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import com.epod.eink.preview.KompaktPreviewMode
import com.epod.eink.system.MuditaDisplayModeController
import com.epod.eink.ui.components.BindMuditaDisplayMode
import com.epod.eink.ui.components.EInkAppearanceScreen
import com.epod.eink.ui.components.EInkDevSettingsScreen
import com.epod.eink.ui.components.EInkPushNavigationHost
import com.epod.eink.ui.components.EInkUiFontPickerScreen
import com.epod.eink.ui.components.KompaktPreviewContainer
import com.epod.eink.ui.components.computeNonImmersiveCutoutInsetsPx
import com.epod.eink.ui.components.eInkPollIntervalMs
import com.epod.eink.ui.components.enableEInkEdgeToEdge
import com.epod.eink.ui.components.formatCustomFontFolderSubtitle
import com.epod.eink.ui.components.rememberCustomFontFolderLauncher
import com.epod.eink.ui.components.rememberDisplayCutoutState
import com.epod.eink.ui.components.rememberEInkShellCutoutInsets
import com.epod.eink.ui.components.rememberIsScreenInteractive
import com.epod.eink.ui.font.EInkFontCatalog
import com.epod.eink.ui.font.formatUiFontSelectionSummary
import com.epod.eink.ui.theme.EInkBootstrapSplash
import com.epod.eink.ui.theme.EInkTheme
import com.epod.eink.ui.theme.LocalEInkAnimationsEnabled
import com.epod.podcasts.data.toQueueCandidate
import com.epod.podcasts.ui.AppRoute
import com.epod.podcasts.ui.PodcastsUiState
import com.epod.podcasts.ui.PodcastsViewModel
import com.epod.podcasts.ui.components.EInkFormatters
import com.epod.podcasts.ui.isPodcastsRootRoute
import com.epod.podcasts.ui.resolvePodcastsPushParent
import com.epod.podcasts.ui.sanitizePodcastsReturnRoute
import com.epod.podcasts.ui.screens.EInkPlayerHost
import com.epod.podcasts.ui.screens.EpisodeDetailScreen
import com.epod.podcasts.ui.screens.LoginScreen
import com.epod.podcasts.ui.screens.PodcastDetailScreen
import com.epod.podcasts.ui.screens.PodcastPlayerSheetHost
import com.epod.podcasts.ui.screens.QueueScreen
import com.epod.podcasts.ui.screens.SettingsScreen
import com.epod.podcasts.ui.screens.isPlayerSheetRoute
import com.epod.podcasts.ui.screens.resolveEffectivePlayerRoute
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive

class MainActivity : ComponentActivity() {

    private var muditaDisplayModeController: MuditaDisplayModeController? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        val activityCreateRealtimeMs = SystemClock.elapsedRealtime()
        super.onCreate(savedInstanceState)
        enableEInkEdgeToEdge()

        val container = (application as PodcastsApplication).container
        container.prewarmAsync()
        val displayModeController = MuditaDisplayModeController(
            activity = this,
            initialEnabled = !container.bootstrapNonEInkModeFlow.value,
            preferredMode = container.bootstrapMuditaDisplayModeFlow.value,
            initialKompaktModeEnabled = container.bootstrapMuditaKompaktModeFlow.value,
        )
        muditaDisplayModeController = displayModeController
        val viewModelFactory = PodcastsViewModel.Factory.fromContainer(container)
        val applySystemBars: (Boolean, Int) -> Unit = { nightMode, backgroundArgb ->
            @Suppress("DEPRECATION")
            run {
                window.statusBarColor = android.graphics.Color.TRANSPARENT
                window.navigationBarColor = backgroundArgb
            }
            val controller = WindowInsetsControllerCompat(window, window.decorView)
            controller.isAppearanceLightStatusBars = !nightMode
            controller.isAppearanceLightNavigationBars = !nightMode
        }

        setContent {
            val isCoreReady by container.isCoreReadyFlow.collectAsStateWithLifecycle()
            if (!isCoreReady) {
                val bootstrapNightMode by container.bootstrapNightModeFlow.collectAsStateWithLifecycle()
                val bootstrapNonEInkMode by container.bootstrapNonEInkModeFlow.collectAsStateWithLifecycle()
                val bootstrapMuditaDisplayMode by container.bootstrapMuditaDisplayModeFlow.collectAsStateWithLifecycle()
                val bootstrapMuditaKompaktMode by container.bootstrapMuditaKompaktModeFlow.collectAsStateWithLifecycle()
                val bootstrapLightTheme by container.bootstrapLightColorThemeFlow.collectAsStateWithLifecycle()
                val bootstrapDarkTheme by container.bootstrapDarkColorThemeFlow.collectAsStateWithLifecycle()
                LaunchedEffect(bootstrapNonEInkMode, bootstrapMuditaDisplayMode, bootstrapMuditaKompaktMode) {
                    displayModeController.setKompaktModeEnabled(bootstrapMuditaKompaktMode)
                    displayModeController.setEnabled(!bootstrapNonEInkMode)
                    displayModeController.setPreferredMode(bootstrapMuditaDisplayMode)
                }
                EInkBootstrapSplash(
                    nightModeSetting = bootstrapNightMode,
                    nonEInkMode = bootstrapNonEInkMode,
                    lightColorTheme = bootstrapLightTheme,
                    darkColorTheme = bootstrapDarkTheme,
                    onApplySystemBars = applySystemBars,
                )
            } else {
                val viewModel: PodcastsViewModel = viewModel(factory = viewModelFactory)
                PodcastsAppShell(
                    viewModel = viewModel,
                    muditaDisplayModeController = displayModeController,
                    onFirstFrameDrawn = {
                        PodcastsApplication.recordColdStartFullyDrawn(activityCreateRealtimeMs)
                        runCatching { reportFullyDrawn() }
                    },
                    onApplySystemBars = applySystemBars,
                )
            }
        }
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        muditaDisplayModeController?.onWindowFocusChanged(hasFocus)
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        muditaDisplayModeController?.onConfigurationChanged()
    }
}

@Composable
private fun PodcastsAppShell(
    viewModel: PodcastsViewModel,
    muditaDisplayModeController: MuditaDisplayModeController,
    onFirstFrameDrawn: () -> Unit,
    onApplySystemBars: (nightMode: Boolean, backgroundArgb: Int) -> Unit,
) {
    val state by viewModel.uiState.collectAsStateWithLifecycle()
    val artworkBitmap by viewModel.artworkBitmapFlow.collectAsStateWithLifecycle()
    val lifecycleOwner = LocalLifecycleOwner.current
    val view = LocalView.current
    val isScreenInteractive = rememberIsScreenInteractive()
    val eInkDisplayDiagnosticsSummary by muditaDisplayModeController.diagnosticsSummaryFlow.collectAsStateWithLifecycle()
    val pickCustomFontFolder = rememberCustomFontFolderLauncher(viewModel::selectCustomFontFolder)
    var previousRoute by remember { mutableStateOf(state.route) }

    BindMuditaDisplayMode(
        controller = muditaDisplayModeController,
        nonEInkMode = state.nonEInkMode,
        isScreenInteractive = isScreenInteractive,
        preferredMode = state.muditaDisplayMode,
        kompaktModeEnabled = state.muditaKompaktMode,
    )

    // Commit Android Autofill session when sign-in transitions away from LoginScreen
    LaunchedEffect(state.route, state.isLoggedIn) {
        if (shouldCommitAutofillOnRouteChange(previousRoute, state.route, state.isLoggedIn)) {
            runCatching {
                view.context.getSystemService(AutofillManager::class.java)?.commit()
            }
        }
        previousRoute = state.route
    }

    // Report exact Time-To-Full-Display once the first UI frame completes layout & composition
    LaunchedEffect(Unit) {
        withFrameNanos { }
        onFirstFrameDrawn()
    }

    // Trigger immediate sync on foreground start
    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_START) {
                viewModel.onForegroundStart()
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    // Lightweight 60-second queue reconciliation loop ONLY while app UI is RESUMED and screen is interactive
    LaunchedEffect(lifecycleOwner, state.isLoggedIn, isScreenInteractive) {
        if (!state.isLoggedIn || !isScreenInteractive) return@LaunchedEffect
        lifecycleOwner.lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            while (isActive) {
                delay(FOREGROUND_SYNC_POLL_MS)
                viewModel.onBackgroundPollSync()
            }
        }
    }

    val activeEpisodeUuid = state.playbackState.episodeUuid ?: state.nowPlayingEpisode?.uuid
    val activeChapters = state.notesState
        .takeIf { activeEpisodeUuid != null && it.episodeUuid == activeEpisodeUuid }
        ?.chapters
        .orEmpty()
    val shouldPollPlaybackPosition = shouldPollPlaybackPosition(
        isScreenInteractive = isScreenInteractive,
        route = state.route,
        hasActiveChapters = activeChapters.isNotEmpty(),
    )

    // Awake-only playback position ticker: 5s in E-Ink mode, 1s in non-E-Ink mode (0 Hz when paused/bg/screen-off)
    LaunchedEffect(
        lifecycleOwner,
        shouldPollPlaybackPosition,
        state.playbackState.isPlaying,
        activeEpisodeUuid,
        state.nonEInkMode,
    ) {
        if (!shouldPollPlaybackPosition) return@LaunchedEffect
        val pollIntervalMs = eInkPollIntervalMs(
            nonEInkMode = state.nonEInkMode,
            eInkIntervalMs = POSITION_POLL_INTERVAL_MS,
        )
        lifecycleOwner.lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            viewModel.refreshPlaybackPosition()
            if (!state.playbackState.isPlaying) return@repeatOnLifecycle
            while (isActive) {
                delay(pollIntervalMs)
                viewModel.refreshPlaybackPosition()
            }
        }
    }

    EInkTheme(
        nightModeSetting = state.nightModeSetting,
        nonEInkMode = state.nonEInkMode,
        lightColorTheme = state.lightColorTheme,
        darkColorTheme = state.darkColorTheme,
        uiFontSelection = state.uiFontSelection,
        userFonts = state.userFonts,
        customFontGeneration = state.customFontGeneration,
        uiFontScalePercent = state.uiFontScalePercent,
    ) {
        val colors = EInkTheme.colors
        val bgArgb = colors.background.toArgb()

        LaunchedEffect(colors.isNightMode, bgArgb) {
            onApplySystemBars(colors.isNightMode, bgArgb)
        }

        BackHandler(enabled = state.route != AppRoute.Login && state.route != AppRoute.Queue) {
            viewModel.navigateBack()
        }

        val hostDensity = LocalDensity.current
        val cutoutState = rememberDisplayCutoutState()
        val nonImmersiveCutout = computeNonImmersiveCutoutInsetsPx(
            effectiveEdgeInsets = cutoutState.snapshot.effectiveEdgeInsets,
            bufferPx = with(hostDensity) { 6.dp.roundToPx() },
        )
        val appliedHorizontalCutoutDp = with(hostDensity) { nonImmersiveCutout.horizontalPx.toDp() }
        val shellCutoutInsets = rememberEInkShellCutoutInsets(cutoutState = cutoutState)
        val style = EInkTheme.style
        val statusBarTopPx = shellCutoutInsets.getTop(hostDensity)
        val paintStatusBarSurface = style.isTonal &&
            state.kompaktPreviewMode == KompaktPreviewMode.OFF &&
            state.route != AppRoute.Login &&
            statusBarTopPx > 0

        Box(
            modifier = Modifier
                .fillMaxSize()
                .drawBehind {
                    drawRect(colors.background)
                    if (paintStatusBarSurface) {
                        drawRect(
                            color = colors.surface,
                            size = Size(size.width, statusBarTopPx.toFloat()),
                        )
                    }
                },
        ) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .windowInsetsPadding(shellCutoutInsets)
                    .imePadding(),
            ) {
                KompaktPreviewContainer(
                    mode = state.kompaktPreviewMode,
                    onExitPreview = { viewModel.setKompaktPreviewMode(KompaktPreviewMode.OFF) },
                ) {
                val animationsEnabled = LocalEInkAnimationsEnabled.current
                if (state.route == AppRoute.Login) {
                    LoginScreen(
                        loginState = state.loginState,
                        onSignIn = viewModel::signIn,
                        onInputChanged = viewModel::clearLoginError,
                    )
                } else if (animationsEnabled) {
                    val shellRoute = toAnimatedShellRoute(state.route)
                    EInkPushNavigationHost(
                        currentKey = shellRoute,
                        parentKey = ::resolveAnimatedShellParent,
                        isRootKey = { it == PodcastsAnimatedShellRoute.Main },
                        onBack = { viewModel.navigateBack() },
                        modifier = Modifier.fillMaxSize(),
                    ) { activeShellRoute ->
                        when (activeShellRoute) {
                            PodcastsAnimatedShellRoute.Main -> {
                                val isPlayerExpanded = isPlayerSheetRoute(resolveEffectivePlayerRoute(state.route))
                                var frozenBrowseStack by remember { mutableStateOf(state.browseStack) }
                                if (!isPlayerExpanded) {
                                    frozenBrowseStack = state.browseStack
                                }
                                PodcastPlayerSheetHost(
                                    route = state.route,
                                    playbackState = state.playbackState,
                                    nowPlayingEpisode = state.nowPlayingEpisode,
                                    notesState = state.notesState,
                                    isLoggedIn = state.isLoggedIn,
                                    playbackSpeed = state.playbackSpeed,
                                    topBarMode = state.topBarMode,
                                    artworkBitmap = artworkBitmap,
                                    onExpandToNowPlaying = viewModel::openNowPlaying,
                                    onCollapseToQueue = viewModel::collapsePlayerSheet,
                                    onOpenChapters = viewModel::openChapters,
                                    onOpenDescription = viewModel::openDescription,
                                    onPreloadNotesAndChapters = viewModel::preloadNotesAndChaptersForActiveEpisode,
                                    onResetTopBarMode = viewModel::resetTopBarMode,
                                    onChapterOrTimestampClick = viewModel::seekToTimestampAndReturnToPlayer,
                                    onTogglePlayPause = viewModel::togglePlayPause,
                                    onSkipBack15s = viewModel::skipBack15s,
                                    onSkipForward30s = viewModel::skipForward30s,
                                    onPreviousChapter = viewModel::skipToPreviousChapter,
                                    onNextChapter = viewModel::skipToNextChapter,
                                    onSeekTo = viewModel::seekTo,
                                    onSpeedButtonClicked = viewModel::onSpeedButtonClicked,
                                    onSpeedSelected = viewModel::onSpeedSelected,
                                    onMarkPlayedClicked = viewModel::onMarkPlayedClicked,
                                    onConfirmMarkPlayed = viewModel::onConfirmMarkPlayed,
                                    onCancelMarkPlayed = viewModel::onCancelMarkPlayed,
                                    appliedHorizontalCutoutDp = appliedHorizontalCutoutDp,
                                    nonEInkMode = state.nonEInkMode,
                                ) { miniPlayerDragModifier ->
                                    EInkPushNavigationHost(
                                        currentKey = frozenBrowseStack,
                                        parentKey = { stack -> if (stack.size > 1) stack.dropLast(1) else null },
                                        isRootKey = { it.size <= 1 },
                                        onBack = { viewModel.navigateBack() },
                                        swipeBackEnabled = !isPlayerExpanded,
                                        modifier = Modifier.fillMaxSize(),
                                    ) { stack ->
                                        when (val browseRoute = stack.lastOrNull() ?: AppRoute.Queue) {
                                            AppRoute.Queue -> {
                                                PodcastsQueueContent(
                                                    state = state,
                                                    viewModel = viewModel,
                                                    artworkBitmap = artworkBitmap,
                                                    appliedHorizontalCutoutDp = appliedHorizontalCutoutDp,
                                                    pinnedBarModifier = miniPlayerDragModifier,
                                                )
                                            }

                                            is AppRoute.PodcastDetail -> {
                                                PodcastsPodcastDetailContent(
                                                    podcastUuid = browseRoute.podcastUuid,
                                                    state = state,
                                                    viewModel = viewModel,
                                                    artworkBitmap = artworkBitmap,
                                                    appliedHorizontalCutoutDp = appliedHorizontalCutoutDp,
                                                    pinnedBarModifier = miniPlayerDragModifier,
                                                )
                                            }

                                            is AppRoute.EpisodeDetail -> {
                                                PodcastsEpisodeDetailContent(
                                                    state = state,
                                                    viewModel = viewModel,
                                                    artworkBitmap = artworkBitmap,
                                                    appliedHorizontalCutoutDp = appliedHorizontalCutoutDp,
                                                    pinnedBarModifier = miniPlayerDragModifier,
                                                )
                                            }
                                        }
                                    }
                                }
                            }

                            is PodcastsAnimatedShellRoute.Settings -> {
                                PodcastsSettingsContent(
                                    state = state,
                                    viewModel = viewModel,
                                    appliedHorizontalCutoutDp = appliedHorizontalCutoutDp,
                                )
                            }

                            is PodcastsAnimatedShellRoute.AppearanceSettings -> {
                                PodcastsAppearanceContent(
                                    state = state,
                                    viewModel = viewModel,
                                    appliedHorizontalCutoutDp = appliedHorizontalCutoutDp,
                                    showMuditaDisplayMode = state.muditaKompaktMode,
                                )
                            }

                            is PodcastsAnimatedShellRoute.UiFontPicker -> {
                                PodcastsUiFontPickerContent(
                                    state = state,
                                    viewModel = viewModel,
                                    pickCustomFontFolder = pickCustomFontFolder,
                                )
                            }

                            is PodcastsAnimatedShellRoute.DevSettings -> {
                                PodcastsDevSettingsContent(
                                    state = state,
                                    viewModel = viewModel,
                                    eInkDisplayDiagnosticsSummary = eInkDisplayDiagnosticsSummary,
                                )
                            }
                        }
                    }
                } else {
                EInkPushNavigationHost(
                    currentKey = state.route,
                    parentKey = ::resolvePodcastsPushParent,
                    isRootKey = ::isPodcastsRootRoute,
                    onBack = { viewModel.navigateBack() },
                    modifier = Modifier.fillMaxSize(),
                ) { route ->
                when (route) {
                    AppRoute.Login -> Unit

                    is AppRoute.Chapters,
                    AppRoute.NowPlaying,
                    is AppRoute.Description -> {
                        EInkPlayerHost(
                            route = route,
                            playbackState = state.playbackState,
                            nowPlayingEpisode = state.nowPlayingEpisode,
                            notesState = state.notesState,
                            isLoggedIn = state.isLoggedIn,
                            playbackSpeed = state.playbackSpeed,
                            topBarMode = state.topBarMode,
                            artworkBitmap = artworkBitmap,
                            onOpenQueue = viewModel::collapsePlayerSheet,
                            onOpenNowPlaying = viewModel::openNowPlaying,
                            onOpenChapters = viewModel::openChapters,
                            onOpenDescription = viewModel::openDescription,
                            onChapterOrTimestampClick = viewModel::seekToTimestampAndReturnToPlayer,
                            onTogglePlayPause = viewModel::togglePlayPause,
                            onSkipBack15s = viewModel::skipBack15s,
                            onSkipForward30s = viewModel::skipForward30s,
                            onPreviousChapter = viewModel::skipToPreviousChapter,
                            onNextChapter = viewModel::skipToNextChapter,
                            onSeekTo = viewModel::seekTo,
                            onSpeedButtonClicked = viewModel::onSpeedButtonClicked,
                            onSpeedSelected = viewModel::onSpeedSelected,
                            onMarkPlayedClicked = viewModel::onMarkPlayedClicked,
                            onConfirmMarkPlayed = viewModel::onConfirmMarkPlayed,
                            onCancelMarkPlayed = viewModel::onCancelMarkPlayed,
                            appliedHorizontalCutoutDp = appliedHorizontalCutoutDp,
                            nonEInkMode = state.nonEInkMode,
                        )
                    }

                    AppRoute.Queue -> {
                        PodcastsQueueContent(
                            state = state,
                            viewModel = viewModel,
                            artworkBitmap = artworkBitmap,
                            appliedHorizontalCutoutDp = appliedHorizontalCutoutDp,
                        )
                    }

                    is AppRoute.PodcastDetail -> {
                        PodcastsPodcastDetailContent(
                            podcastUuid = route.podcastUuid,
                            state = state,
                            viewModel = viewModel,
                            artworkBitmap = artworkBitmap,
                            appliedHorizontalCutoutDp = appliedHorizontalCutoutDp,
                        )
                    }

                    is AppRoute.EpisodeDetail -> {
                        PodcastsEpisodeDetailContent(
                            state = state,
                            viewModel = viewModel,
                            artworkBitmap = artworkBitmap,
                            appliedHorizontalCutoutDp = appliedHorizontalCutoutDp,
                        )
                    }

                    is AppRoute.Settings -> {
                        PodcastsSettingsContent(
                            state = state,
                            viewModel = viewModel,
                            appliedHorizontalCutoutDp = appliedHorizontalCutoutDp,
                        )
                    }

                    is AppRoute.AppearanceSettings -> {
                        PodcastsAppearanceContent(
                            state = state,
                            viewModel = viewModel,
                            appliedHorizontalCutoutDp = appliedHorizontalCutoutDp,
                            showMuditaDisplayMode = state.muditaKompaktMode,
                        )
                    }

                    is AppRoute.UiFontPicker -> {
                        PodcastsUiFontPickerContent(
                            state = state,
                            viewModel = viewModel,
                            pickCustomFontFolder = pickCustomFontFolder,
                        )
                    }

                    is AppRoute.DevSettings -> {
                        PodcastsDevSettingsContent(
                            state = state,
                            viewModel = viewModel,
                            eInkDisplayDiagnosticsSummary = eInkDisplayDiagnosticsSummary,
                        )
                    }
                }
                }
                }
            }
            }
        }
    }
}

@Composable
private fun PodcastsQueueContent(
    state: PodcastsUiState,
    viewModel: PodcastsViewModel,
    artworkBitmap: Bitmap?,
    appliedHorizontalCutoutDp: Dp,
    pinnedBarModifier: Modifier = Modifier,
) {
    val nowPlayingPodcastTitle = state.playbackState.podcastTitle
        .ifBlank { state.nowPlayingEpisode?.podcastTitle.orEmpty() }
    val playbackDurationMs = state.playbackState.durationMs.takeIf { it > 0L }
        ?: ((state.nowPlayingEpisode?.durationSec ?: 0L) * 1000L)
    QueueScreen(
        queue = state.queue,
        nowPlayingTitle = state.playbackState.episodeTitle,
        isPlaying = state.playbackState.isPlaying || state.playbackState.isBuffering,
        selectedTab = state.selectedHomeTab,
        feedEpisodes = state.feedEpisodes,
        isFeedLoading = state.isFeedLoading,
        isFeedLoadingMore = state.isFeedLoadingMore,
        canLoadMoreFeed = state.canLoadMoreFeed,
        feedBackfillError = state.feedBackfillError,
        subscribedPodcasts = state.subscribedPodcasts,
        isPodcastsSyncing = state.isSubscribedPodcastsSyncing,
        podcastsLayoutMode = state.podcastsLayoutMode,
        podcastsSortOrder = state.podcastsSortOrder,
        podcastsShowTitles = state.podcastsShowTitles,
        nonEInkMode = state.nonEInkMode,
        isSyncing = state.isSyncing,
        artworkBitmap = artworkBitmap,
        nowPlayingPodcastTitle = nowPlayingPodcastTitle,
        playbackPositionMs = state.playbackState.positionMs,
        playbackDurationMs = playbackDurationMs,
        actionToastEvents = viewModel.actionToastEvents,
        cachedThumbnailLookup = viewModel::peekCachedThumbnailOrNull,
        thumbnailLoader = viewModel::loadThumbnailBitmap,
        artworkVersion = state.artworkVersion,
        onSelectTab = viewModel::selectHomeTab,
        onSyncNow = viewModel::syncNow,
        onOpenSettings = viewModel::openSettings,
        onPodcastClicked = { pod ->
            viewModel.openPodcastDetail(pod.uuid, pod.title, pod.author)
        },
        onSetPodcastsLayoutMode = viewModel::setPodcastsLayoutMode,
        onSetPodcastsSortOrder = viewModel::setPodcastsSortOrder,
        onSetPodcastsShowTitles = viewModel::setPodcastsShowTitles,
        onEpisodeClicked = viewModel::onQueueEpisodeClicked,
        onFeedEpisodeClicked = viewModel::onFeedEpisodeClicked,
        onLoadMoreFeed = { viewModel.loadMoreFeedEpisodes(retry = false) },
        onRetryLoadMoreFeed = { viewModel.loadMoreFeedEpisodes(retry = true) },
        onPlayQueueEpisodeNow = viewModel::onPlayQueueEpisodeNow,
        onPlayFeedEpisodeNow = viewModel::onPlayFeedEpisodeNow,
        onPlayFeedNext = viewModel::onPlayFeedNext,
        onPlayFeedLast = viewModel::onPlayFeedLast,
        onPlayUpNextNext = viewModel::onPlayUpNextNext,
        onPlayUpNextLast = viewModel::onPlayUpNextLast,
        onRemoveFromUpNext = viewModel::onRemoveFromUpNext,
        onMoveUpNextEpisodeBy = viewModel::onMoveUpNextEpisodeBy,
        onReorderUpNext = viewModel::onReorderUpNext,
        onOpenNowPlaying = viewModel::openNowPlaying,
        onTogglePlayPause = viewModel::togglePlayPause,
        appliedHorizontalCutoutDp = appliedHorizontalCutoutDp,
        pinnedBarModifier = pinnedBarModifier,
    )
}

@Composable
private fun PodcastsPodcastDetailContent(
    podcastUuid: String,
    state: PodcastsUiState,
    viewModel: PodcastsViewModel,
    artworkBitmap: Bitmap?,
    appliedHorizontalCutoutDp: Dp,
    pinnedBarModifier: Modifier = Modifier,
) {
    val nowPlayingPodcastTitle = state.playbackState.podcastTitle
        .ifBlank { state.nowPlayingEpisode?.podcastTitle.orEmpty() }
    val playbackDurationMs = state.playbackState.durationMs.takeIf { it > 0L }
        ?: ((state.nowPlayingEpisode?.durationSec ?: 0L) * 1000L)
    val queuedUuids = remember(state.queue) { state.queue.mapTo(HashSet(state.queue.size)) { it.uuid } }

    PodcastDetailScreen(
        podcastUuid = podcastUuid,
        detailState = state.podcastDetailState,
        queue = state.queue,
        nowPlayingTitle = state.playbackState.episodeTitle,
        nowPlayingPodcastTitle = nowPlayingPodcastTitle,
        isPlaying = state.playbackState.isPlaying || state.playbackState.isBuffering,
        nonEInkMode = state.nonEInkMode,
        artworkBitmap = artworkBitmap,
        playbackPositionMs = state.playbackState.positionMs,
        playbackDurationMs = playbackDurationMs,
        onBack = { viewModel.navigateBack() },
        onOpenSettings = viewModel::openSettings,
        onRefresh = { viewModel.refreshPodcastDetail(podcastUuid) },
        onEpisodeClicked = viewModel::openEpisodeDetail,
        onPlayEpisodeNow = { ep -> viewModel.onPlayCandidateNow(ep.toQueueCandidate()) },
        onPlayEpisodeNext = { ep ->
            viewModel.onPlayCandidateNext(ep.toQueueCandidate(), alreadyQueued = ep.uuid in queuedUuids)
        },
        onPlayEpisodeLast = { ep ->
            viewModel.onPlayCandidateLast(ep.toQueueCandidate(), alreadyQueued = ep.uuid in queuedUuids)
        },
        onOpenNowPlaying = viewModel::openNowPlaying,
        onTogglePlayPause = viewModel::togglePlayPause,
        onToggleSortOrder = viewModel::togglePodcastDetailSortOrder,
        cachedThumbnailLookup = viewModel::peekCachedThumbnailOrNull,
        thumbnailLoader = viewModel::loadThumbnailBitmap,
        cachedArtworkLookup = viewModel::peekCachedArtwork,
        artworkLoader = viewModel::loadArtworkBitmap,
        artworkVersion = state.artworkVersion,
        actionToastEvents = viewModel.actionToastEvents,
        appliedHorizontalCutoutDp = appliedHorizontalCutoutDp,
        pinnedBarModifier = pinnedBarModifier,
    )
}

@Composable
private fun PodcastsEpisodeDetailContent(
    state: PodcastsUiState,
    viewModel: PodcastsViewModel,
    artworkBitmap: Bitmap?,
    appliedHorizontalCutoutDp: Dp,
    pinnedBarModifier: Modifier = Modifier,
) {
    val epState = state.episodeDetailState
    val candidate = epState.toQueueCandidate()
    val nowPlayingPodcastTitle = state.playbackState.podcastTitle
        .ifBlank { state.nowPlayingEpisode?.podcastTitle.orEmpty() }
    val playbackDurationMs = state.playbackState.durationMs.takeIf { it > 0L }
        ?: ((state.nowPlayingEpisode?.durationSec ?: 0L) * 1000L)

    EpisodeDetailScreen(
        episodeState = epState,
        queue = state.queue,
        nowPlayingTitle = state.playbackState.episodeTitle,
        nowPlayingPodcastTitle = nowPlayingPodcastTitle,
        isPlaying = state.playbackState.isPlaying || state.playbackState.isBuffering,
        nonEInkMode = state.nonEInkMode,
        artworkBitmap = artworkBitmap,
        playbackPositionMs = state.playbackState.positionMs,
        playbackDurationMs = playbackDurationMs,
        onBack = { viewModel.navigateBack() },
        onOpenSettings = viewModel::openSettings,
        onOpenPodcast = { podUuid ->
            viewModel.openPodcastDetail(podUuid, fallbackTitle = epState.podcastTitle)
        },
        onPlay = { viewModel.onPlayCandidateNow(candidate) },
        onPause = viewModel::pauseActivePlayback,
        onPlayNext = { viewModel.onPlayCandidateNext(candidate, alreadyQueued = epState.isQueued) },
        onPlayLast = { viewModel.onPlayCandidateLast(candidate, alreadyQueued = epState.isQueued) },
        onRemoveFromUpNext = { viewModel.onRemoveCandidateFromUpNext(candidate.uuid) },
        onMarkPlayed = { viewModel.onMarkCandidatePlayed(candidate) },
        onMarkUnplayed = { viewModel.onMarkCandidateUnplayed(candidate) },
        onChapterOrTimestampClick = { posMs ->
            viewModel.onPlayCandidateNow(candidate, startPositionMs = posMs)
        },
        onOpenNowPlaying = viewModel::openNowPlaying,
        onTogglePlayPause = viewModel::togglePlayPause,
        cachedArtworkLookup = viewModel::peekCachedArtwork,
        artworkLoader = viewModel::loadArtworkBitmap,
        artworkVersion = state.artworkVersion,
        actionToastEvents = viewModel.actionToastEvents,
        appliedHorizontalCutoutDp = appliedHorizontalCutoutDp,
        pinnedBarModifier = pinnedBarModifier,
    )
}

@Composable
private fun PodcastsSettingsContent(
    state: PodcastsUiState,
    viewModel: PodcastsViewModel,
    appliedHorizontalCutoutDp: Dp,
) {
    SettingsScreen(
        nightModeSetting = state.nightModeSetting,
        wifiOnlyDownloads = state.wifiOnlyDownloads,
        accountEmail = state.session?.email.orEmpty(),
        nonEInkMode = state.nonEInkMode,
        lightColorTheme = state.lightColorTheme,
        darkColorTheme = state.darkColorTheme,
        onOpenAppearance = viewModel::openAppearanceSettings,
        uiFontSummary = formatUiFontSelectionSummary(
            selection = state.uiFontSelection,
            uiFontScalePercent = state.uiFontScalePercent,
            userFonts = state.userFonts,
            fallbackId = EInkFontCatalog.DEFAULT_UI_FONT_ID,
        ),
        onOpenUiFontPicker = viewModel::openUiFontPicker,
        onBack = { viewModel.navigateBack() },
        onSetWifiOnlyDownloads = viewModel::setWifiOnlyDownloads,
        onSetNonEInkMode = viewModel::setNonEInkMode,
        onOpenDevSettings = viewModel::openDevSettings,
        onSignOut = viewModel::signOut,
        appliedHorizontalCutoutDp = appliedHorizontalCutoutDp,
    )
}

@Composable
private fun PodcastsAppearanceContent(
    state: PodcastsUiState,
    viewModel: PodcastsViewModel,
    appliedHorizontalCutoutDp: Dp,
    showMuditaDisplayMode: Boolean = false,
) {
    EInkAppearanceScreen(
        nightModeSetting = state.nightModeSetting,
        onBack = { viewModel.navigateBack() },
        onSetNightModeSetting = viewModel::setNightModeSetting,
        darkAppIcon = state.darkAppIcon,
        onSetDarkAppIcon = viewModel::setDarkAppIcon,
        launcherIconStyle = state.launcherIconStyle,
        onSetLauncherIconStyle = viewModel::setLauncherIconStyle,
        nonEInkMode = state.nonEInkMode,
        muditaDisplayMode = state.muditaDisplayMode.takeIf { showMuditaDisplayMode },
        onSetMuditaDisplayMode = viewModel::setMuditaDisplayMode,
        lightColorTheme = state.lightColorTheme,
        onSetLightColorTheme = viewModel::setLightColorTheme,
        darkColorTheme = state.darkColorTheme,
        onSetDarkColorTheme = viewModel::setDarkColorTheme,
        appliedHorizontalCutoutDp = appliedHorizontalCutoutDp,
    )
}

@Composable
private fun PodcastsUiFontPickerContent(
    state: PodcastsUiState,
    viewModel: PodcastsViewModel,
    pickCustomFontFolder: () -> Unit,
) {
    EInkUiFontPickerScreen(
        selection = state.uiFontSelection,
        userFonts = state.userFonts,
        fallbackId = EInkFontCatalog.DEFAULT_UI_FONT_ID,
        nonEInkMode = state.nonEInkMode,
        uiFontScalePercent = state.uiFontScalePercent,
        onSelectUiFontScalePercent = viewModel::setUiFontScalePercent,
        onSelect = viewModel::setUiFontSelection,
        onBack = { viewModel.navigateBack() },
        customFontFolderLabel = formatCustomFontFolderSubtitle(
            folderName = state.customFontFolderName,
            importedFamilyCount = state.userFonts.size,
        ),
        isScanningCustomFonts = state.isScanningCustomFonts,
        onPickCustomFontFolder = pickCustomFontFolder,
        onRescanCustomFontFolder = viewModel::rescanCustomFontFolder,
        onClearCustomFontFolder = viewModel::clearCustomFontFolder,
    )
}

@Composable
private fun PodcastsDevSettingsContent(
    state: PodcastsUiState,
    viewModel: PodcastsViewModel,
    eInkDisplayDiagnosticsSummary: String?,
) {
    EInkDevSettingsScreen(
        kompaktPreviewMode = state.kompaktPreviewMode,
        storageSummary = EInkFormatters.formatStorageSummary(
            episodeCount = state.storageStats.downloadedEpisodeCount,
            totalMegabytes = state.storageStats.totalMegabytes,
        ),
        coldStartMs = PodcastsApplication.coldStartFullyDrawnMs,
        onBack = { viewModel.navigateBack() },
        onSetKompaktPreviewMode = viewModel::setKompaktPreviewMode,
        onRefreshStorageStats = viewModel::refreshStorageStats,
        muditaKompaktMode = state.muditaKompaktMode,
        onSetMuditaKompaktMode = viewModel::setMuditaKompaktMode,
        eInkDisplayDiagnosticsSummary = eInkDisplayDiagnosticsSummary,
    )
}

internal sealed interface PodcastsAnimatedShellRoute {
    data object Main : PodcastsAnimatedShellRoute
    data class Settings(val returnTo: AppRoute) : PodcastsAnimatedShellRoute
    data class AppearanceSettings(val returnTo: AppRoute) : PodcastsAnimatedShellRoute
    data class UiFontPicker(val returnTo: AppRoute) : PodcastsAnimatedShellRoute
    data class DevSettings(val returnTo: AppRoute) : PodcastsAnimatedShellRoute
}

internal fun toAnimatedShellRoute(route: AppRoute): PodcastsAnimatedShellRoute = when (route) {
    is AppRoute.Settings -> PodcastsAnimatedShellRoute.Settings(sanitizePodcastsReturnRoute(route.returnTo))
    is AppRoute.AppearanceSettings -> PodcastsAnimatedShellRoute.AppearanceSettings(sanitizePodcastsReturnRoute(route.returnTo))
    is AppRoute.UiFontPicker -> PodcastsAnimatedShellRoute.UiFontPicker(sanitizePodcastsReturnRoute(route.returnTo))
    is AppRoute.DevSettings -> PodcastsAnimatedShellRoute.DevSettings(sanitizePodcastsReturnRoute(route.returnTo))
    AppRoute.Login,
    AppRoute.Queue,
    is AppRoute.PodcastDetail,
    is AppRoute.EpisodeDetail,
    AppRoute.NowPlaying,
    is AppRoute.Chapters,
    is AppRoute.Description -> PodcastsAnimatedShellRoute.Main
}

internal fun resolveAnimatedShellParent(route: PodcastsAnimatedShellRoute): PodcastsAnimatedShellRoute? = when (route) {
    PodcastsAnimatedShellRoute.Main -> null
    is PodcastsAnimatedShellRoute.Settings -> PodcastsAnimatedShellRoute.Main
    is PodcastsAnimatedShellRoute.AppearanceSettings -> PodcastsAnimatedShellRoute.Settings(route.returnTo)
    is PodcastsAnimatedShellRoute.UiFontPicker -> PodcastsAnimatedShellRoute.Settings(route.returnTo)
    is PodcastsAnimatedShellRoute.DevSettings -> PodcastsAnimatedShellRoute.Settings(route.returnTo)
}

internal fun shouldCommitAutofillOnRouteChange(
    previousRoute: AppRoute,
    currentRoute: AppRoute,
    isLoggedIn: Boolean,
): Boolean = isLoggedIn && previousRoute == AppRoute.Login && currentRoute != AppRoute.Login

internal fun shouldPollPlaybackPosition(
    isScreenInteractive: Boolean,
    route: AppRoute,
    hasActiveChapters: Boolean,
): Boolean = isScreenInteractive && (
    route == AppRoute.NowPlaying ||
        (route is AppRoute.Chapters && hasActiveChapters)
    )

private const val FOREGROUND_SYNC_POLL_MS = 60_000L
private const val POSITION_POLL_INTERVAL_MS = 5_000L
