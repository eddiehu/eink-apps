package com.epod.reader.data

import com.epod.eink.artwork.ImageHeaderSniffer
import com.epod.eink.artwork.MonochromeLuminanceConverter
import com.epod.eink.storage.SafeKey
import com.epod.reader.backends.api.AssetDownloader
import com.epod.reader.backends.model.AccountRecord
import com.epod.reader.backends.model.BackendException
import com.epod.reader.backends.model.ProviderType
import com.epod.reader.backends.model.TabSlot
import com.epod.reader.engine.DocBlock
import com.epod.reader.engine.ExtractedInlineMedia
import com.epod.reader.engine.GifFirstFrameExtractor
import com.epod.reader.engine.HtmlBlockParser
import com.epod.reader.engine.ImageUnavailableReason
import com.epod.reader.engine.ResolvedImageAsset
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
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
    private class BudgetExceededException : IOException("Prefetch raw byte budget exceeded")

    private class BudgetedSliceInputStream(
        private val delegate: InputStream,
        private val remainingBudget: AtomicLong,
        private val maxSingleImageBytes: Long,
        private val sliceBytes: Long = PREFETCH_BUDGET_SLICE_BYTES,
    ) : InputStream() {
        private var leasedRemaining: Long = 0L
        private var totalReadBytes: Long = 0L
        var budgetExceeded: Boolean = false
            private set

        private fun ensureSlice(): Long {
            if (leasedRemaining > 0L) return leasedRemaining
            val singleLeft = maxSingleImageBytes - totalReadBytes
            if (singleLeft <= 0L) {
                budgetExceeded = true
                throw BudgetExceededException()
            }
            while (true) {
                val avail = remainingBudget.get()
                if (avail <= 0L) {
                    budgetExceeded = true
                    throw BudgetExceededException()
                }
                val want = minOf(sliceBytes, avail, singleLeft)
                if (want <= 0L) {
                    budgetExceeded = true
                    throw BudgetExceededException()
                }
                if (remainingBudget.compareAndSet(avail, avail - want)) {
                    leasedRemaining += want
                    return want
                }
            }
        }

        override fun read(): Int {
            ensureSlice()
            val b = delegate.read()
            if (b >= 0) {
                leasedRemaining--
                totalReadBytes++
            }
            return b
        }

        override fun read(b: ByteArray, off: Int, len: Int): Int {
            if (len == 0) return 0
            val availInSlice = ensureSlice()
            val maxToRead = minOf(len.toLong(), availInSlice).toInt()
            val n = delegate.read(b, off, maxToRead)
            if (n > 0) {
                leasedRemaining -= n.toLong()
                totalReadBytes += n.toLong()
            }
            return n
        }

        fun refundUnusedSliceOnCleanCompletion() {
            val unused = leasedRemaining
            if (unused > 0L) {
                leasedRemaining = 0L
                remainingBudget.addAndGet(unused)
            }
        }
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
    ): Boolean {
        if (!isRssFeedArticle(doc)) return false
        val expectedGen = currentDownloadGeneration()
        val expectedTab = doc.resolvedTabSlot
        val expectedTabGen = currentTabGeneration(expectedTab)
        return withContext(ioDispatcher) {
            if (!isGenerationValid(expectedGen, expectedTab, expectedTabGen) || !shouldContinue()) {
                return@withContext false
            }
            acquireDocEpoch(doc.id).useLease { isEpochValid ->
                val contentFile = doc.localContentPath?.takeIf { it.isNotBlank() }?.let(::File)
                    ?: articleHtmlFile(doc.id)
                if (!contentFile.exists() || !contentFile.isFile || contentFile.length() <= 0L) {
                    return@useLease false
                }
                if (hasFeedImagePrefetchMarker(doc.id, colorMode)) {
                    return@useLease true
                }

                val html = runCatching {
                    ContentDownloadManager.readBoundedHtmlFile(contentFile, ContentDownloadManager.MAX_HTML_BYTES)
                }.getOrNull()?.takeIf { it.isNotBlank() } ?: return@useLease false
                val parsed = HtmlBlockParser.parseBlocks(html, baseUrl = doc.sourceUrl)
                val imageUrls = collectRemoteInlineImageUrls(parsed.blocks)
                    .take(maxImages.coerceAtLeast(1))
                val imgDir = articleImagesDir(doc.id)
                val imgDirCanonical = imgDir.canonicalFile
                val activeMarker = feedImagePrefetchMarkerFile(doc.id, colorMode)
                val oppositeMarker = feedImagePrefetchMarkerFile(doc.id, !colorMode)
                val aborted = AtomicBoolean(false)

                if (imageUrls.isEmpty()) {
                    return@useLease mutexFor(doc.id).withLock {
                        if (!isPrefetchStillValid(
                                aborted,
                                shouldContinue,
                                expectedGen,
                                expectedTab,
                                expectedTabGen,
                                isEpochValid,
                                contentFile,
                            )
                        ) {
                            false
                        } else {
                            imgDir.mkdirs()
                            runCatching { oppositeMarker.delete() }
                            SafeKey.writeTextAtomically(activeMarker, "1", syncFd = false)
                            true
                        }
                    }
                }

                val metrics = screenMetricsProvider()
                val previewMaxW = metrics.feedPreviewMaxWidthPx(colorMode)
                val previewMaxH = metrics.feedPreviewMaxHeightPx(colorMode)
                val upgradeOnOpenNeeded = metrics.shouldUpgradeFeedPreviewOnOpen(colorMode)
                val fullResW = metrics.fullResInlineWidthPx
                val fullResH = metrics.fullResInlineHeightPx
                val activeFullSuffix = artworkRepository.pngSuffixFor(colorMode)
                val activePreviewSuffix = artworkRepository.previewSuffixFor(colorMode)
                val oppositeFullSuffix = artworkRepository.pngSuffixFor(!colorMode)
                val oppositePreviewSuffix = artworkRepository.previewSuffixFor(!colorMode)

                val boundedMaxRawBytes = maxRawBytes.coerceAtLeast(1L)
                val remainingRawBytes = AtomicLong(boundedMaxRawBytes)
                val semaphore = sharedPermitSemaphore ?: Semaphore(concurrency.coerceAtLeast(1))
                val now = nowMs()

                coroutineScope {
                    imageUrls.map { rawUrl ->
                        async {
                            semaphore.withPermit {
                                currentCoroutineContext().ensureActive()
                                if (!isPrefetchStillValid(
                                        aborted,
                                        shouldContinue,
                                        expectedGen,
                                        expectedTab,
                                        expectedTabGen,
                                        isEpochValid,
                                        contentFile,
                                    )
                                ) {
                                    return@withPermit
                                }
                                val imgUrl = rawUrl.trim()
                                if (!isSupportedHttpMediaUrl(imgUrl, ContentDownloadManager.MAX_IMAGE_URL_CHARS)) return@withPermit
                                val urlStem = safeImageStem(imgDir, imgDirCanonical, imgUrl) ?: return@withPermit
                                val fullResFile = File(imgDir, "$urlStem$activeFullSuffix")
                                val previewFile = File(imgDir, "$urlStem$activePreviewSuffix")
                                val oppositeFull = File(imgDir, "$urlStem$oppositeFullSuffix")
                                val oppositePreview = File(imgDir, "$urlStem$oppositePreviewSuffix")

                                if (fullResFile.exists() && fullResFile.length() > 0L) {
                                    if (previewFile.exists() || oppositeFull.exists() ||
                                        oppositePreview.exists() || oppositeMarker.exists()
                                    ) {
                                        mutexFor(doc.id).withLock {
                                            if (!isPrefetchStillValid(
                                                    aborted,
                                                    shouldContinue,
                                                    expectedGen,
                                                    expectedTab,
                                                    expectedTabGen,
                                                    isEpochValid,
                                                    contentFile,
                                                )
                                            ) {
                                                return@withLock
                                            }
                                            deleteOppositeModeInlineArtifactsLocked(
                                                previewFileToDelete = previewFile,
                                                oppositeFull = oppositeFull,
                                                oppositePreview = oppositePreview,
                                                oppositePrefetchMarker = oppositeMarker,
                                            )
                                        }
                                    }
                                    return@withPermit
                                }
                                if (upgradeOnOpenNeeded && previewFile.exists() && previewFile.length() > 0L) {
                                    if (oppositeFull.exists() || oppositePreview.exists() || oppositeMarker.exists()) {
                                        mutexFor(doc.id).withLock {
                                            if (!isPrefetchStillValid(
                                                    aborted,
                                                    shouldContinue,
                                                    expectedGen,
                                                    expectedTab,
                                                    expectedTabGen,
                                                    isEpochValid,
                                                    contentFile,
                                                )
                                            ) {
                                                return@withLock
                                            }
                                            deleteOppositeModeInlineArtifactsLocked(
                                                previewFileToDelete = null,
                                                oppositeFull = oppositeFull,
                                                oppositePreview = oppositePreview,
                                                oppositePrefetchMarker = oppositeMarker,
                                            )
                                        }
                                    }
                                    return@withPermit
                                }

                                val failMarkerFile = File(imgDir, "$urlStem${ContentDownloadManager.INLINE_FAIL_MARKER_SUFFIX}")
                                val legacyFailMarkerFile = File(imgDir, "$urlStem${ContentDownloadManager.LEGACY_INLINE_FAIL_MARKER_SUFFIX}")
                                if (hasFreshFailureMarker(failMarkerFile, now)) return@withPermit

                                if (remainingRawBytes.get() <= 0L) return@withPermit

                                var hitBudget = false
                                val localOriginAccount = resolveAccountForDoc(doc)?.takeIf {
                                    it.provider == ProviderType.GREADER || it.provider == ProviderType.MINIFLUX
                                }
                                val extracted: ExtractedInlineMedia? = try {
                                    val maxBounded = boundedMaxRawBytes.coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
                                    assetDownloader.streamRemoteAsset(
                                        url = imgUrl,
                                        account = localOriginAccount,
                                        includeAccountAuthIfSameOrigin = false,
                                        acceptHeader = ContentDownloadManager.INLINE_IMAGE_ACCEPT_HEADER,
                                    ) { rawStream ->
                                        val budgeted = BudgetedSliceInputStream(
                                            delegate = rawStream,
                                            remainingBudget = remainingRawBytes,
                                            maxSingleImageBytes = boundedMaxRawBytes,
                                        )
                                        try {
                                            val media = GifFirstFrameExtractor.extractFirstFrameOrBoundedBytes(
                                                input = budgeted,
                                                maxNonGifBytes = maxBounded,
                                                maxGifFrameBytes = maxBounded,
                                            )
                                            if (budgeted.budgetExceeded) {
                                                hitBudget = true
                                                null
                                            } else {
                                                budgeted.refundUnusedSliceOnCleanCompletion()
                                                media
                                            }
                                        } catch (_: BudgetExceededException) {
                                            hitBudget = true
                                            null
                                        }
                                    }
                                } catch (e: CancellationException) {
                                    throw e
                                } catch (_: BudgetExceededException) {
                                    hitBudget = true
                                    null
                                } catch (_: Throwable) {
                                    null
                                }

                                if (!isPrefetchStillValid(
                                        aborted,
                                        shouldContinue,
                                        expectedGen,
                                        expectedTab,
                                        expectedTabGen,
                                        isEpochValid,
                                        contentFile,
                                    )
                                ) {
                                    return@withPermit
                                }
                                if (hitBudget) {
                                    return@withPermit
                                }
                                if (extracted == null) {
                                    mutexFor(doc.id).withLock {
                                        if (isPrefetchStillValid(
                                                aborted,
                                                shouldContinue,
                                                expectedGen,
                                                expectedTab,
                                                expectedTabGen,
                                                isEpochValid,
                                                contentFile,
                                            )
                                        ) {
                                            imgDir.mkdirs()
                                            writeInlineFailureMarker(failMarkerFile, legacyFailMarkerFile, now)
                                        }
                                    }
                                    return@withPermit
                                }

                                val sniffedDims = ImageHeaderSniffer.sniffBytes(extracted.firstFrameBytes)
                                val naturallySmall = sniffedDims != null &&
                                    metrics.isNaturallySmallForFeedPreview(
                                        srcWidthPx = sniffedDims.first,
                                        srcHeightPx = sniffedDims.second,
                                        colorMode = colorMode,
                                    )
                                val saveAsFinal = !upgradeOnOpenNeeded || naturallySmall
                                val destFile = if (saveAsFinal) fullResFile else previewFile
                                val (targetW, targetH) = if (sniffedDims != null) {
                                    if (saveAsFinal) {
                                        metrics.fullResInlineTargetBounds(sniffedDims.first, sniffedDims.second)
                                    } else {
                                        metrics.feedPreviewTargetBounds(sniffedDims.first, sniffedDims.second, colorMode)
                                    }
                                } else {
                                    if (saveAsFinal) (fullResW to fullResH) else (previewMaxW to previewMaxH)
                                }

                                currentCoroutineContext().ensureActive()
                                val transcodedBytes = runCatching {
                                    artworkRepository.transcodeCompressedBytesToByteArray(
                                        rawBytes = extracted.firstFrameBytes,
                                        maxWidthPx = targetW,
                                        maxHeightPx = targetH,
                                        colorMode = colorMode,
                                        quality = MonochromeArtworkRepository.PREVIEW_IMAGE_JPEG_QUALITY,
                                    )
                                }.getOrNull()

                                if (!isPrefetchStillValid(
                                        aborted,
                                        shouldContinue,
                                        expectedGen,
                                        expectedTab,
                                        expectedTabGen,
                                        isEpochValid,
                                        contentFile,
                                    )
                                ) {
                                    return@withPermit
                                }
                                if (transcodedBytes == null) {
                                    mutexFor(doc.id).withLock {
                                        if (isPrefetchStillValid(
                                                aborted,
                                                shouldContinue,
                                                expectedGen,
                                                expectedTab,
                                                expectedTabGen,
                                                isEpochValid,
                                                contentFile,
                                            )
                                        ) {
                                            imgDir.mkdirs()
                                            writeInlineFailureMarker(failMarkerFile, legacyFailMarkerFile, now)
                                        }
                                    }
                                    return@withPermit
                                }

                                currentCoroutineContext().ensureActive()
                                mutexFor(doc.id).withLock {
                                    if (!isPrefetchStillValid(
                                            aborted,
                                            shouldContinue,
                                            expectedGen,
                                            expectedTab,
                                            expectedTabGen,
                                            isEpochValid,
                                            contentFile,
                                        )
                                    ) {
                                        return@withLock
                                    }
                                    imgDir.mkdirs()
                                    SafeKey.writeBytesAtomically(destFile, transcodedBytes, syncFd = false)
                                    if (!isEpochValid()) {
                                        runCatching { destFile.delete() }
                                        aborted.set(true)
                                        return@withLock
                                    }
                                    if (destFile.exists() && destFile.length() > 0L) {
                                        deleteOppositeModeInlineArtifactsLocked(
                                            previewFileToDelete = if (saveAsFinal) previewFile else null,
                                            oppositeFull = oppositeFull,
                                            oppositePreview = oppositePreview,
                                            oppositePrefetchMarker = oppositeMarker,
                                        )
                                        runCatching { failMarkerFile.delete() }
                                        runCatching { legacyFailMarkerFile.delete() }
                                        if (extracted.isAnimated || GifFirstFrameExtractor.isLikelyAnimatedUrl(imgUrl)) {
                                            val animMarker = File(
                                                imgDir,
                                                "$urlStem${ContentDownloadManager.ANIMATED_MARKER_SUFFIX}",
                                            )
                                            runCatching { SafeKey.writeTextAtomically(animMarker, "1", syncFd = false) }
                                        }
                                    } else {
                                        writeInlineFailureMarker(failMarkerFile, legacyFailMarkerFile, now)
                                    }
                                }
                            }
                        }
                    }.awaitAll()
                }

                if (!isPrefetchStillValid(
                        aborted,
                        shouldContinue,
                        expectedGen,
                        expectedTab,
                        expectedTabGen,
                        isEpochValid,
                        contentFile,
                    )
                ) {
                    return@useLease false
                }

                mutexFor(doc.id).withLock {
                    if (!isPrefetchStillValid(
                            aborted,
                            shouldContinue,
                            expectedGen,
                            expectedTab,
                            expectedTabGen,
                            isEpochValid,
                            contentFile,
                        )
                    ) {
                        false
                    } else {
                        imgDir.mkdirs()
                        runCatching { oppositeMarker.delete() }
                        SafeKey.writeTextAtomically(activeMarker, "1", syncFd = false)
                        true
                    }
                }
            }
        }
    }

    suspend fun getOrFetchAnimatedMediaFile(
        src: String,
        localPath: String?,
        fallbackAnimatedUrl: String? = null,
        docAccount: AccountRecord? = null,
    ): File? {
        val expectedGen = currentDownloadGeneration()
        return withContext(ioDispatcher) {
            if (currentDownloadGeneration() != expectedGen) return@withContext null
            if (!localPath.isNullOrBlank()) {
                val localFile = File(localPath)
                if (localFile.exists() && localFile.isFile &&
                    !MonochromeArtworkRepository.isTranscodedPngName(localFile.name) &&
                    GifFirstFrameExtractor.isAnimatedFile(localFile)
                ) {
                    return@withContext localFile
                }
                val parent = localFile.parentFile
                if (parent != null && parent.exists()) {
                    val stem = MonochromeArtworkRepository.stripTranscodedPngSuffix(localFile.name)
                        ?: localFile.nameWithoutExtension
                    val siblingAnimated = parent.listFiles()?.firstOrNull { candidate ->
                        candidate.isFile &&
                            candidate != localFile &&
                            !MonochromeArtworkRepository.isTranscodedPngName(candidate.name) &&
                            !candidate.name.endsWith(ContentDownloadManager.ANIMATED_MARKER_SUFFIX) &&
                            !candidate.name.endsWith(ContentDownloadManager.INLINE_FAIL_MARKER_SUFFIX) &&
                            !candidate.name.endsWith(ContentDownloadManager.LEGACY_INLINE_FAIL_MARKER_SUFFIX) &&
                            candidate.nameWithoutExtension == stem &&
                            GifFirstFrameExtractor.isAnimatedFile(candidate)
                    }
                    if (siblingAnimated != null) {
                        return@withContext siblingAnimated
                    }
                }
            }

            val candidates = GifFirstFrameExtractor.buildAnimatedMediaCandidateUrls(
                src = src,
                fallbackAnimatedUrl = fallbackAnimatedUrl,
            )
            if (candidates.isEmpty()) {
                return@withContext null
            }
            val trimmedSrc = src.trim()
            val trimmedFallback = fallbackAnimatedUrl?.trim()?.takeIf {
                isSupportedHttpMediaUrl(it, ContentDownloadManager.MAX_IMAGE_URL_CHARS) &&
                    GifFirstFrameExtractor.isLikelyAnimatedUrl(it)
            }
            val cacheKeyUrl = when {
                isSupportedHttpMediaUrl(trimmedSrc, ContentDownloadManager.MAX_IMAGE_URL_CHARS) &&
                    (trimmedFallback == null || GifFirstFrameExtractor.isLikelyAnimatedUrl(trimmedSrc)) -> trimmedSrc
                trimmedFallback != null -> trimmedFallback
                else -> candidates.first()
            }

            animatedMediaCacheDir.mkdirs()
            val dest = runCatching {
                SafeKey.resolveChildFile(animatedMediaCacheDir, cacheKeyUrl, ContentDownloadManager.ANIMATED_MEDIA_SUFFIX)
            }.getOrNull() ?: return@withContext null
            val failMarker = runCatching {
                SafeKey.resolveChildFile(
                    animatedMediaCacheDir,
                    cacheKeyUrl,
                    ContentDownloadManager.ANIMATED_FAIL_MARKER_SUFFIX,
                )
            }.getOrNull() ?: return@withContext null
            deleteLegacyAnimatedFailMarkers(cacheKeyUrl, trimmedSrc)
            if (hasFreshFailureMarker(failMarker)) {
                return@withContext null
            }
            val stemKey = SafeKey.toSafeFileStem(cacheKeyUrl)

            animatedMutexFor(stemKey).withLock {
                currentCoroutineContext().ensureActive()
                if (currentDownloadGeneration() != expectedGen) return@withLock null
                deleteLegacyAnimatedFailMarkers(cacheKeyUrl, trimmedSrc)
                if (dest.exists() && dest.length() > 0L) {
                    if (GifFirstFrameExtractor.isAnimatedFile(dest)) {
                        runCatching { failMarker.delete() }
                        runCatching { dest.setLastModified(nowMs()) }
                        return@withLock dest
                    } else {
                        dest.delete()
                    }
                }
                if (hasFreshFailureMarker(failMarker)) {
                    return@withLock null
                }

                var sawTransientFailure = false
                for (candidateUrl in candidates) {
                    currentCoroutineContext().ensureActive()
                    if (currentDownloadGeneration() != expectedGen) return@withLock null
                    val candidatePart = runCatching {
                        SafeKey.resolveChildFile(
                            animatedMediaCacheDir,
                            candidateUrl,
                            ContentDownloadManager.ANIMATED_MEDIA_PART_SUFFIX,
                        )
                    }.getOrNull() ?: continue

                    var attempt = 0
                    while (attempt < 2) {
                        currentCoroutineContext().ensureActive()
                        if (currentDownloadGeneration() != expectedGen) return@withLock null
                        val hadExistingPart = candidatePart.exists() && candidatePart.length() > 0L
                        var errorForCandidate: Throwable? = null
                        val localOriginAccount = docAccount?.takeIf {
                            it.provider == ProviderType.GREADER || it.provider == ProviderType.MINIFLUX
                        }
                        val downloaded = try {
                            assetDownloader.downloadToFile(
                                url = candidateUrl,
                                destFile = dest,
                                resumePartFile = candidatePart,
                                maxBytes = ContentDownloadManager.MAX_ANIMATED_MEDIA_BYTES,
                                account = localOriginAccount,
                                includeAccountAuthIfSameOrigin = false,
                                acceptHeader = ContentDownloadManager.ANIMATED_MEDIA_ACCEPT_HEADER,
                            )
                        } catch (e: CancellationException) {
                            throw e
                        } catch (t: Throwable) {
                            errorForCandidate = t
                            null
                        }

                        if (downloaded == null) {
                            dest.delete()
                            if (currentDownloadGeneration() != expectedGen) {
                                candidatePart.delete()
                                return@withLock null
                            }
                            val err = errorForCandidate
                            if (err == null || isPermanentAssetFailure(err)) {
                                candidatePart.delete()
                            } else {
                                sawTransientFailure = true
                            }
                            break
                        }

                        if (currentDownloadGeneration() != expectedGen) {
                            downloaded.delete()
                            dest.delete()
                            candidatePart.delete()
                            return@withLock null
                        }
                        currentCoroutineContext().ensureActive()

                        val animatedDims = ImageHeaderSniffer.sniffFile(downloaded)
                        val animatedWithinBounds = animatedDims != null &&
                            MonochromeLuminanceConverter.isWithinSourcePixelLimits(
                                widthPx = animatedDims.first,
                                heightPx = animatedDims.second,
                                maxDimPx = ContentDownloadManager.MAX_ANIMATED_SOURCE_DIM_PX,
                                maxPixels = ContentDownloadManager.MAX_ANIMATED_SOURCE_PIXELS,
                            )
                        if (animatedWithinBounds && GifFirstFrameExtractor.isAnimatedFile(downloaded)) {
                            runCatching { failMarker.delete() }
                            runCatching { downloaded.setLastModified(nowMs()) }
                            pruneAnimatedMediaCacheIfNeeded(keepFile = downloaded)
                            return@withLock downloaded
                        }

                        downloaded.delete()
                        dest.delete()
                        candidatePart.delete()
                        if (hadExistingPart && attempt == 0) {
                            attempt++
                            continue
                        }
                        break
                    }
                }

                val shouldPersistFailureMarker = !sawTransientFailure && currentDownloadGeneration() == expectedGen
                if (shouldPersistFailureMarker) {
                    writeFailureMarker(failMarker)
                    pruneAnimatedMediaCacheIfNeeded(keepFile = null, keepMarkerFile = failMarker)
                } else {
                    pruneAnimatedMediaCacheIfNeeded(keepFile = null, keepMarkerFile = null)
                }
                null
            }
        }
    }

    private fun isPrefetchStillValid(
        aborted: AtomicBoolean,
        shouldContinue: () -> Boolean,
        expectedGen: Long,
        expectedTab: TabSlot,
        expectedTabGen: Long,
        isEpochValid: () -> Boolean,
        contentFile: File,
    ): Boolean {
        if (aborted.get() ||
            !shouldContinue() ||
            !isGenerationValid(expectedGen, expectedTab, expectedTabGen) ||
            !isEpochValid() ||
            !contentFile.exists()
        ) {
            aborted.set(true)
            return false
        }
        return true
    }

    private fun deleteOppositeModeInlineArtifactsLocked(
        previewFileToDelete: File?,
        oppositeFull: File?,
        oppositePreview: File?,
        oppositePrefetchMarker: File,
    ) {
        previewFileToDelete?.let { runCatching { it.delete() } }
        oppositeFull?.let { runCatching { it.delete() } }
        oppositePreview?.let { runCatching { it.delete() } }
        runCatching { oppositePrefetchMarker.delete() }
    }

    private fun safeImageStem(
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

    private fun hasFreshFailureMarker(markerFile: File, currentMs: Long = nowMs()): Boolean =
        CacheFailureMarkers.isFresh(markerFile, currentMs, ContentDownloadManager.FAILURE_MARKER_TTL_MS)

    private fun writeFailureMarker(markerFile: File, currentMs: Long = nowMs()) {
        runCatching {
            CacheFailureMarkers.writeTimestampAtomically(markerFile, currentMs, syncFd = false)
        }
    }

    private fun writeInlineFailureMarker(
        markerFile: File,
        legacyMarkerFile: File,
        currentMs: Long = nowMs(),
    ) {
        writeFailureMarker(markerFile, currentMs)
        runCatching { legacyMarkerFile.delete() }
    }

    private fun isPermanentAssetFailure(error: Throwable): Boolean = when (error) {
        is BackendException.PermanentProtocol,
        is BackendException.Unauthorized,
        -> true
        else -> false
    }

    private fun deleteLegacyAnimatedFailMarkers(cacheKeyUrl: String, rawSrc: String) {
        runCatching {
            SafeKey.resolveChildFile(
                animatedMediaCacheDir,
                cacheKeyUrl,
                ContentDownloadManager.LEGACY_ANIMATED_FAIL_MARKER_SUFFIX,
            ).delete()
        }
        if (rawSrc.isNotEmpty() &&
            rawSrc != cacheKeyUrl &&
            isSupportedHttpMediaUrl(rawSrc, ContentDownloadManager.MAX_IMAGE_URL_CHARS)
        ) {
            runCatching {
                SafeKey.resolveChildFile(
                    animatedMediaCacheDir,
                    rawSrc,
                    ContentDownloadManager.LEGACY_ANIMATED_FAIL_MARKER_SUFFIX,
                ).delete()
            }
        }
    }

    private suspend fun pruneAnimatedMediaCacheIfNeeded(
        keepFile: File?,
        keepMarkerFile: File? = null,
    ) {
        animatedCachePruneMutex.withLock {
            val now = nowMs()
            val allFiles = animatedMediaCacheDir.listFiles()?.filter { it.isFile }.orEmpty()
            val remainingFiles = ArrayList<File>(allFiles.size)
            for (file in allFiles) {
                val name = file.name
                if (name.endsWith(ContentDownloadManager.ANIMATED_MEDIA_PART_SUFFIX)) {
                    if (now - file.lastModified() > ContentDownloadManager.STALE_ANIMATED_PART_TTL_MS) {
                        file.delete()
                        continue
                    }
                } else if (name.endsWith(ContentDownloadManager.LEGACY_ANIMATED_FAIL_MARKER_SUFFIX)) {
                    file.delete()
                    continue
                } else if (name.endsWith(ContentDownloadManager.ANIMATED_FAIL_MARKER_SUFFIX)) {
                    if (!hasFreshFailureMarker(file, now)) {
                        file.delete()
                        continue
                    }
                }
                remainingFiles.add(file)
            }

            var totalBytes = remainingFiles.sumOf { it.length() }
            if (totalBytes <= maxAnimatedCacheTotalBytes) return@withLock

            val evictionOrder = remainingFiles
                .filter {
                    it != keepFile &&
                        it != keepMarkerFile &&
                        !it.name.endsWith(ContentDownloadManager.ANIMATED_MEDIA_PART_SUFFIX)
                }
                .sortedWith(
                    compareBy<File> { !it.name.endsWith(ContentDownloadManager.ANIMATED_MEDIA_SUFFIX) }
                        .thenBy { it.lastModified() }
                        .thenBy { it.name },
                )
            for (victim in evictionOrder) {
                if (totalBytes <= maxAnimatedCacheTotalBytes) break
                val victimBytes = victim.length()
                if (victim.delete()) {
                    totalBytes -= victimBytes
                }
            }
        }
    }

    companion object {
        private const val PREFETCH_BUDGET_SLICE_BYTES = 64L * 1024L
        private const val INLINE_IMAGE_DOWNLOAD_CONCURRENCY = 4
    }
}
