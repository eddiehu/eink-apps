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
    private val colorModeProvider: () -> Boolean = { false },
    private val imageTranscoder: (ByteArray, Int, Int) -> ByteArray? = ::decodeAndConvertToMonochromePng,
    private val colorImageTranscoder: (ByteArray, Int, Int) -> ByteArray? = ::decodeAndConvertToColorPng,
    private val bitmapDecoder: (ByteArray) -> Bitmap? = { bytes ->
        decodeSampledRgb565(bytes, MAX_INLINE_WIDTH_PX, MAX_INLINE_HEIGHT_PX)
    },
) {
    private val fetchMutex = Mutex()
    private val artworkGeneration = AtomicLong(0L)
    private val memoryBitmapCache = BoundedMemoryCache<String, Bitmap>(maxBytes = 4 * 1024 * 1024) { bmp ->
        runCatching { bmp.allocationByteCount }.getOrDefault(0).coerceAtLeast(1)
    }

    val isColorMode: Boolean
        get() = colorModeProvider()

    fun activePngSuffix(): String = pngSuffixFor(isColorMode)

    fun pngSuffixFor(colorMode: Boolean): String =
        if (colorMode) COLOR_PNG_SUFFIX else PNG_SUFFIX

    private fun coverMemoryKey(cacheKey: String, colorMode: Boolean = isColorMode): String =
        if (colorMode) "color:$cacheKey" else "mono:$cacheKey"

    private fun fileMemoryKey(filePath: String, colorMode: Boolean = isColorMode): String =
        if (colorMode) "file:color:$filePath" else "file:mono:$filePath"

    private fun transcodeForMode(
        rawBytes: ByteArray,
        maxWidthPx: Int,
        maxHeightPx: Int,
        colorMode: Boolean,
    ): ByteArray? = if (colorMode) {
        colorImageTranscoder(rawBytes, maxWidthPx, maxHeightPx)
    } else {
        imageTranscoder(rawBytes, maxWidthPx, maxHeightPx)
    }

    fun peekCachedBitmapOrNull(cacheKey: String): Bitmap? {
        if (cacheKey.isBlank()) return null
        return memoryBitmapCache.get(coverMemoryKey(cacheKey))
    }

    fun peekLocalFileBitmap(filePath: String): Bitmap? {
        if (filePath.isBlank()) return null
        return memoryBitmapCache.get(fileMemoryKey(filePath))
    }

    fun getCachedBitmapOrNull(cacheKey: String): Bitmap? =
        peekCachedBitmapOrNull(cacheKey)

    fun warmDiskCachedBitmapIfPresent(cacheKey: String): Bitmap? {
        if (cacheKey.isBlank()) return null
        val colorMode = isColorMode
        val memKey = coverMemoryKey(cacheKey, colorMode)
        memoryBitmapCache.get(memKey)?.let { return it }
        val cachedFile = cachedCoverFileFor(cacheKey, colorMode)
        val diskBytes = readBoundedFileBytes(cachedFile) ?: return null
        val decoded = bitmapDecoder(diskBytes) ?: return null
        memoryBitmapCache.put(memKey, decoded)
        return decoded
    }

    suspend fun decodeLocalFileBitmap(filePath: String): Bitmap? {
        val expectedGen = artworkGeneration.get()
        return withContext(ioDispatcher) {
            if (filePath.isBlank() || artworkGeneration.get() != expectedGen) return@withContext null
            val colorMode = isColorMode
            val key = fileMemoryKey(filePath, colorMode)
            memoryBitmapCache.get(key)?.let { return@withContext it }

            val requestedFile = File(filePath)
            val activeSuffix = pngSuffixFor(colorMode)
            val otherSuffix = pngSuffixFor(!colorMode)
            val strippedStem = stripTranscodedPngSuffix(requestedFile.name)
            val resolvedFile = if (strippedStem != null) {
                if (requestedFile.name.endsWith(activeSuffix)) {
                    requestedFile.takeIf { it.exists() && it.length() in 1L..MAX_IMAGE_DOWNLOAD_BYTES.toLong() }
                } else {
                    val activeSibling = File(requestedFile.parentFile, "$strippedStem$activeSuffix")
                    when {
                        activeSibling.exists() && activeSibling.length() in 1L..MAX_IMAGE_DOWNLOAD_BYTES.toLong() -> activeSibling
                        requestedFile.exists() && requestedFile.length() in 1L..MAX_IMAGE_DOWNLOAD_BYTES.toLong() -> requestedFile
                        else -> null
                    }
                }
            } else {
                val sibling = File(requestedFile.parentFile, "${requestedFile.nameWithoutExtension}$activeSuffix")
                val fallbackSibling = File(requestedFile.parentFile, "${requestedFile.nameWithoutExtension}$otherSuffix")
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
                                    colorMode = colorMode,
                                )
                            }
                        }
                    }
                    fallbackSibling.exists() && fallbackSibling.length() in 1L..MAX_IMAGE_DOWNLOAD_BYTES.toLong() -> fallbackSibling
                    else -> null
                }
            } ?: return@withContext null

            currentCoroutineContext().ensureActive()
            if (artworkGeneration.get() != expectedGen) return@withContext null
            val bytes = readBoundedFileBytes(resolvedFile) ?: return@withContext null
            val decoded = bitmapDecoder(bytes) ?: return@withContext null
            val isExactModeMatch = resolvedFile.name.endsWith(activeSuffix) || !isTranscodedPngName(resolvedFile.name)
            if (artworkGeneration.get() == expectedGen && isExactModeMatch) {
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
            val colorMode = isColorMode
            val cachedFile = cachedCoverFileFor(cacheKey, colorMode)
            if (cachedFile.exists() && cachedFile.length() in 1L..MAX_IMAGE_DOWNLOAD_BYTES.toLong()) {
                return@withContext cachedFile
            }

            fetchMutex.withLock {
                currentCoroutineContext().ensureActive()
                if (artworkGeneration.get() != expectedGen) return@withLock null
                if (cachedFile.exists() && cachedFile.length() in 1L..MAX_IMAGE_DOWNLOAD_BYTES.toLong()) {
                    return@withLock cachedFile
                }

                // Never re-transcode an already-transcoded .v2.png/.color.png cover into the opposite mode's file;
                // only transcode raw extracted covers, otherwise fall back to sibling only when fetch fails offline.
                if (localSourceFile != null && !isTranscodedPngName(localSourceFile.name)) {
                    val raw = readBoundedFileBytes(localSourceFile)
                    if (raw != null) {
                        val transcoded = transcodeForMode(raw, MAX_COVER_WIDTH_PX, MAX_COVER_HEIGHT_PX, colorMode)
                        if (transcoded != null && transcoded.isNotEmpty()) {
                            currentCoroutineContext().ensureActive()
                            if (artworkGeneration.get() != expectedGen) return@withLock null
                            SafeKey.writeBytesAtomically(cachedFile, transcoded)
                            return@withLock cachedFile
                        }
                    }
                }

                if (!remoteUrl.isNullOrBlank()) {
                    val raw = runCatching {
                        readerApi.fetchRawBytes(remoteUrl, MAX_IMAGE_DOWNLOAD_BYTES)
                    }.onFailure { if (it is CancellationException) throw it }.getOrNull()
                    if (raw != null && raw.isNotEmpty()) {
                        val transcoded = transcodeForMode(raw, MAX_COVER_WIDTH_PX, MAX_COVER_HEIGHT_PX, colorMode)
                        if (transcoded != null && transcoded.isNotEmpty()) {
                            currentCoroutineContext().ensureActive()
                            if (artworkGeneration.get() != expectedGen) return@withLock null
                            SafeKey.writeBytesAtomically(cachedFile, transcoded)
                            return@withLock cachedFile
                        }
                    }
                }

                val siblingFallback = cachedCoverFileFor(cacheKey, !colorMode)
                if (siblingFallback.exists() && siblingFallback.length() in 1L..MAX_IMAGE_DOWNLOAD_BYTES.toLong()) {
                    return@withLock siblingFallback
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
            val colorMode = isColorMode
            val memKey = coverMemoryKey(cacheKey, colorMode)
            memoryBitmapCache.get(memKey)?.let { return@withContext it }

            val localFile = localCoverPath?.let(::File)?.takeIf {
                it.exists() && it.length() in 1L..MAX_IMAGE_DOWNLOAD_BYTES.toLong()
            }
            val resolvedFile = getOrFetchCoverFile(cacheKey, remoteUrl, localFile) ?: localFile ?: return@withContext null
            currentCoroutineContext().ensureActive()
            if (artworkGeneration.get() != expectedGen) return@withContext null
            val bytes = readBoundedFileBytes(resolvedFile) ?: return@withContext null
            val bmp = bitmapDecoder(bytes) ?: return@withContext null
            val isExactModeMatch = resolvedFile.name.endsWith(pngSuffixFor(colorMode)) ||
                !isTranscodedPngName(resolvedFile.name)
            if (artworkGeneration.get() == expectedGen && isExactModeMatch) {
                memoryBitmapCache.put(memKey, bmp)
            }
            bmp
        }
    }

    fun transcodeBytesToCachedFile(
        rawBytes: ByteArray,
        destFile: File,
        maxWidthPx: Int = MAX_INLINE_WIDTH_PX,
        maxHeightPx: Int = MAX_INLINE_HEIGHT_PX,
        colorMode: Boolean = isColorMode,
    ): File? {
        if (rawBytes.isEmpty()) return null
        val transcoded = transcodeForMode(rawBytes, maxWidthPx, maxHeightPx, colorMode) ?: return null
        if (transcoded.isEmpty()) return null
        SafeKey.writeBytesAtomically(destFile, transcoded)
        return destFile
    }

    fun transcodeBytesToMonochromeFile(
        rawBytes: ByteArray,
        destFile: File,
        maxWidthPx: Int = MAX_INLINE_WIDTH_PX,
        maxHeightPx: Int = MAX_INLINE_HEIGHT_PX,
    ): File? = transcodeBytesToCachedFile(
        rawBytes = rawBytes,
        destFile = destFile,
        maxWidthPx = maxWidthPx,
        maxHeightPx = maxHeightPx,
        colorMode = false,
    )

    fun transcodeLocalImageInPlaceOrSibling(
        sourceFile: File,
        maxWidthPx: Int = MAX_INLINE_WIDTH_PX,
        maxHeightPx: Int = MAX_INLINE_HEIGHT_PX,
        colorMode: Boolean = isColorMode,
    ): File? {
        if (!sourceFile.exists()) return null
        val len = sourceFile.length()
        if (len <= 0L || len > MAX_LOCAL_SOURCE_IMAGE_BYTES) return null
        val targetSuffix = pngSuffixFor(colorMode)
        if (sourceFile.name.endsWith(targetSuffix)) return sourceFile
        if (isTranscodedPngName(sourceFile.name)) return sourceFile
        val sibling = File(sourceFile.parentFile, "${sourceFile.nameWithoutExtension}$targetSuffix")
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
        val transcoded = transcodeForMode(raw, maxWidthPx, maxHeightPx, colorMode) ?: return sourceFile
        SafeKey.writeBytesAtomically(sibling, transcoded)
        if (sibling != sourceFile && !GifFirstFrameExtractor.isAnimatedFile(sourceFile)) {
            sourceFile.delete()
        }
        return sibling
    }

    suspend fun removeCover(cacheKey: String) = withContext(ioDispatcher) {
        if (cacheKey.isBlank()) return@withContext
        fetchMutex.withLock {
            val monoMemKey = coverMemoryKey(cacheKey, false)
            val colorMemKey = coverMemoryKey(cacheKey, true)
            memoryBitmapCache.retainIf { key -> key != monoMemKey && key != colorMemKey }
            runCatching { cachedCoverFileFor(cacheKey, false).delete() }
            runCatching { cachedCoverFileFor(cacheKey, true).delete() }
        }
    }

    suspend fun pruneOrphanedCovers(activeCacheKeys: Set<String>) = withContext(ioDispatcher) {
        fetchMutex.withLock {
            memoryBitmapCache.retainIf { key ->
                key.startsWith("file:") ||
                    key.removePrefix("mono:").removePrefix("color:") in activeCacheKeys
            }
            val allowedStems = activeCacheKeys.mapTo(mutableSetOf()) { SafeKey.toSafeFileStem(it) }
            val files = coversDir.listFiles() ?: return@withLock
            for (file in files) {
                val stem = stripTranscodedPngSuffix(file.name)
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

    fun cachedCoverFileFor(cacheKey: String, colorMode: Boolean = isColorMode): File =
        SafeKey.resolveChildFile(coversDir, cacheKey, pngSuffixFor(colorMode))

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
        const val COLOR_PNG_SUFFIX = MonochromeLuminanceConverter.COLOR_PNG_SUFFIX

        fun isTranscodedPngName(name: String): Boolean =
            name.endsWith(PNG_SUFFIX) || name.endsWith(COLOR_PNG_SUFFIX)

        fun stripTranscodedPngSuffix(name: String): String? = when {
            name.endsWith(COLOR_PNG_SUFFIX) -> name.removeSuffix(COLOR_PNG_SUFFIX)
            name.endsWith(PNG_SUFFIX) -> name.removeSuffix(PNG_SUFFIX)
            else -> null
        }

        fun decodeAndConvertToMonochromePng(
            encodedImage: ByteArray,
            maxWidthPx: Int = MAX_INLINE_WIDTH_PX,
            maxHeightPx: Int = MAX_INLINE_HEIGHT_PX,
        ): ByteArray? = MonochromeLuminanceConverter.transcodeToMonochromePng(
            encodedImage = encodedImage,
            maxWidthPx = maxWidthPx,
            maxHeightPx = maxHeightPx,
        )

        fun decodeAndConvertToColorPng(
            encodedImage: ByteArray,
            maxWidthPx: Int = MAX_INLINE_WIDTH_PX,
            maxHeightPx: Int = MAX_INLINE_HEIGHT_PX,
        ): ByteArray? = MonochromeLuminanceConverter.transcodeToColorPng(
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
