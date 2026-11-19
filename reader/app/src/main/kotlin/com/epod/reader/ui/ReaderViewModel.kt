package com.epod.reader.ui

import android.graphics.Bitmap
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import com.epod.eink.preview.KompaktPreviewMode
import com.epod.reader.AppContainer
import com.epod.reader.api.ReaderApi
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
import com.epod.reader.engine.MarginPreset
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
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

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
    val syncProgress: SyncProgress = SyncProgress(),
    val syncError: String? = null,
    val nightMode: Boolean = false,
    val darkAppIcon: Boolean = false,
    val wifiOnlyDownloads: Boolean = true,
    val postSessionsToFeed: Boolean = false,
    val feedMarkSeenOnFlip: Boolean = true,
    val animateGifs: Boolean = false,
    val isScreenInteractive: Boolean = true,
    val kompaktPreviewMode: KompaktPreviewMode = KompaktPreviewMode.OFF,
    val formatting: ReaderFormatting = ReaderFormatting(),
    val footerMetricMode: ReaderFooterMetricMode = ReaderFooterMetricMode.PAGES_LEFT_IN_BOOK,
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
    val isPaginatedScreen: Boolean
        get() = route is AppRoute.Home || route is AppRoute.Reader || route is AppRoute.Toc

    val isImmersiveReader: Boolean
        get() = route is AppRoute.Reader

    val isStatusBarVisible: Boolean
        get() = route !is AppRoute.Reader || showOverlay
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
    private val _sessionSeenIds = MutableStateFlow<Set<String>>(emptySet())
    private val _uiState = MutableStateFlow(
        ReaderUiState(
            isLoggedIn = initialLoggedIn,
            route = if (initialLoggedIn) AppRoute.Home else AppRoute.Login,
            selectedTab = preferences.selectedHomeTabFlow.value.toHomeTab(),
            nightMode = preferences.nightModeFlow.value,
            darkAppIcon = preferences.darkAppIconFlow.value,
            wifiOnlyDownloads = preferences.wifiOnlyDownloadsFlow.value,
            postSessionsToFeed = preferences.postSessionsToFeedFlow.value,
            feedMarkSeenOnFlip = preferences.feedMarkSeenOnFlipFlow.value,
            animateGifs = preferences.animateGifsFlow.value,
            kompaktPreviewMode = preferences.kompaktPreviewModeFlow.value,
            formatting = preferences.formattingFlow.value,
            footerMetricMode = preferences.footerMetricModeFlow.value,
            readingCharsPerMinute = preferences.readingCharsPerMinuteFlow.value,
        ),
    )
    val uiState: StateFlow<ReaderUiState> = _uiState.asStateFlow()

    @Volatile
    private var isScreenInteractive: Boolean = true
    @Volatile
    private var isAppInForeground: Boolean = true
    private var loadDocumentJob: Job? = null
    private var paginateJob: Job? = null
    private var progressPersistJob: Job? = null
    private var lockedSessionSplitJob: Job? = null
    private var feedSeenFlushJob: Job? = null
    private var lastForegroundSyncAttemptMs: Long = 0L
    private var lastViewportSpec: ViewportSpec? = null

    private data class ViewportSpec(
        val widthPx: Int,
        val heightPx: Int,
        val density: Float,
        val scaledDensity: Float,
        val footerReservePx: Int,
    )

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
            val feedFlow = combine(
                documentDao.observeFeedArticles(),
                _sessionSeenIds,
            ) { feedDocs, sessionSeen ->
                feedDocs to sessionSeen
            }
            val statusFlow = combine(
                downloadManager.activeDownloadsFlow,
                syncCoordinator.isSyncingFlow,
            ) { downloads, syncing ->
                downloads to syncing
            }
            combine(
                feedFlow,
                documentDao.observeArticles(DocumentLocations.LATER),
                documentDao.observeArticles(DocumentLocations.ARCHIVE),
                documentDao.observeActiveBooks(),
                statusFlow,
            ) { (feedDocs, sessionSeen), later, archive, books, (downloads, syncing) ->
                LibrarySnapshot(feedDocs, sessionSeen, later, archive, books, downloads, syncing)
            }.collect { snap ->
                _uiState.update { cur ->
                    val feedUnseen = snap.feedDocs.filter { !it.isSeen || it.id in snap.sessionSeenIds }
                    val feedSeen = snap.feedDocs
                        .filter { it.isSeen }
                        .sortedWith(
                            compareByDescending<ReaderDocumentEntity> { it.feedPublishedAtMs }
                                .thenBy { it.id },
                        )
                    val feedUnseenTotal = homePageCount(feedUnseen.size, FEED_ITEMS_PER_PAGE)
                    val feedSeenTotal = homePageCount(feedSeen.size, FEED_ITEMS_PER_PAGE)
                    val laterTotal = homePageCount(snap.later.size, ARTICLES_PER_PAGE)
                    val archiveTotal = homePageCount(snap.archive.size, ARTICLES_PER_PAGE)
                    val booksTotal = homePageCount(snap.books.size, BOOKS_PER_PAGE)
                    val candidateActiveDoc = cur.activeDoc?.let { active ->
                        snap.feedDocs.firstOrNull { it.id == active.id }
                            ?: snap.later.firstOrNull { it.id == active.id }
                            ?: snap.archive.firstOrNull { it.id == active.id }
                            ?: snap.books.firstOrNull { it.id == active.id }
                            ?: active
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
                    cur.copy(
                        feedUnseenArticles = feedUnseen,
                        feedSeenArticles = feedSeen,
                        sessionSeenIds = snap.sessionSeenIds,
                        laterArticles = snap.later,
                        archiveArticles = snap.archive,
                        activeBooks = snap.books,
                        feedUnseenPage = cur.feedUnseenPage.coerceIn(0, feedUnseenTotal - 1),
                        feedSeenPage = cur.feedSeenPage.coerceIn(0, feedSeenTotal - 1),
                        laterPage = cur.laterPage.coerceIn(0, laterTotal - 1),
                        archivePage = cur.archivePage.coerceIn(0, archiveTotal - 1),
                        booksPage = cur.booksPage.coerceIn(0, booksTotal - 1),
                        activeDownloads = snap.downloads,
                        isSyncing = snap.syncing,
                        activeDoc = updatedActiveDoc,
                    )
                }
            }
        }
        viewModelScope.launch {
            syncCoordinator.syncProgressFlow.collect { progress ->
                _uiState.update { it.copy(syncProgress = progress) }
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
                preferences.nightModeFlow,
                preferences.wifiOnlyDownloadsFlow,
                preferences.postSessionsToFeedFlow,
                preferences.kompaktPreviewModeFlow,
                preferences.formattingFlow,
            ) { night, wifi, postFeed, preview, formatting ->
                PrefSnapshot(night, wifi, postFeed, preview, formatting)
            }.collect { prefs ->
                _uiState.update { cur ->
                    cur.copy(
                        nightMode = prefs.nightMode,
                        wifiOnlyDownloads = prefs.wifiOnlyDownloads,
                        postSessionsToFeed = prefs.postSessionsToFeed,
                        kompaktPreviewMode = prefs.kompaktPreviewMode,
                        formatting = prefs.formatting,
                    )
                }
            }
        }
        viewModelScope.launch {
            preferences.feedMarkSeenOnFlipFlow.collect { markSeen ->
                _uiState.update { it.copy(feedMarkSeenOnFlip = markSeen) }
            }
        }
        viewModelScope.launch {
            preferences.darkAppIconFlow.collect { darkIcon ->
                _uiState.update { it.copy(darkAppIcon = darkIcon) }
            }
        }
        viewModelScope.launch {
            preferences.footerMetricModeFlow.collect { mode ->
                _uiState.update { it.copy(footerMetricMode = mode) }
            }
        }
        viewModelScope.launch {
            preferences.readingCharsPerMinuteFlow.collect { cpm ->
                _uiState.update { it.copy(readingCharsPerMinute = cpm) }
            }
        }
        viewModelScope.launch {
            preferences.animateGifsFlow.collect { enabled ->
                _uiState.update { it.copy(animateGifs = enabled) }
            }
        }
    }

    fun cycleFooterMetricMode() {
        val isBook = _uiState.value.activeDoc?.isBook == true
        val next = _uiState.value.footerMetricMode.next(isBook = isBook)
        preferences.setFooterMetricMode(next)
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
        _uiState.update { it.copy(selectedTab = tab) }
        if (prevTab != tab && tab == HomeTab.FEED && authStore.isLoggedIn) {
            val now = nowMs()
            if (lastForegroundSyncAttemptMs == 0L || now - lastForegroundSyncAttemptMs >= FOREGROUND_SYNC_COOLDOWN_MS) {
                lastForegroundSyncAttemptMs = now
                syncNow(forceFull = false)
            }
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

    fun setFeedUnseenPage(targetPage: Int) {
        val state = _uiState.value
        val items = state.feedUnseenArticles
        val totalPages = homePageCount(items.size, FEED_ITEMS_PER_PAGE)
        val clampedTarget = targetPage.coerceIn(0, totalPages - 1)
        val prevPage = state.feedUnseenPage.coerceIn(0, totalPages - 1)

        if (clampedTarget > prevPage && state.feedMarkSeenOnFlip && items.isNotEmpty()) {
            val startIdx = prevPage * FEED_ITEMS_PER_PAGE
            val endIdx = minOf((prevPage + 1) * FEED_ITEMS_PER_PAGE, items.size)
            if (startIdx < endIdx) {
                val pageIds = items.subList(startIdx, endIdx).map { it.id }
                _sessionSeenIds.update { it + pageIds }
                viewModelScope.launch {
                    syncCoordinator.markArticlesSeen(pageIds, flushImmediately = false)
                }
                scheduleFeedSeenFlush()
            }
        }
        _uiState.update {
            it.copy(
                feedUnseenPage = clampedTarget,
                sessionSeenIds = _sessionSeenIds.value,
            )
        }
    }

    fun setFeedSeenPage(page: Int) {
        _uiState.update { cur ->
            val maxPage = homePageCount(cur.feedSeenArticles.size, FEED_ITEMS_PER_PAGE) - 1
            cur.copy(feedSeenPage = page.coerceIn(0, maxPage))
        }
    }

    fun advancePastFinalFeedUnseenPage() {
        val state = _uiState.value
        if (state.feedUnseenArticles.isEmpty() || !state.feedMarkSeenOnFlip) return
        val totalPages = homePageCount(state.feedUnseenArticles.size, FEED_ITEMS_PER_PAGE)
        val activePage = state.feedUnseenPage.coerceIn(0, totalPages - 1)
        val startIdx = activePage * FEED_ITEMS_PER_PAGE
        val finalPageIds = if (startIdx < state.feedUnseenArticles.size) {
            state.feedUnseenArticles.subList(startIdx, state.feedUnseenArticles.size).map { it.id }
        } else {
            emptyList()
        }
        feedSeenFlushJob?.cancel()
        feedSeenFlushJob = null
        _sessionSeenIds.value = emptySet()
        _uiState.update {
            it.copy(
                feedUnseenPage = 0,
                sessionSeenIds = emptySet(),
            )
        }
        viewModelScope.launch {
            if (finalPageIds.isNotEmpty()) {
                syncCoordinator.markArticlesSeen(finalPageIds, flushImmediately = true)
            }
            syncCoordinator.flushOutbox()
        }
    }

    fun setLaterPage(page: Int) {
        _uiState.update { cur ->
            val maxPage = homePageCount(cur.laterArticles.size, ARTICLES_PER_PAGE) - 1
            cur.copy(laterPage = page.coerceIn(0, maxPage))
        }
    }

    fun setArchivePage(page: Int) {
        _uiState.update { cur ->
            val maxPage = homePageCount(cur.archiveArticles.size, ARTICLES_PER_PAGE) - 1
            cur.copy(archivePage = page.coerceIn(0, maxPage))
        }
    }

    fun setBooksPage(page: Int) {
        _uiState.update { cur ->
            val maxPage = homePageCount(cur.activeBooks.size, BOOKS_PER_PAGE) - 1
            cur.copy(booksPage = page.coerceIn(0, maxPage))
        }
    }

    fun resetCurrentHomePageToZero() {
        val state = _uiState.value
        when (state.selectedTab) {
            HomeTab.FEED -> when (state.feedFilter) {
                FeedFilter.UNSEEN -> {
                    clearFeedSessionSeenAndFlush()
                    _uiState.update { it.copy(feedUnseenPage = 0) }
                }
                FeedFilter.SEEN -> setFeedSeenPage(0)
            }
            HomeTab.LATER -> when (state.articleFilter) {
                ArticleFilter.LATER -> setLaterPage(0)
                ArticleFilter.ARCHIVE -> setArchivePage(0)
            }
            HomeTab.BOOKS -> setBooksPage(0)
        }
    }

    fun syncNow(forceFull: Boolean = false) {
        if (!authStore.isLoggedIn) return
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
        paginateJob?.cancel()
        progressPersistJob?.cancel()
        progressPersistJob = null
        lastViewportSpec = null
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

        if (doc.isFeed) {
            _sessionSeenIds.update { it + doc.id }
            viewModelScope.launch {
                syncCoordinator.markArticlesSeen(listOf(doc.id), flushImmediately = true)
            }
        }

        _uiState.update {
            it.copy(
                route = AppRoute.Reader(doc.id),
                activeDoc = doc,
                isDownloadingDocument = !doc.isDownloaded,
                isLoadingDocument = true,
                documentLoadError = null,
                parsedDocument = null,
                paginatedDocument = null,
                currentReaderPage = 0,
                anchoredProgress = doc.readingProgress.coerceIn(0f, 1f),
                showOverlay = false,
                showFormattingSheet = false,
                confirmAction = ConfirmAction.NONE,
                tocPage = 0,
                sessionSeenIds = _sessionSeenIds.value,
            )
        }

        loadDocumentJob = viewModelScope.launch {
            try {
                val (freshDoc, hasLocal) = withContext(ioDispatcher) {
                    val loaded = documentDao.getById(doc.id) ?: doc
                    loaded to downloadManager.hasValidLocalContent(loaded)
                }
                val readyDoc = if (hasLocal) {
                    _uiState.update { it.copy(activeDoc = freshDoc, isDownloadingDocument = false) }
                    freshDoc
                } else {
                    _uiState.update { it.copy(activeDoc = freshDoc, isDownloadingDocument = true) }
                    val downloaded = syncCoordinator.downloadDocumentNow(doc.id)
                        ?: throw IllegalStateException("Download failed for ${freshDoc.title}")
                    _uiState.update { it.copy(activeDoc = downloaded, isDownloadingDocument = false) }
                    downloaded
                }

                val parsed = downloadManager.loadParsedDocument(readyDoc)
                val latestEntity = withContext(ioDispatcher) { documentDao.getById(doc.id) ?: readyDoc }
                _uiState.update { cur ->
                    if (cur.activeDoc?.id != doc.id) cur
                    else cur.copy(
                        activeDoc = latestEntity,
                        parsedDocument = parsed,
                        isDownloadingDocument = false,
                        isLoadingDocument = false,
                        documentLoadError = null,
                    )
                }
                lastViewportSpec?.let { spec ->
                    paginateReaderViewport(
                        viewportWidthPx = spec.widthPx,
                        viewportHeightPx = spec.heightPx,
                        density = spec.density,
                        scaledDensity = spec.scaledDensity,
                        footerReservePx = spec.footerReservePx,
                    )
                }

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
                            downloadManager.loadParsedDocument(refreshedEntity)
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
                            lastViewportSpec?.let { spec ->
                                paginateReaderViewport(
                                    viewportWidthPx = spec.widthPx,
                                    viewportHeightPx = spec.heightPx,
                                    density = spec.density,
                                    scaledDensity = spec.scaledDensity,
                                    footerReservePx = spec.footerReservePx,
                                )
                            }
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
    ) {
        if (viewportWidthPx <= 0 || viewportHeightPx <= 0) return
        lastViewportSpec = ViewportSpec(
            widthPx = viewportWidthPx,
            heightPx = viewportHeightPx,
            density = density,
            scaledDensity = scaledDensity,
            footerReservePx = footerReservePx,
        )
        val state = _uiState.value
        val parsed = state.parsedDocument ?: return

        val formatting = state.formatting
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
                )
            }
            val resolvedPage = paginated.pageIndexForProgress(targetProgress)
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
                    pageChars = pageCharCount(paginated, resolvedPage),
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

    private fun goToReaderPageInternal(
        pageIndex: Int,
        recordPaceSample: Boolean,
    ) {
        val state = _uiState.value
        val paginated = state.paginatedDocument ?: return
        val doc = state.activeDoc ?: return
        val total = paginated.pageCount.coerceAtLeast(1)
        val clamped = pageIndex.coerceIn(0, total - 1)
        val previousPage = state.currentReaderPage
        val newProgress = paginated.progressForPage(clamped)

        _uiState.update {
            it.copy(
                currentReaderPage = clamped,
                anchoredProgress = newProgress,
            )
        }

        if (recordPaceSample) {
            if (clamped != previousPage) {
                readingPaceTracker.onPageChanged(
                    docId = doc.id,
                    newPageIndex = clamped,
                    newPageChars = pageCharCount(paginated, clamped),
                    currentCpm = state.readingCharsPerMinute,
                    isActive = isReaderPageActivelyVisible(),
                )?.let { updatedCpm ->
                    preferences.setReadingCharsPerMinute(updatedCpm)
                }
            }
        } else {
            readingPaceTracker.onPageDisplayed(
                docId = doc.id,
                pageIndex = clamped,
                pageChars = pageCharCount(paginated, clamped),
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
        if (cur.currentReaderPage < total - 1) {
            goToReaderPage(cur.currentReaderPage + 1)
        }
    }

    fun prevReaderPage() {
        val cur = _uiState.value
        if (cur.paginatedDocument == null) return
        if (cur.currentReaderPage > 0) {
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

        _uiState.update {
            it.copy(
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
            )
        }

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

    fun saveActiveFeedArticleToLater() {
        val doc = _uiState.value.activeDoc ?: return
        if (!doc.isFeed) return
        _sessionSeenIds.update { it - doc.id }
        _uiState.update { cur ->
            if (cur.activeDoc?.id != doc.id) {
                cur.copy(sessionSeenIds = _sessionSeenIds.value)
            } else {
                cur.copy(
                    activeDoc = doc.copy(location = DocumentLocations.LATER, isSeen = true),
                    showOverlay = false,
                    confirmAction = ConfirmAction.NONE,
                    sessionSeenIds = _sessionSeenIds.value,
                )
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
        _sessionSeenIds.update { it - doc.id }
        _uiState.update {
            it.copy(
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
                sessionSeenIds = _sessionSeenIds.value,
            )
        }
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

        _uiState.update {
            it.copy(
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
            )
        }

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

    private fun cancelReaderJobsAndCaches() {
        cancelLockedSessionSplitTimer()
        loadDocumentJob?.cancel()
        paginateJob?.cancel()
        progressPersistJob?.cancel()
        progressPersistJob = null
        lastViewportSpec = null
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
            goToReaderPageInternal(targetPage, recordPaceSample = false)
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
                when (state.selectedTab) {
                    HomeTab.FEED -> when (state.feedFilter) {
                        FeedFilter.UNSEEN -> setFeedUnseenPage(state.feedUnseenPage - 1)
                        FeedFilter.SEEN -> setFeedSeenPage(state.feedSeenPage - 1)
                    }
                    HomeTab.LATER -> when (state.articleFilter) {
                        ArticleFilter.LATER -> setLaterPage(state.laterPage - 1)
                        ArticleFilter.ARCHIVE -> setArchivePage(state.archivePage - 1)
                    }
                    HomeTab.BOOKS -> setBooksPage(state.booksPage - 1)
                }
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
                when (state.selectedTab) {
                    HomeTab.FEED -> when (state.feedFilter) {
                        FeedFilter.UNSEEN -> {
                            val totalPages = homePageCount(state.feedUnseenArticles.size, FEED_ITEMS_PER_PAGE)
                            val activePage = state.feedUnseenPage.coerceIn(0, totalPages - 1)
                            if (activePage >= totalPages - 1 &&
                                state.feedUnseenArticles.isNotEmpty() &&
                                state.feedMarkSeenOnFlip
                            ) {
                                advancePastFinalFeedUnseenPage()
                            } else {
                                setFeedUnseenPage(activePage + 1)
                            }
                        }
                        FeedFilter.SEEN -> setFeedSeenPage(state.feedSeenPage + 1)
                    }
                    HomeTab.LATER -> when (state.articleFilter) {
                        ArticleFilter.LATER -> setLaterPage(state.laterPage + 1)
                        ArticleFilter.ARCHIVE -> setArchivePage(state.archivePage + 1)
                    }
                    HomeTab.BOOKS -> setBooksPage(state.booksPage + 1)
                }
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
        val session = sessionTracker.onScreenInteractive(interactive)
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
        if (state.route.isDocumentSessionRoute()) {
            ensureBookSessionActive(state)
        }
        if (authStore.isLoggedIn) {
            val now = nowMs()
            if (lastForegroundSyncAttemptMs == 0L || now - lastForegroundSyncAttemptMs >= FOREGROUND_SYNC_COOLDOWN_MS) {
                syncNow(forceFull = false)
            } else {
                viewModelScope.launch {
                    syncCoordinator.flushOutbox()
                }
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
        } else if (hadPendingFeedSeenFlush) {
            viewModelScope.launch {
                syncCoordinator.flushOutbox()
            }
        }
    }

    fun setNightMode(enabled: Boolean) = preferences.setNightMode(enabled)
    fun setDarkAppIcon(darkIcon: Boolean) = preferences.setDarkAppIcon(darkIcon)
    fun setWifiOnlyDownloads(wifiOnly: Boolean) = preferences.setWifiOnlyDownloads(wifiOnly)
    fun setPostSessionsToFeed(postToFeed: Boolean) = preferences.setPostSessionsToFeed(postToFeed)
    fun setFeedMarkSeenOnFlip(enabled: Boolean) = preferences.setFeedMarkSeenOnFlip(enabled)
    fun setFontFamily(family: ReaderFontFamily) = preferences.setFontFamily(family)
    fun setFontSizeSp(sizeSp: Int) = preferences.setFontSizeSp(sizeSp)
    fun setLineHeightMultiplier(multiplier: Float) = preferences.setLineHeightMultiplier(multiplier)
    fun setMarginPreset(preset: MarginPreset) = preferences.setMarginPreset(preset)
    fun setJustified(justified: Boolean) = preferences.setJustified(justified)
    fun setAnimateGifs(enabled: Boolean) = preferences.setAnimateGifs(enabled)
    fun setKompaktPreviewMode(mode: KompaktPreviewMode) = preferences.setKompaktPreviewMode(mode)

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
        paginateJob?.cancel()
        progressPersistJob?.cancel()
        progressPersistJob = null
        lastViewportSpec = null
        feedSeenFlushJob?.cancel()
        feedSeenFlushJob = null
        _sessionSeenIds.value = emptySet()
        readingPaceTracker.clearSession()
        lastForegroundSyncAttemptMs = 0L
        viewModelScope.launch {
            syncCoordinator.signOutAndClearLocalData()
            pageLayoutEngine.clearCache()
            _uiState.update {
                ReaderUiState(
                    isLoggedIn = false,
                    route = AppRoute.Login,
                    selectedTab = preferences.selectedHomeTabFlow.value.toHomeTab(),
                    nightMode = preferences.nightModeFlow.value,
                    darkAppIcon = preferences.darkAppIconFlow.value,
                    wifiOnlyDownloads = preferences.wifiOnlyDownloadsFlow.value,
                    postSessionsToFeed = preferences.postSessionsToFeedFlow.value,
                    feedMarkSeenOnFlip = preferences.feedMarkSeenOnFlipFlow.value,
                    animateGifs = preferences.animateGifsFlow.value,
                    isScreenInteractive = isScreenInteractive,
                    kompaktPreviewMode = preferences.kompaktPreviewModeFlow.value,
                    formatting = preferences.formattingFlow.value,
                    footerMetricMode = preferences.footerMetricModeFlow.value,
                    readingCharsPerMinute = preferences.readingCharsPerMinuteFlow.value,
                )
            }
        }
    }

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

    private fun AppRoute.isDocumentSessionRoute(): Boolean =
        this is AppRoute.Reader || this is AppRoute.Toc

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
        if (flushOutbox && (hadSessionSeen || hadPendingDebounce)) {
            viewModelScope.launch {
                syncCoordinator.flushOutbox()
            }
        }
    }

    private fun scheduleFeedSeenFlush() {
        feedSeenFlushJob?.cancel()
        feedSeenFlushJob = viewModelScope.launch {
            delay(FEED_SEEN_FLUSH_DEBOUNCE_MS)
            syncCoordinator.flushOutbox()
        }
    }

    private data class LibrarySnapshot(
        val feedDocs: List<ReaderDocumentEntity>,
        val sessionSeenIds: Set<String>,
        val later: List<ReaderDocumentEntity>,
        val archive: List<ReaderDocumentEntity>,
        val books: List<ReaderDocumentEntity>,
        val downloads: Set<String>,
        val syncing: Boolean,
    )

    private data class PrefSnapshot(
        val nightMode: Boolean,
        val wifiOnlyDownloads: Boolean,
        val postSessionsToFeed: Boolean,
        val kompaktPreviewMode: KompaktPreviewMode,
        val formatting: ReaderFormatting,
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
        const val FEED_ITEMS_PER_PAGE = 4
        const val ARTICLES_PER_PAGE = 6
        const val BOOKS_PER_PAGE = 4
        private const val PROGRESS_PERSIST_DEBOUNCE_MS = 400L
        private const val FEED_SEEN_FLUSH_DEBOUNCE_MS = 1_500L
        private const val FOREGROUND_SYNC_COOLDOWN_MS = 5 * 60_000L

        fun homePageCount(itemCount: Int, pageSize: Int): Int =
            if (itemCount <= 0) 1 else (itemCount + pageSize - 1) / pageSize
    }
}

private fun HomeTabKey.toHomeTab(): HomeTab = when (this) {
    HomeTabKey.FEED -> HomeTab.FEED
    HomeTabKey.LATER -> HomeTab.LATER
    HomeTabKey.BOOKS -> HomeTab.BOOKS
}

private fun HomeTab.toPreferenceKey(): HomeTabKey = when (this) {
    HomeTab.FEED -> HomeTabKey.FEED
    HomeTab.LATER -> HomeTabKey.LATER
    HomeTab.BOOKS -> HomeTabKey.BOOKS
}
