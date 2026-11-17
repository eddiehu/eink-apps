package com.epod.podcasts.data

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.util.LruCache
import com.epod.podcasts.api.PocketCastsApi
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import kotlin.math.roundToInt
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/**
 * Pure-Kotlin luminance + S-curve contrast converter tuned for 16-level E Ink Carta 1300 panels.
 *
 * Invariant: Podcast artwork is NEVER photo-inverted in Night Mode (only the UI chrome flips).
 */
object MonochromeLuminanceConverter {

    private val sCurveLut: IntArray = IntArray(256) { v ->
        val x = v / 255.0
        // Smooth S-curve (`3x^2 - 2x^3`) blended 35% with linear `x` to separate midtones on 16-gray E-Ink
        // without crushing shadow detail or blowing out white podcast logos.
        val smoothStep = x * x * (3.0 - 2.0 * x)
        val boosted = 0.65 * x + 0.35 * smoothStep
        (boosted * 255.0).roundToInt().coerceIn(0, 255)
    }

    fun rgbToCarta1300Gray(r: Int, g: Int, b: Int): Int {
        // Rec. 601 luma: 0.299 R + 0.587 G + 0.114 B (integer fixed-point: 299 + 587 + 114 = 1000)
        val luma = ((299 * (r and 0xFF) + 587 * (g and 0xFF) + 114 * (b and 0xFF) + 500) / 1000)
            .coerceIn(0, 255)
        return sCurveLut[luma]
    }

    fun argbToMonochromeArgb(argb: Int): Int {
        val alpha = argb ushr 24
        val r = (argb shr 16) and 0xFF
        val g = (argb shr 8) and 0xFF
        val b = argb and 0xFF
        val gray = rgbToCarta1300Gray(r, g, b)
        return (alpha shl 24) or (gray shl 16) or (gray shl 8) or gray
    }

    fun convertPixelsInPlace(pixels: IntArray) {
        for (i in pixels.indices) {
            pixels[i] = argbToMonochromeArgb(pixels[i])
        }
    }
}

class MonochromeArtworkRepository(
    private val artworkDir: File,
    private val api: PocketCastsApi,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
) {
    private val fetchMutex = Mutex()
    private val memoryPngCache = object : LruCache<String, ByteArray>(4 * 1024 * 1024) {
        override fun sizeOf(key: String, value: ByteArray): Int = value.size.coerceAtLeast(1)
    }

    init {
        artworkDir.mkdirs()
    }

    suspend fun getArtworkPngBytes(
        podcastUuid: String,
        fallbackUrl: String? = null,
    ): ByteArray? = withContext(ioDispatcher) {
        if (podcastUuid.isBlank()) return@withContext null

        memoryPngCache.get(podcastUuid)?.let { return@withContext it }

        val cachedFile = cachedFileFor(podcastUuid)
        if (cachedFile.exists() && cachedFile.length() > 0L) {
            val diskBytes = runCatching { cachedFile.readBytes() }.getOrNull()
            if (diskBytes != null && diskBytes.isNotEmpty()) {
                memoryPngCache.put(podcastUuid, diskBytes)
                return@withContext diskBytes
            }
        }

        fetchMutex.withLock {
            memoryPngCache.get(podcastUuid)?.let { return@withLock it }
            if (cachedFile.exists() && cachedFile.length() > 0L) {
                val diskBytes = runCatching { cachedFile.readBytes() }.getOrNull()
                if (diskBytes != null && diskBytes.isNotEmpty()) {
                    memoryPngCache.put(podcastUuid, diskBytes)
                    return@withLock diskBytes
                }
            }

            val urls = buildList {
                add(api.podcastArtworkUrl(podcastUuid, size = 480))
                if (!fallbackUrl.isNullOrBlank()) add(fallbackUrl)
                add(api.podcastArtworkUrl(podcastUuid, size = 200))
            }.distinct()

            for (url in urls) {
                val rawBytes = runCatching { api.fetchRawBytes(url) }.getOrNull()
                if (rawBytes != null && rawBytes.isNotEmpty()) {
                    val grayscalePng = decodeAndConvertToMonochromePng(rawBytes)
                    if (grayscalePng != null && grayscalePng.isNotEmpty()) {
                        writeAtomically(cachedFile, grayscalePng)
                        memoryPngCache.put(podcastUuid, grayscalePng)
                        return@withLock grayscalePng
                    }
                }
            }
            null
        }
    }

    suspend fun getArtworkBitmap(
        podcastUuid: String,
        fallbackUrl: String? = null,
    ): Bitmap? = withContext(ioDispatcher) {
        val pngBytes = getArtworkPngBytes(podcastUuid, fallbackUrl) ?: return@withContext null
        BitmapFactory.decodeByteArray(pngBytes, 0, pngBytes.size)
    }

    suspend fun clearCache() = withContext(ioDispatcher) {
        memoryPngCache.evictAll()
        artworkDir.listFiles()?.forEach { it.delete() }
        Unit
    }

    fun cachedFileFor(podcastUuid: String): File = File(artworkDir, "$podcastUuid.png")

    private fun decodeAndConvertToMonochromePng(encodedImage: ByteArray): ByteArray? {
        val boundsOpts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(encodedImage, 0, encodedImage.size, boundsOpts)
        if (boundsOpts.outWidth <= 0 || boundsOpts.outHeight <= 0) return null

        var sampleSize = 1
        while ((boundsOpts.outWidth / sampleSize) > MAX_ARTWORK_DIMENSION_PX ||
            (boundsOpts.outHeight / sampleSize) > MAX_ARTWORK_DIMENSION_PX
        ) {
            sampleSize *= 2
        }

        val decodeOpts = BitmapFactory.Options().apply {
            inSampleSize = sampleSize
            inPreferredConfig = Bitmap.Config.ARGB_8888
        }
        val sourceBitmap = BitmapFactory.decodeByteArray(encodedImage, 0, encodedImage.size, decodeOpts)
            ?: return null

        val width = sourceBitmap.width
        val height = sourceBitmap.height
        val pixels = IntArray(width * height)
        sourceBitmap.getPixels(pixels, 0, width, 0, 0, width, height)
        sourceBitmap.recycle()

        MonochromeLuminanceConverter.convertPixelsInPlace(pixels)

        val grayBitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        grayBitmap.setPixels(pixels, 0, width, 0, 0, width, height)

        val out = ByteArrayOutputStream()
        grayBitmap.compress(Bitmap.CompressFormat.PNG, 100, out)
        grayBitmap.recycle()
        return out.toByteArray()
    }

    private fun writeAtomically(dest: File, bytes: ByteArray) {
        artworkDir.mkdirs()
        val temp = File(artworkDir, "${dest.name}.tmp")
        FileOutputStream(temp).use { fos ->
            fos.write(bytes)
            fos.flush()
            runCatching { fos.fd.sync() }
        }
        if (dest.exists()) dest.delete()
        if (!temp.renameTo(dest)) {
            temp.copyTo(dest, overwrite = true)
            temp.delete()
        }
    }

    companion object {
        const val MAX_ARTWORK_DIMENSION_PX = 512
    }
}
