package com.epod.reader.engine

import com.epod.eink.artwork.ImageHeaderSniffer
import com.epod.reader.backends.api.RangeBytesResult
import com.epod.reader.backends.common.resolveExternalHttpUrl
import com.epod.reader.backends.model.AccountId
import com.epod.reader.backends.model.BackendException
import com.epod.reader.backends.model.TabSlot
import com.epod.reader.data.content.ResolvedTabBackend
import com.epod.reader.testutil.DeterministicTestMeasurer
import com.epod.reader.testutil.FakeAssetDownloader
import com.epod.reader.testutil.FakeFeedBackend
import com.epod.reader.testutil.FakeLaterBackend
import com.epod.reader.testutil.InMemoryAccountStore
import com.epod.reader.testutil.ReaderTestFixtures
import com.epod.reader.testutil.testNormalizedDocument
import java.io.File
import java.io.IOException
import java.nio.charset.StandardCharsets
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlinx.coroutines.async
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import com.epod.reader.engine.html.GifFirstFrameExtractor
import com.epod.reader.engine.html.HtmlBlockParser
import com.epod.reader.engine.html.ResolvedImageAsset
import com.epod.reader.engine.layout.PageLayoutEngine
import com.epod.reader.engine.model.DocBlock
import com.epod.reader.engine.model.EmbedKind
import com.epod.reader.engine.model.ImageAltText
import com.epod.reader.engine.model.InlineLinkSpan
import com.epod.reader.engine.model.InlineStyle
import com.epod.reader.engine.model.PageSlice
import com.epod.reader.engine.model.ParsedDocument
import com.epod.reader.engine.model.ReaderFormatting
import com.epod.reader.engine.model.resolveImageAltDisplay


class HtmlInlineAndMediaParserTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun htmlBlockParser_flowsEmojiGlyphImagesInlineAndKeepsFigureImagesAsBlocks() {
        val html = """
            <p>Listening Tour<img class="wp-smiley emoji" src="https://s.w.org/images/core/emoji/15.0.3/72x72/2122.png" alt="™" style="height: 1em"> continues
            with <img src="https://cdn.example.com/twemoji/1f642.svg" alt="🙂"> smiles.</p>
            <p>Badge <img src="https://cdn.example.com/badge.png" width="16" height="16"> here.</p>
            <p>Before</p><img src="https://cdn.example.com/emoji/chart.png" width="800" height="600" alt="™">
            <figure><img src="https://cdn.example.com/photo.jpg" alt="A photo"></figure>
        """.trimIndent()

        val blocks = HtmlBlockParser.parseBlocks(html).blocks

        val first = blocks[0] as DocBlock.Paragraph
        assertEquals("Listening Tour™ continues with 🙂 smiles.", first.text.plainText)

        // No-alt tiny icon inside a text run is flagged as an inline glyph (sized ~1em by layout).
        val badge = blocks.filterIsInstance<DocBlock.ImageBlock>().first { it.src.endsWith("badge.png") }
        assertTrue(badge.isInlineGlyph)

        // Large declared dimensions always win: stays a normal full-width block image.
        val chart = blocks.filterIsInstance<DocBlock.ImageBlock>().first { it.src.endsWith("chart.png") }
        assertFalse(chart.isInlineGlyph)
        val photo = blocks.filterIsInstance<DocBlock.ImageBlock>().first { it.src.endsWith("photo.jpg") }
        assertFalse(photo.isInlineGlyph)
        assertEquals("A photo", photo.alt)
    }

    @Test
    fun gifFirstFrameExtractor_slices12MbMultiFrameStreamInUnder2KbAndDetectsSingleFrameAndWebp() {
        var bytesReadFrom12MbStream = 0L
        val raw12MbStream = ReaderTestFixtures.openLargeMultiFrameGifStream(
            width = 600,
            height = 338,
            trailingBytes = 12L * 1024L * 1024L,
        )
        val countingStream = object : java.io.InputStream() {
            override fun read(): Int {
                val b = raw12MbStream.read()
                if (b >= 0) bytesReadFrom12MbStream++
                return b
            }

            override fun read(b: ByteArray, off: Int, len: Int): Int {
                val n = raw12MbStream.read(b, off, len)
                if (n > 0) bytesReadFrom12MbStream += n
                return n
            }
        }

        val extracted = GifFirstFrameExtractor.extractFirstFrameOrBoundedBytes(countingStream)
        assertNotNull(extracted)
        assertTrue("Multi-frame GIF must report isAnimated = true", extracted!!.isAnimated)
        assertTrue(
            "Must stop reading immediately after Frame 0 (< 2 KB read from 12 MB stream, actual=$bytesReadFrom12MbStream)",
            bytesReadFrom12MbStream in 30L..2_048L,
        )
        assertEquals(0x3B.toByte(), extracted.firstFrameBytes.last())
        assertEquals(600 to 338, ImageHeaderSniffer.sniffBytes(extracted.firstFrameBytes))
        assertFalse(
            "Extracted single-frame slice must no longer be multi-frame animated",
            GifFirstFrameExtractor.isAnimatedBytes(extracted.firstFrameBytes),
        )

        // Single-frame GIF89a sets isAnimated = false
        val singleFrameGif = ReaderTestFixtures.makeValidGif89a(width = 320, height = 180, frameCount = 1)
        val singleExtracted = GifFirstFrameExtractor.extractFirstFrameOrBoundedBytes(singleFrameGif.inputStream())
        assertNotNull(singleExtracted)
        assertFalse(singleExtracted!!.isAnimated)
        assertFalse(GifFirstFrameExtractor.isAnimatedBytes(singleFrameGif))
        assertEquals(320 to 180, ImageHeaderSniffer.sniffBytes(singleExtracted.firstFrameBytes))

        // Animated WebP (VP8X 0x02) vs static WebP (VP8X 0x00)
        val animWebp = ReaderTestFixtures.makeValidWebpVp8x(width = 480, height = 270, animated = true)
        val staticWebp = ReaderTestFixtures.makeValidWebpVp8x(width = 480, height = 270, animated = false)
        val animWebpExtracted = GifFirstFrameExtractor.extractFirstFrameOrBoundedBytes(animWebp.inputStream())
        val staticWebpExtracted = GifFirstFrameExtractor.extractFirstFrameOrBoundedBytes(staticWebp.inputStream())
        assertTrue(animWebpExtracted!!.isAnimated)
        assertTrue(GifFirstFrameExtractor.isAnimatedBytes(animWebp))
        assertFalse(staticWebpExtracted!!.isAnimated)
        assertFalse(GifFirstFrameExtractor.isAnimatedBytes(staticWebp))

        // Truncated/empty GIF streams fail closed cleanly
        assertNull(GifFirstFrameExtractor.extractFirstFrameOrBoundedBytes(ByteArray(0).inputStream()))
        assertNull(
            GifFirstFrameExtractor.extractFirstFrameOrBoundedBytes(
                "GIF89a\u0010\u0000\u0010\u0000\u0000\u0000\u0000;".toByteArray(StandardCharsets.ISO_8859_1).inputStream(),
            ),
        )
    }

    @Test
    fun htmlBlockParser_resolvesSubstackWrappedGifLazy1x1SpacersSrcsetAndVideoPoster() {
        val substackGifUrl =
            "https://substackcdn.com/image/fetch/w_1456,c_limit,f_auto/https%3A%2F%2Fsubstack-post-media.s3.amazonaws.com%2Fpublic%2Fimages%2Fclip_600x338.gif"
        val substackGifSmall =
            "https://substackcdn.com/image/fetch/w_424,c_limit,f_auto/https%3A%2F%2Fsubstack-post-media.s3.amazonaws.com%2Fpublic%2Fimages%2Fsrcset_clip.gif"
        val substackGifMid =
            "https://substackcdn.com/image/fetch/w_848,c_limit,f_auto/https%3A%2F%2Fsubstack-post-media.s3.amazonaws.com%2Fpublic%2Fimages%2Fsrcset_clip.gif"
        val substackGifLarge =
            "https://substackcdn.com/image/fetch/w_1456,c_limit,f_auto/https%3A%2F%2Fsubstack-post-media.s3.amazonaws.com%2Fpublic%2Fimages%2Fsrcset_clip.gif"
        val userLoweGifUrl =
            "https://substackcdn.com/image/fetch/\$s_!He7O!,f_auto,q_auto:good,fl_progressive:steep/https%3A%2F%2Fsubstack-post-media.s3.amazonaws.com%2Fpublic%2Fimages%2Fa6cd92bc-c2f1-478b-8994-c656822d9b22_550x367.gif"
        val rawLoweS3GifUrl =
            "https://substack-post-media.s3.amazonaws.com/public/images/a6cd92bc-c2f1-478b-8994-c656822d9b22_550x367.gif"

        assertTrue(GifFirstFrameExtractor.isLikelyAnimatedUrl(substackGifUrl))
        assertTrue(GifFirstFrameExtractor.isLikelyAnimatedUrl(userLoweGifUrl))
        assertTrue(GifFirstFrameExtractor.isLikelyAnimatedUrl("https://cdn.example.com/anim.GIF?v=1#top"))
        assertTrue(GifFirstFrameExtractor.isLikelyAnimatedUrl("https://media.example.com/render?id=9&format=gif"))
        assertTrue(GifFirstFrameExtractor.isLikelyAnimatedUrl("https://proxy.example.com/img?url=https%3A%2F%2Fs3.example.com%2Fclip.gif%3Fw%3D400"))
        assertTrue(GifFirstFrameExtractor.isLikelyAnimatedUrl("https://cdn.example.com/render?fm=gif&q=80"))
        assertFalse(GifFirstFrameExtractor.isLikelyAnimatedUrl("https://substackcdn.com/image/fetch/f_auto/https%3A%2F%2Fs3.example.com%2Fstill.png"))

        val substackCandidates = GifFirstFrameExtractor.buildAnimatedMediaCandidateUrls(userLoweGifUrl)
        assertEquals(
            listOf(
                "https://substackcdn.com/image/fetch/\$s_!He7O!,f_webp,q_auto:good,fl_lossy/https%3A%2F%2Fsubstack-post-media.s3.amazonaws.com%2Fpublic%2Fimages%2Fa6cd92bc-c2f1-478b-8994-c656822d9b22_550x367.gif",
                userLoweGifUrl,
                rawLoweS3GifUrl,
            ),
            substackCandidates,
        )

        // Static Readwise img[src] paired with Substack animated <a href> prioritizes animated candidates;
        // non-animated <a href> is never added.
        val readwiseStaticSrc = "https://readwise-assets.s3.amazonaws.com/media/uploaded_book_covers/still_thumb.jpg"
        assertEquals(
            substackCandidates + readwiseStaticSrc,
            GifFirstFrameExtractor.buildAnimatedMediaCandidateUrls(
                src = readwiseStaticSrc,
                fallbackAnimatedUrl = userLoweGifUrl,
            ),
        )
        assertEquals(
            listOf(readwiseStaticSrc),
            GifFirstFrameExtractor.buildAnimatedMediaCandidateUrls(
                src = readwiseStaticSrc,
                fallbackAnimatedUrl = "https://zachlowe.substack.com/p/some-post",
            ),
        )

        // Non-HTTPS or userinfo inner URLs on substackcdn are never unwrapped
        val unsafeUserinfoSubstack =
            "https://substackcdn.com/image/fetch/f_auto/https%3A%2F%2Fuser%3Apass%40evil.example.com%2Fclip.gif"
        assertEquals(listOf(unsafeUserinfoSubstack), GifFirstFrameExtractor.buildAnimatedMediaCandidateUrls(unsafeUserinfoSubstack))
        val httpInnerSubstack =
            "https://substackcdn.com/image/fetch/f_auto/http%3A%2F%2Finsecure.example.com%2Fclip.gif"
        assertEquals(listOf(httpInnerSubstack), GifFirstFrameExtractor.buildAnimatedMediaCandidateUrls(httpInnerSubstack))

        val html = """
            <html><body>
              <p>Lead paragraph.</p>
              <img src="$substackGifUrl" width="600" height="338" alt="Substack demo"/>
              <img src="data:image/gif;base64,R0lGODlhAQABAIAAAP///wAAACH5BAEAAAAALAAAAAABAAEAAAICRAEAOw=="
                   data-src="https://cdn.example.com/lazy-diagram.gif" alt="Lazy GIF"/>
              <img src="data:image/png;base64,iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAYAAAAfFcSJAAAADUlEQVR42mNk+M9QDwADhgGAWjR9awAAAABJRU5ErkJggg=="
                   srcset="$substackGifSmall 424w, $substackGifMid 848w, $substackGifLarge 1456w" alt="Srcset GIF"/>
              <img srcset="https://cdn.example.com/sub_320.png 320w, https://cdn.example.com/sub_640.png 640w" alt="Sub720"/>
              <img srcset="https://cdn.example.com/dpr_1x.png 1x, https://cdn.example.com/dpr_2x.png 2x" alt="Density"/>
              <video poster="https://cdn.example.com/video-poster.jpg" width="640" height="360" title="Clip preview">
                <source src="https://cdn.example.com/video.mp4" type="video/mp4"/>
              </video>
              <figure><a href="$userLoweGifUrl"><img src="$readwiseStaticSrc" width="550" height="367"/></a></figure>
              <table><tr><td><a href="$userLoweGifUrl"><img src="$readwiseStaticSrc" width="550" height="367"/></a></td></tr></table>
              <p>Closing paragraph.</p>
            </body></html>
        """.trimIndent()

        val parsed = HtmlBlockParser.parseBlocks(html) { src ->
            if (src == readwiseStaticSrc) {
                ResolvedImageAsset(
                    resolvedSrc = src,
                    localPath = "/cache/static_thumb.color.png",
                    intrinsicWidth = 550,
                    intrinsicHeight = 367,
                    isAnimated = false,
                )
            } else {
                null
            }
        }
        val images = parsed.blocks.filterIsInstance<DocBlock.ImageBlock>()
        assertEquals(8, images.size)

        assertEquals(substackGifUrl, images[0].src)
        assertTrue(images[0].isAnimated)
        assertEquals(600, images[0].intrinsicWidth)
        assertEquals(338, images[0].intrinsicHeight)

        assertEquals("https://cdn.example.com/lazy-diagram.gif", images[1].src)
        assertTrue(images[1].isAnimated)
        assertEquals("Lazy GIF", images[1].alt)

        // Smallest >= 720w candidate (848w) chosen over 1456w and 424w
        assertEquals(substackGifMid, images[2].src)
        assertTrue(images[2].isAnimated)
        assertEquals("Srcset GIF", images[2].alt)

        // All < 720w falls back to largest width candidate (640w)
        assertEquals("https://cdn.example.com/sub_640.png", images[3].src)
        // Density-only srcset picks highest x descriptor (2x)
        assertEquals("https://cdn.example.com/dpr_2x.png", images[4].src)

        assertEquals("https://cdn.example.com/video-poster.jpg", images[5].src)
        assertFalse(images[5].isAnimated)
        assertEquals(640, images[5].intrinsicWidth)
        assertEquals(360, images[5].intrinsicHeight)
        assertEquals("Clip preview", images[5].alt)

        // Both top-level <figure><a href="...gif"><img src="static"/></a></figure> and layout-table
        // unwrapped equivalent keep isAnimated=true and linkUrl even when cached first-frame is static
        for (linkedIdx in listOf(6, 7)) {
            assertEquals(readwiseStaticSrc, images[linkedIdx].src)
            assertEquals("/cache/static_thumb.color.png", images[linkedIdx].localPath)
            assertEquals(userLoweGifUrl, images[linkedIdx].linkUrl)
            assertTrue("Expected image[$linkedIdx] to be marked animated via <a href>", images[linkedIdx].isAnimated)
        }
    }

    @Test
    fun htmlBlockParser_emitsEmbedCardsForIframesVideoAudioAndSubstackWrappersWithoutDuplicates() {
        val ytId = "dQw4w9WgXcQ"
        val iframeHtml = """
            <p>Before the embed.</p>
            <iframe src="https://www.youtube-nocookie.com/embed/$ytId?rel=0&amp;autoplay=0" width="560" height="315"
                    title="A &amp; B talk">Your browser does not support iframes. <p>Fallback para</p></iframe>
            <p>After the embed.</p>
            <iframe src="javascript:alert(1)"></iframe>
            <iframe src="https://ads.example.com/px" width="1" height="1"></iframe>
            <iframe data-src="//player.vimeo.com/video/76979871"></iframe>
        """.trimIndent()
        val resolvedThumbs = ArrayList<String>()
        val parsed = HtmlBlockParser.parseBlocks(iframeHtml) { src ->
            resolvedThumbs.add(src)
            if (src == "https://i.ytimg.com/vi/$ytId/hqdefault.jpg") {
                ResolvedImageAsset(resolvedSrc = src, localPath = "/cache/yt.v2.png", intrinsicWidth = 480, intrinsicHeight = 360)
            } else {
                null
            }
        }
        val blocks = parsed.blocks
        assertEquals(4, blocks.size)
        assertEquals("Before the embed.", (blocks[0] as DocBlock.Paragraph).text.plainText)
        val yt = blocks[1] as DocBlock.EmbedBlock
        assertEquals(EmbedKind.YOUTUBE, yt.kind)
        assertEquals("https://www.youtube.com/watch?v=$ytId", yt.url)
        assertEquals("A & B talk", yt.title)
        assertEquals("/cache/yt.v2.png", yt.thumbnailLocalPath)
        assertEquals(480, yt.thumbnailWidth)
        assertEquals(360, yt.thumbnailHeight)
        assertEquals("After the embed.", (blocks[2] as DocBlock.Paragraph).text.plainText)
        val vimeo = blocks[3] as DocBlock.EmbedBlock
        assertEquals(EmbedKind.VIMEO, vimeo.kind)
        assertNull(vimeo.thumbnailLocalPath)
        assertTrue(resolvedThumbs.contains("https://i.ytimg.com/vi/$ytId/hqdefault.jpg"))
        assertFalse(blocks.any { it is DocBlock.Paragraph && it.text.plainText.contains("Fallback") })
        assertFalse(blocks.any { it is DocBlock.Paragraph && it.text.plainText.contains("does not support") })
        assertEquals(1, blocks.count { it is DocBlock.EmbedBlock && it.kind == EmbedKind.YOUTUBE })

        val mediaHtml = """
            <p>Media intro.</p>
            <video poster="https://cdn.example.com/poster.jpg" src="https://cdn.example.com/a.mp4" title="Clip A"></video>
            <video controls>
              <source src="https://cdn.example.com/b.webm" type="video/webm">
              <source src="https://cdn.example.com/b.mp4" type="video/mp4">
            </video>
            <video><source src="javascript:void(0)"></video>
            <audio controls title="Episode 12"><source src="https://cdn.example.com/ep12.mp3" type="audio/mpeg"></audio>
            <audio src="https://cdn.example.com/ep13.mp3"></audio>
            <p>Media outro.</p>
        """.trimIndent()
        val media = HtmlBlockParser.parseBlocks(mediaHtml).blocks
        assertEquals("Media intro.", (media[0] as DocBlock.Paragraph).text.plainText)
        assertEquals("https://cdn.example.com/poster.jpg", (media[1] as DocBlock.ImageBlock).src)
        val cardA = media[2] as DocBlock.EmbedBlock
        assertEquals(EmbedKind.VIDEO, cardA.kind)
        assertEquals("https://cdn.example.com/a.mp4", cardA.url)
        assertEquals("Clip A", cardA.title)
        val cardB = media[3] as DocBlock.EmbedBlock
        assertEquals("https://cdn.example.com/b.webm", cardB.url)
        val audio12 = media[4] as DocBlock.EmbedBlock
        assertEquals(EmbedKind.AUDIO, audio12.kind)
        assertEquals("Episode 12", audio12.title)
        assertEquals("https://cdn.example.com/ep12.mp3", audio12.url)
        val audio13 = media[5] as DocBlock.EmbedBlock
        assertEquals("https://cdn.example.com/ep13.mp3", audio13.url)
        assertEquals("Media outro.", (media[6] as DocBlock.Paragraph).text.plainText)
        assertEquals(7, media.size)

        val substackHtml = """
            <p>Substack intro.</p>
            <div id="youtube2-$ytId" class="youtube-wrap" data-attrs="{&quot;videoId&quot;:&quot;$ytId&quot;,&quot;startTime&quot;:null}" data-component-name="Youtube2ToDOM">
              <div class="youtube-inner"><iframe src="https://www.youtube-nocookie.com/embed/$ytId?rel=0" frameborder="0"></iframe></div>
            </div>
            <div class="tweet" data-attrs="{&quot;url&quot;:&quot;https:\/\/twitter.com\/jack\/status\/20&quot;,&quot;full_text&quot;:&quot;hi&quot;}">
              <p>just setting up my twttr</p>
            </div>
            <div class="youtube-wrap" data-attrs="{not json"></div>
        """.trimIndent()
        val substack = HtmlBlockParser.parseBlocks(substackHtml).blocks
        assertEquals(3, substack.size)
        assertEquals(EmbedKind.YOUTUBE, (substack[1] as DocBlock.EmbedBlock).kind)
        val tweet = substack[2] as DocBlock.EmbedBlock
        assertEquals(EmbedKind.TWITTER, tweet.kind)
        assertEquals("https://x.com/i/status/20", tweet.url)
        assertEquals("just setting up my twttr", tweet.quoteBody?.plainText)
    }

    @Test
    fun htmlBlockParser_suppressesMediaFallbackTextUpgradesSubstackTitleAndMatchesTweetAfterPhotoUrl() {
        val fallbackMediaHtml = """
            <video controls><source src="https://cdn.example.com/b.mp4">Your browser does not support video.</video>
            <audio controls><source src="https://cdn.example.com/a.mp3"><a href="https://cdn.example.com/a.mp3">Download audio</a></audio>
        """.trimIndent()
        val mediaBlocks = HtmlBlockParser.parseBlocks(fallbackMediaHtml).blocks
        assertEquals(2, mediaBlocks.size)
        val videoEmbed = mediaBlocks[0] as DocBlock.EmbedBlock
        val audioEmbed = mediaBlocks[1] as DocBlock.EmbedBlock
        assertEquals(EmbedKind.VIDEO, videoEmbed.kind)
        assertEquals("https://cdn.example.com/b.mp4", videoEmbed.url)
        assertEquals(EmbedKind.AUDIO, audioEmbed.kind)
        assertEquals("https://cdn.example.com/a.mp3", audioEmbed.url)
        assertFalse(mediaBlocks.any { it is DocBlock.Paragraph && it.text.plainText.contains("Your browser") })
        assertFalse(mediaBlocks.any { it is DocBlock.Paragraph && it.text.plainText.contains("Download audio") })

        val ytWrapHtml = """
            <div class="youtube-wrap" data-attrs='{"videoId":"dQw4w9WgXcQ"}'><iframe src="https://www.youtube.com/embed/dQw4w9WgXcQ" title="Lowe Breakdown Clip"></iframe></div>
        """.trimIndent()
        val ytBlocks = HtmlBlockParser.parseBlocks(ytWrapHtml).blocks
        assertEquals(1, ytBlocks.size)
        val ytEmbed = ytBlocks[0] as DocBlock.EmbedBlock
        assertEquals(EmbedKind.YOUTUBE, ytEmbed.kind)
        assertEquals("https://www.youtube.com/watch?v=dQw4w9WgXcQ", ytEmbed.url)
        assertEquals("Lowe Breakdown Clip", ytEmbed.title)

        val multiUrlTweetHtml = """
            <div class="tweet" data-attrs='{"photos":[{"url":"https://pbs.twimg.com/media/abc.jpg"}],"url":"https://x.com/zachlowe_nba/status/1859001234567890123"}'></div>
        """.trimIndent()
        val tweetBlocks = HtmlBlockParser.parseBlocks(multiUrlTweetHtml).blocks
        assertEquals(1, tweetBlocks.size)
        val tweetEmbed = tweetBlocks[0] as DocBlock.EmbedBlock
        assertEquals(EmbedKind.TWITTER, tweetEmbed.kind)
        assertEquals("https://x.com/i/status/1859001234567890123", tweetEmbed.url)
    }

    @Test
    fun gifFirstFrameExtractor_handlesTruncatedTablesLctNoGctCapsPostFrameCommentAndIsAnimatedFile() {
        val tempDir = tempFolder.newFolder("gif_edge_cases")
        // 1. Truncated mid-GCT -> null (LSD 0x87 = 256-color GCT = 768 bytes, only 40 bytes supplied)
        val truncatedMidGct = ByteArray(13 + 40).apply {
            "GIF89a".toByteArray(StandardCharsets.US_ASCII).copyInto(this, 0)
            this[6] = 16; this[8] = 16; this[10] = 0x87.toByte()
        }
        assertNull(GifFirstFrameExtractor.extractFirstFrameOrBoundedBytes(truncatedMidGct.inputStream()))

        // 2. Truncated mid-LCT -> null (no GCT, Image Descriptor 0x87 = 768-byte LCT, only 30 bytes supplied)
        val truncatedMidLct = java.io.ByteArrayOutputStream().apply {
            write("GIF89a".toByteArray(StandardCharsets.US_ASCII))
            write(byteArrayOf(16, 0, 16, 0, 0x00, 0, 0)) // no GCT
            write(byteArrayOf(0x2C, 0, 0, 0, 0, 16, 0, 16, 0, 0x87.toByte())) // 768-byte LCT
            write(ByteArray(30))
        }.toByteArray()
        assertNull(GifFirstFrameExtractor.extractFirstFrameOrBoundedBytes(truncatedMidLct.inputStream()))

        // 3. Truncated mid-sub-block -> null (LZW sub-block declares 200 bytes, only 25 supplied)
        val truncatedMidSubBlock = java.io.ByteArrayOutputStream().apply {
            write("GIF89a".toByteArray(StandardCharsets.US_ASCII))
            write(byteArrayOf(16, 0, 16, 0, 0x00, 0, 0))
            write(byteArrayOf(0x2C, 0, 0, 0, 0, 16, 0, 16, 0, 0x00))
            write(0x02) // LZW min code size
            write(200)  // sub-block length = 200
            write(ByteArray(25))
        }.toByteArray()
        assertNull(GifFirstFrameExtractor.extractFirstFrameOrBoundedBytes(truncatedMidSubBlock.inputStream()))

        // 4. No-GCT GIF + Frame-0 LCT (2-color LCT on Frame 0, followed by 0x3B)
        val noGctWithLct = java.io.ByteArrayOutputStream().apply {
            write("GIF89a".toByteArray(StandardCharsets.US_ASCII))
            write(byteArrayOf(32, 0, 24, 0, 0x00, 0, 0)) // LSD packed = 0x00 (no GCT)
            write(byteArrayOf(0x2C, 0, 0, 0, 0, 32, 0, 24, 0, 0x80.toByte())) // Frame-0 2-color LCT (6 bytes)
            write(byteArrayOf(0xFF.toByte(), 0xFF.toByte(), 0xFF.toByte(), 0, 0, 0))
            write(byteArrayOf(0x02, 0x02, 0x4C, 0x01, 0x00, 0x3B))
        }.toByteArray()
        val extractedNoGctLct = GifFirstFrameExtractor.extractFirstFrameOrBoundedBytes(noGctWithLct.inputStream())
        assertNotNull(extractedNoGctLct)
        assertFalse(extractedNoGctLct!!.isAnimated)
        assertEquals(32 to 24, ImageHeaderSniffer.sniffBytes(extractedNoGctLct.firstFrameBytes))
        assertEquals(0x3B.toByte(), extractedNoGctLct.firstFrameBytes.last())

        // 5. Frame-0 > maxGifFrameBytes cap -> null
        val oversizedFrame0 = java.io.ByteArrayOutputStream().apply {
            write("GIF89a".toByteArray(StandardCharsets.US_ASCII))
            write(byteArrayOf(16, 0, 16, 0, 0x00, 0, 0))
            write(byteArrayOf(0x2C, 0, 0, 0, 0, 16, 0, 16, 0, 0x00, 0x02))
            val chunk = ByteArray(255) { 0x11 }
            repeat(6) {
                write(255)
                write(chunk)
            }
            write(0x00)
            write(0x3B)
        }.toByteArray()
        assertNull(
            GifFirstFrameExtractor.extractFirstFrameOrBoundedBytes(
                oversizedFrame0.inputStream(),
                maxGifFrameBytes = 512,
            ),
        )

        // 6. Non-GIF > maxNonGifBytes cap -> null
        val oversizedPng = ReaderTestFixtures.makeValidPngHeader(100, 100) + ByteArray(2_048)
        assertNull(
            GifFirstFrameExtractor.extractFirstFrameOrBoundedBytes(
                oversizedPng.inputStream(),
                maxNonGifBytes = 1_024,
            ),
        )

        // 7. >4 KB comment extension (0x21 0xFE) after Frame 0 bounds network peek without draining stream
        val commentGifBytes = java.io.ByteArrayOutputStream().apply {
            val base1Frame = ReaderTestFixtures.makeValidGif89a(40, 30, frameCount = 1)
            // Write Frame 0 without trailing 0x3B
            write(base1Frame, 0, base1Frame.size - 1)
            // Append 6 KB comment extension (24 x 255-byte sub-blocks) + Frame 1 + 32 KB trailing bytes
            write(byteArrayOf(0x21, 0xFE.toByte()))
            val commentSub = ByteArray(255) { 'c'.code.toByte() }
            repeat(24) {
                write(255)
                write(commentSub)
            }
            write(0x00)
            write(byteArrayOf(0x2C, 0, 0, 0, 0, 40, 0, 30, 0, 0x00, 0x02, 0x02, 0x4C, 0x01, 0x00))
            write(ByteArray(32_768))
            write(0x3B)
        }.toByteArray()
        var commentBytesRead = 0
        val countingCommentStream = object : java.io.InputStream() {
            private val inner = commentGifBytes.inputStream()
            override fun read(): Int = inner.read().also { if (it >= 0) commentBytesRead++ }
            override fun read(b: ByteArray, off: Int, len: Int): Int =
                inner.read(b, off, len).also { if (it > 0) commentBytesRead += it }
        }
        val commentExtracted = GifFirstFrameExtractor.extractFirstFrameOrBoundedBytes(countingCommentStream)
        assertNotNull(commentExtracted)
        assertTrue(commentExtracted!!.isAnimated)
        assertTrue("Expected bounded peek (< 5 KB read), got $commentBytesRead", commentBytesRead < 5_000)
        assertTrue("First-frame slice must exclude 6 KB comment", commentExtracted.firstFrameBytes.size < 256)
        assertEquals(0x3B.toByte(), commentExtracted.firstFrameBytes.last())

        // 8. Buffered isAnimatedFile on 2-frame file vs 1-frame file
        val twoFrameFile = File(tempDir, "two.gif").apply {
            writeBytes(ReaderTestFixtures.makeValidGif89a(120, 80, frameCount = 2))
        }
        val oneFrameFile = File(tempDir, "one.gif").apply {
            writeBytes(ReaderTestFixtures.makeValidGif89a(120, 80, frameCount = 1))
        }
        assertTrue(GifFirstFrameExtractor.isAnimatedFile(twoFrameFile))
        assertFalse(GifFirstFrameExtractor.isAnimatedFile(oneFrameFile))
    }

    @Test
    fun htmlBlockParserAndDownloadManager_stripDataImageUrisAndCapHtmlUtf8Bytes() {
        val base64Blob = "A".repeat(8_192)
        val html = """
            <html><body>
              <p>Before inline data URI.</p>
              <img src="data:image/png;base64,$base64Blob" alt="Embedded PNG"/>
              <img src="  DATA:image/svg+xml;utf8,<svg></svg>"/>
              <video poster="data:image/jpeg;base64,$base64Blob"></video>
              <p>After inline data URI.</p>
            </body></html>
        """.trimIndent()

        var resolverCalls = 0
        val parsed = HtmlBlockParser.parseDocument(
            docId = "doc_data_uri",
            title = "Data URI Test",
            author = null,
            html = html,
            imageResolver = {
                resolverCalls++
                null
            },
        )
        val imageBlocks = parsed.blocks.filterIsInstance<DocBlock.ImageBlock>()
        assertTrue("All standalone data: image URIs must be skipped", imageBlocks.isEmpty())
        assertEquals("imageResolver must never be called with data: URIs", 0, resolverCalls)
        assertEquals(2, parsed.blocks.filterIsInstance<DocBlock.Paragraph>().size)

        val tempDir = tempFolder.newFolder("cdm_bounds_test")
        val downloader = FakeAssetDownloader()
        val dao = com.epod.reader.testutil.InMemoryReaderDocumentDao()
        val artwork = com.epod.reader.data.content.MonochromeArtworkRepository(File(tempDir, "covers"), downloader)
        val dm = com.epod.reader.data.content.ContentDownloadManager(
            filesRootDir = File(tempDir, "files"),
            cacheRootDir = File(tempDir, "cache"),
            assetDownloader = downloader,
            resolveBackend = { _, _ -> null },
            documentDao = dao,
            artworkRepository = artwork,
        )

        assertNull(dm.resolveCachedArticleImage("doc_1", "data:image/png;base64,AAAA"))
        assertNull(dm.resolveCachedArticleImage("doc_1", "relative/path.png"))
        assertNull(dm.resolveCachedArticleImage("doc_1", "https://cdn.example.com/" + "x".repeat(2050)))

        // Surrogate-pair-safe UTF-8 byte cap on HTML content
        val emojiHtml = "<p>" + "\uD83D\uDE80".repeat(20) + "</p>" // each emoji is 4 UTF-8 bytes
        val capped = dm.capHtmlUtf8Bytes(emojiHtml, maxBytes = 13) // "<p>" (3) + 2 emojis (8) = 11 bytes; 3rd emoji (15) won't fit
        assertTrue(capped.toByteArray(StandardCharsets.UTF_8).size <= 13)
        assertEquals("<p>\uD83D\uDE80\uD83D\uDE80", capped)
        assertFalse(Character.isHighSurrogate(capped.last()))
    }

    @Test
    fun resolveExternalHttpUrl_validatesSchemesRelativeUrlsAndSecurityBounds() {
        assertEquals("https://example.com/post", resolveExternalHttpUrl("  https://example.com/post  "))
        assertEquals("http://example.com/a?x=1#top", resolveExternalHttpUrl("http://example.com/a?x=1#top"))
        assertEquals("https://cdn.example.com/lib.js", resolveExternalHttpUrl("//cdn.example.com/lib.js"))
        assertEquals(
            "https://blog.example.com/posts/bar",
            resolveExternalHttpUrl("/posts/bar", baseUrl = "https://blog.example.com/articles/one"),
        )
        assertEquals(
            "https://blog.example.com/articles/about.html",
            resolveExternalHttpUrl("about.html", baseUrl = "https://blog.example.com/articles/one"),
        )
        assertEquals(
            "https://blog.example.com/about.html",
            resolveExternalHttpUrl("about.html", baseUrl = "https://blog.example.com"),
        )

        // Reject blank, fragments, control chars, oversized URLs, and unsafe schemes
        assertNull(resolveExternalHttpUrl(null))
        assertNull(resolveExternalHttpUrl("   "))
        assertNull(resolveExternalHttpUrl("#section-2"))
        assertNull(resolveExternalHttpUrl("https://example.com/\nfoo"))
        assertNull(resolveExternalHttpUrl("https://example.com/\u007Ffoo"))
        assertNull(resolveExternalHttpUrl("https://example.com/" + "a".repeat(2040)))
        assertNull(resolveExternalHttpUrl("javascript:alert(1)"))
        assertNull(resolveExternalHttpUrl("JaVaScRiPt:alert(1)"))
        assertNull(resolveExternalHttpUrl("data:text/html,<script>alert(1)</script>"))
        assertNull(resolveExternalHttpUrl("mailto:user@example.com"))
        assertNull(resolveExternalHttpUrl("tel:+15551234567"))
        assertNull(resolveExternalHttpUrl("file:///etc/passwd"))
        assertNull(resolveExternalHttpUrl("intent://scan/#Intent;end"))
        assertNull(resolveExternalHttpUrl("content://media/external/file/1"))
        assertNull(resolveExternalHttpUrl("///missing-host"))
        assertNull(resolveExternalHttpUrl("/relative/without-base", baseUrl = null))
        assertNull(resolveExternalHttpUrl("/relative/bad-base", baseUrl = "javascript:alert(1)"))
        assertNull(
            resolveExternalHttpUrl(
                "/" + "x".repeat(2040),
                baseUrl = "https://example.com/base",
            ),
        )
    }

    @Test
    fun htmlBlockParser_parsesInlineLinksRemapsWhitespaceMergesAdjacentAndPreservesCaptionsAndTables() {
        val html = """
            <html><body>
              <p>  See <a href="https://example.com/path?a=1&amp;b=2">  the   link  </a>,
                 <a href="/posts/rel">relative</a>,
                 <a href="javascript:alert(1)">unsafe</a>,
                 <a href="#top">fragment</a>,
                 <a><a href="https://nested.example.com">nested</a></a>,
                 and <a href="https://same.example.com">part1</a><a href="https://same.example.com">part2</a>.
              </p>
              <figure>
                <img src="https://img.example.com/pic.png" alt="Pic">
                <figcaption>Photo by <a href="https://credit.example.com">Photographer</a></figcaption>
              </figure>
              <table>
                <tr><th><a href="https://hdr.example.com">Col1</a></th><th>Col2</th></tr>
                <tr><td>Left</td><td><a href="https://cell.example.com">Right</a></td></tr>
              </table>
              <p><a href="https://cross.example.com">First block</p><p>Second block</a></p>
              <a href="https://card.example.com"><h2>Card Title</h2><p>Card summary</p></a>
            </body></html>
        """.trimIndent()

        val parsed = HtmlBlockParser.parseBlocks(html, baseUrl = "https://blog.example.com/entry")
        val p0 = parsed.blocks[0] as DocBlock.Paragraph
        assertEquals(
            "See the link , relative, unsafe, fragment, nested, and part1part2.",
            p0.text.plainText,
        )
        assertEquals(
            listOf(
                InlineLinkSpan(4, 13, "https://example.com/path?a=1&b=2"),
                InlineLinkSpan(15, 23, "https://blog.example.com/posts/rel"),
                InlineLinkSpan(43, 49, "https://nested.example.com"),
                InlineLinkSpan(55, 65, "https://same.example.com"),
            ),
            p0.text.links,
        )
        assertEquals("the link ", p0.text.plainText.substring(4, 13))
        assertEquals("relative", p0.text.plainText.substring(15, 23))
        assertEquals("nested", p0.text.plainText.substring(43, 49))
        assertEquals("part1part2", p0.text.plainText.substring(55, 65))

        val caption = parsed.blocks[2] as DocBlock.Paragraph
        assertTrue(caption.isCaption)
        assertEquals("Photo by Photographer", caption.text.plainText)
        assertEquals(
            listOf(InlineLinkSpan(9, 21, "https://credit.example.com")),
            caption.text.links,
        )

        val table = parsed.blocks[3] as DocBlock.TableBlock
        assertEquals(2, table.rows.size)
        assertEquals("Col1", table.rows[0].cells[0].text.plainText)
        assertEquals(listOf(InlineLinkSpan(0, 4, "https://hdr.example.com")), table.rows[0].cells[0].text.links)
        assertEquals("Col2", table.rows[0].cells[1].text.plainText)
        assertEquals("Left", table.rows[1].cells[0].text.plainText)
        assertEquals("Right", table.rows[1].cells[1].text.plainText)
        assertEquals(listOf(InlineLinkSpan(0, 5, "https://cell.example.com")), table.rows[1].cells[1].text.links)

        val cross1 = parsed.blocks[4] as DocBlock.Paragraph
        val cross2 = parsed.blocks[5] as DocBlock.Paragraph
        assertEquals(listOf(InlineLinkSpan(0, cross1.text.length, "https://cross.example.com")), cross1.text.links)
        assertEquals(listOf(InlineLinkSpan(0, cross2.text.length, "https://cross.example.com")), cross2.text.links)

        val cardHeading = parsed.blocks[6] as DocBlock.Heading
        val cardSummary = parsed.blocks[7] as DocBlock.Paragraph
        assertEquals(listOf(InlineLinkSpan(0, cardHeading.text.length, "https://card.example.com")), cardHeading.text.links)
        assertEquals(listOf(InlineLinkSpan(0, cardSummary.text.length, "https://card.example.com")), cardSummary.text.links)
    }

    @Test
    fun `unclosed anchor tags and deep inline style stacks parse in bounded memory without quadratic span amplification`() {
        val sb = StringBuilder(260_000)
        sb.append("<html><body>")
        for (i in 1..5_000) {
            sb.append("<a href=\"https://example.com/u").append(i).append("\">")
        }
        repeat(64) { sb.append("<b><i>") }
        for (i in 1..5_000) {
            sb.append("<p>Block ").append(i).append("</p>")
        }
        sb.append("</body></html>")

        val parsed = HtmlBlockParser.parseBlocks(sb.toString())
        assertEquals(5_000, parsed.blocks.size)
        for (block in parsed.blocks) {
            val p = block as DocBlock.Paragraph
            // HTML5 <a> adoption rule leaves at most 1 active carried-over link per paragraph
            assertEquals(1, p.text.links.size)
            assertEquals("https://example.com/u5000", p.text.links.single().url)
            // Carried-over inline styles deduplicate to at most 1 per InlineStyle
            assertTrue(p.text.spans.size <= InlineStyle.entries.size)
        }
    }

    @Test
    fun resolveExternalHttpUrl_handlesUnencodedCharactersWhileBlockingEmptyAuthoritiesAndUnsafeSchemes() {
        val withSpace = resolveExternalHttpUrl("https://example.com/search?q=hello world&tag=e ink")
        assertNotNull(withSpace)
        assertTrue(withSpace!!.startsWith("https://example.com/search?"))
        assertFalse(withSpace.contains(' '))

        val withPipeAndBrackets = resolveExternalHttpUrl("https://example.com/path|one/[two]?a={3}^4%ZZ")
        assertNotNull(withPipeAndBrackets)
        assertTrue(withPipeAndBrackets!!.startsWith("https://example.com/"))

        val relWithSpace = resolveExternalHttpUrl("/posts/hello world|2", baseUrl = "https://blog.example.com/entry")
        assertNotNull(relWithSpace)
        assertTrue(relWithSpace!!.startsWith("https://blog.example.com/posts/hello"))

        // Empty-authority triple-slash and unsafe schemes must still be rejected
        assertNull(resolveExternalHttpUrl("https:///no-host-path"))
        assertNull(resolveExternalHttpUrl("http:///no-host-path"))
        assertNull(resolveExternalHttpUrl("///missing-host", baseUrl = "https://example.com"))
        assertNull(resolveExternalHttpUrl("http://"))
        assertNull(resolveExternalHttpUrl("https://"))
        assertNull(resolveExternalHttpUrl("javascript:alert(1) // space"))
        assertNull(resolveExternalHttpUrl("file:///etc/passwd"))
        assertNull(resolveExternalHttpUrl("data:text/html,hi"))
        assertNull(resolveExternalHttpUrl("content://media/external/file/1"))
        assertNull(resolveExternalHttpUrl("intent://scan/#Intent;end"))
    }

    @Test
    fun htmlBlockParser_capturesEnclosingLinkOnImageBlockAndArticleHeaderFallsBackToLinkedHeading() {
        val html = """
            <a href="https://example.com/hero-story"><h1>Hero Title</h1></a>
            <a href="https://example.com/full-photo"><img src="https://img.example.com/a.png" alt="Hero Photo"></a>
            <img src="https://img.example.com/b.png" alt="Plain Photo">
            <p>Body paragraph.</p>
        """.trimIndent()

        val parsed = HtmlBlockParser.parseDocument(
            docId = "art_linked_img",
            title = "Hero Title",
            author = null,
            html = html,
        )
        val images = parsed.blocks.filterIsInstance<DocBlock.ImageBlock>()
        assertEquals(2, images.size)
        assertEquals("https://example.com/full-photo", images[0].linkUrl)
        assertNull(images[1].linkUrl)

        val withFallbackHeader = parsed.withArticleHeader(
            title = "Hero Title",
            metaLine = "News · 1 min",
            titleUrl = null,
        )
        val headerHeading = withFallbackHeader.blocks[0] as DocBlock.Heading
        assertEquals("https://example.com/hero-story", headerHeading.linkUrl)
    }

    @Test
    fun contentDownloadManager_backfillMissingSourceUrlPersistsForLegacyArticlesAndSkipsBooksOrExisting() = runTest {
        val tempDir = tempFolder.newFolder("cdm_backfill_src_test")
        val legacyDoc = com.epod.reader.data.db.ReaderDocumentEntity(
            id = "art_legacy",
            kind = com.epod.reader.data.db.DocumentKinds.ARTICLE,
            location = com.epod.reader.data.db.DocumentLocations.LATER,
            title = "Legacy Article",
            sourceUrl = null,
            isDownloaded = true,
        )
        val populatedDoc = com.epod.reader.data.db.ReaderDocumentEntity(
            id = "art_populated",
            kind = com.epod.reader.data.db.DocumentKinds.ARTICLE,
            location = com.epod.reader.data.db.DocumentLocations.LATER,
            title = "Populated Article",
            sourceUrl = "https://existing.example.com/post",
            isDownloaded = true,
        )
        val bookDoc = com.epod.reader.data.db.ReaderDocumentEntity(
            id = "book_legacy",
            kind = com.epod.reader.data.db.DocumentKinds.BOOK,
            location = com.epod.reader.data.db.DocumentLocations.LATER,
            title = "Book",
            sourceUrl = null,
            isDownloaded = true,
        )
        val legacyAccount = InMemoryAccountStore.readwiseLegacyRecord()
        val laterBackend = FakeLaterBackend(
            docById = mutableMapOf(
                "art_legacy" to testNormalizedDocument(
                    remoteId = "art_legacy",
                    tabSlot = TabSlot.LATER,
                    sourceUrl = "https://example.org/original",
                ),
                "art_populated" to testNormalizedDocument(
                    remoteId = "art_populated",
                    tabSlot = TabSlot.LATER,
                    sourceUrl = "https://changed.example.com/post",
                ),
            ),
        )
        val dao = com.epod.reader.testutil.InMemoryReaderDocumentDao(
            listOf(legacyDoc, populatedDoc, bookDoc),
        )
        val downloader = FakeAssetDownloader()
        val artwork = com.epod.reader.data.content.MonochromeArtworkRepository(File(tempDir, "covers"), downloader)
        val dm = com.epod.reader.data.content.ContentDownloadManager(
            filesRootDir = File(tempDir, "files"),
            cacheRootDir = File(tempDir, "cache"),
            assetDownloader = downloader,
            resolveBackend = { tab, _ ->
                ResolvedTabBackend(
                    account = legacyAccount,
                    laterBackend = if (tab == TabSlot.LATER) laterBackend else null,
                )
            },
            documentDao = dao,
            artworkRepository = artwork,
        )

        val resolved = dm.backfillMissingSourceUrl(legacyDoc)
        assertEquals("https://example.org/original", resolved)
        assertEquals(
            "https://example.org/original",
            dao.getById("art_legacy")?.sourceUrl,
        )
        assertNull(dm.backfillMissingSourceUrl(populatedDoc))
        assertEquals(
            "https://existing.example.com/post",
            dao.getById("art_populated")?.sourceUrl,
        )
        assertNull(dm.backfillMissingSourceUrl(bookDoc))
    }

    @Test
    fun contentDownloadManager_backfillMissingSourceUrlAbortsOnGenerationChangeAndRethrowsCancellation() = runTest {
        val tempDir = tempFolder.newFolder("cdm_backfill_gen_cancel_test")
        val legacyDoc = com.epod.reader.data.db.ReaderDocumentEntity(
            id = "art_gen",
            kind = com.epod.reader.data.db.DocumentKinds.ARTICLE,
            location = com.epod.reader.data.db.DocumentLocations.LATER,
            title = "Generation Article",
            sourceUrl = null,
            isDownloaded = true,
        )
        val legacyAccount = InMemoryAccountStore.readwiseLegacyRecord()
        val fetchEntered = kotlinx.coroutines.CompletableDeferred<Unit>()
        val fetchGate = kotlinx.coroutines.CompletableDeferred<Unit>()
        val laterBackend = FakeLaterBackend(
            docById = mutableMapOf(
                "art_gen" to testNormalizedDocument(
                    remoteId = "art_gen",
                    tabSlot = TabSlot.LATER,
                    sourceUrl = "https://example.org/should-not-write",
                ),
            ),
            onFetchDocumentHook = { docId ->
                if (docId == "art_gen") {
                    fetchEntered.complete(Unit)
                    fetchGate.await()
                }
            },
        )
        val dao = com.epod.reader.testutil.InMemoryReaderDocumentDao(listOf(legacyDoc))
        val downloader = FakeAssetDownloader()
        val artwork = com.epod.reader.data.content.MonochromeArtworkRepository(File(tempDir, "covers"), downloader)
        val dm = com.epod.reader.data.content.ContentDownloadManager(
            filesRootDir = File(tempDir, "files"),
            cacheRootDir = File(tempDir, "cache"),
            assetDownloader = downloader,
            resolveBackend = { tab, _ ->
                ResolvedTabBackend(
                    account = legacyAccount,
                    laterBackend = if (tab == TabSlot.LATER) laterBackend else null,
                )
            },
            documentDao = dao,
            artworkRepository = artwork,
        )

        // 1. Generation bump mid-fetch aborts DB persistence and returns null
        val genJob = async { dm.backfillMissingSourceUrl(legacyDoc) }
        fetchEntered.await()
        dm.clearAllLocalFiles()
        fetchGate.complete(Unit)
        assertNull(genJob.await())
        assertNull(dao.getById("art_gen")?.sourceUrl)

        // 2. CancellationException thrown during fetchArticleHtml must propagate cleanly
        val cancelLaterBackend = FakeLaterBackend(
            onFetchDocumentHook = {
                throw kotlinx.coroutines.CancellationException("cancelled")
            },
        )
        val cancelDm = com.epod.reader.data.content.ContentDownloadManager(
            filesRootDir = File(tempDir, "files2"),
            cacheRootDir = File(tempDir, "cache2"),
            assetDownloader = downloader,
            resolveBackend = { tab, _ ->
                ResolvedTabBackend(
                    account = legacyAccount,
                    laterBackend = if (tab == TabSlot.LATER) cancelLaterBackend else null,
                )
            },
            documentDao = dao,
            artworkRepository = artwork,
        )
        val caught = runCatching { cancelDm.backfillMissingSourceUrl(legacyDoc) }.exceptionOrNull()
        assertTrue(caught is kotlinx.coroutines.CancellationException)
        assertNull(dao.getById("art_gen")?.sourceUrl)
    }

    @Test
    fun htmlBlockParser_parsesSocialBlockquotesAcrossPlatformsAndPreservesFallback() {
        val twitterHtml = """
            <p>Intro paragraph.</p>
            <blockquote class="twitter-tweet">
              <img class="avatar" src="https://pbs.twimg.com/profile_images/123/avatar.jpg" width="48" height="48" alt="Avatar">
              <p lang="en">Reading <strong>offline</strong> with <img class="emoji" src="https://abs.twimg.com/emoji/v2/72x72/2728.png" alt="✨"> <a href="https://example.com/spec">the spec</a>.</p>
              <img src="https://pbs.twimg.com/media/chart_photo.jpg" alt="Photo">
              &mdash; Alice (@alice) · <a href="https://twitter.com/alice/status/1859001234567890123?ref_src=twsrc%5Etfw">Nov 18, 2024</a>
            </blockquote>
            <p>Outro paragraph.</p>
        """.trimIndent()
        val twitterBlocks = HtmlBlockParser.parseBlocks(twitterHtml).blocks
        assertEquals(3, twitterBlocks.size)
        assertEquals("Intro paragraph.", (twitterBlocks[0] as DocBlock.Paragraph).text.plainText)
        val xCard = twitterBlocks[1] as DocBlock.EmbedBlock
        assertEquals(EmbedKind.TWITTER, xCard.kind)
        assertEquals("https://x.com/alice/status/1859001234567890123", xCard.url)
        assertEquals("X", xCard.providerLabel)
        assertEquals("x.com/alice/status/1859001234567890123", xCard.displayUrl)
        assertEquals("Alice (@alice)", xCard.authorLabel)
        assertEquals("Nov 18, 2024", xCard.footerMeta)
        assertEquals("https://pbs.twimg.com/media/chart_photo.jpg", xCard.thumbnailSrc)
        val body = xCard.quoteBody!!
        assertEquals("Reading offline with ✨ the spec.", body.plainText)
        assertTrue(body.spans.any { it.style == InlineStyle.BOLD && body.plainText.substring(it.start, it.end) == "offline" })
        assertEquals(listOf(InlineLinkSpan(23, 31, "https://example.com/spec")), body.links)
        assertEquals("Outro paragraph.", (twitterBlocks[2] as DocBlock.Paragraph).text.plainText)

        // Bluesky, Mastodon, Instagram, Threads, TikTok, Reddit
        val multiPlatformHtml = """
            <blockquote class="bluesky-embed" data-bluesky-uri="at://did:plc:abc/app.bsky.feed.post/3k2xyz">
              <p>Hello from Bluesky.</p>
              &mdash; Bob (@bob.bsky.social) <a href="https://bsky.app/profile/bob.bsky.social/post/3k2xyz?ref_src=embed">Nov 19, 2024</a>
            </blockquote>
            <blockquote class="mastodon-embed" data-embed-url="https://hachyderm.io/@carol/112345678901234567/embed">
              <p>Federated post text.</p>
              <a href="https://hachyderm.io/@carol/112345678901234567">View on Mastodon</a>
            </blockquote>
            <blockquote class="instagram-media" data-instgrm-permalink="https://www.instagram.com/p/C9abc123/?utm_source=ig_embed">
              <p>Sunset over E-Ink.</p>
              <p><a href="https://www.instagram.com/p/C9abc123/?utm_source=ig_embed">A post shared by Photo Club (@photoclub)</a></p>
              <p><a href="https://www.instagram.com/p/C9abc123/?utm_source=ig_embed">View this post on Instagram</a></p>
            </blockquote>
            <blockquote class="text-post-media" data-text-post-permalink="https://www.threads.net/@zuck/post/Cu12345">
              <p>Threads note.</p>
              <a href="https://www.threads.net/@zuck/post/Cu12345">View on Threads</a>
            </blockquote>
            <blockquote class="tiktok-embed" cite="https://www.tiktok.com/@scout2015/video/6718335390845095173">
              <section><p>Skate clip caption.</p></section>
            </blockquote>
            <blockquote class="reddit-embed-bq">
              <a href="https://www.reddit.com/r/Kotlin/comments/1abc23/structured_notes/?utm_source=share">Structured notes</a>
            </blockquote>
        """.trimIndent()
        val socialEmbeds = HtmlBlockParser.parseBlocks(multiPlatformHtml).blocks.filterIsInstance<DocBlock.EmbedBlock>()
        assertEquals(6, socialEmbeds.size)

        assertEquals("Bluesky", socialEmbeds[0].providerLabel)
        assertEquals(EmbedKind.SOCIAL, socialEmbeds[0].kind)
        assertEquals("https://bsky.app/profile/bob.bsky.social/post/3k2xyz", socialEmbeds[0].url)
        assertEquals("Bob (@bob.bsky.social)", socialEmbeds[0].authorLabel)
        assertEquals("Nov 19, 2024", socialEmbeds[0].footerMeta)
        assertEquals("Hello from Bluesky.", socialEmbeds[0].quoteBody?.plainText)

        assertEquals("Mastodon", socialEmbeds[1].providerLabel)
        assertEquals("https://hachyderm.io/@carol/112345678901234567", socialEmbeds[1].url)
        assertEquals("@carol", socialEmbeds[1].authorLabel)
        assertEquals("Federated post text.", socialEmbeds[1].quoteBody?.plainText)

        assertEquals("Instagram", socialEmbeds[2].providerLabel)
        assertEquals("https://www.instagram.com/p/C9abc123", socialEmbeds[2].url)
        assertEquals("Photo Club (@photoclub)", socialEmbeds[2].authorLabel)
        assertEquals("Sunset over E-Ink.", socialEmbeds[2].quoteBody?.plainText)

        assertEquals("Threads", socialEmbeds[3].providerLabel)
        assertEquals("@zuck", socialEmbeds[3].authorLabel)
        assertEquals("Threads note.", socialEmbeds[3].quoteBody?.plainText)

        assertEquals("TikTok", socialEmbeds[4].providerLabel)
        assertEquals("https://www.tiktok.com/@scout2015/video/6718335390845095173", socialEmbeds[4].url)
        assertEquals("@scout2015", socialEmbeds[4].authorLabel)
        assertEquals("Skate clip caption.", socialEmbeds[4].quoteBody?.plainText)

        assertEquals("Reddit", socialEmbeds[5].providerLabel)
        assertEquals("https://www.reddit.com/r/Kotlin/comments/1abc23/structured_notes", socialEmbeds[5].url)
        assertEquals("r/Kotlin", socialEmbeds[5].authorLabel)

        // Lossless fallback when no permalink exists (and when >20 paragraphs lack permalink)
        val noPermalinkHtml = """
            <blockquote class="twitter-tweet">
              <p>Read <a href="https://example.com/news">this article</a> instead.</p>
              <p>Second paragraph without tweet URL.</p>
            </blockquote>
        """.trimIndent()
        val fallbackBlocks = HtmlBlockParser.parseBlocks(noPermalinkHtml).blocks
        assertTrue(fallbackBlocks.none { it is DocBlock.EmbedBlock })
        val quotes = fallbackBlocks.filterIsInstance<DocBlock.Blockquote>()
        assertEquals(2, quotes.size)
        assertEquals(quotes[0].quoteGroupId, quotes[1].quoteGroupId)
        assertTrue(quotes[0].quoteGroupId > 0)

        // Over 4,096 chars caps cleanly without splitting surrogate pair or leaving out-of-bounds spans
        val pair = "\uD83D\uDCD6" // surrogate pair (2 chars)
        val longQuoteBody = "A".repeat(4_095) + pair + " tail"
        val longSocialHtml = """
            <blockquote class="twitter-tweet" data-tweet-id="999">
              <p><strong>$longQuoteBody</strong></p>
            </blockquote>
        """.trimIndent()
        val longCard = HtmlBlockParser.parseBlocks(longSocialHtml).blocks.single() as DocBlock.EmbedBlock
        val cappedText = longCard.quoteBody!!.plainText
        assertEquals(4_095, cappedText.length)
        assertFalse(Character.isHighSurrogate(cappedText.last()))
        assertTrue(longCard.quoteBody!!.spans.all { it.start >= 0 && it.end <= cappedText.length && it.end > it.start })

        // Unclosed social blockquote at EOF still finalizes cleanly
        val unclosedHtml = """<blockquote class="twitter-tweet" data-tweet-id="77"><p>EOF tweet body.</p>"""
        val unclosedCard = HtmlBlockParser.parseBlocks(unclosedHtml).blocks.single() as DocBlock.EmbedBlock
        assertEquals("https://x.com/i/status/77", unclosedCard.url)
        assertEquals("EOF tweet body.", unclosedCard.quoteBody?.plainText)
    }

    @Test
    fun htmlBlockParser_parsesSubstackTweetAttrsAndYoutubeVimeoStaticWrappers() {
        val ytId = "dQw4w9WgXcQ"
        val richSubstackTweet = """
            <div class="tweet" data-attrs='{
              "url": "https:\/\/x.com\/alice\/status\/1859001234567890123",
              "name": "Alice &amp; Co",
              "screen_name": "alice",
              "full_text": "Fallback \"JSON\" line\nLine two \u2014 ok",
              "date": "Nov 18, 2024",
              "photos": [{"url": "https:\/\/pbs.twimg.com\/media\/photo1.jpg"}]
            }'>
              <div class="tweet-header">Alice (@alice)</div>
              <p>Inner paragraph <em>with style</em>.</p>
              <div class="tweet-footer">Nov 18, 2024</div>
            </div>
            <div class="tweet" data-attrs='{
              "url": "https://twitter.com/bob/status/55",
              "name": "Bob",
              "screen_name": "bob",
              "full_text": "Escaped \"quote\" from JSON\nNext line",
              "date": "Nov 19, 2024"
            }'></div>
        """.trimIndent()
        val tweetBlocks = HtmlBlockParser.parseBlocks(richSubstackTweet).blocks
        assertEquals(2, tweetBlocks.size)
        val t1 = tweetBlocks[0] as DocBlock.EmbedBlock
        assertEquals("https://x.com/i/status/1859001234567890123", t1.url)
        assertEquals("Alice & Co (@alice)", t1.authorLabel)
        assertEquals("Nov 18, 2024", t1.footerMeta)
        assertEquals("https://pbs.twimg.com/media/photo1.jpg", t1.thumbnailSrc)
        assertEquals("Inner paragraph with style.", t1.quoteBody?.plainText)

        val t2 = tweetBlocks[1] as DocBlock.EmbedBlock
        assertEquals("https://x.com/i/status/55", t2.url)
        assertEquals("Bob (@bob)", t2.authorLabel)
        assertEquals("Escaped \"quote\" from JSON\nNext line", t2.quoteBody?.plainText)
        assertEquals("Nov 19, 2024", t2.footerMeta)

        // YouTube & Vimeo static wrappers (distinct IDs prevent adjacent-URL dedup across separate widgets)
        val ytId2 = "abcDEF12345"
        val ytId3 = "xyz789_UVWX"
        val ytId4 = "kLmNoPqRsTu"
        val ytId5 = "MnOpQrStUvW"
        val wrapperHtml = """
            <lite-youtube videoid="$ytId" playlabel="Play: Deep Dive">
              <a href="https://youtube.com/watch?v=$ytId" class="lty-playbtn">Watch on YouTube</a>
            </lite-youtube>
            <lite-vimeo videoid="76979871" playlabel="Play: Vimeo Clip">
              <span>Fallback</span>
            </lite-vimeo>
            <div class="rll-youtube-player" data-id="$ytId2" title="WP Rocket Video">
              <div>
                <img src="https://i.ytimg.com/vi/$ytId2/hqdefault.jpg" alt="thumb">
                <button>Play</button>
              </div>
            </div>
            <div data-youtube-id="$ytId3" data-title="Data Attr Video"></div>
            <div class="youtube-wrap" data-attrs='{"videoId":"$ytId4","title":"Substack \"Wrapped\" Title"}'>
              <iframe src="https://www.youtube-nocookie.com/embed/$ytId4"></iframe>
            </div>
            <figure class="wp-block-embed">
              <div class="wp-block-embed__wrapper">
                https://youtu.be/$ytId5
              </div>
              <figcaption>Video caption</figcaption>
            </figure>
            <div class="wp-block-embed__wrapper">
              https://example.com/regular-article
            </div>
            <div class="wp-block-embed__wrapper">
              See https://youtu.be/$ytId5 for details
            </div>
        """.trimIndent()
        val wrapperBlocks = HtmlBlockParser.parseBlocks(wrapperHtml).blocks
        val embeds = wrapperBlocks.filterIsInstance<DocBlock.EmbedBlock>()
        assertEquals(6, embeds.size)

        assertEquals(EmbedKind.YOUTUBE, embeds[0].kind)
        assertEquals("https://www.youtube.com/watch?v=$ytId", embeds[0].url)
        assertEquals("Deep Dive", embeds[0].title)

        assertEquals(EmbedKind.VIMEO, embeds[1].kind)
        assertEquals("https://vimeo.com/76979871", embeds[1].url)
        assertEquals("Vimeo Clip", embeds[1].title)

        assertEquals(EmbedKind.YOUTUBE, embeds[2].kind)
        assertEquals("https://www.youtube.com/watch?v=$ytId2", embeds[2].url)
        assertEquals("WP Rocket Video", embeds[2].title)

        assertEquals(EmbedKind.YOUTUBE, embeds[3].kind)
        assertEquals("https://www.youtube.com/watch?v=$ytId3", embeds[3].url)
        assertEquals("Data Attr Video", embeds[3].title)

        assertEquals(EmbedKind.YOUTUBE, embeds[4].kind)
        assertEquals("https://www.youtube.com/watch?v=$ytId4", embeds[4].url)
        assertEquals("Substack \"Wrapped\" Title", embeds[4].title)

        assertEquals(EmbedKind.YOUTUBE, embeds[5].kind)
        assertEquals("https://www.youtube.com/watch?v=$ytId5", embeds[5].url)

        // Ensure fallback text inside lite-youtube/rll-youtube-player didn't leak and non-embed WP wrappers stay Paragraphs
        assertFalse(wrapperBlocks.any { it is DocBlock.ImageBlock })
        assertFalse(wrapperBlocks.any { it is DocBlock.Paragraph && it.text.plainText.contains("Watch on YouTube") })
        assertFalse(wrapperBlocks.any { it is DocBlock.Paragraph && it.text.plainText.contains("Fallback") })
        val paragraphs = wrapperBlocks.filterIsInstance<DocBlock.Paragraph>()
        assertEquals(3, paragraphs.size)
        assertEquals("Video caption", paragraphs[0].text.plainText)
        assertTrue(paragraphs[0].isCaption)
        assertEquals("https://example.com/regular-article", paragraphs[1].text.plainText)
        assertEquals("See https://youtu.be/$ytId5 for details", paragraphs[2].text.plainText)
    }

    @Test
    fun htmlBlockParser_skipsTrackingPixelsAndHiddenImagesWhilePreservingRegularAndGlyphImages() {
        val html = """
            <p>Trackers follow</p>
            <img src="https://tracker.test/1x1.gif" width="1" height="1">
            <img src="https://tracker.test/2x2.png" width="2" height="2" alt="spacer">
            <img src="https://tracker.test/width1_noalt.png" width="1">
            <img src="https://tracker.test/height1_blankalt.png" height="1" alt="   ">
            <img src="https://tracker.test/hidden1.png" width="300" height="200" style="display: none; border:0">
            <img src="https://tracker.test/hidden2.png" style="visibility:hidden">
            <img src="https://cdn.test/keep_width1_with_alt.png" width="1" height="24" alt="Vertical bar">
            <img src="https://cdn.test/real.jpg" width="640" height="480" alt="Hero photo">
            <p>Inline glyph <img src="https://cdn.test/emoji.png" width="16" height="16" alt="🙂"> end</p>
        """.trimIndent()

        val blocks = HtmlBlockParser.parseBlocks(html).blocks
        val images = blocks.filterIsInstance<DocBlock.ImageBlock>()
        assertEquals(
            listOf(
                "https://cdn.test/keep_width1_with_alt.png",
                "https://cdn.test/real.jpg",
            ),
            images.map { it.src },
        )
        val paragraphs = blocks.filterIsInstance<DocBlock.Paragraph>()
        assertEquals(listOf("Trackers follow", "Inline glyph 🙂 end"), paragraphs.map { it.text.plainText })
    }

    @Test
    fun htmlBlockParser_parsesImageTitleAndAltAndResolvesDisplayAndBadgeSuppression() {
        val html = """
            <img src="https://imgs.xkcd.com/comics/comic.png" alt="Comic title &amp; setup" title="  COMIC   title &amp; setup  " width="600" height="400">
            <img src="https://cdn.example.com/chart.png" alt="Bar chart of latency" title="Hover punchline" width="500" height="300">
            <figure>
              <img src="https://cdn.example.com/fig1.png" alt="Figure 1:  Contrast   curve" width="600" height="400">
              <figcaption>figure 1: contrast curve</figcaption>
            </figure>
            <figure>
              <img src="https://cdn.example.com/fig2.png" alt="Figure 2: Latency" title="Measured on device" width="600" height="400">
              <figcaption>Figure 2: Latency</figcaption>
            </figure>
            <p>Inline badge <img src="https://cdn.example.com/badge.png" width="16" height="16" title="Icon tooltip"> here.</p>
        """.trimIndent()

        val parsed = HtmlBlockParser.parseBlocks(html)
        val images = parsed.blocks.filterIsInstance<DocBlock.ImageBlock>()
        assertEquals(5, images.size)

        // 1. xkcd RSS: matching title and alt (case + whitespace-insensitive) dedupe to primary = title
        val xkcd = images[0]
        assertEquals("Comic title & setup", xkcd.alt)
        assertEquals("COMIC   title & setup", xkcd.title)
        assertEquals(
            ImageAltText(primary = "COMIC   title & setup", secondary = null),
            resolveImageAltDisplay(xkcd.alt, xkcd.title),
        )

        // 2. Distinct title + alt: primary = title, secondary = alt
        val chart = images[1]
        assertEquals(
            ImageAltText(primary = "Hover punchline", secondary = "Bar chart of latency"),
            resolveImageAltDisplay(chart.alt, chart.title),
        )

        // 3. Blank alt + title resolve to null
        assertNull(resolveImageAltDisplay("   ", " \n\t "))

        // 4. PageLayoutEngine badge suppression rules
        val engine = PageLayoutEngine(DeterministicTestMeasurer())
        val paginated = engine.paginate(
            doc = ParsedDocument.create(
                docId = "img-alt-test",
                title = "Image Alt",
                author = null,
                blocks = parsed.blocks,
            ),
            viewportWidthPx = 480,
            viewportHeightPx = 800,
            formatting = ReaderFormatting(),
        )
        val slicesBySrc = paginated.pages
            .flatMap { it.items }
            .filterIsInstance<PageSlice.ImageSlice>()
            .associateBy { it.src }

        assertTrue(slicesBySrc.getValue("https://imgs.xkcd.com/comics/comic.png").showAltBadge)
        assertTrue(slicesBySrc.getValue("https://cdn.example.com/chart.png").showAltBadge)
        // Caption-duplicate alt with title == null suppresses ALT badge
        assertFalse(slicesBySrc.getValue("https://cdn.example.com/fig1.png").showAltBadge)
        // Non-null title still shows ALT badge even when alt matches caption
        assertTrue(slicesBySrc.getValue("https://cdn.example.com/fig2.png").showAltBadge)
        // Inline glyph suppresses ALT badge
        assertFalse(slicesBySrc.getValue("https://cdn.example.com/badge.png").showAltBadge)
    }

    @Test
    fun htmlBlockParser_capturesTitleOnTableCellImageBlock() {
        val html = """
            <table role="presentation">
              <tr>
                <td><img src="https://cdn.example.com/cell-pic.png" alt="Cell alt" title="Cell title" width="200" height="120"></td>
              </tr>
            </table>
        """.trimIndent()
        val parsed = HtmlBlockParser.parseBlocks(html)
        val img = parsed.blocks.filterIsInstance<DocBlock.ImageBlock>().single()
        assertEquals("Cell alt", img.alt)
        assertEquals("Cell title", img.title)
    }

    @Test
    fun htmlBlockParser_autoLinksBareHttpAndHttpsUrlsWhilePreservingExplicitLinksAndCode() {
        val quickPostUrl =
            "https://support.rockstargames.com/articles/2Xfk96a8GyQSMKFrogTzNL/gtavi-title-update-930-087-001-notes-ps5-xbox-series-x-or-s"
        val html = """
            <p>[Link: GTAVI Title Update 930.087.001 Notes | $quickPostUrl | Rockstar Games]</p>
            <p>See (https://example.com/a). Also https://en.wikipedia.org/wiki/Foo_(bar) and [https://example.com/b], Http://example.com/Plain, and HTTPS://example.com/Case.</p>
            <p><a href="https://other.com">https://example.com</a> and <a href="#fn1">https://example.com/internal</a>.</p>
            <p>Inline <code>https://example.com/inline-code</code> stays plain.</p>
            <pre><code>https://example.com/pre-code</code></pre>
            <p>Invalid https:// or http:// or foohttps://example.com stays plain.</p>
            <table><tr><th>Source</th><th>Link</th></tr><tr><td>Notes</td><td>Visit https://example.com/in-table for details.</td></tr></table>
            <p id="fn1">Footnote target.</p>
        """.trimIndent()

        val result = HtmlBlockParser.parseBlocks(html)
        val blocks = result.blocks

        val quickPostPara = blocks[0] as DocBlock.Paragraph
        assertEquals(1, quickPostPara.text.links.size)
        val qpLink = quickPostPara.text.links.single()
        assertEquals(quickPostUrl, qpLink.url)
        assertEquals(quickPostUrl, quickPostPara.text.plainText.substring(qpLink.start, qpLink.end))

        val punctPara = blocks[1] as DocBlock.Paragraph
        assertEquals(
            listOf(
                "https://example.com/a" to "https://example.com/a",
                "https://en.wikipedia.org/wiki/Foo_(bar)" to "https://en.wikipedia.org/wiki/Foo_(bar)",
                "https://example.com/b" to "https://example.com/b",
                "Http://example.com/Plain" to "Http://example.com/Plain",
                "HTTPS://example.com/Case" to "HTTPS://example.com/Case",
            ),
            punctPara.text.links.map { lk ->
                punctPara.text.plainText.substring(lk.start, lk.end) to lk.url
            },
        )

        val explicitPara = blocks[2] as DocBlock.Paragraph
        assertEquals(1, explicitPara.text.links.size)
        val explicitLink = explicitPara.text.links.single()
        assertEquals("https://other.com", explicitLink.url)
        assertEquals("https://example.com", explicitPara.text.plainText.substring(explicitLink.start, explicitLink.end))
        assertTrue(result.internalLinks.any { it.targetKey == "fn1" })

        val inlineCodePara = blocks[3] as DocBlock.Paragraph
        assertTrue(inlineCodePara.text.links.isEmpty())

        val preBlock = blocks[4] as DocBlock.CodeBlock
        assertEquals("https://example.com/pre-code", preBlock.code)

        val invalidPara = blocks[5] as DocBlock.Paragraph
        assertTrue(invalidPara.text.links.isEmpty())

        val tableBlock = blocks[6] as DocBlock.TableBlock
        val tableCellText = tableBlock.rows[1].cells[1].text
        assertEquals(1, tableCellText.links.size)
        val cellLink = tableCellText.links.single()
        assertEquals("https://example.com/in-table", cellLink.url)
        assertEquals("https://example.com/in-table", tableCellText.plainText.substring(cellLink.start, cellLink.end))
    }

    @Test
    fun htmlBlockParser_resolvesProtocolRelativeSiteRelativePictureSourcesAndVideoPostersSafely() {
        val htmlWithBase = """
            <img src="//imgs.xkcd.com/comics/internet_friends.png"
                 srcset="//imgs.xkcd.com/comics/internet_friends_2x.png 2x"
                 alt="Internet Friends" title="Hover alt">
            <img src="/comics/site_rel.png" alt="Site Rel">
            <img src="comics/page_rel.png" alt="Page Rel">
            <img src="javascript:alert(1)" alt="Unsafe JS">
            <picture>
              <source type="image/svg+xml" srcset="/comics/vector.svg">
              <source srcset="//imgs.xkcd.com/comics/pic_1x.png 1x, //imgs.xkcd.com/comics/pic_2x.png 2x">
              <img alt="Picture Fallback">
            </picture>
            <picture>
              <source srcset="//imgs.xkcd.com/comics/source_ignored.png">
              <img src="/comics/img_wins.png" alt="Img Wins">
            </picture>
            <video poster="//cdn.example.com/poster_proto.jpg" width="320" height="180"></video>
            <table><tr><td>
              <img src="//imgs.xkcd.com/comics/in_table.png" alt="Table Proto">
              <video poster="/posters/in_table.jpg"></video>
            </td></tr></table>
        """.trimIndent()

        val parsedWithBase = HtmlBlockParser.parseBlocks(
            html = htmlWithBase,
            baseUrl = "https://xkcd.com/3338/",
        )
        val imgsWithBase = parsedWithBase.blocks.filterIsInstance<DocBlock.ImageBlock>()
        assertEquals(
            listOf(
                "https://imgs.xkcd.com/comics/internet_friends.png",
                "https://xkcd.com/comics/site_rel.png",
                "https://xkcd.com/3338/comics/page_rel.png",
                "https://imgs.xkcd.com/comics/pic_2x.png",
                "https://xkcd.com/comics/img_wins.png",
                "https://cdn.example.com/poster_proto.jpg",
                "https://imgs.xkcd.com/comics/in_table.png",
                "https://xkcd.com/posters/in_table.jpg",
            ),
            imgsWithBase.map { it.src },
        )
        assertEquals("Picture Fallback", imgsWithBase[3].alt)

        // Without baseUrl: protocol-relative // still upgrades to https:, EPUB relative paths stay intact,
        // and unsafe scheme-prefixed URIs are rejected in both <img> and <video poster>.
        val epubOrNoBaseHtml = """
            <img src="//imgs.xkcd.com/comics/internet_friends.png" alt="Proto No Base">
            <img src="images/fig1.png" alt="EPUB Fig">
            <img src="javascript:alert(1)" alt="Unsafe JS">
            <img src="file:///etc/passwd" alt="Unsafe File">
            <video poster="//cdn.example.com/poster_no_base.jpg"></video>
            <video poster="javascript:alert(2)"></video>
            <video poster="file:///etc/shadow"></video>
            <picture>
              <source srcset="javascript:alert(1)">
              <source srcset="https://example.com/ok.png">
              <img alt="Valid After Unsafe Source">
            </picture>
            <picture>
              <source srcset="https://example.com/outer.png">
              <picture>
                <source srcset="https://example.com/inner.png">
              </picture>
              <img alt="Outer Should Not Leak Inner">
            </picture>
        """.trimIndent()
        val parsedNoBase = HtmlBlockParser.parseBlocks(epubOrNoBaseHtml, baseUrl = null)
        val imgsNoBase = parsedNoBase.blocks.filterIsInstance<DocBlock.ImageBlock>()
        assertEquals(
            listOf(
                "https://imgs.xkcd.com/comics/internet_friends.png",
                "images/fig1.png",
                "https://cdn.example.com/poster_no_base.jpg",
                "https://example.com/ok.png",
            ),
            imgsNoBase.map { it.src },
        )
    }
}
