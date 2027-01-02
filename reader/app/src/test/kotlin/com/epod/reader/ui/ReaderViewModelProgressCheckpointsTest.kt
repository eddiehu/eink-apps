package com.epod.reader.ui

import com.epod.reader.backends.model.NormalizedArticleLocation
import com.epod.reader.backends.model.ProviderType
import com.epod.reader.backends.model.TabSlot
import com.epod.reader.data.db.BookStatus
import com.epod.reader.data.prefs.CompletedBookSession
import com.epod.reader.data.db.DocumentKinds
import com.epod.reader.data.db.DocumentLocations
import com.epod.reader.data.prefs.HomeTabKey
import com.epod.reader.data.db.MutationTypes
import com.epod.reader.data.db.ReaderDocumentEntity
import com.epod.reader.data.prefs.ReadingSessionTracker
import com.epod.reader.ui.screens.VisiblePageItemBounds
import com.epod.reader.ui.screens.computeVisibleReaderPageIndex
import com.epod.reader.testutil.DEFAULT_TEST_NOW_MS
import com.epod.reader.testutil.FakeBooksBackend
import com.epod.reader.testutil.FakeLaterBackend
import com.epod.reader.testutil.InMemoryAccountStore
import com.epod.reader.testutil.InMemoryAppPreferences
import com.epod.reader.testutil.InMemoryReaderDocumentDao
import com.epod.reader.testutil.ReaderTestFixtures
import com.epod.reader.testutil.testNormalizedDocument
import java.io.File
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import com.epod.reader.ui.reader.ReaderSessionController
import com.epod.reader.ui.state.AppRoute
import com.epod.reader.ui.state.ConfirmAction

@OptIn(ExperimentalCoroutinesApi::class)
class ReaderViewModelProgressCheckpointsTest : ReaderViewModelTestBase() {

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
        harness.viewModel.readerActions.paginateReaderViewport(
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

        harness.viewModel.readerActions.onScrollReaderPageVisible(1)
        assertEquals(1, harness.viewModel.uiState.value.currentReaderPage)
        assertTrue(harness.viewModel.uiState.value.anchoredProgress > 0f)

        // Clamping beyond last page sets final page and progress = 1f
        harness.viewModel.readerActions.onScrollReaderPageVisible(pageCount + 5)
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
        harness.viewModel.readerActions.paginateReaderViewport(480, 720, 1.5f, 1.5f, 84)
        advanceUntilIdle()

        val pageCount = harness.viewModel.uiState.value.paginatedDocument!!.pageCount
        assertTrue(pageCount >= 3)
        assertEquals(0, harness.viewModel.uiState.value.currentReaderPage)

        // Idempotent call for already-active page 0 must not record pace or alter state
        now += 35_000L
        harness.viewModel.readerActions.onScrollReaderPageVisible(0)
        advanceUntilIdle()
        assertEquals(0, harness.viewModel.uiState.value.currentReaderPage)
        assertEquals(initialCpm, prefs.readingCharsPerMinute(HomeTabKey.LATER), 0.001f)

        // Forward scroll (0 -> 1) updates page and readingCharsPerMinute
        now += 35_000L
        harness.viewModel.readerActions.onScrollReaderPageVisible(1)
        advanceUntilIdle()
        assertEquals(1, harness.viewModel.uiState.value.currentReaderPage)
        val cpmAfterForward = prefs.readingCharsPerMinute(HomeTabKey.LATER)
        assertTrue("Expected forward scroll to update CPM", cpmAfterForward != initialCpm)

        // Backward scroll (1 -> 0) updates page & anchoredProgress without recording a pace sample
        now += 35_000L
        harness.viewModel.readerActions.onScrollReaderPageVisible(0)
        advanceUntilIdle()
        val expectedPage0Progress = harness.viewModel.uiState.value.paginatedDocument!!.progressForPage(0)
        assertEquals(0, harness.viewModel.uiState.value.currentReaderPage)
        assertEquals(expectedPage0Progress, harness.viewModel.uiState.value.anchoredProgress, 0.0001f)
        assertEquals(cpmAfterForward, prefs.readingCharsPerMinute(HomeTabKey.LATER), 0.001f)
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
        harness.viewModel.readerActions.paginateReaderViewport(480, 800, 1.5f, 1.5f, 84)
        advanceUntilIdle()
        assertTrue(harness.viewModel.uiState.value.paginatedDocument!!.pageCount >= 3)

        val shelfWhileOpenBeforeTurn = harness.viewModel.uiState.value.laterArticles
        now = 25_000L
        harness.viewModel.readerActions.nextReaderPage()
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

        // Closing Reader applies the deferred shelf snapshot and pins active Later item at index 0
        harness.viewModel.readerActions.closeReaderToHome()
        advanceUntilIdle()
        val afterCloseState = harness.viewModel.uiState.value
        assertEquals(listOf("later_1", "later_0"), afterCloseState.laterArticles.map { it.id })
        assertTrue(afterCloseState.laterArticles[0].readingProgress > 0f)
        assertEquals("later_1", afterCloseState.continueReadingLaterArticle?.id)
    }


    @Test
    fun noOpOpenCloseAndBackgroundStop_doNotBumpLastReadOrEnqueueProgress_whilePageTurnCheckpointDoes() = runTest(testDispatcher) {
        val body = (1..20).joinToString("") { pIdx ->
            val sentences = (1..12).joinToString(" ") { sIdx ->
                "Chapter paragraph $pIdx sentence $sIdx with enough words to span multiple pages."
            }
            "<p>$sentences</p>"
        }
        val htmlFile = File(tempDir, "noop_progress_vm.html").apply {
            writeText("<html><body><h1>Progress Test</h1>$body</body></html>")
        }
        val initialTs = 1_760_000_000_000L
        var now = initialTs + 60_000L
        val doc = ReaderDocumentEntity(
            id = "later_noop_prog",
            tabSlot = TabSlot.LATER.name,
            accountId = InMemoryAccountStore.LEGACY_ACCOUNT_ID.value,
            remoteId = "later_noop_prog",
            kind = DocumentKinds.ARTICLE,
            location = DocumentLocations.LATER,
            title = "Progress Test",
            wordCount = 100,
            readingProgress = 0.10f,
            lastReadAtMs = initialTs,
            remoteUpdatedAtMs = initialTs,
            sortTimestampMs = initialTs,
            isDownloaded = true,
            localContentPath = htmlFile.absolutePath,
        )
        val harness = createHarness(
            initialDocs = listOf(doc),
            laterBackend = FakeLaterBackend(
                laterDocs = listOf(
                    testNormalizedDocument(
                        remoteId = doc.id,
                        tabSlot = TabSlot.LATER,
                        location = NormalizedArticleLocation.LATER,
                        title = doc.title,
                        readingProgress = 0.10f,
                        remoteUpdatedAtMs = initialTs,
                    ),
                ),
            ),
            nowMs = { now },
        )
        advanceUntilIdle()

        // 1. Open -> background stop WITHOUT turning a page: no DB timestamp bump, no UPDATE_PROGRESS sent
        harness.viewModel.openDocument(doc)
        advanceUntilIdle()
        harness.viewModel.readerActions.paginateReaderViewport(480, 680, 1.5f, 1.5f, 84)
        advanceUntilIdle()
        assertTrue((harness.viewModel.uiState.value.paginatedDocument?.pageCount ?: 0) >= 3)

        harness.viewModel.onBackgroundStop()
        advanceUntilIdle()
        assertEquals(initialTs, harness.documentDao.getById(doc.id)!!.lastReadAtMs)
        assertTrue(harness.laterBackend.progressUpdates.isEmpty())
        assertTrue(harness.outboxDao.getAllOrdered().isEmpty())

        // 2. Close to home WITHOUT turning a page: still no DB timestamp bump, no UPDATE_PROGRESS sent
        harness.viewModel.onForegroundStart()
        harness.viewModel.readerActions.closeReaderToHome()
        advanceUntilIdle()
        assertEquals(initialTs, harness.documentDao.getById(doc.id)!!.lastReadAtMs)
        assertTrue(harness.laterBackend.progressUpdates.isEmpty())
        assertTrue(harness.outboxDao.getAllOrdered().isEmpty())

        // 3. Re-open, turn page, wait >15s for local checkpoint, then background stop -> enqueues & flushes with checkpoint timestamp
        harness.viewModel.openDocument(doc)
        advanceUntilIdle()
        harness.viewModel.readerActions.paginateReaderViewport(480, 680, 1.5f, 1.5f, 84)
        advanceUntilIdle()

        val checkpointTs = initialTs + 120_000L
        now = checkpointTs
        harness.viewModel.readerActions.nextReaderPage()
        // Advance past 15s debounce so local checkpoint writes progress + lastReadAtMs = checkpointTs
        testScheduler.advanceTimeBy(ReaderSessionController.DEFAULT_PROGRESS_PERSIST_DEBOUNCE_MS + 1_000L)
        testScheduler.runCurrent()

        val afterCheckpoint = harness.documentDao.getById(doc.id)!!
        assertEquals(checkpointTs, afterCheckpoint.lastReadAtMs)
        assertTrue(harness.laterBackend.progressUpdates.isEmpty())

        // Later background stop at a later clock time must preserve checkpointTs as createdAtMs
        var capturedLocalTs = -1L
        harness.laterBackend.updateProgressHandler = { _, _, localUpdatedAtMs ->
            capturedLocalTs = localUpdatedAtMs
            null
        }
        now = initialTs + 600_000L
        harness.viewModel.onBackgroundStop()
        advanceUntilIdle()

        assertEquals(1, harness.laterBackend.progressUpdates.size)
        assertEquals(checkpointTs, capturedLocalTs)
        assertEquals(checkpointTs, harness.documentDao.getById(doc.id)!!.lastReadAtMs)
    }


    @Test
    fun switchFromDirtyDocToAnotherDoc_flushesPreviousDoc_andBookStatusChangeClearsDirtyProgress() = runTest(testDispatcher) {
        val body = (1..20).joinToString("") { pIdx ->
            val sentences = (1..12).joinToString(" ") { sIdx ->
                "Chapter paragraph $pIdx sentence $sIdx with enough words to span multiple pages."
            }
            "<p>$sentences</p>"
        }
        val htmlFileA = File(tempDir, "switch_doc_a.html").apply {
            writeText("<html><body><h1>Article A</h1>$body</body></html>")
        }
        val htmlFileB = File(tempDir, "switch_doc_b.html").apply {
            writeText("<html><body><h1>Article B</h1>$body</body></html>")
        }
        val epubFile = File(tempDir, "restart_book.epub").apply {
            writeBytes(
                ReaderTestFixtures.minimalEpubBytes(
                    title = "Status Clear Book",
                    chapters = listOf("Chapter 1" to "<html><body>$body</body></html>"),
                    includeNav = false,
                ),
            )
        }
        val initialTs = 1_760_000_000_000L
        var now = initialTs + 60_000L
        val docA = ReaderDocumentEntity(
            id = "later_switch_a",
            tabSlot = TabSlot.LATER.name,
            accountId = InMemoryAccountStore.LEGACY_ACCOUNT_ID.value,
            remoteId = "later_switch_a",
            kind = DocumentKinds.ARTICLE,
            location = DocumentLocations.LATER,
            title = "Article A",
            readingProgress = 0.0f,
            lastReadAtMs = initialTs,
            isDownloaded = true,
            localContentPath = htmlFileA.absolutePath,
        )
        val docB = ReaderDocumentEntity(
            id = "later_switch_b",
            tabSlot = TabSlot.LATER.name,
            accountId = InMemoryAccountStore.LEGACY_ACCOUNT_ID.value,
            remoteId = "later_switch_b",
            kind = DocumentKinds.ARTICLE,
            location = DocumentLocations.LATER,
            title = "Article B",
            readingProgress = 0.0f,
            lastReadAtMs = initialTs,
            isDownloaded = true,
            localContentPath = htmlFileB.absolutePath,
        )
        val book = ReaderDocumentEntity(
            id = "book_status_clear",
            tabSlot = TabSlot.BOOKS.name,
            accountId = InMemoryAccountStore.LEGACY_ACCOUNT_ID.value,
            remoteId = "book_status_clear",
            kind = DocumentKinds.BOOK,
            location = DocumentLocations.LATER,
            shelf = BookStatus.READING.mcpShelf,
            title = "Status Clear Book",
            readingProgress = 0.0f,
            lastReadAtMs = initialTs,
            isDownloaded = true,
            localContentPath = epubFile.absolutePath,
        )
        val harness = createHarness(
            initialDocs = listOf(docA, docB, book),
            nowMs = { now },
        )
        advanceUntilIdle()

        // 1. Open doc A, turn a page, then switch directly to doc B -> doc A progress is flushed immediately
        harness.viewModel.openDocument(docA)
        advanceUntilIdle()
        harness.viewModel.readerActions.paginateReaderViewport(480, 680, 1.5f, 1.5f, 84)
        advanceUntilIdle()
        harness.viewModel.readerActions.nextReaderPage()
        assertTrue(harness.laterBackend.progressUpdates.isEmpty())

        harness.viewModel.openDocument(docB)
        advanceUntilIdle()
        assertEquals(1, harness.laterBackend.progressUpdates.size)
        assertEquals(docA.id, harness.laterBackend.progressUpdates.single().first)

        // 2. Open book, turn a page, change status in-reader (to WANT_TO_READ), then close without turning -> no spurious UPDATE_PROGRESS
        harness.viewModel.openDocument(book)
        advanceUntilIdle()
        harness.viewModel.readerActions.paginateReaderViewport(480, 680, 1.5f, 1.5f, 84)
        advanceUntilIdle()
        harness.viewModel.readerActions.nextReaderPage()

        harness.viewModel.booksActions.setBookStatus(book.id, BookStatus.WANT_TO_READ)
        advanceUntilIdle()
        assertTrue(harness.booksBackend.progressUpdates.isEmpty())

        harness.viewModel.readerActions.closeReaderToHome()
        advanceUntilIdle()
        assertTrue(
            "Closing after in-reader status change without further page turns must not emit spurious UPDATE_PROGRESS",
            harness.booksBackend.progressUpdates.isEmpty(),
        )
    }


    @Test
    fun `out-of-window TOC jump passes targetOffset to ReadingSessionTracker and overlay switches clear wordLookupSheet`() = runTest(testDispatcher) {
        var now = 1_750_000_000_000L
        val ch1Body = (1..20).joinToString("") { "<p>Chapter 1 paragraph $it with text for pagination window.</p>" }
        val ch2Body = (1..20).joinToString("") { "<p>Chapter 2 paragraph $it with text for pagination window.</p>" }
        val ch3Body = (1..20).joinToString("") { "<p>Chapter 3 paragraph $it with text for pagination window.</p>" }
        val epubFile = File(tempDir, "out_of_window_offset.epub").apply {
            writeBytes(
                ReaderTestFixtures.minimalEpubBytes(
                    title = "Out Of Window Offsets",
                    chapters = listOf(
                        "Chapter 1" to "<html><body><h1>Chapter 1</h1>$ch1Body</body></html>",
                        "Chapter 2" to "<html><body><h1>Chapter 2</h1>$ch2Body</body></html>",
                        "Chapter 3" to "<html><body><h1>Chapter 3</h1>$ch3Body</body></html>",
                    ),
                ),
            )
        }
        val book = ReaderDocumentEntity(
            id = "oow_offset_book",
            tabSlot = TabSlot.BOOKS.name,
            remoteBookId = "rw_oow_offset_book",
            kind = DocumentKinds.BOOK,
            location = DocumentLocations.LATER,
            shelf = BookStatus.READING.mcpShelf,
            title = "Out Of Window Offsets",
            isDownloaded = true,
            localContentPath = epubFile.absolutePath,
        )
        val completedSessions = ArrayList<CompletedBookSession>()
        val sessionTracker = ReadingSessionTracker(
            nowMs = { now },
            onSessionCompleted = { completedSessions.add(it) },
        )
        val gate = ProgressiveGateDispatcher(testDispatcher)
        val (vm, _, _) = createProgressiveVm(
            initialDocs = listOf(book),
            nowMs = { now },
            gateDispatcher = gate,
            sessionTracker = sessionTracker,
        )
        testScheduler.runCurrent()

        vm.openDocument(book)
        testScheduler.runCurrent()
        gate.armForNextPartial(null) { vm.uiState.value.paginatedDocument }
        vm.readerActions.paginateReaderViewport(480, 680, 1.5f, 1.5f, 84)
        testScheduler.runCurrent()

        val partialCh1 = vm.uiState.value.paginatedDocument!!
        assertFalse(partialCh1.isComplete)
        val parsed = vm.uiState.value.parsedDocument!!
        val ch3Toc = parsed.toc.first { it.title == "Chapter 3" }
        val expectedCh3Offset = parsed.globalCharOffset(ch3Toc.blockIndex, ch3Toc.charOffset)
        assertTrue("Expected Chapter 3 offset > 0", expectedCh3Offset > 0)

        // Jump out-of-window from Chapter 1 directly to Chapter 3
        vm.readerActions.jumpToTocEntry(ch3Toc)
        gate.armForNextPartial(partialCh1) { vm.uiState.value.paginatedDocument }
        testScheduler.runCurrent()

        // Read 2 forward pages in Chapter 3 (>= 120s active) and close reader to flush the post-jump session
        now += 70_000L
        vm.readerActions.nextReaderPage()
        testScheduler.runCurrent()
        now += 70_000L
        vm.readerActions.nextReaderPage()
        testScheduler.runCurrent()

        gate.releaseAll()
        testScheduler.runCurrent()

        // Verify sibling overlay openers and openDocument clear any open wordLookupSheet (#24)
        val hit = com.epod.reader.engine.xray.PageWordHit(
            tappedWord = "Chapter",
            expandedPhrase = "Chapter",
            blockIndex = ch3Toc.blockIndex,
            localWordStart = 0,
            localWordEnd = 7,
            globalCharOffset = expectedCh3Offset + 10,
        )
        vm.xrayActions.onBookWordLongPressed(hit)
        testScheduler.runCurrent()
        assertNotNull(vm.uiState.value.wordLookupSheet)
        vm.readerActions.openLinkActionSheet("https://example.com/ref")
        assertNull(vm.uiState.value.wordLookupSheet)
        vm.readerActions.dismissLinkActionSheet()

        vm.xrayActions.onBookWordLongPressed(hit)
        testScheduler.runCurrent()
        assertNotNull(vm.uiState.value.wordLookupSheet)
        vm.readerActions.openImageAlt(com.epod.reader.engine.model.ImageAltText(primary = "Alt text"))
        assertNull(vm.uiState.value.wordLookupSheet)
        vm.readerActions.dismissImageAlt()

        vm.xrayActions.onBookWordLongPressed(hit)
        testScheduler.runCurrent()
        assertNotNull(vm.uiState.value.wordLookupSheet)
        vm.readerActions.requestConfirmAction(ConfirmAction.FINISH_BOOK)
        assertNull(vm.uiState.value.wordLookupSheet)
        vm.readerActions.cancelConfirmAction()

        vm.navigateBack()
        testScheduler.runCurrent()

        assertEquals(1, completedSessions.size)
        assertEquals(
            "Post-jump session startCharOffset must equal Chapter 3 targetOffset, not pre-jump page 0 offset",
            expectedCh3Offset,
            completedSessions[0].startCharOffset,
        )

        // Reopen with active wordLookupSheet then verify openDocument clears it too
        vm.openDocument(book)
        testScheduler.runCurrent()
        vm.xrayActions.onBookWordLongPressed(hit)
        testScheduler.runCurrent()
        assertNotNull(vm.uiState.value.wordLookupSheet)
        vm.openDocument(book)
        assertNull(vm.uiState.value.wordLookupSheet)
    }


    @Test
    fun screenLockOnStop_pausesBookSessionWithGraceWindowInsteadOfClosing() = runTest(testDispatcher) {
        var now = 100_000L
        val epub = File(tempDir, "files/books/lock_grace.epub").apply { parentFile?.mkdirs() }
        val longBody = (1..400).joinToString(" ") { "GraceWord$it" }
        ReaderTestFixtures.writeMinimalEpub(
            dest = epub,
            title = "Lock Grace Book",
            author = "Author",
            chapters = listOf("Ch 1" to "<html><body><p>$longBody</p></body></html>"),
        )
        val book = ReaderDocumentEntity(
            id = "lock_grace_book",
            tabSlot = TabSlot.BOOKS.name,
            providerId = ProviderType.READWISE.id,
            accountId = InMemoryAccountStore.LEGACY_ACCOUNT_ID.value,
            remoteId = "lock_grace_book",
            remoteBookId = "rw_lock_grace",
            kind = DocumentKinds.BOOK,
            location = DocumentLocations.LATER,
            shelf = "currently_reading",
            title = "Lock Grace Book",
            localContentPath = epub.absolutePath,
            isDownloaded = true,
        )
        val booksBackend = FakeBooksBackend()
        val harness = createHarness(
            initialDocs = listOf(book),
            booksBackend = booksBackend,
            nowMs = { now },
        )
        advanceUntilIdle()

        harness.viewModel.onForegroundStart()
        harness.viewModel.onScreenInteractiveChanged(true)
        harness.viewModel.openDocument(book)
        advanceUntilIdle()
        harness.viewModel.readerActions.paginateReaderViewport(480, 800, 1.5f, 1.5f, 48)
        advanceUntilIdle()

        // Read >= 120s and >= 2 page turns so closing would record a completed session
        now += 70_000L
        harness.viewModel.readerActions.nextReaderPage()
        advanceUntilIdle()
        now += 70_000L
        harness.viewModel.readerActions.nextReaderPage()
        advanceUntilIdle()

        // Screen locks: MainActivity ON_STOP synchronously reads PowerManager.isInteractive == false
        // and calls onScreenInteractiveChanged(false) immediately before onBackgroundStop().
        harness.viewModel.onScreenInteractiveChanged(false)
        harness.viewModel.onBackgroundStop()
        advanceUntilIdle()

        assertTrue(
            "Screen-lock ON_STOP must pause session in 10m grace window rather than closing it",
            booksBackend.recordedSessions.isEmpty(),
        )

        // Unlocking within 2 minutes resumes the same session seamlessly
        now += 120_000L
        harness.viewModel.onForegroundStart()
        harness.viewModel.onScreenInteractiveChanged(true)
        advanceUntilIdle()
        assertTrue(booksBackend.recordedSessions.isEmpty())

        // Leaving to Home now closes and records the single continuous session
        harness.viewModel.readerActions.closeReaderToHome()
        advanceUntilIdle()
        assertEquals(1, booksBackend.recordedSessions.size)
    }


    @Test
    fun documentSessionRoute_pausesFullLibraryRoomObserversWhileKeepingActiveDocLive() = runTest(testDispatcher) {
        val htmlFile = File(tempDir, "files/articles/obs_gate.html").apply {
            parentFile?.mkdirs()
            writeText((1..40).joinToString("") { "<p>Paragraph $it for observer gating verification.</p>" })
        }
        val doc = ReaderDocumentEntity(
            id = "obs_gate_doc",
            tabSlot = TabSlot.LATER.name,
            providerId = ProviderType.READWISE.id,
            accountId = InMemoryAccountStore.LEGACY_ACCOUNT_ID.value,
            remoteId = "obs_gate_doc",
            kind = DocumentKinds.ARTICLE,
            location = DocumentLocations.LATER,
            title = "Observer Gate Article",
            localContentPath = htmlFile.absolutePath,
            isDownloaded = true,
            isFavorite = false,
        )
        var fullLibraryEmissionsWhileReading = 0
        var activeDocEmissionsWhileReading = 0
        var inReader = false
        val countingDao = object : InMemoryReaderDocumentDao(listOf(doc)) {
            override fun observeFeedArticles() = super.observeFeedArticles().let { flow ->
                kotlinx.coroutines.flow.flow {
                    flow.collect { value ->
                        if (inReader) fullLibraryEmissionsWhileReading++
                        emit(value)
                    }
                }
            }
            override fun observeArticles(location: String) = super.observeArticles(location).let { flow ->
                kotlinx.coroutines.flow.flow {
                    flow.collect { value ->
                        if (inReader) fullLibraryEmissionsWhileReading++
                        emit(value)
                    }
                }
            }
            override fun observeBooks() = super.observeBooks().let { flow ->
                kotlinx.coroutines.flow.flow {
                    flow.collect { value ->
                        if (inReader) fullLibraryEmissionsWhileReading++
                        emit(value)
                    }
                }
            }
            override fun observeById(id: String) = super.observeById(id).let { flow ->
                kotlinx.coroutines.flow.flow {
                    flow.collect { value ->
                        if (inReader) activeDocEmissionsWhileReading++
                        emit(value)
                    }
                }
            }
        }
        val harness = createHarness(documentDaoOverride = countingDao)
        advanceUntilIdle()

        harness.viewModel.openDocument(doc)
        advanceUntilIdle()

        inReader = true
        fullLibraryEmissionsWhileReading = 0
        activeDocEmissionsWhileReading = 0

        // Simulate 15s progress tick write while on AppRoute.Reader
        countingDao.updateLocalProgress(doc.id, 0.35f, 123_456L)
        advanceUntilIdle()
        assertEquals(
            "Full-library observe* Room flows must be unsubscribed during active reading",
            0,
            fullLibraryEmissionsWhileReading,
        )
        assertTrue("Single-row observeById(activeDocId) must stay active", activeDocEmissionsWhileReading >= 1)

        // Non-progress metadata change (e.g., favorite updated in DB) propagates to activeDoc live
        countingDao.updateFavoriteState(doc.id, isFavorite = true, tagsJson = """["favorite"]""")
        advanceUntilIdle()
        assertTrue(harness.viewModel.uiState.value.activeDoc!!.isFavorite)
        assertEquals(0, fullLibraryEmissionsWhileReading)

        // Closing back to Home re-subscribes full-library observers cleanly
        inReader = false
        harness.viewModel.readerActions.closeReaderToHome()
        advanceUntilIdle()
        assertEquals(0.35f, harness.viewModel.uiState.value.laterArticles.single { it.id == doc.id }.readingProgress, 0.001f)
    }


    @Test
    fun screenLockUnlockBeforeForegroundStart_resumesPausedSessionCancelsSplitTimerAndClosesOnHomeStop() = runTest(testDispatcher) {
        val epubFile = File(tempDir, "unlock_restore.epub")
        val body = (1..200).joinToString(" ") { "UnlockWord$it" }
        ReaderTestFixtures.writeMinimalEpub(
            dest = epubFile,
            title = "Unlock Restore Book",
            chapters = listOf(
                "Chapter 1" to "<html><body><h1>Chapter 1</h1><p>$body</p></body></html>",
                "Chapter 2" to "<html><body><h1>Chapter 2</h1><p>$body</p></body></html>",
            ),
            includeNav = true,
        )

        var clockMs = 1_760_000_000_000L
        val sessionTracker = ReadingSessionTracker(nowMs = { clockMs })
        val book = ReaderDocumentEntity(
            id = "book_unlock_restore",
            kind = DocumentKinds.BOOK,
            location = DocumentLocations.LATER,
            remoteBookId = "rw_unlock_restore",
            title = "Unlock Restore Book",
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
        harness.viewModel.readerActions.paginateReaderViewport(480, 640, 1.5f, 1.5f, 84)
        advanceUntilIdle()

        // Active read segment 1: 70s + forward turn
        clockMs += 70_000L
        harness.viewModel.readerActions.nextReaderPage()
        advanceUntilIdle()

        // Screen-lock ON_STOP: MainActivity reports !interactive before onBackgroundStop()
        harness.viewModel.onScreenInteractiveChanged(false)
        harness.viewModel.onBackgroundStop()
        advanceUntilIdle()
        assertFalse(harness.viewModel.uiState.value.isScreenInteractive)
        assertTrue("Expected paused session after screen lock", sessionTracker.hasPausedSession)
        assertTrue(harness.outboxDao.getAllOrdered().none { it.mutationType == MutationTypes.CREATE_BOOK_SESSION })

        // Screen remains off for 4 minutes (< 10m split threshold)
        clockMs += 240_000L
        advanceTimeBy(240_000L)
        assertTrue(sessionTracker.hasPausedSession)
        assertTrue(harness.outboxDao.getAllOrdered().none { it.mutationType == MutationTypes.CREATE_BOOK_SESSION })

        // MainActivity ON_START restores interactive=true synchronously before onForegroundStart()
        harness.viewModel.onScreenInteractiveChanged(true)
        harness.viewModel.onForegroundStart()
        advanceUntilIdle()

        assertTrue("isScreenInteractive must be restored to true on unlock", harness.viewModel.uiState.value.isScreenInteractive)
        assertFalse("Paused session must resume cleanly on foreground start", sessionTracker.hasPausedSession)

        // Advancing virtual time past the 10-minute split timer must NOT split/expire the resumed session
        clockMs += 60_000L
        advanceTimeBy(ReadingSessionTracker.SESSION_SPLIT_GAP_MS + 5_000L)
        harness.viewModel.readerActions.nextReaderPage()
        advanceUntilIdle()
        assertTrue(
            "Cancelled 10-minute split timer must not emit a session while actively reading",
            harness.outboxDao.getAllOrdered().none { it.mutationType == MutationTypes.CREATE_BOOK_SESSION },
        )

        // Subsequent Home-button ON_STOP (while interactive) closes and enqueues the combined 130s session
        harness.viewModel.onBackgroundStop()
        advanceUntilIdle()

        val sessions = harness.outboxDao.getAllOrdered().filter { it.mutationType == MutationTypes.CREATE_BOOK_SESSION }
        assertEquals("Home-button ON_STOP while interactive must close the resumed session", 1, sessions.size)
        assertTrue(
            "Expected combined 130s active reading session (70s + 60s), got ${sessions[0].payloadJson}",
            sessions[0].payloadJson.contains("\"durationSeconds\":130"),
        )
    }

}
