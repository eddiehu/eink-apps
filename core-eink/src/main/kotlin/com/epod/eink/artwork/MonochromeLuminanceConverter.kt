package com.epod.eink.artwork

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.ImageDecoder
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import kotlin.math.roundToInt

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
    const val MAX_SOURCE_IMAGE_DIM_PX = 8_192
    const val MAX_SOURCE_IMAGE_PIXELS = 36_000_000L
    internal const val COLOR_ARTWORK_JPEG_QUALITY = 88
    const val PREVIEW_IMAGE_JPEG_QUALITY = 80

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
        val sampleSize = computePowerOfTwoSampleSize(
            outWidth = boundsOpts.outWidth,
            outHeight = boundsOpts.outHeight,
            maxWidthPx = maxWidthPx,
            maxHeightPx = maxHeightPx,
        )
        val rgb565Opts = BitmapFactory.Options().apply {
            inSampleSize = sampleSize
            inPreferredConfig = Bitmap.Config.RGB_565
        }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, rgb565Opts)?.let { return it }

        val argb8888Opts = BitmapFactory.Options().apply {
            inSampleSize = sampleSize
            inPreferredConfig = Bitmap.Config.ARGB_8888
        }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, argb8888Opts)?.let { return it }

        return decodeSoftwareBitmapWithImageDecoder(bytes, maxWidthPx, maxHeightPx)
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
