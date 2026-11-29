package com.epod.eink.ui.components

import com.epod.eink.ui.font.EInkFontCatalog
import com.epod.eink.ui.font.EInkFontCategory
import com.epod.eink.ui.font.EInkFontFamily
import com.epod.eink.ui.font.EInkFontSelection
import com.epod.eink.ui.font.EInkFontSource
import com.epod.eink.ui.font.EInkFontWeight
import com.epod.eink.ui.font.formatFontSelectionSummary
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
        source = EInkFontSource.StaticResources(regularRes = 1),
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
            "Fira Sans",
            formatFontSelectionSummary(
                selection = EInkFontSelection(fontId = "fira_sans", weight = EInkFontWeight.REGULAR),
                userFonts = emptyList(),
                fallbackId = EInkFontCatalog.DEFAULT_UI_FONT_ID,
            ),
        )
        assertEquals(
            "Fira Sans · Med",
            formatFontSelectionSummary(
                selection = EInkFontSelection(fontId = "fira_sans", weight = EInkFontWeight.MEDIUM),
                userFonts = emptyList(),
                fallbackId = EInkFontCatalog.DEFAULT_UI_FONT_ID,
            ),
        )
        assertEquals(
            "Roboto Flex",
            formatFontSelectionSummary(
                selection = EInkFontSelection(fontId = "roboto_flex", weight = EInkFontWeight.REGULAR),
                userFonts = emptyList(),
                fallbackId = EInkFontCatalog.DEFAULT_UI_FONT_ID,
            ),
        )
        assertEquals(
            "Roboto Flex · Med",
            formatFontSelectionSummary(
                selection = EInkFontSelection(fontId = "roboto_flex", weight = EInkFontWeight.MEDIUM),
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
        // 400-only fonts (Lato, PT Serif, PT Sans, Noto Sans, supportsMedium = false) omit Med suffix
        assertEquals(
            "Lato",
            formatFontSelectionSummary(
                selection = EInkFontSelection(fontId = "lato", weight = EInkFontWeight.MEDIUM),
                userFonts = emptyList(),
                fallbackId = EInkFontCatalog.DEFAULT_UI_FONT_ID,
            ),
        )
        assertEquals(
            "PT Serif",
            formatFontSelectionSummary(
                selection = EInkFontSelection(fontId = "pt_serif", weight = EInkFontWeight.MEDIUM),
                userFonts = emptyList(),
                fallbackId = EInkFontCatalog.DEFAULT_READING_FONT_ID,
            ),
        )
        assertEquals(
            "PT Sans",
            formatFontSelectionSummary(
                selection = EInkFontSelection(fontId = "pt_sans", weight = EInkFontWeight.MEDIUM),
                userFonts = emptyList(),
                fallbackId = EInkFontCatalog.DEFAULT_UI_FONT_ID,
            ),
        )
        assertEquals(
            "Noto Sans",
            formatFontSelectionSummary(
                selection = EInkFontSelection(fontId = "noto_sans", weight = EInkFontWeight.MEDIUM),
                userFonts = emptyList(),
                fallbackId = EInkFontCatalog.DEFAULT_UI_FONT_ID,
            ),
        )
        // Missing custom font falls back cleanly to Literata
        assertEquals(
            "Literata",
            formatFontSelectionSummary(
                selection = EInkFontSelection(fontId = "missing_custom", weight = EInkFontWeight.REGULAR),
                userFonts = emptyList(),
                fallbackId = EInkFontCatalog.DEFAULT_READING_FONT_ID,
            ),
        )
        assertEquals(
            "Literata · Med",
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

        // 10 Serif items fit on 1 page at 380dp and paginate cleanly into 2 pages at 360dp (8+2) and 240dp (5+5)
        val serifRowsAt380 = computeFontPickerRowsPerPage(
            availableHeightDp = 380f,
            pagerReserveDp = EINK_PAGER_BAR_RESERVE_DP,
            itemCount = 10,
        )
        assertEquals(10, serifRowsAt380)
        assertEquals(1, computePickerPageCount(itemCount = 10, pageSize = serifRowsAt380))

        val serifRowsAt360 = computeFontPickerRowsPerPage(
            availableHeightDp = 360f,
            pagerReserveDp = EINK_PAGER_BAR_RESERVE_DP,
            itemCount = 10,
        )
        assertEquals(8, serifRowsAt360)
        assertEquals(2, computePickerPageCount(itemCount = 10, pageSize = serifRowsAt360))

        val serifRowsAt240 = computeFontPickerRowsPerPage(
            availableHeightDp = 240f,
            pagerReserveDp = EINK_PAGER_BAR_RESERVE_DP,
            itemCount = 10,
        )
        assertEquals(5, serifRowsAt240)
        assertEquals(2, computePickerPageCount(itemCount = 10, pageSize = serifRowsAt240))

        // No 7-row cap on taller E-Ink viewports
        val rowsAt600 = computeFontPickerRowsPerPage(
            availableHeightDp = 600f,
            pagerReserveDp = EINK_PAGER_BAR_RESERVE_DP,
            itemCount = 12,
        )
        assertTrue(rowsAt600 > 7)
        assertEquals(1, computePickerPageCount(itemCount = 12, pageSize = rowsAt600))

        // Non-finite / tiny heights clamp safely to >= 3 by default
        assertEquals(
            3,
            computeFontPickerRowsPerPage(
                availableHeightDp = Float.NaN,
                pagerReserveDp = Float.NaN,
                itemCount = 9,
            ),
        )
    }

    @Test
    fun `compact picker layout fits tight 67 to 115dp across fontScale 1_0 to 2_0 without clipping`() {
        for (fontScale in listOf(1.0f, 1.5f, 2.0f)) {
            val pagerReserveDp = computePagerBarReserveDp(fontScale)
            val scaledCompactTarget = computeScaledFontPickerRowHeightDp(34f, fontScale)
            for (availableHeightDp in listOf(67f, 82f, 95f, 115f)) {
                val rowsPerPage = computeFontPickerRowsPerPage(
                    availableHeightDp = availableHeightDp,
                    pagerReserveDp = pagerReserveDp,
                    itemCount = 9,
                    targetRowHeightDp = scaledCompactTarget,
                    minRowsPerPage = 1,
                )
                assertTrue("rowsPerPage must be >= 1", rowsPerPage >= 1)
                val totalPages = computePickerPageCount(itemCount = 9, pageSize = rowsPerPage)
                val useScrollFallback = shouldUseFontPickerScrollFallback(
                    availableHeightDp = availableHeightDp,
                    pagerReserveDp = pagerReserveDp,
                    totalPages = totalPages,
                    targetRowHeightDp = scaledCompactTarget,
                    minRowsPerPage = 1,
                )
                val usableAbovePager = availableHeightDp - pagerReserveDp
                if (usableAbovePager < scaledCompactTarget) {
                    assertTrue(
                        "Expected scroll fallback when available=$availableHeightDp pager=$pagerReserveDp target=$scaledCompactTarget",
                        useScrollFallback,
                    )
                } else {
                    val rowHeight = computeFontPickerRowHeightDp(
                        availableHeightDp = availableHeightDp,
                        pagerReserveDp = pagerReserveDp,
                        totalPages = totalPages,
                        rowsPerPage = rowsPerPage,
                        targetRowHeightDp = scaledCompactTarget,
                        hasDividerOnPage = true,
                    )
                    assertTrue(
                        "Rows ($rowsPerPage * $rowHeight + 1) must fit within $usableAbovePager at scale=$fontScale, h=$availableHeightDp",
                        rowsPerPage * rowHeight + 1f <= usableAbovePager + 0.01f,
                    )
                }
            }
        }
    }

    @Test
    fun `scaled row heights and weight toggle width scale cleanly with fontScale`() {
        assertEquals(32f, computeScaledFontPickerRowHeightDp(32f, 1.0f), 0.001f)
        assertEquals(38f, computeScaledFontPickerRowHeightDp(38f, 1.0f), 0.001f)
        assertEquals(41f, computeScaledFontPickerRowHeightDp(34f, 1.5f), 0.001f)
        assertEquals(52f, computeScaledFontPickerRowHeightDp(34f, 2.0f), 0.001f)
        assertEquals(34f, computeScaledFontPickerRowHeightDp(34f, Float.NaN), 0.001f)

        assertEquals(92f, computeFontPickerWeightToggleMinWidthDp(1.0f), 0.001f)
        assertEquals(138f, computeFontPickerWeightToggleMinWidthDp(1.5f), 0.001f)
        assertEquals(138f, computeFontPickerWeightToggleMinWidthDp(2.0f), 0.001f)
        assertEquals(92f, computeFontPickerWeightToggleMinWidthDp(Float.NaN), 0.001f)
    }

    @Test
    fun `computeCompactPagedFontListHeightDp wraps content without exceeding viewport`() {
        val pagerReserveDp = computePagerBarReserveDp(1.0f)
        // Kompakt (~185dp list viewport): 4 rows/page at 34dp = 136dp (<= 185 - 36 = 149dp)
        assertEquals(
            136f,
            computeCompactPagedFontListHeightDp(
                availableHeightDp = 185f,
                pagerReserveDp = pagerReserveDp,
                rowsPerPage = 4,
                rowHeightDp = 34f,
                hasUserBundledDivider = false,
            ),
            0.001f,
        )
        // With user/bundled divider: +1dp
        assertEquals(
            137f,
            computeCompactPagedFontListHeightDp(
                availableHeightDp = 185f,
                pagerReserveDp = pagerReserveDp,
                rowsPerPage = 4,
                rowHeightDp = 34f,
                hasUserBundledDivider = true,
            ),
            0.001f,
        )
        // Tall viewport (520dp) still wraps to needed rows * rowHeight rather than stretching
        assertEquals(
            204f,
            computeCompactPagedFontListHeightDp(
                availableHeightDp = 520f,
                pagerReserveDp = pagerReserveDp,
                rowsPerPage = 6,
                rowHeightDp = 34f,
                hasUserBundledDivider = false,
            ),
            0.001f,
        )
        // Tight viewports (67..115dp) clamp cleanly within availableHeight - pagerReserve
        for (availableHeightDp in listOf(67f, 82f, 95f, 115f)) {
            val h = computeCompactPagedFontListHeightDp(
                availableHeightDp = availableHeightDp,
                pagerReserveDp = pagerReserveDp,
                rowsPerPage = 3,
                rowHeightDp = 34f,
                hasUserBundledDivider = true,
            )
            assertTrue(
                "List height $h must fit within $availableHeightDp - $pagerReserveDp",
                h <= (availableHeightDp - pagerReserveDp).coerceAtLeast(0f) + 0.001f,
            )
            assertTrue(h >= 0f)
        }
    }
}
