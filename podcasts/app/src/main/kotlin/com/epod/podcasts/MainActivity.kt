package com.epod.podcasts

import android.content.res.Configuration
import android.os.Bundle
import android.os.SystemClock
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.runtime.getValue
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import com.epod.eink.system.EInkApplication
import com.epod.eink.system.MuditaDisplayModeController
import com.epod.eink.ui.components.EInkBootstrapSplashHost
import com.epod.eink.ui.components.applyEInkSystemBars
import com.epod.eink.ui.components.createMuditaDisplayModeController
import com.epod.eink.ui.components.enableEInkEdgeToEdge
import com.epod.podcasts.ui.PodcastsViewModel

class MainActivity : ComponentActivity() {

    private var muditaDisplayModeController: MuditaDisplayModeController? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        val activityCreateRealtimeMs = SystemClock.elapsedRealtime()
        super.onCreate(savedInstanceState)
        enableEInkEdgeToEdge()

        val container = (application as PodcastsApplication).container
        container.prewarmAsync()
        val displayModeController = createMuditaDisplayModeController(
            activity = this,
            bootstrap = container.bootstrap,
        )
        muditaDisplayModeController = displayModeController
        val viewModelFactory = PodcastsViewModel.Factory.fromContainer(container)
        val applySystemBars: (Boolean, Int) -> Unit = { nightMode, backgroundArgb ->
            applyEInkSystemBars(
                window = window,
                useDarkIcons = !nightMode,
                navigationBarColorArgb = backgroundArgb,
            )
        }

        setContent {
            val isCoreReady by container.isCoreReadyFlow.collectAsStateWithLifecycle()
            if (!isCoreReady) {
                EInkBootstrapSplashHost(
                    bootstrap = container.bootstrap,
                    displayModeController = displayModeController,
                    onApplySystemBars = applySystemBars,
                )
            } else {
                val viewModel: PodcastsViewModel = viewModel(factory = viewModelFactory)
                PodcastsAppShell(
                    viewModel = viewModel,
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

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        muditaDisplayModeController?.onWindowFocusChanged(hasFocus)
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        muditaDisplayModeController?.onConfigurationChanged()
    }
}
