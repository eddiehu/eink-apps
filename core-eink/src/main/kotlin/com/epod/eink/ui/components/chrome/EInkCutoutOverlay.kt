package com.epod.eink.ui.components

import android.graphics.Paint
import android.graphics.Path
import android.graphics.Typeface
import android.os.Build
import android.view.View
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.displayCutout
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.layout.union
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.asComposePath
import androidx.compose.ui.graphics.drawscope.Fill
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.drawIntoCanvas
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.core.view.WindowCompat
import com.epod.eink.system.CutoutEdgeInsetsPx
import com.epod.eink.system.CutoutOverlayMode
import com.epod.eink.system.DisplayCutoutSnapshot
import com.epod.eink.system.mergeHighWaterCutoutSnapshot
import com.epod.eink.system.probeDisplayCutout
import com.epod.eink.ui.theme.EInkTheme
import java.util.Locale
import kotlin.math.roundToInt

data class DisplayCutoutUiState(
    val snapshot: DisplayCutoutSnapshot,
    val windowCutoutPaths: List<Path>,
    val viewLeftOnScreenPx: Int,
    val viewTopOnScreenPx: Int,
)

private class HighWaterCutoutHolder(
    var snapshot: DisplayCutoutSnapshot? = null,
    var paths: List<Path> = emptyList(),
)

/**
 * Configures edge-to-edge layout, display cutout rendering, and transparent system bars for E-Ink shells.
 */
fun ComponentActivity.enableEInkEdgeToEdge() {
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
}

/**
 * Returns shell [WindowInsets] combining system bars, display cutouts, and buffered high-water cutouts.
 */
@Composable
fun rememberEInkShellCutoutInsets(
    cutoutState: DisplayCutoutUiState = rememberDisplayCutoutState(),
    bufferDp: Dp = 6.dp,
): WindowInsets {
    val density = LocalDensity.current
    val nonImmersiveCutout = computeNonImmersiveCutoutInsetsPx(
        effectiveEdgeInsets = cutoutState.snapshot.effectiveEdgeInsets,
        bufferPx = with(density) { bufferDp.roundToPx() },
    )
    val detectedCutoutWindowInsets = WindowInsets(
        left = nonImmersiveCutout.horizontalPx,
        top = nonImmersiveCutout.topPx,
        right = nonImmersiveCutout.horizontalPx,
        bottom = nonImmersiveCutout.bottomPx,
    )
    return WindowInsets.statusBars
        .union(WindowInsets.displayCutout)
        .union(WindowInsets.navigationBars)
        .union(detectedCutoutWindowInsets)
}

@Composable
fun rememberDisplayCutoutState(): DisplayCutoutUiState {
    val view = LocalView.current
    val density = LocalDensity.current
    val layoutDirection = LocalLayoutDirection.current
    val configuration = LocalConfiguration.current
    val cutoutInsets = WindowInsets.displayCutout

    val composeSafeInsets = CutoutEdgeInsetsPx(
        left = cutoutInsets.getLeft(density, layoutDirection).coerceAtLeast(0),
        top = cutoutInsets.getTop(density).coerceAtLeast(0),
        right = cutoutInsets.getRight(density, layoutDirection).coerceAtLeast(0),
        bottom = cutoutInsets.getBottom(density).coerceAtLeast(0),
    )

    var layoutVersion by remember(view) { mutableIntStateOf(0) }
    DisposableEffect(view) {
        val loc = IntArray(2)
        view.getLocationOnScreen(loc)
        var lastX = loc[0]
        var lastY = loc[1]
        var lastW = view.width
        var lastH = view.height

        val listener = View.OnLayoutChangeListener { v, left, top, right, bottom, _, _, _, _ ->
            val currentLoc = IntArray(2)
            v.getLocationOnScreen(currentLoc)
            val w = right - left
            val h = bottom - top
            if (w != lastW || h != lastH || currentLoc[0] != lastX || currentLoc[1] != lastY) {
                lastW = w
                lastH = h
                lastX = currentLoc[0]
                lastY = currentLoc[1]
                layoutVersion++
            }
        }
        view.addOnLayoutChangeListener(listener)
        onDispose { view.removeOnLayoutChangeListener(listener) }
    }

    val currentLoc = IntArray(2)
    view.getLocationOnScreen(currentLoc)
    val viewLeftOnScreen = currentLoc[0]
    val viewTopOnScreen = currentLoc[1]
    val layoutWidth = view.width.coerceAtLeast(0)
    val layoutHeight = view.height.coerceAtLeast(0)

    val probe = remember(
        layoutVersion,
        composeSafeInsets,
        density.density,
        viewLeftOnScreen,
        viewTopOnScreen,
        layoutWidth,
        layoutHeight,
    ) {
        probeDisplayCutout(
            view = view,
            composeSafeInsets = composeSafeInsets,
            density = density.density,
        )
    }

    val highWater = remember(
        configuration.orientation,
        configuration.screenWidthDp,
        configuration.screenHeightDp,
        viewLeftOnScreen,
        viewTopOnScreen,
        layoutWidth,
        layoutHeight,
    ) {
        HighWaterCutoutHolder()
    }

    val mergedSnapshot = mergeHighWaterCutoutSnapshot(probe.snapshot, highWater.snapshot)
    highWater.snapshot = mergedSnapshot
    if (probe.windowCutoutPaths.isNotEmpty()) {
        highWater.paths = probe.windowCutoutPaths
    }
    val mergedPaths = if (probe.windowCutoutPaths.isNotEmpty()) {
        probe.windowCutoutPaths
    } else {
        highWater.paths
    }

    return DisplayCutoutUiState(
        snapshot = mergedSnapshot,
        windowCutoutPaths = mergedPaths,
        viewLeftOnScreenPx = viewLeftOnScreen,
        viewTopOnScreenPx = viewTopOnScreen,
    )
}

@Composable
fun EInkCameraCutoutOverlay(
    mode: CutoutOverlayMode,
    cutoutState: DisplayCutoutUiState,
    modifier: Modifier = Modifier,
) {
    if (mode == CutoutOverlayMode.OFF) return

    val colors = EInkTheme.colors
    val density = LocalDensity.current
    val inkArgb = colors.ink.toArgb()
    val textSizePx = with(density) { 11.dp.toPx() }
    val labelPaint = remember(inkArgb, textSizePx) {
        Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = inkArgb
            textSize = textSizePx
            typeface = Typeface.MONOSPACE
            isFakeBoldText = true
        }
    }
    val composePaths = remember(cutoutState.windowCutoutPaths) {
        cutoutState.windowCutoutPaths.map { it.asComposePath() }
    }

    Canvas(modifier = modifier.fillMaxSize()) {
        val stroke2Px = 2.dp.toPx()
        val stroke1Px = 1.dp.toPx()
        val snapshot = cutoutState.snapshot
        val safeDensity = snapshot.density.takeIf { it.isFinite() && it > 0f } ?: this.density

        fun drawLabelPill(
            text: String,
            anchorLeft: Float,
            anchorTop: Float,
        ) {
            val padH = 6.dp.toPx()
            val padV = 3.dp.toPx()
            val edgeMargin = 4.dp.toPx()
            val fm = labelPaint.fontMetrics
            val textWidth = labelPaint.measureText(text)
            val textHeight = fm.descent - fm.ascent
            val pillWidth = textWidth + padH * 2f
            val pillHeight = textHeight + padV * 2f
            val maxX = (size.width - pillWidth - edgeMargin).coerceAtLeast(edgeMargin)
            val maxY = (size.height - pillHeight - edgeMargin).coerceAtLeast(edgeMargin)
            val pillLeft = anchorLeft.coerceIn(edgeMargin, maxX)
            val pillTop = anchorTop.coerceIn(edgeMargin, maxY)
            val cornerRadius = CornerRadius(4.dp.toPx(), 4.dp.toPx())

            drawRoundRect(
                color = colors.background,
                topLeft = Offset(pillLeft, pillTop),
                size = Size(pillWidth, pillHeight),
                cornerRadius = cornerRadius,
                style = Fill,
            )
            drawRoundRect(
                color = colors.ink,
                topLeft = Offset(pillLeft, pillTop),
                size = Size(pillWidth, pillHeight),
                cornerRadius = cornerRadius,
                style = Stroke(width = stroke1Px),
            )
            val baselineY = pillTop + padV - fm.ascent
            drawIntoCanvas { canvas ->
                canvas.nativeCanvas.drawText(text, pillLeft + padH, baselineY, labelPaint)
            }
        }

        if (mode == CutoutOverlayMode.DEBUG) {
            val eff = snapshot.effectiveEdgeInsets
            if (eff.left > 0 && eff.left < size.width) {
                val x = eff.left.toFloat()
                drawLine(
                    color = colors.ink,
                    start = Offset(x, 0f),
                    end = Offset(x, size.height),
                    strokeWidth = stroke1Px,
                )
            }
            if (eff.top > 0 && eff.top < size.height) {
                val y = eff.top.toFloat()
                drawLine(
                    color = colors.ink,
                    start = Offset(0f, y),
                    end = Offset(size.width, y),
                    strokeWidth = stroke1Px,
                )
            }
            if (eff.right > 0 && eff.right < size.width) {
                val x = size.width - eff.right.toFloat()
                drawLine(
                    color = colors.ink,
                    start = Offset(x, 0f),
                    end = Offset(x, size.height),
                    strokeWidth = stroke1Px,
                )
            }
            if (eff.bottom > 0 && eff.bottom < size.height) {
                val y = size.height - eff.bottom.toFloat()
                drawLine(
                    color = colors.ink,
                    start = Offset(0f, y),
                    end = Offset(size.width, y),
                    strokeWidth = stroke1Px,
                )
            }
        }

        if (composePaths.isNotEmpty()) {
            composePaths.forEach { path ->
                drawPath(path = path, color = colors.background, style = Fill)
                drawPath(path = path, color = colors.ink, style = Stroke(width = stroke2Px))
            }
        } else {
            snapshot.boundingRectsInWindow.forEach { rect ->
                val topLeft = Offset(rect.left.toFloat(), rect.top.toFloat())
                val rectSize = Size(rect.width.toFloat(), rect.height.toFloat())
                drawOval(color = colors.background, topLeft = topLeft, size = rectSize, style = Fill)
                drawOval(
                    color = colors.ink,
                    topLeft = topLeft,
                    size = rectSize,
                    style = Stroke(width = stroke2Px),
                )
            }
        }

        if (mode == CutoutOverlayMode.DEBUG) {
            if (snapshot.boundingRectsInWindow.isEmpty()) {
                val wDp = (size.width / safeDensity).roundToInt()
                val hDp = (size.height / safeDensity).roundToInt()
                val badgeText = String.format(Locale.US, "OS Cutout: none \u00B7 %d\u00D7%d dp", wDp, hDp)
                val badgeWidth = labelPaint.measureText(badgeText) + 12.dp.toPx()
                val badgeX = (size.width - badgeWidth) / 2f
                val badgeY = snapshot.effectiveEdgeInsets.top.toFloat() + 8.dp.toPx()
                drawLabelPill(badgeText, badgeX, badgeY)
            } else {
                val pillGap = 4.dp.toPx()
                val fm = labelPaint.fontMetrics
                val estPillH = (fm.descent - fm.ascent) + 6.dp.toPx()
                snapshot.boundingRectsInWindow.forEach { rect ->
                    val topLeft = Offset(rect.left.toFloat(), rect.top.toFloat())
                    val rectSize = Size(rect.width.toFloat(), rect.height.toFloat())
                    drawRect(
                        color = colors.ink,
                        topLeft = topLeft,
                        size = rectSize,
                        style = Stroke(width = stroke1Px),
                    )
                    val cx = (rect.left + rect.right) / 2f
                    val cy = (rect.top + rect.bottom) / 2f
                    drawLine(
                        color = colors.ink,
                        start = Offset(rect.left.toFloat(), cy),
                        end = Offset(rect.right.toFloat(), cy),
                        strokeWidth = stroke1Px,
                    )
                    drawLine(
                        color = colors.ink,
                        start = Offset(cx, rect.top.toFloat()),
                        end = Offset(cx, rect.bottom.toFloat()),
                        strokeWidth = stroke1Px,
                    )

                    val xDp = (rect.left / safeDensity).roundToInt()
                    val yDp = (rect.top / safeDensity).roundToInt()
                    val wDp = (rect.width / safeDensity).roundToInt()
                    val hDp = (rect.height / safeDensity).roundToInt()
                    val label = String.format(Locale.US, "%d,%d %d\u00D7%d dp", xDp, yDp, wDp, hDp)
                    val pillW = labelPaint.measureText(label) + 12.dp.toPx()
                    val belowY = rect.bottom + pillGap
                    val aboveY = rect.top - pillGap - estPillH
                    val anchorY = if (belowY + estPillH <= size.height - 4.dp.toPx()) belowY else aboveY
                    val anchorX = cx - pillW / 2f
                    drawLabelPill(label, anchorX, anchorY)
                }
            }
        }
    }
}
