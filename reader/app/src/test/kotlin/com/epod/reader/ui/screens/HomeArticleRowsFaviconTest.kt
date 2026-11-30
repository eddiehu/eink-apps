package com.epod.reader.ui.screens

import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import com.epod.eink.ui.theme.DarkColorTheme
import com.epod.eink.ui.theme.DayEInkColors
import com.epod.eink.ui.theme.LightColorTheme
import com.epod.eink.ui.theme.NightEInkColors
import com.epod.reader.testutil.KOMPAKT_TEST_VIEWPORTS
import com.epod.reader.ui.components.FAVICON_BADGE_SHAPE_EINK
import com.epod.reader.ui.components.FAVICON_BADGE_SHAPE_TONAL
import com.epod.reader.ui.components.FAVICON_BADGE_SIZE_DP
import com.epod.reader.ui.components.resolveFaviconBadgeVisualSpec
import com.epod.reader.ui.components.resolveMonogramTypographyMetrics
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class HomeArticleRowsFaviconTest {

    @Test
    fun resolveFaviconBadgeVisualSpec_coversAll8ThemesWithoutBitmapInversion() {
        // 1. E-Ink Day
        val eInkDayBitmap = resolveFaviconBadgeVisualSpec(
            hasBitmap = true,
            nonEInkMode = false,
            colors = DayEInkColors,
        )
        assertEquals(FAVICON_BADGE_SHAPE_EINK, eInkDayBitmap.shape)
        assertNull(eInkDayBitmap.plateColor)
        assertNull(eInkDayBitmap.borderColor)
        assertEquals(0.dp, eInkDayBitmap.insetDp)

        val eInkDayMonogram = resolveFaviconBadgeVisualSpec(
            hasBitmap = false,
            nonEInkMode = false,
            colors = DayEInkColors,
        )
        assertEquals(FAVICON_BADGE_SHAPE_EINK, eInkDayMonogram.shape)
        assertEquals(DayEInkColors.background, eInkDayMonogram.plateColor)
        assertEquals(DayEInkColors.border, eInkDayMonogram.borderColor)
        assertEquals(0.dp, eInkDayMonogram.insetDp)
        assertEquals(DayEInkColors.ink, eInkDayMonogram.contentColor)

        // 2. E-Ink Night (#FFFFFF plate + 1.dp inset + no redundant border on bitmap)
        val eInkNightBitmap = resolveFaviconBadgeVisualSpec(
            hasBitmap = true,
            nonEInkMode = false,
            colors = NightEInkColors,
        )
        assertEquals(FAVICON_BADGE_SHAPE_EINK, eInkNightBitmap.shape)
        assertEquals(DayEInkColors.background, eInkNightBitmap.plateColor)
        assertNull(eInkNightBitmap.borderColor)
        assertEquals(1.dp, eInkNightBitmap.insetDp)

        val eInkNightMonogram = resolveFaviconBadgeVisualSpec(
            hasBitmap = false,
            nonEInkMode = false,
            colors = NightEInkColors,
        )
        assertEquals(FAVICON_BADGE_SHAPE_EINK, eInkNightMonogram.shape)
        assertEquals(NightEInkColors.surface, eInkNightMonogram.plateColor)
        assertEquals(NightEInkColors.border, eInkNightMonogram.borderColor)
        assertEquals(0.dp, eInkNightMonogram.insetDp)
        assertEquals(NightEInkColors.ink, eInkNightMonogram.contentColor)

        // 3. Non-E-Ink Light (WHITE, LIGHT_GRAY, SEPIA)
        for (lightTheme in LightColorTheme.entries) {
            val colors = lightTheme.colors
            val bitmapSpec = resolveFaviconBadgeVisualSpec(
                hasBitmap = true,
                nonEInkMode = true,
                colors = colors,
            )
            assertEquals(lightTheme.name, FAVICON_BADGE_SHAPE_TONAL, bitmapSpec.shape)
            assertNull(lightTheme.name, bitmapSpec.plateColor)
            assertNull(lightTheme.name, bitmapSpec.borderColor)
            assertEquals(lightTheme.name, 0.dp, bitmapSpec.insetDp)

            val monogramSpec = resolveFaviconBadgeVisualSpec(
                hasBitmap = false,
                nonEInkMode = true,
                colors = colors,
            )
            assertEquals(lightTheme.name, FAVICON_BADGE_SHAPE_TONAL, monogramSpec.shape)
            assertEquals(lightTheme.name, colors.surfaceSubtle, monogramSpec.plateColor)
            assertEquals(lightTheme.name, colors.border, monogramSpec.borderColor)
            assertEquals(lightTheme.name, 0.dp, monogramSpec.insetDp)
            assertEquals(lightTheme.name, colors.ink, monogramSpec.contentColor)
        }

        // 4. Non-E-Ink Dark (BLACK, DARK_GRAY, NAVY)
        for (darkTheme in DarkColorTheme.entries) {
            val colors = darkTheme.colors
            val bitmapSpec = resolveFaviconBadgeVisualSpec(
                hasBitmap = true,
                nonEInkMode = true,
                colors = colors,
            )
            assertEquals(darkTheme.name, FAVICON_BADGE_SHAPE_TONAL, bitmapSpec.shape)
            assertEquals(darkTheme.name, DayEInkColors.background, bitmapSpec.plateColor)
            assertEquals(darkTheme.name, colors.border, bitmapSpec.borderColor)
            assertEquals(darkTheme.name, 1.dp, bitmapSpec.insetDp)

            val monogramSpec = resolveFaviconBadgeVisualSpec(
                hasBitmap = false,
                nonEInkMode = true,
                colors = colors,
            )
            assertEquals(darkTheme.name, FAVICON_BADGE_SHAPE_TONAL, monogramSpec.shape)
            assertEquals(darkTheme.name, colors.surfaceSubtle, monogramSpec.plateColor)
            assertEquals(darkTheme.name, colors.border, monogramSpec.borderColor)
            assertEquals(darkTheme.name, 0.dp, monogramSpec.insetDp)
            assertEquals(darkTheme.name, colors.ink, monogramSpec.contentColor)
        }
    }

    @Test
    fun resolveMonogramTypographyMetrics_remainsDpLockedAcrossFontScales() {
        assertEquals(18.dp, FAVICON_BADGE_SIZE_DP)
        for (scale in listOf(1.0f, 1.35f, 2.0f)) {
            for (densityFactor in listOf(1.0f, 1.5f, 2.0f)) {
                val density = Density(density = densityFactor, fontScale = scale)
                val (fontSize, lineHeight) = resolveMonogramTypographyMetrics(density)
                val renderedFontPx = fontSize.value * density.fontScale * density.density
                val renderedLinePx = lineHeight.value * density.fontScale * density.density
                assertEquals(12f * density.density, renderedFontPx, 0.001f)
                assertEquals(13f * density.density, renderedLinePx, 0.001f)
            }
        }
    }

    @Test
    fun homeLayoutMetrics_articleRowInvariantsRemainUnchangedOnKompakt() {
        assertEquals(18f, computeArticleMetaRowHeightDp(1.0f), 0.001f)
        assertEquals(17f * 1.35f, computeArticleMetaRowHeightDp(1.35f), 0.001f)
        assertEquals(4, computeArticleItemsPerPage(availableHeightDp = 437.33f, fontScale = 1.0f))
        assertEquals(4, computeAdaptiveArticleRowsPerPage(availableHeightDp = 437.33f, fontScale = 1.0f))

        for (heightDp in KOMPAKT_TEST_VIEWPORTS) {
            val rows = computeAdaptiveArticleRowsPerPage(availableHeightDp = heightDp, fontScale = 1.0f)
            val spec = computeArticleRowLayout(availableHeightDp = heightDp, fontScale = 1.0f, rowsPerPage = rows)
            assertTrue("Expected positive slotHeightDp for $heightDp", spec.slotHeightDp > 0f)
            assertTrue(spec.titleMaxLines in 1..2)
            assertTrue(spec.snippetMaxLines in 1..2)
        }

        val largeFontSpec = computeArticleRowLayout(
            availableHeightDp = 437.33f,
            fontScale = 1.35f,
            rowsPerPage = computeAdaptiveArticleRowsPerPage(availableHeightDp = 437.33f, fontScale = 1.35f),
        )
        assertTrue(largeFontSpec.verticalPaddingDp >= 1f)
        assertTrue(largeFontSpec.rowGapDp >= 1f)
    }
}
