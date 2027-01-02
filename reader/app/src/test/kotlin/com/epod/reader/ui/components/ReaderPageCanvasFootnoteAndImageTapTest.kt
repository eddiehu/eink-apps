package com.epod.reader.ui.components

import android.graphics.Typeface
import android.text.style.SuperscriptSpan
import android.text.style.UnderlineSpan
import com.epod.eink.ui.font.EInkFontWeight
import com.epod.reader.engine.layout.AndroidStaticLayoutMeasurer
import com.epod.reader.engine.layout.FootnotePillSpan
import com.epod.reader.engine.model.ImageAltText
import com.epod.reader.engine.model.InlineBacklinkSpan
import com.epod.reader.engine.model.InlineFootnoteSpan
import com.epod.reader.engine.model.InlineLinkSpan
import com.epod.reader.engine.model.InlineStyle
import com.epod.reader.engine.model.InlineStyleSpan
import com.epod.reader.engine.layout.LinkAccentSpan
import com.epod.reader.engine.model.PageLayoutMetrics
import com.epod.reader.engine.model.PageSlice
import com.epod.reader.engine.model.RenderedPage
import com.epod.reader.engine.model.RichText
import com.epod.reader.ui.screens.PaginatedLongPressHit
import com.epod.reader.ui.screens.ReaderTapAction
import com.epod.reader.ui.screens.ReaderTapDecision
import com.epod.reader.ui.screens.resolvePaginatedReaderLongPressHit
import com.epod.reader.ui.screens.resolvePaginatedReaderTapDecision
import com.epod.reader.ui.screens.shouldPaginatedTapAwaitDoubleTapFetch
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ReaderPageCanvasFootnoteAndImageTapTest {

    @Test
    fun findPageTapHit_usesGenerousFootnoteAndBacklinkSlopSupportsOfflineTapsAndCloserLinkTieBreak() {
        val lineText = "Read docs right here.1 Note ↩"
        val linkStart = lineText.indexOf("docs")
        val linkEnd = linkStart + 4
        val fnStart = lineText.indexOf("1")
        val blStart = lineText.indexOf("↩")
        val (_, mp) = fakeSingleLineLayout(lineText, charWidthPx = 10f)

        val slice = PageSlice.TextSlice(
            blockIndex = 0,
            xPx = 100,
            yPx = 100,
            widthPx = lineText.length * 10,
            heightPx = 24,
            measuredParagraph = mp,
            firstLine = 0,
            lastLine = 0,
            plainTextSlice = lineText,
            links = listOf(InlineLinkSpan(linkStart, linkEnd, "https://example.com/docs")),
            footnotes = listOf(InlineFootnoteSpan(fnStart, fnStart + 1, "fn1", "1")),
            backlinks = listOf(InlineBacklinkSpan(blStart, blStart + 1, targetBlockIndex = 2, targetCharOffset = 40)),
        )
        val page = RenderedPage(
            pageIndex = 0,
            items = listOf(slice),
            startCharOffset = 0,
            endCharOffset = lineText.length,
            contentBottomPx = 140,
            activeChapterTitle = null,
            isFinalPage = false,
        )
        val metrics = PageLayoutMetrics(
            dualPane = false,
            outerHorizontalMarginPx = 16,
            outerVerticalMarginPx = 16,
            centerGutterPx = 0,
            paneWidthPx = 420,
        )

        // Tap within generous footnote slop (16px away horizontally on same line; footnote right = 100 + 220 = 320, link ends at 190)
        // With linkHSlop=8, fnHSlop=21, tap at x=336 is outside linkHSlop and hits footnote even when offline!
        val fnX = 100f + fnStart * 10f
        val offlineDecision = resolvePaginatedReaderTapDecision(
            tapX = fnX + 20f,
            tapY = 112f,
            viewportWidthPx = 420,
            metrics = metrics,
            leftPage = page,
            rightPage = null,
            showOverlay = false,
            canOpenExternalUrls = false,
            horizontalSlopPx = 8f,
            verticalSlopPx = 4f,
            footnoteHorizontalSlopPx = 21f,
            footnoteVerticalSlopPx = 12f,
        )
        assertEquals(ReaderTapAction.OPEN_FOOTNOTE, offlineDecision.action)
        assertEquals("fn1", offlineDecision.hitFootnoteId)

        // Backlink ↩ uses generous fnHSlop=21px and remains clickable offline
        val blX = 100f + blStart * 10f
        val backlinkDecision = resolvePaginatedReaderTapDecision(
            tapX = blX + 18f,
            tapY = 112f,
            viewportWidthPx = 420,
            metrics = metrics,
            leftPage = page,
            rightPage = null,
            showOverlay = false,
            canOpenExternalUrls = false,
            horizontalSlopPx = 8f,
            verticalSlopPx = 4f,
            footnoteHorizontalSlopPx = 21f,
            footnoteVerticalSlopPx = 12f,
        )
        assertEquals(ReaderTapAction.JUMP_BACKLINK, backlinkDecision.action)
        assertEquals(2, backlinkDecision.backlinkBlockIndex)
        assertEquals(40, backlinkDecision.backlinkCharOffset)

        // Strictly closer link wins over footnote
        val closeLinkHit = findPageTapHit(
            page = page,
            tapX = 100f + linkStart * 10f + 5f,
            tapY = 112f,
            horizontalSlopPx = 8f,
            verticalSlopPx = 4f,
            footnoteHorizontalSlopPx = 21f,
            footnoteVerticalSlopPx = 12f,
        )
        assertTrue(closeLinkHit is PageTapHit.ExternalLink)
    }


    @Test
    fun resolvePaginatedReaderTapDecision_dualPaneRoutesRightPaneFootnoteAndBlocksWhileFootnoteBoxOpen() {
        val text = "Note 1"
        val (_, mp) = fakeSingleLineLayout(text, charWidthPx = 10f)
        val rightSlice = PageSlice.TextSlice(
            blockIndex = 0,
            xPx = 20,
            yPx = 40,
            widthPx = 60,
            heightPx = 24,
            measuredParagraph = mp,
            firstLine = 0,
            lastLine = 0,
            plainTextSlice = text,
            footnotes = listOf(InlineFootnoteSpan(5, 6, "fn_right", "1")),
        )
        val leftPage = RenderedPage(
            pageIndex = 0,
            items = emptyList(),
            startCharOffset = 0,
            endCharOffset = 0,
            activeChapterTitle = null,
            isFinalPage = false,
            contentBottomPx = 100,
        )
        val rightPage = RenderedPage(
            pageIndex = 1,
            items = listOf(rightSlice),
            startCharOffset = 0,
            endCharOffset = text.length,
            activeChapterTitle = null,
            isFinalPage = true,
            contentBottomPx = 100,
        )
        val metrics = PageLayoutMetrics(
            dualPane = true,
            outerHorizontalMarginPx = 20,
            outerVerticalMarginPx = 16,
            centerGutterPx = 40,
            paneWidthPx = 360,
        )
        // Right pane starts at 20 + 360 + 40 = 420; slice xPx=20, pill at index 5..6 -> local [70..80] -> viewport [490..500]
        val decision = resolvePaginatedReaderTapDecision(
            tapX = 495f,
            tapY = 52f,
            viewportWidthPx = 800,
            metrics = metrics,
            leftPage = leftPage,
            rightPage = rightPage,
            showOverlay = false,
            canOpenExternalUrls = true,
        )
        assertEquals(ReaderTapAction.OPEN_FOOTNOTE, decision.action)
        assertEquals("fn_right", decision.hitFootnoteId)

        // When footnote box is open, taps toggle/dismiss overlay rather than activating underlying span
        val blockedDecision = resolvePaginatedReaderTapDecision(
            tapX = 495f,
            tapY = 52f,
            viewportWidthPx = 800,
            metrics = metrics,
            leftPage = leftPage,
            rightPage = rightPage,
            showOverlay = false,
            canOpenExternalUrls = true,
            showFootnoteBox = true,
        )
        assertEquals(ReaderTapAction.TOGGLE_OVERLAY, blockedDecision.action)
        assertNull(blockedDecision.hitFootnoteId)
    }


    @Test
    fun androidStaticLayoutMeasurer_buildSpannableAttachesPillForShortLabelsUnderlineForLongLabelsAndStylesBacklinks() {
        val measurer = AndroidStaticLayoutMeasurer(context = null)
        val emitted = mutableListOf<Triple<Any, Int, Int>>()
        // "A 12 and Note Twelve and ↩"
        val plain = "A 12 and Note Twelve and ↩"
        val shortStart = plain.indexOf("12")
        val longStart = plain.indexOf("Note Twelve")
        val blStart = plain.indexOf("↩")
        measurer.buildSpannable(
            rich = RichText(
                plainText = plain,
                spans = listOf(
                    InlineStyleSpan(shortStart, shortStart + 2, InlineStyle.SUPERSCRIPT),
                    InlineStyleSpan(shortStart, shortStart + 2, InlineStyle.UNDERLINE),
                ),
                footnotes = listOf(
                    InlineFootnoteSpan(shortStart, shortStart + 2, "fn_short", "12"),
                    InlineFootnoteSpan(longStart, longStart + 11, "fn_long", "Note Twelve"),
                ),
                backlinks = listOf(
                    InlineBacklinkSpan(blStart, blStart + 1, targetBlockIndex = 0, targetCharOffset = 2),
                ),
            ),
            baseFontId = "literata",
            baseFontWeight = EInkFontWeight.REGULAR,
            baseStyle = Typeface.NORMAL,
            codeFontId = "hack",
            codeFontWeight = EInkFontWeight.REGULAR,
            customFontGeneration = 0L,
            onSpanAdded = { span, start, end -> emitted += Triple(span, start, end) },
        )

        // Short label gets FootnotePillSpan and skips contained SuperscriptSpan / UnderlineSpan
        assertTrue(emitted.any { it.first is FootnotePillSpan && it.second == shortStart && it.third == shortStart + 2 })
        assertFalse(emitted.any { it.first is SuperscriptSpan && it.second == shortStart && it.third == shortStart + 2 })
        assertFalse(emitted.any { it.first is UnderlineSpan && it.second == shortStart && it.third == shortStart + 2 })

        // Long label (>6 chars) falls back to UnderlineSpan + LinkAccentSpan without pill
        assertFalse(emitted.any { it.first is FootnotePillSpan && it.second == longStart })
        assertTrue(emitted.any { it.first is UnderlineSpan && it.second == longStart && it.third == longStart + 11 })
        assertTrue(emitted.any { it.first is LinkAccentSpan && it.second == longStart && it.third == longStart + 11 })

        // Backlink gets UnderlineSpan + LinkAccentSpan
        assertTrue(emitted.any { it.first is UnderlineSpan && it.second == blStart && it.third == blStart + 1 })
        assertTrue(emitted.any { it.first is LinkAccentSpan && it.second == blStart && it.third == blStart + 1 })

        // Superscript wrapping outer brackets around a short footnote pill applies superscript only outside the pill
        val bracketEmitted = mutableListOf<Triple<Any, Int, Int>>()
        val bracketPlain = "Word [2] end" // indices: '['=5, '2'=6..7, ']'=7..8
        measurer.buildSpannable(
            rich = RichText(
                plainText = bracketPlain,
                spans = listOf(InlineStyleSpan(5, 8, InlineStyle.SUPERSCRIPT)),
                footnotes = listOf(InlineFootnoteSpan(6, 7, "fn_br", "2")),
            ),
            baseFontId = "literata",
            baseFontWeight = EInkFontWeight.REGULAR,
            baseStyle = Typeface.NORMAL,
            codeFontId = "hack",
            codeFontWeight = EInkFontWeight.REGULAR,
            customFontGeneration = 0L,
            onSpanAdded = { span, start, end -> bracketEmitted += Triple(span, start, end) },
        )
        assertTrue(bracketEmitted.any { it.first is FootnotePillSpan && it.second == 6 && it.third == 7 })
        assertTrue(bracketEmitted.any { it.first is SuperscriptSpan && it.second == 5 && it.third == 6 })
        assertTrue(bracketEmitted.any { it.first is SuperscriptSpan && it.second == 7 && it.third == 8 })
        assertFalse(bracketEmitted.any { it.first is SuperscriptSpan && it.second < 7 && it.third > 6 })
    }


    @Test
    fun footnotePillSpan_resolvesDedicatedVectorGlyphsForEditorialSymbolsOnly() {
        assertEquals(FootnotePillSpan.SymbolGlyph.ASTERISK, FootnotePillSpan.resolveSymbolGlyph("*"))
        assertEquals(FootnotePillSpan.SymbolGlyph.ASTERISK, FootnotePillSpan.resolveSymbolGlyph(" * "))
        assertEquals(FootnotePillSpan.SymbolGlyph.DOUBLE_ASTERISK, FootnotePillSpan.resolveSymbolGlyph("**"))
        assertEquals(FootnotePillSpan.SymbolGlyph.TRIPLE_ASTERISK, FootnotePillSpan.resolveSymbolGlyph("***"))
        assertEquals(FootnotePillSpan.SymbolGlyph.DAGGER, FootnotePillSpan.resolveSymbolGlyph("†"))
        assertEquals(FootnotePillSpan.SymbolGlyph.DOUBLE_DAGGER, FootnotePillSpan.resolveSymbolGlyph("‡"))
        assertEquals(FootnotePillSpan.SymbolGlyph.HASH, FootnotePillSpan.resolveSymbolGlyph("#"))

        assertNull(FootnotePillSpan.resolveSymbolGlyph("1"))
        assertNull(FootnotePillSpan.resolveSymbolGlyph("12"))
        assertNull(FootnotePillSpan.resolveSymbolGlyph("a"))
        assertNull(FootnotePillSpan.resolveSymbolGlyph("iv"))
        assertNull(FootnotePillSpan.resolveSymbolGlyph("§"))
        assertNull(FootnotePillSpan.resolveSymbolGlyph("****"))
    }


    @Test
    fun findPageImageAltAt_and_resolvePaginatedReaderLongPressImageAlt_handleSingleAndDualPaneAndModals() {
        val imageWithTitleAndAlt = PageSlice.ImageSlice(
            blockIndex = 0,
            xPx = 24,
            yPx = 40,
            widthPx = 200,
            heightPx = 120,
            src = "https://img.example.com/xkcd.png",
            localPath = null,
            alt = "Comic alt",
            title = "Comic punchline",
            linkUrl = "https://example.com/comic",
            showAltBadge = true,
        )
        val imageNoAlt = PageSlice.ImageSlice(
            blockIndex = 1,
            xPx = 24,
            yPx = 200,
            widthPx = 200,
            heightPx = 80,
            src = "https://img.example.com/plain.png",
            localPath = null,
            alt = "   ",
            title = null,
            showAltBadge = false,
        )
        val rightPaneImage = PageSlice.ImageSlice(
            blockIndex = 2,
            xPx = 40,
            yPx = 80,
            widthPx = 180,
            heightPx = 100,
            src = "https://img.example.com/right.png",
            localPath = null,
            alt = "Right pane alt",
            title = "Right pane alt",
            showAltBadge = true,
        )
        val leftPage = RenderedPage(
            pageIndex = 0,
            items = listOf(imageWithTitleAndAlt, imageNoAlt),
            startCharOffset = 0,
            endCharOffset = 10,
            contentBottomPx = 300,
            activeChapterTitle = null,
            isFinalPage = false,
        )
        val rightPage = RenderedPage(
            pageIndex = 1,
            items = listOf(rightPaneImage),
            startCharOffset = 10,
            endCharOffset = 20,
            contentBottomPx = 200,
            activeChapterTitle = null,
            isFinalPage = false,
        )

        // Direct hit testing
        assertEquals(
            ImageAltText(primary = "Comic punchline", secondary = "Comic alt"),
            findPageImageAltAt(leftPage, tapX = 100f, tapY = 100f),
        )
        assertNull(findPageImageAltAt(leftPage, tapX = 100f, tapY = 230f))
        assertNull(findPageImageAltAt(leftPage, tapX = 5f, tapY = 10f))

        // Single-pane paginated long-press
        val singleMetrics = PageLayoutMetrics(
            dualPane = false,
            outerHorizontalMarginPx = 24,
            outerVerticalMarginPx = 24,
            centerGutterPx = 0,
            paneWidthPx = 432,
        )
        assertEquals(
            PaginatedLongPressHit.ImageAlt(ImageAltText(primary = "Comic punchline", secondary = "Comic alt")),
            resolvePaginatedReaderLongPressHit(
                tapX = 100f,
                tapY = 100f,
                metrics = singleMetrics,
                leftPage = leftPage,
                rightPage = null,
                parsedDoc = null,
                isBook = false,
                showOverlay = false,
            ),
        )

        // Single-tap on the same linked image still opens link, not alt text
        val singleTapDecision = resolvePaginatedReaderTapDecision(
            tapX = 100f,
            tapY = 100f,
            viewportWidthPx = 480,
            metrics = singleMetrics,
            leftPage = leftPage,
            rightPage = null,
            showOverlay = false,
            canOpenExternalUrls = true,
            allowLinkActionSheetWithoutBrowser = true,
        )
        assertEquals(ReaderTapAction.OPEN_LINK_OR_EMBED, singleTapDecision.action)
        assertEquals("https://example.com/comic", singleTapDecision.hitUrl)

        // Dual-pane paginated long-press: left [40..480], gutter (480..520), right [520..960]
        val dualMetrics = PageLayoutMetrics(
            dualPane = true,
            outerHorizontalMarginPx = 40,
            outerVerticalMarginPx = 24,
            centerGutterPx = 40,
            paneWidthPx = 440,
        )
        assertEquals(
            PaginatedLongPressHit.ImageAlt(ImageAltText(primary = "Comic punchline", secondary = "Comic alt")),
            resolvePaginatedReaderLongPressHit(
                tapX = 140f, // local X = 100
                tapY = 100f,
                metrics = dualMetrics,
                leftPage = leftPage,
                rightPage = rightPage,
                parsedDoc = null,
                isBook = false,
                showOverlay = false,
            ),
        )
        assertEquals(
            PaginatedLongPressHit.ImageAlt(ImageAltText(primary = "Right pane alt", secondary = null)),
            resolvePaginatedReaderLongPressHit(
                tapX = 600f, // local X = 80
                tapY = 120f,
                metrics = dualMetrics,
                leftPage = leftPage,
                rightPage = rightPage,
                parsedDoc = null,
                isBook = false,
                showOverlay = false,
            ),
        )
        // Center gutter returns null
        assertNull(
            resolvePaginatedReaderLongPressHit(
                tapX = 500f,
                tapY = 100f,
                metrics = dualMetrics,
                leftPage = leftPage,
                rightPage = rightPage,
                parsedDoc = null,
                isBook = false,
                showOverlay = false,
            ),
        )

        // Any open overlay/sheet/modal suppresses long-press
        assertNull(
            resolvePaginatedReaderLongPressHit(
                tapX = 100f, tapY = 100f, metrics = singleMetrics, leftPage = leftPage, rightPage = null,
                parsedDoc = null, isBook = false, showOverlay = true,
            ),
        )
        assertNull(
            resolvePaginatedReaderLongPressHit(
                tapX = 100f, tapY = 100f, metrics = singleMetrics, leftPage = leftPage, rightPage = null,
                parsedDoc = null, isBook = false, showOverlay = false, showFormattingSheet = true,
            ),
        )
        assertNull(
            resolvePaginatedReaderLongPressHit(
                tapX = 100f, tapY = 100f, metrics = singleMetrics, leftPage = leftPage, rightPage = null,
                parsedDoc = null, isBook = false, showOverlay = false, showLinkActionSheet = true,
            ),
        )
        assertNull(
            resolvePaginatedReaderLongPressHit(
                tapX = 100f, tapY = 100f, metrics = singleMetrics, leftPage = leftPage, rightPage = null,
                parsedDoc = null, isBook = false, showOverlay = false, showFootnoteBox = true,
            ),
        )
        assertNull(
            resolvePaginatedReaderLongPressHit(
                tapX = 100f, tapY = 100f, metrics = singleMetrics, leftPage = leftPage, rightPage = null,
                parsedDoc = null, isBook = false, showOverlay = false, showTableViewer = true,
            ),
        )
        assertNull(
            resolvePaginatedReaderLongPressHit(
                tapX = 100f, tapY = 100f, metrics = singleMetrics, leftPage = leftPage, rightPage = null,
                parsedDoc = null, isBook = false, showOverlay = false, showImageAltBox = true,
            ),
        )
    }


    @Test
    fun canFitAltBadgeAlongsideGifBadge_suppressesAltBadgeWhenTooNarrowToAvoidOverlap() {
        val fakePaint = object : android.graphics.Paint() {
            override fun measureText(text: String?): Float = (text?.length ?: 0) * 10f
        }
        // inset=9px*2 + hPad=7.5px*2 => GIF=45px, ALT=45px; minGap=6px => needs 18 + 45 + 45 + 6 = 114px
        assertFalse(
            canFitAltBadgeAlongsideGifBadge(
                sliceWidthPx = 70f,
                insetPx = 9f,
                hPadPx = 7.5f,
                minGapPx = 6f,
                textPaint = fakePaint,
            ),
        )
        assertFalse(
            canFitAltBadgeAlongsideGifBadge(
                sliceWidthPx = 100f,
                insetPx = 9f,
                hPadPx = 7.5f,
                minGapPx = 6f,
                textPaint = fakePaint,
            ),
        )
        assertTrue(
            canFitAltBadgeAlongsideGifBadge(
                sliceWidthPx = 140f,
                insetPx = 9f,
                hPadPx = 7.5f,
                minGapPx = 6f,
                textPaint = fakePaint,
            ),
        )
    }


    @Test
    fun findPageTapHit_andResolvePaginatedDecision_routeImageViewerWithCenterThirdAndPriorityRules() {
        val nonLinkedImage = PageSlice.ImageSlice(
            blockIndex = 4,
            xPx = 20,
            yPx = 80,
            widthPx = 440,
            heightPx = 300,
            src = "https://img.example.com/comic.png",
            localPath = "/tmp/comic.png",
            alt = "Comic strip",
            intrinsicWidthPx = 440,
            intrinsicHeightPx = 900,
        )
        val linkedImage = PageSlice.ImageSlice(
            blockIndex = 5,
            xPx = 20,
            yPx = 400,
            widthPx = 440,
            heightPx = 120,
            src = "https://img.example.com/linked.png",
            localPath = "/tmp/linked.png",
            alt = "Linked",
            linkUrl = "https://example.com/linked",
            intrinsicWidthPx = 440,
            intrinsicHeightPx = 120,
        )
        val tinyGlyphImage = PageSlice.ImageSlice(
            blockIndex = 6,
            xPx = 200,
            yPx = 540,
            widthPx = 24,
            heightPx = 24,
            src = "https://img.example.com/emoji.png",
            localPath = "/tmp/emoji.png",
            alt = null,
            intrinsicWidthPx = 24,
            intrinsicHeightPx = 24,
        )
        val page = RenderedPage(
            pageIndex = 0,
            items = listOf(nonLinkedImage, linkedImage, tinyGlyphImage),
            startCharOffset = 0,
            endCharOffset = 10,
            activeChapterTitle = null,
            isFinalPage = false,
            contentBottomPx = 580,
        )

        // Continuous mode (includeImageViewer = true): any tap on eligible non-linked image opens viewer
        assertEquals(
            PageTapHit.ImageViewer(blockIndex = 4),
            findPageTapHit(
                page = page,
                tapX = 60f,
                tapY = 150f,
                includeExternalLinks = true,
                includeImageViewer = true,
            ),
        )
        // Linked image prioritizes ExternalLink over ImageViewer
        assertEquals(
            PageTapHit.ExternalLink(url = "https://example.com/linked", isArticleTitleLink = false),
            findPageTapHit(
                page = page,
                tapX = 240f,
                tapY = 450f,
                includeExternalLinks = true,
                includeImageViewer = true,
            ),
        )
        // Tiny glyph (< 48px) is ignored
        assertNull(
            findPageTapHit(
                page = page,
                tapX = 212f,
                tapY = 552f,
                includeExternalLinks = true,
                includeImageViewer = true,
            ),
        )

        val metrics = PageLayoutMetrics(
            dualPane = false,
            outerHorizontalMarginPx = 20,
            outerVerticalMarginPx = 20,
            centerGutterPx = 0,
            paneWidthPx = 440,
        )
        // Paginated center-third tap (x=240 in 480px viewport) opens ImageViewer
        val centerDecision = resolvePaginatedReaderTapDecision(
            tapX = 240f,
            tapY = 150f,
            viewportWidthPx = 480,
            metrics = metrics,
            leftPage = page,
            rightPage = null,
            showOverlay = false,
            canOpenExternalUrls = true,
        )
        assertEquals(ReaderTapAction.OPEN_IMAGE_VIEWER, centerDecision.action)
        assertEquals(4, centerDecision.imageBlockIndex)

        // Paginated left-third tap (x=60) on the same image still turns PREV_PAGE
        val leftDecision = resolvePaginatedReaderTapDecision(
            tapX = 60f,
            tapY = 150f,
            viewportWidthPx = 480,
            metrics = metrics,
            leftPage = page,
            rightPage = null,
            showOverlay = false,
            canOpenExternalUrls = true,
        )
        assertEquals(ReaderTapAction.PREV_PAGE, leftDecision.action)

        // Paginated right-third tap (x=420) on the same image still turns NEXT_PAGE
        val rightDecision = resolvePaginatedReaderTapDecision(
            tapX = 420f,
            tapY = 150f,
            viewportWidthPx = 480,
            metrics = metrics,
            leftPage = page,
            rightPage = null,
            showOverlay = false,
            canOpenExternalUrls = true,
        )
        assertEquals(ReaderTapAction.NEXT_PAGE, rightDecision.action)

        // Center-third tap outside image still toggles overlay
        val outsideDecision = resolvePaginatedReaderTapDecision(
            tapX = 240f,
            tapY = 20f,
            viewportWidthPx = 480,
            metrics = metrics,
            leftPage = page,
            rightPage = null,
            showOverlay = false,
            canOpenExternalUrls = true,
        )
        assertEquals(ReaderTapAction.TOGGLE_OVERLAY, outsideDecision.action)

        // Open image viewer modal blocks both tap and long-press on underlying page
        val blockedTap = resolvePaginatedReaderTapDecision(
            tapX = 240f,
            tapY = 150f,
            viewportWidthPx = 480,
            metrics = metrics,
            leftPage = page,
            rightPage = null,
            showOverlay = false,
            canOpenExternalUrls = true,
            showImageViewer = true,
        )
        assertEquals(ReaderTapAction.TOGGLE_OVERLAY, blockedTap.action)
        assertNull(
            resolvePaginatedReaderLongPressHit(
                tapX = 240f,
                tapY = 150f,
                metrics = metrics,
                leftPage = page,
                rightPage = null,
                parsedDoc = null,
                isBook = false,
                showOverlay = false,
                showImageViewer = true,
            ),
        )
    }


    @Test
    fun resolvePaginatedReaderTapDecision_dualPaneCenterThirdOpensImageViewerInBothPanes() {
        val leftImg = PageSlice.ImageSlice(
            blockIndex = 10,
            xPx = 20,
            yPx = 100,
            widthPx = 400,
            heightPx = 300,
            src = "https://img.example.com/left.png",
            localPath = "/tmp/left.png",
            alt = "Left image",
            intrinsicWidthPx = 400,
            intrinsicHeightPx = 300,
        )
        val rightImg = PageSlice.ImageSlice(
            blockIndex = 11,
            xPx = 20,
            yPx = 100,
            widthPx = 400,
            heightPx = 300,
            src = "https://img.example.com/right.png",
            localPath = "/tmp/right.png",
            alt = "Right image",
            intrinsicWidthPx = 400,
            intrinsicHeightPx = 300,
        )
        val leftPage = RenderedPage(
            pageIndex = 0,
            items = listOf(leftImg),
            startCharOffset = 0,
            endCharOffset = 10,
            contentBottomPx = 420,
            activeChapterTitle = null,
            isFinalPage = false,
        )
        val rightPage = RenderedPage(
            pageIndex = 1,
            items = listOf(rightImg),
            startCharOffset = 10,
            endCharOffset = 20,
            contentBottomPx = 420,
            activeChapterTitle = null,
            isFinalPage = false,
        )
        // viewportWidth = 1000: left pane [40..480] (paneWidth = 440), gutter (480..520), right pane [520..960]
        val dualMetrics = PageLayoutMetrics(
            dualPane = true,
            outerHorizontalMarginPx = 40,
            outerVerticalMarginPx = 20,
            centerGutterPx = 40,
            paneWidthPx = 440,
        )

        // Center of left pane (tapX = 260 -> localTapX = 220, middle third of 440) opens left image viewer
        val leftCenter = resolvePaginatedReaderTapDecision(
            tapX = 260f,
            tapY = 220f,
            viewportWidthPx = 1000,
            metrics = dualMetrics,
            leftPage = leftPage,
            rightPage = rightPage,
            showOverlay = false,
            canOpenExternalUrls = true,
        )
        assertEquals(ReaderTapAction.OPEN_IMAGE_VIEWER, leftCenter.action)
        assertEquals(10, leftCenter.imageBlockIndex)

        // Left edge of left pane (tapX = 80 -> localTapX = 40, outer left third) still turns PREV_PAGE
        val leftEdge = resolvePaginatedReaderTapDecision(
            tapX = 80f,
            tapY = 220f,
            viewportWidthPx = 1000,
            metrics = dualMetrics,
            leftPage = leftPage,
            rightPage = rightPage,
            showOverlay = false,
            canOpenExternalUrls = true,
        )
        assertEquals(ReaderTapAction.PREV_PAGE, leftEdge.action)

        // Center of right pane (tapX = 740 -> localTapX = 220, middle third of 440) opens right image viewer
        val rightCenter = resolvePaginatedReaderTapDecision(
            tapX = 740f,
            tapY = 220f,
            viewportWidthPx = 1000,
            metrics = dualMetrics,
            leftPage = leftPage,
            rightPage = rightPage,
            showOverlay = false,
            canOpenExternalUrls = true,
        )
        assertEquals(ReaderTapAction.OPEN_IMAGE_VIEWER, rightCenter.action)
        assertEquals(11, rightCenter.imageBlockIndex)

        // Right edge of right pane (tapX = 920 -> localTapX = 400, outer right third) still turns NEXT_PAGE
        val rightEdge = resolvePaginatedReaderTapDecision(
            tapX = 920f,
            tapY = 220f,
            viewportWidthPx = 1000,
            metrics = dualMetrics,
            leftPage = leftPage,
            rightPage = rightPage,
            showOverlay = false,
            canOpenExternalUrls = true,
        )
        assertEquals(ReaderTapAction.NEXT_PAGE, rightEdge.action)
    }


    @Test
    fun shouldPaginatedTapAwaitDoubleTapFetch_requiresEligibleCenterNonInteractiveTapWithoutBlockingOverlay() {
        val centerToggleDecision = ReaderTapDecision(action = ReaderTapAction.TOGGLE_OVERLAY)
        assertTrue(
            shouldPaginatedTapAwaitDoubleTapFetch(
                decision = centerToggleDecision,
                canFetchFullArticle = true,
                hasBlockingOverlay = false,
            ),
        )
        assertFalse(
            shouldPaginatedTapAwaitDoubleTapFetch(
                decision = centerToggleDecision,
                canFetchFullArticle = false,
                hasBlockingOverlay = false,
            ),
        )
        assertFalse(
            shouldPaginatedTapAwaitDoubleTapFetch(
                decision = centerToggleDecision,
                canFetchFullArticle = true,
                hasBlockingOverlay = true,
            ),
        )

        listOf(
            ReaderTapAction.PREV_PAGE,
            ReaderTapAction.NEXT_PAGE,
            ReaderTapAction.OPEN_LINK_OR_EMBED,
            ReaderTapAction.OPEN_FOOTNOTE,
            ReaderTapAction.JUMP_BACKLINK,
            ReaderTapAction.OPEN_TABLE_VIEWER,
            ReaderTapAction.OPEN_IMAGE_VIEWER,
        ).forEach { action ->
            assertFalse(
                "Action $action must not await double-tap",
                shouldPaginatedTapAwaitDoubleTapFetch(
                    decision = ReaderTapDecision(action = action),
                    canFetchFullArticle = true,
                    hasBlockingOverlay = false,
                ),
            )
        }

        // End-to-end check against resolvePaginatedReaderTapDecision with interactive slices + blocking overlay
        val linkSlice = PageSlice.TextSlice(
            blockIndex = 0,
            xPx = 20,
            yPx = 20,
            widthPx = 440,
            heightPx = 40,
            measuredParagraph = NoOpMeasuredParagraph(totalHeightPx = 40),
            firstLine = 0,
            lastLine = 0,
            plainTextSlice = "Link",
            isHeading = true,
            blockLinkUrl = "https://example.com/post",
        )
        val imageSlice = PageSlice.ImageSlice(
            blockIndex = 1,
            xPx = 20,
            yPx = 100,
            widthPx = 440,
            heightPx = 120,
            src = "https://img.example.com/pic.png",
            localPath = "/tmp/pic.png",
            alt = "Pic",
            intrinsicWidthPx = 440,
            intrinsicHeightPx = 120,
        )
        val page = RenderedPage(
            pageIndex = 0,
            items = listOf(linkSlice, imageSlice),
            startCharOffset = 0,
            endCharOffset = 10,
            contentBottomPx = 240,
            activeChapterTitle = null,
            isFinalPage = false,
        )
        val metrics = PageLayoutMetrics(
            dualPane = false,
            outerHorizontalMarginPx = 20,
            outerVerticalMarginPx = 20,
            centerGutterPx = 0,
            paneWidthPx = 440,
        )

        val centerBlankDecision = resolvePaginatedReaderTapDecision(
            tapX = 240f,
            tapY = 300f,
            viewportWidthPx = 480,
            metrics = metrics,
            leftPage = page,
            rightPage = null,
            showOverlay = false,
            canOpenExternalUrls = true,
        )
        assertTrue(
            shouldPaginatedTapAwaitDoubleTapFetch(
                decision = centerBlankDecision,
                canFetchFullArticle = true,
                hasBlockingOverlay = false,
            ),
        )

        val centerLinkDecision = resolvePaginatedReaderTapDecision(
            tapX = 240f,
            tapY = 40f,
            viewportWidthPx = 480,
            metrics = metrics,
            leftPage = page,
            rightPage = null,
            showOverlay = false,
            canOpenExternalUrls = true,
        )
        assertEquals(ReaderTapAction.OPEN_LINK_OR_EMBED, centerLinkDecision.action)
        assertFalse(
            shouldPaginatedTapAwaitDoubleTapFetch(
                decision = centerLinkDecision,
                canFetchFullArticle = true,
                hasBlockingOverlay = false,
            ),
        )

        val centerImageDecision = resolvePaginatedReaderTapDecision(
            tapX = 240f,
            tapY = 150f,
            viewportWidthPx = 480,
            metrics = metrics,
            leftPage = page,
            rightPage = null,
            showOverlay = false,
            canOpenExternalUrls = true,
        )
        assertEquals(ReaderTapAction.OPEN_IMAGE_VIEWER, centerImageDecision.action)
        assertFalse(
            shouldPaginatedTapAwaitDoubleTapFetch(
                decision = centerImageDecision,
                canFetchFullArticle = true,
                hasBlockingOverlay = false,
            ),
        )

        val overlayOpenDecision = resolvePaginatedReaderTapDecision(
            tapX = 240f,
            tapY = 300f,
            viewportWidthPx = 480,
            metrics = metrics,
            leftPage = page,
            rightPage = null,
            showOverlay = true,
            canOpenExternalUrls = true,
        )
        assertEquals(ReaderTapAction.TOGGLE_OVERLAY, overlayOpenDecision.action)
        assertFalse(
            shouldPaginatedTapAwaitDoubleTapFetch(
                decision = overlayOpenDecision,
                canFetchFullArticle = true,
                hasBlockingOverlay = true,
            ),
        )
    }

}
