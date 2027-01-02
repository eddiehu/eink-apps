package com.epod.eink.ui.components

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.displayCutout
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.union
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.epod.eink.preview.KompaktPreviewMode
import com.epod.eink.storage.EInkAppearanceState
import com.epod.eink.system.MuditaDisplayMode
import com.epod.eink.system.MuditaDisplayModeController
import com.epod.eink.ui.font.EInkFontFamily
import com.epod.eink.ui.theme.EInkTheme

/**
 * Receiver scope provided by [EInkAppShellFrame] exposing computed horizontal cutout padding
 * and the underlying [DisplayCutoutUiState] to root navigation content.
 */
class EInkAppShellScope(
    val appliedHorizontalCutoutDp: Dp,
    val cutoutState: DisplayCutoutUiState,
)

/**
 * Shared root shell frame for ePod apps encapsulating [BindMuditaDisplayMode], Frame-1
 * [onFirstFrameDrawn] reporting, [EInkTheme], system-bar styling, display-cutout insets,
 * tonal status-bar surface painting, and [KompaktPreviewContainer].
 */
@Composable
fun EInkAppShellFrame(
    appearance: EInkAppearanceState,
    userFonts: List<EInkFontFamily>,
    customFontGeneration: Long,
    muditaDisplayModeController: MuditaDisplayModeController,
    onFirstFrameDrawn: () -> Unit,
    onExitKompaktPreview: () -> Unit,
    onApplySystemBars: (nightMode: Boolean, backgroundArgb: Int) -> Unit,
    isScreenInteractive: Boolean = rememberIsScreenInteractive(),
    preferredMuditaDisplayMode: MuditaDisplayMode = appearance.muditaDisplayMode,
    showStatusBar: Boolean = true,
    paintTonalStatusBarSurface: Boolean = showStatusBar,
    backHandlerEnabled: Boolean = false,
    onNavigateBack: (() -> Unit)? = null,
    content: @Composable EInkAppShellScope.() -> Unit,
) {
    val latestOnFirstFrameDrawn by rememberUpdatedState(onFirstFrameDrawn)
    val latestOnApplySystemBars by rememberUpdatedState(onApplySystemBars)

    BindMuditaDisplayMode(
        controller = muditaDisplayModeController,
        nonEInkMode = appearance.nonEInkMode,
        isScreenInteractive = isScreenInteractive,
        preferredMode = preferredMuditaDisplayMode,
        kompaktModeEnabled = appearance.muditaKompaktMode,
    )

    // Report Time-To-Full-Display after Frame 1 composition & layout
    LaunchedEffect(Unit) {
        withFrameNanos { }
        latestOnFirstFrameDrawn()
    }

    EInkTheme(
        nightModeSetting = appearance.nightModeSetting,
        nonEInkMode = appearance.nonEInkMode,
        lightColorTheme = appearance.lightColorTheme,
        darkColorTheme = appearance.darkColorTheme,
        uiFontSelection = appearance.uiFontSelection,
        userFonts = userFonts,
        customFontGeneration = customFontGeneration,
        uiFontScalePercent = appearance.uiFontScalePercent,
    ) {
        val colors = EInkTheme.colors
        val bgArgb = colors.background.toArgb()

        LaunchedEffect(colors.isNightMode, bgArgb, showStatusBar) {
            latestOnApplySystemBars(colors.isNightMode, bgArgb)
        }

        if (onNavigateBack != null) {
            BackHandler(enabled = backHandlerEnabled, onBack = onNavigateBack)
        }

        val hostDensity = LocalDensity.current
        val cutoutState = rememberDisplayCutoutState()
        val nonImmersiveCutout = computeNonImmersiveCutoutInsetsPx(
            effectiveEdgeInsets = cutoutState.snapshot.effectiveEdgeInsets,
            bufferPx = with(hostDensity) { 6.dp.roundToPx() },
        )
        val appliedHorizontalCutoutDp = with(hostDensity) { nonImmersiveCutout.horizontalPx.toDp() }
        val shellCutoutInsets = rememberEInkShellCutoutInsets(cutoutState = cutoutState)
        val contentInsets = if (showStatusBar) {
            shellCutoutInsets
        } else {
            WindowInsets.navigationBars.union(WindowInsets.displayCutout)
        }
        val style = EInkTheme.style
        val statusBarTopPx = contentInsets.getTop(hostDensity)
        val paintStatusBarSurface = paintTonalStatusBarSurface &&
            showStatusBar &&
            style.isTonal &&
            appearance.kompaktPreviewMode == KompaktPreviewMode.OFF &&
            statusBarTopPx > 0

        val scope = EInkAppShellScope(
            appliedHorizontalCutoutDp = appliedHorizontalCutoutDp,
            cutoutState = cutoutState,
        )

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
                    .windowInsetsPadding(contentInsets)
                    .imePadding(),
            ) {
                KompaktPreviewContainer(
                    mode = appearance.kompaktPreviewMode,
                    onExitPreview = onExitKompaktPreview,
                ) {
                    scope.content()
                }
            }
        }
    }
}
