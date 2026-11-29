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
import com.epod.reader.backends.model.buildSaveUrlOutboxDocId
import java.io.IOException
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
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
) {
    private val tabSyncMutexes = TabSlot.entries.associateWith { Mutex() }
    private val tabFlushMutexes = TabSlot.entries.associateWith { Mutex() }
    private val outboxDbMutex = Mutex()
    private val cacheEvictionMutex = Mutex()
    private val integrityMutex = Mutex()
    private val tabStatusLock = Any()
    private val tabEpochs = TabSlot.entries.associateWith { AtomicLong(0L) }
    private val activeTabJobs = ConcurrentHashMap<TabSlot, Job>()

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
        nowMs = nowMs,
        onDocumentSavedToLater = ::reconcileNewlySavedLaterDocument,
    )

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
                val legacyIds = documentDao.getAll()
                    .filter { it.accountId == LEGACY_READWISE_ACCOUNT_ID }
                    .map { it.id }
                outboxDbMutex.withLock {
                    documentDao.deleteOrphanedAccountRows(validNonLegacyIds)
                    outboxDao.deleteOrphanedAccountMutations(validNonLegacyIds)
                    tabSyncStateStore.clearAll()
                    sessionTracker.clearAndDiscard()
                    preferences.persistedBookSessionJson = null
                    preferences.setLastReadBookId(null)
                }
                for (id in legacyIds) {
                    if (documentDao.getById(id) == null) {
                        downloadManager.pruneDocumentContent(id, clearCover = true)
                    }
                }
                artworkRepository.pruneOrphanedCovers(documentDao.getAllBookIds().toHashSet())
                accountStore.clearPendingLegacyResidualWipe()
                return@withLock false
            }

            val snapshot = accountStore.stateFlow.value
            val validAccountIds = snapshot.accounts.mapTo(HashSet()) { it.id.value }
            val idsToPrune = HashSet<String>()

            outboxDbMutex.withLock {
                val allDocs = documentDao.getAll()
                for (doc in allDocs) {
                    val tabBoundAccount = accountStore.bindingFor(doc.resolvedTabSlot)?.value
                    val accountMissing = doc.accountId !in validAccountIds
                    val tabMismatch = tabBoundAccount == null || tabBoundAccount != doc.accountId
                    if (accountMissing || tabMismatch) {
                        idsToPrune.add(doc.id)
                    }
                }

                if (idsToPrune.isNotEmpty()) {
                    documentDao.deleteByIds(idsToPrune.toList())
                }
                documentDao.deleteOrphanedAccountRows(validAccountIds)
                outboxDao.deleteOrphanedAccountMutations(validAccountIds)

                val mismatchedOutboxIds = outboxDao.getAllOrdered().mapNotNull { mutation ->
                    val slot = TabSlot.entries.firstOrNull { it.name == mutation.tabSlot }
                    val boundId = slot?.let(accountStore::bindingFor)?.value
                    if (boundId == null || mutation.accountId != boundId) mutation.id else null
                }
                if (mismatchedOutboxIds.isNotEmpty()) {
                    outboxDao.deleteByIds(mismatchedOutboxIds)
                }

                for (tab in TabSlot.entries) {
                    val boundId = accountStore.bindingFor(tab)
                    if (boundId == null) {
                        documentDao.deleteByTab(tab.name)
                        outboxDao.deleteByTab(tab.name)
                        tabSyncStateStore.clear(tab)
                        if (tab == TabSlot.BOOKS) {
                            sessionTracker.clearAndDiscard()
                            preferences.persistedBookSessionJson = null
                            preferences.setLastReadBookId(null)
                        }
                    }
                }
            }

            for (id in idsToPrune) {
                if (documentDao.getById(id) == null) {
                    downloadManager.pruneDocumentContent(id, clearCover = true)
                }
            }
            if (idsToPrune.isNotEmpty()) {
                artworkRepository.pruneOrphanedCovers(documentDao.getAllBookIds().toHashSet())
            }
            true
        }
    }

    suspend fun syncAll(
        forceFullSync: Boolean = false,
        reconcileBooksCatalog: Boolean = false,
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
        val (sharedReadwiseWatermarks, includeRawBookUrlsInDelta) = computeReadwiseCycleHints(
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
        evictStaleOrExcessUnpinnedCache(syncStartedMs = nowMs())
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
            tabSyncMutexes.getValue(tab).withLock {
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
                    var nextSyncState: TabSyncState
                    val reconcileOutcome: CatalogReconciler.ReconcileOutcome

                    when (tab) {
                        TabSlot.FEED -> {
                            val feedBackend = provider.feedBackend() ?: return@withLock false
                            val result = feedBackend.syncFeed(
                                account = account,
                                syncState = previousSyncState,
                                forceFullSync = forceFullSync,
                                feedWindowCutoffMs = feedWindowCutoffMs,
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
                                )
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
                            downloadManager.pruneDocumentContent(removedId, clearCover = true)
                        }
                    }
                    for (prunedId in reconcileOutcome.prunedContentDocIds) {
                        downloadManager.pruneDocumentContent(prunedId, clearCover = false)
                    }
                    if (tab == TabSlot.BOOKS && reconcileOutcome.removedIds.isNotEmpty()) {
                        artworkRepository.pruneOrphanedCovers(documentDao.getAllBookIds().toHashSet())
                    }

                    if (!isTabValid(tab, startEpoch, account.id)) {
                        return@withLock false
                    }

                    preferences.setLastSyncEpochMs(syncStartedMs)

                    // Persist inline RSS/excerpt HTML immediately with preserve-full-text & budget guards
                    val inlinePersistedIds = persistPreloadedInlineHtmlBatch(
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
                        evictStaleOrExcessUnpinnedCache(syncStartedMs = syncStartedMs)
                    }

                    // Auto-downloads and book series sniffing
                    if (canAutoDownload && isTabValid(tab, startEpoch, account.id)) {
                        val dbPending = documentDao.getPendingAutoDownloadCandidatesForTab(tab.name)
                        val candidates = (reconcileOutcome.upserts + dbPending)
                            .distinctBy { it.id }
                            .filterNot { it.id in inlinePersistedIds }

                        val extraRawUrls = if (tab == TabSlot.BOOKS) {
                            val unscanned = documentDao.getUnscannedBookCandidates()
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
                        } else {
                            emptyMap()
                        }

                        runTabAutoDownloads(
                            tab = tab,
                            providerDisplayName = providerLabel,
                            accountId = account.id,
                            entities = candidates,
                            preloadedHtmlById = preloadedHtmlById,
                            preloadedRawUrlById = extraRawUrls,
                            isInitialSync = isInitialBootstrap,
                            callerEpoch = startEpoch,
                        )
                    }

                    val canLoadMore = computeCanLoadMore(tab, nextSyncState)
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
                }
            }
        } finally {
            if (currentJob != null) {
                activeTabJobs.remove(tab, currentJob)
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
                                val ts = minPositiveTimestamp(e.feedPublishedAtMs, e.addedAtMs)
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
                val inlinePersistedIds = persistPreloadedInlineHtmlBatch(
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
                    evictStaleOrExcessUnpinnedCache(syncStartedMs = nowMs())
                }

                val appliedCount = applyOutcome.first
                val updatedState = tabSyncStateStore.get(tab)
                updateTabStatus(tab) {
                    it.copy(
                        isLoadingMoreHistory = false,
                        canLoadMoreHistory = computeCanLoadMore(tab, updatedState),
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
                            canLoadMoreHistory = computeCanLoadMore(tab, refreshedState),
                            errorMessage = err.message ?: "Failed to load ${tab.label} history",
                        )
                    }
                }
                0
            }
        }
    }

    suspend fun flushOutboxForTab(tab: TabSlot): Boolean = withContext(ioDispatcher) {
        val callerEpoch = tabEpochs.getValue(tab).get()
        val accountId = accountStore.bindingFor(tab) ?: return@withContext false
        if (!isTabValid(tab, callerEpoch, accountId) || !networkMonitor.isOnline) {
            return@withContext false
        }
        val outcome = outboxProcessor.flushPendingOutboxForTab(tab)
        if (outcome.unauthorized) {
            updateTabStatus(tab) {
                it.copy(needsReauth = true, errorMessage = outcome.lastErrorMessage)
            }
        } else if (!outcome.allSucceeded && outcome.lastErrorMessage != null &&
            isTabBoundToAccount(tab, callerEpoch, accountId)
        ) {
            updateTabStatus(tab) { it.copy(errorMessage = outcome.lastErrorMessage) }
        }
        outcome.allSucceeded
    }

    suspend fun flushOutbox(): Boolean = withContext(ioDispatcher) {
        if (!networkMonitor.isOnline) return@withContext false
        var allOk = true
        for (tab in TabSlot.entries) {
            if (accountStore.bindingFor(tab) != null) {
                if (!flushOutboxForTab(tab)) {
                    allOk = false
                }
            }
        }
        allOk
    }

    suspend fun recordReadingProgress(
        docId: String,
        progress: Float,
        enqueueSync: Boolean = true,
    ) {
        val cleanId = docId.trim()
        val clamped = progress.takeIf { it.isFinite() }?.coerceIn(0f, 1f) ?: return
        if (cleanId.isEmpty()) return
        withContext(ioDispatcher) {
            outboxDbMutex.withLock {
                val existing = documentDao.getById(cleanId) ?: return@withLock
                val tab = existing.resolvedTabSlot
                val accountId = AccountId(existing.accountId)
                val callerEpoch = tabEpochs.getValue(tab).get()
                if (!isTabBoundToAccount(tab, callerEpoch, accountId)) return@withLock
                val account = accountStore.accountFor(accountId) ?: return@withLock
                val supportsProgress = backendRegistry.capabilitiesFor(account, tab)
                    .supportsRemoteProgressSync

                val now = nowMs()
                val persistedProgress = if (existing.isDnfBook) existing.readingProgress else clamped
                documentDao.updateLocalProgress(
                    id = cleanId,
                    readingProgress = persistedProgress,
                    lastReadAtMs = now,
                )
                if (enqueueSync && supportsProgress && !existing.isDoneBook) {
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
                        createdAtMs = now,
                    )
                }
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
        flushImmediately: Boolean = true,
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
                        documentDao.updateSeenState(idsToMark, isSeen = true)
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
                        flushNeeded = true
                    } else {
                        flushNeeded = tabOutbox.isNotEmpty()
                    }
                }
                flushNeeded
            }
            if (flushImmediately && shouldFlush) {
                flushOutboxIfIdleForTab(TabSlot.FEED, callerEpoch, accountId)
            }
        }
    }

    suspend fun markArticleUnseen(docId: String) {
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
                documentDao.upsert(
                    existing.copy(
                        isSeen = false,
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
                true
            }
            if (updated) {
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
            val updated = outboxDbMutex.withLock {
                if (!isTabBoundToAccount(TabSlot.LATER, laterEpoch, laterAccountId)) return@withLock null
                val existing = documentDao.getById(cleanId) ?: return@withLock null
                val now = nowMs()
                val hasValidLocal = downloadManager.hasValidLocalContent(existing)
                val wasFeed = existing.location == DocumentLocations.FEED
                val next = existing.copy(
                    tabSlot = TabSlot.LATER.name,
                    providerId = laterAccount.provider.id,
                    accountId = laterAccount.id.value,
                    location = DocumentLocations.LATER,
                    isSeen = if (wasFeed) true else existing.isSeen,
                    isDownloaded = hasValidLocal,
                    localContentPath = if (hasValidLocal) existing.localContentPath else null,
                    sortTimestampMs = maxOf(now, existing.addedAtMs),
                )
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
                next
            } ?: return@withContext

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

    suspend fun saveExternalUrlToLater(rawUrl: String): Boolean {
        val normalizedUrl = resolveExternalHttpUrl(rawUrl) ?: return false
        val laterAccountId = accountStore.bindingFor(TabSlot.LATER) ?: return false
        val laterAccount = accountStore.accountFor(laterAccountId) ?: return false
        val laterCaps = backendRegistry.capabilitiesFor(laterAccount, TabSlot.LATER)
        if (!laterCaps.supportsSaveUrl) return false

        val callerEpoch = tabEpochs.getValue(TabSlot.LATER).get()
        if (!isTabBoundToAccount(TabSlot.LATER, callerEpoch, laterAccountId)) return false

        val syntheticDocId = buildSaveUrlOutboxDocId(laterAccountId, normalizedUrl)
        val payloadJson = SharedJson.json.encodeToString(
            SaveUrlMutationPayload.serializer(),
            SaveUrlMutationPayload(url = normalizedUrl),
        )
        return withContext(ioDispatcher) {
            val updatedArticles = outboxDbMutex.withLock {
                if (!isTabBoundToAccount(TabSlot.LATER, callerEpoch, laterAccountId)) return@withLock null
                val now = nowMs()
                // Match strictly within LATER tab for the active laterAccountId
                val matchingLaterArticles = documentDao.getByTabAndAccount(
                    tabSlot = TabSlot.LATER.name,
                    accountId = laterAccount.id.value,
                ).filter {
                    it.isArticle && resolveExternalHttpUrl(it.sourceUrl) == normalizedUrl
                }
                if (matchingLaterArticles.isNotEmpty()) {
                    outboxDao.deleteByDocsAndTypesForTab(
                        tabSlot = TabSlot.LATER.name,
                        docIds = listOf(syntheticDocId),
                        types = listOf(MutationTypes.SAVE_URL_TO_LATER),
                    )
                    val updatedList = ArrayList<ReaderDocumentEntity>(matchingLaterArticles.size)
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

    private suspend fun reconcileNewlySavedLaterDocument(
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
            val localId = com.epod.reader.backends.model.buildLocalDocId(account, normalized.remoteId)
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
                accountStore.markNeedsReauth(account.id, true)
                if (isTabBoundToAccount(tabSlot, callerEpoch, accountId)) {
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

    suspend fun setBookStatus(
        docId: String,
        status: BookStatus,
        preserveProgressOverride: Boolean? = null,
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
                supportsSessions &&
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
                if (closedSession != null) {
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
                next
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

    suspend fun markBookFinished(docId: String) {
        setBookStatus(docId, BookStatus.FINISHED)
    }

    suspend fun restartFinishedBook(docId: String) {
        setBookStatus(docId, BookStatus.READING, preserveProgressOverride = false)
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
                Triple(tab, callerEpoch, accountId)
            } ?: return@withContext
            flushOutboxIfIdleForTab(target.first, target.second, target.third)
        }
    }

    suspend fun downloadDocumentNow(docId: String): ReaderDocumentEntity? {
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
                downloadManager.downloadDocument(doc)
            } catch (err: BackendException.Deleted) {
                purgeRemoteDeletedDocument(docId, tab, callerEpoch, accountId)
                throw err
            }
        }
    }

    suspend fun clearUnpinnedCache() = withContext(ioDispatcher) {
        val allDocs = documentDao.getAll()
        val pinnedIds = allDocs.filter(::isPinnedDocument).mapTo(HashSet()) { it.id }
        downloadManager.clearUnpinnedCache(pinnedIds)
    }

    suspend fun disconnectTab(tab: TabSlot) {
        disconnectTabInternal(tab = tab, unbindInAccountStore = true)
    }

    suspend fun signOutAccount(accountId: AccountId) {
        val boundTabs = TabSlot.entries.filter { accountStore.bindingFor(it) == accountId }
        for (tab in boundTabs) {
            disconnectTabInternal(tab = tab, unbindInAccountStore = false)
        }
        val removedProvider = accountStore.accountFor(accountId)?.provider
        if (removedProvider != null) {
            runCatching { backendRegistry.providerFor(removedProvider).booksBackend()?.clearSessionCache(accountId) }
        }
        accountStore.removeAccount(accountId)
        if (!accountStore.hasAnyConfiguredTab()) {
            onAllTabsDisconnected?.invoke()
        }
    }

    private suspend fun disconnectTabInternal(
        tab: TabSlot,
        unbindInAccountStore: Boolean,
    ) {
        val prevAccountId = accountStore.bindingFor(tab)
        tabEpochs.getValue(tab).incrementAndGet()
        downloadManager.invalidateTabDownloads(tab)
        activeTabJobs.remove(tab)?.cancel()

        withContext(ioDispatcher) {
            tabSyncMutexes.getValue(tab).withLock {
                tabFlushMutexes.getValue(tab).withLock {
                    val idsToDelete = outboxDbMutex.withLock {
                        val ids = documentDao.getIdsByTab(tab.name)
                        documentDao.deleteByTab(tab.name)
                        outboxDao.deleteByTab(tab.name)
                        tabSyncStateStore.clear(tab)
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
                        if (unbindInAccountStore) {
                            accountStore.unbindTab(tab)
                        }
                        ids
                    }

                    if (tab == TabSlot.FEED) {
                        runCatching { onFeedDisconnected?.invoke() }
                    }

                    for (id in idsToDelete) {
                        if (documentDao.getById(id) == null) {
                            downloadManager.pruneDocumentContent(id, clearCover = true)
                        }
                    }
                    if (tab == TabSlot.BOOKS) {
                        artworkRepository.pruneOrphanedCovers(documentDao.getAllBookIds().toHashSet())
                    }

                    updateTabStatus(tab) {
                        TabSyncStatus(tab = tab)
                    }
                }
            }
            if (unbindInAccountStore && !accountStore.hasAnyConfiguredTab()) {
                onAllTabsDisconnected?.invoke()
            }
        }
    }

    private suspend fun purgeRemoteDeletedDocument(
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
        if (documentDao.getById(docId) == null) {
            downloadManager.pruneDocumentContent(docId, clearCover = true)
        }
        if (tab == TabSlot.BOOKS) {
            artworkRepository.pruneOrphanedCovers(documentDao.getAllBookIds().toHashSet())
        }
    }

    private fun isPinnedDocument(doc: ReaderDocumentEntity): Boolean = when (doc.kind) {
        DocumentKinds.ARTICLE -> doc.location == DocumentLocations.LATER
        DocumentKinds.BOOK -> doc.resolvedBookStatus == BookStatus.READING
        else -> false
    }

    private fun isRssFeedHtmlBudgetDoc(doc: ReaderDocumentEntity): Boolean =
        doc.tabSlot == TabSlot.FEED.name &&
            doc.providerId != ProviderType.READWISE.id

    private suspend fun persistPreloadedInlineHtmlBatch(
        tab: TabSlot,
        callerEpoch: Long,
        accountId: AccountId,
        entities: List<ReaderDocumentEntity>,
        existingById: Map<String, ReaderDocumentEntity>,
        removedIds: Collection<String>,
        preloadedHtmlById: Map<String, String>,
        preloadedInlineFlagsById: Map<String, Boolean>,
        canAutoDownload: Boolean,
        syncStartedMs: Long,
        applyRssFeedBudgetSlice: Boolean,
    ): Set<String> {
        if (preloadedHtmlById.isEmpty() || entities.isEmpty()) return emptySet()

        val rssTtlCutoffMs = syncStartedMs - RSS_FEED_CACHE_TTL_MS
        val allowedRssFeedIds: Set<String>? = if (tab == TabSlot.FEED && applyRssFeedBudgetSlice) {
            val removedSet = removedIds.toHashSet()
            val entityIds = entities.mapTo(HashSet(entities.size)) { it.id }
            val candidates = ArrayList<ReaderDocumentEntity>()
            for (doc in existingById.values) {
                if (doc.id !in removedSet &&
                    doc.id !in entityIds &&
                    isRssFeedHtmlBudgetDoc(doc) &&
                    !isPinnedDocument(doc) &&
                    (doc.isDownloaded || !doc.localContentPath.isNullOrBlank()) &&
                    maxOf(doc.lastReadAtMs, doc.addedAtMs) >= rssTtlCutoffMs
                ) {
                    candidates.add(doc)
                }
            }
            for (doc in entities) {
                if (isRssFeedHtmlBudgetDoc(doc) &&
                    !isPinnedDocument(doc) &&
                    maxOf(doc.lastReadAtMs, doc.addedAtMs) >= rssTtlCutoffMs &&
                    (preloadedHtmlById.containsKey(doc.id) || doc.isDownloaded || !doc.localContentPath.isNullOrBlank())
                ) {
                    candidates.add(doc)
                }
            }
            candidates
                .sortedWith(RSS_EVICTION_PRIORITY_COMPARATOR)
                .take(MAX_CACHED_RSS_FEED_HTML_DOCS)
                .mapTo(HashSet()) { it.id }
        } else {
            null
        }

        val persistedIds = HashSet<String>()
        for (entity in entities) {
            if (!isTabValid(tab, callerEpoch, accountId)) break
            if (entity.location == DocumentLocations.ARCHIVE) continue
            val rawHtml = preloadedHtmlById[entity.id] ?: continue
            val existingLocal = existingById[entity.id]
            val isFullText = preloadedInlineFlagsById[entity.id] == true
            if (existingLocal?.isFullTextFetched == true && !isFullText) {
                continue
            }
            if (isRssFeedHtmlBudgetDoc(entity) && !isPinnedDocument(entity)) {
                if (maxOf(entity.lastReadAtMs, entity.addedAtMs) < rssTtlCutoffMs) {
                    continue
                }
                if (allowedRssFeedIds != null && entity.id !in allowedRssFeedIds) {
                    continue
                }
            }
            if (existingLocal != null &&
                existingLocal.isDownloaded &&
                downloadManager.hasValidLocalContent(existingLocal) &&
                !(isFullText && !existingLocal.isFullTextFetched) &&
                (entity.location == DocumentLocations.LATER || existingLocal.remoteUpdatedAtMs >= entity.remoteUpdatedAtMs)
            ) {
                continue
            }
            runCatching {
                downloadManager.persistInlineArticleHtml(
                    doc = entity,
                    rawHtmlContent = rawHtml,
                    isFullText = isFullText,
                    downloadInlineImages = (tab == TabSlot.LATER && entity.location == DocumentLocations.LATER && canAutoDownload),
                )
                persistedIds.add(entity.id)
            }.onFailure { if (it is CancellationException) throw it }
        }
        return persistedIds
    }

    private suspend fun evictStaleOrExcessUnpinnedCache(syncStartedMs: Long) {
        cacheEvictionMutex.withLock {
            val unpinned = outboxDbMutex.withLock {
                documentDao.getAll().filter { doc ->
                    !isPinnedDocument(doc) && (doc.isDownloaded || !doc.localContentPath.isNullOrBlank())
                }
            }
            if (unpinned.isEmpty()) return@withLock

            val candidatesToPrune = ArrayList<String>()

            // Partition 1: RSS-inline FEED articles (Feedbin / GReader) -> 500 docs / 14d TTL
            val rssTtlCutoffMs = syncStartedMs - RSS_FEED_CACHE_TTL_MS
            val rssDocs = unpinned.filter(::isRssFeedHtmlBudgetDoc)
                .sortedWith(RSS_EVICTION_PRIORITY_COMPARATOR)
            for ((index, doc) in rssDocs.withIndex()) {
                val activityMs = maxOf(doc.lastReadAtMs, doc.addedAtMs)
                if (index >= MAX_CACHED_RSS_FEED_HTML_DOCS || activityMs < rssTtlCutoffMs) {
                    candidatesToPrune.add(doc.id)
                }
            }

            // Partition 2: LATER (ARCHIVE) + BOOKS (!READING) + Readwise FEED -> 25 docs / 7d TTL
            val standardTtlCutoffMs = syncStartedMs - UNPINNED_CACHE_TTL_MS
            val standardDocs = unpinned.filterNot(::isRssFeedHtmlBudgetDoc)
                .sortedWith(
                    compareByDescending<ReaderDocumentEntity> { maxOf(it.lastReadAtMs, it.addedAtMs) }
                        .thenBy { it.id },
                )
            for ((index, doc) in standardDocs.withIndex()) {
                val activityMs = maxOf(doc.lastReadAtMs, doc.addedAtMs)
                if (index >= MAX_UNPINNED_CACHED_DOCS || activityMs < standardTtlCutoffMs) {
                    candidatesToPrune.add(doc.id)
                }
            }

            for (docId in candidatesToPrune) {
                val stillUnpinned = outboxDbMutex.withLock {
                    val current = documentDao.getById(docId)
                    current != null && !isPinnedDocument(current)
                }
                if (stillUnpinned) {
                    downloadManager.pruneDocumentContent(docId, clearCover = false)
                }
            }
        }
    }

    private suspend fun runTabAutoDownloads(
        tab: TabSlot,
        providerDisplayName: String,
        accountId: AccountId,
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
                    if (entity.location == DocumentLocations.LATER &&
                        !downloadManager.hasValidLocalContent(entity)
                    ) {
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
            val downloadLabel = if (tab == TabSlot.BOOKS) {
                "Downloading $providerDisplayName books…"
            } else {
                "Downloading ${tab.label} articles…"
            }

            updateTabStatus(tab) {
                it.copy(
                    syncProgress = SyncProgress(
                        active = true,
                        isInitialSync = isInitialSync,
                        message = downloadLabel,
                        completed = 0,
                        total = totalDownloadWork,
                    ),
                )
            }

            for (article in pendingArticles) {
                if (!isTabValid(tab, callerEpoch, accountId) ||
                    !networkMonitor.canDownload(wifiOnly = preferences.wifiOnlyDownloadsFlow.value)
                ) {
                    return
                }
                runCatching {
                    downloadManager.downloadArticle(
                        doc = article,
                        preloadedHtml = preloadedHtmlById[article.id],
                    )
                }.onFailure { if (it is CancellationException) throw it }
                completedWork++
                updateTabStatus(tab) {
                    it.copy(
                        syncProgress = SyncProgress(
                            active = true,
                            isInitialSync = isInitialSync,
                            message = downloadLabel,
                            completed = completedWork,
                            total = totalDownloadWork,
                        ),
                    )
                }
            }

            for (book in pendingBookDownloads) {
                if (!isTabValid(tab, callerEpoch, accountId) ||
                    !networkMonitor.canDownload(wifiOnly = preferences.wifiOnlyDownloadsFlow.value)
                ) {
                    return
                }
                var bookPurged = false
                if (book.localCoverPath == null && !book.coverUrl.isNullOrBlank()) {
                    runCatching {
                        val coverFile = artworkRepository.getOrFetchCoverFile(
                            cacheKey = book.id,
                            remoteUrl = book.coverUrl,
                        )
                        if (coverFile != null && isTabValid(tab, callerEpoch, accountId)) {
                            documentDao.updateLocalCoverPath(book.id, coverFile.absolutePath)
                        }
                    }.onFailure { if (it is CancellationException) throw it }
                }
                if (book.resolvedBookStatus == BookStatus.READING &&
                    !downloadManager.hasValidLocalContent(book)
                ) {
                    val downloaded = try {
                        downloadManager.downloadDocument(
                            doc = book,
                            preloadedRawSourceUrl = preloadedRawUrlById[book.id],
                        )
                    } catch (err: CancellationException) {
                        throw err
                    } catch (_: BackendException.Deleted) {
                        purgeRemoteDeletedDocument(book.id, TabSlot.BOOKS, callerEpoch, accountId)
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
                updateTabStatus(tab) {
                    it.copy(
                        syncProgress = SyncProgress(
                            active = true,
                            isInitialSync = isInitialSync,
                            message = downloadLabel,
                            completed = completedWork,
                            total = totalDownloadWork,
                        ),
                    )
                }
            }
        }

        if (tab == TabSlot.BOOKS) {
            val pendingSeriesScans = (uniqueEntities + documentDao.getUnscannedBookCandidates())
                .distinctBy { it.id }
                .filter { entity ->
                    entity.isBook &&
                        !entity.seriesMetadataScanned &&
                        entity.id !in downloadedBookIds &&
                        entity.id !in purgedBookIds
                }
            if (pendingSeriesScans.isNotEmpty()) {
                var scannedWork = 0
                val totalScanWork = pendingSeriesScans.size
                val seriesLabel = "Scanning book series…"
                updateTabStatus(tab) {
                    it.copy(
                        syncProgress = SyncProgress(
                            active = true,
                            isInitialSync = isInitialSync,
                            message = seriesLabel,
                            completed = 0,
                            total = totalScanWork,
                        ),
                    )
                }
                for (book in pendingSeriesScans) {
                    if (!isTabValid(tab, callerEpoch, accountId) ||
                        !networkMonitor.canDownload(wifiOnly = preferences.wifiOnlyDownloadsFlow.value)
                    ) {
                        return
                    }
                    val current = documentDao.getById(book.id) ?: continue
                    if (!current.seriesMetadataScanned) {
                        if (downloadManager.hasValidLocalContent(current)) {
                            runCatching {
                                downloadManager.scanLocalBookSeriesMetadata(current)
                            }.onFailure { if (it is CancellationException) throw it }
                        } else {
                            try {
                                downloadManager.sniffRemoteBookSeriesMetadata(
                                    doc = current,
                                    preloadedRawSourceUrl = preloadedRawUrlById[book.id],
                                )
                            } catch (err: CancellationException) {
                                throw err
                            } catch (_: BackendException.Deleted) {
                                purgeRemoteDeletedDocument(current.id, TabSlot.BOOKS, callerEpoch, accountId)
                            } catch (_: Throwable) {
                                null
                            }
                        }
                    }
                    scannedWork++
                    updateTabStatus(tab) {
                        it.copy(
                            syncProgress = SyncProgress(
                                active = true,
                                isInitialSync = isInitialSync,
                                message = seriesLabel,
                                completed = scannedWork,
                                total = totalScanWork,
                            ),
                        )
                    }
                }
            }
        }
    }

    private suspend fun flushOutboxIfIdleForTab(
        tab: TabSlot,
        callerEpoch: Long,
        accountId: AccountId,
    ): Boolean {
        if (!isTabValid(tab, callerEpoch, accountId)) return false
        if (!networkMonitor.isOnline || tabSyncMutexes.getValue(tab).isLocked) return true
        val outcome = outboxProcessor.flushPendingOutboxForTab(tab)
        if (outcome.unauthorized) {
            updateTabStatus(tab) {
                it.copy(needsReauth = true, errorMessage = outcome.lastErrorMessage)
            }
        }
        return outcome.allSucceeded
    }

    private suspend fun computeReadwiseCycleHints(
        boundTabs: List<TabSlot>,
        forceFullSync: Boolean,
        reconcileBooksCatalog: Boolean,
    ): Pair<Map<AccountId, String>, Boolean> {
        val watermarksByAccount = HashMap<AccountId, Pair<Long, String>>()
        var booksRunningDelta = false

        for (tab in boundTabs) {
            val accId = accountStore.bindingFor(tab) ?: continue
            val acc = accountStore.accountFor(accId) ?: continue
            if (acc.provider != ProviderType.READWISE || acc.needsReauth) continue

            val tabForcedFull = forceFullSync || (tab == TabSlot.BOOKS && reconcileBooksCatalog)
            if (!tabForcedFull) {
                if (tab == TabSlot.BOOKS) {
                    booksRunningDelta = true
                }
                val st = tabSyncStateStore.get(tab) ?: continue
                val wm = st.lastSyncWatermark?.takeIf { it.isNotBlank() } ?: continue
                val parsedMs = IsoTimestamps.parseEpochMs(wm)
                val existing = watermarksByAccount[accId]
                if (existing == null || (parsedMs > 0L && (existing.first <= 0L || parsedMs < existing.first))) {
                    watermarksByAccount[accId] = parsedMs to wm
                }
            }
        }

        val hasUnscannedBooks = if (booksRunningDelta) {
            documentDao.getUnscannedBookCandidates().isNotEmpty()
        } else {
            false
        }
        return watermarksByAccount.mapValues { it.value.second } to hasUnscannedBooks
    }

    private fun computeCanLoadMore(tab: TabSlot, state: TabSyncState?): Boolean {
        val accId = accountStore.bindingFor(tab) ?: return false
        val acc = accountStore.accountFor(accId) ?: return false
        val supports = backendRegistry.capabilitiesFor(acc, tab).supportsLoadMoreHistory
        if (!supports) return false
        return when (tab) {
            TabSlot.FEED -> !(state?.historyExhausted ?: false)
            TabSlot.LATER -> state != null &&
                (
                    state.historyPaginationInitialized ||
                        !state.lastSyncWatermark.isNullOrBlank() ||
                        state.lastFullSyncEpochMs > 0L
                    ) &&
                !state.historyExhausted
            TabSlot.BOOKS -> false
        }
    }

    private fun minPositiveTimestamp(a: Long, b: Long): Long = when {
        a > 0L && b > 0L -> minOf(a, b)
        a > 0L -> a
        b > 0L -> b
        else -> Long.MAX_VALUE
    }

    companion object {
        const val LEGACY_READWISE_ACCOUNT_ID = "readwise_legacy"
        const val FEED_SYNC_WINDOW_MS = 30L * 24L * 3_600_000L
        const val UNPINNED_CACHE_TTL_MS = 7L * 24L * 3_600_000L
        const val MAX_UNPINNED_CACHED_DOCS = 25
        const val RSS_FEED_CACHE_TTL_MS = 14L * 24L * 3_600_000L
        const val MAX_CACHED_RSS_FEED_HTML_DOCS = 500

        private val RSS_EVICTION_PRIORITY_COMPARATOR =
            compareByDescending<ReaderDocumentEntity> { it.isFullTextFetched }
                .thenBy { it.isSeen }
                .thenByDescending { maxOf(it.lastReadAtMs, it.addedAtMs) }
                .thenBy { it.id }
    }
}
