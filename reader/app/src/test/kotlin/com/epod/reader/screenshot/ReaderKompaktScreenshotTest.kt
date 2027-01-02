package com.epod.reader.screenshot

import android.app.Application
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
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.unit.dp
import com.epod.eink.ui.font.EInkFontCatalog
import com.epod.eink.ui.font.EInkFontSelection
import com.epod.eink.test.createKompaktComposeRule
import com.epod.eink.ui.theme.DarkColorTheme
import com.epod.eink.ui.theme.EInkTheme
import com.epod.eink.ui.theme.LightColorTheme
import com.epod.reader.data.db.XRayBookStateEntity
import com.epod.reader.data.xray.XRayModelCatalog
import com.epod.reader.data.xray.XRayThinkingLevel
import com.epod.reader.engine.xray.XRayBookIndexStatus
import com.epod.reader.ui.state.XRayTab
import com.epod.reader.backends.auth.AccountStoreSnapshot
import com.epod.reader.backends.model.AccountId
import com.epod.reader.backends.model.AccountRecord
import com.epod.reader.backends.model.AuthCredentials
import com.epod.reader.backends.model.ProviderType
import com.epod.reader.backends.model.TabSlot
import com.epod.reader.data.db.BookLibraryOrganizer
import com.epod.reader.data.db.BookShelfFilter
import com.epod.reader.data.db.BookSortOption
import com.epod.reader.data.db.BookViewMode
import com.epod.reader.data.db.DocumentKinds
import com.epod.reader.data.db.DocumentLocations
import com.epod.reader.data.db.ReaderDocumentEntity
import com.epod.reader.engine.model.DocBlock
import com.epod.reader.engine.model.ImageAltText
import com.epod.reader.engine.model.PageSlice
import com.epod.reader.engine.model.ReaderFormatting
import com.epod.reader.engine.model.RenderedPage
import com.epod.reader.engine.model.RichText
import com.epod.reader.engine.model.TableCell
import com.epod.reader.engine.model.TableColumnAlign
import com.epod.reader.engine.model.TableRow
import com.epod.reader.ui.state.ArticleFilter
import com.epod.reader.ui.state.HomeTab
import com.epod.reader.ui.state.ReaderReturnAnchor
import com.epod.reader.ui.state.ReaderShareSheetState
import com.epod.reader.ui.state.RemoteProgressSyncSheetState
import com.epod.reader.ui.components.ReaderInlineTableKompaktPreview
import com.epod.reader.ui.components.ReaderPageView
import com.epod.reader.ui.components.ReaderSocialEmbedCardKompaktPreview
import com.epod.reader.ui.components.rememberReaderDrawPaints
import com.epod.reader.ui.screens.AccountsKompaktPreview
import com.epod.reader.ui.screens.ArticleRowPageEInkDayKompaktPreview
import com.epod.reader.ui.screens.ArticleRowPageEInkLargeUiFontKompaktPreview
import com.epod.reader.ui.screens.ArticleRowPageEInkNightKompaktPreview
import com.epod.reader.ui.screens.ArticleRowPageSepiaLargeFontKompaktPreview
import com.epod.reader.ui.screens.BookDetailsSheet
import com.epod.reader.ui.screens.BooksSixRowListPageKompaktPreview
import com.epod.reader.ui.screens.BooksSortAndViewSheetKompaktPreview
import com.epod.reader.ui.screens.BooksThreeByTwoGridPageKompaktPreview
import com.epod.reader.ui.screens.BooksTwoByTwoGridPageKompaktPreview
import com.epod.reader.ui.screens.ConnectGReaderKompaktPreview
import com.epod.reader.ui.screens.ConnectMinifluxKompaktPreview
import com.epod.reader.ui.screens.ConnectReadwiseKompaktPreview
import com.epod.reader.ui.screens.ConnectReadwiseMismatchKompaktPreview
import com.epod.reader.ui.screens.FinalPageInlineActionBarKompaktPreview
import com.epod.reader.ui.screens.HomeFeedInlineActionsEInkDayKompaktPreview
import com.epod.reader.ui.screens.HomeLaterSwipeActionsSepiaKompaktPreview
import com.epod.reader.ui.screens.HomeScreen
import com.epod.reader.ui.screens.LaterContinueReadingLargeUiFontKompaktPreview
import com.epod.reader.ui.screens.ReaderFootnoteBoxEInkKompaktPreview
import com.epod.reader.ui.screens.ReaderFootnoteReturnPill
import com.epod.reader.ui.screens.ReaderImageAltBox
import com.epod.reader.ui.screens.ReaderImageAltBoxEInkDayKompaktPreview
import com.epod.reader.ui.screens.ReaderLinkActionSheetKompaktPreview
import com.epod.reader.ui.screens.ReaderShareActionSheet
import com.epod.reader.ui.screens.ReaderTableViewerDayEInkPreview
import com.epod.reader.ui.screens.ReaderTableViewerSheet
import com.epod.reader.ui.screens.ReaderTopOverlayBarConfirmKompaktPreview
import com.epod.reader.ui.screens.ReaderTopOverlayBarFeedSixActionsKompaktPreview
import com.epod.reader.ui.screens.RemoteProgressSyncSheet
import com.epod.reader.ui.screens.UnconfiguredFeedHomeKompaktPreview
import com.epod.reader.ui.screens.XRayScreen
import com.epod.reader.ui.screens.previewSampleXRayState
import com.github.takahirom.roborazzi.captureRoboImage
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import com.epod.reader.ui.screens.HomeBooksActions
import com.epod.reader.ui.screens.HomeLaterActions
import com.epod.reader.ui.screens.HomeMediaLoaders
import com.epod.reader.ui.screens.HomeNavigationActions
import com.epod.reader.ui.screens.HomeScreenState

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], qualifiers = "w320dp-h533dp-hdpi", application = Application::class)
class ReaderKompaktScreenshotTest {

    @get:Rule
    val composeRule = createKompaktComposeRule(prewarmFonts = true, fixedLocaleUtc = true)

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
    fun booksThreeByTwoGridPageKompakt() = captureSized(heightDp = 437) {
        BooksThreeByTwoGridPageKompaktPreview()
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
    fun articleRowPageEInkLargeUiFontKompakt() = captureSized(heightDp = 413) {
        ArticleRowPageEInkLargeUiFontKompaktPreview()
    }

    @Test
    fun readerTableViewerDayEInk() = captureFullScreen {
        ReaderTableViewerDayEInkPreview()
    }

    @Test
    fun connectReadwiseKompakt() = captureFullScreen {
        ConnectReadwiseKompaktPreview()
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
    fun connectMiniflux_einkDay() = captureFullScreen {
        ConnectMinifluxKompaktPreview()
    }

    @Test
    fun connectMiniflux_140Scale_einkDay() = captureFullScreen {
        RenderConnectMinifluxSample(uiFontScalePercent = 140)
    }

    @Test
    fun readerFootnoteBoxEInkKompakt() = captureFullScreen {
        ReaderFootnoteBoxEInkKompaktPreview()
    }

    @Test
    fun readerImageAltBadge_einkDay() = captureFullScreen {
        RenderImageAltBadgePreview(nightMode = false, nonEInkMode = false)
    }

    @Test
    fun readerImageAltBox_einkDay() = captureFullScreen {
        ReaderImageAltBoxEInkDayKompaktPreview()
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
    fun readerTopOverlayBarConfirmKompakt() = captureSized(heightDp = 56) {
        ReaderTopOverlayBarConfirmKompaktPreview()
    }

    @Test
    fun readerLinkActionSheetKompakt() = captureFullScreen {
        ReaderLinkActionSheetKompaktPreview()
    }

    @Test
    fun readerShareSheetMiniflux_einkDay() = captureFullScreen {
        RenderMinifluxShareSheetSample(uiFontScalePercent = 100)
    }

    @Test
    fun readerShareSheetMiniflux_140Scale_einkDay() = captureFullScreen {
        RenderMinifluxShareSheetSample(uiFontScalePercent = 140)
    }

    @Test
    fun remoteProgressSyncSheet_einkDay() = captureFullScreen {
        RenderRemoteProgressSyncSheetSample(uiFontScalePercent = 100)
    }

    @Test
    fun remoteProgressSyncSheet_140Scale_einkDay() = captureFullScreen {
        RenderRemoteProgressSyncSheetSample(uiFontScalePercent = 140)
    }

    @Composable
    private fun RenderRemoteProgressSyncSheetSample(uiFontScalePercent: Int) {
        EInkTheme(
            nightMode = false,
            nonEInkMode = false,
            uiFontScalePercent = uiFontScalePercent,
        ) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .background(EInkTheme.colors.background),
            ) {
                RemoteProgressSyncSheet(
                    state = RemoteProgressSyncSheetState(
                        docId = "book_sync_sample",
                        currentProgress = 0.14f,
                        remoteProgress = 0.42f,
                        currentChapterTitle = "Chapter 3: The Long Road",
                        targetChapterTitle = "Chapter 8: Across the Northern Sea",
                    ),
                    onJumpToRemoteProgress = {},
                    onDismiss = {},
                )
            }
        }
    }

    @Composable
    private fun RenderMinifluxShareSheetSample(uiFontScalePercent: Int) {
        EInkTheme(
            nightMode = false,
            nonEInkMode = false,
            uiFontScalePercent = uiFontScalePercent,
        ) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .background(EInkTheme.colors.background),
            ) {
                ReaderShareActionSheet(
                    state = ReaderShareSheetState(
                        docId = "mf_1:401",
                        title = "Designing Crisp E-Ink Reading Interfaces for Handheld Devices",
                        originalUrl = "https://blog.example.com/posts/eink-reading-interfaces",
                        publicShareUrl = "https://reader.miniflux.app/share/code_401_abc",
                    ),
                    onShareOriginal = {},
                    onSharePublicLink = {},
                    onCopyPublicLink = {},
                    onRevokePublicLink = {},
                    onDismiss = {},
                )
            }
        }
    }

    @Test
    fun booksSortAndViewSheetKompakt() = captureFullScreen {
        BooksSortAndViewSheetKompaktPreview()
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
    fun booksThreeByTwoGridHome_140Scale_einkDay() = captureFullScreen {
        RenderBooksContinueReadingSample(
            bookViewMode = BookViewMode.GRID_3,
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
                state = HomeScreenState(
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
                ),
                mediaLoaders = HomeMediaLoaders(
                    peekCachedCover = { null },
                    loadCoverBitmap = { null },
                ),
            )
        }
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
    fun formattingSheet_einkDay() = captureFullScreen {
        RenderFormattingSheetSample(nightMode = false, nonEInkMode = false, uiFontScalePercent = 100)
    }

    @Test
    fun formattingSheet_140Scale_einkDay() = captureFullScreen {
        RenderFormattingSheetSample(nightMode = false, nonEInkMode = false, uiFontScalePercent = 140)
    }

    @Test
    fun formattingSheetFeedAutoFullText_einkDay() = captureFullScreen {
        RenderFormattingSheetSample(
            nightMode = false,
            nonEInkMode = false,
            uiFontScalePercent = 100,
            showFeedAutoFullText = true,
            feedAutoFullTextEnabled = true,
            feedAutoFullTextSourceName = "Lobsters",
        )
    }

    @Test
    fun formattingSheetFeedAutoFullText_140Scale_einkDay() = captureFullScreen {
        RenderFormattingSheetSample(
            nightMode = false,
            nonEInkMode = false,
            uiFontScalePercent = 140,
            showFeedAutoFullText = true,
            feedAutoFullTextEnabled = true,
            feedAutoFullTextSourceName = "Lobsters",
        )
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
    fun xrayConfigScreen_nonEInkTonalDark() = captureFullScreen {
        RenderXRayConfigSample(nightMode = true, nonEInkMode = true, uiFontScalePercent = 100)
    }

    @Test
    fun xrayConfigScreen_140Scale_einkDay() = captureFullScreen {
        RenderXRayConfigSample(nightMode = false, nonEInkMode = false, uiFontScalePercent = 140)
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
        val expectedText = when (tab) {
            XRayTab.CHAPTERS -> "Assigned to Bridge Four"
            XRayTab.RECAP -> "Up through Chapter 2: Honor Is Dead"
            XRayTab.INDEX -> "Slave assigned"
        }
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
    fun xrayScreenRecap_140Scale_einkDay() = captureXRayScreen(XRayTab.RECAP, nightMode = false, nonEInkMode = false, uiFontScalePercent = 140)

    @Test
    fun xrayScreenIndex_einkDay() = captureXRayScreen(XRayTab.INDEX, nightMode = false, nonEInkMode = false, uiFontScalePercent = 100)

    @Test
    fun xrayScreenIndex_140Scale_einkDay() = captureXRayScreen(XRayTab.INDEX, nightMode = false, nonEInkMode = false, uiFontScalePercent = 140)

    private fun captureXRayPartialWindowScreen(
        nightMode: Boolean,
        nonEInkMode: Boolean,
        uiFontScalePercent: Int,
    ) {
        composeRule.setContent {
            val base = previewSampleXRayState(XRayTab.CHAPTERS)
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
                    onStepRecentBlock = {},
                    onRecapPageChange = {},
                    onRecapTotalPagesChange = {},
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
                    nonEInkMode = nonEInkMode,
                )
            }
        }
        composeRule.waitForIdle()
        composeRule.waitUntil(timeoutMillis = 5_000L) {
            composeRule.onAllNodesWithText("8/34").fetchSemanticsNodes().isNotEmpty() &&
                composeRule.onAllNodesWithText("Honor Is Dead", substring = true).fetchSemanticsNodes().isNotEmpty() &&
                composeRule.onAllNodesWithText("Assigned to Bridge Four", substring = true).fetchSemanticsNodes().isNotEmpty()
        }
        composeRule.waitForIdle()
        composeRule.onRoot().captureRoboImage()
    }

    @Test
    fun xrayScreenPartialWindow_140Scale_einkDay() = captureXRayPartialWindowScreen(nightMode = false, nonEInkMode = false, uiFontScalePercent = 140)

    @Test
    fun xrayEntityCardSheet_140Scale_einkDay() = captureFullScreen {
        RenderXRayEntityCardSample(nightMode = false, nonEInkMode = false, uiFontScalePercent = 140)
    }

    @Test
    fun xrayEntityCardSheetMultiMatch_einkDay() = captureFullScreen {
        RenderXRayEntityCardMultiMatchSample(nightMode = false, nonEInkMode = false, uiFontScalePercent = 100)
    }

    @Test
    fun xrayEntityCardSheetMultiMatch_140Scale_einkDay() = captureFullScreen {
        RenderXRayEntityCardMultiMatchSample(nightMode = false, nonEInkMode = false, uiFontScalePercent = 140)
    }

    @Test
    fun wordLookupSheet_140Scale_einkDay() = captureFullScreen {
        RenderWordLookupSample(nightMode = false, nonEInkMode = false, uiFontScalePercent = 140)
    }


    private companion object {
        const val CAPTURE_TAG = "screenshot_target"
    }
}
