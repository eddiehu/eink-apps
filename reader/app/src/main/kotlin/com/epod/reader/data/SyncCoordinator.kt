package com.epod.reader.data

import com.epod.reader.api.BookSessionPayload
import com.epod.reader.api.BooksMcpApi
import com.epod.reader.api.ReaderApi
import com.epod.reader.api.ReaderApiDocument
import com.epod.reader.api.ReadwiseApiException
import com.epod.reader.api.ReadwiseBook
import com.epod.reader.api.ReadwiseJson
import com.epod.reader.api.ReadwiseTimestamps
import com.epod.reader.api.TokenStorage
import java.net.URI
import kotlin.math.roundToInt
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString

@Serializable
private data class ProgressMutationPayload(
    val readingProgress: Float,
)

@Serializable
private data class FinishBookMutationPayload(
    val readwiseBookId: String? = null,
    val title: String = "",
    val author: String = "",
    val pageCount: Int = 0,
)

class SyncCoordinator(
    private val authStore: TokenStorage,
    private val readerApi: ReaderApi,
    private val booksMcpApi: BooksMcpApi,
    private val documentDao: ReaderDocumentDao,
    private val outboxDao: OutboxDao,
    private val downloadManager: ContentDownloadManager,
    private val artworkRepository: MonochromeArtworkRepository,
    private val preferences: AppPreferences,
    private val networkMonitor: NetworkMonitor,
    private val sessionTracker: ReadingSessionTracker,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val nowMs: () -> Long = System::currentTimeMillis,
) {
    private val syncMutex = Mutex()
    private val outboxMutex = Mutex()

    private val _isSyncingFlow = MutableStateFlow(false)
    val isSyncingFlow: StateFlow<Boolean> = _isSyncingFlow.asStateFlow()

    private val _lastSyncErrorFlow = MutableStateFlow<String?>(null)
    val lastSyncErrorFlow: StateFlow<String?> = _lastSyncErrorFlow.asStateFlow()

    suspend fun syncAll(): Boolean = withContext(ioDispatcher) {
        if (!authStore.isLoggedIn || !networkMonitor.isOnline) {
            return@withContext false
        }

        syncMutex.withLock {
            _isSyncingFlow.value = true
            try {
                // 1. Flush pending local mutations in FIFO order first
                flushOutboxInternal()

                // 2. Fetch Reader documents across Later, Archive, and EPUB categories
                val laterDocs = readerApi.listAllDocuments(
                    location = DocumentLocations.LATER,
                    withHtmlContent = true,
                )
                val archiveDocs = readerApi.listAllDocuments(
                    location = DocumentLocations.ARCHIVE,
                    withHtmlContent = false,
                )
                val epubDocs = readerApi.listAllDocuments(
                    category = "epub",
                    withRawSourceUrl = true,
                )

                // 3. Fetch Readwise Books catalog via HTTP MCP (gracefully degrade if MCP fails)
                val mcpBooks: List<ReadwiseBook>? = runCatching {
                    booksMcpApi.listBooks()
                }.getOrNull()

                // 4. Reconcile into local Room entities
                val existingById = documentDao.getAll().associateBy { it.id }
                val remainingOutbox = outboxDao.getAllOrdered()
                val pendingMutationsByDoc = remainingOutbox.groupBy { it.docId }

                val preloadedHtmlById = HashMap<String, String>()
                val preloadedRawUrlById = HashMap<String, String>()

                val mergedRemoteArticles = LinkedHashMap<String, ReaderApiDocument>()
                for (doc in archiveDocs) {
                    if (isArticleCandidate(doc)) {
                        mergedRemoteArticles[doc.id] = doc.copy(location = DocumentLocations.ARCHIVE)
                    }
                }
                for (doc in laterDocs) {
                    if (isArticleCandidate(doc)) {
                        mergedRemoteArticles[doc.id] = doc.copy(location = DocumentLocations.LATER)
                        doc.htmlContent?.takeIf { it.isNotBlank() }?.let { preloadedHtmlById[doc.id] = it }
                    } else if (isEpubCandidate(doc)) {
                        doc.rawSourceUrl?.takeIf { it.isNotBlank() }?.let { preloadedRawUrlById[doc.id] = it }
                    }
                }

                val mergedRemoteEpubs = LinkedHashMap<String, ReaderApiDocument>()
                for (doc in epubDocs) {
                    if (doc.id.isNotBlank()) {
                        mergedRemoteEpubs[doc.id] = doc
                        doc.rawSourceUrl?.takeIf { it.isNotBlank() }?.let { preloadedRawUrlById[doc.id] = it }
                    }
                }
                for (doc in laterDocs) {
                    if (isEpubCandidate(doc) && doc.id !in mergedRemoteEpubs) {
                        mergedRemoteEpubs[doc.id] = doc
                    }
                }

                val upserts = ArrayList<ReaderDocumentEntity>(mergedRemoteArticles.size + mergedRemoteEpubs.size)
                val remoteIdsSeen = HashSet<String>()

                for (remoteDoc in mergedRemoteArticles.values) {
                    remoteIdsSeen.add(remoteDoc.id)
                    val local = existingById[remoteDoc.id]
                    val pending = pendingMutationsByDoc[remoteDoc.id].orEmpty()
                    upserts.add(reconcileArticleEntity(remoteDoc, local, pending))
                }

                val usedBookIds = HashSet<String>()
                for (remoteEpub in mergedRemoteEpubs.values) {
                    remoteIdsSeen.add(remoteEpub.id)
                    val local = existingById[remoteEpub.id]
                    val pending = pendingMutationsByDoc[remoteEpub.id].orEmpty()
                    val matchedBook = mcpBooks?.let { matchReadwiseBook(remoteEpub, local, it, usedBookIds) }
                    if (matchedBook != null) {
                        usedBookIds.add(matchedBook.id)
                    }
                    upserts.add(reconcileBookEntity(remoteEpub, matchedBook, local, pending))
                }

                // Prune local records deleted upstream (unless they have unsynced outbox mutations)
                val deletedIds = existingById.keys.filter { id ->
                    id !in remoteIdsSeen && pendingMutationsByDoc[id].isNullOrEmpty()
                }
                if (deletedIds.isNotEmpty()) {
                    for (deletedId in deletedIds) {
                        downloadManager.pruneDocumentContent(deletedId)
                    }
                    documentDao.deleteByIds(deletedIds)
                }

                if (upserts.isNotEmpty()) {
                    documentDao.upsertAll(upserts)
                }

                val syncCompletedMs = nowMs()
                preferences.setLastSyncEpochMs(syncCompletedMs)
                preferences.lastReaderSyncIso = ReadwiseTimestamps.formatIsoInstant(syncCompletedMs)
                _lastSyncErrorFlow.value = null

                // 5. Enforce immediate prune on archived/finished items & run Auto-Download policy
                for (entity in upserts) {
                    val isFinishedOrArchivedBook = entity.isBook &&
                        (entity.location == DocumentLocations.ARCHIVE || entity.shelf == "finished")
                    if (isFinishedOrArchivedBook && entity.isDownloaded) {
                        downloadManager.pruneDocumentContent(entity.id)
                    }
                }

                if (networkMonitor.canDownload(wifiOnly = preferences.wifiOnlyDownloadsFlow.value)) {
                    runAutoDownloads(
                        entities = upserts,
                        preloadedHtmlById = preloadedHtmlById,
                        preloadedRawUrlById = preloadedRawUrlById,
                    )
                }

                true
            } catch (err: Exception) {
                _lastSyncErrorFlow.value = err.message ?: "Sync failed"
                false
            } finally {
                _isSyncingFlow.value = false
            }
        }
    }

    suspend fun flushOutbox(): Boolean = withContext(ioDispatcher) {
        if (!authStore.isLoggedIn || !networkMonitor.isOnline) {
            return@withContext false
        }
        flushOutboxInternal()
    }

    private suspend fun flushOutboxInternal(): Boolean = outboxMutex.withLock {
        val rawQueue = outboxDao.getAllOrdered()
        if (rawQueue.isEmpty()) return@withLock true

        // Deduplicate superseded UPDATE_PROGRESS rows per docId before sending
        val latestProgressIdByDoc = HashMap<String, Long>()
        val docsWithTerminalStatusChange = HashSet<String>()
        for (item in rawQueue) {
            when (item.mutationType) {
                MutationTypes.UPDATE_PROGRESS -> latestProgressIdByDoc[item.docId] = item.id
                MutationTypes.ARCHIVE_ARTICLE, MutationTypes.FINISH_BOOK -> {
                    docsWithTerminalStatusChange.add(item.docId)
                }
            }
        }

        val supersededIds = ArrayList<Long>()
        val activeQueue = ArrayList<OutboxMutationEntity>(rawQueue.size)
        for (item in rawQueue) {
            if (item.mutationType == MutationTypes.UPDATE_PROGRESS) {
                val supersededByNewerProgress = latestProgressIdByDoc[item.docId] != item.id
                val supersededByArchiveOrFinish = item.docId in docsWithTerminalStatusChange
                if (supersededByNewerProgress || supersededByArchiveOrFinish) {
                    supersededIds.add(item.id)
                    continue
                }
            }
            activeQueue.add(item)
        }
        if (supersededIds.isNotEmpty()) {
            outboxDao.deleteByIds(supersededIds)
        }

        var cachedMcpBooks: List<ReadwiseBook>? = null
        suspend fun getOrLoadMcpBooks(): List<ReadwiseBook> {
            cachedMcpBooks?.let { return it }
            val loaded = runCatching { booksMcpApi.listBooks() }.getOrDefault(emptyList())
            cachedMcpBooks = loaded
            return loaded
        }

        var allSucceeded = true
        for (item in activeQueue) {
            try {
                when (item.mutationType) {
                    MutationTypes.UPDATE_PROGRESS -> {
                        val payload = ReadwiseJson.decodeFromString(
                            ProgressMutationPayload.serializer(),
                            item.payloadJson,
                        )
                        readerApi.updateDocument(
                            docId = item.docId,
                            readingProgress = payload.readingProgress.coerceIn(0f, 1f),
                        )
                    }

                    MutationTypes.ARCHIVE_ARTICLE -> {
                        readerApi.updateDocument(
                            docId = item.docId,
                            readingProgress = 1f,
                            location = DocumentLocations.ARCHIVE,
                        )
                    }

                    MutationTypes.MOVE_TO_LATER -> {
                        readerApi.updateDocument(
                            docId = item.docId,
                            location = DocumentLocations.LATER,
                        )
                    }

                    MutationTypes.FINISH_BOOK -> {
                        readerApi.updateDocument(
                            docId = item.docId,
                            readingProgress = 1f,
                            location = DocumentLocations.ARCHIVE,
                        )
                        val payload = runCatching {
                            ReadwiseJson.decodeFromString(
                                FinishBookMutationPayload.serializer(),
                                item.payloadJson,
                            )
                        }.getOrDefault(FinishBookMutationPayload())
                        val localDoc = documentDao.getById(item.docId)
                        val resolvedBookId = resolveOrCreateReadwiseBookId(
                            docId = item.docId,
                            explicitBookId = payload.readwiseBookId ?: localDoc?.readwiseBookId,
                            title = payload.title.ifBlank { localDoc?.title.orEmpty() },
                            author = payload.author.ifBlank { localDoc?.author.orEmpty() },
                            mcpBooksLoader = ::getOrLoadMcpBooks,
                        )
                        if (!resolvedBookId.isNullOrBlank()) {
                            booksMcpApi.updateBook(
                                bookId = resolvedBookId,
                                shelf = "finished",
                                pageCount = payload.pageCount.takeIf { it > 0 } ?: localDoc?.pageCount?.takeIf { it > 0 },
                            )
                        }
                    }

                    MutationTypes.CREATE_BOOK_SESSION -> {
                        val session = ReadwiseJson.decodeFromString(
                            CompletedBookSession.serializer(),
                            item.payloadJson,
                        )
                        val localDoc = documentDao.getById(session.docId)
                        val resolvedBookId = resolveOrCreateReadwiseBookId(
                            docId = session.docId,
                            explicitBookId = session.readwiseBookId ?: localDoc?.readwiseBookId,
                            title = localDoc?.title ?: "Untitled Book",
                            author = localDoc?.author,
                            mcpBooksLoader = ::getOrLoadMcpBooks,
                        ) ?: throw IllegalStateException("Could not resolve Readwise Book ID for ${session.docId}")

                        val totalPages = session.pageCount?.takeIf { it > 0 }
                            ?: localDoc?.pageCount?.takeIf { it > 0 }
                        val startPage = totalPages?.let {
                            (session.startProgress.coerceIn(0f, 1f) * it).roundToInt().coerceIn(0, it)
                        }
                        val endPage = totalPages?.let {
                            (session.endProgress.coerceIn(0f, 1f) * it).roundToInt().coerceIn(0, it)
                        }

                        booksMcpApi.createSession(
                            BookSessionPayload(
                                bookId = resolvedBookId,
                                startTimeIso = session.startTimeIso,
                                endTimeIso = session.endTimeIso,
                                durationSeconds = session.durationSeconds,
                                startProgress = session.startProgress,
                                endProgress = session.endProgress,
                                startPage = startPage,
                                endPage = endPage,
                                pageCount = totalPages,
                                postToFeed = preferences.postSessionsToFeedFlow.value,
                            ),
                        )
                    }
                }
                outboxDao.deleteByIds(listOf(item.id))
            } catch (err: Exception) {
                val isPermanentHttpError = (err as? ReadwiseApiException)?.statusCode in PERMANENT_HTTP_CODES
                if (isPermanentHttpError || item.attemptCount + 1 >= MAX_OUTBOX_ATTEMPTS) {
                    outboxDao.deleteByIds(listOf(item.id))
                } else {
                    outboxDao.incrementAttemptCount(item.id)
                    allSucceeded = false
                }
            }
        }
        allSucceeded
    }

    private suspend fun resolveOrCreateReadwiseBookId(
        docId: String,
        explicitBookId: String?,
        title: String,
        author: String?,
        mcpBooksLoader: suspend () -> List<ReadwiseBook>,
    ): String? {
        if (!explicitBookId.isNullOrBlank()) return explicitBookId

        val books = mcpBooksLoader()
        val matched = books.firstOrNull { it.readerDocId == docId }
            ?: books.firstOrNull { book ->
                titlesMatch(book.title, title) && authorsCompatible(book.author, author)
            }
        val resolvedId = matched?.id ?: runCatching {
            val cleanTitle = title.trim().ifEmpty { "Untitled Book" }
            booksMcpApi.createBook(
                title = cleanTitle,
                author = author?.takeIf { it.isNotBlank() },
            ).id
        }.getOrNull()

        if (!resolvedId.isNullOrBlank()) {
            documentDao.getById(docId)?.let { existing ->
                documentDao.upsert(existing.copy(readwiseBookId = resolvedId))
            }
            if (sessionTracker.activeDocId == docId) {
                sessionTracker.updateBookMetadata(resolvedId, null)
            }
        }
        return resolvedId
    }

    suspend fun recordReadingProgress(
        docId: String,
        progress: Float,
        enqueueSync: Boolean = true,
    ) = withContext(ioDispatcher) {
        val clamped = progress.takeIf { it.isFinite() }?.coerceIn(0f, 1f) ?: return@withContext
        val existing = documentDao.getById(docId) ?: return@withContext
        val now = nowMs()
        val newSortTs = maxOf(now, existing.addedAtMs)
        documentDao.updateLocalProgress(
            id = docId,
            readingProgress = clamped,
            lastReadAtMs = now,
            sortTimestampMs = newSortTs,
        )

        if (enqueueSync) {
            outboxDao.deleteByDocAndTypes(docId, listOf(MutationTypes.UPDATE_PROGRESS))
            outboxDao.insert(
                OutboxMutationEntity(
                    docId = docId,
                    mutationType = MutationTypes.UPDATE_PROGRESS,
                    payloadJson = ReadwiseJson.encodeToString(ProgressMutationPayload(clamped)),
                    createdAtMs = now,
                ),
            )
        }
    }

    suspend fun recordCompletedSession(session: CompletedBookSession) = withContext(ioDispatcher) {
        outboxDao.insert(
            OutboxMutationEntity(
                docId = session.docId,
                mutationType = MutationTypes.CREATE_BOOK_SESSION,
                payloadJson = ReadwiseJson.encodeToString(CompletedBookSession.serializer(), session),
                createdAtMs = nowMs(),
            ),
        )
        if (networkMonitor.isOnline && authStore.isLoggedIn) {
            runCatching { flushOutboxInternal() }
        }
    }

    suspend fun archiveArticle(docId: String) = withContext(ioDispatcher) {
        val existing = documentDao.getById(docId) ?: return@withContext
        val now = nowMs()
        downloadManager.pruneDocumentContent(docId)
        documentDao.upsert(
            existing.copy(
                location = DocumentLocations.ARCHIVE,
                readingProgress = 1f,
                isDownloaded = false,
                localContentPath = null,
                lastReadAtMs = now,
                sortTimestampMs = maxOf(now, existing.addedAtMs),
            ),
        )
        outboxDao.deleteByDocAndTypes(
            docId = docId,
            types = listOf(MutationTypes.UPDATE_PROGRESS, MutationTypes.MOVE_TO_LATER),
        )
        outboxDao.insert(
            OutboxMutationEntity(
                docId = docId,
                mutationType = MutationTypes.ARCHIVE_ARTICLE,
                payloadJson = "{}",
                createdAtMs = now,
            ),
        )
        if (networkMonitor.isOnline && authStore.isLoggedIn) {
            runCatching { flushOutboxInternal() }
        }
    }

    suspend fun moveArticleToLater(docId: String) = withContext(ioDispatcher) {
        val existing = documentDao.getById(docId) ?: return@withContext
        val now = nowMs()
        val updated = existing.copy(
            location = DocumentLocations.LATER,
            sortTimestampMs = maxOf(now, existing.addedAtMs),
        )
        documentDao.upsert(updated)
        outboxDao.deleteByDocAndTypes(
            docId = docId,
            types = listOf(MutationTypes.ARCHIVE_ARTICLE),
        )
        outboxDao.insert(
            OutboxMutationEntity(
                docId = docId,
                mutationType = MutationTypes.MOVE_TO_LATER,
                payloadJson = "{}",
                createdAtMs = now,
            ),
        )
        if (networkMonitor.canDownload(wifiOnly = preferences.wifiOnlyDownloadsFlow.value)) {
            runCatching { downloadManager.downloadArticle(updated) }
        }
        if (networkMonitor.isOnline && authStore.isLoggedIn) {
            runCatching { flushOutboxInternal() }
        }
    }

    suspend fun markBookFinished(docId: String) = withContext(ioDispatcher) {
        if (sessionTracker.activeDocId == docId) {
            val closedSession = sessionTracker.closeSession()
            if (closedSession != null) {
                outboxDao.insert(
                    OutboxMutationEntity(
                        docId = closedSession.docId,
                        mutationType = MutationTypes.CREATE_BOOK_SESSION,
                        payloadJson = ReadwiseJson.encodeToString(CompletedBookSession.serializer(), closedSession),
                        createdAtMs = nowMs(),
                    ),
                )
            }
        }

        val existing = documentDao.getById(docId) ?: return@withContext
        val now = nowMs()
        downloadManager.pruneDocumentContent(docId)
        documentDao.upsert(
            existing.copy(
                location = DocumentLocations.ARCHIVE,
                shelf = "finished",
                readingProgress = 1f,
                isDownloaded = false,
                localContentPath = null,
                lastReadAtMs = now,
                sortTimestampMs = maxOf(now, existing.addedAtMs),
            ),
        )
        outboxDao.deleteByDocAndTypes(
            docId = docId,
            types = listOf(MutationTypes.UPDATE_PROGRESS),
        )
        val payload = FinishBookMutationPayload(
            readwiseBookId = existing.readwiseBookId,
            title = existing.title,
            author = existing.author,
            pageCount = existing.pageCount,
        )
        outboxDao.insert(
            OutboxMutationEntity(
                docId = docId,
                mutationType = MutationTypes.FINISH_BOOK,
                payloadJson = ReadwiseJson.encodeToString(FinishBookMutationPayload.serializer(), payload),
                createdAtMs = now,
            ),
        )
        if (networkMonitor.isOnline && authStore.isLoggedIn) {
            runCatching { flushOutboxInternal() }
        }
    }

    suspend fun downloadDocumentNow(docId: String): ReaderDocumentEntity? = withContext(ioDispatcher) {
        val doc = documentDao.getById(docId) ?: return@withContext null
        if (downloadManager.hasValidLocalContent(doc)) return@withContext doc
        downloadManager.downloadDocument(doc)
    }

    suspend fun clearUnpinnedCache() = withContext(ioDispatcher) {
        val allDocs = documentDao.getAll()
        val pinnedIds = allDocs.filter { doc ->
            when (doc.kind) {
                DocumentKinds.ARTICLE -> doc.location == DocumentLocations.LATER
                DocumentKinds.BOOK -> doc.location != DocumentLocations.ARCHIVE &&
                    doc.shelf != "finished" &&
                    (doc.readingProgress > 0f || doc.shelf == "currently_reading")
                else -> false
            }
        }.mapTo(HashSet()) { it.id }
        downloadManager.clearUnpinnedCache(pinnedIds)
    }

    suspend fun signOutAndClearLocalData() = withContext(ioDispatcher) {
        sessionTracker.closeSession()
        authStore.clear()
        preferences.resetSyncState()
        outboxDao.clearAll()
        documentDao.clearAll()
        downloadManager.clearAllLocalFiles()
        _lastSyncErrorFlow.value = null
    }

    private suspend fun runAutoDownloads(
        entities: List<ReaderDocumentEntity>,
        preloadedHtmlById: Map<String, String>,
        preloadedRawUrlById: Map<String, String>,
    ) {
        for (entity in entities) {
            if (!networkMonitor.canDownload(wifiOnly = preferences.wifiOnlyDownloadsFlow.value)) {
                break
            }
            when (entity.kind) {
                DocumentKinds.ARTICLE -> {
                    if (entity.location == DocumentLocations.LATER && !downloadManager.hasValidLocalContent(entity)) {
                        runCatching {
                            downloadManager.downloadArticle(
                                doc = entity,
                                preloadedHtml = preloadedHtmlById[entity.id],
                            )
                        }
                    }
                }

                DocumentKinds.BOOK -> {
                    val isActiveBook = entity.location != DocumentLocations.ARCHIVE && entity.shelf != "finished"
                    if (!isActiveBook) continue

                    // Pre-fetch monochrome cover art for active Books shelf (both started & unstarted)
                    if (entity.localCoverPath == null && !entity.coverUrl.isNullOrBlank()) {
                        runCatching {
                            val coverFile = artworkRepository.getOrFetchCoverFile(
                                cacheKey = entity.id,
                                remoteUrl = entity.coverUrl,
                            )
                            if (coverFile != null) {
                                documentDao.updateLocalCoverPath(entity.id, coverFile.absolutePath)
                            }
                        }
                    }

                    // Auto-download EPUB binary ONLY for started books (progress > 0 or shelf == currently_reading)
                    val isStartedBook = entity.readingProgress > 0f || entity.shelf == "currently_reading"
                    if (isStartedBook && !downloadManager.hasValidLocalContent(entity)) {
                        runCatching {
                            downloadManager.downloadBookEpub(
                                doc = entity,
                                preloadedRawSourceUrl = preloadedRawUrlById[entity.id],
                            )
                        }
                    }
                }
            }
        }
    }

    private fun reconcileArticleEntity(
        remote: ReaderApiDocument,
        local: ReaderDocumentEntity?,
        pending: List<OutboxMutationEntity>,
    ): ReaderDocumentEntity {
        val pendingTypes = pending.mapTo(HashSet()) { it.mutationType }
        val location = when {
            MutationTypes.ARCHIVE_ARTICLE in pendingTypes -> DocumentLocations.ARCHIVE
            MutationTypes.MOVE_TO_LATER in pendingTypes -> DocumentLocations.LATER
            remote.location == DocumentLocations.ARCHIVE -> DocumentLocations.ARCHIVE
            else -> DocumentLocations.LATER
        }

        val remoteUpdatedMs = ReadwiseTimestamps.parseEpochMs(remote.updatedAt)
        val hasPendingProgress = MutationTypes.UPDATE_PROGRESS in pendingTypes ||
            MutationTypes.ARCHIVE_ARTICLE in pendingTypes

        val resolvedProgress = when {
            MutationTypes.ARCHIVE_ARTICLE in pendingTypes -> 1f
            hasPendingProgress && local != null -> local.readingProgress
            local == null || remoteUpdatedAtBeatsLocal(remoteUpdatedMs, local.remoteUpdatedAtMs) -> {
                remote.readingProgress.coerceIn(0f, 1f)
            }
            else -> local.readingProgress
        }

        val addedMs = ReadwiseTimestamps.parseEpochMs(remote.savedAt ?: remote.createdAt)
            .takeIf { it > 0L }
            ?: local?.addedAtMs?.takeIf { it > 0L }
            ?: nowMs()

        val lastMovedMs = ReadwiseTimestamps.parseEpochMs(remote.lastMovedAt)
        val lastReadMs = maxOf(
            local?.lastReadAtMs ?: 0L,
            if (resolvedProgress > 0f) lastMovedMs else 0L,
        )
        val sortTs = maxOf(lastReadMs, addedMs)

        val localContentStillValid = local != null &&
            location == DocumentLocations.LATER &&
            downloadManager.hasValidLocalContent(local)

        return ReaderDocumentEntity(
            id = remote.id,
            kind = DocumentKinds.ARTICLE,
            location = location,
            readwiseBookId = null,
            shelf = null,
            title = remote.title?.trim()?.takeIf { it.isNotEmpty() } ?: local?.title ?: "Untitled Article",
            author = remote.author?.trim().orEmpty(),
            sourceName = extractSourceName(remote),
            wordCount = remote.wordCount ?: local?.wordCount ?: 0,
            readingMinutes = remote.estimatedReadingMinutes().takeIf { it > 0 } ?: local?.readingMinutes ?: 1,
            pageCount = 0,
            coverUrl = remote.imageUrl?.takeIf { it.isNotBlank() },
            localCoverPath = local?.localCoverPath,
            localContentPath = if (localContentStillValid) local?.localContentPath else if (local != null && downloadManager.hasValidLocalContent(local)) local.localContentPath else null,
            isDownloaded = local != null && downloadManager.hasValidLocalContent(local),
            readingProgress = resolvedProgress,
            lastReadAtMs = lastReadMs,
            remoteUpdatedAtMs = maxOf(remoteUpdatedMs, local?.remoteUpdatedAtMs ?: 0L),
            addedAtMs = addedMs,
            sortTimestampMs = sortTs,
        )
    }

    private fun reconcileBookEntity(
        remote: ReaderApiDocument,
        matchedBook: ReadwiseBook?,
        local: ReaderDocumentEntity?,
        pending: List<OutboxMutationEntity>,
    ): ReaderDocumentEntity {
        val pendingTypes = pending.mapTo(HashSet()) { it.mutationType }
        val isPendingFinish = MutationTypes.FINISH_BOOK in pendingTypes ||
            MutationTypes.ARCHIVE_ARTICLE in pendingTypes

        val normalizedBookShelf = when {
            isPendingFinish -> "finished"
            matchedBook != null -> when {
                matchedBook.isFinished -> "finished"
                matchedBook.isCurrentlyReading -> "currently_reading"
                else -> matchedBook.normalizedShelf
            }
            else -> local?.shelf
        }

        val location = when {
            isPendingFinish -> DocumentLocations.ARCHIVE
            remote.location == DocumentLocations.ARCHIVE -> DocumentLocations.ARCHIVE
            else -> DocumentLocations.LATER
        }

        val remoteUpdatedMs = maxOf(
            ReadwiseTimestamps.parseEpochMs(remote.updatedAt),
            ReadwiseTimestamps.parseEpochMs(matchedBook?.updatedAt),
        )
        val hasPendingProgress = MutationTypes.UPDATE_PROGRESS in pendingTypes || isPendingFinish

        val resolvedProgress = when {
            isPendingFinish -> 1f
            hasPendingProgress && local != null -> local.readingProgress
            local == null || remoteUpdatedAtBeatsLocal(remoteUpdatedMs, local.remoteUpdatedAtMs) -> {
                remote.readingProgress.coerceIn(0f, 1f)
            }
            else -> local.readingProgress
        }

        val addedMs = ReadwiseTimestamps.parseEpochMs(remote.savedAt ?: remote.createdAt)
            .takeIf { it > 0L }
            ?: local?.addedAtMs?.takeIf { it > 0L }
            ?: nowMs()

        val remoteActivityMs = if (resolvedProgress > 0f || normalizedBookShelf == "currently_reading") {
            maxOf(
                ReadwiseTimestamps.parseEpochMs(remote.lastMovedAt),
                ReadwiseTimestamps.parseEpochMs(matchedBook?.updatedAt),
                ReadwiseTimestamps.parseEpochMs(remote.updatedAt),
            )
        } else {
            0L
        }
        val lastReadMs = maxOf(local?.lastReadAtMs ?: 0L, remoteActivityMs)
        val sortTs = maxOf(lastReadMs, addedMs)

        val coverUrl = matchedBook?.coverUrl?.takeIf { it.isNotBlank() }
            ?: remote.imageUrl?.takeIf { it.isNotBlank() }
            ?: local?.coverUrl
        val validLocalContent = local != null &&
            location != DocumentLocations.ARCHIVE &&
            normalizedBookShelf != "finished" &&
            downloadManager.hasValidLocalContent(local)

        return ReaderDocumentEntity(
            id = remote.id,
            kind = DocumentKinds.BOOK,
            location = location,
            readwiseBookId = matchedBook?.id ?: local?.readwiseBookId,
            shelf = normalizedBookShelf,
            title = remote.title?.trim()?.takeIf { it.isNotEmpty() }
                ?: matchedBook?.title?.trim()?.takeIf { it.isNotEmpty() }
                ?: local?.title
                ?: "Untitled Book",
            author = remote.author?.trim()?.takeIf { it.isNotEmpty() }
                ?: matchedBook?.author?.trim()?.takeIf { it.isNotEmpty() }
                ?: local?.author.orEmpty(),
            sourceName = "Book",
            wordCount = remote.wordCount ?: local?.wordCount ?: 0,
            readingMinutes = remote.estimatedReadingMinutes(),
            pageCount = matchedBook?.pageCount?.takeIf { it > 0 } ?: local?.pageCount ?: 0,
            coverUrl = coverUrl,
            localCoverPath = local?.localCoverPath,
            localContentPath = if (validLocalContent) local?.localContentPath else null,
            isDownloaded = validLocalContent,
            readingProgress = resolvedProgress,
            lastReadAtMs = lastReadMs,
            remoteUpdatedAtMs = maxOf(remoteUpdatedMs, local?.remoteUpdatedAtMs ?: 0L),
            addedAtMs = addedMs,
            sortTimestampMs = sortTs,
        )
    }

    private fun remoteUpdatedAtBeatsLocal(remoteMs: Long, localRemoteMs: Long): Boolean {
        if (localRemoteMs <= 0L) return true
        return remoteMs > localRemoteMs
    }

    private fun isEpubCandidate(doc: ReaderApiDocument): Boolean =
        doc.id.isNotBlank() && doc.category?.equals("epub", ignoreCase = true) == true

    private fun isArticleCandidate(doc: ReaderApiDocument): Boolean {
        if (doc.id.isBlank()) return false
        val cat = doc.category?.trim()?.lowercase()
        if (cat == "epub" || cat == "highlight" || cat == "note") return false
        return true
    }

    private fun matchReadwiseBook(
        epub: ReaderApiDocument,
        local: ReaderDocumentEntity?,
        books: List<ReadwiseBook>,
        usedBookIds: Set<String>,
    ): ReadwiseBook? {
        val available = books.filter { it.id !in usedBookIds }
        if (available.isEmpty()) return null

        // 1. Direct readerDocId link or previously linked readwiseBookId
        available.firstOrNull { it.readerDocId == epub.id }?.let { return it }
        if (!local?.readwiseBookId.isNullOrBlank()) {
            available.firstOrNull { it.id == local?.readwiseBookId }?.let { return it }
        }

        // 2. Normalized Title + Author match
        val epubTitle = epub.title.orEmpty()
        val epubAuthor = epub.author.orEmpty()
        if (epubTitle.isNotBlank()) {
            available.firstOrNull { b ->
                titlesMatch(b.title, epubTitle) && authorsCompatible(b.author, epubAuthor)
            }?.let { return it }
        }

        return null
    }

    private fun extractSourceName(doc: ReaderApiDocument): String {
        doc.siteName?.trim()?.takeIf { it.isNotEmpty() }?.let { return it }
        val candidateUrl = doc.sourceUrl?.takeIf { it.isNotBlank() } ?: doc.url
        val host = runCatching { URI(candidateUrl).host }.getOrNull()
            ?.removePrefix("www.")
            ?.trim()
        if (!host.isNullOrEmpty() && !host.contains("readwise.io")) {
            return host
        }
        doc.author?.trim()?.takeIf { it.isNotEmpty() }?.let { return it }
        return "Article"
    }

    private fun normalizeCompareKey(raw: String?): String {
        if (raw.isNullOrBlank()) return ""
        return raw.lowercase()
            .substringBefore(':')
            .substringBefore(" - ")
            .replace(NON_ALNUM_REGEX, " ")
            .trim()
            .replace(MULTI_SPACE_REGEX, " ")
    }

    private fun titlesMatch(a: String?, b: String?): Boolean {
        val na = normalizeCompareKey(a)
        val nb = normalizeCompareKey(b)
        if (na.isEmpty() || nb.isEmpty()) return false
        return na == nb
    }

    private fun authorsCompatible(a: String?, b: String?): Boolean {
        val na = normalizeCompareKey(a)
        val nb = normalizeCompareKey(b)
        if (na.isEmpty() || nb.isEmpty()) return true
        return na == nb || na.contains(nb) || nb.contains(na)
    }

    companion object {
        private const val MAX_OUTBOX_ATTEMPTS = 10
        private val PERMANENT_HTTP_CODES = setOf(400, 404, 410, 422)
        private val NON_ALNUM_REGEX = Regex("[^a-z0-9]+")
        private val MULTI_SPACE_REGEX = Regex("\\s+")
    }
}
