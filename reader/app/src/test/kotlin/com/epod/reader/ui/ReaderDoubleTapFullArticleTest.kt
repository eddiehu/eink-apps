package com.epod.reader.ui

import android.app.Application
import android.content.Context
import android.graphics.Bitmap
import androidx.activity.ComponentActivity
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.click
import androidx.compose.ui.test.doubleClick
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipeLeft
import androidx.test.core.app.ApplicationProvider
import com.epod.eink.ui.theme.EInkTheme
import com.epod.eink.ui.theme.NightModeSetting
import com.epod.reader.data.db.DocumentKinds
import com.epod.reader.data.db.DocumentLocations
import com.epod.reader.data.db.ReaderDocumentEntity
import com.epod.reader.engine.layout.AndroidStaticLayoutMeasurer
import com.epod.reader.engine.model.DocBlock
import com.epod.reader.engine.model.ImageAltText
import com.epod.reader.engine.layout.PageLayoutEngine
import com.epod.reader.engine.model.PageSlice
import com.epod.reader.engine.model.PaginatedDocument
import com.epod.reader.engine.model.ParsedDocument
import com.epod.reader.engine.model.ReaderFooterMetricMode
import com.epod.reader.engine.model.ReaderFormatting
import com.epod.reader.engine.model.RichText
import com.epod.reader.ui.screens.ReaderScreen
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import com.epod.reader.ui.state.ConfirmAction
import com.epod.reader.ui.screens.ReaderActionCallbacks
import com.epod.reader.ui.screens.ReaderDocumentInputs
import com.epod.reader.ui.screens.ReaderFormattingInputs
import com.epod.reader.ui.screens.ReaderMediaAndChromeInputs
import com.epod.reader.ui.screens.ReaderOverlayInputs

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w320dp-h533dp-hdpi", application = Application::class)
class ReaderDoubleTapFullArticleTest {

    @get:Rule
    val composeRule = createAndroidComposeRule<ComponentActivity>()

    private data class ReaderHarnessState(
        val fetchCount: () -> Int,
        val toggleOverlayCount: () -> Int,
        val prevPageCount: () -> Int,
        val nextPageCount: () -> Int,
        val setShowOverlay: (Boolean) -> Unit,
        val setShowFetchFullArticle: (Boolean) -> Unit,
        val setIsFetchingFullArticle: (Boolean) -> Unit,
    )

    private fun mountReaderScreen(
        nonEInkMode: Boolean,
        paginationEnabled: Boolean,
        initialShowOverlay: Boolean = false,
        initialShowFetchFullArticle: Boolean = true,
        initialIsFetchingFullArticle: Boolean = false,
        paragraphCount: Int = 6,
    ): ReaderHarnessState {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val engine = PageLayoutEngine(AndroidStaticLayoutMeasurer(context))
        val docEntity = ReaderDocumentEntity(
            id = "article-double-tap",
            kind = DocumentKinds.ARTICLE,
            location = DocumentLocations.FEED,
            title = "Excerpt Article",
            author = "Author",
        )
        val parsed = ParsedDocument.create(
            docId = docEntity.id,
            title = docEntity.title,
            author = docEntity.author,
            blocks = (1..paragraphCount).map { idx ->
                DocBlock.Paragraph(
                    RichText.plain("Short excerpt paragraph $idx with plain text for tap testing."),
                )
            },
        )
        var paginated by mutableStateOf<PaginatedDocument?>(null)
        var showOverlay by mutableStateOf(initialShowOverlay)
        var showFetchFullArticle by mutableStateOf(initialShowFetchFullArticle)
        var isFetchingFullArticle by mutableStateOf(initialIsFetchingFullArticle)
        var fetchCalls = 0
        var toggleOverlayCalls = 0
        var prevPageCalls = 0
        var nextPageCalls = 0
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
                        showFetchFullArticle = showFetchFullArticle,
                        isFetchingFullArticle = isFetchingFullArticle,
                    ),
                    formattingInputs = ReaderFormattingInputs(
                        formatting = formatting,
                        footerMetricMode = ReaderFooterMetricMode.TIME_LEFT_IN_BOOK,
                        nightModeSetting = NightModeSetting.OFF,
                        nonEInkMode = nonEInkMode,
                        paginationEnabled = paginationEnabled,
                        onSetFontSizeSp = {},
                        onSetLineHeightMultiplier = {},
                        onSetHorizontalMarginDp = {},
                        onSetVerticalMarginDp = {},
                        onSetJustified = {},
                        onSetNightModeSetting = {},
                    ),
                    overlayInputs = ReaderOverlayInputs(
                        showOverlay = showOverlay,
                        showFormattingSheet = false,
                        confirmAction = ConfirmAction.NONE,
                    ),
                    mediaInputs = ReaderMediaAndChromeInputs(
                        peekInlineImageBitmap = { null },
                        loadInlineImageBitmap = { null },
                    ),
                    callbacks = ReaderActionCallbacks(
                        onFetchFullArticle = { fetchCalls++ },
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
                        onPrevPage = { prevPageCalls++ },
                        onNextPage = { nextPageCalls++ },
                        onToggleOverlay = {
                            toggleOverlayCalls++
                            showOverlay = !showOverlay
                        },
                        onSetOverlayVisible = { showOverlay = it },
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
        return ReaderHarnessState(
            fetchCount = { fetchCalls },
            toggleOverlayCount = { toggleOverlayCalls },
            prevPageCount = { prevPageCalls },
            nextPageCount = { nextPageCalls },
            setShowOverlay = { showOverlay = it },
            setShowFetchFullArticle = { showFetchFullArticle = it },
            setIsFetchingFullArticle = { isFetchingFullArticle = it },
        )
    }

    private fun hasCustomAction(label: String): SemanticsMatcher =
        SemanticsMatcher("Has custom action '$label'") { node ->
            SemanticsActions.CustomActions in node.config &&
                node.config[SemanticsActions.CustomActions].any { it.label == label }
        }

    @Test
    fun `paginated E-Ink double-tap center fetches full article without toggling overlay`() {
        val state = mountReaderScreen(nonEInkMode = false, paginationEnabled = true)

        composeRule.onRoot().performTouchInput {
            doubleClick(Offset(width * 0.5f, height * 0.45f))
        }
        composeRule.waitForIdle()

        assertEquals(1, state.fetchCount())
        assertEquals(0, state.toggleOverlayCount())
    }

    @Test
    fun `paginated E-Ink single-tap center toggles overlay after double-tap timeout`() {
        val state = mountReaderScreen(nonEInkMode = false, paginationEnabled = true)

        composeRule.onRoot().performTouchInput {
            click(Offset(width * 0.5f, height * 0.45f))
        }
        composeRule.mainClock.advanceTimeBy(500L)
        composeRule.waitForIdle()

        assertEquals(1, state.toggleOverlayCount())
        assertEquals(0, state.fetchCount())
    }

    @Test
    fun `paginated E-Ink rapid double-tap on left and right thirds turns pages immediately without fetching`() {
        val state = mountReaderScreen(nonEInkMode = false, paginationEnabled = true)

        composeRule.onRoot().performTouchInput {
            click(Offset(width * 0.9f, height * 0.45f))
            advanceEventTime(60L)
            click(Offset(width * 0.9f, height * 0.45f))
        }
        composeRule.waitForIdle()

        assertEquals(2, state.nextPageCount())
        assertEquals(0, state.fetchCount())

        composeRule.onRoot().performTouchInput {
            click(Offset(width * 0.1f, height * 0.45f))
            advanceEventTime(60L)
            click(Offset(width * 0.1f, height * 0.45f))
        }
        composeRule.waitForIdle()

        assertEquals(2, state.prevPageCount())
        assertEquals(0, state.fetchCount())
    }

    @Test
    fun `paginated E-Ink double-tap center while overlay is open toggles overlay instead of fetching`() {
        val state = mountReaderScreen(
            nonEInkMode = false,
            paginationEnabled = true,
            initialShowOverlay = true,
        )

        composeRule.onRoot().performTouchInput {
            click(Offset(width * 0.5f, height * 0.45f))
        }
        composeRule.waitForIdle()

        // First tap immediately dismisses overlay; second tap in the center toggles it back after timeout
        assertEquals(1, state.toggleOverlayCount())
        assertEquals(0, state.fetchCount())

        state.setShowOverlay(true)
        composeRule.waitForIdle()

        composeRule.onRoot().performTouchInput {
            doubleClick(Offset(width * 0.5f, height * 0.45f))
        }
        composeRule.mainClock.advanceTimeBy(500L)
        composeRule.waitForIdle()

        assertEquals(0, state.fetchCount())
        assertEquals(3, state.toggleOverlayCount())
    }

    @Test
    fun `paginated E-Ink ineligible or fetching disables double-tap and restores zero-latency single-tap`() {
        val state = mountReaderScreen(
            nonEInkMode = false,
            paginationEnabled = true,
            initialShowFetchFullArticle = false,
        )

        composeRule.onRoot().performTouchInput {
            click(Offset(width * 0.5f, height * 0.45f))
        }
        composeRule.waitForIdle()
        assertEquals(1, state.toggleOverlayCount())
        assertEquals(0, state.fetchCount())

        state.setShowOverlay(false)
        state.setShowFetchFullArticle(true)
        state.setIsFetchingFullArticle(true)
        composeRule.waitForIdle()

        composeRule.onRoot().performTouchInput {
            doubleClick(Offset(width * 0.5f, height * 0.45f))
        }
        composeRule.waitForIdle()
        assertEquals(0, state.fetchCount())
        assertEquals(3, state.toggleOverlayCount())
    }

    @Test
    fun `paginated E-Ink exposes Fetch full article custom accessibility action only when eligible`() {
        val state = mountReaderScreen(
            nonEInkMode = false,
            paginationEnabled = true,
            initialShowFetchFullArticle = true,
            initialIsFetchingFullArticle = false,
        )

        val node = composeRule.onNode(hasCustomAction("Fetch full article"))
        node.assertExists()
        val action = node.fetchSemanticsNode()
            .config[SemanticsActions.CustomActions]
            .first { it.label == "Fetch full article" }
        composeRule.runOnIdle { action.action() }
        composeRule.waitForIdle()
        assertEquals(1, state.fetchCount())

        state.setIsFetchingFullArticle(true)
        composeRule.waitForIdle()
        composeRule.onNode(hasCustomAction("Fetch full article")).assertDoesNotExist()

        state.setIsFetchingFullArticle(false)
        state.setShowFetchFullArticle(false)
        composeRule.waitForIdle()
        composeRule.onNode(hasCustomAction("Fetch full article")).assertDoesNotExist()
    }

    @Test
    fun `continuous scroll double-tap on page body fetches full article without toggling overlay`() {
        val state = mountReaderScreen(
            nonEInkMode = true,
            paginationEnabled = false,
            initialShowFetchFullArticle = true,
            paragraphCount = 6,
        )

        composeRule.onRoot().performTouchInput {
            doubleClick(Offset(width * 0.5f, height * 0.3f))
        }
        composeRule.waitForIdle()

        assertEquals(1, state.fetchCount())
        assertEquals(0, state.toggleOverlayCount())
    }

    @Test
    fun `continuous scroll double-tap on blank area below short page fetches full article`() {
        val state = mountReaderScreen(
            nonEInkMode = true,
            paginationEnabled = false,
            initialShowFetchFullArticle = true,
            paragraphCount = 1,
        )

        composeRule.onRoot().performTouchInput {
            doubleClick(Offset(width * 0.5f, height * 0.85f))
        }
        composeRule.waitForIdle()

        assertEquals(1, state.fetchCount())
        assertEquals(0, state.toggleOverlayCount())
    }

    @Test
    fun `continuous scroll double-tap when ineligible does not fetch full article`() {
        val state = mountReaderScreen(
            nonEInkMode = true,
            paginationEnabled = false,
            initialShowFetchFullArticle = false,
            paragraphCount = 1,
        )

        composeRule.onRoot().performTouchInput {
            doubleClick(Offset(width * 0.5f, height * 0.3f))
        }
        composeRule.waitForIdle()

        assertEquals(0, state.fetchCount())
    }

    @Test
    fun `paginated E-Ink tap center then quick tap right third turns page without fetching`() {
        val state = mountReaderScreen(nonEInkMode = false, paginationEnabled = true)

        composeRule.onRoot().performTouchInput {
            click(Offset(width * 0.5f, height * 0.45f))
            advanceEventTime(80L)
            click(Offset(width * 0.9f, height * 0.45f))
        }
        composeRule.mainClock.advanceTimeBy(500L)
        composeRule.waitForIdle()

        assertEquals(0, state.fetchCount())
        assertEquals(1, state.nextPageCount())
        assertEquals(0, state.toggleOverlayCount())
    }

    @Test
    fun `paginated E-Ink tap center then swipe does not fetch or toggle overlay`() {
        val state = mountReaderScreen(nonEInkMode = false, paginationEnabled = true)

        composeRule.onRoot().performTouchInput {
            click(Offset(width * 0.5f, height * 0.45f))
            advanceEventTime(80L)
            down(Offset(width * 0.5f, height * 0.45f))
            moveBy(Offset(width * -0.35f, 0f), delayMillis = 80L)
            up()
        }
        composeRule.mainClock.advanceTimeBy(500L)
        composeRule.waitForIdle()

        assertEquals(0, state.fetchCount())
        assertEquals(0, state.toggleOverlayCount())
    }

    @Test
    fun `continuous scroll exposes Fetch full article custom accessibility action only when eligible`() {
        val state = mountReaderScreen(
            nonEInkMode = true,
            paginationEnabled = false,
            initialShowFetchFullArticle = true,
            initialIsFetchingFullArticle = false,
        )

        val node = composeRule.onNode(hasCustomAction("Fetch full article"))
        node.assertExists()
        val action = node.fetchSemanticsNode()
            .config[SemanticsActions.CustomActions]
            .first { it.label == "Fetch full article" }
        composeRule.runOnIdle { action.action() }
        composeRule.waitForIdle()
        assertEquals(1, state.fetchCount())

        state.setIsFetchingFullArticle(true)
        composeRule.waitForIdle()
        composeRule.onNode(hasCustomAction("Fetch full article")).assertDoesNotExist()
    }

    @Test
    fun `paginated E-Ink swipe across image does not trigger false long-press`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val engine = PageLayoutEngine(AndroidStaticLayoutMeasurer(context))
        val docEntity = ReaderDocumentEntity(
            id = "swipe-no-long-press",
            kind = DocumentKinds.ARTICLE,
            location = DocumentLocations.FEED,
            title = "Image Swipe Test",
        )
        val parsed = ParsedDocument.create(
            docId = docEntity.id,
            title = docEntity.title,
            author = "Author",
            blocks = listOf(
                DocBlock.ImageBlock(
                    src = "https://img.example.com/comic.png",
                    alt = "Comic description",
                    title = "Comic title",
                    localPath = "/mem/comic.png",
                    intrinsicWidth = 400,
                    intrinsicHeight = 360,
                ),
            ),
        )
        var paginated by mutableStateOf<PaginatedDocument?>(null)
        var openedAlt: ImageAltText? = null
        var nextPageCalls = 0
        val formatting = ReaderFormatting(fontSizeSp = 18)

        composeRule.setContent {
            EInkTheme(nightMode = false, nonEInkMode = false) {
                ReaderScreen(
                    docInputs = ReaderDocumentInputs(
                        doc = docEntity,
                        parsedDocument = parsed,
                        paginatedDocument = paginated,
                        currentPage = 0,
                        isDownloading = false,
                        isLoading = false,
                        loadError = null,
                        showFetchFullArticle = true,
                        isFetchingFullArticle = false,
                    ),
                    formattingInputs = ReaderFormattingInputs(
                        formatting = formatting,
                        footerMetricMode = ReaderFooterMetricMode.TIME_LEFT_IN_BOOK,
                        nightModeSetting = NightModeSetting.OFF,
                        nonEInkMode = false,
                        paginationEnabled = true,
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
                        onFetchFullArticle = {},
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
                        onNextPage = { nextPageCalls++ },
                        onToggleOverlay = {},
                        onOpenImageAlt = { openedAlt = it },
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
        val slice = paginated!!.pages[0].items.filterIsInstance<PageSlice.ImageSlice>().single()
        val imgY = slice.yPx + slice.heightPx * 0.5f

        composeRule.onRoot().performTouchInput {
            swipeLeft(startX = width * 0.8f, endX = width * 0.2f, durationMillis = 150L)
        }
        composeRule.waitForIdle()
        assertEquals(1, nextPageCalls)
        assertEquals(null, openedAlt)

        // Slow drag across image > longPressTimeoutMillis must NOT trigger longPress
        composeRule.onRoot().performTouchInput {
            swipeLeft(startX = width * 0.8f, endX = width * 0.2f, durationMillis = 700L)
        }
        composeRule.waitForIdle()
        assertEquals(null, openedAlt)
    }
}
