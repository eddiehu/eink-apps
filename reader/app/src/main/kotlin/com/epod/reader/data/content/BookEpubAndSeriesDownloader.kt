package com.epod.reader.data.content

import com.epod.eink.storage.SafeKey
import com.epod.reader.backends.api.AssetDownloader
import com.epod.reader.backends.api.BooksBackend
import com.epod.reader.backends.model.AccountId
import com.epod.reader.backends.model.AccountRecord
import com.epod.reader.backends.model.BackendException
import com.epod.reader.backends.model.TabSlot
import com.epod.reader.engine.model.DocBlock
import com.epod.reader.engine.epub.EpubParseResult
import com.epod.reader.engine.epub.EpubParser
import com.epod.reader.engine.epub.EpubRemoteOpfSniffer
import com.epod.reader.engine.epub.EpubSeriesMetadata
import com.epod.reader.engine.model.ParsedDocument
import java.io.File
import java.io.IOException
import java.util.zip.ZipException
import java.util.zip.ZipFile
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import com.epod.reader.data.db.BookSeriesMetadataUpdate
import com.epod.reader.data.db.ReaderDocumentDao
import com.epod.reader.data.db.ReaderDocumentEntity

/**
 * Owns EPUB binary download + pre-signed URL refresh, local cover/series extraction, remote OPF
 * range series sniffing, and EPUB parsing for [ContentDownloadManager].
 */
internal class BookEpubAndSeriesDownloader(
    private val assetDownloader: AssetDownloader,
    private val resolveBackend: (TabSlot, AccountId) -> ResolvedTabBackend?,
    private val documentDao: ReaderDocumentDao,
    private val artworkRepository: MonochromeArtworkRepository,
    private val ioDispatcher: CoroutineDispatcher,
    private val epubAssetsCacheDir: File,
    private val bookEpubFile: (String) -> File,
    private val bookEpubPartFile: (String) -> File,
    private val hasValidLocalContent: (ReaderDocumentEntity) -> Boolean,
    private val isGenerationValid: (Long, TabSlot?, Long) -> Boolean,
    private val acquireDocEpoch: (String) -> DocEpochLease,
    private val mutexFor: (String) -> Mutex,
    private val markDownloading: (String, Boolean) -> Unit,
    private val currentDownloadGeneration: () -> Long,
    private val currentTabGeneration: (TabSlot) -> Long,
    private val maxParsedBookCacheChars: Long = MAX_PARSED_BOOK_CACHE_CHARS,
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
    private data class EpubParseCacheKey(
        val accountId: String,
        val docId: String,
        val fileLength: Long,
        val lastModifiedMs: Long,
        val preferredImageSuffix: String,
    )

    private class RefCountedMutex {
        val mutex = Mutex()
        var refs = 0
    }

    private val bookTransferLockGuard = Any()
    private val bookTransferLocks = HashMap<String, RefCountedMutex>()

    private suspend inline fun <T> withPerBookTransferLock(docId: String, block: () -> T): T {
        val entry = synchronized(bookTransferLockGuard) {
            bookTransferLocks.getOrPut(docId) { RefCountedMutex() }.also { it.refs++ }
        }
        return try {
            entry.mutex.withLock { block() }
        } finally {
            synchronized(bookTransferLockGuard) {
                entry.refs--
                if (entry.refs <= 0 && bookTransferLocks[docId] === entry) {
                    bookTransferLocks.remove(docId)
                }
            }
        }
    }

    private val parsedBookCache = LinkedHashMap<EpubParseCacheKey, EpubParseResult>(4, 0.75f, true)
    private var parsedBookCacheEpoch: Long = 0L
    private val remoteOpfSniffer = EpubRemoteOpfSniffer(assetDownloader)

    fun evictParsedBook(docId: String) {
        synchronized(parsedBookCache) {
            parsedBookCacheEpoch++
            val iter = parsedBookCache.entries.iterator()
            while (iter.hasNext()) {
                if (iter.next().key.docId == docId) {
                    iter.remove()
                }
            }
        }
    }

    fun evictUnpinnedParsedBooks(pinnedDocIds: Set<String>) {
        synchronized(parsedBookCache) {
            parsedBookCacheEpoch++
            val iter = parsedBookCache.entries.iterator()
            while (iter.hasNext()) {
                if (iter.next().key.docId !in pinnedDocIds) {
                    iter.remove()
                }
            }
        }
    }

    fun clearParsedBookCache() {
        synchronized(parsedBookCache) {
            parsedBookCacheEpoch++
            parsedBookCache.clear()
        }
    }

    fun peekCachedParsedBook(
        accountId: String,
        docId: String,
        contentFile: File,
    ): ParsedDocument? {
        val fileLength = contentFile.length()
        val lastModifiedMs = contentFile.lastModified()
        return synchronized(parsedBookCache) {
            parsedBookCache.entries.firstOrNull { (key, _) ->
                key.accountId == accountId &&
                    key.docId == docId &&
                    key.fileLength == fileLength &&
                    key.lastModifiedMs == lastModifiedMs
            }?.value?.document
        }
    }

    suspend fun downloadBookEpub(
        doc: ReaderDocumentEntity,
        preloadedRawSourceUrl: String? = null,
    ): ReaderDocumentEntity? {
        val expectedGen = currentDownloadGeneration()
        val expectedTab = TabSlot.BOOKS
        val expectedTabGen = currentTabGeneration(expectedTab)
        return withContext(ioDispatcher) {
            if (!isGenerationValid(expectedGen, expectedTab, expectedTabGen)) return@withContext null
            acquireDocEpoch(doc.id).useLease { isEpochValid ->
                withPerBookTransferLock(doc.id) {
                    currentCoroutineContext().ensureActive()
                    if (!isGenerationValid(expectedGen, expectedTab, expectedTabGen) || !isEpochValid()) {
                        return@withPerBookTransferLock null
                    }
                    val destEpub = bookEpubFile(doc.id)
                    val partFile = bookEpubPartFile(doc.id)
                    val stagedEpub = File(destEpub.parentFile, "${destEpub.name}.staged")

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
                        alreadyDownloaded = current.isDownloaded && isReadableZip(destEpub)
                        true
                    }
                    if (!initialValid) return@withPerBookTransferLock null
                    if (alreadyDownloaded) {
                        return@withPerBookTransferLock current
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
                        if (!isGenerationValid(expectedGen, expectedTab, expectedTabGen) || !isEpochValid()) {
                            return@withPerBookTransferLock null
                        }

                        try {
                            assetDownloader.downloadToFile(
                                url = candidateUrl,
                                destFile = stagedEpub,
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
                                stagedEpub.delete()
                                val freshUrl = booksBackend.refreshBookDownloadUrl(
                                    resolvedBackend.account,
                                    current.remoteId,
                                ) ?: throw err
                                currentCoroutineContext().ensureActive()
                                if (!isGenerationValid(expectedGen, expectedTab, expectedTabGen) || !isEpochValid()) {
                                    return@withPerBookTransferLock null
                                }
                                assetDownloader.downloadToFile(
                                    url = freshUrl,
                                    destFile = stagedEpub,
                                    resumePartFile = partFile,
                                    account = resolvedBackend.account,
                                    includeAccountAuthIfSameOrigin = false,
                                )
                            } else {
                                throw err
                            }
                        }

                        if (!isGenerationValid(expectedGen, expectedTab, expectedTabGen) || !isEpochValid()) {
                            stagedEpub.delete()
                            partFile.delete()
                            return@withPerBookTransferLock null
                        }
                        currentCoroutineContext().ensureActive()

                        if (!isReadableZip(stagedEpub)) {
                            stagedEpub.delete()
                            partFile.delete()
                            throw IllegalStateException("Downloaded file is not a valid EPUB archive: ${doc.id}")
                        }

                        // Resolve monochrome cover outside mutexFor(doc.id) (prefer remote coverUrl, fallback to embedded EPUB cover)
                        var coverPath = current.localCoverPath?.takeIf { File(it).exists() }
                        if (coverPath == null &&
                            isGenerationValid(expectedGen, expectedTab, expectedTabGen) &&
                            isEpochValid()
                        ) {
                            val extractedCover = if (current.coverUrl.isNullOrBlank()) {
                                EpubParser.extractCoverOnly(
                                    docId = doc.id,
                                    epubFile = stagedEpub,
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
                                    epubFile = stagedEpub,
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

                        mutexFor(doc.id).withLock {
                            val liveBeforeCommit = documentDao.getById(doc.id)
                            val rowDeleted = hadExistingRow && liveBeforeCommit == null
                            if (!isGenerationValid(expectedGen, expectedTab, expectedTabGen) ||
                                !isEpochValid() ||
                                rowDeleted
                            ) {
                                stagedEpub.delete()
                                partFile.delete()
                                runCatching { SafeKey.resolveChildDir(epubAssetsCacheDir, doc.id).deleteRecursively() }
                                return@withLock null
                            }
                            currentCoroutineContext().ensureActive()

                            evictParsedBook(doc.id)
                            destEpub.parentFile?.mkdirs()
                            if (destEpub.exists()) {
                                destEpub.delete()
                            }
                            if (!stagedEpub.renameTo(destEpub)) {
                                stagedEpub.copyTo(destEpub, overwrite = true)
                                stagedEpub.delete()
                            }

                            if (!isGenerationValid(expectedGen, expectedTab, expectedTabGen) || !isEpochValid()) {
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
                            val liveAfterWrite = documentDao.getById(doc.id) ?: current
                            if (!liveAfterWrite.seriesMetadataScanned &&
                                isGenerationValid(expectedGen, expectedTab, expectedTabGen) &&
                                isEpochValid()
                            ) {
                                scanLocalFileSeriesMetadataLocked(
                                    docId = doc.id,
                                    epubFile = destEpub,
                                    fallbackExisting = liveAfterWrite,
                                    expectedGen = expectedGen,
                                    expectedTab = expectedTab,
                                    expectedTabGen = expectedTabGen,
                                    persistToDb = true,
                                )
                            }
                            documentDao.getById(doc.id) ?: current.copy(
                                isDownloaded = true,
                                localContentPath = destEpub.absolutePath,
                                localCoverPath = coverPath,
                            )
                        }
                    } finally {
                        runCatching { stagedEpub.delete() }
                        if (!isEpochValid()) {
                            runCatching { partFile.delete() }
                            runCatching { SafeKey.resolveChildDir(epubAssetsCacheDir, doc.id).deleteRecursively() }
                        }
                        markDownloading(doc.id, false)
                    }
                }
            }
        }
    }

    suspend fun scanLocalBookSeriesMetadata(doc: ReaderDocumentEntity): EpubSeriesMetadata? =
        scanLocalBookSeriesMetadataInternal(doc, persistToDb = true).metadata

    suspend fun scanLocalBookSeriesMetadataForBatch(doc: ReaderDocumentEntity): BookSeriesMetadataUpdate? =
        scanLocalBookSeriesMetadataInternal(doc, persistToDb = false).pendingUpdate

    suspend fun sniffRemoteBookSeriesMetadata(
        doc: ReaderDocumentEntity,
        preloadedRawSourceUrl: String? = null,
    ): EpubSeriesMetadata? =
        sniffRemoteBookSeriesMetadataInternal(doc, preloadedRawSourceUrl, persistToDb = true).metadata

    suspend fun sniffRemoteBookSeriesMetadataForBatch(
        doc: ReaderDocumentEntity,
        preloadedRawSourceUrl: String? = null,
    ): BookSeriesMetadataUpdate? =
        sniffRemoteBookSeriesMetadataInternal(doc, preloadedRawSourceUrl, persistToDb = false).pendingUpdate

    private data class SeriesScanOutcome(
        val metadata: EpubSeriesMetadata? = null,
        val pendingUpdate: BookSeriesMetadataUpdate? = null,
    )

    private suspend fun scanLocalBookSeriesMetadataInternal(
        doc: ReaderDocumentEntity,
        persistToDb: Boolean,
    ): SeriesScanOutcome {
        val expectedGen = currentDownloadGeneration()
        val expectedTab = doc.resolvedTabSlot
        val expectedTabGen = currentTabGeneration(expectedTab)
        return withContext(ioDispatcher) {
            if (!doc.isBook || !isGenerationValid(expectedGen, expectedTab, expectedTabGen)) {
                return@withContext SeriesScanOutcome()
            }
            mutexFor(doc.id).withLock {
                currentCoroutineContext().ensureActive()
                if (!isGenerationValid(expectedGen, expectedTab, expectedTabGen)) {
                    return@withLock SeriesScanOutcome()
                }
                val current = documentDao.getById(doc.id) ?: doc
                if (current.seriesMetadataScanned) {
                    return@withLock SeriesScanOutcome(
                        metadata = EpubSeriesMetadata(current.seriesName, current.seriesIndex),
                    )
                }
                val epubFile = current.localContentPath?.takeIf { it.isNotBlank() }?.let(::File)
                    ?.takeIf { it.exists() && it.isFile && it.length() > 0L }
                    ?: bookEpubFile(doc.id).takeIf { it.exists() && it.isFile && it.length() > 0L }
                    ?: return@withLock SeriesScanOutcome()
                scanLocalFileSeriesMetadataLocked(
                    docId = doc.id,
                    epubFile = epubFile,
                    fallbackExisting = current,
                    expectedGen = expectedGen,
                    expectedTab = expectedTab,
                    expectedTabGen = expectedTabGen,
                    persistToDb = persistToDb,
                )
            }
        }
    }

    private suspend fun sniffRemoteBookSeriesMetadataInternal(
        doc: ReaderDocumentEntity,
        preloadedRawSourceUrl: String?,
        persistToDb: Boolean,
    ): SeriesScanOutcome {
        val expectedGen = currentDownloadGeneration()
        val expectedTab = doc.resolvedTabSlot
        val expectedTabGen = currentTabGeneration(expectedTab)
        return withContext(ioDispatcher) {
            if (!doc.isBook || !isGenerationValid(expectedGen, expectedTab, expectedTabGen)) {
                return@withContext SeriesScanOutcome()
            }
            acquireDocEpoch(doc.id).useLease { isEpochValid ->
                var earlyOutcome: SeriesScanOutcome? = null
                var hadExistingRow = false
                val current = mutexFor(doc.id).withLock {
                    currentCoroutineContext().ensureActive()
                    if (!isGenerationValid(expectedGen, expectedTab, expectedTabGen) || !isEpochValid()) {
                        earlyOutcome = SeriesScanOutcome()
                        return@withLock null
                    }
                    val liveRow = documentDao.getById(doc.id)
                    hadExistingRow = liveRow != null
                    val live = liveRow ?: doc
                    if (live.seriesMetadataScanned) {
                        earlyOutcome = SeriesScanOutcome(
                            metadata = EpubSeriesMetadata(live.seriesName, live.seriesIndex),
                        )
                        return@withLock null
                    }
                    if (hasValidLocalContent(live)) {
                        val localFile = live.localContentPath?.takeIf { it.isNotBlank() }?.let(::File)
                        if (localFile != null) {
                            earlyOutcome = scanLocalFileSeriesMetadataLocked(
                                docId = doc.id,
                                epubFile = localFile,
                                fallbackExisting = live,
                                expectedGen = expectedGen,
                                expectedTab = expectedTab,
                                expectedTabGen = expectedTabGen,
                                persistToDb = persistToDb,
                            )
                            return@withLock null
                        }
                    }
                    live
                }
                if (current == null) {
                    return@useLease earlyOutcome ?: SeriesScanOutcome()
                }

                // Perform remote URL refresh and Range OPF sniff outside mutexFor(doc.id)
                val resolvedBackend = resolveBackend(TabSlot.BOOKS, AccountId(current.accountId))
                val booksBackend = resolvedBackend?.booksBackend
                var candidateUrl = preloadedRawSourceUrl?.trim()?.takeIf { it.isNotEmpty() }
                val usedPreloaded = candidateUrl != null
                var permanentNoUrl = false
                if (candidateUrl == null) {
                    if (resolvedBackend == null || booksBackend == null) return@useLease SeriesScanOutcome()
                    when (
                        val refreshed = fetchBookDownloadUrlForSniff(
                            booksBackend = booksBackend,
                            account = resolvedBackend.account,
                            remoteId = current.remoteId,
                        )
                    ) {
                        is UrlFetchOutcome.Ok -> candidateUrl = refreshed.url
                        UrlFetchOutcome.PermanentNoUrl -> permanentNoUrl = true
                        UrlFetchOutcome.TransientFailure -> return@useLease SeriesScanOutcome()
                    }
                }
                if (permanentNoUrl) {
                    return@useLease mutexFor(doc.id).withLock {
                        val liveBeforeCommit = documentDao.getById(doc.id)
                        if (!isEpochValid() || (hadExistingRow && liveBeforeCommit == null)) {
                            return@withLock SeriesScanOutcome()
                        }
                        buildPreservedSeriesScannedOutcome(
                            docId = doc.id,
                            existing = liveBeforeCommit ?: current,
                            expectedGen = expectedGen,
                            expectedTab = expectedTab,
                            expectedTabGen = expectedTabGen,
                            persistToDb = persistToDb,
                        )
                    }
                }
                if (!isGenerationValid(expectedGen, expectedTab, expectedTabGen) || !isEpochValid()) {
                    return@useLease SeriesScanOutcome()
                }
                val initialUrl = candidateUrl ?: return@useLease SeriesScanOutcome()

                var outcome = remoteOpfSniffer.sniffSeriesMetadataOutcome(initialUrl)
                if (outcome is EpubRemoteOpfSniffer.SeriesSniffOutcome.PermanentNoMetadata &&
                    (outcome.statusCode == 400 || outcome.statusCode == 403) &&
                    usedPreloaded &&
                    booksBackend != null
                ) {
                    if (!isGenerationValid(expectedGen, expectedTab, expectedTabGen) || !isEpochValid()) {
                        return@useLease SeriesScanOutcome()
                    }
                    when (
                        val refreshed = fetchBookDownloadUrlForSniff(
                            booksBackend = booksBackend,
                            account = resolvedBackend.account,
                            remoteId = current.remoteId,
                        )
                    ) {
                        is UrlFetchOutcome.Ok -> {
                            if (!isGenerationValid(expectedGen, expectedTab, expectedTabGen) || !isEpochValid()) {
                                return@useLease SeriesScanOutcome()
                            }
                            outcome = remoteOpfSniffer.sniffSeriesMetadataOutcome(refreshed.url)
                        }
                        UrlFetchOutcome.PermanentNoUrl -> {
                            return@useLease mutexFor(doc.id).withLock {
                                val liveBeforeCommit = documentDao.getById(doc.id)
                                if (!isEpochValid() || (hadExistingRow && liveBeforeCommit == null)) {
                                    return@withLock SeriesScanOutcome()
                                }
                                buildPreservedSeriesScannedOutcome(
                                    docId = doc.id,
                                    existing = liveBeforeCommit ?: current,
                                    expectedGen = expectedGen,
                                    expectedTab = expectedTab,
                                    expectedTabGen = expectedTabGen,
                                    persistToDb = persistToDb,
                                )
                            }
                        }
                        UrlFetchOutcome.TransientFailure -> return@useLease SeriesScanOutcome()
                    }
                }

                when (val finalOutcome = outcome) {
                    is EpubRemoteOpfSniffer.SeriesSniffOutcome.Found -> {
                        mutexFor(doc.id).withLock {
                            val liveBeforeCommit = documentDao.getById(doc.id)
                            if (!isGenerationValid(expectedGen, expectedTab, expectedTabGen) ||
                                !isEpochValid() ||
                                (hadExistingRow && liveBeforeCommit == null)
                            ) {
                                return@withLock SeriesScanOutcome()
                            }
                            currentCoroutineContext().ensureActive()
                            val update = BookSeriesMetadataUpdate(
                                id = doc.id,
                                seriesName = finalOutcome.metadata.seriesName,
                                seriesIndex = finalOutcome.metadata.seriesIndex,
                                seriesMetadataScanned = true,
                            )
                            if (persistToDb) {
                                documentDao.updateBookSeriesMetadata(
                                    id = update.id,
                                    seriesName = update.seriesName,
                                    seriesIndex = update.seriesIndex,
                                    seriesMetadataScanned = update.seriesMetadataScanned,
                                )
                            }
                            SeriesScanOutcome(metadata = finalOutcome.metadata, pendingUpdate = update)
                        }
                    }
                    is EpubRemoteOpfSniffer.SeriesSniffOutcome.PermanentNoMetadata -> {
                        mutexFor(doc.id).withLock {
                            val liveBeforeCommit = documentDao.getById(doc.id)
                            if (!isEpochValid() || (hadExistingRow && liveBeforeCommit == null)) {
                                return@withLock SeriesScanOutcome()
                            }
                            buildPreservedSeriesScannedOutcome(
                                docId = doc.id,
                                existing = liveBeforeCommit ?: current,
                                expectedGen = expectedGen,
                                expectedTab = expectedTab,
                                expectedTabGen = expectedTabGen,
                                persistToDb = persistToDb,
                            )
                        }
                    }
                    is EpubRemoteOpfSniffer.SeriesSniffOutcome.TransientFailure -> {
                        val err = finalOutcome.error
                        if (err is BackendException.RateLimited) {
                            throw err
                        }
                        SeriesScanOutcome()
                    }
                }
            }
        }
    }

    suspend fun parseBookEpubForDisplay(
        ensured: ReaderDocumentEntity,
        contentFile: File,
        expectedGen: Long,
        expectedTab: TabSlot,
        expectedTabGen: Long,
    ): ParsedDocument {
        val callContext = currentCoroutineContext()
        callContext.ensureActive()
        val fileLength = contentFile.length()
        val lastModifiedMs = contentFile.lastModified()
        val preferredSuffix = artworkRepository.activePngSuffix()
        val cacheKey = EpubParseCacheKey(
            accountId = ensured.accountId,
            docId = ensured.id,
            fileLength = fileLength,
            lastModifiedMs = lastModifiedMs,
            preferredImageSuffix = preferredSuffix,
        )

        var cacheEpochAtStart: Long
        val cachedCandidate = synchronized(parsedBookCache) {
            cacheEpochAtStart = parsedBookCacheEpoch
            parsedBookCache[cacheKey]
        }
        val cachedResult = cachedCandidate?.takeIf { candidate ->
            val hasLocalImages = candidate.document.blocks.any {
                it is DocBlock.ImageBlock && !it.localPath.isNullOrBlank()
            }
            val missingAssetsDir = hasLocalImages &&
                !SafeKey.resolveChildDir(epubAssetsCacheDir, ensured.id).exists()
            val missingNeededCover = ensured.localCoverPath == null &&
                candidate.extractedCoverFile != null &&
                !candidate.extractedCoverFile.exists()
            if (missingAssetsDir || missingNeededCover) {
                synchronized(parsedBookCache) {
                    parsedBookCache.remove(cacheKey)
                }
                false
            } else {
                true
            }
        }

        val result = cachedResult ?: try {
            epubParser(
                ensured.id,
                contentFile,
                epubAssetsCacheDir,
                ensured.title,
                ensured.author.takeIf { it.isNotBlank() },
                preferredSuffix,
                { !callContext.isActive },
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

        if (cachedResult == null &&
            contentFile.exists() &&
            contentFile.length() == fileLength &&
            contentFile.lastModified() == lastModifiedMs
        ) {
            synchronized(parsedBookCache) {
                if (parsedBookCacheEpoch == cacheEpochAtStart &&
                    callContext.isActive &&
                    isGenerationValid(expectedGen, expectedTab, expectedTabGen)
                ) {
                    parsedBookCache[cacheKey] = result
                    var totalChars = parsedBookCache.values.sumOf {
                        it.document.totalChars.coerceAtLeast(1).toLong()
                    }
                    val iter = parsedBookCache.entries.iterator()
                    while (iter.hasNext() &&
                        parsedBookCache.size > 1 &&
                        (parsedBookCache.size > MAX_PARSED_BOOK_CACHE_ENTRIES ||
                            totalChars > maxParsedBookCacheChars)
                    ) {
                        val eldest = iter.next()
                        totalChars -= eldest.value.document.totalChars.coerceAtLeast(1).toLong()
                        iter.remove()
                    }
                }
            }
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
        return result.document
    }

    fun isReadableZip(file: File): Boolean {
        if (!file.exists() || !file.isFile || file.length() < 22L) return false
        return runCatching {
            ZipFile(file).use { zip ->
                zip.size() > 0
            }
        }.getOrDefault(false)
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
    } catch (e: BackendException.Unauthorized) {
        throw e
    } catch (e: BackendException.RateLimited) {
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

    private suspend fun buildPreservedSeriesScannedOutcome(
        docId: String,
        existing: ReaderDocumentEntity,
        expectedGen: Long,
        expectedTab: TabSlot,
        expectedTabGen: Long,
        persistToDb: Boolean,
    ): SeriesScanOutcome {
        if (!isGenerationValid(expectedGen, expectedTab, expectedTabGen)) return SeriesScanOutcome()
        currentCoroutineContext().ensureActive()
        val update = BookSeriesMetadataUpdate(
            id = docId,
            seriesName = existing.seriesName,
            seriesIndex = existing.seriesIndex,
            seriesMetadataScanned = true,
        )
        if (persistToDb) {
            documentDao.updateBookSeriesMetadata(
                id = update.id,
                seriesName = update.seriesName,
                seriesIndex = update.seriesIndex,
                seriesMetadataScanned = update.seriesMetadataScanned,
            )
        }
        return SeriesScanOutcome(metadata = null, pendingUpdate = update)
    }

    private suspend fun scanLocalFileSeriesMetadataLocked(
        docId: String,
        epubFile: File,
        fallbackExisting: ReaderDocumentEntity,
        expectedGen: Long,
        expectedTab: TabSlot,
        expectedTabGen: Long,
        persistToDb: Boolean,
    ): SeriesScanOutcome {
        if (!isGenerationValid(expectedGen, expectedTab, expectedTabGen)) return SeriesScanOutcome()
        val meta = EpubParser.extractSeriesMetadata(epubFile)
        if (meta != null) {
            if (!isGenerationValid(expectedGen, expectedTab, expectedTabGen)) return SeriesScanOutcome()
            currentCoroutineContext().ensureActive()
            val update = BookSeriesMetadataUpdate(
                id = docId,
                seriesName = meta.seriesName,
                seriesIndex = meta.seriesIndex,
                seriesMetadataScanned = true,
            )
            if (persistToDb) {
                documentDao.updateBookSeriesMetadata(
                    id = update.id,
                    seriesName = update.seriesName,
                    seriesIndex = update.seriesIndex,
                    seriesMetadataScanned = update.seriesMetadataScanned,
                )
            }
            return SeriesScanOutcome(metadata = meta, pendingUpdate = update)
        }
        val permanentArchiveNoMetadata = try {
            ZipFile(epubFile).use { true }
        } catch (_: ZipException) {
            true
        } catch (_: IOException) {
            false
        }
        if (permanentArchiveNoMetadata) {
            return buildPreservedSeriesScannedOutcome(
                docId = docId,
                existing = fallbackExisting,
                expectedGen = expectedGen,
                expectedTab = expectedTab,
                expectedTabGen = expectedTabGen,
                persistToDb = persistToDb,
            )
        }
        return SeriesScanOutcome()
    }

    companion object {
        private const val MAX_PARSED_BOOK_CACHE_ENTRIES = 2
        internal const val MAX_PARSED_BOOK_CACHE_CHARS = 1_500_000L
        private val PERMANENT_URL_FAILURE_CODES = setOf(400, 403, 404, 405, 410, 413, 414, 416, 451)
    }
}
