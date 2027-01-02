package com.epod.reader.ui

import android.graphics.Bitmap
import android.net.Uri
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import com.epod.eink.artwork.MonochromeLuminanceConverter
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
import com.epod.reader.backends.model.RemoteProgressState
import com.epod.reader.backends.model.TabSlot
import com.epod.reader.data.xray.AndroidXRayCredentialStore
import com.epod.reader.data.prefs.AppPreferences
import com.epod.reader.data.db.BookLibraryItem
import com.epod.reader.data.db.BookLibraryOrganizer
import com.epod.reader.data.db.BookShelfFilter
import com.epod.reader.data.db.BookSortOption
import com.epod.reader.data.db.BookStatus
import com.epod.reader.data.db.BookViewMode
import com.epod.reader.data.content.ContentDownloadManager
import com.epod.reader.data.db.DocumentLocations
import com.epod.reader.data.favicon.FaviconBitmap
import com.epod.reader.data.favicon.FaviconCacheRepository
import com.epod.reader.data.db.FeedDestination
import com.epod.reader.data.db.FeedDirectoryDao
import com.epod.reader.data.db.FeedDirectoryOrganizer
import com.epod.reader.data.db.FeedFolderEntity
import com.epod.reader.data.db.FeedFolderMembershipEntity
import com.epod.reader.data.db.FeedSortOrder
import com.epod.reader.data.db.FeedSubscriptionEntity
import com.epod.reader.data.prefs.HomeTabKey
import com.epod.reader.data.content.MonochromeArtworkRepository
import com.epod.reader.data.db.OutboxDao
import com.epod.reader.data.db.ReaderDocumentDao
import com.epod.reader.data.db.ReaderDocumentEntity
import com.epod.reader.data.prefs.ReadingPaceTracker
import com.epod.reader.data.prefs.ReadingSessionTracker
import com.epod.reader.data.content.StorageStats
import com.epod.reader.data.sync.SyncCoordinator
import com.epod.reader.data.sync.SyncProgress
import com.epod.reader.data.sync.TabSyncStatus
import com.epod.reader.data.content.ViewerHighResImage
import com.epod.reader.data.xray.XRayIndexRepository
import com.epod.reader.data.xray.XRayModelPresetKind
import com.epod.reader.data.xray.XRayThinkingLevel
import com.epod.reader.engine.model.DisplayConfigBucket
import com.epod.reader.engine.model.DisplayCutoutInsets
import com.epod.reader.engine.model.DocBlock
import com.epod.reader.engine.model.ImageAltText
import com.epod.reader.engine.layout.PageLayoutEngine
import com.epod.reader.engine.xray.PageWordHit
import com.epod.reader.engine.model.PaginatedDocument
import com.epod.reader.engine.model.ParsedDocument
import com.epod.reader.engine.model.PublisherStyleOptions
import com.epod.reader.engine.model.ReaderFontFamily
import com.epod.reader.engine.model.ReaderFooterMetricMode
import com.epod.reader.engine.model.ReaderFormatting
import com.epod.reader.engine.model.TocEntry
import com.epod.reader.engine.xray.XRayEntityCard
import java.io.File
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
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
    private val feedDirectoryDao: FeedDirectoryDao? = null,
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
            onBookVisibilityChanged = {
                sessionController.notifyReaderVisibilityChanged(_uiState.value)
                documentOpenHelper.consumePendingRemoteBookProgressIfReady()
            },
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
    private val initialNetworkState = networkMonitor?.networkStateFlow?.value
    private val initialNetworkOnline = initialNetworkState?.isConnected ?: syncCoordinator.isOnline
    private val initialUnmeteredWifi = if (initialNetworkState != null) {
        initialNetworkState.isConnected && initialNetworkState.isUnmeteredWifi
    } else {
        syncCoordinator.isOnline
    }
    private val _uiState = MutableStateFlow(
        applyAccountSnapshotToState(
            state = ReaderUiState(
                route = AppRoute.Home,
                tabStatusBySlot = syncCoordinator.tabStatusFlow.value,
                selectedTab = initialTab,
                feedFilter = if (preferences.feedShowReadFlow.value) FeedFilter.SEEN else FeedFilter.UNSEEN,
                feedDestination = preferences.feedDestinationFlow.value,
                feedSortOrder = preferences.feedSortOrderFlow.value,
                feedAutoMarkRead = preferences.feedAutoMarkReadFlow.value,
                feedHideReadFeeds = preferences.feedHideReadFeedsFlow.value,
                feedExpandedFolderIds = preferences.feedExpandedFolderIdsFlow.value,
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
            isNetworkOnline = initialNetworkOnline,
            isUnmeteredWifi = initialUnmeteredWifi,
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

    private data class AppliedFeedSnapshotKey(
        val feedDocs: List<ReaderDocumentEntity>,
        val sessionSeenIds: Set<String>,
        val pendingUnseenIds: Set<String>,
        val suppressedIds: Set<String>,
    )

    @Volatile
    private var deferredLibrarySnapshot: LibrarySnapshot? = null
    private var lastAppliedFeedSnapshotKey: AppliedFeedSnapshotKey? = null
    private val homeScrollStore = HomeScrollPositionStore()
    private var homeToastJob: Job? = null
    private var readerToastJob: Job? = null
    private var archiveLoadMoreJob: Deferred<Int>? = null
    private var feedLoadMoreJob: Deferred<Int>? = null
    private var lastForegroundSyncAttemptMs: Long = 0L
    private var isForegroundActive: Boolean = false
    private var wasScreenInteractive: Boolean = true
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
            evictDeletedLaterArticleFromUiState = { homeArticleMutationDelegate.evictDeletedLaterArticleFromUiState(it) },
            refreshStorageStatsIfSettingsOpen = ::refreshStorageStatsIfSettingsOpen,
            cancelActiveBookXRayJobs = { xrayController.cancelActiveBookJobs() },
        )
    }

    private val homeArticleMutationDelegate: HomeArticleMutationDelegate by lazy {
        HomeArticleMutationDelegate(
            scope = viewModelScope,
            appScope = appScope,
            accountStore = accountStore,
            backendRegistry = backendRegistry,
            preferences = preferences,
            documentDao = documentDao,
            syncCoordinator = syncCoordinator,
            feedSeenController = feedSeenController,
            favoriteMutationQueue = favoriteMutationQueue,
            ioDispatcher = ioDispatcher,
            nowMs = nowMs,
            uiState = _uiState,
            mergeLoadedActiveDoc = { active, latest -> documentOpenHelper.mergeLoadedActiveDoc(active, latest) },
            removeLaterArticleFromDeferredSnapshot = { docId ->
                deferredLibrarySnapshot?.let { snap ->
                    deferredLibrarySnapshot = snap.copy(
                        later = snap.later.filterNot { it.id == docId },
                        archive = snap.archive.filterNot { it.id == docId },
                        downloads = snap.downloads - docId,
                    )
                }
            },
            showHomeToast = ::showHomeToast,
            dismissHomeToast = ::dismissHomeToast,
            refreshStorageStatsIfSettingsOpen = ::refreshStorageStatsIfSettingsOpen,
        )
    }

    private val homeFeedDirectoryHelper: HomeFeedDirectoryHelper by lazy {
        HomeFeedDirectoryHelper(
            scope = viewModelScope,
            preferences = preferences,
            syncCoordinator = syncCoordinator,
            feedSeenController = feedSeenController,
            uiState = _uiState,
            resetHomeScrollPosition = homeScrollStore::reset,
            clearFeedSessionSeenAndFlush = ::clearFeedSessionSeenAndFlush,
            showHomeToast = ::showHomeToast,
            isNetworkOnline = { networkMonitor?.isOnline ?: syncCoordinator.isOnline },
        )
    }

    private val hardwareKeyAndBackHandler: ReaderHardwareKeyAndBackHandler by lazy {
        ReaderHardwareKeyAndBackHandler(
            uiState = _uiState,
            xrayController = { xrayController },
            accountController = { accountController },
            sessionController = sessionController,
            documentOpenHelper = { documentOpenHelper },
            homeBooksStateHelper = { homeBooksStateHelper },
            homeFeedDirectoryHelper = { homeFeedDirectoryHelper },
            stepActiveHomePage = ::stepActiveHomePage,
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
            resetHomeScrollPosition = homeScrollStore::reset,
            resetSeriesScrollIfOpen = homeScrollStore::resetSeriesIfOpen,
            zeroScrollOffsetKeepingIndex = homeScrollStore::zeroOffsetKeepingIndex,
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
                    val next = applyAccountSnapshotToState(cur, snapshot)
                    if (cur.feedCapabilities.supportsFeedDirectory != next.feedCapabilities.supportsFeedDirectory) {
                        homeFeedDirectoryHelper.recomputeFeedProjection(next)
                    } else {
                        next
                    }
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
                    val onlineNow = netState.isConnected
                    val wifiNow = netState.isConnected && netState.isUnmeteredWifi
                    _uiState.update { cur ->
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
                    documentOpenHelper.onNetworkReconnected()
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
            documentOpenHelper.withFeedAutoFullTextFlags(next)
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
            if (feedDirectoryDao == null) return@launch
            _uiState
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
                    _uiState.update { cur ->
                        if (cur.route.isDocumentSessionRoute()) return@update cur
                        homeFeedDirectoryHelper.recomputeFeedProjection(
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
                    var observedRemoteBookProgress: RemoteProgressState? = null
                    _uiState.update { cur ->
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
                    observedRemoteBookProgress?.let { remote ->
                        documentOpenHelper.onRemoteBookProgressObserved(latestDoc.id, remote)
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
            homeFeedDirectoryHelper.recomputeFeedProjection(
                state = baseUpdated,
                allFeedDocs = updatedAllFeed,
            )
        } else {
            baseUpdated
        }
        return documentOpenHelper.withFeedAutoFullTextFlags(
            state = withFeedUpdated.withResolvedReaderModes(),
            doc = updatedActiveDoc,
        )
    }

    private fun applyLibrarySnapshot(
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
            baseState.withResolvedReaderModes()
        } else {
            baseState.withOrganizedBooks(effectiveBooks).withResolvedReaderModes()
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
            val projected = homeFeedDirectoryHelper.recomputeFeedProjection(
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
            documentOpenHelper.withFeedAutoFullTextFlags(paginatedClamped, doc = updatedActiveDoc)
        } else {
            paginatedClamped.clearFeedAutoFullTextFlags()
        }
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
                    homeScrollStore.resetSeriesIfOpen(curSnapshot.openedSeriesKey, curSnapshot.seriesBooksScrollResetGeneration)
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
            lastAppliedFeedSnapshotKey = null
            feedLoadMoreJob?.cancel()
            feedLoadMoreJob = null
        } else if (tab == TabSlot.LATER) {
            homeArticleMutationDelegate.cancelLaterArchiveJobs()
            archiveLoadMoreJob?.cancel()
            archiveLoadMoreJob = null
        } else {
            xrayController.onBooksTabDisconnected()
        }
        homeScrollStore.clearForTabDisconnect(tab)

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
                    cur.clearReaderOverlays().clearFeedAutoFullTextFlags().copy(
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
            feedFilter = FeedFilter.UNSEEN,
            feedDestination = FeedDestination.Directory,
            feedDirectoryLoaded = false,
            feedDirectoryPage = 0,
            feedDirectoryScrollResetGeneration = homeScrollStore.getGeneration(HomeSlice.FEED_DIRECTORY),
            feedExpandedFolderIds = emptySet(),
            showFeedSortSheet = false,
            feedMarkReadConfirm = null,
            feedManageSheet = null,
            feedFolders = emptyList(),
            feedSubscriptions = emptyList(),
            feedFolderMemberships = emptyList(),
            feedDirectoryRows = emptyList(),
            allFeedArticles = emptyList(),
            feedUnseenPage = 0,
            feedSeenPage = 0,
            feedUnseenScrollResetGeneration = homeScrollStore.getGeneration(HomeSlice.FEED_UNSEEN),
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
            booksScrollResetGeneration = homeScrollStore.getGeneration(HomeSlice.BOOKS),
            seriesBooksScrollResetGeneration = homeScrollStore.getGeneration(HomeSlice.BOOKS_SERIES),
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
        preferences.setFeedShowRead(filter == FeedFilter.SEEN)
        _uiState.update { it.copy(feedFilter = filter) }
    }

    fun openFeedDestination(destination: FeedDestination, defaultToUnread: Boolean = true) =
        homeFeedDirectoryHelper.openFeedDestination(destination, defaultToUnread)

    fun navigateBackToFeedDirectory() = homeFeedDirectoryHelper.navigateBackToFeedDirectory()

    fun toggleFolderExpanded(folderId: String) = homeFeedDirectoryHelper.toggleFolderExpanded(folderId)

    fun toggleFeedHideReadFeeds() = homeFeedDirectoryHelper.toggleFeedHideReadFeeds()

    fun selectFeedSortOrder(sortOrder: FeedSortOrder) = homeFeedDirectoryHelper.selectFeedSortOrder(sortOrder)

    fun setFeedAutoMarkRead(enabled: Boolean) = homeFeedDirectoryHelper.setFeedAutoMarkRead(enabled)

    fun setShowFeedSortSheet(visible: Boolean) = homeFeedDirectoryHelper.setShowFeedSortSheet(visible)

    fun setFeedDirectoryPage(page: Int) = setHomeSlicePage(HomeSlice.FEED_DIRECTORY, page)

    fun setFeedDirectoryRowsPerPage(rowsPerPage: Int) =
        homeFeedDirectoryHelper.setFeedDirectoryRowsPerPage(rowsPerPage)

    fun requestMarkDirectoryScopeRead(target: FeedMarkReadConfirmTarget) =
        homeFeedDirectoryHelper.requestMarkDirectoryScopeRead(target)

    fun dismissMarkDirectoryScopeRead() = homeFeedDirectoryHelper.dismissMarkDirectoryScopeRead()

    fun confirmMarkDirectoryScopeRead() = homeFeedDirectoryHelper.confirmMarkDirectoryScopeRead()

    fun openAddFeedOrFolderEntry() = homeFeedDirectoryHelper.openAddFeedOrFolderEntry()

    fun openAddFeedSheet() = homeFeedDirectoryHelper.openAddFeedSheet()

    fun openCreateFolderSheet() = homeFeedDirectoryHelper.openCreateFolderSheet()

    fun openEditFeedSheet(feed: FeedSubscriptionEntity) = homeFeedDirectoryHelper.openEditFeedSheet(feed)

    fun openEditFolderSheet(folder: FeedFolderEntity, feedCount: Int) =
        homeFeedDirectoryHelper.openEditFolderSheet(folder, feedCount)

    fun dismissManageSheet() = homeFeedDirectoryHelper.dismissManageSheet()

    fun updateManageSheet(transform: (FeedManageSheetState) -> FeedManageSheetState) =
        homeFeedDirectoryHelper.updateManageSheet(transform)

    fun submitAddFeed(overrideUrl: String? = null) = homeFeedDirectoryHelper.submitAddFeed(overrideUrl)

    fun submitCreateFolder() = homeFeedDirectoryHelper.submitCreateFolder()

    fun submitEditFeed() = homeFeedDirectoryHelper.submitEditFeed()

    fun submitUnsubscribeFeed() = homeFeedDirectoryHelper.submitUnsubscribeFeed()

    fun submitRenameFolder() = homeFeedDirectoryHelper.submitRenameFolder()

    fun submitDeleteFolder() = homeFeedDirectoryHelper.submitDeleteFolder()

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
            markSeenOnFlip = state.feedAutoMarkRead,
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
        if (!state.feedAutoMarkRead || state.feedUnseenArticles.isEmpty()) return
        clearFeedUnseenAndMarkIds(HomePaginationHelper.finalFeedUnseenPageIds(state))
    }

    fun markFeedArticlesSeenOnScroll(docIds: List<String>) {
        val state = _uiState.value
        if (!state.feedAutoMarkRead) return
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
                val nextGen = homeScrollStore.reset(HomeSlice.FEED_UNSEEN)
                _uiState.update { cur ->
                    val updatedDirectoryRows = if (cur.feedCapabilities.supportsFeedDirectory) {
                        val suppressed = feedSeenController.suppressedFeedUnseenIds
                        val pendingUnseen = feedSeenController.pendingUnseenIdsFlow.value
                        val effectiveDocs = if (suppressed.isEmpty() && pendingUnseen.isEmpty()) {
                            cur.allFeedArticles
                        } else {
                            cur.allFeedArticles.map { doc ->
                                when {
                                    doc.id in pendingUnseen && doc.isSeen -> doc.copy(isSeen = false)
                                    doc.id in suppressed && !doc.isSeen -> doc.copy(isSeen = true)
                                    else -> doc
                                }
                            }
                        }
                        FeedDirectoryOrganizer.buildRows(
                            folders = cur.feedFolders,
                            subscriptions = cur.feedSubscriptions,
                            memberships = cur.feedFolderMemberships,
                            feedDocs = effectiveDocs,
                            sessionSeenIds = emptySet(),
                            expandedFolderIds = cur.feedExpandedFolderIds,
                            hideReadFeeds = cur.feedHideReadFeeds,
                        )
                    } else {
                        cur.feedDirectoryRows
                    }
                    cur.copy(
                        feedUnseenArticles = remainingUnseen,
                        feedUnseenPage = 0,
                        sessionSeenIds = emptySet(),
                        feedUnseenScrollResetGeneration = nextGen,
                        feedDirectoryRows = updatedDirectoryRows,
                    )
                }
            },
            onRollback = { prevFeedUnseen, prevFeedUnseenPage, restoredSessionSeen, optimisticRemaining ->
                _uiState.update { cur ->
                    val base = if (cur.feedUnseenArticles.isEmpty() || cur.feedUnseenArticles == optimisticRemaining) {
                        cur.copy(
                            feedUnseenArticles = prevFeedUnseen,
                            feedUnseenPage = prevFeedUnseenPage,
                            sessionSeenIds = restoredSessionSeen,
                        )
                    } else {
                        cur.copy(sessionSeenIds = restoredSessionSeen)
                    }
                    if (base.feedCapabilities.supportsFeedDirectory) {
                        val suppressed = feedSeenController.suppressedFeedUnseenIds
                        val pendingUnseen = feedSeenController.pendingUnseenIdsFlow.value
                        val effectiveDocs = if (suppressed.isEmpty() && pendingUnseen.isEmpty()) {
                            base.allFeedArticles
                        } else {
                            base.allFeedArticles.map { doc ->
                                when {
                                    doc.id in pendingUnseen && doc.isSeen -> doc.copy(isSeen = false)
                                    doc.id in suppressed && !doc.isSeen -> doc.copy(isSeen = true)
                                    else -> doc
                                }
                            }
                        }
                        base.copy(
                            feedDirectoryRows = FeedDirectoryOrganizer.buildRows(
                                folders = base.feedFolders,
                                subscriptions = base.feedSubscriptions,
                                memberships = base.feedFolderMemberships,
                                feedDocs = effectiveDocs,
                                sessionSeenIds = restoredSessionSeen,
                                expandedFolderIds = base.feedExpandedFolderIds,
                                hideReadFeeds = base.feedHideReadFeeds,
                            ),
                        )
                    } else {
                        base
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

    fun resetCurrentHomePageToZero() {
        val slice = HomePaginationHelper.activeSlice(_uiState.value)
        when (slice) {
            HomeSlice.FEED_UNSEEN -> {
                clearFeedSessionSeenAndFlush()
                setHomeSlicePage(slice, 0)
            }
            HomeSlice.BOOKS -> {
                val nextGen = homeScrollStore.reset(HomeSlice.BOOKS)
                _uiState.update { cur ->
                    HomePaginationHelper.withSlicePage(cur, HomeSlice.BOOKS, 0).copy(
                        booksScrollResetGeneration = nextGen,
                    )
                }
            }
            HomeSlice.BOOKS_SERIES -> {
                val nextGen = homeScrollStore.reset(HomeSlice.BOOKS_SERIES)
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
            val nextGen = homeScrollStore.reset(HomeSlice.FEED_UNSEEN)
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

    fun openShareSheet() =
        documentOpenHelper.openShareSheet()

    fun dismissShareSheet() =
        documentOpenHelper.dismissShareSheet()

    fun shareActiveOriginalLink() =
        documentOpenHelper.shareActiveOriginalLink()

    fun shareActivePublicLink() =
        documentOpenHelper.shareActivePublicLink()

    fun revokeActivePublicLink() =
        documentOpenHelper.revokeActivePublicLink()

    fun consumePendingExternalShare(seq: Long, launched: Boolean) =
        documentOpenHelper.consumePendingExternalShare(seq, launched)

    fun onPublicShareLinkCopied() =
        documentOpenHelper.onPublicShareLinkCopied()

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

    fun openImageViewer(blockIndex: Int) =
        documentOpenHelper.openImageViewer(blockIndex)

    fun dismissImageViewer() =
        documentOpenHelper.dismissImageViewer()

    fun setActiveImageColPage(page: Int) =
        documentOpenHelper.setActiveImageColPage(page)

    fun setActiveImageRowPage(page: Int) =
        documentOpenHelper.setActiveImageRowPage(page)

    fun setImageViewerPageBounds(totalColPages: Int, totalRowPages: Int) =
        documentOpenHelper.setImageViewerPageBounds(totalColPages, totalRowPages)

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

    fun setActiveFeedAutoFullText(enabled: Boolean) =
        documentOpenHelper.setActiveFeedAutoFullText(enabled)

    fun markActiveFeedArticleUnseen() =
        documentOpenHelper.markActiveFeedArticleUnseen()

    fun toggleFeedArticleSeen(doc: ReaderDocumentEntity) =
        homeArticleMutationDelegate.toggleFeedArticleSeen(doc)

    fun currentTabSyncProgress(slot: TabSlot): SyncProgress =
        syncCoordinator.tabStatusFlow.value[slot]?.syncProgress ?: SyncProgress()

    fun saveFeedArticleToLater(doc: ReaderDocumentEntity) =
        homeArticleMutationDelegate.saveFeedArticleToLater(doc)

    fun toggleLaterArticleArchive(doc: ReaderDocumentEntity) =
        homeArticleMutationDelegate.toggleLaterArticleArchive(doc)

    fun toggleLaterArticleFavorite(doc: ReaderDocumentEntity) =
        homeArticleMutationDelegate.toggleLaterArticleFavorite(doc)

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

    fun jumpToRemoteSyncedProgress() =
        documentOpenHelper.jumpToRemoteSyncedProgress()

    fun dismissRemoteProgressSyncSheet() =
        documentOpenHelper.dismissRemoteProgressSyncSheet()

    fun navigateBack() = hardwareKeyAndBackHandler.navigateBack()

    fun onVolumeUpPressed(): Boolean = hardwareKeyAndBackHandler.onVolumeUpPressed()

    fun onVolumeDownPressed(): Boolean = hardwareKeyAndBackHandler.onVolumeDownPressed()

    fun onScreenInteractiveChanged(interactive: Boolean) {
        val prevInteractive = wasScreenInteractive
        wasScreenInteractive = interactive
        _uiState.update { it.copy(isScreenInteractive = interactive) }
        sessionController.onScreenInteractiveChanged(interactive) { _uiState.value }
        if (!interactive) {
            if (wifiReconnectJob?.isActive == true) {
                hasPendingWifiReconnectBackfill = true
            }
            wifiReconnectJob?.cancel()
            wifiReconnectJob = null
        } else {
            if (!prevInteractive && isForegroundActive) {
                documentOpenHelper.checkActiveBookRemoteProgress()
            }
            if (isForegroundActive && hasPendingWifiReconnectBackfill) {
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
    }

    fun onForegroundStart() {
        isForegroundActive = true
        sessionController.onForegroundStart(_uiState.value)
        documentOpenHelper.checkActiveBookRemoteProgress()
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

    fun peekCachedSubscriptionFavicon(subscription: FeedSubscriptionEntity): FaviconBitmap? {
        val providerId = _uiState.value.boundAccountFor(TabSlot.FEED)?.provider?.id.orEmpty()
        return faviconCacheRepository?.peekCachedBitmapForSubscription(subscription, providerId)
    }

    suspend fun loadSubscriptionFaviconBitmap(subscription: FeedSubscriptionEntity): FaviconBitmap? {
        val providerId = _uiState.value.boundAccountFor(TabSlot.FEED)?.provider?.id.orEmpty()
        return faviconCacheRepository?.getOrLoadFaviconForSubscription(subscription, providerId)
    }

    suspend fun loadSubscriptionFaviconsForPage(
        subscriptions: List<FeedSubscriptionEntity>,
    ): Map<String, FaviconBitmap?> {
        val providerId = _uiState.value.boundAccountFor(TabSlot.FEED)?.provider?.id.orEmpty()
        return faviconCacheRepository?.loadFaviconsForSubscriptions(subscriptions, providerId) ?: emptyMap()
    }

    fun peekLocalFileBitmap(filePath: String): Bitmap? =
        artworkRepository.peekLocalFileBitmap(filePath)

    fun peekViewerImageBitmap(localPath: String): Bitmap? =
        artworkRepository.peekLocalFileBitmap(
            localPath,
            MonochromeLuminanceConverter.MAX_INLINE_DECODE_DIM_PX,
            MonochromeLuminanceConverter.MAX_INLINE_DECODE_DIM_PX,
        )

    fun peekLocalFileRegionBitmap(
        filePath: String,
        srcLeft: Int,
        srcTop: Int,
        srcWidth: Int,
        srcHeight: Int,
        maxOutWidthPx: Int,
        maxOutHeightPx: Int,
        expectedSrcWidthPx: Int = 0,
        expectedSrcHeightPx: Int = 0,
    ): Bitmap? = artworkRepository.peekLocalFileRegionBitmap(
        filePath = filePath,
        srcLeft = srcLeft,
        srcTop = srcTop,
        srcWidth = srcWidth,
        srcHeight = srcHeight,
        maxOutWidthPx = maxOutWidthPx,
        maxOutHeightPx = maxOutHeightPx,
        expectedSrcWidthPx = expectedSrcWidthPx,
        expectedSrcHeightPx = expectedSrcHeightPx,
    )

    suspend fun loadCoverBitmap(doc: ReaderDocumentEntity): Bitmap? =
        artworkRepository.getCoverBitmap(
            cacheKey = doc.id,
            remoteUrl = doc.coverUrl,
            localCoverPath = doc.localCoverPath,
        )

    suspend fun loadInlineImageBitmap(localPath: String): Bitmap? =
        artworkRepository.decodeLocalFileBitmap(localPath)

    suspend fun loadViewerImageBitmap(localPath: String): Bitmap? =
        artworkRepository.decodeLocalFileBitmap(
            localPath,
            MonochromeLuminanceConverter.MAX_INLINE_DECODE_DIM_PX,
            MonochromeLuminanceConverter.MAX_INLINE_DECODE_DIM_PX,
        )

    suspend fun loadViewerHighResImage(image: DocBlock.ImageBlock): ViewerHighResImage? =
        downloadManager.getOrFetchViewerHighResImage(
            doc = _uiState.value.activeDoc,
            image = image,
        )

    suspend fun loadInlineImageRegionBitmap(
        localPath: String,
        srcLeft: Int,
        srcTop: Int,
        srcWidth: Int,
        srcHeight: Int,
        maxOutWidthPx: Int,
        maxOutHeightPx: Int,
        expectedSrcWidthPx: Int = 0,
        expectedSrcHeightPx: Int = 0,
    ): Bitmap? = artworkRepository.decodeLocalFileRegionBitmap(
        filePath = localPath,
        srcLeft = srcLeft,
        srcTop = srcTop,
        srcWidth = srcWidth,
        srcHeight = srcHeight,
        maxOutWidthPx = maxOutWidthPx,
        maxOutHeightPx = maxOutHeightPx,
        expectedSrcWidthPx = expectedSrcWidthPx,
        expectedSrcHeightPx = expectedSrcHeightPx,
    )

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
        homeScrollStore.get(slice)

    fun getHomeScrollGeneration(slice: HomeSlice): Int =
        homeScrollStore.getGeneration(slice)

    fun saveHomeScrollPosition(
        slice: HomeSlice,
        firstVisibleItemIndex: Int,
        firstVisibleItemScrollOffset: Int,
        generation: Int,
    ) = homeScrollStore.save(
        slice = slice,
        firstVisibleItemIndex = firstVisibleItemIndex,
        firstVisibleItemScrollOffset = firstVisibleItemScrollOffset,
        generation = generation,
    )

    private fun clearFeedSessionSeenAndFlush(flushOutbox: Boolean = true) {
        feedSeenController.clearSessionSeenAndFlush(flushOutbox = flushOutbox) {
            val nextGen = homeScrollStore.reset(HomeSlice.FEED_UNSEEN)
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
                feedDirectoryDao = container.feedDirectoryDao,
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
        const val BOOKS_THREE_GRID_PER_PAGE = HomePaginationHelper.BOOKS_THREE_GRID_PER_PAGE
        const val BOOKS_LIST_PER_PAGE = HomePaginationHelper.BOOKS_LIST_PER_PAGE
        internal const val PROGRESS_PERSIST_DEBOUNCE_MS =
            ReaderSessionController.DEFAULT_PROGRESS_PERSIST_DEBOUNCE_MS
        private const val FEED_SEEN_FLUSH_DEBOUNCE_MS =
            FeedSeenController.DEFAULT_FLUSH_DEBOUNCE_MS
        private const val FOREGROUND_SYNC_COOLDOWN_MS = 5 * 60_000L
        internal const val RECONNECT_SYNC_DEBOUNCE_MS = 1_500L
        internal const val HOME_TOAST_DURATION_MS = 1_800L
        internal const val READER_TOAST_DURATION_MS = 2_500L
        internal const val UNCONFIGURED_LATER_TOAST =
            "Connect a Saved source in the Saved tab to save articles."

        fun homePageCount(itemCount: Int, pageSize: Int): Int =
            HomePaginationHelper.homePageCount(itemCount, pageSize)
    }
}
