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
import com.epod.reader.data.AppPreferences
import com.epod.reader.data.BookLibraryItem
import com.epod.reader.data.BookShelfFilter
import com.epod.reader.data.BookSortOption
import com.epod.reader.data.BookStatus
import com.epod.reader.data.BookViewMode
import com.epod.reader.data.DocumentKinds
import com.epod.reader.data.DocumentLocations
import com.epod.reader.data.HomeTabKey
import com.epod.reader.data.MutationTypes
import com.epod.reader.data.ReaderDocumentEntity
import com.epod.reader.data.ReadingPaceTracker
import com.epod.reader.data.ReadingSessionTracker
import com.epod.reader.data.SessionCheckpointStore
import com.epod.reader.data.SharedPrefsAppPreferences
import com.epod.reader.data.SyncCoordinator
import com.epod.reader.engine.DisplayConfigBucket
import com.epod.reader.engine.DisplayCutoutInsets
import com.epod.reader.engine.PageLayoutEngine
import com.epod.reader.engine.ReaderFontFamily
import com.epod.reader.engine.ReaderFooterMetricMode
import com.epod.reader.engine.ReaderFormatting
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
import com.epod.reader.testutil.FakeNetworkMonitor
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


@OptIn(ExperimentalCoroutinesApi::class)
class ReaderViewModelFeedAndLaterTest : ReaderViewModelTestBase() {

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
        harness.viewModel.requestConfirmAction()
        assertEquals(ConfirmAction.ARCHIVE_ARTICLE, harness.viewModel.uiState.value.confirmAction)
        harness.viewModel.cancelConfirmAction()
        assertEquals(ConfirmAction.NONE, harness.viewModel.uiState.value.confirmAction)

        harness.viewModel.requestConfirmAction()
        harness.viewModel.confirmPendingAction()
        advanceUntilIdle()

        assertEquals(AppRoute.Home, harness.viewModel.uiState.value.route)
        assertEquals(DocumentLocations.ARCHIVE, harness.documentDao.getById("art_fin")?.location)
        assertTrue("art_fin" in laterBackend.archivedCalls)

        // 2. Open book, request confirm & finish
        harness.viewModel.openDocument(book)
        advanceUntilIdle()
        harness.viewModel.requestConfirmAction()
        assertEquals(ConfirmAction.FINISH_BOOK, harness.viewModel.uiState.value.confirmAction)
        harness.viewModel.confirmPendingAction()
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
        harness.viewModel.confirmPendingAction()
        advanceUntilIdle()
        assertEquals(AppRoute.Home, harness.viewModel.uiState.value.route)
        assertEquals(DocumentLocations.ARCHIVE, harness.documentDao.getById("art_direct_later")?.location)
        assertTrue("art_direct_later" in laterBackend.archivedCalls)

        // 2. Archived article moves to Later directly without requestConfirmAction()
        harness.viewModel.openDocument(archivedArticle)
        advanceUntilIdle()
        assertEquals(ConfirmAction.NONE, harness.viewModel.uiState.value.confirmAction)
        harness.viewModel.confirmPendingAction()
        advanceUntilIdle()
        assertEquals(AppRoute.Home, harness.viewModel.uiState.value.route)
        assertEquals(DocumentLocations.LATER, harness.documentDao.getById("art_direct_arch")?.location)
        assertTrue(laterBackend.movedToLaterCalls.any { it.first == "art_direct_arch" })

        // 3. Book finishes directly without requestConfirmAction()
        harness.viewModel.openDocument(book)
        advanceUntilIdle()
        assertEquals(ConfirmAction.NONE, harness.viewModel.uiState.value.confirmAction)
        harness.viewModel.confirmPendingAction()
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
        harness.viewModel.toggleFormattingSheet()
        assertTrue(harness.viewModel.uiState.value.isImmersiveReader)
        assertTrue(harness.viewModel.uiState.value.isStatusBarVisible)
        harness.viewModel.hideReaderOverlay()
        assertFalse(harness.viewModel.uiState.value.isStatusBarVisible)
        harness.viewModel.toggleReaderOverlay()
        harness.viewModel.requestConfirmAction()
        assertEquals(ConfirmAction.FINISH_BOOK, harness.viewModel.uiState.value.confirmAction)
        assertTrue(harness.viewModel.uiState.value.showOverlay)
        assertTrue(harness.viewModel.uiState.value.isStatusBarVisible)

        harness.viewModel.navigateBack() // Dismiss ConfirmAction
        assertEquals(ConfirmAction.NONE, harness.viewModel.uiState.value.confirmAction)
        harness.viewModel.toggleFormattingSheet()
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
        harness.viewModel.toggleReaderOverlay()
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
        harness.viewModel.paginateReaderViewport(480, 700, 1.5f, 1.5f, 84)
        advanceUntilIdle()
        harness.viewModel.openFootnote("fn1")
        harness.viewModel.jumpToActiveFootnote()
        advanceUntilIdle()
        assertNotNull(harness.viewModel.uiState.value.footnoteReturnAnchor)
        harness.viewModel.toggleReaderOverlay()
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
        harness.viewModel.paginateReaderViewport(320, 480, 1.5f, 1.5f, 64)
        advanceUntilIdle()
        assertTrue((harness.viewModel.uiState.value.paginatedDocument?.pageCount ?: 0) >= 2)
        harness.viewModel.goToReaderPage(0)
        harness.viewModel.nextReaderPage()
        // Confirm archive before 400ms debounce fires -> must cancel debounce and leave readingProgress = 1f
        advanceTimeBy(150L)
        harness.viewModel.requestConfirmAction(ConfirmAction.ARCHIVE_ARTICLE)
        harness.viewModel.confirmPendingAction()
        advanceUntilIdle()
        assertEquals(AppRoute.Home, harness.viewModel.uiState.value.route)
        val archivedLater = harness.documentDao.getById("art_nav_later")!!
        assertEquals(DocumentLocations.ARCHIVE, archivedLater.location)
        assertEquals(1f, archivedLater.readingProgress, 0.0001f)

        // 4. ConfirmAction.MOVE_TO_LATER moves archived article back to Later
        harness.viewModel.openDocument(archivedDoc)
        advanceUntilIdle()
        harness.viewModel.requestConfirmAction()
        assertEquals(ConfirmAction.MOVE_TO_LATER, harness.viewModel.uiState.value.confirmAction)
        harness.viewModel.confirmPendingAction()
        advanceUntilIdle()
        assertEquals(AppRoute.Home, harness.viewModel.uiState.value.route)
        assertEquals(DocumentLocations.LATER, harness.documentDao.getById("art_nav_arch")?.location)
        assertTrue(laterBackend.movedToLaterCalls.any { it.first == "art_nav_arch" })

        // 5. signOutAccount clears account, DB, and stays on Home with unbound tabs
        harness.viewModel.signOutAccount(InMemoryAccountStore.LEGACY_ACCOUNT_ID)
        advanceUntilIdle()
        assertFalse(accountStore.hasAnyConfiguredTab())
        assertTrue(accountStore.accountsFlow.value.isEmpty())
        assertTrue(harness.documentDao.getAll().isEmpty())
        assertEquals(AppRoute.Home, harness.viewModel.uiState.value.route)
    }

    @Test
    fun feedTabPersistenceAndSwitchSync_respectsFiveMinuteCooldown() = runTest(testDispatcher) {
        val baseEpochMs = 1_763_500_000_000L
        val clock: () -> Long = { baseEpochMs + testScheduler.currentTime }
        val prefs = InMemoryAppPreferences()
        val feedBackend = FakeFeedBackend()

        val harness1 = createHarness(
            feedBackend = feedBackend,
            preferences = prefs,
            nowMs = clock,
        )
        advanceUntilIdle()

        assertEquals(HomeTab.FEED, harness1.viewModel.uiState.value.selectedTab)
        assertEquals(HomeTabKey.FEED, prefs.selectedHomeTabFlow.value)

        // Switching to Later persists HomeTabKey.LATER across ViewModel recreation
        harness1.viewModel.selectHomeTab(HomeTab.LATER)
        assertEquals(HomeTab.LATER, harness1.viewModel.uiState.value.selectedTab)
        assertEquals(HomeTabKey.LATER, prefs.selectedHomeTabFlow.value)

        val harness2 = createHarness(
            feedBackend = feedBackend,
            preferences = prefs,
            nowMs = clock,
        )
        advanceUntilIdle()
        assertEquals(HomeTab.LATER, harness2.viewModel.uiState.value.selectedTab)

        // Transitioning back to FEED with no prior sync triggers syncTab(FEED)
        val callsBeforeFirstFeed = feedBackend.syncCalls.size
        harness2.viewModel.selectHomeTab(HomeTab.FEED)
        advanceUntilIdle()
        val callsAfterFirstFeed = feedBackend.syncCalls.size
        assertTrue("Expected switching to Feed to trigger sync", callsAfterFirstFeed > callsBeforeFirstFeed)

        // Immediate switch LATER -> FEED within 5-minute cooldown must NOT sync again
        harness2.viewModel.selectHomeTab(HomeTab.LATER)
        advanceTimeBy(60_000L)
        harness2.viewModel.selectHomeTab(HomeTab.FEED)
        advanceUntilIdle()
        assertEquals(callsAfterFirstFeed, feedBackend.syncCalls.size)

        // After 5-minute cooldown elapses, switching LATER -> FEED triggers incremental sync
        harness2.viewModel.selectHomeTab(HomeTab.LATER)
        advanceTimeBy(4 * 60_000L + 1_000L)
        harness2.viewModel.selectHomeTab(HomeTab.FEED)
        advanceUntilIdle()
        assertTrue("Expected sync after 5-min cooldown elapsed", feedBackend.syncCalls.size > callsAfterFirstFeed)
    }

    @Test
    fun feedTabSorting_unseenOldestFirstAndSeenNewestFirst() = runTest(testDispatcher) {
        val docs = listOf(
            ReaderDocumentEntity(
                id = "u_new",
                kind = DocumentKinds.ARTICLE,
                location = DocumentLocations.FEED,
                title = "Unseen Newer",
                isSeen = false,
                feedPublishedAtMs = 3_000L,
            ),
            ReaderDocumentEntity(
                id = "u_old",
                kind = DocumentKinds.ARTICLE,
                location = DocumentLocations.FEED,
                title = "Unseen Older",
                isSeen = false,
                feedPublishedAtMs = 1_000L,
            ),
            ReaderDocumentEntity(
                id = "s_old",
                kind = DocumentKinds.ARTICLE,
                location = DocumentLocations.FEED,
                title = "Seen Older",
                isSeen = true,
                feedPublishedAtMs = 2_000L,
            ),
            ReaderDocumentEntity(
                id = "s_new",
                kind = DocumentKinds.ARTICLE,
                location = DocumentLocations.FEED,
                title = "Seen Newer",
                isSeen = true,
                feedPublishedAtMs = 4_000L,
            ),
        )
        val harness = createHarness(
            initialDocs = docs,
        )
        advanceUntilIdle()

        assertEquals(listOf("u_old", "u_new"), harness.viewModel.uiState.value.feedUnseenArticles.map { it.id })
        assertEquals(listOf("s_new", "s_old"), harness.viewModel.uiState.value.feedSeenArticles.map { it.id })
    }

    @Test
    fun feedMarkSeenOnFlip_preservesSessionPageStabilityCoalescesOutboxAndClearsOnFinalPageOrReset() = runTest(testDispatcher) {
        val feedDocs = (1..10).map { idx ->
            ReaderDocumentEntity(
                id = "feed_$idx",
                kind = DocumentKinds.ARTICLE,
                location = DocumentLocations.FEED,
                title = "Feed Item $idx",
                summary = "Summary $idx",
                isSeen = false,
                feedPublishedAtMs = idx * 1_000L,
            )
        }
        val feedBackend = FakeFeedBackend()
        val harness = createHarness(
            feedBackend = feedBackend,
            initialDocs = feedDocs,
        )
        advanceUntilIdle()

        assertEquals(10, harness.viewModel.uiState.value.feedUnseenArticles.size)
        assertEquals(0, harness.viewModel.uiState.value.feedUnseenPage)

        // Flip page 0 -> 1: marks feed_1..feed_4 seen in DB + keeps them in sessionSeenIds so page 1 shows 5..8
        harness.viewModel.setFeedUnseenPage(1)
        advanceTimeBy(400L)
        val stateAfterFlip1 = harness.viewModel.uiState.value
        assertEquals(1, stateAfterFlip1.feedUnseenPage)
        assertEquals(setOf("feed_1", "feed_2", "feed_3", "feed_4"), stateAfterFlip1.sessionSeenIds)
        assertEquals(10, stateAfterFlip1.feedUnseenArticles.size)
        assertEquals(listOf("feed_5", "feed_6", "feed_7", "feed_8"), stateAfterFlip1.feedUnseenArticles.subList(4, 8).map { it.id })
        for (i in 1..4) {
            assertTrue(harness.documentDao.getById("feed_$i")!!.isSeen)
        }
        assertTrue("Debounce should coalesce before 1500ms", feedBackend.bulkSetSeenCalls.isEmpty())

        // Flip page 1 -> 2 before debounce fires: marks feed_5..feed_8 seen and coalesces into 1 HTTP bulk_update
        harness.viewModel.setFeedUnseenPage(2)
        advanceTimeBy(1_500L)
        advanceUntilIdle()

        assertEquals(1, feedBackend.bulkSetSeenCalls.size)
        assertEquals(8, feedBackend.bulkSetSeenCalls[0].first.size)
        assertTrue(feedBackend.bulkSetSeenCalls[0].second)

        // Flipping backward 2 -> 1 shows previously seen items in place
        harness.viewModel.setFeedUnseenPage(1)
        advanceUntilIdle()
        assertEquals(1, harness.viewModel.uiState.value.feedUnseenPage)
        assertEquals(10, harness.viewModel.uiState.value.feedUnseenArticles.size)

        // Resetting page pill [p / N] clears sessionSeenIds so only unseen feed_9..feed_10 remain
        harness.viewModel.resetCurrentHomePageToZero()
        advanceUntilIdle()
        assertEquals(0, harness.viewModel.uiState.value.feedUnseenPage)
        assertTrue(harness.viewModel.uiState.value.sessionSeenIds.isEmpty())
        assertEquals(listOf("feed_9", "feed_10"), harness.viewModel.uiState.value.feedUnseenArticles.map { it.id })

        // Volume Down on final Unseen page invokes advancePastFinalFeedUnseenPage -> marks 9..10 seen and clears Unseen
        assertTrue(harness.viewModel.onVolumeDownPressed())
        advanceUntilIdle()
        assertTrue(harness.viewModel.uiState.value.feedUnseenArticles.isEmpty())
        assertEquals(10, harness.viewModel.uiState.value.feedSeenArticles.size)
        assertTrue(harness.documentDao.getById("feed_9")!!.isSeen)
        assertTrue(harness.documentDao.getById("feed_10")!!.isSeen)
        assertTrue(feedBackend.bulkSetSeenCalls.any { it.second && "feed_9" in it.first && "feed_10" in it.first })
    }

    @Test
    fun openFeedArticle_autoMarksSeenAndSupportsOneTapSaveToLaterAndMarkUnseen() = runTest(testDispatcher) {
        val feed1 = ReaderDocumentEntity(
            id = "feed_open_1",
            kind = DocumentKinds.ARTICLE,
            location = DocumentLocations.FEED,
            title = "Feed Article One",
            isSeen = false,
            feedPublishedAtMs = 1_000L,
        )
        val feed2 = ReaderDocumentEntity(
            id = "feed_open_2",
            kind = DocumentKinds.ARTICLE,
            location = DocumentLocations.FEED,
            title = "Feed Article Two",
            isSeen = false,
            feedPublishedAtMs = 2_000L,
        )
        val feedBackend = FakeFeedBackend(
            docById = mutableMapOf(
                "feed_open_1" to testNormalizedDocument(
                    remoteId = "feed_open_1",
                    tabSlot = TabSlot.FEED,
                    location = NormalizedArticleLocation.FEED,
                    title = "Feed Article One",
                    htmlContent = "<p>Body one for feed reading.</p>",
                ),
                "feed_open_2" to testNormalizedDocument(
                    remoteId = "feed_open_2",
                    tabSlot = TabSlot.FEED,
                    location = NormalizedArticleLocation.FEED,
                    title = "Feed Article Two",
                    htmlContent = "<p>Body two for feed reading.</p>",
                ),
            ),
        )
        val laterBackend = FakeLaterBackend(docById = feedBackend.docById)
        val harness = createHarness(
            feedBackend = feedBackend,
            laterBackend = laterBackend,
            initialDocs = listOf(feed1, feed2),
        )
        advanceUntilIdle()

        // 1. Opening feed_open_1 marks it seen, keeps it in sessionSeenIds across Back
        harness.viewModel.openDocument(feed1)
        advanceUntilIdle()
        assertEquals(AppRoute.Reader("feed_open_1"), harness.viewModel.uiState.value.route)
        assertTrue(harness.documentDao.getById("feed_open_1")!!.isSeen)
        assertTrue(feedBackend.bulkSetSeenCalls.any { it.second && "feed_open_1" in it.first })
        assertTrue("feed_open_1" in harness.viewModel.uiState.value.sessionSeenIds)

        harness.viewModel.closeReaderToHome()
        advanceUntilIdle()
        assertEquals(2, harness.viewModel.uiState.value.feedUnseenArticles.size)
        assertTrue("feed_open_1" in harness.viewModel.uiState.value.sessionSeenIds)

        // 2. Reopen and 1-tap Save to Later -> stays in ReaderScreen with location == LATER
        harness.viewModel.openDocument(harness.documentDao.getById("feed_open_1")!!)
        advanceUntilIdle()
        harness.viewModel.saveActiveFeedArticleToLater()
        advanceUntilIdle()

        val afterSaveState = harness.viewModel.uiState.value
        assertEquals(AppRoute.Reader("feed_open_1"), afterSaveState.route)
        assertEquals(DocumentLocations.LATER, afterSaveState.activeDoc?.location)
        assertFalse(afterSaveState.activeDoc?.isFeed == true)
        assertFalse(afterSaveState.showOverlay)
        assertEquals(ConfirmAction.NONE, afterSaveState.confirmAction)
        assertEquals(DocumentLocations.LATER, harness.documentDao.getById("feed_open_1")!!.location)
        assertTrue(laterBackend.movedToLaterCalls.any { it.first == "feed_open_1" })
        assertEquals(1, afterSaveState.laterArticles.size)
        assertEquals(listOf("feed_open_2"), afterSaveState.feedUnseenArticles.map { it.id })

        // 3. Open feed_open_2 and 1-tap Mark Unseen -> returns immediately to Home with isSeen == false
        harness.viewModel.closeReaderToHome()
        advanceUntilIdle()
        harness.viewModel.openDocument(feed2)
        advanceUntilIdle()
        assertTrue(harness.documentDao.getById("feed_open_2")!!.isSeen)

        harness.viewModel.markActiveFeedArticleUnseen()
        advanceUntilIdle()

        val afterUnseenState = harness.viewModel.uiState.value
        assertEquals(AppRoute.Home, afterUnseenState.route)
        assertNull(afterUnseenState.activeDoc)
        assertFalse("feed_open_2" in afterUnseenState.sessionSeenIds)
        assertFalse(harness.documentDao.getById("feed_open_2")!!.isSeen)
        assertTrue(feedBackend.bulkSetSeenCalls.any { !it.second && "feed_open_2" in it.first })
        assertEquals(listOf("feed_open_2"), afterUnseenState.feedUnseenArticles.map { it.id })
    }

    @Test
    fun setArticlesPerPage_updatesMarkSeenBatchSizeAndPreservesPageAnchorsAcrossFeedLaterArchive() = runTest(testDispatcher) {
        val unseenDocs = (1..15).map { idx ->
            ReaderDocumentEntity(
                id = "feed_dyn_$idx",
                kind = DocumentKinds.ARTICLE,
                location = DocumentLocations.FEED,
                title = "Feed Dyn $idx",
                isSeen = false,
                feedPublishedAtMs = idx * 1_000L,
            )
        }
        val seenDocs = (1..15).map { idx ->
            ReaderDocumentEntity(
                id = "feed_seen_dyn_$idx",
                kind = DocumentKinds.ARTICLE,
                location = DocumentLocations.FEED,
                title = "Feed Seen Dyn $idx",
                isSeen = true,
                feedPublishedAtMs = (200 - idx) * 1_000L,
            )
        }
        val laterDocs = (1..15).map { idx ->
            ReaderDocumentEntity(
                id = "later_dyn_$idx",
                kind = DocumentKinds.ARTICLE,
                location = DocumentLocations.LATER,
                title = "Later Dyn $idx",
                sortTimestampMs = (300 - idx) * 1_000L,
            )
        }
        val archiveDocs = (1..15).map { idx ->
            ReaderDocumentEntity(
                id = "archive_dyn_$idx",
                kind = DocumentKinds.ARTICLE,
                location = DocumentLocations.ARCHIVE,
                title = "Archive Dyn $idx",
                sortTimestampMs = (400 - idx) * 1_000L,
            )
        }
        val harness = createHarness(
            initialDocs = unseenDocs + seenDocs + laterDocs + archiveDocs,
        )
        advanceUntilIdle()

        assertEquals(ReaderViewModel.ARTICLES_PER_PAGE, harness.viewModel.uiState.value.feedArticlesPerPage)
        assertEquals(ReaderViewModel.ARTICLES_PER_PAGE, harness.viewModel.uiState.value.laterArticlesPerPage)
        assertEquals(15, harness.viewModel.uiState.value.feedUnseenArticles.size)
        assertEquals(4, ReaderViewModel.homePageCount(15, harness.viewModel.uiState.value.feedArticlesPerPage))

        // Anchor preservation across Feed Unseen/Seen, Later, and Archive when resizing between 4 and 6 rows/page
        harness.viewModel.setFeedUnseenPage(2) // first visible item index = 8
        harness.viewModel.setFeedSeenPage(2) // first visible item index = 8
        harness.viewModel.setLaterPage(2) // first visible item index = 8
        harness.viewModel.setArchivePage(2) // first visible item index = 8
        advanceUntilIdle()
        assertEquals(2, harness.viewModel.uiState.value.feedUnseenPage)
        assertEquals(2, harness.viewModel.uiState.value.feedSeenPage)
        assertEquals(2, harness.viewModel.uiState.value.laterPage)
        assertEquals(2, harness.viewModel.uiState.value.archivePage)

        harness.viewModel.setFeedArticlesPerPage(6)
        harness.viewModel.setLaterArticlesPerPage(6)
        assertEquals(6, harness.viewModel.uiState.value.feedArticlesPerPage)
        assertEquals(6, harness.viewModel.uiState.value.laterArticlesPerPage)
        assertEquals(3, ReaderViewModel.homePageCount(15, harness.viewModel.uiState.value.feedArticlesPerPage))
        assertEquals(1, harness.viewModel.uiState.value.feedUnseenPage) // (2 * 4) / 6 = 1
        assertEquals(1, harness.viewModel.uiState.value.feedSeenPage)
        assertEquals(1, harness.viewModel.uiState.value.laterPage)
        assertEquals(1, harness.viewModel.uiState.value.archivePage)

        // Shrinks to MIN_ARTICLES_PER_PAGE (3) cleanly and clamps values below 3 to 3
        harness.viewModel.setFeedArticlesPerPage(3)
        harness.viewModel.setLaterArticlesPerPage(3)
        assertEquals(ReaderViewModel.MIN_ARTICLES_PER_PAGE, harness.viewModel.uiState.value.feedArticlesPerPage)
        assertEquals(ReaderViewModel.MIN_ARTICLES_PER_PAGE, harness.viewModel.uiState.value.laterArticlesPerPage)
        assertEquals(5, ReaderViewModel.homePageCount(15, harness.viewModel.uiState.value.feedArticlesPerPage))
        assertEquals(2, harness.viewModel.uiState.value.feedUnseenPage) // (1 * 6) / 3 = 2
        assertEquals(2, harness.viewModel.uiState.value.feedSeenPage)
        assertEquals(2, harness.viewModel.uiState.value.laterPage)
        assertEquals(2, harness.viewModel.uiState.value.archivePage)

        harness.viewModel.setFeedArticlesPerPage(2)
        harness.viewModel.setLaterArticlesPerPage(2)
        assertEquals(ReaderViewModel.MIN_ARTICLES_PER_PAGE, harness.viewModel.uiState.value.feedArticlesPerPage)
        assertEquals(ReaderViewModel.MIN_ARTICLES_PER_PAGE, harness.viewModel.uiState.value.laterArticlesPerPage)
        assertEquals(2, harness.viewModel.uiState.value.feedUnseenPage) // (2 * 3) / 3 = 2
        assertEquals(2, harness.viewModel.uiState.value.feedSeenPage)
        assertEquals(2, harness.viewModel.uiState.value.laterPage)
        assertEquals(2, harness.viewModel.uiState.value.archivePage)

        // Reset to fresh harness to verify exact 6-item mark-seen-on-flip and final-page flush
        val markFeedBackend = FakeFeedBackend()
        val markHarness = createHarness(
            feedBackend = markFeedBackend,
            initialDocs = unseenDocs,
        )
        advanceUntilIdle()

        markHarness.viewModel.setFeedArticlesPerPage(6)
        assertEquals(3, ReaderViewModel.homePageCount(15, markHarness.viewModel.uiState.value.feedArticlesPerPage))

        markHarness.viewModel.setFeedUnseenPage(1)
        advanceUntilIdle()
        assertEquals(
            (1..6).map { "feed_dyn_$it" }.toSet(),
            markHarness.viewModel.uiState.value.sessionSeenIds,
        )
        for (i in 1..6) {
            assertTrue(markHarness.documentDao.getById("feed_dyn_$i")!!.isSeen)
        }
        assertFalse(markHarness.documentDao.getById("feed_dyn_7")!!.isSeen)

        markHarness.viewModel.setFeedUnseenPage(2)
        advanceUntilIdle()
        assertEquals(
            (1..12).map { "feed_dyn_$it" }.toSet(),
            markHarness.viewModel.uiState.value.sessionSeenIds,
        )

        markHarness.viewModel.advancePastFinalFeedUnseenPage()
        advanceUntilIdle()
        assertTrue(markHarness.viewModel.uiState.value.feedUnseenArticles.isEmpty())
        val allSeenIds = markFeedBackend.bulkSetSeenCalls.filter { it.second }.flatMap { it.first }.toSet()
        for (i in 1..15) {
            assertTrue(markHarness.documentDao.getById("feed_dyn_$i")!!.isSeen)
            assertTrue("feed_dyn_$i" in allSeenIds)
        }

        // Verify exact 3-item mark-seen-on-flip and final-page flush at MIN_ARTICLES_PER_PAGE
        val markThreeBackend = FakeFeedBackend()
        val markThreeHarness = createHarness(
            feedBackend = markThreeBackend,
            initialDocs = unseenDocs,
        )
        advanceUntilIdle()

        markThreeHarness.viewModel.setFeedArticlesPerPage(3)
        assertEquals(5, ReaderViewModel.homePageCount(15, markThreeHarness.viewModel.uiState.value.feedArticlesPerPage))

        markThreeHarness.viewModel.setFeedUnseenPage(1)
        advanceUntilIdle()
        assertEquals(
            (1..3).map { "feed_dyn_$it" }.toSet(),
            markThreeHarness.viewModel.uiState.value.sessionSeenIds,
        )
        for (i in 1..3) {
            assertTrue(markThreeHarness.documentDao.getById("feed_dyn_$i")!!.isSeen)
        }
        assertFalse(markThreeHarness.documentDao.getById("feed_dyn_4")!!.isSeen)

        markThreeHarness.viewModel.setFeedUnseenPage(2)
        advanceUntilIdle()
        markThreeHarness.viewModel.setFeedUnseenPage(3)
        advanceUntilIdle()
        markThreeHarness.viewModel.setFeedUnseenPage(4)
        advanceUntilIdle()
        markThreeHarness.viewModel.advancePastFinalFeedUnseenPage()
        advanceUntilIdle()
        assertTrue(markThreeHarness.viewModel.uiState.value.feedUnseenArticles.isEmpty())
        val allThreeSeenIds = markThreeBackend.bulkSetSeenCalls.filter { it.second }.flatMap { it.first }.toSet()
        for (i in 1..15) {
            assertTrue(markThreeHarness.documentDao.getById("feed_dyn_$i")!!.isSeen)
            assertTrue("feed_dyn_$i" in allThreeSeenIds)
        }
    }

    @Test
    fun feedFinalPageAtomicTransitionMidLoadSaveToLaterSeenOpenAndConfirmReset() = runTest(testDispatcher) {
        val feed1 = ReaderDocumentEntity(
            id = "f_atomic_1",
            kind = DocumentKinds.ARTICLE,
            location = DocumentLocations.FEED,
            title = "Atomic Feed 1",
            isSeen = false,
            feedPublishedAtMs = 1_000L,
        )
        val feed2 = ReaderDocumentEntity(
            id = "f_atomic_2",
            kind = DocumentKinds.ARTICLE,
            location = DocumentLocations.FEED,
            title = "Atomic Feed 2",
            isSeen = false,
            feedPublishedAtMs = 2_000L,
        )
        val alreadySeen = ReaderDocumentEntity(
            id = "f_already_seen",
            kind = DocumentKinds.ARTICLE,
            location = DocumentLocations.FEED,
            title = "Already Seen Feed",
            isSeen = true,
            feedPublishedAtMs = 3_000L,
        )
        val longBody = (1..25).joinToString("") { "<p>Paragraph $it with enough words to span multiple pages cleanly.</p>" }
        val feedBackend = FakeFeedBackend(
            docById = mutableMapOf(
                "f_atomic_1" to testNormalizedDocument(
                    remoteId = "f_atomic_1",
                    tabSlot = TabSlot.FEED,
                    location = NormalizedArticleLocation.FEED,
                    title = "Atomic Feed 1",
                    htmlContent = longBody,
                ),
                "f_already_seen" to testNormalizedDocument(
                    remoteId = "f_already_seen",
                    tabSlot = TabSlot.FEED,
                    location = NormalizedArticleLocation.FEED,
                    title = "Already Seen Feed",
                    htmlContent = longBody,
                ),
            ),
        )
        val harness = createHarness(
            feedBackend = feedBackend,
            initialDocs = listOf(feed1, feed2, alreadySeen),
        )
        advanceUntilIdle()

        // 1. #18 (C-07): Opening an already-seen Feed article does NOT add to sessionSeenIds or emit bulkSetSeen!
        harness.viewModel.selectFeedFilter(FeedFilter.SEEN)
        harness.viewModel.openDocument(alreadySeen)
        advanceUntilIdle()
        assertFalse("Already-seen Feed article must not leak into sessionSeenIds", "f_already_seen" in harness.viewModel.uiState.value.sessionSeenIds)
        assertEquals(listOf("f_atomic_1", "f_atomic_2"), harness.viewModel.uiState.value.feedUnseenArticles.map { it.id })
        assertTrue("Already-seen Feed article must not send redundant markArticlesSeen", feedBackend.bulkSetSeenCalls.isEmpty())

        // 2. #18 (C-09): Inline confirmAction (showOverlay == false) clears automatically on page turn
        harness.viewModel.paginateReaderViewport(480, 720, 1.5f, 1.5f, 84)
        advanceUntilIdle()
        assertTrue(harness.viewModel.uiState.value.paginatedDocument!!.pageCount >= 2)
        harness.viewModel.requestConfirmAction(ConfirmAction.ARCHIVE_ARTICLE)
        assertEquals(ConfirmAction.ARCHIVE_ARTICLE, harness.viewModel.uiState.value.confirmAction)
        assertFalse(harness.viewModel.uiState.value.showOverlay)
        harness.viewModel.nextReaderPage()
        assertEquals("Page turn while overlay hidden must clear confirmAction", ConfirmAction.NONE, harness.viewModel.uiState.value.confirmAction)
        harness.viewModel.closeReaderToHome()
        advanceUntilIdle()
        feedBackend.progressUpdates.clear()

        // 3. #10: advancePastFinalFeedUnseenPage emits ZERO intermediate non-empty feedUnseenArticles and flushes outbox ONCE
        harness.viewModel.selectFeedFilter(FeedFilter.UNSEEN)
        val observedUnseenSizes = ArrayList<Int>()
        val collectJob = backgroundScope.launch(kotlinx.coroutines.test.UnconfinedTestDispatcher(testScheduler)) {
            harness.viewModel.uiState.collect { state ->
                observedUnseenSizes.add(state.feedUnseenArticles.size)
            }
        }
        assertEquals(listOf(2), observedUnseenSizes)
        feedBackend.failBulkException = BackendException.TransientServer(503, "Temp offline")
        harness.viewModel.advancePastFinalFeedUnseenPage()
        advanceUntilIdle()
        collectJob.cancel()

        val postClearIdx = observedUnseenSizes.indexOf(0)
        assertTrue("feedUnseenArticles must clear immediately to 0", postClearIdx >= 0)
        assertTrue(
            "Zero non-empty feedUnseenArticles frames allowed after optimistic clear: $observedUnseenSizes",
            observedUnseenSizes.subList(postClearIdx, observedUnseenSizes.size).all { it == 0 },
        )
        assertTrue(
            "Outbox must be flushed ONCE (attemptCount == 1, not 2)",
            harness.outboxDao.getAllOrdered().filter { it.mutationType == MutationTypes.MARK_SEEN }.all { it.attemptCount == 1 },
        )
        feedBackend.failBulkException = null

        // 4. #11: Dwelling >400ms on final page of Feed article then tapping Mark Unseen resets readingProgress = 0f with zero UPDATE_PROGRESS sent
        harness.documentDao.upsert(feed1.copy(tabSlot = TabSlot.FEED.name, isSeen = false, readingProgress = 0f))
        advanceUntilIdle()
        harness.viewModel.openDocument(feed1)
        advanceUntilIdle()
        harness.viewModel.paginateReaderViewport(480, 720, 1.5f, 1.5f, 84)
        advanceUntilIdle()
        val lastPage = harness.viewModel.uiState.value.paginatedDocument!!.pageCount - 1
        harness.viewModel.goToReaderPage(lastPage)
        advanceTimeBy(500L)
        advanceUntilIdle()
        assertEquals(1f, harness.documentDao.getById("f_atomic_1")!!.readingProgress, 0.001f)

        feedBackend.progressUpdates.clear()
        harness.viewModel.markActiveFeedArticleUnseen()
        advanceUntilIdle()
        val unseenDoc = harness.documentDao.getById("f_atomic_1")!!
        assertFalse(unseenDoc.isSeen)
        assertEquals(0f, unseenDoc.readingProgress, 0.001f)
        assertEquals(0, feedBackend.progressUpdates.count { it.first == "f_atomic_1" })

        // 5. #9 (ViewModel): Tapping Save to Later mid-load (before openDocument finishes downloading/parsing) preserves location = LATER
        val uncachedFeed = ReaderDocumentEntity(
            id = "f_midload",
            kind = DocumentKinds.ARTICLE,
            location = DocumentLocations.FEED,
            title = "Mid-Load Save",
            isSeen = false,
            isDownloaded = false,
            feedPublishedAtMs = 4_000L,
        )
        feedBackend.docById["f_midload"] = testNormalizedDocument(
            remoteId = "f_midload",
            tabSlot = TabSlot.FEED,
            location = NormalizedArticleLocation.FEED,
            title = "Mid-Load Save",
            htmlContent = "<p>Loaded after save tap.</p>",
        )
        harness.documentDao.upsert(uncachedFeed.copy(tabSlot = TabSlot.FEED.name))
        advanceUntilIdle()

        harness.viewModel.openDocument(uncachedFeed.copy(tabSlot = TabSlot.FEED.name))
        // Before advanceUntilIdle(), saveActiveFeedArticleToLater() runs while loadDocumentJob is still suspended!
        harness.viewModel.saveActiveFeedArticleToLater()
        advanceUntilIdle()

        val midLoadState = harness.viewModel.uiState.value
        assertEquals(DocumentLocations.LATER, midLoadState.activeDoc?.location)
        assertTrue(midLoadState.activeDoc?.isSeen == true)
        assertFalse(midLoadState.isLoadingDocument)
        assertNotNull(midLoadState.parsedDocument)
    }

    @Test
    fun feedBackgroundStopFlushesPendingSeenUpdatesAndReFlipsEmitZeroDuplicates() = runTest(testDispatcher) {
        val feedDocs = (1..10).map { idx ->
            ReaderDocumentEntity(
                id = "feed_bg_$idx",
                kind = DocumentKinds.ARTICLE,
                location = DocumentLocations.FEED,
                title = "Feed Bg $idx",
                isSeen = false,
                feedPublishedAtMs = idx * 1_000L,
            )
        }
        val feedBackend = FakeFeedBackend()
        val harness = createHarness(
            feedBackend = feedBackend,
            initialDocs = feedDocs,
        )
        advanceUntilIdle()

        // 1. Flip 0 -> 1 starts 1,500ms debounce; onBackgroundStop() must flush immediately without waiting 1,500ms
        harness.viewModel.setFeedUnseenPage(1)
        advanceTimeBy(200L)
        assertTrue(feedBackend.bulkSetSeenCalls.isEmpty())

        harness.viewModel.onBackgroundStop()
        advanceUntilIdle()
        assertEquals(1, feedBackend.bulkSetSeenCalls.size)
        assertEquals(listOf("feed_bg_1", "feed_bg_2", "feed_bg_3", "feed_bg_4"), feedBackend.bulkSetSeenCalls[0].first)

        // 2. Flip 1 -> 2, wait for debounce flush, then Volume Up back (2 -> 1) and forward (1 -> 2):
        //    page-2 items (9..10) must stay unseen and re-flipping 1 -> 2 must emit zero duplicate bulkSetSeenCalls!
        harness.viewModel.setFeedUnseenPage(2)
        advanceTimeBy(1_500L)
        advanceUntilIdle()
        assertEquals(2, feedBackend.bulkSetSeenCalls.size)
        assertEquals(listOf("feed_bg_5", "feed_bg_6", "feed_bg_7", "feed_bg_8"), feedBackend.bulkSetSeenCalls[1].first)
        assertFalse(harness.documentDao.getById("feed_bg_9")!!.isSeen)
        assertFalse(harness.documentDao.getById("feed_bg_10")!!.isSeen)

        assertTrue(harness.viewModel.onVolumeUpPressed())
        advanceUntilIdle()
        assertEquals(1, harness.viewModel.uiState.value.feedUnseenPage)
        assertFalse(harness.documentDao.getById("feed_bg_9")!!.isSeen)
        assertFalse(harness.documentDao.getById("feed_bg_10")!!.isSeen)

        harness.viewModel.setFeedUnseenPage(2)
        advanceTimeBy(2_000L)
        advanceUntilIdle()
        assertEquals("Re-flipping already-seen page 1->2 must not duplicate bulkSetSeenCalls", 2, feedBackend.bulkSetSeenCalls.size)
        assertFalse(harness.documentDao.getById("feed_bg_9")!!.isSeen)
        assertFalse(harness.documentDao.getById("feed_bg_10")!!.isSeen)
    }

    @Test
    fun feedFilterSeen_supportsSelectionPageChangesAndVolumeKeyPaging() = runTest(testDispatcher) {
        val unseenDoc = ReaderDocumentEntity(
            id = "u_1",
            kind = DocumentKinds.ARTICLE,
            location = DocumentLocations.FEED,
            title = "Unseen 1",
            isSeen = false,
            feedPublishedAtMs = 1_000L,
        )
        val seenDocs = (1..7).map { idx ->
            ReaderDocumentEntity(
                id = "s_$idx",
                kind = DocumentKinds.ARTICLE,
                location = DocumentLocations.FEED,
                title = "Seen $idx",
                isSeen = true,
                feedPublishedAtMs = (10 + idx) * 1_000L,
            )
        }
        val feedBackend = FakeFeedBackend()
        val harness = createHarness(
            feedBackend = feedBackend,
            initialDocs = listOf(unseenDoc) + seenDocs,
        )
        advanceUntilIdle()

        assertEquals(FeedFilter.UNSEEN, harness.viewModel.uiState.value.feedFilter)
        assertEquals(7, harness.viewModel.uiState.value.feedSeenArticles.size)
        assertEquals(0, harness.viewModel.uiState.value.feedSeenPage)

        // Switching to FeedFilter.SEEN shows newest-first across 2 pages (4 + 3)
        harness.viewModel.selectFeedFilter(FeedFilter.SEEN)
        assertEquals(FeedFilter.SEEN, harness.viewModel.uiState.value.feedFilter)
        assertEquals("s_7", harness.viewModel.uiState.value.feedSeenArticles.first().id)

        assertTrue(harness.viewModel.onVolumeDownPressed())
        assertEquals(1, harness.viewModel.uiState.value.feedSeenPage)
        // Clamped at final page
        assertTrue(harness.viewModel.onVolumeDownPressed())
        assertEquals(1, harness.viewModel.uiState.value.feedSeenPage)

        // Volume Up pages backward cleanly
        assertTrue(harness.viewModel.onVolumeUpPressed())
        assertEquals(0, harness.viewModel.uiState.value.feedSeenPage)

        // Direct setFeedSeenPage clamps within valid bounds
        harness.viewModel.setFeedSeenPage(99)
        assertEquals(1, harness.viewModel.uiState.value.feedSeenPage)
        harness.viewModel.resetCurrentHomePageToZero()
        assertEquals(0, harness.viewModel.uiState.value.feedSeenPage)
        assertTrue(feedBackend.bulkSetSeenCalls.isEmpty())
    }

    @Test
    fun archivePagination_prefetchesOnFinalPageSharesInFlightLoadAndAdvancesOnSwipePastEnd() = runTest(testDispatcher) {
        val now = DEFAULT_TEST_NOW_MS
        val archiveApiDocs = (1..200).map { idx ->
            val ts = now - idx * 60_000L
            testNormalizedDocument(
                remoteId = "arch_$idx",
                tabSlot = TabSlot.LATER,
                location = NormalizedArticleLocation.ARCHIVE,
                title = "Archive $idx",
                addedAtMs = ts,
                remoteUpdatedAtMs = ts,
            )
        }
        var loadMoreCalls = 0
        val laterBackend = FakeLaterBackend(archiveDocs = archiveApiDocs, archivePageSize = 100)
        val harness = createHarness(
            laterBackend = laterBackend,
            nowMs = { now },
        )
        advanceUntilIdle()

        // Initial sync loads 1 Archive page (100 items = 25 UI pages: 0..24)
        harness.viewModel.selectHomeTab(HomeTab.LATER)
        harness.viewModel.syncTab(TabSlot.LATER)
        advanceUntilIdle()
        harness.viewModel.selectArticleFilter(ArticleFilter.ARCHIVE)
        assertEquals(100, harness.viewModel.uiState.value.archiveArticles.size)
        assertEquals(0, harness.viewModel.uiState.value.archivePage)
        assertFalse(HomePaginationHelper.isAtFinalArchivePage(harness.viewModel.uiState.value))

        // Non-final page flip must not prefetch
        laterBackend.onLoadMoreArchiveHook = { loadMoreCalls++ }
        harness.viewModel.setArchivePage(23)
        advanceUntilIdle()
        assertEquals(0, loadMoreCalls)
        assertFalse(HomePaginationHelper.isAtFinalArchivePage(harness.viewModel.uiState.value))

        // Flip to final loaded page (24) -> prefetches +100 items; concurrent Volume Down shares the in-flight job
        val gate = CompletableDeferred<Unit>()
        laterBackend.onLoadMoreArchiveHook = {
            loadMoreCalls++
            gate.await()
        }
        harness.viewModel.setArchivePage(24)
        assertEquals(24, harness.viewModel.uiState.value.archivePage)
        assertTrue(HomePaginationHelper.isAtFinalArchivePage(harness.viewModel.uiState.value))

        // Immediate Volume Down while prefetch is still in-flight shares the single job (no 2nd API call)
        assertTrue(harness.viewModel.onVolumeDownPressed())
        assertTrue(harness.viewModel.onVolumeDownPressed())
        gate.complete(Unit)
        advanceUntilIdle()

        assertEquals("Prefetch + concurrent advancePastFinalArchivePage must issue exactly 1 loadMore call", 1, loadMoreCalls)
        assertEquals(200, harness.viewModel.uiState.value.archiveArticles.size)
        assertEquals("Advance past boundary page 24 must land on page 25", 25, harness.viewModel.uiState.value.archivePage)

        // Exhausted Archive: flipping to final page (49) -> no more history; further swipe-past-end is a clean no-op
        laterBackend.onLoadMoreArchiveHook = { loadMoreCalls++ }
        loadMoreCalls = 0
        harness.viewModel.setArchivePage(49)
        advanceUntilIdle()
        assertFalse(harness.preferences.canLoadMoreArchiveFlow.value)
        assertTrue(HomePaginationHelper.isAtFinalArchivePage(harness.viewModel.uiState.value))

        harness.viewModel.advancePastFinalArchivePage()
        assertTrue(harness.viewModel.onVolumeDownPressed())
        advanceUntilIdle()
        assertEquals(0, loadMoreCalls)
        assertEquals(49, harness.viewModel.uiState.value.archivePage)
    }

    @Test
    fun feedSeenPagination_prefetchesOlderItemsAndAdvancesWhileUnseenRemainsUnchanged() = runTest(testDispatcher) {
        val now = DEFAULT_TEST_NOW_MS
        val dayMs = 86_400_000L
        // 20 recent seen + 4 recent unseen on page 1 (feedPageSize = 24), plus 24 older seen on page 2
        val recentSeen = (1..20).map { idx ->
            val ts = now - idx * 3_600_000L
            testNormalizedDocument(
                remoteId = "fs_recent_$idx",
                tabSlot = TabSlot.FEED,
                location = NormalizedArticleLocation.FEED,
                title = "Seen Recent $idx",
                isSeen = true,
                publishedAtMs = ts,
                addedAtMs = ts,
                remoteUpdatedAtMs = ts,
            )
        }
        val recentUnseen = (1..4).map { idx ->
            val ts = now - idx * 1_800_000L
            testNormalizedDocument(
                remoteId = "fu_recent_$idx",
                tabSlot = TabSlot.FEED,
                location = NormalizedArticleLocation.FEED,
                title = "Unseen Recent $idx",
                isSeen = false,
                publishedAtMs = ts,
                addedAtMs = ts,
                remoteUpdatedAtMs = ts,
            )
        }
        val olderSeen = (21..44).map { idx ->
            val ts = now - (idx + 15) * dayMs
            testNormalizedDocument(
                remoteId = "fs_old_$idx",
                tabSlot = TabSlot.FEED,
                location = NormalizedArticleLocation.FEED,
                title = "Seen Old $idx",
                isSeen = true,
                publishedAtMs = ts,
                addedAtMs = ts,
                remoteUpdatedAtMs = ts,
            )
        }
        var loadMoreFeedCalls = 0
        val feedBackend = FakeFeedBackend(
            feedDocs = recentSeen + recentUnseen + olderSeen,
            feedPageSize = 24,
        )
        val harness = createHarness(
            feedBackend = feedBackend,
            nowMs = { now },
        )
        advanceUntilIdle()

        harness.viewModel.syncTab(TabSlot.FEED)
        advanceUntilIdle()
        harness.viewModel.selectHomeTab(HomeTab.FEED)
        harness.viewModel.selectFeedFilter(FeedFilter.SEEN)

        // 20 seen items = 5 UI pages (0..4)
        assertEquals(20, harness.viewModel.uiState.value.feedSeenArticles.size)
        assertEquals(4, harness.viewModel.uiState.value.feedUnseenArticles.size)

        // Flip to non-final page 3 -> no prefetch
        feedBackend.onLoadMoreFeedHook = { _, _ -> loadMoreFeedCalls++ }
        harness.viewModel.setFeedSeenPage(3)
        advanceUntilIdle()
        assertEquals(0, loadMoreFeedCalls)

        // Flip to final page 4 + swipe/volume-down past end -> shares single in-flight call, loads +24 older seen items, advances to page 5
        val gate = CompletableDeferred<Unit>()
        feedBackend.onLoadMoreFeedHook = { _, _ ->
            loadMoreFeedCalls++
            gate.await()
        }
        harness.viewModel.setFeedSeenPage(4)
        assertEquals(4, harness.viewModel.uiState.value.feedSeenPage)
        assertTrue(HomePaginationHelper.isAtFinalFeedSeenPage(harness.viewModel.uiState.value))

        assertTrue(harness.viewModel.onVolumeDownPressed())
        gate.complete(Unit)
        advanceUntilIdle()

        assertEquals(1, loadMoreFeedCalls)
        assertEquals(44, harness.viewModel.uiState.value.feedSeenArticles.size)
        assertEquals(5, harness.viewModel.uiState.value.feedSeenPage)
        assertTrue("Feed -> Seen paging must never enqueue mark-seen calls", feedBackend.bulkSetSeenCalls.isEmpty())

        // Feed -> Unseen advancePastFinalFeedUnseenPage still marks final Unseen page seen and clears Unseen
        feedBackend.onLoadMoreFeedHook = { _, _ -> loadMoreFeedCalls++ }
        loadMoreFeedCalls = 0
        harness.viewModel.selectFeedFilter(FeedFilter.UNSEEN)
        assertTrue(HomePaginationHelper.isAtFinalFeedUnseenPage(harness.viewModel.uiState.value))
        assertTrue(harness.viewModel.onVolumeDownPressed())
        advanceUntilIdle()
        assertTrue(harness.viewModel.uiState.value.feedUnseenArticles.isEmpty())
        assertEquals(0, loadMoreFeedCalls)
        assertEquals(1, feedBackend.bulkSetSeenCalls.size)
        assertEquals(4, feedBackend.bulkSetSeenCalls[0].first.size)
    }

    @Test
    fun feedSeenPagination_dynamicSixRowsPerPage_prefetchesOnDynamicFinalPageAndAdvances() = runTest(testDispatcher) {
        val now = DEFAULT_TEST_NOW_MS
        val dayMs = 86_400_000L
        val recentSeen = (1..20).map { idx ->
            val ts = now - idx * 3_600_000L
            testNormalizedDocument(
                remoteId = "fs6_recent_$idx",
                tabSlot = TabSlot.FEED,
                location = NormalizedArticleLocation.FEED,
                title = "Seen 6-Row Recent $idx",
                isSeen = true,
                publishedAtMs = ts,
                addedAtMs = ts,
                remoteUpdatedAtMs = ts,
            )
        }
        val olderSeen = (21..40).map { idx ->
            val ts = now - (idx + 15) * dayMs
            testNormalizedDocument(
                remoteId = "fs6_old_$idx",
                tabSlot = TabSlot.FEED,
                location = NormalizedArticleLocation.FEED,
                title = "Seen 6-Row Old $idx",
                isSeen = true,
                publishedAtMs = ts,
                addedAtMs = ts,
                remoteUpdatedAtMs = ts,
            )
        }
        var loadMoreFeedCalls = 0
        val feedBackend = FakeFeedBackend(
            feedDocs = recentSeen + olderSeen,
            feedPageSize = 20,
        )
        val harness = createHarness(
            feedBackend = feedBackend,
            nowMs = { now },
        )
        advanceUntilIdle()

        harness.viewModel.syncTab(TabSlot.FEED)
        advanceUntilIdle()
        harness.viewModel.selectHomeTab(HomeTab.FEED)
        harness.viewModel.selectFeedFilter(FeedFilter.SEEN)
        harness.viewModel.setFeedArticlesPerPage(6)

        // 20 seen items at 6 rows/page = 4 UI pages (0..3)
        assertEquals(20, harness.viewModel.uiState.value.feedSeenArticles.size)
        assertEquals(4, ReaderViewModel.homePageCount(20, harness.viewModel.uiState.value.feedArticlesPerPage))

        // Flip to non-final page 2 -> no prefetch
        feedBackend.onLoadMoreFeedHook = { _, _ -> loadMoreFeedCalls++ }
        harness.viewModel.setFeedSeenPage(2)
        advanceUntilIdle()
        assertEquals(2, harness.viewModel.uiState.value.feedSeenPage)
        assertFalse(HomePaginationHelper.isAtFinalFeedSeenPage(harness.viewModel.uiState.value))
        assertEquals(0, loadMoreFeedCalls)

        // Flip to dynamic final page 3 -> triggers prefetch, advancePastFinalFeedSeenPage advances to page 4
        val gate = CompletableDeferred<Unit>()
        feedBackend.onLoadMoreFeedHook = { _, _ ->
            loadMoreFeedCalls++
            gate.await()
        }
        harness.viewModel.setFeedSeenPage(3)
        assertEquals(3, harness.viewModel.uiState.value.feedSeenPage)
        assertTrue(HomePaginationHelper.isAtFinalFeedSeenPage(harness.viewModel.uiState.value))

        harness.viewModel.advancePastFinalFeedSeenPage()
        gate.complete(Unit)
        advanceUntilIdle()

        assertEquals(1, loadMoreFeedCalls)
        assertEquals(40, harness.viewModel.uiState.value.feedSeenArticles.size)
        assertEquals(4, harness.viewModel.uiState.value.feedSeenPage)
        assertTrue(feedBackend.bulkSetSeenCalls.isEmpty())
    }

    @Test
    fun archiveAndFeedBoundaryAdvance_whenOfflineOrExhausted_areCleanNoOps() = runTest(testDispatcher) {
        val archiveDocs = (1..4).map { idx ->
            ReaderDocumentEntity(
                id = "arch_offline_$idx",
                kind = DocumentKinds.ARTICLE,
                location = DocumentLocations.ARCHIVE,
                title = "Archive Offline $idx",
                addedAtMs = idx * 1_000L,
                sortTimestampMs = idx * 1_000L,
            )
        }
        val feedSeenDocs = (1..4).map { idx ->
            ReaderDocumentEntity(
                id = "feed_offline_$idx",
                kind = DocumentKinds.ARTICLE,
                location = DocumentLocations.FEED,
                title = "Feed Offline $idx",
                isSeen = true,
                feedPublishedAtMs = idx * 1_000L,
            )
        }
        var loadMoreFeedCalls = 0
        var loadMoreArchiveCalls = 0
        val feedBackend = FakeFeedBackend().apply {
            onLoadMoreFeedHook = { _, _ -> loadMoreFeedCalls++ }
        }
        val laterBackend = FakeLaterBackend().apply {
            onLoadMoreArchiveHook = { loadMoreArchiveCalls++ }
        }
        val prefs = InMemoryAppPreferences(
            tabSyncStates = mapOf(
                TabSlot.LATER to TabSyncState(
                    accountId = InMemoryAccountStore.LEGACY_ACCOUNT_ID.value,
                    historyCursor = "cursor_1",
                    historyPaginationInitialized = true,
                    historyExhausted = false,
                ),
                TabSlot.FEED to TabSyncState(
                    accountId = InMemoryAccountStore.LEGACY_ACCOUNT_ID.value,
                    historyCursor = "cursor_2",
                    historyPaginationInitialized = true,
                    historyExhausted = false,
                ),
            ),
        )
        val offlineHarness = createHarness(
            feedBackend = feedBackend,
            laterBackend = laterBackend,
            initialDocs = archiveDocs + feedSeenDocs,
            preferences = prefs,
            networkOnline = false,
        )
        advanceUntilIdle()

        // Empty lists return false from final-page helpers
        assertFalse(
            HomePaginationHelper.isAtFinalArchivePage(
                offlineHarness.viewModel.uiState.value.copy(archiveArticles = emptyList()),
            ),
        )
        assertFalse(
            HomePaginationHelper.isAtFinalFeedSeenPage(
                offlineHarness.viewModel.uiState.value.copy(feedSeenArticles = emptyList()),
            ),
        )

        offlineHarness.viewModel.selectHomeTab(HomeTab.LATER)
        offlineHarness.viewModel.selectArticleFilter(ArticleFilter.ARCHIVE)
        offlineHarness.viewModel.setArchivePage(0)
        offlineHarness.viewModel.advancePastFinalArchivePage()
        assertTrue(offlineHarness.viewModel.onVolumeDownPressed())
        advanceUntilIdle()
        assertEquals(0, offlineHarness.viewModel.uiState.value.archivePage)
        assertEquals(0, loadMoreArchiveCalls)

        offlineHarness.viewModel.selectHomeTab(HomeTab.FEED)
        offlineHarness.viewModel.selectFeedFilter(FeedFilter.SEEN)
        offlineHarness.viewModel.setFeedSeenPage(0)
        offlineHarness.viewModel.advancePastFinalFeedSeenPage()
        assertTrue(offlineHarness.viewModel.onVolumeDownPressed())
        advanceUntilIdle()
        assertEquals(0, offlineHarness.viewModel.uiState.value.feedSeenPage)
        assertEquals(0, loadMoreFeedCalls)

        // Online but exhausted -> clean no-ops
        val exhaustedPrefs = InMemoryAppPreferences(
            tabSyncStates = mapOf(
                TabSlot.LATER to TabSyncState(
                    accountId = InMemoryAccountStore.LEGACY_ACCOUNT_ID.value,
                    historyPaginationInitialized = true,
                    historyExhausted = true,
                ),
                TabSlot.FEED to TabSyncState(
                    accountId = InMemoryAccountStore.LEGACY_ACCOUNT_ID.value,
                    historyPaginationInitialized = true,
                    historyExhausted = true,
                ),
            ),
        )
        val exhaustedHarness = createHarness(
            feedBackend = feedBackend,
            laterBackend = laterBackend,
            initialDocs = archiveDocs + feedSeenDocs,
            preferences = exhaustedPrefs,
            networkOnline = true,
        )
        advanceUntilIdle()

        exhaustedHarness.viewModel.selectHomeTab(HomeTab.LATER)
        exhaustedHarness.viewModel.selectArticleFilter(ArticleFilter.ARCHIVE)
        exhaustedHarness.viewModel.advancePastFinalArchivePage()
        advanceUntilIdle()
        assertEquals(0, loadMoreArchiveCalls)

        exhaustedHarness.viewModel.selectHomeTab(HomeTab.FEED)
        exhaustedHarness.viewModel.selectFeedFilter(FeedFilter.SEEN)
        advanceUntilIdle()
        exhaustedHarness.viewModel.advancePastFinalFeedSeenPage()
        advanceUntilIdle()
        assertEquals(0, loadMoreFeedCalls)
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
            tagsJson = """["favorites","reading"]""",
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
        harness.viewModel.toggleReaderOverlay()
        assertTrue(harness.viewModel.uiState.value.showOverlay)
        harness.viewModel.toggleActiveDocumentFavorite()
        assertFalse(harness.viewModel.uiState.value.activeDoc!!.isFavorite)
        assertEquals(ConfirmAction.NONE, harness.viewModel.uiState.value.confirmAction)
        assertTrue(harness.viewModel.uiState.value.showOverlay)
        advanceUntilIdle()

        assertFalse(harness.documentDao.getById("art_fav")!!.isFavorite)
        assertEquals(Triple("art_fav", false, """["favorites","reading"]"""), laterBackend.favoriteCalls[0])

        // 3. Toggling again re-adds favorite
        harness.viewModel.toggleActiveDocumentFavorite()
        assertTrue(harness.viewModel.uiState.value.activeDoc!!.isFavorite)
        assertEquals(ConfirmAction.NONE, harness.viewModel.uiState.value.confirmAction)
        advanceUntilIdle()

        assertTrue(harness.documentDao.getById("art_fav")!!.isFavorite)
        assertEquals(true, laterBackend.favoriteCalls[1].second)

        // 4. Works identically for books
        harness.viewModel.openDocument(plainBook)
        assertFalse(harness.viewModel.uiState.value.activeDoc?.isFavorite == true)
        harness.viewModel.toggleActiveDocumentFavorite()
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
                return if (isFavorite) """["reading","deep-work","favorites"]""" else """["reading","deep-work"]"""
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
        harness.viewModel.toggleActiveDocumentFavorite()
        assertTrue(harness.viewModel.uiState.value.activeDoc!!.isFavorite)
        testDispatcher.scheduler.runCurrent()

        harness.viewModel.toggleActiveDocumentFavorite()
        assertFalse(harness.viewModel.uiState.value.activeDoc!!.isFavorite)
        testDispatcher.scheduler.runCurrent()

        firstFetchGate.complete(Unit)
        advanceUntilIdle()

        // Final state must be false (matching tap 2) and include remote-merged "deep-work" tag
        assertFalse(harness.viewModel.uiState.value.activeDoc!!.isFavorite)
        assertFalse(harness.documentDao.getById("art_rapid")!!.isFavorite)
        assertEquals("""["reading","deep-work"]""", harness.viewModel.uiState.value.activeDoc!!.tagsJson)

        // 2. Toggle ON -> remote merges "deep-work" + "favorites" -> override must clear so later remote updates take effect
        harness.viewModel.toggleActiveDocumentFavorite()
        assertTrue(harness.viewModel.uiState.value.activeDoc!!.isFavorite)
        advanceUntilIdle()
        assertTrue(harness.viewModel.uiState.value.activeDoc!!.isFavorite)
        assertEquals("""["reading","deep-work","favorites"]""", harness.viewModel.uiState.value.activeDoc!!.tagsJson)

        // Simulate subsequent remote sync removing "favorites" -> activeDoc must update to false (not stuck on override!)
        harness.documentDao.updateFavoriteState(
            id = "art_rapid",
            isFavorite = false,
            tagsJson = """["reading","deep-work"]""",
        )
        advanceUntilIdle()
        assertFalse(harness.viewModel.uiState.value.activeDoc!!.isFavorite)

        // 3. Toggle ON -> close and reopen same doc immediately -> openDocument preserves optimistic favorite state
        harness.viewModel.toggleActiveDocumentFavorite()
        assertTrue(harness.viewModel.uiState.value.activeDoc!!.isFavorite)
        harness.viewModel.closeReaderToHome()
        harness.viewModel.openDocument(doc) // passing stale doc(isFavorite = false)
        assertTrue(harness.viewModel.uiState.value.activeDoc!!.isFavorite)
        advanceUntilIdle()
        assertTrue(harness.viewModel.uiState.value.activeDoc!!.isFavorite)
    }

    @Test
    fun markFeedArticlesSeenOnScroll_marksSessionSeenKeepsStableDebouncesFlushAndDeduplicates() = runTest(testDispatcher) {
        val feedDocs = (1..6).map { idx ->
            ReaderDocumentEntity(
                id = "f_scroll_$idx",
                kind = DocumentKinds.ARTICLE,
                location = DocumentLocations.FEED,
                title = "Feed Scroll $idx",
                isSeen = false,
                feedPublishedAtMs = idx * 1_000L,
            )
        }
        val feedBackend = FakeFeedBackend()
        val harness = createHarness(
            feedBackend = feedBackend,
            initialDocs = feedDocs,
        )
        advanceUntilIdle()

        // 1. No-op when nonEInkMode == false
        assertFalse(harness.viewModel.uiState.value.nonEInkMode)
        harness.viewModel.markFeedArticlesSeenOnScroll(listOf("f_scroll_1"))
        advanceTimeBy(2_000L)
        advanceUntilIdle()
        assertTrue(harness.viewModel.uiState.value.sessionSeenIds.isEmpty())
        assertFalse(harness.documentDao.getById("f_scroll_1")!!.isSeen)
        assertTrue(harness.outboxDao.getAllOrdered().isEmpty())
        assertTrue(feedBackend.bulkSetSeenCalls.isEmpty())

        // Enable Non-E-Ink Mode
        harness.viewModel.setNonEInkMode(true)
        advanceUntilIdle()

        // 2. Empty or unknown IDs are strict no-ops
        harness.viewModel.markFeedArticlesSeenOnScroll(emptyList())
        harness.viewModel.markFeedArticlesSeenOnScroll(listOf("missing_doc"))
        advanceUntilIdle()
        assertTrue(harness.viewModel.uiState.value.sessionSeenIds.isEmpty())
        assertTrue(harness.outboxDao.getAllOrdered().isEmpty())

        // 3. Scroll past items 1 & 2 (with duplicate in input): stays in feedUnseenArticles via sessionSeenIds
        harness.viewModel.markFeedArticlesSeenOnScroll(listOf("f_scroll_1", "f_scroll_2", "f_scroll_1"))
        assertEquals(setOf("f_scroll_1", "f_scroll_2"), harness.viewModel.uiState.value.sessionSeenIds)
        advanceTimeBy(200L)
        assertEquals(6, harness.viewModel.uiState.value.feedUnseenArticles.size)
        assertTrue(harness.documentDao.getById("f_scroll_1")!!.isSeen)
        assertTrue(harness.documentDao.getById("f_scroll_2")!!.isSeen)
        assertFalse(harness.documentDao.getById("f_scroll_3")!!.isSeen)
        assertTrue("Outbox flush should wait for 1500ms debounce", feedBackend.bulkSetSeenCalls.isEmpty())

        // 4. Re-calling with already session-seen IDs is a no-op (does not reset debounce or duplicate outbox)
        harness.viewModel.markFeedArticlesSeenOnScroll(listOf("f_scroll_1", "f_scroll_2"))
        advanceTimeBy(1_300L)
        advanceUntilIdle()
        assertEquals(1, feedBackend.bulkSetSeenCalls.size)
        assertEquals(listOf("f_scroll_1", "f_scroll_2"), feedBackend.bulkSetSeenCalls[0].first)
        assertEquals(6, harness.viewModel.uiState.value.feedUnseenArticles.size)

        // 5. Switching tab or filter clears sessionSeenIds and removes seen items from feedUnseenArticles
        harness.viewModel.selectFeedFilter(FeedFilter.SEEN)
        advanceUntilIdle()
        assertTrue(harness.viewModel.uiState.value.sessionSeenIds.isEmpty())
        assertEquals(
            listOf("f_scroll_3", "f_scroll_4", "f_scroll_5", "f_scroll_6"),
            harness.viewModel.uiState.value.feedUnseenArticles.map { it.id },
        )

        // Switching back to UNSEEN and then switching tabs also leaves only unseen items
        harness.viewModel.selectFeedFilter(FeedFilter.UNSEEN)
        harness.viewModel.markFeedArticlesSeenOnScroll(listOf("f_scroll_3"))
        advanceUntilIdle()
        assertEquals(setOf("f_scroll_3"), harness.viewModel.uiState.value.sessionSeenIds)

        harness.viewModel.selectHomeTab(HomeTab.LATER)
        advanceUntilIdle()
        assertTrue(harness.viewModel.uiState.value.sessionSeenIds.isEmpty())
        assertEquals(
            listOf("f_scroll_4", "f_scroll_5", "f_scroll_6"),
            harness.viewModel.uiState.value.feedUnseenArticles.map { it.id },
        )
    }

    @Test
    fun markAllFeedUnseenSeen_marksRemainingItemsClearsWithoutFlickerAndFlushesOnce() = runTest(testDispatcher) {
        val feedDocs = (1..4).map { idx ->
            ReaderDocumentEntity(
                id = "f_all_$idx",
                kind = DocumentKinds.ARTICLE,
                location = DocumentLocations.FEED,
                title = "Feed All $idx",
                isSeen = false,
                feedPublishedAtMs = idx * 1_000L,
            )
        }
        val feedBackend = FakeFeedBackend()
        val prefs = InMemoryAppPreferences(nonEInkMode = true)
        val harness = createHarness(
            feedBackend = feedBackend,
            initialDocs = feedDocs,
            preferences = prefs,
        )
        advanceUntilIdle()

        // Scroll past item 1 first (pending 1.5s debounce)
        harness.viewModel.markFeedArticlesSeenOnScroll(listOf("f_all_1"))
        advanceTimeBy(200L)
        assertEquals(setOf("f_all_1"), harness.viewModel.uiState.value.sessionSeenIds)
        assertTrue(feedBackend.bulkSetSeenCalls.isEmpty())

        // Fail flush once to verify outbox is flushed exactly ONCE (attemptCount == 1)
        val observedUnseenSizes = ArrayList<Int>()
        val collectJob = backgroundScope.launch(kotlinx.coroutines.test.UnconfinedTestDispatcher(testScheduler)) {
            harness.viewModel.uiState.collect { state ->
                observedUnseenSizes.add(state.feedUnseenArticles.size)
            }
        }
        feedBackend.failBulkException = BackendException.TransientServer(503, "Temp offline")
        harness.viewModel.markAllFeedUnseenSeen()
        advanceUntilIdle()
        collectJob.cancel()

        val postClearIdx = observedUnseenSizes.indexOf(0)
        assertTrue("feedUnseenArticles must clear immediately to 0", postClearIdx >= 0)
        assertTrue(
            "Zero non-empty feedUnseenArticles frames allowed after optimistic clear: $observedUnseenSizes",
            observedUnseenSizes.subList(postClearIdx, observedUnseenSizes.size).all { it == 0 },
        )
        assertTrue(harness.viewModel.uiState.value.sessionSeenIds.isEmpty())
        for (idx in 1..4) {
            assertTrue("Expected f_all_$idx marked seen in DB", harness.documentDao.getById("f_all_$idx")!!.isSeen)
        }
        val markSeenOutbox = harness.outboxDao.getAllOrdered().filter { it.mutationType == MutationTypes.MARK_SEEN }
        assertTrue(markSeenOutbox.isNotEmpty())
        assertTrue(
            "Outbox must be flushed ONCE (attemptCount == 1, not 2)",
            markSeenOutbox.all { it.attemptCount == 1 },
        )

        // Calling markAllFeedUnseenSeen() when already empty is a clean no-op
        feedBackend.failBulkException = null
        feedBackend.bulkSetSeenCalls.clear()
        harness.viewModel.markAllFeedUnseenSeen()
        advanceUntilIdle()
        assertTrue(feedBackend.bulkSetSeenCalls.isEmpty())
    }

    @Test
    fun markAllFeedUnseenSeen_whenAllItemsAlreadySessionSeen_clearsUiWithoutFlickerAndFlushesOnce() = runTest(testDispatcher) {
        val feedDocs = (1..3).map { idx ->
            ReaderDocumentEntity(
                id = "f_ss_$idx",
                kind = DocumentKinds.ARTICLE,
                location = DocumentLocations.FEED,
                title = "Feed Session Seen $idx",
                isSeen = false,
                feedPublishedAtMs = idx * 1_000L,
            )
        }
        val feedBackend = FakeFeedBackend()
        val prefs = InMemoryAppPreferences(nonEInkMode = true)
        val harness = createHarness(
            feedBackend = feedBackend,
            initialDocs = feedDocs,
            preferences = prefs,
        )
        advanceUntilIdle()

        // Mark all items via scroll first -> remainingIds in markAllFeedUnseenSeen() will be empty
        harness.viewModel.markFeedArticlesSeenOnScroll(listOf("f_ss_1", "f_ss_2", "f_ss_3"))
        advanceTimeBy(200L)
        assertEquals(setOf("f_ss_1", "f_ss_2", "f_ss_3"), harness.viewModel.uiState.value.sessionSeenIds)
        assertEquals(3, harness.viewModel.uiState.value.feedUnseenArticles.size)
        assertTrue(feedBackend.bulkSetSeenCalls.isEmpty())

        val observedUnseenSizes = ArrayList<Int>()
        val collectJob = backgroundScope.launch(kotlinx.coroutines.test.UnconfinedTestDispatcher(testScheduler)) {
            harness.viewModel.uiState.collect { state ->
                observedUnseenSizes.add(state.feedUnseenArticles.size)
            }
        }
        feedBackend.failBulkException = BackendException.TransientServer(503, "Temp offline")
        harness.viewModel.markAllFeedUnseenSeen()
        advanceUntilIdle()
        collectJob.cancel()

        val postClearIdx = observedUnseenSizes.indexOf(0)
        assertTrue("feedUnseenArticles must clear immediately to 0", postClearIdx >= 0)
        assertTrue(
            "Zero non-empty feedUnseenArticles frames allowed after optimistic clear: $observedUnseenSizes",
            observedUnseenSizes.subList(postClearIdx, observedUnseenSizes.size).all { it == 0 },
        )
        assertTrue(harness.viewModel.uiState.value.sessionSeenIds.isEmpty())
        val markSeenOutbox = harness.outboxDao.getAllOrdered().filter { it.mutationType == MutationTypes.MARK_SEEN }
        assertEquals(3, markSeenOutbox.size)
        assertTrue(
            "Outbox must be flushed ONCE (attemptCount == 1)",
            markSeenOutbox.all { it.attemptCount == 1 },
        )
    }

    @Test
    fun markAllFeedUnseenSeen_thenRevertedToUnseenBySyncOrUnmark_reappearsInFeedUnseen() = runTest(testDispatcher) {
        val feedDocs = (1..2).map { idx ->
            ReaderDocumentEntity(
                id = "f_rev_$idx",
                kind = DocumentKinds.ARTICLE,
                location = DocumentLocations.FEED,
                title = "Feed Revert $idx",
                isSeen = false,
                feedPublishedAtMs = idx * 1_000L,
            )
        }
        val prefs = InMemoryAppPreferences(nonEInkMode = true)
        val harness = createHarness(
            initialDocs = feedDocs,
            preferences = prefs,
        )
        advanceUntilIdle()

        harness.viewModel.markAllFeedUnseenSeen()
        advanceUntilIdle()
        assertTrue(harness.viewModel.uiState.value.feedUnseenArticles.isEmpty())
        assertTrue(harness.documentDao.getById("f_rev_1")!!.isSeen)
        assertTrue(harness.documentDao.getById("f_rev_2")!!.isSeen)

        // Simulate a remote sync or unmark reverting f_rev_1 back to isSeen = false
        harness.documentDao.updateSeenStateBatch(listOf("f_rev_1"), isSeen = false, seenAtMs = 0L)
        advanceUntilIdle()
        assertEquals(
            listOf("f_rev_1"),
            harness.viewModel.uiState.value.feedUnseenArticles.map { it.id },
        )
    }

    @Test
    fun markAllFeedUnseenSeen_whenMarkArticlesSeenThrowsNonCancellation_doesNotCrashAndRestoresList() = runTest(testDispatcher) {
        val feedDocs = (1..3).map { idx ->
            ReaderDocumentEntity(
                id = "f_err_$idx",
                kind = DocumentKinds.ARTICLE,
                location = DocumentLocations.FEED,
                title = "Feed Error $idx",
                isSeen = false,
                feedPublishedAtMs = idx * 1_000L,
            )
        }
        var shouldFailSeenWrite = true
        val failingDao = object : InMemoryReaderDocumentDao(feedDocs.map { it.copy(tabSlot = TabSlot.FEED.name) }) {
            override suspend fun updateSeenStateBatch(ids: List<String>, isSeen: Boolean, seenAtMs: Long) {
                if (shouldFailSeenWrite && isSeen) {
                    throw IllegalStateException("Simulated DB failure")
                }
                super.updateSeenStateBatch(ids, isSeen, seenAtMs)
            }
        }
        val accountStore = InMemoryAccountStore.readwiseLegacy("tok")
        val prefs = InMemoryAppPreferences(nonEInkMode = true)
        val feedBackend = FakeFeedBackend()
        val backendRegistry = FakeBackendRegistry.readwiseOnly(
            feedBackend = feedBackend,
            laterBackend = FakeLaterBackend(),
            booksBackend = FakeBooksBackend(),
        )
        val syncHarness = TestSyncHarness(
            tempDir = tempDir,
            ioDispatcher = testDispatcher,
            accountStore = accountStore,
            documentDao = failingDao,
            outboxDao = InMemoryOutboxDao(),
            preferences = prefs,
            networkMonitor = FakeNetworkMonitor(NetworkState(isConnected = true, isUnmeteredWifi = true)),
            feedBackend = feedBackend,
            backendRegistry = backendRegistry,
            nowMs = { DEFAULT_TEST_NOW_MS },
        )
        val vm = ReaderViewModel(
            accountStore = accountStore,
            backendRegistry = backendRegistry,
            outboxDao = syncHarness.outboxDao,
            preferences = prefs,
            documentDao = failingDao,
            syncCoordinator = syncHarness.syncCoordinator,
            downloadManager = syncHarness.downloadManager,
            artworkRepository = syncHarness.artworkRepository,
            sessionTracker = syncHarness.sessionTracker,
            pageLayoutEngine = PageLayoutEngine(measurer = DeterministicTestMeasurer()),
            ioDispatcher = testDispatcher,
            defaultDispatcher = testDispatcher,
            nowMs = { DEFAULT_TEST_NOW_MS },
        )
        advanceUntilIdle()

        assertEquals(3, vm.uiState.value.feedUnseenArticles.size)

        vm.markAllFeedUnseenSeen()
        advanceUntilIdle()

        // Must not crash and must restore feedUnseenArticles
        assertEquals(
            listOf("f_err_1", "f_err_2", "f_err_3"),
            vm.uiState.value.feedUnseenArticles.map { it.id },
        )

        // Once DB recovers, retrying markAllFeedUnseenSeen succeeds cleanly
        shouldFailSeenWrite = false
        vm.markAllFeedUnseenSeen()
        advanceUntilIdle()
        assertTrue(vm.uiState.value.feedUnseenArticles.isEmpty())
        assertEquals(1, feedBackend.bulkSetSeenCalls.size)
        assertEquals(listOf("f_err_1", "f_err_2", "f_err_3"), feedBackend.bulkSetSeenCalls[0].first)
    }

    @Test
    fun advancePastFinalFeedUnseenPage_preservesUnvisitedNewerUnseenItemsAndOpenDocumentSerializesWithSignOut() = runTest(testDispatcher) {
        val initialFeed = (1..5).map { idx ->
            ReaderDocumentEntity(
                id = "f_p_$idx",
                kind = DocumentKinds.ARTICLE,
                location = DocumentLocations.FEED,
                title = "Feed $idx",
                isSeen = false,
                feedPublishedAtMs = idx * 1_000L,
            )
        }
        val accountStore = InMemoryAccountStore.readwiseLegacy("tok_a")
        val feedBackend = FakeFeedBackend()
        val backendRegistry = FakeBackendRegistry.readwiseOnly(
            feedBackend = feedBackend,
            laterBackend = FakeLaterBackend(),
            booksBackend = FakeBooksBackend(),
            authHandler = { submission ->
                val raw = (submission as AuthSubmission.Token).rawToken
                AuthVerificationResult.Success(
                    displayLabel = maskReadwiseToken(raw),
                    serverHost = "readwise.io",
                    credentials = AuthCredentials.ReadwiseToken(raw, sha256Hex(raw)),
                )
            },
        )
        val harness = createHarness(
            accountStore = accountStore,
            feedBackend = feedBackend,
            backendRegistry = backendRegistry,
            initialDocs = initialFeed,
        )
        advanceUntilIdle()

        // Flip page 0 -> page 1 (marks f_p_1..f_p_4 in sessionSeenIds; page 1 has f_p_5)
        harness.viewModel.setFeedUnseenPage(1)
        advanceUntilIdle()

        // While user is reading page 1, an older-timestamped unseen item arrives at index 0 (< startIdx)
        harness.documentDao.upsert(
            ReaderDocumentEntity(
                id = "f_new_unvisited",
                kind = DocumentKinds.ARTICLE,
                location = DocumentLocations.FEED,
                tabSlot = TabSlot.FEED.name,
                title = "Newly Synced Unvisited",
                isSeen = false,
                feedPublishedAtMs = 500L,
            ),
        )
        advanceUntilIdle()
        assertEquals(6, harness.viewModel.uiState.value.feedUnseenArticles.size)

        // Advancing past final page marks final page items without suppressing unvisited f_new_unvisited!
        harness.viewModel.advancePastFinalFeedUnseenPage()
        advanceUntilIdle()
        assertEquals(
            listOf("f_new_unvisited"),
            harness.viewModel.uiState.value.feedUnseenArticles.map { it.id },
        )
        assertEquals(0, harness.viewModel.uiState.value.feedUnseenPage)

        // Opening f_new_unvisited then immediately signing out cancels serialized feed-seen write cleanly
        // and subsequent connect source (tok_b) serializes through SyncCoordinator without Account A leakage
        harness.viewModel.openDocument(harness.documentDao.getById("f_new_unvisited")!!)
        harness.viewModel.signOutAccount(InMemoryAccountStore.LEGACY_ACCOUNT_ID)
        harness.viewModel.openConnectSource(provider = ProviderType.READWISE, targetTab = TabSlot.FEED)
        harness.viewModel.updateConnectSourceToken("tok_b")
        harness.viewModel.submitConnectSource()
        advanceUntilIdle()

        assertTrue(harness.viewModel.uiState.value.isTabConfigured(TabSlot.FEED))
        val boundCreds = harness.viewModel.uiState.value.boundAccountFor(TabSlot.FEED)?.credentials
            as AuthCredentials.ReadwiseToken
        assertEquals("tok_b", boundCreds.token)
        assertTrue(harness.outboxDao.getAllOrdered().isEmpty())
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

        harness.viewModel.closeReaderToHome()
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
    fun eInkMode_preservesFeedAndLaterPagesAcrossArticleOpenAndBack() = runTest(testDispatcher) {
        val feedDocs = (1..12).map { idx ->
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
                "feed_9" to testNormalizedDocument(
                    remoteId = "feed_9",
                    tabSlot = TabSlot.FEED,
                    location = NormalizedArticleLocation.FEED,
                    title = "Feed Article 9",
                    htmlContent = "<p>E-Ink article body</p>",
                ),
            ),
        )
        val preferences = InMemoryAppPreferences().apply { setNonEInkMode(false) }
        val harness = createHarness(
            feedBackend = feedBackend,
            initialDocs = feedDocs,
            preferences = preferences,
        )
        advanceUntilIdle()

        // Turn to page 2 (items 9..12 at 4 items/page)
        harness.viewModel.setFeedUnseenPage(1)
        harness.viewModel.setFeedUnseenPage(2)
        assertEquals(2, harness.viewModel.uiState.value.feedUnseenPage)

        // Open article on page 2 and go back -> stays on page 2
        harness.viewModel.openDocument(feedDocs[8])
        advanceUntilIdle()
        assertEquals(AppRoute.Reader("feed_9"), harness.viewModel.uiState.value.route)

        harness.viewModel.closeReaderToHome()
        advanceUntilIdle()
        assertEquals(AppRoute.Home, harness.viewModel.uiState.value.route)
        assertEquals(2, harness.viewModel.uiState.value.feedUnseenPage)
    }

    @Test
    fun saveActiveFeedArticleToLater_clearsFormattingSheetAndAllowsImmediateBackToHome() = runTest(testDispatcher) {
        val feedDoc = ReaderDocumentEntity(
            id = "feed_fmt_save",
            kind = DocumentKinds.ARTICLE,
            location = DocumentLocations.FEED,
            title = "Feed Formatting Test",
            isSeen = false,
            isDownloaded = true,
            localContentPath = File(tempDir, "feed_fmt.html").apply { writeText("<p>Feed body</p>") }.absolutePath,
        )
        val harness = createHarness(
            initialDocs = listOf(feedDoc),
        )
        advanceUntilIdle()

        harness.viewModel.openDocument(feedDoc)
        advanceUntilIdle()

        harness.viewModel.toggleFormattingSheet()
        assertTrue(harness.viewModel.uiState.value.showOverlay)
        assertTrue(harness.viewModel.uiState.value.showFormattingSheet)

        harness.viewModel.saveActiveFeedArticleToLater()
        advanceUntilIdle()

        val afterSave = harness.viewModel.uiState.value
        assertFalse(afterSave.showOverlay)
        assertFalse(afterSave.showFormattingSheet)
        assertEquals(DocumentLocations.LATER, afterSave.activeDoc?.location)

        // Single navigateBack() must immediately return to Home without being swallowed by hidden formatting sheet
        harness.viewModel.navigateBack()
        advanceUntilIdle()
        assertEquals(AppRoute.Home, harness.viewModel.uiState.value.route)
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
        harness.viewModel.openLinkActionSheet("https://example.com/reference")
        harness.viewModel.saveLinkUrlToLater("https://example.com/reference")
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

        harness.viewModel.paginateReaderViewport(420, 640, 1.5f, 1.5f, 64)
        advanceUntilIdle()
        val initialPaginated = harness.viewModel.uiState.value.paginatedDocument
        assertNotNull(initialPaginated)

        harness.viewModel.fetchFullArticleForActiveDoc()
        advanceTimeBy(100L)
        runCurrent()
        val afterFetch = harness.viewModel.uiState.value
        assertFalse(afterFetch.isFetchingFullArticle)
        assertTrue(afterFetch.activeDoc?.isFullTextFetched == true)
        assertFalse(
            "Button must hide after full text is fetched",
            shouldShowFetchFullArticle(afterFetch.activeDoc, supportedCaps),
        )
        assertEquals("Full article loaded", afterFetch.readerToastMessage)
        assertEquals(0, afterFetch.currentReaderPage)
        assertEquals(0f, afterFetch.anchoredProgress, 0.0001f)
        assertEquals(listOf("art_feed_full" to null), feedBackend.fetchFullArticleCalls)
        val bodyText = afterFetch.parsedDocument?.blocks?.joinToString("\n") {
            (it as? com.epod.reader.engine.DocBlock.Paragraph)?.text?.plainText.orEmpty()
        }.orEmpty()
        assertTrue("Expected full text in parsedDocument, got: $bodyText", "Fetched complete article content" in bodyText)
        assertTrue(
            "PageLayoutEngine cache must be evicted & re-paginated for fetched content",
            afterFetch.paginatedDocument !== initialPaginated,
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
        harness.viewModel.paginateReaderViewport(480, 680, 1.5f, 1.5f, 84)
        advanceUntilIdle()
        assertTrue(harness.viewModel.uiState.value.paginatedDocument!!.pageCount >= 2)
        harness.viewModel.goToReaderPage(1)
        advanceTimeBy(500L)
        val expectedOldestProgress = harness.viewModel.uiState.value.anchoredProgress
        assertTrue(expectedOldestProgress > 0f)
        harness.viewModel.closeReaderToHome()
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
        harness.viewModel.closeReaderToHome()
        advanceUntilIdle()
        assertEquals("later_oldest", prefs.lastReadLaterArticleIdFlow.value)
        assertEquals("later_oldest", harness.viewModel.uiState.value.continueReadingLaterArticle?.id)
        assertEquals(
            listOf("later_oldest", "later_newest", "later_middle"),
            harness.viewModel.uiState.value.laterArticles.map { it.id },
        )

        harness.viewModel.openDocument(archiveDoc)
        advanceUntilIdle()
        harness.viewModel.closeReaderToHome()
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
        harness.viewModel.closeReaderToHome()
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
        harness.viewModel.requestConfirmAction(ConfirmAction.ARCHIVE_ARTICLE)
        harness.viewModel.confirmPendingAction()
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
        harness.viewModel.saveActiveFeedArticleToLater()
        advanceUntilIdle()
        assertEquals("feed_1", prefs.lastReadLaterArticleIdFlow.value)
        assertEquals("feed_1", harness.viewModel.uiState.value.continueReadingLaterArticle?.id)
        harness.viewModel.closeReaderToHome()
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
        archClampHarness.viewModel.requestConfirmAction(ConfirmAction.ARCHIVE_ARTICLE)
        archClampHarness.viewModel.confirmPendingAction()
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
        harness1.viewModel.requestConfirmAction(ConfirmAction.ARCHIVE_ARTICLE)
        harness1.viewModel.confirmPendingAction()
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
    fun buildFeedInlineActions_andBuildLaterInlineActions_coverLabelsTonesAndCapabilities() {
        val unseenFeedDoc = ReaderDocumentEntity(
            id = "f1",
            kind = DocumentKinds.ARTICLE,
            location = DocumentLocations.FEED,
            title = "Unseen Feed",
            isSeen = false,
        )
        val seenFeedActions = buildFeedInlineActions(
            doc = unseenFeedDoc,
            isEffectivelySeen = true,
            onToggleSeen = {},
            onSaveToLater = {},
        )
        assertEquals(listOf("mark_unseen", "save_to_later"), seenFeedActions.map { it.id })
        assertEquals(listOf("Mark Unseen", "Save"), seenFeedActions.map { it.label })
        assertEquals(listOf(EInkButtonTone.NEUTRAL, EInkButtonTone.PRIMARY), seenFeedActions.map { it.tone })
        assertTrue(seenFeedActions.all { it.icon != null })

        val unseenFeedActions = buildFeedInlineActions(
            doc = unseenFeedDoc,
            isEffectivelySeen = false,
            onToggleSeen = {},
            onSaveToLater = {},
        )
        assertEquals(listOf("mark_seen", "save_to_later"), unseenFeedActions.map { it.id })
        assertEquals(listOf("Mark Seen", "Save"), unseenFeedActions.map { it.label })
        assertTrue(unseenFeedActions.all { it.icon != null })

        val laterUnfav = ReaderDocumentEntity(
            id = "l1",
            kind = DocumentKinds.ARTICLE,
            location = DocumentLocations.LATER,
            title = "Later",
            isFavorite = false,
        )
        val laterActions = buildLaterInlineActions(
            doc = laterUnfav,
            supportsArchive = true,
            supportsFavorites = true,
            onToggleArchive = {},
            onToggleFavorite = {},
        )
        assertEquals(listOf("archive", "favorite"), laterActions.map { it.id })
        assertEquals(listOf("Archive", "Favorite"), laterActions.map { it.label })
        assertEquals(listOf(EInkButtonTone.PRIMARY, EInkButtonTone.NEUTRAL), laterActions.map { it.tone })
        assertTrue(laterActions.all { it.enabled && it.icon != null })

        val archiveFavDisabled = buildLaterInlineActions(
            doc = laterUnfav.copy(location = DocumentLocations.ARCHIVE, isFavorite = true),
            supportsArchive = false,
            supportsFavorites = false,
            onToggleArchive = {},
            onToggleFavorite = {},
        )
        assertEquals(listOf("move_to_later", "remove_favorite"), archiveFavDisabled.map { it.id })
        assertEquals(listOf("Move to Saved", "Remove Favorite"), archiveFavDisabled.map { it.label })
        assertFalse(archiveFavDisabled[0].enabled)
        assertFalse(archiveFavDisabled[1].enabled)
        assertTrue(archiveFavDisabled.all { it.icon != null })
    }

    @Test
    fun toggleFeedArticleSeen_supportsUnseenAndSeenTabsDebounceAndRapidSerialization() = runTest(testDispatcher) {
        val feedUnseen1 = ReaderDocumentEntity(
            id = "feed_u1",
            tabSlot = TabSlot.FEED.name,
            kind = DocumentKinds.ARTICLE,
            location = DocumentLocations.FEED,
            title = "Unseen 1",
            feedPublishedAtMs = 1_000L,
            isSeen = false,
        )
        val feedUnseen2 = ReaderDocumentEntity(
            id = "feed_u2",
            tabSlot = TabSlot.FEED.name,
            kind = DocumentKinds.ARTICLE,
            location = DocumentLocations.FEED,
            title = "Unseen 2",
            feedPublishedAtMs = 2_000L,
            isSeen = false,
        )
        val seenDocs = (1..5).map { idx ->
            ReaderDocumentEntity(
                id = "feed_s$idx",
                tabSlot = TabSlot.FEED.name,
                kind = DocumentKinds.ARTICLE,
                location = DocumentLocations.FEED,
                title = "Seen $idx",
                feedPublishedAtMs = (100 - idx) * 1_000L,
                readingProgress = 1f,
                isSeen = true,
            )
        }
        val feedBackend = FakeFeedBackend()
        val harness = createHarness(
            feedBackend = feedBackend,
            initialDocs = listOf(feedUnseen1, feedUnseen2) + seenDocs,
        )
        advanceUntilIdle()

        // 1. Mark unseen -> seen: stays in sessionSeenIds on Unseen tab + 1.5s debounced bulk flush
        harness.viewModel.toggleFeedArticleSeen(feedUnseen1)
        runCurrent()
        assertEquals("Marked seen", harness.viewModel.uiState.value.homeToastMessage)
        assertTrue("feed_u1" in harness.viewModel.uiState.value.sessionSeenIds)
        assertEquals(listOf("feed_u1", "feed_u2"), harness.viewModel.uiState.value.feedUnseenArticles.map { it.id })
        assertTrue(harness.documentDao.getById("feed_u1")!!.isSeen)
        assertTrue(feedBackend.bulkSetSeenCalls.isEmpty())

        advanceTimeBy(1_499L)
        runCurrent()
        assertTrue(feedBackend.bulkSetSeenCalls.isEmpty())

        advanceTimeBy(1L)
        runCurrent()
        assertEquals(listOf(listOf("feed_u1") to true), feedBackend.bulkSetSeenCalls)

        // 2. Toggle session-seen item back to unseen -> zero-flicker retention in feedUnseenArticles, isSeen = false
        val sessionMarkedDoc = harness.viewModel.uiState.value.feedUnseenArticles.first { it.id == "feed_u1" }
        harness.viewModel.toggleFeedArticleSeen(sessionMarkedDoc)
        runCurrent()
        assertEquals("Marked unseen", harness.viewModel.uiState.value.homeToastMessage)
        assertFalse("feed_u1" in harness.viewModel.uiState.value.sessionSeenIds)
        assertEquals(listOf("feed_u1", "feed_u2"), harness.viewModel.uiState.value.feedUnseenArticles.map { it.id })
        assertFalse(harness.viewModel.uiState.value.feedUnseenArticles.first { it.id == "feed_u1" }.isSeen)
        advanceTimeBy(1_500L)
        runCurrent()
        assertFalse(harness.documentDao.getById("feed_u1")!!.isSeen)
        assertEquals(false, feedBackend.bulkSetSeenCalls.last().second)

        // 3. On Seen tab (5 items -> page 1 holds feed_s5): mark feed_s5 unseen -> leaves Seen, enters Unseen, clamps page 1 -> 0
        feedBackend.bulkSetSeenCalls.clear()
        harness.viewModel.selectFeedFilter(FeedFilter.SEEN)
        harness.viewModel.setFeedSeenPage(1)
        runCurrent()
        assertEquals(1, harness.viewModel.uiState.value.feedSeenPage)

        harness.viewModel.toggleFeedArticleSeen(seenDocs.last())
        runCurrent()
        assertEquals("Marked unseen", harness.viewModel.uiState.value.homeToastMessage)
        assertFalse("feed_s5" in harness.viewModel.uiState.value.feedSeenArticles.map { it.id })
        assertTrue("feed_s5" in harness.viewModel.uiState.value.feedUnseenArticles.map { it.id })
        assertEquals(0, harness.viewModel.uiState.value.feedSeenPage)

        advanceUntilIdle()
        assertFalse(harness.documentDao.getById("feed_s5")!!.isSeen)
        assertEquals(listOf(listOf("feed_s5") to false), feedBackend.bulkSetSeenCalls)

        // 4. Rapid Seen -> Unseen -> Seen serialization ends consistently seen in DB + remote
        feedBackend.bulkSetSeenCalls.clear()
        harness.viewModel.selectFeedFilter(FeedFilter.UNSEEN)
        runCurrent()
        harness.viewModel.toggleFeedArticleSeen(feedUnseen2)
        runCurrent()
        harness.viewModel.toggleFeedArticleSeen(harness.viewModel.uiState.value.feedUnseenArticles.first { it.id == "feed_u2" })
        runCurrent()
        harness.viewModel.toggleFeedArticleSeen(harness.viewModel.uiState.value.feedUnseenArticles.first { it.id == "feed_u2" })
        advanceUntilIdle()
        assertTrue(harness.documentDao.getById("feed_u2")!!.isSeen)
        assertEquals(true, feedBackend.bulkSetSeenCalls.last().second)

        // 5. Disconnect FEED clears pendingUnseenIds without stale leak when reconnecting
        harness.viewModel.toggleFeedArticleSeen(harness.viewModel.uiState.value.feedSeenArticles.first())
        harness.viewModel.disconnectTab(TabSlot.FEED)
        advanceUntilIdle()
        assertTrue(harness.viewModel.uiState.value.feedUnseenArticles.isEmpty())
        assertTrue(harness.viewModel.uiState.value.sessionSeenIds.isEmpty())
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
        harness.viewModel.closeReaderToHome()

        laterGate.complete(Unit)
        advanceUntilIdle()
        assertFalse(harness.documentDao.getById("fav_a")!!.isFavorite)
        assertTrue(harness.documentDao.getById("fav_b")!!.isFavorite)

        // 3. Disconnecting TabSlot.LATER cancels only Later overrides while keeping queued Books favorite intact
        gateLaterFav = false
        harness.viewModel.openDocument(bookD)
        runCurrent()
        harness.viewModel.toggleActiveDocumentFavorite()
        harness.viewModel.closeReaderToHome()
        harness.viewModel.toggleLaterArticleFavorite(harness.viewModel.uiState.value.laterArticles.first { it.id == "fav_b" })
        runCurrent()

        harness.viewModel.disconnectTab(TabSlot.LATER)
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
        assertEquals("Marked seen", harness.viewModel.uiState.value.homeToastMessage)

        advanceTimeBy(1_800L)
        runCurrent()
        assertNull(harness.viewModel.uiState.value.homeToastMessage)

        harness.viewModel.toggleFeedArticleSeen(harness.viewModel.uiState.value.feedUnseenArticles.single())
        runCurrent()
        assertEquals("Marked unseen", harness.viewModel.uiState.value.homeToastMessage)

        harness.viewModel.openDocument(doc)
        runCurrent()
        assertNull(harness.viewModel.uiState.value.homeToastMessage)
    }

    @Test
    fun favoriteMutationQueue_and_feedSeenController_handleImmediateDispatchSafely() = runTest(testDispatcher) {
        val unconfined = UnconfinedTestDispatcher(testScheduler)
        val queueScope = kotlinx.coroutines.CoroutineScope(unconfined + kotlinx.coroutines.SupervisorJob())
        try {
            val laterDoc = ReaderDocumentEntity(
                id = "imm_later_1",
                tabSlot = TabSlot.LATER.name,
                kind = DocumentKinds.ARTICLE,
                location = DocumentLocations.LATER,
                title = "Immediate Later Article",
                isFavorite = false,
            )
            val bookDoc = ReaderDocumentEntity(
                id = "imm_book_1",
                tabSlot = TabSlot.BOOKS.name,
                kind = DocumentKinds.BOOK,
                location = DocumentLocations.LATER,
                title = "Immediate Book",
                isFavorite = false,
            )
            val laterBackend = FakeLaterBackend()
            val bookGate = CompletableDeferred<Unit>()
            val booksBackend = object : FakeBooksBackend() {
                override suspend fun setFavorite(
                    account: AccountRecord,
                    remoteDocId: String,
                    isFavorite: Boolean,
                    knownOpaqueTagsJson: String,
                ): String? {
                    if (remoteDocId == bookDoc.id) {
                        bookGate.await()
                    }
                    return super.setFavorite(account, remoteDocId, isFavorite, knownOpaqueTagsJson)
                }
            }
            val syncHarness = TestSyncHarness(
                tempDir = tempDir,
                ioDispatcher = unconfined,
                accountStore = InMemoryAccountStore.readwiseLegacy("tok"),
                documentDao = InMemoryReaderDocumentDao(listOf(laterDoc, bookDoc)),
                laterBackend = laterBackend,
                booksBackend = booksBackend,
            )
            val queue = FavoriteMutationQueue(
                scope = queueScope,
                syncCoordinator = syncHarness.syncCoordinator,
                documentDao = syncHarness.documentDao,
                ioDispatcher = unconfined,
            )
            val drainedIds = mutableListOf<String>()

            // Immediate enqueueToggle must persist to Room & remote (previously dropped when favoritePersistJob === myJob failed)
            val nextFav = queue.enqueueToggle(laterDoc) { id, _ -> drainedIds += id }
            assertTrue(nextFav)
            assertTrue(syncHarness.documentDao.getById(laterDoc.id)!!.isFavorite)
            assertEquals(listOf(Triple(laterDoc.id, true, "[]")), laterBackend.favoriteCalls)
            assertEquals(listOf(laterDoc.id), drainedIds)

            // cancelForTab restarting a remaining queued tab on an immediate dispatcher must also drain
            queue.enqueueToggle(bookDoc) { _, _ -> }
            queue.enqueueToggle(laterDoc.copy(isFavorite = true)) { id, _ -> drainedIds += id }
            queue.cancelForTab(TabSlot.BOOKS)
            bookGate.complete(Unit)
            assertFalse(syncHarness.documentDao.getById(laterDoc.id)!!.isFavorite)
            assertEquals(listOf(laterDoc.id, laterDoc.id), drainedIds)

            // FeedSeenController.markSingleArticleUnseen on immediate dispatcher when sync returns synchronously
            val unboundFeedAccountStore = InMemoryAccountStore()
            val unboundHarness = TestSyncHarness(
                tempDir = tempDir,
                ioDispatcher = unconfined,
                accountStore = unboundFeedAccountStore,
            )
            val feedController = FeedSeenController(
                scope = queueScope,
                syncCoordinator = unboundHarness.syncCoordinator,
            )
            // Must not throw UninitializedPropertyAccessException on immediate completion (no binding / flushImmediately = true)
            feedController.markSingleArticleUnseen(docId = "feed_missing", flushImmediately = true)
            assertTrue("feed_missing" in feedController.pendingUnseenIdsFlow.value)
        } finally {
            queueScope.coroutineContext[kotlinx.coroutines.Job]?.cancel()
        }
    }

    @Test
    fun readerViewModel_wifiReconnectFalseToTrueAndSetNonEInkMode_triggerRssFeedImageBackfill() = runTest(testDispatcher) {
        val bgScope = kotlinx.coroutines.CoroutineScope(testDispatcher + kotlinx.coroutines.SupervisorJob())
        val acc = AccountRecord(
            id = AccountId("fb_vm_trigger"),
            provider = ProviderType.FEEDBIN,
            displayLabel = "Feedbin",
            serverHost = "api.feedbin.com",
            credentials = AuthCredentials.FeedbinBasic("u@e.com", "pw"),
        )
        val imgUrl = "https://cdn.test/vm_hero.png"
        val png = ReaderTestFixtures.makeValidPngHeader(1080, 720)
        val assetDownloader = FakeAssetDownloader(binaryAssets = mutableMapOf(imgUrl to png))
        val netMonitor = FakeNetworkMonitor(NetworkState(isConnected = true, isUnmeteredWifi = false))
        val prefs = InMemoryAppPreferences(nonEInkMode = false, wifiOnlyDownloads = false)
        val feedBackend = FakeFeedBackend(authoritativeFeedInResult = false)
        val provider = FakeBackendProvider(
            descriptor = BackendDescriptor(
                provider = ProviderType.FEEDBIN,
                displayName = "Feedbin",
                supportedTabs = ProviderType.FEEDBIN.supportedTabs,
                authSpec = AuthSpec.BasicAuth(helperText = "Feedbin"),
                capabilitiesByTab = mapOf(TabSlot.FEED to TEST_READWISE_FEED_CAPS),
            ),
            feed = feedBackend,
        )
        val docId = com.epod.reader.backends.model.buildLocalDocId(acc, "vm_1")
        val htmlFile = File(tempDir, "vm_1.html").apply {
            writeText("""<p>Hero</p><img src="$imgUrl" width="1080" height="720">""")
        }
        val docDao = InMemoryReaderDocumentDao(
            listOf(
                ReaderDocumentEntity(
                    id = docId,
                    tabSlot = TabSlot.FEED.name,
                    providerId = ProviderType.FEEDBIN.id,
                    accountId = acc.id.value,
                    remoteId = "vm_1",
                    kind = DocumentKinds.ARTICLE,
                    location = DocumentLocations.FEED,
                    title = "VM Trigger",
                    isSeen = false,
                    isDownloaded = true,
                    localContentPath = htmlFile.absolutePath,
                ),
            ),
        )
        val accountStore = InMemoryAccountStore(
            com.epod.reader.backends.auth.AccountStoreSnapshot(
                legacyMigrationDone = true,
                accounts = listOf(acc),
                tabBindings = mapOf(TabSlot.FEED to acc.id),
            ),
        )
        val registry = FakeBackendRegistry(listOf(provider))
        val syncHarness = TestSyncHarness(
            tempDir = tempDir,
            ioDispatcher = testDispatcher,
            accountStore = accountStore,
            documentDao = docDao,
            preferences = prefs,
            networkMonitor = netMonitor,
            assetDownloader = assetDownloader,
            feedBackend = feedBackend,
            backendRegistry = registry,
            prefetchScope = bgScope,
            screenMetricsProvider = { com.epod.reader.data.DeviceScreenMetricsPx(1080, 2400) },
        )
        val vm = ReaderViewModel(
            accountStore = accountStore,
            backendRegistry = registry,
            outboxDao = syncHarness.outboxDao,
            preferences = prefs,
            documentDao = docDao,
            syncCoordinator = syncHarness.syncCoordinator,
            downloadManager = syncHarness.downloadManager,
            artworkRepository = syncHarness.artworkRepository,
            sessionTracker = syncHarness.sessionTracker,
            pageLayoutEngine = PageLayoutEngine(measurer = DeterministicTestMeasurer()),
            ioDispatcher = testDispatcher,
            defaultDispatcher = testDispatcher,
            nowMs = { DEFAULT_TEST_NOW_MS + testScheduler.currentTime },
            networkMonitor = netMonitor,
        )
        try {
            advanceUntilIdle()
            assertFalse(syncHarness.downloadManager.hasFeedImagePrefetchMarker(docId, colorMode = false))

            // 1. Backgrounded unmetered Wi-Fi reconnect MUST NOT start prefetch immediately; deferred until foreground
            netMonitor.setState(isConnected = true, isUnmeteredWifi = true)
            advanceTimeBy(60_000L)
            advanceUntilIdle()
            assertFalse(syncHarness.downloadManager.hasFeedImagePrefetchMarker(docId, colorMode = false))

            // Switch back to cellular and start foreground (consumes initial foreground cooldown sync on cellular)
            netMonitor.setState(isConnected = true, isUnmeteredWifi = false)
            runCurrent()
            vm.onForegroundStart()
            advanceUntilIdle()
            assertFalse(syncHarness.downloadManager.hasFeedImagePrefetchMarker(docId, colorMode = false))

            // 2. Screen-off unmetered Wi-Fi reconnect defers until screen becomes interactive again
            vm.onScreenInteractiveChanged(false)
            netMonitor.setState(isConnected = true, isUnmeteredWifi = true)
            advanceTimeBy(60_000L)
            advanceUntilIdle()
            assertFalse(syncHarness.downloadManager.hasFeedImagePrefetchMarker(docId, colorMode = false))

            vm.onScreenInteractiveChanged(true)
            advanceUntilIdle()
            assertTrue(syncHarness.downloadManager.hasFeedImagePrefetchMarker(docId, colorMode = false))

            // 3. Foreground + interactive cellular -> unmetered Wi-Fi debounces for RECONNECT_SYNC_DEBOUNCE_MS,
            //    and cancelling mid-debounce onBackgroundStop defers until next onForegroundStart()
            val doc2Id = com.epod.reader.backends.model.buildLocalDocId(acc, "vm_2")
            val html2 = File(tempDir, "vm_2.html").apply {
                writeText("""<p>Hero 2</p><img src="$imgUrl" width="1080" height="720">""")
            }
            docDao.upsert(
                ReaderDocumentEntity(
                    id = doc2Id,
                    tabSlot = TabSlot.FEED.name,
                    providerId = ProviderType.FEEDBIN.id,
                    accountId = acc.id.value,
                    remoteId = "vm_2",
                    kind = DocumentKinds.ARTICLE,
                    location = DocumentLocations.FEED,
                    title = "VM Trigger 2",
                    isSeen = false,
                    isDownloaded = true,
                    localContentPath = html2.absolutePath,
                ),
            )
            netMonitor.setState(isConnected = true, isUnmeteredWifi = false)
            runCurrent()
            netMonitor.setState(isConnected = true, isUnmeteredWifi = true)
            advanceTimeBy(ReaderViewModel.RECONNECT_SYNC_DEBOUNCE_MS - 1L)
            runCurrent()
            assertFalse(syncHarness.downloadManager.hasFeedImagePrefetchMarker(doc2Id, colorMode = false))

            // Stopping mid-debounce cancels timer and defers until next onForegroundStart() within cooldown
            vm.onBackgroundStop()
            advanceTimeBy(60_000L)
            advanceUntilIdle()
            assertFalse(syncHarness.downloadManager.hasFeedImagePrefetchMarker(doc2Id, colorMode = false))

            vm.onForegroundStart()
            advanceUntilIdle()
            assertTrue(syncHarness.downloadManager.hasFeedImagePrefetchMarker(doc2Id, colorMode = false))

            // 4. Foreground + interactive unmetered Wi-Fi debounce completes cleanly after full RECONNECT_SYNC_DEBOUNCE_MS
            val doc3Id = com.epod.reader.backends.model.buildLocalDocId(acc, "vm_3")
            val html3 = File(tempDir, "vm_3.html").apply {
                writeText("""<p>Hero 3</p><img src="$imgUrl" width="1080" height="720">""")
            }
            docDao.upsert(
                ReaderDocumentEntity(
                    id = doc3Id,
                    tabSlot = TabSlot.FEED.name,
                    providerId = ProviderType.FEEDBIN.id,
                    accountId = acc.id.value,
                    remoteId = "vm_3",
                    kind = DocumentKinds.ARTICLE,
                    location = DocumentLocations.FEED,
                    title = "VM Trigger 3",
                    isSeen = false,
                    isDownloaded = true,
                    localContentPath = html3.absolutePath,
                ),
            )
            netMonitor.setState(isConnected = true, isUnmeteredWifi = false)
            runCurrent()
            netMonitor.setState(isConnected = true, isUnmeteredWifi = true)
            advanceTimeBy(ReaderViewModel.RECONNECT_SYNC_DEBOUNCE_MS - 1L)
            runCurrent()
            assertFalse(syncHarness.downloadManager.hasFeedImagePrefetchMarker(doc3Id, colorMode = false))
            advanceTimeBy(1L)
            advanceUntilIdle()
            assertTrue(syncHarness.downloadManager.hasFeedImagePrefetchMarker(doc3Id, colorMode = false))

            // 5. setNonEInkMode(true) -> triggers MODE_SWITCH color image prefetch
            vm.setNonEInkMode(true)
            advanceUntilIdle()
            assertTrue(syncHarness.downloadManager.hasFeedImagePrefetchMarker(docId, colorMode = true))
        } finally {
            bgScope.coroutineContext[kotlinx.coroutines.Job]?.cancel()
        }
    }

    @Test
    fun tabStatusProjection_stripsSyncProgressCountsFromUiState_whileCurrentTabSyncProgressExposesLiveCounts() = runTest(testDispatcher) {
        val meta1 = testNormalizedDocument(
            remoteId = "lat_1",
            tabSlot = TabSlot.LATER,
            title = "Later 1",
            htmlContent = null,
        )
        val meta2 = testNormalizedDocument(
            remoteId = "lat_2",
            tabSlot = TabSlot.LATER,
            title = "Later 2",
            htmlContent = null,
        )
        val meta3 = testNormalizedDocument(
            remoteId = "lat_3",
            tabSlot = TabSlot.LATER,
            title = "Later 3",
            htmlContent = null,
        )

        val progressTick1Reached = CompletableDeferred<Unit>()
        val progressTick1Release = CompletableDeferred<Unit>()
        val progressTick2Reached = CompletableDeferred<Unit>()
        val progressTick2Release = CompletableDeferred<Unit>()
        val secondFetchEntered = CompletableDeferred<Unit>()
        val secondFetchRelease = CompletableDeferred<Unit>()

        val laterBackend = object : FakeLaterBackend(
            laterDocs = listOf(meta1, meta2, meta3),
            docById = mutableMapOf(
                "lat_1" to meta1.copy(htmlContent = "<p>Body 1</p>"),
                "lat_2" to meta2.copy(htmlContent = "<p>Body 2</p>"),
                "lat_3" to meta3.copy(htmlContent = "<p>Body 3</p>"),
            ),
            onFetchDocumentHook = { remoteId ->
                if (remoteId == "lat_2") {
                    secondFetchEntered.complete(Unit)
                    secondFetchRelease.await()
                }
            },
        ) {
            override suspend fun syncLaterAndArchive(
                account: AccountRecord,
                syncState: TabSyncState?,
                forceFullSync: Boolean,
                includeHtmlContent: Boolean,
                syncCycleId: String?,
                sharedMinWatermark: String?,
                includeRawBookUrlsInDelta: Boolean,
                onProgress: ((loaded: Int, total: Int) -> Unit)?,
            ): BackendSyncResult<com.epod.reader.backends.model.NormalizedDocument> {
                onProgress?.invoke(1, 3)
                progressTick1Reached.complete(Unit)
                progressTick1Release.await()

                onProgress?.invoke(2, 3)
                progressTick2Reached.complete(Unit)
                progressTick2Release.await()

                return super.syncLaterAndArchive(
                    account = account,
                    syncState = syncState,
                    forceFullSync = forceFullSync,
                    includeHtmlContent = includeHtmlContent,
                    syncCycleId = syncCycleId,
                    sharedMinWatermark = sharedMinWatermark,
                    includeRawBookUrlsInDelta = includeRawBookUrlsInDelta,
                    onProgress = onProgress,
                )
            }
        }

        val harness = createHarness(laterBackend = laterBackend)
        advanceUntilIdle()

        val uiStateEmissions = mutableListOf<ReaderUiState>()
        val collectorJob = backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
            harness.viewModel.uiState.collect { uiStateEmissions.add(it) }
        }
        try {
            harness.viewModel.syncTab(TabSlot.LATER, forceFull = true)
            runCurrent()
            progressTick1Reached.await()

            // Phase 1 (count-only onProgress tick 1/3 -> 2/3): uiState strips counts and does not re-emit
            val projectedAtTick1 = harness.viewModel.uiState.value.tabStatusBySlot[TabSlot.LATER]
            assertEquals(true, projectedAtTick1?.syncProgress?.active)
            assertEquals(0, projectedAtTick1?.syncProgress?.completed)
            assertEquals(0, projectedAtTick1?.syncProgress?.total)
            val liveAtTick1 = harness.viewModel.currentTabSyncProgress(TabSlot.LATER)
            assertTrue(liveAtTick1.active)
            assertEquals(1, liveAtTick1.completed)
            assertEquals(3, liveAtTick1.total)

            val emissionsBeforeTick2 = uiStateEmissions.size
            progressTick1Release.complete(Unit)
            runCurrent()
            progressTick2Reached.await()

            assertEquals(emissionsBeforeTick2, uiStateEmissions.size)
            val liveAtTick2 = harness.viewModel.currentTabSyncProgress(TabSlot.LATER)
            assertTrue(liveAtTick2.active)
            assertEquals(2, liveAtTick2.completed)
            assertEquals(3, liveAtTick2.total)
            assertEquals(0, harness.viewModel.uiState.value.tabStatusBySlot[TabSlot.LATER]?.syncProgress?.completed)
            assertEquals(0, harness.viewModel.uiState.value.tabStatusBySlot[TabSlot.LATER]?.syncProgress?.total)

            // Phase 2 (mid-auto-download blocked inside fetchArticleHtml for lat_2 after lat_1 finishes)
            progressTick2Release.complete(Unit)
            runCurrent()
            secondFetchEntered.await()

            val projectedMidDownload = harness.viewModel.uiState.value.tabStatusBySlot[TabSlot.LATER]
            assertEquals(true, projectedMidDownload?.syncProgress?.active)
            assertEquals(0, projectedMidDownload?.syncProgress?.completed)
            assertEquals(0, projectedMidDownload?.syncProgress?.total)

            val liveMidDownload = harness.viewModel.currentTabSyncProgress(TabSlot.LATER)
            assertTrue(liveMidDownload.active)
            assertTrue("Expected completed > 0, got ${liveMidDownload.completed}", liveMidDownload.completed > 0)
            assertTrue("Expected total > 0, got ${liveMidDownload.total}", liveMidDownload.total > 0)

            secondFetchRelease.complete(Unit)
            advanceUntilIdle()
            assertFalse(harness.viewModel.currentTabSyncProgress(TabSlot.LATER).active)
        } finally {
            progressTick1Release.complete(Unit)
            progressTick2Release.complete(Unit)
            secondFetchRelease.complete(Unit)
            collectorJob.cancel()
        }
    }
}
