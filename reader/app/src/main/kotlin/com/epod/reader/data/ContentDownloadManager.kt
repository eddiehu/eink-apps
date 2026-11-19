package com.epod.reader.data

import com.epod.reader.api.ReaderApi
import com.epod.reader.api.ReadwiseApiException
import com.epod.reader.engine.DocBlock
import com.epod.reader.engine.EpubParser
import com.epod.reader.engine.GifFirstFrameExtractor
import com.epod.reader.engine.HtmlBlockParser
import com.epod.reader.engine.ImageHeaderSniffer
import com.epod.reader.engine.ParsedDocument
import com.epod.reader.engine.ResolvedImageAsset
import com.epod.reader.engine.SafeKey
import com.epod.reader.engine.charLength
import java.io.File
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
    private val maxAnimatedCacheTotalBytes: Long = MAX_ANIMATED_CACHE_TOTAL_BYTES,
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
    private val mapGuard = Any()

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

    fun articleInlineImageFile(docId: String, imageUrl: String): File =
        SafeKey.resolveChildFile(articleImagesDir(docId), imageUrl, MonochromeArtworkRepository.PNG_SUFFIX)

    fun articleInlineAnimatedMarkerFile(docId: String, imageUrl: String): File =
        SafeKey.resolveChildFile(articleImagesDir(docId), imageUrl, ANIMATED_MARKER_SUFFIX)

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

                // Parse image URLs and stream/monochrome-dither inline http(s) images (slicing Frame 0 for GIFs)
                val parsedPreview = HtmlBlockParser.parseBlocks(htmlContent)
                val parsedCharCount = parsedPreview.blocks.sumOf { it.charLength() }.coerceAtLeast(1)
                val remoteImageUrls = parsedPreview.blocks
                    .filterIsInstance<DocBlock.ImageBlock>()
                    .map { it.src.trim() }
                    .filter { it.startsWith("http://", true) || it.startsWith("https://", true) }
                    .distinct()
                    .take(MAX_INLINE_IMAGES_PER_ARTICLE)

                fetchAndCacheInlineImages(doc.id, remoteImageUrls)

                SafeKey.writeTextAtomically(destHtmlFile, htmlContent)

                documentDao.updateDownloadState(
                    id = doc.id,
                    isDownloaded = true,
                    localContentPath = destHtmlFile.absolutePath,
                    localCoverPath = current.localCoverPath,
                    charCount = parsedCharCount,
                )
                documentDao.getById(doc.id) ?: current.copy(
                    isDownloaded = true,
                    localContentPath = destHtmlFile.absolutePath,
                    charCount = parsedCharCount,
                )
            } finally {
                markDownloading(doc.id, false)
            }
        }
    }

    private suspend fun fetchAndCacheInlineImages(
        docId: String,
        imageUrls: List<String>,
    ): Int {
        if (imageUrls.isEmpty()) return 0
        val imgDir = articleImagesDir(docId).apply { mkdirs() }
        var newlyCached = 0
        for (rawUrl in imageUrls) {
            val imgUrl = rawUrl.trim()
            if (imgUrl.isEmpty()) continue
            val targetImgFile = runCatching {
                SafeKey.resolveChildFile(imgDir, imgUrl, MonochromeArtworkRepository.PNG_SUFFIX)
            }.getOrNull() ?: continue
            if (targetImgFile.exists() && targetImgFile.length() > 0L) continue

            val extracted = runCatching {
                readerApi.streamRemoteAsset(
                    url = imgUrl,
                    includeAuth = false,
                    acceptHeader = INLINE_IMAGE_ACCEPT_HEADER,
                ) { stream ->
                    GifFirstFrameExtractor.extractFirstFrameOrBoundedBytes(stream)
                }
            }.getOrNull() ?: continue

            val written = artworkRepository.transcodeBytesToMonochromeFile(
                rawBytes = extracted.firstFrameBytes,
                destFile = targetImgFile,
                maxWidthPx = MonochromeArtworkRepository.MAX_INLINE_WIDTH_PX,
                maxHeightPx = MonochromeArtworkRepository.MAX_INLINE_HEIGHT_PX,
            ) ?: continue

            if (written.exists() && written.length() > 0L) {
                newlyCached++
                if (extracted.isAnimated || GifFirstFrameExtractor.isLikelyAnimatedUrl(imgUrl)) {
                    val markerFile = runCatching {
                        articleInlineAnimatedMarkerFile(docId, imgUrl)
                    }.getOrNull()
                    if (markerFile != null) {
                        runCatching { SafeKey.writeTextAtomically(markerFile, "1") }
                    }
                }
            }
        }
        return newlyCached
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
            var parsed = HtmlBlockParser.parseDocument(
                docId = ensured.id,
                title = ensured.title,
                author = ensured.author.takeIf { it.isNotBlank() },
                html = html,
                imageResolver = { src -> resolveCachedArticleImage(ensured.id, src) },
            )

            val missingUrls = parsed.blocks
                .filterIsInstance<DocBlock.ImageBlock>()
                .map { it.src.trim() }
                .filter { it.startsWith("http://", true) || it.startsWith("https://", true) }
                .distinct()
                .take(MAX_INLINE_IMAGES_PER_ARTICLE)
                .filter { imgUrl ->
                    val existing = runCatching { articleInlineImageFile(ensured.id, imgUrl) }.getOrNull()
                    existing == null || !existing.exists() || existing.length() <= 0L
                }

            if (missingUrls.isNotEmpty()) {
                val newlyCached = mutexFor(ensured.id).withLock {
                    runCatching {
                        fetchAndCacheInlineImages(ensured.id, missingUrls)
                    }.getOrDefault(0)
                }
                if (newlyCached > 0) {
                    parsed = HtmlBlockParser.parseDocument(
                        docId = ensured.id,
                        title = ensured.title,
                        author = ensured.author.takeIf { it.isNotBlank() },
                        html = html,
                        imageResolver = { src -> resolveCachedArticleImage(ensured.id, src) },
                    )
                }
            }
            parsed
        }
    }

    fun resolveCachedArticleImage(docId: String, rawSrc: String): ResolvedImageAsset? {
        val trimmed = rawSrc.trim()
        if (trimmed.isEmpty()) return null
        val imgFile = runCatching { articleInlineImageFile(docId, trimmed) }.getOrNull() ?: return null
        if (!imgFile.exists() || imgFile.length() <= 0L) return null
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
    ): File? = withContext(ioDispatcher) {
        if (!localPath.isNullOrBlank()) {
            val localFile = File(localPath)
            if (localFile.exists() && localFile.isFile &&
                !localFile.name.endsWith(MonochromeArtworkRepository.PNG_SUFFIX) &&
                GifFirstFrameExtractor.isAnimatedFile(localFile)
            ) {
                return@withContext localFile
            }
            val parent = localFile.parentFile
            if (parent != null && parent.exists()) {
                val stem = if (localFile.name.endsWith(MonochromeArtworkRepository.PNG_SUFFIX)) {
                    localFile.name.removeSuffix(MonochromeArtworkRepository.PNG_SUFFIX)
                } else {
                    localFile.nameWithoutExtension
                }
                val siblingAnimated = parent.listFiles()?.firstOrNull { candidate ->
                    candidate.isFile &&
                        candidate != localFile &&
                        !candidate.name.endsWith(MonochromeArtworkRepository.PNG_SUFFIX) &&
                        !candidate.name.endsWith(ANIMATED_MARKER_SUFFIX) &&
                        candidate.nameWithoutExtension == stem &&
                        GifFirstFrameExtractor.isAnimatedFile(candidate)
                }
                if (siblingAnimated != null) {
                    return@withContext siblingAnimated
                }
            }
        }

        val trimmedSrc = src.trim()
        if (!trimmedSrc.startsWith("http://", ignoreCase = true) &&
            !trimmedSrc.startsWith("https://", ignoreCase = true)
        ) {
            return@withContext null
        }

        animatedMediaCacheDir.mkdirs()
        val dest = runCatching {
            SafeKey.resolveChildFile(animatedMediaCacheDir, trimmedSrc, ANIMATED_MEDIA_SUFFIX)
        }.getOrNull() ?: return@withContext null
        val part = runCatching {
            SafeKey.resolveChildFile(animatedMediaCacheDir, trimmedSrc, ANIMATED_MEDIA_PART_SUFFIX)
        }.getOrNull() ?: return@withContext null
        val stemKey = SafeKey.toSafeFileStem(trimmedSrc)

        animatedMutexFor(stemKey).withLock {
            if (dest.exists() && dest.length() > 0L) {
                if (GifFirstFrameExtractor.isAnimatedFile(dest)) {
                    runCatching { dest.setLastModified(nowMs()) }
                    return@withLock dest
                } else {
                    dest.delete()
                }
            }

            val downloaded = runCatching {
                readerApi.downloadToFile(
                    url = trimmedSrc,
                    destFile = dest,
                    resumePartFile = part,
                    maxBytes = MAX_ANIMATED_MEDIA_BYTES,
                    includeAuth = false,
                    acceptHeader = ANIMATED_MEDIA_ACCEPT_HEADER,
                )
            }.getOrNull() ?: run {
                part.delete()
                return@withLock null
            }

            if (!GifFirstFrameExtractor.isAnimatedFile(downloaded)) {
                downloaded.delete()
                part.delete()
                return@withLock null
            }

            runCatching { downloaded.setLastModified(nowMs()) }
            pruneAnimatedMediaCacheIfNeeded(keepFile = downloaded)
            downloaded
        }
    }

    private suspend fun pruneAnimatedMediaCacheIfNeeded(keepFile: File) {
        animatedCachePruneMutex.withLock {
            val cachedFiles = animatedMediaCacheDir.listFiles()
                ?.filter { it.isFile && it.name.endsWith(ANIMATED_MEDIA_SUFFIX) }
                .orEmpty()
            var totalBytes = cachedFiles.sumOf { it.length() }
            if (totalBytes <= maxAnimatedCacheTotalBytes) return@withLock

            val evictionOrder = cachedFiles
                .filter { it != keepFile }
                .sortedWith(compareBy<File> { it.lastModified() }.thenBy { it.name })
            for (victim in evictionOrder) {
                if (totalBytes <= maxAnimatedCacheTotalBytes) break
                val victimBytes = victim.length()
                if (victim.delete()) {
                    totalBytes -= victimBytes
                }
            }
        }
    }

    suspend fun pruneDocumentContent(docId: String, clearCover: Boolean = false) = withContext(ioDispatcher) {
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
                clearCover = clearCover,
            )
        }
    }

    suspend fun clearUnpinnedCache(pinnedDocIds: Set<String>) = withContext(ioDispatcher) {
        val allDocs = documentDao.getAll()
        for (doc in allDocs) {
            if (doc.id !in pinnedDocIds && (doc.isDownloaded || !doc.localContentPath.isNullOrBlank())) {
                pruneDocumentContent(doc.id, clearCover = false)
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
            if (dir.name !in allowedStems) dir.deleteRecursively()
        }
        animatedMediaCacheDir.listFiles()?.forEach { it.deleteRecursively() }
    }

    suspend fun clearAllLocalFiles() = withContext(ioDispatcher) {
        articlesDir.listFiles()?.forEach { it.deleteRecursively() }
        articleImagesRootDir.listFiles()?.forEach { it.deleteRecursively() }
        booksDir.listFiles()?.forEach { it.deleteRecursively() }
        epubAssetsCacheDir.listFiles()?.forEach { it.deleteRecursively() }
        animatedMediaCacheDir.listFiles()?.forEach { it.deleteRecursively() }
        artworkRepository.clearAllCovers()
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

    private fun escapeBasicHtml(raw: String): String =
        raw.replace("&", "&amp;")
            .replace("<", "&lt;")
            .replace(">", "&gt;")

    companion object {
        const val MAX_INLINE_IMAGES_PER_ARTICLE = 60
        const val MAX_ANIMATED_MEDIA_BYTES = 48L * 1024L * 1024L
        const val MAX_ANIMATED_CACHE_TOTAL_BYTES = 128L * 1024L * 1024L

        private const val INLINE_IMAGE_ACCEPT_HEADER =
            "image/gif,image/webp,image/png,image/jpeg,*/*;q=0.8"
        private const val ANIMATED_MEDIA_ACCEPT_HEADER =
            "image/webp,image/gif,*/*;q=0.8"
        private const val ANIMATED_MARKER_SUFFIX = ".anim"
        private const val ANIMATED_MEDIA_SUFFIX = ".animbin"
        private const val ANIMATED_MEDIA_PART_SUFFIX = ".animbin.part"
    }
}
