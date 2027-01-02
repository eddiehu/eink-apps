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
import com.epod.reader.ui.screens.computeFormattingSheetLayoutMetrics
import com.epod.reader.ui.screens.resolveReaderTopBarActionSpacingDp
import com.epod.reader.ui.screens.resolveReaderTopBarLayoutMetrics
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
import com.epod.reader.ui.state.AppRoute
import com.epod.reader.ui.state.ConfirmAction



@OptIn(ExperimentalCoroutinesApi::class)
class ReaderViewModelFormattingAndOverlaysTest : ReaderViewModelTestBase() {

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
        harness.viewModel.readerActions.paginateReaderViewport(480, 720, 1.5f, 1.5f, 84)
        advanceUntilIdle()
        assertEquals(DisplayConfigBucket.COMPACT_PORTRAIT, harness.viewModel.uiState.value.activeConfigBucket)
        assertFalse(harness.viewModel.uiState.value.isEffectiveDualPane)

        // Customize COMPACT_PORTRAIT font size and global font family
        harness.viewModel.appearanceActions.setFontSizeSp(20)
        harness.viewModel.appearanceActions.setFontFamily(ReaderFontFamily.SANS)
        advanceUntilIdle()
        assertEquals(20, prefs.formattingFor(DisplayConfigBucket.COMPACT_PORTRAIT).fontSizeSp)
        assertEquals(17, prefs.formattingFor(DisplayConfigBucket.EXPANDED_LANDSCAPE).fontSizeSp)
        assertEquals(ReaderFontFamily.SANS, prefs.formattingFor(DisplayConfigBucket.EXPANDED_LANDSCAPE).fontFamily)

        // Advance to page 3 and record its exact startCharOffset
        harness.viewModel.readerActions.goToReaderPage(3)
        advanceUntilIdle()
        val compactPaginated = harness.viewModel.uiState.value.paginatedDocument!!
        val anchoredChar = compactPaginated.pages[3].startCharOffset
        assertTrue(anchoredChar > 0)

        // 2. Unfold into EXPANDED_LANDSCAPE (1680x1340 @ 2.0x = 840x670dp) -> dual pane active
        harness.viewModel.readerActions.paginateReaderViewport(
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
        harness.viewModel.readerActions.nextReaderPage()
        advanceUntilIdle()
        val afterNext = harness.viewModel.uiState.value.currentReaderPage
        if (expandedPaginated.pageCount > beforeNext + 2) {
            assertEquals(beforeNext + 2, afterNext)
        }
        harness.viewModel.readerActions.prevReaderPage()
        advanceUntilIdle()
        assertEquals(beforeNext, harness.viewModel.uiState.value.currentReaderPage)

        // 4. Jump to final spread: even if final page is on the right pane, progress reaches 1.0f
        val lastSpreadStart = ((expandedPaginated.pageCount - 1) / 2) * 2
        harness.viewModel.readerActions.goToReaderPage(expandedPaginated.pageCount - 1)
        advanceUntilIdle()
        assertEquals(lastSpreadStart, harness.viewModel.uiState.value.currentReaderPage)
        assertEquals(1f, harness.viewModel.uiState.value.anchoredProgress, 0.0001f)

        // Stepping past last spread is a no-op
        harness.viewModel.readerActions.nextReaderPage()
        advanceUntilIdle()
        assertEquals(lastSpreadStart, harness.viewModel.uiState.value.currentReaderPage)

        // 5. Turning off dualPane in EXPANDED_LANDSCAPE disables isEffectiveDualPane
        harness.viewModel.appearanceActions.setDualPane(false)
        advanceUntilIdle()
        assertFalse(harness.viewModel.uiState.value.isEffectiveDualPane)
        assertFalse(prefs.formattingFor(DisplayConfigBucket.EXPANDED_LANDSCAPE).dualPane)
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
        harness.viewModel.readerActions.paginateReaderViewport(320, 480, 1.5f, 1.5f, 64)
        advanceUntilIdle()
        assertTrue((harness.viewModel.uiState.value.paginatedDocument?.pageCount ?: 0) >= 2)

        // openLinkActionSheet normalizes URL and clears overlay/formatting/confirm states
        harness.viewModel.readerActions.toggleFormattingSheet()
        harness.viewModel.readerActions.requestConfirmAction(ConfirmAction.ARCHIVE_ARTICLE)
        harness.viewModel.readerActions.openLinkActionSheet("  https://example.com/sub post  ")
        val openedState = harness.viewModel.uiState.value
        assertEquals("https://example.com/sub%20post", openedState.selectedLinkUrl)
        assertFalse(openedState.showOverlay)
        assertFalse(openedState.showFormattingSheet)
        assertEquals(ConfirmAction.NONE, openedState.confirmAction)

        // Unsafe URLs are ignored
        harness.viewModel.readerActions.dismissLinkActionSheet()
        harness.viewModel.readerActions.openLinkActionSheet("javascript:alert(1)")
        assertNull(harness.viewModel.uiState.value.selectedLinkUrl)

        // navigateBack dismisses selectedLinkUrl without closing the reader
        harness.viewModel.readerActions.openLinkActionSheet("https://example.com/back-dismiss")
        assertEquals("https://example.com/back-dismiss", harness.viewModel.uiState.value.selectedLinkUrl)
        harness.viewModel.navigateBack()
        assertNull(harness.viewModel.uiState.value.selectedLinkUrl)
        assertEquals(AppRoute.Reader("art_link_sheet"), harness.viewModel.uiState.value.route)

        // Volume Down / Volume Up dismiss selectedLinkUrl instead of flipping pages
        assertEquals(0, harness.viewModel.uiState.value.currentReaderPage)
        harness.viewModel.readerActions.openLinkActionSheet("https://example.com/vol-down")
        assertTrue(harness.viewModel.onVolumeDownPressed())
        assertNull(harness.viewModel.uiState.value.selectedLinkUrl)
        assertEquals(0, harness.viewModel.uiState.value.currentReaderPage)

        // Flip to page 1 normally, then verify Volume Up dismisses sheet without stepping back to page 0
        assertTrue(harness.viewModel.onVolumeDownPressed())
        assertEquals(1, harness.viewModel.uiState.value.currentReaderPage)
        harness.viewModel.readerActions.openLinkActionSheet("https://example.com/vol-up")
        assertTrue(harness.viewModel.onVolumeUpPressed())
        assertNull(harness.viewModel.uiState.value.selectedLinkUrl)
        assertEquals(1, harness.viewModel.uiState.value.currentReaderPage)

        // setNonEInkMode(true) clears selectedLinkUrl
        harness.viewModel.readerActions.openLinkActionSheet("https://example.com/noneink-clear")
        assertEquals("https://example.com/noneink-clear", harness.viewModel.uiState.value.selectedLinkUrl)
        harness.viewModel.appearanceActions.setNonEInkMode(true)
        advanceUntilIdle()
        assertTrue(harness.viewModel.uiState.value.nonEInkMode)
        assertNull(harness.viewModel.uiState.value.selectedLinkUrl)
        harness.viewModel.appearanceActions.setNonEInkMode(false)
        advanceUntilIdle()

        // saveLinkUrlToLater clears selectedLinkUrl and flushes saveDocumentUrl(..., "later") via sync_outbox
        harness.viewModel.readerActions.openLinkActionSheet("https://example.com/saved-target")
        harness.viewModel.readerActions.saveLinkUrlToLater("https://example.com/saved-target")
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
        harness.viewModel.readerActions.paginateReaderViewport(320, 480, 1.5f, 1.5f, 64)
        advanceUntilIdle()
        assertTrue((harness.viewModel.uiState.value.paginatedDocument?.pageCount ?: 0) >= 4)
        assertEquals(ReadingPaceTracker.DEFAULT_CHARS_PER_MINUTE, harness.viewModel.uiState.value.readingCharsPerMinute, 0.01f)

        // 1. Short sheet pause via openLinkActionSheet -> saveLinkUrlToLater excludes sheet-open dwell from activeMs
        clockMs += 1_000L
        harness.viewModel.readerActions.openLinkActionSheet("https://example.com/pause-short")
        assertEquals("https://example.com/pause-short", harness.viewModel.uiState.value.selectedLinkUrl)
        clockMs += 60_000L
        harness.viewModel.readerActions.saveLinkUrlToLater("https://example.com/pause-short")
        assertNull(harness.viewModel.uiState.value.selectedLinkUrl)
        clockMs += 1_000L // total activeMs = 2_000L (< MIN_DWELL_MS 2_500L), despite 62s wall clock
        harness.viewModel.readerActions.nextReaderPage()
        advanceUntilIdle()
        assertEquals(1, harness.viewModel.uiState.value.currentReaderPage)
        assertEquals(ReadingPaceTracker.DEFAULT_CHARS_PER_MINUTE, harness.viewModel.uiState.value.readingCharsPerMinute, 0.01f)
        assertEquals(ReadingPaceTracker.DEFAULT_CHARS_PER_MINUTE, harness.preferences.readingCharsPerMinute(HomeTabKey.LATER), 0.01f)

        // 2. Long sheet pause (> MAX_DWELL_MS) invalidates current page even when active dwell before/after is >= 2.5s
        clockMs += 5_000L
        harness.viewModel.readerActions.openLinkActionSheet("https://example.com/pause-long")
        clockMs += ReadingPaceTracker.MAX_DWELL_MS + 10_000L
        harness.viewModel.readerActions.dismissLinkActionSheet()
        assertNull(harness.viewModel.uiState.value.selectedLinkUrl)
        clockMs += 5_000L
        harness.viewModel.readerActions.nextReaderPage()
        advanceUntilIdle()
        assertEquals(2, harness.viewModel.uiState.value.currentReaderPage)
        assertEquals(ReadingPaceTracker.DEFAULT_CHARS_PER_MINUTE, harness.viewModel.uiState.value.readingCharsPerMinute, 0.01f)
        assertEquals(ReadingPaceTracker.DEFAULT_CHARS_PER_MINUTE, harness.preferences.readingCharsPerMinute(HomeTabKey.LATER), 0.01f)

        // 3. Normal reading dwell on page 2 after dismissal resumes pace tracking cleanly
        clockMs += 45_000L
        harness.viewModel.readerActions.nextReaderPage()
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

        // Expanded large-screen displays (e.g. Boox Page >= 600dp) get extra edge padding and button spacing
        val compactBookMetrics = resolveReaderTopBarLayoutMetrics(
            visibleActionCount = bookActionCount,
            isBookDoc = true,
            isExpanded = false,
        )
        assertEquals(6, compactBookMetrics.horizontalPaddingDp)
        assertEquals(6, compactBookMetrics.verticalPaddingDp)
        assertEquals(36, compactBookMetrics.buttonSizeDp)
        assertEquals(4, compactBookMetrics.buttonSpacingDp)

        val expandedBookMetrics = resolveReaderTopBarLayoutMetrics(
            visibleActionCount = bookActionCount,
            isBookDoc = true,
            isExpanded = true,
        )
        assertEquals(28, expandedBookMetrics.horizontalPaddingDp)
        assertEquals(10, expandedBookMetrics.verticalPaddingDp)
        assertEquals(40, expandedBookMetrics.buttonSizeDp)
        assertEquals(12, expandedBookMetrics.buttonSpacingDp)
        assertEquals(12, resolveReaderTopBarActionSpacingDp(bookActionCount, isExpanded = true))
        val expandedBookTotalWidthDp =
            expandedBookMetrics.horizontalPaddingDp * 2 +
                expandedBookMetrics.buttonSizeDp +
                expandedBookMetrics.backSpacerWidthDp +
                4 * expandedBookMetrics.buttonSizeDp +
                4 * expandedBookMetrics.buttonSpacingDp +
                115 // generous status button budget at 140% scale
        assertTrue(
            "Expected expanded 5-action book bar <= 600dp, was $expandedBookTotalWidthDp",
            expandedBookTotalWidthDp <= 600,
        )

        // FormattingSheet stays compact on small screens and expands on large displays
        val compactFormatting = computeFormattingSheetLayoutMetrics(
            sheetMaxWidthDp = 320f,
            isExpanded = false,
            fontScale = 1f,
        )
        assertFalse(compactFormatting.useTwoColumns)
        assertEquals(12f, compactFormatting.horizontalPaddingDp, 0.01f)
        assertEquals(8f, compactFormatting.verticalPaddingDp, 0.01f)
        assertEquals(5f, compactFormatting.rowSpacingDp, 0.01f)
        assertEquals(4f, compactFormatting.stepperSpacingDp, 0.01f)

        val compactLandscapeFormatting = computeFormattingSheetLayoutMetrics(
            sheetMaxWidthDp = 640f,
            isExpanded = false,
            fontScale = 1f,
        )
        assertTrue(compactLandscapeFormatting.useTwoColumns)
        assertEquals(12f, compactLandscapeFormatting.horizontalPaddingDp, 0.01f)
        assertEquals(14f, compactLandscapeFormatting.columnGapDp, 0.01f)

        val expandedFormatting = computeFormattingSheetLayoutMetrics(
            sheetMaxWidthDp = 632f,
            isExpanded = true,
            fontScale = 1f,
        )
        assertTrue(expandedFormatting.useTwoColumns)
        assertEquals(28f, expandedFormatting.horizontalPaddingDp, 0.01f)
        assertEquals(16f, expandedFormatting.verticalPaddingDp, 0.01f)
        assertEquals(12f, expandedFormatting.rowSpacingDp, 0.01f)
        assertEquals(28f, expandedFormatting.columnGapDp, 0.01f)
        assertEquals(36f, expandedFormatting.rowMinHeightDp, 0.01f)
        assertEquals(36f, expandedFormatting.segmentedToggleMinHeightDp, 0.01f)
        assertEquals(8f, expandedFormatting.stepperSpacingDp, 0.01f)
        assertEquals(36f, expandedFormatting.stepperButtonMinWidthDp, 0.01f)
        assertEquals(136f, expandedFormatting.controlMaxWidthDp, 0.01f)

        // Expanded 600dp at 140% fontScale tightens horizontal gutter so stepper values never clip
        val expandedLargeScale = computeFormattingSheetLayoutMetrics(
            sheetMaxWidthDp = 600f,
            isExpanded = true,
            fontScale = 1.4f,
        )
        assertTrue(expandedLargeScale.useTwoColumns)
        assertEquals(18f, expandedLargeScale.horizontalPaddingDp, 0.01f)
        assertEquals(16f, expandedLargeScale.columnGapDp, 0.01f)
        assertEquals(16f, expandedLargeScale.verticalPaddingDp, 0.01f)
        assertEquals(12f, expandedLargeScale.rowSpacingDp, 0.01f)
        assertEquals(4f, expandedLargeScale.stepperSpacingDp, 0.01f)
        assertEquals(30f, expandedLargeScale.stepperButtonMinWidthDp, 0.01f)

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
        harness.viewModel.readerActions.setReaderOverlayVisible(false)
        assertFalse(harness.viewModel.uiState.value.showOverlay)
        assertFalse(harness.viewModel.uiState.value.isStatusBarVisible)

        // Setting true reveals overlay and status bar idempotently
        harness.viewModel.readerActions.setReaderOverlayVisible(true)
        assertTrue(harness.viewModel.uiState.value.showOverlay)
        assertTrue(harness.viewModel.uiState.value.isStatusBarVisible)
        assertTrue(harness.viewModel.uiState.value.isImmersiveReader)

        harness.viewModel.readerActions.toggleFormattingSheet()
        assertTrue(harness.viewModel.uiState.value.showFormattingSheet)
        harness.viewModel.readerActions.setReaderOverlayVisible(true)
        assertTrue(harness.viewModel.uiState.value.showOverlay)
        assertTrue(harness.viewModel.uiState.value.showFormattingSheet)

        // Setting false hides overlay, status bar, and clears formatting sheet / confirm action
        harness.viewModel.readerActions.requestConfirmAction(ConfirmAction.ARCHIVE_ARTICLE)
        assertEquals(ConfirmAction.ARCHIVE_ARTICLE, harness.viewModel.uiState.value.confirmAction)
        harness.viewModel.readerActions.setReaderOverlayVisible(false)
        assertFalse(harness.viewModel.uiState.value.showOverlay)
        assertFalse(harness.viewModel.uiState.value.isStatusBarVisible)
        assertFalse(harness.viewModel.uiState.value.showFormattingSheet)
        assertEquals(ConfirmAction.NONE, harness.viewModel.uiState.value.confirmAction)
    }

    @Test
    fun bookPublisherStyleOverrides_repaginateLiveAndIsolatePerBookAndArticlesStayOff() = runTest(testDispatcher) {
        assertEquals("All", PublisherStyleOptions.ALL_ON.summaryLabel())
        assertEquals("7/8", PublisherStyleOptions.DEFAULT.summaryLabel())
        assertEquals("Off", PublisherStyleOptions.ALL_OFF.summaryLabel())
        assertEquals("5/8", PublisherStyleOptions(firstLineIndent = false, alignment = false).summaryLabel())
        assertTrue(PublisherStyleOptions.DEFAULT.imageSizing)
        assertFalse(PublisherStyleOptions.ALL_OFF.imageSizing)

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
        harness.viewModel.readerActions.paginateReaderViewport(480, 800, 1.5f, 1.5f, 84)
        advanceUntilIdle()
        assertEquals(PublisherStyleOptions.DEFAULT, harness.viewModel.uiState.value.formatting.publisherStyles)
        assertFalse(harness.viewModel.uiState.value.hasActiveBookStyleOverride)
        val initialPaginatedA = harness.viewModel.uiState.value.paginatedDocument

        // Override Book A -> live repagination + flag set
        val overrideA = PublisherStyleOptions(firstLineIndent = false, textSizing = false, imageSizing = false)
        harness.viewModel.appearanceActions.setActiveBookPublisherStyles(overrideA)
        advanceUntilIdle()
        assertEquals(overrideA, harness.viewModel.uiState.value.formatting.publisherStyles)
        assertTrue(harness.viewModel.uiState.value.hasActiveBookStyleOverride)
        assertFalse(harness.viewModel.uiState.value.paginatedDocument === initialPaginatedA)

        // Changing size, justification, and reading font preserves Book A's override
        harness.viewModel.appearanceActions.setFontSizeSp(22)
        harness.viewModel.appearanceActions.setJustified(true)
        harness.viewModel.appearanceActions.setReadingFontSelection(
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
        harness.viewModel.readerActions.paginateReaderViewport(480, 800, 1.5f, 1.5f, 84)
        advanceUntilIdle()
        assertEquals(PublisherStyleOptions.DEFAULT, harness.viewModel.uiState.value.formatting.publisherStyles)
        assertFalse(harness.viewModel.uiState.value.hasActiveBookStyleOverride)

        // Re-open Book A -> override persisted and restored
        harness.viewModel.openDocument(bookA)
        advanceUntilIdle()
        harness.viewModel.readerActions.paginateReaderViewport(480, 800, 1.5f, 1.5f, 84)
        advanceUntilIdle()
        assertEquals(overrideA, harness.viewModel.uiState.value.formatting.publisherStyles)
        assertFalse(harness.viewModel.uiState.value.formatting.publisherStyles.imageSizing)
        assertTrue(harness.viewModel.uiState.value.hasActiveBookStyleOverride)

        // Reset Book A -> restores default
        harness.viewModel.appearanceActions.resetActiveBookPublisherStyles()
        advanceUntilIdle()
        assertEquals(PublisherStyleOptions.DEFAULT, harness.viewModel.uiState.value.formatting.publisherStyles)
        assertTrue(harness.viewModel.uiState.value.formatting.publisherStyles.imageSizing)
        assertFalse(harness.viewModel.uiState.value.hasActiveBookStyleOverride)

        // Open Article C -> ALL_OFF and mutators are ignored
        harness.viewModel.openDocument(articleC)
        advanceUntilIdle()
        harness.viewModel.readerActions.paginateReaderViewport(480, 800, 1.5f, 1.5f, 84)
        advanceUntilIdle()
        assertEquals(PublisherStyleOptions.ALL_OFF, harness.viewModel.uiState.value.formatting.publisherStyles)
        assertFalse(harness.viewModel.uiState.value.formatting.publisherStyles.imageSizing)
        harness.viewModel.appearanceActions.setActiveBookPublisherStyles(PublisherStyleOptions.DEFAULT)
        advanceUntilIdle()
        assertEquals(PublisherStyleOptions.ALL_OFF, harness.viewModel.uiState.value.formatting.publisherStyles)
        assertFalse(harness.viewModel.uiState.value.formatting.publisherStyles.imageSizing)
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
        harness.viewModel.readerActions.paginateReaderViewport(480, 700, 1.5f, 1.5f, 84)
        advanceUntilIdle()

        val initialState = harness.viewModel.uiState.value
        val paginated = initialState.paginatedDocument!!
        assertTrue(paginated.pageCount >= 2)
        val fnDef = initialState.parsedDocument!!.footnotes.getValue("fn1")
        assertNotNull(fnDef.targetBlockIndex)
        val initialProgress = initialState.anchoredProgress

        // 1. Open footnote pauses reading pace tracker and Volume keys step multi-page footnotes
        clockMs += 1_000L
        harness.viewModel.readerActions.openFootnote("fn1")
        assertEquals("fn1", harness.viewModel.uiState.value.activeFootnote?.id)
        harness.viewModel.readerActions.setActiveFootnoteTotalPages(2)
        assertTrue(harness.viewModel.onVolumeDownPressed())
        assertEquals(1, harness.viewModel.uiState.value.activeFootnotePage)
        assertTrue(harness.viewModel.onVolumeUpPressed())
        assertEquals(0, harness.viewModel.uiState.value.activeFootnotePage)

        clockMs += 60_000L // Paused while footnote box is visible
        harness.viewModel.readerActions.setActiveFootnoteTotalPages(1)
        assertTrue(harness.viewModel.onVolumeDownPressed()) // Single-page footnote dismisses on Volume press
        assertNull(harness.viewModel.uiState.value.activeFootnoteId)

        clockMs += 1_000L // Total active dwell = 2s < MIN_DWELL_MS (2.5s), pace unchanged
        harness.viewModel.readerActions.nextReaderPage()
        advanceUntilIdle()
        assertEquals(ReadingPaceTracker.DEFAULT_CHARS_PER_MINUTE, harness.viewModel.uiState.value.readingCharsPerMinute, 0.01f)
        harness.viewModel.readerActions.prevReaderPage()
        advanceUntilIdle()
        assertEquals(0, harness.viewModel.uiState.value.currentReaderPage)

        // 2. Back button dismisses active footnote first without leaving Reader
        harness.viewModel.readerActions.openFootnote("fn1")
        assertNotNull(harness.viewModel.uiState.value.activeFootnoteId)
        harness.viewModel.navigateBack()
        assertNull(harness.viewModel.uiState.value.activeFootnoteId)
        assertEquals(AppRoute.Reader("fn_art_1"), harness.viewModel.uiState.value.route)

        // 3. Go to note jumps to target page, preserves progress, sets return anchor, and Back returns to origin
        val preJumpProgress = harness.viewModel.uiState.value.anchoredProgress
        harness.viewModel.readerActions.openFootnote("fn1")
        harness.viewModel.readerActions.jumpToActiveFootnote()
        advanceUntilIdle()
        val jumpedState = harness.viewModel.uiState.value
        assertNull(jumpedState.activeFootnoteId)
        assertTrue(jumpedState.currentReaderPage > 0)
        assertEquals(preJumpProgress, jumpedState.anchoredProgress, 0.0001f)
        assertEquals(1, jumpedState.footnoteReturnAnchor?.sourcePageNumber)
        assertEquals(0, jumpedState.footnoteReturnAnchor?.charOffset)

        // Page navigation while return anchor is active still preserves pre-jump reading progress
        if (jumpedState.currentReaderPage > 1) {
            harness.viewModel.readerActions.prevReaderPage()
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
        harness.viewModel.readerActions.paginateReaderViewport(480, 700, 1.5f, 1.5f, 84)
        advanceUntilIdle()

        val fnId = "oebps/xhtml/notes.xhtml#n1"
        val noteBlockIdx = harness.viewModel.uiState.value.parsedDocument!!.footnotes.getValue(fnId).targetBlockIndex!!
        val noteBlock = harness.viewModel.uiState.value.parsedDocument!!.blocks[noteBlockIdx] as com.epod.reader.engine.model.DocBlock.ListItem
        val backlink = noteBlock.text.backlinks.single()

        // Jump to note on WTR book suppresses automatic WTR -> Reading promotion
        harness.viewModel.readerActions.openFootnote(fnId)
        harness.viewModel.readerActions.jumpToActiveFootnote()
        advanceUntilIdle()
        assertTrue(harness.viewModel.uiState.value.currentReaderPage > 0)
        assertEquals(BookStatus.WANT_TO_READ, harness.viewModel.uiState.value.activeDoc?.resolvedBookStatus)
        assertNotNull(harness.viewModel.uiState.value.footnoteReturnAnchor)

        // Tapping Stay (dismissFootnoteReturnAnchor) commits current page progress
        harness.viewModel.readerActions.dismissFootnoteReturnAnchor()
        assertNull(harness.viewModel.uiState.value.footnoteReturnAnchor)
        assertTrue(harness.viewModel.uiState.value.anchoredProgress > 0f)

        // Backlink jump returns to chapter 1
        harness.viewModel.readerActions.jumpToBacklink(backlink.targetBlockIndex, backlink.targetCharOffset)
        advanceUntilIdle()
        assertEquals(0, harness.viewModel.uiState.value.currentReaderPage)
        assertNull(harness.viewModel.uiState.value.footnoteReturnAnchor)

        // Opening link action sheet while footnote is open clears activeFootnoteId
        harness.viewModel.readerActions.openFootnote(fnId)
        harness.viewModel.readerActions.openLinkActionSheet("https://example.com/book")
        assertNull(harness.viewModel.uiState.value.activeFootnoteId)
        assertEquals("https://example.com/book", harness.viewModel.uiState.value.selectedLinkUrl)
        harness.viewModel.readerActions.dismissLinkActionSheet()

        // Continuous scroll mode sets sourcePageNumber = null on Footnote Return Anchor ("Back to text")
        harness.viewModel.appearanceActions.setNonEInkMode(true)
        harness.viewModel.appearanceActions.setReaderPaginationEnabled(false)
        advanceUntilIdle()
        harness.viewModel.readerActions.openFootnote(fnId)
        harness.viewModel.readerActions.jumpToActiveFootnote()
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
        harness.viewModel.readerActions.paginateReaderViewport(480, 720, 1.5f, 1.5f, 84)
        advanceUntilIdle()
        val singlePageCount = harness.viewModel.uiState.value.paginatedDocument!!.pageCount
        assertTrue("Expected >= 6 pages in 480x720 viewport, got $singlePageCount", singlePageCount >= 6)
        assertEquals(0, harness.viewModel.uiState.value.currentReaderPage)
        assertFalse(harness.viewModel.uiState.value.showOverlay)
        assertFalse(harness.viewModel.uiState.value.isStatusBarVisible)
        assertEquals(ReadingPaceTracker.DEFAULT_CHARS_PER_MINUTE, harness.viewModel.uiState.value.readingCharsPerMinute, 0.01f)

        // 1. Long pause with overlay visible (> MAX_DWELL_MS): Volume Down advances page, minimizes overlay, and invalidates stale dwell
        clockMs += 5_000L
        harness.viewModel.readerActions.toggleReaderOverlay()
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
        harness.viewModel.readerActions.toggleReaderOverlay()
        assertTrue(harness.viewModel.uiState.value.showOverlay)
        assertTrue(harness.viewModel.onVolumeUpPressed())
        advanceUntilIdle()
        assertEquals(1, harness.viewModel.uiState.value.currentReaderPage)
        assertFalse(harness.viewModel.uiState.value.showOverlay)
        assertFalse(harness.viewModel.uiState.value.isStatusBarVisible)

        // 4. Volume Down while FormattingSheet or ConfirmAction is open consumes event without turning page or clearing sheet
        harness.viewModel.readerActions.toggleFormattingSheet()
        assertTrue(harness.viewModel.uiState.value.showOverlay)
        assertTrue(harness.viewModel.uiState.value.showFormattingSheet)
        assertTrue(harness.viewModel.onVolumeDownPressed())
        advanceUntilIdle()
        assertEquals(1, harness.viewModel.uiState.value.currentReaderPage)
        assertTrue(harness.viewModel.uiState.value.showOverlay)
        assertTrue(harness.viewModel.uiState.value.showFormattingSheet)
        harness.viewModel.readerActions.toggleFormattingSheet()

        harness.viewModel.readerActions.requestConfirmAction(ConfirmAction.ARCHIVE_ARTICLE)
        assertEquals(ConfirmAction.ARCHIVE_ARTICLE, harness.viewModel.uiState.value.confirmAction)
        assertTrue(harness.viewModel.onVolumeDownPressed())
        advanceUntilIdle()
        assertEquals(1, harness.viewModel.uiState.value.currentReaderPage)
        assertEquals(ConfirmAction.ARCHIVE_ARTICLE, harness.viewModel.uiState.value.confirmAction)
        harness.viewModel.readerActions.cancelConfirmAction()

        // Once sheet/confirm are dismissed, Volume Down resumes turning page and minimizing overlay chrome
        assertTrue(harness.viewModel.onVolumeDownPressed())
        advanceUntilIdle()
        assertEquals(2, harness.viewModel.uiState.value.currentReaderPage)
        assertFalse(harness.viewModel.uiState.value.showOverlay)
        assertFalse(harness.viewModel.uiState.value.isStatusBarVisible)

        // 5. Boundary Volume presses with overlay visible minimize overlay without navigating past ends
        harness.viewModel.readerActions.goToReaderPage(0)
        harness.viewModel.readerActions.toggleReaderOverlay()
        assertTrue(harness.viewModel.uiState.value.showOverlay)
        assertTrue(harness.viewModel.onVolumeUpPressed())
        advanceUntilIdle()
        assertEquals(0, harness.viewModel.uiState.value.currentReaderPage)
        assertFalse(harness.viewModel.uiState.value.showOverlay)
        assertFalse(harness.viewModel.uiState.value.isStatusBarVisible)

        harness.viewModel.readerActions.goToReaderPage(singlePageCount - 1)
        harness.viewModel.readerActions.toggleReaderOverlay()
        assertTrue(harness.viewModel.uiState.value.showOverlay)
        assertTrue(harness.viewModel.onVolumeDownPressed())
        advanceUntilIdle()
        assertEquals(singlePageCount - 1, harness.viewModel.uiState.value.currentReaderPage)
        assertFalse(harness.viewModel.uiState.value.showOverlay)
        assertFalse(harness.viewModel.uiState.value.isStatusBarVisible)

        // 6. Dual-pane spread mode advances/retreats spreads and minimizes overlay (including boundary presses)
        harness.viewModel.readerActions.paginateReaderViewport(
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

        harness.viewModel.readerActions.goToReaderPage(0)
        harness.viewModel.readerActions.toggleReaderOverlay()
        assertTrue(harness.viewModel.uiState.value.showOverlay)
        assertTrue(harness.viewModel.onVolumeDownPressed())
        advanceUntilIdle()
        assertEquals(2, harness.viewModel.uiState.value.currentReaderPage)
        assertFalse(harness.viewModel.uiState.value.showOverlay)
        assertFalse(harness.viewModel.uiState.value.isStatusBarVisible)

        harness.viewModel.readerActions.toggleReaderOverlay()
        assertTrue(harness.viewModel.onVolumeUpPressed())
        advanceUntilIdle()
        assertEquals(0, harness.viewModel.uiState.value.currentReaderPage)
        assertFalse(harness.viewModel.uiState.value.showOverlay)

        harness.viewModel.readerActions.toggleReaderOverlay()
        assertTrue(harness.viewModel.onVolumeUpPressed())
        assertEquals(0, harness.viewModel.uiState.value.currentReaderPage)
        assertFalse(harness.viewModel.uiState.value.showOverlay)

        val lastSpreadStart = ((dualPaginated.pageCount - 1) / 2) * 2
        harness.viewModel.readerActions.goToReaderPage(lastSpreadStart)
        harness.viewModel.readerActions.toggleReaderOverlay()
        assertTrue(harness.viewModel.onVolumeDownPressed())
        assertEquals(lastSpreadStart, harness.viewModel.uiState.value.currentReaderPage)
        assertFalse(harness.viewModel.uiState.value.showOverlay)

        // 7. Continuous-scroll page visibility tracking must keep showOverlay visible when scrolling
        harness.viewModel.appearanceActions.setNonEInkMode(true)
        harness.viewModel.appearanceActions.setReaderPaginationEnabled(false)
        harness.viewModel.readerActions.paginateReaderViewport(480, 720, 1.5f, 1.5f, 84)
        advanceUntilIdle()
        harness.viewModel.readerActions.goToReaderPage(0)
        harness.viewModel.readerActions.setReaderOverlayVisible(true)
        assertTrue(harness.viewModel.uiState.value.showOverlay)
        harness.viewModel.readerActions.onScrollReaderPageVisible(1)
        advanceUntilIdle()
        assertEquals(1, harness.viewModel.uiState.value.currentReaderPage)
        assertTrue(harness.viewModel.uiState.value.showOverlay)
        assertTrue(harness.viewModel.uiState.value.isStatusBarVisible)

        // 8. WTR book boundary Volume Up at page 0 minimizes overlay without auto-promoting WANT_TO_READ -> READING
        harness.viewModel.appearanceActions.setNonEInkMode(false)
        harness.viewModel.openDocument(wtrBook)
        advanceUntilIdle()
        harness.viewModel.readerActions.paginateReaderViewport(480, 680, 1.5f, 1.5f, 84)
        advanceUntilIdle()
        assertTrue((harness.viewModel.uiState.value.paginatedDocument?.pageCount ?: 0) >= 2)
        assertEquals(0, harness.viewModel.uiState.value.currentReaderPage)
        assertEquals(BookStatus.WANT_TO_READ, harness.documentDao.getById(wtrBook.id)!!.resolvedBookStatus)

        harness.viewModel.readerActions.toggleReaderOverlay()
        assertTrue(harness.viewModel.uiState.value.showOverlay)
        assertTrue(harness.viewModel.onVolumeUpPressed())
        advanceUntilIdle()
        assertEquals(0, harness.viewModel.uiState.value.currentReaderPage)
        assertFalse(harness.viewModel.uiState.value.showOverlay)
        assertFalse(harness.viewModel.uiState.value.isStatusBarVisible)
        assertEquals(BookStatus.WANT_TO_READ, harness.documentDao.getById(wtrBook.id)!!.resolvedBookStatus)

        // 9. Non-E-Ink AppRoute.Toc returns false for hardware volume keys so system volume works normally
        harness.viewModel.appearanceActions.setNonEInkMode(true)
        harness.viewModel.readerActions.openToc()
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
        harness.viewModel.readerActions.paginateReaderViewport(480, 680, 1.5f, 1.5f, 84)
        advanceUntilIdle()
        assertTrue((harness.viewModel.uiState.value.paginatedDocument?.pageCount ?: 0) >= 2)
        assertEquals(0, harness.viewModel.uiState.value.currentReaderPage)

        val altText = com.epod.reader.engine.model.ImageAltText(
            primary = "Hover title",
            secondary = "Visual alt description",
        )

        // 1. Volume Down dismisses activeImageAlt without advancing page
        harness.viewModel.readerActions.openImageAlt(altText)
        assertEquals(altText, harness.viewModel.uiState.value.activeImageAlt)
        assertTrue(harness.viewModel.onVolumeDownPressed())
        assertNull(harness.viewModel.uiState.value.activeImageAlt)
        assertEquals(0, harness.viewModel.uiState.value.currentReaderPage)

        // 2. Volume Up dismisses activeImageAlt without retreating page
        harness.viewModel.readerActions.goToReaderPage(1)
        advanceUntilIdle()
        assertEquals(1, harness.viewModel.uiState.value.currentReaderPage)
        harness.viewModel.readerActions.openImageAlt(altText)
        assertEquals(altText, harness.viewModel.uiState.value.activeImageAlt)
        assertTrue(harness.viewModel.onVolumeUpPressed())
        assertNull(harness.viewModel.uiState.value.activeImageAlt)
        assertEquals(1, harness.viewModel.uiState.value.currentReaderPage)

        // 3. navigateBack dismisses activeImageAlt without exiting AppRoute.Reader
        harness.viewModel.readerActions.openImageAlt(altText)
        harness.viewModel.navigateBack()
        assertNull(harness.viewModel.uiState.value.activeImageAlt)
        assertTrue(harness.viewModel.uiState.value.route is AppRoute.Reader)

        // 4. Opening link action sheet or changing page clears activeImageAlt
        harness.viewModel.readerActions.openImageAlt(altText)
        harness.viewModel.readerActions.openLinkActionSheet("https://example.com/link")
        assertNull(harness.viewModel.uiState.value.activeImageAlt)
        harness.viewModel.readerActions.dismissLinkActionSheet()

        harness.viewModel.readerActions.openImageAlt(altText)
        harness.viewModel.readerActions.goToReaderPage(0)
        advanceUntilIdle()
        assertNull(harness.viewModel.uiState.value.activeImageAlt)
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
        harness.viewModel.readerActions.paginateReaderViewport(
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
        harness.viewModel.readerActions.toggleFormattingSheet()
        assertTrue(harness.viewModel.uiState.value.showFormattingSheet)
        assertTrue(harness.viewModel.onVolumeDownPressed())
        assertEquals(0, harness.viewModel.uiState.value.currentReaderPage)
        assertTrue(harness.viewModel.uiState.value.showFormattingSheet)
        assertTrue(harness.viewModel.onVolumeUpPressed())
        assertEquals(0, harness.viewModel.uiState.value.currentReaderPage)
        harness.viewModel.readerActions.toggleFormattingSheet()

        // Confirm action open -> Volume Down/Up consumed without turning page or cancelling confirm
        harness.viewModel.readerActions.requestConfirmAction(ConfirmAction.ARCHIVE_ARTICLE)
        assertEquals(ConfirmAction.ARCHIVE_ARTICLE, harness.viewModel.uiState.value.confirmAction)
        assertTrue(harness.viewModel.onVolumeDownPressed())
        assertEquals(0, harness.viewModel.uiState.value.currentReaderPage)
        assertEquals(ConfirmAction.ARCHIVE_ARTICLE, harness.viewModel.uiState.value.confirmAction)
        assertTrue(harness.viewModel.onVolumeUpPressed())
        assertEquals(0, harness.viewModel.uiState.value.currentReaderPage)
        harness.viewModel.readerActions.cancelConfirmAction()

        // Baseline: once overlays are dismissed, Volume Down advances page
        assertTrue(harness.viewModel.onVolumeDownPressed())
        assertEquals(1, harness.viewModel.uiState.value.currentReaderPage)
    }
}
