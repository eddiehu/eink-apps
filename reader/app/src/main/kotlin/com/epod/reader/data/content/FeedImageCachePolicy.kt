package com.epod.reader.data.content

import android.content.Context
import android.hardware.display.DisplayManager
import android.view.Display
import com.epod.eink.artwork.MonochromeLuminanceConverter
import kotlin.math.max
import kotlin.math.min

/**
 * Physical screen dimensions used to size Feed image previews and on-open / Wi-Fi full-res caps.
 */
data class DeviceScreenMetricsPx(
    val shortEdgePx: Int,
    val longEdgePx: Int,
) {
    val fullResInlineWidthPx: Int
        get() = shortEdgePx.coerceIn(MIN_FULL_RES_INLINE_WIDTH_PX, MAX_FULL_RES_INLINE_WIDTH_PX)

    val fullResInlineHeightPx: Int
        get() = minOf(
            longEdgePx.coerceAtLeast(MIN_FULL_RES_INLINE_HEIGHT_PX),
            (fullResInlineWidthPx * 3) / 2,
            MAX_FULL_RES_INLINE_HEIGHT_PX,
        )

    fun feedPreviewMaxWidthPx(colorMode: Boolean): Int =
        minOf(
            fullResInlineWidthPx,
            if (colorMode) COLOR_PREVIEW_MAX_WIDTH_PX else MONO_PREVIEW_MAX_WIDTH_PX,
        )

    fun feedPreviewMaxHeightPx(colorMode: Boolean): Int =
        minOf(
            fullResInlineHeightPx,
            if (colorMode) COLOR_PREVIEW_MAX_HEIGHT_PX else MONO_PREVIEW_MAX_HEIGHT_PX,
        )

    fun shouldUpgradeFeedPreviewOnOpen(colorMode: Boolean): Boolean =
        fullResInlineWidthPx > feedPreviewMaxWidthPx(colorMode) ||
            fullResInlineHeightPx > feedPreviewMaxHeightPx(colorMode)

    fun fullResInlineTargetBounds(srcWidthPx: Int, srcHeightPx: Int): Pair<Int, Int> =
        MonochromeLuminanceConverter.computeTallAwareTargetBounds(
            srcWidthPx = srcWidthPx,
            srcHeightPx = srcHeightPx,
            baseMaxWidthPx = fullResInlineWidthPx,
            baseMaxHeightPx = fullResInlineHeightPx,
            maxTallHeightPx = MAX_TALL_IMAGE_HEIGHT_PX,
            maxTotalPixels = FULL_RES_TALL_MAX_PIXELS,
        )

    fun feedPreviewTargetBounds(srcWidthPx: Int, srcHeightPx: Int, colorMode: Boolean): Pair<Int, Int> =
        MonochromeLuminanceConverter.computeTallAwareTargetBounds(
            srcWidthPx = srcWidthPx,
            srcHeightPx = srcHeightPx,
            baseMaxWidthPx = feedPreviewMaxWidthPx(colorMode),
            baseMaxHeightPx = feedPreviewMaxHeightPx(colorMode),
            maxTallHeightPx = MAX_TALL_IMAGE_HEIGHT_PX,
            maxTotalPixels = PREVIEW_TALL_MAX_PIXELS,
        )

    fun isNaturallySmallForFeedPreview(srcWidthPx: Int, srcHeightPx: Int, colorMode: Boolean): Boolean {
        if (srcWidthPx <= 0 || srcHeightPx <= 0) return false
        val (previewMaxW, previewMaxH) = feedPreviewTargetBounds(srcWidthPx, srcHeightPx, colorMode)
        val pixels = srcWidthPx.toLong() * srcHeightPx.toLong()
        return srcWidthPx <= previewMaxW &&
            srcHeightPx <= previewMaxH &&
            pixels <= PREVIEW_TALL_MAX_PIXELS
    }

    companion object {
        const val MIN_FULL_RES_INLINE_WIDTH_PX = 1080
        const val MIN_FULL_RES_INLINE_HEIGHT_PX = 1620
        const val MAX_FULL_RES_INLINE_WIDTH_PX = 1080
        const val MAX_FULL_RES_INLINE_HEIGHT_PX = 1620
        const val MONO_PREVIEW_MAX_WIDTH_PX = 480
        const val MONO_PREVIEW_MAX_HEIGHT_PX = 720
        const val COLOR_PREVIEW_MAX_WIDTH_PX = 640
        const val COLOR_PREVIEW_MAX_HEIGHT_PX = 960
        const val FULL_RES_TALL_MAX_PIXELS = MonochromeLuminanceConverter.DEFAULT_TALL_TRANSCODE_MAX_PIXELS
        const val PREVIEW_TALL_MAX_PIXELS = MonochromeLuminanceConverter.PREVIEW_TALL_TRANSCODE_MAX_PIXELS
        const val MAX_TALL_IMAGE_HEIGHT_PX = MonochromeLuminanceConverter.MAX_TALL_OUTPUT_HEIGHT_PX

        val KOMPAKT_DEFAULT = DeviceScreenMetricsPx(
            shortEdgePx = 480,
            longEdgePx = 800,
        )
    }
}

fun readDeviceScreenMetricsPx(context: Context): DeviceScreenMetricsPx {
    val dm = runCatching { context.getSystemService(DisplayManager::class.java) }.getOrNull()
        ?: runCatching { context.getSystemService(Context.DISPLAY_SERVICE) as? DisplayManager }.getOrNull()
    val display = runCatching { dm?.getDisplay(Display.DEFAULT_DISPLAY) }.getOrNull()
    val mode = runCatching { display?.mode }.getOrNull()
    val modeW = mode?.physicalWidth ?: 0
    val modeH = mode?.physicalHeight ?: 0
    if (modeW > 0 && modeH > 0) {
        return DeviceScreenMetricsPx(
            shortEdgePx = min(modeW, modeH),
            longEdgePx = max(modeW, modeH),
        )
    }
    val metrics = runCatching { context.resources.displayMetrics }.getOrNull()
    val dmW = metrics?.widthPixels ?: 0
    val dmH = metrics?.heightPixels ?: 0
    if (dmW > 0 && dmH > 0) {
        return DeviceScreenMetricsPx(
            shortEdgePx = min(dmW, dmH),
            longEdgePx = max(dmW, dmH),
        )
    }
    return DeviceScreenMetricsPx.KOMPAKT_DEFAULT
}
