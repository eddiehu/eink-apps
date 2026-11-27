package com.epod.podcasts

import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import android.view.WindowManager
import android.view.autofill.AutofillManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.displayCutout
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.layout.union
import androidx.compose.foundation.layout.windowInsetsPadding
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
import androidx.compose.ui.unit.dp
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.repeatOnLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import com.epod.eink.preview.KompaktPreviewMode
import com.epod.eink.ui.components.EInkDevSettingsScreen
import com.epod.eink.ui.components.EInkUiFontPickerScreen
import com.epod.eink.ui.components.KompaktPreviewContainer
import com.epod.eink.ui.components.computeNonImmersiveCutoutInsetsPx
import com.epod.eink.ui.components.eInkPollIntervalMs
import com.epod.eink.ui.components.formatCustomFontFolderSubtitle
import com.epod.eink.ui.components.rememberCustomFontFolderLauncher
import com.epod.eink.ui.components.rememberDisplayCutoutState
import com.epod.eink.ui.components.rememberIsScreenInteractive
import com.epod.eink.ui.font.EInkFontCatalog
import com.epod.eink.ui.font.EInkFontWeight
import com.epod.eink.ui.font.formatFontSelectionSummary
import com.epod.eink.ui.theme.EInkBootstrapSplash
import com.epod.eink.ui.theme.EInkTheme
import com.epod.podcasts.data.ChapterExtractor
import com.epod.podcasts.ui.AppRoute
import com.epod.podcasts.ui.NotesChaptersUiState
import com.epod.podcasts.ui.PodcastsViewModel
import com.epod.podcasts.ui.components.EInkFormatters
import com.epod.podcasts.ui.screens.ChaptersScreen
import com.epod.podcasts.ui.screens.DescriptionScreen
import com.epod.podcasts.ui.screens.LoginScreen
import com.epod.podcasts.ui.screens.NowPlayingScreen
import com.epod.podcasts.ui.screens.QueueScreen
import com.epod.podcasts.ui.screens.SettingsScreen
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        val activityCreateRealtimeMs = SystemClock.elapsedRealtime()
        super.onCreate(savedInstanceState)
        WindowCompat.setDecorFitsSystemWindows(window, false)
        window.attributes = window.attributes.apply {
            layoutInDisplayCutoutMode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
            } else {
                WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
            }
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            window.isStatusBarContrastEnforced = false
            window.isNavigationBarContrastEnforced = false
        }

        val container = (application as PodcastsApplication).container
        container.prewarmAsync()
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
                val bootstrapNightMode by container.appPreferences.nightModeSettingFlow.collectAsStateWithLifecycle()
                val bootstrapNonEInkMode by container.appPreferences.nonEInkModeFlow.collectAsStateWithLifecycle()
                val bootstrapLightTheme by container.appPreferences.lightColorThemeFlow.collectAsStateWithLifecycle()
                val bootstrapDarkTheme by container.appPreferences.darkColorThemeFlow.collectAsStateWithLifecycle()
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
                    onFirstFrameDrawn = {
                        PodcastsApplication.recordColdStartFullyDrawn(activityCreateRealtimeMs)
                        runCatching { reportFullyDrawn() }
                    },
                    onApplySystemBars = applySystemBars,
                )
            }
        }
    }
}

@Composable
private fun PodcastsAppShell(
    viewModel: PodcastsViewModel,
    onFirstFrameDrawn: () -> Unit,
    onApplySystemBars: (nightMode: Boolean, backgroundArgb: Int) -> Unit,
) {
    val state by viewModel.uiState.collectAsStateWithLifecycle()
    val artworkBitmap by viewModel.artworkBitmapFlow.collectAsStateWithLifecycle()
    val lifecycleOwner = LocalLifecycleOwner.current
    val view = LocalView.current
    val isScreenInteractive = rememberIsScreenInteractive()
    val pickCustomFontFolder = rememberCustomFontFolderLauncher(viewModel::selectCustomFontFolder)
    var previousRoute by remember { mutableStateOf(state.route) }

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
        val detectedCutoutWindowInsets = WindowInsets(
            left = nonImmersiveCutout.horizontalPx,
            top = nonImmersiveCutout.topPx,
            right = nonImmersiveCutout.horizontalPx,
            bottom = nonImmersiveCutout.bottomPx,
        )

        Box(
            modifier = Modifier
                .fillMaxSize()
                .background(colors.background),
        ) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .windowInsetsPadding(
                        WindowInsets.statusBars
                            .union(WindowInsets.displayCutout)
                            .union(WindowInsets.navigationBars)
                            .union(detectedCutoutWindowInsets),
                    )
                    .imePadding(),
            ) {
                KompaktPreviewContainer(
                    mode = state.kompaktPreviewMode,
                    onExitPreview = { viewModel.setKompaktPreviewMode(KompaktPreviewMode.OFF) },
                ) {
                when (val route = state.route) {
                    AppRoute.Login -> {
                        LoginScreen(
                            loginState = state.loginState,
                            onSignIn = viewModel::signIn,
                            onInputChanged = viewModel::clearLoginError,
                        )
                    }

                    is AppRoute.Chapters -> {
                        val targetUuid = activeEpisodeUuid ?: route.episodeUuid
                        val matchingNotes = state.notesState.takeIf { it.episodeUuid == targetUuid }
                        val matchingChapters = matchingNotes?.chapters.orEmpty()
                        val activeChapterIndex = ChapterExtractor.activeChapterIndexAt(
                            matchingChapters,
                            state.playbackState.positionMs,
                        )
                        ChaptersScreen(
                            chapters = matchingChapters,
                            episodeUuid = matchingNotes?.episodeUuid ?: targetUuid,
                            isLoading = matchingNotes?.isLoading ?: false,
                            activeChapterIndex = activeChapterIndex,
                            onCollapseToQueue = viewModel::openQueue,
                            onSwipeToNowPlaying = viewModel::openNowPlaying,
                            onChapterClick = viewModel::seekToTimestampAndReturnToPlayer,
                            appliedHorizontalCutoutDp = appliedHorizontalCutoutDp,
                        )
                    }

                    AppRoute.NowPlaying -> {
                        NowPlayingScreen(
                            playbackState = state.playbackState,
                            nowPlayingEpisode = state.nowPlayingEpisode,
                            chapters = activeChapters,
                            playbackSpeed = state.playbackSpeed,
                            topBarMode = state.topBarMode,
                            artworkBitmap = artworkBitmap,
                            onOpenQueue = viewModel::openQueue,
                            onOpenChapters = viewModel::openChapters,
                            onOpenDescription = viewModel::openDescription,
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
                        )
                    }

                    is AppRoute.Description -> {
                        val targetUuid = activeEpisodeUuid ?: route.episodeUuid
                        val matchingNotesState = state.notesState.takeIf { it.episodeUuid == targetUuid }
                            ?: NotesChaptersUiState(
                                episodeUuid = targetUuid,
                                isLoading = state.isLoggedIn,
                            )
                        val fallbackPodcastTitle = state.playbackState.podcastTitle
                            .ifBlank { state.nowPlayingEpisode?.podcastTitle.orEmpty() }
                        val fallbackEpisodeTitle = state.playbackState.episodeTitle
                            .ifBlank { state.nowPlayingEpisode?.title.orEmpty() }
                        DescriptionScreen(
                            notesState = matchingNotesState,
                            fallbackPodcastTitle = fallbackPodcastTitle,
                            fallbackEpisodeTitle = fallbackEpisodeTitle,
                            onCollapseToQueue = viewModel::openQueue,
                            onSwipeToNowPlaying = viewModel::openNowPlaying,
                            onTimestampClick = viewModel::seekToTimestampAndReturnToPlayer,
                            appliedHorizontalCutoutDp = appliedHorizontalCutoutDp,
                        )
                    }

                    AppRoute.Queue -> {
                        val nowPlayingPodcastTitle = state.playbackState.podcastTitle
                            .ifBlank { state.nowPlayingEpisode?.podcastTitle.orEmpty() }
                        val playbackDurationMs = state.playbackState.durationMs.takeIf { it > 0L }
                            ?: ((state.nowPlayingEpisode?.durationSec ?: 0L) * 1000L)
                        QueueScreen(
                            queue = state.queue,
                            nowPlayingTitle = state.playbackState.episodeTitle,
                            isPlaying = state.playbackState.isPlaying || state.playbackState.isBuffering,
                            nonEInkMode = state.nonEInkMode,
                            isSyncing = state.isSyncing,
                            artworkBitmap = artworkBitmap,
                            nowPlayingPodcastTitle = nowPlayingPodcastTitle,
                            playbackPositionMs = state.playbackState.positionMs,
                            playbackDurationMs = playbackDurationMs,
                            onSyncNow = viewModel::syncNow,
                            onOpenSettings = viewModel::openSettings,
                            onEpisodeClicked = viewModel::onQueueEpisodeClicked,
                            onOpenNowPlaying = viewModel::openNowPlaying,
                            onTogglePlayPause = viewModel::togglePlayPause,
                            appliedHorizontalCutoutDp = appliedHorizontalCutoutDp,
                        )
                    }

                    is AppRoute.Settings -> {
                        SettingsScreen(
                            nightModeSetting = state.nightModeSetting,
                            wifiOnlyDownloads = state.wifiOnlyDownloads,
                            accountEmail = state.session?.email.orEmpty(),
                            nonEInkMode = state.nonEInkMode,
                            lightColorTheme = state.lightColorTheme,
                            darkColorTheme = state.darkColorTheme,
                            uiFontSummary = formatFontSelectionSummary(
                                selection = state.uiFontSelection.copy(weight = EInkFontWeight.REGULAR),
                                userFonts = state.userFonts,
                                fallbackId = EInkFontCatalog.DEFAULT_UI_FONT_ID,
                            ),
                            onOpenUiFontPicker = viewModel::openUiFontPicker,
                            customFontFolderLabel = formatCustomFontFolderSubtitle(
                                folderName = state.customFontFolderName,
                                importedFamilyCount = state.userFonts.size,
                            ),
                            isScanningCustomFonts = state.isScanningCustomFonts,
                            onPickFontFolder = pickCustomFontFolder,
                            onRescanFontFolder = viewModel::rescanCustomFontFolder,
                            onClearFontFolder = viewModel::clearCustomFontFolder,
                            onBack = { viewModel.navigateBack() },
                            onSetNightModeSetting = viewModel::setNightModeSetting,
                            onSetWifiOnlyDownloads = viewModel::setWifiOnlyDownloads,
                            onSetNonEInkMode = viewModel::setNonEInkMode,
                            onSetLightColorTheme = viewModel::setLightColorTheme,
                            onSetDarkColorTheme = viewModel::setDarkColorTheme,
                            onOpenDevSettings = viewModel::openDevSettings,
                            onSignOut = viewModel::signOut,
                            darkAppIcon = state.darkAppIcon,
                            onSetDarkAppIcon = viewModel::setDarkAppIcon,
                            launcherIconStyle = state.launcherIconStyle,
                            onSetLauncherIconStyle = viewModel::setLauncherIconStyle,
                            appliedHorizontalCutoutDp = appliedHorizontalCutoutDp,
                        )
                    }

                    is AppRoute.UiFontPicker -> {
                        EInkUiFontPickerScreen(
                            selection = state.uiFontSelection,
                            userFonts = state.userFonts,
                            fallbackId = EInkFontCatalog.DEFAULT_UI_FONT_ID,
                            nonEInkMode = state.nonEInkMode,
                            onSelect = viewModel::setUiFontSelection,
                            onBack = { viewModel.navigateBack() },
                        )
                    }

                    is AppRoute.DevSettings -> {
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
                        )
                    }
                }
            }
            }
        }
    }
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
