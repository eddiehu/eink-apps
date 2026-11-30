package com.epod.reader.ui.screens

import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.ui.graphics.RectangleShape
import androidx.compose.ui.layout.ContentScale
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
        assertEquals(RectangleShape, FAVICON_BADGE_SHAPE_EINK)
        assertEquals(RoundedCornerShape(4.dp), FAVICON_BADGE_SHAPE_TONAL)

        // 1. E-Ink Day & E-Ink Night (borderless RectangleShape + Fit, no white plate even on Night)
        for ((themeName, colors) in listOf("EInkDay" to DayEInkColors, "EInkNight" to NightEInkColors)) {
            for (needsLightPlate in listOf(false, true)) {
                val bitmapSpec = resolveFaviconBadgeVisualSpec(
                    hasBitmap = true,
                    needsLightPlateOnDark = needsLightPlate,
                    nonEInkMode = false,
                    colors = colors,
                )
                assertEquals(themeName, RectangleShape, bitmapSpec.shape)
                assertNull(themeName, bitmapSpec.plateColor)
                assertNull(themeName, bitmapSpec.borderColor)
                assertEquals(themeName, 0.dp, bitmapSpec.insetDp)
                assertEquals(themeName, ContentScale.Fit, bitmapSpec.contentScale)
            }

            val monogramSpec = resolveFaviconBadgeVisualSpec(
                hasBitmap = false,
                nonEInkMode = false,
                colors = colors,
            )
            assertEquals(themeName, RectangleShape, monogramSpec.shape)
            val expectedPlate = if (colors.isNightMode) colors.surface else colors.background
            assertEquals(themeName, expectedPlate, monogramSpec.plateColor)
            assertEquals(themeName, colors.border, monogramSpec.borderColor)
            assertEquals(themeName, 0.dp, monogramSpec.insetDp)
            assertEquals(themeName, colors.ink, monogramSpec.contentColor)
            assertEquals(themeName, ContentScale.Fit, monogramSpec.contentScale)
        }

        // 2. Non-E-Ink Light (WHITE, LIGHT_GRAY, SEPIA)
        for (lightTheme in LightColorTheme.entries) {
            val colors = lightTheme.colors
            for (needsLightPlate in listOf(false, true)) {
                val bitmapSpec = resolveFaviconBadgeVisualSpec(
                    hasBitmap = true,
                    needsLightPlateOnDark = needsLightPlate,
                    nonEInkMode = true,
                    colors = colors,
                )
                assertEquals(lightTheme.name, RectangleShape, bitmapSpec.shape)
                assertNull(lightTheme.name, bitmapSpec.plateColor)
                assertNull(lightTheme.name, bitmapSpec.borderColor)
                assertEquals(lightTheme.name, 0.dp, bitmapSpec.insetDp)
                assertEquals(lightTheme.name, ContentScale.Fit, bitmapSpec.contentScale)
            }

            val monogramSpec = resolveFaviconBadgeVisualSpec(
                hasBitmap = false,
                nonEInkMode = true,
                colors = colors,
            )
            assertEquals(lightTheme.name, RoundedCornerShape(4.dp), monogramSpec.shape)
            assertEquals(lightTheme.name, colors.surfaceSubtle, monogramSpec.plateColor)
            assertEquals(lightTheme.name, colors.border, monogramSpec.borderColor)
            assertEquals(lightTheme.name, 0.dp, monogramSpec.insetDp)
            assertEquals(lightTheme.name, colors.ink, monogramSpec.contentColor)
            assertEquals(lightTheme.name, ContentScale.Fit, monogramSpec.contentScale)
        }

        // 3. Non-E-Ink Dark (BLACK, DARK_GRAY, NAVY)
        for (darkTheme in DarkColorTheme.entries) {
            val colors = darkTheme.colors
            val opaqueBitmapSpec = resolveFaviconBadgeVisualSpec(
                hasBitmap = true,
                needsLightPlateOnDark = false,
                nonEInkMode = true,
                colors = colors,
            )
            assertEquals(darkTheme.name, RectangleShape, opaqueBitmapSpec.shape)
            assertNull(darkTheme.name, opaqueBitmapSpec.plateColor)
            assertNull(darkTheme.name, opaqueBitmapSpec.borderColor)
            assertEquals(darkTheme.name, 0.dp, opaqueBitmapSpec.insetDp)
            assertEquals(darkTheme.name, ContentScale.Fit, opaqueBitmapSpec.contentScale)

            val darkInkBitmapSpec = resolveFaviconBadgeVisualSpec(
                hasBitmap = true,
                needsLightPlateOnDark = true,
                nonEInkMode = true,
                colors = colors,
            )
            assertEquals(darkTheme.name, RoundedCornerShape(4.dp), darkInkBitmapSpec.shape)
            assertEquals(darkTheme.name, DayEInkColors.background, darkInkBitmapSpec.plateColor)
            assertNull(darkTheme.name, darkInkBitmapSpec.borderColor)
            assertEquals(darkTheme.name, 2.dp, darkInkBitmapSpec.insetDp)
            assertEquals(darkTheme.name, ContentScale.Fit, darkInkBitmapSpec.contentScale)

            val monogramSpec = resolveFaviconBadgeVisualSpec(
                hasBitmap = false,
                nonEInkMode = true,
                colors = colors,
            )
            assertEquals(darkTheme.name, RoundedCornerShape(4.dp), monogramSpec.shape)
            assertEquals(darkTheme.name, colors.surfaceSubtle, monogramSpec.plateColor)
            assertEquals(darkTheme.name, colors.border, monogramSpec.borderColor)
            assertEquals(darkTheme.name, 0.dp, monogramSpec.insetDp)
            assertEquals(darkTheme.name, colors.ink, monogramSpec.contentColor)
            assertEquals(darkTheme.name, ContentScale.Fit, monogramSpec.contentScale)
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
