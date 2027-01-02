package com.epod.reader.ui

import org.junit.Assert.assertNull
import com.epod.reader.data.db.BookViewMode
import com.epod.reader.data.db.DocumentKinds
import com.epod.reader.data.db.DocumentLocations
import com.epod.reader.data.db.ReaderDocumentEntity
import com.epod.reader.data.sync.SyncProgress
import com.epod.reader.engine.model.DisplayConfigBucket
import com.epod.reader.engine.model.DocBlock
import com.epod.reader.engine.model.EmbedKind
import com.epod.reader.engine.model.PageLayoutMetrics
import com.epod.reader.engine.model.PageSlice
import com.epod.reader.engine.model.PaginatedDocument
import com.epod.reader.engine.model.ParsedDocument
import com.epod.reader.engine.model.ReaderFormatting
import com.epod.reader.engine.model.RenderedPage
import com.epod.reader.engine.model.RichText
import com.epod.reader.engine.model.TocEntry
import com.epod.reader.testutil.DeterministicTestMeasurer
import com.epod.eink.ui.components.EINK_EXPANDED_MIN_EDGE_GUTTER_DP
import com.epod.eink.ui.components.computeExpandedOuterHorizontalPaddingDp
import com.epod.eink.ui.components.computeResponsiveRowHorizontalPaddingDp
import com.epod.eink.ui.components.computeResponsiveTopBarHorizontalPaddingDp
import com.epod.reader.ui.state.ConfirmAction
import com.epod.reader.ui.components.computeAspectPreservingGifTargetSize
import com.epod.reader.ui.screens.FinalPageActionGlyph
import com.epod.reader.ui.screens.FORMATTING_CONTROL_MAX_WIDTH_DP
import com.epod.reader.ui.screens.READER_FOOTER_WIDE_CENTER_CHAPTER_THRESHOLD_DP
import com.epod.reader.ui.screens.READER_SPARSE_ARTICLE_MIN_PAGES
import com.epod.reader.ui.screens.READER_SPARSE_BOOK_MIN_PAGES
import com.epod.reader.ui.screens.READER_SPARSE_PROGRESS_BUCKETS
import com.epod.reader.ui.screens.ReaderTapAction
import com.epod.reader.ui.screens.computeAdaptiveArticleRowsPerPage
import com.epod.reader.ui.screens.computeAdaptiveBookListRowsPerPage
import com.epod.reader.ui.screens.computeArticleItemsPerPage
import com.epod.reader.ui.screens.computeBookListRowLayout
import com.epod.reader.ui.screens.computeCenteredStatusStripSlotWidthPx
import com.epod.reader.ui.screens.computeCompactBookFooterMaxRightDp
import com.epod.reader.ui.screens.computeContinuousScrollPageMetrics
import com.epod.reader.ui.screens.computeContinuousScrollProgressFraction
import com.epod.reader.ui.screens.computeFormattingControlMaxWidthDp
import com.epod.reader.ui.screens.computeMinExposedReadingTextHeightDp
import com.epod.reader.ui.screens.computeScrollableBookColumns
import com.epod.reader.ui.screens.computeStatusStripSideMaxWidthsPx
import com.epod.reader.ui.screens.quantizeReaderProgressFraction
import com.epod.reader.ui.screens.resolveActiveReaderCharOffset
import com.epod.reader.ui.screens.resolveActiveTocIndex
import com.epod.reader.ui.screens.resolveDualPaneTapTarget
import com.epod.reader.ui.screens.resolveFinalPageFavoriteButtonSpec
import com.epod.reader.ui.screens.resolveFinalPagePrimaryActionSpec
import com.epod.reader.ui.screens.resolvePaginatedReaderTapDecision
import com.epod.reader.ui.screens.resolveReaderBottomProgressFraction
import com.epod.reader.ui.screens.resolveStatusStripPageIndex
import com.epod.reader.ui.screens.shouldShowHomeSyncBanner
import com.epod.reader.ui.screens.shouldShowReaderOverlayDismissScrim
import com.epod.reader.ui.screens.shouldStackFormattingRow
import com.epod.reader.ui.screens.shouldUseCompactBookFooter
import com.epod.reader.ui.screens.shouldUseCompactLandscapeBookRow
import com.epod.reader.ui.screens.shouldUseEqualHomeToggleWeights
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import com.epod.reader.ui.home.HomePaginationHelper

class ResponsiveReaderChromeLayoutTest {

    @Test
    fun `computeScrollableBookColumns adapts across compact, medium, and expanded widths`() {
        assertEquals(2, computeScrollableBookColumns(320f))
        assertEquals(2, computeScrollableBookColumns(519.9f))
        assertEquals(3, computeScrollableBookColumns(520f))
        assertEquals(3, computeScrollableBookColumns(759.9f))
        assertEquals(4, computeScrollableBookColumns(760f))
        assertEquals(4, computeScrollableBookColumns(1200f))
        assertEquals(2, computeScrollableBookColumns(Float.NaN))

        assertEquals(3, computeScrollableBookColumns(320f, BookViewMode.GRID_3))
        assertEquals(3, computeScrollableBookColumns(519.9f, BookViewMode.GRID_3))
        assertEquals(4, computeScrollableBookColumns(520f, BookViewMode.GRID_3))
        assertEquals(4, computeScrollableBookColumns(759.9f, BookViewMode.GRID_3))
        assertEquals(5, computeScrollableBookColumns(760f, BookViewMode.GRID_3))
        assertEquals(5, computeScrollableBookColumns(1200f, BookViewMode.GRID_3))
        assertEquals(3, computeScrollableBookColumns(Float.NaN, BookViewMode.GRID_3))
    }


    @Test
    fun `resolveDualPaneTapTarget maps left and right pane coordinates and ignores margins and gutter`() {
        val metrics = PageLayoutMetrics(
            dualPane = true,
            outerHorizontalMarginPx = 40,
            outerVerticalMarginPx = 24,
            centerGutterPx = 32,
            paneWidthPx = 300,
        )

        // Outer left margin -> null
        assertNull(resolveDualPaneTapTarget(tapX = 20f, metrics = metrics, hasRightPage = true))

        // Left pane -> pane 0 with local X relative to pane start (40)
        val leftHit = resolveDualPaneTapTarget(tapX = 140f, metrics = metrics, hasRightPage = true)
        assertEquals(0, leftHit?.paneIndex)
        assertEquals(100f, leftHit?.localTapX ?: -1f, 0.001f)

        // Center gutter (341..371) -> null
        assertNull(resolveDualPaneTapTarget(tapX = 355f, metrics = metrics, hasRightPage = true))

        // Right pane -> pane 1 with local X relative to right pane start (40 + 300 + 32 = 372)
        val rightHit = resolveDualPaneTapTarget(tapX = 472f, metrics = metrics, hasRightPage = true)
        assertEquals(1, rightHit?.paneIndex)
        assertEquals(100f, rightHit?.localTapX ?: -1f, 0.001f)

        // Missing right page on odd final spread -> null
        assertNull(resolveDualPaneTapTarget(tapX = 472f, metrics = metrics, hasRightPage = false))

        // Outer right margin (673+) -> null
        assertNull(resolveDualPaneTapTarget(tapX = 690f, metrics = metrics, hasRightPage = true))

        // Single pane metrics -> null
        assertNull(
            resolveDualPaneTapTarget(
                tapX = 140f,
                metrics = metrics.copy(dualPane = false),
                hasRightPage = true,
            ),
        )
    }


    @Test
    fun `resolveStatusStripPageIndex resolves right-side spread page and clamps bounds`() {
        assertEquals(0, resolveStatusStripPageIndex(currentPage = 0, pageCount = 0, dualPane = true))
        assertEquals(2, resolveStatusStripPageIndex(currentPage = 2, pageCount = 10, dualPane = false))
        assertEquals(1, resolveStatusStripPageIndex(currentPage = 0, pageCount = 10, dualPane = true))
        assertEquals(3, resolveStatusStripPageIndex(currentPage = 2, pageCount = 10, dualPane = true))
        assertEquals(4, resolveStatusStripPageIndex(currentPage = 4, pageCount = 5, dualPane = true))
    }


    @Test
    fun `resolvePaginatedReaderTapDecision routes links vs overlay and dual-pane tap zones`() {
        val embedSlice = PageSlice.EmbedSlice(
            blockIndex = 0,
            xPx = 40,
            yPx = 100,
            widthPx = 220,
            heightPx = 120,
            kind = EmbedKind.YOUTUBE,
            url = "https://youtube.com/watch?v=123",
            title = "Video",
            providerLabel = "YOUTUBE",
            displayUrl = "youtube.com/watch?v=123",
            thumbnailLocalPath = null,
            thumbnailHeightPx = 0,
            titleMaxLines = 1,
            paddingPx = 8,
        )
        val leftPage = RenderedPage(
            pageIndex = 0,
            items = listOf(embedSlice),
            startCharOffset = 0,
            endCharOffset = 10,
            contentBottomPx = 220,
            activeChapterTitle = null,
            isFinalPage = false,
        )
        val rightPage = RenderedPage(
            pageIndex = 1,
            items = listOf(
                embedSlice.copy(url = "https://example.com/right-embed"),
            ),
            startCharOffset = 10,
            endCharOffset = 20,
            contentBottomPx = 220,
            activeChapterTitle = null,
            isFinalPage = false,
        )
        val singleMetrics = PageLayoutMetrics(
            dualPane = false,
            outerHorizontalMarginPx = 24,
            outerVerticalMarginPx = 24,
            centerGutterPx = 0,
            paneWidthPx = 432,
        )

        // Single-pane: link hit opens link when overlay is hidden and browser is available
        val hitDecision = resolvePaginatedReaderTapDecision(
            tapX = 100f,
            tapY = 150f,
            viewportWidthPx = 480,
            metrics = singleMetrics,
            leftPage = leftPage,
            rightPage = null,
            showOverlay = false,
            canOpenExternalUrls = true,
        )
        assertEquals(ReaderTapAction.OPEN_LINK_OR_EMBED, hitDecision.action)
        assertEquals("https://youtube.com/watch?v=123", hitDecision.hitUrl)

        // Overlay visible dismisses overlay on any tap zone instead of opening links or flipping pages
        listOf(20f, 240f, 460f).forEach { tapX ->
            val overlayDecision = resolvePaginatedReaderTapDecision(
                tapX = tapX,
                tapY = 150f,
                viewportWidthPx = 480,
                metrics = singleMetrics,
                leftPage = leftPage,
                rightPage = null,
                showOverlay = true,
                canOpenExternalUrls = true,
            )
            assertEquals(ReaderTapAction.TOGGLE_OVERLAY, overlayDecision.action)
            assertNull(overlayDecision.hitUrl)
        }

        // No browser installed suppresses link hit -> center third toggles overlay
        val noBrowserDecision = resolvePaginatedReaderTapDecision(
            tapX = 200f,
            tapY = 150f,
            viewportWidthPx = 480,
            metrics = singleMetrics,
            leftPage = leftPage,
            rightPage = null,
            showOverlay = false,
            canOpenExternalUrls = false,
        )
        assertEquals(ReaderTapAction.TOGGLE_OVERLAY, noBrowserDecision.action)

        // Dual-pane: maps tap inside right pane (40 + 300 + 32 = 372..672) to rightPage local X
        val dualMetrics = PageLayoutMetrics(
            dualPane = true,
            outerHorizontalMarginPx = 40,
            outerVerticalMarginPx = 24,
            centerGutterPx = 32,
            paneWidthPx = 300,
        )
        val rightHit = resolvePaginatedReaderTapDecision(
            tapX = 450f, // local X = 78 -> hits 40..260 on rightPage
            tapY = 150f,
            viewportWidthPx = 712,
            metrics = dualMetrics,
            leftPage = leftPage,
            rightPage = rightPage,
            showOverlay = false,
            canOpenExternalUrls = true,
        )
        assertEquals(ReaderTapAction.OPEN_LINK_OR_EMBED, rightHit.action)
        assertEquals("https://example.com/right-embed", rightHit.hitUrl)

        // Dual-pane: tap in center gutter misses links and hits TOGGLE_OVERLAY
        val gutterHit = resolvePaginatedReaderTapDecision(
            tapX = 356f,
            tapY = 150f,
            viewportWidthPx = 712,
            metrics = dualMetrics,
            leftPage = leftPage,
            rightPage = rightPage,
            showOverlay = false,
            canOpenExternalUrls = true,
        )
        assertEquals(ReaderTapAction.TOGGLE_OVERLAY, gutterHit.action)

        // Dual-pane: sloppy tap near right-pane heading link hits only when verticalSlopPx covers it
        val rightHeadingSlice = PageSlice.TextSlice(
            blockIndex = 0,
            xPx = 40,
            yPx = 100,
            widthPx = 220,
            heightPx = 40,
            measuredParagraph = com.epod.reader.testutil.DeterministicTestMeasurer().measure(
                com.epod.reader.engine.model.MeasureRequest(
                    text = RichText.plain("Right Heading"),
                    style = com.epod.reader.engine.model.BlockTextStyle(
                        fontFamily = com.epod.reader.engine.model.ReaderFontFamily.SERIF,
                        textSizePx = 24f,
                        lineHeightMultiplier = 1.2f,
                    ),
                    maxWidthPx = 220,
                ),
            ),
            firstLine = 0,
            lastLine = 0,
            plainTextSlice = "Right Heading",
            isHeading = true,
            blockLinkUrl = "https://example.com/right-heading",
        )
        val rightHeadingPage = rightPage.copy(items = listOf(rightHeadingSlice))
        assertEquals(
            ReaderTapAction.TOGGLE_OVERLAY,
            resolvePaginatedReaderTapDecision(
                tapX = 450f,
                tapY = 144f,
                viewportWidthPx = 712,
                metrics = dualMetrics,
                leftPage = leftPage,
                rightPage = rightHeadingPage,
                showOverlay = false,
                canOpenExternalUrls = true,
                horizontalSlopPx = 12f,
                verticalSlopPx = 0f,
            ).action,
        )
        val rightSlopHit = resolvePaginatedReaderTapDecision(
            tapX = 450f,
            tapY = 144f,
            viewportWidthPx = 712,
            metrics = dualMetrics,
            leftPage = leftPage,
            rightPage = rightHeadingPage,
            showOverlay = false,
            canOpenExternalUrls = true,
            horizontalSlopPx = 12f,
            verticalSlopPx = 6f,
        )
        assertEquals(ReaderTapAction.OPEN_LINK_OR_EMBED, rightSlopHit.action)
        assertEquals("https://example.com/right-heading", rightSlopHit.hitUrl)
    }


    @Test
    fun `resolvePaginatedReaderTapDecision dismisses formatting sheet on any zone tap without flipping page`() {
        val embedSlice = PageSlice.EmbedSlice(
            blockIndex = 0,
            xPx = 40,
            yPx = 40,
            widthPx = 220,
            heightPx = 140,
            kind = EmbedKind.YOUTUBE,
            url = "https://youtube.com/watch?v=123",
            title = "Video",
            providerLabel = "YOUTUBE",
            displayUrl = "youtube.com/watch?v=123",
            thumbnailLocalPath = null,
            thumbnailHeightPx = 0,
            titleMaxLines = 1,
            paddingPx = 8,
        )
        val page = RenderedPage(
            pageIndex = 0,
            items = listOf(embedSlice),
            startCharOffset = 0,
            endCharOffset = 10,
            contentBottomPx = 220,
            activeChapterTitle = null,
            isFinalPage = false,
        )
        val metrics = PageLayoutMetrics(
            dualPane = false,
            outerHorizontalMarginPx = 24,
            outerVerticalMarginPx = 24,
            centerGutterPx = 0,
            paneWidthPx = 432,
        )

        listOf(20f, 240f, 460f).forEach { tapX ->
            val dismissDecision = resolvePaginatedReaderTapDecision(
                tapX = tapX,
                tapY = 100f,
                viewportWidthPx = 480,
                metrics = metrics,
                leftPage = page,
                rightPage = null,
                showOverlay = true,
                canOpenExternalUrls = true,
                showFormattingSheet = true,
            )
            assertEquals(ReaderTapAction.TOGGLE_OVERLAY, dismissDecision.action)
            assertNull(dismissDecision.hitUrl)
        }

        // When formatting sheet is closed (links suppressed only by overlay), left/center/right zones stay active
        assertEquals(
            ReaderTapAction.PREV_PAGE,
            resolvePaginatedReaderTapDecision(
                tapX = 20f,
                tapY = 100f,
                viewportWidthPx = 480,
                metrics = metrics,
                leftPage = page,
                rightPage = null,
                showOverlay = false,
                canOpenExternalUrls = false,
                showFormattingSheet = false,
            ).action,
        )
        assertEquals(
            ReaderTapAction.TOGGLE_OVERLAY,
            resolvePaginatedReaderTapDecision(
                tapX = 240f,
                tapY = 100f,
                viewportWidthPx = 480,
                metrics = metrics,
                leftPage = page,
                rightPage = null,
                showOverlay = false,
                canOpenExternalUrls = false,
                showFormattingSheet = false,
            ).action,
        )
        assertEquals(
            ReaderTapAction.NEXT_PAGE,
            resolvePaginatedReaderTapDecision(
                tapX = 460f,
                tapY = 100f,
                viewportWidthPx = 480,
                metrics = metrics,
                leftPage = page,
                rightPage = null,
                showOverlay = false,
                canOpenExternalUrls = false,
                showFormattingSheet = false,
            ).action,
        )
    }


    @Test
    fun `computeMinExposedReadingTextHeightDp reserves 5-6 lines and lets sheet fill remainder`() {
        // 16sp * 1.2 * 5.5 + 10dp margin = 115.6dp -> leaves ~313.4dp on Kompakt (429dp middle) / ~578.4dp on phone
        val kompaktExposed = computeMinExposedReadingTextHeightDp(
            availableMiddleHeightDp = 429f,
            fontSizeSp = 16,
            lineHeightMultiplier = 1.2f,
            verticalMarginDp = 10,
            fontScale = 1f,
        )
        assertEquals(115.6f, kompaktExposed, 0.1f)

        // Larger reading text (22sp, 1.4x) scales the 5.5-line reserve proportionally
        val largeExposed = computeMinExposedReadingTextHeightDp(
            availableMiddleHeightDp = 429f,
            fontSizeSp = 22,
            lineHeightMultiplier = 1.4f,
            verticalMarginDp = 16,
            fontScale = 1f,
        )
        assertEquals(185.4f, largeExposed, 0.1f)

        // Short landscape height keeps at least 160dp for font picker by clamping exposed text to 56dp
        val shortLandscapeExposed = computeMinExposedReadingTextHeightDp(
            availableMiddleHeightDp = 216f,
            fontSizeSp = 22,
            lineHeightMultiplier = 1.4f,
            verticalMarginDp = 16,
            fontScale = 1f,
        )
        assertEquals(56f, shortLandscapeExposed, 0.1f)
    }


    @Test
    fun `adaptive home rowsPerPage shrinks on compact landscape short heights`() {
        assertEquals(4, ReaderViewModel.ARTICLES_PER_PAGE)
        assertEquals(4, computeArticleItemsPerPage(availableHeightDp = 420f, fontScale = 1f))
        assertEquals(4, computeAdaptiveArticleRowsPerPage(availableHeightDp = 420f, fontScale = 1f, requestedRowsPerPage = 4))
        assertTrue(computeAdaptiveArticleRowsPerPage(availableHeightDp = 180f, fontScale = 1f, requestedRowsPerPage = 4) < 4)
        assertEquals(2, computeAdaptiveArticleRowsPerPage(availableHeightDp = 80f, fontScale = 1f, requestedRowsPerPage = 4))

        assertEquals(6, ReaderViewModel.BOOKS_LIST_PER_PAGE)
        assertEquals(6, ReaderViewModel.BOOKS_THREE_GRID_PER_PAGE)
        assertEquals(6, HomePaginationHelper.booksPageSize(BookViewMode.LIST))
        assertEquals(6, HomePaginationHelper.booksPageSize(BookViewMode.GRID_3))
        assertEquals(4, HomePaginationHelper.booksPageSize(BookViewMode.GRID))
        assertEquals(6, computeAdaptiveBookListRowsPerPage(availableHeightDp = 437.33f, fontScale = 1f))
        assertEquals(6, computeAdaptiveBookListRowsPerPage(availableHeightDp = 437.33f, fontScale = 1.35f))
        assertTrue(computeAdaptiveBookListRowsPerPage(availableHeightDp = 180f, fontScale = 1f) < 6)
        assertEquals(2, computeAdaptiveBookListRowsPerPage(availableHeightDp = 60f, fontScale = 1f))

        val normalBookListLayout = computeBookListRowLayout(availableHeightDp = 437.33f, fontScale = 1f)
        assertEquals(2, normalBookListLayout.titleMaxLines)
        assertEquals(6f, normalBookListLayout.verticalPaddingDp, 0.01f)
        assertEquals(3f, normalBookListLayout.rowGapDp, 0.01f)

        val scaledBookListLayout = computeBookListRowLayout(availableHeightDp = 437.33f, fontScale = 1.35f)
        assertEquals(1, scaledBookListLayout.titleMaxLines)
        assertEquals(2f, scaledBookListLayout.verticalPaddingDp, 0.01f)
        assertEquals(2f, scaledBookListLayout.rowGapDp, 0.01f)
    }


    @Test
    fun `resolveActiveReaderCharOffset highlights chapter starting on right-hand page of dual-pane spread`() {
        val parsed = ParsedDocument.create(
            docId = "dual_toc",
            title = "Dual TOC",
            author = null,
            blocks = listOf(
                DocBlock.Heading(level = 1, text = RichText.plain("Chapter 1")),
                DocBlock.Paragraph(RichText.plain("a".repeat(100))),
                DocBlock.Heading(level = 1, text = RichText.plain("Chapter 2")),
                DocBlock.Paragraph(RichText.plain("b".repeat(100))),
            ),
            toc = listOf(
                TocEntry(title = "Chapter 1", blockIndex = 0, charOffset = 0, depth = 0),
                TocEntry(title = "Chapter 2", blockIndex = 2, charOffset = 0, depth = 0),
            ),
        )
        val ch2StartOffset = parsed.globalCharOffset(2, 0)
        val leftPage = RenderedPage(
            pageIndex = 0,
            items = emptyList(),
            startCharOffset = 0,
            endCharOffset = ch2StartOffset,
            contentBottomPx = 400,
            activeChapterTitle = "Chapter 1",
            isFinalPage = false,
        )
        val rightPage = RenderedPage(
            pageIndex = 1,
            items = emptyList(),
            startCharOffset = ch2StartOffset,
            endCharOffset = parsed.totalChars,
            contentBottomPx = 400,
            activeChapterTitle = "Chapter 2",
            isFinalPage = true,
        )
        val paginated = PaginatedDocument(
            docId = "dual_toc",
            pages = listOf(leftPage, rightPage),
            totalChars = parsed.totalChars,
        )

        // Single-pane on page 0 -> Chapter 1 (index 0)
        val singleOffset = resolveActiveReaderCharOffset(paginated, currentPage = 0, dualPane = false)
        assertEquals(0, resolveActiveTocIndex(parsed.toc, parsed, singleOffset))

        // Dual-pane on spread 0..1 -> right-hand page 1 is visible -> Chapter 2 (index 1)!
        val dualOffset = resolveActiveReaderCharOffset(paginated, currentPage = 0, dualPane = true)
        assertEquals(1, resolveActiveTocIndex(parsed.toc, parsed, dualOffset))
    }


    @Test
    fun `computeAspectPreservingGifTargetSize downscales any oversized axis while preserving aspect ratio`() {
        assertNull(computeAspectPreservingGifTargetSize(srcWidth = 300, srcHeight = 200, maxWidth = 300, maxHeight = 200))
        // 1.5x oversized (previously missed by > 2x check) is now downscaled proportionally
        assertEquals(400 to 200, computeAspectPreservingGifTargetSize(srcWidth = 600, srcHeight = 300, maxWidth = 400, maxHeight = 400))
        assertEquals(150 to 300, computeAspectPreservingGifTargetSize(srcWidth = 300, srcHeight = 600, maxWidth = 300, maxHeight = 300))
    }


    @Test
    fun `compact landscape books grid, home toggle weights, and formatting stacking respond to tight dimensions`() {
        assertTrue(shouldUseCompactLandscapeBookRow(maxWidthDp = 533f, maxHeightDp = 240f))
        assertFalse(shouldUseCompactLandscapeBookRow(maxWidthDp = 320f, maxHeightDp = 420f))
        assertFalse(shouldUseCompactLandscapeBookRow(maxWidthDp = 800f, maxHeightDp = 480f))

        assertFalse(shouldUseEqualHomeToggleWeights(maxWidthDp = 320f, fontScale = 1.0f))
        assertTrue(shouldUseEqualHomeToggleWeights(maxWidthDp = 320f, fontScale = 1.5f))
        assertFalse(shouldUseEqualHomeToggleWeights(maxWidthDp = 412f, fontScale = 2.0f))

        assertTrue(shouldStackFormattingRow(availableControlWidthDp = 140f))
        assertFalse(shouldStackFormattingRow(availableControlWidthDp = 210f))
    }


    @Test
    fun `computeFormattingControlMaxWidthDp scales uniform 120dp control width with clamped fontScale`() {
        assertEquals(120f, FORMATTING_CONTROL_MAX_WIDTH_DP, 0.01f)
        assertEquals(120f, computeFormattingControlMaxWidthDp(FORMATTING_CONTROL_MAX_WIDTH_DP, 1.0f), 0.01f)
        assertEquals(150f, computeFormattingControlMaxWidthDp(FORMATTING_CONTROL_MAX_WIDTH_DP, 1.25f), 0.01f)
        assertEquals(162f, computeFormattingControlMaxWidthDp(FORMATTING_CONTROL_MAX_WIDTH_DP, 2.0f), 0.01f)
        assertEquals(120f, computeFormattingControlMaxWidthDp(FORMATTING_CONTROL_MAX_WIDTH_DP, 0.8f), 0.01f)

        // Non-finite / non-positive inputs safely fall back
        assertEquals(FORMATTING_CONTROL_MAX_WIDTH_DP * 1.2f, computeFormattingControlMaxWidthDp(Float.NaN, 1.2f), 0.01f)
        assertEquals(FORMATTING_CONTROL_MAX_WIDTH_DP * 1.2f, computeFormattingControlMaxWidthDp(Float.POSITIVE_INFINITY, 1.2f), 0.01f)
        assertEquals(FORMATTING_CONTROL_MAX_WIDTH_DP * 1.2f, computeFormattingControlMaxWidthDp(-10f, 1.2f), 0.01f)
        assertEquals(120f, computeFormattingControlMaxWidthDp(120f, Float.NaN), 0.01f)
        assertEquals(120f, computeFormattingControlMaxWidthDp(120f, Float.POSITIVE_INFINITY), 0.01f)
        assertEquals(120f, computeFormattingControlMaxWidthDp(120f, -10f), 0.01f)
    }


    @Test
    fun `displayConfigBucket classifies Kompakt, phones, and foldables`() {
        assertEquals(DisplayConfigBucket.COMPACT_PORTRAIT, DisplayConfigBucket.fromDp(320f, 533f))
        assertEquals(DisplayConfigBucket.COMPACT_LANDSCAPE, DisplayConfigBucket.fromDp(533f, 320f))

        assertEquals(DisplayConfigBucket.COMPACT_PORTRAIT, DisplayConfigBucket.fromDp(390f, 844f))
        assertEquals(DisplayConfigBucket.COMPACT_LANDSCAPE, DisplayConfigBucket.fromDp(844f, 390f))

        assertEquals(DisplayConfigBucket.COMPACT_PORTRAIT, DisplayConfigBucket.fromDp(370f, 820f))
        assertEquals(DisplayConfigBucket.COMPACT_LANDSCAPE, DisplayConfigBucket.fromDp(820f, 370f))

        assertEquals(DisplayConfigBucket.EXPANDED_PORTRAIT, DisplayConfigBucket.fromDp(670f, 840f))
        assertEquals(DisplayConfigBucket.EXPANDED_LANDSCAPE, DisplayConfigBucket.fromDp(840f, 670f))

        assertEquals(DisplayConfigBucket.EXPANDED_LANDSCAPE, DisplayConfigBucket.fromDp(600f, 600f))

        assertFalse(DisplayConfigBucket.COMPACT_PORTRAIT.supportsDualPane)
        assertFalse(DisplayConfigBucket.COMPACT_LANDSCAPE.supportsDualPane)
        assertFalse(DisplayConfigBucket.EXPANDED_PORTRAIT.supportsDualPane)
        assertTrue(DisplayConfigBucket.EXPANDED_LANDSCAPE.supportsDualPane)

        assertEquals(8, ReaderFormatting.stepHorizontalMarginDp(10, -1))
        assertEquals(140, ReaderFormatting.stepHorizontalMarginDp(138, 1))
        assertEquals(8, ReaderFormatting.stepVerticalMarginDp(10, -1))
        assertEquals(72, ReaderFormatting.stepVerticalMarginDp(70, 1))
    }


    @Test
    fun `bottom status strip center slot stays symmetric and non-overlapping across right-label widths`() {
        val totalWidthPx = 444 // 296 dp @ 1.5x (Kompakt inner strip width)
        val gapPx = 12 // 8 dp @ 1.5x
        val leftWidthPx = 114

        // Short right label (e.g. "5m in book") is narrower than left label -> bounded by left
        val slotShortRight = computeCenteredStatusStripSlotWidthPx(
            totalWidthPx = totalWidthPx,
            leftWidthPx = leftWidthPx,
            rightWidthPx = 80,
            gapPx = gapPx,
        )
        assertEquals(192, slotShortRight)

        // Wide right label (e.g. "123/456 in chapter") is wider than left label -> bounded by right
        val slotWideRight = computeCenteredStatusStripSlotWidthPx(
            totalWidthPx = totalWidthPx,
            leftWidthPx = leftWidthPx,
            rightWidthPx = 140,
            gapPx = gapPx,
        )
        assertEquals(140, slotWideRight)

        // Centered placement leaves >= gapPx clearance on both sides for any width <= slot
        val centerStart = (totalWidthPx - slotWideRight) / 2
        val centerEnd = centerStart + slotWideRight
        assertTrue(centerStart >= leftWidthPx + gapPx)
        assertTrue(totalWidthPx - 140 - centerEnd >= gapPx)

        // Ultra-narrow viewport clamps cleanly to 0 instead of going negative
        assertEquals(
            0,
            computeCenteredStatusStripSlotWidthPx(
                totalWidthPx = 200,
                leftWidthPx = 100,
                rightWidthPx = 110,
                gapPx = gapPx,
            ),
        )

        // Side max widths respect minimum bounds and clamp to total width
        val (bookLeftMax, bookRightMax) = computeStatusStripSideMaxWidthsPx(
            totalWidthPx = totalWidthPx,
            isBook = true,
            minLeftPx = 108,
            minRightPx = 144,
        )
        assertEquals(151, bookLeftMax)
        assertEquals(195, bookRightMax)

        val (narrowLeftMax, narrowRightMax) = computeStatusStripSideMaxWidthsPx(
            totalWidthPx = 90,
            isBook = false,
            minLeftPx = 108,
            minRightPx = 180,
        )
        assertEquals(90, narrowLeftMax)
        assertEquals(90, narrowRightMax)
    }


    @Test
    fun `shouldUseCompactBookFooter gates on book type and 480dp width threshold`() {
        assertEquals(480, READER_FOOTER_WIDE_CENTER_CHAPTER_THRESHOLD_DP)

        assertTrue(shouldUseCompactBookFooter(isBook = true, stripWidthDp = 320f))
        assertTrue(shouldUseCompactBookFooter(isBook = true, stripWidthDp = 412f))
        assertTrue(shouldUseCompactBookFooter(isBook = true, stripWidthDp = 479.9f))
        assertFalse(shouldUseCompactBookFooter(isBook = true, stripWidthDp = 480f))
        assertFalse(shouldUseCompactBookFooter(isBook = true, stripWidthDp = 680f))
        assertFalse(shouldUseCompactBookFooter(isBook = true, stripWidthDp = Float.NaN))

        assertFalse(shouldUseCompactBookFooter(isBook = false, stripWidthDp = 320f))
        assertFalse(shouldUseCompactBookFooter(isBook = false, stripWidthDp = 412f))
        assertFalse(shouldUseCompactBookFooter(isBook = false, stripWidthDp = 479.9f))
        assertFalse(shouldUseCompactBookFooter(isBook = false, stripWidthDp = 480f))
        assertFalse(shouldUseCompactBookFooter(isBook = false, stripWidthDp = 680f))

        assertEquals(147.2f, computeCompactBookFooterMaxRightDp(320f), 0.1f)
        assertEquals(189.52f, computeCompactBookFooterMaxRightDp(412f), 0.1f)
        assertEquals(136.4f, computeCompactBookFooterMaxRightDp(320f, horizontalCutoutInsetDp = 24f), 0.1f)
    }


    @Test
    fun `quantizeReaderProgressFraction handles edge inputs and sparse step buckets`() {
        assertEquals(50, READER_SPARSE_PROGRESS_BUCKETS)
        assertEquals(25, READER_SPARSE_BOOK_MIN_PAGES)
        assertEquals(50, READER_SPARSE_ARTICLE_MIN_PAGES)

        // Non-sparse mode preserves exact clamped values
        assertEquals(0f, quantizeReaderProgressFraction(Float.NaN, sparse = false), 1e-6f)
        assertEquals(0f, quantizeReaderProgressFraction(-0.2f, sparse = false), 1e-6f)
        assertEquals(0.412f, quantizeReaderProgressFraction(0.412f, sparse = false), 1e-6f)
        assertEquals(1f, quantizeReaderProgressFraction(1.4f, sparse = false), 1e-6f)

        // Sparse mode steps in 2% (1/50) increments and reserves 1.0f for completed
        assertEquals(0f, quantizeReaderProgressFraction(Float.NaN, sparse = true), 1e-6f)
        assertEquals(0f, quantizeReaderProgressFraction(-0.1f, sparse = true), 1e-6f)
        assertEquals(0f, quantizeReaderProgressFraction(0f, sparse = true), 1e-6f)
        assertEquals(0f, quantizeReaderProgressFraction(0.019f, sparse = true), 1e-6f)
        assertEquals(0.02f, quantizeReaderProgressFraction(0.02f, sparse = true), 1e-6f)
        assertEquals(0.38f, quantizeReaderProgressFraction(0.399f, sparse = true), 1e-6f)
        assertEquals(0.40f, quantizeReaderProgressFraction(0.40f, sparse = true), 1e-6f)
        assertEquals(0.40f, quantizeReaderProgressFraction(0.412f, sparse = true), 1e-6f)
        assertEquals(0.98f, quantizeReaderProgressFraction(0.995f, sparse = true), 1e-6f)
        assertEquals(1f, quantizeReaderProgressFraction(1f, sparse = true), 1e-6f)
        assertEquals(1f, quantizeReaderProgressFraction(1.2f, sparse = true), 1e-6f)
    }


    @Test
    fun `resolveReaderBottomProgressFraction updates per page for short items and sparsely for books and long articles`() {
        fun buildEqualPaginatedDoc(docId: String, pageCount: Int): PaginatedDocument {
            val charsPerPage = 100
            val pages = List(pageCount) { idx ->
                RenderedPage(
                    pageIndex = idx,
                    items = emptyList(),
                    startCharOffset = idx * charsPerPage,
                    endCharOffset = (idx + 1) * charsPerPage,
                    activeChapterTitle = null,
                    isFinalPage = idx == pageCount - 1,
                    contentBottomPx = 400,
                )
            }
            return PaginatedDocument(
                docId = docId,
                totalChars = pageCount * charsPerPage,
                pages = pages,
            )
        }

        val article = ReaderDocumentEntity(
            id = "art_short",
            kind = DocumentKinds.ARTICLE,
            location = DocumentLocations.LATER,
            title = "Short Article",
            readingProgress = 0.412f,
        )
        val book = ReaderDocumentEntity(
            id = "book_long",
            kind = DocumentKinds.BOOK,
            location = DocumentLocations.LATER,
            title = "Long Book",
            readingProgress = 0.412f,
        )

        // Short article (5 pages < 50): updates every page cleanly (start-of-page progress, 1f on final page)
        val shortArticlePages = buildEqualPaginatedDoc(article.id, pageCount = 5)
        assertEquals(0.00f, resolveReaderBottomProgressFraction(article, shortArticlePages, 0), 1e-6f)
        assertEquals(0.20f, resolveReaderBottomProgressFraction(article, shortArticlePages, 1), 1e-6f)
        assertEquals(0.40f, resolveReaderBottomProgressFraction(article, shortArticlePages, 2), 1e-6f)
        assertEquals(0.60f, resolveReaderBottomProgressFraction(article, shortArticlePages, 3), 1e-6f)
        assertEquals(1.00f, resolveReaderBottomProgressFraction(article, shortArticlePages, 4), 1e-6f)

        // Standard book (200 pages >= 25): sparse 2% quantization across pages
        val bookPages = buildEqualPaginatedDoc(book.id, pageCount = 200)
        assertEquals(0.00f, resolveReaderBottomProgressFraction(book, bookPages, 0), 1e-6f)
        assertEquals(0.00f, resolveReaderBottomProgressFraction(book, bookPages, 1), 1e-6f)
        assertEquals(0.00f, resolveReaderBottomProgressFraction(book, bookPages, 3), 1e-6f) // 1.5% -> 0%
        assertEquals(0.02f, resolveReaderBottomProgressFraction(book, bookPages, 4), 1e-6f) // 2.0% -> 2%
        assertEquals(0.38f, resolveReaderBottomProgressFraction(book, bookPages, 79), 1e-6f) // 39.5% -> 38%
        assertEquals(0.40f, resolveReaderBottomProgressFraction(book, bookPages, 80), 1e-6f) // 40.0% -> 40%
        assertEquals(0.98f, resolveReaderBottomProgressFraction(book, bookPages, 198), 1e-6f)
        assertEquals(1.00f, resolveReaderBottomProgressFraction(book, bookPages, 199), 1e-6f)

        // Long article (80 pages >= 50): also uses sparse 2% quantization
        val longArticlePages = buildEqualPaginatedDoc(article.id, pageCount = 80)
        assertEquals(0.00f, resolveReaderBottomProgressFraction(article, longArticlePages, 0), 1e-6f) // 0% -> 0%
        assertEquals(0.00f, resolveReaderBottomProgressFraction(article, longArticlePages, 1), 1e-6f) // 1.25% -> 0%
        assertEquals(0.02f, resolveReaderBottomProgressFraction(article, longArticlePages, 2), 1e-6f) // 2.5% -> 2%
        assertEquals(0.96f, resolveReaderBottomProgressFraction(article, longArticlePages, 78), 1e-6f) // 97.5% -> 96%
        assertEquals(1.00f, resolveReaderBottomProgressFraction(article, longArticlePages, 79), 1e-6f)

        // Short pamphlet EPUB book (10 pages < 25): updates every page
        val pamphletBookPages = buildEqualPaginatedDoc(book.id, pageCount = 10)
        assertEquals(0.00f, resolveReaderBottomProgressFraction(book, pamphletBookPages, 0), 1e-6f)
        assertEquals(0.20f, resolveReaderBottomProgressFraction(book, pamphletBookPages, 2), 1e-6f)
        assertEquals(0.80f, resolveReaderBottomProgressFraction(book, pamphletBookPages, 8), 1e-6f)
        assertEquals(1.00f, resolveReaderBottomProgressFraction(book, pamphletBookPages, 9), 1e-6f)

        // Unpaginated fallback uses doc.readingProgress (sparse for books, exact for articles)
        assertEquals(0f, resolveReaderBottomProgressFraction(null, null, 0), 1e-6f)
        assertEquals(0.412f, resolveReaderBottomProgressFraction(article, null, 0), 1e-6f)
        assertEquals(0.40f, resolveReaderBottomProgressFraction(book, null, 0), 1e-6f)
        assertEquals(0.98f, resolveReaderBottomProgressFraction(book.copy(readingProgress = 0.995f), null, 0), 1e-6f)
        assertEquals(1.0f, resolveReaderBottomProgressFraction(book.copy(readingProgress = 1.0f), null, 0), 1e-6f)
        assertEquals(0f, resolveReaderBottomProgressFraction(book.copy(readingProgress = Float.NaN), null, 0), 1e-6f)

        // Dual-pane spread uses spread-start progress (0f on first spread, 1.0f on even & odd final spreads)
        val spreadEven = buildEqualPaginatedDoc(article.id, pageCount = 6)
        val evenFirstStripPage = resolveStatusStripPageIndex(currentPage = 0, pageCount = 6, dualPane = true)
        assertEquals(1, evenFirstStripPage)
        assertEquals(0.0f, resolveReaderBottomProgressFraction(article, spreadEven, evenFirstStripPage, dualPane = true), 1e-6f)
        val evenMidStripPage = resolveStatusStripPageIndex(currentPage = 2, pageCount = 6, dualPane = true)
        assertEquals(3, evenMidStripPage)
        assertEquals(2f / 6f, resolveReaderBottomProgressFraction(article, spreadEven, evenMidStripPage, dualPane = true), 1e-5f)
        val evenLastStripPage = resolveStatusStripPageIndex(currentPage = 4, pageCount = 6, dualPane = true)
        assertEquals(5, evenLastStripPage)
        assertEquals(1.0f, resolveReaderBottomProgressFraction(article, spreadEven, evenLastStripPage, dualPane = true), 1e-6f)

        val spreadOdd = buildEqualPaginatedDoc(book.id, pageCount = 5)
        val oddLastStripPage = resolveStatusStripPageIndex(currentPage = 4, pageCount = 5, dualPane = true)
        assertEquals(4, oddLastStripPage)
        assertEquals(1.0f, resolveReaderBottomProgressFraction(book, spreadOdd, oddLastStripPage, dualPane = true), 1e-6f)
    }


    @Test
    fun `computeExpandedOuterHorizontalPaddingDp adds outer gutter on unfolded displays minus applied cutout`() {
        val threshold = DisplayConfigBucket.EXPANDED_MIN_SMALLEST_WIDTH_DP
        assertEquals(36f, EINK_EXPANDED_MIN_EDGE_GUTTER_DP, 0.01f)
        // Compact phones and Kompakt get 0 outer gutter
        assertEquals(0f, computeExpandedOuterHorizontalPaddingDp(320f, 0f, false, threshold), 0.01f)
        assertEquals(0f, computeExpandedOuterHorizontalPaddingDp(412f, 20f, false, threshold), 0.01f)
        assertEquals(0f, computeExpandedOuterHorizontalPaddingDp(599.9f, 0f, false, threshold), 0.01f)
        // Kompakt preview suppresses expanded gutter even on an unfolded host
        assertEquals(0f, computeExpandedOuterHorizontalPaddingDp(656f, 0f, true, threshold), 0.01f)
        // Non-finite inputs return 0
        assertEquals(0f, computeExpandedOuterHorizontalPaddingDp(Float.NaN, 0f, false, threshold), 0.01f)
        // Expanded screen (>= 600dp) gets 36dp minus already-applied horizontal cutout padding
        assertEquals(36f, computeExpandedOuterHorizontalPaddingDp(656f, 0f, false, threshold), 0.01f)
        assertEquals(12f, computeExpandedOuterHorizontalPaddingDp(656f, 24f, false, threshold), 0.01f)
        assertEquals(0f, computeExpandedOuterHorizontalPaddingDp(656f, 44f, false, threshold), 0.01f)
        assertEquals(36f, computeExpandedOuterHorizontalPaddingDp(656f, Float.NaN, false, threshold), 0.01f)
        assertEquals(36f, computeExpandedOuterHorizontalPaddingDp(656f, -10f, false, threshold), 0.01f)
    }


    @Test
    fun `computeResponsiveRowHorizontalPaddingDp and computeResponsiveTopBarHorizontalPaddingDp align keylines across form factors`() {
        val threshold = DisplayConfigBucket.EXPANDED_MIN_SMALLEST_WIDTH_DP
        // Kompakt (320dp): TopBar = 10dp, rows = 12dp
        assertEquals(10f, computeResponsiveTopBarHorizontalPaddingDp(320f, 320f, 0f, false, threshold), 0.01f)
        assertEquals(12f, computeResponsiveRowHorizontalPaddingDp(320f, 0f, false, 12f, threshold), 0.01f)

        // Standard compact phone (412dp): TopBar = 12dp, rows = 12dp (shared keyline)
        assertEquals(12f, computeResponsiveTopBarHorizontalPaddingDp(412f, 412f, 0f, false, threshold), 0.01f)
        assertEquals(12f, computeResponsiveRowHorizontalPaddingDp(412f, 0f, false, 12f, threshold), 0.01f)

        // Unfolded portrait (704dp, sw704dp): outer gutter 36dp -> both TopBar and rows = 48dp
        assertEquals(48f, computeResponsiveTopBarHorizontalPaddingDp(704f, 704f, 0f, false, threshold), 0.01f)
        assertEquals(48f, computeResponsiveRowHorizontalPaddingDp(704f, 0f, false, 12f, threshold), 0.01f)

        // Unfolded landscape (910x704dp, sw704dp): outer gutter 36dp -> both TopBar and rows = 48dp
        assertEquals(48f, computeResponsiveTopBarHorizontalPaddingDp(910f, 704f, 0f, false, threshold), 0.01f)
        assertEquals(48f, computeResponsiveRowHorizontalPaddingDp(704f, 0f, false, 12f, threshold), 0.01f)

        // Kompakt preview suppresses expanded outer gutter and keeps 10dp TopBar / 12dp rows
        assertEquals(10f, computeResponsiveTopBarHorizontalPaddingDp(704f, 704f, 0f, true, threshold), 0.01f)
        assertEquals(12f, computeResponsiveRowHorizontalPaddingDp(704f, 0f, true, 12f, threshold), 0.01f)

        // OS cutout absorption (44dp already applied) reduces expanded gutter to 0 -> both = 12dp
        assertEquals(12f, computeResponsiveTopBarHorizontalPaddingDp(704f, 704f, 44f, false, threshold), 0.01f)
        assertEquals(12f, computeResponsiveRowHorizontalPaddingDp(704f, 44f, false, 12f, threshold), 0.01f)

        // Non-finite and negative inputs fall back safely
        assertEquals(10f, computeResponsiveTopBarHorizontalPaddingDp(Float.NaN, 320f, 0f, false, threshold), 0.01f)
        assertEquals(10f, computeResponsiveTopBarHorizontalPaddingDp(-100f, 320f, 0f, false, threshold), 0.01f)
        assertEquals(12f, computeResponsiveTopBarHorizontalPaddingDp(412f, Float.NaN, Float.NaN, false, threshold), 0.01f)
        assertEquals(12f, computeResponsiveRowHorizontalPaddingDp(Float.NaN, Float.NaN, false, Float.NaN, threshold), 0.01f)
        assertEquals(0f, computeResponsiveRowHorizontalPaddingDp(320f, 0f, false, -5f, threshold), 0.01f)
    }


    @Test
    fun `computeContinuousScrollProgressFraction handles empty, single screen, monotonic scroll, variable pages, and footer clamp`() {
        // Empty or zero-height pages return 0f
        assertEquals(
            0f,
            computeContinuousScrollProgressFraction(
                pageItemHeightsPx = IntArray(0),
                firstVisibleItemIndex = 0,
                firstVisibleItemScrollOffsetPx = 0,
                viewportHeightPx = 600,
                canScrollForward = true,
                canScrollBackward = false,
            ),
            1e-6f,
        )
        assertEquals(
            0f,
            computeContinuousScrollProgressFraction(
                pageItemHeightsPx = intArrayOf(0, -10),
                firstVisibleItemIndex = 0,
                firstVisibleItemScrollOffsetPx = 0,
                viewportHeightPx = 600,
                canScrollForward = false,
                canScrollBackward = false,
            ),
            1e-6f,
        )

        // Single-screen content (totalContentPx <= viewportHeightPx) resolves immediately to 1f
        assertEquals(
            1f,
            computeContinuousScrollProgressFraction(
                pageItemHeightsPx = intArrayOf(400),
                firstVisibleItemIndex = 0,
                firstVisibleItemScrollOffsetPx = 0,
                viewportHeightPx = 600,
                canScrollForward = true,
                canScrollBackward = false,
            ),
            1e-6f,
        )

        // Multi-page equal heights: [500, 500, 500, 500] = 2000px total, viewport = 500px -> maxScroll = 1500px
        val equalPages = intArrayOf(500, 500, 500, 500)
        assertEquals(
            0f,
            computeContinuousScrollProgressFraction(equalPages, 0, 0, 500, canScrollForward = true, canScrollBackward = false),
            1e-6f,
        )
        var prev = 0f
        for (px in 1..1500 step 50) {
            val idx = px / 500
            val off = px % 500
            val cur = computeContinuousScrollProgressFraction(
                pageItemHeightsPx = equalPages,
                firstVisibleItemIndex = idx,
                firstVisibleItemScrollOffsetPx = off,
                viewportHeightPx = 500,
                canScrollForward = px < 1500,
                canScrollBackward = true,
            )
            assertTrue("Expected monotonic progress at px=$px ($cur > $prev)", cur > prev)
            assertEquals(px / 1500f, cur, 1e-5f)
            prev = cur
        }

        // Reaching bottom (!canScrollForward) always returns 1f even if slightly short of maxScroll
        assertEquals(
            1f,
            computeContinuousScrollProgressFraction(equalPages, 2, 480, 500, canScrollForward = false, canScrollBackward = true),
            1e-6f,
        )

        // Scrolling past prose pages into trailing FinalPageInlineActionBar clamps cleanly at 1f
        assertEquals(
            1f,
            computeContinuousScrollProgressFraction(equalPages, 3, 180, 500, canScrollForward = true, canScrollBackward = true),
            1e-6f,
        )
        assertEquals(
            1f,
            computeContinuousScrollProgressFraction(equalPages, 4, 0, 500, canScrollForward = true, canScrollBackward = true),
            1e-6f,
        )

        // Variable page heights: [300, 700, 450] = 1450px total, viewport = 450px -> maxScroll = 1000px
        val variablePages = intArrayOf(300, 700, 450)
        assertEquals(
            0.30f,
            computeContinuousScrollProgressFraction(variablePages, 1, 0, 450, canScrollForward = true, canScrollBackward = true),
            1e-5f,
        )
        assertEquals(
            0.65f,
            computeContinuousScrollProgressFraction(variablePages, 1, 350, 450, canScrollForward = true, canScrollBackward = true),
            1e-5f,
        )
    }


    @Test
    fun `computeContinuousScrollPageMetrics matches trim, paragraph gaps across block splits, and empty trailing pages`() {
        val sliceBlock0 = PageSlice.RuleSlice(
            blockIndex = 0,
            xPx = 0,
            yPx = 20,
            widthPx = 100,
            heightPx = 30,
        )
        val sliceBlock0Cont = sliceBlock0.copy(yPx = 40)
        val sliceBlock1 = sliceBlock0.copy(blockIndex = 1, yPx = 30)
        val pages = listOf(
            RenderedPage(0, listOf(sliceBlock0), 0, 10, null, isFinalPage = false, contentBottomPx = 300),
            RenderedPage(1, listOf(sliceBlock0Cont), 10, 20, null, isFinalPage = false, contentBottomPx = 240),
            RenderedPage(2, listOf(sliceBlock1), 20, 30, null, isFinalPage = false, contentBottomPx = 230),
            RenderedPage(3, emptyList(), 30, 30, null, isFinalPage = true, contentBottomPx = 100),
        )
        val metrics = computeContinuousScrollPageMetrics(
            pages = pages,
            outerVerticalMarginPx = 24,
            paragraphGapPx = 18,
            effectiveScrollTopCutoutPx = 50,
        )
        assertEquals(4, metrics.size)
        // Page 0 trims top cutout and has no top gap
        assertEquals(50, metrics[0].trimTopPx)
        assertEquals(0, metrics[0].topGapPx)
        assertEquals(250, metrics[0].contentHeightPx)
        assertEquals(250, metrics[0].totalItemHeightPx)
        // Page 1 continues block 0 -> 0 topGap, trims yPx = 40
        assertEquals(40, metrics[1].trimTopPx)
        assertEquals(0, metrics[1].topGapPx)
        assertEquals(200, metrics[1].contentHeightPx)
        // Page 2 starts block 1 -> paragraphGapPx = 18, trims yPx = 30
        assertEquals(30, metrics[2].trimTopPx)
        assertEquals(18, metrics[2].topGapPx)
        assertEquals(200, metrics[2].contentHeightPx)
        assertEquals(218, metrics[2].totalItemHeightPx)
        // Page 3 empty non-zero index -> 0 height
        assertEquals(0, metrics[3].totalItemHeightPx)

        // Default edge-to-edge continuous scroll (effectiveScrollTopCutoutPx = 0) preserves page 0 top margin (trimTopPx = 0)
        val fullBleedMetrics = computeContinuousScrollPageMetrics(
            pages = pages,
            outerVerticalMarginPx = 24,
            paragraphGapPx = 18,
        )
        assertEquals(0, fullBleedMetrics[0].trimTopPx)
        assertEquals(300, fullBleedMetrics[0].contentHeightPx)
        assertEquals(300, fullBleedMetrics[0].totalItemHeightPx)
        assertEquals(40, fullBleedMetrics[1].trimTopPx)
    }


    @Test
    fun `shouldShowReaderOverlayDismissScrim keeps continuous scroll unblocked unless sheet or confirm is open`() {
        // Overlay hidden without sheets -> no scrim
        assertFalse(
            shouldShowReaderOverlayDismissScrim(
                showOverlay = false,
                showFormattingSheet = false,
                confirmAction = ConfirmAction.NONE,
                isPaginated = false,
            ),
        )
        assertFalse(
            shouldShowReaderOverlayDismissScrim(
                showOverlay = false,
                showFormattingSheet = false,
                confirmAction = ConfirmAction.NONE,
                isPaginated = true,
            ),
        )

        // Overlay visible in continuous scroll without formatting/confirm -> NO scrim so scrolling works cleanly
        assertFalse(
            shouldShowReaderOverlayDismissScrim(
                showOverlay = true,
                showFormattingSheet = false,
                confirmAction = ConfirmAction.NONE,
                isPaginated = false,
            ),
        )

        // Overlay visible in paginated mode -> scrim shown
        assertTrue(
            shouldShowReaderOverlayDismissScrim(
                showOverlay = true,
                showFormattingSheet = false,
                confirmAction = ConfirmAction.NONE,
                isPaginated = true,
            ),
        )

        // Formatting sheet or confirm prompt -> scrim shown in both modes
        assertTrue(
            shouldShowReaderOverlayDismissScrim(
                showOverlay = true,
                showFormattingSheet = true,
                confirmAction = ConfirmAction.NONE,
                isPaginated = false,
            ),
        )
        assertTrue(
            shouldShowReaderOverlayDismissScrim(
                showOverlay = true,
                showFormattingSheet = false,
                confirmAction = ConfirmAction.ARCHIVE_ARTICLE,
                isPaginated = false,
            ),
        )
    }


    @Test
    fun `shouldShowHomeSyncBanner enforces empty list, initial sync, 2s delay, ETA and fraction gates, and latch`() {
        val initialEarly = SyncProgress(active = true, isInitialSync = true, completed = 0, total = 0)
        val initialLate = SyncProgress(active = true, isInitialSync = true, completed = 80, total = 100)
        val routineNoTotal = SyncProgress(active = true, isInitialSync = false, completed = 0, total = 0)
        val routineZeroSmall = SyncProgress(active = true, isInitialSync = false, completed = 0, total = 3)
        val routineZeroLarge = SyncProgress(active = true, isInitialSync = false, completed = 0, total = 4)
        val routineSlow = SyncProgress(active = true, isInitialSync = false, completed = 2, total = 10)
        val routineFast = SyncProgress(active = true, isInitialSync = false, completed = 1, total = 2)
        val routineAlmostDone = SyncProgress(active = true, isInitialSync = false, completed = 4, total = 9)
        val routine60 = SyncProgress(active = true, isInitialSync = false, completed = 60, total = 100)
        val routine95 = SyncProgress(active = true, isInitialSync = false, completed = 95, total = 100)
        val inactive = SyncProgress(active = false, isInitialSync = true, completed = 10, total = 100)

        // Empty list or inactive sync -> never shown
        assertFalse(shouldShowHomeSyncBanner(isListEmpty = true, progress = initialEarly, elapsedMs = 5_000L, routineBannerLatched = true))
        assertFalse(shouldShowHomeSyncBanner(isListEmpty = false, progress = inactive, elapsedMs = 5_000L, routineBannerLatched = true))

        // Initial sync -> shown immediately
        assertTrue(shouldShowHomeSyncBanner(isListEmpty = false, progress = initialEarly, elapsedMs = 0L, routineBannerLatched = false))
        assertTrue(shouldShowHomeSyncBanner(isListEmpty = false, progress = initialLate, elapsedMs = 0L, routineBannerLatched = false))

        // Routine sync before 2s -> hidden even if slow
        assertFalse(shouldShowHomeSyncBanner(isListEmpty = false, progress = routineSlow, elapsedMs = 1_999L, routineBannerLatched = false))

        // Routine sync after 2s with total == 0 -> hidden
        assertFalse(shouldShowHomeSyncBanner(isListEmpty = false, progress = routineNoTotal, elapsedMs = 5_000L, routineBannerLatched = false))

        // Zero completed at 2s: small batch (< 4 items) stays hidden until 3.5s; larger batch (>= 4) shows at 2s
        assertFalse(shouldShowHomeSyncBanner(isListEmpty = false, progress = routineZeroSmall, elapsedMs = 2_000L, routineBannerLatched = false))
        assertTrue(shouldShowHomeSyncBanner(isListEmpty = false, progress = routineZeroSmall, elapsedMs = 3_500L, routineBannerLatched = false))
        assertTrue(shouldShowHomeSyncBanner(isListEmpty = false, progress = routineZeroLarge, elapsedMs = 2_000L, routineBannerLatched = false))

        // Observed pace at 2s:
        // - 2/10 done -> 8s remaining & 20% done -> shown
        assertTrue(shouldShowHomeSyncBanner(isListEmpty = false, progress = routineSlow, elapsedMs = 2_000L, routineBannerLatched = false))
        // - 1/2 done -> 50% done & 2s remaining -> hidden
        assertFalse(shouldShowHomeSyncBanner(isListEmpty = false, progress = routineFast, elapsedMs = 2_000L, routineBannerLatched = false))
        // - 4/9 done (44% < 50%) at 2s -> 2.5s remaining (< 3s) -> hidden
        assertFalse(shouldShowHomeSyncBanner(isListEmpty = false, progress = routineAlmostDone, elapsedMs = 2_000L, routineBannerLatched = false))
        // - 4/9 done at 2.4s -> 3.0s remaining (>= 3s) -> shown
        assertTrue(shouldShowHomeSyncBanner(isListEmpty = false, progress = routineAlmostDone, elapsedMs = 2_400L, routineBannerLatched = false))
        // - 60% done even with long remaining -> hidden before latch
        assertFalse(shouldShowHomeSyncBanner(isListEmpty = false, progress = routine60, elapsedMs = 10_000L, routineBannerLatched = false))

        // Once latched, stays shown at 60% and 95% while active == true
        assertTrue(shouldShowHomeSyncBanner(isListEmpty = false, progress = routine60, elapsedMs = 2_000L, routineBannerLatched = true))
        assertTrue(shouldShowHomeSyncBanner(isListEmpty = false, progress = routine95, elapsedMs = 2_000L, routineBannerLatched = true))
        assertFalse(shouldShowHomeSyncBanner(isListEmpty = false, progress = routine95.copy(active = false), elapsedMs = 2_000L, routineBannerLatched = true))
    }


    @Test
    fun `resolveFinalPageFavoriteButtonSpec maps unfavorited and favorited states`() {
        val unfavorited = resolveFinalPageFavoriteButtonSpec(isFavorite = false)
        assertEquals("Favorite", unfavorited.label)
        assertEquals("Add to favorites", unfavorited.contentDescription)
        assertFalse(unfavorited.filled)
        assertFalse(unfavorited.heartFilled)

        val favorited = resolveFinalPageFavoriteButtonSpec(isFavorite = true)
        assertEquals("Favorited", favorited.label)
        assertEquals("Remove from favorites", favorited.contentDescription)
        assertTrue(favorited.filled)
        assertTrue(favorited.heartFilled)
    }


    @Test
    fun `resolveFinalPagePrimaryActionSpec maps all document locations and book statuses`() {
        val feedSpec = resolveFinalPagePrimaryActionSpec(
            ReaderDocumentEntity(
                id = "feed_doc",
                kind = DocumentKinds.ARTICLE,
                location = DocumentLocations.FEED,
                title = "Feed",
            ),
        )
        assertEquals("Unread", feedSpec.label)
        assertEquals("Mark unread", feedSpec.contentDescription)
        assertEquals(FinalPageActionGlyph.EYE_OFF, feedSpec.glyph)

        val laterSpec = resolveFinalPagePrimaryActionSpec(
            ReaderDocumentEntity(
                id = "later_doc",
                kind = DocumentKinds.ARTICLE,
                location = DocumentLocations.LATER,
                title = "Later",
            ),
        )
        assertEquals("Archive", laterSpec.label)
        assertEquals("Archive article", laterSpec.contentDescription)
        assertEquals(FinalPageActionGlyph.CHECKMARK, laterSpec.glyph)

        val archivedSpec = resolveFinalPagePrimaryActionSpec(
            ReaderDocumentEntity(
                id = "archive_doc",
                kind = DocumentKinds.ARTICLE,
                location = DocumentLocations.ARCHIVE,
                title = "Archive",
            ),
        )
        assertEquals("Saved", archivedSpec.label)
        assertEquals("Move article to Saved", archivedSpec.contentDescription)
        assertEquals(FinalPageActionGlyph.BOOKMARK, archivedSpec.glyph)

        for (activeShelf in listOf("want_to_read", "currently_reading")) {
            val activeBookSpec = resolveFinalPagePrimaryActionSpec(
                ReaderDocumentEntity(
                    id = "book_$activeShelf",
                    kind = DocumentKinds.BOOK,
                    location = DocumentLocations.LATER,
                    shelf = activeShelf,
                    title = "Active Book",
                ),
            )
            assertEquals("Finish", activeBookSpec.label)
            assertEquals("Mark book finished", activeBookSpec.contentDescription)
            assertEquals(FinalPageActionGlyph.CHECKMARK, activeBookSpec.glyph)
        }

        val finishedBookSpec = resolveFinalPagePrimaryActionSpec(
            ReaderDocumentEntity(
                id = "book_finished",
                kind = DocumentKinds.BOOK,
                location = DocumentLocations.ARCHIVE,
                shelf = "finished",
                title = "Finished Book",
            ),
        )
        assertEquals("Read Again", finishedBookSpec.label)
        assertEquals("Read book again", finishedBookSpec.contentDescription)
        assertEquals(FinalPageActionGlyph.RESTART, finishedBookSpec.glyph)

        val dnfBookSpec = resolveFinalPagePrimaryActionSpec(
            ReaderDocumentEntity(
                id = "book_dnf",
                kind = DocumentKinds.BOOK,
                location = DocumentLocations.ARCHIVE,
                shelf = "did_not_finish",
                title = "DNF Book",
            ),
        )
        assertEquals("Read Again", dnfBookSpec.label)
        assertEquals("Read book again", dnfBookSpec.contentDescription)
        assertEquals(FinalPageActionGlyph.RESTART, dnfBookSpec.glyph)
    }

}
