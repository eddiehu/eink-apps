package com.epod.reader.data

import com.epod.eink.system.NetworkMonitor
import com.epod.reader.backends.api.BackendRegistry
import com.epod.reader.backends.api.capabilitiesFor
import com.epod.reader.backends.auth.AccountStore
import com.epod.reader.backends.auth.TabSyncStateStore
import com.epod.reader.backends.common.SharedJson
import com.epod.reader.backends.common.resolveExternalHttpUrl
import com.epod.reader.backends.model.AccountId
import com.epod.reader.backends.model.AccountRecord
import com.epod.reader.backends.model.BackendException
import com.epod.reader.backends.model.NormalizedArticleLocation
import com.epod.reader.backends.model.NormalizedDocument
import com.epod.reader.backends.model.RemoteProgressState
import com.epod.reader.backends.model.TabSlot
import com.epod.reader.backends.model.buildLocalDocId
import com.epod.reader.backends.model.buildSaveUrlOutboxDocId
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Job
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/**
 * Owns local-first document mutations, outbox flushes, full-article downloads, tab disconnect,
 * and remote-deleted cleanup for [SyncCoordinator].
 */
internal class SyncMutationDelegate(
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
    private val reconciler: CatalogReconciler,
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
    private val markNeedsReauthIfCurrent: suspend (TabSlot, Long, AccountRecord) -> Boolean = { tab, epoch, acc ->
        if (isTabBoundToAccount(tab, epoch, acc.id) &&
            accountStore.accountFor(acc.id)?.credentials == acc.credentials
        ) {
            accountStore.markNeedsReauth(acc.id, true)
            true
        } else {
            false
        }
    },
    private val updateTabStatus: (TabSlot, (TabSyncStatus) -> TabSyncStatus) -> Unit,
    private val flushOutboxIfIdleForTab: suspend (TabSlot, Long, AccountId) -> Boolean,
    private val onFeedDisconnected: (() -> Unit)?,
    private val onAllTabsDisconnected: (() -> Unit)?,
    private val faviconCacheRepository: FaviconCacheRepository? = null,
    private val activeFaviconPrefetchJobs: ConcurrentHashMap<TabSlot, Job> = ConcurrentHashMap(),
    private val onFeedUnseenConsumed: (() -> Unit)? = null,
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

    suspend fun markArticlesSeen(
        docIds: Collection<String>,
        flushImmediately: Boolean,
    ) {
        val callerEpoch = tabEpochs.getValue(TabSlot.FEED).get()
        val accountId = accountStore.bindingFor(TabSlot.FEED) ?: return
        val candidateIds = docIds.asSequence()
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .distinct()
            .toList()
        if (candidateIds.isEmpty() && !flushImmediately) return

        withContext(ioDispatcher) {
            var idsMarkedCount = 0
            val shouldFlush = outboxDbMutex.withLock {
                if (!isTabBoundToAccount(TabSlot.FEED, callerEpoch, accountId)) return@withLock false
                var flushNeeded = false
                runInTransaction {
                    val tabOutbox = outboxDao.getOrderedForTab(TabSlot.FEED.name)
                    val pendingByDoc = tabOutbox.groupBy { it.docId }
                    val existingById = if (candidateIds.isNotEmpty()) {
                        documentDao.getByIds(candidateIds)
                            .filter { it.tabSlot == TabSlot.FEED.name }
                            .associateBy { it.id }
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
                        documentDao.updateSeenState(idsToMark, isSeen = true, seenAtMs = now)
                        outboxDao.deleteByDocsAndTypesForTab(
                            tabSlot = TabSlot.FEED.name,
                            docIds = idsToMark,
                            types = listOf(MutationTypes.MARK_SEEN, MutationTypes.MARK_UNSEEN),
                        )
                        outboxDao.insertAll(
                            idsToMark.map { id ->
                                OutboxMutationEntity(
                                    tabSlot = TabSlot.FEED.name,
                                    accountId = accountId.value,
                                    docId = id,
                                    mutationType = MutationTypes.MARK_SEEN,
                                    payloadJson = "{}",
                                    createdAtMs = now,
                                )
                            },
                        )
                        idsMarkedCount = idsToMark.size
                        flushNeeded = true
                    } else {
                        flushNeeded = tabOutbox.isNotEmpty()
                    }
                }
                flushNeeded
            }
            if (idsMarkedCount > 0) {
                onFeedUnseenConsumed?.invoke()
            }
            if (shouldFlush && !networkMonitor.isOnline) {
                onOutboxPending?.invoke(0L)
            }
            if (flushImmediately && shouldFlush) {
                flushOutboxIfIdleForTab(TabSlot.FEED, callerEpoch, accountId)
            }
        }
    }

    suspend fun markArticleUnseen(
        docId: String,
        flushImmediately: Boolean = true,
    ) {
        val cleanId = docId.trim()
        if (cleanId.isEmpty()) return
        val callerEpoch = tabEpochs.getValue(TabSlot.FEED).get()
        val accountId = accountStore.bindingFor(TabSlot.FEED) ?: return
        withContext(ioDispatcher) {
            val updated = outboxDbMutex.withLock {
                if (!isTabBoundToAccount(TabSlot.FEED, callerEpoch, accountId)) return@withLock false
                val existing = documentDao.getById(cleanId) ?: return@withLock false
                if (existing.tabSlot != TabSlot.FEED.name) return@withLock false
                val now = nowMs()
                runInTransaction {
                    documentDao.upsert(
                        existing.copy(
                            isSeen = false,
                            seenAtMs = 0L,
                            readingProgress = 0f,
                        ),
                    )
                    outboxProcessor.enqueueMutationLocked(
                        tabSlot = TabSlot.FEED,
                        accountId = accountId,
                        docId = cleanId,
                        replaceTypes = listOf(
                            MutationTypes.MARK_SEEN,
                            MutationTypes.MARK_UNSEEN,
                            MutationTypes.UPDATE_PROGRESS,
                        ),
                        mutationType = MutationTypes.MARK_UNSEEN,
                        createdAtMs = now,
                    )
                }
                true
            }
            if (updated && !networkMonitor.isOnline) {
                onOutboxPending?.invoke(0L)
            }
            if (updated && flushImmediately) {
                flushOutboxIfIdleForTab(TabSlot.FEED, callerEpoch, accountId)
            }
        }
    }

    suspend fun archiveArticle(docId: String) {
        val cleanId = docId.trim()
        if (cleanId.isEmpty()) return
        withContext(ioDispatcher) {
            val target = outboxDbMutex.withLock {
                val existing = documentDao.getById(cleanId) ?: return@withLock null
                val tab = existing.resolvedTabSlot
                val accountId = AccountId(existing.accountId)
                val callerEpoch = tabEpochs.getValue(tab).get()
                if (!isTabBoundToAccount(tab, callerEpoch, accountId)) return@withLock null
                val account = accountStore.accountFor(accountId) ?: return@withLock null
                if (!backendRegistry.capabilitiesFor(account, tab).supportsArchive) return@withLock null
                val now = nowMs()
                runInTransaction {
                    documentDao.upsert(
                        existing.copy(
                            location = DocumentLocations.ARCHIVE,
                            readingProgress = 1f,
                            isSeen = true,
                            seenAtMs = if (existing.isSeen && existing.seenAtMs > 0L) existing.seenAtMs else now,
                            isDownloaded = false,
                            localContentPath = null,
                            lastReadAtMs = now,
                            sortTimestampMs = maxOf(now, existing.addedAtMs),
                        ),
                    )
                    outboxProcessor.enqueueMutationLocked(
                        tabSlot = tab,
                        accountId = accountId,
                        docId = cleanId,
                        replaceTypes = listOf(
                            MutationTypes.UPDATE_PROGRESS,
                            MutationTypes.MOVE_TO_LATER,
                            MutationTypes.MARK_UNSEEN,
                        ),
                        mutationType = MutationTypes.ARCHIVE_ARTICLE,
                        createdAtMs = now,
                    )
                }
                Triple(tab, callerEpoch, accountId)
            } ?: return@withContext
            val (tab, callerEpoch, accountId) = target
            if (!isTabBoundToAccount(tab, callerEpoch, accountId)) return@withContext
            downloadManager.pruneDocumentContent(cleanId, clearCover = false)
            flushOutboxIfIdleForTab(tab, callerEpoch, accountId)
        }
    }

    suspend fun moveArticleToLater(docId: String) {
        val cleanId = docId.trim()
        if (cleanId.isEmpty()) return
        val laterAccountId = accountStore.bindingFor(TabSlot.LATER) ?: return
        val laterAccount = accountStore.accountFor(laterAccountId) ?: return
        val laterEpoch = tabEpochs.getValue(TabSlot.LATER).get()

        withContext(ioDispatcher) {
            var consumedFeedUnseen = false
            val updated = outboxDbMutex.withLock {
                if (!isTabBoundToAccount(TabSlot.LATER, laterEpoch, laterAccountId)) return@withLock null
                val existing = documentDao.getById(cleanId) ?: return@withLock null
                val now = nowMs()
                val hasValidLocal = downloadManager.hasValidLocalContent(existing)
                val wasFeed = existing.location == DocumentLocations.FEED
                consumedFeedUnseen = wasFeed && !existing.isSeen
                val nextSeen = if (wasFeed) true else existing.isSeen
                val nextSeenAtMs = when {
                    !nextSeen -> 0L
                    existing.isSeen && existing.seenAtMs > 0L -> existing.seenAtMs
                    else -> now
                }
                val next = existing.copy(
                    tabSlot = TabSlot.LATER.name,
                    providerId = laterAccount.provider.id,
                    accountId = laterAccount.id.value,
                    location = DocumentLocations.LATER,
                    isSeen = nextSeen,
                    seenAtMs = nextSeenAtMs,
                    isDownloaded = hasValidLocal,
                    localContentPath = if (hasValidLocal) existing.localContentPath else null,
                    addedAtMs = existing.addedAtMs.takeIf { it > 0L } ?: now,
                    sortTimestampMs = maxOf(now, existing.addedAtMs),
                )
                runInTransaction {
                    documentDao.upsert(next)
                    if (wasFeed) {
                        outboxDao.deleteByDocAndTypes(
                            docId = cleanId,
                            types = listOf(MutationTypes.MARK_SEEN, MutationTypes.MARK_UNSEEN),
                        )
                    }
                    outboxDao.rebindDocTabAndAccount(
                        docId = cleanId,
                        tabSlot = TabSlot.LATER.name,
                        accountId = laterAccountId.value,
                    )
                    if (wasFeed && !existing.isSeen) {
                        outboxProcessor.enqueueMutationLocked(
                            tabSlot = TabSlot.LATER,
                            accountId = laterAccountId,
                            docId = cleanId,
                            replaceTypes = listOf(MutationTypes.MARK_SEEN, MutationTypes.MARK_UNSEEN),
                            mutationType = MutationTypes.MARK_SEEN,
                            createdAtMs = now,
                        )
                    }
                    outboxProcessor.enqueueMutationLocked(
                        tabSlot = TabSlot.LATER,
                        accountId = laterAccountId,
                        docId = cleanId,
                        replaceTypes = listOf(MutationTypes.ARCHIVE_ARTICLE, MutationTypes.MOVE_TO_LATER),
                        mutationType = MutationTypes.MOVE_TO_LATER,
                        createdAtMs = now,
                    )
                }
                next
            } ?: return@withContext

            if (consumedFeedUnseen) {
                onFeedUnseenConsumed?.invoke()
            }
            if (isTabValid(TabSlot.LATER, laterEpoch, laterAccountId) &&
                !downloadManager.hasValidLocalContent(updated) &&
                networkMonitor.canDownload(wifiOnly = preferences.wifiOnlyDownloadsFlow.value)
            ) {
                runCatching {
                    downloadManager.downloadArticle(updated)
                }.onFailure { if (it is CancellationException) throw it }
            }
            flushOutboxIfIdleForTab(TabSlot.LATER, laterEpoch, laterAccountId)
        }
    }

    suspend fun saveExternalUrlToLater(
        rawUrl: String,
        sourceDoc: ReaderDocumentEntity? = null,
    ): Boolean {
        val normalizedUrl = resolveExternalHttpUrl(rawUrl) ?: return false
        val laterAccountId = accountStore.bindingFor(TabSlot.LATER) ?: return false
        val laterAccount = accountStore.accountFor(laterAccountId) ?: return false
        val laterCaps = backendRegistry.capabilitiesFor(laterAccount, TabSlot.LATER)
        if (!laterCaps.supportsSaveUrl) return false

        val callerEpoch = tabEpochs.getValue(TabSlot.LATER).get()
        if (!isTabBoundToAccount(TabSlot.LATER, callerEpoch, laterAccountId)) return false

        val syntheticDocId = buildSaveUrlOutboxDocId(laterAccountId, normalizedUrl)
        val payload = if (sourceDoc != null) {
            SaveUrlMutationPayload(
                url = normalizedUrl,
                sourceDocId = sourceDoc.id.trim().takeIf { it.isNotEmpty() },
                title = sourceDoc.title.trim().takeIf { it.isNotEmpty() },
                author = sourceDoc.author.trim().takeIf { it.isNotEmpty() },
                publishedAtMs = sourceDoc.feedPublishedAtMs.takeIf { it > 0L }
                    ?: sourceDoc.addedAtMs.takeIf { it > 0L },
                imageUrl = sourceDoc.coverUrl?.trim()?.takeIf { it.isNotEmpty() },
            )
        } else {
            SaveUrlMutationPayload(url = normalizedUrl)
        }
        val payloadJson = SharedJson.json.encodeToString(
            SaveUrlMutationPayload.serializer(),
            payload,
        )
        return withContext(ioDispatcher) {
            val updatedArticles = outboxDbMutex.withLock {
                if (!isTabBoundToAccount(TabSlot.LATER, callerEpoch, laterAccountId)) return@withLock null
                val now = nowMs()
                val matchingLaterArticles = documentDao.getByTabAndAccount(
                    tabSlot = TabSlot.LATER.name,
                    accountId = laterAccount.id.value,
                ).filter {
                    it.isArticle && resolveExternalHttpUrl(it.sourceUrl) == normalizedUrl
                }
                if (matchingLaterArticles.isNotEmpty()) {
                    val updatedList = ArrayList<ReaderDocumentEntity>(matchingLaterArticles.size)
                    runInTransaction {
                        outboxDao.deleteByDocsAndTypesForTab(
                            tabSlot = TabSlot.LATER.name,
                            docIds = listOf(syntheticDocId),
                            types = listOf(MutationTypes.SAVE_URL_TO_LATER),
                        )
                        for (existing in matchingLaterArticles) {
                            if (existing.location == DocumentLocations.LATER) {
                                updatedList.add(existing)
                                continue
                            }
                            if (existing.location == DocumentLocations.ARCHIVE && laterCaps.supportsArchive) {
                                val hasValidLocal = downloadManager.hasValidLocalContent(existing)
                                val updated = existing.copy(
                                    location = DocumentLocations.LATER,
                                    isDownloaded = hasValidLocal,
                                    localContentPath = if (hasValidLocal) existing.localContentPath else null,
                                    sortTimestampMs = maxOf(now, existing.sortTimestampMs, existing.addedAtMs),
                                )
                                documentDao.upsert(updated)
                                outboxProcessor.enqueueMutationLocked(
                                    tabSlot = TabSlot.LATER,
                                    accountId = laterAccountId,
                                    docId = existing.id,
                                    replaceTypes = listOf(MutationTypes.ARCHIVE_ARTICLE, MutationTypes.MOVE_TO_LATER),
                                    mutationType = MutationTypes.MOVE_TO_LATER,
                                    createdAtMs = now,
                                )
                                updatedList.add(updated)
                            }
                        }
                    }
                    updatedList
                } else {
                    outboxProcessor.enqueueMutationLocked(
                        tabSlot = TabSlot.LATER,
                        accountId = laterAccountId,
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
                    if (isTabValid(TabSlot.LATER, callerEpoch, laterAccountId) &&
                        !downloadManager.hasValidLocalContent(updated) &&
                        networkMonitor.canDownload(wifiOnly = preferences.wifiOnlyDownloadsFlow.value)
                    ) {
                        runCatching {
                            downloadManager.downloadArticle(updated)
                        }.onFailure { if (it is CancellationException) throw it }
                    }
                }
            }
            val flushOk = flushOutboxIfIdleForTab(TabSlot.LATER, callerEpoch, laterAccountId)
            if (updatedArticles.isNotEmpty()) true else flushOk
        }
    }

    suspend fun reconcileNewlySavedLaterDocument(
        savedRemoteId: String,
        savedDoc: NormalizedDocument?,
        account: AccountRecord,
        callerEpoch: Long,
    ) {
        if (!isTabValid(TabSlot.LATER, callerEpoch, account.id)) return
        val provider = runCatching { backendRegistry.providerFor(account.provider) }.getOrNull()
        val laterCaps = provider?.descriptor?.capabilitiesByTab?.get(TabSlot.LATER)
        val supportsRemoteProgressSync = laterCaps?.supportsRemoteProgressSync ?: true
        val supportsManualFullTextFetch = laterCaps?.supportsManualFullTextFetch ?: false
        val normalized = savedDoc ?: run {
            provider?.laterBackend()?.fetchArticleHtml(account, savedRemoteId)
        } ?: return

        if (!isTabValid(TabSlot.LATER, callerEpoch, account.id)) return

        val entity = outboxDbMutex.withLock {
            if (!isTabValid(TabSlot.LATER, callerEpoch, account.id)) return@withLock null
            val localId = buildLocalDocId(account, normalized.remoteId)
            val existing = documentDao.getById(localId)
            val pending = outboxDao.getByDocIds(listOf(localId))
            val next = reconciler.reconcileSingleArticle(
                account = account,
                tabSlot = TabSlot.LATER,
                remote = normalized.copy(location = NormalizedArticleLocation.LATER),
                local = existing,
                pending = pending,
                supportsRemoteProgressSync = supportsRemoteProgressSync,
                supportsManualFullTextFetch = supportsManualFullTextFetch,
            )
            documentDao.upsert(next)
            next
        } ?: return

        val canDownload = networkMonitor.canDownload(wifiOnly = preferences.wifiOnlyDownloadsFlow.value)
        if (canDownload && isTabValid(TabSlot.LATER, callerEpoch, account.id)) {
            val inlineHtml = normalized.htmlContent?.takeIf { it.isNotBlank() }
            if (inlineHtml != null) {
                downloadManager.persistInlineArticleHtml(
                    doc = entity,
                    rawHtmlContent = inlineHtml,
                    isFullText = normalized.isFullTextContent,
                    downloadInlineImages = true,
                )
            } else if (normalized.htmlContent == null && !downloadManager.hasValidLocalContent(entity)) {
                downloadManager.downloadArticle(entity)
            }
        }
    }

    suspend fun fetchAndStoreFullArticle(docId: String): ReaderDocumentEntity? {
        val cleanId = docId.trim()
        if (cleanId.isEmpty() || !networkMonitor.isOnline) return null
        return withContext(ioDispatcher) {
            val existing = documentDao.getById(cleanId) ?: return@withContext null
            val tabSlot = existing.resolvedTabSlot
            val accountId = AccountId(existing.accountId)
            val callerEpoch = tabEpochs.getValue(tabSlot).get()
            if (!isTabValid(tabSlot, callerEpoch, accountId)) return@withContext null
            val account = accountStore.accountFor(accountId) ?: return@withContext null
            val provider = runCatching { backendRegistry.providerFor(account.provider) }.getOrNull()
                ?: return@withContext null
            val caps = provider.descriptor.capabilitiesByTab[tabSlot] ?: return@withContext null
            if (!caps.supportsManualFullTextFetch) return@withContext null

            val extracted = try {
                when (tabSlot) {
                    TabSlot.FEED -> provider.feedBackend()?.fetchFullArticleHtml(
                        account = account,
                        remoteId = existing.remoteId,
                        cachedExtractedUrl = existing.extractedContentUrl,
                    )
                    TabSlot.LATER -> provider.laterBackend()?.fetchFullArticleHtml(
                        account = account,
                        remoteId = existing.remoteId,
                        cachedExtractedUrl = existing.extractedContentUrl,
                    )
                    TabSlot.BOOKS -> null
                }
            } catch (err: CancellationException) {
                throw err
            } catch (err: BackendException.Unauthorized) {
                if (markNeedsReauthIfCurrent(tabSlot, callerEpoch, account)) {
                    updateTabStatus(tabSlot) { st ->
                        st.copy(
                            needsReauth = true,
                            errorMessage = err.message ?: "${account.provider.displayName} sign-in required",
                        )
                    }
                }
                null
            } catch (_: Throwable) {
                null
            } ?: return@withContext null

            if (extracted.htmlContent.isBlank() || !isTabValid(tabSlot, callerEpoch, accountId)) {
                return@withContext null
            }

            downloadManager.writeFullTextArticle(existing, extracted)
        }
    }

    fun isFeedAutoFullTextEnabled(doc: ReaderDocumentEntity): Boolean? {
        if (doc.resolvedTabSlot != TabSlot.FEED) return null
        val feedId = doc.feedId?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        val accountId = doc.accountId.trim().takeIf { it.isNotEmpty() }?.let(::AccountId) ?: return null
        val account = accountStore.accountFor(accountId) ?: return null
        val provider = runCatching { backendRegistry.providerFor(account.provider) }.getOrNull()
            ?: return null
        val caps = provider.descriptor.capabilitiesByTab[TabSlot.FEED] ?: return null
        if (!caps.supportsPerFeedAutoFullText) return null
        return provider.feedBackend()?.isFeedAutoFullTextEnabled(account, feedId)
    }

    suspend fun setFeedAutoFullText(
        docId: String,
        enabled: Boolean,
    ): Boolean? {
        val cleanId = docId.trim()
        if (cleanId.isEmpty() || !networkMonitor.isOnline) return null
        return withContext(ioDispatcher) {
            val existing = documentDao.getById(cleanId) ?: return@withContext null
            val tabSlot = existing.resolvedTabSlot
            if (tabSlot != TabSlot.FEED) return@withContext null
            val feedId = existing.feedId?.trim()?.takeIf { it.isNotEmpty() } ?: return@withContext null
            val accountId = existing.accountId.trim().takeIf { it.isNotEmpty() }?.let(::AccountId)
                ?: return@withContext null
            val callerEpoch = tabEpochs.getValue(tabSlot).get()
            if (!isTabValid(tabSlot, callerEpoch, accountId)) return@withContext null
            val account = accountStore.accountFor(accountId) ?: return@withContext null
            val provider = runCatching { backendRegistry.providerFor(account.provider) }.getOrNull()
                ?: return@withContext null
            val caps = provider.descriptor.capabilitiesByTab[tabSlot] ?: return@withContext null
            if (!caps.supportsPerFeedAutoFullText) return@withContext null
            val feedBackend = provider.feedBackend() ?: return@withContext null

            val updated = try {
                feedBackend.setFeedAutoFullText(
                    account = account,
                    feedId = feedId,
                    enabled = enabled,
                )
            } catch (err: CancellationException) {
                throw err
            } catch (err: BackendException.Unauthorized) {
                if (markNeedsReauthIfCurrent(tabSlot, callerEpoch, account)) {
                    updateTabStatus(tabSlot) { st ->
                        st.copy(
                            needsReauth = true,
                            errorMessage = err.message ?: "${account.provider.displayName} sign-in required",
                        )
                    }
                }
                null
            } catch (_: Throwable) {
                null
            } ?: return@withContext null

            if (!isTabValid(tabSlot, callerEpoch, accountId)) return@withContext null
            updated
        }
    }

    fun cachedPublicShareLink(doc: ReaderDocumentEntity): String? {
        if (doc.resolvedTabSlot != TabSlot.FEED) return null
        val remoteId = doc.remoteId.trim().takeIf { it.isNotEmpty() } ?: return null
        val accountId = doc.accountId.trim().takeIf { it.isNotEmpty() }?.let(::AccountId) ?: return null
        val account = accountStore.accountFor(accountId) ?: return null
        val provider = runCatching { backendRegistry.providerFor(account.provider) }.getOrNull()
            ?: return null
        val caps = provider.descriptor.capabilitiesByTab[TabSlot.FEED] ?: return null
        if (!caps.supportsPublicShareLink) return null
        return provider.feedBackend()?.cachedPublicShareLink(account, remoteId)
    }

    suspend fun createPublicShareLink(docId: String): PublicShareActionResult {
        val cleanId = docId.trim()
        if (cleanId.isEmpty()) return PublicShareActionResult.Failed("Article not found")
        if (!networkMonitor.isOnline) return PublicShareActionResult.Offline
        return withContext(ioDispatcher) {
            val existing = documentDao.getById(cleanId)
                ?: return@withContext PublicShareActionResult.Failed("Article not found")
            val tabSlot = existing.resolvedTabSlot
            if (tabSlot != TabSlot.FEED) return@withContext PublicShareActionResult.Unsupported
            val remoteId = existing.remoteId.trim().takeIf { it.isNotEmpty() }
                ?: return@withContext PublicShareActionResult.Failed("Missing remote article ID")
            val accountId = existing.accountId.trim().takeIf { it.isNotEmpty() }?.let(::AccountId)
                ?: return@withContext PublicShareActionResult.Failed("Missing account")
            val callerEpoch = tabEpochs.getValue(tabSlot).get()
            if (!isTabValid(tabSlot, callerEpoch, accountId)) {
                val liveAccount = accountStore.accountFor(accountId)
                return@withContext if (isTabBoundToAccount(tabSlot, callerEpoch, accountId) &&
                    liveAccount?.needsReauth == true
                ) {
                    PublicShareActionResult.Unauthorized
                } else {
                    PublicShareActionResult.Failed("Feed account unavailable")
                }
            }
            val account = accountStore.accountFor(accountId)
                ?: return@withContext PublicShareActionResult.Failed("Feed account unavailable")
            val provider = runCatching { backendRegistry.providerFor(account.provider) }.getOrNull()
                ?: return@withContext PublicShareActionResult.Unsupported
            val caps = provider.descriptor.capabilitiesByTab[tabSlot]
                ?: return@withContext PublicShareActionResult.Unsupported
            if (!caps.supportsPublicShareLink) return@withContext PublicShareActionResult.Unsupported
            val feedBackend = provider.feedBackend()
                ?: return@withContext PublicShareActionResult.Unsupported

            val sharedUrl = try {
                feedBackend.createPublicShareLink(
                    account = account,
                    remoteId = remoteId,
                )
            } catch (err: CancellationException) {
                throw err
            } catch (err: BackendException.Unauthorized) {
                if (markNeedsReauthIfCurrent(tabSlot, callerEpoch, account)) {
                    updateTabStatus(tabSlot) { st ->
                        st.copy(
                            needsReauth = true,
                            errorMessage = err.message ?: "${account.provider.displayName} sign-in required",
                        )
                    }
                }
                return@withContext PublicShareActionResult.Unauthorized
            } catch (err: BackendException.PermanentProtocol) {
                return@withContext if (err.statusCode == 404 || err.statusCode == 405) {
                    PublicShareActionResult.Unsupported
                } else {
                    PublicShareActionResult.Failed(err.message)
                }
            } catch (err: Throwable) {
                return@withContext PublicShareActionResult.Failed(
                    err.message ?: "Failed to create public share link",
                )
            }

            if (!isTabValid(tabSlot, callerEpoch, accountId)) {
                return@withContext PublicShareActionResult.Failed("Feed account changed")
            }
            val cleanUrl = sharedUrl?.trim()?.takeIf { it.isNotEmpty() }
                ?: return@withContext PublicShareActionResult.Unsupported
            PublicShareActionResult.Shared(cleanUrl)
        }
    }

    suspend fun revokePublicShareLink(docId: String): PublicShareActionResult {
        val cleanId = docId.trim()
        if (cleanId.isEmpty()) return PublicShareActionResult.Failed("Article not found")
        if (!networkMonitor.isOnline) return PublicShareActionResult.Offline
        return withContext(ioDispatcher) {
            val existing = documentDao.getById(cleanId)
                ?: return@withContext PublicShareActionResult.Failed("Article not found")
            val tabSlot = existing.resolvedTabSlot
            if (tabSlot != TabSlot.FEED) return@withContext PublicShareActionResult.Unsupported
            val remoteId = existing.remoteId.trim().takeIf { it.isNotEmpty() }
                ?: return@withContext PublicShareActionResult.Failed("Missing remote article ID")
            val accountId = existing.accountId.trim().takeIf { it.isNotEmpty() }?.let(::AccountId)
                ?: return@withContext PublicShareActionResult.Failed("Missing account")
            val callerEpoch = tabEpochs.getValue(tabSlot).get()
            if (!isTabValid(tabSlot, callerEpoch, accountId)) {
                val liveAccount = accountStore.accountFor(accountId)
                return@withContext if (isTabBoundToAccount(tabSlot, callerEpoch, accountId) &&
                    liveAccount?.needsReauth == true
                ) {
                    PublicShareActionResult.Unauthorized
                } else {
                    PublicShareActionResult.Failed("Feed account unavailable")
                }
            }
            val account = accountStore.accountFor(accountId)
                ?: return@withContext PublicShareActionResult.Failed("Feed account unavailable")
            val provider = runCatching { backendRegistry.providerFor(account.provider) }.getOrNull()
                ?: return@withContext PublicShareActionResult.Unsupported
            val caps = provider.descriptor.capabilitiesByTab[tabSlot]
                ?: return@withContext PublicShareActionResult.Unsupported
            if (!caps.supportsPublicShareLink) return@withContext PublicShareActionResult.Unsupported
            val feedBackend = provider.feedBackend()
                ?: return@withContext PublicShareActionResult.Unsupported

            val revoked = try {
                feedBackend.revokePublicShareLink(
                    account = account,
                    remoteId = remoteId,
                )
            } catch (err: CancellationException) {
                throw err
            } catch (err: BackendException.Unauthorized) {
                if (markNeedsReauthIfCurrent(tabSlot, callerEpoch, account)) {
                    updateTabStatus(tabSlot) { st ->
                        st.copy(
                            needsReauth = true,
                            errorMessage = err.message ?: "${account.provider.displayName} sign-in required",
                        )
                    }
                }
                return@withContext PublicShareActionResult.Unauthorized
            } catch (err: BackendException.PermanentProtocol) {
                return@withContext if (err.statusCode == 404 || err.statusCode == 405) {
                    PublicShareActionResult.Unsupported
                } else {
                    PublicShareActionResult.Failed(err.message)
                }
            } catch (err: Throwable) {
                return@withContext PublicShareActionResult.Failed(
                    err.message ?: "Failed to revoke public share link",
                )
            }

            if (!isTabValid(tabSlot, callerEpoch, accountId)) {
                return@withContext PublicShareActionResult.Failed("Feed account changed")
            }
            if (revoked) {
                PublicShareActionResult.Revoked
            } else {
                PublicShareActionResult.Unsupported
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

    suspend fun setDocumentFavorite(docId: String, isFavorite: Boolean) {
        val cleanId = docId.trim()
        if (cleanId.isEmpty()) return
        withContext(ioDispatcher) {
            val target = outboxDbMutex.withLock {
                val existing = documentDao.getById(cleanId) ?: return@withLock null
                val tab = existing.resolvedTabSlot
                val accountId = AccountId(existing.accountId)
                val callerEpoch = tabEpochs.getValue(tab).get()
                if (!isTabBoundToAccount(tab, callerEpoch, accountId)) return@withLock null
                val account = accountStore.accountFor(accountId) ?: return@withLock null
                if (!backendRegistry.capabilitiesFor(account, tab).supportsFavorites) return@withLock null

                val now = nowMs()
                runInTransaction {
                    documentDao.updateFavoriteState(
                        id = cleanId,
                        isFavorite = isFavorite,
                        tagsJson = existing.tagsJson,
                    )
                    outboxProcessor.enqueueMutationLocked(
                        tabSlot = tab,
                        accountId = accountId,
                        docId = cleanId,
                        replaceTypes = listOf(MutationTypes.SET_FAVORITE),
                        mutationType = MutationTypes.SET_FAVORITE,
                        payloadJson = SharedJson.json.encodeToString(
                            SetFavoriteMutationPayload.serializer(),
                            SetFavoriteMutationPayload(
                                isFavorite = isFavorite,
                                opaqueTagsJson = existing.tagsJson,
                            ),
                        ),
                        createdAtMs = now,
                    )
                }
                Triple(tab, callerEpoch, accountId)
            } ?: return@withContext
            flushOutboxIfIdleForTab(target.first, target.second, target.third)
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
