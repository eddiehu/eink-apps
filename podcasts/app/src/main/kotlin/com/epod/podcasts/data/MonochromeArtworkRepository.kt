package com.epod.podcasts.data

import android.content.ComponentCallbacks2
import android.graphics.Bitmap
import com.epod.eink.artwork.MonochromeArtworkCache
import com.epod.eink.artwork.MonochromeLuminanceConverter
import com.epod.podcasts.api.PocketCastsApi
import com.epod.podcasts.playback.AudioPlayerController
import java.io.File
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

class MonochromeArtworkRepository(
    private val artworkDir: File,
    private val api: PocketCastsApi,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val colorModeProvider: () -> Boolean = { false },
    private val maxArtworkDimensionPx: Int = MAX_ARTWORK_DIMENSION_PX,
    private val clockMs: () -> Long = { System.currentTimeMillis() },
    private val imageTranscoder: (ByteArray) -> ByteArray? = { raw ->
        MonochromeLuminanceConverter.transcodeToMonochromePng(
            encodedImage = raw,
            maxWidthPx = maxArtworkDimensionPx,
            maxHeightPx = maxArtworkDimensionPx,
        )
    },
    private val colorImageTranscoder: (ByteArray) -> ByteArray? = { raw ->
        MonochromeLuminanceConverter.transcodeToColorPng(
            encodedImage = raw,
            maxWidthPx = maxArtworkDimensionPx,
            maxHeightPx = maxArtworkDimensionPx,
        )
    },
    private val bitmapDecoder: (ByteArray) -> Bitmap? = { bytes ->
        MonochromeLuminanceConverter.decodeSampledRgb565(
            bytes = bytes,
            maxWidthPx = maxArtworkDimensionPx,
            maxHeightPx = maxArtworkDimensionPx,
        )
    },
    private val thumbnailImageTranscoder: (ByteArray) -> ByteArray? = { raw ->
        MonochromeLuminanceConverter.transcodeToMonochromePng(
            encodedImage = raw,
            maxWidthPx = THUMBNAIL_ARTWORK_DIMENSION_PX,
            maxHeightPx = THUMBNAIL_ARTWORK_DIMENSION_PX,
        )
    },
    private val thumbnailColorImageTranscoder: (ByteArray) -> ByteArray? = { raw ->
        MonochromeLuminanceConverter.transcodeToColorPng(
            encodedImage = raw,
            maxWidthPx = THUMBNAIL_ARTWORK_DIMENSION_PX,
            maxHeightPx = THUMBNAIL_ARTWORK_DIMENSION_PX,
        )
    },
    private val thumbnailBitmapDecoder: (ByteArray) -> Bitmap? = { bytes ->
        MonochromeLuminanceConverter.decodeSampledRgb565(
            bytes = bytes,
            maxWidthPx = THUMBNAIL_ARTWORK_DIMENSION_PX,
            maxHeightPx = THUMBNAIL_ARTWORK_DIMENSION_PX,
        )
    },
    private val metadataCompressor: (ByteArray, Boolean) -> ByteArray? = { bytes, colorMode ->
        if (colorMode) {
            MonochromeLuminanceConverter.transcodeToCompressedColor(
                encodedImage = bytes,
                maxWidthPx = METADATA_ARTWORK_DIMENSION_PX,
                maxHeightPx = METADATA_ARTWORK_DIMENSION_PX,
            )
        } else {
            MonochromeLuminanceConverter.transcodeToCompressedMonochrome(
                encodedImage = bytes,
                maxWidthPx = METADATA_ARTWORK_DIMENSION_PX,
                maxHeightPx = METADATA_ARTWORK_DIMENSION_PX,
            )
        }
    },
) {
    // Metadata-only encoded PNG LRU (256 KiB cap) for synchronous MediaMetadata lookup;
    // disk files and the 4 MiB decoded RGB_565 bitmap LRU already back UI rendering.
    private val memoryPngCache = com.epod.eink.storage.BoundedMemoryCache<String, ByteArray>(
        maxBytes = METADATA_PNG_CACHE_MAX_BYTES,
    ) { bytes ->
        bytes.size.coerceAtLeast(1)
    }
    private val failureLock = Any()
    private val failureCooldownUntilMs = LinkedHashMap<String, Long>(64, 0.75f, true)
    private val cache = MonochromeArtworkCache(
        cacheDir = artworkDir,
        ioDispatcher = ioDispatcher,
        colorModeProvider = colorModeProvider,
        bitmapDecoder = bitmapDecoder,
    )

    private fun transcodeForMode(rawBytes: ByteArray, colorMode: Boolean, isPreview: Boolean = false): ByteArray? = when {
        isPreview && colorMode -> thumbnailColorImageTranscoder(rawBytes)
        isPreview -> thumbnailImageTranscoder(rawBytes)
        colorMode -> colorImageTranscoder(rawBytes)
        else -> imageTranscoder(rawBytes)
    }

    private fun putMetadataPngIfSmall(memKey: String, bytes: ByteArray) {
        if (bytes.size <= METADATA_PNG_CACHE_MAX_BYTES) {
            memoryPngCache.put(memKey, bytes)
        }
    }

    fun isInFailureCooldown(
        podcastUuid: String,
        colorMode: Boolean = colorModeProvider(),
        isPreview: Boolean = false,
    ): Boolean {
        if (podcastUuid.isBlank()) return false
        val key = cache.memoryKey(podcastUuid, colorMode, isPreview)
        val now = clockMs()
        return synchronized(failureLock) {
            val until = failureCooldownUntilMs[key] ?: return@synchronized false
            if (now < until) {
                true
            } else {
                failureCooldownUntilMs.remove(key)
                false
            }
        }
    }

    private fun recordFailureCooldown(
        podcastUuid: String,
        colorMode: Boolean,
        permanentNotFound: Boolean,
        isPreview: Boolean = false,
    ) {
        val key = cache.memoryKey(podcastUuid, colorMode, isPreview)
        val durationMs = if (permanentNotFound) PERMANENT_FAILURE_COOLDOWN_MS else TRANSIENT_FAILURE_COOLDOWN_MS
        val until = clockMs() + durationMs
        synchronized(failureLock) {
            failureCooldownUntilMs[key] = until
            while (failureCooldownUntilMs.size > MAX_FAILURE_COOLDOWN_ENTRIES) {
                val eldestKey = failureCooldownUntilMs.entries.firstOrNull()?.key ?: break
                failureCooldownUntilMs.remove(eldestKey)
            }
        }
    }

    private fun clearFailureCooldownFor(
        podcastUuid: String,
        colorMode: Boolean,
        isPreview: Boolean = false,
    ) {
        val key = cache.memoryKey(podcastUuid, colorMode, isPreview)
        synchronized(failureLock) {
            failureCooldownUntilMs.remove(key)
        }
    }

    fun clearFailureCooldowns() {
        synchronized(failureLock) {
            failureCooldownUntilMs.clear()
        }
    }

    fun trimMemory(level: Int) {
        cache.trimMemory(level)
        if (level >= ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW) {
            memoryPngCache.clear()
        }
    }

    /**
     * Non-blocking synchronous RAM cache lookup for immediate playback/UI switching without IO dispatch.
     */
    fun getCachedPngBytesOrNull(podcastUuid: String): ByteArray? {
        if (podcastUuid.isBlank()) return null
        return memoryPngCache.get(cache.memoryKey(podcastUuid))
    }

    /**
     * Pure RAM-only `O(1)` bitmap cache lookup safe to call synchronously on `Dispatchers.Main`
     * (zero disk I/O and zero `BitmapFactory` decoding).
     */
    fun peekCachedBitmapOrNull(podcastUuid: String): Bitmap? =
        cache.peekCachedBitmapOrNull(podcastUuid)

    /**
     * Pure RAM-only `O(1)` lookup for `200px` grid/list podcast thumbnails.
     */
    fun peekCachedThumbnailOrNull(podcastUuid: String): Bitmap? =
        cache.peekCachedBitmapOrNull(podcastUuid, isPreview = true)

    /**
     * Pre-loads an already disk-cached podcast cover into RAM during background startup warmup
     * (zero network calls) so frame 1 of NowPlayingScreen renders the cover art without a monogram flash.
     */
    fun warmDiskCachedBitmapIfPresent(podcastUuid: String): Bitmap? =
        cache.warmDiskCachedBitmapIfPresent(
            cacheKey = podcastUuid,
            onDiskBytesLoaded = { memKey, bytes -> putMetadataPngIfSmall(memKey, bytes) },
        )

    fun hasCachedArtworkForCurrentMode(podcastUuid: String): Boolean {
        if (podcastUuid.isBlank()) return false
        return cache.isValidDiskFile(cache.cachedFileFor(podcastUuid, colorModeProvider()))
    }

    fun hasCachedThumbnailForCurrentMode(podcastUuid: String): Boolean {
        if (podcastUuid.isBlank()) return false
        return cache.isValidDiskFile(cache.cachedFileFor(podcastUuid, colorModeProvider(), isPreview = true))
    }

    suspend fun getArtworkPngBytes(
        podcastUuid: String,
        fallbackUrl: String? = null,
    ): ByteArray? = getArtworkPngBytesWithExactMatch(
        podcastUuid = podcastUuid,
        fallbackUrl = fallbackUrl,
        colorMode = colorModeProvider(),
    )?.first

    suspend fun getMediaMetadataArtworkBytes(
        podcastUuid: String,
        fallbackUrl: String? = null,
        maxBytes: Int = AudioPlayerController.MAX_MEDIA_METADATA_ARTWORK_BYTES,
    ): ByteArray? = withContext(ioDispatcher) {
        val bytes = getArtworkPngBytes(podcastUuid, fallbackUrl) ?: return@withContext null
        if (bytes.size <= maxBytes) return@withContext bytes
        val compressed = metadataCompressor(bytes, colorModeProvider()) ?: return@withContext null
        compressed.takeIf { it.isNotEmpty() && it.size <= maxBytes }
    }

    private suspend fun getArtworkPngBytesWithExactMatch(
        podcastUuid: String,
        fallbackUrl: String?,
        colorMode: Boolean,
    ): Pair<ByteArray, Boolean>? = cache.getOrFetchBytesWithModeMatch(
        cacheKey = podcastUuid,
        colorMode = colorMode,
        peekMemoryBytes = { key -> memoryPngCache.get(key) },
        onExactBytesLoaded = { key, bytes -> putMetadataPngIfSmall(key, bytes) },
    ) { mode, expectedGen ->
        if (isInFailureCooldown(podcastUuid, mode)) {
            return@getOrFetchBytesWithModeMatch null
        }

        val urls = buildList {
            if (maxArtworkDimensionPx > KOMPAKT_ARTWORK_DIMENSION_PX) {
                add(api.podcastArtworkUrl(podcastUuid, size = 960))
            }
            add(api.podcastArtworkUrl(podcastUuid, size = 480))
            if (!fallbackUrl.isNullOrBlank()) add(fallbackUrl)
            add(api.podcastArtworkUrl(podcastUuid, size = 200))
            add(api.podcastArtworkJpegUrl(podcastUuid, size = 400))
        }.distinct()

        var sawNetworkFailure = false
        var allNotFound = true
        for (url in urls) {
            if (!cache.isGenerationCurrent(expectedGen)) return@getOrFetchBytesWithModeMatch null
            val fetchResult = MonochromeArtworkCache.runCatchingCancellable {
                api.fetchRawBytes(url)
            }
            val rawBytes = fetchResult.getOrNull()
            if (rawBytes != null && rawBytes.isNotEmpty() && rawBytes.size <= MAX_IMAGE_DOWNLOAD_BYTES) {
                val transcodedPng = transcodeForMode(rawBytes, mode)
                if (transcodedPng != null && transcodedPng.isNotEmpty()) {
                    clearFailureCooldownFor(podcastUuid, mode)
                    return@getOrFetchBytesWithModeMatch transcodedPng
                }
                allNotFound = false
            } else if (fetchResult.isFailure) {
                sawNetworkFailure = true
                val msg = fetchResult.exceptionOrNull()?.message.orEmpty()
                if (!msg.contains("HTTP 404") && msg.trim() != "404") {
                    allNotFound = false
                }
            } else {
                allNotFound = false
            }
        }
        if (sawNetworkFailure && cache.isGenerationCurrent(expectedGen)) {
            recordFailureCooldown(podcastUuid, mode, permanentNotFound = allNotFound)
        }
        null
    }

    suspend fun getArtworkBitmap(
        podcastUuid: String,
        fallbackUrl: String? = null,
    ): Bitmap? {
        val expectedGen = cache.currentGeneration()
        return withContext(ioDispatcher) {
            if (podcastUuid.isBlank() || !cache.isGenerationCurrent(expectedGen)) return@withContext null
            val colorMode = colorModeProvider()
            val key = cache.memoryKey(podcastUuid, colorMode)
            cache.memoryBitmapCache.get(key)?.let { return@withContext it }
            val (pngBytes, isExactModeMatch) = getArtworkPngBytesWithExactMatch(
                podcastUuid = podcastUuid,
                fallbackUrl = fallbackUrl,
                colorMode = colorMode,
            ) ?: return@withContext null
            cache.decodeAndCacheBitmap(
                memKey = key,
                expectedGeneration = expectedGen,
                isExactModeMatch = isExactModeMatch,
                bytes = pngBytes,
            )?.let { return@withContext it }

            if (!isExactModeMatch || !cache.isGenerationCurrent(expectedGen)) {
                return@withContext null
            }

            // Self-heal corrupt or undecodable active-mode disk/RAM entries while preserving valid sibling art.
            cache.removeModeEntry(podcastUuid, colorMode) { removedKey ->
                memoryPngCache.retainIf { it != removedKey }
            }
            if (!cache.isGenerationCurrent(expectedGen)) return@withContext null
            val (retriedBytes, retriedExactMatch) = getArtworkPngBytesWithExactMatch(
                podcastUuid = podcastUuid,
                fallbackUrl = fallbackUrl,
                colorMode = colorMode,
            ) ?: return@withContext null
            cache.decodeAndCacheBitmap(
                memKey = key,
                expectedGeneration = expectedGen,
                isExactModeMatch = retriedExactMatch,
                bytes = retriedBytes,
            )
        }
    }

    private suspend fun getThumbnailPngBytesWithExactMatch(
        podcastUuid: String,
        fallbackUrl: String?,
        colorMode: Boolean,
    ): Pair<ByteArray, Boolean>? = cache.getOrFetchBytesWithModeMatch(
        cacheKey = podcastUuid,
        colorMode = colorMode,
        isPreview = true,
    ) { mode, expectedGen ->
        if (isInFailureCooldown(podcastUuid, mode, isPreview = true)) {
            return@getOrFetchBytesWithModeMatch null
        }

        val urls = buildList {
            add(api.podcastArtworkUrl(podcastUuid, size = THUMBNAIL_ARTWORK_DIMENSION_PX))
            if (!fallbackUrl.isNullOrBlank()) add(fallbackUrl)
            add(api.podcastArtworkJpegUrl(podcastUuid, size = THUMBNAIL_ARTWORK_DIMENSION_PX))
            add(api.podcastArtworkUrl(podcastUuid, size = KOMPAKT_ARTWORK_DIMENSION_PX))
        }.distinct()

        var sawNetworkFailure = false
        var allNotFound = true
        for (url in urls) {
            if (!cache.isGenerationCurrent(expectedGen)) return@getOrFetchBytesWithModeMatch null
            val fetchResult = MonochromeArtworkCache.runCatchingCancellable {
                api.fetchRawBytes(url)
            }
            val rawBytes = fetchResult.getOrNull()
            if (rawBytes != null && rawBytes.isNotEmpty() && rawBytes.size <= MAX_IMAGE_DOWNLOAD_BYTES) {
                val transcodedPng = transcodeForMode(rawBytes, mode, isPreview = true)
                if (transcodedPng != null && transcodedPng.isNotEmpty()) {
                    clearFailureCooldownFor(podcastUuid, mode, isPreview = true)
                    return@getOrFetchBytesWithModeMatch transcodedPng
                }
                allNotFound = false
            } else if (fetchResult.isFailure) {
                sawNetworkFailure = true
                val msg = fetchResult.exceptionOrNull()?.message.orEmpty()
                if (!msg.contains("HTTP 404") && msg.trim() != "404") {
                    allNotFound = false
                }
            } else {
                allNotFound = false
            }
        }
        if (sawNetworkFailure && cache.isGenerationCurrent(expectedGen)) {
            recordFailureCooldown(podcastUuid, mode, permanentNotFound = allNotFound, isPreview = true)
        }
        null
    }

    suspend fun getThumbnailBitmap(
        podcastUuid: String,
        fallbackUrl: String? = null,
    ): Bitmap? {
        val expectedGen = cache.currentGeneration()
        return withContext(ioDispatcher) {
            if (podcastUuid.isBlank() || !cache.isGenerationCurrent(expectedGen)) return@withContext null
            val colorMode = colorModeProvider()
            val key = cache.memoryKey(podcastUuid, colorMode, isPreview = true)
            cache.memoryBitmapCache.get(key)?.let { return@withContext it }
            val (pngBytes, isExactModeMatch) = getThumbnailPngBytesWithExactMatch(
                podcastUuid = podcastUuid,
                fallbackUrl = fallbackUrl,
                colorMode = colorMode,
            ) ?: return@withContext null
            cache.decodeAndCacheBitmap(
                memKey = key,
                expectedGeneration = expectedGen,
                isExactModeMatch = isExactModeMatch,
                bytes = pngBytes,
                decoder = thumbnailBitmapDecoder,
            )?.let { return@withContext it }

            if (!isExactModeMatch || !cache.isGenerationCurrent(expectedGen)) {
                return@withContext null
            }

            cache.removeModeEntry(podcastUuid, colorMode, isPreview = true)
            if (!cache.isGenerationCurrent(expectedGen)) return@withContext null
            val (retriedBytes, retriedExactMatch) = getThumbnailPngBytesWithExactMatch(
                podcastUuid = podcastUuid,
                fallbackUrl = fallbackUrl,
                colorMode = colorMode,
            ) ?: return@withContext null
            cache.decodeAndCacheBitmap(
                memKey = key,
                expectedGeneration = expectedGen,
                isExactModeMatch = retriedExactMatch,
                bytes = retriedBytes,
                decoder = thumbnailBitmapDecoder,
            )
        }
    }

    suspend fun pruneOrphanedArtwork(activePodcastUuids: Set<String>) {
        val allowedStems = activePodcastUuids.mapTo(mutableSetOf()) { com.epod.eink.storage.SafeKey.toSafeFileStem(it) }
        val retainKeyPredicate: (String) -> Boolean = { key ->
            key.removePrefix("thumb:").removePrefix("mono:").removePrefix("color:") in activePodcastUuids
        }
        cache.pruneOrphanedFiles(
            retainMemoryKeyPredicate = retainKeyPredicate,
            retainStemPredicate = { stem -> stem in allowedStems },
            onPrunedLocked = {
                memoryPngCache.retainIf(retainKeyPredicate)
                synchronized(failureLock) {
                    failureCooldownUntilMs.keys.retainAll(retainKeyPredicate)
                }
            },
        )
    }

    suspend fun clearCache() {
        cache.clearCache {
            memoryPngCache.clear()
            clearFailureCooldowns()
        }
    }

    fun cachedFileFor(
        podcastUuid: String,
        colorMode: Boolean = colorModeProvider(),
        isPreview: Boolean = false,
    ): File = cache.cachedFileFor(podcastUuid, colorMode, isPreview)

    companion object {
        const val MAX_ARTWORK_DIMENSION_PX = 960
        const val KOMPAKT_ARTWORK_DIMENSION_PX = 480
        const val THUMBNAIL_ARTWORK_DIMENSION_PX = 200
        const val METADATA_ARTWORK_DIMENSION_PX = 480
        const val METADATA_PNG_CACHE_MAX_BYTES = 256 * 1024
        const val TRANSIENT_FAILURE_COOLDOWN_MS = 5 * 60_000L
        const val PERMANENT_FAILURE_COOLDOWN_MS = 24 * 60 * 60_000L
        private const val MAX_FAILURE_COOLDOWN_ENTRIES = 256
        const val MAX_IMAGE_DOWNLOAD_BYTES = MonochromeArtworkCache.MAX_IMAGE_DOWNLOAD_BYTES
        const val PNG_SUFFIX = MonochromeLuminanceConverter.MONOCHROME_PNG_SUFFIX
        const val COLOR_PNG_SUFFIX = MonochromeLuminanceConverter.COLOR_PNG_SUFFIX
    }
}
