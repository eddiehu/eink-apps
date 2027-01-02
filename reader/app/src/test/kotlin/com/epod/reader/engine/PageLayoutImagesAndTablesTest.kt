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
import com.epod.reader.engine.html.EmbedClassifier
import com.epod.reader.engine.layout.AndroidStaticLayoutMeasurer
import com.epod.reader.engine.layout.IMAGE_CAPTION_GAP_EM
import com.epod.reader.engine.layout.LinkAccentSpan
import com.epod.reader.engine.layout.PARAGRAPH_GAP_EM
import com.epod.reader.engine.layout.PageLayoutEngine
import com.epod.reader.engine.model.BlockTextStyle
import com.epod.reader.engine.model.DocBlock
import com.epod.reader.engine.model.EmbedCardMetrics
import com.epod.reader.engine.model.EmbedKind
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
import com.epod.reader.engine.model.TocEntry
import com.epod.reader.engine.model.charLength
import com.epod.reader.engine.model.computeContentStamp


class PageLayoutImagesAndTablesTest {

    private val engine = PageLayoutEngine(DeterministicTestMeasurer())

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

        // 3. Tiny <64x64 icon stays capped at 2x, and non-strip portrait image stays within maxImgHeight
        val edgeImagesDoc = ParsedDocument.create(
            docId = "img_edges_doc",
            title = "Edges",
            author = null,
            blocks = listOf(
                DocBlock.ImageBlock(src = "icon.png", intrinsicWidth = 24, intrinsicHeight = 24),
                DocBlock.ImageBlock(src = "portrait.png", intrinsicWidth = 400, intrinsicHeight = 840),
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
    fun paginate_fillsColumnWidthForMediumContentImagesWhileCappingSmallGraphics() {
        val doc = ParsedDocument.create(
            docId = "medium_vs_small_img_doc",
            title = "Comic Sizing",
            author = null,
            blocks = listOf(
                DocBlock.ImageBlock(
                    src = "https://imgs.xkcd.com/comics/triple_slit_experiment.png",
                    localPath = "/tmp/comic.png",
                    alt = "Comic",
                    intrinsicWidth = 280,
                    intrinsicHeight = 240,
                ),
                DocBlock.ImageBlock(
                    src = "https://example.com/threshold.png",
                    localPath = "/tmp/threshold.png",
                    alt = "Threshold",
                    intrinsicWidth = PageLayoutEngine.SMALL_IMAGE_CAP_THRESHOLD_PX,
                    intrinsicHeight = 150,
                ),
                DocBlock.ImageBlock(
                    src = "https://example.com/small_badge.png",
                    localPath = "/tmp/small_badge.png",
                    alt = "Badge",
                    intrinsicWidth = PageLayoutEngine.SMALL_IMAGE_CAP_THRESHOLD_PX - 1,
                    intrinsicHeight = 150,
                ),
            ),
        )
        val fmt = ReaderFormatting(horizontalMarginDp = 16, verticalMarginDp = 16)

        // High-DPI phone: 1080x2340 at density 3.0 (360dp wide, contentWidth = 984px = 328dp)
        val phoneDensity = 3f
        val phoneHPad = (16 * phoneDensity).roundToInt()
        val phoneContentWidth = 1080 - 2 * phoneHPad
        val phonePaginated = engine.paginate(
            doc = doc,
            viewportWidthPx = 1080,
            viewportHeightPx = 2340,
            formatting = fmt,
            density = phoneDensity,
            dualPane = false,
        )
        val phoneImages = phonePaginated.pages.flatMap { it.items }.filterIsInstance<PageSlice.ImageSlice>()
        assertEquals(3, phoneImages.size)

        // 280x240 comic and 200x150 threshold image fill the full phone column width
        assertEquals(phoneContentWidth, phoneImages[0].widthPx)
        assertEquals((phoneContentWidth * 240f / 280f).roundToInt(), phoneImages[0].heightPx)
        assertEquals(phoneHPad, phoneImages[0].xPx)

        assertEquals(phoneContentWidth, phoneImages[1].widthPx)
        assertEquals(phoneHPad, phoneImages[1].xPx)

        // 199x150 small graphic (<200px) remains capped at 240dp (720px) and centered
        val expectedSmallCap = (PageLayoutEngine.MAX_SMALL_IMAGE_WIDTH_DP * phoneDensity).roundToInt()
        assertEquals(expectedSmallCap, phoneImages[2].widthPx)
        assertEquals(phoneHPad + (phoneContentWidth - expectedSmallCap) / 2, phoneImages[2].xPx)

        // Wide tablet: 1600x2400 at density 2.0 — 280x240 comic still respects MAX_WIDE_IMAGE_WIDTH_DP (440dp = 880px)
        val tabletDensity = 2f
        val tabletHPad = (16 * tabletDensity).roundToInt()
        val tabletContentWidth = 1600 - 2 * tabletHPad
        val tabletPaginated = engine.paginate(
            doc = doc,
            viewportWidthPx = 1600,
            viewportHeightPx = 2400,
            formatting = fmt,
            density = tabletDensity,
            dualPane = false,
        )
        val tabletComic = tabletPaginated.pages.flatMap { it.items }.filterIsInstance<PageSlice.ImageSlice>().first()
        val expectedWideCap = (PageLayoutEngine.MAX_WIDE_IMAGE_WIDTH_DP * tabletDensity).roundToInt()
        assertEquals(expectedWideCap, tabletComic.widthPx)
        assertEquals(tabletHPad + (tabletContentWidth - expectedWideCap) / 2, tabletComic.xPx)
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
            ScriptedParagraphMeasurer(
                measureBlock = { request ->
                    val split = forbiddenBodyPx - exactMetrics.bodyGapPx - 2
                    FixedMeasuredParagraph(
                        lineTops = intArrayOf(0, split),
                        lineBottoms = intArrayOf(split, forbiddenBodyPx),
                        lineStarts = intArrayOf(0, 10),
                        lineEnds = intArrayOf(10, request.text.length),
                    )
                },
            ),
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

    private fun assertNullOrEquals(expected: String?, actual: String?) {
        assertEquals(expected, actual)
    }
}
