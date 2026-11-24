package com.epod.eink.ui.components

import com.epod.eink.system.LauncherIconStyle
import com.epod.eink.ui.theme.DarkColorTheme
import com.epod.eink.ui.theme.DayEInkColors
import com.epod.eink.ui.theme.LightColorTheme
import com.epod.eink.ui.theme.NightEInkColors
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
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
    fun `resolveLauncherIconSwatchColors maps all six icon styles accurately`() {
        assertEquals(DayEInkColors, resolveLauncherIconSwatchColors(LauncherIconStyle.WHITE))
        assertEquals(LightColorTheme.LIGHT_GRAY.colors, resolveLauncherIconSwatchColors(LauncherIconStyle.LIGHT))
        assertEquals(LightColorTheme.SEPIA.colors, resolveLauncherIconSwatchColors(LauncherIconStyle.SEPIA))
        assertEquals(NightEInkColors, resolveLauncherIconSwatchColors(LauncherIconStyle.BLACK))
        assertEquals(DarkColorTheme.DARK_GRAY.colors, resolveLauncherIconSwatchColors(LauncherIconStyle.DARK))
        assertEquals(DarkColorTheme.NAVY.colors, resolveLauncherIconSwatchColors(LauncherIconStyle.NAVY))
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
}
