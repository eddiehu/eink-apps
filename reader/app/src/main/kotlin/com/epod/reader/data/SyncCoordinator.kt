package com.epod.reader.data

import com.epod.reader.api.BookSessionPayload
import com.epod.reader.api.BooksMcpApi
import com.epod.reader.api.ReaderApi
import com.epod.reader.api.ReaderApiDocument
import com.epod.reader.api.ReaderBulkUpdateItem
import com.epod.reader.api.ReadwiseApiException
import com.epod.reader.api.ReadwiseBook
import com.epod.reader.api.ReadwiseJson
import com.epod.reader.api.ReadwiseMcpException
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

data class SyncProgress(
    val active: Boolean = false,
    val isInitialSync: Boolean = false,
    val message: String = "",
    val completed: Int = 0,
    val total: Int = 0,
) {
    val fraction: Float?
        get() = if (total > 0) {
            (completed.toFloat() / total.toFloat()).coerceIn(0f, 1f)
        } else {
            null
        }
}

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
    private val onSignOutCallback: (() -> Unit)? = null,
) {
    private val syncMutex = Mutex()
    private val outboxMutex = Mutex()

    private val _isSyncingFlow = MutableStateFlow(false)
    val isSyncingFlow: StateFlow<Boolean> = _isSyncingFlow.asStateFlow()

    private val _syncProgressFlow = MutableStateFlow(SyncProgress())
    val syncProgressFlow: StateFlow<SyncProgress> = _syncProgressFlow.asStateFlow()

    private val _lastSyncErrorFlow = MutableStateFlow<String?>(null)
    val lastSyncErrorFlow: StateFlow<String?> = _lastSyncErrorFlow.asStateFlow()

    suspend fun syncAll(forceFullSync: Boolean = false): Boolean = withContext(ioDispatcher) {
        if (!authStore.isLoggedIn || !networkMonitor.isOnline) {
            return@withContext false
        }

        syncMutex.withLock {
            if (!authStore.isLoggedIn || !networkMonitor.isOnline) {
                return@withLock false
            }
            _isSyncingFlow.value = true
            try {
                val preFetchLocalDocs = documentDao.getAll()
                val isInitialBootstrap = preFetchLocalDocs.isEmpty()
                _syncProgressFlow.value = SyncProgress(
                    active = true,
                    isInitialSync = isInitialBootstrap,
                    message = "Syncing with Readwise…",
                )

                // 1. Flush pending local mutations in FIFO order first
                val preSyncOutbox = flushOutboxInternal()
                if (!authStore.isLoggedIn) {
                    return@withLock false
                }

                val syncStartedMs = nowMs()
                val feedCutoffMs = (syncStartedMs - FEED_SYNC_WINDOW_MS).coerceAtLeast(0L)
                val lastSyncIso = preferences.lastReaderSyncIso
                val lastSyncMs = ReadwiseTimestamps.parseEpochMs(lastSyncIso)
                val lastFullSyncMs = preferences.lastFullSyncEpochMs
                val isFullSync = forceFullSync ||
                    lastSyncIso == null ||
                    lastSyncMs <= 0L ||
                    isInitialBootstrap ||
                    lastFullSyncMs <= 0L ||
                    (syncStartedMs - lastFullSyncMs >= FULL_SYNC_INTERVAL_MS)

                val canAutoDownload = networkMonitor.canDownload(
                    wifiOnly = preferences.wifiOnlyDownloadsFlow.value,
                )

                val preloadedHtmlById = HashMap<String, String>()
                val preloadedRawUrlById = HashMap<String, String>()
                val mergedRemoteArticles = LinkedHashMap<String, ReaderApiDocument>()
                val mergedRemoteEpubs = LinkedHashMap<String, ReaderApiDocument>()
                val movedOutArticleIds = HashSet<String>()
                val mcpBooks: List<ReadwiseBook>?

                if (isFullSync) {
                    val localLaterDocs = preFetchLocalDocs.filter {
                        it.isArticle && it.location == DocumentLocations.LATER
                    }
                    val needLaterHtmlInList = canAutoDownload && (
                        localLaterDocs.isEmpty() ||
                            localLaterDocs.any { !downloadManager.hasValidLocalContent(it) }
                        )

                    // 2a. Full catalog sweep across Feed (90-day metadata-only), Later, EPUBs/Books, and Archive
                    _syncProgressFlow.value = SyncProgress(
                        active = true,
                        isInitialSync = isInitialBootstrap,
                        message = "Syncing Feed…",
                    )
                    val feedDocs = readerApi.listAllDocuments(
                        location = DocumentLocations.FEED,
                        updatedAfter = ReadwiseTimestamps.formatIso(feedCutoffMs),
                        withHtmlContent = false,
                        onProgress = { loaded, total ->
                            _syncProgressFlow.value = SyncProgress(
                                active = true,
                                isInitialSync = isInitialBootstrap,
                                message = "Syncing Feed…",
                                completed = loaded,
                                total = total,
                            )
                        },
                    )

                    _syncProgressFlow.value = SyncProgress(
                        active = true,
                        isInitialSync = isInitialBootstrap,
                        message = "Syncing Later articles…",
                    )
                    val laterDocs = readerApi.listAllDocuments(
                        location = DocumentLocations.LATER,
                        withHtmlContent = needLaterHtmlInList,
                        onProgress = { loaded, total ->
                            _syncProgressFlow.value = SyncProgress(
                                active = true,
                                isInitialSync = isInitialBootstrap,
                                message = "Syncing Later articles…",
                                completed = loaded,
                                total = total,
                            )
                        },
                    )

                    _syncProgressFlow.value = SyncProgress(
                        active = true,
                        isInitialSync = isInitialBootstrap,
                        message = "Syncing Readwise books…",
                    )
                    val epubDocs = readerApi.listAllDocuments(
                        category = "epub",
                        withRawSourceUrl = true,
                        onProgress = { loaded, total ->
                            _syncProgressFlow.value = SyncProgress(
                                active = true,
                                isInitialSync = isInitialBootstrap,
                                message = "Syncing Readwise books…",
                                completed = loaded,
                                total = total,
                            )
                        },
                    )

                    // 3a. Full Readwise Books catalog via HTTP MCP (gracefully degrade if MCP fails)
                    mcpBooks = runCatching {
                        booksMcpApi.listBooks()
                    }.getOrNull()

                    for (doc in laterDocs) {
                        if (isArticleCandidate(doc)) {
                            mergedRemoteArticles[doc.id] = doc.copy(location = DocumentLocations.LATER)
                            doc.htmlContent?.takeIf { it.isNotBlank() }?.let { preloadedHtmlById[doc.id] = it }
                        } else if (isEpubCandidate(doc)) {
                            doc.rawSourceUrl?.takeIf { it.isNotBlank() }?.let { preloadedRawUrlById[doc.id] = it }
                        }
                    }
                    for (doc in feedDocs) {
                        if (isArticleCandidate(doc) && doc.id !in mergedRemoteArticles) {
                            mergedRemoteArticles[doc.id] = doc.copy(location = DocumentLocations.FEED)
                        }
                    }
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

                    // On first login, populate Feed, Later articles & Books immediately before paging Archive history
                    if (isInitialBootstrap && authStore.isLoggedIn) {
                        outboxMutex.withLock {
                            if (authStore.isLoggedIn) {
                                val earlyUpserts = ArrayList<ReaderDocumentEntity>(
                                    mergedRemoteArticles.size + mergedRemoteEpubs.size,
                                )
                                for (remoteDoc in mergedRemoteArticles.values) {
                                    val reconciled = reconcileArticleEntity(remoteDoc, null, emptyList())
                                    if (!isExpiredFeedArticle(reconciled, feedCutoffMs)) {
                                        earlyUpserts.add(reconciled)
                                    }
                                }
                                val earlyUsedBooks = HashSet<String>()
                                for (remoteEpub in mergedRemoteEpubs.values) {
                                    val matchedBook = mcpBooks?.let {
                                        matchReadwiseBook(remoteEpub, null, it, earlyUsedBooks)
                                    }
                                    if (matchedBook != null) earlyUsedBooks.add(matchedBook.id)
                                    earlyUpserts.add(reconcileBookEntity(remoteEpub, matchedBook, null, emptyList()))
                                }
                                if (earlyUpserts.isNotEmpty()) {
                                    documentDao.upsertAll(earlyUpserts)
                                }
                            }
                        }
                    }

                    _syncProgressFlow.value = SyncProgress(
                        active = true,
                        isInitialSync = isInitialBootstrap,
                        message = "Syncing Archive…",
                    )
                    val archiveDocs = readerApi.listAllDocuments(
                        location = DocumentLocations.ARCHIVE,
                        withHtmlContent = false,
                        onProgress = { loaded, total ->
                            _syncProgressFlow.value = SyncProgress(
                                active = true,
                                isInitialSync = isInitialBootstrap,
                                message = "Syncing Archive…",
                                completed = loaded,
                                total = total,
                            )
                        },
                    )

                    for (doc in archiveDocs) {
                        if (isArticleCandidate(doc) && doc.id !in mergedRemoteArticles) {
                            mergedRemoteArticles[doc.id] = doc.copy(location = DocumentLocations.ARCHIVE)
                        }
                    }
                } else {
                    // 2b. Incremental metadata-only delta sync with 2-minute clock-skew overlap
                    val updatedAfter = ReadwiseTimestamps.formatEpochMs(
                        (lastSyncMs - INCREMENTAL_OVERLAP_MS).coerceAtLeast(0L),
                    )
                    val deltaDocs = readerApi.listAllDocuments(
                        updatedAfter = updatedAfter,
                        withHtmlContent = false,
                        withRawSourceUrl = true,
                        onProgress = { loaded, total ->
                            _syncProgressFlow.value = SyncProgress(
                                active = true,
                                isInitialSync = false,
                                message = "Syncing Readwise updates…",
                                completed = loaded,
                                total = total,
                            )
                        },
                    )
                    mcpBooks = runCatching {
                        booksMcpApi.listBooks(updatedAfter = updatedAfter)
                    }.getOrNull()

                    for (doc in deltaDocs) {
                        if (isEpubCandidate(doc)) {
                            mergedRemoteEpubs[doc.id] = doc
                            doc.rawSourceUrl?.takeIf { it.isNotBlank() }?.let { preloadedRawUrlById[doc.id] = it }
                        } else if (isArticleCandidate(doc)) {
                            when (doc.location?.trim()?.lowercase()) {
                                DocumentLocations.LATER -> {
                                    mergedRemoteArticles[doc.id] = doc.copy(location = DocumentLocations.LATER)
                                    doc.htmlContent?.takeIf { it.isNotBlank() }?.let { preloadedHtmlById[doc.id] = it }
                                }
                                DocumentLocations.ARCHIVE -> {
                                    mergedRemoteArticles[doc.id] = doc.copy(location = DocumentLocations.ARCHIVE)
                                }
                                DocumentLocations.FEED -> {
                                    mergedRemoteArticles[doc.id] = doc.copy(location = DocumentLocations.FEED)
                                }
                                else -> {
                                    movedOutArticleIds.add(doc.id)
                                }
                            }
                        }
                    }
                }

                if (!authStore.isLoggedIn) {
                    return@withLock false
                }

                // 4. Atomically snapshot & reconcile into Room under outboxMutex so mid-sync local mutations never race
                val reconcileOutcome = outboxMutex.withLock {
                    if (!authStore.isLoggedIn) return@withLock null
                    val existingById = documentDao.getAll().associateBy { it.id }
                    val remainingOutbox = outboxDao.getAllOrdered()
                    val pendingMutationsByDoc = remainingOutbox.groupBy { it.docId }

                    val upserts = ArrayList<ReaderDocumentEntity>(mergedRemoteArticles.size + mergedRemoteEpubs.size)
                    val remoteIdsSeen = HashSet<String>()
                    val expiredFeedIds = HashSet<String>()

                    for (remoteDoc in mergedRemoteArticles.values) {
                        val local = existingById[remoteDoc.id]
                        val pending = pendingMutationsByDoc[remoteDoc.id].orEmpty()
                        val reconciled = reconcileArticleEntity(remoteDoc, local, pending)
                        if (isExpiredFeedArticle(reconciled, feedCutoffMs)) {
                            expiredFeedIds.add(remoteDoc.id)
                            continue
                        }
                        remoteIdsSeen.add(remoteDoc.id)
                        upserts.add(reconciled)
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

                    // On incremental sync, also apply MCP book updates (e.g. shelf -> finished) whose Reader EPUB wasn't touched
                    if (!isFullSync && !mcpBooks.isNullOrEmpty()) {
                        val unmatchedMcpBooks = mcpBooks.filter { it.id !in usedBookIds }
                        if (unmatchedMcpBooks.isNotEmpty()) {
                            for (localBook in existingById.values) {
                                if (!localBook.isBook || localBook.id in remoteIdsSeen) continue
                                val syntheticEpub = ReaderApiDocument(
                                    id = localBook.id,
                                    title = localBook.title,
                                    author = localBook.author,
                                    category = "epub",
                                    location = localBook.location,
                                    wordCount = localBook.wordCount,
                                    readingProgress = localBook.readingProgress,
                                    imageUrl = localBook.coverUrl,
                                    savedAt = ReadwiseTimestamps.formatEpochMs(localBook.addedAtMs),
                                    updatedAt = if (localBook.remoteUpdatedAtMs > 0L) {
                                        ReadwiseTimestamps.formatEpochMs(localBook.remoteUpdatedAtMs)
                                    } else {
                                        null
                                    },
                                )
                                val matchedBook = matchReadwiseBook(
                                    syntheticEpub,
                                    localBook,
                                    unmatchedMcpBooks,
                                    usedBookIds,
                                ) ?: continue
                                usedBookIds.add(matchedBook.id)
                                remoteIdsSeen.add(localBook.id)
                                val pending = pendingMutationsByDoc[localBook.id].orEmpty()
                                upserts.add(reconcileBookEntity(syntheticEpub, matchedBook, localBook, pending))
                            }
                        }
                    }

                    val removedIds = if (isFullSync) {
                        existingById.keys.filter { id ->
                            id !in remoteIdsSeen && pendingMutationsByDoc[id].isNullOrEmpty()
                        }
                    } else {
                        for (local in existingById.values) {
                            if (local.id !in remoteIdsSeen && isExpiredFeedArticle(local, feedCutoffMs)) {
                                expiredFeedIds.add(local.id)
                            }
                        }
                        (movedOutArticleIds + expiredFeedIds).filter { id ->
                            existingById[id]?.isArticle == true && pendingMutationsByDoc[id].isNullOrEmpty()
                        }
                    }
                    if (removedIds.isNotEmpty()) {
                        documentDao.deleteByIds(removedIds)
                    }

                    val changedUpserts = upserts.filter { entity -> existingById[entity.id] != entity }
                    if (changedUpserts.isNotEmpty()) {
                        documentDao.upsertAll(changedUpserts)
                    }

                    ReconcileOutcome(
                        existingById = existingById,
                        upserts = upserts,
                        removedIds = removedIds,
                    )
                } ?: return@withLock false

                val syncCompletedMs = nowMs()
                preferences.setLastSyncEpochMs(syncCompletedMs)
                preferences.lastReaderSyncIso = ReadwiseTimestamps.formatEpochMs(syncStartedMs)
                if (isFullSync) {
                    preferences.lastFullSyncEpochMs = syncStartedMs
                }

                if (!authStore.isLoggedIn) {
                    return@withLock false
                }

                // 5. Enforce immediate prune on removed, newly-archived, or finished items & run Auto-Downloads
                var prunedBookOrRemoved = reconcileOutcome.removedIds.isNotEmpty()
                for (removedId in reconcileOutcome.removedIds) {
                    downloadManager.pruneDocumentContent(removedId, clearCover = true)
                }
                for (entity in reconcileOutcome.upserts) {
                    val existingLocal = reconcileOutcome.existingById[entity.id]
                    val existingHadLocalFiles = existingLocal != null && (
                        existingLocal.isDownloaded ||
                            !existingLocal.localContentPath.isNullOrBlank() ||
                            !existingLocal.localCoverPath.isNullOrBlank()
                        )
                    val isFinishedOrArchivedBook = entity.isBook &&
                        (entity.location == DocumentLocations.ARCHIVE || entity.shelf == "finished")
                    val isNewlyArchivedArticle = entity.isArticle &&
                        existingLocal != null &&
                        existingLocal.location != DocumentLocations.ARCHIVE &&
                        entity.location == DocumentLocations.ARCHIVE
                    if ((isFinishedOrArchivedBook && existingHadLocalFiles) || isNewlyArchivedArticle) {
                        downloadManager.pruneDocumentContent(entity.id, clearCover = isFinishedOrArchivedBook)
                        if (isFinishedOrArchivedBook) prunedBookOrRemoved = true
                    }
                }

                if (isFullSync || prunedBookOrRemoved) {
                    val activeBookIds = documentDao.getAll()
                        .asSequence()
                        .filter { it.isBook && it.location != DocumentLocations.ARCHIVE && it.shelf != "finished" }
                        .mapTo(HashSet()) { it.id }
                    artworkRepository.pruneOrphanedCovers(activeBookIds)
                }

                val autoDownloadCandidates = if (isFullSync) {
                    reconcileOutcome.upserts
                } else {
                    // Include any previously uncached local rows alongside delta upserts when Wi-Fi is available
                    val deltaIds = reconcileOutcome.upserts.mapTo(HashSet()) { it.id }
                    val extraUncached = documentDao.getAll().filter { it.id !in deltaIds && !it.isDownloaded }
                    reconcileOutcome.upserts + extraUncached
                }

                if (authStore.isLoggedIn && networkMonitor.canDownload(wifiOnly = preferences.wifiOnlyDownloadsFlow.value)) {
                    runAutoDownloads(
                        entities = autoDownloadCandidates,
                        preloadedHtmlById = preloadedHtmlById,
                        preloadedRawUrlById = preloadedRawUrlById,
                        isInitialSync = isInitialBootstrap,
                    )
                }

                var postSyncOutbox: OutboxFlushOutcome? = null
                if (authStore.isLoggedIn && networkMonitor.isOnline) {
                    postSyncOutbox = flushOutboxInternal()
                }
                _lastSyncErrorFlow.value = when {
                    postSyncOutbox != null && !postSyncOutbox.allSucceeded -> postSyncOutbox.lastErrorMessage
                    postSyncOutbox == null && !preSyncOutbox.allSucceeded -> preSyncOutbox.lastErrorMessage
                    preSyncOutbox.hadDroppedFailure -> preSyncOutbox.lastErrorMessage
                    else -> null
                }

                true
            } catch (err: Exception) {
                if (err is kotlinx.coroutines.CancellationException) throw err
                _lastSyncErrorFlow.value = err.message ?: "Sync failed"
                false
            } finally {
                _syncProgressFlow.value = SyncProgress()
                _isSyncingFlow.value = false
            }
        }
    }

    suspend fun flushOutbox(): Boolean = withContext(ioDispatcher) {
        if (!authStore.isLoggedIn || !networkMonitor.isOnline || syncMutex.isLocked) {
            return@withContext false
        }
        val outcome = flushOutboxInternal()
        _lastSyncErrorFlow.value = if (outcome.allSucceeded) null else outcome.lastErrorMessage
        outcome.allSucceeded
    }

    private suspend fun flushOutboxIfIdle() {
        if (!syncMutex.isLocked && networkMonitor.isOnline && authStore.isLoggedIn) {
            runCatching {
                val outcome = flushOutboxInternal()
                if (!outcome.allSucceeded) {
                    _lastSyncErrorFlow.value = outcome.lastErrorMessage
                } else if (_lastSyncErrorFlow.value != null) {
                    _lastSyncErrorFlow.value = null
                }
            }
        }
    }

    private suspend fun flushOutboxInternal(): OutboxFlushOutcome = outboxMutex.withLock {
        val drainedSession = sessionTracker.drainRestoredOrExpiredSession()
        if (drainedSession != null) {
            outboxDao.insert(
                OutboxMutationEntity(
                    docId = drainedSession.docId,
                    mutationType = MutationTypes.CREATE_BOOK_SESSION,
                    payloadJson = ReadwiseJson.encodeToString(CompletedBookSession.serializer(), drainedSession),
                    createdAtMs = nowMs(),
                ),
            )
        }

        val rawQueue = outboxDao.getAllOrdered()
        if (rawQueue.isEmpty()) return@withLock OutboxFlushOutcome(allSucceeded = true, lastErrorMessage = null)

        // Deduplicate superseded UPDATE_PROGRESS and MARK_SEEN/MARK_UNSEEN rows per docId before sending
        val latestProgressIdByDoc = HashMap<String, Long>()
        val latestSeenIdByDoc = HashMap<String, Long>()
        val docsWithTerminalStatusChange = HashSet<String>()
        for (item in rawQueue) {
            when (item.mutationType) {
                MutationTypes.UPDATE_PROGRESS -> latestProgressIdByDoc[item.docId] = item.id
                MutationTypes.MARK_SEEN, MutationTypes.MARK_UNSEEN -> latestSeenIdByDoc[item.docId] = item.id
                MutationTypes.ARCHIVE_ARTICLE, MutationTypes.FINISH_BOOK -> {
                    docsWithTerminalStatusChange.add(item.docId)
                }
            }
        }

        val supersededIds = ArrayList<Long>()
        val activeQueue = ArrayList<OutboxMutationEntity>(rawQueue.size)
        for (item in rawQueue) {
            when (item.mutationType) {
                MutationTypes.UPDATE_PROGRESS -> {
                    val supersededByNewerProgress = latestProgressIdByDoc[item.docId] != item.id
                    val supersededByArchiveOrFinish = item.docId in docsWithTerminalStatusChange
                    if (supersededByNewerProgress || supersededByArchiveOrFinish) {
                        supersededIds.add(item.id)
                        continue
                    }
                }
                MutationTypes.MARK_SEEN, MutationTypes.MARK_UNSEEN -> {
                    if (latestSeenIdByDoc[item.docId] != item.id) {
                        supersededIds.add(item.id)
                        continue
                    }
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
            val loaded = booksMcpApi.listBooks()
            cachedMcpBooks = loaded
            return loaded
        }

        var allSucceeded = true
        var lastOutboxErrorMessage: String? = null
        var hadDroppedFailure = false

        val seenMutations = activeQueue.filter {
            it.mutationType == MutationTypes.MARK_SEEN || it.mutationType == MutationTypes.MARK_UNSEEN
        }
        val otherMutations = activeQueue.filterNot {
            it.mutationType == MutationTypes.MARK_SEEN || it.mutationType == MutationTypes.MARK_UNSEEN
        }

        if (seenMutations.isNotEmpty()) {
            try {
                val bulkUpdates = seenMutations.map { m ->
                    ReaderBulkUpdateItem(
                        id = m.docId,
                        seen = m.mutationType == MutationTypes.MARK_SEEN,
                    )
                }
                readerApi.bulkUpdateDocuments(bulkUpdates)
                outboxDao.deleteByIds(seenMutations.map { it.id })
            } catch (err: Exception) {
                if (err is kotlinx.coroutines.CancellationException) throw err
                val errMsg = err.message ?: "Outbox bulk seen sync failed"
                lastOutboxErrorMessage = errMsg
                runCatching {
                    android.util.Log.w("SyncCoordinator", "Outbox bulk_update failed: $errMsg")
                }
                val isPermanentHttpError = (err as? ReadwiseApiException)?.statusCode in PERMANENT_HTTP_CODES
                val isTransientError = err is java.io.IOException ||
                    ((err as? ReadwiseApiException)?.statusCode?.let { it == 429 || it >= 500 } == true)
                val idsToDrop = ArrayList<Long>()
                for (m in seenMutations) {
                    val shouldDrop = isPermanentHttpError ||
                        (!isTransientError && m.attemptCount + 1 >= MAX_OUTBOX_ATTEMPTS)
                    if (shouldDrop) {
                        idsToDrop.add(m.id)
                    } else {
                        outboxDao.incrementAttemptCount(m.id)
                    }
                }
                if (idsToDrop.isNotEmpty()) {
                    outboxDao.deleteByIds(idsToDrop)
                    hadDroppedFailure = true
                }
                allSucceeded = false
            }
        }

        for (item in otherMutations) {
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
                        if (resolvedBookId.isNullOrBlank()) {
                            throw ReadwiseMcpException(-1, "Could not resolve Readwise Book ID for ${item.docId}")
                        }
                        booksMcpApi.updateBook(
                            bookId = resolvedBookId,
                            shelf = "finished",
                            pageCount = null,
                        )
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

                        booksMcpApi.createSession(
                            BookSessionPayload(
                                bookId = resolvedBookId,
                                startTimeIso = session.startTimeIso,
                                endTimeIso = session.endTimeIso,
                                durationSeconds = session.durationSeconds,
                                startProgress = session.startProgress,
                                endProgress = session.endProgress,
                                postToFeed = preferences.postSessionsToFeedFlow.value,
                            ),
                        )
                    }
                }
                outboxDao.deleteByIds(listOf(item.id))
            } catch (err: Exception) {
                if (err is kotlinx.coroutines.CancellationException) throw err
                val errMsg = err.message ?: "Outbox sync failed"
                lastOutboxErrorMessage = errMsg
                runCatching {
                    android.util.Log.w("SyncCoordinator", "Outbox ${item.mutationType} failed: $errMsg")
                }
                val isPermanentHttpError = (err as? ReadwiseApiException)?.statusCode in PERMANENT_HTTP_CODES
                val isTransientError = err is java.io.IOException ||
                    ((err as? ReadwiseApiException)?.statusCode?.let { it == 429 || it >= 500 } == true)
                val shouldDrop = isPermanentHttpError ||
                    (!isTransientError && item.attemptCount + 1 >= MAX_OUTBOX_ATTEMPTS)
                if (shouldDrop) {
                    outboxDao.deleteByIds(listOf(item.id))
                    hadDroppedFailure = true
                } else {
                    outboxDao.incrementAttemptCount(item.id)
                }
                allSucceeded = false
            }
        }
        OutboxFlushOutcome(
            allSucceeded = allSucceeded,
            lastErrorMessage = lastOutboxErrorMessage,
            hadDroppedFailure = hadDroppedFailure,
        )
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
        val cleanTitle = title.trim().ifEmpty { "Untitled Book" }
        val resolvedId = matched?.id ?: booksMcpApi.createBook(
            title = cleanTitle,
            author = author?.takeIf { it.isNotBlank() },
        ).id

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
        val now = nowMs()
        outboxMutex.withLock {
            documentDao.updateLocalProgress(
                id = docId,
                readingProgress = clamped,
                lastReadAtMs = now,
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
    }

    suspend fun recordCompletedSession(session: CompletedBookSession) = withContext(ioDispatcher) {
        outboxMutex.withLock {
            outboxDao.insert(
                OutboxMutationEntity(
                    docId = session.docId,
                    mutationType = MutationTypes.CREATE_BOOK_SESSION,
                    payloadJson = ReadwiseJson.encodeToString(CompletedBookSession.serializer(), session),
                    createdAtMs = nowMs(),
                ),
            )
        }
        flushOutboxIfIdle()
    }

    suspend fun markArticlesSeen(
        docIds: Collection<String>,
        flushImmediately: Boolean = true,
    ) = withContext(ioDispatcher) {
        val candidateIds = docIds.asSequence()
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .distinct()
            .toList()
        if (candidateIds.isEmpty() && !flushImmediately) return@withContext

        val shouldFlush = outboxMutex.withLock {
            val allOutbox = outboxDao.getAllOrdered()
            val pendingByDoc = allOutbox.groupBy { it.docId }
            val idsToMark = ArrayList<String>(candidateIds.size)
            for (id in candidateIds) {
                val existing = documentDao.getById(id) ?: continue
                val hasPendingUnseen = pendingByDoc[id]?.any {
                    it.mutationType == MutationTypes.MARK_UNSEEN
                } == true
                if (!existing.isSeen || hasPendingUnseen) {
                    idsToMark.add(id)
                }
            }
            if (idsToMark.isNotEmpty()) {
                val now = nowMs()
                documentDao.updateSeenState(idsToMark, isSeen = true)
                for (id in idsToMark) {
                    outboxDao.deleteByDocAndTypes(
                        docId = id,
                        types = listOf(MutationTypes.MARK_SEEN, MutationTypes.MARK_UNSEEN),
                    )
                    outboxDao.insert(
                        OutboxMutationEntity(
                            docId = id,
                            mutationType = MutationTypes.MARK_SEEN,
                            payloadJson = "{}",
                            createdAtMs = now,
                        ),
                    )
                }
                true
            } else {
                allOutbox.isNotEmpty()
            }
        }
        if (flushImmediately && shouldFlush) {
            flushOutboxIfIdle()
        }
    }

    suspend fun markArticleUnseen(docId: String) = withContext(ioDispatcher) {
        val cleanId = docId.trim()
        if (cleanId.isEmpty()) return@withContext
        val updated = outboxMutex.withLock {
            documentDao.getById(cleanId) ?: return@withLock false
            val now = nowMs()
            documentDao.updateSeenState(listOf(cleanId), isSeen = false)
            outboxDao.deleteByDocAndTypes(
                docId = cleanId,
                types = listOf(MutationTypes.MARK_SEEN, MutationTypes.MARK_UNSEEN),
            )
            outboxDao.insert(
                OutboxMutationEntity(
                    docId = cleanId,
                    mutationType = MutationTypes.MARK_UNSEEN,
                    payloadJson = "{}",
                    createdAtMs = now,
                ),
            )
            true
        }
        if (updated) {
            flushOutboxIfIdle()
        }
    }

    suspend fun archiveArticle(docId: String) = withContext(ioDispatcher) {
        val hadDoc = outboxMutex.withLock {
            val existing = documentDao.getById(docId) ?: return@withLock false
            val now = nowMs()
            documentDao.upsert(
                existing.copy(
                    location = DocumentLocations.ARCHIVE,
                    readingProgress = 1f,
                    isSeen = true,
                    isDownloaded = false,
                    localContentPath = null,
                    lastReadAtMs = now,
                    sortTimestampMs = maxOf(now, existing.addedAtMs),
                ),
            )
            outboxDao.deleteByDocAndTypes(
                docId = docId,
                types = listOf(
                    MutationTypes.UPDATE_PROGRESS,
                    MutationTypes.MOVE_TO_LATER,
                    MutationTypes.MARK_UNSEEN,
                ),
            )
            outboxDao.insert(
                OutboxMutationEntity(
                    docId = docId,
                    mutationType = MutationTypes.ARCHIVE_ARTICLE,
                    payloadJson = "{}",
                    createdAtMs = now,
                ),
            )
            true
        }
        if (!hadDoc) return@withContext
        downloadManager.pruneDocumentContent(docId, clearCover = false)
        flushOutboxIfIdle()
    }

    suspend fun moveArticleToLater(docId: String) = withContext(ioDispatcher) {
        val updated = outboxMutex.withLock {
            val existing = documentDao.getById(docId) ?: return@withLock null
            val now = nowMs()
            val hasValidLocal = downloadManager.hasValidLocalContent(existing)
            val wasFeed = existing.location == DocumentLocations.FEED
            val next = existing.copy(
                location = DocumentLocations.LATER,
                isSeen = if (wasFeed) true else existing.isSeen,
                isDownloaded = hasValidLocal,
                localContentPath = if (hasValidLocal) existing.localContentPath else null,
                sortTimestampMs = maxOf(now, existing.addedAtMs),
            )
            documentDao.upsert(next)
            outboxDao.deleteByDocAndTypes(
                docId = docId,
                types = listOf(MutationTypes.ARCHIVE_ARTICLE, MutationTypes.MOVE_TO_LATER),
            )
            if (wasFeed && !existing.isSeen) {
                outboxDao.deleteByDocAndTypes(
                    docId = docId,
                    types = listOf(MutationTypes.MARK_SEEN, MutationTypes.MARK_UNSEEN),
                )
                outboxDao.insert(
                    OutboxMutationEntity(
                        docId = docId,
                        mutationType = MutationTypes.MARK_SEEN,
                        payloadJson = "{}",
                        createdAtMs = now,
                    ),
                )
            }
            outboxDao.insert(
                OutboxMutationEntity(
                    docId = docId,
                    mutationType = MutationTypes.MOVE_TO_LATER,
                    payloadJson = "{}",
                    createdAtMs = now,
                ),
            )
            next
        } ?: return@withContext

        if (!downloadManager.hasValidLocalContent(updated) &&
            networkMonitor.canDownload(wifiOnly = preferences.wifiOnlyDownloadsFlow.value)
        ) {
            runCatching { downloadManager.downloadArticle(updated) }
        }
        flushOutboxIfIdle()
    }

    suspend fun markBookFinished(docId: String) = withContext(ioDispatcher) {
        val closedSession = if (sessionTracker.activeDocId == docId) {
            sessionTracker.closeSession(1f)
        } else {
            null
        }

        val hadDoc = outboxMutex.withLock {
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
            val existing = documentDao.getById(docId) ?: return@withLock false
            val now = nowMs()
            documentDao.upsert(
                existing.copy(
                    location = DocumentLocations.ARCHIVE,
                    shelf = "finished",
                    readingProgress = 1f,
                    isDownloaded = false,
                    localContentPath = null,
                    localCoverPath = null,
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
            true
        }
        if (!hadDoc) return@withContext

        downloadManager.pruneDocumentContent(docId, clearCover = true)
        artworkRepository.removeCover(docId)
        flushOutboxIfIdle()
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
        sessionTracker.clearAndDiscard()
        authStore.clear()
        runCatching { onSignOutCallback?.invoke() }
        syncMutex.withLock {
            outboxMutex.withLock {
                preferences.resetSyncState()
                outboxDao.clearAll()
                documentDao.clearAll()
            }
            downloadManager.clearAllLocalFiles()
            _syncProgressFlow.value = SyncProgress()
            _lastSyncErrorFlow.value = null
        }
    }

    private suspend fun runAutoDownloads(
        entities: List<ReaderDocumentEntity>,
        preloadedHtmlById: Map<String, String>,
        preloadedRawUrlById: Map<String, String>,
        isInitialSync: Boolean,
    ) {
        val pendingArticles = ArrayList<ReaderDocumentEntity>()
        val pendingBooks = ArrayList<ReaderDocumentEntity>()

        for (entity in entities) {
            when (entity.kind) {
                DocumentKinds.ARTICLE -> {
                    if (entity.location == DocumentLocations.LATER && !downloadManager.hasValidLocalContent(entity)) {
                        pendingArticles.add(entity)
                    }
                }

                DocumentKinds.BOOK -> {
                    val isActiveBook = entity.location != DocumentLocations.ARCHIVE && entity.shelf != "finished"
                    if (!isActiveBook) continue
                    val needsCover = entity.localCoverPath == null && !entity.coverUrl.isNullOrBlank()
                    val isStartedBook = entity.readingProgress > 0f || entity.shelf == "currently_reading"
                    val needsEpub = isStartedBook && !downloadManager.hasValidLocalContent(entity)
                    if (needsCover || needsEpub) {
                        pendingBooks.add(entity)
                    }
                }
            }
        }

        val totalWork = pendingArticles.size + pendingBooks.size
        if (totalWork == 0) return

        var completedWork = 0
        val downloadLabel = when {
            pendingArticles.isNotEmpty() && pendingBooks.isNotEmpty() -> "Downloading articles & books…"
            pendingArticles.isNotEmpty() -> "Downloading Later articles…"
            else -> "Downloading Readwise books…"
        }

        _syncProgressFlow.value = SyncProgress(
            active = true,
            isInitialSync = isInitialSync,
            message = downloadLabel,
            completed = 0,
            total = totalWork,
        )

        for (article in pendingArticles) {
            if (!authStore.isLoggedIn || !networkMonitor.canDownload(wifiOnly = preferences.wifiOnlyDownloadsFlow.value)) {
                return
            }
            runCatching {
                downloadManager.downloadArticle(
                    doc = article,
                    preloadedHtml = preloadedHtmlById[article.id],
                )
            }
            completedWork++
            _syncProgressFlow.value = SyncProgress(
                active = true,
                isInitialSync = isInitialSync,
                message = downloadLabel,
                completed = completedWork,
                total = totalWork,
            )
        }

        for (book in pendingBooks) {
            if (!authStore.isLoggedIn || !networkMonitor.canDownload(wifiOnly = preferences.wifiOnlyDownloadsFlow.value)) {
                return
            }
            if (book.localCoverPath == null && !book.coverUrl.isNullOrBlank()) {
                runCatching {
                    val coverFile = artworkRepository.getOrFetchCoverFile(
                        cacheKey = book.id,
                        remoteUrl = book.coverUrl,
                    )
                    if (coverFile != null) {
                        documentDao.updateLocalCoverPath(book.id, coverFile.absolutePath)
                    }
                }
            }
            val isStartedBook = book.readingProgress > 0f || book.shelf == "currently_reading"
            if (isStartedBook && !downloadManager.hasValidLocalContent(book)) {
                runCatching {
                    downloadManager.downloadBookEpub(
                        doc = book,
                        preloadedRawSourceUrl = preloadedRawUrlById[book.id],
                    )
                }
            }
            completedWork++
            _syncProgressFlow.value = SyncProgress(
                active = true,
                isInitialSync = isInitialSync,
                message = downloadLabel,
                completed = completedWork,
                total = totalWork,
            )
        }
    }

    private fun reconcileArticleEntity(
        remote: ReaderApiDocument,
        local: ReaderDocumentEntity?,
        pending: List<OutboxMutationEntity>,
    ): ReaderDocumentEntity {
        val pendingTypes = pending.mapTo(HashSet()) { it.mutationType }
        val remoteLoc = remote.location?.trim()?.lowercase()
        val location = when {
            MutationTypes.ARCHIVE_ARTICLE in pendingTypes -> DocumentLocations.ARCHIVE
            MutationTypes.MOVE_TO_LATER in pendingTypes -> DocumentLocations.LATER
            remoteLoc == DocumentLocations.FEED -> DocumentLocations.FEED
            remoteLoc == DocumentLocations.ARCHIVE -> DocumentLocations.ARCHIVE
            else -> DocumentLocations.LATER
        }

        val remoteUpdatedMs = ReadwiseTimestamps.parseEpochMs(remote.updatedAt)
        val hasPendingProgress = MutationTypes.UPDATE_PROGRESS in pendingTypes ||
            MutationTypes.ARCHIVE_ARTICLE in pendingTypes

        val resolvedProgress = when {
            MutationTypes.ARCHIVE_ARTICLE in pendingTypes -> 1f
            hasPendingProgress && local != null -> local.readingProgress
            local == null || remoteUpdatedAtBeatsLocal(remoteUpdatedMs, local) -> {
                remote.readingProgress.coerceIn(0f, 1f)
            }
            else -> local.readingProgress
        }

        val latestSeenMutation = pending.lastOrNull {
            it.mutationType == MutationTypes.MARK_SEEN || it.mutationType == MutationTypes.MARK_UNSEEN
        }?.mutationType
        val remoteSeen = !remote.firstOpenedAt.isNullOrBlank()
        val resolvedSeen = when {
            latestSeenMutation == MutationTypes.MARK_SEEN -> true
            latestSeenMutation == MutationTypes.MARK_UNSEEN -> false
            MutationTypes.ARCHIVE_ARTICLE in pendingTypes -> true
            local == null || remoteUpdatedAtBeatsLocal(remoteUpdatedMs, local) -> remoteSeen
            else -> local.isSeen
        }

        val addedMs = ReadwiseTimestamps.parseEpochMs(remote.savedAt ?: remote.createdAt)
            .takeIf { it > 0L }
            ?: local?.addedAtMs?.takeIf { it > 0L }
            ?: nowMs()

        val feedPublishedMs = remote.resolvedPublishedAtMs().takeIf { it > 0L }
            ?: local?.feedPublishedAtMs?.takeIf { it > 0L }
            ?: addedMs

        val resolvedSummary = remote.normalizedSummary()
            .ifEmpty { local?.summary.orEmpty() }

        val lastMovedMs = ReadwiseTimestamps.parseEpochMs(remote.lastMovedAt)
        val lastReadMs = maxOf(
            local?.lastReadAtMs ?: 0L,
            if (resolvedProgress > 0f) lastMovedMs else 0L,
        )
        val sortTs = maxOf(lastReadMs, addedMs)

        val transitionedToArchive = local != null &&
            local.location != DocumentLocations.ARCHIVE &&
            location == DocumentLocations.ARCHIVE
        val keepLocalContent = local != null &&
            !transitionedToArchive &&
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
            summary = resolvedSummary,
            wordCount = remote.wordCount ?: local?.wordCount ?: 0,
            readingMinutes = remote.estimatedReadingMinutes().takeIf { it > 0 } ?: local?.readingMinutes ?: 1,
            pageCount = 0,
            charCount = if (keepLocalContent) (local?.charCount ?: 0) else 0,
            coverUrl = remote.imageUrl?.takeIf { it.isNotBlank() },
            localCoverPath = local?.localCoverPath,
            localContentPath = if (keepLocalContent) local?.localContentPath else null,
            isDownloaded = keepLocalContent,
            isSeen = resolvedSeen,
            readingProgress = resolvedProgress,
            lastReadAtMs = lastReadMs,
            remoteUpdatedAtMs = maxOf(remoteUpdatedMs, local?.remoteUpdatedAtMs ?: 0L),
            addedAtMs = addedMs,
            feedPublishedAtMs = feedPublishedMs,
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

        val epubUpdatedMs = ReadwiseTimestamps.parseEpochMs(remote.updatedAt)
        val bookUpdatedMs = ReadwiseTimestamps.parseEpochMs(matchedBook?.updatedAt)
        val remoteUpdatedMs = maxOf(epubUpdatedMs, bookUpdatedMs)
        val hasPendingProgress = MutationTypes.UPDATE_PROGRESS in pendingTypes || isPendingFinish

        val remoteProgress = run {
            val epubProgress = remote.readingProgress.coerceIn(0f, 1f)
            val mcpProgress = matchedBook?.progress?.takeIf { it.isFinite() }?.coerceIn(0f, 1f)
            when {
                mcpProgress == null -> epubProgress
                bookUpdatedMs > 0L && bookUpdatedMs >= epubUpdatedMs -> mcpProgress
                epubUpdatedMs > bookUpdatedMs -> epubProgress
                else -> maxOf(epubProgress, mcpProgress)
            }
        }

        val resolvedProgress = when {
            isPendingFinish -> 1f
            hasPendingProgress && local != null -> local.readingProgress
            local == null || remoteUpdatedAtBeatsLocal(remoteUpdatedMs, local) -> remoteProgress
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
        val isActiveBook = location != DocumentLocations.ARCHIVE && normalizedBookShelf != "finished"
        val validLocalContent = local != null &&
            isActiveBook &&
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
            charCount = if (validLocalContent) (local?.charCount ?: 0) else 0,
            coverUrl = coverUrl,
            localCoverPath = if (isActiveBook) local?.localCoverPath else null,
            localContentPath = if (validLocalContent) local?.localContentPath else null,
            isDownloaded = validLocalContent,
            readingProgress = resolvedProgress,
            lastReadAtMs = lastReadMs,
            remoteUpdatedAtMs = maxOf(remoteUpdatedMs, local?.remoteUpdatedAtMs ?: 0L),
            addedAtMs = addedMs,
            sortTimestampMs = sortTs,
        )
    }

    private fun isExpiredFeedArticle(entity: ReaderDocumentEntity, cutoffMs: Long): Boolean {
        if (!entity.isArticle || entity.location != DocumentLocations.FEED) return false
        if (cutoffMs <= 0L) return false
        return entity.feedPublishedAtMs < cutoffMs && entity.addedAtMs < cutoffMs
    }

    private fun remoteUpdatedAtBeatsLocal(remoteMs: Long, local: ReaderDocumentEntity): Boolean {
        val localBaselineMs = maxOf(local.remoteUpdatedAtMs, local.lastReadAtMs)
        if (localBaselineMs <= 0L) return remoteMs > 0L
        return remoteMs > localBaselineMs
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

    private data class OutboxFlushOutcome(
        val allSucceeded: Boolean,
        val lastErrorMessage: String?,
        val hadDroppedFailure: Boolean = false,
    )

    private data class ReconcileOutcome(
        val existingById: Map<String, ReaderDocumentEntity>,
        val upserts: List<ReaderDocumentEntity>,
        val removedIds: List<String>,
    )

    companion object {
        const val FEED_SYNC_WINDOW_MS = 90L * 24L * 3_600_000L
        private const val MAX_OUTBOX_ATTEMPTS = 10
        private const val FULL_SYNC_INTERVAL_MS = 24L * 3_600_000L
        private const val INCREMENTAL_OVERLAP_MS = 120_000L
        private val PERMANENT_HTTP_CODES = setOf(400, 404, 410, 422)
        private val NON_ALNUM_REGEX = Regex("[^a-z0-9]+")
        private val MULTI_SPACE_REGEX = Regex("\\s+")
    }
}
