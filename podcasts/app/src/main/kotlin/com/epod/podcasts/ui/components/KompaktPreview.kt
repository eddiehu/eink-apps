package com.epod.podcasts.ui.components

import android.util.DisplayMetrics
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import com.epod.podcasts.data.KompaktPreviewMode
import com.epod.podcasts.ui.theme.EInkTheme
import com.epod.podcasts.ui.theme.EInkTypography
import kotlin.math.abs
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sqrt

internal const val KOMPAKT_WIDTH_PX = 480
internal const val KOMPAKT_HEIGHT_PX = 800
internal const val KOMPAKT_DIAGONAL_INCHES = 4.3f
internal val KOMPAKT_NATIVE_PPI: Float =
    sqrt((KOMPAKT_WIDTH_PX * KOMPAKT_WIDTH_PX + KOMPAKT_HEIGHT_PX * KOMPAKT_HEIGHT_PX).toFloat()) /
        KOMPAKT_DIAGONAL_INCHES
internal val KOMPAKT_WIDTH_INCHES: Float = KOMPAKT_WIDTH_PX.toFloat() / KOMPAKT_NATIVE_PPI
internal val KOMPAKT_HEIGHT_INCHES: Float = KOMPAKT_HEIGHT_PX.toFloat() / KOMPAKT_NATIVE_PPI
internal const val KOMPAKT_LOGICAL_DPI = 240f
internal const val KOMPAKT_BASE_DENSITY = KOMPAKT_LOGICAL_DPI / 160f

private const val MIN_VALID_PPI = 120f
private const val MAX_VALID_PPI = 800f
private const val MAX_AXIS_PPI_DRIFT_RATIO = 0.45f

data class KompaktViewportSpec(
    val isActive: Boolean,
    val frameWidthPx: Int,
    val frameHeightPx: Int,
    val simulatedDensity: Float,
    val resolvedHostPpi: Float,
    val physicalScaleRatio: Float,
    val isNativeKompaktScreen: Boolean,
)

val LocalKompaktViewportSpec = compositionLocalOf<KompaktViewportSpec?> { null }

fun computeKompaktViewport(
    mode: KompaktPreviewMode,
    availableWidthPx: Int,
    availableHeightPx: Int,
    hostDensityDpi: Int,
    hostXdpi: Float,
    hostYdpi: Float,
): KompaktViewportSpec {
    val fallbackPpi = hostDensityDpi.toFloat().coerceIn(MIN_VALID_PPI, MAX_VALID_PPI)
    fun isValidAxisDpi(axisDpi: Float): Boolean =
        axisDpi.isFinite() &&
            axisDpi in MIN_VALID_PPI..MAX_VALID_PPI &&
            abs(axisDpi - fallbackPpi) <= fallbackPpi * MAX_AXIS_PPI_DRIFT_RATIO

    val resolvedHostPpi = if (isValidAxisDpi(hostXdpi) && isValidAxisDpi(hostYdpi)) {
        (hostXdpi + hostYdpi) * 0.5f
    } else {
        fallbackPpi
    }

    val isNativeKompaktScreen = availableWidthPx in 1..500 &&
        availableHeightPx in 1..840 &&
        resolvedHostPpi <= 260f

    if (mode == KompaktPreviewMode.OFF ||
        availableWidthPx <= 0 ||
        availableHeightPx <= 0 ||
        isNativeKompaktScreen
    ) {
        return KompaktViewportSpec(
            isActive = false,
            frameWidthPx = availableWidthPx,
            frameHeightPx = availableHeightPx,
            simulatedDensity = fallbackPpi / 160f,
            resolvedHostPpi = resolvedHostPpi,
            physicalScaleRatio = 1f,
            isNativeKompaktScreen = isNativeKompaktScreen,
        )
    }

    val marginPx = (12f * (fallbackPpi / 160f)).roundToInt().coerceAtLeast(4)
    val maxW = (availableWidthPx - marginPx * 2).coerceAtLeast(1)
    val maxH = (availableHeightPx - marginPx * 2).coerceAtLeast(1)

    val idealPhysWidthPx = KOMPAKT_WIDTH_INCHES * resolvedHostPpi
    val idealPhysHeightPx = KOMPAKT_HEIGHT_INCHES * resolvedHostPpi

    val targetWidthPx = when (mode) {
        KompaktPreviewMode.PHYSICAL_4_3 -> {
            val scale = min(1f, min(maxW / idealPhysWidthPx, maxH / idealPhysHeightPx))
            idealPhysWidthPx * scale
        }

        KompaktPreviewMode.FIT_SCREEN -> {
            val fitScale = min(maxW / KOMPAKT_WIDTH_PX.toFloat(), maxH / KOMPAKT_HEIGHT_PX.toFloat())
            KOMPAKT_WIDTH_PX.toFloat() * fitScale
        }

        KompaktPreviewMode.OFF -> availableWidthPx.toFloat()
    }

    var frameWidthPx = min(maxW, targetWidthPx.roundToInt()).coerceAtLeast(1)
    var frameHeightPx =
        (frameWidthPx * KOMPAKT_HEIGHT_PX.toFloat() / KOMPAKT_WIDTH_PX.toFloat()).roundToInt()
            .coerceAtLeast(1)
    if (frameHeightPx > maxH) {
        frameHeightPx = maxH
        frameWidthPx =
            (frameHeightPx * KOMPAKT_WIDTH_PX.toFloat() / KOMPAKT_HEIGHT_PX.toFloat()).roundToInt()
                .coerceAtLeast(1)
    }

    val pixelScale = frameWidthPx.toFloat() / KOMPAKT_WIDTH_PX.toFloat()
    val simulatedDensity = KOMPAKT_BASE_DENSITY * pixelScale
    val physicalScaleRatio = frameWidthPx.toFloat() / idealPhysWidthPx

    return KompaktViewportSpec(
        isActive = true,
        frameWidthPx = frameWidthPx,
        frameHeightPx = frameHeightPx,
        simulatedDensity = simulatedDensity,
        resolvedHostPpi = resolvedHostPpi,
        physicalScaleRatio = physicalScaleRatio,
        isNativeKompaktScreen = false,
    )
}

fun formatKompaktPreviewSummary(
    mode: KompaktPreviewMode,
    displayMetrics: DisplayMetrics,
): String = formatKompaktPreviewSummary(
    mode = mode,
    hostWidthPx = displayMetrics.widthPixels,
    hostHeightPx = displayMetrics.heightPixels,
    hostDensityDpi = displayMetrics.densityDpi,
    hostXdpi = displayMetrics.xdpi,
    hostYdpi = displayMetrics.ydpi,
)

fun formatKompaktPreviewSummary(
    mode: KompaktPreviewMode,
    hostWidthPx: Int,
    hostHeightPx: Int,
    hostDensityDpi: Int,
    hostXdpi: Float,
    hostYdpi: Float,
): String {
    val spec = computeKompaktViewport(
        mode = mode,
        availableWidthPx = hostWidthPx,
        availableHeightPx = hostHeightPx,
        hostDensityDpi = hostDensityDpi,
        hostXdpi = hostXdpi,
        hostYdpi = hostYdpi,
    )
    if (spec.isNativeKompaktScreen) {
        return "Native 480\u00D7800 display detected"
    }
    val ppi = spec.resolvedHostPpi.roundToInt()
    if (mode == KompaktPreviewMode.OFF) {
        return "Host: ${hostWidthPx}\u00D7${hostHeightPx} px (~$ppi PPI) \u00B7 Simulates 4.3\" 480\u00D7800"
    }
    return formatActiveKompaktViewportSummary(mode, spec)
}

fun formatActiveKompaktViewportSummary(
    mode: KompaktPreviewMode,
    spec: KompaktViewportSpec,
): String {
    if (spec.isNativeKompaktScreen) {
        return "Native 480\u00D7800 display detected"
    }
    val pct = (spec.physicalScaleRatio * 100f).roundToInt()
    return when (mode) {
        KompaktPreviewMode.PHYSICAL_4_3 ->
            "Frame: ${spec.frameWidthPx}\u00D7${spec.frameHeightPx} px ($pct% of 4.3\" \u00B7 320\u00D7533 dp)"

        KompaktPreviewMode.FIT_SCREEN ->
            "Frame: ${spec.frameWidthPx}\u00D7${spec.frameHeightPx} px ($pct% of 4.3\" \u00B7 3:5 fit)"

        KompaktPreviewMode.OFF -> ""
    }
}

@Composable
fun KompaktPreviewContainer(
    mode: KompaktPreviewMode,
    onExitPreview: () -> Unit,
    modifier: Modifier = Modifier,
    content: @Composable () -> Unit,
) {
    if (mode == KompaktPreviewMode.OFF) {
        Box(modifier = modifier.fillMaxSize()) {
            content()
        }
        return
    }

    BoxWithConstraints(
        modifier = modifier.fillMaxSize(),
        contentAlignment = Alignment.Center,
    ) {
        val context = LocalContext.current
        val metrics = context.resources.displayMetrics
        val hostDensity = LocalDensity.current
        val spec = computeKompaktViewport(
            mode = mode,
            availableWidthPx = constraints.maxWidth,
            availableHeightPx = constraints.maxHeight,
            hostDensityDpi = metrics.densityDpi,
            hostXdpi = metrics.xdpi,
            hostYdpi = metrics.ydpi,
        )

        if (!spec.isActive) {
            Box(modifier = Modifier.fillMaxSize()) {
                content()
            }
            return@BoxWithConstraints
        }

        val colors = EInkTheme.colors
        val frameWidthDp = with(hostDensity) { spec.frameWidthPx.toDp() }
        val frameHeightDp = with(hostDensity) { spec.frameHeightPx.toDp() }
        val spareHeightPx = constraints.maxHeight - spec.frameHeightPx
        val showBezelBar = spareHeightPx >= with(hostDensity) { 48.dp.roundToPx() }
        val outerShape = RoundedCornerShape(10.dp)
        val innerShape = RoundedCornerShape(8.dp)

        Column(horizontalAlignment = Alignment.CenterHorizontally) {
            if (showBezelBar) {
                Row(
                    modifier = Modifier
                        .width(frameWidthDp + 4.dp)
                        .padding(bottom = 6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    BasicText(
                        text = "SMALL SCREEN 480\u00D7800",
                        style = EInkTypography.podcastLabel.copy(color = colors.ink),
                        maxLines = 1,
                    )
                    Box(
                        modifier = Modifier
                            .border(1.dp, colors.ink, RoundedCornerShape(6.dp))
                            .eInkClickable(
                                contentDescription = "Exit small screen preview to full screen",
                                onClick = onExitPreview,
                            )
                            .padding(horizontal = 8.dp, vertical = 4.dp),
                        contentAlignment = Alignment.Center,
                    ) {
                        BasicText(
                            text = "Full Screen",
                            style = EInkTypography.caption.copy(color = colors.ink),
                            maxLines = 1,
                        )
                    }
                }
            }

            Box(
                modifier = Modifier
                    .border(2.dp, colors.ink, outerShape)
                    .padding(2.dp)
                    .size(frameWidthDp, frameHeightDp)
                    .clip(innerShape)
                    .background(colors.background),
            ) {
                val simulatedDensity = remember(spec.simulatedDensity) {
                    Density(density = spec.simulatedDensity, fontScale = 1f)
                }
                CompositionLocalProvider(
                    LocalDensity provides simulatedDensity,
                    LocalKompaktViewportSpec provides spec,
                ) {
                    Box(modifier = Modifier.fillMaxSize()) {
                        content()
                    }
                }
            }
        }
    }
}
