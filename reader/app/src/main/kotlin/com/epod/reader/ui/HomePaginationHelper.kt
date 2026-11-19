package com.epod.reader.ui

import com.epod.reader.data.HomeTabKey
import com.epod.reader.data.ReaderDocumentEntity

internal enum class HomeSlice {
    FEED_UNSEEN,
    FEED_SEEN,
    LATER,
    ARCHIVE,
    BOOKS,
}

internal object HomePaginationHelper {
    const val FEED_ITEMS_PER_PAGE = 4
    const val SAVED_ARTICLES_PER_PAGE = 6
    const val ARTICLES_PER_PAGE = SAVED_ARTICLES_PER_PAGE
    const val BOOKS_PER_PAGE = 4

    fun homePageCount(itemCount: Int, pageSize: Int): Int =
        if (itemCount <= 0) 1 else (itemCount + pageSize - 1) / pageSize

    fun clampPage(page: Int, itemCount: Int, pageSize: Int): Int =
        page.coerceIn(0, homePageCount(itemCount, pageSize) - 1)

    fun activeSlice(state: ReaderUiState): HomeSlice = when (state.selectedTab) {
        HomeTab.FEED -> when (state.feedFilter) {
            FeedFilter.UNSEEN -> HomeSlice.FEED_UNSEEN
            FeedFilter.SEEN -> HomeSlice.FEED_SEEN
        }
        HomeTab.LATER -> when (state.articleFilter) {
            ArticleFilter.LATER -> HomeSlice.LATER
            ArticleFilter.ARCHIVE -> HomeSlice.ARCHIVE
        }
        HomeTab.BOOKS -> HomeSlice.BOOKS
    }

    fun currentPage(state: ReaderUiState, slice: HomeSlice = activeSlice(state)): Int = when (slice) {
        HomeSlice.FEED_UNSEEN -> state.feedUnseenPage
        HomeSlice.FEED_SEEN -> state.feedSeenPage
        HomeSlice.LATER -> state.laterPage
        HomeSlice.ARCHIVE -> state.archivePage
        HomeSlice.BOOKS -> state.booksPage
    }

    fun itemCount(state: ReaderUiState, slice: HomeSlice = activeSlice(state)): Int = when (slice) {
        HomeSlice.FEED_UNSEEN -> state.feedUnseenArticles.size
        HomeSlice.FEED_SEEN -> state.feedSeenArticles.size
        HomeSlice.LATER -> state.laterArticles.size
        HomeSlice.ARCHIVE -> state.archiveArticles.size
        HomeSlice.BOOKS -> state.activeBooks.size
    }

    fun pageSize(slice: HomeSlice): Int = when (slice) {
        HomeSlice.FEED_UNSEEN, HomeSlice.FEED_SEEN -> FEED_ITEMS_PER_PAGE
        HomeSlice.LATER, HomeSlice.ARCHIVE -> SAVED_ARTICLES_PER_PAGE
        HomeSlice.BOOKS -> BOOKS_PER_PAGE
    }

    fun withSlicePage(state: ReaderUiState, slice: HomeSlice, targetPage: Int): ReaderUiState {
        val clamped = clampPage(targetPage, itemCount(state, slice), pageSize(slice))
        return when (slice) {
            HomeSlice.FEED_UNSEEN -> state.copy(feedUnseenPage = clamped)
            HomeSlice.FEED_SEEN -> state.copy(feedSeenPage = clamped)
            HomeSlice.LATER -> state.copy(laterPage = clamped)
            HomeSlice.ARCHIVE -> state.copy(archivePage = clamped)
            HomeSlice.BOOKS -> state.copy(booksPage = clamped)
        }
    }

    fun clampAllPages(
        state: ReaderUiState,
        feedUnseenCount: Int,
        feedSeenCount: Int,
        laterCount: Int,
        archiveCount: Int,
        booksCount: Int,
    ): ReaderUiState = state.copy(
        feedUnseenPage = clampPage(state.feedUnseenPage, feedUnseenCount, FEED_ITEMS_PER_PAGE),
        feedSeenPage = clampPage(state.feedSeenPage, feedSeenCount, FEED_ITEMS_PER_PAGE),
        laterPage = clampPage(state.laterPage, laterCount, SAVED_ARTICLES_PER_PAGE),
        archivePage = clampPage(state.archivePage, archiveCount, SAVED_ARTICLES_PER_PAGE),
        booksPage = clampPage(state.booksPage, booksCount, BOOKS_PER_PAGE),
    )

    fun feedUnseenPageIdsToMark(
        items: List<ReaderDocumentEntity>,
        prevPage: Int,
        targetPage: Int,
        markSeenOnFlip: Boolean,
    ): List<String> {
        if (!markSeenOnFlip || items.isEmpty()) return emptyList()
        val clampedPrev = clampPage(prevPage, items.size, FEED_ITEMS_PER_PAGE)
        val clampedTarget = clampPage(targetPage, items.size, FEED_ITEMS_PER_PAGE)
        if (clampedTarget <= clampedPrev) return emptyList()
        val startIdx = clampedPrev * FEED_ITEMS_PER_PAGE
        val endIdx = minOf((clampedPrev + 1) * FEED_ITEMS_PER_PAGE, items.size)
        if (startIdx >= endIdx) return emptyList()
        return items.subList(startIdx, endIdx).map { it.id }
    }

    fun isAtFinalFeedUnseenPage(state: ReaderUiState): Boolean {
        val items = state.feedUnseenArticles
        val totalPages = homePageCount(items.size, FEED_ITEMS_PER_PAGE)
        val activePage = clampPage(state.feedUnseenPage, items.size, FEED_ITEMS_PER_PAGE)
        return activePage >= totalPages - 1
    }

    fun isAtFinalArchivePage(state: ReaderUiState): Boolean =
        isAtFinalSlicePage(state.archiveArticles, state.archivePage, SAVED_ARTICLES_PER_PAGE)

    fun isAtFinalFeedSeenPage(state: ReaderUiState): Boolean =
        isAtFinalSlicePage(state.feedSeenArticles, state.feedSeenPage, FEED_ITEMS_PER_PAGE)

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
        val activePage = clampPage(state.feedUnseenPage, items.size, FEED_ITEMS_PER_PAGE)
        val startIdx = activePage * FEED_ITEMS_PER_PAGE
        return if (startIdx < items.size) {
            items.subList(startIdx, items.size).map { it.id }
        } else {
            emptyList()
        }
    }

    fun partitionFeedArticles(
        feedDocs: List<ReaderDocumentEntity>,
        sessionSeenIds: Set<String>,
    ): Pair<List<ReaderDocumentEntity>, List<ReaderDocumentEntity>> {
        val feedUnseen = feedDocs.filter { !it.isSeen || it.id in sessionSeenIds }
        val feedSeen = feedDocs
            .filter { it.isSeen }
            .sortedWith(
                compareByDescending<ReaderDocumentEntity> { it.feedPublishedAtMs }
                    .thenBy { it.id },
            )
        return feedUnseen to feedSeen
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
