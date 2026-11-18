package com.epod.podcasts

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Bundle
import android.os.PowerManager
import android.os.SystemClock
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.systemBarsPadding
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
import androidx.compose.ui.platform.LocalContext
import androidx.core.content.ContextCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.repeatOnLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import com.epod.podcasts.data.KompaktPreviewMode
import com.epod.podcasts.ui.AppRoute
import com.epod.podcasts.ui.PodcastsViewModel
import com.epod.podcasts.ui.components.KompaktPreviewContainer
import com.epod.podcasts.ui.screens.DevSettingsScreen
import com.epod.podcasts.ui.screens.LoginScreen
import com.epod.podcasts.ui.screens.NotesChaptersScreen
import com.epod.podcasts.ui.screens.NowPlayingScreen
import com.epod.podcasts.ui.screens.QueueScreen
import com.epod.podcasts.ui.screens.SettingsScreen
import com.epod.podcasts.ui.theme.EInkTheme
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        val activityCreateRealtimeMs = SystemClock.elapsedRealtime()
        super.onCreate(savedInstanceState)
        WindowCompat.setDecorFitsSystemWindows(window, true)

        val container = (application as PodcastsApplication).container
        val viewModelFactory = PodcastsViewModel.Factory.fromContainer(container)

        setContent {
            val viewModel: PodcastsViewModel = viewModel(factory = viewModelFactory)
            PodcastsAppShell(
                viewModel = viewModel,
                onFirstFrameDrawn = {
                    PodcastsApplication.recordColdStartFullyDrawn(activityCreateRealtimeMs)
                    runCatching { reportFullyDrawn() }
                },
                onApplySystemBars = { nightMode, backgroundArgb ->
                    @Suppress("DEPRECATION")
                    run {
                        window.statusBarColor = backgroundArgb
                        window.navigationBarColor = backgroundArgb
                    }
                    val controller = WindowInsetsControllerCompat(window, window.decorView)
                    controller.isAppearanceLightStatusBars = !nightMode
                    controller.isAppearanceLightNavigationBars = !nightMode
                },
            )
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
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current

    var isScreenInteractive by remember {
        mutableStateOf(queryPowerInteractive(context))
    }

    // Report exact Time-To-Full-Display once the first UI frame completes layout & composition
    LaunchedEffect(Unit) {
        withFrameNanos { }
        onFirstFrameDrawn()
    }

    // Trigger immediate sync on foreground start and refresh screen interactivity on resume
    DisposableEffect(lifecycleOwner, context) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_START) {
                viewModel.onForegroundStart()
            }
            if (event == Lifecycle.Event.ON_RESUME) {
                isScreenInteractive = queryPowerInteractive(context)
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    DisposableEffect(context) {
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(ctx: Context?, intent: Intent?) {
                isScreenInteractive = when (intent?.action) {
                    Intent.ACTION_SCREEN_OFF -> false
                    Intent.ACTION_SCREEN_ON -> true
                    else -> queryPowerInteractive(context)
                }
            }
        }
        val filter = IntentFilter().apply {
            addAction(Intent.ACTION_SCREEN_ON)
            addAction(Intent.ACTION_SCREEN_OFF)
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

    EInkTheme(nightMode = state.nightMode) {
        val colors = EInkTheme.colors
        val bgArgb = colors.background.toArgb()

        LaunchedEffect(state.nightMode, bgArgb) {
            onApplySystemBars(state.nightMode, bgArgb)
        }

        BackHandler(enabled = state.route != AppRoute.Login && state.route != AppRoute.Queue) {
            viewModel.navigateBack()
        }

        Box(
            modifier = Modifier
                .fillMaxSize()
                .background(colors.background)
                .systemBarsPadding(),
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

                    AppRoute.NowPlaying -> {
                        NowPlayingScreen(
                            playbackState = state.playbackState,
                            nowPlayingEpisode = state.nowPlayingEpisode,
                            playbackSpeed = state.playbackSpeed,
                            bottomBarMode = state.bottomBarMode,
                            artworkBitmap = artworkBitmap,
                            onOpenQueue = viewModel::openQueue,
                            onTogglePlayPause = viewModel::togglePlayPause,
                            onSkipBack15s = viewModel::skipBack15s,
                            onSkipForward30s = viewModel::skipForward30s,
                            onSeekTo = viewModel::seekTo,
                            onRefreshPosition = viewModel::refreshPlaybackPosition,
                            onSpeedButtonClicked = viewModel::onSpeedButtonClicked,
                            onSpeedSelected = viewModel::onSpeedSelected,
                            onNotesClicked = { viewModel.openNotesChapters() },
                            onMarkPlayedClicked = viewModel::onMarkPlayedClicked,
                            onConfirmMarkPlayed = viewModel::onConfirmMarkPlayed,
                            onCancelMarkPlayed = viewModel::onCancelMarkPlayed,
                        )
                    }

                    AppRoute.Queue -> {
                        QueueScreen(
                            queue = state.queue,
                            nowPlayingTitle = state.playbackState.episodeTitle,
                            isPlaying = state.playbackState.isPlaying || state.playbackState.isBuffering,
                            onSyncNow = viewModel::syncNow,
                            onOpenSettings = viewModel::openSettings,
                            onEpisodeClicked = viewModel::onQueueEpisodeClicked,
                            onOpenNowPlaying = viewModel::openNowPlaying,
                            onTogglePlayPause = viewModel::togglePlayPause,
                        )
                    }

                    is AppRoute.NotesChapters -> {
                        NotesChaptersScreen(
                            notesState = state.notesState,
                            playbackState = state.playbackState,
                            initialTab = route.initialTab,
                            onBackToPlayer = viewModel::openNowPlaying,
                            onSeekAndReturnToPlayer = viewModel::seekToTimestampAndReturnToPlayer,
                        )
                    }

                    is AppRoute.Settings -> {
                        SettingsScreen(
                            nightMode = state.nightMode,
                            wifiOnlyDownloads = state.wifiOnlyDownloads,
                            accountEmail = state.session?.email.orEmpty(),
                            onBack = { viewModel.navigateBack() },
                            onSetNightMode = viewModel::setNightMode,
                            onSetWifiOnlyDownloads = viewModel::setWifiOnlyDownloads,
                            onOpenDevSettings = viewModel::openDevSettings,
                            onSignOut = viewModel::signOut,
                        )
                    }

                    is AppRoute.DevSettings -> {
                        DevSettingsScreen(
                            kompaktPreviewMode = state.kompaktPreviewMode,
                            storageStats = state.storageStats,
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

private fun queryPowerInteractive(context: Context): Boolean {
    val pm = context.getSystemService(Context.POWER_SERVICE) as? PowerManager ?: return true
    return pm.isInteractive
}

private const val FOREGROUND_SYNC_POLL_MS = 60_000L
