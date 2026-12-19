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
import com.epod.reader.data.DocumentKinds
import com.epod.reader.data.DocumentLocations
import com.epod.reader.data.ReaderDocumentEntity
import com.epod.reader.testutil.DeterministicTestMeasurer
import com.epod.reader.testutil.RecordingParagraphMeasurer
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
    fun paginate_handlesAllBlockKindsHeadingOrphanPreventionAndEmptyDocument() {
        val fmt = ReaderFormatting(
            fontFamily = ReaderFontFamily.SERIF,
            fontSizeSp = 18,
            lineHeightMultiplier = 1.4f,
            horizontalMarginDp = MarginPreset.SMALL.horizontalDp,
            verticalMarginDp = MarginPreset.SMALL.verticalDp,
            justified = false,
        )

        // 1. Empty blocks list yields 1 clean empty final page at 100% progress
        val emptyDoc = ParsedDocument.create("empty", "Empty", null, emptyList())
        val emptyPaginated = engine.paginate(emptyDoc, 480, 800, fmt)
        assertEquals(1, emptyPaginated.pageCount)
        assertTrue(emptyPaginated.pages[0].items.isEmpty())
        assertTrue(emptyPaginated.pages[0].isFinalPage)
        assertEquals(1f, emptyPaginated.progressForPage(0), 0.0001f)

        // 2. Render all block kinds: ImageBlock (intrinsic + 0x0 fallback), Blockquote, nested ListItem, CodeBlock, Rule
        val richBlocks = listOf(
            DocBlock.Blockquote(RichText.plain("A thoughtful quotation.")),
            DocBlock.ListItem(prefix = "•", text = RichText.plain("Top item"), depth = 0),
            DocBlock.ListItem(prefix = "1.", text = RichText.plain("Nested item"), depth = 1),
            DocBlock.CodeBlock("val x = 42"),
            DocBlock.HorizontalRule,
            DocBlock.ImageBlock(src = "intrinsic.png", alt = "Chart", localPath = "/tmp/chart.png", intrinsicWidth = 400, intrinsicHeight = 200),
            DocBlock.ImageBlock(src = "unknown.png", alt = "Fallback", localPath = "/tmp/unknown.png", intrinsicWidth = 0, intrinsicHeight = 0),
        )
        val richDoc = ParsedDocument.create("rich", "Rich", null, richBlocks)
        val richPaginated = engine.paginate(richDoc, 400, 1200, fmt, finalPageFooterReservePx = 0)
        val allSlices = richPaginated.pages.flatMap { it.items }
        assertTrue(allSlices.any { it is PageSlice.RuleSlice })
        val imgSlices = allSlices.filterIsInstance<PageSlice.ImageSlice>()
        assertEquals(2, imgSlices.size)
        assertEquals("Chart", imgSlices[0].alt)
        assertTrue(imgSlices[0].widthPx > imgSlices[0].heightPx) // 2:1 aspect preserved
        assertTrue(imgSlices[1].widthPx > 0 && imgSlices[1].heightPx > 0) // 0x0 fallback sized cleanly
        val nestedSlice = allSlices.filterIsInstance<PageSlice.TextSlice>()
            .first { it.plainTextSlice.contains("Nested item") }
        val topSlice = allSlices.filterIsInstance<PageSlice.TextSlice>()
            .first { it.plainTextSlice.contains("Top item") }
        assertTrue("Nested list item must indent further than depth 0", nestedSlice.xPx > topSlice.xPx)

        // 3. Heading orphan prevention: heading near page bottom moves with its following paragraph to page 2
        val filler = DocBlock.Paragraph(
            RichText.plain((1..28).joinToString(" ") { "Filler$it" }),
        )
        val orphanBlocks = listOf(
            filler,
            DocBlock.Heading(2, RichText.plain("Orphan Guarded Heading")),
            DocBlock.Paragraph(RichText.plain("Body immediately following heading that must stay attached.")),
        )
        val orphanDoc = ParsedDocument.create("orphan", "Orphan", null, orphanBlocks)
        val singleFillerPage = engine.paginate(
            ParsedDocument.create("f_only", "F", null, listOf(filler)),
            viewportWidthPx = 320,
            viewportHeightPx = 360,
            formatting = fmt,
            finalPageFooterReservePx = 0,
        )
        // Adjust height slightly above filler's bottom so heading alone would fit, but heading + body needs page 2
        val tightHeight = singleFillerPage.pages[0].contentBottomPx + 45
        val orphanPaginated = engine.paginate(orphanDoc, 320, tightHeight, fmt, finalPageFooterReservePx = 0)
        assertTrue(orphanPaginated.pageCount >= 2)
        assertFalse(
            "Heading must not be stranded alone at bottom of page 0",
            orphanPaginated.pages[0].items.filterIsInstance<PageSlice.TextSlice>()
                .any { it.plainTextSlice.contains("Orphan Guarded Heading") },
        )
        assertTrue(
            "Heading must appear with its body on page 1",
            orphanPaginated.pages[1].items.filterIsInstance<PageSlice.TextSlice>()
                .any { it.plainTextSlice.contains("Orphan Guarded Heading") },
        )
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
    fun paginate_flushLeftParagraphsWithExpandedGapAndPreservesCharOffsets() {
        val recordingMeasurer = RecordingParagraphMeasurer()
        val capturedRequests = recordingMeasurer.capturedRequests
        val localEngine = PageLayoutEngine(recordingMeasurer)

        val fmt = ReaderFormatting(
            fontFamily = ReaderFontFamily.SERIF,
            fontSizeSp = 20,
            lineHeightMultiplier = 1.4f,
            horizontalMarginDp = MarginPreset.SMALL.horizontalDp,
            verticalMarginDp = MarginPreset.SMALL.verticalDp,
            justified = true,
        )
        val scaledDensity = 1.5f
        val expectedBodyPx = fmt.fontSizeSp * scaledDensity
        val expectedParagraphGapPx = (expectedBodyPx * PARAGRAPH_GAP_EM).roundToInt().coerceAtLeast(8)

        // Continuous non-space run guarantees exact hard-limit line-length comparison on line 0 vs line 1
        val paragraphPlain = "A".repeat(160)
        val blocks = listOf(
            DocBlock.Paragraph(RichText.plain(paragraphPlain)),
            DocBlock.Paragraph(RichText.plain("Second paragraph below.")),
        )
        val doc = ParsedDocument.create(
            docId = "flush_left_spec",
            title = "Flush Left Spec",
            author = "Tester",
            blocks = blocks,
        )

        val paginated = localEngine.paginate(
            doc = doc,
            viewportWidthPx = 420,
            viewportHeightPx = 900,
            formatting = fmt,
            density = 1.5f,
            scaledDensity = scaledDensity,
            finalPageFooterReservePx = 0,
        )

        assertEquals(2, capturedRequests.size)
        assertFalse(capturedRequests[0].style.centerAlign)
        assertFalse(capturedRequests[1].style.centerAlign)
        assertTrue(capturedRequests[0].style.justify)

        val slices = paginated.pages[0].items.filterIsInstance<PageSlice.TextSlice>()
        assertEquals(2, slices.size)
        val mp = slices[0].measuredParagraph
        assertTrue("Expected at least 3 wrapped lines", mp.lineCount >= 3)
        val line0Chars = mp.getLineCharEnd(0) - mp.getLineCharStart(0)
        val line1Chars = mp.getLineCharEnd(1) - mp.getLineCharStart(1)
        assertEquals(
            "Flush-left line 0 must fit as many uniform tokens as line 1",
            line1Chars,
            line0Chars,
        )
        assertEquals(paragraphPlain, slices[0].plainTextSlice)
        assertEquals(
            "Consecutive paragraphs must use PARAGRAPH_GAP_EM = 0.5f gap",
            expectedParagraphGapPx,
            slices[1].yPx - (slices[0].yPx + slices[0].heightPx),
        )
        assertEquals(blocks.sumOf { it.charLength() }, paginated.totalChars)
    }

    @Test
    fun paginate_scalesContentImagesToColumnWidthCapsTinyIconsAndCentersCaptions() {
        val recordingMeasurer = RecordingParagraphMeasurer()
        val capturedRequests = recordingMeasurer.capturedRequests
        val localEngine = PageLayoutEngine(recordingMeasurer)

        val fmt = ReaderFormatting(
            fontFamily = ReaderFontFamily.SERIF,
            fontSizeSp = 20,
            lineHeightMultiplier = 1.4f,
            horizontalMarginDp = MarginPreset.SMALL.horizontalDp,
            verticalMarginDp = MarginPreset.SMALL.verticalDp,
            justified = true,
        )
        val density = 3.0f
        val viewportW = 1080
        val viewportH = 1800
        val hPad = (fmt.horizontalMarginDp * density).roundToInt()
        val contentWidth = viewportW - 2 * hPad

        // 1. Cached 520x347 inline image on a 360dp phone scales up to fill contentWidthPx
        // 2. Caption right after image uses tight imageCaptionGapPx above and full paragraphGapPx below
        val imageAndCaptionDoc = ParsedDocument.create(
            docId = "img_caption_doc",
            title = "Images",
            author = null,
            blocks = listOf(
                DocBlock.ImageBlock(src = "cached.png", intrinsicWidth = 520, intrinsicHeight = 347),
                DocBlock.Paragraph(RichText.plain("Figure 1: Full-width monochrome diagram."), isCaption = true),
                DocBlock.Paragraph(RichText.plain("Body paragraph continuing after the caption.")),
            ),
        )
        val paginated = localEngine.paginate(
            doc = imageAndCaptionDoc,
            viewportWidthPx = viewportW,
            viewportHeightPx = viewportH,
            formatting = fmt,
            density = density,
            scaledDensity = density,
            finalPageFooterReservePx = 0,
        )

        val page0Items = paginated.pages[0].items
        assertEquals(3, page0Items.size)
        val imgSlice = page0Items[0] as PageSlice.ImageSlice
        val captionSlice = page0Items[1] as PageSlice.TextSlice
        val bodySlice = page0Items[2] as PageSlice.TextSlice

        assertEquals(hPad, imgSlice.xPx)
        assertEquals(contentWidth, imgSlice.widthPx)
        assertEquals((contentWidth * 347f / 520f).roundToInt(), imgSlice.heightPx)

        val expectedBodyPx = fmt.fontSizeSp * density
        val expectedCaptionGap = (expectedBodyPx * IMAGE_CAPTION_GAP_EM).roundToInt().coerceAtLeast(4)
        val expectedParagraphGap = (expectedBodyPx * PARAGRAPH_GAP_EM).roundToInt().coerceAtLeast(8)

        assertEquals(expectedCaptionGap, captionSlice.yPx - (imgSlice.yPx + imgSlice.heightPx))
        assertEquals(expectedParagraphGap, bodySlice.yPx - (captionSlice.yPx + captionSlice.heightPx))

        val captionStyle = capturedRequests[0].style
        assertTrue(captionStyle.centerAlign)
        assertFalse(captionStyle.justify)
        assertTrue(captionStyle.italic)
        assertEquals((expectedBodyPx * 0.88f).coerceAtLeast(10f), captionStyle.textSizePx, 0.01f)

        val bodyStyle = capturedRequests[1].style
        assertFalse(bodyStyle.centerAlign)
        assertTrue(bodyStyle.justify)
        assertFalse(bodyStyle.italic)
        assertEquals(expectedBodyPx, bodyStyle.textSizePx, 0.01f)

        // 3. Tiny <64x64 icon stays capped at 2x, and very tall portrait image stays within maxImgHeight
        val edgeImagesDoc = ParsedDocument.create(
            docId = "img_edges_doc",
            title = "Edges",
            author = null,
            blocks = listOf(
                DocBlock.ImageBlock(src = "icon.png", intrinsicWidth = 24, intrinsicHeight = 24),
                DocBlock.ImageBlock(src = "tall.png", intrinsicWidth = 400, intrinsicHeight = 3000),
            ),
        )
        val edgesPaginated = localEngine.paginate(
            doc = edgeImagesDoc,
            viewportWidthPx = viewportW,
            viewportHeightPx = viewportH,
            formatting = fmt,
            density = density,
            scaledDensity = density,
            finalPageFooterReservePx = 0,
        )
        val edgeSlices = edgesPaginated.pages.flatMap { it.items }.filterIsInstance<PageSlice.ImageSlice>()
        assertEquals(2, edgeSlices.size)
        assertEquals(48, edgeSlices[0].widthPx)
        assertEquals(48, edgeSlices[0].heightPx)

        val vPad = (fmt.verticalMarginDp * density).roundToInt()
        val fullBudget = viewportH - 2 * vPad
        val maxImgHeight = (fullBudget * 0.88f).roundToInt().coerceAtLeast(48)
        assertTrue(edgeSlices[1].heightPx <= maxImgHeight)
        assertTrue(edgeSlices[1].widthPx < contentWidth)
    }

    @Test
    fun paginate_lineHeight0_7IsDenserThan1_0And1_2And2_0AndHeadingHonorsMinFloor() {
        val recordingMeasurer = RecordingParagraphMeasurer()
        val capturedRequests = recordingMeasurer.capturedRequests
        val localEngine = PageLayoutEngine(recordingMeasurer)

        val blocks = buildList {
            add(DocBlock.Heading(1, RichText.plain("Chapter Title")))
            repeat(30) { idx ->
                add(
                    DocBlock.Paragraph(
                        RichText.plain(
                            "Paragraph $idx with enough words to wrap across multiple lines inside the Kompakt viewport for spacing comparison.",
                        ),
                    ),
                )
            }
        }
        val doc = ParsedDocument.create(
            docId = "line_height_reflow",
            title = "Line Height Reflow",
            author = "Tester",
            blocks = blocks,
        )

        val baseFmt = ReaderFormatting(
            fontFamily = ReaderFontFamily.SERIF,
            fontSizeSp = 16,
            horizontalMarginDp = MarginPreset.SMALL.horizontalDp,
            verticalMarginDp = MarginPreset.SMALL.verticalDp,
        )

        val pagesAt07 = localEngine.paginate(
            doc = doc,
            viewportWidthPx = 480,
            viewportHeightPx = 768,
            formatting = baseFmt.copy(lineHeightMultiplier = 0.7f),
            density = 1.5f,
            scaledDensity = 1.5f,
            finalPageFooterReservePx = 0,
        )
        assertEquals(0.7f, capturedRequests.first().style.lineHeightMultiplier, 0.0001f)
        assertEquals(0.7f, capturedRequests[1].style.lineHeightMultiplier, 0.0001f)
        capturedRequests.clear()

        val pagesAt10 = localEngine.paginate(
            doc = doc,
            viewportWidthPx = 480,
            viewportHeightPx = 768,
            formatting = baseFmt.copy(lineHeightMultiplier = 1.0f),
            density = 1.5f,
            scaledDensity = 1.5f,
            finalPageFooterReservePx = 0,
        )
        assertEquals(0.92f, capturedRequests.first().style.lineHeightMultiplier, 0.0001f)
        assertEquals(1.0f, capturedRequests[1].style.lineHeightMultiplier, 0.0001f)

        val pagesAt12 = localEngine.paginate(
            doc = doc,
            viewportWidthPx = 480,
            viewportHeightPx = 768,
            formatting = baseFmt.copy(lineHeightMultiplier = 1.2f),
            density = 1.5f,
            scaledDensity = 1.5f,
            finalPageFooterReservePx = 0,
        )
        val pagesAt20 = localEngine.paginate(
            doc = doc,
            viewportWidthPx = 480,
            viewportHeightPx = 768,
            formatting = baseFmt.copy(lineHeightMultiplier = 2.0f),
            density = 1.5f,
            scaledDensity = 1.5f,
            finalPageFooterReservePx = 0,
        )

        assertTrue(
            "Expected 0.7x (${pagesAt07.pageCount}) < 1.0x (${pagesAt10.pageCount})",
            pagesAt07.pageCount < pagesAt10.pageCount,
        )
        assertTrue(
            "Expected 1.0x (${pagesAt10.pageCount}) < 1.2x (${pagesAt12.pageCount})",
            pagesAt10.pageCount < pagesAt12.pageCount,
        )
        assertTrue(
            "Expected 1.2x (${pagesAt12.pageCount}) < 2.0x (${pagesAt20.pageCount})",
            pagesAt12.pageCount < pagesAt20.pageCount,
        )
    }

    @Test
    fun computeContentStamp_invalidatesLayoutCacheWhenInlineImageBackfillsOrAnimatedFlagChanges() {
        val fmt = ReaderFormatting()
        val uncachedGifDoc = ParsedDocument.create(
            docId = "art_gif_stamp",
            title = "Stamp Test",
            author = null,
            blocks = listOf(
                DocBlock.Paragraph(RichText.plain("Lead paragraph before inline GIF.")),
                DocBlock.ImageBlock(
                    src = "https://cdn.example.com/demo.gif",
                    localPath = null,
                    intrinsicWidth = 0,
                    intrinsicHeight = 0,
                    isAnimated = true,
                ),
            ),
        )
        val backfilledGifDoc = ParsedDocument.create(
            docId = "art_gif_stamp",
            title = "Stamp Test",
            author = null,
            blocks = listOf(
                DocBlock.Paragraph(RichText.plain("Lead paragraph before inline GIF.")),
                DocBlock.ImageBlock(
                    src = "https://cdn.example.com/demo.gif",
                    localPath = "/tmp/demo.v2.png",
                    intrinsicWidth = 600,
                    intrinsicHeight = 338,
                    isAnimated = true,
                ),
            ),
        )
        val nonAnimatedVariant = ParsedDocument.create(
            docId = "art_gif_stamp",
            title = "Stamp Test",
            author = null,
            blocks = listOf(
                DocBlock.Paragraph(RichText.plain("Lead paragraph before inline GIF.")),
                DocBlock.ImageBlock(
                    src = "https://cdn.example.com/demo.gif",
                    localPath = "/tmp/demo.v2.png",
                    intrinsicWidth = 600,
                    intrinsicHeight = 338,
                    isAnimated = false,
                ),
            ),
        )

        val stampUncached = PageLayoutEngine.computeContentStamp(uncachedGifDoc)
        val stampBackfilled = PageLayoutEngine.computeContentStamp(backfilledGifDoc)
        val stampStatic = PageLayoutEngine.computeContentStamp(nonAnimatedVariant)
        assertFalse(stampUncached == stampBackfilled)
        assertFalse(stampBackfilled == stampStatic)

        val layoutUncached = engine.paginate(uncachedGifDoc, 480, 800, fmt)
        val layoutBackfilled = engine.paginate(backfilledGifDoc, 480, 800, fmt)
        assertFalse("Backfilling ImageBlock localPath/dims must bypass stale LRU layout", layoutUncached === layoutBackfilled)

        val sliceUncached = layoutUncached.pages.flatMap { it.items }.filterIsInstance<PageSlice.ImageSlice>().single()
        val sliceBackfilled = layoutBackfilled.pages.flatMap { it.items }.filterIsInstance<PageSlice.ImageSlice>().single()
        assertNullOrEquals(null, sliceUncached.localPath)
        assertEquals("/tmp/demo.v2.png", sliceBackfilled.localPath)
        assertTrue(sliceBackfilled.isAnimated)
        assertFalse(sliceUncached.heightPx == sliceBackfilled.heightPx)
    }

    @Test
    fun paginate_embedBlocksNeverSplitMoveWholeRebalanceFooterAndInvalidateStampOnThumbnail() {
        val fmt = ReaderFormatting(
            fontFamily = ReaderFontFamily.SERIF,
            fontSizeSp = 18,
            lineHeightMultiplier = 1.4f,
            horizontalMarginDp = MarginPreset.SMALL.horizontalDp,
            verticalMarginDp = MarginPreset.SMALL.verticalDp,
            justified = false,
        )
        val ytId = "dQw4w9WgXcQ"
        val ytUncached = EmbedClassifier.classify(
            rawSrc = "https://www.youtube.com/embed/$ytId",
            titleAttr = "Designing High-Contrast Monochrome Interfaces on Carta 1300 Displays",
            tag = "iframe",
        )!!
        val ytCached = ytUncached.copy(
            thumbnailLocalPath = "/cache/yt_thumb.v2.png",
            thumbnailWidth = 480,
            thumbnailHeight = 360,
        )
        val tweetEmbed = EmbedClassifier.classify(
            rawSrc = "https://x.com/jack/status/20",
            titleAttr = "Short note",
            tag = "iframe",
        )!!

        // 1. Overflow moves whole EmbedBlock to next page without splitting; card height <= 88% budget
        val filler = DocBlock.Paragraph(
            RichText.plain((1..8).joinToString(" ") { "ParagraphToken$it" }),
        )
        val overflowDoc = ParsedDocument.create(
            docId = "embed_overflow",
            title = "Embed Overflow",
            author = null,
            blocks = listOf(filler, ytCached, tweetEmbed),
        )
        val paginated = engine.paginate(
            doc = overflowDoc,
            viewportWidthPx = 320,
            viewportHeightPx = 420,
            formatting = fmt,
            density = 1.5f,
            scaledDensity = 1.5f,
            finalPageFooterReservePx = 0,
        )
        val embedSlices = paginated.pages.flatMap { it.items }.filterIsInstance<PageSlice.EmbedSlice>()
        assertEquals("Each EmbedBlock must produce exactly 1 unsplittable EmbedSlice", 2, embedSlices.size)
        val ytSlice = embedSlices[0]
        val tweetSlice = embedSlices[1]

        val hPadPx = (fmt.horizontalMarginDp * 1.5f).roundToInt().coerceIn(8, 320 / 4)
        val vPadPx = (fmt.verticalMarginDp * 1.5f).roundToInt().coerceIn(6, 420 / 6)
        val contentWidthPx = 320 - 2 * hPadPx
        val fullBudgetPx = 420 - 2 * vPadPx
        val maxCardHeight = (fullBudgetPx * 0.88f).roundToInt().coerceAtLeast(48)
        assertTrue(ytSlice.heightPx <= maxCardHeight)
        assertEquals(minOf(contentWidthPx * 9 / 16, (fullBudgetPx * 0.45f).toInt()), ytSlice.thumbnailHeightPx)
        assertEquals(0, tweetSlice.thumbnailHeightPx)
        assertTrue("YouTube card must overflow whole onto page 1 at contentTopPx", paginated.pages[0].items.none { it is PageSlice.EmbedSlice })
        assertEquals(vPadPx, (paginated.pages[1].items.first() as PageSlice.EmbedSlice).yPx)

        // 2. rebalanceFinalPageForFooter with trailing EmbedBlock preserves monotonic char offsets and footer budget
        val trailingDoc = ParsedDocument.create(
            docId = "embed_footer_rebalance",
            title = "Trailing Embed",
            author = null,
            blocks = listOf(
                DocBlock.Paragraph(RichText.plain("First paragraph occupying upper portion of final page.")),
                DocBlock.Paragraph(RichText.plain("Second paragraph pushing trailing embed into footer reserve zone.")),
                tweetEmbed,
            ),
        )
        val footerReserve = 120
        val rebalanced = engine.paginate(
            doc = trailingDoc,
            viewportWidthPx = 320,
            viewportHeightPx = 360,
            formatting = fmt,
            density = 1f,
            scaledDensity = 1f,
            finalPageFooterReservePx = footerReserve,
        )
        assertTrue(rebalanced.pageCount >= 2)
        val maxFinalBottom = 360 - fmt.verticalMarginDp.coerceIn(6, 360 / 6) - footerReserve
        assertTrue(rebalanced.pages.last().contentBottomPx <= maxFinalBottom)
        for (i in 1 until rebalanced.pages.size) {
            assertEquals(rebalanced.pages[i - 1].endCharOffset, rebalanced.pages[i].startCharOffset)
            assertTrue(rebalanced.pages[i].endCharOffset >= rebalanced.pages[i].startCharOffset)
        }
        assertEquals(trailingDoc.totalChars, rebalanced.pages.last().endCharOffset)

        // 3. computeContentStamp invalidates cached layout when thumbnailLocalPath populates
        val docBeforeThumb = ParsedDocument.create("yt_stamp", "YT", null, listOf(ytUncached))
        val docAfterThumb = ParsedDocument.create("yt_stamp", "YT", null, listOf(ytCached))
        assertFalse(
            PageLayoutEngine.computeContentStamp(docBeforeThumb) ==
                PageLayoutEngine.computeContentStamp(docAfterThumb),
        )
        val layoutBefore = engine.paginate(docBeforeThumb, 480, 800, fmt, density = 1.5f, scaledDensity = 1.5f)
        val layoutAfter = engine.paginate(docAfterThumb, 480, 800, fmt, density = 1.5f, scaledDensity = 1.5f)
        assertFalse(layoutBefore === layoutAfter)
        val beforeEmbed = layoutBefore.pages[0].items.filterIsInstance<PageSlice.EmbedSlice>().single()
        val afterEmbed = layoutAfter.pages[0].items.filterIsInstance<PageSlice.EmbedSlice>().single()
        assertEquals(null, beforeEmbed.thumbnailLocalPath)
        assertEquals("/cache/yt_thumb.v2.png", afterEmbed.thumbnailLocalPath)
        assertEquals("Pre-reserved 16:9 YouTube height must stay stable on backfill", beforeEmbed.heightPx, afterEmbed.heightPx)
    }

    @Test
    fun paginate_articleMetaUsesSansAndFullWidthRuleAndContentStampInvalidates() {
        val recorder = RecordingParagraphMeasurer()
        val recordingEngine = PageLayoutEngine(recorder)
        val fmt = ReaderFormatting(
            fontFamily = ReaderFontFamily.SERIF,
            fontSizeSp = 18,
            lineHeightMultiplier = 1.4f,
            horizontalMarginDp = MarginPreset.MEDIUM.horizontalDp,
            verticalMarginDp = MarginPreset.MEDIUM.verticalDp,
            justified = true,
        )
        val density = 1.5f
        val doc = ParsedDocument.create(
            docId = "art_header_layout",
            title = "Designing E-Ink Readers",
            author = "Alice",
            blocks = listOf(
                DocBlock.Heading(level = 1, text = RichText.plain("Designing E-Ink Readers")),
                DocBlock.ArticleMeta(RichText.plain("Example Press · Alice · Nov 18 · 5 min")),
                DocBlock.ArticleHeaderRule,
                DocBlock.Paragraph(RichText.plain("First body paragraph below header divider.")),
                DocBlock.HorizontalRule,
            ),
        )

        val paginated = recordingEngine.paginate(
            doc = doc,
            viewportWidthPx = 480,
            viewportHeightPx = 800,
            formatting = fmt,
            density = density,
            scaledDensity = density,
        )

        val metaReq = recorder.capturedRequests.first {
            it.text.plainText == "Example Press · Alice · Nov 18 · 5 min"
        }
        val bodyTextSizePx = (fmt.fontSizeSp * density).coerceAtLeast(10f)
        assertEquals(ReaderFontFamily.SANS, metaReq.style.fontFamily)
        assertEquals((bodyTextSizePx * 0.78f).coerceAtLeast(10f), metaReq.style.textSizePx, 0.01f)
        assertEquals(1.3f, metaReq.style.lineHeightMultiplier, 0.001f)
        assertFalse(metaReq.style.bold)
        assertFalse(metaReq.style.italic)
        assertFalse(metaReq.style.justify)
        assertFalse(metaReq.style.centerAlign)

        val hPadPx = (fmt.horizontalMarginDp * density).roundToInt().coerceIn(8, 480 / 4)
        val contentWidthPx = 480 - 2 * hPadPx
        val rules = paginated.pages[0].items.filterIsInstance<PageSlice.RuleSlice>()
        assertEquals(2, rules.size)
        val headerRule = rules[0]
        val bodyHr = rules[1]
        assertEquals(hPadPx, headerRule.xPx)
        assertEquals(contentWidthPx, headerRule.widthPx)
        assertEquals((1f * density).roundToInt().coerceAtLeast(1), headerRule.heightPx)
        assertTrue("Body HorizontalRule should remain narrower than full-width ArticleHeaderRule", bodyHr.widthPx < headerRule.widthPx)

        // Long title + long meta at large font size reflows cleanly across pages without clipping
        val largeFmt = fmt.copy(fontSizeSp = 28)
        val longTitle = (1..24).joinToString(" ") { "LongHeaderWord$it" }
        val longMeta = (1..16).joinToString(" · ") { "MetaSegment$it" }
        val longHeaderDoc = ParsedDocument.create(
            docId = "art_long_header",
            title = longTitle,
            author = null,
            blocks = listOf(
                DocBlock.Heading(level = 1, text = RichText.plain(longTitle)),
                DocBlock.ArticleMeta(RichText.plain(longMeta)),
                DocBlock.ArticleHeaderRule,
                DocBlock.Paragraph(RichText.plain("Body paragraph after oversized header.")),
            ),
        )
        val longPaginated = recordingEngine.paginate(
            doc = longHeaderDoc,
            viewportWidthPx = 480,
            viewportHeightPx = 800,
            formatting = largeFmt,
            density = density,
            scaledDensity = density,
        )
        val vPadLarge = (largeFmt.verticalMarginDp * density).roundToInt().coerceIn(6, 800 / 6)
        val maxBottomPx = 800 - vPadLarge
        for (page in longPaginated.pages) {
            assertTrue(page.contentBottomPx <= maxBottomPx)
            for (slice in page.items) {
                assertTrue(slice.yPx >= vPadLarge)
                assertTrue(slice.yPx + slice.heightPx <= maxBottomPx)
            }
        }
        assertEquals(longHeaderDoc.totalChars, longPaginated.pages.last().endCharOffset)

        // Content stamp invalidates when ArticleMeta text changes even with identical character length
        val doc5Min = ParsedDocument.create(
            docId = "stamp_meta",
            title = "Stamp",
            author = null,
            blocks = listOf(
                DocBlock.Heading(1, RichText.plain("Stamp")),
                DocBlock.ArticleMeta(RichText.plain("Source · 5 min")),
                DocBlock.ArticleHeaderRule,
            ),
        )
        val doc6Min = ParsedDocument.create(
            docId = "stamp_meta",
            title = "Stamp",
            author = null,
            blocks = listOf(
                DocBlock.Heading(1, RichText.plain("Stamp")),
                DocBlock.ArticleMeta(RichText.plain("Source · 6 min")),
                DocBlock.ArticleHeaderRule,
            ),
        )
        assertFalse(
            PageLayoutEngine.computeContentStamp(doc5Min) ==
                PageLayoutEngine.computeContentStamp(doc6Min),
        )
    }

    @Test
    fun paginate_shortArticleWithHeaderAndFooterReserveRebalancesWithoutClippingOrCrash() {
        val fmt = ReaderFormatting(
            fontFamily = ReaderFontFamily.SERIF,
            fontSizeSp = 18,
            lineHeightMultiplier = 1.4f,
            horizontalMarginDp = MarginPreset.MEDIUM.horizontalDp,
            verticalMarginDp = MarginPreset.MEDIUM.verticalDp,
            justified = false,
        )
        val density = 1.5f
        val footerReservePx = 84 // 56dp at 1.5x density
        val doc = ParsedDocument.create(
            docId = "short_header_footer_reserve",
            title = "Short Article",
            author = "Alice",
            blocks = listOf(
                DocBlock.Heading(level = 1, text = RichText.plain("Short Article")),
                DocBlock.ArticleMeta(RichText.plain("Blog · Alice · Nov 18 · 1 min")),
                DocBlock.ArticleHeaderRule,
                DocBlock.Paragraph(RichText.plain("Compact single-paragraph body below the header divider.")),
            ),
            toc = listOf(TocEntry(title = "Short Article", blockIndex = 0, charOffset = 0, depth = 0)),
        )

        // Tight viewport triggers rebalanceFinalPageForFooter across header + body slices
        val viewportH = 260
        val paginated = engine.paginate(
            doc = doc,
            viewportWidthPx = 480,
            viewportHeightPx = viewportH,
            formatting = fmt,
            density = density,
            scaledDensity = density,
            finalPageFooterReservePx = footerReservePx,
        )

        val vPadPx = (fmt.verticalMarginDp * density).roundToInt().coerceIn(6, viewportH / 6)
        val maxContentBottom = viewportH - vPadPx
        val maxFinalBottom = maxContentBottom - footerReservePx

        assertTrue(paginated.pageCount >= 2)
        assertEquals("Short Article", paginated.pages.first().activeChapterTitle)
        for (i in paginated.pages.indices) {
            val page = paginated.pages[i]
            val limit = if (page.isFinalPage) maxFinalBottom else maxContentBottom
            assertTrue(
                "Page $i contentBottomPx (${page.contentBottomPx}) exceeded $limit",
                page.contentBottomPx <= limit,
            )
            if (i > 0) {
                assertEquals(paginated.pages[i - 1].endCharOffset, page.startCharOffset)
            }
            for (slice in page.items) {
                assertTrue(slice.yPx >= vPadPx)
                assertTrue(slice.yPx + slice.heightPx <= limit)
            }
        }
        assertEquals(doc.totalChars, paginated.pages.last().endCharOffset)
    }

    @Test
    fun paginate_preservesHeadingBlockLinkUrlAndInlineLinksAcrossSplitsAndInvalidatesStamp() {
        val fmt = ReaderFormatting(
            fontFamily = ReaderFontFamily.SERIF,
            fontSizeSp = 18,
            lineHeightMultiplier = 1.4f,
            horizontalMarginDp = MarginPreset.SMALL.horizontalDp,
            verticalMarginDp = MarginPreset.SMALL.verticalDp,
            justified = false,
        )
        val longParaText = (1..20).joinToString(" ") { idx -> "LineToken$idx" }
        val token2Start = longParaText.indexOf("LineToken2 ")
        val token2End = token2Start + "LineToken2".length
        val token19Start = longParaText.indexOf("LineToken19")
        val token19End = token19Start + "LineToken19".length
        val firstLink = InlineLinkSpan(token2Start, token2End, "https://example.com/two")
        val lastLink = InlineLinkSpan(token19Start, token19End, "https://example.com/nineteen")

        val docWithoutTitleUrl = ParsedDocument.create(
            docId = "links_layout",
            title = "Linked Header",
            author = null,
            blocks = listOf(
                DocBlock.Heading(level = 1, text = RichText.plain("Linked Header"), linkUrl = null),
                DocBlock.Paragraph(
                    RichText(
                        plainText = longParaText,
                        links = listOf(firstLink, lastLink),
                    ),
                ),
            ),
        )
        val docWithTitleUrl = ParsedDocument.create(
            docId = "links_layout",
            title = "Linked Header",
            author = null,
            blocks = listOf(
                DocBlock.Heading(
                    level = 1,
                    text = RichText.plain("Linked Header"),
                    linkUrl = "https://example.com/article",
                ),
                DocBlock.Paragraph(
                    RichText(
                        plainText = longParaText,
                        links = listOf(firstLink, lastLink),
                    ),
                ),
            ),
        )
        assertFalse(
            PageLayoutEngine.computeContentStamp(docWithoutTitleUrl) ==
                PageLayoutEngine.computeContentStamp(docWithTitleUrl),
        )

        // Single-block multi-line split via rebalanceFinalPageForFooter must slice links cleanly
        val splitDoc = ParsedDocument.create(
            docId = "split_links",
            title = "Split Links",
            author = null,
            blocks = listOf(
                DocBlock.Paragraph(
                    RichText(
                        plainText = longParaText,
                        links = listOf(firstLink, lastLink),
                    ),
                ),
            ),
        )
        val splitPaginated = engine.paginate(splitDoc, 320, 300, fmt, finalPageFooterReservePx = 110)
        assertEquals(2, splitPaginated.pageCount)
        val headSlice = splitPaginated.pages[0].items.single() as PageSlice.TextSlice
        val tailSlice = splitPaginated.pages[1].items.single() as PageSlice.TextSlice
        assertEquals(listOf(firstLink), headSlice.links)
        assertEquals(listOf(lastLink), tailSlice.links)

        // Heading blockLinkUrl propagates to TextSlice and findLinkUrlAt checks slice bounds
        val headingPaginated = engine.paginate(docWithTitleUrl, 320, 600, fmt, finalPageFooterReservePx = 0)
        val headingSlice = headingPaginated.pages[0].items[0] as PageSlice.TextSlice
        assertEquals("https://example.com/article", headingSlice.blockLinkUrl)
        assertEquals(
            "https://example.com/article",
            AndroidStaticLayoutMeasurer.findLinkUrlAt(
                headingSlice,
                headingSlice.xPx + 4f,
                headingSlice.yPx + 4f,
            ),
        )
        val headingMatch = AndroidStaticLayoutMeasurer.findLinkMatchAt(
            headingSlice,
            headingSlice.xPx + 4f,
            headingSlice.yPx + 4f,
        )
        assertEquals("https://example.com/article", headingMatch?.url)
        assertTrue(headingMatch?.isBlockLink == true)
        val inlineMatch = AndroidStaticLayoutMeasurer.findClosestLinkMatchOnLine(
            links = listOf(InlineLinkSpan(start = 0, end = 5, url = "https://example.com/inline")),
            lineStart = 0,
            lineEnd = 10,
            layoutX = 12f,
            horizontalAtOffset = { idx -> idx * 10f },
        )
        assertEquals("https://example.com/inline", inlineMatch?.url)
        assertFalse(inlineMatch?.isBlockLink == true)
        assertNull(
            AndroidStaticLayoutMeasurer.findLinkUrlAt(
                headingSlice,
                headingSlice.xPx - 2f,
                headingSlice.yPx + 4f,
            ),
        )
        assertNull(
            AndroidStaticLayoutMeasurer.findLinkUrlAt(
                headingSlice,
                headingSlice.xPx + 4f,
                headingSlice.yPx + headingSlice.heightPx + 2f,
            ),
        )
    }

    @Test
    fun androidStaticLayoutMeasurer_matchLinkUrlAtOffsetHandlesBoundariesAndAdjacentLinks() {
        val links = listOf(
            InlineLinkSpan(start = 10, end = 15, url = "https://example.com/one"),
            InlineLinkSpan(start = 15, end = 20, url = "https://example.com/two"),
        )
        // 10px per char starting at 0f
        val horizontalAt: (Int) -> Float = { idx -> idx * 10f }

        // Interior of first link
        assertEquals(
            "https://example.com/one",
            AndroidStaticLayoutMeasurer.matchLinkUrlAtOffset(
                links = links,
                lineStart = 0,
                lineEnd = 30,
                offset = 12,
                layoutX = 122f,
                horizontalAtOffset = horizontalAt,
            ),
        )
        // Left half of start char (offset == 10, layoutX >= 100 - 1)
        assertEquals(
            "https://example.com/one",
            AndroidStaticLayoutMeasurer.matchLinkUrlAtOffset(
                links = links,
                lineStart = 0,
                lineEnd = 30,
                offset = 10,
                layoutX = 100f,
                horizontalAtOffset = horizontalAt,
            ),
        )
        // Before start char (offset == 10, layoutX < 100 - 1) -> null
        assertNull(
            AndroidStaticLayoutMeasurer.matchLinkUrlAtOffset(
                links = links,
                lineStart = 0,
                lineEnd = 30,
                offset = 10,
                layoutX = 95f,
                horizontalAtOffset = horizontalAt,
            ),
        )
        // Boundary between adjacent links [10, 15) and [15, 20):
        // Right half of char 14 (offset == 15, layoutX = 148 < 150 - 1) -> first link
        assertEquals(
            "https://example.com/one",
            AndroidStaticLayoutMeasurer.matchLinkUrlAtOffset(
                links = links,
                lineStart = 0,
                lineEnd = 30,
                offset = 15,
                layoutX = 148f,
                horizontalAtOffset = horizontalAt,
            ),
        )
        // Left half of char 15 (offset == 15, layoutX = 152 >= 150) -> second link
        assertEquals(
            "https://example.com/two",
            AndroidStaticLayoutMeasurer.matchLinkUrlAtOffset(
                links = links,
                lineStart = 0,
                lineEnd = 30,
                offset = 15,
                layoutX = 152f,
                horizontalAtOffset = horizontalAt,
            ),
        )
        // Right half of char 19 (offset == 20, layoutX <= 200 + 1) -> second link
        assertEquals(
            "https://example.com/two",
            AndroidStaticLayoutMeasurer.matchLinkUrlAtOffset(
                links = links,
                lineStart = 0,
                lineEnd = 30,
                offset = 20,
                layoutX = 200.5f,
                horizontalAtOffset = horizontalAt,
            ),
        )
        // Well past end of second link (offset == 20, layoutX > 201) -> null
        assertNull(
            AndroidStaticLayoutMeasurer.matchLinkUrlAtOffset(
                links = links,
                lineStart = 0,
                lineEnd = 30,
                offset = 20,
                layoutX = 205f,
                horizontalAtOffset = horizontalAt,
            ),
        )

        // Line-boundary isolation:
        // Link starting at lineEnd of line 0 ([10, 15)) must NOT trigger when tapping end of line 0 [0, 10)
        assertNull(
            AndroidStaticLayoutMeasurer.matchLinkUrlAtOffset(
                links = links,
                lineStart = 0,
                lineEnd = 10,
                offset = 10,
                layoutX = 100f,
                horizontalAtOffset = horizontalAt,
            ),
        )
        // Link ending at lineStart of line 1 ([10, 15)) must NOT trigger when tapping start of line 1 [15, 25)
        assertNull(
            AndroidStaticLayoutMeasurer.matchLinkUrlAtOffset(
                links = listOf(InlineLinkSpan(start = 10, end = 15, url = "https://example.com/one")),
                lineStart = 15,
                lineEnd = 25,
                offset = 15,
                layoutX = 0f,
                horizontalAtOffset = { 0f },
            ),
        )
    }

    @Test
    fun paginate_collapsesIntraQuoteSpacingAndCoalescesSameGroupQuoteBarRuns() {
        val fmt = ReaderFormatting(
            fontFamily = ReaderFontFamily.SERIF,
            fontSizeSp = 18,
            lineHeightMultiplier = 1.4f,
            horizontalMarginDp = MarginPreset.SMALL.horizontalDp,
            verticalMarginDp = MarginPreset.SMALL.verticalDp,
            justified = false,
        )
        val paragraphGapPx = (18f * PARAGRAPH_GAP_EM).roundToInt().coerceAtLeast(4)

        // 1. Multi-paragraph blockquote (same quoteGroupId = 1) vs adjacent separate blockquotes (groups 2 and 3)
        val multiParaQuote = listOf(
            DocBlock.Blockquote(RichText.plain("First quote paragraph."), quoteGroupId = 1),
            DocBlock.Blockquote(RichText.plain("Second quote paragraph."), quoteGroupId = 1),
        )
        val multiPaginated = engine.paginate(
            doc = ParsedDocument.create("q_multi", "Multi Quote", null, multiParaQuote),
            viewportWidthPx = 400,
            viewportHeightPx = 800,
            formatting = fmt,
            finalPageFooterReservePx = 0,
        )
        assertEquals(1, multiPaginated.pageCount)
        val multiSlices = multiPaginated.pages[0].items.filterIsInstance<PageSlice.TextSlice>()
        assertEquals(2, multiSlices.size)
        assertEquals(1, multiSlices[0].quoteGroupId)
        assertEquals(1, multiSlices[1].quoteGroupId)

        val intraGapPx = multiSlices[1].yPx - (multiSlices[0].yPx + multiSlices[0].heightPx)
        assertTrue(
            "Expected collapsed intra-quote gap ($intraGapPx) < paragraphGapPx ($paragraphGapPx)",
            intraGapPx < paragraphGapPx,
        )
        assertEquals((paragraphGapPx * 0.7f).roundToInt().coerceAtLeast(4), intraGapPx)

        val multiRuns = computePageQuoteBarRuns(multiPaginated.pages[0].items)
        assertEquals(1, multiRuns.size)
        assertEquals(multiSlices[0].quoteBarX, multiRuns[0].xPx)
        assertEquals(multiSlices[0].quoteBarWidthPx, multiRuns[0].widthPx)
        assertEquals(multiSlices[0].yPx, multiRuns[0].topPx)
        assertEquals(multiSlices[1].yPx + multiSlices[1].heightPx, multiRuns[0].bottomPx)

        // 2. Two adjacent separate blockquotes (distinct quoteGroupIds) do NOT merge and keep full spacing
        val separateQuotes = listOf(
            DocBlock.Blockquote(RichText.plain("Separate quote one."), quoteGroupId = 2),
            DocBlock.Blockquote(RichText.plain("Separate quote two."), quoteGroupId = 3),
        )
        val sepPaginated = engine.paginate(
            doc = ParsedDocument.create("q_sep", "Separate Quotes", null, separateQuotes),
            viewportWidthPx = 400,
            viewportHeightPx = 800,
            formatting = fmt,
            finalPageFooterReservePx = 0,
        )
        assertEquals(1, sepPaginated.pageCount)
        val sepSlices = sepPaginated.pages[0].items.filterIsInstance<PageSlice.TextSlice>()
        assertEquals(2, sepSlices.size)
        val sepGapPx = sepSlices[1].yPx - (sepSlices[0].yPx + sepSlices[0].heightPx)
        assertEquals(paragraphGapPx + (paragraphGapPx / 2), sepGapPx)

        val sepRuns = computePageQuoteBarRuns(sepPaginated.pages[0].items)
        assertEquals(2, sepRuns.size)
        assertEquals(sepSlices[0].yPx, sepRuns[0].topPx)
        assertEquals(sepSlices[0].yPx + sepSlices[0].heightPx, sepRuns[0].bottomPx)
        assertEquals(sepSlices[1].yPx, sepRuns[1].topPx)
        assertEquals(sepSlices[1].yPx + sepSlices[1].heightPx, sepRuns[1].bottomPx)

        // 3. Multi-paragraph blockquote split across 2 pages gets 1 continuous QuoteBarRun per page
        val longQuoteBlocks = (1..6).map { idx ->
            DocBlock.Blockquote(
                RichText.plain(
                    "Quoted paragraph $idx with enough words alpha beta gamma delta epsilon zeta eta theta to wrap onto multiple lines.",
                ),
                quoteGroupId = 7,
            )
        }
        val splitPaginated = engine.paginate(
            doc = ParsedDocument.create("q_split", "Split Quote", null, longQuoteBlocks),
            viewportWidthPx = 320,
            viewportHeightPx = 400,
            formatting = fmt,
            finalPageFooterReservePx = 0,
        )
        assertTrue("Expected quote to span at least 2 pages", splitPaginated.pageCount >= 2)
        for (page in splitPaginated.pages) {
            val pageSlices = page.items.filterIsInstance<PageSlice.TextSlice>()
            assertTrue(pageSlices.isNotEmpty())
            val runs = computePageQuoteBarRuns(page.items)
            assertEquals("Page ${page.pageIndex} should have 1 continuous QuoteBarRun", 1, runs.size)
            assertEquals(pageSlices.first().yPx, runs[0].topPx)
            assertEquals(pageSlices.last().yPx + pageSlices.last().heightPx, runs[0].bottomPx)
        }

        // 4. Default quoteGroupId = 0 blockquotes render their own bars without erroneously merging
        val zeroGroupQuotes = listOf(
            DocBlock.Blockquote(RichText.plain("Synthetic quote A.")),
            DocBlock.Blockquote(RichText.plain("Synthetic quote B.")),
        )
        val zeroPaginated = engine.paginate(
            doc = ParsedDocument.create("q_zero", "Zero Group", null, zeroGroupQuotes),
            viewportWidthPx = 400,
            viewportHeightPx = 800,
            formatting = fmt,
            finalPageFooterReservePx = 0,
        )
        val zeroSlices = zeroPaginated.pages[0].items.filterIsInstance<PageSlice.TextSlice>()
        assertEquals(2, zeroSlices.size)
        assertEquals(0, zeroSlices[0].quoteGroupId)
        assertEquals(0, zeroSlices[1].quoteGroupId)
        val zeroRuns = computePageQuoteBarRuns(zeroPaginated.pages[0].items)
        assertEquals(2, zeroRuns.size)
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
    fun paginate_capsWideScreenImageAndEmbedWidthsAndCentersThem() {
        val doc = ParsedDocument.create(
            docId = "wide_media_doc",
            title = "Wide Media",
            author = null,
            blocks = listOf(
                DocBlock.ImageBlock(
                    src = "https://example.com/large.png",
                    localPath = "/tmp/large.png",
                    alt = "Large",
                    intrinsicWidth = 2000,
                    intrinsicHeight = 1000,
                ),
                DocBlock.ImageBlock(
                    src = "https://example.com/small.png",
                    localPath = "/tmp/small.png",
                    alt = "Small",
                    intrinsicWidth = 100,
                    intrinsicHeight = 100,
                ),
                DocBlock.EmbedBlock(
                    kind = EmbedKind.YOUTUBE,
                    url = "https://youtube.com/watch?v=abc",
                    title = "Wide Video Title",
                    providerLabel = "YOUTUBE",
                    displayUrl = "youtube.com/watch?v=abc",
                    thumbnailSrc = "https://img.youtube.com/vi/abc/hqdefault.jpg",
                    thumbnailLocalPath = "/tmp/thumb.png",
                ),
            ),
        )
        val density = 2f
        val fmt = ReaderFormatting(horizontalMarginDp = 24, verticalMarginDp = 24)
        // Wide single-pane viewport: 1600px (800dp), contentWidth = 1600 - 96 = 1504px
        val paginated = engine.paginate(
            doc = doc,
            viewportWidthPx = 1600,
            viewportHeightPx = 2400,
            formatting = fmt,
            density = density,
            dualPane = false,
        )
        val allSlices = paginated.pages.flatMap { it.items }
        val images = allSlices.filterIsInstance<PageSlice.ImageSlice>()
        val embeds = allSlices.filterIsInstance<PageSlice.EmbedSlice>()
        assertEquals(2, images.size)
        assertEquals(1, embeds.size)

        val hPadPx = 48
        val contentWidthPx = 1600 - 2 * hPadPx

        // Large image capped to MAX_WIDE_IMAGE_WIDTH_DP * density = 440 * 2 = 880px and centered
        val largeImg = images[0]
        assertEquals(880, largeImg.widthPx)
        assertEquals(hPadPx + (contentWidthPx - 880) / 2, largeImg.xPx)

        // Small image (intrinsic 100px) capped to max(100*2, 240*2) = 480px and centered
        val smallImg = images[1]
        assertEquals(480, smallImg.widthPx)
        assertEquals(hPadPx + (contentWidthPx - 480) / 2, smallImg.xPx)

        // Embed card capped to MAX_WIDE_EMBED_WIDTH_DP * density = 480 * 2 = 960px and centered
        val embed = embeds[0]
        assertEquals(960, embed.widthPx)
        assertEquals(hPadPx + (contentWidthPx - 960) / 2, embed.xPx)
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
    fun paginate_inlineGlyphWithSmallBodyTextSize_clampsSafelyWithoutThrowing() {
        val doc = ParsedDocument.create(
            docId = "inline_glyph_small",
            title = "Inline Glyph Small",
            author = null,
            blocks = listOf(
                DocBlock.ImageBlock(
                    src = "glyph_zero.png",
                    intrinsicWidth = 0,
                    intrinsicHeight = 0,
                    isInlineGlyph = true,
                ),
                DocBlock.ImageBlock(
                    src = "glyph_wide.png",
                    intrinsicWidth = 120,
                    intrinsicHeight = 20,
                    isInlineGlyph = true,
                ),
                DocBlock.ImageBlock(
                    src = "glyph_tiny.png",
                    intrinsicWidth = 16,
                    intrinsicHeight = 16,
                    isInlineGlyph = true,
                ),
            ),
            toc = emptyList(),
        )

        // 14sp * 0.85 fontScale * 1.5 density = 17.85px -> glyphPx = 21 (< 24)
        val paginated = engine.paginate(
            doc = doc,
            viewportWidthPx = 480,
            viewportHeightPx = 800,
            formatting = ReaderFormatting(fontSizeSp = 14),
            density = 1.5f,
            scaledDensity = 1.5f * 0.85f,
            finalPageFooterReservePx = 0,
        )

        val imageSlices = paginated.pages.flatMap { it.items }.filterIsInstance<PageSlice.ImageSlice>()
        assertEquals(3, imageSlices.size)
        for (slice in imageSlices) {
            assertTrue("Expected positive width, got ${slice.widthPx}", slice.widthPx in 16..84)
            assertTrue("Expected clamped glyph height <= 21, got ${slice.heightPx}", slice.heightPx in 16..21)
        }
        // 0x0 intrinsic glyph keeps non-zero square fallback dimensions; wide glyph preserves width > height
        assertEquals(imageSlices[0].heightPx, imageSlices[0].widthPx)
        assertTrue(
            "Expected wide inline glyph to preserve wide aspect (${imageSlices[1].widthPx}x${imageSlices[1].heightPx})",
            imageSlices[1].widthPx > imageSlices[1].heightPx,
        )
    }

    @Test
    fun paginate_invalidatesCacheOnFontIdWeightAndGenerationAndRoutesBlockFonts() {
        val recorder = RecordingParagraphMeasurer()
        val recordingEngine = PageLayoutEngine(recorder)
        val doc = ParsedDocument.create(
            docId = "font_routing_doc",
            title = "Font Routing",
            author = "Alice",
            blocks = listOf(
                DocBlock.Heading(level = 1, text = RichText.plain("Heading One")),
                DocBlock.ArticleMeta(RichText.plain("Source · Alice · 3 min")),
                DocBlock.Paragraph(RichText.plain("Body paragraph text.")),
                DocBlock.CodeBlock("val x = 1"),
            ),
        )

        val fmtLiterataReg = ReaderFormatting(
            fontFamily = ReaderFontFamily.SERIF,
            fontId = "literata",
            fontWeight = EInkFontWeight.REGULAR,
            customFontGeneration = 1L,
        )
        val p1 = recordingEngine.paginate(doc, 480, 800, fmtLiterataReg)
        val callsAfter1 = recorder.callCount
        assertSame(p1, recordingEngine.paginate(doc, 480, 800, fmtLiterataReg))
        assertEquals(callsAfter1, recorder.callCount)

        val metaReq = recorder.capturedRequests.first { it.text.plainText.contains("Source") }
        assertEquals("lato", metaReq.style.fontId)
        assertEquals(EInkFontWeight.REGULAR, metaReq.style.fontWeight)
        assertEquals(1L, metaReq.style.customFontGeneration)

        val bodyReq1 = recorder.capturedRequests.first { it.text.plainText == "Body paragraph text." }
        assertEquals("literata", bodyReq1.style.fontId)
        assertEquals(EInkFontWeight.REGULAR, bodyReq1.style.fontWeight)
        assertEquals(1L, bodyReq1.style.customFontGeneration)

        // Changing fontId misses cache
        val p2 = recordingEngine.paginate(doc, 480, 800, fmtLiterataReg.copy(fontId = "bitter"))
        assertFalse(p2 === p1)
        assertEquals("bitter", recorder.capturedRequests.last { it.text.plainText == "Body paragraph text." }.style.fontId)

        // Changing fontWeight misses cache
        val p3 = recordingEngine.paginate(
            doc,
            480,
            800,
            fmtLiterataReg.copy(fontId = "bitter", fontWeight = EInkFontWeight.MEDIUM),
        )
        assertFalse(p3 === p2)
        assertEquals(
            EInkFontWeight.MEDIUM,
            recorder.capturedRequests.last { it.text.plainText == "Body paragraph text." }.style.fontWeight,
        )

        // Advancing customFontGeneration misses cache
        val p4 = recordingEngine.paginate(
            doc,
            480,
            800,
            fmtLiterataReg.copy(fontId = "bitter", fontWeight = EInkFontWeight.MEDIUM, customFontGeneration = 2L),
        )
        assertFalse(p4 === p3)
        assertEquals(
            2L,
            recorder.capturedRequests.last { it.text.plainText == "Body paragraph text." }.style.customFontGeneration,
        )

        // Bundled fonts keep uniform gen=0L across generation bumps without thrashing, while user fonts purge on bump and resist stale gen=1L calls
        val measurer = AndroidStaticLayoutMeasurer(context = null)
        measurer.resolveTypefaceOrNull("literata", EInkFontWeight.REGULAR, Typeface.BOLD, metaReq.style.customFontGeneration)
        measurer.resolveTypefaceOrNull("lato", EInkFontWeight.REGULAR, Typeface.NORMAL, metaReq.style.customFontGeneration)
        measurer.resolveTypefaceOrNull("literata", EInkFontWeight.REGULAR, Typeface.ITALIC, metaReq.style.customFontGeneration)
        assertEquals(3, measurer.cachedTypefaceCountForTest())
        measurer.resolveTypefaceOrNull("literata", EInkFontWeight.REGULAR, Typeface.NORMAL, 2L)
        assertEquals(4, measurer.cachedTypefaceCountForTest())
    }

    @Test
    fun androidStaticLayoutMeasurer_cachesTypefacesRoutesMonoPoolsPaintMergesSpansAndPreservesGen2() {
        val userFont = EInkFontFamily(
            id = "user_custom_serif",
            displayName = "Custom Serif",
            category = EInkFontCategory.SERIF,
            isUserFont = true,
            supportsMedium = true,
            source = EInkFontSource.CustomFiles(File("custom.ttf"), supportsMedium = true),
        )
        val userMonoFont = EInkFontFamily(
            id = "user_custom_mono",
            displayName = "Custom Mono",
            category = EInkFontCategory.MONO,
            isUserFont = true,
            supportsMedium = true,
            source = EInkFontSource.CustomFiles(File("custom_mono.ttf"), supportsMedium = true),
        )
        val loaderCalls = mutableListOf<Triple<String, EInkFontWeight, Int>>()
        val typefaces = HashMap<Triple<String, EInkFontWeight, Int>, Typeface>()
        val measurer = AndroidStaticLayoutMeasurer(
            context = null,
            userFontsProvider = { listOf(userFont, userMonoFont) },
            typefaceLoader = { family, weight, style ->
                val triple = Triple(family.id, weight, style)
                loaderCalls += triple
                typefaces.getOrPut(triple) { allocateTestTypeface() }
            },
        )

        // Non-null Typeface resolution + cache hit
        val firstTf = measurer.resolveTypefaceOrNull("user_custom_serif", EInkFontWeight.REGULAR, Typeface.NORMAL, 1L)
        val secondTf = measurer.resolveTypefaceOrNull("user_custom_serif", EInkFontWeight.REGULAR, Typeface.NORMAL, 1L)
        assertNotNull(firstTf)
        assertSame(firstTf, secondTf)
        assertEquals(1, loaderCalls.size)

        // Generation 2L purges gen=1L user font, keeps bundled fonts (gen=0L), and stale gen=1L does NOT wipe gen=2L
        val bundledTf = measurer.resolveTypefaceOrNull("literata", EInkFontWeight.REGULAR, Typeface.NORMAL, 1L)
        val userGen2 = measurer.resolveTypefaceOrNull("user_custom_serif", EInkFontWeight.REGULAR, Typeface.BOLD, 2L)
        assertNotNull(bundledTf)
        assertNotNull(userGen2)
        assertFalse(measurer.isTypefaceCachedForTest("user_custom_serif", EInkFontWeight.REGULAR, Typeface.NORMAL, isUserFont = true, customFontGeneration = 1L))
        assertTrue(measurer.isTypefaceCachedForTest("user_custom_serif", EInkFontWeight.REGULAR, Typeface.BOLD, isUserFont = true, customFontGeneration = 2L))
        assertTrue(measurer.isTypefaceCachedForTest("literata", EInkFontWeight.REGULAR, Typeface.NORMAL, isUserFont = false, customFontGeneration = 0L))

        // Interleave stale gen=1L call -> gen=2L user font AND bundled font MUST remain cached
        measurer.resolveTypefaceOrNull("user_custom_serif", EInkFontWeight.REGULAR, Typeface.ITALIC, 1L)
        assertTrue(measurer.isTypefaceCachedForTest("user_custom_serif", EInkFontWeight.REGULAR, Typeface.BOLD, isUserFont = true, customFontGeneration = 2L))
        assertTrue(measurer.isTypefaceCachedForTest("literata", EInkFontWeight.REGULAR, Typeface.NORMAL, isUserFont = false, customFontGeneration = 0L))

        // MONO code-block routing
        val nonMonoCodeStyle = measurer.resolveMeasurementStyle(
            MeasureRequest(
                text = RichText.plain("code"),
                maxWidthPx = 400,
                style = BlockTextStyle(
                    fontFamily = ReaderFontFamily.SERIF,
                    fontId = "user_custom_serif",
                    fontWeight = EInkFontWeight.MEDIUM,
                    textSizePx = 24f,
                    lineHeightMultiplier = 1.2f,
                    isCodeBlock = true,
                    customFontGeneration = 2L,
                ),
            ),
        )
        assertEquals(EInkFontCatalog.DEFAULT_READING_MONO_ID, nonMonoCodeStyle.effectiveFontId)
        assertEquals(EInkFontWeight.REGULAR, nonMonoCodeStyle.effectiveWeight)

        val monoCodeStyle = measurer.resolveMeasurementStyle(
            MeasureRequest(
                text = RichText.plain("code"),
                maxWidthPx = 400,
                style = BlockTextStyle(
                    fontFamily = ReaderFontFamily.MONO,
                    fontId = "user_custom_mono",
                    fontWeight = EInkFontWeight.MEDIUM,
                    textSizePx = 24f,
                    lineHeightMultiplier = 1.2f,
                    isCodeBlock = true,
                    customFontGeneration = 2L,
                ),
            ),
        )
        assertEquals("user_custom_mono", monoCodeStyle.effectiveFontId)
        assertEquals(EInkFontWeight.MEDIUM, monoCodeStyle.effectiveWeight)

        // forLayoutPass / obtainTextPaint pools TextPaint instances cleanly
        measurer.forLayoutPass()
        val paintPool = HashMap<AndroidStaticLayoutMeasurer.PaintKey, TextPaint>()
        val paint1 = measurer.obtainTextPaint(nonMonoCodeStyle, 24f, paintPool)
        val paint2 = measurer.obtainTextPaint(nonMonoCodeStyle, 24f, paintPool)
        assertSame(paint1, paint2)
        assertEquals(1, paintPool.size)

        // InlineWeightStyleSpan flag merging & pre-resolved Typeface selection without invoking loader
        val boldTf = allocateTestTypeface()
        val italicTf = allocateTestTypeface()
        val boldItalicTf = allocateTestTypeface()
        val callsBeforeSpan = loaderCalls.size
        assertEquals(
            Typeface.BOLD,
            AndroidStaticLayoutMeasurer.InlineWeightStyleSpan.mergeStyleFlags(
                baseStyle = Typeface.NORMAL,
                existingStyleFlags = Typeface.NORMAL,
                styleFlag = Typeface.BOLD,
            ),
        )
        assertEquals(
            Typeface.BOLD_ITALIC,
            AndroidStaticLayoutMeasurer.InlineWeightStyleSpan.mergeStyleFlags(
                baseStyle = Typeface.NORMAL,
                existingStyleFlags = Typeface.BOLD,
                styleFlag = Typeface.ITALIC,
            ),
        )
        assertSame(
            boldItalicTf,
            AndroidStaticLayoutMeasurer.InlineWeightStyleSpan.selectTypefaceFor(
                baseStyle = Typeface.BOLD,
                existingStyleFlags = Typeface.NORMAL,
                styleFlag = Typeface.ITALIC,
                boldTypeface = boldTf,
                italicTypeface = italicTf,
                boldItalicTypeface = boldItalicTf,
            ),
        )
        val span = AndroidStaticLayoutMeasurer.InlineWeightStyleSpan(
            styleFlag = Typeface.BOLD,
            baseStyle = Typeface.NORMAL,
            boldTypeface = boldTf,
            italicTypeface = italicTf,
            boldItalicTypeface = boldItalicTf,
        )
        span.updateDrawState(TextPaint())
        span.updateMeasureState(TextPaint())
        assertEquals(callsBeforeSpan, loaderCalls.size)

        // Bounded LRU eviction at MAX_TYPEFACE_CACHE_ENTRIES (48)
        for (idx in 0 until 60) {
            measurer.resolveTypefaceOrNull(
                fontId = "user_custom_serif",
                fontWeight = if (idx % 2 == 0) EInkFontWeight.REGULAR else EInkFontWeight.MEDIUM,
                style = idx % 4,
                customFontGeneration = (10 + idx).toLong(),
            )
        }
        assertTrue(measurer.cachedTypefaceCountForTest() <= AndroidStaticLayoutMeasurer.MAX_TYPEFACE_CACHE_ENTRIES)
    }

    @Test
    fun paginate_propagatesImageLinkUrlAndContentStampTracksBodyAndImageLinks() {
        val fmt = ReaderFormatting(
            fontFamily = ReaderFontFamily.SERIF,
            fontSizeSp = 18,
            lineHeightMultiplier = 1.4f,
            horizontalMarginDp = MarginPreset.SMALL.horizontalDp,
            verticalMarginDp = MarginPreset.SMALL.verticalDp,
            justified = false,
        )

        val imgWithoutLink = DocBlock.ImageBlock(
            src = "https://img.example.com/pic.png",
            intrinsicWidth = 400,
            intrinsicHeight = 200,
            linkUrl = null,
        )
        val imgWithLink = imgWithoutLink.copy(linkUrl = "https://example.com/pic-target")
        val paraWithoutLinks = DocBlock.Paragraph(RichText.plain("See details here."))
        val paraWithLinks = DocBlock.Paragraph(
            RichText(
                plainText = "See details here.",
                links = listOf(InlineLinkSpan(4, 11, "https://example.com/details")),
            ),
        )

        val docImgNoLink = ParsedDocument.create(
            docId = "stamp_links",
            title = "Stamp",
            author = null,
            blocks = listOf(imgWithoutLink, paraWithoutLinks),
        )
        val docImgWithLink = ParsedDocument.create(
            docId = "stamp_links",
            title = "Stamp",
            author = null,
            blocks = listOf(imgWithLink, paraWithoutLinks),
        )
        val docParaWithLinks = ParsedDocument.create(
            docId = "stamp_links",
            title = "Stamp",
            author = null,
            blocks = listOf(imgWithLink, paraWithLinks),
        )

        assertFalse(
            PageLayoutEngine.computeContentStamp(docImgNoLink) ==
                PageLayoutEngine.computeContentStamp(docImgWithLink),
        )
        assertFalse(
            PageLayoutEngine.computeContentStamp(docImgWithLink) ==
                PageLayoutEngine.computeContentStamp(docParaWithLinks),
        )

        val paginated = engine.paginate(docImgWithLink, 320, 600, fmt)
        val imgSlice = paginated.pages[0].items.filterIsInstance<PageSlice.ImageSlice>().single()
        assertEquals("https://example.com/pic-target", imgSlice.linkUrl)
    }

    @Test
    fun androidStaticLayoutMeasurer_findClosestLinkMatchOnLineHandlesSlopAdjacentTieBreakAndRtl() {
        val horizontalAt: (Int) -> Float = { idx -> idx * 10f }

        // 1. Short link [10, 12) (x = 100..120): exact interior, within 12px slop, and out-of-slop miss
        val shortLinks = listOf(InlineLinkSpan(start = 10, end = 12, url = "https://example.com/short"))
        val exactHit = AndroidStaticLayoutMeasurer.findClosestLinkMatchOnLine(
            links = shortLinks,
            lineStart = 0,
            lineEnd = 30,
            layoutX = 110f,
            horizontalSlopPx = 12f,
            horizontalAtOffset = horizontalAt,
        )
        assertEquals("https://example.com/short", exactHit?.url)
        assertEquals(0f, exactHit?.distanceSq ?: -1f, 0.001f)

        val slopHit = AndroidStaticLayoutMeasurer.findClosestLinkMatchOnLine(
            links = shortLinks,
            lineStart = 0,
            lineEnd = 30,
            layoutX = 128f,
            horizontalSlopPx = 12f,
            horizontalAtOffset = horizontalAt,
        )
        assertEquals("https://example.com/short", slopHit?.url)
        assertEquals(64f, slopHit?.distanceSq ?: -1f, 0.001f)

        assertNull(
            AndroidStaticLayoutMeasurer.findClosestLinkMatchOnLine(
                links = shortLinks,
                lineStart = 0,
                lineEnd = 30,
                layoutX = 140f,
                horizontalSlopPx = 12f,
                horizontalAtOffset = horizontalAt,
            ),
        )

        // 2. Nearby links [5, 8) (50..80) and [12, 16) (120..160): tie-breaker selects closer link
        val nearbyLinks = listOf(
            InlineLinkSpan(start = 5, end = 8, url = "https://example.com/first"),
            InlineLinkSpan(start = 12, end = 16, url = "https://example.com/second"),
        )
        assertEquals(
            "https://example.com/first",
            AndroidStaticLayoutMeasurer.findClosestLinkMatchOnLine(
                links = nearbyLinks,
                lineStart = 0,
                lineEnd = 30,
                layoutX = 95f,
                horizontalSlopPx = 30f,
                horizontalAtOffset = horizontalAt,
            )?.url,
        )
        assertEquals(
            "https://example.com/second",
            AndroidStaticLayoutMeasurer.findClosestLinkMatchOnLine(
                links = nearbyLinks,
                lineStart = 0,
                lineEnd = 30,
                layoutX = 105f,
                horizontalSlopPx = 30f,
                horizontalAtOffset = horizontalAt,
            )?.url,
        )

        // 3. Line-boundary isolation excludes [20, 25) from line [0, 20)
        assertNull(
            AndroidStaticLayoutMeasurer.findClosestLinkMatchOnLine(
                links = listOf(InlineLinkSpan(start = 20, end = 25, url = "https://example.com/next-line")),
                lineStart = 0,
                lineEnd = 20,
                layoutX = 200f,
                horizontalSlopPx = 12f,
                horizontalAtOffset = horizontalAt,
            ),
        )

        // 4. RTL reversed X coordinates (segStart at 200f, segEnd at 100f)
        val rtlHorizontalAt: (Int) -> Float = { idx -> (30 - idx) * 10f }
        val rtlLinks = listOf(InlineLinkSpan(start = 10, end = 20, url = "https://example.com/rtl"))
        val rtlInterior = AndroidStaticLayoutMeasurer.findClosestLinkMatchOnLine(
            links = rtlLinks,
            lineStart = 0,
            lineEnd = 30,
            layoutX = 150f,
            horizontalSlopPx = 10f,
            horizontalAtOffset = rtlHorizontalAt,
        )
        assertEquals("https://example.com/rtl", rtlInterior?.url)
        assertEquals(0f, rtlInterior?.distanceSq ?: -1f, 0.001f)

        val rtlSlop = AndroidStaticLayoutMeasurer.findClosestLinkMatchOnLine(
            links = rtlLinks,
            lineStart = 0,
            lineEnd = 30,
            layoutX = 95f,
            horizontalSlopPx = 10f,
            horizontalAtOffset = rtlHorizontalAt,
        )
        assertEquals("https://example.com/rtl", rtlSlop?.url)
        assertEquals(25f, rtlSlop?.distanceSq ?: -1f, 0.001f)
    }

    @Test
    fun paginate_socialEmbedCardsMeasureBodyRespectBudgetCapThumbsAndInvalidateStamp() {
        val recorder = RecordingParagraphMeasurer()
        val recordingEngine = PageLayoutEngine(recorder)
        val fmt = ReaderFormatting(
            fontFamily = ReaderFontFamily.SERIF,
            fontSizeSp = 18,
            lineHeightMultiplier = 1.6f, // clamped to 1.45f for social card body
            horizontalMarginDp = MarginPreset.SMALL.horizontalDp,
            verticalMarginDp = MarginPreset.SMALL.verticalDp,
            justified = true, // social body must stay flush-left (justify = false)
        )
        val density = 1.5f
        val bodyText = "Offline social embed body with an inline link inside the card."
        val linkStart = bodyText.indexOf("inline link")
        val linkEnd = linkStart + "inline link".length
        val socialLink = InlineLinkSpan(linkStart, linkEnd, "https://example.com/spec")
        val socialUncached = DocBlock.EmbedBlock(
            kind = EmbedKind.SOCIAL,
            url = "https://bsky.app/profile/alice.bsky.social/post/3k2xyz",
            title = null,
            providerLabel = "Bluesky",
            displayUrl = "bsky.app/profile/alice.bsky.social/post/3k2xyz",
            thumbnailSrc = "https://cdn.example.com/photo.jpg",
            thumbnailLocalPath = null,
            authorLabel = "Alice (@alice.bsky.social)",
            quoteBody = RichText(plainText = bodyText, links = listOf(socialLink)),
            footerMeta = "Nov 18, 2024",
        )
        val socialCached = socialUncached.copy(thumbnailLocalPath = "/cache/social_photo.v2.png")

        assertEquals(bodyText.length, socialUncached.charLength())
        assertEquals(1, socialUncached.copy(quoteBody = null).charLength())

        val docUncached = ParsedDocument.create("social_card", "Social", null, listOf(socialUncached))
        val docCached = ParsedDocument.create("social_card", "Social", null, listOf(socialCached))

        val paginatedUncached = recordingEngine.paginate(
            doc = docUncached,
            viewportWidthPx = 480,
            viewportHeightPx = 800,
            formatting = fmt,
            density = density,
            scaledDensity = density,
            finalPageFooterReservePx = 0,
        )
        val sliceUncached = paginatedUncached.pages[0].items.filterIsInstance<PageSlice.EmbedSlice>().single()
        assertEquals(0, sliceUncached.thumbnailHeightPx)
        assertNull(sliceUncached.thumbnailLocalPath)
        assertEquals("Alice (@alice.bsky.social)", sliceUncached.authorLabel)
        assertEquals("Nov 18, 2024", sliceUncached.footerMeta)
        assertNotNull(sliceUncached.measuredBody)
        assertEquals(0, sliceUncached.bodyFirstLine)
        assertTrue(sliceUncached.bodyLastLine >= 0)
        assertEquals(bodyText, sliceUncached.bodyPlainText)
        assertEquals(listOf(socialLink), sliceUncached.bodyLinks)

        val metrics = EmbedCardMetrics.from(18f * density, density)
        assertEquals(metrics.paddingPx + metrics.smallLinePx + metrics.bodyGapPx, sliceUncached.bodyTopOffsetPx)
        assertEquals(metrics.socialTextAreaHeightPx(sliceUncached.bodyHeightPx), sliceUncached.heightPx)

        val socialReq = recorder.capturedRequests.single()
        assertEquals((18f * density * 0.94f).coerceAtLeast(10f), socialReq.style.textSizePx, 0.01f)
        assertEquals(1.45f, socialReq.style.lineHeightMultiplier, 0.001f)
        assertFalse(socialReq.style.justify)
        assertEquals(sliceUncached.widthPx - 2 * metrics.paddingPx, socialReq.maxWidthPx)

        // Cached thumbnail reserves <= 35% of fullPageBudgetPx
        val paginatedCached = recordingEngine.paginate(
            doc = docCached,
            viewportWidthPx = 480,
            viewportHeightPx = 800,
            formatting = fmt,
            density = density,
            scaledDensity = density,
            finalPageFooterReservePx = 0,
        )
        val sliceCached = paginatedCached.pages[0].items.filterIsInstance<PageSlice.EmbedSlice>().single()
        val vPad = (fmt.verticalMarginDp * density).roundToInt().coerceIn(6, (800 * 0.25f).roundToInt())
        val fullBudget = 800 - 2 * vPad
        assertTrue(sliceCached.thumbnailHeightPx in 1..((fullBudget * 0.35f).toInt()))
        assertEquals("/cache/social_photo.v2.png", sliceCached.thumbnailLocalPath)
        assertEquals(
            sliceCached.thumbnailHeightPx + metrics.paddingPx + metrics.smallLinePx + metrics.bodyGapPx,
            sliceCached.bodyTopOffsetPx,
        )

        // Long quoteBody truncates cleanly to maxCardHeight (88% budget) and drops thumb if < 36dp remains
        val longBody = (1..80).joinToString(" ") { "SocialToken$it" }
        val longLink = InlineLinkSpan(longBody.indexOf("SocialToken79"), longBody.length, "https://example.com/end")
        val longSocial = socialCached.copy(quoteBody = RichText(longBody, links = listOf(longLink)))
        val longDoc = ParsedDocument.create("long_social", "Long Social", null, listOf(longSocial))
        val longPaginated = recordingEngine.paginate(
            doc = longDoc,
            viewportWidthPx = 320,
            viewportHeightPx = 360,
            formatting = fmt,
            density = 1f,
            scaledDensity = 1f,
            finalPageFooterReservePx = 0,
        )
        val longSlice = longPaginated.pages[0].items.filterIsInstance<PageSlice.EmbedSlice>().single()
        val longMaxH = ((360 - 2 * fmt.verticalMarginDp) * 0.88f).roundToInt()
        val longMetrics = EmbedCardMetrics.from(18f, 1f)
        assertTrue(longSlice.heightPx <= longMaxH)
        assertEquals(longMetrics.socialTextAreaHeightPx(longSlice.bodyHeightPx), longSlice.heightPx)
        assertTrue(
            longSlice.bodyTopOffsetPx + longSlice.bodyHeightPx + longMetrics.bodyGapPx +
                longMetrics.smallLinePx + longMetrics.paddingPx <= longSlice.heightPx,
        )
        assertEquals(0, longSlice.thumbnailHeightPx)
        assertTrue(longSlice.bodyPlainText!!.length < longBody.length)
        assertTrue("Link on truncated tail must be filtered out", longSlice.bodyLinks.isEmpty())

        // Exact boundary regression: a line that fits maxCardHeight - socialBaseH - 1px (within second bodyGapPx)
        // must drop cleanly to the prior line so footer never clips bottom padding/border.
        val exactMetrics = EmbedCardMetrics.from(18f, 1f)
        val exactMaxH = ((360 - 2 * fmt.verticalMarginDp) * 0.88f).roundToInt()
        val forbiddenBodyPx = exactMaxH - exactMetrics.socialTextAreaHeightPx(0)
        val boundaryEngine = PageLayoutEngine(
            object : ParagraphMeasurer {
                override fun measure(request: MeasureRequest): MeasuredParagraph = object : MeasuredParagraph {
                    private val tops = intArrayOf(0, forbiddenBodyPx - exactMetrics.bodyGapPx - 2)
                    private val bottoms = intArrayOf(forbiddenBodyPx - exactMetrics.bodyGapPx - 2, forbiddenBodyPx)
                    override val lineCount: Int = 2
                    override val totalHeightPx: Int = bottoms.last()
                    override val renderHandle: Any? = null
                    override fun getLineTop(line: Int): Int = tops[line]
                    override fun getLineBottom(line: Int): Int = bottoms[line]
                    override fun getLineCharStart(line: Int): Int = if (line == 0) 0 else 10
                    override fun getLineCharEnd(line: Int): Int = if (line == 0) 10 else request.text.length
                }
            },
        )
        val boundarySlice = boundaryEngine.paginate(
            doc = ParsedDocument.create(
                "boundary_social",
                "Boundary",
                null,
                listOf(socialUncached.copy(quoteBody = RichText.plain("LineZeroXX LineOneOverflow"))),
            ),
            viewportWidthPx = 320,
            viewportHeightPx = 360,
            formatting = fmt,
            density = 1f,
            scaledDensity = 1f,
            finalPageFooterReservePx = 0,
        ).pages[0].items.filterIsInstance<PageSlice.EmbedSlice>().single()
        assertEquals(0, boundarySlice.bodyLastLine)
        assertEquals(exactMetrics.socialTextAreaHeightPx(boundarySlice.bodyHeightPx), boundarySlice.heightPx)
        assertTrue(boundarySlice.heightPx <= exactMaxH)

        // Photo-only social card (quoteBody == null, title == null, author/footer present) reserves bodyGapPx
        val mediaOnlySocial = socialCached.copy(title = null, quoteBody = null)
        val mediaOnlySlice = recordingEngine.paginate(
            doc = ParsedDocument.create("photo_only_social", "Photo", null, listOf(mediaOnlySocial)),
            viewportWidthPx = 480,
            viewportHeightPx = 800,
            formatting = fmt,
            density = density,
            scaledDensity = density,
            finalPageFooterReservePx = 0,
        ).pages[0].items.filterIsInstance<PageSlice.EmbedSlice>().single()
        assertTrue(mediaOnlySlice.thumbnailHeightPx > 0)
        assertEquals(mediaOnlySlice.thumbnailHeightPx + metrics.socialTextAreaHeightPx(0), mediaOnlySlice.heightPx)

        // ContentStamp invalidates on authorLabel, footerMeta, quoteBody text, and quoteBody links
        val baseStamp = PageLayoutEngine.computeContentStamp(docUncached)
        assertFalse(baseStamp == PageLayoutEngine.computeContentStamp(docCached))
        assertFalse(baseStamp == PageLayoutEngine.computeContentStamp(ParsedDocument.create("social_card", "Social", null, listOf(socialUncached.copy(authorLabel = "Other")))))
        assertFalse(baseStamp == PageLayoutEngine.computeContentStamp(ParsedDocument.create("social_card", "Social", null, listOf(socialUncached.copy(footerMeta = "Nov 19, 2024")))))
        assertFalse(baseStamp == PageLayoutEngine.computeContentStamp(ParsedDocument.create("social_card", "Social", null, listOf(socialUncached.copy(quoteBody = RichText(bodyText, links = emptyList()))))))
        assertFalse(baseStamp == PageLayoutEngine.computeContentStamp(ParsedDocument.create("social_card", "Social", null, listOf(socialUncached.copy(quoteBody = RichText.plain("Changed body"))))))
    }

    @Test
    fun androidStaticLayoutMeasurer_sharedFindLinkMatchAtHandlesInvalidAndBlockLinkBounds() {
        val mp = DeterministicTestMeasurer().measure(
            MeasureRequest(
                text = RichText.plain("Tap here"),
                style = BlockTextStyle(ReaderFontFamily.SERIF, 24f, 1.3f),
                maxWidthPx = 200,
            ),
        )
        // Out-of-bounds line range / zero width returns null cleanly
        assertNull(
            AndroidStaticLayoutMeasurer.findLinkMatchAt(
                measuredParagraph = mp,
                firstLine = 0,
                lastLine = -1,
                xPx = 10,
                yPx = 10,
                widthPx = 100,
                heightPx = 40,
                links = listOf(InlineLinkSpan(0, 3, "https://example.com")),
                blockLinkUrl = null,
                tapX = 20f,
                tapY = 20f,
            ),
        )
        // Block link respects bounds
        val blockHit = AndroidStaticLayoutMeasurer.findLinkMatchAt(
            measuredParagraph = mp,
            firstLine = 0,
            lastLine = 0,
            xPx = 10,
            yPx = 10,
            widthPx = 100,
            heightPx = 40,
            links = emptyList(),
            blockLinkUrl = "https://example.com/card",
            tapX = 50f,
            tapY = 30f,
        )
        assertEquals("https://example.com/card", blockHit?.url)
        assertTrue(blockHit?.isBlockLink == true)
    }

    @Test
    fun `LinkAccentSpan applies non-zero color at draw time without invalidating pagination cache`() {
        val span = LinkAccentSpan()
        val assignedColors = mutableListOf<Int>()
        val paint = object : TextPaint() {
            override fun setColor(color: Int) {
                assignedColors += color
            }
        }

        span.updateDrawState(paint)
        assertTrue(assignedColors.isEmpty())

        val measurer = AndroidStaticLayoutMeasurer(context = null)
        val emittedSpans = mutableListOf<Triple<Any, Int, Int>>()
        measurer.buildSpannable(
            rich = RichText(
                plainText = "Read more here",
                links = listOf(InlineLinkSpan(start = 5, end = 9, url = "https://example.com")),
            ),
            baseFontId = "literata",
            baseFontWeight = EInkFontWeight.REGULAR,
            baseStyle = Typeface.NORMAL,
            codeFontId = "hack",
            codeFontWeight = EInkFontWeight.REGULAR,
            customFontGeneration = 0L,
            onSpanAdded = { addedSpan, start, end ->
                emittedSpans += Triple(addedSpan, start, end)
            },
        )
        assertTrue(emittedSpans.any { it.first is UnderlineSpan && it.second == 5 && it.third == 9 })
        val addedAccentSpans = emittedSpans.mapNotNull {
            val accentSpan = it.first as? LinkAccentSpan ?: return@mapNotNull null
            assertEquals(5, it.second)
            assertEquals(9, it.third)
            accentSpan
        }
        assertEquals(1, addedAccentSpans.size)

        val secondAccentSpan = LinkAccentSpan()
        val fakeSpanned = object : Spanned {
            override val length: Int = 14
            override fun get(index: Int): Char = 'a'
            override fun subSequence(startIndex: Int, endIndex: Int): CharSequence = ""
            @Suppress("UNCHECKED_CAST")
            override fun <T : Any?> getSpans(start: Int, end: Int, type: Class<T>?): Array<T> =
                if (type == LinkAccentSpan::class.java) {
                    arrayOf(addedAccentSpans.first(), secondAccentSpan) as Array<T>
                } else {
                    emptyArray<Any>() as Array<T>
                }
            override fun getSpanStart(tag: Any?): Int = 0
            override fun getSpanEnd(tag: Any?): Int = 0
            override fun getSpanFlags(tag: Any?): Int = 0
            override fun nextSpanTransition(start: Int, limit: Int, type: Class<*>?): Int = limit
        }

        val dayAccent = 0xFF000000.toInt()
        AndroidStaticLayoutMeasurer.applyLinkColorToSpanned(fakeSpanned, dayAccent)
        addedAccentSpans.first().updateDrawState(paint)
        secondAccentSpan.updateDrawState(paint)
        assertEquals(listOf(dayAccent, dayAccent), assignedColors)

        val navyAccent = 0xFF1A4D7C.toInt()
        AndroidStaticLayoutMeasurer.applyLinkColorToSpanned(fakeSpanned, navyAccent)
        secondAccentSpan.updateDrawState(paint)
        assertEquals(navyAccent, assignedColors.last())
    }

    @Test
    fun `paginate maps DocBlocks to TextSliceRole and preserves color-agnostic CacheKey`() {
        val blocks = listOf(
            DocBlock.Heading(level = 1, text = RichText.plain("Article Heading")),
            DocBlock.ArticleMeta(text = RichText.plain("Jane Doe · 5 min")),
            DocBlock.Paragraph(text = RichText.plain("Primary body paragraph text for role verification.")),
            DocBlock.Paragraph(text = RichText.plain("Figure 1 caption text."), isCaption = true),
            DocBlock.Blockquote(text = RichText.plain("Quoted passage text.")),
            DocBlock.CodeBlock(code = "val x = 42\nprintln(x)"),
        )
        val doc = ParsedDocument(
            docId = "roles-doc",
            title = "Roles Doc",
            author = "Jane Doe",
            blocks = blocks,
            toc = emptyList(),
            totalChars = 200,
        )
        val fmt = ReaderFormatting()
        val firstPass = engine.paginate(
            doc = doc,
            viewportWidthPx = 420,
            viewportHeightPx = 700,
            formatting = fmt,
            finalPageFooterReservePx = 0,
        )
        val secondPass = engine.paginate(
            doc = doc,
            viewportWidthPx = 420,
            viewportHeightPx = 700,
            formatting = fmt,
            finalPageFooterReservePx = 0,
        )
        assertSame(firstPass, secondPass)

        val textSlices = firstPass.pages.flatMap { it.items }.filterIsInstance<PageSlice.TextSlice>()
        assertEquals(
            listOf(
                TextSliceRole.HEADING,
                TextSliceRole.META,
                TextSliceRole.BODY,
                TextSliceRole.CAPTION,
                TextSliceRole.BLOCKQUOTE,
                TextSliceRole.CODE_BLOCK,
            ),
            textSlices.map { it.role },
        )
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
    fun `publisherStyles textSizing scales off user fontSizeSp clamps and toggles cleanly`() {
        val recording = RecordingParagraphMeasurer()
        val localEngine = PageLayoutEngine(recording)
        val doc = ParsedDocument.create(
            docId = "pub_size",
            title = "Size",
            author = null,
            blocks = listOf(
                DocBlock.Paragraph(
                    text = RichText.plain("Entry Title"),
                    publisherStyle = PublisherBlockStyle(fontSizeScale = 1.20f),
                ),
                DocBlock.Paragraph(
                    text = RichText.plain("Normal body paragraph."),
                ),
            ),
        )

        val fmtOn16 = ReaderFormatting(fontSizeSp = 16, publisherStyles = PublisherStyleOptions(textSizing = true))
        localEngine.paginate(doc, 480, 800, fmtOn16, density = 1.5f, scaledDensity = 1.5f, finalPageFooterReservePx = 0)
        val titleSize16 = recording.capturedRequests[0].style.textSizePx
        val bodySize16 = recording.capturedRequests[1].style.textSizePx
        assertEquals(bodySize16 * 1.20f, titleSize16, 0.01f)

        recording.capturedRequests.clear()
        val fmtOn20 = ReaderFormatting(fontSizeSp = 20, publisherStyles = PublisherStyleOptions(textSizing = true))
        localEngine.paginate(doc, 480, 800, fmtOn20, density = 1.5f, scaledDensity = 1.5f, finalPageFooterReservePx = 0)
        val titleSize20 = recording.capturedRequests[0].style.textSizePx
        val bodySize20 = recording.capturedRequests[1].style.textSizePx
        assertEquals(bodySize20 * 1.20f, titleSize20, 0.01f)
        assertTrue(titleSize20 > titleSize16)

        recording.capturedRequests.clear()
        val fmtOff = ReaderFormatting(fontSizeSp = 16, publisherStyles = PublisherStyleOptions(textSizing = false))
        localEngine.paginate(doc, 480, 800, fmtOff, density = 1.5f, scaledDensity = 1.5f, finalPageFooterReservePx = 0)
        assertEquals(recording.capturedRequests[1].style.textSizePx, recording.capturedRequests[0].style.textSizePx, 0.01f)
    }

    @Test
    fun `publisherStyles textTransform and smallCaps preserve length on German eszett and toggle cleanly`() {
        val measurer = AndroidStaticLayoutMeasurer(context = null)
        val rich = RichText(
            plainText = "entry straße mixed Title",
            spans = listOf(
                InlineStyleSpan(0, 12, InlineStyle.UPPERCASE, fromCss = true),
                InlineStyleSpan(13, 18, InlineStyle.CAPITALIZE, fromCss = true),
                InlineStyleSpan(19, 24, InlineStyle.SMALL_CAPS, fromCss = true),
            ),
        )

        val (transformedOn, smallCapsRanges) = measurer.transformDisplayText(rich, applyPublisherTextTransform = true)
        assertEquals("entry straße".length, transformedOn.substring(0, 12).length)
        assertEquals("ENTRY STRAßE Mixed TITLE", transformedOn)
        assertEquals(rich.plainText.length, transformedOn.length)
        assertEquals(listOf(20..23), smallCapsRanges)

        val (transformedOff, rangesOff) = measurer.transformDisplayText(rich, applyPublisherTextTransform = false)
        assertEquals(rich.plainText, transformedOff)
        assertTrue(rangesOff.isEmpty())

        val spansOn = mutableListOf<Triple<Any, Int, Int>>()
        measurer.buildSpannable(
            rich = rich,
            baseFontId = "literata",
            baseFontWeight = EInkFontWeight.REGULAR,
            baseStyle = Typeface.NORMAL,
            codeFontId = "hack",
            codeFontWeight = EInkFontWeight.REGULAR,
            customFontGeneration = 0L,
            applyPublisherTextSizing = true,
            applyPublisherTextTransform = true,
            onSpanAdded = { sp, s, e -> spansOn += Triple(sp, s, e) },
        )
        assertTrue(
            spansOn.any {
                val sc = it.first as? ScaledTextSizeSpan ?: return@any false
                kotlin.math.abs(sc.scale - AndroidStaticLayoutMeasurer.SMALL_CAPS_SCALE) < 0.001f &&
                    it.second == 20 &&
                    it.third == 24
            },
        )
    }

    @Test
    fun `publisherStyles textDecorations gates CSS spans while keeping semantic HTML spans active`() {
        val measurer = AndroidStaticLayoutMeasurer(context = null)
        val rich = RichText(
            plainText = "cssU cssS htmlU htmlS sup sub",
            spans = listOf(
                InlineStyleSpan(0, 4, InlineStyle.UNDERLINE, fromCss = true),
                InlineStyleSpan(5, 9, InlineStyle.STRIKETHROUGH, fromCss = true),
                InlineStyleSpan(10, 15, InlineStyle.UNDERLINE, fromCss = false),
                InlineStyleSpan(16, 21, InlineStyle.STRIKETHROUGH, fromCss = false),
                InlineStyleSpan(22, 25, InlineStyle.SUPERSCRIPT, fromCss = false),
                InlineStyleSpan(26, 29, InlineStyle.SUBSCRIPT, fromCss = false),
            ),
        )

        val spansOn = mutableListOf<Triple<Any, Int, Int>>()
        measurer.buildSpannable(
            rich = rich,
            baseFontId = "literata",
            baseFontWeight = EInkFontWeight.REGULAR,
            baseStyle = Typeface.NORMAL,
            codeFontId = "hack",
            codeFontWeight = EInkFontWeight.REGULAR,
            customFontGeneration = 0L,
            applyPublisherTextDecorations = true,
            onSpanAdded = { sp, s, e -> spansOn += Triple(sp, s, e) },
        )
        assertEquals(2, spansOn.count { it.first is UnderlineSpan })
        assertEquals(2, spansOn.count { it.first is StrikethroughSpan })
        assertTrue(spansOn.any { it.first is SuperscriptSpan })
        assertTrue(spansOn.any { it.first is SubscriptSpan })

        val spansOff = mutableListOf<Triple<Any, Int, Int>>()
        measurer.buildSpannable(
            rich = rich,
            baseFontId = "literata",
            baseFontWeight = EInkFontWeight.REGULAR,
            baseStyle = Typeface.NORMAL,
            codeFontId = "hack",
            codeFontWeight = EInkFontWeight.REGULAR,
            customFontGeneration = 0L,
            applyPublisherTextDecorations = false,
            onSpanAdded = { sp, s, e -> spansOff += Triple(sp, s, e) },
        )
        assertEquals(1, spansOff.count { it.first is UnderlineSpan && it.second == 10 })
        assertEquals(1, spansOff.count { it.first is StrikethroughSpan && it.second == 16 })
        assertTrue(spansOff.any { it.first is SuperscriptSpan })
        assertTrue(spansOff.any { it.first is SubscriptSpan })
    }

    @Test
    fun `publisherStyles gates CSS bold italic and fontSize while keeping semantic spans active`() {
        val measurer = AndroidStaticLayoutMeasurer(context = null)
        val rich = RichText(
            plainText = "cssB htmlB cssI htmlI cssSz htmlSz",
            spans = listOf(
                InlineStyleSpan(0, 4, InlineStyle.BOLD, fromCss = true),
                InlineStyleSpan(5, 10, InlineStyle.BOLD, fromCss = false),
                InlineStyleSpan(11, 15, InlineStyle.ITALIC, fromCss = true),
                InlineStyleSpan(16, 21, InlineStyle.ITALIC, fromCss = false),
                InlineStyleSpan(22, 27, InlineStyle.FONT_SIZE, fromCss = true, sizeScale = 1.40f),
                InlineStyleSpan(28, 34, InlineStyle.FONT_SIZE, fromCss = false, sizeScale = 0.82f),
            ),
        )

        val allOn = mutableListOf<Triple<Any, Int, Int>>()
        measurer.buildSpannable(
            rich = rich,
            baseFontId = "literata",
            baseFontWeight = EInkFontWeight.REGULAR,
            baseStyle = Typeface.NORMAL,
            codeFontId = "hack",
            codeFontWeight = EInkFontWeight.REGULAR,
            customFontGeneration = 0L,
            applyPublisherTextSizing = true,
            applyPublisherTextDecorations = true,
            onSpanAdded = { sp, s, e -> allOn += Triple(sp, s, e) },
        )
        assertEquals(
            4,
            allOn.count { it.first is AndroidStaticLayoutMeasurer.InlineWeightStyleSpan },
        )
        assertTrue(allOn.any { it.first is AndroidStaticLayoutMeasurer.InlineWeightStyleSpan && it.second == 0 && it.third == 4 })
        assertTrue(allOn.any { it.first is AndroidStaticLayoutMeasurer.InlineWeightStyleSpan && it.second == 5 && it.third == 10 })
        assertTrue(allOn.any { it.first is AndroidStaticLayoutMeasurer.InlineWeightStyleSpan && it.second == 11 && it.third == 15 })
        assertTrue(allOn.any { it.first is AndroidStaticLayoutMeasurer.InlineWeightStyleSpan && it.second == 16 && it.third == 21 })
        assertEquals(2, allOn.count { it.first is ScaledTextSizeSpan })

        val decoOffSizingOn = mutableListOf<Triple<Any, Int, Int>>()
        measurer.buildSpannable(
            rich = rich,
            baseFontId = "literata",
            baseFontWeight = EInkFontWeight.REGULAR,
            baseStyle = Typeface.NORMAL,
            codeFontId = "hack",
            codeFontWeight = EInkFontWeight.REGULAR,
            customFontGeneration = 0L,
            applyPublisherTextSizing = true,
            applyPublisherTextDecorations = false,
            onSpanAdded = { sp, s, e -> decoOffSizingOn += Triple(sp, s, e) },
        )
        val remainingWeightSpans = decoOffSizingOn.filter {
            it.first is AndroidStaticLayoutMeasurer.InlineWeightStyleSpan
        }
        assertEquals(2, remainingWeightSpans.size)
        assertEquals(listOf(5 to 10, 16 to 21), remainingWeightSpans.map { it.second to it.third })
        assertEquals(2, decoOffSizingOn.count { it.first is ScaledTextSizeSpan })

        val decoOnSizingOff = mutableListOf<Triple<Any, Int, Int>>()
        measurer.buildSpannable(
            rich = rich,
            baseFontId = "literata",
            baseFontWeight = EInkFontWeight.REGULAR,
            baseStyle = Typeface.NORMAL,
            codeFontId = "hack",
            codeFontWeight = EInkFontWeight.REGULAR,
            customFontGeneration = 0L,
            applyPublisherTextSizing = false,
            applyPublisherTextDecorations = true,
            onSpanAdded = { sp, s, e -> decoOnSizingOff += Triple(sp, s, e) },
        )
        val remainingSizes = decoOnSizingOff.filter { it.first is ScaledTextSizeSpan }
        assertEquals(1, remainingSizes.size)
        assertEquals(28, remainingSizes.single().second)
        assertEquals(34, remainingSizes.single().third)
        assertEquals(0.82f, (remainingSizes.single().first as ScaledTextSizeSpan).scale, 0.001f)
        assertEquals(
            4,
            decoOnSizingOff.count { it.first is AndroidStaticLayoutMeasurer.InlineWeightStyleSpan },
        )
    }

    @Test
    fun `publisherStyles alignment honors center right and left without overriding user justify`() {
        val recording = RecordingParagraphMeasurer()
        val localEngine = PageLayoutEngine(recording)
        val doc = ParsedDocument.create(
            docId = "pub_align",
            title = "Align",
            author = null,
            blocks = listOf(
                DocBlock.Paragraph(RichText.plain("Centered"), publisherStyle = PublisherBlockStyle(textAlign = BlockTextAlign.CENTER)),
                DocBlock.Paragraph(RichText.plain("Right"), publisherStyle = PublisherBlockStyle(textAlign = BlockTextAlign.RIGHT)),
                DocBlock.Paragraph(RichText.plain("Heading Left"), publisherStyle = PublisherBlockStyle(textAlign = BlockTextAlign.LEFT)),
                DocBlock.Paragraph(RichText.plain("Body Justify"), publisherStyle = PublisherBlockStyle(textAlign = BlockTextAlign.JUSTIFY)),
            ),
        )

        val fmtAlignOnUserLeft = ReaderFormatting(
            justified = false,
            publisherStyles = PublisherStyleOptions(alignment = true),
        )
        localEngine.paginate(doc, 480, 800, fmtAlignOnUserLeft, finalPageFooterReservePx = 0)
        assertEquals(BlockAlignment.CENTER, recording.capturedRequests[0].style.alignment)
        assertEquals(BlockAlignment.OPPOSITE, recording.capturedRequests[1].style.alignment)
        assertEquals(BlockAlignment.NORMAL, recording.capturedRequests[2].style.alignment)
        assertFalse(recording.capturedRequests[2].style.justify)
        // CSS justify NEVER forces justification when user justified=false
        assertFalse(recording.capturedRequests[3].style.justify)

        recording.capturedRequests.clear()
        val fmtAlignOnUserJustify = ReaderFormatting(
            justified = true,
            publisherStyles = PublisherStyleOptions(alignment = true),
        )
        localEngine.paginate(doc, 480, 800, fmtAlignOnUserJustify, finalPageFooterReservePx = 0)
        assertFalse(recording.capturedRequests[2].style.justify) // explicit LEFT stays ragged-left
        assertTrue(recording.capturedRequests[3].style.justify) // JUSTIFY respects user justified=true

        recording.capturedRequests.clear()
        val fmtAlignOff = ReaderFormatting(
            justified = true,
            publisherStyles = PublisherStyleOptions(alignment = false),
        )
        localEngine.paginate(doc, 480, 800, fmtAlignOff, finalPageFooterReservePx = 0)
        assertTrue(recording.capturedRequests.all { it.style.alignment == BlockAlignment.NORMAL && it.style.justify })
    }

    @Test
    fun `publisherStyles paragraphSpacing collapses margins and guards unindented zeroGap paragraphs`() {
        val doc = ParsedDocument.create(
            docId = "pub_spacing",
            title = "Spacing",
            author = null,
            blocks = listOf(
                DocBlock.Paragraph(
                    text = RichText.plain("Title"),
                    publisherStyle = PublisherBlockStyle(
                        fontSizeScale = 1.20f,
                        marginTopEm = 0f,
                        marginBottomEm = 0.25f,
                    ),
                ),
                DocBlock.Paragraph(
                    text = RichText.plain("Date"),
                    publisherStyle = PublisherBlockStyle(
                        marginTopEm = 0f,
                        marginBottomEm = 1.0f,
                        textIndentEm = 0f,
                    ),
                ),
                DocBlock.Paragraph(
                    text = RichText.plain("First body paragraph."),
                    publisherStyle = PublisherBlockStyle(
                        marginTopEm = 0f,
                        marginBottomEm = 0f,
                        textIndentEm = 0f,
                    ),
                ),
                DocBlock.Paragraph(
                    text = RichText.plain("Second body paragraph."),
                    publisherStyle = PublisherBlockStyle(
                        marginTopEm = 0f,
                        marginBottomEm = 0f,
                        textIndentEm = 1.0f,
                    ),
                ),
            ),
        )

        val fmtAllOn = ReaderFormatting(fontSizeSp = 16, publisherStyles = PublisherStyleOptions.ALL_ON)
        val pageAllOn = engine.paginate(doc, 480, 1200, fmtAllOn, density = 1f, scaledDensity = 1f, finalPageFooterReservePx = 0)
            .pages.first()
        val slicesOn = pageAllOn.items.filterIsInstance<PageSlice.TextSlice>()
        val bodyPx = 16f
        val gapTitleToDate = slicesOn[1].yPx - (slicesOn[0].yPx + slicesOn[0].heightPx)
        val gapDateToP1 = slicesOn[2].yPx - (slicesOn[1].yPx + slicesOn[1].heightPx)
        val gapP1ToP2 = slicesOn[3].yPx - (slicesOn[2].yPx + slicesOn[2].heightPx)
        assertEquals((0.25f * bodyPx).roundToInt(), gapTitleToDate)
        assertEquals((1.0f * bodyPx).roundToInt(), gapDateToP1)
        assertEquals(0, gapP1ToP2) // P2 has visible first-line indent -> 0px gap

        // Default book preset keeps paragraphSpacing disabled and falls back to Reader paragraphGapPx
        val fmtDefault = ReaderFormatting(fontSizeSp = 16, publisherStyles = PublisherStyleOptions.DEFAULT)
        assertFalse(fmtDefault.publisherStyles.paragraphSpacing)
        val pageDefault = engine.paginate(doc, 480, 1200, fmtDefault, density = 1f, scaledDensity = 1f, finalPageFooterReservePx = 0)
            .pages.first()
        val slicesDefault = pageDefault.items.filterIsInstance<PageSlice.TextSlice>()
        assertEquals(
            (bodyPx * PARAGRAPH_GAP_EM).roundToInt(),
            slicesDefault[3].yPx - (slicesDefault[2].yPx + slicesDefault[2].heightPx),
        )

        // Turning firstLineIndent OFF while keeping paragraphSpacing ON triggers the anti-wall-of-text guard
        val fmtNoFirstIndent = ReaderFormatting(
            fontSizeSp = 16,
            publisherStyles = PublisherStyleOptions(paragraphSpacing = true, firstLineIndent = false),
        )
        val pageGuarded = engine.paginate(doc, 480, 1200, fmtNoFirstIndent, density = 1f, scaledDensity = 1f, finalPageFooterReservePx = 0)
            .pages.first()
        val slicesGuarded = pageGuarded.items.filterIsInstance<PageSlice.TextSlice>()
        val guardedGap = slicesGuarded[3].yPx - (slicesGuarded[2].yPx + slicesGuarded[2].heightPx)
        assertEquals((bodyPx * PARAGRAPH_GAP_EM).roundToInt(), guardedGap)
    }

    @Test
    fun `publisherStyles blockIndents and firstLineIndent operate independently and invalidate cache`() {
        val recording = RecordingParagraphMeasurer()
        val localEngine = PageLayoutEngine(recording)
        val doc = ParsedDocument.create(
            docId = "pub_indents",
            title = "Indents",
            author = null,
            blocks = listOf(
                DocBlock.Paragraph(
                    text = RichText.plain("Hanging extract paragraph."),
                    publisherStyle = PublisherBlockStyle(
                        marginLeftEm = 2.0f,
                        marginRightEm = 1.0f,
                        textIndentEm = -1.0f,
                    ),
                ),
                DocBlock.Paragraph(
                    text = RichText.plain("First-line indented paragraph."),
                    publisherStyle = PublisherBlockStyle(
                        textIndentEm = 1.0f,
                    ),
                ),
            ),
        )

        val fmtBothOn = ReaderFormatting(
            fontSizeSp = 16,
            publisherStyles = PublisherStyleOptions(blockIndents = true, firstLineIndent = true),
        )
        val resBothOn = localEngine.paginate(doc, 480, 800, fmtBothOn, density = 1f, scaledDensity = 1f, finalPageFooterReservePx = 0)
        assertEquals(0, recording.capturedRequests[0].style.firstLineIndentPx)
        assertEquals(16, recording.capturedRequests[0].style.hangingIndentPx)
        assertEquals(16, recording.capturedRequests[1].style.firstLineIndentPx)
        assertEquals(0, recording.capturedRequests[1].style.hangingIndentPx)

        val fmtOnlyBlock = ReaderFormatting(
            fontSizeSp = 16,
            publisherStyles = PublisherStyleOptions(blockIndents = true, firstLineIndent = false),
        )
        recording.capturedRequests.clear()
        val resOnlyBlock = localEngine.paginate(doc, 480, 800, fmtOnlyBlock, density = 1f, scaledDensity = 1f, finalPageFooterReservePx = 0)
        assertFalse(resBothOn === resOnlyBlock)
        assertEquals(16, recording.capturedRequests[0].style.hangingIndentPx)
        assertEquals(0, recording.capturedRequests[1].style.firstLineIndentPx)

        val fmtOnlyFirst = ReaderFormatting(
            fontSizeSp = 16,
            publisherStyles = PublisherStyleOptions(blockIndents = false, firstLineIndent = true),
        )
        recording.capturedRequests.clear()
        localEngine.paginate(doc, 480, 800, fmtOnlyFirst, density = 1f, scaledDensity = 1f, finalPageFooterReservePx = 0)
        assertEquals(0, recording.capturedRequests[0].style.hangingIndentPx)
        assertEquals(16, recording.capturedRequests[1].style.firstLineIndentPx)
    }

    @Test
    fun `publisherStyles computeContentStamp invalidates cache on block publisherStyle and inline fromCss or sizeScale changes`() {
        val localEngine = PageLayoutEngine(RecordingParagraphMeasurer())
        val fmt = ReaderFormatting(fontSizeSp = 16, publisherStyles = PublisherStyleOptions.DEFAULT)

        val baseHeading = DocBlock.Heading(
            level = 2,
            text = RichText.plain("Heading"),
            publisherStyle = PublisherBlockStyle(fontSizeScale = 1.2f),
        )
        val baseParagraph = DocBlock.Paragraph(
            text = RichText(
                plainText = "Body text",
                spans = listOf(InlineStyleSpan(0, 4, InlineStyle.FONT_SIZE, fromCss = true, sizeScale = 0.8f)),
            ),
            publisherStyle = PublisherBlockStyle(textIndentEm = 1.0f),
        )
        val baseQuote = DocBlock.Blockquote(
            text = RichText.plain("Quote"),
            publisherStyle = PublisherBlockStyle(marginLeftEm = 1.5f),
        )

        val docBase = ParsedDocument.create(
            docId = "stamp_pub",
            title = "Stamp",
            author = null,
            blocks = listOf(baseHeading, baseParagraph, baseQuote),
        )
        val resBase = localEngine.paginate(docBase, 480, 800, fmt, finalPageFooterReservePx = 0)
        assertSame(resBase, localEngine.paginate(docBase, 480, 800, fmt, finalPageFooterReservePx = 0))

        // 1. Block publisherStyle change on Paragraph
        val docDiffParaStyle = docBase.copy(
            blocks = listOf(
                baseHeading,
                baseParagraph.copy(publisherStyle = PublisherBlockStyle(textIndentEm = 2.0f)),
                baseQuote,
            ),
        )
        assertFalse(resBase === localEngine.paginate(docDiffParaStyle, 480, 800, fmt, finalPageFooterReservePx = 0))

        // 2. Block publisherStyle change on Heading and Blockquote
        val docDiffHeadingStyle = docBase.copy(
            blocks = listOf(
                baseHeading.copy(publisherStyle = PublisherBlockStyle(fontSizeScale = 1.4f)),
                baseParagraph,
                baseQuote,
            ),
        )
        assertFalse(resBase === localEngine.paginate(docDiffHeadingStyle, 480, 800, fmt, finalPageFooterReservePx = 0))

        val docDiffQuoteStyle = docBase.copy(
            blocks = listOf(
                baseHeading,
                baseParagraph,
                baseQuote.copy(publisherStyle = PublisherBlockStyle(marginLeftEm = 2.5f)),
            ),
        )
        assertFalse(resBase === localEngine.paginate(docDiffQuoteStyle, 480, 800, fmt, finalPageFooterReservePx = 0))

        // 3. InlineStyleSpan.fromCss change
        val docDiffFromCss = docBase.copy(
            blocks = listOf(
                baseHeading,
                baseParagraph.copy(
                    text = RichText(
                        plainText = "Body text",
                        spans = listOf(InlineStyleSpan(0, 4, InlineStyle.FONT_SIZE, fromCss = false, sizeScale = 0.8f)),
                    ),
                ),
                baseQuote,
            ),
        )
        assertFalse(resBase === localEngine.paginate(docDiffFromCss, 480, 800, fmt, finalPageFooterReservePx = 0))

        // 4. InlineStyleSpan.sizeScale change
        val docDiffSizeScale = docBase.copy(
            blocks = listOf(
                baseHeading,
                baseParagraph.copy(
                    text = RichText(
                        plainText = "Body text",
                        spans = listOf(InlineStyleSpan(0, 4, InlineStyle.FONT_SIZE, fromCss = true, sizeScale = 0.9f)),
                    ),
                ),
                baseQuote,
            ),
        )
        assertFalse(resBase === localEngine.paginate(docDiffSizeScale, 480, 800, fmt, finalPageFooterReservePx = 0))
    }

    @Test
    fun `publisherStyles collapses non-zero marginTopEm across paragraphs and headings including keepWithNext`() {
        val doc = ParsedDocument.create(
            docId = "pub_margin_collapse",
            title = "Collapse",
            author = null,
            blocks = listOf(
                DocBlock.Paragraph(
                    text = RichText.plain("P1"),
                    publisherStyle = PublisherBlockStyle(marginTopEm = 0f, marginBottomEm = 1.0f),
                ),
                DocBlock.Paragraph(
                    text = RichText.plain("P2"),
                    publisherStyle = PublisherBlockStyle(marginTopEm = 0.5f, marginBottomEm = 0.5f),
                ),
                DocBlock.Paragraph(
                    text = RichText.plain("P3"),
                    publisherStyle = PublisherBlockStyle(marginTopEm = 1.25f, marginBottomEm = 0f),
                ),
                DocBlock.Heading(
                    level = 2,
                    text = RichText.plain("Heading One"),
                    publisherStyle = PublisherBlockStyle(marginTopEm = 0.5f, marginBottomEm = 0.5f),
                ),
                DocBlock.Paragraph(
                    text = RichText.plain("P4"),
                    publisherStyle = PublisherBlockStyle(marginTopEm = 1.5f, marginBottomEm = 0f),
                ),
                DocBlock.Heading(
                    level = 2,
                    text = RichText.plain("Heading Two"),
                    publisherStyle = PublisherBlockStyle(marginTopEm = 0.5f, marginBottomEm = 1.75f),
                ),
                DocBlock.Paragraph(
                    text = RichText.plain("P5"),
                    publisherStyle = PublisherBlockStyle(marginTopEm = 0.5f, marginBottomEm = 0f),
                ),
            ),
        )
        val fmt = ReaderFormatting(fontSizeSp = 16, publisherStyles = PublisherStyleOptions.ALL_ON)
        val page = engine.paginate(doc, 480, 1400, fmt, density = 1f, scaledDensity = 1f, finalPageFooterReservePx = 0)
            .pages.first()
        val slices = page.items.filterIsInstance<PageSlice.TextSlice>()
        assertEquals(7, slices.size)

        fun gapBetween(a: PageSlice.TextSlice, b: PageSlice.TextSlice): Int = b.yPx - (a.yPx + a.heightPx)
        // P1(bottom 1.0em=16) + P2(top 0.5em=8) -> max(16, 8) = 16
        assertEquals(16, gapBetween(slices[0], slices[1]))
        // P2(bottom 0.5em=8) + P3(top 1.25em=20) -> max(8, 20) = 20
        assertEquals(20, gapBetween(slices[1], slices[2]))
        // P3(bottom 0) + H1(top 0.5em=8) -> 8
        assertEquals(8, gapBetween(slices[2], slices[3]))
        // H1(bottom 0.5em=8) + P4(top 1.5em=24) -> max(8, 24) = 24
        assertEquals(24, gapBetween(slices[3], slices[4]))
        // H2(bottom 1.75em=28) + P5(top 0.5em=8) -> max(28, 8) = 28
        assertEquals(28, gapBetween(slices[5], slices[6]))

        // Verify keepWithNext uses collapsed top gap when deciding whether Heading strands at page bottom
        val fixedLineMeasurer = object : ParagraphMeasurer {
            override fun measure(request: MeasureRequest): MeasuredParagraph = object : MeasuredParagraph {
                private val h = if (request.text.plainText == "Lead paragraph") 120 else 20
                override val lineCount: Int = 1
                override val totalHeightPx: Int = h
                override val renderHandle: Any? = null
                override fun getLineTop(line: Int): Int = 0
                override fun getLineBottom(line: Int): Int = h
                override fun getLineCharStart(line: Int): Int = 0
                override fun getLineCharEnd(line: Int): Int = request.text.length
            }
        }
        val fixedEngine = PageLayoutEngine(fixedLineMeasurer)
        val keepDoc = ParsedDocument.create(
            docId = "keep_collapse",
            title = "Keep",
            author = null,
            blocks = listOf(
                DocBlock.Paragraph(
                    text = RichText.plain("Lead paragraph"),
                    publisherStyle = PublisherBlockStyle(marginBottomEm = 1.5f), // 24px
                ),
                DocBlock.Heading(
                    level = 2,
                    text = RichText.plain("Subheading"),
                    publisherStyle = PublisherBlockStyle(marginTopEm = 2.0f, marginBottomEm = 0.5f), // 32px -> collapsed 8px; bottom 8px
                ),
                DocBlock.Paragraph(
                    text = RichText.plain("Following line"),
                ),
            ),
        )
        val kFmt = ReaderFormatting(
            fontSizeSp = 16,
            lineHeightMultiplier = 1.5f, // bodyLineApproxPx = 24
            verticalMarginDp = ReaderFormatting.MIN_VERTICAL_MARGIN_DP, // topPad=8, bottomPad=8
            publisherStyles = PublisherStyleOptions.ALL_ON,
        )
        // cursorY after Lead = 8 + 120 + 24 = 152; minNeededWithFollow = (32 - 24) + 20 + 8 + 24 = 60 -> 212px
        val fitsAt212 = fixedEngine.paginate(keepDoc, 400, 220, kFmt, density = 1f, scaledDensity = 1f, finalPageFooterReservePx = 0)
        assertTrue(fitsAt212.pages[0].items.filterIsInstance<PageSlice.TextSlice>().any { it.isHeading })

        // 1px shorter bottom limit (211px) pushes Heading + following paragraph onto Page 1 together
        val wrapsAt211 = fixedEngine.paginate(keepDoc, 400, 219, kFmt, density = 1f, scaledDensity = 1f, finalPageFooterReservePx = 0)
        assertEquals(2, wrapsAt211.pageCount)
        assertEquals(1, wrapsAt211.pages[0].items.size)
        val p1Slices = wrapsAt211.pages[1].items.filterIsInstance<PageSlice.TextSlice>()
        assertEquals(2, p1Slices.size)
        assertTrue(p1Slices[0].isHeading)
    }

    @Test
    fun `publisherStyles applies heading and blockquote overrides with textSizing and textDecorations toggles`() {
        val recording = RecordingParagraphMeasurer()
        val localEngine = PageLayoutEngine(recording)
        val doc = ParsedDocument.create(
            docId = "pub_heading_quote",
            title = "HeadingQuote",
            author = null,
            blocks = listOf(
                DocBlock.Heading(
                    level = 1,
                    text = RichText.plain("Styled Heading"),
                    publisherStyle = PublisherBlockStyle(
                        fontSizeScale = 1.50f,
                        fontWeight = CssFontWeight.NORMAL,
                        fontStyle = CssFontStyle.ITALIC,
                        marginTopEm = 1.0f,
                        marginBottomEm = 0.5f,
                    ),
                ),
                DocBlock.Blockquote(
                    text = RichText.plain("Styled Quote"),
                    publisherStyle = PublisherBlockStyle(
                        fontSizeScale = 1.25f,
                        fontWeight = CssFontWeight.BOLD,
                        fontStyle = CssFontStyle.NORMAL,
                        textAlign = BlockTextAlign.CENTER,
                        marginLeftEm = 1.0f,
                        marginRightEm = 0.5f,
                        textIndentEm = 1.0f,
                    ),
                ),
            ),
        )

        val fmtAllOn = ReaderFormatting(fontSizeSp = 20, publisherStyles = PublisherStyleOptions.ALL_ON)
        val resAllOn = localEngine.paginate(doc, 480, 1000, fmtAllOn, density = 1f, scaledDensity = 1f, finalPageFooterReservePx = 0)
        val headingReqOn = recording.capturedRequests[0]
        val quoteReqOn = recording.capturedRequests[1]

        assertFalse(headingReqOn.style.bold)
        assertTrue(headingReqOn.style.italic)
        assertEquals(20f * 1.50f, headingReqOn.style.textSizePx, 0.01f)

        assertTrue(quoteReqOn.style.bold)
        assertFalse(quoteReqOn.style.italic)
        assertEquals(20f * (1.25f * 0.96f), quoteReqOn.style.textSizePx, 0.01f)
        assertEquals(BlockAlignment.CENTER, quoteReqOn.style.alignment)
        assertEquals(0, quoteReqOn.style.firstLineIndentPx) // textIndent ignored on centered blocks

        val slicesOn = resAllOn.pages.first().items.filterIsInstance<PageSlice.TextSlice>()
        val contentLeft = resAllOn.layoutMetrics.outerHorizontalMarginPx
        val contentWidth = resAllOn.layoutMetrics.paneWidthPx - 2 * contentLeft
        val baseQuoteIndent = (16f * 1f).roundToInt().coerceAtLeast(8)
        val paragraphGapPx = (20f * PARAGRAPH_GAP_EM).roundToInt().coerceAtLeast(8)
        assertEquals(contentLeft + baseQuoteIndent + 20, slicesOn[1].xPx)
        assertEquals(contentWidth - baseQuoteIndent - 20 - 10, slicesOn[1].widthPx)
        assertEquals(10 + (paragraphGapPx / 2), slicesOn[1].yPx - (slicesOn[0].yPx + slicesOn[0].heightPx))

        // textSizing OFF + textDecorations ON keeps italic/bold CSS overrides while reverting textSizePx to defaults
        recording.capturedRequests.clear()
        val fmtSizingOff = ReaderFormatting(
            fontSizeSp = 20,
            publisherStyles = PublisherStyleOptions.DEFAULT.copy(textSizing = false),
        )
        localEngine.paginate(doc, 480, 1000, fmtSizingOff, density = 1f, scaledDensity = 1f, finalPageFooterReservePx = 0)
        assertEquals(20f * 1.34f, recording.capturedRequests[0].style.textSizePx, 0.01f)
        assertFalse(recording.capturedRequests[0].style.bold)
        assertTrue(recording.capturedRequests[0].style.italic)
        assertEquals(20f * 0.96f, recording.capturedRequests[1].style.textSizePx, 0.01f)
        assertTrue(recording.capturedRequests[1].style.bold)
        assertFalse(recording.capturedRequests[1].style.italic)

        // textDecorations OFF + textSizing ON reverts Heading to bold/non-italic and Blockquote to non-bold/italic
        recording.capturedRequests.clear()
        val fmtDecoOff = ReaderFormatting(
            fontSizeSp = 20,
            publisherStyles = PublisherStyleOptions.DEFAULT.copy(textDecorations = false),
        )
        localEngine.paginate(doc, 480, 1000, fmtDecoOff, density = 1f, scaledDensity = 1f, finalPageFooterReservePx = 0)
        assertEquals(20f * 1.50f, recording.capturedRequests[0].style.textSizePx, 0.01f)
        assertTrue(recording.capturedRequests[0].style.bold)
        assertFalse(recording.capturedRequests[0].style.italic)
        assertEquals(20f * (1.25f * 0.96f), recording.capturedRequests[1].style.textSizePx, 0.01f)
        assertFalse(recording.capturedRequests[1].style.bold)
        assertTrue(recording.capturedRequests[1].style.italic)
    }

    @Test
    fun `publisherStyles caps horizontal indents at 40 percent proportionally and clamps hanging indent`() {
        val recording = RecordingParagraphMeasurer()
        val localEngine = PageLayoutEngine(recording)
        val doc = ParsedDocument.create(
            docId = "pub_indent_clamp",
            title = "IndentClamp",
            author = null,
            blocks = listOf(
                DocBlock.Paragraph(
                    text = RichText.plain("Wide symmetric indents on narrow viewport."),
                    publisherStyle = PublisherBlockStyle(marginLeftEm = 3.0f, marginRightEm = 3.0f),
                ),
                DocBlock.Paragraph(
                    text = RichText.plain("Asymmetric indents on narrow viewport."),
                    publisherStyle = PublisherBlockStyle(marginLeftEm = 3.0f, marginRightEm = 1.0f),
                ),
                DocBlock.Paragraph(
                    text = RichText.plain("Negative text-indent with zero margin-left."),
                    publisherStyle = PublisherBlockStyle(marginLeftEm = 0f, textIndentEm = -1.5f),
                ),
                DocBlock.Paragraph(
                    text = RichText.plain("Negative text-indent larger than margin-left."),
                    publisherStyle = PublisherBlockStyle(marginLeftEm = 1.0f, textIndentEm = -2.0f),
                ),
            ),
        )

        // Narrow viewport: 216px total, MIN_HORIZONTAL_MARGIN_DP = 8 -> contentWidthPx = 200, 40% cap = 80px
        val fmtNarrow = ReaderFormatting(
            fontSizeSp = 24,
            horizontalMarginDp = ReaderFormatting.MIN_HORIZONTAL_MARGIN_DP,
            publisherStyles = PublisherStyleOptions.DEFAULT,
        )
        val narrowRes = localEngine.paginate(
            doc = doc,
            viewportWidthPx = 216,
            viewportHeightPx = 1000,
            formatting = fmtNarrow,
            density = 1f,
            scaledDensity = 1f,
            finalPageFooterReservePx = 0,
        )
        val narrowSlices = narrowRes.pages.first().items.filterIsInstance<PageSlice.TextSlice>()
        val narrowContentLeft = narrowRes.layoutMetrics.outerHorizontalMarginPx
        val narrowContentWidth = narrowRes.layoutMetrics.paneWidthPx - 2 * narrowContentLeft
        val maxTotalPx = (narrowContentWidth * 0.40f).roundToInt()

        // 1. Symmetric (3.0em, 3.0em) -> raw 72+72=144 > 80 -> scaled proportionally to 40+40=80 <= 40%
        val symLeft = narrowSlices[0].xPx - narrowContentLeft
        val symRight = narrowContentWidth - symLeft - narrowSlices[0].widthPx
        assertEquals(40, symLeft)
        assertEquals(40, symRight)
        assertTrue(symLeft + symRight <= maxTotalPx)

        // 2. Asymmetric (3.0em, 1.0em) -> raw 72+24=96 > 80 -> scaled proportionally to 60+20=80 <= 40%
        val asymLeft = narrowSlices[1].xPx - narrowContentLeft
        val asymRight = narrowContentWidth - asymLeft - narrowSlices[1].widthPx
        assertEquals(60, asymLeft)
        assertEquals(20, asymRight)
        assertTrue(asymLeft + asymRight <= maxTotalPx)

        // Wide viewport so 1.0em (24px) is not scaled by the 40% cap
        recording.capturedRequests.clear()
        val wideRes = localEngine.paginate(
            doc = doc,
            viewportWidthPx = 480,
            viewportHeightPx = 1000,
            formatting = fmtNarrow,
            density = 1f,
            scaledDensity = 1f,
            finalPageFooterReservePx = 0,
        )
        val wideSlices = wideRes.pages.first().items.filterIsInstance<PageSlice.TextSlice>()
        val wideContentLeft = wideRes.layoutMetrics.outerHorizontalMarginPx
        val wideContentWidth = wideRes.layoutMetrics.paneWidthPx - 2 * wideContentLeft

        // 3. marginLeftEm = 0f, textIndentEm = -1.5f -> hangingIndentPx == 0
        assertEquals(0, recording.capturedRequests[2].style.hangingIndentPx)
        assertEquals(wideContentLeft, wideSlices[2].xPx)

        // 4. marginLeftEm = 1.0f (24px), textIndentEm = -2.0f -> hangingIndentPx clamped to rawLeftPx (24px)
        assertEquals(24, recording.capturedRequests[3].style.hangingIndentPx)
        assertEquals(wideContentLeft, wideSlices[3].xPx)
        assertEquals(wideContentWidth, wideSlices[3].widthPx)
    }

    @Test
    fun paginate_preservesAndFiltersFootnotesAndBacklinksAcrossSplitsAndInvalidatesStamp() {
        val longText = buildString {
            append("Start1 here. ")
            repeat(55) { idx ->
                append("Sentence number $idx continues across multiple measured lines for pagination. ")
            }
            append("End2 here.")
        }
        val fn1Start = longText.indexOf("1")
        val fn2Start = longText.indexOf("2", startIndex = longText.length - 12)
        val bodyPara = DocBlock.Paragraph(
            text = RichText(
                plainText = longText,
                footnotes = listOf(
                    InlineFootnoteSpan(start = fn1Start, end = fn1Start + 1, footnoteId = "fn1", label = "1"),
                    InlineFootnoteSpan(start = fn2Start, end = fn2Start + 1, footnoteId = "fn2", label = "2"),
                ),
            ),
        )
        val noteText = "1. Clarification note text ↩"
        val blStart = noteText.indexOf("↩")
        val notePara = DocBlock.Paragraph(
            text = RichText(
                plainText = noteText,
                backlinks = listOf(
                    InlineBacklinkSpan(
                        start = blStart,
                        end = blStart + 1,
                        targetBlockIndex = 0,
                        targetCharOffset = fn1Start,
                    ),
                ),
            ),
        )

        val def1 = FootnoteDefinition("fn1", "1", listOf(RichText.plain("Clarification note text")), targetBlockIndex = 1)
        val def2 = FootnoteDefinition("fn2", "2", listOf(RichText.plain("Second note")), targetBlockIndex = null)
        val doc = ParsedDocument.create(
            docId = "fn_split_doc",
            title = "Footnote Splits",
            author = null,
            blocks = listOf(bodyPara, notePara),
            footnotes = mapOf("fn1" to def1, "fn2" to def2),
        )

        val fmt = ReaderFormatting(fontSizeSp = 18, lineHeightMultiplier = 1.4f)
        val paginated = engine.paginate(
            doc = doc,
            viewportWidthPx = 420,
            viewportHeightPx = 480,
            formatting = fmt,
            finalPageFooterReservePx = 140,
        )
        assertTrue(paginated.pageCount >= 2)

        val block0Slices = paginated.pages
            .flatMap { it.items }
            .filterIsInstance<PageSlice.TextSlice>()
            .filter { it.blockIndex == 0 }
        assertTrue(block0Slices.size >= 2)

        val firstSliceFootnotes = block0Slices.first().footnotes.map { it.footnoteId }
        val lastSliceFootnotes = block0Slices.last().footnotes.map { it.footnoteId }
        assertTrue("fn1" in firstSliceFootnotes)
        assertFalse("fn2" in firstSliceFootnotes)
        assertTrue("fn2" in lastSliceFootnotes)
        assertFalse("fn1" in lastSliceFootnotes)

        val backlinkSlices = paginated.pages
            .flatMap { it.items }
            .filterIsInstance<PageSlice.TextSlice>()
            .filter { it.blockIndex == 1 }
        assertEquals(1, backlinkSlices.single().backlinks.size)

        val alteredFnMap = doc.copy(
            footnotes = mapOf("fn1" to def1.copy(label = "a"), "fn2" to def2),
        )
        assertFalse(PageLayoutEngine.computeContentStamp(doc) == PageLayoutEngine.computeContentStamp(alteredFnMap))

        val docWithoutBacklink = doc.copy(
            blocks = listOf(bodyPara, DocBlock.Paragraph(text = RichText.plain(noteText))),
        )
        assertFalse(PageLayoutEngine.computeContentStamp(doc) == PageLayoutEngine.computeContentStamp(docWithoutBacklink))
    }

    @Test
    fun `computeStaticLayoutTrailingLineExtraPx matches Android StaticLayout intra-paragraph line spacing for single and multi-line blocks`() {
        // Guard inputs: < 1.0x, non-finite, non-positive height, or empty lineCount return 0
        assertEquals(0, AndroidStaticLayoutMeasurer.computeStaticLayoutTrailingLineExtraPx(30, -2, 2, 1, 1.0f))
        assertEquals(0, AndroidStaticLayoutMeasurer.computeStaticLayoutTrailingLineExtraPx(30, -2, 2, 2, 0.9f))
        assertEquals(0, AndroidStaticLayoutMeasurer.computeStaticLayoutTrailingLineExtraPx(30, -2, 2, 2, Float.NaN))
        assertEquals(0, AndroidStaticLayoutMeasurer.computeStaticLayoutTrailingLineExtraPx(30, -2, 2, 0, 1.4f))
        assertEquals(0, AndroidStaticLayoutMeasurer.computeStaticLayoutTrailingLineExtraPx(0, -7, -9, 2, 1.2f))

        // Multi-line: lastLineHeight = raw (28) + bottomPad (2) = 30.
        // At 1.4x: missingExtra = round(28 * 0.4) = 11 -> subtract bottomPad (2) - topPad (-2) = 7.
        // Baseline step across boundary = 28 + 2 (bottomPad) + 2 (-topPad) + 7 = 39 == round(28 * 1.4).
        val multi14 = AndroidStaticLayoutMeasurer.computeStaticLayoutTrailingLineExtraPx(
            lastLineHeightPx = 30,
            topPaddingPx = -2,
            bottomPaddingPx = 2,
            lineCount = 3,
            lineHeightMultiplier = 1.4f,
        )
        assertEquals(7, multi14)
        assertEquals((28 * 1.4f).roundToInt(), 28 + 2 + 2 + multi14)

        // Single-line: height includes both topPad (-2) and bottomPad (+2), so 28 + 4 = 32.
        val single14 = AndroidStaticLayoutMeasurer.computeStaticLayoutTrailingLineExtraPx(
            lastLineHeightPx = 32,
            topPaddingPx = -2,
            bottomPaddingPx = 2,
            lineCount = 1,
            lineHeightMultiplier = 1.4f,
        )
        assertEquals(7, single14)

        // Sub-1.0x multipliers (0.7x..0.9x) safely return 0 trailing extra px
        assertEquals(0, AndroidStaticLayoutMeasurer.computeStaticLayoutTrailingLineExtraPx(20, 0, 0, 2, 0.7f))
        assertEquals(0, AndroidStaticLayoutMeasurer.computeStaticLayoutTrailingLineExtraPx(67, -7, -9, 5, 0.9f))

        // Small multiplier (1.2x, 0 pad): round(20 * 0.2) = 4; larger (1.8x): round(20 * 0.8) = 16
        assertEquals(4, AndroidStaticLayoutMeasurer.computeStaticLayoutTrailingLineExtraPx(20, 0, 0, 2, 1.2f))
        assertEquals(16, AndroidStaticLayoutMeasurer.computeStaticLayoutTrailingLineExtraPx(20, 0, 0, 1, 1.8f))

        // Mixed/inverted StaticLayout padding: Vollkorn (topPad=-7, botPad=-9, raw=76 -> inter0=74)
        val vollkornMulti11 = AndroidStaticLayoutMeasurer.computeStaticLayoutTrailingLineExtraPx(
            lastLineHeightPx = 67, // raw 76 + botPad(-9)
            topPaddingPx = -7,
            bottomPaddingPx = -9,
            lineCount = 5,
            lineHeightMultiplier = 1.1f,
        )
        assertEquals(10, vollkornMulti11)
        assertEquals((76 * 1.1f).roundToInt(), 74 + vollkornMulti11)

        val vollkornSingle11 = AndroidStaticLayoutMeasurer.computeStaticLayoutTrailingLineExtraPx(
            lastLineHeightPx = 74, // raw 76 + botPad(-9) - topPad(-7)
            topPaddingPx = -7,
            bottomPaddingPx = -9,
            lineCount = 1,
            lineHeightMultiplier = 1.1f,
        )
        assertEquals(10, vollkornSingle11)
        assertEquals((76 * 1.1f).roundToInt(), 74 + vollkornSingle11)

        val vollkornMulti10 = AndroidStaticLayoutMeasurer.computeStaticLayoutTrailingLineExtraPx(
            lastLineHeightPx = 67,
            topPaddingPx = -7,
            bottomPaddingPx = -9,
            lineCount = 5,
            lineHeightMultiplier = 1.0f,
        )
        assertEquals(2, vollkornMulti10)
        assertEquals(76, 74 + vollkornMulti10)

        // Both-inverted StaticLayout padding: Literata (topPad=+2, botPad=-2, raw=81 -> inter0=77)
        val literataMulti10 = AndroidStaticLayoutMeasurer.computeStaticLayoutTrailingLineExtraPx(
            lastLineHeightPx = 79, // raw 81 + botPad(-2)
            topPaddingPx = 2,
            bottomPaddingPx = -2,
            lineCount = 5,
            lineHeightMultiplier = 1.0f,
        )
        assertEquals(4, literataMulti10)
        assertEquals(81, 77 + literataMulti10)

        val literataMulti12 = AndroidStaticLayoutMeasurer.computeStaticLayoutTrailingLineExtraPx(
            lastLineHeightPx = 79,
            topPaddingPx = 2,
            bottomPaddingPx = -2,
            lineCount = 5,
            lineHeightMultiplier = 1.2f,
        )
        assertEquals(20, literataMulti12)
        assertEquals((81 * 1.2f).roundToInt(), 77 + literataMulti12)

        val literataSingle12 = AndroidStaticLayoutMeasurer.computeStaticLayoutTrailingLineExtraPx(
            lastLineHeightPx = 77, // raw 81 + botPad(-2) - topPad(+2)
            topPaddingPx = 2,
            bottomPaddingPx = -2,
            lineCount = 1,
            lineHeightMultiplier = 1.2f,
        )
        assertEquals(20, literataSingle12)
        assertEquals((81 * 1.2f).roundToInt(), 77 + literataSingle12)
    }

    @Test
    fun `PageLayoutEngine preserves lastLineTrailingExtraPx floor across zero-margin CSS, collapsed CSS margins, default paragraph spacing, and heading orphan guard`() {
        val trailingExtra = 9
        val fixedMeasurer = object : ParagraphMeasurer {
            override fun measure(request: MeasureRequest): MeasuredParagraph = object : MeasuredParagraph {
                private val h = if (request.text.plainText == "Lead") 140 else 20
                override val lineCount: Int = 1
                override val totalHeightPx: Int = h
                override val renderHandle: Any? = null
                override val lastLineTrailingExtraPx: Int = trailingExtra
                override fun getLineTop(line: Int): Int = 0
                override fun getLineBottom(line: Int): Int = h
                override fun getLineCharStart(line: Int): Int = 0
                override fun getLineCharEnd(line: Int): Int = request.text.length
            }
        }
        val fixedEngine = PageLayoutEngine(fixedMeasurer)
        fun gapBetween(a: PageSlice.TextSlice, b: PageSlice.TextSlice): Int = b.yPx - (a.yPx + a.heightPx)

        // 1. Zero CSS margins + indented next paragraph keeps trailingExtra (never 0px)
        val zeroCssDoc = ParsedDocument.create(
            docId = "trailing_zero_css",
            title = "ZeroCss",
            author = null,
            blocks = listOf(
                DocBlock.Paragraph(
                    text = RichText.plain("P0"),
                    publisherStyle = PublisherBlockStyle(marginTopEm = 0f, marginBottomEm = 0f),
                ),
                DocBlock.Paragraph(
                    text = RichText.plain("P1"),
                    publisherStyle = PublisherBlockStyle(marginTopEm = 0f, marginBottomEm = 0f, textIndentEm = 1.0f),
                ),
            ),
        )
        val zeroRes = fixedEngine.paginate(
            zeroCssDoc,
            480,
            1000,
            ReaderFormatting(fontSizeSp = 16, publisherStyles = PublisherStyleOptions.ALL_ON),
            density = 1f,
            scaledDensity = 1f,
            finalPageFooterReservePx = 0,
        )
        val zeroSlices = zeroRes.pages.first().items.filterIsInstance<PageSlice.TextSlice>()
        assertEquals(trailingExtra, gapBetween(zeroSlices[0], zeroSlices[1]))

        // 2. Collapsed non-zero CSS margins: P2(bottom 0.5em=8) + P3(top 1.0em=16) -> trailingExtra + 16 = 25
        val collapsedCssDoc = ParsedDocument.create(
            docId = "trailing_collapsed_css",
            title = "CollapsedCss",
            author = null,
            blocks = listOf(
                DocBlock.Paragraph(
                    text = RichText.plain("P2"),
                    publisherStyle = PublisherBlockStyle(marginTopEm = 0f, marginBottomEm = 0.5f),
                ),
                DocBlock.Paragraph(
                    text = RichText.plain("P3"),
                    publisherStyle = PublisherBlockStyle(marginTopEm = 1.0f, marginBottomEm = 0f),
                ),
            ),
        )
        val collapsedRes = fixedEngine.paginate(
            collapsedCssDoc,
            480,
            1000,
            ReaderFormatting(fontSizeSp = 16, publisherStyles = PublisherStyleOptions.ALL_ON),
            density = 1f,
            scaledDensity = 1f,
            finalPageFooterReservePx = 0,
        )
        val collapsedSlices = collapsedRes.pages.first().items.filterIsInstance<PageSlice.TextSlice>()
        assertEquals(trailingExtra + 16, gapBetween(collapsedSlices[0], collapsedSlices[1]))

        // 3. Default publisherStyles (paragraphSpacing = false) preserves trailingExtra + paragraphGapPx
        val paragraphGapPx = (16f * PARAGRAPH_GAP_EM).roundToInt().coerceAtLeast(8)
        val defaultRes = fixedEngine.paginate(
            zeroCssDoc,
            480,
            1000,
            ReaderFormatting(fontSizeSp = 16, publisherStyles = PublisherStyleOptions.DEFAULT),
            density = 1f,
            scaledDensity = 1f,
            finalPageFooterReservePx = 0,
        )
        val defaultSlices = defaultRes.pages.first().items.filterIsInstance<PageSlice.TextSlice>()
        assertEquals(trailingExtra + paragraphGapPx, gapBetween(defaultSlices[0], defaultSlices[1]))

        // 4. Heading orphan lookahead includes trailingExtra on both Lead and Heading
        val orphanDoc = ParsedDocument.create(
            docId = "trailing_orphan",
            title = "Orphan",
            author = null,
            blocks = listOf(
                DocBlock.Paragraph(
                    text = RichText.plain("Lead"),
                    publisherStyle = PublisherBlockStyle(marginTopEm = 0f, marginBottomEm = 0f, textIndentEm = 1.0f),
                ),
                DocBlock.Heading(
                    level = 2,
                    text = RichText.plain("Heading"),
                    publisherStyle = PublisherBlockStyle(marginTopEm = 0f, marginBottomEm = 0f),
                ),
                DocBlock.Paragraph(text = RichText.plain("Follower")),
            ),
        )
        val kFmt = ReaderFormatting(
            fontSizeSp = 16,
            lineHeightMultiplier = 1.5f, // bodyLineApproxPx = 24
            verticalMarginDp = ReaderFormatting.MIN_VERTICAL_MARGIN_DP, // topPad = 8, bottomPad = 8
            publisherStyles = PublisherStyleOptions.ALL_ON,
        )
        // Lead: 8 + 140 + 9 = 157; Heading + trailingExtra + Follower = 20 + 9 + 24 = 53 -> 210 (contentBottom at 218px viewport)
        val fitsAt218 = fixedEngine.paginate(orphanDoc, 400, 218, kFmt, density = 1f, scaledDensity = 1f, finalPageFooterReservePx = 0)
        assertTrue(fitsAt218.pages[0].items.filterIsInstance<PageSlice.TextSlice>().any { it.isHeading })

        val wrapsAt217 = fixedEngine.paginate(orphanDoc, 400, 217, kFmt, density = 1f, scaledDensity = 1f, finalPageFooterReservePx = 0)
        assertEquals(2, wrapsAt217.pageCount)
        assertEquals(1, wrapsAt217.pages[0].items.size)
        val page2Slices = wrapsAt217.pages[1].items.filterIsInstance<PageSlice.TextSlice>()
        assertEquals(2, page2Slices.size)
        assertTrue(page2Slices[0].isHeading)
    }

    @Test
    fun paginate_rendersQuotedListsAndHeadingsInsideContinuousQuoteBars() {
        val recording = RecordingParagraphMeasurer()
        val recEngine = PageLayoutEngine(recording)
        val fmt = ReaderFormatting(fontSizeSp = 20)
        val bodyTextSizePx = 20f
        val paragraphGapPx = (bodyTextSizePx * PARAGRAPH_GAP_EM).roundToInt().coerceAtLeast(8)
        val gutterPx = 22

        val mixedDoc = ParsedDocument.create(
            docId = "mixed_quoted_list",
            title = "Mixed Quoted List",
            author = null,
            blocks = listOf(
                DocBlock.Paragraph(RichText.plain("Intro")),
                DocBlock.Blockquote(RichText.plain("Statement:"), quoteGroupId = 1),
                DocBlock.ListItem(prefix = "•", text = RichText.plain("Bullet one"), depth = 0, quoteGroupId = 1),
                DocBlock.ListItem(prefix = "•", text = RichText.plain("Nested bullet"), depth = 1, quoteGroupId = 1),
                DocBlock.Blockquote(RichText.plain("Closing quote."), quoteGroupId = 1),
                DocBlock.Paragraph(RichText.plain("After")),
            ),
        )
        val mixedRes = recEngine.paginate(
            doc = mixedDoc,
            viewportWidthPx = 480,
            viewportHeightPx = 1000,
            formatting = fmt,
            density = 1f,
            scaledDensity = 1f,
            finalPageFooterReservePx = 0,
        )
        val mixedSlices = mixedRes.pages.single().items.filterIsInstance<PageSlice.TextSlice>()
        assertEquals(6, mixedSlices.size)
        val runs = computePageQuoteBarRuns(mixedRes.pages.single().items)
        assertEquals(1, runs.size)
        assertEquals(mixedSlices[1].yPx, runs[0].topPx)
        assertEquals(mixedSlices[4].yPx + mixedSlices[4].heightPx, runs[0].bottomPx)
        assertEquals(mixedSlices[1].xPx, mixedSlices[2].listPrefixX)
        assertEquals(mixedSlices[2].listPrefixX + gutterPx, mixedSlices[2].xPx)
        assertEquals(TextSliceRole.BLOCKQUOTE, mixedSlices[2].role)
        assertEquals(TextSliceRole.BLOCKQUOTE, mixedSlices[3].role)

        val quoteListReq = recording.capturedRequests[2]
        assertTrue(quoteListReq.style.italic)
        assertEquals(bodyTextSizePx * 0.96f, quoteListReq.style.textSizePx, 0.01f)

        val expectedQuoteIntraGap = (paragraphGapPx * 0.7f).roundToInt().coerceAtLeast(4)
        val expectedListIntraGap = (paragraphGapPx * 0.65f).roundToInt().coerceAtLeast(4)
        assertEquals(expectedQuoteIntraGap, mixedSlices[2].yPx - (mixedSlices[1].yPx + mixedSlices[1].heightPx))
        assertEquals(expectedListIntraGap, mixedSlices[3].yPx - (mixedSlices[2].yPx + mixedSlices[2].heightPx))
        assertEquals(expectedQuoteIntraGap, mixedSlices[4].yPx - (mixedSlices[3].yPx + mixedSlices[3].heightPx))
        assertEquals(paragraphGapPx, mixedSlices[5].yPx - (mixedSlices[4].yPx + mixedSlices[4].heightPx))

        // Blockquote starting with a list + two adjacent separate quoted lists do not merge
        val adjacentDoc = ParsedDocument.create(
            docId = "adj_quoted_lists",
            title = "Adjacent Quoted Lists",
            author = null,
            blocks = listOf(
                DocBlock.Paragraph(RichText.plain("Lead")),
                DocBlock.ListItem(prefix = "•", text = RichText.plain("Group 1 item"), depth = 0, quoteGroupId = 1),
                DocBlock.ListItem(prefix = "•", text = RichText.plain("Group 2 item A"), depth = 0, quoteGroupId = 2),
                DocBlock.ListItem(prefix = "•", text = RichText.plain("Group 2 item B"), depth = 0, quoteGroupId = 2),
                DocBlock.Paragraph(RichText.plain("Tail")),
            ),
        )
        val adjRes = engine.paginate(
            doc = adjacentDoc,
            viewportWidthPx = 480,
            viewportHeightPx = 1000,
            formatting = fmt,
            density = 1f,
            scaledDensity = 1f,
            finalPageFooterReservePx = 0,
        )
        val adjSlices = adjRes.pages.single().items.filterIsInstance<PageSlice.TextSlice>()
        val adjRuns = computePageQuoteBarRuns(adjRes.pages.single().items)
        assertEquals(2, adjRuns.size)
        assertEquals(adjSlices[1].yPx, adjRuns[0].topPx)
        assertEquals(adjSlices[1].yPx + adjSlices[1].heightPx, adjRuns[0].bottomPx)
        assertEquals(adjSlices[2].yPx, adjRuns[1].topPx)
        assertEquals(adjSlices[3].yPx + adjSlices[3].heightPx, adjRuns[1].bottomPx)
        assertEquals(paragraphGapPx + (paragraphGapPx / 2), adjSlices[2].yPx - (adjSlices[1].yPx + adjSlices[1].heightPx))

        // Quoted Heading inside blockquote shares indent and merges into the same QuoteBarRun
        val headingQuoteDoc = ParsedDocument.create(
            docId = "heading_quoted",
            title = "Quoted Heading",
            author = null,
            blocks = listOf(
                DocBlock.Blockquote(RichText.plain("Before heading"), quoteGroupId = 5),
                DocBlock.Heading(level = 2, text = RichText.plain("Quoted section"), quoteGroupId = 5),
                DocBlock.ListItem(prefix = "•", text = RichText.plain("Bullet after heading"), quoteGroupId = 5),
            ),
        )
        val headingQuoteRes = engine.paginate(
            doc = headingQuoteDoc,
            viewportWidthPx = 480,
            viewportHeightPx = 1000,
            formatting = fmt,
            density = 1f,
            scaledDensity = 1f,
            finalPageFooterReservePx = 0,
        )
        val hqSlices = headingQuoteRes.pages.single().items.filterIsInstance<PageSlice.TextSlice>()
        assertEquals(hqSlices[0].xPx, hqSlices[1].xPx)
        assertEquals(1, computePageQuoteBarRuns(headingQuoteRes.pages.single().items).size)
    }

    @Test
    fun paginate_quotedListsSplitAcrossPagesRespectCssAndNarrowWidthBounds() {
        val recording = RecordingParagraphMeasurer()
        val recEngine = PageLayoutEngine(recording)
        val fmt = ReaderFormatting(fontSizeSp = 18, publisherStyles = PublisherStyleOptions.ALL_ON)

        // 1. Multi-page split of a blockquote with long quoted list items keeps 1 continuous QuoteBarRun per page
        val longItems = (1..5).map { idx ->
            DocBlock.ListItem(
                prefix = "•",
                text = RichText.plain(
                    "Quoted list item $idx with enough words alpha beta gamma delta epsilon zeta eta theta iota kappa lambda mu nu xi omicron pi.",
                ),
                quoteGroupId = 9,
            )
        }
        val splitRes = engine.paginate(
            doc = ParsedDocument.create("split_quoted_list", "Split", null, longItems),
            viewportWidthPx = 320,
            viewportHeightPx = 300,
            formatting = fmt,
            density = 1f,
            scaledDensity = 1f,
            finalPageFooterReservePx = 0,
        )
        assertTrue("Expected quoted list to span >= 2 pages", splitRes.pageCount >= 2)
        for (page in splitRes.pages) {
            val pageSlices = page.items.filterIsInstance<PageSlice.TextSlice>()
            assertTrue(pageSlices.isNotEmpty())
            assertEquals(1, computePageQuoteBarRuns(page.items).size)
        }
        val contSlice = splitRes.pages
            .flatMap { it.items }
            .filterIsInstance<PageSlice.TextSlice>()
            .first { it.firstLine > 0 }
        assertNull(contSlice.listPrefix)
        assertTrue(contSlice.quoteBarWidthPx > 0)
        assertEquals(9, contSlice.quoteGroupId)

        // 2. CSS fontStyle = NORMAL override toggles with textDecorations and deep depth clamps within narrow width
        val styledDoc = ParsedDocument.create(
            docId = "styled_narrow_list",
            title = "Styled Narrow",
            author = null,
            blocks = listOf(
                DocBlock.ListItem(
                    prefix = "•",
                    text = RichText.plain("Styled quoted item"),
                    depth = 4,
                    quoteGroupId = 3,
                    publisherStyle = PublisherBlockStyle(fontStyle = CssFontStyle.NORMAL),
                ),
            ),
        )
        val resOn = recEngine.paginate(
            doc = styledDoc,
            viewportWidthPx = 220,
            viewportHeightPx = 800,
            formatting = fmt,
            density = 1f,
            scaledDensity = 1f,
            finalPageFooterReservePx = 0,
        )
        assertFalse(recording.capturedRequests.single().style.italic)
        val narrowSlice = resOn.pages.single().items.filterIsInstance<PageSlice.TextSlice>().single()
        val contentLeft = resOn.layoutMetrics.outerHorizontalMarginPx
        val contentWidth = resOn.layoutMetrics.paneWidthPx - 2 * contentLeft
        assertTrue(narrowSlice.xPx + narrowSlice.widthPx <= contentLeft + contentWidth)

        recording.capturedRequests.clear()
        recEngine.paginate(
            doc = styledDoc,
            viewportWidthPx = 220,
            viewportHeightPx = 800,
            formatting = ReaderFormatting(
                fontSizeSp = 18,
                publisherStyles = PublisherStyleOptions.DEFAULT.copy(textDecorations = false),
            ),
            density = 1f,
            scaledDensity = 1f,
            finalPageFooterReservePx = 0,
        )
        assertTrue(recording.capturedRequests.single().style.italic)

        // 3. computeContentStamp distinguishes quoteGroupId = 0 vs 1
        val stamp0 = PageLayoutEngine.computeContentStamp(
            ParsedDocument.create("s", "S", null, listOf(DocBlock.ListItem("•", RichText.plain("X"), quoteGroupId = 0))),
        )
        val stamp1 = PageLayoutEngine.computeContentStamp(
            ParsedDocument.create("s", "S", null, listOf(DocBlock.ListItem("•", RichText.plain("X"), quoteGroupId = 1))),
        )
        assertFalse(stamp0 == stamp1)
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
    fun listItemContinuation_preservesIndentOmitsDuplicateBulletAndAddsParagraphGap() {
        val engine = PageLayoutEngine(DeterministicTestMeasurer())
        val doc = ParsedDocument.create(
            docId = "list_cont",
            title = "List Continuation",
            author = null,
            blocks = listOf(
                DocBlock.ListItem(prefix = "•", text = RichText.plain("First paragraph inside bullet."), depth = 0),
                DocBlock.ListItem(prefix = "", text = RichText.plain("Second paragraph inside same bullet."), depth = 0),
                DocBlock.ListItem(prefix = "•", text = RichText.plain("Next bullet item."), depth = 0),
            ),
        )
        val paginated = engine.paginate(
            doc = doc,
            viewportWidthPx = 480,
            viewportHeightPx = 800,
            formatting = ReaderFormatting(fontSizeSp = 18),
            density = 1.5f,
            scaledDensity = 1.5f,
            finalPageFooterReservePx = 0,
        )
        val slices = paginated.pages.single().items.filterIsInstance<PageSlice.TextSlice>()
        assertEquals(3, slices.size)
        assertEquals("•", slices[0].listPrefix)
        assertEquals("", slices[1].listPrefix)
        assertEquals("•", slices[2].listPrefix)
        // Continuation paragraph aligns horizontally with its parent bullet text
        assertEquals(slices[0].xPx, slices[1].xPx)
        assertEquals(slices[0].widthPx, slices[1].widthPx)
        // Clear vertical gap between para 1 and continuation para 2, and >= gap before next bullet
        val intraItemGap = slices[1].yPx - (slices[0].yPx + slices[0].heightPx)
        val interItemGap = slices[2].yPx - (slices[1].yPx + slices[1].heightPx)
        assertTrue("Expected positive gap between bullet paragraphs, got $intraItemGap", intraItemGap >= 10)
        assertTrue("Expected inter-item gap ($interItemGap) >= intra-item gap ($intraItemGap)", interItemGap >= intraItemGap)

        // Content stamp distinguishes prefix "•" vs ""
        val stampWithBullet = PageLayoutEngine.computeContentStamp(
            ParsedDocument.create("s", "S", null, listOf(DocBlock.ListItem("•", RichText.plain("X")))),
        )
        val stampContinuation = PageLayoutEngine.computeContentStamp(
            ParsedDocument.create("s", "S", null, listOf(DocBlock.ListItem("", RichText.plain("X")))),
        )
        assertFalse(stampWithBullet == stampContinuation)

        // Blockquote-nested ListItem continuation keeps quoteGroupId > 0 and positive intra-item gap
        val quoteDoc = ParsedDocument.create(
            docId = "bq_list_cont",
            title = "Quoted List Continuation",
            author = null,
            blocks = listOf(
                DocBlock.ListItem(prefix = "•", text = RichText.plain("Quoted first bullet paragraph."), depth = 0, quoteGroupId = 3),
                DocBlock.ListItem(prefix = "", text = RichText.plain("Quoted continuation paragraph."), depth = 0, quoteGroupId = 3),
                DocBlock.ListItem(prefix = "•", text = RichText.plain("Quoted second bullet."), depth = 0, quoteGroupId = 3),
            ),
        )
        val quotePaginated = engine.paginate(
            doc = quoteDoc,
            viewportWidthPx = 480,
            viewportHeightPx = 800,
            formatting = ReaderFormatting(fontSizeSp = 18),
            density = 1.5f,
            scaledDensity = 1.5f,
            finalPageFooterReservePx = 0,
        )
        val quoteSlices = quotePaginated.pages.single().items.filterIsInstance<PageSlice.TextSlice>()
        assertEquals(3, quoteSlices.size)
        assertTrue(quoteSlices.all { it.quoteGroupId == 3 })
        assertEquals(quoteSlices[0].xPx, quoteSlices[1].xPx)
        val quotedIntraGap = quoteSlices[1].yPx - (quoteSlices[0].yPx + quoteSlices[0].heightPx)
        val quotedInterGap = quoteSlices[2].yPx - (quoteSlices[1].yPx + quoteSlices[1].heightPx)
        assertTrue("Expected positive gap inside quoted list continuation, got $quotedIntraGap", quotedIntraGap >= 10)
        assertTrue("Expected quoted inter-item gap ($quotedInterGap) >= intra-item gap ($quotedIntraGap)", quotedInterGap >= quotedIntraGap)
    }

    @Test
    fun trySplitTrailingTextSlice_movesBalancedMultiLineSuffixOntoFinalPage() {
        // Each line is 20px tall; viewport height=260, verticalMargin=20 -> contentTop=20, contentBottom=240 (budget=220).
        // With 10-line paragraph (200px) + finalPageFooterReservePx=120 -> availOnFinal=100 (fits 5 lines).
        // Without rebalance all 10 lines fit on page 0 (y=20..220), leaving 20px < 120px footer reserve,
        // so trySplitTrailingTextSlice should move 5 lines (100px <= 100px) onto page 1, not just 1 line!
        val fixedLineMeasurer = object : ParagraphMeasurer {
            override fun measure(request: MeasureRequest): MeasuredParagraph {
                val lines = request.text.plainText.split('\n')
                val lineHeight = 20
                return object : MeasuredParagraph {
                    override val lineCount: Int = lines.size
                    override val totalHeightPx: Int = lines.size * lineHeight
                    override val renderHandle: Any? = null
                    override fun getLineTop(line: Int): Int = line * lineHeight
                    override fun getLineBottom(line: Int): Int = (line + 1) * lineHeight
                    override fun getLineCharStart(line: Int): Int =
                        lines.take(line).sumOf { it.length + 1 }
                    override fun getLineCharEnd(line: Int): Int =
                        getLineCharStart(line) + lines[line].length
                }
            }
        }
        val engine = PageLayoutEngine(measurer = fixedLineMeasurer)
        val tenLines = (1..10).joinToString("\n") { "Line $it content" }
        val doc = ParsedDocument.create(
            docId = "trailing_balance",
            title = "Balance",
            author = null,
            blocks = listOf(DocBlock.Paragraph(RichText.plain(tenLines))),
        )
        val paginated = engine.paginate(
            doc = doc,
            viewportWidthPx = 400,
            viewportHeightPx = 260,
            formatting = ReaderFormatting(fontSizeSp = 18, horizontalMarginDp = 16, verticalMarginDp = 20),
            density = 1f,
            scaledDensity = 1f,
            finalPageFooterReservePx = 120,
        )
        assertEquals(2, paginated.pages.size)
        val tailSlice = paginated.pages[1].items.filterIsInstance<PageSlice.TextSlice>().single()
        val movedLineCount = tailSlice.lastLine - tailSlice.firstLine + 1
        assertEquals("Expected 5 lines balanced onto final page", 5, movedLineCount)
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
    fun computeContentStamp_distinguishesSameLengthEditsHeadingLevelsCaptionsAndStructuralBlocks() {
        fun stamp(vararg blocks: DocBlock): Int =
            PageLayoutEngine.computeContentStamp(ParsedDocument.create("doc", "Title", null, blocks.toList()))

        // Same-length paragraph text edit
        assertFalse(stamp(DocBlock.Paragraph(RichText.plain("aaaa"))) == stamp(DocBlock.Paragraph(RichText.plain("bbbb"))))
        // Caption flag on Paragraph
        assertFalse(
            stamp(DocBlock.Paragraph(RichText.plain("Cap"), isCaption = false)) ==
                stamp(DocBlock.Paragraph(RichText.plain("Cap"), isCaption = true)),
        )
        // Heading level change
        assertFalse(
            stamp(DocBlock.Heading(1, RichText.plain("Title"))) ==
                stamp(DocBlock.Heading(2, RichText.plain("Title"))),
        )
        // Same text as Heading vs Paragraph vs Blockquote vs CodeBlock
        val sPara = stamp(DocBlock.Paragraph(RichText.plain("Same")))
        val sQuote = stamp(DocBlock.Blockquote(RichText.plain("Same")))
        val sCode = stamp(DocBlock.CodeBlock("Same"))
        val sCodeDiff = stamp(DocBlock.CodeBlock("Diff"))
        assertFalse(sPara == sQuote)
        assertFalse(sPara == sCode)
        assertFalse(sCode == sCodeDiff)
        // Structural singleton blocks
        assertFalse(stamp(DocBlock.HorizontalRule) == stamp(DocBlock.PageBreak))
        assertFalse(stamp(DocBlock.HorizontalRule) == stamp(DocBlock.ArticleHeaderRule))
    }

    @Test
    fun parsedDocument_contentStampIsMemoizedAndMatchesComputeContentStamp() {
        val doc = ParsedDocument.create(
            docId = "memo_stamp",
            title = "Memo",
            author = "Author",
            blocks = listOf(
                DocBlock.Heading(1, RichText.plain("Chapter 1")),
                DocBlock.Paragraph(RichText.plain("Body paragraph text.")),
            ),
        )
        assertEquals(PageLayoutEngine.computeContentStamp(doc), doc.contentStamp)
        assertEquals(doc.contentStamp, doc.contentStamp)
    }

    @OptIn(ExperimentalCoroutinesApi::class)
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
        val delegate = DeterministicTestMeasurer()
        val measureCount = AtomicInteger(0)
        var jobRef: Job? = null
        val cancellingMeasurer = object : ParagraphMeasurer {
            override fun measure(request: MeasureRequest): MeasuredParagraph {
                // Cancel mid-layoutBlockRange once background chapter measurement starts
                if (measureCount.incrementAndGet() == 8) {
                    jobRef?.cancel(CancellationException("Cancelled mid-layoutBlockRange"))
                }
                return delegate.measure(request)
            }
        }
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
        val delegate = DeterministicTestMeasurer()
        var clearOnce = true
        lateinit var syncEngine: PageLayoutEngine
        val clearingMeasurer = object : ParagraphMeasurer {
            override fun measure(request: MeasureRequest): MeasuredParagraph {
                if (clearOnce) {
                    clearOnce = false
                    syncEngine.clearCache()
                }
                return delegate.measure(request)
            }
        }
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
        val delegate = DeterministicTestMeasurer()
        val forLayoutPassCalls = AtomicInteger(0)
        val countingMeasurer = object : ParagraphMeasurer {
            override fun forLayoutPass(): ParagraphMeasurer {
                forLayoutPassCalls.incrementAndGet()
                return DeterministicTestMeasurer()
            }

            override fun measure(request: MeasureRequest): MeasuredParagraph = delegate.measure(request)
        }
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
            "Expected at most ${1 + parallelism} forLayoutPass() calls, got ${forLayoutPassCalls.get()}",
            forLayoutPassCalls.get() in 1..(1 + parallelism),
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
    fun paginateProgressive_emptyTableChapterParityWithPaginate() = runTest {
        val testDispatcher = StandardTestDispatcher(testScheduler)
        val formatting = ReaderFormatting()
        val emptyTable = DocBlock.TableBlock(
            rows = emptyList(),
            columnCount = 0,
            columnAlignments = emptyList(),
            hasExplicitHeader = false,
        )

        // 1. Empty table chapter in the middle
        val middleEmptyDoc = ParsedDocument.create(
            docId = "empty_table_mid",
            title = "Middle Empty Table",
            author = null,
            blocks = listOf(
                DocBlock.Paragraph(RichText.plain("Chapter 1 body paragraph.")),
                DocBlock.PageBreak,
                emptyTable,
                DocBlock.PageBreak,
                DocBlock.Paragraph(RichText.plain("Chapter 3 body paragraph.")),
            ),
        )
        val midRef = PageLayoutEngine(DeterministicTestMeasurer()).paginate(
            doc = middleEmptyDoc,
            viewportWidthPx = 480,
            viewportHeightPx = 768,
            formatting = formatting,
            finalPageFooterReservePx = 120,
        )
        val midProg = PageLayoutEngine(DeterministicTestMeasurer()).paginateProgressive(
            doc = middleEmptyDoc,
            viewportWidthPx = 480,
            viewportHeightPx = 768,
            formatting = formatting,
            targetCharOffset = 0,
            finalPageFooterReservePx = 120,
            layoutDispatcher = testDispatcher,
        )
        assertPaginatedDocumentsEqual(midRef, midProg, "middleEmptyTable")

        // 2. Empty table chapter at the end (forces final-page footer rebalance on prior non-empty chapter)
        val trailingEmptyDoc = ParsedDocument.create(
            docId = "empty_table_end",
            title = "Trailing Empty Table",
            author = null,
            blocks = buildList {
                repeat(18) { idx ->
                    add(DocBlock.Paragraph(RichText.plain("Paragraph $idx filling the page down into the footer reserve zone.")))
                }
                add(DocBlock.PageBreak)
                add(emptyTable)
            },
        )
        val endRef = PageLayoutEngine(DeterministicTestMeasurer()).paginate(
            doc = trailingEmptyDoc,
            viewportWidthPx = 480,
            viewportHeightPx = 768,
            formatting = formatting,
            finalPageFooterReservePx = 180,
        )
        val endProg = PageLayoutEngine(DeterministicTestMeasurer()).paginateProgressive(
            doc = trailingEmptyDoc,
            viewportWidthPx = 480,
            viewportHeightPx = 768,
            formatting = formatting,
            targetCharOffset = 0,
            finalPageFooterReservePx = 180,
            layoutDispatcher = testDispatcher,
        )
        assertPaginatedDocumentsEqual(endRef, endProg, "trailingEmptyTableFooterRebalance")

        // 3. Targeting an empty-table chapter still emits a valid non-empty partial doc
        var targetedPartial: PaginatedDocument? = null
        val targetEmptyProg = PageLayoutEngine(DeterministicTestMeasurer()).paginateProgressive(
            doc = middleEmptyDoc,
            viewportWidthPx = 480,
            viewportHeightPx = 768,
            formatting = formatting,
            targetCharOffset = middleEmptyDoc.blockStartOffsets[2],
            finalPageFooterReservePx = 120,
            layoutDispatcher = testDispatcher,
            onPartial = { targetedPartial = it },
        )
        assertNotNull(targetedPartial)
        assertTrue(targetedPartial!!.pages.isNotEmpty())
        assertPaginatedDocumentsEqual(midRef, targetEmptyProg, "targetEmptyChapter")

        // 4. All chapters empty -> single fallback blank page matching paginate()
        val allEmptyDoc = ParsedDocument.create(
            docId = "all_empty_tables",
            title = "All Empty",
            author = null,
            blocks = listOf(emptyTable, DocBlock.PageBreak, emptyTable),
        )
        val allEmptyRef = PageLayoutEngine(DeterministicTestMeasurer()).paginate(
            doc = allEmptyDoc,
            viewportWidthPx = 480,
            viewportHeightPx = 768,
            formatting = formatting,
        )
        val allEmptyProg = PageLayoutEngine(DeterministicTestMeasurer()).paginateProgressive(
            doc = allEmptyDoc,
            viewportWidthPx = 480,
            viewportHeightPx = 768,
            formatting = formatting,
            layoutDispatcher = testDispatcher,
        )
        assertEquals(1, allEmptyProg.pageCount)
        assertPaginatedDocumentsEqual(allEmptyRef, allEmptyProg, "allEmptyTables")
    }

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

    private fun assertPaginatedDocumentsEqual(
        expected: PaginatedDocument,
        actual: PaginatedDocument,
        context: String,
    ) {
        assertEquals("$context: docId", expected.docId, actual.docId)
        assertEquals("$context: totalChars", expected.totalChars, actual.totalChars)
        assertEquals("$context: chapterStartPages", expected.chapterStartPages, actual.chapterStartPages)
        assertEquals("$context: layoutMetrics", expected.layoutMetrics, actual.layoutMetrics)
        assertEquals("$context: contentStamp", expected.contentStamp, actual.contentStamp)
        assertEquals("$context: isComplete", expected.isComplete, actual.isComplete)
        assertEquals("$context: provisionalBookPageEstimate", expected.provisionalBookPageEstimate, actual.provisionalBookPageEstimate)
        assertEquals("$context: pageCount", expected.pages.size, actual.pages.size)
        for (i in expected.pages.indices) {
            val ep = expected.pages[i]
            val ap = actual.pages[i]
            assertEquals("$context page[$i]: pageIndex", ep.pageIndex, ap.pageIndex)
            assertEquals("$context page[$i]: startCharOffset", ep.startCharOffset, ap.startCharOffset)
            assertEquals("$context page[$i]: endCharOffset", ep.endCharOffset, ap.endCharOffset)
            assertEquals("$context page[$i]: activeChapterTitle", ep.activeChapterTitle, ap.activeChapterTitle)
            assertEquals("$context page[$i]: isFinalPage", ep.isFinalPage, ap.isFinalPage)
            assertEquals("$context page[$i]: contentBottomPx", ep.contentBottomPx, ap.contentBottomPx)
            assertEquals("$context page[$i]: items.size", ep.items.size, ap.items.size)
            for (j in ep.items.indices) {
                val es = ep.items[j]
                val as_ = ap.items[j]
                if (es is PageSlice.TextSlice && as_ is PageSlice.TextSlice) {
                    assertEquals(
                        "$context page[$i] slice[$j]",
                        es.copy(measuredParagraph = as_.measuredParagraph),
                        as_,
                    )
                    assertEquals("$context page[$i] slice[$j]: lineCount", es.measuredParagraph.lineCount, as_.measuredParagraph.lineCount)
                    assertEquals("$context page[$i] slice[$j]: totalHeightPx", es.measuredParagraph.totalHeightPx, as_.measuredParagraph.totalHeightPx)
                } else {
                    assertEquals("$context page[$i] slice[$j]", es, as_)
                }
            }
        }
    }

    private fun allocateTestTypeface(): Typeface {
        val unsafeClass = Class.forName("sun.misc.Unsafe")
        val unsafeField = unsafeClass.getDeclaredField("theUnsafe").apply { isAccessible = true }
        val unsafe = unsafeField.get(null)
        val allocateInstance = unsafeClass.getMethod("allocateInstance", Class::class.java)
        return allocateInstance.invoke(unsafe, Typeface::class.java) as Typeface
    }

    private fun assertNullOrEquals(expected: String?, actual: String?) {
        assertEquals(expected, actual)
    }
}
