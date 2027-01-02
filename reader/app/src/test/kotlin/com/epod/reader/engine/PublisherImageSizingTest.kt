package com.epod.reader.engine

import com.epod.reader.testutil.DeterministicTestMeasurer
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import com.epod.reader.engine.epub.EpubCssParser
import com.epod.reader.engine.epub.EpubCssStylesheet
import com.epod.reader.engine.html.HtmlBlockParser
import com.epod.reader.engine.html.ResolvedImageAsset
import com.epod.reader.engine.layout.IMAGE_CAPTION_GAP_EM
import com.epod.reader.engine.layout.PARAGRAPH_GAP_EM
import com.epod.reader.engine.layout.PageLayoutEngine
import com.epod.reader.engine.model.BlockTextAlign
import com.epod.reader.engine.model.CssLength
import com.epod.reader.engine.model.CssLengthUnit
import com.epod.reader.engine.model.DocBlock
import com.epod.reader.engine.model.MarginPreset
import com.epod.reader.engine.model.PageSlice
import com.epod.reader.engine.model.ParsedDocument
import com.epod.reader.engine.model.PublisherImageStyle
import com.epod.reader.engine.model.PublisherStyleOptions
import com.epod.reader.engine.model.ReaderFontFamily
import com.epod.reader.engine.model.ReaderFormatting
import com.epod.reader.engine.model.RichText
import com.epod.reader.engine.model.charLength
import com.epod.reader.engine.model.computeContentStamp

class PublisherImageSizingTest {

    private val engine = PageLayoutEngine(DeterministicTestMeasurer())

    private fun kompaktFmt(
        publisherStyles: PublisherStyleOptions = PublisherStyleOptions.DEFAULT,
        fontSizeSp: Int = 16,
    ): ReaderFormatting = ReaderFormatting(
        fontFamily = ReaderFontFamily.SERIF,
        fontSizeSp = fontSizeSp,
        lineHeightMultiplier = 1.2f,
        horizontalMarginDp = MarginPreset.SMALL.horizontalDp,
        verticalMarginDp = MarginPreset.SMALL.verticalDp,
        justified = false,
        publisherStyles = publisherStyles,
    )

    @Test
    fun tradeOfBloodChapter3Ornament_rendersSmallAndProportionalWhenEnabledAndFullWidthWhenDisabled() {
        val css = """
            img { max-width: 100%; max-height: 100%; margin: 0; }
            .para-orn-chap { margin-top: 1em; margin-bottom: 4em; text-align: center; }
            img.height_0_2em { height: 0.2em; }
        """.trimIndent()
        val html = """
            <p>Opening paragraph.</p>
            <div class="para-orn-chap"><img class="height_0_2em" src="images/orn.jpg" alt=""/></div>
            <p>Following paragraph.</p>
        """.trimIndent()
        val sheet = EpubCssParser.parse(css)
        val parsed = HtmlBlockParser.parseBlocks(
            html = html,
            cssStylesheet = sheet,
            imageResolver = { src ->
                ResolvedImageAsset(
                    resolvedSrc = src,
                    localPath = "/cache/orn.v2.png",
                    intrinsicWidth = 409,
                    intrinsicHeight = 76,
                )
            },
        )
        val imgBlock = parsed.blocks.filterIsInstance<DocBlock.ImageBlock>().single()
        val pubStyle = imgBlock.publisherStyle
        assertNotNull(pubStyle)
        assertEquals(CssLength(0.2f, CssLengthUnit.EM), pubStyle!!.height)
        assertEquals(CssLength(1.0f, CssLengthUnit.PERCENT), pubStyle.maxWidth)
        assertEquals(CssLength(1.0f, CssLengthUnit.PERCENT), pubStyle.maxHeight)
        assertEquals(BlockTextAlign.CENTER, pubStyle.textAlign)
        assertEquals(1.0f, pubStyle.marginTopEm!!, 0.001f)
        assertEquals(EpubCssParser.MAX_VERTICAL_MARGIN_EM, pubStyle.marginBottomEm!!, 0.001f)

        val doc = ParsedDocument.create("trade_of_blood_ch3", "Ch 3", null, parsed.blocks)
        val density = 1.5f
        val viewportW = 480
        val viewportH = 800
        val hPad = (MarginPreset.SMALL.horizontalDp * density).roundToInt()
        val contentW = viewportW - 2 * hPad

        val layoutOn = engine.paginate(
            doc = doc,
            viewportWidthPx = viewportW,
            viewportHeightPx = viewportH,
            formatting = kompaktFmt(PublisherStyleOptions.DEFAULT.copy(imageSizing = true)),
            density = density,
            scaledDensity = density,
        )
        val sliceOn = layoutOn.pages.flatMap { it.items }.filterIsInstance<PageSlice.ImageSlice>().single()
        assertFalse(sliceOn.isTallImageStrip)
        assertEquals(26, sliceOn.widthPx)
        assertEquals(5, sliceOn.heightPx)
        val expectedRatio = 409f / 76f
        val actualRatio = sliceOn.widthPx.toFloat() / sliceOn.heightPx.toFloat()
        assertTrue(
            "Ornament must preserve ~5.38:1 aspect ratio, got $actualRatio (${sliceOn.widthPx}x${sliceOn.heightPx})",
            abs(actualRatio - expectedRatio) < 0.35f,
        )
        assertEquals(hPad + (contentW - sliceOn.widthPx) / 2, sliceOn.xPx)

        val layoutOff = engine.paginate(
            doc = doc,
            viewportWidthPx = viewportW,
            viewportHeightPx = viewportH,
            formatting = kompaktFmt(PublisherStyleOptions.DEFAULT.copy(imageSizing = false)),
            density = density,
            scaledDensity = density,
        )
        val sliceOff = layoutOff.pages.flatMap { it.items }.filterIsInstance<PageSlice.ImageSlice>().single()
        assertEquals(contentW, sliceOff.widthPx)
        assertEquals((contentW * 76f / 409f).roundToInt(), sliceOff.heightPx)

        // charLength() is invariant across publisherStyle / PublisherStyleOptions
        assertEquals(1, imgBlock.charLength())
        assertEquals(1, imgBlock.copy(publisherStyle = null).charLength())
    }

    @Test
    fun webArticles_withNullStylesheetLeavePublisherStyleNullAndLayoutUnchanged() {
        val html = """
            <div style="width: 25%; text-align: right; margin-top: 2em;">
                <img src="https://example.com/photo.jpg" style="height: 0.2em;" width="30%"/>
            </div>
        """.trimIndent()
        val parsed = HtmlBlockParser.parseBlocks(
            html = html,
            baseUrl = "https://example.com/",
            cssStylesheet = null,
            imageResolver = { src ->
                ResolvedImageAsset(
                    resolvedSrc = src,
                    localPath = "/cache/photo.v2.png",
                    intrinsicWidth = 400,
                    intrinsicHeight = 200,
                )
            },
        )
        val imgBlock = parsed.blocks.filterIsInstance<DocBlock.ImageBlock>().single()
        assertNull("Web articles with null cssStylesheet must not attach publisherStyle", imgBlock.publisherStyle)

        val docWeb = ParsedDocument.create("web_doc", "Web", null, parsed.blocks)
        val layoutAllOn = engine.paginate(docWeb, 480, 800, kompaktFmt(PublisherStyleOptions.ALL_ON), 1.5f, 1.5f)
        val layoutAllOff = engine.paginate(docWeb, 480, 800, kompaktFmt(PublisherStyleOptions.ALL_OFF), 1.5f, 1.5f)
        val sOn = layoutAllOn.pages[0].items.filterIsInstance<PageSlice.ImageSlice>().single()
        val sOff = layoutAllOff.pages[0].items.filterIsInstance<PageSlice.ImageSlice>().single()
        assertEquals(sOff.widthPx, sOn.widthPx)
        assertEquals(sOff.heightPx, sOn.heightPx)
        assertEquals(sOff.xPx, sOn.xPx)
        assertEquals(sOff.yPx, sOn.yPx)
    }

    @Test
    fun htmlPercentAttributes_fallbackOnlyForPercentAndNeverForPixelAttrs() {
        val html = """
            <img src="pct.jpg" width="30%"/>
            <img src="px.jpg" width="409" height="76"/>
            <img src="tiny_pct.jpg" width="1%"/>
            <img src="css_wins.jpg" width="30%" style="width: 60%;"/>
        """.trimIndent()
        val parsed = HtmlBlockParser.parseBlocks(
            html = html,
            cssStylesheet = EpubCssStylesheet.EMPTY,
        )
        val imgs = parsed.blocks.filterIsInstance<DocBlock.ImageBlock>()
        assertEquals(4, imgs.size)

        assertEquals(CssLength(0.30f, CssLengthUnit.PERCENT), imgs[0].publisherStyle?.width)
        assertEquals(0, imgs[0].intrinsicWidth)

        assertNull("Plain pixel HTML width/height must not become CSS override", imgs[1].publisherStyle)
        assertEquals(409, imgs[1].intrinsicWidth)
        assertEquals(76, imgs[1].intrinsicHeight)

        // width="1%" must not be treated as a 1px tracking pixel
        assertEquals(CssLength(0.01f, CssLengthUnit.PERCENT), imgs[2].publisherStyle?.width)
        assertEquals(0, imgs[2].intrinsicWidth)

        // CSS width takes precedence over HTML % attribute
        assertEquals(CssLength(0.60f, CssLengthUnit.PERCENT), imgs[3].publisherStyle?.width)
    }

    @Test
    fun containerWidthComposition_andFullWidthMaxResetAndBothAxesFitWithoutDistortion() {
        val css = """
            img.fill { width: 100%; }
            img.reset { max-width: 100%; max-height: 100%; }
            img.both { width: 200px; height: 80px; }
        """.trimIndent()
        val html = """
            <div class="ornament" style="width: 25%"><img class="fill" src="a.jpg"/></div>
            <div style="width: 50%"><div style="width: 50%"><img class="fill" src="b.jpg"/></div></div>
            <figure style="width: 40%"><img class="fill" src="c.jpg"/></figure>
            <div><img class="reset" src="map.jpg"/></div>
            <div><img class="both" src="square.jpg"/></div>
        """.trimIndent()
        val parsed = HtmlBlockParser.parseBlocks(
            html = html,
            cssStylesheet = EpubCssParser.parse(css),
            imageResolver = { src ->
                val (w, h) = when (src) {
                    "square.jpg" -> 400 to 400
                    else -> 800 to 400
                }
                ResolvedImageAsset(src, "/cache/$src.v2.png", intrinsicWidth = w, intrinsicHeight = h)
            },
        )
        val imgs = parsed.blocks.filterIsInstance<DocBlock.ImageBlock>()
        assertEquals(5, imgs.size)
        assertEquals(CssLength(0.25f, CssLengthUnit.PERCENT), imgs[0].publisherStyle?.containerWidth)
        assertEquals(CssLength(1.0f, CssLengthUnit.PERCENT), imgs[0].publisherStyle?.width)
        assertEquals(CssLength(0.25f, CssLengthUnit.PERCENT), imgs[1].publisherStyle?.containerWidth)
        assertEquals(CssLength(0.40f, CssLengthUnit.PERCENT), imgs[2].publisherStyle?.containerWidth)

        val density = 1.5f
        val viewportW = 480
        val hPad = (MarginPreset.SMALL.horizontalDp * density).roundToInt()
        val contentW = viewportW - 2 * hPad

        val doc = ParsedDocument.create("container_widths", "Containers", null, parsed.blocks)
        val layout = engine.paginate(doc, viewportW, 800, kompaktFmt(PublisherStyleOptions.DEFAULT), density, density)
        val slices = layout.pages.flatMap { it.items }.filterIsInstance<PageSlice.ImageSlice>()
        assertEquals(5, slices.size)

        // 25% container * 100% img
        assertEquals((contentW * 0.25f).roundToInt(), slices[0].widthPx)
        // Nested 50% * 50% container = 25%
        assertEquals((contentW * 0.25f).roundToInt(), slices[1].widthPx)
        // <figure style="width: 40%">
        assertEquals((contentW * 0.40f).roundToInt(), slices[2].widthPx)
        // Generic max-width: 100%; max-height: 100% preserves full column width
        assertEquals(contentW, slices[3].widthPx)
        // Both width: 200px (300px @ 1.5x) and height: 80px (120px @ 1.5x) on 400x400 square -> 120x120
        assertEquals(120, slices[4].widthPx)
        assertEquals(120, slices[4].heightPx)
    }

    @Test
    fun tallImageInteraction_constrainedHeightOrWidthAvoidsStripsWhileUnconstrainedSlices() {
        val density = 1.5f
        val viewportW = 480
        val viewportH = 800
        val hPad = (MarginPreset.SMALL.horizontalDp * density).roundToInt()
        val contentW = viewportW - 2 * hPad

        // 1. Tall image constrained by height: 4em -> single slice, NOT tall strip
        val constrainedHeightDoc = ParsedDocument.create(
            docId = "tall_height_4em",
            title = "Tall Constrained",
            author = null,
            blocks = listOf(
                DocBlock.ImageBlock(
                    src = "tall.png",
                    intrinsicWidth = 400,
                    intrinsicHeight = 1600,
                    publisherStyle = PublisherImageStyle(height = CssLength(4f, CssLengthUnit.EM)),
                ),
            ),
        )
        val constrainedOn = engine.paginate(
            constrainedHeightDoc,
            viewportW,
            viewportH,
            kompaktFmt(PublisherStyleOptions.DEFAULT.copy(imageSizing = true)),
            density,
            density,
        )
        val constrainedSlices = constrainedOn.pages.flatMap { it.items }.filterIsInstance<PageSlice.ImageSlice>()
        assertEquals(1, constrainedSlices.size)
        assertFalse(constrainedSlices[0].isTallImageStrip)
        assertEquals((4f * 16f * density).roundToInt(), constrainedSlices[0].heightPx)

        // When imageSizing = false, same tall image slices into strips
        val constrainedOff = engine.paginate(
            constrainedHeightDoc,
            viewportW,
            viewportH,
            kompaktFmt(PublisherStyleOptions.DEFAULT.copy(imageSizing = false)),
            density,
            density,
        )
        val offSlices = constrainedOff.pages.flatMap { it.items }.filterIsInstance<PageSlice.ImageSlice>()
        assertTrue("Tall image should slice into multiple strips when imageSizing=false", offSlices.size > 1)
        assertTrue(offSlices.all { it.isTallImageStrip })

        // 2. Tall image constrained by max-height: 60% -> single slice, NOT tall strip
        val maxHeightDoc = ParsedDocument.create(
            docId = "tall_max_h_60",
            title = "Tall MaxH",
            author = null,
            blocks = listOf(
                DocBlock.ImageBlock(
                    src = "tall.png",
                    intrinsicWidth = 400,
                    intrinsicHeight = 1600,
                    publisherStyle = PublisherImageStyle(maxHeight = CssLength(0.60f, CssLengthUnit.PERCENT)),
                ),
            ),
        )
        val maxHeightSlices = engine.paginate(
            maxHeightDoc,
            viewportW,
            viewportH,
            kompaktFmt(PublisherStyleOptions.DEFAULT),
            density,
            density,
        ).pages.flatMap { it.items }.filterIsInstance<PageSlice.ImageSlice>()
        assertEquals(1, maxHeightSlices.size)
        assertFalse(maxHeightSlices[0].isTallImageStrip)

        // 3. Tall image constrained by width: 20% -> rendered height ~350px <= threshold -> single slice
        val narrowDoc = ParsedDocument.create(
            docId = "tall_width_20",
            title = "Tall Narrow",
            author = null,
            blocks = listOf(
                DocBlock.ImageBlock(
                    src = "tall.png",
                    intrinsicWidth = 400,
                    intrinsicHeight = 1600,
                    publisherStyle = PublisherImageStyle(width = CssLength(0.20f, CssLengthUnit.PERCENT)),
                ),
            ),
        )
        val narrowSlices = engine.paginate(
            narrowDoc,
            viewportW,
            viewportH,
            kompaktFmt(PublisherStyleOptions.DEFAULT),
            density,
            density,
        ).pages.flatMap { it.items }.filterIsInstance<PageSlice.ImageSlice>()
        assertEquals(1, narrowSlices.size)
        assertFalse(narrowSlices[0].isTallImageStrip)
        assertEquals((contentW * 0.20f).roundToInt(), narrowSlices[0].widthPx)

        // 4. Tall image narrowed to width: 70% (height ~1228px > 1.35 * 770) -> still strips, using 70% width!
        val mediumTallDoc = ParsedDocument.create(
            docId = "tall_width_70",
            title = "Tall 70%",
            author = null,
            blocks = listOf(
                DocBlock.ImageBlock(
                    src = "tall.png",
                    intrinsicWidth = 400,
                    intrinsicHeight = 1600,
                    publisherStyle = PublisherImageStyle(
                        width = CssLength(0.70f, CssLengthUnit.PERCENT),
                        textAlign = BlockTextAlign.RIGHT,
                    ),
                ),
            ),
        )
        val mediumSlices = engine.paginate(
            mediumTallDoc,
            viewportW,
            viewportH,
            kompaktFmt(PublisherStyleOptions.DEFAULT.copy(imageSizing = true, alignment = true)),
            density,
            density,
        ).pages.flatMap { it.items }.filterIsInstance<PageSlice.ImageSlice>()
        assertTrue("70%-wide tall image exceeding 1.35x page height must still slice into strips", mediumSlices.size > 1)
        val expectedW = (contentW * 0.70f).roundToInt()
        assertTrue(mediumSlices.all { it.widthPx == expectedW })
        assertTrue(mediumSlices.all { it.xPx == hPad + contentW - expectedW })
    }

    @Test
    fun alignmentToggle_respectsLeftRightCenterWhenEnabledAndCentersWhenDisabled() {
        val density = 1.5f
        val viewportW = 480
        val hPad = (MarginPreset.SMALL.horizontalDp * density).roundToInt()
        val contentW = viewportW - 2 * hPad

        val blocks = listOf(
            DocBlock.ImageBlock(
                src = "left.png",
                intrinsicWidth = 200,
                intrinsicHeight = 100,
                publisherStyle = PublisherImageStyle(
                    width = CssLength(0.30f, CssLengthUnit.PERCENT),
                    textAlign = BlockTextAlign.LEFT,
                ),
            ),
            DocBlock.ImageBlock(
                src = "center.png",
                intrinsicWidth = 200,
                intrinsicHeight = 100,
                publisherStyle = PublisherImageStyle(
                    width = CssLength(0.30f, CssLengthUnit.PERCENT),
                    textAlign = BlockTextAlign.CENTER,
                ),
            ),
            DocBlock.ImageBlock(
                src = "right.png",
                intrinsicWidth = 200,
                intrinsicHeight = 100,
                publisherStyle = PublisherImageStyle(
                    width = CssLength(0.30f, CssLengthUnit.PERCENT),
                    textAlign = BlockTextAlign.RIGHT,
                ),
            ),
        )
        val doc = ParsedDocument.create("align_img", "Align", null, blocks)

        val aligned = engine.paginate(
            doc,
            viewportW,
            800,
            kompaktFmt(PublisherStyleOptions.DEFAULT.copy(imageSizing = true, alignment = true)),
            density,
            density,
        ).pages.flatMap { it.items }.filterIsInstance<PageSlice.ImageSlice>()
        assertEquals(3, aligned.size)
        assertEquals(hPad, aligned[0].xPx)
        assertEquals(hPad + (contentW - aligned[1].widthPx) / 2, aligned[1].xPx)
        assertEquals(hPad + contentW - aligned[2].widthPx, aligned[2].xPx)

        val unaligned = engine.paginate(
            doc,
            viewportW,
            800,
            kompaktFmt(PublisherStyleOptions.DEFAULT.copy(imageSizing = true, alignment = false)),
            density,
            density,
        ).pages.flatMap { it.items }.filterIsInstance<PageSlice.ImageSlice>()
        assertEquals(3, unaligned.size)
        for (slice in unaligned) {
            assertEquals(hPad + (contentW - slice.widthPx) / 2, slice.xPx)
        }
    }

    @Test
    fun paragraphSpacing_collapsesImageVerticalMarginsWithSurroundingParagraphsAndParentDiv() {
        val css = """
            p { margin-top: 1em; margin-bottom: 1em; }
            img { max-width: 100%; max-height: 100%; margin: 0; }
            .para-orn-chap { margin-top: 1em; margin-bottom: 4em; text-align: center; }
            img.height_0_2em { height: 0.2em; }
        """.trimIndent()
        val html = """
            <p>First paragraph.</p>
            <div class="para-orn-chap"><img class="height_0_2em" src="orn.jpg"/></div>
            <p>Second paragraph.</p>
        """.trimIndent()
        val parsed = HtmlBlockParser.parseBlocks(
            html = html,
            cssStylesheet = EpubCssParser.parse(css),
            imageResolver = { src -> ResolvedImageAsset(src, "/cache/orn.v2.png", 409, 76) },
        )
        val doc = ParsedDocument.create("margin_collapse", "Margins", null, parsed.blocks)
        val density = 1.5f
        val bodyPx = 16f * density // 24px

        val withSpacing = engine.paginate(
            doc,
            480,
            800,
            kompaktFmt(PublisherStyleOptions.ALL_ON),
            density,
            density,
        )
        val itemsOn = withSpacing.pages[0].items
        assertEquals(3, itemsOn.size)
        val p1On = itemsOn[0] as PageSlice.TextSlice
        val imgOn = itemsOn[1] as PageSlice.ImageSlice
        val p2On = itemsOn[2] as PageSlice.TextSlice
        // max(p1 margin-bottom 1em, div margin-top 1em) = 1em = 24px
        assertEquals(bodyPx.roundToInt(), imgOn.yPx - (p1On.yPx + p1On.heightPx))
        // max(div margin-bottom 4em clamped to 2.5em, p2 margin-top 1em) = 2.5em = 60px
        assertEquals((EpubCssParser.MAX_VERTICAL_MARGIN_EM * bodyPx).roundToInt(), p2On.yPx - (imgOn.yPx + imgOn.heightPx))

        val withoutSpacing = engine.paginate(
            doc,
            480,
            800,
            kompaktFmt(PublisherStyleOptions.DEFAULT.copy(paragraphSpacing = false)),
            density,
            density,
        )
        val itemsOff = withoutSpacing.pages[0].items
        val p1Off = itemsOff[0] as PageSlice.TextSlice
        val imgOff = itemsOff[1] as PageSlice.ImageSlice
        val p2Off = itemsOff[2] as PageSlice.TextSlice
        val defaultGap = (bodyPx * PARAGRAPH_GAP_EM).roundToInt().coerceAtLeast(8)
        // With paragraphSpacing=false, standard paragraphGapPx applies both after p1 and before img (2x gap vs text)
        assertEquals(defaultGap * 2, imgOff.yPx - (p1Off.yPx + p1Off.heightPx))
        assertEquals(defaultGap, p2Off.yPx - (imgOff.yPx + imgOff.heightPx))
    }

    @Test
    fun contentStampAndLruCache_invalidateWhenPublisherStyleOrOptionChanges() {
        val docPlain = ParsedDocument.create(
            docId = "stamp_img",
            title = "Stamp",
            author = null,
            blocks = listOf(DocBlock.ImageBlock(src = "a.png", intrinsicWidth = 409, intrinsicHeight = 76)),
        )
        val docStyled = ParsedDocument.create(
            docId = "stamp_img",
            title = "Stamp",
            author = null,
            blocks = listOf(
                DocBlock.ImageBlock(
                    src = "a.png",
                    intrinsicWidth = 409,
                    intrinsicHeight = 76,
                    publisherStyle = PublisherImageStyle(height = CssLength(0.2f, CssLengthUnit.EM)),
                ),
            ),
        )
        assertFalse(
            "computeContentStamp must change when ImageBlock.publisherStyle changes",
            PageLayoutEngine.computeContentStamp(docPlain) == PageLayoutEngine.computeContentStamp(docStyled),
        )

        val fmtOn = kompaktFmt(PublisherStyleOptions.DEFAULT.copy(imageSizing = true))
        val fmtOff = kompaktFmt(PublisherStyleOptions.DEFAULT.copy(imageSizing = false))
        val layoutPlain = engine.paginate(docPlain, 480, 800, fmtOn, 1.5f, 1.5f)
        val layoutStyled = engine.paginate(docStyled, 480, 800, fmtOn, 1.5f, 1.5f)
        val layoutStyledOff = engine.paginate(docStyled, 480, 800, fmtOff, 1.5f, 1.5f)
        assertFalse(layoutPlain === layoutStyled)
        assertFalse(layoutStyled === layoutStyledOff)
    }

    @Test
    fun publisherStyleOptions_legacyJsonDeserializesImageSizingTrueAndUpdatesSummaryCount() {
        val legacyJson = """{"textSizing":true,"textTransform":true,"textDecorations":true,"alignment":true,"paragraphSpacing":false,"blockIndents":true,"firstLineIndent":true}"""
        val decoded = Json.decodeFromString<PublisherStyleOptions>(legacyJson)
        assertTrue(decoded.imageSizing)
        assertEquals(7, decoded.enabledCount)
        assertEquals("7/8", decoded.summaryLabel())
        assertEquals("All", PublisherStyleOptions.ALL_ON.summaryLabel())
        assertEquals("Off", PublisherStyleOptions.ALL_OFF.summaryLabel())
        assertEquals(8, PublisherStyleOptions.ALL_ON.enabledCount)
        assertEquals(0, PublisherStyleOptions.ALL_OFF.enabledCount)
    }

    @Test
    fun thinWideRuleAt30Percent_doesNotBlowUpToFullWidth() {
        val density = 1.5f
        val viewportW = 480
        val hPad = (MarginPreset.SMALL.horizontalDp * density).roundToInt()
        val contentW = viewportW - 2 * hPad

        val doc = ParsedDocument.create(
            docId = "thin_rule",
            title = "Thin Rule",
            author = null,
            blocks = listOf(
                DocBlock.ImageBlock(
                    src = "rule.png",
                    intrinsicWidth = 600,
                    intrinsicHeight = 6,
                    publisherStyle = PublisherImageStyle(width = CssLength(0.30f, CssLengthUnit.PERCENT)),
                ),
            ),
        )
        val slice = engine.paginate(doc, viewportW, 800, kompaktFmt(PublisherStyleOptions.DEFAULT), density, density)
            .pages.flatMap { it.items }.filterIsInstance<PageSlice.ImageSlice>().single()
        assertEquals((contentW * 0.30f).roundToInt(), slice.widthPx)
        assertEquals(1, slice.heightPx)
    }

    @Test
    fun nestedMixedUnitContainerConstraints_preserveAllOuterCaps() {
        val css = "img.fill { width: 100%; }"
        val html = """
            <div style="max-width: 15em"><figure style="max-width: 100%"><img class="fill" src="a.jpg"/></figure></div>
            <div style="width: 200px; max-width: 100%"><div style="width: 400px"><img class="fill" src="b.jpg"/></div></div>
            <div style="max-width: 50%"><div style="width: 50%"><img class="fill" src="c.jpg"/></div></div>
        """.trimIndent()
        val parsed = HtmlBlockParser.parseBlocks(
            html = html,
            cssStylesheet = EpubCssParser.parse(css),
            imageResolver = { src -> ResolvedImageAsset(src, "/cache/$src.v2.png", 800, 400) },
        )
        val imgs = parsed.blocks.filterIsInstance<DocBlock.ImageBlock>()
        assertEquals(3, imgs.size)
        assertTrue(CssLength(15f, CssLengthUnit.EM) in imgs[0].publisherStyle!!.containerMaxWidths)
        assertTrue(CssLength(200f, CssLengthUnit.PX) in imgs[1].publisherStyle!!.containerMaxWidths)
        assertEquals(CssLength(0.25f, CssLengthUnit.PERCENT), imgs[2].publisherStyle!!.containerWidth)

        val density = 1.5f
        val viewportW = 480
        val hPad = (MarginPreset.SMALL.horizontalDp * density).roundToInt()
        val contentW = viewportW - 2 * hPad
        val bodyPx = 16f * density // 24px

        val doc = ParsedDocument.create("mixed_containers", "Mixed", null, parsed.blocks)
        val slices = engine.paginate(doc, viewportW, 800, kompaktFmt(PublisherStyleOptions.DEFAULT), density, density)
            .pages.flatMap { it.items }.filterIsInstance<PageSlice.ImageSlice>()
        assertEquals(3, slices.size)
        // 15em * 24px = 360px (< contentW 438px)
        assertEquals((15f * bodyPx).roundToInt(), slices[0].widthPx)
        // Outer 200px * 1.5 = 300px caps inner 400px (600px)
        assertEquals((200f * density).roundToInt(), slices[1].widthPx)
        // Outer max-width 50% * inner width 50% = 25% of contentW
        assertEquals((contentW * 0.25f).roundToInt(), slices[2].widthPx)
    }

    @Test
    fun verticalMargins_unsetBottomPreservesParagraphGapAndFigureCaptionUsesTightGap() {
        val density = 1.5f
        val bodyPx = 16f * density // 24px
        val defaultGap = (bodyPx * PARAGRAPH_GAP_EM).roundToInt().coerceAtLeast(8)
        val captionGap = (bodyPx * IMAGE_CAPTION_GAP_EM).roundToInt().coerceAtLeast(4)

        // 1. Image with marginTopEm ONLY must NOT collapse bottom gap to 0px
        val topOnlyDoc = ParsedDocument.create(
            docId = "top_margin_only",
            title = "Top Only",
            author = null,
            blocks = listOf(
                DocBlock.Paragraph(RichText.plain("Before image.")),
                DocBlock.ImageBlock(
                    src = "a.png",
                    intrinsicWidth = 200,
                    intrinsicHeight = 100,
                    publisherStyle = PublisherImageStyle(marginTopEm = 1.5f),
                ),
                DocBlock.Paragraph(RichText.plain("After image.")),
            ),
        )
        val topOnlyItems = engine.paginate(topOnlyDoc, 480, 800, kompaktFmt(PublisherStyleOptions.ALL_ON), density, density)
            .pages[0].items
        val imgSlice = topOnlyItems[1] as PageSlice.ImageSlice
        val afterSlice = topOnlyItems[2] as PageSlice.TextSlice
        assertEquals(defaultGap, afterSlice.yPx - (imgSlice.yPx + imgSlice.heightPx))

        // 2. <figure style="margin: 1.5em 0"> with <img> + <figcaption> keeps tight imageCaptionGapPx
        val figHtml = """
            <p>Lead text.</p>
            <figure style="margin: 1.5em 0;">
                <img src="fig.jpg"/>
                <figcaption>Figure 1 caption.</figcaption>
            </figure>
            <p>After figure.</p>
        """.trimIndent()
        val parsedFig = HtmlBlockParser.parseBlocks(
            html = figHtml,
            cssStylesheet = EpubCssStylesheet.EMPTY,
            imageResolver = { src -> ResolvedImageAsset(src, "/cache/$src.v2.png", 400, 200) },
        )
        val figDoc = ParsedDocument.create("fig_caption_gap", "Fig", null, parsedFig.blocks)
        val figItems = engine.paginate(figDoc, 480, 800, kompaktFmt(PublisherStyleOptions.ALL_ON), density, density)
            .pages[0].items
        val figImg = figItems[1] as PageSlice.ImageSlice
        val figCap = figItems[2] as PageSlice.TextSlice
        assertEquals(captionGap, figCap.yPx - (figImg.yPx + figImg.heightPx))
    }

    @Test
    fun explicitAutoWidthOrHeight_skipsHtmlPercentFallback() {
        val html = """
            <img src="a.jpg" width="100%" height="50%" style="width: auto; height: auto;"/>
        """.trimIndent()
        val parsed = HtmlBlockParser.parseBlocks(
            html = html,
            cssStylesheet = EpubCssStylesheet.EMPTY,
        )
        val img = parsed.blocks.filterIsInstance<DocBlock.ImageBlock>().single()
        assertNull("CSS width: auto / height: auto must not fall back to HTML % attributes", img.publisherStyle)
    }

    @Test
    fun svgImageTagAndLayoutTableFallback_preservePublisherImageStyle() {
        val css = """
            image { width: 40%; }
            img.tbl { width: 25%; }
        """.trimIndent()
        val html = """
            <div><image href="orn.jpg" class="svg-orn"/></div>
            <table><tr><td><img class="tbl" src="cell.jpg"/></td></tr></table>
        """.trimIndent()
        val parsed = HtmlBlockParser.parseBlocks(
            html = html,
            cssStylesheet = EpubCssParser.parse(css),
            imageResolver = { src -> ResolvedImageAsset(src, "/cache/$src.v2.png", 400, 200) },
        )
        val imgs = parsed.blocks.filterIsInstance<DocBlock.ImageBlock>()
        assertEquals(2, imgs.size)
        assertEquals(CssLength(0.40f, CssLengthUnit.PERCENT), imgs[0].publisherStyle?.width)
        assertEquals(CssLength(0.25f, CssLengthUnit.PERCENT), imgs[1].publisherStyle?.width)
    }

    @Test
    fun maxWidth1PxWithUnknownIntrinsicHeight_doesNotDivideByZero() {
        val doc = ParsedDocument.create(
            docId = "tiny_unknown_img",
            title = "Tiny Unknown",
            author = null,
            blocks = listOf(
                DocBlock.ImageBlock(
                    src = "missing.png",
                    intrinsicWidth = 0,
                    intrinsicHeight = 0,
                    publisherStyle = PublisherImageStyle(maxWidth = CssLength(1f, CssLengthUnit.PX)),
                ),
            ),
        )
        val slice = engine.paginate(doc, 480, 800, kompaktFmt(PublisherStyleOptions.DEFAULT), density = 1f, scaledDensity = 1f)
            .pages.flatMap { it.items }.filterIsInstance<PageSlice.ImageSlice>().single()
        assertEquals(1, slice.widthPx)
        assertEquals(1, slice.heightPx)
    }

    @Test
    fun tallStripBoundary_floorPreventsRoundingUpPastThreshold() {
        // viewportH=800, vPad=10 -> fullPageBudgetPx=780, tallStripThresholdPx=round(780*1.35)=1053
        // 100x500 image with max-height: 1053px -> 1053 * 100 / 500 = 210.6
        // roundToInt() would yield 211 -> 1055 > 1053 (false tall strip); floor() yields 210 -> 1050 <= 1053.
        val doc = ParsedDocument.create(
            docId = "tall_floor_boundary",
            title = "Floor Boundary",
            author = null,
            blocks = listOf(
                DocBlock.ImageBlock(
                    src = "boundary.png",
                    intrinsicWidth = 100,
                    intrinsicHeight = 500,
                    publisherStyle = PublisherImageStyle(maxHeight = CssLength(1053f, CssLengthUnit.PX)),
                ),
            ),
        )
        val slices = engine.paginate(doc, 480, 800, kompaktFmt(PublisherStyleOptions.DEFAULT), density = 1f, scaledDensity = 1f)
            .pages.flatMap { it.items }.filterIsInstance<PageSlice.ImageSlice>()
        assertEquals("floor() at threshold must keep image as a single slice", 1, slices.size)
        assertFalse(slices[0].isTallImageStrip)
    }
}
