package com.epod.reader.data

import com.epod.eink.artwork.ImageHeaderSniffer
import com.epod.eink.storage.SafeKey
import com.epod.reader.backends.api.AssetDownloader
import com.epod.reader.backends.api.BooksBackend
import com.epod.reader.backends.api.FeedBackend
import com.epod.reader.backends.api.LaterBackend
import com.epod.reader.backends.common.PlainTextSanitizer
import com.epod.reader.backends.model.AccountId
import com.epod.reader.backends.model.AccountRecord
import com.epod.reader.backends.model.BackendException
import com.epod.reader.backends.model.ExtractedArticleContent
import com.epod.reader.backends.model.ProviderType
import com.epod.reader.backends.model.TabSlot
import com.epod.reader.engine.DocBlock
import com.epod.reader.engine.EpubSeriesMetadata
import com.epod.reader.engine.GifFirstFrameExtractor
import com.epod.reader.engine.HtmlBlockParser
import com.epod.reader.engine.ParsedDocument
import com.epod.reader.engine.ResolvedImageAsset
import com.epod.reader.engine.charLength
import com.epod.reader.ui.components.EInkFormatters
import java.io.File
import java.nio.charset.StandardCharsets
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.roundToInt
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext

data class ResolvedTabBackend(
    val account: AccountRecord,
    val feedBackend: FeedBackend? = null,
    val laterBackend: LaterBackend? = null,
    val booksBackend: BooksBackend? = null,
)

data class StorageStats(
    val cachedArticleCount: Int,
    val cachedBookCount: Int,
    val articleBytes: Long,
    val bookBytes: Long,
    val coverBytes: Long,
    val faviconBytes: Long = 0L,
) {
    val totalBytes: Long
        get() = articleBytes + bookBytes + coverBytes + faviconBytes
}

internal data class PreparedInlineArticleFiles(
    val docId: String,
    val isFullText: Boolean,
    val htmlFile: File,
    val charCount: Int,
)

class ContentDownloadManager(
    private val filesRootDir: File,
    private val cacheRootDir: File,
    private val assetDownloader: AssetDownloader,
    private val resolveBackend: (TabSlot, AccountId) -> ResolvedTabBackend?,
    private val documentDao: ReaderDocumentDao,
    private val artworkRepository: MonochromeArtworkRepository,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val maxAnimatedCacheTotalBytes: Long = MAX_ANIMATED_CACHE_TOTAL_BYTES,
    private val canAutoBackfill: () -> Boolean = { true },
    private val nowMs: () -> Long = System::currentTimeMillis,
    private val faviconCacheRepository: FaviconCacheRepository? = null,
    private val screenMetricsProvider: () -> DeviceScreenMetricsPx = { DeviceScreenMetricsPx.KOMPAKT_DEFAULT },
    private val canUpgradeFeedImagesOnWifi: () -> Boolean = { true },
) {
    val articlesDir: File = File(filesRootDir, "articles")
    val articleImagesRootDir: File = File(filesRootDir, "article_images")
    val booksDir: File = File(filesRootDir, "books")
    val epubAssetsCacheDir: File = File(cacheRootDir, "epub_assets")
    val animatedMediaCacheDir: File = File(cacheRootDir, "animated_media")

    private val perDocLocks = Array(LOCK_STRIPE_COUNT) { Mutex() }
    private val animatedMediaLocks = Array(LOCK_STRIPE_COUNT) { Mutex() }
    private val animatedCachePruneMutex = Mutex()
    private val downloadGeneration = AtomicLong(0L)
    private val tabGenerations = TabSlot.entries.associateWith { AtomicLong(0L) }
    private val mapGuard = Any()
    private val bookDownloader by lazy {
        BookEpubAndSeriesDownloader(
            assetDownloader = assetDownloader,
            resolveBackend = resolveBackend,
            documentDao = documentDao,
            artworkRepository = artworkRepository,
            ioDispatcher = ioDispatcher,
            epubAssetsCacheDir = epubAssetsCacheDir,
            bookEpubFile = ::bookEpubFile,
            bookEpubPartFile = ::bookEpubPartFile,
            hasValidLocalContent = ::hasValidLocalContent,
            isGenerationValid = ::isGenerationValid,
            mutexFor = ::mutexFor,
            markDownloading = ::markDownloading,
            currentDownloadGeneration = { downloadGeneration.get() },
            currentTabGeneration = { tab -> tabGenerations[tab]?.get() ?: 0L },
        )
    }

    private val _activeDownloadsFlow = MutableStateFlow<Set<String>>(emptySet())
    val activeDownloadsFlow: StateFlow<Set<String>> = _activeDownloadsFlow.asStateFlow()

    private fun mutexFor(docId: String): Mutex =
        perDocLocks[(docId.hashCode() and 0x7FFFFFFF) % LOCK_STRIPE_COUNT]

    private fun animatedMutexFor(keyStem: String): Mutex =
        animatedMediaLocks[(keyStem.hashCode() and 0x7FFFFFFF) % LOCK_STRIPE_COUNT]

    private fun markDownloading(docId: String, active: Boolean) {
        synchronized(mapGuard) {
            val cur = _activeDownloadsFlow.value
            _activeDownloadsFlow.value = if (active) cur + docId else cur - docId
        }
    }

    fun articleHtmlFile(docId: String): File =
        SafeKey.resolveChildFile(articlesDir, docId, ".html")

    fun articleImagesDir(docId: String): File =
        SafeKey.resolveChildDir(articleImagesRootDir, docId)

    fun articleInlineImageFile(
        docId: String,
        imageUrl: String,
        colorMode: Boolean = artworkRepository.isColorMode,
    ): File =
        SafeKey.resolveChildFile(
            articleImagesDir(docId),
            imageUrl,
            artworkRepository.pngSuffixFor(colorMode),
        )

    fun articleInlinePreviewImageFile(
        docId: String,
        imageUrl: String,
        colorMode: Boolean = artworkRepository.isColorMode,
    ): File =
        SafeKey.resolveChildFile(
            articleImagesDir(docId),
            imageUrl,
            artworkRepository.previewSuffixFor(colorMode),
        )

    fun feedImagePrefetchMarkerFile(docId: String, colorMode: Boolean): File =
        File(
            articleImagesDir(docId),
            if (colorMode) FEED_PREFETCH_MARKER_COLOR else FEED_PREFETCH_MARKER_MONO,
        )

    fun hasFeedImagePrefetchMarker(docId: String, colorMode: Boolean): Boolean {
        val marker = feedImagePrefetchMarkerFile(docId, colorMode)
        return marker.exists() && marker.length() > 0L
    }

    internal fun existingArticleImageDirStems(): Set<String> {
        val dirs = articleImagesRootDir.listFiles() ?: return emptySet()
        val stems = HashSet<String>(dirs.size)
        for (dir in dirs) {
            if (dir.isDirectory) stems.add(dir.name)
        }
        return stems
    }

    fun resolveCachedInlineImageFile(docId: String, imageUrl: String): File? {
        val colorMode = artworkRepository.isColorMode
        val candidates = arrayOf(
            runCatching { articleInlineImageFile(docId, imageUrl, colorMode) }.getOrNull(),
            runCatching { articleInlinePreviewImageFile(docId, imageUrl, colorMode) }.getOrNull(),
            runCatching { articleInlineImageFile(docId, imageUrl, !colorMode) }.getOrNull(),
            runCatching { articleInlinePreviewImageFile(docId, imageUrl, !colorMode) }.getOrNull(),
        )
        for (candidate in candidates) {
            if (candidate != null && candidate.exists() && candidate.length() > 0L) {
                return candidate
            }
        }
        return null
    }

    private fun isRssFeedArticle(doc: ReaderDocumentEntity): Boolean =
        doc.resolvedTabSlot == TabSlot.FEED &&
            doc.kind == DocumentKinds.ARTICLE &&
            doc.providerId != ProviderType.READWISE.id

    private fun targetFullResInlineDims(doc: ReaderDocumentEntity?): Pair<Int, Int> {
        return if (doc != null && isRssFeedArticle(doc)) {
            val metrics = screenMetricsProvider()
            metrics.fullResInlineWidthPx to metrics.fullResInlineHeightPx
        } else {
            MonochromeArtworkRepository.MAX_INLINE_WIDTH_PX to MonochromeArtworkRepository.MAX_INLINE_HEIGHT_PX
        }
    }

    fun articleInlineAnimatedMarkerFile(docId: String, imageUrl: String): File =
        SafeKey.resolveChildFile(articleImagesDir(docId), imageUrl, ANIMATED_MARKER_SUFFIX)

    fun articleInlineFailMarkerFile(docId: String, imageUrl: String): File =
        SafeKey.resolveChildFile(articleImagesDir(docId), imageUrl, INLINE_FAIL_MARKER_SUFFIX)

    fun bookEpubFile(docId: String): File =
        SafeKey.resolveChildFile(booksDir, docId, ".epub")

    fun bookEpubPartFile(docId: String): File =
        SafeKey.resolveChildFile(booksDir, docId, ".epub.part")

    fun hasValidLocalContent(doc: ReaderDocumentEntity): Boolean {
        val path = doc.localContentPath ?: return false
        val f = File(path)
        return f.exists() && f.isFile && f.length() > 0L
    }

    suspend fun downloadDocument(
        doc: ReaderDocumentEntity,
        preloadedHtml: String? = null,
        preloadedRawSourceUrl: String? = null,
    ): ReaderDocumentEntity? = when (doc.kind) {
        DocumentKinds.BOOK -> downloadBookEpub(doc, preloadedRawSourceUrl)
        else -> downloadArticle(doc, preloadedHtml)
    }

    suspend fun downloadArticle(
        doc: ReaderDocumentEntity,
        preloadedHtml: String? = null,
    ): ReaderDocumentEntity? {
        val expectedGen = downloadGeneration.get()
        val expectedTab = doc.resolvedTabSlot
        val expectedTabGen = tabGenerations[expectedTab]?.get() ?: 0L
        return withContext(ioDispatcher) {
            if (!isGenerationValid(expectedGen, expectedTab, expectedTabGen)) return@withContext null
            mutexFor(doc.id).withLock {
                currentCoroutineContext().ensureActive()
                if (!isGenerationValid(expectedGen, expectedTab, expectedTabGen)) return@withLock null
                val current = documentDao.getById(doc.id) ?: doc
                val destHtmlFile = articleHtmlFile(doc.id)
                if (current.isDownloaded && destHtmlFile.exists() && destHtmlFile.length() > 0L && preloadedHtml == null) {
                    return@withLock current
                }

                markDownloading(doc.id, true)
                try {
                    var resolvedSourceUrl: String? = null
                    var resolvedIsFullText = current.isFullTextFetched
                    val rawHtmlContent = preloadedHtml?.takeIf { it.isNotBlank() }
                        ?: run {
                            val resolvedBackend = resolveBackend(
                                current.resolvedTabSlot,
                                AccountId(current.accountId),
                            )
                            val fetched = when (current.resolvedTabSlot) {
                                TabSlot.FEED -> resolvedBackend?.feedBackend?.fetchArticleHtml(
                                    resolvedBackend.account,
                                    current.remoteId,
                                )
                                TabSlot.LATER -> resolvedBackend?.laterBackend?.fetchArticleHtml(
                                    resolvedBackend.account,
                                    current.remoteId,
                                )
                                TabSlot.BOOKS -> null
                            }
                            if (fetched != null) {
                                if (current.sourceUrl.isNullOrBlank()) {
                                    resolvedSourceUrl = PlainTextSanitizer.sanitizeHttpUrl(fetched.sourceUrl)
                                }
                                resolvedIsFullText = current.isFullTextFetched || fetched.isFullTextContent
                            }
                            fetched?.htmlContent?.takeIf { it.isNotBlank() }
                                ?: fetched?.summary?.takeIf { it.isNotBlank() }?.let { "<p>${escapeBasicHtml(it)}</p>" }
                        }
                        ?: "<p>${escapeBasicHtml(current.title)}</p>"
                    val htmlContent = capHtmlUtf8Bytes(rawHtmlContent, MAX_HTML_BYTES)

                    currentCoroutineContext().ensureActive()
                    if (!isGenerationValid(expectedGen, expectedTab, expectedTabGen)) return@withLock null

                    val parsedPreview = HtmlBlockParser.parseBlocks(htmlContent)
                    val parsedCharCount = parsedPreview.blocks.sumOf { it.charLength() }.coerceAtLeast(1)
                    val remoteImageUrls = collectRemoteInlineImageUrls(parsedPreview.blocks)

                    val (targetW, targetH) = targetFullResInlineDims(current)
                    fetchAndCacheInlineImages(
                        docId = doc.id,
                        imageUrls = remoteImageUrls,
                        expectedGen = expectedGen,
                        expectedTab = expectedTab,
                        expectedTabGen = expectedTabGen,
                        maxWidthPx = targetW,
                        maxHeightPx = targetH,
                    )

                    currentCoroutineContext().ensureActive()
                    if (!isGenerationValid(expectedGen, expectedTab, expectedTabGen)) {
                        runCatching { articleImagesDir(doc.id).deleteRecursively() }
                        return@withLock null
                    }

                    SafeKey.writeTextAtomically(destHtmlFile, htmlContent)

                    if (!isGenerationValid(expectedGen, expectedTab, expectedTabGen)) {
                        runCatching { destHtmlFile.delete() }
                        runCatching { articleImagesDir(doc.id).deleteRecursively() }
                        return@withLock null
                    }
                    currentCoroutineContext().ensureActive()

                    documentDao.updateFullTextState(
                        id = doc.id,
                        isFullTextFetched = resolvedIsFullText,
                        isDownloaded = true,
                        localContentPath = destHtmlFile.absolutePath,
                        charCount = parsedCharCount,
                        wordCount = 0,
                        readingMinutes = 0,
                        sourceUrl = resolvedSourceUrl?.takeIf { current.sourceUrl.isNullOrBlank() },
                    )
                    documentDao.getById(doc.id) ?: current.copy(
                        isDownloaded = true,
                        isFullTextFetched = resolvedIsFullText,
                        localContentPath = destHtmlFile.absolutePath,
                        charCount = parsedCharCount,
                        sourceUrl = resolvedSourceUrl ?: current.sourceUrl,
                    )
                } finally {
                    markDownloading(doc.id, false)
                }
            }
        }
    }

    /** Inline images + embed-card thumbnails (http(s) only), deduped and capped per article. */
    private fun collectRemoteInlineImageUrls(blocks: List<DocBlock>): List<String> =
        blocks.asSequence()
            .mapNotNull { block ->
                when (block) {
                    is DocBlock.ImageBlock -> block.src
                    is DocBlock.EmbedBlock -> block.thumbnailSrc
                    else -> null
                }
            }
            .map { it.trim() }
            .filter { isSupportedHttpImageUrl(it) }
            .distinct()
            .take(MAX_INLINE_IMAGES_PER_ARTICLE)
            .toList()

    private suspend fun fetchAndCacheInlineImages(
        docId: String,
        imageUrls: List<String>,
        expectedGen: Long,
        expectedTab: TabSlot? = null,
        expectedTabGen: Long = 0L,
        abortIfMissingContentFile: File? = null,
        maxWidthPx: Int = MonochromeArtworkRepository.MAX_INLINE_WIDTH_PX,
        maxHeightPx: Int = MonochromeArtworkRepository.MAX_INLINE_HEIGHT_PX,
        deletePreviewOnSuccess: Boolean = false,
    ): Int {
        if (imageUrls.isEmpty() || !isGenerationValid(expectedGen, expectedTab, expectedTabGen)) return 0
        val imgDir = articleImagesDir(docId).apply { mkdirs() }
        val colorMode = artworkRepository.isColorMode
        val targetSuffix = artworkRepository.pngSuffixFor(colorMode)
        var newlyCached = 0
        for (rawUrl in imageUrls) {
            currentCoroutineContext().ensureActive()
            if (!isGenerationValid(expectedGen, expectedTab, expectedTabGen)) return newlyCached
            if (abortIfMissingContentFile != null && !abortIfMissingContentFile.exists()) break
            val imgUrl = rawUrl.trim()
            if (!isSupportedHttpImageUrl(imgUrl)) continue
            val targetImgFile = runCatching {
                SafeKey.resolveChildFile(imgDir, imgUrl, targetSuffix)
            }.getOrNull() ?: continue
            if (targetImgFile.exists() && targetImgFile.length() > 0L) continue

            val failMarkerFile = runCatching {
                SafeKey.resolveChildFile(imgDir, imgUrl, INLINE_FAIL_MARKER_SUFFIX)
            }.getOrNull() ?: continue
            if (hasFreshFailureMarker(failMarkerFile)) continue

            val extracted = try {
                assetDownloader.streamRemoteAsset(
                    url = imgUrl,
                    account = null,
                    includeAccountAuthIfSameOrigin = false,
                    acceptHeader = INLINE_IMAGE_ACCEPT_HEADER,
                ) { stream ->
                    GifFirstFrameExtractor.extractFirstFrameOrBoundedBytes(stream)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Throwable) {
                null
            }
            if (extracted == null) {
                if (isGenerationValid(expectedGen, expectedTab, expectedTabGen) &&
                    (abortIfMissingContentFile == null || abortIfMissingContentFile.exists())
                ) {
                    writeFailureMarker(failMarkerFile)
                }
                continue
            }

            currentCoroutineContext().ensureActive()
            if (!isGenerationValid(expectedGen, expectedTab, expectedTabGen)) return newlyCached
            if (abortIfMissingContentFile != null && !abortIfMissingContentFile.exists()) break

            val written = runCatching {
                artworkRepository.transcodeBytesToCachedFile(
                    rawBytes = extracted.firstFrameBytes,
                    destFile = targetImgFile,
                    maxWidthPx = maxWidthPx,
                    maxHeightPx = maxHeightPx,
                    colorMode = colorMode,
                )
            }.getOrNull()
            if (written == null || !written.exists() || written.length() <= 0L) {
                if (isGenerationValid(expectedGen, expectedTab, expectedTabGen) &&
                    (abortIfMissingContentFile == null || abortIfMissingContentFile.exists())
                ) {
                    writeFailureMarker(failMarkerFile)
                }
                continue
            }

            if (!isGenerationValid(expectedGen, expectedTab, expectedTabGen)) {
                runCatching { written.delete() }
                return newlyCached
            }

            if (deletePreviewOnSuccess) {
                runCatching { articleInlinePreviewImageFile(docId, imgUrl, colorMode).delete() }
            }
            runCatching { failMarkerFile.delete() }
            newlyCached++
            if (extracted.isAnimated || GifFirstFrameExtractor.isLikelyAnimatedUrl(imgUrl)) {
                val markerFile = runCatching {
                    articleInlineAnimatedMarkerFile(docId, imgUrl)
                }.getOrNull()
                if (markerFile != null && isGenerationValid(expectedGen, expectedTab, expectedTabGen)) {
                    runCatching { SafeKey.writeTextAtomically(markerFile, "1") }
                }
            }
        }
        return newlyCached
    }

    suspend fun downloadBookEpub(
        doc: ReaderDocumentEntity,
        preloadedRawSourceUrl: String? = null,
    ): ReaderDocumentEntity? = bookDownloader.downloadBookEpub(doc, preloadedRawSourceUrl)

    suspend fun scanLocalBookSeriesMetadata(doc: ReaderDocumentEntity): EpubSeriesMetadata? =
        bookDownloader.scanLocalBookSeriesMetadata(doc)

    internal suspend fun scanLocalBookSeriesMetadataForBatch(
        doc: ReaderDocumentEntity,
    ): BookSeriesMetadataUpdate? = bookDownloader.scanLocalBookSeriesMetadataForBatch(doc)

    suspend fun sniffRemoteBookSeriesMetadata(
        doc: ReaderDocumentEntity,
        preloadedRawSourceUrl: String? = null,
    ): EpubSeriesMetadata? = bookDownloader.sniffRemoteBookSeriesMetadata(doc, preloadedRawSourceUrl)

    internal suspend fun sniffRemoteBookSeriesMetadataForBatch(
        doc: ReaderDocumentEntity,
        preloadedRawSourceUrl: String? = null,
    ): BookSeriesMetadataUpdate? =
        bookDownloader.sniffRemoteBookSeriesMetadataForBatch(doc, preloadedRawSourceUrl)

    suspend fun loadParsedDocument(
        doc: ReaderDocumentEntity,
        readingCharsPerMinute: Float = ReadingPaceTracker.DEFAULT_CHARS_PER_MINUTE,
        nowEpochMs: Long = nowMs(),
    ): ParsedDocument {
        val expectedGen = downloadGeneration.get()
        val expectedTab = doc.resolvedTabSlot
        val expectedTabGen = tabGenerations[expectedTab]?.get() ?: 0L
        return withContext(ioDispatcher) {
            if (!isGenerationValid(expectedGen, expectedTab, expectedTabGen)) {
                throw CancellationException("Download generation invalidated")
            }
            val ensured = if (hasValidLocalContent(doc)) {
                doc
            } else {
                downloadDocument(doc) ?: throw IllegalStateException("Unable to download content for ${doc.id}")
            }
            if (!isGenerationValid(expectedGen, expectedTab, expectedTabGen)) {
                throw CancellationException("Download generation invalidated")
            }
            val contentFile = ensured.localContentPath?.let(::File)
                ?: throw IllegalStateException("Missing local content path for ${doc.id}")

            if (ensured.kind == DocumentKinds.BOOK) {
                bookDownloader.parseBookEpubForDisplay(
                    ensured = ensured,
                    contentFile = contentFile,
                    expectedGen = expectedGen,
                    expectedTab = expectedTab,
                    expectedTabGen = expectedTabGen,
                )
            } else {
                val html = readBoundedHtmlFile(contentFile, MAX_HTML_BYTES)
                val parsed = HtmlBlockParser.parseDocument(
                    docId = ensured.id,
                    title = ensured.title,
                    author = ensured.author.takeIf { it.isNotBlank() },
                    html = html,
                    imageResolver = { src -> resolveCachedArticleImage(ensured.id, src) },
                    baseUrl = ensured.sourceUrl,
                )
                val docForMeta = if (ensured.charCount > 0) {
                    ensured
                } else {
                    ensured.copy(charCount = parsed.totalChars)
                }
                val metaLine = EInkFormatters.formatReaderArticleHeaderMeta(
                    doc = docForMeta,
                    charsPerMinute = readingCharsPerMinute,
                    nowEpochMs = nowEpochMs,
                )
                if (!isGenerationValid(expectedGen, expectedTab, expectedTabGen)) {
                    throw CancellationException("Download generation invalidated")
                }
                parsed.withArticleHeader(
                    title = ensured.title,
                    metaLine = metaLine,
                    titleUrl = ensured.sourceUrl,
                )
            }
        }
    }

    /**
     * Best-effort background backfill for missing inline images and embed thumbnails on already-downloaded
     * articles, plus unmetered Wi-Fi full-res upgrades for RSS `.sm.*` previews.
     * Never holds `mutexFor(doc.id)` across network I/O and respects [canAutoBackfill], [canUpgradeFeedImagesOnWifi], and 24h `.fail` markers.
     */
    suspend fun backfillMissingInlineImages(doc: ReaderDocumentEntity): Boolean {
        val expectedGen = downloadGeneration.get()
        val expectedTab = doc.resolvedTabSlot
        val expectedTabGen = tabGenerations[expectedTab]?.get() ?: 0L
        return withContext(ioDispatcher) {
            if (doc.kind == DocumentKinds.BOOK) return@withContext false
            if (!isGenerationValid(expectedGen, expectedTab, expectedTabGen)) return@withContext false
            val metrics = screenMetricsProvider()
            val colorMode = artworkRepository.isColorMode
            val allowMissingDownload = canAutoBackfill()
            val allowPreviewUpgrade = isRssFeedArticle(doc) &&
                canUpgradeFeedImagesOnWifi() &&
                metrics.shouldUpgradeFeedPreviewOnOpen(colorMode)
            if (!allowMissingDownload && !allowPreviewUpgrade) return@withContext false

            val contentFile = doc.localContentPath?.takeIf { it.isNotBlank() }?.let(::File)
                ?: articleHtmlFile(doc.id)
            if (!contentFile.exists() || !contentFile.isFile || contentFile.length() <= 0L) {
                return@withContext false
            }
            val html = runCatching { readBoundedHtmlFile(contentFile, MAX_HTML_BYTES) }.getOrNull()
                ?.takeIf { it.isNotBlank() }
                ?: return@withContext false
            val parsed = HtmlBlockParser.parseBlocks(html)
            val now = nowMs()
            val targetUrls = collectRemoteInlineImageUrls(parsed.blocks).filter { imgUrl ->
                val fullRes = runCatching { articleInlineImageFile(doc.id, imgUrl, colorMode) }.getOrNull()
                if (fullRes != null && fullRes.exists() && fullRes.length() > 0L) {
                    false
                } else {
                    val preview = runCatching { articleInlinePreviewImageFile(doc.id, imgUrl, colorMode) }.getOrNull()
                    val hasPreview = preview != null && preview.exists() && preview.length() > 0L
                    val allowed = if (hasPreview) allowPreviewUpgrade else allowMissingDownload
                    if (!allowed) {
                        false
                    } else {
                        val failFile = runCatching { articleInlineFailMarkerFile(doc.id, imgUrl) }.getOrNull()
                        failFile == null || !hasFreshFailureMarker(failFile, now)
                    }
                }
            }
            if (targetUrls.isEmpty() || !isGenerationValid(expectedGen, expectedTab, expectedTabGen)) {
                return@withContext false
            }
            val (maxW, maxH) = if (isRssFeedArticle(doc)) {
                metrics.fullResInlineWidthPx to metrics.fullResInlineHeightPx
            } else {
                MonochromeArtworkRepository.MAX_INLINE_WIDTH_PX to MonochromeArtworkRepository.MAX_INLINE_HEIGHT_PX
            }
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
            ) > 0
        }
    }

    /**
     * Bounded parallel background image prefetch for RSS Feed articles using mode-matched Q80 JPEG
     * compression, storing `.sm.*` previews on large displays unless naturally small or full-res == preview.
     * Deletes opposite-mode siblings on write and writes a completion marker on clean finish.
     */
    suspend fun prefetchFeedArticleImages(
        doc: ReaderDocumentEntity,
        colorMode: Boolean = artworkRepository.isColorMode,
        maxImages: Int = DEFAULT_FEED_PREFETCH_MAX_IMAGES,
        maxRawBytes: Long = DEFAULT_FEED_PREFETCH_MAX_RAW_BYTES,
        concurrency: Int = DEFAULT_FEED_PREFETCH_CONCURRENCY,
        shouldContinue: () -> Boolean = { true },
    ): Boolean {
        if (!isRssFeedArticle(doc)) return false
        val expectedGen = downloadGeneration.get()
        val expectedTab = doc.resolvedTabSlot
        val expectedTabGen = tabGenerations[expectedTab]?.get() ?: 0L
        return withContext(ioDispatcher) {
            if (!isGenerationValid(expectedGen, expectedTab, expectedTabGen) || !shouldContinue()) {
                return@withContext false
            }
            val contentFile = doc.localContentPath?.takeIf { it.isNotBlank() }?.let(::File)
                ?: articleHtmlFile(doc.id)
            if (!contentFile.exists() || !contentFile.isFile || contentFile.length() <= 0L) {
                return@withContext false
            }
            if (hasFeedImagePrefetchMarker(doc.id, colorMode)) {
                return@withContext true
            }

            val html = runCatching { readBoundedHtmlFile(contentFile, MAX_HTML_BYTES) }.getOrNull()
                ?.takeIf { it.isNotBlank() }
                ?: return@withContext false
            val parsed = HtmlBlockParser.parseBlocks(html)
            val imageUrls = collectRemoteInlineImageUrls(parsed.blocks)
                .take(maxImages.coerceAtLeast(1))
            val imgDir = articleImagesDir(doc.id)
            if (imageUrls.isEmpty()) {
                return@withContext mutexFor(doc.id).withLock {
                    if (!isGenerationValid(expectedGen, expectedTab, expectedTabGen) ||
                        !shouldContinue() ||
                        !contentFile.exists()
                    ) {
                        false
                    } else {
                        imgDir.mkdirs()
                        runCatching { feedImagePrefetchMarkerFile(doc.id, !colorMode).delete() }
                        SafeKey.writeTextAtomically(feedImagePrefetchMarkerFile(doc.id, colorMode), "1")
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
            val remainingRawBytes = AtomicLong(maxRawBytes.coerceAtLeast(1L))
            val aborted = AtomicBoolean(false)
            val semaphore = Semaphore(concurrency.coerceAtLeast(1))
            val now = nowMs()

            coroutineScope {
                imageUrls.map { rawUrl ->
                    async {
                        semaphore.withPermit {
                            currentCoroutineContext().ensureActive()
                            if (aborted.get() ||
                                !shouldContinue() ||
                                !isGenerationValid(expectedGen, expectedTab, expectedTabGen) ||
                                !contentFile.exists()
                            ) {
                                aborted.set(true)
                                return@withPermit
                            }
                            val imgUrl = rawUrl.trim()
                            if (!isSupportedHttpImageUrl(imgUrl)) return@withPermit
                            val fullResFile = runCatching {
                                articleInlineImageFile(doc.id, imgUrl, colorMode)
                            }.getOrNull() ?: return@withPermit
                            val previewFile = runCatching {
                                articleInlinePreviewImageFile(doc.id, imgUrl, colorMode)
                            }.getOrNull() ?: return@withPermit
                            val oppositeFull = runCatching {
                                articleInlineImageFile(doc.id, imgUrl, !colorMode)
                            }.getOrNull()
                            val oppositePreview = runCatching {
                                articleInlinePreviewImageFile(doc.id, imgUrl, !colorMode)
                            }.getOrNull()

                            if (fullResFile.exists() && fullResFile.length() > 0L) {
                                mutexFor(doc.id).withLock {
                                    runCatching { previewFile.delete() }
                                    oppositeFull?.let { runCatching { it.delete() } }
                                    oppositePreview?.let { runCatching { it.delete() } }
                                    runCatching { feedImagePrefetchMarkerFile(doc.id, !colorMode).delete() }
                                }
                                return@withPermit
                            }
                            if (upgradeOnOpenNeeded && previewFile.exists() && previewFile.length() > 0L) {
                                mutexFor(doc.id).withLock {
                                    oppositeFull?.let { runCatching { it.delete() } }
                                    oppositePreview?.let { runCatching { it.delete() } }
                                    runCatching { feedImagePrefetchMarkerFile(doc.id, !colorMode).delete() }
                                }
                                return@withPermit
                            }

                            val failMarkerFile = runCatching {
                                articleInlineFailMarkerFile(doc.id, imgUrl)
                            }.getOrNull() ?: return@withPermit
                            if (hasFreshFailureMarker(failMarkerFile, now)) return@withPermit

                            val budgetBefore = remainingRawBytes.get()
                            if (budgetBefore <= 0L) return@withPermit

                            val extracted = try {
                                assetDownloader.streamRemoteAsset(
                                    url = imgUrl,
                                    account = null,
                                    includeAccountAuthIfSameOrigin = false,
                                    acceptHeader = INLINE_IMAGE_ACCEPT_HEADER,
                                ) { stream ->
                                    GifFirstFrameExtractor.extractFirstFrameOrBoundedBytes(
                                        input = stream,
                                        maxNonGifBytes = budgetBefore.coerceAtMost(Int.MAX_VALUE.toLong()).toInt(),
                                        maxGifFrameBytes = budgetBefore.coerceAtMost(Int.MAX_VALUE.toLong()).toInt(),
                                    )
                                }
                            } catch (e: CancellationException) {
                                throw e
                            } catch (_: Throwable) {
                                null
                            }

                            if (!shouldContinue() ||
                                !isGenerationValid(expectedGen, expectedTab, expectedTabGen) ||
                                !contentFile.exists()
                            ) {
                                aborted.set(true)
                                return@withPermit
                            }
                            if (extracted == null) {
                                if (budgetBefore >= maxRawBytes) {
                                    mutexFor(doc.id).withLock {
                                        if (!aborted.get() &&
                                            shouldContinue() &&
                                            isGenerationValid(expectedGen, expectedTab, expectedTabGen) &&
                                            contentFile.exists()
                                        ) {
                                            writeFailureMarker(failMarkerFile, now)
                                        }
                                    }
                                }
                                return@withPermit
                            }
                            if (!tryConsumeByteBudget(remainingRawBytes, extracted.firstFrameBytes.size.toLong())) {
                                return@withPermit
                            }

                            val sniffedDims = ImageHeaderSniffer.sniffBytes(extracted.firstFrameBytes)
                            val naturallySmall = sniffedDims != null &&
                                sniffedDims.first in 1..previewMaxW &&
                                sniffedDims.second in 1..previewMaxH
                            val saveAsFinal = !upgradeOnOpenNeeded || naturallySmall
                            val destFile = if (saveAsFinal) fullResFile else previewFile
                            val targetW = if (saveAsFinal) fullResW else previewMaxW
                            val targetH = if (saveAsFinal) fullResH else previewMaxH

                            currentCoroutineContext().ensureActive()
                            val written = mutexFor(doc.id).withLock {
                                if (aborted.get() ||
                                    !shouldContinue() ||
                                    !isGenerationValid(expectedGen, expectedTab, expectedTabGen) ||
                                    !contentFile.exists()
                                ) {
                                    aborted.set(true)
                                    null
                                } else {
                                    imgDir.mkdirs()
                                    val result = runCatching {
                                        artworkRepository.transcodeCompressedBytesToCachedFile(
                                            rawBytes = extracted.firstFrameBytes,
                                            destFile = destFile,
                                            maxWidthPx = targetW,
                                            maxHeightPx = targetH,
                                            colorMode = colorMode,
                                            quality = MonochromeArtworkRepository.PREVIEW_IMAGE_JPEG_QUALITY,
                                        )
                                    }.getOrNull()
                                    if (result != null && result.exists() && result.length() > 0L) {
                                        if (saveAsFinal) {
                                            runCatching { previewFile.delete() }
                                        }
                                        oppositeFull?.let { runCatching { it.delete() } }
                                        oppositePreview?.let { runCatching { it.delete() } }
                                        runCatching { feedImagePrefetchMarkerFile(doc.id, !colorMode).delete() }
                                        runCatching { failMarkerFile.delete() }
                                        if (extracted.isAnimated || GifFirstFrameExtractor.isLikelyAnimatedUrl(imgUrl)) {
                                            runCatching { articleInlineAnimatedMarkerFile(doc.id, imgUrl) }.getOrNull()
                                                ?.let { markerFile -> runCatching { SafeKey.writeTextAtomically(markerFile, "1") } }
                                        }
                                    }
                                    result
                                }
                            }
                            if (written == null && !aborted.get() && shouldContinue() &&
                                isGenerationValid(expectedGen, expectedTab, expectedTabGen) &&
                                contentFile.exists()
                            ) {
                                mutexFor(doc.id).withLock {
                                    if (!aborted.get() &&
                                        shouldContinue() &&
                                        isGenerationValid(expectedGen, expectedTab, expectedTabGen) &&
                                        contentFile.exists()
                                    ) {
                                        writeFailureMarker(failMarkerFile, now)
                                    }
                                }
                            }
                        }
                    }
                }.awaitAll()
            }

            if (aborted.get() ||
                !shouldContinue() ||
                !isGenerationValid(expectedGen, expectedTab, expectedTabGen) ||
                !contentFile.exists()
            ) {
                return@withContext false
            }

            mutexFor(doc.id).withLock {
                if (aborted.get() ||
                    !shouldContinue() ||
                    !isGenerationValid(expectedGen, expectedTab, expectedTabGen) ||
                    !contentFile.exists()
                ) {
                    false
                } else {
                    imgDir.mkdirs()
                    runCatching { feedImagePrefetchMarkerFile(doc.id, !colorMode).delete() }
                    SafeKey.writeTextAtomically(feedImagePrefetchMarkerFile(doc.id, colorMode), "1")
                    true
                }
            }
        }
    }

    private fun tryConsumeByteBudget(remainingAtomic: AtomicLong, bytes: Long): Boolean {
        while (true) {
            val cur = remainingAtomic.get()
            if (bytes > cur) return false
            if (remainingAtomic.compareAndSet(cur, cur - bytes)) return true
        }
    }

    /**
     * Best-effort backfill of [ReaderDocumentEntity.sourceUrl] for already-downloaded legacy
     * articles whose metadata predates `sourceUrl` persistence.
     */
    suspend fun backfillMissingSourceUrl(doc: ReaderDocumentEntity): String? {
        if (doc.kind == DocumentKinds.BOOK || !doc.sourceUrl.isNullOrBlank()) return null
        val expectedGen = downloadGeneration.get()
        val expectedTab = doc.resolvedTabSlot
        val expectedTabGen = tabGenerations[expectedTab]?.get() ?: 0L
        return withContext(ioDispatcher) {
            if (!isGenerationValid(expectedGen, expectedTab, expectedTabGen)) return@withContext null
            val existing = documentDao.getById(doc.id)?.sourceUrl
                ?.let(PlainTextSanitizer::sanitizeHttpUrl)
            if (existing != null) return@withContext existing

            val resolvedBackend = resolveBackend(doc.resolvedTabSlot, AccountId(doc.accountId))
            val fetched = try {
                when (doc.resolvedTabSlot) {
                    TabSlot.FEED -> resolvedBackend?.feedBackend?.fetchArticleHtml(
                        resolvedBackend.account,
                        doc.remoteId,
                    )
                    TabSlot.LATER -> resolvedBackend?.laterBackend?.fetchArticleHtml(
                        resolvedBackend.account,
                        doc.remoteId,
                    )
                    TabSlot.BOOKS -> null
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Throwable) {
                null
            } ?: return@withContext null

            val resolved = PlainTextSanitizer.sanitizeHttpUrl(fetched.sourceUrl)
                ?: return@withContext null
            if (!isGenerationValid(expectedGen, expectedTab, expectedTabGen)) return@withContext null
            currentCoroutineContext().ensureActive()
            documentDao.updateSourceUrl(doc.id, resolved)
            resolved
        }
    }

    fun resolveCachedArticleImage(docId: String, rawSrc: String): ResolvedImageAsset? {
        val trimmed = rawSrc.trim()
        if (!isSupportedHttpImageUrl(trimmed)) return null
        val imgFile = resolveCachedInlineImageFile(docId, trimmed) ?: return null
        val dims = ImageHeaderSniffer.sniffFile(imgFile)
        val hasAnimatedMarker = runCatching {
            articleInlineAnimatedMarkerFile(docId, trimmed).exists()
        }.getOrDefault(false)
        return ResolvedImageAsset(
            resolvedSrc = trimmed,
            localPath = imgFile.absolutePath,
            intrinsicWidth = dims?.first ?: 0,
            intrinsicHeight = dims?.second ?: 0,
            isAnimated = hasAnimatedMarker || GifFirstFrameExtractor.isLikelyAnimatedUrl(trimmed),
        )
    }

    suspend fun getOrFetchAnimatedMediaFile(
        src: String,
        localPath: String?,
        fallbackAnimatedUrl: String? = null,
    ): File? {
        val expectedGen = downloadGeneration.get()
        return withContext(ioDispatcher) {
            if (downloadGeneration.get() != expectedGen) return@withContext null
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
                            !candidate.name.endsWith(ANIMATED_MARKER_SUFFIX) &&
                            !candidate.name.endsWith(INLINE_FAIL_MARKER_SUFFIX) &&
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
                isSupportedHttpImageUrl(it) && GifFirstFrameExtractor.isLikelyAnimatedUrl(it)
            }
            val cacheKeyUrl = when {
                isSupportedHttpImageUrl(trimmedSrc) &&
                    (trimmedFallback == null || GifFirstFrameExtractor.isLikelyAnimatedUrl(trimmedSrc)) -> trimmedSrc
                trimmedFallback != null -> trimmedFallback
                else -> candidates.first()
            }

            animatedMediaCacheDir.mkdirs()
            val dest = runCatching {
                SafeKey.resolveChildFile(animatedMediaCacheDir, cacheKeyUrl, ANIMATED_MEDIA_SUFFIX)
            }.getOrNull() ?: return@withContext null
            val failMarker = runCatching {
                SafeKey.resolveChildFile(animatedMediaCacheDir, cacheKeyUrl, ANIMATED_FAIL_MARKER_SUFFIX)
            }.getOrNull() ?: return@withContext null
            deleteLegacyAnimatedFailMarkers(cacheKeyUrl, trimmedSrc)
            if (hasFreshFailureMarker(failMarker)) {
                return@withContext null
            }
            val stemKey = SafeKey.toSafeFileStem(cacheKeyUrl)

            animatedMutexFor(stemKey).withLock {
                currentCoroutineContext().ensureActive()
                if (downloadGeneration.get() != expectedGen) return@withLock null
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
                    if (downloadGeneration.get() != expectedGen) return@withLock null
                    val candidatePart = runCatching {
                        SafeKey.resolveChildFile(animatedMediaCacheDir, candidateUrl, ANIMATED_MEDIA_PART_SUFFIX)
                    }.getOrNull() ?: continue

                    var attempt = 0
                    while (attempt < 2) {
                        currentCoroutineContext().ensureActive()
                        if (downloadGeneration.get() != expectedGen) return@withLock null
                        val hadExistingPart = candidatePart.exists() && candidatePart.length() > 0L
                        var errorForCandidate: Throwable? = null
                        val downloaded = try {
                            assetDownloader.downloadToFile(
                                url = candidateUrl,
                                destFile = dest,
                                resumePartFile = candidatePart,
                                maxBytes = MAX_ANIMATED_MEDIA_BYTES,
                                account = null,
                                includeAccountAuthIfSameOrigin = false,
                                acceptHeader = ANIMATED_MEDIA_ACCEPT_HEADER,
                            )
                        } catch (e: CancellationException) {
                            throw e
                        } catch (t: Throwable) {
                            errorForCandidate = t
                            null
                        }

                        if (downloaded == null) {
                            dest.delete()
                            if (downloadGeneration.get() != expectedGen) {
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

                        if (downloadGeneration.get() != expectedGen) {
                            downloaded.delete()
                            dest.delete()
                            candidatePart.delete()
                            return@withLock null
                        }
                        currentCoroutineContext().ensureActive()

                        if (GifFirstFrameExtractor.isAnimatedFile(downloaded)) {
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

                val shouldPersistFailureMarker = !sawTransientFailure && downloadGeneration.get() == expectedGen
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

    private fun isPermanentAssetFailure(error: Throwable): Boolean = when (error) {
        is BackendException.PermanentProtocol,
        is BackendException.Unauthorized,
        -> true
        else -> false
    }

    private fun deleteLegacyAnimatedFailMarkers(cacheKeyUrl: String, rawSrc: String) {
        runCatching {
            SafeKey.resolveChildFile(animatedMediaCacheDir, cacheKeyUrl, LEGACY_ANIMATED_FAIL_MARKER_SUFFIX).delete()
        }
        if (rawSrc.isNotEmpty() && rawSrc != cacheKeyUrl && isSupportedHttpImageUrl(rawSrc)) {
            runCatching {
                SafeKey.resolveChildFile(animatedMediaCacheDir, rawSrc, LEGACY_ANIMATED_FAIL_MARKER_SUFFIX).delete()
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
                if (name.endsWith(ANIMATED_MEDIA_PART_SUFFIX)) {
                    if (now - file.lastModified() > STALE_ANIMATED_PART_TTL_MS) {
                        file.delete()
                        continue
                    }
                } else if (name.endsWith(LEGACY_ANIMATED_FAIL_MARKER_SUFFIX)) {
                    file.delete()
                    continue
                } else if (name.endsWith(ANIMATED_FAIL_MARKER_SUFFIX)) {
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
                .filter { it != keepFile && it != keepMarkerFile && !it.name.endsWith(ANIMATED_MEDIA_PART_SUFFIX) }
                .sortedWith(
                    compareBy<File> { !it.name.endsWith(ANIMATED_MEDIA_SUFFIX) }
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

    private fun hasFreshFailureMarker(markerFile: File, currentMs: Long = nowMs()): Boolean =
        CacheFailureMarkers.isFresh(markerFile, currentMs, FAILURE_MARKER_TTL_MS)

    private fun writeFailureMarker(markerFile: File, currentMs: Long = nowMs()) {
        runCatching {
            CacheFailureMarkers.writeTimestampAtomically(markerFile, currentMs)
        }
    }

    suspend fun pruneDocumentContent(docId: String, clearCover: Boolean = false) = withContext(ioDispatcher) {
        mutexFor(docId).withLock {
            deleteDocumentLocalFilesUnlocked(docId)
            documentDao.updateDownloadState(
                id = docId,
                isDownloaded = false,
                localContentPath = null,
                localCoverPath = null,
                clearCover = clearCover,
            )
        }
    }

    internal suspend fun deleteDocumentLocalFiles(docId: String) {
        withContext(ioDispatcher) {
            mutexFor(docId).withLock {
                deleteDocumentLocalFilesUnlocked(docId)
            }
        }
    }

    internal suspend fun deleteDocumentLocalFilesIfMissing(
        docId: String,
        isMissingInDb: suspend () -> Boolean,
    ) {
        withContext(ioDispatcher) {
            mutexFor(docId).withLock {
                if (isMissingInDb()) {
                    deleteDocumentLocalFilesUnlocked(docId)
                }
            }
        }
    }

    private fun deleteDocumentLocalFilesUnlocked(docId: String) {
        runCatching { articleHtmlFile(docId).delete() }
        runCatching { File(articlesDir, "${articleHtmlFile(docId).name}.tmp").delete() }
        runCatching { articleImagesDir(docId).deleteRecursively() }
        runCatching { bookEpubFile(docId).delete() }
        runCatching { bookEpubPartFile(docId).delete() }
        runCatching { SafeKey.resolveChildDir(epubAssetsCacheDir, docId).deleteRecursively() }
    }

    suspend fun deleteArticleImagesOnly(docId: String) {
        withContext(ioDispatcher) {
            mutexFor(docId).withLock {
                runCatching { articleImagesDir(docId).deleteRecursively() }
            }
        }
    }

    suspend fun clearUnpinnedCache(pinnedDocIds: Set<String>) = withContext(ioDispatcher) {
        val localDocs = documentDao.getDownloadedOrLocalDocs()
        val unpinnedCachedIds = ArrayList<String>()
        for (doc in localDocs) {
            if (doc.id !in pinnedDocIds) {
                mutexFor(doc.id).withLock {
                    deleteDocumentLocalFilesUnlocked(doc.id)
                }
                unpinnedCachedIds.add(doc.id)
            }
        }
        if (unpinnedCachedIds.isNotEmpty()) {
            documentDao.resetUnpinnedDownloadStateByIds(unpinnedCachedIds)
        }
        val allowedStems = pinnedDocIds.mapTo(HashSet()) { SafeKey.toSafeFileStem(it) }
        articlesDir.listFiles()?.forEach { file ->
            val stem = file.name.removeSuffix(".html").removeSuffix(".tmp")
            if (stem !in allowedStems) file.delete()
        }
        articleImagesRootDir.listFiles()?.forEach { dir ->
            if (dir.name !in allowedStems) dir.deleteRecursively()
        }
        booksDir.listFiles()?.forEach { file ->
            val stem = file.name.removeSuffix(".epub.part").removeSuffix(".epub")
            if (stem !in allowedStems) file.delete()
        }
        epubAssetsCacheDir.listFiles()?.forEach { dir ->
            if (dir.name !in allowedStems) dir.deleteRecursively()
        }
        animatedMediaCacheDir.listFiles()?.forEach { it.deleteRecursively() }
    }

    fun invalidateTabDownloads(tab: TabSlot) {
        tabGenerations[tab]?.incrementAndGet()
    }

    private fun isGenerationValid(
        expectedGen: Long,
        expectedTab: TabSlot?,
        expectedTabGen: Long,
    ): Boolean {
        if (downloadGeneration.get() != expectedGen) return false
        if (expectedTab != null && (tabGenerations[expectedTab]?.get() ?: 0L) != expectedTabGen) {
            return false
        }
        return true
    }

    internal fun currentTabGeneration(tab: TabSlot): Long =
        tabGenerations[tab]?.get() ?: 0L

    internal fun isTabGenerationValid(tab: TabSlot, expectedTabGen: Long): Boolean =
        (tabGenerations[tab]?.get() ?: 0L) == expectedTabGen

    internal suspend fun prepareInlineArticleFiles(
        doc: ReaderDocumentEntity,
        rawHtmlContent: String,
        isFullText: Boolean,
        downloadInlineImages: Boolean,
    ): PreparedInlineArticleFiles? {
        if (rawHtmlContent.isBlank()) return null
        val expectedGen = downloadGeneration.get()
        val expectedTab = doc.resolvedTabSlot
        val expectedTabGen = currentTabGeneration(expectedTab)
        return withContext(ioDispatcher) {
            if (!isGenerationValid(expectedGen, expectedTab, expectedTabGen)) return@withContext null
            mutexFor(doc.id).withLock {
                currentCoroutineContext().ensureActive()
                if (!isGenerationValid(expectedGen, expectedTab, expectedTabGen)) return@withLock null
                val liveRow = documentDao.getById(doc.id)
                if (liveRow != null && (
                        liveRow.location == DocumentLocations.ARCHIVE ||
                            (doc.resolvedTabSlot == TabSlot.FEED && liveRow.tabSlot == TabSlot.LATER.name) ||
                            (liveRow.isFullTextFetched && !isFullText)
                        )
                ) {
                    return@withLock null
                }
                val destHtmlFile = articleHtmlFile(doc.id)
                val htmlContent = capHtmlUtf8Bytes(rawHtmlContent, MAX_HTML_BYTES)
                val parsedPreview = HtmlBlockParser.parseBlocks(htmlContent)
                val parsedCharCount = parsedPreview.blocks.sumOf { it.charLength() }.coerceAtLeast(1)
                val (targetW, targetH) = targetFullResInlineDims(doc)
                if (downloadInlineImages) {
                    val remoteImageUrls = collectRemoteInlineImageUrls(parsedPreview.blocks)
                    fetchAndCacheInlineImages(
                        docId = doc.id,
                        imageUrls = remoteImageUrls,
                        expectedGen = expectedGen,
                        expectedTab = expectedTab,
                        expectedTabGen = expectedTabGen,
                        maxWidthPx = targetW,
                        maxHeightPx = targetH,
                    )
                }
                currentCoroutineContext().ensureActive()
                if (!isGenerationValid(expectedGen, expectedTab, expectedTabGen)) {
                    return@withLock null
                }
                val postFetchLive = documentDao.getById(doc.id)
                if (postFetchLive != null && (
                        postFetchLive.location == DocumentLocations.ARCHIVE ||
                            (doc.resolvedTabSlot == TabSlot.FEED && postFetchLive.tabSlot == TabSlot.LATER.name) ||
                            (postFetchLive.isFullTextFetched && !isFullText)
                        )
                ) {
                    return@withLock null
                }
                SafeKey.writeTextAtomically(destHtmlFile, htmlContent)
                if (!isGenerationValid(expectedGen, expectedTab, expectedTabGen)) {
                    runCatching { destHtmlFile.delete() }
                    return@withLock null
                }
                PreparedInlineArticleFiles(
                    docId = doc.id,
                    isFullText = isFullText,
                    htmlFile = destHtmlFile,
                    charCount = parsedCharCount,
                )
            }
        }
    }

    internal suspend fun prepareRawInlineHtmlFile(
        doc: ReaderDocumentEntity,
        rawHtmlContent: String,
        isFullText: Boolean,
        skipIfAlreadyDownloaded: Boolean = false,
        requireExistingRow: Boolean = false,
    ): PreparedInlineArticleFiles? {
        if (rawHtmlContent.isBlank()) return null
        val expectedGen = downloadGeneration.get()
        val expectedTab = doc.resolvedTabSlot
        val expectedTabGen = currentTabGeneration(expectedTab)
        return withContext(ioDispatcher) {
            if (!isGenerationValid(expectedGen, expectedTab, expectedTabGen)) return@withContext null
            mutexFor(doc.id).withLock {
                currentCoroutineContext().ensureActive()
                if (!isGenerationValid(expectedGen, expectedTab, expectedTabGen)) return@withLock null
                val liveRow = documentDao.getById(doc.id)
                if ((requireExistingRow && liveRow == null) ||
                    liveRow?.location == DocumentLocations.ARCHIVE ||
                    (liveRow != null && doc.resolvedTabSlot == TabSlot.FEED && liveRow.tabSlot == TabSlot.LATER.name) ||
                    (liveRow != null && liveRow.isFullTextFetched && !isFullText) ||
                    (skipIfAlreadyDownloaded && liveRow != null && liveRow.isDownloaded && hasValidLocalContent(liveRow))
                ) {
                    return@withLock null
                }
                val destHtmlFile = articleHtmlFile(doc.id)
                val htmlContent = capHtmlUtf8Bytes(rawHtmlContent, MAX_HTML_BYTES)
                currentCoroutineContext().ensureActive()
                SafeKey.writeTextAtomically(destHtmlFile, htmlContent)
                if (!isGenerationValid(expectedGen, expectedTab, expectedTabGen)) {
                    runCatching { destHtmlFile.delete() }
                    return@withLock null
                }
                PreparedInlineArticleFiles(
                    docId = doc.id,
                    isFullText = isFullText,
                    htmlFile = destHtmlFile,
                    charCount = doc.charCount,
                )
            }
        }
    }

    suspend fun persistInlineArticleHtml(
        doc: ReaderDocumentEntity,
        rawHtmlContent: String,
        isFullText: Boolean,
        downloadInlineImages: Boolean,
    ): ReaderDocumentEntity? {
        if (rawHtmlContent.isBlank()) return null
        val expectedGen = downloadGeneration.get()
        val expectedTab = doc.resolvedTabSlot
        val expectedTabGen = tabGenerations[expectedTab]?.get() ?: 0L
        return withContext(ioDispatcher) {
            if (!isGenerationValid(expectedGen, expectedTab, expectedTabGen)) return@withContext null
            mutexFor(doc.id).withLock {
                currentCoroutineContext().ensureActive()
                if (!isGenerationValid(expectedGen, expectedTab, expectedTabGen)) return@withLock null
                val liveRow = documentDao.getById(doc.id)
                if (liveRow?.isFullTextFetched == true && !isFullText) {
                    return@withLock liveRow
                }
                val destHtmlFile = articleHtmlFile(doc.id)
                val htmlContent = capHtmlUtf8Bytes(rawHtmlContent, MAX_HTML_BYTES)
                val parsedPreview = HtmlBlockParser.parseBlocks(htmlContent)
                val parsedCharCount = parsedPreview.blocks.sumOf { it.charLength() }.coerceAtLeast(1)
                if (downloadInlineImages) {
                    val remoteImageUrls = collectRemoteInlineImageUrls(parsedPreview.blocks)
                    fetchAndCacheInlineImages(doc.id, remoteImageUrls, expectedGen, expectedTab, expectedTabGen)
                }
                currentCoroutineContext().ensureActive()
                if (!isGenerationValid(expectedGen, expectedTab, expectedTabGen)) {
                    return@withLock null
                }
                SafeKey.writeTextAtomically(destHtmlFile, htmlContent)
                if (!isGenerationValid(expectedGen, expectedTab, expectedTabGen)) {
                    runCatching { destHtmlFile.delete() }
                    return@withLock null
                }
                documentDao.updateFullTextState(
                    id = doc.id,
                    isFullTextFetched = isFullText,
                    isDownloaded = true,
                    localContentPath = destHtmlFile.absolutePath,
                    charCount = parsedCharCount,
                    wordCount = 0,
                    readingMinutes = 0,
                )
                documentDao.getById(doc.id) ?: doc.copy(
                    isFullTextFetched = isFullText,
                    isDownloaded = true,
                    localContentPath = destHtmlFile.absolutePath,
                    charCount = parsedCharCount,
                )
            }
        }
    }

    suspend fun writeFullTextArticle(
        doc: ReaderDocumentEntity,
        extracted: ExtractedArticleContent,
    ): ReaderDocumentEntity? {
        if (extracted.htmlContent.isBlank()) return null
        val expectedGen = downloadGeneration.get()
        val expectedTab = doc.resolvedTabSlot
        val expectedTabGen = tabGenerations[expectedTab]?.get() ?: 0L
        return withContext(ioDispatcher) {
            if (!isGenerationValid(expectedGen, expectedTab, expectedTabGen)) return@withContext null
            mutexFor(doc.id).withLock {
                currentCoroutineContext().ensureActive()
                if (!isGenerationValid(expectedGen, expectedTab, expectedTabGen)) return@withLock null
                if (documentDao.getById(doc.id) == null) return@withLock null
                val destHtmlFile = articleHtmlFile(doc.id)
                val htmlContent = capHtmlUtf8Bytes(extracted.htmlContent, MAX_HTML_BYTES)
                val parsedPreview = HtmlBlockParser.parseBlocks(htmlContent)
                val parsedCharCount = parsedPreview.blocks.sumOf { it.charLength() }.coerceAtLeast(1)
                val remoteImageUrls = collectRemoteInlineImageUrls(parsedPreview.blocks)
                val imgDir = articleImagesDir(doc.id)
                for (rawImgUrl in remoteImageUrls) {
                    val trimmed = rawImgUrl.trim()
                    if (!isSupportedHttpImageUrl(trimmed)) continue
                    runCatching {
                        SafeKey.resolveChildFile(imgDir, trimmed, INLINE_FAIL_MARKER_SUFFIX).delete()
                    }
                }
                fetchAndCacheInlineImages(doc.id, remoteImageUrls, expectedGen, expectedTab, expectedTabGen)
                currentCoroutineContext().ensureActive()
                if (!isGenerationValid(expectedGen, expectedTab, expectedTabGen) ||
                    documentDao.getById(doc.id) == null
                ) {
                    runCatching { articleImagesDir(doc.id).deleteRecursively() }
                    return@withLock null
                }

                SafeKey.writeTextAtomically(destHtmlFile, htmlContent)
                if (!isGenerationValid(expectedGen, expectedTab, expectedTabGen)) {
                    runCatching { destHtmlFile.delete() }
                    return@withLock null
                }

                val wordCount = (extracted.wordCount ?: 0).coerceAtLeast(0)
                val readingMinutes = if (wordCount > 0) {
                    (wordCount / 220.0).roundToInt().coerceAtLeast(1)
                } else {
                    0
                }
                val cleanTitle = extracted.title?.let { PlainTextSanitizer.sanitizeTitle(it) }?.takeIf { it.isNotEmpty() }
                val cleanAuthor = extracted.author?.let { PlainTextSanitizer.sanitizeAuthor(it) }?.takeIf { it.isNotEmpty() }
                val cleanSourceUrl = extracted.sourceUrl?.let { PlainTextSanitizer.sanitizeHttpUrl(it) }

                documentDao.updateFullTextState(
                    id = doc.id,
                    isFullTextFetched = true,
                    isDownloaded = true,
                    localContentPath = destHtmlFile.absolutePath,
                    charCount = parsedCharCount,
                    wordCount = wordCount,
                    readingMinutes = readingMinutes,
                    title = cleanTitle,
                    author = cleanAuthor,
                    sourceUrl = cleanSourceUrl,
                )
                documentDao.getById(doc.id) ?: doc.copy(
                    isFullTextFetched = true,
                    isDownloaded = true,
                    localContentPath = destHtmlFile.absolutePath,
                    charCount = parsedCharCount,
                    wordCount = if (wordCount > 0) wordCount else doc.wordCount,
                    readingMinutes = if (readingMinutes > 0) readingMinutes else doc.readingMinutes,
                    title = cleanTitle ?: doc.title,
                    author = cleanAuthor ?: doc.author,
                    sourceUrl = cleanSourceUrl ?: doc.sourceUrl,
                )
            }
        }
    }

    suspend fun clearAllLocalFiles() {
        downloadGeneration.incrementAndGet()
        withContext(ioDispatcher) {
            articlesDir.listFiles()?.forEach { it.deleteRecursively() }
            articleImagesRootDir.listFiles()?.forEach { it.deleteRecursively() }
            booksDir.listFiles()?.forEach { it.deleteRecursively() }
            epubAssetsCacheDir.listFiles()?.forEach { it.deleteRecursively() }
            animatedMediaCacheDir.listFiles()?.forEach { it.deleteRecursively() }
            artworkRepository.clearAllCovers()
            faviconCacheRepository?.clearCache()
        }
    }

    suspend fun computeStorageStats(): StorageStats = withContext(ioDispatcher) {
        val articleFiles = articlesDir.listFiles()?.filter { it.isFile && it.name.endsWith(".html") }.orEmpty()
        val htmlBytes = articleFiles.sumOf { it.length() }
        val inlineImgBytes = sumDirBytes(articleImagesRootDir) + sumDirBytes(animatedMediaCacheDir)
        val bookFiles = booksDir.listFiles()?.filter { it.isFile && it.name.endsWith(".epub") }.orEmpty()
        val epubBytes = bookFiles.sumOf { it.length() } + sumDirBytes(epubAssetsCacheDir)
        val coverBytes = artworkRepository.totalCoverBytes()
        val faviconBytes = faviconCacheRepository?.totalDiskBytes() ?: 0L

        StorageStats(
            cachedArticleCount = articleFiles.size,
            cachedBookCount = bookFiles.size,
            articleBytes = htmlBytes + inlineImgBytes,
            bookBytes = epubBytes,
            coverBytes = coverBytes,
            faviconBytes = faviconBytes,
        )
    }

    private fun sumDirBytes(dir: File): Long {
        if (!dir.exists()) return 0L
        var sum = 0L
        dir.walkTopDown().forEach { f ->
            if (f.isFile) sum += f.length()
        }
        return sum
    }

    private fun isReadableZip(file: File): Boolean = bookDownloader.isReadableZip(file)

    private fun isSupportedHttpImageUrl(url: String): Boolean =
        url.length in 8..MAX_IMAGE_URL_CHARS &&
            (url.startsWith("http://", ignoreCase = true) || url.startsWith("https://", ignoreCase = true))

    private fun readBoundedHtmlFile(file: File, maxBytes: Int): String {
        if (!file.exists() || !file.isFile) return ""
        val length = file.length()
        if (length <= 0L) return ""
        if (length <= maxBytes.toLong()) {
            return file.readText(StandardCharsets.UTF_8)
        }
        val cappedBytes = ByteArray(maxBytes)
        val actual = file.inputStream().use { input ->
            var offset = 0
            while (offset < maxBytes) {
                val r = input.read(cappedBytes, offset, maxBytes - offset)
                if (r < 0) break
                offset += r
            }
            offset
        }
        // Trim any trailing incomplete UTF-8 multi-byte sequence
        var validLen = actual
        while (validLen > 0 && (cappedBytes[validLen - 1].toInt() and 0xC0) == 0x80 && actual - validLen < 4) {
            validLen--
        }
        if (validLen > 0 && (cappedBytes[validLen - 1].toInt() and 0x80) != 0) {
            val lead = cappedBytes[validLen - 1].toInt() and 0xFF
            val expectedSeqLen = when {
                (lead and 0xE0) == 0xC0 -> 2
                (lead and 0xF0) == 0xE0 -> 3
                (lead and 0xF8) == 0xF0 -> 4
                else -> 1
            }
            if (actual - (validLen - 1) < expectedSeqLen) {
                validLen--
            }
        }
        return String(cappedBytes, 0, validLen.coerceAtLeast(0), StandardCharsets.UTF_8)
    }

    internal fun capHtmlUtf8Bytes(html: String, maxBytes: Int = MAX_HTML_BYTES): String {
        if (maxBytes <= 0 || html.isEmpty()) return ""
        if (html.length <= maxBytes / 4) return html
        var utf8Bytes = 0
        var i = 0
        val len = html.length
        while (i < len) {
            val ch = html[i]
            val charBytes: Int
            val step: Int
            if (ch.code <= 0x7F) {
                charBytes = 1
                step = 1
            } else if (ch.code <= 0x7FF) {
                charBytes = 2
                step = 1
            } else if (Character.isHighSurrogate(ch) && i + 1 < len && Character.isLowSurrogate(html[i + 1])) {
                charBytes = 4
                step = 2
            } else {
                charBytes = 3
                step = 1
            }
            if (utf8Bytes + charBytes > maxBytes) {
                return html.substring(0, i)
            }
            utf8Bytes += charBytes
            i += step
        }
        return html
    }

    private fun escapeBasicHtml(raw: String): String =
        raw.replace("&", "&amp;")
            .replace("<", "&lt;")
            .replace(">", "&gt;")

    companion object {
        const val MAX_HTML_BYTES = 8 * 1024 * 1024
        const val MAX_IMAGE_URL_CHARS = 2048
        const val MAX_INLINE_IMAGES_PER_ARTICLE = 60
        const val MAX_ANIMATED_MEDIA_BYTES = 48L * 1024L * 1024L
        const val MAX_ANIMATED_CACHE_TOTAL_BYTES = 128L * 1024L * 1024L
        const val FAILURE_MARKER_TTL_MS = CacheFailureMarkers.FAILURE_MARKER_TTL_MS
        const val STALE_ANIMATED_PART_TTL_MS = 60L * 60L * 1000L
        private const val LOCK_STRIPE_COUNT = 64

        const val DEFAULT_FEED_PREFETCH_MAX_IMAGES = 20
        const val DEFAULT_FEED_PREFETCH_MAX_RAW_BYTES = 4L * 1024L * 1024L
        const val DEFAULT_FEED_PREFETCH_CONCURRENCY = 4
        const val FEED_PREFETCH_MARKER_MONO = ".prefetch_mono_v1"
        const val FEED_PREFETCH_MARKER_COLOR = ".prefetch_color_v1"

        private const val INLINE_IMAGE_ACCEPT_HEADER =
            "image/gif,image/webp,image/png,image/jpeg,*/*;q=0.8"
        private const val ANIMATED_MEDIA_ACCEPT_HEADER =
            "image/webp,image/gif,*/*;q=0.8"
        private const val ANIMATED_MARKER_SUFFIX = ".anim"
        private const val INLINE_FAIL_MARKER_SUFFIX = ".fail"
        private const val ANIMATED_MEDIA_SUFFIX = ".animbin"
        private const val ANIMATED_MEDIA_PART_SUFFIX = ".animbin.part"
        private const val LEGACY_ANIMATED_FAIL_MARKER_SUFFIX = ".animfail"
        private const val ANIMATED_FAIL_MARKER_SUFFIX = ".animfail2"
    }
}
