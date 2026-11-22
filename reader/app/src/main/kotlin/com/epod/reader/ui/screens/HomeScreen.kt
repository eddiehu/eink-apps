package com.epod.reader.ui.screens

import android.graphics.Bitmap
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.BasicText
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import com.epod.reader.data.ReaderDocumentEntity
import com.epod.reader.data.ReadingPaceTracker
import com.epod.reader.data.SyncProgress
import com.epod.reader.ui.ArticleFilter
import com.epod.reader.ui.FeedFilter
import com.epod.reader.ui.HomePaginationHelper
import com.epod.reader.ui.HomeTab
import com.epod.reader.ui.ReaderViewModel
import com.epod.eink.ui.components.EInkButton
import com.epod.eink.ui.components.EInkButtonShape
import com.epod.eink.ui.components.EInkDivider
import com.epod.eink.ui.components.EInkIconButton
import com.epod.eink.ui.components.EInkScrollableGrid
import com.epod.eink.ui.components.EInkScrollableList
import com.epod.eink.ui.components.EInkSegmentedToggle
import com.epod.eink.ui.components.EInkTopBar
import com.epod.eink.ui.components.InstantPageFlipContainer
import com.epod.eink.ui.components.SettingsGearGlyph
import com.epod.eink.ui.components.eInkClickable
import com.epod.eink.ui.components.eInkPollIntervalMs
import com.epod.eink.ui.components.eInkVerticalSwipe
import com.epod.eink.ui.theme.DayEInkColors
import com.epod.eink.ui.theme.EInkTheme
import com.epod.eink.ui.theme.EInkTypography
import com.epod.reader.ui.components.BookCoverFallback
import com.epod.reader.ui.components.CloudDownloadGlyph
import com.epod.reader.ui.components.EInkFormatters
import com.epod.reader.ui.components.EyeGlyph
import com.epod.reader.ui.components.HeartGlyph
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.isActive

private const val SYNC_PROGRESS_POLL_INTERVAL_MS = 5_000L
private val EMPTY_SYNC_PROGRESS_FLOW: StateFlow<SyncProgress> = MutableStateFlow(SyncProgress())

@Composable
fun HomeScreen(
    selectedTab: HomeTab,
    feedFilter: FeedFilter = FeedFilter.UNSEEN,
    articleFilter: ArticleFilter,
    feedUnseenArticles: List<ReaderDocumentEntity> = emptyList(),
    feedSeenArticles: List<ReaderDocumentEntity> = emptyList(),
    laterArticles: List<ReaderDocumentEntity>,
    archiveArticles: List<ReaderDocumentEntity>,
    activeBooks: List<ReaderDocumentEntity>,
    feedUnseenPage: Int = 0,
    feedSeenPage: Int = 0,
    feedItemsPerPage: Int = ReaderViewModel.FEED_ITEMS_PER_PAGE,
    laterPage: Int,
    archivePage: Int,
    booksPage: Int,
    sessionSeenIds: Set<String> = emptySet(),
    nonEInkMode: Boolean = false,
    isScreenInteractive: Boolean = true,
    activeDownloads: Set<String>,
    readingCharsPerMinute: Float = ReadingPaceTracker.DEFAULT_CHARS_PER_MINUTE,
    isSyncing: Boolean,
    isLoadingMoreFeed: Boolean = false,
    isLoadingMoreArchive: Boolean = false,
    syncProgressFlow: StateFlow<SyncProgress> = EMPTY_SYNC_PROGRESS_FLOW,
    syncError: String?,
    onSelectTab: (HomeTab) -> Unit,
    onSelectFeedFilter: (FeedFilter) -> Unit = {},
    onSelectArticleFilter: (ArticleFilter) -> Unit,
    onFeedUnseenPageChange: (Int) -> Unit = {},
    onFeedSeenPageChange: (Int) -> Unit = {},
    onFeedItemsPerPageChange: (Int) -> Unit = {},
    onAdvancePastFinalFeedUnseenPage: () -> Unit = {},
    onAdvancePastFinalFeedSeenPage: () -> Unit = {},
    onMarkFeedArticlesSeenOnScroll: (List<String>) -> Unit = {},
    onMarkAllFeedUnseenSeen: () -> Unit = {},
    onLaterPageChange: (Int) -> Unit,
    onArchivePageChange: (Int) -> Unit,
    onAdvancePastFinalArchivePage: () -> Unit = {},
    onBooksPageChange: (Int) -> Unit,
    onResetPageToZero: () -> Unit,
    onSyncNow: () -> Unit,
    onOpenSettings: () -> Unit,
    onOpenDocument: (ReaderDocumentEntity) -> Unit,
    peekCachedCover: (String) -> Bitmap?,
    loadCoverBitmap: suspend (ReaderDocumentEntity) -> Bitmap?,
    modifier: Modifier = Modifier,
) {
    val colors = EInkTheme.colors
    var refreshToastTrigger by remember { mutableIntStateOf(0) }
    var showRefreshingToast by remember { mutableStateOf(false) }

    // Sync/download progress cadence: 5s in E-Ink mode, 1s in non-E-Ink mode (0 Hz when idle, screen-off, or off-RESUMED)
    val lifecycleOwner = LocalLifecycleOwner.current
    var displayedSyncProgress by remember(syncProgressFlow) { mutableStateOf(syncProgressFlow.value) }
    LaunchedEffect(isSyncing, isScreenInteractive, nonEInkMode, lifecycleOwner, syncProgressFlow) {
        displayedSyncProgress = syncProgressFlow.value
        if (!isSyncing || !isScreenInteractive) return@LaunchedEffect
        val pollIntervalMs = eInkPollIntervalMs(
            nonEInkMode = nonEInkMode,
            eInkIntervalMs = SYNC_PROGRESS_POLL_INTERVAL_MS,
        )
        lifecycleOwner.lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            displayedSyncProgress = syncProgressFlow.value
            while (isActive) {
                delay(pollIntervalMs)
                displayedSyncProgress = syncProgressFlow.value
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
    val effectiveFeedItemsPerPage = feedItemsPerPage.coerceAtLeast(ReaderViewModel.FEED_ITEMS_PER_PAGE)
    val feedTotalPages = ReaderViewModel.homePageCount(
        activeFeedItems.size,
        effectiveFeedItemsPerPage,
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
        ReaderViewModel.SAVED_ARTICLES_PER_PAGE,
    )
    val booksTotalPages = ReaderViewModel.homePageCount(
        activeBooks.size,
        ReaderViewModel.BOOKS_PER_PAGE,
    )

    val (activePage, activeTotalPages) = when (selectedTab) {
        HomeTab.FEED -> currentFeedPage.coerceIn(0, feedTotalPages - 1) to feedTotalPages
        HomeTab.LATER -> currentArticlePage.coerceIn(0, articlesTotalPages - 1) to articlesTotalPages
        HomeTab.BOOKS -> booksPage.coerceIn(0, booksTotalPages - 1) to booksTotalPages
    }

    Column(
        modifier = modifier
            .fillMaxSize()
            .background(colors.background),
    ) {
        EInkTopBar(
            leftContent = {
                when (selectedTab) {
                    HomeTab.FEED -> {
                        HomeTopSegmentedToggle(
                            options = listOf("Unseen", "Seen"),
                            selectedIndex = if (feedFilter == FeedFilter.UNSEEN) 0 else 1,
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
                            onSelect = { idx ->
                                onSelectArticleFilter(
                                    if (idx == 0) ArticleFilter.LATER else ArticleFilter.ARCHIVE,
                                )
                            },
                        )
                    }

                    HomeTab.BOOKS -> {
                        BasicText(
                            text = "Books (${activeBooks.size})",
                            style = EInkTypography.headerTitle.copy(color = colors.ink),
                            maxLines = 1,
                            modifier = Modifier.padding(start = 2.dp),
                        )
                    }
                }
            },
            rightContent = {
                if (!nonEInkMode && activeTotalPages > 1) {
                    EInkButton(
                        text = "${activePage + 1} / $activeTotalPages",
                        onClick = onResetPageToZero,
                        minHeight = 32.dp,
                        borderWidth = 2.dp,
                        contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp),
                        contentDescription = "Page ${activePage + 1} of $activeTotalPages, tap to jump to page 1",
                        textStyle = EInkTypography.caption.copy(
                            fontWeight = FontWeight.Bold,
                            fontFeatureSettings = "tnum",
                        ),
                    )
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

        val currentListIsEmpty = when (selectedTab) {
            HomeTab.FEED -> activeFeedItems.isEmpty()
            HomeTab.LATER -> activeArticles.isEmpty()
            HomeTab.BOOKS -> activeBooks.isEmpty()
        }
        val showTopSyncBanner = !currentListIsEmpty &&
            displayedSyncProgress.active &&
            (displayedSyncProgress.isInitialSync || displayedSyncProgress.total > 0)

        val latestOnFeedItemsPerPageChange by rememberUpdatedState(onFeedItemsPerPageChange)

        BoxWithConstraints(
            modifier = Modifier
                .weight(1f)
                .fillMaxWidth(),
        ) {
            val density = LocalDensity.current
            val bookScrollColumns = computeScrollableBookColumns(maxWidth.value)
            val measuredFeedItemsPerPage = computeFeedItemsPerPage(
                availableHeightDp = maxHeight.value,
                fontScale = density.fontScale,
            )
            LaunchedEffect(measuredFeedItemsPerPage) {
                latestOnFeedItemsPerPageChange(measuredFeedItemsPerPage)
            }

            Column(modifier = Modifier.fillMaxSize()) {
                if (showTopSyncBanner) {
                    HomeSyncProgressBanner(progress = displayedSyncProgress)
                    EInkDivider(thickness = 1.dp)
                }

                val useScrollableList = nonEInkMode && !currentListIsEmpty
                Box(
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxWidth()
                        .then(
                            if (useScrollableList) {
                                Modifier
                            } else {
                                Modifier.eInkVerticalSwipe(
                                    threshold = 56.dp,
                                    onSwipeDown = {
                                        refreshToastTrigger++
                                        onSyncNow()
                                    },
                                )
                            },
                        ),
                ) {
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
                                !syncError.isNullOrBlank() -> "Sync failed: $syncError\nPull down to retry."
                                feedFilter == FeedFilter.UNSEEN -> "All caught up.\nPull down to refresh."
                                else -> "No seen feed items.\nPull down to refresh."
                            }
                            if (nonEInkMode) {
                                if (activeFeedItems.isEmpty()) {
                                    HomeTabEmptyBody(
                                        isSyncing = isSyncing,
                                        syncProgress = displayedSyncProgress,
                                        syncingMessage = "Syncing Readwise feed…",
                                        emptyMessage = emptyMessage,
                                    )
                                } else {
                                    val scrollableNearEnd = if (feedFilter == FeedFilter.SEEN && syncError == null) {
                                        onAdvancePastFinalFeedSeenPage
                                    } else {
                                        null
                                    }
                                    key(selectedTab, feedFilter) {
                                        val listState = rememberLazyListState()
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
                                                            .padding(horizontal = 12.dp, vertical = 14.dp),
                                                        contentAlignment = Alignment.Center,
                                                    ) {
                                                        EInkButton(
                                                            text = "Mark All Seen",
                                                            onClick = onMarkAllFeedUnseenSeen,
                                                            minHeight = 36.dp,
                                                            borderWidth = 2.dp,
                                                            contentPadding = PaddingValues(horizontal = 16.dp, vertical = 6.dp),
                                                        )
                                                    }
                                                }
                                            }
                                        } else {
                                            null
                                        }
                                        Box(
                                            modifier = Modifier.fillMaxSize(),
                                            contentAlignment = Alignment.TopCenter,
                                        ) {
                                            EInkScrollableList(
                                                items = activeFeedItems,
                                                state = listState,
                                                key = { _, doc -> doc.id },
                                                onPullToRefresh = {
                                                    refreshToastTrigger++
                                                    onSyncNow()
                                                },
                                                onNearEnd = scrollableNearEnd,
                                                isLoadingMore = feedFilter == FeedFilter.SEEN && isLoadingMoreFeed,
                                                footerContent = footerContent,
                                                modifier = Modifier
                                                    .widthIn(max = 680.dp)
                                                    .fillMaxSize(),
                                            ) { _, doc ->
                                                FeedArticleRow(
                                                    doc = doc,
                                                    isSeenDisplay = doc.isSeen || doc.id in sessionSeenIds,
                                                    isDownloading = doc.id in activeDownloads,
                                                    readingCharsPerMinute = readingCharsPerMinute,
                                                    titleMaxLines = 2,
                                                    snippetMaxLines = 2,
                                                    verticalPadding = 10.dp,
                                                    rowGap = 3.dp,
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
                                    pageSize = effectiveFeedItemsPerPage,
                                    isSyncing = isSyncing,
                                    syncProgress = displayedSyncProgress,
                                    syncingMessage = "Syncing Readwise feed…",
                                    emptyMessage = emptyMessage,
                                    onPageChange = onPageChange,
                                    onSwipePastEnd = swipePastEndHandler,
                                ) { pageItems ->
                                    Box(
                                        modifier = Modifier.fillMaxSize(),
                                        contentAlignment = Alignment.TopCenter,
                                    ) {
                                        Box(
                                            modifier = Modifier
                                                .widthIn(max = 680.dp)
                                                .fillMaxSize(),
                                        ) {
                                            FeedRowPage(
                                                items = pageItems,
                                                rowsPerPage = effectiveFeedItemsPerPage,
                                                sessionSeenIds = sessionSeenIds,
                                                activeDownloads = activeDownloads,
                                                readingCharsPerMinute = readingCharsPerMinute,
                                                onOpenDocument = onOpenDocument,
                                            )
                                        }
                                    }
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
                                !syncError.isNullOrBlank() -> "Sync failed: $syncError\nPull down to retry."
                                articleFilter == ArticleFilter.LATER -> "No articles in Later.\nPull down to refresh."
                                else -> "Archive is empty.\nPull down to refresh."
                            }
                            if (nonEInkMode) {
                                if (activeArticles.isEmpty()) {
                                    HomeTabEmptyBody(
                                        isSyncing = isSyncing,
                                        syncProgress = displayedSyncProgress,
                                        syncingMessage = "Syncing Later articles…",
                                        emptyMessage = emptyMessage,
                                    )
                                } else {
                                    key(selectedTab, articleFilter) {
                                        val listState = rememberLazyListState()
                                        Box(
                                            modifier = Modifier.fillMaxSize(),
                                            contentAlignment = Alignment.TopCenter,
                                        ) {
                                            EInkScrollableList(
                                                items = activeArticles,
                                                state = listState,
                                                key = { _, doc -> doc.id },
                                                onPullToRefresh = {
                                                    refreshToastTrigger++
                                                    onSyncNow()
                                                },
                                                onNearEnd = if (syncError == null) swipePastEndHandler else null,
                                                isLoadingMore = articleFilter == ArticleFilter.ARCHIVE && isLoadingMoreArchive,
                                                modifier = Modifier
                                                    .widthIn(max = 680.dp)
                                                    .fillMaxSize(),
                                            ) { _, doc ->
                                                SavedArticleRow(
                                                    doc = doc,
                                                    isDownloading = doc.id in activeDownloads,
                                                    readingCharsPerMinute = readingCharsPerMinute,
                                                    titleMaxLines = 2,
                                                    verticalPadding = 10.dp,
                                                    rowGap = 3.dp,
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
                                    pageSize = ReaderViewModel.SAVED_ARTICLES_PER_PAGE,
                                    isSyncing = isSyncing,
                                    syncProgress = displayedSyncProgress,
                                    syncingMessage = "Syncing Later articles…",
                                    emptyMessage = emptyMessage,
                                    onPageChange = onPageChange,
                                    onSwipePastEnd = swipePastEndHandler,
                                ) { pageItems ->
                                    Box(
                                        modifier = Modifier.fillMaxSize(),
                                        contentAlignment = Alignment.TopCenter,
                                    ) {
                                        Box(
                                            modifier = Modifier
                                                .widthIn(max = 680.dp)
                                                .fillMaxSize(),
                                        ) {
                                            SavedArticlesSixRowPage(
                                                items = pageItems,
                                                activeDownloads = activeDownloads,
                                                readingCharsPerMinute = readingCharsPerMinute,
                                                onOpenDocument = onOpenDocument,
                                            )
                                        }
                                    }
                                }
                            }
                        }

                        HomeTab.BOOKS -> {
                            val emptyMessage = when {
                                !syncError.isNullOrBlank() -> "Sync failed: $syncError\nPull down to retry."
                                else -> "No active EPUB books.\nPull down to refresh."
                            }
                            if (nonEInkMode) {
                                if (activeBooks.isEmpty()) {
                                    HomeTabEmptyBody(
                                        isSyncing = isSyncing,
                                        syncProgress = displayedSyncProgress,
                                        syncingMessage = "Syncing Readwise books…",
                                        emptyMessage = emptyMessage,
                                    )
                                } else {
                                    EInkScrollableGrid(
                                        items = activeBooks,
                                        columns = bookScrollColumns,
                                        contentPadding = PaddingValues(horizontal = 10.dp, vertical = 8.dp),
                                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                                        verticalArrangement = Arrangement.spacedBy(12.dp),
                                        key = { _, book -> book.id },
                                        onPullToRefresh = {
                                            refreshToastTrigger++
                                            onSyncNow()
                                        },
                                        modifier = Modifier.fillMaxSize(),
                                    ) { _, book ->
                                        key(book.id, nonEInkMode) {
                                            BookGridCell(
                                                book = book,
                                                nonEInkMode = nonEInkMode,
                                                isDownloading = book.id in activeDownloads,
                                                scrollable = true,
                                                onClick = { onOpenDocument(book) },
                                                peekCachedCover = peekCachedCover,
                                                loadCoverBitmap = loadCoverBitmap,
                                            )
                                        }
                                    }
                                }
                            } else {
                                HomePagedTabBody(
                                    items = activeBooks,
                                    currentPage = activePage,
                                    pageSize = ReaderViewModel.BOOKS_PER_PAGE,
                                    isSyncing = isSyncing,
                                    syncProgress = displayedSyncProgress,
                                    syncingMessage = "Syncing Readwise books…",
                                    emptyMessage = emptyMessage,
                                    onPageChange = onBooksPageChange,
                                ) { pageItems ->
                                    Box(
                                        modifier = Modifier.fillMaxSize(),
                                        contentAlignment = Alignment.TopCenter,
                                    ) {
                                        Box(
                                            modifier = Modifier
                                                .widthIn(max = 680.dp)
                                                .fillMaxSize(),
                                        ) {
                                            BooksTwoByTwoGridPage(
                                                books = pageItems,
                                                nonEInkMode = nonEInkMode,
                                                activeDownloads = activeDownloads,
                                                onOpenDocument = onOpenDocument,
                                                peekCachedCover = peekCachedCover,
                                                loadCoverBitmap = loadCoverBitmap,
                                            )
                                        }
                                    }
                                }
                            }
                        }
                    }

                    if (showRefreshingToast) {
                        Box(
                            modifier = Modifier
                                .align(Alignment.BottomCenter)
                                .padding(bottom = 12.dp)
                                .clip(EInkButtonShape)
                                .background(colors.ink, EInkButtonShape)
                                .padding(horizontal = 14.dp, vertical = 7.dp),
                            contentAlignment = Alignment.Center,
                        ) {
                            BasicText(
                                text = "Refreshing…",
                                style = EInkTypography.caption.copy(
                                    color = colors.background,
                                    fontWeight = FontWeight.Bold,
                                ),
                                maxLines = 1,
                            )
                        }
                    }
                }
            }
        }

        EInkDivider(thickness = 2.dp)
        HomeBottomTabBar(
            selectedTab = selectedTab,
            onSelectTab = onSelectTab,
        )
    }
}

@Composable
private fun HomeTopSegmentedToggle(
    options: List<String>,
    selectedIndex: Int,
    onSelect: (Int) -> Unit,
) {
    EInkSegmentedToggle(
        options = options,
        selectedIndex = selectedIndex,
        onSelect = onSelect,
        minHeight = 32.dp,
        horizontalPadding = 12.dp,
        useEqualWeights = false,
        textStyle = EInkTypography.caption.copy(fontWeight = FontWeight.Bold),
    )
}

@Composable
private fun <T> HomePagedTabBody(
    items: List<T>,
    currentPage: Int,
    pageSize: Int,
    isSyncing: Boolean,
    syncProgress: SyncProgress,
    syncingMessage: String,
    emptyMessage: String,
    onPageChange: (Int) -> Unit,
    onSwipePastEnd: (() -> Unit)? = null,
    pageContent: @Composable (List<T>) -> Unit,
) {
    val totalPages = ReaderViewModel.homePageCount(items.size, pageSize)
    val activePage = currentPage.coerceIn(0, totalPages - 1)
    val pageItems = remember(items, activePage, pageSize) {
        if (items.isEmpty()) {
            emptyList()
        } else {
            val startIdx = activePage * pageSize
            items.subList(startIdx, minOf(startIdx + pageSize, items.size))
        }
    }
    InstantPageFlipContainer(
        currentPage = activePage,
        totalPages = totalPages,
        onPageChange = onPageChange,
        onSwipePastEnd = onSwipePastEnd,
        modifier = Modifier.fillMaxSize(),
    ) {
        if (items.isEmpty()) {
            HomeTabEmptyBody(
                isSyncing = isSyncing,
                syncProgress = syncProgress,
                syncingMessage = syncingMessage,
                emptyMessage = emptyMessage,
            )
        } else {
            pageContent(pageItems)
        }
    }
}

@Composable
private fun HomeTabEmptyBody(
    isSyncing: Boolean,
    syncProgress: SyncProgress,
    syncingMessage: String,
    emptyMessage: String,
) {
    if (isSyncing || syncProgress.active) {
        HomeSyncEmptyState(
            progress = syncProgress,
            fallbackMessage = syncingMessage,
        )
    } else {
        HomeEmptyState(message = emptyMessage)
    }
}

@Composable
private fun HomeSyncProgressBanner(progress: SyncProgress) {
    val colors = EInkTheme.colors
    val label = progress.message.ifBlank { "Syncing with Readwise…" }
    val countText = formatSyncCountLabel(progress)

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .background(colors.background)
            .padding(horizontal = 12.dp, vertical = 6.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            BasicText(
                text = label,
                style = EInkTypography.caption.copy(
                    color = colors.ink,
                    fontWeight = FontWeight.Bold,
                ),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier
                    .weight(1f, fill = false)
                    .padding(end = 8.dp),
            )
            if (countText.isNotEmpty()) {
                BasicText(
                    text = countText,
                    style = EInkTypography.caption.copy(
                        color = colors.ink,
                        fontFeatureSettings = "tnum",
                    ),
                    maxLines = 1,
                )
            }
        }
        EInkSyncProgressBar(
            fraction = progress.fraction,
            barHeight = 5.dp,
        )
    }
}

@Composable
private fun HomeSyncEmptyState(
    progress: SyncProgress,
    fallbackMessage: String,
) {
    val colors = EInkTheme.colors
    val title = progress.message.ifBlank { fallbackMessage }
    val countText = formatSyncCountLabel(progress)

    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(horizontal = 28.dp, vertical = 24.dp),
        verticalArrangement = Arrangement.Center,
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        BasicText(
            text = title,
            style = EInkTypography.rowTitle.copy(
                color = colors.ink,
                textAlign = TextAlign.Center,
            ),
        )
        Spacer(modifier = Modifier.height(12.dp))
        EInkSyncProgressBar(
            fraction = progress.fraction,
            barHeight = 8.dp,
        )
        if (countText.isNotEmpty()) {
            Spacer(modifier = Modifier.height(8.dp))
            BasicText(
                text = countText,
                style = EInkTypography.caption.copy(
                    color = colors.ink,
                    fontFeatureSettings = "tnum",
                    textAlign = TextAlign.Center,
                ),
                maxLines = 1,
            )
        }
    }
}

@Composable
private fun EInkSyncProgressBar(
    fraction: Float?,
    barHeight: Dp,
) {
    val colors = EInkTheme.colors
    val fillFraction = fraction?.coerceIn(0f, 1f) ?: 0.22f
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .height(barHeight)
            .border(width = 1.5.dp, color = colors.ink),
    ) {
        if (fillFraction > 0f) {
            Box(
                modifier = Modifier
                    .fillMaxHeight()
                    .fillMaxWidth(fillFraction)
                    .background(colors.ink),
            )
        }
    }
}

private fun formatSyncCountLabel(progress: SyncProgress): String {
    if (progress.total > 0) {
        val pct = EInkFormatters.formatProgressPercent(
            progress.completed.toFloat() / progress.total.toFloat(),
        )
        return "${progress.completed} / ${progress.total} · $pct%"
    }
    if (progress.completed > 0) {
        return "${progress.completed} synced"
    }
    return ""
}

@Composable
private fun HomeEmptyState(message: String) {
    val colors = EInkTheme.colors
    Box(
        modifier = Modifier
            .fillMaxSize()
            .padding(24.dp),
        contentAlignment = Alignment.Center,
    ) {
        BasicText(
            text = message,
            style = EInkTypography.body.copy(
                color = colors.ink,
                textAlign = TextAlign.Center,
            ),
        )
    }
}

internal fun computeScrollableBookColumns(availableWidthDp: Float): Int {
    val safeWidth = availableWidthDp.takeIf { it.isFinite() && it > 0f } ?: 320f
    return when {
        safeWidth >= 760f -> 4
        safeWidth >= 520f -> 3
        else -> 2
    }
}

internal data class SavedArticleRowLayoutSpec(
    val slotHeightDp: Float,
    val titleMaxLines: Int,
    val verticalPaddingDp: Float,
    val rowGapDp: Float,
)

internal fun computeSavedArticleRowLayout(
    availableHeightDp: Float,
    fontScale: Float = 1f,
    rowsPerPage: Int = ReaderViewModel.SAVED_ARTICLES_PER_PAGE,
): SavedArticleRowLayoutSpec {
    val safeRows = rowsPerPage.coerceAtLeast(1)
    val safeScale = fontScale.coerceAtLeast(0.85f)
    val dividerTotalDp = (safeRows - 1).toFloat()
    val slotHeightDp = ((availableHeightDp - dividerTotalDp) / safeRows.toFloat()).coerceAtLeast(0f)
    // 2 lines of EInkTypography.rowTitle (2 * 20sp = 40sp) + 1 line of caption (17sp) = 57sp
    val twoLineTextDp = 57f * safeScale
    return when {
        slotHeightDp >= twoLineTextDp + 15f -> SavedArticleRowLayoutSpec(
            slotHeightDp = slotHeightDp,
            titleMaxLines = 2,
            verticalPaddingDp = 6f,
            rowGapDp = 3f,
        )
        slotHeightDp >= twoLineTextDp + 10f -> SavedArticleRowLayoutSpec(
            slotHeightDp = slotHeightDp,
            titleMaxLines = 2,
            verticalPaddingDp = 4f,
            rowGapDp = 2f,
        )
        slotHeightDp >= twoLineTextDp + 6f -> SavedArticleRowLayoutSpec(
            slotHeightDp = slotHeightDp,
            titleMaxLines = 2,
            verticalPaddingDp = 2f,
            rowGapDp = 2f,
        )
        slotHeightDp >= twoLineTextDp + 3f -> SavedArticleRowLayoutSpec(
            slotHeightDp = slotHeightDp,
            titleMaxLines = 2,
            verticalPaddingDp = 1f,
            rowGapDp = 1f,
        )
        else -> SavedArticleRowLayoutSpec(
            slotHeightDp = slotHeightDp,
            titleMaxLines = 1,
            verticalPaddingDp = 2f,
            rowGapDp = 2f,
        )
    }
}

internal data class FeedRowLayoutSpec(
    val slotHeightDp: Float,
    val titleMaxLines: Int,
    val snippetMaxLines: Int,
    val verticalPaddingDp: Float,
    val rowGapDp: Float,
)

internal fun computeFeedItemsPerPage(
    availableHeightDp: Float,
    fontScale: Float = 1f,
): Int {
    val safeScale = fontScale.coerceAtLeast(0.85f)
    // 2 lines title (2 * 20sp = 40sp) + 1 line meta (17sp) + 2 lines snippet (34sp) = 91sp
    val twoLineTitleTwoLineSnippetDp = 91f * safeScale
    // 2 * 3dp inter-line gaps + 2 * 9dp minimum top/bottom breathing room = 24dp
    val minDynamicSlotDp = twoLineTitleTwoLineSnippetDp + 24f
    val fit = ((availableHeightDp + 1f) / (minDynamicSlotDp + 1f)).toInt()
    return fit.coerceAtLeast(ReaderViewModel.FEED_ITEMS_PER_PAGE)
}

internal fun computeFeedRowLayout(
    availableHeightDp: Float,
    fontScale: Float = 1f,
    rowsPerPage: Int = ReaderViewModel.FEED_ITEMS_PER_PAGE,
): FeedRowLayoutSpec {
    val safeRows = rowsPerPage.coerceAtLeast(1)
    val safeScale = fontScale.coerceAtLeast(0.85f)
    val dividerTotalDp = (safeRows - 1).toFloat()
    val slotHeightDp = ((availableHeightDp - dividerTotalDp) / safeRows.toFloat()).coerceAtLeast(0f)
    // 2 lines title (40sp) + 1 line meta (17sp) + 2 lines snippet (34sp) = 91sp
    val twoLineTitleTwoLineSnippetDp = 91f * safeScale
    // 2 lines title (40sp) + 1 line meta (17sp) + 1 line snippet (17sp) = 74sp
    val twoLineTitleOneLineSnippetDp = 74f * safeScale
    // 1 line title (20sp) + 1 line meta (17sp) + 1 line snippet (17sp) = 54sp
    val oneLineTitleOneLineSnippetDp = 54f * safeScale
    return when {
        slotHeightDp >= twoLineTitleTwoLineSnippetDp + 24f -> FeedRowLayoutSpec(
            slotHeightDp = slotHeightDp,
            titleMaxLines = 2,
            snippetMaxLines = 2,
            verticalPaddingDp = 9f,
            rowGapDp = 3f,
        )
        slotHeightDp >= twoLineTitleTwoLineSnippetDp + 14f -> FeedRowLayoutSpec(
            slotHeightDp = slotHeightDp,
            titleMaxLines = 2,
            snippetMaxLines = 2,
            verticalPaddingDp = 5f,
            rowGapDp = 2f,
        )
        slotHeightDp >= twoLineTitleTwoLineSnippetDp + 8f -> FeedRowLayoutSpec(
            slotHeightDp = slotHeightDp,
            titleMaxLines = 2,
            snippetMaxLines = 2,
            verticalPaddingDp = 2f,
            rowGapDp = 2f,
        )
        slotHeightDp >= twoLineTitleOneLineSnippetDp + 12f -> FeedRowLayoutSpec(
            slotHeightDp = slotHeightDp,
            titleMaxLines = 2,
            snippetMaxLines = 1,
            verticalPaddingDp = 4f,
            rowGapDp = 2f,
        )
        slotHeightDp >= twoLineTitleOneLineSnippetDp + 6f -> FeedRowLayoutSpec(
            slotHeightDp = slotHeightDp,
            titleMaxLines = 2,
            snippetMaxLines = 1,
            verticalPaddingDp = 1f,
            rowGapDp = 2f,
        )
        slotHeightDp >= oneLineTitleOneLineSnippetDp + 8f -> FeedRowLayoutSpec(
            slotHeightDp = slotHeightDp,
            titleMaxLines = 1,
            snippetMaxLines = 1,
            verticalPaddingDp = 2f,
            rowGapDp = 2f,
        )
        else -> FeedRowLayoutSpec(
            slotHeightDp = slotHeightDp,
            titleMaxLines = 1,
            snippetMaxLines = 1,
            verticalPaddingDp = 1f,
            rowGapDp = 1f,
        )
    }
}

@Composable
private fun <T> FixedSlotRowPage(
    items: List<T>,
    rowsPerPage: Int,
    rowContent: @Composable (item: T, modifier: Modifier) -> Unit,
) {
    Column(modifier = Modifier.fillMaxSize()) {
        for (slot in 0 until rowsPerPage) {
            if (slot > 0) {
                EInkDivider(thickness = 1.dp)
            }
            val rowModifier = Modifier
                .weight(1f)
                .fillMaxWidth()
            val item = items.getOrNull(slot)
            if (item != null) {
                rowContent(item, rowModifier)
            } else {
                Spacer(modifier = rowModifier)
            }
        }
    }
}

@Composable
private fun HomeClickableRowShell(
    verticalPadding: Dp,
    rowGap: Dp,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    contentDescription: String? = null,
    content: @Composable ColumnScope.() -> Unit,
) {
    Box(
        modifier = modifier
            .eInkClickable(contentDescription = contentDescription, onClick = onClick)
            .padding(horizontal = 12.dp, vertical = verticalPadding),
        contentAlignment = Alignment.CenterStart,
    ) {
        Column(
            modifier = Modifier.fillMaxWidth(),
            verticalArrangement = Arrangement.spacedBy(rowGap, Alignment.CenterVertically),
            content = content,
        )
    }
}

internal fun computeAdaptiveSavedArticleRowsPerPage(
    availableHeightDp: Float,
    fontScale: Float = 1f,
): Int {
    val safeScale = fontScale.coerceAtLeast(0.85f)
    // 1 line title (20sp) + 1 line meta (17sp) + min gaps/padding (6dp)
    val minSlotDp = 37f * safeScale + 6f
    val fit = ((availableHeightDp + 1f) / (minSlotDp + 1f)).toInt()
    return fit.coerceIn(2, ReaderViewModel.SAVED_ARTICLES_PER_PAGE)
}

internal fun computeAdaptiveFeedRowsPerPage(
    availableHeightDp: Float,
    fontScale: Float = 1f,
    requestedRowsPerPage: Int = ReaderViewModel.FEED_ITEMS_PER_PAGE,
): Int {
    val maxRows = requestedRowsPerPage.coerceAtLeast(ReaderViewModel.FEED_ITEMS_PER_PAGE)
    val safeScale = fontScale.coerceAtLeast(0.85f)
    // 1 line title (20sp) + 1 line meta (17sp) + 1 line snippet (17sp) + min gaps/padding (8dp)
    val minSlotDp = 54f * safeScale + 8f
    val fit = ((availableHeightDp + 1f) / (minSlotDp + 1f)).toInt()
    return fit.coerceIn(2, maxRows)
}

@Composable
private fun FeedRowPage(
    items: List<ReaderDocumentEntity>,
    rowsPerPage: Int,
    sessionSeenIds: Set<String>,
    activeDownloads: Set<String>,
    readingCharsPerMinute: Float,
    onOpenDocument: (ReaderDocumentEntity) -> Unit,
) {
    val requestedRowsPerPage = rowsPerPage.coerceAtLeast(ReaderViewModel.FEED_ITEMS_PER_PAGE)
    val density = LocalDensity.current
    BoxWithConstraints(modifier = Modifier.fillMaxSize()) {
        val adaptiveRowsPerPage = computeAdaptiveFeedRowsPerPage(
            availableHeightDp = maxHeight.value,
            fontScale = density.fontScale,
            requestedRowsPerPage = requestedRowsPerPage,
        )
        val rowLayout = computeFeedRowLayout(
            availableHeightDp = maxHeight.value,
            fontScale = density.fontScale,
            rowsPerPage = adaptiveRowsPerPage,
        )
        val titleMaxLines = rowLayout.titleMaxLines
        val snippetMaxLines = rowLayout.snippetMaxLines
        val verticalPadding = rowLayout.verticalPaddingDp.dp
        val rowGap = rowLayout.rowGapDp.dp

        if (items.size > adaptiveRowsPerPage) {
            val minSlotDp = (54f * density.fontScale.coerceAtLeast(0.85f) + 8f).dp
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .verticalScroll(rememberScrollState()),
            ) {
                items.forEachIndexed { index, doc ->
                    if (index > 0) EInkDivider(thickness = 1.dp)
                    FeedArticleRow(
                        doc = doc,
                        isSeenDisplay = doc.isSeen || doc.id in sessionSeenIds,
                        isDownloading = doc.id in activeDownloads,
                        readingCharsPerMinute = readingCharsPerMinute,
                        titleMaxLines = titleMaxLines,
                        snippetMaxLines = snippetMaxLines,
                        verticalPadding = verticalPadding,
                        rowGap = rowGap,
                        onOpenDocument = { onOpenDocument(doc) },
                        modifier = Modifier
                            .fillMaxWidth()
                            .defaultMinSize(minHeight = minSlotDp),
                    )
                }
            }
        } else {
            FixedSlotRowPage(
                items = items,
                rowsPerPage = adaptiveRowsPerPage,
            ) { doc, rowModifier ->
                FeedArticleRow(
                    doc = doc,
                    isSeenDisplay = doc.isSeen || doc.id in sessionSeenIds,
                    isDownloading = doc.id in activeDownloads,
                    readingCharsPerMinute = readingCharsPerMinute,
                    titleMaxLines = titleMaxLines,
                    snippetMaxLines = snippetMaxLines,
                    verticalPadding = verticalPadding,
                    rowGap = rowGap,
                    onOpenDocument = { onOpenDocument(doc) },
                    modifier = rowModifier,
                )
            }
        }
    }
}

@Composable
private fun FeedArticleRow(
    doc: ReaderDocumentEntity,
    isSeenDisplay: Boolean,
    isDownloading: Boolean,
    readingCharsPerMinute: Float,
    titleMaxLines: Int,
    snippetMaxLines: Int,
    verticalPadding: Dp,
    rowGap: Dp,
    onOpenDocument: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = EInkTheme.colors
    HomeClickableRowShell(
        verticalPadding = verticalPadding,
        rowGap = rowGap,
        onClick = onOpenDocument,
        modifier = modifier,
    ) {
        BasicText(
            text = doc.title.ifBlank { "Untitled Article" },
            style = EInkTypography.rowTitle.copy(
                color = colors.ink,
                fontWeight = if (isSeenDisplay) FontWeight.Normal else FontWeight.Bold,
            ),
            maxLines = titleMaxLines.coerceIn(1, 2),
            overflow = TextOverflow.Ellipsis,
        )
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(5.dp),
        ) {
            if (doc.isFavorite) {
                HeartGlyph(
                    filled = true,
                    color = colors.ink,
                    modifier = Modifier.size(11.dp),
                    contentDescription = "Favorite",
                )
            }
            if (isSeenDisplay) {
                EyeGlyph(
                    color = colors.ink,
                    modifier = Modifier.size(14.dp),
                )
            }
            BasicText(
                text = EInkFormatters.formatFeedMeta(doc, isDownloading, readingCharsPerMinute),
                style = EInkTypography.caption.copy(
                    color = colors.ink,
                    fontFeatureSettings = "tnum",
                ),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        if (doc.summary.isNotBlank()) {
            BasicText(
                text = doc.summary,
                style = EInkTypography.caption.copy(
                    color = colors.ink,
                    fontWeight = FontWeight.Normal,
                ),
                maxLines = snippetMaxLines.coerceIn(1, 2),
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

@Composable
private fun SavedArticlesSixRowPage(
    items: List<ReaderDocumentEntity>,
    activeDownloads: Set<String>,
    readingCharsPerMinute: Float,
    onOpenDocument: (ReaderDocumentEntity) -> Unit,
) {
    val density = LocalDensity.current
    BoxWithConstraints(modifier = Modifier.fillMaxSize()) {
        val adaptiveRowsPerPage = computeAdaptiveSavedArticleRowsPerPage(
            availableHeightDp = maxHeight.value,
            fontScale = density.fontScale,
        )
        val rowLayout = computeSavedArticleRowLayout(
            availableHeightDp = maxHeight.value,
            fontScale = density.fontScale,
            rowsPerPage = adaptiveRowsPerPage,
        )
        val titleMaxLines = rowLayout.titleMaxLines
        val verticalPadding = rowLayout.verticalPaddingDp.dp
        val rowGap = rowLayout.rowGapDp.dp

        if (items.size > adaptiveRowsPerPage) {
            val minSlotDp = (37f * density.fontScale.coerceAtLeast(0.85f) + 6f).dp
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .verticalScroll(rememberScrollState()),
            ) {
                items.forEachIndexed { index, doc ->
                    if (index > 0) EInkDivider(thickness = 1.dp)
                    SavedArticleRow(
                        doc = doc,
                        isDownloading = doc.id in activeDownloads,
                        readingCharsPerMinute = readingCharsPerMinute,
                        titleMaxLines = titleMaxLines,
                        verticalPadding = verticalPadding,
                        rowGap = rowGap,
                        onOpenDocument = { onOpenDocument(doc) },
                        modifier = Modifier
                            .fillMaxWidth()
                            .defaultMinSize(minHeight = minSlotDp),
                    )
                }
            }
        } else {
            FixedSlotRowPage(
                items = items,
                rowsPerPage = adaptiveRowsPerPage,
            ) { doc, rowModifier ->
                SavedArticleRow(
                    doc = doc,
                    isDownloading = doc.id in activeDownloads,
                    readingCharsPerMinute = readingCharsPerMinute,
                    titleMaxLines = titleMaxLines,
                    verticalPadding = verticalPadding,
                    rowGap = rowGap,
                    onOpenDocument = { onOpenDocument(doc) },
                    modifier = rowModifier,
                )
            }
        }
    }
}

@Composable
private fun SavedArticleRow(
    doc: ReaderDocumentEntity,
    isDownloading: Boolean,
    readingCharsPerMinute: Float,
    titleMaxLines: Int,
    verticalPadding: Dp,
    rowGap: Dp,
    onOpenDocument: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = EInkTheme.colors
    HomeClickableRowShell(
        verticalPadding = verticalPadding,
        rowGap = rowGap,
        onClick = onOpenDocument,
        modifier = modifier,
    ) {
        BasicText(
            text = doc.title.ifBlank { "Untitled Article" },
            style = EInkTypography.rowTitle.copy(color = colors.ink),
            maxLines = titleMaxLines.coerceIn(1, 2),
            overflow = TextOverflow.Ellipsis,
        )
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(5.dp),
        ) {
            if (doc.isFavorite) {
                HeartGlyph(
                    filled = true,
                    color = colors.ink,
                    modifier = Modifier.size(11.dp),
                    contentDescription = "Favorite",
                )
            }
            BasicText(
                text = EInkFormatters.formatArticleMeta(doc, isDownloading, readingCharsPerMinute),
                style = EInkTypography.caption.copy(
                    color = colors.ink,
                    fontFeatureSettings = "tnum",
                ),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

@Composable
private fun BooksTwoByTwoGridPage(
    books: List<ReaderDocumentEntity>,
    nonEInkMode: Boolean,
    activeDownloads: Set<String>,
    onOpenDocument: (ReaderDocumentEntity) -> Unit,
    peekCachedCover: (String) -> Bitmap?,
    loadCoverBitmap: suspend (ReaderDocumentEntity) -> Bitmap?,
) {
    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(horizontal = 10.dp, vertical = 8.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        for (rowIdx in 0 until 2) {
            Row(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                for (colIdx in 0 until 2) {
                    val book = books.getOrNull(rowIdx * 2 + colIdx)
                    Box(
                        modifier = Modifier
                            .weight(1f)
                            .fillMaxHeight(),
                    ) {
                        if (book != null) {
                            key(book.id, nonEInkMode) {
                                BookGridCell(
                                    book = book,
                                    nonEInkMode = nonEInkMode,
                                    isDownloading = book.id in activeDownloads,
                                    onClick = { onOpenDocument(book) },
                                    peekCachedCover = peekCachedCover,
                                    loadCoverBitmap = loadCoverBitmap,
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun BookGridCell(
    book: ReaderDocumentEntity,
    nonEInkMode: Boolean,
    isDownloading: Boolean,
    onClick: () -> Unit,
    peekCachedCover: (String) -> Bitmap?,
    loadCoverBitmap: suspend (ReaderDocumentEntity) -> Bitmap?,
    scrollable: Boolean = false,
) {
    val colors = EInkTheme.colors
    val coverBitmap by produceState<Bitmap?>(
        initialValue = peekCachedCover(book.id),
        key1 = book.id,
        key2 = book.localCoverPath,
        key3 = nonEInkMode,
    ) {
        value = peekCachedCover(book.id) ?: loadCoverBitmap(book)
    }

    Column(
        modifier = Modifier
            .then(if (scrollable) Modifier.fillMaxWidth() else Modifier.fillMaxSize())
            .eInkClickable(onClick = onClick),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Box(
            modifier = Modifier
                .then(
                    if (scrollable) {
                        Modifier
                            .fillMaxWidth()
                            .aspectRatio(2f / 3f)
                    } else {
                        Modifier
                            .weight(1f)
                            .fillMaxWidth()
                    },
                ),
            contentAlignment = Alignment.Center,
        ) {
            Box(
                modifier = Modifier
                    .aspectRatio(2f / 3f, matchHeightConstraintsFirst = !scrollable)
                    .then(if (scrollable) Modifier.fillMaxSize() else Modifier)
                    .border(width = 1.5.dp, color = colors.ink)
                    // Never invert covers in Night Mode; keep paper-white backing behind monochrome art
                    .background(if (coverBitmap != null) DayEInkColors.background else colors.background),
                contentAlignment = Alignment.Center,
            ) {
                val bmp = coverBitmap
                if (bmp != null) {
                    val imageBmp = remember(bmp) { bmp.asImageBitmap() }
                    Image(
                        bitmap = imageBmp,
                        contentDescription = book.title,
                        contentScale = ContentScale.Fit,
                        modifier = Modifier.fillMaxSize(),
                    )
                } else {
                    BookCoverFallback(
                        title = book.title,
                        author = book.author,
                    )
                }
            }
        }

        Spacer(modifier = Modifier.height(4.dp))

        BasicText(
            text = book.title.ifBlank { "Untitled Book" },
            style = EInkTypography.caption.copy(
                color = colors.ink,
                fontWeight = FontWeight.Bold,
            ),
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.fillMaxWidth(),
        )

        Spacer(modifier = Modifier.height(2.dp))

        val progress = book.readingProgress.coerceIn(0f, 1f)
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(5.dp),
        ) {
            Box(
                modifier = Modifier
                    .weight(1f)
                    .height(4.dp)
                    .border(width = 1.dp, color = colors.ink)
                    .background(colors.background),
            ) {
                if (progress > 0f) {
                    Box(
                        modifier = Modifier
                            .fillMaxHeight()
                            .fillMaxWidth(progress)
                            .background(colors.ink),
                    )
                }
            }
            if (book.isFavorite) {
                HeartGlyph(
                    filled = true,
                    color = colors.ink,
                    modifier = Modifier.size(10.dp),
                    contentDescription = "Favorite",
                )
            }
            if (!book.isDownloaded && !isDownloading && progress <= 0f) {
                CloudDownloadGlyph(
                    color = colors.ink,
                    modifier = Modifier.size(11.dp),
                )
            }
            BasicText(
                text = EInkFormatters.formatBookStatusLabel(book, isDownloading),
                style = EInkTypography.caption.copy(
                    color = colors.ink,
                    fontSize = 11.sp,
                    lineHeight = 14.sp,
                    fontFeatureSettings = "tnum",
                ),
                maxLines = 1,
            )
        }
    }
}

@Composable
private fun HomeBottomTabBar(
    selectedTab: HomeTab,
    onSelectTab: (HomeTab) -> Unit,
) {
    val colors = EInkTheme.colors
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
                        .width(1.5.dp)
                        .fillMaxHeight()
                        .background(colors.ink),
                )
            }
            val isSelected = selectedTab == tab
            Box(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxHeight()
                    .background(if (isSelected) colors.ink else colors.background)
                    .semantics { selected = isSelected }
                    .eInkClickable(role = Role.Tab) { onSelectTab(tab) },
                contentAlignment = Alignment.Center,
            ) {
                BasicText(
                    text = label,
                    style = EInkTypography.button.copy(
                        color = if (isSelected) colors.background else colors.ink,
                    ),
                    maxLines = 1,
                )
            }
        }
    }
}
