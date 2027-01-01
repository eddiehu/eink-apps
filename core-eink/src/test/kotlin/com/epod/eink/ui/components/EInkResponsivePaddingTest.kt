package com.epod.eink.ui.components

import androidx.compose.ui.unit.dp
import com.epod.eink.system.CutoutEdgeInsetsPx
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class EInkResponsivePaddingTest {

    @Test
    fun `computeNonImmersiveCutoutInsetsPx mirrors max horizontal edge and buffers only non-zero sides`() {
        assertEquals(
            NonImmersiveCutoutInsetsPx(horizontalPx = 0, topPx = 0, bottomPx = 0),
            computeNonImmersiveCutoutInsetsPx(CutoutEdgeInsetsPx.ZERO, bufferPx = 9),
        )
        assertEquals(
            NonImmersiveCutoutInsetsPx(horizontalPx = 39, topPx = 54, bottomPx = 0),
            computeNonImmersiveCutoutInsetsPx(
                CutoutEdgeInsetsPx(left = 30, top = 45, right = 12, bottom = 0),
                bufferPx = 9,
            ),
        )
        assertEquals(
            NonImmersiveCutoutInsetsPx(horizontalPx = 24, topPx = 0, bottomPx = 18),
            computeNonImmersiveCutoutInsetsPx(
                CutoutEdgeInsetsPx(left = 0, top = 0, right = 24, bottom = 18),
                bufferPx = -4,
            ),
        )
    }

    @Test
    fun `shared responsive horizontal padding handles Kompakt, phones with cutouts, preview override, and tablets`() {
        // Kompakt (320x533)
        assertEquals(0f, computeExpandedOuterHorizontalPaddingDp(320f, 0f, false), 0.01f)
        assertEquals(10f, computeResponsiveTopBarHorizontalPaddingDp(320f, 320f, 0f, false), 0.01f)
        assertEquals(12f, computeResponsiveRowHorizontalPaddingDp(320f, 0f, false), 0.01f)

        // Phone with horizontal cutout (412dp) already absorbed by shell
        assertEquals(0f, computeExpandedOuterHorizontalPaddingDp(412f, 24f, false), 0.01f)
        assertEquals(12f, computeResponsiveTopBarHorizontalPaddingDp(364f, 412f, 24f, false), 0.01f)
        assertEquals(12f, computeResponsiveRowHorizontalPaddingDp(412f, 24f, false), 0.01f)

        // Kompakt preview suppresses expanded gutter even on unfolded/tablet host
        assertEquals(0f, computeExpandedOuterHorizontalPaddingDp(704f, 0f, true), 0.01f)
        assertEquals(10f, computeResponsiveTopBarHorizontalPaddingDp(704f, 704f, 0f, true), 0.01f)
        assertEquals(12f, computeResponsiveRowHorizontalPaddingDp(704f, 0f, true), 0.01f)

        // Expanded tablet/foldable (>= 600dp smallest width)
        assertEquals(36f, computeExpandedOuterHorizontalPaddingDp(704f, 0f, false), 0.01f)
        assertEquals(48f, computeResponsiveTopBarHorizontalPaddingDp(704f, 704f, 0f, false), 0.01f)
        assertEquals(48f, computeResponsiveRowHorizontalPaddingDp(704f, 0f, false), 0.01f)

        // Expanded screen with partial or full cutout absorption
        assertEquals(16f, computeExpandedOuterHorizontalPaddingDp(656f, 20f, false), 0.01f)
        assertEquals(28f, computeResponsiveTopBarHorizontalPaddingDp(616f, 656f, 20f, false), 0.01f)
        assertEquals(28f, computeResponsiveRowHorizontalPaddingDp(656f, 20f, false), 0.01f)
        assertEquals(0f, computeExpandedOuterHorizontalPaddingDp(656f, 48f, false), 0.01f)
        assertEquals(12f, computeResponsiveRowHorizontalPaddingDp(656f, 48f, false), 0.01f)

        // Non-finite inputs fall back safely
        assertEquals(0f, computeExpandedOuterHorizontalPaddingDp(Float.NaN, 0f, false), 0.01f)
        assertEquals(10f, computeResponsiveTopBarHorizontalPaddingDp(Float.NaN, 320f, Float.NaN, false), 0.01f)
        assertEquals(12f, computeResponsiveRowHorizontalPaddingDp(Float.NaN, Float.NaN, false, Float.NaN), 0.01f)
    }

    @Test
    fun `custom base row paddings for Settings, Description (14dp) and Chapters (16dp) adapt consistently`() {
        // Kompakt (320dp) and preview preserve exact base padding
        assertEquals(14f, computeResponsiveRowHorizontalPaddingDp(320f, 0f, false, baseRowPaddingDp = 14f), 0.01f)
        assertEquals(16f, computeResponsiveRowHorizontalPaddingDp(320f, 0f, false, baseRowPaddingDp = 16f), 0.01f)
        assertEquals(14f, computeResponsiveRowHorizontalPaddingDp(704f, 0f, true, baseRowPaddingDp = 14f), 0.01f)
        assertEquals(16f, computeResponsiveRowHorizontalPaddingDp(704f, 0f, true, baseRowPaddingDp = 16f), 0.01f)

        // Expanded tablet (704dp) adds 36dp outer gutter minus any cutout already absorbed
        assertEquals(50f, computeResponsiveRowHorizontalPaddingDp(704f, 0f, false, baseRowPaddingDp = 14f), 0.01f)
        assertEquals(52f, computeResponsiveRowHorizontalPaddingDp(704f, 0f, false, baseRowPaddingDp = 16f), 0.01f)
        assertEquals(30f, computeResponsiveRowHorizontalPaddingDp(704f, 20f, false, baseRowPaddingDp = 14f), 0.01f)
        assertEquals(32f, computeResponsiveRowHorizontalPaddingDp(704f, 20f, false, baseRowPaddingDp = 16f), 0.01f)
        assertEquals(14f, computeResponsiveRowHorizontalPaddingDp(704f, 48f, false, baseRowPaddingDp = 14f), 0.01f)
        assertEquals(16f, computeResponsiveRowHorizontalPaddingDp(704f, 48f, false, baseRowPaddingDp = 16f), 0.01f)
    }

    @Test
    fun `computeResponsiveScreenPadding bundles topBar, row, and expanded outer paddings`() {
        assertEquals(
            ResponsiveScreenPadding(
                topBarHorizontalDp = 10.dp,
                rowHorizontalDp = 14.dp,
                expandedOuterHorizontalDp = 0.dp,
            ),
            computeResponsiveScreenPadding(
                viewportWidthDp = 320f,
                smallestScreenWidthDp = 320f,
                appliedHorizontalCutoutDp = 0f,
                isKompaktPreview = false,
                baseRowPaddingDp = 14f,
            ),
        )
        assertEquals(
            ResponsiveScreenPadding(
                topBarHorizontalDp = 28.dp,
                rowHorizontalDp = 32.dp,
                expandedOuterHorizontalDp = 16.dp,
            ),
            computeResponsiveScreenPadding(
                viewportWidthDp = 616f,
                smallestScreenWidthDp = 656f,
                appliedHorizontalCutoutDp = 20f,
                isKompaktPreview = false,
                baseRowPaddingDp = 16f,
            ),
        )
    }

    @Test
    fun `computeResponsiveUiSpacing preserves compact spacing on small screens and expands on large displays`() {
        // Mudita Kompakt (320dp)
        val kompakt = computeResponsiveUiSpacing(smallestScreenWidthDp = 320f, viewportWidthDp = 320f)
        assertFalse(kompakt.isExpanded)
        assertEquals(10.dp, kompakt.barHorizontalPaddingDp)
        assertEquals(7.dp, kompakt.barVerticalPaddingDp)
        assertEquals(46.dp, kompakt.barMinHeightDp)
        assertEquals(8.dp, kompakt.buttonSpacingDp)
        assertEquals(12.dp, kompakt.sheetHorizontalPaddingDp)
        assertEquals(10.dp, kompakt.sheetVerticalPaddingDp)
        assertEquals(10.dp, kompakt.sectionSpacingDp)
        assertEquals(14.dp, kompakt.columnGapDp)

        // Phone landscape (892x412 -> smallest width < 600dp) stays compact
        assertFalse(isExpandedEInkViewport(smallestScreenWidthDp = 412f, viewportWidthDp = 892f))
        assertEquals(kompakt, computeResponsiveUiSpacing(smallestScreenWidthDp = 412f, viewportWidthDp = 892f))

        // Kompakt Preview on Boox Page / foldable host stays compact
        assertFalse(isExpandedEInkViewport(smallestScreenWidthDp = 632f, viewportWidthDp = 632f, isKompaktPreview = true))
        assertEquals(kompakt, computeResponsiveUiSpacing(smallestScreenWidthDp = 632f, viewportWidthDp = 632f, isKompaktPreview = true))

        // Constrained split-screen pane on tablet stays compact
        assertFalse(isExpandedEInkViewport(smallestScreenWidthDp = 632f, viewportWidthDp = 420f))

        // Boox Page (632dp / 674dp) & foldable/tablet (>= 600dp) get spacious padding and button gaps
        val booxPage = computeResponsiveUiSpacing(smallestScreenWidthDp = 632f, viewportWidthDp = 632f)
        assertTrue(booxPage.isExpanded)
        assertEquals(28.dp, booxPage.barHorizontalPaddingDp)
        assertEquals(10.dp, booxPage.barVerticalPaddingDp)
        assertEquals(52.dp, booxPage.barMinHeightDp)
        assertEquals(12.dp, booxPage.buttonSpacingDp)
        assertEquals(28.dp, booxPage.sheetHorizontalPaddingDp)
        assertEquals(16.dp, booxPage.sheetVerticalPaddingDp)
        assertEquals(14.dp, booxPage.sectionSpacingDp)
        assertEquals(28.dp, booxPage.columnGapDp)

        // Non-finite inputs fall back safely to compact
        assertFalse(isExpandedEInkViewport(Float.NaN, 632f))
        assertFalse(isExpandedEInkViewport(632f, Float.POSITIVE_INFINITY))
        assertEquals(kompakt, computeResponsiveUiSpacing(Float.NaN, Float.NaN))
    }
}
