package com.epod.reader.ui

import android.graphics.Bitmap
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import com.epod.eink.preview.KompaktPreviewMode
import com.epod.eink.ui.theme.NightModeSetting
import com.epod.reader.AppContainer
import com.epod.reader.api.ReaderApi
import com.epod.reader.api.ReadwiseTags
import com.epod.reader.api.TokenStorage
import com.epod.reader.data.AppPreferences
import com.epod.reader.data.ContentDownloadManager
import com.epod.reader.data.DocumentKinds
import com.epod.reader.data.DocumentLocations
import com.epod.reader.data.HomeTabKey
import com.epod.reader.data.MonochromeArtworkRepository
import com.epod.reader.data.ReaderDocumentDao
import com.epod.reader.data.ReaderDocumentEntity
import com.epod.reader.data.ReadingPaceTracker
import com.epod.reader.data.ReadingSessionTracker
import com.epod.reader.data.StorageStats
import com.epod.reader.data.SyncCoordinator
import com.epod.reader.data.SyncProgress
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
    data object Login : AppRoute
    data object Home : AppRoute
    data class Reader(val docId: String) : AppRoute
    data class Toc(val docId: String) : AppRoute
    data object Settings : AppRoute
    data object DevSettings : AppRoute
}

enum class HomeTab {
    FEED,
    LATER,
    BOOKS,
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
}

data class LoginUiState(
    val isSubmitting: Boolean = false,
    val errorMessage: String? = null,
)

data class ReaderUiState(
    val isLoggedIn: Boolean = false,
    val route: AppRoute = AppRoute.Login,
    val loginState: LoginUiState = LoginUiState(),
    val selectedTab: HomeTab = HomeTab.FEED,
    val feedFilter: FeedFilter = FeedFilter.UNSEEN,
    val articleFilter: ArticleFilter = ArticleFilter.LATER,
    val feedUnseenPage: Int = 0,
    val feedSeenPage: Int = 0,
    val feedItemsPerPage: Int = HomePaginationHelper.FEED_ITEMS_PER_PAGE,
    val laterPage: Int = 0,
    val archivePage: Int = 0,
    val booksPage: Int = 0,
    val feedUnseenArticles: List<ReaderDocumentEntity> = emptyList(),
    val feedSeenArticles: List<ReaderDocumentEntity> = emptyList(),
    val sessionSeenIds: Set<String> = emptySet(),
    val laterArticles: List<ReaderDocumentEntity> = emptyList(),
    val archiveArticles: List<ReaderDocumentEntity> = emptyList(),
    val activeBooks: List<ReaderDocumentEntity> = emptyList(),
    val activeDownloads: Set<String> = emptySet(),
    val isSyncing: Boolean = false,
    val syncError: String? = null,
    val nightModeSetting: NightModeSetting = NightModeSetting.AUTO,
    val darkAppIcon: Boolean = false,
    val wifiOnlyDownloads: Boolean = true,
    val postSessionsToFeed: Boolean = false,
    val nonEInkMode: Boolean = false,
    val isScreenInteractive: Boolean = true,
    val kompaktPreviewMode: KompaktPreviewMode = KompaktPreviewMode.OFF,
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
    val tocPage: Int = 0,
    val tocTotalPages: Int = 1,
) {
    val isEffectiveReaderPaginated: Boolean
        get() = !nonEInkMode || readerPaginationEnabled

    val isEffectiveDualPane: Boolean
        get() = isEffectiveReaderPaginated && activeConfigBucket.supportsDualPane && formatting.dualPane

    val isPaginatedScreen: Boolean
        get() = when (route) {
            AppRoute.Home -> !nonEInkMode
            is AppRoute.Reader -> isEffectiveReaderPaginated
            is AppRoute.Toc -> true
            else -> false
        }

    val isImmersiveReader: Boolean
        get() = route is AppRoute.Reader

    val isStatusBarVisible: Boolean
        get() = route !is AppRoute.Reader || showOverlay

    fun readingCharsPerMinuteFor(itemType: HomeTabKey): Float =
        readingCharsPerMinuteByTab[itemType] ?: ReadingPaceTracker.DEFAULT_CHARS_PER_MINUTE
}

class ReaderViewModel(
    private val authStore: TokenStorage,
    private val readerApi: ReaderApi,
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
) : ViewModel() {

    private val initialLoggedIn = authStore.isLoggedIn
    private val initialTab = preferences.selectedHomeTabFlow.value.toHomeTab()
    private val _sessionSeenIds = MutableStateFlow<Set<String>>(emptySet())
    private val _uiState = MutableStateFlow(
        ReaderUiState(
            isLoggedIn = initialLoggedIn,
            route = if (initialLoggedIn) AppRoute.Home else AppRoute.Login,
            selectedTab = initialTab,
            nightModeSetting = preferences.nightModeSettingFlow.value,
            darkAppIcon = preferences.darkAppIconFlow.value,
            wifiOnlyDownloads = preferences.wifiOnlyDownloadsFlow.value,
            postSessionsToFeed = preferences.postSessionsToFeedFlow.value,
            nonEInkMode = preferences.nonEInkModeFlow.value,
            kompaktPreviewMode = preferences.kompaktPreviewModeFlow.value,
            activeConfigBucket = DisplayConfigBucket.COMPACT_PORTRAIT,
            formatting = preferences.formattingFor(DisplayConfigBucket.COMPACT_PORTRAIT),
            footerMetricMode = resolveFooterMetricMode(
                activeDoc = null,
                selectedTab = initialTab,
                modes = preferences.footerMetricModesFlow.value,
            ),
            readerPaginationEnabled = resolveReaderPaginationEnabled(
                activeDoc = null,
                selectedTab = initialTab,
                modes = preferences.readerPaginationEnabledFlow.value,
            ),
            readingCharsPerMinuteByTab = preferences.readingCharsPerMinuteByTabFlow.value,
            readingCharsPerMinute = resolveReadingCharsPerMinute(
                activeDoc = null,
                selectedTab = initialTab,
                rates = preferences.readingCharsPerMinuteByTabFlow.value,
            ),
        ),
    )
    val uiState: StateFlow<ReaderUiState> = _uiState.asStateFlow()
    val syncProgressFlow: StateFlow<SyncProgress> = syncCoordinator.syncProgressFlow

    @Volatile
    private var isScreenInteractive: Boolean = true
    @Volatile
    private var isAppInForeground: Boolean = true
    @Volatile
    private var suppressedFeedUnseenIds: Set<String> = emptySet()
    @Volatile
    private var pendingFavoriteOverride: FavoriteOverride? = null
    private val favoriteWriteLock = Any()
    private val pendingFavoriteWrites = LinkedHashMap<String, Pair<Boolean, Long>>()
    private var nextFavoriteSeq: Long = 0L
    private var favoritePersistJob: Job? = null
    private var loadDocumentJob: Job? = null
    private var reloadImagesJob: Job? = null
    private var paginateJob: Job? = null
    private var progressPersistJob: Job? = null
    private var lockedSessionSplitJob: Job? = null
    private var feedSeenFlushJob: Job? = null
    private var pendingFeedSeenWriteJob: Job? = null
    private var archiveLoadMoreJob: Deferred<Int>? = null
    private var feedLoadMoreJob: Deferred<Int>? = null
    private var lastForegroundSyncAttemptMs: Long = 0L
    private var lastViewportSpec: ViewportSpec? = null
    private var lastPaginationRequestKey: PaginationRequestKey? = null
    private var anchoredCharOffset: Int? = null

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
        observeAuthState()
        observeDocumentsAndSync()
        observePreferences()
        if (initialLoggedIn) {
            val recovered = sessionTracker.drainRestoredOrExpiredSession()
            if (recovered != null) {
                viewModelScope.launch {
                    syncCoordinator.recordCompletedSession(recovered)
                }
            }
        }
    }

    private fun observeAuthState() {
        viewModelScope.launch {
            authStore.tokenFlow.collect { token ->
                val loggedIn = !token.isNullOrBlank()
                _uiState.update { cur ->
                    val nextRoute = when {
                        !loggedIn -> AppRoute.Login
                        cur.route == AppRoute.Login -> AppRoute.Home
                        else -> cur.route
                    }
                    cur.copy(isLoggedIn = loggedIn, route = nextRoute)
                }
            }
        }
    }

    private fun observeDocumentsAndSync() {
        viewModelScope.launch {
            val rawFeedFlow = documentDao.observeFeedArticles().distinctUntilChanged()
            val laterFlow = documentDao.observeArticles(DocumentLocations.LATER).distinctUntilChanged()
            val archiveFlow = documentDao.observeArticles(DocumentLocations.ARCHIVE).distinctUntilChanged()
            val booksFlow = documentDao.observeActiveBooks().distinctUntilChanged()

            val feedPartitionFlow = combine(
                rawFeedFlow,
                _sessionSeenIds,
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
                    val suppressedIds = suppressedFeedUnseenIds
                    val feedUnseen = if (suppressedIds.isNotEmpty()) {
                        snap.feedPartition.feedUnseen.filterNot { it.id in suppressedIds }
                    } else {
                        snap.feedPartition.feedUnseen
                    }
                    if (suppressedIds.isNotEmpty() &&
                        snap.feedPartition.feedDocs.none { it.id in suppressedIds && !it.isSeen }
                    ) {
                        suppressedFeedUnseenIds = emptySet()
                    }
                    val feedSeen = snap.feedPartition.feedSeen
                    val effectiveSessionSeen = if (suppressedIds.isNotEmpty()) {
                        snap.feedPartition.sessionSeenIds - suppressedIds
                    } else {
                        snap.feedPartition.sessionSeenIds
                    }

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
                    HomePaginationHelper.clampAllPages(
                        state = cur.copy(
                            feedUnseenArticles = feedUnseen,
                            feedSeenArticles = feedSeen,
                            sessionSeenIds = effectiveSessionSeen,
                            laterArticles = snap.later,
                            archiveArticles = snap.archive,
                            activeBooks = snap.books,
                            activeDownloads = snap.downloads,
                            isSyncing = snap.syncing,
                            activeDoc = updatedActiveDoc,
                        ).withResolvedReaderModes(),
                        feedUnseenCount = feedUnseen.size,
                        feedSeenCount = feedSeen.size,
                        laterCount = snap.later.size,
                        archiveCount = snap.archive.size,
                        booksCount = snap.books.size,
                    )
                }
            }
        }
        viewModelScope.launch {
            syncCoordinator.lastSyncErrorFlow.collect { err ->
                _uiState.update { it.copy(syncError = err) }
            }
        }
    }

    private fun observePreferences() {
        viewModelScope.launch {
            combine(
                preferences.nightModeSettingFlow,
                preferences.wifiOnlyDownloadsFlow,
                preferences.postSessionsToFeedFlow,
                preferences.kompaktPreviewModeFlow,
                preferences.formattingByBucketFlow,
            ) { nightSetting, wifi, postFeed, preview, formattingByBucket ->
                PrefSnapshot(nightSetting, wifi, postFeed, preview, formattingByBucket)
            }.collect { prefs ->
                _uiState.update { cur ->
                    cur.copy(
                        nightModeSetting = prefs.nightModeSetting,
                        wifiOnlyDownloads = prefs.wifiOnlyDownloads,
                        postSessionsToFeed = prefs.postSessionsToFeed,
                        kompaktPreviewMode = prefs.kompaktPreviewMode,
                        formatting = prefs.formattingByBucket[cur.activeConfigBucket]
                            ?: preferences.formattingFor(cur.activeConfigBucket),
                    )
                }
            }
        }
        viewModelScope.launch {
            combine(
                preferences.darkAppIconFlow,
                preferences.footerMetricModesFlow,
                preferences.readerPaginationEnabledFlow,
                preferences.readingCharsPerMinuteByTabFlow,
                preferences.nonEInkModeFlow,
            ) { darkIcon, footerModes, paginationModes, cpmByTab, nonEInkMode ->
                SecondaryPrefSnapshot(darkIcon, footerModes, paginationModes, cpmByTab, nonEInkMode)
            }.collect { prefs ->
                _uiState.update { cur ->
                    cur.copy(
                        darkAppIcon = prefs.darkAppIcon,
                        nonEInkMode = prefs.nonEInkMode,
                    ).withResolvedReaderModes(
                        footerModes = prefs.footerMetricModes,
                        paginationModes = prefs.readerPaginationModes,
                        readingRates = prefs.readingCharsPerMinuteByTab,
                    )
                }
            }
        }
    }

    fun cycleFooterMetricMode() {
        val state = _uiState.value
        val itemType = state.activeDoc?.footerItemType() ?: state.selectedTab.toPreferenceKey()
        val next = state.footerMetricMode.next(isBook = itemType == HomeTabKey.BOOKS)
        preferences.setFooterMetricMode(itemType, next)
        _uiState.update { it.withResolvedReaderModes() }
    }

    fun setReaderPaginationEnabled(enabled: Boolean) {
        val state = _uiState.value
        val itemType = state.activeDoc?.footerItemType() ?: state.selectedTab.toPreferenceKey()
        preferences.setReaderPaginationEnabled(itemType, enabled)
        _uiState.update { it.withResolvedReaderModes() }
        repaginateLastViewportIfOpen()
    }

    fun clearLoginError() {
        if (_uiState.value.loginState.errorMessage != null) {
            _uiState.update { it.copy(loginState = it.loginState.copy(errorMessage = null)) }
        }
    }

    fun signIn(rawToken: String) {
        val cleaned = TokenStorage.sanitizeToken(rawToken)
        if (cleaned.isBlank()) {
            _uiState.update {
                it.copy(loginState = LoginUiState(isSubmitting = false, errorMessage = "Enter a Readwise access token."))
            }
            return
        }
        if (_uiState.value.loginState.isSubmitting) return

        _uiState.update {
            it.copy(loginState = LoginUiState(isSubmitting = true, errorMessage = null))
        }

        viewModelScope.launch {
            val result = runCatching { readerApi.verifyToken(cleaned) }
            result.fold(
                onSuccess = { valid ->
                    if (valid) {
                        authStore.saveToken(cleaned)
                        _uiState.update {
                            it.copy(
                                isLoggedIn = true,
                                route = AppRoute.Home,
                                loginState = LoginUiState(isSubmitting = false, errorMessage = null),
                            )
                        }
                        syncNow()
                    } else {
                        _uiState.update {
                            it.copy(
                                loginState = LoginUiState(
                                    isSubmitting = false,
                                    errorMessage = "Invalid Readwise token. Check readwise.io/access_token.",
                                ),
                            )
                        }
                    }
                },
                onFailure = { err ->
                    _uiState.update {
                        it.copy(
                            loginState = LoginUiState(
                                isSubmitting = false,
                                errorMessage = err.message ?: "Unable to verify token. Check connection.",
                            ),
                        )
                    }
                },
            )
        }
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

    fun setFeedItemsPerPage(itemsPerPage: Int) {
        val clampedSize = itemsPerPage.coerceAtLeast(FEED_ITEMS_PER_PAGE)
        _uiState.update { cur ->
            val oldSize = cur.feedItemsPerPage.coerceAtLeast(FEED_ITEMS_PER_PAGE)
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
            cur.copy(
                feedItemsPerPage = clampedSize,
                feedUnseenPage = reanchoredUnseen,
                feedSeenPage = reanchoredSeen,
            )
        }
    }

    fun setFeedUnseenPage(targetPage: Int) {
        val state = _uiState.value
        val items = state.feedUnseenArticles
        val feedPageSize = state.feedItemsPerPage.coerceAtLeast(FEED_ITEMS_PER_PAGE)
        val clampedTarget = HomePaginationHelper.clampPage(targetPage, items.size, feedPageSize)
        val pageIds = HomePaginationHelper.feedUnseenPageIdsToMark(
            items = items,
            prevPage = state.feedUnseenPage,
            targetPage = clampedTarget,
            markSeenOnFlip = true,
            pageSize = feedPageSize,
        )
        if (pageIds.isNotEmpty()) {
            _sessionSeenIds.update { it + pageIds }
            launchFeedSeenWrite(pageIds)
            scheduleFeedSeenFlush()
        }
        _uiState.update {
            it.copy(
                feedUnseenPage = clampedTarget,
                sessionSeenIds = _sessionSeenIds.value,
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
        if (!state.nonEInkMode || docIds.isEmpty()) return
        val unseenById = state.feedUnseenArticles.associateBy { it.id }
        val currentSessionSeen = _sessionSeenIds.value
        val toMark = docIds.distinct().filter { id ->
            val doc = unseenById[id]
            doc != null && !doc.isSeen && id !in currentSessionSeen
        }
        if (toMark.isEmpty()) return
        _sessionSeenIds.update { it + toMark }
        _uiState.update { it.copy(sessionSeenIds = _sessionSeenIds.value) }
        launchFeedSeenWrite(toMark)
        scheduleFeedSeenFlush()
    }

    fun markAllFeedUnseenSeen() {
        val state = _uiState.value
        if (state.feedUnseenArticles.isEmpty()) return
        val currentSessionSeen = _sessionSeenIds.value
        val remainingIds = state.feedUnseenArticles
            .filter { !it.isSeen && it.id !in currentSessionSeen }
            .map { it.id }
        clearFeedUnseenAndMarkIds(remainingIds)
    }

    private fun launchFeedSeenWrite(docIds: List<String>) {
        val previousJob = pendingFeedSeenWriteJob
        val nextJob = viewModelScope.launch {
            previousJob?.join()
            syncCoordinator.markArticlesSeen(docIds, flushImmediately = false)
        }
        pendingFeedSeenWriteJob = nextJob
        nextJob.invokeOnCompletion {
            if (pendingFeedSeenWriteJob === nextJob) {
                pendingFeedSeenWriteJob = null
            }
        }
    }

    private fun clearFeedUnseenAndMarkIds(idsToMark: List<String>) {
        feedSeenFlushJob?.cancel()
        feedSeenFlushJob = null
        val prevState = _uiState.value
        val prevFeedUnseen = prevState.feedUnseenArticles
        val prevFeedUnseenPage = prevState.feedUnseenPage
        val prevSessionSeen = _sessionSeenIds.value
        val clearedIds = prevFeedUnseen.mapTo(HashSet()) { it.id }
        suppressedFeedUnseenIds = if (idsToMark.isEmpty() && prevSessionSeen.isEmpty()) {
            emptySet()
        } else {
            clearedIds
        }
        _sessionSeenIds.value = emptySet()
        _uiState.update {
            it.copy(
                feedUnseenArticles = emptyList(),
                feedUnseenPage = 0,
                sessionSeenIds = emptySet(),
            )
        }
        val previousWriteJob = pendingFeedSeenWriteJob
        val clearJob = viewModelScope.launch {
            try {
                previousWriteJob?.join()
                if (idsToMark.isNotEmpty()) {
                    syncCoordinator.markArticlesSeen(idsToMark, flushImmediately = false)
                }
                syncCoordinator.flushOutbox()
                if (idsToMark.isEmpty()) {
                    suppressedFeedUnseenIds = emptySet()
                }
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (_: Throwable) {
                suppressedFeedUnseenIds = emptySet()
                _sessionSeenIds.update { it + prevSessionSeen }
                _uiState.update { cur ->
                    if (cur.feedUnseenArticles.isEmpty()) {
                        cur.copy(
                            feedUnseenArticles = prevFeedUnseen,
                            feedUnseenPage = prevFeedUnseenPage,
                            sessionSeenIds = _sessionSeenIds.value,
                        )
                    } else {
                        cur.copy(sessionSeenIds = _sessionSeenIds.value)
                    }
                }
            }
        }
        pendingFeedSeenWriteJob = clearJob
        clearJob.invokeOnCompletion {
            if (pendingFeedSeenWriteJob === clearJob) {
                pendingFeedSeenWriteJob = null
            }
        }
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

    fun setBooksPage(page: Int) = setHomeSlicePage(HomeSlice.BOOKS, page)

    fun resetCurrentHomePageToZero() {
        val slice = HomePaginationHelper.activeSlice(_uiState.value)
        if (slice == HomeSlice.FEED_UNSEEN) {
            clearFeedSessionSeenAndFlush()
        }
        setHomeSlicePage(slice, 0)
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
                    authStore.isLoggedIn &&
                    syncCoordinator.canLoadMoreArchiveFlow.value
                ) {
                    getOrLaunchArchiveLoadMoreJob()
                }
            }
            HomeSlice.FEED_SEEN -> {
                if (state.feedSeenArticles.isNotEmpty() &&
                    HomePaginationHelper.isAtFinalFeedSeenPage(state) &&
                    authStore.isLoggedIn &&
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
        if (!authStore.isLoggedIn || !syncCoordinator.canLoadMoreArchiveFlow.value) return null
        val deferred = viewModelScope.async { syncCoordinator.loadMoreArchivePage() }
        archiveLoadMoreJob = deferred
        deferred.invokeOnCompletion {
            if (archiveLoadMoreJob === deferred) archiveLoadMoreJob = null
        }
        return deferred
    }

    private fun getOrLaunchFeedLoadMoreJob(): Deferred<Int>? {
        val existing = feedLoadMoreJob
        if (existing != null && existing.isActive) return existing
        if (!authStore.isLoggedIn || !syncCoordinator.canLoadMoreFeedFlow.value) return null
        val deferred = viewModelScope.async { syncCoordinator.loadMoreFeedPage() }
        feedLoadMoreJob = deferred
        deferred.invokeOnCompletion {
            if (feedLoadMoreJob === deferred) feedLoadMoreJob = null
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
        if (!authStore.isLoggedIn || !canLoadMore || items.isEmpty()) return
        val boundaryPage = HomePaginationHelper.currentPage(state, slice)
        val prevPageSize = HomePaginationHelper.pageSize(slice, state.feedItemsPerPage)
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
            val latestPageSize = HomePaginationHelper.pageSize(slice, latest.feedItemsPerPage)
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

    fun syncNow(forceFull: Boolean = false) {
        if (!authStore.isLoggedIn) return
        suppressedFeedUnseenIds = emptySet()
        clearFeedSessionSeenAndFlush(flushOutbox = false)
        lastForegroundSyncAttemptMs = nowMs()
        viewModelScope.launch {
            syncCoordinator.syncAll(forceFullSync = forceFull)
            val currentRoute = _uiState.value.route
            if (currentRoute == AppRoute.Settings || currentRoute == AppRoute.DevSettings) {
                refreshStorageStats()
            }
        }
    }

    fun openDocument(doc: ReaderDocumentEntity) {
        cancelLockedSessionSplitTimer()
        loadDocumentJob?.cancel()
        reloadImagesJob?.cancel()
        paginateJob?.cancel()
        progressPersistJob?.cancel()
        progressPersistJob = null
        lastViewportSpec = null
        lastPaginationRequestKey = null
        anchoredCharOffset = null
        readingPaceTracker.clearSession()

        val prevState = _uiState.value
        val previousDoc = prevState.activeDoc
        if (previousDoc != null && previousDoc.id != doc.id && prevState.route.isDocumentSessionRoute()) {
            flushActiveProgressToOutbox(previousDoc.id, prevState.anchoredProgress)
        }
        pageLayoutEngine.evictExcept(doc.id)

        val closedPrevSession = if (doc.kind == DocumentKinds.BOOK) {
            sessionTracker.onBookOpened(
                docId = doc.id,
                readwiseBookId = doc.readwiseBookId,
                initialProgress = doc.readingProgress,
                pageCount = doc.pageCount.takeIf { it > 0 },
                isScreenInteractive = isScreenInteractive,
            )
        } else {
            sessionTracker.onArticleOpened()
        }
        if (closedPrevSession != null) {
            viewModelScope.launch { syncCoordinator.recordCompletedSession(closedPrevSession) }
        }

        if (doc.isFeed && !doc.isSeen) {
            _sessionSeenIds.update { it + doc.id }
            viewModelScope.launch {
                syncCoordinator.markArticlesSeen(listOf(doc.id), flushImmediately = true)
            }
        }

        val initialActiveDoc = mergeLoadedActiveDoc(null, doc)
        _uiState.update {
            it.copy(
                route = AppRoute.Reader(doc.id),
                activeDoc = initialActiveDoc,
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
                tocPage = 0,
                sessionSeenIds = _sessionSeenIds.value,
            ).withResolvedReaderModes()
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
                    val backfilled = try {
                        downloadManager.backfillMissingInlineImages(latestEntity)
                    } catch (e: kotlinx.coroutines.CancellationException) {
                        throw e
                    } catch (_: Throwable) {
                        false
                    }
                    if (backfilled && _uiState.value.activeDoc?.id == doc.id) {
                        val refreshedEntity = withContext(ioDispatcher) {
                            documentDao.getById(doc.id) ?: latestEntity
                        }
                        val refreshedParsed = try {
                            downloadManager.loadParsedDocument(
                                doc = refreshedEntity,
                                readingCharsPerMinute = preferences.readingCharsPerMinute(refreshedEntity.footerItemType()),
                            )
                        } catch (e: kotlinx.coroutines.CancellationException) {
                            throw e
                        } catch (_: Throwable) {
                            null
                        }
                        if (refreshedParsed != null && _uiState.value.activeDoc?.id == doc.id) {
                            _uiState.update { cur ->
                                if (cur.activeDoc?.id != doc.id) cur
                                else cur.copy(parsedDocument = refreshedParsed)
                            }
                            repaginateLastViewportIfOpen()
                        }
                    }
                }
            } catch (err: Exception) {
                if (err is kotlinx.coroutines.CancellationException) throw err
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
        val bucketFormatting = preferences.formattingFor(bucket)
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
            if (updatedState.parsedDocument === parsed) {
                readingPaceTracker.onPageDisplayed(
                    docId = parsed.docId,
                    pageIndex = resolvedPage,
                    pageChars = spreadCharCount(paginated, resolvedPage, effectiveDualPane),
                    isActive = isReaderPageActivelyVisible(updatedState),
                )
            }
            val doc = updatedState.activeDoc
            if (doc != null && doc.id == parsed.docId && doc.isBook && !doc.readwiseBookId.isNullOrBlank()) {
                sessionTracker.updateBookMetadata(doc.readwiseBookId, doc.pageCount.takeIf { it > 0 })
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
            cur.copy(
                currentReaderPage = clamped,
                anchoredProgress = newProgress,
                confirmAction = if (!cur.showOverlay && clamped != cur.currentReaderPage) {
                    ConfirmAction.NONE
                } else {
                    cur.confirmAction
                },
            )
        }

        val spreadChars = spreadCharCount(paginated, clamped, dualPane)
        if (recordPaceSample) {
            if (clamped != previousPage) {
                val itemType = doc.footerItemType()
                readingPaceTracker.onPageChanged(
                    docId = doc.id,
                    newPageIndex = clamped,
                    newPageChars = spreadChars,
                    currentCpm = preferences.readingCharsPerMinute(itemType),
                    isActive = isReaderPageActivelyVisible(),
                    expectedStep = if (dualPane) 2 else 1,
                )?.let { updatedCpm ->
                    preferences.setReadingCharsPerMinute(itemType, updatedCpm)
                    _uiState.update { it.withResolvedReaderModes() }
                }
            }
        } else {
            readingPaceTracker.onPageDisplayed(
                docId = doc.id,
                pageIndex = clamped,
                pageChars = spreadChars,
                isActive = isReaderPageActivelyVisible(),
            )
        }

        if (doc.isBook) {
            val splitSession = sessionTracker.onPageTurn(newProgress)
            if (splitSession != null) {
                viewModelScope.launch { syncCoordinator.recordCompletedSession(splitSession) }
            }
        }
        progressPersistJob?.cancel()
        val docId = doc.id
        progressPersistJob = viewModelScope.launch {
            delay(PROGRESS_PERSIST_DEBOUNCE_MS)
            syncCoordinator.recordReadingProgress(docId, newProgress, enqueueSync = false)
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
            )
        }
        readingPaceTracker.onReaderActiveChanged(isReaderPageActivelyVisible())
    }

    fun hideReaderOverlay() {
        _uiState.update {
            it.copy(
                showOverlay = false,
                showFormattingSheet = false,
                confirmAction = ConfirmAction.NONE,
            )
        }
        readingPaceTracker.onReaderActiveChanged(isReaderPageActivelyVisible())
    }

    fun toggleFormattingSheet() {
        _uiState.update { cur ->
            cur.copy(
                showOverlay = true,
                showFormattingSheet = !cur.showFormattingSheet,
                confirmAction = ConfirmAction.NONE,
            )
        }
        readingPaceTracker.onReaderActiveChanged(isReaderPageActivelyVisible())
    }

    fun requestConfirmAction(action: ConfirmAction? = null) {
        val doc = _uiState.value.activeDoc ?: return
        val resolved = action ?: defaultConfirmActionFor(doc)
        _uiState.update {
            it.copy(
                confirmAction = resolved,
                showFormattingSheet = false,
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
        cancelReaderJobsAndCaches()
        resetReaderToHomeState()

        viewModelScope.launch {
            when (action) {
                ConfirmAction.ARCHIVE_ARTICLE -> syncCoordinator.archiveArticle(doc.id)
                ConfirmAction.MOVE_TO_LATER -> syncCoordinator.moveArticleToLater(doc.id)
                ConfirmAction.FINISH_BOOK -> syncCoordinator.markBookFinished(doc.id)
                ConfirmAction.NONE -> Unit
            }
            val currentRoute = _uiState.value.route
            if (currentRoute == AppRoute.Settings || currentRoute == AppRoute.DevSettings) {
                refreshStorageStats()
            }
        }
    }

    fun toggleActiveDocumentFavorite() {
        val doc = _uiState.value.activeDoc ?: return
        val nextFavorite = !doc.isFavorite
        val nextTagsJson = ReadwiseTags.encodeTagsJson(
            ReadwiseTags.withFavoriteTag(
                ReadwiseTags.decodeTagsJson(doc.tagsJson),
                nextFavorite,
            ),
        )
        synchronized(favoriteWriteLock) {
            val seq = ++nextFavoriteSeq
            pendingFavoriteOverride = FavoriteOverride(
                docId = doc.id,
                isFavorite = nextFavorite,
                tagsJson = nextTagsJson,
                seq = seq,
            )
            pendingFavoriteWrites[doc.id] = nextFavorite to seq
            if (favoritePersistJob?.isActive != true) {
                favoritePersistJob = viewModelScope.launch {
                    drainPendingFavoriteWrites()
                }
            }
        }
        _uiState.update { cur ->
            val active = cur.activeDoc
            if (active == null || active.id != doc.id) {
                cur
            } else {
                cur.copy(
                    activeDoc = active.copy(
                        isFavorite = nextFavorite,
                        tagsJson = nextTagsJson,
                    ),
                )
            }
        }
    }

    private suspend fun drainPendingFavoriteWrites() {
        while (true) {
            val next = synchronized(favoriteWriteLock) {
                val entry = pendingFavoriteWrites.entries.firstOrNull()
                if (entry == null) {
                    favoritePersistJob = null
                    null
                } else {
                    val key = entry.key
                    val value = entry.value
                    pendingFavoriteWrites.remove(key)
                    Triple(key, value.first, value.second)
                }
            } ?: return
            val (docId, isFavorite, seq) = next
            syncCoordinator.setDocumentFavorite(docId, isFavorite)
            val latestDoc = withContext(ioDispatcher) { documentDao.getById(docId) }
            val clearedOrReady = synchronized(favoriteWriteLock) {
                val hasQueuedForDoc = docId in pendingFavoriteWrites
                val curOverride = pendingFavoriteOverride
                if (!hasQueuedForDoc && curOverride != null && curOverride.docId == docId && curOverride.seq == seq) {
                    if (latestDoc != null && latestDoc.isFavorite == isFavorite) {
                        pendingFavoriteOverride = null
                        true
                    } else {
                        pendingFavoriteOverride = curOverride.copy(writeCompleted = true)
                        false
                    }
                } else {
                    false
                }
            }
            if (clearedOrReady && latestDoc != null) {
                _uiState.update { cur ->
                    val active = cur.activeDoc
                    if (active == null || active.id != docId) {
                        cur
                    } else {
                        cur.copy(activeDoc = mergeLoadedActiveDoc(active, latestDoc))
                    }
                }
            }
        }
    }

    fun saveActiveFeedArticleToLater() {
        val doc = _uiState.value.activeDoc ?: return
        if (!doc.isFeed) return
        _sessionSeenIds.update { it - doc.id }
        _uiState.update { cur ->
            if (cur.activeDoc?.id != doc.id) {
                cur.copy(sessionSeenIds = _sessionSeenIds.value)
            } else {
                val updatedDoc = doc.copy(location = DocumentLocations.LATER, isSeen = true)
                cur.copy(
                    activeDoc = updatedDoc,
                    showOverlay = false,
                    confirmAction = ConfirmAction.NONE,
                    sessionSeenIds = _sessionSeenIds.value,
                ).withResolvedReaderModes()
            }
        }
        viewModelScope.launch {
            syncCoordinator.moveArticleToLater(doc.id)
        }
    }

    fun markActiveFeedArticleUnseen() {
        val doc = _uiState.value.activeDoc ?: return
        if (!doc.isFeed) return
        cancelReaderJobsAndCaches()
        sessionTracker.onArticleOpened()
        suppressedFeedUnseenIds = suppressedFeedUnseenIds - doc.id
        _sessionSeenIds.update { it - doc.id }
        resetReaderToHomeState { it.copy(sessionSeenIds = _sessionSeenIds.value) }
        viewModelScope.launch {
            syncCoordinator.markArticleUnseen(doc.id)
        }
    }

    fun closeReaderToHome() {
        cancelReaderJobsAndCaches()

        val state = _uiState.value
        val doc = state.activeDoc
        val progress = state.anchoredProgress
        val closedSession = sessionTracker.closeSession(progress)

        resetReaderToHomeState()

        viewModelScope.launch {
            if (doc != null) {
                syncCoordinator.recordReadingProgress(doc.id, progress, enqueueSync = true)
            }
            if (closedSession != null) {
                syncCoordinator.recordCompletedSession(closedSession)
            }
            if (doc != null || closedSession != null) {
                syncCoordinator.flushOutbox()
            }
        }
    }

    private fun resetReaderToHomeState(
        transform: (ReaderUiState) -> ReaderUiState = { it },
    ) {
        _uiState.update { cur ->
            transform(
                cur.copy(
                    route = AppRoute.Home,
                    activeDoc = null,
                    parsedDocument = null,
                    paginatedDocument = null,
                    showOverlay = false,
                    showFormattingSheet = false,
                    confirmAction = ConfirmAction.NONE,
                    isLoadingDocument = false,
                    isDownloadingDocument = false,
                    documentLoadError = null,
                ).withResolvedReaderModes(),
            )
        }
    }

    private fun cancelReaderJobsAndCaches() {
        cancelLockedSessionSplitTimer()
        loadDocumentJob?.cancel()
        reloadImagesJob?.cancel()
        paginateJob?.cancel()
        progressPersistJob?.cancel()
        progressPersistJob = null
        lastViewportSpec = null
        lastPaginationRequestKey = null
        anchoredCharOffset = null
        readingPaceTracker.clearSession()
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
            )
        }
        readingPaceTracker.onReaderActiveChanged(isReaderPageActivelyVisible())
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
        ensureBookSessionActive(_uiState.value)
        if (paginated != null) {
            goToReaderPageInternal(
                pageIndex = targetPage,
                recordPaceSample = false,
                explicitCharOffset = globalOffset,
            )
        } else {
            readingPaceTracker.onReaderActiveChanged(isReaderPageActivelyVisible())
        }
    }

    fun openSettings() {
        refreshStorageStats()
        _uiState.update { it.copy(route = AppRoute.Settings) }
    }

    fun openDevSettings() {
        refreshStorageStats()
        _uiState.update { it.copy(route = AppRoute.DevSettings) }
    }

    fun navigateBack() {
        val state = _uiState.value
        when (val r = state.route) {
            AppRoute.Login, AppRoute.Home -> Unit
            AppRoute.Settings -> _uiState.update { it.copy(route = AppRoute.Home) }
            AppRoute.DevSettings -> _uiState.update { it.copy(route = AppRoute.Settings) }
            is AppRoute.Toc -> {
                _uiState.update {
                    it.copy(
                        route = AppRoute.Reader(r.docId),
                        showOverlay = false,
                        showFormattingSheet = false,
                    )
                }
                ensureBookSessionActive(_uiState.value)
                readingPaceTracker.onReaderActiveChanged(isReaderPageActivelyVisible())
            }
            is AppRoute.Reader -> {
                when {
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
                stepActiveHomePage(-1)
                true
            }
            is AppRoute.Reader -> {
                prevReaderPage()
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
                stepActiveHomePage(+1)
                true
            }
            is AppRoute.Reader -> {
                nextReaderPage()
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
        isScreenInteractive = interactive
        _uiState.update { it.copy(isScreenInteractive = interactive) }
        readingPaceTracker.onReaderActiveChanged(isReaderPageActivelyVisible())
        if (interactive) {
            cancelLockedSessionSplitTimer()
        }
        val session = if (interactive && !isAppInForeground) {
            sessionTracker.drainRestoredOrExpiredSession()
        } else {
            sessionTracker.onScreenInteractive(interactive)
        }
        if (session != null) {
            viewModelScope.launch { syncCoordinator.recordCompletedSession(session) }
        }
        if (interactive) {
            if (isAppInForeground) {
                val curState = _uiState.value
                if (curState.route.isDocumentSessionRoute()) {
                    ensureBookSessionActive(curState)
                }
            }
        } else if (sessionTracker.hasPausedSession) {
            sessionTracker.updateCurrentProgress(_uiState.value.anchoredProgress)
            scheduleLockedSessionSplitTimer()
        }
    }

    fun onForegroundStart() {
        isAppInForeground = true
        readingPaceTracker.onReaderActiveChanged(isReaderPageActivelyVisible())
        val state = _uiState.value
        if (isScreenInteractive && state.route.isDocumentSessionRoute()) {
            val splitSession = sessionTracker.onScreenInteractive(true)
            if (splitSession != null) {
                viewModelScope.launch { syncCoordinator.recordCompletedSession(splitSession) }
            }
            ensureBookSessionActive(state)
        }
        syncIfCooldownElapsed(flushOutboxWhenSkipped = true)
    }

    private fun syncIfCooldownElapsed(flushOutboxWhenSkipped: Boolean) {
        if (!authStore.isLoggedIn) return
        val now = nowMs()
        if (lastForegroundSyncAttemptMs == 0L || now - lastForegroundSyncAttemptMs >= FOREGROUND_SYNC_COOLDOWN_MS) {
            syncNow(forceFull = false)
        } else if (flushOutboxWhenSkipped) {
            viewModelScope.launch {
                syncCoordinator.flushOutbox()
            }
        }
    }

    fun onBackgroundStop() {
        isAppInForeground = false
        readingPaceTracker.onReaderActiveChanged(isReaderPageActivelyVisible())
        progressPersistJob?.cancel()
        progressPersistJob = null
        val hadPendingFeedSeenFlush = feedSeenFlushJob?.isActive == true
        feedSeenFlushJob?.cancel()
        feedSeenFlushJob = null

        val state = _uiState.value
        val doc = state.activeDoc
        val closedSession = if (isScreenInteractive) {
            cancelLockedSessionSplitTimer()
            sessionTracker.closeSession(state.anchoredProgress)
        } else {
            if (sessionTracker.hasPausedSession) {
                sessionTracker.updateCurrentProgress(state.anchoredProgress)
                scheduleLockedSessionSplitTimer()
            }
            null
        }
        if (state.route.isDocumentSessionRoute() && doc != null) {
            val progress = state.anchoredProgress
            viewModelScope.launch {
                syncCoordinator.recordReadingProgress(doc.id, progress, enqueueSync = true)
                if (closedSession != null) {
                    syncCoordinator.recordCompletedSession(closedSession)
                }
                syncCoordinator.flushOutbox()
            }
        } else if (closedSession != null) {
            viewModelScope.launch {
                syncCoordinator.recordCompletedSession(closedSession)
                syncCoordinator.flushOutbox()
            }
        } else if (hadPendingFeedSeenFlush || pendingFeedSeenWriteJob?.isActive == true) {
            val pendingWrite = pendingFeedSeenWriteJob
            viewModelScope.launch {
                pendingWrite?.join()
                syncCoordinator.flushOutbox()
            }
        }
    }

    fun setNightModeSetting(setting: NightModeSetting) = preferences.setNightModeSetting(setting)
    fun setDarkAppIcon(darkIcon: Boolean) = preferences.setDarkAppIcon(darkIcon)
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

    fun setNonEInkMode(enabled: Boolean) {
        val prev = preferences.nonEInkModeFlow.value
        preferences.setNonEInkMode(enabled)
        if (prev != enabled) {
            _uiState.update { it.copy(nonEInkMode = enabled) }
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
                    .onFailure { if (it is kotlinx.coroutines.CancellationException) throw it }
            }
            val refreshed = runCatching {
                downloadManager.loadParsedDocument(
                    doc = doc,
                    readingCharsPerMinute = preferences.readingCharsPerMinute(doc.footerItemType()),
                )
            }
                .onFailure { if (it is kotlinx.coroutines.CancellationException) throw it }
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

    fun signOut() {
        cancelLockedSessionSplitTimer()
        loadDocumentJob?.cancel()
        reloadImagesJob?.cancel()
        paginateJob?.cancel()
        progressPersistJob?.cancel()
        progressPersistJob = null
        lastViewportSpec = null
        lastPaginationRequestKey = null
        anchoredCharOffset = null
        feedSeenFlushJob?.cancel()
        feedSeenFlushJob = null
        pendingFeedSeenWriteJob?.cancel()
        pendingFeedSeenWriteJob = null
        archiveLoadMoreJob?.cancel()
        archiveLoadMoreJob = null
        feedLoadMoreJob?.cancel()
        feedLoadMoreJob = null
        suppressedFeedUnseenIds = emptySet()
        _sessionSeenIds.value = emptySet()
        synchronized(favoriteWriteLock) {
            favoritePersistJob?.cancel()
            favoritePersistJob = null
            pendingFavoriteWrites.clear()
            pendingFavoriteOverride = null
        }
        readingPaceTracker.clearSession()
        lastForegroundSyncAttemptMs = 0L
        viewModelScope.launch {
            syncCoordinator.signOutAndClearLocalData()
            pageLayoutEngine.clearCache()
            _uiState.update {
                val tab = preferences.selectedHomeTabFlow.value.toHomeTab()
                ReaderUiState(
                    isLoggedIn = false,
                    route = AppRoute.Login,
                    selectedTab = tab,
                    nightModeSetting = preferences.nightModeSettingFlow.value,
                    darkAppIcon = preferences.darkAppIconFlow.value,
                    wifiOnlyDownloads = preferences.wifiOnlyDownloadsFlow.value,
                    postSessionsToFeed = preferences.postSessionsToFeedFlow.value,
                    nonEInkMode = preferences.nonEInkModeFlow.value,
                    isScreenInteractive = isScreenInteractive,
                    kompaktPreviewMode = preferences.kompaktPreviewModeFlow.value,
                    activeConfigBucket = DisplayConfigBucket.COMPACT_PORTRAIT,
                    formatting = preferences.formattingFor(DisplayConfigBucket.COMPACT_PORTRAIT),
                    readingCharsPerMinuteByTab = preferences.readingCharsPerMinuteByTabFlow.value,
                ).withResolvedReaderModes()
            }
        }
    }

    private fun ReaderUiState.withResolvedReaderModes(
        footerModes: Map<HomeTabKey, ReaderFooterMetricMode> = preferences.footerMetricModesFlow.value,
        paginationModes: Map<HomeTabKey, Boolean> = preferences.readerPaginationEnabledFlow.value,
        readingRates: Map<HomeTabKey, Float> = preferences.readingCharsPerMinuteByTabFlow.value,
    ): ReaderUiState = copy(
        footerMetricMode = resolveFooterMetricMode(
            activeDoc = activeDoc,
            selectedTab = selectedTab,
            modes = footerModes,
        ),
        readerPaginationEnabled = resolveReaderPaginationEnabled(
            activeDoc = activeDoc,
            selectedTab = selectedTab,
            modes = paginationModes,
        ),
        readingCharsPerMinuteByTab = readingRates,
        readingCharsPerMinute = resolveReadingCharsPerMinute(
            activeDoc = activeDoc,
            selectedTab = selectedTab,
            rates = readingRates,
        ),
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
        cancelLockedSessionSplitTimer()
        progressPersistJob?.cancel()
        progressPersistJob = null
        readingPaceTracker.clearSession()
        val closed = sessionTracker.closeSession(_uiState.value.anchoredProgress)
        if (closed != null) {
            appScope?.launch {
                syncCoordinator.recordCompletedSession(closed)
            }
        }
        super.onCleared()
    }

    private fun scheduleLockedSessionSplitTimer() {
        lockedSessionSplitJob?.cancel()
        if (!sessionTracker.hasPausedSession) {
            lockedSessionSplitJob = null
            return
        }
        lockedSessionSplitJob = viewModelScope.launch {
            delay(ReadingSessionTracker.SESSION_SPLIT_GAP_MS + 1_000L)
            val expired = sessionTracker.drainRestoredOrExpiredSession()
            if (expired != null) {
                syncCoordinator.recordCompletedSession(expired)
                syncCoordinator.flushOutbox()
            }
        }
    }

    private fun cancelLockedSessionSplitTimer() {
        lockedSessionSplitJob?.cancel()
        lockedSessionSplitJob = null
    }

    private fun ensureBookSessionActive(state: ReaderUiState) {
        val doc = state.activeDoc ?: return
        if (doc.isBook && sessionTracker.activeDocId != doc.id) {
            val closedPrev = sessionTracker.onBookOpened(
                docId = doc.id,
                readwiseBookId = doc.readwiseBookId,
                initialProgress = state.anchoredProgress,
                pageCount = doc.pageCount.takeIf { it > 0 },
                isScreenInteractive = isScreenInteractive,
            )
            if (closedPrev != null) {
                viewModelScope.launch { syncCoordinator.recordCompletedSession(closedPrev) }
            }
        }
    }

    private fun isReaderPageActivelyVisible(state: ReaderUiState = _uiState.value): Boolean =
        isAppInForeground &&
            isScreenInteractive &&
            state.route is AppRoute.Reader &&
            !state.showOverlay &&
            !state.isLoadingDocument &&
            !state.isDownloadingDocument &&
            state.documentLoadError == null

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

    private fun AppRoute.isDocumentSessionRoute(): Boolean =
        this is AppRoute.Reader || this is AppRoute.Toc

    private fun mergeLoadedActiveDoc(
        currentActive: ReaderDocumentEntity?,
        loaded: ReaderDocumentEntity,
    ): ReaderDocumentEntity {
        var resolved = if (currentActive != null &&
            currentActive.id == loaded.id &&
            currentActive.location == DocumentLocations.LATER &&
            loaded.isFeed
        ) {
            loaded.copy(location = DocumentLocations.LATER, isSeen = true)
        } else {
            loaded
        }
        val favOverride = pendingFavoriteOverride
        if (favOverride != null && favOverride.docId == resolved.id) {
            val isCompletedAndMatched = synchronized(favoriteWriteLock) {
                val cur = pendingFavoriteOverride
                if (cur === favOverride && cur.writeCompleted && resolved.isFavorite == cur.isFavorite) {
                    pendingFavoriteOverride = null
                    true
                } else {
                    false
                }
            }
            if (!isCompletedAndMatched) {
                resolved = if (favOverride.writeCompleted && resolved.isFavorite == favOverride.isFavorite) {
                    resolved
                } else {
                    resolved.copy(
                        isFavorite = favOverride.isFavorite,
                        tagsJson = if (resolved.isFavorite == favOverride.isFavorite) {
                            resolved.tagsJson
                        } else {
                            favOverride.tagsJson
                        },
                    )
                }
            }
        }
        return resolved
    }

    private data class FavoriteOverride(
        val docId: String,
        val isFavorite: Boolean,
        val tagsJson: String,
        val seq: Long,
        val writeCompleted: Boolean = false,
    )

    private fun isOnlyProgressTimestampChange(
        a: ReaderDocumentEntity,
        b: ReaderDocumentEntity,
    ): Boolean = a == b.copy(
        readingProgress = a.readingProgress,
        lastReadAtMs = a.lastReadAtMs,
        sortTimestampMs = a.sortTimestampMs,
    )

    private fun flushActiveProgressToOutbox(docId: String, progress: Float) {
        viewModelScope.launch {
            syncCoordinator.recordReadingProgress(docId, progress, enqueueSync = true)
        }
    }

    private fun resolveFooterMetricMode(
        activeDoc: ReaderDocumentEntity?,
        selectedTab: HomeTab,
        modes: Map<HomeTabKey, ReaderFooterMetricMode>,
    ): ReaderFooterMetricMode {
        val itemType = activeDoc?.footerItemType() ?: selectedTab.toPreferenceKey()
        return (modes[itemType] ?: ReaderFooterMetricMode.PAGES_LEFT_IN_BOOK)
            .normalized(isBook = itemType == HomeTabKey.BOOKS)
    }

    private fun resolveReaderPaginationEnabled(
        activeDoc: ReaderDocumentEntity?,
        selectedTab: HomeTab,
        modes: Map<HomeTabKey, Boolean>,
    ): Boolean {
        val itemType = activeDoc?.footerItemType() ?: selectedTab.toPreferenceKey()
        return modes[itemType] ?: false
    }

    private fun resolveReadingCharsPerMinute(
        activeDoc: ReaderDocumentEntity?,
        selectedTab: HomeTab,
        rates: Map<HomeTabKey, Float>,
    ): Float {
        val itemType = activeDoc?.footerItemType() ?: selectedTab.toPreferenceKey()
        return rates[itemType] ?: ReadingPaceTracker.DEFAULT_CHARS_PER_MINUTE
    }

    private fun defaultConfirmActionFor(doc: ReaderDocumentEntity): ConfirmAction = when {
        doc.isBook -> ConfirmAction.FINISH_BOOK
        doc.isArchived -> ConfirmAction.MOVE_TO_LATER
        else -> ConfirmAction.ARCHIVE_ARTICLE
    }

    private fun clearFeedSessionSeenAndFlush(flushOutbox: Boolean = true) {
        val hadPendingDebounce = feedSeenFlushJob?.isActive == true
        feedSeenFlushJob?.cancel()
        feedSeenFlushJob = null
        val hadSessionSeen = _sessionSeenIds.value.isNotEmpty()
        if (hadSessionSeen) {
            _sessionSeenIds.value = emptySet()
            _uiState.update { it.copy(feedUnseenPage = 0, sessionSeenIds = emptySet()) }
        }
        if (flushOutbox && (hadSessionSeen || hadPendingDebounce || pendingFeedSeenWriteJob?.isActive == true)) {
            val pendingWrite = pendingFeedSeenWriteJob
            viewModelScope.launch {
                pendingWrite?.join()
                syncCoordinator.flushOutbox()
            }
        }
    }

    private fun scheduleFeedSeenFlush() {
        feedSeenFlushJob?.cancel()
        feedSeenFlushJob = viewModelScope.launch {
            delay(FEED_SEEN_FLUSH_DEBOUNCE_MS)
            pendingFeedSeenWriteJob?.join()
            syncCoordinator.flushOutbox()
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

    private data class PrefSnapshot(
        val nightModeSetting: NightModeSetting,
        val wifiOnlyDownloads: Boolean,
        val postSessionsToFeed: Boolean,
        val kompaktPreviewMode: KompaktPreviewMode,
        val formattingByBucket: Map<DisplayConfigBucket, ReaderFormatting>,
    )

    private data class SecondaryPrefSnapshot(
        val darkAppIcon: Boolean,
        val footerMetricModes: Map<HomeTabKey, ReaderFooterMetricMode>,
        val readerPaginationModes: Map<HomeTabKey, Boolean>,
        val readingCharsPerMinuteByTab: Map<HomeTabKey, Float>,
        val nonEInkMode: Boolean,
    )

    class Factory(
        private val container: AppContainer,
    ) : ViewModelProvider.Factory {
        @Suppress("UNCHECKED_CAST")
        override fun <T : ViewModel> create(modelClass: Class<T>): T {
            return ReaderViewModel(
                authStore = container.authStore,
                readerApi = container.readerApi,
                preferences = container.appPreferences,
                documentDao = container.documentDao,
                syncCoordinator = container.syncCoordinator,
                downloadManager = container.contentDownloadManager,
                artworkRepository = container.artworkRepository,
                sessionTracker = container.sessionTracker,
                pageLayoutEngine = container.pageLayoutEngine,
                appScope = container.appScope,
                readingPaceTracker = container.readingPaceTracker,
            ) as T
        }

        companion object {
            fun fromContainer(container: AppContainer): Factory = Factory(container)
        }
    }

    companion object {
        const val FEED_ITEMS_PER_PAGE = HomePaginationHelper.FEED_ITEMS_PER_PAGE
        const val SAVED_ARTICLES_PER_PAGE = HomePaginationHelper.SAVED_ARTICLES_PER_PAGE
        const val BOOKS_PER_PAGE = HomePaginationHelper.BOOKS_PER_PAGE
        private const val PROGRESS_PERSIST_DEBOUNCE_MS = 400L
        private const val FEED_SEEN_FLUSH_DEBOUNCE_MS = 1_500L
        private const val FOREGROUND_SYNC_COOLDOWN_MS = 5 * 60_000L

        fun homePageCount(itemCount: Int, pageSize: Int): Int =
            HomePaginationHelper.homePageCount(itemCount, pageSize)
    }
}

internal fun ReaderDocumentEntity.footerItemType(): HomeTabKey = when {
    isBook -> HomeTabKey.BOOKS
    isFeed -> HomeTabKey.FEED
    else -> HomeTabKey.LATER
}
