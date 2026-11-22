package com.epod.podcasts.data

import android.graphics.Bitmap
import com.epod.eink.artwork.MonochromeArtworkCache
import com.epod.eink.artwork.MonochromeLuminanceConverter
import com.epod.podcasts.api.PocketCastsApi
import java.io.File
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

class MonochromeArtworkRepository(
    private val artworkDir: File,
    private val api: PocketCastsApi,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val colorModeProvider: () -> Boolean = { false },
    private val imageTranscoder: (ByteArray) -> ByteArray? = { raw ->
        MonochromeLuminanceConverter.transcodeToMonochromePng(
            encodedImage = raw,
            maxWidthPx = MAX_ARTWORK_DIMENSION_PX,
            maxHeightPx = MAX_ARTWORK_DIMENSION_PX,
        )
    },
    private val colorImageTranscoder: (ByteArray) -> ByteArray? = { raw ->
        MonochromeLuminanceConverter.transcodeToColorPng(
            encodedImage = raw,
            maxWidthPx = MAX_ARTWORK_DIMENSION_PX,
            maxHeightPx = MAX_ARTWORK_DIMENSION_PX,
        )
    },
    private val bitmapDecoder: (ByteArray) -> Bitmap? = { bytes ->
        MonochromeLuminanceConverter.decodeSampledRgb565(
            bytes = bytes,
            maxWidthPx = MAX_ARTWORK_DIMENSION_PX,
            maxHeightPx = MAX_ARTWORK_DIMENSION_PX,
        )
    },
) {
    private val memoryPngCache = com.epod.eink.storage.BoundedMemoryCache<String, ByteArray>(maxBytes = 2 * 1024 * 1024) { bytes ->
        bytes.size.coerceAtLeast(1)
    }
    private val cache = MonochromeArtworkCache(
        cacheDir = artworkDir,
        ioDispatcher = ioDispatcher,
        colorModeProvider = colorModeProvider,
        bitmapDecoder = bitmapDecoder,
    )

    private fun transcodeForMode(rawBytes: ByteArray, colorMode: Boolean): ByteArray? =
        if (colorMode) colorImageTranscoder(rawBytes) else imageTranscoder(rawBytes)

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
     * Pre-loads an already disk-cached podcast cover into RAM during background startup warmup
     * (zero network calls) so frame 1 of NowPlayingScreen renders the cover art without a monogram flash.
     */
    fun warmDiskCachedBitmapIfPresent(podcastUuid: String): Bitmap? =
        cache.warmDiskCachedBitmapIfPresent(
            cacheKey = podcastUuid,
            onDiskBytesLoaded = { memKey, bytes -> memoryPngCache.put(memKey, bytes) },
        )

    suspend fun getArtworkPngBytes(
        podcastUuid: String,
        fallbackUrl: String? = null,
    ): ByteArray? = getArtworkPngBytesWithExactMatch(
        podcastUuid = podcastUuid,
        fallbackUrl = fallbackUrl,
        colorMode = colorModeProvider(),
    )?.first

    private suspend fun getArtworkPngBytesWithExactMatch(
        podcastUuid: String,
        fallbackUrl: String?,
        colorMode: Boolean,
    ): Pair<ByteArray, Boolean>? = cache.getOrFetchBytesWithModeMatch(
        cacheKey = podcastUuid,
        colorMode = colorMode,
        peekMemoryBytes = { key -> memoryPngCache.get(key) },
        onExactBytesLoaded = { key, bytes -> memoryPngCache.put(key, bytes) },
    ) { mode, expectedGen ->
        val urls = buildList {
            add(api.podcastArtworkUrl(podcastUuid, size = 960))
            add(api.podcastArtworkUrl(podcastUuid, size = 480))
            if (!fallbackUrl.isNullOrBlank()) add(fallbackUrl)
            add(api.podcastArtworkUrl(podcastUuid, size = 200))
        }.distinct()

        for (url in urls) {
            if (!cache.isGenerationCurrent(expectedGen)) return@getOrFetchBytesWithModeMatch null
            val rawBytes = MonochromeArtworkCache.runCatchingCancellable {
                api.fetchRawBytes(url)
            }.getOrNull()
            if (rawBytes != null && rawBytes.isNotEmpty() && rawBytes.size <= MAX_IMAGE_DOWNLOAD_BYTES) {
                val transcodedPng = transcodeForMode(rawBytes, mode)
                if (transcodedPng != null && transcodedPng.isNotEmpty()) {
                    return@getOrFetchBytesWithModeMatch transcodedPng
                }
            }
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
            )
        }
    }

    suspend fun pruneOrphanedArtwork(activePodcastUuids: Set<String>) {
        val allowedStems = activePodcastUuids.mapTo(mutableSetOf()) { com.epod.eink.storage.SafeKey.toSafeFileStem(it) }
        val retainKeyPredicate: (String) -> Boolean = { key ->
            key.removePrefix("mono:").removePrefix("color:") in activePodcastUuids
        }
        cache.pruneOrphanedFiles(
            retainMemoryKeyPredicate = retainKeyPredicate,
            retainStemPredicate = { stem -> stem in allowedStems },
            onPrunedLocked = { memoryPngCache.retainIf(retainKeyPredicate) },
        )
    }

    suspend fun clearCache() {
        cache.clearCache {
            memoryPngCache.clear()
        }
    }

    fun cachedFileFor(podcastUuid: String, colorMode: Boolean = colorModeProvider()): File =
        cache.cachedFileFor(podcastUuid, colorMode)

    companion object {
        const val MAX_ARTWORK_DIMENSION_PX = 960
        const val MAX_IMAGE_DOWNLOAD_BYTES = MonochromeArtworkCache.MAX_IMAGE_DOWNLOAD_BYTES
        const val PNG_SUFFIX = MonochromeLuminanceConverter.MONOCHROME_PNG_SUFFIX
        const val COLOR_PNG_SUFFIX = MonochromeLuminanceConverter.COLOR_PNG_SUFFIX

        fun stripArtworkSuffix(name: String): String? =
            MonochromeArtworkCache.stripTranscodedPngSuffix(name)
    }
}
