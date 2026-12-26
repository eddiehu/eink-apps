package com.epod.eink.ui.components

import com.epod.eink.security.EphemeralMemorySharedPreferences
import com.epod.eink.ui.font.EInkFontCatalog
import com.epod.eink.ui.font.EInkFontCategory
import com.epod.eink.ui.font.EInkFontFamily
import com.epod.eink.ui.font.EInkFontSelection
import com.epod.eink.ui.font.EInkFontSource
import com.epod.eink.ui.font.EInkFontWeight
import com.epod.eink.ui.font.EInkUiFontScale
import com.epod.eink.ui.font.formatFontSelectionSummary
import com.epod.eink.ui.font.formatUiFontSelectionSummary
import com.epod.eink.ui.font.readUiFontScalePercentFromPrefs
import com.epod.eink.ui.font.writeUiFontScalePercentToPrefs
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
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
    fun `paginateGroupedFontItems prevents orphan section headers and lands on active font page`() {
        assertEquals(listOf(emptyList<FontPickerListItem>()), paginateGroupedFontItems(emptyList(), rowsPerPage = 5))

        val items = listOf(
            FontPickerListItem.SectionHeader("USER"),
            FontPickerListItem.FontEntry(fakeUserFont("u1", "User One")),
            FontPickerListItem.SectionHeader("SERIF"),
            FontPickerListItem.FontEntry(fakeBundledFont("s1", "Serif 1")),
            FontPickerListItem.FontEntry(fakeBundledFont("s2", "Serif 2")),
            FontPickerListItem.FontEntry(fakeBundledFont("s3", "Serif 3")),
            FontPickerListItem.FontEntry(fakeBundledFont("s4", "Serif 4")),
            FontPickerListItem.FontEntry(fakeBundledFont("s5", "Serif 5")),
            FontPickerListItem.FontEntry(fakeBundledFont("s6", "Serif 6")),
            FontPickerListItem.SectionHeader("SANS"),
            FontPickerListItem.FontEntry(fakeBundledFont("a1", "Sans 1")),
            FontPickerListItem.FontEntry(fakeBundledFont("a2", "Sans 2")),
        )

        // At rowsPerPage = 5: SERIF header is at slot 3 (safe), SANS header would be at slot 5 of page 1 -> moved to page 2!
        val pages5 = paginateGroupedFontItems(items, rowsPerPage = 5)
        assertEquals(3, pages5.size)
        assertEquals(5, pages5[0].size) // [USER, u1, SERIF, s1, s2]
        assertEquals(4, pages5[1].size) // [s3, s4, s5, s6] — SANS header pushed off bottom!
        assertTrue(pages5[1].last() is FontPickerListItem.FontEntry)
        assertEquals(FontPickerListItem.SectionHeader("SANS"), pages5[2].first())
        assertEquals(3, pages5[2].size) // [SANS, a1, a2]

        val pages1 = paginateGroupedFontItems(items.take(4), rowsPerPage = 1)
        assertEquals(4, pages1.size)

        assertEquals(0, computeInitialGroupedFontPage(pages5, "u1"))
        assertEquals(1, computeInitialGroupedFontPage(pages5, "s5"))
        assertEquals(2, computeInitialGroupedFontPage(pages5, "a2"))
        assertEquals(0, computeInitialGroupedFontPage(pages5, "missing_font"))
    }

    @Test
    fun `formatReaderFontTitle formats tab names cleanly`() {
        assertEquals("Font (Feed)", formatReaderFontTitle("Feed"))
        assertEquals("Font (Later)", formatReaderFontTitle("Later"))
        assertEquals("Font (Books)", formatReaderFontTitle("Books"))
        assertEquals("Font (Reading)", formatReaderFontTitle("   "))
    }

    @Test
    fun `formatFontSelectionSummary returns font displayName only and falls back legacy bundled mono`() {
        assertEquals(
            "Jost",
            formatFontSelectionSummary(
                selection = EInkFontSelection(fontId = "jost", weight = EInkFontWeight.REGULAR),
                userFonts = emptyList(),
                fallbackId = EInkFontCatalog.DEFAULT_UI_FONT_ID,
            ),
        )
        assertEquals(
            "Jost",
            formatFontSelectionSummary(
                selection = EInkFontSelection(fontId = "jost", weight = EInkFontWeight.MEDIUM),
                userFonts = emptyList(),
                fallbackId = EInkFontCatalog.DEFAULT_UI_FONT_ID,
            ),
        )
        assertEquals(
            "System Sans",
            formatFontSelectionSummary(
                selection = EInkFontSelection(fontId = "system_sans", weight = EInkFontWeight.REGULAR),
                userFonts = emptyList(),
                fallbackId = EInkFontCatalog.DEFAULT_UI_FONT_ID,
            ),
        )
        assertEquals(
            "System Sans",
            formatFontSelectionSummary(
                selection = EInkFontSelection(fontId = "system_sans", weight = EInkFontWeight.MEDIUM),
                userFonts = emptyList(),
                fallbackId = EInkFontCatalog.DEFAULT_UI_FONT_ID,
            ),
        )
        assertEquals(
            "Bitter",
            formatFontSelectionSummary(
                selection = EInkFontSelection(fontId = "bitter", weight = EInkFontWeight.MEDIUM),
                userFonts = emptyList(),
                fallbackId = EInkFontCatalog.DEFAULT_READING_FONT_ID,
            ),
        )
        assertEquals(
            "Bitter",
            formatFontSelectionSummary(
                selection = EInkFontSelection(fontId = "bitter", weight = EInkFontWeight.SEMIBOLD),
                userFonts = emptyList(),
                fallbackId = EInkFontCatalog.DEFAULT_READING_FONT_ID,
            ),
        )
        assertEquals(
            "Noto Serif",
            formatFontSelectionSummary(
                selection = EInkFontSelection(fontId = "noto_serif", weight = EInkFontWeight.SEMIBOLD, widthPercent = 85),
                userFonts = emptyList(),
                fallbackId = EInkFontCatalog.DEFAULT_READING_FONT_ID,
            ),
        )
        assertEquals(
            "Roboto",
            formatFontSelectionSummary(
                selection = EInkFontSelection(fontId = "roboto", weight = EInkFontWeight.SEMIBOLD, widthPercent = 80),
                userFonts = emptyList(),
                fallbackId = EInkFontCatalog.DEFAULT_READING_FONT_ID,
            ),
        )
        assertEquals(
            "System Sans",
            formatFontSelectionSummary(
                selection = EInkFontSelection(fontId = "system_sans", weight = EInkFontWeight.SEMIBOLD),
                userFonts = emptyList(),
                fallbackId = EInkFontCatalog.DEFAULT_UI_FONT_ID,
            ),
        )
        assertEquals(
            "Lato",
            formatFontSelectionSummary(
                selection = EInkFontSelection(fontId = "lato", weight = EInkFontWeight.SEMIBOLD),
                userFonts = emptyList(),
                fallbackId = EInkFontCatalog.DEFAULT_UI_FONT_ID,
            ),
        )
        assertEquals(
            "Atkinson Hyperlegible Next",
            formatFontSelectionSummary(
                selection = EInkFontSelection(fontId = "atkinson_hyperlegible_next", weight = EInkFontWeight.MEDIUM),
                userFonts = emptyList(),
                fallbackId = EInkFontCatalog.DEFAULT_UI_FONT_ID,
            ),
        )
        assertEquals(
            "Inter",
            formatFontSelectionSummary(
                selection = EInkFontSelection(fontId = "inter", weight = EInkFontWeight.MEDIUM),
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
            "System Serif",
            formatFontSelectionSummary(
                selection = EInkFontSelection(fontId = "system_serif", weight = EInkFontWeight.MEDIUM),
                userFonts = emptyList(),
                fallbackId = EInkFontCatalog.DEFAULT_READING_FONT_ID,
            ),
        )
        // Legacy saved bundled mono fonts fall back to selectable default (Lato for UI, Literata for Reading)
        assertEquals(
            "Literata",
            formatFontSelectionSummary(
                selection = EInkFontSelection(fontId = "system_mono", weight = EInkFontWeight.MEDIUM),
                userFonts = emptyList(),
                fallbackId = EInkFontCatalog.DEFAULT_READING_FONT_ID,
            ),
        )
        assertEquals(
            "Literata",
            formatFontSelectionSummary(
                selection = EInkFontSelection(fontId = "hack", weight = EInkFontWeight.MEDIUM),
                userFonts = emptyList(),
                fallbackId = EInkFontCatalog.DEFAULT_READING_FONT_ID,
            ),
        )
        assertEquals(
            "Lato",
            formatFontSelectionSummary(
                selection = EInkFontSelection(fontId = "hack", weight = EInkFontWeight.REGULAR),
                userFonts = emptyList(),
                fallbackId = EInkFontCatalog.DEFAULT_UI_FONT_ID,
            ),
        )
        // Removed bundled font IDs fall back cleanly to default UI / Reading font
        for (removedId in listOf("atkinson_hyperlegible", "fira_sans", "noto_sans", "roboto_flex", "pt_sans", "alegreya", "gelasio")) {
            assertEquals(
                "Lato",
                formatFontSelectionSummary(
                    selection = EInkFontSelection(fontId = removedId, weight = EInkFontWeight.MEDIUM),
                    userFonts = emptyList(),
                    fallbackId = EInkFontCatalog.DEFAULT_UI_FONT_ID,
                ),
            )
            assertEquals(
                "Literata",
                formatFontSelectionSummary(
                    selection = EInkFontSelection(fontId = removedId, weight = EInkFontWeight.MEDIUM),
                    userFonts = emptyList(),
                    fallbackId = EInkFontCatalog.DEFAULT_READING_FONT_ID,
                ),
            )
        }
        // Missing custom font falls back cleanly to Literata
        assertEquals(
            "Literata",
            formatFontSelectionSummary(
                selection = EInkFontSelection(fontId = "missing_custom", weight = EInkFontWeight.MEDIUM),
                userFonts = emptyList(),
                fallbackId = EInkFontCatalog.DEFAULT_READING_FONT_ID,
            ),
        )
        // User font (including custom MONO) renders its own name without weight/width suffixes
        val customMed = fakeUserFont("custom_med", "Custom Serif").copy(supportsMedium = true)
        assertEquals(
            "Custom Serif",
            formatFontSelectionSummary(
                selection = EInkFontSelection(fontId = "custom_med", weight = EInkFontWeight.MEDIUM, widthPercent = 85),
                userFonts = listOf(customMed),
                fallbackId = EInkFontCatalog.DEFAULT_READING_FONT_ID,
            ),
        )
        val customMono = fakeUserFont("custom_mono", "JetBrains Custom").copy(category = EInkFontCategory.MONO)
        assertEquals(
            "JetBrains Custom",
            formatFontSelectionSummary(
                selection = EInkFontSelection(fontId = "custom_mono", weight = EInkFontWeight.REGULAR),
                userFonts = listOf(customMono),
                fallbackId = EInkFontCatalog.DEFAULT_READING_FONT_ID,
            ),
        )
    }

    @Test
    fun `computeFontPickerRowsPerPage fits 9 serif fonts on 1 page when 360dp available and paginates at 240dp`() {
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
                    )
                    assertTrue(
                        "Rows ($rowsPerPage * $rowHeight) must fit within $usableAbovePager at scale=$fontScale, h=$availableHeightDp",
                        rowsPerPage * rowHeight <= usableAbovePager + 0.01f,
                    )
                }
            }
        }
    }

    @Test
    fun `scaled row heights and axis min heights scale cleanly with fontScale`() {
        assertEquals(32f, computeScaledFontPickerRowHeightDp(32f, 1.0f), 0.001f)
        assertEquals(38f, computeScaledFontPickerRowHeightDp(38f, 1.0f), 0.001f)
        assertEquals(41f, computeScaledFontPickerRowHeightDp(34f, 1.5f), 0.001f)
        assertEquals(52f, computeScaledFontPickerRowHeightDp(34f, 2.0f), 0.001f)
        assertEquals(34f, computeScaledFontPickerRowHeightDp(34f, Float.NaN), 0.001f)

        assertEquals(32f, computeAxisControlMinHeightDp(32f, 1.0f), 0.001f)
        assertEquals(42f, computeAxisControlMinHeightDp(32f, 1.4f), 0.001f)
        assertEquals(56f, computeAxisControlMinHeightDp(32f, 2.0f), 0.001f)
        assertEquals(32f, computeAxisControlMinHeightDp(32f, Float.NaN), 0.001f)

        assertEquals(
            listOf(EInkFontWeight.REGULAR, EInkFontWeight.MEDIUM, EInkFontWeight.SEMIBOLD),
            availableCompactFontWeights(EInkFontCatalog.findById("roboto")!!),
        )
        assertEquals(
            listOf(EInkFontWeight.REGULAR, EInkFontWeight.MEDIUM),
            availableCompactFontWeights(EInkFontCatalog.findById("system_sans")!!),
        )
        assertEquals(
            listOf(EInkFontWeight.REGULAR),
            availableCompactFontWeights(EInkFontCatalog.findById("pt_serif")!!),
        )
        assertEquals(
            listOf(EInkFontWeight.REGULAR, EInkFontWeight.SEMIBOLD),
            availableCompactFontWeights(fakeUserFont("semi_only").copy(supportsSemiBold = true)),
        )
    }

    @Test
    fun `computeCompactPagedFontListHeightDp wraps content without exceeding viewport`() {
        val pagerReserveDp = computePagerBarReserveDp(1.0f)
        // Kompakt (~185dp list viewport): 4 rows/page at 34dp = 136dp (<= 185 - 47 = 138dp)
        assertEquals(
            136f,
            computeCompactPagedFontListHeightDp(
                availableHeightDp = 185f,
                pagerReserveDp = pagerReserveDp,
                rowsPerPage = 4,
                rowHeightDp = 34f,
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
            )
            assertTrue(
                "List height $h must fit within $availableHeightDp - $pagerReserveDp",
                h <= (availableHeightDp - pagerReserveDp).coerceAtLeast(0f) + 0.001f,
            )
            assertTrue(h >= 0f)
        }
    }

    @Test
    fun `EInkUiFontScale normalizes, steps, formats, and persists safely`() {
        assertEquals(85, EInkUiFontScale.normalizePercent(50))
        assertEquals(85, EInkUiFontScale.normalizePercent(85))
        assertEquals(85, EInkUiFontScale.normalizePercent(87))
        assertEquals(90, EInkUiFontScale.normalizePercent(88))
        assertEquals(100, EInkUiFontScale.normalizePercent(100))
        assertEquals(120, EInkUiFontScale.normalizePercent(118))
        assertEquals(140, EInkUiFontScale.normalizePercent(140))
        assertEquals(140, EInkUiFontScale.normalizePercent(220))

        assertEquals(85, EInkUiFontScale.stepPercent(85, -1))
        assertEquals(90, EInkUiFontScale.stepPercent(85, 1))
        assertEquals(105, EInkUiFontScale.stepPercent(100, 1))
        assertEquals(95, EInkUiFontScale.stepPercent(100, -1))
        assertEquals(140, EInkUiFontScale.stepPercent(140, 1))
        assertEquals(135, EInkUiFontScale.stepPercent(140, -1))

        assertEquals(0.85f, EInkUiFontScale.percentToScale(85), 0.0001f)
        assertEquals(1.0f, EInkUiFontScale.percentToScale(100), 0.0001f)
        assertEquals(1.4f, EInkUiFontScale.percentToScale(140), 0.0001f)
        assertEquals("100%", EInkUiFontScale.formatPercent(100))
        assertEquals("120%", EInkUiFontScale.formatPercent(122))

        val prefs = EphemeralMemorySharedPreferences()
        assertEquals(EInkUiFontScale.DEFAULT_PERCENT, readUiFontScalePercentFromPrefs(prefs))

        writeUiFontScalePercentToPrefs(prefs, 123)
        assertEquals(125, prefs.getInt(EInkUiFontScale.KEY_UI_FONT_SCALE_PERCENT, -1))
        assertEquals(125, readUiFontScalePercentFromPrefs(prefs))

        prefs.edit().putInt(EInkUiFontScale.KEY_UI_FONT_SCALE_PERCENT, 999).apply()
        assertEquals(140, readUiFontScalePercentFromPrefs(prefs))

        prefs.edit().putString(EInkUiFontScale.KEY_UI_FONT_SCALE_PERCENT, "invalid").apply()
        assertEquals(EInkUiFontScale.DEFAULT_PERCENT, readUiFontScalePercentFromPrefs(prefs))
    }

    @Test
    fun `formatUiFontSelectionSummary returns font displayName only without scale weight or width suffixes`() {
        assertEquals(
            "Lato",
            formatUiFontSelectionSummary(
                selection = EInkFontSelection("lato", EInkFontWeight.REGULAR),
                uiFontScalePercent = 100,
            ),
        )
        assertEquals(
            "Jost",
            formatUiFontSelectionSummary(
                selection = EInkFontSelection("jost", EInkFontWeight.MEDIUM),
                uiFontScalePercent = 100,
            ),
        )
        assertEquals(
            "Jost",
            formatUiFontSelectionSummary(
                selection = EInkFontSelection("jost", EInkFontWeight.MEDIUM),
                uiFontScalePercent = 120,
            ),
        )
        assertEquals(
            "Roboto",
            formatUiFontSelectionSummary(
                selection = EInkFontSelection("roboto", EInkFontWeight.REGULAR, widthPercent = 80),
                uiFontScalePercent = 120,
            ),
        )
        assertEquals(
            "System Sans",
            formatUiFontSelectionSummary(
                selection = EInkFontSelection("system_sans", EInkFontWeight.MEDIUM),
                uiFontScalePercent = 120,
            ),
        )
        assertEquals(
            "Lato",
            formatUiFontSelectionSummary(
                selection = EInkFontSelection("missing_font", EInkFontWeight.REGULAR),
                uiFontScalePercent = 85,
            ),
        )
        assertEquals(
            "Lato",
            formatUiFontSelectionSummary(
                selection = EInkFontSelection("system_mono", EInkFontWeight.REGULAR),
                uiFontScalePercent = 115,
            ),
        )
    }

    @Test
    fun `axis control max width and inline label threshold scale cleanly across viewports`() {
        assertEquals(152f, computeFontPickerAxisControlMaxWidthDp(0.85f), 0.001f)
        assertEquals(152f, computeFontPickerAxisControlMaxWidthDp(1.0f), 0.001f)
        assertEquals(168f, computeFontPickerAxisControlMaxWidthDp(1.1f), 0.001f)
        assertEquals(172f, computeFontPickerAxisControlMaxWidthDp(1.4f), 0.001f)
        assertEquals(172f, computeFontPickerAxisControlMaxWidthDp(2.0f), 0.001f)
        assertEquals(152f, computeFontPickerAxisControlMaxWidthDp(Float.NaN), 0.001f)

        assertFalse(shouldUseInlineAxisLabels(availableWidthDp = 320f, fontScale = 1.0f))
        assertFalse(shouldUseInlineAxisLabels(availableWidthDp = 412f, fontScale = 1.0f))
        assertFalse(shouldUseInlineAxisLabels(availableWidthDp = 479f, fontScale = 1.0f))
        assertTrue(shouldUseInlineAxisLabels(availableWidthDp = 480f, fontScale = 1.0f))
        assertTrue(shouldUseInlineAxisLabels(availableWidthDp = 600f, fontScale = 1.0f))
        // At 140% scale, threshold scales up to ceil(480 * 1.25) = 600dp
        assertFalse(shouldUseInlineAxisLabels(availableWidthDp = 480f, fontScale = 1.4f))
        assertFalse(shouldUseInlineAxisLabels(availableWidthDp = 599f, fontScale = 1.4f))
        assertTrue(shouldUseInlineAxisLabels(availableWidthDp = 600f, fontScale = 1.4f))
        assertFalse(shouldUseInlineAxisLabels(availableWidthDp = Float.NaN, fontScale = 1.0f))
        assertTrue(shouldUseInlineAxisLabels(availableWidthDp = 480f, fontScale = Float.NaN))
    }
}
