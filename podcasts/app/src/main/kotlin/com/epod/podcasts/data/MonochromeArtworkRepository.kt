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
    private val imageTranscoder: (ByteArray) -> ByteArray? = { raw ->
        MonochromeLuminanceConverter.transcodeToMonochromePng(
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
                        SafeKey.writeBytesAtomically(cachedFile, grayscalePng)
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

    companion object {
        const val MAX_ARTWORK_DIMENSION_PX = 960
        private const val PNG_SUFFIX = MonochromeLuminanceConverter.MONOCHROME_PNG_SUFFIX
    }
}
