package com.epod.reader.data.content

import com.epod.eink.artwork.ImageHeaderSniffer
import com.epod.eink.storage.SafeKey
import com.epod.reader.backends.api.AssetDownloader
import com.epod.reader.backends.model.AccountRecord
import com.epod.reader.backends.model.ProviderType
import com.epod.reader.backends.model.TabSlot
import com.epod.reader.engine.html.ExtractedInlineMedia
import com.epod.reader.engine.html.GifFirstFrameExtractor
import com.epod.reader.engine.html.HtmlBlockParser
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.util.concurrent.atomic.AtomicBoolean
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
import com.epod.reader.data.db.ReaderDocumentEntity

/**
 * Owns unmetered Wi-Fi RSS feed inline image prefetching with slice-leased raw-byte budgets,
 * preview/full-res `.sm.*` sizing, and opposite-mode artifact cleanup.
 */
internal class RssFeedImagePrefetcher(
    private val downloader: ArticleInlineImageDownloader,
    private val assetDownloader: AssetDownloader,
    private val artworkRepository: MonochromeArtworkRepository,
    private val ioDispatcher: CoroutineDispatcher,
    private val nowMs: () -> Long,
    private val screenMetricsProvider: () -> DeviceScreenMetricsPx,
    private val articleHtmlFile: (String) -> File,
    private val articleImagesDir: (String) -> File,
    private val isGenerationValid: (Long, TabSlot?, Long) -> Boolean,
    private val acquireDocEpoch: (String) -> DocEpochLease,
    private val mutexFor: (String) -> Mutex,
    private val currentDownloadGeneration: () -> Long,
    private val currentTabGeneration: (TabSlot) -> Long,
    private val resolveAccountForDoc: (ReaderDocumentEntity) -> AccountRecord?,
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

    suspend fun prefetchFeedArticleImages(
        doc: ReaderDocumentEntity,
        colorMode: Boolean = artworkRepository.isColorMode,
        maxImages: Int = ContentDownloadManager.DEFAULT_FEED_PREFETCH_MAX_IMAGES,
        maxRawBytes: Long = ContentDownloadManager.DEFAULT_FEED_PREFETCH_MAX_RAW_BYTES,
        concurrency: Int = ContentDownloadManager.DEFAULT_FEED_PREFETCH_CONCURRENCY,
        sharedPermitSemaphore: Semaphore? = null,
        shouldContinue: () -> Boolean = { true },
    ): Boolean {
        if (!downloader.isRssFeedArticle(doc)) return false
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
                if (downloader.hasFeedImagePrefetchMarker(doc.id, colorMode)) {
                    return@useLease true
                }

                val html = runCatching {
                    ContentDownloadManager.readBoundedHtmlFile(contentFile, ContentDownloadManager.MAX_HTML_BYTES)
                }.getOrNull()?.takeIf { it.isNotBlank() } ?: return@useLease false
                val parsed = HtmlBlockParser.parseBlocks(html, baseUrl = doc.sourceUrl)
                val imageUrls = downloader.collectRemoteInlineImageUrls(parsed.blocks)
                    .take(maxImages.coerceAtLeast(1))
                val imgDir = articleImagesDir(doc.id)
                val imgDirCanonical = imgDir.canonicalFile
                val activeMarker = downloader.feedImagePrefetchMarkerFile(doc.id, colorMode)
                val oppositeMarker = downloader.feedImagePrefetchMarkerFile(doc.id, !colorMode)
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
                                val urlStem = downloader.safeImageStem(imgDir, imgDirCanonical, imgUrl) ?: return@withPermit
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
                                if (downloader.hasFreshFailureMarker(failMarkerFile, now)) return@withPermit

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
                                            downloader.writeInlineFailureMarker(failMarkerFile, legacyFailMarkerFile, now)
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
                                            downloader.writeInlineFailureMarker(failMarkerFile, legacyFailMarkerFile, now)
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
                                        downloader.writeInlineFailureMarker(failMarkerFile, legacyFailMarkerFile, now)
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

    companion object {
        private const val PREFETCH_BUDGET_SLICE_BYTES = 64L * 1024L
    }
}
