package com.epod.reader.data.content

import com.epod.eink.artwork.ImageHeaderSniffer
import com.epod.eink.artwork.MonochromeLuminanceConverter
import com.epod.eink.storage.SafeKey
import com.epod.reader.backends.api.AssetDownloader
import com.epod.reader.backends.model.AccountRecord
import com.epod.reader.backends.model.ProviderType
import com.epod.reader.backends.model.TabSlot
import com.epod.reader.engine.model.DocBlock
import com.epod.reader.engine.html.GifFirstFrameExtractor
import com.epod.reader.engine.html.HtmlBlockParser
import com.epod.reader.engine.model.ImageUnavailableReason
import com.epod.reader.engine.html.ResolvedImageAsset
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import com.epod.reader.data.db.DocumentKinds
import com.epod.reader.data.db.DocumentLocations
import com.epod.reader.data.db.ReaderDocumentDao
import com.epod.reader.data.db.ReaderDocumentEntity

/**
 * Owns inline article image caching, Feed `.sm.*` preview/full-res resolution, unmetered Wi-Fi
 * image prefetching with bounded slice-leased raw-byte budgets, and animated media caching for
 * [ContentDownloadManager].
 */
internal class ArticleInlineImageDownloader(
    private val assetDownloader: AssetDownloader,
    private val documentDao: ReaderDocumentDao,
    private val artworkRepository: MonochromeArtworkRepository,
    private val ioDispatcher: CoroutineDispatcher,
    private val animatedMediaCacheDir: File,
    private val maxAnimatedCacheTotalBytes: Long,
    private val nowMs: () -> Long,
    private val canAutoBackfill: () -> Boolean,
    private val screenMetricsProvider: () -> DeviceScreenMetricsPx,
    private val canUpgradeFeedImagesOnWifi: () -> Boolean,
    private val articleHtmlFile: (String) -> File,
    private val articleImagesDir: (String) -> File,
    private val hasValidLocalContent: (ReaderDocumentEntity) -> Boolean,
    private val isGenerationValid: (Long, TabSlot?, Long) -> Boolean,
    private val acquireDocEpoch: (String) -> DocEpochLease,
    private val mutexFor: (String) -> Mutex,
    private val animatedMutexFor: (String) -> Mutex,
    private val animatedCachePruneMutex: Mutex,
    private val currentDownloadGeneration: () -> Long,
    private val currentTabGeneration: (TabSlot) -> Long,
    private val resolveAccountForDoc: (ReaderDocumentEntity) -> AccountRecord? = { null },
) {
    private val rssFeedImagePrefetcher by lazy {
        RssFeedImagePrefetcher(
            downloader = this,
            assetDownloader = assetDownloader,
            artworkRepository = artworkRepository,
            ioDispatcher = ioDispatcher,
            nowMs = nowMs,
            screenMetricsProvider = screenMetricsProvider,
            articleHtmlFile = articleHtmlFile,
            articleImagesDir = articleImagesDir,
            isGenerationValid = isGenerationValid,
            acquireDocEpoch = acquireDocEpoch,
            mutexFor = mutexFor,
            currentDownloadGeneration = currentDownloadGeneration,
            currentTabGeneration = currentTabGeneration,
            resolveAccountForDoc = resolveAccountForDoc,
        )
    }

    private val animatedMediaCache by lazy {
        AnimatedMediaCache(
            assetDownloader = assetDownloader,
            ioDispatcher = ioDispatcher,
            animatedMediaCacheDir = animatedMediaCacheDir,
            maxAnimatedCacheTotalBytes = maxAnimatedCacheTotalBytes,
            nowMs = nowMs,
            animatedMutexFor = animatedMutexFor,
            animatedCachePruneMutex = animatedCachePruneMutex,
            currentDownloadGeneration = currentDownloadGeneration,
        )
    }

    fun isRssFeedArticle(doc: ReaderDocumentEntity): Boolean =
        doc.resolvedTabSlot == TabSlot.FEED &&
            doc.kind == DocumentKinds.ARTICLE &&
            doc.providerId != ProviderType.READWISE.id

    fun targetFullResInlineDims(doc: ReaderDocumentEntity?): Pair<Int, Int> {
        val metrics = screenMetricsProvider()
        return metrics.fullResInlineWidthPx to metrics.fullResInlineHeightPx
    }

    fun feedImagePrefetchMarkerFile(docId: String, colorMode: Boolean): File =
        File(
            articleImagesDir(docId),
            if (colorMode) {
                ContentDownloadManager.FEED_PREFETCH_MARKER_COLOR
            } else {
                ContentDownloadManager.FEED_PREFETCH_MARKER_MONO
            },
        )

    fun hasFeedImagePrefetchMarker(docId: String, colorMode: Boolean): Boolean {
        val marker = feedImagePrefetchMarkerFile(docId, colorMode)
        return marker.exists() && marker.length() > 0L
    }

    fun resolveCachedInlineImageFile(docId: String, imageUrl: String): File? {
        val imgDir = articleImagesDir(docId)
        val imgDirCanonical = imgDir.canonicalFile
        val urlStem = safeImageStem(imgDir, imgDirCanonical, imageUrl) ?: return null
        val colorMode = artworkRepository.isColorMode
        val candidates = arrayOf(
            File(imgDir, "$urlStem${artworkRepository.pngSuffixFor(colorMode)}"),
            File(imgDir, "$urlStem${artworkRepository.previewSuffixFor(colorMode)}"),
            File(imgDir, "$urlStem${artworkRepository.pngSuffixFor(!colorMode)}"),
            File(imgDir, "$urlStem${artworkRepository.previewSuffixFor(!colorMode)}"),
        )
        for (candidate in candidates) {
            if (candidate.exists() && candidate.length() > 0L) {
                return candidate
            }
        }
        return null
    }

    fun resolveCachedArticleImage(docId: String, rawSrc: String): ResolvedImageAsset? {
        val trimmed = rawSrc.trim()
        if (!isSupportedHttpMediaUrl(trimmed, ContentDownloadManager.MAX_IMAGE_URL_CHARS)) return null
        val imgFile = resolveCachedInlineImageFile(docId, trimmed) ?: return null
        val dims = ImageHeaderSniffer.sniffFile(imgFile)
        val hasAnimatedMarker = runCatching {
            SafeKey.resolveChildFile(
                articleImagesDir(docId),
                trimmed,
                ContentDownloadManager.ANIMATED_MARKER_SUFFIX,
            ).exists()
        }.getOrDefault(false)
        return ResolvedImageAsset(
            resolvedSrc = trimmed,
            localPath = imgFile.absolutePath,
            intrinsicWidth = dims?.first ?: 0,
            intrinsicHeight = dims?.second ?: 0,
            isAnimated = hasAnimatedMarker || GifFirstFrameExtractor.isLikelyAnimatedUrl(trimmed),
        )
    }

    fun resolveArticleImageForDisplay(
        docId: String,
        rawSrc: String,
        seenRemoteUrls: MutableSet<String>? = null,
    ): ResolvedImageAsset {
        val trimmed = rawSrc.trim()
        if (!isSupportedHttpMediaUrl(trimmed, ContentDownloadManager.MAX_IMAGE_URL_CHARS)) {
            return ResolvedImageAsset(
                resolvedSrc = trimmed,
                localPath = null,
                isAnimated = GifFirstFrameExtractor.isLikelyAnimatedUrl(trimmed),
                unavailableReason = ImageUnavailableReason.UNAVAILABLE,
            )
        }
        val cached = resolveCachedArticleImage(docId, trimmed)
        if (cached != null) {
            if (seenRemoteUrls != null &&
                trimmed !in seenRemoteUrls &&
                seenRemoteUrls.size < ContentDownloadManager.MAX_INLINE_IMAGES_PER_ARTICLE
            ) {
                seenRemoteUrls.add(trimmed)
            }
            return cached
        }
        if (seenRemoteUrls != null && trimmed !in seenRemoteUrls) {
            if (seenRemoteUrls.size >= ContentDownloadManager.MAX_INLINE_IMAGES_PER_ARTICLE) {
                return ResolvedImageAsset(
                    resolvedSrc = trimmed,
                    localPath = null,
                    isAnimated = GifFirstFrameExtractor.isLikelyAnimatedUrl(trimmed),
                    unavailableReason = ImageUnavailableReason.UNAVAILABLE,
                )
            }
            seenRemoteUrls.add(trimmed)
        }
        val failMarkerFile = runCatching {
            SafeKey.resolveChildFile(
                articleImagesDir(docId),
                trimmed,
                ContentDownloadManager.INLINE_FAIL_MARKER_SUFFIX,
            )
        }.getOrNull()
        val reason = if (failMarkerFile != null && hasFreshFailureMarker(failMarkerFile)) {
            ImageUnavailableReason.DOWNLOAD_FAILED
        } else {
            ImageUnavailableReason.NOT_CACHED
        }
        return ResolvedImageAsset(
            resolvedSrc = trimmed,
            localPath = null,
            isAnimated = GifFirstFrameExtractor.isLikelyAnimatedUrl(trimmed),
            unavailableReason = reason,
        )
    }

    fun hasFreshInlineFailureMarkers(docId: String): Boolean {
        val imgDir = articleImagesDir(docId)
        val files = imgDir.listFiles() ?: return false
        val now = nowMs()
        return files.any { file ->
            file.isFile &&
                file.name.endsWith(ContentDownloadManager.INLINE_FAIL_MARKER_SUFFIX) &&
                hasFreshFailureMarker(file, now)
        }
    }

    fun canAutoBackfillNow(): Boolean = canAutoBackfill()

    /** Inline images + embed-card thumbnails (http(s) only), deduped and capped per article. */
    fun collectRemoteInlineImageUrls(blocks: List<DocBlock>): List<String> =
        blocks.asSequence()
            .mapNotNull { block ->
                when (block) {
                    is DocBlock.ImageBlock -> block.src
                    is DocBlock.EmbedBlock -> block.thumbnailSrc
                    else -> null
                }
            }
            .map { it.trim() }
            .filter { isSupportedHttpMediaUrl(it, ContentDownloadManager.MAX_IMAGE_URL_CHARS) }
            .distinct()
            .take(ContentDownloadManager.MAX_INLINE_IMAGES_PER_ARTICLE)
            .toList()

    fun isLiveRowWritableForInlineHtml(
        doc: ReaderDocumentEntity,
        liveRow: ReaderDocumentEntity?,
        isFullText: Boolean,
        requireExistingRow: Boolean = false,
        skipIfAlreadyDownloaded: Boolean = false,
    ): Boolean {
        if (requireExistingRow && liveRow == null) return false
        if (liveRow == null) return true
        if (liveRow.location == DocumentLocations.ARCHIVE) return false
        if (doc.resolvedTabSlot == TabSlot.FEED && liveRow.tabSlot == TabSlot.LATER.name) return false
        if (liveRow.isFullTextFetched && !isFullText) return false
        if (skipIfAlreadyDownloaded && liveRow.isDownloaded && hasValidLocalContent(liveRow)) return false
        return true
    }

    suspend fun writePreparedInlineHtmlAtomicallyLocked(
        docId: String,
        destHtmlFile: File,
        htmlContent: String,
        isFullText: Boolean,
        charCount: Int,
        expectedGen: Long,
        expectedTab: TabSlot,
        expectedTabGen: Long,
        isEpochValid: () -> Boolean = { true },
    ): PreparedInlineArticleFiles? {
        currentCoroutineContext().ensureActive()
        SafeKey.writeTextAtomically(destHtmlFile, htmlContent, syncFd = false)
        if (!isGenerationValid(expectedGen, expectedTab, expectedTabGen) || !isEpochValid()) {
            runCatching { destHtmlFile.delete() }
            return null
        }
        return PreparedInlineArticleFiles(
            docId = docId,
            isFullText = isFullText,
            htmlFile = destHtmlFile,
            charCount = charCount,
        )
    }

    suspend fun fetchAndCacheInlineImages(
        docId: String,
        imageUrls: List<String>,
        expectedGen: Long,
        expectedTab: TabSlot? = null,
        expectedTabGen: Long = 0L,
        abortIfMissingContentFile: File? = null,
        maxWidthPx: Int = MonochromeArtworkRepository.MAX_INLINE_WIDTH_PX,
        maxHeightPx: Int = MonochromeArtworkRepository.MAX_INLINE_HEIGHT_PX,
        deletePreviewOnSuccess: Boolean = false,
        lockDiskMutations: Boolean = true,
        docAccount: AccountRecord? = null,
        concurrency: Int = INLINE_IMAGE_DOWNLOAD_CONCURRENCY,
        isEpochValid: () -> Boolean = { true },
    ): Int {
        if (imageUrls.isEmpty() || !isGenerationValid(expectedGen, expectedTab, expectedTabGen) || !isEpochValid()) {
            return 0
        }
        val imgDir = articleImagesDir(docId)
        val imgDirCanonical = imgDir.canonicalFile
        if (!lockDiskMutations) {
            imgDir.mkdirs()
        }
        val colorMode = artworkRepository.isColorMode
        val targetSuffix = artworkRepository.pngSuffixFor(colorMode)
        val previewSuffix = artworkRepository.previewSuffixFor(colorMode)
        val localOriginAccount = docAccount?.takeIf {
            it.provider == ProviderType.GREADER || it.provider == ProviderType.MINIFLUX
        }
        val newlyCached = AtomicInteger(0)
        val aborted = AtomicBoolean(false)
        val semaphore = Semaphore(concurrency.coerceAtLeast(1))

        suspend fun runDiskMutation(block: suspend () -> Unit) {
            if (lockDiskMutations) {
                mutexFor(docId).withLock { block() }
            } else {
                block()
            }
        }

        fun shouldAbort(): Boolean {
            if (aborted.get()) return true
            if (!isGenerationValid(expectedGen, expectedTab, expectedTabGen) || !isEpochValid()) {
                aborted.set(true)
                return true
            }
            if (abortIfMissingContentFile != null && !abortIfMissingContentFile.exists()) {
                aborted.set(true)
                return true
            }
            return false
        }

        coroutineScope {
            imageUrls.map { rawUrl ->
                async(ioDispatcher) {
                    if (shouldAbort()) return@async
                    semaphore.withPermit {
                        currentCoroutineContext().ensureActive()
                        if (shouldAbort()) return@withPermit
                        val imgUrl = rawUrl.trim()
                        if (!isSupportedHttpMediaUrl(imgUrl, ContentDownloadManager.MAX_IMAGE_URL_CHARS)) return@withPermit
                        val urlStem = safeImageStem(imgDir, imgDirCanonical, imgUrl) ?: return@withPermit
                        val targetImgFile = File(imgDir, "$urlStem$targetSuffix")
                        if (targetImgFile.exists() && targetImgFile.length() > 0L) return@withPermit

                        val failMarkerFile = File(imgDir, "$urlStem${ContentDownloadManager.INLINE_FAIL_MARKER_SUFFIX}")
                        val legacyFailMarkerFile = File(imgDir, "$urlStem${ContentDownloadManager.LEGACY_INLINE_FAIL_MARKER_SUFFIX}")
                        if (hasFreshFailureMarker(failMarkerFile)) return@withPermit

                        val extracted = try {
                            assetDownloader.streamRemoteAsset(
                                url = imgUrl,
                                account = localOriginAccount,
                                includeAccountAuthIfSameOrigin = false,
                                acceptHeader = ContentDownloadManager.INLINE_IMAGE_ACCEPT_HEADER,
                            ) { stream ->
                                GifFirstFrameExtractor.extractFirstFrameOrBoundedBytes(stream)
                            }
                        } catch (e: CancellationException) {
                            throw e
                        } catch (_: Throwable) {
                            null
                        }
                        if (extracted == null) {
                            runDiskMutation {
                                if (!shouldAbort()) {
                                    imgDir.mkdirs()
                                    writeInlineFailureMarker(failMarkerFile, legacyFailMarkerFile)
                                }
                            }
                            return@withPermit
                        }

                        currentCoroutineContext().ensureActive()
                        if (shouldAbort()) return@withPermit

                        val sniffedDims = ImageHeaderSniffer.sniffBytes(extracted.firstFrameBytes)
                        val (effectiveMaxW, effectiveMaxH) = if (sniffedDims != null) {
                            MonochromeLuminanceConverter.computeTallAwareTargetBounds(
                                srcWidthPx = sniffedDims.first,
                                srcHeightPx = sniffedDims.second,
                                baseMaxWidthPx = maxWidthPx,
                                baseMaxHeightPx = maxHeightPx,
                                maxTallHeightPx = DeviceScreenMetricsPx.MAX_TALL_IMAGE_HEIGHT_PX,
                                maxTotalPixels = DeviceScreenMetricsPx.FULL_RES_TALL_MAX_PIXELS,
                            )
                        } else {
                            maxWidthPx to maxHeightPx
                        }

                        val transcodedBytes = runCatching {
                            artworkRepository.transcodeBytesToByteArray(
                                rawBytes = extracted.firstFrameBytes,
                                maxWidthPx = effectiveMaxW,
                                maxHeightPx = effectiveMaxH,
                                colorMode = colorMode,
                            )
                        }.getOrNull()
                        if (transcodedBytes == null) {
                            runDiskMutation {
                                if (!shouldAbort()) {
                                    imgDir.mkdirs()
                                    writeInlineFailureMarker(failMarkerFile, legacyFailMarkerFile)
                                }
                            }
                            return@withPermit
                        }

                        currentCoroutineContext().ensureActive()
                        var wroteNew = false
                        runDiskMutation {
                            currentCoroutineContext().ensureActive()
                            if (shouldAbort()) {
                                return@runDiskMutation
                            }
                            imgDir.mkdirs()
                            val alreadyWritten = targetImgFile.exists() && targetImgFile.length() > 0L
                            if (!alreadyWritten) {
                                SafeKey.writeBytesAtomically(targetImgFile, transcodedBytes, syncFd = false)
                            }
                            if (!isGenerationValid(expectedGen, expectedTab, expectedTabGen) || !isEpochValid()) {
                                if (!alreadyWritten) {
                                    runCatching { targetImgFile.delete() }
                                }
                                aborted.set(true)
                                return@runDiskMutation
                            }
                            if (targetImgFile.exists() && targetImgFile.length() > 0L) {
                                if (deletePreviewOnSuccess) {
                                    runCatching { File(imgDir, "$urlStem$previewSuffix").delete() }
                                }
                                runCatching { failMarkerFile.delete() }
                                runCatching { legacyFailMarkerFile.delete() }
                                if (!alreadyWritten) {
                                    wroteNew = true
                                }
                                if (extracted.isAnimated || GifFirstFrameExtractor.isLikelyAnimatedUrl(imgUrl)) {
                                    val markerFile = File(imgDir, "$urlStem${ContentDownloadManager.ANIMATED_MARKER_SUFFIX}")
                                    runCatching { SafeKey.writeTextAtomically(markerFile, "1", syncFd = false) }
                                }
                            } else {
                                writeInlineFailureMarker(failMarkerFile, legacyFailMarkerFile)
                            }
                        }
                        if (wroteNew) {
                            newlyCached.incrementAndGet()
                        }
                    }
                }
            }.awaitAll()
        }
        return newlyCached.get()
    }

    suspend fun backfillMissingInlineImages(
        doc: ReaderDocumentEntity,
        forceAllowMissingDownload: Boolean = false,
    ): Boolean {
        val expectedGen = currentDownloadGeneration()
        val expectedTab = doc.resolvedTabSlot
        val expectedTabGen = currentTabGeneration(expectedTab)
        return withContext(ioDispatcher) {
            if (doc.kind == DocumentKinds.BOOK) return@withContext false
            if (!isGenerationValid(expectedGen, expectedTab, expectedTabGen)) return@withContext false
            acquireDocEpoch(doc.id).useLease { isEpochValid ->
                val metrics = screenMetricsProvider()
                val colorMode = artworkRepository.isColorMode
                val allowMissingDownload = forceAllowMissingDownload || canAutoBackfill()
                val allowPreviewUpgrade = isRssFeedArticle(doc) &&
                    canUpgradeFeedImagesOnWifi() &&
                    metrics.shouldUpgradeFeedPreviewOnOpen(colorMode)
                if (!allowMissingDownload && !allowPreviewUpgrade) return@useLease false

                val contentFile = doc.localContentPath?.takeIf { it.isNotBlank() }?.let(::File)
                    ?: articleHtmlFile(doc.id)
                if (!contentFile.exists() || !contentFile.isFile || contentFile.length() <= 0L) {
                    return@useLease false
                }
                val html = runCatching {
                    ContentDownloadManager.readBoundedHtmlFile(contentFile, ContentDownloadManager.MAX_HTML_BYTES)
                }.getOrNull()?.takeIf { it.isNotBlank() } ?: return@useLease false
                val parsed = HtmlBlockParser.parseBlocks(html, baseUrl = doc.sourceUrl)
                val now = nowMs()
                val imgDir = articleImagesDir(doc.id)
                val imgDirCanonical = imgDir.canonicalFile
                val fullSuffix = artworkRepository.pngSuffixFor(colorMode)
                val previewSuffix = artworkRepository.previewSuffixFor(colorMode)
                val targetUrls = collectRemoteInlineImageUrls(parsed.blocks).filter { imgUrl ->
                    val urlStem = safeImageStem(imgDir, imgDirCanonical, imgUrl) ?: return@filter false
                    val fullRes = File(imgDir, "$urlStem$fullSuffix")
                    if (fullRes.exists() && fullRes.length() > 0L) {
                        false
                    } else {
                        val preview = File(imgDir, "$urlStem$previewSuffix")
                        val hasPreview = preview.exists() && preview.length() > 0L
                        val allowed = if (hasPreview) allowPreviewUpgrade else allowMissingDownload
                        if (!allowed) {
                            false
                        } else {
                            val failFile = File(imgDir, "$urlStem${ContentDownloadManager.INLINE_FAIL_MARKER_SUFFIX}")
                            !hasFreshFailureMarker(failFile, now)
                        }
                    }
                }
                if (targetUrls.isEmpty() ||
                    !isGenerationValid(expectedGen, expectedTab, expectedTabGen) ||
                    !isEpochValid()
                ) {
                    return@useLease false
                }
                val (maxW, maxH) = targetFullResInlineDims(doc)
                fetchAndCacheInlineImages(
                    docId = doc.id,
                    imageUrls = targetUrls,
                    expectedGen = expectedGen,
                    expectedTab = expectedTab,
                    expectedTabGen = expectedTabGen,
                    abortIfMissingContentFile = contentFile,
                    maxWidthPx = maxW,
                    maxHeightPx = maxH,
                    deletePreviewOnSuccess = isRssFeedArticle(doc),
                    lockDiskMutations = true,
                    docAccount = resolveAccountForDoc(doc),
                    isEpochValid = isEpochValid,
                ) > 0
            }
        }
    }

    suspend fun prefetchFeedArticleImages(
        doc: ReaderDocumentEntity,
        colorMode: Boolean = artworkRepository.isColorMode,
        maxImages: Int = ContentDownloadManager.DEFAULT_FEED_PREFETCH_MAX_IMAGES,
        maxRawBytes: Long = ContentDownloadManager.DEFAULT_FEED_PREFETCH_MAX_RAW_BYTES,
        concurrency: Int = ContentDownloadManager.DEFAULT_FEED_PREFETCH_CONCURRENCY,
        sharedPermitSemaphore: Semaphore? = null,
        shouldContinue: () -> Boolean = { true },
    ): Boolean = rssFeedImagePrefetcher.prefetchFeedArticleImages(
        doc = doc,
        colorMode = colorMode,
        maxImages = maxImages,
        maxRawBytes = maxRawBytes,
        concurrency = concurrency,
        sharedPermitSemaphore = sharedPermitSemaphore,
        shouldContinue = shouldContinue,
    )

    suspend fun getOrFetchAnimatedMediaFile(
        src: String,
        localPath: String?,
        fallbackAnimatedUrl: String? = null,
        docAccount: AccountRecord? = null,
    ): File? = animatedMediaCache.getOrFetchAnimatedMediaFile(
        src = src,
        localPath = localPath,
        fallbackAnimatedUrl = fallbackAnimatedUrl,
        docAccount = docAccount,
    )

    internal fun safeImageStem(
        imgDir: File,
        imgDirCanonical: File,
        imgUrl: String,
    ): String? = runCatching {
        val stem = SafeKey.toSafeFileStem(imgUrl)
        val candidateCanonical = File(imgDir, stem).canonicalFile
        require(candidateCanonical.parentFile == imgDirCanonical) {
            "Resolved file escaped parent directory"
        }
        stem
    }.getOrNull()

    internal fun hasFreshFailureMarker(markerFile: File, currentMs: Long = nowMs()): Boolean =
        CacheFailureMarkers.isFresh(markerFile, currentMs, ContentDownloadManager.FAILURE_MARKER_TTL_MS)

    private fun writeFailureMarker(markerFile: File, currentMs: Long = nowMs()) {
        runCatching {
            CacheFailureMarkers.writeTimestampAtomically(markerFile, currentMs, syncFd = false)
        }
    }

    internal fun writeInlineFailureMarker(
        markerFile: File,
        legacyMarkerFile: File,
        currentMs: Long = nowMs(),
    ) {
        writeFailureMarker(markerFile, currentMs)
        runCatching { legacyMarkerFile.delete() }
    }

    companion object {
        private const val INLINE_IMAGE_DOWNLOAD_CONCURRENCY = 4
    }
}
