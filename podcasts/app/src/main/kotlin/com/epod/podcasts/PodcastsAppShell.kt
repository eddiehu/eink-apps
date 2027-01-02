package com.epod.podcasts

import android.graphics.Bitmap
import android.view.autofill.AutofillManager
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.unit.Dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.repeatOnLifecycle
import com.epod.eink.preview.KompaktPreviewMode
import com.epod.eink.system.MuditaDisplayModeController
import com.epod.eink.ui.components.EInkAppShellFrame
import com.epod.eink.ui.components.EInkPushNavigationHost
import com.epod.eink.ui.components.EInkSettingsRoutes
import com.epod.eink.ui.components.eInkPollIntervalMs
import com.epod.eink.ui.components.rememberIsScreenInteractive
import com.epod.eink.ui.font.EInkFontCatalog
import com.epod.eink.ui.font.formatUiFontSelectionSummary
import com.epod.eink.ui.theme.LocalEInkAnimationsEnabled
import com.epod.podcasts.data.db.toQueueCandidate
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
import com.epod.podcasts.ui.screens.QueueScreenActions
import com.epod.podcasts.ui.screens.QueueScreenState
import com.epod.podcasts.ui.screens.SettingsScreen
import com.epod.podcasts.ui.screens.isPlayerSheetRoute
import com.epod.podcasts.ui.screens.resolveEffectivePlayerRoute
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive

@Composable
internal fun PodcastsAppShell(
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

    EInkAppShellFrame(
        appearance = state.appearanceState,
        userFonts = state.userFonts,
        customFontGeneration = state.customFontGeneration,
        muditaDisplayModeController = muditaDisplayModeController,
        onFirstFrameDrawn = onFirstFrameDrawn,
        onExitKompaktPreview = { viewModel.setKompaktPreviewMode(KompaktPreviewMode.OFF) },
        onApplySystemBars = onApplySystemBars,
        isScreenInteractive = isScreenInteractive,
        paintTonalStatusBarSurface = state.route != AppRoute.Login,
        backHandlerEnabled = state.route != AppRoute.Login && state.route != AppRoute.Queue,
        onNavigateBack = { viewModel.navigateBack() },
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

                    is PodcastsAnimatedShellRoute.Settings -> PodcastsSettingsRouteContent(
                        destination = PodcastsSettingsDestination.ROOT,
                        state = state,
                        viewModel = viewModel,
                        muditaDisplayModeController = muditaDisplayModeController,
                        appliedHorizontalCutoutDp = appliedHorizontalCutoutDp,
                    )

                    is PodcastsAnimatedShellRoute.AppearanceSettings -> PodcastsSettingsRouteContent(
                        destination = PodcastsSettingsDestination.APPEARANCE,
                        state = state,
                        viewModel = viewModel,
                        muditaDisplayModeController = muditaDisplayModeController,
                        appliedHorizontalCutoutDp = appliedHorizontalCutoutDp,
                    )

                    is PodcastsAnimatedShellRoute.UiFontPicker -> PodcastsSettingsRouteContent(
                        destination = PodcastsSettingsDestination.UI_FONT_PICKER,
                        state = state,
                        viewModel = viewModel,
                        muditaDisplayModeController = muditaDisplayModeController,
                        appliedHorizontalCutoutDp = appliedHorizontalCutoutDp,
                    )

                    is PodcastsAnimatedShellRoute.DevSettings -> PodcastsSettingsRouteContent(
                        destination = PodcastsSettingsDestination.DEV_SETTINGS,
                        state = state,
                        viewModel = viewModel,
                        muditaDisplayModeController = muditaDisplayModeController,
                        appliedHorizontalCutoutDp = appliedHorizontalCutoutDp,
                    )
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

                    is AppRoute.Settings -> PodcastsSettingsRouteContent(
                        destination = PodcastsSettingsDestination.ROOT,
                        state = state,
                        viewModel = viewModel,
                        muditaDisplayModeController = muditaDisplayModeController,
                        appliedHorizontalCutoutDp = appliedHorizontalCutoutDp,
                    )

                    is AppRoute.AppearanceSettings -> PodcastsSettingsRouteContent(
                        destination = PodcastsSettingsDestination.APPEARANCE,
                        state = state,
                        viewModel = viewModel,
                        muditaDisplayModeController = muditaDisplayModeController,
                        appliedHorizontalCutoutDp = appliedHorizontalCutoutDp,
                    )

                    is AppRoute.UiFontPicker -> PodcastsSettingsRouteContent(
                        destination = PodcastsSettingsDestination.UI_FONT_PICKER,
                        state = state,
                        viewModel = viewModel,
                        muditaDisplayModeController = muditaDisplayModeController,
                        appliedHorizontalCutoutDp = appliedHorizontalCutoutDp,
                    )

                    is AppRoute.DevSettings -> PodcastsSettingsRouteContent(
                        destination = PodcastsSettingsDestination.DEV_SETTINGS,
                        state = state,
                        viewModel = viewModel,
                        muditaDisplayModeController = muditaDisplayModeController,
                        appliedHorizontalCutoutDp = appliedHorizontalCutoutDp,
                    )
                }
            }
        }
    }
}

private enum class PodcastsSettingsDestination {
    ROOT,
    APPEARANCE,
    UI_FONT_PICKER,
    DEV_SETTINGS,
}

@Composable
private fun PodcastsSettingsRouteContent(
    destination: PodcastsSettingsDestination,
    state: PodcastsUiState,
    viewModel: PodcastsViewModel,
    muditaDisplayModeController: MuditaDisplayModeController,
    appliedHorizontalCutoutDp: Dp,
) {
    when (destination) {
        PodcastsSettingsDestination.ROOT -> {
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

        PodcastsSettingsDestination.APPEARANCE -> {
            EInkSettingsRoutes.Appearance(
                appearance = state.appearanceState,
                onBack = { viewModel.navigateBack() },
                onSetNightModeSetting = viewModel::setNightModeSetting,
                onSetDarkAppIcon = viewModel::setDarkAppIcon,
                onSetLauncherIconStyle = viewModel::setLauncherIconStyle,
                onSetMuditaDisplayMode = viewModel::setMuditaDisplayMode,
                onSetLightColorTheme = viewModel::setLightColorTheme,
                onSetDarkColorTheme = viewModel::setDarkColorTheme,
                appliedHorizontalCutoutDp = appliedHorizontalCutoutDp,
            )
        }

        PodcastsSettingsDestination.UI_FONT_PICKER -> {
            EInkSettingsRoutes.UiFontPicker(
                appearance = state.appearanceState,
                userFonts = state.userFonts,
                customFontFolderName = state.customFontFolderName,
                isScanningCustomFonts = state.isScanningCustomFonts,
                onBack = { viewModel.navigateBack() },
                onSelectUiFontSelection = viewModel::setUiFontSelection,
                onSelectUiFontScalePercent = viewModel::setUiFontScalePercent,
                onSelectCustomFontFolder = viewModel::selectCustomFontFolder,
                onRescanCustomFontFolder = viewModel::rescanCustomFontFolder,
                onClearCustomFontFolder = viewModel::clearCustomFontFolder,
                appliedHorizontalCutoutDp = appliedHorizontalCutoutDp,
            )
        }

        PodcastsSettingsDestination.DEV_SETTINGS -> {
            EInkSettingsRoutes.DevSettings(
                appearance = state.appearanceState,
                storageSummary = EInkFormatters.formatStorageSummary(
                    episodeCount = state.storageStats.downloadedEpisodeCount,
                    totalMegabytes = state.storageStats.totalMegabytes,
                ),
                muditaDisplayModeController = muditaDisplayModeController,
                onBack = { viewModel.navigateBack() },
                onSetKompaktPreviewMode = viewModel::setKompaktPreviewMode,
                onRefreshStorageStats = viewModel::refreshStorageStats,
                onSetMuditaKompaktMode = viewModel::setMuditaKompaktMode,
                appliedHorizontalCutoutDp = appliedHorizontalCutoutDp,
            )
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
    val screenState = QueueScreenState(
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
        artworkVersion = state.artworkVersion,
    )
    val screenActions = remember(viewModel) {
        QueueScreenActions(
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
            cachedThumbnailLookup = viewModel::peekCachedThumbnailOrNull,
            thumbnailLoader = viewModel::loadThumbnailBitmap,
        )
    }
    QueueScreen(
        state = screenState,
        actions = screenActions,
        actionToastEvents = viewModel.actionToastEvents,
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
