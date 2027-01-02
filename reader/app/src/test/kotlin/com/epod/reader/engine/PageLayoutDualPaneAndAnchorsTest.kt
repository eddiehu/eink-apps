package com.epod.reader.engine

import android.graphics.Typeface
import android.text.Spanned
import android.text.TextPaint
import android.text.style.StrikethroughSpan
import android.text.style.SubscriptSpan
import android.text.style.SuperscriptSpan
import android.text.style.UnderlineSpan
import com.epod.eink.ui.font.EInkFontCatalog
import com.epod.eink.ui.font.EInkFontCategory
import com.epod.eink.ui.font.EInkFontFamily
import com.epod.eink.ui.font.EInkFontSource
import com.epod.eink.ui.font.EInkFontWeight
import com.epod.reader.data.db.DocumentKinds
import com.epod.reader.data.db.DocumentLocations
import com.epod.reader.data.db.ReaderDocumentEntity
import com.epod.reader.testutil.DeterministicTestMeasurer
import com.epod.reader.testutil.FixedMeasuredParagraph
import com.epod.reader.testutil.FixedNewlineParagraphMeasurer
import com.epod.reader.testutil.RecordingParagraphMeasurer
import com.epod.reader.testutil.ScriptedParagraphMeasurer
import com.epod.reader.ui.components.EInkFormatters
import java.io.File
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.roundToInt
import com.epod.reader.engine.layout.PageLayoutEngine
import com.epod.reader.engine.model.DisplayConfigBucket
import com.epod.reader.engine.model.DisplayCutoutInsets
import com.epod.reader.engine.model.DocBlock
import com.epod.reader.engine.model.MarginPreset
import com.epod.reader.engine.model.PageSlice
import com.epod.reader.engine.model.PaginatedDocument
import com.epod.reader.engine.model.ParsedDocument
import com.epod.reader.engine.model.ReaderFontFamily
import com.epod.reader.engine.model.ReaderFooterMetricMode
import com.epod.reader.engine.model.ReaderFormatting
import com.epod.reader.engine.model.RenderedPage
import com.epod.reader.engine.model.RichText
import com.epod.reader.engine.model.TocEntry


class PageLayoutDualPaneAndAnchorsTest {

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
            horizontalMarginDp = MarginPreset.MEDIUM.horizontalDp,
            verticalMarginDp = MarginPreset.MEDIUM.verticalDp,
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
        val vPadPx = (baseFormat.verticalMarginDp * 1.5f).toInt()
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

        val largeFormat = baseFormat.copy(
            fontSizeSp = 24,
            horizontalMarginDp = MarginPreset.LARGE.horizontalDp,
            verticalMarginDp = MarginPreset.LARGE.verticalDp,
        )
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
            horizontalMarginDp = MarginPreset.SMALL.horizontalDp,
            verticalMarginDp = MarginPreset.SMALL.verticalDp,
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
        val maxFinalBottom = 390 - fmt.verticalMarginDp - 140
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
        val countingMeasurer = RecordingParagraphMeasurer()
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
        val callsAfterA1 = countingMeasurer.callCount
        val layoutA2 = boundedEngine.paginate(bigDocA, 480, 800, fmt)
        assertSame(layoutA1, layoutA2)
        assertEquals(callsAfterA1, countingMeasurer.callCount)

        // Paginating big_b pushes total chars to 1600 > 500 -> evicts big_a while keeping big_b
        val layoutB1 = boundedEngine.paginate(bigDocB, 480, 800, fmt)
        val callsAfterB1 = countingMeasurer.callCount
        assertSame(layoutB1, boundedEngine.paginate(bigDocB, 480, 800, fmt))
        assertEquals(callsAfterB1, countingMeasurer.callCount)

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

        // maxCachedLayouts eviction even when char budget is ample
        val entryLimitedEngine = PageLayoutEngine(countingMeasurer, maxCachedLayouts = 2, maxCachedChars = 100_000)
        val d1 = ParsedDocument.create("d1", "D1", null, listOf(DocBlock.Paragraph(RichText.plain("one"))))
        val d2 = ParsedDocument.create("d2", "D2", null, listOf(DocBlock.Paragraph(RichText.plain("two"))))
        val d3 = ParsedDocument.create("d3", "D3", null, listOf(DocBlock.Paragraph(RichText.plain("three"))))
        val l1 = entryLimitedEngine.paginate(d1, 480, 800, fmt)
        entryLimitedEngine.paginate(d2, 480, 800, fmt)
        entryLimitedEngine.paginate(d3, 480, 800, fmt)
        assertFalse(l1 === entryLimitedEngine.paginate(d1, 480, 800, fmt))
    }

    @Test
    fun paginate_pageBreakStartsNewChapterPageAndComputesChapterAndBookMetrics() {
        val engine = PageLayoutEngine(DeterministicTestMeasurer())
        val blocks = listOf(
            DocBlock.Heading(1, RichText.plain("Chapter One")),
            DocBlock.Paragraph(RichText.plain("Short intro paragraph on chapter one.")),
            DocBlock.PageBreak,
            DocBlock.Heading(1, RichText.plain("Chapter Two")),
            DocBlock.Paragraph(RichText.plain("Short body paragraph on chapter two.")),
        )
        val toc = listOf(
            TocEntry(title = "Chapter One", blockIndex = 0, charOffset = 0),
            TocEntry(title = "Chapter Two", blockIndex = 3, charOffset = 0),
        )
        val doc = ParsedDocument.create("book_pb", "Book", "Author", blocks, toc)
        val paginated = engine.paginate(
            doc = doc,
            viewportWidthPx = 400,
            viewportHeightPx = 800,
            formatting = ReaderFormatting(),
            finalPageFooterReservePx = 0,
        )

        // Even on a tall 800px viewport, PageBreak forces Chapter Two onto page 1
        assertEquals(2, paginated.pageCount)
        assertEquals(listOf(0, 1), paginated.chapterStartPages)
        assertEquals(1 to 1, paginated.chapterPagePosition(0))
        assertEquals(1 to 1, paginated.chapterPagePosition(1))
        assertTrue(paginated.remainingCharsInChapter(0) < paginated.remainingCharsInBook(0))

        val bookEntity = ReaderDocumentEntity(
            id = "book_pb",
            kind = DocumentKinds.BOOK,
            location = DocumentLocations.LATER,
            title = "Book",
        )
        val articleEntity = bookEntity.copy(kind = DocumentKinds.ARTICLE)

        assertEquals(
            "1/2 in book",
            EInkFormatters.formatReaderFooterRightLabel(
                doc = bookEntity,
                paginated = paginated,
                pageIndex = 0,
                mode = ReaderFooterMetricMode.PAGES_LEFT_IN_BOOK,
            ),
        )
        val bookTimeLeft = EInkFormatters.formatReaderFooterRightLabel(
            doc = bookEntity,
            paginated = paginated,
            pageIndex = 0,
            mode = ReaderFooterMetricMode.TIME_LEFT_IN_BOOK,
        )
        assertTrue(bookTimeLeft.endsWith(" in book"))
        assertFalse(bookTimeLeft.contains("%"))
        assertEquals(
            "1/1 in chapter",
            EInkFormatters.formatReaderFooterRightLabel(
                doc = bookEntity,
                paginated = paginated,
                pageIndex = 0,
                mode = ReaderFooterMetricMode.PAGES_LEFT_IN_CHAPTER,
            ),
        )
        val chapterTimeLeft = EInkFormatters.formatReaderFooterRightLabel(
            doc = bookEntity,
            paginated = paginated,
            pageIndex = 0,
            mode = ReaderFooterMetricMode.TIME_LEFT_IN_CHAPTER,
        )
        assertTrue(chapterTimeLeft.endsWith(" in chapter"))
        assertFalse(chapterTimeLeft.contains("%"))
        assertEquals(
            "page 2 / 2 · 100%",
            EInkFormatters.formatReaderFooterRightLabel(
                doc = articleEntity,
                paginated = paginated,
                pageIndex = 1,
                mode = ReaderFooterMetricMode.PAGES_LEFT_IN_BOOK,
            ),
        )

        // Verify 4-way book footer mode rotation
        var mode = ReaderFooterMetricMode.PAGES_LEFT_IN_BOOK
        mode = mode.next(isBook = true)
        assertEquals(ReaderFooterMetricMode.TIME_LEFT_IN_BOOK, mode)
        mode = mode.next(isBook = true)
        assertEquals(ReaderFooterMetricMode.PAGES_LEFT_IN_CHAPTER, mode)
        mode = mode.next(isBook = true)
        assertEquals(ReaderFooterMetricMode.TIME_LEFT_IN_CHAPTER, mode)
        mode = mode.next(isBook = true)
        assertEquals(ReaderFooterMetricMode.PAGES_LEFT_IN_BOOK, mode)
    }

    @Test
    fun paginate_symmetricCutoutFloorAbsorbsWithoutDoublePadding() {
        val doc = ParsedDocument.create(
            docId = "cutout_doc",
            title = "Cutout Test",
            author = null,
            blocks = listOf(DocBlock.Paragraph(RichText.plain("Hello cutout world."))),
        )
        val density = 2f
        val smallMargins = ReaderFormatting(
            horizontalMarginDp = 12, // 24px
            verticalMarginDp = 10,   // 20px
        )
        // Asymmetric cutout: left = 60px, right = 0px, top = 50px, bottom = 0px
        val cutout = DisplayCutoutInsets(leftPx = 60, topPx = 50, rightPx = 0, bottomPx = 0)
        val withCutout = engine.paginate(
            doc = doc,
            viewportWidthPx = 800,
            viewportHeightPx = 1200,
            formatting = smallMargins,
            density = density,
            cutoutInsets = cutout,
        )
        // Expected floor: symmetric H = 60 + 4*2 = 68px; per-edge V = top 50 + 4*2 = 58px, bottom user 20px
        assertEquals(68, withCutout.layoutMetrics.outerHorizontalMarginPx)
        assertEquals(58, withCutout.layoutMetrics.outerVerticalMarginPx)
        assertEquals(20, withCutout.layoutMetrics.outerBottomMarginPx)
        val slice = withCutout.pages[0].items.filterIsInstance<PageSlice.TextSlice>().first()
        assertEquals(68, slice.xPx)
        assertEquals(58, slice.yPx)
        assertEquals(800 - 2 * 68, slice.widthPx)

        // Multi-line page with top cutout reclaims bottom space down to viewportHeight - userBottomMargin
        val longDoc = ParsedDocument.create(
            docId = "cutout_long_doc",
            title = "Cutout Long Test",
            author = null,
            blocks = List(40) { idx ->
                DocBlock.Paragraph(
                    RichText.plain("Line $idx alpha beta gamma delta epsilon zeta eta theta iota kappa."),
                )
            },
        )
        val topCutoutOnly = DisplayCutoutInsets(leftPx = 0, topPx = 100, rightPx = 0, bottomPx = 0)
        val longPaginated = engine.paginate(
            doc = longDoc,
            viewportWidthPx = 800,
            viewportHeightPx = 1200,
            formatting = smallMargins,
            density = density,
            cutoutInsets = topCutoutOnly,
        )
        assertEquals(108, longPaginated.layoutMetrics.outerVerticalMarginPx)
        assertEquals(20, longPaginated.layoutMetrics.outerBottomMarginPx)
        assertTrue(longPaginated.pageCount >= 2)
        // Content extends well past the old mirrored limit (1200 - 108 = 1092) while staying within 1200 - 20 = 1180
        assertTrue(
            "Expected first page contentBottomPx (${longPaginated.pages[0].contentBottomPx}) > 1092",
            longPaginated.pages[0].contentBottomPx > 1200 - 108,
        )
        assertTrue(
            "Expected first page contentBottomPx (${longPaginated.pages[0].contentBottomPx}) <= 1180",
            longPaginated.pages[0].contentBottomPx <= 1200 - 20,
        )

        // Bottom cutout (e.g. upside-down portrait) pads only the bottom edge, not the top
        val bottomCutoutOnly = DisplayCutoutInsets(leftPx = 0, topPx = 0, rightPx = 0, bottomPx = 44)
        val withBottomCutout = engine.paginate(
            doc = doc,
            viewportWidthPx = 800,
            viewportHeightPx = 1200,
            formatting = smallMargins,
            density = density,
            cutoutInsets = bottomCutoutOnly,
        )
        assertEquals(20, withBottomCutout.layoutMetrics.outerVerticalMarginPx)
        assertEquals(52, withBottomCutout.layoutMetrics.outerBottomMarginPx)

        // When user margin ALREADY exceeds cutout floor, no double-padding occurs
        val largeMargins = ReaderFormatting(
            horizontalMarginDp = 60, // 120px > 68px
            verticalMarginDp = 40,   // 80px > 58px
        )
        val absorbed = engine.paginate(
            doc = doc,
            viewportWidthPx = 800,
            viewportHeightPx = 1200,
            formatting = largeMargins,
            density = density,
            cutoutInsets = cutout,
        )
        assertEquals(120, absorbed.layoutMetrics.outerHorizontalMarginPx)
        assertEquals(80, absorbed.layoutMetrics.outerVerticalMarginPx)
        assertEquals(80, absorbed.layoutMetrics.outerBottomMarginPx)
        val absorbedSlice = absorbed.pages[0].items.filterIsInstance<PageSlice.TextSlice>().first()
        assertEquals(120, absorbedSlice.xPx)
        assertEquals(80, absorbedSlice.yPx)
        assertEquals(800 - 2 * 120, absorbedSlice.widthPx)
    }

    @Test
    fun paginate_dualPaneColumnGeometryAndCacheKey() {
        val doc = ParsedDocument.create(
            docId = "dual_pane_doc",
            title = "Dual Pane",
            author = null,
            blocks = (1..20).map { idx ->
                DocBlock.Paragraph(
                    RichText.plain(
                        "Paragraph $idx alpha beta gamma delta epsilon zeta eta theta iota kappa lambda mu.",
                    ),
                )
            },
        )
        val fmt = ReaderFormatting.defaultsFor(DisplayConfigBucket.EXPANDED_LANDSCAPE)
        val density = 2f
        val viewportW = 1680 // 840dp
        val viewportH = 1340 // 670dp

        val dual = engine.paginate(
            doc = doc,
            viewportWidthPx = viewportW,
            viewportHeightPx = viewportH,
            formatting = fmt,
            density = density,
            dualPane = true,
        )
        val single = engine.paginate(
            doc = doc,
            viewportWidthPx = viewportW,
            viewportHeightPx = viewportH,
            formatting = fmt,
            density = density,
            dualPane = false,
        )

        assertTrue(dual.layoutMetrics.dualPane)
        assertFalse(single.layoutMetrics.dualPane)

        // hPad = 36*2 = 72px; gutter = max(32*2=64, 72*0.75=54) = 64px
        // paneWidth = (1680 - 144 - 64) / 2 = 736px
        assertEquals(72, dual.layoutMetrics.outerHorizontalMarginPx)
        assertEquals(48, dual.layoutMetrics.outerVerticalMarginPx)
        assertEquals(64, dual.layoutMetrics.centerGutterPx)
        assertEquals(736, dual.layoutMetrics.paneWidthPx)

        // Dual-pane slices are positioned relative to pane (contentLeftPx = 0)
        val dualSlice = dual.pages[0].items.filterIsInstance<PageSlice.TextSlice>().first()
        assertEquals(0, dualSlice.xPx)
        assertEquals(736, dualSlice.widthPx)
        assertEquals(48, dualSlice.yPx)

        // Single-pane has wider column and different cache entry
        val singleSlice = single.pages[0].items.filterIsInstance<PageSlice.TextSlice>().first()
        assertEquals(72, singleSlice.xPx)
        assertEquals(viewportW - 144, singleSlice.widthPx)
        assertTrue(dual.pageCount > single.pageCount)
    }

    @Test
    fun paginate_dualPaneWithNonZeroCutoutInsets_rebalancesFinalPageForFooterWithZeroContentLeftAndMonotonicOffsets() {
        val blocks = (1..24).map { idx ->
            DocBlock.Paragraph(
                RichText.plain(
                    "Dual pane footer paragraph $idx alpha beta gamma delta epsilon zeta eta theta iota kappa lambda.",
                ),
            )
        }
        val doc = ParsedDocument.create("dual_footer_cutout", "Dual Footer Cutout", null, blocks)
        val fmt = ReaderFormatting(
            fontSizeSp = 17,
            lineHeightMultiplier = 1.3f,
            horizontalMarginDp = 12,
            verticalMarginDp = 12,
            dualPane = true,
        )
        val cutout = DisplayCutoutInsets(leftPx = 60, topPx = 48, rightPx = 20, bottomPx = 12)
        val density = 2f
        val viewportW = 1680
        val viewportH = 900
        val footerReservePx = 140

        // Find a block count whose unreserved final page extends into the footer reserve zone
        var chosenDoc = doc
        var unreserved = engine.paginate(
            doc = chosenDoc,
            viewportWidthPx = viewportW,
            viewportHeightPx = viewportH,
            formatting = fmt,
            density = density,
            scaledDensity = density,
            finalPageFooterReservePx = 0,
            cutoutInsets = cutout,
            dualPane = true,
        )
        val contentBottomLimitPx = viewportH - unreserved.layoutMetrics.outerBottomMarginPx
        for (extraCount in 0..20) {
            val candidate = ParsedDocument.create(
                "dual_footer_$extraCount",
                "Dual Footer",
                null,
                blocks + (1..extraCount).map { i ->
                    DocBlock.Paragraph(RichText.plain("Extra trailing paragraph $i alpha beta gamma delta epsilon."))
                },
            )
            val probe = engine.paginate(
                doc = candidate,
                viewportWidthPx = viewportW,
                viewportHeightPx = viewportH,
                formatting = fmt,
                density = density,
                scaledDensity = density,
                finalPageFooterReservePx = 0,
                cutoutInsets = cutout,
                dualPane = true,
            )
            if (probe.pages.last().contentBottomPx > contentBottomLimitPx - footerReservePx) {
                chosenDoc = candidate
                unreserved = probe
                break
            }
        }
        assertTrue(unreserved.pages.last().contentBottomPx > contentBottomLimitPx - footerReservePx)

        val reserved = engine.paginate(
            doc = chosenDoc,
            viewportWidthPx = viewportW,
            viewportHeightPx = viewportH,
            formatting = fmt,
            density = density,
            scaledDensity = density,
            finalPageFooterReservePx = footerReservePx,
            cutoutInsets = cutout,
            dualPane = true,
        )

        assertTrue(reserved.layoutMetrics.dualPane)
        // Horizontal cutout floor is symmetric (60 + 8 = 68px); vertical is per-edge (top 48 + 8 = 56px, bottom max(24, 12 + 8) = 24px)
        assertEquals(68, reserved.layoutMetrics.outerHorizontalMarginPx)
        assertEquals(56, reserved.layoutMetrics.outerVerticalMarginPx)
        assertEquals(24, reserved.layoutMetrics.outerBottomMarginPx)

        val finalPage = reserved.pages.last()
        assertTrue(finalPage.isFinalPage)
        assertTrue(
            "Expected finalPage.contentBottomPx (${finalPage.contentBottomPx}) <= ${contentBottomLimitPx - footerReservePx}",
            finalPage.contentBottomPx <= contentBottomLimitPx - footerReservePx,
        )

        for (i in reserved.pages.indices) {
            val page = reserved.pages[i]
            assertTrue(page.startCharOffset <= page.endCharOffset)
            if (i > 0) {
                assertTrue(reserved.pages[i - 1].endCharOffset <= page.startCharOffset)
            }
            for (slice in page.items) {
                assertTrue(slice.xPx >= 0)
                assertTrue(slice.xPx + slice.widthPx <= reserved.layoutMetrics.paneWidthPx)
            }
        }
        assertEquals(0, reserved.pages.first().items.filterIsInstance<PageSlice.TextSlice>().first().xPx)
    }

    @Test
    fun `evictDocument removes all cached layouts for docId without touching other documents`() {
        val docA = ParsedDocument(
            docId = "doc-a",
            title = "Doc A",
            author = "Alice",
            blocks = listOf(DocBlock.Paragraph(text = RichText.plain("Content A"))),
            toc = emptyList(),
            totalChars = 9,
        )
        val docB = ParsedDocument(
            docId = "doc-b",
            title = "Doc B",
            author = "Bob",
            blocks = listOf(DocBlock.Paragraph(text = RichText.plain("Content B"))),
            toc = emptyList(),
            totalChars = 9,
        )
        val fmt = ReaderFormatting()
        val cachedA1 = engine.paginate(docA, 420, 700, fmt, finalPageFooterReservePx = 0)
        val cachedB1 = engine.paginate(docB, 420, 700, fmt, finalPageFooterReservePx = 0)
        assertSame(cachedA1, engine.paginate(docA, 420, 700, fmt, finalPageFooterReservePx = 0))

        engine.evictDocument("doc-a")
        val cachedA2 = engine.paginate(docA, 420, 700, fmt, finalPageFooterReservePx = 0)
        val cachedB2 = engine.paginate(docB, 420, 700, fmt, finalPageFooterReservePx = 0)
        assertFalse(cachedA1 === cachedA2)
        assertSame(cachedB1, cachedB2)
    }

    @Test
    fun progressForPage_usesStartCharOffset_supportsDualPaneSpreads_andSyncsFoldChapterStartToKompakt() {
        val engine = PageLayoutEngine(DeterministicTestMeasurer())
        fun makeParas(prefix: String, count: Int): List<DocBlock> = (1..count).map { idx ->
            DocBlock.Paragraph(
                RichText.plain(
                    "$prefix paragraph $idx alpha beta gamma delta epsilon zeta eta theta iota kappa lambda mu nu xi omicron pi rho sigma tau.",
                ),
            )
        }
        val ch1Paras = makeParas("Ch1", 12)
        val ch2Paras = makeParas("Ch2", 14)
        val ch3Paras = makeParas("Ch3", 10)
        val blocks = buildList {
            add(DocBlock.Heading(1, RichText.plain("Chapter One")))
            addAll(ch1Paras)
            add(DocBlock.PageBreak)
            add(DocBlock.Heading(1, RichText.plain("Chapter Two")))
            addAll(ch2Paras)
            add(DocBlock.PageBreak)
            add(DocBlock.Heading(1, RichText.plain("Chapter Three")))
            addAll(ch3Paras)
        }
        val ch2BlockIndex = 1 + ch1Paras.size + 1
        val ch3BlockIndex = ch2BlockIndex + 1 + ch2Paras.size + 1
        val toc = listOf(
            TocEntry("Chapter One", 0, 0),
            TocEntry("Chapter Two", ch2BlockIndex, 0),
            TocEntry("Chapter Three", ch3BlockIndex, 0),
        )
        val doc = ParsedDocument.create("sync_book", "Sync Book", "Author", blocks, toc)
        val fmt = ReaderFormatting()

        // 1. Start-of-page progress in single-pane
        val kompakt = engine.paginate(
            doc = doc,
            viewportWidthPx = 480,
            viewportHeightPx = 768,
            formatting = fmt,
            density = 1.5f,
            scaledDensity = 1.5f,
            finalPageFooterReservePx = 0,
            dualPane = false,
        )
        assertTrue("Expected >= 6 single-pane pages, got ${kompakt.pageCount}", kompakt.pageCount >= 6)
        assertEquals(0f, kompakt.progressForPage(0), 0.0001f)
        for (pIdx in 1 until kompakt.pages.lastIndex) {
            val expected = kompakt.pages[pIdx].startCharOffset.toFloat() / kompakt.totalChars.toFloat()
            assertEquals(expected, kompakt.progressForPage(pIdx), 0.0001f)
        }
        assertEquals(1f, kompakt.progressForPage(kompakt.pages.lastIndex), 0.0001f)

        // Single-page doc always returns 1f
        val singlePageDoc = ParsedDocument.create("single", "Single", null, listOf(DocBlock.Paragraph(RichText.plain("Short"))))
        val singlePaginated = engine.paginate(singlePageDoc, 480, 768, fmt, finalPageFooterReservePx = 0)
        assertEquals(1, singlePaginated.pageCount)
        assertEquals(1f, singlePaginated.progressForPage(0), 0.0001f)
        assertEquals(1f, singlePaginated.progressForPage(0, dualPane = true), 0.0001f)

        // 2. Dual-pane progressForPage for start spread, middle spread, and final spread (even & odd)
        fun fakePages(count: Int, charsPerPage: Int = 100): PaginatedDocument {
            val pages = List(count) { idx ->
                RenderedPage(
                    pageIndex = idx,
                    items = emptyList(),
                    startCharOffset = idx * charsPerPage,
                    endCharOffset = (idx + 1) * charsPerPage,
                    activeChapterTitle = null,
                    isFinalPage = idx == count - 1,
                    contentBottomPx = 400,
                )
            }
            return PaginatedDocument("fake_$count", count * charsPerPage, pages)
        }

        val evenDual = fakePages(count = 6)
        assertEquals(0f, evenDual.progressForPage(0, dualPane = true), 0.0001f)
        assertEquals(0f, evenDual.progressForPage(1, dualPane = true), 0.0001f)
        assertEquals(200f / 600f, evenDual.progressForPage(2, dualPane = true), 0.0001f)
        assertEquals(200f / 600f, evenDual.progressForPage(3, dualPane = true), 0.0001f)
        assertEquals(1f, evenDual.progressForPage(4, dualPane = true), 0.0001f)
        assertEquals(1f, evenDual.progressForPage(5, dualPane = true), 0.0001f)
        for (spreadStart in listOf(0, 2)) {
            val restored = evenDual.pageIndexForProgress(evenDual.progressForPage(spreadStart, dualPane = true))
            assertEquals(spreadStart, restored - (restored % 2))
        }

        val oddDual = fakePages(count = 5)
        assertEquals(0f, oddDual.progressForPage(0, dualPane = true), 0.0001f)
        assertEquals(0f, oddDual.progressForPage(1, dualPane = true), 0.0001f)
        assertEquals(200f / 500f, oddDual.progressForPage(2, dualPane = true), 0.0001f)
        assertEquals(200f / 500f, oddDual.progressForPage(3, dualPane = true), 0.0001f)
        assertEquals(1f, oddDual.progressForPage(4, dualPane = true), 0.0001f)

        // 3. Cross-viewport Fold (dual-pane) -> Kompakt (single-pane) chapter-start sync round-trip
        val fold = engine.paginate(
            doc = doc,
            viewportWidthPx = 1680,
            viewportHeightPx = 1340,
            formatting = fmt,
            density = 2f,
            scaledDensity = 2f,
            finalPageFooterReservePx = 0,
            dualPane = true,
        )
        val ch2GlobalChar = doc.globalCharOffset(ch2BlockIndex, 0)
        val foldCh2Page = fold.pageIndexForCharOffset(ch2GlobalChar)
        assertTrue("Expected Chapter Two on an even spread start >= 2, got $foldCh2Page", foldCh2Page >= 2 && foldCh2Page % 2 == 0)
        assertFalse("Expected Chapter Two spread to be non-final", fold.pages[minOf(foldCh2Page + 1, fold.pages.lastIndex)].isFinalPage)

        val syncedFromFold = fold.progressForPage(foldCh2Page, dualPane = true)
        val kompaktCh2Start = kompakt.pageIndexForCharOffset(ch2GlobalChar)
        assertEquals(
            "Kompakt must land on exact Chapter Two start page ($kompaktCh2Start) without jumping forward",
            kompaktCh2Start,
            kompakt.pageIndexForProgress(syncedFromFold),
        )
    }

    @Test
    fun paginate_abortsPromptlyWhenIsCancelledReturnsTrue() {
        val engine = PageLayoutEngine(measurer = DeterministicTestMeasurer())
        val blocks = (1..50).map { DocBlock.Paragraph(RichText.plain("Paragraph $it with enough text.")) }
        val doc = ParsedDocument.create("cancel_doc", "Cancel", null, blocks)
        var checks = 0
        val err = runCatching {
            engine.paginate(
                doc = doc,
                viewportWidthPx = 480,
                viewportHeightPx = 800,
                formatting = ReaderFormatting(),
                isCancelled = {
                    checks++
                    checks >= 5
                },
            )
        }.exceptionOrNull()
        assertTrue("Expected CancellationException, got $err", err is kotlinx.coroutines.CancellationException)
        assertEquals(5, checks)
    }

    @Test
    fun paginateProgressive_matchesSequentialComputeLayoutAcrossEdgeCases() = runTest {
        val testDispatcher = StandardTestDispatcher(testScheduler)
        val blocks = buildList {
            // Leading and consecutive PageBreaks
            add(DocBlock.PageBreak)
            add(DocBlock.PageBreak)
            // Chapter 1 with two TOC entries
            add(DocBlock.Heading(1, RichText.plain("Chapter One")))
            repeat(6) { i ->
                add(DocBlock.Paragraph(RichText.plain("Chapter one paragraph $i alpha beta gamma delta epsilon zeta eta theta iota kappa lambda.")))
            }
            add(DocBlock.Heading(2, RichText.plain("Section 1.2")))
            repeat(5) { i ->
                add(DocBlock.Paragraph(RichText.plain("Section 1.2 paragraph $i mu nu xi omicron pi rho sigma tau upsilon phi chi psi omega.")))
            }
            // Consecutive PageBreaks between chapters
            add(DocBlock.PageBreak)
            add(DocBlock.PageBreak)
            // Chapter 2
            add(DocBlock.Heading(1, RichText.plain("Chapter Two")))
            repeat(8) { i ->
                add(DocBlock.Paragraph(RichText.plain("Chapter two paragraph $i lorem ipsum dolor sit amet consectetur adipiscing elit sed do eiusmod.")))
            }
            add(DocBlock.PageBreak)
            // Chapter 3 (final chapter — exercises rebalanceFinalPageForFooter)
            add(DocBlock.Heading(1, RichText.plain("Chapter Three")))
            repeat(11) { i ->
                add(DocBlock.Paragraph(RichText.plain("Chapter three paragraph $i quick brown fox jumps over the lazy dog again and again and again.")))
            }
            // Trailing PageBreaks
            add(DocBlock.PageBreak)
            add(DocBlock.PageBreak)
        }
        val toc = listOf(
            TocEntry("Chapter One", blockIndex = 2, charOffset = 0, depth = 0),
            TocEntry("Section 1.2", blockIndex = 9, charOffset = 0, depth = 1),
            TocEntry("Chapter Two", blockIndex = 17, charOffset = 0, depth = 0),
            TocEntry("Chapter Three", blockIndex = 27, charOffset = 0, depth = 0),
        )
        val doc = ParsedDocument.create(
            docId = "progressive_parity",
            title = "Parity Book",
            author = "Author",
            blocks = blocks,
            toc = toc,
        )
        val formatting = ReaderFormatting(
            fontFamily = ReaderFontFamily.SERIF,
            fontSizeSp = 18,
            lineHeightMultiplier = 1.45f,
            horizontalMarginDp = MarginPreset.MEDIUM.horizontalDp,
            verticalMarginDp = MarginPreset.MEDIUM.verticalDp,
        )

        for (dualPane in listOf(false, true)) {
            val widthPx = if (dualPane) 960 else 480
            val sequentialEngine = PageLayoutEngine(DeterministicTestMeasurer())
            val progressiveEngine = PageLayoutEngine(DeterministicTestMeasurer())

            val sequential = sequentialEngine.paginate(
                doc = doc,
                viewportWidthPx = widthPx,
                viewportHeightPx = 768,
                formatting = formatting,
                density = 1.5f,
                scaledDensity = 1.5f,
                finalPageFooterReservePx = 120,
                dualPane = dualPane,
            )

            // Test targeting first, middle, and last chapter (including targetCharOffset == totalChars)
            val targets = listOf(0, doc.globalCharOffset(17, 0), doc.totalChars)
            for (targetChar in targets) {
                progressiveEngine.clearCache()
                val partials = ArrayList<PaginatedDocument>()
                val progressive = progressiveEngine.paginateProgressive(
                    doc = doc,
                    viewportWidthPx = widthPx,
                    viewportHeightPx = 768,
                    formatting = formatting,
                    targetCharOffset = targetChar,
                    density = 1.5f,
                    scaledDensity = 1.5f,
                    finalPageFooterReservePx = 120,
                    dualPane = dualPane,
                    parallelism = 2,
                    layoutDispatcher = testDispatcher,
                    onPartial = { partials.add(it) },
                )
                assertEquals("Expected 1 partial emission for dualPane=$dualPane target=$targetChar", 1, partials.size)
                assertPaginatedDocumentsEqual(sequential, progressive, "dualPane=$dualPane target=$targetChar")
                assertTrue(progressive.isComplete)
                assertNull(progressive.provisionalBookPageEstimate)
                if (targetChar == doc.totalChars) {
                    assertTrue(
                        "targetCharOffset == totalChars must land on last chapter",
                        partials.single().pages.last().isFinalPage,
                    )
                }
            }
        }
    }

    @OptIn(ExperimentalCoroutinesApi::class)

    @Test
    fun paginateProgressive_emitsMiddleChapterEstimateHandlesCoverFallbackSingleChapterAndCachesComplete() = runTest {
        val testDispatcher = StandardTestDispatcher(testScheduler)
        val blocks = buildList {
            // 1-page cover chapter (very short -> triggers viewport/font fallback)
            add(DocBlock.ImageBlock(src = "cover.jpg", intrinsicWidth = 400, intrinsicHeight = 600))
            add(DocBlock.PageBreak)
            // Chapter 1 with 2 TOC entries
            add(DocBlock.Heading(1, RichText.plain("Chapter One")))
            repeat(12) { i ->
                add(DocBlock.Paragraph(RichText.plain("Chapter one paragraph $i alpha beta gamma delta epsilon zeta eta theta iota kappa lambda mu nu xi.")))
            }
            add(DocBlock.Heading(2, RichText.plain("Chapter One Subsection")))
            repeat(12) { i ->
                add(DocBlock.Paragraph(RichText.plain("Subsection paragraph $i omicron pi rho sigma tau upsilon phi chi psi omega alpha beta gamma delta.")))
            }
            add(DocBlock.PageBreak)
            // Chapter 2
            add(DocBlock.Heading(1, RichText.plain("Chapter Two")))
            repeat(12) { i ->
                add(DocBlock.Paragraph(RichText.plain("Chapter two paragraph $i lorem ipsum dolor sit amet consectetur adipiscing elit sed do eiusmod tempor.")))
            }
        }
        val ch1HeadingIdx = 2
        val ch1SubHeadingIdx = 15
        val ch2HeadingIdx = 29
        val doc = ParsedDocument.create(
            docId = "progressive_partial",
            title = "Progressive Book",
            author = "Author",
            blocks = blocks,
            toc = listOf(
                TocEntry("Chapter One", blockIndex = ch1HeadingIdx, charOffset = 0),
                TocEntry("Chapter One Subsection", blockIndex = ch1SubHeadingIdx, charOffset = 0, depth = 1),
                TocEntry("Chapter Two", blockIndex = ch2HeadingIdx, charOffset = 0),
            ),
        )
        val formatting = ReaderFormatting()
        val progressiveEngine = PageLayoutEngine(DeterministicTestMeasurer())

        // 1. Target middle chapter (Chapter One)
        val ch1Start = doc.globalCharOffset(ch1HeadingIdx, 0)
        val ch2Start = doc.globalCharOffset(ch2HeadingIdx, 0)
        val middlePartials = ArrayList<PaginatedDocument>()
        val complete = progressiveEngine.paginateProgressive(
            doc = doc,
            viewportWidthPx = 480,
            viewportHeightPx = 768,
            formatting = formatting,
            targetCharOffset = ch1Start + 10,
            density = 1.5f,
            scaledDensity = 1.5f,
            layoutDispatcher = testDispatcher,
            onPartial = { middlePartials.add(it) },
        )
        assertEquals(1, middlePartials.size)
        val partial = middlePartials.single()
        assertFalse(partial.isComplete)
        assertEquals(ch1Start, partial.pages.first().startCharOffset)
        assertEquals(ch2Start, partial.pages.last().endCharOffset)
        assertFalse(partial.pages.last().isFinalPage)
        assertTrue(
            "Partial chapterStartPages should include 0 and in-chapter subsection",
            partial.chapterStartPages.size >= 2 && partial.chapterStartPages.first() == 0,
        )
        val est = partial.provisionalBookPageEstimate
        assertNotNull(est)
        assertTrue("Provisional totalPages (${est!!.totalPages}) must cover offset + partial", est.totalPages >= est.pageOffset + partial.pageCount)

        // 2. Cache hit returns exact instance without invoking onPartial
        var partialCallsOnHit = 0
        val cached = progressiveEngine.paginateProgressive(
            doc = doc,
            viewportWidthPx = 480,
            viewportHeightPx = 768,
            formatting = formatting,
            targetCharOffset = ch1Start + 10,
            density = 1.5f,
            scaledDensity = 1.5f,
            layoutDispatcher = testDispatcher,
            onPartial = { partialCallsOnHit++ },
        )
        assertSame(complete, cached)
        assertEquals(0, partialCallsOnHit)

        // 3. 1-page cover chapter uses viewport/font fallback (bounded totalPages, not totalChars/1)
        progressiveEngine.clearCache()
        val coverPartials = ArrayList<PaginatedDocument>()
        progressiveEngine.paginateProgressive(
            doc = doc,
            viewportWidthPx = 480,
            viewportHeightPx = 768,
            formatting = formatting,
            targetCharOffset = 0,
            density = 1.5f,
            scaledDensity = 1.5f,
            layoutDispatcher = testDispatcher,
            onPartial = { coverPartials.add(it) },
        )
        val coverEst = coverPartials.single().provisionalBookPageEstimate!!
        assertEquals(0, coverEst.pageOffset)
        assertTrue(
            "Cover fallback estimate (${coverEst.totalPages}) should be realistic and bounded (totalChars=${doc.totalChars})",
            coverEst.totalPages in 1..(doc.totalChars / 100 + 5),
        )

        // 4. Single-chapter doc skips partial emission
        val singleChapterDoc = ParsedDocument.create(
            docId = "single_ch",
            title = "Single",
            author = null,
            blocks = listOf(DocBlock.Paragraph(RichText.plain("Only one chapter with no page breaks."))),
        )
        var singlePartials = 0
        val singleResult = progressiveEngine.paginateProgressive(
            doc = singleChapterDoc,
            viewportWidthPx = 480,
            viewportHeightPx = 768,
            formatting = formatting,
            density = 1.5f,
            scaledDensity = 1.5f,
            layoutDispatcher = testDispatcher,
            onPartial = { singlePartials++ },
        )
        assertEquals(0, singlePartials)
        assertTrue(singleResult.isComplete)
    }

    @OptIn(ExperimentalCoroutinesApi::class)

    @Test
    fun paginateProgressive_cancellationMidBackgroundPassDoesNotPolluteLruCache() = runTest {
        val testDispatcher = StandardTestDispatcher(testScheduler)
        val doc = ParsedDocument.create(
            docId = "cancel_progressive",
            title = "Cancel Book",
            author = null,
            blocks = listOf(
                DocBlock.Paragraph(RichText.plain("Chapter 1 body text.")),
                DocBlock.PageBreak,
                DocBlock.Paragraph(RichText.plain("Chapter 2 body text.")),
                DocBlock.PageBreak,
                DocBlock.Paragraph(RichText.plain("Chapter 3 body text.")),
            ),
        )
        val progressiveEngine = PageLayoutEngine(DeterministicTestMeasurer())
        var caughtCancel = false
        val job = launch(testDispatcher) {
            try {
                progressiveEngine.paginateProgressive(
                    doc = doc,
                    viewportWidthPx = 480,
                    viewportHeightPx = 768,
                    formatting = ReaderFormatting(),
                    targetCharOffset = 0,
                    layoutDispatcher = testDispatcher,
                    onPartial = {
                        cancel("User changed font size before background pass finished")
                    },
                )
            } catch (_: CancellationException) {
                caughtCancel = true
            }
        }
        advanceUntilIdle()
        assertTrue("Expected CancellationException on mid-progressive cancel", caughtCancel)

        // Subsequent call must NOT get a stale partial or cached hit; it must emit partial & complete cleanly
        var secondPartials = 0
        val second = progressiveEngine.paginateProgressive(
            doc = doc,
            viewportWidthPx = 480,
            viewportHeightPx = 768,
            formatting = ReaderFormatting(),
            targetCharOffset = 0,
            layoutDispatcher = testDispatcher,
            onPartial = { secondPartials++ },
        )
        assertEquals(1, secondPartials)
        assertTrue(second.isComplete)
        assertEquals(3, second.pageCount)
    }

    @OptIn(ExperimentalCoroutinesApi::class)

    @Test
    fun paginateProgressive_cancellationMidLayoutBlockRangeStopsWorkerAndDoesNotCache() = runTest {
        val testDispatcher = StandardTestDispatcher(testScheduler)
        val doc = ParsedDocument.create(
            docId = "cancel_mid_block_range",
            title = "Cancel Mid Block Range",
            author = null,
            blocks = buildList {
                for (ch in 1..4) {
                    if (ch > 1) add(DocBlock.PageBreak)
                    add(DocBlock.Heading(1, RichText.plain("Chapter $ch")))
                    repeat(4) { p ->
                        add(DocBlock.Paragraph(RichText.plain("Chapter $ch paragraph $p body text for worker cancellation test.")))
                    }
                }
            },
        )
        var jobRef: Job? = null
        val cancellingMeasurer = RecordingParagraphMeasurer(
            onMeasure = { _, count ->
                // Cancel mid-layoutBlockRange once background chapter measurement starts
                if (count == 8) {
                    jobRef?.cancel(CancellationException("Cancelled mid-layoutBlockRange"))
                }
            },
        )
        val progressiveEngine = PageLayoutEngine(cancellingMeasurer)
        var caughtCancel = false
        jobRef = launch(testDispatcher) {
            try {
                progressiveEngine.paginateProgressive(
                    doc = doc,
                    viewportWidthPx = 480,
                    viewportHeightPx = 768,
                    formatting = ReaderFormatting(),
                    targetCharOffset = 0,
                    parallelism = 1,
                    layoutDispatcher = testDispatcher,
                )
            } catch (_: CancellationException) {
                caughtCancel = true
            }
        }
        advanceUntilIdle()
        assertTrue("Expected CancellationException from mid-layoutBlockRange worker", caughtCancel)

        // Next call must not see a cached entry from the cancelled pass
        var secondPartials = 0
        val second = progressiveEngine.paginateProgressive(
            doc = doc,
            viewportWidthPx = 480,
            viewportHeightPx = 768,
            formatting = ReaderFormatting(),
            targetCharOffset = 0,
            parallelism = 1,
            layoutDispatcher = testDispatcher,
            onPartial = { secondPartials++ },
        )
        assertEquals(1, secondPartials)
        assertTrue(second.isComplete)
    }

    @OptIn(ExperimentalCoroutinesApi::class)

    @Test
    fun paginateAndProgressive_inFlightClearCacheOrEvictPreventsStaleCacheInsert() = runTest {
        val testDispatcher = StandardTestDispatcher(testScheduler)
        val doc = ParsedDocument.create(
            docId = "epoch_doc",
            title = "Epoch Book",
            author = null,
            blocks = listOf(
                DocBlock.Paragraph(RichText.plain("Chapter 1 text.")),
                DocBlock.PageBreak,
                DocBlock.Paragraph(RichText.plain("Chapter 2 text.")),
            ),
        )
        val progressiveEngine = PageLayoutEngine(DeterministicTestMeasurer())

        // 1. clearCache() during in-flight paginateProgressive prevents caching completed result
        val first = progressiveEngine.paginateProgressive(
            doc = doc,
            viewportWidthPx = 480,
            viewportHeightPx = 768,
            formatting = ReaderFormatting(),
            layoutDispatcher = testDispatcher,
            onPartial = { progressiveEngine.clearCache() },
        )
        assertTrue(first.isComplete)
        var afterClearPartials = 0
        val second = progressiveEngine.paginateProgressive(
            doc = doc,
            viewportWidthPx = 480,
            viewportHeightPx = 768,
            formatting = ReaderFormatting(),
            layoutDispatcher = testDispatcher,
            onPartial = {
                afterClearPartials++
                progressiveEngine.evictDocument(doc.docId)
            },
        )
        assertEquals("clearCache() mid-flight must prevent stale cache insertion", 1, afterClearPartials)
        assertNotSame(first, second)

        // 2. evictDocument() during in-flight paginateProgressive also prevents caching
        var afterEvictPartials = 0
        val third = progressiveEngine.paginateProgressive(
            doc = doc,
            viewportWidthPx = 480,
            viewportHeightPx = 768,
            formatting = ReaderFormatting(),
            layoutDispatcher = testDispatcher,
            onPartial = { afterEvictPartials++ },
        )
        assertEquals("evictDocument() mid-flight must prevent stale cache insertion", 1, afterEvictPartials)
        assertNotSame(second, third)

        // 3. Subsequent clean call hits cache (0 partials, same instance)
        var cachedPartials = 0
        val fourth = progressiveEngine.paginateProgressive(
            doc = doc,
            viewportWidthPx = 480,
            viewportHeightPx = 768,
            formatting = ReaderFormatting(),
            layoutDispatcher = testDispatcher,
            onPartial = { cachedPartials++ },
        )
        assertEquals(0, cachedPartials)
        assertSame(third, fourth)

        // 4. Synchronous paginate() also respects cacheEpoch on in-flight clearCache()
        var clearOnce = true
        lateinit var syncEngine: PageLayoutEngine
        val clearingMeasurer = RecordingParagraphMeasurer(
            onMeasure = { _, _ ->
                if (clearOnce) {
                    clearOnce = false
                    syncEngine.clearCache()
                }
            },
        )
        syncEngine = PageLayoutEngine(clearingMeasurer)
        val syncFirst = syncEngine.paginate(doc, 480, 768, ReaderFormatting())
        val syncSecond = syncEngine.paginate(doc, 480, 768, ReaderFormatting())
        assertNotSame("clearCache() mid-paginate must skip caching", syncFirst, syncSecond)
        assertSame(syncSecond, syncEngine.paginate(doc, 480, 768, ReaderFormatting()))
    }

    @OptIn(ExperimentalCoroutinesApi::class)

    @Test
    fun paginateProgressive_evictsOversizedPriorLayoutBeforeBackgroundAllocation() = runTest {
        val testDispatcher = StandardTestDispatcher(testScheduler)
        val docA = ParsedDocument.create(
            docId = "doc_a",
            title = "Doc A",
            author = null,
            blocks = listOf(DocBlock.Paragraph(RichText.plain("A".repeat(300)))),
        )
        val docB = ParsedDocument.create(
            docId = "doc_b",
            title = "Doc B",
            author = null,
            blocks = listOf(
                DocBlock.Paragraph(RichText.plain("B".repeat(150))),
                DocBlock.PageBreak,
                DocBlock.Paragraph(RichText.plain("B".repeat(150))),
            ),
        )
        val tightEngine = PageLayoutEngine(
            measurer = DeterministicTestMeasurer(),
            maxCachedLayouts = 2,
            maxCachedChars = 400,
        )
        val cachedA = tightEngine.paginate(docA, 480, 768, ReaderFormatting())
        assertSame(cachedA, tightEngine.paginate(docA, 480, 768, ReaderFormatting()))

        // Start paginateProgressive for docB (300 chars; 300 + 300 > 400 budget) and cancel in onPartial
        // before docB finishes. docA must ALREADY have been evicted before docB started layout.
        var caughtCancel = false
        val job = launch(testDispatcher) {
            try {
                tightEngine.paginateProgressive(
                    doc = docB,
                    viewportWidthPx = 480,
                    viewportHeightPx = 768,
                    formatting = ReaderFormatting(),
                    layoutDispatcher = testDispatcher,
                    onPartial = { cancel("Stop before docB completes") },
                )
            } catch (_: CancellationException) {
                caughtCancel = true
            }
        }
        advanceUntilIdle()
        assertTrue(caughtCancel)

        val reloadedA = tightEngine.paginate(docA, 480, 768, ReaderFormatting())
        assertNotSame("docA must be evicted prior to docB layout allocation", cachedA, reloadedA)
    }

    @OptIn(ExperimentalCoroutinesApi::class)

    @Test
    fun paginateProgressive_fixedWorkersReuseForLayoutPassMeasurersAndMatchPaginate() = runTest {
        val testDispatcher = StandardTestDispatcher(testScheduler)
        val doc = ParsedDocument.create(
            docId = "worker_pool_doc",
            title = "Worker Pool Book",
            author = null,
            blocks = buildList {
                for (ch in 1..8) {
                    if (ch > 1) add(DocBlock.PageBreak)
                    add(DocBlock.Heading(1, RichText.plain("Chapter $ch")))
                    repeat(3) { p ->
                        add(DocBlock.Paragraph(RichText.plain("Chapter $ch paragraph $p with enough words to wrap cleanly across lines.")))
                    }
                }
            },
        )
        val countingMeasurer = RecordingParagraphMeasurer(passFactory = { DeterministicTestMeasurer() })
        val parallelism = 2
        val progressiveEngine = PageLayoutEngine(countingMeasurer)
        val progressive = progressiveEngine.paginateProgressive(
            doc = doc,
            viewportWidthPx = 480,
            viewportHeightPx = 768,
            formatting = ReaderFormatting(),
            targetCharOffset = 0,
            parallelism = parallelism,
            layoutDispatcher = testDispatcher,
        )
        // 1 for target chapter + at most min(parallelism, remainingChapters) = 1 + 2 = 3 (not 8)
        assertTrue(
            "Expected at most ${1 + parallelism} forLayoutPass() calls, got ${countingMeasurer.forLayoutPassCalls}",
            countingMeasurer.forLayoutPassCalls in 1..(1 + parallelism),
        )
        val reference = PageLayoutEngine(DeterministicTestMeasurer()).paginate(
            doc = doc,
            viewportWidthPx = 480,
            viewportHeightPx = 768,
            formatting = ReaderFormatting(),
        )
        assertPaginatedDocumentsEqual(reference, progressive, "workerPoolParity")
    }

    @OptIn(ExperimentalCoroutinesApi::class)

    @Test
    fun progressForPage_incompleteNonFinalChaptersNeverReturnOne() {
        // 1-page non-final cover chapter
        val coverPartial = PaginatedDocument(
            docId = "book_1",
            totalChars = 10_000,
            pages = listOf(
                RenderedPage(
                    pageIndex = 0,
                    items = emptyList(),
                    startCharOffset = 0,
                    endCharOffset = 1,
                    activeChapterTitle = "Cover",
                    isFinalPage = false,
                    contentBottomPx = 400,
                ),
            ),
            isComplete = false,
        )
        assertEquals(0f, coverPartial.progressForPage(0, dualPane = false), 0.0001f)
        assertEquals(0f, coverPartial.progressForPage(0, dualPane = true), 0.0001f)

        // Multi-page non-final middle chapter: last page must return char-based < 1f
        val middlePartial = PaginatedDocument(
            docId = "book_1",
            totalChars = 10_000,
            pages = listOf(
                RenderedPage(0, emptyList(), 2_000, 3_000, "Ch 2", isFinalPage = false, contentBottomPx = 700),
                RenderedPage(1, emptyList(), 3_000, 4_000, "Ch 2", isFinalPage = false, contentBottomPx = 700),
            ),
            isComplete = false,
        )
        assertEquals(0.3f, middlePartial.progressForPage(1, dualPane = false), 0.0001f)
        assertEquals(0.2f, middlePartial.progressForPage(0, dualPane = true), 0.0001f)

        // Final chapter with isFinalPage = true DOES return 1f on its last page even while !isComplete
        val finalPartial = PaginatedDocument(
            docId = "book_1",
            totalChars = 10_000,
            pages = listOf(
                RenderedPage(0, emptyList(), 8_000, 9_000, "Ch 9", isFinalPage = false, contentBottomPx = 700),
                RenderedPage(1, emptyList(), 9_000, 10_000, "Ch 9", isFinalPage = true, contentBottomPx = 500),
            ),
            isComplete = false,
        )
        assertEquals(0.8f, finalPartial.progressForPage(0, dualPane = false), 0.0001f)
        assertEquals(1f, finalPartial.progressForPage(1, dualPane = false), 0.0001f)
        assertEquals(1f, finalPartial.progressForPage(0, dualPane = true), 0.0001f)
    }
}
