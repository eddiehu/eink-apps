package com.epod.reader

import android.content.res.Configuration
import android.os.Bundle
import android.os.SystemClock
import android.view.KeyEvent
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import com.epod.eink.system.EInkApplication
import com.epod.eink.system.MuditaDisplayModeController
import com.epod.eink.ui.components.EInkBootstrapSplashHost
import com.epod.eink.ui.components.applyEInkSystemBars
import com.epod.eink.ui.components.createMuditaDisplayModeController
import com.epod.eink.ui.components.enableEInkEdgeToEdge
import com.epod.reader.ui.ReaderViewModel
import com.epod.reader.ui.screens.LocalReaderParagraphMeasurer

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
