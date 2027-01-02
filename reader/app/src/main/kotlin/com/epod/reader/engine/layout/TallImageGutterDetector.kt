package com.epod.reader.engine.layout

import android.graphics.Bitmap
import com.epod.eink.artwork.ImageHeaderSniffer
import com.epod.eink.artwork.MonochromeArtworkCache
import com.epod.eink.artwork.MonochromeLuminanceConverter
import com.epod.reader.data.content.MonochromeArtworkRepository
import java.io.File
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.roundToInt

/**
 * Resolves a clean horizontal gutter (e.g. blank margin between comic panels) within
 * `minSrcY..maxSrcY` of a tall vertical image so paginated strip splits avoid slicing through
 * panels or speech bubbles.
 */
fun interface ImageGutterResolver {
    fun findHorizontalGutterY(
        localPath: String,
        intrinsicWidthPx: Int,
        intrinsicHeightPx: Int,
        minSrcY: Int,
        maxSrcY: Int,
        preferredSrcY: Int,
    ): Int?
}

/**
 * Pure-Kotlin horizontal gutter detection for tall vertical images (comics, infographics, charts).
 *
 * Detects contiguous horizontal bands of luminance-uniform rows while tolerating a small fraction
 * of edge/border outlier pixels (e.g., vertical panel frame lines on the left/right edges).
 */
object TallImageGutterDetector {
    const val DEFAULT_MIN_BAND_THICKNESS_ROWS = 3
    const val DEFAULT_MAX_LUMA_RANGE = 18
    const val DEFAULT_MAX_OUTLIER_FRACTION = 0.02f
    const val MAX_PROBE_WIDTH_PX = 256
    const val MAX_PROBE_HEIGHT_PX = 512
    private const val MAX_THICKNESS_BONUS_ROWS = 16
    private const val THICKNESS_BONUS_WEIGHT = 0.5f

    /**
     * Converts a 32-bit Android ARGB pixel (compositing transparency over white) to Rec. 601 luma
     * in `0..255`.
     */
    fun argbToLuma(argb: Int): Int {
        val opaque = MonochromeLuminanceConverter.argbToOpaqueColorArgb(argb)
        val r = (opaque shr 16) and 0xFF
        val g = (opaque shr 8) and 0xFF
        val b = opaque and 0xFF
        return ((299 * r + 587 * g + 114 * b + 500) / 1000).coerceIn(0, 255)
    }

    /**
     * Checks whether a pixel row is luminance-uniform within [maxRange] after allowing up to
     * [maxOutlierFraction] outlier pixels (e.g., vertical panel borders or minor compression noise).
     *
     * Accepts either pre-computed luma values (`0..255`) or opaque/translucent ARGB pixels
     * (`value !in 0..255`).
     */
    fun isUniformLumaRow(
        rowArgbOrLuma: IntArray,
        maxRange: Int = DEFAULT_MAX_LUMA_RANGE,
        maxOutlierFraction: Float = DEFAULT_MAX_OUTLIER_FRACTION,
    ): Boolean {
        val n = rowArgbOrLuma.size
        if (n == 0) return false
        if (n == 1) return true
        val safeRange = maxRange.coerceIn(0, 255)
        val safeOutlierFrac = maxOutlierFraction.coerceIn(0f, 0.49f)
        val maxOutliers = floor(n.toDouble() * safeOutlierFrac.toDouble() + 1e-6).toInt()
        val requiredInliers = (n - maxOutliers).coerceIn(1, n)

        val hist = IntArray(256)
        for (i in 0 until n) {
            val raw = rowArgbOrLuma[i]
            val luma = if (raw in 0..255) raw else argbToLuma(raw)
            hist[luma]++
        }

        val windowWidth = (safeRange + 1).coerceIn(1, 256)
        var windowSum = 0
        for (v in 0 until windowWidth) {
            windowSum += hist[v]
        }
        if (windowSum >= requiredInliers) return true
        for (hi in windowWidth until 256) {
            windowSum += hist[hi] - hist[hi - windowWidth]
            if (windowSum >= requiredInliers) return true
        }
        return false
    }

    /**
     * Finds the best contiguous band of uniform rows of length `>= minBandThicknessRows` inside
     * `0 until rowCount`, favoring proximity to [preferredOffset] and preferring thicker clean
     * gutters when near-tied, and returns the winning band's midpoint row index.
     */
    fun findBestGutterRow(
        rowCount: Int,
        rowIsUniform: (Int) -> Boolean,
        preferredOffset: Int,
        minBandThicknessRows: Int = DEFAULT_MIN_BAND_THICKNESS_ROWS,
    ): Int? {
        if (rowCount <= 0 || minBandThicknessRows <= 0) return null
        val clampedPref = preferredOffset.coerceIn(0, rowCount - 1)

        var bestMid = -1
        var bestThickness = -1
        var bestDist = Int.MAX_VALUE
        var bestCost = Float.POSITIVE_INFINITY

        var runStart = -1
        fun considerRun(start: Int, endInclusive: Int) {
            val thickness = endInclusive - start + 1
            if (thickness < minBandThicknessRows) return
            val mid = (start + endInclusive) / 2
            val dist = abs(mid - clampedPref)
            val bonus = minOf(thickness - minBandThicknessRows, MAX_THICKNESS_BONUS_ROWS) * THICKNESS_BONUS_WEIGHT
            val cost = dist.toFloat() - bonus
            val isBetter = bestMid < 0 ||
                cost < bestCost ||
                (cost == bestCost && thickness > bestThickness) ||
                (cost == bestCost && thickness == bestThickness && dist < bestDist) ||
                (cost == bestCost && thickness == bestThickness && dist == bestDist && mid > bestMid)
            if (isBetter) {
                bestMid = mid
                bestThickness = thickness
                bestDist = dist
                bestCost = cost
            }
        }

        for (r in 0 until rowCount) {
            if (rowIsUniform(r)) {
                if (runStart < 0) runStart = r
            } else if (runStart >= 0) {
                considerRun(runStart, r - 1)
                runStart = -1
            }
        }
        if (runStart >= 0) {
            considerRun(runStart, rowCount - 1)
        }
        return if (bestMid >= 0) bestMid else null
    }
}

/**
 * Android `BitmapRegionDecoder`-backed [ImageGutterResolver] that decodes only the narrow search
 * band `minSrcY..maxSrcY` downsampled to `<= 256 px` wide via
 * [MonochromeLuminanceConverter.decodeRegionRgb565], probes rows for horizontal gutters, and
 * recycles the probe bitmap in `finally`.
 */
class AndroidImageGutterResolver : ImageGutterResolver {
    override fun findHorizontalGutterY(
        localPath: String,
        intrinsicWidthPx: Int,
        intrinsicHeightPx: Int,
        minSrcY: Int,
        maxSrcY: Int,
        preferredSrcY: Int,
    ): Int? {
        if (localPath.isBlank() || intrinsicWidthPx <= 0 || intrinsicHeightPx <= 0) return null
        val file = MonochromeArtworkRepository.resolveExistingImageFile(localPath) ?: return null
        val fileLen = file.length()
        if (fileLen <= 0L || fileLen > MonochromeArtworkCache.MAX_IMAGE_DOWNLOAD_BYTES.toLong()) {
            return null
        }

        val bandTop = minSrcY.coerceIn(0, intrinsicHeightPx - 1)
        val bandBottom = maxSrcY.coerceIn(bandTop + 1, intrinsicHeightPx)
        val bandHeight = bandBottom - bandTop
        if (bandHeight < TallImageGutterDetector.DEFAULT_MIN_BAND_THICKNESS_ROWS) return null

        val actualDims = ImageHeaderSniffer.sniffFile(file)
        val actualW = actualDims?.first ?: intrinsicWidthPx
        val actualH = actualDims?.second ?: intrinsicHeightPx
        if (!MonochromeLuminanceConverter.isWithinSourcePixelLimits(actualW, actualH)) return null

        val scaleToFileY = actualH.toDouble() / intrinsicHeightPx.toDouble()
        val decTop = (bandTop * scaleToFileY).roundToInt().coerceIn(0, actualH - 1)
        val decBottom = (bandBottom * scaleToFileY).roundToInt().coerceIn(decTop + 1, actualH)
        val decHeight = decBottom - decTop
        if (decHeight < TallImageGutterDetector.DEFAULT_MIN_BAND_THICKNESS_ROWS) return null

        val probeBmp: Bitmap = MonochromeLuminanceConverter.decodeRegionRgb565(
            file = file,
            srcLeft = 0,
            srcTop = decTop,
            srcWidth = actualW,
            srcHeight = decHeight,
            maxOutWidthPx = TallImageGutterDetector.MAX_PROBE_WIDTH_PX,
            maxOutHeightPx = TallImageGutterDetector.MAX_PROBE_HEIGHT_PX,
        ) ?: return null

        return try {
            val probeW = probeBmp.width
            val probeH = probeBmp.height
            if (probeW <= 0 || probeH <= 0) return null

            val effectiveScaleY = bandHeight.toDouble() / probeH.toDouble()
            val effectiveMinBandRows = ceil(
                TallImageGutterDetector.DEFAULT_MIN_BAND_THICKNESS_ROWS.toDouble() / effectiveScaleY.coerceAtLeast(1.0),
            ).toInt().coerceIn(1, probeH)

            val rowPixels = IntArray(probeW)
            val rowLuma = IntArray(probeW)
            val uniformRows = BooleanArray(probeH)
            for (y in 0 until probeH) {
                probeBmp.getPixels(rowPixels, 0, probeW, 0, y, probeW, 1)
                for (x in 0 until probeW) {
                    rowLuma[x] = TallImageGutterDetector.argbToLuma(rowPixels[x])
                }
                uniformRows[y] = TallImageGutterDetector.isUniformLumaRow(rowLuma)
            }

            val preferredFraction = ((preferredSrcY - bandTop).toDouble() / bandHeight.toDouble())
                .coerceIn(0.0, 1.0)
            val preferredRow = (preferredFraction * (probeH - 1)).roundToInt().coerceIn(0, probeH - 1)
            val bestRow = TallImageGutterDetector.findBestGutterRow(
                rowCount = probeH,
                rowIsUniform = { uniformRows[it] },
                preferredOffset = preferredRow,
                minBandThicknessRows = effectiveMinBandRows,
            ) ?: return null

            val mappedSrcY = bandTop + (((bestRow + 0.5) / probeH.toDouble()) * bandHeight.toDouble()).roundToInt()
            mappedSrcY.coerceIn(bandTop, bandBottom)
        } finally {
            runCatching { probeBmp.recycle() }
        }
    }
}
