package com.epod.reader.ui

import com.epod.reader.backends.model.NormalizedBookShelf
import com.epod.reader.backends.model.TabSlot
import com.epod.reader.data.db.BookLibraryItem
import com.epod.reader.data.db.BookSortOption
import com.epod.reader.data.db.BookStatus
import com.epod.reader.data.db.DocumentKinds
import com.epod.reader.data.db.DocumentLocations
import com.epod.reader.data.db.MutationTypes
import com.epod.reader.data.db.ReaderDocumentEntity
import com.epod.reader.data.prefs.ReadingSessionTracker
import com.epod.reader.testutil.DEFAULT_TEST_NOW_MS
import com.epod.reader.testutil.FakeBooksBackend
import com.epod.reader.testutil.FakeLaterBackend
import com.epod.reader.testutil.InMemoryAccountStore
import com.epod.reader.testutil.InMemoryAppPreferences
import com.epod.reader.testutil.ReaderTestFixtures
import java.io.File
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import com.epod.reader.ui.state.AppRoute
import com.epod.reader.ui.state.ConfirmAction

@OptIn(ExperimentalCoroutinesApi::class)
class ReaderViewModelBooksReadingFlowTest : ReaderViewModelTestBase() {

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

        harness.viewModel.readerActions.paginateReaderViewport(480, 680, 1.5f, 1.5f, 84)
        advanceUntilIdle()

        assertTrue((harness.viewModel.uiState.value.paginatedDocument?.pageCount ?: 0) >= 3)

        // Read for 65 seconds and turn page 1
        clockMs += 65_000L
        harness.viewModel.readerActions.nextReaderPage()
        advanceUntilIdle()

        // Read 65 more seconds, turn page 2, and close back to Home
        clockMs += 65_000L
        harness.viewModel.readerActions.nextReaderPage()
        advanceUntilIdle()
        harness.viewModel.readerActions.closeReaderToHome()
        advanceUntilIdle()

        assertEquals(AppRoute.Home, harness.viewModel.uiState.value.route)
        val mutations = harness.outboxDao.getAllOrdered()
        assertTrue(mutations.any { it.mutationType == MutationTypes.UPDATE_PROGRESS && it.docId == "doc_book_1" })
        assertTrue(mutations.any { it.mutationType == MutationTypes.CREATE_BOOK_SESSION && it.docId == "doc_book_1" })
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
        harness.viewModel.readerActions.paginateReaderViewport(480, 680, 1.5f, 1.5f, 84)
        advanceUntilIdle()
        assertTrue((harness.viewModel.uiState.value.paginatedDocument?.pageCount ?: 0) >= 2)

        // Finish confirmation is suppressed on already-finished books; default confirmation is READ_BOOK_AGAIN and cancelable
        harness.viewModel.readerActions.requestConfirmAction(ConfirmAction.FINISH_BOOK)
        assertEquals(ConfirmAction.NONE, harness.viewModel.uiState.value.confirmAction)
        harness.viewModel.readerActions.requestConfirmAction()
        assertEquals(ConfirmAction.READ_BOOK_AGAIN, harness.viewModel.uiState.value.confirmAction)
        harness.viewModel.readerActions.cancelConfirmAction()
        assertEquals(ConfirmAction.NONE, harness.viewModel.uiState.value.confirmAction)
        assertEquals(AppRoute.Reader("book_fin_reopen"), harness.viewModel.uiState.value.route)
        assertTrue("Reopened finished EPUB must not be pruned", epubFile.exists())

        // Browse back to page 0, spend 90s, background and close back to Home
        harness.viewModel.readerActions.goToReaderPage(0)
        assertTrue(harness.viewModel.uiState.value.anchoredProgress < 1f)
        now += 90_000L
        harness.viewModel.onBackgroundStop()
        advanceUntilIdle()
        now += 10_000L
        harness.viewModel.readerActions.closeReaderToHome()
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
        harness.viewModel.readerActions.paginateReaderViewport(480, 680, 1.5f, 1.5f, 84)
        advanceUntilIdle()
        assertTrue(harness.viewModel.uiState.value.currentReaderPage > 0)

        harness.viewModel.readerActions.toggleReaderOverlay()
        harness.viewModel.readerActions.requestConfirmAction()
        assertEquals(ConfirmAction.READ_BOOK_AGAIN, harness.viewModel.uiState.value.confirmAction)
        now = 60_000L
        harness.viewModel.readerActions.confirmPendingAction()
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
        harness.viewModel.readerActions.nextReaderPage()
        advanceUntilIdle()
        now += 65_000L
        harness.viewModel.readerActions.nextReaderPage()
        advanceUntilIdle()
        harness.viewModel.readerActions.closeReaderToHome()
        advanceUntilIdle()

        assertEquals(AppRoute.Home, harness.viewModel.uiState.value.route)
        assertTrue(booksBackend.progressUpdates.last { it.first == "book_fin_2step" }.second > 0f)
        assertEquals(1, booksBackend.recordedSessions.size)
        assertEquals("rw_fin_2step", booksBackend.recordedSessions[0].remoteBookId)
        assertEquals(130, booksBackend.recordedSessions[0].durationSeconds)

        // 2. 1-tap final-page Read Again button executes directly without prior requestConfirmAction()
        harness.viewModel.openDocument(finishedDirect)
        advanceUntilIdle()
        harness.viewModel.readerActions.paginateReaderViewport(480, 680, 1.5f, 1.5f, 84)
        advanceUntilIdle()
        assertTrue(harness.viewModel.uiState.value.currentReaderPage > 0)
        assertEquals(ConfirmAction.NONE, harness.viewModel.uiState.value.confirmAction)

        now += 10_000L
        harness.viewModel.readerActions.confirmPendingAction()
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
        harness.viewModel.readerActions.requestConfirmAction(ConfirmAction.READ_BOOK_AGAIN)
        assertEquals(ConfirmAction.NONE, harness.viewModel.uiState.value.confirmAction)
        harness.viewModel.readerActions.closeReaderToHome()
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
        harness.viewModel.readerActions.paginateReaderViewport(480, 680, 1.5f, 1.5f, 84)
        harness.viewModel.readerActions.toggleReaderOverlay()
        harness.viewModel.readerActions.requestConfirmAction()
        assertEquals(ConfirmAction.READ_BOOK_AGAIN, harness.viewModel.uiState.value.confirmAction)
        harness.viewModel.readerActions.confirmPendingAction()
        advanceUntilIdle()

        val stateInFlight = harness.viewModel.uiState.value
        assertEquals(AppRoute.Reader("book_fin_inflight"), stateInFlight.route)
        assertNotNull(stateInFlight.paginatedDocument)
        assertEquals(0, stateInFlight.currentReaderPage)
        assertEquals(0f, stateInFlight.anchoredProgress, 0.0001f)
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
        harness.viewModel.readerActions.paginateReaderViewport(480, 680, 1.5f, 1.5f, 84)
        advanceUntilIdle()
        assertTrue((harness.viewModel.uiState.value.paginatedDocument?.pageCount ?: 0) >= 3)
        assertEquals(0, harness.viewModel.uiState.value.currentReaderPage)
        assertEquals(BookStatus.WANT_TO_READ, harness.documentDao.getById("b_wtr")!!.resolvedBookStatus)

        // 2. Backward turn at page 0 must NOT auto-promote
        harness.viewModel.readerActions.prevReaderPage()
        advanceUntilIdle()
        assertEquals(BookStatus.WANT_TO_READ, harness.documentDao.getById("b_wtr")!!.resolvedBookStatus)

        // 3. Forward turn past page 0 immediately promotes WANT_TO_READ -> READING
        harness.viewModel.readerActions.nextReaderPage()
        advanceUntilIdle()
        assertEquals(1, harness.viewModel.uiState.value.currentReaderPage)
        val promoted = harness.documentDao.getById("b_wtr")!!
        assertEquals(BookStatus.READING, promoted.resolvedBookStatus)
        assertEquals("currently_reading", promoted.shelf)
        assertTrue(harness.outboxDao.getAllOrdered().any { it.docId == "b_wtr" && it.mutationType == MutationTypes.SET_BOOK_STATUS })

        // 3b. Moving Reading -> Want to Read while open preserves >0% progress; forward turn promotes back keeping progress
        val progressAtPage1 = harness.viewModel.uiState.value.anchoredProgress
        assertTrue(progressAtPage1 > 0f)
        harness.viewModel.booksActions.setBookStatus("b_wtr", BookStatus.WANT_TO_READ)
        advanceUntilIdle()
        assertEquals(1, harness.viewModel.uiState.value.currentReaderPage)
        assertEquals(BookStatus.WANT_TO_READ, harness.viewModel.uiState.value.activeDoc?.resolvedBookStatus)
        val movedToWtr = harness.documentDao.getById("b_wtr")!!
        assertEquals("want_to_read", movedToWtr.shelf)
        assertEquals(BookStatus.WANT_TO_READ, movedToWtr.resolvedBookStatus)
        assertEquals(progressAtPage1, movedToWtr.readingProgress, 0.001f)

        // Backward turn on WTR with >0% bookmark does NOT auto-promote; forward turn DOES promote keeping progress
        harness.viewModel.readerActions.prevReaderPage()
        advanceUntilIdle()
        assertEquals(0, harness.viewModel.uiState.value.currentReaderPage)
        assertEquals(BookStatus.WANT_TO_READ, harness.documentDao.getById("b_wtr")!!.resolvedBookStatus)

        harness.viewModel.readerActions.nextReaderPage()
        advanceUntilIdle()
        assertEquals(1, harness.viewModel.uiState.value.currentReaderPage)
        val rePromoted = harness.documentDao.getById("b_wtr")!!
        assertEquals(BookStatus.READING, rePromoted.resolvedBookStatus)
        assertTrue(rePromoted.readingProgress >= progressAtPage1 - 0.001f)

        // 4. Marking DID_NOT_FINISH from active Reader overlay preserves bookmark > 0%, deletes EPUB, and closes to Home
        harness.viewModel.booksActions.setBookStatus("b_wtr", BookStatus.DID_NOT_FINISH)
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
        harness.viewModel.readerActions.paginateReaderViewport(480, 680, 1.5f, 1.5f, 84)
        advanceUntilIdle()
        assertTrue(harness.viewModel.uiState.value.currentReaderPage >= 1)

        harness.viewModel.booksActions.setBookStatus("b_wtr", BookStatus.READING)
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
        harness.viewModel.readerActions.paginateReaderViewport(480, 680, 1.5f, 1.5f, 84)
        advanceUntilIdle()
        assertTrue(harness.viewModel.uiState.value.currentReaderPage >= 1)

        harness.viewModel.booksActions.setBookStatus("b_wtr", BookStatus.WANT_TO_READ)
        advanceUntilIdle()
        assertEquals(0, harness.viewModel.uiState.value.currentReaderPage)
        assertEquals(0f, harness.viewModel.uiState.value.anchoredProgress, 0.0001f)
        val wtrFromFinished = harness.documentDao.getById("b_wtr")!!
        assertEquals(BookStatus.WANT_TO_READ, wtrFromFinished.resolvedBookStatus)
        assertEquals(0f, wtrFromFinished.readingProgress, 0.0001f)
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
        harness.viewModel.readerActions.paginateReaderViewport(480, 680, 1.5f, 1.5f, 84)
        advanceUntilIdle()
        assertTrue((harness.viewModel.uiState.value.paginatedDocument?.pageCount ?: 0) >= 4)

        // Move to page 1 (auto-promotes WTR -> READING), then move back to WTR (closes <60s session cleanly)
        harness.viewModel.readerActions.nextReaderPage()
        advanceUntilIdle()
        val progressAtPage1 = harness.viewModel.uiState.value.anchoredProgress
        assertTrue(progressAtPage1 > 0f)
        harness.viewModel.booksActions.setBookStatus("b_sess", BookStatus.WANT_TO_READ)
        advanceUntilIdle()
        assertEquals(0, harness.outboxDao.getAllOrdered().count { it.mutationType == MutationTypes.CREATE_BOOK_SESSION })

        // 1. Manual overlay WANT_TO_READ -> READING starts session telemetry and preserves anchored progress
        harness.viewModel.booksActions.setBookStatus("b_sess", BookStatus.READING)
        advanceUntilIdle()
        assertEquals(BookStatus.READING, harness.documentDao.getById("b_sess")!!.resolvedBookStatus)
        assertEquals(progressAtPage1, harness.documentDao.getById("b_sess")!!.readingProgress, 0.001f)

        now += 65_000L
        harness.viewModel.readerActions.nextReaderPage()
        advanceUntilIdle()
        now += 65_000L
        harness.viewModel.readerActions.nextReaderPage()
        advanceUntilIdle()
        val progressAtPage3 = harness.viewModel.uiState.value.anchoredProgress
        assertTrue(progressAtPage3 > progressAtPage1)
        harness.viewModel.readerActions.closeReaderToHome()
        advanceUntilIdle()
        val manualSessions = harness.outboxDao.getAllOrdered().filter {
            it.docId == "b_sess" && it.mutationType == MutationTypes.CREATE_BOOK_SESSION
        }
        assertEquals(1, manualSessions.size)

        // 2. Forward-turn auto-promotion WANT_TO_READ -> READING starts session telemetry even after prior session closed
        val reopened = harness.documentDao.getById("b_sess")!!
        harness.viewModel.openDocument(reopened)
        advanceUntilIdle()
        harness.viewModel.readerActions.paginateReaderViewport(480, 680, 1.5f, 1.5f, 84)
        advanceUntilIdle()
        harness.viewModel.booksActions.setBookStatus("b_sess", BookStatus.WANT_TO_READ)
        advanceUntilIdle()
        harness.viewModel.readerActions.prevReaderPage()
        advanceUntilIdle()
        assertEquals(BookStatus.WANT_TO_READ, harness.viewModel.uiState.value.activeDoc?.resolvedBookStatus)

        harness.viewModel.readerActions.nextReaderPage() // Forward-turn auto-promotion -> READING (turn 1)
        advanceUntilIdle()
        assertEquals(BookStatus.READING, harness.viewModel.uiState.value.activeDoc?.resolvedBookStatus)
        now += 65_000L
        harness.viewModel.readerActions.nextReaderPage() // turn 2
        advanceUntilIdle()
        now += 65_000L
        harness.viewModel.readerActions.nextReaderPage() // turn 3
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
        harness.viewModel.booksActions.setBookStatus("b_fin_wtr", BookStatus.WANT_TO_READ)
        advanceUntilIdle()
        assertTrue(observedFinShelves.isNotEmpty())
        assertTrue("Expected all post-WTR emissions to stay want_to_read, got $observedFinShelves", observedFinShelves.all { it == "want_to_read" })
        assertEquals(BookStatus.WANT_TO_READ, harness.viewModel.uiState.value.activeDoc?.resolvedBookStatus)
        assertEquals(0f, harness.viewModel.uiState.value.activeDoc!!.readingProgress, 0.0001f)

        // Open DNF book and immediately transition to WANT_TO_READ before loadDocumentJob runs mergeLoadedActiveDoc
        harness.viewModel.openDocument(dnfDoc)
        observedDnfShelves.clear()
        harness.viewModel.booksActions.setBookStatus("b_dnf_wtr", BookStatus.WANT_TO_READ)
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
        harness.viewModel.booksActions.setBookPinReadingFirst(false)
        harness.viewModel.booksActions.setBookStackSeries(false)
        for (sortOption in BookSortOption.entries) {
            harness.viewModel.booksActions.selectBookSortOption(sortOption)
            assertEquals(
                "cr_wtr",
                (harness.viewModel.uiState.value.organizedBooks.first() as BookLibraryItem.SingleBook).book.id,
            )
        }
        harness.viewModel.booksActions.setBookPinReadingFirst(true)
        harness.viewModel.booksActions.setBookStackSeries(true)
        harness.viewModel.booksActions.selectBookSortOption(BookSortOption.RECENT_ACTIVITY)

        // 2. Opening a Finished/DNF book must NOT overwrite lastReadBookId
        harness.viewModel.openDocument(doneBook)
        advanceUntilIdle()
        assertEquals("cr_wtr", prefs.lastReadBookIdFlow.value)
        assertEquals("cr_wtr", harness.viewModel.uiState.value.continueReadingBook?.id)

        // 3. Restarting a Finished book sets lastReadBookId and surfaces it in continueReadingBook & organizedBooks[0]
        harness.viewModel.readerActions.requestConfirmAction(ConfirmAction.READ_BOOK_AGAIN)
        harness.viewModel.readerActions.confirmPendingAction()
        advanceUntilIdle()
        assertEquals("cr_done", prefs.lastReadBookIdFlow.value)
        assertEquals("cr_done", harness.viewModel.uiState.value.continueReadingBook?.id)
        assertEquals("cr_done", (harness.viewModel.uiState.value.organizedBooks.first() as BookLibraryItem.SingleBook).book.id)

        // 4. Marking active book Finished via confirmPendingAction clears lastReadBookId and clears Continue Reading without falling back
        harness.viewModel.readerActions.requestConfirmAction(ConfirmAction.FINISH_BOOK)
        harness.viewModel.readerActions.confirmPendingAction()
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
        harness.viewModel.readerActions.paginateReaderViewport(480, 680, 1.5f, 1.5f, 84)
        advanceUntilIdle()
        harness.viewModel.readerActions.nextReaderPage()
        val expectedProgress = harness.viewModel.uiState.value.anchoredProgress
        assertTrue(expectedProgress > 0f)
        harness.viewModel.readerActions.closeReaderToHome()
        val frame0HomeState = harness.viewModel.uiState.value
        assertEquals(AppRoute.Home, frame0HomeState.route)
        assertEquals("cr_wtr", frame0HomeState.continueReadingBook?.id)
        assertEquals("cr_wtr", (frame0HomeState.organizedBooks.first() as BookLibraryItem.SingleBook).book.id)
        assertEquals(expectedProgress, frame0HomeState.continueReadingBook!!.readingProgress, 0.0001f)
        assertEquals("currently_reading", frame0HomeState.continueReadingBook!!.shelf)
        advanceUntilIdle()

        // 6. setBookStatus -> WANT_TO_READ & DID_NOT_FINISH clear Continue Reading without falling back; READING pins it
        harness.viewModel.booksActions.setBookStatus("cr_wtr", BookStatus.WANT_TO_READ)
        advanceUntilIdle()
        assertNull(prefs.lastReadBookIdFlow.value)
        assertNull(harness.viewModel.uiState.value.continueReadingBook)

        harness.viewModel.booksActions.setBookStatus("cr_wtr", BookStatus.READING)
        advanceUntilIdle()
        assertEquals("cr_wtr", prefs.lastReadBookIdFlow.value)
        assertEquals("cr_wtr", harness.viewModel.uiState.value.continueReadingBook?.id)
        assertEquals("cr_wtr", (harness.viewModel.uiState.value.organizedBooks.first() as BookLibraryItem.SingleBook).book.id)

        harness.viewModel.booksActions.setBookStatus("cr_wtr", BookStatus.DID_NOT_FINISH)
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
        harness.viewModel.booksActions.setBookStatus("cr_other", BookStatus.READING)
        advanceUntilIdle()
        assertEquals("cr_other", prefs.lastReadBookIdFlow.value)
        assertEquals("cr_other", harness.viewModel.uiState.value.continueReadingBook?.id)
        harness.viewModel.accountActions.signOutAccount(InMemoryAccountStore.LEGACY_ACCOUNT_ID)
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
        harness.viewModel.readerActions.requestConfirmAction(ConfirmAction.READ_BOOK_AGAIN)
        harness.viewModel.readerActions.confirmPendingAction()
        harness.viewModel.readerActions.closeReaderToHome()

        val frame0State = harness.viewModel.uiState.value
        assertEquals(AppRoute.Home, frame0State.route)
        assertEquals("cr_restart_done", frame0State.lastReadBookId)
        assertEquals("cr_restart_done", frame0State.continueReadingBook?.id)
        assertEquals(DocumentLocations.LATER, frame0State.continueReadingBook?.location)
        assertEquals("currently_reading", frame0State.continueReadingBook?.shelf)
        assertEquals(false, frame0State.continueReadingBook?.isDoneBook)
        advanceUntilIdle()
    }

}
