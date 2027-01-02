package com.epod.reader.ui.home

import com.epod.reader.data.db.BookViewMode
import com.epod.reader.data.db.FeedDirectoryOrganizer
import com.epod.reader.data.db.FeedSortOrder
import com.epod.reader.data.prefs.HomeTabKey
import com.epod.reader.data.db.ReaderDocumentEntity
import com.epod.reader.ui.state.ArticleFilter
import com.epod.reader.ui.state.FeedFilter
import com.epod.reader.ui.state.HomeTab
import com.epod.reader.ui.state.ReaderUiState

enum class HomeSlice {
    FEED_DIRECTORY,
    FEED_UNSEEN,
    FEED_SEEN,
    LATER,
    ARCHIVE,
    BOOKS,
    BOOKS_SERIES,
}

data class HomeScrollPosition(
    val firstVisibleItemIndex: Int = 0,
    val firstVisibleItemScrollOffset: Int = 0,
) {
    fun clampForItemCount(itemCount: Int): HomeScrollPosition {
        if (itemCount <= 0) return ZERO
        val safeIndex = firstVisibleItemIndex.coerceAtLeast(0)
        val safeOffset = firstVisibleItemScrollOffset.coerceAtLeast(0)
        return if (safeIndex >= itemCount) {
            HomeScrollPosition(
                firstVisibleItemIndex = itemCount - 1,
                firstVisibleItemScrollOffset = 0,
            )
        } else {
            HomeScrollPosition(
                firstVisibleItemIndex = safeIndex,
                firstVisibleItemScrollOffset = safeOffset,
            )
        }
    }

    companion object {
        val ZERO = HomeScrollPosition(0, 0)
    }
}

internal object HomePaginationHelper {
    const val ARTICLES_PER_PAGE = 4
    const val MIN_ARTICLES_PER_PAGE = 3
    const val FEED_DIRECTORY_ROWS_PER_PAGE = 8
    const val MIN_FEED_DIRECTORY_ROWS_PER_PAGE = 5
    const val BOOKS_PER_PAGE = 4
    const val BOOKS_THREE_GRID_PER_PAGE = 6
    const val BOOKS_LIST_PER_PAGE = 6

    fun booksPageSize(viewMode: BookViewMode): Int = when (viewMode) {
        BookViewMode.GRID_3 -> BOOKS_THREE_GRID_PER_PAGE
        BookViewMode.GRID -> BOOKS_PER_PAGE
        BookViewMode.LIST -> BOOKS_LIST_PER_PAGE
    }

    fun homePageCount(itemCount: Int, pageSize: Int): Int =
        if (itemCount <= 0) 1 else (itemCount + pageSize - 1) / pageSize

    fun clampPage(page: Int, itemCount: Int, pageSize: Int): Int =
        page.coerceIn(0, homePageCount(itemCount, pageSize) - 1)

    fun activeSlice(state: ReaderUiState): HomeSlice = when (state.selectedTab) {
        HomeTab.FEED -> when {
            state.isShowingFeedDirectory -> HomeSlice.FEED_DIRECTORY
            state.feedFilter == FeedFilter.UNSEEN -> HomeSlice.FEED_UNSEEN
            else -> HomeSlice.FEED_SEEN
        }
        HomeTab.LATER -> when (state.articleFilter) {
            ArticleFilter.LATER -> HomeSlice.LATER
            ArticleFilter.ARCHIVE -> HomeSlice.ARCHIVE
        }
        HomeTab.BOOKS -> if (state.openedSeriesKey != null) HomeSlice.BOOKS_SERIES else HomeSlice.BOOKS
    }

    fun currentPage(state: ReaderUiState, slice: HomeSlice = activeSlice(state)): Int = when (slice) {
        HomeSlice.FEED_DIRECTORY -> state.feedDirectoryPage
        HomeSlice.FEED_UNSEEN -> state.feedUnseenPage
        HomeSlice.FEED_SEEN -> state.feedSeenPage
        HomeSlice.LATER -> state.laterPage
        HomeSlice.ARCHIVE -> state.archivePage
        HomeSlice.BOOKS -> state.booksPage
        HomeSlice.BOOKS_SERIES -> state.seriesBooksPage
    }

    fun itemCount(state: ReaderUiState, slice: HomeSlice = activeSlice(state)): Int = when (slice) {
        HomeSlice.FEED_DIRECTORY -> state.feedDirectoryRows.size
        HomeSlice.FEED_UNSEEN -> state.feedUnseenArticles.size
        HomeSlice.FEED_SEEN -> state.feedSeenArticles.size
        HomeSlice.LATER -> state.laterArticles.size
        HomeSlice.ARCHIVE -> state.archiveArticles.size
        HomeSlice.BOOKS -> state.organizedBooks.size
        HomeSlice.BOOKS_SERIES -> state.openedSeriesBooks.size
    }

    fun pageSize(
        slice: HomeSlice,
        articlesPerPage: Int = ARTICLES_PER_PAGE,
        bookViewMode: BookViewMode = BookViewMode.GRID,
    ): Int = when (slice) {
        HomeSlice.FEED_DIRECTORY -> FEED_DIRECTORY_ROWS_PER_PAGE
        HomeSlice.FEED_UNSEEN,
        HomeSlice.FEED_SEEN,
        HomeSlice.LATER,
        HomeSlice.ARCHIVE,
        -> articlesPerPage.coerceAtLeast(MIN_ARTICLES_PER_PAGE)
        HomeSlice.BOOKS, HomeSlice.BOOKS_SERIES -> booksPageSize(bookViewMode)
    }

    fun pageSize(state: ReaderUiState, slice: HomeSlice): Int = when (slice) {
        HomeSlice.FEED_DIRECTORY -> state.feedDirectoryRowsPerPage.coerceAtLeast(MIN_FEED_DIRECTORY_ROWS_PER_PAGE)
        HomeSlice.FEED_UNSEEN,
        HomeSlice.FEED_SEEN,
        -> state.feedArticlesPerPage.coerceAtLeast(MIN_ARTICLES_PER_PAGE)
        HomeSlice.LATER,
        HomeSlice.ARCHIVE,
        -> state.laterArticlesPerPage.coerceAtLeast(MIN_ARTICLES_PER_PAGE)
        HomeSlice.BOOKS, HomeSlice.BOOKS_SERIES -> booksPageSize(state.bookViewMode)
    }

    fun withSlicePage(state: ReaderUiState, slice: HomeSlice, targetPage: Int): ReaderUiState {
        val clamped = clampPage(
            page = targetPage,
            itemCount = itemCount(state, slice),
            pageSize = pageSize(state, slice),
        )
        return when (slice) {
            HomeSlice.FEED_DIRECTORY -> state.copy(feedDirectoryPage = clamped)
            HomeSlice.FEED_UNSEEN -> state.copy(feedUnseenPage = clamped)
            HomeSlice.FEED_SEEN -> state.copy(feedSeenPage = clamped)
            HomeSlice.LATER -> state.copy(laterPage = clamped)
            HomeSlice.ARCHIVE -> state.copy(archivePage = clamped)
            HomeSlice.BOOKS -> state.copy(booksPage = clamped)
            HomeSlice.BOOKS_SERIES -> if (state.openedSeriesKey != null) {
                state.copy(seriesBooksPage = clamped)
            } else {
                state
            }
        }
    }

    fun clampAllPages(
        state: ReaderUiState,
        feedUnseenCount: Int,
        feedSeenCount: Int,
        laterCount: Int,
        archiveCount: Int,
        booksCount: Int = state.organizedBooks.size,
        feedDirectoryCount: Int = state.feedDirectoryRows.size,
    ): ReaderUiState {
        val feedDirPageSize = state.feedDirectoryRowsPerPage.coerceAtLeast(MIN_FEED_DIRECTORY_ROWS_PER_PAGE)
        val feedPageSize = state.feedArticlesPerPage.coerceAtLeast(MIN_ARTICLES_PER_PAGE)
        val laterPageSize = state.laterArticlesPerPage.coerceAtLeast(MIN_ARTICLES_PER_PAGE)
        val booksPageSize = booksPageSize(state.bookViewMode)
        return state.copy(
            feedDirectoryPage = clampPage(state.feedDirectoryPage, feedDirectoryCount, feedDirPageSize),
            feedUnseenPage = clampPage(state.feedUnseenPage, feedUnseenCount, feedPageSize),
            feedSeenPage = clampPage(state.feedSeenPage, feedSeenCount, feedPageSize),
            laterPage = clampPage(state.laterPage, laterCount, laterPageSize),
            archivePage = clampPage(state.archivePage, archiveCount, laterPageSize),
            booksPage = clampPage(state.booksPage, booksCount, booksPageSize),
            seriesBooksPage = if (state.openedSeriesKey == null) {
                0
            } else {
                clampPage(state.seriesBooksPage, state.openedSeriesBooks.size, booksPageSize)
            },
        )
    }

    fun feedUnseenPageIdsToMark(
        items: List<ReaderDocumentEntity>,
        prevPage: Int,
        targetPage: Int,
        markSeenOnFlip: Boolean,
        pageSize: Int = ARTICLES_PER_PAGE,
    ): List<String> {
        if (!markSeenOnFlip || items.isEmpty()) return emptyList()
        val safePageSize = pageSize.coerceAtLeast(MIN_ARTICLES_PER_PAGE)
        val clampedPrev = clampPage(prevPage, items.size, safePageSize)
        val clampedTarget = clampPage(targetPage, items.size, safePageSize)
        if (clampedTarget <= clampedPrev) return emptyList()
        val startIdx = clampedPrev * safePageSize
        val endIdx = minOf((clampedPrev + 1) * safePageSize, items.size)
        if (startIdx >= endIdx) return emptyList()
        return items.subList(startIdx, endIdx).map { it.id }
    }

    fun feedUnseenScrolledPastIdsToMark(
        items: List<ReaderDocumentEntity>,
        firstVisibleItemIndex: Int,
        sessionSeenIds: Set<String>,
    ): List<String> {
        if (items.isEmpty() || firstVisibleItemIndex <= 0) return emptyList()
        val endIdx = firstVisibleItemIndex.coerceAtMost(items.size)
        return items.subList(0, endIdx)
            .filter { !it.isSeen && it.id !in sessionSeenIds }
            .map { it.id }
    }

    fun isAtFinalFeedUnseenPage(state: ReaderUiState): Boolean {
        val items = state.feedUnseenArticles
        val articlePageSize = state.feedArticlesPerPage.coerceAtLeast(MIN_ARTICLES_PER_PAGE)
        val totalPages = homePageCount(items.size, articlePageSize)
        val activePage = clampPage(state.feedUnseenPage, items.size, articlePageSize)
        return activePage >= totalPages - 1
    }

    fun isAtFinalArchivePage(state: ReaderUiState): Boolean =
        isAtFinalSlicePage(
            items = state.archiveArticles,
            page = state.archivePage,
            pageSize = state.laterArticlesPerPage.coerceAtLeast(MIN_ARTICLES_PER_PAGE),
        )

    fun isAtFinalFeedSeenPage(state: ReaderUiState): Boolean =
        isAtFinalSlicePage(
            items = state.feedSeenArticles,
            page = state.feedSeenPage,
            pageSize = state.feedArticlesPerPage.coerceAtLeast(MIN_ARTICLES_PER_PAGE),
        )

    private fun isAtFinalSlicePage(
        items: List<ReaderDocumentEntity>,
        page: Int,
        pageSize: Int,
    ): Boolean {
        if (items.isEmpty()) return false
        val totalPages = homePageCount(items.size, pageSize)
        val activePage = clampPage(page, items.size, pageSize)
        return activePage >= totalPages - 1
    }

    fun finalFeedUnseenPageIds(state: ReaderUiState): List<String> {
        val items = state.feedUnseenArticles
        val articlePageSize = state.feedArticlesPerPage.coerceAtLeast(MIN_ARTICLES_PER_PAGE)
        val activePage = clampPage(state.feedUnseenPage, items.size, articlePageSize)
        val startIdx = activePage * articlePageSize
        return if (startIdx < items.size) {
            items.subList(startIdx, items.size).map { it.id }
        } else {
            emptyList()
        }
    }

    fun partitionFeedArticles(
        feedDocs: List<ReaderDocumentEntity>,
        sessionSeenIds: Set<String>,
        sortOrder: FeedSortOrder = FeedSortOrder.OLDEST_FIRST,
    ): Pair<List<ReaderDocumentEntity>, List<ReaderDocumentEntity>> {
        val feedUnseen = feedDocs
            .filter { !it.isSeen || it.id in sessionSeenIds }
            .sortedWith(FeedDirectoryOrganizer.unreadComparator(sortOrder))
        val feedSeen = feedDocs
            .filter { it.isSeen }
            .sortedWith(FeedDirectoryOrganizer.readComparator(sortOrder))
        return feedUnseen to feedSeen
    }

    val LATER_SAVED_ORDER_COMPARATOR: Comparator<ReaderDocumentEntity> =
        compareByDescending<ReaderDocumentEntity> { it.addedAtMs }
            .thenBy { it.id }

    fun orderLaterArticles(
        laterArticles: List<ReaderDocumentEntity>,
        continueReadingArticle: ReaderDocumentEntity?,
    ): List<ReaderDocumentEntity> {
        if (laterArticles.size <= 1) return laterArticles
        val pinned = continueReadingArticle
            ?.takeIf { it.isActiveLaterArticle }
            ?.let { target -> laterArticles.firstOrNull { it.id == target.id } }
            ?: return laterArticles.sortedWith(LATER_SAVED_ORDER_COMPARATOR)
        return buildList(laterArticles.size) {
            add(pinned)
            addAll(laterArticles.filterNot { it.id == pinned.id }.sortedWith(LATER_SAVED_ORDER_COMPARATOR))
        }
    }

    fun resolveContinueReadingLaterArticle(
        laterArticles: List<ReaderDocumentEntity>,
        lastReadLaterArticleId: String?,
    ): ReaderDocumentEntity? {
        if (laterArticles.isEmpty()) return null
        val cleanId = lastReadLaterArticleId?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        val matched = laterArticles.firstOrNull { it.id == cleanId } ?: return null
        return matched.takeIf { it.isActiveLaterArticle }
    }
}

internal fun HomeTabKey.toHomeTab(): HomeTab = when (this) {
    HomeTabKey.FEED -> HomeTab.FEED
    HomeTabKey.LATER -> HomeTab.LATER
    HomeTabKey.BOOKS -> HomeTab.BOOKS
}

internal fun HomeTab.toPreferenceKey(): HomeTabKey = when (this) {
    HomeTab.FEED -> HomeTabKey.FEED
    HomeTab.LATER -> HomeTabKey.LATER
    HomeTab.BOOKS -> HomeTabKey.BOOKS
}
