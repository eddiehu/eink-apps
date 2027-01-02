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
import com.epod.reader.data.prefs.AppPreferences
import com.epod.reader.data.db.BookLibraryItem
import com.epod.reader.data.db.BookShelfFilter
import com.epod.reader.data.db.BookSortOption
import com.epod.reader.data.db.BookStatus
import com.epod.reader.data.db.BookViewMode
import com.epod.reader.data.prefs.CompletedBookSession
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
import com.epod.reader.engine.model.PaginatedDocument
import com.epod.reader.engine.model.PublisherStyleOptions
import com.epod.reader.engine.model.ReaderFontFamily
import com.epod.reader.engine.model.ReaderFooterMetricMode
import com.epod.reader.engine.model.ReaderFormatting
import com.epod.reader.engine.model.TocEntry
import com.epod.reader.ui.screens.READER_SETTINGS_ESTIMATED_CONTENT_HEIGHT_DP
import com.epod.reader.ui.screens.READER_SETTINGS_GAP_COUNT
import com.epod.reader.ui.screens.TabConnectOption
import com.epod.reader.ui.screens.VisiblePageItemBounds
import com.epod.reader.ui.screens.buildTabConnectOptions
import com.epod.reader.ui.screens.computeArticleItemsPerPage
import com.epod.reader.ui.screens.computeArticleRowLayout
import com.epod.reader.ui.screens.computeReaderSettingsEstimatedContentHeightDp
import com.epod.reader.ui.screens.computeReaderSettingsGapCount
import com.epod.reader.ui.screens.READER_TOP_BAR_BUTTON_SIZE_DP
import com.epod.reader.ui.screens.computeVisibleReaderPageIndex
import com.epod.reader.ui.screens.countReaderTopBarActions
import com.epod.reader.ui.screens.extractBatteryPercent
import com.epod.reader.ui.screens.resolveActiveTocIndex
import com.epod.reader.ui.screens.resolveFinalPageActionBarHeightDp
import com.epod.reader.ui.screens.resolveFinalPageFooterReserveDp
import com.epod.reader.ui.screens.resolveReaderTopBarActionSpacingDp
import com.epod.reader.ui.screens.resolveShareableArticleUrl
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
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Runnable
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
import com.epod.reader.ui.reader.ReaderSessionController
import com.epod.reader.ui.state.AppRoute
import com.epod.reader.ui.state.ConfirmAction
import com.epod.reader.ui.state.HomeTab



@OptIn(ExperimentalCoroutinesApi::class)
class ReaderViewModelSessionAndProgressTest : ReaderViewModelTestBase() {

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
