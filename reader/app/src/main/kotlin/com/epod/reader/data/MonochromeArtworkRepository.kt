package com.epod.reader.data

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import com.epod.reader.api.ReaderApi
import com.epod.reader.engine.ImageHeaderSniffer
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
 * Pure-Kotlin Rec. 601 luminance + 16-level E Ink Carta 1300 S-curve converter.
 *
 * Invariant: Book covers and inline images are NEVER photo-inverted in Night Mode.
 */
object MonochromeLuminanceConverter {

    private val sCurveLut: IntArray = IntArray(256) { v ->
        val x = v / 255.0
        val smoothStep = x * x * (3.0 - 2.0 * x)
        val boosted = 0.65 * x + 0.35 * smoothStep
        (boosted * 255.0).roundToInt().coerceIn(0, 255)
    }

    fun rgbToCarta1300Gray(r: Int, g: Int, b: Int): Int {
        val luma = ((299 * (r and 0xFF) + 587 * (g and 0xFF) + 114 * (b and 0xFF) + 500) / 1000)
            .coerceIn(0, 255)
        return sCurveLut[luma]
    }

    fun argbToMonochromeArgb(argb: Int): Int {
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
    private val coversDir: File,
    private val readerApi: ReaderApi,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val imageTranscoder: (ByteArray, Int, Int) -> ByteArray? = ::decodeAndConvertToMonochromePng,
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
        coversDir.mkdirs()
    }

    fun peekCachedBitmapOrNull(cacheKey: String): Bitmap? {
        if (cacheKey.isBlank()) return null
        return memoryBitmapCache.get(cacheKey)
    }

    fun getCachedBitmapOrNull(cacheKey: String): Bitmap? {
        if (cacheKey.isBlank()) return null
        memoryBitmapCache.get(cacheKey)?.let { return it }
        val pngBytes = memoryPngCache.get(cacheKey) ?: return null
        val decoded = bitmapDecoder(pngBytes) ?: return null
        memoryBitmapCache.put(cacheKey, decoded)
        return decoded
    }

    fun warmDiskCachedBitmapIfPresent(cacheKey: String): Bitmap? {
        if (cacheKey.isBlank()) return null
        getCachedBitmapOrNull(cacheKey)?.let { return it }
        val cachedFile = cachedCoverFileFor(cacheKey)
        if (!cachedFile.exists() || cachedFile.length() <= 0L) return null
        val diskBytes = runCatching { cachedFile.readBytes() }.getOrNull() ?: return null
        if (diskBytes.isEmpty()) return null
        memoryPngCache.put(cacheKey, diskBytes)
        val decoded = bitmapDecoder(diskBytes) ?: return null
        memoryBitmapCache.put(cacheKey, decoded)
        return decoded
    }

    suspend fun decodeLocalFileBitmap(filePath: String): Bitmap? = withContext(ioDispatcher) {
        if (filePath.isBlank()) return@withContext null
        val key = "file:$filePath"
        memoryBitmapCache.get(key)?.let { return@withContext it }
        val file = File(filePath)
        if (!file.exists() || file.length() <= 0L) return@withContext null
        val bytes = runCatching { file.readBytes() }.getOrNull() ?: return@withContext null
        val decoded = bitmapDecoder(bytes) ?: return@withContext null
        memoryBitmapCache.put(key, decoded)
        decoded
    }

    suspend fun getOrFetchCoverFile(
        cacheKey: String,
        remoteUrl: String?,
        localSourceFile: File? = null,
    ): File? = withContext(ioDispatcher) {
        if (cacheKey.isBlank()) return@withContext null
        val cachedFile = cachedCoverFileFor(cacheKey)
        if (cachedFile.exists() && cachedFile.length() > 0L) {
            return@withContext cachedFile
        }

        fetchMutex.withLock {
            if (cachedFile.exists() && cachedFile.length() > 0L) {
                return@withLock cachedFile
            }

            if (localSourceFile != null && localSourceFile.exists() && localSourceFile.length() > 0L) {
                val raw = runCatching { localSourceFile.readBytes() }.getOrNull()
                if (raw != null && raw.isNotEmpty()) {
                    val mono = imageTranscoder(raw, MAX_COVER_WIDTH_PX, MAX_COVER_HEIGHT_PX)
                    if (mono != null && mono.isNotEmpty()) {
                        writeAtomically(cachedFile, mono)
                        memoryPngCache.put(cacheKey, mono)
                        return@withLock cachedFile
                    }
                }
            }

            if (!remoteUrl.isNullOrBlank()) {
                val raw = runCatching { readerApi.fetchRawBytes(remoteUrl, MAX_IMAGE_DOWNLOAD_BYTES) }.getOrNull()
                if (raw != null && raw.isNotEmpty()) {
                    val mono = imageTranscoder(raw, MAX_COVER_WIDTH_PX, MAX_COVER_HEIGHT_PX)
                    if (mono != null && mono.isNotEmpty()) {
                        writeAtomically(cachedFile, mono)
                        memoryPngCache.put(cacheKey, mono)
                        return@withLock cachedFile
                    }
                }
            }
            null
        }
    }

    suspend fun getCoverBitmap(
        cacheKey: String,
        remoteUrl: String?,
        localCoverPath: String? = null,
    ): Bitmap? = withContext(ioDispatcher) {
        if (cacheKey.isBlank()) return@withContext null
        memoryBitmapCache.get(cacheKey)?.let { return@withContext it }

        val localFile = localCoverPath?.let(::File)?.takeIf { it.exists() && it.length() > 0L }
        val resolvedFile = getOrFetchCoverFile(cacheKey, remoteUrl, localFile) ?: localFile ?: return@withContext null
        val bytes = memoryPngCache.get(cacheKey) ?: runCatching { resolvedFile.readBytes() }.getOrNull()
            ?: return@withContext null
        memoryPngCache.put(cacheKey, bytes)
        val bmp = bitmapDecoder(bytes) ?: return@withContext null
        memoryBitmapCache.put(cacheKey, bmp)
        bmp
    }

    fun transcodeBytesToMonochromeFile(
        rawBytes: ByteArray,
        destFile: File,
        maxWidthPx: Int = MAX_INLINE_WIDTH_PX,
        maxHeightPx: Int = MAX_INLINE_HEIGHT_PX,
    ): File? {
        if (rawBytes.isEmpty()) return null
        val transcoded = imageTranscoder(rawBytes, maxWidthPx, maxHeightPx) ?: return null
        if (transcoded.isEmpty()) return null
        writeAtomically(destFile, transcoded)
        return destFile
    }

    fun transcodeLocalImageInPlaceOrSibling(
        sourceFile: File,
        maxWidthPx: Int = MAX_INLINE_WIDTH_PX,
        maxHeightPx: Int = MAX_INLINE_HEIGHT_PX,
    ): File? {
        if (!sourceFile.exists() || sourceFile.length() <= 0L) return null
        if (sourceFile.name.endsWith(PNG_SUFFIX)) return sourceFile
        val sibling = File(sourceFile.parentFile, "${sourceFile.nameWithoutExtension}$PNG_SUFFIX")
        if (sibling.exists() && sibling.length() > 0L) return sibling
        val raw = runCatching { sourceFile.readBytes() }.getOrNull() ?: return sourceFile
        val transcoded = imageTranscoder(raw, maxWidthPx, maxHeightPx) ?: return sourceFile
        writeAtomically(sibling, transcoded)
        if (sibling != sourceFile) {
            sourceFile.delete()
        }
        return sibling
    }

    suspend fun pruneOrphanedCovers(activeCacheKeys: Set<String>) = withContext(ioDispatcher) {
        fetchMutex.withLock {
            memoryPngCache.retainKeys(activeCacheKeys)
            memoryBitmapCache.retainKeys(activeCacheKeys)
            val allowedStems = activeCacheKeys.mapTo(mutableSetOf()) { SafeKey.toSafeFileStem(it) }
            val files = coversDir.listFiles() ?: return@withLock
            for (file in files) {
                val stem = if (file.name.endsWith(PNG_SUFFIX)) file.name.removeSuffix(PNG_SUFFIX) else null
                if (stem == null || stem !in allowedStems) {
                    file.delete()
                }
            }
        }
    }

    suspend fun clearAllCovers() = withContext(ioDispatcher) {
        fetchMutex.withLock {
            memoryPngCache.clear()
            memoryBitmapCache.clear()
            coversDir.listFiles()?.forEach { it.delete() }
        }
    }

    fun totalCoverBytes(): Long =
        coversDir.listFiles()?.sumOf { if (it.isFile) it.length() else 0L } ?: 0L

    fun cachedCoverFileFor(cacheKey: String): File =
        SafeKey.resolveChildFile(coversDir, cacheKey, PNG_SUFFIX)

    private fun writeAtomically(dest: File, bytes: ByteArray) {
        dest.parentFile?.mkdirs()
        val temp = File(dest.parentFile, "${dest.name}.tmp")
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
        const val MAX_COVER_WIDTH_PX = 480
        const val MAX_COVER_HEIGHT_PX = 720
        const val MAX_INLINE_WIDTH_PX = 480
        const val MAX_INLINE_HEIGHT_PX = 800
        const val MAX_IMAGE_DOWNLOAD_BYTES = 8 * 1024 * 1024
        const val PNG_SUFFIX = ".v2.png"

        private val isAndroidBitmapRuntimeAvailable: Boolean by lazy {
            runCatching {
                val probe: Bitmap? = Bitmap.createBitmap(1, 1, Bitmap.Config.ARGB_8888)
                val ok = probe != null
                probe?.recycle()
                ok
            }.getOrDefault(false)
        }

        fun decodeAndConvertToMonochromePng(
            encodedImage: ByteArray,
            maxWidthPx: Int = MAX_INLINE_WIDTH_PX,
            maxHeightPx: Int = MAX_INLINE_HEIGHT_PX,
        ): ByteArray? {
            if (!isAndroidBitmapRuntimeAvailable) {
                // Pure JVM unit-test fallback (android.jar stubs return null for BitmapFactory):
                // accept valid raster image headers (PNG/JPEG/GIF/WebP) and reject invalid bytes.
                return if (ImageHeaderSniffer.sniffBytes(encodedImage) != null) encodedImage else null
            }

            val boundsOpts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeByteArray(encodedImage, 0, encodedImage.size, boundsOpts)
            if (boundsOpts.outWidth <= 0 || boundsOpts.outHeight <= 0) return null

            var sampleSize = 1
            while ((boundsOpts.outWidth / sampleSize) > maxWidthPx * 2 ||
                (boundsOpts.outHeight / sampleSize) > maxHeightPx * 2
            ) {
                sampleSize *= 2
            }

            val decodeOpts = BitmapFactory.Options().apply {
                inSampleSize = sampleSize
                inPreferredConfig = Bitmap.Config.ARGB_8888
                inMutable = true
            }
            val decoded = BitmapFactory.decodeByteArray(encodedImage, 0, encodedImage.size, decodeOpts)
                ?: return null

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
                    MonochromeLuminanceConverter.convertPixelsInPlace(rowPixels)
                    working.setPixels(rowPixels, 0, width, 0, y, width, 1)
                }
                val out = ByteArrayOutputStream()
                working.compress(Bitmap.CompressFormat.PNG, 100, out)
                out.toByteArray()
            } finally {
                working.recycle()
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
