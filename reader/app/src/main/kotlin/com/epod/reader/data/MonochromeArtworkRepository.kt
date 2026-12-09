package com.epod.reader.data

import android.graphics.Bitmap
import com.epod.eink.artwork.MonochromeArtworkCache
import com.epod.eink.artwork.MonochromeLuminanceConverter
import com.epod.eink.storage.SafeKey
import com.epod.reader.backends.api.AssetDownloader
import com.epod.reader.engine.GifFirstFrameExtractor
import java.io.File
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

class MonochromeArtworkRepository(
    private val coversDir: File,
    private val assetDownloader: AssetDownloader,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val colorModeProvider: () -> Boolean = { false },
    private val imageTranscoder: (ByteArray, Int, Int) -> ByteArray? = ::decodeAndConvertToMonochromePng,
    private val colorImageTranscoder: (ByteArray, Int, Int) -> ByteArray? = ::decodeAndConvertToColorPng,
    private val compressedMonoTranscoder: (ByteArray, Int, Int, Int) -> ByteArray? =
        ::decodeAndConvertToCompressedMonochrome,
    private val compressedColorTranscoder: (ByteArray, Int, Int, Int) -> ByteArray? =
        ::decodeAndConvertToCompressedColor,
    private val bitmapDecoder: (ByteArray) -> Bitmap? = { bytes ->
        decodeSampledRgb565(bytes, MAX_INLINE_WIDTH_PX, MAX_INLINE_HEIGHT_PX)
    },
) {
    private val cache = MonochromeArtworkCache(
        cacheDir = coversDir,
        ioDispatcher = ioDispatcher,
        colorModeProvider = colorModeProvider,
        bitmapDecoder = bitmapDecoder,
        maxDiskFileBytes = MAX_IMAGE_DOWNLOAD_BYTES,
    )

    val isColorMode: Boolean
        get() = cache.isColorMode

    fun activePngSuffix(): String = pngSuffixFor(isColorMode)

    fun pngSuffixFor(colorMode: Boolean): String = cache.suffixFor(colorMode)

    fun activePreviewSuffix(): String = previewSuffixFor(isColorMode)

    fun previewSuffixFor(colorMode: Boolean): String = cache.previewSuffixFor(colorMode)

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

    fun peekCachedBitmapOrNull(cacheKey: String): Bitmap? =
        cache.peekCachedBitmapOrNull(cacheKey)

    fun peekLocalFileBitmap(filePath: String): Bitmap? {
        if (filePath.isBlank()) return null
        return cache.memoryBitmapCache.get(fileMemoryKey(filePath))
    }

    fun warmDiskCachedBitmapIfPresent(cacheKey: String): Bitmap? =
        cache.warmDiskCachedBitmapIfPresent(cacheKey)

    suspend fun decodeLocalFileBitmap(filePath: String): Bitmap? {
        val expectedGen = cache.currentGeneration()
        return withContext(ioDispatcher) {
            if (filePath.isBlank() || !cache.isGenerationCurrent(expectedGen)) return@withContext null
            val colorMode = isColorMode
            val key = fileMemoryKey(filePath, colorMode)
            cache.memoryBitmapCache.get(key)?.let { return@withContext it }

            val requestedFile = File(filePath)
            val activeFullSuffix = pngSuffixFor(colorMode)
            val activePreviewSuffix = previewSuffixFor(colorMode)
            val otherFullSuffix = pngSuffixFor(!colorMode)
            val otherPreviewSuffix = previewSuffixFor(!colorMode)
            val strippedStem = stripTranscodedPngSuffix(requestedFile.name)
            val resolvedFile = if (strippedStem != null) {
                val parent = requestedFile.parentFile
                val activeFullSibling = File(parent, "$strippedStem$activeFullSuffix")
                val activePreviewSibling = File(parent, "$strippedStem$activePreviewSuffix")
                val otherFullSibling = File(parent, "$strippedStem$otherFullSuffix")
                val otherPreviewSibling = File(parent, "$strippedStem$otherPreviewSuffix")
                when {
                    cache.isValidDiskFile(activeFullSibling) -> activeFullSibling
                    cache.isValidDiskFile(activePreviewSibling) -> activePreviewSibling
                    cache.isValidDiskFile(otherFullSibling) -> otherFullSibling
                    cache.isValidDiskFile(otherPreviewSibling) -> otherPreviewSibling
                    cache.isValidDiskFile(requestedFile) -> requestedFile
                    else -> null
                }
            } else {
                val parent = requestedFile.parentFile
                val base = requestedFile.nameWithoutExtension
                val sibling = File(parent, "$base$activeFullSuffix")
                val previewSibling = File(parent, "$base$activePreviewSuffix")
                val fallbackSibling = File(parent, "$base$otherFullSuffix")
                val fallbackPreviewSibling = File(parent, "$base$otherPreviewSuffix")
                when {
                    cache.isValidDiskFile(sibling) -> sibling
                    cache.isValidDiskFile(previewSibling) -> previewSibling
                    cache.isValidDiskFile(requestedFile, maxBytes = MAX_LOCAL_SOURCE_IMAGE_BYTES) -> {
                        cache.withKeyLock("local:${requestedFile.absolutePath}") {
                            currentCoroutineContext().ensureActive()
                            if (!cache.isGenerationCurrent(expectedGen)) {
                                null
                            } else if (cache.isValidDiskFile(sibling)) {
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
                    cache.isValidDiskFile(fallbackSibling) -> fallbackSibling
                    cache.isValidDiskFile(fallbackPreviewSibling) -> fallbackPreviewSibling
                    else -> null
                }
            } ?: return@withContext null

            currentCoroutineContext().ensureActive()
            if (!cache.isGenerationCurrent(expectedGen)) return@withContext null
            val bytes = cache.readBoundedFileBytes(resolvedFile) ?: return@withContext null
            val isExactModeMatch = resolvedFile.name.endsWith(activeFullSuffix) ||
                resolvedFile.name.endsWith(activePreviewSuffix) ||
                !isTranscodedPngName(resolvedFile.name)
            cache.decodeAndCacheBitmap(
                memKey = key,
                expectedGeneration = expectedGen,
                isExactModeMatch = isExactModeMatch,
                bytes = bytes,
            )
        }
    }

    suspend fun getOrFetchCoverFile(
        cacheKey: String,
        remoteUrl: String?,
        localSourceFile: File? = null,
    ): File? = cache.getOrFetchFile(
        cacheKey = cacheKey,
        colorMode = isColorMode,
    ) { colorMode, expectedGen ->
        // Never re-transcode an already-transcoded .v2.png/.color.png cover into the opposite mode's file;
        // only transcode raw extracted covers, otherwise fall back to sibling only when fetch fails offline.
        if (localSourceFile != null && !isTranscodedPngName(localSourceFile.name)) {
            val raw = cache.readBoundedFileBytes(localSourceFile)
            if (raw != null) {
                val transcoded = transcodeForMode(raw, MAX_COVER_WIDTH_PX, MAX_COVER_HEIGHT_PX, colorMode)
                if (transcoded != null && transcoded.isNotEmpty() && cache.isGenerationCurrent(expectedGen)) {
                    return@getOrFetchFile transcoded
                }
            }
        }

        if (!remoteUrl.isNullOrBlank()) {
            val raw = MonochromeArtworkCache.runCatchingCancellable {
                assetDownloader.fetchRawBytes(remoteUrl, MAX_IMAGE_DOWNLOAD_BYTES)
            }.getOrNull()
            if (raw != null && raw.isNotEmpty()) {
                val transcoded = transcodeForMode(raw, MAX_COVER_WIDTH_PX, MAX_COVER_HEIGHT_PX, colorMode)
                if (transcoded != null && transcoded.isNotEmpty() && cache.isGenerationCurrent(expectedGen)) {
                    return@getOrFetchFile transcoded
                }
            }
        }
        null
    }

    suspend fun getCoverBitmap(
        cacheKey: String,
        remoteUrl: String?,
        localCoverPath: String? = null,
    ): Bitmap? {
        val expectedGen = cache.currentGeneration()
        return withContext(ioDispatcher) {
            if (cacheKey.isBlank() || !cache.isGenerationCurrent(expectedGen)) return@withContext null
            val colorMode = isColorMode
            val memKey = cache.memoryKey(cacheKey, colorMode)
            cache.memoryBitmapCache.get(memKey)?.let { return@withContext it }

            val localFile = localCoverPath?.let(::File)?.takeIf { cache.isValidDiskFile(it) }
            val resolvedFile = getOrFetchCoverFile(cacheKey, remoteUrl, localFile) ?: localFile ?: return@withContext null
            currentCoroutineContext().ensureActive()
            if (!cache.isGenerationCurrent(expectedGen)) return@withContext null
            val bytes = cache.readBoundedFileBytes(resolvedFile) ?: return@withContext null
            val isExactModeMatch = resolvedFile.name.endsWith(pngSuffixFor(colorMode)) ||
                !isTranscodedPngName(resolvedFile.name)
            cache.decodeAndCacheBitmap(
                memKey = memKey,
                expectedGeneration = expectedGen,
                isExactModeMatch = isExactModeMatch,
                bytes = bytes,
            )
        }
    }

    fun transcodeBytesToByteArray(
        rawBytes: ByteArray,
        maxWidthPx: Int = MAX_INLINE_WIDTH_PX,
        maxHeightPx: Int = MAX_INLINE_HEIGHT_PX,
        colorMode: Boolean = isColorMode,
    ): ByteArray? {
        if (rawBytes.isEmpty()) return null
        return transcodeForMode(rawBytes, maxWidthPx, maxHeightPx, colorMode)
            ?.takeIf { it.isNotEmpty() }
    }

    fun transcodeCompressedBytesToByteArray(
        rawBytes: ByteArray,
        maxWidthPx: Int,
        maxHeightPx: Int,
        colorMode: Boolean = isColorMode,
        quality: Int = PREVIEW_IMAGE_JPEG_QUALITY,
    ): ByteArray? {
        if (rawBytes.isEmpty()) return null
        val transcoded = if (colorMode) {
            compressedColorTranscoder(rawBytes, maxWidthPx, maxHeightPx, quality)
        } else {
            compressedMonoTranscoder(rawBytes, maxWidthPx, maxHeightPx, quality)
        }
        return transcoded?.takeIf { it.isNotEmpty() }
    }

    fun transcodeBytesToCachedFile(
        rawBytes: ByteArray,
        destFile: File,
        maxWidthPx: Int = MAX_INLINE_WIDTH_PX,
        maxHeightPx: Int = MAX_INLINE_HEIGHT_PX,
        colorMode: Boolean = isColorMode,
    ): File? {
        val transcoded = transcodeBytesToByteArray(rawBytes, maxWidthPx, maxHeightPx, colorMode)
            ?: return null
        SafeKey.writeBytesAtomically(destFile, transcoded, syncFd = false)
        return destFile
    }

    fun transcodeCompressedBytesToCachedFile(
        rawBytes: ByteArray,
        destFile: File,
        maxWidthPx: Int,
        maxHeightPx: Int,
        colorMode: Boolean = isColorMode,
        quality: Int = PREVIEW_IMAGE_JPEG_QUALITY,
    ): File? {
        val transcoded = transcodeCompressedBytesToByteArray(
            rawBytes = rawBytes,
            maxWidthPx = maxWidthPx,
            maxHeightPx = maxHeightPx,
            colorMode = colorMode,
            quality = quality,
        ) ?: return null
        SafeKey.writeBytesAtomically(destFile, transcoded, syncFd = false)
        return destFile
    }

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
        if (cache.isValidDiskFile(sibling)) return sibling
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

    suspend fun pruneOrphanedCovers(activeCacheKeys: Set<String>) {
        val allowedStems = activeCacheKeys.mapTo(mutableSetOf()) { SafeKey.toSafeFileStem(it) }
        cache.pruneOrphanedFiles(
            retainMemoryKeyPredicate = { key ->
                key.startsWith("file:") ||
                    key.removePrefix("mono:").removePrefix("color:") in activeCacheKeys
            },
            retainStemPredicate = { stem -> stem in allowedStems },
        )
    }

    fun clearMemoryCache() = cache.clearMemoryCache()

    fun trimMemory(level: Int) = cache.trimMemory(level)

    suspend fun clearAllCovers() = cache.clearCache()

    suspend fun clearCache() = clearAllCovers()

    fun totalCoverBytes(): Long = cache.totalDiskBytes()

    companion object {
        const val MAX_COVER_WIDTH_PX = 480
        const val MAX_COVER_HEIGHT_PX = 720
        const val MAX_INLINE_WIDTH_PX = 1080
        const val MAX_INLINE_HEIGHT_PX = 1620
        const val MAX_IMAGE_DOWNLOAD_BYTES = MonochromeArtworkCache.MAX_IMAGE_DOWNLOAD_BYTES
        private const val MAX_LOCAL_SOURCE_IMAGE_BYTES = 16L * 1024L * 1024L
        const val PNG_SUFFIX = MonochromeLuminanceConverter.MONOCHROME_PNG_SUFFIX
        const val COLOR_PNG_SUFFIX = MonochromeLuminanceConverter.COLOR_PNG_SUFFIX
        const val MONOCHROME_PREVIEW_SUFFIX = MonochromeLuminanceConverter.MONOCHROME_PREVIEW_SUFFIX
        const val COLOR_PREVIEW_SUFFIX = MonochromeLuminanceConverter.COLOR_PREVIEW_SUFFIX
        const val PREVIEW_IMAGE_JPEG_QUALITY = MonochromeLuminanceConverter.PREVIEW_IMAGE_JPEG_QUALITY

        fun isTranscodedPngName(name: String): Boolean =
            MonochromeArtworkCache.isTranscodedPngName(name)

        fun stripTranscodedPngSuffix(name: String): String? =
            MonochromeArtworkCache.stripTranscodedPngSuffix(name)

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

        fun decodeAndConvertToCompressedMonochrome(
            encodedImage: ByteArray,
            maxWidthPx: Int = MAX_INLINE_WIDTH_PX,
            maxHeightPx: Int = MAX_INLINE_HEIGHT_PX,
            quality: Int = PREVIEW_IMAGE_JPEG_QUALITY,
        ): ByteArray? = MonochromeLuminanceConverter.transcodeToCompressedMonochrome(
            encodedImage = encodedImage,
            maxWidthPx = maxWidthPx,
            maxHeightPx = maxHeightPx,
            quality = quality,
        )

        fun decodeAndConvertToCompressedColor(
            encodedImage: ByteArray,
            maxWidthPx: Int = MAX_INLINE_WIDTH_PX,
            maxHeightPx: Int = MAX_INLINE_HEIGHT_PX,
            quality: Int = PREVIEW_IMAGE_JPEG_QUALITY,
        ): ByteArray? = MonochromeLuminanceConverter.transcodeToCompressedColor(
            encodedImage = encodedImage,
            maxWidthPx = maxWidthPx,
            maxHeightPx = maxHeightPx,
            quality = quality,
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
