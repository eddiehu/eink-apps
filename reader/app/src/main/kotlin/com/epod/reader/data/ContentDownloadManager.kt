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
import com.epod.reader.backends.model.TabSlot
import com.epod.reader.engine.DocBlock
import com.epod.reader.engine.EpubParser
import com.epod.reader.engine.EpubRemoteOpfSniffer
import com.epod.reader.engine.EpubSeriesMetadata
import com.epod.reader.engine.GifFirstFrameExtractor
import com.epod.reader.engine.HtmlBlockParser
import com.epod.reader.engine.ParsedDocument
import com.epod.reader.engine.ResolvedImageAsset
import com.epod.reader.engine.charLength
import com.epod.reader.ui.components.EInkFormatters
import java.io.File
import java.io.IOException
import java.nio.charset.StandardCharsets
import java.util.concurrent.atomic.AtomicLong
import java.util.zip.ZipException
import java.util.zip.ZipFile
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
) {
    val totalBytes: Long
        get() = articleBytes + bookBytes + coverBytes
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
    private val canAutoBackfill: () -> Boolean = { true },
    private val nowMs: () -> Long = System::currentTimeMillis,
) {
    val articlesDir: File = File(filesRootDir, "articles")
    val articleImagesRootDir: File = File(filesRootDir, "article_images")
    val booksDir: File = File(filesRootDir, "books")
    val epubAssetsCacheDir: File = File(cacheRootDir, "epub_assets")
    val animatedMediaCacheDir: File = File(cacheRootDir, "animated_media")

    private val perDocLocks = HashMap<String, Mutex>()
    private val animatedMediaLocks = HashMap<String, Mutex>()
    private val animatedCachePruneMutex = Mutex()
    private val downloadGeneration = AtomicLong(0L)
    private val tabGenerations = TabSlot.entries.associateWith { AtomicLong(0L) }
    private val mapGuard = Any()
    private val remoteOpfSniffer = EpubRemoteOpfSniffer(assetDownloader)

    private val _activeDownloadsFlow = MutableStateFlow<Set<String>>(emptySet())
    val activeDownloadsFlow: StateFlow<Set<String>> = _activeDownloadsFlow.asStateFlow()

    private fun mutexFor(docId: String): Mutex = synchronized(mapGuard) {
        perDocLocks.getOrPut(docId) { Mutex() }
    }

    private fun animatedMutexFor(keyStem: String): Mutex = synchronized(mapGuard) {
        animatedMediaLocks.getOrPut(keyStem) { Mutex() }
    }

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

    fun resolveCachedInlineImageFile(docId: String, imageUrl: String): File? {
        val colorMode = artworkRepository.isColorMode
        val activeFile = runCatching { articleInlineImageFile(docId, imageUrl, colorMode) }.getOrNull()
        if (activeFile != null && activeFile.exists() && activeFile.length() > 0L) {
            return activeFile
        }
        val fallbackFile = runCatching { articleInlineImageFile(docId, imageUrl, !colorMode) }.getOrNull()
        return fallbackFile?.takeIf { it.exists() && it.length() > 0L }
    }

    fun articleInlineAnimatedMarkerFile(docId: String, imageUrl: String): File =
        SafeKey.resolveChildFile(articleImagesDir(docId), imageUrl, ANIMATED_MARKER_SUFFIX)

    fun articleInlineFailMarkerFile(docId: String, imageUrl: String): File =
        SafeKey.resolveChildFile(articleImagesDir(docId), imageUrl, INLINE_FAIL_MARKER_SUFFIX)

    fun animatedMediaFailMarkerFile(imageUrl: String): File =
        SafeKey.resolveChildFile(animatedMediaCacheDir, imageUrl.trim(), ANIMATED_FAIL_MARKER_SUFFIX)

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

                    fetchAndCacheInlineImages(doc.id, remoteImageUrls, expectedGen, expectedTab, expectedTabGen)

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

                    documentDao.updateDownloadState(
                        id = doc.id,
                        isDownloaded = true,
                        localContentPath = destHtmlFile.absolutePath,
                        localCoverPath = current.localCoverPath,
                        charCount = parsedCharCount,
                    )
                    if (resolvedIsFullText != current.isFullTextFetched ||
                        (current.sourceUrl.isNullOrBlank() && resolvedSourceUrl != null)
                    ) {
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
                    }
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
                    maxWidthPx = MonochromeArtworkRepository.MAX_INLINE_WIDTH_PX,
                    maxHeightPx = MonochromeArtworkRepository.MAX_INLINE_HEIGHT_PX,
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
    ): ReaderDocumentEntity? {
        val expectedGen = downloadGeneration.get()
        val expectedTab = TabSlot.BOOKS
        val expectedTabGen = tabGenerations[expectedTab]?.get() ?: 0L
        return withContext(ioDispatcher) {
            if (!isGenerationValid(expectedGen, expectedTab, expectedTabGen)) return@withContext null
            mutexFor(doc.id).withLock {
                currentCoroutineContext().ensureActive()
                if (!isGenerationValid(expectedGen, expectedTab, expectedTabGen)) return@withLock null
                val current = documentDao.getById(doc.id) ?: doc
                val destEpub = bookEpubFile(doc.id)
                val partFile = bookEpubPartFile(doc.id)

                if (current.isDownloaded && isReadableZip(destEpub)) {
                    return@withLock current
                }

                val resolvedBackend = resolveBackend(TabSlot.BOOKS, AccountId(current.accountId))
                val booksBackend = resolvedBackend?.booksBackend
                markDownloading(doc.id, true)
                try {
                    var candidateUrl = preloadedRawSourceUrl?.takeIf { it.isNotBlank() }
                    if (candidateUrl == null) {
                        val backend = booksBackend
                            ?: throw BackendException.Unauthorized(401, "Books backend unavailable for ${current.id}")
                        candidateUrl = backend.refreshBookDownloadUrl(resolvedBackend.account, current.remoteId)
                            ?: throw BackendException.PermanentProtocol(
                                404,
                                "No downloadable EPUB raw_source_url for ${current.id}",
                            )
                    }

                    currentCoroutineContext().ensureActive()
                    if (!isGenerationValid(expectedGen, expectedTab, expectedTabGen)) return@withLock null

                    try {
                        assetDownloader.downloadToFile(
                            url = candidateUrl,
                            destFile = destEpub,
                            resumePartFile = partFile,
                            account = resolvedBackend?.account,
                            includeAccountAuthIfSameOrigin = false,
                        )
                    } catch (err: BackendException) {
                        // Pre-signed S3 raw_source_url expires (HTTP 403/400): refresh once via BooksBackend
                        if (preloadedRawSourceUrl != null &&
                            booksBackend != null &&
                            (err.statusCode == 403 || err.statusCode == 400)
                        ) {
                            partFile.delete()
                            val freshUrl = booksBackend.refreshBookDownloadUrl(
                                resolvedBackend.account,
                                current.remoteId,
                            ) ?: throw err
                            currentCoroutineContext().ensureActive()
                            if (!isGenerationValid(expectedGen, expectedTab, expectedTabGen)) return@withLock null
                            assetDownloader.downloadToFile(
                                url = freshUrl,
                                destFile = destEpub,
                                resumePartFile = partFile,
                                account = resolvedBackend.account,
                                includeAccountAuthIfSameOrigin = false,
                            )
                        } else {
                            throw err
                        }
                    }

                    if (!isGenerationValid(expectedGen, expectedTab, expectedTabGen)) {
                        destEpub.delete()
                        partFile.delete()
                        return@withLock null
                    }
                    currentCoroutineContext().ensureActive()

                    if (!isReadableZip(destEpub)) {
                        destEpub.delete()
                        partFile.delete()
                        throw IllegalStateException("Downloaded file is not a valid EPUB archive: ${doc.id}")
                    }

                    // Resolve monochrome cover (prefer remote coverUrl, fallback to embedded EPUB cover)
                    var coverPath = current.localCoverPath?.takeIf { File(it).exists() }
                    if (coverPath == null && isGenerationValid(expectedGen, expectedTab, expectedTabGen)) {
                        val extractedCover = if (current.coverUrl.isNullOrBlank()) {
                            EpubParser.extractCoverOnly(
                                docId = doc.id,
                                epubFile = destEpub,
                                assetCacheRootDir = epubAssetsCacheDir,
                            )
                        } else {
                            null
                        }
                        val cachedCover = artworkRepository.getOrFetchCoverFile(
                            cacheKey = doc.id,
                            remoteUrl = current.coverUrl,
                            localSourceFile = extractedCover,
                        ) ?: run {
                            val fallbackEmbedded = extractedCover ?: EpubParser.extractCoverOnly(
                                docId = doc.id,
                                epubFile = destEpub,
                                assetCacheRootDir = epubAssetsCacheDir,
                            )
                            if (fallbackEmbedded != null) {
                                artworkRepository.getOrFetchCoverFile(
                                    cacheKey = doc.id,
                                    remoteUrl = null,
                                    localSourceFile = fallbackEmbedded,
                                )
                            } else {
                                null
                            }
                        }
                        coverPath = cachedCover?.absolutePath
                    }

                    if (!isGenerationValid(expectedGen, expectedTab, expectedTabGen)) {
                        destEpub.delete()
                        partFile.delete()
                        runCatching { SafeKey.resolveChildDir(epubAssetsCacheDir, doc.id).deleteRecursively() }
                        return@withLock null
                    }
                    currentCoroutineContext().ensureActive()

                    documentDao.updateDownloadState(
                        id = doc.id,
                        isDownloaded = true,
                        localContentPath = destEpub.absolutePath,
                        localCoverPath = coverPath,
                    )
                    if (!current.seriesMetadataScanned && isGenerationValid(expectedGen, expectedTab, expectedTabGen)) {
                        scanLocalFileSeriesMetadataLocked(
                            docId = doc.id,
                            epubFile = destEpub,
                            fallbackExisting = current,
                            expectedGen = expectedGen,
                            expectedTab = expectedTab,
                            expectedTabGen = expectedTabGen,
                        )
                    }
                    documentDao.getById(doc.id) ?: current.copy(
                        isDownloaded = true,
                        localContentPath = destEpub.absolutePath,
                        localCoverPath = coverPath,
                    )
                } finally {
                    markDownloading(doc.id, false)
                }
            }
        }
    }

    private sealed interface UrlFetchOutcome {
        data class Ok(val url: String) : UrlFetchOutcome
        data object PermanentNoUrl : UrlFetchOutcome
        data object TransientFailure : UrlFetchOutcome
    }

    private suspend fun fetchBookDownloadUrlForSniff(
        booksBackend: BooksBackend,
        account: AccountRecord,
        remoteId: String,
    ): UrlFetchOutcome = try {
        val url = booksBackend.refreshBookDownloadUrl(account, remoteId)
            ?.trim()
            ?.takeIf { it.isNotEmpty() }
        if (url != null) {
            UrlFetchOutcome.Ok(url)
        } else {
            UrlFetchOutcome.PermanentNoUrl
        }
    } catch (e: CancellationException) {
        throw e
    } catch (e: BackendException.Deleted) {
        throw e
    } catch (e: BackendException.PermanentProtocol) {
        if (e.statusCode in PERMANENT_URL_FAILURE_CODES) {
            UrlFetchOutcome.PermanentNoUrl
        } else {
            UrlFetchOutcome.TransientFailure
        }
    } catch (_: Throwable) {
        UrlFetchOutcome.TransientFailure
    }

    private suspend fun markBookSeriesScannedPreservingExistingLocked(
        docId: String,
        existing: ReaderDocumentEntity,
        expectedGen: Long,
        expectedTab: TabSlot,
        expectedTabGen: Long,
    ) {
        if (!isGenerationValid(expectedGen, expectedTab, expectedTabGen)) return
        currentCoroutineContext().ensureActive()
        documentDao.updateBookSeriesMetadata(
            id = docId,
            seriesName = existing.seriesName,
            seriesIndex = existing.seriesIndex,
            seriesMetadataScanned = true,
        )
    }

    private suspend fun scanLocalFileSeriesMetadataLocked(
        docId: String,
        epubFile: File,
        fallbackExisting: ReaderDocumentEntity,
        expectedGen: Long,
        expectedTab: TabSlot,
        expectedTabGen: Long,
    ): EpubSeriesMetadata? {
        if (!isGenerationValid(expectedGen, expectedTab, expectedTabGen)) return null
        val meta = EpubParser.extractSeriesMetadata(epubFile)
        if (meta != null) {
            if (isGenerationValid(expectedGen, expectedTab, expectedTabGen)) {
                currentCoroutineContext().ensureActive()
                documentDao.updateBookSeriesMetadata(
                    id = docId,
                    seriesName = meta.seriesName,
                    seriesIndex = meta.seriesIndex,
                    seriesMetadataScanned = true,
                )
            }
            return meta
        }
        val permanentArchiveNoMetadata = try {
            ZipFile(epubFile).use { true }
        } catch (_: ZipException) {
            true
        } catch (_: IOException) {
            false
        }
        if (permanentArchiveNoMetadata) {
            markBookSeriesScannedPreservingExistingLocked(
                docId = docId,
                existing = fallbackExisting,
                expectedGen = expectedGen,
                expectedTab = expectedTab,
                expectedTabGen = expectedTabGen,
            )
        }
        return null
    }

    suspend fun scanLocalBookSeriesMetadata(doc: ReaderDocumentEntity): EpubSeriesMetadata? {
        val expectedGen = downloadGeneration.get()
        val expectedTab = doc.resolvedTabSlot
        val expectedTabGen = tabGenerations[expectedTab]?.get() ?: 0L
        return withContext(ioDispatcher) {
            if (!doc.isBook || !isGenerationValid(expectedGen, expectedTab, expectedTabGen)) return@withContext null
            mutexFor(doc.id).withLock {
                currentCoroutineContext().ensureActive()
                if (!isGenerationValid(expectedGen, expectedTab, expectedTabGen)) return@withLock null
                val current = documentDao.getById(doc.id) ?: doc
                if (current.seriesMetadataScanned) {
                    return@withLock EpubSeriesMetadata(current.seriesName, current.seriesIndex)
                }
                val epubFile = current.localContentPath?.takeIf { it.isNotBlank() }?.let(::File)
                    ?.takeIf { it.exists() && it.isFile && it.length() > 0L }
                    ?: bookEpubFile(doc.id).takeIf { it.exists() && it.isFile && it.length() > 0L }
                    ?: return@withLock null
                scanLocalFileSeriesMetadataLocked(
                    docId = doc.id,
                    epubFile = epubFile,
                    fallbackExisting = current,
                    expectedGen = expectedGen,
                    expectedTab = expectedTab,
                    expectedTabGen = expectedTabGen,
                )
            }
        }
    }

    suspend fun sniffRemoteBookSeriesMetadata(
        doc: ReaderDocumentEntity,
        preloadedRawSourceUrl: String? = null,
    ): EpubSeriesMetadata? {
        val expectedGen = downloadGeneration.get()
        val expectedTab = doc.resolvedTabSlot
        val expectedTabGen = tabGenerations[expectedTab]?.get() ?: 0L
        return withContext(ioDispatcher) {
            if (!doc.isBook || !isGenerationValid(expectedGen, expectedTab, expectedTabGen)) return@withContext null
            mutexFor(doc.id).withLock {
                currentCoroutineContext().ensureActive()
                if (!isGenerationValid(expectedGen, expectedTab, expectedTabGen)) return@withLock null
                val current = documentDao.getById(doc.id) ?: doc
                if (current.seriesMetadataScanned) {
                    return@withLock EpubSeriesMetadata(current.seriesName, current.seriesIndex)
                }
                if (hasValidLocalContent(current)) {
                    val localFile = current.localContentPath?.takeIf { it.isNotBlank() }?.let(::File)
                    if (localFile != null) {
                        return@withLock scanLocalFileSeriesMetadataLocked(
                            docId = doc.id,
                            epubFile = localFile,
                            fallbackExisting = current,
                            expectedGen = expectedGen,
                            expectedTab = expectedTab,
                            expectedTabGen = expectedTabGen,
                        )
                    }
                }

                val resolvedBackend = resolveBackend(TabSlot.BOOKS, AccountId(current.accountId))
                val booksBackend = resolvedBackend?.booksBackend
                var candidateUrl = preloadedRawSourceUrl?.trim()?.takeIf { it.isNotEmpty() }
                val usedPreloaded = candidateUrl != null
                if (candidateUrl == null) {
                    if (resolvedBackend == null || booksBackend == null) return@withLock null
                    when (
                        val refreshed = fetchBookDownloadUrlForSniff(
                            booksBackend = booksBackend,
                            account = resolvedBackend.account,
                            remoteId = current.remoteId,
                        )
                    ) {
                        is UrlFetchOutcome.Ok -> candidateUrl = refreshed.url
                        UrlFetchOutcome.PermanentNoUrl -> {
                            markBookSeriesScannedPreservingExistingLocked(
                                docId = doc.id,
                                existing = current,
                                expectedGen = expectedGen,
                                expectedTab = expectedTab,
                                expectedTabGen = expectedTabGen,
                            )
                            return@withLock null
                        }
                        UrlFetchOutcome.TransientFailure -> return@withLock null
                    }
                }
                if (!isGenerationValid(expectedGen, expectedTab, expectedTabGen)) return@withLock null
                val initialUrl = candidateUrl ?: return@withLock null

                var outcome = remoteOpfSniffer.sniffSeriesMetadataOutcome(initialUrl)
                if (outcome is EpubRemoteOpfSniffer.SeriesSniffOutcome.PermanentNoMetadata &&
                    (outcome.statusCode == 400 || outcome.statusCode == 403) &&
                    usedPreloaded &&
                    booksBackend != null
                ) {
                    if (!isGenerationValid(expectedGen, expectedTab, expectedTabGen)) return@withLock null
                    when (
                        val refreshed = fetchBookDownloadUrlForSniff(
                            booksBackend = booksBackend,
                            account = resolvedBackend.account,
                            remoteId = current.remoteId,
                        )
                    ) {
                        is UrlFetchOutcome.Ok -> {
                            if (!isGenerationValid(expectedGen, expectedTab, expectedTabGen)) return@withLock null
                            outcome = remoteOpfSniffer.sniffSeriesMetadataOutcome(refreshed.url)
                        }
                        UrlFetchOutcome.PermanentNoUrl -> {
                            markBookSeriesScannedPreservingExistingLocked(
                                docId = doc.id,
                                existing = current,
                                expectedGen = expectedGen,
                                expectedTab = expectedTab,
                                expectedTabGen = expectedTabGen,
                            )
                            return@withLock null
                        }
                        UrlFetchOutcome.TransientFailure -> return@withLock null
                    }
                }

                when (val finalOutcome = outcome) {
                    is EpubRemoteOpfSniffer.SeriesSniffOutcome.Found -> {
                        if (isGenerationValid(expectedGen, expectedTab, expectedTabGen)) {
                            currentCoroutineContext().ensureActive()
                            documentDao.updateBookSeriesMetadata(
                                id = doc.id,
                                seriesName = finalOutcome.metadata.seriesName,
                                seriesIndex = finalOutcome.metadata.seriesIndex,
                                seriesMetadataScanned = true,
                            )
                        }
                        finalOutcome.metadata
                    }
                    is EpubRemoteOpfSniffer.SeriesSniffOutcome.PermanentNoMetadata -> {
                        markBookSeriesScannedPreservingExistingLocked(
                            docId = doc.id,
                            existing = current,
                            expectedGen = expectedGen,
                            expectedTab = expectedTab,
                            expectedTabGen = expectedTabGen,
                        )
                        null
                    }
                    is EpubRemoteOpfSniffer.SeriesSniffOutcome.TransientFailure -> null
                }
            }
        }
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
                val result = try {
                    EpubParser.parse(
                        docId = ensured.id,
                        epubFile = contentFile,
                        assetCacheRootDir = epubAssetsCacheDir,
                        fallbackTitle = ensured.title,
                        fallbackAuthor = ensured.author.takeIf { it.isNotBlank() },
                        preferredImageSuffix = artworkRepository.activePngSuffix(),
                    )
                } catch (err: Throwable) {
                    if ((err is IllegalArgumentException || err is ZipException) &&
                        !ensured.seriesMetadataScanned &&
                        isGenerationValid(expectedGen, expectedTab, expectedTabGen)
                    ) {
                        documentDao.updateBookSeriesMetadata(
                            id = ensured.id,
                            seriesName = ensured.seriesName,
                            seriesIndex = ensured.seriesIndex,
                            seriesMetadataScanned = true,
                        )
                    }
                    throw err
                }
                if (ensured.localCoverPath == null &&
                    result.extractedCoverFile != null &&
                    isGenerationValid(expectedGen, expectedTab, expectedTabGen)
                ) {
                    val monoCover = artworkRepository.getOrFetchCoverFile(
                        cacheKey = ensured.id,
                        remoteUrl = null,
                        localSourceFile = result.extractedCoverFile,
                    )
                    if (monoCover != null && isGenerationValid(expectedGen, expectedTab, expectedTabGen)) {
                        currentCoroutineContext().ensureActive()
                        documentDao.updateLocalCoverPath(ensured.id, monoCover.absolutePath)
                    }
                }
                if (!ensured.seriesMetadataScanned && isGenerationValid(expectedGen, expectedTab, expectedTabGen)) {
                    currentCoroutineContext().ensureActive()
                    val parsedSeries = result.seriesMetadata
                    documentDao.updateBookSeriesMetadata(
                        id = ensured.id,
                        seriesName = parsedSeries?.seriesName ?: ensured.seriesName,
                        seriesIndex = parsedSeries?.seriesIndex ?: ensured.seriesIndex,
                        seriesMetadataScanned = true,
                    )
                }
                if (!isGenerationValid(expectedGen, expectedTab, expectedTabGen)) {
                    throw CancellationException("Download generation invalidated")
                }
                result.document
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
     * articles. Never holds `mutexFor(doc.id)` across network I/O and respects [canAutoBackfill] + 24h `.fail` markers.
     */
    suspend fun backfillMissingInlineImages(doc: ReaderDocumentEntity): Boolean {
        val expectedGen = downloadGeneration.get()
        val expectedTab = doc.resolvedTabSlot
        val expectedTabGen = tabGenerations[expectedTab]?.get() ?: 0L
        return withContext(ioDispatcher) {
            if (doc.kind == DocumentKinds.BOOK || !canAutoBackfill()) return@withContext false
            if (!isGenerationValid(expectedGen, expectedTab, expectedTabGen)) return@withContext false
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
            val missingUrls = collectRemoteInlineImageUrls(parsed.blocks).filter { imgUrl ->
                val existing = runCatching { articleInlineImageFile(doc.id, imgUrl) }.getOrNull()
                if (existing != null && existing.exists() && existing.length() > 0L) {
                    false
                } else {
                    val failFile = runCatching { articleInlineFailMarkerFile(doc.id, imgUrl) }.getOrNull()
                    failFile == null || !hasFreshFailureMarker(failFile, now)
                }
            }
            if (missingUrls.isEmpty() || !isGenerationValid(expectedGen, expectedTab, expectedTabGen)) {
                return@withContext false
            }
            fetchAndCacheInlineImages(
                docId = doc.id,
                imageUrls = missingUrls,
                expectedGen = expectedGen,
                expectedTab = expectedTab,
                expectedTabGen = expectedTabGen,
                abortIfMissingContentFile = contentFile,
            ) > 0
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

            val trimmedSrc = src.trim()
            if (!isSupportedHttpImageUrl(trimmedSrc)) {
                return@withContext null
            }

            animatedMediaCacheDir.mkdirs()
            val dest = runCatching {
                SafeKey.resolveChildFile(animatedMediaCacheDir, trimmedSrc, ANIMATED_MEDIA_SUFFIX)
            }.getOrNull() ?: return@withContext null
            val part = runCatching {
                SafeKey.resolveChildFile(animatedMediaCacheDir, trimmedSrc, ANIMATED_MEDIA_PART_SUFFIX)
            }.getOrNull() ?: return@withContext null
            val failMarker = runCatching {
                SafeKey.resolveChildFile(animatedMediaCacheDir, trimmedSrc, ANIMATED_FAIL_MARKER_SUFFIX)
            }.getOrNull() ?: return@withContext null
            if (hasFreshFailureMarker(failMarker)) {
                return@withContext null
            }
            val stemKey = SafeKey.toSafeFileStem(trimmedSrc)

            animatedMutexFor(stemKey).withLock {
                currentCoroutineContext().ensureActive()
                if (downloadGeneration.get() != expectedGen) return@withLock null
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

                val downloaded = try {
                    assetDownloader.downloadToFile(
                        url = trimmedSrc,
                        destFile = dest,
                        resumePartFile = part,
                        maxBytes = MAX_ANIMATED_MEDIA_BYTES,
                        account = null,
                        includeAccountAuthIfSameOrigin = false,
                        acceptHeader = ANIMATED_MEDIA_ACCEPT_HEADER,
                    )
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Throwable) {
                    null
                }
                if (downloaded == null) {
                    dest.delete()
                    part.delete()
                    if (downloadGeneration.get() == expectedGen) {
                        writeFailureMarker(failMarker)
                        pruneAnimatedMediaCacheIfNeeded(keepFile = null, keepMarkerFile = failMarker)
                    }
                    return@withLock null
                }

                if (downloadGeneration.get() != expectedGen) {
                    downloaded.delete()
                    part.delete()
                    return@withLock null
                }
                currentCoroutineContext().ensureActive()

                if (!GifFirstFrameExtractor.isAnimatedFile(downloaded)) {
                    downloaded.delete()
                    dest.delete()
                    part.delete()
                    writeFailureMarker(failMarker)
                    pruneAnimatedMediaCacheIfNeeded(keepFile = null, keepMarkerFile = failMarker)
                    return@withLock null
                }

                runCatching { failMarker.delete() }
                runCatching { downloaded.setLastModified(nowMs()) }
                pruneAnimatedMediaCacheIfNeeded(keepFile = downloaded)
                downloaded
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

    private fun hasFreshFailureMarker(markerFile: File, currentMs: Long = nowMs()): Boolean {
        if (!markerFile.exists() || !markerFile.isFile) return false
        val recordedMs = runCatching {
            markerFile.readText(StandardCharsets.UTF_8).trim().toLongOrNull()
        }.getOrNull() ?: return false
        val ageMs = currentMs - recordedMs
        return ageMs in 0L until FAILURE_MARKER_TTL_MS
    }

    private fun writeFailureMarker(markerFile: File, currentMs: Long = nowMs()) {
        runCatching {
            markerFile.parentFile?.mkdirs()
            SafeKey.writeTextAtomically(markerFile, currentMs.toString())
            markerFile.setLastModified(currentMs)
        }
    }

    suspend fun pruneDocumentContent(docId: String, clearCover: Boolean = false) = withContext(ioDispatcher) {
        mutexFor(docId).withLock {
            deleteDocumentLocalFiles(docId)
            documentDao.updateDownloadState(
                id = docId,
                isDownloaded = false,
                localContentPath = null,
                localCoverPath = null,
                clearCover = clearCover,
            )
        }
    }

    private fun deleteDocumentLocalFiles(docId: String) {
        runCatching { articleHtmlFile(docId).delete() }
        runCatching { File(articlesDir, "${articleHtmlFile(docId).name}.tmp").delete() }
        runCatching { articleImagesDir(docId).deleteRecursively() }
        runCatching { bookEpubFile(docId).delete() }
        runCatching { bookEpubPartFile(docId).delete() }
        runCatching { SafeKey.resolveChildDir(epubAssetsCacheDir, docId).deleteRecursively() }
    }

    suspend fun clearUnpinnedCache(pinnedDocIds: Set<String>) = withContext(ioDispatcher) {
        val allDocs = documentDao.getAll()
        val unpinnedCachedIds = ArrayList<String>()
        for (doc in allDocs) {
            if (doc.id !in pinnedDocIds && (doc.isDownloaded || !doc.localContentPath.isNullOrBlank())) {
                mutexFor(doc.id).withLock {
                    deleteDocumentLocalFiles(doc.id)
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

    fun invalidateActiveDownloads() {
        downloadGeneration.incrementAndGet()
        tabGenerations.values.forEach { it.incrementAndGet() }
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
        }
    }

    suspend fun computeStorageStats(): StorageStats = withContext(ioDispatcher) {
        val articleFiles = articlesDir.listFiles()?.filter { it.isFile && it.name.endsWith(".html") }.orEmpty()
        val htmlBytes = articleFiles.sumOf { it.length() }
        val inlineImgBytes = sumDirBytes(articleImagesRootDir) + sumDirBytes(animatedMediaCacheDir)
        val bookFiles = booksDir.listFiles()?.filter { it.isFile && it.name.endsWith(".epub") }.orEmpty()
        val epubBytes = bookFiles.sumOf { it.length() } + sumDirBytes(epubAssetsCacheDir)
        val coverBytes = artworkRepository.totalCoverBytes()

        StorageStats(
            cachedArticleCount = articleFiles.size,
            cachedBookCount = bookFiles.size,
            articleBytes = htmlBytes + inlineImgBytes,
            bookBytes = epubBytes,
            coverBytes = coverBytes,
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

    private fun isReadableZip(file: File): Boolean {
        if (!file.exists() || !file.isFile || file.length() < 22L) return false
        return runCatching {
            ZipFile(file).use { zip ->
                zip.size() > 0
            }
        }.getOrDefault(false)
    }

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
        const val FAILURE_MARKER_TTL_MS = 24L * 60L * 60L * 1000L
        const val STALE_ANIMATED_PART_TTL_MS = 60L * 60L * 1000L

        private const val INLINE_IMAGE_ACCEPT_HEADER =
            "image/gif,image/webp,image/png,image/jpeg,*/*;q=0.8"
        private const val ANIMATED_MEDIA_ACCEPT_HEADER =
            "image/webp,image/gif,*/*;q=0.8"
        private const val ANIMATED_MARKER_SUFFIX = ".anim"
        private const val INLINE_FAIL_MARKER_SUFFIX = ".fail"
        private const val ANIMATED_MEDIA_SUFFIX = ".animbin"
        private const val ANIMATED_MEDIA_PART_SUFFIX = ".animbin.part"
        private const val ANIMATED_FAIL_MARKER_SUFFIX = ".animfail"
        private val PERMANENT_URL_FAILURE_CODES = setOf(400, 403, 404, 405, 410, 413, 414, 416, 451)
    }
}
