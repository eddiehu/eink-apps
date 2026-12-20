package com.epod.eink.ui.components

import androidx.compose.ui.graphics.Color
import com.epod.eink.system.LauncherIconStyle
import com.epod.eink.ui.theme.DarkColorTheme
import com.epod.eink.ui.theme.DayEInkColors
import com.epod.eink.ui.theme.EInkColors
import com.epod.eink.ui.theme.LightColorTheme
import com.epod.eink.ui.theme.NightEInkColors
import com.epod.eink.ui.theme.StrictEInkStyle
import com.epod.eink.ui.theme.TonalNonEInkStyle
import com.epod.eink.ui.theme.resolveEInkStyle
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class EInkDropdownTest {

    @Test
    fun `computePickerPageCount handles empty, boundary, multi-page, and invalid pageSize`() {
        assertEquals(1, computePickerPageCount(itemCount = 0))
        assertEquals(1, computePickerPageCount(itemCount = -4))
        assertEquals(1, computePickerPageCount(itemCount = 1))
        assertEquals(1, computePickerPageCount(itemCount = 5))
        assertEquals(2, computePickerPageCount(itemCount = 6))
        assertEquals(3, computePickerPageCount(itemCount = 12))
        assertEquals(1, computePickerPageCount(itemCount = 6, pageSize = DEFAULT_GRID_PICKER_PAGE_SIZE))
        assertEquals(5, computePickerPageCount(itemCount = 5, pageSize = 0))
        assertEquals(5, computePickerPageCount(itemCount = 5, pageSize = -2))
    }

    @Test
    fun `computeInitialPickerPage opens on selected page and clamps invalid indices`() {
        assertEquals(0, computeInitialPickerPage(selectedIndex = 0, itemCount = 12))
        assertEquals(0, computeInitialPickerPage(selectedIndex = 4, itemCount = 12))
        assertEquals(1, computeInitialPickerPage(selectedIndex = 5, itemCount = 12))
        assertEquals(1, computeInitialPickerPage(selectedIndex = 9, itemCount = 12))
        assertEquals(2, computeInitialPickerPage(selectedIndex = 10, itemCount = 12))
        assertEquals(2, computeInitialPickerPage(selectedIndex = 11, itemCount = 12))

        assertEquals(0, computeInitialPickerPage(selectedIndex = -1, itemCount = 12))
        assertEquals(2, computeInitialPickerPage(selectedIndex = 99, itemCount = 12))
        assertEquals(0, computeInitialPickerPage(selectedIndex = 3, itemCount = 0))
        assertEquals(2, computeInitialPickerPage(selectedIndex = 2, itemCount = 5, pageSize = 0))
    }

    @Test
    fun `shouldStackSettingRow handles narrow widths, large font scales, and non-finite inputs`() {
        assertFalse(shouldStackSettingRow(availableWidthDp = 320f, fontScale = 1.0f))
        assertFalse(shouldStackSettingRow(availableWidthDp = 320f, fontScale = 1.3f))
        assertTrue(shouldStackSettingRow(availableWidthDp = 320f, fontScale = 1.35f))
        assertTrue(shouldStackSettingRow(availableWidthDp = 320f, fontScale = 2.0f))
        assertTrue(shouldStackSettingRow(availableWidthDp = 275f, fontScale = 1.0f))
        assertFalse(shouldStackSettingRow(availableWidthDp = 276f, fontScale = 1.0f))
        assertFalse(shouldStackSettingRow(availableWidthDp = 600f, fontScale = 2.0f))
        assertFalse(shouldStackSettingRow(availableWidthDp = Float.NaN, fontScale = Float.NaN))
    }

    @Test
    fun `resolveLauncherIconSwatchColors maps all eight icon styles accurately`() {
        assertEquals(DayEInkColors, resolveLauncherIconSwatchColors(LauncherIconStyle.WHITE))
        assertEquals(LightColorTheme.LIGHT_GRAY.colors, resolveLauncherIconSwatchColors(LauncherIconStyle.LIGHT))
        assertEquals(NightEInkColors, resolveLauncherIconSwatchColors(LauncherIconStyle.BLACK))
        assertEquals(DarkColorTheme.DARK_GRAY.colors, resolveLauncherIconSwatchColors(LauncherIconStyle.DARK))
        assertEquals(DarkColorTheme.NAVY.colors, resolveLauncherIconSwatchColors(LauncherIconStyle.NAVY))
        assertEquals(
            EInkColors(background = Color(0xFFD83529), ink = Color(0xFFFFFFFF), isNightMode = true),
            resolveLauncherIconSwatchColors(LauncherIconStyle.RED),
        )
        assertEquals(
            EInkColors(background = Color(0xFF004225), ink = Color(0xFFEFECE4), isNightMode = true),
            resolveLauncherIconSwatchColors(LauncherIconStyle.GREEN),
        )
        assertEquals(
            EInkColors(background = Color(0xFF2864AD), ink = Color(0xFFFFFFFF), isNightMode = true),
            resolveLauncherIconSwatchColors(LauncherIconStyle.BLUE),
        )
    }

    @Test
    fun `computeEInkSwitchMetrics resolves standard, compact, disabled, and clamped sizes`() {
        val standardOff = computeEInkSwitchMetrics(checked = false, minHeightDp = 36f)
        val standardOn = computeEInkSwitchMetrics(checked = true, minHeightDp = 40f)
        assertEquals(52f, standardOff.trackWidthDp, 0.001f)
        assertEquals(28f, standardOff.trackHeightDp, 0.001f)
        assertEquals(2f, standardOff.borderWidthDp, 0.001f)
        assertEquals(8f, standardOff.thumbRadiusDp, 0.001f)
        assertEquals(14f, standardOff.thumbCenterXDp, 0.001f)
        assertEquals(standardOff.trackWidthDp, standardOn.trackWidthDp, 0.001f)
        assertEquals(standardOff.trackHeightDp, standardOn.trackHeightDp, 0.001f)
        assertEquals(38f, standardOn.thumbCenterXDp, 0.001f)
        assertEquals(4f, standardOff.thumbCenterXDp - standardOff.borderWidthDp - standardOff.thumbRadiusDp, 0.001f)

        val compactOff = computeEInkSwitchMetrics(checked = false, minHeightDp = 30f)
        val compactOn = computeEInkSwitchMetrics(checked = true, minHeightDp = 32f)
        assertEquals(44f, compactOff.trackWidthDp, 0.001f)
        assertEquals(24f, compactOff.trackHeightDp, 0.001f)
        assertEquals(6f, compactOff.thumbRadiusDp, 0.001f)
        assertEquals(12f, compactOff.thumbCenterXDp, 0.001f)
        assertEquals(32f, compactOn.thumbCenterXDp, 0.001f)
        assertEquals(4f, compactOff.thumbCenterXDp - compactOff.borderWidthDp - compactOff.thumbRadiusDp, 0.001f)

        val disabledOn = computeEInkSwitchMetrics(checked = true, enabled = false, minHeightDp = 36f)
        assertEquals(1f, disabledOn.borderWidthDp, 0.001f)
        assertEquals(standardOn.trackWidthDp, disabledOn.trackWidthDp, 0.001f)
        assertEquals(standardOn.trackHeightDp, disabledOn.trackHeightDp, 0.001f)
        assertEquals(standardOn.thumbCenterXDp, disabledOn.thumbCenterXDp, 0.001f)

        val clamped = computeEInkSwitchMetrics(
            checked = true,
            minHeightDp = Float.NaN,
            trackWidthDp = 10f,
            trackHeightDp = 4f,
        )
        val clampedOff = computeEInkSwitchMetrics(
            checked = false,
            minHeightDp = Float.NEGATIVE_INFINITY,
            trackWidthDp = 10f,
            trackHeightDp = 4f,
        )
        assertEquals(16f, clamped.trackHeightDp, 0.001f)
        assertEquals(24f, clamped.trackWidthDp, 0.001f)
        assertTrue(clamped.thumbRadiusDp >= 3f)
        assertTrue(clamped.thumbCenterXDp > clampedOff.thumbCenterXDp)

        val infiniteCustom = computeEInkSwitchMetrics(
            checked = false,
            minHeightDp = 36f,
            trackWidthDp = Float.POSITIVE_INFINITY,
            trackHeightDp = -5f,
        )
        assertEquals(52f, infiniteCustom.trackWidthDp, 0.001f)
        assertEquals(28f, infiniteCustom.trackHeightDp, 0.001f)
    }

    @Test
    fun `shouldStackSwitchSettingRow stacks only on ultra-narrow widths`() {
        assertFalse(shouldStackSwitchSettingRow(availableWidthDp = 320f))
        assertFalse(shouldStackSwitchSettingRow(availableWidthDp = 200f))
        assertTrue(shouldStackSwitchSettingRow(availableWidthDp = 199f))
        assertFalse(shouldStackSwitchSettingRow(availableWidthDp = Float.NaN))
        assertFalse(shouldStackSwitchSettingRow(availableWidthDp = -1f))
    }

    @Test
    fun `computeSettingControlWidthDp preserves base at 1x, scales text portion up to 1_35x, and handles edge cases`() {
        assertEquals(76f, computeSettingControlWidthDp(baseWidthDp = 76f, fontScale = 1.0f), 0.001f)
        assertEquals(84f, computeSettingControlWidthDp(baseWidthDp = 84f, fontScale = 1.0f), 0.001f)
        assertEquals(84f, computeSettingControlWidthDp(baseWidthDp = 84f, fontScale = 0.85f), 0.001f)

        assertEquals(32f + 52f * 1.3f, computeSettingControlWidthDp(baseWidthDp = 84f, fontScale = 1.3f), 0.001f)
        assertEquals(32f + 52f * 1.35f, computeSettingControlWidthDp(baseWidthDp = 84f, fontScale = 1.35f), 0.001f)
        assertEquals(32f + 52f * 1.35f, computeSettingControlWidthDp(baseWidthDp = 84f, fontScale = 2.0f), 0.001f)

        assertEquals(32f + 92f * 1.25f, computeSettingControlWidthDp(baseWidthDp = 124f, fontScale = 1.25f), 0.001f)

        assertEquals(32f, computeSettingControlWidthDp(baseWidthDp = 32f, fontScale = 1.3f), 0.001f)
        assertEquals(24f, computeSettingControlWidthDp(baseWidthDp = 24f, fontScale = 1.3f), 0.001f)

        assertEquals(DEFAULT_SETTING_MAX_CONTROL_WIDTH_DP, computeSettingControlWidthDp(baseWidthDp = Float.NaN, fontScale = 1.0f), 0.001f)
        assertEquals(DEFAULT_SETTING_MAX_CONTROL_WIDTH_DP, computeSettingControlWidthDp(baseWidthDp = Float.POSITIVE_INFINITY, fontScale = 1.0f), 0.001f)
        assertEquals(DEFAULT_SETTING_MAX_CONTROL_WIDTH_DP, computeSettingControlWidthDp(baseWidthDp = -10f, fontScale = 1.0f), 0.001f)
        assertEquals(84f, computeSettingControlWidthDp(baseWidthDp = 84f, fontScale = Float.NaN), 0.001f)
        assertEquals(84f, computeSettingControlWidthDp(baseWidthDp = 84f, fontScale = Float.POSITIVE_INFINITY), 0.001f)
    }

    @Test
    fun `computeMinimumDropdownInkWidthDp respects anchor width and mode floors`() {
        assertEquals(128f, computeMinimumDropdownInkWidthDp(anchorWidthDp = 84f), 0.001f)
        assertEquals(160f, computeMinimumDropdownInkWidthDp(anchorWidthDp = 160f), 0.001f)
        assertEquals(
            180f,
            computeMinimumDropdownInkWidthDp(anchorWidthDp = 140f, hasTrailingSample = true),
            0.001f,
        )
        assertEquals(
            220f,
            computeMinimumDropdownInkWidthDp(anchorWidthDp = 220f, hasTrailingSample = true),
            0.001f,
        )
        assertEquals(
            248f,
            computeMinimumDropdownInkWidthDp(anchorWidthDp = 84f, columns = 2),
            0.001f,
        )
        assertEquals(
            280f,
            computeMinimumDropdownInkWidthDp(anchorWidthDp = 280f, columns = 2, hasTrailingSample = true),
            0.001f,
        )
        assertEquals(128f, computeMinimumDropdownInkWidthDp(anchorWidthDp = Float.NaN), 0.001f)
        assertEquals(128f, computeMinimumDropdownInkWidthDp(anchorWidthDp = -10f), 0.001f)
        assertEquals(248f, computeMinimumDropdownInkWidthDp(anchorWidthDp = 0f, columns = 2), 0.001f)

        // Optional minWidthDp widens narrow 1-column action menus while respecting wider anchors and invalid values
        assertEquals(240f, computeMinimumDropdownInkWidthDp(anchorWidthDp = 80f, minWidthDp = 240f), 0.001f)
        assertEquals(176f, computeMinimumDropdownInkWidthDp(anchorWidthDp = 104f, minWidthDp = 176f), 0.001f)
        assertEquals(300f, computeMinimumDropdownInkWidthDp(anchorWidthDp = 300f, minWidthDp = 240f), 0.001f)
        assertEquals(128f, computeMinimumDropdownInkWidthDp(anchorWidthDp = 80f, minWidthDp = Float.NaN), 0.001f)
        assertEquals(128f, computeMinimumDropdownInkWidthDp(anchorWidthDp = 80f, minWidthDp = -20f), 0.001f)
    }

    @Test
    fun `computeDropdownOuterWidthPx honors wide minWidthDp and clamps safely inside Kompakt 320dp host`() {
        // Mudita Kompakt: 480px wide at 1.5x density (320dp), 8dp edge margin (12px), 2dp halo (3px)
        // maxAllowedOuterWidthPx = 480 - (24 - 6) = 462px
        val wideConnectPx = computeDropdownOuterWidthPx(
            hostWidthPx = 480,
            targetInkWidthDp = computeMinimumDropdownInkWidthDp(anchorWidthDp = 76f, minWidthDp = 240f),
            density = 1.5f,
            haloPx = 3f,
            edgeMarginPx = 12f,
        )
        assertEquals(366, wideConnectPx) // 240 * 1.5 + 6 = 366px <= 462px

        // Oversized width clamps cleanly to 462px without overflowing 320dp viewport
        val clampedPx = computeDropdownOuterWidthPx(
            hostWidthPx = 480,
            targetInkWidthDp = computeMinimumDropdownInkWidthDp(anchorWidthDp = 80f, minWidthDp = 500f),
            density = 1.5f,
            haloPx = 3f,
            edgeMarginPx = 12f,
        )
        assertEquals(462, clampedPx)
    }

    @Test
    fun `computeAnchoredDropdownPlacement positions downward right-aligned, flips upward near bottom, and clamps bounds`() {
        // Standard downward right-aligned placement
        val downward = computeAnchoredDropdownPlacement(
            hostWidthPx = 480f,
            hostHeightPx = 800f,
            anchor = EInkAnchorRectPx(left = 340f, top = 120f, right = 468f, bottom = 174f),
            outerMenuWidthPx = 200f, // inkWidth = 194
            outerMenuHeightPx = 160f, // inkHeight = 154
            haloPx = 3f,
            verticalGapPx = 3f,
            edgeMarginPx = 12f,
        )
        assertFalse(downward.opensUpward)
        // inkLeft = 468 - 194 = 274; outerX = 274 - 3 = 271
        assertEquals(271, downward.xPx)
        // belowInkTop = 174 + 3 = 177; outerY = 177 - 3 = 174
        assertEquals(174, downward.yPx)

        // Near bottom -> flips upward when spaceAbove > spaceBelow
        val upward = computeAnchoredDropdownPlacement(
            hostWidthPx = 480f,
            hostHeightPx = 800f,
            anchor = EInkAnchorRectPx(left = 340f, top = 660f, right = 468f, bottom = 714f),
            outerMenuWidthPx = 200f,
            outerMenuHeightPx = 180f, // inkHeight = 174
            haloPx = 3f,
            verticalGapPx = 3f,
            edgeMarginPx = 12f,
        )
        assertTrue(upward.opensUpward)
        assertEquals(271, upward.xPx)
        // aboveInkTop = 660 - 3 - 174 = 483; outerY = 483 - 3 = 480
        assertEquals(480, upward.yPx)

        // Horizontal clamping when anchor is near left edge or past right edge
        val leftClamped = computeAnchoredDropdownPlacement(
            hostWidthPx = 480f,
            hostHeightPx = 800f,
            anchor = EInkAnchorRectPx(left = 12f, top = 120f, right = 120f, bottom = 174f),
            outerMenuWidthPx = 200f, // inkWidth = 194
            outerMenuHeightPx = 120f,
            haloPx = 3f,
            verticalGapPx = 3f,
            edgeMarginPx = 12f,
        )
        // rawInkLeft = 120 - 194 = -74 -> clamped to edgeMarginPx = 12 -> outerX = 12 - 3 = 9
        assertEquals(9, leftClamped.xPx)

        val rightClamped = computeAnchoredDropdownPlacement(
            hostWidthPx = 480f,
            hostHeightPx = 800f,
            anchor = EInkAnchorRectPx(left = 420f, top = 120f, right = 520f, bottom = 174f),
            outerMenuWidthPx = 200f, // inkWidth = 194
            outerMenuHeightPx = 120f,
            haloPx = 3f,
            verticalGapPx = 3f,
            edgeMarginPx = 12f,
        )
        // maxInkLeft = 480 - 12 - 194 = 274 -> outerX = 271
        assertEquals(271, rightClamped.xPx)

        // Oversized menu clamps cleanly to edgeMarginPx
        val oversized = computeAnchoredDropdownPlacement(
            hostWidthPx = 200f,
            hostHeightPx = 200f,
            anchor = EInkAnchorRectPx(left = 50f, top = 50f, right = 150f, bottom = 90f),
            outerMenuWidthPx = 300f,
            outerMenuHeightPx = 300f,
            haloPx = 3f,
            verticalGapPx = 3f,
            edgeMarginPx = 12f,
        )
        assertEquals(9, oversized.xPx)
        assertEquals(9, oversized.yPx)

        // Fallback when anchor == null centers horizontally near bottom
        val fallback = computeAnchoredDropdownPlacement(
            hostWidthPx = 480f,
            hostHeightPx = 800f,
            anchor = null,
            outerMenuWidthPx = 200f,
            outerMenuHeightPx = 160f,
            haloPx = 3f,
            verticalGapPx = 3f,
            edgeMarginPx = 12f,
        )
        assertFalse(fallback.opensUpward)
        assertEquals(140, fallback.xPx)
        assertEquals(628, fallback.yPx)

        // Non-finite and negative inputs never throw or return NaN
        val nonFinite = computeAnchoredDropdownPlacement(
            hostWidthPx = Float.NaN,
            hostHeightPx = -100f,
            anchor = EInkAnchorRectPx(left = Float.NaN, top = 0f, right = 100f, bottom = 50f),
            outerMenuWidthPx = Float.POSITIVE_INFINITY,
            outerMenuHeightPx = Float.NEGATIVE_INFINITY,
            haloPx = -5f,
            verticalGapPx = Float.NaN,
            edgeMarginPx = Float.NaN,
        )
        assertFalse(nonFinite.opensUpward)
        assertEquals(0, nonFinite.xPx)
        assertEquals(0, nonFinite.yPx)
    }

    @Test
    fun `setting row control width defaults and formatCustomFontFolderSubtitle behave as expected`() {
        assertEquals(104f, DEFAULT_SETTING_MIN_CONTROL_WIDTH_DP, 0.001f)
        assertEquals(120f, DEFAULT_SETTING_MAX_CONTROL_WIDTH_DP, 0.001f)

        assertNull(formatCustomFontFolderSubtitle(folderName = null, importedFamilyCount = 3))
        assertNull(formatCustomFontFolderSubtitle(folderName = "   ", importedFamilyCount = 3))
        assertEquals(
            "MyFonts · 1 font",
            formatCustomFontFolderSubtitle(folderName = " MyFonts ", importedFamilyCount = 1),
        )
        assertEquals(
            "Fonts · 4 fonts",
            formatCustomFontFolderSubtitle(folderName = "Fonts", importedFamilyCount = 4),
        )
        assertEquals(
            "Fonts · 0 fonts",
            formatCustomFontFolderSubtitle(folderName = "Fonts", importedFamilyCount = -2),
        )
    }

    @Test
    fun `computeAnchoredDropdownPlacement works cleanly with zero halo in tonal style`() {
        assertEquals(0f, TonalNonEInkStyle.dropdownHaloWidth.value, 0.001f)
        assertEquals(2f, StrictEInkStyle.dropdownHaloWidth.value, 0.001f)
        assertEquals(TonalNonEInkStyle, resolveEInkStyle(nonEInkMode = true))

        val tonalPlacement = computeAnchoredDropdownPlacement(
            hostWidthPx = 480f,
            hostHeightPx = 800f,
            anchor = EInkAnchorRectPx(left = 340f, top = 120f, right = 468f, bottom = 174f),
            outerMenuWidthPx = 194f,
            outerMenuHeightPx = 154f,
            haloPx = 0f,
            verticalGapPx = 3f,
            edgeMarginPx = 12f,
        )
        assertFalse(tonalPlacement.opensUpward)
        // inkLeft = 468 - 194 = 274; outerX = 274 - 0 = 274
        assertEquals(274, tonalPlacement.xPx)
        // belowInkTop = 174 + 3 = 177; outerY = 177 - 0 = 177
        assertEquals(177, tonalPlacement.yPx)
    }

    @Test
    fun `computeScrollablePickerMaxHeightDp scales row height and handles invalid inputs`() {
        // 7.5 * 36 + 6 = 276dp
        assertEquals(276f, computeScrollablePickerMaxHeightDp(rowMinHeightDp = 36f), 0.001f)
        // 7.5 * 42 + 6 = 321dp
        assertEquals(321f, computeScrollablePickerMaxHeightDp(rowMinHeightDp = 42f), 0.001f)
        // Custom visibleRows = 1 -> 1.5 * 36 + 0 = 54dp
        assertEquals(54f, computeScrollablePickerMaxHeightDp(rowMinHeightDp = 36f, visibleRows = 1), 0.001f)
        assertEquals(54f, computeScrollablePickerMaxHeightDp(rowMinHeightDp = 36f, visibleRows = 0), 0.001f)
        // Non-finite or non-positive falls back to 36dp
        assertEquals(276f, computeScrollablePickerMaxHeightDp(rowMinHeightDp = Float.NaN), 0.001f)
        assertEquals(276f, computeScrollablePickerMaxHeightDp(rowMinHeightDp = -10f), 0.001f)
    }

    @Test
    fun `computeInitialScrollablePickerRowIndex keeps short lists at top and scrolls deep selections into view`() {
        // Empty or negative selection
        assertEquals(0, computeInitialScrollablePickerRowIndex(selectedIndex = -1, itemCount = 20))
        assertEquals(0, computeInitialScrollablePickerRowIndex(selectedIndex = 3, itemCount = 0))

        // Fits completely within visibleRows -> stays at 0
        assertEquals(0, computeInitialScrollablePickerRowIndex(selectedIndex = 6, itemCount = 7))
        assertEquals(0, computeInitialScrollablePickerRowIndex(selectedIndex = 4, itemCount = 5))

        // Long list: selection within initial viewport stays at 0
        assertEquals(0, computeInitialScrollablePickerRowIndex(selectedIndex = 0, itemCount = 25))
        assertEquals(0, computeInitialScrollablePickerRowIndex(selectedIndex = 6, itemCount = 25))

        // Long list: deep selection starts 1 row above selected row, clamped to maxFirstRow
        assertEquals(6, computeInitialScrollablePickerRowIndex(selectedIndex = 7, itemCount = 25))
        assertEquals(11, computeInitialScrollablePickerRowIndex(selectedIndex = 12, itemCount = 25))
        assertEquals(18, computeInitialScrollablePickerRowIndex(selectedIndex = 24, itemCount = 25))
        assertEquals(18, computeInitialScrollablePickerRowIndex(selectedIndex = 99, itemCount = 25))

        // 2-column grid (20 items = 10 rows, visibleRows = 7 -> maxFirstRow = 3)
        assertEquals(0, computeInitialScrollablePickerRowIndex(selectedIndex = 13, itemCount = 20, columns = 2))
        assertEquals(3, computeInitialScrollablePickerRowIndex(selectedIndex = 17, itemCount = 20, columns = 2))
        assertEquals(3, computeInitialScrollablePickerRowIndex(selectedIndex = 19, itemCount = 20, columns = 2))
    }
}
