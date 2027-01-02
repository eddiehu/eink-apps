package com.epod.reader

import android.content.res.Configuration
import android.os.Bundle
import android.os.PowerManager
import android.os.SystemClock
import android.view.KeyEvent
import android.view.autofill.AutofillManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.layout.statusBarsIgnoringVisibility
import androidx.compose.foundation.layout.union
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Size
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import com.epod.eink.preview.KompaktPreviewMode
import com.epod.eink.system.CutoutOverlayMode
import com.epod.eink.system.EInkApplication
import com.epod.eink.system.MuditaDisplayMode
import com.epod.eink.system.MuditaDisplayModeController
import com.epod.eink.system.formatCutoutDiagnosticsSummary
import com.epod.eink.ui.components.BindMuditaDisplayMode
import com.epod.eink.ui.components.EInkAnimatedBottomSheet
import com.epod.eink.ui.components.EInkBootstrapSplashHost
import com.epod.eink.ui.components.EInkCameraCutoutOverlay
import com.epod.eink.ui.components.EInkPickerHost
import com.epod.eink.ui.components.EInkPushNavigationHost
import com.epod.eink.ui.components.EInkSettingsRoutes
import com.epod.eink.ui.components.KompaktPreviewContainer
import com.epod.eink.ui.components.applyEInkSystemBars
import com.epod.eink.ui.components.computeNonImmersiveCutoutInsetsPx
import com.epod.eink.ui.components.createMuditaDisplayModeController
import com.epod.eink.ui.components.enableEInkEdgeToEdge
import com.epod.eink.ui.components.rememberDisplayCutoutState
import com.epod.eink.ui.components.rememberEInkPickerState
import com.epod.eink.ui.components.rememberEInkShellCutoutInsets
import com.epod.eink.ui.components.rememberIsScreenInteractive
import com.epod.eink.ui.font.EInkFontCatalog
import com.epod.eink.ui.font.formatUiFontSelectionSummary
import com.epod.eink.ui.theme.EInkTheme
import com.epod.reader.backends.api.BackendRegistry
import com.epod.reader.data.prefs.HomeTabKey
import com.epod.reader.data.db.ReaderDocumentEntity
import com.epod.reader.engine.model.DisplayCutoutInsets
import com.epod.reader.engine.model.FootnoteDefinition
import com.epod.reader.engine.model.ImageAltText
import com.epod.reader.engine.model.PaginatedDocument
import com.epod.reader.engine.model.ParsedDocument
import com.epod.reader.ui.AppRoute
import com.epod.reader.ui.ConfirmAction
import com.epod.reader.ui.ConnectSourceUiState
import com.epod.reader.ui.ReaderShareSheetState
import com.epod.reader.ui.ReaderUiState
import com.epod.reader.ui.ReaderViewModel
import com.epod.reader.ui.RemoteProgressSyncSheetState
import com.epod.reader.ui.WordLookupSheetState
import com.epod.reader.ui.components.EInkFormatters
import com.epod.reader.ui.isReaderRootRoute
import com.epod.reader.ui.resolveReaderPushParent
import com.epod.reader.ui.screens.AccountsScreen
import com.epod.reader.ui.screens.ConnectSourceScreen
import com.epod.reader.ui.screens.HomeScreen
import com.epod.reader.ui.screens.LocalReaderParagraphMeasurer
import com.epod.reader.ui.screens.ReaderScreen
import com.epod.reader.ui.screens.SettingsScreen
import com.epod.reader.ui.screens.TocScreen
import com.epod.reader.ui.screens.XRayCellularConfirmDialog
import com.epod.reader.ui.screens.XRayConfigScreen
import com.epod.reader.ui.screens.XRayEntityCardSheet
import com.epod.reader.ui.screens.XRayScreen
import com.epod.reader.ui.screens.resolveActiveReaderCharOffset
import com.epod.reader.ui.screens.shouldShowFetchFullArticle
import kotlinx.coroutines.withTimeoutOrNull

class MainActivity : ComponentActivity() {

    private var activeViewModel: ReaderViewModel? = null
    private var muditaDisplayModeController: MuditaDisplayModeController? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        val activityCreateRealtimeMs = SystemClock.elapsedRealtime()
        super.onCreate(savedInstanceState)
        enableEInkEdgeToEdge()

        val container = (application as ReaderApplication).container
        container.prewarmAsync()
        val displayModeController = createMuditaDisplayModeController(
            activity = this,
            bootstrap = container.bootstrap,
        )
        muditaDisplayModeController = displayModeController
        val viewModelFactory = ReaderViewModel.Factory.fromContainer(container)
        val applySystemBars: (Boolean, Int, Boolean) -> Unit = { nightMode, backgroundArgb, showStatusBar ->
            applyEInkSystemBars(
                window = window,
                useDarkIcons = !nightMode,
                navigationBarColorArgb = backgroundArgb,
                showStatusBar = showStatusBar,
                useTransientSwipe = true,
            )
        }

        setContent {
            val isCoreReady by container.isCoreReadyFlow.collectAsStateWithLifecycle()
            if (!isCoreReady) {
                activeViewModel = null
                EInkBootstrapSplashHost(
                    bootstrap = container.bootstrap,
                    displayModeController = displayModeController,
                    onApplySystemBars = { nightMode, bgArgb -> applySystemBars(nightMode, bgArgb, true) },
                )
            } else {
                val viewModel: ReaderViewModel = viewModel(factory = viewModelFactory)
                activeViewModel = viewModel
                CompositionLocalProvider(LocalReaderParagraphMeasurer provides container.layoutMeasurer) {
                    ReaderAppShell(
                        viewModel = viewModel,
                        backendRegistry = container.backendRegistry,
                        muditaDisplayModeController = displayModeController,
                        onFirstFrameDrawn = {
                            EInkApplication.recordColdStartFullyDrawn(activityCreateRealtimeMs)
                            runCatching { reportFullyDrawn() }
                        },
                        onApplySystemBars = applySystemBars,
                    )
                }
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

    override fun onKeyDown(keyCode: Int, event: KeyEvent): Boolean {
        val vm = activeViewModel
        if (vm != null && vm.uiState.value.isPaginatedScreen) {
            if (keyCode == KeyEvent.KEYCODE_VOLUME_UP || keyCode == KeyEvent.KEYCODE_VOLUME_DOWN) {
                if (event.repeatCount == 0) {
                    if (keyCode == KeyEvent.KEYCODE_VOLUME_UP) {
                        vm.onVolumeUpPressed()
                    } else {
                        vm.onVolumeDownPressed()
                    }
                }
                return true
            }
        }
        return super.onKeyDown(keyCode, event)
    }

    override fun onKeyUp(keyCode: Int, event: KeyEvent): Boolean {
        val vm = activeViewModel
        if (vm != null && vm.uiState.value.isPaginatedScreen) {
            if (keyCode == KeyEvent.KEYCODE_VOLUME_UP || keyCode == KeyEvent.KEYCODE_VOLUME_DOWN) {
                return true
            }
        }
        return super.onKeyUp(keyCode, event)
    }
}

@Composable
private fun ReaderAppShell(
    viewModel: ReaderViewModel,
    backendRegistry: BackendRegistry,
    muditaDisplayModeController: MuditaDisplayModeController,
    onFirstFrameDrawn: () -> Unit,
    onApplySystemBars: (nightMode: Boolean, backgroundArgb: Int, showStatusBar: Boolean) -> Unit,
) {
    val state by viewModel.uiState.collectAsStateWithLifecycle()
    val lifecycleOwner = LocalLifecycleOwner.current
    val view = LocalView.current
    val isScreenInteractive = rememberIsScreenInteractive()
    val showMuditaDisplayMode = state.muditaKompaktMode
    var wasOnConnectSource by remember { mutableStateOf(false) }
    var lastCommittedSeq by remember { mutableLongStateOf(state.connectSourceAuthCommitSeq) }
    val desiredHasOverlay = hasActiveReaderOverlay(state)
    val baseReadingMode = resolveReaderMuditaDisplayMode(
        route = state.route,
        appDisplayMode = state.muditaDisplayMode,
        activeReadingTabKey = state.activeReadingTabKey,
        readerDisplayModes = state.readerMuditaDisplayModes,
        hasActiveReaderOverlay = false,
    )
    val effectivePreferredMode = resolveReaderMuditaDisplayMode(
        route = state.route,
        appDisplayMode = state.muditaDisplayMode,
        activeReadingTabKey = state.activeReadingTabKey,
        readerDisplayModes = state.readerMuditaDisplayModes,
        hasActiveReaderOverlay = desiredHasOverlay,
    )
    val shouldGateReaderOverlay =
        state.muditaKompaktMode && !state.nonEInkMode && state.route is AppRoute.Reader
    val desiredOverlaySnapshot = ReaderOverlayRenderSnapshot(
        showOverlay = state.showOverlay,
        showFormattingSheet = state.showFormattingSheet,
        confirmAction = state.confirmAction,
        selectedLinkUrl = state.selectedLinkUrl,
        shareSheetState = state.shareSheetState,
        activeFootnote = state.activeFootnote,
        activeTableBlockIndex = state.activeTableBlockIndex,
        activeImageBlockIndex = state.activeImageBlockIndex,
        activeImageAlt = state.activeImageAlt,
        wordLookupSheet = state.wordLookupSheet,
        remoteProgressSyncSheet = state.remoteProgressSyncSheet,
        hasAnyOverlay = desiredHasOverlay,
    )
    val latestDesiredOverlaySnapshot by rememberUpdatedState(desiredOverlaySnapshot)
    var renderedOverlay by remember { mutableStateOf(desiredOverlaySnapshot) }
    val shouldDeferOverlayTransition =
        shouldGateReaderOverlay &&
            baseReadingMode.isSlowerThanSpeed &&
            renderedOverlay.hasAnyOverlay != desiredOverlaySnapshot.hasAnyOverlay
    val effectiveOverlaySnapshot = if (shouldDeferOverlayTransition) {
        renderedOverlay
    } else {
        desiredOverlaySnapshot
    }

    SideEffect {
        if (!shouldDeferOverlayTransition && renderedOverlay != desiredOverlaySnapshot) {
            renderedOverlay = desiredOverlaySnapshot
        }
    }

    BindMuditaDisplayMode(
        controller = muditaDisplayModeController,
        nonEInkMode = state.nonEInkMode,
        isScreenInteractive = isScreenInteractive,
        preferredMode = effectivePreferredMode,
        kompaktModeEnabled = state.muditaKompaktMode,
    )

    LaunchedEffect(
        shouldGateReaderOverlay,
        desiredHasOverlay,
        baseReadingMode,
        state.route,
    ) {
        if (shouldGateReaderOverlay &&
            baseReadingMode.isSlowerThanSpeed &&
            renderedOverlay.hasAnyOverlay != desiredHasOverlay
        ) {
            withTimeoutOrNull(READER_OVERLAY_DISPLAY_MODE_GATE_TIMEOUT_MS) {
                muditaDisplayModeController.awaitPreferredMode(effectivePreferredMode)
            }
        }
        renderedOverlay = latestDesiredOverlaySnapshot
    }

    LaunchedEffect(state.route, state.connectSourceAuthCommitSeq) {
        val onConnectSource = state.route is AppRoute.ConnectSource
        if (wasOnConnectSource && !onConnectSource) {
            val autofillManager = view.context.getSystemService(AutofillManager::class.java)
            if (state.connectSourceAuthCommitSeq != lastCommittedSeq) {
                lastCommittedSeq = state.connectSourceAuthCommitSeq
                runCatching { autofillManager?.commit() }
            } else {
                runCatching { autofillManager?.cancel() }
            }
        }
        wasOnConnectSource = onConnectSource
    }

    LaunchedEffect(isScreenInteractive) {
        viewModel.onScreenInteractiveChanged(isScreenInteractive)
    }

    LaunchedEffect(Unit) {
        withFrameNanos { }
        onFirstFrameDrawn()
    }

    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_START -> {
                    val interactive = runCatching {
                        view.context.getSystemService(PowerManager::class.java)?.isInteractive != false
                    }.getOrDefault(true)
                    if (interactive) {
                        viewModel.onScreenInteractiveChanged(true)
                    }
                    viewModel.onForegroundStart()
                }
                Lifecycle.Event.ON_STOP -> {
                    val interactive = runCatching {
                        view.context.getSystemService(PowerManager::class.java)?.isInteractive != false
                    }.getOrDefault(true)
                    if (!interactive) {
                        viewModel.onScreenInteractiveChanged(false)
                    }
                    viewModel.onBackgroundStop()
                }
                else -> Unit
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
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
        val immersive = state.isImmersiveReader
        val currentRoute = state.route
        val pushNavRoute: AppRoute = when {
            state.nonEInkMode && currentRoute is AppRoute.Toc -> AppRoute.Reader(currentRoute.docId)
            state.nonEInkMode && currentRoute is AppRoute.XRay -> AppRoute.Reader(currentRoute.docId)
            else -> currentRoute
        }
        var readerTopBarVisible by remember(pushNavRoute) {
            mutableStateOf(
                pushNavRoute is AppRoute.Reader &&
                    !state.isEffectiveReaderPaginated &&
                    state.anchoredProgress <= 0f,
            )
        }
        val showStatusBar = resolveReaderStatusBarVisible(
            state = state,
            effectiveShowOverlay = effectiveOverlaySnapshot.showOverlay,
            pushNavRoute = pushNavRoute,
            readerTopBarVisible = readerTopBarVisible,
        )

        LaunchedEffect(colors.isNightMode, bgArgb, showStatusBar) {
            onApplySystemBars(colors.isNightMode, bgArgb, showStatusBar)
        }

        BackHandler(enabled = state.route != AppRoute.Home) {
            viewModel.navigateBack()
        }

        val hostDensity = LocalDensity.current
        val configuration = LocalConfiguration.current
        val cutoutState = rememberDisplayCutoutState()
        val effCutout = cutoutState.snapshot.effectiveEdgeInsets
        val rawCutoutInsets = DisplayCutoutInsets(
            leftPx = effCutout.left,
            topPx = effCutout.top,
            rightPx = effCutout.right,
            bottomPx = effCutout.bottom,
        )
        val cutoutTopPx = rawCutoutInsets.topPx
        val liveStatusBarTopPx = WindowInsets.statusBars.getTop(hostDensity)
        @OptIn(ExperimentalLayoutApi::class)
        val staticStatusBarTopPx = WindowInsets.statusBarsIgnoringVisibility.getTop(hostDensity)
        var cachedStatusBarTopPx by remember(
            configuration.orientation,
            configuration.screenWidthDp,
            configuration.screenHeightDp,
        ) { mutableIntStateOf(0) }
        val observedStatusBarTopPx = maxOf(liveStatusBarTopPx, staticStatusBarTopPx)
        if (observedStatusBarTopPx > cachedStatusBarTopPx) {
            cachedStatusBarTopPx = observedStatusBarTopPx
        }
        val effectiveStatusBarTopPx = maxOf(observedStatusBarTopPx, cachedStatusBarTopPx)
        val readerOverlayTopInset = with(hostDensity) {
            maxOf(effectiveStatusBarTopPx, cutoutTopPx).toDp()
        }

        val nonImmersiveCutoutBufferPx = with(hostDensity) { 6.dp.roundToPx() }
        val nonImmersiveCutout = computeNonImmersiveCutoutInsetsPx(
            effectiveEdgeInsets = effCutout,
            bufferPx = nonImmersiveCutoutBufferPx,
        )
        val appliedHorizontalCutoutDp = with(hostDensity) { nonImmersiveCutout.horizontalPx.toDp() }
        val shellCutoutInsets = rememberEInkShellCutoutInsets(cutoutState = cutoutState)
        val nonImmersiveInsets = shellCutoutInsets.union(WindowInsets(top = effectiveStatusBarTopPx))
        val isKompaktPreviewActive = state.kompaktPreviewMode != KompaktPreviewMode.OFF

        val outerInsetsModifier = if (!isKompaktPreviewActive) {
            Modifier
        } else if (immersive) {
            Modifier
                .navigationBarsPadding()
                .imePadding()
        } else {
            Modifier
                .windowInsetsPadding(nonImmersiveInsets)
                .imePadding()
        }

        Box(
            modifier = Modifier
                .fillMaxSize()
                .background(colors.background),
        ) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .then(outerInsetsModifier),
            ) {
                KompaktPreviewContainer(
                    mode = state.kompaktPreviewMode,
                    onExitPreview = { viewModel.setKompaktPreviewMode(KompaktPreviewMode.OFF) },
                ) {
                Box(modifier = Modifier.fillMaxSize()) {
                    @Composable
                    fun XRayScreenHost(
                        docId: String,
                        nonEInkMode: Boolean,
                        hostedInSheet: Boolean,
                    ) {
                        XRayScreen(
                            bookId = docId,
                            bookTitle = state.activeDoc?.title.orEmpty(),
                            xrayState = state.xrayState,
                            isOnline = state.xrayState.isOnline,
                            canRefineOnline = state.parsedDocument != null,
                            onBack = viewModel::navigateBack,
                            onOpenConfig = viewModel::openXRayConfig,
                            onSelectTab = viewModel::selectXRayTab,
                            onStepRecentBlock = viewModel::stepXRayRecentBlock,
                            onRecapPageChange = viewModel::setXRayRecapPage,
                            onRecapTotalPagesChange = viewModel::setXRayRecapTotalPages,
                            onSearchQueryChanged = viewModel::setXRayEntitySearchQuery,
                            onIndexPageChange = viewModel::setXRayIndexPage,
                            onIndexTotalPagesChange = viewModel::setXRayIndexTotalPages,
                            onOpenEntityCard = viewModel::openXRayEntityCard,
                            onDismissEntityCard = viewModel::dismissXRayEntityCard,
                            onPrepareOrResume = { id -> viewModel.prepareOrResumeXRay(id) },
                            onIndexFullBook = { id -> viewModel.indexFullBookXRay(id) },
                            onIndexNowOnMetered = { id -> viewModel.prepareOrResumeXRay(id, allowCellular = true) },
                            onPauseIndexing = viewModel::pauseXRayIndexing,
                            onClearBookXRay = viewModel::clearBookXRay,
                            onConfirmCellular = { allow ->
                                viewModel.confirmXRayCellular(docId, allowCellular = allow)
                            },
                            onDismissCellularConfirm = viewModel::dismissXRayCellularConfirm,
                            onRefineCurrentChapter = viewModel::refineXRayCurrentChapterRecap,
                            appliedHorizontalCutoutDp = appliedHorizontalCutoutDp,
                            nonEInkMode = nonEInkMode,
                            hostedInSheet = hostedInSheet,
                        )
                    }

                    EInkPushNavigationHost(
                        currentKey = pushNavRoute,
                        parentKey = ::resolveReaderPushParent,
                        isRootKey = ::isReaderRootRoute,
                        onBack = viewModel::navigateBack,
                        swipeBackEnabled = isReaderSwipeBackEnabled(pushNavRoute, state),
                        modifier = Modifier.fillMaxSize(),
                    ) { route ->
                val routeInsetsModifier = if (isKompaktPreviewActive) {
                    Modifier
                } else if (route is AppRoute.Reader) {
                    Modifier
                        .navigationBarsPadding()
                        .imePadding()
                } else {
                    Modifier
                        .windowInsetsPadding(nonImmersiveInsets)
                        .imePadding()
                }
                val routeTopInsetPx = nonImmersiveInsets.getTop(hostDensity)
                val paintRouteStatusBarSurface = EInkTheme.style.isTonal &&
                    !isKompaktPreviewActive &&
                    route !is AppRoute.Reader &&
                    routeTopInsetPx > 0
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .drawBehind {
                            drawRect(colors.background)
                            if (paintRouteStatusBarSurface) {
                                drawRect(
                                    color = colors.surface,
                                    size = Size(size.width, routeTopInsetPx.toFloat()),
                                )
                            }
                        }
                        .then(routeInsetsModifier),
                ) {
                when (route) {
                    AppRoute.Accounts -> {
                        AccountsScreen(
                            accountSnapshot = state.accountSnapshot,
                            tabStatusBySlot = state.tabStatusBySlot,
                            pendingOutboxCountByTab = state.pendingOutboxCountByTab,
                            allDescriptors = backendRegistry.allDescriptors(),
                            onUseAccountForTab = viewModel::useAccountForTab,
                            onConnectSource = viewModel::openConnectSource,
                            onDisconnectTab = viewModel::disconnectTab,
                            onSignOutAccount = viewModel::signOutAccount,
                            onBack = viewModel::navigateBack,
                            appliedHorizontalCutoutDp = appliedHorizontalCutoutDp,
                        )
                    }

                    is AppRoute.ConnectSource -> {
                        var retainedConnectState by remember(route) { mutableStateOf<ConnectSourceUiState?>(null) }
                        if (state.connectSourceState != null && state.route == route) {
                            retainedConnectState = state.connectSourceState
                        }
                        val connectState = retainedConnectState ?: state.connectSourceState
                        val descriptor = remember(route.provider) {
                            runCatching { backendRegistry.providerFor(route.provider).descriptor }.getOrNull()
                        }
                        if (connectState != null && descriptor != null) {
                            ConnectSourceScreen(
                                state = connectState,
                                descriptor = descriptor,
                                onTokenChanged = viewModel::updateConnectSourceToken,
                                onEmailChanged = viewModel::updateConnectSourceEmail,
                                onUsernameChanged = viewModel::updateConnectSourceUsername,
                                onPasswordChanged = viewModel::updateConnectSourcePassword,
                                onSelectGReaderPreset = viewModel::selectConnectSourceGReaderPreset,
                                onServerUrlChanged = viewModel::updateConnectSourceServerUrl,
                                onSubmit = viewModel::submitConnectSource,
                                onConfirmReadwiseRotatedToken = viewModel::confirmReadwiseRotatedTokenReauth,
                                onConfirmReadwiseDifferentAccount = viewModel::confirmReadwiseDifferentAccountReauth,
                                onBack = viewModel::navigateBack,
                                appliedHorizontalCutoutDp = appliedHorizontalCutoutDp,
                            )
                        }
                    }

                    AppRoute.Home -> {
                        HomeScreen(
                            selectedTab = state.selectedTab,
                            feedFilter = state.feedFilter,
                            articleFilter = state.articleFilter,
                            feedUnseenArticles = state.feedUnseenArticles,
                            feedSeenArticles = state.feedSeenArticles,
                            feedCapabilities = state.feedCapabilities,
                            feedDestination = state.feedDestination,
                            feedDirectoryRows = state.feedDirectoryRows,
                            feedDirectoryPage = state.feedDirectoryPage,
                            feedDirectoryRowsPerPage = state.feedDirectoryRowsPerPage,
                            feedDirectoryScrollResetGeneration = state.feedDirectoryScrollResetGeneration,
                            feedSortOrder = state.feedSortOrder,
                            feedAutoMarkRead = state.feedAutoMarkRead,
                            feedHideReadFeeds = state.feedHideReadFeeds,
                            feedFolders = state.feedFolders,
                            activeFeedDestinationTitle = state.activeFeedDestinationTitle,
                            showFeedSortSheet = state.showFeedSortSheet,
                            feedMarkReadConfirm = state.feedMarkReadConfirm,
                            feedManageSheet = state.feedManageSheet,
                            laterArticles = state.laterArticles,
                            archiveArticles = state.archiveArticles,
                            books = state.books,
                            organizedBooks = state.organizedBooks,
                            continueReadingBook = state.continueReadingBook,
                            continueReadingLaterArticle = state.continueReadingLaterArticle,
                            openedSeriesBooks = state.openedSeriesBooks,
                            bookShelfFilter = state.bookShelfFilter,
                            bookSortOption = state.bookSortOption,
                            bookViewMode = state.bookViewMode,
                            bookPinReadingFirst = state.bookPinReadingFirst,
                            bookStackSeries = state.bookStackSeries,
                            openedSeriesKey = state.openedSeriesKey,
                            seriesBooksPage = state.seriesBooksPage,
                            bookShelfCounts = state.bookShelfCounts,
                            selectedBookForDetails = state.selectedBookForDetails,
                            showBooksSortSheet = state.showBooksSortSheet,
                            feedUnseenPage = state.feedUnseenPage,
                            feedSeenPage = state.feedSeenPage,
                            feedUnseenScrollResetGeneration = state.feedUnseenScrollResetGeneration,
                            feedArticlesPerPage = state.feedArticlesPerPage,
                            laterArticlesPerPage = state.laterArticlesPerPage,
                            laterPage = state.laterPage,
                            archivePage = state.archivePage,
                            booksPage = state.booksPage,
                            booksScrollResetGeneration = state.booksScrollResetGeneration,
                            seriesBooksScrollResetGeneration = state.seriesBooksScrollResetGeneration,
                            sessionSeenIds = state.sessionSeenIds,
                            nonEInkMode = state.nonEInkMode,
                            isScreenInteractive = state.isScreenInteractive,
                            activeDownloads = state.activeDownloads,
                            readingCharsPerMinuteByTab = state.readingCharsPerMinuteByTab,
                            accountSnapshot = state.accountSnapshot,
                            tabStatusBySlot = state.tabStatusBySlot,
                            currentTabSyncProgress = viewModel::currentTabSyncProgress,
                            laterCapabilities = state.laterCapabilities,
                            allDescriptors = backendRegistry.allDescriptors(),
                            homeToastMessage = state.homeToastMessage,
                            isLoadingMoreFeed = state.isLoadingMoreFeed,
                            isLoadingMoreArchive = state.isLoadingMoreArchive,
                            onSelectTab = viewModel::selectHomeTab,
                            onUseAccountForTab = viewModel::useAccountForTab,
                            onConnectProvider = { provider, tab ->
                                viewModel.openConnectSource(
                                    provider = provider,
                                    targetTab = tab,
                                    returnToAccounts = false,
                                )
                            },
                            onReauthAccount = { provider, tab, accountId ->
                                viewModel.openConnectSource(
                                    provider = provider,
                                    targetTab = tab,
                                    reauthAccountId = accountId,
                                    returnToAccounts = false,
                                )
                            },
                            onSelectFeedFilter = viewModel::selectFeedFilter,
                            onOpenFeedDestination = { dest -> viewModel.openFeedDestination(dest) },
                            onNavigateBackToFeedDirectory = viewModel::navigateBackToFeedDirectory,
                            onToggleFeedFolderExpanded = viewModel::toggleFolderExpanded,
                            onToggleFeedHideReadFeeds = viewModel::toggleFeedHideReadFeeds,
                            onSelectFeedSortOrder = viewModel::selectFeedSortOrder,
                            onSetFeedAutoMarkRead = viewModel::setFeedAutoMarkRead,
                            onSetFeedSortSheetVisible = viewModel::setShowFeedSortSheet,
                            onFeedDirectoryPageChange = viewModel::setFeedDirectoryPage,
                            onFeedDirectoryRowsPerPageChange = viewModel::setFeedDirectoryRowsPerPage,
                            onRequestMarkDirectoryScopeRead = viewModel::requestMarkDirectoryScopeRead,
                            onDismissMarkDirectoryScopeRead = viewModel::dismissMarkDirectoryScopeRead,
                            onConfirmMarkDirectoryScopeRead = viewModel::confirmMarkDirectoryScopeRead,
                            onOpenAddFeedOrFolder = viewModel::openAddFeedOrFolderEntry,
                            onOpenAddFeedSheet = viewModel::openAddFeedSheet,
                            onOpenCreateFolderSheet = viewModel::openCreateFolderSheet,
                            onOpenEditFeedSheet = viewModel::openEditFeedSheet,
                            onOpenEditFolderSheet = viewModel::openEditFolderSheet,
                            onDismissFeedManageSheet = viewModel::dismissManageSheet,
                            onUpdateFeedManageSheet = viewModel::updateManageSheet,
                            onSubmitAddFeed = viewModel::submitAddFeed,
                            onSubmitCreateFolder = viewModel::submitCreateFolder,
                            onSubmitEditFeed = viewModel::submitEditFeed,
                            onSubmitUnsubscribeFeed = viewModel::submitUnsubscribeFeed,
                            onSubmitRenameFolder = viewModel::submitRenameFolder,
                            onSubmitDeleteFolder = viewModel::submitDeleteFolder,
                            onSelectArticleFilter = viewModel::selectArticleFilter,
                            onFeedUnseenPageChange = viewModel::setFeedUnseenPage,
                            onFeedSeenPageChange = viewModel::setFeedSeenPage,
                            onFeedArticlesPerPageChange = viewModel::setFeedArticlesPerPage,
                            onLaterArticlesPerPageChange = viewModel::setLaterArticlesPerPage,
                            onAdvancePastFinalFeedUnseenPage = viewModel::advancePastFinalFeedUnseenPage,
                            onAdvancePastFinalFeedSeenPage = viewModel::advancePastFinalFeedSeenPage,
                            onMarkFeedArticlesSeenOnScroll = viewModel::markFeedArticlesSeenOnScroll,
                            onMarkAllFeedUnseenSeen = viewModel::markAllFeedUnseenSeen,
                            onToggleFeedSeen = viewModel::toggleFeedArticleSeen,
                            onSaveFeedToLater = viewModel::saveFeedArticleToLater,
                            onToggleLaterArchive = viewModel::toggleLaterArticleArchive,
                            onToggleLaterFavorite = viewModel::toggleLaterArticleFavorite,
                            onLaterPageChange = viewModel::setLaterPage,
                            onArchivePageChange = viewModel::setArchivePage,
                            onAdvancePastFinalArchivePage = viewModel::advancePastFinalArchivePage,
                            onBooksPageChange = viewModel::setBooksPage,
                            onSeriesBooksPageChange = viewModel::setSeriesBooksPage,
                            onSelectBookShelfFilter = viewModel::selectBookShelfFilter,
                            onSelectBookSortOption = viewModel::selectBookSortOption,
                            onSelectBookViewMode = viewModel::selectBookViewMode,
                            onSetBookPinReadingFirst = viewModel::setBookPinReadingFirst,
                            onSetBookStackSeries = viewModel::setBookStackSeries,
                            onSetBooksSortSheetVisible = viewModel::setBooksSortSheetVisible,
                            onOpenSeriesStack = viewModel::openSeriesStack,
                            onCloseSeriesStack = viewModel::closeSeriesStack,
                            onOpenBookDetails = viewModel::openBookDetails,
                            onCloseBookDetails = viewModel::closeBookDetails,
                            onSetBookStatus = viewModel::setBookStatus,
                            onToggleBookFavorite = viewModel::toggleBookFavorite,
                            onDownloadBook = viewModel::downloadBookNow,
                            onRemoveBookDownload = viewModel::removeBookDownload,
                            onResetPageToZero = viewModel::resetCurrentHomePageToZero,
                            onSyncNow = { viewModel.syncNow() },
                            onOpenSettings = viewModel::openSettings,
                            onOpenDocument = viewModel::openDocument,
                            getHomeScrollPosition = viewModel::getHomeScrollPosition,
                            getHomeScrollGeneration = viewModel::getHomeScrollGeneration,
                            onSaveHomeScrollPosition = viewModel::saveHomeScrollPosition,
                            peekCachedCover = viewModel::peekCachedCoverBitmap,
                            loadCoverBitmap = viewModel::loadCoverBitmap,
                            faviconCacheVersion = state.faviconCacheVersion,
                            peekCachedFavicon = viewModel::peekCachedFavicon,
                            loadFaviconsForPage = viewModel::loadFaviconsForPage,
                            loadFaviconBitmap = viewModel::loadFaviconBitmap,
                            peekCachedSubscriptionFavicon = viewModel::peekCachedSubscriptionFavicon,
                            loadSubscriptionFaviconBitmap = viewModel::loadSubscriptionFaviconBitmap,
                            loadSubscriptionFaviconsForPage = viewModel::loadSubscriptionFaviconsForPage,
                            appliedHorizontalCutoutDp = appliedHorizontalCutoutDp,
                            selectedBookXRayState = state.selectedBookForDetails?.id?.let {
                                state.xrayState.bookStatesByDocId[it]
                            },
                            xrayHasApiKey = state.xrayState.hasApiKey,
                            xrayCellularConfirmDocId = state.xrayState.cellularConfirmDocId,
                            xrayCellularConfirmIsFullBook = state.xrayState.cellularConfirmIsFullBook,
                            onPrepareOrResumeXRay = { id -> viewModel.prepareOrResumeXRay(id) },
                            onIndexFullBookXRay = { id -> viewModel.indexFullBookXRay(id) },
                            onPauseXRay = viewModel::pauseXRayIndexing,
                            onConfirmXRayCellular = { id, allow ->
                                viewModel.confirmXRayCellular(id, allowCellular = allow)
                            },
                            onDismissXRayCellularConfirm = viewModel::dismissXRayCellularConfirm,
                            onOpenXRayConfig = viewModel::openXRayConfig,
                            isOnline = state.isNetworkOnline,
                            isUnmeteredWifi = state.isUnmeteredWifi,
                            onIndexNowOnMeteredXRay = { id -> viewModel.prepareOrResumeXRay(id, allowCellular = true) },
                        )
                    }

                    is AppRoute.Reader -> {
                        ReaderRouteHost(
                            route = route,
                            state = state,
                            effectiveOverlaySnapshot = effectiveOverlaySnapshot,
                            rawCutoutInsets = rawCutoutInsets,
                            showMuditaDisplayMode = showMuditaDisplayMode,
                            readerOverlayTopInset = readerOverlayTopInset,
                            viewModel = viewModel,
                            onTopBarVisibleChanged = { readerTopBarVisible = it },
                        )
                    }

                    is AppRoute.Toc -> {
                        val currentCharOffset = resolveActiveReaderCharOffset(
                            paginatedDocument = state.paginatedDocument,
                            currentPage = state.currentReaderPage,
                            dualPane = state.isEffectiveDualPane,
                        )
                        TocScreen(
                            toc = state.parsedDocument?.toc.orEmpty(),
                            parsedDocument = state.parsedDocument,
                            currentCharOffset = currentCharOffset,
                            tocPage = state.tocPage,
                            tocTotalPages = state.tocTotalPages,
                            onBack = viewModel::navigateBack,
                            onTocPageChange = viewModel::setTocPage,
                            onTocTotalPagesChange = viewModel::setTocTotalPages,
                            onSelectEntry = viewModel::jumpToTocEntry,
                            appliedHorizontalCutoutDp = appliedHorizontalCutoutDp,
                        )
                    }

                    is AppRoute.XRay -> {
                        XRayScreenHost(
                            docId = route.docId,
                            nonEInkMode = false,
                            hostedInSheet = false,
                        )
                    }

                    AppRoute.Settings -> {
                        SettingsScreen(
                            nightModeSetting = state.nightModeSetting,
                            wifiOnlyDownloads = state.wifiOnlyDownloads,
                            postSessionsToFeed = state.postSessionsToFeed,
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
                            onBack = viewModel::navigateBack,
                            onSetWifiOnlyDownloads = viewModel::setWifiOnlyDownloads,
                            onSetPostSessionsToFeed = viewModel::setPostSessionsToFeed,
                            onSetNonEInkMode = viewModel::setNonEInkMode,
                            onOpenDevSettings = viewModel::openDevSettings,
                            onOpenAccounts = viewModel::openAccounts,
                            accountsButtonLabel = state.accountsButtonLabel,
                            xRaySummary = state.xrayState.formatConfigSummary(),
                            onOpenXRayConfig = viewModel::openXRayConfig,
                            showPostToFeed = state.booksCapabilities.supportsReadingSessions,
                            appliedHorizontalCutoutDp = appliedHorizontalCutoutDp,
                        )
                    }

                    AppRoute.AppearanceSettings -> {
                        EInkSettingsRoutes.Appearance(
                            appearance = state.appearanceState,
                            onBack = viewModel::navigateBack,
                            onSetNightModeSetting = viewModel::setNightModeSetting,
                            onSetDarkAppIcon = viewModel::setDarkAppIcon,
                            onSetLauncherIconStyle = viewModel::setLauncherIconStyle,
                            onSetMuditaDisplayMode = viewModel::setMuditaDisplayMode,
                            onSetLightColorTheme = viewModel::setLightColorTheme,
                            onSetDarkColorTheme = viewModel::setDarkColorTheme,
                            appliedHorizontalCutoutDp = appliedHorizontalCutoutDp,
                        )
                    }

                    is AppRoute.XRayConfig -> {
                        XRayConfigScreen(
                            hasApiKey = state.xrayState.hasApiKey,
                            apiKeyInput = state.xrayState.configDraftKey,
                            modelId = state.xrayState.modelId,
                            autoIndexOnWifi = state.xrayState.autoIndexOnWifi,
                            testStatus = state.xrayState.configTestStatus,
                            cacheStats = state.xrayState.configCacheStats,
                            isClearingAllData = state.xrayState.isClearingAllData,
                            availableModels = state.xrayState.availableModels,
                            isLoadingModels = state.xrayState.isLoadingModels,
                            modelsLoadError = state.xrayState.modelsLoadError,
                            onApiKeyInputChanged = viewModel::updateXRayConfigDraftKey,
                            onSaveApiKey = viewModel::saveXRayApiKey,
                            onClearApiKey = viewModel::clearXRayApiKey,
                            onTestApiKey = viewModel::testXRayApiKey,
                            onSelectModelPreset = viewModel::selectXRayModelPreset,
                            onSelectModelId = { viewModel.selectXRayModelId(it) },
                            onLoadAvailableModels = viewModel::loadXRayAvailableModels,
                            thinkingLevel = state.xrayState.thinkingLevel,
                            onSelectThinkingLevel = viewModel::selectXRayThinkingLevel,
                            onSetAutoIndexOnWifi = viewModel::setXRayAutoIndexOnWifi,
                            onClearAllData = viewModel::clearAllXRayData,
                            onBack = viewModel::navigateBack,
                            appliedHorizontalCutoutDp = appliedHorizontalCutoutDp,
                        )
                    }

                    AppRoute.UiFontPicker -> {
                        EInkSettingsRoutes.UiFontPicker(
                            appearance = state.appearanceState,
                            userFonts = state.userFonts,
                            customFontFolderName = state.customFontFolderName,
                            isScanningCustomFonts = state.isScanningCustomFonts,
                            onBack = viewModel::navigateBack,
                            onSelectUiFontSelection = viewModel::setUiFontSelection,
                            onSelectUiFontScalePercent = viewModel::setUiFontScalePercent,
                            onSelectCustomFontFolder = viewModel::selectCustomFontFolder,
                            onRescanCustomFontFolder = viewModel::rescanCustomFontFolder,
                            onClearCustomFontFolder = viewModel::clearCustomFontFolder,
                            appliedHorizontalCutoutDp = appliedHorizontalCutoutDp,
                        )
                    }

                    AppRoute.DevSettings -> {
                        EInkSettingsRoutes.DevSettings(
                            appearance = state.appearanceState,
                            storageSummary = EInkFormatters.formatStorageSummary(state.storageStats),
                            muditaDisplayModeController = muditaDisplayModeController,
                            onBack = viewModel::navigateBack,
                            onSetKompaktPreviewMode = viewModel::setKompaktPreviewMode,
                            onRefreshStorageStats = viewModel::refreshStorageStats,
                            onSetMuditaKompaktMode = viewModel::setMuditaKompaktMode,
                            onClearUnpinnedCache = viewModel::clearUnpinnedCache,
                            cutoutOverlayMode = state.cutoutOverlayMode,
                            cutoutDiagnosticsSummary = formatCutoutDiagnosticsSummary(cutoutState.snapshot),
                            onSetCutoutOverlayMode = viewModel::setCutoutOverlayMode,
                            appliedHorizontalCutoutDp = appliedHorizontalCutoutDp,
                        )
                    }
                }
                }
                    }

                    val sheetPickerState = rememberEInkPickerState()
                    LaunchedEffect(state.route) {
                        if (state.route !is AppRoute.XRay && sheetPickerState.activePicker != null) {
                            sheetPickerState.dismiss()
                        }
                    }

                    EInkPickerHost(
                        pickerState = sheetPickerState,
                        modifier = Modifier.fillMaxSize(),
                    ) {
                        Box(modifier = Modifier.fillMaxSize()) {
                            EInkAnimatedBottomSheet(
                                visible = state.nonEInkMode && state.route is AppRoute.Toc,
                                onDismiss = viewModel::navigateBack,
                            ) {
                                val currentCharOffset = resolveActiveReaderCharOffset(
                                    paginatedDocument = state.paginatedDocument,
                                    currentPage = state.currentReaderPage,
                                    dualPane = state.isEffectiveDualPane,
                                )
                                TocScreen(
                                    toc = state.parsedDocument?.toc.orEmpty(),
                                    parsedDocument = state.parsedDocument,
                                    currentCharOffset = currentCharOffset,
                                    tocPage = state.tocPage,
                                    tocTotalPages = state.tocTotalPages,
                                    onBack = viewModel::navigateBack,
                                    onTocPageChange = viewModel::setTocPage,
                                    onTocTotalPagesChange = viewModel::setTocTotalPages,
                                    onSelectEntry = viewModel::jumpToTocEntry,
                                    appliedHorizontalCutoutDp = appliedHorizontalCutoutDp,
                                    nonEInkMode = true,
                                    hostedInSheet = true,
                                )
                            }

                            EInkAnimatedBottomSheet(
                                visible = state.nonEInkMode && state.route is AppRoute.XRay,
                                onDismiss = viewModel::navigateBack,
                                swipeDismissEnabled = state.xrayState.selectedEntityCard == null &&
                                    state.xrayState.cellularConfirmDocId == null &&
                                    sheetPickerState.activePicker == null,
                            ) {
                                val xrayDocId = (state.route as? AppRoute.XRay)?.docId
                                    ?: state.activeDoc?.id.orEmpty()
                                XRayScreenHost(
                                    docId = xrayDocId,
                                    nonEInkMode = true,
                                    hostedInSheet = true,
                                )
                            }

                            val activeXRayRoute = state.route as? AppRoute.XRay
                            if (state.nonEInkMode && activeXRayRoute != null) {
                                if (state.xrayState.cellularConfirmDocId == activeXRayRoute.docId) {
                                    XRayCellularConfirmDialog(
                                        onUseCellular = {
                                            viewModel.confirmXRayCellular(activeXRayRoute.docId, allowCellular = true)
                                        },
                                        onQueueWifiOnly = {
                                            viewModel.confirmXRayCellular(activeXRayRoute.docId, allowCellular = false)
                                        },
                                        onCancel = viewModel::dismissXRayCellularConfirm,
                                        isFullBook = state.xrayState.cellularConfirmIsFullBook,
                                    )
                                }
                            }
                            EInkAnimatedBottomSheet(
                                value = if (state.nonEInkMode && activeXRayRoute != null) state.xrayState.selectedEntityCard else null,
                                onDismiss = viewModel::dismissXRayEntityCard,
                            ) { card ->
                                XRayEntityCardSheet(
                                    card = card,
                                    onDismiss = viewModel::dismissXRayEntityCard,
                                    horizontalCutoutInset = appliedHorizontalCutoutDp,
                                    hostedInSheet = true,
                                    nonEInkMode = state.nonEInkMode,
                                )
                            }
                        }
                    }
                }
            }
            }
            if (state.cutoutOverlayMode != CutoutOverlayMode.OFF &&
                state.kompaktPreviewMode == KompaktPreviewMode.OFF
            ) {
                EInkCameraCutoutOverlay(
                    mode = state.cutoutOverlayMode,
                    cutoutState = cutoutState,
                )
            }
        }
    }
}

@Composable
private fun ReaderRouteHost(
    route: AppRoute.Reader,
    state: ReaderUiState,
    effectiveOverlaySnapshot: ReaderOverlayRenderSnapshot,
    rawCutoutInsets: DisplayCutoutInsets,
    showMuditaDisplayMode: Boolean,
    readerOverlayTopInset: Dp,
    viewModel: ReaderViewModel,
    onTopBarVisibleChanged: (Boolean) -> Unit,
) {
    var retainedReaderSnapshot by remember(route.docId) {
        mutableStateOf<RetainedReaderRouteSnapshot?>(null)
    }
    val isLiveReaderForDoc = (state.route is AppRoute.Reader && (state.route as AppRoute.Reader).docId == route.docId) ||
        (state.route is AppRoute.Toc && (state.route as AppRoute.Toc).docId == route.docId) ||
        (state.route is AppRoute.XRay && (state.route as AppRoute.XRay).docId == route.docId)
    if (isLiveReaderForDoc && state.activeDoc != null) {
        retainedReaderSnapshot = RetainedReaderRouteSnapshot(
            doc = state.activeDoc,
            parsedDocument = state.parsedDocument,
            paginatedDocument = state.paginatedDocument,
            currentPage = state.currentReaderPage,
        )
    }
    val effectiveDoc = if (isLiveReaderForDoc) state.activeDoc else retainedReaderSnapshot?.doc
    val effectiveParsed = if (isLiveReaderForDoc) state.parsedDocument else retainedReaderSnapshot?.parsedDocument
    val effectivePaginated = if (isLiveReaderForDoc) state.paginatedDocument else retainedReaderSnapshot?.paginatedDocument
    val effectivePage = if (isLiveReaderForDoc) state.currentReaderPage else (retainedReaderSnapshot?.currentPage ?: state.currentReaderPage)
    ReaderScreen(
        doc = effectiveDoc,
        parsedDocument = effectiveParsed,
        paginatedDocument = effectivePaginated,
        currentPage = effectivePage,
        formatting = state.formatting,
        footerMetricMode = state.footerMetricMode,
        compactBookFooterShowClock = state.compactBookFooterShowClock,
        readingCharsPerMinute = state.readingCharsPerMinute,
        nightModeSetting = state.nightModeSetting,
        nonEInkMode = state.nonEInkMode,
        paginationEnabled = state.readerPaginationEnabled,
        isScreenInteractive = state.isScreenInteractive,
        isDownloading = state.isDownloadingDocument,
        isLoading = state.isLoadingDocument,
        loadError = state.documentLoadError,
        showOverlay = effectiveOverlaySnapshot.showOverlay,
        showFormattingSheet = effectiveOverlaySnapshot.showFormattingSheet,
        confirmAction = effectiveOverlaySnapshot.confirmAction,
        selectedLinkUrl = effectiveOverlaySnapshot.selectedLinkUrl,
        shareSheetState = effectiveOverlaySnapshot.shareSheetState,
        pendingExternalShare = state.pendingExternalShare.takeIf {
            state.route is AppRoute.Reader && (state.route as AppRoute.Reader).docId == route.docId
        },
        activeFootnote = effectiveOverlaySnapshot.activeFootnote,
        activeFootnotePage = state.activeFootnotePage,
        activeTableBlockIndex = effectiveOverlaySnapshot.activeTableBlockIndex,
        activeTableTitle = state.activeTableTitle,
        activeTableColPage = state.activeTableColPage,
        activeTableRowPage = state.activeTableRowPage,
        activeTablePinFirstColumn = state.activeTablePinFirstColumn,
        activeImageBlockIndex = effectiveOverlaySnapshot.activeImageBlockIndex,
        activeImageTitle = state.activeImageTitle,
        activeImageColPage = state.activeImageColPage,
        activeImageRowPage = state.activeImageRowPage,
        activeImageAlt = effectiveOverlaySnapshot.activeImageAlt,
        wordLookupSheet = effectiveOverlaySnapshot.wordLookupSheet,
        remoteProgressSyncSheet = effectiveOverlaySnapshot.remoteProgressSyncSheet,
        footnoteReturnAnchor = state.footnoteReturnAnchor,
        readerJumpSeq = state.readerJumpSeq,
        cutoutInsets = rawCutoutInsets,
        supportsDualPane = state.activeConfigBucket.supportsDualPane,
        isDualPane = state.isEffectiveDualPane,
        canSharePublicLink = effectiveDoc?.let { doc ->
            !doc.isBook &&
                doc.isFeed &&
                state.capabilitiesFor(doc.resolvedTabSlot).supportsPublicShareLink
        } == true,
        onViewportMeasured = viewModel::paginateReaderViewport,
        onPrevPage = viewModel::prevReaderPage,
        onNextPage = viewModel::nextReaderPage,
        onPrevChapter = viewModel::prevChapter,
        onNextChapter = viewModel::nextChapter,
        onGoToPage = viewModel::goToReaderPage,
        onScrollPageChanged = viewModel::onScrollReaderPageVisible,
        onToggleOverlay = viewModel::toggleReaderOverlay,
        onSetOverlayVisible = viewModel::setReaderOverlayVisible,
        onBack = viewModel::closeReaderToHome,
        onOpenToc = viewModel::openToc,
        onOpenXRay = viewModel::openXRay,
        onToggleFormattingSheet = viewModel::toggleFormattingSheet,
        onOpenLinkActionSheet = viewModel::openLinkActionSheet,
        onDismissLinkActionSheet = viewModel::dismissLinkActionSheet,
        onOpenShareSheet = viewModel::openShareSheet,
        onDismissShareSheet = viewModel::dismissShareSheet,
        onShareActiveOriginalLink = viewModel::shareActiveOriginalLink,
        onShareActivePublicLink = viewModel::shareActivePublicLink,
        onRevokeActivePublicLink = viewModel::revokeActivePublicLink,
        onPublicShareLinkCopied = viewModel::onPublicShareLinkCopied,
        onConsumePendingExternalShare = viewModel::consumePendingExternalShare,
        onOpenFootnote = viewModel::openFootnote,
        onDismissFootnote = viewModel::dismissFootnote,
        onSetFootnotePage = viewModel::setActiveFootnotePage,
        onSetFootnoteTotalPages = viewModel::setActiveFootnoteTotalPages,
        onJumpToActiveFootnote = viewModel::jumpToActiveFootnote,
        onOpenTableViewer = viewModel::openTableViewer,
        onDismissTableViewer = viewModel::dismissTableViewer,
        onSetTableColPage = viewModel::setActiveTableColPage,
        onSetTableRowPage = viewModel::setActiveTableRowPage,
        onToggleTablePinFirstColumn = viewModel::toggleTablePinFirstColumn,
        onSetTableViewerPageBounds = viewModel::setTableViewerPageBounds,
        onOpenImageViewer = viewModel::openImageViewer,
        onDismissImageViewer = viewModel::dismissImageViewer,
        onSetImageColPage = viewModel::setActiveImageColPage,
        onSetImageRowPage = viewModel::setActiveImageRowPage,
        onSetImageViewerPageBounds = viewModel::setImageViewerPageBounds,
        onOpenImageAlt = viewModel::openImageAlt,
        onDismissImageAlt = viewModel::dismissImageAlt,
        onBookWordLongPressed = viewModel::onBookWordLongPressed,
        onExplainWordOnline = viewModel::explainWordOnline,
        onDismissWordLookup = viewModel::dismissWordLookupSheet,
        onJumpToRemoteProgress = viewModel::jumpToRemoteSyncedProgress,
        onDismissRemoteProgressSyncSheet = viewModel::dismissRemoteProgressSyncSheet,
        onReturnFromFootnoteJump = viewModel::returnFromFootnoteJump,
        onDismissFootnoteReturnAnchor = viewModel::dismissFootnoteReturnAnchor,
        onJumpToBacklink = viewModel::jumpToBacklink,
        onSaveLinkToLater = viewModel::saveLinkUrlToLater,
        onRequestConfirmAction = viewModel::requestConfirmAction,
        onConfirmPendingAction = viewModel::confirmPendingAction,
        onCancelConfirmAction = viewModel::cancelConfirmAction,
        onSaveFeedToLater = viewModel::saveActiveFeedArticleToLater,
        onMarkFeedUnseen = viewModel::markActiveFeedArticleUnseen,
        onToggleFavorite = viewModel::toggleActiveDocumentFavorite,
        onSetBookStatus = { status ->
            state.activeDoc?.let { doc ->
                viewModel.setBookStatus(doc.id, status)
            }
        },
        onRetryLoad = viewModel::retryOpenActiveDocument,
        readingFontSelection = state.activeReadingFontSelection,
        userFonts = state.userFonts,
        readingTabDisplayName = when (state.activeReadingTabKey) {
            HomeTabKey.FEED -> "Feed"
            HomeTabKey.LATER -> "Saved"
            HomeTabKey.BOOKS -> "Books"
        },
        onSetReadingFontSelection = viewModel::setReadingFontSelection,
        onSetFontSizeSp = viewModel::setFontSizeSp,
        onSetLineHeightMultiplier = viewModel::setLineHeightMultiplier,
        onSetHorizontalMarginDp = viewModel::setHorizontalMarginDp,
        onSetVerticalMarginDp = viewModel::setVerticalMarginDp,
        onSetJustified = viewModel::setJustified,
        onSetDualPane = viewModel::setDualPane,
        onSetNightModeSetting = viewModel::setNightModeSetting,
        onSetPaginationEnabled = viewModel::setReaderPaginationEnabled,
        muditaDisplayMode = state.activeReaderMuditaDisplayMode.takeIf { showMuditaDisplayMode },
        onSetMuditaDisplayMode = viewModel::setActiveReaderMuditaDisplayMode,
        hasBookStyleOverride = state.hasActiveBookStyleOverride,
        onSetPublisherStyles = viewModel::setActiveBookPublisherStyles,
        onResetPublisherStyles = viewModel::resetActiveBookPublisherStyles,
        onCycleFooterMetricMode = viewModel::cycleFooterMetricMode,
        onToggleCompactBookFooterShowClock = viewModel::toggleCompactBookFooterShowClock,
        peekInlineImageBitmap = viewModel::peekLocalFileBitmap,
        loadInlineImageBitmap = viewModel::loadInlineImageBitmap,
        peekInlineImageRegionBitmap = viewModel::peekLocalFileRegionBitmap,
        loadInlineImageRegionBitmap = viewModel::loadInlineImageRegionBitmap,
        peekViewerImageBitmap = viewModel::peekViewerImageBitmap,
        loadViewerImageBitmap = viewModel::loadViewerImageBitmap,
        loadViewerHighResImage = viewModel::loadViewerHighResImage,
        loadAnimatedMediaFile = viewModel::loadAnimatedMediaFile,
        imageLoadContext = state.readerImageLoadContext,
        showFetchFullArticle = state.activeDoc?.let { active ->
            shouldShowFetchFullArticle(
                doc = active,
                capabilities = state.capabilitiesFor(active.resolvedTabSlot),
            )
        } == true,
        isFetchingFullArticle = state.isFetchingFullArticle,
        onFetchFullArticle = viewModel::fetchFullArticleForActiveDoc,
        showFeedAutoFullText = state.canToggleFeedAutoFullText,
        feedAutoFullTextEnabled = state.isActiveFeedAutoFullText,
        feedAutoFullTextBusy = state.isUpdatingFeedAutoFullText,
        feedAutoFullTextSourceName = state.activeDoc?.sourceName.orEmpty(),
        onSetFeedAutoFullText = viewModel::setActiveFeedAutoFullText,
        toastMessage = state.readerToastMessage,
        onDismissToast = viewModel::dismissReaderToast,
        onTopBarVisibleChanged = onTopBarVisibleChanged,
        overlayTopInset = readerOverlayTopInset,
    )
}

private const val READER_OVERLAY_DISPLAY_MODE_GATE_TIMEOUT_MS = 50L

private data class ReaderOverlayRenderSnapshot(
    val showOverlay: Boolean = false,
    val showFormattingSheet: Boolean = false,
    val confirmAction: ConfirmAction = ConfirmAction.NONE,
    val selectedLinkUrl: String? = null,
    val shareSheetState: ReaderShareSheetState? = null,
    val activeFootnote: FootnoteDefinition? = null,
    val activeTableBlockIndex: Int? = null,
    val activeImageBlockIndex: Int? = null,
    val activeImageAlt: ImageAltText? = null,
    val wordLookupSheet: WordLookupSheetState? = null,
    val remoteProgressSyncSheet: RemoteProgressSyncSheetState? = null,
    val hasAnyOverlay: Boolean = false,
)

private data class RetainedReaderRouteSnapshot(
    val doc: ReaderDocumentEntity?,
    val parsedDocument: ParsedDocument?,
    val paginatedDocument: PaginatedDocument?,
    val currentPage: Int,
)

internal fun hasActiveReaderOverlay(state: ReaderUiState): Boolean =
    state.route is AppRoute.Reader && (
        state.showOverlay ||
            state.showFormattingSheet ||
            state.confirmAction != ConfirmAction.NONE ||
            state.selectedLinkUrl != null ||
            state.shareSheetState != null ||
            state.activeFootnoteId != null ||
            state.activeTableBlockIndex != null ||
            state.activeImageBlockIndex != null ||
            state.activeImageAlt != null ||
            state.wordLookupSheet != null ||
            state.remoteProgressSyncSheet != null
        )

internal fun isReaderSwipeBackEnabled(
    pushNavRoute: AppRoute,
    state: ReaderUiState,
): Boolean {
    if (pushNavRoute !is AppRoute.Reader) return true
    return !state.isEffectiveReaderPaginated &&
        state.route is AppRoute.Reader &&
        state.activeFootnoteId == null &&
        state.selectedLinkUrl == null &&
        state.shareSheetState == null &&
        state.activeTableBlockIndex == null &&
        state.activeImageBlockIndex == null &&
        state.activeImageAlt == null &&
        state.wordLookupSheet == null &&
        state.remoteProgressSyncSheet == null &&
        state.confirmAction == ConfirmAction.NONE &&
        !state.showFormattingSheet &&
        !state.showOverlay &&
        state.footnoteReturnAnchor == null
}

internal fun resolveReaderStatusBarVisible(
    state: ReaderUiState,
    effectiveShowOverlay: Boolean,
    pushNavRoute: AppRoute,
    readerTopBarVisible: Boolean,
): Boolean {
    if (state.activeTableBlockIndex != null || state.activeImageBlockIndex != null) return false
    val nonImmersiveRoute =
        state.route !is AppRoute.Reader &&
            !(state.nonEInkMode && (state.route is AppRoute.Toc || state.route is AppRoute.XRay))
    return nonImmersiveRoute ||
        effectiveShowOverlay ||
        (pushNavRoute is AppRoute.Reader && readerTopBarVisible)
}

internal fun resolveReaderMuditaDisplayMode(
    route: AppRoute,
    appDisplayMode: MuditaDisplayMode,
    activeReadingTabKey: HomeTabKey,
    readerDisplayModes: Map<HomeTabKey, MuditaDisplayMode>,
    hasActiveReaderOverlay: Boolean = false,
): MuditaDisplayMode = when (route) {
    is AppRoute.Reader -> {
        val baseMode = readerDisplayModes[activeReadingTabKey] ?: MuditaDisplayMode.READER_DEFAULT
        if (hasActiveReaderOverlay && baseMode.isSlowerThanSpeed) {
            MuditaDisplayMode.SPEED
        } else {
            baseMode
        }
    }
    is AppRoute.XRay -> if (appDisplayMode.isSlowerThanSpeed) MuditaDisplayMode.SPEED else appDisplayMode
    else -> appDisplayMode
}
