package com.epod.reader.ui

import android.graphics.Bitmap
import android.net.Uri
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import com.epod.eink.preview.KompaktPreviewMode
import com.epod.eink.system.CutoutOverlayMode
import com.epod.eink.system.LauncherIconStyle
import com.epod.eink.ui.font.CustomFontStore
import com.epod.eink.ui.font.EInkFontCatalog
import com.epod.eink.ui.font.EInkFontFamily
import com.epod.eink.ui.font.EInkFontSelection
import com.epod.eink.ui.theme.DarkColorTheme
import com.epod.eink.ui.theme.LightColorTheme
import com.epod.eink.ui.theme.NightModeSetting
import com.epod.reader.AppContainer
import com.epod.reader.backends.api.AuthSubmission
import com.epod.reader.backends.api.AuthVerificationResult
import com.epod.reader.backends.api.BackendRegistry
import com.epod.reader.backends.api.capabilitiesFor
import com.epod.reader.backends.auth.AccountStore
import com.epod.reader.backends.auth.AccountStoreSnapshot
import com.epod.reader.backends.common.resolveExternalHttpUrl
import com.epod.reader.backends.common.sanitizeReadwiseToken
import com.epod.reader.backends.common.sha256Hex
import com.epod.reader.backends.model.AccountId
import com.epod.reader.backends.model.AccountRecord
import com.epod.reader.backends.model.AuthCredentials
import com.epod.reader.backends.model.BackendCapabilities
import com.epod.reader.backends.model.BackendException
import com.epod.reader.backends.model.GReaderPreset
import com.epod.reader.backends.model.ProviderType
import com.epod.reader.backends.model.TabSlot
import com.epod.reader.data.AppPreferences
import com.epod.reader.data.BookLibraryItem
import com.epod.reader.data.BookLibraryOrganizer
import com.epod.reader.data.BookShelfFilter
import com.epod.reader.data.BookSortOption
import com.epod.reader.data.BookStatus
import com.epod.reader.data.BookViewMode
import com.epod.reader.data.ContentDownloadManager
import com.epod.reader.data.DocumentLocations
import com.epod.reader.data.HomeTabKey
import com.epod.reader.data.MonochromeArtworkRepository
import com.epod.reader.data.OutboxDao
import com.epod.reader.data.ReaderDocumentDao
import com.epod.reader.data.ReaderDocumentEntity
import com.epod.reader.data.ReadingPaceTracker
import com.epod.reader.data.ReadingSessionTracker
import com.epod.reader.data.StorageStats
import com.epod.reader.data.SyncCoordinator
import com.epod.reader.data.SyncProgress
import com.epod.reader.data.TabSyncStatus
import com.epod.reader.engine.DisplayConfigBucket
import com.epod.reader.engine.DisplayCutoutInsets
import com.epod.reader.engine.PageLayoutEngine
import com.epod.reader.engine.PaginatedDocument
import com.epod.reader.engine.ParsedDocument
import com.epod.reader.engine.ReaderFontFamily
import com.epod.reader.engine.ReaderFooterMetricMode
import com.epod.reader.engine.ReaderFormatting
import com.epod.reader.engine.TocEntry
import java.io.File
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

sealed interface AppRoute {
    data object Home : AppRoute
    data class Reader(val docId: String) : AppRoute
    data class Toc(val docId: String) : AppRoute
    data object Settings : AppRoute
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

data class ReadwiseTokenMismatchPrompt(
    val existingAccountId: AccountId,
    val existingDisplayLabel: String,
    val verifiedAccount: AccountRecord,
)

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
    val readerToastMessage: String? = null,
    val isFetchingFullArticle: Boolean = false,
    val connectSourceState: ConnectSourceUiState? = null,
    val selectedTab: HomeTab = HomeTab.FEED,
    val feedFilter: FeedFilter = FeedFilter.UNSEEN,
    val articleFilter: ArticleFilter = ArticleFilter.LATER,
    val feedUnseenPage: Int = 0,
    val feedSeenPage: Int = 0,
    val feedUnseenScrollResetGeneration: Int = 0,
    val articlesPerPage: Int = HomePaginationHelper.ARTICLES_PER_PAGE,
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
    val userFonts: List<EInkFontFamily> = emptyList(),
    val customFontGeneration: Long = 0L,
    val customFontFolderName: String? = null,
    val isScanningCustomFonts: Boolean = false,
    val activeReadingTabKey: HomeTabKey = HomeTabKey.FEED,
    val activeReadingFontSelection: EInkFontSelection = EInkFontSelection(EInkFontCatalog.DEFAULT_READING_FONT_ID),
    val isScreenInteractive: Boolean = true,
    val kompaktPreviewMode: KompaktPreviewMode = KompaktPreviewMode.OFF,
    val cutoutOverlayMode: CutoutOverlayMode = CutoutOverlayMode.OFF,
    val activeConfigBucket: DisplayConfigBucket = DisplayConfigBucket.COMPACT_PORTRAIT,
    val formatting: ReaderFormatting = ReaderFormatting(),
    val footerMetricMode: ReaderFooterMetricMode = ReaderFooterMetricMode.PAGES_LEFT_IN_BOOK,
    val readerPaginationEnabled: Boolean = false,
    val readingCharsPerMinuteByTab: Map<HomeTabKey, Float> =
        HomeTabKey.entries.associateWith { ReadingPaceTracker.DEFAULT_CHARS_PER_MINUTE },
    val readingCharsPerMinute: Float = ReadingPaceTracker.DEFAULT_CHARS_PER_MINUTE,
    val storageStats: StorageStats = StorageStats(0, 0, 0L, 0L, 0L),
    val activeDoc: ReaderDocumentEntity? = null,
    val isDownloadingDocument: Boolean = false,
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
    val tocPage: Int = 0,
    val tocTotalPages: Int = 1,
) {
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

    val isEffectiveReaderPaginated: Boolean
        get() = !nonEInkMode || readerPaginationEnabled

    val isEffectiveDualPane: Boolean
        get() = isEffectiveReaderPaginated && activeConfigBucket.supportsDualPane && formatting.dualPane

    val isPaginatedScreen: Boolean
        get() = when (route) {
            AppRoute.Home -> !nonEInkMode && isTabConfigured(selectedTab.toTabSlot())
            is AppRoute.Reader -> isEffectiveReaderPaginated
            is AppRoute.Toc -> true
            else -> false
        }

    val isImmersiveReader: Boolean
        get() = route is AppRoute.Reader

    val isStatusBarVisible: Boolean
        get() = route !is AppRoute.Reader || showOverlay

    fun readingCharsPerMinuteFor(itemType: HomeTabKey): Float =
        readingCharsPerMinuteByTab[itemType.readingPaceBucket()]
            ?: ReadingPaceTracker.DEFAULT_CHARS_PER_MINUTE
}

class ReaderViewModel(
    private val accountStore: AccountStore,
    private val backendRegistry: BackendRegistry,
    private val outboxDao: OutboxDao,
    private val preferences: AppPreferences,
    private val documentDao: ReaderDocumentDao,
    private val syncCoordinator: SyncCoordinator,
    private val downloadManager: ContentDownloadManager,
    private val artworkRepository: MonochromeArtworkRepository,
    private val sessionTracker: ReadingSessionTracker,
    private val pageLayoutEngine: PageLayoutEngine,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val defaultDispatcher: CoroutineDispatcher = Dispatchers.Default,
    private val nowMs: () -> Long = System::currentTimeMillis,
    private val appScope: CoroutineScope? = null,
    private val readingPaceTracker: ReadingPaceTracker = ReadingPaceTracker(nowMs = nowMs),
    private val progressPersistDebounceMs: Long = PROGRESS_PERSIST_DEBOUNCE_MS,
    private val customFontStore: CustomFontStore? = null,
    private val isCoreReadyFlow: StateFlow<Boolean> = MutableStateFlow(true),
) : ViewModel() {

    private val feedSeenController = FeedSeenController(
        scope = viewModelScope,
        syncCoordinator = syncCoordinator,
        flushDebounceMs = FEED_SEEN_FLUSH_DEBOUNCE_MS,
    )
    private val favoriteMutationQueue = FavoriteMutationQueue(
        scope = viewModelScope,
        syncCoordinator = syncCoordinator,
        documentDao = documentDao,
        ioDispatcher = ioDispatcher,
    )
    private val sessionController = ReaderSessionController(
        scope = viewModelScope,
        appScope = appScope,
        preferences = preferences,
        syncCoordinator = syncCoordinator,
        sessionTracker = sessionTracker,
        readingPaceTracker = readingPaceTracker,
        supportsReadingSessions = {
            val booksAccount = accountStore.bindingFor(TabSlot.BOOKS)?.let(accountStore::accountFor)
            backendRegistry.capabilitiesFor(booksAccount, TabSlot.BOOKS).supportsReadingSessions
        },
        progressPersistDebounceMs = progressPersistDebounceMs,
    )
    private val appearanceCoordinator = ReaderAppearanceCoordinator(
        preferences = preferences,
        customFontStore = customFontStore,
    )

    private val initialSnapshot = accountStore.stateFlow.value
    private val initialTab = preferences.selectedHomeTabFlow.value.toHomeTab()
    private val initialCustomFontState = appearanceCoordinator.currentCustomFontState()
    private val initialReadingTabKey = initialTab.toPreferenceKey()
    private val initialLastReadBookId = preferences.lastReadBookIdFlow.value
    private val _uiState = MutableStateFlow(
        applyAccountSnapshotToState(
            state = ReaderUiState(
                route = AppRoute.Home,
                tabStatusBySlot = syncCoordinator.tabStatusFlow.value,
                selectedTab = initialTab,
            bookShelfFilter = preferences.bookShelfFilterFlow.value,
            bookSortOption = preferences.bookSortOptionFlow.value,
            bookViewMode = preferences.bookViewModeFlow.value,
            bookPinReadingFirst = preferences.bookPinReadingFirstFlow.value,
            bookStackSeries = preferences.bookStackSeriesFlow.value,
            lastReadBookId = initialLastReadBookId,
            continueReadingBook = BookLibraryOrganizer.resolveContinueReadingBook(emptyList(), initialLastReadBookId),
            nightModeSetting = preferences.nightModeSettingFlow.value,
            darkAppIcon = preferences.darkAppIconFlow.value,
            launcherIconStyle = preferences.launcherIconStyleFlow.value,
            wifiOnlyDownloads = preferences.wifiOnlyDownloadsFlow.value,
            postSessionsToFeed = preferences.postSessionsToFeedFlow.value,
            nonEInkMode = preferences.nonEInkModeFlow.value,
            lightColorTheme = preferences.lightColorThemeFlow.value,
            darkColorTheme = preferences.darkColorThemeFlow.value,
            uiFontSelection = preferences.uiFontSelectionFlow.value,
            userFonts = initialCustomFontState.userFonts,
            customFontGeneration = initialCustomFontState.generation,
            customFontFolderName = initialCustomFontState.folderName,
            isScanningCustomFonts = initialCustomFontState.isScanning,
            activeReadingTabKey = initialReadingTabKey,
            activeReadingFontSelection = preferences.readingFontSelectionFor(initialReadingTabKey),
            kompaktPreviewMode = preferences.kompaktPreviewModeFlow.value,
            cutoutOverlayMode = preferences.cutoutOverlayModeFlow.value,
            activeConfigBucket = DisplayConfigBucket.COMPACT_PORTRAIT,
            formatting = preferences.formattingFor(
                bucket = DisplayConfigBucket.COMPACT_PORTRAIT,
                tabKey = initialReadingTabKey,
                customFontGeneration = initialCustomFontState.generation,
                userFonts = initialCustomFontState.userFonts,
            ),
            footerMetricMode = appearanceCoordinator.resolveFooterMetricMode(
                activeDoc = null,
                selectedTab = initialTab,
                modes = preferences.footerMetricModesFlow.value,
            ),
            readerPaginationEnabled = appearanceCoordinator.resolveReaderPaginationEnabled(
                activeDoc = null,
                selectedTab = initialTab,
                modes = preferences.readerPaginationEnabledFlow.value,
            ),
            readingCharsPerMinuteByTab = preferences.readingCharsPerMinuteByTabFlow.value,
            readingCharsPerMinute = appearanceCoordinator.resolveReadingCharsPerMinute(
                activeDoc = null,
                selectedTab = initialTab,
                rates = preferences.readingCharsPerMinuteByTabFlow.value,
            ),
            ),
            snapshot = initialSnapshot,
        ),
    )
    val uiState: StateFlow<ReaderUiState> = _uiState.asStateFlow()
    val syncProgressFlow: StateFlow<SyncProgress> = syncCoordinator.syncProgressFlow

    @Volatile
    private var deferredLibrarySnapshot: LibrarySnapshot? = null
    private val homeScrollPositions = mutableMapOf<HomeSlice, HomeScrollPosition>()
    private val homeScrollGenerations = mutableMapOf<HomeSlice, Int>()
    private var loadDocumentJob: Job? = null
    private var reloadImagesJob: Job? = null
    private var paginateJob: Job? = null
    private var fetchFullArticleJob: Job? = null
    private var readerToastJob: Job? = null
    private var archiveLoadMoreJob: Deferred<Int>? = null
    private var feedLoadMoreJob: Deferred<Int>? = null
    private var lastForegroundSyncAttemptMs: Long = 0L
    private var lastViewportSpec: ViewportSpec? = null
    private var lastPaginationRequestKey: PaginationRequestKey? = null
    private var anchoredCharOffset: Int? = null
    private var autoPromotedDocId: String? = null

    private data class ViewportSpec(
        val widthPx: Int,
        val heightPx: Int,
        val density: Float,
        val scaledDensity: Float,
        val footerReservePx: Int,
        val cutoutInsets: DisplayCutoutInsets = DisplayCutoutInsets.ZERO,
    )

    private class PaginationRequestKey(
        val parsedDocument: ParsedDocument,
        val viewportSpec: ViewportSpec,
        val formatting: ReaderFormatting,
        val effectiveDualPane: Boolean,
    ) {
        override fun equals(other: Any?): Boolean {
            if (this === other) return true
            if (other !is PaginationRequestKey) return false
            return parsedDocument === other.parsedDocument &&
                viewportSpec == other.viewportSpec &&
                formatting == other.formatting &&
                effectiveDualPane == other.effectiveDualPane
        }

        override fun hashCode(): Int {
            var result = System.identityHashCode(parsedDocument)
            result = 31 * result + viewportSpec.hashCode()
            result = 31 * result + formatting.hashCode()
            result = 31 * result + effectiveDualPane.hashCode()
            return result
        }
    }

    init {
        observeAccountAndTabState()
        observeDocumentsAndSync()
        observePreferences()
        viewModelScope.launch {
            isCoreReadyFlow.first { it }
            sessionController.recoverStartupSessionIfLoggedIn(
                accountStore.bindingFor(TabSlot.BOOKS) != null,
            )
        }
    }

    private fun observeAccountAndTabState() {
        viewModelScope.launch {
            accountStore.stateFlow.collect { snapshot ->
                _uiState.update { cur ->
                    applyAccountSnapshotToState(cur, snapshot)
                }
            }
        }
        viewModelScope.launch {
            syncCoordinator.tabStatusFlow.collect { tabStatus ->
                _uiState.update { cur ->
                    cur.copy(tabStatusBySlot = tabStatus)
                }
            }
        }
        viewModelScope.launch {
            outboxDao.countByTab().collect { rows ->
                val mapped = buildMap {
                    for (row in rows) {
                        val slot = TabSlot.entries.firstOrNull { it.name == row.tabSlot } ?: continue
                        put(slot, row.count)
                    }
                }
                _uiState.update { cur ->
                    cur.copy(pendingOutboxCountByTab = mapped)
                }
            }
        }
    }

    private fun applyAccountSnapshotToState(
        state: ReaderUiState,
        snapshot: AccountStoreSnapshot,
    ): ReaderUiState {
        val accountsById = snapshot.accounts.associateBy { it.id }
        val feedCaps = backendRegistry.capabilitiesFor(
            account = snapshot.tabBindings[TabSlot.FEED]?.let(accountsById::get),
            tab = TabSlot.FEED,
        )
        val laterCaps = backendRegistry.capabilitiesFor(
            account = snapshot.tabBindings[TabSlot.LATER]?.let(accountsById::get),
            tab = TabSlot.LATER,
        )
        val booksCaps = backendRegistry.capabilitiesFor(
            account = snapshot.tabBindings[TabSlot.BOOKS]?.let(accountsById::get),
            tab = TabSlot.BOOKS,
        )
        val label = if (snapshot.accounts.isEmpty()) {
            "Accounts"
        } else {
            "Accounts (${snapshot.accounts.size})"
        }
        return state.copy(
            accountSnapshot = snapshot,
            feedCapabilities = feedCaps,
            laterCapabilities = laterCaps,
            booksCapabilities = booksCaps,
            accountsButtonLabel = label,
        )
    }

    private fun observeDocumentsAndSync() {
        viewModelScope.launch {
            val rawFeedFlow = documentDao.observeFeedArticles().distinctUntilChanged()
            val laterFlow = documentDao.observeArticles(DocumentLocations.LATER).distinctUntilChanged()
            val archiveFlow = documentDao.observeArticles(DocumentLocations.ARCHIVE).distinctUntilChanged()
            val booksFlow = documentDao.observeBooks().distinctUntilChanged()

            val feedPartitionFlow = combine(
                rawFeedFlow,
                feedSeenController.sessionSeenIdsFlow,
            ) { feedDocs, sessionSeen ->
                val (feedUnseen, feedSeen) = HomePaginationHelper.partitionFeedArticles(
                    feedDocs = feedDocs,
                    sessionSeenIds = sessionSeen,
                )
                FeedPartitionSnapshot(
                    feedDocs = feedDocs,
                    feedUnseen = feedUnseen,
                    feedSeen = feedSeen,
                    sessionSeenIds = sessionSeen,
                )
            }
                .flowOn(defaultDispatcher)
                .distinctUntilChanged()

            val statusFlow = combine(
                downloadManager.activeDownloadsFlow,
                syncCoordinator.isSyncingFlow,
                syncCoordinator.syncProgressFlow.map { it.active }.distinctUntilChanged(),
            ) { downloads, syncing, progressActive ->
                downloads to (syncing || progressActive)
            }
            combine(
                feedPartitionFlow,
                laterFlow,
                archiveFlow,
                booksFlow,
                statusFlow,
            ) { feedPartition, later, archive, books, (downloads, syncing) ->
                LibrarySnapshot(
                    feedPartition = feedPartition,
                    later = later,
                    archive = archive,
                    books = books,
                    downloads = downloads,
                    syncing = syncing,
                )
            }.collect { snap ->
                _uiState.update { cur ->
                    val resolvedFeed = feedSeenController.resolveFeedSlices(
                        feedDocs = snap.feedPartition.feedDocs,
                        rawUnseen = snap.feedPartition.feedUnseen,
                        rawSeen = snap.feedPartition.feedSeen,
                        sessionSeen = snap.feedPartition.sessionSeenIds,
                    )

                    val rawCandidateActiveDoc = cur.activeDoc?.let { active ->
                        snap.later.firstOrNull { it.id == active.id }
                            ?: snap.feedPartition.feedDocs.firstOrNull { it.id == active.id }
                            ?: snap.archive.firstOrNull { it.id == active.id }
                            ?: snap.books.firstOrNull { it.id == active.id }
                            ?: active
                    }
                    val candidateActiveDoc = rawCandidateActiveDoc?.let {
                        mergeLoadedActiveDoc(cur.activeDoc, it)
                    }
                    val updatedActiveDoc = if (
                        cur.route.isDocumentSessionRoute() &&
                        cur.activeDoc != null &&
                        candidateActiveDoc != null &&
                        isOnlyProgressTimestampChange(cur.activeDoc, candidateActiveDoc)
                    ) {
                        cur.activeDoc
                    } else {
                        candidateActiveDoc
                    }

                    if (cur.route.isDocumentSessionRoute() &&
                        isOnlyShelfProgressTimestampUpdate(
                            cur = cur,
                            resolvedFeed = resolvedFeed,
                            snap = snap,
                        )
                    ) {
                        deferredLibrarySnapshot = snap
                        if (updatedActiveDoc == cur.activeDoc &&
                            snap.downloads == cur.activeDownloads &&
                            snap.syncing == cur.isSyncing &&
                            resolvedFeed.effectiveSessionSeen == cur.sessionSeenIds
                        ) {
                            return@update cur
                        }
                        return@update cur.copy(
                            sessionSeenIds = resolvedFeed.effectiveSessionSeen,
                            activeDownloads = snap.downloads,
                            isSyncing = snap.syncing,
                            activeDoc = updatedActiveDoc,
                        ).withResolvedReaderModes()
                    }

                    deferredLibrarySnapshot = null
                    applyLibrarySnapshot(cur, snap, resolvedFeed, updatedActiveDoc)
                }
            }
        }
        viewModelScope.launch {
            syncCoordinator.lastSyncErrorFlow.collect { err ->
                _uiState.update { it.copy(syncError = err) }
            }
        }
    }

    private fun applyLibrarySnapshot(
        cur: ReaderUiState,
        snap: LibrarySnapshot,
        resolvedFeed: ResolvedFeedSlices = feedSeenController.resolveFeedSlices(
            feedDocs = snap.feedPartition.feedDocs,
            rawUnseen = snap.feedPartition.feedUnseen,
            rawSeen = snap.feedPartition.feedSeen,
            sessionSeen = snap.feedPartition.sessionSeenIds,
        ),
        updatedActiveDoc: ReaderDocumentEntity? = cur.activeDoc,
    ): ReaderUiState {
        val withOrganized = cur.copy(
            feedUnseenArticles = resolvedFeed.feedUnseen,
            feedSeenArticles = resolvedFeed.feedSeen,
            sessionSeenIds = resolvedFeed.effectiveSessionSeen,
            laterArticles = snap.later,
            archiveArticles = snap.archive,
            books = snap.books,
            activeDownloads = snap.downloads,
            isSyncing = snap.syncing,
            activeDoc = updatedActiveDoc,
        ).withOrganizedBooks(snap.books).withResolvedReaderModes()
        return HomePaginationHelper.clampAllPages(
            state = withOrganized,
            feedUnseenCount = resolvedFeed.feedUnseen.size,
            feedSeenCount = resolvedFeed.feedSeen.size,
            laterCount = snap.later.size,
            archiveCount = snap.archive.size,
            booksCount = withOrganized.organizedBooks.size,
        )
    }

    private fun isOnlyShelfProgressTimestampUpdate(
        cur: ReaderUiState,
        resolvedFeed: ResolvedFeedSlices,
        snap: LibrarySnapshot,
    ): Boolean =
        areListsSameExceptProgressAndTimestamps(cur.feedUnseenArticles, resolvedFeed.feedUnseen) &&
            areListsSameExceptProgressAndTimestamps(cur.feedSeenArticles, resolvedFeed.feedSeen) &&
            areListsSameExceptProgressAndTimestamps(cur.laterArticles, snap.later) &&
            areListsSameExceptProgressAndTimestamps(cur.archiveArticles, snap.archive) &&
            areListsSameExceptProgressAndTimestamps(cur.books, snap.books)

    private fun areListsSameExceptProgressAndTimestamps(
        prev: List<ReaderDocumentEntity>,
        next: List<ReaderDocumentEntity>,
    ): Boolean {
        if (prev === next) return true
        if (prev.size != next.size) return false
        if (prev.isEmpty()) return true
        var fastOrderMatch = true
        for (i in prev.indices) {
            val a = prev[i]
            val b = next[i]
            if (a.id != b.id) {
                fastOrderMatch = false
                break
            }
            if (!isOnlyProgressTimestampChange(a, b)) return false
        }
        if (fastOrderMatch) return true
        val prevById = HashMap<String, ReaderDocumentEntity>(prev.size * 2)
        for (doc in prev) {
            prevById[doc.id] = doc
        }
        if (prevById.size != next.size) return false
        for (docB in next) {
            val docA = prevById[docB.id] ?: return false
            if (!isOnlyProgressTimestampChange(docA, docB)) return false
        }
        return true
    }

    private fun observePreferences() {
        appearanceCoordinator.observePreferences(
            scope = viewModelScope,
            updateState = _uiState::update,
            onFormattingChanged = ::repaginateLastViewportIfOpen,
        )
        viewModelScope.launch {
            combine(
                preferences.bookShelfFilterFlow,
                preferences.bookSortOptionFlow,
                preferences.bookViewModeFlow,
                preferences.bookPinReadingFirstFlow,
                preferences.bookStackSeriesFlow,
            ) { shelf, sortOption, viewMode, pinReadingFirst, stackSeries ->
                BookPrefsSnapshot(shelf, sortOption, viewMode, pinReadingFirst, stackSeries)
            }.collect { bookPrefs ->
                val curSnapshot = _uiState.value
                val seriesGen = if (!bookPrefs.stackSeries) {
                    resetSeriesScrollIfOpen(curSnapshot.openedSeriesKey, curSnapshot.seriesBooksScrollResetGeneration)
                } else {
                    curSnapshot.seriesBooksScrollResetGeneration
                }
                _uiState.update { cur ->
                    if (cur.bookShelfFilter == bookPrefs.shelf &&
                        cur.bookSortOption == bookPrefs.sortOption &&
                        cur.bookViewMode == bookPrefs.viewMode &&
                        cur.bookPinReadingFirst == bookPrefs.pinReadingFirst &&
                        cur.bookStackSeries == bookPrefs.stackSeries
                    ) {
                        cur
                    } else {
                        cur.copy(
                            bookShelfFilter = bookPrefs.shelf,
                            bookSortOption = bookPrefs.sortOption,
                            bookViewMode = bookPrefs.viewMode,
                            bookPinReadingFirst = bookPrefs.pinReadingFirst,
                            bookStackSeries = bookPrefs.stackSeries,
                            openedSeriesKey = if (!bookPrefs.stackSeries) null else cur.openedSeriesKey,
                            seriesBooksScrollResetGeneration = if (!bookPrefs.stackSeries) {
                                seriesGen
                            } else {
                                cur.seriesBooksScrollResetGeneration
                            },
                        ).withOrganizedBooks()
                    }
                }
            }
        }
        viewModelScope.launch {
            preferences.lastReadBookIdFlow.collect { lastReadId ->
                _uiState.update { cur ->
                    if (cur.lastReadBookId == lastReadId) {
                        cur
                    } else {
                        cur.copy(lastReadBookId = lastReadId).withOrganizedBooks()
                    }
                }
            }
        }
    }

    private data class BookPrefsSnapshot(
        val shelf: BookShelfFilter,
        val sortOption: BookSortOption,
        val viewMode: BookViewMode,
        val pinReadingFirst: Boolean,
        val stackSeries: Boolean,
    )

    fun cycleFooterMetricMode() {
        appearanceCoordinator.cycleFooterMetricMode(_uiState.value)
        _uiState.update { it.withResolvedReaderModes() }
    }

    fun setReaderPaginationEnabled(enabled: Boolean) {
        appearanceCoordinator.setReaderPaginationEnabled(_uiState.value, enabled)
        _uiState.update { it.withResolvedReaderModes() }
        repaginateLastViewportIfOpen()
    }

    fun openAccounts() {
        _uiState.update {
            it.copy(
                route = AppRoute.Accounts,
                connectSourceState = null,
            )
        }
    }

    fun openConnectSource(
        provider: ProviderType,
        targetTab: TabSlot? = null,
        reauthAccountId: AccountId? = null,
        returnToAccounts: Boolean = false,
    ) {
        val existing = reauthAccountId?.let(accountStore::accountFor)
        val resolvedProvider = existing?.provider ?: provider
        val existingBasic = existing?.credentials as? AuthCredentials.FeedbinBasic
        val existingGReader = existing?.credentials as? AuthCredentials.GReaderAuth
        val defaultPreset = existingGReader?.preset ?: GReaderPreset.FRESHRSS
        val initialConnectState = ConnectSourceUiState(
            provider = resolvedProvider,
            targetTab = targetTab,
            reauthAccountId = existing?.id ?: reauthAccountId,
            returnToAccounts = returnToAccounts,
            isIdentityLocked = existing != null,
            token = "",
            email = existingBasic?.email.orEmpty(),
            username = existingGReader?.username.orEmpty(),
            password = "",
            gReaderPreset = defaultPreset,
            serverUrl = existingGReader?.serverBaseUrl ?: defaultPreset.defaultBaseUrl.orEmpty(),
        )
        _uiState.update {
            it.copy(
                route = AppRoute.ConnectSource(
                    provider = resolvedProvider,
                    targetTab = targetTab,
                    reauthAccountId = existing?.id ?: reauthAccountId,
                    returnToAccounts = returnToAccounts,
                ),
                connectSourceState = initialConnectState,
            )
        }
    }

    fun clearConnectSourceError() {
        val cur = _uiState.value.connectSourceState ?: return
        if (cur.errorMessage != null || cur.readwiseMismatchPrompt != null) {
            updateConnectSourceState {
                it.copy(errorMessage = null, readwiseMismatchPrompt = null)
            }
        }
    }

    fun updateConnectSourceToken(token: String) {
        updateConnectSourceState {
            it.copy(token = token, errorMessage = null, readwiseMismatchPrompt = null)
        }
    }

    fun updateConnectSourceEmail(email: String) {
        updateConnectSourceState { cur ->
            if (cur.isIdentityLocked) cur else cur.copy(
                email = email,
                errorMessage = null,
                readwiseMismatchPrompt = null,
            )
        }
    }

    fun updateConnectSourceUsername(username: String) {
        updateConnectSourceState { cur ->
            if (cur.isIdentityLocked) cur else cur.copy(
                username = username,
                errorMessage = null,
                readwiseMismatchPrompt = null,
            )
        }
    }

    fun updateConnectSourcePassword(password: String) {
        updateConnectSourceState {
            it.copy(password = password, errorMessage = null, readwiseMismatchPrompt = null)
        }
    }

    fun selectConnectSourceGReaderPreset(preset: GReaderPreset) {
        updateConnectSourceState { cur ->
            if (cur.isIdentityLocked) {
                cur
            } else {
                val nextUrl = preset.defaultBaseUrl ?: if (cur.gReaderPreset.defaultBaseUrl != null) {
                    ""
                } else {
                    cur.serverUrl
                }
                cur.copy(
                    gReaderPreset = preset,
                    serverUrl = nextUrl,
                    errorMessage = null,
                    readwiseMismatchPrompt = null,
                )
            }
        }
    }

    fun updateConnectSourceServerUrl(serverUrl: String) {
        updateConnectSourceState { cur ->
            if (cur.isIdentityLocked) cur else cur.copy(
                serverUrl = serverUrl,
                errorMessage = null,
                readwiseMismatchPrompt = null,
            )
        }
    }

    private fun updateConnectSourceState(
        transform: (ConnectSourceUiState) -> ConnectSourceUiState,
    ) {
        _uiState.update { state ->
            val current = state.connectSourceState ?: return@update state
            state.copy(connectSourceState = transform(current))
        }
    }

    fun submitConnectSource() {
        val connectState = _uiState.value.connectSourceState ?: return
        if (connectState.isSubmitting) return

        val submission = when (connectState.provider) {
            ProviderType.READWISE -> {
                val cleaned = sanitizeReadwiseToken(connectState.token)
                if (cleaned.isBlank()) {
                    updateConnectSourceState {
                        it.copy(isSubmitting = false, errorMessage = "Enter a Readwise access token.")
                    }
                    return
                }
                AuthSubmission.Token(cleaned)
            }
            ProviderType.FEEDBIN -> {
                val email = connectState.email.trim()
                val password = connectState.password
                if (email.isBlank() || password.isEmpty()) {
                    updateConnectSourceState {
                        it.copy(isSubmitting = false, errorMessage = "Enter your Feedbin email and password.")
                    }
                    return
                }
                AuthSubmission.Basic(email = email, password = password)
            }
            ProviderType.GREADER -> {
                val serverUrl = (connectState.gReaderPreset.defaultBaseUrl ?: connectState.serverUrl).trim()
                val username = connectState.username.trim()
                val password = connectState.password
                if (serverUrl.isBlank() || username.isBlank() || password.isEmpty()) {
                    updateConnectSourceState {
                        it.copy(
                            isSubmitting = false,
                            errorMessage = "Enter server URL, username, and password.",
                        )
                    }
                    return
                }
                AuthSubmission.GReader(
                    preset = connectState.gReaderPreset,
                    serverUrl = serverUrl,
                    username = username,
                    password = password,
                )
            }
        }

        updateConnectSourceState {
            it.copy(isSubmitting = true, errorMessage = null, readwiseMismatchPrompt = null)
        }

        viewModelScope.launch {
            val providerImpl = runCatching { backendRegistry.providerFor(connectState.provider) }.getOrNull()
            if (providerImpl == null) {
                updateConnectSourceState {
                    it.copy(
                        isSubmitting = false,
                        errorMessage = "${connectState.provider.displayName} is not available yet.",
                    )
                }
                return@launch
            }
            val result = try {
                providerImpl.authenticate(submission)
            } catch (err: CancellationException) {
                throw err
            } catch (err: Throwable) {
                AuthVerificationResult.Failure(
                    message = err.message ?: "Unable to verify credentials. Check connection.",
                )
            }

            when (result) {
                is AuthVerificationResult.Failure -> {
                    updateConnectSourceState {
                        it.copy(isSubmitting = false, errorMessage = result.message)
                    }
                }
                is AuthVerificationResult.Success -> {
                    handleConnectSourceSuccess(connectState, result)
                }
            }
        }
    }

    private suspend fun handleConnectSourceSuccess(
        connectState: ConnectSourceUiState,
        result: AuthVerificationResult.Success,
    ) {
        val reauthId = connectState.reauthAccountId
        val existingForReauth = reauthId?.let(accountStore::accountFor)
        if (existingForReauth != null) {
            if (existingForReauth.provider == ProviderType.READWISE) {
                val existingHash = (existingForReauth.credentials as? AuthCredentials.ReadwiseToken)
                    ?.tokenSha256
                    .orEmpty()
                val newToken = result.credentials as? AuthCredentials.ReadwiseToken
                val newHash = newToken?.tokenSha256?.takeIf { it.isNotEmpty() }
                    ?: newToken?.token?.let(::sanitizeReadwiseToken)?.let(::sha256Hex).orEmpty()
                if (existingHash.isNotEmpty() && newHash.isNotEmpty() && existingHash != newHash) {
                    updateConnectSourceState {
                        it.copy(
                            isSubmitting = false,
                            errorMessage = null,
                            readwiseMismatchPrompt = ReadwiseTokenMismatchPrompt(
                                existingAccountId = existingForReauth.id,
                                existingDisplayLabel = existingForReauth.displayLabel,
                                verifiedAccount = AccountRecord(
                                    id = AccountId("pending"),
                                    provider = ProviderType.READWISE,
                                    displayLabel = result.displayLabel,
                                    serverHost = result.serverHost,
                                    credentials = result.credentials,
                                    needsReauth = false,
                                ),
                            ),
                        )
                    }
                    return
                }
            }
            completeAccountReauthInPlace(
                existing = existingForReauth,
                displayLabel = result.displayLabel,
                serverHost = result.serverHost,
                credentials = result.credentials,
                connectState = connectState,
            )
            return
        }

        val targetTab = connectState.targetTab
        val prevBinding = targetTab?.let(accountStore::bindingFor)
        val matchingExisting = findMatchingExistingAccount(connectState.provider, result.credentials)
        val savedAccount = if (matchingExisting != null) {
            if (targetTab != null && prevBinding != null && prevBinding != matchingExisting.id) {
                syncCoordinator.disconnectTab(targetTab)
                resetTabUiStateAfterDisconnect(targetTab)
            }
            accountStore.upsertAndBindAccount(
                account = matchingExisting.copy(
                    displayLabel = result.displayLabel,
                    serverHost = result.serverHost,
                    credentials = result.credentials,
                    needsReauth = false,
                ),
                bindToTab = targetTab,
            )
        } else {
            if (targetTab != null && prevBinding != null) {
                syncCoordinator.disconnectTab(targetTab)
                resetTabUiStateAfterDisconnect(targetTab)
            }
            val newId = AccountId("${connectState.provider.id}_${UUID.randomUUID()}")
            accountStore.upsertAndBindAccount(
                account = AccountRecord(
                    id = newId,
                    provider = connectState.provider,
                    displayLabel = result.displayLabel,
                    serverHost = result.serverHost,
                    credentials = result.credentials,
                    needsReauth = false,
                    useBareLocalIds = false,
                    createdAtMs = nowMs(),
                ),
                bindToTab = targetTab,
            )
        }

        finishConnectSourceNavigation(connectState)
        if (targetTab != null) {
            viewModelScope.launch {
                syncCoordinator.syncTab(targetTab)
            }
        }
    }

    fun confirmReadwiseRotatedTokenReauth() {
        val connectState = _uiState.value.connectSourceState ?: return
        val prompt = connectState.readwiseMismatchPrompt ?: return
        val existing = accountStore.accountFor(prompt.existingAccountId) ?: return
        updateConnectSourceState { it.copy(isSubmitting = true, errorMessage = null) }
        viewModelScope.launch {
            completeAccountReauthInPlace(
                existing = existing,
                displayLabel = prompt.verifiedAccount.displayLabel,
                serverHost = prompt.verifiedAccount.serverHost,
                credentials = prompt.verifiedAccount.credentials,
                connectState = connectState,
            )
        }
    }

    fun confirmReadwiseDifferentAccountReauth() {
        val connectState = _uiState.value.connectSourceState ?: return
        val prompt = connectState.readwiseMismatchPrompt ?: return
        updateConnectSourceState { it.copy(isSubmitting = true, errorMessage = null) }
        viewModelScope.launch {
            val targetTab = connectState.targetTab
            if (targetTab != null && accountStore.bindingFor(targetTab) != null) {
                syncCoordinator.disconnectTab(targetTab)
                resetTabUiStateAfterDisconnect(targetTab)
            }
            val newId = AccountId("${ProviderType.READWISE.id}_${UUID.randomUUID()}")
            accountStore.upsertAndBindAccount(
                account = AccountRecord(
                    id = newId,
                    provider = ProviderType.READWISE,
                    displayLabel = prompt.verifiedAccount.displayLabel,
                    serverHost = prompt.verifiedAccount.serverHost,
                    credentials = prompt.verifiedAccount.credentials,
                    needsReauth = false,
                    useBareLocalIds = false,
                    createdAtMs = nowMs(),
                ),
                bindToTab = targetTab,
            )
            finishConnectSourceNavigation(connectState)
            if (targetTab != null) {
                syncCoordinator.syncTab(targetTab)
            }
        }
    }

    private suspend fun completeAccountReauthInPlace(
        existing: AccountRecord,
        displayLabel: String,
        serverHost: String?,
        credentials: AuthCredentials,
        connectState: ConnectSourceUiState,
    ) {
        val updated = accountStore.upsertAndBindAccount(
            account = existing.copy(
                displayLabel = displayLabel,
                serverHost = serverHost,
                credentials = credentials,
                needsReauth = false,
            ),
            bindToTab = null,
        )
        val targetTab = connectState.targetTab
        if (targetTab != null && accountStore.bindingFor(targetTab) == null) {
            accountStore.bindTab(targetTab, updated.id)
        }
        finishConnectSourceNavigation(connectState)
        val boundTabs = TabSlot.entries.filter { accountStore.bindingFor(it) == updated.id }
        viewModelScope.launch {
            for (tab in boundTabs) {
                syncCoordinator.syncTab(tab)
            }
        }
    }

    private fun finishConnectSourceNavigation(connectState: ConnectSourceUiState) {
        val dest = if (connectState.returnToAccounts) AppRoute.Accounts else AppRoute.Home
        _uiState.update {
            it.copy(
                route = dest,
                connectSourceState = null,
            )
        }
    }

    private fun findMatchingExistingAccount(
        provider: ProviderType,
        credentials: AuthCredentials,
    ): AccountRecord? = accountStore.accountsForProvider(provider).firstOrNull { existing ->
        when (credentials) {
            is AuthCredentials.ReadwiseToken -> {
                val other = existing.credentials as? AuthCredentials.ReadwiseToken ?: return@firstOrNull false
                other.tokenSha256.isNotEmpty() && other.tokenSha256 == credentials.tokenSha256
            }
            is AuthCredentials.FeedbinBasic -> {
                val other = existing.credentials as? AuthCredentials.FeedbinBasic ?: return@firstOrNull false
                other.email.equals(credentials.email, ignoreCase = true)
            }
            is AuthCredentials.GReaderAuth -> {
                val other = existing.credentials as? AuthCredentials.GReaderAuth ?: return@firstOrNull false
                other.serverBaseUrl.trimEnd('/').equals(credentials.serverBaseUrl.trimEnd('/'), ignoreCase = true) &&
                    other.username == credentials.username
            }
        }
    }

    fun useAccountForTab(tab: TabSlot, accountId: AccountId) {
        viewModelScope.launch {
            val currentBound = accountStore.bindingFor(tab)
            if (currentBound != null && currentBound != accountId) {
                syncCoordinator.disconnectTab(tab)
            }
            accountStore.bindTab(tab, accountId)
            resetTabUiStateAfterDisconnect(tab)
            if (_uiState.value.route is AppRoute.ConnectSource) {
                _uiState.update { it.copy(route = AppRoute.Home, connectSourceState = null) }
            }
            syncCoordinator.syncTab(tab)
        }
    }

    fun disconnectTab(tab: TabSlot) {
        viewModelScope.launch {
            syncCoordinator.disconnectTab(tab)
            resetTabUiStateAfterDisconnect(tab)
        }
    }

    fun signOutAccount(accountId: AccountId) {
        viewModelScope.launch {
            val affectedTabs = TabSlot.entries.filter { accountStore.bindingFor(it) == accountId }
            syncCoordinator.signOutAccount(accountId)
            for (tab in affectedTabs) {
                resetTabUiStateAfterDisconnect(tab)
            }
        }
    }

    private fun resetTabUiStateAfterDisconnect(tab: TabSlot) {
        if (tab == TabSlot.FEED) {
            feedSeenController.cancelAndClearOnSignOut()
            feedLoadMoreJob?.cancel()
            feedLoadMoreJob = null
            homeScrollPositions.remove(HomeSlice.FEED_UNSEEN)
            homeScrollPositions.remove(HomeSlice.FEED_SEEN)
            homeScrollGenerations[HomeSlice.FEED_UNSEEN] =
                (homeScrollGenerations[HomeSlice.FEED_UNSEEN] ?: 0) + 1
            homeScrollGenerations[HomeSlice.FEED_SEEN] =
                (homeScrollGenerations[HomeSlice.FEED_SEEN] ?: 0) + 1
        } else if (tab == TabSlot.LATER) {
            archiveLoadMoreJob?.cancel()
            archiveLoadMoreJob = null
            homeScrollPositions.remove(HomeSlice.LATER)
            homeScrollPositions.remove(HomeSlice.ARCHIVE)
            homeScrollGenerations[HomeSlice.LATER] =
                (homeScrollGenerations[HomeSlice.LATER] ?: 0) + 1
            homeScrollGenerations[HomeSlice.ARCHIVE] =
                (homeScrollGenerations[HomeSlice.ARCHIVE] ?: 0) + 1
        } else {
            homeScrollPositions.remove(HomeSlice.BOOKS)
            homeScrollPositions.remove(HomeSlice.BOOKS_SERIES)
            homeScrollGenerations[HomeSlice.BOOKS] =
                (homeScrollGenerations[HomeSlice.BOOKS] ?: 0) + 1
            homeScrollGenerations[HomeSlice.BOOKS_SERIES] =
                (homeScrollGenerations[HomeSlice.BOOKS_SERIES] ?: 0) + 1
        }

        val currentState = _uiState.value
        val activeDoc = currentState.activeDoc
        val activeBelongsToTab = activeDoc != null && activeDoc.resolvedTabSlot == tab
        if (activeBelongsToTab) {
            cancelReaderJobsAndCaches()
            deferredLibrarySnapshot = null
            favoriteMutationQueue.cancelAndClear()
            _uiState.update { cur ->
                val targetRoute = if (cur.route is AppRoute.Reader || cur.route is AppRoute.Toc) {
                    AppRoute.Home
                } else {
                    cur.route
                }
                clearTabFieldsFromUiState(
                    cur.copy(
                        route = targetRoute,
                        activeDoc = null,
                        parsedDocument = null,
                        paginatedDocument = null,
                        showOverlay = false,
                        showFormattingSheet = false,
                        confirmAction = ConfirmAction.NONE,
                        selectedLinkUrl = null,
                        isLoadingDocument = false,
                        isDownloadingDocument = false,
                        isFetchingFullArticle = false,
                        documentLoadError = null,
                    ),
                    tab = tab,
                ).withResolvedReaderModes()
            }
        } else {
            _uiState.update { cur -> clearTabFieldsFromUiState(cur, tab) }
        }
    }

    private fun clearTabFieldsFromUiState(state: ReaderUiState, tab: TabSlot): ReaderUiState = when (tab) {
        TabSlot.FEED -> state.copy(
            feedUnseenPage = 0,
            feedSeenPage = 0,
            feedUnseenScrollResetGeneration = homeScrollGenerations[HomeSlice.FEED_UNSEEN] ?: 0,
            sessionSeenIds = emptySet(),
            isLoadingMoreFeed = false,
        )
        TabSlot.LATER -> state.copy(
            laterPage = 0,
            archivePage = 0,
            isLoadingMoreArchive = false,
        )
        TabSlot.BOOKS -> state.copy(
            booksPage = 0,
            seriesBooksPage = 0,
            booksScrollResetGeneration = homeScrollGenerations[HomeSlice.BOOKS] ?: 0,
            seriesBooksScrollResetGeneration = homeScrollGenerations[HomeSlice.BOOKS_SERIES] ?: 0,
            openedSeriesKey = null,
            openedSeriesBooks = emptyList(),
            selectedBookForDetails = null,
            continueReadingBook = null,
            lastReadBookId = null,
        )
    }

    fun selectHomeTab(tab: HomeTab) {
        val prevTab = _uiState.value.selectedTab
        if (prevTab != tab) {
            clearFeedSessionSeenAndFlush()
        }
        preferences.setSelectedHomeTab(tab.toPreferenceKey())
        _uiState.update { cur ->
            cur.copy(selectedTab = tab).withResolvedReaderModes()
        }
        if (prevTab != tab && tab == HomeTab.FEED) {
            syncIfCooldownElapsed(flushOutboxWhenSkipped = false)
        }
    }

    fun selectFeedFilter(filter: FeedFilter) {
        val prevFilter = _uiState.value.feedFilter
        if (prevFilter != filter) {
            clearFeedSessionSeenAndFlush()
        }
        _uiState.update { it.copy(feedFilter = filter) }
    }

    fun selectArticleFilter(filter: ArticleFilter) {
        _uiState.update { it.copy(articleFilter = filter) }
    }

    fun setArticlesPerPage(itemsPerPage: Int) {
        val clampedSize = itemsPerPage.coerceAtLeast(ARTICLES_PER_PAGE)
        _uiState.update { cur ->
            val oldSize = cur.articlesPerPage.coerceAtLeast(ARTICLES_PER_PAGE)
            if (oldSize == clampedSize) return@update cur
            val reanchoredUnseen = HomePaginationHelper.clampPage(
                page = (cur.feedUnseenPage * oldSize) / clampedSize,
                itemCount = cur.feedUnseenArticles.size,
                pageSize = clampedSize,
            )
            val reanchoredSeen = HomePaginationHelper.clampPage(
                page = (cur.feedSeenPage * oldSize) / clampedSize,
                itemCount = cur.feedSeenArticles.size,
                pageSize = clampedSize,
            )
            val reanchoredLater = HomePaginationHelper.clampPage(
                page = (cur.laterPage * oldSize) / clampedSize,
                itemCount = cur.laterArticles.size,
                pageSize = clampedSize,
            )
            val reanchoredArchive = HomePaginationHelper.clampPage(
                page = (cur.archivePage * oldSize) / clampedSize,
                itemCount = cur.archiveArticles.size,
                pageSize = clampedSize,
            )
            cur.copy(
                articlesPerPage = clampedSize,
                feedUnseenPage = reanchoredUnseen,
                feedSeenPage = reanchoredSeen,
                laterPage = reanchoredLater,
                archivePage = reanchoredArchive,
            )
        }
    }

    fun setFeedUnseenPage(targetPage: Int) {
        val state = _uiState.value
        val feedPageSize = state.articlesPerPage.coerceAtLeast(ARTICLES_PER_PAGE)
        val (clampedTarget, sessionSeen) = feedSeenController.onFeedUnseenPageTurn(
            items = state.feedUnseenArticles,
            prevPage = state.feedUnseenPage,
            targetPage = targetPage,
            feedPageSize = feedPageSize,
        )
        _uiState.update {
            it.copy(
                feedUnseenPage = clampedTarget,
                sessionSeenIds = sessionSeen,
            )
        }
    }

    fun setFeedSeenPage(page: Int) = setHomeSlicePage(HomeSlice.FEED_SEEN, page)

    fun advancePastFinalFeedSeenPage() {
        advancePastFinalPaginatedSlice(
            slice = HomeSlice.FEED_SEEN,
            canLoadMore = syncCoordinator.canLoadMoreFeedFlow.value,
            itemsSelector = { it.feedSeenArticles },
            hasUiUpdated = { prev, latest ->
                latest.feedSeenArticles != prev.feedSeenArticles ||
                    latest.feedUnseenArticles != prev.feedUnseenArticles
            },
            launchLoadMore = ::getOrLaunchFeedLoadMoreJob,
        )
    }

    fun advancePastFinalFeedUnseenPage() {
        val state = _uiState.value
        if (state.feedUnseenArticles.isEmpty()) return
        clearFeedUnseenAndMarkIds(HomePaginationHelper.finalFeedUnseenPageIds(state))
    }

    fun markFeedArticlesSeenOnScroll(docIds: List<String>) {
        val state = _uiState.value
        val updatedSessionSeen = feedSeenController.markArticlesSeenOnScroll(
            nonEInkMode = state.nonEInkMode,
            feedUnseenArticles = state.feedUnseenArticles,
            docIds = docIds,
        ) ?: return
        _uiState.update { it.copy(sessionSeenIds = updatedSessionSeen) }
    }

    fun markAllFeedUnseenSeen() {
        val state = _uiState.value
        if (state.feedUnseenArticles.isEmpty()) return
        val currentSessionSeen = feedSeenController.sessionSeenIdsFlow.value
        val remainingIds = state.feedUnseenArticles
            .filter { !it.isSeen && it.id !in currentSessionSeen }
            .map { it.id }
        clearFeedUnseenAndMarkIds(remainingIds)
    }

    private fun clearFeedUnseenAndMarkIds(idsToMark: List<String>) {
        val prevState = _uiState.value
        feedSeenController.clearFeedUnseenAndMarkIds(
            idsToMark = idsToMark,
            prevFeedUnseen = prevState.feedUnseenArticles,
            prevFeedUnseenPage = prevState.feedUnseenPage,
            onOptimisticClear = { remainingUnseen ->
                val nextGen = resetHomeScrollPosition(HomeSlice.FEED_UNSEEN)
                _uiState.update {
                    it.copy(
                        feedUnseenArticles = remainingUnseen,
                        feedUnseenPage = 0,
                        sessionSeenIds = emptySet(),
                        feedUnseenScrollResetGeneration = nextGen,
                    )
                }
            },
            onRollback = { prevFeedUnseen, prevFeedUnseenPage, restoredSessionSeen, optimisticRemaining ->
                _uiState.update { cur ->
                    if (cur.feedUnseenArticles.isEmpty() || cur.feedUnseenArticles == optimisticRemaining) {
                        cur.copy(
                            feedUnseenArticles = prevFeedUnseen,
                            feedUnseenPage = prevFeedUnseenPage,
                            sessionSeenIds = restoredSessionSeen,
                        )
                    } else {
                        cur.copy(sessionSeenIds = restoredSessionSeen)
                    }
                }
            },
        )
    }

    fun setLaterPage(page: Int) = setHomeSlicePage(HomeSlice.LATER, page)

    fun setArchivePage(page: Int) = setHomeSlicePage(HomeSlice.ARCHIVE, page)

    fun advancePastFinalArchivePage() {
        advancePastFinalPaginatedSlice(
            slice = HomeSlice.ARCHIVE,
            canLoadMore = syncCoordinator.canLoadMoreArchiveFlow.value,
            itemsSelector = { it.archiveArticles },
            hasUiUpdated = { prev, latest -> latest.archiveArticles != prev.archiveArticles },
            launchLoadMore = ::getOrLaunchArchiveLoadMoreJob,
        )
    }

    fun setBooksPage(page: Int) {
        if (_uiState.value.openedSeriesKey != null) return
        setHomeSlicePage(HomeSlice.BOOKS, page)
    }

    fun selectBookShelfFilter(filter: BookShelfFilter) {
        val current = _uiState.value
        if (current.bookShelfFilter == filter) {
            preferences.setBookShelfFilter(filter)
            return
        }
        val nextBooksGen = resetHomeScrollPosition(HomeSlice.BOOKS)
        val nextSeriesGen = resetSeriesScrollIfOpen(
            current.openedSeriesKey,
            current.seriesBooksScrollResetGeneration,
        )
        _uiState.update { cur ->
            cur.copy(
                bookShelfFilter = filter,
                booksPage = 0,
                booksScrollResetGeneration = nextBooksGen,
                openedSeriesKey = null,
                openedSeriesBooks = emptyList(),
                seriesBooksPage = 0,
                seriesBooksScrollResetGeneration = nextSeriesGen,
                selectedBookForDetails = null,
            ).withOrganizedBooks()
        }
        preferences.setBookShelfFilter(filter)
    }

    fun selectBookSortOption(option: BookSortOption) {
        val current = _uiState.value
        if (current.bookSortOption == option) {
            preferences.setBookSortOption(option)
            return
        }
        val nextBooksGen = resetHomeScrollPosition(HomeSlice.BOOKS)
        _uiState.update { cur ->
            cur.copy(
                bookSortOption = option,
                booksPage = 0,
                booksScrollResetGeneration = nextBooksGen,
            ).withOrganizedBooks()
        }
        preferences.setBookSortOption(option)
    }

    fun selectBookViewMode(mode: BookViewMode) {
        val current = _uiState.value
        if (current.bookViewMode == mode) {
            preferences.setBookViewMode(mode)
            return
        }
        val nextBooksGen = zeroScrollOffsetKeepingIndex(HomeSlice.BOOKS)
        val nextSeriesGen = zeroScrollOffsetKeepingIndex(HomeSlice.BOOKS_SERIES)
        _uiState.update { cur ->
            if (cur.bookViewMode == mode) {
                cur
            } else {
                val oldSize = HomePaginationHelper.booksPageSize(cur.bookViewMode)
                val newSize = HomePaginationHelper.booksPageSize(mode)
                cur.copy(
                    bookViewMode = mode,
                    booksPage = (cur.booksPage * oldSize) / newSize,
                    booksScrollResetGeneration = nextBooksGen ?: cur.booksScrollResetGeneration,
                    seriesBooksPage = (cur.seriesBooksPage * oldSize) / newSize,
                    seriesBooksScrollResetGeneration = nextSeriesGen ?: cur.seriesBooksScrollResetGeneration,
                ).withOrganizedBooks()
            }
        }
        preferences.setBookViewMode(mode)
    }

    fun setBookPinReadingFirst(enabled: Boolean) {
        val current = _uiState.value
        if (current.bookPinReadingFirst == enabled) {
            preferences.setBookPinReadingFirst(enabled)
            return
        }
        val nextBooksGen = resetHomeScrollPosition(HomeSlice.BOOKS)
        _uiState.update { cur ->
            cur.copy(
                bookPinReadingFirst = enabled,
                booksPage = 0,
                booksScrollResetGeneration = nextBooksGen,
            ).withOrganizedBooks()
        }
        preferences.setBookPinReadingFirst(enabled)
    }

    fun setBookStackSeries(enabled: Boolean) {
        val current = _uiState.value
        if (current.bookStackSeries == enabled) {
            preferences.setBookStackSeries(enabled)
            return
        }
        val nextBooksGen = resetHomeScrollPosition(HomeSlice.BOOKS)
        val nextSeriesGen = if (!enabled) {
            resetSeriesScrollIfOpen(current.openedSeriesKey, current.seriesBooksScrollResetGeneration)
        } else {
            current.seriesBooksScrollResetGeneration
        }
        _uiState.update { cur ->
            cur.copy(
                bookStackSeries = enabled,
                booksPage = 0,
                booksScrollResetGeneration = nextBooksGen,
                openedSeriesKey = if (enabled) cur.openedSeriesKey else null,
                openedSeriesBooks = if (enabled) cur.openedSeriesBooks else emptyList(),
                seriesBooksPage = if (enabled) cur.seriesBooksPage else 0,
                seriesBooksScrollResetGeneration = if (enabled) cur.seriesBooksScrollResetGeneration else nextSeriesGen,
            ).withOrganizedBooks()
        }
        preferences.setBookStackSeries(enabled)
    }

    fun setBooksSortSheetVisible(visible: Boolean) {
        _uiState.update { cur ->
            cur.copy(
                showBooksSortSheet = visible,
                selectedBookForDetails = if (visible) null else cur.selectedBookForDetails,
            )
        }
    }

    fun openSeriesStack(seriesKey: String) {
        val cleanKey = BookLibraryOrganizer.normalizeSeriesKey(seriesKey)
        if (cleanKey.isEmpty()) return
        val seriesBooks = BookLibraryOrganizer.expandSeries(_uiState.value.books, cleanKey)
        if (seriesBooks.isEmpty()) return
        val seriesGen = resetHomeScrollPosition(HomeSlice.BOOKS_SERIES)
        _uiState.update { cur ->
            cur.copy(
                openedSeriesKey = cleanKey,
                openedSeriesBooks = seriesBooks,
                seriesBooksPage = 0,
                seriesBooksScrollResetGeneration = seriesGen,
                showBooksSortSheet = false,
            )
        }
    }

    fun closeSeriesStack() {
        if (_uiState.value.openedSeriesKey == null) return
        val seriesGen = resetHomeScrollPosition(HomeSlice.BOOKS_SERIES)
        _uiState.update { cur ->
            if (cur.openedSeriesKey == null) {
                cur
            } else {
                cur.copy(
                    openedSeriesKey = null,
                    openedSeriesBooks = emptyList(),
                    seriesBooksPage = 0,
                    seriesBooksScrollResetGeneration = seriesGen,
                ).withOrganizedBooks()
            }
        }
    }

    fun setSeriesBooksPage(page: Int) {
        if (_uiState.value.openedSeriesKey == null) return
        setHomeSlicePage(HomeSlice.BOOKS_SERIES, page)
    }

    fun openBookDetails(docId: String) {
        val book = _uiState.value.books.firstOrNull { it.id == docId } ?: return
        _uiState.update { cur ->
            cur.copy(
                selectedBookForDetails = book,
                showBooksSortSheet = false,
            )
        }
    }

    fun closeBookDetails() {
        _uiState.update { cur ->
            if (cur.selectedBookForDetails == null) cur else cur.copy(selectedBookForDetails = null)
        }
    }

    fun setBookStatus(docId: String, status: BookStatus) {
        val state = _uiState.value
        val activeDoc = state.activeDoc
        if (state.route.isDocumentSessionRoute() && activeDoc?.id == docId) {
            when {
                status == BookStatus.FINISHED || status == BookStatus.DID_NOT_FINISH -> {
                    val progressToSave = if (!activeDoc.isDoneBook) state.anchoredProgress else null
                    if (preferences.lastReadBookIdFlow.value == docId) {
                        preferences.setLastReadBookId(null)
                    }
                    cancelReaderJobsAndCaches()
                    resetReaderToHomeState { homeState ->
                        val updatedBooks = homeState.books.map { existing ->
                            if (existing.id == docId) {
                                existing.copy(
                                    location = status.targetLocation,
                                    shelf = status.mcpShelf,
                                    readingProgress = if (status == BookStatus.FINISHED) {
                                        1f
                                    } else {
                                        progressToSave ?: existing.readingProgress
                                    },
                                )
                            } else {
                                existing
                            }
                        }
                        homeState.copy(lastReadBookId = preferences.lastReadBookIdFlow.value)
                            .withOrganizedBooks(updatedBooks)
                    }
                    viewModelScope.launch {
                        if (progressToSave != null && status == BookStatus.DID_NOT_FINISH) {
                            syncCoordinator.recordReadingProgress(docId, progressToSave, enqueueSync = false)
                        }
                        syncCoordinator.setBookStatus(docId, status)
                        val currentRoute = _uiState.value.route
                        if (currentRoute == AppRoute.Settings || currentRoute == AppRoute.DevSettings) {
                            refreshStorageStats()
                        }
                    }
                    return
                }

                status == BookStatus.READING && activeDoc.isDoneBook -> {
                    restartActiveFinishedBook(activeDoc)
                    return
                }

                else -> {
                    if (status == BookStatus.WANT_TO_READ) {
                        autoPromotedDocId = null
                    }
                    if (status == BookStatus.READING) {
                        preferences.setLastReadBookId(docId)
                    } else if (preferences.lastReadBookIdFlow.value == docId) {
                        preferences.setLastReadBookId(null)
                    }
                    val preservedProgress = when {
                        status == BookStatus.WANT_TO_READ && activeDoc.isFinishedBook -> 0f
                        activeDoc.isDnfBook -> activeDoc.readingProgress.coerceIn(0f, 1f)
                        else -> state.anchoredProgress.coerceIn(0f, 1f)
                    }
                    val resetPageForFinishedWtr = status == BookStatus.WANT_TO_READ && activeDoc.isFinishedBook
                    if (resetPageForFinishedWtr) {
                        anchoredCharOffset = 0
                    }
                    val now = nowMs()
                    val nextLastReadAt = if (status == BookStatus.READING) now else activeDoc.lastReadAtMs
                    val nextLastReadBookId = preferences.lastReadBookIdFlow.value
                    _uiState.update { cur ->
                        if (cur.activeDoc?.id != docId) {
                            cur
                        } else {
                            cur.copy(
                                activeDoc = cur.activeDoc.copy(
                                    location = status.targetLocation,
                                    shelf = status.mcpShelf,
                                    readingProgress = preservedProgress,
                                    lastReadAtMs = nextLastReadAt,
                                    sortTimestampMs = maxOf(nextLastReadAt, cur.activeDoc.addedAtMs),
                                ),
                                lastReadBookId = nextLastReadBookId,
                                currentReaderPage = if (resetPageForFinishedWtr) 0 else cur.currentReaderPage,
                                anchoredProgress = if (resetPageForFinishedWtr) 0f else cur.anchoredProgress,
                                showFormattingSheet = false,
                                confirmAction = ConfirmAction.NONE,
                            ).withOrganizedBooks().withResolvedReaderModes()
                        }
                    }
                    if (status == BookStatus.READING) {
                        sessionController.ensureBookSessionActive(_uiState.value)
                    }
                    viewModelScope.launch {
                        if (!activeDoc.isDoneBook) {
                            syncCoordinator.recordReadingProgress(docId, preservedProgress, enqueueSync = false)
                        }
                        syncCoordinator.setBookStatus(docId, status)
                    }
                    return
                }
            }
        }

        if (status == BookStatus.READING) {
            preferences.setLastReadBookId(docId)
        } else if (preferences.lastReadBookIdFlow.value == docId) {
            preferences.setLastReadBookId(null)
        }
        viewModelScope.launch {
            val updated = syncCoordinator.setBookStatus(docId, status)
            if (updated != null) {
                _uiState.update { cur ->
                    if (cur.selectedBookForDetails?.id == docId) {
                        cur.copy(selectedBookForDetails = updated)
                    } else {
                        cur
                    }
                }
            }
            val currentRoute = _uiState.value.route
            if (currentRoute == AppRoute.Settings || currentRoute == AppRoute.DevSettings) {
                refreshStorageStats()
            }
        }
    }

    fun downloadBookNow(docId: String) {
        viewModelScope.launch {
            try {
                syncCoordinator.downloadDocumentNow(docId)
            } catch (err: CancellationException) {
                throw err
            } catch (_: BackendException.Deleted) {
                evictDeletedBookFromUiState(docId)
            } catch (_: Exception) {
                // Keep existing book entry cleanly without crashing viewModelScope
            }
        }
    }

    fun removeBookDownload(docId: String) {
        viewModelScope.launch {
            syncCoordinator.removeBookDownload(docId)
        }
    }

    fun toggleBookFavorite(docId: String) {
        val book = _uiState.value.selectedBookForDetails?.takeIf { it.id == docId }
            ?: _uiState.value.books.firstOrNull { it.id == docId }
            ?: return
        val nextFavorite = !book.isFavorite
        _uiState.update { cur ->
            val updatedBooks = cur.books.map {
                if (it.id == docId) it.copy(isFavorite = nextFavorite) else it
            }
            cur.copy(
                selectedBookForDetails = cur.selectedBookForDetails?.let {
                    if (it.id == docId) it.copy(isFavorite = nextFavorite) else it
                },
            ).withOrganizedBooks(updatedBooks)
        }
        viewModelScope.launch {
            syncCoordinator.setDocumentFavorite(docId, nextFavorite)
        }
    }

    fun resetCurrentHomePageToZero() {
        val slice = HomePaginationHelper.activeSlice(_uiState.value)
        when (slice) {
            HomeSlice.FEED_UNSEEN -> {
                clearFeedSessionSeenAndFlush()
                setHomeSlicePage(slice, 0)
            }
            HomeSlice.BOOKS -> {
                val nextGen = resetHomeScrollPosition(HomeSlice.BOOKS)
                _uiState.update { cur ->
                    HomePaginationHelper.withSlicePage(cur, HomeSlice.BOOKS, 0).copy(
                        booksScrollResetGeneration = nextGen,
                    )
                }
            }
            HomeSlice.BOOKS_SERIES -> {
                val nextGen = resetHomeScrollPosition(HomeSlice.BOOKS_SERIES)
                _uiState.update { cur ->
                    HomePaginationHelper.withSlicePage(cur, HomeSlice.BOOKS_SERIES, 0).copy(
                        seriesBooksScrollResetGeneration = nextGen,
                    )
                }
            }
            else -> setHomeSlicePage(slice, 0)
        }
    }

    private fun setHomeSlicePage(slice: HomeSlice, page: Int) {
        if (slice == HomeSlice.FEED_UNSEEN) {
            setFeedUnseenPage(page)
            return
        }
        var updatedState: ReaderUiState? = null
        _uiState.update { cur ->
            val next = HomePaginationHelper.withSlicePage(cur, slice, page)
            updatedState = next
            next
        }
        val state = updatedState ?: return
        when (slice) {
            HomeSlice.ARCHIVE -> {
                if (state.archiveArticles.isNotEmpty() &&
                    HomePaginationHelper.isAtFinalArchivePage(state) &&
                    accountStore.bindingFor(TabSlot.LATER) != null &&
                    syncCoordinator.canLoadMoreArchiveFlow.value
                ) {
                    getOrLaunchArchiveLoadMoreJob()
                }
            }
            HomeSlice.FEED_SEEN -> {
                if (state.feedSeenArticles.isNotEmpty() &&
                    HomePaginationHelper.isAtFinalFeedSeenPage(state) &&
                    accountStore.bindingFor(TabSlot.FEED) != null &&
                    syncCoordinator.canLoadMoreFeedFlow.value
                ) {
                    getOrLaunchFeedLoadMoreJob()
                }
            }
            else -> Unit
        }
    }

    private fun getOrLaunchArchiveLoadMoreJob(): Deferred<Int>? {
        val existing = archiveLoadMoreJob
        if (existing != null && existing.isActive) return existing
        if (accountStore.bindingFor(TabSlot.LATER) == null || !syncCoordinator.canLoadMoreArchiveFlow.value) return null
        _uiState.update { it.copy(isLoadingMoreArchive = true) }
        val deferred = viewModelScope.async { syncCoordinator.loadMoreArchivePage() }
        archiveLoadMoreJob = deferred
        deferred.invokeOnCompletion {
            if (archiveLoadMoreJob === deferred) {
                archiveLoadMoreJob = null
                _uiState.update { it.copy(isLoadingMoreArchive = false) }
            }
        }
        return deferred
    }

    private fun getOrLaunchFeedLoadMoreJob(): Deferred<Int>? {
        val existing = feedLoadMoreJob
        if (existing != null && existing.isActive) return existing
        if (accountStore.bindingFor(TabSlot.FEED) == null || !syncCoordinator.canLoadMoreFeedFlow.value) return null
        _uiState.update { it.copy(isLoadingMoreFeed = true) }
        val deferred = viewModelScope.async { syncCoordinator.loadMoreFeedPage() }
        feedLoadMoreJob = deferred
        deferred.invokeOnCompletion {
            if (feedLoadMoreJob === deferred) {
                feedLoadMoreJob = null
                _uiState.update { it.copy(isLoadingMoreFeed = false) }
            }
        }
        return deferred
    }

    private fun advancePastFinalPaginatedSlice(
        slice: HomeSlice,
        canLoadMore: Boolean,
        itemsSelector: (ReaderUiState) -> List<ReaderDocumentEntity>,
        hasUiUpdated: (ReaderUiState, ReaderUiState) -> Boolean,
        launchLoadMore: () -> Deferred<Int>?,
    ) {
        val state = _uiState.value
        val items = itemsSelector(state)
        val requiredTab = if (slice == HomeSlice.ARCHIVE) TabSlot.LATER else TabSlot.FEED
        if (accountStore.bindingFor(requiredTab) == null || !canLoadMore || items.isEmpty()) return
        val boundaryPage = HomePaginationHelper.currentPage(state, slice)
        val prevPageSize = HomePaginationHelper.pageSize(slice, state.articlesPerPage)
        val prevPageCount = HomePaginationHelper.homePageCount(items.size, prevPageSize)
        val job = launchLoadMore() ?: return
        viewModelScope.launch {
            val added = job.await()
            if (added > 0) {
                withTimeoutOrNull(1_000L) {
                    _uiState.first { latest -> hasUiUpdated(state, latest) }
                }
            }
            val latest = _uiState.value
            val latestPageSize = HomePaginationHelper.pageSize(slice, latest.articlesPerPage)
            val newPageCount = HomePaginationHelper.homePageCount(itemsSelector(latest).size, latestPageSize)
            if (newPageCount > prevPageCount &&
                HomePaginationHelper.activeSlice(latest) == slice &&
                HomePaginationHelper.currentPage(latest, slice) == boundaryPage
            ) {
                setHomeSlicePage(slice, boundaryPage + 1)
            }
        }
    }

    private fun stepActiveHomePage(delta: Int) {
        val state = _uiState.value
        val slice = HomePaginationHelper.activeSlice(state)
        if (delta > 0) {
            when {
                slice == HomeSlice.FEED_UNSEEN &&
                    state.feedUnseenArticles.isNotEmpty() &&
                    HomePaginationHelper.isAtFinalFeedUnseenPage(state) -> {
                    advancePastFinalFeedUnseenPage()
                    return
                }
                slice == HomeSlice.ARCHIVE &&
                    state.archiveArticles.isNotEmpty() &&
                    HomePaginationHelper.isAtFinalArchivePage(state) -> {
                    advancePastFinalArchivePage()
                    return
                }
                slice == HomeSlice.FEED_SEEN &&
                    state.feedSeenArticles.isNotEmpty() &&
                    HomePaginationHelper.isAtFinalFeedSeenPage(state) -> {
                    advancePastFinalFeedSeenPage()
                    return
                }
            }
        }
        val currentPage = HomePaginationHelper.currentPage(state, slice)
        setHomeSlicePage(slice, currentPage + delta)
    }

    fun syncNow(
        forceFull: Boolean = false,
        reconcileBooksCatalog: Boolean = true,
    ) {
        if (!accountStore.hasAnyConfiguredTab()) return
        if (accountStore.bindingFor(TabSlot.FEED) != null) {
            feedSeenController.resetForSyncNow {
                val nextGen = resetHomeScrollPosition(HomeSlice.FEED_UNSEEN)
                _uiState.update {
                    it.copy(
                        feedUnseenPage = 0,
                        sessionSeenIds = emptySet(),
                        feedUnseenScrollResetGeneration = nextGen,
                    )
                }
            }
        }
        lastForegroundSyncAttemptMs = nowMs()
        viewModelScope.launch {
            syncCoordinator.syncAll(
                forceFullSync = forceFull,
                reconcileBooksCatalog = reconcileBooksCatalog,
            )
            val currentRoute = _uiState.value.route
            if (currentRoute == AppRoute.Settings || currentRoute == AppRoute.DevSettings) {
                refreshStorageStats()
            }
        }
    }

    fun syncTab(
        tab: TabSlot,
        forceFull: Boolean = false,
    ) {
        if (accountStore.bindingFor(tab) == null) return
        if (tab == TabSlot.FEED) {
            feedSeenController.resetForSyncNow {
                val nextGen = resetHomeScrollPosition(HomeSlice.FEED_UNSEEN)
                _uiState.update {
                    it.copy(
                        feedUnseenPage = 0,
                        sessionSeenIds = emptySet(),
                        feedUnseenScrollResetGeneration = nextGen,
                    )
                }
            }
        }
        lastForegroundSyncAttemptMs = nowMs()
        viewModelScope.launch {
            syncCoordinator.syncTab(
                tab = tab,
                forceFullSync = forceFull,
            )
            val currentRoute = _uiState.value.route
            if (currentRoute == AppRoute.Settings || currentRoute == AppRoute.DevSettings) {
                refreshStorageStats()
            }
        }
    }

    fun openDocument(doc: ReaderDocumentEntity) {
        loadDocumentJob?.cancel()
        reloadImagesJob?.cancel()
        paginateJob?.cancel()
        lastViewportSpec = null
        lastPaginationRequestKey = null
        anchoredCharOffset = null
        autoPromotedDocId = null

        val prevState = _uiState.value
        sessionController.onDocumentOpened(
            doc = doc,
            previousDoc = prevState.activeDoc,
            wasInDocumentSession = prevState.route.isDocumentSessionRoute(),
            previousAnchoredProgress = prevState.anchoredProgress,
        )
        pageLayoutEngine.evictExcept(doc.id)

        val sessionSeen = if (doc.isFeed && !doc.isSeen) {
            feedSeenController.markSingleArticleSeenOnOpen(doc.id)
        } else {
            feedSeenController.sessionSeenIdsFlow.value
        }

        val isActiveBook = doc.isBook && !doc.isDoneBook
        if (isActiveBook) {
            preferences.setLastReadBookId(doc.id)
        }

        val initialActiveDoc = mergeLoadedActiveDoc(null, doc)
        _uiState.update {
            val updated = it.copy(
                route = AppRoute.Reader(doc.id),
                activeDoc = initialActiveDoc,
                lastReadBookId = if (isActiveBook) doc.id else it.lastReadBookId,
                isDownloadingDocument = !initialActiveDoc.isDownloaded,
                isLoadingDocument = true,
                documentLoadError = null,
                parsedDocument = null,
                paginatedDocument = null,
                currentReaderPage = 0,
                anchoredProgress = initialActiveDoc.readingProgress.coerceIn(0f, 1f),
                showOverlay = false,
                showFormattingSheet = false,
                confirmAction = ConfirmAction.NONE,
                selectedLinkUrl = null,
                tocPage = 0,
                sessionSeenIds = sessionSeen,
            )
            val organized = if (isActiveBook) updated.withOrganizedBooks() else updated
            organized.withResolvedReaderModes()
        }

        loadDocumentJob = viewModelScope.launch {
            try {
                val (freshDoc, hasLocal) = withContext(ioDispatcher) {
                    val loaded = documentDao.getById(doc.id) ?: doc
                    loaded to downloadManager.hasValidLocalContent(loaded)
                }
                val readyDoc = if (hasLocal) {
                    _uiState.update { cur ->
                        if (cur.activeDoc?.id != doc.id) cur
                        else cur.copy(
                            activeDoc = mergeLoadedActiveDoc(cur.activeDoc, freshDoc),
                            isDownloadingDocument = false,
                        )
                    }
                    freshDoc
                } else {
                    _uiState.update { cur ->
                        if (cur.activeDoc?.id != doc.id) cur
                        else cur.copy(
                            activeDoc = mergeLoadedActiveDoc(cur.activeDoc, freshDoc),
                            isDownloadingDocument = true,
                        )
                    }
                    val downloaded = syncCoordinator.downloadDocumentNow(doc.id)
                        ?: throw IllegalStateException("Download failed for ${freshDoc.title}")
                    _uiState.update { cur ->
                        if (cur.activeDoc?.id != doc.id) cur
                        else cur.copy(
                            activeDoc = mergeLoadedActiveDoc(cur.activeDoc, downloaded),
                            isDownloadingDocument = false,
                        )
                    }
                    downloaded
                }

                val parsed = downloadManager.loadParsedDocument(
                    doc = readyDoc,
                    readingCharsPerMinute = preferences.readingCharsPerMinute(readyDoc.footerItemType()),
                )
                val latestEntity = withContext(ioDispatcher) { documentDao.getById(doc.id) ?: readyDoc }
                _uiState.update { cur ->
                    if (cur.activeDoc?.id != doc.id) cur
                    else cur.copy(
                        activeDoc = mergeLoadedActiveDoc(cur.activeDoc, latestEntity),
                        parsedDocument = parsed,
                        isDownloadingDocument = false,
                        isLoadingDocument = false,
                        documentLoadError = null,
                    )
                }
                repaginateLastViewportIfOpen()

                if (!latestEntity.isBook) {
                    val backfilledSourceUrl = if (latestEntity.sourceUrl.isNullOrBlank()) {
                        try {
                            downloadManager.backfillMissingSourceUrl(latestEntity)
                        } catch (e: CancellationException) {
                            throw e
                        } catch (_: Throwable) {
                            null
                        }
                    } else {
                        null
                    }
                    val backfilledImages = try {
                        downloadManager.backfillMissingInlineImages(latestEntity)
                    } catch (e: CancellationException) {
                        throw e
                    } catch (_: Throwable) {
                        false
                    }
                    if ((backfilledSourceUrl != null || backfilledImages) &&
                        _uiState.value.activeDoc?.id == doc.id
                    ) {
                        val refreshedEntity = withContext(ioDispatcher) {
                            documentDao.getById(doc.id) ?: latestEntity
                        }.let { entity ->
                            if (entity.sourceUrl.isNullOrBlank() && backfilledSourceUrl != null) {
                                entity.copy(sourceUrl = backfilledSourceUrl)
                            } else {
                                entity
                            }
                        }
                        val refreshedParsed = try {
                            downloadManager.loadParsedDocument(
                                doc = refreshedEntity,
                                readingCharsPerMinute = preferences.readingCharsPerMinute(refreshedEntity.footerItemType()),
                            )
                        } catch (e: CancellationException) {
                            throw e
                        } catch (_: Throwable) {
                            null
                        }
                        if (refreshedParsed != null && _uiState.value.activeDoc?.id == doc.id) {
                            _uiState.update { cur ->
                                if (cur.activeDoc?.id != doc.id) cur
                                else cur.copy(
                                    activeDoc = mergeLoadedActiveDoc(cur.activeDoc, refreshedEntity),
                                    parsedDocument = refreshedParsed,
                                )
                            }
                            repaginateLastViewportIfOpen()
                        }
                    }
                }
            } catch (_: BackendException.Deleted) {
                evictDeletedBookFromUiState(doc.id)
                if (_uiState.value.activeDoc?.id == doc.id) {
                    if (sessionTracker.activeDocId == doc.id) {
                        sessionTracker.clearAndDiscard()
                    }
                    cancelReaderJobsAndCaches()
                    resetReaderToHomeState()
                }
            } catch (err: Exception) {
                if (err is CancellationException) throw err
                _uiState.update { cur ->
                    if (cur.activeDoc?.id != doc.id) cur
                    else cur.copy(
                        isDownloadingDocument = false,
                        isLoadingDocument = false,
                        documentLoadError = err.message ?: "Unable to load document.",
                    )
                }
            }
        }
    }

    fun retryOpenActiveDocument() {
        val doc = _uiState.value.activeDoc ?: return
        openDocument(doc)
    }

    fun paginateReaderViewport(
        viewportWidthPx: Int,
        viewportHeightPx: Int,
        density: Float,
        scaledDensity: Float,
        footerReservePx: Int,
        cutoutInsets: DisplayCutoutInsets = DisplayCutoutInsets.ZERO,
    ) {
        if (viewportWidthPx <= 0 || viewportHeightPx <= 0) return
        val safeDensity = density.coerceAtLeast(0.5f)
        val bucket = DisplayConfigBucket.fromDp(
            widthDp = viewportWidthPx / safeDensity,
            heightDp = viewportHeightPx / safeDensity,
        )
        val curBeforeViewport = _uiState.value
        val activeTabKey = curBeforeViewport.activeDoc?.footerItemType()
            ?: curBeforeViewport.selectedTab.toPreferenceKey()
        val bucketFormatting = preferences.formattingFor(
            bucket = bucket,
            tabKey = activeTabKey,
            customFontGeneration = curBeforeViewport.customFontGeneration,
            userFonts = curBeforeViewport.userFonts,
        )
        val viewportSpec = ViewportSpec(
            widthPx = viewportWidthPx,
            heightPx = viewportHeightPx,
            density = density,
            scaledDensity = scaledDensity,
            footerReservePx = footerReservePx,
            cutoutInsets = cutoutInsets,
        )
        lastViewportSpec = viewportSpec
        _uiState.update { cur ->
            if (cur.activeConfigBucket == bucket && cur.formatting == bucketFormatting) {
                cur
            } else {
                cur.copy(
                    activeConfigBucket = bucket,
                    formatting = bucketFormatting,
                )
            }
        }
        val state = _uiState.value
        val parsed = state.parsedDocument ?: return

        val formatting = state.formatting
        val effectiveDualPane = state.isEffectiveDualPane
        val requestKey = PaginationRequestKey(
            parsedDocument = parsed,
            viewportSpec = viewportSpec,
            formatting = formatting,
            effectiveDualPane = effectiveDualPane,
        )
        if (lastPaginationRequestKey == requestKey &&
            (paginateJob?.isActive == true || state.paginatedDocument != null)
        ) {
            return
        }
        lastPaginationRequestKey = requestKey
        val targetCharOffset = anchoredCharOffset
        val targetProgress = state.anchoredProgress

        paginateJob?.cancel()
        paginateJob = viewModelScope.launch {
            val paginated = withContext(defaultDispatcher) {
                pageLayoutEngine.paginate(
                    doc = parsed,
                    viewportWidthPx = viewportWidthPx,
                    viewportHeightPx = viewportHeightPx,
                    formatting = formatting,
                    density = density,
                    scaledDensity = scaledDensity,
                    finalPageFooterReservePx = footerReservePx,
                    cutoutInsets = cutoutInsets,
                    dualPane = effectiveDualPane,
                )
            }
            val rawResolvedPage = targetCharOffset?.let { paginated.pageIndexForCharOffset(it) }
                ?: paginated.pageIndexForProgress(targetProgress)
            val resolvedPage = if (effectiveDualPane) {
                rawResolvedPage - (rawResolvedPage % 2)
            } else {
                rawResolvedPage
            }
            _uiState.update { cur ->
                if (cur.parsedDocument !== parsed) cur
                else cur.copy(
                    paginatedDocument = paginated,
                    currentReaderPage = resolvedPage,
                )
            }
            val updatedState = _uiState.value
            val doc = updatedState.activeDoc
            if (updatedState.parsedDocument === parsed) {
                sessionController.onPaginationDisplayed(
                    parsedDocId = parsed.docId,
                    activeDoc = doc,
                    resolvedPage = resolvedPage,
                    spreadChars = spreadCharCount(paginated, resolvedPage, effectiveDualPane),
                    state = updatedState,
                )
            }
            if (doc != null && doc.id == parsed.docId && doc.charCount != paginated.totalChars && paginated.totalChars > 0) {
                viewModelScope.launch(ioDispatcher) {
                    documentDao.updateCharCount(doc.id, paginated.totalChars)
                }
            }
        }
    }

    fun goToReaderPage(pageIndex: Int) {
        goToReaderPageInternal(pageIndex, recordPaceSample = true)
    }

    fun onScrollReaderPageVisible(pageIndex: Int) {
        val cur = _uiState.value
        val total = cur.paginatedDocument?.pageCount ?: return
        val clamped = pageIndex.coerceIn(0, (total - 1).coerceAtLeast(0))
        if (clamped == cur.currentReaderPage) return
        goToReaderPageInternal(clamped, recordPaceSample = clamped > cur.currentReaderPage)
    }

    private fun goToReaderPageInternal(
        pageIndex: Int,
        recordPaceSample: Boolean,
        explicitCharOffset: Int? = null,
    ) {
        val state = _uiState.value
        val paginated = state.paginatedDocument ?: return
        val doc = state.activeDoc ?: return
        val total = paginated.pageCount.coerceAtLeast(1)
        val rawClamped = pageIndex.coerceIn(0, total - 1)
        val dualPane = state.isEffectiveDualPane
        val clamped = if (dualPane) rawClamped - (rawClamped % 2) else rawClamped
        val previousPage = state.currentReaderPage
        val progressPage = if (dualPane) minOf(clamped + 1, total - 1) else clamped
        val newProgress = paginated.progressForPage(progressPage)
        anchoredCharOffset = explicitCharOffset ?: paginated.pages.getOrNull(clamped)?.startCharOffset

        _uiState.update { cur ->
            val promotedDoc = if (
                doc.isBook &&
                doc.resolvedBookStatus == BookStatus.WANT_TO_READ &&
                clamped >= 1 &&
                clamped > previousPage &&
                autoPromotedDocId != doc.id &&
                cur.activeDoc?.id == doc.id
            ) {
                val now = nowMs()
                cur.activeDoc.copy(
                    location = DocumentLocations.LATER,
                    shelf = BookStatus.READING.mcpShelf,
                    lastReadAtMs = now,
                    sortTimestampMs = maxOf(now, cur.activeDoc.addedAtMs),
                )
            } else {
                cur.activeDoc
            }
            cur.copy(
                activeDoc = promotedDoc,
                currentReaderPage = clamped,
                anchoredProgress = newProgress,
                confirmAction = if (!cur.showOverlay && clamped != cur.currentReaderPage) {
                    ConfirmAction.NONE
                } else {
                    cur.confirmAction
                },
            )
        }

        if (doc.isBook &&
            doc.resolvedBookStatus == BookStatus.WANT_TO_READ &&
            clamped >= 1 &&
            clamped > previousPage &&
            autoPromotedDocId != doc.id
        ) {
            autoPromotedDocId = doc.id
            preferences.setLastReadBookId(doc.id)
            _uiState.update { cur ->
                if (cur.lastReadBookId == doc.id) cur else cur.copy(lastReadBookId = doc.id)
            }
            sessionController.ensureBookSessionActive(_uiState.value)
            viewModelScope.launch {
                syncCoordinator.setBookStatus(
                    docId = doc.id,
                    status = BookStatus.READING,
                    preserveProgressOverride = true,
                )
            }
        }

        val paceUpdated = sessionController.onPageChanged(
            doc = _uiState.value.activeDoc ?: doc,
            previousPage = previousPage,
            clampedPage = clamped,
            newProgress = newProgress,
            spreadChars = spreadCharCount(paginated, clamped, dualPane),
            dualPane = dualPane,
            recordPaceSample = recordPaceSample,
            isActivelyVisible = sessionController.isReaderPageActivelyVisible(_uiState.value),
        )
        if (paceUpdated) {
            _uiState.update { it.withResolvedReaderModes() }
        }
    }

    fun nextReaderPage() {
        val cur = _uiState.value
        val total = cur.paginatedDocument?.pageCount ?: return
        if (cur.isEffectiveDualPane) {
            val lastSpreadStart = ((total - 1).coerceAtLeast(0) / 2) * 2
            val currentSpreadStart = cur.currentReaderPage - (cur.currentReaderPage % 2)
            if (currentSpreadStart < lastSpreadStart) {
                goToReaderPage(minOf(currentSpreadStart + 2, lastSpreadStart))
            }
        } else if (cur.currentReaderPage < total - 1) {
            goToReaderPage(cur.currentReaderPage + 1)
        }
    }

    fun prevReaderPage() {
        val cur = _uiState.value
        if (cur.paginatedDocument == null) return
        if (cur.isEffectiveDualPane) {
            val currentSpreadStart = cur.currentReaderPage - (cur.currentReaderPage % 2)
            if (currentSpreadStart > 0) {
                goToReaderPage((currentSpreadStart - 2).coerceAtLeast(0))
            }
        } else if (cur.currentReaderPage > 0) {
            goToReaderPage(cur.currentReaderPage - 1)
        }
    }

    fun toggleReaderOverlay() {
        _uiState.update { cur ->
            val next = !cur.showOverlay
            cur.copy(
                showOverlay = next,
                showFormattingSheet = if (next) cur.showFormattingSheet else false,
                confirmAction = if (next) cur.confirmAction else ConfirmAction.NONE,
                selectedLinkUrl = null,
            )
        }
        sessionController.notifyReaderVisibilityChanged(_uiState.value)
    }

    fun hideReaderOverlay() {
        _uiState.update {
            it.copy(
                showOverlay = false,
                showFormattingSheet = false,
                confirmAction = ConfirmAction.NONE,
                selectedLinkUrl = null,
            )
        }
        sessionController.notifyReaderVisibilityChanged(_uiState.value)
    }

    fun toggleFormattingSheet() {
        _uiState.update { cur ->
            cur.copy(
                showOverlay = true,
                showFormattingSheet = !cur.showFormattingSheet,
                confirmAction = ConfirmAction.NONE,
                selectedLinkUrl = null,
            )
        }
        sessionController.notifyReaderVisibilityChanged(_uiState.value)
    }

    fun openLinkActionSheet(rawUrl: String) {
        val normalized = resolveExternalHttpUrl(rawUrl) ?: return
        _uiState.update {
            it.copy(
                selectedLinkUrl = normalized,
                showOverlay = false,
                showFormattingSheet = false,
                confirmAction = ConfirmAction.NONE,
            )
        }
        sessionController.notifyReaderVisibilityChanged(_uiState.value)
    }

    fun dismissLinkActionSheet() {
        _uiState.update { it.copy(selectedLinkUrl = null) }
        sessionController.notifyReaderVisibilityChanged(_uiState.value)
    }

    fun showReaderToast(message: String) {
        readerToastJob?.cancel()
        _uiState.update { it.copy(readerToastMessage = message) }
        readerToastJob = viewModelScope.launch {
            delay(READER_TOAST_DURATION_MS)
            _uiState.update { cur ->
                if (cur.readerToastMessage == message) cur.copy(readerToastMessage = null) else cur
            }
        }
    }

    fun dismissReaderToast() {
        readerToastJob?.cancel()
        readerToastJob = null
        if (_uiState.value.readerToastMessage != null) {
            _uiState.update { it.copy(readerToastMessage = null) }
        }
    }

    fun saveLinkUrlToLater(rawUrl: String) {
        val laterAccountId = accountStore.bindingFor(TabSlot.LATER)
        val laterAccount = laterAccountId?.let(accountStore::accountFor)
        if (laterAccount == null) {
            _uiState.update { it.copy(selectedLinkUrl = null) }
            sessionController.notifyReaderVisibilityChanged(_uiState.value)
            showReaderToast(UNCONFIGURED_LATER_TOAST)
            return
        }
        val laterCaps = backendRegistry.capabilitiesFor(laterAccount, TabSlot.LATER)
        if (!laterCaps.supportsSaveUrl) {
            _uiState.update { it.copy(selectedLinkUrl = null) }
            sessionController.notifyReaderVisibilityChanged(_uiState.value)
            showReaderToast("${laterAccount.provider.displayName} does not support saving URLs.")
            return
        }
        val normalized = resolveExternalHttpUrl(rawUrl)
        if (normalized == null) {
            _uiState.update { it.copy(selectedLinkUrl = null) }
            sessionController.notifyReaderVisibilityChanged(_uiState.value)
            return
        }
        _uiState.update { it.copy(selectedLinkUrl = null) }
        sessionController.notifyReaderVisibilityChanged(_uiState.value)
        showReaderToast("Saved to Later")
        (appScope ?: viewModelScope).launch {
            syncCoordinator.saveExternalUrlToLater(normalized)
        }
    }

    fun requestConfirmAction(action: ConfirmAction? = null) {
        val doc = _uiState.value.activeDoc ?: return
        if ((doc.isDoneBook && action == ConfirmAction.FINISH_BOOK) ||
            (!doc.isDoneBook && action == ConfirmAction.READ_BOOK_AGAIN)
        ) {
            return
        }
        val resolved = action ?: defaultConfirmActionFor(doc)
        if (resolved == ConfirmAction.NONE) return
        _uiState.update {
            it.copy(
                confirmAction = resolved,
                showFormattingSheet = false,
                selectedLinkUrl = null,
            )
        }
    }

    fun cancelConfirmAction() {
        _uiState.update { it.copy(confirmAction = ConfirmAction.NONE) }
    }

    fun confirmPendingAction() {
        val state = _uiState.value
        val doc = state.activeDoc ?: return
        val action = state.confirmAction.takeIf { it != ConfirmAction.NONE } ?: defaultConfirmActionFor(doc)
        if (action == ConfirmAction.NONE ||
            (action == ConfirmAction.FINISH_BOOK && doc.isDoneBook) ||
            (action == ConfirmAction.READ_BOOK_AGAIN && !doc.isDoneBook)
        ) {
            return
        }
        if (action == ConfirmAction.READ_BOOK_AGAIN) {
            restartActiveFinishedBook(doc)
            return
        }
        if (action == ConfirmAction.FINISH_BOOK && preferences.lastReadBookIdFlow.value == doc.id) {
            preferences.setLastReadBookId(null)
        }
        cancelReaderJobsAndCaches()
        resetReaderToHomeState { homeState ->
            if (action == ConfirmAction.FINISH_BOOK) {
                val updatedBooks = homeState.books.map { existing ->
                    if (existing.id == doc.id) {
                        existing.copy(
                            location = DocumentLocations.ARCHIVE,
                            shelf = BookStatus.FINISHED.mcpShelf,
                            readingProgress = 1f,
                        )
                    } else {
                        existing
                    }
                }
                homeState.copy(lastReadBookId = preferences.lastReadBookIdFlow.value)
                    .withOrganizedBooks(updatedBooks)
            } else {
                homeState
            }
        }

        viewModelScope.launch {
            when (action) {
                ConfirmAction.ARCHIVE_ARTICLE -> syncCoordinator.archiveArticle(doc.id)
                ConfirmAction.MOVE_TO_LATER -> syncCoordinator.moveArticleToLater(doc.id)
                ConfirmAction.FINISH_BOOK -> syncCoordinator.markBookFinished(doc.id)
                ConfirmAction.READ_BOOK_AGAIN,
                ConfirmAction.NONE,
                -> Unit
            }
            val currentRoute = _uiState.value.route
            if (currentRoute == AppRoute.Settings || currentRoute == AppRoute.DevSettings) {
                refreshStorageStats()
            }
        }
    }

    private fun restartActiveFinishedBook(doc: ReaderDocumentEntity) {
        val wasPaginating = paginateJob?.isActive == true
        paginateJob?.cancel()
        paginateJob = null
        lastPaginationRequestKey = null
        sessionController.cancelTimersAndPace()
        anchoredCharOffset = 0
        preferences.setLastReadBookId(doc.id)
        val now = nowMs()
        val restartedDoc = doc.copy(
            location = DocumentLocations.LATER,
            shelf = "currently_reading",
            readingProgress = 0f,
            lastReadAtMs = now,
            sortTimestampMs = maxOf(now, doc.addedAtMs),
        )
        _uiState.update { cur ->
            if (cur.activeDoc?.id != doc.id) {
                cur
            } else {
                cur.copy(
                    activeDoc = restartedDoc,
                    lastReadBookId = doc.id,
                    currentReaderPage = 0,
                    anchoredProgress = 0f,
                    showOverlay = false,
                    showFormattingSheet = false,
                    confirmAction = ConfirmAction.NONE,
                    selectedLinkUrl = null,
                ).withOrganizedBooks().withResolvedReaderModes()
            }
        }
        val updatedState = _uiState.value
        if (wasPaginating || updatedState.paginatedDocument == null) {
            repaginateLastViewportIfOpen()
        }
        sessionController.ensureBookSessionActive(updatedState)
        val paginated = updatedState.paginatedDocument
        if (paginated != null && updatedState.activeDoc?.id == doc.id) {
            sessionController.onPaginationDisplayed(
                parsedDocId = doc.id,
                activeDoc = updatedState.activeDoc,
                resolvedPage = 0,
                spreadChars = spreadCharCount(paginated, 0, updatedState.isEffectiveDualPane),
                state = updatedState,
            )
        } else {
            sessionController.notifyReaderVisibilityChanged(updatedState)
        }
        viewModelScope.launch {
            syncCoordinator.restartFinishedBook(doc.id)
        }
    }

    fun toggleActiveDocumentFavorite() {
        val doc = _uiState.value.activeDoc ?: return
        val nextFavorite = favoriteMutationQueue.enqueueToggle(doc) { docId, latestDoc ->
            _uiState.update { cur ->
                val active = cur.activeDoc
                if (active == null || active.id != docId) {
                    cur
                } else {
                    cur.copy(activeDoc = mergeLoadedActiveDoc(active, latestDoc))
                }
            }
        }
        _uiState.update { cur ->
            val active = cur.activeDoc
            if (active == null || active.id != doc.id) {
                cur
            } else {
                cur.copy(
                    activeDoc = active.copy(isFavorite = nextFavorite),
                )
            }
        }
    }

    fun saveActiveFeedArticleToLater() {
        val doc = _uiState.value.activeDoc ?: return
        if (!doc.isFeed) return
        val laterAccountId = accountStore.bindingFor(TabSlot.LATER)
        val laterAccount = laterAccountId?.let(accountStore::accountFor)
        if (laterAccount == null) {
            _uiState.update {
                it.copy(
                    showOverlay = false,
                    showFormattingSheet = false,
                    confirmAction = ConfirmAction.NONE,
                    selectedLinkUrl = null,
                )
            }
            sessionController.notifyReaderVisibilityChanged(_uiState.value)
            showReaderToast(UNCONFIGURED_LATER_TOAST)
            return
        }

        val laterCaps = backendRegistry.capabilitiesFor(laterAccount, TabSlot.LATER)
        val sameAccountInPlace = doc.accountId == laterAccount.id.value && laterCaps.canMoveFromFeedInPlace
        if (sameAccountInPlace) {
            val sessionSeen = feedSeenController.removeFromSessionSeen(doc.id, alsoUnsuppress = false)
            _uiState.update { cur ->
                if (cur.activeDoc?.id != doc.id) {
                    cur.copy(sessionSeenIds = sessionSeen)
                } else {
                    val updatedDoc = doc.copy(
                        tabSlot = TabSlot.LATER.name,
                        providerId = laterAccount.provider.id,
                        accountId = laterAccount.id.value,
                        location = DocumentLocations.LATER,
                        isSeen = true,
                    )
                    cur.copy(
                        activeDoc = updatedDoc,
                        showOverlay = false,
                        showFormattingSheet = false,
                        confirmAction = ConfirmAction.NONE,
                        selectedLinkUrl = null,
                        sessionSeenIds = sessionSeen,
                    ).withResolvedReaderModes()
                }
            }
            sessionController.notifyReaderVisibilityChanged(_uiState.value)
            showReaderToast("Saved to Later")
            (appScope ?: viewModelScope).launch {
                syncCoordinator.moveArticleToLater(doc.id)
            }
        } else {
            if (!laterCaps.supportsSaveUrl) {
                _uiState.update {
                    it.copy(
                        showOverlay = false,
                        showFormattingSheet = false,
                        confirmAction = ConfirmAction.NONE,
                        selectedLinkUrl = null,
                    )
                }
                sessionController.notifyReaderVisibilityChanged(_uiState.value)
                showReaderToast("${laterAccount.provider.displayName} does not support saving URLs.")
                return
            }
            val targetUrl = resolveExternalHttpUrl(doc.sourceUrl)
            if (targetUrl == null) {
                _uiState.update {
                    it.copy(
                        showOverlay = false,
                        showFormattingSheet = false,
                        confirmAction = ConfirmAction.NONE,
                        selectedLinkUrl = null,
                    )
                }
                sessionController.notifyReaderVisibilityChanged(_uiState.value)
                showReaderToast("No article URL available to save.")
                return
            }
            val sessionSeen = if (!doc.isSeen) {
                feedSeenController.markSingleArticleSeenOnOpen(doc.id)
            } else {
                feedSeenController.sessionSeenIdsFlow.value
            }
            _uiState.update { cur ->
                if (cur.activeDoc?.id != doc.id) {
                    cur.copy(sessionSeenIds = sessionSeen)
                } else {
                    val updatedDoc = if (!doc.isSeen) doc.copy(isSeen = true) else doc
                    cur.copy(
                        activeDoc = updatedDoc,
                        showOverlay = false,
                        showFormattingSheet = false,
                        confirmAction = ConfirmAction.NONE,
                        selectedLinkUrl = null,
                        sessionSeenIds = sessionSeen,
                    )
                }
            }
            sessionController.notifyReaderVisibilityChanged(_uiState.value)
            showReaderToast("Saved to Later")
            (appScope ?: viewModelScope).launch {
                syncCoordinator.saveExternalUrlToLater(targetUrl)
            }
        }
    }

    fun fetchFullArticleForActiveDoc() {
        val doc = _uiState.value.activeDoc ?: return
        if (doc.isBook || _uiState.value.isFetchingFullArticle) return
        val prevProgress = _uiState.value.anchoredProgress
        fetchFullArticleJob?.cancel()
        fetchFullArticleJob = viewModelScope.launch {
            _uiState.update { it.copy(isFetchingFullArticle = true) }
            showReaderToast("Fetching full article…")
            try {
                val updatedEntity = try {
                    syncCoordinator.fetchAndStoreFullArticle(doc.id)
                } catch (err: CancellationException) {
                    throw err
                } catch (_: Throwable) {
                    null
                }
                if (updatedEntity != null && _uiState.value.activeDoc?.id == doc.id) {
                    val parsed = try {
                        downloadManager.loadParsedDocument(
                            doc = updatedEntity,
                            readingCharsPerMinute = preferences.readingCharsPerMinute(updatedEntity.footerItemType()),
                        )
                    } catch (err: CancellationException) {
                        throw err
                    } catch (_: Throwable) {
                        null
                    }
                    if (parsed != null && _uiState.value.activeDoc?.id == doc.id) {
                        anchoredCharOffset = null
                        _uiState.update { cur ->
                            if (cur.activeDoc?.id != doc.id) {
                                cur
                            } else {
                                cur.copy(
                                    activeDoc = mergeLoadedActiveDoc(cur.activeDoc, updatedEntity),
                                    parsedDocument = parsed,
                                    anchoredProgress = prevProgress,
                                    isFetchingFullArticle = false,
                                )
                            }
                        }
                        repaginateLastViewportIfOpen()
                        showReaderToast("Full article loaded")
                    } else if (_uiState.value.activeDoc?.id == doc.id) {
                        showReaderToast("Unable to load full article.")
                    }
                } else if (_uiState.value.activeDoc?.id == doc.id) {
                    showReaderToast("Unable to fetch full article.")
                }
            } finally {
                _uiState.update { it.copy(isFetchingFullArticle = false) }
            }
        }
    }

    fun markActiveFeedArticleUnseen() {
        val doc = _uiState.value.activeDoc ?: return
        if (!doc.isFeed) return
        cancelReaderJobsAndCaches()
        sessionController.onFeedArticleMarkedUnseen()
        val sessionSeen = feedSeenController.removeFromSessionSeen(doc.id, alsoUnsuppress = true)
        resetReaderToHomeState { it.copy(sessionSeenIds = sessionSeen) }
        viewModelScope.launch {
            syncCoordinator.markArticleUnseen(doc.id)
        }
    }

    fun closeReaderToHome() {
        cancelReaderJobsAndCaches()

        val state = _uiState.value
        val doc = state.activeDoc
        val progress = state.anchoredProgress

        if (doc != null && doc.isBook && !doc.isDoneBook) {
            val now = nowMs()
            val clampedProgress = progress.coerceIn(0f, 1f)
            val resolvedLastReadId = preferences.lastReadBookIdFlow.value
            val preserveReadingShelf = doc.resolvedBookStatus == BookStatus.READING
            resetReaderToHomeState { homeState ->
                val updatedBooks = homeState.books.map { existing ->
                    if (existing.id == doc.id) {
                        existing.copy(
                            location = doc.location,
                            readingProgress = clampedProgress,
                            lastReadAtMs = maxOf(existing.lastReadAtMs, doc.lastReadAtMs, now),
                            sortTimestampMs = maxOf(existing.sortTimestampMs, doc.sortTimestampMs, now),
                            shelf = if (preserveReadingShelf) BookStatus.READING.mcpShelf else doc.shelf,
                        )
                    } else {
                        existing
                    }
                }
                homeState.copy(lastReadBookId = resolvedLastReadId).withOrganizedBooks(updatedBooks)
            }
        } else {
            resetReaderToHomeState()
        }
        sessionController.closeDocumentSessionAndFlush(doc, progress)
    }

    private fun resetReaderToHomeState(
        transform: (ReaderUiState) -> ReaderUiState = { it },
    ) {
        val pendingSnap = deferredLibrarySnapshot
        deferredLibrarySnapshot = null
        _uiState.update { cur ->
            val reset = cur.copy(
                route = AppRoute.Home,
                activeDoc = null,
                parsedDocument = null,
                paginatedDocument = null,
                showOverlay = false,
                showFormattingSheet = false,
                confirmAction = ConfirmAction.NONE,
                selectedLinkUrl = null,
                isLoadingDocument = false,
                isDownloadingDocument = false,
                documentLoadError = null,
            ).withResolvedReaderModes()
            val withShelves = if (pendingSnap != null) {
                applyLibrarySnapshot(reset, pendingSnap, updatedActiveDoc = null)
            } else {
                reset
            }
            transform(withShelves)
        }
    }

    private fun cancelReaderJobsAndCaches() {
        sessionController.cancelTimersAndPace()
        loadDocumentJob?.cancel()
        reloadImagesJob?.cancel()
        paginateJob?.cancel()
        fetchFullArticleJob?.cancel()
        fetchFullArticleJob = null
        lastViewportSpec = null
        lastPaginationRequestKey = null
        anchoredCharOffset = null
        autoPromotedDocId = null
        pageLayoutEngine.clearCache()
    }

    fun openToc() {
        val doc = _uiState.value.activeDoc ?: return
        if (!doc.isBook) return
        _uiState.update {
            it.copy(
                route = AppRoute.Toc(doc.id),
                showFormattingSheet = false,
                confirmAction = ConfirmAction.NONE,
                selectedLinkUrl = null,
            )
        }
        sessionController.notifyReaderVisibilityChanged(_uiState.value)
    }

    fun setTocPage(page: Int) {
        _uiState.update { cur ->
            val maxPage = (cur.tocTotalPages - 1).coerceAtLeast(0)
            cur.copy(tocPage = page.coerceIn(0, maxPage))
        }
    }

    fun setTocTotalPages(totalPages: Int) {
        val safe = totalPages.coerceAtLeast(1)
        _uiState.update { cur ->
            cur.copy(
                tocTotalPages = safe,
                tocPage = cur.tocPage.coerceIn(0, safe - 1),
            )
        }
    }

    fun jumpToTocEntry(entry: TocEntry) {
        val state = _uiState.value
        val docId = state.activeDoc?.id ?: return
        val paginated = state.paginatedDocument
        val globalOffset = state.parsedDocument?.globalCharOffset(entry.blockIndex, entry.charOffset)
            ?: entry.charOffset
        anchoredCharOffset = globalOffset
        val targetPage = paginated?.pageIndexForCharOffset(globalOffset) ?: 0
        _uiState.update {
            it.copy(
                route = AppRoute.Reader(docId),
                showOverlay = false,
                showFormattingSheet = false,
                confirmAction = ConfirmAction.NONE,
            )
        }
        sessionController.ensureBookSessionActive(_uiState.value)
        if (paginated != null) {
            goToReaderPageInternal(
                pageIndex = targetPage,
                recordPaceSample = false,
                explicitCharOffset = globalOffset,
            )
        } else {
            sessionController.notifyReaderVisibilityChanged(_uiState.value)
        }
    }

    fun openSettings() {
        refreshStorageStats()
        _uiState.update { it.copy(route = AppRoute.Settings) }
    }

    fun openUiFontPicker() {
        _uiState.update { it.copy(route = AppRoute.UiFontPicker) }
    }

    fun openDevSettings() {
        refreshStorageStats()
        _uiState.update { it.copy(route = AppRoute.DevSettings) }
    }

    fun navigateBack() {
        val state = _uiState.value
        when (val r = state.route) {
            AppRoute.Home -> when {
                state.selectedBookForDetails != null -> closeBookDetails()
                state.showBooksSortSheet -> setBooksSortSheetVisible(false)
                state.selectedTab == HomeTab.BOOKS && state.openedSeriesKey != null -> closeSeriesStack()
                else -> Unit
            }
            AppRoute.Settings -> _uiState.update { it.copy(route = AppRoute.Home) }
            AppRoute.Accounts -> _uiState.update { it.copy(route = AppRoute.Settings) }
            is AppRoute.ConnectSource -> {
                val dest = if (r.returnToAccounts) AppRoute.Accounts else AppRoute.Home
                _uiState.update { it.copy(route = dest, connectSourceState = null) }
            }
            AppRoute.UiFontPicker -> _uiState.update { it.copy(route = AppRoute.Settings) }
            AppRoute.DevSettings -> _uiState.update { it.copy(route = AppRoute.Settings) }
            is AppRoute.Toc -> {
                _uiState.update {
                    it.copy(
                        route = AppRoute.Reader(r.docId),
                        showOverlay = false,
                        showFormattingSheet = false,
                    )
                }
                sessionController.ensureBookSessionActive(_uiState.value)
                sessionController.notifyReaderVisibilityChanged(_uiState.value)
            }
            is AppRoute.Reader -> {
                when {
                    state.selectedLinkUrl != null -> dismissLinkActionSheet()
                    state.confirmAction != ConfirmAction.NONE -> cancelConfirmAction()
                    state.showFormattingSheet -> _uiState.update { it.copy(showFormattingSheet = false) }
                    state.showOverlay -> hideReaderOverlay()
                    else -> closeReaderToHome()
                }
            }
        }
    }

    fun onVolumeUpPressed(): Boolean {
        val state = _uiState.value
        return when (state.route) {
            AppRoute.Home -> {
                if (!state.isTabConfigured(state.selectedTab.toTabSlot())) {
                    false
                } else {
                    stepActiveHomePage(-1)
                    true
                }
            }
            is AppRoute.Reader -> {
                if (state.selectedLinkUrl != null) {
                    dismissLinkActionSheet()
                } else {
                    prevReaderPage()
                }
                true
            }
            is AppRoute.Toc -> {
                setTocPage(state.tocPage - 1)
                true
            }
            else -> false
        }
    }

    fun onVolumeDownPressed(): Boolean {
        val state = _uiState.value
        return when (state.route) {
            AppRoute.Home -> {
                if (!state.isTabConfigured(state.selectedTab.toTabSlot())) {
                    false
                } else {
                    stepActiveHomePage(+1)
                    true
                }
            }
            is AppRoute.Reader -> {
                if (state.selectedLinkUrl != null) {
                    dismissLinkActionSheet()
                } else {
                    nextReaderPage()
                }
                true
            }
            is AppRoute.Toc -> {
                setTocPage(state.tocPage + 1)
                true
            }
            else -> false
        }
    }

    fun onScreenInteractiveChanged(interactive: Boolean) {
        _uiState.update { it.copy(isScreenInteractive = interactive) }
        sessionController.onScreenInteractiveChanged(interactive) { _uiState.value }
    }

    fun onForegroundStart() {
        sessionController.onForegroundStart(_uiState.value)
        syncIfCooldownElapsed(flushOutboxWhenSkipped = true)
    }

    private fun syncIfCooldownElapsed(flushOutboxWhenSkipped: Boolean) {
        if (!accountStore.hasAnyConfiguredTab()) return
        val now = nowMs()
        if (lastForegroundSyncAttemptMs == 0L || now - lastForegroundSyncAttemptMs >= FOREGROUND_SYNC_COOLDOWN_MS) {
            syncNow(
                forceFull = false,
                reconcileBooksCatalog = _uiState.value.selectedTab == HomeTab.BOOKS,
            )
        } else if (flushOutboxWhenSkipped) {
            viewModelScope.launch {
                syncCoordinator.flushOutbox()
            }
        }
    }

    fun onBackgroundStop() {
        val flushedBySession = sessionController.onBackgroundStop(_uiState.value)
        feedSeenController.cancelFlushTimerAndFlushPendingIfNeeded(alreadyFlushingOutbox = flushedBySession)
    }

    fun setNightModeSetting(setting: NightModeSetting) = preferences.setNightModeSetting(setting)
    fun setDarkAppIcon(darkIcon: Boolean) = preferences.setDarkAppIcon(darkIcon)
    fun setLauncherIconStyle(style: LauncherIconStyle) = preferences.setLauncherIconStyle(style)
    fun setLightColorTheme(theme: LightColorTheme) = preferences.setLightColorTheme(theme)
    fun setDarkColorTheme(theme: DarkColorTheme) = preferences.setDarkColorTheme(theme)
    fun setUiFontSelection(selection: EInkFontSelection) = preferences.setUiFontSelection(selection)
    fun setReadingFontSelection(selection: EInkFontSelection) =
        appearanceCoordinator.setReadingFontSelection(_uiState.value, selection)
    fun setReadingFontSelection(tabKey: HomeTabKey, selection: EInkFontSelection) =
        appearanceCoordinator.setReadingFontSelection(tabKey, selection)
    fun selectCustomFontFolder(treeUri: Uri) =
        appearanceCoordinator.selectCustomFontFolder(viewModelScope, treeUri)
    fun rescanCustomFontFolder() =
        appearanceCoordinator.rescanCustomFontFolder(viewModelScope)
    fun clearCustomFontFolder() =
        appearanceCoordinator.clearCustomFontFolder(viewModelScope)
    fun setWifiOnlyDownloads(wifiOnly: Boolean) = preferences.setWifiOnlyDownloads(wifiOnly)
    fun setPostSessionsToFeed(postToFeed: Boolean) = preferences.setPostSessionsToFeed(postToFeed)
    fun setFontFamily(family: ReaderFontFamily) = preferences.setFontFamily(family)
    fun setFontSizeSp(sizeSp: Int) = preferences.setFontSizeSp(_uiState.value.activeConfigBucket, sizeSp)
    fun setLineHeightMultiplier(multiplier: Float) =
        preferences.setLineHeightMultiplier(_uiState.value.activeConfigBucket, multiplier)
    fun setHorizontalMarginDp(marginDp: Int) =
        preferences.setHorizontalMarginDp(_uiState.value.activeConfigBucket, marginDp)
    fun setVerticalMarginDp(marginDp: Int) =
        preferences.setVerticalMarginDp(_uiState.value.activeConfigBucket, marginDp)
    fun setJustified(justified: Boolean) = preferences.setJustified(_uiState.value.activeConfigBucket, justified)
    fun setDualPane(enabled: Boolean) = preferences.setDualPane(_uiState.value.activeConfigBucket, enabled)
    fun setKompaktPreviewMode(mode: KompaktPreviewMode) = preferences.setKompaktPreviewMode(mode)
    fun setCutoutOverlayMode(mode: CutoutOverlayMode) = preferences.setCutoutOverlayMode(mode)

    fun setNonEInkMode(enabled: Boolean) {
        if (appearanceCoordinator.setNonEInkMode(enabled)) {
            _uiState.update { cur ->
                cur.copy(
                    nonEInkMode = enabled,
                    selectedLinkUrl = if (enabled) null else cur.selectedLinkUrl,
                )
            }
            sessionController.notifyReaderVisibilityChanged(_uiState.value)
            repaginateLastViewportIfOpen()
            reloadActiveDocumentImagesIfOpen()
        }
    }

    private fun repaginateLastViewportIfOpen() {
        if (_uiState.value.parsedDocument == null) return
        val spec = lastViewportSpec ?: return
        paginateReaderViewport(
            viewportWidthPx = spec.widthPx,
            viewportHeightPx = spec.heightPx,
            density = spec.density,
            scaledDensity = spec.scaledDensity,
            footerReservePx = spec.footerReservePx,
            cutoutInsets = spec.cutoutInsets,
        )
    }

    private fun reloadActiveDocumentImagesIfOpen() {
        val doc = _uiState.value.activeDoc ?: return
        if (_uiState.value.parsedDocument == null) return
        reloadImagesJob?.cancel()
        reloadImagesJob = viewModelScope.launch {
            if (!doc.isBook) {
                runCatching { downloadManager.backfillMissingInlineImages(doc) }
                    .onFailure { if (it is CancellationException) throw it }
            }
            val refreshed = runCatching {
                downloadManager.loadParsedDocument(
                    doc = doc,
                    readingCharsPerMinute = preferences.readingCharsPerMinute(doc.footerItemType()),
                )
            }
                .onFailure { if (it is CancellationException) throw it }
                .getOrNull() ?: return@launch
            if (_uiState.value.activeDoc?.id == doc.id) {
                _uiState.update { cur ->
                    if (cur.activeDoc?.id != doc.id) cur else cur.copy(parsedDocument = refreshed)
                }
                repaginateLastViewportIfOpen()
            }
        }
    }

    fun refreshStorageStats() {
        viewModelScope.launch {
            val stats = downloadManager.computeStorageStats()
            _uiState.update { it.copy(storageStats = stats) }
        }
    }

    fun clearUnpinnedCache() {
        viewModelScope.launch {
            syncCoordinator.clearUnpinnedCache()
            refreshStorageStats()
        }
    }

    private fun evictDeletedBookFromUiState(docId: String) {
        if (preferences.lastReadBookIdFlow.value == docId) {
            preferences.setLastReadBookId(null)
        }
        deferredLibrarySnapshot?.let { snap ->
            deferredLibrarySnapshot = snap.copy(
                books = snap.books.filterNot { it.id == docId },
                downloads = snap.downloads - docId,
            )
        }
        _uiState.update { cur ->
            val updatedBooks = cur.books.filterNot { it.id == docId }
            val clearedDetails = if (cur.selectedBookForDetails?.id == docId) null else cur.selectedBookForDetails
            val nextLastReadId = if (cur.lastReadBookId == docId) null else cur.lastReadBookId
            cur.copy(
                selectedBookForDetails = clearedDetails,
                activeDownloads = cur.activeDownloads - docId,
                lastReadBookId = nextLastReadId,
            ).withOrganizedBooks(updatedBooks)
        }
    }

    private fun ReaderUiState.withOrganizedBooks(
        books: List<ReaderDocumentEntity> = this.books,
    ): ReaderUiState {
        val shelfCounts = BookLibraryOrganizer.computeShelfCounts(
            books = books,
            stackSeries = bookStackSeries,
        )
        val organized = BookLibraryOrganizer.organize(
            books = books,
            shelf = bookShelfFilter,
            sortOption = bookSortOption,
            pinReadingFirst = bookPinReadingFirst,
            stackSeries = bookStackSeries,
        )
        val expanded = openedSeriesKey?.let { key ->
            BookLibraryOrganizer.expandSeries(books, key)
        }.orEmpty()
        val resolvedOpenedKey = if (openedSeriesKey != null && expanded.isEmpty()) null else openedSeriesKey
        val resolvedDetails = selectedBookForDetails?.let { selected ->
            books.firstOrNull { it.id == selected.id }
        }
        val resolvedContinueReading = BookLibraryOrganizer.resolveContinueReadingBook(
            books = books,
            lastReadBookId = lastReadBookId,
        )
        val pageSize = HomePaginationHelper.booksPageSize(bookViewMode)
        return copy(
            books = books,
            openedSeriesKey = resolvedOpenedKey,
            openedSeriesBooks = if (resolvedOpenedKey == null) emptyList() else expanded,
            organizedBooks = organized,
            bookShelfCounts = shelfCounts,
            continueReadingBook = resolvedContinueReading,
            selectedBookForDetails = resolvedDetails,
            booksPage = HomePaginationHelper.clampPage(booksPage, organized.size, pageSize),
            seriesBooksPage = if (resolvedOpenedKey == null) {
                0
            } else {
                HomePaginationHelper.clampPage(seriesBooksPage, expanded.size, pageSize)
            },
        )
    }

    private fun ReaderUiState.withResolvedReaderModes(
        footerModes: Map<HomeTabKey, ReaderFooterMetricMode> = preferences.footerMetricModesFlow.value,
        paginationModes: Map<HomeTabKey, Boolean> = preferences.readerPaginationEnabledFlow.value,
        readingRates: Map<HomeTabKey, Float> = preferences.readingCharsPerMinuteByTabFlow.value,
        readingFonts: Map<HomeTabKey, EInkFontSelection> = preferences.readingFontSelectionsFlow.value,
        customFontGeneration: Long = this.customFontGeneration,
        userFonts: List<EInkFontFamily> = this.userFonts,
    ): ReaderUiState = appearanceCoordinator.applyResolvedReaderModes(
        state = this,
        footerModes = footerModes,
        paginationModes = paginationModes,
        readingRates = readingRates,
        readingFonts = readingFonts,
        customFontGeneration = customFontGeneration,
        userFonts = userFonts,
    )

    fun peekCachedCoverBitmap(docId: String): Bitmap? =
        artworkRepository.peekCachedBitmapOrNull(docId)

    fun peekLocalFileBitmap(filePath: String): Bitmap? =
        artworkRepository.peekLocalFileBitmap(filePath)

    suspend fun loadCoverBitmap(doc: ReaderDocumentEntity): Bitmap? =
        artworkRepository.getCoverBitmap(
            cacheKey = doc.id,
            remoteUrl = doc.coverUrl,
            localCoverPath = doc.localCoverPath,
        )

    suspend fun loadInlineImageBitmap(localPath: String): Bitmap? =
        artworkRepository.decodeLocalFileBitmap(localPath)

    suspend fun loadAnimatedMediaFile(src: String, localPath: String?): File? =
        downloadManager.getOrFetchAnimatedMediaFile(src, localPath)

    override fun onCleared() {
        sessionController.onCleared(_uiState.value)
        super.onCleared()
    }

    private fun pageCharCount(
        paginated: PaginatedDocument,
        pageIndex: Int,
    ): Int {
        val page = paginated.pages.getOrNull(pageIndex) ?: return 0
        return (page.endCharOffset - page.startCharOffset).coerceAtLeast(0)
    }

    private fun spreadCharCount(
        paginated: PaginatedDocument,
        pageIndex: Int,
        dualPane: Boolean,
    ): Int {
        val leftChars = pageCharCount(paginated, pageIndex)
        if (!dualPane) return leftChars
        return leftChars + pageCharCount(paginated, pageIndex + 1)
    }

    private fun mergeLoadedActiveDoc(
        currentActive: ReaderDocumentEntity?,
        loaded: ReaderDocumentEntity,
    ): ReaderDocumentEntity {
        val resolved = when {
            currentActive != null &&
                currentActive.id == loaded.id &&
                currentActive.location == DocumentLocations.LATER &&
                loaded.isFeed -> {
                loaded.copy(location = DocumentLocations.LATER, isSeen = true)
            }
            currentActive != null &&
                currentActive.id == loaded.id &&
                !currentActive.isDoneBook &&
                loaded.isDoneBook -> {
                loaded.copy(
                    location = DocumentLocations.LATER,
                    shelf = currentActive.shelf ?: "currently_reading",
                    readingProgress = currentActive.readingProgress,
                )
            }
            else -> loaded
        }
        return favoriteMutationQueue.applyOverrideIfActive(resolved)
    }

    private fun isOnlyProgressTimestampChange(
        a: ReaderDocumentEntity,
        b: ReaderDocumentEntity,
    ): Boolean = a == b.copy(
        readingProgress = a.readingProgress,
        lastReadAtMs = a.lastReadAtMs,
        sortTimestampMs = a.sortTimestampMs,
    )

    private fun defaultConfirmActionFor(doc: ReaderDocumentEntity): ConfirmAction = when {
        doc.isDoneBook -> ConfirmAction.READ_BOOK_AGAIN
        doc.isBook -> ConfirmAction.FINISH_BOOK
        doc.isArchived -> ConfirmAction.MOVE_TO_LATER
        else -> ConfirmAction.ARCHIVE_ARTICLE
    }

    fun getHomeScrollPosition(slice: HomeSlice): HomeScrollPosition =
        homeScrollPositions[slice] ?: HomeScrollPosition.ZERO

    fun getHomeScrollGeneration(slice: HomeSlice): Int =
        homeScrollGenerations[slice] ?: 0

    fun saveHomeScrollPosition(
        slice: HomeSlice,
        firstVisibleItemIndex: Int,
        firstVisibleItemScrollOffset: Int,
        generation: Int,
    ) {
        val currentGen = homeScrollGenerations[slice] ?: 0
        if (generation != currentGen) return
        homeScrollPositions[slice] = HomeScrollPosition(
            firstVisibleItemIndex = firstVisibleItemIndex.coerceAtLeast(0),
            firstVisibleItemScrollOffset = firstVisibleItemScrollOffset.coerceAtLeast(0),
        )
    }

    private fun resetHomeScrollPosition(slice: HomeSlice): Int {
        homeScrollPositions.remove(slice)
        val nextGen = (homeScrollGenerations[slice] ?: 0) + 1
        homeScrollGenerations[slice] = nextGen
        return nextGen
    }

    private fun resetSeriesScrollIfOpen(openedSeriesKey: String?, fallbackGen: Int): Int =
        if (openedSeriesKey != null) resetHomeScrollPosition(HomeSlice.BOOKS_SERIES) else fallbackGen

    private fun zeroScrollOffsetKeepingIndex(slice: HomeSlice): Int? {
        val existing = homeScrollPositions[slice] ?: return null
        homeScrollPositions[slice] = existing.copy(firstVisibleItemScrollOffset = 0)
        val nextGen = (homeScrollGenerations[slice] ?: 0) + 1
        homeScrollGenerations[slice] = nextGen
        return nextGen
    }

    private fun clearFeedSessionSeenAndFlush(flushOutbox: Boolean = true) {
        feedSeenController.clearSessionSeenAndFlush(flushOutbox = flushOutbox) {
            val nextGen = resetHomeScrollPosition(HomeSlice.FEED_UNSEEN)
            _uiState.update {
                it.copy(
                    feedUnseenPage = 0,
                    sessionSeenIds = emptySet(),
                    feedUnseenScrollResetGeneration = nextGen,
                )
            }
        }
    }

    private data class FeedPartitionSnapshot(
        val feedDocs: List<ReaderDocumentEntity>,
        val feedUnseen: List<ReaderDocumentEntity>,
        val feedSeen: List<ReaderDocumentEntity>,
        val sessionSeenIds: Set<String>,
    )

    private data class LibrarySnapshot(
        val feedPartition: FeedPartitionSnapshot,
        val later: List<ReaderDocumentEntity>,
        val archive: List<ReaderDocumentEntity>,
        val books: List<ReaderDocumentEntity>,
        val downloads: Set<String>,
        val syncing: Boolean,
    )

    class Factory(
        private val container: AppContainer,
    ) : ViewModelProvider.Factory {
        @Suppress("UNCHECKED_CAST")
        override fun <T : ViewModel> create(modelClass: Class<T>): T {
            return ReaderViewModel(
                accountStore = container.accountStore,
                backendRegistry = container.backendRegistry,
                outboxDao = container.outboxDao,
                preferences = container.appPreferences,
                documentDao = container.documentDao,
                syncCoordinator = container.syncCoordinator,
                downloadManager = container.contentDownloadManager,
                artworkRepository = container.artworkRepository,
                sessionTracker = container.sessionTracker,
                pageLayoutEngine = container.pageLayoutEngine,
                appScope = container.appScope,
                readingPaceTracker = container.readingPaceTracker,
                customFontStore = container.customFontStore,
                isCoreReadyFlow = container.isCoreReadyFlow,
            ) as T
        }

        companion object {
            fun fromContainer(container: AppContainer): Factory = Factory(container)
        }
    }

    companion object {
        const val ARTICLES_PER_PAGE = HomePaginationHelper.ARTICLES_PER_PAGE
        const val BOOKS_PER_PAGE = HomePaginationHelper.BOOKS_PER_PAGE
        const val BOOKS_LIST_PER_PAGE = HomePaginationHelper.BOOKS_LIST_PER_PAGE
        internal const val PROGRESS_PERSIST_DEBOUNCE_MS =
            ReaderSessionController.DEFAULT_PROGRESS_PERSIST_DEBOUNCE_MS
        private const val FEED_SEEN_FLUSH_DEBOUNCE_MS =
            FeedSeenController.DEFAULT_FLUSH_DEBOUNCE_MS
        private const val FOREGROUND_SYNC_COOLDOWN_MS = 5 * 60_000L
        private const val READER_TOAST_DURATION_MS = 2_500L
        internal const val UNCONFIGURED_LATER_TOAST =
            "Connect a Later source in the Later tab to save articles."

        fun homePageCount(itemCount: Int, pageSize: Int): Int =
            HomePaginationHelper.homePageCount(itemCount, pageSize)
    }
}

internal fun ReaderDocumentEntity.footerItemType(): HomeTabKey = when {
    isBook -> HomeTabKey.BOOKS
    isFeed -> HomeTabKey.FEED
    else -> HomeTabKey.LATER
}

internal fun ReaderDocumentEntity.updatesReadingPace(): Boolean =
    footerItemType() != HomeTabKey.FEED
