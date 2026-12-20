package com.epod.reader.ui

import com.epod.eink.ui.components.SETTINGS_MAX_SECTION_SPACING_DP
import com.epod.eink.ui.components.SETTINGS_MIN_SECTION_SPACING_DP
import com.epod.eink.ui.components.computeSettingsVerticalRhythm
import com.epod.reader.testutil.KOMPAKT_TEST_VIEWPORTS
import com.epod.reader.ui.screens.computeArticleMetaRowHeightDp
import com.epod.reader.ui.screens.computeArticleRowLayout
import com.epod.reader.ui.screens.computeReaderSettingsEstimatedContentHeightDp
import com.epod.reader.ui.screens.computeReaderSettingsGapCount
import com.epod.reader.ui.screens.ReaderStatusClockBatteryState
import com.epod.reader.ui.screens.extractBatteryPercent
import org.junit.Assert.assertNull
import com.epod.reader.data.BookViewMode
import com.epod.reader.data.DocumentKinds
import com.epod.reader.data.DocumentLocations
import com.epod.reader.data.ReaderDocumentEntity
import com.epod.reader.data.SyncProgress
import com.epod.reader.engine.AnchorPosition
import com.epod.reader.engine.DisplayConfigBucket
import com.epod.reader.engine.DocBlock
import com.epod.reader.engine.EmbedKind
import com.epod.reader.engine.PARAGRAPH_GAP_EM
import com.epod.reader.engine.PageLayoutEngine
import com.epod.reader.engine.PageLayoutMetrics
import com.epod.reader.engine.PageSlice
import com.epod.reader.engine.PaginatedDocument
import com.epod.reader.engine.ParsedDocument
import com.epod.reader.engine.ReaderFormatting
import com.epod.reader.engine.RenderedPage
import com.epod.reader.engine.RichText
import com.epod.reader.engine.TextSliceRole
import com.epod.reader.engine.TocEntry
import com.epod.reader.testutil.DeterministicTestMeasurer
import com.epod.eink.ui.components.EINK_EXPANDED_MIN_EDGE_GUTTER_DP
import com.epod.eink.ui.components.computeExpandedOuterHorizontalPaddingDp
import com.epod.eink.ui.components.computeResponsiveRowHorizontalPaddingDp
import com.epod.eink.ui.components.computeResponsiveTopBarHorizontalPaddingDp
import com.epod.reader.ui.ConfirmAction
import com.epod.reader.ui.components.computeAspectPreservingGifTargetSize
import com.epod.reader.ui.screens.ContinuousScrollAnchor
import com.epod.reader.ui.screens.ContinuousScrollPageMetrics
import com.epod.reader.ui.screens.ContinuousScrollTarget
import com.epod.reader.ui.screens.FinalPageActionGlyph
import com.epod.reader.ui.screens.FORMATTING_CONTROL_MAX_WIDTH_DP
import com.epod.reader.ui.screens.READER_FOOTER_WIDE_CENTER_CHAPTER_THRESHOLD_DP
import com.epod.reader.ui.screens.READER_SPARSE_ARTICLE_MIN_PAGES
import com.epod.reader.ui.screens.READER_SPARSE_BOOK_MIN_PAGES
import com.epod.reader.ui.screens.READER_SPARSE_PROGRESS_BUCKETS
import com.epod.reader.ui.screens.ReaderTapAction
import com.epod.reader.ui.screens.captureContinuousScrollAnchor
import com.epod.reader.ui.screens.computeAdaptiveArticleRowsPerPage
import com.epod.reader.ui.screens.computeAdaptiveBookListRowsPerPage
import com.epod.reader.ui.screens.computeArticleItemsPerPage
import com.epod.reader.ui.screens.computeArticleMinTwoLineNoSnippetSlotDp
import com.epod.reader.ui.screens.computeBookListRowLayout
import com.epod.reader.ui.screens.computeCenteredStatusStripSlotWidthPx
import com.epod.reader.ui.screens.computeCompactBookFooterMaxRightDp
import com.epod.reader.ui.screens.computeContinuousScrollPage0CutoutTrimPx
import com.epod.reader.ui.screens.computeContinuousScrollPageMetrics
import com.epod.reader.ui.screens.computeContinuousScrollProgressFraction
import com.epod.reader.ui.screens.computeFormattingControlMaxWidthDp
import com.epod.reader.ui.screens.computeMinExposedReadingTextHeightDp
import com.epod.reader.ui.screens.computeScrollableBookColumns
import com.epod.reader.ui.screens.computeStatusStripSideMaxWidthsPx
import com.epod.reader.ui.screens.isContinuousReaderTopHeaderDocked
import com.epod.reader.ui.screens.quantizeReaderProgressFraction
import com.epod.reader.ui.screens.resolveActiveReaderCharOffset
import com.epod.reader.ui.screens.resolveActiveTocIndex
import com.epod.reader.ui.screens.resolveArticleSnippetMaxLines
import com.epod.reader.ui.screens.resolveContinuousScrollTarget
import com.epod.reader.ui.screens.resolveDualPaneTapTarget
import com.epod.reader.ui.screens.resolveFinalPageFavoriteButtonSpec
import com.epod.reader.ui.screens.resolveFinalPagePrimaryActionSpec
import com.epod.reader.ui.screens.resolvePaginatedReaderTapDecision
import com.epod.reader.ui.screens.resolveReaderBottomProgressFraction
import com.epod.reader.ui.screens.resolveStatusStripPageIndex
import com.epod.reader.ui.screens.shouldPropagateReaderScrollOverlayChange
import com.epod.reader.ui.screens.shouldShowContinuousTopBarDivider
import com.epod.reader.ui.screens.shouldShowHomeSyncBanner
import com.epod.reader.ui.screens.shouldShowReaderOverlayDismissScrim
import com.epod.reader.ui.screens.shouldShowReaderTopBar
import com.epod.reader.ui.screens.shouldStackFormattingRow
import com.epod.reader.ui.screens.shouldUseCompactBookFooter
import com.epod.reader.ui.screens.shouldUseCompactLandscapeBookRow
import com.epod.reader.ui.screens.shouldUseEqualHomeToggleWeights
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ResponsiveLayoutHelperTest {

    @Test
    fun `computeScrollableBookColumns adapts across compact, medium, and expanded widths`() {
        assertEquals(2, computeScrollableBookColumns(320f))
        assertEquals(2, computeScrollableBookColumns(519.9f))
        assertEquals(3, computeScrollableBookColumns(520f))
        assertEquals(3, computeScrollableBookColumns(759.9f))
        assertEquals(4, computeScrollableBookColumns(760f))
        assertEquals(4, computeScrollableBookColumns(1200f))
        assertEquals(2, computeScrollableBookColumns(Float.NaN))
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
                com.epod.reader.engine.MeasureRequest(
                    text = RichText.plain("Right Heading"),
                    style = com.epod.reader.engine.BlockTextStyle(
                        fontFamily = com.epod.reader.engine.ReaderFontFamily.SERIF,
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
        assertEquals(6, HomePaginationHelper.booksPageSize(BookViewMode.LIST))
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
        assertEquals("Unseen", feedSpec.label)
        assertEquals("Mark unseen", feedSpec.contentDescription)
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

    @Test
    fun settingsVerticalRhythm_capsSpacingOnLargeScreensAndFits480x800SingleScreen() {
        for (showPostToFeed in listOf(true, false)) {
            val expectedHeightDp = if (showPostToFeed) 342f else 306f
            val expectedGapCount = if (showPostToFeed) 11 else 10
            val actualHeightDp = computeReaderSettingsEstimatedContentHeightDp(showPostToFeed)
            val actualGapCount = computeReaderSettingsGapCount(showPostToFeed)
            assertEquals(expectedHeightDp, actualHeightDp, 0.001f)
            assertEquals(expectedGapCount, actualGapCount)

            val tallPhone = computeSettingsVerticalRhythm(
                availableHeightDp = 820f,
                estimatedContentHeightDp = actualHeightDp,
                gapCount = actualGapCount,
            )
            assertEquals(SETTINGS_MAX_SECTION_SPACING_DP, tallPhone.sectionSpacingDp, 0.001f)
            assertEquals(12f, tallPhone.verticalPaddingDp, 0.001f)

            val kompaktGestureNav = computeSettingsVerticalRhythm(
                availableHeightDp = 461f,
                estimatedContentHeightDp = actualHeightDp,
                gapCount = actualGapCount,
            )
            assertEquals(12f, kompaktGestureNav.verticalPaddingDp, 0.001f)
            val expectedGestureSpacing = ((461f - 24f - actualHeightDp) / actualGapCount.toFloat())
                .coerceIn(SETTINGS_MIN_SECTION_SPACING_DP, SETTINGS_MAX_SECTION_SPACING_DP)
            assertEquals(expectedGestureSpacing, kompaktGestureNav.sectionSpacingDp, 0.001f)
            val gestureTotalDp = kompaktGestureNav.verticalPaddingDp * 2f +
                kompaktGestureNav.sectionSpacingDp * actualGapCount.toFloat() +
                actualHeightDp
            assertTrue("Expected gesture nav total ($gestureTotalDp) <= 461f (showPostToFeed=$showPostToFeed)", gestureTotalDp <= 461.01f)

            val nonEInkHeightDp = actualHeightDp + 32f
            val nonEInkGapCount = actualGapCount + 1
            val kompaktNonEInkGestureNav = computeSettingsVerticalRhythm(
                availableHeightDp = 461f,
                estimatedContentHeightDp = nonEInkHeightDp,
                gapCount = nonEInkGapCount,
            )
            val nonEInkGestureTotalDp = kompaktNonEInkGestureNav.verticalPaddingDp * 2f +
                kompaktNonEInkGestureNav.sectionSpacingDp * nonEInkGapCount.toFloat() +
                nonEInkHeightDp
            if (!showPostToFeed) {
                assertEquals(9.0f, kompaktNonEInkGestureNav.sectionSpacingDp, 0.01f)
                assertTrue(
                    "Expected Non E-Ink total ($nonEInkGestureTotalDp) <= 461f without Post to Feed",
                    nonEInkGestureTotalDp <= 461.01f,
                )
            } else {
                // With Post to Feed + Non E-Ink theme row, spacing clamps to 8dp and verticalScroll absorbs the extra 33dp
                assertEquals(SETTINGS_MIN_SECTION_SPACING_DP, kompaktNonEInkGestureNav.sectionSpacingDp, 0.001f)
                assertEquals(494f, nonEInkGestureTotalDp, 0.01f)
            }

            val kompakt3ButtonNav = computeSettingsVerticalRhythm(
                availableHeightDp = 413f,
                estimatedContentHeightDp = actualHeightDp,
                gapCount = actualGapCount,
            )
            assertEquals(8f, kompakt3ButtonNav.verticalPaddingDp, 0.001f)
            val total413Dp = kompakt3ButtonNav.verticalPaddingDp * 2f +
                kompakt3ButtonNav.sectionSpacingDp * actualGapCount.toFloat() +
                actualHeightDp
            if (!showPostToFeed) {
                assertEquals(9.1f, kompakt3ButtonNav.sectionSpacingDp, 0.01f)
                assertTrue("Expected total ($total413Dp) <= 413f (showPostToFeed=$showPostToFeed)", total413Dp <= 413.01f)
            } else {
                // With Post to Feed on 413dp 3-button nav, spacing clamps to 8dp and verticalScroll absorbs the extra 33dp
                assertEquals(SETTINGS_MIN_SECTION_SPACING_DP, kompakt3ButtonNav.sectionSpacingDp, 0.001f)
                assertEquals(446f, total413Dp, 0.01f)
            }

            val largeFont = computeSettingsVerticalRhythm(
                availableHeightDp = 413f,
                fontScale = 1.6f,
                estimatedContentHeightDp = actualHeightDp,
                gapCount = actualGapCount,
            )
            assertEquals(SETTINGS_MIN_SECTION_SPACING_DP, largeFont.sectionSpacingDp, 0.001f)
        }
    }

    @Test
    fun articleRowLayout_fitsTwoLineTitlesAcrossKompaktViewportsWithoutOverflow() {
        for (availableHeightDp in KOMPAKT_TEST_VIEWPORTS) {
            val spec = computeArticleRowLayout(availableHeightDp = availableHeightDp)
            assertEquals("Expected 2-line title for height $availableHeightDp", 2, spec.titleMaxLines)
            val expectedSnippetMaxLines = if (availableHeightDp >= 413f) 2 else 1
            assertEquals(
                "Expected $expectedSnippetMaxLines-line snippet for height $availableHeightDp",
                expectedSnippetMaxLines,
                spec.snippetMaxLines,
            )
            val textHeightDp = (if (spec.snippetMaxLines == 2) 74f else 57f) + computeArticleMetaRowHeightDp(1f)
            assertTrue(
                "Expected no overflow for height $availableHeightDp (spec=$spec)",
                spec.verticalPaddingDp * 2f + spec.rowGapDp * 2f + textHeightDp <= spec.slotHeightDp + 0.01f,
            )
        }

        val largeScaleSpec = computeArticleRowLayout(
            availableHeightDp = 413.33f,
            fontScale = 1.35f,
        )
        assertEquals(2, largeScaleSpec.titleMaxLines)
        assertEquals(0, largeScaleSpec.snippetMaxLines)
        assertEquals(0, largeScaleSpec.singleLineTitleSnippetMaxLines)
        assertTrue(
            largeScaleSpec.verticalPaddingDp * 2f + largeScaleSpec.rowGapDp +
                40f * 1.35f + computeArticleMetaRowHeightDp(1.35f) <=
                largeScaleSpec.slotHeightDp + 0.01f,
        )
    }

    @Test
    fun computeArticleItemsPerPage_keepsFourOnKompaktAndScalesWithComfortablePadding() {
        for (kompaktHeight in KOMPAKT_TEST_VIEWPORTS.filter { it <= 450f }) {
            assertEquals(
                "Expected 4 rows for Kompakt viewport $kompaktHeight",
                4,
                computeArticleItemsPerPage(availableHeightDp = kompaktHeight),
            )
        }

        assertEquals(4, computeArticleItemsPerPage(availableHeightDp = 530f))
        assertEquals(5, computeArticleItemsPerPage(availableHeightDp = 650f))
        assertEquals(6, computeArticleItemsPerPage(availableHeightDp = 750f))

        // Larger font scales fit fewer rows on the same viewport
        assertEquals(5, computeArticleItemsPerPage(availableHeightDp = 650f, fontScale = 1f))
        assertEquals(4, computeArticleItemsPerPage(availableHeightDp = 650f, fontScale = 1.3f))
        assertEquals(4, computeArticleItemsPerPage(availableHeightDp = 650f, fontScale = 1.5f))

        for (heightDp in KOMPAKT_TEST_VIEWPORTS + listOf(530f, 750f)) {
            val rows = computeArticleItemsPerPage(availableHeightDp = heightDp)
            val spec = computeArticleRowLayout(availableHeightDp = heightDp, rowsPerPage = rows)
            assertEquals(2, spec.titleMaxLines)
            val textHeightDp = (if (spec.snippetMaxLines == 2) 74f else 57f) + computeArticleMetaRowHeightDp(1f)
            assertTrue(
                "Expected no overflow for height $heightDp, rows=$rows (spec=$spec)",
                spec.verticalPaddingDp * 2f + spec.rowGapDp * 2f + textHeightDp <= spec.slotHeightDp + 0.01f,
            )
            if (rows > ReaderViewModel.ARTICLES_PER_PAGE) {
                assertEquals(2, spec.snippetMaxLines)
                assertTrue(
                    "Expected >= 9dp vertical padding for dynamic rows=$rows at height=$heightDp",
                    spec.verticalPaddingDp >= 9f,
                )
            }
        }

        // Sync banner reducing inner height on a tall screen tightens padding without overflow
        val outerRows = computeArticleItemsPerPage(availableHeightDp = 650f)
        assertEquals(5, outerRows)
        val bannerSpec = computeArticleRowLayout(availableHeightDp = 611f, rowsPerPage = outerRows)
        assertEquals(2, bannerSpec.titleMaxLines)
        assertEquals(2, bannerSpec.snippetMaxLines)
        assertTrue(
            bannerSpec.verticalPaddingDp * 2f + bannerSpec.rowGapDp * 2f +
                74f + computeArticleMetaRowHeightDp(1f) <=
                bannerSpec.slotHeightDp + 0.01f,
        )

        // Large fontScale (1.5f) with sync banner height reduction also fits without overflow
        val largeScaleOuterRows = computeArticleItemsPerPage(availableHeightDp = 650f, fontScale = 1.5f)
        assertEquals(4, largeScaleOuterRows)
        val largeScaleBannerSpec = computeArticleRowLayout(
            availableHeightDp = 611f,
            fontScale = 1.5f,
            rowsPerPage = largeScaleOuterRows,
        )
        assertEquals(2, largeScaleBannerSpec.titleMaxLines)
        assertEquals(2, largeScaleBannerSpec.snippetMaxLines)
        assertTrue(
            largeScaleBannerSpec.verticalPaddingDp * 2f + largeScaleBannerSpec.rowGapDp * 2f +
                74f * 1.5f + computeArticleMetaRowHeightDp(1.5f) <=
                largeScaleBannerSpec.slotHeightDp + 0.01f,
        )
        val kompaktLargeScaleBannerRows = computeArticleItemsPerPage(availableHeightDp = 413.33f, fontScale = 1.5f)
        assertEquals(4, kompaktLargeScaleBannerRows)
        val kompaktLargeScaleBannerSpec = computeArticleRowLayout(
            availableHeightDp = 374.33f,
            fontScale = 1.5f,
            rowsPerPage = kompaktLargeScaleBannerRows,
        )
        assertEquals(2, kompaktLargeScaleBannerSpec.titleMaxLines)
        assertEquals(0, kompaktLargeScaleBannerSpec.snippetMaxLines)
        assertEquals(0, kompaktLargeScaleBannerSpec.singleLineTitleSnippetMaxLines)
        assertTrue(
            kompaktLargeScaleBannerSpec.verticalPaddingDp * 2f + kompaktLargeScaleBannerSpec.rowGapDp +
                40f * 1.5f + computeArticleMetaRowHeightDp(1.5f) <=
                kompaktLargeScaleBannerSpec.slotHeightDp + 0.01f,
        )
    }

    @Test
    fun extractBatteryPercent_computesClampedPercentAndRejectsInvalidOrNullInputs() {
        assertNull(extractBatteryPercent(null))
        assertNull(extractBatteryPercent(level = -1, scale = 100))
        assertNull(extractBatteryPercent(level = 50, scale = 0))
        assertNull(extractBatteryPercent(level = 50, scale = -10))
        assertEquals(0, extractBatteryPercent(level = 0, scale = 100))
        assertEquals(75, extractBatteryPercent(level = 75, scale = 100))
        assertEquals(67, extractBatteryPercent(level = 2, scale = 3))
        assertEquals(100, extractBatteryPercent(level = 120, scale = 100))
    }

    @Test
    fun readerStatusClockBatteryState_samplesOnlyOnPageFlipJumpDocChangeOrResume() {
        var nowMs = 1_000L
        var batteryPct: Int? = 84
        var clockCalls = 0
        var batteryCalls = 0
        val state = ReaderStatusClockBatteryState(
            nowMsProvider = {
                clockCalls++
                nowMs
            },
            batteryPercentProvider = {
                batteryCalls++
                batteryPct
            },
        )

        // Initial active sample reads clock + battery once
        val initial = state.sampleIfNeeded(isActive = true, docId = "doc-1", pageIndex = 0, jumpSeq = 0L)
        assertEquals(1_000L, initial.nowEpochMs)
        assertEquals(84, initial.batteryPercent)
        assertEquals(1, clockCalls)
        assertEquals(1, batteryCalls)

        // Repeated recompositions on the same page do NOT re-sample even when clock/battery change
        nowMs = 61_000L
        batteryPct = 83
        val idleRecompose = state.sampleIfNeeded(isActive = true, docId = "doc-1", pageIndex = 0, jumpSeq = 0L)
        assertEquals(1_000L, idleRecompose.nowEpochMs)
        assertEquals(84, idleRecompose.batteryPercent)
        assertEquals(1, clockCalls)
        assertEquals(1, batteryCalls)

        // Page flip triggers immediate fresh sample
        val flipped = state.sampleIfNeeded(isActive = true, docId = "doc-1", pageIndex = 1, jumpSeq = 0L)
        assertEquals(61_000L, flipped.nowEpochMs)
        assertEquals(83, flipped.batteryPercent)
        assertEquals(2, clockCalls)
        assertEquals(2, batteryCalls)

        // Same-page jump (jumpSeq change) triggers fresh sample
        nowMs = 121_000L
        batteryPct = 82
        val jumped = state.sampleIfNeeded(isActive = true, docId = "doc-1", pageIndex = 1, jumpSeq = 1L)
        assertEquals(121_000L, jumped.nowEpochMs)
        assertEquals(82, jumped.batteryPercent)
        assertEquals(3, clockCalls)
        assertEquals(3, batteryCalls)

        // Document change triggers fresh sample; transient null preserves prior battery percent
        nowMs = 181_000L
        batteryPct = null
        val docChanged = state.sampleIfNeeded(isActive = true, docId = "doc-2", pageIndex = 1, jumpSeq = 1L)
        assertEquals(181_000L, docChanged.nowEpochMs)
        assertEquals(82, docChanged.batteryPercent)
        assertEquals(4, clockCalls)
        assertEquals(4, batteryCalls)

        // Inactive (paused/screen-off) performs zero battery IPC and caches snapshot, then re-samples on resume
        nowMs = 241_000L
        batteryPct = 80
        val inactive = state.sampleIfNeeded(isActive = false, docId = "doc-2", pageIndex = 1, jumpSeq = 1L)
        assertEquals(181_000L, inactive.nowEpochMs)
        assertEquals(82, inactive.batteryPercent)
        assertEquals(4, clockCalls)
        assertEquals(4, batteryCalls)

        val resumed = state.sampleIfNeeded(isActive = true, docId = "doc-2", pageIndex = 1, jumpSeq = 1L)
        assertEquals(241_000L, resumed.nowEpochMs)
        assertEquals(80, resumed.batteryPercent)
        assertEquals(5, clockCalls)
        assertEquals(5, batteryCalls)
    }

    @Test
    fun readerStatusClockBatteryState_resamplesWhenRevealingClockWhileActiveAndNeverWhileInactive() {
        var nowMs = 10_000L
        var batteryPct: Int? = 90
        var clockCalls = 0
        var batteryCalls = 0
        val state = ReaderStatusClockBatteryState(
            nowMsProvider = {
                clockCalls++
                nowMs
            },
            batteryPercentProvider = {
                batteryCalls++
                batteryPct
            },
        )

        // Initial sample with clock hidden (compact chapter view)
        val initial = state.sampleIfNeeded(
            isActive = true,
            docId = "book-1",
            pageIndex = 0,
            jumpSeq = 0L,
            compactBookFooterShowClock = false,
        )
        assertEquals(10_000L, initial.nowEpochMs)
        assertEquals(90, initial.batteryPercent)
        assertEquals(1, clockCalls)
        assertEquals(1, batteryCalls)

        // Same page after >1m: revealing clock (false -> true) triggers immediate fresh sample
        nowMs = 95_000L
        batteryPct = 88
        val revealed = state.sampleIfNeeded(
            isActive = true,
            docId = "book-1",
            pageIndex = 0,
            jumpSeq = 0L,
            compactBookFooterShowClock = true,
        )
        assertEquals(95_000L, revealed.nowEpochMs)
        assertEquals(88, revealed.batteryPercent)
        assertEquals(2, clockCalls)
        assertEquals(2, batteryCalls)

        // Repeated recomposition while clock stays true does NOT re-sample
        nowMs = 120_000L
        batteryPct = 87
        val steadyTrue = state.sampleIfNeeded(
            isActive = true,
            docId = "book-1",
            pageIndex = 0,
            jumpSeq = 0L,
            compactBookFooterShowClock = true,
        )
        assertEquals(95_000L, steadyTrue.nowEpochMs)
        assertEquals(88, steadyTrue.batteryPercent)
        assertEquals(2, clockCalls)
        assertEquals(2, batteryCalls)

        // Hiding clock back to chapter (true -> false) does NOT waste a sample
        val hiddenAgain = state.sampleIfNeeded(
            isActive = true,
            docId = "book-1",
            pageIndex = 0,
            jumpSeq = 0L,
            compactBookFooterShowClock = false,
        )
        assertEquals(95_000L, hiddenAgain.nowEpochMs)
        assertEquals(88, hiddenAgain.batteryPercent)
        assertEquals(2, clockCalls)
        assertEquals(2, batteryCalls)

        // Flipping false -> true while inactive (screen-off/paused) performs zero sampling
        nowMs = 180_000L
        batteryPct = 85
        val inactiveReveal = state.sampleIfNeeded(
            isActive = false,
            docId = "book-1",
            pageIndex = 0,
            jumpSeq = 0L,
            compactBookFooterShowClock = true,
        )
        assertEquals(95_000L, inactiveReveal.nowEpochMs)
        assertEquals(88, inactiveReveal.batteryPercent)
        assertEquals(2, clockCalls)
        assertEquals(2, batteryCalls)

        // Resuming active samples fresh
        val resumed = state.sampleIfNeeded(
            isActive = true,
            docId = "book-1",
            pageIndex = 0,
            jumpSeq = 0L,
            compactBookFooterShowClock = true,
        )
        assertEquals(180_000L, resumed.nowEpochMs)
        assertEquals(85, resumed.batteryPercent)
        assertEquals(3, clockCalls)
        assertEquals(3, batteryCalls)
    }

    @Test
    fun feedUnseenScrolledPastIdsToMark_handlesBoundsSeenAndSessionSeen() {
        val docs = listOf(
            ReaderDocumentEntity(
                id = "u1",
                kind = DocumentKinds.ARTICLE,
                location = DocumentLocations.FEED,
                title = "Unseen 1",
                isSeen = false,
            ),
            ReaderDocumentEntity(
                id = "s2",
                kind = DocumentKinds.ARTICLE,
                location = DocumentLocations.FEED,
                title = "Already Seen 2",
                isSeen = true,
            ),
            ReaderDocumentEntity(
                id = "ss3",
                kind = DocumentKinds.ARTICLE,
                location = DocumentLocations.FEED,
                title = "Session Seen 3",
                isSeen = false,
            ),
            ReaderDocumentEntity(
                id = "u4",
                kind = DocumentKinds.ARTICLE,
                location = DocumentLocations.FEED,
                title = "Unseen 4",
                isSeen = false,
            ),
        )

        assertEquals(
            emptyList<String>(),
            HomePaginationHelper.feedUnseenScrolledPastIdsToMark(
                items = emptyList(),
                firstVisibleItemIndex = 2,
                sessionSeenIds = emptySet(),
            ),
        )
        assertEquals(
            emptyList<String>(),
            HomePaginationHelper.feedUnseenScrolledPastIdsToMark(
                items = docs,
                firstVisibleItemIndex = 0,
                sessionSeenIds = emptySet(),
            ),
        )
        assertEquals(
            emptyList<String>(),
            HomePaginationHelper.feedUnseenScrolledPastIdsToMark(
                items = docs,
                firstVisibleItemIndex = -1,
                sessionSeenIds = emptySet(),
            ),
        )
        assertEquals(
            listOf("u1"),
            HomePaginationHelper.feedUnseenScrolledPastIdsToMark(
                items = docs,
                firstVisibleItemIndex = 3,
                sessionSeenIds = setOf("ss3"),
            ),
        )
        assertEquals(
            listOf("u1", "u4"),
            HomePaginationHelper.feedUnseenScrolledPastIdsToMark(
                items = docs,
                firstVisibleItemIndex = 99,
                sessionSeenIds = setOf("ss3"),
            ),
        )
    }

    @Test
    fun `continuous scroll docked top bar helpers coordinate clearance, docked state, divider elevation, and progress`() {
        // 1. Cutout trim removes redundant cutout padding above user margin on Page 0
        assertEquals(42, computeContinuousScrollPage0CutoutTrimPx(outerVerticalMarginPx = 66, userVerticalMarginPx = 24, firstSliceYPx = 66))
        assertEquals(0, computeContinuousScrollPage0CutoutTrimPx(outerVerticalMarginPx = 24, userVerticalMarginPx = 24, firstSliceYPx = 24))
        assertEquals(10, computeContinuousScrollPage0CutoutTrimPx(outerVerticalMarginPx = 66, userVerticalMarginPx = 24, firstSliceYPx = 10))
        assertEquals(66, computeContinuousScrollPage0CutoutTrimPx(outerVerticalMarginPx = 66, userVerticalMarginPx = -10, firstSliceYPx = null))

        // 2. Docked header state: only active in continuous scroll when exposing top padding (or pre-layout page 0)
        assertFalse(isContinuousReaderTopHeaderDocked(enableScrollOverlayChrome = false, firstVisibleItemIndex = 0, firstVisibleItemOffsetPx = 0, beforeContentPaddingPx = 120, fallbackCurrentPage = 0))
        assertTrue(isContinuousReaderTopHeaderDocked(enableScrollOverlayChrome = true, firstVisibleItemIndex = null, firstVisibleItemOffsetPx = 0, beforeContentPaddingPx = 0, fallbackCurrentPage = 0))
        assertFalse(isContinuousReaderTopHeaderDocked(enableScrollOverlayChrome = true, firstVisibleItemIndex = null, firstVisibleItemOffsetPx = 0, beforeContentPaddingPx = 0, fallbackCurrentPage = 3))
        assertTrue(isContinuousReaderTopHeaderDocked(enableScrollOverlayChrome = true, firstVisibleItemIndex = 0, firstVisibleItemOffsetPx = 0, beforeContentPaddingPx = 120, fallbackCurrentPage = 0))
        assertTrue(isContinuousReaderTopHeaderDocked(enableScrollOverlayChrome = true, firstVisibleItemIndex = 0, firstVisibleItemOffsetPx = -96, beforeContentPaddingPx = 120, fallbackCurrentPage = 0))
        assertFalse(isContinuousReaderTopHeaderDocked(enableScrollOverlayChrome = true, firstVisibleItemIndex = 0, firstVisibleItemOffsetPx = -120, beforeContentPaddingPx = 120, fallbackCurrentPage = 0))
        assertFalse(isContinuousReaderTopHeaderDocked(enableScrollOverlayChrome = true, firstVisibleItemIndex = 1, firstVisibleItemOffsetPx = 0, beforeContentPaddingPx = 120, fallbackCurrentPage = 0))

        // 3. Divider & surface elevation stay hidden during loading / at scroll <= top margin,
        // then appear once scrolled into body content, when elevated by sheet/confirm, or in paginated mode
        assertFalse(shouldShowContinuousTopBarDivider(enableScrollOverlayChrome = true, firstVisibleItemIndex = 0, firstVisibleItemScrollOffsetPx = 0, page0TopMarginPx = 0, isContentLoaded = false))
        assertFalse(shouldShowContinuousTopBarDivider(enableScrollOverlayChrome = true, firstVisibleItemIndex = 0, firstVisibleItemScrollOffsetPx = 0, page0TopMarginPx = 24))
        assertFalse(shouldShowContinuousTopBarDivider(enableScrollOverlayChrome = true, firstVisibleItemIndex = 0, firstVisibleItemScrollOffsetPx = 24, page0TopMarginPx = 24))
        assertTrue(shouldShowContinuousTopBarDivider(enableScrollOverlayChrome = true, firstVisibleItemIndex = 0, firstVisibleItemScrollOffsetPx = 25, page0TopMarginPx = 24))
        assertTrue(shouldShowContinuousTopBarDivider(enableScrollOverlayChrome = true, firstVisibleItemIndex = 0, firstVisibleItemScrollOffsetPx = 0, page0TopMarginPx = 24, forceElevatedSurface = true))
        assertTrue(shouldShowContinuousTopBarDivider(enableScrollOverlayChrome = false, firstVisibleItemIndex = 0, firstVisibleItemScrollOffsetPx = 0, page0TopMarginPx = 24))

        // 4. Unified top bar stays pinned across scroll transitions whenever lockOverlayExpanded (picker/sheet/confirm) is active,
        // and overscroll expand triggers do not ping-pong showOverlay while docked and unlocked
        assertFalse(shouldShowReaderTopBar(showOverlay = false, isTopHeaderDocked = false, lockOverlayExpanded = false))
        assertTrue(shouldShowReaderTopBar(showOverlay = false, isTopHeaderDocked = true, lockOverlayExpanded = false))
        assertTrue(shouldShowReaderTopBar(showOverlay = true, isTopHeaderDocked = false, lockOverlayExpanded = false))
        assertTrue(shouldShowReaderTopBar(showOverlay = false, isTopHeaderDocked = false, lockOverlayExpanded = true))
        assertFalse(shouldPropagateReaderScrollOverlayChange(collapsed = false, isTopHeaderDocked = true, showOverlay = false, lockOverlayExpanded = false))
        assertTrue(shouldPropagateReaderScrollOverlayChange(collapsed = true, isTopHeaderDocked = true, showOverlay = false, lockOverlayExpanded = false))
        assertTrue(shouldPropagateReaderScrollOverlayChange(collapsed = false, isTopHeaderDocked = false, showOverlay = false, lockOverlayExpanded = false))
        assertTrue(shouldPropagateReaderScrollOverlayChange(collapsed = false, isTopHeaderDocked = true, showOverlay = false, lockOverlayExpanded = true))

        // 5. Progress fraction accounts accurately for beforeContentPaddingPx
        // pageItemHeights=[500, 500], beforeContentPadding=100, viewport=500 -> total=1100, maxScroll=600
        val paddedPages = intArrayOf(500, 500)
        assertEquals(0f, computeContinuousScrollProgressFraction(paddedPages, 0, 0, 500, canScrollForward = true, canScrollBackward = false, beforeContentPaddingPx = 100), 1e-6f)
        assertEquals(0.5f, computeContinuousScrollProgressFraction(paddedPages, 0, 300, 500, canScrollForward = true, canScrollBackward = true, beforeContentPaddingPx = 100), 1e-6f)
        assertEquals(1f, computeContinuousScrollProgressFraction(paddedPages, 1, 100, 500, canScrollForward = false, canScrollBackward = true, beforeContentPaddingPx = 100), 1e-6f)
    }

    @Test
    fun articleRowLayout_compactViewportOnKompakt_fitsFourRowsWithoutOverflow() {
        // Reduced compact viewports (e.g. 3-button nav or sync banners subtracting ~43.5dp) still fit 4 rows
        val reducedChromeDp = 43.5f
        val previewCompact = 437.33f - reducedChromeDp // 393.83f
        val gestureNavCompact = 413.33f - reducedChromeDp // 369.83f
        val threeButtonNavAfterBar = 365.33f - reducedChromeDp // 321.83f

        for (heightDp in listOf(previewCompact, gestureNavCompact)) {
            assertEquals(4, computeArticleItemsPerPage(availableHeightDp = heightDp, fontScale = 1.0f))
            assertEquals(4, computeAdaptiveArticleRowsPerPage(availableHeightDp = heightDp, fontScale = 1.0f))
            val spec = computeArticleRowLayout(availableHeightDp = heightDp, fontScale = 1.0f, rowsPerPage = 4)
            assertEquals("Expected 2-line title at height $heightDp", 2, spec.titleMaxLines)
            assertEquals("Expected 1-line snippet at height $heightDp", 1, spec.snippetMaxLines)
            assertEquals(
                "Expected single-line title to free a 2-line snippet at height $heightDp",
                2,
                spec.singleLineTitleSnippetMaxLines,
            )
            assertEquals(
                2,
                resolveArticleSnippetMaxLines(
                    titleLineCount = 1,
                    snippetMaxLines = spec.snippetMaxLines,
                    singleLineTitleSnippetMaxLines = spec.singleLineTitleSnippetMaxLines,
                ),
            )
            assertEquals(
                1,
                resolveArticleSnippetMaxLines(
                    titleLineCount = 2,
                    snippetMaxLines = spec.snippetMaxLines,
                    singleLineTitleSnippetMaxLines = spec.singleLineTitleSnippetMaxLines,
                ),
            )
            val textHeightDp = 57f + computeArticleMetaRowHeightDp(1.0f)
            assertTrue(
                "Expected no overflow at height $heightDp (spec=$spec)",
                spec.verticalPaddingDp * 2f + spec.rowGapDp * 2f + textHeightDp <= spec.slotHeightDp + 0.01f,
            )
            val singleLineTitleExpandedHeightDp = 54f + computeArticleMetaRowHeightDp(1.0f)
            assertTrue(
                "Expected no overflow for 1-line title + 2-line snippet at height $heightDp (spec=$spec)",
                spec.verticalPaddingDp * 2f + spec.rowGapDp * 2f + singleLineTitleExpandedHeightDp <=
                    spec.slotHeightDp + 0.01f,
            )

            // Even at 1.5x font scale, 4 rows still fit without scrolling on Kompakt Preview & gesture nav
            assertEquals(4, computeAdaptiveArticleRowsPerPage(availableHeightDp = heightDp, fontScale = 1.5f))
        }

        // 3-button nav on Kompakt keeps 4 rows at 1.0x by hiding snippets to preserve 2-line titles
        assertEquals(4, computeArticleItemsPerPage(availableHeightDp = threeButtonNavAfterBar, fontScale = 1.0f))
        assertEquals(4, computeAdaptiveArticleRowsPerPage(availableHeightDp = threeButtonNavAfterBar, fontScale = 1.0f))
        val threeButtonSpec = computeArticleRowLayout(
            availableHeightDp = threeButtonNavAfterBar,
            fontScale = 1.0f,
            rowsPerPage = 4,
        )
        assertEquals(2, threeButtonSpec.titleMaxLines)
        assertEquals(0, threeButtonSpec.snippetMaxLines)
        assertEquals(0, threeButtonSpec.singleLineTitleSnippetMaxLines)
        assertTrue(
            threeButtonSpec.verticalPaddingDp * 2f + threeButtonSpec.rowGapDp +
                40f + computeArticleMetaRowHeightDp(1.0f) <=
                threeButtonSpec.slotHeightDp + 0.01f,
        )

        // Two-line titles take priority over 1-line title + snippet before dropping to extreme compact fallback
        val prioritizeTitleSpec = computeArticleRowLayout(
            availableHeightDp = 325f,
            fontScale = 1.0f,
            rowsPerPage = 4,
        )
        assertEquals(2, prioritizeTitleSpec.titleMaxLines)
        assertEquals(0, prioritizeTitleSpec.snippetMaxLines)
        assertEquals(0, prioritizeTitleSpec.singleLineTitleSnippetMaxLines)

        val extremeCompactSpec = computeArticleRowLayout(
            availableHeightDp = 220f,
            fontScale = 1.0f,
            rowsPerPage = 4,
        )
        assertEquals(1, extremeCompactSpec.titleMaxLines)
        assertEquals(0, extremeCompactSpec.snippetMaxLines)
        assertEquals(0, extremeCompactSpec.singleLineTitleSnippetMaxLines)
        assertTrue(
            extremeCompactSpec.verticalPaddingDp * 2f + extremeCompactSpec.rowGapDp +
                20f + computeArticleMetaRowHeightDp(1.0f) <=
                extremeCompactSpec.slotHeightDp + 0.01f,
        )

        // Larger fontScale on 3-button nav clamps rows < 4 and delegates cleanly to ArticleRowPage scroll fallback
        assertTrue(
            computeAdaptiveArticleRowsPerPage(availableHeightDp = threeButtonNavAfterBar, fontScale = 1.35f) < 4,
        )
    }

    @Test
    fun articleLayout_keepsFourWithoutSnippetsAtLargeFontBeforeSteppingToThree() {
        val gestureNavAfterBar = 369.83f
        for (scale in listOf(1.0f, 1.25f, 1.30f, 1.35f, 1.40f)) {
            assertEquals(
                "Expected 4 items per page at gesture-nav + bar for scale $scale",
                4,
                computeArticleItemsPerPage(availableHeightDp = gestureNavAfterBar, fontScale = scale),
            )
        }
        val gesture140 = computeArticleRowLayout(
            availableHeightDp = gestureNavAfterBar,
            fontScale = 1.40f,
            rowsPerPage = 4,
        )
        assertEquals(2, gesture140.titleMaxLines)
        assertEquals(0, gesture140.snippetMaxLines)
        assertEquals(0, gesture140.singleLineTitleSnippetMaxLines)
        assertEquals(4, computeAdaptiveArticleRowsPerPage(availableHeightDp = gestureNavAfterBar, fontScale = 1.40f, requestedRowsPerPage = 4))
        assertTrue(
            gesture140.verticalPaddingDp * 2f + gesture140.rowGapDp +
                40f * 1.40f + computeArticleMetaRowHeightDp(1.40f) <=
                gesture140.slotHeightDp + 0.01f,
        )

        val threeButtonNavAfterBar = 321.83f
        for (scale in listOf(1.0f, 1.25f)) {
            assertEquals(
                "Expected 4 items per page at 3-button + bar for scale $scale",
                4,
                computeArticleItemsPerPage(availableHeightDp = threeButtonNavAfterBar, fontScale = scale),
            )
        }
        for (scale in listOf(1.30f, 1.35f, 1.40f)) {
            assertEquals(
                "Expected fallback to 3 items per page at 3-button + bar for scale $scale",
                3,
                computeArticleItemsPerPage(availableHeightDp = threeButtonNavAfterBar, fontScale = scale),
            )
        }

        val threeButton135 = computeArticleRowLayout(
            availableHeightDp = threeButtonNavAfterBar,
            fontScale = 1.35f,
            rowsPerPage = 3,
        )
        assertEquals(2, threeButton135.titleMaxLines)
        assertEquals(1, threeButton135.snippetMaxLines)
        assertEquals(3, computeAdaptiveArticleRowsPerPage(availableHeightDp = threeButtonNavAfterBar, fontScale = 1.35f, requestedRowsPerPage = 3))
        assertTrue(
            threeButton135.verticalPaddingDp * 2f + threeButton135.rowGapDp * 2f +
                57f * 1.35f + computeArticleMetaRowHeightDp(1.35f) <=
                threeButton135.slotHeightDp + 0.01f,
        )

        val threeButton140 = computeArticleRowLayout(
            availableHeightDp = threeButtonNavAfterBar,
            fontScale = 1.40f,
            rowsPerPage = 3,
        )
        assertEquals(2, threeButton140.titleMaxLines)
        assertEquals(0, threeButton140.snippetMaxLines)
        assertEquals(0, threeButton140.singleLineTitleSnippetMaxLines)
        assertEquals(3, computeAdaptiveArticleRowsPerPage(availableHeightDp = threeButtonNavAfterBar, fontScale = 1.40f, requestedRowsPerPage = 3))
        assertTrue(
            threeButton140.verticalPaddingDp * 2f + threeButton140.rowGapDp +
                40f * 1.40f + computeArticleMetaRowHeightDp(1.40f) <=
                threeButton140.slotHeightDp + 0.01f,
        )

        assertEquals(4, computeArticleItemsPerPage(availableHeightDp = 333f, fontScale = 1.30f))
        assertEquals(3, computeArticleItemsPerPage(availableHeightDp = 333f, fontScale = 1.35f))
        assertEquals(3, computeArticleItemsPerPage(availableHeightDp = 333f, fontScale = 1.40f))

        assertEquals(0, resolveArticleSnippetMaxLines(titleLineCount = 1, snippetMaxLines = 0, singleLineTitleSnippetMaxLines = 0))
        assertEquals(0, resolveArticleSnippetMaxLines(titleLineCount = 1, snippetMaxLines = 0, singleLineTitleSnippetMaxLines = 2))

        for (badHeight in listOf(0f, -10f, Float.NaN, Float.POSITIVE_INFINITY)) {
            assertEquals(
                ReaderViewModel.ARTICLES_PER_PAGE,
                computeArticleItemsPerPage(availableHeightDp = badHeight, fontScale = 1.4f),
            )
        }

        // Exact boundary parity: computeAdaptiveArticleRowsPerPage must never drop below
        // computeArticleItemsPerPage across [minFourRowHeightDp - 0.01f, minFourRowHeightDp)
        for (scale in listOf(1.0f, 1.25f, 1.30f, 1.35f, 1.40f, 1.50f)) {
            val minFourRowHeightDp = computeArticleMinTwoLineNoSnippetSlotDp(scale) * 4f + 3f
            for (offset in listOf(-0.02f, -0.01f, -0.005f, 0f, 0.005f)) {
                val h = minFourRowHeightDp + offset
                val items = computeArticleItemsPerPage(availableHeightDp = h, fontScale = scale)
                assertEquals(
                    "Parity mismatch at scale=$scale height=$h (minFour=$minFourRowHeightDp)",
                    items,
                    computeAdaptiveArticleRowsPerPage(
                        availableHeightDp = h,
                        fontScale = scale,
                        requestedRowsPerPage = items,
                    ),
                )
            }
        }
    }

    @Test
    fun `ParsedDocument findBlockAndLocalOffset maps global offsets across blocks, page breaks, and bounds`() {
        val emptyDoc = ParsedDocument.create(docId = "empty", title = "Empty", author = null, blocks = emptyList())
        assertEquals(AnchorPosition(0, 0), emptyDoc.findBlockAndLocalOffset(0))
        assertEquals(AnchorPosition(0, 0), emptyDoc.findBlockAndLocalOffset(50))

        val doc = ParsedDocument.create(
            docId = "blocks",
            title = "Title",
            author = null,
            blocks = listOf(
                DocBlock.Heading(level = 1, text = RichText.plain("Title")), // 0..4 (len 5)
                DocBlock.PageBreak, // start=5, len=0
                DocBlock.Paragraph(RichText.plain("First paragraph.")), // 5..20 (len 16)
                DocBlock.Paragraph(RichText.plain("Second paragraph.")), // 21..37 (len 17)
                DocBlock.PageBreak, // trailing zero-len at 38
            ),
        )
        assertEquals(AnchorPosition(0, 0), doc.findBlockAndLocalOffset(-5))
        assertEquals(AnchorPosition(0, 3), doc.findBlockAndLocalOffset(3))
        // Offset at PageBreak advances onto the following non-empty block (block 2, local 0)
        assertEquals(AnchorPosition(2, 0), doc.findBlockAndLocalOffset(5))
        assertEquals(AnchorPosition(2, 6), doc.findBlockAndLocalOffset(11))
        assertEquals(AnchorPosition(3, 0), doc.findBlockAndLocalOffset(21))
        // Trailing PageBreak falls back cleanly to the last non-empty block at its end
        assertEquals(AnchorPosition(3, 17), doc.findBlockAndLocalOffset(doc.totalChars))
        assertEquals(AnchorPosition(3, 17), doc.findBlockAndLocalOffset(doc.totalChars + 100))
    }

    @Test
    fun `continuous scroll anchor preserves mid-page offset, dense page-1-to-page-0 reflow, images, seams, and round-trips`() {
        val blocks = buildList {
            add(DocBlock.Heading(level = 1, text = RichText.plain("Sampling Long Scroll Anchor Article")))
            add(DocBlock.ArticleMeta(RichText.plain("Author · 6 min read")))
            add(DocBlock.ArticleHeaderRule)
            add(DocBlock.ImageBlock(src = "hero.png", localPath = null, alt = "Hero", intrinsicWidth = 480, intrinsicHeight = 180))
            for (i in 1..16) {
                add(
                    DocBlock.Paragraph(
                        RichText.plain(
                            "Paragraph $i contains distinct marker_$i prose so reflow keeps the exact line across loose and dense layouts.",
                        ),
                    ),
                )
            }
        }
        val parsed = ParsedDocument.create(docId = "scroll-anchor", title = "Title", author = "Author", blocks = blocks)
        val looseEngine = PageLayoutEngine(DeterministicTestMeasurer(averageCharWidthFactor = 0.56f))
        val denseEngine = PageLayoutEngine(DeterministicTestMeasurer(averageCharWidthFactor = 0.48f))
        val midEngine = PageLayoutEngine(DeterministicTestMeasurer(averageCharWidthFactor = 0.52f))

        fun buildMetrics(paginated: PaginatedDocument, fmt: ReaderFormatting): List<ContinuousScrollPageMetrics> {
            val bodyPx = fmt.fontSizeSp * 1.5f
            val paraGap = kotlin.math.round(bodyPx * PARAGRAPH_GAP_EM).toInt().coerceAtLeast(8)
            val userVPx = kotlin.math.round(fmt.verticalMarginDp * 1.5f).toInt().coerceAtLeast(0)
            val firstY = paginated.pages.firstOrNull()?.items?.minOfOrNull { it.yPx }
            val trim = computeContinuousScrollPage0CutoutTrimPx(paginated.layoutMetrics.outerVerticalMarginPx, userVPx, firstY)
            return computeContinuousScrollPageMetrics(paginated.pages, paginated.layoutMetrics.outerVerticalMarginPx, paraGap, trim)
        }

        val jostFmt = ReaderFormatting(fontId = "jost", fontSizeSp = 18, lineHeightMultiplier = 1.5f, verticalMarginDp = 16)
        val latoFmt = ReaderFormatting(fontId = "lato", fontSizeSp = 18, lineHeightMultiplier = 1.1f, verticalMarginDp = 16)
        val interFmt = ReaderFormatting(fontId = "inter", fontSizeSp = 18, lineHeightMultiplier = 1.3f, verticalMarginDp = 16)

        val jostPaginated = looseEngine.paginate(parsed, 540, 820, jostFmt, density = 1.5f, scaledDensity = 1.5f)
        val latoPaginated = denseEngine.paginate(parsed, 540, 820, latoFmt, density = 1.5f, scaledDensity = 1.5f)
        val interPaginated = midEngine.paginate(parsed, 540, 820, interFmt, density = 1.5f, scaledDensity = 1.5f)
        assertTrue("Dense Lato should pack more chars onto page 0 than loose Jost", latoPaginated.pages[0].endCharOffset > jostPaginated.pages[0].endCharOffset)
        assertTrue(jostPaginated.pageCount >= 3 && latoPaginated.pageCount >= 2)

        val jostMetrics = buildMetrics(jostPaginated, jostFmt)
        val latoMetrics = buildMetrics(latoPaginated, latoFmt)
        val interMetrics = buildMetrics(interPaginated, interFmt)

        // 1. (0, 0) and past-last-page edge handling
        assertEquals(ContinuousScrollAnchor(0, 0), captureContinuousScrollAnchor(parsed, jostPaginated, jostMetrics, 0, 0))
        assertEquals(ContinuousScrollTarget(0, 0), resolveContinuousScrollTarget(parsed, latoPaginated, latoMetrics, ContinuousScrollAnchor(0, 0)))
        val pastEndAnchor = captureContinuousScrollAnchor(parsed, jostPaginated, jostMetrics, jostPaginated.pageCount + 1, 20)
        assertEquals(parsed.totalChars, pastEndAnchor.globalCharOffset)

        // 2. Mid-Page-0 scroll survives repagination at non-zero pixel offset (no snap to (0, 0))
        val p0MidOffset = (jostMetrics[0].totalItemHeightPx / 2).coerceAtLeast(40)
        val midPage0Anchor = captureContinuousScrollAnchor(parsed, jostPaginated, jostMetrics, 0, p0MidOffset)
        assertTrue(midPage0Anchor.globalCharOffset > 0)
        val midPage0Lato = resolveContinuousScrollTarget(parsed, latoPaginated, latoMetrics, midPage0Anchor)
        assertEquals(0, midPage0Lato.pageIndex)
        assertTrue("Expected non-zero scrollOffsetPx on mid-Page-0 reflow, got $midPage0Lato", midPage0Lato.scrollOffsetPx > 0)

        // 3. Jost Page 1 top line pulled into Lato Page 0 resolves to (pageIndex=0, scrollOffsetPx > 0), NOT (0, 0)
        val jostPage1Start = jostPaginated.pages[1].startCharOffset
        assertTrue(
            "Precondition: Jost page 1 start ($jostPage1Start) fits on Lato page 0 (end=${latoPaginated.pages[0].endCharOffset})",
            jostPage1Start < latoPaginated.pages[0].endCharOffset,
        )
        val page1Anchor = captureContinuousScrollAnchor(parsed, jostPaginated, jostMetrics, 1, 8)
        val page1ToLatoTarget = resolveContinuousScrollTarget(parsed, latoPaginated, latoMetrics, page1Anchor)
        assertEquals(0, page1ToLatoTarget.pageIndex)
        assertTrue(
            "Expected Page 1 -> Page 0 switch to restore inside Page 0 (> 0px) rather than jumping to top",
            page1ToLatoTarget.scrollOffsetPx > 0,
        )

        // 4. Round-trip Jost -> Lato -> Inter -> Jost keeping the pinned anchor restores exact original Jost scroll spot
        val roundTripInter = resolveContinuousScrollTarget(parsed, interPaginated, interMetrics, page1Anchor)
        assertTrue(roundTripInter.pageIndex >= 0 && roundTripInter.scrollOffsetPx >= 0)
        val roundTripJost = resolveContinuousScrollTarget(parsed, jostPaginated, jostMetrics, page1Anchor)
        assertEquals(1, roundTripJost.pageIndex)
        assertEquals(8, roundTripJost.scrollOffsetPx)

        // 5. Image slice anchoring preserves offset on image
        val imgPageIdx = jostPaginated.pages.indexOfFirst { p -> p.items.any { it is PageSlice.ImageSlice } }
        assertTrue(imgPageIdx >= 0)
        val imgSlice = jostPaginated.pages[imgPageIdx].items.first { it is PageSlice.ImageSlice }
        val imgTopOffset = jostMetrics[imgPageIdx].topGapPx + (imgSlice.yPx - jostMetrics[imgPageIdx].trimTopPx) + 24
        val imgAnchor = captureContinuousScrollAnchor(parsed, jostPaginated, jostMetrics, imgPageIdx, imgTopOffset)
        assertEquals(parsed.globalCharOffset(imgSlice.blockIndex, 0), imgAnchor.globalCharOffset)
        val imgResolved = resolveContinuousScrollTarget(parsed, latoPaginated, latoMetrics, imgAnchor)
        val resolvedSlice = latoPaginated.pages[imgResolved.pageIndex].items.first { it.blockIndex == imgSlice.blockIndex }
        val expectedImgY = latoMetrics[imgResolved.pageIndex].topGapPx + (resolvedSlice.yPx - latoMetrics[imgResolved.pageIndex].trimTopPx) + 24
        assertEquals(expectedImgY, imgResolved.scrollOffsetPx)

        // 6. Cross-seam negative lineTopDeltaPx wraps cleanly into previous page without losing pixels
        val boundaryAnchor = captureContinuousScrollAnchor(parsed, jostPaginated, jostMetrics, 1, 0)
        val firstLineOnP1 = jostPaginated.pages[1].items.first() as PageSlice.TextSlice
        assertEquals(
            parsed.globalCharOffset(firstLineOnP1.blockIndex, firstLineOnP1.measuredParagraph.getLineCharStart(firstLineOnP1.firstLine)),
            boundaryAnchor.globalCharOffset,
        )
        val crossSeamTarget = resolveContinuousScrollTarget(
            parsed,
            latoPaginated,
            latoMetrics,
            ContinuousScrollAnchor(globalCharOffset = boundaryAnchor.globalCharOffset, lineTopDeltaPx = 10_000),
        )
        assertEquals(0, crossSeamTarget.pageIndex)
    }

    @Test
    fun `resolveContinuousScrollTarget preserves leading block offset when globalCharOffset is zero and lineTopDeltaPx is negative`() {
        val leadingImageParsed = ParsedDocument.create(
            docId = "leading-image",
            title = "Leading Image",
            author = null,
            blocks = listOf(
                DocBlock.ImageBlock(
                    src = "hero.png",
                    localPath = null,
                    alt = "Hero",
                    intrinsicWidth = 480,
                    intrinsicHeight = 320,
                ),
                DocBlock.Paragraph(RichText.plain("Following body paragraph text for pagination.")),
            ),
        )
        val engine = PageLayoutEngine(DeterministicTestMeasurer(averageCharWidthFactor = 0.50f))
        val fmt = ReaderFormatting(fontId = "jost", fontSizeSp = 18, lineHeightMultiplier = 1.4f, verticalMarginDp = 16)
        val paginated = engine.paginate(leadingImageParsed, 540, 820, fmt, density = 1.5f, scaledDensity = 1.5f)
        val firstY = paginated.pages.firstOrNull()?.items?.minOfOrNull { it.yPx }
        val trim = computeContinuousScrollPage0CutoutTrimPx(paginated.layoutMetrics.outerVerticalMarginPx, 24, firstY)
        val metrics = computeContinuousScrollPageMetrics(
            pages = paginated.pages,
            outerVerticalMarginPx = paginated.layoutMetrics.outerVerticalMarginPx,
            paragraphGapPx = 23,
            effectiveScrollTopCutoutPx = trim,
        )

        val imgSlice = paginated.pages[0].items.first { it is PageSlice.ImageSlice }
        val scrollDownIntoHeroPx = (metrics[0].topGapPx + (imgSlice.yPx - metrics[0].trimTopPx) + 72)
            .coerceAtLeast(1)
        val captured = captureContinuousScrollAnchor(
            parsed = leadingImageParsed,
            paginated = paginated,
            pageMetrics = metrics,
            firstVisibleItemIndex = 0,
            firstVisibleItemScrollOffsetPx = scrollDownIntoHeroPx,
        )
        assertEquals(0, captured.globalCharOffset)
        assertTrue("Expected negative lineTopDeltaPx inside scrolled leading image, got $captured", captured.lineTopDeltaPx < 0)

        val restored = resolveContinuousScrollTarget(leadingImageParsed, paginated, metrics, captured)
        assertEquals(ContinuousScrollTarget(pageIndex = 0, scrollOffsetPx = scrollDownIntoHeroPx), restored)
        assertEquals(
            ContinuousScrollTarget(pageIndex = 0, scrollOffsetPx = 0),
            resolveContinuousScrollTarget(leadingImageParsed, paginated, metrics, ContinuousScrollAnchor(0, 0)),
        )
    }

    @Test
    fun `resolveContinuousScrollTarget wraps past empty PageBreak page and anchors multi-page table slices by row`() {
        // 1. Empty PageBreak page (totalItemHeightPx == 0) must be skipped when forward seam wraps
        val p0Text = "Page zero paragraph text for seam wrapping test across multiple lines on narrow Kompakt width."
        val p2Text = "Page two paragraph text after an empty page break so forward seam jump lands cleanly."
        val pageBreakDoc = ParsedDocument.create(
            docId = "pagebreak-wrap",
            title = "Wrap",
            author = null,
            blocks = listOf(
                DocBlock.Paragraph(RichText.plain(p0Text)),
                DocBlock.Paragraph(RichText.plain(p2Text)),
            ),
        )
        val measurer = DeterministicTestMeasurer(averageCharWidthFactor = 0.50f)
        val measureStyle = com.epod.reader.engine.BlockTextStyle(
            fontFamily = com.epod.reader.engine.ReaderFontFamily.SANS,
            textSizePx = 24f,
            lineHeightMultiplier = 1.25f,
        )
        val fakeParagraph = measurer.measure(
            com.epod.reader.engine.MeasureRequest(RichText.plain(p0Text), measureStyle, maxWidthPx = 400),
        )
        val fakeParagraph2 = measurer.measure(
            com.epod.reader.engine.MeasureRequest(RichText.plain(p2Text), measureStyle, maxWidthPx = 400),
        )
        val p0Slice = PageSlice.TextSlice(
            blockIndex = 0,
            xPx = 10,
            yPx = 20,
            widthPx = 400,
            heightPx = fakeParagraph.totalHeightPx,
            measuredParagraph = fakeParagraph,
            firstLine = 0,
            lastLine = fakeParagraph.lineCount - 1,
            plainTextSlice = p0Text,
        )
        val p2Slice = PageSlice.TextSlice(
            blockIndex = 1,
            xPx = 10,
            yPx = 20,
            widthPx = 400,
            heightPx = fakeParagraph2.totalHeightPx,
            measuredParagraph = fakeParagraph2,
            firstLine = 0,
            lastLine = fakeParagraph2.lineCount - 1,
            plainTextSlice = p2Text,
        )
        val p0End = pageBreakDoc.globalCharOffset(1, 0)
        val gapPaginated = PaginatedDocument(
            docId = pageBreakDoc.docId,
            pages = listOf(
                RenderedPage(
                    pageIndex = 0,
                    items = listOf(p0Slice),
                    startCharOffset = 0,
                    endCharOffset = p0End,
                    contentBottomPx = 20 + fakeParagraph.totalHeightPx + 20,
                    activeChapterTitle = null,
                    isFinalPage = false,
                ),
                RenderedPage(
                    pageIndex = 1,
                    items = emptyList(),
                    startCharOffset = p0End,
                    endCharOffset = p0End,
                    contentBottomPx = 0,
                    activeChapterTitle = null,
                    isFinalPage = false,
                ),
                RenderedPage(
                    pageIndex = 2,
                    items = listOf(p2Slice),
                    startCharOffset = p0End,
                    endCharOffset = pageBreakDoc.totalChars,
                    contentBottomPx = 20 + fakeParagraph2.totalHeightPx + 20,
                    activeChapterTitle = null,
                    isFinalPage = true,
                ),
            ),
            totalChars = pageBreakDoc.totalChars,
        )
        val gapMetrics = computeContinuousScrollPageMetrics(
            pages = gapPaginated.pages,
            outerVerticalMarginPx = 20,
            paragraphGapPx = 16,
        )
        assertEquals(0, gapMetrics[1].totalItemHeightPx)
        val wrapped = resolveContinuousScrollTarget(
            parsed = pageBreakDoc,
            paginated = gapPaginated,
            pageMetrics = gapMetrics,
            anchor = ContinuousScrollAnchor(globalCharOffset = 12, lineTopDeltaPx = -300),
        )
        assertEquals(2, wrapped.pageIndex)
        assertTrue("Expected positive offset on page 2 after skipping empty page 1, got $wrapped", wrapped.scrollOffsetPx > 0)

        // 2. Multi-page TableSlice preserves row position on continuation slice instead of snapping to slice 0
        val tableRows = (0 until 18).map { r ->
            com.epod.reader.engine.TableRow(
                cells = listOf(
                    com.epod.reader.engine.TableCell(RichText.plain("Key_$r")),
                    com.epod.reader.engine.TableCell(RichText.plain("Value for row $r with enough words to fill cell")),
                ),
                isHeaderRow = (r == 0),
            )
        }
        val tableDoc = ParsedDocument.create(
            docId = "multipage-table",
            title = "Table Article",
            author = null,
            blocks = listOf(
                DocBlock.Paragraph(RichText.plain("Lead intro paragraph before a long multi-page data table.")),
                DocBlock.TableBlock(
                    caption = null,
                    rows = tableRows,
                    columnCount = 2,
                    columnAlignments = listOf(
                        com.epod.reader.engine.TableColumnAlign.START,
                        com.epod.reader.engine.TableColumnAlign.START,
                    ),
                    hasExplicitHeader = true,
                ),
                DocBlock.Paragraph(RichText.plain("Closing paragraph below table.")),
            ),
        )
        val tableEngine = PageLayoutEngine(DeterministicTestMeasurer(averageCharWidthFactor = 0.54f))
        val denseTableEngine = PageLayoutEngine(DeterministicTestMeasurer(averageCharWidthFactor = 0.46f))
        val looseTablePag = tableEngine.paginate(
            tableDoc,
            520,
            520,
            ReaderFormatting(fontId = "jost", fontSizeSp = 18, lineHeightMultiplier = 1.5f),
            density = 1.5f,
            scaledDensity = 1.5f,
            enableWideTableHorizontalScroll = true,
        )
        val denseTablePag = denseTableEngine.paginate(
            tableDoc,
            520,
            520,
            ReaderFormatting(fontId = "lato", fontSizeSp = 18, lineHeightMultiplier = 1.15f),
            density = 1.5f,
            scaledDensity = 1.5f,
            enableWideTableHorizontalScroll = true,
        )
        val tablePages = looseTablePag.pages.filter { p -> p.items.any { it is PageSlice.TableSlice } }
        assertTrue("Expected multi-page TableSlice in loose layout (found ${tablePages.size})", tablePages.size >= 2)
        val contPage = tablePages[1]
        val contSlice = contPage.items.first { it is PageSlice.TableSlice } as PageSlice.TableSlice
        val looseTableMetrics = computeContinuousScrollPageMetrics(looseTablePag.pages, looseTablePag.layoutMetrics.outerVerticalMarginPx, 22)
        val denseTableMetrics = computeContinuousScrollPageMetrics(denseTablePag.pages, denseTablePag.layoutMetrics.outerVerticalMarginPx, 18)

        val targetDataRow = contSlice.rows.first { !it.isRepeatedHeader }
        val scrollAtContRow = (looseTableMetrics[contPage.pageIndex].topGapPx + (contSlice.yPx + targetDataRow.yOffsetPx - looseTableMetrics[contPage.pageIndex].trimTopPx) + 6)
            .coerceAtLeast(1)
        val tableAnchor = captureContinuousScrollAnchor(
            parsed = tableDoc,
            paginated = looseTablePag,
            pageMetrics = looseTableMetrics,
            firstVisibleItemIndex = contPage.pageIndex,
            firstVisibleItemScrollOffsetPx = scrollAtContRow,
        )
        val expectedRowLocalStart = (tableDoc.blocks[1] as DocBlock.TableBlock).charOffsetForCell(targetDataRow.sourceRowIndex, 0, 0)
        assertTrue(tableAnchor.globalCharOffset >= tableDoc.globalCharOffset(1, expectedRowLocalStart))

        val restoredTable = resolveContinuousScrollTarget(tableDoc, denseTablePag, denseTableMetrics, tableAnchor)
        val expectedDensePageIdx = denseTablePag.pages.indexOfFirst { p ->
            p.items.any { it is PageSlice.TableSlice && it.rows.any { row -> !row.isRepeatedHeader && row.sourceRowIndex == targetDataRow.sourceRowIndex } }
        }
        assertEquals(expectedDensePageIdx, restoredTable.pageIndex)
        val expectedDenseSlice = denseTablePag.pages[expectedDensePageIdx].items.first { it is PageSlice.TableSlice } as PageSlice.TableSlice
        val expectedDenseRow = expectedDenseSlice.rows.first { !it.isRepeatedHeader && it.sourceRowIndex == targetDataRow.sourceRowIndex }
        val expectedDenseY = denseTableMetrics[expectedDensePageIdx].topGapPx + (expectedDenseSlice.yPx + expectedDenseRow.yOffsetPx - denseTableMetrics[expectedDensePageIdx].trimTopPx) + 6
        assertEquals(expectedDenseY, restoredTable.scrollOffsetPx)
    }
}
