package com.epod.reader.ui.screens

import android.graphics.Bitmap
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.grid.LazyGridState
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.BasicText
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import com.epod.eink.ui.components.BackArrowGlyph
import com.epod.eink.ui.components.ChevronGlyph
import com.epod.eink.ui.components.EInkActivePicker
import com.epod.eink.ui.components.EInkButton
import com.epod.eink.ui.components.EInkButtonShape
import com.epod.eink.ui.components.EInkCollapsibleBar
import com.epod.eink.ui.components.EInkDivider
import com.epod.eink.ui.components.EInkIconButton
import com.epod.eink.ui.components.EInkPickerHost
import com.epod.eink.ui.components.EInkPickerItem
import com.epod.eink.ui.components.EInkScrollableGrid
import com.epod.eink.ui.components.EInkScrollableList
import com.epod.eink.ui.components.EInkSegmentedToggle
import com.epod.eink.ui.components.EInkSelectButton
import com.epod.eink.ui.components.EInkToastBanner
import com.epod.eink.ui.components.EInkTopBar
import com.epod.eink.ui.components.SettingsGearGlyph
import com.epod.eink.ui.components.eInkClickable
import com.epod.eink.ui.components.eInkCombinedClickable
import com.epod.eink.ui.components.eInkPollIntervalMs
import com.epod.eink.ui.components.eInkVerticalSwipe
import com.epod.eink.ui.components.rememberEInkPickerState
import com.epod.eink.ui.components.rememberEInkScrollBarCollapseState
import com.epod.eink.ui.components.rememberResponsiveScreenPadding
import com.epod.eink.ui.theme.EInkTheme
import com.epod.eink.ui.theme.EInkTypography
import com.epod.eink.ui.theme.NightModeSetting
import com.epod.reader.backends.auth.AccountStoreSnapshot
import com.epod.reader.backends.model.AccountId
import com.epod.reader.backends.model.AccountRecord
import com.epod.reader.backends.model.BackendDescriptor
import com.epod.reader.backends.model.ProviderType
import com.epod.reader.backends.model.TabSlot
import com.epod.reader.data.BookLibraryItem
import com.epod.reader.data.BookShelfFilter
import com.epod.reader.data.BookSortOption
import com.epod.reader.data.BookStatus
import com.epod.reader.data.BookViewMode
import com.epod.reader.data.DocumentKinds
import com.epod.reader.data.DocumentLocations
import com.epod.reader.data.HomeTabKey
import com.epod.reader.data.ReaderDocumentEntity
import com.epod.reader.data.ReadingPaceTracker
import com.epod.reader.data.SyncProgress
import com.epod.reader.data.TabSyncStatus
import com.epod.reader.ui.ArticleFilter
import com.epod.reader.ui.FeedFilter
import com.epod.reader.ui.HomePaginationHelper
import com.epod.reader.ui.HomeScrollPosition
import com.epod.reader.ui.HomeSlice
import com.epod.reader.ui.HomeTab
import com.epod.reader.ui.ReaderViewModel
import com.epod.reader.ui.components.EInkFormatters
import com.epod.reader.ui.components.OpenBookGlyph
import com.epod.reader.ui.components.SortArrowsGlyph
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
    organizedBooks: List<BookLibraryItem> = books.map { BookLibraryItem.SingleBook(it) },
    continueReadingBook: ReaderDocumentEntity? = null,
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
    articlesPerPage: Int = ReaderViewModel.ARTICLES_PER_PAGE,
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
    allDescriptors: List<BackendDescriptor> = emptyList(),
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
    onArticlesPerPageChange: (Int) -> Unit = {},
    onAdvancePastFinalFeedUnseenPage: () -> Unit = {},
    onAdvancePastFinalFeedSeenPage: () -> Unit = {},
    onMarkFeedArticlesSeenOnScroll: (List<String>) -> Unit = {},
    onMarkAllFeedUnseenSeen: () -> Unit = {},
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
    modifier: Modifier = Modifier,
    appliedHorizontalCutoutDp: Dp = 0.dp,
) {
    val colors = EInkTheme.colors
    val style = EInkTheme.style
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
    val tabNeedsReauth = isTabConfigured && (activeTabStatus.needsReauth || activeAccount?.needsReauth == true)
    val activeProviderLabel = activeAccount?.provider?.displayName
        ?: activeTabStatus.providerDisplayName.takeIf { it.isNotBlank() }
    val activeSyncingMessage = if (activeProviderLabel != null) {
        "Syncing $activeProviderLabel ${activeTabSlot.label.lowercase()}\u2026"
    } else {
        "Syncing ${activeTabSlot.label.lowercase()}\u2026"
    }

    // Sync/download progress cadence: 5s in E-Ink mode, 1s in non-E-Ink mode (0 Hz when idle, screen-off, or off-RESUMED)
    val lifecycleOwner = LocalLifecycleOwner.current
    val latestActiveSyncProgress by rememberUpdatedState(activeSyncProgress)
    var displayedSyncProgress by remember(activeTabSlot) { mutableStateOf(activeSyncProgress) }
    LaunchedEffect(activeTabSlot, isTabSyncing, isScreenInteractive, nonEInkMode, lifecycleOwner) {
        displayedSyncProgress = latestActiveSyncProgress
        if (!isTabSyncing || !isScreenInteractive) return@LaunchedEffect
        val pollIntervalMs = eInkPollIntervalMs(
            nonEInkMode = nonEInkMode,
            eInkIntervalMs = SYNC_PROGRESS_POLL_INTERVAL_MS,
        )
        lifecycleOwner.lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            displayedSyncProgress = latestActiveSyncProgress
            while (isActive) {
                delay(pollIntervalMs)
                displayedSyncProgress = latestActiveSyncProgress
            }
        }
    }

    val syncSessionActive = isTabSyncing || displayedSyncProgress.active
    var routineDelayElapsed by remember(activeTabSlot) { mutableStateOf(false) }
    var routineBannerLatched by remember(activeTabSlot) { mutableStateOf(false) }
    LaunchedEffect(activeTabSlot, syncSessionActive, isScreenInteractive, lifecycleOwner) {
        if (!syncSessionActive) {
            routineDelayElapsed = false
            routineBannerLatched = false
            return@LaunchedEffect
        }
        if (!isScreenInteractive) return@LaunchedEffect
        lifecycleOwner.lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            if (!routineDelayElapsed) {
                delay(ROUTINE_SYNC_BANNER_DELAY_MS)
                displayedSyncProgress = latestActiveSyncProgress
                routineDelayElapsed = true
            }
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
    val effectiveArticlesPerPage = articlesPerPage.coerceAtLeast(ReaderViewModel.ARTICLES_PER_PAGE)
    val feedTotalPages = ReaderViewModel.homePageCount(
        activeFeedItems.size,
        effectiveArticlesPerPage,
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
        effectiveArticlesPerPage,
    )
    val isInsideSeriesStack = selectedTab == HomeTab.BOOKS && openedSeriesKey != null
    val activeBookLibraryItems = remember(selectedTab, openedSeriesBooks, openedSeriesKey, organizedBooks) {
        if (selectedTab == HomeTab.BOOKS && openedSeriesKey != null) {
            openedSeriesBooks.map { BookLibraryItem.SingleBook(book = it, seriesKey = openedSeriesKey) }
        } else {
            organizedBooks
        }
    }
    val booksPageSize = HomePaginationHelper.booksPageSize(bookViewMode)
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

    val pickerState = rememberEInkPickerState()
    LaunchedEffect(selectedTab, showBooksSortSheet, openedSeriesKey, selectedBookForDetails) {
        pickerState.dismiss()
    }

    BackHandler(enabled = selectedTab == HomeTab.BOOKS && openedSeriesKey != null) {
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

            val activeSliceItemCount = when (selectedTab) {
                HomeTab.FEED -> activeFeedItems.size
                HomeTab.LATER -> activeArticles.size
                HomeTab.BOOKS -> activeBookLibraryItems.size
            }
            val currentListIsEmpty = activeSliceItemCount == 0
            val showTopSyncBanner = isTabConfigured && shouldShowHomeSyncBanner(
                isListEmpty = currentListIsEmpty,
                progress = displayedSyncProgress,
                routineDelayElapsed = routineDelayElapsed,
                routineBannerLatched = routineBannerLatched,
            )
            LaunchedEffect(showTopSyncBanner, displayedSyncProgress.isInitialSync) {
                if (showTopSyncBanner && !displayedSyncProgress.isInitialSync) {
                    routineBannerLatched = true
                }
            }
            val isRefreshingIndicator = isTabSyncing && !showTopSyncBanner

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
            val barCollapseState = rememberEInkScrollBarCollapseState(
                enabled = nonEInkMode && isTabConfigured,
                lockExpanded = !isTabConfigured ||
                    pickerState.activePicker != null ||
                    showTopSyncBanner ||
                    selectedBookForDetails != null ||
                    showBooksSortSheet,
                canScroll = activeCanScroll,
                resetKey = listOf(selectedTab, feedFilter, articleFilter, openedSeriesKey, activeSliceItemCount == 0, isTabConfigured),
            )

            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .nestedScroll(barCollapseState.nestedScrollConnection),
            ) {
                EInkCollapsibleBar(
                    collapseFraction = { barCollapseState.collapseFraction },
                    collapseTowardTop = true,
                ) {
                    EInkTopBar(
                    horizontalPadding = topBarHorizPadDp,
                    leftContent = {
                        if (!isTabConfigured) {
                            BasicText(
                                text = activeTabSlot.label,
                                style = EInkTypography.headerTitle.copy(color = colors.ink),
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        } else {
                            when (selectedTab) {
                            HomeTab.FEED -> {
                                HomeTopSegmentedToggle(
                                    options = listOf("Unseen", "Seen"),
                                    selectedIndex = if (feedFilter == FeedFilter.UNSEEN) 0 else 1,
                                    useEqualWeights = useEqualToggleWeights,
                                    onSelect = { idx ->
                                        onSelectFeedFilter(
                                            if (idx == 0) FeedFilter.UNSEEN else FeedFilter.SEEN,
                                        )
                                    },
                                )
                            }

                            HomeTab.LATER -> {
                                HomeTopSegmentedToggle(
                                    options = listOf("Later", "Archive"),
                                    selectedIndex = if (articleFilter == ArticleFilter.LATER) 0 else 1,
                                    useEqualWeights = useEqualToggleWeights,
                                    onSelect = { idx ->
                                        onSelectArticleFilter(
                                            if (idx == 0) ArticleFilter.LATER else ArticleFilter.ARCHIVE,
                                        )
                                    },
                                )
                            }

                            HomeTab.BOOKS -> {
                                if (isInsideSeriesStack) {
                                    val seriesTitle = openedSeriesBooks
                                        .firstOrNull { it.seriesName.isNotBlank() }
                                        ?.seriesName
                                        ?.trim()
                                        .orEmpty()
                                        .ifBlank { "Series" }
                                    Row(
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                                    ) {
                                        EInkIconButton(
                                            contentDescription = "Back to Books",
                                            onClick = onCloseSeriesStack,
                                            buttonSize = 32.dp,
                                            modifier = Modifier.size(32.dp),
                                        ) { fgColor ->
                                            BackArrowGlyph(
                                                color = fgColor,
                                                modifier = Modifier.size(16.dp),
                                            )
                                        }
                                        BasicText(
                                            text = "$seriesTitle (${openedSeriesBooks.size})",
                                            style = EInkTypography.headerTitle.copy(
                                                color = colors.ink,
                                                fontFeatureSettings = "tnum",
                                            ),
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis,
                                        )
                                    }
                                } else {
                                    val shelfPickerId = "books_shelf_filter"
                                    val shelfCount = bookShelfCounts[bookShelfFilter] ?: 0
                                    val shelfPickerItemStyle = EInkTypography.button.copy(
                                        fontFeatureSettings = "tnum",
                                    )
                                    EInkSelectButton(
                                        selectedLabel = "${bookShelfFilter.label} ($shelfCount)",
                                        isOpen = pickerState.activePicker?.id == shelfPickerId,
                                        minHeight = 32.dp,
                                        textStyle = EInkTypography.caption.copy(
                                            fontWeight = FontWeight.Bold,
                                            fontFeatureSettings = "tnum",
                                        ),
                                        pickerId = shelfPickerId,
                                        contentDescription = "Shelf: ${bookShelfFilter.label} ($shelfCount)",
                                        onClick = {
                                            val shelves = BookShelfFilter.entries
                                            pickerState.toggle(
                                                EInkActivePicker(
                                                    id = shelfPickerId,
                                                    title = "Books Shelf",
                                                    items = shelves.map { shelf ->
                                                        val count = bookShelfCounts[shelf] ?: 0
                                                        EInkPickerItem(
                                                            key = shelf.name,
                                                            label = "${shelf.label} ($count)",
                                                            textStyleOverride = shelfPickerItemStyle,
                                                            trailingSampleText = "",
                                                        )
                                                    },
                                                    selectedIndex = shelves.indexOf(bookShelfFilter).coerceAtLeast(0),
                                                    columns = 1,
                                                    pageSize = shelves.size,
                                                    onSelectIndex = { idx ->
                                                        shelves.getOrNull(idx)?.let(onSelectBookShelfFilter)
                                                    },
                                                ),
                                            )
                                        },
                                    )
                                }
                            }
                        }
                        }
                    },
                    rightContent = {
                        if (isTabConfigured) {
                            if (selectedTab == HomeTab.BOOKS && !isInsideSeriesStack) {
                                EInkIconButton(
                                    contentDescription = "Sort and view options",
                                    onClick = { onSetBooksSortSheetVisible(!showBooksSortSheet) },
                                    filled = showBooksSortSheet,
                                    buttonSize = 32.dp,
                                    modifier = Modifier.size(32.dp),
                                ) { fgColor ->
                                    SortArrowsGlyph(
                                        color = fgColor,
                                        modifier = Modifier.size(16.dp),
                                    )
                                }
                            }
                            if (!nonEInkMode && activeTotalPages > 1) {
                                EInkButton(
                                    text = "${activePage + 1} / $activeTotalPages",
                                    onClick = onResetPageToZero,
                                    modifier = Modifier.weight(1f, fill = false),
                                    minHeight = 32.dp,
                                    contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp),
                                    contentDescription = "Page ${activePage + 1} of $activeTotalPages, tap to jump to page 1",
                                    textStyle = EInkTypography.caption.copy(
                                        fontWeight = FontWeight.Bold,
                                        fontFeatureSettings = "tnum",
                                    ),
                                )
                            } else if (nonEInkMode && selectedTab == HomeTab.FEED) {
                                val (counterLabel, counterDescription) = EInkFormatters.formatFeedItemCounter(
                                    feedFilter = feedFilter,
                                    feedUnseenArticles = feedUnseenArticles,
                                    feedSeenArticles = feedSeenArticles,
                                    sessionSeenIds = sessionSeenIds,
                                )
                                Box(
                                    modifier = Modifier
                                        .defaultMinSize(minHeight = 32.dp)
                                        .background(colors.background, EInkButtonShape)
                                        .border(style.controlBorderWidth, colors.border, EInkButtonShape)
                                        .padding(horizontal = 10.dp, vertical = 4.dp)
                                        .semantics(mergeDescendants = true) {
                                            contentDescription = counterDescription
                                        },
                                    contentAlignment = Alignment.Center,
                                ) {
                                    BasicText(
                                        text = counterLabel,
                                        style = EInkTypography.caption.copy(
                                            color = colors.inkSecondary,
                                            fontWeight = FontWeight.Bold,
                                            fontFeatureSettings = "tnum",
                                        ),
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                }
                            }
                        }
                        EInkIconButton(
                            contentDescription = "Settings",
                            onClick = onOpenSettings,
                            buttonSize = 32.dp,
                            modifier = Modifier.size(32.dp),
                        ) { fgColor ->
                            SettingsGearGlyph(
                                color = fgColor,
                                modifier = Modifier.size(17.dp),
                            )
                        }
                    },
                    )
                }

            val latestOnArticlesPerPageChange by rememberUpdatedState(onArticlesPerPageChange)

            BoxWithConstraints(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth(),
            ) {
                val density = LocalDensity.current
                val effectiveBookGridWidthDp = (maxWidth.value - expandedOuterHorizPadDp.value * 2f).coerceAtLeast(0f)
                val bookScrollColumns = computeScrollableBookColumns(effectiveBookGridWidthDp)
                val measuredArticlesPerPage = computeArticleItemsPerPage(
                    availableHeightDp = maxHeight.value,
                    fontScale = density.fontScale,
                )
                LaunchedEffect(measuredArticlesPerPage) {
                    latestOnArticlesPerPageChange(measuredArticlesPerPage)
                }

                val useScrollableList = isTabConfigured && nonEInkMode && !currentListIsEmpty
                val showErrorBanner = isTabConfigured &&
                    (tabNeedsReauth || (!tabSyncError.isNullOrBlank() && !currentListIsEmpty))
                Column(modifier = Modifier.fillMaxSize()) {
                    if (showErrorBanner) {
                        HomeTabErrorBanner(
                            message = tabSyncError?.takeIf { it.isNotBlank() }
                                ?: "${activeProviderLabel ?: activeTabSlot.label} sign-in required.",
                            needsReauth = tabNeedsReauth,
                            horizontalPadding = rowHorizPadDp,
                            onReauth = if (tabNeedsReauth && activeAccount != null) {
                                { onReauthAccount(activeAccount.provider, activeTabSlot, activeAccount.id) }
                            } else {
                                null
                            },
                        )
                    }
                    Box(
                        modifier = Modifier
                            .weight(1f)
                            .fillMaxWidth()
                            .then(
                                if (!isTabConfigured || useScrollableList) {
                                    Modifier
                                } else {
                                    Modifier.eInkVerticalSwipe(
                                        threshold = 56.dp,
                                        onSwipeDown = {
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
                                    !tabSyncError.isNullOrBlank() -> "Sync failed: $tabSyncError\nPull down to retry."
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
                                        val scrollableNearEnd = if (feedFilter == FeedFilter.SEEN && !tabNeedsReauth && tabSyncError == null) {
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
                                                                    onClick = onMarkAllFeedUnseenSeen,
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
                                                    key = { _, doc -> doc.id },
                                                    onPullToRefresh = onSyncNow,
                                                    isRefreshing = isRefreshingIndicator,
                                                    onNearEnd = scrollableNearEnd,
                                                    isLoadingMore = feedFilter == FeedFilter.SEEN && isLoadingMoreFeed,
                                                    footerContent = footerContent,
                                                    modifier = Modifier.fillMaxSize(),
                                                ) { _, doc ->
                                                    ArticleRow(
                                                        doc = doc,
                                                        metaText = EInkFormatters.formatFeedMeta(
                                                            doc = doc,
                                                            isDownloading = doc.id in activeDownloads,
                                                            charsPerMinute = articleCharsPerMinute,
                                                        ),
                                                        isSeenDisplay = doc.isSeen || doc.id in sessionSeenIds,
                                                        titleMaxLines = 2,
                                                        snippetMaxLines = 2,
                                                        verticalPadding = 10.dp,
                                                        rowGap = 3.dp,
                                                        horizontalPadding = rowHorizPadDp,
                                                        onOpenDocument = { onOpenDocument(doc) },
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
                                        pageSize = effectiveArticlesPerPage,
                                        isSyncing = isTabSyncing,
                                        syncProgress = displayedSyncProgress,
                                        syncingMessage = activeSyncingMessage,
                                        emptyMessage = emptyMessage,
                                        onPageChange = onPageChange,
                                        onSwipePastEnd = swipePastEndHandler,
                                    ) { pageItems ->
                                        ArticleRowPage(
                                            items = pageItems,
                                            rowsPerPage = effectiveArticlesPerPage,
                                            activeDownloads = activeDownloads,
                                            readingCharsPerMinute = articleCharsPerMinute,
                                            metaFormatter = { d, isDl, cpm ->
                                                EInkFormatters.formatFeedMeta(d, isDl, cpm)
                                            },
                                            sessionSeenIds = sessionSeenIds,
                                            showSeenState = true,
                                            horizontalPadding = rowHorizPadDp,
                                            onOpenDocument = onOpenDocument,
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
                                    !tabSyncError.isNullOrBlank() -> "Sync failed: $tabSyncError\nPull down to retry."
                                    articleFilter == ArticleFilter.LATER -> "No articles in Later.\nPull down to refresh."
                                    else -> "Archive is empty.\nPull down to refresh."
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
                                                    key = { _, doc -> doc.id },
                                                    onPullToRefresh = onSyncNow,
                                                    isRefreshing = isRefreshingIndicator,
                                                    onNearEnd = if (!tabNeedsReauth && tabSyncError == null) swipePastEndHandler else null,
                                                    isLoadingMore = articleFilter == ArticleFilter.ARCHIVE && isLoadingMoreArchive,
                                                    modifier = Modifier.fillMaxSize(),
                                                ) { _, doc ->
                                                    ArticleRow(
                                                        doc = doc,
                                                        metaText = EInkFormatters.formatArticleMeta(
                                                            doc = doc,
                                                            isDownloading = doc.id in activeDownloads,
                                                            charsPerMinute = articleCharsPerMinute,
                                                        ),
                                                        isSeenDisplay = false,
                                                        titleMaxLines = 2,
                                                        snippetMaxLines = 2,
                                                        verticalPadding = 10.dp,
                                                        rowGap = 3.dp,
                                                        horizontalPadding = rowHorizPadDp,
                                                        onOpenDocument = { onOpenDocument(doc) },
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
                                        pageSize = effectiveArticlesPerPage,
                                        isSyncing = isTabSyncing,
                                        syncProgress = displayedSyncProgress,
                                        syncingMessage = activeSyncingMessage,
                                        emptyMessage = emptyMessage,
                                        onPageChange = onPageChange,
                                        onSwipePastEnd = swipePastEndHandler,
                                    ) { pageItems ->
                                        ArticleRowPage(
                                            items = pageItems,
                                            rowsPerPage = effectiveArticlesPerPage,
                                            activeDownloads = activeDownloads,
                                            readingCharsPerMinute = articleCharsPerMinute,
                                            metaFormatter = { d, isDl, cpm ->
                                                EInkFormatters.formatArticleMeta(d, isDl, cpm)
                                            },
                                            showSeenState = false,
                                            horizontalPadding = rowHorizPadDp,
                                            onOpenDocument = onOpenDocument,
                                        )
                                    }
                                }
                            }

                            HomeTab.BOOKS -> {
                                val emptyMessage = when {
                                    !tabSyncError.isNullOrBlank() -> "Sync failed: $tabSyncError\nPull down to retry."
                                    books.isEmpty() || bookShelfFilter == BookShelfFilter.ALL -> "No EPUB books.\nPull down to refresh."
                                    bookShelfFilter == BookShelfFilter.DONE -> "No finished or DNF books."
                                    else -> "No active books.\nCheck All or Done shelf, or pull down to refresh."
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
                                                    key = { _, item -> item.stableKey },
                                                    onPullToRefresh = onSyncNow,
                                                    isRefreshing = isRefreshingIndicator,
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
                                                    contentPadding = PaddingValues(horizontal = topBarHorizPadDp, vertical = 8.dp),
                                                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                                                    verticalArrangement = Arrangement.spacedBy(12.dp),
                                                    key = { _, item -> item.stableKey },
                                                    onPullToRefresh = onSyncNow,
                                                    isRefreshing = isRefreshingIndicator,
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

                        if (showTopSyncBanner) {
                            HomeSyncProgressBanner(
                                progress = displayedSyncProgress,
                                horizontalPadding = rowHorizPadDp,
                                modifier = Modifier.align(Alignment.TopCenter),
                            )
                        }

                        if (!nonEInkMode && showRefreshingToast) {
                            EInkToastBanner(
                                text = "Refreshing…",
                                modifier = Modifier
                                    .align(Alignment.BottomCenter)
                                    .padding(bottom = 12.dp),
                            )
                        }
                    }
                    }
                }

            EInkCollapsibleBar(
                collapseFraction = { barCollapseState.collapseFraction },
                collapseTowardTop = false,
            ) {
                Column(modifier = Modifier.fillMaxWidth()) {
                    if (isTabConfigured && selectedTab == HomeTab.BOOKS && continueReadingBook != null) {
                        EInkDivider(thickness = style.subtleBorderWidth)
                        HomeContinueReadingBar(
                            book = continueReadingBook,
                            isDownloading = continueReadingBook.id in activeDownloads,
                            horizontalPadding = rowHorizPadDp,
                            onOpenBook = { onOpenDocument(continueReadingBook) },
                            onOpenBookDetails = { onOpenBookDetails(continueReadingBook.id) },
                        )
                    }

                    EInkDivider(thickness = style.barDividerWidth)
                    HomeBottomTabBar(
                        selectedTab = selectedTab,
                        onSelectTab = onSelectTab,
                    )
                }
            }
        }

        if (selectedTab == HomeTab.BOOKS && showBooksSortSheet && !isInsideSeriesStack) {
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
            )
        }

        val detailsBook = selectedBookForDetails
        if (selectedTab == HomeTab.BOOKS && detailsBook != null) {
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
            )
        }
    }
    }
}

@Composable
private fun rememberPersistedHomeListState(
    slice: HomeSlice,
    itemCount: Int,
    resetKey: Int,
    getScrollPosition: (HomeSlice) -> HomeScrollPosition,
    getScrollGeneration: (HomeSlice) -> Int,
    onSaveScrollPosition: (HomeSlice, Int, Int, Int) -> Unit,
): LazyListState {
    val scrollGeneration = remember(slice, resetKey) { getScrollGeneration(slice) }
    val initialScroll = remember(slice, resetKey) {
        getScrollPosition(slice).clampForItemCount(itemCount)
    }
    val listState = rememberLazyListState(
        initialFirstVisibleItemIndex = initialScroll.firstVisibleItemIndex,
        initialFirstVisibleItemScrollOffset = initialScroll.firstVisibleItemScrollOffset,
    )
    PersistHomeScrollEffect(
        stateKey = listState,
        slice = slice,
        scrollGeneration = scrollGeneration,
        isScrollInProgress = { listState.isScrollInProgress },
        firstVisibleItemIndex = { listState.firstVisibleItemIndex },
        firstVisibleItemScrollOffset = { listState.firstVisibleItemScrollOffset },
        onSaveScrollPosition = onSaveScrollPosition,
    )
    return listState
}

@Composable
private fun rememberPersistedHomeGridState(
    slice: HomeSlice,
    itemCount: Int,
    resetKey: Int = 0,
    getScrollPosition: (HomeSlice) -> HomeScrollPosition,
    getScrollGeneration: (HomeSlice) -> Int,
    onSaveScrollPosition: (HomeSlice, Int, Int, Int) -> Unit,
): LazyGridState {
    val scrollGeneration = remember(slice, resetKey) { getScrollGeneration(slice) }
    val initialScroll = remember(slice, resetKey) {
        getScrollPosition(slice).clampForItemCount(itemCount)
    }
    val gridState = rememberLazyGridState(
        initialFirstVisibleItemIndex = initialScroll.firstVisibleItemIndex,
        initialFirstVisibleItemScrollOffset = initialScroll.firstVisibleItemScrollOffset,
    )
    PersistHomeScrollEffect(
        stateKey = gridState,
        slice = slice,
        scrollGeneration = scrollGeneration,
        isScrollInProgress = { gridState.isScrollInProgress },
        firstVisibleItemIndex = { gridState.firstVisibleItemIndex },
        firstVisibleItemScrollOffset = { gridState.firstVisibleItemScrollOffset },
        onSaveScrollPosition = onSaveScrollPosition,
    )
    return gridState
}

@Composable
private fun PersistHomeScrollEffect(
    stateKey: Any,
    slice: HomeSlice,
    scrollGeneration: Int,
    isScrollInProgress: () -> Boolean,
    firstVisibleItemIndex: () -> Int,
    firstVisibleItemScrollOffset: () -> Int,
    onSaveScrollPosition: (HomeSlice, Int, Int, Int) -> Unit,
) {
    val latestOnSaveScrollPosition by rememberUpdatedState(onSaveScrollPosition)
    LaunchedEffect(stateKey, slice, scrollGeneration) {
        snapshotFlow { isScrollInProgress() }
            .distinctUntilChanged()
            .collect { inProgress ->
                if (!inProgress) {
                    latestOnSaveScrollPosition(
                        slice,
                        firstVisibleItemIndex(),
                        firstVisibleItemScrollOffset(),
                        scrollGeneration,
                    )
                }
            }
    }
    DisposableEffect(stateKey, slice, scrollGeneration) {
        onDispose {
            latestOnSaveScrollPosition(
                slice,
                firstVisibleItemIndex(),
                firstVisibleItemScrollOffset(),
                scrollGeneration,
            )
        }
    }
}

@Composable
private fun HomeTopSegmentedToggle(
    options: List<String>,
    selectedIndex: Int,
    useEqualWeights: Boolean,
    onSelect: (Int) -> Unit,
) {
    EInkSegmentedToggle(
        options = options,
        selectedIndex = selectedIndex,
        onSelect = onSelect,
        minHeight = 32.dp,
        horizontalPadding = if (useEqualWeights) 6.dp else 12.dp,
        useEqualWeights = useEqualWeights,
        maxLines = 1,
        textStyle = EInkTypography.caption.copy(fontWeight = FontWeight.Bold),
    )
}

@Composable
private fun HomeBottomTabBar(
    selectedTab: HomeTab,
    onSelectTab: (HomeTab) -> Unit,
) {
    val colors = EInkTheme.colors
    val style = EInkTheme.style
    val innerRuleWidth = style.subtleBorderWidth
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .height(46.dp)
            .background(colors.background),
    ) {
        val tabs = listOf(
            HomeTab.FEED to "Feed",
            HomeTab.LATER to "Later",
            HomeTab.BOOKS to "Books",
        )
        tabs.forEachIndexed { index, (tab, label) ->
            if (index > 0) {
                Box(
                    modifier = Modifier
                        .width(innerRuleWidth)
                        .fillMaxHeight()
                        .background(colors.divider),
                )
            }
            val isSelected = selectedTab == tab
            Box(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxHeight()
                    .background(if (isSelected) colors.accent else colors.background)
                    .semantics { selected = isSelected }
                    .eInkClickable(role = Role.Tab) { onSelectTab(tab) },
                contentAlignment = Alignment.Center,
            ) {
                BasicText(
                    text = label,
                    style = EInkTypography.button.copy(
                        color = if (isSelected) colors.onAccent else colors.inkSecondary,
                    ),
                    maxLines = 1,
                )
            }
        }
    }
}

@Composable
private fun HomeContinueReadingBar(
    book: ReaderDocumentEntity,
    isDownloading: Boolean,
    horizontalPadding: Dp = 12.dp,
    onOpenBook: () -> Unit,
    onOpenBookDetails: () -> Unit,
) {
    val colors = EInkTheme.colors
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .defaultMinSize(minHeight = 42.dp)
            .background(colors.surface)
            .eInkCombinedClickable(
                contentDescription = EInkFormatters.formatContinueReadingContentDescription(book, isDownloading),
                onLongClick = onOpenBookDetails,
                onClick = onOpenBook,
            )
            .padding(horizontal = horizontalPadding, vertical = 6.dp),
        contentAlignment = Alignment.Center,
    ) {
        Row(
            modifier = Modifier
                .widthIn(max = 680.dp)
                .fillMaxWidth()
                .defaultMinSize(minHeight = 30.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            OpenBookGlyph(
                color = colors.ink,
                modifier = Modifier.size(16.dp),
            )
            BasicText(
                text = EInkFormatters.formatContinueReadingTitle(book),
                style = EInkTypography.button.copy(color = colors.ink),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f),
            )
            BasicText(
                text = EInkFormatters.formatBookStatusLabel(book, isDownloading),
                style = EInkTypography.caption.copy(
                    color = colors.inkSecondary,
                    fontWeight = FontWeight.Bold,
                    fontFeatureSettings = "tnum",
                ),
                maxLines = 1,
            )
            ChevronGlyph(
                color = colors.inkSecondary,
                directionLeft = false,
                modifier = Modifier.size(12.dp),
            )
        }
    }
}

@Composable
private fun HomeTabErrorBanner(
    message: String,
    needsReauth: Boolean,
    horizontalPadding: Dp,
    onReauth: (() -> Unit)?,
) {
    val colors = EInkTheme.colors
    val style = EInkTheme.style
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = horizontalPadding, vertical = 6.dp),
        contentAlignment = Alignment.Center,
    ) {
        Row(
            modifier = Modifier
                .widthIn(max = 680.dp)
                .fillMaxWidth()
                .background(colors.surface, EInkButtonShape)
                .border(width = style.controlBorderWidth, color = colors.danger, shape = EInkButtonShape)
                .padding(horizontal = 10.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            BasicText(
                text = message,
                style = EInkTypography.caption.copy(color = colors.danger),
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f),
            )
            if (needsReauth && onReauth != null) {
                EInkButton(
                    text = "Re-sign in",
                    onClick = onReauth,
                    filled = true,
                    minHeight = 32.dp,
                    contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp),
                    textStyle = EInkTypography.caption.copy(fontWeight = FontWeight.Bold),
                )
            }
        }
    }
}

@Composable
private fun UnconfiguredTabOnboarding(
    tab: TabSlot,
    descriptors: List<BackendDescriptor>,
    accounts: List<AccountRecord>,
    horizontalPadding: Dp,
    onUseAccountForTab: (TabSlot, AccountId) -> Unit,
    onConnectProvider: (ProviderType, TabSlot) -> Unit,
    onReauthAccount: (ProviderType, TabSlot, AccountId) -> Unit,
) {
    val colors = EInkTheme.colors
    val options = remember(tab, descriptors, accounts) {
        buildTabConnectOptions(
            tab = tab,
            descriptorsForTab = descriptors,
            accounts = accounts,
            includeLoginAnother = false,
        )
    }
    Box(
        modifier = Modifier.fillMaxSize(),
        contentAlignment = Alignment.Center,
    ) {
        Column(
            modifier = Modifier
                .widthIn(max = 600.dp)
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = horizontalPadding, vertical = 20.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            BasicText(
                text = "Connect a ${tab.label} Source",
                style = EInkTypography.headerTitle.copy(
                    color = colors.ink,
                    textAlign = androidx.compose.ui.text.style.TextAlign.Center,
                ),
            )
            BasicText(
                text = "Choose a service for your ${tab.label} tab.",
                style = EInkTypography.body.copy(
                    color = colors.inkSecondary,
                    textAlign = androidx.compose.ui.text.style.TextAlign.Center,
                ),
            )
            Spacer(modifier = Modifier.height(4.dp))
            for (option in options) {
                when (option) {
                    is TabConnectOption.UseAccount -> {
                        EInkButton(
                            text = option.label,
                            onClick = { onUseAccountForTab(tab, option.account.id) },
                            filled = option.isPrimary,
                            minHeight = 44.dp,
                            modifier = Modifier.fillMaxWidth(),
                        )
                    }
                    is TabConnectOption.ReauthAccount -> {
                        EInkButton(
                            text = option.label,
                            onClick = { onReauthAccount(option.account.provider, tab, option.account.id) },
                            filled = true,
                            minHeight = 44.dp,
                            modifier = Modifier.fillMaxWidth(),
                        )
                    }
                    is TabConnectOption.LoginNew -> {
                        EInkButton(
                            text = option.label,
                            onClick = { onConnectProvider(option.provider, tab) },
                            filled = false,
                            minHeight = 44.dp,
                            modifier = Modifier.fillMaxWidth(),
                        )
                    }
                }
            }
        }
    }
}

@Preview(widthDp = 320, heightDp = 533, showBackground = true)
@Composable
private fun BooksContinueReadingHomeKompaktPreview() {
    val rwAcc = AccountRecord(
        id = AccountId("readwise_legacy"),
        provider = ProviderType.READWISE,
        displayLabel = "Token \u2022\u2022\u2022\u20224f9a",
        credentials = com.epod.reader.backends.model.AuthCredentials.ReadwiseToken("tok", "sha"),
    )
    val expanseBook = ReaderDocumentEntity(
        id = "b1",
        tabSlot = TabSlot.BOOKS.name,
        kind = DocumentKinds.BOOK,
        location = DocumentLocations.LATER,
        shelf = "currently_reading",
        title = "Caliban's War",
        author = "James S. A. Corey",
        seriesName = "The Expanse",
        seriesIndex = 2f,
        readingProgress = 0.42f,
        isDownloaded = true,
    )
    val stack = BookLibraryItem.SeriesStack(
        seriesKey = "the expanse",
        seriesName = "The Expanse",
        books = listOf(expanseBook),
        representativeBook = expanseBook,
        totalCount = 9,
        doneCount = 1,
        readingCount = 1,
        hasReadingBook = true,
        activityTimestampMs = 100L,
        addedAtMs = 100L,
    )
    val singleBook = ReaderDocumentEntity(
        id = "b2",
        tabSlot = TabSlot.BOOKS.name,
        kind = DocumentKinds.BOOK,
        location = DocumentLocations.LATER,
        shelf = "want_to_read",
        title = "The Name of the Wind",
        author = "Patrick Rothfuss",
        seriesName = "Kingkiller",
        seriesIndex = 1f,
        readingProgress = 0f,
        isDownloaded = true,
    )
    val single = BookLibraryItem.SingleBook(
        book = singleBook,
        seriesKey = "kingkiller",
    )
    EInkTheme(nightModeSetting = NightModeSetting.OFF) {
        HomeScreen(
            selectedTab = HomeTab.BOOKS,
            articleFilter = ArticleFilter.LATER,
            laterArticles = emptyList(),
            archiveArticles = emptyList(),
            books = listOf(expanseBook, singleBook),
            organizedBooks = listOf(stack, single),
            continueReadingBook = expanseBook,
            bookShelfCounts = mapOf(
                BookShelfFilter.ALL to 2,
                BookShelfFilter.ACTIVE to 2,
                BookShelfFilter.DONE to 0,
            ),
            laterPage = 0,
            archivePage = 0,
            booksPage = 0,
            activeDownloads = emptySet(),
            accountSnapshot = AccountStoreSnapshot(
                legacyMigrationDone = true,
                accounts = listOf(rwAcc),
                tabBindings = mapOf(TabSlot.BOOKS to rwAcc.id),
            ),
            onSelectTab = {},
            onSelectArticleFilter = {},
            onLaterPageChange = {},
            onArchivePageChange = {},
            onBooksPageChange = {},
            onResetPageToZero = {},
            onSyncNow = {},
            onOpenSettings = {},
            onOpenDocument = {},
            peekCachedCover = { null },
            loadCoverBitmap = { null },
        )
    }
}

@Preview(widthDp = 320, heightDp = 533, showBackground = true)
@Composable
private fun UnconfiguredFeedHomeKompaktPreview() {
    val rwAcc = AccountRecord(
        id = AccountId("readwise_1"),
        provider = ProviderType.READWISE,
        displayLabel = "Token \u2022\u2022\u2022\u20224f9a",
        credentials = com.epod.reader.backends.model.AuthCredentials.ReadwiseToken("tok", "sha"),
    )
    EInkTheme(nightModeSetting = NightModeSetting.OFF) {
        com.epod.eink.ui.components.KompaktPreviewContainer(
            mode = com.epod.eink.preview.KompaktPreviewMode.OFF,
            onExitPreview = {},
        ) {
            HomeScreen(
                selectedTab = HomeTab.FEED,
                articleFilter = ArticleFilter.LATER,
                laterArticles = emptyList(),
                archiveArticles = emptyList(),
                books = emptyList(),
                laterPage = 0,
                archivePage = 0,
                booksPage = 0,
                activeDownloads = emptySet(),
                accountSnapshot = AccountStoreSnapshot(
                    legacyMigrationDone = true,
                    accounts = listOf(rwAcc),
                    tabBindings = mapOf(TabSlot.LATER to rwAcc.id),
                ),
                allDescriptors = listOf(
                    BackendDescriptor(
                        provider = ProviderType.READWISE,
                        displayName = "Readwise",
                        supportedTabs = ProviderType.READWISE.supportedTabs,
                        authSpec = com.epod.reader.backends.model.AuthSpec.TokenAuth(
                            helperText = "readwise.io/access_token",
                        ),
                        capabilitiesByTab = emptyMap(),
                    ),
                ),
                onSelectTab = {},
                onSelectArticleFilter = {},
                onLaterPageChange = {},
                onArchivePageChange = {},
                onBooksPageChange = {},
                onResetPageToZero = {},
                onSyncNow = {},
                onOpenSettings = {},
                onOpenDocument = {},
                peekCachedCover = { null },
                loadCoverBitmap = { null },
            )
        }
    }
}
