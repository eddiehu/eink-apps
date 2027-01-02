package com.epod.reader.ui.state

import com.epod.eink.preview.KompaktPreviewMode
import com.epod.eink.storage.EInkAppearanceState
import com.epod.eink.system.CutoutOverlayMode
import com.epod.eink.system.LauncherIconStyle
import com.epod.eink.system.MuditaDisplayMode
import com.epod.eink.ui.font.EInkFontCatalog
import com.epod.eink.ui.font.EInkFontFamily
import com.epod.eink.ui.font.EInkFontSelection
import com.epod.eink.ui.font.EInkUiFontScale
import com.epod.eink.ui.theme.DarkColorTheme
import com.epod.eink.ui.theme.LightColorTheme
import com.epod.eink.ui.theme.NightModeSetting
import com.epod.reader.backends.api.BackendRegistry
import com.epod.reader.backends.api.capabilitiesFor
import com.epod.reader.backends.auth.AccountStore
import com.epod.reader.backends.auth.AccountStoreSnapshot
import com.epod.reader.backends.common.resolveExternalHttpUrl
import com.epod.reader.backends.model.AccountId
import com.epod.reader.backends.model.AccountRecord
import com.epod.reader.backends.model.BackendCapabilities
import com.epod.reader.backends.model.DiscoveredFeed
import com.epod.reader.backends.model.GReaderPreset
import com.epod.reader.backends.model.ProviderType
import com.epod.reader.backends.model.TabSlot
import com.epod.reader.data.db.BookLibraryItem
import com.epod.reader.data.db.BookShelfFilter
import com.epod.reader.data.db.BookSortOption
import com.epod.reader.data.db.BookViewMode
import com.epod.reader.data.db.FeedDestination
import com.epod.reader.data.db.FeedDirectoryOrganizer
import com.epod.reader.data.db.FeedDirectoryRow
import com.epod.reader.data.db.FeedFolderEntity
import com.epod.reader.data.db.FeedFolderMembershipEntity
import com.epod.reader.data.db.FeedSortOrder
import com.epod.reader.data.db.FeedSubscriptionEntity
import com.epod.reader.data.prefs.HomeTabKey
import com.epod.reader.data.db.ReaderDocumentEntity
import com.epod.reader.data.prefs.ReadingPaceTracker
import com.epod.reader.data.content.StorageStats
import com.epod.reader.data.sync.TabSyncStatus
import com.epod.reader.data.xray.XRayAvailableModel
import com.epod.reader.data.db.XRayBookStateEntity
import com.epod.reader.data.xray.XRayCacheStats
import com.epod.reader.data.xray.XRayModelCatalog
import com.epod.reader.data.xray.XRayThinkingLevel
import com.epod.reader.engine.model.DisplayConfigBucket
import com.epod.reader.engine.model.DocBlock
import com.epod.reader.engine.model.FootnoteDefinition
import com.epod.reader.engine.model.ImageAltText
import com.epod.reader.engine.model.PaginatedDocument
import com.epod.reader.engine.model.ParsedDocument
import com.epod.reader.engine.model.ReaderFooterMetricMode
import com.epod.reader.engine.model.ReaderFormatting
import com.epod.reader.engine.xray.XRayEntityCard
import com.epod.reader.engine.xray.XRayEntityCategory
import com.epod.reader.engine.xray.XRayIndexingEstimate
import com.epod.reader.engine.xray.XRayMentionExcerpt
import com.epod.reader.engine.xray.XRayRecapSnapshot
import com.epod.reader.ui.home.HomePaginationHelper

sealed interface AppRoute {
    data object Home : AppRoute
    data class Reader(val docId: String) : AppRoute
    data class Toc(val docId: String) : AppRoute
    data class XRay(val docId: String) : AppRoute
    data object Settings : AppRoute
    data object AppearanceSettings : AppRoute
    data class XRayConfig(val returnRoute: AppRoute = AppRoute.Settings) : AppRoute
    data object Accounts : AppRoute
    data class ConnectSource(
        val provider: ProviderType,
        val targetTab: TabSlot? = null,
        val reauthAccountId: AccountId? = null,
        val returnToAccounts: Boolean = false,
    ) : AppRoute
    data object UiFontPicker : AppRoute
    data object DevSettings : AppRoute
}

internal fun resolveReaderPushParent(route: AppRoute): AppRoute? = when (route) {
    AppRoute.Home -> null
    is AppRoute.Reader, AppRoute.Settings -> AppRoute.Home
    AppRoute.AppearanceSettings, AppRoute.Accounts, AppRoute.UiFontPicker, AppRoute.DevSettings -> AppRoute.Settings
    is AppRoute.XRayConfig -> route.returnRoute
    is AppRoute.ConnectSource -> if (route.returnToAccounts) AppRoute.Accounts else AppRoute.Home
    is AppRoute.Toc -> AppRoute.Reader(route.docId)
    is AppRoute.XRay -> AppRoute.Reader(route.docId)
}

internal fun isReaderRootRoute(route: AppRoute): Boolean = route is AppRoute.Home

enum class HomeTab {
    FEED,
    LATER,
    BOOKS,
}

fun HomeTab.toTabSlot(): TabSlot = when (this) {
    HomeTab.FEED -> TabSlot.FEED
    HomeTab.LATER -> TabSlot.LATER
    HomeTab.BOOKS -> TabSlot.BOOKS
}

enum class FeedFilter {
    UNSEEN,
    SEEN,
}

sealed interface FeedMarkReadConfirmTarget {
    val title: String
    val unreadCount: Int

    data class Folder(
        val folderId: String,
        override val title: String,
        override val unreadCount: Int,
    ) : FeedMarkReadConfirmTarget

    data class Feed(
        val feedId: String,
        override val title: String,
        override val unreadCount: Int,
    ) : FeedMarkReadConfirmTarget
}

sealed interface FeedManageSheetState {
    val isSubmitting: Boolean
    val errorMessage: String?

    data object AddMenu : FeedManageSheetState {
        override val isSubmitting: Boolean = false
        override val errorMessage: String? = null
    }

    data class AddFeed(
        val urlDraft: String = "",
        val selectedFolderIds: Set<String> = emptySet(),
        val newFolderDraft: String = "",
        val discoveredChoices: List<DiscoveredFeed> = emptyList(),
        override val isSubmitting: Boolean = false,
        override val errorMessage: String? = null,
    ) : FeedManageSheetState

    data class CreateFolder(
        val titleDraft: String = "",
        override val isSubmitting: Boolean = false,
        override val errorMessage: String? = null,
    ) : FeedManageSheetState

    data class EditFeed(
        val feed: FeedSubscriptionEntity,
        val titleDraft: String,
        val selectedFolderIds: Set<String>,
        val newFolderDraft: String = "",
        val confirmUnsubscribe: Boolean = false,
        override val isSubmitting: Boolean = false,
        override val errorMessage: String? = null,
    ) : FeedManageSheetState

    data class EditFolder(
        val folder: FeedFolderEntity,
        val titleDraft: String,
        val feedCount: Int,
        val moveTargetFolderId: String? = null,
        val confirmDelete: Boolean = false,
        override val isSubmitting: Boolean = false,
        override val errorMessage: String? = null,
    ) : FeedManageSheetState
}

enum class ArticleFilter {
    LATER,
    ARCHIVE,
}

enum class ConfirmAction {
    NONE,
    ARCHIVE_ARTICLE,
    MOVE_TO_LATER,
    FINISH_BOOK,
    READ_BOOK_AGAIN,
}

data class ReaderShareSheetState(
    val docId: String,
    val title: String,
    val originalUrl: String?,
    val publicShareUrl: String?,
    val isCreatingLink: Boolean = false,
    val isRevokingLink: Boolean = false,
    val errorMessage: String? = null,
) {
    val isBusy: Boolean get() = isCreatingLink || isRevokingLink
}

data class PendingExternalShareEvent(
    val seq: Long,
    val title: String,
    val url: String,
)

data class RemoteProgressSyncSheetState(
    val docId: String,
    val currentProgress: Float,
    val remoteProgress: Float,
    val remoteUpdatedAtMs: Long = 0L,
    val currentChapterTitle: String? = null,
    val targetChapterTitle: String? = null,
)

data class ReaderImageLoadContext(
    val isDownloadingImages: Boolean = false,
    val isOnline: Boolean = false,
    val isWifiOnlyBlocked: Boolean = false,
    val isLocalBook: Boolean = false,
)

data class ReaderReturnAnchor(
    val charOffset: Int,
    val sourcePageNumber: Int? = null,
    val sourceProgress: Float = 0f,
)

data class ReadwiseTokenMismatchPrompt(
    val existingAccountId: AccountId,
    val existingDisplayLabel: String,
    val verifiedAccount: AccountRecord,
)

enum class XRayTab(val label: String) {
    CHAPTERS("Chapters"),
    RECAP("Recap"),
    INDEX("Index"),
}

sealed interface XRayConfigTestStatus {
    data object Idle : XRayConfigTestStatus
    data object Testing : XRayConfigTestStatus
    data class Success(val message: String) : XRayConfigTestStatus
    data class Error(val message: String) : XRayConfigTestStatus
}

data class WordLookupSheetState(
    val docId: String,
    val tappedWord: String,
    val expandedPhrase: String,
    val globalCharOffset: Int,
    val matchedEntity: XRayEntityCard? = null,
    val matchedEntities: List<XRayEntityCard> = listOfNotNull(matchedEntity),
    val priorExcerpts: List<XRayMentionExcerpt> = emptyList(),
    val onlineExplanation: String? = null,
    val isExplainingOnline: Boolean = false,
    val onlineError: String? = null,
    val hasApiKey: Boolean = false,
    val isOnline: Boolean = true,
)

data class XRayUiState(
    val hasApiKey: Boolean = false,
    val isOnline: Boolean = true,
    val isUnmeteredWifi: Boolean = true,
    val modelId: String = XRayModelCatalog.DEFAULT_MODEL_ID,
    val thinkingLevel: XRayThinkingLevel = XRayThinkingLevel.AUTO,
    val autoIndexOnWifi: Boolean = false,
    val bookStatesByDocId: Map<String, XRayBookStateEntity> = emptyMap(),
    val configDraftKey: String = "",
    val configTestStatus: XRayConfigTestStatus = XRayConfigTestStatus.Idle,
    val configCacheStats: XRayCacheStats? = null,
    val isClearingAllData: Boolean = false,
    val availableModels: List<XRayAvailableModel> = emptyList(),
    val isLoadingModels: Boolean = false,
    val modelsLoadError: String? = null,
    val activeTab: XRayTab = XRayTab.CHAPTERS,
    val recapPage: Int = 0,
    val recapTotalPages: Int = 1,
    val selectedRecentBlockIndex: Int? = null,
    val recapSnapshot: XRayRecapSnapshot? = null,
    val visibleEntities: List<XRayEntityCard> = emptyList(),
    val onThisPageEntities: List<XRayEntityCard> = emptyList(),
    val entitySearchQuery: String = "",
    val indexPage: Int = 0,
    val indexTotalPages: Int = 1,
    val selectedEntityCard: XRayEntityCard? = null,
    val currentChapterRefinedText: String? = null,
    val currentChapterRefinedDocId: String? = null,
    val currentChapterRefinedCutoff: Int? = null,
    val currentChapterRefinedCharOffset: Int? = null,
    val isRefiningCurrentChapter: Boolean = false,
    val currentChapterRefineError: String? = null,
    val cellularConfirmDocId: String? = null,
    val cellularConfirmIsFullBook: Boolean = false,
    val indexingEstimate: XRayIndexingEstimate? = null,
) {
    fun formatConfigSummary(): String {
        if (!hasApiKey) return "Not Set"
        return XRayModelCatalog.formatModelSummary(modelId)
    }

    internal fun withoutActiveBookTransientState(): XRayUiState = copy(
        recapPage = 0,
        indexPage = 0,
        selectedRecentBlockIndex = null,
        recapSnapshot = null,
        visibleEntities = emptyList(),
        onThisPageEntities = emptyList(),
        entitySearchQuery = "",
        selectedEntityCard = null,
        currentChapterRefinedText = null,
        currentChapterRefinedDocId = null,
        currentChapterRefinedCutoff = null,
        currentChapterRefinedCharOffset = null,
        isRefiningCurrentChapter = false,
        currentChapterRefineError = null,
        cellularConfirmDocId = null,
        cellularConfirmIsFullBook = false,
        indexingEstimate = null,
    )
}

data class ConnectSourceUiState(
    val provider: ProviderType = ProviderType.READWISE,
    val targetTab: TabSlot? = null,
    val reauthAccountId: AccountId? = null,
    val returnToAccounts: Boolean = false,
    val isIdentityLocked: Boolean = false,
    val token: String = "",
    val email: String = "",
    val username: String = "",
    val password: String = "",
    val gReaderPreset: GReaderPreset = GReaderPreset.FRESHRSS,
    val serverUrl: String = GReaderPreset.FRESHRSS.defaultBaseUrl.orEmpty(),
    val isSubmitting: Boolean = false,
    val errorMessage: String? = null,
    val readwiseMismatchPrompt: ReadwiseTokenMismatchPrompt? = null,
)

data class ReaderUiState(
    val route: AppRoute = AppRoute.Home,
    val accountSnapshot: AccountStoreSnapshot = AccountStoreSnapshot(),
    val tabStatusBySlot: Map<TabSlot, TabSyncStatus> = emptyMap(),
    val feedCapabilities: BackendCapabilities = BackendCapabilities(),
    val laterCapabilities: BackendCapabilities = BackendCapabilities(),
    val booksCapabilities: BackendCapabilities = BackendCapabilities(),
    val pendingOutboxCountByTab: Map<TabSlot, Int> = emptyMap(),
    val accountsButtonLabel: String = "Accounts",
    val homeToastMessage: String? = null,
    val readerToastMessage: String? = null,
    val isFetchingFullArticle: Boolean = false,
    val canToggleFeedAutoFullText: Boolean = false,
    val isActiveFeedAutoFullText: Boolean = false,
    val isUpdatingFeedAutoFullText: Boolean = false,
    val connectSourceState: ConnectSourceUiState? = null,
    val connectSourceAuthCommitSeq: Long = 0L,
    val selectedTab: HomeTab = HomeTab.FEED,
    val feedFilter: FeedFilter = FeedFilter.UNSEEN,
    val articleFilter: ArticleFilter = ArticleFilter.LATER,
    val feedDestination: FeedDestination = FeedDestination.Directory,
    val feedDirectoryLoaded: Boolean = false,
    val feedDirectoryPage: Int = 0,
    val feedDirectoryRowsPerPage: Int = HomePaginationHelper.FEED_DIRECTORY_ROWS_PER_PAGE,
    val feedDirectoryScrollResetGeneration: Int = 0,
    val feedSortOrder: FeedSortOrder = FeedSortOrder.OLDEST_FIRST,
    val feedAutoMarkRead: Boolean = true,
    val feedHideReadFeeds: Boolean = false,
    val feedExpandedFolderIds: Set<String> = emptySet(),
    val showFeedSortSheet: Boolean = false,
    val feedMarkReadConfirm: FeedMarkReadConfirmTarget? = null,
    val feedManageSheet: FeedManageSheetState? = null,
    val feedFolders: List<FeedFolderEntity> = emptyList(),
    val feedSubscriptions: List<FeedSubscriptionEntity> = emptyList(),
    val feedFolderMemberships: List<FeedFolderMembershipEntity> = emptyList(),
    val feedDirectoryRows: List<FeedDirectoryRow> = emptyList(),
    val allFeedArticles: List<ReaderDocumentEntity> = emptyList(),
    val feedUnseenPage: Int = 0,
    val feedSeenPage: Int = 0,
    val feedUnseenScrollResetGeneration: Int = 0,
    val feedArticlesPerPage: Int = HomePaginationHelper.ARTICLES_PER_PAGE,
    val laterArticlesPerPage: Int = HomePaginationHelper.ARTICLES_PER_PAGE,
    val laterPage: Int = 0,
    val archivePage: Int = 0,
    val booksPage: Int = 0,
    val booksScrollResetGeneration: Int = 0,
    val bookShelfFilter: BookShelfFilter = BookShelfFilter.ACTIVE,
    val bookSortOption: BookSortOption = BookSortOption.RECENT_ACTIVITY,
    val bookViewMode: BookViewMode = BookViewMode.GRID,
    val bookPinReadingFirst: Boolean = true,
    val bookStackSeries: Boolean = true,
    val openedSeriesKey: String? = null,
    val seriesBooksPage: Int = 0,
    val seriesBooksScrollResetGeneration: Int = 0,
    val feedUnseenArticles: List<ReaderDocumentEntity> = emptyList(),
    val feedSeenArticles: List<ReaderDocumentEntity> = emptyList(),
    val sessionSeenIds: Set<String> = emptySet(),
    val laterArticles: List<ReaderDocumentEntity> = emptyList(),
    val archiveArticles: List<ReaderDocumentEntity> = emptyList(),
    val books: List<ReaderDocumentEntity> = emptyList(),
    val organizedBooks: List<BookLibraryItem> = emptyList(),
    val openedSeriesBooks: List<ReaderDocumentEntity> = emptyList(),
    val bookShelfCounts: Map<BookShelfFilter, Int> = BookShelfFilter.entries.associateWith { 0 },
    val lastReadBookId: String? = null,
    val continueReadingBook: ReaderDocumentEntity? = null,
    val lastReadLaterArticleId: String? = null,
    val continueReadingLaterArticle: ReaderDocumentEntity? = null,
    val selectedBookForDetails: ReaderDocumentEntity? = null,
    val showBooksSortSheet: Boolean = false,
    val activeDownloads: Set<String> = emptySet(),
    val isSyncing: Boolean = false,
    val isLoadingMoreFeed: Boolean = false,
    val isLoadingMoreArchive: Boolean = false,
    val syncError: String? = null,
    val nightModeSetting: NightModeSetting = NightModeSetting.AUTO,
    val darkAppIcon: Boolean = false,
    val launcherIconStyle: LauncherIconStyle = LauncherIconStyle.WHITE,
    val wifiOnlyDownloads: Boolean = true,
    val postSessionsToFeed: Boolean = false,
    val nonEInkMode: Boolean = false,
    val lightColorTheme: LightColorTheme = LightColorTheme.WHITE,
    val darkColorTheme: DarkColorTheme = DarkColorTheme.BLACK,
    val uiFontSelection: EInkFontSelection = EInkFontSelection(),
    val uiFontScalePercent: Int = EInkUiFontScale.DEFAULT_PERCENT,
    val userFonts: List<EInkFontFamily> = emptyList(),
    val customFontGeneration: Long = 0L,
    val customFontFolderName: String? = null,
    val isScanningCustomFonts: Boolean = false,
    val activeReadingTabKey: HomeTabKey = HomeTabKey.FEED,
    val activeReadingFontSelection: EInkFontSelection = EInkFontSelection(EInkFontCatalog.DEFAULT_READING_FONT_ID),
    val isScreenInteractive: Boolean = true,
    val kompaktPreviewMode: KompaktPreviewMode = KompaktPreviewMode.OFF,
    val cutoutOverlayMode: CutoutOverlayMode = CutoutOverlayMode.OFF,
    val muditaKompaktMode: Boolean = false,
    val muditaDisplayMode: MuditaDisplayMode = MuditaDisplayMode.DEFAULT,
    val readerMuditaDisplayModes: Map<HomeTabKey, MuditaDisplayMode> =
        HomeTabKey.entries.associateWith { MuditaDisplayMode.READER_DEFAULT },
    val activeReaderMuditaDisplayMode: MuditaDisplayMode = MuditaDisplayMode.READER_DEFAULT,
    val activeConfigBucket: DisplayConfigBucket = DisplayConfigBucket.COMPACT_PORTRAIT,
    val formatting: ReaderFormatting = ReaderFormatting(),
    val hasActiveBookStyleOverride: Boolean = false,
    val footerMetricMode: ReaderFooterMetricMode = ReaderFooterMetricMode.PAGES_LEFT_IN_BOOK,
    val compactBookFooterShowClock: Boolean = false,
    val readerPaginationEnabled: Boolean = false,
    val readingCharsPerMinuteByTab: Map<HomeTabKey, Float> =
        HomeTabKey.entries.associateWith { ReadingPaceTracker.DEFAULT_CHARS_PER_MINUTE },
    val readingCharsPerMinute: Float = ReadingPaceTracker.DEFAULT_CHARS_PER_MINUTE,
    val storageStats: StorageStats = StorageStats(0, 0, 0L, 0L, 0L),
    val activeDoc: ReaderDocumentEntity? = null,
    val isDownloadingDocument: Boolean = false,
    val isDownloadingImages: Boolean = false,
    val isNetworkOnline: Boolean = false,
    val isUnmeteredWifi: Boolean = false,
    val isLoadingDocument: Boolean = false,
    val documentLoadError: String? = null,
    val parsedDocument: ParsedDocument? = null,
    val paginatedDocument: PaginatedDocument? = null,
    val currentReaderPage: Int = 0,
    val anchoredProgress: Float = 0f,
    val showOverlay: Boolean = false,
    val showFormattingSheet: Boolean = false,
    val confirmAction: ConfirmAction = ConfirmAction.NONE,
    val selectedLinkUrl: String? = null,
    val shareSheetState: ReaderShareSheetState? = null,
    val pendingExternalShare: PendingExternalShareEvent? = null,
    val activeFootnoteId: String? = null,
    val activeFootnotePage: Int = 0,
    val activeFootnoteTotalPages: Int = 1,
    val activeTableBlockIndex: Int? = null,
    val activeTableColPage: Int = 0,
    val activeTableTotalColPages: Int = 1,
    val activeTableRowPage: Int = 0,
    val activeTableTotalRowPages: Int = 1,
    val activeTablePinFirstColumn: Boolean = true,
    val activeTableTitle: String? = null,
    val activeImageBlockIndex: Int? = null,
    val activeImageColPage: Int = 0,
    val activeImageTotalColPages: Int = 1,
    val activeImageRowPage: Int = 0,
    val activeImageTotalRowPages: Int = 1,
    val activeImageTitle: String? = null,
    val activeImageAlt: ImageAltText? = null,
    val footnoteReturnAnchor: ReaderReturnAnchor? = null,
    val readerJumpSeq: Long = 0L,
    val tocPage: Int = 0,
    val tocTotalPages: Int = 1,
    val faviconCacheVersion: Int = 0,
    val xrayState: XRayUiState = XRayUiState(),
    val wordLookupSheet: WordLookupSheetState? = null,
    val remoteProgressSyncSheet: RemoteProgressSyncSheetState? = null,
) {
    val activeFootnote: FootnoteDefinition?
        get() = activeFootnoteId?.let { parsedDocument?.footnotes?.get(it) }

    val readerImageLoadContext: ReaderImageLoadContext
        get() = ReaderImageLoadContext(
            isDownloadingImages = isDownloadingImages,
            isOnline = isNetworkOnline,
            isWifiOnlyBlocked = isNetworkOnline && wifiOnlyDownloads && !isUnmeteredWifi,
            isLocalBook = activeDoc?.isBook == true,
        )

    val hasAnyConfiguredTab: Boolean
        get() = accountSnapshot.tabBindings.values.any { it != null }

    fun isTabConfigured(tab: TabSlot): Boolean =
        accountSnapshot.tabBindings[tab] != null

    fun boundAccountFor(tab: TabSlot): AccountRecord? {
        val accountId = accountSnapshot.tabBindings[tab] ?: return null
        return accountSnapshot.accounts.firstOrNull { it.id == accountId }
    }

    fun capabilitiesFor(tab: TabSlot): BackendCapabilities = when (tab) {
        TabSlot.FEED -> feedCapabilities
        TabSlot.LATER -> laterCapabilities
        TabSlot.BOOKS -> booksCapabilities
    }

    val effectiveFeedDestination: FeedDestination
        get() = if (feedCapabilities.supportsFeedDirectory) feedDestination else FeedDestination.All

    val isShowingFeedDirectory: Boolean
        get() = selectedTab == HomeTab.FEED &&
            feedCapabilities.supportsFeedDirectory &&
            feedDestination is FeedDestination.Directory

    val isInsidePushedFeedList: Boolean
        get() = selectedTab == HomeTab.FEED &&
            feedCapabilities.supportsFeedDirectory &&
            feedDestination !is FeedDestination.Directory

    val activeFeedDestinationTitle: String
        get() = FeedDirectoryOrganizer.resolveDestinationTitle(
            destination = effectiveFeedDestination,
            folders = feedFolders,
            subscriptions = feedSubscriptions,
        )

    val isEffectiveReaderPaginated: Boolean
        get() = !nonEInkMode || readerPaginationEnabled

    val isEffectiveDualPane: Boolean
        get() = isEffectiveReaderPaginated && activeConfigBucket.supportsDualPane && formatting.dualPane

    val isPaginatedScreen: Boolean
        get() = when (route) {
            AppRoute.Home -> !nonEInkMode && isTabConfigured(selectedTab.toTabSlot())
            is AppRoute.Reader -> isEffectiveReaderPaginated
            is AppRoute.Toc -> !nonEInkMode
            is AppRoute.XRay -> !nonEInkMode
            else -> false
        }

    val isImmersiveReader: Boolean
        get() = route is AppRoute.Reader || (nonEInkMode && (route is AppRoute.Toc || route is AppRoute.XRay))

    val isStatusBarVisible: Boolean
        get() = (route !is AppRoute.Reader && !(nonEInkMode && (route is AppRoute.Toc || route is AppRoute.XRay))) || showOverlay

    val appearanceState: EInkAppearanceState
        get() = EInkAppearanceState(
            nightModeSetting = nightModeSetting,
            darkAppIcon = darkAppIcon,
            launcherIconStyle = launcherIconStyle,
            nonEInkMode = nonEInkMode,
            lightColorTheme = lightColorTheme,
            darkColorTheme = darkColorTheme,
            uiFontSelection = uiFontSelection,
            uiFontScalePercent = uiFontScalePercent,
            wifiOnlyDownloads = wifiOnlyDownloads,
            kompaktPreviewMode = kompaktPreviewMode,
            muditaDisplayMode = muditaDisplayMode,
            muditaKompaktMode = muditaKompaktMode,
        )

    fun readingCharsPerMinuteFor(itemType: HomeTabKey): Float =
        readingCharsPerMinuteByTab[itemType.readingPaceBucket()]
            ?: ReadingPaceTracker.DEFAULT_CHARS_PER_MINUTE

    fun clearFeedAutoFullTextFlags(): ReaderUiState = copy(
        canToggleFeedAutoFullText = false,
        isActiveFeedAutoFullText = false,
        isUpdatingFeedAutoFullText = false,
    )

    internal fun clearReaderOverlays(
        showOverlay: Boolean = false,
        showFormattingSheet: Boolean = false,
        confirmAction: ConfirmAction = ConfirmAction.NONE,
        clearSelectedLink: Boolean = true,
        clearShareSheet: Boolean = true,
        clearTableViewer: Boolean = true,
        clearImageViewer: Boolean = true,
        clearFootnoteReturnAnchor: Boolean = false,
        clearWordLookup: Boolean = true,
        clearRemoteProgressSync: Boolean = true,
    ): ReaderUiState = copy(
        showOverlay = showOverlay,
        showFormattingSheet = showFormattingSheet,
        confirmAction = confirmAction,
        selectedLinkUrl = if (clearSelectedLink) null else selectedLinkUrl,
        shareSheetState = if (clearShareSheet) null else shareSheetState,
        pendingExternalShare = if (clearShareSheet) null else pendingExternalShare,
        activeFootnoteId = null,
        activeFootnotePage = 0,
        activeFootnoteTotalPages = 1,
        activeTableBlockIndex = if (clearTableViewer) null else activeTableBlockIndex,
        activeTableColPage = if (clearTableViewer) 0 else activeTableColPage,
        activeTableTotalColPages = if (clearTableViewer) 1 else activeTableTotalColPages,
        activeTableRowPage = if (clearTableViewer) 0 else activeTableRowPage,
        activeTableTotalRowPages = if (clearTableViewer) 1 else activeTableTotalRowPages,
        activeTableTitle = if (clearTableViewer) null else activeTableTitle,
        activeImageBlockIndex = if (clearImageViewer) null else activeImageBlockIndex,
        activeImageColPage = if (clearImageViewer) 0 else activeImageColPage,
        activeImageTotalColPages = if (clearImageViewer) 1 else activeImageTotalColPages,
        activeImageRowPage = if (clearImageViewer) 0 else activeImageRowPage,
        activeImageTotalRowPages = if (clearImageViewer) 1 else activeImageTotalRowPages,
        activeImageTitle = if (clearImageViewer) null else activeImageTitle,
        activeImageAlt = null,
        wordLookupSheet = if (clearWordLookup) null else wordLookupSheet,
        remoteProgressSyncSheet = if (clearRemoteProgressSync) null else remoteProgressSyncSheet,
        footnoteReturnAnchor = if (clearFootnoteReturnAnchor) null else footnoteReturnAnchor,
    )
}

internal sealed interface FeedToLaterPlan {
    data object UnconfiguredLater : FeedToLaterPlan
    data class SameAccountInPlace(val laterAccount: AccountRecord) : FeedToLaterPlan
    data class UnsupportedSaveUrl(val providerDisplayName: String) : FeedToLaterPlan
    data object MissingSourceUrl : FeedToLaterPlan
    data class SaveExternalUrl(val targetUrl: String) : FeedToLaterPlan
}

internal fun resolveFeedToLaterPlan(
    doc: ReaderDocumentEntity,
    accountStore: AccountStore,
    backendRegistry: BackendRegistry,
): FeedToLaterPlan {
    val laterAccountId = accountStore.bindingFor(TabSlot.LATER)
    val laterAccount = laterAccountId?.let(accountStore::accountFor)
        ?: return FeedToLaterPlan.UnconfiguredLater
    val laterCaps = backendRegistry.capabilitiesFor(laterAccount, TabSlot.LATER)
    if (doc.accountId == laterAccount.id.value && laterCaps.canMoveFromFeedInPlace) {
        return FeedToLaterPlan.SameAccountInPlace(laterAccount)
    }
    if (!laterCaps.supportsSaveUrl) {
        return FeedToLaterPlan.UnsupportedSaveUrl(laterAccount.provider.displayName)
    }
    val targetUrl = resolveExternalHttpUrl(doc.sourceUrl)
        ?: return FeedToLaterPlan.MissingSourceUrl
    return FeedToLaterPlan.SaveExternalUrl(targetUrl)
}

internal data class FeedPartitionSnapshot(
    val feedDocs: List<ReaderDocumentEntity>,
    val sessionSeenIds: Set<String>,
    val pendingUnseenIds: Set<String> = emptySet(),
)

internal data class LibrarySnapshot(
    val feedPartition: FeedPartitionSnapshot,
    val later: List<ReaderDocumentEntity>,
    val archive: List<ReaderDocumentEntity>,
    val books: List<ReaderDocumentEntity>,
    val downloads: Set<String>,
    val syncing: Boolean,
)

internal fun ReaderDocumentEntity.footerItemType(): HomeTabKey = when {
    isBook -> HomeTabKey.BOOKS
    isFeed -> HomeTabKey.FEED
    else -> HomeTabKey.LATER
}

internal fun ReaderDocumentEntity.updatesReadingPace(): Boolean =
    footerItemType() != HomeTabKey.FEED
