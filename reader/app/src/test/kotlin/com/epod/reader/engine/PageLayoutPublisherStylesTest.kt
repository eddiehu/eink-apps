package com.epod.reader.engine

import android.graphics.Typeface
import android.text.style.StrikethroughSpan
import android.text.style.SubscriptSpan
import android.text.style.SuperscriptSpan
import android.text.style.UnderlineSpan
import com.epod.eink.ui.font.EInkFontWeight
import com.epod.reader.testutil.DeterministicTestMeasurer
import com.epod.reader.testutil.FixedMeasuredParagraph
import com.epod.reader.testutil.RecordingParagraphMeasurer
import com.epod.reader.testutil.ScriptedParagraphMeasurer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.roundToInt
import com.epod.reader.engine.layout.AndroidStaticLayoutMeasurer
import com.epod.reader.engine.layout.InlineWeightStyleSpan
import com.epod.reader.engine.layout.PARAGRAPH_GAP_EM
import com.epod.reader.engine.layout.PageLayoutEngine
import com.epod.reader.engine.layout.ScaledTextSizeSpan
import com.epod.reader.engine.model.BlockAlignment
import com.epod.reader.engine.model.BlockTextAlign
import com.epod.reader.engine.model.CssFontStyle
import com.epod.reader.engine.model.CssFontWeight
import com.epod.reader.engine.model.DocBlock
import com.epod.reader.engine.model.InlineStyle
import com.epod.reader.engine.model.InlineStyleSpan
import com.epod.reader.engine.model.PageSlice
import com.epod.reader.engine.model.ParsedDocument
import com.epod.reader.engine.model.PublisherBlockStyle
import com.epod.reader.engine.model.PublisherStyleOptions
import com.epod.reader.engine.model.ReaderFormatting
import com.epod.reader.engine.model.RichText
import com.epod.reader.engine.model.computeContentStamp

class PageLayoutPublisherStylesTest {

    private val engine = PageLayoutEngine(DeterministicTestMeasurer())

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

}
