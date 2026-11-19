package com.epod.eink.preview

import android.util.DisplayMetrics
import kotlin.math.abs
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sqrt

enum class KompaktPreviewMode {
    OFF,
    PHYSICAL_4_3,
    FIT_SCREEN;

    companion object {
        fun fromStorageKey(value: String?): KompaktPreviewMode =
            entries.firstOrNull { it.name == value } ?: OFF
    }
}

const val KOMPAKT_WIDTH_PX = 480
const val KOMPAKT_HEIGHT_PX = 800
const val KOMPAKT_DIAGONAL_INCHES = 4.3f
val KOMPAKT_NATIVE_PPI: Float =
    sqrt((KOMPAKT_WIDTH_PX * KOMPAKT_WIDTH_PX + KOMPAKT_HEIGHT_PX * KOMPAKT_HEIGHT_PX).toFloat()) /
        KOMPAKT_DIAGONAL_INCHES
val KOMPAKT_WIDTH_INCHES: Float = KOMPAKT_WIDTH_PX.toFloat() / KOMPAKT_NATIVE_PPI
val KOMPAKT_HEIGHT_INCHES: Float = KOMPAKT_HEIGHT_PX.toFloat() / KOMPAKT_NATIVE_PPI
const val KOMPAKT_LOGICAL_DPI = 240f
const val KOMPAKT_BASE_DENSITY = KOMPAKT_LOGICAL_DPI / 160f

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
