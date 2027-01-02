package com.epod.reader.ui

import android.content.ContextWrapper
import com.epod.eink.security.EphemeralMemorySharedPreferences
import com.epod.eink.ui.components.EInkButtonTone
import com.epod.eink.ui.components.SETTINGS_MAX_SECTION_SPACING_DP
import com.epod.eink.ui.components.SETTINGS_MIN_SECTION_SPACING_DP
import com.epod.eink.ui.components.computeSettingsVerticalRhythm
import com.epod.eink.ui.font.CustomFontStore
import com.epod.eink.ui.font.EInkFontCatalog
import com.epod.eink.ui.font.EInkFontSelection
import com.epod.eink.ui.font.EInkFontWeight
import com.epod.eink.ui.font.OpenTypeTableSniffer
import com.epod.eink.system.NetworkState
import com.epod.reader.backends.api.AuthSubmission
import com.epod.reader.backends.api.AuthVerificationResult
import com.epod.reader.backends.common.IsoTimestamps
import com.epod.reader.backends.common.SharedJson
import com.epod.reader.backends.common.sanitizeToken
import com.epod.reader.backends.common.sha256Hex
import com.epod.reader.backends.readwise.maskReadwiseToken
import com.epod.reader.backends.model.AccountId
import com.epod.reader.backends.model.AccountRecord
import com.epod.reader.backends.model.AuthCredentials
import com.epod.reader.backends.model.AuthSpec
import com.epod.reader.backends.model.BackendCapabilities
import com.epod.reader.backends.model.BackendDescriptor
import com.epod.reader.backends.model.BackendException
import com.epod.reader.backends.model.BackendSyncResult
import com.epod.reader.backends.model.ExtractedArticleContent
import com.epod.reader.backends.model.GReaderPreset
import com.epod.reader.backends.model.NormalizedArticleLocation
import com.epod.reader.backends.model.NormalizedBookShelf
import com.epod.reader.backends.model.ProviderType
import com.epod.reader.backends.model.TabSlot
import com.epod.reader.backends.model.TabSyncState
import com.epod.reader.data.prefs.AppPreferences
import com.epod.reader.data.db.BookLibraryItem
import com.epod.reader.data.db.BookShelfFilter
import com.epod.reader.data.db.BookSortOption
import com.epod.reader.data.db.BookStatus
import com.epod.reader.data.db.BookViewMode
import com.epod.reader.data.db.DocumentKinds
import com.epod.reader.data.db.DocumentLocations
import com.epod.reader.data.prefs.HomeTabKey
import com.epod.reader.data.db.MutationTypes
import com.epod.reader.data.db.ReaderDocumentEntity
import com.epod.reader.data.prefs.ReadingPaceTracker
import com.epod.reader.data.prefs.ReadingSessionTracker
import com.epod.reader.data.prefs.SessionCheckpointStore
import com.epod.reader.data.prefs.SharedPrefsAppPreferences
import com.epod.reader.data.sync.SyncCoordinator
import com.epod.reader.engine.model.DisplayConfigBucket
import com.epod.reader.engine.model.DisplayCutoutInsets
import com.epod.reader.engine.layout.PageLayoutEngine
import com.epod.reader.engine.model.ReaderFontFamily
import com.epod.reader.engine.model.ReaderFooterMetricMode
import com.epod.reader.engine.model.ReaderFormatting
import com.epod.reader.ui.screens.READER_SETTINGS_ESTIMATED_CONTENT_HEIGHT_DP
import com.epod.reader.ui.screens.READER_SETTINGS_GAP_COUNT
import com.epod.reader.ui.screens.TabConnectOption
import com.epod.reader.ui.screens.VisiblePageItemBounds
import com.epod.reader.ui.screens.buildFeedInlineActions
import com.epod.reader.ui.screens.buildLaterInlineActions
import com.epod.reader.ui.screens.buildTabConnectOptions
import com.epod.reader.ui.screens.computeArticleItemsPerPage
import com.epod.reader.ui.screens.computeArticleRowLayout
import com.epod.reader.ui.screens.computeReaderSettingsEstimatedContentHeightDp
import com.epod.reader.ui.screens.computeReaderSettingsGapCount
import com.epod.reader.ui.screens.computeVisibleReaderPageIndex
import com.epod.reader.ui.screens.extractBatteryPercent
import com.epod.reader.ui.screens.resolveActiveTocIndex
import com.epod.reader.ui.screens.shouldShowFetchFullArticle
import com.epod.reader.testutil.DEFAULT_TEST_NOW_MS
import com.epod.reader.testutil.DeterministicTestMeasurer
import com.epod.reader.testutil.FakeAssetDownloader
import com.epod.reader.testutil.FakeBackendProvider
import com.epod.reader.testutil.FakeBackendRegistry
import com.epod.reader.testutil.FakeBooksBackend
import com.epod.reader.testutil.FakeFeedBackend
import com.epod.reader.testutil.FakeLaterBackend
import com.epod.eink.testutil.FakeNetworkMonitor
import com.epod.reader.testutil.InMemoryAccountStore
import com.epod.reader.testutil.InMemoryAppPreferences
import com.epod.reader.testutil.InMemoryOutboxDao
import com.epod.reader.testutil.InMemoryReaderDocumentDao
import com.epod.reader.testutil.KOMPAKT_TEST_VIEWPORTS
import com.epod.reader.testutil.ReaderTestFixtures
import com.epod.reader.testutil.TEST_READWISE_BOOKS_CAPS
import com.epod.reader.testutil.TEST_READWISE_FEED_CAPS
import com.epod.reader.testutil.TEST_READWISE_LATER_CAPS
import com.epod.reader.testutil.TestSyncHarness
import com.epod.reader.testutil.testNormalizedBook
import com.epod.reader.testutil.testNormalizedDocument
import java.io.File
import java.nio.file.Files
import java.time.Instant
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import kotlinx.serialization.json.JsonPrimitive
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import com.epod.reader.ui.home.HomePaginationHelper
import com.epod.reader.ui.home.HomeScrollPosition
import com.epod.reader.ui.home.HomeSlice
import com.epod.reader.ui.state.AppRoute
import com.epod.reader.ui.state.ArticleFilter
import com.epod.reader.ui.state.ConfirmAction
import com.epod.reader.ui.state.FeedFilter
import com.epod.reader.ui.state.HomeTab


@OptIn(ExperimentalCoroutinesApi::class)
class ReaderViewModelLaterAndArchiveTest : ReaderViewModelTestBase() {

    @Test
    fun homePagination_handlesTabSwitchingAndVolumeKeyPageTurns() = runTest(testDispatcher) {
        val accountStore = InMemoryAccountStore.readwiseLegacy("tok")
        val initialLater = (1..8).map { idx ->
            ReaderDocumentEntity(
                id = "later_$idx",
                kind = DocumentKinds.ARTICLE,
                location = DocumentLocations.LATER,
                title = "Later Article $idx",
                sortTimestampMs = 1000L - idx,
            )
        }
        val initialArchive = (1..7).map { idx ->
            ReaderDocumentEntity(
                id = "arch_$idx",
                kind = DocumentKinds.ARTICLE,
                location = DocumentLocations.ARCHIVE,
                title = "Archived Article $idx",
                sortTimestampMs = 1000L - idx,
            )
        }
        val initialBooks = (1..5).map { idx ->
            ReaderDocumentEntity(
                id = "book_$idx",
                kind = DocumentKinds.BOOK,
                location = DocumentLocations.LATER,
                title = "Book $idx",
                sortTimestampMs = 1000L - idx,
            )
        }
        val harness = createHarness(
            accountStore = accountStore,
            initialDocs = initialLater + initialArchive + initialBooks,
        )
        advanceUntilIdle()

        assertEquals(AppRoute.Home, harness.viewModel.uiState.value.route)
        assertEquals(HomeTab.FEED, harness.viewModel.uiState.value.selectedTab)
        harness.viewModel.selectHomeTab(HomeTab.LATER)
        assertEquals(8, harness.viewModel.uiState.value.laterArticles.size)
        assertEquals(0, harness.viewModel.uiState.value.laterPage)

        // Volume Down advances Later page (8 items -> 2 pages of 4)
        assertTrue(harness.viewModel.onVolumeDownPressed())
        assertEquals(1, harness.viewModel.uiState.value.laterPage)
        // Clamped at max page
        assertTrue(harness.viewModel.onVolumeDownPressed())
        assertEquals(1, harness.viewModel.uiState.value.laterPage)

        // Switch to Archive filter (7 items -> 2 pages)
        harness.viewModel.selectArticleFilter(ArticleFilter.ARCHIVE)
        assertEquals(0, harness.viewModel.uiState.value.archivePage)
        harness.viewModel.onVolumeDownPressed()
        assertEquals(1, harness.viewModel.uiState.value.archivePage)
        harness.viewModel.resetCurrentHomePageToZero()
        assertEquals(0, harness.viewModel.uiState.value.archivePage)

        // Switch to Books tab (5 books -> 2 pages of 2x2)
        harness.viewModel.selectHomeTab(HomeTab.BOOKS)
        assertEquals(0, harness.viewModel.uiState.value.booksPage)
        harness.viewModel.onVolumeDownPressed()
        assertEquals(1, harness.viewModel.uiState.value.booksPage)
        harness.viewModel.onVolumeUpPressed()
        assertEquals(0, harness.viewModel.uiState.value.booksPage)
    }

    @Test
    fun twoStepConfirmation_archivesArticleAndMarksBookFinished() = runTest(testDispatcher) {
        val articleHtmlFile = File(tempDir, "art.html").apply {
            writeText("<p>Short article body.</p>")
        }
        val epubFile = File(tempDir, "fin.epub")
        ReaderTestFixtures.writeMinimalEpub(
            dest = epubFile,
            title = "Done Book",
            chapters = listOf("Chapter 1" to "<html><body><p>End of book.</p></body></html>"),
            includeNav = false,
        )

        val article = ReaderDocumentEntity(
            id = "art_fin",
            kind = DocumentKinds.ARTICLE,
            location = DocumentLocations.LATER,
            title = "Short Article",
            localContentPath = articleHtmlFile.absolutePath,
            isDownloaded = true,
        )
        val book = ReaderDocumentEntity(
            id = "book_fin",
            kind = DocumentKinds.BOOK,
            location = DocumentLocations.LATER,
            remoteBookId = "rw_fin",
            title = "Done Book",
            localContentPath = epubFile.absolutePath,
            isDownloaded = true,
        )

        val laterBackend = FakeLaterBackend()
        val booksBackend = FakeBooksBackend()
        val harness = createHarness(
            laterBackend = laterBackend,
            booksBackend = booksBackend,
            initialDocs = listOf(article, book),
        )
        advanceUntilIdle()

        // 1. Open article, request confirm, cancel, then request & confirm Archive
        harness.viewModel.openDocument(article)
        advanceUntilIdle()
        harness.viewModel.readerActions.requestConfirmAction()
        assertEquals(ConfirmAction.ARCHIVE_ARTICLE, harness.viewModel.uiState.value.confirmAction)
        harness.viewModel.readerActions.cancelConfirmAction()
        assertEquals(ConfirmAction.NONE, harness.viewModel.uiState.value.confirmAction)

        harness.viewModel.readerActions.requestConfirmAction()
        harness.viewModel.readerActions.confirmPendingAction()
        advanceUntilIdle()

        assertEquals(AppRoute.Home, harness.viewModel.uiState.value.route)
        assertEquals(DocumentLocations.ARCHIVE, harness.documentDao.getById("art_fin")?.location)
        assertTrue("art_fin" in laterBackend.archivedCalls)

        // 2. Open book, request confirm & finish
        harness.viewModel.openDocument(book)
        advanceUntilIdle()
        harness.viewModel.readerActions.requestConfirmAction()
        assertEquals(ConfirmAction.FINISH_BOOK, harness.viewModel.uiState.value.confirmAction)
        harness.viewModel.readerActions.confirmPendingAction()
        advanceUntilIdle()

        assertEquals(AppRoute.Home, harness.viewModel.uiState.value.route)
        val finishedBook = harness.documentDao.getById("book_fin")!!
        assertEquals("finished", finishedBook.shelf)
        assertTrue(finishedBook.isFinishedBook)
        assertEquals(1f, finishedBook.bookListProgress, 0.001f)
        assertEquals(listOf("book_fin"), harness.viewModel.uiState.value.books.map { it.id })
        assertEquals(NormalizedBookShelf.FINISHED, booksBackend.setBookStatusCalls.single { it.remoteBookId == "rw_fin" }.shelf)
    }

    @Test
    fun confirmPendingAction_withoutPriorRequestExecutesDefaultActionDirectly() = runTest(testDispatcher) {
        val laterHtmlFile = File(tempDir, "direct_later.html").apply {
            writeText("<html><body><p>Direct archive body.</p></body></html>")
        }
        val archivedHtmlFile = File(tempDir, "direct_archived.html").apply {
            writeText("<html><body><p>Direct move to later body.</p></body></html>")
        }
        val epubFile = File(tempDir, "direct_book.epub")
        ReaderTestFixtures.writeMinimalEpub(
            dest = epubFile,
            title = "Direct Book",
            chapters = listOf("Chapter 1" to "<html><body><p>Finished chapter text.</p></body></html>"),
            includeNav = false,
        )

        val laterArticle = ReaderDocumentEntity(
            id = "art_direct_later",
            kind = DocumentKinds.ARTICLE,
            location = DocumentLocations.LATER,
            title = "Direct Later Article",
            localContentPath = laterHtmlFile.absolutePath,
            isDownloaded = true,
        )
        val archivedArticle = ReaderDocumentEntity(
            id = "art_direct_arch",
            kind = DocumentKinds.ARTICLE,
            location = DocumentLocations.ARCHIVE,
            title = "Direct Archived Article",
            localContentPath = archivedHtmlFile.absolutePath,
            isDownloaded = true,
        )
        val book = ReaderDocumentEntity(
            id = "book_direct_fin",
            kind = DocumentKinds.BOOK,
            location = DocumentLocations.LATER,
            remoteBookId = "rw_direct_fin",
            title = "Direct Finish Book",
            localContentPath = epubFile.absolutePath,
            isDownloaded = true,
        )

        val laterBackend = FakeLaterBackend()
        val booksBackend = FakeBooksBackend()
        val harness = createHarness(
            laterBackend = laterBackend,
            booksBackend = booksBackend,
            initialDocs = listOf(laterArticle, archivedArticle, book),
        )
        advanceUntilIdle()

        // 1. Later article archives directly without requestConfirmAction()
        harness.viewModel.openDocument(laterArticle)
        advanceUntilIdle()
        assertEquals(ConfirmAction.NONE, harness.viewModel.uiState.value.confirmAction)
        harness.viewModel.readerActions.confirmPendingAction()
        advanceUntilIdle()
        assertEquals(AppRoute.Home, harness.viewModel.uiState.value.route)
        assertEquals(DocumentLocations.ARCHIVE, harness.documentDao.getById("art_direct_later")?.location)
        assertTrue("art_direct_later" in laterBackend.archivedCalls)

        // 2. Archived article moves to Later directly without requestConfirmAction()
        harness.viewModel.openDocument(archivedArticle)
        advanceUntilIdle()
        assertEquals(ConfirmAction.NONE, harness.viewModel.uiState.value.confirmAction)
        harness.viewModel.readerActions.confirmPendingAction()
        advanceUntilIdle()
        assertEquals(AppRoute.Home, harness.viewModel.uiState.value.route)
        assertEquals(DocumentLocations.LATER, harness.documentDao.getById("art_direct_arch")?.location)
        assertTrue(laterBackend.movedToLaterCalls.any { it.first == "art_direct_arch" })

        // 3. Book finishes directly without requestConfirmAction()
        harness.viewModel.openDocument(book)
        advanceUntilIdle()
        assertEquals(ConfirmAction.NONE, harness.viewModel.uiState.value.confirmAction)
        harness.viewModel.readerActions.confirmPendingAction()
        advanceUntilIdle()
        assertEquals(AppRoute.Home, harness.viewModel.uiState.value.route)
        assertEquals("finished", harness.documentDao.getById("book_direct_fin")?.shelf)
        assertEquals(NormalizedBookShelf.FINISHED, booksBackend.setBookStatusCalls.single { it.remoteBookId == "rw_direct_fin" }.shelf)
    }

    @Test
    fun navigationHierarchy_moveToLater_cancelledDebounceAndSignOut() = runTest(testDispatcher) {
        val longBody = (1..80).joinToString(" ") { "DebounceWord$it" }
        val laterHtml = File(tempDir, "later_nav.html").apply {
            writeText("<p>$longBody</p>")
        }
        val archivedHtml = File(tempDir, "arch_nav.html").apply {
            writeText("<p>Archived body.</p>")
        }
        val epubFile = File(tempDir, "nav_book.epub").apply {
            writeBytes(buildMinimalEpubBytes())
        }

        val laterDoc = ReaderDocumentEntity(
            id = "art_nav_later",
            kind = DocumentKinds.ARTICLE,
            location = DocumentLocations.LATER,
            title = "Later Nav",
            localContentPath = laterHtml.absolutePath,
            isDownloaded = true,
        )
        val archivedDoc = ReaderDocumentEntity(
            id = "art_nav_arch",
            kind = DocumentKinds.ARTICLE,
            location = DocumentLocations.ARCHIVE,
            title = "Arch Nav",
            localContentPath = archivedHtml.absolutePath,
            isDownloaded = true,
        )
        val bookDoc = ReaderDocumentEntity(
            id = "book_nav",
            kind = DocumentKinds.BOOK,
            location = DocumentLocations.LATER,
            title = "Book Nav",
            localContentPath = epubFile.absolutePath,
            isDownloaded = true,
        )

        val accountStore = InMemoryAccountStore.readwiseLegacy("tok")
        val laterBackend = FakeLaterBackend()
        val harness = createHarness(
            accountStore = accountStore,
            laterBackend = laterBackend,
            initialDocs = listOf(laterDoc, archivedDoc, bookDoc),
        )
        advanceUntilIdle()

        // 1. Settings -> UiFontPicker -> Settings -> DevSettings -> navigateBack() -> Settings -> Home
        assertTrue(harness.viewModel.uiState.value.isStatusBarVisible)
        harness.viewModel.openSettings()
        assertEquals(AppRoute.Settings, harness.viewModel.uiState.value.route)
        assertTrue(harness.viewModel.uiState.value.isStatusBarVisible)
        harness.viewModel.openUiFontPicker()
        assertEquals(AppRoute.UiFontPicker, harness.viewModel.uiState.value.route)
        harness.viewModel.navigateBack()
        assertEquals(AppRoute.Settings, harness.viewModel.uiState.value.route)
        harness.viewModel.openDevSettings()
        assertEquals(AppRoute.DevSettings, harness.viewModel.uiState.value.route)
        assertTrue(harness.viewModel.uiState.value.isStatusBarVisible)
        harness.viewModel.navigateBack()
        assertEquals(AppRoute.Settings, harness.viewModel.uiState.value.route)
        harness.viewModel.navigateBack()
        assertEquals(AppRoute.Home, harness.viewModel.uiState.value.route)
        assertTrue(harness.viewModel.uiState.value.isStatusBarVisible)

        // 2. Reader overlay/formatting/confirm navigateBack hierarchy + status bar visibility
        harness.viewModel.openDocument(bookDoc)
        advanceUntilIdle()
        assertFalse(harness.viewModel.uiState.value.isStatusBarVisible)
        harness.viewModel.readerActions.toggleFormattingSheet()
        assertTrue(harness.viewModel.uiState.value.isImmersiveReader)
        assertTrue(harness.viewModel.uiState.value.isStatusBarVisible)
        harness.viewModel.readerActions.hideReaderOverlay()
        assertFalse(harness.viewModel.uiState.value.isStatusBarVisible)
        harness.viewModel.readerActions.toggleReaderOverlay()
        harness.viewModel.readerActions.requestConfirmAction()
        assertEquals(ConfirmAction.FINISH_BOOK, harness.viewModel.uiState.value.confirmAction)
        assertTrue(harness.viewModel.uiState.value.showOverlay)
        assertTrue(harness.viewModel.uiState.value.isStatusBarVisible)

        harness.viewModel.navigateBack() // Dismiss ConfirmAction
        assertEquals(ConfirmAction.NONE, harness.viewModel.uiState.value.confirmAction)
        harness.viewModel.readerActions.toggleFormattingSheet()
        assertTrue(harness.viewModel.uiState.value.showFormattingSheet)
        assertTrue(harness.viewModel.uiState.value.isStatusBarVisible)
        harness.viewModel.navigateBack() // Dismiss FormattingSheet
        assertFalse(harness.viewModel.uiState.value.showFormattingSheet)
        assertTrue(harness.viewModel.uiState.value.showOverlay)
        assertTrue(harness.viewModel.uiState.value.isStatusBarVisible)
        harness.viewModel.navigateBack() // With only overlay visible, Back closes Reader -> Home directly
        advanceUntilIdle()
        assertEquals(AppRoute.Home, harness.viewModel.uiState.value.route)
        assertFalse(harness.viewModel.uiState.value.showOverlay)
        assertNull(harness.viewModel.uiState.value.activeDoc)
        assertTrue(harness.viewModel.uiState.value.isStatusBarVisible)

        // 2b. Toggling overlay on and pressing Back exits Reader in one step; active footnoteReturnAnchor intercepts first
        harness.viewModel.openDocument(laterDoc)
        advanceUntilIdle()
        harness.viewModel.readerActions.toggleReaderOverlay()
        assertTrue(harness.viewModel.uiState.value.showOverlay)
        assertTrue(harness.viewModel.uiState.value.isStatusBarVisible)
        harness.viewModel.navigateBack()
        advanceUntilIdle()
        assertEquals(AppRoute.Home, harness.viewModel.uiState.value.route)
        assertFalse(harness.viewModel.uiState.value.showOverlay)
        assertTrue(harness.viewModel.uiState.value.isStatusBarVisible)

        val footnoteHtml = File(tempDir, "fn_overlay_back.html").apply {
            writeText(
                "<p>Intro paragraph with footnote marker<sup id=\"fnr1\"><a href=\"#fn1\">1</a></sup>.</p>" +
                    (1..18).joinToString("") { "<p>Filler paragraph $it pushing the footnote definition onto another page.</p>" } +
                    "<div class=\"footnotes\"><ol><li id=\"fn1\"><p>1. Footnote target content. <a href=\"#fnr1\">&#8617;</a></p></li></ol></div>",
            )
        }
        val footnoteDoc = ReaderDocumentEntity(
            id = "art_nav_fn",
            kind = DocumentKinds.ARTICLE,
            location = DocumentLocations.LATER,
            title = "Footnote Nav",
            localContentPath = footnoteHtml.absolutePath,
            isDownloaded = true,
        )
        harness.documentDao.upsertAll(listOf(footnoteDoc))
        harness.viewModel.openDocument(footnoteDoc)
        advanceUntilIdle()
        harness.viewModel.readerActions.paginateReaderViewport(480, 700, 1.5f, 1.5f, 84)
        advanceUntilIdle()
        harness.viewModel.readerActions.openFootnote("fn1")
        harness.viewModel.readerActions.jumpToActiveFootnote()
        advanceUntilIdle()
        assertNotNull(harness.viewModel.uiState.value.footnoteReturnAnchor)
        harness.viewModel.readerActions.toggleReaderOverlay()
        assertTrue(harness.viewModel.uiState.value.showOverlay)
        harness.viewModel.navigateBack() // Returns from footnote jump instead of closing Reader
        advanceUntilIdle()
        assertEquals(AppRoute.Reader("art_nav_fn"), harness.viewModel.uiState.value.route)
        assertNull(harness.viewModel.uiState.value.footnoteReturnAnchor)
        harness.viewModel.navigateBack() // Even if overlay remained visible, next Back closes Reader -> Home
        advanceUntilIdle()
        assertEquals(AppRoute.Home, harness.viewModel.uiState.value.route)
        assertFalse(harness.viewModel.uiState.value.showOverlay)
        assertTrue(harness.viewModel.uiState.value.isStatusBarVisible)

        // 3. 400ms debounced goToReaderPage cancelled cleanly on confirmPendingAction (#17)
        harness.viewModel.openDocument(laterDoc)
        advanceUntilIdle()
        harness.viewModel.readerActions.paginateReaderViewport(320, 480, 1.5f, 1.5f, 64)
        advanceUntilIdle()
        assertTrue((harness.viewModel.uiState.value.paginatedDocument?.pageCount ?: 0) >= 2)
        harness.viewModel.readerActions.goToReaderPage(0)
        harness.viewModel.readerActions.nextReaderPage()
        // Confirm archive before 400ms debounce fires -> must cancel debounce and leave readingProgress = 1f
        advanceTimeBy(150L)
        harness.viewModel.readerActions.requestConfirmAction(ConfirmAction.ARCHIVE_ARTICLE)
        harness.viewModel.readerActions.confirmPendingAction()
        advanceUntilIdle()
        assertEquals(AppRoute.Home, harness.viewModel.uiState.value.route)
        val archivedLater = harness.documentDao.getById("art_nav_later")!!
        assertEquals(DocumentLocations.ARCHIVE, archivedLater.location)
        assertEquals(1f, archivedLater.readingProgress, 0.0001f)

        // 4. ConfirmAction.MOVE_TO_LATER moves archived article back to Later
        harness.viewModel.openDocument(archivedDoc)
        advanceUntilIdle()
        harness.viewModel.readerActions.requestConfirmAction()
        assertEquals(ConfirmAction.MOVE_TO_LATER, harness.viewModel.uiState.value.confirmAction)
        harness.viewModel.readerActions.confirmPendingAction()
        advanceUntilIdle()
        assertEquals(AppRoute.Home, harness.viewModel.uiState.value.route)
        assertEquals(DocumentLocations.LATER, harness.documentDao.getById("art_nav_arch")?.location)
        assertTrue(laterBackend.movedToLaterCalls.any { it.first == "art_nav_arch" })

        // 5. signOutAccount clears account, DB, and stays on Home with unbound tabs
        harness.viewModel.accountActions.signOutAccount(InMemoryAccountStore.LEGACY_ACCOUNT_ID)
        advanceUntilIdle()
        assertFalse(accountStore.hasAnyConfiguredTab())
        assertTrue(accountStore.accountsFlow.value.isEmpty())
        assertTrue(harness.documentDao.getAll().isEmpty())
        assertEquals(AppRoute.Home, harness.viewModel.uiState.value.route)
    }

    @Test
    fun toggleActiveDocumentFavorite_updatesStateImmediatelyWithoutConfirmAndPersistsTags() = runTest(testDispatcher) {
        val articleHtml = File(tempDir, "fav_article.html").apply {
            writeText("<html><body><p>Favorite test article.</p></body></html>")
        }
        val epubFile = File(tempDir, "fav_book.epub")
        ReaderTestFixtures.writeMinimalEpub(
            dest = epubFile,
            title = "Fav Book",
            chapters = listOf("Ch1" to "<html><body><p>Book chapter.</p></body></html>"),
            includeNav = false,
        )
        val favArticle = ReaderDocumentEntity(
            id = "art_fav",
            kind = DocumentKinds.ARTICLE,
            location = DocumentLocations.LATER,
            title = "Favorite Article",
            localContentPath = articleHtml.absolutePath,
            isDownloaded = true,
            isFavorite = true,
            tagsJson = """["favorite","reading"]""",
        )
        val plainBook = ReaderDocumentEntity(
            id = "book_plain",
            kind = DocumentKinds.BOOK,
            location = DocumentLocations.LATER,
            title = "Fav Book",
            localContentPath = epubFile.absolutePath,
            isDownloaded = true,
            isFavorite = false,
            tagsJson = """["philosophy"]""",
        )
        val laterBackend = FakeLaterBackend()
        val booksBackend = FakeBooksBackend()
        val harness = createHarness(
            laterBackend = laterBackend,
            booksBackend = booksBackend,
            initialDocs = listOf(favArticle, plainBook),
        )
        advanceUntilIdle()

        // 1. Opening a favorite doc exposes activeDoc.isFavorite == true immediately
        harness.viewModel.openDocument(favArticle)
        assertTrue(harness.viewModel.uiState.value.activeDoc?.isFavorite == true)
        advanceUntilIdle()
        assertTrue(harness.viewModel.uiState.value.activeDoc?.isFavorite == true)

        // 2. Toggling favorite sets isFavorite = false immediately without confirmAction or changing showOverlay
        harness.viewModel.readerActions.toggleReaderOverlay()
        assertTrue(harness.viewModel.uiState.value.showOverlay)
        harness.viewModel.readerActions.toggleActiveDocumentFavorite()
        assertFalse(harness.viewModel.uiState.value.activeDoc!!.isFavorite)
        assertEquals(ConfirmAction.NONE, harness.viewModel.uiState.value.confirmAction)
        assertTrue(harness.viewModel.uiState.value.showOverlay)
        advanceUntilIdle()

        assertFalse(harness.documentDao.getById("art_fav")!!.isFavorite)
        assertEquals(Triple("art_fav", false, """["favorite","reading"]"""), laterBackend.favoriteCalls[0])

        // 3. Toggling again re-adds favorite
        harness.viewModel.readerActions.toggleActiveDocumentFavorite()
        assertTrue(harness.viewModel.uiState.value.activeDoc!!.isFavorite)
        assertEquals(ConfirmAction.NONE, harness.viewModel.uiState.value.confirmAction)
        advanceUntilIdle()

        assertTrue(harness.documentDao.getById("art_fav")!!.isFavorite)
        assertEquals(true, laterBackend.favoriteCalls[1].second)

        // 4. Works identically for books
        harness.viewModel.openDocument(plainBook)
        assertFalse(harness.viewModel.uiState.value.activeDoc?.isFavorite == true)
        harness.viewModel.readerActions.toggleActiveDocumentFavorite()
        assertTrue(harness.viewModel.uiState.value.activeDoc!!.isFavorite)
        assertEquals(ConfirmAction.NONE, harness.viewModel.uiState.value.confirmAction)
        advanceUntilIdle()

        assertTrue(harness.documentDao.getById("book_plain")!!.isFavorite)
        assertEquals(Triple("book_plain", true, """["philosophy"]"""), booksBackend.favoriteCalls.single())
    }

    @Test
    fun toggleActiveDocumentFavorite_serializesRapidTogglesAndClearsOverrideAfterRemoteTagMerge() = runTest(testDispatcher) {
        val articleHtml = File(tempDir, "rapid_fav.html").apply {
            writeText("<html><body><p>Rapid favorite test.</p></body></html>")
        }
        val doc = ReaderDocumentEntity(
            id = "art_rapid",
            kind = DocumentKinds.ARTICLE,
            location = DocumentLocations.LATER,
            title = "Rapid Article",
            localContentPath = articleHtml.absolutePath,
            isDownloaded = true,
            isFavorite = false,
            tagsJson = """["reading"]""",
        )
        val firstFetchGate = CompletableDeferred<Unit>()
        var fetchCalls = 0
        val laterBackend = object : FakeLaterBackend(
            docById = mutableMapOf(
                "art_rapid" to testNormalizedDocument(
                    remoteId = "art_rapid",
                    tabSlot = TabSlot.LATER,
                    location = NormalizedArticleLocation.LATER,
                    title = "Rapid Article",
                    opaqueTagsJson = """["reading","deep-work"]""",
                ),
            ),
        ) {
            override suspend fun setFavorite(
                account: AccountRecord,
                remoteId: String,
                isFavorite: Boolean,
                knownOpaqueTagsJson: String,
            ): String {
                if (remoteId == "art_rapid") {
                    fetchCalls++
                    if (fetchCalls == 1) {
                        firstFetchGate.await()
                    }
                }
                super.setFavorite(account, remoteId, isFavorite, knownOpaqueTagsJson)
                return if (isFavorite) """["reading","deep-work","favorite"]""" else """["reading","deep-work"]"""
            }
        }
        val harness = createHarness(
            laterBackend = laterBackend,
            initialDocs = listOf(doc),
        )
        advanceUntilIdle()

        harness.viewModel.openDocument(doc)
        advanceUntilIdle()
        assertFalse(harness.viewModel.uiState.value.activeDoc!!.isFavorite)

        // 1. Rapid double-toggle while first network flush is suspended: false -> true -> false
        harness.viewModel.readerActions.toggleActiveDocumentFavorite()
        assertTrue(harness.viewModel.uiState.value.activeDoc!!.isFavorite)
        testDispatcher.scheduler.runCurrent()

        harness.viewModel.readerActions.toggleActiveDocumentFavorite()
        assertFalse(harness.viewModel.uiState.value.activeDoc!!.isFavorite)
        testDispatcher.scheduler.runCurrent()

        firstFetchGate.complete(Unit)
        advanceUntilIdle()

        // Final state must be false (matching tap 2) and include remote-merged "deep-work" tag
        assertFalse(harness.viewModel.uiState.value.activeDoc!!.isFavorite)
        assertFalse(harness.documentDao.getById("art_rapid")!!.isFavorite)
        assertEquals("""["reading","deep-work"]""", harness.viewModel.uiState.value.activeDoc!!.tagsJson)

        // 2. Toggle ON -> remote merges "deep-work" + "favorite" -> override must clear so later remote updates take effect
        harness.viewModel.readerActions.toggleActiveDocumentFavorite()
        assertTrue(harness.viewModel.uiState.value.activeDoc!!.isFavorite)
        advanceUntilIdle()
        assertTrue(harness.viewModel.uiState.value.activeDoc!!.isFavorite)
        assertEquals("""["reading","deep-work","favorite"]""", harness.viewModel.uiState.value.activeDoc!!.tagsJson)

        // Simulate subsequent remote sync removing "favorite" -> activeDoc must update to false (not stuck on override!)
        harness.documentDao.updateFavoriteState(
            id = "art_rapid",
            isFavorite = false,
            tagsJson = """["reading","deep-work"]""",
        )
        advanceUntilIdle()
        assertFalse(harness.viewModel.uiState.value.activeDoc!!.isFavorite)

        // 3. Toggle ON -> close and reopen same doc immediately -> openDocument preserves optimistic favorite state
        harness.viewModel.readerActions.toggleActiveDocumentFavorite()
        assertTrue(harness.viewModel.uiState.value.activeDoc!!.isFavorite)
        harness.viewModel.readerActions.closeReaderToHome()
        harness.viewModel.openDocument(doc) // passing stale doc(isFavorite = false)
        assertTrue(harness.viewModel.uiState.value.activeDoc!!.isFavorite)
        advanceUntilIdle()
        assertTrue(harness.viewModel.uiState.value.activeDoc!!.isFavorite)
    }

    @Test
    fun nonEInkMode_preservesHomeScrollPositionAcrossArticleOpenAndBack() = runTest(testDispatcher) {
        val feedDocs = (1..20).map { idx ->
            ReaderDocumentEntity(
                id = "feed_$idx",
                kind = DocumentKinds.ARTICLE,
                location = DocumentLocations.FEED,
                title = "Feed Article $idx",
                isSeen = false,
                feedPublishedAtMs = 100_000L - idx * 1_000L,
                sortTimestampMs = 100_000L - idx * 1_000L,
            )
        }
        val feedBackend = FakeFeedBackend(
            docById = mutableMapOf(
                "feed_13" to testNormalizedDocument(
                    remoteId = "feed_13",
                    tabSlot = TabSlot.FEED,
                    location = NormalizedArticleLocation.FEED,
                    title = "Feed Article 13",
                    htmlContent = "<p>Article body</p>",
                ),
            ),
        )
        val preferences = InMemoryAppPreferences().apply { setNonEInkMode(true) }
        val harness = createHarness(
            feedBackend = feedBackend,
            initialDocs = feedDocs,
            preferences = preferences,
        )
        advanceUntilIdle()

        val initialGen = harness.viewModel.getHomeScrollGeneration(HomeSlice.FEED_UNSEEN)
        harness.viewModel.markFeedArticlesSeenOnScroll(feedDocs.take(12).map { it.id })
        harness.viewModel.saveHomeScrollPosition(
            slice = HomeSlice.FEED_UNSEEN,
            firstVisibleItemIndex = 12,
            firstVisibleItemScrollOffset = 48,
            generation = initialGen,
        )
        assertEquals(
            HomeScrollPosition(12, 48),
            harness.viewModel.getHomeScrollPosition(HomeSlice.FEED_UNSEEN),
        )

        // Open article 13 and return to Home -> scroll position is retained
        harness.viewModel.openDocument(feedDocs[12])
        advanceUntilIdle()
        assertEquals(AppRoute.Reader("feed_13"), harness.viewModel.uiState.value.route)

        harness.viewModel.readerActions.closeReaderToHome()
        advanceUntilIdle()
        assertEquals(AppRoute.Home, harness.viewModel.uiState.value.route)
        assertEquals(
            HomeScrollPosition(12, 48),
            harness.viewModel.getHomeScrollPosition(HomeSlice.FEED_UNSEEN),
        )
        assertEquals(initialGen, harness.viewModel.getHomeScrollGeneration(HomeSlice.FEED_UNSEEN))

        // Open Settings and go back -> scroll position is still retained
        harness.viewModel.openSettings()
        harness.viewModel.navigateBack()
        assertEquals(
            HomeScrollPosition(12, 48),
            harness.viewModel.getHomeScrollPosition(HomeSlice.FEED_UNSEEN),
        )

        // Switching Feed filter clears sessionSeenIds and resets FEED_UNSEEN scroll; stale dispose write is ignored
        harness.viewModel.selectFeedFilter(FeedFilter.SEEN)
        val newGen = harness.viewModel.getHomeScrollGeneration(HomeSlice.FEED_UNSEEN)
        assertTrue(newGen > initialGen)
        assertEquals(HomeScrollPosition.ZERO, harness.viewModel.getHomeScrollPosition(HomeSlice.FEED_UNSEEN))

        harness.viewModel.saveHomeScrollPosition(
            slice = HomeSlice.FEED_UNSEEN,
            firstVisibleItemIndex = 12,
            firstVisibleItemScrollOffset = 48,
            generation = initialGen,
        )
        assertEquals(
            "Stale DisposableEffect onDispose write must not overwrite reset scroll position",
            HomeScrollPosition.ZERO,
            harness.viewModel.getHomeScrollPosition(HomeSlice.FEED_UNSEEN),
        )

        // Clamp helper protects against list shrinkage
        assertEquals(
            HomeScrollPosition(4, 0),
            HomeScrollPosition(12, 48).clampForItemCount(5),
        )
        assertEquals(
            HomeScrollPosition.ZERO,
            HomeScrollPosition(12, 48).clampForItemCount(0),
        )
    }

    @Test
    fun saveToLaterUnconfiguredToastAndFetchFullArticleFlow() = runTest(testDispatcher) {
        val healthyFeed = InMemoryAccountStore.readwiseLegacyRecord("tok_feed", AccountId("rw_feed"))
        val accountStore = InMemoryAccountStore.singleAccount(healthyFeed, TabSlot.FEED)
        val feedBackend = FakeFeedBackend(
            capabilities = TEST_READWISE_FEED_CAPS.copy(supportsManualFullTextFetch = true),
            fullArticleById = mutableMapOf(
                "art_feed_full" to ExtractedArticleContent(
                    htmlContent = "<p>Fetched complete article content for offline reading.</p>",
                    freshExtractedContentUrl = "https://example.com/full",
                ),
            ),
        )
        val feedHtml = File(tempDir, "short_feed.html").apply { writeText("<p>Summary snippet.</p>") }
        val feedDoc = ReaderDocumentEntity(
            id = "art_feed_full",
            kind = DocumentKinds.ARTICLE,
            location = DocumentLocations.FEED,
            tabSlot = TabSlot.FEED.name,
            accountId = healthyFeed.id.value,
            remoteId = "art_feed_full",
            title = "Snippet Feed Article",
            sourceName = "Blog",
            sourceUrl = "https://example.com/post",
            isDownloaded = true,
            localContentPath = feedHtml.absolutePath,
            isFullTextFetched = false,
        )
        val harness = createHarness(
            accountStore = accountStore,
            feedBackend = feedBackend,
            initialDocs = listOf(feedDoc),
        )
        advanceUntilIdle()

        // 1. Save to Later with unconfigured Later tab emits dedicated toast
        harness.viewModel.openDocument(feedDoc)
        advanceUntilIdle()
        harness.viewModel.readerActions.openLinkActionSheet("https://example.com/reference")
        harness.viewModel.readerActions.saveLinkUrlToLater("https://example.com/reference")
        assertNull(harness.viewModel.uiState.value.selectedLinkUrl)
        assertEquals(ReaderViewModel.UNCONFIGURED_LATER_TOAST, harness.viewModel.uiState.value.readerToastMessage)
        harness.viewModel.dismissReaderToast()
        assertNull(harness.viewModel.uiState.value.readerToastMessage)

        // 2. Fetch Full Article button visibility & full-article reload
        val supportedCaps = harness.viewModel.uiState.value.capabilitiesFor(TabSlot.FEED)
        assertTrue(shouldShowFetchFullArticle(harness.viewModel.uiState.value.activeDoc, supportedCaps))
        assertFalse(
            shouldShowFetchFullArticle(
                feedDoc.copy(kind = DocumentKinds.BOOK),
                supportedCaps,
            ),
        )
        assertFalse(
            shouldShowFetchFullArticle(
                feedDoc,
                supportedCaps.copy(supportsManualFullTextFetch = false),
            ),
        )

        harness.viewModel.readerActions.paginateReaderViewport(420, 640, 1.5f, 1.5f, 64)
        advanceUntilIdle()
        val initialPaginated = harness.viewModel.uiState.value.paginatedDocument
        assertNotNull(initialPaginated)

        harness.viewModel.readerActions.fetchFullArticleForActiveDoc()
        advanceTimeBy(100L)
        runCurrent()
        val afterFetch = harness.viewModel.uiState.value
        assertFalse(afterFetch.isFetchingFullArticle)
        assertTrue(afterFetch.activeDoc?.isFullTextFetched == true)
        assertTrue(
            "Button must stay available after full text is fetched so users can re-fetch",
            shouldShowFetchFullArticle(afterFetch.activeDoc, supportedCaps),
        )
        assertEquals("Full article loaded", afterFetch.readerToastMessage)
        assertEquals(0, afterFetch.currentReaderPage)
        assertEquals(0f, afterFetch.anchoredProgress, 0.0001f)
        assertEquals(listOf("art_feed_full" to null), feedBackend.fetchFullArticleCalls)
        val bodyText = afterFetch.parsedDocument?.blocks?.joinToString("\n") {
            (it as? com.epod.reader.engine.model.DocBlock.Paragraph)?.text?.plainText.orEmpty()
        }.orEmpty()
        assertTrue("Expected full text in parsedDocument, got: $bodyText", "Fetched complete article content" in bodyText)
        assertTrue(
            "PageLayoutEngine cache must be evicted & re-paginated for fetched content",
            afterFetch.paginatedDocument !== initialPaginated,
        )
        advanceUntilIdle()
        assertNull(harness.viewModel.uiState.value.readerToastMessage)

        // 3. Re-fetching an already-full-text article replaces local content and repaginates
        feedBackend.fullArticleById["art_feed_full"] = ExtractedArticleContent(
            htmlContent = "<article><p>Re-fetched rewritten article body.</p></article>",
            wordCount = 5,
        )
        harness.viewModel.readerActions.fetchFullArticleForActiveDoc()
        advanceTimeBy(100L)
        runCurrent()
        val afterRefetch = harness.viewModel.uiState.value
        assertFalse(afterRefetch.isFetchingFullArticle)
        assertTrue(afterRefetch.activeDoc?.isFullTextFetched == true)
        assertTrue(shouldShowFetchFullArticle(afterRefetch.activeDoc, supportedCaps))
        assertEquals("Full article loaded", afterRefetch.readerToastMessage)
        assertEquals(
            listOf("art_feed_full" to null, "art_feed_full" to null),
            feedBackend.fetchFullArticleCalls,
        )
        val refetchedBodyText = afterRefetch.parsedDocument?.blocks?.joinToString("\n") {
            (it as? com.epod.reader.engine.model.DocBlock.Paragraph)?.text?.plainText.orEmpty()
        }.orEmpty()
        assertTrue(
            "Expected re-fetched content in parsedDocument, got: $refetchedBodyText",
            "Re-fetched rewritten article body" in refetchedBodyText,
        )
        assertTrue(
            "PageLayoutEngine cache must be evicted & re-paginated on re-fetch",
            afterRefetch.paginatedDocument !== afterFetch.paginatedDocument,
        )
        advanceUntilIdle()
        assertNull(harness.viewModel.uiState.value.readerToastMessage)
    }

    @Test
    fun resolveContinueReadingLaterArticle_resolvesOnlyActiveLastReadArticleWithNoFallback() {
        assertNull(HomePaginationHelper.resolveContinueReadingLaterArticle(emptyList(), "any"))

        val feedArticle = ReaderDocumentEntity(
            id = "feed_art",
            tabSlot = TabSlot.FEED.name,
            kind = DocumentKinds.ARTICLE,
            location = DocumentLocations.FEED,
            title = "Feed Item",
            lastReadAtMs = 900_000L,
            readingProgress = 0.9f,
            addedAtMs = 900_000L,
        )
        val archiveArticle = ReaderDocumentEntity(
            id = "arch_art",
            tabSlot = TabSlot.LATER.name,
            kind = DocumentKinds.ARTICLE,
            location = DocumentLocations.ARCHIVE,
            title = "Archived Item",
            lastReadAtMs = 950_000L,
            readingProgress = 1.0f,
            addedAtMs = 950_000L,
        )
        val laterSlotBook = ReaderDocumentEntity(
            id = "later_book",
            tabSlot = TabSlot.LATER.name,
            kind = DocumentKinds.BOOK,
            location = DocumentLocations.LATER,
            title = "Book Item",
            lastReadAtMs = 999_000L,
            readingProgress = 0.8f,
            addedAtMs = 999_000L,
        )
        val unreadLater = ReaderDocumentEntity(
            id = "later_unread",
            tabSlot = TabSlot.LATER.name,
            kind = DocumentKinds.ARTICLE,
            location = DocumentLocations.LATER,
            title = "Unread Later",
            lastReadAtMs = 0L,
            readingProgress = 0f,
            addedAtMs = 800_000L,
        )
        val inProgressLater = ReaderDocumentEntity(
            id = "later_in_progress",
            tabSlot = TabSlot.LATER.name,
            kind = DocumentKinds.ARTICLE,
            location = DocumentLocations.LATER,
            title = "In Progress Later",
            lastReadAtMs = 500_000L,
            readingProgress = 0.6f,
            addedAtMs = 700_000L,
        )

        val poolWithInProgress = listOf(feedArticle, archiveArticle, laterSlotBook, unreadLater, inProgressLater)

        // Null, blank, missing, and non-active-Later IDs return null even when other in-progress Later articles exist
        assertNull(HomePaginationHelper.resolveContinueReadingLaterArticle(poolWithInProgress, null))
        assertNull(HomePaginationHelper.resolveContinueReadingLaterArticle(poolWithInProgress, "   "))
        assertNull(HomePaginationHelper.resolveContinueReadingLaterArticle(poolWithInProgress, "feed_art"))
        assertNull(HomePaginationHelper.resolveContinueReadingLaterArticle(poolWithInProgress, "arch_art"))
        assertNull(HomePaginationHelper.resolveContinueReadingLaterArticle(poolWithInProgress, "later_book"))
        assertNull(HomePaginationHelper.resolveContinueReadingLaterArticle(poolWithInProgress, "missing"))

        // Persisted ID (including padded whitespace) selects active Later article even with 0 progress & lastReadAtMs == 0
        assertEquals(
            "later_unread",
            HomePaginationHelper.resolveContinueReadingLaterArticle(poolWithInProgress, "  later_unread ")?.id,
        )
        assertEquals(
            "later_in_progress",
            HomePaginationHelper.resolveContinueReadingLaterArticle(poolWithInProgress, "later_in_progress")?.id,
        )
    }

    @Test
    fun laterTab_sortsByDateSavedAndTracksContinueReadingLifecycle() = runTest(testDispatcher) {
        val bodyHtml = (1..30).joinToString("") { "<p>Paragraph $it of a multi-page later essay for progress testing.</p>" }
        fun writeHtml(name: String): String = File(tempDir, "$name.html").apply {
            writeText(bodyHtml)
        }.absolutePath

        var now = 1_000_000L
        val prefs = InMemoryAppPreferences()
        val laterNewest = ReaderDocumentEntity(
            id = "later_newest",
            tabSlot = TabSlot.LATER.name,
            kind = DocumentKinds.ARTICLE,
            location = DocumentLocations.LATER,
            title = "Later Newest Saved",
            localContentPath = writeHtml("later_newest"),
            isDownloaded = true,
            addedAtMs = 30_000L,
            sortTimestampMs = 30_000L,
        )
        val laterMiddle = ReaderDocumentEntity(
            id = "later_middle",
            tabSlot = TabSlot.LATER.name,
            kind = DocumentKinds.ARTICLE,
            location = DocumentLocations.LATER,
            title = "Later Middle Saved",
            localContentPath = writeHtml("later_middle"),
            isDownloaded = true,
            addedAtMs = 20_000L,
            sortTimestampMs = 20_000L,
        )
        val laterOldest = ReaderDocumentEntity(
            id = "later_oldest",
            tabSlot = TabSlot.LATER.name,
            kind = DocumentKinds.ARTICLE,
            location = DocumentLocations.LATER,
            title = "Later Oldest Saved",
            localContentPath = writeHtml("later_oldest"),
            isDownloaded = true,
            addedAtMs = 10_000L,
            sortTimestampMs = 10_000L,
        )
        val archiveDoc = ReaderDocumentEntity(
            id = "arch_1",
            tabSlot = TabSlot.LATER.name,
            kind = DocumentKinds.ARTICLE,
            location = DocumentLocations.ARCHIVE,
            title = "Archived Item",
            localContentPath = writeHtml("arch_1"),
            isDownloaded = true,
            addedAtMs = 5_000L,
            sortTimestampMs = 50_000L,
        )
        val feedDoc = ReaderDocumentEntity(
            id = "feed_1",
            tabSlot = TabSlot.FEED.name,
            accountId = InMemoryAccountStore.LEGACY_ACCOUNT_ID.value,
            kind = DocumentKinds.ARTICLE,
            location = DocumentLocations.FEED,
            title = "Feed Item To Save",
            localContentPath = writeHtml("feed_1"),
            isDownloaded = true,
            isSeen = false,
            addedAtMs = 40_000L,
            feedPublishedAtMs = 40_000L,
            sortTimestampMs = 40_000L,
        )

        val feedBackend = FakeFeedBackend()
        val laterBackend = FakeLaterBackend()
        val initialDocs = listOf(laterOldest, laterNewest, laterMiddle, archiveDoc, feedDoc)
        val harness = createHarness(
            feedBackend = feedBackend,
            laterBackend = laterBackend,
            initialDocs = initialDocs,
            nowMs = { now },
            preferences = prefs,
        )
        advanceUntilIdle()

        // 1. Initial Later sort is addedAtMs DESC and Continue Reading starts empty
        assertEquals(
            listOf("later_newest", "later_middle", "later_oldest"),
            harness.viewModel.uiState.value.laterArticles.map { it.id },
        )
        assertNull(harness.viewModel.uiState.value.continueReadingLaterArticle)
        assertNull(prefs.lastReadLaterArticleIdFlow.value)

        // 2. Opening later_oldest, reading ahead, and closing back to Home updates Continue Reading and pins later_oldest first
        now += 5_000L
        harness.viewModel.openDocument(laterOldest)
        advanceUntilIdle()
        harness.viewModel.readerActions.paginateReaderViewport(480, 680, 1.5f, 1.5f, 84)
        advanceUntilIdle()
        assertTrue(harness.viewModel.uiState.value.paginatedDocument!!.pageCount >= 2)
        harness.viewModel.readerActions.goToReaderPage(1)
        advanceTimeBy(500L)
        val expectedOldestProgress = harness.viewModel.uiState.value.anchoredProgress
        assertTrue(expectedOldestProgress > 0f)
        harness.viewModel.readerActions.closeReaderToHome()
        advanceUntilIdle()

        assertEquals(
            listOf("later_oldest", "later_newest", "later_middle"),
            harness.viewModel.uiState.value.laterArticles.map { it.id },
        )
        assertEquals("later_oldest", prefs.lastReadLaterArticleIdFlow.value)
        assertEquals("later_oldest", harness.viewModel.uiState.value.continueReadingLaterArticle?.id)
        assertEquals(
            expectedOldestProgress,
            harness.viewModel.uiState.value.continueReadingLaterArticle!!.readingProgress,
            0.0001f,
        )

        // 3. Restarting ViewModel with persisted preferences + DB preserves continueReadingLaterArticle and pinned-first ordering
        val restartedHarness = createHarness(
            initialDocs = harness.documentDao.getAll(),
            nowMs = { now },
            preferences = prefs,
        )
        advanceUntilIdle()
        assertEquals("later_oldest", restartedHarness.viewModel.uiState.value.continueReadingLaterArticle?.id)
        assertEquals(
            listOf("later_oldest", "later_newest", "later_middle"),
            restartedHarness.viewModel.uiState.value.laterArticles.map { it.id },
        )

        // 4. Opening Feed or Archive article leaves lastReadLaterArticleId and Later pinning untouched
        harness.viewModel.openDocument(feedDoc)
        advanceUntilIdle()
        harness.viewModel.readerActions.closeReaderToHome()
        advanceUntilIdle()
        assertEquals("later_oldest", prefs.lastReadLaterArticleIdFlow.value)
        assertEquals("later_oldest", harness.viewModel.uiState.value.continueReadingLaterArticle?.id)
        assertEquals(
            listOf("later_oldest", "later_newest", "later_middle"),
            harness.viewModel.uiState.value.laterArticles.map { it.id },
        )

        harness.viewModel.openDocument(archiveDoc)
        advanceUntilIdle()
        harness.viewModel.readerActions.closeReaderToHome()
        advanceUntilIdle()
        assertEquals("later_oldest", prefs.lastReadLaterArticleIdFlow.value)
        assertEquals("later_oldest", harness.viewModel.uiState.value.continueReadingLaterArticle?.id)
        assertEquals(
            listOf("later_oldest", "later_newest", "later_middle"),
            harness.viewModel.uiState.value.laterArticles.map { it.id },
        )

        // 5. Opening later_middle switches Continue Reading to later_middle and restores later_oldest to date-saved order
        now += 5_000L
        harness.viewModel.openDocument(laterMiddle)
        advanceUntilIdle()
        harness.viewModel.readerActions.closeReaderToHome()
        advanceUntilIdle()
        assertEquals(
            listOf("later_middle", "later_newest", "later_oldest"),
            harness.viewModel.uiState.value.laterArticles.map { it.id },
        )
        assertEquals("later_middle", prefs.lastReadLaterArticleIdFlow.value)
        assertEquals("later_middle", harness.viewModel.uiState.value.continueReadingLaterArticle?.id)

        // 6. Archiving later_middle removes it immediately on Frame 0, clears persisted ID, and clears Continue Reading without falling back to later_oldest
        harness.viewModel.openDocument(laterMiddle)
        advanceUntilIdle()
        harness.viewModel.readerActions.requestConfirmAction(ConfirmAction.ARCHIVE_ARTICLE)
        harness.viewModel.readerActions.confirmPendingAction()
        val frame0ArchiveState = harness.viewModel.uiState.value
        assertEquals(AppRoute.Home, frame0ArchiveState.route)
        assertEquals(listOf("later_newest", "later_oldest"), frame0ArchiveState.laterArticles.map { it.id })
        assertNull(prefs.lastReadLaterArticleIdFlow.value)
        assertNull(frame0ArchiveState.continueReadingLaterArticle)
        advanceUntilIdle()
        assertNull(harness.viewModel.uiState.value.continueReadingLaterArticle)
        assertEquals(listOf("later_newest", "later_oldest"), harness.viewModel.uiState.value.laterArticles.map { it.id })

        val afterArchiveRestart = createHarness(
            initialDocs = harness.documentDao.getAll(),
            nowMs = { now },
            preferences = prefs,
        )
        advanceUntilIdle()
        assertNull(afterArchiveRestart.viewModel.uiState.value.continueReadingLaterArticle)
        assertEquals(
            listOf("later_newest", "later_oldest"),
            afterArchiveRestart.viewModel.uiState.value.laterArticles.map { it.id },
        )

        // 7. Saving an open Feed article in-place to Later sets lastReadLaterArticleId, Continue Reading, and pins it first
        now += 5_000L
        harness.viewModel.openDocument(feedDoc)
        advanceUntilIdle()
        harness.viewModel.readerActions.saveActiveFeedArticleToLater()
        advanceUntilIdle()
        assertEquals("feed_1", prefs.lastReadLaterArticleIdFlow.value)
        assertEquals("feed_1", harness.viewModel.uiState.value.continueReadingLaterArticle?.id)
        harness.viewModel.readerActions.closeReaderToHome()
        advanceUntilIdle()
        assertEquals(
            listOf("feed_1", "later_newest", "later_oldest"),
            harness.viewModel.uiState.value.laterArticles.map { it.id },
        )

        // 8. Deleted uncached Later article (404 on open) evicts itself and clears/falls back Continue Reading
        val laterDeleted = ReaderDocumentEntity(
            id = "later_deleted",
            tabSlot = TabSlot.LATER.name,
            accountId = InMemoryAccountStore.LEGACY_ACCOUNT_ID.value,
            kind = DocumentKinds.ARTICLE,
            location = DocumentLocations.LATER,
            title = "Deleted Later Article",
            isDownloaded = false,
            addedAtMs = 35_000L,
            sortTimestampMs = 35_000L,
        )
        val deletedPrefs = InMemoryAppPreferences().apply {
            setLastReadLaterArticleId("later_deleted")
        }
        val failingHarness = createHarness(
            laterBackend = FakeLaterBackend(deletedRemoteIds = mutableSetOf("later_deleted")),
            initialDocs = listOf(laterDeleted, laterOldest.copy(lastReadAtMs = 1_001_000L)),
            nowMs = { now },
            preferences = deletedPrefs,
            networkOnline = true,
        )
        advanceUntilIdle()
        assertEquals("later_deleted", failingHarness.viewModel.uiState.value.continueReadingLaterArticle?.id)

        failingHarness.viewModel.openDocument(laterDeleted)
        advanceUntilIdle()
        val postDeleteState = failingHarness.viewModel.uiState.value
        assertEquals(AppRoute.Home, postDeleteState.route)
        assertEquals(listOf("later_oldest"), postDeleteState.laterArticles.map { it.id })
        assertNull(deletedPrefs.lastReadLaterArticleIdFlow.value)
        assertNull(postDeleteState.lastReadLaterArticleId)
        assertNull(postDeleteState.continueReadingLaterArticle)

        // 9. Remotely archiving the current Continue Reading Later article in Room clears continueReadingLaterArticle without falling back
        val remoteArchivePrefs = InMemoryAppPreferences(lastReadLaterArticleId = "later_middle")
        val remoteHarness = createHarness(
            initialDocs = listOf(
                laterNewest,
                laterMiddle.copy(lastReadAtMs = 1_002_000L, readingProgress = 0.5f),
                laterOldest.copy(lastReadAtMs = 1_001_000L, readingProgress = 0.3f),
            ),
            nowMs = { now },
            preferences = remoteArchivePrefs,
        )
        advanceUntilIdle()
        assertEquals("later_middle", remoteHarness.viewModel.uiState.value.continueReadingLaterArticle?.id)
        remoteHarness.documentDao.upsert(
            laterMiddle.copy(
                location = DocumentLocations.ARCHIVE,
                readingProgress = 1f,
                lastReadAtMs = 1_003_000L,
            ),
        )
        advanceUntilIdle()
        assertNull(remoteHarness.viewModel.uiState.value.continueReadingLaterArticle)
        assertEquals(
            listOf("later_newest", "later_oldest"),
            remoteHarness.viewModel.uiState.value.laterArticles.map { it.id },
        )
    }

    @Test
    fun crossTabPageSizesRemainIndependentAndThreePerPageClampAndPrefetchWork() = runTest(testDispatcher) {
        val now = DEFAULT_TEST_NOW_MS
        val dayMs = 86_400_000L

        // 1. Cross-tab page sizes: changing Later (4 <-> 3) never drifts Feed pages, and vice versa
        val unseenDocs = (1..15).map { idx ->
            ReaderDocumentEntity(
                id = "xt_unseen_$idx",
                tabSlot = TabSlot.FEED.name,
                accountId = InMemoryAccountStore.LEGACY_ACCOUNT_ID.value,
                kind = DocumentKinds.ARTICLE,
                location = DocumentLocations.FEED,
                title = "XT Unseen $idx",
                isSeen = false,
                feedPublishedAtMs = idx * 1_000L,
            )
        }
        val seenDocs = (1..15).map { idx ->
            ReaderDocumentEntity(
                id = "xt_seen_$idx",
                tabSlot = TabSlot.FEED.name,
                accountId = InMemoryAccountStore.LEGACY_ACCOUNT_ID.value,
                kind = DocumentKinds.ARTICLE,
                location = DocumentLocations.FEED,
                title = "XT Seen $idx",
                isSeen = true,
                feedPublishedAtMs = (200 - idx) * 1_000L,
            )
        }
        val laterDocs = (1..15).map { idx ->
            ReaderDocumentEntity(
                id = "xt_later_$idx",
                tabSlot = TabSlot.LATER.name,
                accountId = InMemoryAccountStore.LEGACY_ACCOUNT_ID.value,
                kind = DocumentKinds.ARTICLE,
                location = DocumentLocations.LATER,
                title = "XT Later $idx",
                addedAtMs = (300 - idx) * 1_000L,
                sortTimestampMs = (300 - idx) * 1_000L,
            )
        }
        val archiveDocs = (1..15).map { idx ->
            ReaderDocumentEntity(
                id = "xt_arch_$idx",
                tabSlot = TabSlot.LATER.name,
                accountId = InMemoryAccountStore.LEGACY_ACCOUNT_ID.value,
                kind = DocumentKinds.ARTICLE,
                location = DocumentLocations.ARCHIVE,
                title = "XT Archive $idx",
                sortTimestampMs = (400 - idx) * 1_000L,
            )
        }
        val xtHarness = createHarness(
            initialDocs = unseenDocs + seenDocs + laterDocs + archiveDocs,
        )
        advanceUntilIdle()

        xtHarness.viewModel.setFeedSeenPage(2)
        xtHarness.viewModel.setFeedUnseenPage(1)
        xtHarness.viewModel.setLaterPage(1)
        xtHarness.viewModel.setArchivePage(1)
        advanceUntilIdle()

        // Switching Later 4 -> 3 -> 4 must not move Feed pages or mutate feedArticlesPerPage
        xtHarness.viewModel.setLaterArticlesPerPage(3)
        assertEquals(3, xtHarness.viewModel.uiState.value.laterArticlesPerPage)
        assertEquals(4, xtHarness.viewModel.uiState.value.feedArticlesPerPage)
        assertEquals(1, xtHarness.viewModel.uiState.value.feedUnseenPage)
        assertEquals(2, xtHarness.viewModel.uiState.value.feedSeenPage)

        // Setting Later page to 2 (3/page) while toggling Feed 4 -> 3 -> 4 must not move Later/Archive pages
        xtHarness.viewModel.setLaterPage(2)
        xtHarness.viewModel.setArchivePage(2)
        xtHarness.viewModel.setFeedArticlesPerPage(3)
        xtHarness.viewModel.setFeedArticlesPerPage(4)
        assertEquals(2, xtHarness.viewModel.uiState.value.laterPage)
        assertEquals(2, xtHarness.viewModel.uiState.value.archivePage)
        assertEquals(3, xtHarness.viewModel.uiState.value.laterArticlesPerPage)

        // 2. ConfirmAction.ARCHIVE_ARTICLE clamps laterPage 1 -> 0 when 4 items shrink to 3 at 3 rows/page
        val fourLaterDocs = (1..4).map { idx ->
            ReaderDocumentEntity(
                id = "arch3_later_$idx",
                tabSlot = TabSlot.LATER.name,
                accountId = InMemoryAccountStore.LEGACY_ACCOUNT_ID.value,
                kind = DocumentKinds.ARTICLE,
                location = DocumentLocations.LATER,
                title = "Arch3 Later $idx",
                addedAtMs = (100 - idx) * 1_000L,
                sortTimestampMs = (100 - idx) * 1_000L,
            )
        }
        val archClampHarness = createHarness(
            laterBackend = FakeLaterBackend(
                docById = mutableMapOf(
                    "arch3_later_4" to testNormalizedDocument(
                        remoteId = "arch3_later_4",
                        tabSlot = TabSlot.LATER,
                        location = NormalizedArticleLocation.LATER,
                        title = "Arch3 Later 4",
                        htmlContent = "<p>Article body for archiving.</p>",
                    ),
                ),
            ),
            initialDocs = fourLaterDocs,
        )
        advanceUntilIdle()
        archClampHarness.viewModel.setLaterArticlesPerPage(3)
        archClampHarness.viewModel.setLaterPage(1)
        assertEquals(1, archClampHarness.viewModel.uiState.value.laterPage)
        archClampHarness.viewModel.openDocument(fourLaterDocs[3])
        advanceUntilIdle()
        archClampHarness.viewModel.readerActions.requestConfirmAction(ConfirmAction.ARCHIVE_ARTICLE)
        archClampHarness.viewModel.readerActions.confirmPendingAction()
        advanceUntilIdle()
        assertEquals(3, archClampHarness.viewModel.uiState.value.laterArticles.size)
        assertEquals(0, archClampHarness.viewModel.uiState.value.laterPage)

        // 3. Archive & Feed Seen final-page detection and advancePastFinal*Page at 3 rows/page
        val apiArchiveDocs = (1..8).map { idx ->
            val ts = now - idx * 60_000L
            testNormalizedDocument(
                remoteId = "arch3_item_$idx",
                tabSlot = TabSlot.LATER,
                location = NormalizedArticleLocation.ARCHIVE,
                title = "Archive3 $idx",
                addedAtMs = ts,
                remoteUpdatedAtMs = ts,
            )
        }
        val apiFeedSeenDocs = (1..8).map { idx ->
            val ts = now - (idx + 5) * dayMs
            testNormalizedDocument(
                remoteId = "seen3_item_$idx",
                tabSlot = TabSlot.FEED,
                location = NormalizedArticleLocation.FEED,
                title = "FeedSeen3 $idx",
                isSeen = true,
                publishedAtMs = ts,
                addedAtMs = ts,
                remoteUpdatedAtMs = ts,
            )
        }
        val prefetchHarness = createHarness(
            feedBackend = FakeFeedBackend(feedDocs = apiFeedSeenDocs, feedPageSize = 4),
            laterBackend = FakeLaterBackend(archiveDocs = apiArchiveDocs, archivePageSize = 4),
            nowMs = { now },
        )
        advanceUntilIdle()
        prefetchHarness.viewModel.setFeedArticlesPerPage(3)
        prefetchHarness.viewModel.setLaterArticlesPerPage(3)

        // Archive: 4 loaded items at 3/page = pages 0..1
        prefetchHarness.viewModel.selectHomeTab(HomeTab.LATER)
        prefetchHarness.viewModel.syncTab(TabSlot.LATER)
        advanceUntilIdle()
        prefetchHarness.viewModel.selectArticleFilter(ArticleFilter.ARCHIVE)
        assertEquals(4, prefetchHarness.viewModel.uiState.value.archiveArticles.size)
        assertFalse(HomePaginationHelper.isAtFinalArchivePage(prefetchHarness.viewModel.uiState.value))
        prefetchHarness.viewModel.setArchivePage(1)
        assertTrue(HomePaginationHelper.isAtFinalArchivePage(prefetchHarness.viewModel.uiState.value))
        prefetchHarness.viewModel.advancePastFinalArchivePage()
        advanceUntilIdle()
        assertEquals(8, prefetchHarness.viewModel.uiState.value.archiveArticles.size)
        assertEquals(2, prefetchHarness.viewModel.uiState.value.archivePage)

        // Feed Seen: 4 loaded items at 3/page = pages 0..1
        prefetchHarness.viewModel.selectHomeTab(HomeTab.FEED)
        prefetchHarness.viewModel.syncTab(TabSlot.FEED)
        advanceUntilIdle()
        prefetchHarness.viewModel.selectFeedFilter(FeedFilter.SEEN)
        assertEquals(4, prefetchHarness.viewModel.uiState.value.feedSeenArticles.size)
        assertFalse(HomePaginationHelper.isAtFinalFeedSeenPage(prefetchHarness.viewModel.uiState.value))
        prefetchHarness.viewModel.setFeedSeenPage(1)
        assertTrue(HomePaginationHelper.isAtFinalFeedSeenPage(prefetchHarness.viewModel.uiState.value))
        prefetchHarness.viewModel.advancePastFinalFeedSeenPage()
        advanceUntilIdle()
        assertEquals(8, prefetchHarness.viewModel.uiState.value.feedSeenArticles.size)
        assertEquals(2, prefetchHarness.viewModel.uiState.value.feedSeenPage)
    }

    @Test
    fun orderLaterArticles_pinsActiveContinueReadingAndRestoresDateSavedOrder() {
        assertTrue(HomePaginationHelper.orderLaterArticles(emptyList(), null).isEmpty())

        val artA = ReaderDocumentEntity(
            id = "art_a",
            tabSlot = TabSlot.LATER.name,
            kind = DocumentKinds.ARTICLE,
            location = DocumentLocations.LATER,
            title = "A",
            addedAtMs = 10_000L,
        )
        val artB = artA.copy(id = "art_b", title = "B", addedAtMs = 30_000L)
        val artC = artA.copy(id = "art_c", title = "C", addedAtMs = 20_000L)
        val artTie1 = artA.copy(id = "art_tie_1", title = "Tie 1", addedAtMs = 20_000L)
        val archived = artA.copy(id = "arch", location = DocumentLocations.ARCHIVE, addedAtMs = 99_000L)
        val book = artA.copy(id = "book", kind = DocumentKinds.BOOK, addedAtMs = 99_000L)

        // Single-item list returned unchanged
        assertEquals(listOf(artA), HomePaginationHelper.orderLaterArticles(listOf(artA), artA))

        // Pinning artA puts it first; remaining items sorted by addedAtMs DESC, id ASC
        val pinnedA = HomePaginationHelper.orderLaterArticles(listOf(artB, artTie1, artA, artC), artA)
        assertEquals(listOf("art_a", "art_b", "art_c", "art_tie_1"), pinnedA.map { it.id })

        // Unpinning (null or non-Later/archived/book target) restores previously pinned artA to addedAtMs DESC order
        assertEquals(
            listOf("art_b", "art_c", "art_tie_1", "art_a"),
            HomePaginationHelper.orderLaterArticles(pinnedA, null).map { it.id },
        )
        assertEquals(
            listOf("art_b", "art_c", "art_tie_1", "art_a"),
            HomePaginationHelper.orderLaterArticles(pinnedA, archived).map { it.id },
        )
        assertEquals(
            listOf("art_b", "art_c", "art_tie_1", "art_a"),
            HomePaginationHelper.orderLaterArticles(pinnedA, book).map { it.id },
        )

        // Switching pinned article to artC moves artC to 0 and restores artA cleanly
        val pinnedC = HomePaginationHelper.orderLaterArticles(pinnedA, artC)
        assertEquals(listOf("art_c", "art_b", "art_tie_1", "art_a"), pinnedC.map { it.id })
    }

    @Test
    fun reconnectSync_handlesOfflineDeferralNetworkErrorAutoRetryCooldownOutboxFlushAndBackgroundStop() = runTest(testDispatcher) {
        val baseEpochMs = 1_763_500_000_000L
        val clock: () -> Long = { baseEpochMs + testScheduler.currentTime }

        // 1. Offline onForegroundStart() marks deferred sync without consuming cooldown -> reconnect false->true runs sync after 1500ms debounce
        val feedBackend1 = FakeFeedBackend()
        val laterBackend1 = FakeLaterBackend()
        val booksBackend1 = FakeBooksBackend()
        val harness1 = createHarness(
            feedBackend = feedBackend1,
            laterBackend = laterBackend1,
            booksBackend = booksBackend1,
            nowMs = clock,
            networkOnline = false,
        )
        advanceUntilIdle()

        harness1.viewModel.onForegroundStart()
        advanceUntilIdle()
        assertEquals(0, feedBackend1.syncCalls.size)
        assertEquals(0, laterBackend1.syncCalls.size)
        assertEquals(0, booksBackend1.syncCalls.size)

        harness1.networkMonitor.setState(isConnected = true)
        advanceTimeBy(ReaderViewModel.RECONNECT_SYNC_DEBOUNCE_MS - 1L)
        runCurrent()
        assertEquals("Must debounce reconnect sync for 1,500ms", 0, feedBackend1.syncCalls.size)

        advanceTimeBy(1L)
        advanceUntilIdle()
        assertEquals(1, feedBackend1.syncCalls.size)
        assertEquals(1, laterBackend1.syncCalls.size)
        assertEquals(1, booksBackend1.syncCalls.size)

        // Subsequent onForegroundStart() within 5m cooldown does not redundantly sync
        harness1.viewModel.onForegroundStart()
        advanceUntilIdle()
        assertEquals(1, feedBackend1.syncCalls.size)

        // 2. BackendException.Network during syncNow marks deferred sync (does NOT set needsReauth) -> reconnect false->true auto-retries within cooldown
        feedBackend1.failSyncException = BackendException.Network("Unable to resolve host \"readwise.io\"")
        harness1.viewModel.syncNow()
        advanceUntilIdle()
        assertEquals(2, feedBackend1.syncCalls.size)
        assertFalse(harness1.accountStore.accountFor(InMemoryAccountStore.LEGACY_ACCOUNT_ID)!!.needsReauth)
        assertFalse(harness1.viewModel.uiState.value.tabStatusBySlot[TabSlot.FEED]?.needsReauth == true)
        assertTrue(harness1.viewModel.uiState.value.syncError.orEmpty().contains("Unable to resolve host"))

        feedBackend1.failSyncException = null
        harness1.networkMonitor.setState(isConnected = false)
        runCurrent()
        harness1.networkMonitor.setState(isConnected = true)
        advanceTimeBy(ReaderViewModel.RECONNECT_SYNC_DEBOUNCE_MS)
        advanceUntilIdle()
        assertEquals("Expected deferred sync after BackendException.Network to auto-retry within cooldown", 3, feedBackend1.syncCalls.size)
        assertNull(harness1.viewModel.uiState.value.syncError)

        // 3. Offline local mutation queued within 5m cooldown flushes outbox automatically on reconnect while foregrounded (no redundant full sync)
        val laterHtml = File(tempDir, "reconnect_later.html").apply { writeText("<p>Body</p>") }
        val laterDoc = ReaderDocumentEntity(
            id = "later_rec_1",
            tabSlot = TabSlot.LATER.name,
            accountId = InMemoryAccountStore.LEGACY_ACCOUNT_ID.value,
            kind = DocumentKinds.ARTICLE,
            location = DocumentLocations.LATER,
            title = "Offline Archive Test",
            localContentPath = laterHtml.absolutePath,
            isDownloaded = true,
        )
        harness1.documentDao.upsert(laterDoc)
        advanceUntilIdle()

        harness1.networkMonitor.setState(isConnected = false)
        runCurrent()
        harness1.viewModel.openDocument(laterDoc)
        advanceUntilIdle()
        harness1.viewModel.readerActions.requestConfirmAction(ConfirmAction.ARCHIVE_ARTICLE)
        harness1.viewModel.readerActions.confirmPendingAction()
        advanceUntilIdle()
        assertTrue(laterBackend1.archivedCalls.isEmpty())
        assertTrue(harness1.outboxDao.getAllOrdered().any { it.docId == "later_rec_1" })

        harness1.networkMonitor.setState(isConnected = true)
        advanceTimeBy(ReaderViewModel.RECONNECT_SYNC_DEBOUNCE_MS)
        advanceUntilIdle()
        assertTrue("Expected offline queued archive to flush on reconnect", "later_rec_1" in laterBackend1.archivedCalls)
        assertTrue(harness1.outboxDao.getAllOrdered().isEmpty())
        assertEquals("Outbox flush within cooldown must not trigger full sync", 3, feedBackend1.syncCalls.size)

        // 4. Reconnect false->true while backgrounded (onBackgroundStop) triggers ZERO syncs until next onForegroundStart()
        val feedBackendBg = FakeFeedBackend()
        val harnessBg = createHarness(
            feedBackend = feedBackendBg,
            nowMs = clock,
            networkOnline = false,
        )
        advanceUntilIdle()

        harnessBg.viewModel.onForegroundStart()
        advanceUntilIdle()
        assertEquals(0, feedBackendBg.syncCalls.size)

        // First test cancelling an in-flight debounce timer when onBackgroundStop() arrives mid-debounce
        harnessBg.networkMonitor.setState(isConnected = true)
        advanceTimeBy(500L)
        harnessBg.viewModel.onBackgroundStop()
        advanceTimeBy(60_000L)
        advanceUntilIdle()
        assertEquals(0, feedBackendBg.syncCalls.size)

        // Now test false -> true reconnect entirely while backgrounded
        harnessBg.networkMonitor.setState(isConnected = false)
        runCurrent()
        harnessBg.networkMonitor.setState(isConnected = true)
        advanceTimeBy(60_000L)
        advanceUntilIdle()
        assertEquals("Backgrounded reconnect must trigger zero sync calls", 0, feedBackendBg.syncCalls.size)

        // Next onForegroundStart() while online executes the deferred sync immediately
        harnessBg.viewModel.onForegroundStart()
        advanceUntilIdle()
        assertEquals(1, feedBackendBg.syncCalls.size)
    }

    @Test
    fun toggleLaterArticleArchive_togglesArchiveAndRestoresWithPinPreservationAndSerialization() = runTest(testDispatcher) {
        val later1 = ReaderDocumentEntity(
            id = "lat_1",
            tabSlot = TabSlot.LATER.name,
            kind = DocumentKinds.ARTICLE,
            location = DocumentLocations.LATER,
            title = "Pinned Later Article",
            addedAtMs = 5_000L,
            localContentPath = File(tempDir, "lat_1.html").apply { writeText("<p>Later 1</p>") }.absolutePath,
            isDownloaded = true,
        )
        val laterOthers = (2..5).map { idx ->
            ReaderDocumentEntity(
                id = "lat_$idx",
                tabSlot = TabSlot.LATER.name,
                kind = DocumentKinds.ARTICLE,
                location = DocumentLocations.LATER,
                title = "Later Article $idx",
                addedAtMs = (5 - idx) * 1_000L,
            )
        }
        val archOther = ReaderDocumentEntity(
            id = "arch_existing",
            tabSlot = TabSlot.LATER.name,
            kind = DocumentKinds.ARTICLE,
            location = DocumentLocations.ARCHIVE,
            title = "Old Archived",
            addedAtMs = 100L,
            sortTimestampMs = 100L,
        )
        val laterBackend = FakeLaterBackend()
        val harness = createHarness(
            laterBackend = laterBackend,
            initialDocs = listOf(later1) + laterOthers + listOf(archOther),
        )
        harness.preferences.setLastReadLaterArticleId("lat_1")
        advanceUntilIdle()

        // Move to page 1 (5th item = lat_5); archiving lat_5 clamps laterPage 1 -> 0 and preserves Continue pin lat_1
        harness.viewModel.setLaterPage(1)
        runCurrent()
        assertEquals(1, harness.viewModel.uiState.value.laterPage)
        assertEquals("lat_1", harness.viewModel.uiState.value.continueReadingLaterArticle?.id)

        harness.viewModel.toggleLaterArticleArchive(laterOthers.last())
        runCurrent()
        assertEquals("Archived", harness.viewModel.uiState.value.homeToastMessage)
        assertEquals(0, harness.viewModel.uiState.value.laterPage)
        assertFalse("lat_5" in harness.viewModel.uiState.value.laterArticles.map { it.id })
        assertTrue("lat_5" in harness.viewModel.uiState.value.archiveArticles.map { it.id })
        assertEquals("lat_1", harness.viewModel.uiState.value.continueReadingLaterArticle?.id)
        advanceUntilIdle()
        assertEquals(DocumentLocations.ARCHIVE, harness.documentDao.getById("lat_5")!!.location)
        assertTrue("lat_5" in laterBackend.archivedCalls)

        // Archive -> Later restores to Later WITHOUT hijacking Continue Reading pin
        harness.viewModel.selectArticleFilter(ArticleFilter.ARCHIVE)
        harness.viewModel.toggleLaterArticleArchive(harness.viewModel.uiState.value.archiveArticles.first { it.id == "lat_5" })
        runCurrent()
        assertEquals("Moved to Saved", harness.viewModel.uiState.value.homeToastMessage)
        assertEquals("lat_1", harness.viewModel.uiState.value.continueReadingLaterArticle?.id)
        assertEquals("lat_1", harness.viewModel.uiState.value.laterArticles.first().id)
        assertTrue("lat_5" in harness.viewModel.uiState.value.laterArticles.map { it.id })
        advanceUntilIdle()
        assertEquals(DocumentLocations.LATER, harness.documentDao.getById("lat_5")!!.location)
        assertTrue(laterBackend.movedToLaterCalls.any { it.first == "lat_5" })

        // Archiving the pinned Continue Reading article itself clears lastReadLaterArticleId and prunes local file
        harness.viewModel.toggleLaterArticleArchive(later1)
        advanceUntilIdle()
        assertNull(harness.preferences.lastReadLaterArticleIdFlow.value)
        assertNull(harness.viewModel.uiState.value.continueReadingLaterArticle)
        assertFalse(harness.documentDao.getById("lat_1")!!.isDownloaded)

        // Rapid Archive -> Move to Later serialization on same docId preserves final state
        val rapidTarget = harness.viewModel.uiState.value.laterArticles.first { it.id == "lat_2" }
        harness.viewModel.toggleLaterArticleArchive(rapidTarget)
        harness.viewModel.toggleLaterArticleArchive(harness.viewModel.uiState.value.archiveArticles.first { it.id == "lat_2" })
        advanceUntilIdle()
        assertEquals(DocumentLocations.LATER, harness.documentDao.getById("lat_2")!!.location)

        // Capability guard: supportsArchive = false is a strict no-op
        val noArchiveLater = FakeLaterBackend(
            capabilities = TEST_READWISE_LATER_CAPS.copy(supportsArchive = false),
        )
        val noArchHarness = createHarness(
            laterBackend = noArchiveLater,
            initialDocs = listOf(later1.copy(localContentPath = null, isDownloaded = false)),
        )
        advanceUntilIdle()
        noArchHarness.viewModel.toggleLaterArticleArchive(later1)
        advanceUntilIdle()
        assertEquals(DocumentLocations.LATER, noArchHarness.documentDao.getById("lat_1")!!.location)
        assertTrue(noArchiveLater.archivedCalls.isEmpty())
    }

    @Test
    fun toggleLaterArticleFavorite_updatesLaterAndArchiveOptimisticallySupportsMultiDocAndDisconnectIsolation() = runTest(testDispatcher) {
        val laterA = ReaderDocumentEntity(
            id = "fav_a",
            tabSlot = TabSlot.LATER.name,
            kind = DocumentKinds.ARTICLE,
            location = DocumentLocations.LATER,
            title = "Later Favorite A",
            addedAtMs = 3_000L,
            isFavorite = false,
            tagsJson = """["reading"]""",
        )
        val laterB = ReaderDocumentEntity(
            id = "fav_b",
            tabSlot = TabSlot.LATER.name,
            kind = DocumentKinds.ARTICLE,
            location = DocumentLocations.LATER,
            title = "Later Favorite B",
            addedAtMs = 2_000L,
            isFavorite = false,
        )
        val archC = ReaderDocumentEntity(
            id = "fav_arch_c",
            tabSlot = TabSlot.LATER.name,
            kind = DocumentKinds.ARTICLE,
            location = DocumentLocations.ARCHIVE,
            title = "Archive Favorite C",
            addedAtMs = 1_000L,
            sortTimestampMs = 1_000L,
            isFavorite = true,
        )
        val bookD = ReaderDocumentEntity(
            id = "book_d",
            tabSlot = TabSlot.BOOKS.name,
            kind = DocumentKinds.BOOK,
            location = DocumentLocations.LATER,
            title = "Book D",
            isFavorite = false,
        )
        val bookFavoriteGate = CompletableDeferred<Unit>()
        val laterGate = CompletableDeferred<Unit>()
        var gateLaterFav = false
        val laterBackend = object : FakeLaterBackend() {
            override suspend fun setFavorite(
                account: AccountRecord,
                remoteId: String,
                isFavorite: Boolean,
                knownOpaqueTagsJson: String,
            ): String? {
                if (gateLaterFav) {
                    laterGate.await()
                }
                return super.setFavorite(account, remoteId, isFavorite, knownOpaqueTagsJson)
            }
        }
        val booksBackend = object : FakeBooksBackend() {
            override suspend fun setFavorite(
                account: AccountRecord,
                remoteDocId: String,
                isFavorite: Boolean,
                knownOpaqueTagsJson: String,
            ): String? {
                bookFavoriteGate.await()
                return super.setFavorite(account, remoteDocId, isFavorite, knownOpaqueTagsJson)
            }
        }
        val harness = createHarness(
            laterBackend = laterBackend,
            booksBackend = booksBackend,
            initialDocs = listOf(laterA, laterB, archC, bookD),
        )
        harness.preferences.setLastReadLaterArticleId("fav_a")
        advanceUntilIdle()

        // 1. Pinned Continue Reading article favorite toggle & Archive unfavorite
        harness.viewModel.toggleLaterArticleFavorite(laterA)
        runCurrent()
        assertEquals("Favorited", harness.viewModel.uiState.value.homeToastMessage)
        assertTrue(harness.viewModel.uiState.value.continueReadingLaterArticle!!.isFavorite)
        assertTrue(harness.viewModel.uiState.value.laterArticles.first { it.id == "fav_a" }.isFavorite)

        harness.viewModel.toggleLaterArticleFavorite(archC)
        runCurrent()
        assertEquals("Removed from favorites", harness.viewModel.uiState.value.homeToastMessage)
        assertFalse(harness.viewModel.uiState.value.archiveArticles.first { it.id == "fav_arch_c" }.isFavorite)

        advanceUntilIdle()
        assertTrue(harness.documentDao.getById("fav_a")!!.isFavorite)
        assertFalse(harness.documentDao.getById("fav_arch_c")!!.isFavorite)

        // 2. Concurrent multi-doc toggles (fav_a & fav_b) both preserve optimistic overrides without clobbering, and opening fav_a preserves optimistic favorite
        gateLaterFav = true
        harness.viewModel.toggleLaterArticleFavorite(harness.viewModel.uiState.value.laterArticles.first { it.id == "fav_a" }) // true -> false
        harness.viewModel.toggleLaterArticleFavorite(laterB) // false -> true
        runCurrent()
        assertFalse(harness.viewModel.uiState.value.laterArticles.first { it.id == "fav_a" }.isFavorite)
        assertTrue(harness.viewModel.uiState.value.laterArticles.first { it.id == "fav_b" }.isFavorite)

        // Passing stale fav_a snapshot (with old isFavorite = true) preserves optimistic false in Reader activeDoc
        harness.viewModel.openDocument(laterA.copy(isFavorite = true))
        assertFalse(harness.viewModel.uiState.value.activeDoc!!.isFavorite)
        harness.viewModel.readerActions.closeReaderToHome()

        laterGate.complete(Unit)
        advanceUntilIdle()
        assertFalse(harness.documentDao.getById("fav_a")!!.isFavorite)
        assertTrue(harness.documentDao.getById("fav_b")!!.isFavorite)

        // 3. Disconnecting TabSlot.LATER cancels only Later overrides while keeping queued Books favorite intact
        gateLaterFav = false
        harness.viewModel.openDocument(bookD)
        runCurrent()
        harness.viewModel.readerActions.toggleActiveDocumentFavorite()
        harness.viewModel.readerActions.closeReaderToHome()
        harness.viewModel.toggleLaterArticleFavorite(harness.viewModel.uiState.value.laterArticles.first { it.id == "fav_b" })
        runCurrent()

        harness.viewModel.accountActions.disconnectTab(TabSlot.LATER)
        bookFavoriteGate.complete(Unit)
        advanceUntilIdle()
        assertTrue(harness.viewModel.uiState.value.laterArticles.isEmpty())
        assertTrue("Books favorite queued before LATER disconnect must still persist", harness.documentDao.getById("book_d")!!.isFavorite)

        // 4. Capability guard: supportsFavorites = false is a strict no-op
        val noFavLater = FakeLaterBackend(
            capabilities = TEST_READWISE_LATER_CAPS.copy(supportsFavorites = false),
        )
        val noFavHarness = createHarness(
            laterBackend = noFavLater,
            initialDocs = listOf(laterB),
        )
        advanceUntilIdle()
        noFavHarness.viewModel.toggleLaterArticleFavorite(laterB)
        advanceUntilIdle()
        assertFalse(noFavHarness.documentDao.getById("fav_b")!!.isFavorite)
        assertTrue(noFavLater.favoriteCalls.isEmpty())
    }

    @Test
    fun homeToastMessage_autoClearsAndClearsOnOpenDocument() = runTest(testDispatcher) {
        val doc = ReaderDocumentEntity(
            id = "toast_doc",
            tabSlot = TabSlot.FEED.name,
            kind = DocumentKinds.ARTICLE,
            location = DocumentLocations.FEED,
            title = "Toast Story",
            localContentPath = File(tempDir, "toast.html").apply { writeText("<p>Toast</p>") }.absolutePath,
            isDownloaded = true,
        )
        val harness = createHarness(initialDocs = listOf(doc))
        advanceUntilIdle()

        harness.viewModel.toggleFeedArticleSeen(doc)
        runCurrent()
        assertEquals("Marked read", harness.viewModel.uiState.value.homeToastMessage)

        advanceTimeBy(1_800L)
        runCurrent()
        assertNull(harness.viewModel.uiState.value.homeToastMessage)

        harness.viewModel.toggleFeedArticleSeen(harness.viewModel.uiState.value.feedUnseenArticles.single())
        runCurrent()
        assertEquals("Marked unread", harness.viewModel.uiState.value.homeToastMessage)

        harness.viewModel.openDocument(doc)
        runCurrent()
        assertNull(harness.viewModel.uiState.value.homeToastMessage)
    }
}
