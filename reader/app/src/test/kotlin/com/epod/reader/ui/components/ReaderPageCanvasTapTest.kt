package com.epod.reader.ui.components

import android.content.ActivityNotFoundException
import android.content.ContextWrapper
import android.content.pm.PackageManager
import android.graphics.Typeface
import android.text.style.SuperscriptSpan
import android.text.style.UnderlineSpan
import com.epod.eink.ui.font.EInkFontWeight
import com.epod.reader.engine.layout.AndroidStaticLayoutMeasurer
import com.epod.reader.engine.model.EmbedKind
import com.epod.reader.engine.layout.FootnotePillSpan
import com.epod.reader.engine.model.ImageAltText
import com.epod.reader.engine.model.InlineBacklinkSpan
import com.epod.reader.engine.model.InlineFootnoteSpan
import com.epod.reader.engine.model.InlineLinkSpan
import com.epod.reader.engine.model.InlineStyle
import com.epod.reader.engine.model.InlineStyleSpan
import com.epod.reader.engine.layout.LinkAccentSpan
import com.epod.reader.engine.model.MeasuredParagraph
import com.epod.reader.engine.model.PageLayoutMetrics
import com.epod.reader.engine.model.PageSlice
import com.epod.reader.engine.model.RenderedPage
import com.epod.reader.engine.model.RichText
import com.epod.reader.engine.model.TextSliceRole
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

class ReaderPageCanvasTapTest {

    private class NoOpMeasuredParagraph(
        override val totalHeightPx: Int = 40,
        override val lineCount: Int = 1,
    ) : MeasuredParagraph {
        override val renderHandle: Any? = null
        override fun getLineTop(line: Int): Int = 0
        override fun getLineBottom(line: Int): Int = totalHeightPx
        override fun getLineCharStart(line: Int): Int = 0
        override fun getLineCharEnd(line: Int): Int = 20
    }

    @Test
    fun findPageLinkOrEmbedUrl_prioritizesEmbedSliceOverTextSliceAndHandlesBlockLinkUrl() {
        val embed = PageSlice.EmbedSlice(
            blockIndex = 0,
            xPx = 20,
            yPx = 20,
            widthPx = 180,
            heightPx = 100,
            kind = EmbedKind.YOUTUBE,
            url = "https://youtube.com/watch?v=abc",
            title = "Video",
            providerLabel = "YOUTUBE",
            displayUrl = "youtube.com/watch?v=abc",
            thumbnailLocalPath = null,
            thumbnailHeightPx = 0,
            titleMaxLines = 1,
            paddingPx = 8,
        )
        val blockLinkText = PageSlice.TextSlice(
            blockIndex = 1,
            xPx = 20,
            yPx = 40,
            widthPx = 200,
            heightPx = 140,
            measuredParagraph = NoOpMeasuredParagraph(),
            firstLine = 0,
            lastLine = 0,
            plainTextSlice = "Heading link",
            isHeading = true,
            links = listOf(InlineLinkSpan(start = 0, end = 7, url = "https://example.com/inline")),
            blockLinkUrl = "https://example.com/heading",
        )
        val inlineOnlyText = blockLinkText.copy(
            blockIndex = 2,
            yPx = 200,
            heightPx = 40,
            isHeading = false,
            blockLinkUrl = null,
        )

        val page = RenderedPage(
            pageIndex = 0,
            items = listOf(embed, blockLinkText, inlineOnlyText),
            startCharOffset = 0,
            endCharOffset = 30,
            contentBottomPx = 260,
            activeChapterTitle = null,
            isFinalPage = false,
        )

        // Overlap at (50, 60) prefers EmbedSlice over TextSlice
        assertEquals(
            PageTapHit.ExternalLink("https://youtube.com/watch?v=abc"),
            findPageTapHit(page, tapX = 50f, tapY = 60f, includeFootnotesAndBacklinks = false, includeTableViewer = false),
        )

        // Tap on blockLinkText below EmbedSlice hits blockLinkUrl
        assertEquals(
            PageTapHit.ExternalLink("https://example.com/heading", isArticleTitleLink = true),
            findPageTapHit(page, tapX = 50f, tapY = 150f, includeFootnotesAndBacklinks = false, includeTableViewer = false),
        )

        // Tap outside any slice returns null
        assertNull(findPageTapHit(page, tapX = 5f, tapY = 5f, includeFootnotesAndBacklinks = false, includeTableViewer = false))

        // matchLinkUrlAtOffset exercises inline link boundary matching cleanly on JVM
        assertEquals(
            "https://example.com/inline",
            AndroidStaticLayoutMeasurer.matchLinkUrlAtOffset(
                links = inlineOnlyText.links,
                lineStart = 0,
                lineEnd = 12,
                offset = 3,
                layoutX = 30f,
                horizontalAtOffset = { it * 10f },
            ),
        )
    }

    @Test
    fun tryOpenExternalUrl_rejectsUnsafeSchemesMissingHostsAndUnresolvableTargets() {
        val ctx = object : ContextWrapper(null) {
            override fun getPackageManager(): PackageManager? = null
        }

        assertFalse(tryOpenExternalUrl(ctx, ""))
        assertFalse(tryOpenExternalUrl(ctx, "   "))
        assertFalse(tryOpenExternalUrl(ctx, "javascript:alert(1)"))
        assertFalse(tryOpenExternalUrl(ctx, "file:///etc/passwd"))
        assertFalse(tryOpenExternalUrl(ctx, "content://com.epod.reader/doc"))
        assertFalse(tryOpenExternalUrl(ctx, "https:///no-host-path"))
        assertFalse(tryOpenExternalUrl(ctx, "http://"))
        // Even with valid https + host, returns false safely when packageManager cannot resolve an activity
        val resolved = runCatching { tryOpenExternalUrl(ctx, "https://example.com/article") }.getOrDefault(false)
        assertFalse(resolved)
    }

    @Test
    fun tryShareArticleUrl_rejectsUnsafeSchemesMissingHostsAndUnresolvableTargets() {
        val ctx = object : ContextWrapper(null) {
            override fun getPackageManager(): PackageManager? = null
        }

        assertFalse(tryShareArticleUrl(ctx, "Title", ""))
        assertFalse(tryShareArticleUrl(ctx, "Title", "   "))
        assertFalse(tryShareArticleUrl(ctx, "Title", "javascript:alert(1)"))
        assertFalse(tryShareArticleUrl(ctx, "Title", "file:///etc/passwd"))
        assertFalse(tryShareArticleUrl(ctx, "Title", "content://com.epod.reader/doc"))
        assertFalse(tryShareArticleUrl(ctx, "Title", "https:///no-host-path"))
        assertFalse(tryShareArticleUrl(ctx, "Title", "http://"))
        val shared = runCatching {
            tryShareArticleUrl(ctx, "Sample Article", "https://example.com/article")
        }.getOrDefault(false)
        assertFalse(shared)
    }

    @Test
    fun findPageLinkOrEmbedUrl_hitsLinkedImageSliceIgnoresPlainImageAndPrefersEmbedSlice() {
        val embed = PageSlice.EmbedSlice(
            blockIndex = 0,
            xPx = 20,
            yPx = 20,
            widthPx = 180,
            heightPx = 100,
            kind = EmbedKind.YOUTUBE,
            url = "https://youtube.com/watch?v=embed1",
            title = "Video",
            providerLabel = "YOUTUBE",
            displayUrl = "youtube.com/watch?v=embed1",
            thumbnailLocalPath = null,
            thumbnailHeightPx = 0,
            titleMaxLines = 1,
            paddingPx = 8,
        )
        val linkedImage = PageSlice.ImageSlice(
            blockIndex = 1,
            xPx = 20,
            yPx = 80,
            widthPx = 200,
            heightPx = 140,
            src = "https://img.example.com/linked.png",
            localPath = null,
            alt = "Linked",
            linkUrl = "https://example.com/photo",
        )
        val plainImage = PageSlice.ImageSlice(
            blockIndex = 2,
            xPx = 20,
            yPx = 240,
            widthPx = 200,
            heightPx = 100,
            src = "https://img.example.com/plain.png",
            localPath = null,
            alt = "Plain",
            linkUrl = null,
        )
        val page = RenderedPage(
            pageIndex = 0,
            items = listOf(embed, linkedImage, plainImage),
            startCharOffset = 0,
            endCharOffset = 20,
            contentBottomPx = 360,
            activeChapterTitle = null,
            isFinalPage = false,
        )

        // Overlap at (50, 90) prefers EmbedSlice over ImageSlice
        assertEquals(
            PageTapHit.ExternalLink("https://youtube.com/watch?v=embed1"),
            findPageTapHit(page, 50f, 90f, includeFootnotesAndBacklinks = false, includeTableViewer = false),
        )
        // Non-overlapping portion of linkedImage hits its linkUrl
        assertEquals(
            PageTapHit.ExternalLink("https://example.com/photo"),
            findPageTapHit(page, 50f, 160f, includeFootnotesAndBacklinks = false, includeTableViewer = false),
        )
        // Plain image without linkUrl returns null
        assertNull(findPageTapHit(page, 50f, 280f, includeFootnotesAndBacklinks = false, includeTableViewer = false))
    }

    @Test
    fun launchExternalHttpUrl_triesBrowsableThenRetriesWithoutCategoryAndValidatesUrls() {
        val browsableCalls = mutableListOf<String>()
        val fallbackCalls = mutableListOf<String>()

        assertTrue(
            launchExternalHttpUrl(
                rawUrl = "https://example.com/search?q=hello world|ok",
                launchBrowsable = { browsableCalls.add(it) },
                launchFallback = { fallbackCalls.add(it) },
            ),
        )
        assertEquals(1, browsableCalls.size)
        assertFalse(browsableCalls[0].contains(' '))
        assertTrue(fallbackCalls.isEmpty())

        // ActivityNotFoundException on browsable retries non-browsable fallback
        browsableCalls.clear()
        fallbackCalls.clear()
        assertTrue(
            launchExternalHttpUrl(
                rawUrl = "https://example.com/post",
                launchBrowsable = { throw ActivityNotFoundException("No browsable") },
                launchFallback = { fallbackCalls.add(it) },
            ),
        )
        assertEquals(listOf("https://example.com/post"), fallbackCalls)

        // SecurityException on browsable retries fallback
        fallbackCalls.clear()
        assertTrue(
            launchExternalHttpUrl(
                rawUrl = "http://example.com/post",
                launchBrowsable = { throw SecurityException("Denied") },
                launchFallback = { fallbackCalls.add(it) },
            ),
        )
        assertEquals(listOf("http://example.com/post"), fallbackCalls)

        // Both failing returns false
        assertFalse(
            launchExternalHttpUrl(
                rawUrl = "https://example.com/post",
                launchBrowsable = { throw ActivityNotFoundException("None") },
                launchFallback = { throw ActivityNotFoundException("Still none") },
            ),
        )

        // Unsafe / malformed URLs never invoke either launcher
        browsableCalls.clear()
        fallbackCalls.clear()
        listOf(
            "",
            "javascript:alert(1)",
            "https:///no-host-path",
            "///missing",
            "file:///etc/passwd",
        ).forEach { bad ->
            assertFalse(
                launchExternalHttpUrl(
                    rawUrl = bad,
                    launchBrowsable = { browsableCalls.add(it) },
                    launchFallback = { fallbackCalls.add(it) },
                ),
            )
        }
        assertTrue(browsableCalls.isEmpty())
        assertTrue(fallbackCalls.isEmpty())
    }

    @Test
    fun findPageLinkOrEmbedUrl_twoPassSlopPrefersExactHitAndRespectsBlockLinkHorizontalBounds() {
        val exactSlice = PageSlice.TextSlice(
            blockIndex = 0,
            xPx = 20,
            yPx = 20,
            widthPx = 200,
            heightPx = 30,
            measuredParagraph = NoOpMeasuredParagraph(),
            firstLine = 0,
            lastLine = 0,
            plainTextSlice = "Exact Heading",
            isHeading = true,
            blockLinkUrl = "https://example.com/exact",
        )
        val nearbySlice = exactSlice.copy(
            blockIndex = 1,
            yPx = 56,
            heightPx = 30,
            plainTextSlice = "Nearby Heading",
            blockLinkUrl = "https://example.com/nearby",
        )
        val page = RenderedPage(
            pageIndex = 0,
            items = listOf(nearbySlice, exactSlice),
            startCharOffset = 0,
            endCharOffset = 20,
            contentBottomPx = 100,
            activeChapterTitle = null,
            isFinalPage = false,
        )

        // Tap inside exactSlice even though nearbySlice is within verticalSlopPx (10f) -> Pass-1 exact wins
        assertEquals(
            PageTapHit.ExternalLink("https://example.com/exact", isArticleTitleLink = true),
            findPageTapHit(
                page,
                tapX = 100f,
                tapY = 48f,
                horizontalSlopPx = 12f,
                verticalSlopPx = 10f,
                includeFootnotesAndBacklinks = false,
                includeTableViewer = false,
            ),
        )

        // Tap 4px above exactSlice (tapY = 16f) misses without slop and hits in Pass-2 with verticalSlopPx = 6f
        assertNull(
            findPageTapHit(
                page,
                tapX = 100f,
                tapY = 16f,
                horizontalSlopPx = 0f,
                verticalSlopPx = 0f,
                includeFootnotesAndBacklinks = false,
                includeTableViewer = false,
            ),
        )
        assertEquals(
            PageTapHit.ExternalLink("https://example.com/exact", isArticleTitleLink = true),
            findPageTapHit(
                page,
                tapX = 100f,
                tapY = 16f,
                horizontalSlopPx = 12f,
                verticalSlopPx = 6f,
                includeFootnotesAndBacklinks = false,
                includeTableViewer = false,
            ),
        )

        // Block heading links must not bleed into horizontal outer margins even when horizontalSlopPx is non-zero
        assertNull(
            findPageTapHit(
                page,
                tapX = 12f,
                tapY = 35f,
                horizontalSlopPx = 12f,
                verticalSlopPx = 6f,
                includeFootnotesAndBacklinks = false,
                includeTableViewer = false,
            ),
        )
    }

    @Test
    fun resolvePaginatedReaderTapDecision_eInkLinkActionSheetSupportsBrowserlessDevicesAndPreservesTitleTaps() {
        val page1TitleSlice = PageSlice.TextSlice(
            blockIndex = 0,
            xPx = 24,
            yPx = 20,
            widthPx = 432,
            heightPx = 48,
            measuredParagraph = NoOpMeasuredParagraph(totalHeightPx = 48),
            firstLine = 0,
            lastLine = 0,
            plainTextSlice = "Article Title",
            isHeading = true,
            blockLinkUrl = "https://example.com/article-title",
        )
        val linkedImage = PageSlice.ImageSlice(
            blockIndex = 1,
            xPx = 24,
            yPx = 100,
            widthPx = 200,
            heightPx = 100,
            src = "https://img.example.com/pic.png",
            localPath = null,
            alt = "Pic",
            linkUrl = "https://example.com/photo",
        )
        val embed = PageSlice.EmbedSlice(
            blockIndex = 2,
            xPx = 24,
            yPx = 240,
            widthPx = 200,
            heightPx = 100,
            kind = EmbedKind.YOUTUBE,
            url = "https://youtube.com/watch?v=xyz",
            title = "Talk",
            providerLabel = "YOUTUBE",
            displayUrl = "youtube.com/watch?v=xyz",
            thumbnailLocalPath = null,
            thumbnailHeightPx = 0,
            titleMaxLines = 1,
            paddingPx = 8,
        )
        val page = RenderedPage(
            pageIndex = 0,
            items = listOf(page1TitleSlice, linkedImage, embed),
            startCharOffset = 0,
            endCharOffset = 40,
            contentBottomPx = 360,
            activeChapterTitle = null,
            isFinalPage = false,
        )
        val metrics = PageLayoutMetrics(
            dualPane = false,
            outerHorizontalMarginPx = 24,
            outerVerticalMarginPx = 24,
            centerGutterPx = 0,
            paneWidthPx = 432,
        )

        // Inline link match on a line carries isBlockLink = false
        val inlineMatch = AndroidStaticLayoutMeasurer.findClosestLinkMatchOnLine(
            links = listOf(InlineLinkSpan(start = 0, end = 6, url = "https://example.com/inline")),
            lineStart = 0,
            lineEnd = 10,
            layoutX = 25f,
            verticalDistPx = 0f,
            horizontalSlopPx = 8f,
            horizontalAtOffset = { it * 10f },
        )
        assertEquals("https://example.com/inline", inlineMatch?.url)
        assertFalse(inlineMatch?.isBlockLink ?: true)

        // Linked image and embed hit with isArticleTitleLink = false even when canOpenExternalUrls = false
        val imageHit = findPageLinkOrEmbedHit(page, tapX = 100f, tapY = 140f)
        assertEquals("https://example.com/photo", imageHit?.url)
        assertFalse(imageHit?.isArticleTitleLink ?: true)

        val imageDecisionNoBrowser = resolvePaginatedReaderTapDecision(
            tapX = 100f,
            tapY = 140f,
            viewportWidthPx = 480,
            metrics = metrics,
            leftPage = page,
            rightPage = null,
            showOverlay = false,
            canOpenExternalUrls = false,
            allowLinkActionSheetWithoutBrowser = true,
        )
        assertEquals(ReaderTapAction.OPEN_LINK_OR_EMBED, imageDecisionNoBrowser.action)
        assertEquals("https://example.com/photo", imageDecisionNoBrowser.hitUrl)
        assertFalse(imageDecisionNoBrowser.isArticleTitleLink)

        val embedDecisionNoBrowser = resolvePaginatedReaderTapDecision(
            tapX = 100f,
            tapY = 280f,
            viewportWidthPx = 480,
            metrics = metrics,
            leftPage = page,
            rightPage = null,
            showOverlay = false,
            canOpenExternalUrls = false,
            allowLinkActionSheetWithoutBrowser = true,
        )
        assertEquals(ReaderTapAction.OPEN_LINK_OR_EMBED, embedDecisionNoBrowser.action)
        assertEquals("https://youtube.com/watch?v=xyz", embedDecisionNoBrowser.hitUrl)
        assertFalse(embedDecisionNoBrowser.isArticleTitleLink)

        // Page-1 article title returns isArticleTitleLink = true when browser exists, and falls through to tap zone when not
        val titleHit = findPageLinkOrEmbedHit(page, tapX = 200f, tapY = 40f)
        assertEquals("https://example.com/article-title", titleHit?.url)
        assertTrue(titleHit?.isArticleTitleLink == true)

        val titleDecisionWithBrowser = resolvePaginatedReaderTapDecision(
            tapX = 200f,
            tapY = 40f,
            viewportWidthPx = 480,
            metrics = metrics,
            leftPage = page,
            rightPage = null,
            showOverlay = false,
            canOpenExternalUrls = true,
            allowLinkActionSheetWithoutBrowser = true,
        )
        assertEquals(ReaderTapAction.OPEN_LINK_OR_EMBED, titleDecisionWithBrowser.action)
        assertEquals("https://example.com/article-title", titleDecisionWithBrowser.hitUrl)
        assertTrue(titleDecisionWithBrowser.isArticleTitleLink)

        val titleDecisionNoBrowser = resolvePaginatedReaderTapDecision(
            tapX = 200f,
            tapY = 40f,
            viewportWidthPx = 480,
            metrics = metrics,
            leftPage = page,
            rightPage = null,
            showOverlay = false,
            canOpenExternalUrls = false,
            allowLinkActionSheetWithoutBrowser = true,
        )
        assertEquals(ReaderTapAction.TOGGLE_OVERLAY, titleDecisionNoBrowser.action)
        assertNull(titleDecisionNoBrowser.hitUrl)

        // showLinkActionSheet = true suppresses link hits and tap-zone page turns
        listOf(20f, 100f, 460f).forEach { tapX ->
            val sheetOpenDecision = resolvePaginatedReaderTapDecision(
                tapX = tapX,
                tapY = 140f,
                viewportWidthPx = 480,
                metrics = metrics,
                leftPage = page,
                rightPage = null,
                showOverlay = false,
                canOpenExternalUrls = true,
                showLinkActionSheet = true,
                allowLinkActionSheetWithoutBrowser = true,
            )
            assertEquals(ReaderTapAction.TOGGLE_OVERLAY, sheetOpenDecision.action)
            assertNull(sheetOpenDecision.hitUrl)
        }
    }

    @Test
    fun resolvePaginatedReaderTapDecision_dualPaneRoutesLinksAndTitleFallthroughPerPane() {
        val leftTitleSlice = PageSlice.TextSlice(
            blockIndex = 0,
            xPx = 0,
            yPx = 20,
            widthPx = 280,
            heightPx = 48,
            measuredParagraph = NoOpMeasuredParagraph(totalHeightPx = 48),
            firstLine = 0,
            lastLine = 0,
            plainTextSlice = "Article Title",
            isHeading = true,
            blockLinkUrl = "https://example.com/article",
        )
        val rightContentLinkImage = PageSlice.ImageSlice(
            blockIndex = 1,
            xPx = 40,
            yPx = 100,
            widthPx = 200,
            heightPx = 100,
            src = "https://img.example.com/right.png",
            localPath = null,
            alt = "Right Pic",
            linkUrl = "https://example.com/right-photo",
        )
        val leftPage = RenderedPage(
            pageIndex = 0,
            items = listOf(leftTitleSlice),
            startCharOffset = 0,
            endCharOffset = 20,
            contentBottomPx = 80,
            activeChapterTitle = null,
            isFinalPage = false,
        )
        val rightPage = RenderedPage(
            pageIndex = 1,
            items = listOf(rightContentLinkImage),
            startCharOffset = 20,
            endCharOffset = 40,
            contentBottomPx = 220,
            activeChapterTitle = null,
            isFinalPage = false,
        )
        val metrics = PageLayoutMetrics(
            dualPane = true,
            outerHorizontalMarginPx = 40,
            outerVerticalMarginPx = 24,
            centerGutterPx = 40,
            paneWidthPx = 440,
        )
        val viewportWidthPx = 1000 // left [40..480], gutter (480..520), right [520..960]

        // 1. Right-pane content link opens action sheet even without a browser (isArticleTitleLink = false)
        val rightLinkDecision = resolvePaginatedReaderTapDecision(
            tapX = 600f,
            tapY = 140f,
            viewportWidthPx = viewportWidthPx,
            metrics = metrics,
            leftPage = leftPage,
            rightPage = rightPage,
            showOverlay = false,
            canOpenExternalUrls = false,
            allowLinkActionSheetWithoutBrowser = true,
        )
        assertEquals(ReaderTapAction.OPEN_LINK_OR_EMBED, rightLinkDecision.action)
        assertEquals("https://example.com/right-photo", rightLinkDecision.hitUrl)
        assertFalse(rightLinkDecision.isArticleTitleLink)

        // 2. Left-pane article header title on left third falls through to PREV_PAGE without browser,
        //    and opens externally with isArticleTitleLink = true when browser exists
        val leftTitleNoBrowser = resolvePaginatedReaderTapDecision(
            tapX = 120f,
            tapY = 40f,
            viewportWidthPx = viewportWidthPx,
            metrics = metrics,
            leftPage = leftPage,
            rightPage = rightPage,
            showOverlay = false,
            canOpenExternalUrls = false,
            allowLinkActionSheetWithoutBrowser = true,
        )
        assertEquals(ReaderTapAction.PREV_PAGE, leftTitleNoBrowser.action)
        assertNull(leftTitleNoBrowser.hitUrl)

        val leftTitleWithBrowser = resolvePaginatedReaderTapDecision(
            tapX = 120f,
            tapY = 40f,
            viewportWidthPx = viewportWidthPx,
            metrics = metrics,
            leftPage = leftPage,
            rightPage = rightPage,
            showOverlay = false,
            canOpenExternalUrls = true,
            allowLinkActionSheetWithoutBrowser = true,
        )
        assertEquals(ReaderTapAction.OPEN_LINK_OR_EMBED, leftTitleWithBrowser.action)
        assertEquals("https://example.com/article", leftTitleWithBrowser.hitUrl)
        assertTrue(leftTitleWithBrowser.isArticleTitleLink)

        // 3. While link action sheet is open, tapping either pane suppresses links/page turns -> TOGGLE_OVERLAY
        listOf(120f to 40f, 600f to 140f, 950f to 300f).forEach { (tapX, tapY) ->
            val sheetOpenDecision = resolvePaginatedReaderTapDecision(
                tapX = tapX,
                tapY = tapY,
                viewportWidthPx = viewportWidthPx,
                metrics = metrics,
                leftPage = leftPage,
                rightPage = rightPage,
                showOverlay = false,
                canOpenExternalUrls = true,
                showLinkActionSheet = true,
                allowLinkActionSheetWithoutBrowser = true,
            )
            assertEquals(ReaderTapAction.TOGGLE_OVERLAY, sheetOpenDecision.action)
            assertNull(sheetOpenDecision.hitUrl)
        }
    }

    @Test
    fun findPageLinkOrEmbedHit_socialEmbedRoutesInlineBodyLinksAndFallsBackToCardUrl() {
        val line0Text = "Read https://example.com/post now\n"
        val line1Text = "Second line text"
        val fullText = line0Text + line1Text
        val linkStart = line0Text.indexOf("https://")
        val linkEnd = line0Text.indexOf(" now")
        val inlineUrl = "https://example.com/post"
        val cardUrl = "https://x.com/reader/status/12345"

        val fakeBodyLayout = object : AndroidStaticLayoutMeasurer.LinkHitLayout {
            override val textLength: Int = fullText.length
            override fun getLineForVertical(vertical: Int): Int = if (vertical < 20) 0 else 1
            override fun getLineTop(line: Int): Int = line * 20
            override fun getLineBottom(line: Int): Int = (line + 1) * 20
            override fun getLineLeft(line: Int): Float = 0f
            override fun getLineRight(line: Int): Float =
                (if (line == 0) line0Text.length - 1 else line1Text.length) * 10f
            override fun getLineStart(line: Int): Int = if (line == 0) 0 else line0Text.length
            override fun getLineEnd(line: Int): Int = if (line == 0) line0Text.length else fullText.length
            override fun charAt(index: Int): Char = fullText[index]
            override fun getLineForOffset(offset: Int): Int = if (offset < line0Text.length) 0 else 1
            override fun getParagraphDirection(line: Int): Int = 1
            override fun getPrimaryHorizontal(offset: Int): Float {
                val rel = offset - getLineStart(getLineForOffset(offset))
                return rel * 10f
            }
        }
        val measuredBody = object : MeasuredParagraph {
            override val lineCount: Int = 2
            override val totalHeightPx: Int = 40
            override val renderHandle: Any = fakeBodyLayout
            override fun getLineTop(line: Int): Int = line * 20
            override fun getLineBottom(line: Int): Int = (line + 1) * 20
            override fun getLineCharStart(line: Int): Int = fakeBodyLayout.getLineStart(line)
            override fun getLineCharEnd(line: Int): Int = fakeBodyLayout.getLineEnd(line)
        }

        // Card bounds: x=[20..360], y=[40..150], padding=10 -> inner x=[30..350]
        // bodyTopOffsetPx = 30 -> body y=[70..110], header y=[50..70), footer y=[116..140]
        val socialEmbed = PageSlice.EmbedSlice(
            blockIndex = 0,
            xPx = 20,
            yPx = 40,
            widthPx = 340,
            heightPx = 110,
            kind = EmbedKind.TWITTER,
            url = cardUrl,
            title = null,
            providerLabel = "X",
            displayUrl = "x.com/reader/status/12345",
            thumbnailLocalPath = null,
            thumbnailHeightPx = 0,
            titleMaxLines = 0,
            paddingPx = 10,
            authorLabel = "@reader",
            footerMeta = "Nov 14, 2024",
            measuredBody = measuredBody,
            bodyFirstLine = 0,
            bodyLastLine = 1,
            bodyTopOffsetPx = 30,
            bodyHeightPx = 40,
            bodyPlainText = fullText,
            bodyLinks = listOf(InlineLinkSpan(start = linkStart, end = linkEnd, url = inlineUrl)),
        )
        val page = RenderedPage(
            pageIndex = 0,
            items = listOf(socialEmbed),
            startCharOffset = 0,
            endCharOffset = fullText.length,
            contentBottomPx = 150,
            activeChapterTitle = null,
            isFinalPage = false,
        )

        // 1. Tap on inline link inside measuredBody (innerLeft = 30, link x = [30 + 50 .. 30 + 290], line 0 y = [70..90])
        val inlineHit = findPageLinkOrEmbedHit(page, tapX = 120f, tapY = 80f)
        assertEquals(inlineUrl, inlineHit?.url)
        assertFalse(inlineHit?.isArticleTitleLink ?: true)

        // 2. Tap on non-link text on line 0 ("Read " -> x = [30..70], tap at 45) falls back to cardUrl
        val plainLine0Hit = findPageLinkOrEmbedHit(page, tapX = 45f, tapY = 80f)
        assertEquals(cardUrl, plainLine0Hit?.url)
        assertFalse(plainLine0Hit?.isArticleTitleLink ?: true)

        // 3. Tap on non-link text on line 1 (y = 100) falls back to cardUrl
        val plainLine1Hit = findPageLinkOrEmbedHit(page, tapX = 80f, tapY = 100f)
        assertEquals(cardUrl, plainLine1Hit?.url)
        assertFalse(plainLine1Hit?.isArticleTitleLink ?: true)

        // 4. Tap on card header (y = 56), footer (y = 130), and padding (x = 24) fall back to cardUrl
        listOf(100f to 56f, 100f to 130f, 24f to 80f).forEach { (tapX, tapY) ->
            val cardHit = findPageLinkOrEmbedHit(page, tapX = tapX, tapY = tapY)
            assertEquals(cardUrl, cardHit?.url)
            assertFalse(cardHit?.isArticleTitleLink ?: true)
        }

        // 5. Tap outside EmbedSlice returns null
        assertNull(findPageLinkOrEmbedHit(page, tapX = 10f, tapY = 80f))
    }

    @Test
    fun resolveTextSliceColorArgb_keepsBlockquoteInDefaultInkAndDimsMetaAndCaption() {
        val inkArgb = 0xFF141413.toInt()
        val secondaryInkArgb = 0xFF595754.toInt()

        assertEquals(inkArgb, resolveTextSliceColorArgb(TextSliceRole.BODY, inkArgb, secondaryInkArgb))
        assertEquals(inkArgb, resolveTextSliceColorArgb(TextSliceRole.HEADING, inkArgb, secondaryInkArgb))
        assertEquals(inkArgb, resolveTextSliceColorArgb(TextSliceRole.BLOCKQUOTE, inkArgb, secondaryInkArgb))
        assertEquals(inkArgb, resolveTextSliceColorArgb(TextSliceRole.CODE_BLOCK, inkArgb, secondaryInkArgb))
        assertEquals(secondaryInkArgb, resolveTextSliceColorArgb(TextSliceRole.META, inkArgb, secondaryInkArgb))
        assertEquals(secondaryInkArgb, resolveTextSliceColorArgb(TextSliceRole.CAPTION, inkArgb, secondaryInkArgb))
    }

    private fun fakeSingleLineLayout(text: String, charWidthPx: Float = 10f): Pair<AndroidStaticLayoutMeasurer.LinkHitLayout, MeasuredParagraph> {
        val hitLayout = object : AndroidStaticLayoutMeasurer.LinkHitLayout {
            override val textLength: Int = text.length
            override fun getLineForVertical(vertical: Int): Int = 0
            override fun getLineTop(line: Int): Int = 0
            override fun getLineBottom(line: Int): Int = 24
            override fun getLineLeft(line: Int): Float = 0f
            override fun getLineRight(line: Int): Float = text.length * charWidthPx
            override fun getLineStart(line: Int): Int = 0
            override fun getLineEnd(line: Int): Int = text.length
            override fun charAt(index: Int): Char = text[index]
            override fun getLineForOffset(offset: Int): Int = 0
            override fun getParagraphDirection(line: Int): Int = 1
            override fun getPrimaryHorizontal(offset: Int): Float = offset * charWidthPx
        }
        val mp = object : MeasuredParagraph {
            override val lineCount: Int = 1
            override val totalHeightPx: Int = 24
            override val renderHandle: Any = hitLayout
            override fun getLineTop(line: Int): Int = 0
            override fun getLineBottom(line: Int): Int = 24
            override fun getLineCharStart(line: Int): Int = 0
            override fun getLineCharEnd(line: Int): Int = text.length
        }
        return hitLayout to mp
    }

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
