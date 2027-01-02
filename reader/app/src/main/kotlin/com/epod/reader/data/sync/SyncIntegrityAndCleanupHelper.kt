package com.epod.reader.data.sync

import com.epod.eink.system.NetworkMonitor
import com.epod.reader.backends.auth.AccountStore
import com.epod.reader.backends.auth.TabSyncStateStore
import com.epod.reader.backends.model.AccountId
import com.epod.reader.backends.model.TabSlot
import java.util.concurrent.ConcurrentHashMap
import kotlin.coroutines.ContinuationInterceptor
import kotlin.coroutines.EmptyCoroutineContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import com.epod.reader.data.content.ContentDownloadManager
import com.epod.reader.data.content.MonochromeArtworkRepository
import com.epod.reader.data.db.DocumentLocations
import com.epod.reader.data.db.FeedDirectoryDao
import com.epod.reader.data.db.FeedSubscriptionEntity
import com.epod.reader.data.db.OutboxDao
import com.epod.reader.data.db.ReaderDocumentDao
import com.epod.reader.data.db.ReaderDocumentEntity
import com.epod.reader.data.favicon.FaviconCacheRepository
import com.epod.reader.data.favicon.FaviconKeyResolver
import com.epod.reader.data.prefs.AppPreferences
import com.epod.reader.data.prefs.ReadingSessionTracker

/**
 * Owns account/database integrity sweeps, orphan local-file/cover/favicon cleanup,
 * streamed-HTML rollback cleanup, and post-sync favicon prefetch scheduling for [SyncCoordinator].
 */
internal class SyncIntegrityAndCleanupHelper(
    private val accountStore: AccountStore,
    private val tabSyncStateStore: TabSyncStateStore,
    private val documentDao: ReaderDocumentDao,
    private val outboxDao: OutboxDao,
    private val downloadManager: ContentDownloadManager,
    private val artworkRepository: MonochromeArtworkRepository,
    private val preferences: AppPreferences,
    private val networkMonitor: NetworkMonitor,
    private val sessionTracker: ReadingSessionTracker,
    private val outboxDbMutex: Mutex,
    private val tabSyncMutexes: Map<TabSlot, Mutex>,
    private val activeFaviconPrefetchJobs: ConcurrentHashMap<TabSlot, Job>,
    private val ioDispatcher: CoroutineDispatcher,
    private val orphanCleanupScope: CoroutineScope?,
    private val faviconCacheRepository: FaviconCacheRepository?,
    private val prefetchScope: CoroutineScope?,
    private val onPruneOrphanedBooks: (suspend (Set<String>) -> Unit)?,
    private val hasOrphanedBookSideData: (suspend () -> Boolean)?,
    private val feedDirectoryDao: FeedDirectoryDao?,
    private val isTabValid: (TabSlot, Long, AccountId) -> Boolean,
    private val isTabBoundToAccount: (TabSlot, Long, AccountId) -> Boolean,
) {
    private val integrityMutex = Mutex()

    suspend fun ensureIntegrity(): Boolean = withContext(ioDispatcher) {
        integrityMutex.withLock {
            if (accountStore.hasPendingLegacyResidualWipe()) {
                val validNonLegacyIds = accountStore.accountsFlow.value
                    .map { it.id.value }
                    .filterNot { it == SyncCoordinator.LEGACY_READWISE_ACCOUNT_ID }
                    .toSet()
                val legacyIds = outboxDbMutex.withLock {
                    val invalidAccounts = documentDao.getDistinctTabAccountPairs()
                        .map { it.accountId }
                        .filterTo(HashSet()) { it !in validNonLegacyIds }
                    val ids = ArrayList<String>()
                    for (accId in invalidAccounts) {
                        ids.addAll(documentDao.getIdsByAccountId(accId))
                    }
                    documentDao.deleteOrphanedAccountRows(validNonLegacyIds)
                    outboxDao.deleteOrphanedAccountMutations(validNonLegacyIds)
                    feedDirectoryDao?.deleteOrphanedAccounts(validNonLegacyIds)
                    tabSyncStateStore.clearAll()
                    sessionTracker.clearAndDiscard()
                    preferences.persistedBookSessionJson = null
                    preferences.setLastReadBookId(null)
                    preferences.setLastReadLaterArticleId(null)
                    preferences.clearFeedNavigationState()
                    ids.distinct()
                }
                accountStore.clearPendingLegacyResidualWipe()
                faviconCacheRepository?.clearCache()
                dispatchOrphanFileCleanup(
                    idsToPrune = legacyIds,
                    pruneBookCovers = true,
                    pruneFavicons = false,
                    pruneOrphanedBookSideData = true,
                )
                return@withLock false
            }

            val snapshot = accountStore.stateFlow.value
            val validAccountIds = snapshot.accounts.mapTo(HashSet()) { it.id.value }
            val expectedByTab = TabSlot.entries.associateWith { accountStore.bindingFor(it)?.value }
            val idsToPrune = HashSet<String>()
            var pruneBookCovers = false
            var pruneFavicons = false

            outboxDbMutex.withLock {
                val docPairs = documentDao.getDistinctTabAccountPairs()
                val hasInvalidDocAccount = docPairs.any { it.accountId !in validAccountIds }
                val invalidDocTabs = docPairs.mapNotNull { pair ->
                    val slot = TabSlot.entries.firstOrNull { it.name == pair.tabSlot }
                    val expected = slot?.let(expectedByTab::get)
                    if (slot == null || expected == null || pair.accountId != expected) pair.tabSlot else null
                }.distinct()

                if (hasInvalidDocAccount || invalidDocTabs.isNotEmpty()) {
                    for (tabName in invalidDocTabs) {
                        val slot = TabSlot.entries.firstOrNull { it.name == tabName }
                        val expected = slot?.let(expectedByTab::get)
                        val mismatchedIds = if (expected == null) {
                            documentDao.getIdsByTab(tabName)
                        } else {
                            documentDao.getIdsForTabNotMatchingAccount(tabName, expected)
                        }
                        if (mismatchedIds.isNotEmpty()) {
                            idsToPrune.addAll(mismatchedIds)
                            documentDao.deleteByIdsForTab(tabName, mismatchedIds)
                        }
                    }
                    if (hasInvalidDocAccount) {
                        for (pair in docPairs) {
                            if (pair.accountId !in validAccountIds) {
                                idsToPrune.addAll(documentDao.getIdsByAccountId(pair.accountId))
                            }
                        }
                        documentDao.deleteOrphanedAccountRows(validAccountIds)
                    }
                    pruneBookCovers = TabSlot.BOOKS.name in invalidDocTabs || hasInvalidDocAccount
                    pruneFavicons = TabSlot.FEED.name in invalidDocTabs ||
                        TabSlot.LATER.name in invalidDocTabs ||
                        hasInvalidDocAccount
                }

                val outboxPairs = outboxDao.getDistinctTabAccountPairs()
                val hasInvalidOutboxAccount = outboxPairs.any { it.accountId !in validAccountIds }
                val invalidOutboxTabs = outboxPairs.mapNotNull { pair ->
                    val slot = TabSlot.entries.firstOrNull { it.name == pair.tabSlot }
                    val expected = slot?.let(expectedByTab::get)
                    if (slot == null || expected == null || pair.accountId != expected) pair.tabSlot else null
                }.distinct()

                if (hasInvalidOutboxAccount || invalidOutboxTabs.isNotEmpty()) {
                    for (tabName in invalidOutboxTabs) {
                        val slot = TabSlot.entries.firstOrNull { it.name == tabName }
                        val expected = slot?.let(expectedByTab::get)
                        if (expected == null) {
                            outboxDao.deleteByTab(tabName)
                        } else {
                            val mismatchedIds = outboxDao.getIdsForTabNotMatchingAccount(tabName, expected)
                            if (mismatchedIds.isNotEmpty()) {
                                outboxDao.deleteByIds(mismatchedIds)
                            }
                        }
                    }
                    if (hasInvalidOutboxAccount) {
                        outboxDao.deleteOrphanedAccountMutations(validAccountIds)
                    }
                }

                val expectedFeedAccount = expectedByTab[TabSlot.FEED]
                if (expectedFeedAccount == null) {
                    feedDirectoryDao?.clearAll()
                } else {
                    feedDirectoryDao?.deleteOrphanedAccounts(setOf(expectedFeedAccount))
                }

                for (tab in TabSlot.entries) {
                    if (expectedByTab[tab] == null) {
                        if (tabSyncStateStore.get(tab) != null) {
                            tabSyncStateStore.clear(tab)
                        }
                        if (tab == TabSlot.FEED) {
                            preferences.clearFeedNavigationState()
                        }
                        if (tab == TabSlot.LATER && preferences.lastReadLaterArticleIdFlow.value != null) {
                            preferences.setLastReadLaterArticleId(null)
                        }
                        if (tab == TabSlot.BOOKS &&
                            (
                                sessionTracker.activeDocId != null ||
                                    preferences.persistedBookSessionJson != null ||
                                    preferences.lastReadBookIdFlow.value != null
                                )
                        ) {
                            sessionTracker.clearAndDiscard()
                            preferences.persistedBookSessionJson = null
                            preferences.setLastReadBookId(null)
                        }
                    }
                }
            }

            val hasResidualBookSideData = expectedByTab[TabSlot.BOOKS] == null &&
                runCatching { hasOrphanedBookSideData?.invoke() == true }.getOrDefault(false)

            dispatchOrphanFileCleanup(
                idsToPrune = idsToPrune,
                pruneBookCovers = pruneBookCovers && idsToPrune.isNotEmpty(),
                pruneFavicons = pruneFavicons && idsToPrune.isNotEmpty(),
                pruneOrphanedBookSideData = (pruneBookCovers && idsToPrune.isNotEmpty()) || hasResidualBookSideData,
            )
            true
        }
    }

    suspend fun rollbackStreamedHtmlFiles(
        tab: TabSlot,
        startEpoch: Long,
        initialAccountId: AccountId,
        streamedRollbackDeleteIds: Set<String>,
    ) {
        if (streamedRollbackDeleteIds.isEmpty() ||
            !isTabBoundToAccount(tab, startEpoch, initialAccountId)
        ) {
            return
        }
        val rollbackSnapshot = streamedRollbackDeleteIds.toList()
        val cleanupBlock: suspend () -> Unit = {
            val liveById = outboxDbMutex.withLock {
                documentDao.getByIds(rollbackSnapshot).associateBy { it.id }
            }
            for (uncommittedId in rollbackSnapshot) {
                val live = liveById[uncommittedId]
                if (live == null || !live.isDownloaded) {
                    downloadManager.deleteDocumentLocalFilesIf(uncommittedId) {
                        outboxDbMutex.withLock {
                            if (!isTabBoundToAccount(tab, startEpoch, initialAccountId)) {
                                false
                            } else {
                                val recheck = documentDao.getById(uncommittedId)
                                recheck == null || !recheck.isDownloaded
                            }
                        }
                    }
                }
            }
        }
        val active = currentCoroutineContext()[Job]?.isActive == true
        if (active) {
            cleanupBlock()
        } else if (orphanCleanupScope != null) {
            val launchCtx = if (orphanCleanupScope.coroutineContext[ContinuationInterceptor] != null) {
                EmptyCoroutineContext
            } else {
                ioDispatcher
            }
            orphanCleanupScope.launch(launchCtx) { runCatching { cleanupBlock() } }
        } else {
            withContext(NonCancellable) {
                cleanupBlock()
            }
        }
    }

    fun buildFaviconPrefetchCandidates(
        tab: TabSlot,
        tabDocs: List<ReaderDocumentEntity>,
    ): List<ReaderDocumentEntity> = when (tab) {
        TabSlot.FEED -> {
            val feedDocs = tabDocs.filter { it.isArticle && it.location == DocumentLocations.FEED }
            val unread = feedDocs
                .filter { !it.isSeen }
                .sortedWith(compareBy<ReaderDocumentEntity> { it.feedPublishedAtMs }.thenBy { it.id })
            val seen = feedDocs
                .filter { it.isSeen }
                .sortedWith(compareByDescending<ReaderDocumentEntity> { it.feedPublishedAtMs }.thenBy { it.id })
            unread + seen
        }
        TabSlot.LATER -> tabDocs
            .filter {
                it.isArticle &&
                    (it.location == DocumentLocations.LATER || it.location == DocumentLocations.ARCHIVE)
            }
            .sortedWith(
                compareBy<ReaderDocumentEntity> { it.location != DocumentLocations.LATER }
                    .thenByDescending {
                        if (it.location == DocumentLocations.LATER) it.addedAtMs else it.sortTimestampMs
                    }
                    .thenBy { it.id },
            )
        TabSlot.BOOKS -> emptyList()
    }

    suspend fun launchTabFaviconPrefetch(
        tab: TabSlot,
        startEpoch: Long,
        initialAccountId: AccountId,
        candidates: List<ReaderDocumentEntity>,
    ) {
        val repo = faviconCacheRepository ?: return
        activeFaviconPrefetchJobs.remove(tab)?.cancel()
        val scope = prefetchScope
        if (scope != null) {
            val launchContext = if (scope.coroutineContext[ContinuationInterceptor] != null) {
                EmptyCoroutineContext
            } else {
                ioDispatcher
            }
            lateinit var job: Job
            job = scope.launch(launchContext, start = CoroutineStart.LAZY) {
                try {
                    repo.prefetchForDocs(
                        docs = candidates,
                        maxCount = FaviconCacheRepository.MAX_SYNC_FAVICON_PREFETCH,
                    ) {
                        isTabValid(tab, startEpoch, initialAccountId) && networkMonitor.isOnline
                    }
                } finally {
                    activeFaviconPrefetchJobs.remove(tab, job)
                }
            }
            activeFaviconPrefetchJobs[tab] = job
            if (!isTabValid(tab, startEpoch, initialAccountId)) {
                activeFaviconPrefetchJobs.remove(tab, job)
                job.cancel()
            } else {
                job.start()
            }
        } else {
            repo.prefetchForDocs(
                docs = candidates,
                maxCount = FaviconCacheRepository.MAX_SYNC_FAVICON_PREFETCH,
            ) {
                isTabValid(tab, startEpoch, initialAccountId) && networkMonitor.isOnline
            }
        }
    }

    private suspend fun dispatchOrphanFileCleanup(
        idsToPrune: Collection<String>,
        pruneBookCovers: Boolean,
        pruneFavicons: Boolean = false,
        pruneOrphanedBookSideData: Boolean = false,
    ) {
        if (idsToPrune.isEmpty() && !pruneBookCovers && !pruneFavicons && !pruneOrphanedBookSideData) return
        val idsSnapshot = idsToPrune.toList()
        val cleanup: suspend () -> Unit = {
            for (id in idsSnapshot) {
                downloadManager.deleteDocumentLocalFilesIf(id) {
                    outboxDbMutex.withLock { documentDao.getById(id) == null }
                }
            }
            if (pruneBookCovers || pruneOrphanedBookSideData) {
                tabSyncMutexes.getValue(TabSlot.BOOKS).withLock {
                    val activeBookIds = outboxDbMutex.withLock {
                        documentDao.getAllBookIds().toHashSet()
                    }
                    if (pruneBookCovers) {
                        artworkRepository.pruneOrphanedCovers(activeBookIds)
                    }
                    if (pruneOrphanedBookSideData) {
                        runCatching { onPruneOrphanedBooks?.invoke(activeBookIds) }
                            .onFailure { if (it is CancellationException) throw it }
                    }
                }
            }
            if (pruneFavicons) {
                pruneOrphanedFaviconsSnapshot(
                    faviconCacheRepository = faviconCacheRepository,
                    outboxDbMutex = outboxDbMutex,
                    loadActiveSubscriptions = { feedDirectoryDao?.getAllSubscriptions().orEmpty() },
                    providerIdByAccountId = accountStore.accountsFlow.value.associate { it.id.value to it.provider.id },
                ) {
                    documentDao.getAll()
                }
            }
        }
        val scope = orphanCleanupScope
        if (scope != null) {
            val launchContext = if (scope.coroutineContext[ContinuationInterceptor] != null) {
                EmptyCoroutineContext
            } else {
                ioDispatcher
            }
            scope.launch(launchContext) { runCatching { cleanup() } }
        } else {
            cleanup()
        }
    }
}

internal suspend fun pruneOrphanedFaviconsSnapshot(
    faviconCacheRepository: FaviconCacheRepository?,
    outboxDbMutex: Mutex,
    loadActiveSubscriptions: (suspend () -> List<FeedSubscriptionEntity>)? = null,
    providerIdByAccountId: Map<String, String> = emptyMap(),
    loadActiveDocs: suspend () -> List<ReaderDocumentEntity>,
) {
    if (faviconCacheRepository == null) return
    val snapshotEpoch = faviconCacheRepository.currentWriteEpoch()
    val (activeDocs, activeSubs) = outboxDbMutex.withLock {
        loadActiveDocs() to (loadActiveSubscriptions?.invoke().orEmpty())
    }
    val activeSafeStems = FaviconKeyResolver.extractAllActiveSafeStems(
        docs = activeDocs,
        subscriptions = activeSubs,
        providerIdByAccountId = providerIdByAccountId,
    )
    faviconCacheRepository.pruneOrphanedFavicons(
        activeSafeStems = activeSafeStems,
        preserveEpochAfter = snapshotEpoch,
    )
}
