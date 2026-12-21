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
import com.epod.reader.data.AndroidXRayCredentialStore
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


@OptIn(ExperimentalCoroutinesApi::class)
class ReaderViewModelBooksTest : ReaderViewModelTestBase() {

    @Test
    fun openBook_tracksSessionAcrossPageTurnsAndEmitsOutboxSessionOnClose() = runTest(testDispatcher) {
        val epubFile = File(tempDir, "book.epub")
        val longChapterBody = (1..260).joinToString(" ") { "Word$it" }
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

        assertTrue((harness.viewModel.uiState.value.paginatedDocument?.pageCount ?: 0) >= 3)

        // Read for 65 seconds and turn page 1
        clockMs += 65_000L
        harness.viewModel.nextReaderPage()
        advanceUntilIdle()

        // Read 65 more seconds, turn page 2, and close back to Home
        clockMs += 65_000L
        harness.viewModel.nextReaderPage()
        advanceUntilIdle()
        harness.viewModel.closeReaderToHome()
        advanceUntilIdle()

        assertEquals(AppRoute.Home, harness.viewModel.uiState.value.route)
        val mutations = harness.outboxDao.getAllOrdered()
        assertTrue(mutations.any { it.mutationType == MutationTypes.UPDATE_PROGRESS && it.docId == "doc_book_1" })
        assertTrue(mutations.any { it.mutationType == MutationTypes.CREATE_BOOK_SESSION && it.docId == "doc_book_1" })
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
        val longBody = (1..220).joinToString(" ") { "RestartChapterWord$it" }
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

        // Reading >=120s and >=2 forward turns after restarting and closing records session and syncs new progress upstream
        now += 65_000L
        harness.viewModel.nextReaderPage()
        advanceUntilIdle()
        now += 65_000L
        harness.viewModel.nextReaderPage()
        advanceUntilIdle()
        harness.viewModel.closeReaderToHome()
        advanceUntilIdle()

        assertEquals(AppRoute.Home, harness.viewModel.uiState.value.route)
        assertTrue(booksBackend.progressUpdates.last { it.first == "book_fin_2step" }.second > 0f)
        assertEquals(1, booksBackend.recordedSessions.size)
        assertEquals("rw_fin_2step", booksBackend.recordedSessions[0].remoteBookId)
        assertEquals(130, booksBackend.recordedSessions[0].durationSeconds)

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
        val alpha3 = ReaderDocumentEntity(
            id = "alpha_3",
            kind = DocumentKinds.BOOK,
            location = DocumentLocations.LATER,
            shelf = "currently_reading",
            title = "Alpha Three",
            author = "Ada",
            seriesName = "Alpha",
            seriesIndex = 3f,
            readingProgress = 0.15f,
            lastReadAtMs = now - 30_000L,
            addedAtMs = now - 35_000L,
            sortTimestampMs = now - 30_000L,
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

        val prefs = InMemoryAppPreferences(lastReadBookId = "alpha_2")
        val harness = createHarness(
            booksBackend = booksBackend,
            assetDownloader = assetDownloader,
            initialDocs = listOf(alpha1, alpha2, alpha3, dnfBook, finishedBook) + standaloneWtrBooks,
            preferences = prefs,
        )
        advanceUntilIdle()
        harness.viewModel.selectHomeTab(HomeTab.BOOKS)
        advanceUntilIdle()

        val initialState = harness.viewModel.uiState.value
        assertEquals(BookShelfFilter.ACTIVE, initialState.bookShelfFilter)
        assertEquals(BookViewMode.GRID, initialState.bookViewMode)
        assertTrue(initialState.bookPinReadingFirst)
        assertTrue(initialState.bookStackSeries)
        // Visible items: All = 11 (pinned SingleBook alpha_2 + remaining Alpha stack [alpha_1, alpha_3] + 7 Beta + 2 Done), Active = 9, Done = 2
        assertEquals(11, initialState.bookShelfCounts[BookShelfFilter.ALL])
        assertEquals(9, initialState.bookShelfCounts[BookShelfFilter.ACTIVE])
        assertEquals(2, initialState.bookShelfCounts[BookShelfFilter.DONE])

        // Continue Reading alpha_2 is pinned as SingleBook at index 0; remaining Alpha stack (hasReadingBook=true) follows at index 1
        val pinnedFirst = initialState.organizedBooks[0] as BookLibraryItem.SingleBook
        assertEquals("alpha_2", pinnedFirst.book.id)
        val remainderStack = initialState.organizedBooks[1] as BookLibraryItem.SeriesStack
        assertEquals("alpha", remainderStack.seriesKey)
        assertEquals("alpha_3", remainderStack.representativeBook.id)
        assertEquals(listOf("alpha_1", "alpha_3"), remainderStack.books.map { it.id })

        // Page 2 of GRID (4/page -> 9 items -> pages 0..2). Set page 1 (offset 4), switch to LIST (6/page -> page 0)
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
        assertEquals(listOf("alpha_1", "alpha_2", "alpha_3"), harness.viewModel.uiState.value.openedSeriesBooks.map { it.id })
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
        assertEquals(10, afterPrefs.organizedBooks.size) // unstacked: alpha1 + alpha2 + alpha3 + 7 Betas
        assertTrue(afterPrefs.organizedBooks.all { it is BookLibraryItem.SingleBook })
        assertEquals("alpha_2", (afterPrefs.organizedBooks.first() as BookLibraryItem.SingleBook).book.id)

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
        assertNull(harness.viewModel.uiState.value.continueReadingBook)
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

        now += 65_000L
        harness.viewModel.nextReaderPage()
        advanceUntilIdle()
        now += 65_000L
        harness.viewModel.nextReaderPage()
        advanceUntilIdle()
        val progressAtPage3 = harness.viewModel.uiState.value.anchoredProgress
        assertTrue(progressAtPage3 > progressAtPage1)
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

        harness.viewModel.nextReaderPage() // Forward-turn auto-promotion -> READING (turn 1)
        advanceUntilIdle()
        assertEquals(BookStatus.READING, harness.viewModel.uiState.value.activeDoc?.resolvedBookStatus)
        now += 65_000L
        harness.viewModel.nextReaderPage() // turn 2
        advanceUntilIdle()
        now += 65_000L
        harness.viewModel.nextReaderPage() // turn 3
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

        // 1. Seeded lastReadBookId resolves immediately on initial library load and pins at organizedBooks[0]
        assertEquals("cr_wtr", harness.viewModel.uiState.value.lastReadBookId)
        assertEquals("cr_wtr", harness.viewModel.uiState.value.continueReadingBook?.id)
        assertEquals("cr_wtr", (harness.viewModel.uiState.value.organizedBooks.first() as BookLibraryItem.SingleBook).book.id)

        // Pinning holds regardless of bookStackSeries, bookSortOption, and bookPinReadingFirst
        harness.viewModel.setBookPinReadingFirst(false)
        harness.viewModel.setBookStackSeries(false)
        for (sortOption in BookSortOption.entries) {
            harness.viewModel.selectBookSortOption(sortOption)
            assertEquals(
                "cr_wtr",
                (harness.viewModel.uiState.value.organizedBooks.first() as BookLibraryItem.SingleBook).book.id,
            )
        }
        harness.viewModel.setBookPinReadingFirst(true)
        harness.viewModel.setBookStackSeries(true)
        harness.viewModel.selectBookSortOption(BookSortOption.RECENT_ACTIVITY)

        // 2. Opening a Finished/DNF book must NOT overwrite lastReadBookId
        harness.viewModel.openDocument(doneBook)
        advanceUntilIdle()
        assertEquals("cr_wtr", prefs.lastReadBookIdFlow.value)
        assertEquals("cr_wtr", harness.viewModel.uiState.value.continueReadingBook?.id)

        // 3. Restarting a Finished book sets lastReadBookId and surfaces it in continueReadingBook & organizedBooks[0]
        harness.viewModel.requestConfirmAction(ConfirmAction.READ_BOOK_AGAIN)
        harness.viewModel.confirmPendingAction()
        advanceUntilIdle()
        assertEquals("cr_done", prefs.lastReadBookIdFlow.value)
        assertEquals("cr_done", harness.viewModel.uiState.value.continueReadingBook?.id)
        assertEquals("cr_done", (harness.viewModel.uiState.value.organizedBooks.first() as BookLibraryItem.SingleBook).book.id)

        // 4. Marking active book Finished via confirmPendingAction clears lastReadBookId and clears Continue Reading without falling back
        harness.viewModel.requestConfirmAction(ConfirmAction.FINISH_BOOK)
        harness.viewModel.confirmPendingAction()
        advanceUntilIdle()
        assertNull(prefs.lastReadBookIdFlow.value)
        assertNull(harness.viewModel.uiState.value.lastReadBookId)
        assertNull(harness.viewModel.uiState.value.continueReadingBook)
        assertTrue(harness.viewModel.uiState.value.organizedBooks.none { it is BookLibraryItem.SingleBook && it.book.id == "cr_done" })

        // 5. Opening cr_wtr, turning a page, and closeReaderToHome optimistically updates continueReadingBook & organizedBooks[0] on Frame 0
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
        assertEquals("cr_wtr", (frame0HomeState.organizedBooks.first() as BookLibraryItem.SingleBook).book.id)
        assertEquals(expectedProgress, frame0HomeState.continueReadingBook!!.readingProgress, 0.0001f)
        assertEquals("currently_reading", frame0HomeState.continueReadingBook!!.shelf)
        advanceUntilIdle()

        // 6. setBookStatus -> WANT_TO_READ & DID_NOT_FINISH clear Continue Reading without falling back; READING pins it
        harness.viewModel.setBookStatus("cr_wtr", BookStatus.WANT_TO_READ)
        advanceUntilIdle()
        assertNull(prefs.lastReadBookIdFlow.value)
        assertNull(harness.viewModel.uiState.value.continueReadingBook)

        harness.viewModel.setBookStatus("cr_wtr", BookStatus.READING)
        advanceUntilIdle()
        assertEquals("cr_wtr", prefs.lastReadBookIdFlow.value)
        assertEquals("cr_wtr", harness.viewModel.uiState.value.continueReadingBook?.id)
        assertEquals("cr_wtr", (harness.viewModel.uiState.value.organizedBooks.first() as BookLibraryItem.SingleBook).book.id)

        harness.viewModel.setBookStatus("cr_wtr", BookStatus.DID_NOT_FINISH)
        advanceUntilIdle()
        assertNull(prefs.lastReadBookIdFlow.value)
        assertNull(harness.viewModel.uiState.value.continueReadingBook)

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
        assertNull(failingHarness.viewModel.uiState.value.continueReadingBook)

        // 8. Remotely marking the current Continue Reading book Finished in Room clears continueReadingBook without falling back
        val remotePrefs = InMemoryAppPreferences(lastReadBookId = "cr_wtr")
        val remoteHarness = createHarness(
            initialDocs = listOf(
                wtrBook.copy(shelf = "currently_reading", readingProgress = 0.5f, lastReadAtMs = 10_000L),
                readingOther,
            ),
            nowMs = { now },
            preferences = remotePrefs,
            networkOnline = false,
        )
        advanceUntilIdle()
        assertEquals("cr_wtr", remoteHarness.viewModel.uiState.value.continueReadingBook?.id)
        remoteHarness.documentDao.upsert(
            wtrBook.copy(
                location = DocumentLocations.ARCHIVE,
                shelf = "finished",
                readingProgress = 1f,
                lastReadAtMs = 15_000L,
            ),
        )
        advanceUntilIdle()
        assertNull(remoteHarness.viewModel.uiState.value.continueReadingBook)

        // 9. signOutAccount clears lastReadBookId and continueReadingBook
        harness.viewModel.setBookStatus("cr_other", BookStatus.READING)
        advanceUntilIdle()
        assertEquals("cr_other", prefs.lastReadBookIdFlow.value)
        assertEquals("cr_other", harness.viewModel.uiState.value.continueReadingBook?.id)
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

    @Test
    fun openSeriesStack_clearsBookDetailsAndExpandsAllDoneSiblingsAndTwoBookSeries() = runTest(testDispatcher) {
        val tri1 = ReaderDocumentEntity(
            id = "tri_1",
            tabSlot = TabSlot.BOOKS.name,
            accountId = InMemoryAccountStore.LEGACY_ACCOUNT_ID.value,
            remoteId = "tri_1",
            kind = DocumentKinds.BOOK,
            location = DocumentLocations.LATER,
            shelf = "currently_reading",
            title = "Trilogy One",
            seriesName = "Trilogy",
            seriesIndex = 1f,
            readingProgress = 0.4f,
            lastReadAtMs = 9_000L,
            addedAtMs = 1_000L,
            sortTimestampMs = 9_000L,
        )
        val tri2 = tri1.copy(
            id = "tri_2",
            remoteId = "tri_2",
            location = DocumentLocations.ARCHIVE,
            shelf = "finished",
            title = "Trilogy Two",
            seriesIndex = 2f,
            readingProgress = 1f,
            lastReadAtMs = 5_000L,
            sortTimestampMs = 5_000L,
        )
        val tri3 = tri1.copy(
            id = "tri_3",
            remoteId = "tri_3",
            location = DocumentLocations.ARCHIVE,
            shelf = "did_not_finish",
            title = "Trilogy Three",
            seriesIndex = 3f,
            readingProgress = 0.3f,
            lastReadAtMs = 4_000L,
            sortTimestampMs = 4_000L,
        )
        val duo1 = tri1.copy(
            id = "duo_1",
            remoteId = "duo_1",
            shelf = "want_to_read",
            title = "Duology One",
            seriesName = "Duology",
            seriesIndex = 1f,
            readingProgress = 0f,
            lastReadAtMs = 0L,
            addedAtMs = 2_000L,
            sortTimestampMs = 2_000L,
        )
        val duo2 = duo1.copy(
            id = "duo_2",
            remoteId = "duo_2",
            title = "Duology Two",
            seriesIndex = 2f,
            addedAtMs = 3_000L,
            sortTimestampMs = 3_000L,
        )

        val prefs = InMemoryAppPreferences(lastReadBookId = "tri_1")
        val harness = createHarness(
            initialDocs = listOf(tri3, tri1, tri2, duo2, duo1),
            preferences = prefs,
        )
        advanceUntilIdle()
        harness.viewModel.selectHomeTab(HomeTab.BOOKS)
        advanceUntilIdle()

        val initialPinned = harness.viewModel.uiState.value.organizedBooks.first() as BookLibraryItem.SingleBook
        assertEquals("tri_1", initialPinned.book.id)
        assertEquals(3, initialPinned.seriesTotalCount)

        // Opening series stack while BookDetailsSheet is open clears selectedBookForDetails atomically and reveals Done siblings
        harness.viewModel.openBookDetails("tri_1")
        assertEquals("tri_1", harness.viewModel.uiState.value.selectedBookForDetails?.id)
        harness.viewModel.openSeriesStack("trilogy")
        val afterOpenTrilogy = harness.viewModel.uiState.value
        assertNull(afterOpenTrilogy.selectedBookForDetails)
        assertEquals("trilogy", afterOpenTrilogy.openedSeriesKey)
        assertEquals(listOf("tri_1", "tri_2", "tri_3"), afterOpenTrilogy.openedSeriesBooks.map { it.id })

        // Back closes series stack; 2-book series still expands cleanly when tapped
        harness.viewModel.closeSeriesStack()
        assertNull(harness.viewModel.uiState.value.openedSeriesKey)
        harness.viewModel.openSeriesStack("duology")
        assertEquals("duology", harness.viewModel.uiState.value.openedSeriesKey)
        assertEquals(listOf("duo_1", "duo_2"), harness.viewModel.uiState.value.openedSeriesBooks.map { it.id })
    }

    @Test
    fun toggleBookFavorite_serializesRapidTogglesThroughFavoriteMutationQueueAndSurvivesStaleRoomSnapshots() = runTest(testDispatcher) {
        val book = ReaderDocumentEntity(
            id = "book_fav_queue",
            tabSlot = TabSlot.BOOKS.name,
            providerId = ProviderType.READWISE.id,
            accountId = InMemoryAccountStore.LEGACY_ACCOUNT_ID.value,
            remoteId = "book_fav_queue",
            remoteBookId = "rw_book_fav_queue",
            kind = DocumentKinds.BOOK,
            location = DocumentLocations.LATER,
            shelf = "currently_reading",
            title = "Favorite Queue Book",
            isFavorite = false,
            addedAtMs = 1_000L,
            sortTimestampMs = 1_000L,
        )
        val harness = createHarness(initialDocs = listOf(book))
        advanceUntilIdle()
        harness.viewModel.selectHomeTab(HomeTab.BOOKS)
        harness.viewModel.openBookDetails(book.id)
        advanceUntilIdle()

        // Rapid 3x toggle (false -> true -> false -> true) before coroutines drain
        harness.viewModel.toggleBookFavorite(book.id)
        harness.viewModel.toggleBookFavorite(book.id)
        harness.viewModel.toggleBookFavorite(book.id)

        assertTrue(harness.viewModel.uiState.value.selectedBookForDetails!!.isFavorite)
        assertTrue(harness.viewModel.uiState.value.books.single { it.id == book.id }.isFavorite)

        // Inject an intermediate stale Room snapshot with isFavorite = false while queue is still pending
        harness.documentDao.upsert(book.copy(title = "Favorite Queue Book Updated", isFavorite = false))
        testScheduler.runCurrent()
        assertTrue(
            "Optimistic favorite override must survive intermediate Room snapshot until queue drains",
            harness.viewModel.uiState.value.books.single { it.id == book.id }.isFavorite,
        )

        advanceUntilIdle()
        assertTrue(harness.viewModel.uiState.value.selectedBookForDetails!!.isFavorite)
        assertTrue(harness.viewModel.uiState.value.books.single { it.id == book.id }.isFavorite)
        assertTrue(harness.documentDao.getById(book.id)!!.isFavorite)
    }

    @Test
    fun volumeKeys_doNotPageHomeWhenBooksDetailsOrSortSheetOrCellularConfirmOpen() = runTest(testDispatcher) {
        val books = (1..10).map { i ->
            ReaderDocumentEntity(
                id = "vol_book_$i",
                tabSlot = TabSlot.BOOKS.name,
                providerId = ProviderType.READWISE.id,
                accountId = InMemoryAccountStore.LEGACY_ACCOUNT_ID.value,
                remoteId = "vol_book_$i",
                kind = DocumentKinds.BOOK,
                location = DocumentLocations.LATER,
                shelf = "want_to_read",
                title = "Volume Guard Book $i",
                addedAtMs = (100 - i).toLong(),
                sortTimestampMs = (100 - i).toLong(),
            )
        }
        val xrayCredStore = AndroidXRayCredentialStore { EphemeralMemorySharedPreferences() }.apply {
            setGeminiApiKey("AIzaSyTestKeyForVolumeGuard12345")
        }
        val harness = createHarness(
            initialDocs = books,
            xrayCredentialStoreProvider = { xrayCredStore },
        )
        advanceUntilIdle()
        harness.viewModel.selectHomeTab(HomeTab.BOOKS)
        advanceUntilIdle()

        assertEquals(0, harness.viewModel.uiState.value.booksPage)

        // 1. BookDetailsSheet open -> Volume Down/Up consumed without paging
        harness.viewModel.openBookDetails("vol_book_1")
        assertTrue(harness.viewModel.onVolumeDownPressed())
        assertEquals(0, harness.viewModel.uiState.value.booksPage)
        assertTrue(harness.viewModel.onVolumeUpPressed())
        assertEquals(0, harness.viewModel.uiState.value.booksPage)
        harness.viewModel.closeBookDetails()

        // 2. BooksSortAndViewSheet open -> Volume Down/Up consumed without paging
        harness.viewModel.setBooksSortSheetVisible(true)
        assertTrue(harness.viewModel.onVolumeDownPressed())
        assertEquals(0, harness.viewModel.uiState.value.booksPage)
        assertTrue(harness.viewModel.onVolumeUpPressed())
        assertEquals(0, harness.viewModel.uiState.value.booksPage)
        harness.viewModel.setBooksSortSheetVisible(false)

        // 3. Cellular confirm dialog open -> Volume Down/Up consumed without paging
        harness.networkMonitor.setState(isConnected = true, isUnmeteredWifi = false)
        harness.viewModel.prepareOrResumeXRay("vol_book_1")
        assertEquals("vol_book_1", harness.viewModel.uiState.value.xrayState.cellularConfirmDocId)
        assertTrue(harness.viewModel.onVolumeDownPressed())
        assertEquals(0, harness.viewModel.uiState.value.booksPage)
        assertTrue(harness.viewModel.onVolumeUpPressed())
        assertEquals(0, harness.viewModel.uiState.value.booksPage)
        harness.viewModel.dismissXRayCellularConfirm()

        // Baseline: once sheets/dialogs are closed, Volume Down advances page
        assertTrue(harness.viewModel.onVolumeDownPressed())
        assertEquals(1, harness.viewModel.uiState.value.booksPage)
    }
}
