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
import androidx.compose.foundation.layout.widthIn
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.click
import androidx.compose.ui.test.getBoundsInRoot
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.hasScrollAction
import androidx.compose.ui.test.hasScrollToIndexAction
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.longClick
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToIndex
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipeUp
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.test.core.app.ApplicationProvider
import com.epod.eink.system.MuditaDisplayMode
import com.epod.eink.testutil.ComponentActivityTestWatcher
import com.epod.eink.ui.components.EInkPickerHost
import com.epod.eink.ui.components.LocalEInkRouteActive
import com.epod.eink.ui.font.EInkFontCatalog
import com.epod.eink.ui.font.EInkFontSelection
import com.epod.eink.ui.theme.EInkTheme
import com.epod.eink.ui.theme.NightModeSetting
import com.epod.reader.backends.auth.AccountStoreSnapshot
import com.epod.reader.backends.model.AccountId
import com.epod.reader.backends.model.AccountRecord
import com.epod.reader.backends.model.AuthCredentials
import com.epod.reader.backends.model.ProviderType
import com.epod.reader.backends.model.TabSlot
import com.epod.reader.data.db.BookLibraryItem
import com.epod.reader.data.db.BookLibraryOrganizer
import com.epod.reader.data.db.BookShelfFilter
import com.epod.reader.data.db.BookSortOption
import com.epod.reader.data.db.BookStatus
import com.epod.reader.data.db.BookViewMode
import com.epod.reader.data.db.DocumentKinds
import com.epod.reader.data.db.DocumentLocations
import com.epod.reader.data.db.ReaderDocumentEntity
import com.epod.reader.data.prefs.ReadingPaceTracker
import com.epod.reader.engine.layout.AndroidStaticLayoutMeasurer
import com.epod.reader.engine.model.DocBlock
import com.epod.reader.engine.model.FootnoteDefinition
import com.epod.reader.engine.model.ImageAltText
import com.epod.reader.engine.layout.PageLayoutEngine
import com.epod.reader.engine.model.PageLayoutMetrics
import com.epod.reader.engine.model.PageSlice
import com.epod.reader.engine.model.PaginatedDocument
import com.epod.reader.engine.model.ParsedDocument
import com.epod.reader.engine.model.ProvisionalBookPageEstimate
import com.epod.reader.engine.model.PublisherStyleOptions
import com.epod.reader.engine.model.ReaderFooterMetricMode
import com.epod.reader.engine.model.ReaderFormatting
import com.epod.reader.engine.model.RenderedPage
import com.epod.reader.engine.model.RichText
import com.epod.reader.engine.model.TableCell
import com.epod.reader.engine.model.TableColumnAlign
import com.epod.reader.engine.model.TableRow
import com.epod.reader.ui.components.EInkFormatters
import com.epod.reader.ui.screens.BookDetailsSheet
import com.epod.reader.ui.screens.BooksSixRowListPage
import com.epod.reader.ui.screens.BooksSortAndViewSheet
import com.epod.reader.ui.screens.BooksThreeByTwoGridPage
import com.epod.reader.ui.screens.BooksTwoByTwoGridPage
import com.epod.reader.ui.screens.FinalPageInlineActionBar
import com.epod.reader.ui.screens.FormattingSheet
import com.epod.reader.ui.screens.HomeScreen
import com.epod.reader.ui.screens.ReaderBottomStatusStrip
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
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import com.epod.reader.ui.state.ArticleFilter
import com.epod.reader.ui.state.ConfirmAction
import com.epod.reader.ui.state.HomeTab
import com.epod.reader.ui.state.ReaderReturnAnchor
import com.epod.reader.ui.screens.HomeBooksActions
import com.epod.reader.ui.screens.HomeLaterActions
import com.epod.reader.ui.screens.HomeMediaLoaders
import com.epod.reader.ui.screens.HomeNavigationActions
import com.epod.reader.ui.screens.HomeScreenState
import com.epod.reader.ui.screens.ReaderActionCallbacks
import com.epod.reader.ui.screens.ReaderDocumentInputs
import com.epod.reader.ui.screens.ReaderFormattingInputs
import com.epod.reader.ui.screens.ReaderMediaAndChromeInputs
import com.epod.reader.ui.screens.ReaderOverlayInputs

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
    fun `HomeBooksGrid footer retains progress bar width and single-line status at 140pct and 200pct scales`() {
        var uiFontScalePercent by mutableIntStateOf(140)
        var systemFontScale by mutableFloatStateOf(1.0f)

        val book = ReaderDocumentEntity(
            id = "grid_b1",
            kind = DocumentKinds.BOOK,
            location = DocumentLocations.ARCHIVE,
            shelf = "did_not_finish",
            title = "Leviathan Wakes",
            author = "James S. A. Corey",
            readingProgress = 0.42f,
            isDownloaded = true,
            isFavorite = true,
        )
        val nextBook = book.copy(
            id = "grid_b2",
            location = DocumentLocations.LATER,
            shelf = "currently_reading",
            seriesIndex = 11f,
        )
        val stack = BookLibraryItem.SeriesStack(
            seriesKey = "the_expanse",
            seriesName = "The Expanse",
            books = listOf(book, nextBook),
            representativeBook = nextBook,
            totalCount = 12,
            doneCount = 10,
            readingCount = 1,
            hasReadingBook = true,
            activityTimestampMs = 1_000L,
            addedAtMs = 1_000L,
        )

        composeRule.setContent {
            val baseDensity = LocalDensity.current
            CompositionLocalProvider(
                LocalDensity provides Density(baseDensity.density, fontScale = systemFontScale),
            ) {
                EInkTheme(nightMode = false, uiFontScalePercent = uiFontScalePercent) {
                    Box(modifier = Modifier.width(320.dp).height(437.dp)) {
                        BooksTwoByTwoGridPage(
                            items = listOf(BookLibraryItem.SingleBook(book), stack),
                            nonEInkMode = false,
                            activeDownloads = emptySet(),
                            onOpenDocument = {},
                            onOpenSeriesStack = {},
                            onOpenBookDetails = {},
                            peekCachedCover = { null },
                            loadCoverBitmap = { null },
                        )
                    }
                }
            }
        }

        fun assertFooterInvariants(scaleLabel: String) {
            val bars = composeRule.onAllNodesWithTag("book_grid_progress_bar", useUnmergedTree = true)
            assertEquals(2, bars.fetchSemanticsNodes().size)
            for (idx in 0 until 2) {
                val barBounds = bars[idx].getUnclippedBoundsInRoot()
                assertTrue(
                    "Expected progress bar #$idx >= 24.dp at $scaleLabel, got ${barBounds.right - barBounds.left}",
                    (barBounds.right - barBounds.left) >= 23.5.dp,
                )
            }
            val bookLabelNode = composeRule.onNodeWithText("DNF · 42%", useUnmergedTree = true)
            bookLabelNode.assertIsDisplayed()
            val bookLabelBounds = bookLabelNode.getUnclippedBoundsInRoot()
            assertTrue(
                "Expected single-line DNF · 42% height <= 36.dp at $scaleLabel, got ${bookLabelBounds.bottom - bookLabelBounds.top}",
                (bookLabelBounds.bottom - bookLabelBounds.top) <= 36.dp,
            )
            val stackMetaNode = composeRule.onNodeWithText("10/12 · #11", useUnmergedTree = true)
            stackMetaNode.assertIsDisplayed()
            val stackBounds = stackMetaNode.getUnclippedBoundsInRoot()
            assertTrue(
                "Expected single-line stack meta height <= 36.dp at $scaleLabel, got ${stackBounds.bottom - stackBounds.top}",
                (stackBounds.bottom - stackBounds.top) <= 36.dp,
            )
            assertTrue("Expected stack meta within 320dp at $scaleLabel", stackBounds.right <= 320.5.dp)
        }

        assertFooterInvariants("140%")

        uiFontScalePercent = 100
        systemFontScale = 2.0f
        composeRule.waitForIdle()
        assertFooterInvariants("200%")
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
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun `continuousScroll repagination preserves scroll position across dense reflow and explicit jump resets`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val engine = PageLayoutEngine(AndroidStaticLayoutMeasurer(context))
        val docEntity = ReaderDocumentEntity(
            id = "continuous-scroll-reflow",
            kind = DocumentKinds.ARTICLE,
            location = DocumentLocations.LATER,
            title = "Continuous Scroll Font Switch Article",
        )
        val rawParsed = ParsedDocument.create(
            docId = docEntity.id,
            title = docEntity.title,
            author = "Author",
            blocks = (1..24).map { idx ->
                DocBlock.Paragraph(
                    RichText.plain(
                        "Section $idx demonstrates continuous scroll anchoring across font switches between tall variable Jost and compact static Lato without jumping back to the very top of the article.",
                    ),
                )
            },
        )
        val parsed = rawParsed.withArticleHeader(docEntity.title, "Author · 5 min read")

        var formatting by mutableStateOf(
            ReaderFormatting(fontId = "jost", fontSizeSp = 18, lineHeightMultiplier = 1.6f),
        )
        var paginated by mutableStateOf<PaginatedDocument?>(null)
        var currentPage by mutableIntStateOf(0)
        var jumpSeq by mutableLongStateOf(0L)

        composeRule.setContent {
            EInkTheme(nightMode = false, nonEInkMode = true) {
                ReaderScreen(
                    docInputs = ReaderDocumentInputs(
                        doc = docEntity,
                        parsedDocument = parsed,
                        paginatedDocument = paginated,
                        currentPage = currentPage,
                        isDownloading = false,
                        isLoading = false,
                        loadError = null,
                        readerJumpSeq = jumpSeq,
                    ),
                    formattingInputs = ReaderFormattingInputs(
                        formatting = formatting,
                        footerMetricMode = ReaderFooterMetricMode.TIME_LEFT_IN_BOOK,
                        nightModeSetting = NightModeSetting.OFF,
                        nonEInkMode = true,
                        paginationEnabled = false,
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
                        peekInlineImageBitmap = { null },
                        loadInlineImageBitmap = { null },
                    ),
                    callbacks = ReaderActionCallbacks(
                        onViewportMeasured = { w, h, d, sd, footerReserve, cutouts ->
                            val next = engine.paginate(
                                doc = parsed,
                                viewportWidthPx = w,
                                viewportHeightPx = h,
                                formatting = formatting,
                                density = d,
                                scaledDensity = sd,
                                finalPageFooterReservePx = footerReserve,
                                cutoutInsets = cutouts,
                                dualPane = false,
                                enableWideTableHorizontalScroll = true,
                            )
                            val anchoredChar = paginated?.pages?.getOrNull(currentPage)?.startCharOffset ?: 0
                            paginated = next
                            currentPage = next.pageIndexForCharOffset(anchoredChar)
                        },
                        onPrevPage = {},
                        onNextPage = {},
                        onScrollPageChanged = { currentPage = it },
                        onToggleOverlay = {},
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
        val initialJostPages = paginated!!.pageCount
        assertTrue("Expected multi-page Jost layout", initialJostPages >= 3)

        fun progressValue(): Float {
            val node = composeRule.onNode(
                SemanticsMatcher.keyIsDefined(SemanticsProperties.ProgressBarRangeInfo),
            ).fetchSemanticsNode()
            return node.config[SemanticsProperties.ProgressBarRangeInfo].current
        }

        fun verticalScrollValue(): Float {
            val node = composeRule.onNode(hasScrollToIndexAction()).fetchSemanticsNode()
            return node.config[SemanticsProperties.VerticalScrollAxisRange].value()
        }

        // Scroll partway down inside Jost (around Page 1 / lower Page 0)
        composeRule.onNode(hasScrollToIndexAction()).performTouchInput {
            swipeUp(startY = bottom * 0.8f, endY = top + (bottom - top) * 0.15f, durationMillis = 150L)
        }
        composeRule.waitForIdle()
        val jostProgress = progressValue()
        val jostScrollAxis = verticalScrollValue()
        assertTrue("Expected scrolled progress > 0 after swipe (was $jostProgress)", jostProgress > 0.05f)
        assertTrue("Expected non-zero scroll axis after swipe (was $jostScrollAxis)", jostScrollAxis > 0f)

        // Switch to denser Lato layout -> must NOT jump to top (0, 0) even if currentPage drops toward 0
        formatting = formatting.copy(fontId = "lato", lineHeightMultiplier = 1.1f)
        composeRule.waitForIdle()
        assertTrue(
            "Expected denser Lato pageCount (${paginated!!.pageCount}) < Jost ($initialJostPages)",
            paginated!!.pageCount < initialJostPages,
        )
        val latoProgress = progressValue()
        val latoScrollAxis = verticalScrollValue()
        assertTrue("Expected Lato switch to preserve progress > 0 (was $latoProgress)", latoProgress > 0.03f)
        assertTrue("Expected Lato switch not to snap scroll to 0 (was $latoScrollAxis)", latoScrollAxis > 0f)

        // Round-trip back to Jost without user scrolling must stay near original Jost scroll axis
        formatting = formatting.copy(fontId = "jost", lineHeightMultiplier = 1.6f)
        composeRule.waitForIdle()
        val restoredJostScrollAxis = verticalScrollValue()
        assertTrue(
            "Expected round-trip Jost scroll axis ($restoredJostScrollAxis) close to $jostScrollAxis",
            kotlin.math.abs(restoredJostScrollAxis - jostScrollAxis) < 0.25f * jostScrollAxis.coerceAtLeast(1f) ||
                kotlin.math.abs(restoredJostScrollAxis - jostScrollAxis) < 1f,
        )

        // Explicit jump to Page 0 resets scroll cleanly to top (0f)
        currentPage = 0
        jumpSeq += 1L
        composeRule.waitForIdle()
        assertEquals(0f, verticalScrollValue(), 0.01f)
    }

    @Test
    fun `continuousScroll contentStamp replacement resets scroll without jumpSeq`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val engine = PageLayoutEngine(AndroidStaticLayoutMeasurer(context))
        val docEntity = ReaderDocumentEntity(
            id = "feed-fetch-full-scroll",
            kind = DocumentKinds.ARTICLE,
            location = DocumentLocations.FEED,
            title = "Snippet Before Full Fetch",
        )
        val snippetParsed = ParsedDocument.create(
            docId = docEntity.id,
            title = docEntity.title,
            author = "Author",
            blocks = (1..16).map { idx ->
                DocBlock.Paragraph(
                    RichText.plain("Feed snippet paragraph $idx with enough length to span multiple continuous pages."),
                )
            },
        ).withArticleHeader(docEntity.title, "Author · 2 min read")
        val fullParsed = ParsedDocument.create(
            docId = docEntity.id,
            title = docEntity.title,
            author = "Author",
            blocks = (1..24).map { idx ->
                DocBlock.Paragraph(
                    RichText.plain("Fetched full article body paragraph $idx replacing the initial feed teaser completely."),
                )
            },
        ).withArticleHeader(docEntity.title, "Author · 6 min read")

        var parsed by mutableStateOf(snippetParsed)
        var paginated by mutableStateOf<PaginatedDocument?>(null)
        var currentPage by mutableIntStateOf(0)
        val formatting = ReaderFormatting(fontId = "jost", fontSizeSp = 18, lineHeightMultiplier = 1.5f)

        composeRule.setContent {
            EInkTheme(nightMode = false, nonEInkMode = true) {
                ReaderScreen(
                    docInputs = ReaderDocumentInputs(
                        doc = docEntity,
                        parsedDocument = parsed,
                        paginatedDocument = paginated,
                        currentPage = currentPage,
                        isDownloading = false,
                        isLoading = false,
                        loadError = null,
                        readerJumpSeq = 0L,
                    ),
                    formattingInputs = ReaderFormattingInputs(
                        formatting = formatting,
                        footerMetricMode = ReaderFooterMetricMode.TIME_LEFT_IN_BOOK,
                        nightModeSetting = NightModeSetting.OFF,
                        nonEInkMode = true,
                        paginationEnabled = false,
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
                        peekInlineImageBitmap = { null },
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
                                enableWideTableHorizontalScroll = true,
                            )
                        },
                        onPrevPage = {},
                        onNextPage = {},
                        onScrollPageChanged = { currentPage = it },
                        onToggleOverlay = {},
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
        composeRule.onNode(hasScrollToIndexAction()).performTouchInput {
            swipeUp(startY = bottom * 0.8f, endY = top + (bottom - top) * 0.15f, durationMillis = 150L)
        }
        composeRule.waitForIdle()
        val beforeAxis = composeRule.onNode(hasScrollToIndexAction())
            .fetchSemanticsNode()
            .config[SemanticsProperties.VerticalScrollAxisRange]
            .value()
        assertTrue("Expected scrolled position before full-article fetch", beforeAxis > 0f)

        // Simulate onFetchFullArticle: same docId & readerJumpSeq=0L, new parsedDocument + currentPage=0
        val oldStamp = paginated!!.contentStamp
        currentPage = 0
        parsed = fullParsed
        composeRule.waitForIdle()
        assertNotEquals("Expected contentStamp to change on full-article replacement", oldStamp, paginated!!.contentStamp)
        val afterAxis = composeRule.onNode(hasScrollToIndexAction())
            .fetchSemanticsNode()
            .config[SemanticsProperties.VerticalScrollAxisRange]
            .value()
        assertEquals(0f, afterAxis, 0.01f)
    }

    @Test
    fun `BooksTwoByTwoGridPage Continue Reading series badge isolates tap from openBook and hides for single-book series`() {
        val multiSeriesBook = ReaderDocumentEntity(
            id = "cr_multi",
            kind = DocumentKinds.BOOK,
            location = DocumentLocations.LATER,
            shelf = "currently_reading",
            title = "Caliban's War",
            author = "James S. A. Corey",
            seriesName = "The Expanse",
            seriesIndex = 2f,
            readingProgress = 0.42f,
            isDownloaded = true,
        )
        val singleSeriesBook = ReaderDocumentEntity(
            id = "cr_solo",
            kind = DocumentKinds.BOOK,
            location = DocumentLocations.LATER,
            shelf = "currently_reading",
            title = "Solo Volume",
            author = "Ada",
            seriesName = "One Book Saga",
            seriesIndex = 1f,
            readingProgress = 0.25f,
            isDownloaded = true,
        )
        var useSolo by mutableStateOf(false)
        val openedDocs = mutableListOf<String>()
        val openedSeries = mutableListOf<String>()

        composeRule.setContent {
            EInkTheme(nightMode = false, uiFontScalePercent = 140) {
                Box(modifier = Modifier.width(320.dp).height(437.dp)) {
                    val activeItem = if (useSolo) {
                        BookLibraryItem.SingleBook(
                            book = singleSeriesBook,
                            seriesKey = "one book saga",
                            seriesTotalCount = 1,
                        )
                    } else {
                        BookLibraryItem.SingleBook(
                            book = multiSeriesBook,
                            seriesKey = "the expanse",
                            seriesTotalCount = 3,
                        )
                    }
                    BooksTwoByTwoGridPage(
                        items = listOf(activeItem),
                        nonEInkMode = false,
                        activeDownloads = emptySet(),
                        continueReadingBookId = activeItem.book.id,
                        onOpenDocument = { openedDocs += it.id },
                        onOpenSeriesStack = { openedSeries += it },
                        onOpenBookDetails = {},
                        peekCachedCover = { null },
                        loadCoverBitmap = { null },
                    )
                }
            }
        }

        val seriesBadge = composeRule.onNodeWithContentDescription("View series The Expanse, 3 books")
        seriesBadge.assertIsDisplayed()
        composeRule.onNodeWithText("#2 / 3", useUnmergedTree = true).assertIsDisplayed()

        val badgeBounds = seriesBadge.getUnclippedBoundsInRoot()
        assertTrue(
            "Expected >=36dp grid series badge width, got ${badgeBounds.right - badgeBounds.left}",
            (badgeBounds.right - badgeBounds.left) >= 35.5.dp,
        )
        assertTrue(
            "Expected >=36dp grid series badge height, got ${badgeBounds.bottom - badgeBounds.top}",
            (badgeBounds.bottom - badgeBounds.top) >= 35.5.dp,
        )
        val continueStripBounds = composeRule.onNodeWithText("CONTINUE", useUnmergedTree = true).getBoundsInRoot()
        assertTrue(
            "Expected series badge above CONTINUE strip without overlap",
            badgeBounds.bottom <= continueStripBounds.top,
        )

        seriesBadge.performClick()
        assertEquals(listOf("the expanse"), openedSeries)
        assertTrue("Tapping series badge must not open the book", openedDocs.isEmpty())

        composeRule.onNodeWithContentDescription(
            EInkFormatters.formatContinueReadingContentDescription(multiSeriesBook, isDownloading = false),
        ).performClick()
        assertEquals(listOf("cr_multi"), openedDocs)
        assertEquals(listOf("the expanse"), openedSeries)

        useSolo = true
        composeRule.waitForIdle()
        composeRule.onNodeWithContentDescription("View series One Book Saga, 1 books").assertDoesNotExist()
        composeRule.onNodeWithText("#1", useUnmergedTree = true).assertIsDisplayed()
    }

    @Test
    fun `BooksSortAndViewSheet exposes 3-Grid, 2-Grid, and List view toggles`() {
        val selectedModes = mutableListOf<BookViewMode>()
        var currentMode by mutableStateOf(BookViewMode.GRID)

        composeRule.setContent {
            EInkTheme(nightMode = false) {
                EInkPickerHost {
                    BooksSortAndViewSheet(
                        sortOption = BookSortOption.RECENT_ACTIVITY,
                        viewMode = currentMode,
                        pinReadingFirst = true,
                        stackSeries = true,
                        onSelectSortOption = {},
                        onSelectViewMode = { mode ->
                            selectedModes += mode
                            currentMode = mode
                        },
                        onSetPinReadingFirst = {},
                        onSetStackSeries = {},
                        onDismiss = {},
                    )
                }
            }
        }

        val threeGridNode = composeRule.onNodeWithText("3-Grid")
        val twoGridNode = composeRule.onNodeWithText("2-Grid")
        val listNode = composeRule.onNodeWithText("List")
        threeGridNode.assertIsDisplayed()
        twoGridNode.assertIsDisplayed()
        listNode.assertIsDisplayed()

        assertTrue(threeGridNode.getBoundsInRoot().right <= twoGridNode.getBoundsInRoot().left + 2.dp)
        assertTrue(twoGridNode.getBoundsInRoot().right <= listNode.getBoundsInRoot().left + 2.dp)

        threeGridNode.performClick()
        listNode.performClick()
        twoGridNode.performClick()
        assertEquals(listOf(BookViewMode.GRID_3, BookViewMode.LIST, BookViewMode.GRID), selectedModes)
    }

    @Test
    fun `BooksThreeByTwoGridPage renders 6 items cleanly at 140pct scale and isolates Continue Reading series badge tap`() {
        val continueBook = ReaderDocumentEntity(
            id = "cr_3grid",
            kind = DocumentKinds.BOOK,
            location = DocumentLocations.LATER,
            shelf = "currently_reading",
            title = "Caliban's War",
            author = "James S. A. Corey",
            seriesName = "The Expanse",
            seriesIndex = 2f,
            readingProgress = 0.42f,
            isDownloaded = true,
        )
        val extraBooks = (1..5).map { idx ->
            BookLibraryItem.SingleBook(
                book = ReaderDocumentEntity(
                    id = "b_3grid_$idx",
                    kind = DocumentKinds.BOOK,
                    location = DocumentLocations.LATER,
                    shelf = "want_to_read",
                    title = "Book Title $idx",
                    author = "Author $idx",
                    readingProgress = idx * 0.15f,
                    isDownloaded = true,
                ),
            )
        }
        val openedDocs = mutableListOf<String>()
        val openedSeries = mutableListOf<String>()

        composeRule.setContent {
            EInkTheme(nightMode = false, uiFontScalePercent = 140) {
                Box(modifier = Modifier.width(320.dp).height(437.dp)) {
                    BooksThreeByTwoGridPage(
                        items = listOf(
                            BookLibraryItem.SingleBook(
                                book = continueBook,
                                seriesKey = "the expanse",
                                seriesTotalCount = 3,
                            ),
                        ) + extraBooks,
                        nonEInkMode = false,
                        activeDownloads = emptySet(),
                        continueReadingBookId = continueBook.id,
                        onOpenDocument = { openedDocs += it.id },
                        onOpenSeriesStack = { openedSeries += it },
                        onOpenBookDetails = {},
                        peekCachedCover = { null },
                        loadCoverBitmap = { null },
                    )
                }
            }
        }

        val bars = composeRule.onAllNodesWithTag("book_grid_progress_bar", useUnmergedTree = true)
        assertEquals(6, bars.fetchSemanticsNodes().size)
        val seriesBadge = composeRule.onNodeWithContentDescription("View series The Expanse, 3 books")
        seriesBadge.assertIsDisplayed()
        val badgeBounds = seriesBadge.getUnclippedBoundsInRoot()
        val continueStripBounds = composeRule.onNodeWithText("CONTINUE", useUnmergedTree = true).getBoundsInRoot()
        assertTrue(
            "Expected series badge above CONTINUE strip in 3-grid",
            badgeBounds.bottom <= continueStripBounds.top,
        )

        seriesBadge.performClick()
        assertEquals(listOf("the expanse"), openedSeries)
        assertTrue(openedDocs.isEmpty())

        composeRule.onNodeWithContentDescription("Book Title 5").performClick()
        assertEquals(listOf("b_3grid_5"), openedDocs)
    }

    @Test
    fun `BooksSixRowListPage Continue Reading series button isolates tap and fits without clipping at 140pct scale`() {
        val multiSeriesBook = ReaderDocumentEntity(
            id = "cr_list_multi",
            kind = DocumentKinds.BOOK,
            location = DocumentLocations.LATER,
            shelf = "currently_reading",
            title = "Caliban's War: A Very Long Subtitle That Must Ellipsize Cleanly",
            author = "James S. A. Corey",
            seriesName = "The Expanse",
            seriesIndex = 2f,
            readingProgress = 0.42f,
            isDownloaded = true,
        )
        val openedDocs = mutableListOf<String>()
        val openedSeries = mutableListOf<String>()

        composeRule.setContent {
            EInkTheme(nightMode = false, uiFontScalePercent = 140) {
                Box(modifier = Modifier.width(320.dp).height(437.dp)) {
                    BooksSixRowListPage(
                        items = listOf(
                            BookLibraryItem.SingleBook(
                                book = multiSeriesBook,
                                seriesKey = "the expanse",
                                seriesTotalCount = 9,
                            ),
                        ),
                        activeDownloads = emptySet(),
                        isInsideSeriesStack = false,
                        continueReadingBookId = multiSeriesBook.id,
                        onOpenDocument = { openedDocs += it.id },
                        onOpenSeriesStack = { openedSeries += it },
                        onOpenBookDetails = {},
                    )
                }
            }
        }

        val seriesButton = composeRule.onNodeWithContentDescription("View series The Expanse, 9 books")
        val detailsButton = composeRule.onNodeWithContentDescription("Book details for ${multiSeriesBook.title}")
        val continueBadge = composeRule.onNodeWithText("CONTINUE", useUnmergedTree = true)
        seriesButton.assertIsDisplayed()
        detailsButton.assertIsDisplayed()
        continueBadge.assertIsDisplayed()

        val seriesBounds = seriesButton.getUnclippedBoundsInRoot()
        val detailsBounds = detailsButton.getUnclippedBoundsInRoot()
        val continueBounds = continueBadge.getUnclippedBoundsInRoot()
        assertTrue("Expected series button to the left of details button", seriesBounds.right <= detailsBounds.left)
        assertTrue("Expected details button within 320dp viewport", detailsBounds.right <= 320.5.dp)
        assertTrue("Expected CONTINUE badge left of series button", continueBounds.right <= seriesBounds.left)

        seriesButton.performClick()
        assertEquals(listOf("the expanse"), openedSeries)
        assertTrue("Tapping list series button must not open book", openedDocs.isEmpty())

        composeRule.onNodeWithText(multiSeriesBook.title, useUnmergedTree = true).performClick()
        assertEquals(listOf("cr_list_multi"), openedDocs)
    }

    @Test
    fun `BookDetailsSheet renders View Series button only for multi-book series with non-null callback`() {
        val book = ReaderDocumentEntity(
            id = "b_det",
            kind = DocumentKinds.BOOK,
            location = DocumentLocations.LATER,
            shelf = "currently_reading",
            title = "Caliban's War",
            author = "James S. A. Corey",
            seriesName = "The Expanse",
            seriesIndex = 2f,
            isDownloaded = true,
        )
        var seriesBookCount by mutableIntStateOf(3)
        var enableSeriesAction by mutableStateOf(true)
        var openSeriesClicks = 0

        composeRule.setContent {
            EInkTheme(nightMode = false, uiFontScalePercent = 140) {
                BookDetailsSheet(
                    book = book,
                    isDownloading = false,
                    onSetStatus = { _, _ -> },
                    onToggleFavorite = {},
                    onOpenBook = {},
                    onDownloadBook = {},
                    onRemoveDownload = {},
                    onDismiss = {},
                    seriesBookCount = seriesBookCount,
                    onOpenSeries = if (enableSeriesAction) ({ openSeriesClicks++ }) else null,
                )
            }
        }

        val viewSeriesBtn = composeRule.onNodeWithText("View Series (3)")
        viewSeriesBtn.assertIsDisplayed()
        val btnBounds = viewSeriesBtn.getUnclippedBoundsInRoot()
        assertTrue("Expected full-width View Series button", (btnBounds.right - btnBounds.left) >= 240.dp)
        viewSeriesBtn.performClick()
        assertEquals(1, openSeriesClicks)

        seriesBookCount = 1
        composeRule.waitForIdle()
        composeRule.onNodeWithText("View Series (1)").assertDoesNotExist()

        seriesBookCount = 3
        enableSeriesAction = false
        composeRule.waitForIdle()
        composeRule.onNodeWithText("View Series (3)").assertDoesNotExist()
    }

    @Test
    fun `HomeScreen BookDetailsSheet View Series stays stable during Non-E-Ink exit without double-firing and hides inside opened series`() {
        val acc = AccountRecord(
            id = AccountId("readwise_books"),
            provider = ProviderType.READWISE,
            displayLabel = "Token",
            credentials = AuthCredentials.ReadwiseToken("tok", "sha"),
        )
        val expanse1 = ReaderDocumentEntity(
            id = "exp_1",
            tabSlot = TabSlot.BOOKS.name,
            kind = DocumentKinds.BOOK,
            location = DocumentLocations.ARCHIVE,
            shelf = "finished",
            title = "Leviathan Wakes",
            author = "James S. A. Corey",
            seriesName = "The Expanse",
            seriesIndex = 1f,
            readingProgress = 1f,
        )
        val expanse2 = ReaderDocumentEntity(
            id = "exp_2",
            tabSlot = TabSlot.BOOKS.name,
            kind = DocumentKinds.BOOK,
            location = DocumentLocations.LATER,
            shelf = "currently_reading",
            title = "Caliban's War",
            author = "James S. A. Corey",
            seriesName = "The Expanse",
            seriesIndex = 2f,
            readingProgress = 0.42f,
            isDownloaded = true,
        )
        val expanse3 = ReaderDocumentEntity(
            id = "exp_3",
            tabSlot = TabSlot.BOOKS.name,
            kind = DocumentKinds.BOOK,
            location = DocumentLocations.LATER,
            shelf = "want_to_read",
            title = "Abaddon's Gate",
            author = "James S. A. Corey",
            seriesName = "The Expanse",
            seriesIndex = 3f,
        )
        val books = listOf(expanse1, expanse2, expanse3)
        val organized = BookLibraryOrganizer.organizeWithShelfCounts(
            books = books,
            shelf = BookShelfFilter.ACTIVE,
            sortOption = BookSortOption.RECENT_ACTIVITY,
            pinReadingFirst = true,
            stackSeries = true,
            continueReadingBookId = expanse2.id,
        )
        var openedSeriesKey by mutableStateOf<String?>(null)
        var selectedBookForDetails by mutableStateOf<ReaderDocumentEntity?>(expanse2)
        var closeDetailsCount = 0
        val openSeriesCalls = mutableListOf<String>()

        composeRule.setContent {
            EInkTheme(nightModeSetting = NightModeSetting.OFF, nonEInkMode = true) {
                HomeScreen(
                    state = HomeScreenState(
                        selectedTab = HomeTab.BOOKS,
                        articleFilter = ArticleFilter.LATER,
                        laterArticles = emptyList(),
                        archiveArticles = emptyList(),
                        books = books,
                        organizedBooks = organized.items,
                        continueReadingBook = expanse2,
                        openedSeriesBooks = if (openedSeriesKey != null) books else emptyList(),
                        openedSeriesKey = openedSeriesKey,
                        bookShelfCounts = organized.shelfCounts,
                        selectedBookForDetails = selectedBookForDetails,
                        laterPage = 0,
                        archivePage = 0,
                        booksPage = 0,
                        nonEInkMode = true,
                        activeDownloads = emptySet(),
                        accountSnapshot = AccountStoreSnapshot(
                            legacyMigrationDone = true,
                            accounts = listOf(acc),
                            tabBindings = mapOf(TabSlot.BOOKS to acc.id),
                        ),
                    ),
                    navigationActions = HomeNavigationActions(
                        onSelectTab = {},
                        onResetPageToZero = {},
                        onSyncNow = {},
                        onOpenSettings = {},
                        onOpenDocument = {},
                    ),
                    laterActions = HomeLaterActions(
                        onSelectArticleFilter = {},
                        onLaterPageChange = {},
                        onArchivePageChange = {},
                    ),
                    booksActions = HomeBooksActions(
                        onBooksPageChange = {},
                        onOpenSeriesStack = { key ->
                            openSeriesCalls += key
                            openedSeriesKey = key
                        },
                        onCloseSeriesStack = { openedSeriesKey = null },
                        onCloseBookDetails = {
                            closeDetailsCount++
                            selectedBookForDetails = null
                        },
                    ),
                    mediaLoaders = HomeMediaLoaders(
                        peekCachedCover = { null },
                        loadCoverBitmap = { null },
                    ),
                )
            }
        }

        composeRule.waitForIdle()
        composeRule.onNodeWithText("View Series (3)").assertIsDisplayed()

        // Pause clock during 180ms Non-E-Ink exit animation to verify stability and no double-fire
        composeRule.mainClock.autoAdvance = false
        composeRule.onNodeWithText("View Series (3)").performClick()
        composeRule.mainClock.advanceTimeBy(50L)
        assertEquals(1, closeDetailsCount)
        assertEquals(listOf("the expanse"), openSeriesCalls)
        assertEquals("the expanse", openedSeriesKey)
        composeRule.onNodeWithText("View Series (3)").assertExists()

        // Second tap mid-exit must not double-fire
        composeRule.onNodeWithText("View Series (3)").performClick()
        composeRule.mainClock.advanceTimeBy(50L)
        assertEquals(1, closeDetailsCount)
        assertEquals(listOf("the expanse"), openSeriesCalls)

        composeRule.mainClock.advanceTimeBy(300L)
        composeRule.mainClock.autoAdvance = true
        composeRule.waitForIdle()
        composeRule.onNodeWithText("View Series (3)").assertDoesNotExist()

        // Reopening BookDetailsSheet inside the opened series stack omits View Series (3)
        selectedBookForDetails = expanse2
        composeRule.waitForIdle()
        composeRule.onNodeWithText("Open Book").assertIsDisplayed()
        composeRule.onNodeWithText("View Series (3)").assertDoesNotExist()
    }

    @Test
    fun `continuousScroll incomplete book hides FinalPageInlineActionBar, shows chapter boundary buttons, uses char progress bar, and upgrades cleanly`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val engine = PageLayoutEngine(AndroidStaticLayoutMeasurer(context))
        val book = ReaderDocumentEntity(
            id = "cont_prog_book",
            kind = DocumentKinds.BOOK,
            location = DocumentLocations.LATER,
            shelf = "currently_reading",
            title = "Continuous Progressive Book",
        )
        fun chapterBlocks(ch: Int): List<DocBlock> = listOf(
            DocBlock.Heading(1, RichText.plain("Chapter $ch")),
        ) + (1..18).map { p ->
            DocBlock.Paragraph(
                RichText.plain(
                    "Chapter $ch paragraph $p has enough readable text to span multiple lines and fill continuous scroll pages cleanly across chapters, ensuring each chapter spans well over a full viewport height even under lightweight test font metrics for scroll anchoring verification.",
                ),
            )
        }
        val parsed = ParsedDocument.create(
            docId = book.id,
            title = book.title,
            author = "Author",
            blocks = chapterBlocks(1) +
                listOf(DocBlock.PageBreak) +
                chapterBlocks(2) +
                listOf(DocBlock.PageBreak) +
                chapterBlocks(3),
        )
        val ch2BlockIdx = parsed.blocks.indexOfFirst {
            it is DocBlock.Heading && it.text.plainText == "Chapter 2"
        }
        val ch2StartOffset = parsed.globalCharOffset(ch2BlockIdx, 0)

        var partialPaginated: PaginatedDocument? = null
        lateinit var completePaginated: PaginatedDocument
        val testDispatcher = kotlinx.coroutines.test.StandardTestDispatcher()
        kotlinx.coroutines.test.runTest(testDispatcher) {
            completePaginated = engine.paginateProgressive(
                doc = parsed,
                viewportWidthPx = 480,
                viewportHeightPx = 680,
                formatting = ReaderFormatting(fontSizeSp = 18, lineHeightMultiplier = 1.4f),
                targetCharOffset = ch2StartOffset,
                density = 1.5f,
                scaledDensity = 1.5f,
                finalPageFooterReservePx = 78,
                dualPane = false,
                enableWideTableHorizontalScroll = true,
                layoutDispatcher = testDispatcher,
                onPartial = { p -> partialPaginated = p },
            )
        }
        val partial = checkNotNull(partialPaginated)
        val complete = completePaginated
        assertFalse(partial.isComplete)
        assertFalse(partial.pages.last().isFinalPage)
        assertTrue(partial.pages.first().startCharOffset > 0)
        assertTrue(partial.pageCount >= 2)
        assertTrue(complete.isComplete)

        var paginated by mutableStateOf<PaginatedDocument>(partial)
        var currentPage by mutableIntStateOf(0)
        val scrollPageCalls = mutableListOf<Int>()
        var prevCalls = 0
        var nextCalls = 0
        var prevChapterCalls = 0
        var nextChapterCalls = 0

        composeRule.setContent {
            EInkTheme(nightModeSetting = NightModeSetting.OFF, nonEInkMode = true) {
                ReaderScreen(
                    docInputs = ReaderDocumentInputs(
                        doc = book,
                        parsedDocument = parsed,
                        paginatedDocument = paginated,
                        currentPage = currentPage,
                        isDownloading = false,
                        isLoading = false,
                        loadError = null,
                    ),
                    formattingInputs = ReaderFormattingInputs(
                        formatting = ReaderFormatting(fontSizeSp = 18, lineHeightMultiplier = 1.4f),
                        footerMetricMode = ReaderFooterMetricMode.PAGES_LEFT_IN_BOOK,
                        nightModeSetting = NightModeSetting.OFF,
                        nonEInkMode = true,
                        paginationEnabled = false,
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
                        peekInlineImageBitmap = { null },
                        loadInlineImageBitmap = { null },
                    ),
                    callbacks = ReaderActionCallbacks(
                        onViewportMeasured = { _, _, _, _, _, _ -> },
                        onPrevPage = { prevCalls++ },
                        onNextPage = { nextCalls++ },
                        onPrevChapter = { prevChapterCalls++ },
                        onNextChapter = { nextChapterCalls++ },
                        onScrollPageChanged = { page ->
                            scrollPageCalls += page
                            currentPage = page
                        },
                        onToggleOverlay = {},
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

        // Top of partial Chapter 2 displays "Previous chapter" button wired to onPrevChapter
        composeRule.onNodeWithText("Previous chapter").assertIsDisplayed().performClick()
        composeRule.waitForIdle()
        assertEquals(1, prevChapterCalls)
        assertEquals(0, prevCalls)

        // Scroll explicitly to the bottom item of LazyColumn (prev button + pages + next button)
        composeRule.onNode(hasScrollToIndexAction()).performScrollToIndex(partial.pageCount + 1)
        composeRule.waitForIdle()
        composeRule.onNodeWithText("Next chapter").assertIsDisplayed().performClick()
        composeRule.waitForIdle()
        assertEquals(1, nextChapterCalls)
        assertEquals(0, nextCalls)
        composeRule.onNodeWithText("Finish").assertDoesNotExist()
        composeRule.onNodeWithText("Favorite").assertDoesNotExist()
        val partialBarProgress = composeRule.onNode(
            SemanticsMatcher.keyIsDefined(SemanticsProperties.ProgressBarRangeInfo),
        ).fetchSemanticsNode().config[SemanticsProperties.ProgressBarRangeInfo].current
        assertTrue(
            "Expected incomplete book progress bar < 1f at end of partial chapter, was $partialBarProgress",
            partialBarProgress < 0.99f,
        )

        // Scroll back to a full page in Chapter 2 before upgrading partial -> complete so viewport center stays anchored
        composeRule.onNode(hasScrollToIndexAction()).performScrollToIndex(1)
        composeRule.waitForIdle()

        // Upgrade partial -> complete re-indexing currentPage from anchoredCharOffset; boundary buttons disappear
        val anchoredChar = partial.pages[currentPage.coerceIn(0, partial.pageCount - 1)].startCharOffset
        val reindexedPage = complete.pageIndexForCharOffset(anchoredChar)
        assertTrue("Expected global page index ($reindexedPage) > partial ($currentPage)", reindexedPage > currentPage)
        scrollPageCalls.clear()
        paginated = complete
        currentPage = reindexedPage
        composeRule.waitForIdle()

        assertTrue(
            "Expected no spurious onScrollPageChanged on partial->complete upgrade, got $scrollPageCalls",
            scrollPageCalls.isEmpty(),
        )
        composeRule.onNodeWithText("Previous chapter").assertDoesNotExist()
        composeRule.onNodeWithText("Next chapter").assertDoesNotExist()
        composeRule.onNode(hasScrollToIndexAction()).performScrollToIndex(complete.pageCount)
        composeRule.waitForIdle()
        composeRule.onNodeWithText("Finish").assertIsDisplayed()
    }

    @Test
    fun `ReaderBottomStatusStrip compact provisional book footer fits 320dp at 140pct font scale`() {
        val book = ReaderDocumentEntity(
            id = "compact_prog_book",
            kind = DocumentKinds.BOOK,
            location = DocumentLocations.LATER,
            title = "Compact Progressive Book",
        )
        val partialPages = List(4) { idx ->
            RenderedPage(
                pageIndex = idx,
                items = emptyList(),
                startCharOffset = 1_000 + idx * 500,
                endCharOffset = 1_000 + (idx + 1) * 500,
                activeChapterTitle = "Chapter Two: Long Title",
                isFinalPage = false,
                contentBottomPx = 400,
            )
        }
        val partial = PaginatedDocument(
            docId = book.id,
            totalChars = 20_000,
            pages = partialPages,
            isComplete = false,
            provisionalBookPageEstimate = ProvisionalBookPageEstimate(pageOffset = 10, totalPages = 345),
        )
        composeRule.setContent {
            val baseDensity = LocalDensity.current
            CompositionLocalProvider(
                LocalDensity provides Density(density = baseDensity.density, fontScale = 1.4f),
            ) {
                EInkTheme(nightModeSetting = NightModeSetting.OFF, nonEInkMode = false) {
                    Box(modifier = Modifier.width(320.dp)) {
                        ReaderBottomStatusStrip(
                            doc = book,
                            paginatedDocument = partial,
                            currentPage = 1,
                            footerMetricMode = ReaderFooterMetricMode.PAGES_LEFT_IN_BOOK,
                            readingCharsPerMinute = ReadingPaceTracker.DEFAULT_CHARS_PER_MINUTE,
                            statusClockBatteryLabel = "10:15 AM · 88%",
                            isPaginated = true,
                            onCycleMode = {},
                        )
                    }
                }
            }
        }
        composeRule.waitForIdle()
        val chapterNode = composeRule.onNodeWithText("Chapter Two: Long Title", useUnmergedTree = true)
            .assertIsDisplayed()
            .fetchSemanticsNode()
        val metricNode = composeRule.onNodeWithText("~12/345 in book", useUnmergedTree = true)
            .assertIsDisplayed()
            .fetchSemanticsNode()
        assertTrue(chapterNode.boundsInRoot.right <= metricNode.boundsInRoot.left)
        assertTrue(metricNode.boundsInRoot.height > 0f)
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
