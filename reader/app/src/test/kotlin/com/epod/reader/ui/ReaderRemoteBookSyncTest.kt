package com.epod.reader.ui

import com.epod.reader.backends.model.NormalizedArticleLocation
import com.epod.reader.backends.model.NormalizedBookShelf
import com.epod.reader.backends.model.TabSlot
import com.epod.reader.data.db.BookStatus
import com.epod.reader.data.db.DocumentKinds
import com.epod.reader.data.db.DocumentLocations
import com.epod.reader.data.db.MutationTypes
import com.epod.reader.data.db.ReaderDocumentEntity
import com.epod.reader.data.prefs.ReadingSessionTracker
import com.epod.reader.hasActiveReaderOverlay
import com.epod.reader.isReaderSwipeBackEnabled
import com.epod.reader.testutil.DEFAULT_TEST_NOW_MS
import com.epod.reader.testutil.FakeBooksBackend
import com.epod.reader.testutil.ReaderTestFixtures
import com.epod.reader.testutil.testNormalizedBook
import com.epod.reader.ui.screens.formatRemoteSyncPercentPair
import java.io.File
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import com.epod.reader.ui.state.AppRoute

@OptIn(ExperimentalCoroutinesApi::class)
class ReaderRemoteBookSyncTest : ReaderViewModelTestBase() {

    private fun writeThreeChapterBookEpub(name: String): File {
        val epubFile = File(tempDir, name)
        val chBody = (1..140).joinToString(" ") { "ChapterParagraphWord$it" }
        ReaderTestFixtures.writeMinimalEpub(
            dest = epubFile,
            title = "Multi-Device Novel",
            chapters = listOf(
                "Chapter 1: Departure" to "<html><body><h1>Chapter 1: Departure</h1><p>$chBody</p></body></html>",
                "Chapter 2: Crossing" to "<html><body><h1>Chapter 2: Crossing</h1><p>$chBody</p></body></html>",
                "Chapter 3: Arrival" to "<html><body><h1>Chapter 3: Arrival</h1><p>$chBody</p></body></html>",
            ),
            includeNav = true,
        )
        return epubFile
    }

    private fun createLocalBook(
        epubFile: File,
        id: String = "rw_book_1",
        remoteId: String = "remote_book_1",
        progress: Float = 0f,
        shelf: String = BookStatus.READING.mcpShelf,
        location: String = DocumentLocations.LATER,
        remoteUpdatedAtMs: Long = DEFAULT_TEST_NOW_MS - 60_000L,
        lastReadAtMs: Long = DEFAULT_TEST_NOW_MS - 60_000L,
    ): ReaderDocumentEntity = ReaderDocumentEntity(
        id = id,
        tabSlot = TabSlot.BOOKS.name,
        remoteId = remoteId,
        kind = DocumentKinds.BOOK,
        location = location,
        remoteBookId = "mcp_book_1",
        shelf = shelf,
        title = "Multi-Device Novel",
        author = "Author Name",
        localContentPath = epubFile.absolutePath,
        isDownloaded = true,
        readingProgress = progress,
        lastReadAtMs = lastReadAtMs,
        remoteUpdatedAtMs = remoteUpdatedAtMs,
        sortTimestampMs = lastReadAtMs,
    )

    private fun paginateStandardKompakt(vm: ReaderViewModel) {
        vm.readerActions.paginateReaderViewport(
            viewportWidthPx = 480,
            viewportHeightPx = 720,
            density = 1.5f,
            scaledDensity = 1.5f,
            footerReservePx = 0,
        )
    }

    @Test
    fun openBook_withLaterRemotePosition_showsSheetAndJumpsCleanlyWithoutBogusSessionOrOutbox() = runTest(testDispatcher) {
        val epubFile = writeThreeChapterBookEpub("open_sync.epub")
        var clockMs = DEFAULT_TEST_NOW_MS
        val sessionTracker = ReadingSessionTracker(nowMs = { clockMs })
        val localBook = createLocalBook(
            epubFile = epubFile,
            progress = 0f,
            shelf = BookStatus.WANT_TO_READ.mcpShelf,
        )
        val booksBackend = FakeBooksBackend(
            books = listOf(
                testNormalizedBook(
                    remoteDocId = localBook.remoteId,
                    title = localBook.title,
                    readingProgress = 0.72f,
                    remoteUpdatedAtMs = clockMs + 5_000L,
                ),
            ),
        )
        val harness = createHarness(
            booksBackend = booksBackend,
            initialDocs = listOf(localBook),
            nowMs = { clockMs },
            sessionTracker = sessionTracker,
        )
        advanceUntilIdle()

        harness.viewModel.openDocument(localBook)
        advanceUntilIdle()
        // Remote fetch finishes before viewport pagination -> sheet waits until book is paginated.
        assertNull(harness.viewModel.uiState.value.remoteProgressSyncSheet)

        paginateStandardKompakt(harness.viewModel)
        advanceUntilIdle()

        val sheet = harness.viewModel.uiState.value.remoteProgressSyncSheet
        assertNotNull("Expected sync sheet once paginated", sheet)
        assertEquals(localBook.id, sheet!!.docId)
        assertEquals(0f, sheet.currentProgress, 0.001f)
        assertEquals(0.72f, sheet.remoteProgress, 0.001f)
        assertEquals("Chapter 1: Departure", sheet.currentChapterTitle)
        assertEquals("Chapter 3: Arrival", sheet.targetChapterTitle)
        assertTrue(hasActiveReaderOverlay(harness.viewModel.uiState.value))
        assertFalse(isReaderSwipeBackEnabled(AppRoute.Reader(localBook.id), harness.viewModel.uiState.value))

        val prevJumpSeq = harness.viewModel.uiState.value.readerJumpSeq
        harness.viewModel.readerActions.jumpToRemoteSyncedProgress()
        advanceUntilIdle()

        val afterJump = harness.viewModel.uiState.value
        assertNull(afterJump.remoteProgressSyncSheet)
        assertEquals(prevJumpSeq + 1L, afterJump.readerJumpSeq)
        assertEquals(0.72f, afterJump.anchoredProgress, 0.001f)
        assertTrue("Expected jump to advance past page 0", afterJump.currentReaderPage > 0)
        assertEquals(BookStatus.READING, afterJump.activeDoc?.resolvedBookStatus)

        val persisted = harness.documentDao.getById(localBook.id)!!
        assertEquals(0.72f, persisted.readingProgress, 0.001f)
        assertEquals(BookStatus.READING.mcpShelf, persisted.shelf)
        assertTrue(
            "Adopting remote progress should not enqueue redundant UPDATE_PROGRESS outbox",
            harness.outboxDao.getAllOrdered().none { it.mutationType == MutationTypes.UPDATE_PROGRESS },
        )
        assertTrue(
            "Jumping to synced remote spot should not create a bogus reading session",
            booksBackend.recordedSessions.isEmpty(),
        )
    }

    @Test
    fun appWakeAndScreenWake_bypassForegroundCooldown_dedupBurst_andHonorDismissUntilRemoteAdvances() = runTest(testDispatcher) {
        val epubFile = writeThreeChapterBookEpub("wake_sync.epub")
        var clockMs = DEFAULT_TEST_NOW_MS
        val localBook = createLocalBook(epubFile = epubFile, progress = 0f)
        var metadataFetchCount = 0
        val booksBackend = FakeBooksBackend(
            books = listOf(
                testNormalizedBook(
                    remoteDocId = localBook.remoteId,
                    title = localBook.title,
                    readingProgress = 0f,
                    remoteUpdatedAtMs = clockMs - 60_000L,
                ),
            ),
            onFetchDocumentHook = { metadataFetchCount++ },
        )
        val harness = createHarness(
            booksBackend = booksBackend,
            initialDocs = listOf(localBook),
            nowMs = { clockMs },
        )
        advanceUntilIdle()

        // Run a foreground start so the 5-minute full-sync cooldown is active.
        harness.viewModel.onForegroundStart()
        advanceUntilIdle()
        metadataFetchCount = 0

        harness.viewModel.openDocument(localBook)
        paginateStandardKompakt(harness.viewModel)
        advanceUntilIdle()
        assertNull(harness.viewModel.uiState.value.remoteProgressSyncSheet)
        assertEquals(1, metadataFetchCount)

        // Background the app, read on another device 30s later (well within 5-minute cooldown),
        // then wake screen + resume foreground in quick succession.
        harness.viewModel.onBackgroundStop()
        harness.viewModel.onScreenInteractiveChanged(false)
        clockMs += 30_000L
        booksBackend.books = listOf(
            testNormalizedBook(
                remoteDocId = localBook.remoteId,
                title = localBook.title,
                readingProgress = 0.45f,
                remoteUpdatedAtMs = clockMs - 5_000L,
            ),
        )

        harness.viewModel.onForegroundStart()
        harness.viewModel.onScreenInteractiveChanged(true)
        advanceUntilIdle()

        // Burst of onForegroundStart + onScreenInteractiveChanged(true) within 2s is deduplicated.
        assertEquals(2, metadataFetchCount)
        val firstPrompt = harness.viewModel.uiState.value.remoteProgressSyncSheet
        assertNotNull(firstPrompt)
        assertEquals(0.45f, firstPrompt!!.remoteProgress, 0.001f)

        // Dismiss via Back button ("Stay Here") -> keeps local progress in DB and suppresses repeat prompt.
        harness.viewModel.navigateBack()
        advanceUntilIdle()
        assertNull(harness.viewModel.uiState.value.remoteProgressSyncSheet)
        assertEquals(0f, harness.documentDao.getById(localBook.id)!!.readingProgress, 0.001f)

        // Screen lock -> wake 10s later with same remote position: checks server, does NOT re-nag.
        harness.viewModel.onScreenInteractiveChanged(false)
        clockMs += 10_000L
        harness.viewModel.onScreenInteractiveChanged(true)
        advanceUntilIdle()
        assertEquals(3, metadataFetchCount)
        assertNull("Should not re-prompt for already dismissed remote spot", harness.viewModel.uiState.value.remoteProgressSyncSheet)

        // Another device advances further to 0.78 -> next screen wake offers the new position.
        harness.viewModel.onScreenInteractiveChanged(false)
        clockMs += 10_000L
        booksBackend.books = listOf(
            testNormalizedBook(
                remoteDocId = localBook.remoteId,
                title = localBook.title,
                readingProgress = 0.78f,
                remoteUpdatedAtMs = clockMs - 1_000L,
            ),
        )
        harness.viewModel.onScreenInteractiveChanged(true)
        advanceUntilIdle()
        assertEquals(4, metadataFetchCount)
        val secondPrompt = harness.viewModel.uiState.value.remoteProgressSyncSheet
        assertNotNull("Newer further remote spot should prompt again", secondPrompt)
        assertEquals(0.78f, secondPrompt!!.remoteProgress, 0.001f)

        // Volume key dismisses the sync sheet cleanly without turning the page.
        val pageBeforeVol = harness.viewModel.uiState.value.currentReaderPage
        assertTrue(harness.viewModel.onVolumeDownPressed())
        assertNull(harness.viewModel.uiState.value.remoteProgressSyncSheet)
        assertEquals(pageBeforeVol, harness.viewModel.uiState.value.currentReaderPage)
    }

    @Test
    fun offlineOpen_thenNetworkReconnect_checksRemoteAndShowsSheet() = runTest(testDispatcher) {
        val epubFile = writeThreeChapterBookEpub("offline_reconnect.epub")
        val clockMs = DEFAULT_TEST_NOW_MS
        val localBook = createLocalBook(epubFile = epubFile, progress = 0f)
        val booksBackend = FakeBooksBackend(
            books = listOf(
                testNormalizedBook(
                    remoteDocId = localBook.remoteId,
                    title = localBook.title,
                    readingProgress = 0.60f,
                    remoteUpdatedAtMs = clockMs + 10_000L,
                ),
            ),
        )
        val harness = createHarness(
            booksBackend = booksBackend,
            initialDocs = listOf(localBook),
            nowMs = { clockMs },
            networkOnline = false,
        )
        advanceUntilIdle()

        harness.viewModel.onForegroundStart()
        harness.viewModel.openDocument(localBook)
        paginateStandardKompakt(harness.viewModel)
        advanceUntilIdle()
        assertNull(harness.viewModel.uiState.value.remoteProgressSyncSheet)

        // Wi-Fi comes online after Kompakt wakes up -> triggers deferred remote progress check.
        harness.networkMonitor.setState(isConnected = true, isUnmeteredWifi = true)
        advanceUntilIdle()

        val sheet = harness.viewModel.uiState.value.remoteProgressSyncSheet
        assertNotNull("Reconnect should run pending book progress check", sheet)
        assertEquals(0.60f, sheet!!.remoteProgress, 0.001f)
    }

    @Test
    fun samePageTinyDelta_behindRemote_andDoneBook_doNotShowSheet() = runTest(testDispatcher) {
        val epubFile = writeThreeChapterBookEpub("no_false_positive.epub")
        val clockMs = DEFAULT_TEST_NOW_MS
        val localBook = createLocalBook(epubFile = epubFile, progress = 0f)
        val booksBackend = FakeBooksBackend(
            books = listOf(
                testNormalizedBook(
                    remoteDocId = localBook.remoteId,
                    title = localBook.title,
                    readingProgress = 0.002f, // still within page 0's char range
                    remoteUpdatedAtMs = clockMs + 1_000L,
                ),
            ),
        )
        val harness = createHarness(
            booksBackend = booksBackend,
            initialDocs = listOf(localBook),
            nowMs = { clockMs },
        )
        advanceUntilIdle()

        harness.viewModel.openDocument(localBook)
        paginateStandardKompakt(harness.viewModel)
        advanceUntilIdle()
        assertNull("Tiny delta on the same visible page must not show sheet", harness.viewModel.uiState.value.remoteProgressSyncSheet)

        // Finished book should never show sync sheet either.
        val doneBook = createLocalBook(
            epubFile = epubFile,
            id = "rw_book_done",
            remoteId = "remote_book_done",
            progress = 0.2f,
            shelf = BookStatus.FINISHED.mcpShelf,
            location = DocumentLocations.ARCHIVE,
        )
        harness.documentDao.upsert(doneBook)
        booksBackend.books = booksBackend.books + testNormalizedBook(
            remoteDocId = doneBook.remoteId,
            title = doneBook.title,
            shelf = NormalizedBookShelf.FINISHED,
            location = NormalizedArticleLocation.ARCHIVE,
            readingProgress = 1f,
            remoteUpdatedAtMs = clockMs + 2_000L,
        )
        harness.viewModel.openDocument(doneBook)
        paginateStandardKompakt(harness.viewModel)
        advanceUntilIdle()
        assertNull("Finished books must not prompt for remote progress sync", harness.viewModel.uiState.value.remoteProgressSyncSheet)
    }

    @Test
    fun passiveRoomUpdateFromBackgroundSync_offersJumpWhenOpenBookAdvancesRemotely() = runTest(testDispatcher) {
        val epubFile = writeThreeChapterBookEpub("passive_sync.epub")
        var clockMs = DEFAULT_TEST_NOW_MS
        val localBook = createLocalBook(
            epubFile = epubFile,
            progress = 0f,
            remoteUpdatedAtMs = clockMs - 60_000L,
        )
        val booksBackend = FakeBooksBackend(
            books = listOf(
                testNormalizedBook(
                    remoteDocId = localBook.remoteId,
                    title = localBook.title,
                    readingProgress = 0f,
                    remoteUpdatedAtMs = clockMs - 60_000L,
                ),
            ),
        )
        val harness = createHarness(
            booksBackend = booksBackend,
            initialDocs = listOf(localBook),
            nowMs = { clockMs },
        )
        advanceUntilIdle()

        harness.viewModel.openDocument(localBook)
        paginateStandardKompakt(harness.viewModel)
        advanceUntilIdle()
        assertNull(harness.viewModel.uiState.value.remoteProgressSyncSheet)

        // Simulate a background catalog sync or outbox reconciliation updating Room directly.
        clockMs += 20_000L
        harness.documentDao.upsert(
            localBook.copy(
                readingProgress = 0.68f,
                remoteUpdatedAtMs = clockMs,
                lastReadAtMs = clockMs,
                sortTimestampMs = clockMs,
            ),
        )
        advanceUntilIdle()

        val sheet = harness.viewModel.uiState.value.remoteProgressSyncSheet
        assertNotNull("Passive Room remote update while book is open should offer jump", sheet)
        assertEquals(0.68f, sheet!!.remoteProgress, 0.001f)
    }

    @Test
    fun formatRemoteSyncPercentPair_disambiguatesCloseValuesWithOneDecimal() {
        assertEquals("14%" to "42%", formatRemoteSyncPercentPair(0.14f, 0.42f))
        assertEquals("42.1%" to "42.4%", formatRemoteSyncPercentPair(0.421f, 0.424f))
    }

    @Test
    fun closeAndReopenBook_clearsSessionDismissal_andOutboxFlushPrecedesRemoteCheck() = runTest(testDispatcher) {
        val epubFile = writeThreeChapterBookEpub("reopen_and_outbox.epub")
        var clockMs = DEFAULT_TEST_NOW_MS
        val localBook = createLocalBook(epubFile = epubFile, progress = 0f)
        val events = ArrayList<String>()
        val booksBackend = object : FakeBooksBackend(
            books = listOf(
                testNormalizedBook(
                    remoteDocId = localBook.remoteId,
                    title = localBook.title,
                    readingProgress = 0.65f,
                    remoteUpdatedAtMs = clockMs - 5_000L,
                ),
            ),
        ) {
            override suspend fun updateBookProgress(
                account: com.epod.reader.backends.model.AccountRecord,
                remoteDocId: String,
                progress: Float,
                localUpdatedAtMs: Long,
            ): com.epod.reader.backends.model.RemoteProgressState? {
                events.add("flush:$progress")
                books = listOf(
                    testNormalizedBook(
                        remoteDocId = remoteDocId,
                        title = localBook.title,
                        readingProgress = progress,
                        remoteUpdatedAtMs = localUpdatedAtMs,
                    ),
                )
                return super.updateBookProgress(account, remoteDocId, progress, localUpdatedAtMs)
            }

            override suspend fun fetchBookMetadata(
                account: com.epod.reader.backends.model.AccountRecord,
                remoteDocId: String,
            ): com.epod.reader.backends.model.NormalizedBook? {
                events.add("fetch:$remoteDocId")
                return super.fetchBookMetadata(account, remoteDocId)
            }
        }
        val harness = createHarness(
            booksBackend = booksBackend,
            initialDocs = listOf(localBook),
            nowMs = { clockMs },
        )
        advanceUntilIdle()

        // 1. Open, dismiss sheet, close to Home, then explicitly re-open -> offered again.
        harness.viewModel.onForegroundStart()
        advanceUntilIdle()
        harness.viewModel.openDocument(localBook)
        paginateStandardKompakt(harness.viewModel)
        advanceUntilIdle()
        assertNotNull(harness.viewModel.uiState.value.remoteProgressSyncSheet)

        harness.viewModel.readerActions.dismissRemoteProgressSyncSheet()
        assertNull(harness.viewModel.uiState.value.remoteProgressSyncSheet)

        harness.viewModel.readerActions.closeReaderToHome()
        advanceUntilIdle()

        harness.viewModel.openDocument(localBook)
        paginateStandardKompakt(harness.viewModel)
        advanceUntilIdle()
        assertNotNull("Explicitly re-opening book should re-offer remote position", harness.viewModel.uiState.value.remoteProgressSyncSheet)
        harness.viewModel.readerActions.dismissRemoteProgressSyncSheet()

        // 2. Queue a newer local progress update offline, then wake online -> outbox flushes BEFORE fetch.
        events.clear()
        harness.networkMonitor.setState(isConnected = false, isUnmeteredWifi = false)
        clockMs += 10_000L
        harness.syncHarness!!.syncCoordinator.recordReadingProgress(
            docId = localBook.id,
            progress = 0.80f,
            enqueueSync = true,
        )
        harness.viewModel.onScreenInteractiveChanged(false)
        harness.networkMonitor.setState(isConnected = true, isUnmeteredWifi = true)
        clockMs += 10_000L
        harness.viewModel.onScreenInteractiveChanged(true)
        advanceUntilIdle()

        val flushIdx = events.indexOfFirst { it.startsWith("flush:") }
        val fetchIdx = events.indexOfFirst { it.startsWith("fetch:") }
        assertTrue("Expected outbox flush before fetchBookMetadata, got $events", flushIdx in 0 until fetchIdx)
    }

    @Test
    fun failedOutboxFlush_doesNotSurfaceStaleRemoteProgressOverPendingLocalMutation() = runTest(testDispatcher) {
        val epubFile = writeThreeChapterBookEpub("failed_flush.epub")
        var clockMs = DEFAULT_TEST_NOW_MS
        val localBook = createLocalBook(epubFile = epubFile, progress = 0.10f)
        val booksBackend = FakeBooksBackend(
            books = listOf(
                testNormalizedBook(
                    remoteDocId = localBook.remoteId,
                    title = localBook.title,
                    readingProgress = 0.70f,
                    remoteUpdatedAtMs = clockMs - 5_000L,
                ),
            ),
            failUpdateProgressException = com.epod.reader.backends.model.BackendException.TransientServer(503, "Temp error"),
        )
        val harness = createHarness(
            booksBackend = booksBackend,
            initialDocs = listOf(localBook),
            nowMs = { clockMs },
        )
        advanceUntilIdle()

        // Enqueue a pending local UPDATE_PROGRESS that fails to flush transiently.
        harness.syncHarness!!.syncCoordinator.recordReadingProgress(
            docId = localBook.id,
            progress = 0.15f,
            enqueueSync = true,
        )
        harness.viewModel.openDocument(localBook.copy(readingProgress = 0.15f))
        paginateStandardKompakt(harness.viewModel)
        advanceUntilIdle()

        assertNull(
            "Failed outbox flush must suppress stale remote prompt",
            harness.viewModel.uiState.value.remoteProgressSyncSheet,
        )
    }

    @Test
    fun backwardScrubWhileOnline_doesNotFalselyPromptOwnOlderServerPosition() = runTest(testDispatcher) {
        val epubFile = writeThreeChapterBookEpub("backward_scrub.epub")
        var clockMs = DEFAULT_TEST_NOW_MS
        val localBook = createLocalBook(
            epubFile = epubFile,
            progress = 0.70f,
            remoteUpdatedAtMs = clockMs - 10_000L,
        )
        val booksBackend = FakeBooksBackend(
            books = listOf(
                testNormalizedBook(
                    remoteDocId = localBook.remoteId,
                    title = localBook.title,
                    readingProgress = 0.70f,
                    remoteUpdatedAtMs = clockMs - 10_000L,
                ),
            ),
        )
        val harness = createHarness(
            booksBackend = booksBackend,
            initialDocs = listOf(localBook),
            nowMs = { clockMs },
        )
        advanceUntilIdle()

        harness.viewModel.onForegroundStart()
        harness.viewModel.openDocument(localBook)
        paginateStandardKompakt(harness.viewModel)
        advanceUntilIdle()
        assertNull(harness.viewModel.uiState.value.remoteProgressSyncSheet)

        // User intentionally jumps backwards to Chapter 1 via TOC (local progress dirty, not yet flushed).
        val firstToc = harness.viewModel.uiState.value.parsedDocument!!.toc.first()
        harness.viewModel.readerActions.jumpToTocEntry(firstToc)
        advanceUntilIdle()
        assertEquals(0, harness.viewModel.uiState.value.currentReaderPage)

        // Screen wakes without onBackgroundStop (or network reconnects) -> server still has device's own T1=0.70.
        harness.viewModel.onScreenInteractiveChanged(false)
        clockMs += 5_000L
        harness.viewModel.onScreenInteractiveChanged(true)
        advanceUntilIdle()

        assertNull(
            "Dirty local backward scrub must not prompt for device's own older remote position",
            harness.viewModel.uiState.value.remoteProgressSyncSheet,
        )
    }

    @Test
    fun stayHereAfterPassiveRoomSync_restoresLocalProgressInRoom_andDeferralAcrossTocAndFormattingWorks() = runTest(testDispatcher) {
        val epubFile = writeThreeChapterBookEpub("stay_and_defer.epub")
        var clockMs = DEFAULT_TEST_NOW_MS
        val localBook = createLocalBook(
            epubFile = epubFile,
            progress = 0.10f,
            remoteUpdatedAtMs = clockMs - 60_000L,
        )
        val booksBackend = FakeBooksBackend(
            books = listOf(
                testNormalizedBook(
                    remoteDocId = localBook.remoteId,
                    title = localBook.title,
                    readingProgress = 0.10f,
                    remoteUpdatedAtMs = clockMs - 60_000L,
                ),
            ),
        )
        val harness = createHarness(
            booksBackend = booksBackend,
            initialDocs = listOf(localBook),
            nowMs = { clockMs },
        )
        advanceUntilIdle()

        harness.viewModel.openDocument(localBook)
        paginateStandardKompakt(harness.viewModel)
        advanceUntilIdle()
        val initialAnchored = harness.viewModel.uiState.value.anchoredProgress

        // Open TOC -> background sync updates Room while user is on TOC -> prompt must defer, not be lost.
        harness.viewModel.readerActions.openToc()
        assertTrue(harness.viewModel.uiState.value.route is AppRoute.Toc)
        clockMs += 15_000L
        harness.documentDao.upsert(
            localBook.copy(
                readingProgress = 0.75f,
                remoteUpdatedAtMs = clockMs,
                lastReadAtMs = clockMs,
                sortTimestampMs = clockMs,
            ),
        )
        advanceUntilIdle()
        assertNull(harness.viewModel.uiState.value.remoteProgressSyncSheet)

        // Return from TOC to Reader -> deferred prompt appears immediately.
        harness.viewModel.navigateBack()
        advanceUntilIdle()
        val deferredSheet = harness.viewModel.uiState.value.remoteProgressSyncSheet
        assertNotNull("Prompt arriving on TOC should surface upon returning to Reader", deferredSheet)
        assertEquals(0.75f, deferredSheet!!.remoteProgress, 0.001f)

        // Tap "Stay Here" -> Room is restored to local anchored progress without enqueuing an outbox overwrite.
        harness.viewModel.readerActions.dismissRemoteProgressSyncSheet()
        advanceUntilIdle()
        assertNull(harness.viewModel.uiState.value.remoteProgressSyncSheet)
        assertEquals(
            initialAnchored,
            harness.documentDao.getById(localBook.id)!!.readingProgress,
            0.001f,
        )
        assertTrue(
            "Stay Here must not enqueue an outbox PATCH overwriting server",
            harness.outboxDao.getAllOrdered().none { it.mutationType == MutationTypes.UPDATE_PROGRESS },
        )
    }

    @Test
    fun wtrJump_enqueuesReadingStatusSync_andDualPaneAndContinuousScrollJumpCleanly() = runTest(testDispatcher) {
        val epubFile = writeThreeChapterBookEpub("wtr_dual_continuous.epub")
        var clockMs = DEFAULT_TEST_NOW_MS
        val localBook = createLocalBook(
            epubFile = epubFile,
            progress = 0f,
            shelf = BookStatus.WANT_TO_READ.mcpShelf,
        )
        val booksBackend = FakeBooksBackend(
            books = listOf(
                testNormalizedBook(
                    remoteDocId = localBook.remoteId,
                    title = localBook.title,
                    shelf = NormalizedBookShelf.WANT_TO_READ,
                    readingProgress = 0.74f,
                    remoteUpdatedAtMs = clockMs + 5_000L,
                ),
            ),
        )
        val harness = createHarness(
            booksBackend = booksBackend,
            initialDocs = listOf(localBook),
            nowMs = { clockMs },
        )
        advanceUntilIdle()

        // Enable dual-pane on wide bucket (tablet/foldable unfolded).
        harness.viewModel.openDocument(localBook)
        harness.viewModel.readerActions.paginateReaderViewport(
            viewportWidthPx = 1200,
            viewportHeightPx = 900,
            density = 1.5f,
            scaledDensity = 1.5f,
            footerReservePx = 0,
        )
        advanceUntilIdle()
        harness.viewModel.appearanceActions.setDualPane(true)
        advanceUntilIdle()

        assertTrue(harness.viewModel.uiState.value.isEffectiveDualPane)
        assertNotNull(harness.viewModel.uiState.value.remoteProgressSyncSheet)

        harness.viewModel.readerActions.jumpToRemoteSyncedProgress()
        advanceUntilIdle()

        val afterDualJump = harness.viewModel.uiState.value
        assertEquals(0, afterDualJump.currentReaderPage % 2)
        assertTrue(afterDualJump.currentReaderPage > 0)
        assertTrue(
            "WTR -> READING promotion on jump must sync status to backend",
            booksBackend.setBookStatusCalls.any {
                it.remoteDocId == localBook.remoteId && it.shelf == NormalizedBookShelf.CURRENTLY_READING
            },
        )

        // Switch to Non-E-Ink continuous scroll mode and advance remote further -> jump updates page & jumpSeq.
        harness.viewModel.appearanceActions.setNonEInkMode(true)
        harness.viewModel.appearanceActions.setReaderPaginationEnabled(false)
        advanceUntilIdle()
        assertFalse(harness.viewModel.uiState.value.isEffectiveReaderPaginated)

        harness.viewModel.onForegroundStart()
        clockMs += 10_000L
        booksBackend.books = listOf(
            testNormalizedBook(
                remoteDocId = localBook.remoteId,
                title = localBook.title,
                shelf = NormalizedBookShelf.CURRENTLY_READING,
                readingProgress = 0.95f,
                remoteUpdatedAtMs = clockMs,
            ),
        )
        harness.viewModel.onScreenInteractiveChanged(false)
        harness.viewModel.onScreenInteractiveChanged(true)
        advanceUntilIdle()
        assertNotNull(harness.viewModel.uiState.value.remoteProgressSyncSheet)

        val seqBefore = harness.viewModel.uiState.value.readerJumpSeq
        harness.viewModel.readerActions.jumpToRemoteSyncedProgress()
        advanceUntilIdle()
        assertEquals(seqBefore + 1L, harness.viewModel.uiState.value.readerJumpSeq)
        assertEquals(0.95f, harness.viewModel.uiState.value.anchoredProgress, 0.001f)
    }

    @Test
    fun progressivePagination_outOfWindowRemoteJump_repaginatesToTargetChapter() = runTest(testDispatcher) {
        // Large multi-chapter EPUB triggers progressive windowed pagination (!paginated.isComplete).
        val epubFile = File(tempDir, "large_progressive.epub")
        val bigParagraph = (1..260).joinToString(" ") { "LongChapterTextWord$it" }
        val chapters = (1..12).map { ch ->
            "Chapter $ch" to "<html><body><h1>Chapter $ch</h1><p>$bigParagraph</p><p>$bigParagraph</p></body></html>"
        }
        ReaderTestFixtures.writeMinimalEpub(
            dest = epubFile,
            title = "Epic Progressive Novel",
            chapters = chapters,
            includeNav = true,
        )
        val clockMs = DEFAULT_TEST_NOW_MS
        val localBook = createLocalBook(epubFile = epubFile, id = "rw_epic", remoteId = "remote_epic", progress = 0f)
        val booksBackend = FakeBooksBackend(
            books = listOf(
                testNormalizedBook(
                    remoteDocId = localBook.remoteId,
                    title = localBook.title,
                    readingProgress = 0.85f,
                    remoteUpdatedAtMs = clockMs + 5_000L,
                ),
            ),
        )
        val harness = createHarness(
            booksBackend = booksBackend,
            initialDocs = listOf(localBook),
            nowMs = { clockMs },
        )
        advanceUntilIdle()

        harness.viewModel.openDocument(localBook)
        paginateStandardKompakt(harness.viewModel)
        advanceUntilIdle()

        val sheet = harness.viewModel.uiState.value.remoteProgressSyncSheet
        assertNotNull(sheet)
        assertEquals("Chapter 1", sheet!!.currentChapterTitle)
        assertTrue(
            "Expected target chapter near end of book, got ${sheet.targetChapterTitle}",
            sheet.targetChapterTitle in setOf("Chapter 10", "Chapter 11", "Chapter 12"),
        )

        harness.viewModel.readerActions.jumpToRemoteSyncedProgress()
        advanceUntilIdle()

        val afterJump = harness.viewModel.uiState.value
        assertNull(afterJump.remoteProgressSyncSheet)
        assertEquals(0.85f, afterJump.anchoredProgress, 0.001f)
        val currentPage = afterJump.paginatedDocument!!.pages[afterJump.currentReaderPage]
        val expectedOffset = (0.85f * afterJump.parsedDocument!!.totalChars).toInt()
        assertTrue(
            "Expected landed page [$currentPage.startCharOffset..$currentPage.endCharOffset] near $expectedOffset",
            expectedOffset in currentPage.startCharOffset..currentPage.endCharOffset,
        )
    }
}
