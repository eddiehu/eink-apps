package com.epod.reader.engine

import android.app.Application
import android.graphics.Bitmap
import android.graphics.Color
import com.epod.reader.testutil.DeterministicTestMeasurer
import com.epod.reader.ui.screens.captureContinuousScrollAnchor
import com.epod.reader.ui.screens.computeContinuousScrollPageMetrics
import com.epod.reader.ui.screens.resolveContinuousScrollTarget
import java.io.ByteArrayOutputStream
import java.io.File
import kotlin.math.roundToInt
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import com.epod.reader.engine.layout.AndroidImageGutterResolver
import com.epod.reader.engine.layout.ImageGutterResolver
import com.epod.reader.engine.layout.IMAGE_CAPTION_GAP_EM
import com.epod.reader.engine.layout.PageLayoutEngine
import com.epod.reader.engine.layout.TallImageGutterDetector
import com.epod.reader.engine.model.DocBlock
import com.epod.reader.engine.model.MarginPreset
import com.epod.reader.engine.model.PageSlice
import com.epod.reader.engine.model.ParsedDocument
import com.epod.reader.engine.model.ReaderFontFamily
import com.epod.reader.engine.model.ReaderFormatting
import com.epod.reader.engine.model.RichText
import com.epod.reader.engine.model.TALL_IMAGE_CHAR_SPAN
import com.epod.reader.engine.model.charLength

class TallImageGutterAndPaginationTest {

    private val defaultFormatting = ReaderFormatting(
        fontFamily = ReaderFontFamily.SERIF,
        fontSizeSp = 18,
        lineHeightMultiplier = 1.4f,
        horizontalMarginDp = MarginPreset.SMALL.horizontalDp,
        verticalMarginDp = MarginPreset.SMALL.verticalDp,
        justified = false,
    )

    @Test
    fun isUniformLumaRow_handlesSolidRowsBorderOutliersGradientsAndNoise() {
        // Solid white and solid black rows are uniform
        assertTrue(TallImageGutterDetector.isUniformLumaRow(IntArray(100) { 255 }))
        assertTrue(TallImageGutterDetector.isUniformLumaRow(IntArray(100) { 0 }))
        assertTrue(TallImageGutterDetector.isUniformLumaRow(IntArray(100) { 248 + (it % 8) })) // range 7 <= 18

        // Comic panel border tolerance: 2 black edge pixels in a 100px white row (2% <= 2%)
        val borderedRow = IntArray(100) { 255 }.apply {
            this[0] = 0
            this[99] = 0
        }
        assertTrue(TallImageGutterDetector.isUniformLumaRow(borderedRow))

        // Exceeding 2% outlier tolerance (e.g. 6 dark pixels in 100px row) is rejected
        val tooManyOutliers = IntArray(100) { 255 }.apply {
            for (i in 0 until 6) this[i] = 10
        }
        assertFalse(TallImageGutterDetector.isUniformLumaRow(tooManyOutliers))

        // Smooth horizontal gradient across 0..255 is rejected
        val gradient = IntArray(200) { (it * 255) / 199 }
        assertFalse(TallImageGutterDetector.isUniformLumaRow(gradient))

        // High-contrast alternating comic text/art row is rejected
        val noisy = IntArray(100) { if (it % 2 == 0) 0 else 255 }
        assertFalse(TallImageGutterDetector.isUniformLumaRow(noisy))

        // ARGB opaque values work identically to luma values
        val argbRow = IntArray(100) { 0xFFF8F8F8.toInt() }.apply {
            this[0] = 0xFF000000.toInt()
        }
        assertTrue(TallImageGutterDetector.isUniformLumaRow(argbRow))
    }

    @Test
    fun findBestGutterRow_respectsThicknessPrefersClosestAndBreaksNearTiesByThickness() {
        // Thin 2-row band below minBandThicknessRows=3 is ignored
        val thinOnly = BooleanArray(40) { it in 20..21 }
        assertNull(TallImageGutterDetector.findBestGutterRow(40, { thinOnly[it] }, preferredOffset = 20))

        // Single clean band returns its midpoint
        val singleBand = BooleanArray(40) { it in 10..18 }
        assertEquals(14, TallImageGutterDetector.findBestGutterRow(40, { singleBand[it] }, preferredOffset = 35))

        // Two equal-thickness bands pick the one closest to preferredOffset
        val twoEqual = BooleanArray(60) { it in 5..9 || it in 40..44 }
        assertEquals(42, TallImageGutterDetector.findBestGutterRow(60, { twoEqual[it] }, preferredOffset = 50))
        assertEquals(7, TallImageGutterDetector.findBestGutterRow(60, { twoEqual[it] }, preferredOffset = 10))

        // Near-tied distance prefers thicker clean gutter (band 1: 20..34 thickness=15 mid=27 dist=5; band 2: 29..31 wait non-overlapping)
        val nearTie = BooleanArray(60) { it in 14..28 || it in 33..35 }
        // Band A: [14..28] mid=21, thickness=15, dist from 30 = 9, bonus = 6.0 -> cost 3.0
        // Band B: [33..35] mid=34, thickness=3,  dist from 30 = 4, bonus = 0.0 -> cost 4.0
        assertEquals(21, TallImageGutterDetector.findBestGutterRow(60, { nearTie[it] }, preferredOffset = 30))

        // All noisy returns null
        assertNull(TallImageGutterDetector.findBestGutterRow(50, { false }, preferredOffset = 45))
    }

    @Test
    fun paginate_portraitPhotoStaysSingleSliceWhileTallComicSplitsFullWidthInPaginatedMode() {
        val engine = PageLayoutEngine(DeterministicTestMeasurer())
        val density = 1.5f
        val viewportW = 480
        val viewportH = 800
        val hPad = (defaultFormatting.horizontalMarginDp * density).roundToInt()
        val contentW = viewportW - 2 * hPad

        // Normal 2:3 portrait stays 1 slice and records intrinsic dimensions
        val portraitDoc = ParsedDocument.create(
            docId = "portrait_2_3",
            title = "Portrait",
            author = null,
            blocks = listOf(
                DocBlock.ImageBlock(
                    src = "https://example.com/photo.jpg",
                    localPath = "/cache/photo.v2.png",
                    alt = "Portrait photo",
                    intrinsicWidth = 800,
                    intrinsicHeight = 1200,
                ),
            ),
        )
        val portraitPages = engine.paginate(portraitDoc, viewportW, viewportH, defaultFormatting, density, density)
        val portraitSlices = portraitPages.pages.flatMap { it.items }.filterIsInstance<PageSlice.ImageSlice>()
        assertEquals(1, portraitSlices.size)
        assertFalse(portraitSlices[0].isTallImageStrip)
        assertEquals(1, portraitSlices[0].stripCount)
        assertEquals(0, portraitSlices[0].srcWidthPx)
        assertEquals(0, portraitSlices[0].srcHeightPx)
        assertEquals(800, portraitSlices[0].intrinsicWidthPx)
        assertEquals(1200, portraitSlices[0].intrinsicHeightPx)

        // 357 x 6000 xkcd comic splits into full-width strips with ~10% overlap when no gutter resolver is present
        val xkcdDoc = ParsedDocument.create(
            docId = "xkcd_tall",
            title = "Tall Comic",
            author = null,
            blocks = listOf(
                DocBlock.ImageBlock(
                    src = "https://imgs.xkcd.com/comics/tall.png",
                    localPath = "/cache/tall.v2.png",
                    alt = "Alt hover text",
                    title = "Bonus punchline",
                    intrinsicWidth = 357,
                    intrinsicHeight = 6000,
                ),
            ),
        )
        val xkcdPaginated = engine.paginate(
            doc = xkcdDoc,
            viewportWidthPx = viewportW,
            viewportHeightPx = viewportH,
            formatting = defaultFormatting,
            density = density,
            scaledDensity = density,
            enableWideTableHorizontalScroll = false,
        )
        val strips = xkcdPaginated.pages.flatMap { it.items }.filterIsInstance<PageSlice.ImageSlice>()
        assertTrue("Expected multi-page strip slicing for 357x6000 comic, got ${strips.size}", strips.size >= 8)
        for ((idx, strip) in strips.withIndex()) {
            assertTrue(strip.isTallImageStrip)
            assertEquals(idx, strip.stripIndex)
            assertEquals(strips.size, strip.stripCount)
            assertEquals(contentW, strip.widthPx)
            assertEquals(357, strip.srcWidthPx)
            assertEquals(357, strip.intrinsicWidthPx)
            assertEquals(6000, strip.intrinsicHeightPx)
            assertEquals("Alt hover text", strip.alt)
            assertEquals("Bonus punchline", strip.title)
            assertEquals(idx == 0, strip.showAltBadge)
            if (idx > 0) {
                val prev = strips[idx - 1]
                assertTrue("Without gutter, strip $idx should overlap previous", strip.hasOverlapFromPrevious)
                assertTrue(strip.srcTopPx < prev.srcTopPx + prev.srcHeightPx)
                assertTrue(strip.srcTopPx > prev.srcTopPx)
            } else {
                assertFalse(strip.hasOverlapFromPrevious)
                assertEquals(0, strip.srcTopPx)
            }
        }
        val last = strips.last()
        assertEquals(6000, last.srcTopPx + last.srcHeightPx)
    }

    @Test
    fun paginate_paginatedGutterSnapProducesZeroOverlapAndCleanPanelSplit() {
        val requestedBands = mutableListOf<Pair<Int, Int>>()
        val fakeGutterResolver = ImageGutterResolver { _, _, _, minSrcY, maxSrcY, _ ->
            requestedBands += minSrcY to maxSrcY
            // Snap cleanly inside the search window
            (minSrcY + maxSrcY) / 2
        }
        val engine = PageLayoutEngine(
            measurer = DeterministicTestMeasurer(),
            imageGutterResolver = fakeGutterResolver,
        )
        val doc = ParsedDocument.create(
            docId = "comic_gutter",
            title = "Gutter Comic",
            author = null,
            blocks = listOf(
                DocBlock.ImageBlock(
                    src = "https://example.com/comic.png",
                    localPath = "/cache/comic.v2.png",
                    intrinsicWidth = 400,
                    intrinsicHeight = 4000,
                ),
            ),
        )
        val paginated = engine.paginate(
            doc = doc,
            viewportWidthPx = 480,
            viewportHeightPx = 800,
            formatting = defaultFormatting,
            density = 1.5f,
            scaledDensity = 1.5f,
            enableWideTableHorizontalScroll = false,
        )
        val strips = paginated.pages.flatMap { it.items }.filterIsInstance<PageSlice.ImageSlice>()
        assertTrue(strips.size >= 4)
        assertTrue("Expected gutter resolver to be queried", requestedBands.isNotEmpty())
        for (i in 1 until strips.size) {
            val prev = strips[i - 1]
            val cur = strips[i]
            assertFalse("Gutter-snapped strip $i must have hasOverlapFromPrevious=false", cur.hasOverlapFromPrevious)
            assertEquals("Gutter-snapped strip $i must start exactly where previous ended", prev.srcTopPx + prev.srcHeightPx, cur.srcTopPx)
        }
        assertEquals(4000, strips.last().srcTopPx + strips.last().srcHeightPx)
    }

    @Test
    fun paginate_continuousScrollEmitsZeroOverlapStripsWithZeroSeamMetrics() {
        val engine = PageLayoutEngine(DeterministicTestMeasurer())
        val density = 1.5f
        val doc = ParsedDocument.create(
            docId = "comic_continuous",
            title = "Continuous Comic",
            author = null,
            blocks = listOf(
                DocBlock.ImageBlock(
                    src = "https://example.com/comic.png",
                    localPath = "/cache/comic.v2.png",
                    intrinsicWidth = 357,
                    intrinsicHeight = 6000,
                ),
            ),
        )
        val paginated = engine.paginate(
            doc = doc,
            viewportWidthPx = 480,
            viewportHeightPx = 800,
            formatting = defaultFormatting,
            density = density,
            scaledDensity = density,
            enableWideTableHorizontalScroll = true,
        )
        val strips = paginated.pages.flatMap { it.items }.filterIsInstance<PageSlice.ImageSlice>()
        assertTrue(strips.size >= 8)
        for (i in 1 until strips.size) {
            val prev = strips[i - 1]
            val cur = strips[i]
            assertFalse(cur.hasOverlapFromPrevious)
            assertEquals(prev.srcTopPx + prev.srcHeightPx, cur.srcTopPx)
            assertTrue(cur.heightPx <= PageLayoutEngine.MAX_CONTINUOUS_STRIP_DRAW_HEIGHT_PX)
        }
        assertEquals(6000, strips.last().srcTopPx + strips.last().srcHeightPx)

        // Verify continuous scroll page metrics stitch consecutive strips with ZERO gap
        val metrics = computeContinuousScrollPageMetrics(
            pages = paginated.pages,
            outerVerticalMarginPx = paginated.layoutMetrics.outerVerticalMarginPx,
            paragraphGapPx = 16,
        )
        assertEquals(paginated.pages.size, metrics.size)
        for (i in 1 until paginated.pages.size) {
            val page = paginated.pages[i]
            val strip = page.items.first() as PageSlice.ImageSlice
            assertEquals("Strip page $i must have 0 topGapPx for seamless stitching", 0, metrics[i].topGapPx)
            assertEquals("Strip page $i must trim exactly to slice.yPx", strip.yPx, metrics[i].trimTopPx)
            assertEquals("Strip page $i contentHeightPx must equal strip.heightPx", strip.heightPx, metrics[i].contentHeightPx)
        }

        // CacheKey separates paginated vs continuous layouts
        val paginatedMode = engine.paginate(
            doc = doc,
            viewportWidthPx = 480,
            viewportHeightPx = 800,
            formatting = defaultFormatting,
            density = density,
            scaledDensity = density,
            enableWideTableHorizontalScroll = false,
        )
        assertFalse(paginated === paginatedMode)
    }

    @Test
    fun paginate_strip0FitsUnderArticleHeaderCaptionSpacingAndPathologicalGuards() {
        val engine = PageLayoutEngine(DeterministicTestMeasurer())
        val density = 1.5f
        val viewportW = 480
        val viewportH = 800

        // 1. Strip 0 fits under compact Article Header (>= 35% remaining) & caption uses imageCaptionGapPx after final strip
        val headerAndComicDoc = ParsedDocument.create(
            docId = "header_comic",
            title = "Comic Title",
            author = null,
            blocks = listOf(
                DocBlock.Heading(level = 1, text = RichText.plain("Comic Title")),
                DocBlock.ArticleMeta(RichText.plain("xkcd · Jan 1")),
                DocBlock.ArticleHeaderRule,
                DocBlock.ImageBlock(
                    src = "https://imgs.xkcd.com/comics/tall.png",
                    localPath = "/cache/tall.v2.png",
                    intrinsicWidth = 357,
                    intrinsicHeight = 2500,
                ),
                DocBlock.Paragraph(RichText.plain("Caption below the final strip."), isCaption = true),
            ),
        )
        val headerPaginated = engine.paginate(headerAndComicDoc, viewportW, viewportH, defaultFormatting, density, density)
        val page0Images = headerPaginated.pages[0].items.filterIsInstance<PageSlice.ImageSlice>()
        assertEquals("Strip 0 should start below compact article header on page 0", 1, page0Images.size)
        assertEquals(0, page0Images[0].stripIndex)
        assertTrue(page0Images[0].yPx > headerPaginated.pages[0].items.first().yPx)

        val allStrips = headerPaginated.pages.flatMap { it.items }.filterIsInstance<PageSlice.ImageSlice>()
        val finalStripPage = headerPaginated.pages.first { p -> p.items.contains(allStrips.last()) }
        val captionSlice = finalStripPage.items.filterIsInstance<PageSlice.TextSlice>().lastOrNull()
        assertNotNull("Caption should follow final strip on same page when space permits", captionSlice)
        val bodyTextSizePx = (defaultFormatting.fontSizeSp * density).coerceAtLeast(10f)
        val expectedCaptionGap = (bodyTextSizePx * IMAGE_CAPTION_GAP_EM).roundToInt().coerceAtLeast(4)
        assertEquals(expectedCaptionGap, captionSlice!!.yPx - (allStrips.last().yPx + allStrips.last().heightPx))

        // 2. When < 35% space remains on page 0, strip 0 moves cleanly to top of page 1
        // 15 short lines occupy ~570px of the ~764px budget (~75%), leaving ~25% < 35% on page 0
        val crowdedLeadPara = DocBlock.Paragraph(
            RichText.plain((1..15).joinToString("\n") { "Lead line $it." }),
        )
        val crowdedDoc = ParsedDocument.create(
            docId = "crowded_comic",
            title = "Crowded",
            author = null,
            blocks = listOf(
                crowdedLeadPara,
                DocBlock.ImageBlock(
                    src = "https://example.com/tall.png",
                    intrinsicWidth = 357,
                    intrinsicHeight = 3000,
                ),
            ),
        )
        val crowdedPaginated = engine.paginate(crowdedDoc, viewportW, viewportH, defaultFormatting, density, density)
        assertTrue("Page 0 must contain only the crowded lead text", crowdedPaginated.pages[0].items.none { it is PageSlice.ImageSlice })
        val firstStrip = crowdedPaginated.pages[1].items.first() as PageSlice.ImageSlice
        assertEquals(0, firstStrip.stripIndex)
        assertEquals(crowdedPaginated.layoutMetrics.outerVerticalMarginPx, firstStrip.yPx)

        // 3. Tiny <48px wide spacer image stays 1 slice (does not explode strips)
        val spacerDoc = ParsedDocument.create(
            docId = "spacer_img",
            title = "Spacer",
            author = null,
            blocks = listOf(
                DocBlock.ImageBlock(src = "spacer.png", intrinsicWidth = 1, intrinsicHeight = 10_000),
                DocBlock.ImageBlock(src = "thin.png", intrinsicWidth = 24, intrinsicHeight = 5_000),
            ),
        )
        val spacerPaginated = engine.paginate(spacerDoc, viewportW, viewportH, defaultFormatting, density, density)
        val spacerSlices = spacerPaginated.pages.flatMap { it.items }.filterIsInstance<PageSlice.ImageSlice>()
        assertEquals(2, spacerSlices.size)
        assertTrue(spacerSlices.all { !it.isTallImageStrip && it.stripCount == 1 })

        // 4. MAX_TALL_IMAGE_STRIPS cap (40) bounds extreme tall image without truncating the bottom
        val extremeDoc = ParsedDocument.create(
            docId = "extreme_tall",
            title = "Extreme",
            author = null,
            blocks = listOf(
                DocBlock.ImageBlock(src = "mega.png", intrinsicWidth = 60, intrinsicHeight = 30_000),
            ),
        )
        val extremePaginated = engine.paginate(extremeDoc, viewportW, viewportH, defaultFormatting, density, density)
        val extremeStrips = extremePaginated.pages.flatMap { it.items }.filterIsInstance<PageSlice.ImageSlice>()
        assertTrue(extremeStrips.size in 2..PageLayoutEngine.MAX_TALL_IMAGE_STRIPS)
        assertEquals(30_000, extremeStrips.last().srcTopPx + extremeStrips.last().srcHeightPx)
    }

    @Test
    fun paginate_tallImageProgressCharRestoreContinuousAnchorAnimatedExclusionAndExactOverlapFraction() {
        val engine = PageLayoutEngine(DeterministicTestMeasurer())
        val density = 1.5f
        val viewportW = 480
        val viewportH = 800

        // 1. Tall static comic gets TALL_IMAGE_CHAR_SPAN, monotonic progress, middle-strip charOffset restore,
        //    and exact overlapFractionFromPrevious (including shorter final strip)
        val tallBlock = DocBlock.ImageBlock(
            src = "https://imgs.xkcd.com/comics/tall.png",
            localPath = "/cache/tall.v2.png",
            intrinsicWidth = 357,
            intrinsicHeight = 2500,
        )
        assertEquals(TALL_IMAGE_CHAR_SPAN, tallBlock.charLength())
        val doc = ParsedDocument.create(
            docId = "tall_progress_restore",
            title = "Tall Progress",
            author = null,
            blocks = listOf(tallBlock),
        )
        val paginated = engine.paginate(
            doc = doc,
            viewportWidthPx = viewportW,
            viewportHeightPx = viewportH,
            formatting = defaultFormatting,
            density = density,
            scaledDensity = density,
            enableWideTableHorizontalScroll = false,
        )
        assertTrue("Expected >= 4 strip pages, got ${paginated.pages.size}", paginated.pages.size >= 4)

        // Strictly monotonic progressForPage and charOffset ranges across all strip pages
        var prevProgress = -1f
        for (i in paginated.pages.indices) {
            val p = paginated.pages[i]
            assertTrue("Page $i must have strictly positive char span", p.endCharOffset > p.startCharOffset)
            val progress = paginated.progressForPage(i)
            assertTrue("progressForPage($i)=$progress must exceed previous $prevProgress", progress > prevProgress)
            prevProgress = progress

            // Resolving midpoint charOffset maps back to the exact strip page i
            val midChar = (p.startCharOffset + p.endCharOffset) / 2
            assertEquals("Midpoint char $midChar should resolve to page $i", i, paginated.pageIndexForCharOffset(midChar))
        }

        // Exact overlapFractionFromPrevious on every overlapping strip (including shorter final strip)
        val strips = paginated.pages.flatMap { it.items }.filterIsInstance<PageSlice.ImageSlice>()
        assertEquals(0f, strips[0].overlapFractionFromPrevious, 1e-5f)
        for (i in 1 until strips.size) {
            val prev = strips[i - 1]
            val cur = strips[i]
            assertTrue(cur.hasOverlapFromPrevious)
            val expectedFrac = ((prev.srcTopPx + prev.srcHeightPx - cur.srcTopPx).toFloat() / cur.srcHeightPx.toFloat())
                .coerceIn(0f, 0.9f)
            assertEquals(
                "Strip $i overlapFractionFromPrevious must match exact source overlap ratio",
                expectedFrac,
                cur.overlapFractionFromPrevious,
                1e-4f,
            )
        }

        // 2. Continuous scroll mid-comic anchor capture & restore (same layout and after width/orientation reflow)
        val continuous = engine.paginate(
            doc = doc,
            viewportWidthPx = viewportW,
            viewportHeightPx = viewportH,
            formatting = defaultFormatting,
            density = density,
            scaledDensity = density,
            enableWideTableHorizontalScroll = true,
        )
        assertTrue("Expected >= 4 continuous strip pages", continuous.pages.size >= 4)
        val contMetrics = computeContinuousScrollPageMetrics(
            pages = continuous.pages,
            outerVerticalMarginPx = continuous.layoutMetrics.outerVerticalMarginPx,
            paragraphGapPx = 16,
        )
        val targetPage = 2
        val targetOffset = (contMetrics[targetPage].contentHeightPx / 2).coerceAtLeast(1)
        val anchor = captureContinuousScrollAnchor(
            parsed = doc,
            paginated = continuous,
            pageMetrics = contMetrics,
            firstVisibleItemIndex = targetPage,
            firstVisibleItemScrollOffsetPx = targetOffset,
        )
        assertTrue("Captured mid-comic char offset must be > 0, got ${anchor.globalCharOffset}", anchor.globalCharOffset > 20)

        // Same-layout restore lands on the exact strip and pixel offset
        val restoredSame = resolveContinuousScrollTarget(
            parsed = doc,
            paginated = continuous,
            pageMetrics = contMetrics,
            anchor = anchor,
        )
        assertEquals(targetPage, restoredSame.pageIndex)
        assertTrue(
            "Expected pixel-accurate restore near $targetOffset, got ${restoredSame.scrollOffsetPx}",
            kotlin.math.abs(restoredSame.scrollOffsetPx - targetOffset) <= 2,
        )

        // Reflowed (landscape/wider viewport) restore lands past Strip 0 on the proportional strip
        val landscapeContinuous = engine.paginate(
            doc = doc,
            viewportWidthPx = 800,
            viewportHeightPx = 480,
            formatting = defaultFormatting,
            density = density,
            scaledDensity = density,
            enableWideTableHorizontalScroll = true,
        )
        val landscapeMetrics = computeContinuousScrollPageMetrics(
            pages = landscapeContinuous.pages,
            outerVerticalMarginPx = landscapeContinuous.layoutMetrics.outerVerticalMarginPx,
            paragraphGapPx = 16,
        )
        val restoredReflow = resolveContinuousScrollTarget(
            parsed = doc,
            paginated = landscapeContinuous,
            pageMetrics = landscapeMetrics,
            anchor = anchor.copy(lineTopDeltaPx = 0),
        )
        assertTrue(
            "Reflowed mid-comic restore must not snap back to Strip 0 (got page ${restoredReflow.pageIndex})",
            restoredReflow.pageIndex > 0,
        )

        // 3. Tall animated GIF is excluded from strip slicing and keeps charLength = 1
        val tallGif = DocBlock.ImageBlock(
            src = "https://example.com/tall.gif",
            localPath = "/cache/tall.gif",
            intrinsicWidth = 357,
            intrinsicHeight = 4000,
            isAnimated = true,
        )
        assertEquals(1, tallGif.charLength())
        val gifDoc = ParsedDocument.create(
            docId = "tall_gif",
            title = "Tall GIF",
            author = null,
            blocks = listOf(tallGif),
        )
        val gifPaginated = engine.paginate(gifDoc, viewportW, viewportH, defaultFormatting, density, density)
        val gifSlices = gifPaginated.pages.flatMap { it.items }.filterIsInstance<PageSlice.ImageSlice>()
        assertEquals(1, gifSlices.size)
        assertFalse(gifSlices[0].isTallImageStrip)
        assertEquals(1, gifSlices[0].stripCount)
        assertTrue(gifSlices[0].isAnimated)
    }
}

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], application = Application::class)
class AndroidImageGutterResolverRobolectricTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun androidImageGutterResolver_detectsCleanComicGutterAndReturnsNullOnNoisyBand() {
        val w = 200
        val h = 1000
        val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        for (y in 0 until h) {
            val isGutter = y in 420..440
            for (x in 0 until w) {
                val color = if (isGutter) {
                    // Add 1px black outer panel border on left & right to exercise outlier tolerance
                    if (x == 0 || x == w - 1) Color.BLACK else Color.WHITE
                } else {
                    if ((x + y) % 4 < 2) Color.BLACK else Color.WHITE
                }
                bmp.setPixel(x, y, color)
            }
        }
        val out = ByteArrayOutputStream()
        assertTrue(bmp.compress(Bitmap.CompressFormat.PNG, 100, out))
        bmp.recycle()
        val file = File(tempFolder.root, "comic_panels.png").apply { writeBytes(out.toByteArray()) }

        val resolver = AndroidImageGutterResolver()
        val foundY = resolver.findHorizontalGutterY(
            localPath = file.absolutePath,
            intrinsicWidthPx = w,
            intrinsicHeightPx = h,
            minSrcY = 380,
            maxSrcY = 480,
            preferredSrcY = 480,
        )
        assertNotNull("Expected white comic gutter around y=420..440 to be detected", foundY)
        assertTrue("Expected gutter midpoint inside 420..440, got $foundY", foundY!! in 420..440)

        // Band completely inside noisy panel art returns null
        val noneY = resolver.findHorizontalGutterY(
            localPath = file.absolutePath,
            intrinsicWidthPx = w,
            intrinsicHeightPx = h,
            minSrcY = 500,
            maxSrcY = 650,
            preferredSrcY = 650,
        )
        assertNull(noneY)

        // Sibling fallback: deleted .sm.v2.png path resolves upgraded .v2.png sibling and maps gutter back to expected intrinsic space
        val upgradedSibling = File(tempFolder.root, "comic_upgraded.v2.png").apply { writeBytes(out.toByteArray()) }
        assertTrue(upgradedSibling.exists())
        val deletedPreviewPath = File(tempFolder.root, "comic_upgraded.sm.v2.png").absolutePath
        val siblingGutterY = resolver.findHorizontalGutterY(
            localPath = deletedPreviewPath,
            intrinsicWidthPx = 100, // half of actual 200x1000 file
            intrinsicHeightPx = 500,
            minSrcY = 190,
            maxSrcY = 240,
            preferredSrcY = 240,
        )
        assertNotNull("Expected sibling .v2.png fallback to detect gutter", siblingGutterY)
        assertTrue("Expected gutter mapped into 210..220, got $siblingGutterY", siblingGutterY!! in 210..220)
    }
}
