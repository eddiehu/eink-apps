package com.epod.reader.engine

import com.epod.reader.data.MarginPreset
import com.epod.reader.data.ReaderFontFamily
import com.epod.reader.data.ReaderFormatting
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class PageLayoutEngineTest {

    private val engine = PageLayoutEngine(DeterministicTestMeasurer())

    @Test
    fun paginate_slicesCleanlyRoundTripsProgressAndPreservesReflowAnchor() {
        val paragraphs = (1..24).map { idx ->
            DocBlock.Paragraph(
                RichText.plain(
                    "Section $idx sentence alpha beta gamma delta epsilon zeta eta theta iota kappa lambda mu nu xi omicron pi rho sigma tau upsilon phi chi psi omega.",
                ),
            )
        }
        val blocks = buildList {
            add(DocBlock.Heading(1, RichText.plain("Chapter One")))
            addAll(paragraphs.subList(0, 12))
            add(DocBlock.Heading(1, RichText.plain("Chapter Two")))
            addAll(paragraphs.subList(12, 24))
        }
        val toc = listOf(
            TocEntry("Chapter One", blockIndex = 0, charOffset = 0, depth = 0),
            TocEntry("Chapter Two", blockIndex = 13, charOffset = 0, depth = 0),
        )
        val doc = ParsedDocument.create(
            docId = "reflow_doc",
            title = "Reflow Spec",
            author = "Author",
            blocks = blocks,
            toc = toc,
        )

        val baseFormat = ReaderFormatting(
            fontFamily = ReaderFontFamily.SERIF,
            fontSizeSp = 18,
            lineHeightMultiplier = 1.45f,
            marginPreset = MarginPreset.MEDIUM,
            justified = true,
        )
        val footerReservePx = 72
        val paginated = engine.paginate(
            doc = doc,
            viewportWidthPx = 480,
            viewportHeightPx = 768,
            formatting = baseFormat,
            density = 1.5f,
            scaledDensity = 1.5f,
            finalPageFooterReservePx = footerReservePx,
        )

        assertTrue("Expected multi-page layout", paginated.pageCount >= 4)

        // Verify LRU cache hit returns exact instance
        val cachedHit = engine.paginate(
            doc = doc,
            viewportWidthPx = 480,
            viewportHeightPx = 768,
            formatting = baseFormat,
            density = 1.5f,
            scaledDensity = 1.5f,
            finalPageFooterReservePx = footerReservePx,
        )
        assertSame(paginated, cachedHit)

        // Verify monotonic page offsets, active chapter titles, and exact progress round-trip
        assertEquals(0, paginated.pageIndexForProgress(0f))
        assertEquals(paginated.pages.lastIndex, paginated.pageIndexForProgress(1f))

        for (pIdx in paginated.pages.indices) {
            val page = paginated.pages[pIdx]
            assertEquals(pIdx == paginated.pages.lastIndex, page.isFinalPage)
            if (pIdx > 0) {
                assertTrue(page.startCharOffset >= paginated.pages[pIdx - 1].startCharOffset)
            }
            val progress = paginated.progressForPage(pIdx)
            if (page.isFinalPage) {
                assertEquals(1f, progress, 0.0001f)
            } else {
                assertTrue(progress in 0f..0.999f)
            }
            assertEquals(
                "Round-trip failed at page $pIdx (progress=$progress)",
                pIdx,
                paginated.pageIndexForProgress(progress),
            )
        }

        // Verify final page reserves room for inline [Archive Article] / [Mark Finished] button
        val vPadPx = (baseFormat.marginPreset.verticalDp * 1.5f).toInt()
        val maxAllowedFinalBottom = 768 - vPadPx - footerReservePx
        assertTrue(
            "Final page contentBottomPx (${paginated.pages.last().contentBottomPx}) exceeded $maxAllowedFinalBottom",
            paginated.pages.last().contentBottomPx <= maxAllowedFinalBottom,
        )

        // Verify TOC chapter resolution transitions from Chapter One to Chapter Two
        assertEquals("Chapter One", paginated.pages.first().activeChapterTitle)
        assertEquals("Chapter Two", paginated.pages.last().activeChapterTitle)

        // Reflow to 24sp + LARGE margins while anchored on Chapter Two's global char offset
        val chapterTwoChar = doc.globalCharOffset(13, 0)
        val pageInSmallFont = paginated.pageIndexForCharOffset(chapterTwoChar)
        assertTrue(
            paginated.pages[pageInSmallFont].items
                .filterIsInstance<PageSlice.TextSlice>()
                .any { it.plainTextSlice.contains("Chapter Two") },
        )

        val largeFormat = baseFormat.copy(fontSizeSp = 24, marginPreset = MarginPreset.LARGE)
        val reflowed = engine.paginate(
            doc = doc,
            viewportWidthPx = 480,
            viewportHeightPx = 768,
            formatting = largeFormat,
            density = 1.5f,
            scaledDensity = 1.5f,
            finalPageFooterReservePx = footerReservePx,
        )
        assertFalse(reflowed === paginated)
        assertTrue(reflowed.pageCount > paginated.pageCount)

        val pageInLargeFont = reflowed.pageIndexForCharOffset(chapterTwoChar)
        assertTrue(
            reflowed.pages[pageInLargeFont].items
                .filterIsInstance<PageSlice.TextSlice>()
                .any { it.plainTextSlice.contains("Chapter Two") },
        )
    }
}
