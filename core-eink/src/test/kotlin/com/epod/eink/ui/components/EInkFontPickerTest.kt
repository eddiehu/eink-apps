package com.epod.eink.ui.components

import com.epod.eink.ui.font.EInkFontCatalog
import com.epod.eink.ui.font.EInkFontCategory
import com.epod.eink.ui.font.EInkFontFamily
import com.epod.eink.ui.font.EInkFontSelection
import com.epod.eink.ui.font.EInkFontSource
import com.epod.eink.ui.font.EInkFontWeight
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class EInkFontPickerTest {

    private fun fakeUserFont(id: String, name: String = id): EInkFontFamily = EInkFontFamily(
        id = id,
        displayName = name,
        category = EInkFontCategory.SERIF,
        isUserFont = true,
        supportsMedium = false,
        source = EInkFontSource.CustomFiles(regularFile = File("/tmp/$id.ttf")),
    )

    private fun fakeBundledFont(id: String, name: String = id): EInkFontFamily = EInkFontFamily(
        id = id,
        displayName = name,
        category = EInkFontCategory.SERIF,
        isUserFont = false,
        supportsMedium = true,
        source = EInkFontSource.SystemSans,
    )

    @Test
    fun `computeUserBundledDividerIndex returns index only when user font precedes bundled font on page`() {
        assertNull(computeUserBundledDividerIndex(emptyList()))
        assertNull(computeUserBundledDividerIndex(listOf(fakeUserFont("u1"), fakeUserFont("u2"))))
        assertNull(computeUserBundledDividerIndex(listOf(fakeBundledFont("b1"), fakeBundledFont("b2"))))

        assertEquals(
            2,
            computeUserBundledDividerIndex(
                listOf(fakeUserFont("u1"), fakeUserFont("u2"), fakeBundledFont("b1"), fakeBundledFont("b2")),
            ),
        )
        assertEquals(
            1,
            computeUserBundledDividerIndex(
                listOf(fakeUserFont("u1"), fakeBundledFont("b1")),
            ),
        )
    }

    @Test
    fun `formatReaderFontTitle formats tab names cleanly`() {
        assertEquals("Font (Feed)", formatReaderFontTitle("Feed"))
        assertEquals("Font (Later)", formatReaderFontTitle("Later"))
        assertEquals("Font (Books)", formatReaderFontTitle("Books"))
        assertEquals("Font (Reading)", formatReaderFontTitle("   "))
    }

    @Test
    fun `formatFontSelectionSummary appends Med only when weight is MEDIUM and font supportsMedium`() {
        assertEquals(
            "System Sans",
            formatFontSelectionSummary(
                selection = EInkFontSelection(fontId = "system_sans", weight = EInkFontWeight.REGULAR),
                userFonts = emptyList(),
                fallbackId = EInkFontCatalog.DEFAULT_UI_FONT_ID,
            ),
        )
        assertEquals(
            "System Sans · Med",
            formatFontSelectionSummary(
                selection = EInkFontSelection(fontId = "system_sans", weight = EInkFontWeight.MEDIUM),
                userFonts = emptyList(),
                fallbackId = EInkFontCatalog.DEFAULT_UI_FONT_ID,
            ),
        )
        assertEquals(
            "Bitter · Med",
            formatFontSelectionSummary(
                selection = EInkFontSelection(fontId = "bitter", weight = EInkFontWeight.MEDIUM),
                userFonts = emptyList(),
                fallbackId = EInkFontCatalog.DEFAULT_READING_FONT_ID,
            ),
        )
        // 400-only font (Noto Serif, supportsMedium = false) omits Med suffix
        assertEquals(
            "Noto Serif",
            formatFontSelectionSummary(
                selection = EInkFontSelection(fontId = "noto_serif", weight = EInkFontWeight.MEDIUM),
                userFonts = emptyList(),
                fallbackId = EInkFontCatalog.DEFAULT_READING_FONT_ID,
            ),
        )
        // Missing custom font falls back cleanly
        assertEquals(
            "Noto Serif",
            formatFontSelectionSummary(
                selection = EInkFontSelection(fontId = "missing_custom", weight = EInkFontWeight.MEDIUM),
                userFonts = emptyList(),
                fallbackId = EInkFontCatalog.DEFAULT_READING_FONT_ID,
            ),
        )
        // User font with medium support
        val customMed = fakeUserFont("custom_med", "Custom Serif").copy(supportsMedium = true)
        assertEquals(
            "Custom Serif · Med",
            formatFontSelectionSummary(
                selection = EInkFontSelection(fontId = "custom_med", weight = EInkFontWeight.MEDIUM),
                userFonts = listOf(customMed),
                fallbackId = EInkFontCatalog.DEFAULT_READING_FONT_ID,
            ),
        )
    }

    @Test
    fun `computeFontPickerRowsPerPage fits 9 serif fonts on 1 page when 360dp available and paginates at 240dp`() {
        assertEquals("The quick brown fox jumps over the lazy dog", UI_FONT_SAMPLE_TEXT)

        val rowsAt360 = computeFontPickerRowsPerPage(
            availableHeightDp = 360f,
            pagerReserveDp = EINK_PAGER_BAR_RESERVE_DP,
            itemCount = 9,
        )
        assertEquals(9, rowsAt360)
        assertEquals(1, computePickerPageCount(itemCount = 9, pageSize = rowsAt360))

        val rowsAt240 = computeFontPickerRowsPerPage(
            availableHeightDp = 240f,
            pagerReserveDp = EINK_PAGER_BAR_RESERVE_DP,
            itemCount = 9,
        )
        assertEquals(5, rowsAt240)
        assertEquals(2, computePickerPageCount(itemCount = 9, pageSize = rowsAt240))

        // No 7-row cap on taller E-Ink viewports
        val rowsAt600 = computeFontPickerRowsPerPage(
            availableHeightDp = 600f,
            pagerReserveDp = EINK_PAGER_BAR_RESERVE_DP,
            itemCount = 12,
        )
        assertTrue(rowsAt600 > 7)
        assertEquals(1, computePickerPageCount(itemCount = 12, pageSize = rowsAt600))

        // Non-finite / tiny heights clamp safely to >= 3
        assertEquals(
            3,
            computeFontPickerRowsPerPage(
                availableHeightDp = Float.NaN,
                pagerReserveDp = Float.NaN,
                itemCount = 9,
            ),
        )
    }
}
