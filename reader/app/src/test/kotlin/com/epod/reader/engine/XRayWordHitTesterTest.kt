package com.epod.reader.engine

import android.app.Application
import android.text.StaticLayout
import com.epod.reader.ui.screens.resolveDualPaneTapTarget
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import com.epod.reader.engine.layout.AndroidStaticLayoutMeasurer
import com.epod.reader.engine.model.BlockTextStyle
import com.epod.reader.engine.model.DocBlock
import com.epod.reader.engine.model.InlineFootnoteSpan
import com.epod.reader.engine.model.InlineStyle
import com.epod.reader.engine.model.InlineStyleSpan
import com.epod.reader.engine.model.MeasureRequest
import com.epod.reader.engine.model.PageLayoutMetrics
import com.epod.reader.engine.model.PageSlice
import com.epod.reader.engine.model.ParsedDocument
import com.epod.reader.engine.model.ReaderFontFamily
import com.epod.reader.engine.model.RenderedPage
import com.epod.reader.engine.model.RichText
import com.epod.reader.engine.xray.XRayWordHitTester

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class XRayWordHitTesterTest {

    private val measurer = AndroidStaticLayoutMeasurer(context = null)

    private fun measureSlice(
        blockIndex: Int,
        rich: RichText,
        xPx: Int = 20,
        yPx: Int = 40,
        maxWidthPx: Int = 420,
        applyPublisherTextTransform: Boolean = false,
    ): PageSlice.TextSlice {
        val style = BlockTextStyle(
            fontFamily = ReaderFontFamily.SERIF,
            textSizePx = 24f,
            lineHeightMultiplier = 1.3f,
            applyPublisherTextTransform = applyPublisherTextTransform,
        )
        val measured = measurer.measure(MeasureRequest(rich, style, maxWidthPx))
        return PageSlice.TextSlice(
            blockIndex = blockIndex,
            xPx = xPx,
            yPx = yPx,
            widthPx = maxWidthPx,
            heightPx = measured.totalHeightPx,
            measuredParagraph = measured,
            firstLine = 0,
            lastLine = (measured.lineCount - 1).coerceAtLeast(0),
            plainTextSlice = rich.plainText,
            footnotes = rich.footnotes,
        )
    }

    private fun tapPointForChar(slice: PageSlice.TextSlice, charIdx: Int): Pair<Float, Float> {
        val layout = slice.measuredParagraph.renderHandle as StaticLayout
        val line = layout.getLineForOffset(charIdx)
        val xStart = layout.getPrimaryHorizontal(charIdx)
        val xNext = if (charIdx + 1 < layout.getLineEnd(line)) {
            layout.getPrimaryHorizontal(charIdx + 1)
        } else {
            layout.getLineRight(line)
        }
        val tapX = slice.xPx + (xStart + xNext) * 0.5f
        val sliceTop = slice.measuredParagraph.getLineTop(slice.firstLine)
        val tapY = slice.yPx + ((layout.getLineTop(line) + layout.getLineBottom(line)) * 0.5f - sliceTop)
        return tapX to tapY
    }

    @Test
    fun findPageWordAt_readsOriginalCasingThroughCssUppercaseAndExpandsCapitalizedPhrase() {
        val plain = "When Dalinar Kholin walked into Urithiru, he smiled."
        val rich = RichText(
            plainText = plain,
            spans = listOf(
                InlineStyleSpan(0, plain.length, InlineStyle.UPPERCASE, fromCss = true),
            ),
        )
        val doc = ParsedDocument.create(
            docId = "doc_case",
            title = "Oathbringer",
            author = "Brandon Sanderson",
            blocks = listOf(DocBlock.Paragraph(rich)),
        )
        val slice = measureSlice(blockIndex = 0, rich = rich, applyPublisherTextTransform = true)
        val layout = slice.measuredParagraph.renderHandle as StaticLayout
        assertTrue(
            "Expected StaticLayout display text to be CSS-uppercased",
            layout.text.toString().contains("DALINAR KHOLIN"),
        )

        val page = RenderedPage(
            pageIndex = 0,
            items = listOf(slice),
            startCharOffset = 0,
            endCharOffset = doc.totalChars,
            activeChapterTitle = "Ch 1",
            isFinalPage = true,
            contentBottomPx = slice.yPx + slice.heightPx,
        )

        // Tap on "Dalinar" — must preserve original casing from RichText.plainText,
        // expand right to "Dalinar Kholin", and NOT expand left into sentence-initial "When"!
        val dalinarIdx = plain.indexOf("Dalinar") + 2
        val (tapX, tapY) = tapPointForChar(slice, dalinarIdx)
        val hit = XRayWordHitTester.findPageWordAt(page, doc, tapX, tapY)
        assertNotNull("Expected word hit for Dalinar at ($tapX, $tapY)", hit)
        assertEquals("Dalinar", hit!!.tappedWord)
        assertEquals("Dalinar Kholin", hit.expandedPhrase)
        assertEquals(plain.indexOf("Dalinar"), hit.globalCharOffset)

        // Tap on lowercase "walked" — stays single word without expanding
        val walkedIdx = plain.indexOf("walked") + 2
        val (wX, wY) = tapPointForChar(slice, walkedIdx)
        val walkedHit = XRayWordHitTester.findPageWordAt(page, doc, wX, wY)
        assertNotNull(walkedHit)
        assertEquals("walked", walkedHit!!.tappedWord)
        assertEquals("walked", walkedHit.expandedPhrase)
    }

    @Test
    fun findPageWordAt_rejectsMarginsTrailingWhitespaceAndFootnotePillSpans() {
        val plain = "Short line[1] end."
        val fnStart = plain.indexOf("[1]")
        val fnEnd = fnStart + 3
        val rich = RichText(
            plainText = plain,
            footnotes = listOf(InlineFootnoteSpan(fnStart, fnEnd, footnoteId = "fn1", label = "1")),
        )
        val doc = ParsedDocument.create("doc_fn", "Notes", null, listOf(DocBlock.Paragraph(rich)))
        val slice = measureSlice(blockIndex = 0, rich = rich, xPx = 40, yPx = 50, maxWidthPx = 400)
        val layout = slice.measuredParagraph.renderHandle as StaticLayout
        val page = RenderedPage(
            pageIndex = 0,
            items = listOf(slice),
            startCharOffset = 0,
            endCharOffset = doc.totalChars,
            activeChapterTitle = null,
            isFinalPage = true,
            contentBottomPx = slice.yPx + slice.heightPx,
        )

        val midLineY = slice.yPx + (layout.getLineTop(0) + layout.getLineBottom(0)) * 0.5f

        // 1. Left margin outside slice returns null
        assertNull(XRayWordHitTester.findPageWordAt(page, doc, pageTapX = 10f, pageTapY = midLineY))

        // 2. Trailing empty space to the right of lineRight (inside slice widthPx) returns null
        val pastLineRightX = slice.xPx + layout.getLineRight(0) + 25f
        assertTrue(pastLineRightX < slice.xPx + slice.widthPx)
        assertNull(XRayWordHitTester.findPageWordAt(page, doc, pageTapX = pastLineRightX, pageTapY = midLineY))

        // 3. Tap directly on FootnotePillSpan returns null
        val (fnTapX, fnTapY) = tapPointForChar(slice, fnStart + 1)
        assertNull(XRayWordHitTester.findPageWordAt(page, doc, pageTapX = fnTapX, pageTapY = fnTapY))

        // 4. Tap on real word "Short" succeeds
        val (wordX, wordY) = tapPointForChar(slice, 2)
        val wordHit = XRayWordHitTester.findPageWordAt(page, doc, pageTapX = wordX, pageTapY = wordY)
        assertNotNull(wordHit)
        assertEquals("Short", wordHit!!.tappedWord)
    }

    @Test
    fun findPageWordAt_supportsDualPaneRightPaneHitViaResolveDualPaneTapTarget() {
        val leftText = RichText.plain("Left page prose about Kaladin.")
        val rightText = RichText.plain("Right page mentions Jasnah Kholin clearly.")
        val doc = ParsedDocument.create(
            docId = "doc_dual",
            title = "Dual Pane Book",
            author = "Author",
            blocks = listOf(DocBlock.Paragraph(leftText), DocBlock.Paragraph(rightText)),
        )
        val leftSlice = measureSlice(blockIndex = 0, rich = leftText, xPx = 20, yPx = 30, maxWidthPx = 300)
        val rightSlice = measureSlice(blockIndex = 1, rich = rightText, xPx = 20, yPx = 30, maxWidthPx = 300)
        val leftPage = RenderedPage(
            pageIndex = 0,
            items = listOf(leftSlice),
            startCharOffset = 0,
            endCharOffset = doc.blockStartOffsets[1],
            activeChapterTitle = "Ch 1",
            isFinalPage = false,
            contentBottomPx = 100,
        )
        val rightPage = RenderedPage(
            pageIndex = 1,
            items = listOf(rightSlice),
            startCharOffset = doc.blockStartOffsets[1],
            endCharOffset = doc.totalChars,
            activeChapterTitle = "Ch 1",
            isFinalPage = true,
            contentBottomPx = 100,
        )

        val metrics = PageLayoutMetrics(
            dualPane = true,
            outerHorizontalMarginPx = 20,
            outerVerticalMarginPx = 30,
            centerGutterPx = 36,
            paneWidthPx = 340,
        )
        val jasnahLocalIdx = rightText.plainText.indexOf("Jasnah") + 2
        val (rightLocalX, rightLocalY) = tapPointForChar(rightSlice, jasnahLocalIdx)

        // Convert right-pane local coordinates into spread viewport coordinates
        val rightPaneOriginX = 20f + 340f + 36f
        val viewportTapX = rightPaneOriginX + rightLocalX

        val target = resolveDualPaneTapTarget(
            tapX = viewportTapX,
            metrics = metrics,
            hasRightPage = true,
        )
        assertNotNull(target)
        assertEquals(1, target!!.paneIndex)
        val targetPage = if (target.paneIndex == 0) leftPage else rightPage

        val hit = XRayWordHitTester.findPageWordAt(
            page = targetPage,
            parsedDoc = doc,
            pageTapX = target.localTapX,
            pageTapY = rightLocalY,
        )
        assertNotNull(hit)
        assertEquals("Jasnah", hit!!.tappedWord)
        assertEquals("Jasnah Kholin", hit.expandedPhrase)
        assertEquals(
            doc.globalCharOffset(1, rightText.plainText.indexOf("Jasnah")),
            hit.globalCharOffset,
        )
    }
}
