package com.epod.reader.engine

import android.graphics.Typeface
import android.text.Spanned
import android.text.TextPaint
import android.text.style.UnderlineSpan
import com.epod.eink.ui.font.EInkFontWeight
import com.epod.reader.testutil.DeterministicTestMeasurer
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import com.epod.reader.engine.layout.AndroidStaticLayoutMeasurer
import com.epod.reader.engine.layout.LinkAccentSpan
import com.epod.reader.engine.layout.PageLayoutEngine
import com.epod.reader.engine.model.BlockTextStyle
import com.epod.reader.engine.model.DocBlock
import com.epod.reader.engine.model.FootnoteDefinition
import com.epod.reader.engine.model.InlineBacklinkSpan
import com.epod.reader.engine.model.InlineFootnoteSpan
import com.epod.reader.engine.model.InlineLinkSpan
import com.epod.reader.engine.model.MarginPreset
import com.epod.reader.engine.model.MeasureRequest
import com.epod.reader.engine.model.PageSlice
import com.epod.reader.engine.model.PaginatedDocument
import com.epod.reader.engine.model.ParsedDocument
import com.epod.reader.engine.model.ReaderFontFamily
import com.epod.reader.engine.model.ReaderFormatting
import com.epod.reader.engine.model.RichText
import com.epod.reader.engine.model.TextSliceRole
import com.epod.reader.engine.model.computeContentStamp

class PageLayoutLinksFootnotesAndTablesTest {

    private val engine = PageLayoutEngine(DeterministicTestMeasurer())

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

}
