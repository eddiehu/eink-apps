package com.epod.reader.ui.screens

import android.graphics.Bitmap
import android.os.SystemClock
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.grid.LazyGridState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import com.epod.eink.ui.components.BooksGlyph
import com.epod.eink.ui.components.EInkAnimatedBottomSheet
import com.epod.eink.ui.components.EInkBottomTabBar
import com.epod.eink.ui.components.EInkBottomTabItem
import com.epod.eink.ui.components.EInkCollapsibleChromeLayout
import com.epod.eink.ui.components.EInkInlineActionState
import com.epod.eink.ui.components.EInkPickerHost
import com.epod.eink.ui.components.EInkPushNavigationHost
import com.epod.eink.ui.components.EInkToastHost
import com.epod.eink.ui.components.FeedGlyph
import com.epod.eink.ui.components.LaterBookmarkGlyph
import com.epod.eink.ui.components.LocalEInkRouteActive
import com.epod.eink.ui.components.eInkPollIntervalMs
import com.epod.eink.ui.components.eInkVerticalSwipe
import com.epod.eink.ui.components.isExposingTopContentPadding
import com.epod.eink.ui.components.rememberEInkInlineActionState
import com.epod.eink.ui.components.rememberEInkPickerState
import com.epod.eink.ui.components.rememberEInkScrollBarCollapseState
import com.epod.eink.ui.components.rememberResponsiveScreenPadding
import com.epod.eink.ui.theme.EInkTheme
import com.epod.reader.backends.auth.AccountStoreSnapshot
import com.epod.reader.backends.model.AccountId
import com.epod.reader.backends.model.BackendCapabilities
import com.epod.reader.backends.model.BackendDescriptor
import com.epod.reader.backends.model.ProviderType
import com.epod.reader.backends.model.TabSlot
import com.epod.reader.data.db.BookLibraryItem
import com.epod.reader.data.db.BookLibraryOrganizer
import com.epod.reader.data.db.BookShelfFilter
import com.epod.reader.data.db.BookSortOption
import com.epod.reader.data.db.BookStatus
import com.epod.reader.data.db.BookViewMode
import com.epod.reader.data.favicon.FaviconBitmap
import com.epod.reader.data.db.FeedDestination
import com.epod.reader.data.db.FeedDirectoryRow
import com.epod.reader.data.db.FeedFolderEntity
import com.epod.reader.data.db.FeedSortOrder
import com.epod.reader.data.db.FeedSubscriptionEntity
import com.epod.reader.data.prefs.HomeTabKey
import com.epod.reader.data.db.ReaderDocumentEntity
import com.epod.reader.data.prefs.ReadingPaceTracker
import com.epod.reader.data.sync.SyncProgress
import com.epod.reader.data.sync.TabSyncStatus
import com.epod.reader.data.db.XRayBookStateEntity
import com.epod.reader.ui.ArticleFilter
import com.epod.reader.ui.FeedFilter
import com.epod.reader.ui.FeedManageSheetState
import com.epod.reader.ui.FeedMarkReadConfirmTarget
import com.epod.reader.ui.HomePaginationHelper
import com.epod.reader.ui.HomeScrollPosition
import com.epod.reader.ui.HomeSlice
import com.epod.reader.ui.HomeTab
import com.epod.reader.ui.ReaderViewModel
import com.epod.reader.ui.toTabSlot
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.isActive

private const val SYNC_PROGRESS_POLL_INTERVAL_MS = 5_000L

private sealed interface HomePushNavKey {
    data class Root(val tab: HomeTab) : HomePushNavKey
    data class BookSeries(val seriesKey: String) : HomePushNavKey
    data class FeedList(val destination: FeedDestination) : HomePushNavKey
}

@Composable
fun HomeScreen(
    selectedTab: HomeTab,
    feedFilter: FeedFilter = FeedFilter.UNSEEN,
    articleFilter: ArticleFilter,
    feedUnseenArticles: List<ReaderDocumentEntity> = emptyList(),
    feedSeenArticles: List<ReaderDocumentEntity> = emptyList(),
    feedCapabilities: BackendCapabilities = BackendCapabilities(),
    feedDestination: FeedDestination = FeedDestination.Directory,
    feedDirectoryRows: List<FeedDirectoryRow> = emptyList(),
    feedDirectoryPage: Int = 0,
    feedDirectoryRowsPerPage: Int = HomePaginationHelper.FEED_DIRECTORY_ROWS_PER_PAGE,
    feedDirectoryScrollResetGeneration: Int = 0,
    feedSortOrder: FeedSortOrder = FeedSortOrder.OLDEST_FIRST,
    feedAutoMarkRead: Boolean = true,
    feedHideReadFeeds: Boolean = false,
    feedFolders: List<FeedFolderEntity> = emptyList(),
    activeFeedDestinationTitle: String = "All",
    showFeedSortSheet: Boolean = false,
    feedMarkReadConfirm: FeedMarkReadConfirmTarget? = null,
    feedManageSheet: FeedManageSheetState? = null,
    laterArticles: List<ReaderDocumentEntity>,
    archiveArticles: List<ReaderDocumentEntity>,
    books: List<ReaderDocumentEntity>,
    organizedBooks: List<BookLibraryItem> = BookLibraryOrganizer.computeSeriesCounts(books).let { counts ->
        books.map { book ->
            val key = BookLibraryOrganizer.normalizeSeriesKey(book.seriesName)
            BookLibraryItem.SingleBook(
                book = book,
                seriesKey = key,
                seriesTotalCount = if (book.isBook && key.isNotEmpty()) (counts[key] ?: 0) else 0,
            )
        }
    },
    continueReadingBook: ReaderDocumentEntity? = null,
    continueReadingLaterArticle: ReaderDocumentEntity? = null,
    openedSeriesBooks: List<ReaderDocumentEntity> = emptyList(),
    bookShelfFilter: BookShelfFilter = BookShelfFilter.ACTIVE,
    bookSortOption: BookSortOption = BookSortOption.RECENT_ACTIVITY,
    bookViewMode: BookViewMode = BookViewMode.GRID,
    bookPinReadingFirst: Boolean = true,
    bookStackSeries: Boolean = true,
    openedSeriesKey: String? = null,
    seriesBooksPage: Int = 0,
    bookShelfCounts: Map<BookShelfFilter, Int> = BookShelfFilter.entries.associateWith {
        if (it == BookShelfFilter.ACTIVE) books.size else 0
    },
    selectedBookForDetails: ReaderDocumentEntity? = null,
    showBooksSortSheet: Boolean = false,
    feedUnseenPage: Int = 0,
    feedSeenPage: Int = 0,
    feedUnseenScrollResetGeneration: Int = 0,
    feedArticlesPerPage: Int = ReaderViewModel.ARTICLES_PER_PAGE,
    laterArticlesPerPage: Int = ReaderViewModel.ARTICLES_PER_PAGE,
    laterPage: Int,
    archivePage: Int,
    booksPage: Int,
    booksScrollResetGeneration: Int = 0,
    seriesBooksScrollResetGeneration: Int = 0,
    sessionSeenIds: Set<String> = emptySet(),
    nonEInkMode: Boolean = false,
    isScreenInteractive: Boolean = true,
    activeDownloads: Set<String>,
    readingCharsPerMinuteByTab: Map<HomeTabKey, Float> =
        HomeTabKey.entries.associateWith { ReadingPaceTracker.DEFAULT_CHARS_PER_MINUTE },
    accountSnapshot: AccountStoreSnapshot = AccountStoreSnapshot(),
    tabStatusBySlot: Map<TabSlot, TabSyncStatus> = emptyMap(),
    currentTabSyncProgress: (TabSlot) -> SyncProgress = { slot ->
        tabStatusBySlot[slot]?.syncProgress ?: SyncProgress()
    },
    laterCapabilities: BackendCapabilities = BackendCapabilities(supportsArchive = true, supportsFavorites = true),
    allDescriptors: List<BackendDescriptor> = emptyList(),
    homeToastMessage: String? = null,
    isLoadingMoreFeed: Boolean = false,
    isLoadingMoreArchive: Boolean = false,
    onSelectTab: (HomeTab) -> Unit,
    onUseAccountForTab: (TabSlot, AccountId) -> Unit = { _, _ -> },
    onConnectProvider: (ProviderType, TabSlot) -> Unit = { _, _ -> },
    onReauthAccount: (ProviderType, TabSlot, AccountId) -> Unit = { _, _, _ -> },
    onSelectFeedFilter: (FeedFilter) -> Unit = {},
    onOpenFeedDestination: (FeedDestination) -> Unit = {},
    onNavigateBackToFeedDirectory: () -> Unit = {},
    onToggleFeedFolderExpanded: (String) -> Unit = {},
    onToggleFeedHideReadFeeds: () -> Unit = {},
    onSelectFeedSortOrder: (FeedSortOrder) -> Unit = {},
    onSetFeedAutoMarkRead: (Boolean) -> Unit = {},
    onSetFeedSortSheetVisible: (Boolean) -> Unit = {},
    onFeedDirectoryPageChange: (Int) -> Unit = {},
    onFeedDirectoryRowsPerPageChange: (Int) -> Unit = {},
    onRequestMarkDirectoryScopeRead: (FeedMarkReadConfirmTarget) -> Unit = {},
    onDismissMarkDirectoryScopeRead: () -> Unit = {},
    onConfirmMarkDirectoryScopeRead: () -> Unit = {},
    onOpenAddFeedOrFolder: () -> Unit = {},
    onOpenAddFeedSheet: () -> Unit = {},
    onOpenCreateFolderSheet: () -> Unit = {},
    onOpenEditFeedSheet: (FeedSubscriptionEntity) -> Unit = {},
    onOpenEditFolderSheet: (FeedFolderEntity, Int) -> Unit = { _, _ -> },
    onDismissFeedManageSheet: () -> Unit = {},
    onUpdateFeedManageSheet: ((FeedManageSheetState) -> FeedManageSheetState) -> Unit = {},
    onSubmitAddFeed: (String?) -> Unit = {},
    onSubmitCreateFolder: () -> Unit = {},
    onSubmitEditFeed: () -> Unit = {},
    onSubmitUnsubscribeFeed: () -> Unit = {},
    onSubmitRenameFolder: () -> Unit = {},
    onSubmitDeleteFolder: () -> Unit = {},
    onSelectArticleFilter: (ArticleFilter) -> Unit,
    onFeedUnseenPageChange: (Int) -> Unit = {},
    onFeedSeenPageChange: (Int) -> Unit = {},
    onFeedArticlesPerPageChange: (Int) -> Unit = {},
    onLaterArticlesPerPageChange: (Int) -> Unit = {},
    onAdvancePastFinalFeedUnseenPage: () -> Unit = {},
    onAdvancePastFinalFeedSeenPage: () -> Unit = {},
    onMarkFeedArticlesSeenOnScroll: (List<String>) -> Unit = {},
    onMarkAllFeedUnseenSeen: () -> Unit = {},
    onToggleFeedSeen: (ReaderDocumentEntity) -> Unit = {},
    onSaveFeedToLater: (ReaderDocumentEntity) -> Unit = {},
    onToggleLaterArchive: (ReaderDocumentEntity) -> Unit = {},
    onToggleLaterFavorite: (ReaderDocumentEntity) -> Unit = {},
    onLaterPageChange: (Int) -> Unit,
    onArchivePageChange: (Int) -> Unit,
    onAdvancePastFinalArchivePage: () -> Unit = {},
    onBooksPageChange: (Int) -> Unit,
    onSeriesBooksPageChange: (Int) -> Unit = {},
    onSelectBookShelfFilter: (BookShelfFilter) -> Unit = {},
    onSelectBookSortOption: (BookSortOption) -> Unit = {},
    onSelectBookViewMode: (BookViewMode) -> Unit = {},
    onSetBookPinReadingFirst: (Boolean) -> Unit = {},
    onSetBookStackSeries: (Boolean) -> Unit = {},
    onSetBooksSortSheetVisible: (Boolean) -> Unit = {},
    onOpenSeriesStack: (String) -> Unit = {},
    onCloseSeriesStack: () -> Unit = {},
    onOpenBookDetails: (String) -> Unit = {},
    onCloseBookDetails: () -> Unit = {},
    onSetBookStatus: (String, BookStatus) -> Unit = { _, _ -> },
    onToggleBookFavorite: (String) -> Unit = {},
    onDownloadBook: (String) -> Unit = {},
    onRemoveBookDownload: (String) -> Unit = {},
    onResetPageToZero: () -> Unit,
    onSyncNow: () -> Unit,
    onOpenSettings: () -> Unit,
    onOpenDocument: (ReaderDocumentEntity) -> Unit,
    getHomeScrollPosition: (HomeSlice) -> HomeScrollPosition = { HomeScrollPosition.ZERO },
    getHomeScrollGeneration: (HomeSlice) -> Int = { 0 },
    onSaveHomeScrollPosition: (HomeSlice, Int, Int, Int) -> Unit = { _, _, _, _ -> },
    peekCachedCover: (String) -> Bitmap?,
    loadCoverBitmap: suspend (ReaderDocumentEntity) -> Bitmap?,
    faviconCacheVersion: Int = 0,
    peekCachedFavicon: (ReaderDocumentEntity) -> FaviconBitmap? = { null },
    loadFaviconsForPage: suspend (List<ReaderDocumentEntity>) -> Map<String, FaviconBitmap?> = { emptyMap() },
    loadFaviconBitmap: suspend (ReaderDocumentEntity) -> FaviconBitmap? = { null },
    peekCachedSubscriptionFavicon: (FeedSubscriptionEntity) -> FaviconBitmap? = { null },
    loadSubscriptionFaviconBitmap: suspend (FeedSubscriptionEntity) -> FaviconBitmap? = { null },
    loadSubscriptionFaviconsForPage: suspend (List<FeedSubscriptionEntity>) -> Map<String, FaviconBitmap?> = { emptyMap() },
    modifier: Modifier = Modifier,
    appliedHorizontalCutoutDp: Dp = 0.dp,
    inlineActionState: EInkInlineActionState = rememberEInkInlineActionState(),
    nowMsProvider: () -> Long = { System.currentTimeMillis() },
    selectedBookXRayState: XRayBookStateEntity? = null,
    xrayHasApiKey: Boolean = false,
    xrayCellularConfirmDocId: String? = null,
    xrayCellularConfirmIsFullBook: Boolean = false,
    onPrepareOrResumeXRay: ((String) -> Unit)? = null,
    onIndexFullBookXRay: ((String) -> Unit)? = null,
    onPauseXRay: ((String) -> Unit)? = null,
    onConfirmXRayCellular: ((String, Boolean) -> Unit)? = null,
    onDismissXRayCellularConfirm: (() -> Unit)? = null,
    onOpenXRayConfig: (() -> Unit)? = null,
    isOnline: Boolean = true,
    isUnmeteredWifi: Boolean = true,
    onIndexNowOnMeteredXRay: ((String) -> Unit)? = null,
) {
    val colors = EInkTheme.colors
    val articleCharsPerMinute =
        readingCharsPerMinuteByTab[HomeTabKey.LATER] ?: ReadingPaceTracker.DEFAULT_CHARS_PER_MINUTE
    var refreshToastTrigger by remember { mutableIntStateOf(0) }
    var showRefreshingToast by remember { mutableStateOf(false) }

    val activeTabSlot = selectedTab.toTabSlot()
    val activeAccountId = accountSnapshot.tabBindings[activeTabSlot]
    val activeAccount = activeAccountId?.let { id ->
        accountSnapshot.accounts.firstOrNull { it.id == id }
    }
    val isTabConfigured = activeAccount != null
    val activeTabStatus = tabStatusBySlot[activeTabSlot] ?: TabSyncStatus(tab = activeTabSlot)
    val isTabSyncing = isTabConfigured && activeTabStatus.isSyncing
    val activeSyncProgress = if (isTabConfigured) activeTabStatus.syncProgress else SyncProgress()
    val tabSyncError = if (isTabConfigured) activeTabStatus.errorMessage else null
    val reauthAction: (() -> Unit)? = if (activeAccount != null && (activeTabStatus.needsReauth || activeAccount.needsReauth)) {
        { onReauthAccount(activeAccount.provider, activeTabSlot, activeAccount.id) }
    } else {
        null
    }
    val tabNeedsReauth = reauthAction != null
    val activeProviderLabel = activeAccount?.provider?.displayName
        ?: activeTabStatus.providerDisplayName.takeIf { it.isNotBlank() }
    val activeSyncingMessage = if (activeProviderLabel != null) {
        "Syncing $activeProviderLabel ${activeTabSlot.label.lowercase()}\u2026"
    } else {
        "Syncing ${activeTabSlot.label.lowercase()}\u2026"
    }

    // Sync/download progress cadence: 5s in E-Ink mode, 1s in non-E-Ink mode (0 Hz when idle, screen-off, or off-RESUMED).
    // Reads live completed/total counts via non-reactive snapshot getter so per-item sync ticks do not recompose HomeScreen.
    val lifecycleOwner = LocalLifecycleOwner.current
    val latestReadSyncProgress by rememberUpdatedState(currentTabSyncProgress)
    val readActiveSyncProgress: () -> SyncProgress = {
        if (isTabConfigured) latestReadSyncProgress(activeTabSlot) else SyncProgress()
    }
    var displayedSyncProgress by remember(activeTabSlot) { mutableStateOf(readActiveSyncProgress()) }
    var syncStartedAtMs by remember(activeTabSlot) { mutableLongStateOf(0L) }
    var syncElapsedMs by remember(activeTabSlot) { mutableLongStateOf(0L) }
    LaunchedEffect(
        activeTabSlot,
        isTabSyncing,
        activeSyncProgress.active,
        activeSyncProgress.message,
        isScreenInteractive,
        nonEInkMode,
        lifecycleOwner,
    ) {
        displayedSyncProgress = readActiveSyncProgress()
        if ((!isTabSyncing && !activeSyncProgress.active) || !isScreenInteractive) return@LaunchedEffect
        val pollIntervalMs = eInkPollIntervalMs(
            nonEInkMode = nonEInkMode,
            eInkIntervalMs = SYNC_PROGRESS_POLL_INTERVAL_MS,
        )
        lifecycleOwner.lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            displayedSyncProgress = readActiveSyncProgress()
            if (syncStartedAtMs > 0L) {
                syncElapsedMs = (SystemClock.elapsedRealtime() - syncStartedAtMs).coerceAtLeast(0L)
            }
            while (isActive) {
                delay(pollIntervalMs)
                displayedSyncProgress = readActiveSyncProgress()
                if (syncStartedAtMs > 0L) {
                    syncElapsedMs = (SystemClock.elapsedRealtime() - syncStartedAtMs).coerceAtLeast(0L)
                }
            }
        }
    }

    val syncSessionActive = isTabSyncing || displayedSyncProgress.active
    var routineBannerLatched by remember(activeTabSlot) { mutableStateOf(false) }
    LaunchedEffect(activeTabSlot, syncSessionActive, isScreenInteractive, lifecycleOwner) {
        if (!syncSessionActive) {
            syncStartedAtMs = 0L
            syncElapsedMs = 0L
            routineBannerLatched = false
            return@LaunchedEffect
        }
        if (syncStartedAtMs == 0L) {
            syncStartedAtMs = SystemClock.elapsedRealtime()
            syncElapsedMs = 0L
        }
        if (!isScreenInteractive) return@LaunchedEffect
        lifecycleOwner.lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            val remainingDelay = (ROUTINE_SYNC_BANNER_DELAY_MS - (SystemClock.elapsedRealtime() - syncStartedAtMs))
                .coerceAtLeast(0L)
            if (remainingDelay > 0L) {
                delay(remainingDelay)
            }
            displayedSyncProgress = readActiveSyncProgress()
            syncElapsedMs = (SystemClock.elapsedRealtime() - syncStartedAtMs).coerceAtLeast(0L)
        }
    }

    LaunchedEffect(refreshToastTrigger) {
        if (refreshToastTrigger == 0) return@LaunchedEffect
        showRefreshingToast = true
        delay(1_400L)
        showRefreshingToast = false
    }

    val activeFeedItems = when (feedFilter) {
        FeedFilter.UNSEEN -> feedUnseenArticles
        FeedFilter.SEEN -> feedSeenArticles
    }
    val currentFeedPage = when (feedFilter) {
        FeedFilter.UNSEEN -> feedUnseenPage
        FeedFilter.SEEN -> feedSeenPage
    }
    val effectiveFeedArticlesPerPage = feedArticlesPerPage.coerceAtLeast(ReaderViewModel.MIN_ARTICLES_PER_PAGE)
    val effectiveLaterArticlesPerPage = laterArticlesPerPage.coerceAtLeast(ReaderViewModel.MIN_ARTICLES_PER_PAGE)
    val feedTotalPages = ReaderViewModel.homePageCount(
        activeFeedItems.size,
        effectiveFeedArticlesPerPage,
    )

    val activeArticles = when (articleFilter) {
        ArticleFilter.LATER -> laterArticles
        ArticleFilter.ARCHIVE -> archiveArticles
    }
    val currentArticlePage = when (articleFilter) {
        ArticleFilter.LATER -> laterPage
        ArticleFilter.ARCHIVE -> archivePage
    }
    val articlesTotalPages = ReaderViewModel.homePageCount(
        activeArticles.size,
        effectiveLaterArticlesPerPage,
    )
    val isInsideSeriesStack = selectedTab == HomeTab.BOOKS && openedSeriesKey != null
    val isPushedFeedDestination = selectedTab == HomeTab.FEED &&
        isTabConfigured &&
        feedCapabilities.supportsFeedDirectory &&
        feedDestination !is FeedDestination.Directory
    val currentPushNavKey: HomePushNavKey = when {
        selectedTab == HomeTab.BOOKS && openedSeriesKey != null -> HomePushNavKey.BookSeries(openedSeriesKey)
        isPushedFeedDestination -> HomePushNavKey.FeedList(feedDestination)
        else -> HomePushNavKey.Root(selectedTab)
    }
    val seriesNavKey = if (selectedTab == HomeTab.BOOKS) openedSeriesKey else null
    val seriesCountsByKey = remember(books) { BookLibraryOrganizer.computeSeriesCounts(books) }
    var retainedSeriesBooks by remember { mutableStateOf(openedSeriesBooks) }
    if (seriesNavKey != null) {
        retainedSeriesBooks = openedSeriesBooks
    }
    var retainedFeedUnseen by remember { mutableStateOf(feedUnseenArticles) }
    var retainedFeedSeen by remember { mutableStateOf(feedSeenArticles) }
    var retainedFeedTitle by remember { mutableStateOf(activeFeedDestinationTitle) }
    if (isPushedFeedDestination) {
        retainedFeedUnseen = feedUnseenArticles
        retainedFeedSeen = feedSeenArticles
        retainedFeedTitle = activeFeedDestinationTitle
    }
    val booksPageSize = HomePaginationHelper.booksPageSize(bookViewMode)
    val effectiveFeedDirectoryRowsPerPage =
        feedDirectoryRowsPerPage.coerceAtLeast(HomePaginationHelper.MIN_FEED_DIRECTORY_ROWS_PER_PAGE)
    val feedDirectoryTotalPages = ReaderViewModel.homePageCount(
        feedDirectoryRows.size,
        effectiveFeedDirectoryRowsPerPage,
    )

    val latestNowMsProvider by rememberUpdatedState(nowMsProvider)
    var relativeTimeNowMs by remember { mutableLongStateOf(nowMsProvider()) }
    LaunchedEffect(lifecycleOwner, isScreenInteractive) {
        if (!isScreenInteractive) return@LaunchedEffect
        lifecycleOwner.lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            relativeTimeNowMs = latestNowMsProvider()
        }
    }
    LaunchedEffect(
        selectedTab,
        feedFilter,
        articleFilter,
        feedUnseenPage,
        feedSeenPage,
        laterPage,
        archivePage,
        booksPage,
        seriesBooksPage,
        isTabSyncing,
    ) {
        relativeTimeNowMs = latestNowMsProvider()
    }

    val isHomeRouteActive = LocalEInkRouteActive.current
    val pickerState = rememberEInkPickerState()
    LaunchedEffect(
        selectedTab,
        showBooksSortSheet,
        openedSeriesKey,
        selectedBookForDetails,
        feedDestination,
        showFeedSortSheet,
        feedMarkReadConfirm,
        feedManageSheet,
    ) {
        pickerState.dismiss()
    }

    BackHandler(
        enabled = isHomeRouteActive &&
            selectedTab == HomeTab.BOOKS &&
            openedSeriesKey != null &&
            !showBooksSortSheet &&
            selectedBookForDetails == null,
    ) {
        onCloseSeriesStack()
    }
    BackHandler(
        enabled = isHomeRouteActive &&
            isPushedFeedDestination &&
            !showFeedSortSheet &&
            feedMarkReadConfirm == null &&
            feedManageSheet == null,
    ) {
        onNavigateBackToFeedDirectory()
    }

    EInkPickerHost(
        pickerState = pickerState,
        modifier = modifier,
    ) {
        BoxWithConstraints(
            modifier = Modifier
                .fillMaxSize()
                .background(colors.background),
        ) {
            val outerWidthDp = maxWidth.value
            val useEqualToggleWeights = shouldUseEqualHomeToggleWeights(
                maxWidthDp = outerWidthDp,
                fontScale = LocalDensity.current.fontScale,
            )
            val screenPadding = rememberResponsiveScreenPadding(
                viewportWidthDp = maxWidth,
                appliedHorizontalCutoutDp = appliedHorizontalCutoutDp,
            )
            val expandedOuterHorizPadDp = screenPadding.expandedOuterHorizontalDp
            val topBarHorizPadDp = screenPadding.topBarHorizontalDp
            val rowHorizPadDp = screenPadding.rowHorizontalDp
            var toastBottomPadDp by remember { mutableStateOf(68.dp) }

            val latestOnToggleFeedSeen by rememberUpdatedState(onToggleFeedSeen)
            val latestOnSaveFeedToLater by rememberUpdatedState(onSaveFeedToLater)
            val latestOnToggleLaterArchive by rememberUpdatedState(onToggleLaterArchive)
            val latestOnToggleLaterFavorite by rememberUpdatedState(onToggleLaterFavorite)
            val latestOnOpenDocument by rememberUpdatedState(onOpenDocument)
            val latestOnFeedArticlesPerPageChange by rememberUpdatedState(onFeedArticlesPerPageChange)
            val latestOnLaterArticlesPerPageChange by rememberUpdatedState(onLaterArticlesPerPageChange)
            val latestOnFeedDirectoryRowsPerPageChange by rememberUpdatedState(onFeedDirectoryRowsPerPageChange)

            EInkPushNavigationHost(
                currentKey = currentPushNavKey,
                parentKey = { key ->
                    when (key) {
                        is HomePushNavKey.BookSeries -> HomePushNavKey.Root(HomeTab.BOOKS)
                        is HomePushNavKey.FeedList -> HomePushNavKey.Root(HomeTab.FEED)
                        is HomePushNavKey.Root -> null
                    }
                },
                isRootKey = { it is HomePushNavKey.Root },
                onBack = {
                    when (currentPushNavKey) {
                        is HomePushNavKey.BookSeries -> onCloseSeriesStack()
                        is HomePushNavKey.FeedList -> onNavigateBackToFeedDirectory()
                        is HomePushNavKey.Root -> Unit
                    }
                },
                swipeBackEnabled = !showBooksSortSheet &&
                    selectedBookForDetails == null &&
                    !showFeedSortSheet &&
                    feedMarkReadConfirm == null &&
                    feedManageSheet == null,
                modifier = Modifier.fillMaxSize(),
            ) { activeNavKey ->
                val activeSeriesKey = (activeNavKey as? HomePushNavKey.BookSeries)?.seriesKey
                val activeFeedNavDest = (activeNavKey as? HomePushNavKey.FeedList)?.destination
                val isInsideSeriesStack = selectedTab == HomeTab.BOOKS && activeSeriesKey != null
                val isShowingFeedDirectory = selectedTab == HomeTab.FEED &&
                    isTabConfigured &&
                    feedCapabilities.supportsFeedDirectory &&
                    activeFeedNavDest == null
                val isInsidePushedFeedList = selectedTab == HomeTab.FEED &&
                    isTabConfigured &&
                    feedCapabilities.supportsFeedDirectory &&
                    activeFeedNavDest != null
                val slotFeedUnseen = if (activeFeedNavDest == null || activeFeedNavDest == feedDestination) {
                    feedUnseenArticles
                } else {
                    retainedFeedUnseen
                }
                val slotFeedSeen = if (activeFeedNavDest == null || activeFeedNavDest == feedDestination) {
                    feedSeenArticles
                } else {
                    retainedFeedSeen
                }
                val slotFeedTitle = if (activeFeedNavDest == null || activeFeedNavDest == feedDestination) {
                    activeFeedDestinationTitle
                } else {
                    retainedFeedTitle
                }
                val slotActiveFeedItems = when (feedFilter) {
                    FeedFilter.UNSEEN -> slotFeedUnseen
                    FeedFilter.SEEN -> slotFeedSeen
                }
                val slotFeedTotalPages = ReaderViewModel.homePageCount(
                    slotActiveFeedItems.size,
                    effectiveFeedArticlesPerPage,
                )
                val slotSeriesBooks = if (activeSeriesKey == openedSeriesKey) {
                    openedSeriesBooks
                } else {
                    retainedSeriesBooks
                }
                val activeBookLibraryItems = remember(
                    selectedTab,
                    slotSeriesBooks,
                    activeSeriesKey,
                    organizedBooks,
                    seriesCountsByKey,
                ) {
                    if (selectedTab == HomeTab.BOOKS && activeSeriesKey != null) {
                        val seriesTotal = seriesCountsByKey[activeSeriesKey] ?: slotSeriesBooks.size
                        slotSeriesBooks.map {
                            BookLibraryItem.SingleBook(
                                book = it,
                                seriesKey = activeSeriesKey,
                                seriesTotalCount = seriesTotal,
                            )
                        }
                    } else {
                        organizedBooks
                    }
                }
                val booksTotalPages = ReaderViewModel.homePageCount(
                    activeBookLibraryItems.size,
                    booksPageSize,
                )
                val currentBooksPage = if (isInsideSeriesStack) seriesBooksPage else booksPage
                val (activePage, activeTotalPages) = when (selectedTab) {
                    HomeTab.FEED -> if (isShowingFeedDirectory) {
                        feedDirectoryPage.coerceIn(0, feedDirectoryTotalPages - 1) to feedDirectoryTotalPages
                    } else {
                        currentFeedPage.coerceIn(0, slotFeedTotalPages - 1) to slotFeedTotalPages
                    }
                    HomeTab.LATER -> currentArticlePage.coerceIn(0, articlesTotalPages - 1) to articlesTotalPages
                    HomeTab.BOOKS -> currentBooksPage.coerceIn(0, booksTotalPages - 1) to booksTotalPages
                }
                val openedSeriesBooks = slotSeriesBooks
                val openedSeriesKey = activeSeriesKey

            val activeSliceItemCount = when (selectedTab) {
                HomeTab.FEED -> if (isShowingFeedDirectory) feedDirectoryRows.size else slotActiveFeedItems.size
                HomeTab.LATER -> activeArticles.size
                HomeTab.BOOKS -> activeBookLibraryItems.size
            }
            val currentListIsEmpty = activeSliceItemCount == 0
            val showBottomSyncBanner = isTabConfigured && shouldShowHomeSyncBanner(
                isListEmpty = currentListIsEmpty,
                progress = displayedSyncProgress,
                elapsedMs = syncElapsedMs,
                routineBannerLatched = routineBannerLatched,
            )
            LaunchedEffect(showBottomSyncBanner, displayedSyncProgress.isInitialSync) {
                if (showBottomSyncBanner && !displayedSyncProgress.isInitialSync) {
                    routineBannerLatched = true
                }
            }
            val isRefreshingIndicator = isTabSyncing && !showBottomSyncBanner

            val activeFeedSlice = when {
                isShowingFeedDirectory -> HomeSlice.FEED_DIRECTORY
                feedFilter == FeedFilter.UNSEEN -> HomeSlice.FEED_UNSEEN
                else -> HomeSlice.FEED_SEEN
            }
            val feedScrollResetKey = when {
                isShowingFeedDirectory -> feedDirectoryScrollResetGeneration
                feedFilter == FeedFilter.UNSEEN -> feedUnseenScrollResetGeneration
                else -> 0
            }
            val activeArticleSlice = when (articleFilter) {
                ArticleFilter.LATER -> HomeSlice.LATER
                ArticleFilter.ARCHIVE -> HomeSlice.ARCHIVE
            }
            val activeBookSlice = if (isInsideSeriesStack) HomeSlice.BOOKS_SERIES else HomeSlice.BOOKS
            val activeBookResetKey = if (isInsideSeriesStack) {
                seriesBooksScrollResetGeneration
            } else {
                booksScrollResetGeneration
            }
            val isBooksGridScrollable = selectedTab == HomeTab.BOOKS && bookViewMode.isGrid

            val activeListState: LazyListState? = if (nonEInkMode && !currentListIsEmpty && !isBooksGridScrollable) {
                when (selectedTab) {
                    HomeTab.FEED -> if (isShowingFeedDirectory) {
                        key(selectedTab, HomeSlice.FEED_DIRECTORY, feedDirectoryScrollResetGeneration) {
                            rememberPersistedHomeListState(
                                slice = HomeSlice.FEED_DIRECTORY,
                                itemCount = feedDirectoryRows.size,
                                resetKey = feedDirectoryScrollResetGeneration,
                                getScrollPosition = getHomeScrollPosition,
                                getScrollGeneration = getHomeScrollGeneration,
                                onSaveScrollPosition = onSaveHomeScrollPosition,
                            )
                        }
                    } else {
                        key(selectedTab, activeFeedNavDest, feedFilter, feedScrollResetKey) {
                            rememberPersistedHomeListState(
                                slice = activeFeedSlice,
                                itemCount = slotActiveFeedItems.size,
                                resetKey = feedScrollResetKey,
                                getScrollPosition = getHomeScrollPosition,
                                getScrollGeneration = getHomeScrollGeneration,
                                onSaveScrollPosition = onSaveHomeScrollPosition,
                            )
                        }
                    }

                    HomeTab.LATER -> key(selectedTab, articleFilter) {
                        rememberPersistedHomeListState(
                            slice = activeArticleSlice,
                            itemCount = activeArticles.size,
                            resetKey = 0,
                            getScrollPosition = getHomeScrollPosition,
                            getScrollGeneration = getHomeScrollGeneration,
                            onSaveScrollPosition = onSaveHomeScrollPosition,
                        )
                    }

                    HomeTab.BOOKS -> key(selectedTab, activeBookSlice, openedSeriesKey, bookViewMode, activeBookResetKey) {
                        rememberPersistedHomeListState(
                            slice = activeBookSlice,
                            itemCount = activeBookLibraryItems.size,
                            resetKey = activeBookResetKey,
                            getScrollPosition = getHomeScrollPosition,
                            getScrollGeneration = getHomeScrollGeneration,
                            onSaveScrollPosition = onSaveHomeScrollPosition,
                        )
                    }
                }
            } else {
                null
            }
            val activeGridState: LazyGridState? = if (nonEInkMode && !currentListIsEmpty && isBooksGridScrollable) {
                key(selectedTab, activeBookSlice, openedSeriesKey, bookViewMode, activeBookResetKey) {
                    rememberPersistedHomeGridState(
                        slice = activeBookSlice,
                        itemCount = activeBookLibraryItems.size,
                        resetKey = activeBookResetKey,
                        getScrollPosition = getHomeScrollPosition,
                        getScrollGeneration = getHomeScrollGeneration,
                        onSaveScrollPosition = onSaveHomeScrollPosition,
                    )
                }
            } else {
                null
            }
            val activeScrollState: Any? = activeListState ?: activeGridState
            val activeCanScroll = remember(activeScrollState) {
                derivedStateOf {
                    when (activeScrollState) {
                        is LazyListState -> activeScrollState.canScrollForward || activeScrollState.canScrollBackward
                        is LazyGridState -> activeScrollState.canScrollForward || activeScrollState.canScrollBackward
                        else -> false
                    }
                }
            }.value
            val useScrollableList = isTabConfigured && nonEInkMode && !currentListIsEmpty
            val showErrorBanner = isTabConfigured && tabNeedsReauth
            val activeIsNearTopState = remember(activeScrollState) {
                derivedStateOf {
                    when (activeScrollState) {
                        is LazyListState -> activeScrollState.isExposingTopContentPadding()
                        is LazyGridState -> activeScrollState.isExposingTopContentPadding()
                        else -> true
                    }
                }
            }
            val barCollapseState = rememberEInkScrollBarCollapseState(
                enabled = useScrollableList,
                lockExpanded = !isTabConfigured ||
                    pickerState.activePicker != null ||
                    showBottomSyncBanner ||
                    selectedBookForDetails != null ||
                    showBooksSortSheet ||
                    showFeedSortSheet ||
                    feedMarkReadConfirm != null ||
                    feedManageSheet != null ||
                    inlineActionState.isAnyActive,
                canScroll = activeCanScroll,
                isNearTop = { activeIsNearTopState.value },
                resetKey = listOf(
                    selectedTab,
                    feedFilter,
                    activeFeedNavDest,
                    articleFilter,
                    openedSeriesKey,
                    bookViewMode,
                    activeSliceItemCount == 0,
                    isTabConfigured,
                ),
            )
            val activeInlineItemKeys = remember(
                selectedTab,
                isShowingFeedDirectory,
                feedDirectoryRows,
                slotActiveFeedItems,
                activeArticles,
            ) {
                when (selectedTab) {
                    HomeTab.FEED -> if (isShowingFeedDirectory) {
                        feedDirectoryRows.mapTo(HashSet(feedDirectoryRows.size)) { it.stableKey }
                    } else {
                        slotActiveFeedItems.mapTo(HashSet(slotActiveFeedItems.size)) { it.id }
                    }
                    HomeTab.LATER -> activeArticles.mapTo(HashSet(activeArticles.size)) { it.id }
                    HomeTab.BOOKS -> emptySet()
                }
            }
            var lastInlineResetKey by remember {
                mutableStateOf(listOf(selectedTab, feedFilter, activeFeedNavDest, articleFilter, activePage, nonEInkMode))
            }
            LaunchedEffect(selectedTab, feedFilter, activeFeedNavDest, articleFilter, activePage, nonEInkMode) {
                val currentKey = listOf(selectedTab, feedFilter, activeFeedNavDest, articleFilter, activePage, nonEInkMode)
                if (currentKey != lastInlineResetKey) {
                    lastInlineResetKey = currentKey
                    inlineActionState.dismiss()
                }
            }
            LaunchedEffect(activeListState) {
                val listState = activeListState ?: return@LaunchedEffect
                snapshotFlow { listState.isScrollInProgress }
                    .distinctUntilChanged()
                    .collect { scrolling ->
                        if (scrolling) {
                            inlineActionState.dismiss()
                        }
                    }
            }
            LaunchedEffect(selectedTab, activeInlineItemKeys) {
                val activeKey = inlineActionState.activeKey
                if (activeKey != null && activeKey !in activeInlineItemKeys) {
                    inlineActionState.dismiss()
                }
            }

            var bottomBarHeightPx by remember { mutableIntStateOf(0) }

            EInkCollapsibleChromeLayout(
                overlayBars = useScrollableList,
                collapseFraction = { barCollapseState.collapseFraction },
                modifier = Modifier
                    .fillMaxSize()
                    .nestedScroll(barCollapseState.nestedScrollConnection),
                topBar = {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .background(colors.background),
                    ) {
                        HomeTopHeaderBar(
                            isTabConfigured = isTabConfigured,
                            activeTabSlot = activeTabSlot,
                            selectedTab = selectedTab,
                            feedFilter = feedFilter,
                            articleFilter = articleFilter,
                            feedUnseenArticles = slotFeedUnseen,
                            feedSeenArticles = slotFeedSeen,
                            sessionSeenIds = sessionSeenIds,
                            isShowingFeedDirectory = isShowingFeedDirectory,
                            isInsidePushedFeedList = isInsidePushedFeedList,
                            activeFeedDestinationTitle = slotFeedTitle,
                            feedHideReadFeeds = feedHideReadFeeds,
                            showFeedSortSheet = showFeedSortSheet,
                            feedCapabilities = feedCapabilities,
                            isInsideSeriesStack = isInsideSeriesStack,
                            openedSeriesBooks = openedSeriesBooks,
                            bookShelfFilter = bookShelfFilter,
                            bookShelfCounts = bookShelfCounts,
                            showBooksSortSheet = showBooksSortSheet,
                            nonEInkMode = nonEInkMode,
                            activePage = activePage,
                            activeTotalPages = activeTotalPages,
                            useEqualToggleWeights = useEqualToggleWeights,
                            topBarHorizPadDp = topBarHorizPadDp,
                            pickerState = pickerState,
                            onSelectFeedFilter = {
                                inlineActionState.dismiss()
                                onSelectFeedFilter(it)
                            },
                            onNavigateBackToFeedDirectory = {
                                inlineActionState.dismiss()
                                onNavigateBackToFeedDirectory()
                            },
                            onToggleFeedHideReadFeeds = {
                                inlineActionState.dismiss()
                                onToggleFeedHideReadFeeds()
                            },
                            onOpenAddFeedOrFolder = {
                                inlineActionState.dismiss()
                                onOpenAddFeedOrFolder()
                            },
                            onSetFeedSortSheetVisible = { visible ->
                                inlineActionState.dismiss()
                                onSetFeedSortSheetVisible(visible)
                            },
                            onSelectArticleFilter = {
                                inlineActionState.dismiss()
                                onSelectArticleFilter(it)
                            },
                            onCloseSeriesStack = onCloseSeriesStack,
                            onSelectBookShelfFilter = onSelectBookShelfFilter,
                            onSetBooksSortSheetVisible = onSetBooksSortSheetVisible,
                            onResetPageToZero = {
                                inlineActionState.dismiss()
                                onResetPageToZero()
                            },
                            onOpenSettings = {
                                inlineActionState.dismiss()
                                onOpenSettings()
                            },
                        )
                        if (showErrorBanner) {
                            HomeTabErrorBanner(
                                message = tabSyncError?.takeIf { it.isNotBlank() }
                                    ?: "${activeProviderLabel ?: activeTabSlot.label} sign-in required.",
                                needsReauth = tabNeedsReauth,
                                horizontalPadding = rowHorizPadDp,
                                onReauth = reauthAction,
                            )
                        }
                    }
                },
                bottomBar = {
                    val bottomTabs = remember {
                        listOf(
                            EInkBottomTabItem(
                                key = HomeTab.FEED,
                                label = "Feed",
                                icon = { color, mod -> FeedGlyph(color = color, modifier = mod) },
                            ),
                            EInkBottomTabItem(
                                key = HomeTab.LATER,
                                label = "Saved",
                                icon = { color, mod -> LaterBookmarkGlyph(color = color, modifier = mod) },
                            ),
                            EInkBottomTabItem(
                                key = HomeTab.BOOKS,
                                label = "Books",
                                icon = { color, mod -> BooksGlyph(color = color, modifier = mod) },
                            ),
                        )
                    }
                    EInkBottomTabBar(
                        tabs = bottomTabs,
                        selectedKey = selectedTab,
                        onSelectTab = {
                            inlineActionState.dismiss()
                            onSelectTab(it)
                        },
                        topDividerThickness = EInkTheme.style.barDividerWidth,
                        modifier = Modifier.onSizeChanged { bottomBarHeightPx = it.height },
                    )
                },
            ) { chromePadding, visibleTopBarBottomPx ->
                val chromeDensity = LocalDensity.current
                if (activeNavKey == currentPushNavKey) {
                    val bottomChromeDp = if (useScrollableList) {
                        chromePadding.calculateBottomPadding()
                    } else {
                        with(chromeDensity) { bottomBarHeightPx.toDp() }
                    }
                    toastBottomPadDp = bottomChromeDp + if (showBottomSyncBanner) 68.dp else 12.dp
                }
                BoxWithConstraints(modifier = Modifier.fillMaxSize()) {
                    val density = LocalDensity.current
                    val viewportHeightDp = maxHeight
                    val effectiveBookGridWidthDp = (maxWidth.value - expandedOuterHorizPadDp.value * 2f).coerceAtLeast(0f)
                    val bookScrollColumns = computeScrollableBookColumns(effectiveBookGridWidthDp, bookViewMode)
                    val chromeVerticalDp =
                        chromePadding.calculateTopPadding().value + chromePadding.calculateBottomPadding().value
                    val activeArticleTab = if (
                        isTabConfigured &&
                            ((selectedTab == HomeTab.FEED && !isShowingFeedDirectory) || selectedTab == HomeTab.LATER)
                    ) {
                        selectedTab
                    } else {
                        null
                    }
                    val measuredArticlesPerPage = if (activeArticleTab != null && maxHeight.value > 0f) {
                        computeArticleItemsPerPage(
                            availableHeightDp = (maxHeight.value - chromeVerticalDp).coerceAtLeast(0f),
                            fontScale = density.fontScale,
                        )
                    } else {
                        null
                    }
                    LaunchedEffect(activeArticleTab, measuredArticlesPerPage) {
                        val measured = measuredArticlesPerPage ?: return@LaunchedEffect
                        when (activeArticleTab) {
                            HomeTab.FEED -> latestOnFeedArticlesPerPageChange(measured)
                            HomeTab.LATER -> latestOnLaterArticlesPerPageChange(measured)
                            else -> Unit
                        }
                    }
                    val measuredDirectoryRowsPerPage = if (isShowingFeedDirectory && maxHeight.value > 0f) {
                        computeFeedDirectoryRowsPerPage(
                            availableHeightDp = (maxHeight.value - chromeVerticalDp).coerceAtLeast(0f),
                            fontScale = density.fontScale,
                        )
                    } else {
                        null
                    }
                    LaunchedEffect(isShowingFeedDirectory, measuredDirectoryRowsPerPage) {
                        val measured = measuredDirectoryRowsPerPage ?: return@LaunchedEffect
                        latestOnFeedDirectoryRowsPerPageChange(measured)
                    }

                    Box(
                        modifier = Modifier
                            .fillMaxSize()
                            .then(
                                if (!isTabConfigured || useScrollableList) {
                                    Modifier
                                } else {
                                    Modifier.eInkVerticalSwipe(
                                        threshold = 56.dp,
                                        onSwipeDown = {
                                            inlineActionState.dismiss()
                                            if (!nonEInkMode) {
                                                refreshToastTrigger++
                                            }
                                            onSyncNow()
                                        },
                                    )
                                },
                            ),
                    ) {
                        if (!isTabConfigured) {
                            UnconfiguredTabOnboarding(
                                tab = activeTabSlot,
                                descriptors = allDescriptors.filter { activeTabSlot in it.supportedTabs },
                                accounts = accountSnapshot.accounts,
                                horizontalPadding = rowHorizPadDp,
                                onUseAccountForTab = onUseAccountForTab,
                                onConnectProvider = onConnectProvider,
                                onReauthAccount = onReauthAccount,
                            )
                        } else {
                        when (selectedTab) {
                            HomeTab.FEED -> {
                                if (isShowingFeedDirectory) {
                                    HomeFeedDirectoryBody(
                                        rows = feedDirectoryRows,
                                        activePage = activePage,
                                        rowsPerPage = effectiveFeedDirectoryRowsPerPage,
                                        supportsFeedManagement = feedCapabilities.supportsFeedManagement,
                                        providerId = activeAccount?.provider?.id.orEmpty(),
                                        tabNeedsReauth = tabNeedsReauth,
                                        activeProviderLabel = activeProviderLabel,
                                        activeTabSlot = activeTabSlot,
                                        isTabSyncing = isTabSyncing,
                                        displayedSyncProgress = displayedSyncProgress,
                                        activeSyncingMessage = activeSyncingMessage,
                                        nonEInkMode = nonEInkMode,
                                        activeListState = activeListState,
                                        scrollResetKey = feedDirectoryScrollResetGeneration,
                                        chromePadding = chromePadding,
                                        isRefreshingIndicator = isRefreshingIndicator,
                                        visibleTopBarBottomPx = visibleTopBarBottomPx,
                                        rowHorizPadDp = rowHorizPadDp,
                                        isScreenInteractive = isScreenInteractive,
                                        faviconCacheVersion = faviconCacheVersion,
                                        inlineActionState = inlineActionState,
                                        peekCachedSubscriptionFavicon = peekCachedSubscriptionFavicon,
                                        loadSubscriptionFaviconBitmap = loadSubscriptionFaviconBitmap,
                                        loadSubscriptionFaviconsForPage = loadSubscriptionFaviconsForPage,
                                        onPageChange = onFeedDirectoryPageChange,
                                        onSyncNow = onSyncNow,
                                        onOpenDestination = onOpenFeedDestination,
                                        onToggleFolderExpanded = onToggleFeedFolderExpanded,
                                        onRequestMarkScopeRead = onRequestMarkDirectoryScopeRead,
                                        onEditFeed = onOpenEditFeedSheet,
                                        onEditFolder = onOpenEditFolderSheet,
                                    )
                                } else {
                                    HomeFeedTabBody(
                                        feedFilter = feedFilter,
                                        feedAutoMarkRead = feedAutoMarkRead,
                                        activeFeedItems = slotActiveFeedItems,
                                        activePage = activePage,
                                        effectiveFeedArticlesPerPage = effectiveFeedArticlesPerPage,
                                        tabNeedsReauth = tabNeedsReauth,
                                        activeProviderLabel = activeProviderLabel,
                                        activeTabSlot = activeTabSlot,
                                        isTabSyncing = isTabSyncing,
                                        displayedSyncProgress = displayedSyncProgress,
                                        activeSyncingMessage = activeSyncingMessage,
                                        nonEInkMode = nonEInkMode,
                                        activeListState = activeListState,
                                        feedScrollResetKey = feedScrollResetKey,
                                        sessionSeenIds = sessionSeenIds,
                                        chromePadding = chromePadding,
                                        viewportHeightDp = viewportHeightDp,
                                        isRefreshingIndicator = isRefreshingIndicator,
                                        visibleTopBarBottomPx = visibleTopBarBottomPx,
                                        isLoadingMoreFeed = isLoadingMoreFeed,
                                        activeDownloads = activeDownloads,
                                        articleCharsPerMinute = articleCharsPerMinute,
                                        relativeTimeNowMs = relativeTimeNowMs,
                                        rowHorizPadDp = rowHorizPadDp,
                                        isScreenInteractive = isScreenInteractive,
                                        faviconCacheVersion = faviconCacheVersion,
                                        inlineActionState = inlineActionState,
                                        peekCachedFavicon = peekCachedFavicon,
                                        loadFaviconBitmap = loadFaviconBitmap,
                                        loadFaviconsForPage = loadFaviconsForPage,
                                        onFeedUnseenPageChange = onFeedUnseenPageChange,
                                        onFeedSeenPageChange = onFeedSeenPageChange,
                                        onAdvancePastFinalFeedUnseenPage = onAdvancePastFinalFeedUnseenPage,
                                        onAdvancePastFinalFeedSeenPage = onAdvancePastFinalFeedSeenPage,
                                        onMarkFeedArticlesSeenOnScroll = onMarkFeedArticlesSeenOnScroll,
                                        onMarkAllFeedUnseenSeen = onMarkAllFeedUnseenSeen,
                                        onSyncNow = onSyncNow,
                                        onOpenDocument = onOpenDocument,
                                        onToggleFeedSeen = onToggleFeedSeen,
                                        onSaveFeedToLater = onSaveFeedToLater,
                                    )
                                }
                            }

                            HomeTab.LATER -> {
                                HomeLaterTabBody(
                                    articleFilter = articleFilter,
                                    activeArticles = activeArticles,
                                    activePage = activePage,
                                    effectiveLaterArticlesPerPage = effectiveLaterArticlesPerPage,
                                    tabNeedsReauth = tabNeedsReauth,
                                    activeProviderLabel = activeProviderLabel,
                                    activeTabSlot = activeTabSlot,
                                    continueReadingLaterArticle = continueReadingLaterArticle,
                                    isTabSyncing = isTabSyncing,
                                    displayedSyncProgress = displayedSyncProgress,
                                    activeSyncingMessage = activeSyncingMessage,
                                    nonEInkMode = nonEInkMode,
                                    activeListState = activeListState,
                                    chromePadding = chromePadding,
                                    isRefreshingIndicator = isRefreshingIndicator,
                                    visibleTopBarBottomPx = visibleTopBarBottomPx,
                                    isLoadingMoreArchive = isLoadingMoreArchive,
                                    laterCapabilities = laterCapabilities,
                                    activeDownloads = activeDownloads,
                                    articleCharsPerMinute = articleCharsPerMinute,
                                    relativeTimeNowMs = relativeTimeNowMs,
                                    rowHorizPadDp = rowHorizPadDp,
                                    isScreenInteractive = isScreenInteractive,
                                    faviconCacheVersion = faviconCacheVersion,
                                    inlineActionState = inlineActionState,
                                    peekCachedFavicon = peekCachedFavicon,
                                    loadFaviconBitmap = loadFaviconBitmap,
                                    loadFaviconsForPage = loadFaviconsForPage,
                                    onLaterPageChange = onLaterPageChange,
                                    onArchivePageChange = onArchivePageChange,
                                    onAdvancePastFinalArchivePage = onAdvancePastFinalArchivePage,
                                    onSyncNow = onSyncNow,
                                    onOpenDocument = onOpenDocument,
                                    onToggleLaterArchive = onToggleLaterArchive,
                                    onToggleLaterFavorite = onToggleLaterFavorite,
                                )
                            }

                            HomeTab.BOOKS -> {
                                HomeBooksTabBody(
                                    books = books,
                                    activeBookLibraryItems = activeBookLibraryItems,
                                    activePage = activePage,
                                    booksPageSize = booksPageSize,
                                    bookShelfFilter = bookShelfFilter,
                                    bookViewMode = bookViewMode,
                                    isInsideSeriesStack = isInsideSeriesStack,
                                    openedSeriesKey = openedSeriesKey,
                                    continueReadingBook = continueReadingBook,
                                    tabNeedsReauth = tabNeedsReauth,
                                    activeProviderLabel = activeProviderLabel,
                                    activeTabSlot = activeTabSlot,
                                    isTabSyncing = isTabSyncing,
                                    displayedSyncProgress = displayedSyncProgress,
                                    activeSyncingMessage = activeSyncingMessage,
                                    nonEInkMode = nonEInkMode,
                                    activeListState = activeListState,
                                    activeGridState = activeGridState,
                                    activeBookSlice = activeBookSlice,
                                    activeBookResetKey = activeBookResetKey,
                                    chromePadding = chromePadding,
                                    topBarHorizPadDp = topBarHorizPadDp,
                                    expandedOuterHorizPadDp = expandedOuterHorizPadDp,
                                    rowHorizPadDp = rowHorizPadDp,
                                    bookScrollColumns = bookScrollColumns,
                                    isRefreshingIndicator = isRefreshingIndicator,
                                    visibleTopBarBottomPx = visibleTopBarBottomPx,
                                    activeDownloads = activeDownloads,
                                    onBooksPageChange = onBooksPageChange,
                                    onSeriesBooksPageChange = onSeriesBooksPageChange,
                                    onSyncNow = onSyncNow,
                                    onOpenDocument = onOpenDocument,
                                    onOpenSeriesStack = onOpenSeriesStack,
                                    onOpenBookDetails = onOpenBookDetails,
                                    peekCachedCover = peekCachedCover,
                                    loadCoverBitmap = loadCoverBitmap,
                                )
                            }
                        }
                        }

                        if (showBottomSyncBanner) {
                            HomeSyncProgressBanner(
                                progress = displayedSyncProgress,
                                horizontalPadding = rowHorizPadDp,
                                modifier = Modifier
                                    .align(Alignment.BottomCenter)
                                    .padding(bottom = chromePadding.calculateBottomPadding()),
                            )
                        }
                    }
                }
            }
            }

            val activeHomeToast = homeToastMessage ?: if (!nonEInkMode && showRefreshingToast) {
                "Refreshing…"
            } else {
                null
            }
            EInkToastHost(
                message = activeHomeToast,
                modifier = Modifier
                    .align(Alignment.BottomCenter)
                    .padding(horizontal = rowHorizPadDp)
                    .padding(bottom = toastBottomPadDp),
            )

        EInkAnimatedBottomSheet(
            visible = selectedTab == HomeTab.FEED && showFeedSortSheet,
            onDismiss = { onSetFeedSortSheetVisible(false) },
        ) {
            FeedSortAndOptionsSheet(
                sortOrder = feedSortOrder,
                autoMarkRead = feedAutoMarkRead,
                onSelectSortOrder = onSelectFeedSortOrder,
                onSetAutoMarkRead = onSetFeedAutoMarkRead,
                onDismiss = { onSetFeedSortSheetVisible(false) },
                hostedInSheet = true,
            )
        }

        val activeMarkReadConfirm = if (selectedTab == HomeTab.FEED) feedMarkReadConfirm else null
        EInkAnimatedBottomSheet(
            value = activeMarkReadConfirm,
            onDismiss = onDismissMarkDirectoryScopeRead,
        ) { target ->
            FeedMarkReadConfirmSheet(
                target = target,
                onConfirm = onConfirmMarkDirectoryScopeRead,
                onDismiss = onDismissMarkDirectoryScopeRead,
                hostedInSheet = true,
            )
        }

        val activeFeedManageSheet = if (selectedTab == HomeTab.FEED) feedManageSheet else null
        EInkAnimatedBottomSheet(
            value = activeFeedManageSheet,
            onDismiss = onDismissFeedManageSheet,
        ) { sheet ->
            FeedManageSheet(
                sheet = sheet,
                folders = feedFolders,
                capabilities = feedCapabilities,
                onOpenAddFeed = onOpenAddFeedSheet,
                onOpenCreateFolder = onOpenCreateFolderSheet,
                onUpdateSheet = onUpdateFeedManageSheet,
                onSubmitAddFeed = onSubmitAddFeed,
                onSubmitCreateFolder = onSubmitCreateFolder,
                onSubmitEditFeed = onSubmitEditFeed,
                onSubmitUnsubscribeFeed = onSubmitUnsubscribeFeed,
                onSubmitRenameFolder = onSubmitRenameFolder,
                onSubmitDeleteFolder = onSubmitDeleteFolder,
                onDismiss = onDismissFeedManageSheet,
                hostedInSheet = true,
            )
        }

        EInkAnimatedBottomSheet(
            visible = selectedTab == HomeTab.BOOKS && showBooksSortSheet && !isInsideSeriesStack,
            onDismiss = { onSetBooksSortSheetVisible(false) },
        ) {
            BooksSortAndViewSheet(
                sortOption = bookSortOption,
                viewMode = bookViewMode,
                pinReadingFirst = bookPinReadingFirst,
                stackSeries = bookStackSeries,
                onSelectSortOption = onSelectBookSortOption,
                onSelectViewMode = onSelectBookViewMode,
                onSetPinReadingFirst = onSetBookPinReadingFirst,
                onSetStackSeries = onSetBookStackSeries,
                onDismiss = { onSetBooksSortSheetVisible(false) },
                hostedInSheet = true,
            )
        }

        val activeDetailsBook = if (selectedTab == HomeTab.BOOKS) selectedBookForDetails else null
        var detailsOpenedFromSeriesKey by remember { mutableStateOf(seriesNavKey) }
        if (activeDetailsBook != null) {
            detailsOpenedFromSeriesKey = seriesNavKey
        }
        EInkAnimatedBottomSheet(
            value = activeDetailsBook,
            onDismiss = onCloseBookDetails,
        ) { detailsBook ->
            val detailsSeriesKey = BookLibraryOrganizer.normalizeSeriesKey(detailsBook.seriesName)
            val detailsSeriesCount = if (detailsBook.isBook && detailsSeriesKey.isNotEmpty()) {
                seriesCountsByKey[detailsSeriesKey] ?: 0
            } else {
                0
            }
            BookDetailsSheet(
                book = detailsBook,
                isDownloading = detailsBook.id in activeDownloads,
                onSetStatus = onSetBookStatus,
                onToggleFavorite = onToggleBookFavorite,
                onOpenBook = { bookToOpen ->
                    onCloseBookDetails()
                    onOpenDocument(bookToOpen)
                },
                onDownloadBook = onDownloadBook,
                onRemoveDownload = onRemoveBookDownload,
                onDismiss = onCloseBookDetails,
                hostedInSheet = true,
                seriesBookCount = detailsSeriesCount,
                onOpenSeries = if (detailsSeriesCount >= 2 && detailsOpenedFromSeriesKey != detailsSeriesKey) {
                    {
                        if (activeDetailsBook != null) {
                            onCloseBookDetails()
                            onOpenSeriesStack(detailsSeriesKey)
                        }
                    }
                } else {
                    null
                },
                xrayBookState = selectedBookXRayState?.takeIf { it.docId == detailsBook.id },
                xrayHasApiKey = xrayHasApiKey,
                onPrepareOrResumeXRay = onPrepareOrResumeXRay,
                onIndexFullBookXRay = onIndexFullBookXRay,
                onPauseXRay = onPauseXRay,
                onOpenXRayConfig = onOpenXRayConfig?.let { openCfg ->
                    {
                        onCloseBookDetails()
                        openCfg()
                    }
                },
                isOnline = isOnline,
                isUnmeteredWifi = isUnmeteredWifi,
                onIndexNowOnMetered = onIndexNowOnMeteredXRay,
            )
        }

        val cellularDocId = xrayCellularConfirmDocId
        if (cellularDocId != null &&
            activeDetailsBook?.id == cellularDocId &&
            onConfirmXRayCellular != null &&
            onDismissXRayCellularConfirm != null
        ) {
            XRayCellularConfirmDialog(
                onUseCellular = { onConfirmXRayCellular(cellularDocId, true) },
                onQueueWifiOnly = { onConfirmXRayCellular(cellularDocId, false) },
                onCancel = onDismissXRayCellularConfirm,
                isFullBook = xrayCellularConfirmIsFullBook,
            )
        }
    }
    }
}
