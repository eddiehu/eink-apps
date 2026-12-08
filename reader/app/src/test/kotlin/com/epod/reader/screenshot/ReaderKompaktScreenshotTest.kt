package com.epod.reader.screenshot

import android.app.Application
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Color as AndroidColor
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.wrapContentSize
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.platform.testTag
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.hasScrollToIndexAction
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipeUp
import androidx.compose.ui.unit.dp
import androidx.test.core.app.ApplicationProvider
import com.epod.eink.testutil.prewarmBundledEInkFontsOnce
import com.epod.eink.ui.font.EInkFontCatalog
import com.epod.eink.ui.font.EInkFontSelection
import com.epod.eink.ui.theme.EInkTheme
import com.epod.eink.ui.theme.LightColorTheme
import com.epod.eink.ui.theme.NightModeSetting
import com.epod.reader.data.DocumentKinds
import com.epod.reader.data.DocumentLocations
import com.epod.reader.data.ReaderDocumentEntity
import com.epod.reader.engine.AndroidStaticLayoutMeasurer
import com.epod.reader.engine.DocBlock
import com.epod.reader.engine.ImageAltText
import com.epod.reader.engine.PageLayoutEngine
import com.epod.reader.engine.PageSlice
import com.epod.reader.engine.PaginatedDocument
import com.epod.reader.engine.ParsedDocument
import com.epod.reader.engine.ReaderFooterMetricMode
import com.epod.reader.engine.ReaderFormatting
import com.epod.reader.engine.RenderedPage
import com.epod.reader.engine.RichText
import com.epod.reader.engine.TableCell
import com.epod.reader.engine.TableColumnAlign
import com.epod.reader.engine.TableRow
import com.epod.reader.ui.ConfirmAction
import com.epod.reader.ui.ReaderReturnAnchor
import com.epod.reader.ui.components.HomeFaviconBadgeEInkDayPreview
import com.epod.reader.ui.components.HomeFaviconBadgeEInkNightPreview
import com.epod.reader.ui.components.HomeFaviconBadgeNavyDarkPreview
import com.epod.reader.ui.components.HomeFaviconBadgeSepiaLargeFontPreview
import com.epod.reader.ui.components.ReaderInlineTableKompaktPreview
import com.epod.reader.ui.components.ReaderPageView
import com.epod.reader.ui.components.ReaderSocialEmbedCardKompaktPreview
import com.epod.reader.ui.components.rememberReaderDrawPaints
import com.epod.reader.ui.screens.AccountsKompaktPreview
import com.epod.reader.ui.screens.ArticleRowPageEInkDayKompaktPreview
import com.epod.reader.ui.screens.ArticleRowPageEInkLargeUiFontKompaktPreview
import com.epod.reader.ui.screens.ArticleRowPageEInkNightKompaktPreview
import com.epod.reader.ui.screens.ArticleRowPageNavyDarkKompaktPreview
import com.epod.reader.ui.screens.ArticleRowPageSepiaLargeFontKompaktPreview
import com.epod.reader.ui.screens.BookDetailsSheet
import com.epod.reader.ui.screens.BookDetailsSheetKompaktPreview
import com.epod.reader.ui.screens.BooksContinueReadingHomeKompaktPreview
import com.epod.reader.ui.screens.BooksListContinueReadingKompaktPreview
import com.epod.reader.ui.screens.BooksSixRowListPageKompaktPreview
import com.epod.reader.ui.screens.BooksSortAndViewSheetKompaktPreview
import com.epod.reader.ui.screens.BooksTwoByTwoGridPageKompaktPreview
import com.epod.reader.ui.screens.ConnectFeedbinKompaktPreview
import com.epod.reader.ui.screens.ConnectGReaderKompaktPreview
import com.epod.reader.ui.screens.ConnectReadwiseKompaktPreview
import com.epod.reader.ui.screens.ConnectReadwiseMismatchKompaktPreview
import com.epod.reader.ui.screens.FinalPageInlineActionBarKompaktPreview
import com.epod.reader.ui.screens.HomeArchiveInlineActionsLargeUiFontKompaktPreview
import com.epod.reader.ui.screens.HomeFeedInlineActionsEInkDayKompaktPreview
import com.epod.reader.ui.screens.HomeFeedInlineActionsEInkNightKompaktPreview
import com.epod.reader.ui.screens.HomeLaterSwipeActionsSepiaKompaktPreview
import com.epod.reader.ui.screens.LaterContinueReadingHomeKompaktPreview
import com.epod.reader.ui.screens.LaterContinueReadingLargeUiFontKompaktPreview
import com.epod.reader.ui.screens.ReaderFootnoteBoxEInkKompaktPreview
import com.epod.reader.ui.screens.ReaderFootnoteReturnPill
import com.epod.reader.ui.screens.ReaderImageAltBox
import com.epod.reader.ui.screens.ReaderImageAltBoxEInkDayKompaktPreview
import com.epod.reader.ui.screens.ReaderImageAltBoxTonalSepiaKompaktPreview
import com.epod.reader.ui.screens.ReaderScreen
import com.epod.reader.ui.screens.ReaderFootnoteBoxNonEInkDarkKompaktPreview
import com.epod.reader.ui.screens.ReaderLinkActionSheetKompaktPreview
import com.epod.reader.ui.screens.ReaderTableViewerDayEInkPreview
import com.epod.reader.ui.screens.ReaderTableViewerNonEInkDarkPreview
import com.epod.reader.ui.screens.ReaderTableViewerSheet
import com.epod.reader.ui.screens.ReaderTopOverlayBar
import com.epod.reader.ui.screens.ReaderTopOverlayBarBookStatusKompaktPreview
import com.epod.reader.ui.screens.ReaderTopOverlayBarConfirmKompaktPreview
import com.epod.reader.ui.screens.ReaderTopOverlayBarFeedSixActionsKompaktPreview
import com.epod.reader.ui.screens.UnconfiguredFeedHomeKompaktPreview
import com.github.takahirom.roborazzi.captureRoboImage
import java.util.Locale
import java.util.TimeZone
import org.junit.After
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], qualifiers = "w320dp-h533dp-hdpi", application = Application::class)
class ReaderKompaktScreenshotTest {

    @get:Rule
    val composeRule = createComposeRule()

    private lateinit var previousLocale: Locale
    private lateinit var previousTimeZone: TimeZone

    @Before
    fun setUp() {
        previousLocale = Locale.getDefault()
        previousTimeZone = TimeZone.getDefault()
        Locale.setDefault(Locale.US)
        TimeZone.setDefault(TimeZone.getTimeZone("UTC"))
        prewarmBundledEInkFontsOnce()
    }

    @After
    fun tearDown() {
        Locale.setDefault(previousLocale)
        TimeZone.setDefault(previousTimeZone)
    }

    private fun captureFullScreen(content: @Composable () -> Unit) {
        composeRule.setContent(content)
        composeRule.waitForIdle()
        composeRule.onRoot().captureRoboImage()
    }

    private fun captureSized(heightDp: Int, content: @Composable () -> Unit) {
        composeRule.setContent {
            Box(
                modifier = Modifier
                    .size(width = 320.dp, height = heightDp.dp)
                    .testTag(CAPTURE_TAG),
            ) {
                content()
            }
        }
        composeRule.waitForIdle()
        composeRule.onNodeWithTag(CAPTURE_TAG, useUnmergedTree = true).captureRoboImage()
    }

    private fun captureWrapped(content: @Composable () -> Unit) {
        composeRule.setContent {
            Box(
                modifier = Modifier
                    .wrapContentSize()
                    .testTag(CAPTURE_TAG),
            ) {
                content()
            }
        }
        composeRule.waitForIdle()
        composeRule.onNodeWithTag(CAPTURE_TAG, useUnmergedTree = true).captureRoboImage()
    }

    @Test
    fun readerInlineTableKompakt() = captureFullScreen {
        ReaderInlineTableKompaktPreview()
    }

    @Test
    fun readerSocialEmbedCardKompakt() = captureFullScreen {
        ReaderSocialEmbedCardKompaktPreview()
    }

    @Test
    fun homeFaviconBadgeEInkDay() = captureWrapped {
        HomeFaviconBadgeEInkDayPreview()
    }

    @Test
    fun homeFaviconBadgeEInkNight() = captureWrapped {
        HomeFaviconBadgeEInkNightPreview()
    }

    @Test
    fun homeFaviconBadgeSepiaLargeFont() = captureWrapped {
        HomeFaviconBadgeSepiaLargeFontPreview()
    }

    @Test
    fun homeFaviconBadgeNavyDark() = captureWrapped {
        HomeFaviconBadgeNavyDarkPreview()
    }

    @Test
    fun bookDetailsSheetKompakt() = captureFullScreen {
        BookDetailsSheetKompaktPreview()
    }

    @Test
    fun bookDetailsSheet_largeScale_einkDay() = captureFullScreen {
        EInkTheme(nightMode = false, uiFontScalePercent = 140) {
            BookDetailsSheet(
                book = ReaderDocumentEntity(
                    id = "preview_book_large",
                    kind = DocumentKinds.BOOK,
                    location = DocumentLocations.LATER,
                    shelf = "currently_reading",
                    title = "Leviathan Wakes",
                    author = "James S. A. Corey",
                    seriesName = "The Expanse",
                    seriesIndex = 1f,
                    pageCount = 560,
                    readingProgress = 0.42f,
                    isDownloaded = true,
                    isFavorite = true,
                ),
                isDownloading = false,
                onSetStatus = { _, _ -> },
                onToggleFavorite = {},
                onOpenBook = {},
                onDownloadBook = {},
                onRemoveDownload = {},
                onDismiss = {},
            )
        }
    }

    @Test
    fun readerFootnoteReturnPill_largeScale_einkDay() = captureWrapped {
        EInkTheme(nightMode = false, uiFontScalePercent = 140) {
            ReaderFootnoteReturnPill(
                returnAnchor = ReaderReturnAnchor(charOffset = 42, sourcePageNumber = 123456),
                onReturnToText = {},
                onDismissReturn = {},
            )
        }
    }

    @Test
    fun readerTopOverlayBar_largeScale_einkDay() = captureWrapped {
        EInkTheme(nightMode = false, uiFontScalePercent = 140) {
            ReaderTopOverlayBar(
                doc = ReaderDocumentEntity(
                    id = "overlay_large",
                    kind = DocumentKinds.ARTICLE,
                    location = DocumentLocations.LATER,
                    title = "Sample Article",
                ),
                hasToc = true,
                showFormattingSheet = false,
                confirmAction = ConfirmAction.NONE,
                onBack = {},
                onShare = {},
            )
        }
    }

    @Test
    fun readerTableViewer_nonEInkTonal_sepia() = captureFullScreen {
        EInkTheme(
            nightMode = false,
            nonEInkMode = true,
            lightColorTheme = LightColorTheme.SEPIA,
        ) {
            ReaderTableViewerSheet(
                table = DocBlock.TableBlock(
                    caption = RichText.plain("E-Ink Benchmark Matrix"),
                    columnCount = 6,
                    columnAlignments = listOf(
                        TableColumnAlign.START,
                        TableColumnAlign.END,
                        TableColumnAlign.END,
                        TableColumnAlign.END,
                        TableColumnAlign.END,
                        TableColumnAlign.END,
                    ),
                    hasExplicitHeader = true,
                    rows = listOf(
                        TableRow(
                            isHeaderRow = true,
                            cells = listOf("Model", "PPI", "Width", "Height", "RAM", "Mass").map {
                                TableCell(RichText.plain(it), isHeader = true)
                            },
                        ),
                        TableRow(
                            cells = listOf("Kompakt", "240", "480", "800", "3 GB", "156 g").map {
                                TableCell(RichText.plain(it))
                            },
                        ),
                    ),
                ),
                titleLabel = "E-Ink Benchmark Matrix",
                colPage = 0,
                rowPage = 0,
                pinFirstColumn = true,
                nonEInkMode = true,
                formatting = ReaderFormatting(),
                userFonts = emptyList(),
                horizontalCutoutInset = 0.dp,
                canOpenExternalUrls = true,
                allowLinkActionSheetWithoutBrowser = true,
                onColPageChange = {},
                onRowPageChange = {},
                onTogglePinFirstColumn = {},
                onReportPageBounds = { _, _ -> },
                onOpenFootnote = {},
                onJumpToBacklink = { _, _ -> },
                onOpenLink = {},
                onDismiss = {},
            )
        }
    }

    @Test
    fun booksSixRowListPageKompakt() = captureSized(heightDp = 437) {
        BooksSixRowListPageKompaktPreview()
    }

    @Test
    fun booksTwoByTwoGridPageKompakt() = captureSized(heightDp = 437) {
        BooksTwoByTwoGridPageKompaktPreview()
    }

    @Test
    fun articleRowPageEInkDayKompakt() = captureSized(heightDp = 437) {
        ArticleRowPageEInkDayKompaktPreview()
    }

    @Test
    fun articleRowPageEInkNightKompakt() = captureSized(heightDp = 437) {
        ArticleRowPageEInkNightKompaktPreview()
    }

    @Test
    fun articleRowPageSepiaLargeFontKompakt() = captureSized(heightDp = 437) {
        ArticleRowPageSepiaLargeFontKompaktPreview()
    }

    @Test
    fun articleRowPageNavyDarkKompakt() = captureSized(heightDp = 437) {
        ArticleRowPageNavyDarkKompaktPreview()
    }

    @Test
    fun articleRowPageEInkLargeUiFontKompakt() = captureSized(heightDp = 413) {
        ArticleRowPageEInkLargeUiFontKompaktPreview()
    }

    @Test
    fun readerTableViewerDayEInk() = captureFullScreen {
        ReaderTableViewerDayEInkPreview()
    }

    @Test
    fun readerTableViewerNonEInkDark() = captureFullScreen {
        ReaderTableViewerNonEInkDarkPreview()
    }

    @Test
    fun connectReadwiseKompakt() = captureFullScreen {
        ConnectReadwiseKompaktPreview()
    }

    @Test
    fun connectFeedbinKompakt() = captureFullScreen {
        ConnectFeedbinKompaktPreview()
    }

    @Test
    fun connectGReaderKompakt() = captureFullScreen {
        ConnectGReaderKompaktPreview()
    }

    @Test
    fun connectReadwiseMismatchKompakt() = captureFullScreen {
        ConnectReadwiseMismatchKompaktPreview()
    }

    @Test
    fun readerFootnoteBoxEInkKompakt() = captureFullScreen {
        ReaderFootnoteBoxEInkKompaktPreview()
    }

    @Test
    fun readerFootnoteBoxNonEInkDarkKompakt() = captureFullScreen {
        ReaderFootnoteBoxNonEInkDarkKompaktPreview()
    }

    @Test
    fun readerImageAltBadge_einkDay() = captureFullScreen {
        RenderImageAltBadgePreview(nightMode = false, nonEInkMode = false)
    }

    @Test
    fun readerImageAltBadge_einkNight() = captureFullScreen {
        RenderImageAltBadgePreview(nightMode = true, nonEInkMode = false)
    }

    @Test
    fun readerImageAltBadge_nonEInkTonalSepia() = captureFullScreen {
        RenderImageAltBadgePreview(nightMode = false, nonEInkMode = true)
    }

    @Test
    fun readerImageAltBox_einkDay() = captureFullScreen {
        ReaderImageAltBoxEInkDayKompaktPreview()
    }

    @Test
    fun readerImageAltBox_einkNight() = captureFullScreen {
        EInkTheme(nightMode = true) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .background(EInkTheme.colors.background),
            ) {
                ReaderImageAltBox(
                    imageAlt = ImageAltText(
                        primary = "Actually, the orbital mechanics diagram uses logarithmic scale.",
                        secondary = "Orbital velocity chart",
                    ),
                    formatting = ReaderFormatting(),
                    readingFontSelection = EInkFontSelection(EInkFontCatalog.DEFAULT_READING_FONT_ID),
                    userFonts = emptyList(),
                    onDismiss = {},
                )
            }
        }
    }

    @Test
    fun readerImageAltBox_nonEInkTonalSepia() = captureFullScreen {
        ReaderImageAltBoxTonalSepiaKompaktPreview()
    }

    @Test
    fun readerImageAltBox_einkDay_140Scale() = captureFullScreen {
        EInkTheme(nightMode = false, uiFontScalePercent = 140) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .background(EInkTheme.colors.background),
            ) {
                ReaderImageAltBox(
                    imageAlt = ImageAltText(
                        primary = "Actually, the orbital mechanics diagram uses logarithmic scale.",
                        secondary = "Orbital velocity chart",
                    ),
                    formatting = ReaderFormatting(),
                    readingFontSelection = EInkFontSelection(EInkFontCatalog.DEFAULT_READING_FONT_ID),
                    userFonts = emptyList(),
                    onDismiss = {},
                )
            }
        }
    }

    @Composable
    private fun RenderImageAltBadgePreview(
        nightMode: Boolean,
        nonEInkMode: Boolean,
    ) {
        val sampleBitmap = Bitmap.createBitmap(360, 220, Bitmap.Config.ARGB_8888).apply {
            eraseColor(AndroidColor.rgb(210, 210, 210))
        }
        val formatting = ReaderFormatting()
        val page = RenderedPage(
            pageIndex = 0,
            items = listOf(
                PageSlice.ImageSlice(
                    blockIndex = 0,
                    xPx = 40,
                    yPx = 80,
                    widthPx = 400,
                    heightPx = 240,
                    src = "https://imgs.xkcd.com/comics/orbital.png",
                    localPath = "/mem/orbital.png",
                    alt = "Orbital velocity chart",
                    title = "Actually, the orbital mechanics diagram uses logarithmic scale.",
                    isAnimated = true,
                    showAltBadge = true,
                ),
            ),
            startCharOffset = 0,
            endCharOffset = 1,
            contentBottomPx = 360,
            activeChapterTitle = null,
            isFinalPage = false,
        )
        EInkTheme(
            nightMode = nightMode,
            nonEInkMode = nonEInkMode,
            lightColorTheme = LightColorTheme.SEPIA,
        ) {
            val colors = EInkTheme.colors
            val paints = rememberReaderDrawPaints(
                inkArgb = colors.ink.toArgb(),
                secondaryInkArgb = colors.inkSecondary.toArgb(),
                accentArgb = colors.accent.toArgb(),
                formatting = formatting,
            )
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .background(colors.background),
            ) {
                ReaderPageView(
                    page = page,
                    trimTopPx = 0,
                    nonEInkMode = nonEInkMode,
                    shouldPlayAnimation = false,
                    canOpenExternalUrls = true,
                    paints = paints,
                    peekInlineImageBitmap = { sampleBitmap },
                    loadInlineImageBitmap = { null },
                    loadAnimatedMediaFile = { _, _, _ -> null },
                    modifier = Modifier.fillMaxSize(),
                )
            }
        }
    }

    @Test
    fun accountsKompakt() = captureFullScreen {
        AccountsKompaktPreview()
    }

    @Test
    fun finalPageInlineActionBarKompakt() = captureSized(heightDp = 440) {
        FinalPageInlineActionBarKompaktPreview()
    }

    @Test
    fun readerTopOverlayBarFeedSixActionsKompakt() = captureSized(heightDp = 56) {
        ReaderTopOverlayBarFeedSixActionsKompaktPreview()
    }

    @Test
    fun readerTopOverlayBarBookStatusKompakt() = captureSized(heightDp = 56) {
        ReaderTopOverlayBarBookStatusKompaktPreview()
    }

    @Test
    fun readerTopOverlayBarConfirmKompakt() = captureSized(heightDp = 56) {
        ReaderTopOverlayBarConfirmKompaktPreview()
    }

    @Test
    fun readerLinkActionSheetKompakt() = captureFullScreen {
        ReaderLinkActionSheetKompaktPreview()
    }

    @Test
    fun booksSortAndViewSheetKompakt() = captureFullScreen {
        BooksSortAndViewSheetKompaktPreview()
    }

    @Test
    fun booksContinueReadingHomeKompakt() = captureFullScreen {
        BooksContinueReadingHomeKompaktPreview()
    }

    @Test
    fun booksListContinueReadingKompakt() = captureFullScreen {
        BooksListContinueReadingKompaktPreview()
    }

    @Test
    fun laterContinueReadingHomeKompakt() = captureFullScreen {
        LaterContinueReadingHomeKompaktPreview()
    }

    @Test
    fun laterContinueReadingLargeUiFontKompakt() = captureFullScreen {
        LaterContinueReadingLargeUiFontKompaktPreview()
    }

    @Test
    fun unconfiguredFeedHomeKompakt() = captureFullScreen {
        UnconfiguredFeedHomeKompaktPreview()
    }

    @Test
    fun homeFeedInlineActionsEInkDayKompakt() = captureFullScreen {
        HomeFeedInlineActionsEInkDayKompaktPreview()
    }

    @Test
    fun homeFeedInlineActionsEInkNightKompakt() = captureFullScreen {
        HomeFeedInlineActionsEInkNightKompaktPreview()
    }

    @Test
    fun homeLaterSwipeActionsSepiaKompakt() {
        composeRule.setContent {
            HomeLaterSwipeActionsSepiaKompaktPreview()
        }
        composeRule.waitForIdle()
        composeRule.onNodeWithText("Designing Crisp E-Ink Interfaces for Pocket Readers")
            .performTouchInput {
                down(Offset(width * 0.85f, centerY))
                moveTo(Offset(width * 0.30f, centerY))
            }
        composeRule.waitForIdle()
        composeRule.onAllNodesWithText("Archive").assertCountEquals(2)
        composeRule.onRoot().captureRoboImage()
    }

    @Test
    fun homeArchiveInlineActionsLargeUiFontKompakt() = captureFullScreen {
        HomeArchiveInlineActionsLargeUiFontKompaktPreview()
    }

    @Test
    fun continuousScroll_repaginationPreservesScrollPositionAcrossDenseReflowAndExplicitJumpResets() {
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
                    doc = docEntity,
                    parsedDocument = parsed,
                    paginatedDocument = paginated,
                    currentPage = currentPage,
                    formatting = formatting,
                    footerMetricMode = ReaderFooterMetricMode.TIME_LEFT_IN_BOOK,
                    nightModeSetting = NightModeSetting.OFF,
                    nonEInkMode = true,
                    paginationEnabled = false,
                    isDownloading = false,
                    isLoading = false,
                    loadError = null,
                    showOverlay = false,
                    showFormattingSheet = false,
                    confirmAction = ConfirmAction.NONE,
                    readerJumpSeq = jumpSeq,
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
                    onSetFontSizeSp = {},
                    onSetLineHeightMultiplier = {},
                    onSetHorizontalMarginDp = {},
                    onSetVerticalMarginDp = {},
                    onSetJustified = {},
                    onSetNightModeSetting = {},
                    onCycleFooterMetricMode = {},
                    peekInlineImageBitmap = { null },
                    loadInlineImageBitmap = { null },
                )
            }
        }

        composeRule.waitForIdle()
        val initialJostPages = paginated!!.pageCount
        org.junit.Assert.assertTrue("Expected multi-page Jost layout", initialJostPages >= 3)

        fun progressValue(): Float {
            val node = composeRule.onNode(
                androidx.compose.ui.test.SemanticsMatcher.keyIsDefined(SemanticsProperties.ProgressBarRangeInfo),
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
        org.junit.Assert.assertTrue("Expected scrolled progress > 0 after swipe (was $jostProgress)", jostProgress > 0.05f)
        org.junit.Assert.assertTrue("Expected non-zero scroll axis after swipe (was $jostScrollAxis)", jostScrollAxis > 0f)

        // Switch to denser Lato layout -> must NOT jump to top (0, 0) even if currentPage drops toward 0
        formatting = formatting.copy(fontId = "lato", lineHeightMultiplier = 1.1f)
        composeRule.waitForIdle()
        org.junit.Assert.assertTrue(
            "Expected denser Lato pageCount (${paginated!!.pageCount}) < Jost ($initialJostPages)",
            paginated!!.pageCount < initialJostPages,
        )
        val latoProgress = progressValue()
        val latoScrollAxis = verticalScrollValue()
        org.junit.Assert.assertTrue("Expected Lato switch to preserve progress > 0 (was $latoProgress)", latoProgress > 0.03f)
        org.junit.Assert.assertTrue("Expected Lato switch not to snap scroll to 0 (was $latoScrollAxis)", latoScrollAxis > 0f)

        // Round-trip back to Jost without user scrolling must stay near original Jost scroll axis
        formatting = formatting.copy(fontId = "jost", lineHeightMultiplier = 1.6f)
        composeRule.waitForIdle()
        val restoredJostScrollAxis = verticalScrollValue()
        org.junit.Assert.assertTrue(
            "Expected round-trip Jost scroll axis ($restoredJostScrollAxis) close to $jostScrollAxis",
            kotlin.math.abs(restoredJostScrollAxis - jostScrollAxis) < 0.25f * jostScrollAxis.coerceAtLeast(1f) ||
                kotlin.math.abs(restoredJostScrollAxis - jostScrollAxis) < 1f,
        )

        // Explicit jump to Page 0 resets scroll cleanly to top (0f)
        currentPage = 0
        jumpSeq += 1L
        composeRule.waitForIdle()
        org.junit.Assert.assertEquals(0f, verticalScrollValue(), 0.01f)
    }

    @Test
    fun continuousScroll_contentStampReplacementResetsScrollWithoutJumpSeq() {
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
                    doc = docEntity,
                    parsedDocument = parsed,
                    paginatedDocument = paginated,
                    currentPage = currentPage,
                    formatting = formatting,
                    footerMetricMode = ReaderFooterMetricMode.TIME_LEFT_IN_BOOK,
                    nightModeSetting = NightModeSetting.OFF,
                    nonEInkMode = true,
                    paginationEnabled = false,
                    isDownloading = false,
                    isLoading = false,
                    loadError = null,
                    showOverlay = false,
                    showFormattingSheet = false,
                    confirmAction = ConfirmAction.NONE,
                    readerJumpSeq = 0L,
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
                    onSetFontSizeSp = {},
                    onSetLineHeightMultiplier = {},
                    onSetHorizontalMarginDp = {},
                    onSetVerticalMarginDp = {},
                    onSetJustified = {},
                    onSetNightModeSetting = {},
                    onCycleFooterMetricMode = {},
                    peekInlineImageBitmap = { null },
                    loadInlineImageBitmap = { null },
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
        org.junit.Assert.assertTrue("Expected scrolled position before full-article fetch", beforeAxis > 0f)

        // Simulate onFetchFullArticle: same docId & readerJumpSeq=0L, new parsedDocument + currentPage=0
        val oldStamp = paginated!!.contentStamp
        currentPage = 0
        parsed = fullParsed
        composeRule.waitForIdle()
        org.junit.Assert.assertNotEquals("Expected contentStamp to change on full-article replacement", oldStamp, paginated!!.contentStamp)
        val afterAxis = composeRule.onNode(hasScrollToIndexAction())
            .fetchSemanticsNode()
            .config[SemanticsProperties.VerticalScrollAxisRange]
            .value()
        org.junit.Assert.assertEquals(0f, afterAxis, 0.01f)
    }

    private companion object {
        const val CAPTURE_TAG = "screenshot_target"
    }
}
