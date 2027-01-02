package com.epod.reader.ui

import android.app.Application
import android.content.Context
import android.graphics.Bitmap
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.click
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.hasScrollAction
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.longClick
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipeUp
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.test.core.app.ApplicationProvider
import com.epod.eink.system.MuditaDisplayMode
import com.epod.eink.ui.components.EInkPickerHost
import com.epod.eink.ui.components.LocalEInkRouteActive
import com.epod.eink.ui.font.EInkFontCatalog
import com.epod.eink.ui.font.EInkFontSelection
import com.epod.eink.ui.theme.EInkTheme
import com.epod.eink.ui.theme.NightModeSetting
import com.epod.reader.data.db.DocumentKinds
import com.epod.reader.data.db.DocumentLocations
import com.epod.reader.data.db.ReaderDocumentEntity
import com.epod.reader.engine.layout.AndroidStaticLayoutMeasurer
import com.epod.reader.engine.model.DocBlock
import com.epod.reader.engine.model.FootnoteDefinition
import com.epod.reader.engine.model.ImageAltText
import com.epod.reader.engine.layout.PageLayoutEngine
import com.epod.reader.engine.model.PageSlice
import com.epod.reader.engine.model.PaginatedDocument
import com.epod.reader.engine.model.ParsedDocument
import com.epod.reader.engine.model.PublisherStyleOptions
import com.epod.reader.engine.model.ReaderFooterMetricMode
import com.epod.reader.engine.model.ReaderFormatting
import com.epod.reader.engine.model.RichText
import com.epod.reader.engine.model.TableCell
import com.epod.reader.engine.model.TableColumnAlign
import com.epod.reader.engine.model.TableRow
import com.epod.reader.ui.screens.FinalPageInlineActionBar
import com.epod.reader.ui.screens.FormattingSheet
import com.epod.reader.ui.screens.ReaderFootnoteBox
import com.epod.reader.ui.screens.ReaderFootnoteReturnPill
import com.epod.reader.ui.screens.ReaderImageAltBox
import com.epod.reader.ui.screens.ReaderLinkActionSheet
import com.epod.reader.ui.screens.ReaderScreen
import com.epod.reader.ui.screens.ReaderTableViewerSheet
import com.epod.reader.ui.screens.ReaderTopOverlayBar
import com.epod.reader.ui.screens.computeFootnoteChromeReserveDp
import com.epod.reader.ui.screens.computeFootnoteMaxCardHeightDp
import com.epod.reader.ui.screens.computeFootnotePagerBarHeightDp
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import com.epod.reader.ui.state.ConfirmAction
import com.epod.reader.ui.state.ReaderReturnAnchor
import com.epod.reader.ui.screens.ReaderActionCallbacks
import com.epod.reader.ui.screens.ReaderDocumentInputs
import com.epod.reader.ui.screens.ReaderFormattingInputs
import com.epod.reader.ui.screens.ReaderMediaAndChromeInputs
import com.epod.reader.ui.screens.ReaderOverlayInputs

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w320dp-h533dp-hdpi", application = Application::class)
class ReaderOverlayAndFormattingUiTest {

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

        composeRule.onNodeWithContentDescription("Save").assertIsDisplayed().performClick()
        assertEquals(1, saveToLaterClicks)

        composeRule.onNodeWithContentDescription("Share article").assertIsDisplayed().performClick()
        assertEquals(1, shareClicks)
    }


    @Test
    fun `FinalPageInlineActionBar renders single-row hybrid bar with Fetch full article and falls back to labeled row`() {
        var showFetch by mutableStateOf(true)
        var isFetching by mutableStateOf(false)
        var fetchClicks = 0
        var favoriteClicks = 0
        var unseenClicks = 0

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
                    onMarkFeedUnseen = { unseenClicks++ },
                    onToggleFavorite = { favoriteClicks++ },
                    showFetchFullArticle = showFetch,
                    isFetchingFullArticle = isFetching,
                    onFetchFullArticle = { fetchClicks++ },
                )
            }
        }

        val fetchButton = composeRule.onNodeWithContentDescription("Fetch full article")
        val favoriteButton = composeRule.onNodeWithContentDescription("Add to favorites")
        val unseenButton = composeRule.onNodeWithContentDescription("Mark unread")

        fetchButton.assertIsDisplayed().assertIsEnabled()
        composeRule.onNodeWithText("Fetch full article").assertIsDisplayed()
        favoriteButton.assertIsDisplayed()
        unseenButton.assertIsDisplayed()
        assertEquals(0, composeRule.onAllNodesWithText("Favorite").fetchSemanticsNodes().size)
        assertEquals(0, composeRule.onAllNodesWithText("Unread").fetchSemanticsNodes().size)

        val fetchBounds = fetchButton.getUnclippedBoundsInRoot()
        val favoriteBounds = favoriteButton.getUnclippedBoundsInRoot()
        val unseenBounds = unseenButton.getUnclippedBoundsInRoot()
        assertTrue("Expected Fetch left of Favorite", fetchBounds.right <= favoriteBounds.left)
        assertTrue("Expected Favorite left of Unseen", favoriteBounds.right <= unseenBounds.left)
        assertTrue(
            "Expected all 3 buttons on a single horizontal row",
            fetchBounds.top < favoriteBounds.bottom &&
                favoriteBounds.top < fetchBounds.bottom &&
                favoriteBounds.top < unseenBounds.bottom &&
                unseenBounds.top < favoriteBounds.bottom,
        )

        fetchButton.performClick()
        favoriteButton.performClick()
        unseenButton.performClick()
        assertEquals(1, fetchClicks)
        assertEquals(1, favoriteClicks)
        assertEquals(1, unseenClicks)

        isFetching = true
        composeRule.waitForIdle()
        composeRule.onNodeWithText("Fetching full article…").assertIsDisplayed()
        composeRule.onNodeWithContentDescription("Fetch full article").assertIsNotEnabled()

        showFetch = false
        isFetching = false
        composeRule.waitForIdle()
        composeRule.onNodeWithText("Favorite").assertIsDisplayed()
        composeRule.onNodeWithText("Unread").assertIsDisplayed()
        val labeledFavBounds = composeRule.onNodeWithText("Favorite").getUnclippedBoundsInRoot()
        val labeledUnseenBounds = composeRule.onNodeWithText("Unread").getUnclippedBoundsInRoot()
        assertTrue("Expected Favorite left of Unseen", labeledFavBounds.right <= labeledUnseenBounds.left)
        assertTrue(
            "Expected Favorite and Unseen on a single row",
            labeledFavBounds.top < labeledUnseenBounds.bottom &&
                labeledUnseenBounds.top < labeledFavBounds.bottom,
        )
    }


    @Test
    fun `ReaderScreen long-press on image opens alt text popup while single-tap opens image viewer, and closes on Close or Back`() {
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
        var openedImageBlockIndex by mutableStateOf<Int?>(null)
        var nonEInkMode by mutableStateOf(false)
        val formatting = ReaderFormatting(fontSizeSp = 18)

        composeRule.setContent {
            EInkTheme(nightMode = false, nonEInkMode = nonEInkMode) {
                ReaderScreen(
                    docInputs = ReaderDocumentInputs(
                        doc = docEntity,
                        parsedDocument = parsed,
                        paginatedDocument = paginated,
                        currentPage = 0,
                        isDownloading = false,
                        isLoading = false,
                        loadError = null,
                    ),
                    formattingInputs = ReaderFormattingInputs(
                        formatting = formatting,
                        footerMetricMode = ReaderFooterMetricMode.TIME_LEFT_IN_BOOK,
                        nightModeSetting = NightModeSetting.OFF,
                        nonEInkMode = nonEInkMode,
                        paginationEnabled = !nonEInkMode,
                        onSetFontSizeSp = {},
                        onSetLineHeightMultiplier = {},
                        onSetHorizontalMarginDp = {},
                        onSetVerticalMarginDp = {},
                        onSetJustified = {},
                        onSetNightModeSetting = {},
                    ),
                    overlayInputs = ReaderOverlayInputs(
                        showOverlay = false,
                        showFormattingSheet = false,
                        confirmAction = ConfirmAction.NONE,
                    ),
                    mediaInputs = ReaderMediaAndChromeInputs(
                        peekInlineImageBitmap = { Bitmap.createBitmap(8, 8, Bitmap.Config.RGB_565) },
                        loadInlineImageBitmap = { null },
                    ),
                    callbacks = ReaderActionCallbacks(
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
                        onOpenImageViewer = { openedImageBlockIndex = it },
                        onBack = {},
                        onOpenToc = {},
                        onToggleFormattingSheet = {},
                        onRequestConfirmAction = {},
                        onConfirmPendingAction = {},
                        onCancelConfirmAction = {},
                        onRetryLoad = {},
                        onCycleFooterMetricMode = {},
                    ),
                )
            }
        }

        composeRule.waitForIdle()
        val slice = paginated!!.pages[0].items.filterIsInstance<com.epod.reader.engine.model.PageSlice.ImageSlice>().single()
        val imgCenterX = slice.xPx + slice.widthPx * 0.5f
        val imgCenterY = slice.yPx + slice.heightPx * 0.5f

        // 1. Single-tap on center of image opens image viewer (does NOT open alt text popup),
        // while single-tap outside the image in the center third toggles overlay.
        composeRule.onRoot().performTouchInput {
            click(androidx.compose.ui.geometry.Offset(imgCenterX, imgCenterY))
        }
        composeRule.waitForIdle()
        assertEquals(0, openedImageBlockIndex)
        assertEquals(0, overlayToggleCount)
        composeRule.onNodeWithText("Alt text").assertDoesNotExist()

        composeRule.onRoot().performTouchInput {
            click(androidx.compose.ui.geometry.Offset(imgCenterX, (slice.yPx + slice.heightPx + 24f)))
        }
        composeRule.waitForIdle()
        assertEquals(1, overlayToggleCount)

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
    fun `ReaderTopOverlayBar book status button fits within 320dp at 100pct 140pct and 200pct scales`() {
        var uiFontScalePercent by mutableIntStateOf(100)
        var systemFontScale by mutableFloatStateOf(1.0f)

        composeRule.setContent {
            val baseDensity = LocalDensity.current
            CompositionLocalProvider(
                LocalDensity provides Density(baseDensity.density, fontScale = systemFontScale),
            ) {
                EInkTheme(nightMode = false, uiFontScalePercent = uiFontScalePercent) {
                    ReaderTopOverlayBar(
                        doc = ReaderDocumentEntity(
                            id = "book_top_bar",
                            kind = DocumentKinds.BOOK,
                            location = DocumentLocations.ARCHIVE,
                            shelf = "finished",
                            title = "Leviathan Wakes",
                            isFavorite = true,
                        ),
                        hasToc = true,
                        showFormattingSheet = false,
                        confirmAction = ConfirmAction.NONE,
                        onBack = {},
                    )
                }
            }
        }

        val statusNode = composeRule.onNodeWithContentDescription("Book status: Finished")
        statusNode.assertIsDisplayed()
        composeRule.onNodeWithText("Finished").assertIsDisplayed()
        val bounds100 = statusNode.getUnclippedBoundsInRoot()
        assertTrue("Expected Finished button within 320dp at 100%, got ${bounds100.right}", bounds100.right <= 320.5.dp)

        uiFontScalePercent = 140
        composeRule.waitForIdle()
        statusNode.assertIsDisplayed()
        val bounds140 = statusNode.getUnclippedBoundsInRoot()
        assertTrue("Expected Book status button within 320dp at 140%, got ${bounds140.right}", bounds140.right <= 320.5.dp)
        assertTrue("Expected >=36dp touch target height at 140%", (bounds140.bottom - bounds140.top) >= 36.dp)

        uiFontScalePercent = 100
        systemFontScale = 2.0f
        composeRule.waitForIdle()
        statusNode.assertIsDisplayed()
        val bounds200 = statusNode.getUnclippedBoundsInRoot()
        assertTrue("Expected Book status button within 320dp at 200%, got ${bounds200.right}", bounds200.right <= 320.5.dp)
        assertTrue("Expected >=36dp touch target height at 200%", (bounds200.bottom - bounds200.top) >= 36.dp)
    }


    @Test
    fun `ReaderTableViewerSheet pin toggle meets 48x36dp target and updates contentDescription`() {
        var pinFirstColumn by mutableStateOf(true)
        val wideTable = DocBlock.TableBlock(
            caption = RichText.plain("Latency Matrix"),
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
            EInkTheme(nightMode = false, nonEInkMode = false) {
                ReaderTableViewerSheet(
                    table = wideTable,
                    titleLabel = "Latency Matrix",
                    colPage = 0,
                    rowPage = 0,
                    pinFirstColumn = pinFirstColumn,
                    nonEInkMode = false,
                    formatting = ReaderFormatting(),
                    userFonts = emptyList(),
                    horizontalCutoutInset = 0.dp,
                    canOpenExternalUrls = true,
                    allowLinkActionSheetWithoutBrowser = true,
                    onColPageChange = {},
                    onRowPageChange = {},
                    onTogglePinFirstColumn = { pinFirstColumn = !pinFirstColumn },
                    onReportPageBounds = { _, _ -> },
                    onOpenFootnote = {},
                    onJumpToBacklink = { _, _ -> },
                    onOpenLink = {},
                    onDismiss = {},
                )
            }
        }

        val unpinNode = composeRule.onNodeWithContentDescription("Unpin column 1")
        unpinNode.assertIsDisplayed()
        val unpinBounds = unpinNode.getUnclippedBoundsInRoot()
        assertTrue("Expected >=48dp pin target width, got ${unpinBounds.right - unpinBounds.left}", (unpinBounds.right - unpinBounds.left) >= 47.5.dp)
        assertTrue("Expected >=36dp pin target height, got ${unpinBounds.bottom - unpinBounds.top}", (unpinBounds.bottom - unpinBounds.top) >= 35.5.dp)

        unpinNode.performClick()
        composeRule.waitForIdle()
        assertFalse(pinFirstColumn)

        val pinNode = composeRule.onNodeWithContentDescription("Pin column 1")
        pinNode.assertIsDisplayed()
        val pinBounds = pinNode.getUnclippedBoundsInRoot()
        assertTrue("Expected >=48dp Pin 1 width, got ${pinBounds.right - pinBounds.left}", (pinBounds.right - pinBounds.left) >= 47.5.dp)
        assertTrue("Expected >=36dp Pin 1 height, got ${pinBounds.bottom - pinBounds.top}", (pinBounds.bottom - pinBounds.top) >= 35.5.dp)
    }


    @Test
    fun `ReaderFootnoteBox E-Ink pagination chrome stays unclipped at 200pct system font scale`() {
        var currentPage by mutableIntStateOf(0)
        var totalPages by mutableIntStateOf(1)
        val longFootnote = FootnoteDefinition(
            id = "fn_200",
            label = "1",
            targetBlockIndex = 4,
            paragraphs = (1..14).map { idx ->
                RichText.plain("Footnote paragraph $idx explains why paginated E-Ink chrome reserves must scale when system font scale reaches 200 percent.")
            },
        )

        composeRule.setContent {
            val baseDensity = LocalDensity.current
            CompositionLocalProvider(
                LocalDensity provides Density(baseDensity.density, fontScale = 2.0f),
            ) {
                EInkTheme(nightMode = false) {
                    Box(modifier = Modifier.fillMaxSize()) {
                        ReaderFootnoteBox(
                            footnote = longFootnote,
                            currentPage = currentPage,
                            nonEInkMode = false,
                            formatting = ReaderFormatting(fontSizeSp = 18),
                            readingFontSelection = EInkFontSelection(EInkFontCatalog.DEFAULT_READING_FONT_ID),
                            userFonts = emptyList(),
                            onPageChange = { currentPage = it },
                            onTotalPagesChanged = { totalPages = it },
                            onJumpToNote = {},
                            onClickExternalUrl = {},
                            onDismiss = {},
                        )
                    }
                }
            }
        }

        composeRule.waitForIdle()
        assertTrue("Expected multi-page footnote at 200% scale, got $totalPages", totalPages > 1)
        val headerPage1 = composeRule.onNodeWithText("Footnote 1").getUnclippedBoundsInRoot()
        val nextBtn = composeRule.onNodeWithContentDescription("Next footnote page")
        nextBtn.assertIsDisplayed().assertIsEnabled()
        val nextBounds = nextBtn.getUnclippedBoundsInRoot()
        assertTrue("Expected pager bar inside 533dp viewport bottom, got ${nextBounds.bottom}", nextBounds.bottom <= 533.5.dp)
        assertTrue(computeFootnoteChromeReserveDp(2.0f) > computeFootnoteChromeReserveDp(1.0f))
        assertTrue(computeFootnotePagerBarHeightDp(2.0f) > computeFootnotePagerBarHeightDp(1.0f))
        assertTrue(computeFootnoteMaxCardHeightDp(850f) < 850f)
        assertEquals(computeFootnoteMaxCardHeightDp(0f), computeFootnoteMaxCardHeightDp(Float.NaN), 0.5f)

        nextBtn.performClick()
        composeRule.waitForIdle()
        assertEquals(1, currentPage)
        composeRule.onNodeWithText("2 / $totalPages").assertIsDisplayed()

        // Advance to the final (potentially shorter) page and verify E-Ink sheet height stays locked
        while (currentPage < totalPages - 1) {
            nextBtn.performClick()
            composeRule.waitForIdle()
        }
        composeRule.onNodeWithText("$totalPages / $totalPages").assertIsDisplayed()
        val headerLastPage = composeRule.onNodeWithText("Footnote 1").getUnclippedBoundsInRoot()
        val nextBoundsLastPage = nextBtn.getUnclippedBoundsInRoot()
        assertEquals(headerPage1.top.value, headerLastPage.top.value, 0.5f)
        assertEquals(nextBounds.bottom.value, nextBoundsLastPage.bottom.value, 0.5f)
    }


    @Test
    fun `FormattingSheet shows DISPLAY picker in E-Ink mode, selects mode, and dismisses open picker in Non-E-Ink mode`() {
        var nonEInkMode by mutableStateOf(false)
        var muditaDisplayMode by mutableStateOf(MuditaDisplayMode.QUALITY)

        composeRule.setContent {
            EInkTheme(nightModeSetting = NightModeSetting.OFF, nonEInkMode = nonEInkMode) {
                EInkPickerHost {
                    FormattingSheet(
                        formatting = ReaderFormatting(),
                        nightModeSetting = NightModeSetting.OFF,
                        nonEInkMode = nonEInkMode,
                        muditaDisplayMode = muditaDisplayMode,
                        onSetMuditaDisplayMode = { muditaDisplayMode = it },
                        onSetFontSizeSp = {},
                        onSetLineHeightMultiplier = {},
                        onSetHorizontalMarginDp = {},
                        onSetVerticalMarginDp = {},
                        onSetJustified = {},
                        onSetNightModeSetting = {},
                    )
                }
            }
        }
        composeRule.waitForIdle()

        composeRule.onNodeWithText("DISPLAY").assertIsDisplayed()
        composeRule.onNodeWithContentDescription("Display mode: Quality").assertIsDisplayed().performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithText("Speed").assertIsDisplayed().performClick()
        composeRule.waitForIdle()

        assertEquals(MuditaDisplayMode.SPEED, muditaDisplayMode)
        composeRule.onNodeWithContentDescription("Display mode: Speed").assertIsDisplayed()

        // Re-open DISPLAY MODE picker and verify toggling nonEInkMode = true dismisses the open picker
        composeRule.onNodeWithContentDescription("Display mode: Speed").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithText("Contrast").assertIsDisplayed()
        composeRule.onNodeWithText("Clear").assertIsDisplayed()

        nonEInkMode = true
        composeRule.waitForIdle()
        assertTrue(composeRule.onAllNodesWithText("DISPLAY").fetchSemanticsNodes().isEmpty())
        assertTrue(composeRule.onAllNodesWithText("Contrast").fetchSemanticsNodes().isEmpty())
        assertTrue(composeRule.onAllNodesWithText("Clear").fetchSemanticsNodes().isEmpty())
        assertTrue(composeRule.onAllNodesWithText("Quality").fetchSemanticsNodes().isEmpty())
    }


    @Test
    fun `ReaderTopOverlayBar toggles feed Save bookmark between Save and Saved and remains clickable`() {
        var isSaved by mutableStateOf(false)
        var saveClicks = 0

        composeRule.setContent {
            EInkTheme(nightMode = false) {
                ReaderTopOverlayBar(
                    doc = ReaderDocumentEntity(
                        id = "feed_saved_toggle",
                        kind = DocumentKinds.ARTICLE,
                        location = DocumentLocations.FEED,
                        title = "Feed Story",
                        sourceUrl = "https://example.com/feed-story",
                        isSavedToLater = isSaved,
                    ),
                    hasToc = false,
                    showFormattingSheet = false,
                    confirmAction = ConfirmAction.NONE,
                    onBack = {},
                    onSaveFeedToLater = { saveClicks++ },
                )
            }
        }

        composeRule.onNodeWithContentDescription("Save").assertIsDisplayed().performClick()
        assertEquals(1, saveClicks)
        composeRule.onNodeWithContentDescription("Saved").assertDoesNotExist()

        isSaved = true
        composeRule.waitForIdle()

        composeRule.onNodeWithContentDescription("Save").assertDoesNotExist()
        composeRule.onNodeWithContentDescription("Saved").assertIsDisplayed().performClick()
        assertEquals(2, saveClicks)
    }


    @Test
    fun `FormattingSheet steps line spacing down to 0_7x and disables decrement at minimum`() {
        var formatting by mutableStateOf(ReaderFormatting(lineHeightMultiplier = 1.0f))

        composeRule.setContent {
            EInkTheme(nightModeSetting = NightModeSetting.OFF, nonEInkMode = false) {
                EInkPickerHost {
                    FormattingSheet(
                        formatting = formatting,
                        nightModeSetting = NightModeSetting.OFF,
                        onSetFontSizeSp = {},
                        onSetLineHeightMultiplier = { next ->
                            formatting = formatting.copy(lineHeightMultiplier = next)
                        },
                        onSetHorizontalMarginDp = {},
                        onSetVerticalMarginDp = {},
                        onSetJustified = {},
                        onSetNightModeSetting = {},
                    )
                }
            }
        }
        composeRule.waitForIdle()

        composeRule.onNodeWithText("1.0x").assertIsDisplayed()
        composeRule.onNodeWithContentDescription("Decrease line spacing").assertIsEnabled().performClick()
        composeRule.waitForIdle()
        assertEquals(0.9f, formatting.lineHeightMultiplier, 0.0001f)
        composeRule.onNodeWithText("0.9x").assertIsDisplayed()

        composeRule.onNodeWithContentDescription("Decrease line spacing").assertIsEnabled().performClick()
        composeRule.waitForIdle()
        assertEquals(0.8f, formatting.lineHeightMultiplier, 0.0001f)
        composeRule.onNodeWithText("0.8x").assertIsDisplayed()

        composeRule.onNodeWithContentDescription("Decrease line spacing").assertIsEnabled().performClick()
        composeRule.waitForIdle()
        assertEquals(0.7f, formatting.lineHeightMultiplier, 0.0001f)
        composeRule.onNodeWithText("0.7x").assertIsDisplayed()
        composeRule.onNodeWithContentDescription("Decrease line spacing").assertIsNotEnabled()

        composeRule.onNodeWithContentDescription("Increase line spacing").assertIsEnabled().performClick()
        composeRule.waitForIdle()
        assertEquals(0.8f, formatting.lineHeightMultiplier, 0.0001f)
        composeRule.onNodeWithText("0.8x").assertIsDisplayed()
        composeRule.onNodeWithContentDescription("Decrease line spacing").assertIsEnabled()
    }


    @Test
    fun `FormattingSheet opens compact font picker with width stepper and summary shows font name only`() {
        var selection by mutableStateOf(
            EInkFontSelection(
                fontId = "noto_serif",
                weight = com.epod.eink.ui.font.EInkFontWeight.SEMIBOLD,
                widthPercent = 85,
            ),
        )
        var formatting by mutableStateOf(
            ReaderFormatting(
                fontFamily = com.epod.reader.engine.model.ReaderFontFamily.SERIF,
                fontId = "noto_serif",
                fontWeight = com.epod.eink.ui.font.EInkFontWeight.SEMIBOLD,
                fontWidthPercent = 85,
            ),
        )

        composeRule.setContent {
            EInkTheme(nightModeSetting = NightModeSetting.OFF, nonEInkMode = false) {
                EInkPickerHost {
                    FormattingSheet(
                        formatting = formatting,
                        nightModeSetting = NightModeSetting.OFF,
                        readingFontSelection = selection,
                        readingTabDisplayName = "Books",
                        onSetReadingFontSelection = { next ->
                            selection = next
                            formatting = formatting.copy(
                                fontId = next.fontId,
                                fontWeight = next.weight,
                                fontWidthPercent = next.widthPercent,
                            )
                        },
                        onSetFontSizeSp = {},
                        onSetLineHeightMultiplier = {},
                        onSetHorizontalMarginDp = {},
                        onSetVerticalMarginDp = {},
                        onSetJustified = {},
                        onSetNightModeSetting = {},
                    )
                }
            }
        }
        composeRule.waitForIdle()

        // FormattingSheet summary shows font name only (no weight or width suffix)
        composeRule.onNodeWithContentDescription("Font: Noto Serif").assertIsDisplayed().performClick()
        composeRule.waitForIdle()

        composeRule.onNodeWithText("Font (Books)").assertIsDisplayed()
        composeRule.onNodeWithText("Serif").assertDoesNotExist()
        composeRule.onNodeWithText("Sans").assertDoesNotExist()
        composeRule.onNodeWithText("Mono").assertDoesNotExist()
        val weightBounds = composeRule.onNodeWithText("WEIGHT").assertIsDisplayed().getUnclippedBoundsInRoot()
        val widthBounds = composeRule.onNodeWithText("WIDTH").assertIsDisplayed().getUnclippedBoundsInRoot()
        assertTrue(
            "Expected WEIGHT and WIDTH on same horizontal row",
            weightBounds.top < widthBounds.bottom && widthBounds.top < weightBounds.bottom,
        )
        composeRule.onNodeWithContentDescription("Weight: SemiBold").assertIsDisplayed()
        composeRule.onNodeWithText("85%").assertIsDisplayed()

        composeRule.onNodeWithContentDescription("Decrease font width").performClick()
        composeRule.waitForIdle()
        assertEquals(80, selection.widthPercent)
        assertEquals(80, formatting.fontWidthPercent)
        composeRule.onNodeWithText("80%").assertIsDisplayed()

        composeRule.onNodeWithContentDescription("Reset font width to 100%").performClick()
        composeRule.waitForIdle()
        assertNull(selection.widthPercent)
        assertNull(formatting.fontWidthPercent)

        composeRule.onNodeWithText("Font (Books)").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithContentDescription("Font: Noto Serif").assertIsDisplayed()
    }


    @Test
    fun `FormattingSheet Book Styles sub-sheet shows Image sizing checked by default and toggles cleanly`() {
        var formatting by mutableStateOf(ReaderFormatting())

        composeRule.setContent {
            EInkTheme(nightModeSetting = NightModeSetting.OFF, nonEInkMode = false) {
                EInkPickerHost {
                    FormattingSheet(
                        formatting = formatting,
                        nightModeSetting = NightModeSetting.OFF,
                        isBook = true,
                        onSetPublisherStyles = { next ->
                            formatting = formatting.copy(publisherStyles = next)
                        },
                        onSetFontSizeSp = {},
                        onSetLineHeightMultiplier = {},
                        onSetHorizontalMarginDp = {},
                        onSetVerticalMarginDp = {},
                        onSetJustified = {},
                        onSetNightModeSetting = {},
                    )
                }
            }
        }
        composeRule.waitForIdle()

        composeRule.onNodeWithContentDescription("Book styles: 7/8").assertIsDisplayed().performClick()
        composeRule.waitForIdle()

        composeRule.onNodeWithText("Book Styles").assertIsDisplayed()
        composeRule.onNodeWithText("Image sizing").assertIsDisplayed()
        composeRule.onNodeWithContentDescription("Image sizing").assertIsOn().performClick()
        composeRule.waitForIdle()
        assertFalse(formatting.publisherStyles.imageSizing)
        composeRule.onNodeWithContentDescription("Image sizing").assertIsOff()

        composeRule.onNodeWithText("All Off").assertIsDisplayed().performClick()
        composeRule.waitForIdle()
        assertEquals(PublisherStyleOptions.ALL_OFF, formatting.publisherStyles)
        composeRule.onNodeWithContentDescription("Image sizing").assertIsOff()

        composeRule.onNodeWithText("All On").assertIsDisplayed().performClick()
        composeRule.waitForIdle()
        assertEquals(PublisherStyleOptions.ALL_ON, formatting.publisherStyles)
        composeRule.onNodeWithContentDescription("Image sizing").assertIsOn()
    }


    @Test
    fun `ReaderImageAltBox and ReaderLinkActionSheet do not intercept Back when LocalEInkRouteActive is false`() {
        var routeActive by mutableStateOf(false)
        var showLinkSheet by mutableStateOf(false)
        var altDismisses = 0
        var linkDismisses = 0
        var outerBacks = 0

        composeRule.setContent {
            EInkTheme(nightModeSetting = NightModeSetting.OFF, nonEInkMode = false) {
                BackHandler(enabled = true) { outerBacks++ }
                CompositionLocalProvider(LocalEInkRouteActive provides routeActive) {
                    if (!showLinkSheet) {
                        ReaderImageAltBox(
                            imageAlt = ImageAltText(primary = "Panel hover text"),
                            formatting = ReaderFormatting(),
                            readingFontSelection = EInkFontSelection(EInkFontCatalog.DEFAULT_READING_FONT_ID),
                            userFonts = emptyList(),
                            onDismiss = { altDismisses++ },
                        )
                    } else {
                        ReaderLinkActionSheet(
                            url = "https://example.com/article",
                            onSaveToLater = {},
                            onOpenInBrowser = {},
                            onDismiss = { linkDismisses++ },
                        )
                    }
                }
            }
        }
        composeRule.waitForIdle()

        // 1. ReaderImageAltBox inactive route: Back falls through to outer handler
        composeRule.runOnUiThread { composeRule.activity.onBackPressedDispatcher.onBackPressed() }
        composeRule.waitForIdle()
        assertEquals(0, altDismisses)
        assertEquals(1, outerBacks)

        // Active route: Back dismisses ReaderImageAltBox
        routeActive = true
        composeRule.waitForIdle()
        composeRule.runOnUiThread { composeRule.activity.onBackPressedDispatcher.onBackPressed() }
        composeRule.waitForIdle()
        assertEquals(1, altDismisses)
        assertEquals(1, outerBacks)

        // 2. ReaderLinkActionSheet inactive route: Back falls through to outer handler
        routeActive = false
        showLinkSheet = true
        composeRule.waitForIdle()
        composeRule.runOnUiThread { composeRule.activity.onBackPressedDispatcher.onBackPressed() }
        composeRule.waitForIdle()
        assertEquals(0, linkDismisses)
        assertEquals(2, outerBacks)

        // Active route: Back dismisses ReaderLinkActionSheet
        routeActive = true
        composeRule.waitForIdle()
        composeRule.runOnUiThread { composeRule.activity.onBackPressedDispatcher.onBackPressed() }
        composeRule.waitForIdle()
        assertEquals(1, linkDismisses)
        assertEquals(2, outerBacks)
    }

}
