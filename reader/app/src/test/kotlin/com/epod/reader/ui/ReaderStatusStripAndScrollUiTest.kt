package com.epod.reader.ui

import android.app.Application
import android.content.Context
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.hasScrollToIndexAction
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToIndex
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipeUp
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.test.core.app.ApplicationProvider
import com.epod.eink.ui.theme.EInkTheme
import com.epod.eink.ui.theme.NightModeSetting
import com.epod.reader.data.db.DocumentKinds
import com.epod.reader.data.db.DocumentLocations
import com.epod.reader.data.db.ReaderDocumentEntity
import com.epod.reader.data.prefs.ReadingPaceTracker
import com.epod.reader.engine.layout.AndroidStaticLayoutMeasurer
import com.epod.reader.engine.model.DocBlock
import com.epod.reader.engine.layout.PageLayoutEngine
import com.epod.reader.engine.model.PaginatedDocument
import com.epod.reader.engine.model.ParsedDocument
import com.epod.reader.engine.model.ProvisionalBookPageEstimate
import com.epod.reader.engine.model.ReaderFooterMetricMode
import com.epod.reader.engine.model.ReaderFormatting
import com.epod.reader.engine.model.RenderedPage
import com.epod.reader.engine.model.RichText
import com.epod.reader.ui.screens.FinalPageInlineActionBar
import com.epod.reader.ui.screens.ReaderBottomStatusStrip
import com.epod.reader.ui.screens.ReaderScreen
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import com.epod.reader.ui.state.ConfirmAction
import com.epod.reader.ui.screens.ReaderActionCallbacks
import com.epod.reader.ui.screens.ReaderDocumentInputs
import com.epod.reader.ui.screens.ReaderFormattingInputs
import com.epod.reader.ui.screens.ReaderMediaAndChromeInputs
import com.epod.reader.ui.screens.ReaderOverlayInputs

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w320dp-h533dp-hdpi", application = Application::class)
class ReaderStatusStripAndScrollUiTest {

    @get:Rule
    val composeRule = createAndroidComposeRule<ComponentActivity>()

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

}
