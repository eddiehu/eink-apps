package com.epod.reader

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Bundle
import android.os.PowerManager
import android.os.SystemClock
import android.view.KeyEvent
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.platform.LocalContext
import androidx.core.content.ContextCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import com.epod.reader.data.KompaktPreviewMode
import com.epod.reader.ui.AppRoute
import com.epod.reader.ui.ReaderViewModel
import com.epod.reader.ui.components.KompaktPreviewContainer
import com.epod.reader.ui.screens.DevSettingsScreen
import com.epod.reader.ui.screens.HomeScreen
import com.epod.reader.ui.screens.LoginScreen
import com.epod.reader.ui.screens.ReaderScreen
import com.epod.reader.ui.screens.SettingsScreen
import com.epod.reader.ui.screens.TocScreen
import com.epod.reader.ui.theme.EInkTheme

class MainActivity : ComponentActivity() {

    private var activeViewModel: ReaderViewModel? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        val activityCreateRealtimeMs = SystemClock.elapsedRealtime()
        super.onCreate(savedInstanceState)
        WindowCompat.setDecorFitsSystemWindows(window, false)

        val container = (application as ReaderApplication).container
        val viewModelFactory = ReaderViewModel.Factory.fromContainer(container)

        setContent {
            val viewModel: ReaderViewModel = viewModel(factory = viewModelFactory)
            activeViewModel = viewModel
            ReaderAppShell(
                viewModel = viewModel,
                onFirstFrameDrawn = {
                    ReaderApplication.recordColdStartFullyDrawn(activityCreateRealtimeMs)
                    runCatching { reportFullyDrawn() }
                },
                onApplySystemBars = { nightMode, backgroundArgb, immersiveReader ->
                    @Suppress("DEPRECATION")
                    run {
                        window.statusBarColor = backgroundArgb
                        window.navigationBarColor = backgroundArgb
                    }
                    val controller = WindowInsetsControllerCompat(window, window.decorView)
                    controller.isAppearanceLightStatusBars = !nightMode
                    controller.isAppearanceLightNavigationBars = !nightMode
                    controller.systemBarsBehavior =
                        WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
                    if (immersiveReader) {
                        controller.hide(WindowInsetsCompat.Type.statusBars())
                    } else {
                        controller.show(WindowInsetsCompat.Type.statusBars())
                    }
                },
            )
        }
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
    onFirstFrameDrawn: () -> Unit,
    onApplySystemBars: (nightMode: Boolean, backgroundArgb: Int, immersiveReader: Boolean) -> Unit,
) {
    val state by viewModel.uiState.collectAsStateWithLifecycle()
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current

    LaunchedEffect(Unit) {
        viewModel.onScreenInteractiveChanged(queryPowerInteractive(context))
        withFrameNanos { }
        onFirstFrameDrawn()
    }

    DisposableEffect(lifecycleOwner, context) {
        val observer = LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_START -> {
                    viewModel.onScreenInteractiveChanged(queryPowerInteractive(context))
                    viewModel.onForegroundStart()
                }

                Lifecycle.Event.ON_RESUME -> {
                    viewModel.onScreenInteractiveChanged(queryPowerInteractive(context))
                }

                Lifecycle.Event.ON_STOP -> {
                    viewModel.onScreenInteractiveChanged(queryPowerInteractive(context))
                    viewModel.onBackgroundStop()
                }

                else -> Unit
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    DisposableEffect(context) {
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(ctx: Context?, intent: Intent?) {
                val interactive = when (intent?.action) {
                    Intent.ACTION_SCREEN_OFF -> false
                    Intent.ACTION_SCREEN_ON, Intent.ACTION_USER_PRESENT -> true
                    else -> queryPowerInteractive(context)
                }
                viewModel.onScreenInteractiveChanged(interactive)
            }
        }
        val filter = IntentFilter().apply {
            addAction(Intent.ACTION_SCREEN_ON)
            addAction(Intent.ACTION_SCREEN_OFF)
            addAction(Intent.ACTION_USER_PRESENT)
        }
        runCatching {
            ContextCompat.registerReceiver(
                context,
                receiver,
                filter,
                ContextCompat.RECEIVER_NOT_EXPORTED,
            )
        }
        onDispose { runCatching { context.unregisterReceiver(receiver) } }
    }

    EInkTheme(nightMode = state.nightMode) {
        val colors = EInkTheme.colors
        val bgArgb = colors.background.toArgb()
        val immersive = state.isImmersiveReader

        LaunchedEffect(state.nightMode, bgArgb, immersive) {
            onApplySystemBars(state.nightMode, bgArgb, immersive)
        }

        BackHandler(enabled = state.route != AppRoute.Login && state.route != AppRoute.Home) {
            viewModel.navigateBack()
        }

        val insetsModifier = if (immersive) {
            Modifier
                .navigationBarsPadding()
                .imePadding()
        } else {
            Modifier
                .statusBarsPadding()
                .navigationBarsPadding()
                .imePadding()
        }

        Box(
            modifier = Modifier
                .fillMaxSize()
                .background(colors.background)
                .then(insetsModifier),
        ) {
            KompaktPreviewContainer(
                mode = state.kompaktPreviewMode,
                onExitPreview = { viewModel.setKompaktPreviewMode(KompaktPreviewMode.OFF) },
            ) {
                when (state.route) {
                    AppRoute.Login -> {
                        LoginScreen(
                            loginState = state.loginState,
                            onSignIn = viewModel::signIn,
                            onInputChanged = viewModel::clearLoginError,
                        )
                    }

                    AppRoute.Home -> {
                        HomeScreen(
                            selectedTab = state.selectedTab,
                            articleFilter = state.articleFilter,
                            laterArticles = state.laterArticles,
                            archiveArticles = state.archiveArticles,
                            activeBooks = state.activeBooks,
                            laterPage = state.laterPage,
                            archivePage = state.archivePage,
                            booksPage = state.booksPage,
                            activeDownloads = state.activeDownloads,
                            readingCharsPerMinute = state.readingCharsPerMinute,
                            isSyncing = state.isSyncing,
                            syncProgress = state.syncProgress,
                            syncError = state.syncError,
                            onSelectTab = viewModel::selectHomeTab,
                            onSelectArticleFilter = viewModel::selectArticleFilter,
                            onLaterPageChange = viewModel::setLaterPage,
                            onArchivePageChange = viewModel::setArchivePage,
                            onBooksPageChange = viewModel::setBooksPage,
                            onResetPageToZero = viewModel::resetCurrentHomePageToZero,
                            onSyncNow = { viewModel.syncNow() },
                            onOpenSettings = viewModel::openSettings,
                            onOpenDocument = viewModel::openDocument,
                            peekCachedCover = viewModel::peekCachedCoverBitmap,
                            loadCoverBitmap = viewModel::loadCoverBitmap,
                        )
                    }

                    is AppRoute.Reader -> {
                        ReaderScreen(
                            doc = state.activeDoc,
                            parsedDocument = state.parsedDocument,
                            paginatedDocument = state.paginatedDocument,
                            currentPage = state.currentReaderPage,
                            formatting = state.formatting,
                            footerMetricMode = state.footerMetricMode,
                            readingCharsPerMinute = state.readingCharsPerMinute,
                            nightMode = state.nightMode,
                            isDownloading = state.isDownloadingDocument,
                            isLoading = state.isLoadingDocument,
                            loadError = state.documentLoadError,
                            showOverlay = state.showOverlay,
                            showFormattingSheet = state.showFormattingSheet,
                            confirmAction = state.confirmAction,
                            onViewportMeasured = viewModel::paginateReaderViewport,
                            onPrevPage = viewModel::prevReaderPage,
                            onNextPage = viewModel::nextReaderPage,
                            onToggleOverlay = viewModel::toggleReaderOverlay,
                            onBack = viewModel::closeReaderToHome,
                            onOpenToc = viewModel::openToc,
                            onToggleFormattingSheet = viewModel::toggleFormattingSheet,
                            onRequestConfirmAction = viewModel::requestConfirmAction,
                            onConfirmPendingAction = viewModel::confirmPendingAction,
                            onCancelConfirmAction = viewModel::cancelConfirmAction,
                            onRetryLoad = viewModel::retryOpenActiveDocument,
                            onSetFontFamily = viewModel::setFontFamily,
                            onSetFontSizeSp = viewModel::setFontSizeSp,
                            onSetLineHeightMultiplier = viewModel::setLineHeightMultiplier,
                            onSetMarginPreset = viewModel::setMarginPreset,
                            onSetJustified = viewModel::setJustified,
                            onSetNightMode = viewModel::setNightMode,
                            onCycleFooterMetricMode = viewModel::cycleFooterMetricMode,
                            peekInlineImageBitmap = viewModel::peekLocalFileBitmap,
                            loadInlineImageBitmap = viewModel::loadInlineImageBitmap,
                        )
                    }

                    is AppRoute.Toc -> {
                        val currentPageObj = state.paginatedDocument?.pages?.getOrNull(state.currentReaderPage)
                        val currentCharOffset = currentPageObj?.let {
                            (it.endCharOffset - 1).coerceAtLeast(it.startCharOffset)
                        } ?: 0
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
                        )
                    }

                    AppRoute.Settings -> {
                        SettingsScreen(
                            nightMode = state.nightMode,
                            wifiOnlyDownloads = state.wifiOnlyDownloads,
                            postSessionsToFeed = state.postSessionsToFeed,
                            storageStats = state.storageStats,
                            onBack = viewModel::navigateBack,
                            onSetNightMode = viewModel::setNightMode,
                            onSetWifiOnlyDownloads = viewModel::setWifiOnlyDownloads,
                            onSetPostSessionsToFeed = viewModel::setPostSessionsToFeed,
                            onRefreshStorageStats = viewModel::refreshStorageStats,
                            onClearUnpinnedCache = viewModel::clearUnpinnedCache,
                            onOpenDevSettings = viewModel::openDevSettings,
                            onSignOut = viewModel::signOut,
                        )
                    }

                    AppRoute.DevSettings -> {
                        DevSettingsScreen(
                            kompaktPreviewMode = state.kompaktPreviewMode,
                            storageStats = state.storageStats,
                            onBack = viewModel::navigateBack,
                            onSetKompaktPreviewMode = viewModel::setKompaktPreviewMode,
                            onRefreshStorageStats = viewModel::refreshStorageStats,
                        )
                    }
                }
            }
        }
    }
}

private fun queryPowerInteractive(context: Context): Boolean {
    val pm = context.getSystemService(Context.POWER_SERVICE) as? PowerManager ?: return true
    return pm.isInteractive
}
