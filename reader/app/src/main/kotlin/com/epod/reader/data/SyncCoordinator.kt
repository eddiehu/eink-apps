package com.epod.reader.data

import com.epod.reader.api.BooksMcpApi
import com.epod.reader.api.ReaderApi
import com.epod.reader.api.ReaderApiDocument
import com.epod.reader.api.ReadwiseBook
import com.epod.reader.api.ReadwiseJson
import com.epod.reader.api.ReadwiseTimestamps
import com.epod.reader.api.TokenStorage
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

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
    private val flushMutex = Mutex()
    private val authSessionEpoch = AtomicLong(0L)

    private fun isSessionValid(callerEpoch: Long): Boolean =
        authStore.isLoggedIn && authSessionEpoch.get() == callerEpoch

    private val reconciler = CatalogReconciler(
        downloadManager = downloadManager,
        nowMs = nowMs,
    )
    private val outboxProcessor = SyncOutboxProcessor(
        readerApi = readerApi,
        booksMcpApi = booksMcpApi,
        documentDao = documentDao,
        outboxDao = outboxDao,
        preferences = preferences,
        sessionTracker = sessionTracker,
        outboxMutex = outboxMutex,
        flushMutex = flushMutex,
        currentSessionEpoch = authSessionEpoch::get,
        isSessionValid = ::isSessionValid,
        nowMs = nowMs,
    )

    private val _isSyncingFlow = MutableStateFlow(false)
    val isSyncingFlow: StateFlow<Boolean> = _isSyncingFlow.asStateFlow()

    private val _syncProgressFlow = MutableStateFlow(SyncProgress())
    val syncProgressFlow: StateFlow<SyncProgress> = _syncProgressFlow.asStateFlow()

    private val _lastSyncErrorFlow = MutableStateFlow<String?>(null)
    val lastSyncErrorFlow: StateFlow<String?> = _lastSyncErrorFlow.asStateFlow()

    suspend fun syncAll(forceFullSync: Boolean = false): Boolean {
        val callerEpoch = authSessionEpoch.get()
        return withContext(ioDispatcher) {
            if (!isSessionValid(callerEpoch) || !networkMonitor.isOnline) {
                return@withContext false
            }

            syncMutex.withLock {
                if (!isSessionValid(callerEpoch) || !networkMonitor.isOnline) {
                    return@withLock false
                }
                _isSyncingFlow.value = true
                try {
                    val isInitialBootstrap = !documentDao.hasAnyDocuments()
                    _syncProgressFlow.value = SyncProgress(
                        active = true,
                        isInitialSync = isInitialBootstrap,
                        message = "Syncing with Readwise…",
                    )

                    // 1. Flush pending local mutations in FIFO order first
                    val preSyncOutbox = outboxProcessor.flushOutbox()
                    if (!isSessionValid(callerEpoch)) {
                        return@withLock false
                    }

                    val syncStartedMs = nowMs()
                    val feedCutoffMs = (syncStartedMs - FEED_SYNC_WINDOW_MS).coerceAtLeast(0L)
                    val lastSyncIso = preferences.lastReaderSyncIso
                    val lastSyncMs = ReadwiseTimestamps.parseEpochMs(lastSyncIso)
                    val lastFullSyncMs = preferences.lastFullSyncEpochMs
                    val isFullSync = forceFullSync ||
                        !preferences.hasCompletedFeedBackfill ||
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
                        val needLaterHtmlInList = canAutoDownload && (
                            isInitialBootstrap ||
                                documentDao.getPendingAutoDownloadCandidates().any { it.isArticle }
                            )

                        // 2a. Full catalog sweep across Feed (90-day metadata-only), Later, EPUBs/Books, and Archive
                        val feedDocs = listWithSyncProgress(
                            message = "Syncing Feed…",
                            isInitialSync = isInitialBootstrap,
                            location = DocumentLocations.FEED,
                            updatedAfter = ReadwiseTimestamps.formatEpochMs(feedCutoffMs),
                            withHtmlContent = false,
                        )

                        val laterDocs = listWithSyncProgress(
                            message = "Syncing Later articles…",
                            isInitialSync = isInitialBootstrap,
                            location = DocumentLocations.LATER,
                            withHtmlContent = needLaterHtmlInList,
                        )

                        val epubDocs = listWithSyncProgress(
                            message = "Syncing Readwise books…",
                            isInitialSync = isInitialBootstrap,
                            category = "epub",
                            withRawSourceUrl = true,
                        )

                        // 3a. Full Readwise Books catalog via HTTP MCP (gracefully degrade if MCP fails)
                        mcpBooks = runCatching {
                            booksMcpApi.listBooks()
                        }.onFailure { if (it is CancellationException) throw it }.getOrNull()

                        for (doc in laterDocs) {
                            if (reconciler.isArticleCandidate(doc)) {
                                mergedRemoteArticles[doc.id] = doc.copy(location = DocumentLocations.LATER)
                                doc.htmlContent?.takeIf { it.isNotBlank() }?.let { preloadedHtmlById[doc.id] = it }
                            } else if (reconciler.isEpubCandidate(doc)) {
                                doc.rawSourceUrl?.takeIf { it.isNotBlank() }?.let { preloadedRawUrlById[doc.id] = it }
                            }
                        }
                        for (doc in feedDocs) {
                            if (reconciler.isArticleCandidate(doc) && doc.id !in mergedRemoteArticles) {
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
                            if (reconciler.isEpubCandidate(doc) && doc.id !in mergedRemoteEpubs) {
                                mergedRemoteEpubs[doc.id] = doc
                            }
                        }

                        // On first login, populate Feed, Later articles & Books immediately before paging Archive history
                        if (isInitialBootstrap && isSessionValid(callerEpoch)) {
                            outboxMutex.withLock {
                                if (isSessionValid(callerEpoch)) {
                                    val earlyBatch = reconciler.reconcileCatalogBatch(
                                        remoteArticles = mergedRemoteArticles.values,
                                        remoteEpubs = mergedRemoteEpubs.values,
                                        mcpBooks = mcpBooks,
                                        existingById = emptyMap(),
                                        pendingMutationsByDoc = emptyMap(),
                                        feedCutoffMs = feedCutoffMs,
                                    )
                                    if (earlyBatch.upserts.isNotEmpty()) {
                                        documentDao.upsertAll(earlyBatch.upserts)
                                    }
                                }
                            }
                        }

                        val archiveDocs = listWithSyncProgress(
                            message = "Syncing Archive…",
                            isInitialSync = isInitialBootstrap,
                            location = DocumentLocations.ARCHIVE,
                            withHtmlContent = false,
                        )

                        for (doc in archiveDocs) {
                            if (reconciler.isArticleCandidate(doc) && doc.id !in mergedRemoteArticles) {
                                mergedRemoteArticles[doc.id] = doc.copy(location = DocumentLocations.ARCHIVE)
                            }
                        }
                    } else {
                        // 2b. Incremental metadata-only delta sync with 2-minute clock-skew overlap
                        val updatedAfter = ReadwiseTimestamps.formatEpochMs(
                            (lastSyncMs - INCREMENTAL_OVERLAP_MS).coerceAtLeast(0L),
                        )
                        val deltaDocs = listWithSyncProgress(
                            message = "Syncing Readwise updates…",
                            isInitialSync = false,
                            updatedAfter = updatedAfter,
                            withHtmlContent = false,
                            withRawSourceUrl = true,
                        )
                        mcpBooks = runCatching {
                            booksMcpApi.listBooks(updatedAfter = updatedAfter)
                        }.onFailure { if (it is CancellationException) throw it }.getOrNull()

                        for (doc in deltaDocs) {
                            if (reconciler.isEpubCandidate(doc)) {
                                mergedRemoteEpubs[doc.id] = doc
                                doc.rawSourceUrl?.takeIf { it.isNotBlank() }?.let { preloadedRawUrlById[doc.id] = it }
                            } else if (reconciler.isArticleCandidate(doc)) {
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

                    if (!isSessionValid(callerEpoch)) {
                        return@withLock false
                    }

                    // 4. Atomically snapshot & reconcile into Room under outboxMutex so mid-sync local mutations never race
                    val reconcileOutcome = outboxMutex.withLock {
                        if (!isSessionValid(callerEpoch)) return@withLock null
                        val outcome = reconciler.reconcileIntoDatabase(
                            documentDao = documentDao,
                            outboxDao = outboxDao,
                            isFullSync = isFullSync,
                            feedCutoffMs = feedCutoffMs,
                            mergedRemoteArticles = mergedRemoteArticles,
                            mergedRemoteEpubs = mergedRemoteEpubs,
                            movedOutArticleIds = movedOutArticleIds,
                            mcpBooks = mcpBooks,
                        )
                        val syncCompletedMs = nowMs()
                        preferences.setLastSyncEpochMs(syncCompletedMs)
                        preferences.lastReaderSyncIso = ReadwiseTimestamps.formatEpochMs(syncStartedMs)
                        if (isFullSync) {
                            preferences.lastFullSyncEpochMs = syncStartedMs
                            preferences.hasCompletedFeedBackfill = true
                        }
                        outcome
                    } ?: return@withLock false

                    if (!isSessionValid(callerEpoch)) {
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
                        val activeBookIds = documentDao.getActiveBookIds().toHashSet()
                        artworkRepository.pruneOrphanedCovers(activeBookIds)
                    }

                    val autoDownloadCandidates = if (isFullSync) {
                        reconcileOutcome.upserts
                    } else {
                        // Include any previously uncached local rows alongside delta upserts when Wi-Fi is available
                        val deltaIds = reconcileOutcome.upserts.mapTo(HashSet()) { it.id }
                        val extraUncached = documentDao.getPendingAutoDownloadCandidates().filter { it.id !in deltaIds }
                        reconcileOutcome.upserts + extraUncached
                    }

                    if (isSessionValid(callerEpoch) && networkMonitor.canDownload(wifiOnly = preferences.wifiOnlyDownloadsFlow.value)) {
                        runAutoDownloads(
                            entities = autoDownloadCandidates,
                            preloadedHtmlById = preloadedHtmlById,
                            preloadedRawUrlById = preloadedRawUrlById,
                            isInitialSync = isInitialBootstrap,
                            callerEpoch = callerEpoch,
                        )
                    }

                    evictStaleOrExcessUnpinnedCache(
                        syncStartedMs = syncStartedMs,
                        callerEpoch = callerEpoch,
                    )

                    var postSyncOutbox: OutboxFlushOutcome? = null
                    if (isSessionValid(callerEpoch) && networkMonitor.isOnline) {
                        postSyncOutbox = outboxProcessor.flushOutbox()
                    }
                    _lastSyncErrorFlow.value = when {
                        postSyncOutbox != null && !postSyncOutbox.allSucceeded -> postSyncOutbox.lastErrorMessage
                        postSyncOutbox == null && !preSyncOutbox.allSucceeded -> preSyncOutbox.lastErrorMessage
                        preSyncOutbox.hadDroppedFailure -> preSyncOutbox.lastErrorMessage
                        else -> null
                    }

                    true
                } catch (err: Exception) {
                    if (err is CancellationException) throw err
                    _lastSyncErrorFlow.value = err.message ?: "Sync failed"
                    false
                } finally {
                    _syncProgressFlow.value = SyncProgress()
                    _isSyncingFlow.value = false
                }
            }
        }
    }

    private suspend fun listWithSyncProgress(
        message: String,
        isInitialSync: Boolean,
        location: String? = null,
        category: String? = null,
        updatedAfter: String? = null,
        withHtmlContent: Boolean = false,
        withRawSourceUrl: Boolean = false,
    ): List<ReaderApiDocument> {
        _syncProgressFlow.value = SyncProgress(
            active = true,
            isInitialSync = isInitialSync,
            message = message,
        )
        return readerApi.listAllDocuments(
            location = location,
            category = category,
            updatedAfter = updatedAfter,
            withHtmlContent = withHtmlContent,
            withRawSourceUrl = withRawSourceUrl,
            onProgress = { loaded, total ->
                _syncProgressFlow.value = SyncProgress(
                    active = true,
                    isInitialSync = isInitialSync,
                    message = message,
                    completed = loaded,
                    total = total,
                )
            },
        )
    }

    suspend fun flushOutbox(): Boolean {
        val callerEpoch = authSessionEpoch.get()
        return withContext(ioDispatcher) {
            if (!isSessionValid(callerEpoch) || !networkMonitor.isOnline || syncMutex.isLocked) {
                return@withContext false
            }
            val outcome = outboxProcessor.flushOutbox()
            if (isSessionValid(callerEpoch)) {
                _lastSyncErrorFlow.value = if (outcome.allSucceeded) null else outcome.lastErrorMessage
            }
            outcome.allSucceeded
        }
    }

    private suspend fun flushOutboxIfIdle(callerEpoch: Long) {
        if (!syncMutex.isLocked && networkMonitor.isOnline && isSessionValid(callerEpoch)) {
            runCatching {
                val outcome = outboxProcessor.flushOutbox()
                if (isSessionValid(callerEpoch)) {
                    if (!outcome.allSucceeded) {
                        _lastSyncErrorFlow.value = outcome.lastErrorMessage
                    } else if (_lastSyncErrorFlow.value != null) {
                        _lastSyncErrorFlow.value = null
                    }
                }
            }.onFailure { if (it is CancellationException) throw it }
        }
    }

    suspend fun recordReadingProgress(
        docId: String,
        progress: Float,
        enqueueSync: Boolean = true,
    ) {
        val callerEpoch = authSessionEpoch.get()
        val cleanId = docId.trim()
        val clamped = progress.takeIf { it.isFinite() }?.coerceIn(0f, 1f) ?: return
        if (cleanId.isEmpty() || !isSessionValid(callerEpoch)) return
        withContext(ioDispatcher) {
            outboxMutex.withLock {
                if (!isSessionValid(callerEpoch)) return@withLock
                documentDao.getById(cleanId) ?: return@withLock
                val now = nowMs()
                documentDao.updateLocalProgress(
                    id = cleanId,
                    readingProgress = clamped,
                    lastReadAtMs = now,
                )
                if (enqueueSync) {
                    outboxProcessor.enqueueMutationLocked(
                        docId = cleanId,
                        replaceTypes = listOf(MutationTypes.UPDATE_PROGRESS),
                        mutationType = MutationTypes.UPDATE_PROGRESS,
                        payloadJson = ReadwiseJson.encodeToString(
                            ProgressMutationPayload.serializer(),
                            ProgressMutationPayload(clamped),
                        ),
                        createdAtMs = now,
                    )
                }
            }
        }
    }

    suspend fun recordCompletedSession(session: CompletedBookSession) {
        val callerEpoch = authSessionEpoch.get()
        if (!isSessionValid(callerEpoch)) return
        withContext(ioDispatcher) {
            val enqueued = outboxMutex.withLock {
                if (!isSessionValid(callerEpoch)) return@withLock false
                outboxProcessor.enqueueMutationLocked(
                    docId = session.docId,
                    replaceTypes = emptyList(),
                    mutationType = MutationTypes.CREATE_BOOK_SESSION,
                    payloadJson = ReadwiseJson.encodeToString(CompletedBookSession.serializer(), session),
                )
                true
            }
            if (enqueued) {
                flushOutboxIfIdle(callerEpoch)
            }
        }
    }

    suspend fun markArticlesSeen(
        docIds: Collection<String>,
        flushImmediately: Boolean = true,
    ) {
        val callerEpoch = authSessionEpoch.get()
        if (!isSessionValid(callerEpoch)) return
        val candidateIds = docIds.asSequence()
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .distinct()
            .toList()
        if (candidateIds.isEmpty() && !flushImmediately) return

        withContext(ioDispatcher) {
            val shouldFlush = outboxMutex.withLock {
                if (!isSessionValid(callerEpoch)) return@withLock false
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
                        outboxProcessor.enqueueMutationLocked(
                            docId = id,
                            replaceTypes = listOf(MutationTypes.MARK_SEEN, MutationTypes.MARK_UNSEEN),
                            mutationType = MutationTypes.MARK_SEEN,
                            createdAtMs = now,
                        )
                    }
                    true
                } else {
                    allOutbox.isNotEmpty()
                }
            }
            if (flushImmediately && shouldFlush) {
                flushOutboxIfIdle(callerEpoch)
            }
        }
    }

    suspend fun markArticleUnseen(docId: String) {
        val callerEpoch = authSessionEpoch.get()
        val cleanId = docId.trim()
        if (cleanId.isEmpty() || !isSessionValid(callerEpoch)) return
        withContext(ioDispatcher) {
            val updated = outboxMutex.withLock {
                if (!isSessionValid(callerEpoch)) return@withLock false
                val existing = documentDao.getById(cleanId) ?: return@withLock false
                val now = nowMs()
                documentDao.upsert(
                    existing.copy(
                        isSeen = false,
                        readingProgress = 0f,
                    ),
                )
                outboxProcessor.enqueueMutationLocked(
                    docId = cleanId,
                    replaceTypes = listOf(
                        MutationTypes.MARK_SEEN,
                        MutationTypes.MARK_UNSEEN,
                        MutationTypes.UPDATE_PROGRESS,
                    ),
                    mutationType = MutationTypes.MARK_UNSEEN,
                    createdAtMs = now,
                )
                true
            }
            if (updated) {
                flushOutboxIfIdle(callerEpoch)
            }
        }
    }

    suspend fun archiveArticle(docId: String) {
        val callerEpoch = authSessionEpoch.get()
        val cleanId = docId.trim()
        if (cleanId.isEmpty() || !isSessionValid(callerEpoch)) return
        withContext(ioDispatcher) {
            val hadDoc = outboxMutex.withLock {
                if (!isSessionValid(callerEpoch)) return@withLock false
                val existing = documentDao.getById(cleanId) ?: return@withLock false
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
                outboxProcessor.enqueueMutationLocked(
                    docId = cleanId,
                    replaceTypes = listOf(
                        MutationTypes.UPDATE_PROGRESS,
                        MutationTypes.MOVE_TO_LATER,
                        MutationTypes.MARK_UNSEEN,
                    ),
                    mutationType = MutationTypes.ARCHIVE_ARTICLE,
                    createdAtMs = now,
                )
                true
            }
            if (!hadDoc || !isSessionValid(callerEpoch)) return@withContext
            downloadManager.pruneDocumentContent(cleanId, clearCover = false)
            flushOutboxIfIdle(callerEpoch)
        }
    }

    suspend fun moveArticleToLater(docId: String) {
        val callerEpoch = authSessionEpoch.get()
        val cleanId = docId.trim()
        if (cleanId.isEmpty() || !isSessionValid(callerEpoch)) return
        withContext(ioDispatcher) {
            val updated = outboxMutex.withLock {
                if (!isSessionValid(callerEpoch)) return@withLock null
                val existing = documentDao.getById(cleanId) ?: return@withLock null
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
                if (wasFeed && !existing.isSeen) {
                    outboxProcessor.enqueueMutationLocked(
                        docId = cleanId,
                        replaceTypes = listOf(MutationTypes.MARK_SEEN, MutationTypes.MARK_UNSEEN),
                        mutationType = MutationTypes.MARK_SEEN,
                        createdAtMs = now,
                    )
                }
                outboxProcessor.enqueueMutationLocked(
                    docId = cleanId,
                    replaceTypes = listOf(MutationTypes.ARCHIVE_ARTICLE, MutationTypes.MOVE_TO_LATER),
                    mutationType = MutationTypes.MOVE_TO_LATER,
                    createdAtMs = now,
                )
                next
            } ?: return@withContext

            if (isSessionValid(callerEpoch) &&
                !downloadManager.hasValidLocalContent(updated) &&
                networkMonitor.canDownload(wifiOnly = preferences.wifiOnlyDownloadsFlow.value)
            ) {
                runCatching {
                    downloadManager.downloadArticle(updated)
                }.onFailure { if (it is CancellationException) throw it }
            }
            flushOutboxIfIdle(callerEpoch)
        }
    }

    suspend fun markBookFinished(docId: String) {
        val callerEpoch = authSessionEpoch.get()
        val cleanId = docId.trim()
        if (cleanId.isEmpty() || !isSessionValid(callerEpoch)) return
        withContext(ioDispatcher) {
            val closedSession = if (sessionTracker.activeDocId == cleanId) {
                sessionTracker.closeSession(1f)
            } else {
                null
            }

            val hadDoc = outboxMutex.withLock {
                if (!isSessionValid(callerEpoch)) return@withLock false
                if (closedSession != null) {
                    outboxProcessor.enqueueMutationLocked(
                        docId = closedSession.docId,
                        replaceTypes = emptyList(),
                        mutationType = MutationTypes.CREATE_BOOK_SESSION,
                        payloadJson = ReadwiseJson.encodeToString(CompletedBookSession.serializer(), closedSession),
                    )
                }
                val existing = documentDao.getById(cleanId) ?: return@withLock false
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
                val payload = FinishBookMutationPayload(
                    readwiseBookId = existing.readwiseBookId,
                    title = existing.title,
                    author = existing.author,
                    pageCount = existing.pageCount,
                )
                outboxProcessor.enqueueMutationLocked(
                    docId = cleanId,
                    replaceTypes = listOf(MutationTypes.UPDATE_PROGRESS),
                    mutationType = MutationTypes.FINISH_BOOK,
                    payloadJson = ReadwiseJson.encodeToString(FinishBookMutationPayload.serializer(), payload),
                    createdAtMs = now,
                )
                true
            }
            if (!hadDoc || !isSessionValid(callerEpoch)) return@withContext

            downloadManager.pruneDocumentContent(cleanId, clearCover = true)
            artworkRepository.removeCover(cleanId)
            flushOutboxIfIdle(callerEpoch)
        }
    }

    suspend fun downloadDocumentNow(docId: String): ReaderDocumentEntity? {
        val callerEpoch = authSessionEpoch.get()
        if (!isSessionValid(callerEpoch)) return null
        return withContext(ioDispatcher) {
            if (!isSessionValid(callerEpoch)) return@withContext null
            val doc = documentDao.getById(docId) ?: return@withContext null
            if (downloadManager.hasValidLocalContent(doc)) return@withContext doc
            downloadManager.downloadDocument(doc)
        }
    }

    suspend fun clearUnpinnedCache() = withContext(ioDispatcher) {
        val allDocs = documentDao.getAll()
        val pinnedIds = allDocs.filter(::isPinnedDocument).mapTo(HashSet()) { it.id }
        downloadManager.clearUnpinnedCache(pinnedIds)
    }

    private fun isPinnedDocument(doc: ReaderDocumentEntity): Boolean = when (doc.kind) {
        DocumentKinds.ARTICLE -> doc.location == DocumentLocations.LATER
        DocumentKinds.BOOK -> doc.location != DocumentLocations.ARCHIVE &&
            doc.shelf != "finished" &&
            (doc.readingProgress > 0f || doc.shelf == "currently_reading")
        else -> false
    }

    private suspend fun evictStaleOrExcessUnpinnedCache(
        syncStartedMs: Long,
        callerEpoch: Long,
    ) {
        if (!isSessionValid(callerEpoch)) return
        val ttlCutoffMs = syncStartedMs - UNPINNED_CACHE_TTL_MS
        val unpinnedCached = documentDao.getAll()
            .filter { doc ->
                !isPinnedDocument(doc) && (doc.isDownloaded || !doc.localContentPath.isNullOrBlank())
            }
            .sortedWith(
                compareByDescending<ReaderDocumentEntity> { maxOf(it.lastReadAtMs, it.addedAtMs) }
                    .thenBy { it.id },
            )
        if (unpinnedCached.isEmpty()) return
        for ((index, doc) in unpinnedCached.withIndex()) {
            if (!isSessionValid(callerEpoch)) return
            val activityMs = maxOf(doc.lastReadAtMs, doc.addedAtMs)
            if (index >= MAX_UNPINNED_CACHED_DOCS || activityMs < ttlCutoffMs) {
                downloadManager.pruneDocumentContent(doc.id, clearCover = false)
            }
        }
    }

    suspend fun signOutAndClearLocalData() {
        authSessionEpoch.incrementAndGet()
        withContext(ioDispatcher) {
            sessionTracker.clearAndDiscard()
            authStore.clear()
            runCatching { onSignOutCallback?.invoke() }
            downloadManager.clearAllLocalFiles()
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
    }

    private suspend fun runAutoDownloads(
        entities: List<ReaderDocumentEntity>,
        preloadedHtmlById: Map<String, String>,
        preloadedRawUrlById: Map<String, String>,
        isInitialSync: Boolean,
        callerEpoch: Long,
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
            if (!isSessionValid(callerEpoch) || !networkMonitor.canDownload(wifiOnly = preferences.wifiOnlyDownloadsFlow.value)) {
                return
            }
            runCatching {
                downloadManager.downloadArticle(
                    doc = article,
                    preloadedHtml = preloadedHtmlById[article.id],
                )
            }.onFailure { if (it is CancellationException) throw it }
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
            if (!isSessionValid(callerEpoch) || !networkMonitor.canDownload(wifiOnly = preferences.wifiOnlyDownloadsFlow.value)) {
                return
            }
            if (book.localCoverPath == null && !book.coverUrl.isNullOrBlank()) {
                runCatching {
                    val coverFile = artworkRepository.getOrFetchCoverFile(
                        cacheKey = book.id,
                        remoteUrl = book.coverUrl,
                    )
                    if (coverFile != null && isSessionValid(callerEpoch)) {
                        documentDao.updateLocalCoverPath(book.id, coverFile.absolutePath)
                    }
                }.onFailure { if (it is CancellationException) throw it }
            }
            val isStartedBook = book.readingProgress > 0f || book.shelf == "currently_reading"
            if (isStartedBook && !downloadManager.hasValidLocalContent(book)) {
                runCatching {
                    downloadManager.downloadBookEpub(
                        doc = book,
                        preloadedRawSourceUrl = preloadedRawUrlById[book.id],
                    )
                }.onFailure { if (it is CancellationException) throw it }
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

    companion object {
        const val FEED_SYNC_WINDOW_MS = 90L * 24L * 3_600_000L
        const val UNPINNED_CACHE_TTL_MS = 7L * 24L * 3_600_000L
        const val MAX_UNPINNED_CACHED_DOCS = 25
        private const val FULL_SYNC_INTERVAL_MS = 24L * 3_600_000L
        private const val INCREMENTAL_OVERLAP_MS = 120_000L
    }
}
