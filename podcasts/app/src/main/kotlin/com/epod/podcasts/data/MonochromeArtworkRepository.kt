package com.epod.podcasts.data

import android.graphics.Bitmap
import android.graphics.BitmapFactory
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
        // Composite semi-transparent/transparent pixels over white (255) before luma conversion
        // so transparent podcast logos render cleanly over white and output opaque pixels for RGB_565 decoding.
        val a = argb ushr 24
        val rawR = (argb shr 16) and 0xFF
        val rawG = (argb shr 8) and 0xFF
        val rawB = argb and 0xFF
        val invA = 255 - a
        val r = ((rawR * a) + 255 * invA + 127) / 255
        val g = ((rawG * a) + 255 * invA + 127) / 255
        val b = ((rawB * a) + 255 * invA + 127) / 255
        val gray = rgbToCarta1300Gray(r, g, b)
        return (0xFF shl 24) or (gray shl 16) or (gray shl 8) or gray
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
    private val imageTranscoder: (ByteArray) -> ByteArray? = ::decodeAndConvertToMonochromePng,
    private val bitmapDecoder: (ByteArray) -> Bitmap? = { bytes ->
        val opts = BitmapFactory.Options().apply {
            inPreferredConfig = Bitmap.Config.RGB_565
        }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts)
    },
) {
    private val fetchMutex = Mutex()
    private val memoryPngCache = BoundedMemoryCache<String, ByteArray>(maxBytes = 2 * 1024 * 1024) { bytes ->
        bytes.size.coerceAtLeast(1)
    }
    private val memoryBitmapCache = BoundedMemoryCache<String, Bitmap>(maxBytes = 4 * 1024 * 1024) { bmp ->
        runCatching { bmp.allocationByteCount }.getOrDefault(0).coerceAtLeast(1)
    }

    init {
        artworkDir.mkdirs()
    }

    /**
     * Non-blocking synchronous RAM cache lookup for immediate playback/UI switching without IO dispatch.
     */
    fun getCachedPngBytesOrNull(podcastUuid: String): ByteArray? {
        if (podcastUuid.isBlank()) return null
        return memoryPngCache.get(podcastUuid)
    }

    /**
     * Pure RAM-only `O(1)` bitmap cache lookup safe to call synchronously on `Dispatchers.Main`
     * (zero disk I/O and zero `BitmapFactory` decoding).
     */
    fun peekCachedBitmapOrNull(podcastUuid: String): Bitmap? {
        if (podcastUuid.isBlank()) return null
        return memoryBitmapCache.get(podcastUuid)
    }

    /**
     * Non-blocking synchronous RAM bitmap lookup so switching episodes of cached podcasts never flashes null.
     */
    fun getCachedBitmapOrNull(podcastUuid: String): Bitmap? {
        if (podcastUuid.isBlank()) return null
        memoryBitmapCache.get(podcastUuid)?.let { return it }
        val pngBytes = memoryPngCache.get(podcastUuid) ?: return null
        val decoded = bitmapDecoder(pngBytes) ?: return null
        memoryBitmapCache.put(podcastUuid, decoded)
        return decoded
    }

    /**
     * Pre-loads an already disk-cached podcast cover into RAM during background startup warmup
     * (zero network calls) so frame 1 of NowPlayingScreen renders the cover art without a monogram flash.
     */
    fun warmDiskCachedBitmapIfPresent(podcastUuid: String): Bitmap? {
        if (podcastUuid.isBlank()) return null
        getCachedBitmapOrNull(podcastUuid)?.let { return it }
        val cachedFile = cachedFileFor(podcastUuid)
        if (!cachedFile.exists() || cachedFile.length() <= 0L) return null
        val diskBytes = runCatching { cachedFile.readBytes() }.getOrNull() ?: return null
        if (diskBytes.isEmpty()) return null
        memoryPngCache.put(podcastUuid, diskBytes)
        val decoded = bitmapDecoder(diskBytes) ?: return null
        memoryBitmapCache.put(podcastUuid, decoded)
        return decoded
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
                add(api.podcastArtworkUrl(podcastUuid, size = 960))
                add(api.podcastArtworkUrl(podcastUuid, size = 480))
                if (!fallbackUrl.isNullOrBlank()) add(fallbackUrl)
                add(api.podcastArtworkUrl(podcastUuid, size = 200))
            }.distinct()

            for (url in urls) {
                val rawBytes = runCatching { api.fetchRawBytes(url) }.getOrNull()
                if (rawBytes != null && rawBytes.isNotEmpty()) {
                    val grayscalePng = imageTranscoder(rawBytes)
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
        if (podcastUuid.isBlank()) return@withContext null
        memoryBitmapCache.get(podcastUuid)?.let { return@withContext it }
        val pngBytes = getArtworkPngBytes(podcastUuid, fallbackUrl) ?: return@withContext null
        val decoded = bitmapDecoder(pngBytes) ?: return@withContext null
        memoryBitmapCache.put(podcastUuid, decoded)
        decoded
    }

    suspend fun pruneOrphanedArtwork(activePodcastUuids: Set<String>) = withContext(ioDispatcher) {
        fetchMutex.withLock {
            memoryPngCache.retainKeys(activePodcastUuids)
            memoryBitmapCache.retainKeys(activePodcastUuids)
            val allowedStems = activePodcastUuids.mapTo(mutableSetOf()) { SafeKey.toSafeFileStem(it) }
            val files = artworkDir.listFiles() ?: return@withLock
            for (file in files) {
                val name = file.name
                val stem = if (name.endsWith(PNG_SUFFIX)) name.removeSuffix(PNG_SUFFIX) else null
                if (stem == null || stem !in allowedStems) {
                    file.delete()
                }
            }
        }
    }

    suspend fun clearCache() = withContext(ioDispatcher) {
        fetchMutex.withLock {
            memoryPngCache.clear()
            memoryBitmapCache.clear()
            artworkDir.listFiles()?.forEach { it.delete() }
        }
        Unit
    }

    fun cachedFileFor(podcastUuid: String): File =
        SafeKey.resolveChildFile(artworkDir, podcastUuid, PNG_SUFFIX)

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
        const val MAX_ARTWORK_DIMENSION_PX = 960
        private const val PNG_SUFFIX = ".v2.png"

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
                inMutable = true
            }
            val decodedBitmap = BitmapFactory.decodeByteArray(encodedImage, 0, encodedImage.size, decodeOpts)
                ?: return null

            val workingBitmap = if (decodedBitmap.isMutable && decodedBitmap.config == Bitmap.Config.ARGB_8888) {
                decodedBitmap
            } else {
                val copy = decodedBitmap.copy(Bitmap.Config.ARGB_8888, true)
                decodedBitmap.recycle()
                copy ?: return null
            }

            return try {
                val width = workingBitmap.width
                val height = workingBitmap.height
                val rowPixels = IntArray(width)
                for (y in 0 until height) {
                    workingBitmap.getPixels(rowPixels, 0, width, 0, y, width, 1)
                    MonochromeLuminanceConverter.convertPixelsInPlace(rowPixels)
                    workingBitmap.setPixels(rowPixels, 0, width, 0, y, width, 1)
                }

                val out = ByteArrayOutputStream()
                workingBitmap.compress(Bitmap.CompressFormat.PNG, 100, out)
                out.toByteArray()
            } finally {
                workingBitmap.recycle()
            }
        }
    }
}

private class BoundedMemoryCache<K, V>(
    private val maxBytes: Int,
    private val sizeOf: (V) -> Int,
) {
    private val map = LinkedHashMap<K, V>(16, 0.75f, true)
    private var currentBytes = 0

    @Synchronized
    fun get(key: K): V? = map[key]

    @Synchronized
    fun put(key: K, value: V) {
        val addedSize = sizeOf(value).coerceAtLeast(1)
        if (addedSize > maxBytes) return
        map.remove(key)?.let { prev ->
            currentBytes -= sizeOf(prev).coerceAtLeast(1)
        }
        map[key] = value
        currentBytes += addedSize
        val iter = map.entries.iterator()
        while (currentBytes > maxBytes && iter.hasNext()) {
            val evicted = iter.next()
            currentBytes -= sizeOf(evicted.value).coerceAtLeast(1)
            iter.remove()
        }
    }

    @Synchronized
    fun retainKeys(allowed: Set<K>) {
        val iter = map.entries.iterator()
        while (iter.hasNext()) {
            val entry = iter.next()
            if (entry.key !in allowed) {
                currentBytes -= sizeOf(entry.value).coerceAtLeast(1)
                iter.remove()
            }
        }
    }

    @Synchronized
    fun clear() {
        map.clear()
        currentBytes = 0
    }
}
