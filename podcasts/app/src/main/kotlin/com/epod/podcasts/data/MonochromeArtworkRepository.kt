package com.epod.podcasts.data

import android.graphics.Bitmap
import com.epod.eink.artwork.MonochromeLuminanceConverter
import com.epod.eink.storage.BoundedMemoryCache
import com.epod.eink.storage.SafeKey
import com.epod.podcasts.api.PocketCastsApi
import java.io.File
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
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
    private val fetchMutex = Mutex()
    private val memoryPngCache = BoundedMemoryCache<String, ByteArray>(maxBytes = 2 * 1024 * 1024) { bytes ->
        bytes.size.coerceAtLeast(1)
    }
    private val memoryBitmapCache = BoundedMemoryCache<String, Bitmap>(maxBytes = 4 * 1024 * 1024) { bmp ->
        runCatching { bmp.allocationByteCount }.getOrDefault(0).coerceAtLeast(1)
    }

    private fun suffixFor(colorMode: Boolean): String =
        if (colorMode) COLOR_PNG_SUFFIX else PNG_SUFFIX

    private fun memKey(podcastUuid: String, colorMode: Boolean = colorModeProvider()): String =
        if (colorMode) "color:$podcastUuid" else "mono:$podcastUuid"

    private fun transcodeForMode(rawBytes: ByteArray, colorMode: Boolean): ByteArray? =
        if (colorMode) colorImageTranscoder(rawBytes) else imageTranscoder(rawBytes)

    /**
     * Non-blocking synchronous RAM cache lookup for immediate playback/UI switching without IO dispatch.
     */
    fun getCachedPngBytesOrNull(podcastUuid: String): ByteArray? {
        if (podcastUuid.isBlank()) return null
        return memoryPngCache.get(memKey(podcastUuid))
    }

    /**
     * Pure RAM-only `O(1)` bitmap cache lookup safe to call synchronously on `Dispatchers.Main`
     * (zero disk I/O and zero `BitmapFactory` decoding).
     */
    fun peekCachedBitmapOrNull(podcastUuid: String): Bitmap? {
        if (podcastUuid.isBlank()) return null
        return memoryBitmapCache.get(memKey(podcastUuid))
    }

    /**
     * Non-blocking synchronous RAM bitmap lookup so switching episodes of cached podcasts never flashes null.
     */
    fun getCachedBitmapOrNull(podcastUuid: String): Bitmap? {
        if (podcastUuid.isBlank()) return null
        val key = memKey(podcastUuid)
        memoryBitmapCache.get(key)?.let { return it }
        val pngBytes = memoryPngCache.get(key) ?: return null
        val decoded = bitmapDecoder(pngBytes) ?: return null
        memoryBitmapCache.put(key, decoded)
        return decoded
    }

    /**
     * Pre-loads an already disk-cached podcast cover into RAM during background startup warmup
     * (zero network calls) so frame 1 of NowPlayingScreen renders the cover art without a monogram flash.
     */
    fun warmDiskCachedBitmapIfPresent(podcastUuid: String): Bitmap? {
        if (podcastUuid.isBlank()) return null
        val colorMode = colorModeProvider()
        val key = memKey(podcastUuid, colorMode)
        memoryBitmapCache.get(key)?.let { return it }
        val cachedFile = cachedFileFor(podcastUuid, colorMode)
        if (!cachedFile.exists() || cachedFile.length() <= 0L) return null
        val diskBytes = runCatching { cachedFile.readBytes() }.getOrNull() ?: return null
        if (diskBytes.isEmpty()) return null
        memoryPngCache.put(key, diskBytes)
        val decoded = bitmapDecoder(diskBytes) ?: return null
        memoryBitmapCache.put(key, decoded)
        return decoded
    }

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
    ): Pair<ByteArray, Boolean>? = withContext(ioDispatcher) {
        if (podcastUuid.isBlank()) return@withContext null
        val key = memKey(podcastUuid, colorMode)
        memoryPngCache.get(key)?.let { return@withContext it to true }

        val cachedFile = cachedFileFor(podcastUuid, colorMode)
        if (cachedFile.exists() && cachedFile.length() > 0L) {
            val diskBytes = runCatching { cachedFile.readBytes() }.getOrNull()
            if (diskBytes != null && diskBytes.isNotEmpty()) {
                memoryPngCache.put(key, diskBytes)
                return@withContext diskBytes to true
            }
        }

        fetchMutex.withLock {
            memoryPngCache.get(key)?.let { return@withLock it to true }
            if (cachedFile.exists() && cachedFile.length() > 0L) {
                val diskBytes = runCatching { cachedFile.readBytes() }.getOrNull()
                if (diskBytes != null && diskBytes.isNotEmpty()) {
                    memoryPngCache.put(key, diskBytes)
                    return@withLock diskBytes to true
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
                    val transcodedPng = transcodeForMode(rawBytes, colorMode)
                    if (transcodedPng != null && transcodedPng.isNotEmpty()) {
                        SafeKey.writeBytesAtomically(cachedFile, transcodedPng)
                        memoryPngCache.put(key, transcodedPng)
                        return@withLock transcodedPng to true
                    }
                }
            }

            // Offline fallback: serve sibling artwork if already cached on disk without poisoning active mode cache
            val fallbackSibling = cachedFileFor(podcastUuid, !colorMode)
            if (fallbackSibling.exists() && fallbackSibling.length() > 0L) {
                val siblingBytes = runCatching { fallbackSibling.readBytes() }.getOrNull()
                if (siblingBytes != null && siblingBytes.isNotEmpty()) {
                    return@withLock siblingBytes to false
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
        val colorMode = colorModeProvider()
        val key = memKey(podcastUuid, colorMode)
        memoryBitmapCache.get(key)?.let { return@withContext it }
        val (pngBytes, isExactModeMatch) = getArtworkPngBytesWithExactMatch(
            podcastUuid = podcastUuid,
            fallbackUrl = fallbackUrl,
            colorMode = colorMode,
        ) ?: return@withContext null
        val decoded = bitmapDecoder(pngBytes) ?: return@withContext null
        if (isExactModeMatch) {
            memoryBitmapCache.put(key, decoded)
        }
        decoded
    }

    suspend fun pruneOrphanedArtwork(activePodcastUuids: Set<String>) = withContext(ioDispatcher) {
        fetchMutex.withLock {
            memoryPngCache.retainIf { key ->
                key.removePrefix("mono:").removePrefix("color:") in activePodcastUuids
            }
            memoryBitmapCache.retainIf { key ->
                key.removePrefix("mono:").removePrefix("color:") in activePodcastUuids
            }
            val allowedStems = activePodcastUuids.mapTo(mutableSetOf()) { SafeKey.toSafeFileStem(it) }
            val files = artworkDir.listFiles() ?: return@withLock
            for (file in files) {
                val stem = stripArtworkSuffix(file.name)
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

    fun cachedFileFor(podcastUuid: String, colorMode: Boolean = colorModeProvider()): File =
        SafeKey.resolveChildFile(artworkDir, podcastUuid, suffixFor(colorMode))

    companion object {
        const val MAX_ARTWORK_DIMENSION_PX = 960
        const val PNG_SUFFIX = MonochromeLuminanceConverter.MONOCHROME_PNG_SUFFIX
        const val COLOR_PNG_SUFFIX = MonochromeLuminanceConverter.COLOR_PNG_SUFFIX

        fun stripArtworkSuffix(name: String): String? = when {
            name.endsWith(COLOR_PNG_SUFFIX) -> name.removeSuffix(COLOR_PNG_SUFFIX)
            name.endsWith(PNG_SUFFIX) -> name.removeSuffix(PNG_SUFFIX)
            else -> null
        }
    }
}
