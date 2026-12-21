package com.epod.eink.ui.components

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.PowerManager
import android.view.Window
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.ime
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.core.content.ContextCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.epod.eink.system.EInkBootstrapAppearanceHolder
import com.epod.eink.system.MuditaDisplayMode
import com.epod.eink.system.MuditaDisplayModeController
import com.epod.eink.system.isMuditaKompaktDevice
import com.epod.eink.ui.theme.EInkBootstrapSplash

/**
 * Tracks whether the physical E-Ink display is interactive (`ACTION_SCREEN_ON`, `ACTION_USER_PRESENT`,
 * `ACTION_SCREEN_OFF` + `Lifecycle.Event.ON_RESUME` re-check) so UI polling loops drop to `0 Hz` when sleeping.
 */
@Composable
fun rememberIsScreenInteractive(): Boolean {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current

    var isScreenInteractive by remember {
        mutableStateOf(queryPowerInteractive(context))
    }

    DisposableEffect(lifecycleOwner, context) {
        val observer = LifecycleEventObserver { _, event ->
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
                    Intent.ACTION_SCREEN_ON, Intent.ACTION_USER_PRESENT -> true
                    else -> queryPowerInteractive(context)
                }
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

    return isScreenInteractive
}

private fun queryPowerInteractive(context: Context): Boolean {
    val pm = context.getSystemService(Context.POWER_SERVICE) as? PowerManager ?: return true
    return pm.isInteractive
}

/**
 * Binds Compose-observed E-Ink mode (`!nonEInkMode`), preferred display mode ([preferredMode]),
 * interactive screen state, and soft keyboard visibility (`WindowInsets.ime`) to [controller].
 */
@Composable
fun BindMuditaDisplayMode(
    controller: MuditaDisplayModeController,
    nonEInkMode: Boolean,
    isScreenInteractive: Boolean,
    preferredMode: MuditaDisplayMode = MuditaDisplayMode.DEFAULT,
    kompaktModeEnabled: Boolean = isMuditaKompaktDevice(),
) {
    val density = LocalDensity.current
    val imeVisible = WindowInsets.ime.getBottom(density) > 0

    LaunchedEffect(controller, kompaktModeEnabled) {
        controller.setKompaktModeEnabled(kompaktModeEnabled)
    }
    LaunchedEffect(controller, nonEInkMode) {
        controller.setEnabled(!nonEInkMode)
    }
    LaunchedEffect(controller, preferredMode) {
        controller.setPreferredMode(preferredMode)
    }
    LaunchedEffect(controller, isScreenInteractive) {
        controller.onScreenInteractiveChanged(isScreenInteractive)
    }
    LaunchedEffect(controller, imeVisible) {
        controller.setImeVisible(imeVisible)
    }
}

/**
 * Applies transparent status bar, matching navigation bar color, system bar icon polarity,
 * and optional transient-swipe status bar hiding.
 */
fun applyEInkSystemBars(
    window: Window,
    useDarkIcons: Boolean,
    navigationBarColorArgb: Int,
    showStatusBar: Boolean = true,
    useTransientSwipe: Boolean = false,
) {
    @Suppress("DEPRECATION")
    run {
        window.statusBarColor = android.graphics.Color.TRANSPARENT
        window.navigationBarColor = navigationBarColorArgb
    }
    val controller = WindowInsetsControllerCompat(window, window.decorView)
    controller.isAppearanceLightStatusBars = useDarkIcons
    controller.isAppearanceLightNavigationBars = useDarkIcons
    if (useTransientSwipe) {
        controller.systemBarsBehavior =
            WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        if (showStatusBar) {
            controller.show(WindowInsetsCompat.Type.statusBars())
        } else {
            controller.hide(WindowInsetsCompat.Type.statusBars())
        }
    }
}

/**
 * Creates a [MuditaDisplayModeController] seeded from [bootstrap] appearance flows.
 */
fun createMuditaDisplayModeController(
    activity: ComponentActivity,
    bootstrap: EInkBootstrapAppearanceHolder,
    preferredModeOverride: MuditaDisplayMode? = null,
): MuditaDisplayModeController = MuditaDisplayModeController(
    activity = activity,
    initialEnabled = !bootstrap.bootstrapNonEInkModeFlow.value,
    preferredMode = preferredModeOverride ?: bootstrap.bootstrapMuditaDisplayModeFlow.value,
    initialKompaktModeEnabled = bootstrap.bootstrapMuditaKompaktModeFlow.value,
)

/**
 * Renders [EInkBootstrapSplash] while [EInkBootstrapAppearanceHolder.isCoreReadyFlow] is false
 * and keeps [displayModeController] aligned with pre-warmed bootstrap preferences.
 */
@Composable
fun EInkBootstrapSplashHost(
    bootstrap: EInkBootstrapAppearanceHolder,
    displayModeController: MuditaDisplayModeController,
    preferredModeOverride: MuditaDisplayMode? = null,
    onApplySystemBars: (nightMode: Boolean, backgroundArgb: Int) -> Unit,
) {
    val bootstrapNightMode by bootstrap.bootstrapNightModeFlow.collectAsStateWithLifecycle()
    val bootstrapNonEInkMode by bootstrap.bootstrapNonEInkModeFlow.collectAsStateWithLifecycle()
    val bootstrapMuditaDisplayMode by bootstrap.bootstrapMuditaDisplayModeFlow.collectAsStateWithLifecycle()
    val bootstrapMuditaKompaktMode by bootstrap.bootstrapMuditaKompaktModeFlow.collectAsStateWithLifecycle()
    val bootstrapLightTheme by bootstrap.bootstrapLightColorThemeFlow.collectAsStateWithLifecycle()
    val bootstrapDarkTheme by bootstrap.bootstrapDarkColorThemeFlow.collectAsStateWithLifecycle()
    val targetPreferredMode = preferredModeOverride ?: bootstrapMuditaDisplayMode

    LaunchedEffect(bootstrapNonEInkMode, targetPreferredMode, bootstrapMuditaKompaktMode) {
        displayModeController.setKompaktModeEnabled(bootstrapMuditaKompaktMode)
        displayModeController.setEnabled(!bootstrapNonEInkMode)
        displayModeController.setPreferredMode(targetPreferredMode)
    }

    EInkBootstrapSplash(
        nightModeSetting = bootstrapNightMode,
        nonEInkMode = bootstrapNonEInkMode,
        lightColorTheme = bootstrapLightTheme,
        darkColorTheme = bootstrapDarkTheme,
        onApplySystemBars = onApplySystemBars,
    )
}
