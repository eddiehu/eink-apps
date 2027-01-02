package com.epod.reader.ui

import com.epod.reader.backends.common.SharedJson
import com.epod.reader.backends.model.NormalizedArticleLocation
import com.epod.reader.backends.model.TabSlot
import com.epod.reader.data.prefs.CompletedBookSession
import com.epod.reader.data.db.DocumentKinds
import com.epod.reader.data.db.DocumentLocations
import com.epod.reader.data.prefs.HomeTabKey
import com.epod.reader.data.db.MutationTypes
import com.epod.reader.data.db.ReaderDocumentEntity
import com.epod.reader.data.prefs.ReadingPaceTracker
import com.epod.reader.data.prefs.ReadingSessionTracker
import com.epod.reader.data.prefs.SessionCheckpointStore
import com.epod.reader.ui.screens.resolveActiveTocIndex
import com.epod.reader.testutil.DEFAULT_TEST_NOW_MS
import com.epod.reader.testutil.FakeBooksBackend
import com.epod.reader.testutil.FakeLaterBackend
import com.epod.reader.testutil.InMemoryAccountStore
import com.epod.reader.testutil.InMemoryAppPreferences
import com.epod.reader.testutil.ReaderTestFixtures
import com.epod.reader.testutil.testNormalizedDocument
import java.io.File
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import com.epod.reader.ui.state.AppRoute
import com.epod.reader.ui.state.HomeTab

@OptIn(ExperimentalCoroutinesApi::class)
class ReaderViewModelReadingPaceAndSleepTest : ReaderViewModelTestBase() {

    @Test
    fun tocJumpAndScreenLockLifecycle_jumpsToExactChapterHighlightsActiveTocAndPreservesLockedSession() = runTest(testDispatcher) {
        val epubFile = File(tempDir, "multi_ch.epub")
        val chBody = (1..140).joinToString(" ") { "ParagraphWord$it" }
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
        harness.viewModel.readerActions.paginateReaderViewport(480, 640, 1.5f, 1.5f, 84)
        advanceUntilIdle()

        // Immersive reader stays invariant across overlay toggles (#14), while status bar reveals with overlay
        assertTrue(harness.viewModel.uiState.value.isImmersiveReader)
        assertFalse(harness.viewModel.uiState.value.isStatusBarVisible)
        harness.viewModel.readerActions.toggleReaderOverlay()
        assertTrue(harness.viewModel.uiState.value.isImmersiveReader)
        assertTrue(harness.viewModel.uiState.value.isStatusBarVisible)
        harness.viewModel.readerActions.toggleReaderOverlay()
        assertTrue(harness.viewModel.uiState.value.isImmersiveReader)
        assertFalse(harness.viewModel.uiState.value.isStatusBarVisible)

        val parsed = harness.viewModel.uiState.value.parsedDocument!!
        assertEquals(3, parsed.toc.size)

        // Jump to Chapter 2 and Chapter 3 (#1): must land on page > 0 and resolve exact active TOC index!
        harness.viewModel.readerActions.openToc()
        assertEquals(AppRoute.Toc("book_multi"), harness.viewModel.uiState.value.route)
        assertTrue(harness.viewModel.uiState.value.isStatusBarVisible)
        harness.viewModel.readerActions.jumpToTocEntry(parsed.toc[1])
        assertFalse(harness.viewModel.uiState.value.isStatusBarVisible)
        val ch2PageIdx = harness.viewModel.uiState.value.currentReaderPage
        assertTrue("Expected Chapter 2 to land past page 0, got $ch2PageIdx", ch2PageIdx > 0)
        val ch2PageObj = harness.viewModel.uiState.value.paginatedDocument!!.pages[ch2PageIdx]
        val ch2Probe = (ch2PageObj.endCharOffset - 1).coerceAtLeast(ch2PageObj.startCharOffset)
        assertEquals(1, resolveActiveTocIndex(parsed.toc, parsed, ch2Probe))

        harness.viewModel.readerActions.openToc()
        harness.viewModel.readerActions.jumpToTocEntry(parsed.toc[2])
        val ch3PageIdx = harness.viewModel.uiState.value.currentReaderPage
        assertTrue("Expected Chapter 3 to land past Chapter 2, got $ch3PageIdx vs $ch2PageIdx", ch3PageIdx > ch2PageIdx)
        val ch3PageObj = harness.viewModel.uiState.value.paginatedDocument!!.pages[ch3PageIdx]
        val ch3Probe = (ch3PageObj.endCharOffset - 1).coerceAtLeast(ch3PageObj.startCharOffset)
        assertEquals(2, resolveActiveTocIndex(parsed.toc, parsed, ch3Probe))

        // Rapid page turns debounce DB writes by 400ms (#17)
        val dbProgressBeforeTurn = harness.documentDao.getById("book_multi")!!.readingProgress
        clockMs += 60_000L
        harness.viewModel.readerActions.nextReaderPage()
        advanceTimeBy(200L)
        assertEquals(dbProgressBeforeTurn, harness.documentDao.getById("book_multi")!!.readingProgress, 0.0001f)
        advanceTimeBy(250L)
        advanceUntilIdle()
        assertTrue(harness.documentDao.getById("book_multi")!!.readingProgress > dbProgressBeforeTurn)

        // Screen-lock ON_STOP after 35s + 2m lock + unlock + TOC + 35s read with 2nd forward turn -> single 130s session (60s + 35s banked + 35s)!
        clockMs += 35_000L
        harness.viewModel.onScreenInteractiveChanged(false)
        harness.viewModel.onBackgroundStop()
        advanceUntilIdle()
        assertTrue(
            "Paused read must not be prematurely discarded on screen lock",
            harness.outboxDao.getAllOrdered().none { it.mutationType == MutationTypes.CREATE_BOOK_SESSION },
        )

        // Locked for 2 minutes (<10m split threshold), then unlocked
        clockMs += 120_000L
        harness.viewModel.onScreenInteractiveChanged(true)
        harness.viewModel.onForegroundStart()
        advanceUntilIdle()

        // Open TOC, lock/unlock briefly on Toc route, return to Reader, read 35s with second forward turn, close
        harness.viewModel.readerActions.openToc()
        harness.viewModel.onScreenInteractiveChanged(false)
        harness.viewModel.onBackgroundStop()
        advanceUntilIdle()
        clockMs += 10_000L
        harness.viewModel.onScreenInteractiveChanged(true)
        harness.viewModel.onForegroundStart()
        harness.viewModel.navigateBack()
        assertEquals(AppRoute.Reader("book_multi"), harness.viewModel.uiState.value.route)

        clockMs += 35_000L
        harness.viewModel.readerActions.nextReaderPage()
        advanceUntilIdle()
        harness.viewModel.readerActions.closeReaderToHome()
        advanceUntilIdle()

        val sessions = harness.outboxDao.getAllOrdered().filter { it.mutationType == MutationTypes.CREATE_BOOK_SESSION }
        assertEquals("Expected single continuous 130s session across screen lock", 1, sessions.size)
        assertTrue(sessions[0].payloadJson.contains("\"durationSeconds\":130"))
    }


    @Test
    fun tocJump_splitsAndReanchorsReadingSessionWithoutLoggingJumpDelta() = runTest(testDispatcher) {
        val epubFile = File(tempDir, "toc_jump_split.epub")
        val chBody = (1..160).joinToString(" ") { "ChapterToken$it" }
        ReaderTestFixtures.writeMinimalEpub(
            dest = epubFile,
            title = "Jump Split Book",
            chapters = listOf(
                "Chapter 1" to "<html><body><h1>Chapter 1</h1><p>$chBody</p></body></html>",
                "Chapter 2" to "<html><body><h1>Chapter 2</h1><p>$chBody</p></body></html>",
                "Chapter 3" to "<html><body><h1>Chapter 3</h1><p>$chBody</p></body></html>",
            ),
            includeNav = true,
        )
        var clockMs = 1_755_000_000_000L
        val sessionTracker = ReadingSessionTracker(nowMs = { clockMs })
        val book = ReaderDocumentEntity(
            id = "book_jump_split",
            kind = DocumentKinds.BOOK,
            location = DocumentLocations.LATER,
            remoteBookId = "rw_jump_split",
            title = "Jump Split Book",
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
        val parsed = harness.viewModel.uiState.value.parsedDocument!!
        assertEquals(3, parsed.toc.size)

        // Read in Chapter 1 for 140s with 2 forward turns
        clockMs += 70_000L
        harness.viewModel.readerActions.nextReaderPage()
        advanceUntilIdle()
        clockMs += 70_000L
        harness.viewModel.readerActions.nextReaderPage()
        advanceUntilIdle()
        val ch1EndProgress = harness.viewModel.uiState.value.anchoredProgress
        assertTrue(ch1EndProgress > 0f && ch1EndProgress < 0.4f)

        // Jump via TOC to Chapter 3 -> must split & emit Chapter 1 session (0 -> ch1EndProgress) and re-anchor at Chapter 3
        clockMs += 10_000L
        harness.viewModel.readerActions.openToc()
        harness.viewModel.readerActions.jumpToTocEntry(parsed.toc[2])
        advanceUntilIdle()
        val ch3StartProgress = harness.viewModel.uiState.value.anchoredProgress
        assertTrue("Expected Chapter 3 progress > 0.5, got $ch3StartProgress", ch3StartProgress > 0.5f)

        val afterJumpMutations = harness.outboxDao.getAllOrdered().filter { it.mutationType == MutationTypes.CREATE_BOOK_SESSION }
        assertEquals(1, afterJumpMutations.size)
        val ch1Session = com.epod.reader.backends.common.SharedJson.json.decodeFromString(
            CompletedBookSession.serializer(),
            afterJumpMutations[0].payloadJson,
        )
        assertEquals(140, ch1Session.durationSeconds)
        assertEquals(0f, ch1Session.startProgress, 0.0001f)
        assertEquals(ch1EndProgress, ch1Session.endProgress, 0.0001f)

        // Read in Chapter 3 for 130s with 2 forward turns -> second session starts at ch3StartProgress
        clockMs += 65_000L
        harness.viewModel.readerActions.nextReaderPage()
        advanceUntilIdle()
        clockMs += 65_000L
        harness.viewModel.readerActions.nextReaderPage()
        advanceUntilIdle()
        val ch3EndProgress = harness.viewModel.uiState.value.anchoredProgress
        assertTrue(ch3EndProgress > ch3StartProgress)

        harness.viewModel.readerActions.closeReaderToHome()
        advanceUntilIdle()
        val allSessionMutations = harness.outboxDao.getAllOrdered().filter { it.mutationType == MutationTypes.CREATE_BOOK_SESSION }
        assertEquals(2, allSessionMutations.size)
        val ch3Session = com.epod.reader.backends.common.SharedJson.json.decodeFromString(
            CompletedBookSession.serializer(),
            allSessionMutations[1].payloadJson,
        )
        assertEquals(130, ch3Session.durationSeconds)
        assertEquals(ch3StartProgress, ch3Session.startProgress, 0.0001f)
        assertEquals(ch3EndProgress, ch3Session.endProgress, 0.0001f)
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
        harness.viewModel.readerActions.paginateReaderViewport(420, 620, 1.5f, 1.5f, 64)
        advanceUntilIdle()

        val dbArticle = harness.documentDao.getById("art_pace")!!
        val artPaginated = harness.viewModel.uiState.value.paginatedDocument!!
        assertTrue(artPaginated.pageCount >= 2)
        assertEquals(artPaginated.totalChars, dbArticle.charCount)

        // Read page 0 slowly (45s) then turn to page 1 -> LATER (and FEED consumer) CPM decreases below 1280; BOOKS unchanged
        clockMs += 45_000L
        harness.viewModel.readerActions.nextReaderPage()
        advanceUntilIdle()
        val cpmAfterArticle = harness.viewModel.uiState.value.readingCharsPerMinute
        assertTrue("Expected slower CPM (< 1280) after 45s page read, got $cpmAfterArticle", cpmAfterArticle < ReadingPaceTracker.DEFAULT_CHARS_PER_MINUTE)
        assertEquals(cpmAfterArticle, harness.preferences.readingCharsPerMinute(HomeTabKey.LATER), 0.01f)
        assertEquals(cpmAfterArticle, harness.preferences.readingCharsPerMinute(HomeTabKey.FEED), 0.01f)
        assertEquals(ReadingPaceTracker.DEFAULT_CHARS_PER_MINUTE, harness.preferences.readingCharsPerMinute(HomeTabKey.BOOKS), 0.01f)

        harness.viewModel.readerActions.closeReaderToHome()
        advanceUntilIdle()

        // 2. Open and paginate book -> charCount populated in DB, active CPM comes from BOOKS bucket
        harness.viewModel.openDocument(book)
        advanceUntilIdle()
        harness.viewModel.readerActions.paginateReaderViewport(420, 620, 1.5f, 1.5f, 64)
        advanceUntilIdle()
        assertEquals(ReadingPaceTracker.DEFAULT_CHARS_PER_MINUTE, harness.viewModel.uiState.value.readingCharsPerMinute, 0.01f)

        val bookPaginated = harness.viewModel.uiState.value.paginatedDocument!!
        val bookParsed = harness.viewModel.uiState.value.parsedDocument!!
        assertTrue(bookPaginated.pageCount >= 3)
        assertEquals(bookPaginated.totalChars, harness.documentDao.getById("book_pace")!!.charCount)

        // Open TOC after 20s and jump to Chapter 2 -> TOC jump must NOT update BOOKS CPM even if it lands on next page!
        clockMs += 20_000L
        harness.viewModel.readerActions.openToc()
        harness.viewModel.readerActions.jumpToTocEntry(bookParsed.toc[1])
        advanceUntilIdle()
        assertEquals(ReadingPaceTracker.DEFAULT_CHARS_PER_MINUTE, harness.viewModel.uiState.value.readingCharsPerMinute, 0.01f)

        // Sequential forward turn from Chapter 2 start after fast 12s read -> BOOKS CPM increases, LATER unchanged
        val ch2Start = harness.viewModel.uiState.value.currentReaderPage
        if (ch2Start < bookPaginated.pageCount - 1) {
            clockMs += 12_000L
            harness.viewModel.readerActions.nextReaderPage()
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
        harness.viewModel.accountActions.signOutAccount(InMemoryAccountStore.LEGACY_ACCOUNT_ID)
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
        harness.viewModel.readerActions.paginateReaderViewport(420, 620, 1.5f, 1.5f, 64)
        advanceUntilIdle()
        assertTrue((harness.viewModel.uiState.value.paginatedDocument?.pageCount ?: 0) >= 3)
        clockMs += 10_000L
        harness.viewModel.readerActions.nextReaderPage()
        advanceUntilIdle()
        assertEquals(ReadingPaceTracker.DEFAULT_CHARS_PER_MINUTE, prefs.readingCharsPerMinute(HomeTabKey.FEED), 0.01f)
        assertEquals(ReadingPaceTracker.DEFAULT_CHARS_PER_MINUTE, prefs.readingCharsPerMinute(HomeTabKey.LATER), 0.01f)
        assertEquals(ReadingPaceTracker.DEFAULT_CHARS_PER_MINUTE, prefs.readingCharsPerMinute(HomeTabKey.BOOKS), 0.01f)

        harness.viewModel.appearanceActions.setNonEInkMode(true)
        advanceUntilIdle()
        clockMs += 15_000L
        harness.viewModel.readerActions.onScrollReaderPageVisible(2)
        advanceUntilIdle()
        assertEquals(ReadingPaceTracker.DEFAULT_CHARS_PER_MINUTE, prefs.readingCharsPerMinute(HomeTabKey.FEED), 0.01f)
        assertEquals(ReadingPaceTracker.DEFAULT_CHARS_PER_MINUTE, prefs.readingCharsPerMinute(HomeTabKey.LATER), 0.01f)
        assertEquals(ReadingPaceTracker.DEFAULT_CHARS_PER_MINUTE, prefs.readingCharsPerMinute(HomeTabKey.BOOKS), 0.01f)
        harness.viewModel.appearanceActions.setNonEInkMode(false)
        advanceUntilIdle()

        // 2. Reading Later article updates LATER and propagates to FEED; BOOKS remains unchanged
        harness.viewModel.openDocument(laterDoc)
        advanceUntilIdle()
        assertEquals(ReadingPaceTracker.DEFAULT_CHARS_PER_MINUTE, harness.viewModel.uiState.value.readingCharsPerMinute, 0.01f)
        harness.viewModel.readerActions.paginateReaderViewport(420, 620, 1.5f, 1.5f, 64)
        advanceUntilIdle()
        clockMs += 50_000L
        harness.viewModel.readerActions.nextReaderPage()
        advanceUntilIdle()
        val laterCpm = prefs.readingCharsPerMinute(HomeTabKey.LATER)
        assertTrue("Expected LATER CPM < default after slow read", laterCpm < ReadingPaceTracker.DEFAULT_CHARS_PER_MINUTE)
        assertEquals(laterCpm, prefs.readingCharsPerMinute(HomeTabKey.FEED), 0.01f)
        assertEquals(ReadingPaceTracker.DEFAULT_CHARS_PER_MINUTE, prefs.readingCharsPerMinute(HomeTabKey.BOOKS), 0.01f)

        // 3. Reading Feed article again after LATER has a learned pace leaves LATER, FEED, and BOOKS unchanged
        harness.viewModel.openDocument(feedDoc)
        advanceUntilIdle()
        assertEquals(laterCpm, harness.viewModel.uiState.value.readingCharsPerMinute, 0.01f)
        harness.viewModel.readerActions.paginateReaderViewport(420, 620, 1.5f, 1.5f, 64)
        advanceUntilIdle()
        clockMs += 10_000L
        harness.viewModel.readerActions.nextReaderPage()
        advanceUntilIdle()
        assertEquals(laterCpm, prefs.readingCharsPerMinute(HomeTabKey.LATER), 0.01f)
        assertEquals(laterCpm, prefs.readingCharsPerMinute(HomeTabKey.FEED), 0.01f)
        assertEquals(ReadingPaceTracker.DEFAULT_CHARS_PER_MINUTE, prefs.readingCharsPerMinute(HomeTabKey.BOOKS), 0.01f)

        // 4. Reading Book updates ONLY BOOKS CPM
        harness.viewModel.openDocument(bookDoc)
        advanceUntilIdle()
        assertEquals(ReadingPaceTracker.DEFAULT_CHARS_PER_MINUTE, harness.viewModel.uiState.value.readingCharsPerMinute, 0.01f)
        harness.viewModel.readerActions.paginateReaderViewport(420, 620, 1.5f, 1.5f, 64)
        advanceUntilIdle()
        clockMs += 8_000L
        harness.viewModel.readerActions.nextReaderPage()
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
        val feedMeta = (harness.viewModel.uiState.value.parsedDocument!!.blocks[1] as com.epod.reader.engine.model.DocBlock.ArticleMeta).text.plainText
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
        val laterMeta = (harness.viewModel.uiState.value.parsedDocument!!.blocks[1] as com.epod.reader.engine.model.DocBlock.ArticleMeta).text.plainText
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
        val archiveMeta = (harness.viewModel.uiState.value.parsedDocument!!.blocks[1] as com.epod.reader.engine.model.DocBlock.ArticleMeta).text.plainText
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
        harness.viewModel.readerActions.closeReaderToHome()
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
        harness.viewModel.readerActions.paginateReaderViewport(420, 620, 1.5f, 1.5f, 64)
        advanceUntilIdle()
        assertEquals(0, harness.viewModel.uiState.value.currentReaderPage)

        clockMs += 45_000L
        harness.viewModel.readerActions.saveActiveFeedArticleToLater()
        advanceUntilIdle()
        assertEquals(DocumentLocations.LATER, harness.viewModel.uiState.value.activeDoc?.location)

        harness.viewModel.readerActions.nextReaderPage()
        advanceUntilIdle()
        assertEquals(1, harness.viewModel.uiState.value.currentReaderPage)
        assertEquals(640f, prefs.readingCharsPerMinute(HomeTabKey.LATER), 0.01f)
        assertEquals(640f, prefs.readingCharsPerMinute(HomeTabKey.FEED), 0.01f)

        clockMs += 20_000L
        harness.viewModel.readerActions.nextReaderPage()
        advanceUntilIdle()
        assertEquals(2, harness.viewModel.uiState.value.currentReaderPage)
        val updatedLaterCpm = prefs.readingCharsPerMinute(HomeTabKey.LATER)
        assertTrue("Expected Later page turn after save-to-Later to update LATER CPM from 640f, got $updatedLaterCpm", updatedLaterCpm > 640f)
        assertEquals(updatedLaterCpm, prefs.readingCharsPerMinute(HomeTabKey.FEED), 0.01f)
        assertEquals(1_600f, prefs.readingCharsPerMinute(HomeTabKey.BOOKS), 0.01f)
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
        harness.viewModel.readerActions.paginateReaderViewport(480, 680, 1.5f, 1.5f, 84)
        advanceUntilIdle()
        assertTrue((harness.viewModel.uiState.value.paginatedDocument?.pageCount ?: 0) >= 3)

        repeat(2) {
            advanceTimeBy(120_000L) // +2m (capped to 90s per page turn)
            harness.viewModel.readerActions.nextReaderPage()
        }
        advanceTimeBy(120_000L) // +2m trailing time without turn (not credited)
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
        assertEquals(180, booksBackend.recordedSessions[0].durationSeconds)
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

        // Process 1: user reads 5 pages at 2m/page (capped to 90s/page = 450s), locks screen, then OS kills process before 10m timer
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
        assertEquals(450, booksBackend.recordedSessions[0].durationSeconds)
        assertEquals(0.25f, booksBackend.recordedSessions[0].startProgress, 0.0001f)
        assertEquals(0.35f, booksBackend.recordedSessions[0].endProgress, 0.0001f)
        assertTrue(booksBackend.recordedSessions[0].postToFeed)
        assertNull(prefs.persistedBookSessionJson)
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
        harness.viewModel.readerActions.paginateReaderViewport(1680, 1340, 2f, 2f, 84)
        advanceUntilIdle()

        val stateBefore = harness.viewModel.uiState.value
        assertTrue(stateBefore.isEffectiveDualPane)
        assertTrue((stateBefore.paginatedDocument?.pageCount ?: 0) >= 4)

        // Dwell 35 seconds on spread 0..1 then flip to spread 2..3
        now += 35_000L
        harness.viewModel.readerActions.nextReaderPage()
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

        // Active reading for 2 minutes with 1st forward page turn
        now += 60_000L
        tracker.onPageTurn(0.22f, pageDelta = 1)
        now += 60_000L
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

        // Read another 60s, turn 2nd page forward (60s banked + 60s = 120s capped to 90s), and close session
        now += 60_000L
        tracker.onPageTurn(0.25f, pageDelta = 1)
        val completed = tracker.closeSession(0.3f)
        assertNotNull(completed)
        assertEquals(150, completed!!.durationSeconds)
    }


    @Test
    fun readerOverlaysAndTrailingIdle_pauseSessionTimerAndExcludeUnverifiedTailTime() = runTest(testDispatcher) {
        val epubFile = File(tempDir, "overlay_pause_book.epub")
        val longBody = (1..260).joinToString(" ") { "OverlayWord$it" }
        ReaderTestFixtures.writeMinimalEpub(
            dest = epubFile,
            title = "Overlay Pause Book",
            chapters = listOf("Chapter 1" to "<html><body><h1>Chapter 1</h1><p>$longBody</p></body></html>"),
            includeNav = false,
        )
        var clockMs = 1_765_000_000_000L
        val sessionTracker = ReadingSessionTracker(nowMs = { clockMs })
        val book = ReaderDocumentEntity(
            id = "book_overlay_pause",
            kind = DocumentKinds.BOOK,
            location = DocumentLocations.LATER,
            remoteBookId = "rw_overlay_pause",
            title = "Overlay Pause Book",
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
        assertTrue((harness.viewModel.uiState.value.paginatedDocument?.pageCount ?: 0) >= 3)

        // Page 1: read 65s and turn page
        clockMs += 65_000L
        harness.viewModel.readerActions.nextReaderPage()
        advanceUntilIdle()

        // Page 2: read 30s, open Reader overlay for 120s (paused!), close overlay, read 30s, turn page
        clockMs += 30_000L
        harness.viewModel.readerActions.toggleReaderOverlay()
        assertTrue(harness.viewModel.uiState.value.showOverlay)
        clockMs += 120_000L
        harness.viewModel.readerActions.hideReaderOverlay()
        assertFalse(harness.viewModel.uiState.value.showOverlay)
        clockMs += 30_000L
        harness.viewModel.readerActions.nextReaderPage()
        advanceUntilIdle()

        // Page 3: sit idle for 90s without turning and close back to Home -> tail 90s is excluded
        clockMs += 90_000L
        harness.viewModel.readerActions.closeReaderToHome()
        advanceUntilIdle()

        val sessions = harness.outboxDao.getAllOrdered().filter {
            it.docId == "book_overlay_pause" && it.mutationType == MutationTypes.CREATE_BOOK_SESSION
        }
        assertEquals(1, sessions.size)
        val recorded = com.epod.reader.backends.common.SharedJson.json.decodeFromString(
            CompletedBookSession.serializer(),
            sessions.single().payloadJson,
        )
        assertEquals(125, recorded.durationSeconds)
    }

}
