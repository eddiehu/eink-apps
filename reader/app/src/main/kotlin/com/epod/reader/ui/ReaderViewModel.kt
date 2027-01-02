package com.epod.reader.ui

import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import com.epod.eink.system.NetworkMonitor
import com.epod.eink.ui.font.CustomFontStore
import com.epod.eink.ui.font.EInkFontFamily
import com.epod.eink.ui.font.EInkFontSelection
import com.epod.reader.AppContainer
import com.epod.reader.backends.api.BackendRegistry
import com.epod.reader.backends.auth.AccountStore
import com.epod.reader.backends.model.AccountId
import com.epod.reader.backends.model.ProviderType
import com.epod.reader.backends.model.TabSlot
import com.epod.reader.data.content.ContentDownloadManager
import com.epod.reader.data.content.MonochromeArtworkRepository
import com.epod.reader.data.db.BookLibraryOrganizer
import com.epod.reader.data.db.FeedDestination
import com.epod.reader.data.db.FeedDirectoryDao
import com.epod.reader.data.db.FeedDirectoryOrganizer
import com.epod.reader.data.db.OutboxDao
import com.epod.reader.data.db.ReaderDocumentDao
import com.epod.reader.data.db.ReaderDocumentEntity
import com.epod.reader.data.favicon.FaviconCacheRepository
import com.epod.reader.data.prefs.AppPreferences
import com.epod.reader.data.prefs.HomeTabKey
import com.epod.reader.data.prefs.ReadingPaceTracker
import com.epod.reader.data.prefs.ReadingSessionTracker
import com.epod.reader.data.sync.SyncCoordinator
import com.epod.reader.data.sync.SyncProgress
import com.epod.reader.data.xray.AndroidXRayCredentialStore
import com.epod.reader.data.xray.XRayIndexRepository
import com.epod.reader.engine.layout.PageLayoutEngine
import com.epod.reader.engine.model.DisplayConfigBucket
import com.epod.reader.engine.model.ReaderFooterMetricMode
import com.epod.reader.ui.account.AccountConnectionController
import com.epod.reader.ui.home.FavoriteMutationQueue
import com.epod.reader.ui.home.FeedSeenController
import com.epod.reader.ui.home.HomeArticleMutationDelegate
import com.epod.reader.ui.home.HomeBooksStateHelper
import com.epod.reader.ui.home.HomeFeedDirectoryHelper
import com.epod.reader.ui.home.HomePaginationHelper
import com.epod.reader.ui.home.HomeScrollPosition
import com.epod.reader.ui.home.HomeScrollPositionStore
import com.epod.reader.ui.home.HomeSlice
import com.epod.reader.ui.home.toHomeTab
import com.epod.reader.ui.home.toPreferenceKey
import com.epod.reader.ui.reader.ReaderActionsFacade
import com.epod.reader.ui.reader.ReaderAppearanceActions
import com.epod.reader.ui.reader.ReaderAppearanceCoordinator
import com.epod.reader.ui.reader.ReaderDocumentActionsController
import com.epod.reader.ui.reader.ReaderDocumentSessionLoader
import com.epod.reader.ui.reader.ReaderHardwareKeyAndBackHandler
import com.epod.reader.ui.reader.ReaderOverlayAndViewerController
import com.epod.reader.ui.reader.ReaderPaginationNavigator
import com.epod.reader.ui.reader.ReaderRemoteProgressController
import com.epod.reader.ui.reader.ReaderSessionController
import com.epod.reader.ui.reader.isDocumentSessionRoute
import com.epod.reader.ui.state.AppRoute
import com.epod.reader.ui.state.ArticleFilter
import com.epod.reader.ui.state.FeedFilter
import com.epod.reader.ui.state.HomeTab
import com.epod.reader.ui.state.ReaderMediaFacade
import com.epod.reader.ui.state.ReaderStateObserver
import com.epod.reader.ui.state.ReaderUiState
import com.epod.reader.ui.xray.XRayController
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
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
                remoteProgressController.consumePendingRemoteBookProgressIfReady()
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
        ReaderStateObserver.applyAccountSnapshot(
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
            backendRegistry = backendRegistry,
            withFeedAutoFullTextFlags = { s, _ -> s.clearFeedAutoFullTextFlags() },
        ),
    )
    val uiState: StateFlow<ReaderUiState> = _uiState.asStateFlow()
    val syncProgressFlow: StateFlow<SyncProgress> = syncCoordinator.syncProgressFlow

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

    private val paginationNavigator: ReaderPaginationNavigator by lazy {
        ReaderPaginationNavigator(
            scope = viewModelScope,
            preferences = preferences,
            documentDao = documentDao,
            syncCoordinator = syncCoordinator,
            pageLayoutEngine = pageLayoutEngine,
            sessionController = sessionController,
            ioDispatcher = ioDispatcher,
            defaultDispatcher = defaultDispatcher,
            nowMs = nowMs,
            uiState = _uiState,
            resolveReaderModes = { it.withResolvedReaderModes() },
            onPaginationSettled = { remoteProgressController.consumePendingRemoteBookProgressIfReady() },
        )
    }

    private val remoteProgressController: ReaderRemoteProgressController by lazy {
        ReaderRemoteProgressController(
            scope = viewModelScope,
            accountStore = accountStore,
            preferences = preferences,
            documentDao = documentDao,
            syncCoordinator = syncCoordinator,
            sessionController = sessionController,
            paginationNavigator = paginationNavigator,
            ioDispatcher = ioDispatcher,
            nowMs = nowMs,
            uiState = _uiState,
            isNetworkOnline = { networkMonitor?.isOnline ?: syncCoordinator.isOnline },
        )
    }

    private val overlayAndViewerController: ReaderOverlayAndViewerController by lazy {
        ReaderOverlayAndViewerController(
            uiState = _uiState,
            sessionController = sessionController,
            paginationNavigator = paginationNavigator,
            onOverlayDismissed = { remoteProgressController.consumePendingRemoteBookProgressIfReady() },
        )
    }

    private val documentActionsController: ReaderDocumentActionsController by lazy {
        ReaderDocumentActionsController(
            scope = viewModelScope,
            appScope = appScope,
            accountStore = accountStore,
            backendRegistry = backendRegistry,
            preferences = preferences,
            documentDao = documentDao,
            syncCoordinator = syncCoordinator,
            downloadManager = downloadManager,
            pageLayoutEngine = pageLayoutEngine,
            sessionController = sessionController,
            feedSeenController = feedSeenController,
            favoriteMutationQueue = favoriteMutationQueue,
            paginationNavigator = paginationNavigator,
            ioDispatcher = ioDispatcher,
            nowMs = nowMs,
            uiState = _uiState,
            isNetworkOnline = { networkMonitor?.isOnline ?: syncCoordinator.isOnline },
            resolveReaderModes = { it.withResolvedReaderModes() },
            showReaderToast = ::showReaderToast,
            refreshStorageStatsIfSettingsOpen = ::refreshStorageStatsIfSettingsOpen,
            mergeLoadedActiveDoc = { active, loaded -> documentSessionLoader.mergeLoadedActiveDoc(active, loaded) },
            cancelReaderJobsAndCaches = { documentSessionLoader.cancelReaderJobsAndCaches() },
            resetReaderToHomeState = { transform -> documentSessionLoader.resetReaderToHomeState(transform) },
            onOverlayDismissed = { remoteProgressController.consumePendingRemoteBookProgressIfReady() },
        )
    }

    private val documentSessionLoader: ReaderDocumentSessionLoader by lazy {
        ReaderDocumentSessionLoader(
            scope = viewModelScope,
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
            nowMs = nowMs,
            uiState = _uiState,
            isNetworkOnline = { networkMonitor?.isOnline ?: syncCoordinator.isOnline },
            consumeDeferredLibrarySnapshot = stateObserver::consumeDeferredLibrarySnapshot,
            applyLibrarySnapshot = { cur, snap, updatedActiveDoc ->
                stateObserver.applyLibrarySnapshot(cur = cur, snap = snap, updatedActiveDoc = updatedActiveDoc)
            },
            resolveReaderModes = { it.withResolvedReaderModes() },
            evictDeletedBookFromUiState = { homeBooksStateHelper.evictDeletedBookFromUiState(it) },
            evictDeletedLaterArticleFromUiState = { homeArticleMutationDelegate.evictDeletedLaterArticleFromUiState(it) },
            cancelActiveBookXRayJobs = { xrayController.cancelActiveBookJobs() },
            withFeedAutoFullTextFlags = { state, doc, clearUpdating ->
                documentActionsController.withFeedAutoFullTextFlags(state, doc, clearUpdating)
            },
            cancelDocumentActionJobs = { documentActionsController.cancelActionJobs(cancelFetchFullArticle = true) },
            cancelAndResetPaginationForNewDocument = { paginationNavigator.cancelAndResetForNewDocument() },
            getAnchoredCharOffset = { paginationNavigator.anchoredCharOffset },
            repaginateLastViewportIfOpen = { paginationNavigator.repaginateLastViewportIfOpen() },
            resetRemoteProgressForNewDocument = { remoteProgressController.resetForNewDocument(it) },
            cancelAndClearRemoteProgress = { remoteProgressController.cancelAndClear() },
            checkActiveBookRemoteProgress = { remoteProgressController.checkActiveBookRemoteProgress(it) },
        )
    }

    private val stateObserver: ReaderStateObserver by lazy {
        ReaderStateObserver(
            scope = viewModelScope,
            accountStore = accountStore,
            backendRegistry = backendRegistry,
            outboxDao = outboxDao,
            preferences = preferences,
            documentDao = documentDao,
            syncCoordinator = syncCoordinator,
            downloadManager = downloadManager,
            networkMonitor = networkMonitor,
            faviconCacheRepository = faviconCacheRepository,
            feedDirectoryDao = feedDirectoryDao,
            feedSeenController = feedSeenController,
            favoriteMutationQueue = favoriteMutationQueue,
            appearanceCoordinator = appearanceCoordinator,
            homeScrollStore = homeScrollStore,
            homeFeedDirectoryHelper = { homeFeedDirectoryHelper },
            ioDispatcher = ioDispatcher,
            defaultDispatcher = defaultDispatcher,
            nowMs = nowMs,
            uiState = _uiState,
            resolveReaderModes = { it.withResolvedReaderModes() },
            mergeLoadedActiveDoc = { active, loaded -> documentSessionLoader.mergeLoadedActiveDoc(active, loaded) },
            withFeedAutoFullTextFlags = { state, doc ->
                documentActionsController.withFeedAutoFullTextFlags(state, doc)
            },
            repaginateLastViewportIfOpen = { paginationNavigator.repaginateLastViewportIfOpen() },
            onRemoteBookProgressObserved = { docId, remote ->
                remoteProgressController.onRemoteBookProgressObserved(docId, remote)
            },
            onReaderNetworkReconnected = { remoteProgressController.onNetworkReconnected() },
            isForegroundActive = { isForegroundActive },
            hasPendingDeferredSync = { hasPendingDeferredSync },
            lastForegroundSyncAttemptMs = { lastForegroundSyncAttemptMs },
            hasPendingWifiReconnectBackfill = { hasPendingWifiReconnectBackfill },
            setPendingWifiReconnectBackfill = { hasPendingWifiReconnectBackfill = it },
            triggerSyncNow = { reconcileBooks ->
                syncNow(forceFull = false, reconcileBooksCatalog = reconcileBooks)
            },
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
            mergeLoadedActiveDoc = { active, latest -> documentSessionLoader.mergeLoadedActiveDoc(active, latest) },
            removeLaterArticleFromDeferredSnapshot = stateObserver::removeLaterArticleFromDeferredSnapshot,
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
            sessionLoader = { documentSessionLoader },
            paginationNavigator = { paginationNavigator },
            overlayController = { overlayAndViewerController },
            actionsController = { documentActionsController },
            remoteProgressController = { remoteProgressController },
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
            mergeLoadedActiveDoc = { active, latest -> documentSessionLoader.mergeLoadedActiveDoc(active, latest) },
            resetHomeScrollPosition = homeScrollStore::reset,
            resetSeriesScrollIfOpen = homeScrollStore::resetSeriesIfOpen,
            zeroScrollOffsetKeepingIndex = homeScrollStore::zeroOffsetKeepingIndex,
            cancelReaderJobsAndCaches = { documentSessionLoader.cancelReaderJobsAndCaches() },
            resetReaderToHomeState = { transform -> documentSessionLoader.resetReaderToHomeState(transform) },
            restartActiveFinishedBook = { documentActionsController.restartActiveFinishedBook(it) },
            ensureBookSessionActive = sessionController::ensureBookSessionActive,
            resolveReaderModes = { it.withResolvedReaderModes() },
            clearBookAutoPromote = { paginationNavigator.clearAutoPromoteDocId() },
            resetAnchoredCharOffsetToZero = { paginationNavigator.resetAnchoredCharOffsetToZero() },
            refreshStorageStatsIfSettingsOpen = ::refreshStorageStatsIfSettingsOpen,
            removeBookFromDeferredSnapshot = stateObserver::removeBookFromDeferredSnapshot,
            clearDirtyProgress = sessionController::clearDirtyProgress,
        )
    }

    internal val readerActions: ReaderActionsFacade by lazy {
        ReaderActionsFacade(
            sessionLoader = documentSessionLoader,
            paginationNavigator = paginationNavigator,
            overlayController = overlayAndViewerController,
            actionsController = documentActionsController,
            remoteProgressController = remoteProgressController,
        )
    }

    internal val feedDirectoryActions: HomeFeedDirectoryHelper
        get() = homeFeedDirectoryHelper

    internal val booksActions: HomeBooksStateHelper
        get() = homeBooksStateHelper

    internal val xrayActions: XRayController
        get() = xrayController

    internal val accountActions: AccountConnectionController
        get() = accountController

    internal val appearanceActions: ReaderAppearanceActions by lazy {
        ReaderAppearanceActions(
            scope = viewModelScope,
            preferences = preferences,
            appearanceCoordinator = appearanceCoordinator,
            sessionController = sessionController,
            syncCoordinator = syncCoordinator,
            uiState = _uiState,
            resolveReaderModes = { it.withResolvedReaderModes() },
            repaginateLastViewportIfOpen = { paginationNavigator.repaginateLastViewportIfOpen() },
            reloadActiveDocumentImagesIfOpen = { documentSessionLoader.reloadActiveDocumentImagesIfOpen() },
        )
    }

    val media: ReaderMediaFacade = ReaderMediaFacade(
        artworkRepository = artworkRepository,
        downloadManager = downloadManager,
        faviconCacheRepository = faviconCacheRepository,
        currentState = { _uiState.value },
    )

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
        stateObserver.startAll()
        viewModelScope.launch {
            isCoreReadyFlow.first { it }
            sessionController.recoverStartupSessionIfLoggedIn(
                accountStore.bindingFor(TabSlot.BOOKS) != null,
            )
        }
        xrayController.startObservingAfterCoreReady(isCoreReadyFlow)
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

    private fun resetTabUiStateAfterDisconnect(tab: TabSlot) {
        if (!accountStore.hasAnyConfiguredTab()) {
            stateObserver.cancelReconnectSyncJob()
            hasPendingDeferredSync = false
            lastForegroundSyncAttemptMs = 0L
        }
        favoriteMutationQueue.cancelForTab(tab)
        if (tab == TabSlot.FEED) {
            feedSeenController.cancelAndClearOnSignOut()
            stateObserver.clearLastAppliedFeedSnapshotKey()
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
            documentSessionLoader.cancelReaderJobsAndCaches()
            stateObserver.clearDeferredLibrarySnapshot()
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

    fun setFeedDirectoryPage(page: Int) = setHomeSlicePage(HomeSlice.FEED_DIRECTORY, page)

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

    fun setSeriesBooksPage(page: Int) {
        if (_uiState.value.openedSeriesKey == null) return
        setHomeSlicePage(HomeSlice.BOOKS_SERIES, page)
    }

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
        stateObserver.cancelWifiReconnectJob()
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
        documentSessionLoader.openDocument(doc)
    }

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

    fun openXRay() {
        val docId = _uiState.value.activeDoc?.id ?: return
        xrayController.openXRay(docId)
    }

    fun openXRay(docId: String) = xrayController.openXRay(docId)

    fun navigateBack() = hardwareKeyAndBackHandler.navigateBack()

    fun onVolumeUpPressed(): Boolean = hardwareKeyAndBackHandler.onVolumeUpPressed()

    fun onVolumeDownPressed(): Boolean = hardwareKeyAndBackHandler.onVolumeDownPressed()

    fun onScreenInteractiveChanged(interactive: Boolean) {
        val prevInteractive = wasScreenInteractive
        wasScreenInteractive = interactive
        _uiState.update { it.copy(isScreenInteractive = interactive) }
        sessionController.onScreenInteractiveChanged(interactive) { _uiState.value }
        if (!interactive) {
            stateObserver.cancelWifiReconnectOnScreenOff()
        } else {
            if (!prevInteractive && isForegroundActive) {
                remoteProgressController.checkActiveBookRemoteProgress()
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
        remoteProgressController.checkActiveBookRemoteProgress()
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
        stateObserver.cancelReconnectJobsOnBackgroundStop()
        val flushedBySession = sessionController.onBackgroundStop(_uiState.value)
        feedSeenController.cancelFlushTimerAndFlushPendingIfNeeded(alreadyFlushingOutbox = flushedBySession)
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

    override fun onCleared() {
        sessionController.onCleared(_uiState.value)
        super.onCleared()
    }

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
        internal const val FOREGROUND_SYNC_COOLDOWN_MS = 5 * 60_000L
        internal const val RECONNECT_SYNC_DEBOUNCE_MS = 1_500L
        internal const val HOME_TOAST_DURATION_MS = 1_800L
        internal const val READER_TOAST_DURATION_MS = 2_500L
        internal const val UNCONFIGURED_LATER_TOAST =
            "Connect a Saved source in the Saved tab to save articles."

        fun homePageCount(itemCount: Int, pageSize: Int): Int =
            HomePaginationHelper.homePageCount(itemCount, pageSize)
    }
}
