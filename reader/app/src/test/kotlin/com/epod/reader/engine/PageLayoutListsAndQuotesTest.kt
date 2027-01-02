package com.epod.reader.engine

import com.epod.eink.ui.font.EInkFontWeight
import com.epod.reader.testutil.DeterministicTestMeasurer
import com.epod.reader.testutil.FixedNewlineParagraphMeasurer
import com.epod.reader.testutil.RecordingParagraphMeasurer
import com.epod.reader.testutil.ScriptedParagraphMeasurer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.roundToInt
import com.epod.reader.engine.html.HtmlBlockParser
import com.epod.reader.engine.layout.ListItemRunMetrics
import com.epod.reader.engine.layout.PARAGRAPH_GAP_EM
import com.epod.reader.engine.layout.PageLayoutEngine
import com.epod.reader.engine.layout.PageLayoutTextSpecBuilder
import com.epod.reader.engine.layout.computePageQuoteBarRuns
import com.epod.reader.engine.model.BlockTextStyle
import com.epod.reader.engine.model.CssFontStyle
import com.epod.reader.engine.model.CssFontWeight
import com.epod.reader.engine.model.DocBlock
import com.epod.reader.engine.model.PageSlice
import com.epod.reader.engine.model.ParsedDocument
import com.epod.reader.engine.model.PublisherBlockStyle
import com.epod.reader.engine.model.PublisherStyleOptions
import com.epod.reader.engine.model.ReaderFormatting
import com.epod.reader.engine.model.RichText
import com.epod.reader.engine.model.TextSliceRole
import com.epod.reader.engine.model.computeContentStamp

class PageLayoutListsAndQuotesTest {

    private val engine = PageLayoutEngine(DeterministicTestMeasurer())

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

}
