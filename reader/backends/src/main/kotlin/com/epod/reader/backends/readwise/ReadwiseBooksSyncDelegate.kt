package com.epod.reader.backends.readwise

import com.epod.reader.backends.common.IsoTimestamps
import com.epod.reader.backends.common.PlainTextSanitizer
import com.epod.reader.backends.model.AccountId
import com.epod.reader.backends.model.AccountRecord
import com.epod.reader.backends.model.BackendException
import com.epod.reader.backends.model.BackendSyncResult
import com.epod.reader.backends.model.BookSessionRecord
import com.epod.reader.backends.model.NormalizedBook
import com.epod.reader.backends.model.NormalizedBookShelf
import com.epod.reader.backends.model.TabSyncState
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CancellationException

internal class ReadwiseBooksSyncDelegate(
    private val apiClient: ReadwiseReaderApiClient,
    private val mcpClient: ReadwiseMcpClient,
    private val nowMs: () -> Long,
    private val ensureFavoriteTagBackfill: suspend (AccountRecord) -> Unit,
    private val isInitialOrForcedFullSweep: (TabSyncState?, Boolean) -> Boolean,
    private val isFullIntervalDue: (TabSyncState?, Long) -> Boolean,
    private val computeDeltaUpdatedAfter: (String?) -> String,
    private val fetchDeltaDocs: suspend (
        account: AccountRecord,
        syncCycleId: String?,
        updatedAfter: String,
        withRawSourceUrl: Boolean,
        onProgress: ((loaded: Int, total: Int) -> Unit)?,
    ) -> ReadwiseBackend.CachedDeltaSnapshot,
) {
    private val mcpBooksCacheByAccount = ConcurrentHashMap<AccountId, List<ReadwiseBook>>()

    suspend fun syncBooks(
        account: AccountRecord,
        syncState: TabSyncState?,
        forceFullSync: Boolean,
        syncCycleId: String? = null,
        sharedMinWatermark: String? = null,
        includeRawBookUrlsInDelta: Boolean = true,
        onProgress: ((loaded: Int, total: Int) -> Unit)? = null,
    ): BackendSyncResult<NormalizedBook> {
        ensureFavoriteTagBackfill(account)
        val syncStartedMs = nowMs()
        val watermarkIso = IsoTimestamps.formatEpochMs(syncStartedMs)
        val isFullSweep = isInitialOrForcedFullSweep(syncState, forceFullSync) ||
            isFullIntervalDue(syncState, syncStartedMs)

        if (isFullSweep) {
            return performAuthoritativeBooksSweep(
                account = account,
                watermarkIso = watermarkIso,
                previousWatermark = syncState?.lastSyncWatermark,
                onProgress = onProgress,
            )
        }

        val updatedAfter = computeDeltaUpdatedAfter(sharedMinWatermark ?: syncState?.lastSyncWatermark)
        val delta = fetchDeltaDocs(
            account,
            syncCycleId,
            updatedAfter,
            includeRawBookUrlsInDelta,
            onProgress,
        )
        val epubs = delta.docs.filter(::isEpubCandidate)
        if (epubs.isNotEmpty()) {
            return performAuthoritativeBooksSweep(
                account = account,
                watermarkIso = watermarkIso,
                previousWatermark = syncState?.lastSyncWatermark,
                onProgress = onProgress,
            )
        }
        return BackendSyncResult(
            items = emptyList(),
            isAuthoritativeBookSnapshot = false,
            isTruncatedBookSnapshot = delta.truncated,
            syncWatermarkIsoOrMs = if (delta.truncated) syncState?.lastSyncWatermark else watermarkIso,
        )
    }

    private suspend fun performAuthoritativeBooksSweep(
        account: AccountRecord,
        watermarkIso: String,
        previousWatermark: String?,
        onProgress: ((loaded: Int, total: Int) -> Unit)?,
    ): BackendSyncResult<NormalizedBook> {
        val epubBatch = apiClient.listDocumentsBatch(
            account = account,
            category = READWISE_CATEGORY_EPUB,
            withRawSourceUrl = true,
            maxPages = ReadwiseReaderApiClient.DEFAULT_MAX_LIST_PAGES,
            onProgress = onProgress,
        )
        val mcpBooks = fetchMcpBooksBestEffort(account = account, updatedAfter = null)
        if (mcpBooks != null) {
            mcpBooksCacheByAccount[account.id] = mcpBooks
        }
        val merged = reconcileEpubsWithMcpBooks(epubBatch.documents, mcpBooks)
        return BackendSyncResult(
            items = merged,
            isAuthoritativeBookSnapshot = true,
            isTruncatedBookSnapshot = epubBatch.truncated,
            includesAllRawBookUrls = true,
            syncWatermarkIsoOrMs = if (epubBatch.truncated) previousWatermark else watermarkIso,
        )
    }

    suspend fun fetchBookMetadata(
        account: AccountRecord,
        remoteDocId: String,
    ): NormalizedBook? {
        val doc = apiClient.fetchDocumentById(
            account = account,
            docId = remoteDocId,
            withHtmlContent = false,
            withRawSourceUrl = true,
        ) ?: return null
        return doc.toNormalizedBook(matchedBook = null)
    }

    suspend fun refreshBookDownloadUrl(
        account: AccountRecord,
        remoteDocId: String,
    ): String? {
        val doc = apiClient.fetchDocumentById(
            account = account,
            docId = remoteDocId,
            withHtmlContent = false,
            withRawSourceUrl = true,
        ) ?: throw BackendException.Deleted(
            remoteId = remoteDocId,
            message = "Book $remoteDocId no longer exists on Readwise",
        )
        return PlainTextSanitizer.sanitizeHttpUrl(doc.rawSourceUrl)
    }

    suspend fun preloadRawBookUrls(
        account: AccountRecord,
    ): Map<String, String> {
        val docs = apiClient.listAllDocuments(
            account = account,
            category = READWISE_CATEGORY_EPUB,
            withRawSourceUrl = true,
            maxPages = ReadwiseReaderApiClient.DEFAULT_MAX_LIST_PAGES,
        )
        val map = LinkedHashMap<String, String>(docs.size)
        for (doc in docs) {
            val cleanUrl = PlainTextSanitizer.sanitizeHttpUrl(doc.rawSourceUrl)
            if (doc.id.isNotBlank() && cleanUrl != null) {
                map[doc.id] = cleanUrl
            }
        }
        return map
    }

    suspend fun setBookStatus(
        account: AccountRecord,
        remoteDocId: String,
        remoteBookId: String?,
        title: String,
        author: String?,
        shelf: NormalizedBookShelf,
        targetProgress: Float?,
        finishedAtIso: String?,
    ): String? {
        val targetLocation = when (shelf) {
            NormalizedBookShelf.FINISHED -> READWISE_LOC_ARCHIVE
            NormalizedBookShelf.WANT_TO_READ,
            NormalizedBookShelf.CURRENTLY_READING,
            NormalizedBookShelf.DID_NOT_FINISH,
            -> READWISE_LOC_LATER
        }
        val resolvedProgress = when {
            shelf == NormalizedBookShelf.FINISHED -> 1f
            targetProgress != null && targetProgress.isFinite() -> targetProgress.coerceIn(0f, 1f)
            else -> null
        }
        apiClient.updateDocument(
            account = account,
            docId = remoteDocId,
            readingProgress = resolvedProgress,
            location = targetLocation,
        )
        val resolvedBookId = resolveOrCreateBookId(
            account = account,
            remoteDocId = remoteDocId,
            explicitBookId = remoteBookId,
            title = title,
            author = author,
        )
        val mcpShelf = shelf.toReadwiseShelf()
        mcpClient.updateBook(
            account = account,
            bookId = resolvedBookId,
            shelf = mcpShelf,
            pageCount = null,
            finishedReadingAt = if (shelf == NormalizedBookShelf.FINISHED) finishedAtIso else null,
        )
        return resolvedBookId
    }

    suspend fun recordReadingSession(
        account: AccountRecord,
        session: BookSessionRecord,
    ): String? {
        val resolvedBookId = resolveOrCreateBookId(
            account = account,
            remoteDocId = session.remoteDocId,
            explicitBookId = session.remoteBookId,
            title = session.title,
            author = session.author,
        )
        mcpClient.createSession(
            account = account,
            bookId = resolvedBookId,
            session = session,
        )
        return resolvedBookId
    }

    fun clearSessionCache(accountId: AccountId) {
        mcpClient.clearSession(accountId)
        mcpBooksCacheByAccount.remove(accountId)
    }

    private suspend fun fetchMcpBooksBestEffort(
        account: AccountRecord,
        updatedAfter: String?,
    ): List<ReadwiseBook>? =
        try {
            mcpClient.listBooks(account = account, updatedAfter = updatedAfter)
        } catch (err: CancellationException) {
            throw err
        } catch (err: BackendException.Unauthorized) {
            throw err
        } catch (_: Exception) {
            null
        }

    private suspend fun resolveOrCreateBookId(
        account: AccountRecord,
        remoteDocId: String,
        explicitBookId: String?,
        title: String,
        author: String?,
    ): String {
        if (!explicitBookId.isNullOrBlank()) return explicitBookId
        val books = mcpBooksCacheByAccount[account.id]
            ?: mcpClient.listBooks(account = account).also { mcpBooksCacheByAccount[account.id] = it }
        val matched = books.firstOrNull { it.readerDocId == remoteDocId }
            ?: books.firstOrNull { book ->
                titlesMatch(book.title, title) && authorsCompatible(book.author, author)
            }
        if (matched != null) return matched.id

        val created = mcpClient.createBook(
            account = account,
            title = title.trim().ifEmpty { "Untitled Book" },
            author = author?.trim()?.takeIf { it.isNotEmpty() },
        )
        mcpBooksCacheByAccount[account.id] = (mcpBooksCacheByAccount[account.id].orEmpty() + created)
        return created.id
    }

    private fun reconcileEpubsWithMcpBooks(
        epubs: List<ReaderApiDocument>,
        mcpBooks: List<ReadwiseBook>?,
    ): List<NormalizedBook> {
        val usedBookIds = HashSet<String>()
        val result = ArrayList<NormalizedBook>(epubs.size)
        for (epub in epubs) {
            if (!isEpubCandidate(epub)) continue
            val matched = mcpBooks?.let { matchReadwiseBook(epub, it, usedBookIds) }
            if (matched != null) {
                usedBookIds.add(matched.id)
            }
            result.add(epub.toNormalizedBook(matched))
        }
        return result
    }

    private fun matchReadwiseBook(
        epub: ReaderApiDocument,
        books: List<ReadwiseBook>,
        usedBookIds: Set<String>,
    ): ReadwiseBook? {
        val available = books.filter { it.id !in usedBookIds }
        if (available.isEmpty()) return null
        available.firstOrNull { it.readerDocId == epub.id }?.let { return it }
        val epubTitle = epub.title.orEmpty()
        val epubAuthor = epub.author.orEmpty()
        if (epubTitle.isNotBlank()) {
            available.firstOrNull { b ->
                titlesMatch(b.title, epubTitle) && authorsCompatible(b.author, epubAuthor)
            }?.let { return it }
        }
        return null
    }
}
