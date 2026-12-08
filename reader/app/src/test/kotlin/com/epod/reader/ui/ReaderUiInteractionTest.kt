package com.epod.reader.ui

import android.app.Application
import android.content.Context
import android.graphics.Bitmap
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.widthIn
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.click
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.hasScrollAction
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.longClick
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipeUp
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.test.core.app.ApplicationProvider
import com.epod.eink.testutil.ComponentActivityTestWatcher
import com.epod.eink.ui.font.EInkFontCatalog
import com.epod.eink.ui.font.EInkFontSelection
import com.epod.eink.ui.theme.EInkTheme
import com.epod.eink.ui.theme.NightModeSetting
import com.epod.reader.data.BookStatus
import com.epod.reader.data.DocumentKinds
import com.epod.reader.data.DocumentLocations
import com.epod.reader.data.ReaderDocumentEntity
import com.epod.reader.engine.AndroidStaticLayoutMeasurer
import com.epod.reader.engine.DocBlock
import com.epod.reader.engine.ImageAltText
import com.epod.reader.engine.PageLayoutEngine
import com.epod.reader.engine.PaginatedDocument
import com.epod.reader.engine.ParsedDocument
import com.epod.reader.engine.ReaderFooterMetricMode
import com.epod.reader.engine.ReaderFormatting
import com.epod.reader.engine.RenderedPage
import com.epod.reader.engine.RichText
import com.epod.reader.engine.TableCell
import com.epod.reader.engine.TableColumnAlign
import com.epod.reader.engine.TableRow
import com.epod.reader.ui.screens.BookDetailsSheet
import com.epod.reader.ui.screens.FinalPageInlineActionBar
import com.epod.reader.ui.screens.ReaderBottomStatusStrip
import com.epod.reader.ui.screens.ReaderFootnoteReturnPill
import com.epod.reader.ui.screens.ReaderImageAltBox
import com.epod.reader.ui.screens.ReaderScreen
import com.epod.reader.ui.screens.ReaderTableViewerSheet
import com.epod.reader.ui.screens.ReaderTopOverlayBar
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w320dp-h533dp-hdpi", application = Application::class)
class ReaderUiInteractionTest {

    @get:Rule
    val composeRule = createAndroidComposeRule<ComponentActivity>()

    @Test
    fun `ReaderFootnoteReturnPill preserves divider and close button at 140pct and 200pct font scales`() {
        var returnClicks = 0
        var dismissClicks = 0
        var uiFontScalePercent by mutableIntStateOf(140)
        var systemFontScale by mutableFloatStateOf(1.0f)

        composeRule.setContent {
            val baseDensity = LocalDensity.current
            CompositionLocalProvider(
                LocalDensity provides Density(baseDensity.density, fontScale = systemFontScale),
            ) {
                EInkTheme(nightMode = false, uiFontScalePercent = uiFontScalePercent) {
                    Box(modifier = Modifier.fillMaxSize()) {
                        ReaderFootnoteReturnPill(
                            returnAnchor = ReaderReturnAnchor(charOffset = 42, sourcePageNumber = 123456),
                            onReturnToText = { returnClicks++ },
                            onDismissReturn = { dismissClicks++ },
                        )
                    }
                }
            }
        }

        // 140% UI font scale
        val closeNode = composeRule.onNodeWithContentDescription("Stay at note")
        closeNode.assertIsDisplayed()
        val closeBounds140 = closeNode.getUnclippedBoundsInRoot()
        assertTrue(
            "Expected >=33.dp close button width at 140%, got ${closeBounds140.right - closeBounds140.left}",
            (closeBounds140.right - closeBounds140.left) >= 33.dp,
        )
        assertTrue("Expected pill to respect 280dp max width at 140%", closeBounds140.right <= 281.dp)

        composeRule.onNodeWithContentDescription("Back to p. 123456").performClick()
        closeNode.performClick()
        assertEquals(1, returnClicks)
        assertEquals(1, dismissClicks)

        // 200% system font scale
        uiFontScalePercent = 100
        systemFontScale = 2.0f
        composeRule.waitForIdle()

        closeNode.assertIsDisplayed()
        val closeBounds200 = closeNode.getUnclippedBoundsInRoot()
        assertTrue(
            "Expected >=33.dp close button width at 200%, got ${closeBounds200.right - closeBounds200.left}",
            (closeBounds200.right - closeBounds200.left) >= 33.dp,
        )
        assertTrue("Expected pill to respect 280dp max width at 200%", closeBounds200.right <= 281.dp)
        closeNode.performClick()
        assertEquals(2, dismissClicks)
    }

    @Test
    fun `BookDetailsSheet stacks status and download buttons vertically on Kompakt at 140pct font scale`() {
        var selectedStatus by mutableStateOf(BookStatus.READING)
        var removedCount = 0

        val book = ReaderDocumentEntity(
            id = "b1",
            kind = DocumentKinds.BOOK,
            location = DocumentLocations.LATER,
            shelf = "currently_reading",
            title = "Leviathan Wakes",
            author = "James S. A. Corey",
            isDownloaded = true,
        )

        composeRule.setContent {
            EInkTheme(nightMode = false, uiFontScalePercent = 140) {
                BookDetailsSheet(
                    book = book,
                    isDownloading = false,
                    onSetStatus = { _, s -> selectedStatus = s },
                    onToggleFavorite = {},
                    onOpenBook = {},
                    onDownloadBook = {},
                    onRemoveDownload = { removedCount++ },
                    onDismiss = {},
                )
            }
        }

        val dnfNode = composeRule.onNodeWithText("Did Not Finish")
        val finishedNode = composeRule.onNodeWithText("Finished")
        val openNode = composeRule.onNodeWithText("Open Book")
        val removeNode = composeRule.onNodeWithText("Remove Download")

        dnfNode.assertIsDisplayed()
        removeNode.assertIsDisplayed()

        // Stacked buttons span full sheet inner width (~296dp on 320dp Kompakt) and stack vertically
        val finishedBounds = finishedNode.getUnclippedBoundsInRoot()
        val dnfBounds = dnfNode.getUnclippedBoundsInRoot()
        val openBounds = openNode.getUnclippedBoundsInRoot()
        val removeBounds = removeNode.getUnclippedBoundsInRoot()

        assertTrue("Expected Finished button to span full width", (finishedBounds.right - finishedBounds.left) >= 240.dp)
        assertTrue("Expected DNF button below Finished", dnfBounds.top >= finishedBounds.bottom)
        assertTrue("Expected Remove Download below Open Book", removeBounds.top >= openBounds.bottom)

        dnfNode.performClick()
        removeNode.performClick()
        assertEquals(BookStatus.DID_NOT_FINISH, selectedStatus)
        assertEquals(1, removedCount)
    }

    @Test
    fun `ReaderTopOverlayBar Aa button expands cleanly without clipping at 140pct font scale`() {
        var toggleFormattingCount = 0

        composeRule.setContent {
            EInkTheme(nightMode = false, uiFontScalePercent = 140) {
                ReaderTopOverlayBar(
                    doc = ReaderDocumentEntity(
                        id = "a1",
                        kind = DocumentKinds.ARTICLE,
                        location = DocumentLocations.LATER,
                        title = "Sample Article",
                    ),
                    hasToc = true,
                    showFormattingSheet = false,
                    confirmAction = ConfirmAction.NONE,
                    onBack = {},
                    onToggleFormatting = { toggleFormattingCount++ },
                )
            }
        }

        val aaButton = composeRule.onNodeWithContentDescription("Formatting options")
        aaButton.assertIsDisplayed()
        val bounds = aaButton.getUnclippedBoundsInRoot()
        assertTrue((bounds.right - bounds.left) >= 36.dp)
        assertTrue((bounds.bottom - bounds.top) >= 36.dp)
        aaButton.performClick()
        assertEquals(1, toggleFormattingCount)
    }

    @Test
    fun `ReaderTableViewerSheet tonal Pinned toggle and pager controls respond interactively`() {
        var pinFirstColumn by mutableStateOf(true)
        var colPage by mutableIntStateOf(0)
        var dismissed = 0

        val wideTable = DocBlock.TableBlock(
            caption = RichText.plain("Benchmark Matrix"),
            columnCount = 5,
            columnAlignments = List(5) { TableColumnAlign.START },
            hasExplicitHeader = true,
            rows = listOf(
                TableRow(
                    isHeaderRow = true,
                    cells = listOf("Name", "C1", "C2", "C3", "C4").map { TableCell(RichText.plain(it), isHeader = true) },
                ),
                TableRow(
                    cells = listOf("Row1", "10", "20", "30", "40").map { TableCell(RichText.plain(it)) },
                ),
            ),
        )

        composeRule.setContent {
            EInkTheme(nightMode = true, nonEInkMode = true) {
                val density = LocalDensity.current
                ReaderTableViewerSheet(
                    table = wideTable,
                    titleLabel = "Benchmark Matrix",
                    colPage = colPage,
                    rowPage = 0,
                    pinFirstColumn = pinFirstColumn,
                    nonEInkMode = true,
                    formatting = ReaderFormatting(),
                    userFonts = emptyList(),
                    horizontalCutoutInset = 0.dp,
                    canOpenExternalUrls = true,
                    allowLinkActionSheetWithoutBrowser = true,
                    onColPageChange = { colPage = it },
                    onRowPageChange = {},
                    onTogglePinFirstColumn = { pinFirstColumn = !pinFirstColumn },
                    onReportPageBounds = { _, _ -> },
                    onOpenFootnote = {},
                    onJumpToBacklink = { _, _ -> },
                    onOpenLink = {},
                    onDismiss = { dismissed++ },
                )
            }
        }

        composeRule.onNodeWithText("Pinned").assertIsDisplayed().performClick()
        assertEquals(false, pinFirstColumn)
        composeRule.onNodeWithText("Pin 1").assertIsDisplayed()

        composeRule.onNodeWithContentDescription("Close table viewer").performClick()
        assertEquals(1, dismissed)
    }

    @Test
    fun `ReaderTopOverlayBar exposes Share and Save to Later without Open in browser or Fetch full article`() {
        var shareClicks = 0
        var saveToLaterClicks = 0

        composeRule.setContent {
            EInkTheme(nightMode = false) {
                ReaderTopOverlayBar(
                    doc = ReaderDocumentEntity(
                        id = "feed_share",
                        kind = DocumentKinds.ARTICLE,
                        location = DocumentLocations.FEED,
                        title = "Feed Article",
                        sourceUrl = "https://example.com/feed",
                    ),
                    hasToc = false,
                    showFormattingSheet = false,
                    confirmAction = ConfirmAction.NONE,
                    onBack = {},
                    onSaveFeedToLater = { saveToLaterClicks++ },
                    onShare = { shareClicks++ },
                )
            }
        }

        composeRule.onNodeWithContentDescription("Open original article in browser").assertDoesNotExist()
        composeRule.onNodeWithContentDescription("Fetch full article").assertDoesNotExist()

        composeRule.onNodeWithContentDescription("Save to Later").assertIsDisplayed().performClick()
        assertEquals(1, saveToLaterClicks)

        composeRule.onNodeWithContentDescription("Share article").assertIsDisplayed().performClick()
        assertEquals(1, shareClicks)
    }

    @Test
    fun `FinalPageInlineActionBar renders inline Fetch full article above Favorite row and toggles fetching state`() {
        var isFetching by mutableStateOf(false)
        var fetchClicks = 0

        composeRule.setContent {
            EInkTheme(nightMode = false) {
                FinalPageInlineActionBar(
                    doc = ReaderDocumentEntity(
                        id = "feed_final_fetch",
                        kind = DocumentKinds.ARTICLE,
                        location = DocumentLocations.FEED,
                        title = "Feed Article",
                    ),
                    onCompleteAction = {},
                    onMarkFeedUnseen = {},
                    showFetchFullArticle = true,
                    isFetchingFullArticle = isFetching,
                    onFetchFullArticle = { fetchClicks++ },
                )
            }
        }

        val fetchButton = composeRule.onNodeWithContentDescription("Fetch full article")
        fetchButton.assertIsDisplayed().assertIsEnabled()
        composeRule.onNodeWithText("Fetch full article").assertIsDisplayed()
        val fetchBounds = fetchButton.getUnclippedBoundsInRoot()
        val favoriteBounds = composeRule.onNodeWithContentDescription("Add to favorites").getUnclippedBoundsInRoot()
        assertTrue("Expected Fetch full article above Favorite row", fetchBounds.bottom <= favoriteBounds.top)

        fetchButton.performClick()
        assertEquals(1, fetchClicks)

        isFetching = true
        composeRule.waitForIdle()
        composeRule.onNodeWithText("Fetching full article…").assertIsDisplayed()
        composeRule.onNodeWithContentDescription("Fetch full article").assertIsNotEnabled()
    }

    @Test
    fun `ReaderScreen long-press on image opens alt text popup while single-tap does not, and closes on Close or Back`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val engine = PageLayoutEngine(AndroidStaticLayoutMeasurer(context))
        val docEntity = ReaderDocumentEntity(
            id = "img-alt-paginated",
            kind = DocumentKinds.ARTICLE,
            location = DocumentLocations.LATER,
            title = "Image Alt Test",
        )
        val parsed = ParsedDocument.create(
            docId = docEntity.id,
            title = docEntity.title,
            author = "Author",
            blocks = listOf(
                DocBlock.ImageBlock(
                    src = "https://img.example.com/comic.png",
                    alt = "Comic visual description",
                    title = "Comic hover punchline",
                    localPath = "/mem/comic.png",
                    intrinsicWidth = 400,
                    intrinsicHeight = 360,
                ),
            ),
        )
        var paginated by mutableStateOf<PaginatedDocument?>(null)
        var overlayToggleCount = 0
        var nonEInkMode by mutableStateOf(false)
        val formatting = ReaderFormatting(fontSizeSp = 18)

        composeRule.setContent {
            EInkTheme(nightMode = false, nonEInkMode = nonEInkMode) {
                ReaderScreen(
                    doc = docEntity,
                    parsedDocument = parsed,
                    paginatedDocument = paginated,
                    currentPage = 0,
                    formatting = formatting,
                    footerMetricMode = ReaderFooterMetricMode.TIME_LEFT_IN_BOOK,
                    nightModeSetting = NightModeSetting.OFF,
                    nonEInkMode = nonEInkMode,
                    paginationEnabled = !nonEInkMode,
                    isDownloading = false,
                    isLoading = false,
                    loadError = null,
                    showOverlay = false,
                    showFormattingSheet = false,
                    confirmAction = ConfirmAction.NONE,
                    onViewportMeasured = { w, h, d, sd, footerReserve, cutouts ->
                        paginated = engine.paginate(
                            doc = parsed,
                            viewportWidthPx = w,
                            viewportHeightPx = h,
                            formatting = formatting,
                            density = d,
                            scaledDensity = sd,
                            finalPageFooterReservePx = footerReserve,
                            cutoutInsets = cutouts,
                            dualPane = false,
                        )
                    },
                    onPrevPage = {},
                    onNextPage = {},
                    onToggleOverlay = { overlayToggleCount++ },
                    onBack = {},
                    onOpenToc = {},
                    onToggleFormattingSheet = {},
                    onRequestConfirmAction = {},
                    onConfirmPendingAction = {},
                    onCancelConfirmAction = {},
                    onRetryLoad = {},
                    onSetFontSizeSp = {},
                    onSetLineHeightMultiplier = {},
                    onSetHorizontalMarginDp = {},
                    onSetVerticalMarginDp = {},
                    onSetJustified = {},
                    onSetNightModeSetting = {},
                    onCycleFooterMetricMode = {},
                    peekInlineImageBitmap = { Bitmap.createBitmap(8, 8, Bitmap.Config.RGB_565) },
                    loadInlineImageBitmap = { null },
                )
            }
        }

        composeRule.waitForIdle()
        val slice = paginated!!.pages[0].items.filterIsInstance<com.epod.reader.engine.PageSlice.ImageSlice>().single()
        val imgCenterX = slice.xPx + slice.widthPx * 0.5f
        val imgCenterY = slice.yPx + slice.heightPx * 0.5f

        // 1. Single-tap on center of image toggles overlay (does NOT open alt text popup)
        composeRule.onRoot().performTouchInput {
            click(androidx.compose.ui.geometry.Offset(imgCenterX, imgCenterY))
        }
        composeRule.waitForIdle()
        assertEquals(1, overlayToggleCount)
        composeRule.onNodeWithText("Alt text").assertDoesNotExist()

        // 2. Long-press on image opens alt text popup with primary (title) and secondary (alt)
        composeRule.onRoot().performTouchInput {
            longClick(androidx.compose.ui.geometry.Offset(imgCenterX, imgCenterY))
        }
        composeRule.waitForIdle()
        composeRule.onNodeWithText("Alt text").assertIsDisplayed()
        composeRule.onNodeWithText("Comic hover punchline").assertIsDisplayed()
        composeRule.onNodeWithText("Comic visual description").assertIsDisplayed()

        // 3. Close button dismisses popup
        composeRule.onNodeWithContentDescription("Close alt text").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithText("Alt text").assertDoesNotExist()

        // 4. Long-press again, then BackHandler dismisses popup
        composeRule.onRoot().performTouchInput {
            longClick(androidx.compose.ui.geometry.Offset(imgCenterX, imgCenterY))
        }
        composeRule.waitForIdle()
        composeRule.onNodeWithText("Alt text").assertIsDisplayed()
        composeRule.runOnUiThread {
            composeRule.activity.onBackPressedDispatcher.onBackPressed()
        }
        composeRule.waitForIdle()
        composeRule.onNodeWithText("Alt text").assertDoesNotExist()

        // 5. Scrollable mode (Non-E-Ink) also opens alt text popup on long-press
        nonEInkMode = true
        composeRule.waitForIdle()
        composeRule.onRoot().performTouchInput {
            longClick(androidx.compose.ui.geometry.Offset(imgCenterX, imgCenterY))
        }
        composeRule.waitForIdle()
        composeRule.onNodeWithText("Alt text").assertIsDisplayed()
        composeRule.onNodeWithText("Comic hover punchline").assertIsDisplayed()
    }

    @Test
    fun `ReaderImageAltBox isolates reading scale from uiFontScalePercent, consumes inside taps, scrolls long text, and dismisses on scrim tap`() {
        var dismissed = 0
        val longPrimary = (1..30).joinToString("\n") { idx ->
            "Line $idx explaining a subtle detail inside the comic panel."
        } + "\nEND_MARKER"

        composeRule.setContent {
            EInkTheme(nightMode = false, uiFontScalePercent = 140) {
                ReaderImageAltBox(
                    imageAlt = ImageAltText(
                        primary = longPrimary,
                        secondary = "Secondary alt text",
                    ),
                    formatting = ReaderFormatting(fontSizeSp = 18),
                    readingFontSelection = EInkFontSelection(EInkFontCatalog.DEFAULT_READING_FONT_ID),
                    userFonts = emptyList(),
                    onDismiss = { dismissed++ },
                )
            }
        }

        composeRule.onNodeWithText("Alt text").assertIsDisplayed()
        composeRule.onNodeWithText("Secondary alt text", useUnmergedTree = true).assertExists()

        // 1. Tapping inside the card body does NOT dismiss
        composeRule.onNodeWithText("Alt text").performClick()
        composeRule.waitForIdle()
        assertEquals(0, dismissed)

        // 2. Long alt text scrolls vertically inside the body
        val scrollableNode = composeRule.onNode(hasScrollAction())
        val initialRange = scrollableNode.fetchSemanticsNode()
            .config[SemanticsProperties.VerticalScrollAxisRange]
        assertTrue("Expected scrollable maxValue > 0, got ${initialRange.maxValue()}", initialRange.maxValue() > 0f)
        assertEquals(0f, initialRange.value(), 0.01f)
        scrollableNode.performTouchInput { swipeUp() }
        composeRule.waitForIdle()
        val afterScroll = scrollableNode.fetchSemanticsNode()
            .config[SemanticsProperties.VerticalScrollAxisRange]
            .value()
        assertTrue("Expected vertical scroll > 0 on long alt text, got $afterScroll", afterScroll > 0f)
        composeRule.onNodeWithText("Secondary alt text").assertIsDisplayed()

        // 3. Tapping the outside scrim area (top of root, above card) dismisses the box
        composeRule.onRoot().performTouchInput {
            click(androidx.compose.ui.geometry.Offset(centerX, 20f))
        }
        composeRule.waitForIdle()
        assertEquals(1, dismissed)
    }

    @Test
    fun `ReaderBottomStatusStrip compact book shows chapter on left, hides clock, and routes left vs right taps`() {
        val book = ReaderDocumentEntity(
            id = "book_compact",
            kind = DocumentKinds.BOOK,
            location = DocumentLocations.LATER,
            title = "Moby-Dick",
        )
        val paginated = PaginatedDocument(
            docId = book.id,
            totalChars = 2000,
            pages = listOf(
                RenderedPage(
                    pageIndex = 0,
                    items = emptyList(),
                    startCharOffset = 0,
                    endCharOffset = 1000,
                    contentBottomPx = 100,
                    activeChapterTitle = "Chapter 1: Loomings",
                    isFinalPage = false,
                ),
                RenderedPage(
                    pageIndex = 1,
                    items = emptyList(),
                    startCharOffset = 1000,
                    endCharOffset = 2000,
                    contentBottomPx = 100,
                    activeChapterTitle = "Chapter 1: Loomings",
                    isFinalPage = true,
                ),
            ),
            chapterStartPages = listOf(0),
        )
        var toggleCalls = 0
        var cycleCalls = 0

        composeRule.setContent {
            EInkTheme(nightMode = false) {
                ReaderBottomStatusStrip(
                    doc = book,
                    paginatedDocument = paginated,
                    currentPage = 0,
                    footerMetricMode = ReaderFooterMetricMode.PAGES_LEFT_IN_BOOK,
                    readingCharsPerMinute = 1000f,
                    statusClockBatteryLabel = "9:42 AM · 87%",
                    compactBookFooterShowClock = false,
                    onToggleCompactBookFooterShowClock = { toggleCalls++ },
                    onCycleMode = { cycleCalls++ },
                )
            }
        }

        val chapterNode = composeRule.onNodeWithText("Chapter 1: Loomings")
        chapterNode.assertIsDisplayed()
        composeRule.onNodeWithText("9:42 AM · 87%").assertDoesNotExist()
        val metricNode = composeRule.onNodeWithText("1/2 in book")
        metricNode.assertIsDisplayed()

        chapterNode.performClick()
        assertEquals(1, toggleCalls)
        assertEquals(0, cycleCalls)

        metricNode.performClick()
        assertEquals(1, toggleCalls)
        assertEquals(1, cycleCalls)
    }

    @Test
    fun `ReaderBottomStatusStrip compact book with showClock true displays clock on left and routes taps`() {
        val book = ReaderDocumentEntity(
            id = "book_compact_clock",
            kind = DocumentKinds.BOOK,
            location = DocumentLocations.LATER,
            title = "Moby-Dick",
        )
        val paginated = PaginatedDocument(
            docId = book.id,
            totalChars = 2000,
            pages = listOf(
                RenderedPage(
                    pageIndex = 0,
                    items = emptyList(),
                    startCharOffset = 0,
                    endCharOffset = 1000,
                    contentBottomPx = 100,
                    activeChapterTitle = "Chapter 1: Loomings",
                    isFinalPage = false,
                ),
                RenderedPage(
                    pageIndex = 1,
                    items = emptyList(),
                    startCharOffset = 1000,
                    endCharOffset = 2000,
                    contentBottomPx = 100,
                    activeChapterTitle = "Chapter 1: Loomings",
                    isFinalPage = true,
                ),
            ),
            chapterStartPages = listOf(0),
        )
        var toggleCalls = 0
        var cycleCalls = 0

        composeRule.setContent {
            EInkTheme(nightMode = false) {
                ReaderBottomStatusStrip(
                    doc = book,
                    paginatedDocument = paginated,
                    currentPage = 0,
                    footerMetricMode = ReaderFooterMetricMode.PAGES_LEFT_IN_BOOK,
                    readingCharsPerMinute = 1000f,
                    statusClockBatteryLabel = "9:42 AM · 87%",
                    compactBookFooterShowClock = true,
                    onToggleCompactBookFooterShowClock = { toggleCalls++ },
                    onCycleMode = { cycleCalls++ },
                )
            }
        }

        val clockNode = composeRule.onNodeWithText("9:42 AM · 87%")
        clockNode.assertIsDisplayed()
        composeRule.onNodeWithText("Chapter 1: Loomings").assertDoesNotExist()
        val metricNode = composeRule.onNodeWithText("1/2 in book")
        metricNode.assertIsDisplayed()

        clockNode.performClick()
        assertEquals(1, toggleCalls)
        assertEquals(0, cycleCalls)

        metricNode.performClick()
        assertEquals(1, toggleCalls)
        assertEquals(1, cycleCalls)
    }

    @Test
    fun `ReaderBottomStatusStrip compact book with blank chapter falls back to clock and full-bar cycle tap`() {
        val book = ReaderDocumentEntity(
            id = "book_cover",
            kind = DocumentKinds.BOOK,
            location = DocumentLocations.LATER,
            title = "Moby-Dick",
        )
        val paginated = PaginatedDocument(
            docId = book.id,
            totalChars = 2000,
            pages = listOf(
                RenderedPage(
                    pageIndex = 0,
                    items = emptyList(),
                    startCharOffset = 0,
                    endCharOffset = 1000,
                    contentBottomPx = 100,
                    activeChapterTitle = null,
                    isFinalPage = false,
                ),
            ),
        )
        var toggleCalls = 0
        var cycleCalls = 0

        composeRule.setContent {
            EInkTheme(nightMode = false) {
                ReaderBottomStatusStrip(
                    doc = book,
                    paginatedDocument = paginated,
                    currentPage = 0,
                    footerMetricMode = ReaderFooterMetricMode.PAGES_LEFT_IN_BOOK,
                    readingCharsPerMinute = 1000f,
                    statusClockBatteryLabel = "9:42 AM · 87%",
                    compactBookFooterShowClock = false,
                    onToggleCompactBookFooterShowClock = { toggleCalls++ },
                    onCycleMode = { cycleCalls++ },
                )
            }
        }

        composeRule.onNodeWithText("9:42 AM · 87%").assertIsDisplayed().performClick()
        assertEquals(0, toggleCalls)
        assertEquals(1, cycleCalls)

        composeRule.onNodeWithText("1/1 in book").assertIsDisplayed().performClick()
        assertEquals(0, toggleCalls)
        assertEquals(2, cycleCalls)
    }

    @Test
    @Config(qualifiers = "w520dp-h800dp-hdpi")
    fun `ReaderBottomStatusStrip wide book renders clock, centered chapter, and metric with cycle tap`() {
        val book = ReaderDocumentEntity(
            id = "book_wide",
            kind = DocumentKinds.BOOK,
            location = DocumentLocations.LATER,
            title = "Moby-Dick",
        )
        val paginated = PaginatedDocument(
            docId = book.id,
            totalChars = 2000,
            pages = listOf(
                RenderedPage(
                    pageIndex = 0,
                    items = emptyList(),
                    startCharOffset = 0,
                    endCharOffset = 1000,
                    contentBottomPx = 100,
                    activeChapterTitle = "Chapter 1: Loomings",
                    isFinalPage = false,
                ),
                RenderedPage(
                    pageIndex = 1,
                    items = emptyList(),
                    startCharOffset = 1000,
                    endCharOffset = 2000,
                    contentBottomPx = 100,
                    activeChapterTitle = "Chapter 1: Loomings",
                    isFinalPage = true,
                ),
            ),
            chapterStartPages = listOf(0),
        )
        var toggleCalls = 0
        var cycleCalls = 0

        composeRule.setContent {
            EInkTheme(nightMode = false) {
                ReaderBottomStatusStrip(
                    doc = book,
                    paginatedDocument = paginated,
                    currentPage = 0,
                    footerMetricMode = ReaderFooterMetricMode.PAGES_LEFT_IN_BOOK,
                    readingCharsPerMinute = 1000f,
                    statusClockBatteryLabel = "9:42 AM · 87%",
                    compactBookFooterShowClock = false,
                    onToggleCompactBookFooterShowClock = { toggleCalls++ },
                    onCycleMode = { cycleCalls++ },
                )
            }
        }

        val clockNode = composeRule.onNodeWithText("9:42 AM · 87%", useUnmergedTree = true)
        val chapterNode = composeRule.onNodeWithText("Chapter 1: Loomings", useUnmergedTree = true)
        val metricNode = composeRule.onNodeWithText("1/2 in book", useUnmergedTree = true)

        clockNode.assertIsDisplayed()
        chapterNode.assertIsDisplayed()
        metricNode.assertIsDisplayed()

        val clockBounds = clockNode.getUnclippedBoundsInRoot()
        val chapterBounds = chapterNode.getUnclippedBoundsInRoot()
        val metricBounds = metricNode.getUnclippedBoundsInRoot()
        assertTrue("Expected chapter after clock", chapterBounds.left >= clockBounds.right)
        assertTrue("Expected metric after chapter", metricBounds.left >= chapterBounds.right)

        composeRule.onNodeWithText("Chapter 1: Loomings").performClick()
        assertEquals(0, toggleCalls)
        assertEquals(1, cycleCalls)
    }

    @Test
    fun `ReaderBottomStatusStrip compact article preserves clock and metric layout`() {
        val article = ReaderDocumentEntity(
            id = "article_compact",
            kind = DocumentKinds.ARTICLE,
            location = DocumentLocations.LATER,
            title = "Sample Article",
        )
        val paginated = PaginatedDocument(
            docId = article.id,
            totalChars = 2000,
            pages = listOf(
                RenderedPage(
                    pageIndex = 0,
                    items = emptyList(),
                    startCharOffset = 0,
                    endCharOffset = 1000,
                    contentBottomPx = 100,
                    activeChapterTitle = "Ignored Chapter",
                    isFinalPage = false,
                ),
                RenderedPage(
                    pageIndex = 1,
                    items = emptyList(),
                    startCharOffset = 1000,
                    endCharOffset = 2000,
                    contentBottomPx = 100,
                    activeChapterTitle = "Ignored Chapter",
                    isFinalPage = true,
                ),
            ),
        )
        var toggleCalls = 0
        var cycleCalls = 0

        composeRule.setContent {
            EInkTheme(nightMode = false) {
                ReaderBottomStatusStrip(
                    doc = article,
                    paginatedDocument = paginated,
                    currentPage = 0,
                    footerMetricMode = ReaderFooterMetricMode.PAGES_LEFT_IN_BOOK,
                    readingCharsPerMinute = 1000f,
                    statusClockBatteryLabel = "9:42 AM · 87%",
                    compactBookFooterShowClock = false,
                    onToggleCompactBookFooterShowClock = { toggleCalls++ },
                    onCycleMode = { cycleCalls++ },
                )
            }
        }

        composeRule.onNodeWithText("9:42 AM · 87%").assertIsDisplayed().performClick()
        composeRule.onNodeWithText("Ignored Chapter").assertDoesNotExist()
        composeRule.onNodeWithText("page 1 / 2 · 0%").assertIsDisplayed()
        assertEquals(0, toggleCalls)
        assertEquals(1, cycleCalls)
    }

    @Test
    fun `ReaderBottomStatusStrip compact book at 140pct font scale avoids overlap and starvation on long labels`() {
        val book = ReaderDocumentEntity(
            id = "book_compact_140",
            kind = DocumentKinds.BOOK,
            location = DocumentLocations.LATER,
            title = "Piranesi",
        )
        val pages = List(456) { idx ->
            RenderedPage(
                pageIndex = idx,
                items = emptyList(),
                startCharOffset = idx * 100,
                endCharOffset = (idx + 1) * 100,
                contentBottomPx = 100,
                activeChapterTitle = "The Third Northern Hall of the Statues and Tides",
                isFinalPage = idx == 455,
            )
        }
        val paginated = PaginatedDocument(
            docId = book.id,
            totalChars = 45600,
            pages = pages,
            chapterStartPages = listOf(0),
        )
        var toggleCalls = 0
        var cycleCalls = 0

        composeRule.setContent {
            EInkTheme(nightMode = false, uiFontScalePercent = 140) {
                ReaderBottomStatusStrip(
                    doc = book,
                    paginatedDocument = paginated,
                    currentPage = 122,
                    footerMetricMode = ReaderFooterMetricMode.PAGES_LEFT_IN_CHAPTER,
                    readingCharsPerMinute = 1000f,
                    statusClockBatteryLabel = "9:42 AM · 87%",
                    compactBookFooterShowClock = false,
                    onToggleCompactBookFooterShowClock = { toggleCalls++ },
                    onCycleMode = { cycleCalls++ },
                )
            }
        }

        val chapterNode = composeRule.onNodeWithText("The Third Northern Hall of the Statues and Tides")
        val metricNode = composeRule.onNodeWithText("123/456 in chapter")
        chapterNode.assertIsDisplayed()
        metricNode.assertIsDisplayed()

        val chapterBounds = chapterNode.getUnclippedBoundsInRoot()
        val metricBounds = metricNode.getUnclippedBoundsInRoot()
        assertTrue(
            "Expected >=8dp separation between chapter (${chapterBounds.right}) and metric (${metricBounds.left})",
            metricBounds.left - chapterBounds.right >= 7.5.dp,
        )
        assertTrue(
            "Expected generous chapter slot width (>=130dp), got ${chapterBounds.right - chapterBounds.left}",
            (chapterBounds.right - chapterBounds.left) >= 130.dp,
        )
        assertTrue(
            "Expected non-empty right metric width (>0dp), got ${metricBounds.right - metricBounds.left}",
            (metricBounds.right - metricBounds.left) > 0.dp,
        )
        assertTrue(
            "Expected >=28dp touch target height for chapter",
            (chapterBounds.bottom - chapterBounds.top) >= 27.5.dp,
        )
        assertTrue(
            "Expected >=28dp touch target height for metric",
            (metricBounds.bottom - metricBounds.top) >= 27.5.dp,
        )
        assertTrue("Expected metric within 320dp viewport", metricBounds.right <= 320.5.dp)

        chapterNode.performClick()
        metricNode.performClick()
        assertEquals(1, toggleCalls)
        assertEquals(1, cycleCalls)
    }

    @Test
    fun `ReaderBottomStatusStrip compact book with horizontal cutout inset avoids overlap and keeps taps clickable`() {
        val book = ReaderDocumentEntity(
            id = "book_compact_cutout",
            kind = DocumentKinds.BOOK,
            location = DocumentLocations.LATER,
            title = "Moby-Dick",
        )
        val paginated = PaginatedDocument(
            docId = book.id,
            totalChars = 2000,
            pages = listOf(
                RenderedPage(
                    pageIndex = 0,
                    items = emptyList(),
                    startCharOffset = 0,
                    endCharOffset = 1000,
                    contentBottomPx = 100,
                    activeChapterTitle = "Chapter 1: Loomings and Whaling",
                    isFinalPage = false,
                ),
            ),
        )
        var toggleCalls = 0
        var cycleCalls = 0

        composeRule.setContent {
            EInkTheme(nightMode = false) {
                ReaderBottomStatusStrip(
                    doc = book,
                    paginatedDocument = paginated,
                    currentPage = 0,
                    footerMetricMode = ReaderFooterMetricMode.PAGES_LEFT_IN_BOOK,
                    readingCharsPerMinute = 1000f,
                    statusClockBatteryLabel = "9:42 AM · 87%",
                    horizontalCutoutInset = 24.dp,
                    compactBookFooterShowClock = false,
                    onToggleCompactBookFooterShowClock = { toggleCalls++ },
                    onCycleMode = { cycleCalls++ },
                )
            }
        }

        val chapterNode = composeRule.onNodeWithText("Chapter 1: Loomings and Whaling")
        val metricNode = composeRule.onNodeWithText("1/1 in book")
        chapterNode.assertIsDisplayed()
        metricNode.assertIsDisplayed()

        val chapterBounds = chapterNode.getUnclippedBoundsInRoot()
        val metricBounds = metricNode.getUnclippedBoundsInRoot()
        assertTrue("Expected left inset >= 35dp (12dp + 24dp cutout)", chapterBounds.left >= 35.dp)
        assertTrue("Expected right inset <= 285dp (320dp - 36dp)", metricBounds.right <= 285.dp)
        assertTrue("Expected no overlap with cutout inset", metricBounds.left - chapterBounds.right >= 7.5.dp)

        chapterNode.performClick()
        metricNode.performClick()
        assertEquals(1, toggleCalls)
        assertEquals(1, cycleCalls)
    }
}
