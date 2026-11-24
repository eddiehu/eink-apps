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
}
