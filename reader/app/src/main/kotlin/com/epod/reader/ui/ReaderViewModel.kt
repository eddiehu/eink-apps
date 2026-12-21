package com.epod.reader.ui

import android.graphics.Bitmap
import android.net.Uri
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import com.epod.eink.preview.KompaktPreviewMode
import com.epod.eink.system.CutoutOverlayMode
import com.epod.eink.system.LauncherIconStyle
import com.epod.eink.system.MuditaDisplayMode
import com.epod.eink.system.NetworkMonitor
import com.epod.eink.ui.font.CustomFontStore
import com.epod.eink.ui.font.EInkFontCatalog
import com.epod.eink.ui.font.EInkFontFamily
import com.epod.eink.ui.font.EInkFontSelection
import com.epod.eink.ui.theme.DarkColorTheme
import com.epod.eink.ui.theme.LightColorTheme
import com.epod.eink.ui.theme.NightModeSetting
import com.epod.reader.AppContainer
import com.epod.reader.backends.api.BackendRegistry
import com.epod.reader.backends.api.capabilitiesFor
import com.epod.reader.backends.auth.AccountStore
import com.epod.reader.backends.auth.AccountStoreSnapshot
import com.epod.reader.backends.common.resolveExternalHttpUrl
import com.epod.reader.backends.model.AccountId
import com.epod.reader.backends.model.AccountRecord
import com.epod.reader.backends.model.BackendCapabilities
import com.epod.reader.backends.model.BackendException
import com.epod.reader.backends.model.GReaderPreset
import com.epod.reader.backends.model.ProviderType
import com.epod.reader.backends.model.TabSlot
import com.epod.reader.data.AndroidXRayCredentialStore
import com.epod.reader.data.AppPreferences
import com.epod.reader.data.BookLibraryItem
import com.epod.reader.data.BookLibraryOrganizer
import com.epod.reader.data.BookShelfFilter
import com.epod.reader.data.BookSortOption
import com.epod.reader.data.BookStatus
import com.epod.reader.data.BookViewMode
import com.epod.reader.data.ContentDownloadManager
import com.epod.reader.data.DocumentLocations
import com.epod.reader.data.FaviconBitmap
import com.epod.reader.data.FaviconCacheRepository
import com.epod.reader.data.HomeTabKey
import com.epod.reader.data.MonochromeArtworkRepository
import com.epod.reader.data.OutboxDao
import com.epod.reader.data.ReaderDocumentDao
import com.epod.reader.data.ReaderDocumentEntity
import com.epod.reader.data.ReadingPaceTracker
import com.epod.reader.data.ReadingSessionTracker
import com.epod.reader.data.StorageStats
import com.epod.reader.data.SyncCoordinator
import com.epod.reader.data.SyncProgress
import com.epod.reader.data.TabSyncStatus
import com.epod.reader.data.XRayIndexRepository
import com.epod.reader.data.XRayModelPresetKind
import com.epod.reader.data.XRayThinkingLevel
import com.epod.reader.engine.DisplayConfigBucket
import com.epod.reader.engine.DisplayCutoutInsets
import com.epod.reader.engine.ImageAltText
import com.epod.reader.engine.PageLayoutEngine
import com.epod.reader.engine.PageWordHit
import com.epod.reader.engine.PaginatedDocument
import com.epod.reader.engine.ParsedDocument
import com.epod.reader.engine.PublisherStyleOptions
import com.epod.reader.engine.ReaderFontFamily
import com.epod.reader.engine.ReaderFooterMetricMode
import com.epod.reader.engine.ReaderFormatting
import com.epod.reader.engine.TocEntry
import com.epod.reader.engine.XRayEntityCard
import java.io.File
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

class ReaderViewModel(
    private val accountStore: AccountStore,
    private val backendRegistry: BackendRegistry,
    private val outboxDao: OutboxDao,
    private val preferences: AppPreferences,
    private val documentDao: ReaderDocumentDao,
    private val syncCoordinator: SyncCoordinator,
    private val downloadManager: ContentDownloadManager,
    private val artworkRepository: MonochromeArtworkRepository,
    private val sessionTracker: ReadingSessionTracker,
    private val pageLayoutEngine: PageLayoutEngine,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val defaultDispatcher: CoroutineDispatcher = Dispatchers.Default,
    private val nowMs: () -> Long = System::currentTimeMillis,
    private val appScope: CoroutineScope? = null,
    private val readingPaceTracker: ReadingPaceTracker = ReadingPaceTracker(nowMs = nowMs),
    private val progressPersistDebounceMs: Long = PROGRESS_PERSIST_DEBOUNCE_MS,
    private val customFontStore: CustomFontStore? = null,
    private val isCoreReadyFlow: StateFlow<Boolean> = MutableStateFlow(true),
    private val networkMonitor: NetworkMonitor? = null,
    private val faviconCacheRepository: FaviconCacheRepository? = null,
    private val xrayCredentialStoreProvider: (() -> AndroidXRayCredentialStore?)? = null,
    private val xrayIndexRepositoryProvider: (() -> XRayIndexRepository?)? = null,
) : ViewModel() {

    private val feedSeenController = FeedSeenController(
        scope = viewModelScope,
        syncCoordinator = syncCoordinator,
        flushDebounceMs = FEED_SEEN_FLUSH_DEBOUNCE_MS,
    )
    private val favoriteMutationQueue = FavoriteMutationQueue(
        scope = viewModelScope,
        syncCoordinator = syncCoordinator,
        documentDao = documentDao,
        ioDispatcher = ioDispatcher,
    )
    private val sessionController = ReaderSessionController(
        scope = viewModelScope,
        appScope = appScope,
        preferences = preferences,
        syncCoordinator = syncCoordinator,
        sessionTracker = sessionTracker,
        readingPaceTracker = readingPaceTracker,
        progressPersistDebounceMs = progressPersistDebounceMs,
        onAutoIndexThresholdMet = { docId, elapsedMs, progressDelta ->
            xrayController.maybeCheckAutoIndex(docId, elapsedMs, progressDelta)
        },
    )
    private val xrayController: XRayController by lazy {
        XRayController(
            scope = viewModelScope,
            preferences = preferences,
            networkMonitor = networkMonitor,
            credentialStoreProvider = xrayCredentialStoreProvider,
            repositoryProvider = xrayIndexRepositoryProvider,
            currentState = { _uiState.value },
            updateState = _uiState::update,
            ioDispatcher = ioDispatcher,
            defaultDispatcher = defaultDispatcher,
            onBookVisibilityChanged = { sessionController.notifyReaderVisibilityChanged(_uiState.value) },
            showReaderToast = ::showReaderToast,
            showHomeToast = ::showHomeToast,
        )
    }
    private val appearanceCoordinator = ReaderAppearanceCoordinator(
        preferences = preferences,
        customFontStore = customFontStore,
    )
    private lateinit var accountController: AccountConnectionController

    private val initialSnapshot = accountStore.stateFlow.value
    private val initialTab = preferences.selectedHomeTabFlow.value.toHomeTab()
    private val initialCustomFontState = appearanceCoordinator.currentCustomFontState()
    private val initialReadingTabKey = initialTab.toPreferenceKey()
    private val initialLastReadBookId = preferences.lastReadBookIdFlow.value
    private val initialLastReadLaterArticleId = preferences.lastReadLaterArticleIdFlow.value
    private val _uiState = MutableStateFlow(
        applyAccountSnapshotToState(
            state = ReaderUiState(
                route = AppRoute.Home,
                tabStatusBySlot = syncCoordinator.tabStatusFlow.value,
                selectedTab = initialTab,
            bookShelfFilter = preferences.bookShelfFilterFlow.value,
            bookSortOption = preferences.bookSortOptionFlow.value,
            bookViewMode = preferences.bookViewModeFlow.value,
            bookPinReadingFirst = preferences.bookPinReadingFirstFlow.value,
            bookStackSeries = preferences.bookStackSeriesFlow.value,
            lastReadBookId = initialLastReadBookId,
            continueReadingBook = BookLibraryOrganizer.resolveContinueReadingBook(emptyList(), initialLastReadBookId),
            lastReadLaterArticleId = initialLastReadLaterArticleId,
            continueReadingLaterArticle = HomePaginationHelper.resolveContinueReadingLaterArticle(
                laterArticles = emptyList(),
                lastReadLaterArticleId = initialLastReadLaterArticleId,
            ),
            nightModeSetting = preferences.nightModeSettingFlow.value,
            darkAppIcon = preferences.darkAppIconFlow.value,
            launcherIconStyle = preferences.launcherIconStyleFlow.value,
            wifiOnlyDownloads = preferences.wifiOnlyDownloadsFlow.value,
            postSessionsToFeed = preferences.postSessionsToFeedFlow.value,
            nonEInkMode = preferences.nonEInkModeFlow.value,
            lightColorTheme = preferences.lightColorThemeFlow.value,
            darkColorTheme = preferences.darkColorThemeFlow.value,
            uiFontSelection = preferences.uiFontSelectionFlow.value,
            uiFontScalePercent = preferences.uiFontScalePercentFlow.value,
            userFonts = initialCustomFontState.userFonts,
            customFontGeneration = initialCustomFontState.generation,
            customFontFolderName = initialCustomFontState.folderName,
            isScanningCustomFonts = initialCustomFontState.isScanning,
            activeReadingTabKey = initialReadingTabKey,
            activeReadingFontSelection = preferences.readingFontSelectionFor(initialReadingTabKey),
            kompaktPreviewMode = preferences.kompaktPreviewModeFlow.value,
            cutoutOverlayMode = preferences.cutoutOverlayModeFlow.value,
            muditaKompaktMode = preferences.muditaKompaktModeFlow.value,
            muditaDisplayMode = preferences.muditaDisplayModeFlow.value,
            readerMuditaDisplayModes = preferences.readerMuditaDisplayModesFlow.value,
            activeReaderMuditaDisplayMode = preferences.readerMuditaDisplayModeFor(initialReadingTabKey),
            activeConfigBucket = DisplayConfigBucket.COMPACT_PORTRAIT,
            formatting = preferences.formattingFor(
                bucket = DisplayConfigBucket.COMPACT_PORTRAIT,
                tabKey = initialReadingTabKey,
                customFontGeneration = initialCustomFontState.generation,
                userFonts = initialCustomFontState.userFonts,
            ),
            footerMetricMode = appearanceCoordinator.resolveFooterMetricMode(
                activeDoc = null,
                selectedTab = initialTab,
                modes = preferences.footerMetricModesFlow.value,
            ),
            compactBookFooterShowClock = preferences.compactBookFooterShowClockFlow.value,
            readerPaginationEnabled = appearanceCoordinator.resolveReaderPaginationEnabled(
                activeDoc = null,
                selectedTab = initialTab,
                modes = preferences.readerPaginationEnabledFlow.value,
            ),
            readingCharsPerMinuteByTab = preferences.readingCharsPerMinuteByTabFlow.value,
            readingCharsPerMinute = appearanceCoordinator.resolveReadingCharsPerMinute(
                activeDoc = null,
                selectedTab = initialTab,
                rates = preferences.readingCharsPerMinuteByTabFlow.value,
            ),
            faviconCacheVersion = faviconCacheRepository?.cacheVersionFlow?.value ?: 0,
            ),
            snapshot = initialSnapshot,
        ),
    )
    val uiState: StateFlow<ReaderUiState> = _uiState.asStateFlow()
    val syncProgressFlow: StateFlow<SyncProgress> = syncCoordinator.syncProgressFlow

    @Volatile
    private var deferredLibrarySnapshot: LibrarySnapshot? = null
    private val homeScrollPositions = mutableMapOf<HomeSlice, HomeScrollPosition>()
    private val homeScrollGenerations = mutableMapOf<HomeSlice, Int>()
    private var homeToastJob: Job? = null
    private var readerToastJob: Job? = null
    private val laterArchiveJobLock = Any()
    private val pendingLaterArchiveJobs = mutableMapOf<String, Job>()
    private var archiveLoadMoreJob: Deferred<Int>? = null
    private var feedLoadMoreJob: Deferred<Int>? = null
    private var lastForegroundSyncAttemptMs: Long = 0L
    private var isForegroundActive: Boolean = false
    private var hasPendingDeferredSync: Boolean = false
    private var hasPendingWifiReconnectBackfill: Boolean = false
    private var reconnectSyncJob: Job? = null
    private var wifiReconnectJob: Job? = null

    private val documentOpenHelper: ReaderDocumentOpenHelper by lazy {
        ReaderDocumentOpenHelper(
            scope = viewModelScope,
            appScope = appScope,
            accountStore = accountStore,
            backendRegistry = backendRegistry,
            preferences = preferences,
            documentDao = documentDao,
            syncCoordinator = syncCoordinator,
            downloadManager = downloadManager,
            pageLayoutEngine = pageLayoutEngine,
            sessionTracker = sessionTracker,
            sessionController = sessionController,
            feedSeenController = feedSeenController,
            favoriteMutationQueue = favoriteMutationQueue,
            ioDispatcher = ioDispatcher,
            defaultDispatcher = defaultDispatcher,
            nowMs = nowMs,
            uiState = _uiState,
            isNetworkOnline = { networkMonitor?.isOnline ?: syncCoordinator.isOnline },
            consumeDeferredLibrarySnapshot = {
                val snap = deferredLibrarySnapshot
                deferredLibrarySnapshot = null
                snap
            },
            applyLibrarySnapshot = { cur, snap, updatedActiveDoc ->
                applyLibrarySnapshot(cur = cur, snap = snap, updatedActiveDoc = updatedActiveDoc)
            },
            resolveReaderModes = { it.withResolvedReaderModes() },
            showReaderToast = ::showReaderToast,
            evictDeletedBookFromUiState = { homeBooksStateHelper.evictDeletedBookFromUiState(it) },
            evictDeletedLaterArticleFromUiState = ::evictDeletedLaterArticleFromUiState,
            refreshStorageStatsIfSettingsOpen = ::refreshStorageStatsIfSettingsOpen,
            cancelActiveBookXRayJobs = { xrayController.cancelActiveBookJobs() },
        )
    }

    private val homeBooksStateHelper: HomeBooksStateHelper by lazy {
        HomeBooksStateHelper(
            scope = viewModelScope,
            preferences = preferences,
            syncCoordinator = syncCoordinator,
            favoriteMutationQueue = favoriteMutationQueue,
            nowMs = nowMs,
            uiState = _uiState,
            mergeLoadedActiveDoc = { active, latest -> documentOpenHelper.mergeLoadedActiveDoc(active, latest) },
            resetHomeScrollPosition = ::resetHomeScrollPosition,
            resetSeriesScrollIfOpen = ::resetSeriesScrollIfOpen,
            zeroScrollOffsetKeepingIndex = ::zeroScrollOffsetKeepingIndex,
            cancelReaderJobsAndCaches = { documentOpenHelper.cancelReaderJobsAndCaches() },
            resetReaderToHomeState = { transform -> documentOpenHelper.resetReaderToHomeState(transform) },
            restartActiveFinishedBook = { documentOpenHelper.restartActiveFinishedBook(it) },
            ensureBookSessionActive = sessionController::ensureBookSessionActive,
            resolveReaderModes = { it.withResolvedReaderModes() },
            clearBookAutoPromote = { documentOpenHelper.clearAutoPromoteDocId() },
            resetAnchoredCharOffsetToZero = { documentOpenHelper.resetAnchoredCharOffsetToZero() },
            refreshStorageStatsIfSettingsOpen = ::refreshStorageStatsIfSettingsOpen,
            removeBookFromDeferredSnapshot = { docId ->
                deferredLibrarySnapshot?.let { snap ->
                    deferredLibrarySnapshot = snap.copy(
                        books = snap.books.filterNot { it.id == docId },
                        downloads = snap.downloads - docId,
                    )
                }
            },
            clearDirtyProgress = sessionController::clearDirtyProgress,
        )
    }

    init {
        accountController = AccountConnectionController(
            scope = viewModelScope,
            accountStore = accountStore,
            backendRegistry = backendRegistry,
            syncCoordinator = syncCoordinator,
            currentState = { _uiState.value },
            updateState = _uiState::update,
            nowMs = nowMs,
            onTabUiReset = ::resetTabUiStateAfterDisconnect,
        )
        observeAccountAndTabState()
        observeDocumentsAndSync()
        observePreferences()
        observeFaviconCacheUpdates()
        observeNetworkReconnect()
        viewModelScope.launch {
            isCoreReadyFlow.first { it }
            sessionController.recoverStartupSessionIfLoggedIn(
                accountStore.bindingFor(TabSlot.BOOKS) != null,
            )
        }
        xrayController.startObservingAfterCoreReady(isCoreReadyFlow)
    }

    private fun observeAccountAndTabState() {
        viewModelScope.launch {
            accountStore.stateFlow.collect { snapshot ->
                _uiState.update { cur ->
                    applyAccountSnapshotToState(cur, snapshot)
                }
            }
        }
        viewModelScope.launch {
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
                    _uiState.update { cur ->
                        cur.copy(tabStatusBySlot = projectedStatus)
                    }
                }
        }
        viewModelScope.launch {
            outboxDao.countByTab().collect { rows ->
                val mapped = buildMap {
                    for (row in rows) {
                        val slot = TabSlot.entries.firstOrNull { it.name == row.tabSlot } ?: continue
                        put(slot, row.count)
                    }
                }
                _uiState.update { cur ->
                    cur.copy(pendingOutboxCountByTab = mapped)
                }
            }
        }
    }

    private fun observeFaviconCacheUpdates() {
        val repo = faviconCacheRepository ?: return
        viewModelScope.launch {
            repo.cacheVersionFlow.collect { version ->
                _uiState.update { cur ->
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
        viewModelScope.launch {
            monitor.networkStateFlow
                .collect { netState ->
                    val wifiNow = netState.isConnected && netState.isUnmeteredWifi
                    if (wifiNow && !wasUnmeteredWifi) {
                        wasUnmeteredWifi = true
                        wifiReconnectJob?.cancel()
                        wifiReconnectJob = null
                        if (!isForegroundActive ||
                            !_uiState.value.isScreenInteractive ||
                            !accountStore.hasAnyConfiguredTab()
                        ) {
                            if (accountStore.hasAnyConfiguredTab()) {
                                hasPendingWifiReconnectBackfill = true
                            }
                        } else {
                            wifiReconnectJob = viewModelScope.launch {
                                delay(RECONNECT_SYNC_DEBOUNCE_MS)
                                val currentNet = monitor.networkStateFlow.value
                                if (isForegroundActive &&
                                    _uiState.value.isScreenInteractive &&
                                    currentNet.isConnected &&
                                    currentNet.isUnmeteredWifi &&
                                    accountStore.hasAnyConfiguredTab()
                                ) {
                                    hasPendingWifiReconnectBackfill = false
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
                        hasPendingWifiReconnectBackfill = false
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
                    if (!isForegroundActive || !accountStore.hasAnyConfiguredTab()) {
                        return@collect
                    }
                    reconnectSyncJob?.cancel()
                    reconnectSyncJob = viewModelScope.launch {
                        delay(RECONNECT_SYNC_DEBOUNCE_MS)
                        if (!isForegroundActive ||
                            !monitor.isOnline ||
                            !accountStore.hasAnyConfiguredTab()
                        ) {
                            return@launch
                        }
                        if (syncCoordinator.isSyncingFlow.value) return@launch
                        val now = nowMs()
                        val needsFullSync = hasPendingDeferredSync ||
                            lastForegroundSyncAttemptMs == 0L ||
                            now - lastForegroundSyncAttemptMs >= FOREGROUND_SYNC_COOLDOWN_MS
                        if (needsFullSync) {
                            syncNow(
                                forceFull = false,
                                reconcileBooksCatalog = _uiState.value.selectedTab == HomeTab.BOOKS,
                            )
                        } else {
                            val hasPendingOutbox = _uiState.value.pendingOutboxCountByTab.values.any { it > 0 } ||
                                withContext(ioDispatcher) { outboxDao.getAllOrdered().isNotEmpty() }
                            if (hasPendingOutbox && isForegroundActive && monitor.isOnline) {
                                syncCoordinator.flushOutbox()
                            }
                        }
                    }
                }
        }
    }

    private fun applyAccountSnapshotToState(
        state: ReaderUiState,
        snapshot: AccountStoreSnapshot,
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
        return state.copy(
            accountSnapshot = snapshot,
            feedCapabilities = feedCaps,
            laterCapabilities = laterCaps,
            booksCapabilities = booksCaps,
            accountsButtonLabel = label,
        )
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    private fun observeDocumentsAndSync() {
        viewModelScope.launch {
            combine(
                downloadManager.activeDownloadsFlow,
                syncCoordinator.isSyncingFlow,
                syncCoordinator.syncProgressFlow.map { it.active }.distinctUntilChanged(),
            ) { downloads, syncing, progressActive ->
                downloads to (syncing || progressActive)
            }
                .distinctUntilChanged()
                .collect { (downloads, syncing) ->
                    _uiState.update { cur ->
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
        viewModelScope.launch {
            _uiState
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
                            val effectiveFeedDocs = if (pendingUnseen.isEmpty()) {
                                feedDocs
                            } else {
                                feedDocs.map { doc ->
                                    if (doc.id in pendingUnseen && doc.isSeen) doc.copy(isSeen = false) else doc
                                }
                            }
                            val (feedUnseen, feedSeen) = HomePaginationHelper.partitionFeedArticles(
                                feedDocs = effectiveFeedDocs,
                                sessionSeenIds = sessionSeen,
                            )
                            FeedPartitionSnapshot(
                                feedDocs = feedDocs,
                                feedUnseen = feedUnseen,
                                feedSeen = feedSeen,
                                sessionSeenIds = sessionSeen,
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
                                downloads = _uiState.value.activeDownloads,
                                syncing = _uiState.value.isSyncing,
                            )
                        }.flowOn(defaultDispatcher)
                    }
                }
                .collect { snap ->
                    _uiState.update { cur ->
                        if (cur.route.isDocumentSessionRoute()) {
                            return@update cur
                        }
                        val resolvedFeed = feedSeenController.resolveFeedSlices(
                            feedDocs = snap.feedPartition.feedDocs,
                            rawUnseen = snap.feedPartition.feedUnseen,
                            rawSeen = snap.feedPartition.feedSeen,
                            sessionSeen = snap.feedPartition.sessionSeenIds,
                        )
                        val rawCandidateActiveDoc = cur.activeDoc?.let { active ->
                            snap.later.firstOrNull { it.id == active.id }
                                ?: snap.feedPartition.feedDocs.firstOrNull { it.id == active.id }
                                ?: snap.archive.firstOrNull { it.id == active.id }
                                ?: snap.books.firstOrNull { it.id == active.id }
                                ?: active
                        }
                        val candidateActiveDoc = rawCandidateActiveDoc?.let {
                            documentOpenHelper.mergeLoadedActiveDoc(cur.activeDoc, it)
                        }
                        deferredLibrarySnapshot = null
                        applyLibrarySnapshot(
                            cur = cur,
                            snap = snap.copy(
                                downloads = cur.activeDownloads,
                                syncing = cur.isSyncing,
                            ),
                            resolvedFeed = resolvedFeed,
                            updatedActiveDoc = candidateActiveDoc,
                        )
                    }
                }
        }
        viewModelScope.launch {
            _uiState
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
                    _uiState.update { cur ->
                        val currentActive = cur.activeDoc
                        if (!cur.route.isDocumentSessionRoute() ||
                            currentActive == null ||
                            currentActive.id != latestDoc.id
                        ) {
                            return@update cur
                        }
                        val withFavOverride = favoriteMutationQueue.applyOverrideIfActive(latestDoc)
                        val candidateActiveDoc = documentOpenHelper.mergeLoadedActiveDoc(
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
                }
        }
        viewModelScope.launch {
            syncCoordinator.lastSyncErrorFlow.collect { err ->
                _uiState.update { it.copy(syncError = err) }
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
            return cur.copy(activeDoc = updatedActiveDoc)
                .withOrganizedBooks(nextBooks)
                .withResolvedReaderModes()
        }

        val nextFeedUnseen = cur.feedUnseenArticles.filterNot { it.id == latestDoc.id }.toMutableList()
        val nextFeedSeen = cur.feedSeenArticles.filterNot { it.id == latestDoc.id }.toMutableList()
        val nextLater = cur.laterArticles.filterNot { it.id == latestDoc.id }.toMutableList()
        val nextArchive = cur.archiveArticles.filterNot { it.id == latestDoc.id }.toMutableList()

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
            latestDoc.tabSlot == TabSlot.FEED.name && latestDoc.location == DocumentLocations.FEED -> {
                if (!latestDoc.isSeen || latestDoc.id in cur.sessionSeenIds) {
                    nextFeedUnseen.add(latestDoc)
                    nextFeedUnseen.sortWith(
                        compareBy<ReaderDocumentEntity> { it.feedPublishedAtMs }
                            .thenBy { it.id },
                    )
                } else {
                    nextFeedSeen.add(latestDoc)
                    nextFeedSeen.sortWith(
                        compareByDescending<ReaderDocumentEntity> { it.feedPublishedAtMs }
                            .thenBy { it.id },
                    )
                }
            }
        }

        val nextContinueLater = HomePaginationHelper.resolveContinueReadingLaterArticle(
            laterArticles = nextLater,
            lastReadLaterArticleId = cur.lastReadLaterArticleId,
        )
        val orderedLater = HomePaginationHelper.orderLaterArticles(nextLater, nextContinueLater)
        return cur.copy(
            activeDoc = updatedActiveDoc,
            feedUnseenArticles = nextFeedUnseen,
            feedSeenArticles = nextFeedSeen,
            laterArticles = orderedLater,
            archiveArticles = nextArchive,
            continueReadingLaterArticle = nextContinueLater,
        ).withResolvedReaderModes()
    }

    private fun applyLibrarySnapshot(
        cur: ReaderUiState,
        snap: LibrarySnapshot,
        resolvedFeed: ResolvedFeedSlices = feedSeenController.resolveFeedSlices(
            feedDocs = snap.feedPartition.feedDocs,
            rawUnseen = snap.feedPartition.feedUnseen,
            rawSeen = snap.feedPartition.feedSeen,
            sessionSeen = snap.feedPartition.sessionSeenIds,
        ),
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
        val updated = cur.copy(
            feedUnseenArticles = resolvedFeed.feedUnseen,
            feedSeenArticles = resolvedFeed.feedSeen,
            sessionSeenIds = resolvedFeed.effectiveSessionSeen,
            laterArticles = if (laterUnchanged) cur.laterArticles else orderedLater,
            archiveArticles = effectiveArchive,
            books = if (booksUnchanged) cur.books else effectiveBooks,
            continueReadingLaterArticle = if (laterUnchanged) cur.continueReadingLaterArticle else nextContinueLater,
            activeDownloads = snap.downloads,
            isSyncing = snap.syncing,
            activeDoc = updatedActiveDoc,
        )
        val withOrganized = if (booksUnchanged) {
            updated.withResolvedReaderModes()
        } else {
            updated.withOrganizedBooks(effectiveBooks).withResolvedReaderModes()
        }
        return HomePaginationHelper.clampAllPages(
            state = withOrganized,
            feedUnseenCount = resolvedFeed.feedUnseen.size,
            feedSeenCount = resolvedFeed.feedSeen.size,
            laterCount = orderedLater.size,
            archiveCount = effectiveArchive.size,
            booksCount = withOrganized.organizedBooks.size,
        )
    }

    private fun isOnlyShelfProgressTimestampUpdate(
        cur: ReaderUiState,
        resolvedFeed: ResolvedFeedSlices,
        snap: LibrarySnapshot,
    ): Boolean =
        areListsSameExceptProgressAndTimestamps(cur.feedUnseenArticles, resolvedFeed.feedUnseen) &&
            areListsSameExceptProgressAndTimestamps(cur.feedSeenArticles, resolvedFeed.feedSeen) &&
            areListsSameExceptProgressAndTimestamps(cur.laterArticles, snap.later) &&
            areListsSameExceptProgressAndTimestamps(cur.archiveArticles, snap.archive) &&
            areListsSameExceptProgressAndTimestamps(cur.books, snap.books)

    private fun areListsSameExceptProgressAndTimestamps(
        prev: List<ReaderDocumentEntity>,
        next: List<ReaderDocumentEntity>,
    ): Boolean {
        if (prev === next) return true
        if (prev.size != next.size) return false
        if (prev.isEmpty()) return true
        var fastOrderMatch = true
        for (i in prev.indices) {
            val a = prev[i]
            val b = next[i]
            if (a.id != b.id) {
                fastOrderMatch = false
                break
            }
            if (!isOnlyProgressTimestampChange(a, b)) return false
        }
        if (fastOrderMatch) return true
        val prevById = HashMap<String, ReaderDocumentEntity>(prev.size * 2)
        for (doc in prev) {
            prevById[doc.id] = doc
        }
        if (prevById.size != next.size) return false
        for (docB in next) {
            val docA = prevById[docB.id] ?: return false
            if (!isOnlyProgressTimestampChange(docA, docB)) return false
        }
        return true
    }

    private fun observePreferences() {
        appearanceCoordinator.observePreferences(
            scope = viewModelScope,
            updateState = _uiState::update,
            onFormattingChanged = { documentOpenHelper.repaginateLastViewportIfOpen() },
        )
        viewModelScope.launch {
            combine(
                preferences.bookShelfFilterFlow,
                preferences.bookSortOptionFlow,
                preferences.bookViewModeFlow,
                preferences.bookPinReadingFirstFlow,
                preferences.bookStackSeriesFlow,
            ) { shelf, sortOption, viewMode, pinReadingFirst, stackSeries ->
                BookPrefsSnapshot(shelf, sortOption, viewMode, pinReadingFirst, stackSeries)
            }.collect { bookPrefs ->
                val curSnapshot = _uiState.value
                val seriesGen = if (!bookPrefs.stackSeries) {
                    resetSeriesScrollIfOpen(curSnapshot.openedSeriesKey, curSnapshot.seriesBooksScrollResetGeneration)
                } else {
                    curSnapshot.seriesBooksScrollResetGeneration
                }
                _uiState.update { cur ->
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
        viewModelScope.launch {
            preferences.lastReadBookIdFlow.collect { lastReadId ->
                _uiState.update { cur ->
                    if (cur.lastReadBookId == lastReadId) {
                        cur
                    } else {
                        cur.copy(lastReadBookId = lastReadId).withOrganizedBooks()
                    }
                }
            }
        }
        viewModelScope.launch {
            preferences.lastReadLaterArticleIdFlow.collect { lastReadLaterId ->
                _uiState.update { cur ->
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

    private data class BookPrefsSnapshot(
        val shelf: BookShelfFilter,
        val sortOption: BookSortOption,
        val viewMode: BookViewMode,
        val pinReadingFirst: Boolean,
        val stackSeries: Boolean,
    )

    fun cycleFooterMetricMode() {
        appearanceCoordinator.cycleFooterMetricMode(_uiState.value)
        _uiState.update { it.withResolvedReaderModes() }
    }

    fun toggleCompactBookFooterShowClock() {
        appearanceCoordinator.toggleCompactBookFooterShowClock(_uiState.value)
        _uiState.update { it.withResolvedReaderModes() }
    }

    fun setReaderPaginationEnabled(enabled: Boolean) {
        appearanceCoordinator.setReaderPaginationEnabled(_uiState.value, enabled)
        _uiState.update { it.withResolvedReaderModes() }
        documentOpenHelper.repaginateLastViewportIfOpen()
    }

    fun openAccounts() {
        dismissHomeToast()
        accountController.openAccounts()
    }

    fun openConnectSource(
        provider: ProviderType,
        targetTab: TabSlot? = null,
        reauthAccountId: AccountId? = null,
        returnToAccounts: Boolean = false,
    ) {
        dismissHomeToast()
        accountController.openConnectSource(
            provider = provider,
            targetTab = targetTab,
            reauthAccountId = reauthAccountId,
            returnToAccounts = returnToAccounts,
        )
    }

    fun updateConnectSourceToken(token: String) = accountController.updateConnectSourceToken(token)

    fun updateConnectSourceEmail(email: String) = accountController.updateConnectSourceEmail(email)

    fun updateConnectSourceUsername(username: String) = accountController.updateConnectSourceUsername(username)

    fun updateConnectSourcePassword(password: String) = accountController.updateConnectSourcePassword(password)

    fun selectConnectSourceGReaderPreset(preset: GReaderPreset) =
        accountController.selectConnectSourceGReaderPreset(preset)

    fun updateConnectSourceServerUrl(serverUrl: String) = accountController.updateConnectSourceServerUrl(serverUrl)

    fun submitConnectSource() = accountController.submitConnectSource()

    fun confirmReadwiseRotatedTokenReauth() = accountController.confirmReadwiseRotatedTokenReauth()

    fun confirmReadwiseDifferentAccountReauth() = accountController.confirmReadwiseDifferentAccountReauth()

    fun useAccountForTab(tab: TabSlot, accountId: AccountId) =
        accountController.useAccountForTab(tab, accountId)

    fun disconnectTab(tab: TabSlot) = accountController.disconnectTab(tab)

    fun signOutAccount(accountId: AccountId) = accountController.signOutAccount(accountId)

    private fun resetTabUiStateAfterDisconnect(tab: TabSlot) {
        if (!accountStore.hasAnyConfiguredTab()) {
            reconnectSyncJob?.cancel()
            reconnectSyncJob = null
            hasPendingDeferredSync = false
            lastForegroundSyncAttemptMs = 0L
        }
        favoriteMutationQueue.cancelForTab(tab)
        if (tab == TabSlot.FEED) {
            feedSeenController.cancelAndClearOnSignOut()
            feedLoadMoreJob?.cancel()
            feedLoadMoreJob = null
            homeScrollPositions.remove(HomeSlice.FEED_UNSEEN)
            homeScrollPositions.remove(HomeSlice.FEED_SEEN)
            homeScrollGenerations[HomeSlice.FEED_UNSEEN] =
                (homeScrollGenerations[HomeSlice.FEED_UNSEEN] ?: 0) + 1
            homeScrollGenerations[HomeSlice.FEED_SEEN] =
                (homeScrollGenerations[HomeSlice.FEED_SEEN] ?: 0) + 1
        } else if (tab == TabSlot.LATER) {
            val jobsToCancel = synchronized(laterArchiveJobLock) {
                pendingLaterArchiveJobs.values.toList().also { pendingLaterArchiveJobs.clear() }
            }
            jobsToCancel.forEach { it.cancel() }
            archiveLoadMoreJob?.cancel()
            archiveLoadMoreJob = null
            homeScrollPositions.remove(HomeSlice.LATER)
            homeScrollPositions.remove(HomeSlice.ARCHIVE)
            homeScrollGenerations[HomeSlice.LATER] =
                (homeScrollGenerations[HomeSlice.LATER] ?: 0) + 1
            homeScrollGenerations[HomeSlice.ARCHIVE] =
                (homeScrollGenerations[HomeSlice.ARCHIVE] ?: 0) + 1
        } else {
            xrayController.onBooksTabDisconnected()
            homeScrollPositions.remove(HomeSlice.BOOKS)
            homeScrollPositions.remove(HomeSlice.BOOKS_SERIES)
            homeScrollGenerations[HomeSlice.BOOKS] =
                (homeScrollGenerations[HomeSlice.BOOKS] ?: 0) + 1
            homeScrollGenerations[HomeSlice.BOOKS_SERIES] =
                (homeScrollGenerations[HomeSlice.BOOKS_SERIES] ?: 0) + 1
        }

        val currentState = _uiState.value
        val activeDoc = currentState.activeDoc
        val activeBelongsToTab = activeDoc != null && activeDoc.resolvedTabSlot == tab
        if (activeBelongsToTab) {
            documentOpenHelper.cancelReaderJobsAndCaches()
            deferredLibrarySnapshot = null
            _uiState.update { cur ->
                val targetRoute = if (cur.route.isDocumentSessionRoute()) {
                    AppRoute.Home
                } else {
                    cur.route
                }
                clearTabFieldsFromUiState(
                    cur.clearReaderOverlays().copy(
                        route = targetRoute,
                        activeDoc = null,
                        parsedDocument = null,
                        paginatedDocument = null,
                        isLoadingDocument = false,
                        isDownloadingDocument = false,
                        isFetchingFullArticle = false,
                        documentLoadError = null,
                    ),
                    tab = tab,
                ).withResolvedReaderModes()
            }
        } else {
            _uiState.update { cur -> clearTabFieldsFromUiState(cur, tab) }
        }
    }

    private fun clearTabFieldsFromUiState(state: ReaderUiState, tab: TabSlot): ReaderUiState = when (tab) {
        TabSlot.FEED -> state.copy(
            feedUnseenPage = 0,
            feedSeenPage = 0,
            feedUnseenScrollResetGeneration = homeScrollGenerations[HomeSlice.FEED_UNSEEN] ?: 0,
            sessionSeenIds = emptySet(),
            isLoadingMoreFeed = false,
        )
        TabSlot.LATER -> state.copy(
            laterPage = 0,
            archivePage = 0,
            isLoadingMoreArchive = false,
            continueReadingLaterArticle = null,
            lastReadLaterArticleId = null,
        )
        TabSlot.BOOKS -> state.copy(
            booksPage = 0,
            seriesBooksPage = 0,
            booksScrollResetGeneration = homeScrollGenerations[HomeSlice.BOOKS] ?: 0,
            seriesBooksScrollResetGeneration = homeScrollGenerations[HomeSlice.BOOKS_SERIES] ?: 0,
            openedSeriesKey = null,
            openedSeriesBooks = emptyList(),
            selectedBookForDetails = null,
            continueReadingBook = null,
            lastReadBookId = null,
        )
    }

    fun selectHomeTab(tab: HomeTab) {
        val prevTab = _uiState.value.selectedTab
        if (prevTab != tab) {
            clearFeedSessionSeenAndFlush()
        }
        preferences.setSelectedHomeTab(tab.toPreferenceKey())
        _uiState.update { cur ->
            cur.copy(selectedTab = tab).withResolvedReaderModes()
        }
        if (prevTab != tab && tab == HomeTab.FEED) {
            syncIfCooldownElapsed(flushOutboxWhenSkipped = false)
        }
    }

    fun selectFeedFilter(filter: FeedFilter) {
        val prevFilter = _uiState.value.feedFilter
        if (prevFilter != filter) {
            clearFeedSessionSeenAndFlush()
        }
        _uiState.update { it.copy(feedFilter = filter) }
    }

    fun selectArticleFilter(filter: ArticleFilter) {
        _uiState.update { it.copy(articleFilter = filter) }
    }

    fun setFeedArticlesPerPage(itemsPerPage: Int) {
        updateTabArticlesPerPage(
            itemsPerPage = itemsPerPage,
            currentSize = { it.feedArticlesPerPage },
            firstPage = { it.feedUnseenPage },
            firstCount = { it.feedUnseenArticles.size },
            secondPage = { it.feedSeenPage },
            secondCount = { it.feedSeenArticles.size },
        ) { cur, clampedSize, reanchoredFirst, reanchoredSecond ->
            cur.copy(
                feedArticlesPerPage = clampedSize,
                feedUnseenPage = reanchoredFirst,
                feedSeenPage = reanchoredSecond,
            )
        }
    }

    fun setLaterArticlesPerPage(itemsPerPage: Int) {
        updateTabArticlesPerPage(
            itemsPerPage = itemsPerPage,
            currentSize = { it.laterArticlesPerPage },
            firstPage = { it.laterPage },
            firstCount = { it.laterArticles.size },
            secondPage = { it.archivePage },
            secondCount = { it.archiveArticles.size },
        ) { cur, clampedSize, reanchoredFirst, reanchoredSecond ->
            cur.copy(
                laterArticlesPerPage = clampedSize,
                laterPage = reanchoredFirst,
                archivePage = reanchoredSecond,
            )
        }
    }

    private fun updateTabArticlesPerPage(
        itemsPerPage: Int,
        currentSize: (ReaderUiState) -> Int,
        firstPage: (ReaderUiState) -> Int,
        firstCount: (ReaderUiState) -> Int,
        secondPage: (ReaderUiState) -> Int,
        secondCount: (ReaderUiState) -> Int,
        applyUpdate: (ReaderUiState, Int, Int, Int) -> ReaderUiState,
    ) {
        val clampedSize = itemsPerPage.coerceAtLeast(MIN_ARTICLES_PER_PAGE)
        _uiState.update { cur ->
            val oldSize = currentSize(cur).coerceAtLeast(MIN_ARTICLES_PER_PAGE)
            if (oldSize == clampedSize) return@update cur
            val reanchoredFirst = HomePaginationHelper.clampPage(
                page = (firstPage(cur) * oldSize) / clampedSize,
                itemCount = firstCount(cur),
                pageSize = clampedSize,
            )
            val reanchoredSecond = HomePaginationHelper.clampPage(
                page = (secondPage(cur) * oldSize) / clampedSize,
                itemCount = secondCount(cur),
                pageSize = clampedSize,
            )
            applyUpdate(cur, clampedSize, reanchoredFirst, reanchoredSecond)
        }
    }

    fun setFeedUnseenPage(targetPage: Int) {
        val state = _uiState.value
        val feedPageSize = state.feedArticlesPerPage.coerceAtLeast(MIN_ARTICLES_PER_PAGE)
        val (clampedTarget, sessionSeen) = feedSeenController.onFeedUnseenPageTurn(
            items = state.feedUnseenArticles,
            prevPage = state.feedUnseenPage,
            targetPage = targetPage,
            feedPageSize = feedPageSize,
        )
        _uiState.update {
            it.copy(
                feedUnseenPage = clampedTarget,
                sessionSeenIds = sessionSeen,
            )
        }
    }

    fun setFeedSeenPage(page: Int) = setHomeSlicePage(HomeSlice.FEED_SEEN, page)

    fun advancePastFinalFeedSeenPage() {
        advancePastFinalPaginatedSlice(
            slice = HomeSlice.FEED_SEEN,
            canLoadMore = syncCoordinator.canLoadMoreFeedFlow.value,
            itemsSelector = { it.feedSeenArticles },
            hasUiUpdated = { prev, latest ->
                latest.feedSeenArticles != prev.feedSeenArticles ||
                    latest.feedUnseenArticles != prev.feedUnseenArticles
            },
            launchLoadMore = ::getOrLaunchFeedLoadMoreJob,
        )
    }

    fun advancePastFinalFeedUnseenPage() {
        val state = _uiState.value
        if (state.feedUnseenArticles.isEmpty()) return
        clearFeedUnseenAndMarkIds(HomePaginationHelper.finalFeedUnseenPageIds(state))
    }

    fun markFeedArticlesSeenOnScroll(docIds: List<String>) {
        val state = _uiState.value
        val updatedSessionSeen = feedSeenController.markArticlesSeenOnScroll(
            nonEInkMode = state.nonEInkMode,
            feedUnseenArticles = state.feedUnseenArticles,
            docIds = docIds,
        ) ?: return
        _uiState.update { it.copy(sessionSeenIds = updatedSessionSeen) }
    }

    fun markAllFeedUnseenSeen() {
        val state = _uiState.value
        if (state.feedUnseenArticles.isEmpty()) return
        val currentSessionSeen = feedSeenController.sessionSeenIdsFlow.value
        val remainingIds = state.feedUnseenArticles
            .filter { !it.isSeen && it.id !in currentSessionSeen }
            .map { it.id }
        clearFeedUnseenAndMarkIds(remainingIds)
    }

    private fun clearFeedUnseenAndMarkIds(idsToMark: List<String>) {
        val prevState = _uiState.value
        feedSeenController.clearFeedUnseenAndMarkIds(
            idsToMark = idsToMark,
            prevFeedUnseen = prevState.feedUnseenArticles,
            prevFeedUnseenPage = prevState.feedUnseenPage,
            onOptimisticClear = { remainingUnseen ->
                val nextGen = resetHomeScrollPosition(HomeSlice.FEED_UNSEEN)
                _uiState.update {
                    it.copy(
                        feedUnseenArticles = remainingUnseen,
                        feedUnseenPage = 0,
                        sessionSeenIds = emptySet(),
                        feedUnseenScrollResetGeneration = nextGen,
                    )
                }
            },
            onRollback = { prevFeedUnseen, prevFeedUnseenPage, restoredSessionSeen, optimisticRemaining ->
                _uiState.update { cur ->
                    if (cur.feedUnseenArticles.isEmpty() || cur.feedUnseenArticles == optimisticRemaining) {
                        cur.copy(
                            feedUnseenArticles = prevFeedUnseen,
                            feedUnseenPage = prevFeedUnseenPage,
                            sessionSeenIds = restoredSessionSeen,
                        )
                    } else {
                        cur.copy(sessionSeenIds = restoredSessionSeen)
                    }
                }
            },
        )
    }

    fun setLaterPage(page: Int) = setHomeSlicePage(HomeSlice.LATER, page)

    fun setArchivePage(page: Int) = setHomeSlicePage(HomeSlice.ARCHIVE, page)

    fun advancePastFinalArchivePage() {
        advancePastFinalPaginatedSlice(
            slice = HomeSlice.ARCHIVE,
            canLoadMore = syncCoordinator.canLoadMoreArchiveFlow.value,
            itemsSelector = { it.archiveArticles },
            hasUiUpdated = { prev, latest -> latest.archiveArticles != prev.archiveArticles },
            launchLoadMore = ::getOrLaunchArchiveLoadMoreJob,
        )
    }

    fun setBooksPage(page: Int) {
        if (_uiState.value.openedSeriesKey != null) return
        setHomeSlicePage(HomeSlice.BOOKS, page)
    }

    fun selectBookShelfFilter(filter: BookShelfFilter) =
        homeBooksStateHelper.selectBookShelfFilter(filter)

    fun selectBookSortOption(option: BookSortOption) =
        homeBooksStateHelper.selectBookSortOption(option)

    fun selectBookViewMode(mode: BookViewMode) =
        homeBooksStateHelper.selectBookViewMode(mode)

    fun setBookPinReadingFirst(enabled: Boolean) =
        homeBooksStateHelper.setBookPinReadingFirst(enabled)

    fun setBookStackSeries(enabled: Boolean) =
        homeBooksStateHelper.setBookStackSeries(enabled)

    fun setBooksSortSheetVisible(visible: Boolean) =
        homeBooksStateHelper.setBooksSortSheetVisible(visible)

    fun openSeriesStack(seriesKey: String) =
        homeBooksStateHelper.openSeriesStack(seriesKey)

    fun closeSeriesStack() =
        homeBooksStateHelper.closeSeriesStack()

    fun setSeriesBooksPage(page: Int) {
        if (_uiState.value.openedSeriesKey == null) return
        setHomeSlicePage(HomeSlice.BOOKS_SERIES, page)
    }

    fun openBookDetails(docId: String) =
        homeBooksStateHelper.openBookDetails(docId)

    fun closeBookDetails() =
        homeBooksStateHelper.closeBookDetails()

    fun setBookStatus(docId: String, status: BookStatus) =
        homeBooksStateHelper.setBookStatus(docId, status)

    fun downloadBookNow(docId: String) =
        homeBooksStateHelper.downloadBookNow(docId)

    fun removeBookDownload(docId: String) =
        homeBooksStateHelper.removeBookDownload(docId)

    fun toggleBookFavorite(docId: String) =
        homeBooksStateHelper.toggleBookFavorite(docId)

    private fun evictDeletedLaterArticleFromUiState(docId: String) {
        if (preferences.lastReadLaterArticleIdFlow.value == docId) {
            preferences.setLastReadLaterArticleId(null)
        }
        deferredLibrarySnapshot?.let { snap ->
            deferredLibrarySnapshot = snap.copy(
                later = snap.later.filterNot { it.id == docId },
                archive = snap.archive.filterNot { it.id == docId },
                downloads = snap.downloads - docId,
            )
        }
        _uiState.update { cur ->
            val updatedLater = cur.laterArticles.filterNot { it.id == docId }
            val updatedArchive = cur.archiveArticles.filterNot { it.id == docId }
            val nextLastReadLaterId = if (cur.lastReadLaterArticleId == docId) null else cur.lastReadLaterArticleId
            val nextContinueLater = HomePaginationHelper.resolveContinueReadingLaterArticle(
                laterArticles = updatedLater,
                lastReadLaterArticleId = nextLastReadLaterId,
            )
            val orderedLater = HomePaginationHelper.orderLaterArticles(updatedLater, nextContinueLater)
            val articlePageSize = cur.laterArticlesPerPage.coerceAtLeast(MIN_ARTICLES_PER_PAGE)
            cur.copy(
                laterArticles = orderedLater,
                archiveArticles = updatedArchive,
                activeDownloads = cur.activeDownloads - docId,
                lastReadLaterArticleId = nextLastReadLaterId,
                continueReadingLaterArticle = nextContinueLater,
                laterPage = HomePaginationHelper.clampPage(cur.laterPage, orderedLater.size, articlePageSize),
                archivePage = HomePaginationHelper.clampPage(cur.archivePage, updatedArchive.size, articlePageSize),
            )
        }
    }

    fun resetCurrentHomePageToZero() {
        val slice = HomePaginationHelper.activeSlice(_uiState.value)
        when (slice) {
            HomeSlice.FEED_UNSEEN -> {
                clearFeedSessionSeenAndFlush()
                setHomeSlicePage(slice, 0)
            }
            HomeSlice.BOOKS -> {
                val nextGen = resetHomeScrollPosition(HomeSlice.BOOKS)
                _uiState.update { cur ->
                    HomePaginationHelper.withSlicePage(cur, HomeSlice.BOOKS, 0).copy(
                        booksScrollResetGeneration = nextGen,
                    )
                }
            }
            HomeSlice.BOOKS_SERIES -> {
                val nextGen = resetHomeScrollPosition(HomeSlice.BOOKS_SERIES)
                _uiState.update { cur ->
                    HomePaginationHelper.withSlicePage(cur, HomeSlice.BOOKS_SERIES, 0).copy(
                        seriesBooksScrollResetGeneration = nextGen,
                    )
                }
            }
            else -> setHomeSlicePage(slice, 0)
        }
    }

    private fun setHomeSlicePage(slice: HomeSlice, page: Int) {
        if (slice == HomeSlice.FEED_UNSEEN) {
            setFeedUnseenPage(page)
            return
        }
        var updatedState: ReaderUiState? = null
        _uiState.update { cur ->
            val next = HomePaginationHelper.withSlicePage(cur, slice, page)
            updatedState = next
            next
        }
        val state = updatedState ?: return
        when (slice) {
            HomeSlice.ARCHIVE -> {
                if (state.archiveArticles.isNotEmpty() &&
                    HomePaginationHelper.isAtFinalArchivePage(state) &&
                    accountStore.bindingFor(TabSlot.LATER) != null &&
                    syncCoordinator.canLoadMoreArchiveFlow.value
                ) {
                    getOrLaunchArchiveLoadMoreJob()
                }
            }
            HomeSlice.FEED_SEEN -> {
                if (state.feedSeenArticles.isNotEmpty() &&
                    HomePaginationHelper.isAtFinalFeedSeenPage(state) &&
                    accountStore.bindingFor(TabSlot.FEED) != null &&
                    syncCoordinator.canLoadMoreFeedFlow.value
                ) {
                    getOrLaunchFeedLoadMoreJob()
                }
            }
            else -> Unit
        }
    }

    private fun getOrLaunchArchiveLoadMoreJob(): Deferred<Int>? =
        getOrLaunchLoadMoreJob(
            tab = TabSlot.LATER,
            canLoadMore = { syncCoordinator.canLoadMoreArchiveFlow.value },
            getJob = { archiveLoadMoreJob },
            setJob = { archiveLoadMoreJob = it },
            setLoading = { loading -> _uiState.update { it.copy(isLoadingMoreArchive = loading) } },
            loadPage = { syncCoordinator.loadMoreArchivePage() },
        )

    private fun getOrLaunchFeedLoadMoreJob(): Deferred<Int>? =
        getOrLaunchLoadMoreJob(
            tab = TabSlot.FEED,
            canLoadMore = { syncCoordinator.canLoadMoreFeedFlow.value },
            getJob = { feedLoadMoreJob },
            setJob = { feedLoadMoreJob = it },
            setLoading = { loading -> _uiState.update { it.copy(isLoadingMoreFeed = loading) } },
            loadPage = { syncCoordinator.loadMoreFeedPage() },
        )

    private fun getOrLaunchLoadMoreJob(
        tab: TabSlot,
        canLoadMore: () -> Boolean,
        getJob: () -> Deferred<Int>?,
        setJob: (Deferred<Int>?) -> Unit,
        setLoading: (Boolean) -> Unit,
        loadPage: suspend () -> Int,
    ): Deferred<Int>? {
        val existing = getJob()
        if (existing != null && existing.isActive) return existing
        if (accountStore.bindingFor(tab) == null || !canLoadMore()) return null
        setLoading(true)
        val deferred = viewModelScope.async { loadPage() }
        setJob(deferred)
        deferred.invokeOnCompletion {
            if (getJob() === deferred) {
                setJob(null)
                setLoading(false)
            }
        }
        return deferred
    }

    private fun advancePastFinalPaginatedSlice(
        slice: HomeSlice,
        canLoadMore: Boolean,
        itemsSelector: (ReaderUiState) -> List<ReaderDocumentEntity>,
        hasUiUpdated: (ReaderUiState, ReaderUiState) -> Boolean,
        launchLoadMore: () -> Deferred<Int>?,
    ) {
        val state = _uiState.value
        val items = itemsSelector(state)
        val requiredTab = if (slice == HomeSlice.ARCHIVE) TabSlot.LATER else TabSlot.FEED
        if (accountStore.bindingFor(requiredTab) == null || !canLoadMore || items.isEmpty()) return
        val boundaryPage = HomePaginationHelper.currentPage(state, slice)
        val prevPageSize = HomePaginationHelper.pageSize(state, slice)
        val prevPageCount = HomePaginationHelper.homePageCount(items.size, prevPageSize)
        val job = launchLoadMore() ?: return
        viewModelScope.launch {
            val added = job.await()
            if (added > 0) {
                withTimeoutOrNull(1_000L) {
                    _uiState.first { latest -> hasUiUpdated(state, latest) }
                }
            }
            val latest = _uiState.value
            val latestPageSize = HomePaginationHelper.pageSize(latest, slice)
            val newPageCount = HomePaginationHelper.homePageCount(itemsSelector(latest).size, latestPageSize)
            if (newPageCount > prevPageCount &&
                HomePaginationHelper.activeSlice(latest) == slice &&
                HomePaginationHelper.currentPage(latest, slice) == boundaryPage
            ) {
                setHomeSlicePage(slice, boundaryPage + 1)
            }
        }
    }

    private fun stepActiveHomePage(delta: Int) {
        val state = _uiState.value
        val slice = HomePaginationHelper.activeSlice(state)
        if (delta > 0) {
            when {
                slice == HomeSlice.FEED_UNSEEN &&
                    state.feedUnseenArticles.isNotEmpty() &&
                    HomePaginationHelper.isAtFinalFeedUnseenPage(state) -> {
                    advancePastFinalFeedUnseenPage()
                    return
                }
                slice == HomeSlice.ARCHIVE &&
                    state.archiveArticles.isNotEmpty() &&
                    HomePaginationHelper.isAtFinalArchivePage(state) -> {
                    advancePastFinalArchivePage()
                    return
                }
                slice == HomeSlice.FEED_SEEN &&
                    state.feedSeenArticles.isNotEmpty() &&
                    HomePaginationHelper.isAtFinalFeedSeenPage(state) -> {
                    advancePastFinalFeedSeenPage()
                    return
                }
            }
        }
        val currentPage = HomePaginationHelper.currentPage(state, slice)
        setHomeSlicePage(slice, currentPage + delta)
    }

    private fun resetFeedSeenForSync() {
        feedSeenController.resetForSyncNow {
            val nextGen = resetHomeScrollPosition(HomeSlice.FEED_UNSEEN)
            _uiState.update {
                it.copy(
                    feedUnseenPage = 0,
                    sessionSeenIds = emptySet(),
                    feedUnseenScrollResetGeneration = nextGen,
                )
            }
        }
    }

    private fun recordSyncCompletionOutcome(
        syncedOk: Boolean,
        targetTabs: Collection<TabSlot>,
        clearDeferredWhenNoError: Boolean,
    ) {
        if (syncedOk) {
            hasPendingDeferredSync = false
            lastForegroundSyncAttemptMs = nowMs()
            return
        }
        val online = networkMonitor?.isOnline ?: syncCoordinator.isOnline
        val tabStatuses = syncCoordinator.tabStatusFlow.value
        var hasNonAuthFailure = false
        var hasAuthBlocked = false
        for (tab in targetTabs) {
            val st = tabStatuses[tab]
            val acc = accountStore.bindingFor(tab)?.let(accountStore::accountFor)
            val authBlocked = acc?.needsReauth == true || st?.needsReauth == true
            if (authBlocked) {
                hasAuthBlocked = true
            } else if (!online || st?.errorMessage != null) {
                hasNonAuthFailure = true
            }
        }
        if (hasNonAuthFailure) {
            hasPendingDeferredSync = true
        } else if (clearDeferredWhenNoError || hasAuthBlocked) {
            hasPendingDeferredSync = false
            lastForegroundSyncAttemptMs = nowMs()
        }
    }

    fun syncNow(
        forceFull: Boolean = false,
        reconcileBooksCatalog: Boolean = true,
    ) {
        if (!accountStore.hasAnyConfiguredTab()) return
        if (accountStore.bindingFor(TabSlot.FEED) != null) {
            resetFeedSeenForSync()
        }
        hasPendingWifiReconnectBackfill = false
        wifiReconnectJob?.cancel()
        wifiReconnectJob = null
        viewModelScope.launch {
            val syncedOk = syncCoordinator.syncAll(
                forceFullSync = forceFull,
                reconcileBooksCatalog = reconcileBooksCatalog,
            )
            val boundTabs = TabSlot.entries.filter { accountStore.bindingFor(it) != null }
            recordSyncCompletionOutcome(
                syncedOk = syncedOk,
                targetTabs = boundTabs,
                clearDeferredWhenNoError = true,
            )
            refreshStorageStatsIfSettingsOpen()
        }
    }

    fun syncTab(
        tab: TabSlot,
        forceFull: Boolean = false,
    ) {
        if (accountStore.bindingFor(tab) == null) return
        if (tab == TabSlot.FEED) {
            resetFeedSeenForSync()
        }
        viewModelScope.launch {
            val syncedOk = syncCoordinator.syncTab(
                tab = tab,
                forceFullSync = forceFull,
            )
            recordSyncCompletionOutcome(
                syncedOk = syncedOk,
                targetTabs = listOf(tab),
                clearDeferredWhenNoError = false,
            )
            refreshStorageStatsIfSettingsOpen()
        }
    }

    fun openDocument(doc: ReaderDocumentEntity) {
        dismissHomeToast()
        documentOpenHelper.openDocument(doc)
    }

    fun retryOpenActiveDocument() =
        documentOpenHelper.retryOpenActiveDocument()

    fun paginateReaderViewport(
        viewportWidthPx: Int,
        viewportHeightPx: Int,
        density: Float,
        scaledDensity: Float,
        footerReservePx: Int,
        cutoutInsets: DisplayCutoutInsets = DisplayCutoutInsets.ZERO,
    ) = documentOpenHelper.paginateReaderViewport(
        viewportWidthPx = viewportWidthPx,
        viewportHeightPx = viewportHeightPx,
        density = density,
        scaledDensity = scaledDensity,
        footerReservePx = footerReservePx,
        cutoutInsets = cutoutInsets,
    )

    fun goToReaderPage(pageIndex: Int) =
        documentOpenHelper.goToReaderPage(pageIndex)

    fun onScrollReaderPageVisible(pageIndex: Int) =
        documentOpenHelper.onScrollReaderPageVisible(pageIndex)

    fun nextReaderPage() =
        documentOpenHelper.nextReaderPage()

    fun prevReaderPage() =
        documentOpenHelper.prevReaderPage()

    fun nextChapter() =
        documentOpenHelper.nextChapter()

    fun prevChapter() =
        documentOpenHelper.prevChapter()

    fun toggleReaderOverlay() =
        documentOpenHelper.toggleReaderOverlay()

    fun hideReaderOverlay() =
        documentOpenHelper.hideReaderOverlay()

    fun setReaderOverlayVisible(visible: Boolean) =
        documentOpenHelper.setReaderOverlayVisible(visible)

    fun toggleFormattingSheet() =
        documentOpenHelper.toggleFormattingSheet()

    fun openLinkActionSheet(rawUrl: String) =
        documentOpenHelper.openLinkActionSheet(rawUrl)

    fun dismissLinkActionSheet() =
        documentOpenHelper.dismissLinkActionSheet()

    fun openFootnote(footnoteId: String) =
        documentOpenHelper.openFootnote(footnoteId)

    fun dismissFootnote() =
        documentOpenHelper.dismissFootnote()

    fun setActiveFootnotePage(page: Int) =
        documentOpenHelper.setActiveFootnotePage(page)

    fun setActiveFootnoteTotalPages(totalPages: Int) =
        documentOpenHelper.setActiveFootnoteTotalPages(totalPages)

    fun jumpToActiveFootnote() =
        documentOpenHelper.jumpToActiveFootnote()

    fun returnFromFootnoteJump() =
        documentOpenHelper.returnFromFootnoteJump()

    fun dismissFootnoteReturnAnchor() =
        documentOpenHelper.dismissFootnoteReturnAnchor()

    fun jumpToBacklink(targetBlockIndex: Int, targetCharOffset: Int) =
        documentOpenHelper.jumpToBacklink(targetBlockIndex, targetCharOffset)

    fun openTableViewer(blockIndex: Int) =
        documentOpenHelper.openTableViewer(blockIndex)

    fun dismissTableViewer() =
        documentOpenHelper.dismissTableViewer()

    fun openImageAlt(alt: ImageAltText) =
        documentOpenHelper.openImageAlt(alt)

    fun dismissImageAlt() =
        documentOpenHelper.dismissImageAlt()

    fun setActiveTableColPage(page: Int) =
        documentOpenHelper.setActiveTableColPage(page)

    fun setActiveTableRowPage(page: Int) =
        documentOpenHelper.setActiveTableRowPage(page)

    fun setTableViewerPageBounds(totalColPages: Int, totalRowPages: Int) =
        documentOpenHelper.setTableViewerPageBounds(totalColPages, totalRowPages)

    fun toggleTablePinFirstColumn() =
        documentOpenHelper.toggleTablePinFirstColumn()

    fun showHomeToast(
        message: String,
        durationMs: Long = HOME_TOAST_DURATION_MS,
    ) {
        homeToastJob?.cancel()
        _uiState.update { it.copy(homeToastMessage = message) }
        homeToastJob = viewModelScope.launch {
            delay(durationMs)
            _uiState.update { cur ->
                if (cur.homeToastMessage == message) cur.copy(homeToastMessage = null) else cur
            }
        }
    }

    fun dismissHomeToast() {
        homeToastJob?.cancel()
        homeToastJob = null
        if (_uiState.value.homeToastMessage != null) {
            _uiState.update { it.copy(homeToastMessage = null) }
        }
    }

    fun showReaderToast(message: String) {
        readerToastJob?.cancel()
        _uiState.update { it.copy(readerToastMessage = message) }
        readerToastJob = viewModelScope.launch {
            delay(READER_TOAST_DURATION_MS)
            _uiState.update { cur ->
                if (cur.readerToastMessage == message) cur.copy(readerToastMessage = null) else cur
            }
        }
    }

    fun dismissReaderToast() {
        readerToastJob?.cancel()
        readerToastJob = null
        if (_uiState.value.readerToastMessage != null) {
            _uiState.update { it.copy(readerToastMessage = null) }
        }
    }

    fun saveLinkUrlToLater(rawUrl: String) =
        documentOpenHelper.saveLinkUrlToLater(rawUrl)

    fun requestConfirmAction(action: ConfirmAction? = null) =
        documentOpenHelper.requestConfirmAction(action)

    fun cancelConfirmAction() =
        documentOpenHelper.cancelConfirmAction()

    fun confirmPendingAction() =
        documentOpenHelper.confirmPendingAction()

    fun toggleActiveDocumentFavorite() =
        documentOpenHelper.toggleActiveDocumentFavorite()

    fun saveActiveFeedArticleToLater() =
        documentOpenHelper.saveActiveFeedArticleToLater()

    fun fetchFullArticleForActiveDoc() =
        documentOpenHelper.fetchFullArticleForActiveDoc()

    fun markActiveFeedArticleUnseen() =
        documentOpenHelper.markActiveFeedArticleUnseen()

    fun toggleFeedArticleSeen(doc: ReaderDocumentEntity) {
        if (!doc.isFeed) return
        if (accountStore.bindingFor(TabSlot.FEED) == null) return
        dismissHomeToast()
        val curState = _uiState.value
        val currentDoc = curState.feedUnseenArticles.firstOrNull { it.id == doc.id }
            ?: curState.feedSeenArticles.firstOrNull { it.id == doc.id }
            ?: return
        val currentlySeen = currentDoc.isSeen || currentDoc.id in curState.sessionSeenIds
        if (!currentlySeen) {
            val sessionSeen = feedSeenController.markSingleArticleSeen(currentDoc.id)
            _uiState.update { it.copy(sessionSeenIds = sessionSeen) }
            showHomeToast("Marked seen")
        } else {
            val sessionSeen = feedSeenController.markSingleArticleUnseen(
                docId = currentDoc.id,
                flushImmediately = false,
            )
            _uiState.update { cur ->
                val unseenCopy = currentDoc.copy(isSeen = false, readingProgress = 0f)
                val updatedUnseen = if (cur.feedUnseenArticles.any { it.id == currentDoc.id }) {
                    cur.feedUnseenArticles.map {
                        if (it.id == currentDoc.id) it.copy(isSeen = false, readingProgress = 0f) else it
                    }
                } else {
                    (cur.feedUnseenArticles + unseenCopy)
                        .sortedWith(compareBy<ReaderDocumentEntity> { it.feedPublishedAtMs }.thenBy { it.id })
                }
                val updatedSeen = cur.feedSeenArticles.filterNot { it.id == currentDoc.id }
                val feedPageSize = cur.feedArticlesPerPage.coerceAtLeast(MIN_ARTICLES_PER_PAGE)
                cur.copy(
                    feedUnseenArticles = updatedUnseen,
                    feedSeenArticles = updatedSeen,
                    sessionSeenIds = sessionSeen,
                    feedUnseenPage = HomePaginationHelper.clampPage(cur.feedUnseenPage, updatedUnseen.size, feedPageSize),
                    feedSeenPage = HomePaginationHelper.clampPage(cur.feedSeenPage, updatedSeen.size, feedPageSize),
                )
            }
            showHomeToast("Marked unseen")
        }
    }

    fun currentTabSyncProgress(slot: TabSlot): SyncProgress =
        syncCoordinator.tabStatusFlow.value[slot]?.syncProgress ?: SyncProgress()

    fun saveFeedArticleToLater(doc: ReaderDocumentEntity) {
        if (!doc.isFeed) return
        dismissHomeToast()
        val curState = _uiState.value
        val currentDoc = curState.feedUnseenArticles.firstOrNull { it.id == doc.id }
            ?: curState.feedSeenArticles.firstOrNull { it.id == doc.id }
            ?: return
        when (val plan = resolveFeedToLaterPlan(currentDoc, accountStore, backendRegistry)) {
            FeedToLaterPlan.UnconfiguredLater -> {
                showHomeToast(UNCONFIGURED_LATER_TOAST, READER_TOAST_DURATION_MS)
            }
            is FeedToLaterPlan.SameAccountInPlace -> {
                val sessionSeen = feedSeenController.removeFromSessionSeen(currentDoc.id, alsoUnsuppress = true)
                _uiState.update { cur ->
                    val updatedUnseen = cur.feedUnseenArticles.filterNot { it.id == currentDoc.id }
                    val updatedSeen = cur.feedSeenArticles.filterNot { it.id == currentDoc.id }
                    val feedPageSize = cur.feedArticlesPerPage.coerceAtLeast(MIN_ARTICLES_PER_PAGE)
                    cur.copy(
                        feedUnseenArticles = updatedUnseen,
                        feedSeenArticles = updatedSeen,
                        sessionSeenIds = sessionSeen,
                        feedUnseenPage = HomePaginationHelper.clampPage(cur.feedUnseenPage, updatedUnseen.size, feedPageSize),
                        feedSeenPage = HomePaginationHelper.clampPage(cur.feedSeenPage, updatedSeen.size, feedPageSize),
                    )
                }
                showHomeToast("Saved")
                (appScope ?: viewModelScope).launch {
                    syncCoordinator.moveArticleToLater(currentDoc.id)
                }
            }
            is FeedToLaterPlan.UnsupportedSaveUrl -> {
                showHomeToast("${plan.providerDisplayName} does not support saving URLs.", READER_TOAST_DURATION_MS)
            }
            FeedToLaterPlan.MissingSourceUrl -> {
                showHomeToast("No article URL available to save.", READER_TOAST_DURATION_MS)
            }
            is FeedToLaterPlan.SaveExternalUrl -> {
                val alreadySessionSeen = currentDoc.id in feedSeenController.sessionSeenIdsFlow.value
                val markedSessionSeen = if (!currentDoc.isSeen && !alreadySessionSeen) {
                    feedSeenController.markSingleArticleSeen(currentDoc.id)
                } else {
                    null
                }
                _uiState.update { cur ->
                    cur.copy(
                        sessionSeenIds = markedSessionSeen ?: cur.sessionSeenIds,
                        feedUnseenArticles = cur.feedUnseenArticles.map { item ->
                            if (item.id == currentDoc.id) item.copy(isSavedToLater = true) else item
                        },
                        feedSeenArticles = cur.feedSeenArticles.map { item ->
                            if (item.id == currentDoc.id) item.copy(isSavedToLater = true) else item
                        },
                    )
                }
                showHomeToast("Saved")
                (appScope ?: viewModelScope).launch {
                    withContext(ioDispatcher) {
                        documentDao.updateSavedToLater(currentDoc.id, true)
                    }
                    syncCoordinator.saveExternalUrlToLater(plan.targetUrl, sourceDoc = currentDoc)
                }
            }
        }
    }

    fun toggleLaterArticleArchive(doc: ReaderDocumentEntity) {
        if (doc.isBook || doc.isFeed) return
        dismissHomeToast()
        val laterAccountId = accountStore.bindingFor(TabSlot.LATER) ?: return
        val laterAccount = accountStore.accountFor(laterAccountId) ?: return
        if (!backendRegistry.capabilitiesFor(laterAccount, TabSlot.LATER).supportsArchive) return

        val curState = _uiState.value
        val currentDoc = curState.laterArticles.firstOrNull { it.id == doc.id }
            ?: curState.archiveArticles.firstOrNull { it.id == doc.id }
            ?: return
        val archive = !currentDoc.isArchived
        val now = nowMs()

        if (archive && preferences.lastReadLaterArticleIdFlow.value == currentDoc.id) {
            preferences.setLastReadLaterArticleId(null)
        }

        _uiState.update { cur ->
            val nextLastReadLaterId = preferences.lastReadLaterArticleIdFlow.value
            val rawUpdatedLater = if (archive) {
                cur.laterArticles.filterNot { it.id == currentDoc.id }
            } else {
                val movedDoc = currentDoc.copy(
                    location = DocumentLocations.LATER,
                    sortTimestampMs = maxOf(now, currentDoc.addedAtMs),
                )
                cur.laterArticles.filterNot { it.id == currentDoc.id } + movedDoc
            }
            val nextContinueLater = HomePaginationHelper.resolveContinueReadingLaterArticle(
                laterArticles = rawUpdatedLater,
                lastReadLaterArticleId = nextLastReadLaterId,
            )
            val orderedLater = HomePaginationHelper.orderLaterArticles(rawUpdatedLater, nextContinueLater)
            val updatedArchive = if (archive) {
                val archivedDoc = currentDoc.copy(
                    location = DocumentLocations.ARCHIVE,
                    readingProgress = 1f,
                    isSeen = true,
                    isDownloaded = false,
                    localContentPath = null,
                    lastReadAtMs = now,
                    sortTimestampMs = maxOf(now, currentDoc.addedAtMs),
                )
                (cur.archiveArticles.filterNot { it.id == currentDoc.id } + archivedDoc)
                    .sortedWith(
                        compareByDescending<ReaderDocumentEntity> { it.sortTimestampMs }
                            .thenBy { it.id },
                    )
            } else {
                cur.archiveArticles.filterNot { it.id == currentDoc.id }
            }
            val pageSize = cur.laterArticlesPerPage.coerceAtLeast(MIN_ARTICLES_PER_PAGE)
            cur.copy(
                laterArticles = orderedLater,
                archiveArticles = updatedArchive,
                lastReadLaterArticleId = nextLastReadLaterId,
                continueReadingLaterArticle = nextContinueLater,
                laterPage = HomePaginationHelper.clampPage(cur.laterPage, orderedLater.size, pageSize),
                archivePage = HomePaginationHelper.clampPage(cur.archivePage, updatedArchive.size, pageSize),
            )
        }
        showHomeToast(if (archive) "Archived" else "Moved to Saved")

        val docId = currentDoc.id
        synchronized(laterArchiveJobLock) {
            val previousJob = pendingLaterArchiveJobs[docId]
            val nextJob = (appScope ?: viewModelScope).launch(start = CoroutineStart.LAZY) {
                previousJob?.join()
                if (archive) {
                    syncCoordinator.archiveArticle(docId)
                } else {
                    syncCoordinator.moveArticleToLater(docId)
                }
                refreshStorageStatsIfSettingsOpen()
            }
            pendingLaterArchiveJobs[docId] = nextJob
            nextJob.start()
            nextJob.invokeOnCompletion {
                synchronized(laterArchiveJobLock) {
                    if (pendingLaterArchiveJobs[docId] === nextJob) {
                        pendingLaterArchiveJobs.remove(docId)
                    }
                }
            }
        }
    }

    fun toggleLaterArticleFavorite(doc: ReaderDocumentEntity) {
        if (doc.isBook || doc.isFeed) return
        dismissHomeToast()
        val laterAccountId = accountStore.bindingFor(TabSlot.LATER) ?: return
        val laterAccount = accountStore.accountFor(laterAccountId) ?: return
        if (!backendRegistry.capabilitiesFor(laterAccount, TabSlot.LATER).supportsFavorites) return

        val curState = _uiState.value
        val currentDoc = curState.laterArticles.firstOrNull { it.id == doc.id }
            ?: curState.archiveArticles.firstOrNull { it.id == doc.id }
            ?: return
        val nextFavorite = favoriteMutationQueue.enqueueToggle(currentDoc) { docId, latestDoc ->
            _uiState.update { cur ->
                val updatedActive = cur.activeDoc?.let { active ->
                    if (active.id == docId) documentOpenHelper.mergeLoadedActiveDoc(active, latestDoc) else active
                }
                val updatedLater = cur.laterArticles.map { existing ->
                    if (existing.id == docId) {
                        existing.copy(isFavorite = latestDoc.isFavorite, tagsJson = latestDoc.tagsJson)
                    } else {
                        existing
                    }
                }
                val updatedArchive = cur.archiveArticles.map { existing ->
                    if (existing.id == docId) {
                        existing.copy(isFavorite = latestDoc.isFavorite, tagsJson = latestDoc.tagsJson)
                    } else {
                        existing
                    }
                }
                val updatedContinue = if (cur.continueReadingLaterArticle?.id == docId) {
                    cur.continueReadingLaterArticle.copy(
                        isFavorite = latestDoc.isFavorite,
                        tagsJson = latestDoc.tagsJson,
                    )
                } else {
                    cur.continueReadingLaterArticle
                }
                cur.copy(
                    activeDoc = updatedActive,
                    laterArticles = updatedLater,
                    archiveArticles = updatedArchive,
                    continueReadingLaterArticle = updatedContinue,
                )
            }
        }
        _uiState.update { cur ->
            cur.copy(
                laterArticles = cur.laterArticles.map { existing ->
                    if (existing.id == currentDoc.id) existing.copy(isFavorite = nextFavorite) else existing
                },
                archiveArticles = cur.archiveArticles.map { existing ->
                    if (existing.id == currentDoc.id) existing.copy(isFavorite = nextFavorite) else existing
                },
                continueReadingLaterArticle = cur.continueReadingLaterArticle?.let { cont ->
                    if (cont.id == currentDoc.id) cont.copy(isFavorite = nextFavorite) else cont
                },
            )
        }
        showHomeToast(if (nextFavorite) "Favorited" else "Removed from favorites")
    }

    fun closeReaderToHome() =
        documentOpenHelper.closeReaderToHome()

    fun openToc() =
        documentOpenHelper.openToc()

    fun setTocPage(page: Int) =
        documentOpenHelper.setTocPage(page)

    fun setTocTotalPages(totalPages: Int) =
        documentOpenHelper.setTocTotalPages(totalPages)

    fun jumpToTocEntry(entry: TocEntry) =
        documentOpenHelper.jumpToTocEntry(entry)

    fun openSettings() {
        dismissHomeToast()
        refreshStorageStats()
        _uiState.update { it.copy(route = AppRoute.Settings) }
    }

    fun openAppearanceSettings() {
        _uiState.update { it.copy(route = AppRoute.AppearanceSettings) }
    }

    fun openUiFontPicker() {
        _uiState.update { it.copy(route = AppRoute.UiFontPicker) }
    }

    fun openDevSettings() {
        refreshStorageStats()
        _uiState.update { it.copy(route = AppRoute.DevSettings) }
    }

    fun openXRayConfig() {
        dismissHomeToast()
        xrayController.openXRayConfig()
    }

    fun updateXRayConfigDraftKey(key: String) =
        xrayController.updateConfigDraftKey(key)

    fun saveXRayApiKey() =
        xrayController.saveApiKey()

    fun clearXRayApiKey() =
        xrayController.clearApiKey()

    fun testXRayApiKey() =
        xrayController.testApiKey()

    fun selectXRayModelPreset(preset: XRayModelPresetKind) =
        xrayController.selectModelPreset(preset)

    fun selectXRayModelId(modelId: String): Boolean =
        xrayController.selectModelId(modelId)

    fun selectXRayThinkingLevel(level: XRayThinkingLevel) =
        xrayController.selectThinkingLevel(level)

    fun loadXRayAvailableModels(forceRefresh: Boolean = false) =
        xrayController.loadAvailableModels(forceRefresh)

    fun setXRayAutoIndexOnWifi(enabled: Boolean) =
        xrayController.setAutoIndexOnWifi(enabled)

    fun clearAllXRayData() =
        xrayController.clearAllXRayData()

    fun openXRay() {
        val docId = _uiState.value.activeDoc?.id ?: return
        xrayController.openXRay(docId)
    }

    fun openXRay(docId: String) =
        xrayController.openXRay(docId)

    fun selectXRayTab(tab: XRayTab) =
        xrayController.selectXRayTab(tab)

    fun stepXRayRecentBlock(delta: Int) =
        xrayController.stepRecentBlock(delta)

    fun setXRayRecapPage(page: Int) =
        xrayController.setRecapPage(page)

    fun setXRayRecapTotalPages(totalPages: Int) =
        xrayController.setRecapTotalPages(totalPages)

    fun setXRayEntitySearchQuery(query: String) =
        xrayController.setEntitySearchQuery(query)

    fun setXRayIndexPage(page: Int) =
        xrayController.setIndexPage(page)

    fun setXRayIndexTotalPages(totalPages: Int) =
        xrayController.setIndexTotalPages(totalPages)

    fun openXRayEntityCard(card: XRayEntityCard) =
        xrayController.openEntityCard(card)

    fun dismissXRayEntityCard() =
        xrayController.dismissEntityCard()

    fun prepareOrResumeXRay(docId: String, allowCellular: Boolean? = null) =
        xrayController.prepareOrResumeXRay(docId, allowCellular)

    fun indexFullBookXRay(docId: String, allowCellular: Boolean? = null) =
        xrayController.indexFullBook(docId, allowCellular)

    fun confirmXRayCellular(docId: String, allowCellular: Boolean) =
        xrayController.confirmCellular(docId, allowCellular)

    fun dismissXRayCellularConfirm() =
        xrayController.dismissCellularConfirm()

    fun pauseXRayIndexing(docId: String) =
        xrayController.pauseXRayIndexing(docId)

    fun clearBookXRay(docId: String) =
        xrayController.clearBookXRay(docId)

    fun refineXRayCurrentChapterRecap() =
        xrayController.refineCurrentChapterRecap()

    fun onBookWordLongPressed(hit: PageWordHit) =
        xrayController.onBookWordLongPressed(hit)

    fun explainWordOnline() =
        xrayController.explainWordOnline()

    fun dismissWordLookupSheet() =
        xrayController.dismissWordLookupSheet()

    fun navigateBack() {
        val state = _uiState.value
        when (val r = state.route) {
            AppRoute.Home -> when {
                state.xrayState.cellularConfirmDocId != null -> xrayController.dismissCellularConfirm()
                state.selectedBookForDetails != null -> closeBookDetails()
                state.showBooksSortSheet -> setBooksSortSheetVisible(false)
                state.selectedTab == HomeTab.BOOKS && state.openedSeriesKey != null -> closeSeriesStack()
                else -> Unit
            }
            AppRoute.Settings -> _uiState.update { it.copy(route = AppRoute.Home) }
            is AppRoute.XRayConfig -> {
                xrayController.navigateBackFromXRayConfig()
                if (_uiState.value.route.isDocumentSessionRoute()) {
                    sessionController.ensureBookSessionActive(_uiState.value)
                    sessionController.notifyReaderVisibilityChanged(_uiState.value)
                }
            }
            AppRoute.Accounts -> accountController.navigateBackFromAccounts()
            is AppRoute.ConnectSource -> accountController.navigateBackFromConnectSource(r.returnToAccounts)
            AppRoute.AppearanceSettings -> _uiState.update { it.copy(route = AppRoute.Settings) }
            AppRoute.UiFontPicker -> _uiState.update { it.copy(route = AppRoute.Settings) }
            AppRoute.DevSettings -> _uiState.update { it.copy(route = AppRoute.Settings) }
            is AppRoute.Toc -> {
                _uiState.update {
                    it.copy(
                        route = AppRoute.Reader(r.docId),
                        showOverlay = false,
                        showFormattingSheet = false,
                    )
                }
                sessionController.ensureBookSessionActive(_uiState.value)
                sessionController.notifyReaderVisibilityChanged(_uiState.value)
            }
            is AppRoute.XRay -> when {
                state.xrayState.cellularConfirmDocId != null -> xrayController.dismissCellularConfirm()
                state.xrayState.selectedEntityCard != null -> xrayController.dismissEntityCard()
                else -> {
                    _uiState.update {
                        it.copy(
                            route = AppRoute.Reader(r.docId),
                            showOverlay = false,
                            showFormattingSheet = false,
                        )
                    }
                    sessionController.ensureBookSessionActive(_uiState.value)
                    sessionController.notifyReaderVisibilityChanged(_uiState.value)
                }
            }
            is AppRoute.Reader -> {
                when {
                    state.activeImageAlt != null -> dismissImageAlt()
                    state.activeFootnoteId != null -> dismissFootnote()
                    state.selectedLinkUrl != null -> dismissLinkActionSheet()
                    state.activeTableBlockIndex != null -> dismissTableViewer()
                    state.wordLookupSheet != null -> dismissWordLookupSheet()
                    state.confirmAction != ConfirmAction.NONE -> cancelConfirmAction()
                    state.showFormattingSheet -> _uiState.update { it.copy(showFormattingSheet = false) }
                    state.footnoteReturnAnchor != null -> returnFromFootnoteJump()
                    else -> closeReaderToHome()
                }
            }
        }
    }

    fun onVolumeUpPressed(): Boolean {
        val state = _uiState.value
        return when (state.route) {
            AppRoute.Home -> when {
                (state.selectedTab == HomeTab.BOOKS && (state.selectedBookForDetails != null || state.showBooksSortSheet)) ||
                    state.xrayState.cellularConfirmDocId != null -> true
                !state.isTabConfigured(state.selectedTab.toTabSlot()) -> false
                else -> {
                    stepActiveHomePage(-1)
                    true
                }
            }
            is AppRoute.Reader -> {
                when {
                    state.activeImageAlt != null -> dismissImageAlt()
                    state.activeFootnoteId != null -> {
                        if (state.activeFootnoteTotalPages > 1) {
                            setActiveFootnotePage(state.activeFootnotePage - 1)
                        } else {
                            dismissFootnote()
                        }
                    }
                    state.selectedLinkUrl != null -> dismissLinkActionSheet()
                    state.wordLookupSheet != null -> dismissWordLookupSheet()
                    state.activeTableBlockIndex != null -> {
                        when {
                            state.activeTableRowPage > 0 ->
                                setActiveTableRowPage(state.activeTableRowPage - 1)
                            state.activeTableColPage > 0 ->
                                setActiveTableColPage(state.activeTableColPage - 1)
                        }
                    }
                    state.showFormattingSheet || state.confirmAction != ConfirmAction.NONE -> Unit
                    else -> prevReaderPage()
                }
                true
            }
            is AppRoute.Toc -> {
                if (state.nonEInkMode) {
                    false
                } else {
                    setTocPage(state.tocPage - 1)
                    true
                }
            }
            is AppRoute.XRay -> {
                if (state.nonEInkMode) {
                    false
                } else if (state.xrayState.selectedEntityCard != null ||
                    state.xrayState.cellularConfirmDocId != null
                ) {
                    true
                } else {
                    when (state.xrayState.activeTab) {
                        XRayTab.CHAPTERS,
                        XRayTab.RECAP,
                        -> setXRayRecapPage(state.xrayState.recapPage - 1)
                        XRayTab.INDEX -> setXRayIndexPage(state.xrayState.indexPage - 1)
                    }
                    true
                }
            }
            else -> false
        }
    }

    fun onVolumeDownPressed(): Boolean {
        val state = _uiState.value
        return when (state.route) {
            AppRoute.Home -> when {
                (state.selectedTab == HomeTab.BOOKS && (state.selectedBookForDetails != null || state.showBooksSortSheet)) ||
                    state.xrayState.cellularConfirmDocId != null -> true
                !state.isTabConfigured(state.selectedTab.toTabSlot()) -> false
                else -> {
                    stepActiveHomePage(+1)
                    true
                }
            }
            is AppRoute.Reader -> {
                when {
                    state.activeImageAlt != null -> dismissImageAlt()
                    state.activeFootnoteId != null -> {
                        if (state.activeFootnoteTotalPages > 1) {
                            setActiveFootnotePage(state.activeFootnotePage + 1)
                        } else {
                            dismissFootnote()
                        }
                    }
                    state.selectedLinkUrl != null -> dismissLinkActionSheet()
                    state.wordLookupSheet != null -> dismissWordLookupSheet()
                    state.activeTableBlockIndex != null -> {
                        when {
                            state.activeTableRowPage + 1 < state.activeTableTotalRowPages ->
                                setActiveTableRowPage(state.activeTableRowPage + 1)
                            state.activeTableColPage + 1 < state.activeTableTotalColPages -> {
                                setActiveTableRowPage(0)
                                setActiveTableColPage(state.activeTableColPage + 1)
                            }
                        }
                    }
                    state.showFormattingSheet || state.confirmAction != ConfirmAction.NONE -> Unit
                    else -> nextReaderPage()
                }
                true
            }
            is AppRoute.Toc -> {
                if (state.nonEInkMode) {
                    false
                } else {
                    setTocPage(state.tocPage + 1)
                    true
                }
            }
            is AppRoute.XRay -> {
                if (state.nonEInkMode) {
                    false
                } else if (state.xrayState.selectedEntityCard != null ||
                    state.xrayState.cellularConfirmDocId != null
                ) {
                    true
                } else {
                    when (state.xrayState.activeTab) {
                        XRayTab.CHAPTERS,
                        XRayTab.RECAP,
                        -> setXRayRecapPage(state.xrayState.recapPage + 1)
                        XRayTab.INDEX -> setXRayIndexPage(state.xrayState.indexPage + 1)
                    }
                    true
                }
            }
            else -> false
        }
    }

    fun onScreenInteractiveChanged(interactive: Boolean) {
        _uiState.update { it.copy(isScreenInteractive = interactive) }
        sessionController.onScreenInteractiveChanged(interactive) { _uiState.value }
        if (!interactive) {
            if (wifiReconnectJob?.isActive == true) {
                hasPendingWifiReconnectBackfill = true
            }
            wifiReconnectJob?.cancel()
            wifiReconnectJob = null
        } else if (isForegroundActive && hasPendingWifiReconnectBackfill) {
            val net = networkMonitor?.networkStateFlow?.value
            if (net != null &&
                net.isConnected &&
                net.isUnmeteredWifi &&
                accountStore.hasAnyConfiguredTab()
            ) {
                hasPendingWifiReconnectBackfill = false
                if (!syncCoordinator.isSyncingFlow.value) {
                    syncCoordinator.onWifiReconnected()
                }
            }
        }
    }

    fun onForegroundStart() {
        isForegroundActive = true
        sessionController.onForegroundStart(_uiState.value)
        val firedSync = syncIfCooldownElapsed(flushOutboxWhenSkipped = true)
        if (hasPendingWifiReconnectBackfill && _uiState.value.isScreenInteractive) {
            val net = networkMonitor?.networkStateFlow?.value
            if (firedSync) {
                hasPendingWifiReconnectBackfill = false
            } else if (net != null &&
                net.isConnected &&
                net.isUnmeteredWifi &&
                accountStore.hasAnyConfiguredTab()
            ) {
                hasPendingWifiReconnectBackfill = false
                if (!syncCoordinator.isSyncingFlow.value) {
                    syncCoordinator.onWifiReconnected()
                }
            } else if (net == null || !net.isConnected || !net.isUnmeteredWifi) {
                hasPendingWifiReconnectBackfill = false
            }
        }
    }

    private fun syncIfCooldownElapsed(flushOutboxWhenSkipped: Boolean): Boolean {
        if (!accountStore.hasAnyConfiguredTab()) return false
        val online = networkMonitor?.isOnline ?: syncCoordinator.isOnline
        if (!online) {
            hasPendingDeferredSync = true
            return false
        }
        if (syncCoordinator.isSyncingFlow.value) return false
        val now = nowMs()
        if (hasPendingDeferredSync ||
            lastForegroundSyncAttemptMs == 0L ||
            now - lastForegroundSyncAttemptMs >= FOREGROUND_SYNC_COOLDOWN_MS
        ) {
            syncNow(
                forceFull = false,
                reconcileBooksCatalog = _uiState.value.selectedTab == HomeTab.BOOKS,
            )
            return true
        } else if (flushOutboxWhenSkipped) {
            viewModelScope.launch {
                syncCoordinator.flushOutbox()
            }
        }
        return false
    }

    fun onBackgroundStop() {
        isForegroundActive = false
        reconnectSyncJob?.cancel()
        reconnectSyncJob = null
        if (wifiReconnectJob?.isActive == true) {
            hasPendingWifiReconnectBackfill = true
        }
        wifiReconnectJob?.cancel()
        wifiReconnectJob = null
        val flushedBySession = sessionController.onBackgroundStop(_uiState.value)
        feedSeenController.cancelFlushTimerAndFlushPendingIfNeeded(alreadyFlushingOutbox = flushedBySession)
    }

    fun setNightModeSetting(setting: NightModeSetting) = preferences.setNightModeSetting(setting)
    fun setDarkAppIcon(darkIcon: Boolean) = preferences.setDarkAppIcon(darkIcon)
    fun setLauncherIconStyle(style: LauncherIconStyle) = preferences.setLauncherIconStyle(style)
    fun setLightColorTheme(theme: LightColorTheme) = preferences.setLightColorTheme(theme)
    fun setDarkColorTheme(theme: DarkColorTheme) = preferences.setDarkColorTheme(theme)
    fun setUiFontSelection(selection: EInkFontSelection) = preferences.setUiFontSelection(selection)
    fun setUiFontScalePercent(percent: Int) = preferences.setUiFontScalePercent(percent)
    fun setReadingFontSelection(selection: EInkFontSelection) =
        appearanceCoordinator.setReadingFontSelection(_uiState.value, selection)
    fun setReadingFontSelection(tabKey: HomeTabKey, selection: EInkFontSelection) =
        appearanceCoordinator.setReadingFontSelection(tabKey, selection)
    fun selectCustomFontFolder(treeUri: Uri) =
        appearanceCoordinator.selectCustomFontFolder(viewModelScope, treeUri)
    fun rescanCustomFontFolder() =
        appearanceCoordinator.rescanCustomFontFolder(viewModelScope)
    fun clearCustomFontFolder() =
        appearanceCoordinator.clearCustomFontFolder(viewModelScope)
    fun setWifiOnlyDownloads(wifiOnly: Boolean) = preferences.setWifiOnlyDownloads(wifiOnly)
    fun setPostSessionsToFeed(postToFeed: Boolean) = preferences.setPostSessionsToFeed(postToFeed)
    fun setFontFamily(family: ReaderFontFamily) = preferences.setFontFamily(family)
    fun setFontSizeSp(sizeSp: Int) = preferences.setFontSizeSp(_uiState.value.activeConfigBucket, sizeSp)
    fun setLineHeightMultiplier(multiplier: Float) =
        preferences.setLineHeightMultiplier(_uiState.value.activeConfigBucket, multiplier)
    fun setHorizontalMarginDp(marginDp: Int) =
        preferences.setHorizontalMarginDp(_uiState.value.activeConfigBucket, marginDp)
    fun setVerticalMarginDp(marginDp: Int) =
        preferences.setVerticalMarginDp(_uiState.value.activeConfigBucket, marginDp)
    fun setJustified(justified: Boolean) = preferences.setJustified(_uiState.value.activeConfigBucket, justified)
    fun setDualPane(enabled: Boolean) = preferences.setDualPane(_uiState.value.activeConfigBucket, enabled)
    fun setActiveBookPublisherStyles(options: PublisherStyleOptions) {
        val doc = _uiState.value.activeDoc?.takeIf { it.isBook } ?: return
        preferences.setBookPublisherStyles(doc.id, options)
    }

    fun resetActiveBookPublisherStyles() {
        val doc = _uiState.value.activeDoc?.takeIf { it.isBook } ?: return
        preferences.clearBookPublisherStyles(doc.id)
    }
    fun setKompaktPreviewMode(mode: KompaktPreviewMode) = preferences.setKompaktPreviewMode(mode)
    fun setCutoutOverlayMode(mode: CutoutOverlayMode) = preferences.setCutoutOverlayMode(mode)
    fun setMuditaKompaktMode(enabled: Boolean) = preferences.setMuditaKompaktMode(enabled)
    fun setMuditaDisplayMode(mode: MuditaDisplayMode) = preferences.setMuditaDisplayMode(mode)
    fun setActiveReaderMuditaDisplayMode(mode: MuditaDisplayMode) =
        appearanceCoordinator.setReaderMuditaDisplayMode(_uiState.value, mode)
    fun setReaderMuditaDisplayMode(tabKey: HomeTabKey, mode: MuditaDisplayMode) =
        appearanceCoordinator.setReaderMuditaDisplayMode(tabKey, mode)

    fun setNonEInkMode(enabled: Boolean) {
        if (appearanceCoordinator.setNonEInkMode(enabled)) {
            _uiState.update { cur ->
                cur.clearReaderOverlays(
                    showOverlay = cur.showOverlay,
                    showFormattingSheet = cur.showFormattingSheet,
                    confirmAction = cur.confirmAction,
                    clearSelectedLink = enabled,
                ).copy(nonEInkMode = enabled)
            }
            sessionController.notifyReaderVisibilityChanged(_uiState.value)
            documentOpenHelper.repaginateLastViewportIfOpen()
            documentOpenHelper.reloadActiveDocumentImagesIfOpen()
            syncCoordinator.onColorModeChanged()
        }
    }

    fun refreshStorageStats() {
        viewModelScope.launch {
            val stats = downloadManager.computeStorageStats()
            _uiState.update { it.copy(storageStats = stats) }
        }
    }

    private fun refreshStorageStatsIfSettingsOpen() {
        val currentRoute = _uiState.value.route
        if (currentRoute == AppRoute.Settings || currentRoute == AppRoute.DevSettings) {
            refreshStorageStats()
        }
    }

    fun clearUnpinnedCache() {
        viewModelScope.launch {
            syncCoordinator.clearUnpinnedCache()
            refreshStorageStats()
        }
    }

    private fun ReaderUiState.withResolvedReaderModes(
        footerModes: Map<HomeTabKey, ReaderFooterMetricMode> = preferences.footerMetricModesFlow.value,
        paginationModes: Map<HomeTabKey, Boolean> = preferences.readerPaginationEnabledFlow.value,
        readingRates: Map<HomeTabKey, Float> = preferences.readingCharsPerMinuteByTabFlow.value,
        readingFonts: Map<HomeTabKey, EInkFontSelection> = preferences.readingFontSelectionsFlow.value,
        customFontGeneration: Long = this.customFontGeneration,
        userFonts: List<EInkFontFamily> = this.userFonts,
    ): ReaderUiState = appearanceCoordinator.applyResolvedReaderModes(
        state = this,
        footerModes = footerModes,
        paginationModes = paginationModes,
        readingRates = readingRates,
        readingFonts = readingFonts,
        customFontGeneration = customFontGeneration,
        userFonts = userFonts,
    )

    fun peekCachedCoverBitmap(docId: String): Bitmap? =
        artworkRepository.peekCachedBitmapOrNull(docId)

    fun peekCachedFavicon(doc: ReaderDocumentEntity): FaviconBitmap? =
        faviconCacheRepository?.peekCachedBitmap(doc)

    suspend fun loadFaviconBitmap(doc: ReaderDocumentEntity): FaviconBitmap? =
        faviconCacheRepository?.getOrLoadFavicon(doc)

    suspend fun loadFaviconsForPage(docs: List<ReaderDocumentEntity>): Map<String, FaviconBitmap?> =
        faviconCacheRepository?.loadFaviconsForPage(docs) ?: emptyMap()

    fun peekLocalFileBitmap(filePath: String): Bitmap? =
        artworkRepository.peekLocalFileBitmap(filePath)

    suspend fun loadCoverBitmap(doc: ReaderDocumentEntity): Bitmap? =
        artworkRepository.getCoverBitmap(
            cacheKey = doc.id,
            remoteUrl = doc.coverUrl,
            localCoverPath = doc.localCoverPath,
        )

    suspend fun loadInlineImageBitmap(localPath: String): Bitmap? =
        artworkRepository.decodeLocalFileBitmap(localPath)

    suspend fun loadAnimatedMediaFile(
        src: String,
        localPath: String?,
        fallbackAnimatedUrl: String? = null,
    ): File? = downloadManager.getOrFetchAnimatedMediaFile(
        src = src,
        localPath = localPath,
        fallbackAnimatedUrl = fallbackAnimatedUrl,
        doc = _uiState.value.activeDoc,
    )

    override fun onCleared() {
        sessionController.onCleared(_uiState.value)
        super.onCleared()
    }

    private fun isOnlyProgressTimestampChange(
        a: ReaderDocumentEntity,
        b: ReaderDocumentEntity,
    ): Boolean = a == b.copy(
        readingProgress = a.readingProgress,
        lastReadAtMs = a.lastReadAtMs,
        sortTimestampMs = a.sortTimestampMs,
    )

    fun getHomeScrollPosition(slice: HomeSlice): HomeScrollPosition =
        homeScrollPositions[slice] ?: HomeScrollPosition.ZERO

    fun getHomeScrollGeneration(slice: HomeSlice): Int =
        homeScrollGenerations[slice] ?: 0

    fun saveHomeScrollPosition(
        slice: HomeSlice,
        firstVisibleItemIndex: Int,
        firstVisibleItemScrollOffset: Int,
        generation: Int,
    ) {
        val currentGen = homeScrollGenerations[slice] ?: 0
        if (generation != currentGen) return
        homeScrollPositions[slice] = HomeScrollPosition(
            firstVisibleItemIndex = firstVisibleItemIndex.coerceAtLeast(0),
            firstVisibleItemScrollOffset = firstVisibleItemScrollOffset.coerceAtLeast(0),
        )
    }

    private fun resetHomeScrollPosition(slice: HomeSlice): Int {
        homeScrollPositions.remove(slice)
        val nextGen = (homeScrollGenerations[slice] ?: 0) + 1
        homeScrollGenerations[slice] = nextGen
        return nextGen
    }

    private fun resetSeriesScrollIfOpen(openedSeriesKey: String?, fallbackGen: Int): Int =
        if (openedSeriesKey != null) resetHomeScrollPosition(HomeSlice.BOOKS_SERIES) else fallbackGen

    private fun zeroScrollOffsetKeepingIndex(slice: HomeSlice): Int? {
        val existing = homeScrollPositions[slice] ?: return null
        homeScrollPositions[slice] = existing.copy(firstVisibleItemScrollOffset = 0)
        val nextGen = (homeScrollGenerations[slice] ?: 0) + 1
        homeScrollGenerations[slice] = nextGen
        return nextGen
    }

    private fun clearFeedSessionSeenAndFlush(flushOutbox: Boolean = true) {
        feedSeenController.clearSessionSeenAndFlush(flushOutbox = flushOutbox) {
            val nextGen = resetHomeScrollPosition(HomeSlice.FEED_UNSEEN)
            _uiState.update {
                it.copy(
                    feedUnseenPage = 0,
                    sessionSeenIds = emptySet(),
                    feedUnseenScrollResetGeneration = nextGen,
                )
            }
        }
    }

    class Factory(
        private val container: AppContainer,
    ) : ViewModelProvider.Factory {
        @Suppress("UNCHECKED_CAST")
        override fun <T : ViewModel> create(modelClass: Class<T>): T {
            return ReaderViewModel(
                accountStore = container.accountStore,
                backendRegistry = container.backendRegistry,
                outboxDao = container.outboxDao,
                preferences = container.appPreferences,
                documentDao = container.documentDao,
                syncCoordinator = container.syncCoordinator,
                downloadManager = container.contentDownloadManager,
                artworkRepository = container.artworkRepository,
                sessionTracker = container.sessionTracker,
                pageLayoutEngine = container.pageLayoutEngine,
                appScope = container.appScope,
                readingPaceTracker = container.readingPaceTracker,
                customFontStore = container.customFontStore,
                isCoreReadyFlow = container.isCoreReadyFlow,
                networkMonitor = container.networkMonitor,
                faviconCacheRepository = container.faviconCacheRepository,
                xrayCredentialStoreProvider = { container.xrayCredentialStore },
                xrayIndexRepositoryProvider = { container.xrayIndexRepository },
            ) as T
        }

        companion object {
            fun fromContainer(container: AppContainer): Factory = Factory(container)
        }
    }

    companion object {
        const val ARTICLES_PER_PAGE = HomePaginationHelper.ARTICLES_PER_PAGE
        const val MIN_ARTICLES_PER_PAGE = HomePaginationHelper.MIN_ARTICLES_PER_PAGE
        const val BOOKS_PER_PAGE = HomePaginationHelper.BOOKS_PER_PAGE
        const val BOOKS_LIST_PER_PAGE = HomePaginationHelper.BOOKS_LIST_PER_PAGE
        internal const val PROGRESS_PERSIST_DEBOUNCE_MS =
            ReaderSessionController.DEFAULT_PROGRESS_PERSIST_DEBOUNCE_MS
        private const val FEED_SEEN_FLUSH_DEBOUNCE_MS =
            FeedSeenController.DEFAULT_FLUSH_DEBOUNCE_MS
        private const val FOREGROUND_SYNC_COOLDOWN_MS = 5 * 60_000L
        internal const val RECONNECT_SYNC_DEBOUNCE_MS = 1_500L
        private const val HOME_TOAST_DURATION_MS = 1_800L
        private const val READER_TOAST_DURATION_MS = 2_500L
        internal const val UNCONFIGURED_LATER_TOAST =
            "Connect a Saved source in the Saved tab to save articles."

        fun homePageCount(itemCount: Int, pageSize: Int): Int =
            HomePaginationHelper.homePageCount(itemCount, pageSize)
    }
}
