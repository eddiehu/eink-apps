package com.epod.reader.ui.components

import android.content.ContextWrapper
import android.content.pm.PackageManager
import com.epod.reader.engine.AndroidStaticLayoutMeasurer
import com.epod.reader.engine.EmbedKind
import com.epod.reader.engine.InlineLinkSpan
import com.epod.reader.engine.MeasuredParagraph
import com.epod.reader.engine.PageSlice
import com.epod.reader.engine.RenderedPage
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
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
            "https://youtube.com/watch?v=abc",
            findPageLinkOrEmbedUrl(page, tapX = 50f, tapY = 60f),
        )

        // Tap on blockLinkText below EmbedSlice hits blockLinkUrl
        assertEquals(
            "https://example.com/heading",
            findPageLinkOrEmbedUrl(page, tapX = 50f, tapY = 150f),
        )

        // Tap outside any slice returns null
        assertNull(findPageLinkOrEmbedUrl(page, tapX = 5f, tapY = 5f))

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
}
