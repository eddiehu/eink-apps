package com.epod.reader.screenshot

import android.app.Application
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Color as AndroidColor
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.wrapContentSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.unit.dp
import androidx.test.core.app.ApplicationProvider
import com.epod.eink.system.LauncherIconStyle
import com.epod.eink.testutil.prewarmBundledEInkFontsOnce
import com.epod.eink.ui.components.EInkPickerHost
import com.epod.eink.ui.font.EInkFontCatalog
import com.epod.eink.ui.font.EInkFontSelection
import com.epod.eink.ui.theme.DarkColorTheme
import com.epod.eink.ui.theme.EInkTheme
import com.epod.eink.ui.theme.LightColorTheme
import com.epod.eink.ui.theme.NightModeSetting
import com.epod.reader.data.XRayBookStateEntity
import com.epod.reader.data.XRayCacheStats
import com.epod.reader.data.XRayModelCatalog
import com.epod.reader.data.XRayThinkingLevel
import com.epod.reader.engine.XRayBookIndexStatus
import com.epod.reader.engine.XRayEntityCard
import com.epod.reader.engine.XRayEntityCategory
import com.epod.reader.engine.XRayEntityTimelineEntry
import com.epod.reader.engine.XRayMentionExcerpt
import com.epod.reader.ui.WordLookupSheetState
import com.epod.reader.ui.XRayConfigTestStatus
import com.epod.reader.ui.XRayTab
import com.epod.reader.backends.auth.AccountStoreSnapshot
import com.epod.reader.backends.model.AccountId
import com.epod.reader.backends.model.AccountRecord
import com.epod.reader.backends.model.AuthCredentials
import com.epod.reader.backends.model.ProviderType
import com.epod.reader.backends.model.TabSlot
import com.epod.reader.data.BookLibraryOrganizer
import com.epod.reader.data.BookShelfFilter
import com.epod.reader.data.BookSortOption
import com.epod.reader.data.BookViewMode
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
import com.epod.reader.engine.TocEntry
import com.epod.reader.ui.ArticleFilter
import com.epod.reader.ui.ConfirmAction
import com.epod.reader.ui.HomeTab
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
import com.epod.reader.ui.screens.FormattingSheet
import com.epod.reader.ui.screens.HomeArchiveInlineActionsLargeUiFontKompaktPreview
import com.epod.reader.ui.screens.HomeFeedInlineActionsEInkDayKompaktPreview
import com.epod.reader.ui.screens.HomeFeedInlineActionsEInkNightKompaktPreview
import com.epod.reader.ui.screens.HomeLaterSwipeActionsSepiaKompaktPreview
import com.epod.reader.ui.screens.HomeScreen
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
import com.epod.reader.ui.screens.SettingsScreen
import com.epod.reader.ui.screens.TocScreen
import com.epod.reader.ui.screens.UnconfiguredFeedHomeKompaktPreview
import com.epod.reader.ui.screens.WordLookupSheet
import com.epod.reader.ui.screens.XRayConfigScreen
import com.epod.reader.ui.screens.XRayEntityCardSheet
import com.epod.reader.ui.screens.XRayScreen
import com.epod.reader.ui.screens.previewSampleXRayState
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
                seriesBookCount = 9,
                onOpenSeries = {},
                xrayHasApiKey = true,
                onPrepareOrResumeXRay = {},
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
    fun booksContinueReadingHome_einkNight() = captureFullScreen {
        RenderBooksContinueReadingSample(
            bookViewMode = BookViewMode.GRID,
            nightMode = true,
            nonEInkMode = false,
            uiFontScalePercent = 100,
        )
    }

    @Test
    fun booksContinueReadingHome_nonEInkSepia() = captureFullScreen {
        RenderBooksContinueReadingSample(
            bookViewMode = BookViewMode.GRID,
            nightMode = false,
            nonEInkMode = true,
            uiFontScalePercent = 100,
        )
    }

    @Test
    fun booksContinueReadingHome_140Scale_einkDay() = captureFullScreen {
        RenderBooksContinueReadingSample(
            bookViewMode = BookViewMode.GRID,
            nightMode = false,
            nonEInkMode = false,
            uiFontScalePercent = 140,
        )
    }

    @Test
    fun booksListContinueReading_140Scale_einkDay() = captureFullScreen {
        RenderBooksContinueReadingSample(
            bookViewMode = BookViewMode.LIST,
            nightMode = false,
            nonEInkMode = false,
            uiFontScalePercent = 140,
        )
    }

    @Composable
    private fun RenderBooksContinueReadingSample(
        bookViewMode: BookViewMode,
        nightMode: Boolean,
        nonEInkMode: Boolean,
        uiFontScalePercent: Int,
    ) {
        val rwAcc = AccountRecord(
            id = AccountId("readwise_legacy"),
            provider = ProviderType.READWISE,
            displayLabel = "Token \u2022\u2022\u2022\u20224f9a",
            credentials = AuthCredentials.ReadwiseToken("tok", "sha"),
        )
        val expanse1 = ReaderDocumentEntity(
            id = "b1",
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
            id = "b2",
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
            id = "b3",
            tabSlot = TabSlot.BOOKS.name,
            kind = DocumentKinds.BOOK,
            location = DocumentLocations.LATER,
            shelf = "want_to_read",
            title = "Abaddon's Gate",
            author = "James S. A. Corey",
            seriesName = "The Expanse",
            seriesIndex = 3f,
        )
        val solo = ReaderDocumentEntity(
            id = "b4",
            tabSlot = TabSlot.BOOKS.name,
            kind = DocumentKinds.BOOK,
            location = DocumentLocations.LATER,
            shelf = "want_to_read",
            title = "The Name of the Wind",
            author = "Patrick Rothfuss",
            seriesName = "Kingkiller",
            seriesIndex = 1f,
            isDownloaded = true,
        )
        val books = listOf(expanse1, expanse2, expanse3, solo)
        val organized = BookLibraryOrganizer.organizeWithShelfCounts(
            books = books,
            shelf = BookShelfFilter.ACTIVE,
            sortOption = BookSortOption.RECENT_ACTIVITY,
            pinReadingFirst = true,
            stackSeries = true,
            continueReadingBookId = expanse2.id,
        )
        EInkTheme(
            nightMode = nightMode,
            nonEInkMode = nonEInkMode,
            lightColorTheme = LightColorTheme.SEPIA,
            uiFontScalePercent = uiFontScalePercent,
        ) {
            HomeScreen(
                selectedTab = HomeTab.BOOKS,
                articleFilter = ArticleFilter.LATER,
                laterArticles = emptyList(),
                archiveArticles = emptyList(),
                books = books,
                organizedBooks = organized.items,
                continueReadingBook = expanse2,
                bookViewMode = bookViewMode,
                bookShelfCounts = organized.shelfCounts,
                laterPage = 0,
                archivePage = 0,
                booksPage = 0,
                nonEInkMode = nonEInkMode,
                activeDownloads = emptySet(),
                accountSnapshot = AccountStoreSnapshot(
                    legacyMigrationDone = true,
                    accounts = listOf(rwAcc),
                    tabBindings = mapOf(TabSlot.BOOKS to rwAcc.id),
                ),
                onSelectTab = {},
                onSelectArticleFilter = {},
                onLaterPageChange = {},
                onArchivePageChange = {},
                onBooksPageChange = {},
                onResetPageToZero = {},
                onSyncNow = {},
                onOpenSettings = {},
                onOpenDocument = {},
                peekCachedCover = { null },
                loadCoverBitmap = { null },
            )
        }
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
    fun formattingSheet_einkDay() = captureFullScreen {
        RenderFormattingSheetSample(nightMode = false, nonEInkMode = false, uiFontScalePercent = 100)
    }

    @Test
    fun formattingSheet_einkNight() = captureFullScreen {
        RenderFormattingSheetSample(nightMode = true, nonEInkMode = false, uiFontScalePercent = 100)
    }

    @Test
    fun formattingSheet_nonEInkTonal() = captureFullScreen {
        RenderFormattingSheetSample(nightMode = false, nonEInkMode = true, uiFontScalePercent = 100)
    }

    @Test
    fun formattingSheet_140Scale_einkDay() = captureFullScreen {
        RenderFormattingSheetSample(nightMode = false, nonEInkMode = false, uiFontScalePercent = 140)
    }

    private fun captureTocScreen(
        nightMode: Boolean,
        nonEInkMode: Boolean,
        uiFontScalePercent: Int,
    ) {
        composeRule.setContent {
            RenderTocScreenSample(
                nightMode = nightMode,
                nonEInkMode = nonEInkMode,
                uiFontScalePercent = uiFontScalePercent,
            )
        }
        composeRule.waitForIdle()
        composeRule.waitUntil(timeoutMillis = 5_000L) {
            composeRule.onAllNodesWithText("Prologue: The Expanse").fetchSemanticsNodes().isNotEmpty()
        }
        composeRule.waitForIdle()
        composeRule.onRoot().captureRoboImage()
    }

    @Test
    fun tocScreen_einkDay() = captureTocScreen(
        nightMode = false,
        nonEInkMode = false,
        uiFontScalePercent = 100,
    )

    @Test
    fun tocScreen_einkNight() = captureTocScreen(
        nightMode = true,
        nonEInkMode = false,
        uiFontScalePercent = 100,
    )

    @Test
    fun tocScreen_nonEInkTonal() = captureTocScreen(
        nightMode = false,
        nonEInkMode = true,
        uiFontScalePercent = 100,
    )

    @Test
    fun tocScreen_140Scale_einkDay() = captureTocScreen(
        nightMode = false,
        nonEInkMode = false,
        uiFontScalePercent = 140,
    )

    @Test
    fun settingsScreen_einkDay() = captureFullScreen {
        RenderReaderSettingsSample(nightMode = false, nonEInkMode = false, uiFontScalePercent = 100)
    }

    @Test
    fun settingsScreen_einkNight() = captureFullScreen {
        RenderReaderSettingsSample(nightMode = true, nonEInkMode = false, uiFontScalePercent = 100)
    }

    @Test
    fun settingsScreen_nonEInkTonal() = captureFullScreen {
        RenderReaderSettingsSample(nightMode = false, nonEInkMode = true, uiFontScalePercent = 100)
    }

    @Test
    fun settingsScreen_140Scale_einkDay() = captureFullScreen {
        RenderReaderSettingsSample(nightMode = false, nonEInkMode = false, uiFontScalePercent = 140)
    }

    @Test
    fun readerTextPage_einkDay() = captureFullScreen {
        RenderReaderTextPageSample(nightMode = false, uiFontScalePercent = 100)
    }

    @Test
    fun readerTextPage_einkNight() = captureFullScreen {
        RenderReaderTextPageSample(nightMode = true, uiFontScalePercent = 100)
    }

    @Test
    fun readerTextPage_140Scale_einkDay() = captureFullScreen {
        RenderReaderTextPageSample(nightMode = false, uiFontScalePercent = 140)
    }

    @Test
    fun readerTopOverlayBar_bookXRay_einkDay() = captureSized(heightDp = 56) {
        RenderBookTopBarSample(nightMode = false, nonEInkMode = false, uiFontScalePercent = 100)
    }

    @Test
    fun readerTopOverlayBar_bookXRay_einkNight() = captureSized(heightDp = 56) {
        RenderBookTopBarSample(nightMode = true, nonEInkMode = false, uiFontScalePercent = 100)
    }

    @Test
    fun readerTopOverlayBar_bookXRay_nonEInkTonalLight() = captureSized(heightDp = 56) {
        RenderBookTopBarSample(nightMode = false, nonEInkMode = true, uiFontScalePercent = 100)
    }

    @Test
    fun readerTopOverlayBar_bookXRay_nonEInkTonalDark() = captureSized(heightDp = 56) {
        RenderBookTopBarSample(nightMode = true, nonEInkMode = true, uiFontScalePercent = 100)
    }

    @Test
    fun readerTopOverlayBar_bookXRay_140Scale_einkDay() = captureSized(heightDp = 64) {
        RenderBookTopBarSample(nightMode = false, nonEInkMode = false, uiFontScalePercent = 140)
    }

    @Test
    fun xrayConfigScreen_einkDay() = captureFullScreen {
        RenderXRayConfigSample(nightMode = false, nonEInkMode = false, uiFontScalePercent = 100)
    }

    @Test
    fun xrayConfigScreen_einkNight() = captureFullScreen {
        RenderXRayConfigSample(nightMode = true, nonEInkMode = false, uiFontScalePercent = 100)
    }

    @Test
    fun xrayConfigScreen_nonEInkTonalLight() = captureFullScreen {
        RenderXRayConfigSample(nightMode = false, nonEInkMode = true, uiFontScalePercent = 100)
    }

    @Test
    fun xrayConfigScreen_nonEInkTonalDark() = captureFullScreen {
        RenderXRayConfigSample(nightMode = true, nonEInkMode = true, uiFontScalePercent = 100)
    }

    @Test
    fun xrayConfigScreen_140Scale_einkDay() = captureFullScreen {
        RenderXRayConfigSample(nightMode = false, nonEInkMode = false, uiFontScalePercent = 140)
    }

    @Test
    fun xrayConfigScreen_customThinking_einkDay() = captureFullScreen {
        RenderXRayConfigSample(
            nightMode = false,
            nonEInkMode = false,
            uiFontScalePercent = 100,
            modelId = "gemini-4-carbon",
            thinkingLevel = XRayThinkingLevel.MEDIUM,
        )
    }

    @Test
    fun xrayConfigScreen_customThinking_einkNight() = captureFullScreen {
        RenderXRayConfigSample(
            nightMode = true,
            nonEInkMode = false,
            uiFontScalePercent = 100,
            modelId = "gemini-4-carbon",
            thinkingLevel = XRayThinkingLevel.HIGH,
        )
    }

    @Test
    fun xrayConfigScreen_customThinking_nonEInkTonalLight() = captureFullScreen {
        RenderXRayConfigSample(
            nightMode = false,
            nonEInkMode = true,
            uiFontScalePercent = 100,
            modelId = "gemini-4-carbon",
            thinkingLevel = XRayThinkingLevel.LOW,
        )
    }

    @Test
    fun xrayConfigScreen_customThinking_nonEInkTonalDark() = captureFullScreen {
        RenderXRayConfigSample(
            nightMode = true,
            nonEInkMode = true,
            uiFontScalePercent = 100,
            modelId = "gemini-4-carbon",
            thinkingLevel = XRayThinkingLevel.AUTO,
        )
    }

    @Test
    fun xrayConfigScreen_customThinking_140Scale_einkDay() = captureFullScreen {
        RenderXRayConfigSample(
            nightMode = false,
            nonEInkMode = false,
            uiFontScalePercent = 140,
            modelId = "gemini-4-carbon",
            thinkingLevel = XRayThinkingLevel.MEDIUM,
        )
    }

    private fun captureXRayScreen(
        tab: XRayTab,
        nightMode: Boolean,
        nonEInkMode: Boolean,
        uiFontScalePercent: Int,
    ) {
        composeRule.setContent {
            RenderXRayScreenSample(
                tab = tab,
                nightMode = nightMode,
                nonEInkMode = nonEInkMode,
                uiFontScalePercent = uiFontScalePercent,
            )
        }
        composeRule.waitForIdle()
        val expectedText = if (tab == XRayTab.RECAP) "Honor Is Dead" else "Slave assigned"
        composeRule.waitUntil(timeoutMillis = 5_000L) {
            composeRule.onAllNodesWithText(expectedText, substring = true).fetchSemanticsNodes().isNotEmpty()
        }
        composeRule.waitForIdle()
        composeRule.onRoot().captureRoboImage()
    }

    @Test
    fun xrayScreenRecap_einkDay() = captureXRayScreen(XRayTab.RECAP, nightMode = false, nonEInkMode = false, uiFontScalePercent = 100)

    @Test
    fun xrayScreenRecap_einkNight() = captureXRayScreen(XRayTab.RECAP, nightMode = true, nonEInkMode = false, uiFontScalePercent = 100)

    @Test
    fun xrayScreenRecap_nonEInkTonalLight() = captureXRayScreen(XRayTab.RECAP, nightMode = false, nonEInkMode = true, uiFontScalePercent = 100)

    @Test
    fun xrayScreenRecap_nonEInkTonalDark() = captureXRayScreen(XRayTab.RECAP, nightMode = true, nonEInkMode = true, uiFontScalePercent = 100)

    @Test
    fun xrayScreenRecap_140Scale_einkDay() = captureXRayScreen(XRayTab.RECAP, nightMode = false, nonEInkMode = false, uiFontScalePercent = 140)

    @Test
    fun xrayScreenIndex_einkDay() = captureXRayScreen(XRayTab.INDEX, nightMode = false, nonEInkMode = false, uiFontScalePercent = 100)

    @Test
    fun xrayScreenIndex_einkNight() = captureXRayScreen(XRayTab.INDEX, nightMode = true, nonEInkMode = false, uiFontScalePercent = 100)

    @Test
    fun xrayScreenIndex_nonEInkTonalLight() = captureXRayScreen(XRayTab.INDEX, nightMode = false, nonEInkMode = true, uiFontScalePercent = 100)

    @Test
    fun xrayScreenIndex_nonEInkTonalDark() = captureXRayScreen(XRayTab.INDEX, nightMode = true, nonEInkMode = true, uiFontScalePercent = 100)

    @Test
    fun xrayScreenIndex_140Scale_einkDay() = captureXRayScreen(XRayTab.INDEX, nightMode = false, nonEInkMode = false, uiFontScalePercent = 140)

    private fun captureXRayPartialWindowScreen(
        nightMode: Boolean,
        nonEInkMode: Boolean,
        uiFontScalePercent: Int,
    ) {
        composeRule.setContent {
            val base = previewSampleXRayState(XRayTab.RECAP)
            val partialState = base.copy(
                bookStatesByDocId = mapOf(
                    "book_1" to XRayBookStateEntity(
                        docId = "book_1",
                        contentHash = "abc",
                        modelId = XRayModelCatalog.FLASH_MODEL_ID,
                        status = XRayBookIndexStatus.READY.name,
                        totalBlocks = 34,
                        completedBlocks = 8,
                        estimatedTokens = 90_000,
                        updatedAtMs = 1_000L,
                        targetBlocks = 8,
                    ),
                ),
                recapSnapshot = base.recapSnapshot!!.copy(
                    status = XRayBookIndexStatus.READY,
                    totalBlocks = 34,
                    completedBlocks = 8,
                    targetBlocks = 8,
                    effectiveCutoff = 2,
                ),
            )
            EInkTheme(
                nightMode = nightMode,
                nonEInkMode = nonEInkMode,
                lightColorTheme = LightColorTheme.SEPIA,
                darkColorTheme = DarkColorTheme.NAVY,
                uiFontScalePercent = uiFontScalePercent,
            ) {
                XRayScreen(
                    bookId = "book_1",
                    bookTitle = "The Way of Kings",
                    xrayState = partialState,
                    isOnline = true,
                    canRefineOnline = true,
                    onBack = {},
                    onOpenConfig = {},
                    onSelectTab = {},
                    onSelectRecapMode = {},
                    onStepRecentBlock = {},
                    onRecapPageChange = {},
                    onRecapTotalPagesChange = {},
                    onSelectEntityFilter = {},
                    onSearchQueryChanged = {},
                    onIndexPageChange = {},
                    onIndexTotalPagesChange = {},
                    onOpenEntityCard = {},
                    onDismissEntityCard = {},
                    onPrepareOrResume = {},
                    onIndexFullBook = {},
                    onPauseIndexing = {},
                    onClearBookXRay = {},
                    onConfirmCellular = {},
                    onDismissCellularConfirm = {},
                    onRefineCurrentChapter = {},
                    onRefineExactSession = {},
                    nonEInkMode = nonEInkMode,
                )
            }
        }
        composeRule.waitForIdle()
        composeRule.waitUntil(timeoutMillis = 5_000L) {
            composeRule.onAllNodesWithText("Index Full Book").fetchSemanticsNodes().isNotEmpty() &&
                composeRule.onAllNodesWithText("Honor Is Dead", substring = true).fetchSemanticsNodes().isNotEmpty()
        }
        composeRule.waitForIdle()
        composeRule.onRoot().captureRoboImage()
    }

    @Test
    fun xrayScreenPartialWindow_einkDay() = captureXRayPartialWindowScreen(nightMode = false, nonEInkMode = false, uiFontScalePercent = 100)

    @Test
    fun xrayScreenPartialWindow_einkNight() = captureXRayPartialWindowScreen(nightMode = true, nonEInkMode = false, uiFontScalePercent = 100)

    @Test
    fun xrayScreenPartialWindow_nonEInkTonalLight() = captureXRayPartialWindowScreen(nightMode = false, nonEInkMode = true, uiFontScalePercent = 100)

    @Test
    fun xrayScreenPartialWindow_nonEInkTonalDark() = captureXRayPartialWindowScreen(nightMode = true, nonEInkMode = true, uiFontScalePercent = 100)

    @Test
    fun xrayScreenPartialWindow_140Scale_einkDay() = captureXRayPartialWindowScreen(nightMode = false, nonEInkMode = false, uiFontScalePercent = 140)

    @Test
    fun xrayEntityCardSheet_einkDay() = captureFullScreen {
        RenderXRayEntityCardSample(nightMode = false, nonEInkMode = false, uiFontScalePercent = 100)
    }

    @Test
    fun xrayEntityCardSheet_einkNight() = captureFullScreen {
        RenderXRayEntityCardSample(nightMode = true, nonEInkMode = false, uiFontScalePercent = 100)
    }

    @Test
    fun xrayEntityCardSheet_nonEInkTonalLight() = captureFullScreen {
        RenderXRayEntityCardSample(nightMode = false, nonEInkMode = true, uiFontScalePercent = 100)
    }

    @Test
    fun xrayEntityCardSheet_nonEInkTonalDark() = captureFullScreen {
        RenderXRayEntityCardSample(nightMode = true, nonEInkMode = true, uiFontScalePercent = 100)
    }

    @Test
    fun xrayEntityCardSheet_140Scale_einkDay() = captureFullScreen {
        RenderXRayEntityCardSample(nightMode = false, nonEInkMode = false, uiFontScalePercent = 140)
    }

    @Test
    fun wordLookupSheet_einkDay() = captureFullScreen {
        RenderWordLookupSample(nightMode = false, nonEInkMode = false, uiFontScalePercent = 100)
    }

    @Test
    fun wordLookupSheet_einkNight() = captureFullScreen {
        RenderWordLookupSample(nightMode = true, nonEInkMode = false, uiFontScalePercent = 100)
    }

    @Test
    fun wordLookupSheet_nonEInkTonalLight() = captureFullScreen {
        RenderWordLookupSample(nightMode = false, nonEInkMode = true, uiFontScalePercent = 100)
    }

    @Test
    fun wordLookupSheet_nonEInkTonalDark() = captureFullScreen {
        RenderWordLookupSample(nightMode = true, nonEInkMode = true, uiFontScalePercent = 100)
    }

    @Test
    fun wordLookupSheet_140Scale_einkDay() = captureFullScreen {
        RenderWordLookupSample(nightMode = false, nonEInkMode = false, uiFontScalePercent = 140)
    }

    @Composable
    private fun RenderBookTopBarSample(
        nightMode: Boolean,
        nonEInkMode: Boolean,
        uiFontScalePercent: Int,
    ) {
        EInkTheme(
            nightMode = nightMode,
            nonEInkMode = nonEInkMode,
            lightColorTheme = LightColorTheme.SEPIA,
            darkColorTheme = DarkColorTheme.NAVY,
            uiFontScalePercent = uiFontScalePercent,
        ) {
            EInkPickerHost {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .background(EInkTheme.colors.background),
                ) {
                    ReaderTopOverlayBar(
                        doc = ReaderDocumentEntity(
                            id = "preview_book_xray",
                            kind = DocumentKinds.BOOK,
                            location = DocumentLocations.ARCHIVE,
                            shelf = "finished",
                            title = "The Way of Kings",
                            isFavorite = true,
                        ),
                        hasToc = true,
                        showFormattingSheet = false,
                        confirmAction = ConfirmAction.NONE,
                        onBack = {},
                        onOpenXRay = {},
                    )
                }
            }
        }
    }

    @Composable
    private fun RenderXRayConfigSample(
        nightMode: Boolean,
        nonEInkMode: Boolean,
        uiFontScalePercent: Int,
        modelId: String = XRayModelCatalog.FLASH_MODEL_ID,
        thinkingLevel: XRayThinkingLevel = XRayThinkingLevel.AUTO,
    ) {
        EInkTheme(
            nightMode = nightMode,
            nonEInkMode = nonEInkMode,
            lightColorTheme = LightColorTheme.SEPIA,
            darkColorTheme = DarkColorTheme.NAVY,
            uiFontScalePercent = uiFontScalePercent,
        ) {
            XRayConfigScreen(
                hasApiKey = true,
                apiKeyInput = "",
                modelId = modelId,
                autoIndexOnWifi = true,
                testStatus = XRayConfigTestStatus.Success(
                    if (modelId == XRayModelCatalog.FLASH_MODEL_ID) {
                        "Verified \u00B7 gemini-3-flash-preview"
                    } else {
                        "Verified \u00B7 $modelId"
                    },
                ),
                cacheStats = XRayCacheStats(
                    indexedBookCount = 3,
                    readyBookCount = 2,
                    totalBlockCount = 42,
                    totalEntityCount = 118,
                    estimatedBytes = 94_208L,
                ),
                isClearingAllData = false,
                thinkingLevel = thinkingLevel,
                onApiKeyInputChanged = {},
                onSaveApiKey = {},
                onClearApiKey = {},
                onTestApiKey = {},
                onSelectModelPreset = {},
                onSelectModelId = {},
                onSetAutoIndexOnWifi = {},
                onClearAllData = {},
                onBack = {},
            )
        }
    }

    @Composable
    private fun RenderXRayScreenSample(
        tab: XRayTab,
        nightMode: Boolean,
        nonEInkMode: Boolean,
        uiFontScalePercent: Int,
    ) {
        EInkTheme(
            nightMode = nightMode,
            nonEInkMode = nonEInkMode,
            lightColorTheme = LightColorTheme.SEPIA,
            darkColorTheme = DarkColorTheme.NAVY,
            uiFontScalePercent = uiFontScalePercent,
        ) {
            XRayScreen(
                bookId = "book_1",
                bookTitle = "The Way of Kings",
                xrayState = previewSampleXRayState(tab),
                isOnline = true,
                canRefineOnline = true,
                onBack = {},
                onOpenConfig = {},
                onSelectTab = {},
                onSelectRecapMode = {},
                onStepRecentBlock = {},
                onRecapPageChange = {},
                onRecapTotalPagesChange = {},
                onSelectEntityFilter = {},
                onSearchQueryChanged = {},
                onIndexPageChange = {},
                onIndexTotalPagesChange = {},
                onOpenEntityCard = {},
                onDismissEntityCard = {},
                onPrepareOrResume = {},
                onPauseIndexing = {},
                onClearBookXRay = {},
                onConfirmCellular = {},
                onDismissCellularConfirm = {},
                onRefineCurrentChapter = {},
                onRefineExactSession = {},
                nonEInkMode = nonEInkMode,
            )
        }
    }

    @Composable
    private fun RenderXRayEntityCardSample(
        nightMode: Boolean,
        nonEInkMode: Boolean,
        uiFontScalePercent: Int,
    ) {
        EInkTheme(
            nightMode = nightMode,
            nonEInkMode = nonEInkMode,
            lightColorTheme = LightColorTheme.SEPIA,
            darkColorTheme = DarkColorTheme.NAVY,
            uiFontScalePercent = uiFontScalePercent,
        ) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .background(EInkTheme.colors.background),
            ) {
                XRayEntityCardSheet(
                    card = XRayEntityCard(
                        entityId = "kaladin",
                        category = XRayEntityCategory.CHARACTER,
                        canonicalName = "Kaladin Stormblessed",
                        aliases = listOf("Bridgeboy", "Kal"),
                        firstBlockIndex = 1,
                        latestBio = "Former army surgeon turned spearman enslaved in Bridge Four on the Shattered Plains.",
                        timeline = listOf(
                            XRayEntityTimelineEntry(
                                blockIndex = 4,
                                blockTitle = "Chapter 4: The Chasm",
                                bioSnapshot = "",
                                eventInBlock = "Led Bridge Four through the chasm run.",
                            ),
                            XRayEntityTimelineEntry(
                                blockIndex = 1,
                                blockTitle = "Chapter 1: Honor Is Dead",
                                bioSnapshot = "",
                                eventInBlock = "Arrived at the Shattered Plains in a slave wagon.",
                            ),
                        ),
                        lastSeenBlockIndex = 4,
                    ),
                    onDismiss = {},
                )
            }
        }
    }

    @Composable
    private fun RenderWordLookupSample(
        nightMode: Boolean,
        nonEInkMode: Boolean,
        uiFontScalePercent: Int,
    ) {
        EInkTheme(
            nightMode = nightMode,
            nonEInkMode = nonEInkMode,
            lightColorTheme = LightColorTheme.SEPIA,
            darkColorTheme = DarkColorTheme.NAVY,
            uiFontScalePercent = uiFontScalePercent,
        ) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .background(EInkTheme.colors.background),
            ) {
                WordLookupSheet(
                    state = WordLookupSheetState(
                        docId = "book_1",
                        tappedWord = "Highstorm",
                        expandedPhrase = "Highstorm",
                        globalCharOffset = 1800,
                        priorExcerpts = listOf(
                            XRayMentionExcerpt(
                                blockIndex = 0,
                                globalCharOffset = 420,
                                chapterTitle = "Prologue",
                                snippet = "…sheltered beneath the leeward stone before the Highstorm wall of wind struck the ridge…",
                                matchStartInSnippet = 48,
                                matchEndInSnippet = 57,
                            ),
                        ),
                        hasApiKey = true,
                        isOnline = true,
                    ),
                    onExplainOnline = {},
                    onDismiss = {},
                )
            }
        }
    }

    @Composable
    private fun RenderFormattingSheetSample(
        nightMode: Boolean,
        nonEInkMode: Boolean,
        uiFontScalePercent: Int,
    ) {
        EInkTheme(
            nightMode = nightMode,
            nonEInkMode = nonEInkMode,
            lightColorTheme = LightColorTheme.SEPIA,
            uiFontScalePercent = uiFontScalePercent,
        ) {
            FormattingSheet(
                formatting = ReaderFormatting(),
                nightModeSetting = if (nightMode) NightModeSetting.ON else NightModeSetting.OFF,
                nonEInkMode = nonEInkMode,
                onSetFontSizeSp = {},
                onSetLineHeightMultiplier = {},
                onSetHorizontalMarginDp = {},
                onSetVerticalMarginDp = {},
                onSetJustified = {},
                onSetNightModeSetting = {},
            )
        }
    }

    @Composable
    private fun RenderTocScreenSample(
        nightMode: Boolean,
        nonEInkMode: Boolean,
        uiFontScalePercent: Int,
    ) {
        val toc = listOf(
            TocEntry(title = "Prologue: The Expanse", blockIndex = 0, charOffset = 0, depth = 0),
            TocEntry(title = "Chapter 1: Ceres Station", blockIndex = 1, charOffset = 400, depth = 0),
            TocEntry(title = "Section 1.1: Ice Haulers", blockIndex = 2, charOffset = 900, depth = 1),
            TocEntry(title = "Chapter 2: The Canterbury", blockIndex = 3, charOffset = 1500, depth = 0),
        )
        EInkTheme(
            nightMode = nightMode,
            nonEInkMode = nonEInkMode,
            lightColorTheme = LightColorTheme.SEPIA,
            uiFontScalePercent = uiFontScalePercent,
        ) {
            TocScreen(
                toc = toc,
                parsedDocument = null,
                currentCharOffset = 450,
                tocPage = 0,
                tocTotalPages = 1,
                onBack = {},
                onTocPageChange = {},
                onTocTotalPagesChange = {},
                onSelectEntry = {},
            )
        }
    }

    @Composable
    private fun RenderReaderSettingsSample(
        nightMode: Boolean,
        nonEInkMode: Boolean,
        uiFontScalePercent: Int,
    ) {
        EInkTheme(
            nightMode = nightMode,
            nonEInkMode = nonEInkMode,
            lightColorTheme = LightColorTheme.SEPIA,
            uiFontScalePercent = uiFontScalePercent,
        ) {
            SettingsScreen(
                nightModeSetting = if (nightMode) NightModeSetting.ON else NightModeSetting.OFF,
                wifiOnlyDownloads = true,
                postSessionsToFeed = false,
                nonEInkMode = nonEInkMode,
                lightColorTheme = LightColorTheme.SEPIA,
                onBack = {},
                onSetWifiOnlyDownloads = {},
                onSetPostSessionsToFeed = {},
                onSetNonEInkMode = {},
                onOpenAppearance = {},
                uiFontSummary = if (uiFontScalePercent == 100) "Lato" else "Lato \u00B7 $uiFontScalePercent%",
                onOpenUiFontPicker = {},
                onOpenDevSettings = {},
                accountsButtonLabel = "Accounts (2)",
                xRaySummary = "Not Set",
                showPostToFeed = true,
            )
        }
    }

    @Composable
    private fun RenderReaderTextPageSample(
        nightMode: Boolean,
        uiFontScalePercent: Int,
    ) {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val engine = PageLayoutEngine(AndroidStaticLayoutMeasurer(context))
        val docEntity = ReaderDocumentEntity(
            id = "sample-text-page",
            kind = DocumentKinds.BOOK,
            location = DocumentLocations.LATER,
            title = "Designing Calm Pocket Readers",
            author = "E-Pod Press",
        )
        val parsed = ParsedDocument.create(
            docId = docEntity.id,
            title = docEntity.title,
            author = docEntity.author,
            blocks = listOf(
                DocBlock.Heading(level = 1, text = RichText.plain("Chapter 1: Static Typesetting")),
                DocBlock.Paragraph(
                    RichText.plain(
                        "Carta 1300 displays reward deliberate contrast, generous line spacing, and clean margins. Each paginated spread renders deterministically without scroll inertia or subpixel shimmer.",
                    ),
                ),
                DocBlock.Paragraph(
                    RichText.plain(
                        "When text stays still between page flips, reading feels like ink pressed onto matte paper rather than glowing glass.",
                    ),
                ),
            ),
        )
        val formatting = ReaderFormatting(fontSizeSp = 18)
        var paginated by androidx.compose.runtime.remember { mutableStateOf<PaginatedDocument?>(null) }

        EInkTheme(
            nightMode = nightMode,
            uiFontScalePercent = uiFontScalePercent,
        ) {
            ReaderScreen(
                doc = docEntity,
                parsedDocument = parsed,
                paginatedDocument = paginated,
                currentPage = 0,
                formatting = formatting,
                footerMetricMode = ReaderFooterMetricMode.PAGES_LEFT_IN_BOOK,
                nightModeSetting = if (nightMode) NightModeSetting.ON else NightModeSetting.OFF,
                nonEInkMode = false,
                paginationEnabled = true,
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
                statusClockBatteryLabelOverride = "9:42 AM \u00B7 87%",
            )
        }
    }

    private companion object {
        const val CAPTURE_TAG = "screenshot_target"
    }
}
