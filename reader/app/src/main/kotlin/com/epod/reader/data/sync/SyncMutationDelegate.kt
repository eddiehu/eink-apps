package com.epod.reader.data.sync

import com.epod.eink.system.NetworkMonitor
import com.epod.reader.backends.api.BackendRegistry
import com.epod.reader.backends.auth.AccountStore
import com.epod.reader.backends.auth.TabSyncStateStore
import com.epod.reader.backends.model.AccountId
import com.epod.reader.backends.model.AccountRecord
import com.epod.reader.backends.model.NormalizedDocument
import com.epod.reader.backends.model.RemoteProgressState
import com.epod.reader.backends.model.TabSlot
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Job
import kotlinx.coroutines.sync.Mutex
import com.epod.reader.data.content.ContentDownloadManager
import com.epod.reader.data.content.MonochromeArtworkRepository
import com.epod.reader.data.db.BookStatus
import com.epod.reader.data.db.FeedDirectoryDao
import com.epod.reader.data.db.OutboxDao
import com.epod.reader.data.db.ReaderDocumentDao
import com.epod.reader.data.db.ReaderDocumentEntity
import com.epod.reader.data.favicon.FaviconCacheRepository
import com.epod.reader.data.prefs.AppPreferences
import com.epod.reader.data.prefs.CompletedBookSession
import com.epod.reader.data.prefs.ReadingSessionTracker

/**
 * Thin facade coordinating [ArticleMutationDelegate] and [BookAndAccountMutationDelegate]
 * for [SyncCoordinator].
 */
internal class SyncMutationDelegate(
    accountStore: AccountStore,
    backendRegistry: BackendRegistry,
    tabSyncStateStore: TabSyncStateStore,
    documentDao: ReaderDocumentDao,
    outboxDao: OutboxDao,
    downloadManager: ContentDownloadManager,
    artworkRepository: MonochromeArtworkRepository,
    preferences: AppPreferences,
    networkMonitor: NetworkMonitor,
    sessionTracker: ReadingSessionTracker,
    reconciler: CatalogReconciler,
    outboxProcessor: SyncOutboxProcessor,
    outboxDbMutex: Mutex,
    tabSyncMutexes: Map<TabSlot, Mutex>,
    tabFlushMutexes: Map<TabSlot, Mutex>,
    tabEpochs: Map<TabSlot, AtomicLong>,
    activeTabJobs: ConcurrentHashMap<TabSlot, Job>,
    ioDispatcher: CoroutineDispatcher,
    nowMs: () -> Long,
    runInTransaction: suspend (suspend () -> Unit) -> Unit,
    isTabValid: (TabSlot, Long, AccountId) -> Boolean,
    isTabBoundToAccount: (TabSlot, Long, AccountId) -> Boolean,
    markNeedsReauthIfCurrent: suspend (TabSlot, Long, AccountRecord) -> Boolean = { tab, epoch, acc ->
        if (isTabBoundToAccount(tab, epoch, acc.id) &&
            accountStore.accountFor(acc.id)?.credentials == acc.credentials
        ) {
            accountStore.markNeedsReauth(acc.id, true)
            true
        } else {
            false
        }
    },
    updateTabStatus: (TabSlot, (TabSyncStatus) -> TabSyncStatus) -> Unit,
    flushOutboxIfIdleForTab: suspend (TabSlot, Long, AccountId) -> Boolean,
    onFeedDisconnected: (() -> Unit)?,
    onAllTabsDisconnected: (() -> Unit)?,
    faviconCacheRepository: FaviconCacheRepository? = null,
    activeFaviconPrefetchJobs: ConcurrentHashMap<TabSlot, Job> = ConcurrentHashMap(),
    onFeedUnseenConsumed: (() -> Unit)? = null,
    onFeedBackfillInvalidateAndJoin: (suspend () -> Unit)? = null,
    onOutboxPending: ((minLatencyMs: Long) -> Unit)? = null,
    onOutboxEmpty: (() -> Unit)? = null,
    onBooksDisconnected: (suspend () -> Unit)? = null,
    onBookPurged: (suspend (String) -> Unit)? = null,
    feedDirectoryDao: FeedDirectoryDao? = null,
) {
    private val articleMutations = ArticleMutationDelegate(
        accountStore = accountStore,
        backendRegistry = backendRegistry,
        documentDao = documentDao,
        outboxDao = outboxDao,
        downloadManager = downloadManager,
        preferences = preferences,
        networkMonitor = networkMonitor,
        reconciler = reconciler,
        outboxProcessor = outboxProcessor,
        outboxDbMutex = outboxDbMutex,
        tabEpochs = tabEpochs,
        ioDispatcher = ioDispatcher,
        nowMs = nowMs,
        runInTransaction = runInTransaction,
        isTabValid = isTabValid,
        isTabBoundToAccount = isTabBoundToAccount,
        markNeedsReauthIfCurrent = markNeedsReauthIfCurrent,
        updateTabStatus = updateTabStatus,
        flushOutboxIfIdleForTab = flushOutboxIfIdleForTab,
        onFeedUnseenConsumed = onFeedUnseenConsumed,
        onOutboxPending = onOutboxPending,
    )

    private val bookAndAccountMutations = BookAndAccountMutationDelegate(
        accountStore = accountStore,
        backendRegistry = backendRegistry,
        tabSyncStateStore = tabSyncStateStore,
        documentDao = documentDao,
        outboxDao = outboxDao,
        downloadManager = downloadManager,
        artworkRepository = artworkRepository,
        preferences = preferences,
        networkMonitor = networkMonitor,
        sessionTracker = sessionTracker,
        outboxProcessor = outboxProcessor,
        outboxDbMutex = outboxDbMutex,
        tabSyncMutexes = tabSyncMutexes,
        tabFlushMutexes = tabFlushMutexes,
        tabEpochs = tabEpochs,
        activeTabJobs = activeTabJobs,
        ioDispatcher = ioDispatcher,
        nowMs = nowMs,
        runInTransaction = runInTransaction,
        isTabValid = isTabValid,
        isTabBoundToAccount = isTabBoundToAccount,
        markNeedsReauthIfCurrent = markNeedsReauthIfCurrent,
        updateTabStatus = updateTabStatus,
        flushOutboxIfIdleForTab = flushOutboxIfIdleForTab,
        onFeedDisconnected = onFeedDisconnected,
        onAllTabsDisconnected = onAllTabsDisconnected,
        faviconCacheRepository = faviconCacheRepository,
        activeFaviconPrefetchJobs = activeFaviconPrefetchJobs,
        onFeedBackfillInvalidateAndJoin = onFeedBackfillInvalidateAndJoin,
        onOutboxPending = onOutboxPending,
        onOutboxEmpty = onOutboxEmpty,
        onBooksDisconnected = onBooksDisconnected,
        onBookPurged = onBookPurged,
        feedDirectoryDao = feedDirectoryDao,
    )

    suspend fun flushOutboxForTab(tab: TabSlot, manageBackgroundJob: Boolean = true): Boolean =
        bookAndAccountMutations.flushOutboxForTab(tab, manageBackgroundJob)

    suspend fun flushOutbox(manageBackgroundJob: Boolean = true): Boolean =
        bookAndAccountMutations.flushOutbox(manageBackgroundJob)

    suspend fun recordReadingProgress(docId: String, progress: Float, enqueueSync: Boolean) =
        bookAndAccountMutations.recordReadingProgress(docId, progress, enqueueSync)

    suspend fun fetchRemoteBookProgress(docId: String): RemoteProgressState? =
        bookAndAccountMutations.fetchRemoteBookProgress(docId)

    suspend fun adoptRemoteReadingProgress(docId: String, progress: Float, remoteUpdatedAtMs: Long) =
        bookAndAccountMutations.adoptRemoteReadingProgress(docId, progress, remoteUpdatedAtMs)

    suspend fun recordCompletedSession(session: CompletedBookSession) =
        bookAndAccountMutations.recordCompletedSession(session)

    suspend fun markArticlesSeen(docIds: Collection<String>, flushImmediately: Boolean) =
        articleMutations.markArticlesSeen(docIds, flushImmediately)

    suspend fun markArticleUnseen(docId: String, flushImmediately: Boolean = true) =
        articleMutations.markArticleUnseen(docId, flushImmediately)

    suspend fun archiveArticle(docId: String) =
        articleMutations.archiveArticle(docId)

    suspend fun moveArticleToLater(docId: String) =
        articleMutations.moveArticleToLater(docId)

    suspend fun saveExternalUrlToLater(rawUrl: String, sourceDoc: ReaderDocumentEntity? = null): Boolean =
        articleMutations.saveExternalUrlToLater(rawUrl, sourceDoc)

    suspend fun reconcileNewlySavedLaterDocument(
        savedRemoteId: String,
        savedDoc: NormalizedDocument?,
        account: AccountRecord,
        callerEpoch: Long,
    ) = articleMutations.reconcileNewlySavedLaterDocument(savedRemoteId, savedDoc, account, callerEpoch)

    suspend fun fetchAndStoreFullArticle(docId: String): ReaderDocumentEntity? =
        articleMutations.fetchAndStoreFullArticle(docId)

    fun isFeedAutoFullTextEnabled(doc: ReaderDocumentEntity): Boolean? =
        articleMutations.isFeedAutoFullTextEnabled(doc)

    suspend fun setFeedAutoFullText(docId: String, enabled: Boolean): Boolean? =
        articleMutations.setFeedAutoFullText(docId, enabled)

    fun cachedPublicShareLink(doc: ReaderDocumentEntity): String? =
        articleMutations.cachedPublicShareLink(doc)

    suspend fun createPublicShareLink(docId: String): PublicShareActionResult =
        articleMutations.createPublicShareLink(docId)

    suspend fun revokePublicShareLink(docId: String): PublicShareActionResult =
        articleMutations.revokePublicShareLink(docId)

    suspend fun setBookStatus(
        docId: String,
        status: BookStatus,
        preserveProgressOverride: Boolean?,
    ): ReaderDocumentEntity? =
        bookAndAccountMutations.setBookStatus(docId, status, preserveProgressOverride)

    suspend fun removeBookDownload(docId: String) =
        bookAndAccountMutations.removeBookDownload(docId)

    suspend fun setDocumentFavorite(docId: String, isFavorite: Boolean) =
        articleMutations.setDocumentFavorite(docId, isFavorite)

    suspend fun downloadDocumentNow(
        docId: String,
        downloadInlineImages: Boolean = true,
    ): ReaderDocumentEntity? =
        bookAndAccountMutations.downloadDocumentNow(docId, downloadInlineImages)

    suspend fun clearUnpinnedCache() =
        bookAndAccountMutations.clearUnpinnedCache()

    suspend fun disconnectTab(tab: TabSlot) =
        bookAndAccountMutations.disconnectTab(tab)

    suspend fun signOutAccount(accountId: AccountId): Set<TabSlot> =
        bookAndAccountMutations.signOutAccount(accountId)

    suspend fun purgeRemoteDeletedDocument(
        docId: String,
        tab: TabSlot,
        callerEpoch: Long,
        accountId: AccountId,
    ) = bookAndAccountMutations.purgeRemoteDeletedDocument(docId, tab, callerEpoch, accountId)
}
