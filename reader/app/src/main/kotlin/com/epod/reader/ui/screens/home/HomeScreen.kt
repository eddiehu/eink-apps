package com.epod.reader.ui.screens

import android.os.SystemClock
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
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
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import com.epod.eink.ui.components.BooksGlyph
import com.epod.eink.ui.components.EInkBottomTabBar
import com.epod.eink.ui.components.EInkBottomTabItem
import com.epod.eink.ui.components.EInkCollapsibleChromeLayout
import com.epod.eink.ui.components.EInkInlineActionState
import com.epod.eink.ui.components.EInkPickerHost
import com.epod.eink.ui.components.EInkPushNavigationHost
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
import com.epod.reader.data.db.BookLibraryItem
import com.epod.reader.data.db.BookLibraryOrganizer
import com.epod.reader.data.db.FeedDestination
import com.epod.reader.data.prefs.HomeTabKey
import com.epod.reader.data.prefs.ReadingPaceTracker
import com.epod.reader.data.sync.SyncProgress
import com.epod.reader.data.sync.TabSyncStatus
import com.epod.reader.ui.ReaderViewModel
import com.epod.reader.ui.home.HomePaginationHelper
import com.epod.reader.ui.home.HomeSlice
import com.epod.reader.ui.state.ArticleFilter
import com.epod.reader.ui.state.FeedFilter
import com.epod.reader.ui.state.HomeTab
import com.epod.reader.ui.state.toTabSlot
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
    state: HomeScreenState,
    navigationActions: HomeNavigationActions = HomeNavigationActions(),
    feedActions: HomeFeedActions = HomeFeedActions(),
    laterActions: HomeLaterActions = HomeLaterActions(),
    booksActions: HomeBooksActions = HomeBooksActions(),
    mediaLoaders: HomeMediaLoaders = HomeMediaLoaders(),
    xrayActions: HomeXRayActions = HomeXRayActions(),
    modifier: Modifier = Modifier,
    appliedHorizontalCutoutDp: Dp = 0.dp,
    inlineActionState: EInkInlineActionState = rememberEInkInlineActionState(),
    nowMsProvider: () -> Long = { System.currentTimeMillis() },
) {
    val colors = EInkTheme.colors
    val selectedTab = state.selectedTab
    val feedFilter = state.feedFilter
    val articleFilter = state.articleFilter
    val nonEInkMode = state.nonEInkMode
    val isScreenInteractive = state.isScreenInteractive
    val articleCharsPerMinute =
        state.readingCharsPerMinuteByTab[HomeTabKey.LATER] ?: ReadingPaceTracker.DEFAULT_CHARS_PER_MINUTE
    var refreshToastTrigger by remember { mutableIntStateOf(0) }
    var showRefreshingToast by remember { mutableStateOf(false) }

    val activeTabSlot = selectedTab.toTabSlot()
    val activeAccountId = state.accountSnapshot.tabBindings[activeTabSlot]
    val activeAccount = activeAccountId?.let { id ->
        state.accountSnapshot.accounts.firstOrNull { it.id == id }
    }
    val isTabConfigured = activeAccount != null
    val activeTabStatus = state.tabStatusBySlot[activeTabSlot] ?: TabSyncStatus(tab = activeTabSlot)
    val isTabSyncing = isTabConfigured && activeTabStatus.isSyncing
    val activeSyncProgress = if (isTabConfigured) activeTabStatus.syncProgress else SyncProgress()
    val tabSyncError = if (isTabConfigured) activeTabStatus.errorMessage else null
    val reauthAction: (() -> Unit)? = if (activeAccount != null && (activeTabStatus.needsReauth || activeAccount.needsReauth)) {
        { navigationActions.onReauthAccount(activeAccount.provider, activeTabSlot, activeAccount.id) }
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
    val latestReadSyncProgress by rememberUpdatedState(state.currentTabSyncProgress)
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

    val currentFeedPage = when (feedFilter) {
        FeedFilter.UNSEEN -> state.feedUnseenPage
        FeedFilter.SEEN -> state.feedSeenPage
    }
    val effectiveFeedArticlesPerPage = state.feedArticlesPerPage.coerceAtLeast(ReaderViewModel.MIN_ARTICLES_PER_PAGE)
    val effectiveLaterArticlesPerPage = state.laterArticlesPerPage.coerceAtLeast(ReaderViewModel.MIN_ARTICLES_PER_PAGE)

    val activeArticles = when (articleFilter) {
        ArticleFilter.LATER -> state.laterArticles
        ArticleFilter.ARCHIVE -> state.archiveArticles
    }
    val currentArticlePage = when (articleFilter) {
        ArticleFilter.LATER -> state.laterPage
        ArticleFilter.ARCHIVE -> state.archivePage
    }
    val articlesTotalPages = ReaderViewModel.homePageCount(
        activeArticles.size,
        effectiveLaterArticlesPerPage,
    )
    val isInsideSeriesStack = selectedTab == HomeTab.BOOKS && state.openedSeriesKey != null
    val isPushedFeedDestination = selectedTab == HomeTab.FEED &&
        isTabConfigured &&
        state.feedCapabilities.supportsFeedDirectory &&
        state.feedDestination !is FeedDestination.Directory
    val currentPushNavKey: HomePushNavKey = when {
        selectedTab == HomeTab.BOOKS && state.openedSeriesKey != null -> HomePushNavKey.BookSeries(state.openedSeriesKey)
        isPushedFeedDestination -> HomePushNavKey.FeedList(state.feedDestination)
        else -> HomePushNavKey.Root(selectedTab)
    }
    val seriesNavKey = if (selectedTab == HomeTab.BOOKS) state.openedSeriesKey else null
    val seriesCountsByKey = remember(state.books) { BookLibraryOrganizer.computeSeriesCounts(state.books) }
    var retainedSeriesBooks by remember { mutableStateOf(state.openedSeriesBooks) }
    if (seriesNavKey != null) {
        retainedSeriesBooks = state.openedSeriesBooks
    }
    var retainedFeedUnseen by remember { mutableStateOf(state.feedUnseenArticles) }
    var retainedFeedSeen by remember { mutableStateOf(state.feedSeenArticles) }
    var retainedFeedTitle by remember { mutableStateOf(state.activeFeedDestinationTitle) }
    if (isPushedFeedDestination) {
        retainedFeedUnseen = state.feedUnseenArticles
        retainedFeedSeen = state.feedSeenArticles
        retainedFeedTitle = state.activeFeedDestinationTitle
    }
    val booksPageSize = HomePaginationHelper.booksPageSize(state.bookViewMode)
    val effectiveFeedDirectoryRowsPerPage =
        state.feedDirectoryRowsPerPage.coerceAtLeast(HomePaginationHelper.MIN_FEED_DIRECTORY_ROWS_PER_PAGE)
    val feedDirectoryTotalPages = ReaderViewModel.homePageCount(
        state.feedDirectoryRows.size,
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
        state.feedUnseenPage,
        state.feedSeenPage,
        state.laterPage,
        state.archivePage,
        state.booksPage,
        state.seriesBooksPage,
        isTabSyncing,
    ) {
        relativeTimeNowMs = latestNowMsProvider()
    }

    val isHomeRouteActive = LocalEInkRouteActive.current
    val pickerState = rememberEInkPickerState()
    LaunchedEffect(
        selectedTab,
        state.showBooksSortSheet,
        state.openedSeriesKey,
        state.selectedBookForDetails,
        state.feedDestination,
        state.showFeedSortSheet,
        state.feedMarkReadConfirm,
        state.feedManageSheet,
    ) {
        pickerState.dismiss()
    }

    BackHandler(
        enabled = isHomeRouteActive &&
            selectedTab == HomeTab.BOOKS &&
            state.openedSeriesKey != null &&
            !state.showBooksSortSheet &&
            state.selectedBookForDetails == null,
    ) {
        booksActions.onCloseSeriesStack()
    }
    BackHandler(
        enabled = isHomeRouteActive &&
            isPushedFeedDestination &&
            !state.showFeedSortSheet &&
            state.feedMarkReadConfirm == null &&
            state.feedManageSheet == null,
    ) {
        feedActions.onNavigateBackToFeedDirectory()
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

            val latestOnFeedArticlesPerPageChange by rememberUpdatedState(feedActions.onFeedArticlesPerPageChange)
            val latestOnLaterArticlesPerPageChange by rememberUpdatedState(laterActions.onLaterArticlesPerPageChange)
            val latestOnFeedDirectoryRowsPerPageChange by rememberUpdatedState(feedActions.onFeedDirectoryRowsPerPageChange)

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
                        is HomePushNavKey.BookSeries -> booksActions.onCloseSeriesStack()
                        is HomePushNavKey.FeedList -> feedActions.onNavigateBackToFeedDirectory()
                        is HomePushNavKey.Root -> Unit
                    }
                },
                swipeBackEnabled = !state.showBooksSortSheet &&
                    state.selectedBookForDetails == null &&
                    !state.showFeedSortSheet &&
                    state.feedMarkReadConfirm == null &&
                    state.feedManageSheet == null,
                modifier = Modifier.fillMaxSize(),
            ) { activeNavKey ->
                val activeSeriesKey = (activeNavKey as? HomePushNavKey.BookSeries)?.seriesKey
                val activeFeedNavDest = (activeNavKey as? HomePushNavKey.FeedList)?.destination
                val isSlotInsideSeriesStack = selectedTab == HomeTab.BOOKS && activeSeriesKey != null
                val isShowingFeedDirectory = selectedTab == HomeTab.FEED &&
                    isTabConfigured &&
                    state.feedCapabilities.supportsFeedDirectory &&
                    activeFeedNavDest == null
                val isInsidePushedFeedList = selectedTab == HomeTab.FEED &&
                    isTabConfigured &&
                    state.feedCapabilities.supportsFeedDirectory &&
                    activeFeedNavDest != null
                val slotFeedUnseen = if (activeFeedNavDest == null || activeFeedNavDest == state.feedDestination) {
                    state.feedUnseenArticles
                } else {
                    retainedFeedUnseen
                }
                val slotFeedSeen = if (activeFeedNavDest == null || activeFeedNavDest == state.feedDestination) {
                    state.feedSeenArticles
                } else {
                    retainedFeedSeen
                }
                val slotFeedTitle = if (activeFeedNavDest == null || activeFeedNavDest == state.feedDestination) {
                    state.activeFeedDestinationTitle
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
                val slotSeriesBooks = if (activeSeriesKey == state.openedSeriesKey) {
                    state.openedSeriesBooks
                } else {
                    retainedSeriesBooks
                }
                val activeBookLibraryItems = remember(
                    selectedTab,
                    slotSeriesBooks,
                    activeSeriesKey,
                    state.organizedBooks,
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
                        state.organizedBooks
                    }
                }
                val booksTotalPages = ReaderViewModel.homePageCount(
                    activeBookLibraryItems.size,
                    booksPageSize,
                )
                val currentBooksPage = if (isSlotInsideSeriesStack) state.seriesBooksPage else state.booksPage
                val (activePage, activeTotalPages) = when (selectedTab) {
                    HomeTab.FEED -> if (isShowingFeedDirectory) {
                        state.feedDirectoryPage.coerceIn(0, feedDirectoryTotalPages - 1) to feedDirectoryTotalPages
                    } else {
                        currentFeedPage.coerceIn(0, slotFeedTotalPages - 1) to slotFeedTotalPages
                    }
                    HomeTab.LATER -> currentArticlePage.coerceIn(0, articlesTotalPages - 1) to articlesTotalPages
                    HomeTab.BOOKS -> currentBooksPage.coerceIn(0, booksTotalPages - 1) to booksTotalPages
                }

                val activeSliceItemCount = when (selectedTab) {
                    HomeTab.FEED -> if (isShowingFeedDirectory) state.feedDirectoryRows.size else slotActiveFeedItems.size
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
                    isShowingFeedDirectory -> state.feedDirectoryScrollResetGeneration
                    feedFilter == FeedFilter.UNSEEN -> state.feedUnseenScrollResetGeneration
                    else -> 0
                }
                val activeArticleSlice = when (articleFilter) {
                    ArticleFilter.LATER -> HomeSlice.LATER
                    ArticleFilter.ARCHIVE -> HomeSlice.ARCHIVE
                }
                val activeBookSlice = if (isSlotInsideSeriesStack) HomeSlice.BOOKS_SERIES else HomeSlice.BOOKS
                val activeBookResetKey = if (isSlotInsideSeriesStack) {
                    state.seriesBooksScrollResetGeneration
                } else {
                    state.booksScrollResetGeneration
                }
                val isBooksGridScrollable = selectedTab == HomeTab.BOOKS && state.bookViewMode.isGrid

                val activeListState: LazyListState? = if (nonEInkMode && !currentListIsEmpty && !isBooksGridScrollable) {
                    when (selectedTab) {
                        HomeTab.FEED -> if (isShowingFeedDirectory) {
                            key(selectedTab, HomeSlice.FEED_DIRECTORY, state.feedDirectoryScrollResetGeneration) {
                                rememberPersistedHomeListState(
                                    slice = HomeSlice.FEED_DIRECTORY,
                                    itemCount = state.feedDirectoryRows.size,
                                    resetKey = state.feedDirectoryScrollResetGeneration,
                                    getScrollPosition = navigationActions.getHomeScrollPosition,
                                    getScrollGeneration = navigationActions.getHomeScrollGeneration,
                                    onSaveScrollPosition = navigationActions.onSaveHomeScrollPosition,
                                )
                            }
                        } else {
                            key(selectedTab, activeFeedNavDest, feedFilter, feedScrollResetKey) {
                                rememberPersistedHomeListState(
                                    slice = activeFeedSlice,
                                    itemCount = slotActiveFeedItems.size,
                                    resetKey = feedScrollResetKey,
                                    getScrollPosition = navigationActions.getHomeScrollPosition,
                                    getScrollGeneration = navigationActions.getHomeScrollGeneration,
                                    onSaveScrollPosition = navigationActions.onSaveHomeScrollPosition,
                                )
                            }
                        }

                        HomeTab.LATER -> key(selectedTab, articleFilter) {
                            rememberPersistedHomeListState(
                                slice = activeArticleSlice,
                                itemCount = activeArticles.size,
                                resetKey = 0,
                                getScrollPosition = navigationActions.getHomeScrollPosition,
                                getScrollGeneration = navigationActions.getHomeScrollGeneration,
                                onSaveScrollPosition = navigationActions.onSaveHomeScrollPosition,
                            )
                        }

                        HomeTab.BOOKS -> key(selectedTab, activeBookSlice, activeSeriesKey, state.bookViewMode, activeBookResetKey) {
                            rememberPersistedHomeListState(
                                slice = activeBookSlice,
                                itemCount = activeBookLibraryItems.size,
                                resetKey = activeBookResetKey,
                                getScrollPosition = navigationActions.getHomeScrollPosition,
                                getScrollGeneration = navigationActions.getHomeScrollGeneration,
                                onSaveScrollPosition = navigationActions.onSaveHomeScrollPosition,
                            )
                        }
                    }
                } else {
                    null
                }
                val activeGridState: LazyGridState? = if (nonEInkMode && !currentListIsEmpty && isBooksGridScrollable) {
                    key(selectedTab, activeBookSlice, activeSeriesKey, state.bookViewMode, activeBookResetKey) {
                        rememberPersistedHomeGridState(
                            slice = activeBookSlice,
                            itemCount = activeBookLibraryItems.size,
                            resetKey = activeBookResetKey,
                            getScrollPosition = navigationActions.getHomeScrollPosition,
                            getScrollGeneration = navigationActions.getHomeScrollGeneration,
                            onSaveScrollPosition = navigationActions.onSaveHomeScrollPosition,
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
                        state.selectedBookForDetails != null ||
                        state.showBooksSortSheet ||
                        state.showFeedSortSheet ||
                        state.feedMarkReadConfirm != null ||
                        state.feedManageSheet != null ||
                        inlineActionState.isAnyActive,
                    canScroll = activeCanScroll,
                    isNearTop = { activeIsNearTopState.value },
                    resetKey = listOf(
                        selectedTab,
                        feedFilter,
                        activeFeedNavDest,
                        articleFilter,
                        activeSeriesKey,
                        state.bookViewMode,
                        activeSliceItemCount == 0,
                        isTabConfigured,
                    ),
                )
                val activeInlineItemKeys = remember(
                    selectedTab,
                    isShowingFeedDirectory,
                    state.feedDirectoryRows,
                    slotActiveFeedItems,
                    activeArticles,
                ) {
                    when (selectedTab) {
                        HomeTab.FEED -> if (isShowingFeedDirectory) {
                            state.feedDirectoryRows.mapTo(HashSet(state.feedDirectoryRows.size)) { it.stableKey }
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
                                sessionSeenIds = state.sessionSeenIds,
                                isShowingFeedDirectory = isShowingFeedDirectory,
                                isInsidePushedFeedList = isInsidePushedFeedList,
                                activeFeedDestinationTitle = slotFeedTitle,
                                feedHideReadFeeds = state.feedHideReadFeeds,
                                showFeedSortSheet = state.showFeedSortSheet,
                                feedCapabilities = state.feedCapabilities,
                                isInsideSeriesStack = isSlotInsideSeriesStack,
                                openedSeriesBooks = slotSeriesBooks,
                                bookShelfFilter = state.bookShelfFilter,
                                bookShelfCounts = state.bookShelfCounts,
                                showBooksSortSheet = state.showBooksSortSheet,
                                nonEInkMode = nonEInkMode,
                                activePage = activePage,
                                activeTotalPages = activeTotalPages,
                                useEqualToggleWeights = useEqualToggleWeights,
                                topBarHorizPadDp = topBarHorizPadDp,
                                pickerState = pickerState,
                                onSelectFeedFilter = {
                                    inlineActionState.dismiss()
                                    feedActions.onSelectFeedFilter(it)
                                },
                                onNavigateBackToFeedDirectory = {
                                    inlineActionState.dismiss()
                                    feedActions.onNavigateBackToFeedDirectory()
                                },
                                onToggleFeedHideReadFeeds = {
                                    inlineActionState.dismiss()
                                    feedActions.onToggleFeedHideReadFeeds()
                                },
                                onOpenAddFeedOrFolder = {
                                    inlineActionState.dismiss()
                                    feedActions.onOpenAddFeedOrFolder()
                                },
                                onSetFeedSortSheetVisible = { visible ->
                                    inlineActionState.dismiss()
                                    feedActions.onSetFeedSortSheetVisible(visible)
                                },
                                onSelectArticleFilter = {
                                    inlineActionState.dismiss()
                                    laterActions.onSelectArticleFilter(it)
                                },
                                onCloseSeriesStack = booksActions.onCloseSeriesStack,
                                onSelectBookShelfFilter = booksActions.onSelectBookShelfFilter,
                                onSetBooksSortSheetVisible = booksActions.onSetBooksSortSheetVisible,
                                onResetPageToZero = {
                                    inlineActionState.dismiss()
                                    navigationActions.onResetPageToZero()
                                },
                                onOpenSettings = {
                                    inlineActionState.dismiss()
                                    navigationActions.onOpenSettings()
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
                                navigationActions.onSelectTab(it)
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
                    val tabChrome = HomeTabChromeContext(
                        activeTabSlot = activeTabSlot,
                        activeProviderLabel = activeProviderLabel,
                        tabNeedsReauth = tabNeedsReauth,
                        isTabSyncing = isTabSyncing,
                        displayedSyncProgress = displayedSyncProgress,
                        activeSyncingMessage = activeSyncingMessage,
                        isRefreshingIndicator = isRefreshingIndicator,
                        chromePadding = chromePadding,
                        visibleTopBarBottomPx = visibleTopBarBottomPx,
                        rowHorizPadDp = rowHorizPadDp,
                        inlineActionState = inlineActionState,
                    )
                    BoxWithConstraints(modifier = Modifier.fillMaxSize()) {
                        val density = LocalDensity.current
                        val viewportHeightDp = maxHeight
                        val effectiveBookGridWidthDp = (maxWidth.value - expandedOuterHorizPadDp.value * 2f).coerceAtLeast(0f)
                        val bookScrollColumns = computeScrollableBookColumns(effectiveBookGridWidthDp, state.bookViewMode)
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
                                                navigationActions.onSyncNow()
                                            },
                                        )
                                    },
                                ),
                        ) {
                            if (!isTabConfigured) {
                                UnconfiguredTabOnboarding(
                                    tab = activeTabSlot,
                                    descriptors = state.allDescriptors.filter { activeTabSlot in it.supportedTabs },
                                    accounts = state.accountSnapshot.accounts,
                                    horizontalPadding = rowHorizPadDp,
                                    onUseAccountForTab = navigationActions.onUseAccountForTab,
                                    onConnectProvider = navigationActions.onConnectProvider,
                                    onReauthAccount = navigationActions.onReauthAccount,
                                )
                            } else {
                                when (selectedTab) {
                                    HomeTab.FEED -> {
                                        if (isShowingFeedDirectory) {
                                            HomeFeedDirectoryBody(
                                                state = state,
                                                chrome = tabChrome,
                                                navigationActions = navigationActions,
                                                feedActions = feedActions,
                                                mediaLoaders = mediaLoaders,
                                                activePage = activePage,
                                                rowsPerPage = effectiveFeedDirectoryRowsPerPage,
                                                providerId = activeAccount?.provider?.id.orEmpty(),
                                                activeListState = activeListState,
                                            )
                                        } else {
                                            HomeFeedTabBody(
                                                state = state,
                                                chrome = tabChrome,
                                                navigationActions = navigationActions,
                                                feedActions = feedActions,
                                                mediaLoaders = mediaLoaders,
                                                activeFeedItems = slotActiveFeedItems,
                                                activePage = activePage,
                                                effectiveFeedArticlesPerPage = effectiveFeedArticlesPerPage,
                                                activeListState = activeListState,
                                                feedScrollResetKey = feedScrollResetKey,
                                                viewportHeightDp = viewportHeightDp,
                                                articleCharsPerMinute = articleCharsPerMinute,
                                                relativeTimeNowMs = relativeTimeNowMs,
                                            )
                                        }
                                    }

                                    HomeTab.LATER -> {
                                        HomeLaterTabBody(
                                            state = state,
                                            chrome = tabChrome,
                                            navigationActions = navigationActions,
                                            laterActions = laterActions,
                                            mediaLoaders = mediaLoaders,
                                            activeArticles = activeArticles,
                                            activePage = activePage,
                                            effectiveLaterArticlesPerPage = effectiveLaterArticlesPerPage,
                                            activeListState = activeListState,
                                            articleCharsPerMinute = articleCharsPerMinute,
                                            relativeTimeNowMs = relativeTimeNowMs,
                                        )
                                    }

                                    HomeTab.BOOKS -> {
                                        HomeBooksTabBody(
                                            state = state,
                                            chrome = tabChrome,
                                            navigationActions = navigationActions,
                                            booksActions = booksActions,
                                            mediaLoaders = mediaLoaders,
                                            activeBookLibraryItems = activeBookLibraryItems,
                                            activePage = activePage,
                                            booksPageSize = booksPageSize,
                                            isInsideSeriesStack = isSlotInsideSeriesStack,
                                            openedSeriesKey = activeSeriesKey,
                                            activeListState = activeListState,
                                            activeGridState = activeGridState,
                                            activeBookSlice = activeBookSlice,
                                            activeBookResetKey = activeBookResetKey,
                                            topBarHorizPadDp = topBarHorizPadDp,
                                            expandedOuterHorizPadDp = expandedOuterHorizPadDp,
                                            bookScrollColumns = bookScrollColumns,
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

            HomeOverlaySheetsHost(
                state = state,
                navigationActions = navigationActions,
                feedActions = feedActions,
                booksActions = booksActions,
                xrayActions = xrayActions,
                showRefreshingToast = showRefreshingToast,
                rowHorizPadDp = rowHorizPadDp,
                toastBottomPadDp = toastBottomPadDp,
                isInsideSeriesStack = isInsideSeriesStack,
                seriesNavKey = seriesNavKey,
                seriesCountsByKey = seriesCountsByKey,
            )
        }
    }
}
