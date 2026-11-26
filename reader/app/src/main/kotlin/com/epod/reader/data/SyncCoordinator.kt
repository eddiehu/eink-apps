package com.epod.reader.data

import com.epod.eink.system.NetworkMonitor
import com.epod.reader.api.BooksMcpApi
import com.epod.reader.api.ReaderApi
import com.epod.reader.api.ReaderApiDocument
import com.epod.reader.api.ReaderPageBatch
import com.epod.reader.api.ReadwiseApiException
import com.epod.reader.api.ReadwiseBook
import com.epod.reader.api.ReadwiseJson
import com.epod.reader.api.ReadwiseTags
import com.epod.reader.api.ReadwiseTimestamps
import com.epod.reader.api.RemoteDocumentDeletedException
import com.epod.reader.api.TokenStorage
import com.epod.reader.engine.resolveExternalHttpUrl
import java.io.IOException
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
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
    private val runInTransaction: suspend (suspend () -> Unit) -> Unit = { block -> block() },
) {
    private val syncMutex = Mutex()
    private val archiveLoadMutex = Mutex()
    private val feedLoadMutex = Mutex()
    private val outboxMutex = Mutex()
    private val flushMutex = Mutex()
    private val authSessionEpoch = AtomicLong(0L)

    private fun isSessionValid(callerEpoch: Long): Boolean {
        if (!authStore.isLoggedIn || authSessionEpoch.get() != callerEpoch) return false
        val ownerHash = preferences.sessionOwnerTokenHash
        if (ownerHash != null) {
            val currentHash = hashSessionToken(authStore.currentToken)
            if (currentHash != ownerHash) return false
        }
        return true
    }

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
        onDocumentSavedToLater = ::reconcileNewlySavedLaterDocument,
    )

    private val _isSyncingFlow = MutableStateFlow(false)
    val isSyncingFlow: StateFlow<Boolean> = _isSyncingFlow.asStateFlow()

    private val _syncProgressFlow = MutableStateFlow(SyncProgress())
    val syncProgressFlow: StateFlow<SyncProgress> = _syncProgressFlow.asStateFlow()

    private val _lastSyncErrorFlow = MutableStateFlow<String?>(null)
    val lastSyncErrorFlow: StateFlow<String?> = _lastSyncErrorFlow.asStateFlow()

    val canLoadMoreArchiveFlow: StateFlow<Boolean>
        get() = preferences.canLoadMoreArchiveFlow

    val canLoadMoreFeedFlow: StateFlow<Boolean>
        get() = preferences.canLoadMoreFeedFlow

    suspend fun ensureSessionOwnerIntegrity(): Boolean = withContext(ioDispatcher) {
        syncMutex.withLock {
            archiveLoadMutex.withLock {
                feedLoadMutex.withLock {
                    ensureSessionOwnerIntegrityUnderSyncLocks()
                }
            }
        }
    }

    private suspend fun ensureSessionOwnerIntegrityUnderSyncLocks(): Boolean {
        val currentHash = hashSessionToken(authStore.currentToken)
        val storedHash = preferences.sessionOwnerTokenHash
        if (currentHash == null) {
            val hasResidual = storedHash != null ||
                preferences.persistedBookSessionJson != null ||
                documentDao.hasAnyDocuments() ||
                outboxDao.getAllOrdered().isNotEmpty()
            if (hasResidual) {
                flushMutex.withLock {
                    wipeLocalUserDataUnderFlushLock()
                }
            }
            return false
        }
        if (storedHash != null && storedHash != currentHash) {
            flushMutex.withLock {
                val latestHash = hashSessionToken(authStore.currentToken)
                val latestStored = preferences.sessionOwnerTokenHash
                if (latestHash == null) {
                    wipeLocalUserDataUnderFlushLock()
                    return false
                }
                if (latestStored != null && latestStored != latestHash) {
                    wipeLocalUserDataUnderFlushLock()
                    outboxMutex.withLock {
                        preferences.sessionOwnerTokenHash = latestHash
                    }
                }
            }
            return authStore.isLoggedIn
        }
        if (storedHash == null) {
            outboxMutex.withLock {
                if (preferences.sessionOwnerTokenHash == null) {
                    hashSessionToken(authStore.currentToken)?.let { h ->
                        preferences.sessionOwnerTokenHash = h
                    }
                }
            }
        }
        return true
    }

    private suspend fun wipeLocalUserDataUnderFlushLock() {
        authSessionEpoch.incrementAndGet()
        downloadManager.invalidateActiveDownloads()
        sessionTracker.clearAndDiscard()
        booksMcpApi.clearSession()
        outboxMutex.withLock {
            preferences.resetSyncState()
            outboxDao.clearAll()
            documentDao.clearAll()
        }
        downloadManager.clearAllLocalFiles()
        _syncProgressFlow.value = SyncProgress()
        _lastSyncErrorFlow.value = null
    }

    suspend fun completeSignIn(rawToken: String) {
        val cleaned = TokenStorage.sanitizeToken(rawToken)
        if (cleaned.isBlank()) return
        val newHash = hashSessionToken(cleaned) ?: return
        withContext(ioDispatcher) {
            syncMutex.withLock {
                archiveLoadMutex.withLock {
                    feedLoadMutex.withLock {
                        flushMutex.withLock {
                            val prevOwnerHash = preferences.sessionOwnerTokenHash
                            val prevTokenHash = hashSessionToken(authStore.currentToken)
                            val wasLoggedOut = prevTokenHash == null
                            val hasOrphanedLocalData = wasLoggedOut && (
                                prevOwnerHash != null ||
                                    preferences.persistedBookSessionJson != null ||
                                    documentDao.hasAnyDocuments() ||
                                    outboxDao.getAllOrdered().isNotEmpty()
                                )
                            val ownerChanged = (prevOwnerHash != null && prevOwnerHash != newHash) ||
                                (prevTokenHash != null && prevTokenHash != newHash)
                            authSessionEpoch.incrementAndGet()
                            booksMcpApi.clearSession()
                            if (ownerChanged || hasOrphanedLocalData) {
                                wipeLocalUserDataUnderFlushLock()
                            }
                            outboxMutex.withLock {
                                authStore.saveToken(cleaned)
                                preferences.sessionOwnerTokenHash = newHash
                            }
                        }
                    }
                }
            }
        }
    }

    private suspend fun ensureTokenOwnerAlignedBeforeSubOperation(): Boolean {
        val currentHash = hashSessionToken(authStore.currentToken)
        val storedHash = preferences.sessionOwnerTokenHash
        if (currentHash == null) {
            if (!syncMutex.isLocked && (storedHash != null || preferences.persistedBookSessionJson != null)) {
                ensureSessionOwnerIntegrity()
            }
            return false
        }
        if (storedHash != null && storedHash != currentHash) {
            if (!syncMutex.isLocked) {
                ensureSessionOwnerIntegrity()
            }
            return false
        }
        if (storedHash == null) {
            outboxMutex.withLock {
                if (preferences.sessionOwnerTokenHash == null) {
                    hashSessionToken(authStore.currentToken)?.let { h ->
                        preferences.sessionOwnerTokenHash = h
                    }
                }
            }
        }
        return true
    }

    suspend fun syncAll(
        forceFullSync: Boolean = false,
        reconcileBooksCatalog: Boolean = false,
    ): Boolean {
        val startEpoch = authSessionEpoch.get()
        return withContext(ioDispatcher) {
            if (!authStore.isLoggedIn || authSessionEpoch.get() != startEpoch || !networkMonitor.isOnline) {
                if (!authStore.isLoggedIn && !syncMutex.isLocked) {
                    ensureSessionOwnerIntegrity()
                }
                return@withContext false
            }

            syncMutex.withLock {
                if (authSessionEpoch.get() != startEpoch) {
                    return@withLock false
                }
                val sessionOk = archiveLoadMutex.withLock {
                    feedLoadMutex.withLock {
                        ensureSessionOwnerIntegrityUnderSyncLocks()
                    }
                }
                if (!sessionOk) {
                    return@withLock false
                }
                val callerEpoch = authSessionEpoch.get()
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
                    val feedWindowCutoffMs = (syncStartedMs - FEED_SYNC_WINDOW_MS).coerceAtLeast(0L)
                    val lastSyncIso = preferences.lastReaderSyncIso
                    val lastSyncMs = ReadwiseTimestamps.parseEpochMs(lastSyncIso)
                    val lastFullSyncMs = preferences.lastFullSyncEpochMs
                    val isFullSync = forceFullSync ||
                        !preferences.hasCompletedFeedBackfill ||
                        !preferences.hasCompletedTagsBackfill ||
                        lastSyncIso == null ||
                        lastSyncMs <= 0L ||
                        isInitialBootstrap ||
                        lastFullSyncMs <= 0L ||
                        (syncStartedMs - lastFullSyncMs >= FULL_SYNC_INTERVAL_MS)
                    val sweepFeedAndArchiveFull = forceFullSync ||
                        !preferences.hasCompletedFeedBackfill ||
                        !preferences.hasCompletedTagsBackfill ||
                        lastSyncIso == null ||
                        lastSyncMs <= 0L ||
                        isInitialBootstrap
                    val feedAndArchiveIncrementalOnly = isFullSync && !sweepFeedAndArchiveFull

                    val canAutoDownload = networkMonitor.canDownload(
                        wifiOnly = preferences.wifiOnlyDownloadsFlow.value,
                    )

                    val preloadedHtmlById = HashMap<String, String>()
                    val preloadedRawUrlById = HashMap<String, String>()
                    val mergedRemoteArticles = LinkedHashMap<String, ReaderApiDocument>()
                    val mergedRemoteEpubs = LinkedHashMap<String, ReaderApiDocument>()
                    val movedOutArticleIds = HashSet<String>()
                    val mcpBooks: List<ReadwiseBook>?
                    var archiveBatch: ReaderPageBatch? = null
                    var reconcileAllBooks = isFullSync
                    var booksCatalogTruncated = false

                    if (isFullSync) {
                        val needLaterHtmlInList = canAutoDownload && (
                            isInitialBootstrap ||
                                documentDao.getPendingAutoDownloadCandidates().any { it.isArticle }
                            )

                        // 2a. Full sweep of Later, EPUBs/Books, and (on bootstrap/force-full) Feed + Archive head
                        val feedDocs = if (sweepFeedAndArchiveFull) {
                            listWithSyncProgress(
                                message = "Syncing Feed…",
                                isInitialSync = isInitialBootstrap,
                                location = DocumentLocations.FEED,
                                updatedAfter = ReadwiseTimestamps.formatEpochMs(feedWindowCutoffMs),
                                withHtmlContent = false,
                            )
                        } else {
                            emptyList()
                        }

                        val laterDocs = listWithSyncProgress(
                            message = "Syncing Later articles…",
                            isInitialSync = isInitialBootstrap,
                            location = DocumentLocations.LATER,
                            withHtmlContent = needLaterHtmlInList,
                        )

                        val epubBatch = listBatchWithSyncProgress(
                            message = "Syncing Readwise books…",
                            isInitialSync = isInitialBootstrap,
                            category = "epub",
                            withRawSourceUrl = true,
                            maxPages = DEFAULT_MAX_LIST_PAGES,
                        )
                        booksCatalogTruncated = epubBatch.nextPageCursor != null
                        val epubDocs = epubBatch.documents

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

                        if (sweepFeedAndArchiveFull) {
                            for (doc in feedDocs) {
                                if (reconciler.isArticleCandidate(doc) && doc.id !in mergedRemoteArticles) {
                                    mergedRemoteArticles[doc.id] = doc.copy(location = DocumentLocations.FEED)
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
                                            feedCutoffMs = feedWindowCutoffMs,
                                        )
                                        if (earlyBatch.upserts.isNotEmpty()) {
                                            documentDao.upsertAll(earlyBatch.upserts)
                                        }
                                    }
                                }
                            }

                            val fetchedArchiveBatch = listBatchWithSyncProgress(
                                message = "Syncing Archive…",
                                isInitialSync = isInitialBootstrap,
                                location = DocumentLocations.ARCHIVE,
                                withHtmlContent = false,
                                maxPages = INITIAL_ARCHIVE_SYNC_PAGES,
                            )
                            archiveBatch = fetchedArchiveBatch

                            for (doc in fetchedArchiveBatch.documents) {
                                if (reconciler.isArticleCandidate(doc) && doc.id !in mergedRemoteArticles) {
                                    mergedRemoteArticles[doc.id] = doc.copy(location = DocumentLocations.ARCHIVE)
                                }
                            }
                        } else {
                            // Routine 24h full sync: keep Feed & Archive incremental via updatedAfter delta call
                            val updatedAfter = ReadwiseTimestamps.formatEpochMs(
                                (lastSyncMs - INCREMENTAL_OVERLAP_MS).coerceAtLeast(0L),
                            )
                            val deltaDocs = listWithSyncProgress(
                                message = "Syncing Readwise updates…",
                                isInitialSync = false,
                                updatedAfter = updatedAfter,
                                withHtmlContent = false,
                            )
                            for (doc in deltaDocs) {
                                if (reconciler.isArticleCandidate(doc)) {
                                    when (doc.location?.trim()?.lowercase()) {
                                        DocumentLocations.LATER -> {
                                            // Full Later sweep above is authoritative
                                        }
                                        DocumentLocations.FEED -> {
                                            if (doc.id !in mergedRemoteArticles) {
                                                mergedRemoteArticles[doc.id] = doc.copy(location = DocumentLocations.FEED)
                                            }
                                        }
                                        DocumentLocations.ARCHIVE -> {
                                            if (doc.id !in mergedRemoteArticles) {
                                                mergedRemoteArticles[doc.id] = doc.copy(location = DocumentLocations.ARCHIVE)
                                            }
                                        }
                                        else -> {
                                            movedOutArticleIds.add(doc.id)
                                        }
                                    }
                                }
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

                        val existingBookIds = documentDao.getAllBookIds().toHashSet()
                        val hasNewRemoteEpub = existingBookIds.isNotEmpty() &&
                            mergedRemoteEpubs.keys.any { it !in existingBookIds }
                        if (reconcileBooksCatalog || hasNewRemoteEpub) {
                            val epubBatch = listBatchWithSyncProgress(
                                message = "Syncing Readwise books…",
                                isInitialSync = false,
                                category = "epub",
                                withRawSourceUrl = true,
                                maxPages = DEFAULT_MAX_LIST_PAGES,
                            )
                            booksCatalogTruncated = epubBatch.nextPageCursor != null
                            reconcileAllBooks = true
                            for (doc in epubBatch.documents) {
                                if (doc.id.isNotBlank()) {
                                    mergedRemoteEpubs[doc.id] = doc
                                    doc.rawSourceUrl?.takeIf { it.isNotBlank() }?.let { preloadedRawUrlById[doc.id] = it }
                                }
                            }
                            mcpBooks = runCatching {
                                booksMcpApi.listBooks()
                            }.onFailure { if (it is CancellationException) throw it }.getOrNull()
                        } else {
                            mcpBooks = runCatching {
                                booksMcpApi.listBooks(updatedAfter = updatedAfter)
                            }.onFailure { if (it is CancellationException) throw it }.getOrNull()
                        }
                    }

                    if (!isSessionValid(callerEpoch)) {
                        return@withLock false
                    }

                    // 4. Atomically snapshot & reconcile into Room under outboxMutex so mid-sync local mutations never race
                    val reconcileOutcome = outboxMutex.withLock {
                        if (!isSessionValid(callerEpoch)) return@withLock null
                        val feedPaginationInit = preferences.feedPaginationInitialized
                        val oldestFeedHorizonMs = preferences.oldestLoadedFeedCutoffMs
                        val effectiveFeedCutoffMs = when {
                            !feedPaginationInit -> feedWindowCutoffMs
                            oldestFeedHorizonMs > 0L -> minOf(feedWindowCutoffMs, oldestFeedHorizonMs)
                            else -> 0L
                        }
                        val fullSyncFeedQueryCutoffMs = if (isFullSync && feedPaginationInit) {
                            feedWindowCutoffMs
                        } else {
                            null
                        }
                        val outcome = reconciler.reconcileIntoDatabase(
                            documentDao = documentDao,
                            outboxDao = outboxDao,
                            isFullSync = isFullSync,
                            feedCutoffMs = effectiveFeedCutoffMs,
                            mergedRemoteArticles = mergedRemoteArticles,
                            mergedRemoteEpubs = mergedRemoteEpubs,
                            movedOutArticleIds = movedOutArticleIds,
                            mcpBooks = mcpBooks,
                            archiveHeadTruncated = archiveBatch?.nextPageCursor != null,
                            fullSyncFeedQueryCutoffMs = fullSyncFeedQueryCutoffMs,
                            feedAndArchiveIncrementalOnly = feedAndArchiveIncrementalOnly,
                            reconcileAllBooks = reconcileAllBooks,
                            booksCatalogTruncated = booksCatalogTruncated,
                        )
                        val syncCompletedMs = nowMs()
                        preferences.setLastSyncEpochMs(syncCompletedMs)
                        preferences.lastReaderSyncIso = ReadwiseTimestamps.formatEpochMs(syncStartedMs)
                        if (preferences.feedHistoryExhausted && (
                            outcome.hasExpiredFeedItems ||
                                (isFullSync && lastSyncMs > 0L && syncStartedMs - lastSyncMs > FEED_SYNC_WINDOW_MS)
                            )
                        ) {
                            preferences.updateFeedPaginationState(
                                nextPageCursor = null,
                                initialized = false,
                                exhausted = false,
                            )
                        }
                        if (isFullSync) {
                            preferences.lastFullSyncEpochMs = syncStartedMs
                            preferences.hasCompletedFeedBackfill = true
                            preferences.hasCompletedTagsBackfill = true
                            val fetchedArchive = archiveBatch
                            if (fetchedArchive != null) {
                                if (fetchedArchive.nextPageCursor == null) {
                                    preferences.updateArchivePaginationState(
                                        nextPageCursor = null,
                                        initialized = true,
                                        exhausted = true,
                                    )
                                } else if (!preferences.archivePaginationInitialized) {
                                    val preservedOlderLocalArchive = outcome.existingById.values.any { local ->
                                        local.isArticle &&
                                            local.location == DocumentLocations.ARCHIVE &&
                                            local.id !in mergedRemoteArticles &&
                                            local.id !in outcome.removedIds
                                    }
                                    if (!preservedOlderLocalArchive) {
                                        preferences.updateArchivePaginationState(
                                            nextPageCursor = fetchedArchive.nextPageCursor,
                                            initialized = true,
                                            exhausted = false,
                                        )
                                    }
                                } else if (preferences.archiveHistoryExhausted || preferences.archiveNextPageCursor == null) {
                                    preferences.updateArchivePaginationState(
                                        nextPageCursor = fetchedArchive.nextPageCursor,
                                        initialized = true,
                                        exhausted = false,
                                    )
                                }
                            }
                        }
                        outcome
                    } ?: return@withLock false

                    if (!isSessionValid(callerEpoch)) {
                        return@withLock false
                    }

                    // 5. Enforce immediate prune on removed, newly-archived, or newly-finished items & run Auto-Downloads
                    for (removedId in reconcileOutcome.removedIds) {
                        downloadManager.pruneDocumentContent(removedId, clearCover = true)
                    }
                    for (entity in reconcileOutcome.upserts) {
                        val existingLocal = reconcileOutcome.existingById[entity.id]
                        val existingHadLocalContent = existingLocal != null && (
                            existingLocal.isDownloaded ||
                                !existingLocal.localContentPath.isNullOrBlank()
                            )
                        val isNewlyDoneBook = entity.isDoneBook &&
                            existingLocal != null &&
                            !existingLocal.isDoneBook
                        val isNewlyArchivedArticle = entity.isArticle &&
                            existingLocal != null &&
                            existingLocal.location != DocumentLocations.ARCHIVE &&
                            entity.location == DocumentLocations.ARCHIVE
                        if ((isNewlyDoneBook || isNewlyArchivedArticle) && existingHadLocalContent) {
                            downloadManager.pruneDocumentContent(entity.id, clearCover = false)
                        }
                    }

                    if (isFullSync || reconcileOutcome.removedIds.isNotEmpty()) {
                        val allBookIds = documentDao.getAllBookIds().toHashSet()
                        artworkRepository.pruneOrphanedCovers(allBookIds)
                    }

                    val baseCandidates = if (isFullSync) {
                        reconcileOutcome.upserts
                    } else {
                        // Include any previously uncached local rows alongside delta upserts when Wi-Fi is available
                        val deltaIds = reconcileOutcome.upserts.mapTo(HashSet()) { it.id }
                        val extraUncached = documentDao.getPendingAutoDownloadCandidates().filter { it.id !in deltaIds }
                        reconcileOutcome.upserts + extraUncached
                    }
                    val seenCandidateIds = baseCandidates.mapTo(HashSet()) { it.id }
                    val unscannedBooks = documentDao.getUnscannedBookCandidates().filter { it.id !in seenCandidateIds }
                    val autoDownloadCandidates = baseCandidates + unscannedBooks

                    if (isSessionValid(callerEpoch) && networkMonitor.canDownload(wifiOnly = preferences.wifiOnlyDownloadsFlow.value)) {
                        val missingRawUrlSniffCount = autoDownloadCandidates.count { candidate ->
                            candidate.isBook &&
                                !candidate.seriesMetadataScanned &&
                                candidate.resolvedBookStatus != BookStatus.READING &&
                                !downloadManager.hasValidLocalContent(candidate) &&
                                preloadedRawUrlById[candidate.id].isNullOrBlank()
                        }
                        if (!isFullSync && !reconcileAllBooks && missingRawUrlSniffCount > 1 && isSessionValid(callerEpoch)) {
                            val epubDocs = runCatching {
                                readerApi.listAllDocuments(
                                    category = "epub",
                                    withRawSourceUrl = true,
                                )
                            }.onFailure { if (it is CancellationException) throw it }.getOrNull()
                            epubDocs?.forEach { doc ->
                                doc.rawSourceUrl?.takeIf { it.isNotBlank() }?.let { url ->
                                    preloadedRawUrlById.putIfAbsent(doc.id, url)
                                }
                            }
                        }
                        runAutoDownloads(
                            entities = autoDownloadCandidates,
                            preloadedHtmlById = preloadedHtmlById,
                            preloadedRawUrlById = preloadedRawUrlById,
                            isInitialSync = isInitialBootstrap,
                            callerEpoch = callerEpoch,
                        )
                    } else if (isSessionValid(callerEpoch)) {
                        for (candidate in autoDownloadCandidates) {
                            if (!isSessionValid(callerEpoch)) break
                            if (
                                candidate.isBook &&
                                !candidate.seriesMetadataScanned &&
                                downloadManager.hasValidLocalContent(candidate)
                            ) {
                                runCatching {
                                    downloadManager.scanLocalBookSeriesMetadata(candidate)
                                }.onFailure { if (it is CancellationException) throw it }
                            }
                        }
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

    private suspend fun listBatchWithSyncProgress(
        message: String,
        isInitialSync: Boolean,
        location: String? = null,
        category: String? = null,
        updatedAfter: String? = null,
        withHtmlContent: Boolean = false,
        withRawSourceUrl: Boolean = false,
        startCursor: String? = null,
        maxPages: Int = DEFAULT_MAX_LIST_PAGES,
    ): ReaderPageBatch {
        _syncProgressFlow.value = SyncProgress(
            active = true,
            isInitialSync = isInitialSync,
            message = message,
        )
        return readerApi.listDocumentsBatch(
            location = location,
            category = category,
            updatedAfter = updatedAfter,
            withHtmlContent = withHtmlContent,
            withRawSourceUrl = withRawSourceUrl,
            startCursor = startCursor,
            maxPages = maxPages,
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

    suspend fun loadMoreArchivePage(): Int {
        val callerEpoch = authSessionEpoch.get()
        return withContext(ioDispatcher) {
            if (!ensureTokenOwnerAlignedBeforeSubOperation() ||
                !isSessionValid(callerEpoch) ||
                !networkMonitor.isOnline
            ) {
                return@withContext 0
            }

            archiveLoadMutex.withLock {
                if (!isSessionValid(callerEpoch) || !networkMonitor.isOnline) {
                    return@withLock 0
                }

                val (wasInitialized, startCursor, alreadyExhausted) = outboxMutex.withLock {
                    if (!isSessionValid(callerEpoch)) return@withLock Triple(false, null, true)
                    val init = preferences.archivePaginationInitialized
                    val cursor = preferences.archiveNextPageCursor
                    val exhausted = init && (preferences.archiveHistoryExhausted || cursor == null)
                    if (init && cursor == null && !preferences.archiveHistoryExhausted) {
                        preferences.updateArchivePaginationState(
                            nextPageCursor = null,
                            initialized = true,
                            exhausted = true,
                        )
                    }
                    Triple(init, cursor, exhausted)
                }
                if (alreadyExhausted || !isSessionValid(callerEpoch)) {
                    return@withLock 0
                }

                try {
                    val batch = if (!wasInitialized) {
                        rewalkStaleCursorBatch(
                            location = DocumentLocations.ARCHIVE,
                            callerEpoch = callerEpoch,
                            minInitialPages = INITIAL_ARCHIVE_SYNC_PAGES,
                        ) ?: return@withLock 0
                    } else {
                        try {
                            readerApi.listDocumentsBatch(
                                location = DocumentLocations.ARCHIVE,
                                withHtmlContent = false,
                                startCursor = startCursor,
                                maxPages = LOAD_MORE_ARCHIVE_PAGES,
                            )
                        } catch (err: ReadwiseApiException) {
                            if (err.statusCode != 400 && err.statusCode != 404) throw err
                            if (!isSessionValid(callerEpoch)) return@withLock 0
                            rewalkStaleCursorBatch(
                                location = DocumentLocations.ARCHIVE,
                                callerEpoch = callerEpoch,
                            ) ?: return@withLock 0
                        }
                    }

                    if (!isSessionValid(callerEpoch)) {
                        return@withLock 0
                    }

                    val archiveDocsById = LinkedHashMap<String, ReaderApiDocument>()
                    for (doc in batch.documents) {
                        if (reconciler.isArticleCandidate(doc)) {
                            archiveDocsById[doc.id] = doc.copy(location = DocumentLocations.ARCHIVE)
                        }
                    }

                    val (newlyAddedArchiveCount, newlyArchivedIds) = outboxMutex.withLock {
                        if (!isSessionValid(callerEpoch)) return@withLock null
                        val existingById = documentDao.getAll().associateBy { it.id }
                        val pendingByDoc = outboxDao.getAllOrdered().groupBy { it.docId }
                        val filteredRemote = archiveDocsById.values.filter { remoteDoc ->
                            shouldApplyLazyLocationBatchDoc(
                                remoteDoc = remoteDoc,
                                targetLocation = DocumentLocations.ARCHIVE,
                                local = existingById[remoteDoc.id],
                                pending = pendingByDoc[remoteDoc.id].orEmpty(),
                            )
                        }
                        val reconciled = reconciler.reconcileCatalogBatch(
                            remoteArticles = filteredRemote,
                            remoteEpubs = emptyList(),
                            mcpBooks = null,
                            existingById = existingById,
                            pendingMutationsByDoc = pendingByDoc,
                            feedCutoffMs = 0L,
                        )
                        val changedUpserts = reconciled.upserts.filter { existingById[it.id] != it }
                        if (changedUpserts.isNotEmpty()) {
                            documentDao.upsertAll(changedUpserts)
                        }
                        val addedCount = reconciled.upserts.count { entity ->
                            entity.location == DocumentLocations.ARCHIVE &&
                                existingById[entity.id]?.location != DocumentLocations.ARCHIVE
                        }
                        val transitionedToArchiveIds = reconciled.upserts.mapNotNull { entity ->
                            val prev = existingById[entity.id]
                            if (prev != null &&
                                prev.location != DocumentLocations.ARCHIVE &&
                                entity.location == DocumentLocations.ARCHIVE &&
                                (prev.isDownloaded || !prev.localContentPath.isNullOrBlank())
                            ) {
                                entity.id
                            } else {
                                null
                            }
                        }
                        preferences.updateArchivePaginationState(
                            nextPageCursor = batch.nextPageCursor,
                            initialized = true,
                            exhausted = batch.nextPageCursor == null,
                        )
                        addedCount to transitionedToArchiveIds
                    } ?: return@withLock 0

                    if (isSessionValid(callerEpoch)) {
                        for (docId in newlyArchivedIds) {
                            downloadManager.pruneDocumentContent(docId, clearCover = false)
                        }
                    }
                    newlyAddedArchiveCount
                } catch (err: Exception) {
                    if (err is CancellationException) throw err
                    if (isSessionValid(callerEpoch)) {
                        _lastSyncErrorFlow.value = err.message ?: "Failed to load Archive history"
                    }
                    0
                }
            }
        }
    }

    suspend fun loadMoreFeedPage(): Int {
        val callerEpoch = authSessionEpoch.get()
        return withContext(ioDispatcher) {
            if (!ensureTokenOwnerAlignedBeforeSubOperation() ||
                !isSessionValid(callerEpoch) ||
                !networkMonitor.isOnline
            ) {
                return@withContext 0
            }

            feedLoadMutex.withLock {
                if (!isSessionValid(callerEpoch) || !networkMonitor.isOnline) {
                    return@withLock 0
                }

                val snapshot = outboxMutex.withLock {
                    if (!isSessionValid(callerEpoch)) return@withLock null
                    val init = preferences.feedPaginationInitialized
                    val cursor = preferences.feedNextPageCursor
                    val exhausted = init && (preferences.feedHistoryExhausted || cursor == null)
                    if (init && cursor == null && !preferences.feedHistoryExhausted) {
                        preferences.updateFeedPaginationState(
                            nextPageCursor = null,
                            initialized = true,
                            exhausted = true,
                        )
                    }
                    val allLocal = if (!init && !exhausted) {
                        documentDao.getAll()
                    } else {
                        emptyList()
                    }
                    val knownIds = allLocal.mapTo(HashSet()) { it.id }
                    val localFeedArticleCount = allLocal.count {
                        it.isArticle && it.location == DocumentLocations.FEED
                    }
                    val excludedOutboxIds = if (!init && !exhausted) {
                        outboxDao.getAllOrdered()
                            .asSequence()
                            .filter {
                                it.mutationType == MutationTypes.MOVE_TO_LATER ||
                                    it.mutationType == MutationTypes.ARCHIVE_ARTICLE
                            }
                            .mapTo(HashSet()) { it.docId }
                    } else {
                        emptySet()
                    }
                    FeedPaginationSnapshot(
                        wasInitialized = init,
                        startCursor = cursor,
                        alreadyExhausted = exhausted,
                        knownDocIds = knownIds + excludedOutboxIds,
                        localFeedArticleCount = localFeedArticleCount,
                    )
                } ?: return@withLock 0

                if (snapshot.alreadyExhausted || !isSessionValid(callerEpoch)) {
                    return@withLock 0
                }

                try {
                    val (collectedDocs, resolvedNextCursor) = if (!snapshot.wasInitialized) {
                        val catchupPageCap = maxOf(
                            MAX_FEED_CATCHUP_PAGES,
                            ((snapshot.localFeedArticleCount / ReaderApi.READWISE_PAGE_SIZE) + 2)
                                .coerceAtMost(MAX_CURSOR_REWALK_PAGES),
                        )
                        val collected = ArrayList<ReaderApiDocument>()
                        val seenCursors = HashSet<String>()
                        var cursor: String? = null
                        var pagesFetched = 0
                        while (pagesFetched < catchupPageCap) {
                            if (!isSessionValid(callerEpoch)) return@withLock 0
                            val pageBatch = readerApi.listDocumentsBatch(
                                location = DocumentLocations.FEED,
                                updatedAfter = null,
                                withHtmlContent = false,
                                startCursor = cursor,
                                maxPages = 1,
                            )
                            pagesFetched++
                            collected.addAll(pageBatch.documents)
                            val next = pageBatch.nextPageCursor
                                ?.trim()
                                ?.takeIf { it.isNotEmpty() }
                                ?.takeIf { seenCursors.add(it) }
                            cursor = next
                            val yieldedNewCandidate = pageBatch.documents.any { doc ->
                                reconciler.isArticleCandidate(doc) && doc.id !in snapshot.knownDocIds
                            }
                            if (yieldedNewCandidate || cursor == null) {
                                break
                            }
                        }
                        collected to cursor
                    } else {
                        val batch = try {
                            readerApi.listDocumentsBatch(
                                location = DocumentLocations.FEED,
                                updatedAfter = null,
                                withHtmlContent = false,
                                startCursor = snapshot.startCursor,
                                maxPages = LOAD_MORE_FEED_PAGES,
                            )
                        } catch (err: ReadwiseApiException) {
                            if (err.statusCode != 400 && err.statusCode != 404) throw err
                            if (!isSessionValid(callerEpoch)) return@withLock 0
                            rewalkStaleCursorBatch(
                                location = DocumentLocations.FEED,
                                callerEpoch = callerEpoch,
                            ) ?: return@withLock 0
                        }
                        batch.documents to batch.nextPageCursor
                    }

                    if (!isSessionValid(callerEpoch)) {
                        return@withLock 0
                    }

                    val feedDocsById = LinkedHashMap<String, ReaderApiDocument>()
                    for (doc in collectedDocs) {
                        if (reconciler.isArticleCandidate(doc)) {
                            feedDocsById[doc.id] = doc.copy(location = DocumentLocations.FEED)
                        }
                    }

                    outboxMutex.withLock {
                        if (!isSessionValid(callerEpoch)) return@withLock 0
                        val existingById = documentDao.getAll().associateBy { it.id }
                        val pendingByDoc = outboxDao.getAllOrdered().groupBy { it.docId }
                        val filteredRemote = feedDocsById.values.filter { remoteDoc ->
                            shouldApplyLazyLocationBatchDoc(
                                remoteDoc = remoteDoc,
                                targetLocation = DocumentLocations.FEED,
                                local = existingById[remoteDoc.id],
                                pending = pendingByDoc[remoteDoc.id].orEmpty(),
                            )
                        }
                        val reconciled = reconciler.reconcileCatalogBatch(
                            remoteArticles = filteredRemote,
                            remoteEpubs = emptyList(),
                            mcpBooks = null,
                            existingById = existingById,
                            pendingMutationsByDoc = pendingByDoc,
                            feedCutoffMs = 0L,
                        )
                        val changedUpserts = reconciled.upserts.filter { existingById[it.id] != it }
                        if (changedUpserts.isNotEmpty()) {
                            documentDao.upsertAll(changedUpserts)
                        }
                        var minFeedHorizonMs = Long.MAX_VALUE
                        for (entity in reconciled.upserts) {
                            if (entity.location == DocumentLocations.FEED) {
                                val ts = minPositiveTimestamp(entity.feedPublishedAtMs, entity.addedAtMs)
                                if (ts < minFeedHorizonMs) minFeedHorizonMs = ts
                            }
                        }
                        for (local in existingById.values) {
                            if (local.isArticle && local.location == DocumentLocations.FEED) {
                                val ts = minPositiveTimestamp(local.feedPublishedAtMs, local.addedAtMs)
                                if (ts < minFeedHorizonMs) minFeedHorizonMs = ts
                            }
                        }
                        val fallbackCutoff = (nowMs() - FEED_SYNC_WINDOW_MS).coerceAtLeast(1L)
                        val candidateHorizon = if (minFeedHorizonMs < Long.MAX_VALUE) {
                            minFeedHorizonMs
                        } else {
                            fallbackCutoff
                        }
                        val prevHorizon = preferences.oldestLoadedFeedCutoffMs
                        preferences.oldestLoadedFeedCutoffMs = if (prevHorizon > 0L) {
                            minOf(prevHorizon, candidateHorizon)
                        } else {
                            candidateHorizon
                        }
                        preferences.updateFeedPaginationState(
                            nextPageCursor = resolvedNextCursor,
                            initialized = true,
                            exhausted = resolvedNextCursor == null,
                        )
                        reconciled.upserts.count { entity ->
                            entity.location == DocumentLocations.FEED &&
                                existingById[entity.id]?.location != DocumentLocations.FEED
                        }
                    }
                } catch (err: Exception) {
                    if (err is CancellationException) throw err
                    if (isSessionValid(callerEpoch)) {
                        _lastSyncErrorFlow.value = err.message ?: "Failed to load Feed history"
                    }
                    0
                }
            }
        }
    }

    private suspend fun rewalkStaleCursorBatch(
        location: String,
        callerEpoch: Long,
        minInitialPages: Int = 1,
    ): ReaderPageBatch? {
        val (existingById, pendingByDoc) = outboxMutex.withLock {
            if (!isSessionValid(callerEpoch)) return@withLock null
            documentDao.getAll().associateBy { it.id } to outboxDao.getAllOrdered().groupBy { it.docId }
        } ?: return null

        val localTargetCount = existingById.values.count { it.isArticle && it.location == location }
        val initialPages = maxOf(
            minInitialPages,
            (localTargetCount / ReaderApi.READWISE_PAGE_SIZE) + 1,
        ).coerceIn(1, MAX_CURSOR_REWALK_PAGES)

        fun wouldYieldNewTargetArticle(doc: ReaderApiDocument): Boolean {
            if (!reconciler.isArticleCandidate(doc)) return false
            val local = existingById[doc.id]
            if (local?.location == location) return false
            val pending = pendingByDoc[doc.id].orEmpty()
            val normalizedRemote = doc.copy(location = location)
            if (!shouldApplyLazyLocationBatchDoc(normalizedRemote, location, local, pending)) {
                return false
            }
            val pendingTypes = pending.mapTo(HashSet()) { it.mutationType }
            val resolvedLocation = when {
                MutationTypes.ARCHIVE_ARTICLE in pendingTypes -> DocumentLocations.ARCHIVE
                MutationTypes.MOVE_TO_LATER in pendingTypes -> DocumentLocations.LATER
                else -> location
            }
            return resolvedLocation == location
        }

        val firstPass = readerApi.listDocumentsBatch(
            location = location,
            updatedAfter = null,
            withHtmlContent = false,
            startCursor = null,
            maxPages = initialPages,
        )
        val combined = ArrayList<ReaderApiDocument>(firstPass.documents)
        var nextCursor = firstPass.nextPageCursor
        var totalPagesFetched = initialPages
        val seenCursors = HashSet<String>()
        if (nextCursor != null) {
            seenCursors.add(nextCursor)
        }

        // If non-article items (e.g. finished EPUBs in archive) or locally relocated items diluted
        // the page count so 0 new target articles were reached yet, advance up to MAX_STALE_CURSOR_EXTRA_PAGES.
        var extraPages = 0
        while (nextCursor != null &&
            totalPagesFetched < MAX_CURSOR_REWALK_PAGES &&
            extraPages < MAX_STALE_CURSOR_EXTRA_PAGES &&
            combined.none(::wouldYieldNewTargetArticle)
        ) {
            if (!isSessionValid(callerEpoch)) return null
            val extra = readerApi.listDocumentsBatch(
                location = location,
                updatedAfter = null,
                withHtmlContent = false,
                startCursor = nextCursor,
                maxPages = 1,
            )
            combined.addAll(extra.documents)
            val candidateNext = extra.nextPageCursor
                ?.trim()
                ?.takeIf { it.isNotEmpty() }
                ?.takeIf { seenCursors.add(it) }
            nextCursor = candidateNext
            totalPagesFetched++
            extraPages++
        }

        return ReaderPageBatch(
            documents = combined,
            nextPageCursor = nextCursor,
            reportedTotal = firstPass.reportedTotal,
        )
    }

    private fun shouldApplyLazyLocationBatchDoc(
        remoteDoc: ReaderApiDocument,
        targetLocation: String,
        local: ReaderDocumentEntity?,
        pending: List<OutboxMutationEntity>,
    ): Boolean {
        val hasPendingLocation = pending.any {
            it.mutationType == MutationTypes.ARCHIVE_ARTICLE ||
                it.mutationType == MutationTypes.MOVE_TO_LATER
        }
        if (local == null || local.location == targetLocation || hasPendingLocation) {
            return true
        }
        val remoteUpdatedMs = ReadwiseTimestamps.parseEpochMs(remoteDoc.updatedAt)
        val localBaselineMs = maxOf(local.remoteUpdatedAtMs, local.lastReadAtMs, local.sortTimestampMs)
        return if (localBaselineMs <= 0L) remoteUpdatedMs > 0L else remoteUpdatedMs > localBaselineMs
    }

    private fun minPositiveTimestamp(a: Long, b: Long): Long = when {
        a > 0L && b > 0L -> minOf(a, b)
        a > 0L -> a
        b > 0L -> b
        else -> Long.MAX_VALUE
    }

    private data class FeedPaginationSnapshot(
        val wasInitialized: Boolean,
        val startCursor: String?,
        val alreadyExhausted: Boolean,
        val knownDocIds: Set<String>,
        val localFeedArticleCount: Int,
    )

    suspend fun flushOutbox(): Boolean {
        val callerEpoch = authSessionEpoch.get()
        return withContext(ioDispatcher) {
            if (syncMutex.isLocked || !networkMonitor.isOnline) {
                return@withContext false
            }
            if (!ensureTokenOwnerAlignedBeforeSubOperation() || !isSessionValid(callerEpoch)) {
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
        if (!syncMutex.isLocked &&
            networkMonitor.isOnline &&
            ensureTokenOwnerAlignedBeforeSubOperation() &&
            isSessionValid(callerEpoch)
        ) {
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
                val existing = documentDao.getById(cleanId) ?: return@withLock
                val now = nowMs()
                val persistedProgress = if (existing.isDnfBook) existing.readingProgress else clamped
                documentDao.updateLocalProgress(
                    id = cleanId,
                    readingProgress = persistedProgress,
                    lastReadAtMs = now,
                )
                if (enqueueSync && !existing.isDoneBook) {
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
                var flushNeeded = false
                runInTransaction {
                    val allOutbox = outboxDao.getAllOrdered()
                    val pendingByDoc = allOutbox.groupBy { it.docId }
                    val existingById = if (candidateIds.isNotEmpty()) {
                        documentDao.getByIds(candidateIds).associateBy { it.id }
                    } else {
                        emptyMap()
                    }
                    val idsToMark = ArrayList<String>(candidateIds.size)
                    for (id in candidateIds) {
                        val existing = existingById[id] ?: continue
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
                        outboxDao.deleteByDocsAndTypes(
                            docIds = idsToMark,
                            types = listOf(MutationTypes.MARK_SEEN, MutationTypes.MARK_UNSEEN),
                        )
                        outboxDao.insertAll(
                            idsToMark.map { id ->
                                OutboxMutationEntity(
                                    docId = id,
                                    mutationType = MutationTypes.MARK_SEEN,
                                    payloadJson = "{}",
                                    createdAtMs = now,
                                )
                            },
                        )
                        flushNeeded = true
                    } else {
                        flushNeeded = allOutbox.isNotEmpty()
                    }
                }
                flushNeeded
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

    suspend fun saveExternalUrlToLater(rawUrl: String): Boolean {
        val normalizedUrl = resolveExternalHttpUrl(rawUrl) ?: return false
        val callerEpoch = authSessionEpoch.get()
        if (!isSessionValid(callerEpoch)) return false
        val syntheticDocId = buildSaveUrlOutboxDocId(normalizedUrl)
        val payloadJson = ReadwiseJson.encodeToString(
            SaveUrlMutationPayload.serializer(),
            SaveUrlMutationPayload(url = normalizedUrl),
        )
        return withContext(ioDispatcher) {
            val updatedArticles = outboxMutex.withLock {
                if (!isSessionValid(callerEpoch)) return@withLock null
                val now = nowMs()
                val matchingArticles = documentDao.getAll().filter {
                    it.isArticle && resolveExternalHttpUrl(it.sourceUrl) == normalizedUrl
                }
                if (matchingArticles.isNotEmpty()) {
                    outboxDao.deleteByDocAndTypes(
                        docId = syntheticDocId,
                        types = listOf(MutationTypes.SAVE_URL_TO_LATER),
                    )
                    val updatedList = ArrayList<ReaderDocumentEntity>(matchingArticles.size)
                    for (existing in matchingArticles) {
                        val hasValidLocal = downloadManager.hasValidLocalContent(existing)
                        val wasFeed = existing.location == DocumentLocations.FEED
                        val updated = existing.copy(
                            location = DocumentLocations.LATER,
                            isSeen = if (wasFeed) true else existing.isSeen,
                            isDownloaded = hasValidLocal,
                            localContentPath = if (hasValidLocal) existing.localContentPath else null,
                            sortTimestampMs = maxOf(now, existing.sortTimestampMs, existing.addedAtMs),
                        )
                        documentDao.upsert(updated)
                        if (wasFeed && !existing.isSeen) {
                            outboxProcessor.enqueueMutationLocked(
                                docId = existing.id,
                                replaceTypes = listOf(MutationTypes.MARK_SEEN, MutationTypes.MARK_UNSEEN),
                                mutationType = MutationTypes.MARK_SEEN,
                                createdAtMs = now,
                            )
                        }
                        outboxProcessor.enqueueMutationLocked(
                            docId = existing.id,
                            replaceTypes = listOf(MutationTypes.ARCHIVE_ARTICLE, MutationTypes.MOVE_TO_LATER),
                            mutationType = MutationTypes.MOVE_TO_LATER,
                            createdAtMs = now,
                        )
                        updatedList.add(updated)
                    }
                    updatedList
                } else {
                    outboxProcessor.enqueueMutationLocked(
                        docId = syntheticDocId,
                        replaceTypes = listOf(MutationTypes.SAVE_URL_TO_LATER),
                        mutationType = MutationTypes.SAVE_URL_TO_LATER,
                        payloadJson = payloadJson,
                        createdAtMs = now,
                    )
                    emptyList()
                }
            } ?: return@withContext false

            if (updatedArticles.isNotEmpty()) {
                for (updated in updatedArticles) {
                    if (isSessionValid(callerEpoch) &&
                        !downloadManager.hasValidLocalContent(updated) &&
                        networkMonitor.canDownload(wifiOnly = preferences.wifiOnlyDownloadsFlow.value)
                    ) {
                        runCatching {
                            downloadManager.downloadArticle(updated)
                        }.onFailure { if (it is CancellationException) throw it }
                    }
                }
            }
            flushOutboxIfIdle(callerEpoch)
            true
        }
    }

    private suspend fun reconcileNewlySavedLaterDocument(docId: String, callerEpoch: Long) {
        if (!isSessionValid(callerEpoch) || !networkMonitor.isOnline) return
        val canDownload = networkMonitor.canDownload(wifiOnly = preferences.wifiOnlyDownloadsFlow.value)
        val remoteDoc = readerApi.fetchDocumentById(
            docId = docId,
            withHtmlContent = canDownload,
        ) ?: return
        if (!reconciler.isArticleCandidate(remoteDoc) || !isSessionValid(callerEpoch)) return

        val reconciled = outboxMutex.withLock {
            if (!isSessionValid(callerEpoch)) return@withLock null
            val existing = documentDao.getById(docId)
            val pending = outboxDao.getAllOrdered().filter { it.docId == docId }
            val batch = reconciler.reconcileCatalogBatch(
                remoteArticles = listOf(remoteDoc.copy(location = DocumentLocations.LATER)),
                remoteEpubs = emptyList(),
                mcpBooks = null,
                existingById = if (existing != null) mapOf(docId to existing) else emptyMap(),
                pendingMutationsByDoc = if (pending.isEmpty()) emptyMap() else mapOf(docId to pending),
                feedCutoffMs = 0L,
            )
            val entity = batch.upserts.singleOrNull() ?: return@withLock null
            val adjusted = if (existing != null && existing.sortTimestampMs > entity.sortTimestampMs) {
                entity.copy(sortTimestampMs = existing.sortTimestampMs)
            } else {
                entity
            }
            if (existing != adjusted) {
                documentDao.upsert(adjusted)
            }
            adjusted
        } ?: return

        val preloadedHtml = remoteDoc.htmlContent?.takeIf { it.isNotBlank() }
        if (isSessionValid(callerEpoch) &&
            canDownload &&
            reconciled.location == DocumentLocations.LATER &&
            preloadedHtml != null &&
            !downloadManager.hasValidLocalContent(reconciled)
        ) {
            runCatching {
                downloadManager.downloadArticle(
                    doc = reconciled,
                    preloadedHtml = preloadedHtml,
                )
            }.onFailure { if (it is CancellationException) throw it }
        }
    }

    suspend fun setBookStatus(
        docId: String,
        status: BookStatus,
        preserveProgressOverride: Boolean? = null,
    ): ReaderDocumentEntity? {
        val callerEpoch = authSessionEpoch.get()
        val cleanId = docId.trim()
        if (cleanId.isEmpty() || !isSessionValid(callerEpoch)) return null
        return withContext(ioDispatcher) {
            val closedSession = if (
                (status == BookStatus.FINISHED ||
                    status == BookStatus.DID_NOT_FINISH ||
                    status == BookStatus.WANT_TO_READ) &&
                sessionTracker.activeDocId == cleanId
            ) {
                if (status == BookStatus.FINISHED) {
                    sessionTracker.closeSession(1f)
                } else {
                    sessionTracker.closeSession()
                }
            } else {
                null
            }

            val updatedEntity = outboxMutex.withLock {
                if (!isSessionValid(callerEpoch)) return@withLock null
                if (closedSession != null) {
                    outboxProcessor.enqueueMutationLocked(
                        docId = closedSession.docId,
                        replaceTypes = emptyList(),
                        mutationType = MutationTypes.CREATE_BOOK_SESSION,
                        payloadJson = ReadwiseJson.encodeToString(CompletedBookSession.serializer(), closedSession),
                    )
                }
                val existing = documentDao.getById(cleanId) ?: return@withLock null
                val now = nowMs()
                val shouldResetProgress = when (status) {
                    BookStatus.FINISHED -> true
                    BookStatus.READING -> preserveProgressOverride == false ||
                        (existing.isDoneBook && preserveProgressOverride != true)
                    BookStatus.WANT_TO_READ -> preserveProgressOverride == false ||
                        (existing.isFinishedBook && preserveProgressOverride != true)
                    BookStatus.DID_NOT_FINISH -> preserveProgressOverride == false
                }
                val targetProgress = when (status) {
                    BookStatus.FINISHED -> 1f
                    BookStatus.DID_NOT_FINISH, BookStatus.WANT_TO_READ -> if (shouldResetProgress) {
                        0f
                    } else {
                        (closedSession?.endProgress ?: existing.readingProgress).coerceIn(0f, 1f)
                    }
                    BookStatus.READING -> if (shouldResetProgress) 0f else existing.readingProgress.coerceIn(0f, 1f)
                }
                val keepLocalEpub = (status == BookStatus.READING || status == BookStatus.WANT_TO_READ) &&
                    downloadManager.hasValidLocalContent(existing)
                val nextLastReadAtMs = when (status) {
                    BookStatus.FINISHED, BookStatus.DID_NOT_FINISH, BookStatus.READING -> now
                    BookStatus.WANT_TO_READ -> if (existing.isDoneBook) now else existing.lastReadAtMs
                }
                val next = existing.copy(
                    location = status.targetLocation,
                    shelf = status.mcpShelf,
                    readingProgress = targetProgress,
                    isDownloaded = keepLocalEpub,
                    localContentPath = if (keepLocalEpub) existing.localContentPath else null,
                    lastReadAtMs = nextLastReadAtMs,
                    sortTimestampMs = maxOf(nextLastReadAtMs, existing.addedAtMs),
                )
                documentDao.upsert(next)

                val replaceTypes = buildList {
                    add(MutationTypes.SET_BOOK_STATUS)
                    add(MutationTypes.FINISH_BOOK)
                    add(MutationTypes.RESTART_BOOK)
                    if (shouldResetProgress) {
                        add(MutationTypes.UPDATE_PROGRESS)
                    }
                }
                val payload = SetBookStatusMutationPayload(
                    status = status,
                    targetProgress = targetProgress,
                    resetProgress = shouldResetProgress,
                    readwiseBookId = existing.readwiseBookId,
                    title = existing.title,
                    author = existing.author,
                    pageCount = existing.pageCount,
                )
                outboxProcessor.enqueueMutationLocked(
                    docId = cleanId,
                    replaceTypes = replaceTypes,
                    mutationType = MutationTypes.SET_BOOK_STATUS,
                    payloadJson = ReadwiseJson.encodeToString(SetBookStatusMutationPayload.serializer(), payload),
                    createdAtMs = now,
                )
                next
            } ?: return@withContext null

            if (!isSessionValid(callerEpoch)) return@withContext updatedEntity

            if (status == BookStatus.FINISHED || status == BookStatus.DID_NOT_FINISH) {
                downloadManager.pruneDocumentContent(cleanId, clearCover = false)
            } else if (status == BookStatus.READING &&
                !downloadManager.hasValidLocalContent(updatedEntity) &&
                networkMonitor.canDownload(wifiOnly = preferences.wifiOnlyDownloadsFlow.value)
            ) {
                runCatching {
                    downloadManager.downloadBookEpub(updatedEntity)
                }.onFailure { if (it is CancellationException) throw it }
            }

            flushOutboxIfIdle(callerEpoch)
            documentDao.getById(cleanId) ?: updatedEntity
        }
    }

    suspend fun markBookFinished(docId: String) {
        setBookStatus(docId, BookStatus.FINISHED)
    }

    suspend fun restartFinishedBook(docId: String) {
        setBookStatus(docId, BookStatus.READING, preserveProgressOverride = false)
    }

    suspend fun removeBookDownload(docId: String) {
        val callerEpoch = authSessionEpoch.get()
        val cleanId = docId.trim()
        if (cleanId.isEmpty() || !isSessionValid(callerEpoch)) return
        withContext(ioDispatcher) {
            if (!isSessionValid(callerEpoch)) return@withContext
            downloadManager.pruneDocumentContent(cleanId, clearCover = false)
        }
    }

    suspend fun setDocumentFavorite(docId: String, isFavorite: Boolean) {
        val callerEpoch = authSessionEpoch.get()
        val cleanId = docId.trim()
        if (cleanId.isEmpty() || !isSessionValid(callerEpoch)) return
        withContext(ioDispatcher) {
            val updated = outboxMutex.withLock {
                if (!isSessionValid(callerEpoch)) return@withLock false
                val existing = documentDao.getById(cleanId) ?: return@withLock false
                val updatedTags = ReadwiseTags.withFavoriteTag(
                    ReadwiseTags.decodeTagsJson(existing.tagsJson),
                    isFavorite,
                )
                val now = nowMs()
                documentDao.updateFavoriteState(
                    id = cleanId,
                    isFavorite = isFavorite,
                    tagsJson = ReadwiseTags.encodeTagsJson(updatedTags),
                )
                outboxProcessor.enqueueMutationLocked(
                    docId = cleanId,
                    replaceTypes = listOf(MutationTypes.SET_FAVORITE),
                    mutationType = MutationTypes.SET_FAVORITE,
                    payloadJson = ReadwiseJson.encodeToString(
                        SetFavoriteMutationPayload.serializer(),
                        SetFavoriteMutationPayload(
                            isFavorite = isFavorite,
                            fallbackTags = updatedTags,
                        ),
                    ),
                    createdAtMs = now,
                )
                true
            }
            if (updated) {
                flushOutboxIfIdle(callerEpoch)
            }
        }
    }

    private suspend fun purgeRemoteDeletedDocument(docId: String, callerEpoch: Long) {
        val purged = outboxMutex.withLock {
            if (!isSessionValid(callerEpoch)) return@withLock false
            outboxDao.deleteByDocId(docId)
            documentDao.deleteByIds(listOf(docId))
            true
        }
        if (!purged || !isSessionValid(callerEpoch)) return
        downloadManager.pruneDocumentContent(docId, clearCover = true)
        val allBookIds = documentDao.getAllBookIds().toHashSet()
        artworkRepository.pruneOrphanedCovers(allBookIds)
    }

    suspend fun downloadDocumentNow(docId: String): ReaderDocumentEntity? {
        val callerEpoch = authSessionEpoch.get()
        if (!isSessionValid(callerEpoch)) return null
        return withContext(ioDispatcher) {
            if (!isSessionValid(callerEpoch)) return@withContext null
            val doc = documentDao.getById(docId) ?: return@withContext null
            if (downloadManager.hasValidLocalContent(doc)) return@withContext doc
            if (!networkMonitor.isOnline) {
                throw IOException("No network connection")
            }
            try {
                downloadManager.downloadDocument(doc)
            } catch (err: RemoteDocumentDeletedException) {
                purgeRemoteDeletedDocument(docId, callerEpoch)
                throw err
            }
        }
    }

    suspend fun clearUnpinnedCache() = withContext(ioDispatcher) {
        val allDocs = documentDao.getAll()
        val pinnedIds = allDocs.filter(::isPinnedDocument).mapTo(HashSet()) { it.id }
        downloadManager.clearUnpinnedCache(pinnedIds)
    }

    private fun isPinnedDocument(doc: ReaderDocumentEntity): Boolean = when (doc.kind) {
        DocumentKinds.ARTICLE -> doc.location == DocumentLocations.LATER
        DocumentKinds.BOOK -> doc.resolvedBookStatus == BookStatus.READING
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
        downloadManager.invalidateActiveDownloads()
        sessionTracker.clearAndDiscard()
        booksMcpApi.clearSession()
        withContext(ioDispatcher) {
            syncMutex.withLock {
                archiveLoadMutex.withLock {
                    feedLoadMutex.withLock {
                        flushMutex.withLock {
                            outboxMutex.withLock {
                                authStore.clear()
                                runCatching { onSignOutCallback?.invoke() }
                                booksMcpApi.clearSession()
                                sessionTracker.clearAndDiscard()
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
        val uniqueEntities = entities.distinctBy { it.id }
        val pendingArticles = ArrayList<ReaderDocumentEntity>()
        val pendingBookDownloads = ArrayList<ReaderDocumentEntity>()

        for (entity in uniqueEntities) {
            when (entity.kind) {
                DocumentKinds.ARTICLE -> {
                    if (entity.location == DocumentLocations.LATER && !downloadManager.hasValidLocalContent(entity)) {
                        pendingArticles.add(entity)
                    }
                }

                DocumentKinds.BOOK -> {
                    val needsCover = entity.localCoverPath == null && !entity.coverUrl.isNullOrBlank()
                    val needsEpub = entity.resolvedBookStatus == BookStatus.READING &&
                        !downloadManager.hasValidLocalContent(entity)
                    if (needsCover || needsEpub) {
                        pendingBookDownloads.add(entity)
                    }
                }
            }
        }

        val downloadedBookIds = HashSet<String>()
        val purgedBookIds = HashSet<String>()
        val totalDownloadWork = pendingArticles.size + pendingBookDownloads.size
        if (totalDownloadWork > 0) {
            var completedWork = 0
            val downloadLabel = when {
                pendingArticles.isNotEmpty() && pendingBookDownloads.isNotEmpty() -> "Downloading articles & books…"
                pendingArticles.isNotEmpty() -> "Downloading Later articles…"
                else -> "Downloading Readwise books…"
            }

            _syncProgressFlow.value = SyncProgress(
                active = true,
                isInitialSync = isInitialSync,
                message = downloadLabel,
                completed = 0,
                total = totalDownloadWork,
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
                    total = totalDownloadWork,
                )
            }

            for (book in pendingBookDownloads) {
                if (!isSessionValid(callerEpoch) || !networkMonitor.canDownload(wifiOnly = preferences.wifiOnlyDownloadsFlow.value)) {
                    return
                }
                var bookPurged = false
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
                if (book.resolvedBookStatus == BookStatus.READING && !downloadManager.hasValidLocalContent(book)) {
                    val downloaded = try {
                        downloadManager.downloadDocument(
                            doc = book,
                            preloadedRawSourceUrl = preloadedRawUrlById[book.id],
                        )
                    } catch (err: CancellationException) {
                        throw err
                    } catch (_: RemoteDocumentDeletedException) {
                        purgeRemoteDeletedDocument(book.id, callerEpoch)
                        purgedBookIds.add(book.id)
                        bookPurged = true
                        null
                    } catch (_: Throwable) {
                        null
                    }
                    if (!bookPurged && downloaded?.seriesMetadataScanned == true) {
                        downloadedBookIds.add(book.id)
                    }
                }
                completedWork++
                _syncProgressFlow.value = SyncProgress(
                    active = true,
                    isInitialSync = isInitialSync,
                    message = downloadLabel,
                    completed = completedWork,
                    total = totalDownloadWork,
                )
            }
        }

        val pendingSeriesScans = uniqueEntities.filter { entity ->
            entity.isBook &&
                !entity.seriesMetadataScanned &&
                entity.id !in downloadedBookIds &&
                entity.id !in purgedBookIds
        }
        if (pendingSeriesScans.isNotEmpty()) {
            var scannedWork = 0
            val totalScanWork = pendingSeriesScans.size
            val seriesLabel = "Scanning book series…"
            _syncProgressFlow.value = SyncProgress(
                active = true,
                isInitialSync = isInitialSync,
                message = seriesLabel,
                completed = 0,
                total = totalScanWork,
            )

            for (book in pendingSeriesScans) {
                if (!isSessionValid(callerEpoch) || !networkMonitor.canDownload(wifiOnly = preferences.wifiOnlyDownloadsFlow.value)) {
                    return
                }
                val current = documentDao.getById(book.id) ?: continue
                if (!current.seriesMetadataScanned) {
                    if (downloadManager.hasValidLocalContent(current)) {
                        runCatching {
                            downloadManager.scanLocalBookSeriesMetadata(current)
                        }.onFailure { if (it is CancellationException) throw it }
                    } else {
                        runCatching {
                            downloadManager.sniffRemoteBookSeriesMetadata(
                                doc = current,
                                preloadedRawSourceUrl = preloadedRawUrlById[book.id],
                            )
                        }.onFailure { if (it is CancellationException) throw it }
                    }
                }
                scannedWork++
                _syncProgressFlow.value = SyncProgress(
                    active = true,
                    isInitialSync = isInitialSync,
                    message = seriesLabel,
                    completed = scannedWork,
                    total = totalScanWork,
                )
            }
        }
    }

    companion object {
        const val FEED_SYNC_WINDOW_MS = 30L * 24L * 3_600_000L
        const val INITIAL_ARCHIVE_SYNC_PAGES = 2
        const val LOAD_MORE_ARCHIVE_PAGES = 1
        const val LOAD_MORE_FEED_PAGES = 1
        const val MAX_FEED_CATCHUP_PAGES = 5
        const val UNPINNED_CACHE_TTL_MS = 7L * 24L * 3_600_000L
        const val MAX_UNPINNED_CACHED_DOCS = 25
        private const val DEFAULT_MAX_LIST_PAGES = 50
        private const val MAX_CURSOR_REWALK_PAGES = 50
        private const val MAX_STALE_CURSOR_EXTRA_PAGES = 3
        private const val FULL_SYNC_INTERVAL_MS = 24L * 3_600_000L
        private const val INCREMENTAL_OVERLAP_MS = 120_000L
        private const val HEX_CHARS = "0123456789abcdef"

        internal fun hashSessionToken(rawToken: String?): String? {
            val cleaned = rawToken?.let(TokenStorage::sanitizeToken)?.takeIf { it.isNotBlank() }
                ?: return null
            return sha256Hex(cleaned)
        }

        internal fun buildSaveUrlOutboxDocId(normalizedUrl: String): String =
            "save_url:${sha256Hex(normalizedUrl)}"

        private fun sha256Hex(input: String): String {
            val digest = MessageDigest.getInstance("SHA-256")
                .digest(input.toByteArray(StandardCharsets.UTF_8))
            return buildString(digest.size * 2) {
                for (b in digest) {
                    val v = b.toInt() and 0xFF
                    append(HEX_CHARS[v ushr 4])
                    append(HEX_CHARS[v and 0x0F])
                }
            }
        }
    }
}
