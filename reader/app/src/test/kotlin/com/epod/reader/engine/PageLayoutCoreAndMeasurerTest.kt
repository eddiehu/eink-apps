package com.epod.reader.engine

import android.graphics.Typeface
import android.text.TextPaint
import com.epod.eink.ui.font.EInkFontCatalog
import com.epod.eink.ui.font.EInkFontCategory
import com.epod.eink.ui.font.EInkFontFamily
import com.epod.eink.ui.font.EInkFontSource
import com.epod.eink.ui.font.EInkFontWeight
import com.epod.reader.testutil.DeterministicTestMeasurer
import com.epod.reader.testutil.RecordingParagraphMeasurer
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.roundToInt
import com.epod.reader.engine.layout.AndroidStaticLayoutMeasurer
import com.epod.reader.engine.layout.InlineWeightStyleSpan
import com.epod.reader.engine.layout.PARAGRAPH_GAP_EM
import com.epod.reader.engine.layout.PageLayoutEngine
import com.epod.reader.engine.layout.computePageQuoteBarRuns
import com.epod.reader.engine.model.BlockTextStyle
import com.epod.reader.engine.model.DocBlock
import com.epod.reader.engine.model.InlineStyle
import com.epod.reader.engine.model.InlineStyleSpan
import com.epod.reader.engine.model.MarginPreset
import com.epod.reader.engine.model.MeasureRequest
import com.epod.reader.engine.model.PageSlice
import com.epod.reader.engine.model.ParsedDocument
import com.epod.reader.engine.model.ReaderFontFamily
import com.epod.reader.engine.model.ReaderFormatting
import com.epod.reader.engine.model.RichText
import com.epod.reader.engine.model.charLength

class PageLayoutCoreAndMeasurerTest {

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


    private fun allocateTestTypeface(): Typeface {
        val unsafeClass = Class.forName("sun.misc.Unsafe")
        val unsafeField = unsafeClass.getDeclaredField("theUnsafe").apply { isAccessible = true }
        val unsafe = unsafeField.get(null)
        val allocateInstance = unsafeClass.getMethod("allocateInstance", Class::class.java)
        return allocateInstance.invoke(unsafe, Typeface::class.java) as Typeface
    }
}
