package com.epod.reader.data

import android.graphics.Bitmap
import com.epod.eink.artwork.MonochromeLuminanceConverter
import com.epod.eink.storage.BoundedMemoryCache
import com.epod.eink.storage.SafeKey
import com.epod.reader.api.ReaderApi
import com.epod.reader.engine.GifFirstFrameExtractor
import java.io.File
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

class MonochromeArtworkRepository(
    private val coversDir: File,
    private val readerApi: ReaderApi,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val imageTranscoder: (ByteArray, Int, Int) -> ByteArray? = ::decodeAndConvertToMonochromePng,
    private val bitmapDecoder: (ByteArray) -> Bitmap? = { bytes ->
        decodeSampledRgb565(bytes, MAX_INLINE_WIDTH_PX, MAX_INLINE_HEIGHT_PX)
    },
) {
    private val fetchMutex = Mutex()
    private val artworkGeneration = AtomicLong(0L)
    private val memoryBitmapCache = BoundedMemoryCache<String, Bitmap>(maxBytes = 4 * 1024 * 1024) { bmp ->
        runCatching { bmp.allocationByteCount }.getOrDefault(0).coerceAtLeast(1)
    }

    fun peekCachedBitmapOrNull(cacheKey: String): Bitmap? {
        if (cacheKey.isBlank()) return null
        return memoryBitmapCache.get(cacheKey)
    }

    fun peekLocalFileBitmap(filePath: String): Bitmap? {
        if (filePath.isBlank()) return null
        return memoryBitmapCache.get("file:$filePath")
    }

    fun getCachedBitmapOrNull(cacheKey: String): Bitmap? =
        peekCachedBitmapOrNull(cacheKey)

    fun warmDiskCachedBitmapIfPresent(cacheKey: String): Bitmap? {
        if (cacheKey.isBlank()) return null
        peekCachedBitmapOrNull(cacheKey)?.let { return it }
        val cachedFile = cachedCoverFileFor(cacheKey)
        val diskBytes = readBoundedFileBytes(cachedFile) ?: return null
        val decoded = bitmapDecoder(diskBytes) ?: return null
        memoryBitmapCache.put(cacheKey, decoded)
        return decoded
    }

    suspend fun decodeLocalFileBitmap(filePath: String): Bitmap? {
        val expectedGen = artworkGeneration.get()
        return withContext(ioDispatcher) {
            if (filePath.isBlank() || artworkGeneration.get() != expectedGen) return@withContext null
            val key = "file:$filePath"
            memoryBitmapCache.get(key)?.let { return@withContext it }

            val requestedFile = File(filePath)
            val resolvedFile = if (requestedFile.name.endsWith(PNG_SUFFIX)) {
                requestedFile.takeIf { it.exists() && it.length() in 1L..MAX_IMAGE_DOWNLOAD_BYTES.toLong() }
            } else {
                val sibling = File(requestedFile.parentFile, "${requestedFile.nameWithoutExtension}$PNG_SUFFIX")
                when {
                    sibling.exists() && sibling.length() in 1L..MAX_IMAGE_DOWNLOAD_BYTES.toLong() -> sibling
                    requestedFile.exists() && requestedFile.length() in 1L..MAX_LOCAL_SOURCE_IMAGE_BYTES -> {
                        fetchMutex.withLock {
                            currentCoroutineContext().ensureActive()
                            if (artworkGeneration.get() != expectedGen) {
                                null
                            } else if (sibling.exists() && sibling.length() in 1L..MAX_IMAGE_DOWNLOAD_BYTES.toLong()) {
                                sibling
                            } else {
                                transcodeLocalImageInPlaceOrSibling(
                                    sourceFile = requestedFile,
                                    maxWidthPx = MAX_INLINE_WIDTH_PX,
                                    maxHeightPx = MAX_INLINE_HEIGHT_PX,
                                )
                            }
                        }
                    }
                    else -> null
                }
            } ?: return@withContext null

            currentCoroutineContext().ensureActive()
            if (artworkGeneration.get() != expectedGen) return@withContext null
            val bytes = readBoundedFileBytes(resolvedFile) ?: return@withContext null
            val decoded = bitmapDecoder(bytes) ?: return@withContext null
            if (artworkGeneration.get() == expectedGen) {
                memoryBitmapCache.put(key, decoded)
            }
            decoded
        }
    }

    suspend fun getOrFetchCoverFile(
        cacheKey: String,
        remoteUrl: String?,
        localSourceFile: File? = null,
    ): File? {
        val expectedGen = artworkGeneration.get()
        return withContext(ioDispatcher) {
            if (cacheKey.isBlank() || artworkGeneration.get() != expectedGen) return@withContext null
            val cachedFile = cachedCoverFileFor(cacheKey)
            if (cachedFile.exists() && cachedFile.length() in 1L..MAX_IMAGE_DOWNLOAD_BYTES.toLong()) {
                return@withContext cachedFile
            }

            fetchMutex.withLock {
                currentCoroutineContext().ensureActive()
                if (artworkGeneration.get() != expectedGen) return@withLock null
                if (cachedFile.exists() && cachedFile.length() in 1L..MAX_IMAGE_DOWNLOAD_BYTES.toLong()) {
                    return@withLock cachedFile
                }

                if (localSourceFile != null) {
                    val raw = readBoundedFileBytes(localSourceFile)
                    if (raw != null) {
                        val mono = imageTranscoder(raw, MAX_COVER_WIDTH_PX, MAX_COVER_HEIGHT_PX)
                        if (mono != null && mono.isNotEmpty()) {
                            currentCoroutineContext().ensureActive()
                            if (artworkGeneration.get() != expectedGen) return@withLock null
                            SafeKey.writeBytesAtomically(cachedFile, mono)
                            return@withLock cachedFile
                        }
                    }
                }

                if (!remoteUrl.isNullOrBlank()) {
                    val raw = runCatching {
                        readerApi.fetchRawBytes(remoteUrl, MAX_IMAGE_DOWNLOAD_BYTES)
                    }.onFailure { if (it is CancellationException) throw it }.getOrNull()
                    if (raw != null && raw.isNotEmpty()) {
                        val mono = imageTranscoder(raw, MAX_COVER_WIDTH_PX, MAX_COVER_HEIGHT_PX)
                        if (mono != null && mono.isNotEmpty()) {
                            currentCoroutineContext().ensureActive()
                            if (artworkGeneration.get() != expectedGen) return@withLock null
                            SafeKey.writeBytesAtomically(cachedFile, mono)
                            return@withLock cachedFile
                        }
                    }
                }
                null
            }
        }
    }

    suspend fun getCoverBitmap(
        cacheKey: String,
        remoteUrl: String?,
        localCoverPath: String? = null,
    ): Bitmap? {
        val expectedGen = artworkGeneration.get()
        return withContext(ioDispatcher) {
            if (cacheKey.isBlank() || artworkGeneration.get() != expectedGen) return@withContext null
            memoryBitmapCache.get(cacheKey)?.let { return@withContext it }

            val localFile = localCoverPath?.let(::File)?.takeIf {
                it.exists() && it.length() in 1L..MAX_IMAGE_DOWNLOAD_BYTES.toLong()
            }
            val resolvedFile = getOrFetchCoverFile(cacheKey, remoteUrl, localFile) ?: localFile ?: return@withContext null
            currentCoroutineContext().ensureActive()
            if (artworkGeneration.get() != expectedGen) return@withContext null
            val bytes = readBoundedFileBytes(resolvedFile) ?: return@withContext null
            val bmp = bitmapDecoder(bytes) ?: return@withContext null
            if (artworkGeneration.get() == expectedGen) {
                memoryBitmapCache.put(cacheKey, bmp)
            }
            bmp
        }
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
        SafeKey.writeBytesAtomically(destFile, transcoded)
        return destFile
    }

    fun transcodeLocalImageInPlaceOrSibling(
        sourceFile: File,
        maxWidthPx: Int = MAX_INLINE_WIDTH_PX,
        maxHeightPx: Int = MAX_INLINE_HEIGHT_PX,
    ): File? {
        if (!sourceFile.exists()) return null
        val len = sourceFile.length()
        if (len <= 0L || len > MAX_LOCAL_SOURCE_IMAGE_BYTES) return null
        if (sourceFile.name.endsWith(PNG_SUFFIX)) return sourceFile
        val sibling = File(sourceFile.parentFile, "${sourceFile.nameWithoutExtension}$PNG_SUFFIX")
        if (sibling.exists() && sibling.length() in 1L..MAX_IMAGE_DOWNLOAD_BYTES.toLong()) return sibling
        val raw = runCatching {
            sourceFile.inputStream().buffered(8192).use { stream ->
                GifFirstFrameExtractor.extractFirstFrameOrBoundedBytes(
                    input = stream,
                    maxNonGifBytes = MAX_IMAGE_DOWNLOAD_BYTES,
                    maxGifFrameBytes = MAX_LOCAL_SOURCE_IMAGE_BYTES.toInt(),
                )?.firstFrameBytes
            }
        }.getOrNull() ?: return null
        val transcoded = imageTranscoder(raw, maxWidthPx, maxHeightPx) ?: return sourceFile
        SafeKey.writeBytesAtomically(sibling, transcoded)
        if (sibling != sourceFile && !GifFirstFrameExtractor.isAnimatedFile(sourceFile)) {
            sourceFile.delete()
        }
        return sibling
    }

    suspend fun removeCover(cacheKey: String) = withContext(ioDispatcher) {
        if (cacheKey.isBlank()) return@withContext
        fetchMutex.withLock {
            memoryBitmapCache.retainIf { key -> key != cacheKey }
            runCatching { cachedCoverFileFor(cacheKey).delete() }
        }
    }

    suspend fun pruneOrphanedCovers(activeCacheKeys: Set<String>) = withContext(ioDispatcher) {
        fetchMutex.withLock {
            memoryBitmapCache.retainIf { key -> key.startsWith("file:") || key in activeCacheKeys }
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

    suspend fun clearAllCovers() {
        artworkGeneration.incrementAndGet()
        withContext(ioDispatcher) {
            fetchMutex.withLock {
                memoryBitmapCache.clear()
                coversDir.listFiles()?.forEach { it.delete() }
            }
        }
    }

    fun totalCoverBytes(): Long =
        coversDir.listFiles()?.sumOf { if (it.isFile) it.length() else 0L } ?: 0L

    fun cachedCoverFileFor(cacheKey: String): File =
        SafeKey.resolveChildFile(coversDir, cacheKey, PNG_SUFFIX)

    private fun readBoundedFileBytes(file: File, maxBytes: Int = MAX_IMAGE_DOWNLOAD_BYTES): ByteArray? {
        if (!file.exists() || !file.isFile) return null
        val len = file.length()
        if (len <= 0L || len > maxBytes.toLong()) return null
        return runCatching { file.readBytes() }.getOrNull()?.takeIf { it.isNotEmpty() && it.size <= maxBytes }
    }

    companion object {
        const val MAX_COVER_WIDTH_PX = 480
        const val MAX_COVER_HEIGHT_PX = 720
        const val MAX_INLINE_WIDTH_PX = 1080
        const val MAX_INLINE_HEIGHT_PX = 1620
        const val MAX_IMAGE_DOWNLOAD_BYTES = 8 * 1024 * 1024
        private const val MAX_LOCAL_SOURCE_IMAGE_BYTES = 16L * 1024L * 1024L
        const val PNG_SUFFIX = MonochromeLuminanceConverter.MONOCHROME_PNG_SUFFIX

        fun decodeAndConvertToMonochromePng(
            encodedImage: ByteArray,
            maxWidthPx: Int = MAX_INLINE_WIDTH_PX,
            maxHeightPx: Int = MAX_INLINE_HEIGHT_PX,
        ): ByteArray? = MonochromeLuminanceConverter.transcodeToMonochromePng(
            encodedImage = encodedImage,
            maxWidthPx = maxWidthPx,
            maxHeightPx = maxHeightPx,
        )

        fun decodeSampledRgb565(
            bytes: ByteArray,
            maxWidthPx: Int = MAX_INLINE_WIDTH_PX,
            maxHeightPx: Int = MAX_INLINE_HEIGHT_PX,
        ): Bitmap? = MonochromeLuminanceConverter.decodeSampledRgb565(
            bytes = bytes,
            maxWidthPx = maxWidthPx,
            maxHeightPx = maxHeightPx,
        )
    }
}
