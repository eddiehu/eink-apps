package com.epod.reader.ui

import com.epod.reader.engine.PageLayoutMetrics
import com.epod.reader.ui.screens.computeScrollableBookColumns
import com.epod.reader.ui.screens.resolveDualPaneTapTarget
import com.epod.reader.ui.screens.resolveStatusStripPageIndex
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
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
}
