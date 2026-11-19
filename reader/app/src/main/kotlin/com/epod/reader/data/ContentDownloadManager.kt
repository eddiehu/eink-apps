package com.epod.reader.data

import com.epod.reader.api.ReaderApi
import com.epod.reader.api.ReadwiseApiException
import com.epod.reader.engine.DocBlock
import com.epod.reader.engine.EpubParser
import com.epod.reader.engine.HtmlBlockParser
import com.epod.reader.engine.ImageHeaderSniffer
import com.epod.reader.engine.ParsedDocument
import com.epod.reader.engine.ResolvedImageAsset
import java.io.File
import java.io.FileOutputStream
import java.nio.charset.StandardCharsets
import java.util.zip.ZipFile
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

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
    private val readerApi: ReaderApi,
    private val documentDao: ReaderDocumentDao,
    private val artworkRepository: MonochromeArtworkRepository,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
) {
    val articlesDir: File = File(filesRootDir, "articles").apply { mkdirs() }
    val articleImagesRootDir: File = File(filesRootDir, "article_images").apply { mkdirs() }
    val booksDir: File = File(filesRootDir, "books").apply { mkdirs() }
    val epubAssetsCacheDir: File = File(cacheRootDir, "epub_assets").apply { mkdirs() }

    private val perDocLocks = HashMap<String, Mutex>()
    private val mapGuard = Any()

    private val _activeDownloadsFlow = MutableStateFlow<Set<String>>(emptySet())
    val activeDownloadsFlow: StateFlow<Set<String>> = _activeDownloadsFlow.asStateFlow()

    private fun mutexFor(docId: String): Mutex = synchronized(mapGuard) {
        perDocLocks.getOrPut(docId) { Mutex() }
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

    fun articleInlineImageFile(docId: String, imageUrl: String): File =
        SafeKey.resolveChildFile(articleImagesDir(docId), imageUrl, MonochromeArtworkRepository.PNG_SUFFIX)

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
    ): ReaderDocumentEntity? = withContext(ioDispatcher) {
        mutexFor(doc.id).withLock {
            val current = documentDao.getById(doc.id) ?: doc
            val destHtmlFile = articleHtmlFile(doc.id)
            if (current.isDownloaded && destHtmlFile.exists() && destHtmlFile.length() > 0L && preloadedHtml == null) {
                return@withLock current
            }

            markDownloading(doc.id, true)
            try {
                val htmlContent = preloadedHtml?.takeIf { it.isNotBlank() }
                    ?: run {
                        val fetched = readerApi.fetchDocumentById(doc.id, withHtmlContent = true)
                        fetched?.htmlContent?.takeIf { it.isNotBlank() }
                            ?: fetched?.summary?.takeIf { it.isNotBlank() }?.let { "<p>${escapeBasicHtml(it)}</p>" }
                    }
                    ?: "<p>${escapeBasicHtml(current.title)}</p>"

                // Parse image URLs and prefetch/monochrome-dither inline http(s) images
                val parsedPreview = HtmlBlockParser.parseBlocks(htmlContent)
                val remoteImageUrls = parsedPreview.blocks
                    .filterIsInstance<DocBlock.ImageBlock>()
                    .map { it.src.trim() }
                    .filter { it.startsWith("http://", true) || it.startsWith("https://", true) }
                    .distinct()
                    .take(MAX_INLINE_IMAGES_PER_ARTICLE)

                if (remoteImageUrls.isNotEmpty()) {
                    val imgDir = articleImagesDir(doc.id).apply { mkdirs() }
                    for (imgUrl in remoteImageUrls) {
                        val targetImgFile = SafeKey.resolveChildFile(
                            imgDir,
                            imgUrl,
                            MonochromeArtworkRepository.PNG_SUFFIX,
                        )
                        if (targetImgFile.exists() && targetImgFile.length() > 0L) continue
                        val rawBytes = runCatching {
                            readerApi.fetchRawBytes(imgUrl, MonochromeArtworkRepository.MAX_IMAGE_DOWNLOAD_BYTES)
                        }.getOrNull() ?: continue
                        artworkRepository.transcodeBytesToMonochromeFile(
                            rawBytes = rawBytes,
                            destFile = targetImgFile,
                            maxWidthPx = MonochromeArtworkRepository.MAX_INLINE_WIDTH_PX,
                            maxHeightPx = MonochromeArtworkRepository.MAX_INLINE_HEIGHT_PX,
                        )
                    }
                }

                writeTextAtomically(destHtmlFile, htmlContent)

                documentDao.updateDownloadState(
                    id = doc.id,
                    isDownloaded = true,
                    localContentPath = destHtmlFile.absolutePath,
                    localCoverPath = current.localCoverPath,
                )
                documentDao.getById(doc.id) ?: current.copy(
                    isDownloaded = true,
                    localContentPath = destHtmlFile.absolutePath,
                )
            } finally {
                markDownloading(doc.id, false)
            }
        }
    }

    suspend fun downloadBookEpub(
        doc: ReaderDocumentEntity,
        preloadedRawSourceUrl: String? = null,
    ): ReaderDocumentEntity? = withContext(ioDispatcher) {
        mutexFor(doc.id).withLock {
            val current = documentDao.getById(doc.id) ?: doc
            val destEpub = bookEpubFile(doc.id)
            val partFile = bookEpubPartFile(doc.id)

            if (current.isDownloaded && isReadableZip(destEpub)) {
                return@withLock current
            }

            markDownloading(doc.id, true)
            try {
                var candidateUrl = preloadedRawSourceUrl?.takeIf { it.isNotBlank() }
                if (candidateUrl == null) {
                    candidateUrl = readerApi.fetchDocumentById(
                        docId = doc.id,
                        withRawSourceUrl = true,
                    )?.rawSourceUrl?.takeIf { it.isNotBlank() }
                }
                if (candidateUrl == null) {
                    throw ReadwiseApiException(404, "No downloadable EPUB raw_source_url for ${doc.id}")
                }

                try {
                    readerApi.downloadToFile(
                        url = candidateUrl,
                        destFile = destEpub,
                        resumePartFile = partFile,
                    )
                } catch (err: ReadwiseApiException) {
                    // S3 pre-signed raw_source_url expires after 1 hour (HTTP 403/400): refresh once
                    if (preloadedRawSourceUrl != null && (err.statusCode == 403 || err.statusCode == 400)) {
                        partFile.delete()
                        val freshUrl = readerApi.fetchDocumentById(
                            docId = doc.id,
                            withRawSourceUrl = true,
                        )?.rawSourceUrl?.takeIf { it.isNotBlank() }
                            ?: throw err
                        readerApi.downloadToFile(
                            url = freshUrl,
                            destFile = destEpub,
                            resumePartFile = partFile,
                        )
                    } else {
                        throw err
                    }
                }

                if (!isReadableZip(destEpub)) {
                    destEpub.delete()
                    partFile.delete()
                    throw IllegalStateException("Downloaded file is not a valid EPUB archive: ${doc.id}")
                }

                // Resolve monochrome cover (prefer remote coverUrl, fallback to embedded EPUB cover)
                var coverPath = current.localCoverPath?.takeIf { File(it).exists() }
                if (coverPath == null) {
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
                        // Remote cover URL might fail; try embedded EPUB cover as fallback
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

                documentDao.updateDownloadState(
                    id = doc.id,
                    isDownloaded = true,
                    localContentPath = destEpub.absolutePath,
                    localCoverPath = coverPath,
                )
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

    suspend fun loadParsedDocument(doc: ReaderDocumentEntity): ParsedDocument = withContext(ioDispatcher) {
        val ensured = if (hasValidLocalContent(doc)) {
            doc
        } else {
            downloadDocument(doc) ?: throw IllegalStateException("Unable to download content for ${doc.id}")
        }
        val contentFile = ensured.localContentPath?.let(::File)
            ?: throw IllegalStateException("Missing local content path for ${doc.id}")

        if (ensured.kind == DocumentKinds.BOOK) {
            val result = EpubParser.parse(
                docId = ensured.id,
                epubFile = contentFile,
                assetCacheRootDir = epubAssetsCacheDir,
                fallbackTitle = ensured.title,
                fallbackAuthor = ensured.author.takeIf { it.isNotBlank() },
                imagePostProcessor = { extractedImg ->
                    artworkRepository.transcodeLocalImageInPlaceOrSibling(
                        sourceFile = extractedImg,
                        maxWidthPx = MonochromeArtworkRepository.MAX_INLINE_WIDTH_PX,
                        maxHeightPx = MonochromeArtworkRepository.MAX_INLINE_HEIGHT_PX,
                    )
                },
            )
            if (ensured.localCoverPath == null && result.extractedCoverFile != null) {
                val monoCover = artworkRepository.getOrFetchCoverFile(
                    cacheKey = ensured.id,
                    remoteUrl = null,
                    localSourceFile = result.extractedCoverFile,
                )
                if (monoCover != null) {
                    documentDao.updateLocalCoverPath(ensured.id, monoCover.absolutePath)
                }
            }
            result.document
        } else {
            val html = contentFile.readText(StandardCharsets.UTF_8)
            HtmlBlockParser.parseDocument(
                docId = ensured.id,
                title = ensured.title,
                author = ensured.author.takeIf { it.isNotBlank() },
                html = html,
                imageResolver = { src -> resolveCachedArticleImage(ensured.id, src) },
            )
        }
    }

    fun resolveCachedArticleImage(docId: String, rawSrc: String): ResolvedImageAsset? {
        val trimmed = rawSrc.trim()
        if (trimmed.isEmpty()) return null
        val imgFile = runCatching { articleInlineImageFile(docId, trimmed) }.getOrNull() ?: return null
        if (!imgFile.exists() || imgFile.length() <= 0L) return null
        val dims = ImageHeaderSniffer.sniffFile(imgFile)
        return ResolvedImageAsset(
            resolvedSrc = trimmed,
            localPath = imgFile.absolutePath,
            intrinsicWidth = dims?.first ?: 0,
            intrinsicHeight = dims?.second ?: 0,
        )
    }

    suspend fun pruneDocumentContent(docId: String) = withContext(ioDispatcher) {
        mutexFor(docId).withLock {
            runCatching { articleHtmlFile(docId).delete() }
            runCatching { File(articlesDir, "${articleHtmlFile(docId).name}.tmp").delete() }
            runCatching { articleImagesDir(docId).deleteRecursively() }
            runCatching { bookEpubFile(docId).delete() }
            runCatching { bookEpubPartFile(docId).delete() }
            runCatching { SafeKey.resolveChildDir(epubAssetsCacheDir, docId).deleteRecursively() }
            documentDao.updateDownloadState(
                id = docId,
                isDownloaded = false,
                localContentPath = null,
                localCoverPath = null,
            )
        }
    }

    suspend fun clearUnpinnedCache(pinnedDocIds: Set<String>) = withContext(ioDispatcher) {
        val allDocs = documentDao.getAll()
        for (doc in allDocs) {
            if (doc.id !in pinnedDocIds && doc.isDownloaded) {
                pruneDocumentContent(doc.id)
            }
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
            dir.deleteRecursively()
        }
    }

    suspend fun clearAllLocalFiles() = withContext(ioDispatcher) {
        articlesDir.listFiles()?.forEach { it.deleteRecursively() }
        articleImagesRootDir.listFiles()?.forEach { it.deleteRecursively() }
        booksDir.listFiles()?.forEach { it.deleteRecursively() }
        epubAssetsCacheDir.listFiles()?.forEach { it.deleteRecursively() }
        artworkRepository.clearAllCovers()
    }

    suspend fun computeStorageStats(): StorageStats = withContext(ioDispatcher) {
        val articleFiles = articlesDir.listFiles()?.filter { it.isFile && it.name.endsWith(".html") }.orEmpty()
        val htmlBytes = articleFiles.sumOf { it.length() }
        val inlineImgBytes = sumDirBytes(articleImagesRootDir)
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

    private fun writeTextAtomically(dest: File, content: String) {
        dest.parentFile?.mkdirs()
        val tmp = File(dest.parentFile, "${dest.name}.tmp")
        val bytes = content.toByteArray(StandardCharsets.UTF_8)
        FileOutputStream(tmp).use { fos ->
            fos.write(bytes)
            fos.flush()
            runCatching { fos.fd.sync() }
        }
        if (dest.exists()) dest.delete()
        if (!tmp.renameTo(dest)) {
            tmp.copyTo(dest, overwrite = true)
            tmp.delete()
        }
    }

    private fun escapeBasicHtml(raw: String): String =
        raw.replace("&", "&amp;")
            .replace("<", "&lt;")
            .replace(">", "&gt;")

    companion object {
        private const val MAX_INLINE_IMAGES_PER_ARTICLE = 25
    }
}
