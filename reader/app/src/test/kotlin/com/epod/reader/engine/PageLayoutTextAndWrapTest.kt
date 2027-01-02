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
import com.epod.reader.engine.html.HtmlBlockParser
import com.epod.reader.engine.layout.AndroidStaticLayoutMeasurer
import com.epod.reader.engine.layout.InlineWeightStyleSpan
import com.epod.reader.engine.layout.ListItemRunMetrics
import com.epod.reader.engine.layout.PARAGRAPH_GAP_EM
import com.epod.reader.engine.layout.PageLayoutEngine
import com.epod.reader.engine.layout.PageLayoutTextSpecBuilder
import com.epod.reader.engine.layout.ScaledTextSizeSpan
import com.epod.reader.engine.layout.computePageQuoteBarRuns
import com.epod.reader.engine.model.BlockAlignment
import com.epod.reader.engine.model.BlockTextAlign
import com.epod.reader.engine.model.BlockTextStyle
import com.epod.reader.engine.model.CssFontStyle
import com.epod.reader.engine.model.CssFontWeight
import com.epod.reader.engine.model.DocBlock
import com.epod.reader.engine.model.InlineStyle
import com.epod.reader.engine.model.InlineStyleSpan
import com.epod.reader.engine.model.MarginPreset
import com.epod.reader.engine.model.MeasureRequest
import com.epod.reader.engine.model.PageSlice
import com.epod.reader.engine.model.ParsedDocument
import com.epod.reader.engine.model.PublisherBlockStyle
import com.epod.reader.engine.model.PublisherStyleOptions
import com.epod.reader.engine.model.ReaderFontFamily
import com.epod.reader.engine.model.ReaderFormatting
import com.epod.reader.engine.model.RichText
import com.epod.reader.engine.model.TextSliceRole
import com.epod.reader.engine.model.charLength
import com.epod.reader.engine.model.computeContentStamp


class PageLayoutTextAndWrapTest {

    private val engine = PageLayoutEngine(DeterministicTestMeasurer())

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
            "Consecutive paragraphs must use PARAGRAPH_GAP_EM = 0.65f gap",
            expectedParagraphGapPx,
            slices[1].yPx - (slices[0].yPx + slices[0].heightPx),
        )
        assertEquals(blocks.sumOf { it.charLength() }, paginated.totalChars)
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
        val loaderWidths = mutableListOf<Int?>()
        val typefaces = HashMap<Pair<Triple<String, EInkFontWeight, Int>, Int?>, Typeface>()
        val measurer = AndroidStaticLayoutMeasurer(
            context = null,
            userFontsProvider = { listOf(userFont, userMonoFont) },
            typefaceLoader = { family, weight, widthPercent, style ->
                val triple = Triple(family.id, weight, style)
                loaderCalls += triple
                loaderWidths += widthPercent
                typefaces.getOrPut(triple to widthPercent) { allocateTestTypeface() }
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
            InlineWeightStyleSpan.mergeStyleFlags(
                baseStyle = Typeface.NORMAL,
                existingStyleFlags = Typeface.NORMAL,
                styleFlag = Typeface.BOLD,
            ),
        )
        assertEquals(
            Typeface.BOLD_ITALIC,
            InlineWeightStyleSpan.mergeStyleFlags(
                baseStyle = Typeface.NORMAL,
                existingStyleFlags = Typeface.BOLD,
                styleFlag = Typeface.ITALIC,
            ),
        )
        assertSame(
            boldItalicTf,
            InlineWeightStyleSpan.selectTypefaceFor(
                baseStyle = Typeface.BOLD,
                existingStyleFlags = Typeface.NORMAL,
                styleFlag = Typeface.ITALIC,
                boldTypeface = boldTf,
                italicTypeface = italicTf,
                boldItalicTypeface = boldItalicTf,
            ),
        )
        val span = InlineWeightStyleSpan(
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
    fun androidStaticLayoutMeasurer_andTextSpecBuilder_propagateWidthAndIsolateCodeSpans() {
        val loaderHistory = mutableListOf<Pair<String, Int?>>()
        val typefaces = HashMap<Triple<String, Int?, Int>, Typeface>()
        val measurer = AndroidStaticLayoutMeasurer(
            context = null,
            typefaceLoader = { family, _, widthPercent, style ->
                loaderHistory += family.id to widthPercent
                typefaces.getOrPut(Triple(family.id, widthPercent, style)) { allocateTestTypeface() }
            },
        )

        // Noto Serif caches width 85 separately from default (null == 100), while Literata ignores width
        val notoDefault = measurer.resolveTypefaceOrNull("noto_serif", EInkFontWeight.REGULAR, Typeface.NORMAL, fontWidthPercent = null)
        val noto100 = measurer.resolveTypefaceOrNull("noto_serif", EInkFontWeight.REGULAR, Typeface.NORMAL, fontWidthPercent = 100)
        val noto85 = measurer.resolveTypefaceOrNull("noto_serif", EInkFontWeight.REGULAR, Typeface.NORMAL, fontWidthPercent = 85)
        assertSame(notoDefault, noto100)
        assertNotSame(notoDefault, noto85)
        assertTrue(measurer.isTypefaceCachedForTest("noto_serif", EInkFontWeight.REGULAR, Typeface.NORMAL, isUserFont = false, fontWidthPercent = 100))
        assertTrue(measurer.isTypefaceCachedForTest("noto_serif", EInkFontWeight.REGULAR, Typeface.NORMAL, isUserFont = false, fontWidthPercent = 85))

        val litNull = measurer.resolveTypefaceOrNull("literata", EInkFontWeight.REGULAR, Typeface.NORMAL, fontWidthPercent = null)
        val lit85 = measurer.resolveTypefaceOrNull("literata", EInkFontWeight.REGULAR, Typeface.NORMAL, fontWidthPercent = 85)
        assertSame(litNull, lit85)

        // resolveMeasurementStyle keeps width for body blocks and strips width for code blocks
        val bodyStyle = measurer.resolveMeasurementStyle(
            BlockTextStyle(
                fontFamily = ReaderFontFamily.SERIF,
                fontId = "noto_serif",
                fontWeight = EInkFontWeight.MEDIUM,
                fontWidthPercent = 80,
                textSizePx = 24f,
                lineHeightMultiplier = 1.2f,
            ),
        )
        assertEquals(80, bodyStyle.effectiveWidthPercent)
        assertNull(bodyStyle.codeFontWidthPercent)

        val codeStyle = measurer.resolveMeasurementStyle(
            BlockTextStyle(
                fontFamily = ReaderFontFamily.SERIF,
                fontId = "noto_serif",
                fontWeight = EInkFontWeight.MEDIUM,
                fontWidthPercent = 80,
                textSizePx = 24f,
                lineHeightMultiplier = 1.2f,
                isCodeBlock = true,
            ),
        )
        assertEquals(EInkFontCatalog.DEFAULT_READING_MONO_ID, codeStyle.effectiveFontId)
        assertNull(codeStyle.effectiveWidthPercent)
        assertNull(codeStyle.codeFontWidthPercent)

        // PaintKey distinguishes widthPercent in pass paintPool
        val paintPool = HashMap<AndroidStaticLayoutMeasurer.PaintKey, TextPaint>()
        val paint80 = measurer.obtainTextPaint(bodyStyle, 24f, paintPool)
        val paint95 = measurer.obtainTextPaint(bodyStyle.copy(effectiveWidthPercent = 95), 24f, paintPool)
        assertNotSame(paint80, paint95)
        assertEquals(2, paintPool.size)

        // buildSpannable propagates baseFontWidthPercent to inline BOLD/ITALIC spans and null to inline CODE
        loaderHistory.clear()
        val rich = RichText(
            plainText = "bold ital code",
            spans = listOf(
                InlineStyleSpan(0, 4, InlineStyle.BOLD),
                InlineStyleSpan(5, 9, InlineStyle.ITALIC),
                InlineStyleSpan(10, 14, InlineStyle.CODE),
            ),
        )
        measurer.buildSpannable(
            rich = rich,
            baseFontId = "noto_serif",
            baseFontWeight = EInkFontWeight.REGULAR,
            baseStyle = Typeface.NORMAL,
            codeFontId = EInkFontCatalog.DEFAULT_READING_MONO_ID,
            codeFontWeight = EInkFontWeight.REGULAR,
            customFontGeneration = 0L,
            baseFontWidthPercent = 75,
            codeFontWidthPercent = null,
        )
        assertTrue(loaderHistory.any { it == ("noto_serif" to 75) })
        assertTrue(loaderHistory.any { it == (EInkFontCatalog.DEFAULT_READING_MONO_ID to null) })
        assertFalse(loaderHistory.any { it.first == EInkFontCatalog.DEFAULT_READING_MONO_ID && it.second != null })

        // PageLayoutEngine propagates formatting.fontWidthPercent to body/heading/quote/list and keeps code/meta null
        val recorder = RecordingParagraphMeasurer()
        val localEngine = PageLayoutEngine(recorder)
        val doc = ParsedDocument.create(
            docId = "width_doc",
            title = "Width Doc",
            author = "Author",
            blocks = listOf(
                DocBlock.ArticleMeta(RichText.plain("Author · Example")),
                DocBlock.Heading(level = 1, text = RichText.plain("Heading")),
                DocBlock.Paragraph(RichText.plain("Body paragraph text.")),
                DocBlock.Blockquote(RichText.plain("Quoted text."), quoteGroupId = 1),
                DocBlock.ListItem(prefix = "•", text = RichText.plain("Bullet item."), depth = 0),
                DocBlock.CodeBlock("val x = 1"),
            ),
        )
        val fmt80 = ReaderFormatting(fontId = "noto_serif", fontWidthPercent = 80)
        localEngine.paginate(doc, 480, 800, fmt80, density = 1.5f, scaledDensity = 1.5f, finalPageFooterReservePx = 0)
        assertNull(recorder.capturedRequests.first { it.text.plainText == "Author · Example" }.style.fontWidthPercent)
        assertEquals(80, recorder.capturedRequests.first { it.text.plainText == "Heading" }.style.fontWidthPercent)
        assertEquals(80, recorder.capturedRequests.first { it.text.plainText == "Body paragraph text." }.style.fontWidthPercent)
        assertEquals(80, recorder.capturedRequests.first { it.text.plainText == "Quoted text." }.style.fontWidthPercent)
        assertEquals(80, recorder.capturedRequests.first { it.text.plainText == "Bullet item." }.style.fontWidthPercent)
        assertNull(recorder.capturedRequests.first { it.text.plainText == "val x = 1" }.style.fontWidthPercent)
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
            allOn.count { it.first is InlineWeightStyleSpan },
        )
        assertTrue(allOn.any { it.first is InlineWeightStyleSpan && it.second == 0 && it.third == 4 })
        assertTrue(allOn.any { it.first is InlineWeightStyleSpan && it.second == 5 && it.third == 10 })
        assertTrue(allOn.any { it.first is InlineWeightStyleSpan && it.second == 11 && it.third == 15 })
        assertTrue(allOn.any { it.first is InlineWeightStyleSpan && it.second == 16 && it.third == 21 })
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
            it.first is InlineWeightStyleSpan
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
            decoOnSizingOff.count { it.first is InlineWeightStyleSpan },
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
        val fixedLineMeasurer = ScriptedParagraphMeasurer(
            measureBlock = { request ->
                val h = if (request.text.plainText == "Lead paragraph") 120 else 20
                FixedMeasuredParagraph(intArrayOf(0), intArrayOf(h), intArrayOf(0), intArrayOf(request.text.length))
            },
        )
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
        val fixedMeasurer = ScriptedParagraphMeasurer(
            measureBlock = { request ->
                val h = if (request.text.plainText == "Lead") 140 else 20
                FixedMeasuredParagraph(intArrayOf(0), intArrayOf(h), intArrayOf(0), intArrayOf(request.text.length), lastLineTrailingExtraPx = trailingExtra)
            },
        )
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
        val engine = PageLayoutEngine(measurer = FixedNewlineParagraphMeasurer(lineHeightPx = 20))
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
    fun orderedList_sizesGutterDynamicallyForMultiDigitMarkersAcrossFontSizes() {
        val measurer = DeterministicTestMeasurer()
        val listEngine = PageLayoutEngine(measurer)
        val html = """
            <ol start="8">
              <li>Wait.</li>
              <li>Write a eulogy for Om with enough text to wrap across multiple lines cleanly.</li>
              <li>So it goes.</li>
              <li>Receive a short note directing attention to an announcement that wraps across lines.</li>
            </ol>
            <ol start="99">
              <li>Penultimate item.</li>
              <li>Hundredth item with wrapped text to verify triple-digit hanging indent spacing.</li>
            </ol>
        """.trimIndent()
        val parsed = HtmlBlockParser.parseBlocks(html)
        val doc = ParsedDocument.create("multi_digit_ol", "Multi-Digit OL", null, parsed.blocks)

        for (fontSizeSp in listOf(18, 28, 34)) {
            val fmt = ReaderFormatting(fontSizeSp = fontSizeSp)
            val density = 2f
            val scaledDensity = 2f
            val paginated = listEngine.paginate(
                doc = doc,
                viewportWidthPx = 800,
                viewportHeightPx = 3000,
                formatting = fmt,
                density = density,
                scaledDensity = scaledDensity,
                finalPageFooterReservePx = 0,
            )
            val slices = paginated.pages.flatMap { it.items }.filterIsInstance<PageSlice.TextSlice>()
            assertEquals("Expected 6 list slices at ${fontSizeSp}sp", 6, slices.size)

            val style = BlockTextStyle(
                fontFamily = fmt.fontFamily,
                textSizePx = fontSizeSp * scaledDensity,
                lineHeightMultiplier = fmt.lineHeightMultiplier,
                fontId = fmt.fontId,
                fontWeight = fmt.fontWeight,
            )
            val minGapPx = (fontSizeSp * scaledDensity * 0.35f).roundToInt().coerceAtLeast((6f * density).roundToInt())

            // Verify every item keeps full marker + gap before textLeftPx
            val expectedPrefixes = listOf("8.", "9.", "10.", "11.", "99.", "100.")
            slices.forEachIndexed { idx, slice ->
                assertEquals(expectedPrefixes[idx], slice.listPrefix)
                val markerW = measurer.measureIntrinsicWidthPx(RichText.plain(expectedPrefixes[idx]), style)
                val gap = slice.xPx - (slice.listPrefixX + markerW)
                assertTrue(
                    "fontSize=${fontSizeSp}sp prefix=${expectedPrefixes[idx]} expected gap >= $minGapPx, got $gap (prefixX=${slice.listPrefixX}, markerW=$markerW, xPx=${slice.xPx})",
                    gap >= minGapPx,
                )
            }

            // Items 8.-11. share a single run and hanging indent; periods right-align cleanly
            val run1 = slices.subList(0, 4)
            assertEquals(1, run1.map { it.xPx }.toSet().size)
            val run1RightEdges = run1.map { slice ->
                slice.listPrefixX + measurer.measureIntrinsicWidthPx(RichText.plain(slice.listPrefix!!), style)
            }
            assertEquals("Expected right-aligned marker dots in run 8.-11.", 1, run1RightEdges.toSet().size)

            // Items 99.-100. share a single run wide enough for triple digits
            val run2 = slices.subList(4, 6)
            assertEquals(1, run2.map { it.xPx }.toSet().size)
            val run2RightEdges = run2.map { slice ->
                slice.listPrefixX + measurer.measureIntrinsicWidthPx(RichText.plain(slice.listPrefix!!), style)
            }
            assertEquals("Expected right-aligned marker dots in run 99.-100.", 1, run2RightEdges.toSet().size)

            // Single-digit list stays separate if not part of same run? Here both are adjacent ordered items,
            // so verify all 6 stay on a single consistent hanging indent when contiguous.
            assertEquals(run1[0].xPx, run2[0].xPx)
        }
    }

    @Test
    fun orderedList_isolatesNestedAndAdjacentListsAlignsContinuationsQuotesAndClampsNarrowWidth() {
        val measurer = DeterministicTestMeasurer()
        val listEngine = PageLayoutEngine(measurer)
        val fmt = ReaderFormatting(fontSizeSp = 24)
        val density = 1.5f
        val bodyTextSizePx = 24f * density
        val bodyStyle = BlockTextStyle(
            fontFamily = fmt.fontFamily,
            textSizePx = bodyTextSizePx,
            lineHeightMultiplier = fmt.lineHeightMultiplier,
            fontId = fmt.fontId,
            fontWeight = fmt.fontWeight,
        )

        val blocks = listOf(
            // Adjacent bullet list followed immediately by wide ordered list (must not leak width into bullets)
            DocBlock.ListItem(prefix = "•", text = RichText.plain("Standalone bullet"), depth = 0),
            // Ordered list containing continuation paragraph + nested bullet + nested double-digit ordered list
            DocBlock.ListItem(prefix = "9.", text = RichText.plain("Outer nine"), depth = 0),
            DocBlock.ListItem(prefix = "", text = RichText.plain("Outer nine continuation"), depth = 0),
            DocBlock.ListItem(prefix = "•", text = RichText.plain("Nested bullet"), depth = 1),
            DocBlock.ListItem(prefix = "1.", text = RichText.plain("Nested ordered one"), depth = 1),
            DocBlock.ListItem(prefix = "10.", text = RichText.plain("Nested ordered ten"), depth = 1),
            DocBlock.ListItem(prefix = "100.", text = RichText.plain("Outer hundred"), depth = 0),
            // Separate blockquoted ordered list
            DocBlock.ListItem(prefix = "9.", text = RichText.plain("Quoted nine"), depth = 0, quoteGroupId = 7),
            DocBlock.ListItem(prefix = "10.", text = RichText.plain("Quoted ten"), depth = 0, quoteGroupId = 7),
        )
        val doc = ParsedDocument.create("nested_ol_isolation", "Nested OL", null, blocks)
        val res = listEngine.paginate(
            doc = doc,
            viewportWidthPx = 640,
            viewportHeightPx = 2400,
            formatting = fmt,
            density = density,
            scaledDensity = density,
            finalPageFooterReservePx = 0,
        )
        val slices = res.pages.single().items.filterIsInstance<PageSlice.TextSlice>()
        assertEquals(9, slices.size)

        val bulletSlice = slices[0]
        val outerNine = slices[1]
        val outerNineCont = slices[2]
        val nestedBullet = slices[3]
        val nestedOne = slices[4]
        val nestedTen = slices[5]
        val outerHundred = slices[6]
        val quotedNine = slices[7]
        val quotedTen = slices[8]

        // Bullet keeps base 22dp gutter, unaffected by adjacent 100. ordered list
        val baseGutterPx = (22f * density).roundToInt()
        assertEquals(bulletSlice.listPrefixX + baseGutterPx, bulletSlice.xPx)
        // Outer 9., its continuation paragraph, and outer 100. share the same hanging indent across nested sublists
        assertEquals(outerNine.xPx, outerNineCont.xPx)
        assertEquals(outerNine.xPx, outerHundred.xPx)
        assertTrue(outerHundred.xPx > bulletSlice.xPx)
        // Nested bullet keeps base gutter, independent from sibling nested ordered 1.-10.
        assertEquals(nestedBullet.listPrefixX + baseGutterPx, nestedBullet.xPx)
        assertEquals(nestedOne.xPx, nestedTen.xPx)
        assertTrue(nestedTen.xPx - nestedTen.listPrefixX < outerHundred.xPx - outerHundred.listPrefixX)
        // Blockquoted ordered list clears marker width cleanly, aligns siblings, and right-aligns dots
        val quotedStyle = bodyStyle.copy(textSizePx = bodyTextSizePx * 0.96f, italic = true)
        val quotedNineW = measurer.measureIntrinsicWidthPx(RichText.plain("9."), quotedStyle)
        val quotedTenW = measurer.measureIntrinsicWidthPx(RichText.plain("10."), quotedStyle)
        assertEquals(quotedNine.xPx, quotedTen.xPx)
        assertEquals(quotedNine.listPrefixX + quotedNineW, quotedTen.listPrefixX + quotedTenW)
        assertTrue(quotedTen.xPx - (quotedTen.listPrefixX + quotedTenW) > 0)

        // List-type transitions do not poison cached continuation metrics even when queried out of order
        val transitionBlocks = listOf(
            DocBlock.ListItem(prefix = "10.", text = RichText.plain("Ordered ten")),
            DocBlock.ListItem(prefix = "", text = RichText.plain("Ordered continuation")),
            DocBlock.ListItem(prefix = "•", text = RichText.plain("Following bullet")),
            DocBlock.ListItem(prefix = "", text = RichText.plain("Bullet continuation")),
            DocBlock.ListItem(prefix = "100.", text = RichText.plain("Following hundred")),
        )
        val cache = HashMap<Int, ListItemRunMetrics>()
        val bulletMetrics = PageLayoutTextSpecBuilder.resolveListItemRunMetrics(
            transitionBlocks, 2, measurer, fmt, bodyTextSizePx, density, cache,
        )
        val orderedContMetrics = PageLayoutTextSpecBuilder.resolveListItemRunMetrics(
            transitionBlocks, 1, measurer, fmt, bodyTextSizePx, density, cache,
        )
        val hundredMetrics = PageLayoutTextSpecBuilder.resolveListItemRunMetrics(
            transitionBlocks, 4, measurer, fmt, bodyTextSizePx, density, cache,
        )
        val bulletContMetrics = PageLayoutTextSpecBuilder.resolveListItemRunMetrics(
            transitionBlocks, 3, measurer, fmt, bodyTextSizePx, density, cache,
        )
        assertFalse(bulletMetrics.isOrdered)
        assertTrue(orderedContMetrics.isOrdered)
        assertTrue(hundredMetrics.isOrdered)
        assertFalse(bulletContMetrics.isOrdered)

        // Marker measurement forwards blockquoted & formatting style attributes verbatim
        val capturedMarkerStyles = ArrayList<Pair<String, BlockTextStyle>>()
        val styleCapturingMeasurer = ScriptedParagraphMeasurer(
            measureBlock = { measurer.measure(it) },
            intrinsicWidthBlock = { text, style ->
                capturedMarkerStyles.add(text.plainText to style)
                measurer.measureIntrinsicWidthPx(text, style)
            },
        )
        val styledFmt = ReaderFormatting(
            fontSizeSp = 20,
            fontId = "bitter",
            fontWeight = EInkFontWeight.MEDIUM,
            fontWidthPercent = 110,
            customFontGeneration = 42L,
            publisherStyles = PublisherStyleOptions.ALL_ON,
        )
        PageLayoutTextSpecBuilder.resolveListItemRunMetrics(
            blocks = listOf(
                DocBlock.ListItem(
                    prefix = "10.",
                    text = RichText.plain("Styled quoted"),
                    quoteGroupId = 3,
                    publisherStyle = PublisherBlockStyle(
                        fontWeight = CssFontWeight.BOLD,
                        fontStyle = CssFontStyle.NORMAL,
                        fontSizeScale = 1.2f,
                    ),
                ),
            ),
            blockIndex = 0,
            measurer = styleCapturingMeasurer,
            formatting = styledFmt,
            bodyTextSizePx = 30f,
            density = 1.5f,
        )
        val capturedStyle = capturedMarkerStyles.single().second
        assertEquals("bitter", capturedStyle.fontId)
        assertEquals(EInkFontWeight.MEDIUM, capturedStyle.fontWeight)
        assertEquals(110, capturedStyle.fontWidthPercent)
        assertEquals(42L, capturedStyle.customFontGeneration)
        assertTrue(capturedStyle.bold)
        assertFalse(capturedStyle.italic)
        assertEquals(30f * 1.2f * 0.96f, capturedStyle.textSizePx, 0.01f)

        // Narrow viewport clamping with 9. + 100. forces effectiveGutterPx < maxMarkerWidthPx + markerGapPx
        val narrowDoc = ParsedDocument.create(
            docId = "narrow_triple_ol",
            title = "Narrow Triple OL",
            author = null,
            blocks = listOf(
                DocBlock.ListItem(prefix = "9.", text = RichText.plain("Narrow nine"), depth = 4),
                DocBlock.ListItem(prefix = "100.", text = RichText.plain("Narrow hundred"), depth = 4),
            ),
        )
        val narrowFmt = ReaderFormatting(fontSizeSp = 36)
        val narrowDensity = 1.5f
        val narrowRes = listEngine.paginate(
            doc = narrowDoc,
            viewportWidthPx = 200,
            viewportHeightPx = 800,
            formatting = narrowFmt,
            density = narrowDensity,
            scaledDensity = narrowDensity,
            finalPageFooterReservePx = 0,
        )
        val narrowSlices = narrowRes.pages.single().items.filterIsInstance<PageSlice.TextSlice>()
        assertEquals(2, narrowSlices.size)
        val narrowStyle = bodyStyle.copy(textSizePx = 36f * narrowDensity)
        val narrowHundredW = measurer.measureIntrinsicWidthPx(RichText.plain("100."), narrowStyle)
        val narrowMinGap = (36f * narrowDensity * 0.35f).roundToInt()
        val contentLeft = narrowRes.layoutMetrics.outerHorizontalMarginPx
        val contentWidth = narrowRes.layoutMetrics.paneWidthPx - 2 * contentLeft
        assertTrue(
            "Expected gutter to be clamped below unclamped marker+gap",
            narrowSlices[1].xPx - narrowSlices[1].listPrefixX < narrowHundredW + narrowMinGap,
        )
        for (s in narrowSlices) {
            assertTrue("Expected textWidthPx >= 48, got ${s.widthPx}", s.widthPx >= 48)
            assertTrue("Expected listPrefixX >= contentLeft", s.listPrefixX >= contentLeft)
            assertTrue(
                "Expected narrow slice to stay inside content bounds",
                s.xPx + s.widthPx <= contentLeft + contentWidth,
            )
        }
        assertTrue("Shorter sibling 9. must stay left of text column", narrowSlices[0].listPrefixX <= narrowSlices[0].xPx)
    }

    @Test
    fun blockquoteInsideList_matchesEnclosingListColumnKeepsRunIntactAndClampsNarrowWidth() {
        val measurer = DeterministicTestMeasurer()
        val listEngine = PageLayoutEngine(measurer)
        val density = 1.5f
        val fmt = ReaderFormatting(fontSizeSp = 24)

        val html = """
            <ol start="9">
              <li>Nine before quote.</li>
              <li>
                <p>Eleven with quote:</p>
                <blockquote>
                  <p>First quoted paragraph.</p>
                  <p>Second quoted paragraph.</p>
                </blockquote>
              </li>
              <li>Twelve after quote.</li>
            </ol>
            <blockquote><p>Top-level quote separating lists.</p></blockquote>
            <ol>
              <li>Second list one.</li>
            </ol>
        """.trimIndent()
        val parsed = HtmlBlockParser.parseBlocks(html)
        val quotes = parsed.blocks.filterIsInstance<DocBlock.Blockquote>()
        assertEquals(3, quotes.size)
        assertEquals(0, quotes[0].listDepth)
        assertEquals(0, quotes[1].listDepth)
        assertEquals(-1, quotes[2].listDepth)

        val doc = ParsedDocument.create("list_bq", "List BQ", null, parsed.blocks)
        val res = listEngine.paginate(
            doc = doc,
            viewportWidthPx = 720,
            viewportHeightPx = 2400,
            formatting = fmt,
            density = density,
            scaledDensity = density,
            finalPageFooterReservePx = 0,
        )
        val slices = res.pages.single().items.filterIsInstance<PageSlice.TextSlice>()
        assertEquals(7, slices.size)

        val nine = slices[0]
        val eleven = slices[1]
        val q1 = slices[2]
        val q2 = slices[3]
        val twelve = slices[4]
        val topQuote = slices[5]
        val secondListOne = slices[6]

        val contentLeft = res.layoutMetrics.outerHorizontalMarginPx
        val barOffset = (4f * density).roundToInt()
        val quoteIndent = (16f * density).roundToInt()

        // 9., 11., and 12. stay in one ordered run even with the nested blockquote between 11. and 12.
        assertEquals(nine.xPx, eleven.xPx)
        assertEquals(nine.xPx, twelve.xPx)

        // Nested blockquote aligns its bar and text relative to item 11.'s text column
        assertEquals(eleven.xPx + barOffset, q1.quoteBarX)
        assertEquals(eleven.xPx + quoteIndent, q1.xPx)
        assertEquals(q1.quoteBarX, q2.quoteBarX)
        assertEquals(q1.xPx, q2.xPx)

        // Top-level blockquote stays at the outer content margin and splits the two lists
        assertEquals(contentLeft + barOffset, topQuote.quoteBarX)
        assertEquals(contentLeft + quoteIndent, topQuote.xPx)
        assertTrue("Second single-digit list should stay narrower than 9.-12. run", secondListOne.xPx < eleven.xPx)

        // Multi-paragraph nested blockquote merges into a single continuous quote bar run
        val runs = computePageQuoteBarRuns(res.pages.single().items)
        assertEquals(2, runs.size)
        assertEquals(q1.quoteBarX, runs[0].xPx)
        assertEquals(q1.yPx, runs[0].topPx)
        assertEquals(q2.yPx + q2.heightPx, runs[0].bottomPx)
        assertEquals(topQuote.quoteBarX, runs[1].xPx)

        // Mixed quote group (li > blockquote > ul > li) keeps a single unbroken quote bar
        val mixedHtml = """
            <ul>
              <li>Lead
                <blockquote>
                  <p>Inner start</p>
                  <ul><li>Quoted bullet</li></ul>
                  <p>Inner end</p>
                </blockquote>
              </li>
            </ul>
        """.trimIndent()
        val mixedRes = listEngine.paginate(
            doc = ParsedDocument.create("mixed_bq_list", "Mixed BQ List", null, HtmlBlockParser.parseBlocks(mixedHtml).blocks),
            viewportWidthPx = 720,
            viewportHeightPx = 1600,
            formatting = fmt,
            density = density,
            scaledDensity = density,
            finalPageFooterReservePx = 0,
        )
        val mixedRuns = computePageQuoteBarRuns(mixedRes.pages.single().items)
        assertEquals("Expected one unbroken quote bar for mixed nested quote group", 1, mixedRuns.size)
        assertEquals(
            mixedRes.layoutMetrics.outerHorizontalMarginPx + barOffset,
            mixedRuns[0].xPx,
        )

        // HTML-parsed nested list (ol > li > ol > li > blockquote), quoted outer list, and <hr>-interrupted quote
        val nestedHtml = """
            <ol>
              <li>Outer
                <ol>
                  <li>Inner
                    <blockquote>
                      <p>Inner P1</p>
                      <hr />
                      <p>Inner P2</p>
                    </blockquote>
                  </li>
                </ol>
              </li>
            </ol>
            <blockquote>
              <ul>
                <li>Quoted list item
                  <blockquote><p>Nested inside quoted list</p></blockquote>
                </li>
              </ul>
            </blockquote>
        """.trimIndent()
        val nestedParsed = HtmlBlockParser.parseBlocks(nestedHtml).blocks
        val nestedQuotes = nestedParsed.filterIsInstance<DocBlock.Blockquote>()
        assertEquals(1, nestedQuotes[0].listDepth)
        assertEquals(1, nestedQuotes[1].listDepth)
        val nestedRes = listEngine.paginate(
            doc = ParsedDocument.create("html_nested_bq", "HTML Nested BQ", null, nestedParsed),
            viewportWidthPx = 720,
            viewportHeightPx = 2400,
            formatting = fmt,
            density = density,
            scaledDensity = density,
            finalPageFooterReservePx = 0,
        )
        val nestedSlices = nestedRes.pages.single().items.filterIsInstance<PageSlice.TextSlice>()
        val innerItemSlice = nestedSlices.first { it.plainTextSlice.contains("Inner") }
        val innerP1 = nestedSlices.first { it.plainTextSlice.contains("Inner P1") }
        val innerP2 = nestedSlices.first { it.plainTextSlice.contains("Inner P2") }
        assertEquals(innerItemSlice.xPx + barOffset, innerP1.quoteBarX)
        assertEquals(innerP1.quoteBarX, innerP2.quoteBarX)
        assertEquals(innerP1.xPx, innerP2.xPx)
        val quotedOuterSlice = nestedSlices.first { it.plainTextSlice.contains("Quoted list item") }
        val nestedInQuotedSlice = nestedSlices.first { it.plainTextSlice.contains("Nested inside quoted list") }
        assertEquals(
            nestedRes.layoutMetrics.outerHorizontalMarginPx + barOffset,
            quotedOuterSlice.quoteBarX,
        )
        assertEquals(quotedOuterSlice.quoteBarX, nestedInQuotedSlice.quoteBarX)

        // Deeper ListItem before blockquote still resolves outer enclosing item; orphan listDepth=0 stays at margin
        val deeperAndOrphanBlocks = listOf(
            DocBlock.ListItem(prefix = "1.", text = RichText.plain("Outer"), depth = 0),
            DocBlock.ListItem(prefix = "•", text = RichText.plain("Deeper bullet"), depth = 1),
            DocBlock.Blockquote(text = RichText.plain("After deeper bullet"), quoteGroupId = 1, listDepth = 0),
        )
        val deeperRes = listEngine.paginate(
            doc = ParsedDocument.create("deeper_bq", "Deeper BQ", null, deeperAndOrphanBlocks),
            viewportWidthPx = 720,
            viewportHeightPx = 1200,
            formatting = fmt,
            density = density,
            scaledDensity = density,
            finalPageFooterReservePx = 0,
        )
        val deeperSlices = deeperRes.pages.single().items.filterIsInstance<PageSlice.TextSlice>()
        assertEquals(deeperSlices[0].xPx + barOffset, deeperSlices[2].quoteBarX)

        val orphanRes = listEngine.paginate(
            doc = ParsedDocument.create(
                "orphan_bq",
                "Orphan BQ",
                null,
                listOf(DocBlock.Blockquote(text = RichText.plain("Orphan"), quoteGroupId = 1, listDepth = 0)),
            ),
            viewportWidthPx = 720,
            viewportHeightPx = 800,
            formatting = fmt,
            density = density,
            scaledDensity = density,
            finalPageFooterReservePx = 0,
        )
        val orphanSlice = orphanRes.pages.single().items.filterIsInstance<PageSlice.TextSlice>().single()
        assertEquals(orphanRes.layoutMetrics.outerHorizontalMarginPx + barOffset, orphanSlice.quoteBarX)

        // Nested depth-1 blockquote indents further than depth-0 blockquote
        val nestedDepthBlocks = listOf(
            DocBlock.ListItem(prefix = "1.", text = RichText.plain("Outer"), depth = 0),
            DocBlock.Blockquote(text = RichText.plain("Depth 0 quote"), quoteGroupId = 1, listDepth = 0),
            DocBlock.ListItem(prefix = "1.", text = RichText.plain("Inner"), depth = 1),
            DocBlock.Blockquote(text = RichText.plain("Depth 1 quote"), quoteGroupId = 2, listDepth = 1),
        )
        val nestedDepthRes = listEngine.paginate(
            doc = ParsedDocument.create("nested_depth_bq", "Nested Depth BQ", null, nestedDepthBlocks),
            viewportWidthPx = 720,
            viewportHeightPx = 1600,
            formatting = fmt,
            density = density,
            scaledDensity = density,
            finalPageFooterReservePx = 0,
        )
        val ndSlices = nestedDepthRes.pages.single().items.filterIsInstance<PageSlice.TextSlice>()
        assertEquals(ndSlices[0].xPx + barOffset, ndSlices[1].quoteBarX)
        assertEquals(ndSlices[2].xPx + barOffset, ndSlices[3].quoteBarX)
        assertTrue(ndSlices[3].quoteBarX > ndSlices[1].quoteBarX)

        // Content stamp distinguishes top-level vs list-nested blockquote
        val stampTop = PageLayoutEngine.computeContentStamp(
            ParsedDocument.create("s", "S", null, listOf(DocBlock.Blockquote(RichText.plain("X"), listDepth = -1))),
        )
        val stampNested = PageLayoutEngine.computeContentStamp(
            ParsedDocument.create("s", "S", null, listOf(DocBlock.Blockquote(RichText.plain("X"), listDepth = 0))),
        )
        assertFalse(stampTop == stampNested)

        // Narrow viewport clamping (including CSS margin-left) keeps quoted text inside content bounds
        val narrowRes = listEngine.paginate(
            doc = ParsedDocument.create(
                "narrow_list_bq",
                "Narrow List BQ",
                null,
                listOf(
                    DocBlock.ListItem(prefix = "100.", text = RichText.plain("Narrow item"), depth = 4),
                    DocBlock.Blockquote(
                        text = RichText.plain("Narrow quoted text"),
                        quoteGroupId = 3,
                        publisherStyle = PublisherBlockStyle(marginLeftEm = 2.0f),
                        listDepth = 4,
                    ),
                ),
            ),
            viewportWidthPx = 200,
            viewportHeightPx = 800,
            formatting = ReaderFormatting(fontSizeSp = 36, publisherStyles = PublisherStyleOptions.ALL_ON),
            density = density,
            scaledDensity = density,
            finalPageFooterReservePx = 0,
        )
        val narrowQuote = narrowRes.pages.single().items.filterIsInstance<PageSlice.TextSlice>()[1]
        val narrowContentLeft = narrowRes.layoutMetrics.outerHorizontalMarginPx
        val narrowContentWidth = narrowRes.layoutMetrics.paneWidthPx - 2 * narrowContentLeft
        assertTrue("Expected narrow quote width >= 48, got ${narrowQuote.widthPx}", narrowQuote.widthPx >= 48)
        assertTrue(
            "Expected narrow quote inside content bounds (${narrowQuote.xPx} + ${narrowQuote.widthPx} <= ${narrowContentLeft + narrowContentWidth})",
            narrowQuote.xPx + narrowQuote.widthPx <= narrowContentLeft + narrowContentWidth,
        )
    }

    private fun allocateTestTypeface(): Typeface {
        val unsafeClass = Class.forName("sun.misc.Unsafe")
        val unsafeField = unsafeClass.getDeclaredField("theUnsafe").apply { isAccessible = true }
        val unsafe = unsafeField.get(null)
        val allocateInstance = unsafeClass.getMethod("allocateInstance", Class::class.java)
        return allocateInstance.invoke(unsafe, Typeface::class.java) as Typeface
    }
}
