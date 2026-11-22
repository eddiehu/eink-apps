package com.epod.eink.ui.components

import org.junit.Assert.assertEquals
import org.junit.Test

class EInkPaginationTest {

    private data class FakeRow(val id: Int, val heightPx: Int)

    @Test
    fun `paginateItemsByHeight packs variable-height items and honors stopAfterPages`() {
        val rows = listOf(
            FakeRow(1, 75),
            FakeRow(2, 95),
            FakeRow(3, 75),
            FakeRow(4, 75),
            FakeRow(5, 75),
            FakeRow(6, 95),
            FakeRow(7, 75),
            FakeRow(8, 240),
            FakeRow(9, 250),
        )

        val pages = paginateItemsByHeight(
            items = rows,
            availableHeightPx = 415,
        ) { it.heightPx }

        assertEquals(3, pages.size)
        assertEquals(listOf(1, 2, 3, 4, 5), pages[0].map { it.id })
        assertEquals(listOf(6, 7, 8), pages[1].map { it.id })
        assertEquals(listOf(9), pages[2].map { it.id })

        var measuredCount = 0
        val earlyPages = paginateItemsByHeight(
            items = rows,
            availableHeightPx = 415,
            stopAfterPages = 2,
        ) {
            measuredCount++
            it.heightPx
        }
        assertEquals(2, earlyPages.size)
        assertEquals(6, measuredCount)

        assertEquals(
            listOf(emptyList<FakeRow>()),
            paginateItemsByHeight<FakeRow>(emptyList(), 415) { it.heightPx },
        )

        val oversized = paginateItemsByHeight(
            items = listOf(FakeRow(1, 120), FakeRow(2, 120)),
            availableHeightPx = 60,
        ) { it.heightPx }
        assertEquals(listOf(listOf(1), listOf(2)), oversized.map { p -> p.map { it.id } })
    }
}
