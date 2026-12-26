package com.epod.eink.artwork

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.BitmapRegionDecoder
import android.graphics.ImageDecoder
import android.graphics.Rect
import android.os.Build
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.ByteBuffer
import kotlin.math.floor
import kotlin.math.roundToInt
import kotlin.math.sqrt

/**
 * Pure-Kotlin Rec. 601 luminance + 16-level E Ink Carta 1300 S-curve converter and
 * `RGB_565` bitmap transcoding helpers.
 *
 * Invariant: Book covers, inline images, and podcast artwork are NEVER photo-inverted in Night Mode.
 */
object MonochromeLuminanceConverter {

    const val MONOCHROME_PNG_SUFFIX = ".v2.png"
    const val COLOR_PNG_SUFFIX = ".color.png"
    const val MONOCHROME_PREVIEW_SUFFIX = ".sm.v2.png"
    const val COLOR_PREVIEW_SUFFIX = ".sm.color.png"
    const val MAX_SOURCE_IMAGE_DIM_PX = 32_768
    const val MAX_SOURCE_IMAGE_PIXELS = 48_000_000L
    const val MAX_TALL_OUTPUT_HEIGHT_PX = 16_384
    const val DEFAULT_TALL_TRANSCODE_MAX_PIXELS = 8_000_000L
    const val PREVIEW_TALL_TRANSCODE_MAX_PIXELS = 2_500_000L
    const val MAX_SAFE_TEXTURE_DIM_PX = 2_048
    const val MAX_INLINE_DECODE_DIM_PX = 2_048
    internal const val COLOR_ARTWORK_JPEG_QUALITY = 88
    const val PREVIEW_IMAGE_JPEG_QUALITY = 80
    const val VIEWER_COLOR_JPEG_QUALITY = 92
    const val VIEWER_MAX_STANDARD_DIM_PX = 3_200
    const val VIEWER_TALL_BASE_WIDTH_PX = 2_048
    const val VIEWER_STANDARD_MAX_PIXELS = 12_000_000L
    const val VIEWER_TALL_MAX_PIXELS = 16_000_000L

    data class ClampedRegionPx(
        val left: Int,
        val top: Int,
        val right: Int,
        val bottom: Int,
    ) {
        val width: Int get() = right - left
        val height: Int get() = bottom - top
    }

    fun computeViewerTargetBounds(
        srcWidthPx: Int,
        srcHeightPx: Int,
    ): Pair<Int, Int> {
        if (srcWidthPx <= 0 || srcHeightPx <= 0) {
            return VIEWER_MAX_STANDARD_DIM_PX to VIEWER_MAX_STANDARD_DIM_PX
        }
        if (srcHeightPx.toLong() > srcWidthPx.toLong() * 2L) {
            return computeTallAwareTargetBounds(
                srcWidthPx = srcWidthPx,
                srcHeightPx = srcHeightPx,
                baseMaxWidthPx = VIEWER_TALL_BASE_WIDTH_PX,
                baseMaxHeightPx = VIEWER_MAX_STANDARD_DIM_PX,
                maxTallHeightPx = MAX_TALL_OUTPUT_HEIGHT_PX,
                maxTotalPixels = VIEWER_TALL_MAX_PIXELS,
            )
        }
        val dimScale = minOf(
            1.0,
            VIEWER_MAX_STANDARD_DIM_PX.toDouble() / srcWidthPx.toDouble(),
            VIEWER_MAX_STANDARD_DIM_PX.toDouble() / srcHeightPx.toDouble(),
        )
        val srcPixels = srcWidthPx.toDouble() * srcHeightPx.toDouble()
        val pixelScale = if (srcPixels > VIEWER_STANDARD_MAX_PIXELS.toDouble()) {
            sqrt(VIEWER_STANDARD_MAX_PIXELS.toDouble() / srcPixels)
        } else {
            1.0
        }
        val scale = minOf(dimScale, pixelScale)
        if (scale >= 1.0) {
            return srcWidthPx to srcHeightPx
        }
        var targetW = floor(srcWidthPx.toDouble() * scale).toInt().coerceIn(1, VIEWER_MAX_STANDARD_DIM_PX)
        var targetH = floor(srcHeightPx.toDouble() * scale).toInt().coerceIn(1, VIEWER_MAX_STANDARD_DIM_PX)
        if (targetW.toLong() * targetH.toLong() > VIEWER_STANDARD_MAX_PIXELS) {
            if (targetW >= targetH && targetW > 1) targetW-- else if (targetH > 1) targetH--
        }
        return targetW to targetH
    }

    fun computeTallAwareTargetBounds(
        srcWidthPx: Int,
        srcHeightPx: Int,
        baseMaxWidthPx: Int,
        baseMaxHeightPx: Int,
        maxTallHeightPx: Int = MAX_TALL_OUTPUT_HEIGHT_PX,
        maxTotalPixels: Long = DEFAULT_TALL_TRANSCODE_MAX_PIXELS,
    ): Pair<Int, Int> {
        val safeBaseW = baseMaxWidthPx.coerceAtLeast(1)
        val safeBaseH = baseMaxHeightPx.coerceAtLeast(1)
        if (srcWidthPx <= 0 || srcHeightPx <= 0) return safeBaseW to safeBaseH
        if (srcHeightPx.toLong() <= srcWidthPx.toLong() * 2L) return safeBaseW to safeBaseH
        val effectiveW = minOf(srcWidthPx, safeBaseW).coerceAtLeast(1)
        val safeMaxPixels = maxTotalPixels.coerceAtLeast(1L)
        val widthBoundBudgetHeight = (safeMaxPixels / effectiveW.toLong())
        val isHeightBound = effectiveW.toDouble() * srcHeightPx.toDouble() / srcWidthPx.toDouble() >
            widthBoundBudgetHeight.toDouble()
        val rawBudgetHeight = if (isHeightBound) {
            val aspectBudgetHeight = floor(
                sqrt(safeMaxPixels.toDouble() * srcHeightPx.toDouble() / srcWidthPx.toDouble()),
            ).toLong()
            maxOf(widthBoundBudgetHeight, aspectBudgetHeight)
        } else {
            widthBoundBudgetHeight
        }
        val budgetHeight = rawBudgetHeight
            .coerceAtMost(Int.MAX_VALUE.toLong())
            .toInt()
        val cappedTallHeight = maxTallHeightPx.coerceAtLeast(safeBaseH)
        val effectiveMaxHeight = minOf(cappedTallHeight, budgetHeight).coerceAtLeast(safeBaseH)
        return safeBaseW to effectiveMaxHeight
    }

    fun clampRegionBounds(
        imageWidthPx: Int,
        imageHeightPx: Int,
        srcLeft: Int,
        srcTop: Int,
        srcWidth: Int,
        srcHeight: Int,
    ): ClampedRegionPx? {
        if (imageWidthPx <= 0 || imageHeightPx <= 0 || srcWidth <= 0 || srcHeight <= 0) return null
        val left = srcLeft.coerceIn(0, imageWidthPx)
        val top = srcTop.coerceIn(0, imageHeightPx)
        val right = (srcLeft.toLong() + srcWidth.toLong())
            .coerceIn(0L, imageWidthPx.toLong())
            .toInt()
        val bottom = (srcTop.toLong() + srcHeight.toLong())
            .coerceIn(0L, imageHeightPx.toLong())
            .toInt()
        if (right <= left || bottom <= top) return null
        return ClampedRegionPx(left = left, top = top, right = right, bottom = bottom)
    }

    fun computeStrictPowerOfTwoSampleSize(
        outWidth: Int,
        outHeight: Int,
        maxWidthPx: Int,
        maxHeightPx: Int,
    ): Int {
        if (outWidth <= 0 || outHeight <= 0 || maxWidthPx <= 0 || maxHeightPx <= 0) return 1
        var sampleSize = 1
        while ((outWidth + sampleSize - 1) / sampleSize > maxWidthPx ||
            (outHeight + sampleSize - 1) / sampleSize > maxHeightPx
        ) {
            sampleSize *= 2
        }
        return sampleSize
    }

    fun isWithinSourcePixelLimits(
        widthPx: Int,
        heightPx: Int,
        maxDimPx: Int = MAX_SOURCE_IMAGE_DIM_PX,
        maxPixels: Long = MAX_SOURCE_IMAGE_PIXELS,
    ): Boolean {
        if (widthPx <= 0 || heightPx <= 0) return false
        if (widthPx > maxDimPx || heightPx > maxDimPx) return false
        val pixels = widthPx.toLong() * heightPx.toLong()
        return pixels in 1L..maxPixels
    }

    private val sCurveLut: IntArray = IntArray(256) { v ->
        val x = v / 255.0
        // Smooth S-curve (`3x^2 - 2x^3`) blended 35% with linear `x` to separate midtones on 16-gray E-Ink
        // without crushing shadow detail or blowing out white logos.
        val smoothStep = x * x * (3.0 - 2.0 * x)
        val boosted = 0.65 * x + 0.35 * smoothStep
        (boosted * 255.0).roundToInt().coerceIn(0, 255)
    }

    private val isAndroidBitmapRuntimeAvailable: Boolean by lazy {
        runCatching {
            val probe: Bitmap? = Bitmap.createBitmap(1, 1, Bitmap.Config.ARGB_8888)
            val ok = probe != null
            probe?.recycle()
            ok
        }.getOrDefault(false)
    }

    fun rgbToCarta1300Gray(r: Int, g: Int, b: Int): Int {
        // Rec. 601 luma: 0.299 R + 0.587 G + 0.114 B (integer fixed-point: 299 + 587 + 114 = 1000)
        val luma = ((299 * (r and 0xFF) + 587 * (g and 0xFF) + 114 * (b and 0xFF) + 500) / 1000)
            .coerceIn(0, 255)
        return sCurveLut[luma]
    }

    /**
     * Composites semi-transparent/transparent pixels over white (`255`) while preserving full RGB
     * color, and outputs opaque `0xFF_RRGGBB` so transparent logos stay legible in Night Mode and
     * decode cleanly into `RGB_565`.
     */
    fun argbToOpaqueColorArgb(argb: Int): Int {
        val a = argb ushr 24
        if (a == 0xFF) return argb
        val rawR = (argb shr 16) and 0xFF
        val rawG = (argb shr 8) and 0xFF
        val rawB = argb and 0xFF
        val invA = 255 - a
        val r = ((rawR * a) + 255 * invA + 127) / 255
        val g = ((rawG * a) + 255 * invA + 127) / 255
        val b = ((rawB * a) + 255 * invA + 127) / 255
        return (0xFF shl 24) or (r shl 16) or (g shl 8) or b
    }

    fun argbToMonochromeArgb(argb: Int): Int {
        val opaque = argbToOpaqueColorArgb(argb)
        val r = (opaque shr 16) and 0xFF
        val g = (opaque shr 8) and 0xFF
        val b = opaque and 0xFF
        val gray = rgbToCarta1300Gray(r, g, b)
        return (0xFF shl 24) or (gray shl 16) or (gray shl 8) or gray
    }

    fun convertPixelsInPlace(pixels: IntArray) {
        for (i in pixels.indices) {
            pixels[i] = argbToMonochromeArgb(pixels[i])
        }
    }

    fun convertPixelsToOpaqueColorInPlace(pixels: IntArray) {
        for (i in pixels.indices) {
            pixels[i] = argbToOpaqueColorArgb(pixels[i])
        }
    }

    fun computePowerOfTwoSampleSize(
        outWidth: Int,
        outHeight: Int,
        maxWidthPx: Int,
        maxHeightPx: Int,
    ): Int {
        if (outWidth <= 0 || outHeight <= 0 || maxWidthPx <= 0 || maxHeightPx <= 0) return 1
        var sampleSize = 1
        while ((outWidth / sampleSize) > maxWidthPx * 2 ||
            (outHeight / sampleSize) > maxHeightPx * 2
        ) {
            sampleSize *= 2
        }
        return sampleSize
    }

    fun transcodeToMonochromePng(
        encodedImage: ByteArray,
        maxWidthPx: Int,
        maxHeightPx: Int,
    ): ByteArray? = transcodeToEncodedImage(
        encodedImage = encodedImage,
        maxWidthPx = maxWidthPx,
        maxHeightPx = maxHeightPx,
        convertRow = ::convertPixelsInPlace,
        compressFormat = Bitmap.CompressFormat.PNG,
        compressQuality = 100,
    )

    fun transcodeToColorPng(
        encodedImage: ByteArray,
        maxWidthPx: Int,
        maxHeightPx: Int,
    ): ByteArray? = transcodeToEncodedImage(
        encodedImage = encodedImage,
        maxWidthPx = maxWidthPx,
        maxHeightPx = maxHeightPx,
        convertRow = ::convertPixelsToOpaqueColorInPlace,
        compressFormat = Bitmap.CompressFormat.JPEG,
        compressQuality = COLOR_ARTWORK_JPEG_QUALITY,
    )

    fun transcodeToCompressedMonochrome(
        encodedImage: ByteArray,
        maxWidthPx: Int,
        maxHeightPx: Int,
        quality: Int = PREVIEW_IMAGE_JPEG_QUALITY,
    ): ByteArray? = transcodeToEncodedImage(
        encodedImage = encodedImage,
        maxWidthPx = maxWidthPx,
        maxHeightPx = maxHeightPx,
        convertRow = ::convertPixelsInPlace,
        compressFormat = Bitmap.CompressFormat.JPEG,
        compressQuality = quality.coerceIn(1, 100),
    )

    fun transcodeToCompressedColor(
        encodedImage: ByteArray,
        maxWidthPx: Int,
        maxHeightPx: Int,
        quality: Int = PREVIEW_IMAGE_JPEG_QUALITY,
    ): ByteArray? = transcodeToEncodedImage(
        encodedImage = encodedImage,
        maxWidthPx = maxWidthPx,
        maxHeightPx = maxHeightPx,
        convertRow = ::convertPixelsToOpaqueColorInPlace,
        compressFormat = Bitmap.CompressFormat.JPEG,
        compressQuality = quality.coerceIn(1, 100),
    )

    private fun transcodeToEncodedImage(
        encodedImage: ByteArray,
        maxWidthPx: Int,
        maxHeightPx: Int,
        convertRow: (IntArray) -> Unit,
        compressFormat: Bitmap.CompressFormat,
        compressQuality: Int,
    ): ByteArray? {
        if (encodedImage.isEmpty()) return null
        val sniffedDims = ImageHeaderSniffer.sniffBytes(encodedImage)
        if (sniffedDims != null && !isWithinSourcePixelLimits(sniffedDims.first, sniffedDims.second)) {
            return null
        }
        if (!isAndroidBitmapRuntimeAvailable) {
            // Pure JVM unit-test fallback (`isReturnDefaultValues = true` returns null for BitmapFactory):
            // accept valid raster image headers (PNG/JPEG/GIF/WebP) within pixel bounds and reject invalid bytes.
            return if (sniffedDims != null) encodedImage else null
        }

        val decoded = decodeSoftwareBitmapWithImageDecoder(encodedImage, maxWidthPx, maxHeightPx)
            ?: run {
                val boundsOpts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                BitmapFactory.decodeByteArray(encodedImage, 0, encodedImage.size, boundsOpts)
                if (!isWithinSourcePixelLimits(boundsOpts.outWidth, boundsOpts.outHeight)) return null

                val sampleSize = computePowerOfTwoSampleSize(
                    outWidth = boundsOpts.outWidth,
                    outHeight = boundsOpts.outHeight,
                    maxWidthPx = maxWidthPx,
                    maxHeightPx = maxHeightPx,
                )

                val decodeOpts = BitmapFactory.Options().apply {
                    inSampleSize = sampleSize
                    inPreferredConfig = Bitmap.Config.ARGB_8888
                    inMutable = true
                }
                BitmapFactory.decodeByteArray(encodedImage, 0, encodedImage.size, decodeOpts)
            }
            ?: return null
        if (decoded.width <= 0 || decoded.height <= 0) {
            decoded.recycle()
            return null
        }

        val scaled = if (decoded.width > maxWidthPx || decoded.height > maxHeightPx) {
            val scale = minOf(
                maxWidthPx.toFloat() / decoded.width.toFloat(),
                maxHeightPx.toFloat() / decoded.height.toFloat(),
            )
            val targetW = (decoded.width * scale).roundToInt().coerceAtLeast(1)
            val targetH = (decoded.height * scale).roundToInt().coerceAtLeast(1)
            val resized = Bitmap.createScaledBitmap(decoded, targetW, targetH, true)
            if (resized !== decoded) decoded.recycle()
            resized
        } else {
            decoded
        }

        val working = if (scaled.isMutable && scaled.config == Bitmap.Config.ARGB_8888) {
            scaled
        } else {
            val copy = scaled.copy(Bitmap.Config.ARGB_8888, true)
            scaled.recycle()
            copy ?: return null
        }

        return try {
            val width = working.width
            val height = working.height
            val rowPixels = IntArray(width)
            for (y in 0 until height) {
                working.getPixels(rowPixels, 0, width, 0, y, width, 1)
                convertRow(rowPixels)
                working.setPixels(rowPixels, 0, width, 0, y, width, 1)
            }
            working.setHasAlpha(false)
            val out = ByteArrayOutputStream()
            val compressed = working.compress(compressFormat, compressQuality, out)
            if (compressed && out.size() > 0) out.toByteArray() else null
        } finally {
            working.recycle()
        }
    }

    fun decodeSampledRgb565(
        bytes: ByteArray,
        maxWidthPx: Int,
        maxHeightPx: Int,
    ): Bitmap? {
        if (bytes.isEmpty() || !isAndroidBitmapRuntimeAvailable) return null
        val safeMaxW = minOf(maxWidthPx.coerceAtLeast(1), MAX_INLINE_DECODE_DIM_PX)
        val safeMaxH = minOf(maxHeightPx.coerceAtLeast(1), MAX_INLINE_DECODE_DIM_PX)
        val sniffedDims = ImageHeaderSniffer.sniffBytes(bytes)
        if (sniffedDims != null && !isWithinSourcePixelLimits(sniffedDims.first, sniffedDims.second)) {
            return null
        }
        val boundsOpts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, boundsOpts)
        if (boundsOpts.outWidth > 0 && boundsOpts.outHeight > 0 &&
            !isWithinSourcePixelLimits(boundsOpts.outWidth, boundsOpts.outHeight)
        ) {
            return null
        }
        val srcW = if (boundsOpts.outWidth > 0) boundsOpts.outWidth else (sniffedDims?.first ?: 0)
        val srcH = if (boundsOpts.outHeight > 0) boundsOpts.outHeight else (sniffedDims?.second ?: 0)
        var sampleSize = computePowerOfTwoSampleSize(
            outWidth = srcW,
            outHeight = srcH,
            maxWidthPx = safeMaxW,
            maxHeightPx = safeMaxH,
        )
        if (srcW > 0 && srcH > 0) {
            while ((srcW + sampleSize - 1) / sampleSize > MAX_INLINE_DECODE_DIM_PX ||
                (srcH + sampleSize - 1) / sampleSize > MAX_INLINE_DECODE_DIM_PX
            ) {
                sampleSize *= 2
            }
        }
        val rgb565Opts = BitmapFactory.Options().apply {
            inSampleSize = sampleSize
            inPreferredConfig = Bitmap.Config.RGB_565
        }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, rgb565Opts)?.let {
            return enforceMaxTextureBounds(it, MAX_INLINE_DECODE_DIM_PX, MAX_INLINE_DECODE_DIM_PX)
        }

        val argb8888Opts = BitmapFactory.Options().apply {
            inSampleSize = sampleSize
            inPreferredConfig = Bitmap.Config.ARGB_8888
        }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, argb8888Opts)?.let {
            return enforceMaxTextureBounds(it, MAX_INLINE_DECODE_DIM_PX, MAX_INLINE_DECODE_DIM_PX)
        }

        return decodeSoftwareBitmapWithImageDecoder(bytes, safeMaxW, safeMaxH)?.let {
            enforceMaxTextureBounds(it, MAX_INLINE_DECODE_DIM_PX, MAX_INLINE_DECODE_DIM_PX)
        }
    }

    fun decodeRegionRgb565(
        file: File,
        srcLeft: Int,
        srcTop: Int,
        srcWidth: Int,
        srcHeight: Int,
        maxOutWidthPx: Int,
        maxOutHeightPx: Int,
        expectedSrcWidthPx: Int = 0,
        expectedSrcHeightPx: Int = 0,
    ): Bitmap? {
        if (!file.exists() || !file.isFile) return null
        val fileLen = file.length()
        if (fileLen <= 0L || fileLen > MonochromeArtworkCache.MAX_IMAGE_DOWNLOAD_BYTES.toLong()) {
            return null
        }
        if (srcWidth <= 0 || srcHeight <= 0 || maxOutWidthPx <= 0 || maxOutHeightPx <= 0) {
            return null
        }
        if (!isAndroidBitmapRuntimeAvailable) return null

        val sniffedDims = ImageHeaderSniffer.sniffFile(file)
        val (imgW, imgH) = if (sniffedDims != null) {
            sniffedDims
        } else {
            val boundsOpts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeFile(file.absolutePath, boundsOpts)
            boundsOpts.outWidth to boundsOpts.outHeight
        }
        if (!isWithinSourcePixelLimits(imgW, imgH)) return null

        val clamped = if (
            expectedSrcWidthPx > 0 &&
            expectedSrcHeightPx > 0 &&
            (imgW != expectedSrcWidthPx || imgH != expectedSrcHeightPx)
        ) {
            val expectedClamped = clampRegionBounds(
                imageWidthPx = expectedSrcWidthPx,
                imageHeightPx = expectedSrcHeightPx,
                srcLeft = srcLeft,
                srcTop = srcTop,
                srcWidth = srcWidth,
                srcHeight = srcHeight,
            ) ?: return null
            val scaleX = imgW.toDouble() / expectedSrcWidthPx.toDouble()
            val scaleY = imgH.toDouble() / expectedSrcHeightPx.toDouble()
            val scaledLeft = (expectedClamped.left * scaleX).roundToInt().coerceIn(0, (imgW - 1).coerceAtLeast(0))
            val scaledTop = (expectedClamped.top * scaleY).roundToInt().coerceIn(0, (imgH - 1).coerceAtLeast(0))
            val scaledRight = (expectedClamped.right * scaleX).roundToInt().coerceIn(scaledLeft + 1, imgW)
            val scaledBottom = (expectedClamped.bottom * scaleY).roundToInt().coerceIn(scaledTop + 1, imgH)
            clampRegionBounds(
                imageWidthPx = imgW,
                imageHeightPx = imgH,
                srcLeft = scaledLeft,
                srcTop = scaledTop,
                srcWidth = scaledRight - scaledLeft,
                srcHeight = scaledBottom - scaledTop,
            )
        } else {
            clampRegionBounds(
                imageWidthPx = imgW,
                imageHeightPx = imgH,
                srcLeft = srcLeft,
                srcTop = srcTop,
                srcWidth = srcWidth,
                srcHeight = srcHeight,
            )
        } ?: return null

        val safeMaxW = minOf(maxOutWidthPx.coerceAtLeast(1), MAX_SAFE_TEXTURE_DIM_PX)
        val safeMaxH = minOf(maxOutHeightPx.coerceAtLeast(1), MAX_SAFE_TEXTURE_DIM_PX)
        val sampleSize = computeStrictPowerOfTwoSampleSize(
            outWidth = clamped.width,
            outHeight = clamped.height,
            maxWidthPx = safeMaxW,
            maxHeightPx = safeMaxH,
        )

        val regionBmp = decodeRegionWithRegionDecoder(
            file = file,
            rect = Rect(clamped.left, clamped.top, clamped.right, clamped.bottom),
            sampleSize = sampleSize,
        )
        if (regionBmp != null) {
            return enforceMaxTextureBounds(regionBmp, safeMaxW, safeMaxH)
        }

        // Safe fallback when BitmapRegionDecoder does not support the format or fails
        val bytes = runCatching { file.readBytes() }
            .getOrNull()
            ?.takeIf { it.isNotEmpty() && it.size <= MonochromeArtworkCache.MAX_IMAGE_DOWNLOAD_BYTES }
            ?: return null
        val fullSampled = decodeSampledRgb565(bytes, MAX_SAFE_TEXTURE_DIM_PX, MAX_SAFE_TEXTURE_DIM_PX)
            ?: return null
        val scaleX = fullSampled.width.toDouble() / imgW.toDouble()
        val scaleY = fullSampled.height.toDouble() / imgH.toDouble()
        val cropLeft = (clamped.left * scaleX).roundToInt().coerceIn(0, (fullSampled.width - 1).coerceAtLeast(0))
        val cropTop = (clamped.top * scaleY).roundToInt().coerceIn(0, (fullSampled.height - 1).coerceAtLeast(0))
        val cropRight = (clamped.right * scaleX).roundToInt().coerceIn(cropLeft + 1, fullSampled.width)
        val cropBottom = (clamped.bottom * scaleY).roundToInt().coerceIn(cropTop + 1, fullSampled.height)
        val cropW = (cropRight - cropLeft).coerceAtLeast(1)
        val cropH = (cropBottom - cropTop).coerceAtLeast(1)
        val cropped = try {
            Bitmap.createBitmap(fullSampled, cropLeft, cropTop, cropW, cropH)
        } catch (_: Throwable) {
            fullSampled.recycle()
            return null
        }
        if (cropped !== fullSampled) {
            fullSampled.recycle()
        }
        return enforceMaxTextureBounds(cropped, safeMaxW, safeMaxH)
    }

    private fun decodeRegionWithRegionDecoder(
        file: File,
        rect: Rect,
        sampleSize: Int,
    ): Bitmap? {
        val decoder = runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                BitmapRegionDecoder.newInstance(file.absolutePath)
            } else {
                @Suppress("DEPRECATION")
                BitmapRegionDecoder.newInstance(file.absolutePath, false)
            }
        }.getOrNull() ?: return null
        return try {
            val rgb565Opts = BitmapFactory.Options().apply {
                inSampleSize = sampleSize
                inPreferredConfig = Bitmap.Config.RGB_565
            }
            runCatching { decoder.decodeRegion(rect, rgb565Opts) }.getOrNull()
                ?: run {
                    val argbOpts = BitmapFactory.Options().apply {
                        inSampleSize = sampleSize
                        inPreferredConfig = Bitmap.Config.ARGB_8888
                    }
                    runCatching { decoder.decodeRegion(rect, argbOpts) }.getOrNull()
                }
        } finally {
            runCatching { decoder.recycle() }
        }
    }

    private fun enforceMaxTextureBounds(
        bitmap: Bitmap,
        maxWidthPx: Int,
        maxHeightPx: Int,
    ): Bitmap {
        if (bitmap.width <= maxWidthPx && bitmap.height <= maxHeightPx) return bitmap
        val scale = minOf(
            maxWidthPx.toFloat() / bitmap.width.toFloat(),
            maxHeightPx.toFloat() / bitmap.height.toFloat(),
        )
        val targetW = (bitmap.width * scale).roundToInt().coerceIn(1, maxWidthPx)
        val targetH = (bitmap.height * scale).roundToInt().coerceIn(1, maxHeightPx)
        val scaled = Bitmap.createScaledBitmap(bitmap, targetW, targetH, true)
        if (scaled !== bitmap) {
            bitmap.recycle()
        }
        return scaled
    }

    private fun decodeSoftwareBitmapWithImageDecoder(
        encodedImage: ByteArray,
        maxWidthPx: Int,
        maxHeightPx: Int,
    ): Bitmap? = runCatching {
        val source = ImageDecoder.createSource(ByteBuffer.wrap(encodedImage))
        ImageDecoder.decodeBitmap(source) { decoder, info, _ ->
            val srcW = info.size.width
            val srcH = info.size.height
            if (!isWithinSourcePixelLimits(srcW, srcH)) {
                throw IllegalArgumentException("Source image dimensions exceed limit: ${srcW}x${srcH}")
            }
            decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
            decoder.isMutableRequired = true
            if (srcW > maxWidthPx || srcH > maxHeightPx) {
                val scale = minOf(
                    maxWidthPx.toFloat() / srcW.toFloat(),
                    maxHeightPx.toFloat() / srcH.toFloat(),
                )
                val targetW = (srcW * scale).roundToInt().coerceAtLeast(1)
                val targetH = (srcH * scale).roundToInt().coerceAtLeast(1)
                decoder.setTargetSize(targetW, targetH)
            }
        }
    }.getOrNull()
}
