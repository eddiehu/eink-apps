package com.epod.reader.ui.screens

import android.graphics.Bitmap
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.grid.LazyGridState
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.epod.eink.ui.components.EInkButton
import com.epod.eink.ui.components.EInkDivider
import com.epod.eink.ui.components.EInkInlineActionState
import com.epod.eink.ui.components.EInkScrollableGrid
import com.epod.eink.ui.components.EInkScrollableList
import com.epod.eink.ui.theme.EInkTheme
import com.epod.eink.ui.theme.EInkTypography
import com.epod.reader.backends.model.BackendCapabilities
import com.epod.reader.backends.model.TabSlot
import com.epod.reader.data.db.BookLibraryItem
import com.epod.reader.data.db.BookShelfFilter
import com.epod.reader.data.db.BookViewMode
import com.epod.reader.data.favicon.FaviconBitmap
import com.epod.reader.data.db.ReaderDocumentEntity
import com.epod.reader.data.sync.SyncProgress
import com.epod.reader.ui.ArticleFilter
import com.epod.reader.ui.FeedFilter
import com.epod.reader.ui.HomePaginationHelper
import com.epod.reader.ui.HomeSlice
import com.epod.reader.ui.HomeTab
import com.epod.reader.ui.components.EInkFormatters
import kotlinx.coroutines.flow.distinctUntilChanged

@Composable
internal fun HomeFeedTabBody(
    feedFilter: FeedFilter,
    feedAutoMarkRead: Boolean = true,
    activeFeedItems: List<ReaderDocumentEntity>,
    activePage: Int,
    effectiveFeedArticlesPerPage: Int,
    tabNeedsReauth: Boolean,
    activeProviderLabel: String?,
    activeTabSlot: TabSlot,
    isTabSyncing: Boolean,
    displayedSyncProgress: SyncProgress,
    activeSyncingMessage: String,
    nonEInkMode: Boolean,
    activeListState: LazyListState?,
    feedScrollResetKey: Int,
    sessionSeenIds: Set<String>,
    chromePadding: PaddingValues,
    viewportHeightDp: Dp = 0.dp,
    isRefreshingIndicator: Boolean,
    visibleTopBarBottomPx: () -> Int,
    isLoadingMoreFeed: Boolean,
    activeDownloads: Set<String>,
    articleCharsPerMinute: Float,
    relativeTimeNowMs: Long,
    rowHorizPadDp: Dp,
    isScreenInteractive: Boolean,
    faviconCacheVersion: Int,
    inlineActionState: EInkInlineActionState,
    peekCachedFavicon: (ReaderDocumentEntity) -> FaviconBitmap?,
    loadFaviconBitmap: suspend (ReaderDocumentEntity) -> FaviconBitmap?,
    loadFaviconsForPage: suspend (List<ReaderDocumentEntity>) -> Map<String, FaviconBitmap?>,
    onFeedUnseenPageChange: (Int) -> Unit,
    onFeedSeenPageChange: (Int) -> Unit,
    onAdvancePastFinalFeedUnseenPage: () -> Unit,
    onAdvancePastFinalFeedSeenPage: () -> Unit,
    onMarkFeedArticlesSeenOnScroll: (List<String>) -> Unit,
    onMarkAllFeedUnseenSeen: () -> Unit,
    onSyncNow: () -> Unit,
    onOpenDocument: (ReaderDocumentEntity) -> Unit,
    onToggleFeedSeen: (ReaderDocumentEntity) -> Unit,
    onSaveFeedToLater: (ReaderDocumentEntity) -> Unit,
) {
    val latestOnOpenDocument by rememberUpdatedState(onOpenDocument)
    val latestOnToggleFeedSeen by rememberUpdatedState(onToggleFeedSeen)
    val latestOnSaveFeedToLater by rememberUpdatedState(onSaveFeedToLater)

    val onPageChange = when (feedFilter) {
        FeedFilter.UNSEEN -> onFeedUnseenPageChange
        FeedFilter.SEEN -> onFeedSeenPageChange
    }
    val swipePastEndHandler = when {
        feedFilter == FeedFilter.UNSEEN &&
            feedAutoMarkRead &&
            activeFeedItems.isNotEmpty() -> onAdvancePastFinalFeedUnseenPage
        feedFilter == FeedFilter.SEEN &&
            activeFeedItems.isNotEmpty() -> onAdvancePastFinalFeedSeenPage
        else -> null
    }
    val emptyMessage = when {
        tabNeedsReauth -> "${activeProviderLabel ?: activeTabSlot.label} sign-in required."
        feedFilter == FeedFilter.UNSEEN -> "All caught up.\nPull down to refresh."
        else -> "No read feed items.\nPull down to refresh."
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
            if (activeListState != null) {
                key(HomeTab.FEED, feedFilter, feedScrollResetKey) {
                    if (feedFilter == FeedFilter.UNSEEN && feedAutoMarkRead) {
                        val latestItems by rememberUpdatedState(activeFeedItems)
                        val latestSessionSeenIds by rememberUpdatedState(sessionSeenIds)
                        val latestOnMarkScrolledPast by rememberUpdatedState(onMarkFeedArticlesSeenOnScroll)
                        LaunchedEffect(activeListState) {
                            snapshotFlow { activeListState.firstVisibleItemIndex }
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
                        val allFeedItemsSeen = remember(activeFeedItems, sessionSeenIds) {
                            activeFeedItems.all { it.isSeen || it.id in sessionSeenIds }
                        }
                        val footerMinHeightDp = computeFeedUnseenScrollTailMinHeightDp(
                            viewportHeightDp = viewportHeightDp.value,
                            bottomChromePaddingDp = chromePadding.calculateBottomPadding().value,
                        ).dp
                        val latestAllFeedItemsSeen by rememberUpdatedState(allFeedItemsSeen)
                        val latestFooterMinHeightDp by rememberUpdatedState(footerMinHeightDp)
                        val footerLambda: @Composable () -> Unit = {
                            val colors = EInkTheme.colors
                            Box(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .defaultMinSize(minHeight = latestFooterMinHeightDp),
                            ) {
                                Column(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .align(Alignment.TopCenter),
                                ) {
                                    EInkDivider(thickness = 1.dp)
                                    if (!latestAllFeedItemsSeen) {
                                        Box(
                                            modifier = Modifier
                                                .fillMaxWidth()
                                                .padding(horizontal = rowHorizPadDp, vertical = 14.dp),
                                            contentAlignment = Alignment.Center,
                                        ) {
                                            EInkButton(
                                                text = "Mark All Read",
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
                                if (latestAllFeedItemsSeen) {
                                    BasicText(
                                        text = "All caught up",
                                        style = EInkTypography.caption.copy(
                                            color = colors.inkSecondary,
                                            textAlign = TextAlign.Center,
                                        ),
                                        modifier = Modifier
                                            .align(Alignment.Center)
                                            .padding(horizontal = rowHorizPadDp),
                                    )
                                }
                            }
                        }
                        footerLambda
                    } else {
                        null
                    }
                    EInkScrollableList(
                        items = activeFeedItems,
                        state = activeListState,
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

@Composable
internal fun HomeLaterTabBody(
    articleFilter: ArticleFilter,
    activeArticles: List<ReaderDocumentEntity>,
    activePage: Int,
    effectiveLaterArticlesPerPage: Int,
    tabNeedsReauth: Boolean,
    activeProviderLabel: String?,
    activeTabSlot: TabSlot,
    continueReadingLaterArticle: ReaderDocumentEntity?,
    isTabSyncing: Boolean,
    displayedSyncProgress: SyncProgress,
    activeSyncingMessage: String,
    nonEInkMode: Boolean,
    activeListState: LazyListState?,
    chromePadding: PaddingValues,
    isRefreshingIndicator: Boolean,
    visibleTopBarBottomPx: () -> Int,
    isLoadingMoreArchive: Boolean,
    laterCapabilities: BackendCapabilities,
    activeDownloads: Set<String>,
    articleCharsPerMinute: Float,
    relativeTimeNowMs: Long,
    rowHorizPadDp: Dp,
    isScreenInteractive: Boolean,
    faviconCacheVersion: Int,
    inlineActionState: EInkInlineActionState,
    peekCachedFavicon: (ReaderDocumentEntity) -> FaviconBitmap?,
    loadFaviconBitmap: suspend (ReaderDocumentEntity) -> FaviconBitmap?,
    loadFaviconsForPage: suspend (List<ReaderDocumentEntity>) -> Map<String, FaviconBitmap?>,
    onLaterPageChange: (Int) -> Unit,
    onArchivePageChange: (Int) -> Unit,
    onAdvancePastFinalArchivePage: () -> Unit,
    onSyncNow: () -> Unit,
    onOpenDocument: (ReaderDocumentEntity) -> Unit,
    onToggleLaterArchive: (ReaderDocumentEntity) -> Unit,
    onToggleLaterFavorite: (ReaderDocumentEntity) -> Unit,
) {
    val latestOnOpenDocument by rememberUpdatedState(onOpenDocument)
    val latestOnToggleLaterArchive by rememberUpdatedState(onToggleLaterArchive)
    val latestOnToggleLaterFavorite by rememberUpdatedState(onToggleLaterFavorite)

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
        } else if (activeListState != null) {
            key(HomeTab.LATER, articleFilter) {
                EInkScrollableList(
                    items = activeArticles,
                    state = activeListState,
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

@Composable
internal fun HomeBooksTabBody(
    books: List<ReaderDocumentEntity>,
    activeBookLibraryItems: List<BookLibraryItem>,
    activePage: Int,
    booksPageSize: Int,
    bookShelfFilter: BookShelfFilter,
    bookViewMode: BookViewMode,
    isInsideSeriesStack: Boolean,
    openedSeriesKey: String?,
    continueReadingBook: ReaderDocumentEntity?,
    tabNeedsReauth: Boolean,
    activeProviderLabel: String?,
    activeTabSlot: TabSlot,
    isTabSyncing: Boolean,
    displayedSyncProgress: SyncProgress,
    activeSyncingMessage: String,
    nonEInkMode: Boolean,
    activeListState: LazyListState?,
    activeGridState: LazyGridState?,
    activeBookSlice: HomeSlice,
    activeBookResetKey: Int,
    chromePadding: PaddingValues,
    topBarHorizPadDp: Dp,
    expandedOuterHorizPadDp: Dp,
    rowHorizPadDp: Dp,
    bookScrollColumns: Int,
    isRefreshingIndicator: Boolean,
    visibleTopBarBottomPx: () -> Int,
    activeDownloads: Set<String>,
    onBooksPageChange: (Int) -> Unit,
    onSeriesBooksPageChange: (Int) -> Unit,
    onSyncNow: () -> Unit,
    onOpenDocument: (ReaderDocumentEntity) -> Unit,
    onOpenSeriesStack: (String) -> Unit,
    onOpenBookDetails: (String) -> Unit,
    peekCachedCover: (String) -> Bitmap?,
    loadCoverBitmap: suspend (ReaderDocumentEntity) -> Bitmap?,
) {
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
            if (activeListState != null) {
                key(HomeTab.BOOKS, activeBookSlice, openedSeriesKey, bookViewMode, activeBookResetKey) {
                    EInkScrollableList(
                        items = activeBookLibraryItems,
                        state = activeListState,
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
            if (activeGridState != null) {
                val isCompactGrid = bookViewMode == BookViewMode.GRID_3
                key(HomeTab.BOOKS, activeBookSlice, openedSeriesKey, bookViewMode, activeBookResetKey) {
                    EInkScrollableGrid(
                        items = activeBookLibraryItems,
                        columns = bookScrollColumns,
                        state = activeGridState,
                        contentPadding = PaddingValues(
                            start = topBarHorizPadDp,
                            end = topBarHorizPadDp,
                            top = chromePadding.calculateTopPadding() + 8.dp,
                            bottom = chromePadding.calculateBottomPadding() + 8.dp,
                        ),
                        horizontalArrangement = Arrangement.spacedBy(if (isCompactGrid) 8.dp else 10.dp),
                        verticalArrangement = Arrangement.spacedBy(if (isCompactGrid) 10.dp else 12.dp),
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
                                compact = isCompactGrid,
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
                    BookViewMode.GRID_3 -> {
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
                                BooksThreeByTwoGridPage(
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
