package com.epod.reader.ui.screens

import android.graphics.Bitmap
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.runtime.Immutable
import androidx.compose.ui.unit.Dp
import com.epod.eink.ui.components.EInkInlineActionState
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
import com.epod.reader.data.db.FeedDestination
import com.epod.reader.data.db.FeedDirectoryRow
import com.epod.reader.data.db.FeedFolderEntity
import com.epod.reader.data.db.FeedSortOrder
import com.epod.reader.data.db.FeedSubscriptionEntity
import com.epod.reader.data.db.ReaderDocumentEntity
import com.epod.reader.data.db.XRayBookStateEntity
import com.epod.reader.data.favicon.FaviconBitmap
import com.epod.reader.data.prefs.HomeTabKey
import com.epod.reader.data.prefs.ReadingPaceTracker
import com.epod.reader.data.sync.SyncProgress
import com.epod.reader.data.sync.TabSyncStatus
import com.epod.reader.ui.ReaderViewModel
import com.epod.reader.ui.home.HomePaginationHelper
import com.epod.reader.ui.home.HomeScrollPosition
import com.epod.reader.ui.home.HomeSlice
import com.epod.reader.ui.state.ArticleFilter
import com.epod.reader.ui.state.FeedFilter
import com.epod.reader.ui.state.FeedManageSheetState
import com.epod.reader.ui.state.FeedMarkReadConfirmTarget
import com.epod.reader.ui.state.HomeTab

@Immutable
data class HomeScreenState(
    val selectedTab: HomeTab = HomeTab.FEED,
    val feedFilter: FeedFilter = FeedFilter.UNSEEN,
    val articleFilter: ArticleFilter = ArticleFilter.LATER,
    val feedUnseenArticles: List<ReaderDocumentEntity> = emptyList(),
    val feedSeenArticles: List<ReaderDocumentEntity> = emptyList(),
    val feedCapabilities: BackendCapabilities = BackendCapabilities(),
    val feedDestination: FeedDestination = FeedDestination.Directory,
    val feedDirectoryRows: List<FeedDirectoryRow> = emptyList(),
    val feedDirectoryPage: Int = 0,
    val feedDirectoryRowsPerPage: Int = HomePaginationHelper.FEED_DIRECTORY_ROWS_PER_PAGE,
    val feedDirectoryScrollResetGeneration: Int = 0,
    val feedSortOrder: FeedSortOrder = FeedSortOrder.OLDEST_FIRST,
    val feedAutoMarkRead: Boolean = true,
    val feedHideReadFeeds: Boolean = false,
    val feedFolders: List<FeedFolderEntity> = emptyList(),
    val activeFeedDestinationTitle: String = "All",
    val showFeedSortSheet: Boolean = false,
    val feedMarkReadConfirm: FeedMarkReadConfirmTarget? = null,
    val feedManageSheet: FeedManageSheetState? = null,
    val laterArticles: List<ReaderDocumentEntity> = emptyList(),
    val archiveArticles: List<ReaderDocumentEntity> = emptyList(),
    val books: List<ReaderDocumentEntity> = emptyList(),
    val organizedBooks: List<BookLibraryItem> = BookLibraryOrganizer.computeSeriesCounts(books).let { counts ->
        books.map { book ->
            val key = BookLibraryOrganizer.normalizeSeriesKey(book.seriesName)
            BookLibraryItem.SingleBook(
                book = book,
                seriesKey = key,
                seriesTotalCount = if (book.isBook && key.isNotEmpty()) (counts[key] ?: 0) else 0,
            )
        }
    },
    val continueReadingBook: ReaderDocumentEntity? = null,
    val continueReadingLaterArticle: ReaderDocumentEntity? = null,
    val openedSeriesBooks: List<ReaderDocumentEntity> = emptyList(),
    val bookShelfFilter: BookShelfFilter = BookShelfFilter.ACTIVE,
    val bookSortOption: BookSortOption = BookSortOption.RECENT_ACTIVITY,
    val bookViewMode: BookViewMode = BookViewMode.GRID,
    val bookPinReadingFirst: Boolean = true,
    val bookStackSeries: Boolean = true,
    val openedSeriesKey: String? = null,
    val seriesBooksPage: Int = 0,
    val bookShelfCounts: Map<BookShelfFilter, Int> = BookShelfFilter.entries.associateWith {
        if (it == BookShelfFilter.ACTIVE) books.size else 0
    },
    val selectedBookForDetails: ReaderDocumentEntity? = null,
    val showBooksSortSheet: Boolean = false,
    val feedUnseenPage: Int = 0,
    val feedSeenPage: Int = 0,
    val feedUnseenScrollResetGeneration: Int = 0,
    val feedArticlesPerPage: Int = ReaderViewModel.ARTICLES_PER_PAGE,
    val laterArticlesPerPage: Int = ReaderViewModel.ARTICLES_PER_PAGE,
    val laterPage: Int = 0,
    val archivePage: Int = 0,
    val booksPage: Int = 0,
    val booksScrollResetGeneration: Int = 0,
    val seriesBooksScrollResetGeneration: Int = 0,
    val sessionSeenIds: Set<String> = emptySet(),
    val nonEInkMode: Boolean = false,
    val isScreenInteractive: Boolean = true,
    val activeDownloads: Set<String> = emptySet(),
    val readingCharsPerMinuteByTab: Map<HomeTabKey, Float> =
        HomeTabKey.entries.associateWith { ReadingPaceTracker.DEFAULT_CHARS_PER_MINUTE },
    val accountSnapshot: AccountStoreSnapshot = AccountStoreSnapshot(),
    val tabStatusBySlot: Map<TabSlot, TabSyncStatus> = emptyMap(),
    val currentTabSyncProgress: (TabSlot) -> SyncProgress = { slot ->
        tabStatusBySlot[slot]?.syncProgress ?: SyncProgress()
    },
    val laterCapabilities: BackendCapabilities = BackendCapabilities(supportsArchive = true, supportsFavorites = true),
    val allDescriptors: List<BackendDescriptor> = emptyList(),
    val homeToastMessage: String? = null,
    val isLoadingMoreFeed: Boolean = false,
    val isLoadingMoreArchive: Boolean = false,
    val faviconCacheVersion: Int = 0,
    val selectedBookXRayState: XRayBookStateEntity? = null,
    val xrayHasApiKey: Boolean = false,
    val xrayCellularConfirmDocId: String? = null,
    val xrayCellularConfirmIsFullBook: Boolean = false,
    val isOnline: Boolean = true,
    val isUnmeteredWifi: Boolean = true,
)

@Immutable
data class HomeNavigationActions(
    val onSelectTab: (HomeTab) -> Unit = {},
    val onUseAccountForTab: (TabSlot, AccountId) -> Unit = { _, _ -> },
    val onConnectProvider: (ProviderType, TabSlot) -> Unit = { _, _ -> },
    val onReauthAccount: (ProviderType, TabSlot, AccountId) -> Unit = { _, _, _ -> },
    val onResetPageToZero: () -> Unit = {},
    val onSyncNow: () -> Unit = {},
    val onOpenSettings: () -> Unit = {},
    val onOpenDocument: (ReaderDocumentEntity) -> Unit = {},
    val getHomeScrollPosition: (HomeSlice) -> HomeScrollPosition = { HomeScrollPosition.ZERO },
    val getHomeScrollGeneration: (HomeSlice) -> Int = { 0 },
    val onSaveHomeScrollPosition: (HomeSlice, Int, Int, Int) -> Unit = { _, _, _, _ -> },
)

@Immutable
data class HomeFeedActions(
    val onSelectFeedFilter: (FeedFilter) -> Unit = {},
    val onOpenFeedDestination: (FeedDestination) -> Unit = {},
    val onNavigateBackToFeedDirectory: () -> Unit = {},
    val onToggleFeedFolderExpanded: (String) -> Unit = {},
    val onToggleFeedHideReadFeeds: () -> Unit = {},
    val onSelectFeedSortOrder: (FeedSortOrder) -> Unit = {},
    val onSetFeedAutoMarkRead: (Boolean) -> Unit = {},
    val onSetFeedSortSheetVisible: (Boolean) -> Unit = {},
    val onFeedDirectoryPageChange: (Int) -> Unit = {},
    val onFeedDirectoryRowsPerPageChange: (Int) -> Unit = {},
    val onRequestMarkDirectoryScopeRead: (FeedMarkReadConfirmTarget) -> Unit = {},
    val onDismissMarkDirectoryScopeRead: () -> Unit = {},
    val onConfirmMarkDirectoryScopeRead: () -> Unit = {},
    val onOpenAddFeedOrFolder: () -> Unit = {},
    val onOpenAddFeedSheet: () -> Unit = {},
    val onOpenCreateFolderSheet: () -> Unit = {},
    val onOpenEditFeedSheet: (FeedSubscriptionEntity) -> Unit = {},
    val onOpenEditFolderSheet: (FeedFolderEntity, Int) -> Unit = { _, _ -> },
    val onDismissFeedManageSheet: () -> Unit = {},
    val onUpdateFeedManageSheet: ((FeedManageSheetState) -> FeedManageSheetState) -> Unit = {},
    val onSubmitAddFeed: (String?) -> Unit = {},
    val onSubmitCreateFolder: () -> Unit = {},
    val onSubmitEditFeed: () -> Unit = {},
    val onSubmitUnsubscribeFeed: () -> Unit = {},
    val onSubmitRenameFolder: () -> Unit = {},
    val onSubmitDeleteFolder: () -> Unit = {},
    val onFeedUnseenPageChange: (Int) -> Unit = {},
    val onFeedSeenPageChange: (Int) -> Unit = {},
    val onFeedArticlesPerPageChange: (Int) -> Unit = {},
    val onAdvancePastFinalFeedUnseenPage: () -> Unit = {},
    val onAdvancePastFinalFeedSeenPage: () -> Unit = {},
    val onMarkFeedArticlesSeenOnScroll: (List<String>) -> Unit = {},
    val onMarkAllFeedUnseenSeen: () -> Unit = {},
    val onToggleFeedSeen: (ReaderDocumentEntity) -> Unit = {},
    val onSaveFeedToLater: (ReaderDocumentEntity) -> Unit = {},
)

@Immutable
data class HomeLaterActions(
    val onSelectArticleFilter: (ArticleFilter) -> Unit = {},
    val onLaterArticlesPerPageChange: (Int) -> Unit = {},
    val onLaterPageChange: (Int) -> Unit = {},
    val onArchivePageChange: (Int) -> Unit = {},
    val onAdvancePastFinalArchivePage: () -> Unit = {},
    val onToggleLaterArchive: (ReaderDocumentEntity) -> Unit = {},
    val onToggleLaterFavorite: (ReaderDocumentEntity) -> Unit = {},
)

@Immutable
data class HomeBooksActions(
    val onBooksPageChange: (Int) -> Unit = {},
    val onSeriesBooksPageChange: (Int) -> Unit = {},
    val onSelectBookShelfFilter: (BookShelfFilter) -> Unit = {},
    val onSelectBookSortOption: (BookSortOption) -> Unit = {},
    val onSelectBookViewMode: (BookViewMode) -> Unit = {},
    val onSetBookPinReadingFirst: (Boolean) -> Unit = {},
    val onSetBookStackSeries: (Boolean) -> Unit = {},
    val onSetBooksSortSheetVisible: (Boolean) -> Unit = {},
    val onOpenSeriesStack: (String) -> Unit = {},
    val onCloseSeriesStack: () -> Unit = {},
    val onOpenBookDetails: (String) -> Unit = {},
    val onCloseBookDetails: () -> Unit = {},
    val onSetBookStatus: (String, BookStatus) -> Unit = { _, _ -> },
    val onToggleBookFavorite: (String) -> Unit = {},
    val onDownloadBook: (String) -> Unit = {},
    val onRemoveBookDownload: (String) -> Unit = {},
)

@Immutable
data class HomeXRayActions(
    val onPrepareOrResumeXRay: ((String) -> Unit)? = null,
    val onIndexFullBookXRay: ((String) -> Unit)? = null,
    val onPauseXRay: ((String) -> Unit)? = null,
    val onConfirmXRayCellular: ((String, Boolean) -> Unit)? = null,
    val onDismissXRayCellularConfirm: (() -> Unit)? = null,
    val onOpenXRayConfig: (() -> Unit)? = null,
    val onIndexNowOnMeteredXRay: ((String) -> Unit)? = null,
)

@Immutable
data class HomeMediaLoaders(
    val peekCachedCover: (String) -> Bitmap? = { null },
    val loadCoverBitmap: suspend (ReaderDocumentEntity) -> Bitmap? = { null },
    val peekCachedFavicon: (ReaderDocumentEntity) -> FaviconBitmap? = { null },
    val loadFaviconsForPage: suspend (List<ReaderDocumentEntity>) -> Map<String, FaviconBitmap?> = { emptyMap() },
    val loadFaviconBitmap: suspend (ReaderDocumentEntity) -> FaviconBitmap? = { null },
    val peekCachedSubscriptionFavicon: (FeedSubscriptionEntity) -> FaviconBitmap? = { null },
    val loadSubscriptionFaviconBitmap: suspend (FeedSubscriptionEntity) -> FaviconBitmap? = { null },
    val loadSubscriptionFaviconsForPage: suspend (List<FeedSubscriptionEntity>) -> Map<String, FaviconBitmap?> = { emptyMap() },
)

@Immutable
internal data class HomeTabChromeContext(
    val activeTabSlot: TabSlot,
    val activeProviderLabel: String?,
    val tabNeedsReauth: Boolean,
    val isTabSyncing: Boolean,
    val displayedSyncProgress: SyncProgress,
    val activeSyncingMessage: String,
    val isRefreshingIndicator: Boolean,
    val chromePadding: PaddingValues,
    val visibleTopBarBottomPx: () -> Int,
    val rowHorizPadDp: Dp,
    val inlineActionState: EInkInlineActionState,
)
