package com.epod.reader.ui

import android.content.ContextWrapper
import com.epod.eink.security.EphemeralMemorySharedPreferences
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
import com.epod.reader.backends.common.maskReadwiseToken
import com.epod.reader.backends.common.sanitizeReadwiseToken
import com.epod.reader.backends.common.sha256Hex
import com.epod.reader.backends.model.AccountId
import com.epod.reader.backends.model.AccountRecord
import com.epod.reader.backends.model.AuthCredentials
import com.epod.reader.backends.model.AuthSpec
import com.epod.reader.backends.model.BackendCapabilities
import com.epod.reader.backends.model.BackendDescriptor
import com.epod.reader.backends.model.BackendException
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
import com.epod.reader.ui.screens.buildTabConnectOptions
import com.epod.reader.ui.screens.computeArticleItemsPerPage
import com.epod.reader.ui.screens.computeArticleRowLayout
import com.epod.reader.ui.screens.computeReaderSettingsEstimatedContentHeightDp
import com.epod.reader.ui.screens.computeReaderSettingsGapCount
import com.epod.reader.ui.screens.computeVisibleReaderPageIndex
import com.epod.reader.ui.screens.countReaderBottomBarActions
import com.epod.reader.ui.screens.extractBatteryPercent
import com.epod.reader.ui.screens.resolveActiveTocIndex
import com.epod.reader.ui.screens.resolveReaderBottomBarButtonSpacingDp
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
class ReaderViewModelTest {

    private val testDispatcher = StandardTestDispatcher()
    private lateinit var tempDir: File

    @Before
    fun setUp() {
        Dispatchers.setMain(testDispatcher)
        tempDir = Files.createTempDirectory("reader_vm_test").toFile()
    }

    @After
    fun tearDown() {
        Dispatchers.resetMain()
        tempDir.deleteRecursively()
    }

    @Test
    fun startupOnHomeAndConnectSource_validatesTokenSavesBindsTabAndSyncs() = runTest(testDispatcher) {
        val accountStore = InMemoryAccountStore.empty()
        val feedBackend = FakeFeedBackend()
        val laterBackend = FakeLaterBackend(
            laterDocs = listOf(
                testNormalizedDocument(
                    remoteId = "art_1",
                    tabSlot = TabSlot.LATER,
                    location = NormalizedArticleLocation.LATER,
                    title = "First Essay",
                    author = "Ada",
                    sourceName = "Example",
                    wordCount = 440,
                    htmlContent = "<p>Hello Readwise world.</p>",
                    remoteUpdatedAtMs = DEFAULT_TEST_NOW_MS,
                ),
            ),
        )
        val booksBackend = FakeBooksBackend()
        val registry = FakeBackendRegistry.readwiseOnly(
            feedBackend = feedBackend,
            laterBackend = laterBackend,
            booksBackend = booksBackend,
            authHandler = { submission ->
                val raw = (submission as AuthSubmission.Token).rawToken
                if (sanitizeReadwiseToken(raw) == "good_tok") {
                    AuthVerificationResult.Success(
                        displayLabel = maskReadwiseToken("good_tok"),
                        serverHost = "readwise.io",
                        credentials = AuthCredentials.ReadwiseToken("good_tok", sha256Hex("good_tok")),
                    )
                } else {
                    AuthVerificationResult.Failure("Invalid Readwise access token", isUnauthorized = true)
                }
            },
        )
        val harness = createHarness(
            accountStore = accountStore,
            feedBackend = feedBackend,
            laterBackend = laterBackend,
            booksBackend = booksBackend,
            backendRegistry = registry,
        )
        advanceUntilIdle()

        // Direct startup on Home even with 0 configured accounts; volume keys no-op on unconfigured tab
        assertEquals(AppRoute.Home, harness.viewModel.uiState.value.route)
        assertFalse(harness.viewModel.uiState.value.hasAnyConfiguredTab)
        assertFalse(harness.viewModel.onVolumeDownPressed())
        assertFalse(harness.viewModel.onVolumeUpPressed())

        harness.viewModel.openConnectSource(
            provider = ProviderType.READWISE,
            targetTab = TabSlot.LATER,
            returnToAccounts = false,
        )
        assertTrue(harness.viewModel.uiState.value.route is AppRoute.ConnectSource)

        // Blank token
        harness.viewModel.updateConnectSourceToken("   ")
        harness.viewModel.submitConnectSource()
        assertEquals(
            "Enter a Readwise access token.",
            harness.viewModel.uiState.value.connectSourceState?.errorMessage,
        )
        assertTrue(harness.viewModel.uiState.value.route is AppRoute.ConnectSource)

        // Invalid token
        harness.viewModel.updateConnectSourceToken("bad_tok")
        harness.viewModel.submitConnectSource()
        advanceUntilIdle()
        assertNotNull(harness.viewModel.uiState.value.connectSourceState?.errorMessage)
        assertFalse(accountStore.hasAnyConfiguredTab())

        // Valid token with prefix -> sanitized, saved, bound to LATER, navigated Home, synced
        harness.viewModel.updateConnectSourceToken("Token good_tok")
        harness.viewModel.submitConnectSource()
        advanceUntilIdle()
        assertTrue(accountStore.hasAnyConfiguredTab())
        val boundAccountId = accountStore.bindingFor(TabSlot.LATER)
        assertNotNull(boundAccountId)
        val creds = accountStore.accountFor(boundAccountId!!)?.credentials as AuthCredentials.ReadwiseToken
        assertEquals("good_tok", creds.token)
        assertEquals(AppRoute.Home, harness.viewModel.uiState.value.route)
        assertNull(harness.viewModel.uiState.value.connectSourceState)
        assertEquals(1, harness.viewModel.uiState.value.laterArticles.size)
        assertEquals("First Essay", harness.viewModel.uiState.value.laterArticles.first().title)
    }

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
    fun openDocument_downloadsUncachedArchiveArticleOnTapAndPaginates() = runTest(testDispatcher) {
        val longParagraph = List(45) { "Sentence $it inside an archived Readwise article for reflow." }
            .joinToString(" ")
        val laterBackend = FakeLaterBackend(
            docById = mutableMapOf(
                "arch_1" to testNormalizedDocument(
                    remoteId = "arch_1",
                    tabSlot = TabSlot.LATER,
                    location = NormalizedArticleLocation.ARCHIVE,
                    title = "Deep Dive",
                    author = "Grace",
                    htmlContent = "<h1>Heading</h1><p>$longParagraph</p>",
                ),
            ),
        )
        val archEntity = ReaderDocumentEntity(
            id = "arch_1",
            kind = DocumentKinds.ARTICLE,
            location = DocumentLocations.ARCHIVE,
            title = "Deep Dive",
            author = "Grace",
            isDownloaded = false,
            readingProgress = 0.5f,
        )
        val harness = createHarness(
            laterBackend = laterBackend,
            initialDocs = listOf(archEntity),
        )
        advanceUntilIdle()

        harness.viewModel.openDocument(archEntity)
        advanceUntilIdle()

        val state = harness.viewModel.uiState.value
        assertEquals(AppRoute.Reader("arch_1"), state.route)
        assertFalse(state.isDownloadingDocument)
        assertFalse(state.isLoadingDocument)
        assertNull(state.documentLoadError)
        assertNotNull(state.parsedDocument)
        assertTrue(state.activeDoc?.isDownloaded == true)

        harness.viewModel.paginateReaderViewport(
            viewportWidthPx = 480,
            viewportHeightPx = 700,
            density = 1.5f,
            scaledDensity = 1.5f,
            footerReservePx = 84,
        )
        advanceUntilIdle()

        val paginatedState = harness.viewModel.uiState.value
        val paginated = paginatedState.paginatedDocument
        assertNotNull(paginated)
        assertTrue(paginated!!.pageCount > 1)
        // Anchored near 50%
        assertTrue(paginatedState.currentReaderPage > 0)

        // Tap right / Volume down turns page and persists progress
        val beforePage = paginatedState.currentReaderPage
        if (beforePage < paginated.pageCount - 1) {
            harness.viewModel.nextReaderPage()
            advanceUntilIdle()
            assertEquals(beforePage + 1, harness.viewModel.uiState.value.currentReaderPage)
        }
    }

    @Test
    fun openBook_tracksSessionAcrossPageTurnsAndEmitsOutboxSessionOnClose() = runTest(testDispatcher) {
        val epubFile = File(tempDir, "book.epub")
        val longChapterBody = (1..200).joinToString(" ") { "Word$it" }
        ReaderTestFixtures.writeMinimalEpub(
            dest = epubFile,
            title = "Clean Architecture",
            author = "Robert",
            chapters = listOf("Chapter One" to "<html><body><h1>Chapter One</h1><p>$longChapterBody</p></body></html>"),
            includeNav = false,
            includeNcx = true,
        )

        var clockMs = 1_700_000_000_000L
        val sessionTracker = ReadingSessionTracker(nowMs = { clockMs })

        val bookEntity = ReaderDocumentEntity(
            id = "doc_book_1",
            kind = DocumentKinds.BOOK,
            location = DocumentLocations.LATER,
            remoteBookId = "rw_book_99",
            title = "Clean Architecture",
            author = "Robert",
            localContentPath = epubFile.absolutePath,
            isDownloaded = true,
            readingProgress = 0f,
        )
        val harness = createHarness(
            initialDocs = listOf(bookEntity),
            sessionTracker = sessionTracker,
            networkOnline = false, // keep outbox queued so we can inspect it
        )
        advanceUntilIdle()

        harness.viewModel.openDocument(bookEntity)
        advanceUntilIdle()

        harness.viewModel.paginateReaderViewport(480, 680, 1.5f, 1.5f, 84)
        advanceUntilIdle()

        assertTrue((harness.viewModel.uiState.value.paginatedDocument?.pageCount ?: 0) >= 2)

        // Read for 90 seconds and turn page
        clockMs += 90_000L
        harness.viewModel.nextReaderPage()
        advanceUntilIdle()

        // Read 30 more seconds and close back to Home
        clockMs += 30_000L
        harness.viewModel.closeReaderToHome()
        advanceUntilIdle()

        assertEquals(AppRoute.Home, harness.viewModel.uiState.value.route)
        val mutations = harness.outboxDao.getAllOrdered()
        assertTrue(mutations.any { it.mutationType == MutationTypes.UPDATE_PROGRESS && it.docId == "doc_book_1" })
        assertTrue(mutations.any { it.mutationType == MutationTypes.CREATE_BOOK_SESSION && it.docId == "doc_book_1" })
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
    fun booksList_includesFinishedBooksAt100PercentSortedByRecentActivity() = runTest(testDispatcher) {
        var now = 20_000L
        val epubFile = File(tempDir, "books_sort.epub")
        ReaderTestFixtures.writeMinimalEpub(
            dest = epubFile,
            title = "Sort Book",
            chapters = listOf("Chapter 1" to "<html><body><p>Body.</p></body></html>"),
            includeNav = false,
        )
        val activeNewer = ReaderDocumentEntity(
            id = "b_active_newer",
            kind = DocumentKinds.BOOK,
            location = DocumentLocations.LATER,
            shelf = "currently_reading",
            title = "Active Newer",
            readingProgress = 0.45f,
            sortTimestampMs = 15_000L,
            addedAtMs = 15_000L,
        )
        val finishedOlder = ReaderDocumentEntity(
            id = "b_finished_older",
            kind = DocumentKinds.BOOK,
            location = DocumentLocations.ARCHIVE,
            shelf = "finished",
            title = "Finished Older",
            readingProgress = 0.85f,
            sortTimestampMs = 10_000L,
            addedAtMs = 10_000L,
        )
        val activeOldest = ReaderDocumentEntity(
            id = "b_active_oldest",
            kind = DocumentKinds.BOOK,
            location = DocumentLocations.LATER,
            shelf = "currently_reading",
            remoteBookId = "rw_oldest",
            title = "Active Oldest",
            readingProgress = 0.20f,
            localContentPath = epubFile.absolutePath,
            isDownloaded = true,
            sortTimestampMs = 5_000L,
            addedAtMs = 5_000L,
        )

        val harness = createHarness(
            initialDocs = listOf(activeOldest, finishedOlder, activeNewer),
            nowMs = { now },
        )
        advanceUntilIdle()

        assertEquals(
            listOf("b_active_newer", "b_finished_older", "b_active_oldest"),
            harness.viewModel.uiState.value.books.map { it.id },
        )
        assertEquals(
            1f,
            harness.viewModel.uiState.value.books.first { it.id == "b_finished_older" }.bookListProgress,
            0.001f,
        )

        harness.viewModel.openDocument(activeOldest)
        advanceUntilIdle()
        now = 30_000L
        harness.viewModel.requestConfirmAction()
        harness.viewModel.confirmPendingAction()
        advanceUntilIdle()

        assertEquals(
            listOf("b_active_oldest", "b_active_newer", "b_finished_older"),
            harness.viewModel.uiState.value.books.map { it.id },
        )
        val promoted = harness.viewModel.uiState.value.books.first()
        assertEquals("finished", promoted.shelf)
        assertEquals(1f, promoted.bookListProgress, 0.001f)
    }

    @Test
    fun reopeningFinishedBook_suppressesFinishActionAndKeepsRemoteProgressUntouched() = runTest(testDispatcher) {
        var now = 20_000L
        val epubFile = File(tempDir, "reopen_finished.epub")
        val longBody = (1..120).joinToString(" ") { "FinishedChapterWord$it" }
        ReaderTestFixtures.writeMinimalEpub(
            dest = epubFile,
            title = "Reopen Finished Book",
            chapters = listOf(
                "Chapter 1" to "<html><body><h1>Chapter 1</h1><p>$longBody</p></body></html>",
                "Chapter 2" to "<html><body><h1>Chapter 2</h1><p>$longBody</p></body></html>",
            ),
            includeNav = true,
        )
        val finishedBook = ReaderDocumentEntity(
            id = "book_fin_reopen",
            kind = DocumentKinds.BOOK,
            location = DocumentLocations.ARCHIVE,
            shelf = "finished",
            remoteBookId = "rw_fin_reopen",
            title = "Reopen Finished Book",
            readingProgress = 1f,
            localContentPath = epubFile.absolutePath,
            isDownloaded = true,
            sortTimestampMs = 5_000L,
            addedAtMs = 5_000L,
        )
        val activeOther = ReaderDocumentEntity(
            id = "book_active_other",
            kind = DocumentKinds.BOOK,
            location = DocumentLocations.LATER,
            shelf = "currently_reading",
            title = "Active Other",
            readingProgress = 0.5f,
            sortTimestampMs = 10_000L,
            addedAtMs = 10_000L,
        )
        val laterBackend = FakeLaterBackend()
        val booksBackend = FakeBooksBackend()
        val sessionTracker = ReadingSessionTracker(nowMs = { now })
        val harness = createHarness(
            laterBackend = laterBackend,
            booksBackend = booksBackend,
            initialDocs = listOf(finishedBook, activeOther),
            sessionTracker = sessionTracker,
            nowMs = { now },
        )
        advanceUntilIdle()

        assertEquals(
            listOf("book_active_other", "book_fin_reopen"),
            harness.viewModel.uiState.value.books.map { it.id },
        )

        harness.viewModel.openDocument(finishedBook)
        advanceUntilIdle()
        harness.viewModel.paginateReaderViewport(480, 680, 1.5f, 1.5f, 84)
        advanceUntilIdle()
        assertTrue((harness.viewModel.uiState.value.paginatedDocument?.pageCount ?: 0) >= 2)

        // Finish confirmation is suppressed on already-finished books; default confirmation is READ_BOOK_AGAIN and cancelable
        harness.viewModel.requestConfirmAction(ConfirmAction.FINISH_BOOK)
        assertEquals(ConfirmAction.NONE, harness.viewModel.uiState.value.confirmAction)
        harness.viewModel.requestConfirmAction()
        assertEquals(ConfirmAction.READ_BOOK_AGAIN, harness.viewModel.uiState.value.confirmAction)
        harness.viewModel.cancelConfirmAction()
        assertEquals(ConfirmAction.NONE, harness.viewModel.uiState.value.confirmAction)
        assertEquals(AppRoute.Reader("book_fin_reopen"), harness.viewModel.uiState.value.route)
        assertTrue("Reopened finished EPUB must not be pruned", epubFile.exists())

        // Browse back to page 0, spend 90s, background and close back to Home
        harness.viewModel.goToReaderPage(0)
        assertTrue(harness.viewModel.uiState.value.anchoredProgress < 1f)
        now += 90_000L
        harness.viewModel.onBackgroundStop()
        advanceUntilIdle()
        now += 10_000L
        harness.viewModel.closeReaderToHome()
        advanceUntilIdle()

        // Remote progress and MCP sessions/shelves must never be overwritten when browsing a finished book
        assertTrue(harness.outboxDao.getAllOrdered().isEmpty())
        assertTrue(laterBackend.progressUpdates.isEmpty())
        assertTrue(booksBackend.progressUpdates.isEmpty())
        assertTrue(booksBackend.recordedSessions.isEmpty())
        assertTrue(booksBackend.setBookStatusCalls.isEmpty())

        // Local activity promotes the browsed finished book to the top while keeping Books meter at 100%
        assertEquals(
            listOf("book_fin_reopen", "book_active_other"),
            harness.viewModel.uiState.value.books.map { it.id },
        )
        assertEquals(1f, harness.viewModel.uiState.value.books.first().bookListProgress, 0.001f)
    }

    @Test
    fun readAgainOnFinishedBook_restartsInPlaceToPageZeroAndResumesSessionTracking() = runTest(testDispatcher) {
        var now = 50_000L
        val epubFile = File(tempDir, "read_again.epub")
        val longBody = (1..140).joinToString(" ") { "RestartChapterWord$it" }
        ReaderTestFixtures.writeMinimalEpub(
            dest = epubFile,
            title = "Restart Book",
            chapters = listOf(
                "Chapter 1" to "<html><body><h1>Chapter 1</h1><p>$longBody</p></body></html>",
                "Chapter 2" to "<html><body><h1>Chapter 2</h1><p>$longBody</p></body></html>",
            ),
            includeNav = true,
        )
        val finishedTwoStep = ReaderDocumentEntity(
            id = "book_fin_2step",
            kind = DocumentKinds.BOOK,
            location = DocumentLocations.ARCHIVE,
            shelf = "finished",
            remoteBookId = "rw_fin_2step",
            title = "Restart Book 2-Step",
            readingProgress = 1f,
            localContentPath = epubFile.absolutePath,
            isDownloaded = true,
            sortTimestampMs = 5_000L,
            addedAtMs = 5_000L,
        )
        val finishedDirect = finishedTwoStep.copy(
            id = "book_fin_direct",
            remoteId = "book_fin_direct",
            remoteBookId = "rw_fin_direct",
            title = "Restart Book Direct",
            sortTimestampMs = 15_000L,
            addedAtMs = 15_000L,
        )
        val activeMiddle = ReaderDocumentEntity(
            id = "book_active_mid",
            kind = DocumentKinds.BOOK,
            location = DocumentLocations.LATER,
            shelf = "currently_reading",
            title = "Active Mid",
            readingProgress = 0.5f,
            sortTimestampMs = 10_000L,
            addedAtMs = 10_000L,
        )
        val booksBackend = FakeBooksBackend()
        val sessionTracker = ReadingSessionTracker(nowMs = { now })
        val harness = createHarness(
            booksBackend = booksBackend,
            initialDocs = listOf(finishedTwoStep, activeMiddle, finishedDirect),
            sessionTracker = sessionTracker,
            nowMs = { now },
        )
        advanceUntilIdle()

        // 1. Open finished book on final page -> 2-step overlay confirm Read Again -> stays open at page 1 (0%)
        harness.viewModel.openDocument(finishedTwoStep)
        advanceUntilIdle()
        harness.viewModel.paginateReaderViewport(480, 680, 1.5f, 1.5f, 84)
        advanceUntilIdle()
        assertTrue(harness.viewModel.uiState.value.currentReaderPage > 0)

        harness.viewModel.toggleReaderOverlay()
        harness.viewModel.requestConfirmAction()
        assertEquals(ConfirmAction.READ_BOOK_AGAIN, harness.viewModel.uiState.value.confirmAction)
        now = 60_000L
        harness.viewModel.confirmPendingAction()
        advanceUntilIdle()

        val stateAfter2Step = harness.viewModel.uiState.value
        assertEquals(AppRoute.Reader("book_fin_2step"), stateAfter2Step.route)
        assertEquals(0, stateAfter2Step.currentReaderPage)
        assertEquals(0f, stateAfter2Step.anchoredProgress, 0.0001f)
        assertFalse(stateAfter2Step.showOverlay)
        assertEquals(ConfirmAction.NONE, stateAfter2Step.confirmAction)
        assertFalse(stateAfter2Step.activeDoc!!.isFinishedBook)
        assertEquals(DocumentLocations.LATER, stateAfter2Step.activeDoc!!.location)
        assertEquals("currently_reading", stateAfter2Step.activeDoc!!.shelf)
        assertTrue(epubFile.exists())
        assertEquals(
            NormalizedBookShelf.CURRENTLY_READING,
            booksBackend.setBookStatusCalls.lastOrNull { it.remoteDocId == "book_fin_2step" }?.shelf,
        )
        assertEquals(
            0f,
            booksBackend.setBookStatusCalls.last { it.remoteDocId == "book_fin_2step" }.targetProgress!!,
            0.0001f,
        )
        assertEquals("book_fin_2step", stateAfter2Step.books.first().id)
        assertEquals(0f, stateAfter2Step.books.first().bookListProgress, 0.0001f)

        // Reading >=60s after restarting and closing records session and syncs new progress upstream
        now += 75_000L
        harness.viewModel.nextReaderPage()
        advanceUntilIdle()
        harness.viewModel.closeReaderToHome()
        advanceUntilIdle()

        assertEquals(AppRoute.Home, harness.viewModel.uiState.value.route)
        assertTrue(booksBackend.progressUpdates.last { it.first == "book_fin_2step" }.second > 0f)
        assertEquals(1, booksBackend.recordedSessions.size)
        assertEquals("rw_fin_2step", booksBackend.recordedSessions[0].remoteBookId)
        assertEquals(75, booksBackend.recordedSessions[0].durationSeconds)

        // 2. 1-tap final-page Read Again button executes directly without prior requestConfirmAction()
        harness.viewModel.openDocument(finishedDirect)
        advanceUntilIdle()
        harness.viewModel.paginateReaderViewport(480, 680, 1.5f, 1.5f, 84)
        advanceUntilIdle()
        assertTrue(harness.viewModel.uiState.value.currentReaderPage > 0)
        assertEquals(ConfirmAction.NONE, harness.viewModel.uiState.value.confirmAction)

        now += 10_000L
        harness.viewModel.confirmPendingAction()
        advanceUntilIdle()

        val stateAfterDirect = harness.viewModel.uiState.value
        assertEquals(AppRoute.Reader("book_fin_direct"), stateAfterDirect.route)
        assertEquals(0, stateAfterDirect.currentReaderPage)
        assertEquals(0f, stateAfterDirect.anchoredProgress, 0.0001f)
        assertEquals(
            NormalizedBookShelf.CURRENTLY_READING,
            booksBackend.setBookStatusCalls.lastOrNull { it.remoteDocId == "book_fin_direct" }?.shelf,
        )
        assertEquals(
            0f,
            booksBackend.setBookStatusCalls.last { it.remoteDocId == "book_fin_direct" }.targetProgress!!,
            0.0001f,
        )
        assertEquals("book_fin_direct", stateAfterDirect.books.first().id)
        assertEquals(0f, stateAfterDirect.books.first().bookListProgress, 0.0001f)

        // 3. READ_BOOK_AGAIN confirm request on an active (unfinished) book must stay NONE
        harness.viewModel.requestConfirmAction(ConfirmAction.READ_BOOK_AGAIN)
        assertEquals(ConfirmAction.NONE, harness.viewModel.uiState.value.confirmAction)
        harness.viewModel.closeReaderToHome()
        advanceUntilIdle()

        // 4. Restarting while an initial paginateJob is in flight must stay on page 0 (0%) once pagination completes
        val finishedInFlight = finishedTwoStep.copy(
            id = "book_fin_inflight",
            remoteBookId = "rw_fin_inflight",
            title = "Restart In-Flight",
            readingProgress = 1f,
        )
        harness.documentDao.upsert(finishedInFlight)
        advanceUntilIdle()

        harness.viewModel.openDocument(finishedInFlight)
        // Wait for loadDocumentJob to parse without running pagination yet, then kick off paginateReaderViewport
        while (harness.viewModel.uiState.value.parsedDocument == null) {
            testScheduler.runCurrent()
        }
        // Start pagination (anchoredProgress = 1f) and restart BEFORE the in-flight paginateJob settles
        harness.viewModel.paginateReaderViewport(480, 680, 1.5f, 1.5f, 84)
        harness.viewModel.toggleReaderOverlay()
        harness.viewModel.requestConfirmAction()
        assertEquals(ConfirmAction.READ_BOOK_AGAIN, harness.viewModel.uiState.value.confirmAction)
        harness.viewModel.confirmPendingAction()
        advanceUntilIdle()

        val stateInFlight = harness.viewModel.uiState.value
        assertEquals(AppRoute.Reader("book_fin_inflight"), stateInFlight.route)
        assertNotNull(stateInFlight.paginatedDocument)
        assertEquals(0, stateInFlight.currentReaderPage)
        assertEquals(0f, stateInFlight.anchoredProgress, 0.0001f)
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
    fun openDocument_reportsErrorWhenOfflineAndSucceedsOnRetry() = runTest(testDispatcher) {
        val booksBackend = FakeBooksBackend(
            failFetchIds = mutableSetOf("offline_book"),
            docById = mutableMapOf(
                "offline_book" to testNormalizedDocument(
                    remoteId = "offline_book",
                    tabSlot = TabSlot.BOOKS,
                    title = "Offline Book",
                    sourceUrl = "https://example.com/book.epub",
                ),
            ),
        )
        val assetDownloader = FakeAssetDownloader(
            binaryAssets = mutableMapOf("https://example.com/book.epub" to buildMinimalEpubBytes()),
        )
        val unstartedBook = ReaderDocumentEntity(
            id = "offline_book",
            kind = DocumentKinds.BOOK,
            location = DocumentLocations.LATER,
            title = "Offline Book",
            isDownloaded = false,
            readingProgress = 0f,
        )
        val harness = createHarness(
            booksBackend = booksBackend,
            assetDownloader = assetDownloader,
            initialDocs = listOf(unstartedBook),
        )
        advanceUntilIdle()

        harness.viewModel.openDocument(unstartedBook)
        advanceUntilIdle()

        assertNotNull(harness.viewModel.uiState.value.documentLoadError)
        assertNull(harness.viewModel.uiState.value.parsedDocument)

        // Allow fetch & retry
        booksBackend.failFetchIds.remove("offline_book")
        harness.viewModel.retryOpenActiveDocument()
        advanceUntilIdle()

        assertNull(harness.viewModel.uiState.value.documentLoadError)
        assertNotNull(harness.viewModel.uiState.value.parsedDocument)
        assertTrue(harness.viewModel.uiState.value.activeDoc?.isDownloaded == true)
    }

    @Test
    fun tocJumpAndScreenLockLifecycle_jumpsToExactChapterHighlightsActiveTocAndPreservesLockedSession() = runTest(testDispatcher) {
        val epubFile = File(tempDir, "multi_ch.epub")
        val chBody = (1..80).joinToString(" ") { "ParagraphWord$it" }
        ReaderTestFixtures.writeMinimalEpub(
            dest = epubFile,
            title = "Systems Book",
            chapters = listOf(
                "Chapter 1" to "<html><body><h1>Chapter 1</h1><p>$chBody</p></body></html>",
                "Chapter 2" to "<html><body><h1>Chapter 2</h1><p>$chBody</p></body></html>",
                "Chapter 3" to "<html><body><h1>Chapter 3</h1><p>$chBody</p></body></html>",
            ),
            includeNav = true,
        )

        var clockMs = 1_750_000_000_000L
        val sessionTracker = ReadingSessionTracker(nowMs = { clockMs })
        val book = ReaderDocumentEntity(
            id = "book_multi",
            kind = DocumentKinds.BOOK,
            location = DocumentLocations.LATER,
            remoteBookId = "rw_multi",
            title = "Systems Book",
            localContentPath = epubFile.absolutePath,
            isDownloaded = true,
            readingProgress = 0f,
        )
        val harness = createHarness(
            initialDocs = listOf(book),
            sessionTracker = sessionTracker,
            networkOnline = false,
            nowMs = { clockMs },
        )
        advanceUntilIdle()

        harness.viewModel.openDocument(book)
        advanceUntilIdle()
        harness.viewModel.paginateReaderViewport(480, 640, 1.5f, 1.5f, 84)
        advanceUntilIdle()

        // Immersive reader stays invariant across overlay toggles (#14), while status bar reveals with overlay
        assertTrue(harness.viewModel.uiState.value.isImmersiveReader)
        assertFalse(harness.viewModel.uiState.value.isStatusBarVisible)
        harness.viewModel.toggleReaderOverlay()
        assertTrue(harness.viewModel.uiState.value.isImmersiveReader)
        assertTrue(harness.viewModel.uiState.value.isStatusBarVisible)
        harness.viewModel.toggleReaderOverlay()
        assertTrue(harness.viewModel.uiState.value.isImmersiveReader)
        assertFalse(harness.viewModel.uiState.value.isStatusBarVisible)

        val parsed = harness.viewModel.uiState.value.parsedDocument!!
        assertEquals(3, parsed.toc.size)

        // Jump to Chapter 2 and Chapter 3 (#1): must land on page > 0 and resolve exact active TOC index!
        harness.viewModel.openToc()
        assertEquals(AppRoute.Toc("book_multi"), harness.viewModel.uiState.value.route)
        assertTrue(harness.viewModel.uiState.value.isStatusBarVisible)
        harness.viewModel.jumpToTocEntry(parsed.toc[1])
        assertFalse(harness.viewModel.uiState.value.isStatusBarVisible)
        val ch2PageIdx = harness.viewModel.uiState.value.currentReaderPage
        assertTrue("Expected Chapter 2 to land past page 0, got $ch2PageIdx", ch2PageIdx > 0)
        val ch2PageObj = harness.viewModel.uiState.value.paginatedDocument!!.pages[ch2PageIdx]
        val ch2Probe = (ch2PageObj.endCharOffset - 1).coerceAtLeast(ch2PageObj.startCharOffset)
        assertEquals(1, resolveActiveTocIndex(parsed.toc, parsed, ch2Probe))

        harness.viewModel.openToc()
        harness.viewModel.jumpToTocEntry(parsed.toc[2])
        val ch3PageIdx = harness.viewModel.uiState.value.currentReaderPage
        assertTrue("Expected Chapter 3 to land past Chapter 2, got $ch3PageIdx vs $ch2PageIdx", ch3PageIdx > ch2PageIdx)
        val ch3PageObj = harness.viewModel.uiState.value.paginatedDocument!!.pages[ch3PageIdx]
        val ch3Probe = (ch3PageObj.endCharOffset - 1).coerceAtLeast(ch3PageObj.startCharOffset)
        assertEquals(2, resolveActiveTocIndex(parsed.toc, parsed, ch3Probe))

        // Rapid page turns debounce DB writes by 400ms (#17)
        val dbProgressBeforeTurn = harness.documentDao.getById("book_multi")!!.readingProgress
        harness.viewModel.nextReaderPage()
        advanceTimeBy(200L)
        assertEquals(dbProgressBeforeTurn, harness.documentDao.getById("book_multi")!!.readingProgress, 0.0001f)
        advanceTimeBy(250L)
        advanceUntilIdle()
        assertTrue(harness.documentDao.getById("book_multi")!!.readingProgress > dbProgressBeforeTurn)

        // Screen-lock ON_STOP after 40s + 2m lock + unlock + 30s read -> single 70s session (#2)!
        clockMs += 40_000L
        harness.viewModel.onScreenInteractiveChanged(false)
        harness.viewModel.onBackgroundStop()
        advanceUntilIdle()
        assertTrue(
            "40s paused read must not be prematurely discarded on screen lock",
            harness.outboxDao.getAllOrdered().none { it.mutationType == MutationTypes.CREATE_BOOK_SESSION },
        )

        // Locked for 2 minutes (<10m split threshold), then unlocked
        clockMs += 120_000L
        harness.viewModel.onScreenInteractiveChanged(true)
        harness.viewModel.onForegroundStart()
        advanceUntilIdle()

        // Open TOC, lock/unlock briefly on Toc route, return to Reader, read 30s, close
        harness.viewModel.openToc()
        harness.viewModel.onScreenInteractiveChanged(false)
        harness.viewModel.onBackgroundStop()
        advanceUntilIdle()
        clockMs += 10_000L
        harness.viewModel.onScreenInteractiveChanged(true)
        harness.viewModel.onForegroundStart()
        harness.viewModel.navigateBack()
        assertEquals(AppRoute.Reader("book_multi"), harness.viewModel.uiState.value.route)

        clockMs += 30_000L
        harness.viewModel.closeReaderToHome()
        advanceUntilIdle()

        val sessions = harness.outboxDao.getAllOrdered().filter { it.mutationType == MutationTypes.CREATE_BOOK_SESSION }
        assertEquals("Expected single continuous 70s session across screen lock", 1, sessions.size)
        assertTrue(sessions[0].payloadJson.contains("\"durationSeconds\":70"))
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
        assertTrue(harness.viewModel.uiState.value.isStatusBarVisible)
        harness.viewModel.navigateBack() // Dismiss Overlay
        assertFalse(harness.viewModel.uiState.value.showOverlay)
        assertFalse(harness.viewModel.uiState.value.isStatusBarVisible)
        harness.viewModel.navigateBack() // Close Reader -> Home
        advanceUntilIdle()
        assertEquals(AppRoute.Home, harness.viewModel.uiState.value.route)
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
    fun adaptiveReadingSpeed_updatesAcrossArticleAndBookPageTurnsIgnoresTocJumpsAndPersistsAcrossSignOut() = runTest(testDispatcher) {
        var clockMs = 1_800_000_000_000L
        val bodyChunkA = List(40) { "AlphaSentence$it with enough words for realistic pace measurement." }.joinToString(" ")
        val bodyChunkB = List(40) { "BetaSentence$it continuing on page two for measurement." }.joinToString(" ")
        val laterBackend = FakeLaterBackend(
            docById = mutableMapOf(
                "art_pace" to testNormalizedDocument(
                    remoteId = "art_pace",
                    tabSlot = TabSlot.LATER,
                    location = NormalizedArticleLocation.LATER,
                    title = "Pace Article",
                    author = "Ada",
                    htmlContent = "<p>$bodyChunkA</p><p>$bodyChunkB</p>",
                ),
            ),
        )
        val article = ReaderDocumentEntity(
            id = "art_pace",
            kind = DocumentKinds.ARTICLE,
            location = DocumentLocations.LATER,
            title = "Pace Article",
            isDownloaded = false,
        )

        val epubFile = File(tempDir, "pace_book.epub")
        val ch1Body = List(35) { "ChapterOneToken$it for book pace tracking." }.joinToString(" ")
        val ch2Body = List(35) { "ChapterTwoToken$it for sequential page turn tracking." }.joinToString(" ")
        ReaderTestFixtures.writeMinimalEpub(
            dest = epubFile,
            title = "Pace Book",
            chapters = listOf(
                "Chapter 1" to "<html><body><h1>Chapter 1</h1><p>$ch1Body</p></body></html>",
                "Chapter 2" to "<html><body><h1>Chapter 2</h1><p>$ch2Body</p></body></html>",
            ),
            includeNav = true,
        )
        val book = ReaderDocumentEntity(
            id = "book_pace",
            kind = DocumentKinds.BOOK,
            location = DocumentLocations.LATER,
            remoteBookId = "rw_pace",
            title = "Pace Book",
            localContentPath = epubFile.absolutePath,
            isDownloaded = true,
        )

        val harness = createHarness(
            laterBackend = laterBackend,
            initialDocs = listOf(article, book),
            sessionTracker = ReadingSessionTracker(nowMs = { clockMs }),
            nowMs = { clockMs },
        )
        advanceUntilIdle()

        assertEquals(ReadingPaceTracker.DEFAULT_CHARS_PER_MINUTE, harness.viewModel.uiState.value.readingCharsPerMinute, 0.01f)

        // 1. Open and paginate article -> charCount populated in DB, page 0 displayed
        harness.viewModel.openDocument(article)
        advanceUntilIdle()
        harness.viewModel.paginateReaderViewport(420, 620, 1.5f, 1.5f, 64)
        advanceUntilIdle()

        val dbArticle = harness.documentDao.getById("art_pace")!!
        val artPaginated = harness.viewModel.uiState.value.paginatedDocument!!
        assertTrue(artPaginated.pageCount >= 2)
        assertEquals(artPaginated.totalChars, dbArticle.charCount)

        // Read page 0 slowly (45s) then turn to page 1 -> LATER (and FEED consumer) CPM decreases below 1280; BOOKS unchanged
        clockMs += 45_000L
        harness.viewModel.nextReaderPage()
        advanceUntilIdle()
        val cpmAfterArticle = harness.viewModel.uiState.value.readingCharsPerMinute
        assertTrue("Expected slower CPM (< 1280) after 45s page read, got $cpmAfterArticle", cpmAfterArticle < ReadingPaceTracker.DEFAULT_CHARS_PER_MINUTE)
        assertEquals(cpmAfterArticle, harness.preferences.readingCharsPerMinute(HomeTabKey.LATER), 0.01f)
        assertEquals(cpmAfterArticle, harness.preferences.readingCharsPerMinute(HomeTabKey.FEED), 0.01f)
        assertEquals(ReadingPaceTracker.DEFAULT_CHARS_PER_MINUTE, harness.preferences.readingCharsPerMinute(HomeTabKey.BOOKS), 0.01f)

        harness.viewModel.closeReaderToHome()
        advanceUntilIdle()

        // 2. Open and paginate book -> charCount populated in DB, active CPM comes from BOOKS bucket
        harness.viewModel.openDocument(book)
        advanceUntilIdle()
        harness.viewModel.paginateReaderViewport(420, 620, 1.5f, 1.5f, 64)
        advanceUntilIdle()
        assertEquals(ReadingPaceTracker.DEFAULT_CHARS_PER_MINUTE, harness.viewModel.uiState.value.readingCharsPerMinute, 0.01f)

        val bookPaginated = harness.viewModel.uiState.value.paginatedDocument!!
        val bookParsed = harness.viewModel.uiState.value.parsedDocument!!
        assertTrue(bookPaginated.pageCount >= 3)
        assertEquals(bookPaginated.totalChars, harness.documentDao.getById("book_pace")!!.charCount)

        // Open TOC after 20s and jump to Chapter 2 -> TOC jump must NOT update BOOKS CPM even if it lands on next page!
        clockMs += 20_000L
        harness.viewModel.openToc()
        harness.viewModel.jumpToTocEntry(bookParsed.toc[1])
        advanceUntilIdle()
        assertEquals(ReadingPaceTracker.DEFAULT_CHARS_PER_MINUTE, harness.viewModel.uiState.value.readingCharsPerMinute, 0.01f)

        // Sequential forward turn from Chapter 2 start after fast 12s read -> BOOKS CPM increases, LATER unchanged
        val ch2Start = harness.viewModel.uiState.value.currentReaderPage
        if (ch2Start < bookPaginated.pageCount - 1) {
            clockMs += 12_000L
            harness.viewModel.nextReaderPage()
            advanceUntilIdle()
            val cpmAfterBookTurn = harness.viewModel.uiState.value.readingCharsPerMinute
            assertTrue(
                "Expected BOOKS CPM to increase after fast 12s book page turn ($cpmAfterBookTurn vs ${ReadingPaceTracker.DEFAULT_CHARS_PER_MINUTE})",
                cpmAfterBookTurn > ReadingPaceTracker.DEFAULT_CHARS_PER_MINUTE,
            )
            assertEquals(cpmAfterArticle, harness.preferences.readingCharsPerMinute(HomeTabKey.LATER), 0.01f)
        }

        // 3. signOutAccount preserves learned Later (shared with Feed) & Books readingCharsPerMinute values
        val learnedBooksCpm = harness.preferences.readingCharsPerMinute(HomeTabKey.BOOKS)
        harness.viewModel.signOutAccount(InMemoryAccountStore.LEGACY_ACCOUNT_ID)
        advanceUntilIdle()
        assertEquals(cpmAfterArticle, harness.viewModel.uiState.value.readingCharsPerMinuteFor(HomeTabKey.LATER), 0.01f)
        assertEquals(cpmAfterArticle, harness.viewModel.uiState.value.readingCharsPerMinuteFor(HomeTabKey.FEED), 0.01f)
        assertEquals(learnedBooksCpm, harness.viewModel.uiState.value.readingCharsPerMinuteFor(HomeTabKey.BOOKS), 0.01f)
        assertEquals(cpmAfterArticle, harness.preferences.readingCharsPerMinute(HomeTabKey.LATER), 0.01f)
        assertEquals(cpmAfterArticle, harness.preferences.readingCharsPerMinute(HomeTabKey.FEED), 0.01f)
        assertEquals(learnedBooksCpm, harness.preferences.readingCharsPerMinute(HomeTabKey.BOOKS), 0.01f)
    }

    @Test
    fun readingCharsPerMinute_feedUsesLaterPaceExcludesFeedReadsAndKeepsBooksSeparate() = runTest(testDispatcher) {
        val bodyHtml = (1..36).joinToString("") { idx ->
            "<p>Independent pace paragraph $idx alpha beta gamma delta epsilon zeta eta theta iota kappa.</p>"
        }
        val feedFile = File(tempDir, "feed_indep.html").apply { writeText("<html><body>$bodyHtml</body></html>") }
        val laterFile = File(tempDir, "later_indep.html").apply { writeText("<html><body>$bodyHtml</body></html>") }
        val archiveFile = File(tempDir, "archive_indep.html").apply { writeText("<html><body>$bodyHtml</body></html>") }
        val epubFile = File(tempDir, "book_indep.epub")
        val chBody = (1..36).joinToString(" ") { idx -> "BookPaceToken$idx alpha beta gamma delta epsilon." }
        ReaderTestFixtures.writeMinimalEpub(
            dest = epubFile,
            title = "Independent Pace Book",
            chapters = listOf("Chapter 1" to "<html><body><h1>Chapter 1</h1><p>$chBody</p></body></html>"),
            includeNav = false,
        )

        val feedDoc = ReaderDocumentEntity(
            id = "feed_indep",
            kind = DocumentKinds.ARTICLE,
            location = DocumentLocations.FEED,
            title = "Feed Pace Doc",
            sourceName = "FeedBlog",
            charCount = 6_400,
            isDownloaded = true,
            localContentPath = feedFile.absolutePath,
        )
        val laterDoc = ReaderDocumentEntity(
            id = "later_indep",
            kind = DocumentKinds.ARTICLE,
            location = DocumentLocations.LATER,
            title = "Later Pace Doc",
            sourceName = "LaterBlog",
            charCount = 6_400,
            isDownloaded = true,
            localContentPath = laterFile.absolutePath,
        )
        val archiveDoc = ReaderDocumentEntity(
            id = "archive_indep",
            kind = DocumentKinds.ARTICLE,
            location = DocumentLocations.ARCHIVE,
            title = "Archive Pace Doc",
            sourceName = "ArchiveBlog",
            charCount = 6_400,
            isDownloaded = true,
            localContentPath = archiveFile.absolutePath,
        )
        val bookDoc = ReaderDocumentEntity(
            id = "book_indep",
            kind = DocumentKinds.BOOK,
            location = DocumentLocations.LATER,
            title = "Book Pace Doc",
            remoteBookId = "rw_book_indep",
            isDownloaded = true,
            localContentPath = epubFile.absolutePath,
        )

        var clockMs = DEFAULT_TEST_NOW_MS
        val prefs = InMemoryAppPreferences()
        val harness = createHarness(
            initialDocs = listOf(feedDoc, laterDoc, archiveDoc, bookDoc),
            sessionTracker = ReadingSessionTracker(nowMs = { clockMs }),
            nowMs = { clockMs },
            preferences = prefs,
        )
        advanceUntilIdle()

        // 1. Reading Feed article (paginated or continuous scroll) must NOT update FEED, LATER, or BOOKS CPM
        harness.viewModel.openDocument(feedDoc)
        advanceUntilIdle()
        harness.viewModel.paginateReaderViewport(420, 620, 1.5f, 1.5f, 64)
        advanceUntilIdle()
        assertTrue((harness.viewModel.uiState.value.paginatedDocument?.pageCount ?: 0) >= 3)
        clockMs += 10_000L
        harness.viewModel.nextReaderPage()
        advanceUntilIdle()
        assertEquals(ReadingPaceTracker.DEFAULT_CHARS_PER_MINUTE, prefs.readingCharsPerMinute(HomeTabKey.FEED), 0.01f)
        assertEquals(ReadingPaceTracker.DEFAULT_CHARS_PER_MINUTE, prefs.readingCharsPerMinute(HomeTabKey.LATER), 0.01f)
        assertEquals(ReadingPaceTracker.DEFAULT_CHARS_PER_MINUTE, prefs.readingCharsPerMinute(HomeTabKey.BOOKS), 0.01f)

        harness.viewModel.setNonEInkMode(true)
        advanceUntilIdle()
        clockMs += 15_000L
        harness.viewModel.onScrollReaderPageVisible(2)
        advanceUntilIdle()
        assertEquals(ReadingPaceTracker.DEFAULT_CHARS_PER_MINUTE, prefs.readingCharsPerMinute(HomeTabKey.FEED), 0.01f)
        assertEquals(ReadingPaceTracker.DEFAULT_CHARS_PER_MINUTE, prefs.readingCharsPerMinute(HomeTabKey.LATER), 0.01f)
        assertEquals(ReadingPaceTracker.DEFAULT_CHARS_PER_MINUTE, prefs.readingCharsPerMinute(HomeTabKey.BOOKS), 0.01f)
        harness.viewModel.setNonEInkMode(false)
        advanceUntilIdle()

        // 2. Reading Later article updates LATER and propagates to FEED; BOOKS remains unchanged
        harness.viewModel.openDocument(laterDoc)
        advanceUntilIdle()
        assertEquals(ReadingPaceTracker.DEFAULT_CHARS_PER_MINUTE, harness.viewModel.uiState.value.readingCharsPerMinute, 0.01f)
        harness.viewModel.paginateReaderViewport(420, 620, 1.5f, 1.5f, 64)
        advanceUntilIdle()
        clockMs += 50_000L
        harness.viewModel.nextReaderPage()
        advanceUntilIdle()
        val laterCpm = prefs.readingCharsPerMinute(HomeTabKey.LATER)
        assertTrue("Expected LATER CPM < default after slow read", laterCpm < ReadingPaceTracker.DEFAULT_CHARS_PER_MINUTE)
        assertEquals(laterCpm, prefs.readingCharsPerMinute(HomeTabKey.FEED), 0.01f)
        assertEquals(ReadingPaceTracker.DEFAULT_CHARS_PER_MINUTE, prefs.readingCharsPerMinute(HomeTabKey.BOOKS), 0.01f)

        // 3. Reading Feed article again after LATER has a learned pace leaves LATER, FEED, and BOOKS unchanged
        harness.viewModel.openDocument(feedDoc)
        advanceUntilIdle()
        assertEquals(laterCpm, harness.viewModel.uiState.value.readingCharsPerMinute, 0.01f)
        harness.viewModel.paginateReaderViewport(420, 620, 1.5f, 1.5f, 64)
        advanceUntilIdle()
        clockMs += 10_000L
        harness.viewModel.nextReaderPage()
        advanceUntilIdle()
        assertEquals(laterCpm, prefs.readingCharsPerMinute(HomeTabKey.LATER), 0.01f)
        assertEquals(laterCpm, prefs.readingCharsPerMinute(HomeTabKey.FEED), 0.01f)
        assertEquals(ReadingPaceTracker.DEFAULT_CHARS_PER_MINUTE, prefs.readingCharsPerMinute(HomeTabKey.BOOKS), 0.01f)

        // 4. Reading Book updates ONLY BOOKS CPM
        harness.viewModel.openDocument(bookDoc)
        advanceUntilIdle()
        assertEquals(ReadingPaceTracker.DEFAULT_CHARS_PER_MINUTE, harness.viewModel.uiState.value.readingCharsPerMinute, 0.01f)
        harness.viewModel.paginateReaderViewport(420, 620, 1.5f, 1.5f, 64)
        advanceUntilIdle()
        clockMs += 8_000L
        harness.viewModel.nextReaderPage()
        advanceUntilIdle()
        val booksCpm = prefs.readingCharsPerMinute(HomeTabKey.BOOKS)
        assertTrue("Expected BOOKS CPM > default after fast read", booksCpm > ReadingPaceTracker.DEFAULT_CHARS_PER_MINUTE)
        assertEquals(laterCpm, prefs.readingCharsPerMinute(HomeTabKey.LATER), 0.01f)
        assertEquals(laterCpm, prefs.readingCharsPerMinute(HomeTabKey.FEED), 0.01f)

        // 5. Verify Feed consumes Later's pace (ignores any FEED write), Books stays separate, and UI/headers match
        prefs.setReadingCharsPerMinute(HomeTabKey.LATER, 640f)
        prefs.setReadingCharsPerMinute(HomeTabKey.BOOKS, 1_600f)
        prefs.setReadingCharsPerMinute(HomeTabKey.FEED, 3_200f)
        advanceUntilIdle()
        assertEquals(640f, prefs.readingCharsPerMinute(HomeTabKey.FEED), 0.01f)

        harness.viewModel.openDocument(feedDoc)
        advanceUntilIdle()
        assertEquals(640f, harness.viewModel.uiState.value.readingCharsPerMinute, 0.01f)
        val dbFeedDoc = harness.documentDao.getById(feedDoc.id)!!
        val feedMeta = (harness.viewModel.uiState.value.parsedDocument!!.blocks[1] as com.epod.reader.engine.DocBlock.ArticleMeta).text.plainText
        val expectedFeedMeta = com.epod.reader.ui.components.EInkFormatters.formatReaderArticleHeaderMeta(
            doc = dbFeedDoc,
            charsPerMinute = 640f,
            nowEpochMs = clockMs,
        )
        val ignoredFeedWriteMeta = com.epod.reader.ui.components.EInkFormatters.formatReaderArticleHeaderMeta(
            doc = dbFeedDoc,
            charsPerMinute = 3_200f,
            nowEpochMs = clockMs,
        )
        assertEquals(expectedFeedMeta, feedMeta)
        assertTrue(
            "Expected Feed header estimate ($feedMeta) to use LATER CPM (640f) rather than ignored FEED write ($ignoredFeedWriteMeta)",
            feedMeta != ignoredFeedWriteMeta,
        )

        harness.viewModel.openDocument(laterDoc)
        advanceUntilIdle()
        assertEquals(640f, harness.viewModel.uiState.value.readingCharsPerMinute, 0.01f)
        val laterMeta = (harness.viewModel.uiState.value.parsedDocument!!.blocks[1] as com.epod.reader.engine.DocBlock.ArticleMeta).text.plainText
        val expectedLaterMeta = com.epod.reader.ui.components.EInkFormatters.formatReaderArticleHeaderMeta(
            doc = harness.documentDao.getById(laterDoc.id)!!,
            charsPerMinute = 640f,
            nowEpochMs = clockMs,
        )
        assertEquals(expectedLaterMeta, laterMeta)
        assertEquals(feedMeta.substringAfterLast(" · "), laterMeta.substringAfterLast(" · "))

        // Archive articles also use LATER pace
        harness.viewModel.openDocument(archiveDoc)
        advanceUntilIdle()
        assertEquals(640f, harness.viewModel.uiState.value.readingCharsPerMinute, 0.01f)
        val archiveMeta = (harness.viewModel.uiState.value.parsedDocument!!.blocks[1] as com.epod.reader.engine.DocBlock.ArticleMeta).text.plainText
        val expectedArchiveMeta = com.epod.reader.ui.components.EInkFormatters.formatReaderArticleHeaderMeta(
            doc = harness.documentDao.getById(archiveDoc.id)!!,
            charsPerMinute = 640f,
            nowEpochMs = clockMs,
        )
        assertEquals(expectedArchiveMeta, archiveMeta)
        assertTrue("Expected Archive header estimate to use LATER CPM (10 min), got: $archiveMeta", archiveMeta.endsWith("· 10 min"))

        harness.viewModel.openDocument(bookDoc)
        advanceUntilIdle()
        assertEquals(1_600f, harness.viewModel.uiState.value.readingCharsPerMinute, 0.01f)

        // Returning home resolves uiState.readingCharsPerMinute for Feed & Later from LATER pace, Books from BOOKS
        harness.viewModel.closeReaderToHome()
        harness.viewModel.selectHomeTab(HomeTab.FEED)
        advanceUntilIdle()
        assertEquals(640f, harness.viewModel.uiState.value.readingCharsPerMinute, 0.01f)
        harness.viewModel.selectHomeTab(HomeTab.LATER)
        advanceUntilIdle()
        assertEquals(640f, harness.viewModel.uiState.value.readingCharsPerMinute, 0.01f)
        harness.viewModel.selectHomeTab(HomeTab.BOOKS)
        advanceUntilIdle()
        assertEquals(1_600f, harness.viewModel.uiState.value.readingCharsPerMinute, 0.01f)

        // 6. Mid-read Save to Later must NOT credit Feed page dwell, then starts tracking from next Later page
        harness.viewModel.openDocument(feedDoc)
        advanceUntilIdle()
        harness.viewModel.paginateReaderViewport(420, 620, 1.5f, 1.5f, 64)
        advanceUntilIdle()
        assertEquals(0, harness.viewModel.uiState.value.currentReaderPage)

        clockMs += 45_000L
        harness.viewModel.saveActiveFeedArticleToLater()
        advanceUntilIdle()
        assertEquals(DocumentLocations.LATER, harness.viewModel.uiState.value.activeDoc?.location)

        harness.viewModel.nextReaderPage()
        advanceUntilIdle()
        assertEquals(1, harness.viewModel.uiState.value.currentReaderPage)
        assertEquals(640f, prefs.readingCharsPerMinute(HomeTabKey.LATER), 0.01f)
        assertEquals(640f, prefs.readingCharsPerMinute(HomeTabKey.FEED), 0.01f)

        clockMs += 20_000L
        harness.viewModel.nextReaderPage()
        advanceUntilIdle()
        assertEquals(2, harness.viewModel.uiState.value.currentReaderPage)
        val updatedLaterCpm = prefs.readingCharsPerMinute(HomeTabKey.LATER)
        assertTrue("Expected Later page turn after save-to-Later to update LATER CPM from 640f, got $updatedLaterCpm", updatedLaterCpm > 640f)
        assertEquals(updatedLaterCpm, prefs.readingCharsPerMinute(HomeTabKey.FEED), 0.01f)
        assertEquals(1_600f, prefs.readingCharsPerMinute(HomeTabKey.BOOKS), 0.01f)
    }

    @Test
    fun settingsVerticalRhythm_capsSpacingOnLargeScreensAndFits480x800SingleScreen() {
        for (showPostToFeed in listOf(true, false)) {
            val expectedHeightDp = if (showPostToFeed) 310f else 274f
            val expectedGapCount = if (showPostToFeed) 10 else 9
            val actualHeightDp = computeReaderSettingsEstimatedContentHeightDp(showPostToFeed)
            val actualGapCount = computeReaderSettingsGapCount(showPostToFeed)
            assertEquals(expectedHeightDp, actualHeightDp, 0.001f)
            assertEquals(expectedGapCount, actualGapCount)

            val tallPhone = computeSettingsVerticalRhythm(
                availableHeightDp = 820f,
                estimatedContentHeightDp = actualHeightDp,
                gapCount = actualGapCount,
            )
            assertEquals(SETTINGS_MAX_SECTION_SPACING_DP, tallPhone.sectionSpacingDp, 0.001f)
            assertEquals(12f, tallPhone.verticalPaddingDp, 0.001f)

            val kompaktGestureNav = computeSettingsVerticalRhythm(
                availableHeightDp = 461f,
                estimatedContentHeightDp = actualHeightDp,
                gapCount = actualGapCount,
            )
            assertEquals(12f, kompaktGestureNav.verticalPaddingDp, 0.001f)
            val gestureTotalDp = kompaktGestureNav.verticalPaddingDp * 2f +
                kompaktGestureNav.sectionSpacingDp * actualGapCount.toFloat() +
                actualHeightDp
            assertTrue("Expected gesture nav total ($gestureTotalDp) <= 461f (showPostToFeed=$showPostToFeed)", gestureTotalDp <= 461.01f)

            val nonEInkHeightDp = actualHeightDp + 32f
            val nonEInkGapCount = actualGapCount + 1
            val kompaktNonEInkGestureNav = computeSettingsVerticalRhythm(
                availableHeightDp = 461f,
                estimatedContentHeightDp = nonEInkHeightDp,
                gapCount = nonEInkGapCount,
            )
            val nonEInkGestureTotalDp = kompaktNonEInkGestureNav.verticalPaddingDp * 2f +
                kompaktNonEInkGestureNav.sectionSpacingDp * nonEInkGapCount.toFloat() +
                nonEInkHeightDp
            assertTrue(
                "Expected Non E-Ink 1-theme gesture nav total ($nonEInkGestureTotalDp) <= 461f (showPostToFeed=$showPostToFeed)",
                nonEInkGestureTotalDp <= 461.01f,
            )

            val kompakt3ButtonNav = computeSettingsVerticalRhythm(
                availableHeightDp = 413f,
                estimatedContentHeightDp = actualHeightDp,
                gapCount = actualGapCount,
            )
            assertEquals(8f, kompakt3ButtonNav.verticalPaddingDp, 0.001f)
            assertTrue(
                "Expected spacing (${kompakt3ButtonNav.sectionSpacingDp}) in 8..16 for 413f (showPostToFeed=$showPostToFeed)",
                kompakt3ButtonNav.sectionSpacingDp in SETTINGS_MIN_SECTION_SPACING_DP..SETTINGS_MAX_SECTION_SPACING_DP,
            )
            val total413Dp = kompakt3ButtonNav.verticalPaddingDp * 2f +
                kompakt3ButtonNav.sectionSpacingDp * actualGapCount.toFloat() +
                actualHeightDp
            assertTrue("Expected total ($total413Dp) <= 413f (showPostToFeed=$showPostToFeed)", total413Dp <= 413.01f)

            val largeFont = computeSettingsVerticalRhythm(
                availableHeightDp = 413f,
                fontScale = 1.6f,
                estimatedContentHeightDp = actualHeightDp,
                gapCount = actualGapCount,
            )
            assertEquals(SETTINGS_MIN_SECTION_SPACING_DP, largeFont.sectionSpacingDp, 0.001f)
        }
    }

    @Test
    fun darkAppIconSetting_defaultsWhiteTogglesAndSurvivesSignOut() = runTest(testDispatcher) {
        val harness = createHarness()
        advanceUntilIdle()

        assertFalse(harness.viewModel.uiState.value.darkAppIcon)

        harness.viewModel.setDarkAppIcon(true)
        advanceUntilIdle()
        assertTrue(harness.viewModel.uiState.value.darkAppIcon)
        assertTrue(harness.preferences.darkAppIconFlow.value)

        harness.viewModel.signOutAccount(InMemoryAccountStore.LEGACY_ACCOUNT_ID)
        advanceUntilIdle()
        assertTrue(harness.viewModel.uiState.value.darkAppIcon)
        assertTrue(harness.preferences.darkAppIconFlow.value)

        harness.viewModel.setDarkAppIcon(false)
        advanceUntilIdle()
        assertFalse(harness.viewModel.uiState.value.darkAppIcon)
        assertFalse(harness.preferences.darkAppIconFlow.value)
        assertEquals(com.epod.eink.system.LauncherIconStyle.WHITE, harness.viewModel.uiState.value.launcherIconStyle)

        harness.viewModel.setLauncherIconStyle(com.epod.eink.system.LauncherIconStyle.BLUE)
        advanceUntilIdle()
        assertEquals(com.epod.eink.system.LauncherIconStyle.BLUE, harness.viewModel.uiState.value.launcherIconStyle)
        assertEquals(com.epod.eink.system.LauncherIconStyle.BLUE, harness.preferences.launcherIconStyleFlow.value)
        assertFalse(harness.viewModel.uiState.value.darkAppIcon)

        harness.viewModel.disconnectTab(TabSlot.FEED)
        advanceUntilIdle()
        assertEquals(com.epod.eink.system.LauncherIconStyle.BLUE, harness.viewModel.uiState.value.launcherIconStyle)
    }

    @Test
    fun nighttimeScreenLockStandby_autoFlushesSessionWithoutReopen() = runTest(testDispatcher) {
        val epubFile = File(tempDir, "night_standby.epub")
        val longBody = (1..240).joinToString(" ") { "NightParagraphWord$it" }
        ReaderTestFixtures.writeMinimalEpub(
            dest = epubFile,
            title = "Night Book",
            chapters = listOf("Chapter 1" to "<html><body><h1>Chapter 1</h1><p>$longBody</p></body></html>"),
            includeNav = false,
        )

        val baseEpochMs = 1_763_530_000_000L
        val clock: () -> Long = { baseEpochMs + testScheduler.currentTime }
        val prefs = InMemoryAppPreferences(postSessionsToFeed = true)
        val booksBackend = FakeBooksBackend()
        val tracker = ReadingSessionTracker(
            nowMs = clock,
            checkpointStore = SessionCheckpointStore.fromPreferences(prefs),
        )
        val book = ReaderDocumentEntity(
            id = "book_night",
            kind = DocumentKinds.BOOK,
            location = DocumentLocations.LATER,
            remoteBookId = "5518534",
            title = "Night Book",
            pageCount = 0, // Ebook without physical page count: E-Ink paginated pageCount must NOT leak into session
            localContentPath = epubFile.absolutePath,
            isDownloaded = true,
            readingProgress = 0f,
        )
        val harness = createHarness(
            booksBackend = booksBackend,
            initialDocs = listOf(book),
            sessionTracker = tracker,
            preferences = prefs,
            nowMs = clock,
        )
        advanceUntilIdle()

        harness.viewModel.openDocument(book)
        advanceUntilIdle()
        harness.viewModel.paginateReaderViewport(480, 680, 1.5f, 1.5f, 84)
        advanceUntilIdle()
        assertTrue((harness.viewModel.uiState.value.paginatedDocument?.pageCount ?: 0) >= 3)

        repeat(2) {
            advanceTimeBy(120_000L) // +2m
            harness.viewModel.nextReaderPage()
        }
        advanceTimeBy(120_000L) // +2m (total 6m = 360s active)
        harness.viewModel.onScreenInteractiveChanged(false)
        harness.viewModel.onBackgroundStop()

        // Before 10m split threshold (at 5 minutes locked), session is still paused, not prematurely flushed
        advanceTimeBy(5 * 60_000L)
        assertTrue("Session must remain paused at 5m lock", booksBackend.recordedSessions.isEmpty())
        assertTrue(tracker.hasPausedSession)

        // Advance past 10m + 2s while still locked -> standby timer automatically finalizes & flushes!
        advanceTimeBy(5 * 60_000L + 2_000L)
        advanceUntilIdle()
        assertEquals(1, booksBackend.recordedSessions.size)
        assertEquals("5518534", booksBackend.recordedSessions[0].remoteBookId)
        assertEquals(360, booksBackend.recordedSessions[0].durationSeconds)
        assertTrue(booksBackend.recordedSessions[0].postToFeed)
        assertFalse(tracker.hasPausedSession)
    }

    @Test
    fun nighttimeProcessKillRecovery_recoversAndFlushesPersistedSessionOnColdBoot() = runTest(testDispatcher) {
        val baseEpochMs = 1_763_540_000_000L
        var clockMs = baseEpochMs
        val prefs = InMemoryAppPreferences(postSessionsToFeed = true)
        val booksBackend = FakeBooksBackend()
        val book = ReaderDocumentEntity(
            id = "book_kill_recover",
            kind = DocumentKinds.BOOK,
            location = DocumentLocations.LATER,
            remoteBookId = "5518534",
            title = "Update Recovery Book",
            readingProgress = 0.25f,
        )

        // Process 1: user reads 10 minutes (600s), locks screen, then OS / Obtainium kills process before 10m timer
        val trackerProcess1 = ReadingSessionTracker(
            nowMs = { clockMs },
            checkpointStore = SessionCheckpointStore.fromPreferences(prefs),
        )
        trackerProcess1.onBookOpened(
            docId = book.id,
            remoteBookId = book.remoteBookId,
            initialProgress = 0.25f,
            pageCount = null,
            isScreenInteractive = true,
        )
        clockMs += 300_000L
        clockMs = baseEpochMs
        trackerProcess1.clearAndDiscard()
        trackerProcess1.onBookOpened(
            docId = book.id,
            remoteBookId = book.remoteBookId,
            initialProgress = 0.25f,
            pageCount = null,
            isScreenInteractive = true,
        )
        repeat(5) { step ->
            clockMs += 120_000L
            trackerProcess1.onPageTurn(0.25f + (step + 1) * 0.02f)
        }
        trackerProcess1.onScreenInteractive(false)
        assertNotNull(prefs.persistedBookSessionJson)

        // Process dies while locked (say 2 minutes after screen lock during Obtainium update)
        clockMs += 120_000L

        // Process 2 cold boots onto HomeScreen
        val trackerProcess2 = ReadingSessionTracker(
            nowMs = { clockMs },
            checkpointStore = SessionCheckpointStore.fromPreferences(prefs),
        )
        val harness2 = createHarness(
            booksBackend = booksBackend,
            initialDocs = listOf(book),
            sessionTracker = trackerProcess2,
            preferences = prefs,
            nowMs = { clockMs },
        )
        assertEquals(AppRoute.Home, harness2.viewModel.uiState.value.route)
        // Simulate MainActivity ON_START calling onScreenInteractiveChanged(true) + onForegroundStart()
        harness2.viewModel.onScreenInteractiveChanged(true)
        harness2.viewModel.onForegroundStart()
        advanceUntilIdle()

        assertEquals("Recovered session must flush once on cold boot", 1, booksBackend.recordedSessions.size)
        assertEquals("5518534", booksBackend.recordedSessions[0].remoteBookId)
        assertEquals(600, booksBackend.recordedSessions[0].durationSeconds)
        assertEquals(0.25f, booksBackend.recordedSessions[0].startProgress, 0.0001f)
        assertEquals(0.35f, booksBackend.recordedSessions[0].endProgress, 0.0001f)
        assertTrue(booksBackend.recordedSessions[0].postToFeed)
        assertNull(prefs.persistedBookSessionJson)
    }

    @Test
    fun lineSpacingFormatting_stepsTenthsBetween1_0And2_0ClampsNormalizesLegacyAndUpdatesFlow() = runTest(testDispatcher) {
        assertEquals(1.0f, ReaderFormatting.MIN_LINE_HEIGHT, 0.0001f)
        assertEquals(2.0f, ReaderFormatting.MAX_LINE_HEIGHT, 0.0001f)
        assertEquals(0.1f, ReaderFormatting.LINE_HEIGHT_STEP, 0.0001f)
        assertEquals(1.2f, ReaderFormatting.DEFAULT_LINE_HEIGHT, 0.0001f)

        // Clamping, non-finite fallback, and legacy step normalization
        assertEquals(1.0f, ReaderFormatting.normalizeLineHeight(0.5f), 0.0001f)
        assertEquals(2.0f, ReaderFormatting.normalizeLineHeight(2.5f), 0.0001f)
        assertEquals(1.2f, ReaderFormatting.normalizeLineHeight(Float.NaN), 0.0001f)
        assertEquals(1.2f, ReaderFormatting.normalizeLineHeight(Float.POSITIVE_INFINITY), 0.0001f)
        assertEquals(1.4f, ReaderFormatting.normalizeLineHeight(1.35f), 0.0001f)
        assertEquals(1.7f, ReaderFormatting.normalizeLineHeight(1.65f), 0.0001f)
        assertEquals(1.0f, ReaderFormatting.normalizeLineHeight(1.04f), 0.0001f)

        assertEquals("1.0x", ReaderFormatting.formatLineHeight(1.0f))
        assertEquals("1.2x", ReaderFormatting.formatLineHeight(1.2f))
        assertEquals("1.4x", ReaderFormatting.formatLineHeight(1.35f))
        assertEquals("2.0x", ReaderFormatting.formatLineHeight(2.0f))

        // Full 0.1x stepping sequence 1.0 -> 2.0 and back 2.0 -> 1.0
        val expectedUp = listOf(1.0f, 1.1f, 1.2f, 1.3f, 1.4f, 1.5f, 1.6f, 1.7f, 1.8f, 1.9f, 2.0f)
        var current = 1.0f
        val steppedUp = mutableListOf(current)
        repeat(10) {
            current = ReaderFormatting.stepLineHeight(current, 1)
            steppedUp.add(current)
        }
        assertEquals(expectedUp.size, steppedUp.size)
        for (i in expectedUp.indices) {
            assertEquals(expectedUp[i], steppedUp[i], 0.0001f)
            assertEquals(String.format(java.util.Locale.US, "%.1fx", expectedUp[i]), ReaderFormatting.formatLineHeight(steppedUp[i]))
        }
        assertEquals(2.0f, ReaderFormatting.stepLineHeight(2.0f, 1), 0.0001f)

        val steppedDown = mutableListOf(current)
        repeat(10) {
            current = ReaderFormatting.stepLineHeight(current, -1)
            steppedDown.add(current)
        }
        val expectedDown = expectedUp.reversed()
        for (i in expectedDown.indices) {
            assertEquals(expectedDown[i], steppedDown[i], 0.0001f)
        }
        assertEquals(1.0f, ReaderFormatting.stepLineHeight(1.0f, -1), 0.0001f)

        // Legacy preference value (1.35f) normalizes on init and through ViewModel/preferences flow
        val prefs = InMemoryAppPreferences(lineHeightMultiplier = 1.35f)
        assertEquals(
            1.4f,
            prefs.formattingFor(DisplayConfigBucket.COMPACT_PORTRAIT).lineHeightMultiplier,
            0.0001f,
        )

        val harness = createHarness(preferences = prefs)
        advanceUntilIdle()
        assertEquals(1.4f, harness.viewModel.uiState.value.formatting.lineHeightMultiplier, 0.0001f)

        harness.viewModel.setLineHeightMultiplier(1.0f)
        advanceUntilIdle()
        assertEquals(
            1.0f,
            prefs.formattingFor(DisplayConfigBucket.COMPACT_PORTRAIT).lineHeightMultiplier,
            0.0001f,
        )
        assertEquals(1.0f, harness.viewModel.uiState.value.formatting.lineHeightMultiplier, 0.0001f)

        harness.viewModel.setLineHeightMultiplier(1.65f)
        advanceUntilIdle()
        assertEquals(
            1.7f,
            prefs.formattingFor(DisplayConfigBucket.COMPACT_PORTRAIT).lineHeightMultiplier,
            0.0001f,
        )

        harness.viewModel.setLineHeightMultiplier(2.5f)
        advanceUntilIdle()
        assertEquals(
            2.0f,
            prefs.formattingFor(DisplayConfigBucket.COMPACT_PORTRAIT).lineHeightMultiplier,
            0.0001f,
        )

        harness.viewModel.setLineHeightMultiplier(0.8f)
        advanceUntilIdle()
        assertEquals(
            1.0f,
            prefs.formattingFor(DisplayConfigBucket.COMPACT_PORTRAIT).lineHeightMultiplier,
            0.0001f,
        )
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
    fun articleRowLayout_fitsTwoLineTitlesAcrossKompaktViewportsWithoutOverflow() {
        for (availableHeightDp in KOMPAKT_TEST_VIEWPORTS) {
            val spec = computeArticleRowLayout(availableHeightDp = availableHeightDp)
            assertEquals("Expected 2-line title for height $availableHeightDp", 2, spec.titleMaxLines)
            val expectedSnippetMaxLines = if (availableHeightDp >= 413f) 2 else 1
            assertEquals(
                "Expected $expectedSnippetMaxLines-line snippet for height $availableHeightDp",
                expectedSnippetMaxLines,
                spec.snippetMaxLines,
            )
            val textHeightDp = if (spec.snippetMaxLines == 2) 91f else 74f
            assertTrue(
                "Expected no overflow for height $availableHeightDp (spec=$spec)",
                spec.verticalPaddingDp * 2f + spec.rowGapDp * 2f + textHeightDp <= spec.slotHeightDp + 0.01f,
            )
        }

        val largeScaleSpec = computeArticleRowLayout(
            availableHeightDp = 413.33f,
            fontScale = 1.35f,
        )
        assertEquals(1, largeScaleSpec.titleMaxLines)
        assertEquals(1, largeScaleSpec.snippetMaxLines)
        assertTrue(
            largeScaleSpec.verticalPaddingDp * 2f + largeScaleSpec.rowGapDp * 2f + 54f * 1.35f <=
                largeScaleSpec.slotHeightDp + 0.01f,
        )
    }

    @Test
    fun computeArticleItemsPerPage_keepsFourOnKompaktAndScalesWithComfortablePadding() {
        for (kompaktHeight in KOMPAKT_TEST_VIEWPORTS.filter { it <= 450f }) {
            assertEquals(
                "Expected 4 rows for Kompakt viewport $kompaktHeight",
                4,
                computeArticleItemsPerPage(availableHeightDp = kompaktHeight),
            )
        }

        assertEquals(4, computeArticleItemsPerPage(availableHeightDp = 530f))
        assertEquals(5, computeArticleItemsPerPage(availableHeightDp = 650f))
        assertEquals(6, computeArticleItemsPerPage(availableHeightDp = 750f))

        // Larger font scales fit fewer rows on the same viewport
        assertEquals(5, computeArticleItemsPerPage(availableHeightDp = 650f, fontScale = 1f))
        assertEquals(4, computeArticleItemsPerPage(availableHeightDp = 650f, fontScale = 1.3f))
        assertEquals(4, computeArticleItemsPerPage(availableHeightDp = 650f, fontScale = 1.5f))

        for (heightDp in KOMPAKT_TEST_VIEWPORTS + listOf(530f, 750f)) {
            val rows = computeArticleItemsPerPage(availableHeightDp = heightDp)
            val spec = computeArticleRowLayout(availableHeightDp = heightDp, rowsPerPage = rows)
            assertEquals(2, spec.titleMaxLines)
            val textHeightDp = if (spec.snippetMaxLines == 2) 91f else 74f
            assertTrue(
                "Expected no overflow for height $heightDp, rows=$rows (spec=$spec)",
                spec.verticalPaddingDp * 2f + spec.rowGapDp * 2f + textHeightDp <= spec.slotHeightDp + 0.01f,
            )
            if (rows > ReaderViewModel.ARTICLES_PER_PAGE) {
                assertEquals(2, spec.snippetMaxLines)
                assertTrue(
                    "Expected >= 9dp vertical padding for dynamic rows=$rows at height=$heightDp",
                    spec.verticalPaddingDp >= 9f,
                )
            }
        }

        // Sync banner reducing inner height on a tall screen tightens padding without overflow
        val outerRows = computeArticleItemsPerPage(availableHeightDp = 650f)
        assertEquals(5, outerRows)
        val bannerSpec = computeArticleRowLayout(availableHeightDp = 611f, rowsPerPage = outerRows)
        assertEquals(2, bannerSpec.titleMaxLines)
        assertEquals(2, bannerSpec.snippetMaxLines)
        assertTrue(
            bannerSpec.verticalPaddingDp * 2f + bannerSpec.rowGapDp * 2f + 91f <=
                bannerSpec.slotHeightDp + 0.01f,
        )

        // Large fontScale (1.5f) with sync banner height reduction also fits without overflow
        val largeScaleOuterRows = computeArticleItemsPerPage(availableHeightDp = 650f, fontScale = 1.5f)
        assertEquals(4, largeScaleOuterRows)
        val largeScaleBannerSpec = computeArticleRowLayout(
            availableHeightDp = 611f,
            fontScale = 1.5f,
            rowsPerPage = largeScaleOuterRows,
        )
        assertEquals(2, largeScaleBannerSpec.titleMaxLines)
        assertEquals(2, largeScaleBannerSpec.snippetMaxLines)
        assertTrue(
            largeScaleBannerSpec.verticalPaddingDp * 2f + largeScaleBannerSpec.rowGapDp * 2f + 91f * 1.5f <=
                largeScaleBannerSpec.slotHeightDp + 0.01f,
        )
        val kompaktLargeScaleBannerRows = computeArticleItemsPerPage(availableHeightDp = 413.33f, fontScale = 1.5f)
        assertEquals(4, kompaktLargeScaleBannerRows)
        val kompaktLargeScaleBannerSpec = computeArticleRowLayout(
            availableHeightDp = 374.33f,
            fontScale = 1.5f,
            rowsPerPage = kompaktLargeScaleBannerRows,
        )
        assertEquals(1, kompaktLargeScaleBannerSpec.titleMaxLines)
        assertEquals(1, kompaktLargeScaleBannerSpec.snippetMaxLines)
        assertTrue(
            kompaktLargeScaleBannerSpec.verticalPaddingDp * 2f + kompaktLargeScaleBannerSpec.rowGapDp * 2f + 54f * 1.5f <=
                kompaktLargeScaleBannerSpec.slotHeightDp + 0.01f,
        )
    }

    @Test
    fun extractBatteryPercent_computesClampedPercentAndRejectsInvalidOrNullInputs() {
        assertNull(extractBatteryPercent(null))
        assertNull(extractBatteryPercent(level = -1, scale = 100))
        assertNull(extractBatteryPercent(level = 50, scale = 0))
        assertNull(extractBatteryPercent(level = 50, scale = -10))
        assertEquals(0, extractBatteryPercent(level = 0, scale = 100))
        assertEquals(75, extractBatteryPercent(level = 75, scale = 100))
        assertEquals(67, extractBatteryPercent(level = 2, scale = 3))
        assertEquals(100, extractBatteryPercent(level = 120, scale = 100))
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

        assertEquals(ReaderViewModel.ARTICLES_PER_PAGE, harness.viewModel.uiState.value.articlesPerPage)
        assertEquals(15, harness.viewModel.uiState.value.feedUnseenArticles.size)
        assertEquals(4, ReaderViewModel.homePageCount(15, harness.viewModel.uiState.value.articlesPerPage))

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

        harness.viewModel.setArticlesPerPage(6)
        assertEquals(6, harness.viewModel.uiState.value.articlesPerPage)
        assertEquals(3, ReaderViewModel.homePageCount(15, harness.viewModel.uiState.value.articlesPerPage))
        assertEquals(1, harness.viewModel.uiState.value.feedUnseenPage) // (2 * 4) / 6 = 1
        assertEquals(1, harness.viewModel.uiState.value.feedSeenPage)
        assertEquals(1, harness.viewModel.uiState.value.laterPage)
        assertEquals(1, harness.viewModel.uiState.value.archivePage)

        // Minimum clamp to ARTICLES_PER_PAGE (4)
        harness.viewModel.setArticlesPerPage(2)
        assertEquals(4, harness.viewModel.uiState.value.articlesPerPage)
        assertEquals(1, harness.viewModel.uiState.value.feedUnseenPage) // (1 * 6) / 4 = 1
        assertEquals(1, harness.viewModel.uiState.value.feedSeenPage)
        assertEquals(1, harness.viewModel.uiState.value.laterPage)
        assertEquals(1, harness.viewModel.uiState.value.archivePage)

        // Reset to fresh harness to verify exact 6-item mark-seen-on-flip and final-page flush
        val markFeedBackend = FakeFeedBackend()
        val markHarness = createHarness(
            feedBackend = markFeedBackend,
            initialDocs = unseenDocs,
        )
        advanceUntilIdle()

        markHarness.viewModel.setArticlesPerPage(6)
        assertEquals(3, ReaderViewModel.homePageCount(15, markHarness.viewModel.uiState.value.articlesPerPage))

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
    }

    @Test
    fun nonEInkModeAndScreenInteractive_updatesUiStateAndPersistsPreference() = runTest(testDispatcher) {
        val harness = createHarness()
        advanceUntilIdle()

        assertFalse(harness.viewModel.uiState.value.nonEInkMode)
        assertFalse(harness.preferences.nonEInkModeFlow.value)
        assertTrue(harness.viewModel.uiState.value.isScreenInteractive)

        harness.viewModel.setNonEInkMode(true)
        advanceUntilIdle()
        assertTrue(harness.viewModel.uiState.value.nonEInkMode)
        assertTrue(harness.preferences.nonEInkModeFlow.value)

        harness.viewModel.onScreenInteractiveChanged(false)
        assertFalse(harness.viewModel.uiState.value.isScreenInteractive)

        harness.viewModel.onScreenInteractiveChanged(true)
        assertTrue(harness.viewModel.uiState.value.isScreenInteractive)

        harness.viewModel.setNonEInkMode(false)
        advanceUntilIdle()
        assertFalse(harness.viewModel.uiState.value.nonEInkMode)
        assertFalse(harness.preferences.nonEInkModeFlow.value)
    }

    @Test
    fun openDocument_displaysUnbackfilledArticleImmediatelyAndRepaginatesWhenBackfillCompletes() = runTest(testDispatcher) {
        val imgUrl = "https://cdn.example.com/deferred_diagram.png"
        val htmlFile = File(tempDir, "lazy_article.html").apply {
            writeText("""<p>Immediate article body before remote inline diagram.</p><img src="$imgUrl" alt="Diagram"/>""")
        }
        val article = ReaderDocumentEntity(
            id = "art_lazy_inline",
            kind = DocumentKinds.ARTICLE,
            location = DocumentLocations.LATER,
            title = "Lazy Inline Article",
            isDownloaded = true,
            localContentPath = htmlFile.absolutePath,
        )

        val backfillGate = kotlinx.coroutines.CompletableDeferred<Unit>()
        val baseDownloader = FakeAssetDownloader(
            binaryAssets = mutableMapOf(
                imgUrl to ReaderTestFixtures.makeValidPngHeader(width = 600, height = 200),
            ),
        )
        val gatedDownloader = object : com.epod.reader.backends.api.AssetDownloader by baseDownloader {
            override suspend fun <T> streamRemoteAsset(
                url: String,
                account: AccountRecord?,
                includeAccountAuthIfSameOrigin: Boolean,
                acceptHeader: String?,
                block: (java.io.InputStream) -> T,
            ): T {
                if (url == imgUrl) {
                    backfillGate.await()
                }
                return baseDownloader.streamRemoteAsset(url, account, includeAccountAuthIfSameOrigin, acceptHeader, block)
            }
        }

        val harness = createHarness(
            assetDownloader = baseDownloader,
            initialDocs = listOf(article),
        ).let { base ->
            val syncHarness = TestSyncHarness(
                tempDir = tempDir,
                ioDispatcher = testDispatcher,
                accountStore = base.accountStore,
                documentDao = InMemoryReaderDocumentDao(listOf(article)),
                outboxDao = InMemoryOutboxDao(),
                preferences = base.preferences,
                assetDownloader = baseDownloader,
            )
            val dm = com.epod.reader.data.ContentDownloadManager(
                filesRootDir = syncHarness.filesDir,
                cacheRootDir = syncHarness.cacheDir,
                assetDownloader = gatedDownloader,
                resolveBackend = { _, accountId ->
                    val acc = base.accountStore.accountFor(accountId) ?: return@ContentDownloadManager null
                    val prov = base.feedBackend
                    com.epod.reader.data.ResolvedTabBackend(acc, prov, syncHarness.laterBackend, syncHarness.booksBackend)
                },
                documentDao = syncHarness.documentDao,
                artworkRepository = syncHarness.artworkRepository,
                ioDispatcher = testDispatcher,
            )
            val vm = ReaderViewModel(
                accountStore = base.accountStore,
                backendRegistry = syncHarness.backendRegistry,
                outboxDao = syncHarness.outboxDao,
                preferences = base.preferences,
                documentDao = syncHarness.documentDao,
                syncCoordinator = syncHarness.syncCoordinator,
                downloadManager = dm,
                artworkRepository = syncHarness.artworkRepository,
                sessionTracker = syncHarness.sessionTracker,
                pageLayoutEngine = PageLayoutEngine(measurer = DeterministicTestMeasurer()),
                ioDispatcher = testDispatcher,
                defaultDispatcher = testDispatcher,
            )
            base.copy(viewModel = vm, documentDao = syncHarness.documentDao, outboxDao = syncHarness.outboxDao)
        }
        testScheduler.runCurrent()

        harness.viewModel.openDocument(article)
        testScheduler.runCurrent()

        // 1. While backfillGate is still suspended, parsedDocument is already displayed and ready to paginate!
        val initialState = harness.viewModel.uiState.value
        assertFalse(initialState.isLoadingDocument)
        assertFalse(initialState.isDownloadingDocument)
        assertNull(initialState.documentLoadError)
        assertNotNull(initialState.parsedDocument)
        val initialImgBlock = initialState.parsedDocument!!.blocks
            .filterIsInstance<com.epod.reader.engine.DocBlock.ImageBlock>().single()
        assertNull(initialImgBlock.localPath)

        harness.viewModel.paginateReaderViewport(
            viewportWidthPx = 480,
            viewportHeightPx = 700,
            density = 1.5f,
            scaledDensity = 1.5f,
            footerReservePx = 84,
        )
        testScheduler.runCurrent()

        val initialPaginated = harness.viewModel.uiState.value.paginatedDocument
        assertNotNull(initialPaginated)
        val initialSlice = initialPaginated!!.pages.flatMap { it.items }
            .filterIsInstance<com.epod.reader.engine.PageSlice.ImageSlice>().single()
        assertNull(initialSlice.localPath)

        // 2. Release backfillGate: ViewModel automatically refreshes parsedDocument AND re-paginates using saved viewport!
        backfillGate.complete(Unit)
        advanceUntilIdle()

        val refreshedState = harness.viewModel.uiState.value
        val refreshedImgBlock = refreshedState.parsedDocument!!.blocks
            .filterIsInstance<com.epod.reader.engine.DocBlock.ImageBlock>().single()
        assertNotNull(refreshedImgBlock.localPath)
        assertEquals(600, refreshedImgBlock.intrinsicWidth)
        assertEquals(200, refreshedImgBlock.intrinsicHeight)

        val refreshedSlice = refreshedState.paginatedDocument!!.pages.flatMap { it.items }
            .filterIsInstance<com.epod.reader.engine.PageSlice.ImageSlice>().single()
        assertEquals(refreshedImgBlock.localPath, refreshedSlice.localPath)
        assertFalse("3:1 backfilled aspect ratio must update paginated slice height from 4:3 placeholder", initialSlice.heightPx == refreshedSlice.heightPx)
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
        harness.viewModel.setArticlesPerPage(6)

        // 20 seen items at 6 rows/page = 4 UI pages (0..3)
        assertEquals(20, harness.viewModel.uiState.value.feedSeenArticles.size)
        assertEquals(4, ReaderViewModel.homePageCount(20, harness.viewModel.uiState.value.articlesPerPage))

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
    fun openDocument_prependsArticleHeaderOnPageZeroForArticlesAndLeavesBooksUntouched() = runTest(testDispatcher) {
        val nov18_2026Ms = Instant.parse("2026-11-18T12:00:00Z").toEpochMilli()
        val articleHtml = File(tempDir, "article_with_dup_h1.html").apply {
            writeText(
                """
                <h1>Reader Header Feature</h1>
                <p>First real body paragraph after header.</p>
                <h2>Details</h2>
                <p>Second body paragraph.</p>
                """.trimIndent(),
            )
        }
        val epubFile = File(tempDir, "plain_book.epub").apply {
            writeBytes(buildMinimalEpubBytes())
        }

        val article = ReaderDocumentEntity(
            id = "art_header_vm",
            kind = DocumentKinds.ARTICLE,
            location = DocumentLocations.FEED,
            title = "Reader Header Feature",
            sourceName = "Tech Blog",
            author = "Jane Doe",
            charCount = 6_400,
            feedPublishedAtMs = nov18_2026Ms,
            isDownloaded = true,
            localContentPath = articleHtml.absolutePath,
        )
        val book = ReaderDocumentEntity(
            id = "book_no_header_vm",
            kind = DocumentKinds.BOOK,
            location = DocumentLocations.LATER,
            title = "Offline Book",
            sourceName = "Library",
            author = "Author",
            isDownloaded = true,
            localContentPath = epubFile.absolutePath,
        )

        val harness = createHarness(
            initialDocs = listOf(article, book),
            nowMs = { nov18_2026Ms + 86_400_000L },
        )
        testScheduler.runCurrent()

        harness.viewModel.openDocument(article)
        advanceUntilIdle()

        val articleParsed = harness.viewModel.uiState.value.parsedDocument!!
        assertEquals(
            com.epod.reader.engine.DocBlock.Heading(1, com.epod.reader.engine.RichText.plain("Reader Header Feature")),
            articleParsed.blocks[0],
        )
        assertTrue(articleParsed.blocks[1] is com.epod.reader.engine.DocBlock.ArticleMeta)
        val expectedMeta = com.epod.reader.ui.components.EInkFormatters.formatReaderArticleHeaderMeta(
            doc = article,
            charsPerMinute = harness.viewModel.uiState.value.readingCharsPerMinute,
            nowEpochMs = nov18_2026Ms + 86_400_000L,
        )
        assertEquals(
            expectedMeta,
            (articleParsed.blocks[1] as com.epod.reader.engine.DocBlock.ArticleMeta).text.plainText,
        )
        assertEquals(com.epod.reader.engine.DocBlock.ArticleHeaderRule, articleParsed.blocks[2])
        assertEquals(
            "First real body paragraph after header.",
            (articleParsed.blocks[3] as com.epod.reader.engine.DocBlock.Paragraph).text.plainText,
        )

        harness.viewModel.paginateReaderViewport(
            viewportWidthPx = 480,
            viewportHeightPx = 700,
            density = 1.5f,
            scaledDensity = 1.5f,
            footerReservePx = 0,
        )
        testScheduler.runCurrent()

        val page0Items = harness.viewModel.uiState.value.paginatedDocument!!.pages[0].items
        val page0Text = page0Items.filterIsInstance<com.epod.reader.engine.PageSlice.TextSlice>()
        val page0Rules = page0Items.filterIsInstance<com.epod.reader.engine.PageSlice.RuleSlice>()
        assertEquals("Reader Header Feature", page0Text[0].plainTextSlice)
        assertTrue(page0Text[0].isHeading)
        assertEquals(expectedMeta, page0Text[1].plainTextSlice)
        assertEquals(1, page0Rules.size)
        assertEquals(2, page0Rules[0].heightPx)
        assertEquals("First real body paragraph after header.", page0Text[2].plainTextSlice)

        // Books must NOT receive article header blocks
        harness.viewModel.openDocument(book)
        advanceUntilIdle()
        val bookParsed = harness.viewModel.uiState.value.parsedDocument!!
        assertTrue(bookParsed.blocks.none { it is com.epod.reader.engine.DocBlock.ArticleMeta })
        assertTrue(bookParsed.blocks.none { it is com.epod.reader.engine.DocBlock.ArticleHeaderRule })
    }

    @Test
    fun footerMetricMode_persistsIndependentlyPerItemTypeAndRestoresAcrossViewModelRecreation() = runTest(testDispatcher) {
        val articleHtml = File(tempDir, "footer_mode_article.html").apply {
            writeText("<html><body><p>Short article body for footer mode test.</p></body></html>")
        }
        val epubFile = File(tempDir, "footer_mode_book.epub")
        ReaderTestFixtures.writeMinimalEpub(
            dest = epubFile,
            title = "Footer Mode Book",
            chapters = listOf("Chapter 1" to "<html><body><p>Book body.</p></body></html>"),
            includeNav = false,
        )

        val feedDoc = ReaderDocumentEntity(
            id = "feed_footer_1",
            kind = DocumentKinds.ARTICLE,
            location = DocumentLocations.FEED,
            title = "Feed Item",
            isDownloaded = true,
            localContentPath = articleHtml.absolutePath,
        )
        val laterDoc = ReaderDocumentEntity(
            id = "later_footer_1",
            kind = DocumentKinds.ARTICLE,
            location = DocumentLocations.LATER,
            title = "Later Item",
            isDownloaded = true,
            localContentPath = articleHtml.absolutePath,
        )
        val archiveDoc = ReaderDocumentEntity(
            id = "arch_footer_1",
            kind = DocumentKinds.ARTICLE,
            location = DocumentLocations.ARCHIVE,
            title = "Archive Item",
            isDownloaded = true,
            localContentPath = articleHtml.absolutePath,
        )
        val bookDoc = ReaderDocumentEntity(
            id = "book_footer_1",
            kind = DocumentKinds.BOOK,
            location = DocumentLocations.LATER,
            title = "Book Item",
            isDownloaded = true,
            localContentPath = epubFile.absolutePath,
        )

        val sharedPrefs = InMemoryAppPreferences()
        val harness = createHarness(
            initialDocs = listOf(feedDoc, laterDoc, archiveDoc, bookDoc),
            preferences = sharedPrefs,
        )
        advanceUntilIdle()

        // Feed cycles independently to TIME_LEFT_IN_BOOK
        harness.viewModel.openDocument(feedDoc)
        advanceUntilIdle()
        assertEquals(ReaderFooterMetricMode.PAGES_LEFT_IN_BOOK, harness.viewModel.uiState.value.footerMetricMode)
        harness.viewModel.cycleFooterMetricMode()
        advanceUntilIdle()
        assertEquals(ReaderFooterMetricMode.TIME_LEFT_IN_BOOK, harness.viewModel.uiState.value.footerMetricMode)

        // Later starts at default PAGES_LEFT_IN_BOOK; Archive shares Later's mode
        harness.viewModel.openDocument(laterDoc)
        advanceUntilIdle()
        assertEquals(ReaderFooterMetricMode.PAGES_LEFT_IN_BOOK, harness.viewModel.uiState.value.footerMetricMode)

        harness.viewModel.openDocument(archiveDoc)
        advanceUntilIdle()
        assertEquals(ReaderFooterMetricMode.PAGES_LEFT_IN_BOOK, harness.viewModel.uiState.value.footerMetricMode)
        harness.viewModel.cycleFooterMetricMode()
        advanceUntilIdle()
        assertEquals(ReaderFooterMetricMode.TIME_LEFT_IN_BOOK, harness.viewModel.uiState.value.footerMetricMode)

        // Cycle Archive back to PAGES_LEFT_IN_BOOK so Feed, Later, and Books each hold distinct modes
        harness.viewModel.cycleFooterMetricMode()
        advanceUntilIdle()
        assertEquals(ReaderFooterMetricMode.PAGES_LEFT_IN_BOOK, harness.viewModel.uiState.value.footerMetricMode)

        // Books keeps its own 4-state mode (TIME_LEFT_IN_CHAPTER)
        harness.viewModel.openDocument(bookDoc)
        advanceUntilIdle()
        assertEquals(ReaderFooterMetricMode.PAGES_LEFT_IN_BOOK, harness.viewModel.uiState.value.footerMetricMode)
        harness.viewModel.cycleFooterMetricMode() // TIME_LEFT_IN_BOOK
        harness.viewModel.cycleFooterMetricMode() // PAGES_LEFT_IN_CHAPTER
        harness.viewModel.cycleFooterMetricMode() // TIME_LEFT_IN_CHAPTER
        advanceUntilIdle()
        assertEquals(ReaderFooterMetricMode.TIME_LEFT_IN_CHAPTER, harness.viewModel.uiState.value.footerMetricMode)

        // Saving an open Feed doc to Later switches active footer mode to Later's persisted mode
        harness.viewModel.openDocument(feedDoc)
        advanceUntilIdle()
        assertEquals(ReaderFooterMetricMode.TIME_LEFT_IN_BOOK, harness.viewModel.uiState.value.footerMetricMode)
        harness.viewModel.saveActiveFeedArticleToLater()
        advanceUntilIdle()
        assertEquals(ReaderFooterMetricMode.PAGES_LEFT_IN_BOOK, harness.viewModel.uiState.value.footerMetricMode)

        // Recreating ReaderViewModel with the same preferences restores all 3 item-type modes
        val recreatedHarness = createHarness(
            initialDocs = listOf(feedDoc, laterDoc, archiveDoc, bookDoc),
            preferences = sharedPrefs,
        )
        advanceUntilIdle()

        recreatedHarness.viewModel.openDocument(feedDoc)
        assertEquals(ReaderFooterMetricMode.TIME_LEFT_IN_BOOK, recreatedHarness.viewModel.uiState.value.footerMetricMode)

        recreatedHarness.viewModel.openDocument(laterDoc)
        assertEquals(ReaderFooterMetricMode.PAGES_LEFT_IN_BOOK, recreatedHarness.viewModel.uiState.value.footerMetricMode)

        recreatedHarness.viewModel.openDocument(archiveDoc)
        assertEquals(ReaderFooterMetricMode.PAGES_LEFT_IN_BOOK, recreatedHarness.viewModel.uiState.value.footerMetricMode)

        recreatedHarness.viewModel.openDocument(bookDoc)
        assertEquals(ReaderFooterMetricMode.TIME_LEFT_IN_CHAPTER, recreatedHarness.viewModel.uiState.value.footerMetricMode)
    }

    @Test
    fun footerMetricMode_normalizesChapterModesForNonBooksAndCyclesFourModesForBooks() = runTest(testDispatcher) {
        assertEquals(ReaderFooterMetricMode.PAGES_LEFT_IN_BOOK, ReaderFooterMetricMode.PAGES_LEFT_IN_CHAPTER.normalized(isBook = false))
        assertEquals(ReaderFooterMetricMode.TIME_LEFT_IN_BOOK, ReaderFooterMetricMode.TIME_LEFT_IN_CHAPTER.normalized(isBook = false))
        assertEquals(ReaderFooterMetricMode.PAGES_LEFT_IN_CHAPTER, ReaderFooterMetricMode.PAGES_LEFT_IN_CHAPTER.normalized(isBook = true))
        assertEquals(ReaderFooterMetricMode.TIME_LEFT_IN_CHAPTER, ReaderFooterMetricMode.TIME_LEFT_IN_CHAPTER.normalized(isBook = true))

        val prefs = InMemoryAppPreferences()
        prefs.setFooterMetricMode(HomeTabKey.FEED, ReaderFooterMetricMode.PAGES_LEFT_IN_CHAPTER)
        prefs.setFooterMetricMode(HomeTabKey.LATER, ReaderFooterMetricMode.TIME_LEFT_IN_CHAPTER)
        assertEquals(ReaderFooterMetricMode.PAGES_LEFT_IN_BOOK, prefs.footerMetricMode(HomeTabKey.FEED))
        assertEquals(ReaderFooterMetricMode.TIME_LEFT_IN_BOOK, prefs.footerMetricMode(HomeTabKey.LATER))

        val articleHtml = File(tempDir, "norm_article.html").apply {
            writeText("<html><body><p>Body.</p></body></html>")
        }
        val epubFile = File(tempDir, "norm_book.epub")
        ReaderTestFixtures.writeMinimalEpub(
            dest = epubFile,
            title = "Norm Book",
            chapters = listOf("Ch1" to "<html><body><p>Chapter 1.</p></body></html>"),
            includeNav = false,
        )

        val feedDoc = ReaderDocumentEntity(
            id = "feed_norm",
            kind = DocumentKinds.ARTICLE,
            location = DocumentLocations.FEED,
            title = "Feed",
            isDownloaded = true,
            localContentPath = articleHtml.absolutePath,
        )
        val laterDoc = ReaderDocumentEntity(
            id = "later_norm",
            kind = DocumentKinds.ARTICLE,
            location = DocumentLocations.LATER,
            title = "Later",
            isDownloaded = true,
            localContentPath = articleHtml.absolutePath,
        )
        val bookDoc = ReaderDocumentEntity(
            id = "book_norm",
            kind = DocumentKinds.BOOK,
            location = DocumentLocations.LATER,
            title = "Book",
            isDownloaded = true,
            localContentPath = epubFile.absolutePath,
        )

        val harness = createHarness(
            initialDocs = listOf(feedDoc, laterDoc, bookDoc),
            preferences = prefs,
        )
        advanceUntilIdle()

        // Feed alternates strictly between the 2 non-book modes
        harness.viewModel.openDocument(feedDoc)
        assertEquals(ReaderFooterMetricMode.PAGES_LEFT_IN_BOOK, harness.viewModel.uiState.value.footerMetricMode)
        harness.viewModel.cycleFooterMetricMode()
        assertEquals(ReaderFooterMetricMode.TIME_LEFT_IN_BOOK, harness.viewModel.uiState.value.footerMetricMode)
        harness.viewModel.cycleFooterMetricMode()
        assertEquals(ReaderFooterMetricMode.PAGES_LEFT_IN_BOOK, harness.viewModel.uiState.value.footerMetricMode)

        // Later starts normalized to TIME_LEFT_IN_BOOK and cycles back to PAGES_LEFT_IN_BOOK
        harness.viewModel.openDocument(laterDoc)
        assertEquals(ReaderFooterMetricMode.TIME_LEFT_IN_BOOK, harness.viewModel.uiState.value.footerMetricMode)
        harness.viewModel.cycleFooterMetricMode()
        assertEquals(ReaderFooterMetricMode.PAGES_LEFT_IN_BOOK, harness.viewModel.uiState.value.footerMetricMode)

        // Books cycles through all 4 modes
        harness.viewModel.openDocument(bookDoc)
        assertEquals(ReaderFooterMetricMode.PAGES_LEFT_IN_BOOK, harness.viewModel.uiState.value.footerMetricMode)
        harness.viewModel.cycleFooterMetricMode()
        assertEquals(ReaderFooterMetricMode.TIME_LEFT_IN_BOOK, harness.viewModel.uiState.value.footerMetricMode)
        harness.viewModel.cycleFooterMetricMode()
        assertEquals(ReaderFooterMetricMode.PAGES_LEFT_IN_CHAPTER, harness.viewModel.uiState.value.footerMetricMode)
        harness.viewModel.cycleFooterMetricMode()
        assertEquals(ReaderFooterMetricMode.TIME_LEFT_IN_CHAPTER, harness.viewModel.uiState.value.footerMetricMode)
        harness.viewModel.cycleFooterMetricMode()
        assertEquals(ReaderFooterMetricMode.PAGES_LEFT_IN_BOOK, harness.viewModel.uiState.value.footerMetricMode)
    }

    @Test
    fun sharedPrefsAppPreferences_migratesLegacyFooterMetricModeAndPersistsPerTypeAcrossInstances() {
        val backingPrefs = EphemeralMemorySharedPreferences()
        backingPrefs.edit()
            .putString("footer_metric_mode", ReaderFooterMetricMode.TIME_LEFT_IN_CHAPTER.name)
            .apply()

        val first = SharedPrefsAppPreferences(backingPrefs)
        assertEquals(ReaderFooterMetricMode.TIME_LEFT_IN_BOOK, first.footerMetricMode(HomeTabKey.FEED))
        assertEquals(ReaderFooterMetricMode.TIME_LEFT_IN_BOOK, first.footerMetricMode(HomeTabKey.LATER))
        assertEquals(ReaderFooterMetricMode.TIME_LEFT_IN_CHAPTER, first.footerMetricMode(HomeTabKey.BOOKS))

        // Updating Feed and Books writes only their respective keys without overwriting Later
        first.setFooterMetricMode(HomeTabKey.FEED, ReaderFooterMetricMode.PAGES_LEFT_IN_BOOK)
        first.setFooterMetricMode(HomeTabKey.BOOKS, ReaderFooterMetricMode.PAGES_LEFT_IN_CHAPTER)

        val second = SharedPrefsAppPreferences(backingPrefs)
        assertEquals(ReaderFooterMetricMode.PAGES_LEFT_IN_BOOK, second.footerMetricMode(HomeTabKey.FEED))
        assertEquals(ReaderFooterMetricMode.TIME_LEFT_IN_BOOK, second.footerMetricMode(HomeTabKey.LATER))
        assertEquals(ReaderFooterMetricMode.PAGES_LEFT_IN_CHAPTER, second.footerMetricMode(HomeTabKey.BOOKS))

        // Setting a chapter mode for Later normalizes before persisting
        second.setFooterMetricMode(HomeTabKey.LATER, ReaderFooterMetricMode.PAGES_LEFT_IN_CHAPTER)
        assertEquals(ReaderFooterMetricMode.PAGES_LEFT_IN_BOOK, second.footerMetricMode(HomeTabKey.LATER))

        // resetSyncState preserves user footer metric preferences
        second.setFooterMetricMode(HomeTabKey.FEED, ReaderFooterMetricMode.TIME_LEFT_IN_BOOK)
        second.resetSyncState()
        assertEquals(ReaderFooterMetricMode.TIME_LEFT_IN_BOOK, second.footerMetricMode(HomeTabKey.FEED))
        assertEquals(ReaderFooterMetricMode.PAGES_LEFT_IN_BOOK, second.footerMetricMode(HomeTabKey.LATER))
        assertEquals(ReaderFooterMetricMode.PAGES_LEFT_IN_CHAPTER, second.footerMetricMode(HomeTabKey.BOOKS))

        val third = SharedPrefsAppPreferences(backingPrefs)
        assertEquals(ReaderFooterMetricMode.TIME_LEFT_IN_BOOK, third.footerMetricMode(HomeTabKey.FEED))
        assertEquals(ReaderFooterMetricMode.PAGES_LEFT_IN_BOOK, third.footerMetricMode(HomeTabKey.LATER))
        assertEquals(ReaderFooterMetricMode.PAGES_LEFT_IN_CHAPTER, third.footerMetricMode(HomeTabKey.BOOKS))
    }

    @Test
    fun nightModeSetting_defaultsToAuto_updatesStateAndMigratesLegacyPrefs() = runTest(testDispatcher) {
        val harness = createHarness()
        advanceUntilIdle()

        assertEquals(com.epod.eink.ui.theme.NightModeSetting.AUTO, harness.viewModel.uiState.value.nightModeSetting)
        assertEquals(com.epod.eink.ui.theme.NightModeSetting.AUTO, harness.preferences.nightModeSettingFlow.value)

        harness.viewModel.setNightModeSetting(com.epod.eink.ui.theme.NightModeSetting.ON)
        advanceUntilIdle()
        assertEquals(com.epod.eink.ui.theme.NightModeSetting.ON, harness.viewModel.uiState.value.nightModeSetting)
        assertEquals(com.epod.eink.ui.theme.NightModeSetting.ON, harness.preferences.nightModeSettingFlow.value)

        harness.viewModel.setNightModeSetting(com.epod.eink.ui.theme.NightModeSetting.OFF)
        advanceUntilIdle()
        assertEquals(com.epod.eink.ui.theme.NightModeSetting.OFF, harness.viewModel.uiState.value.nightModeSetting)

        harness.viewModel.setNightModeSetting(com.epod.eink.ui.theme.NightModeSetting.AUTO)
        advanceUntilIdle()
        assertEquals(com.epod.eink.ui.theme.NightModeSetting.AUTO, harness.viewModel.uiState.value.nightModeSetting)

        // SharedPrefsAppPreferences migrates legacy boolean night_mode and clears it on write
        val legacyPrefs = com.epod.eink.security.EphemeralMemorySharedPreferences().apply {
            edit().putBoolean("night_mode", true).commit()
        }
        val migrated = SharedPrefsAppPreferences(legacyPrefs)
        assertEquals(com.epod.eink.ui.theme.NightModeSetting.ON, migrated.nightModeSettingFlow.value)

        migrated.setNightModeSetting(com.epod.eink.ui.theme.NightModeSetting.AUTO)
        assertEquals(com.epod.eink.ui.theme.NightModeSetting.AUTO, migrated.nightModeSettingFlow.value)
        assertFalse(legacyPrefs.contains("night_mode"))
        assertEquals(com.epod.eink.ui.theme.NightModeSetting.AUTO, SharedPrefsAppPreferences(legacyPrefs).nightModeSettingFlow.value)
    }

    @Test
    fun colorThemes_defaultUpdateUiStateAndSurviveSignOut() = runTest(testDispatcher) {
        val harness = createHarness()
        advanceUntilIdle()

        assertEquals(com.epod.eink.ui.theme.LightColorTheme.WHITE, harness.viewModel.uiState.value.lightColorTheme)
        assertEquals(com.epod.eink.ui.theme.DarkColorTheme.BLACK, harness.viewModel.uiState.value.darkColorTheme)

        harness.viewModel.setLightColorTheme(com.epod.eink.ui.theme.LightColorTheme.LIGHT_GRAY)
        harness.viewModel.setDarkColorTheme(com.epod.eink.ui.theme.DarkColorTheme.DARK_GRAY)
        advanceUntilIdle()

        assertEquals(com.epod.eink.ui.theme.LightColorTheme.LIGHT_GRAY, harness.viewModel.uiState.value.lightColorTheme)
        assertEquals(com.epod.eink.ui.theme.DarkColorTheme.DARK_GRAY, harness.viewModel.uiState.value.darkColorTheme)
        assertEquals(com.epod.eink.ui.theme.LightColorTheme.LIGHT_GRAY, harness.preferences.lightColorThemeFlow.value)
        assertEquals(com.epod.eink.ui.theme.DarkColorTheme.DARK_GRAY, harness.preferences.darkColorThemeFlow.value)

        harness.viewModel.signOutAccount(InMemoryAccountStore.LEGACY_ACCOUNT_ID)
        advanceUntilIdle()

        assertEquals(com.epod.eink.ui.theme.LightColorTheme.LIGHT_GRAY, harness.viewModel.uiState.value.lightColorTheme)
        assertEquals(com.epod.eink.ui.theme.DarkColorTheme.DARK_GRAY, harness.viewModel.uiState.value.darkColorTheme)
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
    fun readerPagination_persistsPerTabIndependentlyAndControlsPaginatedScreen() = runTest(testDispatcher) {
        val backingPrefs = EphemeralMemorySharedPreferences()
        val sharedPrefs = SharedPrefsAppPreferences(backingPrefs)
        assertFalse(sharedPrefs.isReaderPaginationEnabled(HomeTabKey.FEED))
        assertFalse(sharedPrefs.isReaderPaginationEnabled(HomeTabKey.LATER))
        assertFalse(sharedPrefs.isReaderPaginationEnabled(HomeTabKey.BOOKS))

        sharedPrefs.setReaderPaginationEnabled(HomeTabKey.FEED, true)
        sharedPrefs.setReaderPaginationEnabled(HomeTabKey.BOOKS, true)

        val reloadedPrefs = SharedPrefsAppPreferences(backingPrefs)
        assertTrue(reloadedPrefs.isReaderPaginationEnabled(HomeTabKey.FEED))
        assertFalse(reloadedPrefs.isReaderPaginationEnabled(HomeTabKey.LATER))
        assertTrue(reloadedPrefs.isReaderPaginationEnabled(HomeTabKey.BOOKS))

        val feedHtml = File(tempDir, "feed_pag.html").apply {
            writeText("<html><body><p>Feed item body.</p></body></html>")
        }
        val laterHtml = File(tempDir, "later_pag.html").apply {
            writeText("<html><body><p>Later item body.</p></body></html>")
        }
        val epubFile = File(tempDir, "book_pag.epub").apply {
            writeBytes(buildMinimalEpubBytes())
        }
        val feedDoc = ReaderDocumentEntity(
            id = "feed_pag_1",
            kind = DocumentKinds.ARTICLE,
            location = DocumentLocations.FEED,
            title = "Feed Pag",
            localContentPath = feedHtml.absolutePath,
            isDownloaded = true,
        )
        val laterDoc = ReaderDocumentEntity(
            id = "later_pag_1",
            kind = DocumentKinds.ARTICLE,
            location = DocumentLocations.LATER,
            title = "Later Pag",
            localContentPath = laterHtml.absolutePath,
            isDownloaded = true,
        )
        val bookDoc = ReaderDocumentEntity(
            id = "book_pag_1",
            kind = DocumentKinds.BOOK,
            location = DocumentLocations.LATER,
            title = "Book Pag",
            localContentPath = epubFile.absolutePath,
            isDownloaded = true,
        )

        val harness = createHarness(
            initialDocs = listOf(feedDoc, laterDoc, bookDoc),
        )
        advanceUntilIdle()

        // E-Ink mode: Home and Reader are always paginated
        assertTrue(harness.viewModel.uiState.value.isPaginatedScreen)
        harness.viewModel.setNonEInkMode(true)
        advanceUntilIdle()
        assertFalse(harness.viewModel.uiState.value.isPaginatedScreen)

        // Open Feed doc -> pagination defaults to false in Non-E-Ink mode
        harness.viewModel.openDocument(feedDoc)
        advanceUntilIdle()
        assertFalse(harness.viewModel.uiState.value.readerPaginationEnabled)
        assertFalse(harness.viewModel.uiState.value.isEffectiveReaderPaginated)
        assertFalse(harness.viewModel.uiState.value.isPaginatedScreen)

        // Enable pagination for Feed -> only Feed changes
        harness.viewModel.setReaderPaginationEnabled(true)
        assertTrue(harness.viewModel.uiState.value.readerPaginationEnabled)
        assertTrue(harness.viewModel.uiState.value.isEffectiveReaderPaginated)
        assertTrue(harness.viewModel.uiState.value.isPaginatedScreen)
        assertTrue(harness.preferences.isReaderPaginationEnabled(HomeTabKey.FEED))
        assertFalse(harness.preferences.isReaderPaginationEnabled(HomeTabKey.LATER))
        assertFalse(harness.preferences.isReaderPaginationEnabled(HomeTabKey.BOOKS))

        // Open Later doc -> still false
        harness.viewModel.openDocument(laterDoc)
        advanceUntilIdle()
        assertFalse(harness.viewModel.uiState.value.readerPaginationEnabled)
        assertFalse(harness.viewModel.uiState.value.isEffectiveReaderPaginated)
        assertFalse(harness.viewModel.uiState.value.isPaginatedScreen)

        // Open Book -> false, Toc stays paginated, Book toggle persists independently
        harness.viewModel.openDocument(bookDoc)
        advanceUntilIdle()
        assertFalse(harness.viewModel.uiState.value.readerPaginationEnabled)
        harness.viewModel.openToc()
        assertTrue(harness.viewModel.uiState.value.isPaginatedScreen)
        harness.viewModel.navigateBack()
        harness.viewModel.setReaderPaginationEnabled(true)
        assertTrue(harness.preferences.isReaderPaginationEnabled(HomeTabKey.BOOKS))
        assertFalse(harness.preferences.isReaderPaginationEnabled(HomeTabKey.LATER))

        // Turning off Non-E-Ink mode makes Later effective pagination true again
        harness.viewModel.openDocument(laterDoc)
        advanceUntilIdle()
        assertFalse(harness.viewModel.uiState.value.isEffectiveReaderPaginated)
        harness.viewModel.setNonEInkMode(false)
        advanceUntilIdle()
        assertTrue(harness.viewModel.uiState.value.isEffectiveReaderPaginated)
        assertTrue(harness.viewModel.uiState.value.isPaginatedScreen)
    }

    @Test
    fun onScrollReaderPageVisible_updatesCurrentPageAndProgressWithoutRedundantWork() = runTest(testDispatcher) {
        val longParagraph = List(60) { "Sentence $it inside a multi-page scrollable article." }
            .joinToString(" ")
        val htmlFile = File(tempDir, "scroll_article.html").apply {
            writeText("<html><body><p>$longParagraph</p></body></html>")
        }
        val doc = ReaderDocumentEntity(
            id = "art_scroll",
            kind = DocumentKinds.ARTICLE,
            location = DocumentLocations.LATER,
            title = "Scrollable Article",
            localContentPath = htmlFile.absolutePath,
            isDownloaded = true,
        )
        val harness = createHarness(
            initialDocs = listOf(doc),
            preferences = InMemoryAppPreferences(nonEInkMode = true),
        )
        advanceUntilIdle()

        harness.viewModel.openDocument(doc)
        advanceUntilIdle()
        harness.viewModel.paginateReaderViewport(
            viewportWidthPx = 420,
            viewportHeightPx = 560,
            density = 1.5f,
            scaledDensity = 1.5f,
            footerReservePx = 84,
        )
        advanceUntilIdle()

        val pageCount = harness.viewModel.uiState.value.paginatedDocument!!.pageCount
        assertTrue(pageCount >= 3)
        assertEquals(0, harness.viewModel.uiState.value.currentReaderPage)

        harness.viewModel.onScrollReaderPageVisible(1)
        assertEquals(1, harness.viewModel.uiState.value.currentReaderPage)
        assertTrue(harness.viewModel.uiState.value.anchoredProgress > 0f)

        // Clamping beyond last page sets final page and progress = 1f
        harness.viewModel.onScrollReaderPageVisible(pageCount + 5)
        assertEquals(pageCount - 1, harness.viewModel.uiState.value.currentReaderPage)
        assertEquals(1f, harness.viewModel.uiState.value.anchoredProgress, 0.001f)

        // Pure visible page index helper checks
        assertNull(
            computeVisibleReaderPageIndex(
                visibleItems = emptyList(),
                viewportStartOffset = 0,
                viewportEndOffset = 800,
                canScrollForward = false,
                pageCount = 3,
            ),
        )
        assertEquals(
            1,
            computeVisibleReaderPageIndex(
                visibleItems = listOf(
                    VisiblePageItemBounds(index = 0, offset = -600, size = 700),
                    VisiblePageItemBounds(index = 1, offset = 100, size = 700),
                ),
                viewportStartOffset = 0,
                viewportEndOffset = 800,
                canScrollForward = true,
                pageCount = 3,
            ),
        )
        assertEquals(
            2,
            computeVisibleReaderPageIndex(
                visibleItems = listOf(
                    VisiblePageItemBounds(index = 1, offset = -200, size = 700),
                    VisiblePageItemBounds(index = 2, offset = 500, size = 200),
                    VisiblePageItemBounds(index = 3, offset = 700, size = 100),
                ),
                viewportStartOffset = 0,
                viewportEndOffset = 800,
                canScrollForward = false,
                pageCount = 3,
            ),
        )
    }

    @Test
    fun configBucketSwitch_preservesPerBucketFormattingAndExactCharOffsetReanchor() = runTest(testDispatcher) {
        val htmlFile = File(tempDir, "foldable_article.html").apply {
            val body = (1..80).joinToString("") { idx ->
                "<p>Paragraph $idx alpha beta gamma delta epsilon zeta eta theta iota kappa lambda mu nu xi omicron.</p>"
            }
            writeText("<html><body><h1>Foldable Test</h1>$body</body></html>")
        }
        val doc = ReaderDocumentEntity(
            id = "fold_doc_1",
            kind = DocumentKinds.ARTICLE,
            location = DocumentLocations.LATER,
            title = "Foldable Test",
            isDownloaded = true,
            localContentPath = htmlFile.absolutePath,
        )
        val prefs = InMemoryAppPreferences()
        val harness = createHarness(
            initialDocs = listOf(doc),
            preferences = prefs,
        )
        advanceUntilIdle()

        harness.viewModel.openDocument(doc)
        advanceUntilIdle()

        // 1. Start in COMPACT_PORTRAIT (Kompakt 480x720 @ 1.5x = 320x480dp)
        harness.viewModel.paginateReaderViewport(480, 720, 1.5f, 1.5f, 84)
        advanceUntilIdle()
        assertEquals(DisplayConfigBucket.COMPACT_PORTRAIT, harness.viewModel.uiState.value.activeConfigBucket)
        assertFalse(harness.viewModel.uiState.value.isEffectiveDualPane)

        // Customize COMPACT_PORTRAIT font size and global font family
        harness.viewModel.setFontSizeSp(20)
        harness.viewModel.setFontFamily(ReaderFontFamily.SANS)
        advanceUntilIdle()
        assertEquals(20, prefs.formattingFor(DisplayConfigBucket.COMPACT_PORTRAIT).fontSizeSp)
        assertEquals(17, prefs.formattingFor(DisplayConfigBucket.EXPANDED_LANDSCAPE).fontSizeSp)
        assertEquals(ReaderFontFamily.SANS, prefs.formattingFor(DisplayConfigBucket.EXPANDED_LANDSCAPE).fontFamily)

        // Advance to page 3 and record its exact startCharOffset
        harness.viewModel.goToReaderPage(3)
        advanceUntilIdle()
        val compactPaginated = harness.viewModel.uiState.value.paginatedDocument!!
        val anchoredChar = compactPaginated.pages[3].startCharOffset
        assertTrue(anchoredChar > 0)

        // 2. Unfold into EXPANDED_LANDSCAPE (1680x1340 @ 2.0x = 840x670dp) -> dual pane active
        harness.viewModel.paginateReaderViewport(
            viewportWidthPx = 1680,
            viewportHeightPx = 1340,
            density = 2f,
            scaledDensity = 2f,
            footerReservePx = 84,
            cutoutInsets = DisplayCutoutInsets(topPx = 40),
        )
        advanceUntilIdle()
        val expandedState = harness.viewModel.uiState.value
        assertEquals(DisplayConfigBucket.EXPANDED_LANDSCAPE, expandedState.activeConfigBucket)
        assertTrue(expandedState.isEffectiveDualPane)
        assertEquals(17, expandedState.formatting.fontSizeSp)
        assertEquals(ReaderFontFamily.SANS, expandedState.formatting.fontFamily)

        val expandedPaginated = expandedState.paginatedDocument!!
        assertTrue(expandedPaginated.layoutMetrics.dualPane)
        // Current reader page must be even-aligned and the spread must contain anchoredChar
        assertEquals(0, expandedState.currentReaderPage % 2)
        val spreadStart = expandedPaginated.pages[expandedState.currentReaderPage].startCharOffset
        val spreadEnd = expandedPaginated.pages[
            minOf(expandedState.currentReaderPage + 1, expandedPaginated.pages.lastIndex)
        ].endCharOffset
        assertTrue(
            "Expected anchoredChar ($anchoredChar) in [$spreadStart, $spreadEnd]",
            anchoredChar in spreadStart..spreadEnd,
        )

        // 3. Dual-pane stepping moves by 2 pages and snaps to even spread starts
        val beforeNext = expandedState.currentReaderPage
        harness.viewModel.nextReaderPage()
        advanceUntilIdle()
        val afterNext = harness.viewModel.uiState.value.currentReaderPage
        if (expandedPaginated.pageCount > beforeNext + 2) {
            assertEquals(beforeNext + 2, afterNext)
        }
        harness.viewModel.prevReaderPage()
        advanceUntilIdle()
        assertEquals(beforeNext, harness.viewModel.uiState.value.currentReaderPage)

        // 4. Jump to final spread: even if final page is on the right pane, progress reaches 1.0f
        val lastSpreadStart = ((expandedPaginated.pageCount - 1) / 2) * 2
        harness.viewModel.goToReaderPage(expandedPaginated.pageCount - 1)
        advanceUntilIdle()
        assertEquals(lastSpreadStart, harness.viewModel.uiState.value.currentReaderPage)
        assertEquals(1f, harness.viewModel.uiState.value.anchoredProgress, 0.0001f)

        // Stepping past last spread is a no-op
        harness.viewModel.nextReaderPage()
        advanceUntilIdle()
        assertEquals(lastSpreadStart, harness.viewModel.uiState.value.currentReaderPage)

        // 5. Turning off dualPane in EXPANDED_LANDSCAPE disables isEffectiveDualPane
        harness.viewModel.setDualPane(false)
        advanceUntilIdle()
        assertFalse(harness.viewModel.uiState.value.isEffectiveDualPane)
        assertFalse(prefs.formattingFor(DisplayConfigBucket.EXPANDED_LANDSCAPE).dualPane)
    }

    @Test
    fun nonEInkPaginationAndNonEInkModeToggle_updatesDualPaneLayoutMetricsAndStepping() = runTest(testDispatcher) {
        val htmlFile = File(tempDir, "toggle_pagination.html").apply {
            val body = (1..90).joinToString("") { idx ->
                "<p>Paragraph $idx alpha beta gamma delta epsilon zeta eta theta iota kappa lambda.</p>"
            }
            writeText("<html><body><h1>Toggle Test</h1>$body</body></html>")
        }
        val doc = ReaderDocumentEntity(
            id = "toggle_doc_1",
            kind = DocumentKinds.ARTICLE,
            location = DocumentLocations.LATER,
            title = "Toggle Test",
            isDownloaded = true,
            localContentPath = htmlFile.absolutePath,
        )
        val prefs = InMemoryAppPreferences().apply {
            setNonEInkMode(true)
        }
        val harness = createHarness(
            initialDocs = listOf(doc),
            preferences = prefs,
        )
        advanceUntilIdle()

        harness.viewModel.openDocument(doc)
        advanceUntilIdle()

        // EXPANDED_LANDSCAPE with nonEInkMode=true & paginationEnabled=false -> single-pane scroll metrics
        harness.viewModel.paginateReaderViewport(1680, 1340, 2f, 2f, 84)
        advanceUntilIdle()
        assertEquals(DisplayConfigBucket.EXPANDED_LANDSCAPE, harness.viewModel.uiState.value.activeConfigBucket)
        assertTrue(harness.viewModel.uiState.value.formatting.dualPane)
        assertFalse(harness.viewModel.uiState.value.isEffectiveDualPane)
        assertFalse(harness.viewModel.uiState.value.paginatedDocument!!.layoutMetrics.dualPane)

        // Stepping in single-pane mode moves by 1
        harness.viewModel.nextReaderPage()
        advanceUntilIdle()
        assertEquals(1, harness.viewModel.uiState.value.currentReaderPage)

        // Enabling pagination in EXPANDED_LANDSCAPE immediately repaginates into dual-pane
        harness.viewModel.setReaderPaginationEnabled(true)
        advanceUntilIdle()
        assertTrue(harness.viewModel.uiState.value.isEffectiveDualPane)
        assertTrue(harness.viewModel.uiState.value.paginatedDocument!!.layoutMetrics.dualPane)
        assertEquals(0, harness.viewModel.uiState.value.currentReaderPage % 2)
        val dualStart = harness.viewModel.uiState.value.currentReaderPage
        if (harness.viewModel.uiState.value.paginatedDocument!!.pageCount > dualStart + 2) {
            harness.viewModel.nextReaderPage()
            advanceUntilIdle()
            assertEquals(dualStart + 2, harness.viewModel.uiState.value.currentReaderPage)
        }

        // Disabling pagination flips layoutMetrics.dualPane back to false and steps by 1
        harness.viewModel.setReaderPaginationEnabled(false)
        advanceUntilIdle()
        assertFalse(harness.viewModel.uiState.value.isEffectiveDualPane)
        assertFalse(harness.viewModel.uiState.value.paginatedDocument!!.layoutMetrics.dualPane)
        val beforeSingleStep = harness.viewModel.uiState.value.currentReaderPage
        harness.viewModel.nextReaderPage()
        advanceUntilIdle()
        assertEquals(beforeSingleStep + 1, harness.viewModel.uiState.value.currentReaderPage)

        // Disabling nonEInkMode while paginationEnabled=false immediately activates dual-pane layoutMetrics
        harness.viewModel.setNonEInkMode(false)
        advanceUntilIdle()
        assertTrue(harness.viewModel.uiState.value.isEffectiveDualPane)
        assertTrue(harness.viewModel.uiState.value.paginatedDocument!!.layoutMetrics.dualPane)
    }

    @Test
    fun openWithSavedProgressIntoDualPane_andFoldBackFromOddFinalSpread_preservesAlignmentAndAnchor() = runTest(testDispatcher) {
        val htmlFile = File(tempDir, "saved_progress_dual.html").apply {
            val body = (1..75).joinToString("") { idx ->
                "<p>Paragraph $idx alpha beta gamma delta epsilon zeta eta theta iota kappa lambda mu nu.</p>"
            }
            writeText("<html><body><h1>Saved Progress Dual</h1>$body</body></html>")
        }
        val doc = ReaderDocumentEntity(
            id = "saved_prog_dual_1",
            kind = DocumentKinds.ARTICLE,
            location = DocumentLocations.LATER,
            title = "Saved Progress Dual",
            isDownloaded = true,
            localContentPath = htmlFile.absolutePath,
            readingProgress = 0.55f,
        )
        val harness = createHarness(
            initialDocs = listOf(doc),
        )
        advanceUntilIdle()

        // Open directly into EXPANDED_LANDSCAPE (anchoredCharOffset == null)
        harness.viewModel.openDocument(doc)
        advanceUntilIdle()
        harness.viewModel.paginateReaderViewport(1680, 1340, 2f, 2f, 84)
        advanceUntilIdle()

        val initialState = harness.viewModel.uiState.value
        assertTrue(initialState.isEffectiveDualPane)
        assertTrue(initialState.currentReaderPage > 0)
        assertEquals(0, initialState.currentReaderPage % 2)

        // Find a font size that yields an odd pageCount >= 3 so the final spread has no right page
        var dualPaginated = initialState.paginatedDocument!!
        for (candidateSize in listOf(14, 16, 18, 20, 22, 24, 26)) {
            if (dualPaginated.pageCount >= 3 && dualPaginated.pageCount % 2 == 1) break
            harness.viewModel.setFontSizeSp(candidateSize)
            advanceUntilIdle()
            harness.viewModel.paginateReaderViewport(1680, 1340, 2f, 2f, 84)
            advanceUntilIdle()
            dualPaginated = harness.viewModel.uiState.value.paginatedDocument!!
        }
        assertTrue("Expected odd dual-pane pageCount >= 3, got ${dualPaginated.pageCount}", dualPaginated.pageCount >= 3 && dualPaginated.pageCount % 2 == 1)

        val lastSpreadStart = dualPaginated.pageCount - 1
        harness.viewModel.goToReaderPage(lastSpreadStart)
        advanceUntilIdle()
        assertEquals(lastSpreadStart, harness.viewModel.uiState.value.currentReaderPage)
        assertEquals(1f, harness.viewModel.uiState.value.anchoredProgress, 0.0001f)
        val expectedAnchorChar = dualPaginated.pages[lastSpreadStart].startCharOffset

        // Fold back into COMPACT_PORTRAIT from the odd final spread
        harness.viewModel.paginateReaderViewport(480, 720, 1.5f, 1.5f, 84)
        advanceUntilIdle()
        val foldedState = harness.viewModel.uiState.value
        assertFalse(foldedState.isEffectiveDualPane)
        val foldedPaginated = foldedState.paginatedDocument!!
        assertFalse(foldedPaginated.layoutMetrics.dualPane)
        val landedPage = foldedPaginated.pages[foldedState.currentReaderPage]
        assertTrue(
            "Expected expectedAnchorChar ($expectedAnchorChar) in [${landedPage.startCharOffset}, ${landedPage.endCharOffset}]",
            expectedAnchorChar in landedPage.startCharOffset..landedPage.endCharOffset,
        )
    }

    @Test
    fun dualPaneSpreadTurn_updatesReadingCharsPerMinute() = runTest {
        val htmlFile = File(tempDir, "dual_pace.html").apply {
            val paras = (1..40).joinToString("") { idx ->
                "<p>Paragraph $idx with enough readable prose to span multiple dual pane spreads cleanly across pages.</p>"
            }
            writeText("<html><body>$paras</body></html>")
        }
        val doc = ReaderDocumentEntity(
            id = "dual_pace_doc",
            kind = DocumentKinds.ARTICLE,
            location = DocumentLocations.LATER,
            title = "Dual Pace",
            isDownloaded = true,
            localContentPath = htmlFile.absolutePath,
        )
        var now = DEFAULT_TEST_NOW_MS
        val prefs = InMemoryAppPreferences()
        val initialCpm = prefs.readingCharsPerMinute(HomeTabKey.LATER)
        val harness = createHarness(
            initialDocs = listOf(doc),
            nowMs = { now },
            preferences = prefs,
        )
        advanceUntilIdle()

        harness.viewModel.openDocument(doc)
        advanceUntilIdle()
        harness.viewModel.paginateReaderViewport(1680, 1340, 2f, 2f, 84)
        advanceUntilIdle()

        val stateBefore = harness.viewModel.uiState.value
        assertTrue(stateBefore.isEffectiveDualPane)
        assertTrue((stateBefore.paginatedDocument?.pageCount ?: 0) >= 4)

        // Dwell 35 seconds on spread 0..1 then flip to spread 2..3
        now += 35_000L
        harness.viewModel.nextReaderPage()
        advanceUntilIdle()

        assertEquals(2, harness.viewModel.uiState.value.currentReaderPage)
        assertTrue(
            "Expected dual-pane spread turn to update readingCharsPerMinute (was $initialCpm)",
            prefs.readingCharsPerMinute(HomeTabKey.LATER) != initialCpm,
        )
    }

    @Test
    fun screenWakeWhileInBackground_doesNotResumeBookSessionUntilForegroundReturn() = runTest {
        val epubFile = File(tempDir, "bg_wake_book.epub").apply {
            writeBytes(buildMinimalEpubBytes())
        }
        val book = ReaderDocumentEntity(
            id = "bg_wake_book",
            kind = DocumentKinds.BOOK,
            location = DocumentLocations.LATER,
            title = "BG Wake Book",
            remoteBookId = "rw_book_bg_1",
            isDownloaded = true,
            localContentPath = epubFile.absolutePath,
            readingProgress = 0.2f,
        )
        var now = DEFAULT_TEST_NOW_MS
        val tracker = ReadingSessionTracker(nowMs = { now })
        val harness = createHarness(
            initialDocs = listOf(book),
            nowMs = { now },
            sessionTracker = tracker,
        )
        advanceUntilIdle()

        harness.viewModel.openDocument(book)
        advanceUntilIdle()

        // Active reading for 2 minutes
        now += 120_000L
        // Screen off + activity stopped (background)
        harness.viewModel.onScreenInteractiveChanged(false)
        harness.viewModel.onBackgroundStop()
        assertTrue(tracker.hasPausedSession)

        // Lock-screen notification wakes screen while app is STILL in background (3 minutes later)
        now += 180_000L
        harness.viewModel.onScreenInteractiveChanged(true)
        assertTrue(
            "Screen wake while backgrounded must NOT resume the paused book session",
            tracker.hasPausedSession,
        )

        // User returns to foreground 1 minute later: session resumes without crediting the 4m screen-off/lock time
        now += 60_000L
        harness.viewModel.onForegroundStart()
        assertFalse(tracker.hasPausedSession)

        // Read another 60s and close session
        now += 60_000L
        val completed = tracker.closeSession(0.3f)
        assertNotNull(completed)
        assertEquals(180, completed!!.durationSeconds)
    }

    @Test
    fun paginateReaderViewport_deduplicatesIdenticalRequests() = runTest {
        val htmlFile = File(tempDir, "dedup_pag.html").apply {
            writeText("<html><body><p>Hello deduplication world across a simple paragraph.</p></body></html>")
        }
        val doc = ReaderDocumentEntity(
            id = "dedup_pag_doc",
            kind = DocumentKinds.ARTICLE,
            location = DocumentLocations.LATER,
            title = "Dedup Pag",
            isDownloaded = true,
            localContentPath = htmlFile.absolutePath,
        )
        val recordingMeasurer = com.epod.reader.testutil.RecordingParagraphMeasurer()
        val accountStore = InMemoryAccountStore.readwiseLegacy("tok")
        val prefs = InMemoryAppPreferences()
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
            documentDao = InMemoryReaderDocumentDao(listOf(doc.copy(tabSlot = TabSlot.LATER.name))),
            outboxDao = InMemoryOutboxDao(),
            preferences = prefs,
            networkMonitor = FakeNetworkMonitor(NetworkState(isConnected = true, isUnmeteredWifi = true)),
            backendRegistry = backendRegistry,
            nowMs = { DEFAULT_TEST_NOW_MS },
        )
        val vm = ReaderViewModel(
            accountStore = accountStore,
            backendRegistry = backendRegistry,
            outboxDao = syncHarness.outboxDao,
            preferences = prefs,
            documentDao = syncHarness.documentDao,
            syncCoordinator = syncHarness.syncCoordinator,
            downloadManager = syncHarness.downloadManager,
            artworkRepository = syncHarness.artworkRepository,
            sessionTracker = syncHarness.sessionTracker,
            pageLayoutEngine = PageLayoutEngine(measurer = recordingMeasurer),
            ioDispatcher = testDispatcher,
            defaultDispatcher = testDispatcher,
            nowMs = { DEFAULT_TEST_NOW_MS },
        )
        advanceUntilIdle()

        vm.openDocument(doc)
        advanceUntilIdle()

        vm.paginateReaderViewport(480, 720, 1.5f, 1.5f, 84)
        // Call again immediately with identical parameters while in-flight
        vm.paginateReaderViewport(480, 720, 1.5f, 1.5f, 84)
        advanceUntilIdle()
        val afterFirst = recordingMeasurer.callCount
        assertTrue(afterFirst > 0)

        // Calling again after completion with identical parameters must be a no-op
        vm.paginateReaderViewport(480, 720, 1.5f, 1.5f, 84)
        advanceUntilIdle()
        assertEquals(afterFirst, recordingMeasurer.callCount)
    }

    @Test
    fun onScrollReaderPageVisible_isIdempotentAndSkipsPaceOnBackwardScroll() = runTest(testDispatcher) {
        val htmlFile = File(tempDir, "scroll_visible_test.html").apply {
            val paras = (1..40).joinToString("") { idx ->
                "<p>Scroll paragraph $idx alpha beta gamma delta epsilon zeta eta theta iota kappa lambda.</p>"
            }
            writeText("<html><body>$paras</body></html>")
        }
        val doc = ReaderDocumentEntity(
            id = "scroll_vis_doc",
            kind = DocumentKinds.ARTICLE,
            location = DocumentLocations.LATER,
            title = "Scroll Visible",
            isDownloaded = true,
            localContentPath = htmlFile.absolutePath,
        )
        var now = DEFAULT_TEST_NOW_MS
        val prefs = InMemoryAppPreferences(nonEInkMode = true)
        val initialCpm = prefs.readingCharsPerMinute(HomeTabKey.LATER)
        val harness = createHarness(
            initialDocs = listOf(doc),
            nowMs = { now },
            preferences = prefs,
        )
        advanceUntilIdle()

        harness.viewModel.openDocument(doc)
        advanceUntilIdle()
        harness.viewModel.paginateReaderViewport(480, 720, 1.5f, 1.5f, 84)
        advanceUntilIdle()

        val pageCount = harness.viewModel.uiState.value.paginatedDocument!!.pageCount
        assertTrue(pageCount >= 3)
        assertEquals(0, harness.viewModel.uiState.value.currentReaderPage)

        // Idempotent call for already-active page 0 must not record pace or alter state
        now += 35_000L
        harness.viewModel.onScrollReaderPageVisible(0)
        advanceUntilIdle()
        assertEquals(0, harness.viewModel.uiState.value.currentReaderPage)
        assertEquals(initialCpm, prefs.readingCharsPerMinute(HomeTabKey.LATER), 0.001f)

        // Forward scroll (0 -> 1) updates page and readingCharsPerMinute
        now += 35_000L
        harness.viewModel.onScrollReaderPageVisible(1)
        advanceUntilIdle()
        assertEquals(1, harness.viewModel.uiState.value.currentReaderPage)
        val cpmAfterForward = prefs.readingCharsPerMinute(HomeTabKey.LATER)
        assertTrue("Expected forward scroll to update CPM", cpmAfterForward != initialCpm)

        // Backward scroll (1 -> 0) updates page & anchoredProgress without recording a pace sample
        now += 35_000L
        harness.viewModel.onScrollReaderPageVisible(0)
        advanceUntilIdle()
        val expectedPage0Progress = harness.viewModel.uiState.value.paginatedDocument!!.progressForPage(0)
        assertEquals(0, harness.viewModel.uiState.value.currentReaderPage)
        assertEquals(expectedPage0Progress, harness.viewModel.uiState.value.anchoredProgress, 0.0001f)
        assertEquals(cpmAfterForward, prefs.readingCharsPerMinute(HomeTabKey.LATER), 0.001f)
    }

    @Test
    fun feedUnseenScrolledPastIdsToMark_handlesBoundsSeenAndSessionSeen() {
        val docs = listOf(
            ReaderDocumentEntity(
                id = "u1",
                kind = DocumentKinds.ARTICLE,
                location = DocumentLocations.FEED,
                title = "Unseen 1",
                isSeen = false,
            ),
            ReaderDocumentEntity(
                id = "s2",
                kind = DocumentKinds.ARTICLE,
                location = DocumentLocations.FEED,
                title = "Already Seen 2",
                isSeen = true,
            ),
            ReaderDocumentEntity(
                id = "ss3",
                kind = DocumentKinds.ARTICLE,
                location = DocumentLocations.FEED,
                title = "Session Seen 3",
                isSeen = false,
            ),
            ReaderDocumentEntity(
                id = "u4",
                kind = DocumentKinds.ARTICLE,
                location = DocumentLocations.FEED,
                title = "Unseen 4",
                isSeen = false,
            ),
        )

        assertEquals(
            emptyList<String>(),
            HomePaginationHelper.feedUnseenScrolledPastIdsToMark(
                items = emptyList(),
                firstVisibleItemIndex = 2,
                sessionSeenIds = emptySet(),
            ),
        )
        assertEquals(
            emptyList<String>(),
            HomePaginationHelper.feedUnseenScrolledPastIdsToMark(
                items = docs,
                firstVisibleItemIndex = 0,
                sessionSeenIds = emptySet(),
            ),
        )
        assertEquals(
            emptyList<String>(),
            HomePaginationHelper.feedUnseenScrolledPastIdsToMark(
                items = docs,
                firstVisibleItemIndex = -1,
                sessionSeenIds = emptySet(),
            ),
        )
        assertEquals(
            listOf("u1"),
            HomePaginationHelper.feedUnseenScrolledPastIdsToMark(
                items = docs,
                firstVisibleItemIndex = 3,
                sessionSeenIds = setOf("ss3"),
            ),
        )
        assertEquals(
            listOf("u1", "u4"),
            HomePaginationHelper.feedUnseenScrolledPastIdsToMark(
                items = docs,
                firstVisibleItemIndex = 99,
                sessionSeenIds = setOf("ss3"),
            ),
        )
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
        harness.documentDao.updateSeenStateBatch(listOf("f_rev_1"), isSeen = false)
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
            override suspend fun updateSeenStateBatch(ids: List<String>, isSeen: Boolean) {
                if (shouldFailSeenWrite && isSeen) {
                    throw IllegalStateException("Simulated DB failure")
                }
                super.updateSeenStateBatch(ids, isSeen)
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
    fun pageTurnProgress_throttlesDbCheckpointsTo15sAndDefersHomeShelfUpdatesUntilReaderCloses() = runTest(testDispatcher) {
        val htmlContent = "<html><body>" + (1..40).joinToString("") { "<p>${"word ".repeat(80)}</p>" } + "</body></html>"
        val laterBackend = FakeLaterBackend(
            laterDocs = listOf(
                testNormalizedDocument(
                    remoteId = "later_1",
                    tabSlot = TabSlot.LATER,
                    location = NormalizedArticleLocation.LATER,
                    title = "Reading Later",
                    htmlContent = htmlContent,
                ),
            ),
        )
        val docs = listOf(
            ReaderDocumentEntity(
                id = "later_0",
                kind = DocumentKinds.ARTICLE,
                location = DocumentLocations.LATER,
                title = "Top Later",
                addedAtMs = 2_000L,
                sortTimestampMs = 2_000L,
            ),
            ReaderDocumentEntity(
                id = "later_1",
                kind = DocumentKinds.ARTICLE,
                location = DocumentLocations.LATER,
                title = "Reading Later",
                addedAtMs = 1_000L,
                sortTimestampMs = 1_000L,
            ),
        )
        var now = 10_000L
        val harness = createHarness(
            laterBackend = laterBackend,
            initialDocs = docs,
            nowMs = { now },
        )
        advanceUntilIdle()

        val initialLaterShelfRef = harness.viewModel.uiState.value.laterArticles
        assertEquals(listOf("later_0", "later_1"), initialLaterShelfRef.map { it.id })

        harness.viewModel.openDocument(docs[1])
        advanceUntilIdle()
        harness.viewModel.paginateReaderViewport(480, 800, 1.5f, 1.5f, 84)
        advanceUntilIdle()
        assertTrue(harness.viewModel.uiState.value.paginatedDocument!!.pageCount >= 3)

        val shelfWhileOpenBeforeTurn = harness.viewModel.uiState.value.laterArticles
        now = 25_000L
        harness.viewModel.nextReaderPage()
        // In-memory anchoredProgress updates immediately on page turn
        assertTrue(harness.viewModel.uiState.value.anchoredProgress > 0f)

        // At 5,000 ms (< 15,000 ms), Room DB has NOT been written yet
        advanceTimeBy(5_000L)
        assertEquals(0f, harness.documentDao.getById("later_1")!!.readingProgress, 0.0001f)

        // At 15,000 ms, Room DB checkpoint fires, yet Home shelf list inside Reader is deferred (zero copy)
        advanceTimeBy(10_500L)
        advanceUntilIdle()
        assertTrue(harness.documentDao.getById("later_1")!!.readingProgress > 0f)
        org.junit.Assert.assertSame(
            "Home shelf list must not be re-copied while inside Reader on progress-only checkpoint",
            shelfWhileOpenBeforeTurn,
            harness.viewModel.uiState.value.laterArticles,
        )

        // Closing Reader applies the deferred shelf snapshot (promoting later_1 to index 0)
        harness.viewModel.closeReaderToHome()
        advanceUntilIdle()
        assertEquals(listOf("later_1", "later_0"), harness.viewModel.uiState.value.laterArticles.map { it.id })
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
    fun readingFontScope_resolvesPerHomeTabKeyIndependentlyOfUiFont() = runTest(testDispatcher) {
        val feedUnseen = ReaderDocumentEntity(
            id = "feed_unseen",
            kind = DocumentKinds.ARTICLE,
            location = DocumentLocations.FEED,
            title = "Feed Unseen",
            isSeen = false,
            isDownloaded = true,
            localContentPath = File(tempDir, "fu.html").apply { writeText("<p>Feed unseen</p>") }.absolutePath,
        )
        val feedSeen = ReaderDocumentEntity(
            id = "feed_seen",
            kind = DocumentKinds.ARTICLE,
            location = DocumentLocations.FEED,
            title = "Feed Seen",
            isSeen = true,
            isDownloaded = true,
            localContentPath = File(tempDir, "fs.html").apply { writeText("<p>Feed seen</p>") }.absolutePath,
        )
        val laterDoc = ReaderDocumentEntity(
            id = "later_doc",
            kind = DocumentKinds.ARTICLE,
            location = DocumentLocations.LATER,
            title = "Later",
            isDownloaded = true,
            localContentPath = File(tempDir, "later.html").apply { writeText("<p>Later</p>") }.absolutePath,
        )
        val archiveDoc = ReaderDocumentEntity(
            id = "archive_doc",
            kind = DocumentKinds.ARTICLE,
            location = DocumentLocations.ARCHIVE,
            title = "Archive",
            isDownloaded = true,
            localContentPath = File(tempDir, "archive.html").apply { writeText("<p>Archive</p>") }.absolutePath,
        )
        val bookDoc = ReaderDocumentEntity(
            id = "book_doc",
            kind = DocumentKinds.BOOK,
            location = DocumentLocations.LATER,
            title = "Book",
            isDownloaded = true,
            localContentPath = File(tempDir, "book.epub").apply { writeBytes(buildMinimalEpubBytes()) }.absolutePath,
        )

        val prefs = InMemoryAppPreferences()
        prefs.setUiFontSelection(EInkFontSelection("fira_sans", EInkFontWeight.MEDIUM))
        prefs.setReadingFontSelection(HomeTabKey.FEED, EInkFontSelection("bitter", EInkFontWeight.MEDIUM))
        prefs.setReadingFontSelection(HomeTabKey.LATER, EInkFontSelection("atkinson_hyperlegible", EInkFontWeight.REGULAR))
        prefs.setReadingFontSelection(HomeTabKey.BOOKS, EInkFontSelection("literata", EInkFontWeight.MEDIUM))

        val harness = createHarness(
            initialDocs = listOf(feedUnseen, feedSeen, laterDoc, archiveDoc, bookDoc),
            preferences = prefs,
        )
        advanceUntilIdle()

        assertEquals(EInkFontSelection("fira_sans", EInkFontWeight.MEDIUM), harness.viewModel.uiState.value.uiFontSelection)

        harness.viewModel.openDocument(feedUnseen)
        advanceUntilIdle()
        assertEquals(HomeTabKey.FEED, harness.viewModel.uiState.value.activeReadingTabKey)
        assertEquals("bitter", harness.viewModel.uiState.value.formatting.fontId)
        assertEquals(EInkFontWeight.MEDIUM, harness.viewModel.uiState.value.formatting.fontWeight)

        harness.viewModel.openDocument(feedSeen)
        advanceUntilIdle()
        assertEquals(HomeTabKey.FEED, harness.viewModel.uiState.value.activeReadingTabKey)
        assertEquals("bitter", harness.viewModel.uiState.value.formatting.fontId)

        harness.viewModel.openDocument(laterDoc)
        advanceUntilIdle()
        assertEquals(HomeTabKey.LATER, harness.viewModel.uiState.value.activeReadingTabKey)
        assertEquals("atkinson_hyperlegible", harness.viewModel.uiState.value.formatting.fontId)
        assertEquals(EInkFontWeight.REGULAR, harness.viewModel.uiState.value.formatting.fontWeight)

        harness.viewModel.openDocument(archiveDoc)
        advanceUntilIdle()
        assertEquals(HomeTabKey.LATER, harness.viewModel.uiState.value.activeReadingTabKey)
        assertEquals("atkinson_hyperlegible", harness.viewModel.uiState.value.formatting.fontId)

        harness.viewModel.openDocument(bookDoc)
        advanceUntilIdle()
        assertEquals(HomeTabKey.BOOKS, harness.viewModel.uiState.value.activeReadingTabKey)
        assertEquals("literata", harness.viewModel.uiState.value.formatting.fontId)
        assertEquals(EInkFontWeight.MEDIUM, harness.viewModel.uiState.value.formatting.fontWeight)

        // Changing UI font leaves active book reading formatting intact
        harness.viewModel.setUiFontSelection(EInkFontSelection("hack", EInkFontWeight.REGULAR))
        advanceUntilIdle()
        assertEquals(EInkFontSelection("hack", EInkFontWeight.REGULAR), harness.viewModel.uiState.value.uiFontSelection)
        assertEquals("literata", harness.viewModel.uiState.value.formatting.fontId)
        assertEquals(EInkFontWeight.MEDIUM, harness.viewModel.uiState.value.formatting.fontWeight)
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
    fun customFontStore_warmRescanErrorAndClearUpdateStateFormattingAndRepaginate() = runTest(testDispatcher) {
        val customCacheDir = File(tempDir, "custom_fonts_cache").apply { mkdirs() }
        val fontFile = File(customCacheDir, "CustomSerif.ttf").apply {
            writeBytes(buildMinimalSfntBytes("Reader Custom Serif"))
        }
        val sniffed = OpenTypeTableSniffer.sniff(fontFile)!!
        File(customCacheDir, "manifest.tsv").writeText(
            "${sniffed.file.name}\t${sniffed.familyName}\t${sniffed.subfamilyName}\t${sniffed.category.storageKey}\t${sniffed.usWeightClass}\t${sniffed.isItalic}\t${sniffed.isVariableWght}\t\t\n",
        )
        val customPrefs = EphemeralMemorySharedPreferences().apply {
            edit()
                .putString(CustomFontStore.KEY_FOLDER_URI, "content://tree/reader_fonts")
                .putString(CustomFontStore.KEY_FOLDER_NAME, "ReaderFonts")
                .putLong(CustomFontStore.KEY_GENERATION, 1L)
                .apply()
        }
        val customFontStore = CustomFontStore(
            context = ContextWrapper(null),
            ioDispatcher = testDispatcher,
            fontCacheDir = customCacheDir,
            prefs = customPrefs,
        )
        val feedDoc = ReaderDocumentEntity(
            id = "feed_custom_font",
            kind = DocumentKinds.ARTICLE,
            location = DocumentLocations.FEED,
            title = "Custom Font Doc",
            isDownloaded = true,
            localContentPath = File(tempDir, "custom_font_doc.html").apply {
                writeText("<p>Paragraph one for custom font repagination check.</p>")
            }.absolutePath,
        )
        val harness = createHarness(
            initialDocs = listOf(feedDoc),
            customFontStore = customFontStore,
        )
        advanceUntilIdle()

        customFontStore.warmFromCache()
        advanceUntilIdle()

        val warmed = harness.viewModel.uiState.value
        assertEquals(1, warmed.userFonts.size)
        val userFontId = warmed.userFonts.single().id
        assertEquals("ReaderFonts", warmed.customFontFolderName)
        assertEquals(1L, warmed.customFontGeneration)

        harness.viewModel.openDocument(feedDoc)
        advanceUntilIdle()
        harness.viewModel.setReadingFontSelection(HomeTabKey.FEED, EInkFontSelection(userFontId, EInkFontWeight.REGULAR))
        harness.viewModel.paginateReaderViewport(480, 800, 1.5f, 1.5f, 56)
        advanceUntilIdle()

        val withUserFont = harness.viewModel.uiState.value
        assertEquals(userFontId, withUserFont.formatting.fontId)
        assertEquals(1L, withUserFont.formatting.customFontGeneration)
        val initialPaginated = withUserFont.paginatedDocument
        assertNotNull(initialPaginated)

        // Rescan on stub ContentResolver fails root query -> preserves cached user font & folder name
        harness.viewModel.rescanCustomFontFolder()
        advanceUntilIdle()
        val afterFailedRescan = harness.viewModel.uiState.value
        assertFalse(afterFailedRescan.isScanningCustomFonts)
        assertEquals(1, afterFailedRescan.userFonts.size)
        assertEquals("ReaderFonts", afterFailedRescan.customFontFolderName)
        assertEquals(userFontId, afterFailedRescan.formatting.fontId)

        // Clearing folder empties userFonts, bumps generation, falls back formatting fontId, and repaginates
        harness.viewModel.clearCustomFontFolder()
        advanceUntilIdle()
        val afterClear = harness.viewModel.uiState.value
        assertTrue(afterClear.userFonts.isEmpty())
        assertNull(afterClear.customFontFolderName)
        assertEquals(2L, afterClear.customFontGeneration)
        assertEquals(EInkFontCatalog.DEFAULT_READING_FONT_ID, afterClear.formatting.fontId)
        assertEquals(2L, afterClear.formatting.customFontGeneration)
        assertNotNull(afterClear.paginatedDocument)
        assertFalse(afterClear.paginatedDocument === initialPaginated)
    }

    @Test
    fun setReadingFontSelection_updatesFormattingClamps400OnlyWeightRoutesTabsAndRepaginates() = runTest(testDispatcher) {
        val feedDoc = ReaderDocumentEntity(
            id = "feed_font_setter",
            kind = DocumentKinds.ARTICLE,
            location = DocumentLocations.FEED,
            title = "Feed Font Setter",
            isDownloaded = true,
            localContentPath = File(tempDir, "feed_font_setter.html").apply {
                writeText("<p>Testing direct ViewModel reading font setter.</p>")
            }.absolutePath,
        )
        val harness = createHarness(
            initialDocs = listOf(feedDoc),
        )
        advanceUntilIdle()

        harness.viewModel.openDocument(feedDoc)
        advanceUntilIdle()
        harness.viewModel.paginateReaderViewport(480, 800, 1.5f, 1.5f, 56)
        advanceUntilIdle()

        val initialPaginated = harness.viewModel.uiState.value.paginatedDocument
        assertNotNull(initialPaginated)

        // 1-arg active-tab overload with Medium-supporting font ("bitter")
        val bitterMed = EInkFontSelection("bitter", EInkFontWeight.MEDIUM)
        harness.viewModel.setReadingFontSelection(bitterMed)
        advanceUntilIdle()

        val afterBitter = harness.viewModel.uiState.value
        assertEquals(bitterMed, afterBitter.activeReadingFontSelection)
        assertEquals("bitter", afterBitter.formatting.fontId)
        assertEquals(EInkFontWeight.MEDIUM, afterBitter.formatting.fontWeight)
        assertEquals(bitterMed, harness.preferences.readingFontSelectionsFlow.value[HomeTabKey.FEED])
        assertNotNull(afterBitter.paginatedDocument)
        assertFalse(afterBitter.paginatedDocument === initialPaginated)

        // 400-only font ("pt_serif") with MEDIUM clamps formatting.fontWeight to REGULAR and repaginates
        val afterBitterPaginated = afterBitter.paginatedDocument
        val ptMed = EInkFontSelection("pt_serif", EInkFontWeight.MEDIUM)
        harness.viewModel.setReadingFontSelection(ptMed)
        advanceUntilIdle()

        val afterPt = harness.viewModel.uiState.value
        assertEquals(ptMed, afterPt.activeReadingFontSelection)
        assertEquals("pt_serif", afterPt.formatting.fontId)
        assertEquals(EInkFontWeight.REGULAR, afterPt.formatting.fontWeight)
        assertEquals(ptMed, harness.preferences.readingFontSelectionsFlow.value[HomeTabKey.FEED])
        assertNotNull(afterPt.paginatedDocument)
        assertFalse(afterPt.paginatedDocument === afterBitterPaginated)

        // 2-arg explicit-tab overload updates BOOKS without altering active FEED formatting
        val literataMed = EInkFontSelection("literata", EInkFontWeight.MEDIUM)
        harness.viewModel.setReadingFontSelection(HomeTabKey.BOOKS, literataMed)
        advanceUntilIdle()

        assertEquals(literataMed, harness.preferences.readingFontSelectionsFlow.value[HomeTabKey.BOOKS])
        assertEquals("pt_serif", harness.viewModel.uiState.value.formatting.fontId)
    }

    private fun buildMinimalSfntBytes(familyName: String): ByteArray {
        val nameRecords = listOf(1 to familyName, 2 to "Regular")
        val strBuf = java.io.ByteArrayOutputStream()
        val offsets = nameRecords.map { (_, v) ->
            val b = v.toByteArray(java.nio.charset.StandardCharsets.UTF_16BE)
            val pair = strBuf.size() to b.size
            strBuf.write(b)
            pair
        }
        val nameTable = java.io.ByteArrayOutputStream().apply {
            write(0); write(0)
            write((nameRecords.size ushr 8) and 0xFF); write(nameRecords.size and 0xFF)
            val hdr = 6 + nameRecords.size * 12
            write((hdr ushr 8) and 0xFF); write(hdr and 0xFF)
            nameRecords.forEachIndexed { idx, (id, _) ->
                val (off, len) = offsets[idx]
                write(0); write(3); write(0); write(1); write(0x04); write(0x09)
                write((id ushr 8) and 0xFF); write(id and 0xFF)
                write((len ushr 8) and 0xFF); write(len and 0xFF)
                write((off ushr 8) and 0xFF); write(off and 0xFF)
            }
            write(strBuf.toByteArray())
        }.toByteArray()
        val os2Table = ByteArray(78).apply {
            this[4] = 1; this[5] = 0x90.toByte() // 400
            this[62] = 0; this[63] = 0x40
        }
        val tables = linkedMapOf("name" to nameTable, "OS/2" to os2Table)
        val out = java.io.ByteArrayOutputStream()
        out.write(0x00); out.write(0x01); out.write(0x00); out.write(0x00)
        out.write(0); out.write(tables.size); out.write(0); out.write(16); out.write(0); out.write(0); out.write(0); out.write(0)
        var off = 12 + tables.size * 16
        for ((tag, data) in tables) {
            out.write(tag.toByteArray(java.nio.charset.StandardCharsets.ISO_8859_1))
            out.write(0); out.write(0); out.write(0); out.write(0)
            out.write((off ushr 24) and 0xFF); out.write((off ushr 16) and 0xFF); out.write((off ushr 8) and 0xFF); out.write(off and 0xFF)
            out.write((data.size ushr 24) and 0xFF); out.write((data.size ushr 16) and 0xFF); out.write((data.size ushr 8) and 0xFF); out.write(data.size and 0xFF)
            off += data.size
        }
        for ((_, data) in tables) out.write(data)
        return out.toByteArray()
    }

    private fun buildMinimalEpubBytes(): ByteArray =
        ReaderTestFixtures.minimalEpubBytes(
            title = "Offline Book",
            chapters = listOf("Chapter 1" to "<html><body><p>Downloaded cleanly.</p></body></html>"),
            includeNav = false,
        )

    @Test
    fun booksOrganization_shelvesCountsSortsViewModesSeriesStacksAndDetailsActions() = runTest(testDispatcher) {
        val now = DEFAULT_TEST_NOW_MS
        val epubUrl = "https://s3.example.com/books/wtr_dl.epub"
        val dlBytes = ReaderTestFixtures.minimalEpubBytes(title = "Downloadable Book")
        val booksBackend = FakeBooksBackend(
            books = listOf(
                testNormalizedBook(
                    remoteDocId = "wtr_dl",
                    remoteBookId = "wtr_dl",
                    shelf = NormalizedBookShelf.WANT_TO_READ,
                    title = "Downloadable Book",
                    rawDownloadUrl = epubUrl,
                    remoteUpdatedAtMs = Instant.parse("2026-11-24T12:00:00Z").toEpochMilli(),
                ),
            ),
            rawDownloadUrlByDocId = mutableMapOf("wtr_dl" to epubUrl),
        )
        val assetDownloader = FakeAssetDownloader(
            binaryAssets = mutableMapOf(epubUrl to dlBytes),
        )

        val alpha1 = ReaderDocumentEntity(
            id = "alpha_1",
            kind = DocumentKinds.BOOK,
            location = DocumentLocations.LATER,
            shelf = "want_to_read",
            title = "Alpha One",
            author = "Ada",
            seriesName = "Alpha",
            seriesIndex = 1f,
            readingProgress = 0f,
            addedAtMs = now - 50_000L,
            sortTimestampMs = now - 50_000L,
        )
        val alpha2 = ReaderDocumentEntity(
            id = "alpha_2",
            kind = DocumentKinds.BOOK,
            location = DocumentLocations.LATER,
            shelf = "currently_reading",
            title = "Alpha Two",
            author = "Ada",
            seriesName = "Alpha",
            seriesIndex = 2f,
            readingProgress = 0.40f,
            lastReadAtMs = now - 20_000L,
            addedAtMs = now - 40_000L,
            sortTimestampMs = now - 20_000L,
        )
        val standaloneWtrBooks = (1..7).map { idx ->
            ReaderDocumentEntity(
                id = if (idx == 1) "wtr_dl" else "wtr_$idx",
                kind = DocumentKinds.BOOK,
                location = DocumentLocations.LATER,
                shelf = "want_to_read",
                title = "Beta Book $idx",
                author = "Author $idx",
                readingProgress = 0f,
                addedAtMs = now - (idx * 1_000L),
                sortTimestampMs = now - (idx * 1_000L),
            )
        }
        val dnfBook = ReaderDocumentEntity(
            id = "done_dnf",
            kind = DocumentKinds.BOOK,
            location = DocumentLocations.ARCHIVE,
            shelf = "did_not_finish",
            title = "Stopped Halfway",
            author = "Zed",
            readingProgress = 0.60f,
            lastReadAtMs = now - 5_000L,
            addedAtMs = now - 30_000L,
            sortTimestampMs = now - 5_000L,
        )
        val finishedBook = ReaderDocumentEntity(
            id = "done_fin",
            kind = DocumentKinds.BOOK,
            location = DocumentLocations.ARCHIVE,
            shelf = "finished",
            title = "Completed Classic",
            author = "Zed",
            readingProgress = 1f,
            lastReadAtMs = now - 2_000L,
            addedAtMs = now - 60_000L,
            sortTimestampMs = now - 2_000L,
        )

        val harness = createHarness(
            booksBackend = booksBackend,
            assetDownloader = assetDownloader,
            initialDocs = listOf(alpha1, alpha2, dnfBook, finishedBook) + standaloneWtrBooks,
        )
        advanceUntilIdle()
        harness.viewModel.selectHomeTab(HomeTab.BOOKS)
        advanceUntilIdle()

        val initialState = harness.viewModel.uiState.value
        assertEquals(BookShelfFilter.ACTIVE, initialState.bookShelfFilter)
        assertEquals(BookViewMode.GRID, initialState.bookViewMode)
        assertTrue(initialState.bookPinReadingFirst)
        assertTrue(initialState.bookStackSeries)
        // Visible items: All = 10 (1 Alpha stack + 7 Beta standalone + 2 Done), Active = 8, Done = 2
        assertEquals(10, initialState.bookShelfCounts[BookShelfFilter.ALL])
        assertEquals(8, initialState.bookShelfCounts[BookShelfFilter.ACTIVE])
        assertEquals(2, initialState.bookShelfCounts[BookShelfFilter.DONE])

        // Pin Reading First places Alpha SeriesStack (hasReadingBook=true) at index 0
        val firstItem = initialState.organizedBooks.first() as BookLibraryItem.SeriesStack
        assertEquals("alpha", firstItem.seriesKey)
        assertEquals("alpha_2", firstItem.representativeBook.id)

        // Page 2 of GRID (4/page -> offset 8? 8 items -> pages 0..1). Set page 1 (offset 4), switch to LIST (6/page -> page 0)
        harness.viewModel.setBooksPage(1)
        assertEquals(1, harness.viewModel.uiState.value.booksPage)
        harness.viewModel.selectBookViewMode(BookViewMode.LIST)
        advanceUntilIdle()
        assertEquals(BookViewMode.LIST, harness.viewModel.uiState.value.bookViewMode)
        assertEquals(0, harness.viewModel.uiState.value.booksPage)
        assertEquals(BookViewMode.LIST, harness.preferences.bookViewModeFlow.value)

        // Open series stack preserves booksPage and shows all books in #1..#N order; back navigation closes stack
        harness.viewModel.selectBookViewMode(BookViewMode.GRID)
        harness.viewModel.setBooksPage(1)
        harness.viewModel.openSeriesStack("alpha")
        advanceUntilIdle()
        assertEquals("alpha", harness.viewModel.uiState.value.openedSeriesKey)
        assertEquals(listOf("alpha_1", "alpha_2"), harness.viewModel.uiState.value.openedSeriesBooks.map { it.id })
        harness.viewModel.navigateBack()
        assertNull(harness.viewModel.uiState.value.openedSeriesKey)
        assertEquals(1, harness.viewModel.uiState.value.booksPage)

        // Sort sheet & preference controls
        harness.viewModel.setBooksSortSheetVisible(true)
        assertTrue(harness.viewModel.uiState.value.showBooksSortSheet)
        harness.viewModel.selectBookSortOption(BookSortOption.TITLE)
        harness.viewModel.setBookPinReadingFirst(false)
        harness.viewModel.setBookStackSeries(false)
        harness.viewModel.setBooksSortSheetVisible(false)
        advanceUntilIdle()
        val afterPrefs = harness.viewModel.uiState.value
        assertEquals(BookSortOption.TITLE, afterPrefs.bookSortOption)
        assertFalse(afterPrefs.bookPinReadingFirst)
        assertFalse(afterPrefs.bookStackSeries)
        assertFalse(afterPrefs.showBooksSortSheet)
        assertEquals(9, afterPrefs.organizedBooks.size) // unstacked: alpha1 + alpha2 + 7 Betas
        assertTrue(afterPrefs.organizedBooks.all { it is BookLibraryItem.SingleBook })

        // Done shelf shows DNF preserving 60% alongside Finished at 100%
        harness.viewModel.selectBookShelfFilter(BookShelfFilter.DONE)
        advanceUntilIdle()
        val doneBooks = harness.viewModel.uiState.value.organizedBooks
            .filterIsInstance<BookLibraryItem.SingleBook>()
            .map { it.book }
            .associateBy { it.id }
        assertEquals(setOf("done_dnf", "done_fin"), doneBooks.keys)
        assertEquals(0.60f, doneBooks.getValue("done_dnf").bookListProgress, 0.001f)
        assertEquals(1f, doneBooks.getValue("done_fin").bookListProgress, 0.001f)

        // Details sheet, downloadBookNow, removeBookDownload, and setBookStatus -> DNF
        harness.viewModel.openBookDetails("wtr_dl")
        assertEquals("wtr_dl", harness.viewModel.uiState.value.selectedBookForDetails?.id)
        harness.viewModel.downloadBookNow("wtr_dl")
        advanceUntilIdle()
        val downloadedDoc = harness.documentDao.getById("wtr_dl")!!
        assertTrue(downloadedDoc.isDownloaded)
        val cachedEpub = File(downloadedDoc.localContentPath!!)
        assertTrue(cachedEpub.exists())

        harness.viewModel.removeBookDownload("wtr_dl")
        advanceUntilIdle()
        assertFalse(cachedEpub.exists())
        assertFalse(harness.documentDao.getById("wtr_dl")!!.isDownloaded)

        harness.viewModel.setBookStatus("alpha_2", BookStatus.DID_NOT_FINISH)
        advanceUntilIdle()
        val updatedAlpha2 = harness.documentDao.getById("alpha_2")!!
        assertEquals(BookStatus.DID_NOT_FINISH, updatedAlpha2.resolvedBookStatus)
        assertEquals(0.40f, updatedAlpha2.readingProgress, 0.001f)
        harness.viewModel.closeBookDetails()
        assertNull(harness.viewModel.uiState.value.selectedBookForDetails)
    }

    @Test
    fun bookReader_autoPromotesWantToReadOnForwardTurnOnly_andOverlayStatusChangesUpdateAndCloseForDnf() = runTest(testDispatcher) {
        val epubFile = File(tempDir, "files/books/b_wtr.epub").apply { parentFile?.mkdirs() }
        val longBody = (1..240).joinToString(" ") { "PassageWord$it" }
        ReaderTestFixtures.writeMinimalEpub(
            dest = epubFile,
            title = "Auto Promote Book",
            author = "Tester",
            chapters = listOf("Chapter 1" to "<html><body><h1>Chapter 1</h1><p>$longBody</p></body></html>"),
            includeNav = false,
            includeNcx = true,
        )
        val wtrDoc = ReaderDocumentEntity(
            id = "b_wtr",
            kind = DocumentKinds.BOOK,
            location = DocumentLocations.LATER,
            remoteBookId = "rw_wtr_1",
            shelf = "want_to_read",
            title = "Auto Promote Book",
            author = "Tester",
            localContentPath = epubFile.absolutePath,
            isDownloaded = true,
            readingProgress = 0f,
        )
        val harness = createHarness(
            initialDocs = listOf(wtrDoc),
            networkOnline = false,
        )
        advanceUntilIdle()

        // 1. Opening at page 0 must NOT auto-promote WANT_TO_READ -> READING
        harness.viewModel.openDocument(wtrDoc)
        advanceUntilIdle()
        harness.viewModel.paginateReaderViewport(480, 680, 1.5f, 1.5f, 84)
        advanceUntilIdle()
        assertTrue((harness.viewModel.uiState.value.paginatedDocument?.pageCount ?: 0) >= 3)
        assertEquals(0, harness.viewModel.uiState.value.currentReaderPage)
        assertEquals(BookStatus.WANT_TO_READ, harness.documentDao.getById("b_wtr")!!.resolvedBookStatus)

        // 2. Backward turn at page 0 must NOT auto-promote
        harness.viewModel.prevReaderPage()
        advanceUntilIdle()
        assertEquals(BookStatus.WANT_TO_READ, harness.documentDao.getById("b_wtr")!!.resolvedBookStatus)

        // 3. Forward turn past page 0 immediately promotes WANT_TO_READ -> READING
        harness.viewModel.nextReaderPage()
        advanceUntilIdle()
        assertEquals(1, harness.viewModel.uiState.value.currentReaderPage)
        val promoted = harness.documentDao.getById("b_wtr")!!
        assertEquals(BookStatus.READING, promoted.resolvedBookStatus)
        assertEquals("currently_reading", promoted.shelf)
        assertTrue(harness.outboxDao.getAllOrdered().any { it.docId == "b_wtr" && it.mutationType == MutationTypes.SET_BOOK_STATUS })

        // 3b. Moving Reading -> Want to Read while open preserves >0% progress; forward turn promotes back keeping progress
        val progressAtPage1 = harness.viewModel.uiState.value.anchoredProgress
        assertTrue(progressAtPage1 > 0f)
        harness.viewModel.setBookStatus("b_wtr", BookStatus.WANT_TO_READ)
        advanceUntilIdle()
        assertEquals(1, harness.viewModel.uiState.value.currentReaderPage)
        assertEquals(BookStatus.WANT_TO_READ, harness.viewModel.uiState.value.activeDoc?.resolvedBookStatus)
        val movedToWtr = harness.documentDao.getById("b_wtr")!!
        assertEquals("want_to_read", movedToWtr.shelf)
        assertEquals(BookStatus.WANT_TO_READ, movedToWtr.resolvedBookStatus)
        assertEquals(progressAtPage1, movedToWtr.readingProgress, 0.001f)

        // Backward turn on WTR with >0% bookmark does NOT auto-promote; forward turn DOES promote keeping progress
        harness.viewModel.prevReaderPage()
        advanceUntilIdle()
        assertEquals(0, harness.viewModel.uiState.value.currentReaderPage)
        assertEquals(BookStatus.WANT_TO_READ, harness.documentDao.getById("b_wtr")!!.resolvedBookStatus)

        harness.viewModel.nextReaderPage()
        advanceUntilIdle()
        assertEquals(1, harness.viewModel.uiState.value.currentReaderPage)
        val rePromoted = harness.documentDao.getById("b_wtr")!!
        assertEquals(BookStatus.READING, rePromoted.resolvedBookStatus)
        assertTrue(rePromoted.readingProgress >= progressAtPage1 - 0.001f)

        // 4. Marking DID_NOT_FINISH from active Reader overlay preserves bookmark > 0%, deletes EPUB, and closes to Home
        harness.viewModel.setBookStatus("b_wtr", BookStatus.DID_NOT_FINISH)
        advanceUntilIdle()
        assertEquals(AppRoute.Home, harness.viewModel.uiState.value.route)
        val dnfDoc = harness.documentDao.getById("b_wtr")!!
        assertEquals(BookStatus.DID_NOT_FINISH, dnfDoc.resolvedBookStatus)
        assertTrue("DNF from reader overlay must preserve non-zero bookmark progress", dnfDoc.readingProgress > 0f)
        assertFalse("DNF must remove cached EPUB", epubFile.exists())

        // 5. Re-write EPUB, re-open DNF book, and call Read Again (setBookStatus -> READING) resets to 0f / page 0
        ReaderTestFixtures.writeMinimalEpub(
            dest = epubFile,
            title = "Auto Promote Book",
            author = "Tester",
            chapters = listOf("Chapter 1" to "<html><body><h1>Chapter 1</h1><p>$longBody</p></body></html>"),
            includeNav = false,
            includeNcx = true,
        )
        val reopenedDnf = dnfDoc.copy(isDownloaded = true, localContentPath = epubFile.absolutePath)
        harness.documentDao.upsert(reopenedDnf)
        harness.viewModel.openDocument(reopenedDnf)
        advanceUntilIdle()
        harness.viewModel.paginateReaderViewport(480, 680, 1.5f, 1.5f, 84)
        advanceUntilIdle()
        assertTrue(harness.viewModel.uiState.value.currentReaderPage >= 1)

        harness.viewModel.setBookStatus("b_wtr", BookStatus.READING)
        advanceUntilIdle()
        assertEquals(0, harness.viewModel.uiState.value.currentReaderPage)
        val restarted = harness.documentDao.getById("b_wtr")!!
        assertEquals(BookStatus.READING, restarted.resolvedBookStatus)
        assertEquals(0f, restarted.readingProgress, 0.0001f)

        // 6. Moving an open FINISHED (100%) book -> Want to Read resets 100% -> 0% and page -> 0
        val finishedDoc = restarted.copy(
            location = DocumentLocations.ARCHIVE,
            shelf = "finished",
            readingProgress = 1f,
        )
        harness.documentDao.upsert(finishedDoc)
        harness.viewModel.openDocument(finishedDoc)
        advanceUntilIdle()
        harness.viewModel.paginateReaderViewport(480, 680, 1.5f, 1.5f, 84)
        advanceUntilIdle()
        assertTrue(harness.viewModel.uiState.value.currentReaderPage >= 1)

        harness.viewModel.setBookStatus("b_wtr", BookStatus.WANT_TO_READ)
        advanceUntilIdle()
        assertEquals(0, harness.viewModel.uiState.value.currentReaderPage)
        assertEquals(0f, harness.viewModel.uiState.value.anchoredProgress, 0.0001f)
        val wtrFromFinished = harness.documentDao.getById("b_wtr")!!
        assertEquals(BookStatus.WANT_TO_READ, wtrFromFinished.resolvedBookStatus)
        assertEquals(0f, wtrFromFinished.readingProgress, 0.0001f)
    }

    @Test
    fun nonEInkMode_booksScrollPositionPreservedAcrossSeriesStackAndBookOpenAndBack() = runTest(testDispatcher) {
        val now = 2_000_000L
        val alphaBooks = (1..6).map { idx ->
            ReaderDocumentEntity(
                id = "alpha_$idx",
                kind = DocumentKinds.BOOK,
                location = DocumentLocations.LATER,
                shelf = "want_to_read",
                title = "Alpha $idx",
                author = "Ada",
                seriesName = "Alpha",
                seriesIndex = idx.toFloat(),
                addedAtMs = now - idx * 1_000L,
                sortTimestampMs = now - idx * 1_000L,
            )
        }
        val betaBooks = (1..3).map { idx ->
            ReaderDocumentEntity(
                id = "beta_$idx",
                kind = DocumentKinds.BOOK,
                location = DocumentLocations.LATER,
                shelf = "want_to_read",
                title = "Beta $idx",
                author = "Ben",
                seriesName = "Beta",
                seriesIndex = idx.toFloat(),
                addedAtMs = now - 10_000L - idx * 1_000L,
                sortTimestampMs = now - 10_000L - idx * 1_000L,
            )
        }
        val standaloneBooks = (1..16).map { idx ->
            ReaderDocumentEntity(
                id = "book_$idx",
                kind = DocumentKinds.BOOK,
                location = DocumentLocations.LATER,
                shelf = "want_to_read",
                title = "Standalone $idx",
                author = "Author $idx",
                addedAtMs = now - 20_000L - idx * 1_000L,
                sortTimestampMs = now - 20_000L - idx * 1_000L,
            )
        }
        val preferences = InMemoryAppPreferences().apply { setNonEInkMode(true) }
        val harness = createHarness(
            initialDocs = alphaBooks + betaBooks + standaloneBooks,
            preferences = preferences,
            networkOnline = false,
        )
        advanceUntilIdle()
        harness.viewModel.selectHomeTab(HomeTab.BOOKS)
        advanceUntilIdle()

        val initialBooksGen = harness.viewModel.getHomeScrollGeneration(HomeSlice.BOOKS)
        harness.viewModel.saveHomeScrollPosition(
            slice = HomeSlice.BOOKS,
            firstVisibleItemIndex = 14,
            firstVisibleItemScrollOffset = 72,
            generation = initialBooksGen,
        )
        assertEquals(HomeScrollPosition(14, 72), harness.viewModel.getHomeScrollPosition(HomeSlice.BOOKS))

        // Opening series stack starts BOOKS_SERIES at (0, 0) while keeping BOOKS at (14, 72)
        harness.viewModel.openSeriesStack("alpha")
        assertEquals("alpha", harness.viewModel.uiState.value.openedSeriesKey)
        assertEquals(HomeScrollPosition.ZERO, harness.viewModel.getHomeScrollPosition(HomeSlice.BOOKS_SERIES))
        assertEquals(HomeScrollPosition(14, 72), harness.viewModel.getHomeScrollPosition(HomeSlice.BOOKS))

        val openedSeriesGen = harness.viewModel.getHomeScrollGeneration(HomeSlice.BOOKS_SERIES)
        assertEquals(openedSeriesGen, harness.viewModel.uiState.value.seriesBooksScrollResetGeneration)
        harness.viewModel.saveHomeScrollPosition(
            slice = HomeSlice.BOOKS_SERIES,
            firstVisibleItemIndex = 4,
            firstVisibleItemScrollOffset = 30,
            generation = openedSeriesGen,
        )
        assertEquals(HomeScrollPosition(4, 30), harness.viewModel.getHomeScrollPosition(HomeSlice.BOOKS_SERIES))

        // Open a book inside the series and return to Home -> both series and main Books scroll are preserved
        harness.viewModel.openDocument(alphaBooks[4])
        advanceUntilIdle()
        assertEquals(AppRoute.Reader("alpha_5"), harness.viewModel.uiState.value.route)
        harness.viewModel.closeReaderToHome()
        advanceUntilIdle()
        assertEquals(AppRoute.Home, harness.viewModel.uiState.value.route)
        assertEquals("alpha", harness.viewModel.uiState.value.openedSeriesKey)
        assertEquals(HomeScrollPosition(4, 30), harness.viewModel.getHomeScrollPosition(HomeSlice.BOOKS_SERIES))
        assertEquals(HomeScrollPosition(14, 72), harness.viewModel.getHomeScrollPosition(HomeSlice.BOOKS))

        // Navigate back closes series stack, resets BOOKS_SERIES, ignores stale onDispose write, and preserves BOOKS
        harness.viewModel.navigateBack()
        assertNull(harness.viewModel.uiState.value.openedSeriesKey)
        assertEquals(HomeScrollPosition.ZERO, harness.viewModel.getHomeScrollPosition(HomeSlice.BOOKS_SERIES))
        assertTrue(harness.viewModel.getHomeScrollGeneration(HomeSlice.BOOKS_SERIES) > openedSeriesGen)

        harness.viewModel.saveHomeScrollPosition(
            slice = HomeSlice.BOOKS_SERIES,
            firstVisibleItemIndex = 4,
            firstVisibleItemScrollOffset = 30,
            generation = openedSeriesGen,
        )
        assertEquals(HomeScrollPosition.ZERO, harness.viewModel.getHomeScrollPosition(HomeSlice.BOOKS_SERIES))
        assertEquals(HomeScrollPosition(14, 72), harness.viewModel.getHomeScrollPosition(HomeSlice.BOOKS))

        // Re-opening another series stack starts at (0, 0) while BOOKS still stays (14, 72)
        harness.viewModel.openSeriesStack("beta")
        assertEquals("beta", harness.viewModel.uiState.value.openedSeriesKey)
        assertEquals(HomeScrollPosition.ZERO, harness.viewModel.getHomeScrollPosition(HomeSlice.BOOKS_SERIES))
        assertEquals(HomeScrollPosition(14, 72), harness.viewModel.getHomeScrollPosition(HomeSlice.BOOKS))
    }

    @Test
    fun eInkMode_booksPagePreservedAcrossSeriesStackVolumeFlipsAndBookOpen() = runTest(testDispatcher) {
        val now = 2_000_000L
        val alphaBooks = (1..6).map { idx ->
            ReaderDocumentEntity(
                id = "alpha_$idx",
                kind = DocumentKinds.BOOK,
                location = DocumentLocations.LATER,
                shelf = "want_to_read",
                title = "Alpha $idx",
                author = "Ada",
                seriesName = "Alpha",
                seriesIndex = idx.toFloat(),
                addedAtMs = now - idx * 1_000L,
                sortTimestampMs = now - idx * 1_000L,
            )
        }
        val standaloneBooks = (1..10).map { idx ->
            ReaderDocumentEntity(
                id = "book_$idx",
                kind = DocumentKinds.BOOK,
                location = DocumentLocations.LATER,
                shelf = "want_to_read",
                title = "Standalone $idx",
                author = "Author $idx",
                addedAtMs = now - 10_000L - idx * 1_000L,
                sortTimestampMs = now - 10_000L - idx * 1_000L,
            )
        }
        val harness = createHarness(
            initialDocs = alphaBooks + standaloneBooks,
            networkOnline = false,
        )
        advanceUntilIdle()
        harness.viewModel.selectHomeTab(HomeTab.BOOKS)
        advanceUntilIdle()

        // 11 organized items in GRID (4/page) -> pages 0, 1, 2
        assertTrue(harness.viewModel.onVolumeDownPressed())
        assertTrue(harness.viewModel.onVolumeDownPressed())
        assertEquals(2, harness.viewModel.uiState.value.booksPage)

        // Open series stack: seriesBooksPage starts at 0, booksPage remains 2
        harness.viewModel.openSeriesStack("alpha")
        assertEquals("alpha", harness.viewModel.uiState.value.openedSeriesKey)
        assertEquals(0, harness.viewModel.uiState.value.seriesBooksPage)
        assertEquals(2, harness.viewModel.uiState.value.booksPage)

        // Volume down flips seriesBooksPage to 1; stray setBooksPage(0) while inside series is ignored
        assertTrue(harness.viewModel.onVolumeDownPressed())
        assertEquals(1, harness.viewModel.uiState.value.seriesBooksPage)
        harness.viewModel.setBooksPage(0)
        assertEquals(2, harness.viewModel.uiState.value.booksPage)

        // Open book from series & return -> both seriesBooksPage (1) and booksPage (2) preserved
        harness.viewModel.openDocument(alphaBooks[4])
        advanceUntilIdle()
        harness.viewModel.closeReaderToHome()
        advanceUntilIdle()
        assertEquals("alpha", harness.viewModel.uiState.value.openedSeriesKey)
        assertEquals(1, harness.viewModel.uiState.value.seriesBooksPage)
        assertEquals(2, harness.viewModel.uiState.value.booksPage)

        // Navigate back restores main Books at page 2 and resets seriesBooksPage to 0
        harness.viewModel.navigateBack()
        assertNull(harness.viewModel.uiState.value.openedSeriesKey)
        assertEquals(0, harness.viewModel.uiState.value.seriesBooksPage)
        assertEquals(2, harness.viewModel.uiState.value.booksPage)
    }

    @Test
    fun booksFilterSortNoOpPreservesScrollAndPage_whileChangeResetsAndViewModeZerosOffset() = runTest(testDispatcher) {
        val now = 2_000_000L
        val alphaBooks = (1..6).map { idx ->
            ReaderDocumentEntity(
                id = "alpha_$idx",
                kind = DocumentKinds.BOOK,
                location = DocumentLocations.LATER,
                shelf = "want_to_read",
                title = "Alpha $idx",
                author = "Ada",
                seriesName = "Alpha",
                seriesIndex = idx.toFloat(),
                addedAtMs = now - idx * 1_000L,
                sortTimestampMs = now - idx * 1_000L,
            )
        }
        val standaloneBooks = (1..12).map { idx ->
            ReaderDocumentEntity(
                id = "book_$idx",
                kind = DocumentKinds.BOOK,
                location = DocumentLocations.LATER,
                shelf = "want_to_read",
                title = "Standalone $idx",
                author = "Author $idx",
                addedAtMs = now - 10_000L - idx * 1_000L,
                sortTimestampMs = now - 10_000L - idx * 1_000L,
            )
        }
        val doneBook = ReaderDocumentEntity(
            id = "done_1",
            kind = DocumentKinds.BOOK,
            location = DocumentLocations.ARCHIVE,
            shelf = "finished",
            title = "Done Book",
            author = "Zed",
            readingProgress = 1f,
            addedAtMs = now - 50_000L,
            sortTimestampMs = now - 50_000L,
        )
        val harness = createHarness(
            initialDocs = alphaBooks + standaloneBooks + listOf(doneBook),
            networkOnline = false,
        )
        advanceUntilIdle()
        harness.viewModel.selectHomeTab(HomeTab.BOOKS)
        advanceUntilIdle()

        harness.viewModel.setBooksPage(2)
        val initialGen = harness.viewModel.getHomeScrollGeneration(HomeSlice.BOOKS)
        harness.viewModel.saveHomeScrollPosition(
            slice = HomeSlice.BOOKS,
            firstVisibleItemIndex = 8,
            firstVisibleItemScrollOffset = 55,
            generation = initialGen,
        )

        // Re-selecting same shelf filter and sort option preserves booksPage, scroll position, and generation
        harness.viewModel.selectBookShelfFilter(BookShelfFilter.ACTIVE)
        harness.viewModel.selectBookSortOption(BookSortOption.RECENT_ACTIVITY)
        assertEquals(2, harness.viewModel.uiState.value.booksPage)
        assertEquals(HomeScrollPosition(8, 55), harness.viewModel.getHomeScrollPosition(HomeSlice.BOOKS))
        assertEquals(initialGen, harness.viewModel.getHomeScrollGeneration(HomeSlice.BOOKS))

        // Switching Grid <-> List keeps firstVisibleItemIndex while zeroing firstVisibleItemScrollOffset
        harness.viewModel.openSeriesStack("alpha")
        val seriesGen = harness.viewModel.getHomeScrollGeneration(HomeSlice.BOOKS_SERIES)
        harness.viewModel.saveHomeScrollPosition(
            slice = HomeSlice.BOOKS_SERIES,
            firstVisibleItemIndex = 3,
            firstVisibleItemScrollOffset = 42,
            generation = seriesGen,
        )
        harness.viewModel.selectBookViewMode(BookViewMode.LIST)
        assertEquals(HomeScrollPosition(8, 0), harness.viewModel.getHomeScrollPosition(HomeSlice.BOOKS))
        assertEquals(HomeScrollPosition(3, 0), harness.viewModel.getHomeScrollPosition(HomeSlice.BOOKS_SERIES))

        // Changing sort option resets booksPage to 0, resets BOOKS scroll, and increments booksScrollResetGeneration
        harness.viewModel.closeSeriesStack()
        val genBeforeSortChange = harness.viewModel.getHomeScrollGeneration(HomeSlice.BOOKS)
        harness.viewModel.setBooksPage(1)
        harness.viewModel.saveHomeScrollPosition(
            slice = HomeSlice.BOOKS,
            firstVisibleItemIndex = 6,
            firstVisibleItemScrollOffset = 20,
            generation = genBeforeSortChange,
        )
        harness.viewModel.selectBookSortOption(BookSortOption.TITLE)
        val genAfterSortChange = harness.viewModel.getHomeScrollGeneration(HomeSlice.BOOKS)
        assertEquals(0, harness.viewModel.uiState.value.booksPage)
        assertEquals(HomeScrollPosition.ZERO, harness.viewModel.getHomeScrollPosition(HomeSlice.BOOKS))
        assertTrue(genAfterSortChange > genBeforeSortChange)
        assertEquals(genAfterSortChange, harness.viewModel.uiState.value.booksScrollResetGeneration)

        // Changing shelf filter resets booksPage to 0, resets BOOKS scroll, and increments booksScrollResetGeneration
        harness.viewModel.setBooksPage(1)
        harness.viewModel.saveHomeScrollPosition(
            slice = HomeSlice.BOOKS,
            firstVisibleItemIndex = 4,
            firstVisibleItemScrollOffset = 18,
            generation = genAfterSortChange,
        )
        harness.viewModel.selectBookShelfFilter(BookShelfFilter.ALL)
        val genAfterShelfChange = harness.viewModel.getHomeScrollGeneration(HomeSlice.BOOKS)
        assertEquals(0, harness.viewModel.uiState.value.booksPage)
        assertEquals(HomeScrollPosition.ZERO, harness.viewModel.getHomeScrollPosition(HomeSlice.BOOKS))
        assertTrue(genAfterShelfChange > genAfterSortChange)
        assertEquals(genAfterShelfChange, harness.viewModel.uiState.value.booksScrollResetGeneration)
    }

    @Test
    fun syncNow_prunesDeletedGhostBooksWithin24h() = runTest(testDispatcher) {
        val now = DEFAULT_TEST_NOW_MS
        val prefs = InMemoryAppPreferences(
            wifiOnlyDownloads = false,
            tabSyncStates = mapOf(
                TabSlot.BOOKS to TabSyncState(
                    accountId = InMemoryAccountStore.LEGACY_ACCOUNT_ID.value,
                    lastSyncEpochMs = now - 3_600_000L,
                    lastFullSyncEpochMs = now - 3_600_000L,
                    lastSyncWatermark = IsoTimestamps.formatEpochMs(now - 3_600_000L),
                    backfillCompleted = true,
                ),
            ),
        )
        val bookKeep = ReaderDocumentEntity(
            id = "book_keep",
            kind = DocumentKinds.BOOK,
            location = DocumentLocations.LATER,
            shelf = "want_to_read",
            title = "Keep Book",
            seriesMetadataScanned = true,
        )
        val bookGhost = ReaderDocumentEntity(
            id = "book_ghost",
            kind = DocumentKinds.BOOK,
            location = DocumentLocations.LATER,
            shelf = "want_to_read",
            title = "Ghost Book",
            seriesMetadataScanned = true,
        )
        val booksBackend = FakeBooksBackend(
            books = listOf(
                testNormalizedBook(
                    remoteDocId = "book_keep",
                    remoteBookId = "book_keep",
                    title = "Keep Book",
                    shelf = NormalizedBookShelf.WANT_TO_READ,
                    remoteUpdatedAtMs = now - 7_200_000L,
                ),
            ),
        )
        val harness = createHarness(
            booksBackend = booksBackend,
            initialDocs = listOf(bookKeep, bookGhost),
            preferences = prefs,
            nowMs = { now },
        )
        advanceUntilIdle()

        harness.viewModel.syncNow()
        advanceUntilIdle()

        assertEquals(listOf("book_keep"), harness.viewModel.uiState.value.books.map { it.id })
        assertNull(harness.documentDao.getById("book_ghost"))
    }

    @Test
    fun openDocument_onDeletedGhostBookEvictsBookPurgesOutboxAndReturnsToHome() = runTest(testDispatcher) {
        val bookGhost = ReaderDocumentEntity(
            id = "ghost_open_book",
            kind = DocumentKinds.BOOK,
            location = DocumentLocations.LATER,
            shelf = "want_to_read",
            title = "Ghost Open Book",
            seriesName = "Ghost Series",
            seriesIndex = 1f,
            isDownloaded = false,
        )
        val bookKeep = ReaderDocumentEntity(
            id = "keep_book",
            kind = DocumentKinds.BOOK,
            location = DocumentLocations.LATER,
            shelf = "want_to_read",
            title = "Keep Book",
            isDownloaded = false,
        )
        val coverFile = File(tempDir, "files/covers/ghost_open_book.v2.png").apply {
            parentFile?.mkdirs()
            writeBytes(byteArrayOf(1, 2, 3))
        }
        val prefs = InMemoryAppPreferences()
        val tracker = ReadingSessionTracker(
            nowMs = { DEFAULT_TEST_NOW_MS },
            checkpointStore = SessionCheckpointStore.fromPreferences(prefs),
        )
        val harness = createHarness(
            booksBackend = FakeBooksBackend(deletedRemoteIds = mutableSetOf("ghost_open_book")),
            initialDocs = listOf(bookGhost.copy(localCoverPath = coverFile.absolutePath), bookKeep),
            preferences = prefs,
            sessionTracker = tracker,
        )
        harness.outboxDao.insert(
            com.epod.reader.data.OutboxMutationEntity(
                tabSlot = TabSlot.BOOKS.name,
                accountId = InMemoryAccountStore.LEGACY_ACCOUNT_ID.value,
                docId = "ghost_open_book",
                mutationType = MutationTypes.UPDATE_PROGRESS,
                payloadJson = """{"readingProgress":0.15}""",
                createdAtMs = DEFAULT_TEST_NOW_MS,
            ),
        )
        advanceUntilIdle()
        harness.viewModel.selectHomeTab(HomeTab.BOOKS)
        harness.viewModel.openSeriesStack("ghost series")

        harness.viewModel.openDocument(bookGhost)
        advanceUntilIdle()

        val state = harness.viewModel.uiState.value
        assertEquals(AppRoute.Home, state.route)
        assertNull(state.activeDoc)
        assertNull(state.documentLoadError)
        assertEquals(listOf("keep_book"), state.books.map { it.id })
        assertNull(state.openedSeriesKey)
        assertNull(harness.documentDao.getById("ghost_open_book"))
        assertTrue(harness.outboxDao.getAllOrdered().none { it.docId == "ghost_open_book" })
        assertFalse(coverFile.exists())
        assertNull(tracker.activeDocId)
        assertNull(prefs.persistedBookSessionJson)
    }

    @Test
    fun downloadBookNow_evictsDeletedGhostBookAndSurvivesTransient503() = runTest(testDispatcher) {
        val ghostBook = ReaderDocumentEntity(
            id = "ghost_dl_book",
            kind = DocumentKinds.BOOK,
            location = DocumentLocations.LATER,
            shelf = "want_to_read",
            title = "Ghost DL Book",
            isDownloaded = false,
        )
        val transientBook = ReaderDocumentEntity(
            id = "transient_dl_book",
            kind = DocumentKinds.BOOK,
            location = DocumentLocations.LATER,
            shelf = "want_to_read",
            title = "Transient 503 Book",
            isDownloaded = false,
        )
        val booksBackend = FakeBooksBackend(
            deletedRemoteIds = mutableSetOf("ghost_dl_book"),
            failFetchIds = mutableSetOf("transient_dl_book"),
        )
        val harness = createHarness(
            booksBackend = booksBackend,
            initialDocs = listOf(ghostBook, transientBook),
        )
        advanceUntilIdle()

        // 1. Confirmed 404 closes BookDetailsSheet and evicts ghost book cleanly
        harness.viewModel.openBookDetails("ghost_dl_book")
        assertEquals("ghost_dl_book", harness.viewModel.uiState.value.selectedBookForDetails?.id)
        harness.viewModel.downloadBookNow("ghost_dl_book")
        advanceUntilIdle()

        assertNull(harness.viewModel.uiState.value.selectedBookForDetails)
        assertEquals(listOf("transient_dl_book"), harness.viewModel.uiState.value.books.map { it.id })
        assertNull(harness.documentDao.getById("ghost_dl_book"))

        // 2. Transient 503 fails gracefully without crashing or deleting book
        harness.viewModel.openBookDetails("transient_dl_book")
        harness.viewModel.downloadBookNow("transient_dl_book")
        advanceUntilIdle()

        assertEquals("transient_dl_book", harness.viewModel.uiState.value.selectedBookForDetails?.id)
        assertNotNull(harness.documentDao.getById("transient_dl_book"))
    }

    @Test
    fun booksPreferences_immediateEmissionUpdatesUiStateResetsAndReanchorsBeforePrefWrite() = runTest(testDispatcher) {
        val immediateDispatcher = UnconfinedTestDispatcher(testScheduler)
        Dispatchers.setMain(immediateDispatcher)
        try {
            val now = 2_000_000L
            val alphaBooks = (1..12).map { idx ->
                ReaderDocumentEntity(
                    id = "alpha_$idx",
                    kind = DocumentKinds.BOOK,
                    location = DocumentLocations.LATER,
                    shelf = "want_to_read",
                    title = "Alpha $idx",
                    author = "Ada",
                    seriesName = "Alpha",
                    seriesIndex = idx.toFloat(),
                    addedAtMs = now - idx * 1_000L,
                    sortTimestampMs = now - idx * 1_000L,
                )
            }
            val standaloneBooks = (1..20).map { idx ->
                ReaderDocumentEntity(
                    id = "book_$idx",
                    kind = DocumentKinds.BOOK,
                    location = DocumentLocations.LATER,
                    shelf = "want_to_read",
                    title = "Standalone $idx",
                    author = "Author $idx",
                    addedAtMs = now - 20_000L - idx * 1_000L,
                    sortTimestampMs = now - 20_000L - idx * 1_000L,
                )
            }
            val doneBook = ReaderDocumentEntity(
                id = "done_1",
                kind = DocumentKinds.BOOK,
                location = DocumentLocations.ARCHIVE,
                shelf = "finished",
                title = "Done Book",
                author = "Zed",
                readingProgress = 1f,
                addedAtMs = now - 60_000L,
                sortTimestampMs = now - 60_000L,
            )

            val backingPrefs = InMemoryAppPreferences()
            val preWriteStates = ArrayList<Pair<String, ReaderUiState>>()
            lateinit var viewModelRef: ReaderViewModel
            val spyingPrefs = object : AppPreferences by backingPrefs {
                override fun setBookShelfFilter(filter: BookShelfFilter) {
                    preWriteStates.add("shelf:$filter" to viewModelRef.uiState.value)
                    backingPrefs.setBookShelfFilter(filter)
                }

                override fun setBookSortOption(option: BookSortOption) {
                    preWriteStates.add("sort:$option" to viewModelRef.uiState.value)
                    backingPrefs.setBookSortOption(option)
                }

                override fun setBookViewMode(mode: BookViewMode) {
                    preWriteStates.add("view:$mode" to viewModelRef.uiState.value)
                    backingPrefs.setBookViewMode(mode)
                }

                override fun setBookPinReadingFirst(enabled: Boolean) {
                    preWriteStates.add("pin:$enabled" to viewModelRef.uiState.value)
                    backingPrefs.setBookPinReadingFirst(enabled)
                }

                override fun setBookStackSeries(enabled: Boolean) {
                    preWriteStates.add("stack:$enabled" to viewModelRef.uiState.value)
                    backingPrefs.setBookStackSeries(enabled)
                }
            }

            val accountStore = InMemoryAccountStore.readwiseLegacy("tok")
            val feedBackend = FakeFeedBackend()
        val backendRegistry = FakeBackendRegistry.readwiseOnly(
            feedBackend = feedBackend,
            laterBackend = FakeLaterBackend(),
            booksBackend = FakeBooksBackend(),
        )
            val normalizedDocs = (alphaBooks + standaloneBooks + listOf(doneBook)).map {
                it.copy(tabSlot = TabSlot.BOOKS.name)
            }
            val syncHarness = TestSyncHarness(
                tempDir = tempDir,
                ioDispatcher = immediateDispatcher,
                accountStore = accountStore,
                documentDao = InMemoryReaderDocumentDao(normalizedDocs),
                outboxDao = InMemoryOutboxDao(),
                preferences = backingPrefs,
                networkMonitor = FakeNetworkMonitor(NetworkState(isConnected = false, isUnmeteredWifi = false)),
                backendRegistry = backendRegistry,
                nowMs = { DEFAULT_TEST_NOW_MS },
            )
            viewModelRef = ReaderViewModel(
                accountStore = accountStore,
                backendRegistry = backendRegistry,
                outboxDao = syncHarness.outboxDao,
                preferences = spyingPrefs,
                documentDao = syncHarness.documentDao,
                syncCoordinator = syncHarness.syncCoordinator,
                downloadManager = syncHarness.downloadManager,
                artworkRepository = syncHarness.artworkRepository,
                sessionTracker = syncHarness.sessionTracker,
                pageLayoutEngine = PageLayoutEngine(measurer = DeterministicTestMeasurer()),
                ioDispatcher = immediateDispatcher,
                defaultDispatcher = immediateDispatcher,
                nowMs = { DEFAULT_TEST_NOW_MS },
            )
            advanceUntilIdle()
            viewModelRef.selectHomeTab(HomeTab.BOOKS)
            advanceUntilIdle()

            // 1. Grid (4/page) -> List (6/page) re-anchors booksPage (3 -> 2) and List -> Grid re-anchors both booksPage (2 -> 3) & seriesBooksPage (1 -> 1)
            viewModelRef.setBooksPage(3)
            assertEquals(3, viewModelRef.uiState.value.booksPage)
            viewModelRef.selectBookViewMode(BookViewMode.LIST)
            assertEquals(BookViewMode.LIST, viewModelRef.uiState.value.bookViewMode)
            assertEquals(2, viewModelRef.uiState.value.booksPage)
            assertEquals(BookViewMode.LIST, preWriteStates.last().second.bookViewMode)
            assertEquals(2, preWriteStates.last().second.booksPage)

            viewModelRef.openSeriesStack("alpha")
            viewModelRef.setSeriesBooksPage(1)
            assertEquals(1, viewModelRef.uiState.value.seriesBooksPage)
            viewModelRef.selectBookViewMode(BookViewMode.GRID)
            assertEquals(BookViewMode.GRID, viewModelRef.uiState.value.bookViewMode)
            assertEquals(3, viewModelRef.uiState.value.booksPage)
            assertEquals(1, viewModelRef.uiState.value.seriesBooksPage)
            assertEquals(3, preWriteStates.last().second.booksPage)
            assertEquals(1, preWriteStates.last().second.seriesBooksPage)

            // 2. Shelf filter change resets booksPage = 0, increments booksScrollResetGeneration, closes opened series
            val genBeforeShelf = viewModelRef.uiState.value.booksScrollResetGeneration
            val seriesGenBeforeShelf = viewModelRef.uiState.value.seriesBooksScrollResetGeneration
            viewModelRef.selectBookShelfFilter(BookShelfFilter.ALL)
            val afterShelf = viewModelRef.uiState.value
            assertEquals(BookShelfFilter.ALL, afterShelf.bookShelfFilter)
            assertEquals(0, afterShelf.booksPage)
            assertTrue(afterShelf.booksScrollResetGeneration > genBeforeShelf)
            assertNull(afterShelf.openedSeriesKey)
            assertTrue(afterShelf.openedSeriesBooks.isEmpty())
            assertTrue(afterShelf.seriesBooksScrollResetGeneration > seriesGenBeforeShelf)
            assertEquals(0, preWriteStates.last().second.booksPage)
            assertNull(preWriteStates.last().second.openedSeriesKey)
            assertTrue(preWriteStates.last().second.booksScrollResetGeneration > genBeforeShelf)

            // 3. Sort option change resets booksPage = 0 and increments booksScrollResetGeneration
            viewModelRef.setBooksPage(2)
            val genBeforeSort = viewModelRef.uiState.value.booksScrollResetGeneration
            viewModelRef.selectBookSortOption(BookSortOption.TITLE)
            assertEquals(BookSortOption.TITLE, viewModelRef.uiState.value.bookSortOption)
            assertEquals(0, viewModelRef.uiState.value.booksPage)
            assertTrue(viewModelRef.uiState.value.booksScrollResetGeneration > genBeforeSort)
            assertEquals(0, preWriteStates.last().second.booksPage)
            assertTrue(preWriteStates.last().second.booksScrollResetGeneration > genBeforeSort)

            // 4. Pin Reading First toggle resets booksPage = 0 and increments booksScrollResetGeneration
            viewModelRef.setBooksPage(2)
            val genBeforePin = viewModelRef.uiState.value.booksScrollResetGeneration
            viewModelRef.setBookPinReadingFirst(false)
            assertFalse(viewModelRef.uiState.value.bookPinReadingFirst)
            assertEquals(0, viewModelRef.uiState.value.booksPage)
            assertTrue(viewModelRef.uiState.value.booksScrollResetGeneration > genBeforePin)
            assertEquals(0, preWriteStates.last().second.booksPage)
            assertTrue(preWriteStates.last().second.booksScrollResetGeneration > genBeforePin)

            // 5. Stack Series false resets booksPage = 0, increments booksScrollResetGeneration, and closes opened series
            viewModelRef.setBooksPage(2)
            viewModelRef.openSeriesStack("alpha")
            val genBeforeStack = viewModelRef.uiState.value.booksScrollResetGeneration
            val seriesGenBeforeStack = viewModelRef.uiState.value.seriesBooksScrollResetGeneration
            viewModelRef.setBookStackSeries(false)
            val afterStack = viewModelRef.uiState.value
            assertFalse(afterStack.bookStackSeries)
            assertEquals(0, afterStack.booksPage)
            assertTrue(afterStack.booksScrollResetGeneration > genBeforeStack)
            assertNull(afterStack.openedSeriesKey)
            assertTrue(afterStack.seriesBooksScrollResetGeneration > seriesGenBeforeStack)
            assertEquals(0, preWriteStates.last().second.booksPage)
            assertNull(preWriteStates.last().second.openedSeriesKey)
            assertTrue(preWriteStates.last().second.booksScrollResetGeneration > genBeforeStack)
        } finally {
            Dispatchers.setMain(testDispatcher)
        }
    }

    @Test
    fun bookReader_overlayStatusAndAutoPromotionRecordSessionTelemetryAndPreserveProgress() = runTest(testDispatcher) {
        var now = DEFAULT_TEST_NOW_MS
        val epubFile = File(tempDir, "files/books/b_sess.epub").apply { parentFile?.mkdirs() }
        val longBody = (1..420).joinToString(" ") { "TelemetryWord$it" }
        ReaderTestFixtures.writeMinimalEpub(
            dest = epubFile,
            title = "Session Telemetry Book",
            author = "Tester",
            chapters = listOf("Chapter 1" to "<html><body><h1>Chapter 1</h1><p>$longBody</p></body></html>"),
            includeNav = false,
            includeNcx = true,
        )
        val wtrDoc = ReaderDocumentEntity(
            id = "b_sess",
            kind = DocumentKinds.BOOK,
            location = DocumentLocations.LATER,
            remoteBookId = "rw_sess_1",
            shelf = "want_to_read",
            title = "Session Telemetry Book",
            author = "Tester",
            localContentPath = epubFile.absolutePath,
            isDownloaded = true,
            readingProgress = 0f,
        )
        val harness = createHarness(
            initialDocs = listOf(wtrDoc),
            nowMs = { now },
            networkOnline = false,
        )
        advanceUntilIdle()

        harness.viewModel.openDocument(wtrDoc)
        advanceUntilIdle()
        harness.viewModel.paginateReaderViewport(480, 680, 1.5f, 1.5f, 84)
        advanceUntilIdle()
        assertTrue((harness.viewModel.uiState.value.paginatedDocument?.pageCount ?: 0) >= 4)

        // Move to page 1 (auto-promotes WTR -> READING), then move back to WTR (closes <60s session cleanly)
        harness.viewModel.nextReaderPage()
        advanceUntilIdle()
        val progressAtPage1 = harness.viewModel.uiState.value.anchoredProgress
        assertTrue(progressAtPage1 > 0f)
        harness.viewModel.setBookStatus("b_sess", BookStatus.WANT_TO_READ)
        advanceUntilIdle()
        assertEquals(0, harness.outboxDao.getAllOrdered().count { it.mutationType == MutationTypes.CREATE_BOOK_SESSION })

        // 1. Manual overlay WANT_TO_READ -> READING starts session telemetry and preserves anchored progress
        harness.viewModel.setBookStatus("b_sess", BookStatus.READING)
        advanceUntilIdle()
        assertEquals(BookStatus.READING, harness.documentDao.getById("b_sess")!!.resolvedBookStatus)
        assertEquals(progressAtPage1, harness.documentDao.getById("b_sess")!!.readingProgress, 0.001f)

        now += 40_000L
        harness.viewModel.nextReaderPage()
        advanceUntilIdle()
        val progressAtPage2 = harness.viewModel.uiState.value.anchoredProgress
        assertTrue(progressAtPage2 > progressAtPage1)
        now += 40_000L
        harness.viewModel.closeReaderToHome()
        advanceUntilIdle()
        val manualSessions = harness.outboxDao.getAllOrdered().filter {
            it.docId == "b_sess" && it.mutationType == MutationTypes.CREATE_BOOK_SESSION
        }
        assertEquals(1, manualSessions.size)

        // 2. Forward-turn auto-promotion WANT_TO_READ -> READING starts session telemetry even after prior session closed
        val reopened = harness.documentDao.getById("b_sess")!!
        harness.viewModel.openDocument(reopened)
        advanceUntilIdle()
        harness.viewModel.paginateReaderViewport(480, 680, 1.5f, 1.5f, 84)
        advanceUntilIdle()
        harness.viewModel.setBookStatus("b_sess", BookStatus.WANT_TO_READ)
        advanceUntilIdle()
        harness.viewModel.prevReaderPage()
        advanceUntilIdle()
        assertEquals(BookStatus.WANT_TO_READ, harness.viewModel.uiState.value.activeDoc?.resolvedBookStatus)

        harness.viewModel.nextReaderPage() // Forward-turn auto-promotion -> READING
        advanceUntilIdle()
        assertEquals(BookStatus.READING, harness.viewModel.uiState.value.activeDoc?.resolvedBookStatus)
        now += 75_000L
        harness.viewModel.nextReaderPage()
        advanceUntilIdle()
        harness.viewModel.onBackgroundStop()
        advanceUntilIdle()
        val totalSessions = harness.outboxDao.getAllOrdered().filter {
            it.docId == "b_sess" && it.mutationType == MutationTypes.CREATE_BOOK_SESSION
        }
        assertEquals(2, totalSessions.size)
    }

    @Test
    fun mergeLoadedActiveDoc_finishedAndDnfToWantToReadPreservesWantToReadShelf() = runTest(testDispatcher) {
        val finishedEpub = File(tempDir, "files/books/b_fin_wtr.epub").apply { parentFile?.mkdirs() }
        val dnfEpub = File(tempDir, "files/books/b_dnf_wtr.epub").apply { parentFile?.mkdirs() }
        ReaderTestFixtures.writeMinimalEpub(
            dest = finishedEpub,
            title = "Finished To WTR",
            author = "Tester",
            chapters = listOf("Ch 1" to "<html><body><p>Finished body</p></body></html>"),
        )
        ReaderTestFixtures.writeMinimalEpub(
            dest = dnfEpub,
            title = "DNF To WTR",
            author = "Tester",
            chapters = listOf("Ch 1" to "<html><body><p>DNF body</p></body></html>"),
        )
        val finishedDoc = ReaderDocumentEntity(
            id = "b_fin_wtr",
            kind = DocumentKinds.BOOK,
            location = DocumentLocations.ARCHIVE,
            remoteBookId = "rw_fin_wtr",
            shelf = "finished",
            title = "Finished To WTR",
            localContentPath = finishedEpub.absolutePath,
            isDownloaded = true,
            readingProgress = 1f,
        )
        val dnfDoc = ReaderDocumentEntity(
            id = "b_dnf_wtr",
            kind = DocumentKinds.BOOK,
            location = DocumentLocations.ARCHIVE,
            remoteBookId = "rw_dnf_wtr",
            shelf = "did_not_finish",
            title = "DNF To WTR",
            localContentPath = dnfEpub.absolutePath,
            isDownloaded = true,
            readingProgress = 0.42f,
        )
        val harness = createHarness(
            initialDocs = listOf(finishedDoc, dnfDoc),
            networkOnline = false,
        )
        advanceUntilIdle()

        val observedFinShelves = ArrayList<String?>()
        val observedDnfShelves = ArrayList<String?>()
        val collectJob = backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
            harness.viewModel.uiState
                .map { it.activeDoc?.id to it.activeDoc?.shelf }
                .collect { (id, shelf) ->
                    when (id) {
                        "b_fin_wtr" -> observedFinShelves.add(shelf)
                        "b_dnf_wtr" -> observedDnfShelves.add(shelf)
                    }
                }
        }

        // Open Finished book and immediately transition to WANT_TO_READ before loadDocumentJob runs mergeLoadedActiveDoc
        harness.viewModel.openDocument(finishedDoc)
        observedFinShelves.clear()
        harness.viewModel.setBookStatus("b_fin_wtr", BookStatus.WANT_TO_READ)
        advanceUntilIdle()
        assertTrue(observedFinShelves.isNotEmpty())
        assertTrue("Expected all post-WTR emissions to stay want_to_read, got $observedFinShelves", observedFinShelves.all { it == "want_to_read" })
        assertEquals(BookStatus.WANT_TO_READ, harness.viewModel.uiState.value.activeDoc?.resolvedBookStatus)
        assertEquals(0f, harness.viewModel.uiState.value.activeDoc!!.readingProgress, 0.0001f)

        // Open DNF book and immediately transition to WANT_TO_READ before loadDocumentJob runs mergeLoadedActiveDoc
        harness.viewModel.openDocument(dnfDoc)
        observedDnfShelves.clear()
        harness.viewModel.setBookStatus("b_dnf_wtr", BookStatus.WANT_TO_READ)
        advanceUntilIdle()
        assertTrue(observedDnfShelves.isNotEmpty())
        assertTrue("Expected all post-WTR emissions to stay want_to_read, got $observedDnfShelves", observedDnfShelves.all { it == "want_to_read" })
        assertEquals(BookStatus.WANT_TO_READ, harness.viewModel.uiState.value.activeDoc?.resolvedBookStatus)
        assertEquals(0.42f, harness.viewModel.uiState.value.activeDoc!!.readingProgress, 0.0001f)
        collectJob.cancel()
    }

    @Test
    fun continueReadingBook_tracksLifecycleHooksAndExcludesDoneAndDeletedBooks() = runTest(testDispatcher) {
        var now = DEFAULT_TEST_NOW_MS
        val epub1 = File(tempDir, "files/books/cr_wtr.epub").apply { parentFile?.mkdirs() }
        val epub2 = File(tempDir, "files/books/cr_done.epub").apply { parentFile?.mkdirs() }
        val longBody = (1..420).joinToString(" ") { "ContinueWord$it" }
        ReaderTestFixtures.writeMinimalEpub(
            dest = epub1,
            title = "WTR Book",
            author = "Ada",
            chapters = listOf("Ch 1" to "<html><body><p>$longBody</p></body></html>"),
        )
        ReaderTestFixtures.writeMinimalEpub(
            dest = epub2,
            title = "Done Book",
            author = "Bob",
            chapters = listOf("Ch 1" to "<html><body><p>$longBody</p></body></html>"),
        )
        val wtrBook = ReaderDocumentEntity(
            id = "cr_wtr",
            kind = DocumentKinds.BOOK,
            location = DocumentLocations.LATER,
            remoteBookId = "rw_cr_1",
            shelf = "want_to_read",
            title = "WTR Book",
            author = "Ada",
            localContentPath = epub1.absolutePath,
            isDownloaded = true,
            readingProgress = 0f,
            addedAtMs = 1_000L,
            sortTimestampMs = 1_000L,
        )
        val readingOther = ReaderDocumentEntity(
            id = "cr_other",
            kind = DocumentKinds.BOOK,
            location = DocumentLocations.LATER,
            remoteBookId = "rw_cr_2",
            shelf = "currently_reading",
            title = "Other Reading Book",
            author = "Eve",
            isDownloaded = true,
            readingProgress = 0.25f,
            lastReadAtMs = 5_000L,
            addedAtMs = 2_000L,
            sortTimestampMs = 5_000L,
        )
        val doneBook = ReaderDocumentEntity(
            id = "cr_done",
            kind = DocumentKinds.BOOK,
            location = DocumentLocations.ARCHIVE,
            remoteBookId = "rw_cr_3",
            shelf = "finished",
            title = "Done Book",
            author = "Bob",
            localContentPath = epub2.absolutePath,
            isDownloaded = true,
            readingProgress = 1f,
            lastReadAtMs = 9_000L,
            addedAtMs = 3_000L,
            sortTimestampMs = 9_000L,
        )

        val prefs = InMemoryAppPreferences(lastReadBookId = "cr_wtr")
        val harness = createHarness(
            initialDocs = listOf(wtrBook, readingOther, doneBook),
            nowMs = { now },
            preferences = prefs,
            networkOnline = false,
        )
        advanceUntilIdle()

        // 1. Seeded lastReadBookId resolves immediately on initial library load
        assertEquals("cr_wtr", harness.viewModel.uiState.value.lastReadBookId)
        assertEquals("cr_wtr", harness.viewModel.uiState.value.continueReadingBook?.id)

        // 2. Opening a Finished/DNF book must NOT overwrite lastReadBookId
        harness.viewModel.openDocument(doneBook)
        advanceUntilIdle()
        assertEquals("cr_wtr", prefs.lastReadBookIdFlow.value)
        assertEquals("cr_wtr", harness.viewModel.uiState.value.continueReadingBook?.id)

        // 3. Restarting a Finished book sets lastReadBookId and surfaces it in continueReadingBook
        harness.viewModel.requestConfirmAction(ConfirmAction.READ_BOOK_AGAIN)
        harness.viewModel.confirmPendingAction()
        advanceUntilIdle()
        assertEquals("cr_done", prefs.lastReadBookIdFlow.value)
        assertEquals("cr_done", harness.viewModel.uiState.value.continueReadingBook?.id)

        // 4. Marking active book Finished via confirmPendingAction clears lastReadBookId
        harness.viewModel.requestConfirmAction(ConfirmAction.FINISH_BOOK)
        harness.viewModel.confirmPendingAction()
        advanceUntilIdle()
        assertNull(prefs.lastReadBookIdFlow.value)
        assertNull(harness.viewModel.uiState.value.lastReadBookId)
        // Fallback picks cr_other (READING) over untouched cr_wtr
        assertEquals("cr_other", harness.viewModel.uiState.value.continueReadingBook?.id)

        // 5. Opening cr_wtr, turning a page, and closeReaderToHome optimistically updates continueReadingBook on Frame 0
        now += 10_000L
        harness.viewModel.openDocument(wtrBook)
        advanceUntilIdle()
        assertEquals("cr_wtr", prefs.lastReadBookIdFlow.value)
        harness.viewModel.paginateReaderViewport(480, 680, 1.5f, 1.5f, 84)
        advanceUntilIdle()
        harness.viewModel.nextReaderPage()
        val expectedProgress = harness.viewModel.uiState.value.anchoredProgress
        assertTrue(expectedProgress > 0f)
        harness.viewModel.closeReaderToHome()
        val frame0HomeState = harness.viewModel.uiState.value
        assertEquals(AppRoute.Home, frame0HomeState.route)
        assertEquals("cr_wtr", frame0HomeState.continueReadingBook?.id)
        assertEquals(expectedProgress, frame0HomeState.continueReadingBook!!.readingProgress, 0.0001f)
        assertEquals("currently_reading", frame0HomeState.continueReadingBook!!.shelf)
        advanceUntilIdle()

        // 6. setBookStatus -> WANT_TO_READ clears lastReadBookId when matching; READING sets it
        harness.viewModel.setBookStatus("cr_wtr", BookStatus.WANT_TO_READ)
        advanceUntilIdle()
        assertNull(prefs.lastReadBookIdFlow.value)
        assertEquals("cr_other", harness.viewModel.uiState.value.continueReadingBook?.id)

        harness.viewModel.setBookStatus("cr_wtr", BookStatus.READING)
        advanceUntilIdle()
        assertEquals("cr_wtr", prefs.lastReadBookIdFlow.value)
        assertEquals("cr_wtr", harness.viewModel.uiState.value.continueReadingBook?.id)

        // 7. Evicting a deleted book (404 on open) clears lastReadBookId
        val deletedCloudBook = ReaderDocumentEntity(
            id = "cr_deleted",
            kind = DocumentKinds.BOOK,
            location = DocumentLocations.LATER,
            remoteBookId = "rw_deleted",
            shelf = "want_to_read",
            title = "Deleted Book",
            isDownloaded = false,
        )
        harness.documentDao.upsert(deletedCloudBook)
        advanceUntilIdle()
        val failingHarness = createHarness(
            booksBackend = FakeBooksBackend(deletedRemoteIds = mutableSetOf("cr_deleted")),
            initialDocs = listOf(deletedCloudBook, readingOther),
            nowMs = { now },
            networkOnline = true,
        )
        advanceUntilIdle()
        failingHarness.viewModel.openDocument(deletedCloudBook.copy(tabSlot = TabSlot.BOOKS.name))
        advanceUntilIdle()
        assertNull(failingHarness.preferences.lastReadBookIdFlow.value)
        assertNull(failingHarness.viewModel.uiState.value.lastReadBookId)
        assertEquals("cr_other", failingHarness.viewModel.uiState.value.continueReadingBook?.id)

        // 8. signOutAccount clears lastReadBookId and continueReadingBook
        harness.viewModel.signOutAccount(InMemoryAccountStore.LEGACY_ACCOUNT_ID)
        advanceUntilIdle()
        assertNull(prefs.lastReadBookIdFlow.value)
        assertNull(harness.viewModel.uiState.value.lastReadBookId)
        assertNull(harness.viewModel.uiState.value.continueReadingBook)
    }

    @Test
    fun continueReadingBook_retainsRestartedBookOnImmediateCloseToHomeFrame0() = runTest(testDispatcher) {
        var now = DEFAULT_TEST_NOW_MS
        val epub = File(tempDir, "files/books/cr_restart_frame0.epub").apply { parentFile?.mkdirs() }
        val longBody = (1..420).joinToString(" ") { "RestartWord$it" }
        ReaderTestFixtures.writeMinimalEpub(
            dest = epub,
            title = "Restarted Done Book",
            author = "Bob",
            chapters = listOf("Ch 1" to "<html><body><p>$longBody</p></body></html>"),
        )
        val doneBook = ReaderDocumentEntity(
            id = "cr_restart_done",
            kind = DocumentKinds.BOOK,
            location = DocumentLocations.ARCHIVE,
            remoteBookId = "rw_cr_restart",
            shelf = "finished",
            title = "Restarted Done Book",
            author = "Bob",
            localContentPath = epub.absolutePath,
            isDownloaded = true,
            readingProgress = 1f,
            lastReadAtMs = 9_000L,
            addedAtMs = 3_000L,
            sortTimestampMs = 9_000L,
        )
        val harness = createHarness(
            initialDocs = listOf(doneBook),
            nowMs = { now },
            networkOnline = false,
        )
        advanceUntilIdle()
        assertNull(harness.viewModel.uiState.value.continueReadingBook)

        harness.viewModel.openDocument(doneBook)
        advanceUntilIdle()

        // Restart the finished book and immediately return to Home BEFORE Room sync completes
        now += 5_000L
        harness.viewModel.requestConfirmAction(ConfirmAction.READ_BOOK_AGAIN)
        harness.viewModel.confirmPendingAction()
        harness.viewModel.closeReaderToHome()

        val frame0State = harness.viewModel.uiState.value
        assertEquals(AppRoute.Home, frame0State.route)
        assertEquals("cr_restart_done", frame0State.lastReadBookId)
        assertEquals("cr_restart_done", frame0State.continueReadingBook?.id)
        assertEquals(DocumentLocations.LATER, frame0State.continueReadingBook?.location)
        assertEquals("currently_reading", frame0State.continueReadingBook?.shelf)
        assertEquals(false, frame0State.continueReadingBook?.isDoneBook)
        advanceUntilIdle()
    }

    @Test
    fun openDocument_backfillsMissingSourceUrlForDownloadedLegacyArticle() = runTest(testDispatcher) {
        val htmlFile = File(tempDir, "legacy_no_src.html").apply {
            writeText("""<p>Read <a href="/details">details</a>.</p>""")
        }
        val legacyDoc = ReaderDocumentEntity(
            id = "art_legacy_src",
            kind = DocumentKinds.ARTICLE,
            location = DocumentLocations.LATER,
            title = "Legacy Article",
            sourceName = "Example",
            sourceUrl = null,
            isDownloaded = true,
            localContentPath = htmlFile.absolutePath,
        )
        val harness = createHarness(
            laterBackend = FakeLaterBackend(
                docById = mutableMapOf(
                    "art_legacy_src" to testNormalizedDocument(
                        remoteId = "art_legacy_src",
                        tabSlot = TabSlot.LATER,
                        location = NormalizedArticleLocation.LATER,
                        sourceUrl = "https://example.com/articles/legacy",
                        title = "Legacy Article",
                    ),
                ),
            ),
            initialDocs = listOf(legacyDoc),
        )
        advanceUntilIdle()

        harness.viewModel.openDocument(legacyDoc)
        advanceUntilIdle()

        val state = harness.viewModel.uiState.value
        assertEquals("https://example.com/articles/legacy", state.activeDoc?.sourceUrl)
        assertEquals("https://example.com/articles/legacy", harness.documentDao.getById("art_legacy_src")?.sourceUrl)
        val headerHeading = state.parsedDocument?.blocks?.firstOrNull() as? com.epod.reader.engine.DocBlock.Heading
        assertEquals("https://example.com/articles/legacy", headerHeading?.linkUrl)
        val bodyPara = state.parsedDocument?.blocks?.filterIsInstance<com.epod.reader.engine.DocBlock.Paragraph>()?.single()
        assertEquals(
            listOf(com.epod.reader.engine.InlineLinkSpan(5, 12, "https://example.com/details")),
            bodyPara?.text?.links,
        )
    }

    @Test
    fun openLinkActionSheet_dismissesOnBackVolumeAndNonEInkAndSavesToLaterViaOutbox() = runTest(testDispatcher) {
        val htmlFile = File(tempDir, "link_sheet_article.html").apply {
            writeText(
                "<p>${"First page paragraph with enough text to paginate cleanly across pages. ".repeat(18)}</p>" +
                    "<p>${"Second page paragraph with more reading content to verify page flips stay blocked. ".repeat(18)}</p>",
            )
        }
        val doc = ReaderDocumentEntity(
            id = "art_link_sheet",
            kind = DocumentKinds.ARTICLE,
            location = DocumentLocations.LATER,
            title = "Link Sheet Article",
            sourceName = "Example",
            isDownloaded = true,
            localContentPath = htmlFile.absolutePath,
        )
        val laterBackend = FakeLaterBackend()
        val harness = createHarness(
            laterBackend = laterBackend,
            initialDocs = listOf(doc),
        )
        advanceUntilIdle()

        harness.viewModel.openDocument(doc)
        advanceUntilIdle()
        harness.viewModel.paginateReaderViewport(320, 480, 1.5f, 1.5f, 64)
        advanceUntilIdle()
        assertTrue((harness.viewModel.uiState.value.paginatedDocument?.pageCount ?: 0) >= 2)

        // openLinkActionSheet normalizes URL and clears overlay/formatting/confirm states
        harness.viewModel.toggleFormattingSheet()
        harness.viewModel.requestConfirmAction(ConfirmAction.ARCHIVE_ARTICLE)
        harness.viewModel.openLinkActionSheet("  https://example.com/sub post  ")
        val openedState = harness.viewModel.uiState.value
        assertEquals("https://example.com/sub%20post", openedState.selectedLinkUrl)
        assertFalse(openedState.showOverlay)
        assertFalse(openedState.showFormattingSheet)
        assertEquals(ConfirmAction.NONE, openedState.confirmAction)

        // Unsafe URLs are ignored
        harness.viewModel.dismissLinkActionSheet()
        harness.viewModel.openLinkActionSheet("javascript:alert(1)")
        assertNull(harness.viewModel.uiState.value.selectedLinkUrl)

        // navigateBack dismisses selectedLinkUrl without closing the reader
        harness.viewModel.openLinkActionSheet("https://example.com/back-dismiss")
        assertEquals("https://example.com/back-dismiss", harness.viewModel.uiState.value.selectedLinkUrl)
        harness.viewModel.navigateBack()
        assertNull(harness.viewModel.uiState.value.selectedLinkUrl)
        assertEquals(AppRoute.Reader("art_link_sheet"), harness.viewModel.uiState.value.route)

        // Volume Down / Volume Up dismiss selectedLinkUrl instead of flipping pages
        assertEquals(0, harness.viewModel.uiState.value.currentReaderPage)
        harness.viewModel.openLinkActionSheet("https://example.com/vol-down")
        assertTrue(harness.viewModel.onVolumeDownPressed())
        assertNull(harness.viewModel.uiState.value.selectedLinkUrl)
        assertEquals(0, harness.viewModel.uiState.value.currentReaderPage)

        // Flip to page 1 normally, then verify Volume Up dismisses sheet without stepping back to page 0
        assertTrue(harness.viewModel.onVolumeDownPressed())
        assertEquals(1, harness.viewModel.uiState.value.currentReaderPage)
        harness.viewModel.openLinkActionSheet("https://example.com/vol-up")
        assertTrue(harness.viewModel.onVolumeUpPressed())
        assertNull(harness.viewModel.uiState.value.selectedLinkUrl)
        assertEquals(1, harness.viewModel.uiState.value.currentReaderPage)

        // setNonEInkMode(true) clears selectedLinkUrl
        harness.viewModel.openLinkActionSheet("https://example.com/noneink-clear")
        assertEquals("https://example.com/noneink-clear", harness.viewModel.uiState.value.selectedLinkUrl)
        harness.viewModel.setNonEInkMode(true)
        advanceUntilIdle()
        assertTrue(harness.viewModel.uiState.value.nonEInkMode)
        assertNull(harness.viewModel.uiState.value.selectedLinkUrl)
        harness.viewModel.setNonEInkMode(false)
        advanceUntilIdle()

        // saveLinkUrlToLater clears selectedLinkUrl and flushes saveDocumentUrl(..., "later") via sync_outbox
        harness.viewModel.openLinkActionSheet("https://example.com/saved-target")
        harness.viewModel.saveLinkUrlToLater("https://example.com/saved-target")
        assertNull(harness.viewModel.uiState.value.selectedLinkUrl)
        advanceUntilIdle()
        assertTrue(laterBackend.savedUrls.contains("https://example.com/saved-target"))
        assertTrue(harness.outboxDao.getAllOrdered().isEmpty())
    }

    @Test
    fun openLinkActionSheet_pausesReadingPaceTrackerAndResumesCleanlyAfterDismissal() = runTest(testDispatcher) {
        var clockMs = 1_800_000_000_000L
        val pageChunk = { prefix: String ->
            List(28) { "$prefix sentence $it with enough characters to fill a full reader page cleanly." }.joinToString(" ")
        }
        val htmlFile = File(tempDir, "link_sheet_pace.html").apply {
            writeText(
                "<p>${pageChunk("Alpha")}</p>" +
                    "<p>${pageChunk("Beta")}</p>" +
                    "<p>${pageChunk("Gamma")}</p>" +
                    "<p>${pageChunk("Delta")}</p>",
            )
        }
        val doc = ReaderDocumentEntity(
            id = "art_link_pace",
            kind = DocumentKinds.ARTICLE,
            location = DocumentLocations.LATER,
            title = "Link Pace Article",
            sourceName = "Example",
            isDownloaded = true,
            localContentPath = htmlFile.absolutePath,
        )
        val harness = createHarness(
            initialDocs = listOf(doc),
            nowMs = { clockMs },
            sessionTracker = ReadingSessionTracker(nowMs = { clockMs }),
        )
        advanceUntilIdle()

        harness.viewModel.openDocument(doc)
        advanceUntilIdle()
        harness.viewModel.paginateReaderViewport(320, 480, 1.5f, 1.5f, 64)
        advanceUntilIdle()
        assertTrue((harness.viewModel.uiState.value.paginatedDocument?.pageCount ?: 0) >= 4)
        assertEquals(ReadingPaceTracker.DEFAULT_CHARS_PER_MINUTE, harness.viewModel.uiState.value.readingCharsPerMinute, 0.01f)

        // 1. Short sheet pause via openLinkActionSheet -> saveLinkUrlToLater excludes sheet-open dwell from activeMs
        clockMs += 1_000L
        harness.viewModel.openLinkActionSheet("https://example.com/pause-short")
        assertEquals("https://example.com/pause-short", harness.viewModel.uiState.value.selectedLinkUrl)
        clockMs += 60_000L
        harness.viewModel.saveLinkUrlToLater("https://example.com/pause-short")
        assertNull(harness.viewModel.uiState.value.selectedLinkUrl)
        clockMs += 1_000L // total activeMs = 2_000L (< MIN_DWELL_MS 2_500L), despite 62s wall clock
        harness.viewModel.nextReaderPage()
        advanceUntilIdle()
        assertEquals(1, harness.viewModel.uiState.value.currentReaderPage)
        assertEquals(ReadingPaceTracker.DEFAULT_CHARS_PER_MINUTE, harness.viewModel.uiState.value.readingCharsPerMinute, 0.01f)
        assertEquals(ReadingPaceTracker.DEFAULT_CHARS_PER_MINUTE, harness.preferences.readingCharsPerMinute(HomeTabKey.LATER), 0.01f)

        // 2. Long sheet pause (> MAX_DWELL_MS) invalidates current page even when active dwell before/after is >= 2.5s
        clockMs += 5_000L
        harness.viewModel.openLinkActionSheet("https://example.com/pause-long")
        clockMs += ReadingPaceTracker.MAX_DWELL_MS + 10_000L
        harness.viewModel.dismissLinkActionSheet()
        assertNull(harness.viewModel.uiState.value.selectedLinkUrl)
        clockMs += 5_000L
        harness.viewModel.nextReaderPage()
        advanceUntilIdle()
        assertEquals(2, harness.viewModel.uiState.value.currentReaderPage)
        assertEquals(ReadingPaceTracker.DEFAULT_CHARS_PER_MINUTE, harness.viewModel.uiState.value.readingCharsPerMinute, 0.01f)
        assertEquals(ReadingPaceTracker.DEFAULT_CHARS_PER_MINUTE, harness.preferences.readingCharsPerMinute(HomeTabKey.LATER), 0.01f)

        // 3. Normal reading dwell on page 2 after dismissal resumes pace tracking cleanly
        clockMs += 45_000L
        harness.viewModel.nextReaderPage()
        advanceUntilIdle()
        assertEquals(3, harness.viewModel.uiState.value.currentReaderPage)
        val updatedCpm = harness.viewModel.uiState.value.readingCharsPerMinute
        assertTrue(
            "Expected LATER CPM < default after normal 45s read post-dismissal, got $updatedCpm",
            updatedCpm < ReadingPaceTracker.DEFAULT_CHARS_PER_MINUTE,
        )
        assertEquals(updatedCpm, harness.preferences.readingCharsPerMinute(HomeTabKey.LATER), 0.01f)
    }

    @Test
    fun connectSourceReauth_readwiseTokenMismatchPromptsUserAndFeedbinGReaderLockIdentity() = runTest(testDispatcher) {
        val oldReadwise = InMemoryAccountStore.readwiseLegacyRecord(
            token = "old_tok_1234",
            id = AccountId("rw_1"),
            needsReauth = true,
        )
        val feedbinAcc = AccountRecord(
            id = AccountId("fb_1"),
            provider = ProviderType.FEEDBIN,
            displayLabel = "reader@example.com",
            serverHost = "api.feedbin.com",
            credentials = AuthCredentials.FeedbinBasic("reader@example.com", "old_pass"),
            needsReauth = true,
        )
        val greaderAcc = AccountRecord(
            id = AccountId("gr_1"),
            provider = ProviderType.GREADER,
            displayLabel = "alice @ miniflux.example.com",
            serverHost = "miniflux.example.com",
            credentials = AuthCredentials.GReaderAuth(
                preset = GReaderPreset.MINIFLUX,
                serverBaseUrl = "https://miniflux.example.com",
                username = "alice",
                password = "old_api_password",
                authToken = "auth_tok",
            ),
            needsReauth = true,
        )
        val accountStore = InMemoryAccountStore(
            com.epod.reader.backends.auth.AccountStoreSnapshot(
                version = 1,
                legacyMigrationDone = true,
                accounts = listOf(oldReadwise, feedbinAcc, greaderAcc),
                tabBindings = mapOf(
                    TabSlot.FEED to feedbinAcc.id,
                    TabSlot.LATER to oldReadwise.id,
                    TabSlot.BOOKS to oldReadwise.id,
                ),
            ),
        )
        val feedBackend = FakeFeedBackend()
        val laterBackend = FakeLaterBackend()
        val booksBackend = FakeBooksBackend()
        val registry = FakeBackendRegistry(
            listOf(
                FakeBackendProvider(
                    descriptor = BackendDescriptor(
                        provider = ProviderType.READWISE,
                        displayName = "Readwise",
                        supportedTabs = ProviderType.READWISE.supportedTabs,
                        authSpec = AuthSpec.TokenAuth("ACCESS TOKEN", "help", true),
                        capabilitiesByTab = mapOf(
                            TabSlot.LATER to laterBackend.capabilities,
                            TabSlot.BOOKS to booksBackend.capabilities,
                        ),
                    ),
                    feed = feedBackend,
                    later = laterBackend,
                    books = booksBackend,
                    authHandler = { submission ->
                        val tok = (submission as AuthSubmission.Token).rawToken
                        AuthVerificationResult.Success(
                            displayLabel = maskReadwiseToken(tok),
                            serverHost = "readwise.io",
                            credentials = AuthCredentials.ReadwiseToken(tok, sha256Hex(tok)),
                        )
                    },
                ),
                FakeBackendProvider(
                    descriptor = BackendDescriptor(
                        provider = ProviderType.FEEDBIN,
                        displayName = "Feedbin",
                        supportedTabs = ProviderType.FEEDBIN.supportedTabs,
                        authSpec = AuthSpec.BasicAuth("Email", "Password", "help"),
                        capabilitiesByTab = mapOf(TabSlot.FEED to feedBackend.capabilities),
                    ),
                    feed = feedBackend,
                    later = laterBackend,
                    books = booksBackend,
                ),
                FakeBackendProvider(
                    descriptor = BackendDescriptor(
                        provider = ProviderType.GREADER,
                        displayName = "Google Reader API",
                        supportedTabs = ProviderType.GREADER.supportedTabs,
                        authSpec = AuthSpec.GReaderLogin(GReaderPreset.entries, "help"),
                        capabilitiesByTab = mapOf(TabSlot.FEED to feedBackend.capabilities),
                    ),
                    feed = feedBackend,
                    later = laterBackend,
                    books = booksBackend,
                ),
            ),
        )
        val harness = createHarness(
            accountStore = accountStore,
            feedBackend = feedBackend,
            laterBackend = laterBackend,
            booksBackend = booksBackend,
            backendRegistry = registry,
        )
        advanceUntilIdle()

        // 1. Re-auth Readwise with a different token shows mismatch prompt
        harness.viewModel.openConnectSource(
            provider = ProviderType.READWISE,
            targetTab = TabSlot.LATER,
            reauthAccountId = oldReadwise.id,
            returnToAccounts = true,
        )
        harness.viewModel.updateConnectSourceToken("new_rotated_tok_5678")
        harness.viewModel.submitConnectSource()
        advanceUntilIdle()
        val promptState = harness.viewModel.uiState.value.connectSourceState!!
        assertNotNull(promptState.readwiseMismatchPrompt)
        assertEquals(oldReadwise.id, promptState.readwiseMismatchPrompt!!.existingAccountId)
        assertTrue(harness.accountStore.accountFor(oldReadwise.id)!!.needsReauth)

        // Rotated token confirmation keeps existing AccountId and clears needsReauth
        harness.viewModel.confirmReadwiseRotatedTokenReauth()
        advanceUntilIdle()
        assertEquals(AppRoute.Accounts, harness.viewModel.uiState.value.route)
        val updatedOld = harness.accountStore.accountFor(oldReadwise.id)!!
        assertFalse(updatedOld.needsReauth)
        val updatedReadwiseCreds = updatedOld.credentials as AuthCredentials.ReadwiseToken
        assertEquals("new_rotated_tok_5678", updatedReadwiseCreds.token)
        assertEquals(sha256Hex("new_rotated_tok_5678"), updatedReadwiseCreds.tokenSha256)

        // Different account confirmation creates a distinct AccountId and rebinds target tab without wiping BOOKS
        harness.viewModel.openConnectSource(
            provider = ProviderType.READWISE,
            targetTab = TabSlot.LATER,
            reauthAccountId = oldReadwise.id,
        )
        harness.viewModel.updateConnectSourceToken("second_acct_9999")
        harness.viewModel.submitConnectSource()
        advanceUntilIdle()
        assertNotNull(harness.viewModel.uiState.value.connectSourceState?.readwiseMismatchPrompt)
        harness.viewModel.confirmReadwiseDifferentAccountReauth()
        advanceUntilIdle()
        val boundLaterId = harness.accountStore.bindingFor(TabSlot.LATER)!!
        assertTrue(boundLaterId != oldReadwise.id)
        assertEquals(oldReadwise.id, harness.accountStore.bindingFor(TabSlot.BOOKS))
        assertEquals(4, harness.accountStore.stateFlow.value.accounts.size)

        // 2. Feedbin and GReader re-auth pre-fill and lock identity fields
        harness.viewModel.openConnectSource(
            provider = ProviderType.FEEDBIN,
            targetTab = TabSlot.FEED,
            reauthAccountId = feedbinAcc.id,
        )
        val fbConnect = harness.viewModel.uiState.value.connectSourceState!!
        assertTrue(fbConnect.isIdentityLocked)
        assertEquals("reader@example.com", fbConnect.email)
        harness.viewModel.updateConnectSourceEmail("hacker@example.com")
        assertEquals("reader@example.com", harness.viewModel.uiState.value.connectSourceState!!.email)

        harness.viewModel.openConnectSource(
            provider = ProviderType.GREADER,
            targetTab = TabSlot.FEED,
            reauthAccountId = greaderAcc.id,
        )
        val grConnect = harness.viewModel.uiState.value.connectSourceState!!
        assertTrue(grConnect.isIdentityLocked)
        assertEquals(GReaderPreset.MINIFLUX, grConnect.gReaderPreset)
        assertEquals("https://miniflux.example.com", grConnect.serverUrl)
        assertEquals("alice", grConnect.username)
        harness.viewModel.selectConnectSourceGReaderPreset(GReaderPreset.FRESHRSS)
        harness.viewModel.updateConnectSourceServerUrl("https://other.example.com")
        harness.viewModel.updateConnectSourceUsername("bob")
        val grAfterLockedEdits = harness.viewModel.uiState.value.connectSourceState!!
        assertEquals(GReaderPreset.MINIFLUX, grAfterLockedEdits.gReaderPreset)
        assertEquals("https://miniflux.example.com", grAfterLockedEdits.serverUrl)
        assertEquals("alice", grAfterLockedEdits.username)
    }

    @Test
    fun accountsScreenHelpers_buildTabConnectOptions_andAccountLifecycleNavigation() = runTest(testDispatcher) {
        val readwiseDescriptor = BackendDescriptor(
            provider = ProviderType.READWISE,
            displayName = "Readwise",
            supportedTabs = ProviderType.READWISE.supportedTabs,
            authSpec = AuthSpec.TokenAuth("ACCESS TOKEN", "help", true),
            capabilitiesByTab = mapOf(
                TabSlot.FEED to TEST_READWISE_FEED_CAPS,
                TabSlot.LATER to TEST_READWISE_LATER_CAPS,
                TabSlot.BOOKS to TEST_READWISE_BOOKS_CAPS,
            ),
        )
        assertEquals(
            listOf("Login to Readwise"),
            buildTabConnectOptions(
                tab = TabSlot.FEED,
                descriptorsForTab = listOf(readwiseDescriptor),
                accounts = emptyList(),
                includeLoginAnother = true,
            ).map { it.label },
        )

        val healthy = InMemoryAccountStore.readwiseLegacyRecord("tok_abcd", AccountId("rw_ok"), needsReauth = false)
        val expired = InMemoryAccountStore.readwiseLegacyRecord("tok_efgh", AccountId("rw_exp"), needsReauth = true)
        val options = buildTabConnectOptions(
            tab = TabSlot.FEED,
            descriptorsForTab = listOf(readwiseDescriptor),
            accounts = listOf(healthy, expired),
            includeLoginAnother = true,
        )
        assertEquals(
            listOf(
                "Use Readwise (${maskReadwiseToken("tok_abcd")})",
                "Re-sign in to Readwise (${maskReadwiseToken("tok_efgh")})",
                "Login to another Readwise account",
            ),
            options.map { it.label },
        )
        assertTrue((options[0] as TabConnectOption.UseAccount).isPrimary.not())

        // Back navigation from ConnectSource returns to Accounts when returnToAccounts = true
        val accountStore = InMemoryAccountStore.singleAccount(healthy, TabSlot.FEED)
        val harness = createHarness(accountStore = accountStore)
        advanceUntilIdle()
        assertEquals("Accounts (1)", harness.viewModel.uiState.value.accountsButtonLabel)

        harness.viewModel.openAccounts()
        assertEquals(AppRoute.Accounts, harness.viewModel.uiState.value.route)

        harness.viewModel.openConnectSource(
            provider = ProviderType.READWISE,
            targetTab = TabSlot.LATER,
            returnToAccounts = true,
        )
        assertTrue(harness.viewModel.uiState.value.route is AppRoute.ConnectSource)
        harness.viewModel.navigateBack()
        assertEquals(AppRoute.Accounts, harness.viewModel.uiState.value.route)

        harness.viewModel.useAccountForTab(TabSlot.LATER, healthy.id)
        advanceUntilIdle()
        assertEquals(healthy.id, harness.accountStore.bindingFor(TabSlot.LATER))

        harness.viewModel.disconnectTab(TabSlot.LATER)
        advanceUntilIdle()
        assertNull(harness.accountStore.bindingFor(TabSlot.LATER))

        harness.viewModel.signOutAccount(healthy.id)
        advanceUntilIdle()
        assertFalse(harness.viewModel.uiState.value.hasAnyConfiguredTab)
        assertEquals("Accounts", harness.viewModel.uiState.value.accountsButtonLabel)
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
    fun readerBottomOverlayBar_sixIconsFitInside320dpAndUnconfiguredTabVolumeKeysAreNoOps() = runTest(testDispatcher) {
        val visibleCount = countReaderBottomBarActions(
            hasToc = true,
            isFeedDoc = true,
            isBook = false,
            showFetchFullArticle = true,
        )
        assertEquals(6, visibleCount)
        val spacingDp = resolveReaderBottomBarButtonSpacingDp(visibleCount)
        assertEquals(8, spacingDp)
        val barWidthDp = visibleCount * 40 + (visibleCount - 1) * spacingDp + 20
        assertTrue("Expected 6-icon overlay bar <= 320dp, was $barWidthDp", barWidthDp <= 320)

        // Unconfigured Feed tab must ignore volume-key page turns cleanly
        val unconfiguredHarness = createHarness(accountStore = InMemoryAccountStore.empty())
        advanceUntilIdle()
        assertFalse(unconfiguredHarness.viewModel.uiState.value.isTabConfigured(TabSlot.FEED))
        assertFalse(unconfiguredHarness.viewModel.onVolumeDownPressed())
        assertFalse(unconfiguredHarness.viewModel.onVolumeUpPressed())
    }

    @Test
    fun switchingBoundFeedTabToDifferentAccount_clearsSessionSeenIdsAndBumpsScrollResetGeneration() = runTest(testDispatcher) {
        val acc1 = InMemoryAccountStore.readwiseLegacyRecord("tok_feed_1", AccountId("rw_feed_1"))
        val accExisting = InMemoryAccountStore.readwiseLegacyRecord("tok_existing_4", AccountId("rw_existing_4"))
        val accountStore = InMemoryAccountStore(
            com.epod.reader.backends.auth.AccountStoreSnapshot(
                version = 1,
                legacyMigrationDone = true,
                accounts = listOf(acc1, accExisting),
                tabBindings = mapOf(
                    TabSlot.FEED to acc1.id,
                    TabSlot.LATER to null,
                    TabSlot.BOOKS to null,
                ),
            ),
        )
        val feedBackend = FakeFeedBackend()
        val laterBackend = FakeLaterBackend()
        val booksBackend = FakeBooksBackend()
        val registry = FakeBackendRegistry(
            listOf(
                FakeBackendProvider(
                    descriptor = BackendDescriptor(
                        provider = ProviderType.READWISE,
                        displayName = "Readwise",
                        supportedTabs = ProviderType.READWISE.supportedTabs,
                        authSpec = AuthSpec.TokenAuth("ACCESS TOKEN", "help", true),
                        capabilitiesByTab = mapOf(
                            TabSlot.FEED to feedBackend.capabilities,
                            TabSlot.LATER to laterBackend.capabilities,
                            TabSlot.BOOKS to booksBackend.capabilities,
                        ),
                    ),
                    feed = feedBackend,
                    later = laterBackend,
                    books = booksBackend,
                    authHandler = { submission ->
                        val tok = (submission as AuthSubmission.Token).rawToken
                        AuthVerificationResult.Success(
                            displayLabel = maskReadwiseToken(tok),
                            serverHost = "readwise.io",
                            credentials = AuthCredentials.ReadwiseToken(tok, sha256Hex(tok)),
                        )
                    },
                ),
            ),
        )
        val initialFeedDocs = (1..6).map { idx ->
            ReaderDocumentEntity(
                id = "feed_sw_$idx",
                tabSlot = TabSlot.FEED.name,
                accountId = acc1.id.value,
                kind = DocumentKinds.ARTICLE,
                location = DocumentLocations.FEED,
                title = "Feed Switch Item $idx",
                isSeen = false,
                feedPublishedAtMs = idx * 1_000L,
            )
        }
        val harness = createHarness(
            accountStore = accountStore,
            feedBackend = feedBackend,
            laterBackend = laterBackend,
            booksBackend = booksBackend,
            backendRegistry = registry,
            initialDocs = initialFeedDocs,
        )
        advanceUntilIdle()

        // Populate sessionSeenIds on FEED
        harness.viewModel.setFeedUnseenPage(1)
        advanceTimeBy(400L)
        assertTrue(harness.viewModel.uiState.value.sessionSeenIds.isNotEmpty())
        val genBeforeNewAccountReplace = harness.viewModel.uiState.value.feedUnseenScrollResetGeneration

        // 1. New-account replace on bound FEED tab clears sessionSeenIds and bumps feedUnseenScrollResetGeneration
        harness.viewModel.openConnectSource(provider = ProviderType.READWISE, targetTab = TabSlot.FEED)
        harness.viewModel.updateConnectSourceToken("tok_feed_new_2")
        harness.viewModel.submitConnectSource()
        advanceUntilIdle()
        val acc2Id = harness.accountStore.bindingFor(TabSlot.FEED)!!
        assertTrue(acc2Id != acc1.id)
        assertTrue(harness.viewModel.uiState.value.sessionSeenIds.isEmpty())
        assertTrue(harness.viewModel.uiState.value.feedUnseenScrollResetGeneration > genBeforeNewAccountReplace)

        // Populate sessionSeenIds again under acc2
        val acc2Docs = (1..6).map { idx ->
            ReaderDocumentEntity(
                id = "feed_sw2_$idx",
                tabSlot = TabSlot.FEED.name,
                accountId = acc2Id.value,
                kind = DocumentKinds.ARTICLE,
                location = DocumentLocations.FEED,
                title = "Feed Switch 2 Item $idx",
                isSeen = false,
                feedPublishedAtMs = idx * 1_000L,
            )
        }
        harness.documentDao.upsertAll(acc2Docs)
        advanceUntilIdle()
        harness.viewModel.setFeedUnseenPage(1)
        advanceTimeBy(400L)
        assertTrue(harness.viewModel.uiState.value.sessionSeenIds.isNotEmpty())
        val genBeforeReauthSwitch = harness.viewModel.uiState.value.feedUnseenScrollResetGeneration

        // 2. confirmReadwiseDifferentAccountReauth on bound FEED tab clears sessionSeenIds and bumps generation
        harness.viewModel.openConnectSource(
            provider = ProviderType.READWISE,
            targetTab = TabSlot.FEED,
            reauthAccountId = acc2Id,
        )
        harness.viewModel.updateConnectSourceToken("tok_feed_diff_3")
        harness.viewModel.submitConnectSource()
        advanceUntilIdle()
        assertNotNull(harness.viewModel.uiState.value.connectSourceState?.readwiseMismatchPrompt)
        harness.viewModel.confirmReadwiseDifferentAccountReauth()
        advanceUntilIdle()
        val acc3Id = harness.accountStore.bindingFor(TabSlot.FEED)!!
        assertTrue(acc3Id != acc2Id)
        assertTrue(harness.viewModel.uiState.value.sessionSeenIds.isEmpty())
        assertTrue(harness.viewModel.uiState.value.feedUnseenScrollResetGeneration > genBeforeReauthSwitch)

        // Populate sessionSeenIds again under acc3, then switch FEED to matchingExisting accExisting
        val acc3Docs = (1..6).map { idx ->
            ReaderDocumentEntity(
                id = "feed_sw3_$idx",
                tabSlot = TabSlot.FEED.name,
                accountId = acc3Id.value,
                kind = DocumentKinds.ARTICLE,
                location = DocumentLocations.FEED,
                title = "Feed Switch 3 Item $idx",
                isSeen = false,
                feedPublishedAtMs = idx * 1_000L,
            )
        }
        harness.documentDao.upsertAll(acc3Docs)
        advanceUntilIdle()
        harness.viewModel.setFeedUnseenPage(1)
        advanceTimeBy(400L)
        assertTrue(harness.viewModel.uiState.value.sessionSeenIds.isNotEmpty())
        val genBeforeMatchingSwitch = harness.viewModel.uiState.value.feedUnseenScrollResetGeneration

        // 3. Matching-existing account switch on bound FEED tab clears sessionSeenIds and bumps generation
        harness.viewModel.openConnectSource(provider = ProviderType.READWISE, targetTab = TabSlot.FEED)
        harness.viewModel.updateConnectSourceToken("tok_existing_4")
        harness.viewModel.submitConnectSource()
        advanceUntilIdle()
        assertEquals(accExisting.id, harness.accountStore.bindingFor(TabSlot.FEED))
        assertTrue(harness.viewModel.uiState.value.sessionSeenIds.isEmpty())
        assertTrue(harness.viewModel.uiState.value.feedUnseenScrollResetGeneration > genBeforeMatchingSwitch)
    }

    private data class Harness(
        val viewModel: ReaderViewModel,
        val accountStore: InMemoryAccountStore,
        val feedBackend: FakeFeedBackend,
        val laterBackend: FakeLaterBackend,
        val booksBackend: FakeBooksBackend,
        val assetDownloader: FakeAssetDownloader,
        val documentDao: InMemoryReaderDocumentDao,
        val outboxDao: InMemoryOutboxDao,
        val preferences: InMemoryAppPreferences,
    )

    private fun createHarness(
        accountStore: InMemoryAccountStore = InMemoryAccountStore.readwiseLegacy("tok"),
        feedBackend: FakeFeedBackend = FakeFeedBackend(),
        laterBackend: FakeLaterBackend = FakeLaterBackend(docById = feedBackend.docById),
        booksBackend: FakeBooksBackend = FakeBooksBackend(docById = feedBackend.docById),
        assetDownloader: FakeAssetDownloader = FakeAssetDownloader(),
        backendRegistry: FakeBackendRegistry = FakeBackendRegistry.readwiseOnly(
            feedBackend = feedBackend,
            laterBackend = laterBackend,
            booksBackend = booksBackend,
        ),
        initialDocs: List<ReaderDocumentEntity> = emptyList(),
        nowMs: () -> Long = { DEFAULT_TEST_NOW_MS },
        sessionTracker: ReadingSessionTracker = ReadingSessionTracker(nowMs = nowMs),
        preferences: InMemoryAppPreferences = InMemoryAppPreferences(),
        networkOnline: Boolean = true,
        customFontStore: CustomFontStore? = null,
    ): Harness {
        val normalizedInitialDocs = initialDocs.map { doc ->
            val inferredTab = when {
                doc.kind == DocumentKinds.BOOK -> TabSlot.BOOKS.name
                doc.location == DocumentLocations.FEED -> TabSlot.FEED.name
                else -> TabSlot.LATER.name
            }
            if (doc.tabSlot == TabSlot.LATER.name && inferredTab != TabSlot.LATER.name) {
                doc.copy(tabSlot = inferredTab)
            } else {
                doc
            }
        }
        val syncHarness = TestSyncHarness(
            tempDir = tempDir,
            ioDispatcher = testDispatcher,
            accountStore = accountStore,
            documentDao = InMemoryReaderDocumentDao(normalizedInitialDocs),
            outboxDao = InMemoryOutboxDao(),
            preferences = preferences,
            networkMonitor = FakeNetworkMonitor(
                NetworkState(isConnected = networkOnline, isUnmeteredWifi = networkOnline),
            ),
            assetDownloader = assetDownloader,
            feedBackend = feedBackend,
            laterBackend = laterBackend,
            booksBackend = booksBackend,
            backendRegistry = backendRegistry,
            nowMs = nowMs,
            sessionTracker = sessionTracker,
        )
        val pageLayoutEngine = PageLayoutEngine(measurer = DeterministicTestMeasurer())

        val vm = ReaderViewModel(
            accountStore = accountStore,
            backendRegistry = backendRegistry,
            outboxDao = syncHarness.outboxDao,
            preferences = preferences,
            documentDao = syncHarness.documentDao,
            syncCoordinator = syncHarness.syncCoordinator,
            downloadManager = syncHarness.downloadManager,
            artworkRepository = syncHarness.artworkRepository,
            sessionTracker = sessionTracker,
            pageLayoutEngine = pageLayoutEngine,
            ioDispatcher = testDispatcher,
            defaultDispatcher = testDispatcher,
            nowMs = nowMs,
            customFontStore = customFontStore,
        )
        return Harness(
            viewModel = vm,
            accountStore = accountStore,
            feedBackend = feedBackend,
            laterBackend = laterBackend,
            booksBackend = booksBackend,
            assetDownloader = assetDownloader,
            documentDao = syncHarness.documentDao,
            outboxDao = syncHarness.outboxDao,
            preferences = preferences,
        )
    }

    @Test
    fun connectSource_cancelOrNavigateAwayMidAuth_abortsMutationsAndTracksAuthCommitSeqOnlyOnSuccess() = runTest(testDispatcher) {
        val accOld = InMemoryAccountStore.readwiseLegacyRecord("old_tok", AccountId("rw_old"))
        val accOther = InMemoryAccountStore.readwiseLegacyRecord("other_tok", AccountId("rw_other"))
        val accountStore = InMemoryAccountStore(
            com.epod.reader.backends.auth.AccountStoreSnapshot(
                version = 1,
                legacyMigrationDone = true,
                accounts = listOf(accOld, accOther),
                tabBindings = mapOf(
                    TabSlot.FEED to accOld.id,
                    TabSlot.LATER to null,
                    TabSlot.BOOKS to null,
                ),
            ),
        )
        val feedBackend = FakeFeedBackend()
        val laterBackend = FakeLaterBackend()
        val booksBackend = FakeBooksBackend()
        var authEntered = CompletableDeferred<Unit>()
        var authResultGate = CompletableDeferred<AuthVerificationResult>()
        val registry = FakeBackendRegistry.readwiseOnly(feedBackend, laterBackend, booksBackend) {
            authEntered.complete(Unit)
            authResultGate.await()
        }
        val harness = createHarness(
            accountStore = accountStore,
            feedBackend = feedBackend,
            laterBackend = laterBackend,
            booksBackend = booksBackend,
            backendRegistry = registry,
        )
        advanceUntilIdle()
        assertEquals(0L, harness.viewModel.uiState.value.connectSourceAuthCommitSeq)

        // 1. Navigate back mid-suspended authenticate(): cancels auth, keeps old binding, seq stays 0
        harness.viewModel.openConnectSource(provider = ProviderType.READWISE, targetTab = TabSlot.FEED, returnToAccounts = false)
        harness.viewModel.updateConnectSourceToken("new_tok_1")
        harness.viewModel.submitConnectSource()
        authEntered.await()

        harness.viewModel.navigateBack()
        assertEquals(AppRoute.Home, harness.viewModel.uiState.value.route)
        authResultGate.complete(
            AuthVerificationResult.Success(
                displayLabel = "Token ••••ok_1",
                serverHost = "readwise.io",
                credentials = AuthCredentials.ReadwiseToken("new_tok_1", sha256Hex("new_tok_1")),
            ),
        )
        advanceUntilIdle()
        assertEquals(accOld.id, harness.accountStore.bindingFor(TabSlot.FEED))
        assertEquals(2, harness.accountStore.stateFlow.value.accounts.size)
        assertEquals(AppRoute.Home, harness.viewModel.uiState.value.route)
        assertEquals(0L, harness.viewModel.uiState.value.connectSourceAuthCommitSeq)

        // 2. Switching via useAccountForTab mid-auth cancels in-flight auth and bumps sessionId
        authEntered = CompletableDeferred()
        authResultGate = CompletableDeferred()
        harness.viewModel.openConnectSource(provider = ProviderType.READWISE, targetTab = TabSlot.LATER, returnToAccounts = true)
        harness.viewModel.updateConnectSourceToken("new_tok_2")
        harness.viewModel.submitConnectSource()
        authEntered.await()

        harness.viewModel.useAccountForTab(TabSlot.LATER, accOther.id)
        authResultGate.complete(
            AuthVerificationResult.Success(
                displayLabel = "Token ••••ok_2",
                serverHost = "readwise.io",
                credentials = AuthCredentials.ReadwiseToken("new_tok_2", sha256Hex("new_tok_2")),
            ),
        )
        advanceUntilIdle()
        assertEquals(accOther.id, harness.accountStore.bindingFor(TabSlot.LATER))
        assertEquals(2, harness.accountStore.stateFlow.value.accounts.size)
        assertEquals(0L, harness.viewModel.uiState.value.connectSourceAuthCommitSeq)

        // 3. Re-opening ConnectSource mid-auth cancels old request and ignores stale result
        authEntered = CompletableDeferred()
        val staleGate = CompletableDeferred<AuthVerificationResult>()
        authResultGate = staleGate
        harness.viewModel.openConnectSource(provider = ProviderType.READWISE, targetTab = TabSlot.BOOKS)
        harness.viewModel.updateConnectSourceToken("stale_tok")
        harness.viewModel.submitConnectSource()
        authEntered.await()

        harness.viewModel.openConnectSource(provider = ProviderType.READWISE, targetTab = TabSlot.BOOKS)
        staleGate.complete(
            AuthVerificationResult.Success(
                displayLabel = "Token ••••stale",
                serverHost = "readwise.io",
                credentials = AuthCredentials.ReadwiseToken("stale_tok", sha256Hex("stale_tok")),
            ),
        )
        advanceUntilIdle()
        assertNull(harness.accountStore.bindingFor(TabSlot.BOOKS))
        assertEquals(0L, harness.viewModel.uiState.value.connectSourceAuthCommitSeq)

        // 4. Failed auth leaves connectSourceAuthCommitSeq unchanged; successful auth increments it to 1L
        authResultGate = CompletableDeferred()
        harness.viewModel.updateConnectSourceToken("bad_tok")
        harness.viewModel.submitConnectSource()
        authResultGate.complete(AuthVerificationResult.Failure("Unauthorized", isUnauthorized = true))
        advanceUntilIdle()
        assertEquals(0L, harness.viewModel.uiState.value.connectSourceAuthCommitSeq)

        authResultGate = CompletableDeferred()
        harness.viewModel.updateConnectSourceToken("good_books_tok")
        harness.viewModel.submitConnectSource()
        authResultGate.complete(
            AuthVerificationResult.Success(
                displayLabel = "Token ••••_tok",
                serverHost = "readwise.io",
                credentials = AuthCredentials.ReadwiseToken("good_books_tok", sha256Hex("good_books_tok")),
            ),
        )
        advanceUntilIdle()
        assertEquals(AppRoute.Home, harness.viewModel.uiState.value.route)
        assertEquals(1L, harness.viewModel.uiState.value.connectSourceAuthCommitSeq)
        assertNotNull(harness.accountStore.bindingFor(TabSlot.BOOKS))

        // 5. confirmReadwiseDifferentAccountReauth's post-commit syncTab runs independently of connectSourceJob
        //    so opening ConnectSource on another tab right after commit does not cancel FEED initial sync
        val syncEntered = CompletableDeferred<Unit>()
        val syncGate = CompletableDeferred<Unit>()
        feedBackend.feedDocs = listOf(
            testNormalizedDocument(
                remoteId = "post_diff_reauth_doc",
                title = "Post Reauth Sync Doc",
                location = NormalizedArticleLocation.FEED,
                publishedAtMs = DEFAULT_TEST_NOW_MS - 60_000L,
            ),
        )
        feedBackend.onSyncFeedHook = { _, _, _, _ ->
            syncEntered.complete(Unit)
            syncGate.await()
        }
        authResultGate = CompletableDeferred()
        harness.viewModel.openConnectSource(
            provider = ProviderType.READWISE,
            targetTab = TabSlot.FEED,
            reauthAccountId = accOld.id,
            returnToAccounts = true,
        )
        harness.viewModel.updateConnectSourceToken("different_feed_tok_5")
        harness.viewModel.submitConnectSource()
        authResultGate.complete(
            AuthVerificationResult.Success(
                displayLabel = "Token ••••ok_5",
                serverHost = "readwise.io",
                credentials = AuthCredentials.ReadwiseToken("different_feed_tok_5", sha256Hex("different_feed_tok_5")),
            ),
        )
        advanceUntilIdle()
        assertNotNull(harness.viewModel.uiState.value.connectSourceState?.readwiseMismatchPrompt)

        harness.viewModel.confirmReadwiseDifferentAccountReauth()
        syncEntered.await()
        assertEquals(AppRoute.Accounts, harness.viewModel.uiState.value.route)
        assertEquals(2L, harness.viewModel.uiState.value.connectSourceAuthCommitSeq)

        // Immediately navigate into another ConnectSource flow (calls cancelActiveConnectSourceSession)
        harness.viewModel.openConnectSource(provider = ProviderType.READWISE, targetTab = TabSlot.LATER)
        syncGate.complete(Unit)
        advanceUntilIdle()

        val switchedFeedAccId = harness.accountStore.bindingFor(TabSlot.FEED)!!
        assertTrue(switchedFeedAccId != accOld.id)
        val expectedLocalId = com.epod.reader.backends.model.buildLocalDocId(
            harness.accountStore.accountFor(switchedFeedAccId)!!,
            "post_diff_reauth_doc",
        )
        assertNotNull(
            "Initial syncTab for switched FEED account must not be cancelled by subsequent navigation",
            harness.documentDao.getById(expectedLocalId),
        )
    }

    @Test
    fun applyLibrarySnapshot_skipsBookReorganizationWhenBooksUnchanged() = runTest(testDispatcher) {
        val initialBook = ReaderDocumentEntity(
            id = "b_keep",
            tabSlot = TabSlot.BOOKS.name,
            accountId = InMemoryAccountStore.LEGACY_ACCOUNT_ID.value,
            remoteId = "b_keep",
            kind = DocumentKinds.BOOK,
            location = DocumentLocations.LATER,
            shelf = "want_to_read",
            title = "The Way of Kings",
            seriesName = "Stormlight",
            seriesIndex = 1f,
        )
        val initialFeed = ReaderDocumentEntity(
            id = "f_1",
            tabSlot = TabSlot.FEED.name,
            accountId = InMemoryAccountStore.LEGACY_ACCOUNT_ID.value,
            remoteId = "f_1",
            kind = DocumentKinds.ARTICLE,
            location = DocumentLocations.FEED,
            title = "Feed Story 1",
        )
        val harness = createHarness(initialDocs = listOf(initialBook, initialFeed))
        advanceUntilIdle()

        val initialOrganizedBooks = harness.viewModel.uiState.value.organizedBooks
        assertEquals(1, initialOrganizedBooks.size)

        // Mutate a FEED article only -> books list unchanged -> organizedBooks identity must be preserved!
        harness.documentDao.upsert(
            initialFeed.copy(id = "f_2", remoteId = "f_2", title = "Feed Story 2"),
        )
        advanceUntilIdle()
        assertEquals(2, harness.viewModel.uiState.value.feedUnseenArticles.size)
        assertTrue(
            "Unchanged books snapshot must reuse organizedBooks instance",
            harness.viewModel.uiState.value.organizedBooks === initialOrganizedBooks,
        )
    }
}
