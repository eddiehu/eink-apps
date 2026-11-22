package com.epod.reader.ui

import com.epod.reader.engine.EmbedKind
import com.epod.reader.engine.PageLayoutMetrics
import com.epod.reader.engine.PageSlice
import com.epod.reader.engine.RenderedPage
import com.epod.reader.ui.screens.ReaderTapAction
import com.epod.reader.ui.screens.computeAdaptiveFeedRowsPerPage
import com.epod.reader.ui.screens.computeAdaptiveSavedArticleRowsPerPage
import com.epod.reader.ui.screens.computeScrollableBookColumns
import com.epod.reader.ui.screens.resolveDualPaneTapTarget
import com.epod.reader.ui.screens.resolvePaginatedReaderTapDecision
import com.epod.reader.ui.screens.resolveStatusStripPageIndex
import org.junit.Assert.assertEquals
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

        // Overlay visible suppresses link hit -> routes to tap third (left third -> PREV_PAGE)
        val overlayDecision = resolvePaginatedReaderTapDecision(
            tapX = 100f,
            tapY = 150f,
            viewportWidthPx = 480,
            metrics = singleMetrics,
            leftPage = leftPage,
            rightPage = null,
            showOverlay = true,
            canOpenExternalUrls = true,
        )
        assertEquals(ReaderTapAction.PREV_PAGE, overlayDecision.action)
        assertNull(overlayDecision.hitUrl)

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
    }

    @Test
    fun `adaptive home rowsPerPage shrinks on compact landscape short heights`() {
        assertEquals(6, computeAdaptiveSavedArticleRowsPerPage(availableHeightDp = 420f, fontScale = 1f))
        assertTrue(computeAdaptiveSavedArticleRowsPerPage(availableHeightDp = 180f, fontScale = 1f) < 6)
        assertEquals(2, computeAdaptiveSavedArticleRowsPerPage(availableHeightDp = 60f, fontScale = 1f))

        assertEquals(4, computeAdaptiveFeedRowsPerPage(availableHeightDp = 420f, fontScale = 1f, requestedRowsPerPage = 4))
        assertTrue(computeAdaptiveFeedRowsPerPage(availableHeightDp = 180f, fontScale = 1f, requestedRowsPerPage = 4) < 4)
        assertEquals(2, computeAdaptiveFeedRowsPerPage(availableHeightDp = 80f, fontScale = 1f, requestedRowsPerPage = 4))
    }
}
