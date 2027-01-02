package com.epod.reader.ui.state

import com.epod.eink.system.NetworkMonitor
import com.epod.reader.backends.api.BackendRegistry
import com.epod.reader.backends.api.capabilitiesFor
import com.epod.reader.backends.auth.AccountStore
import com.epod.reader.backends.auth.AccountStoreSnapshot
import com.epod.reader.backends.model.RemoteProgressState
import com.epod.reader.backends.model.TabSlot
import com.epod.reader.data.content.ContentDownloadManager
import com.epod.reader.data.db.BookShelfFilter
import com.epod.reader.data.db.BookSortOption
import com.epod.reader.data.db.BookViewMode
import com.epod.reader.data.db.DocumentLocations
import com.epod.reader.data.db.FeedDirectoryDao
import com.epod.reader.data.db.FeedDirectoryOrganizer
import com.epod.reader.data.db.OutboxDao
import com.epod.reader.data.db.ReaderDocumentDao
import com.epod.reader.data.db.ReaderDocumentEntity
import com.epod.reader.data.favicon.FaviconCacheRepository
import com.epod.reader.data.prefs.AppPreferences
import com.epod.reader.data.sync.SyncCoordinator
import com.epod.reader.ui.ReaderViewModel
import com.epod.reader.ui.home.FavoriteMutationQueue
import com.epod.reader.ui.home.FeedSeenController
import com.epod.reader.ui.home.HomeFeedDirectoryHelper
import com.epod.reader.ui.home.HomePaginationHelper
import com.epod.reader.ui.home.HomeScrollPositionStore
import com.epod.reader.ui.home.withOrganizedBooks
import com.epod.reader.ui.reader.ReaderAppearanceCoordinator
import com.epod.reader.ui.reader.isDocumentSessionRoute
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Owns the reactive Flow/Room/account/preferences/network/favicon observation pipeline
 * and library snapshot projection for [ReaderViewModel].
 */
internal class ReaderStateObserver(
    private val scope: CoroutineScope,
    private val accountStore: AccountStore,
    private val backendRegistry: BackendRegistry,
    private val outboxDao: OutboxDao,
    private val preferences: AppPreferences,
    private val documentDao: ReaderDocumentDao,
    private val syncCoordinator: SyncCoordinator,
    private val downloadManager: ContentDownloadManager,
    private val networkMonitor: NetworkMonitor?,
    private val faviconCacheRepository: FaviconCacheRepository?,
    private val feedDirectoryDao: FeedDirectoryDao?,
    private val feedSeenController: FeedSeenController,
    private val favoriteMutationQueue: FavoriteMutationQueue,
    private val appearanceCoordinator: ReaderAppearanceCoordinator,
    private val homeScrollStore: HomeScrollPositionStore,
    private val homeFeedDirectoryHelper: () -> HomeFeedDirectoryHelper,
    private val ioDispatcher: CoroutineDispatcher,
    private val defaultDispatcher: CoroutineDispatcher,
    private val nowMs: () -> Long,
    private val uiState: MutableStateFlow<ReaderUiState>,
    private val resolveReaderModes: (ReaderUiState) -> ReaderUiState,
    private val mergeLoadedActiveDoc: (ReaderDocumentEntity?, ReaderDocumentEntity) -> ReaderDocumentEntity,
    private val withFeedAutoFullTextFlags: (ReaderUiState, ReaderDocumentEntity?) -> ReaderUiState,
    private val repaginateLastViewportIfOpen: () -> Unit,
    private val onRemoteBookProgressObserved: (String, RemoteProgressState) -> Unit,
    private val onReaderNetworkReconnected: () -> Unit,
    private val isForegroundActive: () -> Boolean,
    private val hasPendingDeferredSync: () -> Boolean,
    private val lastForegroundSyncAttemptMs: () -> Long,
    private val hasPendingWifiReconnectBackfill: () -> Boolean,
    private val setPendingWifiReconnectBackfill: (Boolean) -> Unit,
    private val triggerSyncNow: (Boolean) -> Unit,
) {
    private data class AppliedFeedSnapshotKey(
        val feedDocs: List<ReaderDocumentEntity>,
        val sessionSeenIds: Set<String>,
        val pendingUnseenIds: Set<String>,
        val suppressedIds: Set<String>,
    )

    private data class BookPrefsSnapshot(
        val shelf: BookShelfFilter,
        val sortOption: BookSortOption,
        val viewMode: BookViewMode,
        val pinReadingFirst: Boolean,
        val stackSeries: Boolean,
    )

    @Volatile
    private var deferredLibrarySnapshot: LibrarySnapshot? = null
    private var lastAppliedFeedSnapshotKey: AppliedFeedSnapshotKey? = null
    private var reconnectSyncJob: Job? = null
    private var wifiReconnectJob: Job? = null

    fun startAll() {
        observeAccountAndTabState()
        observeDocumentsAndSync()
        observePreferences()
        observeFaviconCacheUpdates()
        observeNetworkReconnect()
    }

    fun consumeDeferredLibrarySnapshot(): LibrarySnapshot? {
        val snap = deferredLibrarySnapshot
        deferredLibrarySnapshot = null
        return snap
    }

    fun clearDeferredLibrarySnapshot() {
        deferredLibrarySnapshot = null
    }

    fun clearLastAppliedFeedSnapshotKey() {
        lastAppliedFeedSnapshotKey = null
    }

    fun removeLaterArticleFromDeferredSnapshot(docId: String) {
        deferredLibrarySnapshot?.let { snap ->
            deferredLibrarySnapshot = snap.copy(
                later = snap.later.filterNot { it.id == docId },
                archive = snap.archive.filterNot { it.id == docId },
                downloads = snap.downloads - docId,
            )
        }
    }

    fun removeBookFromDeferredSnapshot(docId: String) {
        deferredLibrarySnapshot?.let { snap ->
            deferredLibrarySnapshot = snap.copy(
                books = snap.books.filterNot { it.id == docId },
                downloads = snap.downloads - docId,
            )
        }
    }

    fun cancelWifiReconnectOnScreenOff() {
        if (wifiReconnectJob?.isActive == true) {
            setPendingWifiReconnectBackfill(true)
        }
        wifiReconnectJob?.cancel()
        wifiReconnectJob = null
    }

    fun cancelReconnectJobsOnBackgroundStop() {
        reconnectSyncJob?.cancel()
        reconnectSyncJob = null
        if (wifiReconnectJob?.isActive == true) {
            setPendingWifiReconnectBackfill(true)
        }
        wifiReconnectJob?.cancel()
        wifiReconnectJob = null
    }

    fun cancelReconnectSyncJob() {
        reconnectSyncJob?.cancel()
        reconnectSyncJob = null
    }

    fun cancelWifiReconnectJob() {
        wifiReconnectJob?.cancel()
        wifiReconnectJob = null
    }

    private fun observeAccountAndTabState() {
        scope.launch {
            accountStore.stateFlow.collect { snapshot ->
                uiState.update { cur ->
                    val next = applyAccountSnapshotToState(cur, snapshot)
                    if (cur.feedCapabilities.supportsFeedDirectory != next.feedCapabilities.supportsFeedDirectory) {
                        homeFeedDirectoryHelper().recomputeFeedProjection(next)
                    } else {
                        next
                    }
                }
            }
        }
        scope.launch {
            syncCoordinator.tabStatusFlow
                .map { tabStatus ->
                    tabStatus.mapValues { (_, status) ->
                        status.copy(
                            syncProgress = status.syncProgress.copy(
                                completed = 0,
                                total = 0,
                            ),
                        )
                    }
                }
                .distinctUntilChanged()
                .collect { projectedStatus ->
                    uiState.update { cur ->
                        cur.copy(tabStatusBySlot = projectedStatus)
                    }
                }
        }
        scope.launch {
            outboxDao.countByTab().collect { rows ->
                val mapped = buildMap {
                    for (row in rows) {
                        val slot = TabSlot.entries.firstOrNull { it.name == row.tabSlot } ?: continue
                        put(slot, row.count)
                    }
                }
                uiState.update { cur ->
                    cur.copy(pendingOutboxCountByTab = mapped)
                }
            }
        }
    }

    private fun observeFaviconCacheUpdates() {
        val repo = faviconCacheRepository ?: return
        scope.launch {
            repo.cacheVersionFlow.collect { version ->
                uiState.update { cur ->
                    if (cur.faviconCacheVersion == version) cur else cur.copy(faviconCacheVersion = version)
                }
            }
        }
    }

    private fun observeNetworkReconnect() {
        val monitor = networkMonitor ?: return
        var wasOnline = monitor.isOnline
        var wasUnmeteredWifi = monitor.networkStateFlow.value.isConnected &&
            monitor.networkStateFlow.value.isUnmeteredWifi
        scope.launch {
            monitor.networkStateFlow
                .collect { netState ->
                    val onlineNow = netState.isConnected
                    val wifiNow = netState.isConnected && netState.isUnmeteredWifi
                    uiState.update { cur ->
                        if (cur.isNetworkOnline == onlineNow && cur.isUnmeteredWifi == wifiNow) {
                            cur
                        } else {
                            cur.copy(
                                isNetworkOnline = onlineNow,
                                isUnmeteredWifi = wifiNow,
                            )
                        }
                    }
                    if (wifiNow && !wasUnmeteredWifi) {
                        wasUnmeteredWifi = true
                        wifiReconnectJob?.cancel()
                        wifiReconnectJob = null
                        if (!isForegroundActive() ||
                            !uiState.value.isScreenInteractive ||
                            !accountStore.hasAnyConfiguredTab()
                        ) {
                            if (accountStore.hasAnyConfiguredTab()) {
                                setPendingWifiReconnectBackfill(true)
                            }
                        } else {
                            wifiReconnectJob = scope.launch {
                                delay(ReaderViewModel.RECONNECT_SYNC_DEBOUNCE_MS)
                                val currentNet = monitor.networkStateFlow.value
                                if (isForegroundActive() &&
                                    uiState.value.isScreenInteractive &&
                                    currentNet.isConnected &&
                                    currentNet.isUnmeteredWifi &&
                                    accountStore.hasAnyConfiguredTab()
                                ) {
                                    setPendingWifiReconnectBackfill(false)
                                    if (!syncCoordinator.isSyncingFlow.value) {
                                        syncCoordinator.onWifiReconnected()
                                    }
                                }
                            }
                        }
                    } else if (!wifiNow) {
                        wasUnmeteredWifi = false
                        wifiReconnectJob?.cancel()
                        wifiReconnectJob = null
                        setPendingWifiReconnectBackfill(false)
                    }

                    val connected = netState.isConnected
                    if (!connected) {
                        wasOnline = false
                        reconnectSyncJob?.cancel()
                        reconnectSyncJob = null
                        return@collect
                    }
                    if (wasOnline) return@collect
                    wasOnline = true
                    if (!isForegroundActive() || !accountStore.hasAnyConfiguredTab()) {
                        return@collect
                    }
                    onReaderNetworkReconnected()
                    reconnectSyncJob?.cancel()
                    reconnectSyncJob = scope.launch {
                        delay(ReaderViewModel.RECONNECT_SYNC_DEBOUNCE_MS)
                        if (!isForegroundActive() ||
                            !monitor.isOnline ||
                            !accountStore.hasAnyConfiguredTab()
                        ) {
                            return@launch
                        }
                        if (syncCoordinator.isSyncingFlow.value) return@launch
                        val now = nowMs()
                        val lastAttempt = lastForegroundSyncAttemptMs()
                        val needsFullSync = hasPendingDeferredSync() ||
                            lastAttempt == 0L ||
                            now - lastAttempt >= ReaderViewModel.FOREGROUND_SYNC_COOLDOWN_MS
                        if (needsFullSync) {
                            triggerSyncNow(uiState.value.selectedTab == HomeTab.BOOKS)
                        } else {
                            val hasPendingOutbox = uiState.value.pendingOutboxCountByTab.values.any { it > 0 } ||
                                withContext(ioDispatcher) { outboxDao.getAllOrdered().isNotEmpty() }
                            if (hasPendingOutbox && isForegroundActive() && monitor.isOnline) {
                                syncCoordinator.flushOutbox()
                            }
                        }
                    }
                }
        }
    }

    fun applyAccountSnapshotToState(
        state: ReaderUiState,
        snapshot: AccountStoreSnapshot,
    ): ReaderUiState = applyAccountSnapshot(
        state = state,
        snapshot = snapshot,
        backendRegistry = backendRegistry,
        withFeedAutoFullTextFlags = withFeedAutoFullTextFlags,
    )

    @OptIn(ExperimentalCoroutinesApi::class)
    private fun observeDocumentsAndSync() {
        scope.launch {
            combine(
                downloadManager.activeDownloadsFlow,
                syncCoordinator.isSyncingFlow,
                syncCoordinator.syncProgressFlow.map { it.active }.distinctUntilChanged(),
            ) { downloads, syncing, progressActive ->
                downloads to (syncing || progressActive)
            }
                .distinctUntilChanged()
                .collect { (downloads, syncing) ->
                    uiState.update { cur ->
                        if (cur.activeDownloads == downloads && cur.isSyncing == syncing) {
                            cur
                        } else {
                            cur.copy(
                                activeDownloads = downloads,
                                isSyncing = syncing,
                            )
                        }
                    }
                }
        }
        scope.launch {
            if (feedDirectoryDao == null) return@launch
            uiState
                .map { state ->
                    if (state.route.isDocumentSessionRoute()) {
                        null
                    } else {
                        state.accountSnapshot.tabBindings[TabSlot.FEED]?.value
                    }
                }
                .distinctUntilChanged()
                .flatMapLatest { feedAccountId ->
                    if (feedAccountId == null) {
                        emptyFlow()
                    } else {
                        combine(
                            feedDirectoryDao.observeFolders(feedAccountId).distinctUntilChanged(),
                            feedDirectoryDao.observeSubscriptions(feedAccountId).distinctUntilChanged(),
                            feedDirectoryDao.observeMemberships(feedAccountId).distinctUntilChanged(),
                        ) { folders, subscriptions, memberships ->
                            Triple(folders, subscriptions, memberships)
                        }.flowOn(defaultDispatcher)
                    }
                }
                .collect { (folders, subscriptions, memberships) ->
                    uiState.update { cur ->
                        if (cur.route.isDocumentSessionRoute()) return@update cur
                        homeFeedDirectoryHelper().recomputeFeedProjection(
                            cur.copy(
                                feedFolders = folders,
                                feedSubscriptions = subscriptions,
                                feedFolderMemberships = memberships,
                                feedDirectoryLoaded = true,
                            ),
                        )
                    }
                }
        }
        scope.launch {
            uiState
                .map { !it.route.isDocumentSessionRoute() }
                .distinctUntilChanged()
                .flatMapLatest { observeFullLibrary ->
                    if (!observeFullLibrary) {
                        emptyFlow()
                    } else {
                        val rawFeedFlow = documentDao.observeFeedArticles().distinctUntilChanged()
                        val laterFlow = documentDao.observeArticles(DocumentLocations.LATER).distinctUntilChanged()
                        val archiveFlow = documentDao.observeArticles(DocumentLocations.ARCHIVE).distinctUntilChanged()
                        val booksFlow = documentDao.observeBooks().distinctUntilChanged()

                        val feedPartitionFlow = combine(
                            rawFeedFlow,
                            feedSeenController.sessionSeenIdsFlow,
                            feedSeenController.pendingUnseenIdsFlow,
                        ) { feedDocs, sessionSeen, pendingUnseen ->
                            FeedPartitionSnapshot(
                                feedDocs = feedDocs,
                                sessionSeenIds = sessionSeen,
                                pendingUnseenIds = pendingUnseen,
                            )
                        }
                            .flowOn(defaultDispatcher)
                            .distinctUntilChanged()

                        combine(
                            feedPartitionFlow,
                            laterFlow,
                            archiveFlow,
                            booksFlow,
                        ) { feedPartition, later, archive, books ->
                            LibrarySnapshot(
                                feedPartition = feedPartition,
                                later = later,
                                archive = archive,
                                books = books,
                                downloads = uiState.value.activeDownloads,
                                syncing = uiState.value.isSyncing,
                            )
                        }.flowOn(defaultDispatcher)
                    }
                }
                .collect { snap ->
                    uiState.update { cur ->
                        if (cur.route.isDocumentSessionRoute()) {
                            return@update cur
                        }
                        val rawCandidateActiveDoc = cur.activeDoc?.let { active ->
                            snap.later.firstOrNull { it.id == active.id }
                                ?: snap.feedPartition.feedDocs.firstOrNull { it.id == active.id }
                                ?: snap.archive.firstOrNull { it.id == active.id }
                                ?: snap.books.firstOrNull { it.id == active.id }
                                ?: active
                        }
                        val candidateActiveDoc = rawCandidateActiveDoc?.let {
                            mergeLoadedActiveDoc(cur.activeDoc, it)
                        }
                        deferredLibrarySnapshot = null
                        applyLibrarySnapshot(
                            cur = cur,
                            snap = snap.copy(
                                downloads = cur.activeDownloads,
                                syncing = cur.isSyncing,
                            ),
                            updatedActiveDoc = candidateActiveDoc,
                        )
                    }
                }
        }
        scope.launch {
            uiState
                .map { state ->
                    if (state.route.isDocumentSessionRoute()) {
                        state.activeDoc?.id ?: when (val r = state.route) {
                            is AppRoute.Reader -> r.docId
                            is AppRoute.Toc -> r.docId
                            is AppRoute.XRay -> r.docId
                            else -> null
                        }
                    } else {
                        null
                    }
                }
                .distinctUntilChanged()
                .flatMapLatest { activeDocId ->
                    if (activeDocId == null) {
                        emptyFlow()
                    } else {
                        documentDao.observeById(activeDocId).distinctUntilChanged()
                    }
                }
                .collect { latestDoc ->
                    if (latestDoc == null) return@collect
                    var observedRemoteBookProgress: RemoteProgressState? = null
                    uiState.update { cur ->
                        observedRemoteBookProgress = null
                        val currentActive = cur.activeDoc
                        if (!cur.route.isDocumentSessionRoute() ||
                            currentActive == null ||
                            currentActive.id != latestDoc.id
                        ) {
                            return@update cur
                        }
                        if (latestDoc.isBook &&
                            !latestDoc.isDoneBook &&
                            latestDoc.remoteUpdatedAtMs > currentActive.remoteUpdatedAtMs
                        ) {
                            observedRemoteBookProgress = RemoteProgressState(
                                readingProgress = latestDoc.readingProgress,
                                remoteUpdatedAtMs = latestDoc.remoteUpdatedAtMs,
                            )
                        }
                        val withFavOverride = favoriteMutationQueue.applyOverrideIfActive(latestDoc)
                        val candidateActiveDoc = mergeLoadedActiveDoc(
                            currentActive,
                            withFavOverride,
                        )
                        val existingListEntry = findDocInStateLists(cur, withFavOverride.id)
                        val activeIsProgressOnly = isOnlyProgressTimestampChange(currentActive, candidateActiveDoc)
                        val listIsProgressOnly = existingListEntry != null &&
                            existingListEntry.tabSlot == withFavOverride.tabSlot &&
                            existingListEntry.location == withFavOverride.location &&
                            isOnlyProgressTimestampChange(existingListEntry, withFavOverride)
                        if (activeIsProgressOnly && listIsProgressOnly) {
                            return@update cur
                        }
                        applySingleDocumentSessionUpdate(
                            cur = cur,
                            latestDoc = withFavOverride,
                            updatedActiveDoc = if (activeIsProgressOnly) currentActive else candidateActiveDoc,
                        )
                    }
                    observedRemoteBookProgress?.let { remote ->
                        onRemoteBookProgressObserved(latestDoc.id, remote)
                    }
                }
        }
        scope.launch {
            syncCoordinator.lastSyncErrorFlow.collect { err ->
                uiState.update { it.copy(syncError = err) }
            }
        }
    }

    private fun findDocInStateLists(cur: ReaderUiState, docId: String): ReaderDocumentEntity? =
        cur.books.firstOrNull { it.id == docId }
            ?: cur.laterArticles.firstOrNull { it.id == docId }
            ?: cur.archiveArticles.firstOrNull { it.id == docId }
            ?: cur.feedUnseenArticles.firstOrNull { it.id == docId }
            ?: cur.feedSeenArticles.firstOrNull { it.id == docId }

    private fun applySingleDocumentSessionUpdate(
        cur: ReaderUiState,
        latestDoc: ReaderDocumentEntity,
        updatedActiveDoc: ReaderDocumentEntity,
    ): ReaderUiState {
        if (latestDoc.isBook) {
            val baseBooks = cur.books.filterNot { it.id == latestDoc.id }
            val nextBooks = if (latestDoc.tabSlot == TabSlot.BOOKS.name) {
                (baseBooks + latestDoc).sortedWith(
                    compareByDescending<ReaderDocumentEntity> { it.sortTimestampMs }
                        .thenBy { it.id },
                )
            } else {
                baseBooks
            }
            return resolveReaderModes(
                cur.copy(activeDoc = updatedActiveDoc)
                    .withOrganizedBooks(nextBooks),
            )
        }

        val nextLater = cur.laterArticles.filterNot { it.id == latestDoc.id }.toMutableList()
        val nextArchive = cur.archiveArticles.filterNot { it.id == latestDoc.id }.toMutableList()
        val updatedAllFeed = if (latestDoc.tabSlot == TabSlot.FEED.name && latestDoc.location == DocumentLocations.FEED) {
            cur.allFeedArticles.filterNot { it.id == latestDoc.id } + latestDoc
        } else {
            cur.allFeedArticles.filterNot { it.id == latestDoc.id }
        }

        when {
            latestDoc.tabSlot == TabSlot.LATER.name && latestDoc.location == DocumentLocations.LATER -> {
                nextLater.add(latestDoc)
                nextLater.sortWith(
                    compareByDescending<ReaderDocumentEntity> { it.addedAtMs }
                        .thenBy { it.id },
                )
            }
            latestDoc.tabSlot == TabSlot.LATER.name && latestDoc.location == DocumentLocations.ARCHIVE -> {
                nextArchive.add(latestDoc)
                nextArchive.sortWith(
                    compareByDescending<ReaderDocumentEntity> { it.sortTimestampMs }
                        .thenBy { it.id },
                )
            }
        }

        val nextContinueLater = HomePaginationHelper.resolveContinueReadingLaterArticle(
            laterArticles = nextLater,
            lastReadLaterArticleId = cur.lastReadLaterArticleId,
        )
        val orderedLater = HomePaginationHelper.orderLaterArticles(nextLater, nextContinueLater)
        val baseUpdated = cur.copy(
            activeDoc = updatedActiveDoc,
            laterArticles = orderedLater,
            archiveArticles = nextArchive,
            continueReadingLaterArticle = nextContinueLater,
        )
        val withFeedUpdated = if (updatedAllFeed != cur.allFeedArticles) {
            homeFeedDirectoryHelper().recomputeFeedProjection(
                state = baseUpdated,
                allFeedDocs = updatedAllFeed,
            )
        } else {
            baseUpdated
        }
        return withFeedAutoFullTextFlags(
            resolveReaderModes(withFeedUpdated),
            updatedActiveDoc,
        )
    }

    fun applyLibrarySnapshot(
        cur: ReaderUiState,
        snap: LibrarySnapshot,
        updatedActiveDoc: ReaderDocumentEntity? = cur.activeDoc,
    ): ReaderUiState {
        val effectiveLater = favoriteMutationQueue.applyOverrides(snap.later)
        val effectiveArchive = favoriteMutationQueue.applyOverrides(snap.archive)
        val effectiveBooks = favoriteMutationQueue.applyOverrides(snap.books)
        val booksUnchanged = effectiveBooks === cur.books || effectiveBooks == cur.books
        val nextContinueLater = HomePaginationHelper.resolveContinueReadingLaterArticle(
            laterArticles = effectiveLater,
            lastReadLaterArticleId = cur.lastReadLaterArticleId,
        )
        val orderedLater = HomePaginationHelper.orderLaterArticles(effectiveLater, nextContinueLater)
        val laterUnchanged = orderedLater == cur.laterArticles &&
            nextContinueLater == cur.continueReadingLaterArticle
        val baseState = cur.copy(
            laterArticles = if (laterUnchanged) cur.laterArticles else orderedLater,
            archiveArticles = effectiveArchive,
            books = if (booksUnchanged) cur.books else effectiveBooks,
            continueReadingLaterArticle = if (laterUnchanged) cur.continueReadingLaterArticle else nextContinueLater,
            activeDownloads = snap.downloads,
            isSyncing = snap.syncing,
            activeDoc = updatedActiveDoc,
        )
        val withOrganized = if (booksUnchanged) {
            resolveReaderModes(baseState)
        } else {
            resolveReaderModes(baseState.withOrganizedBooks(effectiveBooks))
        }
        val suppressedIds = feedSeenController.suppressedFeedUnseenIds
        val feedSnapshotKey = AppliedFeedSnapshotKey(
            feedDocs = snap.feedPartition.feedDocs,
            sessionSeenIds = snap.feedPartition.sessionSeenIds,
            pendingUnseenIds = snap.feedPartition.pendingUnseenIds,
            suppressedIds = suppressedIds,
        )
        val expectedSessionSeen = if (suppressedIds.isEmpty()) {
            snap.feedPartition.sessionSeenIds
        } else {
            snap.feedPartition.sessionSeenIds - suppressedIds
        }
        val feedInputsUnchanged = lastAppliedFeedSnapshotKey == feedSnapshotKey &&
            cur.allFeedArticles == snap.feedPartition.feedDocs &&
            cur.sessionSeenIds == expectedSessionSeen &&
            (!cur.feedCapabilities.supportsFeedDirectory || cur.feedDirectoryRows.isNotEmpty())
        val paginatedClamped = if (feedInputsUnchanged) {
            HomePaginationHelper.clampAllPages(
                state = withOrganized,
                feedUnseenCount = withOrganized.feedUnseenArticles.size,
                feedSeenCount = withOrganized.feedSeenArticles.size,
                laterCount = orderedLater.size,
                archiveCount = effectiveArchive.size,
                booksCount = withOrganized.organizedBooks.size,
                feedDirectoryCount = withOrganized.feedDirectoryRows.size,
            )
        } else {
            val projected = homeFeedDirectoryHelper().recomputeFeedProjection(
                state = withOrganized,
                allFeedDocs = snap.feedPartition.feedDocs,
                sessionSeenIds = snap.feedPartition.sessionSeenIds,
            )
            lastAppliedFeedSnapshotKey = AppliedFeedSnapshotKey(
                feedDocs = snap.feedPartition.feedDocs,
                sessionSeenIds = snap.feedPartition.sessionSeenIds,
                pendingUnseenIds = feedSeenController.pendingUnseenIdsFlow.value,
                suppressedIds = feedSeenController.suppressedFeedUnseenIds,
            )
            projected
        }
        return if (updatedActiveDoc != null) {
            withFeedAutoFullTextFlags(paginatedClamped, updatedActiveDoc)
        } else {
            paginatedClamped.clearFeedAutoFullTextFlags()
        }
    }

    private fun observePreferences() {
        appearanceCoordinator.observePreferences(
            scope = scope,
            updateState = uiState::update,
            onFormattingChanged = repaginateLastViewportIfOpen,
        )
        scope.launch {
            combine(
                preferences.bookShelfFilterFlow,
                preferences.bookSortOptionFlow,
                preferences.bookViewModeFlow,
                preferences.bookPinReadingFirstFlow,
                preferences.bookStackSeriesFlow,
            ) { shelf, sortOption, viewMode, pinReadingFirst, stackSeries ->
                BookPrefsSnapshot(shelf, sortOption, viewMode, pinReadingFirst, stackSeries)
            }.collect { bookPrefs ->
                val curSnapshot = uiState.value
                val seriesGen = if (!bookPrefs.stackSeries) {
                    homeScrollStore.resetSeriesIfOpen(curSnapshot.openedSeriesKey, curSnapshot.seriesBooksScrollResetGeneration)
                } else {
                    curSnapshot.seriesBooksScrollResetGeneration
                }
                uiState.update { cur ->
                    if (cur.bookShelfFilter == bookPrefs.shelf &&
                        cur.bookSortOption == bookPrefs.sortOption &&
                        cur.bookViewMode == bookPrefs.viewMode &&
                        cur.bookPinReadingFirst == bookPrefs.pinReadingFirst &&
                        cur.bookStackSeries == bookPrefs.stackSeries
                    ) {
                        cur
                    } else {
                        cur.copy(
                            bookShelfFilter = bookPrefs.shelf,
                            bookSortOption = bookPrefs.sortOption,
                            bookViewMode = bookPrefs.viewMode,
                            bookPinReadingFirst = bookPrefs.pinReadingFirst,
                            bookStackSeries = bookPrefs.stackSeries,
                            openedSeriesKey = if (!bookPrefs.stackSeries) null else cur.openedSeriesKey,
                            seriesBooksScrollResetGeneration = if (!bookPrefs.stackSeries) {
                                seriesGen
                            } else {
                                cur.seriesBooksScrollResetGeneration
                            },
                        ).withOrganizedBooks()
                    }
                }
            }
        }
        scope.launch {
            preferences.lastReadBookIdFlow.collect { lastReadId ->
                uiState.update { cur ->
                    if (cur.lastReadBookId == lastReadId) {
                        cur
                    } else {
                        cur.copy(lastReadBookId = lastReadId).withOrganizedBooks()
                    }
                }
            }
        }
        scope.launch {
            preferences.lastReadLaterArticleIdFlow.collect { lastReadLaterId ->
                uiState.update { cur ->
                    if (cur.lastReadLaterArticleId == lastReadLaterId) {
                        cur
                    } else {
                        val nextContinueLater = HomePaginationHelper.resolveContinueReadingLaterArticle(
                            laterArticles = cur.laterArticles,
                            lastReadLaterArticleId = lastReadLaterId,
                        )
                        cur.copy(
                            lastReadLaterArticleId = lastReadLaterId,
                            laterArticles = HomePaginationHelper.orderLaterArticles(cur.laterArticles, nextContinueLater),
                            continueReadingLaterArticle = nextContinueLater,
                        )
                    }
                }
            }
        }
    }

    private fun isOnlyProgressTimestampChange(
        a: ReaderDocumentEntity,
        b: ReaderDocumentEntity,
    ): Boolean = a == b.copy(
        readingProgress = a.readingProgress,
        lastReadAtMs = a.lastReadAtMs,
        sortTimestampMs = a.sortTimestampMs,
    )

    companion object {
        internal fun applyAccountSnapshot(
            state: ReaderUiState,
            snapshot: AccountStoreSnapshot,
            backendRegistry: BackendRegistry,
            withFeedAutoFullTextFlags: (ReaderUiState, ReaderDocumentEntity?) -> ReaderUiState,
        ): ReaderUiState {
            val accountsById = snapshot.accounts.associateBy { it.id }
            val feedCaps = backendRegistry.capabilitiesFor(
                account = snapshot.tabBindings[TabSlot.FEED]?.let(accountsById::get),
                tab = TabSlot.FEED,
            )
            val laterCaps = backendRegistry.capabilitiesFor(
                account = snapshot.tabBindings[TabSlot.LATER]?.let(accountsById::get),
                tab = TabSlot.LATER,
            )
            val booksCaps = backendRegistry.capabilitiesFor(
                account = snapshot.tabBindings[TabSlot.BOOKS]?.let(accountsById::get),
                tab = TabSlot.BOOKS,
            )
            val label = if (snapshot.accounts.isEmpty()) {
                "Accounts"
            } else {
                "Accounts (${snapshot.accounts.size})"
            }
            val initialDirectoryRows = when {
                !feedCaps.supportsFeedDirectory -> emptyList()
                state.feedDirectoryRows.isNotEmpty() -> state.feedDirectoryRows
                else -> FeedDirectoryOrganizer.buildRows(
                    folders = state.feedFolders,
                    subscriptions = state.feedSubscriptions,
                    memberships = state.feedFolderMemberships,
                    feedDocs = state.allFeedArticles,
                    sessionSeenIds = state.sessionSeenIds,
                    expandedFolderIds = state.feedExpandedFolderIds,
                    hideReadFeeds = state.feedHideReadFeeds,
                )
            }
            val next = state.copy(
                accountSnapshot = snapshot,
                feedCapabilities = feedCaps,
                laterCapabilities = laterCaps,
                booksCapabilities = booksCaps,
                feedDirectoryRows = initialDirectoryRows,
                accountsButtonLabel = label,
            )
            val adjusted = if (next.activeDoc == null) {
                next.clearFeedAutoFullTextFlags()
            } else {
                withFeedAutoFullTextFlags(next, next.activeDoc)
            }
            val sheetDoc = adjusted.activeDoc
            return if ((adjusted.shareSheetState != null || adjusted.pendingExternalShare != null) &&
                (sheetDoc == null ||
                    sheetDoc.isBook ||
                    !sheetDoc.isFeed ||
                    !adjusted.capabilitiesFor(sheetDoc.resolvedTabSlot).supportsPublicShareLink)
            ) {
                adjusted.copy(
                    shareSheetState = null,
                    pendingExternalShare = null,
                )
            } else {
                adjusted
            }
        }
    }
}
