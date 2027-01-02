package com.epod.reader.data.content

import com.epod.eink.storage.SafeKey
import com.epod.reader.backends.common.PlainTextSanitizer
import com.epod.reader.backends.model.AccountId
import com.epod.reader.backends.model.ExtractedArticleContent
import com.epod.reader.backends.model.TabSlot
import com.epod.reader.engine.html.HtmlBlockParser
import com.epod.reader.engine.model.charLength
import java.io.File
import java.nio.charset.StandardCharsets
import kotlin.math.roundToInt
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import com.epod.reader.data.db.ReaderDocumentDao
import com.epod.reader.data.db.ReaderDocumentEntity

/**
 * Owns atomic article HTML staging, inline-image coordination, full-text article writes,
 * and bounded UTF-8 HTML file reading/capping for [ContentDownloadManager].
 */
internal class ArticleHtmlPersistenceHelper(
    private val resolveBackend: (TabSlot, AccountId) -> ResolvedTabBackend?,
    private val documentDao: ReaderDocumentDao,
    private val inlineImageDownloader: () -> ArticleInlineImageDownloader,
    private val ioDispatcher: CoroutineDispatcher,
    private val articleHtmlFile: (String) -> File,
    private val articleImagesDir: (String) -> File,
    private val targetFullResInlineDims: (ReaderDocumentEntity?) -> Pair<Int, Int>,
    private val isRssFeedArticle: (ReaderDocumentEntity) -> Boolean,
    private val currentDownloadGeneration: () -> Long,
    private val currentTabGeneration: (TabSlot) -> Long,
    private val isGenerationValid: (Long, TabSlot?, Long) -> Boolean,
    private val acquireDocEpoch: (String) -> DocEpochLease,
    private val mutexFor: (String) -> Mutex,
) {
    suspend fun prepareInlineArticleFiles(
        doc: ReaderDocumentEntity,
        rawHtmlContent: String,
        isFullText: Boolean,
        downloadInlineImages: Boolean,
    ): PreparedInlineArticleFiles? {
        if (rawHtmlContent.isBlank()) return null
        val expectedGen = currentDownloadGeneration()
        val expectedTab = doc.resolvedTabSlot
        val expectedTabGen = currentTabGeneration(expectedTab)
        val imageDownloader = inlineImageDownloader()
        return withContext(ioDispatcher) {
            if (!isGenerationValid(expectedGen, expectedTab, expectedTabGen)) return@withContext null
            acquireDocEpoch(doc.id).useLease { isEpochValid ->
                val hadExistingRow = mutexFor(doc.id).withLock {
                    currentCoroutineContext().ensureActive()
                    if (!isGenerationValid(expectedGen, expectedTab, expectedTabGen) || !isEpochValid()) {
                        return@withLock null
                    }
                    val liveRow = documentDao.getById(doc.id)
                    if (!imageDownloader.isLiveRowWritableForInlineHtml(doc, liveRow, isFullText)) {
                        return@withLock null
                    }
                    liveRow != null
                } ?: return@useLease null

                val destHtmlFile = articleHtmlFile(doc.id)
                val htmlContent = capHtmlUtf8Bytes(rawHtmlContent, ContentDownloadManager.MAX_HTML_BYTES)
                val parsedPreview = HtmlBlockParser.parseBlocks(
                    html = htmlContent,
                    baseUrl = doc.sourceUrl,
                )
                val parsedCharCount = parsedPreview.blocks.sumOf { it.charLength() }.coerceAtLeast(1)
                val (targetW, targetH) = targetFullResInlineDims(doc)
                if (downloadInlineImages) {
                    val remoteImageUrls = imageDownloader.collectRemoteInlineImageUrls(parsedPreview.blocks)
                    val docAccount = doc.accountId.takeIf { it.isNotBlank() }?.let { id ->
                        resolveBackend(doc.resolvedTabSlot, AccountId(id))?.account
                    }
                    imageDownloader.fetchAndCacheInlineImages(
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
                    if (!imageDownloader.isLiveRowWritableForInlineHtml(
                            doc = doc,
                            liveRow = postFetchLive,
                            isFullText = isFullText,
                            requireExistingRow = hadExistingRow,
                        )
                    ) {
                        return@withLock null
                    }
                    imageDownloader.writePreparedInlineHtmlAtomicallyLocked(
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

    suspend fun prepareRawInlineHtmlFile(
        doc: ReaderDocumentEntity,
        rawHtmlContent: String,
        isFullText: Boolean,
        skipIfAlreadyDownloaded: Boolean = false,
        requireExistingRow: Boolean = false,
        precheckedExisting: ReaderDocumentEntity? = null,
        usePrecheckedExisting: Boolean = false,
    ): PreparedInlineArticleFiles? {
        if (rawHtmlContent.isBlank()) return null
        val expectedGen = currentDownloadGeneration()
        val expectedTab = doc.resolvedTabSlot
        val expectedTabGen = currentTabGeneration(expectedTab)
        val imageDownloader = inlineImageDownloader()
        return withContext(ioDispatcher) {
            if (!isGenerationValid(expectedGen, expectedTab, expectedTabGen)) return@withContext null
            mutexFor(doc.id).withLock {
                currentCoroutineContext().ensureActive()
                if (!isGenerationValid(expectedGen, expectedTab, expectedTabGen)) return@withLock null
                val liveRow = if (usePrecheckedExisting) precheckedExisting else documentDao.getById(doc.id)
                if (!imageDownloader.isLiveRowWritableForInlineHtml(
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
                val htmlContent = capHtmlUtf8Bytes(rawHtmlContent, ContentDownloadManager.MAX_HTML_BYTES)
                imageDownloader.writePreparedInlineHtmlAtomicallyLocked(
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
        val expectedGen = currentDownloadGeneration()
        val expectedTab = doc.resolvedTabSlot
        val expectedTabGen = currentTabGeneration(expectedTab)
        val imageDownloader = inlineImageDownloader()
        return withContext(ioDispatcher) {
            if (!isGenerationValid(expectedGen, expectedTab, expectedTabGen)) return@withContext null
            acquireDocEpoch(doc.id).useLease { isEpochValid ->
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
                if (!allowed) return@useLease skipWithLiveRow

                val destHtmlFile = articleHtmlFile(doc.id)
                val htmlContent = capHtmlUtf8Bytes(rawHtmlContent, ContentDownloadManager.MAX_HTML_BYTES)
                val parsedPreview = HtmlBlockParser.parseBlocks(
                    html = htmlContent,
                    baseUrl = doc.sourceUrl,
                )
                val parsedCharCount = parsedPreview.blocks.sumOf { it.charLength() }.coerceAtLeast(1)
                if (downloadInlineImages) {
                    val remoteImageUrls = imageDownloader.collectRemoteInlineImageUrls(parsedPreview.blocks)
                    val docAccount = doc.accountId.takeIf { it.isNotBlank() }?.let { id ->
                        resolveBackend(doc.resolvedTabSlot, AccountId(id))?.account
                    }
                    imageDownloader.fetchAndCacheInlineImages(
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
        val expectedGen = currentDownloadGeneration()
        val expectedTab = doc.resolvedTabSlot
        val expectedTabGen = currentTabGeneration(expectedTab)
        val imageDownloader = inlineImageDownloader()
        return withContext(ioDispatcher) {
            if (!isGenerationValid(expectedGen, expectedTab, expectedTabGen)) return@withContext null
            acquireDocEpoch(doc.id).useLease { isEpochValid ->
                val htmlContent = capHtmlUtf8Bytes(extracted.htmlContent, ContentDownloadManager.MAX_HTML_BYTES)
                val cleanSourceUrl = extracted.sourceUrl?.let { PlainTextSanitizer.sanitizeHttpUrl(it) }
                val parsedPreview = HtmlBlockParser.parseBlocks(
                    html = htmlContent,
                    baseUrl = cleanSourceUrl ?: doc.sourceUrl,
                )
                val parsedCharCount = parsedPreview.blocks.sumOf { it.charLength() }.coerceAtLeast(1)
                val remoteImageUrls = imageDownloader.collectRemoteInlineImageUrls(parsedPreview.blocks)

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
                        if (!isSupportedHttpMediaUrl(trimmed, ContentDownloadManager.MAX_IMAGE_URL_CHARS)) continue
                        runCatching {
                            val stem = SafeKey.toSafeFileStem(trimmed)
                            val candidateCanonical = File(imgDir, stem).canonicalFile
                            if (candidateCanonical.parentFile == imgDirCanonical) {
                                File(imgDir, "$stem${ContentDownloadManager.INLINE_FAIL_MARKER_SUFFIX}").delete()
                                File(imgDir, "$stem${ContentDownloadManager.LEGACY_INLINE_FAIL_MARKER_SUFFIX}").delete()
                            }
                        }
                    }
                    true
                }
                if (!ready) return@useLease null

                val (targetW, targetH) = targetFullResInlineDims(doc)
                val docAccount = doc.accountId.takeIf { it.isNotBlank() }?.let { id ->
                    resolveBackend(doc.resolvedTabSlot, AccountId(id))?.account
                }
                imageDownloader.fetchAndCacheInlineImages(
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

    companion object {
        internal fun capHtmlUtf8Bytes(html: String, maxBytes: Int = ContentDownloadManager.MAX_HTML_BYTES): String {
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

        internal fun escapeBasicHtml(raw: String): String =
            raw.replace("&", "&amp;")
                .replace("<", "&lt;")
                .replace(">", "&gt;")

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
