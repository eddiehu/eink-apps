package com.epod.reader.engine

import com.epod.reader.testutil.DeterministicTestMeasurer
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

    @Test
    fun rebalanceFinalPageForFooter_splitsFourSlicesIntoTwoPagesSlicesPlainTextAndHandlesTallImage() {
        val fmt = ReaderFormatting(
            fontFamily = ReaderFontFamily.SERIF,
            fontSizeSp = 18,
            lineHeightMultiplier = 1.4f,
            marginPreset = MarginPreset.SMALL,
            justified = false,
        )
        // 1. Four short paragraphs that fit on 1 full page without footer reserve, but overflow footer reserve:
        //    must split into [s0, s1, s2] + [s3] (exact 2 pages, never 3 pages stranding s0!)
        val fourBlocks = (0..3).map { idx ->
            DocBlock.Paragraph(
                RichText.plain("Block $idx text that wraps across two or three lines comfortably inside viewport."),
            )
        }
        val fourSliceDoc = ParsedDocument.create("four_slice", "Four", null, fourBlocks)
        val noFooter = engine.paginate(fourSliceDoc, 320, 390, fmt, finalPageFooterReservePx = 0)
        assertEquals(1, noFooter.pageCount)
        assertEquals(4, noFooter.pages[0].items.size)

        val rebalanced = engine.paginate(fourSliceDoc, 320, 390, fmt, finalPageFooterReservePx = 140)
        assertEquals("Expected exact 2-page split rather than 3-page s0 strand", 2, rebalanced.pageCount)
        assertEquals(3, rebalanced.pages[0].items.size)
        assertEquals(1, rebalanced.pages[1].items.size)
        val maxFinalBottom = 390 - fmt.marginPreset.verticalDp - 140
        assertTrue(rebalanced.pages[1].contentBottomPx <= maxFinalBottom)

        // 2. Single multi-line paragraph overflowing footer reserve must slice plainTextSlice per page
        val singleLong = ParsedDocument.create(
            "single_long",
            "Single",
            null,
            listOf(
                DocBlock.Paragraph(
                    RichText.plain(
                        (1..20).joinToString(" ") { "LineToken$it" },
                    ),
                ),
            ),
        )
        val fullSingle = engine.paginate(singleLong, 320, 300, fmt, finalPageFooterReservePx = 0)
        assertEquals(1, fullSingle.pageCount)
        val splitSingle = engine.paginate(singleLong, 320, 300, fmt, finalPageFooterReservePx = 110)
        assertEquals(2, splitSingle.pageCount)
        val headText = (splitSingle.pages[0].items.single() as PageSlice.TextSlice).plainTextSlice
        val tailText = (splitSingle.pages[1].items.single() as PageSlice.TextSlice).plainTextSlice
        assertTrue(headText.contains("LineToken1"))
        assertFalse(headText.contains("LineToken20"))
        assertTrue(tailText.contains("LineToken20"))
        assertFalse(tailText.contains("LineToken1 "))

        // 3. Tall image exceeding maxFinalBottomPx appends 1 clean completion footerPage (2 pages total)
        val imgDoc = ParsedDocument.create(
            "tall_img",
            "Img",
            null,
            listOf(DocBlock.ImageBlock(src = "fig.png", intrinsicWidth = 400, intrinsicHeight = 700)),
        )
        val imgPaginated = engine.paginate(imgDoc, 320, 340, fmt, finalPageFooterReservePx = 120)
        assertEquals(2, imgPaginated.pageCount)
        assertEquals(1, imgPaginated.pages[0].items.size)
        assertTrue(imgPaginated.pages[1].items.isEmpty())
        assertTrue(imgPaginated.pages[1].isFinalPage)
    }

    @Test
    fun lruCache_enforcesCharacterBudgetKeepsAtLeastOneEntryAndEvictsExceptActiveDoc() {
        var measureCalls = 0
        val countingMeasurer = object : ParagraphMeasurer {
            private val delegate = DeterministicTestMeasurer()
            override fun measure(request: MeasureRequest): MeasuredParagraph {
                measureCalls++
                return delegate.measure(request)
            }
        }
        val boundedEngine = PageLayoutEngine(
            measurer = countingMeasurer,
            maxCachedLayouts = 8,
            maxCachedChars = 500,
        )
        val fmt = ReaderFormatting()

        // Single 800-char doc (> maxCachedChars=500) must still be retained when it's the sole entry
        val bigDocA = ParsedDocument.create("big_a", "A", null, listOf(DocBlock.Paragraph(RichText.plain("a".repeat(800)))))
        val bigDocB = ParsedDocument.create("big_b", "B", null, listOf(DocBlock.Paragraph(RichText.plain("b".repeat(800)))))

        val layoutA1 = boundedEngine.paginate(bigDocA, 480, 800, fmt)
        val callsAfterA1 = measureCalls
        val layoutA2 = boundedEngine.paginate(bigDocA, 480, 800, fmt)
        assertSame(layoutA1, layoutA2)
        assertEquals(callsAfterA1, measureCalls)

        // Paginating big_b pushes total chars to 1600 > 500 -> evicts big_a while keeping big_b
        val layoutB1 = boundedEngine.paginate(bigDocB, 480, 800, fmt)
        val callsAfterB1 = measureCalls
        assertSame(layoutB1, boundedEngine.paginate(bigDocB, 480, 800, fmt))
        assertEquals(callsAfterB1, measureCalls)

        val recomputedA = boundedEngine.paginate(bigDocA, 480, 800, fmt)
        assertFalse(recomputedA === layoutA1)

        // evictExcept retains matching docId and evicts others
        val smallEngine = PageLayoutEngine(countingMeasurer, maxCachedLayouts = 8, maxCachedChars = 10_000)
        val small1 = ParsedDocument.create("s1", "S1", null, listOf(DocBlock.Paragraph(RichText.plain("hello"))))
        val small2 = ParsedDocument.create("s2", "S2", null, listOf(DocBlock.Paragraph(RichText.plain("world"))))
        val s1Cached = smallEngine.paginate(small1, 480, 800, fmt)
        val s2Cached = smallEngine.paginate(small2, 480, 800, fmt)
        smallEngine.evictExcept("s2")
        assertSame(s2Cached, smallEngine.paginate(small2, 480, 800, fmt))
        assertFalse(s1Cached === smallEngine.paginate(small1, 480, 800, fmt))
    }
}
