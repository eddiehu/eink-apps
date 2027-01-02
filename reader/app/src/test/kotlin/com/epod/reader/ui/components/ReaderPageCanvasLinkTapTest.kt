package com.epod.reader.ui.components

import android.content.ActivityNotFoundException
import android.content.ContextWrapper
import android.content.pm.PackageManager
import com.epod.reader.engine.layout.AndroidStaticLayoutMeasurer
import com.epod.reader.engine.model.EmbedKind
import com.epod.reader.engine.model.InlineLinkSpan
import com.epod.reader.engine.model.MeasuredParagraph
import com.epod.reader.engine.model.PageLayoutMetrics
import com.epod.reader.engine.model.PageSlice
import com.epod.reader.engine.model.RenderedPage
import com.epod.reader.engine.model.TextSliceRole
import com.epod.reader.ui.screens.ReaderTapAction
import com.epod.reader.ui.screens.resolvePaginatedReaderTapDecision
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ReaderPageCanvasLinkTapTest {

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

}
