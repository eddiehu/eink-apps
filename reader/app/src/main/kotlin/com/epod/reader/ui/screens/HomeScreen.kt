package com.epod.reader.ui.screens

import android.graphics.Bitmap
import android.os.SystemClock
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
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
import com.epod.eink.ui.components.EInkButton
import com.epod.eink.ui.components.EInkCollapsibleChromeLayout
import com.epod.eink.ui.components.EInkDivider
import com.epod.eink.ui.components.EInkInlineActionState
import com.epod.eink.ui.components.EInkPickerHost
import com.epod.eink.ui.components.EInkPushNavigationHost
import com.epod.eink.ui.components.EInkScrollableGrid
import com.epod.eink.ui.components.EInkScrollableList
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
import com.epod.reader.data.BookLibraryItem
import com.epod.reader.data.BookLibraryOrganizer
import com.epod.reader.data.BookShelfFilter
import com.epod.reader.data.BookSortOption
import com.epod.reader.data.BookStatus
import com.epod.reader.data.BookViewMode
import com.epod.reader.data.FaviconBitmap
import com.epod.reader.data.HomeTabKey
import com.epod.reader.data.ReaderDocumentEntity
import com.epod.reader.data.ReadingPaceTracker
import com.epod.reader.data.SyncProgress
import com.epod.reader.data.TabSyncStatus
import com.epod.reader.data.XRayBookStateEntity
import com.epod.reader.ui.ArticleFilter
import com.epod.reader.ui.FeedFilter
import com.epod.reader.ui.HomePaginationHelper
import com.epod.reader.ui.HomeScrollPosition
import com.epod.reader.ui.HomeSlice
import com.epod.reader.ui.HomeTab
import com.epod.reader.ui.ReaderViewModel
import com.epod.reader.ui.components.EInkFormatters
import com.epod.reader.ui.toTabSlot
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.isActive

private const val SYNC_PROGRESS_POLL_INTERVAL_MS = 5_000L

@Composable
fun HomeScreen(
    selectedTab: HomeTab,
    feedFilter: FeedFilter = FeedFilter.UNSEEN,
    articleFilter: ArticleFilter,
    feedUnseenArticles: List<ReaderDocumentEntity> = emptyList(),
    feedSeenArticles: List<ReaderDocumentEntity> = emptyList(),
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
    val seriesNavKey = if (selectedTab == HomeTab.BOOKS) openedSeriesKey else null
    val seriesCountsByKey = remember(books) { BookLibraryOrganizer.computeSeriesCounts(books) }
    var retainedSeriesBooks by remember { mutableStateOf(openedSeriesBooks) }
    if (seriesNavKey != null) {
        retainedSeriesBooks = openedSeriesBooks
    }
    val booksPageSize = HomePaginationHelper.booksPageSize(bookViewMode)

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
    LaunchedEffect(selectedTab, showBooksSortSheet, openedSeriesKey, selectedBookForDetails) {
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

            EInkPushNavigationHost(
                currentKey = seriesNavKey,
                parentKey = { null },
                isRootKey = { it == null },
                onBack = onCloseSeriesStack,
                swipeBackEnabled = !showBooksSortSheet && selectedBookForDetails == null,
                modifier = Modifier.fillMaxSize(),
            ) { activeSeriesKey ->
                val isInsideSeriesStack = selectedTab == HomeTab.BOOKS && activeSeriesKey != null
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
                    HomeTab.FEED -> currentFeedPage.coerceIn(0, feedTotalPages - 1) to feedTotalPages
                    HomeTab.LATER -> currentArticlePage.coerceIn(0, articlesTotalPages - 1) to articlesTotalPages
                    HomeTab.BOOKS -> currentBooksPage.coerceIn(0, booksTotalPages - 1) to booksTotalPages
                }
                val openedSeriesBooks = slotSeriesBooks
                val openedSeriesKey = activeSeriesKey

            val activeSliceItemCount = when (selectedTab) {
                HomeTab.FEED -> activeFeedItems.size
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

            val activeFeedSlice = when (feedFilter) {
                FeedFilter.UNSEEN -> HomeSlice.FEED_UNSEEN
                FeedFilter.SEEN -> HomeSlice.FEED_SEEN
            }
            val feedScrollResetKey = if (feedFilter == FeedFilter.UNSEEN) {
                feedUnseenScrollResetGeneration
            } else {
                0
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
            val isBooksGridScrollable = selectedTab == HomeTab.BOOKS && bookViewMode == BookViewMode.GRID

            val activeListState: LazyListState? = if (nonEInkMode && !currentListIsEmpty && !isBooksGridScrollable) {
                when (selectedTab) {
                    HomeTab.FEED -> key(selectedTab, feedFilter, feedScrollResetKey) {
                        rememberPersistedHomeListState(
                            slice = activeFeedSlice,
                            itemCount = activeFeedItems.size,
                            resetKey = feedScrollResetKey,
                            getScrollPosition = getHomeScrollPosition,
                            getScrollGeneration = getHomeScrollGeneration,
                            onSaveScrollPosition = onSaveHomeScrollPosition,
                        )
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
                    inlineActionState.isAnyActive,
                canScroll = activeCanScroll,
                isNearTop = { activeIsNearTopState.value },
                resetKey = listOf(
                    selectedTab,
                    feedFilter,
                    articleFilter,
                    openedSeriesKey,
                    bookViewMode,
                    activeSliceItemCount == 0,
                    isTabConfigured,
                ),
            )
            val activeInlineItemKeys = remember(selectedTab, activeFeedItems, activeArticles) {
                when (selectedTab) {
                    HomeTab.FEED -> activeFeedItems.mapTo(HashSet(activeFeedItems.size)) { it.id }
                    HomeTab.LATER -> activeArticles.mapTo(HashSet(activeArticles.size)) { it.id }
                    HomeTab.BOOKS -> emptySet()
                }
            }
            var lastInlineResetKey by remember {
                mutableStateOf(listOf(selectedTab, feedFilter, articleFilter, activePage, nonEInkMode))
            }
            LaunchedEffect(selectedTab, feedFilter, articleFilter, activePage, nonEInkMode) {
                val currentKey = listOf(selectedTab, feedFilter, articleFilter, activePage, nonEInkMode)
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
                            feedUnseenArticles = feedUnseenArticles,
                            feedSeenArticles = feedSeenArticles,
                            sessionSeenIds = sessionSeenIds,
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
                if (activeSeriesKey == seriesNavKey) {
                    val bottomChromeDp = if (useScrollableList) {
                        chromePadding.calculateBottomPadding()
                    } else {
                        with(chromeDensity) { bottomBarHeightPx.toDp() }
                    }
                    toastBottomPadDp = bottomChromeDp + if (showBottomSyncBanner) 68.dp else 12.dp
                }
                BoxWithConstraints(modifier = Modifier.fillMaxSize()) {
                    val density = LocalDensity.current
                    val effectiveBookGridWidthDp = (maxWidth.value - expandedOuterHorizPadDp.value * 2f).coerceAtLeast(0f)
                    val bookScrollColumns = computeScrollableBookColumns(effectiveBookGridWidthDp)
                    val chromeVerticalDp =
                        chromePadding.calculateTopPadding().value + chromePadding.calculateBottomPadding().value
                    val activeArticleTab = if (
                        isTabConfigured && (selectedTab == HomeTab.FEED || selectedTab == HomeTab.LATER)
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
                                val onPageChange = when (feedFilter) {
                                    FeedFilter.UNSEEN -> onFeedUnseenPageChange
                                    FeedFilter.SEEN -> onFeedSeenPageChange
                                }
                                val swipePastEndHandler = when {
                                    feedFilter == FeedFilter.UNSEEN &&
                                        activeFeedItems.isNotEmpty() -> onAdvancePastFinalFeedUnseenPage
                                    feedFilter == FeedFilter.SEEN &&
                                        activeFeedItems.isNotEmpty() -> onAdvancePastFinalFeedSeenPage
                                    else -> null
                                }
                                val emptyMessage = when {
                                    tabNeedsReauth -> "${activeProviderLabel ?: activeTabSlot.label} sign-in required."
                                    feedFilter == FeedFilter.UNSEEN -> "All caught up.\nPull down to refresh."
                                    else -> "No seen feed items.\nPull down to refresh."
                                }
                                if (nonEInkMode) {
                                    if (activeFeedItems.isEmpty()) {
                                        HomeTabEmptyBody(
                                            isSyncing = isTabSyncing,
                                            syncProgress = displayedSyncProgress,
                                            syncingMessage = activeSyncingMessage,
                                            emptyMessage = emptyMessage,
                                        )
                                    } else {
                                        val scrollableNearEnd = if (feedFilter == FeedFilter.SEEN && !tabNeedsReauth) {
                                            onAdvancePastFinalFeedSeenPage
                                        } else {
                                            null
                                        }
                                        val listState = activeListState
                                        if (listState != null) {
                                            key(selectedTab, feedFilter, feedScrollResetKey) {
                                                if (feedFilter == FeedFilter.UNSEEN) {
                                                    val latestItems by rememberUpdatedState(activeFeedItems)
                                                    val latestSessionSeenIds by rememberUpdatedState(sessionSeenIds)
                                                    val latestOnMarkScrolledPast by rememberUpdatedState(onMarkFeedArticlesSeenOnScroll)
                                                    LaunchedEffect(listState) {
                                                        snapshotFlow { listState.firstVisibleItemIndex }
                                                            .distinctUntilChanged()
                                                            .collect { firstVisible ->
                                                                val toMark = HomePaginationHelper.feedUnseenScrolledPastIdsToMark(
                                                                    items = latestItems,
                                                                    firstVisibleItemIndex = firstVisible,
                                                                    sessionSeenIds = latestSessionSeenIds,
                                                                )
                                                                if (toMark.isNotEmpty()) {
                                                                    latestOnMarkScrolledPast(toMark)
                                                                }
                                                            }
                                                    }
                                                }
                                                val footerContent: (@Composable () -> Unit)? = if (feedFilter == FeedFilter.UNSEEN) {
                                                    {
                                                        Column(modifier = Modifier.fillMaxWidth()) {
                                                            EInkDivider(thickness = 1.dp)
                                                            Box(
                                                                modifier = Modifier
                                                                    .fillMaxWidth()
                                                                    .padding(horizontal = rowHorizPadDp, vertical = 14.dp),
                                                                contentAlignment = Alignment.Center,
                                                            ) {
                                                                EInkButton(
                                                                    text = "Mark All Seen",
                                                                    onClick = {
                                                                        inlineActionState.dismiss()
                                                                        onMarkAllFeedUnseenSeen()
                                                                    },
                                                                    minHeight = 36.dp,
                                                                    contentPadding = PaddingValues(horizontal = 16.dp, vertical = 6.dp),
                                                                )
                                                            }
                                                        }
                                                    }
                                                } else {
                                                    null
                                                }
                                                EInkScrollableList(
                                                    items = activeFeedItems,
                                                    state = listState,
                                                    contentPadding = chromePadding,
                                                    animateItems = true,
                                                    key = { _, doc -> doc.id },
                                                    onPullToRefresh = {
                                                        inlineActionState.dismiss()
                                                        onSyncNow()
                                                    },
                                                    isRefreshing = isRefreshingIndicator,
                                                    refreshBarTopOffsetPx = visibleTopBarBottomPx,
                                                    onNearEnd = scrollableNearEnd,
                                                    isLoadingMore = feedFilter == FeedFilter.SEEN && isLoadingMoreFeed,
                                                    footerContent = footerContent,
                                                    modifier = Modifier.fillMaxSize(),
                                                ) { _, doc ->
                                                    val isEffectivelySeen = doc.isSeen || doc.id in sessionSeenIds
                                                    val swipeActions = remember(doc, isEffectivelySeen) {
                                                        buildFeedSwipeActions(
                                                            isEffectivelySeen = isEffectivelySeen,
                                                            onToggleSeen = { latestOnToggleFeedSeen(doc) },
                                                            onSaveToLater = { latestOnSaveFeedToLater(doc) },
                                                        )
                                                    }
                                                    val onOpenDocClick = remember(doc) {
                                                        { latestOnOpenDocument(doc) }
                                                    }
                                                    ScrollableArticleRow(
                                                        doc = doc,
                                                        meta = EInkFormatters.formatFeedCardMeta(
                                                            doc = doc,
                                                            isDownloading = doc.id in activeDownloads,
                                                            charsPerMinute = articleCharsPerMinute,
                                                            nowEpochMs = relativeTimeNowMs,
                                                        ),
                                                        isSeenDisplay = isEffectivelySeen,
                                                        horizontalPadding = rowHorizPadDp,
                                                        nonEInkMode = nonEInkMode,
                                                        isScreenInteractive = isScreenInteractive,
                                                        faviconCacheVersion = faviconCacheVersion,
                                                        peekCachedFavicon = peekCachedFavicon,
                                                        loadFaviconBitmap = loadFaviconBitmap,
                                                        onOpenDocument = onOpenDocClick,
                                                        swipeActions = swipeActions,
                                                        modifier = Modifier.fillMaxWidth(),
                                                    )
                                                }
                                            }
                                        }
                                    }
                                } else {
                                    HomePagedTabBody(
                                        items = activeFeedItems,
                                        currentPage = activePage,
                                        pageSize = effectiveFeedArticlesPerPage,
                                        isSyncing = isTabSyncing,
                                        syncProgress = displayedSyncProgress,
                                        syncingMessage = activeSyncingMessage,
                                        emptyMessage = emptyMessage,
                                        onPageChange = onPageChange,
                                        onSwipePastEnd = swipePastEndHandler,
                                    ) { pageItems ->
                                        ArticleRowPage(
                                            items = pageItems,
                                            rowsPerPage = effectiveFeedArticlesPerPage,
                                            activeDownloads = activeDownloads,
                                            readingCharsPerMinute = articleCharsPerMinute,
                                            nowEpochMs = relativeTimeNowMs,
                                            metaFormatter = { d, isDl, cpm, nowMs ->
                                                EInkFormatters.formatFeedCardMeta(d, isDl, cpm, nowMs)
                                            },
                                            sessionSeenIds = sessionSeenIds,
                                            showSeenState = true,
                                            horizontalPadding = rowHorizPadDp,
                                            nonEInkMode = nonEInkMode,
                                            isScreenInteractive = isScreenInteractive,
                                            faviconCacheVersion = faviconCacheVersion,
                                            peekCachedFavicon = peekCachedFavicon,
                                            loadFaviconsForPage = loadFaviconsForPage,
                                            onOpenDocument = onOpenDocument,
                                            inlineActionState = inlineActionState,
                                            inlineActionsFor = { doc ->
                                                val isEffectivelySeen = doc.isSeen || doc.id in sessionSeenIds
                                                remember(doc, isEffectivelySeen) {
                                                    buildFeedInlineActions(
                                                        doc = doc,
                                                        isEffectivelySeen = isEffectivelySeen,
                                                        onToggleSeen = { latestOnToggleFeedSeen(doc) },
                                                        onSaveToLater = { latestOnSaveFeedToLater(doc) },
                                                    )
                                                }
                                            },
                                        )
                                    }
                                }
                            }

                            HomeTab.LATER -> {
                                val onPageChange = when (articleFilter) {
                                    ArticleFilter.LATER -> onLaterPageChange
                                    ArticleFilter.ARCHIVE -> onArchivePageChange
                                }
                                val swipePastEndHandler = if (
                                    articleFilter == ArticleFilter.ARCHIVE &&
                                    activeArticles.isNotEmpty()
                                ) {
                                    onAdvancePastFinalArchivePage
                                } else {
                                    null
                                }
                                val emptyMessage = when {
                                    tabNeedsReauth -> "${activeProviderLabel ?: activeTabSlot.label} sign-in required."
                                    articleFilter == ArticleFilter.LATER -> "No articles in Saved.\nPull down to refresh."
                                    else -> "Archive is empty.\nPull down to refresh."
                                }
                                val activeLaterContinueId = if (articleFilter == ArticleFilter.LATER) {
                                    continueReadingLaterArticle?.id
                                } else {
                                    null
                                }
                                if (nonEInkMode) {
                                    if (activeArticles.isEmpty()) {
                                        HomeTabEmptyBody(
                                            isSyncing = isTabSyncing,
                                            syncProgress = displayedSyncProgress,
                                            syncingMessage = activeSyncingMessage,
                                            emptyMessage = emptyMessage,
                                        )
                                    } else {
                                        val listState = activeListState
                                        if (listState != null) {
                                            key(selectedTab, articleFilter) {
                                                EInkScrollableList(
                                                    items = activeArticles,
                                                    state = listState,
                                                    contentPadding = chromePadding,
                                                    animateItems = true,
                                                    key = { _, doc -> doc.id },
                                                    onPullToRefresh = {
                                                        inlineActionState.dismiss()
                                                        onSyncNow()
                                                    },
                                                    isRefreshing = isRefreshingIndicator,
                                                    refreshBarTopOffsetPx = visibleTopBarBottomPx,
                                                    onNearEnd = if (!tabNeedsReauth) swipePastEndHandler else null,
                                                    isLoadingMore = articleFilter == ArticleFilter.ARCHIVE && isLoadingMoreArchive,
                                                    modifier = Modifier.fillMaxSize(),
                                                ) { _, doc ->
                                                    val swipeActions = remember(
                                                        doc,
                                                        laterCapabilities.supportsArchive,
                                                        laterCapabilities.supportsFavorites,
                                                    ) {
                                                        buildLaterSwipeActions(
                                                            doc = doc,
                                                            supportsArchive = laterCapabilities.supportsArchive,
                                                            supportsFavorites = laterCapabilities.supportsFavorites,
                                                            onToggleArchive = { latestOnToggleLaterArchive(doc) },
                                                            onToggleFavorite = { latestOnToggleLaterFavorite(doc) },
                                                        )
                                                    }
                                                    val onOpenDocClick = remember(doc) {
                                                        { latestOnOpenDocument(doc) }
                                                    }
                                                    ScrollableArticleRow(
                                                        doc = doc,
                                                        meta = EInkFormatters.formatArticleCardMeta(
                                                            doc = doc,
                                                            isDownloading = doc.id in activeDownloads,
                                                            charsPerMinute = articleCharsPerMinute,
                                                            nowEpochMs = relativeTimeNowMs,
                                                        ),
                                                        isSeenDisplay = false,
                                                        isContinueReading = doc.id == activeLaterContinueId,
                                                        isDownloading = doc.id in activeDownloads,
                                                        horizontalPadding = rowHorizPadDp,
                                                        nonEInkMode = nonEInkMode,
                                                        isScreenInteractive = isScreenInteractive,
                                                        faviconCacheVersion = faviconCacheVersion,
                                                        peekCachedFavicon = peekCachedFavicon,
                                                        loadFaviconBitmap = loadFaviconBitmap,
                                                        onOpenDocument = onOpenDocClick,
                                                        swipeActions = swipeActions,
                                                        modifier = Modifier.fillMaxWidth(),
                                                    )
                                                }
                                            }
                                        }
                                    }
                                } else {
                                    HomePagedTabBody(
                                        items = activeArticles,
                                        currentPage = activePage,
                                        pageSize = effectiveLaterArticlesPerPage,
                                        isSyncing = isTabSyncing,
                                        syncProgress = displayedSyncProgress,
                                        syncingMessage = activeSyncingMessage,
                                        emptyMessage = emptyMessage,
                                        onPageChange = onPageChange,
                                        onSwipePastEnd = swipePastEndHandler,
                                    ) { pageItems ->
                                        ArticleRowPage(
                                            items = pageItems,
                                            rowsPerPage = effectiveLaterArticlesPerPage,
                                            activeDownloads = activeDownloads,
                                            readingCharsPerMinute = articleCharsPerMinute,
                                            nowEpochMs = relativeTimeNowMs,
                                            metaFormatter = { d, isDl, cpm, nowMs ->
                                                EInkFormatters.formatArticleCardMeta(d, isDl, cpm, nowMs)
                                            },
                                            continueReadingDocId = activeLaterContinueId,
                                            showSeenState = false,
                                            horizontalPadding = rowHorizPadDp,
                                            nonEInkMode = nonEInkMode,
                                            isScreenInteractive = isScreenInteractive,
                                            faviconCacheVersion = faviconCacheVersion,
                                            peekCachedFavicon = peekCachedFavicon,
                                            loadFaviconsForPage = loadFaviconsForPage,
                                            onOpenDocument = onOpenDocument,
                                            inlineActionState = inlineActionState,
                                            inlineActionsFor = { doc ->
                                                remember(
                                                    doc,
                                                    laterCapabilities.supportsArchive,
                                                    laterCapabilities.supportsFavorites,
                                                ) {
                                                    buildLaterInlineActions(
                                                        doc = doc,
                                                        supportsArchive = laterCapabilities.supportsArchive,
                                                        supportsFavorites = laterCapabilities.supportsFavorites,
                                                        onToggleArchive = { latestOnToggleLaterArchive(doc) },
                                                        onToggleFavorite = { latestOnToggleLaterFavorite(doc) },
                                                    )
                                                }
                                            },
                                        )
                                    }
                                }
                            }

                            HomeTab.BOOKS -> {
                                val emptyMessage = when {
                                    tabNeedsReauth -> "${activeProviderLabel ?: activeTabSlot.label} sign-in required."
                                    books.isEmpty() || bookShelfFilter == BookShelfFilter.ALL -> "No EPUB books.\nPull down to refresh."
                                    bookShelfFilter == BookShelfFilter.DONE -> "No finished or DNF books."
                                    else -> "No active books.\nCheck All or Done shelf, or pull down to refresh."
                                }
                                val activeBookContinueId = if (
                                    !isInsideSeriesStack &&
                                    bookShelfFilter != BookShelfFilter.DONE
                                ) {
                                    continueReadingBook?.id
                                } else {
                                    null
                                }
                                val onBooksTabPageChange = if (isInsideSeriesStack) {
                                    onSeriesBooksPageChange
                                } else {
                                    onBooksPageChange
                                }
                                if (nonEInkMode) {
                                    if (activeBookLibraryItems.isEmpty()) {
                                        HomeTabEmptyBody(
                                            isSyncing = isTabSyncing,
                                            syncProgress = displayedSyncProgress,
                                            syncingMessage = activeSyncingMessage,
                                            emptyMessage = emptyMessage,
                                        )
                                    } else if (bookViewMode == BookViewMode.LIST) {
                                        val listState = activeListState
                                        if (listState != null) {
                                            key(selectedTab, activeBookSlice, openedSeriesKey, bookViewMode, activeBookResetKey) {
                                                EInkScrollableList(
                                                    items = activeBookLibraryItems,
                                                    state = listState,
                                                    contentPadding = chromePadding,
                                                    key = { _, item -> item.stableKey },
                                                    onPullToRefresh = onSyncNow,
                                                    isRefreshing = isRefreshingIndicator,
                                                    refreshBarTopOffsetPx = visibleTopBarBottomPx,
                                                    modifier = Modifier.fillMaxSize(),
                                                ) { _, item ->
                                                    BookListRow(
                                                        item = item,
                                                        activeDownloads = activeDownloads,
                                                        isInsideSeriesStack = isInsideSeriesStack,
                                                        titleMaxLines = 2,
                                                        verticalPadding = 10.dp,
                                                        rowGap = 3.dp,
                                                        horizontalPadding = rowHorizPadDp,
                                                        continueReadingBookId = activeBookContinueId,
                                                        onOpenDocument = onOpenDocument,
                                                        onOpenSeriesStack = onOpenSeriesStack,
                                                        onOpenBookDetails = onOpenBookDetails,
                                                        modifier = Modifier.fillMaxWidth(),
                                                    )
                                                }
                                            }
                                        }
                                    } else {
                                        val gridState = activeGridState
                                        if (gridState != null) {
                                            key(selectedTab, activeBookSlice, openedSeriesKey, bookViewMode, activeBookResetKey) {
                                                EInkScrollableGrid(
                                                    items = activeBookLibraryItems,
                                                    columns = bookScrollColumns,
                                                    state = gridState,
                                                    contentPadding = PaddingValues(
                                                        start = topBarHorizPadDp,
                                                        end = topBarHorizPadDp,
                                                        top = chromePadding.calculateTopPadding() + 8.dp,
                                                        bottom = chromePadding.calculateBottomPadding() + 8.dp,
                                                    ),
                                                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                                                    verticalArrangement = Arrangement.spacedBy(12.dp),
                                                    key = { _, item -> item.stableKey },
                                                    onPullToRefresh = onSyncNow,
                                                    isRefreshing = isRefreshingIndicator,
                                                    refreshBarTopOffsetPx = visibleTopBarBottomPx,
                                                    modifier = Modifier.fillMaxSize(),
                                                ) { _, item ->
                                                    key(item.stableKey, nonEInkMode) {
                                                        BookGridItemCell(
                                                            item = item,
                                                            nonEInkMode = nonEInkMode,
                                                            activeDownloads = activeDownloads,
                                                            onOpenDocument = onOpenDocument,
                                                            onOpenSeriesStack = onOpenSeriesStack,
                                                            onOpenBookDetails = onOpenBookDetails,
                                                            peekCachedCover = peekCachedCover,
                                                            loadCoverBitmap = loadCoverBitmap,
                                                            scrollable = true,
                                                            continueReadingBookId = activeBookContinueId,
                                                        )
                                                    }
                                                }
                                            }
                                        }
                                    }
                                } else {
                                    key(isInsideSeriesStack, openedSeriesKey) {
                                        HomePagedTabBody(
                                            items = activeBookLibraryItems,
                                            currentPage = activePage,
                                            pageSize = booksPageSize,
                                            isSyncing = isTabSyncing,
                                            syncProgress = displayedSyncProgress,
                                            syncingMessage = activeSyncingMessage,
                                            emptyMessage = emptyMessage,
                                            onPageChange = onBooksTabPageChange,
                                        ) { pageItems ->
                                            when (bookViewMode) {
                                                BookViewMode.GRID -> {
                                                    Box(
                                                        modifier = Modifier
                                                            .fillMaxSize()
                                                            .padding(horizontal = expandedOuterHorizPadDp),
                                                        contentAlignment = Alignment.TopCenter,
                                                    ) {
                                                        Box(
                                                            modifier = Modifier
                                                                .widthIn(max = 680.dp)
                                                                .fillMaxSize(),
                                                        ) {
                                                            BooksTwoByTwoGridPage(
                                                                items = pageItems,
                                                                nonEInkMode = nonEInkMode,
                                                                activeDownloads = activeDownloads,
                                                                onOpenDocument = onOpenDocument,
                                                                onOpenSeriesStack = onOpenSeriesStack,
                                                                onOpenBookDetails = onOpenBookDetails,
                                                                peekCachedCover = peekCachedCover,
                                                                loadCoverBitmap = loadCoverBitmap,
                                                                continueReadingBookId = activeBookContinueId,
                                                            )
                                                        }
                                                    }
                                                }

                                                BookViewMode.LIST -> {
                                                    BooksSixRowListPage(
                                                        items = pageItems,
                                                        activeDownloads = activeDownloads,
                                                        isInsideSeriesStack = isInsideSeriesStack,
                                                        horizontalPadding = rowHorizPadDp,
                                                        continueReadingBookId = activeBookContinueId,
                                                        onOpenDocument = onOpenDocument,
                                                        onOpenSeriesStack = onOpenSeriesStack,
                                                        onOpenBookDetails = onOpenBookDetails,
                                                    )
                                                }
                                            }
                                        }
                                    }
                                }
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
