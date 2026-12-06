package com.epod.reader.data

import com.epod.eink.system.NetworkMonitor
import com.epod.reader.backends.api.BackendRegistry
import com.epod.reader.backends.api.capabilitiesFor
import com.epod.reader.backends.auth.AccountStore
import com.epod.reader.backends.auth.TabSyncStateStore
import com.epod.reader.backends.common.IsoTimestamps
import com.epod.reader.backends.common.SharedJson
import com.epod.reader.backends.common.resolveExternalHttpUrl
import com.epod.reader.backends.model.AccountId
import com.epod.reader.backends.model.AccountRecord
import com.epod.reader.backends.model.BackendException
import com.epod.reader.backends.model.NormalizedArticleLocation
import com.epod.reader.backends.model.NormalizedDocument
import com.epod.reader.backends.model.ProviderType
import com.epod.reader.backends.model.TabSlot
import com.epod.reader.backends.model.TabSyncState
import com.epod.reader.backends.model.buildLocalDocId
import com.epod.reader.backends.model.buildSaveUrlOutboxDocId
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong
import kotlin.coroutines.ContinuationInterceptor
import kotlin.coroutines.EmptyCoroutineContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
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

data class TabSyncStatus(
    val tab: TabSlot,
    val providerDisplayName: String = "",
    val isSyncing: Boolean = false,
    val syncProgress: SyncProgress = SyncProgress(),
    val errorMessage: String? = null,
    val needsReauth: Boolean = false,
    val canLoadMoreHistory: Boolean = false,
    val isLoadingMoreHistory: Boolean = false,
)

class SyncCoordinator(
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
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val nowMs: () -> Long = System::currentTimeMillis,
    private val onFeedDisconnected: (() -> Unit)? = null,
    private val onAllTabsDisconnected: (() -> Unit)? = null,
    private val runInTransaction: suspend (suspend () -> Unit) -> Unit = { block -> block() },
    private val orphanCleanupScope: CoroutineScope? = null,
    private val faviconCacheRepository: FaviconCacheRepository? = null,
    private val prefetchScope: CoroutineScope? = null,
) {
    private val tabSyncMutexes = TabSlot.entries.associateWith { Mutex() }
    private val tabFlushMutexes = TabSlot.entries.associateWith { Mutex() }
    private val outboxDbMutex = Mutex()
    private val cacheEvictionMutex = Mutex()
    private val integrityMutex = Mutex()
    private val feedPrefetchMutex = Mutex()
    private val feedBackfillGeneration = AtomicLong(0L)
    private val activeFeedBackfillLock = Any()
    private var activeFeedBackfillJob: Job? = null
    private val tabStatusLock = Any()
    private val tabEpochs = TabSlot.entries.associateWith { AtomicLong(0L) }
    private val activeTabJobs = ConcurrentHashMap<TabSlot, Job>()
    private val activeFaviconPrefetchJobs = ConcurrentHashMap<TabSlot, Job>()

    internal val isOnline: Boolean
        get() = networkMonitor.isOnline

    private fun isTabValid(
        tab: TabSlot,
        callerEpoch: Long,
        expectedAccountId: AccountId,
    ): Boolean {
        if (tabEpochs.getValue(tab).get() != callerEpoch) return false
        if (accountStore.bindingFor(tab) != expectedAccountId) return false
        val account = accountStore.accountFor(expectedAccountId) ?: return false
        return !account.needsReauth
    }

    private fun isTabBoundToAccount(
        tab: TabSlot,
        callerEpoch: Long,
        expectedAccountId: AccountId,
    ): Boolean {
        if (tabEpochs.getValue(tab).get() != callerEpoch) return false
        return accountStore.bindingFor(tab) == expectedAccountId &&
            accountStore.accountFor(expectedAccountId) != null
    }

    private val reconciler = CatalogReconciler(
        downloadManager = downloadManager,
        nowMs = nowMs,
    )

    private val outboxProcessor = SyncOutboxProcessor(
        accountStore = accountStore,
        backendRegistry = backendRegistry,
        tabSyncStateStore = tabSyncStateStore,
        documentDao = documentDao,
        outboxDao = outboxDao,
        preferences = preferences,
        sessionTracker = sessionTracker,
        outboxDbMutex = outboxDbMutex,
        tabFlushMutexes = tabFlushMutexes,
        currentTabEpoch = { tab -> tabEpochs.getValue(tab).get() },
        isTabValid = ::isTabValid,
        isTabBoundToAccount = ::isTabBoundToAccount,
        nowMs = nowMs,
        onDocumentSavedToLater = { savedRemoteId, savedDoc, account, callerEpoch ->
            mutationDelegate.reconcileNewlySavedLaterDocument(
                savedRemoteId = savedRemoteId,
                savedDoc = savedDoc,
                account = account,
                callerEpoch = callerEpoch,
            )
        },
    )

    private val cacheHelper: SyncCacheAndAutoDownloadHelper by lazy {
        SyncCacheAndAutoDownloadHelper(
            accountStore = accountStore,
            backendRegistry = backendRegistry,
            tabSyncStateStore = tabSyncStateStore,
            documentDao = documentDao,
            downloadManager = downloadManager,
            artworkRepository = artworkRepository,
            preferences = preferences,
            networkMonitor = networkMonitor,
            outboxProcessor = outboxProcessor,
            outboxDbMutex = outboxDbMutex,
            cacheEvictionMutex = cacheEvictionMutex,
            tabSyncMutexes = tabSyncMutexes,
            nowMs = nowMs,
            runInTransaction = runInTransaction,
            isTabValid = ::isTabValid,
            updateTabStatus = ::updateTabStatus,
            purgeRemoteDeletedDocument = { docId, tab, epoch, accId ->
                mutationDelegate.purgeRemoteDeletedDocument(docId, tab, epoch, accId)
            },
        )
    }

    private val mutationDelegate: SyncMutationDelegate by lazy {
        SyncMutationDelegate(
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
            reconciler = reconciler,
            outboxProcessor = outboxProcessor,
            outboxDbMutex = outboxDbMutex,
            tabSyncMutexes = tabSyncMutexes,
            tabFlushMutexes = tabFlushMutexes,
            tabEpochs = tabEpochs,
            activeTabJobs = activeTabJobs,
            ioDispatcher = ioDispatcher,
            nowMs = nowMs,
            runInTransaction = runInTransaction,
            isTabValid = ::isTabValid,
            isTabBoundToAccount = ::isTabBoundToAccount,
            updateTabStatus = ::updateTabStatus,
            flushOutboxIfIdleForTab = { tab, epoch, accId ->
                cacheHelper.flushOutboxIfIdleForTab(tab, epoch, accId)
            },
            onFeedDisconnected = onFeedDisconnected,
            onAllTabsDisconnected = onAllTabsDisconnected,
            faviconCacheRepository = faviconCacheRepository,
            activeFaviconPrefetchJobs = activeFaviconPrefetchJobs,
            onFeedUnseenConsumed = ::onFeedUnseenConsumed,
            onFeedBackfillInvalidate = ::invalidateFeedBackfill,
        )
    }

    enum class FeedBackfillTrigger {
        SYNC,
        THRESHOLD,
        MODE_SWITCH,
        WIFI_RECONNECT,
    }

    private val _tabStatusFlow = MutableStateFlow(
        TabSlot.entries.associateWith { TabSyncStatus(tab = it) },
    )
    val tabStatusFlow: StateFlow<Map<TabSlot, TabSyncStatus>> = _tabStatusFlow.asStateFlow()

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

    private fun updateTabStatus(tab: TabSlot, transform: (TabSyncStatus) -> TabSyncStatus) {
        synchronized(tabStatusLock) {
            val current = _tabStatusFlow.value
            val prev = current[tab] ?: TabSyncStatus(tab = tab)
            val next = transform(prev)
            val snapshot = current + (tab to next)
            _tabStatusFlow.value = snapshot
            _isSyncingFlow.value = snapshot.values.any { it.isSyncing }
            val activeProgress = snapshot.values.firstOrNull { it.syncProgress.active }?.syncProgress
                ?: SyncProgress()
            _syncProgressFlow.value = activeProgress
            _lastSyncErrorFlow.value = snapshot.values.firstNotNullOfOrNull { it.errorMessage }
        }
    }

    suspend fun ensureIntegrity(): Boolean = withContext(ioDispatcher) {
        integrityMutex.withLock {
            if (accountStore.hasPendingLegacyResidualWipe()) {
                val validNonLegacyIds = accountStore.accountsFlow.value
                    .map { it.id.value }
                    .filterNot { it == LEGACY_READWISE_ACCOUNT_ID }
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
                    tabSyncStateStore.clearAll()
                    sessionTracker.clearAndDiscard()
                    preferences.persistedBookSessionJson = null
                    preferences.setLastReadBookId(null)
                    preferences.setLastReadLaterArticleId(null)
                    ids.distinct()
                }
                accountStore.clearPendingLegacyResidualWipe()
                faviconCacheRepository?.clearCache()
                dispatchOrphanFileCleanup(
                    idsToPrune = legacyIds,
                    pruneBookCovers = true,
                    pruneFavicons = false,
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

                for (tab in TabSlot.entries) {
                    if (expectedByTab[tab] == null) {
                        if (tabSyncStateStore.get(tab) != null) {
                            tabSyncStateStore.clear(tab)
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

            dispatchOrphanFileCleanup(
                idsToPrune = idsToPrune,
                pruneBookCovers = pruneBookCovers && idsToPrune.isNotEmpty(),
                pruneFavicons = pruneFavicons && idsToPrune.isNotEmpty(),
            )
            true
        }
    }

    private suspend fun dispatchOrphanFileCleanup(
        idsToPrune: Collection<String>,
        pruneBookCovers: Boolean,
        pruneFavicons: Boolean = false,
    ) {
        if (idsToPrune.isEmpty() && !pruneBookCovers && !pruneFavicons) return
        val idsSnapshot = idsToPrune.toList()
        val cleanup: suspend () -> Unit = {
            for (id in idsSnapshot) {
                downloadManager.deleteDocumentLocalFilesIfMissing(id) {
                    outboxDbMutex.withLock { documentDao.getById(id) == null }
                }
            }
            if (pruneBookCovers) {
                tabSyncMutexes.getValue(TabSlot.BOOKS).withLock {
                    val activeBookIds = outboxDbMutex.withLock {
                        documentDao.getAllBookIds().toHashSet()
                    }
                    artworkRepository.pruneOrphanedCovers(activeBookIds)
                }
            }
            if (pruneFavicons) {
                pruneOrphanedFaviconsSnapshot(
                    faviconCacheRepository = faviconCacheRepository,
                    outboxDbMutex = outboxDbMutex,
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

    suspend fun syncAll(
        forceFullSync: Boolean = false,
        reconcileBooksCatalog: Boolean = false,
        awaitFeedPrefetch: Boolean = false,
    ): Boolean = withContext(ioDispatcher) {
        if (!accountStore.hasAnyConfiguredTab()) {
            ensureIntegrity()
            return@withContext false
        }
        if (!networkMonitor.isOnline) {
            return@withContext false
        }

        val boundTabs = TabSlot.entries.filter { accountStore.bindingFor(it) != null }
        if (boundTabs.isEmpty()) return@withContext false

        val syncCycleId = UUID.randomUUID().toString()
        val (sharedReadwiseWatermarks, includeRawBookUrlsInDelta) = cacheHelper.computeReadwiseCycleHints(
            boundTabs = boundTabs,
            forceFullSync = forceFullSync,
            reconcileBooksCatalog = reconcileBooksCatalog,
        )

        val results = coroutineScope {
            boundTabs.map { tab ->
                val accountId = accountStore.bindingFor(tab)
                val sharedWatermark = accountId?.let { sharedReadwiseWatermarks[it] }
                async {
                    syncTabInternal(
                        tab = tab,
                        forceFullSync = forceFullSync || (tab == TabSlot.BOOKS && reconcileBooksCatalog),
                        syncCycleId = syncCycleId,
                        sharedMinWatermark = sharedWatermark,
                        includeRawBookUrlsInDelta = includeRawBookUrlsInDelta,
                        runCacheEviction = false,
                    )
                }
            }.map { it.await() }
        }
        cacheHelper.evictStaleOrExcessUnpinnedCache(syncStartedMs = nowMs())
        val feedIdx = boundTabs.indexOf(TabSlot.FEED)
        if (feedIdx >= 0 && results.getOrNull(feedIdx) == true && isRssFeedBound()) {
            if (awaitFeedPrefetch) {
                runRssFeedOfflineBackfill(FeedBackfillTrigger.SYNC)
            } else {
                launchRssFeedBackfill(FeedBackfillTrigger.SYNC)
            }
        }
        results.all { it }
    }

    suspend fun syncTab(
        tab: TabSlot,
        forceFullSync: Boolean = false,
        syncCycleId: String? = null,
        sharedMinWatermark: String? = null,
        includeRawBookUrlsInDelta: Boolean = true,
    ): Boolean = syncTabInternal(
        tab = tab,
        forceFullSync = forceFullSync,
        syncCycleId = syncCycleId,
        sharedMinWatermark = sharedMinWatermark,
        includeRawBookUrlsInDelta = includeRawBookUrlsInDelta,
        runCacheEviction = true,
    )

    private suspend fun syncTabInternal(
        tab: TabSlot,
        forceFullSync: Boolean = false,
        syncCycleId: String? = null,
        sharedMinWatermark: String? = null,
        includeRawBookUrlsInDelta: Boolean = true,
        runCacheEviction: Boolean = true,
    ): Boolean = withContext(ioDispatcher) {
        val currentJob = currentCoroutineContext()[Job]
        val startEpoch = tabEpochs.getValue(tab).get()
        val initialAccountId = accountStore.bindingFor(tab) ?: return@withContext false
        val initialAccount = accountStore.accountFor(initialAccountId) ?: return@withContext false

        if (initialAccount.needsReauth) {
            updateTabStatus(tab) {
                it.copy(
                    providerDisplayName = initialAccount.provider.displayName,
                    needsReauth = true,
                    errorMessage = "${initialAccount.provider.displayName} sign-in required",
                )
            }
            return@withContext false
        }
        if (!networkMonitor.isOnline) return@withContext false

        if (currentJob != null) {
            activeTabJobs[tab] = currentJob
        }
        try {
            var prefetchedOrderCandidates: List<ReaderDocumentEntity> = emptyList()
            val syncedOk = tabSyncMutexes.getValue(tab).withLock {
                if (!isTabValid(tab, startEpoch, initialAccountId) || !networkMonitor.isOnline) {
                    return@withLock false
                }
                val account = accountStore.accountFor(initialAccountId) ?: return@withLock false
                val provider = runCatching { backendRegistry.providerFor(account.provider) }.getOrNull()
                    ?: return@withLock false

                val providerLabel = provider.descriptor.displayName
                val isInitialBootstrap = !documentDao.hasAnyDocumentsInTab(tab.name)
                updateTabStatus(tab) {
                    it.copy(
                        providerDisplayName = providerLabel,
                        isSyncing = true,
                        needsReauth = false,
                        errorMessage = null,
                        syncProgress = SyncProgress(
                            active = true,
                            isInitialSync = isInitialBootstrap,
                            message = "Syncing $providerLabel ${tab.label.lowercase()}…",
                        ),
                    )
                }

                val streamedWrittenFiles = HashMap<String, PreparedInlineArticleFiles>()
                val streamedRollbackDeleteIds = HashSet<String>()
                try {
                    // 1. Flush pending local outbox mutations for this tab first
                    val preSyncOutbox = outboxProcessor.flushPendingOutboxForTab(tab)
                    if (preSyncOutbox.unauthorized) {
                        updateTabStatus(tab) {
                            it.copy(
                                isSyncing = false,
                                needsReauth = true,
                                errorMessage = preSyncOutbox.lastErrorMessage ?: "$providerLabel sign-in required",
                                syncProgress = SyncProgress(),
                            )
                        }
                        return@withLock false
                    }
                    if (!isTabValid(tab, startEpoch, account.id)) {
                        return@withLock false
                    }

                    val syncStartedMs = nowMs()
                    val feedWindowCutoffMs = (syncStartedMs - FEED_SYNC_WINDOW_MS).coerceAtLeast(0L)
                    val previousSyncState = tabSyncStateStore.get(tab)
                    val canAutoDownload = networkMonitor.canDownload(
                        wifiOnly = preferences.wifiOnlyDownloadsFlow.value,
                    )

                    val onProgress: (Int, Int) -> Unit = { loaded, total ->
                        if (isTabValid(tab, startEpoch, account.id)) {
                            updateTabStatus(tab) { st ->
                                st.copy(
                                    syncProgress = SyncProgress(
                                        active = true,
                                        isInitialSync = isInitialBootstrap,
                                        message = "Syncing $providerLabel ${tab.label.lowercase()}…",
                                        completed = loaded,
                                        total = total,
                                    ),
                                )
                            }
                        }
                    }

                    var preloadedHtmlById: Map<String, String> = emptyMap()
                    var preloadedInlineFlagsById: Map<String, Boolean> = emptyMap()
                    var preloadedRawUrlsById: Map<String, String> = emptyMap()
                    var resultIncludesAllRawBookUrls = false
                    var nextSyncState: TabSyncState
                    val reconcileOutcome: CatalogReconciler.ReconcileOutcome

                    when (tab) {
                        TabSlot.FEED -> {
                            val feedBackend = provider.feedBackend() ?: return@withLock false
                            val isRssAccount = account.provider != ProviderType.READWISE
                            val knownLocalFeedRemoteIds = if (isRssAccount) {
                                outboxDbMutex.withLock {
                                    documentDao.getRemoteIdsForTabAndAccount(TabSlot.FEED.name, account.id.value)
                                        .toHashSet()
                                }
                            } else {
                                emptySet()
                            }
                            val deferredFullTextUpgradeHtml = HashMap<String, String>()
                            val deferredFullTextFlags = HashMap<String, Boolean>()
                            val streamedHtmlFullTextById = HashMap<String, Boolean>()
                            val rssSeenTtlCutoffMs = syncStartedMs - RSS_FEED_CACHE_TTL_MS
                            val onHtmlChunk: (suspend (List<NormalizedDocument>) -> Unit)? = if (isRssAccount) {
                                { chunk ->
                                    if (!isTabValid(tab, startEpoch, account.id)) {
                                        throw CancellationException("Feed tab invalidated mid-stream")
                                    }
                                    val chunkIds = chunk.map { buildLocalDocId(account, it.remoteId) }
                                    val existingById = outboxDbMutex.withLock {
                                        documentDao.getByIds(chunkIds).associateBy { it.id }
                                    }
                                    for (doc in chunk) {
                                        if (!isTabValid(tab, startEpoch, account.id)) {
                                            throw CancellationException("Feed tab invalidated mid-stream")
                                        }
                                        val rawHtml = doc.htmlContent?.takeIf { it.isNotBlank() } ?: continue
                                        val localId = buildLocalDocId(account, doc.remoteId)
                                        streamedHtmlFullTextById[localId] = doc.isFullTextContent
                                        val existing = existingById[localId]
                                        if (existing?.tabSlot == TabSlot.LATER.name ||
                                            existing?.location == DocumentLocations.ARCHIVE
                                        ) {
                                            continue
                                        }
                                        if (existing?.isFullTextFetched == true && !doc.isFullTextContent) {
                                            continue
                                        }
                                        if (existing != null &&
                                            existing.isDownloaded &&
                                            downloadManager.hasValidLocalContent(existing)
                                        ) {
                                            if (doc.isFullTextContent && !existing.isFullTextFetched) {
                                                deferredFullTextUpgradeHtml[localId] = rawHtml
                                                deferredFullTextFlags[localId] = true
                                            }
                                            continue
                                        }
                                        if (doc.isSeen) {
                                            val seenBaseline = doc.seenAtMs.takeIf { it > 0L }
                                                ?: maxOf(doc.publishedAtMs, doc.addedAtMs)
                                            if (seenBaseline > 0L && seenBaseline < rssSeenTtlCutoffMs) {
                                                continue
                                            }
                                        }
                                        val tempEntity = ReaderDocumentEntity(
                                            id = localId,
                                            tabSlot = TabSlot.FEED.name,
                                            providerId = account.provider.id,
                                            accountId = account.id.value,
                                            remoteId = doc.remoteId,
                                            kind = DocumentKinds.ARTICLE,
                                            location = DocumentLocations.FEED,
                                            title = doc.title,
                                            charCount = existing?.charCount ?: 0,
                                        )
                                        val prepared = downloadManager.prepareRawInlineHtmlFile(
                                            doc = tempEntity,
                                            rawHtmlContent = rawHtml,
                                            isFullText = doc.isFullTextContent,
                                            skipIfAlreadyDownloaded = !doc.isFullTextContent,
                                        )
                                        if (prepared != null) {
                                            streamedWrittenFiles[localId] = prepared
                                            streamedRollbackDeleteIds.add(localId)
                                        }
                                    }
                                }
                            } else {
                                null
                            }
                            val result = feedBackend.syncFeed(
                                account = account,
                                syncState = previousSyncState,
                                forceFullSync = forceFullSync,
                                feedWindowCutoffMs = feedWindowCutoffMs,
                                syncCycleId = syncCycleId,
                                sharedMinWatermark = sharedMinWatermark,
                                includeRawBookUrlsInDelta = includeRawBookUrlsInDelta,
                                onProgress = onProgress,
                                knownLocalFeedRemoteIds = knownLocalFeedRemoteIds,
                                onHtmlChunk = onHtmlChunk,
                            )
                            if (!isTabValid(tab, startEpoch, account.id)) return@withLock false

                            val htmlMap = HashMap<String, String>(deferredFullTextUpgradeHtml)
                            val fullTextMap = HashMap<String, Boolean>(deferredFullTextFlags)
                            for (item in result.items) {
                                val html = item.htmlContent?.takeIf { it.isNotBlank() } ?: continue
                                val localId = buildLocalDocId(account, item.remoteId)
                                if (localId in streamedWrittenFiles) continue
                                htmlMap[localId] = html
                                fullTextMap[localId] = item.isFullTextContent
                            }
                            preloadedHtmlById = htmlMap
                            preloadedInlineFlagsById = fullTextMap

                            val feedDbOutcome = outboxDbMutex.withLock {
                                if (!isTabValid(tab, startEpoch, account.id)) return@withLock null
                                val latestSyncState = tabSyncStateStore.get(tab)
                                val paginationInit = latestSyncState?.historyPaginationInitialized == true
                                val oldestHorizon = latestSyncState?.oldestFeedCutoffMs ?: 0L
                                val effectiveCutoff = when {
                                    !paginationInit -> feedWindowCutoffMs
                                    oldestHorizon > 0L -> minOf(feedWindowCutoffMs, oldestHorizon)
                                    else -> 0L
                                }
                                val isAuthoritativeFeed =
                                    NormalizedArticleLocation.FEED in result.authoritativeLocations
                                val fullSyncQueryCutoff = if (isAuthoritativeFeed && paginationInit) {
                                    feedWindowCutoffMs
                                } else {
                                    null
                                }
                                val caps = provider.descriptor.capabilitiesByTab[TabSlot.FEED]
                                val supportsRemoteProgressSync = caps?.supportsRemoteProgressSync ?: true
                                val supportsManualFullTextFetch = caps?.supportsManualFullTextFetch ?: false
                                val reconciled = reconciler.reconcileArticlesForTab(
                                    documentDao = documentDao,
                                    outboxDao = outboxDao,
                                    tabSlot = TabSlot.FEED,
                                    account = account,
                                    syncResult = result,
                                    feedCutoffMs = effectiveCutoff,
                                    fullSyncFeedQueryCutoffMs = fullSyncQueryCutoff,
                                    supportsRemoteProgressSync = supportsRemoteProgressSync,
                                    supportsManualFullTextFetch = supportsManualFullTextFetch,
                                    streamedHtmlFullTextById = streamedHtmlFullTextById,
                                )
                                if (streamedWrittenFiles.isNotEmpty() && isRssAccount) {
                                    val allowedStreamedIds = cacheHelper.computeAllowedRssFeedHtmlIds(
                                        upserts = reconciled.upserts,
                                        existingById = reconciled.existingById,
                                        removedIds = reconciled.removedIds,
                                        preloadedIds = streamedWrittenFiles.keys + preloadedHtmlById.keys,
                                        syncStartedMs = syncStartedMs,
                                    )
                                    val upsertsById = reconciled.upserts.associateBy { it.id }
                                    val streamUpdates = ArrayList<InlineHtmlUpdate>(streamedWrittenFiles.size)
                                    for ((localId, prepared) in streamedWrittenFiles) {
                                        if (localId !in allowedStreamedIds) continue
                                        val existing = reconciled.existingById[localId]
                                        val live = upsertsById[localId]
                                            ?: existing
                                            ?: continue
                                        if (live.location == DocumentLocations.ARCHIVE ||
                                            live.tabSlot == TabSlot.LATER.name ||
                                            (existing?.isFullTextFetched == true && !prepared.isFullText)
                                        ) {
                                            continue
                                        }
                                        streamUpdates.add(
                                            InlineHtmlUpdate(
                                                id = localId,
                                                isFullText = (existing?.isFullTextFetched == true) ||
                                                    prepared.isFullText,
                                                localContentPath = prepared.htmlFile.absolutePath,
                                                charCount = maxOf(prepared.charCount, live.charCount),
                                            ),
                                        )
                                    }
                                    if (streamUpdates.isNotEmpty()) {
                                        documentDao.updateFullTextBatch(streamUpdates)
                                        for (u in streamUpdates) {
                                            streamedRollbackDeleteIds.remove(u.id)
                                        }
                                    }
                                }
                                val wasFullSweep = NormalizedArticleLocation.FEED in result.authoritativeLocations
                                val mergedState = (latestSyncState ?: TabSyncState(accountId = account.id.value)).copy(
                                    accountId = account.id.value,
                                    lastSyncEpochMs = syncStartedMs,
                                    lastFullSyncEpochMs = if (wasFullSweep || forceFullSync) {
                                        syncStartedMs
                                    } else {
                                        latestSyncState?.lastFullSyncEpochMs ?: syncStartedMs
                                    },
                                    lastSyncWatermark = result.syncWatermarkIsoOrMs ?: latestSyncState?.lastSyncWatermark,
                                    backfillCompleted = true,
                                    historyCursor = if (result.historyInitialized) {
                                        result.nextHistoryCursor
                                    } else {
                                        latestSyncState?.historyCursor
                                    },
                                    historyPaginationInitialized = result.historyInitialized ||
                                        (latestSyncState?.historyPaginationInitialized == true),
                                    historyExhausted = if (result.historyInitialized) {
                                        result.historyExhausted
                                    } else {
                                        latestSyncState?.historyExhausted == true
                                    },
                                    oldestFeedCutoffMs = latestSyncState?.oldestFeedCutoffMs ?: 0L,
                                    providerExtrasJson = result.updatedExtrasJson
                                        ?: latestSyncState?.providerExtrasJson
                                        ?: "{}",
                                )
                                tabSyncStateStore.save(tab, mergedState)
                                reconciled to mergedState
                            } ?: return@withLock false
                            reconcileOutcome = feedDbOutcome.first
                            nextSyncState = feedDbOutcome.second
                            if (account.provider == ProviderType.GREADER) {
                                faviconCacheRepository?.clearGReaderAuthCooldowns(account.id)
                            }
                        }

                        TabSlot.LATER -> {
                            val laterBackend = provider.laterBackend() ?: return@withLock false
                            val includeHtmlInSync = canAutoDownload && (
                                isInitialBootstrap ||
                                    documentDao.getPendingAutoDownloadCandidatesForTab(TabSlot.LATER.name)
                                        .any { it.isArticle }
                                )
                            val result = laterBackend.syncLaterAndArchive(
                                account = account,
                                syncState = previousSyncState,
                                forceFullSync = forceFullSync,
                                includeHtmlContent = includeHtmlInSync,
                                syncCycleId = syncCycleId,
                                sharedMinWatermark = sharedMinWatermark,
                                includeRawBookUrlsInDelta = includeRawBookUrlsInDelta,
                                onProgress = onProgress,
                            )
                            if (!isTabValid(tab, startEpoch, account.id)) return@withLock false

                            val htmlMap = HashMap<String, String>()
                            val fullTextMap = HashMap<String, Boolean>()
                            for (item in result.items) {
                                val html = item.htmlContent?.takeIf { it.isNotBlank() } ?: continue
                                val localId = com.epod.reader.backends.model.buildLocalDocId(account, item.remoteId)
                                htmlMap[localId] = html
                                fullTextMap[localId] = item.isFullTextContent
                            }
                            preloadedHtmlById = htmlMap
                            preloadedInlineFlagsById = fullTextMap

                            val laterDbOutcome = outboxDbMutex.withLock {
                                if (!isTabValid(tab, startEpoch, account.id)) return@withLock null
                                val latestSyncState = tabSyncStateStore.get(tab)
                                val caps = provider.descriptor.capabilitiesByTab[TabSlot.LATER]
                                val supportsRemoteProgressSync = caps?.supportsRemoteProgressSync ?: true
                                val supportsManualFullTextFetch = caps?.supportsManualFullTextFetch ?: false
                                val reconciled = reconciler.reconcileArticlesForTab(
                                    documentDao = documentDao,
                                    outboxDao = outboxDao,
                                    tabSlot = TabSlot.LATER,
                                    account = account,
                                    syncResult = result,
                                    feedCutoffMs = 0L,
                                    supportsRemoteProgressSync = supportsRemoteProgressSync,
                                    supportsManualFullTextFetch = supportsManualFullTextFetch,
                                )
                                val wasFullSweep =
                                    NormalizedArticleLocation.LATER in result.authoritativeLocations
                                val mergedState = (latestSyncState ?: TabSyncState(accountId = account.id.value)).copy(
                                    accountId = account.id.value,
                                    lastSyncEpochMs = syncStartedMs,
                                    lastFullSyncEpochMs = if (wasFullSweep || forceFullSync) {
                                        syncStartedMs
                                    } else {
                                        latestSyncState?.lastFullSyncEpochMs ?: syncStartedMs
                                    },
                                    lastSyncWatermark = result.syncWatermarkIsoOrMs ?: latestSyncState?.lastSyncWatermark,
                                    backfillCompleted = true,
                                    historyCursor = if (result.historyInitialized) {
                                        result.nextHistoryCursor
                                    } else {
                                        latestSyncState?.historyCursor
                                    },
                                    historyPaginationInitialized = result.historyInitialized ||
                                        (latestSyncState?.historyPaginationInitialized == true),
                                    historyExhausted = if (result.historyInitialized) {
                                        result.historyExhausted
                                    } else {
                                        latestSyncState?.historyExhausted == true
                                    },
                                    providerExtrasJson = result.updatedExtrasJson
                                        ?: latestSyncState?.providerExtrasJson
                                        ?: "{}",
                                )
                                tabSyncStateStore.save(tab, mergedState)
                                reconciled to mergedState
                            } ?: return@withLock false
                            reconcileOutcome = laterDbOutcome.first
                            nextSyncState = laterDbOutcome.second
                        }

                        TabSlot.BOOKS -> {
                            val booksBackend = provider.booksBackend() ?: return@withLock false
                            val result = booksBackend.syncBooks(
                                account = account,
                                syncState = previousSyncState,
                                forceFullSync = forceFullSync,
                                syncCycleId = syncCycleId,
                                sharedMinWatermark = sharedMinWatermark,
                                includeRawBookUrlsInDelta = includeRawBookUrlsInDelta,
                                onProgress = onProgress,
                            )
                            if (!isTabValid(tab, startEpoch, account.id)) return@withLock false

                            val rawUrls = HashMap<String, String>()
                            for (book in result.items) {
                                val rawUrl = book.rawDownloadUrl?.takeIf { it.isNotBlank() } ?: continue
                                val localId = com.epod.reader.backends.model.buildLocalDocId(
                                    account,
                                    book.remoteDocId,
                                )
                                rawUrls[localId] = rawUrl
                            }
                            preloadedRawUrlsById = rawUrls
                            resultIncludesAllRawBookUrls = result.includesAllRawBookUrls

                            val booksDbOutcome = outboxDbMutex.withLock {
                                if (!isTabValid(tab, startEpoch, account.id)) return@withLock null
                                val latestSyncState = tabSyncStateStore.get(tab)
                                val reconciled = reconciler.reconcileBooks(
                                    documentDao = documentDao,
                                    outboxDao = outboxDao,
                                    account = account,
                                    syncResult = result,
                                )
                                val mergedState = (latestSyncState ?: TabSyncState(accountId = account.id.value)).copy(
                                    accountId = account.id.value,
                                    lastSyncEpochMs = syncStartedMs,
                                    lastFullSyncEpochMs = if (result.isAuthoritativeBookSnapshot || forceFullSync) {
                                        syncStartedMs
                                    } else {
                                        latestSyncState?.lastFullSyncEpochMs ?: syncStartedMs
                                    },
                                    lastSyncWatermark = result.syncWatermarkIsoOrMs ?: latestSyncState?.lastSyncWatermark,
                                    backfillCompleted = true,
                                    providerExtrasJson = result.updatedExtrasJson
                                        ?: latestSyncState?.providerExtrasJson
                                        ?: "{}",
                                )
                                tabSyncStateStore.save(tab, mergedState)
                                reconciled to mergedState
                            } ?: return@withLock false
                            reconcileOutcome = booksDbOutcome.first
                            nextSyncState = booksDbOutcome.second
                        }
                    }

                    // Shared-file prune safety: only delete local files if no row remains for docId in Room
                    for (removedId in reconcileOutcome.removedIds) {
                        if (documentDao.getById(removedId) == null) {
                            downloadManager.deleteDocumentLocalFiles(removedId)
                        }
                    }
                    for (prunedId in reconcileOutcome.prunedContentDocIds) {
                        downloadManager.pruneDocumentContent(prunedId, clearCover = false)
                    }
                    if (tab == TabSlot.BOOKS && reconcileOutcome.removedIds.isNotEmpty()) {
                        artworkRepository.pruneOrphanedCovers(documentDao.getAllBookIds().toHashSet())
                    } else if ((tab == TabSlot.FEED || tab == TabSlot.LATER) &&
                        reconcileOutcome.removedIds.isNotEmpty()
                    ) {
                        pruneOrphanedFaviconsSnapshot(
                            faviconCacheRepository = faviconCacheRepository,
                            outboxDbMutex = outboxDbMutex,
                        ) {
                            documentDao.getAll()
                        }
                    }

                    if (!isTabValid(tab, startEpoch, account.id)) {
                        return@withLock false
                    }

                    preferences.setLastSyncEpochMs(syncStartedMs)

                    // Persist inline RSS/excerpt HTML immediately with preserve-full-text & budget guards
                    val inlinePersistedIds = cacheHelper.persistPreloadedInlineHtmlBatch(
                        tab = tab,
                        callerEpoch = startEpoch,
                        accountId = account.id,
                        entities = reconcileOutcome.upserts,
                        existingById = reconcileOutcome.existingById,
                        removedIds = reconcileOutcome.removedIds,
                        preloadedHtmlById = preloadedHtmlById,
                        preloadedInlineFlagsById = preloadedInlineFlagsById,
                        canAutoDownload = canAutoDownload,
                        syncStartedMs = syncStartedMs,
                        applyRssFeedBudgetSlice = true,
                    )

                    // Run partitioned eviction
                    if (runCacheEviction) {
                        cacheHelper.evictStaleOrExcessUnpinnedCache(syncStartedMs = syncStartedMs)
                    }

                    // Auto-downloads and book series sniffing
                    if (canAutoDownload && isTabValid(tab, startEpoch, account.id)) {
                        val dbPending = documentDao.getPendingAutoDownloadCandidatesForTab(tab.name)
                        val candidates = (reconcileOutcome.upserts + dbPending)
                            .distinctBy { it.id }
                            .filterNot { it.id in inlinePersistedIds }

                        var prefetchedUnscannedBooks: List<ReaderDocumentEntity>? = null
                        val extraRawUrls = if (tab == TabSlot.BOOKS) {
                            if (resultIncludesAllRawBookUrls) {
                                preloadedRawUrlsById
                            } else {
                                val unscanned = documentDao.getUnscannedBookCandidates()
                                prefetchedUnscannedBooks = unscanned
                                val missingUrls = unscanned.any { it.id !in preloadedRawUrlsById && !it.isDownloaded }
                                if (missingUrls && provider.booksBackend() != null) {
                                    val remoteMap = runCatching {
                                        provider.booksBackend()!!.preloadRawBookUrls(account)
                                    }.onFailure { if (it is CancellationException) throw it }.getOrNull().orEmpty()
                                    val localMap = HashMap<String, String>(preloadedRawUrlsById)
                                    for ((remoteId, rawUrl) in remoteMap) {
                                        val localId = com.epod.reader.backends.model.buildLocalDocId(account, remoteId)
                                        localMap.putIfAbsent(localId, rawUrl)
                                    }
                                    localMap
                                } else {
                                    preloadedRawUrlsById
                                }
                            }
                        } else {
                            emptyMap()
                        }

                        cacheHelper.runTabAutoDownloads(
                            tab = tab,
                            providerDisplayName = providerLabel,
                            accountId = account.id,
                            entities = candidates,
                            preloadedHtmlById = preloadedHtmlById,
                            preloadedRawUrlById = extraRawUrls,
                            prefetchedUnscannedBooks = prefetchedUnscannedBooks,
                            isInitialSync = isInitialBootstrap,
                            callerEpoch = startEpoch,
                        )
                    }

                    if (faviconCacheRepository != null && (tab == TabSlot.FEED || tab == TabSlot.LATER)) {
                        val tabDocs = outboxDbMutex.withLock { documentDao.getByTab(tab.name) }
                        prefetchedOrderCandidates = buildFaviconPrefetchCandidates(tab, tabDocs)
                    }

                    val canLoadMore = cacheHelper.computeCanLoadMore(tab, nextSyncState)
                    val outboxErr = preSyncOutbox.lastErrorMessage
                    updateTabStatus(tab) {
                        it.copy(
                            providerDisplayName = providerLabel,
                            isSyncing = false,
                            needsReauth = false,
                            errorMessage = outboxErr,
                            canLoadMoreHistory = canLoadMore,
                            syncProgress = SyncProgress(),
                        )
                    }
                    true
                } catch (err: Exception) {
                    if (err is CancellationException) throw err
                    if (err is BackendException.Unauthorized) {
                        accountStore.markNeedsReauth(account.id, true)
                        updateTabStatus(tab) {
                            it.copy(
                                providerDisplayName = providerLabel,
                                isSyncing = false,
                                needsReauth = true,
                                errorMessage = err.message,
                                syncProgress = SyncProgress(),
                            )
                        }
                    } else if (isTabBoundToAccount(tab, startEpoch, account.id)) {
                        updateTabStatus(tab) {
                            it.copy(
                                providerDisplayName = providerLabel,
                                isSyncing = false,
                                errorMessage = err.message ?: "$providerLabel sync failed",
                                syncProgress = SyncProgress(),
                            )
                        }
                    }
                    false
                } finally {
                    if (streamedRollbackDeleteIds.isNotEmpty()) {
                        withContext(NonCancellable) {
                            for (uncommittedId in streamedRollbackDeleteIds) {
                                val live = outboxDbMutex.withLock { documentDao.getById(uncommittedId) }
                                if (live == null || !live.isDownloaded) {
                                    downloadManager.deleteDocumentLocalFiles(uncommittedId)
                                }
                            }
                        }
                    }
                }
            }
            if (syncedOk &&
                tab == TabSlot.FEED &&
                runCacheEviction &&
                isRssFeedBound() &&
                networkMonitor.isOnline
            ) {
                launchRssFeedBackfill(FeedBackfillTrigger.SYNC)
            }
            if (syncedOk &&
                (tab == TabSlot.FEED || tab == TabSlot.LATER) &&
                faviconCacheRepository != null &&
                prefetchedOrderCandidates.isNotEmpty() &&
                networkMonitor.isOnline &&
                isTabValid(tab, startEpoch, initialAccountId)
            ) {
                launchTabFaviconPrefetch(
                    tab = tab,
                    startEpoch = startEpoch,
                    initialAccountId = initialAccountId,
                    candidates = prefetchedOrderCandidates,
                )
            }
            syncedOk
        } finally {
            if (currentJob != null) {
                activeTabJobs.remove(tab, currentJob)
            }
        }
    }

    private fun buildFaviconPrefetchCandidates(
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

    private suspend fun launchTabFaviconPrefetch(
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

    suspend fun loadMoreArchivePage(): Int = loadMoreHistoryForTab(TabSlot.LATER)

    suspend fun loadMoreFeedPage(): Int = loadMoreHistoryForTab(TabSlot.FEED)

    private suspend fun loadMoreHistoryForTab(tab: TabSlot): Int = withContext(ioDispatcher) {
        val callerEpoch = tabEpochs.getValue(tab).get()
        val accountId = accountStore.bindingFor(tab) ?: return@withContext 0
        val account = accountStore.accountFor(accountId) ?: return@withContext 0
        if (!isTabValid(tab, callerEpoch, accountId) || !networkMonitor.isOnline) {
            return@withContext 0
        }
        val provider = runCatching { backendRegistry.providerFor(account.provider) }.getOrNull()
            ?: return@withContext 0
        val caps = provider.descriptor.capabilitiesByTab[tab] ?: return@withContext 0
        if (!caps.supportsLoadMoreHistory) return@withContext 0

        tabSyncMutexes.getValue(tab).withLock {
            if (!isTabValid(tab, callerEpoch, accountId) || !networkMonitor.isOnline) {
                return@withLock 0
            }

            val currentState = tabSyncStateStore.get(tab) ?: TabSyncState(accountId = account.id.value)
            if (currentState.historyPaginationInitialized &&
                (currentState.historyExhausted || currentState.historyCursor == null)
            ) {
                if (!currentState.historyExhausted) {
                    outboxDbMutex.withLock {
                        val latest = tabSyncStateStore.get(tab) ?: currentState
                        tabSyncStateStore.save(tab, latest.copy(historyExhausted = true))
                    }
                }
                return@withLock 0
            }

            updateTabStatus(tab) { it.copy(isLoadingMoreHistory = true) }
            try {
                val (localFeedDocs, knownRemoteIds) = if (tab == TabSlot.FEED) {
                    outboxDbMutex.withLock {
                        val docs = documentDao.getByTab(TabSlot.FEED.name)
                        val feedDocs = docs.filter { it.isArticle && it.location == DocumentLocations.FEED }
                        val excludedPending = outboxDao.getOrderedForTab(TabSlot.LATER.name)
                            .filter {
                                it.mutationType == MutationTypes.MOVE_TO_LATER ||
                                    it.mutationType == MutationTypes.ARCHIVE_ARTICLE
                            }
                            .mapTo(HashSet()) { it.docId }
                        val knownIds: Set<String> = docs.mapNotNull { doc ->
                            doc.remoteId.takeIf { doc.id !in excludedPending }
                        }.toHashSet()
                        feedDocs.size to knownIds
                    }
                } else {
                    0 to emptySet<String>()
                }

                val batch = when (tab) {
                    TabSlot.FEED -> provider.feedBackend()?.loadMoreFeedHistory(
                        account = account,
                        syncState = currentState,
                        knownRemoteIds = knownRemoteIds,
                        localFeedCount = localFeedDocs,
                    )
                    TabSlot.LATER -> provider.laterBackend()?.loadMoreArchive(
                        account = account,
                        syncState = currentState,
                    )
                    TabSlot.BOOKS -> null
                } ?: return@withLock 0

                if (!isTabValid(tab, callerEpoch, accountId)) return@withLock 0

                val targetLocation = if (tab == TabSlot.FEED) {
                    NormalizedArticleLocation.FEED
                } else {
                    NormalizedArticleLocation.ARCHIVE
                }
                val targetDbLocation = targetLocation.toDbLocation()

                val preloadedHtmlById = HashMap<String, String>()
                val preloadedInlineFlagsById = HashMap<String, Boolean>()
                for (item in batch.items) {
                    val html = item.htmlContent?.takeIf { it.isNotBlank() } ?: continue
                    val localId = com.epod.reader.backends.model.buildLocalDocId(account, item.remoteId)
                    preloadedHtmlById[localId] = html
                    preloadedInlineFlagsById[localId] = item.isFullTextContent
                }

                val applyOutcome = outboxDbMutex.withLock {
                    if (!isTabValid(tab, callerEpoch, accountId)) return@withLock null
                    val existingTab = documentDao.getByTab(tab.name).associateBy { it.id }
                    val pendingByDoc = outboxDao.getOrderedForTab(tab.name).groupBy { it.docId }
                    val candidateIds = batch.items.map {
                        com.epod.reader.backends.model.buildLocalDocId(account, it.remoteId)
                    }
                    val existingAnyTab = if (tab == TabSlot.FEED) {
                        documentDao.getByIds(candidateIds).associateBy { it.id }
                    } else {
                        emptyMap()
                    }
                    val pendingAnyTab = if (tab == TabSlot.FEED) {
                        outboxDao.getByDocIds(candidateIds).groupBy { it.docId }
                    } else {
                        emptyMap()
                    }

                    val filtered = batch.items.filter { remoteDoc ->
                        val localId = com.epod.reader.backends.model.buildLocalDocId(account, remoteDoc.remoteId)
                        if (tab == TabSlot.FEED) {
                            val crossTabMoved = existingAnyTab[localId]?.tabSlot == TabSlot.LATER.name ||
                                pendingAnyTab[localId]?.any { it.mutationType == MutationTypes.MOVE_TO_LATER } == true
                            if (crossTabMoved) return@filter false
                        }
                        val local = existingTab[localId]
                        val pending = pendingByDoc[localId].orEmpty()
                        val hasPendingLoc = pending.any {
                            it.mutationType == MutationTypes.ARCHIVE_ARTICLE ||
                                it.mutationType == MutationTypes.MOVE_TO_LATER
                        }
                        if (local == null || local.location == targetDbLocation || hasPendingLoc) {
                            true
                        } else {
                            val localBaseline = maxOf(
                                local.remoteUpdatedAtMs,
                                local.lastReadAtMs,
                                local.sortTimestampMs,
                            )
                            if (localBaseline <= 0L) remoteDoc.remoteUpdatedAtMs > 0L else remoteDoc.remoteUpdatedAtMs > localBaseline
                        }
                    }

                    val filteredResult = com.epod.reader.backends.model.BackendSyncResult(
                        items = filtered,
                        authoritativeLocations = emptySet(),
                    )
                    val reconciled = reconciler.reconcileArticlesForTab(
                        documentDao = documentDao,
                        outboxDao = outboxDao,
                        tabSlot = tab,
                        account = account,
                        syncResult = filteredResult,
                        feedCutoffMs = 0L,
                        supportsRemoteProgressSync = caps.supportsRemoteProgressSync,
                        supportsManualFullTextFetch = caps.supportsManualFullTextFetch,
                    )

                    val latestState = tabSyncStateStore.get(tab) ?: currentState
                    var nextHorizon = latestState.oldestFeedCutoffMs
                    if (tab == TabSlot.FEED) {
                        var minHorizon = Long.MAX_VALUE
                        for (e in reconciled.upserts + existingTab.values) {
                            if (e.isArticle && e.location == DocumentLocations.FEED) {
                                val ts = cacheHelper.minPositiveTimestamp(e.feedPublishedAtMs, e.addedAtMs)
                                if (ts < minHorizon) minHorizon = ts
                            }
                        }
                        val fallbackCutoff = (nowMs() - FEED_SYNC_WINDOW_MS).coerceAtLeast(1L)
                        val candidate = if (minHorizon < Long.MAX_VALUE) minHorizon else fallbackCutoff
                        nextHorizon = if (nextHorizon > 0L) minOf(nextHorizon, candidate) else candidate
                    }

                    val nextState = latestState.copy(
                        historyCursor = batch.nextCursor,
                        historyPaginationInitialized = true,
                        historyExhausted = batch.nextCursor == null,
                        oldestFeedCutoffMs = nextHorizon,
                    )
                    tabSyncStateStore.save(tab, nextState)

                    val newCount = reconciled.upserts.count { entity ->
                        entity.location == targetDbLocation &&
                            existingTab[entity.id]?.location != targetDbLocation
                    }
                    newCount to reconciled
                } ?: return@withLock 0

                val reconciled = applyOutcome.second
                for (prunedId in reconciled.prunedContentDocIds) {
                    downloadManager.pruneDocumentContent(prunedId, clearCover = false)
                }
                val inlinePersistedIds = cacheHelper.persistPreloadedInlineHtmlBatch(
                    tab = tab,
                    callerEpoch = callerEpoch,
                    accountId = accountId,
                    entities = reconciled.upserts,
                    existingById = reconciled.existingById,
                    removedIds = reconciled.removedIds,
                    preloadedHtmlById = preloadedHtmlById,
                    preloadedInlineFlagsById = preloadedInlineFlagsById,
                    canAutoDownload = false,
                    syncStartedMs = nowMs(),
                    applyRssFeedBudgetSlice = true,
                )
                if (inlinePersistedIds.isNotEmpty()) {
                    cacheHelper.evictStaleOrExcessUnpinnedCache(syncStartedMs = nowMs())
                }

                val appliedCount = applyOutcome.first
                val updatedState = tabSyncStateStore.get(tab)
                updateTabStatus(tab) {
                    it.copy(
                        isLoadingMoreHistory = false,
                        canLoadMoreHistory = cacheHelper.computeCanLoadMore(tab, updatedState),
                    )
                }
                appliedCount
            } catch (err: Exception) {
                if (err is CancellationException) throw err
                if (err is BackendException.Unauthorized) {
                    accountStore.markNeedsReauth(account.id, true)
                }
                if (err is BackendException.PermanentProtocol && err.statusCode == 400) {
                    outboxDbMutex.withLock {
                        val staleState = tabSyncStateStore.get(tab)
                        if (staleState != null) {
                            tabSyncStateStore.save(
                                tab,
                                staleState.copy(
                                    historyCursor = null,
                                    historyPaginationInitialized = false,
                                    historyExhausted = false,
                                ),
                            )
                        }
                    }
                }
                if (isTabBoundToAccount(tab, callerEpoch, accountId)) {
                    val refreshedState = tabSyncStateStore.get(tab)
                    updateTabStatus(tab) {
                        it.copy(
                            isLoadingMoreHistory = false,
                            needsReauth = err is BackendException.Unauthorized || it.needsReauth,
                            canLoadMoreHistory = cacheHelper.computeCanLoadMore(tab, refreshedState),
                            errorMessage = err.message ?: "Failed to load ${tab.label} history",
                        )
                    }
                }
                0
            }
        }
    }

    suspend fun flushOutboxForTab(tab: TabSlot): Boolean =
        mutationDelegate.flushOutboxForTab(tab)

    suspend fun flushOutbox(): Boolean =
        mutationDelegate.flushOutbox()

    suspend fun recordReadingProgress(
        docId: String,
        progress: Float,
        enqueueSync: Boolean = true,
    ) = mutationDelegate.recordReadingProgress(docId, progress, enqueueSync)

    suspend fun recordCompletedSession(session: CompletedBookSession) =
        mutationDelegate.recordCompletedSession(session)

    suspend fun markArticlesSeen(
        docIds: Collection<String>,
        flushImmediately: Boolean = true,
    ) = mutationDelegate.markArticlesSeen(docIds, flushImmediately)

    suspend fun markArticleUnseen(
        docId: String,
        flushImmediately: Boolean = true,
    ) = mutationDelegate.markArticleUnseen(docId, flushImmediately)

    suspend fun archiveArticle(docId: String) =
        mutationDelegate.archiveArticle(docId)

    suspend fun moveArticleToLater(docId: String) =
        mutationDelegate.moveArticleToLater(docId)

    suspend fun saveExternalUrlToLater(rawUrl: String): Boolean =
        mutationDelegate.saveExternalUrlToLater(rawUrl)

    suspend fun fetchAndStoreFullArticle(docId: String): ReaderDocumentEntity? =
        mutationDelegate.fetchAndStoreFullArticle(docId)

    suspend fun setBookStatus(
        docId: String,
        status: BookStatus,
        preserveProgressOverride: Boolean? = null,
    ): ReaderDocumentEntity? =
        mutationDelegate.setBookStatus(docId, status, preserveProgressOverride)

    suspend fun markBookFinished(docId: String) {
        setBookStatus(docId, BookStatus.FINISHED)
    }

    suspend fun restartFinishedBook(docId: String) {
        setBookStatus(docId, BookStatus.READING, preserveProgressOverride = false)
    }

    suspend fun removeBookDownload(docId: String) =
        mutationDelegate.removeBookDownload(docId)

    suspend fun setDocumentFavorite(docId: String, isFavorite: Boolean) =
        mutationDelegate.setDocumentFavorite(docId, isFavorite)

    suspend fun downloadDocumentNow(docId: String): ReaderDocumentEntity? =
        mutationDelegate.downloadDocumentNow(docId)

    suspend fun clearUnpinnedCache() =
        mutationDelegate.clearUnpinnedCache()

    suspend fun disconnectTab(tab: TabSlot) =
        mutationDelegate.disconnectTab(tab)

    suspend fun signOutAccount(accountId: AccountId) =
        mutationDelegate.signOutAccount(accountId)

    fun onFeedUnseenConsumed() = launchRssFeedBackfill(FeedBackfillTrigger.THRESHOLD)

    fun onColorModeChanged() = launchRssFeedBackfill(FeedBackfillTrigger.MODE_SWITCH)

    fun onWifiReconnected() = launchRssFeedBackfill(FeedBackfillTrigger.WIFI_RECONNECT)

    private fun isRssFeedBound(): Boolean {
        val accId = accountStore.bindingFor(TabSlot.FEED) ?: return false
        val acc = accountStore.accountFor(accId) ?: return false
        return acc.provider != ProviderType.READWISE && !acc.needsReauth
    }

    private fun invalidateFeedBackfill() {
        feedBackfillGeneration.incrementAndGet()
        val existingJob = synchronized(activeFeedBackfillLock) {
            activeFeedBackfillJob.also { activeFeedBackfillJob = null }
        }
        existingJob?.cancel()
    }

    private fun launchRssFeedBackfill(trigger: FeedBackfillTrigger) {
        val scope = prefetchScope ?: return
        if (!isRssFeedBound()) return
        if (trigger == FeedBackfillTrigger.WIFI_RECONNECT || trigger == FeedBackfillTrigger.MODE_SWITCH) {
            val net = networkMonitor.networkStateFlow.value
            if (!net.isConnected || !net.isUnmeteredWifi) return
        }
        val launchContext = if (scope.coroutineContext[ContinuationInterceptor] != null) {
            EmptyCoroutineContext
        } else {
            ioDispatcher
        }
        val job = scope.launch(launchContext, start = CoroutineStart.LAZY) {
            runRssFeedOfflineBackfill(trigger)
        }
        synchronized(activeFeedBackfillLock) {
            activeFeedBackfillJob = job
        }
        job.invokeOnCompletion {
            synchronized(activeFeedBackfillLock) {
                if (activeFeedBackfillJob === job) {
                    activeFeedBackfillJob = null
                }
            }
        }
        if (!isRssFeedBound()) {
            job.cancel()
            return
        }
        job.start()
    }

    suspend fun runRssFeedOfflineBackfill(trigger: FeedBackfillTrigger) = withContext(ioDispatcher) {
        feedPrefetchMutex.withLock {
            val startEpoch = tabEpochs.getValue(TabSlot.FEED).get()
            val startGen = feedBackfillGeneration.get()
            val accountId = accountStore.bindingFor(TabSlot.FEED) ?: return@withLock
            val account = accountStore.accountFor(accountId) ?: return@withLock
            if (account.provider == ProviderType.READWISE || account.needsReauth) return@withLock
            val feedBackend = runCatching {
                backendRegistry.providerFor(account.provider).feedBackend()
            }.getOrNull() ?: return@withLock

            fun isBackfillValid(): Boolean =
                feedBackfillGeneration.get() == startGen &&
                    isTabValid(TabSlot.FEED, startEpoch, accountId)

            // Stage A: Unseen HTML top-up (up to 1,000 oldest-first; respects wifiOnlyDownloadsFlow)
            if (trigger != FeedBackfillTrigger.MODE_SWITCH &&
                isBackfillValid() &&
                networkMonitor.canDownload(wifiOnly = preferences.wifiOnlyDownloadsFlow.value)
            ) {
                val unseenOrdered = outboxDbMutex.withLock {
                    documentDao.getRssFeedUnseenOrdered(TabSlot.FEED.name)
                }.filter { it.accountId == accountId.value }

                val targetHtmlWindow = unseenOrdered.take(MAX_CACHED_RSS_FEED_HTML_DOCS)
                val cachedHtmlCount = targetHtmlWindow.count {
                    it.isDownloaded && downloadManager.hasValidLocalContent(it)
                }
                val shouldRunStageA = trigger != FeedBackfillTrigger.THRESHOLD ||
                    cachedHtmlCount < RSS_FEED_UNSEEN_HTML_LOW_WATER
                if (shouldRunStageA) {
                    val missingHtmlDocs = targetHtmlWindow.filter {
                        !(it.isDownloaded && downloadManager.hasValidLocalContent(it))
                    }
                    for (chunk in missingHtmlDocs.chunked(FEED_HTML_BACKFILL_CHUNK_SIZE)) {
                        currentCoroutineContext().ensureActive()
                        if (!isBackfillValid() ||
                            !networkMonitor.canDownload(wifiOnly = preferences.wifiOnlyDownloadsFlow.value)
                        ) {
                            break
                        }
                        val remoteByLocalEntity = chunk.associateBy { it.remoteId }
                        val fetchedDocs = try {
                            feedBackend.fetchArticlesHtmlByIds(account, chunk.map { it.remoteId })
                        } catch (e: CancellationException) {
                            throw e
                        } catch (e: BackendException.Unauthorized) {
                            accountStore.markNeedsReauth(account.id, true)
                            break
                        } catch (_: Throwable) {
                            break
                        }
                        if (!isBackfillValid()) break

                        val prepared = ArrayList<PreparedInlineArticleFiles>(fetchedDocs.size)
                        for (remoteDoc in fetchedDocs) {
                            val rawHtml = remoteDoc.htmlContent?.takeIf { it.isNotBlank() } ?: continue
                            val localEntity = remoteByLocalEntity[remoteDoc.remoteId] ?: continue
                            val files = runCatching {
                                downloadManager.prepareRawInlineHtmlFile(
                                    doc = localEntity,
                                    rawHtmlContent = rawHtml,
                                    isFullText = remoteDoc.isFullTextContent,
                                    skipIfAlreadyDownloaded = true,
                                    requireExistingRow = true,
                                )
                            }.onFailure { if (it is CancellationException) throw it }.getOrNull()
                            if (files != null) {
                                prepared.add(files)
                            }
                        }
                        if (prepared.isEmpty()) continue

                        val rejectedToDelete = ArrayList<String>()
                        outboxDbMutex.withLock {
                            runInTransaction {
                                if (!isBackfillValid()) {
                                    rejectedToDelete.addAll(prepared.map { it.docId })
                                    return@runInTransaction
                                }
                                val liveById = documentDao.getByIds(prepared.map { it.docId }).associateBy { it.id }
                                val updates = ArrayList<InlineHtmlUpdate>(prepared.size)
                                for (item in prepared) {
                                    val live = liveById[item.docId]
                                    if (live != null &&
                                        live.tabSlot == TabSlot.FEED.name &&
                                        live.location == DocumentLocations.FEED &&
                                        !(live.isFullTextFetched && !item.isFullText)
                                    ) {
                                        updates.add(
                                            InlineHtmlUpdate(
                                                id = item.docId,
                                                isFullText = item.isFullText,
                                                localContentPath = item.htmlFile.absolutePath,
                                                charCount = maxOf(item.charCount, live.charCount),
                                            ),
                                        )
                                    } else if (live == null || live.location == DocumentLocations.ARCHIVE || !live.isDownloaded) {
                                        rejectedToDelete.add(item.docId)
                                    }
                                }
                                if (updates.isNotEmpty()) {
                                    documentDao.updateFullTextBatch(updates)
                                }
                            }
                        }
                        for (rejectedId in rejectedToDelete) {
                            val live = outboxDbMutex.withLock { documentDao.getById(rejectedId) }
                            if (live == null || !live.isDownloaded) {
                                downloadManager.deleteDocumentLocalFiles(rejectedId)
                            }
                        }
                    }
                }
            }

            // Stage B: 300-doc mode-matched image prefetch (strictly unmetered Wi-Fi)
            fun isUnmeteredWifiOnline(): Boolean {
                val net = networkMonitor.networkStateFlow.value
                return net.isConnected && net.isUnmeteredWifi
            }
            if (!isBackfillValid() || !isUnmeteredWifiOnline()) return@withLock

            val colorMode = artworkRepository.isColorMode
            val unseenForImages = outboxDbMutex.withLock {
                documentDao.getRssFeedUnseenOrdered(TabSlot.FEED.name)
            }
                .filter { it.accountId == accountId.value && it.isDownloaded && downloadManager.hasValidLocalContent(it) }
                .take(MAX_PREFETCHED_RSS_FEED_IMAGE_DOCS)

            val prefetchedCount = unseenForImages.count {
                downloadManager.hasFeedImagePrefetchMarker(it.id, colorMode)
            }
            if (trigger == FeedBackfillTrigger.THRESHOLD &&
                prefetchedCount >= RSS_FEED_UNSEEN_IMAGE_LOW_WATER
            ) {
                return@withLock
            }

            for (doc in unseenForImages) {
                currentCoroutineContext().ensureActive()
                if (!isBackfillValid() ||
                    !isUnmeteredWifiOnline() ||
                    artworkRepository.isColorMode != colorMode
                ) {
                    break
                }
                if (downloadManager.hasFeedImagePrefetchMarker(doc.id, colorMode)) continue
                try {
                    downloadManager.prefetchFeedArticleImages(
                        doc = doc,
                        colorMode = colorMode,
                    ) {
                        isBackfillValid() &&
                            isUnmeteredWifiOnline() &&
                            artworkRepository.isColorMode == colorMode
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Throwable) {
                    // Best-effort per-article prefetch
                }
            }
        }
    }

    companion object {
        const val LEGACY_READWISE_ACCOUNT_ID = com.epod.reader.backends.model.LEGACY_READWISE_ACCOUNT_ID
        const val FEED_SYNC_WINDOW_MS = SyncCacheAndAutoDownloadHelper.FEED_SYNC_WINDOW_MS
        const val UNPINNED_CACHE_TTL_MS = SyncCacheAndAutoDownloadHelper.UNPINNED_CACHE_TTL_MS
        const val MAX_UNPINNED_CACHED_DOCS = SyncCacheAndAutoDownloadHelper.MAX_UNPINNED_CACHED_DOCS
        const val RSS_FEED_CACHE_TTL_MS = SyncCacheAndAutoDownloadHelper.RSS_FEED_CACHE_TTL_MS
        const val MAX_CACHED_RSS_FEED_HTML_DOCS = SyncCacheAndAutoDownloadHelper.MAX_CACHED_RSS_FEED_HTML_DOCS
        const val RSS_FEED_UNSEEN_HTML_LOW_WATER = SyncCacheAndAutoDownloadHelper.RSS_FEED_UNSEEN_HTML_LOW_WATER
        const val MAX_PREFETCHED_RSS_FEED_IMAGE_DOCS = SyncCacheAndAutoDownloadHelper.MAX_PREFETCHED_RSS_FEED_IMAGE_DOCS
        const val RSS_FEED_UNSEEN_IMAGE_LOW_WATER = SyncCacheAndAutoDownloadHelper.RSS_FEED_UNSEEN_IMAGE_LOW_WATER
        private const val FEED_HTML_BACKFILL_CHUNK_SIZE = 100
    }
}

internal suspend fun pruneOrphanedFaviconsSnapshot(
    faviconCacheRepository: FaviconCacheRepository?,
    outboxDbMutex: Mutex,
    loadActiveDocs: suspend () -> List<ReaderDocumentEntity>,
) {
    if (faviconCacheRepository == null) return
    val snapshotEpoch = faviconCacheRepository.currentWriteEpoch()
    val activeDocs = outboxDbMutex.withLock { loadActiveDocs() }
    val activeSafeStems = FaviconKeyResolver.extractAllActiveSafeStems(activeDocs)
    faviconCacheRepository.pruneOrphanedFavicons(
        activeSafeStems = activeSafeStems,
        preserveEpochAfter = snapshotEpoch,
    )
}
