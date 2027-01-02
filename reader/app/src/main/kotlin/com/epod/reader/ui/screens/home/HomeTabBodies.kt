package com.epod.reader.ui.screens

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
import com.epod.eink.ui.components.EInkScrollableGrid
import com.epod.eink.ui.components.EInkScrollableList
import com.epod.eink.ui.theme.EInkTheme
import com.epod.eink.ui.theme.EInkTypography
import com.epod.reader.data.db.BookLibraryItem
import com.epod.reader.data.db.BookShelfFilter
import com.epod.reader.data.db.BookViewMode
import com.epod.reader.data.db.ReaderDocumentEntity
import com.epod.reader.ui.components.EInkFormatters
import com.epod.reader.ui.home.HomePaginationHelper
import com.epod.reader.ui.home.HomeSlice
import com.epod.reader.ui.state.ArticleFilter
import com.epod.reader.ui.state.FeedFilter
import com.epod.reader.ui.state.HomeTab
import kotlinx.coroutines.flow.distinctUntilChanged

@Composable
internal fun HomeFeedTabBody(
    state: HomeScreenState,
    chrome: HomeTabChromeContext,
    navigationActions: HomeNavigationActions,
    feedActions: HomeFeedActions,
    mediaLoaders: HomeMediaLoaders,
    activeFeedItems: List<ReaderDocumentEntity>,
    activePage: Int,
    effectiveFeedArticlesPerPage: Int,
    activeListState: LazyListState?,
    feedScrollResetKey: Int,
    viewportHeightDp: Dp,
    articleCharsPerMinute: Float,
    relativeTimeNowMs: Long,
) {
    val latestOnOpenDocument by rememberUpdatedState(navigationActions.onOpenDocument)
    val latestOnToggleFeedSeen by rememberUpdatedState(feedActions.onToggleFeedSeen)
    val latestOnSaveFeedToLater by rememberUpdatedState(feedActions.onSaveFeedToLater)
    val feedFilter = state.feedFilter
    val feedAutoMarkRead = state.feedAutoMarkRead

    val onPageChange = when (feedFilter) {
        FeedFilter.UNSEEN -> feedActions.onFeedUnseenPageChange
        FeedFilter.SEEN -> feedActions.onFeedSeenPageChange
    }
    val swipePastEndHandler = when {
        feedFilter == FeedFilter.UNSEEN &&
            feedAutoMarkRead &&
            activeFeedItems.isNotEmpty() -> feedActions.onAdvancePastFinalFeedUnseenPage
        feedFilter == FeedFilter.SEEN &&
            activeFeedItems.isNotEmpty() -> feedActions.onAdvancePastFinalFeedSeenPage
        else -> null
    }
    val emptyMessage = when {
        chrome.tabNeedsReauth -> "${chrome.activeProviderLabel ?: chrome.activeTabSlot.label} sign-in required."
        feedFilter == FeedFilter.UNSEEN -> "All caught up.\nPull down to refresh."
        else -> "No read feed items.\nPull down to refresh."
    }
    if (state.nonEInkMode) {
        if (activeFeedItems.isEmpty()) {
            HomeTabEmptyBody(
                isSyncing = chrome.isTabSyncing,
                syncProgress = chrome.displayedSyncProgress,
                syncingMessage = chrome.activeSyncingMessage,
                emptyMessage = emptyMessage,
            )
        } else {
            val scrollableNearEnd = if (feedFilter == FeedFilter.SEEN && !chrome.tabNeedsReauth) {
                feedActions.onAdvancePastFinalFeedSeenPage
            } else {
                null
            }
            if (activeListState != null) {
                key(HomeTab.FEED, feedFilter, feedScrollResetKey) {
                    if (feedFilter == FeedFilter.UNSEEN && feedAutoMarkRead) {
                        val latestItems by rememberUpdatedState(activeFeedItems)
                        val latestSessionSeenIds by rememberUpdatedState(state.sessionSeenIds)
                        val latestOnMarkScrolledPast by rememberUpdatedState(feedActions.onMarkFeedArticlesSeenOnScroll)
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
                        val allFeedItemsSeen = remember(activeFeedItems, state.sessionSeenIds) {
                            activeFeedItems.all { it.isSeen || it.id in state.sessionSeenIds }
                        }
                        val footerMinHeightDp = computeFeedUnseenScrollTailMinHeightDp(
                            viewportHeightDp = viewportHeightDp.value,
                            bottomChromePaddingDp = chrome.chromePadding.calculateBottomPadding().value,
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
                                                .padding(horizontal = chrome.rowHorizPadDp, vertical = 14.dp),
                                            contentAlignment = Alignment.Center,
                                        ) {
                                            EInkButton(
                                                text = "Mark All Read",
                                                onClick = {
                                                    chrome.inlineActionState.dismiss()
                                                    feedActions.onMarkAllFeedUnseenSeen()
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
                                            .padding(horizontal = chrome.rowHorizPadDp),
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
                        contentPadding = chrome.chromePadding,
                        animateItems = true,
                        key = { _, doc -> doc.id },
                        onPullToRefresh = {
                            chrome.inlineActionState.dismiss()
                            navigationActions.onSyncNow()
                        },
                        isRefreshing = chrome.isRefreshingIndicator,
                        refreshBarTopOffsetPx = chrome.visibleTopBarBottomPx,
                        onNearEnd = scrollableNearEnd,
                        isLoadingMore = feedFilter == FeedFilter.SEEN && state.isLoadingMoreFeed,
                        footerContent = footerContent,
                        modifier = Modifier.fillMaxSize(),
                    ) { _, doc ->
                        val isEffectivelySeen = doc.isSeen || doc.id in state.sessionSeenIds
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
                                isDownloading = doc.id in state.activeDownloads,
                                charsPerMinute = articleCharsPerMinute,
                                nowEpochMs = relativeTimeNowMs,
                            ),
                            isSeenDisplay = isEffectivelySeen,
                            horizontalPadding = chrome.rowHorizPadDp,
                            nonEInkMode = state.nonEInkMode,
                            isScreenInteractive = state.isScreenInteractive,
                            faviconCacheVersion = state.faviconCacheVersion,
                            peekCachedFavicon = mediaLoaders.peekCachedFavicon,
                            loadFaviconBitmap = mediaLoaders.loadFaviconBitmap,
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
            isSyncing = chrome.isTabSyncing,
            syncProgress = chrome.displayedSyncProgress,
            syncingMessage = chrome.activeSyncingMessage,
            emptyMessage = emptyMessage,
            onPageChange = onPageChange,
            onSwipePastEnd = swipePastEndHandler,
        ) { pageItems ->
            ArticleRowPage(
                items = pageItems,
                rowsPerPage = effectiveFeedArticlesPerPage,
                activeDownloads = state.activeDownloads,
                readingCharsPerMinute = articleCharsPerMinute,
                nowEpochMs = relativeTimeNowMs,
                metaFormatter = { d, isDl, cpm, nowMs ->
                    EInkFormatters.formatFeedCardMeta(d, isDl, cpm, nowMs)
                },
                sessionSeenIds = state.sessionSeenIds,
                showSeenState = true,
                horizontalPadding = chrome.rowHorizPadDp,
                nonEInkMode = state.nonEInkMode,
                isScreenInteractive = state.isScreenInteractive,
                faviconCacheVersion = state.faviconCacheVersion,
                peekCachedFavicon = mediaLoaders.peekCachedFavicon,
                loadFaviconsForPage = mediaLoaders.loadFaviconsForPage,
                onOpenDocument = navigationActions.onOpenDocument,
                inlineActionState = chrome.inlineActionState,
                inlineActionsFor = { doc ->
                    val isEffectivelySeen = doc.isSeen || doc.id in state.sessionSeenIds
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
    state: HomeScreenState,
    chrome: HomeTabChromeContext,
    navigationActions: HomeNavigationActions,
    laterActions: HomeLaterActions,
    mediaLoaders: HomeMediaLoaders,
    activeArticles: List<ReaderDocumentEntity>,
    activePage: Int,
    effectiveLaterArticlesPerPage: Int,
    activeListState: LazyListState?,
    articleCharsPerMinute: Float,
    relativeTimeNowMs: Long,
) {
    val latestOnOpenDocument by rememberUpdatedState(navigationActions.onOpenDocument)
    val latestOnToggleLaterArchive by rememberUpdatedState(laterActions.onToggleLaterArchive)
    val latestOnToggleLaterFavorite by rememberUpdatedState(laterActions.onToggleLaterFavorite)
    val articleFilter = state.articleFilter
    val laterCapabilities = state.laterCapabilities

    val onPageChange = when (articleFilter) {
        ArticleFilter.LATER -> laterActions.onLaterPageChange
        ArticleFilter.ARCHIVE -> laterActions.onArchivePageChange
    }
    val swipePastEndHandler = if (
        articleFilter == ArticleFilter.ARCHIVE &&
        activeArticles.isNotEmpty()
    ) {
        laterActions.onAdvancePastFinalArchivePage
    } else {
        null
    }
    val emptyMessage = when {
        chrome.tabNeedsReauth -> "${chrome.activeProviderLabel ?: chrome.activeTabSlot.label} sign-in required."
        articleFilter == ArticleFilter.LATER -> "No articles in Saved.\nPull down to refresh."
        else -> "Archive is empty.\nPull down to refresh."
    }
    val activeLaterContinueId = if (articleFilter == ArticleFilter.LATER) {
        state.continueReadingLaterArticle?.id
    } else {
        null
    }
    if (state.nonEInkMode) {
        if (activeArticles.isEmpty()) {
            HomeTabEmptyBody(
                isSyncing = chrome.isTabSyncing,
                syncProgress = chrome.displayedSyncProgress,
                syncingMessage = chrome.activeSyncingMessage,
                emptyMessage = emptyMessage,
            )
        } else if (activeListState != null) {
            key(HomeTab.LATER, articleFilter) {
                EInkScrollableList(
                    items = activeArticles,
                    state = activeListState,
                    contentPadding = chrome.chromePadding,
                    animateItems = true,
                    key = { _, doc -> doc.id },
                    onPullToRefresh = {
                        chrome.inlineActionState.dismiss()
                        navigationActions.onSyncNow()
                    },
                    isRefreshing = chrome.isRefreshingIndicator,
                    refreshBarTopOffsetPx = chrome.visibleTopBarBottomPx,
                    onNearEnd = if (!chrome.tabNeedsReauth) swipePastEndHandler else null,
                    isLoadingMore = articleFilter == ArticleFilter.ARCHIVE && state.isLoadingMoreArchive,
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
                            isDownloading = doc.id in state.activeDownloads,
                            charsPerMinute = articleCharsPerMinute,
                            nowEpochMs = relativeTimeNowMs,
                        ),
                        isSeenDisplay = false,
                        isContinueReading = doc.id == activeLaterContinueId,
                        isDownloading = doc.id in state.activeDownloads,
                        horizontalPadding = chrome.rowHorizPadDp,
                        nonEInkMode = state.nonEInkMode,
                        isScreenInteractive = state.isScreenInteractive,
                        faviconCacheVersion = state.faviconCacheVersion,
                        peekCachedFavicon = mediaLoaders.peekCachedFavicon,
                        loadFaviconBitmap = mediaLoaders.loadFaviconBitmap,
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
            isSyncing = chrome.isTabSyncing,
            syncProgress = chrome.displayedSyncProgress,
            syncingMessage = chrome.activeSyncingMessage,
            emptyMessage = emptyMessage,
            onPageChange = onPageChange,
            onSwipePastEnd = swipePastEndHandler,
        ) { pageItems ->
            ArticleRowPage(
                items = pageItems,
                rowsPerPage = effectiveLaterArticlesPerPage,
                activeDownloads = state.activeDownloads,
                readingCharsPerMinute = articleCharsPerMinute,
                nowEpochMs = relativeTimeNowMs,
                metaFormatter = { d, isDl, cpm, nowMs ->
                    EInkFormatters.formatArticleCardMeta(d, isDl, cpm, nowMs)
                },
                continueReadingDocId = activeLaterContinueId,
                showSeenState = false,
                horizontalPadding = chrome.rowHorizPadDp,
                nonEInkMode = state.nonEInkMode,
                isScreenInteractive = state.isScreenInteractive,
                faviconCacheVersion = state.faviconCacheVersion,
                peekCachedFavicon = mediaLoaders.peekCachedFavicon,
                loadFaviconsForPage = mediaLoaders.loadFaviconsForPage,
                onOpenDocument = navigationActions.onOpenDocument,
                inlineActionState = chrome.inlineActionState,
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
    state: HomeScreenState,
    chrome: HomeTabChromeContext,
    navigationActions: HomeNavigationActions,
    booksActions: HomeBooksActions,
    mediaLoaders: HomeMediaLoaders,
    activeBookLibraryItems: List<BookLibraryItem>,
    activePage: Int,
    booksPageSize: Int,
    isInsideSeriesStack: Boolean,
    openedSeriesKey: String?,
    activeListState: LazyListState?,
    activeGridState: LazyGridState?,
    activeBookSlice: HomeSlice,
    activeBookResetKey: Int,
    topBarHorizPadDp: Dp,
    expandedOuterHorizPadDp: Dp,
    bookScrollColumns: Int,
) {
    val bookShelfFilter = state.bookShelfFilter
    val bookViewMode = state.bookViewMode
    val emptyMessage = when {
        chrome.tabNeedsReauth -> "${chrome.activeProviderLabel ?: chrome.activeTabSlot.label} sign-in required."
        state.books.isEmpty() || bookShelfFilter == BookShelfFilter.ALL -> "No EPUB books.\nPull down to refresh."
        bookShelfFilter == BookShelfFilter.DONE -> "No finished or DNF books."
        else -> "No active books.\nCheck All or Done shelf, or pull down to refresh."
    }
    val activeBookContinueId = if (
        !isInsideSeriesStack &&
        bookShelfFilter != BookShelfFilter.DONE
    ) {
        state.continueReadingBook?.id
    } else {
        null
    }
    val onBooksTabPageChange = if (isInsideSeriesStack) {
        booksActions.onSeriesBooksPageChange
    } else {
        booksActions.onBooksPageChange
    }
    if (state.nonEInkMode) {
        if (activeBookLibraryItems.isEmpty()) {
            HomeTabEmptyBody(
                isSyncing = chrome.isTabSyncing,
                syncProgress = chrome.displayedSyncProgress,
                syncingMessage = chrome.activeSyncingMessage,
                emptyMessage = emptyMessage,
            )
        } else if (bookViewMode == BookViewMode.LIST) {
            if (activeListState != null) {
                key(HomeTab.BOOKS, activeBookSlice, openedSeriesKey, bookViewMode, activeBookResetKey) {
                    EInkScrollableList(
                        items = activeBookLibraryItems,
                        state = activeListState,
                        contentPadding = chrome.chromePadding,
                        key = { _, item -> item.stableKey },
                        onPullToRefresh = navigationActions.onSyncNow,
                        isRefreshing = chrome.isRefreshingIndicator,
                        refreshBarTopOffsetPx = chrome.visibleTopBarBottomPx,
                        modifier = Modifier.fillMaxSize(),
                    ) { _, item ->
                        BookListRow(
                            item = item,
                            activeDownloads = state.activeDownloads,
                            isInsideSeriesStack = isInsideSeriesStack,
                            titleMaxLines = 2,
                            verticalPadding = 10.dp,
                            rowGap = 3.dp,
                            horizontalPadding = chrome.rowHorizPadDp,
                            continueReadingBookId = activeBookContinueId,
                            onOpenDocument = navigationActions.onOpenDocument,
                            onOpenSeriesStack = booksActions.onOpenSeriesStack,
                            onOpenBookDetails = booksActions.onOpenBookDetails,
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
                            top = chrome.chromePadding.calculateTopPadding() + 8.dp,
                            bottom = chrome.chromePadding.calculateBottomPadding() + 8.dp,
                        ),
                        horizontalArrangement = Arrangement.spacedBy(if (isCompactGrid) 8.dp else 10.dp),
                        verticalArrangement = Arrangement.spacedBy(if (isCompactGrid) 10.dp else 12.dp),
                        key = { _, item -> item.stableKey },
                        onPullToRefresh = navigationActions.onSyncNow,
                        isRefreshing = chrome.isRefreshingIndicator,
                        refreshBarTopOffsetPx = chrome.visibleTopBarBottomPx,
                        modifier = Modifier.fillMaxSize(),
                    ) { _, item ->
                        key(item.stableKey, state.nonEInkMode) {
                            BookGridItemCell(
                                item = item,
                                nonEInkMode = state.nonEInkMode,
                                activeDownloads = state.activeDownloads,
                                onOpenDocument = navigationActions.onOpenDocument,
                                onOpenSeriesStack = booksActions.onOpenSeriesStack,
                                onOpenBookDetails = booksActions.onOpenBookDetails,
                                peekCachedCover = mediaLoaders.peekCachedCover,
                                loadCoverBitmap = mediaLoaders.loadCoverBitmap,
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
                isSyncing = chrome.isTabSyncing,
                syncProgress = chrome.displayedSyncProgress,
                syncingMessage = chrome.activeSyncingMessage,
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
                                    nonEInkMode = state.nonEInkMode,
                                    activeDownloads = state.activeDownloads,
                                    onOpenDocument = navigationActions.onOpenDocument,
                                    onOpenSeriesStack = booksActions.onOpenSeriesStack,
                                    onOpenBookDetails = booksActions.onOpenBookDetails,
                                    peekCachedCover = mediaLoaders.peekCachedCover,
                                    loadCoverBitmap = mediaLoaders.loadCoverBitmap,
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
                                    nonEInkMode = state.nonEInkMode,
                                    activeDownloads = state.activeDownloads,
                                    onOpenDocument = navigationActions.onOpenDocument,
                                    onOpenSeriesStack = booksActions.onOpenSeriesStack,
                                    onOpenBookDetails = booksActions.onOpenBookDetails,
                                    peekCachedCover = mediaLoaders.peekCachedCover,
                                    loadCoverBitmap = mediaLoaders.loadCoverBitmap,
                                    continueReadingBookId = activeBookContinueId,
                                )
                            }
                        }
                    }

                    BookViewMode.LIST -> {
                        BooksSixRowListPage(
                            items = pageItems,
                            activeDownloads = state.activeDownloads,
                            isInsideSeriesStack = isInsideSeriesStack,
                            horizontalPadding = chrome.rowHorizPadDp,
                            continueReadingBookId = activeBookContinueId,
                            onOpenDocument = navigationActions.onOpenDocument,
                            onOpenSeriesStack = booksActions.onOpenSeriesStack,
                            onOpenBookDetails = booksActions.onOpenBookDetails,
                        )
                    }
                }
            }
        }
    }
}
