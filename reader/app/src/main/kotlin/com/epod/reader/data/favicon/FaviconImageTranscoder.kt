package com.epod.reader.data.favicon

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.ImageDecoder
import com.epod.eink.artwork.ImageHeaderSniffer
import com.epod.eink.artwork.MonochromeLuminanceConverter
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import kotlin.math.abs
import kotlin.math.roundToInt

data class FaviconBitmap(
    val bitmap: Bitmap,
    val needsLightPlateOnDark: Boolean = false,
)

/**
 * Bounds-checked favicon decoder & lossless PNG transcoder (`<= 64 x 64 px`).
 *
 * - E-Ink (`colorMode == false`): `.mono.png` opaque grayscale (alpha composited over `#FFFFFF`,
 *   Rec. 601 + Carta 1300 S-curve), decoded back as `RGB_565`.
 * - Non-E-Ink (`colorMode == true`): `.color_icon.png` lossless PNG preserving RGB + original alpha,
 *   decoded back as `ARGB_8888`.
 */
object FaviconImageTranscoder {
    const val MAX_FAVICON_DOWNLOAD_BYTES = 256 * 1024
    const val MAX_FAVICON_SOURCE_PX = IcoDecoder.MAX_FAVICON_SOURCE_PX
    const val FAVICON_TARGET_SIZE_PX = IcoDecoder.DEFAULT_TARGET_SIZE_PX
    const val EINK_FAVICON_SUFFIX = ".mono.png"
    const val COLOR_FAVICON_SUFFIX = ".color_icon.png"

    private const val MIN_OPAQUE_ALPHA = 128
    private const val MIN_TRANSPARENT_FRACTION_FOR_DARK_PLATE = 0.10f
    private const val MAX_MEAN_LUMA_FOR_DARK_PLATE = 72f
    private const val BRIGHT_PIXEL_LUMA_THRESHOLD = 150
    private const val VIVID_PIXEL_MAX_RGB_THRESHOLD = 110
    private const val VIVID_PIXEL_CHROMA_THRESHOLD = 60
    private const val MAX_BRIGHT_OR_VIVID_FRACTION_FOR_DARK_PLATE = 0.05f

    val DEFAULT_BITMAP_DECODER: (ByteArray, Boolean) -> Bitmap? = ::decodeCachedFavicon

    internal val isAndroidBitmapRuntimeAvailable: Boolean by lazy {
        runCatching {
            val probe: Bitmap? = Bitmap.createBitmap(1, 1, Bitmap.Config.ARGB_8888)
            val ok = probe != null
            probe?.recycle()
            ok
        }.getOrDefault(false)
    }

    fun isLikelySupportedPayload(bytes: ByteArray): Boolean {
        if (bytes.isEmpty() || bytes.size > MAX_FAVICON_DOWNLOAD_BYTES) return false
        if (IcoDecoder.isXmlOrTextMarkupPrefix(bytes)) return false
        if (hasSupportedRasterHeader(bytes)) return true
        if (IcoDecoder.isIcoContainer(bytes)) {
            return IcoDecoder.decodeBestFrame(bytes, FAVICON_TARGET_SIZE_PX) != null
        }
        return false
    }

    fun transcodeToFaviconPng(
        rawBytes: ByteArray,
        colorMode: Boolean,
    ): ByteArray? {
        if (rawBytes.isEmpty() || rawBytes.size > MAX_FAVICON_DOWNLOAD_BYTES) return null
        if (IcoDecoder.isXmlOrTextMarkupPrefix(rawBytes)) return null

        if (IcoDecoder.isIcoContainer(rawBytes)) {
            val frame = IcoDecoder.decodeBestFrame(rawBytes, FAVICON_TARGET_SIZE_PX) ?: return null
            if (!isAndroidBitmapRuntimeAvailable) {
                return when (frame) {
                    is IcoDecodedFrame.EncodedPng -> frame.pngBytes
                    is IcoDecodedFrame.ArgbPixels -> rawBytes
                }
            }
            return when (frame) {
                is IcoDecodedFrame.EncodedPng -> transcodeRasterBytesToFaviconPng(frame.pngBytes, colorMode)
                is IcoDecodedFrame.ArgbPixels -> transcodeArgbPixelsToFaviconPng(frame, colorMode)
            }
        }

        if (!hasSupportedRasterHeader(rawBytes)) return null
        if (!isAndroidBitmapRuntimeAvailable) return rawBytes
        return transcodeRasterBytesToFaviconPng(rawBytes, colorMode)
    }

    private fun hasSupportedRasterHeader(bytes: ByteArray): Boolean {
        ImageHeaderSniffer.sniffBytes(bytes)?.let { (w, h) ->
            return w in 1..MAX_FAVICON_SOURCE_PX && h in 1..MAX_FAVICON_SOURCE_PX
        }
        if (hasBmpMagic(bytes)) {
            val dims = sniffBmpDimensions(bytes) ?: return false
            return dims.first in 1..MAX_FAVICON_SOURCE_PX && dims.second in 1..MAX_FAVICON_SOURCE_PX
        }
        return false
    }

    fun decodeCachedFavicon(
        bytes: ByteArray,
        colorMode: Boolean,
    ): Bitmap? {
        if (bytes.isEmpty() || !isAndroidBitmapRuntimeAvailable) return null
        if (!colorMode) {
            return MonochromeLuminanceConverter.decodeSampledRgb565(
                bytes = bytes,
                maxWidthPx = FAVICON_TARGET_SIZE_PX,
                maxHeightPx = FAVICON_TARGET_SIZE_PX,
            )
        }
        val boundsOpts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, boundsOpts)
        if (boundsOpts.outWidth <= 0 || boundsOpts.outHeight <= 0) return null
        val sampleSize = MonochromeLuminanceConverter.computePowerOfTwoSampleSize(
            outWidth = boundsOpts.outWidth,
            outHeight = boundsOpts.outHeight,
            maxWidthPx = FAVICON_TARGET_SIZE_PX,
            maxHeightPx = FAVICON_TARGET_SIZE_PX,
        )
        val decodeOpts = BitmapFactory.Options().apply {
            inSampleSize = sampleSize
            inPreferredConfig = Bitmap.Config.ARGB_8888
        }
        return BitmapFactory.decodeByteArray(bytes, 0, bytes.size, decodeOpts)
    }

    fun scaleArgbPixels(
        src: IntArray,
        srcW: Int,
        srcH: Int,
        maxDim: Int = FAVICON_TARGET_SIZE_PX,
    ): Triple<Int, Int, IntArray> {
        require(srcW > 0 && srcH > 0 && maxDim > 0) { "Invalid dimensions: ${srcW}x$srcH -> $maxDim" }
        require(src.size >= srcW * srcH) { "Pixel buffer too small (${src.size} < ${srcW * srcH})" }
        if (srcW <= maxDim && srcH <= maxDim) {
            return Triple(srcW, srcH, src)
        }
        val (dstW, dstH) = computeScaledDimensions(srcW, srcH, maxDim)
        val dst = IntArray(dstW * dstH)

        for (dy in 0 until dstH) {
            val sy = ((dy + 0.5f) * srcH.toFloat() / dstH.toFloat() - 0.5f)
                .coerceIn(0f, (srcH - 1).toFloat())
            val y0 = sy.toInt()
            val y1 = (y0 + 1).coerceAtMost(srcH - 1)
            val fy = sy - y0
            val invFy = 1f - fy

            for (dx in 0 until dstW) {
                val sx = ((dx + 0.5f) * srcW.toFloat() / dstW.toFloat() - 0.5f)
                    .coerceIn(0f, (srcW - 1).toFloat())
                val x0 = sx.toInt()
                val x1 = (x0 + 1).coerceAtMost(srcW - 1)
                val fx = sx - x0
                val invFx = 1f - fx

                val w00 = invFx * invFy
                val w10 = fx * invFy
                val w01 = invFx * fy
                val w11 = fx * fy

                val p00 = src[y0 * srcW + x0]
                val p10 = src[y0 * srcW + x1]
                val p01 = src[y1 * srcW + x0]
                val p11 = src[y1 * srcW + x1]

                val a00 = (p00 ushr 24) and 0xFF
                val a10 = (p10 ushr 24) and 0xFF
                val a01 = (p01 ushr 24) and 0xFF
                val a11 = (p11 ushr 24) and 0xFF

                val aAcc = w00 * a00 + w10 * a10 + w01 * a01 + w11 * a11
                val outA = aAcc.roundToInt().coerceIn(0, 255)
                if (outA == 0) {
                    dst[dy * dstW + dx] = 0
                } else {
                    val rPremul = w00 * ((p00 ushr 16) and 0xFF) * a00 +
                        w10 * ((p10 ushr 16) and 0xFF) * a10 +
                        w01 * ((p01 ushr 16) and 0xFF) * a01 +
                        w11 * ((p11 ushr 16) and 0xFF) * a11
                    val gPremul = w00 * ((p00 ushr 8) and 0xFF) * a00 +
                        w10 * ((p10 ushr 8) and 0xFF) * a10 +
                        w01 * ((p01 ushr 8) and 0xFF) * a01 +
                        w11 * ((p11 ushr 8) and 0xFF) * a11
                    val bPremul = w00 * (p00 and 0xFF) * a00 +
                        w10 * (p10 and 0xFF) * a10 +
                        w01 * (p01 and 0xFF) * a01 +
                        w11 * (p11 and 0xFF) * a11
                    val outR = (rPremul / aAcc).roundToInt().coerceIn(0, 255)
                    val outG = (gPremul / aAcc).roundToInt().coerceIn(0, 255)
                    val outB = (bPremul / aAcc).roundToInt().coerceIn(0, 255)
                    dst[dy * dstW + dx] = (outA shl 24) or (outR shl 16) or (outG shl 8) or outB
                }
            }
        }
        return Triple(dstW, dstH, dst)
    }

    fun convertArgbToMonochrome(argb: IntArray): IntArray =
        IntArray(argb.size) { i -> MonochromeLuminanceConverter.argbToMonochromeArgb(argb[i]) }

    /**
     * Detects transparent dark-ink monochrome silhouettes (e.g. black letterforms or marks on a
     * transparent background) that disappear against dark surfaces and benefit from a light plate.
     */
    fun needsLightPlateOnDark(bitmap: Bitmap): Boolean {
        if (!isAndroidBitmapRuntimeAvailable ||
            bitmap.width <= 0 ||
            bitmap.height <= 0 ||
            bitmap.config == Bitmap.Config.RGB_565 ||
            !bitmap.hasAlpha()
        ) {
            return false
        }
        val w = bitmap.width
        val h = bitmap.height
        val pixels = runCatching {
            val buf = IntArray(w * h)
            bitmap.getPixels(buf, 0, w, 0, 0, w, h)
            buf
        }.getOrNull() ?: return false
        return needsLightPlateOnDark(pixels)
    }

    fun needsLightPlateOnDark(argbPixels: IntArray): Boolean {
        if (argbPixels.isEmpty()) return false
        var transparentCount = 0
        var visibleCount = 0
        var lumaSum = 0L
        var brightOrVividCount = 0

        for (argb in argbPixels) {
            val a = (argb ushr 24) and 0xFF
            if (a < MIN_OPAQUE_ALPHA) {
                transparentCount++
            } else {
                visibleCount++
                val r = (argb ushr 16) and 0xFF
                val g = (argb ushr 8) and 0xFF
                val b = argb and 0xFF
                val luma = (299 * r + 587 * g + 114 * b + 500) / 1000
                val maxRgb = maxOf(r, maxOf(g, b))
                val minRgb = minOf(r, minOf(g, b))
                lumaSum += luma
                if (luma >= BRIGHT_PIXEL_LUMA_THRESHOLD ||
                    (maxRgb >= VIVID_PIXEL_MAX_RGB_THRESHOLD && (maxRgb - minRgb) >= VIVID_PIXEL_CHROMA_THRESHOLD)
                ) {
                    brightOrVividCount++
                }
            }
        }

        if (visibleCount <= 0) return false
        val transparentFraction = transparentCount.toFloat() / argbPixels.size.toFloat()
        if (transparentFraction < MIN_TRANSPARENT_FRACTION_FOR_DARK_PLATE) return false
        val meanLuma = lumaSum.toFloat() / visibleCount.toFloat()
        if (meanLuma >= MAX_MEAN_LUMA_FOR_DARK_PLATE) return false
        val brightOrVividFraction = brightOrVividCount.toFloat() / visibleCount.toFloat()
        return brightOrVividFraction < MAX_BRIGHT_OR_VIVID_FRACTION_FOR_DARK_PLATE
    }

    private fun transcodeArgbPixelsToFaviconPng(
        frame: IcoDecodedFrame.ArgbPixels,
        colorMode: Boolean,
    ): ByteArray? {
        if (frame.width !in 1..MAX_FAVICON_SOURCE_PX || frame.height !in 1..MAX_FAVICON_SOURCE_PX) {
            return null
        }
        val (w, h, scaled) = scaleArgbPixels(
            src = frame.argb,
            srcW = frame.width,
            srcH = frame.height,
            maxDim = FAVICON_TARGET_SIZE_PX,
        )
        val pixels = if (colorMode) scaled else convertArgbToMonochrome(scaled)
        val bitmap = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888) ?: return null
        return try {
            bitmap.setPixels(pixels, 0, w, 0, 0, w, h)
            if (!colorMode) {
                bitmap.setHasAlpha(false)
            }
            val out = ByteArrayOutputStream()
            if (!bitmap.compress(Bitmap.CompressFormat.PNG, 100, out)) return null
            out.toByteArray()
        } finally {
            bitmap.recycle()
        }
    }

    private fun transcodeRasterBytesToFaviconPng(
        rasterBytes: ByteArray,
        colorMode: Boolean,
    ): ByteArray? {
        if (rasterBytes.isEmpty() || rasterBytes.size > MAX_FAVICON_DOWNLOAD_BYTES) return null
        val headerDims = ImageHeaderSniffer.sniffBytes(rasterBytes)
            ?: if (hasBmpMagic(rasterBytes)) sniffBmpDimensions(rasterBytes) else null
        if (headerDims != null) {
            if (headerDims.first !in 1..MAX_FAVICON_SOURCE_PX ||
                headerDims.second !in 1..MAX_FAVICON_SOURCE_PX
            ) {
                return null
            }
        }

        val boundsOpts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(rasterBytes, 0, rasterBytes.size, boundsOpts)
        if (boundsOpts.outWidth !in 1..MAX_FAVICON_SOURCE_PX ||
            boundsOpts.outHeight !in 1..MAX_FAVICON_SOURCE_PX
        ) {
            return null
        }

        val decoded = decodeSoftwareBitmapWithImageDecoder(rasterBytes)
            ?: decodeWithBitmapFactory(rasterBytes, boundsOpts.outWidth, boundsOpts.outHeight)
            ?: return null

        if (decoded.width <= 0 || decoded.height <= 0) {
            decoded.recycle()
            return null
        }

        val scaled = if (decoded.width > FAVICON_TARGET_SIZE_PX || decoded.height > FAVICON_TARGET_SIZE_PX) {
            val (targetW, targetH) = computeScaledDimensions(
                srcWidth = decoded.width,
                srcHeight = decoded.height,
                maxDim = FAVICON_TARGET_SIZE_PX,
            )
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
            if (!colorMode) {
                val w = working.width
                val h = working.height
                val rowPixels = IntArray(w)
                for (y in 0 until h) {
                    working.getPixels(rowPixels, 0, w, 0, y, w, 1)
                    MonochromeLuminanceConverter.convertPixelsInPlace(rowPixels)
                    working.setPixels(rowPixels, 0, w, 0, y, w, 1)
                }
                working.setHasAlpha(false)
            }
            val out = ByteArrayOutputStream()
            if (!working.compress(Bitmap.CompressFormat.PNG, 100, out)) return null
            out.toByteArray()
        } finally {
            working.recycle()
        }
    }

    private fun decodeWithBitmapFactory(
        rasterBytes: ByteArray,
        outWidth: Int,
        outHeight: Int,
    ): Bitmap? {
        val sampleSize = MonochromeLuminanceConverter.computePowerOfTwoSampleSize(
            outWidth = outWidth,
            outHeight = outHeight,
            maxWidthPx = FAVICON_TARGET_SIZE_PX,
            maxHeightPx = FAVICON_TARGET_SIZE_PX,
        )
        val decodeOpts = BitmapFactory.Options().apply {
            inSampleSize = sampleSize
            inPreferredConfig = Bitmap.Config.ARGB_8888
            inMutable = true
        }
        return BitmapFactory.decodeByteArray(rasterBytes, 0, rasterBytes.size, decodeOpts)
    }

    private fun decodeSoftwareBitmapWithImageDecoder(encodedImage: ByteArray): Bitmap? = runCatching {
        val source = ImageDecoder.createSource(ByteBuffer.wrap(encodedImage))
        ImageDecoder.decodeBitmap(source) { decoder, info, _ ->
            val srcW = info.size.width
            val srcH = info.size.height
            require(srcW in 1..MAX_FAVICON_SOURCE_PX && srcH in 1..MAX_FAVICON_SOURCE_PX) {
                "Source favicon exceeds max dimensions: ${srcW}x$srcH"
            }
            decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
            decoder.isMutableRequired = true
            if (srcW > FAVICON_TARGET_SIZE_PX || srcH > FAVICON_TARGET_SIZE_PX) {
                val (targetW, targetH) = computeScaledDimensions(
                    srcWidth = srcW,
                    srcHeight = srcH,
                    maxDim = FAVICON_TARGET_SIZE_PX,
                )
                decoder.setTargetSize(targetW, targetH)
            }
        }
    }.getOrNull()

    private fun computeScaledDimensions(
        srcWidth: Int,
        srcHeight: Int,
        maxDim: Int,
    ): Pair<Int, Int> {
        val scale = minOf(maxDim.toFloat() / srcWidth.toFloat(), maxDim.toFloat() / srcHeight.toFloat())
        val dstW = (srcWidth * scale).roundToInt().coerceIn(1, maxDim)
        val dstH = (srcHeight * scale).roundToInt().coerceIn(1, maxDim)
        return dstW to dstH
    }

    private fun hasBmpMagic(bytes: ByteArray): Boolean =
        bytes.size >= 26 &&
            bytes[0] == 'B'.code.toByte() &&
            bytes[1] == 'M'.code.toByte()

    internal fun sniffBmpDimensions(bytes: ByteArray): Pair<Int, Int>? {
        if (!hasBmpMagic(bytes)) return null
        val dibSize = IcoDecoder.readInt32LE(bytes, 14)
        return when {
            dibSize == 12 -> {
                val w = IcoDecoder.readUInt16LE(bytes, 18)
                val h = IcoDecoder.readUInt16LE(bytes, 20)
                if (w > 0 && h > 0) w to h else null
            }
            dibSize >= 40 -> {
                val w = IcoDecoder.readInt32LE(bytes, 18)
                val hRaw = IcoDecoder.readInt32LE(bytes, 22)
                if (w <= 0 || hRaw == 0 || hRaw == Int.MIN_VALUE) return null
                val h = abs(hRaw)
                w to h
            }
            else -> null
        }
    }
}
