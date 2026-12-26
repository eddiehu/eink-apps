package com.epod.reader.data

import android.content.ComponentCallbacks2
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
import com.epod.reader.backends.model.TabSlot
import com.epod.reader.engine.DocBlock
import com.epod.reader.engine.EpubParseResult
import com.epod.reader.engine.EpubParser
import com.epod.reader.engine.EpubSeriesMetadata
import com.epod.reader.engine.HtmlBlockParser
import com.epod.reader.engine.ParsedDocument
import com.epod.reader.engine.ResolvedImageAsset
import com.epod.reader.engine.charLength
import com.epod.reader.ui.components.EInkFormatters
import java.io.File
import java.nio.charset.StandardCharsets
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.roundToInt
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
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

internal class RefCountedDocEpoch {
    @Volatile
    var epoch: Long = 0L
    var refs: Int = 0
}

internal class DocEpochLease(
    private val docId: String,
    private val entry: RefCountedDocEpoch,
    private val startEpoch: Long,
    private val onRelease: (String, RefCountedDocEpoch) -> Unit,
) {
    private var released = false

    fun isValid(): Boolean = entry.epoch == startEpoch

    fun release() {
        if (!released) {
            released = true
            onRelease(docId, entry)
        }
    }
}

internal inline fun <T> DocEpochLease.useLease(block: (isEpochValid: () -> Boolean) -> T): T =
    try {
        block(::isValid)
    } finally {
        release()
    }

class ContentDownloadManager(
    private val filesRootDir: File,
    private val cacheRootDir: File,
    private val assetDownloader: AssetDownloader,
    private val resolveBackend: (TabSlot, AccountId) -> ResolvedTabBackend?,
    private val documentDao: ReaderDocumentDao,
    private val artworkRepository: MonochromeArtworkRepository,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val maxAnimatedCacheTotalBytes: Long = MAX_ANIMATED_CACHE_TOTAL_BYTES,
    private val maxViewerCacheTotalBytes: Long = MAX_VIEWER_IMAGE_CACHE_BYTES,
    private val canAutoBackfill: () -> Boolean = { true },
    private val nowMs: () -> Long = System::currentTimeMillis,
    private val faviconCacheRepository: FaviconCacheRepository? = null,
    private val screenMetricsProvider: () -> DeviceScreenMetricsPx = { DeviceScreenMetricsPx.KOMPAKT_DEFAULT },
    private val canUpgradeFeedImagesOnWifi: () -> Boolean = { true },
    private val maxParsedBookCacheChars: Long = BookEpubAndSeriesDownloader.MAX_PARSED_BOOK_CACHE_CHARS,
    private val epubParser: (
        docId: String,
        epubFile: File,
        assetCacheRootDir: File,
        fallbackTitle: String,
        fallbackAuthor: String?,
        preferredImageSuffix: String,
        isCancelled: () -> Boolean,
    ) -> EpubParseResult = { docId, epubFile, assetCacheRootDir, fallbackTitle, fallbackAuthor, preferredImageSuffix, isCancelled ->
        EpubParser.parse(
            docId = docId,
            epubFile = epubFile,
            assetCacheRootDir = assetCacheRootDir,
            fallbackTitle = fallbackTitle,
            fallbackAuthor = fallbackAuthor,
            preferredImageSuffix = preferredImageSuffix,
            isCancelled = isCancelled,
        )
    },
) {
    val articlesDir: File = File(filesRootDir, "articles")
    val articleImagesRootDir: File = File(filesRootDir, "article_images")
    val booksDir: File = File(filesRootDir, "books")
    val epubAssetsCacheDir: File = File(cacheRootDir, "epub_assets")
    val animatedMediaCacheDir: File = File(cacheRootDir, "animated_media")
    val viewerImagesCacheDir: File = File(cacheRootDir, "viewer_images")

    private val perDocLocks = Array(LOCK_STRIPE_COUNT) { Mutex() }
    private val animatedMediaLocks = Array(LOCK_STRIPE_COUNT) { Mutex() }
    private val animatedCachePruneMutex = Mutex()
    private val viewerImageLocks = Array(LOCK_STRIPE_COUNT) { Mutex() }
    private val viewerCachePruneMutex = Mutex()
    private val viewerCacheGeneration = AtomicLong(0L)
    private val downloadGeneration = AtomicLong(0L)
    private val tabGenerations = TabSlot.entries.associateWith { AtomicLong(0L) }
    private val mapGuard = Any()
    private val activeDownloadRefCounts = HashMap<String, Int>()
    private val activeDocEpochsLock = Any()
    private val activeDocEpochs = HashMap<String, RefCountedDocEpoch>()
    private val bookDownloaderDelegate = lazy {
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
            acquireDocEpoch = ::acquireDocEpoch,
            mutexFor = ::mutexFor,
            markDownloading = ::markDownloading,
            currentDownloadGeneration = { downloadGeneration.get() },
            currentTabGeneration = { tab -> tabGenerations[tab]?.get() ?: 0L },
            maxParsedBookCacheChars = maxParsedBookCacheChars,
            epubParser = epubParser,
        )
    }
    private val bookDownloader: BookEpubAndSeriesDownloader by bookDownloaderDelegate

    private val inlineImageDownloader by lazy {
        ArticleInlineImageDownloader(
            assetDownloader = assetDownloader,
            documentDao = documentDao,
            artworkRepository = artworkRepository,
            ioDispatcher = ioDispatcher,
            animatedMediaCacheDir = animatedMediaCacheDir,
            maxAnimatedCacheTotalBytes = maxAnimatedCacheTotalBytes,
            nowMs = nowMs,
            canAutoBackfill = canAutoBackfill,
            screenMetricsProvider = screenMetricsProvider,
            canUpgradeFeedImagesOnWifi = canUpgradeFeedImagesOnWifi,
            articleHtmlFile = ::articleHtmlFile,
            articleImagesDir = ::articleImagesDir,
            hasValidLocalContent = ::hasValidLocalContent,
            isGenerationValid = ::isGenerationValid,
            acquireDocEpoch = ::acquireDocEpoch,
            mutexFor = ::mutexFor,
            animatedMutexFor = ::animatedMutexFor,
            animatedCachePruneMutex = animatedCachePruneMutex,
            currentDownloadGeneration = { downloadGeneration.get() },
            currentTabGeneration = { tab -> tabGenerations[tab]?.get() ?: 0L },
            resolveAccountForDoc = { doc ->
                doc.accountId.takeIf { it.isNotBlank() }?.let { id ->
                    resolveBackend(doc.resolvedTabSlot, AccountId(id))?.account
                }
            },
        )
    }

    private val viewerHighResImageCache by lazy {
        ViewerHighResImageCache(
            viewerImagesCacheDir = viewerImagesCacheDir,
            maxViewerCacheTotalBytes = maxViewerCacheTotalBytes,
            assetDownloader = assetDownloader,
            artworkRepository = artworkRepository,
            ioDispatcher = ioDispatcher,
            nowMs = nowMs,
            bookEpubFile = ::bookEpubFile,
            viewerMutexFor = ::viewerMutexFor,
            viewerCachePruneMutex = viewerCachePruneMutex,
            currentDownloadGeneration = { downloadGeneration.get() },
            currentTabGeneration = { tab -> tabGenerations[tab]?.get() ?: 0L },
            currentViewerCacheGeneration = { viewerCacheGeneration.get() },
            isGenerationValid = ::isGenerationValid,
            resolveAccountForDoc = { doc ->
                doc.accountId.takeIf { it.isNotBlank() }?.let { id ->
                    resolveBackend(doc.resolvedTabSlot, AccountId(id))?.account
                }
            },
        )
    }
    private val _activeDownloadsFlow = MutableStateFlow<Set<String>>(emptySet())
    val activeDownloadsFlow: StateFlow<Set<String>> = _activeDownloadsFlow.asStateFlow()

    internal fun mutexFor(docId: String): Mutex =
        perDocLocks[(docId.hashCode() and 0x7FFFFFFF) % LOCK_STRIPE_COUNT]

    internal fun acquireDocEpoch(docId: String): DocEpochLease {
        val entry: RefCountedDocEpoch
        val startEpoch: Long
        synchronized(activeDocEpochsLock) {
            entry = activeDocEpochs.getOrPut(docId) { RefCountedDocEpoch() }
            entry.refs++
            startEpoch = entry.epoch
        }
        return DocEpochLease(
            docId = docId,
            entry = entry,
            startEpoch = startEpoch,
            onRelease = ::releaseDocEpoch,
        )
    }

    private fun releaseDocEpoch(docId: String, entry: RefCountedDocEpoch) {
        synchronized(activeDocEpochsLock) {
            entry.refs--
            if (entry.refs <= 0 && activeDocEpochs[docId] === entry) {
                activeDocEpochs.remove(docId)
            }
        }
    }

    internal inline fun <T> withTrackedDocEpoch(
        docId: String,
        block: (isEpochValid: () -> Boolean) -> T,
    ): T = acquireDocEpoch(docId).useLease(block)

    private fun invalidateDocEpoch(docId: String) {
        synchronized(activeDocEpochsLock) {
            activeDocEpochs[docId]?.let { it.epoch = it.epoch + 1L }
        }
    }

    private fun invalidateAndSnapshotUnpinnedDocEpochs(pinnedDocIds: Set<String>): List<String> =
        synchronized(activeDocEpochsLock) {
            val unpinned = ArrayList<String>()
            for ((docId, entry) in activeDocEpochs) {
                if (docId !in pinnedDocIds) {
                    entry.epoch = entry.epoch + 1L
                    unpinned.add(docId)
                }
            }
            unpinned
        }

    private fun hasActiveDocEpoch(docId: String): Boolean =
        synchronized(activeDocEpochsLock) { activeDocEpochs.containsKey(docId) }

    private fun animatedMutexFor(keyStem: String): Mutex =
        animatedMediaLocks[(keyStem.hashCode() and 0x7FFFFFFF) % LOCK_STRIPE_COUNT]

    private fun viewerMutexFor(lockKey: String): Mutex =
        viewerImageLocks[(lockKey.hashCode() and 0x7FFFFFFF) % LOCK_STRIPE_COUNT]

    private fun markDownloading(docId: String, active: Boolean) {
        synchronized(mapGuard) {
            val prev = activeDownloadRefCounts[docId] ?: 0
            val next = if (active) prev + 1 else (prev - 1).coerceAtLeast(0)
            if (next > 0) {
                activeDownloadRefCounts[docId] = next
                if (docId !in _activeDownloadsFlow.value) {
                    _activeDownloadsFlow.value = _activeDownloadsFlow.value + docId
                }
            } else {
                activeDownloadRefCounts.remove(docId)
                if (docId in _activeDownloadsFlow.value) {
                    _activeDownloadsFlow.value = _activeDownloadsFlow.value - docId
                }
            }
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
        inlineImageDownloader.feedImagePrefetchMarkerFile(docId, colorMode)

    fun hasFeedImagePrefetchMarker(docId: String, colorMode: Boolean): Boolean =
        inlineImageDownloader.hasFeedImagePrefetchMarker(docId, colorMode)

    internal fun existingArticleImageDirStems(): Set<String> {
        val dirs = articleImagesRootDir.listFiles() ?: return emptySet()
        val stems = HashSet<String>(dirs.size)
        for (dir in dirs) {
            if (dir.isDirectory) stems.add(dir.name)
        }
        return stems
    }

    fun resolveCachedInlineImageFile(docId: String, imageUrl: String): File? =
        inlineImageDownloader.resolveCachedInlineImageFile(docId, imageUrl)

    private fun isRssFeedArticle(doc: ReaderDocumentEntity): Boolean =
        inlineImageDownloader.isRssFeedArticle(doc)

    private fun targetFullResInlineDims(doc: ReaderDocumentEntity?): Pair<Int, Int> =
        inlineImageDownloader.targetFullResInlineDims(doc)

    fun articleInlineAnimatedMarkerFile(docId: String, imageUrl: String): File =
        SafeKey.resolveChildFile(articleImagesDir(docId), imageUrl, ANIMATED_MARKER_SUFFIX)

    fun articleInlineFailMarkerFile(docId: String, imageUrl: String): File =
        SafeKey.resolveChildFile(articleImagesDir(docId), imageUrl, INLINE_FAIL_MARKER_SUFFIX)

    fun bookEpubFile(docId: String): File =
        SafeKey.resolveChildFile(booksDir, docId, ".epub")

    fun bookEpubPartFile(docId: String): File =
        SafeKey.resolveChildFile(booksDir, docId, ".epub.part")

    fun hasValidLocalContent(doc: ReaderDocumentEntity): Boolean =
        hasValidLocalContentPath(doc.localContentPath)

    internal fun hasValidLocalContentPath(path: String?): Boolean {
        val cleanPath = path?.takeIf { it.isNotBlank() } ?: return false
        val f = File(cleanPath)
        return f.exists() && f.isFile && f.length() > 0L
    }

    suspend fun downloadDocument(
        doc: ReaderDocumentEntity,
        preloadedHtml: String? = null,
        preloadedRawSourceUrl: String? = null,
        downloadInlineImages: Boolean = true,
    ): ReaderDocumentEntity? = when (doc.kind) {
        DocumentKinds.BOOK -> downloadBookEpub(doc, preloadedRawSourceUrl)
        else -> downloadArticle(
            doc = doc,
            preloadedHtml = preloadedHtml,
            downloadInlineImages = downloadInlineImages,
        )
    }

    suspend fun downloadArticle(
        doc: ReaderDocumentEntity,
        preloadedHtml: String? = null,
        downloadInlineImages: Boolean = true,
    ): ReaderDocumentEntity? {
        val expectedGen = downloadGeneration.get()
        val expectedTab = doc.resolvedTabSlot
        val expectedTabGen = tabGenerations[expectedTab]?.get() ?: 0L
        return withContext(ioDispatcher) {
            if (!isGenerationValid(expectedGen, expectedTab, expectedTabGen)) return@withContext null
            withTrackedDocEpoch(doc.id) { isEpochValid ->
                val destHtmlFile = articleHtmlFile(doc.id)
                var current: ReaderDocumentEntity = doc
                var alreadyDownloaded = false
                var hadExistingRow = false
                val initialValid = mutexFor(doc.id).withLock {
                    currentCoroutineContext().ensureActive()
                    if (!isGenerationValid(expectedGen, expectedTab, expectedTabGen) || !isEpochValid()) {
                        return@withLock false
                    }
                    val liveRow = documentDao.getById(doc.id)
                    hadExistingRow = liveRow != null
                    current = liveRow ?: doc
                    alreadyDownloaded = current.isDownloaded &&
                        destHtmlFile.exists() &&
                        destHtmlFile.length() > 0L &&
                        preloadedHtml == null
                    true
                }
                if (!initialValid) return@withTrackedDocEpoch null
                if (alreadyDownloaded) {
                    return@withTrackedDocEpoch current
                }

                markDownloading(doc.id, true)
                try {
                    var resolvedSourceUrl: String? = null
                    var resolvedIsFullText = current.isFullTextFetched
                    val resolvedBackend = resolveBackend(
                        current.resolvedTabSlot,
                        AccountId(current.accountId),
                    )
                    val rawHtmlContent = preloadedHtml?.takeIf { it.isNotBlank() }
                        ?: run {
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
                    if (!isGenerationValid(expectedGen, expectedTab, expectedTabGen) || !isEpochValid()) {
                        return@withTrackedDocEpoch null
                    }

                    val parsedPreview = HtmlBlockParser.parseBlocks(
                        html = htmlContent,
                        baseUrl = resolvedSourceUrl ?: current.sourceUrl,
                    )
                    val parsedCharCount = parsedPreview.blocks.sumOf { it.charLength() }.coerceAtLeast(1)

                    if (downloadInlineImages) {
                        val remoteImageUrls = inlineImageDownloader.collectRemoteInlineImageUrls(parsedPreview.blocks)
                        val (targetW, targetH) = targetFullResInlineDims(current)
                        inlineImageDownloader.fetchAndCacheInlineImages(
                            docId = doc.id,
                            imageUrls = remoteImageUrls,
                            expectedGen = expectedGen,
                            expectedTab = expectedTab,
                            expectedTabGen = expectedTabGen,
                            maxWidthPx = targetW,
                            maxHeightPx = targetH,
                            lockDiskMutations = true,
                            docAccount = resolvedBackend?.account,
                            isEpochValid = isEpochValid,
                        )
                    }

                    mutexFor(doc.id).withLock {
                        currentCoroutineContext().ensureActive()
                        val liveBeforeCommit = documentDao.getById(doc.id)
                        val rowDeleted = hadExistingRow && liveBeforeCommit == null
                        if (!isGenerationValid(expectedGen, expectedTab, expectedTabGen) ||
                            !isEpochValid() ||
                            rowDeleted
                        ) {
                            runCatching { destHtmlFile.delete() }
                            runCatching { articleImagesDir(doc.id).deleteRecursively() }
                            return@withLock null
                        }

                        SafeKey.writeTextAtomically(destHtmlFile, htmlContent, syncFd = false)

                        if (!isGenerationValid(expectedGen, expectedTab, expectedTabGen) || !isEpochValid()) {
                            runCatching { destHtmlFile.delete() }
                            runCatching { articleImagesDir(doc.id).deleteRecursively() }
                            return@withLock null
                        }
                        currentCoroutineContext().ensureActive()

                        val effectiveRow = liveBeforeCommit ?: current
                        val effectiveIsFullText = effectiveRow.isFullTextFetched || resolvedIsFullText
                        documentDao.updateFullTextState(
                            id = doc.id,
                            isFullTextFetched = effectiveIsFullText,
                            isDownloaded = true,
                            localContentPath = destHtmlFile.absolutePath,
                            charCount = parsedCharCount,
                            wordCount = 0,
                            readingMinutes = 0,
                            sourceUrl = resolvedSourceUrl?.takeIf { effectiveRow.sourceUrl.isNullOrBlank() },
                        )
                        documentDao.getById(doc.id) ?: effectiveRow.copy(
                            isDownloaded = true,
                            isFullTextFetched = effectiveIsFullText,
                            localContentPath = destHtmlFile.absolutePath,
                            charCount = parsedCharCount,
                            sourceUrl = resolvedSourceUrl ?: effectiveRow.sourceUrl,
                        )
                    }
                } finally {
                    markDownloading(doc.id, false)
                }
            }
        }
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

    fun peekCachedParsedBook(doc: ReaderDocumentEntity): ParsedDocument? {
        if (!doc.isBook || !bookDownloaderDelegate.isInitialized()) return null
        val contentFile = doc.localContentPath?.takeIf { it.isNotBlank() }?.let(::File)
            ?: bookEpubFile(doc.id)
        if (!contentFile.exists() || !contentFile.isFile || contentFile.length() <= 0L) return null
        return bookDownloader.peekCachedParsedBook(doc.accountId, doc.id, contentFile)
    }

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
                val seenRemoteUrls = HashSet<String>()
                val parsed = HtmlBlockParser.parseDocument(
                    docId = ensured.id,
                    title = ensured.title,
                    author = ensured.author.takeIf { it.isNotBlank() },
                    html = html,
                    imageResolver = { src -> resolveArticleImageForDisplay(ensured.id, src, seenRemoteUrls) },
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
    suspend fun backfillMissingInlineImages(
        doc: ReaderDocumentEntity,
        forceAllowMissingDownload: Boolean = false,
    ): Boolean =
        inlineImageDownloader.backfillMissingInlineImages(
            doc = doc,
            forceAllowMissingDownload = forceAllowMissingDownload,
        )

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
        sharedPermitSemaphore: Semaphore? = null,
        shouldContinue: () -> Boolean = { true },
    ): Boolean = inlineImageDownloader.prefetchFeedArticleImages(
        doc = doc,
        colorMode = colorMode,
        maxImages = maxImages,
        maxRawBytes = maxRawBytes,
        concurrency = concurrency,
        sharedPermitSemaphore = sharedPermitSemaphore,
        shouldContinue = shouldContinue,
    )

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

    fun resolveCachedArticleImage(docId: String, rawSrc: String): ResolvedImageAsset? =
        inlineImageDownloader.resolveCachedArticleImage(docId, rawSrc)

    fun resolveArticleImageForDisplay(
        docId: String,
        rawSrc: String,
        seenRemoteUrls: MutableSet<String>? = null,
    ): ResolvedImageAsset =
        inlineImageDownloader.resolveArticleImageForDisplay(docId, rawSrc, seenRemoteUrls)

    fun hasFreshInlineFailureMarkers(docId: String): Boolean =
        inlineImageDownloader.hasFreshInlineFailureMarkers(docId)

    fun canAutoBackfillNow(): Boolean =
        inlineImageDownloader.canAutoBackfillNow()

    suspend fun getOrFetchAnimatedMediaFile(
        src: String,
        localPath: String?,
        fallbackAnimatedUrl: String? = null,
        doc: ReaderDocumentEntity? = null,
    ): File? {
        val docAccount = doc?.accountId?.takeIf { it.isNotBlank() }?.let { id ->
            resolveBackend(doc.resolvedTabSlot, AccountId(id))?.account
        }
        return inlineImageDownloader.getOrFetchAnimatedMediaFile(
            src = src,
            localPath = localPath,
            fallbackAnimatedUrl = fallbackAnimatedUrl,
            docAccount = docAccount,
        )
    }

    suspend fun getOrFetchViewerHighResImage(
        doc: ReaderDocumentEntity?,
        image: DocBlock.ImageBlock,
    ): ViewerHighResImage? = viewerHighResImageCache.getOrFetchViewerHighResImage(
        doc = doc,
        image = image,
    )

    internal fun viewerImageFile(
        cacheKey: String,
        colorMode: Boolean = artworkRepository.isColorMode,
    ): File = viewerHighResImageCache.viewerImageFile(cacheKey, colorMode)

    internal fun viewerNoopMarkerFile(
        cacheKey: String,
        colorMode: Boolean = artworkRepository.isColorMode,
    ): File = viewerHighResImageCache.viewerNoopMarkerFile(cacheKey, colorMode)

    internal fun viewerFailMarkerFile(cacheKey: String): File =
        viewerHighResImageCache.viewerFailMarkerFile(cacheKey)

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

    internal suspend fun deleteDocumentLocalFilesIf(
        docId: String,
        shouldDelete: suspend () -> Boolean,
    ) {
        withContext(ioDispatcher) {
            mutexFor(docId).withLock {
                if (!hasAnyLocalFilesUnlocked(docId) && !hasActiveDocEpoch(docId)) return@withLock
                if (shouldDelete()) {
                    deleteDocumentLocalFilesUnlocked(docId)
                }
            }
        }
    }

    private fun hasAnyLocalFilesUnlocked(docId: String): Boolean {
        val htmlFile = articleHtmlFile(docId)
        val epubFile = bookEpubFile(docId)
        return htmlFile.exists() ||
            File(articlesDir, "${htmlFile.name}.tmp").exists() ||
            articleImagesDir(docId).exists() ||
            epubFile.exists() ||
            File(booksDir, "${epubFile.name}.staged").exists() ||
            bookEpubPartFile(docId).exists() ||
            SafeKey.resolveChildDir(epubAssetsCacheDir, docId).exists()
    }

    private fun deleteDocumentLocalFilesUnlocked(docId: String) {
        invalidateDocEpoch(docId)
        bookDownloader.evictParsedBook(docId)
        val epubFile = bookEpubFile(docId)
        runCatching { articleHtmlFile(docId).delete() }
        runCatching { File(articlesDir, "${articleHtmlFile(docId).name}.tmp").delete() }
        runCatching { articleImagesDir(docId).deleteRecursively() }
        runCatching { epubFile.delete() }
        runCatching { File(booksDir, "${epubFile.name}.staged").delete() }
        runCatching { bookEpubPartFile(docId).delete() }
        runCatching { SafeKey.resolveChildDir(epubAssetsCacheDir, docId).deleteRecursively() }
    }

    suspend fun deleteArticleImagesOnly(docId: String) {
        withContext(ioDispatcher) {
            mutexFor(docId).withLock {
                invalidateDocEpoch(docId)
                runCatching { articleImagesDir(docId).deleteRecursively() }
            }
        }
    }

    suspend fun clearUnpinnedCache(pinnedDocIds: Set<String>) {
        viewerCacheGeneration.incrementAndGet()
        withContext(ioDispatcher) {
            val trackedUnpinnedIds = invalidateAndSnapshotUnpinnedDocEpochs(pinnedDocIds)
            val localDocs = documentDao.getDownloadedOrLocalDocs()
            val unpinnedCachedIds = ArrayList<String>()
            val lockedCleanedIds = HashSet<String>()
            for (doc in localDocs) {
                if (doc.id !in pinnedDocIds) {
                    mutexFor(doc.id).withLock {
                        deleteDocumentLocalFilesUnlocked(doc.id)
                    }
                    unpinnedCachedIds.add(doc.id)
                    lockedCleanedIds.add(doc.id)
                }
            }
            for (docId in trackedUnpinnedIds) {
                if (docId !in lockedCleanedIds) {
                    mutexFor(docId).withLock {
                        deleteDocumentLocalFilesUnlocked(docId)
                    }
                    lockedCleanedIds.add(docId)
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
                val stem = file.name
                    .removeSuffix(".epub.staged")
                    .removeSuffix(".epub.part")
                    .removeSuffix(".epub")
                if (stem !in allowedStems) file.delete()
            }
            epubAssetsCacheDir.listFiles()?.forEach { dir ->
                if (dir.name !in allowedStems) dir.deleteRecursively()
            }
            bookDownloader.evictUnpinnedParsedBooks(pinnedDocIds)
            animatedMediaCacheDir.listFiles()?.forEach { it.deleteRecursively() }
            wipeViewerImagesCacheLocked()
        }
    }

    suspend fun clearAnimatedMediaCache() = withContext(ioDispatcher) {
        runCatching {
            animatedMediaCacheDir.listFiles()?.forEach { it.deleteRecursively() }
        }
    }

    suspend fun clearViewerImageCache() {
        viewerCacheGeneration.incrementAndGet()
        withContext(ioDispatcher) {
            wipeViewerImagesCacheLocked()
        }
    }

    private suspend fun wipeViewerImagesCacheLocked() {
        viewerCachePruneMutex.withLock {
            runCatching {
                viewerImagesCacheDir.listFiles()?.forEach { it.deleteRecursively() }
            }
            viewerCacheGeneration.incrementAndGet()
        }
    }

    fun invalidateTabDownloads(tab: TabSlot) {
        tabGenerations[tab]?.incrementAndGet()
        if (tab == TabSlot.BOOKS && bookDownloaderDelegate.isInitialized()) {
            bookDownloader.clearParsedBookCache()
        }
    }

    fun trimMemory(level: Int) {
        if (level >= ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW && bookDownloaderDelegate.isInitialized()) {
            bookDownloader.clearParsedBookCache()
        }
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
            withTrackedDocEpoch(doc.id) { isEpochValid ->
                val hadExistingRow = mutexFor(doc.id).withLock {
                    currentCoroutineContext().ensureActive()
                    if (!isGenerationValid(expectedGen, expectedTab, expectedTabGen) || !isEpochValid()) {
                        return@withLock null
                    }
                    val liveRow = documentDao.getById(doc.id)
                    if (!inlineImageDownloader.isLiveRowWritableForInlineHtml(doc, liveRow, isFullText)) {
                        return@withLock null
                    }
                    liveRow != null
                } ?: return@withTrackedDocEpoch null

                val destHtmlFile = articleHtmlFile(doc.id)
                val htmlContent = capHtmlUtf8Bytes(rawHtmlContent, MAX_HTML_BYTES)
                val parsedPreview = HtmlBlockParser.parseBlocks(
                    html = htmlContent,
                    baseUrl = doc.sourceUrl,
                )
                val parsedCharCount = parsedPreview.blocks.sumOf { it.charLength() }.coerceAtLeast(1)
                val (targetW, targetH) = targetFullResInlineDims(doc)
                if (downloadInlineImages) {
                    val remoteImageUrls = inlineImageDownloader.collectRemoteInlineImageUrls(parsedPreview.blocks)
                    val docAccount = doc.accountId.takeIf { it.isNotBlank() }?.let { id ->
                        resolveBackend(doc.resolvedTabSlot, AccountId(id))?.account
                    }
                    inlineImageDownloader.fetchAndCacheInlineImages(
                        docId = doc.id,
                        imageUrls = remoteImageUrls,
                        expectedGen = expectedGen,
                        expectedTab = expectedTab,
                        expectedTabGen = expectedTabGen,
                        maxWidthPx = targetW,
                        maxHeightPx = targetH,
                        lockDiskMutations = true,
                        docAccount = docAccount,
                        isEpochValid = isEpochValid,
                    )
                }

                mutexFor(doc.id).withLock {
                    currentCoroutineContext().ensureActive()
                    val postFetchLive = documentDao.getById(doc.id)
                    val rowDeleted = hadExistingRow && postFetchLive == null
                    if (!isGenerationValid(expectedGen, expectedTab, expectedTabGen) ||
                        !isEpochValid() ||
                        rowDeleted
                    ) {
                        runCatching { articleImagesDir(doc.id).deleteRecursively() }
                        return@withLock null
                    }
                    if (!inlineImageDownloader.isLiveRowWritableForInlineHtml(
                            doc = doc,
                            liveRow = postFetchLive,
                            isFullText = isFullText,
                            requireExistingRow = hadExistingRow,
                        )
                    ) {
                        return@withLock null
                    }
                    inlineImageDownloader.writePreparedInlineHtmlAtomicallyLocked(
                        docId = doc.id,
                        destHtmlFile = destHtmlFile,
                        htmlContent = htmlContent,
                        isFullText = isFullText,
                        charCount = parsedCharCount,
                        expectedGen = expectedGen,
                        expectedTab = expectedTab,
                        expectedTabGen = expectedTabGen,
                        isEpochValid = isEpochValid,
                    )
                }
            }
        }
    }

    internal suspend fun prepareRawInlineHtmlFile(
        doc: ReaderDocumentEntity,
        rawHtmlContent: String,
        isFullText: Boolean,
        skipIfAlreadyDownloaded: Boolean = false,
        requireExistingRow: Boolean = false,
        precheckedExisting: ReaderDocumentEntity? = null,
        usePrecheckedExisting: Boolean = false,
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
                val liveRow = if (usePrecheckedExisting) precheckedExisting else documentDao.getById(doc.id)
                if (!inlineImageDownloader.isLiveRowWritableForInlineHtml(
                        doc = doc,
                        liveRow = liveRow,
                        isFullText = isFullText,
                        requireExistingRow = requireExistingRow,
                        skipIfAlreadyDownloaded = skipIfAlreadyDownloaded,
                    )
                ) {
                    return@withLock null
                }
                val destHtmlFile = articleHtmlFile(doc.id)
                val htmlContent = capHtmlUtf8Bytes(rawHtmlContent, MAX_HTML_BYTES)
                inlineImageDownloader.writePreparedInlineHtmlAtomicallyLocked(
                    docId = doc.id,
                    destHtmlFile = destHtmlFile,
                    htmlContent = htmlContent,
                    isFullText = isFullText,
                    charCount = doc.charCount,
                    expectedGen = expectedGen,
                    expectedTab = expectedTab,
                    expectedTabGen = expectedTabGen,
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
            withTrackedDocEpoch(doc.id) { isEpochValid ->
                var skipWithLiveRow: ReaderDocumentEntity? = null
                var hadExistingRow = false
                val allowed = mutexFor(doc.id).withLock {
                    currentCoroutineContext().ensureActive()
                    if (!isGenerationValid(expectedGen, expectedTab, expectedTabGen) || !isEpochValid()) {
                        return@withLock false
                    }
                    val liveRow = documentDao.getById(doc.id)
                    hadExistingRow = liveRow != null
                    if (liveRow?.isFullTextFetched == true && !isFullText) {
                        skipWithLiveRow = liveRow
                        return@withLock false
                    }
                    true
                }
                if (!allowed) return@withTrackedDocEpoch skipWithLiveRow

                val destHtmlFile = articleHtmlFile(doc.id)
                val htmlContent = capHtmlUtf8Bytes(rawHtmlContent, MAX_HTML_BYTES)
                val parsedPreview = HtmlBlockParser.parseBlocks(
                    html = htmlContent,
                    baseUrl = doc.sourceUrl,
                )
                val parsedCharCount = parsedPreview.blocks.sumOf { it.charLength() }.coerceAtLeast(1)
                if (downloadInlineImages) {
                    val remoteImageUrls = inlineImageDownloader.collectRemoteInlineImageUrls(parsedPreview.blocks)
                    val docAccount = doc.accountId.takeIf { it.isNotBlank() }?.let { id ->
                        resolveBackend(doc.resolvedTabSlot, AccountId(id))?.account
                    }
                    inlineImageDownloader.fetchAndCacheInlineImages(
                        docId = doc.id,
                        imageUrls = remoteImageUrls,
                        expectedGen = expectedGen,
                        expectedTab = expectedTab,
                        expectedTabGen = expectedTabGen,
                        lockDiskMutations = true,
                        docAccount = docAccount,
                        isEpochValid = isEpochValid,
                    )
                }

                mutexFor(doc.id).withLock {
                    currentCoroutineContext().ensureActive()
                    val postFetchLive = documentDao.getById(doc.id)
                    val rowDeleted = hadExistingRow && postFetchLive == null
                    if (!isGenerationValid(expectedGen, expectedTab, expectedTabGen) ||
                        !isEpochValid() ||
                        rowDeleted
                    ) {
                        runCatching { articleImagesDir(doc.id).deleteRecursively() }
                        return@withLock null
                    }
                    if (postFetchLive?.isFullTextFetched == true && !isFullText) {
                        return@withLock postFetchLive
                    }
                    SafeKey.writeTextAtomically(destHtmlFile, htmlContent, syncFd = false)
                    if (!isGenerationValid(expectedGen, expectedTab, expectedTabGen) || !isEpochValid()) {
                        runCatching { destHtmlFile.delete() }
                        runCatching { articleImagesDir(doc.id).deleteRecursively() }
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
            withTrackedDocEpoch(doc.id) { isEpochValid ->
                val htmlContent = capHtmlUtf8Bytes(extracted.htmlContent, MAX_HTML_BYTES)
                val cleanSourceUrl = extracted.sourceUrl?.let { PlainTextSanitizer.sanitizeHttpUrl(it) }
                val parsedPreview = HtmlBlockParser.parseBlocks(
                    html = htmlContent,
                    baseUrl = cleanSourceUrl ?: doc.sourceUrl,
                )
                val parsedCharCount = parsedPreview.blocks.sumOf { it.charLength() }.coerceAtLeast(1)
                val remoteImageUrls = inlineImageDownloader.collectRemoteInlineImageUrls(parsedPreview.blocks)

                val ready = mutexFor(doc.id).withLock {
                    currentCoroutineContext().ensureActive()
                    if (!isGenerationValid(expectedGen, expectedTab, expectedTabGen) || !isEpochValid()) {
                        return@withLock false
                    }
                    if (documentDao.getById(doc.id) == null) return@withLock false
                    val imgDir = articleImagesDir(doc.id)
                    val imgDirCanonical = imgDir.canonicalFile
                    for (rawImgUrl in remoteImageUrls) {
                        val trimmed = rawImgUrl.trim()
                        if (!isSupportedHttpMediaUrl(trimmed, MAX_IMAGE_URL_CHARS)) continue
                        runCatching {
                            val stem = SafeKey.toSafeFileStem(trimmed)
                            val candidateCanonical = File(imgDir, stem).canonicalFile
                            if (candidateCanonical.parentFile == imgDirCanonical) {
                                File(imgDir, "$stem$INLINE_FAIL_MARKER_SUFFIX").delete()
                                File(imgDir, "$stem$LEGACY_INLINE_FAIL_MARKER_SUFFIX").delete()
                            }
                        }
                    }
                    true
                }
                if (!ready) return@withTrackedDocEpoch null

                val (targetW, targetH) = targetFullResInlineDims(doc)
                val docAccount = doc.accountId.takeIf { it.isNotBlank() }?.let { id ->
                    resolveBackend(doc.resolvedTabSlot, AccountId(id))?.account
                }
                inlineImageDownloader.fetchAndCacheInlineImages(
                    docId = doc.id,
                    imageUrls = remoteImageUrls,
                    expectedGen = expectedGen,
                    expectedTab = expectedTab,
                    expectedTabGen = expectedTabGen,
                    maxWidthPx = targetW,
                    maxHeightPx = targetH,
                    deletePreviewOnSuccess = isRssFeedArticle(doc),
                    lockDiskMutations = true,
                    docAccount = docAccount,
                    isEpochValid = isEpochValid,
                )

                mutexFor(doc.id).withLock {
                    currentCoroutineContext().ensureActive()
                    if (!isGenerationValid(expectedGen, expectedTab, expectedTabGen) ||
                        !isEpochValid() ||
                        documentDao.getById(doc.id) == null
                    ) {
                        runCatching { articleImagesDir(doc.id).deleteRecursively() }
                        return@withLock null
                    }

                    val destHtmlFile = articleHtmlFile(doc.id)
                    SafeKey.writeTextAtomically(destHtmlFile, htmlContent, syncFd = false)
                    if (!isGenerationValid(expectedGen, expectedTab, expectedTabGen) || !isEpochValid()) {
                        runCatching { destHtmlFile.delete() }
                        runCatching { articleImagesDir(doc.id).deleteRecursively() }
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
    }

    suspend fun clearAllLocalFiles() {
        downloadGeneration.incrementAndGet()
        viewerCacheGeneration.incrementAndGet()
        bookDownloader.clearParsedBookCache()
        withContext(ioDispatcher) {
            articlesDir.listFiles()?.forEach { it.deleteRecursively() }
            articleImagesRootDir.listFiles()?.forEach { it.deleteRecursively() }
            booksDir.listFiles()?.forEach { it.deleteRecursively() }
            epubAssetsCacheDir.listFiles()?.forEach { it.deleteRecursively() }
            animatedMediaCacheDir.listFiles()?.forEach { it.deleteRecursively() }
            wipeViewerImagesCacheLocked()
            artworkRepository.clearAllCovers()
            faviconCacheRepository?.clearCache()
        }
    }

    suspend fun computeStorageStats(): StorageStats = withContext(ioDispatcher) {
        val articleFiles = articlesDir.listFiles()?.filter { it.isFile && it.name.endsWith(".html") }.orEmpty()
        val htmlBytes = articleFiles.sumOf { it.length() }
        val inlineImgBytes = sumDirBytes(articleImagesRootDir) +
            sumDirBytes(animatedMediaCacheDir) +
            sumDirBytes(viewerImagesCacheDir)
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
        const val MAX_ANIMATED_SOURCE_DIM_PX = 2_048
        const val MAX_ANIMATED_SOURCE_PIXELS = 4_000_000L
        const val MAX_ANIMATED_CACHE_TOTAL_BYTES = 128L * 1024L * 1024L
        const val MAX_VIEWER_IMAGE_CACHE_BYTES = 32L * 1024L * 1024L
        const val FAILURE_MARKER_TTL_MS = CacheFailureMarkers.FAILURE_MARKER_TTL_MS
        const val STALE_ANIMATED_PART_TTL_MS = 60L * 60L * 1000L
        private const val LOCK_STRIPE_COUNT = 64

        const val DEFAULT_FEED_PREFETCH_MAX_IMAGES = 20
        const val DEFAULT_FEED_PREFETCH_MAX_RAW_BYTES = 4L * 1024L * 1024L
        const val DEFAULT_FEED_PREFETCH_CONCURRENCY = 4
        const val FEED_PREFETCH_MARKER_MONO = ".prefetch_mono_v1"
        const val FEED_PREFETCH_MARKER_COLOR = ".prefetch_color_v1"

        internal const val INLINE_IMAGE_ACCEPT_HEADER =
            "image/gif,image/webp,image/png,image/jpeg,*/*;q=0.8"
        internal const val ANIMATED_MEDIA_ACCEPT_HEADER =
            "image/webp,image/gif,*/*;q=0.8"
        internal const val ANIMATED_MARKER_SUFFIX = ".anim"
        internal const val LEGACY_INLINE_FAIL_MARKER_SUFFIX = ".fail"
        internal const val INLINE_FAIL_MARKER_SUFFIX = ".fail2"
        internal const val ANIMATED_MEDIA_SUFFIX = ".animbin"
        internal const val ANIMATED_MEDIA_PART_SUFFIX = ".animbin.part"
        internal const val LEGACY_ANIMATED_FAIL_MARKER_SUFFIX = ".animfail"
        internal const val ANIMATED_FAIL_MARKER_SUFFIX = ".animfail2"

        internal fun readBoundedHtmlFile(file: File, maxBytes: Int): String {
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
    }
}
