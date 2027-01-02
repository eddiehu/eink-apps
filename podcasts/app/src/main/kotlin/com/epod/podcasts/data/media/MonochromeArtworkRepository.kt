package com.epod.podcasts.data.media

import android.content.ComponentCallbacks2
import android.graphics.Bitmap
import com.epod.eink.artwork.MonochromeArtworkCache
import com.epod.eink.artwork.MonochromeLuminanceConverter
import com.epod.eink.system.NetworkMonitor
import com.epod.podcasts.api.ConditionalFetchResult
import com.epod.podcasts.api.PocketCastsApi
import com.epod.podcasts.playback.AudioPlayerController
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import com.epod.podcasts.data.db.ArtworkCacheMetaEntity

interface ArtworkCacheMetadataStore {
    suspend fun get(podcastUuid: String): ArtworkCacheMetaEntity?
    suspend fun upsert(meta: ArtworkCacheMetaEntity)
    suspend fun clear()
}

class MonochromeArtworkRepository(
    private val artworkDir: File,
    private val api: PocketCastsApi,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val colorModeProvider: () -> Boolean = { false },
    private val maxArtworkDimensionPx: Int = MAX_ARTWORK_DIMENSION_PX,
    private val thumbnailArtworkDimensionPx: Int = THUMBNAIL_ARTWORK_DIMENSION_PX,
    maxMemoryBitmapBytes: Int = MonochromeArtworkCache.DEFAULT_MEMORY_BITMAP_CACHE_BYTES,
    previewSuffixTag: String = defaultPreviewSuffixTag(thumbnailArtworkDimensionPx),
    private val clockMs: () -> Long = { System.currentTimeMillis() },
    private val isLoggedInProvider: () -> Boolean = { true },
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
            maxWidthPx = thumbnailArtworkDimensionPx,
            maxHeightPx = thumbnailArtworkDimensionPx,
        )
    },
    private val thumbnailColorImageTranscoder: (ByteArray) -> ByteArray? = { raw ->
        MonochromeLuminanceConverter.transcodeToColorPng(
            encodedImage = raw,
            maxWidthPx = thumbnailArtworkDimensionPx,
            maxHeightPx = thumbnailArtworkDimensionPx,
        )
    },
    private val thumbnailBitmapDecoder: (ByteArray) -> Bitmap? = { bytes ->
        MonochromeLuminanceConverter.decodeSampledRgb565(
            bytes = bytes,
            maxWidthPx = thumbnailArtworkDimensionPx,
            maxHeightPx = thumbnailArtworkDimensionPx,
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
    private val metadataStore: ArtworkCacheMetadataStore? = null,
    private val networkMonitor: NetworkMonitor? = null,
) {
    // Metadata-only encoded PNG LRU (256 KiB cap) for synchronous MediaMetadata lookup;
    // disk files and the decoded RGB_565 bitmap LRU (4 MiB Kompakt / RAM-tiered hi-DPI) already back UI rendering.
    private val memoryPngCache = com.epod.eink.storage.BoundedMemoryCache<String, ByteArray>(
        maxBytes = METADATA_PNG_CACHE_MAX_BYTES,
    ) { bytes ->
        bytes.size.coerceAtLeast(1)
    }
    private val failureLock = Any()
    private val failureCooldownUntilMs = LinkedHashMap<String, Long>(64, 0.75f, true)
    private val thumbnailLoadSemaphore = Semaphore(MAX_CONCURRENT_THUMBNAIL_LOADS)
    private val revalidateSemaphore = Semaphore(MAX_CONCURRENT_ARTWORK_REVALIDATIONS)
    private val metadataMutex = Mutex()
    private val inFlightRevalidations = ConcurrentHashMap.newKeySet<String>()
    private val _artworkVersionFlow = MutableStateFlow(0L)
    val artworkVersionFlow: StateFlow<Long> = _artworkVersionFlow.asStateFlow()
    private val cache = MonochromeArtworkCache(
        cacheDir = artworkDir,
        ioDispatcher = ioDispatcher,
        colorModeProvider = colorModeProvider,
        bitmapDecoder = bitmapDecoder,
        maxMemoryBitmapBytes = maxMemoryBitmapBytes,
        previewSuffixTag = previewSuffixTag,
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
     * Pure RAM-only `O(1)` lookup for grid/list podcast thumbnails.
     */
    fun peekCachedThumbnailOrNull(podcastUuid: String): Bitmap? =
        cache.peekCachedBitmapOrNull(podcastUuid, isPreview = true)

    /**
     * Pre-loads an already disk-cached podcast cover into RAM during background startup warmup
     * (zero network calls) so frame 1 of NowPlayingScreen renders the cover art without a monogram flash.
     */
    fun warmDiskCachedBitmapIfPresent(podcastUuid: String): Bitmap? {
        if (!isLoggedInProvider()) return null
        return cache.warmDiskCachedBitmapIfPresent(
            cacheKey = podcastUuid,
            onDiskBytesLoaded = { memKey, bytes -> putMetadataPngIfSmall(memKey, bytes) },
        )
    }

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
    ): ByteArray? {
        if (!isLoggedInProvider()) return null
        return getPngBytesWithExactMatch(
            podcastUuid = podcastUuid,
            fallbackUrl = fallbackUrl,
            colorMode = colorModeProvider(),
            isPreview = false,
        )?.first
    }

    suspend fun getMediaMetadataArtworkBytes(
        podcastUuid: String,
        fallbackUrl: String? = null,
        maxBytes: Int = AudioPlayerController.MAX_MEDIA_METADATA_ARTWORK_BYTES,
    ): ByteArray? = withContext(ioDispatcher) {
        if (!isLoggedInProvider()) return@withContext null
        val bytes = getArtworkPngBytes(podcastUuid, fallbackUrl) ?: return@withContext null
        if (bytes.size <= maxBytes) return@withContext bytes
        val compressed = metadataCompressor(bytes, colorModeProvider()) ?: return@withContext null
        compressed.takeIf { it.isNotEmpty() && it.size <= maxBytes }
    }

    private suspend fun updateMetadataIfCurrent(
        podcastUuid: String,
        expectedGeneration: Long,
        transform: (existing: ArtworkCacheMetaEntity?) -> ArtworkCacheMetaEntity?,
    ) {
        val store = metadataStore ?: return
        metadataMutex.withLock {
            if (!isLoggedInProvider() || !cache.isGenerationCurrent(expectedGeneration)) {
                return
            }
            MonochromeArtworkCache.runCatchingCancellable {
                val existing = store.get(podcastUuid)
                val next = transform(existing)
                if (next != null && isLoggedInProvider() && cache.isGenerationCurrent(expectedGeneration)) {
                    store.upsert(next)
                }
            }
        }
    }

    private suspend fun getPngBytesWithExactMatch(
        podcastUuid: String,
        fallbackUrl: String?,
        colorMode: Boolean,
        isPreview: Boolean,
    ): Pair<ByteArray, Boolean>? {
        if (!isLoggedInProvider()) return null
        var fetchedEtag: String? = null
        var fetchedLastModified: String? = null
        var fetchedExpectedGen: Long? = null
        var didFetchFromNetwork = false
        val result = cache.getOrFetchBytesWithModeMatch(
            cacheKey = podcastUuid,
            colorMode = colorMode,
            isPreview = isPreview,
            peekMemoryBytes = if (isPreview) null else { key -> memoryPngCache.get(key) },
            onExactBytesLoaded = if (isPreview) null else { key, bytes -> putMetadataPngIfSmall(key, bytes) },
        ) { mode, expectedGen ->
            if (!isLoggedInProvider() || !cache.isGenerationCurrent(expectedGen)) {
                return@getOrFetchBytesWithModeMatch null
            }
            if (isInFailureCooldown(podcastUuid, mode, isPreview = isPreview)) {
                return@getOrFetchBytesWithModeMatch null
            }

            val urls = buildList {
                if (isPreview) {
                    add(api.podcastArtworkUrl(podcastUuid, size = thumbnailArtworkDimensionPx))
                    if (!fallbackUrl.isNullOrBlank()) add(fallbackUrl)
                    add(api.podcastArtworkJpegUrl(podcastUuid, size = thumbnailArtworkDimensionPx))
                    add(api.podcastArtworkUrl(podcastUuid, size = KOMPAKT_ARTWORK_DIMENSION_PX))
                    add(api.podcastArtworkUrl(podcastUuid, size = THUMBNAIL_ARTWORK_DIMENSION_PX))
                } else {
                    if (maxArtworkDimensionPx > KOMPAKT_ARTWORK_DIMENSION_PX) {
                        add(api.podcastArtworkUrl(podcastUuid, size = 960))
                    }
                    add(api.podcastArtworkUrl(podcastUuid, size = 480))
                    if (!fallbackUrl.isNullOrBlank()) add(fallbackUrl)
                    add(api.podcastArtworkUrl(podcastUuid, size = 200))
                    add(api.podcastArtworkJpegUrl(podcastUuid, size = 400))
                }
            }.distinct()

            var sawNetworkFailure = false
            var allNotFound = true
            for (url in urls) {
                currentCoroutineContext().ensureActive()
                if (!isLoggedInProvider() || !cache.isGenerationCurrent(expectedGen)) {
                    return@getOrFetchBytesWithModeMatch null
                }
                val fetchResult = MonochromeArtworkCache.runCatchingCancellable {
                    api.fetchRawBytesConditional(url)
                }
                val conditional = fetchResult.getOrNull()
                val modified = conditional as? ConditionalFetchResult.Modified<ByteArray>
                val rawBytes = modified?.value
                if (rawBytes != null && rawBytes.isNotEmpty() && rawBytes.size <= MAX_IMAGE_DOWNLOAD_BYTES) {
                    val transcodedPng = transcodeForMode(rawBytes, mode, isPreview = isPreview)
                    if (transcodedPng != null && transcodedPng.isNotEmpty()) {
                        if (!isLoggedInProvider() || !cache.isGenerationCurrent(expectedGen)) {
                            return@getOrFetchBytesWithModeMatch null
                        }
                        clearFailureCooldownFor(podcastUuid, mode, isPreview = isPreview)
                        fetchedEtag = modified.etag?.trim()?.takeIf { it.isNotEmpty() }
                        fetchedLastModified = modified.lastModified?.trim()?.takeIf { it.isNotEmpty() }
                        fetchedExpectedGen = expectedGen
                        didFetchFromNetwork = true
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
            if (sawNetworkFailure && isLoggedInProvider() && cache.isGenerationCurrent(expectedGen)) {
                recordFailureCooldown(
                    podcastUuid = podcastUuid,
                    colorMode = mode,
                    permanentNotFound = allNotFound,
                    isPreview = isPreview,
                )
            }
            null
        }
        val gen = fetchedExpectedGen
        if (result != null && result.second && didFetchFromNetwork && gen != null) {
            updateMetadataIfCurrent(
                podcastUuid = podcastUuid,
                expectedGeneration = gen,
            ) { existingMeta ->
                when {
                    existingMeta == null -> ArtworkCacheMetaEntity(
                        podcastUuid = podcastUuid,
                        etag = fetchedEtag,
                        lastModified = fetchedLastModified,
                        checkedAtMs = clockMs(),
                    )
                    !isPreview &&
                        existingMeta.etag == null &&
                        (fetchedEtag != null || (existingMeta.lastModified == null && fetchedLastModified != null)) -> {
                        val preservedCheckedAtMs = if (existingMeta.checkedAtMs > 0L) {
                            existingMeta.checkedAtMs
                        } else {
                            clockMs()
                        }
                        existingMeta.copy(
                            etag = fetchedEtag ?: existingMeta.etag,
                            lastModified = existingMeta.lastModified ?: fetchedLastModified,
                            checkedAtMs = preservedCheckedAtMs,
                        )
                    }
                    else -> null
                }
            }
        }
        return result
    }

    private suspend fun getBitmapForMode(
        podcastUuid: String,
        fallbackUrl: String?,
        isPreview: Boolean,
    ): Bitmap? {
        if (!isLoggedInProvider()) return null
        val expectedGen = cache.currentGeneration()
        return withContext(ioDispatcher) {
            if (podcastUuid.isBlank() || !isLoggedInProvider() || !cache.isGenerationCurrent(expectedGen)) {
                return@withContext null
            }
            val colorMode = colorModeProvider()
            val key = cache.memoryKey(podcastUuid, colorMode, isPreview = isPreview)
            cache.memoryBitmapCache.get(key)?.let { return@withContext it }

            val loadAndDecode: suspend () -> Bitmap? = {
                currentCoroutineContext().ensureActive()
                if (!isLoggedInProvider() || !cache.isGenerationCurrent(expectedGen)) {
                    null
                } else {
                    cache.memoryBitmapCache.get(key) ?: run {
                        val decoder = if (isPreview) thumbnailBitmapDecoder else bitmapDecoder
                        val (pngBytes, isExactModeMatch) = getPngBytesWithExactMatch(
                            podcastUuid = podcastUuid,
                            fallbackUrl = fallbackUrl,
                            colorMode = colorMode,
                            isPreview = isPreview,
                        ) ?: return@run null
                        if (!isLoggedInProvider() || !cache.isGenerationCurrent(expectedGen)) {
                            return@run null
                        }
                        cache.decodeAndCacheBitmap(
                            memKey = key,
                            expectedGeneration = expectedGen,
                            isExactModeMatch = isExactModeMatch,
                            bytes = pngBytes,
                            decoder = decoder,
                        )?.let { return@run it }

                        if (!isExactModeMatch || !isLoggedInProvider() || !cache.isGenerationCurrent(expectedGen)) {
                            return@run null
                        }

                        // Self-heal corrupt or undecodable active-mode disk/RAM entries while preserving valid sibling art.
                        cache.removeModeEntry(
                            cacheKey = podcastUuid,
                            colorMode = colorMode,
                            isPreview = isPreview,
                            onRemovedLocked = if (isPreview) {
                                null
                            } else {
                                { removedKey -> memoryPngCache.retainIf { it != removedKey } }
                            },
                        )
                        if (!isLoggedInProvider() || !cache.isGenerationCurrent(expectedGen)) {
                            return@run null
                        }
                        val (retriedBytes, retriedExactMatch) = getPngBytesWithExactMatch(
                            podcastUuid = podcastUuid,
                            fallbackUrl = fallbackUrl,
                            colorMode = colorMode,
                            isPreview = isPreview,
                        ) ?: return@run null
                        if (!isLoggedInProvider() || !cache.isGenerationCurrent(expectedGen)) {
                            return@run null
                        }
                        cache.decodeAndCacheBitmap(
                            memKey = key,
                            expectedGeneration = expectedGen,
                            isExactModeMatch = retriedExactMatch,
                            bytes = retriedBytes,
                            decoder = decoder,
                        )
                    }
                }
            }

            if (isPreview) {
                thumbnailLoadSemaphore.withPermit { loadAndDecode() }
            } else {
                loadAndDecode()
            }
        }
    }

    suspend fun getArtworkBitmap(
        podcastUuid: String,
        fallbackUrl: String? = null,
    ): Bitmap? = getBitmapForMode(
        podcastUuid = podcastUuid,
        fallbackUrl = fallbackUrl,
        isPreview = false,
    )

    suspend fun getThumbnailBitmap(
        podcastUuid: String,
        fallbackUrl: String? = null,
    ): Bitmap? = getBitmapForMode(
        podcastUuid = podcastUuid,
        fallbackUrl = fallbackUrl,
        isPreview = true,
    )

    /**
     * Foreground-only conditional staleness revalidation (ETag / Last-Modified) for already-cached
     * podcast artwork. Replaces full and/or thumbnail files atomically on HTTP 200 and bumps
     * [artworkVersionFlow]; refreshes `checkedAtMs` without disk writes on HTTP 304.
     */
    suspend fun revalidateArtworkIfStale(
        podcastUuid: String,
        fallbackUrl: String? = null,
        force: Boolean = false,
    ): Boolean = withContext(ioDispatcher) {
        val cleanUuid = podcastUuid.trim()
        if (cleanUuid.isEmpty() || !isLoggedInProvider() || networkMonitor?.isOnline == false) {
            return@withContext false
        }
        val expectedGen = cache.currentGeneration()
        val activeColorMode = colorModeProvider()
        val hasFull = cache.isValidDiskFile(cache.cachedFileFor(cleanUuid, activeColorMode, isPreview = false))
        val hasThumb = cache.isValidDiskFile(cache.cachedFileFor(cleanUuid, activeColorMode, isPreview = true))
        if (!hasFull && !hasThumb) {
            return@withContext false
        }

        val initialMeta = metadataStore?.let { store ->
            MonochromeArtworkCache.runCatchingCancellable { store.get(cleanUuid) }.getOrNull()
        }
        if (!force &&
            initialMeta != null &&
            initialMeta.checkedAtMs > 0L &&
            (clockMs() - initialMeta.checkedAtMs) < ARTWORK_REVALIDATE_TTL_MS
        ) {
            return@withContext false
        }

        if (!inFlightRevalidations.add(cleanUuid)) {
            return@withContext false
        }
        try {
            revalidateSemaphore.withPermit {
                currentCoroutineContext().ensureActive()
                if (!isLoggedInProvider() ||
                    networkMonitor?.isOnline == false ||
                    !cache.isGenerationCurrent(expectedGen)
                ) {
                    return@withPermit false
                }
                val modeNow = colorModeProvider()
                val fullExists = cache.isValidDiskFile(cache.cachedFileFor(cleanUuid, modeNow, isPreview = false))
                val thumbExists = cache.isValidDiskFile(cache.cachedFileFor(cleanUuid, modeNow, isPreview = true))
                if (!fullExists && !thumbExists) {
                    return@withPermit false
                }
                val meta = metadataStore?.let { store ->
                    MonochromeArtworkCache.runCatchingCancellable { store.get(cleanUuid) }.getOrNull()
                }
                if (!force &&
                    meta != null &&
                    meta.checkedAtMs > 0L &&
                    (clockMs() - meta.checkedAtMs) < ARTWORK_REVALIDATE_TTL_MS
                ) {
                    return@withPermit false
                }

                val primaryUrl = if (fullExists) {
                    val reqSize = if (maxArtworkDimensionPx > KOMPAKT_ARTWORK_DIMENSION_PX) 960 else 480
                    api.podcastArtworkUrl(cleanUuid, size = reqSize)
                } else {
                    api.podcastArtworkUrl(cleanUuid, size = thumbnailArtworkDimensionPx)
                }
                val candidateUrls = buildList {
                    add(primaryUrl)
                    fallbackUrl?.trim()?.takeIf { it.isNotEmpty() }?.let(::add)
                }.distinct()

                for (url in candidateUrls) {
                    currentCoroutineContext().ensureActive()
                    if (!isLoggedInProvider() || !cache.isGenerationCurrent(expectedGen)) {
                        return@withPermit false
                    }
                    val result = MonochromeArtworkCache.runCatchingCancellable {
                        api.fetchRawBytesConditional(
                            url = url,
                            etag = meta?.etag,
                            lastModified = meta?.lastModified,
                        )
                    }.getOrNull() ?: continue

                    if (!isLoggedInProvider() || !cache.isGenerationCurrent(expectedGen)) {
                        return@withPermit false
                    }

                    when (result) {
                        is ConditionalFetchResult.NotModified -> {
                            updateMetadataIfCurrent(
                                podcastUuid = cleanUuid,
                                expectedGeneration = expectedGen,
                            ) { existing ->
                                ArtworkCacheMetaEntity(
                                    podcastUuid = cleanUuid,
                                    etag = result.etag?.trim()?.takeIf { it.isNotEmpty() } ?: existing?.etag ?: meta?.etag,
                                    lastModified = result.lastModified?.trim()?.takeIf { it.isNotEmpty() }
                                        ?: existing?.lastModified
                                        ?: meta?.lastModified,
                                    checkedAtMs = clockMs(),
                                )
                            }
                            return@withPermit false
                        }
                        is ConditionalFetchResult.Modified -> {
                            val rawBytes = result.value
                            if (rawBytes.isEmpty() || rawBytes.size > MAX_IMAGE_DOWNLOAD_BYTES) {
                                continue
                            }
                            var anyReplaced = false
                            if (fullExists) {
                                val fullPng = transcodeForMode(rawBytes, modeNow, isPreview = false)
                                if (fullPng != null && fullPng.isNotEmpty()) {
                                    val replaced = cache.replaceModeEntry(
                                        cacheKey = cleanUuid,
                                        colorMode = modeNow,
                                        isPreview = false,
                                        transcodedBytes = fullPng,
                                        expectedGeneration = expectedGen,
                                        onReplacedLocked = { memKey ->
                                            memoryPngCache.retainIf { it != memKey }
                                        },
                                    )
                                    if (replaced) anyReplaced = true
                                }
                            }
                            if (thumbExists) {
                                val thumbPng = transcodeForMode(rawBytes, modeNow, isPreview = true)
                                if (thumbPng != null && thumbPng.isNotEmpty()) {
                                    val replaced = cache.replaceModeEntry(
                                        cacheKey = cleanUuid,
                                        colorMode = modeNow,
                                        isPreview = true,
                                        transcodedBytes = thumbPng,
                                        expectedGeneration = expectedGen,
                                    )
                                    if (replaced) anyReplaced = true
                                }
                            }
                            if (anyReplaced && isLoggedInProvider() && cache.isGenerationCurrent(expectedGen)) {
                                // Remove stale sibling-mode (!modeNow) full & thumbnail entries so mode switching never serves stuck v1 art.
                                if (isLoggedInProvider() && cache.isGenerationCurrent(expectedGen)) {
                                    cache.removeModeEntry(
                                        cacheKey = cleanUuid,
                                        colorMode = !modeNow,
                                        isPreview = false,
                                        onRemovedLocked = { removedKey ->
                                            memoryPngCache.retainIf { it != removedKey }
                                        },
                                    )
                                }
                                if (isLoggedInProvider() && cache.isGenerationCurrent(expectedGen)) {
                                    cache.removeModeEntry(
                                        cacheKey = cleanUuid,
                                        colorMode = !modeNow,
                                        isPreview = true,
                                    )
                                }
                                updateMetadataIfCurrent(
                                    podcastUuid = cleanUuid,
                                    expectedGeneration = expectedGen,
                                ) { existing ->
                                    ArtworkCacheMetaEntity(
                                        podcastUuid = cleanUuid,
                                        etag = result.etag?.trim()?.takeIf { it.isNotEmpty() } ?: existing?.etag ?: meta?.etag,
                                        lastModified = result.lastModified?.trim()?.takeIf { it.isNotEmpty() }
                                            ?: existing?.lastModified
                                            ?: meta?.lastModified,
                                        checkedAtMs = clockMs(),
                                    )
                                }
                                if (isLoggedInProvider() && cache.isGenerationCurrent(expectedGen)) {
                                    _artworkVersionFlow.update { it + 1L }
                                    return@withPermit true
                                }
                            }
                            return@withPermit false
                        }
                    }
                }
                false
            }
        } finally {
            inFlightRevalidations.remove(cleanUuid)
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
        metadataStore?.let { store ->
            metadataMutex.withLock {
                MonochromeArtworkCache.runCatchingCancellable { store.clear() }
            }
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
        const val HI_DPI_THUMBNAIL_ARTWORK_DIMENSION_PX = 480
        const val HI_DPI_MEMORY_BITMAP_CACHE_BYTES = 128 * 1024 * 1024
        const val MID_TIER_HI_DPI_MEMORY_BITMAP_CACHE_BYTES = 64 * 1024 * 1024
        const val LOW_TIER_HI_DPI_MEMORY_BITMAP_CACHE_BYTES = 32 * 1024 * 1024
        const val MIN_HI_DPI_MEMORY_BITMAP_CACHE_BYTES = 16 * 1024 * 1024
        private const val LOW_TIER_RAM_BYTES = 4L * 1024L * 1024L * 1024L
        private const val MID_TIER_RAM_BYTES = 6L * 1024L * 1024L * 1024L
        const val METADATA_ARTWORK_DIMENSION_PX = 480
        const val METADATA_PNG_CACHE_MAX_BYTES = 256 * 1024
        const val MAX_CONCURRENT_THUMBNAIL_LOADS = 4
        const val MAX_CONCURRENT_ARTWORK_REVALIDATIONS = 2
        const val ARTWORK_REVALIDATE_TTL_MS = 7L * 24L * 60L * 60_000L
        const val TRANSIENT_FAILURE_COOLDOWN_MS = 5 * 60_000L
        const val PERMANENT_FAILURE_COOLDOWN_MS = 24 * 60 * 60_000L
        private const val MAX_FAILURE_COOLDOWN_ENTRIES = 256
        const val MAX_IMAGE_DOWNLOAD_BYTES = MonochromeArtworkCache.MAX_IMAGE_DOWNLOAD_BYTES
        const val PNG_SUFFIX = MonochromeLuminanceConverter.MONOCHROME_PNG_SUFFIX
        const val COLOR_PNG_SUFFIX = MonochromeLuminanceConverter.COLOR_PNG_SUFFIX

        fun resolveMemoryBitmapCacheBytes(
            minDisplayDimPx: Int,
            maxHeapBytes: Long = Runtime.getRuntime().maxMemory(),
            totalDeviceRamBytes: Long = 0L,
            isLowRamDevice: Boolean = false,
        ): Int {
            val isKompaktDisplay = minDisplayDimPx in 1..KOMPAKT_ARTWORK_DIMENSION_PX
            if (isKompaktDisplay) {
                return MonochromeArtworkCache.DEFAULT_MEMORY_BITMAP_CACHE_BYTES
            }
            if (isLowRamDevice) {
                return MIN_HI_DPI_MEMORY_BITMAP_CACHE_BYTES
            }
            val tierCap = when {
                totalDeviceRamBytes in 1L until LOW_TIER_RAM_BYTES ->
                    LOW_TIER_HI_DPI_MEMORY_BITMAP_CACHE_BYTES
                totalDeviceRamBytes in LOW_TIER_RAM_BYTES until MID_TIER_RAM_BYTES ->
                    MID_TIER_HI_DPI_MEMORY_BITMAP_CACHE_BYTES
                else -> HI_DPI_MEMORY_BITMAP_CACHE_BYTES
            }.toLong()
            val safeMaxHeap = if (maxHeapBytes > 0L) maxHeapBytes else HI_DPI_MEMORY_BITMAP_CACHE_BYTES.toLong()
            return (safeMaxHeap / 3L)
                .coerceIn(
                    MIN_HI_DPI_MEMORY_BITMAP_CACHE_BYTES.toLong(),
                    tierCap,
                )
                .toInt()
        }

        fun defaultPreviewSuffixTag(thumbnailDimensionPx: Int): String =
            if (thumbnailDimensionPx <= THUMBNAIL_ARTWORK_DIMENSION_PX) {
                MonochromeArtworkCache.DEFAULT_PREVIEW_SUFFIX_TAG
            } else {
                "${MonochromeArtworkCache.DEFAULT_PREVIEW_SUFFIX_TAG}$thumbnailDimensionPx"
            }
    }
}
