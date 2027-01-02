package com.epod.reader.data.sync

import com.epod.eink.system.NetworkMonitor
import com.epod.reader.backends.api.BackendRegistry
import com.epod.reader.backends.api.capabilitiesFor
import com.epod.reader.backends.auth.AccountStore
import com.epod.reader.backends.auth.TabSyncStateStore
import com.epod.reader.backends.common.SharedJson
import com.epod.reader.backends.model.AccountId
import com.epod.reader.backends.model.AccountRecord
import com.epod.reader.backends.model.BackendException
import com.epod.reader.backends.model.RemoteProgressState
import com.epod.reader.backends.model.TabSlot
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Job
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import com.epod.reader.data.content.ContentDownloadManager
import com.epod.reader.data.content.MonochromeArtworkRepository
import com.epod.reader.data.db.BookStatus
import com.epod.reader.data.db.DocumentKinds
import com.epod.reader.data.db.DocumentLocations
import com.epod.reader.data.db.FeedDirectoryDao
import com.epod.reader.data.db.MutationTypes
import com.epod.reader.data.db.OutboxDao
import com.epod.reader.data.db.ReaderDocumentDao
import com.epod.reader.data.db.ReaderDocumentEntity
import com.epod.reader.data.favicon.FaviconCacheRepository
import com.epod.reader.data.prefs.AppPreferences
import com.epod.reader.data.prefs.CompletedBookSession
import com.epod.reader.data.prefs.ReadingSessionTracker

/**
 * Owns outbox flushes, reading progress & book status/session mutations, on-demand downloads,
 * cache clears, tab disconnect / account sign-out, and remote-deleted cleanup.
 * Preserves lock order: `tabSync -> tabFlush -> outboxDb`.
 */
internal class BookAndAccountMutationDelegate(
    private val accountStore: AccountStore,
    private val backendRegistry: BackendRegistry,
    private val tabSyncStateStore: TabSyncStateStore,
    private val documentDao: ReaderDocumentDao,
    private val outboxDao: OutboxDao,
    private val downloadManager: ContentDownloadManager,
    private val artworkRepository: MonochromeArtworkRepository,
    private val preferences: AppPreferences,
    private val networkMonitor: NetworkMonitor,
    private val sessionTracker: ReadingSessionTracker,
    private val outboxProcessor: SyncOutboxProcessor,
    private val outboxDbMutex: Mutex,
    private val tabSyncMutexes: Map<TabSlot, Mutex>,
    private val tabFlushMutexes: Map<TabSlot, Mutex>,
    private val tabEpochs: Map<TabSlot, AtomicLong>,
    private val activeTabJobs: ConcurrentHashMap<TabSlot, Job>,
    private val ioDispatcher: CoroutineDispatcher,
    private val nowMs: () -> Long,
    private val runInTransaction: suspend (suspend () -> Unit) -> Unit,
    private val isTabValid: (TabSlot, Long, AccountId) -> Boolean,
    private val isTabBoundToAccount: (TabSlot, Long, AccountId) -> Boolean,
    private val markNeedsReauthIfCurrent: suspend (TabSlot, Long, AccountRecord) -> Boolean,
    private val updateTabStatus: (TabSlot, (TabSyncStatus) -> TabSyncStatus) -> Unit,
    private val flushOutboxIfIdleForTab: suspend (TabSlot, Long, AccountId) -> Boolean,
    private val onFeedDisconnected: (() -> Unit)?,
    private val onAllTabsDisconnected: (() -> Unit)?,
    private val faviconCacheRepository: FaviconCacheRepository? = null,
    private val activeFaviconPrefetchJobs: ConcurrentHashMap<TabSlot, Job> = ConcurrentHashMap(),
    private val onFeedBackfillInvalidateAndJoin: (suspend () -> Unit)? = null,
    private val onOutboxPending: ((minLatencyMs: Long) -> Unit)? = null,
    private val onOutboxEmpty: (() -> Unit)? = null,
    private val onBooksDisconnected: (suspend () -> Unit)? = null,
    private val onBookPurged: (suspend (String) -> Unit)? = null,
    private val feedDirectoryDao: FeedDirectoryDao? = null,
) {
    suspend fun flushOutboxForTab(
        tab: TabSlot,
        manageBackgroundJob: Boolean = true,
    ): Boolean = withContext(ioDispatcher) {
        val callerEpoch = tabEpochs.getValue(tab).get()
        val accountId = accountStore.bindingFor(tab) ?: return@withContext false
        if (!isTabValid(tab, callerEpoch, accountId)) {
            return@withContext false
        }
        val hasPendingForTab = outboxDbMutex.withLock {
            outboxDao.getOrderedForTab(tab.name).any { it.accountId == accountId.value }
        }
        if (!networkMonitor.isOnline) {
            if (manageBackgroundJob && hasPendingForTab) {
                onOutboxPending?.invoke(0L)
            }
            return@withContext false
        }
        if (manageBackgroundJob && hasPendingForTab) {
            onOutboxPending?.invoke(OutboxFlushScheduler.DEFAULT_SAFETY_LATENCY_MS)
        }
        val outcome = outboxProcessor.flushPendingOutboxForTab(tab)
        if (outcome.unauthorized) {
            if (isTabBoundToAccount(tab, callerEpoch, accountId)) {
                updateTabStatus(tab) {
                    it.copy(needsReauth = true, errorMessage = outcome.lastErrorMessage)
                }
            }
        } else if (!outcome.allSucceeded && outcome.lastErrorMessage != null &&
            isTabBoundToAccount(tab, callerEpoch, accountId)
        ) {
            updateTabStatus(tab) { it.copy(errorMessage = outcome.lastErrorMessage) }
        }
        if (manageBackgroundJob) {
            val remainingEmpty = outboxDbMutex.withLock { outboxDao.getAllOrdered().isEmpty() }
            if (remainingEmpty) {
                onOutboxEmpty?.invoke()
            } else if (!outcome.allSucceeded && !outcome.unauthorized) {
                onOutboxPending?.invoke(0L)
            }
        }
        outcome.allSucceeded
    }

    suspend fun flushOutbox(manageBackgroundJob: Boolean = true): Boolean = withContext(ioDispatcher) {
        if (!networkMonitor.isOnline) {
            if (manageBackgroundJob) {
                val hasPending = outboxDbMutex.withLock { outboxDao.getAllOrdered().isNotEmpty() }
                if (hasPending) {
                    onOutboxPending?.invoke(0L)
                }
            }
            return@withContext false
        }
        var allOk = true
        for (tab in TabSlot.entries) {
            if (accountStore.bindingFor(tab) != null) {
                if (!flushOutboxForTab(tab, manageBackgroundJob = manageBackgroundJob)) {
                    allOk = false
                }
            }
        }
        if (manageBackgroundJob && outboxDbMutex.withLock { outboxDao.getAllOrdered().isEmpty() }) {
            onOutboxEmpty?.invoke()
        }
        allOk
    }

    suspend fun recordReadingProgress(
        docId: String,
        progress: Float,
        enqueueSync: Boolean,
    ) {
        val cleanId = docId.trim()
        val clamped = progress.takeIf { it.isFinite() }?.coerceIn(0f, 1f) ?: return
        if (cleanId.isEmpty()) return
        withContext(ioDispatcher) {
            val enqueuedSync = outboxDbMutex.withLock {
                val existing = documentDao.getById(cleanId) ?: return@withLock false
                val tab = existing.resolvedTabSlot
                val accountId = AccountId(existing.accountId)
                val callerEpoch = tabEpochs.getValue(tab).get()
                if (!isTabBoundToAccount(tab, callerEpoch, accountId)) return@withLock false
                val account = accountStore.accountFor(accountId) ?: return@withLock false
                val supportsProgress = backendRegistry.capabilitiesFor(account, tab)
                    .supportsRemoteProgressSync

                val now = nowMs()
                val persistedProgress = if (existing.isDnfBook) existing.readingProgress else clamped
                val progressChanged = kotlin.math.abs(persistedProgress - existing.readingProgress) >=
                    PROGRESS_CHANGE_EPSILON
                if (!progressChanged && !enqueueSync) {
                    return@withLock false
                }
                var enqueued = false
                runInTransaction {
                    if (progressChanged) {
                        documentDao.updateLocalProgress(
                            id = cleanId,
                            readingProgress = persistedProgress,
                            lastReadAtMs = now,
                        )
                    }
                    if (enqueueSync && supportsProgress && !existing.isDoneBook) {
                        val mutationTimestampMs = if (progressChanged) {
                            now
                        } else {
                            existing.lastReadAtMs.takeIf { it > 0L } ?: now
                        }
                        outboxProcessor.enqueueMutationLocked(
                            tabSlot = tab,
                            accountId = accountId,
                            docId = cleanId,
                            replaceTypes = listOf(MutationTypes.UPDATE_PROGRESS),
                            mutationType = MutationTypes.UPDATE_PROGRESS,
                            payloadJson = SharedJson.json.encodeToString(
                                ProgressMutationPayload.serializer(),
                                ProgressMutationPayload(clamped),
                            ),
                            createdAtMs = mutationTimestampMs,
                        )
                        enqueued = true
                    }
                }
                enqueued
            }
            if (enqueuedSync && !networkMonitor.isOnline) {
                onOutboxPending?.invoke(0L)
            }
        }
    }

    suspend fun fetchRemoteBookProgress(docId: String): RemoteProgressState? {
        val cleanId = docId.trim()
        if (cleanId.isEmpty() || !networkMonitor.isOnline) return null
        return withContext(ioDispatcher) {
            val context = outboxDbMutex.withLock {
                val local = documentDao.getById(cleanId) ?: return@withLock null
                if (!local.isBook || local.isDoneBook || local.resolvedTabSlot != TabSlot.BOOKS) {
                    return@withLock null
                }
                val accountId = AccountId(local.accountId)
                val callerEpoch = tabEpochs.getValue(TabSlot.BOOKS).get()
                if (!isTabValid(TabSlot.BOOKS, callerEpoch, accountId)) {
                    return@withLock null
                }
                val account = accountStore.accountFor(accountId) ?: return@withLock null
                if (!backendRegistry.capabilitiesFor(account, TabSlot.BOOKS).supportsRemoteProgressSync) {
                    return@withLock null
                }
                val booksBackend = runCatching {
                    backendRegistry.providerFor(account.provider).booksBackend()
                }.getOrNull() ?: return@withLock null
                Triple(local.remoteId, account, Pair(callerEpoch, booksBackend))
            } ?: return@withContext null

            val (remoteDocId, account, epochAndBackend) = context
            val (callerEpoch, booksBackend) = epochAndBackend

            // Flush any queued local book mutations first so a newer local offline edit is not
            // shadowed by stale remote state (and an older offline edit yields to remote).
            val flushedOk = flushOutboxForTab(TabSlot.BOOKS, manageBackgroundJob = true)
            if (!flushedOk || !isTabValid(TabSlot.BOOKS, callerEpoch, account.id) || !networkMonitor.isOnline) {
                return@withContext null
            }
            val hasRemainingProgressOrStatusMutation = outboxDbMutex.withLock {
                outboxDao.getByDocIds(listOf(cleanId)).any { mutation ->
                    mutation.tabSlot == TabSlot.BOOKS.name && (
                        mutation.mutationType == MutationTypes.UPDATE_PROGRESS ||
                            mutation.mutationType == MutationTypes.SET_BOOK_STATUS ||
                            mutation.mutationType == MutationTypes.RESTART_BOOK ||
                            mutation.mutationType == MutationTypes.FINISH_BOOK
                        )
                }
            }
            if (hasRemainingProgressOrStatusMutation) {
                return@withContext null
            }

            val remoteBook = try {
                booksBackend.fetchBookMetadata(account = account, remoteDocId = remoteDocId)
            } catch (err: CancellationException) {
                throw err
            } catch (err: BackendException.Unauthorized) {
                if (markNeedsReauthIfCurrent(TabSlot.BOOKS, callerEpoch, account)) {
                    updateTabStatus(TabSlot.BOOKS) {
                        it.copy(
                            needsReauth = true,
                            errorMessage = err.message ?: "${account.provider.displayName} sign-in required",
                        )
                    }
                }
                null
            } catch (_: BackendException) {
                null
            } catch (_: IOException) {
                null
            } ?: return@withContext null

            if (!isTabValid(TabSlot.BOOKS, callerEpoch, account.id)) {
                return@withContext null
            }
            val remoteProgress = remoteBook.readingProgress
                .takeIf { it.isFinite() }
                ?.coerceIn(0f, 1f)
                ?: return@withContext null
            RemoteProgressState(
                readingProgress = remoteProgress,
                remoteUpdatedAtMs = remoteBook.remoteUpdatedAtMs.coerceAtLeast(0L),
            )
        }
    }

    suspend fun adoptRemoteReadingProgress(
        docId: String,
        progress: Float,
        remoteUpdatedAtMs: Long,
    ) {
        val cleanId = docId.trim()
        val clamped = progress.takeIf { it.isFinite() }?.coerceIn(0f, 1f) ?: return
        if (cleanId.isEmpty()) return
        withContext(ioDispatcher) {
            val shouldNotifyEmptyOutbox = outboxDbMutex.withLock {
                val existing = documentDao.getById(cleanId) ?: return@withLock false
                if (!existing.isBook || existing.isDoneBook || existing.resolvedTabSlot != TabSlot.BOOKS) {
                    return@withLock false
                }
                val accountId = AccountId(existing.accountId)
                val callerEpoch = tabEpochs.getValue(TabSlot.BOOKS).get()
                if (!isTabBoundToAccount(TabSlot.BOOKS, callerEpoch, accountId)) {
                    return@withLock false
                }
                val now = nowMs()
                val safeRemoteTs = remoteUpdatedAtMs.coerceAtLeast(0L)
                val effectiveReadMs = maxOf(existing.lastReadAtMs, safeRemoteTs, now)
                val promoteFromWtr = existing.resolvedBookStatus == BookStatus.WANT_TO_READ && clamped > 0f
                val hadPendingForDoc = outboxDao.getByDocIds(listOf(cleanId)).any {
                    it.tabSlot == TabSlot.BOOKS.name && it.mutationType == MutationTypes.UPDATE_PROGRESS
                }
                runInTransaction {
                    if (hadPendingForDoc) {
                        outboxDao.deleteByDocsAndTypesForTab(
                            tabSlot = TabSlot.BOOKS.name,
                            docIds = listOf(cleanId),
                            types = listOf(MutationTypes.UPDATE_PROGRESS),
                        )
                    }
                    documentDao.upsert(
                        existing.copy(
                            location = if (promoteFromWtr) DocumentLocations.LATER else existing.location,
                            shelf = if (promoteFromWtr) BookStatus.READING.mcpShelf else existing.shelf,
                            readingProgress = clamped,
                            remoteUpdatedAtMs = maxOf(existing.remoteUpdatedAtMs, safeRemoteTs),
                            lastReadAtMs = effectiveReadMs,
                            sortTimestampMs = maxOf(existing.sortTimestampMs, effectiveReadMs, existing.addedAtMs),
                        ),
                    )
                }
                hadPendingForDoc && outboxDao.getAllOrdered().isEmpty()
            }
            if (shouldNotifyEmptyOutbox) {
                onOutboxEmpty?.invoke()
            }
        }
    }

    suspend fun recordCompletedSession(session: CompletedBookSession) {
        val callerEpoch = tabEpochs.getValue(TabSlot.BOOKS).get()
        val accountId = accountStore.bindingFor(TabSlot.BOOKS) ?: return
        val account = accountStore.accountFor(accountId) ?: return
        if (!backendRegistry.capabilitiesFor(account, TabSlot.BOOKS).supportsReadingSessions) {
            return
        }
        withContext(ioDispatcher) {
            val enqueued = outboxDbMutex.withLock {
                if (!isTabBoundToAccount(TabSlot.BOOKS, callerEpoch, accountId)) return@withLock false
                outboxProcessor.enqueueMutationLocked(
                    tabSlot = TabSlot.BOOKS,
                    accountId = accountId,
                    docId = session.docId,
                    replaceTypes = emptyList(),
                    mutationType = MutationTypes.CREATE_BOOK_SESSION,
                    payloadJson = SharedJson.json.encodeToString(CompletedBookSession.serializer(), session),
                )
                true
            }
            if (enqueued) {
                flushOutboxIfIdleForTab(TabSlot.BOOKS, callerEpoch, accountId)
            }
        }
    }

    suspend fun setBookStatus(
        docId: String,
        status: BookStatus,
        preserveProgressOverride: Boolean?,
    ): ReaderDocumentEntity? {
        val cleanId = docId.trim()
        if (cleanId.isEmpty()) return null
        val accountId = accountStore.bindingFor(TabSlot.BOOKS) ?: return null
        val callerEpoch = tabEpochs.getValue(TabSlot.BOOKS).get()
        if (!isTabBoundToAccount(TabSlot.BOOKS, callerEpoch, accountId)) return null
        val account = accountStore.accountFor(accountId) ?: return null
        val supportsSessions = backendRegistry.capabilitiesFor(account, TabSlot.BOOKS).supportsReadingSessions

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

            val updatedEntity = outboxDbMutex.withLock {
                if (!isTabBoundToAccount(TabSlot.BOOKS, callerEpoch, accountId)) return@withLock null
                var nextEntity: ReaderDocumentEntity? = null
                runInTransaction {
                    if (supportsSessions && closedSession != null) {
                        outboxProcessor.enqueueMutationLocked(
                            tabSlot = TabSlot.BOOKS,
                            accountId = accountId,
                            docId = closedSession.docId,
                            replaceTypes = emptyList(),
                            mutationType = MutationTypes.CREATE_BOOK_SESSION,
                            payloadJson = SharedJson.json.encodeToString(
                                CompletedBookSession.serializer(),
                                closedSession,
                            ),
                        )
                    }
                    val existing = documentDao.getById(cleanId) ?: return@runInTransaction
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
                        remoteBookId = existing.remoteBookId,
                        title = existing.title,
                        author = existing.author,
                        pageCount = existing.pageCount,
                    )
                    outboxProcessor.enqueueMutationLocked(
                        tabSlot = TabSlot.BOOKS,
                        accountId = accountId,
                        docId = cleanId,
                        replaceTypes = replaceTypes,
                        mutationType = MutationTypes.SET_BOOK_STATUS,
                        payloadJson = SharedJson.json.encodeToString(SetBookStatusMutationPayload.serializer(), payload),
                        createdAtMs = now,
                    )
                    nextEntity = next
                }
                nextEntity
            } ?: return@withContext null

            if (!isTabBoundToAccount(TabSlot.BOOKS, callerEpoch, accountId)) return@withContext updatedEntity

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

            flushOutboxIfIdleForTab(TabSlot.BOOKS, callerEpoch, accountId)
            documentDao.getById(cleanId) ?: updatedEntity
        }
    }

    suspend fun removeBookDownload(docId: String) {
        val cleanId = docId.trim()
        if (cleanId.isEmpty()) return
        val callerEpoch = tabEpochs.getValue(TabSlot.BOOKS).get()
        val accountId = accountStore.bindingFor(TabSlot.BOOKS) ?: return
        withContext(ioDispatcher) {
            if (!isTabBoundToAccount(TabSlot.BOOKS, callerEpoch, accountId)) return@withContext
            downloadManager.pruneDocumentContent(cleanId, clearCover = false)
        }
    }

    suspend fun downloadDocumentNow(
        docId: String,
        downloadInlineImages: Boolean = true,
    ): ReaderDocumentEntity? {
        return withContext(ioDispatcher) {
            val doc = documentDao.getById(docId) ?: return@withContext null
            val tab = doc.resolvedTabSlot
            val accountId = AccountId(doc.accountId)
            val callerEpoch = tabEpochs.getValue(tab).get()
            if (!isTabBoundToAccount(tab, callerEpoch, accountId)) return@withContext null
            if (downloadManager.hasValidLocalContent(doc)) return@withContext doc
            if (!networkMonitor.isOnline) {
                throw IOException("No network connection")
            }
            try {
                downloadManager.downloadDocument(
                    doc = doc,
                    downloadInlineImages = downloadInlineImages,
                )
            } catch (err: BackendException.Deleted) {
                purgeRemoteDeletedDocument(docId, tab, callerEpoch, accountId)
                throw err
            }
        }
    }

    suspend fun clearUnpinnedCache() = withContext(ioDispatcher) {
        val pinnedIds = documentDao.getPinnedDocIds().toHashSet()
        downloadManager.clearUnpinnedCache(pinnedIds)
        faviconCacheRepository?.clearFailureMarkers()
        pruneOrphanedFaviconsSnapshot(
            faviconCacheRepository = faviconCacheRepository,
            outboxDbMutex = outboxDbMutex,
        ) {
            documentDao.getByTab(TabSlot.LATER.name).filter {
                it.location == DocumentLocations.LATER && it.kind == DocumentKinds.ARTICLE
            }
        }
    }

    suspend fun disconnectTab(tab: TabSlot) {
        disconnectTabInternal(tab = tab, notifyAllTabsDisconnected = true)
    }

    suspend fun signOutAccount(accountId: AccountId): Set<TabSlot> {
        val disconnectedTabs = LinkedHashSet<TabSlot>()
        val boundTabs = TabSlot.entries.filter { accountStore.bindingFor(it) == accountId }
        for (tab in boundTabs) {
            disconnectTabInternal(
                tab = tab,
                notifyAllTabsDisconnected = false,
                expectedAccountId = accountId,
            )
            disconnectedTabs.add(tab)
        }
        val removedProvider = accountStore.accountFor(accountId)?.provider
        if (removedProvider != null) {
            runCatching { backendRegistry.providerFor(removedProvider).booksBackend()?.clearSessionCache(accountId) }
        }
        val additionalBoundTabs = accountStore.removeAccount(accountId)
        for (tab in additionalBoundTabs) {
            if (tab !in disconnectedTabs) {
                disconnectTabInternal(
                    tab = tab,
                    notifyAllTabsDisconnected = false,
                    expectedAccountId = accountId,
                )
                disconnectedTabs.add(tab)
            }
        }
        if (!accountStore.hasAnyConfiguredTab()) {
            downloadManager.clearAnimatedMediaCache()
            downloadManager.clearViewerImageCache()
            onAllTabsDisconnected?.invoke()
        }
        return disconnectedTabs
    }

    private suspend fun disconnectTabInternal(
        tab: TabSlot,
        notifyAllTabsDisconnected: Boolean,
        expectedAccountId: AccountId? = null,
    ) {
        val prevAccountId = expectedAccountId ?: accountStore.bindingFor(tab)
        tabEpochs.getValue(tab).incrementAndGet()
        if (tab == TabSlot.FEED) {
            onFeedBackfillInvalidateAndJoin?.invoke()
        }
        downloadManager.invalidateTabDownloads(tab)
        activeTabJobs.remove(tab)?.cancel()
        activeFaviconPrefetchJobs.remove(tab)?.cancel()

        withContext(ioDispatcher) {
            tabSyncMutexes.getValue(tab).withLock {
                tabFlushMutexes.getValue(tab).withLock {
                    var skippedDueToRebind = false
                    val idsToDelete = outboxDbMutex.withLock {
                        val liveBinding = accountStore.bindingFor(tab)
                        if (liveBinding != null && liveBinding != prevAccountId) {
                            skippedDueToRebind = true
                            return@withLock emptyList<String>()
                        }
                        val ids = documentDao.getIdsByTab(tab.name)
                        documentDao.deleteByTab(tab.name)
                        outboxDao.deleteByTab(tab.name)
                        tabSyncStateStore.clear(tab)
                        if (tab == TabSlot.FEED) {
                            feedDirectoryDao?.clearAll()
                            preferences.clearFeedNavigationState()
                        }
                        if (tab == TabSlot.LATER) {
                            preferences.setLastReadLaterArticleId(null)
                        }
                        if (tab == TabSlot.BOOKS) {
                            sessionTracker.clearAndDiscard()
                            preferences.persistedBookSessionJson = null
                            preferences.setLastReadBookId(null)
                            if (prevAccountId != null) {
                                val prov = accountStore.accountFor(prevAccountId)?.provider
                                if (prov != null) {
                                    runCatching {
                                        backendRegistry.providerFor(prov).booksBackend()?.clearSessionCache(prevAccountId)
                                    }
                                }
                            }
                        }
                        if (prevAccountId != null && liveBinding == prevAccountId) {
                            accountStore.unbindTab(tab)
                        }
                        ids
                    }
                    if (skippedDueToRebind) {
                        return@withLock
                    }

                    if (tab == TabSlot.FEED) {
                        runCatching { onFeedDisconnected?.invoke() }
                    }

                    for (id in idsToDelete) {
                        downloadManager.deleteDocumentLocalFilesIf(id) {
                            outboxDbMutex.withLock { documentDao.getById(id) == null }
                        }
                    }
                    downloadManager.clearViewerImageCache()
                    if (tab == TabSlot.BOOKS) {
                        artworkRepository.pruneOrphanedCovers(documentDao.getAllBookIds().toHashSet())
                        runCatching { onBooksDisconnected?.invoke() }
                            .onFailure { if (it is CancellationException) throw it }
                    } else if (tab == TabSlot.FEED || tab == TabSlot.LATER) {
                        downloadManager.clearAnimatedMediaCache()
                        pruneOrphanedFaviconsSnapshot(
                            faviconCacheRepository = faviconCacheRepository,
                            outboxDbMutex = outboxDbMutex,
                            loadActiveSubscriptions = { feedDirectoryDao?.getAllSubscriptions().orEmpty() },
                            providerIdByAccountId = accountStore.accountsFlow.value.associate { it.id.value to it.provider.id },
                        ) {
                            documentDao.getAll()
                        }
                    }

                    updateTabStatus(tab) {
                        TabSyncStatus(tab = tab)
                    }
                }
            }
            if (notifyAllTabsDisconnected && !accountStore.hasAnyConfiguredTab()) {
                downloadManager.clearAnimatedMediaCache()
                downloadManager.clearViewerImageCache()
                onAllTabsDisconnected?.invoke()
            }
        }
    }

    suspend fun purgeRemoteDeletedDocument(
        docId: String,
        tab: TabSlot,
        callerEpoch: Long,
        accountId: AccountId,
    ) {
        val purged = outboxDbMutex.withLock {
            if (!isTabBoundToAccount(tab, callerEpoch, accountId)) return@withLock false
            outboxDao.deleteByDocId(docId)
            documentDao.deleteByIdsForTab(tab.name, listOf(docId))
            true
        }
        if (!purged || !isTabBoundToAccount(tab, callerEpoch, accountId)) return
        downloadManager.deleteDocumentLocalFilesIf(docId) {
            outboxDbMutex.withLock { documentDao.getById(docId) == null }
        }
        if (tab == TabSlot.BOOKS) {
            artworkRepository.pruneOrphanedCovers(documentDao.getAllBookIds().toHashSet())
            runCatching { onBookPurged?.invoke(docId) }
                .onFailure { if (it is CancellationException) throw it }
        } else if (tab == TabSlot.FEED || tab == TabSlot.LATER) {
            pruneOrphanedFaviconsSnapshot(
                faviconCacheRepository = faviconCacheRepository,
                outboxDbMutex = outboxDbMutex,
                loadActiveSubscriptions = { feedDirectoryDao?.getAllSubscriptions().orEmpty() },
                providerIdByAccountId = accountStore.stateFlow.value.accounts.associate { it.id.value to it.provider.id },
            ) {
                documentDao.getAll()
            }
        }
    }

    companion object {
        private const val PROGRESS_CHANGE_EPSILON = 1e-5f
    }
}
