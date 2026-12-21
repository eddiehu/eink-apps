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
import com.epod.reader.data.CompletedBookSession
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
import com.epod.reader.engine.PaginatedDocument
import com.epod.reader.engine.PublisherStyleOptions
import com.epod.reader.engine.ReaderFontFamily
import com.epod.reader.engine.ReaderFooterMetricMode
import com.epod.reader.engine.ReaderFormatting
import com.epod.reader.engine.TocEntry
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


@OptIn(ExperimentalCoroutinesApi::class)
class ReaderViewModelDocumentAndSessionTest : ReaderViewModelTestBase() {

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
        clockMs += 60_000L
        harness.viewModel.nextReaderPage()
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
        harness.viewModel.openToc()
        harness.viewModel.onScreenInteractiveChanged(false)
        harness.viewModel.onBackgroundStop()
        advanceUntilIdle()
        clockMs += 10_000L
        harness.viewModel.onScreenInteractiveChanged(true)
        harness.viewModel.onForegroundStart()
        harness.viewModel.navigateBack()
        assertEquals(AppRoute.Reader("book_multi"), harness.viewModel.uiState.value.route)

        clockMs += 35_000L
        harness.viewModel.nextReaderPage()
        advanceUntilIdle()
        harness.viewModel.closeReaderToHome()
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
        harness.viewModel.paginateReaderViewport(480, 640, 1.5f, 1.5f, 84)
        advanceUntilIdle()
        val parsed = harness.viewModel.uiState.value.parsedDocument!!
        assertEquals(3, parsed.toc.size)

        // Read in Chapter 1 for 140s with 2 forward turns
        clockMs += 70_000L
        harness.viewModel.nextReaderPage()
        advanceUntilIdle()
        clockMs += 70_000L
        harness.viewModel.nextReaderPage()
        advanceUntilIdle()
        val ch1EndProgress = harness.viewModel.uiState.value.anchoredProgress
        assertTrue(ch1EndProgress > 0f && ch1EndProgress < 0.4f)

        // Jump via TOC to Chapter 3 -> must split & emit Chapter 1 session (0 -> ch1EndProgress) and re-anchor at Chapter 3
        clockMs += 10_000L
        harness.viewModel.openToc()
        harness.viewModel.jumpToTocEntry(parsed.toc[2])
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
        harness.viewModel.nextReaderPage()
        advanceUntilIdle()
        clockMs += 65_000L
        harness.viewModel.nextReaderPage()
        advanceUntilIdle()
        val ch3EndProgress = harness.viewModel.uiState.value.anchoredProgress
        assertTrue(ch3EndProgress > ch3StartProgress)

        harness.viewModel.closeReaderToHome()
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
            advanceTimeBy(120_000L) // +2m (capped to 90s per page turn)
            harness.viewModel.nextReaderPage()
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

        // Open Book -> false, Toc is scrollable sheet (not paginated) in Non-E-Ink mode, Book toggle persists independently
        harness.viewModel.openDocument(bookDoc)
        advanceUntilIdle()
        assertFalse(harness.viewModel.uiState.value.readerPaginationEnabled)
        harness.viewModel.openToc()
        assertFalse(harness.viewModel.uiState.value.isPaginatedScreen)
        assertTrue(harness.viewModel.uiState.value.isImmersiveReader)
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
    fun dualPaneSpreadNavigation_anchorsProgressToSpreadStartAndOneOnFinalSpread() = runTest(testDispatcher) {
        val htmlFile = File(tempDir, "dual_progress_sync.html").apply {
            val paras = (1..60).joinToString("") { idx ->
                "<p>Paragraph $idx alpha beta gamma delta epsilon zeta eta theta iota kappa lambda mu nu xi omicron.</p>"
            }
            writeText("<html><body>$paras</body></html>")
        }
        val doc = ReaderDocumentEntity(
            id = "dual_prog_doc",
            kind = DocumentKinds.ARTICLE,
            location = DocumentLocations.LATER,
            title = "Dual Progress",
            isDownloaded = true,
            localContentPath = htmlFile.absolutePath,
            readingProgress = 0f,
        )
        val harness = createHarness(initialDocs = listOf(doc))
        advanceUntilIdle()

        harness.viewModel.openDocument(doc)
        advanceUntilIdle()
        harness.viewModel.paginateReaderViewport(1680, 1340, 2f, 2f, 84)
        advanceUntilIdle()

        val initial = harness.viewModel.uiState.value
        assertTrue(initial.isEffectiveDualPane)
        val dualPaginated = initial.paginatedDocument!!
        assertTrue("Expected >= 5 pages for multiple spreads, got ${dualPaginated.pageCount}", dualPaginated.pageCount >= 5)
        assertEquals(0, initial.currentReaderPage)
        assertEquals(0f, initial.anchoredProgress, 0.0001f)

        // Advance to spread 2..3 -> anchoredProgress uses spread start (page 2), not end of page 3
        harness.viewModel.nextReaderPage()
        advanceUntilIdle()
        val spread2State = harness.viewModel.uiState.value
        assertEquals(2, spread2State.currentReaderPage)
        assertEquals(
            dualPaginated.progressForPage(2, dualPane = true),
            spread2State.anchoredProgress,
            0.0001f,
        )
        assertEquals(
            dualPaginated.pages[2].startCharOffset.toFloat() / dualPaginated.totalChars.toFloat(),
            spread2State.anchoredProgress,
            0.0001f,
        )

        // Jump to final spread -> anchoredProgress is 1f
        val lastSpreadStart = (dualPaginated.pageCount - 1).let { it - (it % 2) }
        harness.viewModel.goToReaderPage(lastSpreadStart)
        advanceUntilIdle()
        assertEquals(lastSpreadStart, harness.viewModel.uiState.value.currentReaderPage)
        assertEquals(1f, harness.viewModel.uiState.value.anchoredProgress, 0.0001f)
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
        harness.viewModel.paginateReaderViewport(480, 640, 1.5f, 1.5f, 84)
        advanceUntilIdle()
        assertTrue((harness.viewModel.uiState.value.paginatedDocument?.pageCount ?: 0) >= 3)

        // Page 1: read 65s and turn page
        clockMs += 65_000L
        harness.viewModel.nextReaderPage()
        advanceUntilIdle()

        // Page 2: read 30s, open Reader overlay for 120s (paused!), close overlay, read 30s, turn page
        clockMs += 30_000L
        harness.viewModel.toggleReaderOverlay()
        assertTrue(harness.viewModel.uiState.value.showOverlay)
        clockMs += 120_000L
        harness.viewModel.hideReaderOverlay()
        assertFalse(harness.viewModel.uiState.value.showOverlay)
        clockMs += 30_000L
        harness.viewModel.nextReaderPage()
        advanceUntilIdle()

        // Page 3: sit idle for 90s without turning and close back to Home -> tail 90s is excluded
        clockMs += 90_000L
        harness.viewModel.closeReaderToHome()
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

        // Closing Reader applies the deferred shelf snapshot and pins active Later item at index 0
        harness.viewModel.closeReaderToHome()
        advanceUntilIdle()
        val afterCloseState = harness.viewModel.uiState.value
        assertEquals(listOf("later_1", "later_0"), afterCloseState.laterArticles.map { it.id })
        assertTrue(afterCloseState.laterArticles[0].readingProgress > 0f)
        assertEquals("later_1", afterCloseState.continueReadingLaterArticle?.id)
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
    fun readerTopOverlayBar_actionsAndBackButtonFitInside320dpAndUnconfiguredTabVolumeKeysAreNoOps() = runTest(testDispatcher) {
        val feedWithShareCount = countReaderTopBarActions(
            hasToc = false,
            isFeedDoc = true,
            isBook = false,
            showShare = true,
        )
        assertEquals(5, feedWithShareCount)
        val feedSpacingDp = resolveReaderTopBarActionSpacingDp(feedWithShareCount)
        assertEquals(4, feedSpacingDp)
        val minimumSpacerDp = 6
        val barWidthDp = READER_TOP_BAR_BUTTON_SIZE_DP + minimumSpacerDp +
            feedWithShareCount * READER_TOP_BAR_BUTTON_SIZE_DP +
            (feedWithShareCount - 1) * feedSpacingDp + 20
        assertEquals(258, barWidthDp)
        assertTrue("Expected unified 5-action + Back top bar <= 320dp, was $barWidthDp", barWidthDp <= 320)

        val feedWithoutShareCount = countReaderTopBarActions(
            hasToc = false,
            isFeedDoc = true,
            isBook = false,
            showShare = false,
        )
        assertEquals(4, feedWithoutShareCount)
        assertEquals(8, resolveReaderTopBarActionSpacingDp(feedWithoutShareCount))

        val defaultArticleWithShareCount = countReaderTopBarActions(
            hasToc = false,
            isFeedDoc = false,
            isBook = false,
            showShare = true,
        )
        assertEquals(4, defaultArticleWithShareCount)
        assertEquals(8, resolveReaderTopBarActionSpacingDp(defaultArticleWithShareCount))

        val defaultArticleWithoutShareCount = countReaderTopBarActions(
            hasToc = false,
            isFeedDoc = false,
            isBook = false,
            showShare = false,
        )
        assertEquals(3, defaultArticleWithoutShareCount)
        assertEquals(8, resolveReaderTopBarActionSpacingDp(defaultArticleWithoutShareCount))

        val bookActionCount = countReaderTopBarActions(
            hasToc = true,
            isFeedDoc = false,
            isBook = true,
            showShare = true,
        )
        assertEquals(5, bookActionCount)
        assertEquals(4, resolveReaderTopBarActionSpacingDp(bookActionCount))

        val bookNoTocCount = countReaderTopBarActions(
            hasToc = false,
            isFeedDoc = false,
            isBook = true,
            showShare = false,
        )
        assertEquals(4, bookNoTocCount)
        assertEquals(8, resolveReaderTopBarActionSpacingDp(bookNoTocCount))

        assertEquals(56, resolveFinalPageFooterReserveDp(showFetchFullArticle = true))
        assertEquals(56, resolveFinalPageFooterReserveDp(showFetchFullArticle = false))
        assertEquals(52, resolveFinalPageActionBarHeightDp(showFetchFullArticle = true))
        assertEquals(52, resolveFinalPageActionBarHeightDp(showFetchFullArticle = false))

        val feedArticle = ReaderDocumentEntity(
            id = "art_feed_share",
            kind = DocumentKinds.ARTICLE,
            location = DocumentLocations.FEED,
            title = "Feed Article",
            sourceUrl = "https://example.com/feed-post",
        )
        val laterArticle = feedArticle.copy(
            id = "art_later_share",
            location = DocumentLocations.LATER,
            sourceUrl = "https://example.com/later-post",
        )
        val archivedArticle = feedArticle.copy(
            id = "art_arch_share",
            location = DocumentLocations.ARCHIVE,
            sourceUrl = "https://example.com/archived-post",
        )
        val bookDoc = ReaderDocumentEntity(
            id = "book_share",
            kind = DocumentKinds.BOOK,
            location = DocumentLocations.LATER,
            title = "Book",
            sourceUrl = "https://example.com/book.epub",
        )
        assertEquals(
            "https://example.com/feed-post",
            resolveShareableArticleUrl(feedArticle),
        )
        assertEquals(
            "https://example.com/later-post",
            resolveShareableArticleUrl(laterArticle),
        )
        assertEquals(
            "https://example.com/archived-post",
            resolveShareableArticleUrl(archivedArticle),
        )
        assertNull(resolveShareableArticleUrl(bookDoc))
        assertNull(resolveShareableArticleUrl(doc = null))
        assertNull(resolveShareableArticleUrl(laterArticle.copy(sourceUrl = "   ")))
        assertNull(
            resolveShareableArticleUrl(
                laterArticle.copy(sourceUrl = "javascript:alert(1)"),
            ),
        )
        assertNull(
            resolveShareableArticleUrl(
                laterArticle.copy(sourceUrl = "file:///etc/passwd"),
            ),
        )

        // Unconfigured Feed tab must ignore volume-key page turns cleanly
        val unconfiguredHarness = createHarness(accountStore = InMemoryAccountStore.empty())
        advanceUntilIdle()
        assertFalse(unconfiguredHarness.viewModel.uiState.value.isTabConfigured(TabSlot.FEED))
        assertFalse(unconfiguredHarness.viewModel.onVolumeDownPressed())
        assertFalse(unconfiguredHarness.viewModel.onVolumeUpPressed())
    }

    @Test
    fun setReaderOverlayVisible_updatesStatusBarIdempotentlyAndClearsTransientChromeOnHide() = runTest(testDispatcher) {
        val htmlFile = File(tempDir, "scroll_overlay.html").apply {
            val body = (1..20).joinToString("") { "<p>Paragraph $it testing scroll overlay visibility.</p>" }
            writeText("<html><body><h1>Overlay</h1>$body</body></html>")
        }
        val doc = ReaderDocumentEntity(
            id = "art_scroll_overlay",
            kind = DocumentKinds.ARTICLE,
            location = DocumentLocations.LATER,
            title = "Scroll Overlay Article",
            isDownloaded = true,
            localContentPath = htmlFile.absolutePath,
        )
        val harness = createHarness(initialDocs = listOf(doc))
        advanceUntilIdle()

        harness.viewModel.openDocument(doc)
        advanceUntilIdle()
        assertFalse(harness.viewModel.uiState.value.showOverlay)
        assertFalse(harness.viewModel.uiState.value.isStatusBarVisible)
        assertTrue(harness.viewModel.uiState.value.isImmersiveReader)

        // Setting false when already false is a clean no-op
        harness.viewModel.setReaderOverlayVisible(false)
        assertFalse(harness.viewModel.uiState.value.showOverlay)
        assertFalse(harness.viewModel.uiState.value.isStatusBarVisible)

        // Setting true reveals overlay and status bar idempotently
        harness.viewModel.setReaderOverlayVisible(true)
        assertTrue(harness.viewModel.uiState.value.showOverlay)
        assertTrue(harness.viewModel.uiState.value.isStatusBarVisible)
        assertTrue(harness.viewModel.uiState.value.isImmersiveReader)

        harness.viewModel.toggleFormattingSheet()
        assertTrue(harness.viewModel.uiState.value.showFormattingSheet)
        harness.viewModel.setReaderOverlayVisible(true)
        assertTrue(harness.viewModel.uiState.value.showOverlay)
        assertTrue(harness.viewModel.uiState.value.showFormattingSheet)

        // Setting false hides overlay, status bar, and clears formatting sheet / confirm action
        harness.viewModel.requestConfirmAction(ConfirmAction.ARCHIVE_ARTICLE)
        assertEquals(ConfirmAction.ARCHIVE_ARTICLE, harness.viewModel.uiState.value.confirmAction)
        harness.viewModel.setReaderOverlayVisible(false)
        assertFalse(harness.viewModel.uiState.value.showOverlay)
        assertFalse(harness.viewModel.uiState.value.isStatusBarVisible)
        assertFalse(harness.viewModel.uiState.value.showFormattingSheet)
        assertEquals(ConfirmAction.NONE, harness.viewModel.uiState.value.confirmAction)
    }

    @Test
    fun bookPublisherStyleOverrides_repaginateLiveAndIsolatePerBookAndArticlesStayOff() = runTest(testDispatcher) {
        assertEquals("All", PublisherStyleOptions.ALL_ON.summaryLabel())
        assertEquals("6/7", PublisherStyleOptions.DEFAULT.summaryLabel())
        assertEquals("Off", PublisherStyleOptions.ALL_OFF.summaryLabel())
        assertEquals("4/7", PublisherStyleOptions(firstLineIndent = false, alignment = false).summaryLabel())

        val epubFileA = File(tempDir, "book_a.epub").apply { writeBytes(buildMinimalEpubBytes()) }
        val epubFileB = File(tempDir, "book_b.epub").apply { writeBytes(buildMinimalEpubBytes()) }
        val articleFile = File(tempDir, "article_c.html").apply {
            writeText("<html><body><p style=\"text-align:center\">Article</p></body></html>")
        }
        val bookA = ReaderDocumentEntity(
            id = "style_book_a",
            kind = DocumentKinds.BOOK,
            location = DocumentLocations.LATER,
            title = "Book A",
            isDownloaded = true,
            localContentPath = epubFileA.absolutePath,
        )
        val bookB = ReaderDocumentEntity(
            id = "style_book_b",
            kind = DocumentKinds.BOOK,
            location = DocumentLocations.LATER,
            title = "Book B",
            isDownloaded = true,
            localContentPath = epubFileB.absolutePath,
        )
        val articleC = ReaderDocumentEntity(
            id = "style_art_c",
            kind = DocumentKinds.ARTICLE,
            location = DocumentLocations.LATER,
            title = "Article C",
            isDownloaded = true,
            localContentPath = articleFile.absolutePath,
        )

        val harness = createHarness(initialDocs = listOf(bookA, bookB, articleC))
        advanceUntilIdle()

        // Open Book A -> default all ON, no per-book override
        harness.viewModel.openDocument(bookA)
        advanceUntilIdle()
        harness.viewModel.paginateReaderViewport(480, 800, 1.5f, 1.5f, 84)
        advanceUntilIdle()
        assertEquals(PublisherStyleOptions.DEFAULT, harness.viewModel.uiState.value.formatting.publisherStyles)
        assertFalse(harness.viewModel.uiState.value.hasActiveBookStyleOverride)
        val initialPaginatedA = harness.viewModel.uiState.value.paginatedDocument

        // Override Book A -> live repagination + flag set
        val overrideA = PublisherStyleOptions(firstLineIndent = false, textSizing = false)
        harness.viewModel.setActiveBookPublisherStyles(overrideA)
        advanceUntilIdle()
        assertEquals(overrideA, harness.viewModel.uiState.value.formatting.publisherStyles)
        assertTrue(harness.viewModel.uiState.value.hasActiveBookStyleOverride)
        assertFalse(harness.viewModel.uiState.value.paginatedDocument === initialPaginatedA)

        // Changing size, justification, and reading font preserves Book A's override
        harness.viewModel.setFontSizeSp(22)
        harness.viewModel.setJustified(true)
        harness.viewModel.setReadingFontSelection(
            EInkFontSelection(EInkFontCatalog.DEFAULT_READING_SANS_ID, EInkFontWeight.MEDIUM),
        )
        advanceUntilIdle()
        assertEquals(overrideA, harness.viewModel.uiState.value.formatting.publisherStyles)
        assertTrue(harness.viewModel.uiState.value.hasActiveBookStyleOverride)
        assertEquals(22, harness.viewModel.uiState.value.formatting.fontSizeSp)
        assertTrue(harness.viewModel.uiState.value.formatting.justified)
        assertEquals(EInkFontCatalog.DEFAULT_READING_SANS_ID, harness.viewModel.uiState.value.formatting.fontId)

        // Open Book B -> isolated at default
        harness.viewModel.openDocument(bookB)
        advanceUntilIdle()
        harness.viewModel.paginateReaderViewport(480, 800, 1.5f, 1.5f, 84)
        advanceUntilIdle()
        assertEquals(PublisherStyleOptions.DEFAULT, harness.viewModel.uiState.value.formatting.publisherStyles)
        assertFalse(harness.viewModel.uiState.value.hasActiveBookStyleOverride)

        // Re-open Book A -> override persisted and restored
        harness.viewModel.openDocument(bookA)
        advanceUntilIdle()
        harness.viewModel.paginateReaderViewport(480, 800, 1.5f, 1.5f, 84)
        advanceUntilIdle()
        assertEquals(overrideA, harness.viewModel.uiState.value.formatting.publisherStyles)
        assertTrue(harness.viewModel.uiState.value.hasActiveBookStyleOverride)

        // Reset Book A -> restores default
        harness.viewModel.resetActiveBookPublisherStyles()
        advanceUntilIdle()
        assertEquals(PublisherStyleOptions.DEFAULT, harness.viewModel.uiState.value.formatting.publisherStyles)
        assertFalse(harness.viewModel.uiState.value.hasActiveBookStyleOverride)

        // Open Article C -> ALL_OFF and mutators are ignored
        harness.viewModel.openDocument(articleC)
        advanceUntilIdle()
        harness.viewModel.paginateReaderViewport(480, 800, 1.5f, 1.5f, 84)
        advanceUntilIdle()
        assertEquals(PublisherStyleOptions.ALL_OFF, harness.viewModel.uiState.value.formatting.publisherStyles)
        harness.viewModel.setActiveBookPublisherStyles(PublisherStyleOptions.DEFAULT)
        advanceUntilIdle()
        assertEquals(PublisherStyleOptions.ALL_OFF, harness.viewModel.uiState.value.formatting.publisherStyles)
    }

    @Test
    fun footnotes_openDismissJumpToNoteReturnPillBackAndVolumePagingLifecycle() = runTest(testDispatcher) {
        var clockMs = 1_850_000_000_000L
        val filler = List(22) { idx ->
            "Filler paragraph $idx containing enough text to stretch this article across multiple pages for testing."
        }.joinToString("") { "<p>$it</p>" }
        val htmlFile = File(tempDir, "fn_vm_article.html").apply {
            writeText(
                "<p>Intro paragraph with footnote marker<sup id=\"fnr1\"><a href=\"#fn1\">1</a></sup>.</p>" +
                    filler +
                    "<div class=\"footnotes\"><ol><li id=\"fn1\"><p>1. Clarification note text " +
                    "<a href=\"https://example.com/cite\">cite</a> <a href=\"#fnr1\">&#8617;</a></p></li></ol></div>",
            )
        }
        val doc = ReaderDocumentEntity(
            id = "fn_art_1",
            kind = DocumentKinds.ARTICLE,
            location = DocumentLocations.LATER,
            title = "Footnote Article",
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
        harness.viewModel.paginateReaderViewport(480, 700, 1.5f, 1.5f, 84)
        advanceUntilIdle()

        val initialState = harness.viewModel.uiState.value
        val paginated = initialState.paginatedDocument!!
        assertTrue(paginated.pageCount >= 2)
        val fnDef = initialState.parsedDocument!!.footnotes.getValue("fn1")
        assertNotNull(fnDef.targetBlockIndex)
        val initialProgress = initialState.anchoredProgress

        // 1. Open footnote pauses reading pace tracker and Volume keys step multi-page footnotes
        clockMs += 1_000L
        harness.viewModel.openFootnote("fn1")
        assertEquals("fn1", harness.viewModel.uiState.value.activeFootnote?.id)
        harness.viewModel.setActiveFootnoteTotalPages(2)
        assertTrue(harness.viewModel.onVolumeDownPressed())
        assertEquals(1, harness.viewModel.uiState.value.activeFootnotePage)
        assertTrue(harness.viewModel.onVolumeUpPressed())
        assertEquals(0, harness.viewModel.uiState.value.activeFootnotePage)

        clockMs += 60_000L // Paused while footnote box is visible
        harness.viewModel.setActiveFootnoteTotalPages(1)
        assertTrue(harness.viewModel.onVolumeDownPressed()) // Single-page footnote dismisses on Volume press
        assertNull(harness.viewModel.uiState.value.activeFootnoteId)

        clockMs += 1_000L // Total active dwell = 2s < MIN_DWELL_MS (2.5s), pace unchanged
        harness.viewModel.nextReaderPage()
        advanceUntilIdle()
        assertEquals(ReadingPaceTracker.DEFAULT_CHARS_PER_MINUTE, harness.viewModel.uiState.value.readingCharsPerMinute, 0.01f)
        harness.viewModel.prevReaderPage()
        advanceUntilIdle()
        assertEquals(0, harness.viewModel.uiState.value.currentReaderPage)

        // 2. Back button dismisses active footnote first without leaving Reader
        harness.viewModel.openFootnote("fn1")
        assertNotNull(harness.viewModel.uiState.value.activeFootnoteId)
        harness.viewModel.navigateBack()
        assertNull(harness.viewModel.uiState.value.activeFootnoteId)
        assertEquals(AppRoute.Reader("fn_art_1"), harness.viewModel.uiState.value.route)

        // 3. Go to note jumps to target page, preserves progress, sets return anchor, and Back returns to origin
        val preJumpProgress = harness.viewModel.uiState.value.anchoredProgress
        harness.viewModel.openFootnote("fn1")
        harness.viewModel.jumpToActiveFootnote()
        advanceUntilIdle()
        val jumpedState = harness.viewModel.uiState.value
        assertNull(jumpedState.activeFootnoteId)
        assertTrue(jumpedState.currentReaderPage > 0)
        assertEquals(preJumpProgress, jumpedState.anchoredProgress, 0.0001f)
        assertEquals(1, jumpedState.footnoteReturnAnchor?.sourcePageNumber)
        assertEquals(0, jumpedState.footnoteReturnAnchor?.charOffset)

        // Page navigation while return anchor is active still preserves pre-jump reading progress
        if (jumpedState.currentReaderPage > 1) {
            harness.viewModel.prevReaderPage()
            advanceUntilIdle()
            assertEquals(preJumpProgress, harness.viewModel.uiState.value.anchoredProgress, 0.0001f)
        }

        // First Back triggers returnFromFootnoteJump instead of closing Reader
        harness.viewModel.navigateBack()
        advanceUntilIdle()
        assertEquals(0, harness.viewModel.uiState.value.currentReaderPage)
        assertNull(harness.viewModel.uiState.value.footnoteReturnAnchor)
        assertEquals(AppRoute.Reader("fn_art_1"), harness.viewModel.uiState.value.route)

        // Next Back closes to Home
        harness.viewModel.navigateBack()
        advanceUntilIdle()
        assertEquals(AppRoute.Home, harness.viewModel.uiState.value.route)
    }

    @Test
    fun footnotes_wtrBookSuppressesAutoPromoteOnJumpDismissStayBacklinkJumpAndContinuousMode() = runTest(testDispatcher) {
        val longCh1Filler = List(22) { idx ->
            "<p>Chapter one filler paragraph $idx for pushing endnotes onto a second page cleanly.</p>"
        }.joinToString("")
        val epubFile = File(tempDir, "fn_book.epub")
        ReaderTestFixtures.writeZip(
            epubFile,
            linkedMapOf(
                "META-INF/container.xml" to """
                    <?xml version="1.0" encoding="utf-8"?>
                    <container version="1.0" xmlns="urn:oasis:names:tc:opendocument:xmlns:container">
                      <rootfiles>
                        <rootfile full-path="OEBPS/content.opf" media-type="application/oebps-package+xml"/>
                      </rootfiles>
                    </container>
                """.trimIndent().toByteArray(),
                "OEBPS/content.opf" to """
                    <?xml version="1.0" encoding="utf-8"?>
                    <package xmlns="http://www.idpf.org/2007/opf" version="2.0" unique-identifier="uid">
                      <metadata xmlns:dc="http://purl.org/dc/elements/1.1/"><dc:title>Footnote Book</dc:title></metadata>
                      <manifest>
                        <item id="ch1" href="xhtml/ch1.xhtml" media-type="application/xhtml+xml"/>
                        <item id="notes" href="xhtml/notes.xhtml" media-type="application/xhtml+xml"/>
                      </manifest>
                      <spine><itemref idref="ch1"/><itemref idref="notes"/></spine>
                    </package>
                """.trimIndent().toByteArray(),
                "OEBPS/xhtml/ch1.xhtml" to """
                    <html xmlns="http://www.w3.org/1999/xhtml">
                    <body>
                      <p>Lead quote<a id="ref1" href="notes.xhtml#n1">1</a>.</p>
                      $longCh1Filler
                    </body>
                    </html>
                """.trimIndent().toByteArray(),
                "OEBPS/xhtml/notes.xhtml" to """
                    <html xmlns="http://www.w3.org/1999/xhtml">
                    <body>
                      <ol class="footnotes">
                        <li id="n1"><p>Book endnote <a href="https://example.com/book">link</a> <a href="ch1.xhtml#ref1">&#8617;</a></p></li>
                      </ol>
                    </body>
                    </html>
                """.trimIndent().toByteArray(),
            ),
        )
        val book = ReaderDocumentEntity(
            id = "fn_wtr_book",
            kind = DocumentKinds.BOOK,
            location = DocumentLocations.LATER,
            shelf = BookStatus.WANT_TO_READ.mcpShelf,
            title = "Footnote Book",
            isDownloaded = true,
            localContentPath = epubFile.absolutePath,
            readingProgress = 0f,
        )
        val harness = createHarness(initialDocs = listOf(book))
        advanceUntilIdle()

        harness.viewModel.openDocument(book)
        advanceUntilIdle()
        harness.viewModel.paginateReaderViewport(480, 700, 1.5f, 1.5f, 84)
        advanceUntilIdle()

        val fnId = "oebps/xhtml/notes.xhtml#n1"
        val noteBlockIdx = harness.viewModel.uiState.value.parsedDocument!!.footnotes.getValue(fnId).targetBlockIndex!!
        val noteBlock = harness.viewModel.uiState.value.parsedDocument!!.blocks[noteBlockIdx] as com.epod.reader.engine.DocBlock.ListItem
        val backlink = noteBlock.text.backlinks.single()

        // Jump to note on WTR book suppresses automatic WTR -> Reading promotion
        harness.viewModel.openFootnote(fnId)
        harness.viewModel.jumpToActiveFootnote()
        advanceUntilIdle()
        assertTrue(harness.viewModel.uiState.value.currentReaderPage > 0)
        assertEquals(BookStatus.WANT_TO_READ, harness.viewModel.uiState.value.activeDoc?.resolvedBookStatus)
        assertNotNull(harness.viewModel.uiState.value.footnoteReturnAnchor)

        // Tapping Stay (dismissFootnoteReturnAnchor) commits current page progress
        harness.viewModel.dismissFootnoteReturnAnchor()
        assertNull(harness.viewModel.uiState.value.footnoteReturnAnchor)
        assertTrue(harness.viewModel.uiState.value.anchoredProgress > 0f)

        // Backlink jump returns to chapter 1
        harness.viewModel.jumpToBacklink(backlink.targetBlockIndex, backlink.targetCharOffset)
        advanceUntilIdle()
        assertEquals(0, harness.viewModel.uiState.value.currentReaderPage)
        assertNull(harness.viewModel.uiState.value.footnoteReturnAnchor)

        // Opening link action sheet while footnote is open clears activeFootnoteId
        harness.viewModel.openFootnote(fnId)
        harness.viewModel.openLinkActionSheet("https://example.com/book")
        assertNull(harness.viewModel.uiState.value.activeFootnoteId)
        assertEquals("https://example.com/book", harness.viewModel.uiState.value.selectedLinkUrl)
        harness.viewModel.dismissLinkActionSheet()

        // Continuous scroll mode sets sourcePageNumber = null on Footnote Return Anchor ("Back to text")
        harness.viewModel.setNonEInkMode(true)
        harness.viewModel.setReaderPaginationEnabled(false)
        advanceUntilIdle()
        harness.viewModel.openFootnote(fnId)
        harness.viewModel.jumpToActiveFootnote()
        advanceUntilIdle()
        val continuousAnchor = harness.viewModel.uiState.value.footnoteReturnAnchor
        assertNotNull(continuousAnchor)
        assertNull(continuousAnchor?.sourcePageNumber)
    }

    @Test
    fun volumeKeysAndPageTurns_minimizeOverlayChromeWhileNavigatingAndResumePaceTracking() = runTest(testDispatcher) {
        var clockMs = 1_800_000_000_000L
        val body = (1..16).joinToString("") { pIdx ->
            val sentences = (1..12).joinToString(" ") { sIdx ->
                "Section $pIdx sentence $sIdx with enough words to fill reader lines and pages cleanly."
            }
            "<p>$sentences</p>"
        }
        val htmlFile = File(tempDir, "overlay_paging.html").apply {
            writeText("<html><body><h1>Overlay Paging</h1>$body</body></html>")
        }
        val laterDoc = ReaderDocumentEntity(
            id = "art_overlay_paging",
            kind = DocumentKinds.ARTICLE,
            location = DocumentLocations.LATER,
            title = "Overlay Paging",
            isDownloaded = true,
            localContentPath = htmlFile.absolutePath,
        )
        val epubFile = File(tempDir, "overlay_wtr.epub")
        ReaderTestFixtures.writeZip(
            epubFile,
            linkedMapOf(
                "META-INF/container.xml" to """
                    <?xml version="1.0" encoding="utf-8"?>
                    <container version="1.0" xmlns="urn:oasis:names:tc:opendocument:xmlns:container">
                      <rootfiles>
                        <rootfile full-path="OEBPS/content.opf" media-type="application/oebps-package+xml"/>
                      </rootfiles>
                    </container>
                """.trimIndent().toByteArray(),
                "OEBPS/content.opf" to """
                    <?xml version="1.0" encoding="utf-8"?>
                    <package xmlns="http://www.idpf.org/2007/opf" version="2.0" unique-identifier="uid">
                      <metadata xmlns:dc="http://purl.org/dc/elements/1.1/"><dc:title>WTR Overlay Book</dc:title></metadata>
                      <manifest>
                        <item id="ch1" href="xhtml/ch1.xhtml" media-type="application/xhtml+xml"/>
                      </manifest>
                      <spine><itemref idref="ch1"/></spine>
                    </package>
                """.trimIndent().toByteArray(),
                "OEBPS/xhtml/ch1.xhtml" to "<html xmlns=\"http://www.w3.org/1999/xhtml\"><body>$body</body></html>".toByteArray(),
            ),
        )
        val wtrBook = ReaderDocumentEntity(
            id = "book_overlay_wtr",
            kind = DocumentKinds.BOOK,
            location = DocumentLocations.LATER,
            shelf = BookStatus.WANT_TO_READ.mcpShelf,
            title = "WTR Overlay Book",
            isDownloaded = true,
            localContentPath = epubFile.absolutePath,
            readingProgress = 0f,
        )
        val harness = createHarness(
            initialDocs = listOf(laterDoc, wtrBook),
            nowMs = { clockMs },
            sessionTracker = ReadingSessionTracker(nowMs = { clockMs }),
        )
        advanceUntilIdle()

        harness.viewModel.openDocument(laterDoc)
        advanceUntilIdle()
        harness.viewModel.paginateReaderViewport(480, 720, 1.5f, 1.5f, 84)
        advanceUntilIdle()
        val singlePageCount = harness.viewModel.uiState.value.paginatedDocument!!.pageCount
        assertTrue("Expected >= 6 pages in 480x720 viewport, got $singlePageCount", singlePageCount >= 6)
        assertEquals(0, harness.viewModel.uiState.value.currentReaderPage)
        assertFalse(harness.viewModel.uiState.value.showOverlay)
        assertFalse(harness.viewModel.uiState.value.isStatusBarVisible)
        assertEquals(ReadingPaceTracker.DEFAULT_CHARS_PER_MINUTE, harness.viewModel.uiState.value.readingCharsPerMinute, 0.01f)

        // 1. Long pause with overlay visible (> MAX_DWELL_MS): Volume Down advances page, minimizes overlay, and invalidates stale dwell
        clockMs += 5_000L
        harness.viewModel.toggleReaderOverlay()
        assertTrue(harness.viewModel.uiState.value.showOverlay)
        assertTrue(harness.viewModel.uiState.value.isStatusBarVisible)
        clockMs += ReadingPaceTracker.MAX_DWELL_MS + 10_000L

        assertTrue(harness.viewModel.onVolumeDownPressed())
        advanceUntilIdle()
        assertEquals(1, harness.viewModel.uiState.value.currentReaderPage)
        assertFalse(harness.viewModel.uiState.value.showOverlay)
        assertFalse(harness.viewModel.uiState.value.isStatusBarVisible)
        assertEquals(ReadingPaceTracker.DEFAULT_CHARS_PER_MINUTE, harness.viewModel.uiState.value.readingCharsPerMinute, 0.01f)

        // 2. Subsequent normal dwell on page 1 resumes pace tracking automatically after overlay minimized
        clockMs += 45_000L
        assertTrue(harness.viewModel.onVolumeDownPressed())
        advanceUntilIdle()
        assertEquals(2, harness.viewModel.uiState.value.currentReaderPage)
        assertFalse(harness.viewModel.uiState.value.showOverlay)
        assertTrue(
            "Expected LATER CPM < default after normal 45s read following overlay-dismissing turn, got ${harness.viewModel.uiState.value.readingCharsPerMinute}",
            harness.viewModel.uiState.value.readingCharsPerMinute < ReadingPaceTracker.DEFAULT_CHARS_PER_MINUTE,
        )

        // 3. Volume Up while overlay visible retreats page and minimizes overlay
        harness.viewModel.toggleReaderOverlay()
        assertTrue(harness.viewModel.uiState.value.showOverlay)
        assertTrue(harness.viewModel.onVolumeUpPressed())
        advanceUntilIdle()
        assertEquals(1, harness.viewModel.uiState.value.currentReaderPage)
        assertFalse(harness.viewModel.uiState.value.showOverlay)
        assertFalse(harness.viewModel.uiState.value.isStatusBarVisible)

        // 4. Volume Down while FormattingSheet or ConfirmAction is open consumes event without turning page or clearing sheet
        harness.viewModel.toggleFormattingSheet()
        assertTrue(harness.viewModel.uiState.value.showOverlay)
        assertTrue(harness.viewModel.uiState.value.showFormattingSheet)
        assertTrue(harness.viewModel.onVolumeDownPressed())
        advanceUntilIdle()
        assertEquals(1, harness.viewModel.uiState.value.currentReaderPage)
        assertTrue(harness.viewModel.uiState.value.showOverlay)
        assertTrue(harness.viewModel.uiState.value.showFormattingSheet)
        harness.viewModel.toggleFormattingSheet()

        harness.viewModel.requestConfirmAction(ConfirmAction.ARCHIVE_ARTICLE)
        assertEquals(ConfirmAction.ARCHIVE_ARTICLE, harness.viewModel.uiState.value.confirmAction)
        assertTrue(harness.viewModel.onVolumeDownPressed())
        advanceUntilIdle()
        assertEquals(1, harness.viewModel.uiState.value.currentReaderPage)
        assertEquals(ConfirmAction.ARCHIVE_ARTICLE, harness.viewModel.uiState.value.confirmAction)
        harness.viewModel.cancelConfirmAction()

        // Once sheet/confirm are dismissed, Volume Down resumes turning page and minimizing overlay chrome
        assertTrue(harness.viewModel.onVolumeDownPressed())
        advanceUntilIdle()
        assertEquals(2, harness.viewModel.uiState.value.currentReaderPage)
        assertFalse(harness.viewModel.uiState.value.showOverlay)
        assertFalse(harness.viewModel.uiState.value.isStatusBarVisible)

        // 5. Boundary Volume presses with overlay visible minimize overlay without navigating past ends
        harness.viewModel.goToReaderPage(0)
        harness.viewModel.toggleReaderOverlay()
        assertTrue(harness.viewModel.uiState.value.showOverlay)
        assertTrue(harness.viewModel.onVolumeUpPressed())
        advanceUntilIdle()
        assertEquals(0, harness.viewModel.uiState.value.currentReaderPage)
        assertFalse(harness.viewModel.uiState.value.showOverlay)
        assertFalse(harness.viewModel.uiState.value.isStatusBarVisible)

        harness.viewModel.goToReaderPage(singlePageCount - 1)
        harness.viewModel.toggleReaderOverlay()
        assertTrue(harness.viewModel.uiState.value.showOverlay)
        assertTrue(harness.viewModel.onVolumeDownPressed())
        advanceUntilIdle()
        assertEquals(singlePageCount - 1, harness.viewModel.uiState.value.currentReaderPage)
        assertFalse(harness.viewModel.uiState.value.showOverlay)
        assertFalse(harness.viewModel.uiState.value.isStatusBarVisible)

        // 6. Dual-pane spread mode advances/retreats spreads and minimizes overlay (including boundary presses)
        harness.viewModel.paginateReaderViewport(
            viewportWidthPx = 1680,
            viewportHeightPx = 1340,
            density = 2f,
            scaledDensity = 2f,
            footerReservePx = 84,
        )
        advanceUntilIdle()
        val dualPaginated = harness.viewModel.uiState.value.paginatedDocument!!
        assertTrue(harness.viewModel.uiState.value.isEffectiveDualPane)
        assertTrue("Expected >= 4 pages for dual-pane spread test, got ${dualPaginated.pageCount}", dualPaginated.pageCount >= 4)

        harness.viewModel.goToReaderPage(0)
        harness.viewModel.toggleReaderOverlay()
        assertTrue(harness.viewModel.uiState.value.showOverlay)
        assertTrue(harness.viewModel.onVolumeDownPressed())
        advanceUntilIdle()
        assertEquals(2, harness.viewModel.uiState.value.currentReaderPage)
        assertFalse(harness.viewModel.uiState.value.showOverlay)
        assertFalse(harness.viewModel.uiState.value.isStatusBarVisible)

        harness.viewModel.toggleReaderOverlay()
        assertTrue(harness.viewModel.onVolumeUpPressed())
        advanceUntilIdle()
        assertEquals(0, harness.viewModel.uiState.value.currentReaderPage)
        assertFalse(harness.viewModel.uiState.value.showOverlay)

        harness.viewModel.toggleReaderOverlay()
        assertTrue(harness.viewModel.onVolumeUpPressed())
        assertEquals(0, harness.viewModel.uiState.value.currentReaderPage)
        assertFalse(harness.viewModel.uiState.value.showOverlay)

        val lastSpreadStart = ((dualPaginated.pageCount - 1) / 2) * 2
        harness.viewModel.goToReaderPage(lastSpreadStart)
        harness.viewModel.toggleReaderOverlay()
        assertTrue(harness.viewModel.onVolumeDownPressed())
        assertEquals(lastSpreadStart, harness.viewModel.uiState.value.currentReaderPage)
        assertFalse(harness.viewModel.uiState.value.showOverlay)

        // 7. Continuous-scroll page visibility tracking must keep showOverlay visible when scrolling
        harness.viewModel.setNonEInkMode(true)
        harness.viewModel.setReaderPaginationEnabled(false)
        harness.viewModel.paginateReaderViewport(480, 720, 1.5f, 1.5f, 84)
        advanceUntilIdle()
        harness.viewModel.goToReaderPage(0)
        harness.viewModel.setReaderOverlayVisible(true)
        assertTrue(harness.viewModel.uiState.value.showOverlay)
        harness.viewModel.onScrollReaderPageVisible(1)
        advanceUntilIdle()
        assertEquals(1, harness.viewModel.uiState.value.currentReaderPage)
        assertTrue(harness.viewModel.uiState.value.showOverlay)
        assertTrue(harness.viewModel.uiState.value.isStatusBarVisible)

        // 8. WTR book boundary Volume Up at page 0 minimizes overlay without auto-promoting WANT_TO_READ -> READING
        harness.viewModel.setNonEInkMode(false)
        harness.viewModel.openDocument(wtrBook)
        advanceUntilIdle()
        harness.viewModel.paginateReaderViewport(480, 680, 1.5f, 1.5f, 84)
        advanceUntilIdle()
        assertTrue((harness.viewModel.uiState.value.paginatedDocument?.pageCount ?: 0) >= 2)
        assertEquals(0, harness.viewModel.uiState.value.currentReaderPage)
        assertEquals(BookStatus.WANT_TO_READ, harness.documentDao.getById(wtrBook.id)!!.resolvedBookStatus)

        harness.viewModel.toggleReaderOverlay()
        assertTrue(harness.viewModel.uiState.value.showOverlay)
        assertTrue(harness.viewModel.onVolumeUpPressed())
        advanceUntilIdle()
        assertEquals(0, harness.viewModel.uiState.value.currentReaderPage)
        assertFalse(harness.viewModel.uiState.value.showOverlay)
        assertFalse(harness.viewModel.uiState.value.isStatusBarVisible)
        assertEquals(BookStatus.WANT_TO_READ, harness.documentDao.getById(wtrBook.id)!!.resolvedBookStatus)

        // 9. Non-E-Ink AppRoute.Toc returns false for hardware volume keys so system volume works normally
        harness.viewModel.setNonEInkMode(true)
        harness.viewModel.openToc()
        advanceUntilIdle()
        assertEquals(AppRoute.Toc(wtrBook.id), harness.viewModel.uiState.value.route)
        val tocPageBefore = harness.viewModel.uiState.value.tocPage
        assertFalse(harness.viewModel.onVolumeDownPressed())
        assertFalse(harness.viewModel.onVolumeUpPressed())
        assertEquals(tocPageBefore, harness.viewModel.uiState.value.tocPage)
    }

    @Test
    fun activeImageAlt_blocksVolumeKeyPageTurnsAndNavBackClosesPopupWithoutLeavingReader() = runTest(testDispatcher) {
        val body = (1..16).joinToString("") { pIdx ->
            val sentences = (1..12).joinToString(" ") { sIdx ->
                "Section $pIdx sentence $sIdx with enough words to span multiple paginated pages cleanly."
            }
            "<p>$sentences</p>"
        }
        val htmlFile = File(tempDir, "img_alt_vm.html").apply {
            writeText("<html><body><h1>Image Alt VM</h1>$body</body></html>")
        }
        val doc = ReaderDocumentEntity(
            id = "art_img_alt_vm",
            kind = DocumentKinds.ARTICLE,
            location = DocumentLocations.LATER,
            title = "Image Alt VM",
            isDownloaded = true,
            localContentPath = htmlFile.absolutePath,
        )
        val harness = createHarness(initialDocs = listOf(doc))
        advanceUntilIdle()
        harness.viewModel.openDocument(doc)
        advanceUntilIdle()
        harness.viewModel.paginateReaderViewport(480, 680, 1.5f, 1.5f, 84)
        advanceUntilIdle()
        assertTrue((harness.viewModel.uiState.value.paginatedDocument?.pageCount ?: 0) >= 2)
        assertEquals(0, harness.viewModel.uiState.value.currentReaderPage)

        val altText = com.epod.reader.engine.ImageAltText(
            primary = "Hover title",
            secondary = "Visual alt description",
        )

        // 1. Volume Down dismisses activeImageAlt without advancing page
        harness.viewModel.openImageAlt(altText)
        assertEquals(altText, harness.viewModel.uiState.value.activeImageAlt)
        assertTrue(harness.viewModel.onVolumeDownPressed())
        assertNull(harness.viewModel.uiState.value.activeImageAlt)
        assertEquals(0, harness.viewModel.uiState.value.currentReaderPage)

        // 2. Volume Up dismisses activeImageAlt without retreating page
        harness.viewModel.goToReaderPage(1)
        advanceUntilIdle()
        assertEquals(1, harness.viewModel.uiState.value.currentReaderPage)
        harness.viewModel.openImageAlt(altText)
        assertEquals(altText, harness.viewModel.uiState.value.activeImageAlt)
        assertTrue(harness.viewModel.onVolumeUpPressed())
        assertNull(harness.viewModel.uiState.value.activeImageAlt)
        assertEquals(1, harness.viewModel.uiState.value.currentReaderPage)

        // 3. navigateBack dismisses activeImageAlt without exiting AppRoute.Reader
        harness.viewModel.openImageAlt(altText)
        harness.viewModel.navigateBack()
        assertNull(harness.viewModel.uiState.value.activeImageAlt)
        assertTrue(harness.viewModel.uiState.value.route is AppRoute.Reader)

        // 4. Opening link action sheet or changing page clears activeImageAlt
        harness.viewModel.openImageAlt(altText)
        harness.viewModel.openLinkActionSheet("https://example.com/link")
        assertNull(harness.viewModel.uiState.value.activeImageAlt)
        harness.viewModel.dismissLinkActionSheet()

        harness.viewModel.openImageAlt(altText)
        harness.viewModel.goToReaderPage(0)
        advanceUntilIdle()
        assertNull(harness.viewModel.uiState.value.activeImageAlt)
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
        harness.viewModel.paginateReaderViewport(480, 680, 1.5f, 1.5f, 84)
        advanceUntilIdle()
        assertTrue((harness.viewModel.uiState.value.paginatedDocument?.pageCount ?: 0) >= 3)

        harness.viewModel.onBackgroundStop()
        advanceUntilIdle()
        assertEquals(initialTs, harness.documentDao.getById(doc.id)!!.lastReadAtMs)
        assertTrue(harness.laterBackend.progressUpdates.isEmpty())
        assertTrue(harness.outboxDao.getAllOrdered().isEmpty())

        // 2. Close to home WITHOUT turning a page: still no DB timestamp bump, no UPDATE_PROGRESS sent
        harness.viewModel.onForegroundStart()
        harness.viewModel.closeReaderToHome()
        advanceUntilIdle()
        assertEquals(initialTs, harness.documentDao.getById(doc.id)!!.lastReadAtMs)
        assertTrue(harness.laterBackend.progressUpdates.isEmpty())
        assertTrue(harness.outboxDao.getAllOrdered().isEmpty())

        // 3. Re-open, turn page, wait >15s for local checkpoint, then background stop -> enqueues & flushes with checkpoint timestamp
        harness.viewModel.openDocument(doc)
        advanceUntilIdle()
        harness.viewModel.paginateReaderViewport(480, 680, 1.5f, 1.5f, 84)
        advanceUntilIdle()

        val checkpointTs = initialTs + 120_000L
        now = checkpointTs
        harness.viewModel.nextReaderPage()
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
        harness.viewModel.paginateReaderViewport(480, 680, 1.5f, 1.5f, 84)
        advanceUntilIdle()
        harness.viewModel.nextReaderPage()
        assertTrue(harness.laterBackend.progressUpdates.isEmpty())

        harness.viewModel.openDocument(docB)
        advanceUntilIdle()
        assertEquals(1, harness.laterBackend.progressUpdates.size)
        assertEquals(docA.id, harness.laterBackend.progressUpdates.single().first)

        // 2. Open book, turn a page, change status in-reader (to WANT_TO_READ), then close without turning -> no spurious UPDATE_PROGRESS
        harness.viewModel.openDocument(book)
        advanceUntilIdle()
        harness.viewModel.paginateReaderViewport(480, 680, 1.5f, 1.5f, 84)
        advanceUntilIdle()
        harness.viewModel.nextReaderPage()

        harness.viewModel.setBookStatus(book.id, BookStatus.WANT_TO_READ)
        advanceUntilIdle()
        assertTrue(harness.booksBackend.progressUpdates.isEmpty())

        harness.viewModel.closeReaderToHome()
        advanceUntilIdle()
        assertTrue(
            "Closing after in-reader status change without further page turns must not emit spurious UPDATE_PROGRESS",
            harness.booksBackend.progressUpdates.isEmpty(),
        )
    }

    private class ProgressiveGateDispatcher(
        private val delegate: CoroutineDispatcher,
    ) : CoroutineDispatcher() {
        private val lock = Any()
        private val pending = ArrayDeque<Runnable>()
        private var pausePredicate: (() -> Boolean)? = null

        fun armForNextPartial(
            previousPartial: PaginatedDocument?,
            paginatedProvider: () -> PaginatedDocument?,
        ) {
            val toFlush = synchronized(lock) {
                pausePredicate = {
                    val cur = paginatedProvider()
                    cur != null && cur !== previousPartial && !cur.isComplete
                }
                val list = pending.toList()
                pending.clear()
                list
            }
            for (r in toFlush) {
                delegate.dispatch(kotlin.coroutines.EmptyCoroutineContext, r)
            }
        }

        fun releaseAll() {
            val toFlush = synchronized(lock) {
                pausePredicate = null
                val list = pending.toList()
                pending.clear()
                list
            }
            for (r in toFlush) {
                delegate.dispatch(kotlin.coroutines.EmptyCoroutineContext, r)
            }
        }

        override fun dispatch(context: kotlin.coroutines.CoroutineContext, block: Runnable) {
            val held = synchronized(lock) {
                val pred = pausePredicate
                if (pred != null && pred()) {
                    pending.addLast(block)
                    true
                } else {
                    false
                }
            }
            if (!held) {
                delegate.dispatch(context, block)
            }
        }
    }

    private fun createProgressiveVm(
        initialDocs: List<ReaderDocumentEntity>,
        nowMs: () -> Long,
        gateDispatcher: ProgressiveGateDispatcher,
        booksBackend: FakeBooksBackend = FakeBooksBackend(),
        sessionTracker: ReadingSessionTracker = ReadingSessionTracker(nowMs = nowMs),
    ): Triple<ReaderViewModel, InMemoryReaderDocumentDao, InMemoryAppPreferences> {
        val accountStore = InMemoryAccountStore.readwiseLegacy("tok")
        val preferences = InMemoryAppPreferences()
        val documentDao = InMemoryReaderDocumentDao(initialDocs)
        val syncHarness = TestSyncHarness(
            tempDir = tempDir,
            ioDispatcher = testDispatcher,
            accountStore = accountStore,
            documentDao = documentDao,
            outboxDao = InMemoryOutboxDao(),
            preferences = preferences,
            networkMonitor = FakeNetworkMonitor(
                NetworkState(isConnected = true, isUnmeteredWifi = true),
            ),
            assetDownloader = FakeAssetDownloader(),
            feedBackend = FakeFeedBackend(),
            laterBackend = FakeLaterBackend(),
            booksBackend = booksBackend,
            backendRegistry = FakeBackendRegistry.readwiseOnly(
                feedBackend = FakeFeedBackend(),
                laterBackend = FakeLaterBackend(),
                booksBackend = booksBackend,
            ),
            nowMs = nowMs,
            sessionTracker = sessionTracker,
        )
        val vm = ReaderViewModel(
            accountStore = accountStore,
            backendRegistry = FakeBackendRegistry.readwiseOnly(
                feedBackend = FakeFeedBackend(),
                laterBackend = FakeLaterBackend(),
                booksBackend = booksBackend,
            ),
            outboxDao = syncHarness.outboxDao,
            preferences = preferences,
            documentDao = documentDao,
            syncCoordinator = syncHarness.syncCoordinator,
            downloadManager = syncHarness.downloadManager,
            artworkRepository = syncHarness.artworkRepository,
            sessionTracker = sessionTracker,
            pageLayoutEngine = PageLayoutEngine(measurer = DeterministicTestMeasurer()),
            ioDispatcher = testDispatcher,
            defaultDispatcher = gateDispatcher,
            nowMs = nowMs,
            networkMonitor = syncHarness.networkMonitor,
        )
        return Triple(vm, documentDao, preferences)
    }

    @Test
    fun progressivePagination_partialTurnPageAndCompletionReanchorsWithoutJumpOrPaceLoss() = runTest(testDispatcher) {
        var now = 1_800_000_000_000L
        val ch1Body = (1..14).joinToString("") { "<p>Chapter one paragraph $it with plenty of words to span multiple pages cleanly.</p>" }
        val ch2Body = (1..16).joinToString("") { "<p>Chapter two paragraph $it with plenty of words to span multiple pages cleanly.</p>" }
        val ch3Body = (1..12).joinToString("") { "<p>Chapter three paragraph $it with plenty of words to finish the book cleanly.</p>" }
        val epubFile = File(tempDir, "prog_reanchor.epub").apply {
            writeBytes(
                ReaderTestFixtures.minimalEpubBytes(
                    title = "Progressive Reanchor Book",
                    chapters = listOf(
                        "Chapter 1" to "<html><body><h1>Chapter 1</h1>$ch1Body</body></html>",
                        "Chapter 2" to "<html><body><h1>Chapter 2</h1>$ch2Body</body></html>",
                        "Chapter 3" to "<html><body><h1>Chapter 3</h1>$ch3Body</body></html>",
                    ),
                ),
            )
        }
        val book = ReaderDocumentEntity(
            id = "prog_reanchor_book",
            tabSlot = TabSlot.BOOKS.name,
            kind = DocumentKinds.BOOK,
            location = DocumentLocations.LATER,
            shelf = BookStatus.READING.mcpShelf,
            title = "Progressive Reanchor Book",
            isDownloaded = true,
            localContentPath = epubFile.absolutePath,
            readingProgress = 0.42f,
        )
        val gate = ProgressiveGateDispatcher(testDispatcher)
        val (vm, _, _) = createProgressiveVm(
            initialDocs = listOf(book),
            nowMs = { now },
            gateDispatcher = gate,
        )
        testScheduler.runCurrent()

        vm.openDocument(book)
        testScheduler.runCurrent()

        gate.armForNextPartial(null) { vm.uiState.value.paginatedDocument }
        vm.paginateReaderViewport(480, 680, 1.5f, 1.5f, 84)
        testScheduler.runCurrent()

        val partialState = vm.uiState.value
        val partial = partialState.paginatedDocument!!
        assertFalse("Expected initial partial pagination", partial.isComplete)
        assertNotNull(partial.provisionalBookPageEstimate)
        assertTrue(partial.pages.first().startCharOffset > 0)

        // Turn a page within the partial chapter after 20s dwell -> updates pace
        val initialCpm = vm.uiState.value.readingCharsPerMinute
        val partialPageBefore = vm.uiState.value.currentReaderPage
        now += 20_000L
        vm.nextReaderPage()
        testScheduler.runCurrent()
        val partialPageAfter = vm.uiState.value.currentReaderPage
        assertEquals(partialPageBefore + 1, partialPageAfter)
        val anchoredStartChar = partial.pages[partialPageAfter].startCharOffset
        val cpmAfterPartialTurn = vm.uiState.value.readingCharsPerMinute
        assertTrue("Expected EWMA pace update on partial page turn", cpmAfterPartialTurn != initialCpm)

        // Accumulate 10s on the current page BEFORE background pagination finishes
        now += 10_000L
        val progressBeforeComplete = vm.uiState.value.anchoredProgress

        // Release background chapters -> complete doc arrives and re-indexes currentReaderPage cleanly
        gate.releaseAll()
        testScheduler.runCurrent()

        val completeState = vm.uiState.value
        val complete = completeState.paginatedDocument!!
        assertTrue(complete.isComplete)
        assertNull(complete.provisionalBookPageEstimate)
        assertEquals(
            "Completion must re-anchor exact page of anchoredCharOffset without jump",
            complete.pageIndexForCharOffset(anchoredStartChar),
            completeState.currentReaderPage,
        )
        assertTrue("Global page index should shift past chapter 1", completeState.currentReaderPage > partialPageAfter)
        assertEquals(progressBeforeComplete, completeState.anchoredProgress, 1e-6f)

        // Dwell another 10s and turn page -> preserved activeMs (20s total) updates EWMA pace
        now += 10_000L
        val reindexedPage = completeState.currentReaderPage
        vm.nextReaderPage()
        testScheduler.runCurrent()
        assertEquals(reindexedPage + 1, vm.uiState.value.currentReaderPage)
        assertTrue(
            "Expected ReadingPaceTracker to preserve activeMs across reindex and update CPM",
            vm.uiState.value.readingCharsPerMinute != cpmAfterPartialTurn,
        )
    }

    @Test
    fun progressivePagination_boundaryNextPrevAndWtrAutoPromoteAcrossSinglePageChapters() = runTest(testDispatcher) {
        val now = 1_800_000_000_000L
        val epubFile = File(tempDir, "prog_1p_chapters.epub").apply {
            writeBytes(
                ReaderTestFixtures.minimalEpubBytes(
                    title = "Short Chapters Book",
                    chapters = listOf(
                        "Cover" to "<html><body><h1>Cover</h1><p>Short single page cover chapter.</p></body></html>",
                        "Chapter 1" to "<html><body><h1>Chapter 1</h1><p>Short single page chapter one.</p></body></html>",
                        "Chapter 2" to "<html><body><h1>Chapter 2</h1><p>Final single page chapter two.</p></body></html>",
                    ),
                ),
            )
        }
        val wtrBook = ReaderDocumentEntity(
            id = "prog_wtr_1p",
            tabSlot = TabSlot.BOOKS.name,
            kind = DocumentKinds.BOOK,
            location = DocumentLocations.LATER,
            shelf = BookStatus.WANT_TO_READ.mcpShelf,
            title = "Short Chapters Book",
            isDownloaded = true,
            localContentPath = epubFile.absolutePath,
            readingProgress = 0f,
        )
        val booksBackend = FakeBooksBackend()
        val gate = ProgressiveGateDispatcher(testDispatcher)
        val (vm, _, _) = createProgressiveVm(
            initialDocs = listOf(wtrBook),
            nowMs = { now },
            gateDispatcher = gate,
            booksBackend = booksBackend,
        )
        testScheduler.runCurrent()

        vm.openDocument(wtrBook)
        testScheduler.runCurrent()
        gate.armForNextPartial(null) { vm.uiState.value.paginatedDocument }
        vm.paginateReaderViewport(480, 680, 1.5f, 1.5f, 84)
        testScheduler.runCurrent()

        val partial0 = vm.uiState.value.paginatedDocument!!
        assertFalse(partial0.isComplete)
        assertEquals(1, partial0.pageCount)
        assertFalse(partial0.pages.last().isFinalPage)
        assertTrue(partial0.progressForPage(0) < 1f)

        // Forward boundary on 1-page Cover chapter -> promotes WTR -> READING and retargets to Chapter 1
        vm.nextReaderPage()
        gate.armForNextPartial(partial0) { vm.uiState.value.paginatedDocument }
        testScheduler.runCurrent()

        val partial1 = vm.uiState.value.paginatedDocument!!
        assertTrue(partial1 !== partial0)
        assertFalse(partial1.isComplete)
        assertEquals(0, vm.uiState.value.currentReaderPage)
        assertEquals(BookStatus.READING, vm.uiState.value.activeDoc?.resolvedBookStatus)
        assertTrue(vm.uiState.value.anchoredProgress > 0f)
        assertTrue(partial1.pages.first().startCharOffset > 0)

        // Backward boundary on Chapter 1 -> retargets back to Cover chapter
        vm.prevReaderPage()
        gate.armForNextPartial(partial1) { vm.uiState.value.paginatedDocument }
        testScheduler.runCurrent()

        val partialBack = vm.uiState.value.paginatedDocument!!
        assertTrue(partialBack !== partial1)
        assertEquals(0, partialBack.pages.first().startCharOffset)
        assertEquals(partialBack.pageCount - 1, vm.uiState.value.currentReaderPage)

        // Step forward twice to reach final Chapter 2 (isFinalPage = true)
        vm.nextReaderPage()
        gate.armForNextPartial(partialBack) { vm.uiState.value.paginatedDocument }
        testScheduler.runCurrent()
        val partial1Again = vm.uiState.value.paginatedDocument!!
        vm.nextReaderPage()
        gate.armForNextPartial(partial1Again) { vm.uiState.value.paginatedDocument }
        testScheduler.runCurrent()

        val partialFinal = vm.uiState.value.paginatedDocument!!
        assertTrue(partialFinal.pages.last().isFinalPage)
        assertEquals(1f, partialFinal.progressForPage(partialFinal.pageCount - 1), 1e-6f)

        // Also verify dual-pane boundary navigation while !isComplete (even page count)
        val dualCh1 = (1..20).joinToString("") { "<p>Dual pane ch1 para $it with words to make two pages.</p>" }
        val dualCh2 = (1..20).joinToString("") { "<p>Dual pane ch2 para $it with words to make two pages.</p>" }
        val dualEpub = File(tempDir, "prog_dual.epub").apply {
            writeBytes(
                ReaderTestFixtures.minimalEpubBytes(
                    title = "Dual Progressive",
                    chapters = listOf(
                        "Part 1" to "<html><body><h1>Part 1</h1>$dualCh1</body></html>",
                        "Part 2" to "<html><body><h1>Part 2</h1>$dualCh2</body></html>",
                    ),
                ),
            )
        }
        val dualBook = wtrBook.copy(
            id = "prog_dual_book",
            shelf = BookStatus.READING.mcpShelf,
            localContentPath = dualEpub.absolutePath,
        )
        gate.releaseAll()
        vm.setNonEInkMode(true)
        vm.setReaderPaginationEnabled(true)
        vm.setDualPane(true)
        vm.openDocument(dualBook)
        testScheduler.runCurrent()
        gate.armForNextPartial(null) { vm.uiState.value.paginatedDocument }
        vm.paginateReaderViewport(1680, 1340, 2f, 2f, 84)
        testScheduler.runCurrent()

        val dualPartial0 = vm.uiState.value.paginatedDocument!!
        assertFalse(dualPartial0.isComplete)
        assertTrue(vm.uiState.value.isEffectiveDualPane)
        // Advance to last spread of Part 1
        while (vm.uiState.value.currentReaderPage + 2 < dualPartial0.pageCount) {
            vm.nextReaderPage()
            testScheduler.runCurrent()
        }
        assertTrue(vm.uiState.value.paginatedDocument === dualPartial0)
        // One more nextReaderPage at last spread crosses to Part 2
        vm.nextReaderPage()
        gate.armForNextPartial(dualPartial0) { vm.uiState.value.paginatedDocument }
        testScheduler.runCurrent()

        val dualPartial1 = vm.uiState.value.paginatedDocument!!
        assertTrue(dualPartial1 !== dualPartial0)
        assertTrue(dualPartial1.pages.first().startCharOffset > 0)
        assertEquals(0, vm.uiState.value.currentReaderPage)

        // prevReaderPage at spread 0 steps back to Part 1's last spread (even-aligned)
        vm.prevReaderPage()
        gate.armForNextPartial(dualPartial1) { vm.uiState.value.paginatedDocument }
        testScheduler.runCurrent()
        val dualBack = vm.uiState.value.paginatedDocument!!
        assertEquals(0, dualBack.pages.first().startCharOffset)
        assertEquals(0, vm.uiState.value.currentReaderPage % 2)
        gate.releaseAll()
    }

    @Test
    fun progressivePagination_outOfChapterTocFootnoteBacklinkReturnAndFormattingCancel() = runTest(testDispatcher) {
        val ch1Filler = List(18) { "<p>Chapter 1 filler $it for spacing across pages cleanly.</p>" }.joinToString("")
        val ch2Filler = List(18) { "<p>Chapter 2 filler $it for spacing across pages cleanly.</p>" }.joinToString("")
        val epubFile = File(tempDir, "prog_jumps.epub")
        ReaderTestFixtures.writeZip(
            epubFile,
            linkedMapOf(
                        "META-INF/container.xml" to """
                            <?xml version="1.0" encoding="utf-8"?>
                            <container version="1.0" xmlns="urn:oasis:names:tc:opendocument:xmlns:container">
                              <rootfiles>
                                <rootfile full-path="OEBPS/content.opf" media-type="application/oebps-package+xml"/>
                              </rootfiles>
                            </container>
                        """.trimIndent().toByteArray(),
                        "OEBPS/content.opf" to """
                            <?xml version="1.0" encoding="utf-8"?>
                            <package xmlns="http://www.idpf.org/2007/opf" version="2.0" unique-identifier="uid">
                              <metadata xmlns:dc="http://purl.org/dc/elements/1.1/"><dc:title>Jumps Book</dc:title></metadata>
                              <manifest>
                                <item id="ncx" href="toc.ncx" media-type="application/x-dtbncx+xml"/>
                                <item id="ch1" href="xhtml/ch1.xhtml" media-type="application/xhtml+xml"/>
                                <item id="ch2" href="xhtml/ch2.xhtml" media-type="application/xhtml+xml"/>
                                <item id="notes" href="xhtml/notes.xhtml" media-type="application/xhtml+xml"/>
                              </manifest>
                              <spine toc="ncx"><itemref idref="ch1"/><itemref idref="ch2"/><itemref idref="notes"/></spine>
                            </package>
                        """.trimIndent().toByteArray(),
                        "OEBPS/toc.ncx" to """
                            <?xml version="1.0" encoding="utf-8"?>
                            <ncx xmlns="http://www.daisy.org/z3986/2005/ncx/" version="2005-1">
                              <navMap>
                                <navPoint id="p1" playOrder="1"><navLabel><text>Ch 1</text></navLabel><content src="xhtml/ch1.xhtml"/></navPoint>
                                <navPoint id="p2" playOrder="2"><navLabel><text>Ch 2</text></navLabel><content src="xhtml/ch2.xhtml"/></navPoint>
                                <navPoint id="p3" playOrder="3"><navLabel><text>Notes</text></navLabel><content src="xhtml/notes.xhtml"/></navPoint>
                              </navMap>
                            </ncx>
                        """.trimIndent().toByteArray(),
                        "OEBPS/xhtml/ch1.xhtml" to """
                            <html xmlns="http://www.w3.org/1999/xhtml"><body>
                              <h1>Ch 1</h1>
                              <p>Reference here<a id="ref1" href="notes.xhtml#n1">1</a>.</p>
                              $ch1Filler
                            </body></html>
                        """.trimIndent().toByteArray(),
                        "OEBPS/xhtml/ch2.xhtml" to """
                            <html xmlns="http://www.w3.org/1999/xhtml"><body>
                              <h1>Ch 2</h1>
                              $ch2Filler
                            </body></html>
                        """.trimIndent().toByteArray(),
                        "OEBPS/xhtml/notes.xhtml" to """
                            <html xmlns="http://www.w3.org/1999/xhtml"><body>
                              <h1>Notes</h1>
                              <ol class="footnotes">
                                <li id="n1"><p>Endnote text <a href="ch1.xhtml#ref1">&#8617;</a></p></li>
                              </ol>
                            </body></html>
                        """.trimIndent().toByteArray(),
            ),
        )
        val book = ReaderDocumentEntity(
            id = "prog_jumps_book",
            tabSlot = TabSlot.BOOKS.name,
            kind = DocumentKinds.BOOK,
            location = DocumentLocations.LATER,
            shelf = BookStatus.READING.mcpShelf,
            title = "Jumps Book",
            isDownloaded = true,
            localContentPath = epubFile.absolutePath,
            readingProgress = 0f,
        )
        val gate = ProgressiveGateDispatcher(testDispatcher)
        val (vm, _, _) = createProgressiveVm(
            initialDocs = listOf(book),
            nowMs = { 1_800_000_000_000L },
            gateDispatcher = gate,
        )
        testScheduler.runCurrent()

        vm.openDocument(book)
        testScheduler.runCurrent()
        gate.armForNextPartial(null) { vm.uiState.value.paginatedDocument }
        vm.paginateReaderViewport(480, 680, 1.5f, 1.5f, 84)
        testScheduler.runCurrent()

        val partialCh1 = vm.uiState.value.paginatedDocument!!
        assertFalse(partialCh1.isComplete)
        val parsed = vm.uiState.value.parsedDocument!!
        val ch1EndOffset = partialCh1.pages.last().endCharOffset
        val ch2Toc = parsed.toc.first { it.title == "Ch 2" }
        assertEquals(
            "Expected Ch 2 TOC entry to start exactly at Ch 1 last.endCharOffset",
            ch1EndOffset,
            parsed.globalCharOffset(ch2Toc.blockIndex, ch2Toc.charOffset),
        )

        // 1. jumpToTocEntry at exact pages.last().endCharOffset must re-target to Ch 2 (half-open interval)
        vm.jumpToTocEntry(ch2Toc)
        gate.armForNextPartial(partialCh1) { vm.uiState.value.paginatedDocument }
        testScheduler.runCurrent()
        val partialCh2 = vm.uiState.value.paginatedDocument!!
        assertTrue(partialCh2 !== partialCh1)
        assertEquals(ch1EndOffset, partialCh2.pages.first().startCharOffset)
        assertTrue(vm.uiState.value.anchoredProgress > 0f)

        // Jump back to Ch 1 TOC
        val ch1Toc = parsed.toc.first { it.title == "Ch 1" }
        vm.jumpToTocEntry(ch1Toc)
        gate.armForNextPartial(partialCh2) { vm.uiState.value.paginatedDocument }
        testScheduler.runCurrent()
        val partialCh1Again = vm.uiState.value.paginatedDocument!!
        assertEquals(0, partialCh1Again.pages.first().startCharOffset)

        // 2. Open footnote & jumpToActiveFootnote out-of-chapter while !isComplete
        val fnId = "oebps/xhtml/notes.xhtml#n1"
        val preJumpProgress = vm.uiState.value.anchoredProgress
        val expectedSourcePage = (partialCh1Again.provisionalBookPageEstimate?.pageOffset ?: 0) +
            vm.uiState.value.currentReaderPage + 1
        vm.openFootnote(fnId)
        vm.jumpToActiveFootnote()
        gate.armForNextPartial(partialCh1Again) { vm.uiState.value.paginatedDocument }
        testScheduler.runCurrent()

        val partialNotes = vm.uiState.value.paginatedDocument!!
        assertTrue(partialNotes !== partialCh1Again)
        assertEquals(expectedSourcePage, vm.uiState.value.footnoteReturnAnchor?.sourcePageNumber)
        assertEquals(preJumpProgress, vm.uiState.value.anchoredProgress, 1e-6f)

        // 3. returnFromFootnoteJump out-of-chapter returns to Ch 1 preserving preJumpProgress
        vm.returnFromFootnoteJump()
        gate.armForNextPartial(partialNotes) { vm.uiState.value.paginatedDocument }
        testScheduler.runCurrent()
        val partialReturned = vm.uiState.value.paginatedDocument!!
        assertEquals(0, partialReturned.pages.first().startCharOffset)
        assertNull(vm.uiState.value.footnoteReturnAnchor)
        assertEquals(preJumpProgress, vm.uiState.value.anchoredProgress, 1e-6f)

        // 4. Jump to footnote again, dismiss return anchor, then jumpToBacklink out-of-chapter to Ch 1
        vm.openFootnote(fnId)
        vm.jumpToActiveFootnote()
        gate.armForNextPartial(partialReturned) { vm.uiState.value.paginatedDocument }
        testScheduler.runCurrent()
        val partialNotes2 = vm.uiState.value.paginatedDocument!!
        vm.dismissFootnoteReturnAnchor()
        val noteBlockIdx = parsed.footnotes.getValue(fnId).targetBlockIndex!!
        val noteBlock = parsed.blocks[noteBlockIdx] as com.epod.reader.engine.DocBlock.ListItem
        val backlink = noteBlock.text.backlinks.single()
        vm.jumpToBacklink(backlink.targetBlockIndex, backlink.targetCharOffset)
        gate.armForNextPartial(partialNotes2) { vm.uiState.value.paginatedDocument }
        testScheduler.runCurrent()
        val partialBacklink = vm.uiState.value.paginatedDocument!!
        assertEquals(0, partialBacklink.pages.first().startCharOffset)
        assertNull(vm.uiState.value.footnoteReturnAnchor)

        // 5. Formatting change cancels background pass and re-layouts current chapter immediately
        vm.setFontSizeSp(22)
        gate.armForNextPartial(partialBacklink) { vm.uiState.value.paginatedDocument }
        testScheduler.runCurrent()
        val partialLargerFont = vm.uiState.value.paginatedDocument!!
        assertTrue(partialLargerFont !== partialBacklink)
        assertFalse(partialLargerFont.isComplete)
        assertEquals(22, vm.uiState.value.formatting.fontSizeSp)

        gate.releaseAll()
        testScheduler.runCurrent()
        assertTrue(vm.uiState.value.paginatedDocument!!.isComplete)
    }

    @Test
    fun progressivePagination_outOfWindowTocJumpPromotesWtrSplitsSessionAndPersistsProgress() = runTest(testDispatcher) {
        var now = 1_800_000_000_000L
        val ch1Filler = List(18) { "<p>Chapter 1 filler $it for spacing across multiple pages cleanly.</p>" }.joinToString("")
        val ch2Filler = List(18) { "<p>Chapter 2 filler $it for spacing across multiple pages cleanly.</p>" }.joinToString("")
        val ch3Filler = List(18) { "<p>Chapter 3 filler $it for spacing across multiple pages cleanly.</p>" }.joinToString("")
        val epubFile = File(tempDir, "prog_wtr_toc_session.epub").apply {
            writeBytes(
                ReaderTestFixtures.minimalEpubBytes(
                    title = "WTR TOC Session Book",
                    chapters = listOf(
                        "Chapter 1" to "<html><body><h1>Chapter 1</h1>$ch1Filler</body></html>",
                        "Chapter 2" to "<html><body><h1>Chapter 2</h1>$ch2Filler</body></html>",
                        "Chapter 3" to "<html><body><h1>Chapter 3</h1>$ch3Filler</body></html>",
                    ),
                ),
            )
        }
        val wtrBook = ReaderDocumentEntity(
            id = "prog_wtr_toc_book",
            tabSlot = TabSlot.BOOKS.name,
            kind = DocumentKinds.BOOK,
            location = DocumentLocations.LATER,
            shelf = BookStatus.WANT_TO_READ.mcpShelf,
            remoteBookId = "rw_wtr_toc_book",
            title = "WTR TOC Session Book",
            isDownloaded = true,
            localContentPath = epubFile.absolutePath,
            readingProgress = 0f,
        )
        val booksBackend = FakeBooksBackend()
        val sessionTracker = ReadingSessionTracker(nowMs = { now })
        val gate = ProgressiveGateDispatcher(testDispatcher)
        val (vm, documentDao, preferences) = createProgressiveVm(
            initialDocs = listOf(wtrBook),
            nowMs = { now },
            gateDispatcher = gate,
            booksBackend = booksBackend,
            sessionTracker = sessionTracker,
        )
        testScheduler.runCurrent()

        vm.openDocument(wtrBook)
        testScheduler.runCurrent()
        gate.armForNextPartial(null) { vm.uiState.value.paginatedDocument }
        vm.paginateReaderViewport(480, 680, 1.5f, 1.5f, 84)
        testScheduler.runCurrent()

        val partialCh1 = vm.uiState.value.paginatedDocument!!
        assertFalse(partialCh1.isComplete)
        assertTrue(partialCh1.pageCount >= 3)
        assertEquals(BookStatus.WANT_TO_READ, vm.uiState.value.activeDoc?.resolvedBookStatus)

        // 1. Out-of-window forward TOC jump on WANT_TO_READ book while !isComplete promotes to READING & sets lastReadBookId
        val parsed = vm.uiState.value.parsedDocument!!
        val ch2Toc = parsed.toc.first { it.title == "Chapter 2" }
        vm.jumpToTocEntry(ch2Toc)
        gate.armForNextPartial(partialCh1) { vm.uiState.value.paginatedDocument }
        testScheduler.runCurrent()

        val partialCh2 = vm.uiState.value.paginatedDocument!!
        assertFalse(partialCh2.isComplete)
        assertEquals(BookStatus.READING, vm.uiState.value.activeDoc?.resolvedBookStatus)
        assertEquals(wtrBook.id, vm.uiState.value.lastReadBookId)
        assertEquals(wtrBook.id, preferences.lastReadBookIdFlow.value)
        assertEquals(BookStatus.READING, documentDao.getById(wtrBook.id)?.resolvedBookStatus)
        val expectedCh2Progress = vm.uiState.value.anchoredProgress
        assertTrue(expectedCh2Progress > 0f)

        // Advance past 15_000L progress persist debounce -> readingProgress persisted in Room
        advanceTimeBy(15_100L)
        testScheduler.runCurrent()
        assertEquals(
            expectedCh2Progress,
            documentDao.getById(wtrBook.id)!!.readingProgress,
            1e-5f,
        )

        // 2. Accumulate a qualifying reading session (2 forward turns, 140s active), then jump out-of-window to Chapter 3
        now += 70_000L
        vm.nextReaderPage()
        testScheduler.runCurrent()
        now += 70_000L
        vm.nextReaderPage()
        testScheduler.runCurrent()
        assertTrue("Expected zero recorded sessions before jump", booksBackend.recordedSessions.isEmpty())

        val ch3Toc = parsed.toc.first { it.title == "Chapter 3" }
        vm.jumpToTocEntry(ch3Toc)
        gate.armForNextPartial(partialCh2) { vm.uiState.value.paginatedDocument }
        testScheduler.runCurrent()

        // forceJump = true split and completed the pre-jump session even though clampedPage == previousPage in retargetJumpOutOfWindow
        assertEquals(1, booksBackend.recordedSessions.size)
        assertEquals("rw_wtr_toc_book", booksBackend.recordedSessions[0].remoteBookId)
        val expectedCh3Progress = vm.uiState.value.anchoredProgress
        assertTrue(expectedCh3Progress > expectedCh2Progress)

        advanceTimeBy(15_100L)
        testScheduler.runCurrent()
        assertEquals(
            expectedCh3Progress,
            documentDao.getById(wtrBook.id)!!.readingProgress,
            1e-5f,
        )
        gate.releaseAll()
        testScheduler.runCurrent()
    }

    @Test
    fun progressivePagination_prePartialTocJumpAndRetargetAcrossChapterBoundaryBranches() = runTest(testDispatcher) {
        var now = 1_800_000_000_000L
        val ch1Filler = List(18) { "<p>Chapter 1 dense reading paragraph $it with plenty of words for pace measurement.</p>" }.joinToString("")
        val ch2Filler = List(4) { "<p>Chapter 2 dense reading paragraph $it with plenty of words for pace measurement.</p>" }.joinToString("")
        val ch3Filler = List(18) { "<p>Chapter 3 dense reading paragraph $it with plenty of words for pace measurement.</p>" }.joinToString("")
        val epubFile = File(tempDir, "prog_pre_partial_and_boundary.epub")
        ReaderTestFixtures.writeZip(
            epubFile,
            linkedMapOf(
                "META-INF/container.xml" to """
                    <?xml version="1.0" encoding="utf-8"?>
                    <container version="1.0" xmlns="urn:oasis:names:tc:opendocument:xmlns:container">
                      <rootfiles>
                        <rootfile full-path="OEBPS/content.opf" media-type="application/oebps-package+xml"/>
                      </rootfiles>
                    </container>
                """.trimIndent().toByteArray(),
                "OEBPS/content.opf" to """
                    <?xml version="1.0" encoding="utf-8"?>
                    <package xmlns="http://www.idpf.org/2007/opf" version="2.0" unique-identifier="uid">
                      <metadata xmlns:dc="http://purl.org/dc/elements/1.1/"><dc:title>Boundary Branches Book</dc:title></metadata>
                      <manifest>
                        <item id="ncx" href="toc.ncx" media-type="application/x-dtbncx+xml"/>
                        <item id="ch1" href="xhtml/ch1.xhtml" media-type="application/xhtml+xml"/>
                        <item id="ch2" href="xhtml/ch2.xhtml" media-type="application/xhtml+xml"/>
                        <item id="ch3" href="xhtml/ch3.xhtml" media-type="application/xhtml+xml"/>
                        <item id="notes" href="xhtml/notes.xhtml" media-type="application/xhtml+xml"/>
                      </manifest>
                      <spine toc="ncx"><itemref idref="ch1"/><itemref idref="ch2"/><itemref idref="ch3"/><itemref idref="notes"/></spine>
                    </package>
                """.trimIndent().toByteArray(),
                "OEBPS/toc.ncx" to """
                    <?xml version="1.0" encoding="utf-8"?>
                    <ncx xmlns="http://www.daisy.org/z3986/2005/ncx/" version="2005-1">
                      <navMap>
                        <navPoint id="p1" playOrder="1"><navLabel><text>Ch 1</text></navLabel><content src="xhtml/ch1.xhtml"/></navPoint>
                        <navPoint id="p2" playOrder="2"><navLabel><text>Ch 2</text></navLabel><content src="xhtml/ch2.xhtml"/></navPoint>
                        <navPoint id="p3" playOrder="3"><navLabel><text>Ch 3</text></navLabel><content src="xhtml/ch3.xhtml"/></navPoint>
                        <navPoint id="p4" playOrder="4"><navLabel><text>Notes</text></navLabel><content src="xhtml/notes.xhtml"/></navPoint>
                      </navMap>
                    </ncx>
                """.trimIndent().toByteArray(),
                "OEBPS/xhtml/ch1.xhtml" to """
                    <html xmlns="http://www.w3.org/1999/xhtml"><body>
                      <h1>Ch 1</h1>
                      <p>Footnote reference<a id="ref1" href="notes.xhtml#n1">1</a>.</p>
                      $ch1Filler
                    </body></html>
                """.trimIndent().toByteArray(),
                "OEBPS/xhtml/ch2.xhtml" to """
                    <html xmlns="http://www.w3.org/1999/xhtml"><body>
                      <h1>Ch 2</h1>
                      $ch2Filler
                    </body></html>
                """.trimIndent().toByteArray(),
                "OEBPS/xhtml/ch3.xhtml" to """
                    <html xmlns="http://www.w3.org/1999/xhtml"><body>
                      <h1>Ch 3</h1>
                      $ch3Filler
                    </body></html>
                """.trimIndent().toByteArray(),
                "OEBPS/xhtml/notes.xhtml" to """
                    <html xmlns="http://www.w3.org/1999/xhtml"><body>
                      <h1>Notes</h1>
                      <ol class="footnotes">
                        <li id="n1"><p>Endnote text <a href="ch1.xhtml#ref1">&#8617;</a></p></li>
                      </ol>
                    </body></html>
                """.trimIndent().toByteArray(),
            ),
        )
        val book = ReaderDocumentEntity(
            id = "prog_pre_partial_book",
            tabSlot = TabSlot.BOOKS.name,
            kind = DocumentKinds.BOOK,
            location = DocumentLocations.LATER,
            shelf = BookStatus.READING.mcpShelf,
            title = "Boundary Branches Book",
            isDownloaded = true,
            localContentPath = epubFile.absolutePath,
            readingProgress = 0f,
        )
        val gate = ProgressiveGateDispatcher(testDispatcher)
        val (vm, _, _) = createProgressiveVm(
            initialDocs = listOf(book),
            nowMs = { now },
            gateDispatcher = gate,
        )
        testScheduler.runCurrent()

        vm.openDocument(book)
        testScheduler.runCurrent()

        // 1. Start pagination WITHOUT running/releasing partial -> paginatedDocument == null && paginateJob?.isActive == true
        vm.paginateReaderViewport(480, 680, 1.5f, 1.5f, 84)
        assertNull(vm.uiState.value.paginatedDocument)

        val parsed = vm.uiState.value.parsedDocument!!
        val ch2Toc = parsed.toc.first { it.title == "Ch 2" }
        val ch2Offset = parsed.globalCharOffset(ch2Toc.blockIndex, ch2Toc.charOffset)

        // jumpToTocEntry before first partial arrives cancels active job and targets Ch 2 directly
        vm.jumpToTocEntry(ch2Toc)
        gate.armForNextPartial(null) { vm.uiState.value.paginatedDocument }
        testScheduler.runCurrent()

        val partialCh2 = vm.uiState.value.paginatedDocument!!
        assertFalse(partialCh2.isComplete)
        assertEquals(AppRoute.Reader(book.id), vm.uiState.value.route)
        assertEquals(ch2Offset, partialCh2.pages.first().startCharOffset)

        // 2. retargetAcrossChapterBoundary with footnoteReturnAnchor != null & showOverlay == true
        val ch1Toc = parsed.toc.first { it.title == "Ch 1" }
        vm.jumpToTocEntry(ch1Toc)
        gate.armForNextPartial(partialCh2) { vm.uiState.value.paginatedDocument }
        testScheduler.runCurrent()
        val partialCh1 = vm.uiState.value.paginatedDocument!!

        val preFootnoteProgress = vm.uiState.value.anchoredProgress
        val cpmBeforeFootnote = vm.uiState.value.readingCharsPerMinute
        vm.openFootnote("oebps/xhtml/notes.xhtml#n1")
        vm.jumpToActiveFootnote()
        gate.armForNextPartial(partialCh1) { vm.uiState.value.paginatedDocument }
        testScheduler.runCurrent()
        val partialNotes = vm.uiState.value.paginatedDocument!!
        assertNotNull(vm.uiState.value.footnoteReturnAnchor)

        // Advance to end of Notes (or prev across boundary to Ch 3) with overlay visible
        vm.toggleReaderOverlay()
        assertTrue(vm.uiState.value.showOverlay)
        now += 20_000L
        vm.prevReaderPage() // boundary backward from Notes -> Ch 3 while footnoteReturnAnchor != null
        gate.armForNextPartial(partialNotes) { vm.uiState.value.paginatedDocument }
        testScheduler.runCurrent()

        val partialCh3FromFootnote = vm.uiState.value.paginatedDocument!!
        assertTrue(partialCh3FromFootnote !== partialNotes)
        assertFalse("Expected showOverlay dismissed on retargetAcrossChapterBoundary", vm.uiState.value.showOverlay)
        assertEquals(preFootnoteProgress, vm.uiState.value.anchoredProgress, 1e-6f)
        assertEquals(cpmBeforeFootnote, vm.uiState.value.readingCharsPerMinute)

        // 3. Dismiss return anchor, return to Ch 2, dwell 20s on last page with overlay open -> boundary step updates CPM (paceUpdated == true)
        vm.dismissFootnoteReturnAnchor()
        vm.jumpToTocEntry(ch2Toc)
        gate.armForNextPartial(partialCh3FromFootnote) { vm.uiState.value.paginatedDocument }
        testScheduler.runCurrent()
        val partialCh2Again = vm.uiState.value.paginatedDocument!!

        // Walk to last page of Ch 2, dwell 65s while actively reading, open overlay, then cross boundary -> chrome dismissed + paceUpdated == true
        while (vm.uiState.value.currentReaderPage < partialCh2Again.pageCount - 1) {
            now += 15_000L
            vm.nextReaderPage()
            testScheduler.runCurrent()
        }
        val cpmBeforeBoundaryTurn = vm.uiState.value.readingCharsPerMinute
        now += 20_000L
        vm.toggleReaderOverlay()
        assertTrue(vm.uiState.value.showOverlay)
        vm.nextReaderPage()
        gate.armForNextPartial(partialCh2Again) { vm.uiState.value.paginatedDocument }
        testScheduler.runCurrent()

        val partialCh3 = vm.uiState.value.paginatedDocument!!
        assertTrue(partialCh3 !== partialCh2Again)
        assertFalse("Expected showOverlay dismissed on boundary turn", vm.uiState.value.showOverlay)
        assertTrue(
            "Expected retargetAcrossChapterBoundary with elapsed nowMs to update CPM ($cpmBeforeBoundaryTurn -> ${vm.uiState.value.readingCharsPerMinute})",
            vm.uiState.value.readingCharsPerMinute != cpmBeforeBoundaryTurn,
        )

        gate.releaseAll()
        testScheduler.runCurrent()
        assertTrue(vm.uiState.value.paginatedDocument!!.isComplete)
    }

    @Test
    fun `prevChapter and nextChapter retarget across chapter boundaries even when currentReaderPage is not at boundary`() = runTest(testDispatcher) {
        val ch1Body = (1..20).joinToString("") { "<p>Chapter 1 paragraph $it with enough text to span multiple pages.</p>" }
        val ch2Body = (1..20).joinToString("") { "<p>Chapter 2 paragraph $it with enough text to span multiple pages.</p>" }
        val ch3Body = (1..20).joinToString("") { "<p>Chapter 3 paragraph $it with enough text to span multiple pages.</p>" }
        val epubFile = File(tempDir, "chapter_buttons_midpage.epub").apply {
            writeBytes(
                ReaderTestFixtures.minimalEpubBytes(
                    title = "Midpage Chapter Jump",
                    chapters = listOf(
                        "Chapter 1" to "<html><body><h1>Chapter 1</h1>$ch1Body</body></html>",
                        "Chapter 2" to "<html><body><h1>Chapter 2</h1>$ch2Body</body></html>",
                        "Chapter 3" to "<html><body><h1>Chapter 3</h1>$ch3Body</body></html>",
                    ),
                ),
            )
        }
        val book = ReaderDocumentEntity(
            id = "midpage_ch_book",
            tabSlot = TabSlot.BOOKS.name,
            kind = DocumentKinds.BOOK,
            location = DocumentLocations.LATER,
            shelf = BookStatus.READING.mcpShelf,
            title = "Midpage Chapter Jump",
            isDownloaded = true,
            localContentPath = epubFile.absolutePath,
        )
        val gate = ProgressiveGateDispatcher(testDispatcher)
        val (vm, _, _) = createProgressiveVm(
            initialDocs = listOf(book),
            nowMs = { 1_700_000_000_000L },
            gateDispatcher = gate,
        )
        testScheduler.runCurrent()

        vm.openDocument(book)
        testScheduler.runCurrent()
        gate.armForNextPartial(null) { vm.uiState.value.paginatedDocument }
        vm.paginateReaderViewport(480, 680, 1.5f, 1.5f, 84)
        testScheduler.runCurrent()

        val partial1 = vm.uiState.value.paginatedDocument!!
        assertFalse(partial1.isComplete)
        assertTrue("Expected multi-page Chapter 1, was ${partial1.pageCount}", partial1.pageCount >= 2)
        // Navigate to page 0 (not last page), then invoke nextChapter() directly
        vm.goToReaderPage(0)
        testScheduler.runCurrent()
        assertEquals(0, vm.uiState.value.currentReaderPage)

        vm.nextChapter()
        gate.armForNextPartial(partial1) { vm.uiState.value.paginatedDocument }
        testScheduler.runCurrent()

        val partial2 = vm.uiState.value.paginatedDocument!!
        assertTrue(partial2 !== partial1)
        assertFalse(partial2.isComplete)
        assertTrue(partial2.pages.first().startCharOffset > 0)
        assertTrue("Expected multi-page Chapter 2, was ${partial2.pageCount}", partial2.pageCount >= 2)

        // Move to last page of Chapter 2 (not page 0), then invoke prevChapter() directly
        vm.goToReaderPage(partial2.pageCount - 1)
        testScheduler.runCurrent()
        assertTrue(vm.uiState.value.currentReaderPage > 0)

        vm.prevChapter()
        gate.armForNextPartial(partial2) { vm.uiState.value.paginatedDocument }
        testScheduler.runCurrent()

        val backToCh1 = vm.uiState.value.paginatedDocument!!
        assertTrue(backToCh1 !== partial2)
        assertEquals(0, backToCh1.pages.first().startCharOffset)

        gate.releaseAll()
        testScheduler.runCurrent()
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
        vm.paginateReaderViewport(480, 680, 1.5f, 1.5f, 84)
        testScheduler.runCurrent()

        val partialCh1 = vm.uiState.value.paginatedDocument!!
        assertFalse(partialCh1.isComplete)
        val parsed = vm.uiState.value.parsedDocument!!
        val ch3Toc = parsed.toc.first { it.title == "Chapter 3" }
        val expectedCh3Offset = parsed.globalCharOffset(ch3Toc.blockIndex, ch3Toc.charOffset)
        assertTrue("Expected Chapter 3 offset > 0", expectedCh3Offset > 0)

        // Jump out-of-window from Chapter 1 directly to Chapter 3
        vm.jumpToTocEntry(ch3Toc)
        gate.armForNextPartial(partialCh1) { vm.uiState.value.paginatedDocument }
        testScheduler.runCurrent()

        // Read 2 forward pages in Chapter 3 (>= 120s active) and close reader to flush the post-jump session
        now += 70_000L
        vm.nextReaderPage()
        testScheduler.runCurrent()
        now += 70_000L
        vm.nextReaderPage()
        testScheduler.runCurrent()

        gate.releaseAll()
        testScheduler.runCurrent()

        // Verify sibling overlay openers and openDocument clear any open wordLookupSheet (#24)
        val hit = com.epod.reader.engine.PageWordHit(
            tappedWord = "Chapter",
            expandedPhrase = "Chapter",
            blockIndex = ch3Toc.blockIndex,
            localWordStart = 0,
            localWordEnd = 7,
            globalCharOffset = expectedCh3Offset + 10,
        )
        vm.onBookWordLongPressed(hit)
        testScheduler.runCurrent()
        assertNotNull(vm.uiState.value.wordLookupSheet)
        vm.openLinkActionSheet("https://example.com/ref")
        assertNull(vm.uiState.value.wordLookupSheet)
        vm.dismissLinkActionSheet()

        vm.onBookWordLongPressed(hit)
        testScheduler.runCurrent()
        assertNotNull(vm.uiState.value.wordLookupSheet)
        vm.openImageAlt(com.epod.reader.engine.ImageAltText(primary = "Alt text"))
        assertNull(vm.uiState.value.wordLookupSheet)
        vm.dismissImageAlt()

        vm.onBookWordLongPressed(hit)
        testScheduler.runCurrent()
        assertNotNull(vm.uiState.value.wordLookupSheet)
        vm.requestConfirmAction(ConfirmAction.FINISH_BOOK)
        assertNull(vm.uiState.value.wordLookupSheet)
        vm.cancelConfirmAction()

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
        vm.onBookWordLongPressed(hit)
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
        harness.viewModel.paginateReaderViewport(480, 800, 1.5f, 1.5f, 48)
        advanceUntilIdle()

        // Read >= 120s and >= 2 page turns so closing would record a completed session
        now += 70_000L
        harness.viewModel.nextReaderPage()
        advanceUntilIdle()
        now += 70_000L
        harness.viewModel.nextReaderPage()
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
        harness.viewModel.closeReaderToHome()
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
        harness.viewModel.closeReaderToHome()
        advanceUntilIdle()
        assertEquals(0.35f, harness.viewModel.uiState.value.laterArticles.single { it.id == doc.id }.readingProgress, 0.001f)
    }

    @Test
    fun volumeKeys_doNotPageReaderWhenFormattingSheetOrConfirmActionOpen() = runTest(testDispatcher) {
        val htmlFile = File(tempDir, "vol_reader_guard.html").apply {
            parentFile?.mkdirs()
            writeText((1..80).joinToString("") { "<p>Paragraph $it enough words to span multiple pages cleanly.</p>" })
        }
        val doc = ReaderDocumentEntity(
            id = "vol_reader_guard",
            tabSlot = TabSlot.LATER.name,
            providerId = ProviderType.READWISE.id,
            accountId = InMemoryAccountStore.LEGACY_ACCOUNT_ID.value,
            remoteId = "vol_reader_guard",
            kind = DocumentKinds.ARTICLE,
            location = DocumentLocations.LATER,
            title = "Volume Guard Article",
            localContentPath = htmlFile.absolutePath,
            isDownloaded = true,
        )
        val harness = createHarness(initialDocs = listOf(doc))
        advanceUntilIdle()
        harness.viewModel.openDocument(doc)
        advanceUntilIdle()
        harness.viewModel.paginateReaderViewport(
            viewportWidthPx = 300,
            viewportHeightPx = 360,
            density = 1.5f,
            scaledDensity = 1.5f,
            footerReservePx = 40,
        )
        advanceUntilIdle()

        assertTrue(harness.viewModel.uiState.value.paginatedDocument!!.pages.size >= 3)
        assertEquals(0, harness.viewModel.uiState.value.currentReaderPage)

        // Formatting sheet open -> Volume Down/Up consumed without turning page or closing sheet
        harness.viewModel.toggleFormattingSheet()
        assertTrue(harness.viewModel.uiState.value.showFormattingSheet)
        assertTrue(harness.viewModel.onVolumeDownPressed())
        assertEquals(0, harness.viewModel.uiState.value.currentReaderPage)
        assertTrue(harness.viewModel.uiState.value.showFormattingSheet)
        assertTrue(harness.viewModel.onVolumeUpPressed())
        assertEquals(0, harness.viewModel.uiState.value.currentReaderPage)
        harness.viewModel.toggleFormattingSheet()

        // Confirm action open -> Volume Down/Up consumed without turning page or cancelling confirm
        harness.viewModel.requestConfirmAction(ConfirmAction.ARCHIVE_ARTICLE)
        assertEquals(ConfirmAction.ARCHIVE_ARTICLE, harness.viewModel.uiState.value.confirmAction)
        assertTrue(harness.viewModel.onVolumeDownPressed())
        assertEquals(0, harness.viewModel.uiState.value.currentReaderPage)
        assertEquals(ConfirmAction.ARCHIVE_ARTICLE, harness.viewModel.uiState.value.confirmAction)
        assertTrue(harness.viewModel.onVolumeUpPressed())
        assertEquals(0, harness.viewModel.uiState.value.currentReaderPage)
        harness.viewModel.cancelConfirmAction()

        // Baseline: once overlays are dismissed, Volume Down advances page
        assertTrue(harness.viewModel.onVolumeDownPressed())
        assertEquals(1, harness.viewModel.uiState.value.currentReaderPage)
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
        harness.viewModel.paginateReaderViewport(480, 640, 1.5f, 1.5f, 84)
        advanceUntilIdle()

        // Active read segment 1: 70s + forward turn
        clockMs += 70_000L
        harness.viewModel.nextReaderPage()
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
        harness.viewModel.nextReaderPage()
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
