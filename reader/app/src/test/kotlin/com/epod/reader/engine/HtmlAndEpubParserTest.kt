package com.epod.reader.engine

import com.epod.eink.artwork.ImageHeaderSniffer
import com.epod.reader.backends.api.RangeBytesResult
import com.epod.reader.backends.common.resolveExternalHttpUrl
import com.epod.reader.backends.model.AccountId
import com.epod.reader.backends.model.BackendException
import com.epod.reader.backends.model.TabSlot
import com.epod.reader.data.ResolvedTabBackend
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
import java.nio.file.Files
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlinx.coroutines.async
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class HtmlAndEpubParserTest {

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
    fun htmlBlockParser_decodesEntitiesStripsNoisePreservesSpansAndRecordsAnchors() {
        val html = """
            <html>
              <head><title>Ignored Title</title><style>body { color: red; }</style></head>
              <body>
                <nav><a href="/">Skip Nav</a></nav>
                <script>const x = "<p>evil</p>";</script>
                <h1 id="intro">The &ldquo;E-Ink&rdquo; Craft &mdash; Part&#160;1 &#x1F4D6;</h1>
                <p>Hello <strong>bold</strong> and <em>italic <code>inline()</code></em> text<br>second line.</p>
                <blockquote><p>Simplicity is prerequisite for reliability.</p></blockquote>
                <ol start="3">
                  <li>Third item</li>
                  <li>Fourth item</li>
                </ol>
                <pre><code>fun main() {
                println("a &lt; b")
            }</code></pre>
                <hr/>
                <figure>
                  <img src="https://img.example.com/chart.png" alt="Chart" width="600" height="400">
                  <figcaption>Figure 1: Contrast curve</figcaption>
                </figure>
                <table>
                  <tr><th>Metric</th><th>Target</th></tr>
                  <tr><td>Cold Start</td><td>&lt; 700 ms</td></tr>
                </table>
                <footer id="foot">Copyright ignored</footer>
              </body>
            </html>
        """.trimIndent()

        val parsed = HtmlBlockParser.parseBlocks(html)
        val blocks = parsed.blocks

        val h1 = blocks[0] as DocBlock.Heading
        assertEquals(1, h1.level)
        assertEquals("The “E-Ink” Craft — Part\u00A01 \uD83D\uDCD6", h1.text.plainText)
        assertEquals(AnchorPosition(blockIndex = 0, charOffset = 0), parsed.anchors["intro"])

        val p = blocks[1] as DocBlock.Paragraph
        assertEquals("Hello bold and italic inline() text\nsecond line.", p.text.plainText)
        assertTrue(p.text.spans.any { it.style == InlineStyle.BOLD && p.text.plainText.substring(it.start, it.end) == "bold" })
        assertTrue(p.text.spans.any { it.style == InlineStyle.ITALIC && p.text.plainText.substring(it.start, it.end) == "italic inline()" })
        assertTrue(p.text.spans.any { it.style == InlineStyle.CODE && p.text.plainText.substring(it.start, it.end) == "inline()" })

        val quote = blocks[2] as DocBlock.Blockquote
        assertEquals("Simplicity is prerequisite for reliability.", quote.text.plainText)

        val li1 = blocks[3] as DocBlock.ListItem
        val li2 = blocks[4] as DocBlock.ListItem
        assertEquals("3.", li1.prefix)
        assertEquals("Third item", li1.text.plainText)
        assertEquals("4.", li2.prefix)

        val code = blocks[5] as DocBlock.CodeBlock
        assertTrue(code.code.contains("println(\"a < b\")"))

        assertEquals(DocBlock.HorizontalRule, blocks[6])

        val img = blocks[7] as DocBlock.ImageBlock
        assertEquals("https://img.example.com/chart.png", img.src)
        assertEquals("Chart", img.alt)
        assertEquals(600, img.intrinsicWidth)
        assertEquals(400, img.intrinsicHeight)

        val figCap = blocks[8] as DocBlock.Paragraph
        assertEquals("Figure 1: Contrast curve", figCap.text.plainText)
        assertTrue(figCap.isCaption)
        assertTrue(figCap.text.spans.any { it.style == InlineStyle.ITALIC })
        assertFalse(p.isCaption)

        val table = blocks[9] as DocBlock.TableBlock
        assertEquals(2, table.rows.size)
        assertEquals(2, table.columnCount)
        assertTrue(table.hasExplicitHeader)
        assertEquals(listOf("Metric", "Target"), table.rows[0].cells.map { it.text.plainText })
        assertEquals(listOf("Cold Start", "< 700 ms"), table.rows[1].cells.map { it.text.plainText })

        // Ensure script/nav/footer text was completely stripped
        val fullText = blocks.joinToString("\n") { it.toString() }
        assertTrue("Skip Nav" !in fullText)
        assertTrue("evil" !in fullText)
        assertTrue("Copyright ignored" !in fullText)
    }

    @Test
    fun htmlBlockParser_detectsCaptionClassesAndFigureParagraphsWithoutFalsePositives() {
        val html = """
            <html><body>
              <img src="https://img.example.com/a.png" alt="A">
              <p class="lead image-caption">Caption via class token.</p>
              <p>Following body paragraph must reset caption state.</p>
              <figure>
                <img src="https://img.example.com/b.png" alt="B">
                <p><em>Credit</em></p>
                <p>Second paragraph inside figure is not directly after image.</p>
              </figure>
              <div class="captioned-image-container">
                <img src="https://img.example.com/c.png" alt="C">
                <p>Normal body</p>
              </div>
              <div class="wp-caption-text"><p>Nested WP caption.</p></div>
            </body></html>
        """.trimIndent()

        val blocks = HtmlBlockParser.parseBlocks(html).blocks
        val paragraphs = blocks.filterIsInstance<DocBlock.Paragraph>()
        assertEquals(6, paragraphs.size)

        val classCaption = paragraphs[0]
        assertEquals("Caption via class token.", classCaption.text.plainText)
        assertTrue(classCaption.isCaption)
        assertEquals(
            listOf(InlineStyleSpan(0, classCaption.text.length, InlineStyle.ITALIC)),
            classCaption.text.spans,
        )

        val bodyAfterClassCaption = paragraphs[1]
        assertEquals("Following body paragraph must reset caption state.", bodyAfterClassCaption.text.plainText)
        assertFalse(bodyAfterClassCaption.isCaption)

        val figureCredit = paragraphs[2]
        assertEquals("Credit", figureCredit.text.plainText)
        assertTrue(figureCredit.isCaption)
        assertEquals(
            listOf(InlineStyleSpan(0, figureCredit.text.length, InlineStyle.ITALIC)),
            figureCredit.text.spans,
        )

        val figureSecondP = paragraphs[3]
        assertEquals("Second paragraph inside figure is not directly after image.", figureSecondP.text.plainText)
        assertFalse(figureSecondP.isCaption)

        val containerBody = paragraphs[4]
        assertEquals("Normal body", containerBody.text.plainText)
        assertFalse(containerBody.isCaption)

        val wpCaption = paragraphs[5]
        assertEquals("Nested WP caption.", wpCaption.text.plainText)
        assertTrue(wpCaption.isCaption)
    }

    @Test
    fun epubParser_parsesEpub3NavTocRelativeAssetsCoverAndIsbn() {
        val tempDir = Files.createTempDirectory("epub3_test").toFile()
        try {
            val epubFile = File(tempDir, "sample3.epub")
            val pngBytes = makeValidPngHeader(width = 320, height = 480)

            writeZip(
                epubFile,
                mapOf(
                    "META-INF/container.xml" to """
                        <?xml version="1.0" encoding="UTF-8"?>
                        <container version="1.0" xmlns="urn:oasis:names:tc:opendocument:xmlns:container">
                          <rootfiles>
                            <rootfile full-path="OEBPS/content.opf" media-type="application/oebps-package+xml"/>
                          </rootfiles>
                        </container>
                    """.trimIndent().toByteArray(),
                    "OEBPS/content.opf" to """
                        <?xml version="1.0" encoding="UTF-8"?>
                        <package version="3.0" xmlns="http://www.idpf.org/2007/opf">
                          <metadata xmlns:dc="http://purl.org/dc/elements/1.1/">
                            <dc:title>Designing for Paper</dc:title>
                            <dc:creator>Ada Lovelace</dc:creator>
                            <dc:identifier>urn:isbn:978-0-13-110362-7</dc:identifier>
                          </metadata>
                          <manifest>
                            <item id="nav" href="nav.xhtml" media-type="application/xhtml+xml" properties="nav"/>
                            <item id="cover-img" href="images/cover.png" media-type="image/png" properties="cover-image"/>
                            <item id="fig1" href="images/fig1.png" media-type="image/png"/>
                            <item id="ch1" href="text/ch1.xhtml" media-type="application/xhtml+xml"/>
                            <item id="ch2" href="text/ch2.xhtml" media-type="application/xhtml+xml"/>
                          </manifest>
                          <spine>
                            <itemref idref="ch1"/>
                            <itemref idref="ch2"/>
                          </spine>
                        </package>
                    """.trimIndent().toByteArray(),
                    "OEBPS/nav.xhtml" to """
                        <html xmlns="http://www.w3.org/1999/xhtml" xmlns:epub="http://www.idpf.org/2007/ops">
                          <body>
                            <nav epub:type="toc">
                              <ol>
                                <li><a href="text/ch1.xhtml">Chapter 1: Foundations</a></li>
                                <li>
                                  <a href="text/ch2.xhtml">Chapter 2: Optics</a>
                                  <ol>
                                    <li><a href="text/ch2.xhtml#sec-reflectance">Reflectance Curve</a></li>
                                  </ol>
                                </li>
                              </ol>
                            </nav>
                          </body>
                        </html>
                    """.trimIndent().toByteArray(),
                    "OEBPS/images/cover.png" to pngBytes,
                    "OEBPS/images/fig1.png" to makeValidPngHeader(width = 400, height = 200),
                    "OEBPS/text/ch1.xhtml" to """
                        <html><body>
                          <h1>Chapter 1: Foundations</h1>
                          <p>First chapter opening paragraph.</p>
                          <img src="../images/fig1.png" alt="Optics Diagram"/>
                        </body></html>
                    """.trimIndent().toByteArray(),
                    "OEBPS/text/ch2.xhtml" to """
                        <html><body>
                          <h1>Chapter 2: Optics</h1>
                          <p>Intro before anchor.</p>
                          <h2 id="sec-reflectance">Reflectance Curve</h2>
                          <p>Carta 1300 reflectance details.</p>
                        </body></html>
                    """.trimIndent().toByteArray(),
                ),
            )

            val cacheRoot = File(tempDir, "cache")
            val result = EpubParser.parse(
                docId = "doc_epub3",
                epubFile = epubFile,
                assetCacheRootDir = cacheRoot,
            )

            assertEquals("Designing for Paper", result.document.title)
            assertEquals("Ada Lovelace", result.document.author)
            assertEquals("9780131103627", result.isbn)
            assertNotNull(result.extractedCoverFile)
            assertTrue(result.extractedCoverFile!!.exists())

            val blocks = result.document.blocks
            val extractedImg = blocks.filterIsInstance<DocBlock.ImageBlock>().first()
            assertNotNull(extractedImg.localPath)
            assertTrue(File(extractedImg.localPath!!).exists())
            assertEquals(400, extractedImg.intrinsicWidth)
            assertEquals(200, extractedImg.intrinsicHeight)

            val toc = result.document.toc
            assertEquals(3, toc.size)
            assertEquals("Chapter 1: Foundations", toc[0].title)
            assertEquals(0, toc[0].blockIndex)
            assertEquals(0, toc[0].depth)

            assertEquals(DocBlock.PageBreak, blocks[3])
            assertEquals("Chapter 2: Optics", toc[1].title)
            assertEquals(4, toc[1].blockIndex)

            assertEquals("Reflectance Curve", toc[2].title)
            assertEquals(1, toc[2].depth)
            val targetHeading = blocks[toc[2].blockIndex] as DocBlock.Heading
            assertEquals("Reflectance Curve", targetHeading.text.plainText)
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun epubParser_parsesEpub2NcxAndSvgWrappedCoverAndBlocksZipSlip() {
        val tempDir = Files.createTempDirectory("epub2_test").toFile()
        try {
            val epubFile = File(tempDir, "sample2.epub")
            val coverBytes = makeValidPngHeader(width = 300, height = 450)

            writeZip(
                epubFile,
                mapOf(
                    "META-INF/container.xml" to """
                        <container version="1.0">
                          <rootfiles><rootfile full-path="OPS/package.opf"/></rootfiles>
                        </container>
                    """.trimIndent().toByteArray(),
                    "OPS/package.opf" to """
                        <package version="2.0">
                          <metadata>
                            <dc:title>Classic EPUB2</dc:title>
                            <meta name="cover" content="cover-page"/>
                          </metadata>
                          <manifest>
                            <item id="ncx" href="toc.ncx" media-type="application/x-dtbncx+xml"/>
                            <item id="cover-page" href="cover.xhtml" media-type="application/xhtml+xml"/>
                            <item id="cover-jpg" href="img/cover.png" media-type="image/png"/>
                            <item id="c1" href="ch%201.xhtml" media-type="application/xhtml+xml"/>
                          </manifest>
                          <spine toc="ncx">
                            <itemref idref="c1"/>
                          </spine>
                        </package>
                    """.trimIndent().toByteArray(),
                    "OPS/cover.xhtml" to """
                        <html><body>
                          <svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 300 450">
                            <image width="300" height="450" xlink:href="img/cover.png"/>
                          </svg>
                        </body></html>
                    """.trimIndent().toByteArray(),
                    "OPS/img/cover.png" to coverBytes,
                    "OPS/toc.ncx" to """
                        <!DOCTYPE ncx PUBLIC "-//NISO//DTD ncx 2005-1//EN" "http://www.daisy.org/z3986/2005/ncx-2005-1.dtd">
                        <ncx version="2005-1">
                          <navMap>
                            <navPoint id="np-1" playOrder="1">
                              <navLabel><text>Part One &amp; Intro</text></navLabel>
                              <content src="ch%201.xhtml#p2"/>
                            </navPoint>
                          </navMap>
                        </ncx>
                    """.trimIndent().toByteArray(),
                    "OPS/ch 1.xhtml" to """
                        <html><body>
                          <p>Lead paragraph.</p>
                          <p id="p2">Anchored second paragraph.</p>
                          <img src="../../../../etc/passwd"/>
                        </body></html>
                    """.trimIndent().toByteArray(),
                ),
            )

            val cacheRoot = File(tempDir, "assets")
            val result = EpubParser.parse(
                docId = "doc_epub2",
                epubFile = epubFile,
                assetCacheRootDir = cacheRoot,
            )

            assertEquals("Classic EPUB2", result.document.title)
            assertNotNull(result.extractedCoverFile)
            assertEquals(1, result.document.toc.size)
            assertEquals("Part One & Intro", result.document.toc[0].title)
            assertEquals(1, result.document.toc[0].blockIndex)
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun unwrapSvgCoverImages_handlesLargePathDiagramsSelfClosingSvgAndEscapesQuotedAttributes() {
        val manyPaths = (1..1_500).joinToString("\n") { idx ->
            """<path d="M0,${idx % 100} L100,${(idx * 3) % 100} Z" fill="black"/>"""
        }
        val html = """
            <html><body>
              <svg class="spacer" width="10" height="10"/>
              <svg viewBox="0 0 100 100">$manyPaths</svg>
              <svg viewBox="0 0 300 450">
                <g><image xlink:href="cover.png&quot; alt=&quot;injected"/></g>
              </svg>
              <p>Body paragraph after SVGs.</p>
            </body></html>
        """.trimIndent()

        val startNs = System.nanoTime()
        val unwrapped = EpubParser.unwrapSvgCoverImages(html)
        val parsed = HtmlBlockParser.parseBlocks(unwrapped)
        val elapsedMs = (System.nanoTime() - startNs) / 1_000_000L

        assertTrue("Expected bounded SVG unwrap (<5000ms), took ${elapsedMs}ms", elapsedMs < 5_000L)
        assertTrue("Expected cover SVG to unwrap to <img>", unwrapped.contains("<img src=\"cover.png"))
        val images = parsed.blocks.filterIsInstance<DocBlock.ImageBlock>()
        assertEquals(1, images.size)
        assertEquals("cover.png\" alt=\"injected", images[0].src)
        assertNull(images[0].alt)
        val paragraphs = parsed.blocks.filterIsInstance<DocBlock.Paragraph>()
        assertEquals(1, paragraphs.size)
        assertEquals("Body paragraph after SVGs.", paragraphs[0].text.plainText)
    }

    @Test
    fun extractCoverOnly_sanitizesExtensionlessPathWithDotInFolderAndDeepXmlStaysBounded() {
        val tempDir = Files.createTempDirectory("epub_bounds_test").toFile()
        try {
            val epubFile = File(tempDir, "dotted_cover.epub")
            val deepOpen = "<div>".repeat(1_200)
            val deepClose = "</div>".repeat(1_200)
            writeZip(
                epubFile,
                mapOf(
                    "META-INF/container.xml" to """<container><rootfiles><rootfile full-path="OEBPS/v1.0/content.opf"/></rootfiles></container>""".toByteArray(),
                    "OEBPS/v1.0/content.opf" to """
                        <package version="3.0">
                          <metadata><dc:title>Deep Nav Book</dc:title></metadata>
                          <manifest>
                            <item id="nav" href="nav.xhtml" media-type="application/xhtml+xml" properties="nav"/>
                            <item id="cov" href="cover" media-type="image/png" properties="cover-image"/>
                            <item id="c1" href="ch1.xhtml" media-type="application/xhtml+xml"/>
                          </manifest>
                          <spine><itemref idref="c1"/></spine>
                        </package>
                    """.trimIndent().toByteArray(),
                    "OEBPS/v1.0/cover" to makeValidPngHeader(240, 360),
                    "OEBPS/v1.0/nav.xhtml" to """<html><body><nav epub:type="toc">$deepOpen<ol><li><a href="ch1.xhtml">Ch 1</a></li></ol>$deepClose</nav></body></html>""".toByteArray(),
                    "OEBPS/v1.0/ch1.xhtml" to """<html><body><h1>Ch 1</h1><p>Content</p></body></html>""".toByteArray(),
                ),
            )

            val cacheRoot = File(tempDir, "cache")
            val cover = EpubParser.extractCoverOnly("doc_dot", epubFile, cacheRoot)
            assertNotNull(cover)
            assertEquals("cover.img", cover!!.name)
            assertTrue(cover.exists())

            // Deeply nested nav XML (>1,000 levels) parses without StackOverflowError
            val parsed = EpubParser.parse("doc_dot", epubFile, cacheRoot)
            assertEquals("Deep Nav Book", parsed.document.title)

            // Oversized cover stream (>16 MB) is rejected cleanly by extractCoverOnly
            val hugeCoverEpub = File(tempDir, "huge_cover.epub")
            ZipOutputStream(hugeCoverEpub.outputStream()).use { zos ->
                zos.putNextEntry(ZipEntry("META-INF/container.xml"))
                zos.write("""<container><rootfiles><rootfile full-path="content.opf"/></rootfiles></container>""".toByteArray())
                zos.closeEntry()
                zos.putNextEntry(ZipEntry("content.opf"))
                zos.write(
                    """
                    <package version="3.0">
                      <metadata><dc:title>Huge Cover</dc:title></metadata>
                      <manifest>
                        <item id="cov" href="cover.png" media-type="image/png" properties="cover-image"/>
                        <item id="c1" href="ch1.xhtml" media-type="application/xhtml+xml"/>
                      </manifest>
                      <spine><itemref idref="c1"/></spine>
                    </package>
                    """.trimIndent().toByteArray(),
                )
                zos.closeEntry()
                zos.putNextEntry(ZipEntry("ch1.xhtml"))
                zos.write("<html><body><p>Hi</p></body></html>".toByteArray())
                zos.closeEntry()
                zos.putNextEntry(ZipEntry("cover.png"))
                val zeroChunk = ByteArray(65_536)
                repeat(258) { // ~16.9 MB > MAX_SINGLE_ASSET_BYTES (16 MB)
                    zos.write(zeroChunk)
                }
                zos.closeEntry()
            }
            assertNull(EpubParser.extractCoverOnly("doc_huge_cov", hugeCoverEpub, cacheRoot))
        } finally {
            tempDir.deleteRecursively()
        }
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
        val tempDir = Files.createTempDirectory("gif_edge_cases").toFile()
        try {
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
            val oversizedPng = makeValidPngHeader(100, 100) + ByteArray(2_048)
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
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun epubParser_marksAnimatedGifAndWebpBlocksAndRetainsSiblingForPlayback() {
        val tempDir = Files.createTempDirectory("epub_anim_test").toFile()
        try {
            val epubFile = File(tempDir, "animated_book.epub")
            val animGif = ReaderTestFixtures.makeValidGif89a(width = 300, height = 200, frameCount = 2)
            val staticGif = ReaderTestFixtures.makeValidGif89a(width = 240, height = 160, frameCount = 1)
            val animWebp = ReaderTestFixtures.makeValidWebpVp8x(width = 400, height = 300, animated = true)

            writeZip(
                epubFile,
                mapOf(
                    "META-INF/container.xml" to """<container><rootfiles><rootfile full-path="content.opf"/></rootfiles></container>""".toByteArray(),
                    "content.opf" to """
                        <package version="3.0">
                          <metadata><dc:title>Animated EPUB</dc:title></metadata>
                          <manifest>
                            <item id="g1" href="img/loop.gif" media-type="image/gif"/>
                            <item id="g2" href="img/static.gif" media-type="image/gif"/>
                            <item id="w1" href="img/loop.webp" media-type="image/webp"/>
                            <item id="c1" href="ch1.xhtml" media-type="application/xhtml+xml"/>
                          </manifest>
                          <spine><itemref idref="c1"/></spine>
                        </package>
                    """.trimIndent().toByteArray(),
                    "img/loop.gif" to animGif,
                    "img/static.gif" to staticGif,
                    "img/loop.webp" to animWebp,
                    "ch1.xhtml" to """
                        <html><body>
                          <img src="img/loop.gif" alt="Loop GIF"/>
                          <img src="img/static.gif" alt="Static GIF"/>
                          <img src="img/loop.webp" alt="Loop WebP"/>
                        </body></html>
                    """.trimIndent().toByteArray(),
                ),
            )

            val cacheRoot = File(tempDir, "cache")
            val firstParse = EpubParser.parse("doc_anim_epub", epubFile, cacheRoot)
            val imgs = firstParse.document.blocks.filterIsInstance<DocBlock.ImageBlock>()
            assertEquals(3, imgs.size)
            assertTrue(imgs[0].isAnimated)
            assertFalse("1-frame GIF in EPUB must stay non-animated", imgs[1].isAnimated)
            assertTrue(imgs[2].isAnimated)

            // Transcoding via MonochromeArtworkRepository keeps animated siblings while deleting static source
            val repo = com.epod.reader.data.MonochromeArtworkRepository(
                coversDir = File(tempDir, "covers"),
                assetDownloader = FakeAssetDownloader(),
            )
            val rawLoopGifFile = File(imgs[0].localPath!!)
            val rawStaticGifFile = File(imgs[1].localPath!!)
            val rawLoopWebpFile = File(imgs[2].localPath!!)

            val monoLoopGif = repo.transcodeLocalImageInPlaceOrSibling(rawLoopGifFile)
            val monoStaticGif = repo.transcodeLocalImageInPlaceOrSibling(rawStaticGifFile)
            val monoLoopWebp = repo.transcodeLocalImageInPlaceOrSibling(rawLoopWebpFile)

            assertNotNull(monoLoopGif)
            assertTrue("Animated GIF original must be preserved alongside .v2.png", rawLoopGifFile.exists())
            assertNotNull(monoStaticGif)
            assertFalse("Static 1-frame GIF source should be cleaned up after .v2.png transcode", rawStaticGifFile.exists())
            assertNotNull(monoLoopWebp)
            assertTrue("Animated WebP original must be preserved alongside .v2.png", rawLoopWebpFile.exists())

            // Re-parsing EPUB after .v2.png siblings exist still preserves isAnimated flags!
            val secondParse = EpubParser.parse("doc_anim_epub", epubFile, cacheRoot)
            val imgs2 = secondParse.document.blocks.filterIsInstance<DocBlock.ImageBlock>()
            assertTrue(imgs2[0].isAnimated)
            assertTrue(imgs2[0].localPath!!.endsWith(".v2.png"))
            assertFalse(imgs2[1].isAnimated)
            assertTrue(imgs2[2].isAnimated)
        } finally {
            tempDir.deleteRecursively()
        }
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

        val tempDir = Files.createTempDirectory("cdm_bounds_test").toFile()
        try {
            val downloader = FakeAssetDownloader()
            val dao = com.epod.reader.testutil.InMemoryReaderDocumentDao()
            val artwork = com.epod.reader.data.MonochromeArtworkRepository(File(tempDir, "covers"), downloader)
            val dm = com.epod.reader.data.ContentDownloadManager(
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
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun parsedDocument_withArticleHeaderPrependsTitleMetaRuleDeduplicatesLeadingHeadingAndShiftsToc() {
        // 1. Matching leading H1 (with different case + extra whitespace) remaps TOC[0] to cleanTitle at index 0 and shifts remaining TOC by headerBlocks.size - 1
        val h1Parsed = HtmlBlockParser.parseDocument(
            docId = "art_h1",
            title = "E-Ink Typography",
            author = "Alice",
            html = """
                <h1>  e-ink   typography </h1>
                <p>Opening paragraph.</p>
                <h2>Section One</h2>
                <p>Section body.</p>
            """.trimIndent(),
        )
        val withH1Dedup = h1Parsed.withArticleHeader(
            title = "E-Ink Typography",
            metaLine = "Blog · Alice · Nov 18 · 4 min",
        )
        assertEquals(6, withH1Dedup.blocks.size)
        assertEquals(DocBlock.Heading(1, RichText.plain("E-Ink Typography")), withH1Dedup.blocks[0])
        assertEquals(DocBlock.ArticleMeta(RichText.plain("Blog · Alice · Nov 18 · 4 min")), withH1Dedup.blocks[1])
        assertEquals(DocBlock.ArticleHeaderRule, withH1Dedup.blocks[2])
        assertEquals("Opening paragraph.", (withH1Dedup.blocks[3] as DocBlock.Paragraph).text.plainText)
        assertEquals("Section One", (withH1Dedup.blocks[4] as DocBlock.Heading).text.plainText)
        assertEquals(2, withH1Dedup.toc.size)
        assertEquals("E-Ink Typography", withH1Dedup.toc[0].title)
        assertEquals(0, withH1Dedup.toc[0].blockIndex)
        assertEquals(0, withH1Dedup.toc[0].charOffset)
        assertEquals("Section One", withH1Dedup.toc[1].title)
        assertEquals(4, withH1Dedup.toc[1].blockIndex)

        // 2. Matching leading H2 is also deduplicated while remapping its TOC entry to index 0
        val h2Parsed = HtmlBlockParser.parseDocument(
            docId = "art_h2",
            title = "Subheading Title",
            author = null,
            html = """<h2>  subheading   title </h2><p>Body.</p>""",
        ).withArticleHeader(title = "Subheading Title", metaLine = "2 min")
        assertEquals(4, h2Parsed.blocks.size)
        assertEquals("Body.", (h2Parsed.blocks[3] as DocBlock.Paragraph).text.plainText)
        assertEquals(1, h2Parsed.toc.size)
        assertEquals("Subheading Title", h2Parsed.toc[0].title)
        assertEquals(0, h2Parsed.toc[0].blockIndex)
        assertEquals(0, h2Parsed.toc[0].charOffset)

        // 3. Non-matching leading H1 and matching leading H3 are preserved; all TOC indices shift by headerBlocks.size
        val h3Parsed = HtmlBlockParser.parseDocument(
            docId = "art_h3",
            title = "Article Title",
            author = null,
            html = """<h3>Article Title</h3><p>Body.</p><h2>Next Section</h2><p>More.</p>""",
        ).withArticleHeader(title = "Article Title", metaLine = "3 min")
        assertEquals(7, h3Parsed.blocks.size)
        assertEquals(DocBlock.Heading(3, RichText.plain("Article Title")), h3Parsed.blocks[3])
        assertEquals(2, h3Parsed.toc.size)
        assertEquals(3, h3Parsed.toc[0].blockIndex)
        assertEquals(5, h3Parsed.toc[1].blockIndex)

        val nonMatchingH1 = HtmlBlockParser.parseDocument(
            docId = "art_diff_h1",
            title = "Article Title",
            author = null,
            html = """<h1>Different Intro Heading</h1><p>Body.</p>""",
        ).withArticleHeader(title = "Article Title", metaLine = null)
        assertEquals(4, nonMatchingH1.blocks.size)
        assertEquals(DocBlock.Heading(1, RichText.plain("Article Title")), nonMatchingH1.blocks[0])
        assertEquals(DocBlock.ArticleHeaderRule, nonMatchingH1.blocks[1])
        assertEquals("Different Intro Heading", (nonMatchingH1.blocks[2] as DocBlock.Heading).text.plainText)
        assertEquals(2, nonMatchingH1.toc.single().blockIndex)

        // 4. Blank title with non-blank meta omits Heading(1), preserves leading heading, shifts TOC by 2
        val blankTitle = HtmlBlockParser.parseDocument(
            docId = "art_blank_title",
            title = "",
            author = null,
            html = """<h1>Lead</h1><p>Body.</p>""",
        ).withArticleHeader(title = "   ", metaLine = "Feed · 1 min")
        assertEquals(4, blankTitle.blocks.size)
        assertEquals(DocBlock.ArticleMeta(RichText.plain("Feed · 1 min")), blankTitle.blocks[0])
        assertEquals(DocBlock.ArticleHeaderRule, blankTitle.blocks[1])
        assertEquals(2, blankTitle.toc.single().blockIndex)

        // 5. Empty blocks document prepends title, meta, and rule cleanly
        val emptyDoc = ParsedDocument.create(
            docId = "art_empty",
            title = "Empty Body Article",
            author = null,
            blocks = emptyList(),
        ).withArticleHeader(title = "Empty Body Article", metaLine = "Feed · 1 min")
        assertEquals(3, emptyDoc.blocks.size)
        assertEquals(DocBlock.Heading(1, RichText.plain("Empty Body Article")), emptyDoc.blocks[0])
        assertEquals(DocBlock.ArticleMeta(RichText.plain("Feed · 1 min")), emptyDoc.blocks[1])
        assertEquals(DocBlock.ArticleHeaderRule, emptyDoc.blocks[2])
        assertTrue(emptyDoc.toc.isEmpty())

        // 6. Blank title + blank/null meta returns document unchanged
        val untouched = h1Parsed.withArticleHeader(title = "  ", metaLine = "  ")
        assertEquals(h1Parsed, untouched)
    }

    @Test
    fun contentDownloadManager_loadParsedDocumentUsesParsedTotalCharsWhenDocCharCountIsZero() = runTest {
        val tempDir = Files.createTempDirectory("cdm_header_chars_test").toFile()
        try {
            val downloader = FakeAssetDownloader()
            val dao = com.epod.reader.testutil.InMemoryReaderDocumentDao()
            val artwork = com.epod.reader.data.MonochromeArtworkRepository(File(tempDir, "covers"), downloader)
            val dm = com.epod.reader.data.ContentDownloadManager(
                filesRootDir = File(tempDir, "files"),
                cacheRootDir = File(tempDir, "cache"),
                assetDownloader = downloader,
                resolveBackend = { _, _ -> null },
                documentDao = dao,
                artworkRepository = artwork,
            )
            val bodyText = "Word ".repeat(1_280).trim() // ~6,399 chars
            val htmlFile = File(tempDir, "zero_char_count.html").apply {
                writeText("<p>$bodyText</p>")
            }
            val doc = com.epod.reader.data.ReaderDocumentEntity(
                id = "art_zero_chars",
                kind = com.epod.reader.data.DocumentKinds.ARTICLE,
                location = com.epod.reader.data.DocumentLocations.FEED,
                title = "First Open Article",
                sourceName = "Journal",
                charCount = 0,
                wordCount = 0,
                readingMinutes = 0,
                isDownloaded = true,
                localContentPath = htmlFile.absolutePath,
            )

            val parsed = dm.loadParsedDocument(
                doc = doc,
                readingCharsPerMinute = 1_280f,
                nowEpochMs = 1_795_003_200_000L,
            )
            val meta = parsed.blocks[1] as DocBlock.ArticleMeta
            assertEquals("Journal · 5 min", meta.text.plainText)
        } finally {
            tempDir.deleteRecursively()
        }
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
    fun parsedDocument_withArticleHeaderSetsValidTitleLinkUrlAndLoadParsedDocumentPassesSourceUrl() = runTest {
        val baseDoc = HtmlBlockParser.parseDocument(
            docId = "art_link_hdr",
            title = "Original Title",
            author = "Alice",
            html = "<h1>Original Title</h1><p>Read <a href=\"/more\">more</a>.</p>",
            baseUrl = "https://news.example.com/2026/story",
        )
        val withValidUrl = baseDoc.withArticleHeader(
            title = "Original Title",
            metaLine = "News · 2 min",
            titleUrl = "https://news.example.com/2026/story",
        )
        val headerHeading = withValidUrl.blocks[0] as DocBlock.Heading
        assertEquals("https://news.example.com/2026/story", headerHeading.linkUrl)
        val bodyPara = withValidUrl.blocks[3] as DocBlock.Paragraph
        assertEquals(
            listOf(InlineLinkSpan(5, 9, "https://news.example.com/more")),
            bodyPara.text.links,
        )

        val withUnsafeUrl = baseDoc.withArticleHeader(
            title = "Original Title",
            metaLine = "News · 2 min",
            titleUrl = "javascript:alert(1)",
        )
        assertNull((withUnsafeUrl.blocks[0] as DocBlock.Heading).linkUrl)

        // End-to-end through ContentDownloadManager.loadParsedDocument
        val tempDir = Files.createTempDirectory("cdm_links_test").toFile()
        try {
            val downloader = FakeAssetDownloader()
            val dao = com.epod.reader.testutil.InMemoryReaderDocumentDao()
            val artwork = com.epod.reader.data.MonochromeArtworkRepository(File(tempDir, "covers"), downloader)
            val dm = com.epod.reader.data.ContentDownloadManager(
                filesRootDir = File(tempDir, "files"),
                cacheRootDir = File(tempDir, "cache"),
                assetDownloader = downloader,
                resolveBackend = { _, _ -> null },
                documentDao = dao,
                artworkRepository = artwork,
            )
            val htmlFile = File(tempDir, "linked_article.html").apply {
                writeText("<p>Visit <a href=\"/docs\">docs</a>.</p>")
            }
            val doc = com.epod.reader.data.ReaderDocumentEntity(
                id = "art_src_url",
                kind = com.epod.reader.data.DocumentKinds.ARTICLE,
                location = com.epod.reader.data.DocumentLocations.LATER,
                title = "Linked Article",
                sourceName = "Example",
                sourceUrl = "https://example.com/posts/1",
                isDownloaded = true,
                localContentPath = htmlFile.absolutePath,
            )
            val loaded = dm.loadParsedDocument(doc)
            assertEquals("https://example.com/posts/1", (loaded.blocks[0] as DocBlock.Heading).linkUrl)
            val loadedPara = loaded.blocks.filterIsInstance<DocBlock.Paragraph>().single()
            assertEquals(
                listOf(InlineLinkSpan(6, 10, "https://example.com/docs")),
                loadedPara.text.links,
            )
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun htmlBlockParser_assignsQuoteGroupIdsForMultiParagraphNestedAndSeparateBlockquotes() {
        val html = """
            <blockquote>
              <p>First quote paragraph one.</p>
              <p>First quote paragraph two.</p>
            </blockquote>
            <p>Intervening paragraph.</p>
            <blockquote>
              <p>Second quote outer start.</p>
              <blockquote><p>Second quote nested inner.</p></blockquote>
              <p>Second quote outer end.</p>
            </blockquote>
            <blockquote><p>Third quote immediately after second.</p></blockquote>
        """.trimIndent()

        val blocks = HtmlBlockParser.parseBlocks(html).blocks
        val quotes = blocks.filterIsInstance<DocBlock.Blockquote>()
        assertEquals(6, quotes.size)

        // Multi-paragraph first blockquote shares one non-zero quoteGroupId
        assertTrue(quotes[0].quoteGroupId > 0)
        assertEquals(quotes[0].quoteGroupId, quotes[1].quoteGroupId)

        // Intervening paragraph sits between group 1 and group 2
        assertTrue(blocks[2] is DocBlock.Paragraph)

        // Nested blockquote inside second blockquote keeps a single consistent quoteGroupId
        assertTrue(quotes[2].quoteGroupId > 0)
        assertFalse(quotes[2].quoteGroupId == quotes[0].quoteGroupId)
        assertEquals(quotes[2].quoteGroupId, quotes[3].quoteGroupId)
        assertEquals(quotes[2].quoteGroupId, quotes[4].quoteGroupId)

        // Adjacent third blockquote gets a distinct non-zero quoteGroupId
        assertTrue(quotes[5].quoteGroupId > 0)
        assertFalse(quotes[5].quoteGroupId == quotes[2].quoteGroupId)
    }

    @Test
    fun `rawText script and style require valid closing tag boundaries and do not leak on prefix matches`() {
        val html = """
            <html><body>
            <script>
              const tpl = "<script-template>bad</script-template>";
              const other = "</scripture>";
              window.__LEAK__ = "MUST_NOT_APPEAR";
            </script>
            <style>
              .box::after { content: "</styles> </stylesheet>"; }
              body { color: red; }
            </style>
            <p>Clean visible paragraph.</p>
            </body></html>
        """.trimIndent()

        val doc = HtmlBlockParser.parseDocument(
            docId = "raw_boundary",
            title = "Raw Boundary",
            author = null,
            html = html,
        )
        assertEquals(1, doc.blocks.size)
        val para = doc.blocks.single() as DocBlock.Paragraph
        assertEquals("Clean visible paragraph.", para.text.plainText)
        assertFalse(para.text.plainText.contains("MUST_NOT_APPEAR"))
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
    fun `EpubParser skips overlong entry names, finds OPF via ZipEntryIndex, and rejects archives over 25k entries`() {
        val tempRoot = java.nio.file.Files.createTempDirectory("epub_bounds_test").toFile()
        try {
            val overlongName = "OEBPS/" + "x".repeat(1_100) + ".xhtml"
            val validEpubFile = File(tempRoot, "overlong_entry.epub")
            writeZip(
                validEpubFile,
                linkedMapOf(
                    overlongName to "<html/>".toByteArray(),
                    "OEBPS/content.opf" to """
                        <?xml version="1.0" encoding="UTF-8"?>
                        <package version="3.0" xmlns="http://www.idpf.org/2007/opf">
                          <metadata xmlns:dc="http://purl.org/dc/elements/1.1/">
                            <dc:title>Fallback OPF Lookup</dc:title>
                          </metadata>
                          <manifest>
                            <item id="c1" href="ch1.xhtml" media-type="application/xhtml+xml"/>
                          </manifest>
                          <spine><itemref idref="c1"/></spine>
                        </package>
                    """.trimIndent().toByteArray(),
                    "OEBPS/ch1.xhtml" to "<html><body><p>Hello from indexed OPF.</p></body></html>".toByteArray(),
                ),
            )
            val okResult = EpubParser.parse(
                docId = "opf_index_doc",
                epubFile = validEpubFile,
                assetCacheRootDir = File(tempRoot, "assets"),
            )
            assertEquals("Fallback OPF Lookup", okResult.document.title)
            assertEquals(1, okResult.document.blocks.size)

            // Archive with 25,001 entries must throw IllegalArgumentException
            val bombZipFile = File(tempRoot, "too_many_entries.epub")
            java.util.zip.ZipOutputStream(bombZipFile.outputStream().buffered()).use { zos ->
                zos.setLevel(java.util.zip.Deflater.NO_COMPRESSION)
                for (idx in 0..EpubParser.MAX_ZIP_ENTRIES) {
                    zos.putNextEntry(java.util.zip.ZipEntry("e/$idx.txt"))
                    zos.closeEntry()
                }
            }
            var threwTooMany = false
            try {
                EpubParser.parse(
                    docId = "bomb_doc",
                    epubFile = bombZipFile,
                    assetCacheRootDir = File(tempRoot, "assets_bomb"),
                )
            } catch (_: IllegalArgumentException) {
                threwTooMany = true
            }
            assertTrue("Archive exceeding MAX_ZIP_ENTRIES must throw IllegalArgumentException", threwTooMany)
        } finally {
            tempRoot.deleteRecursively()
        }
    }

    @Test
    fun `EpubParser parses Calibre EPUB2 and EPUB3 series metadata including prequels, entity decoding, and bounds`() {
        val tempRoot = Files.createTempDirectory("epub_series_parse_test").toFile()
        try {
            // 1. Calibre EPUB 2 OPF with XML entities and prequel float index 0.5
            val epub2Opf = """
                <?xml version="1.0" encoding="UTF-8"?>
                <package version="2.0" xmlns="http://www.idpf.org/2007/opf">
                  <metadata xmlns:dc="http://purl.org/dc/elements/1.1/">
                    <dc:title>Edgedancer</dc:title>
                    <meta name="calibre:series" content="The &quot;Stormlight&quot; Archive"/>
                    <meta name="calibre:series_index" content="2.5"/>
                  </metadata>
                </package>
            """.trimIndent()
            val parsedEpub2Meta = EpubParser.parseOpfSeriesMetadata(epub2Opf)
            assertEquals("The \"Stormlight\" Archive", parsedEpub2Meta.seriesName)
            assertEquals(2.5f, parsedEpub2Meta.seriesIndex!!, 0.001f)

            val epub2File = File(tempRoot, "epub2_series.epub")
            ReaderTestFixtures.writeMinimalEpub(
                dest = epub2File,
                title = "Dawnshard",
                seriesName = "The Stormlight Archive",
                seriesIndex = 3.5f,
                useEpub3Series = false,
            )
            val extracted2 = EpubParser.extractSeriesMetadata(epub2File)
            assertNotNull(extracted2)
            assertEquals("The Stormlight Archive", extracted2!!.seriesName)
            assertEquals(3.5f, extracted2.seriesIndex!!, 0.001f)
            val fullParsed2 = EpubParser.parse("doc_s2", epub2File, File(tempRoot, "assets_2"))
            assertEquals(extracted2, fullParsed2.seriesMetadata)

            // 2. EPUB 3 OPF: prefers explicit 'series' over 'set' collection
            val epub3PreferredOpf = """
                <?xml version="1.0" encoding="UTF-8"?>
                <package version="3.0" xmlns="http://www.idpf.org/2007/opf">
                  <metadata xmlns:dc="http://purl.org/dc/elements/1.1/">
                    <dc:title>Hero of Ages</dc:title>
                    <meta property="belongs-to-collection" id="set1">Cosmere</meta>
                    <meta refines="#set1" property="collection-type">set</meta>
                    <meta refines="#set1" property="group-position">9</meta>
                    <meta property="belongs-to-collection" id="ser1">Mistborn</meta>
                    <meta refines="#ser1" property="collection-type">series</meta>
                    <meta refines="#ser1" property="group-position">3</meta>
                  </metadata>
                </package>
            """.trimIndent()
            val parsed3Preferred = EpubParser.parseOpfSeriesMetadata(epub3PreferredOpf)
            assertEquals("Mistborn", parsed3Preferred.seriesName)
            assertEquals(3f, parsed3Preferred.seriesIndex!!, 0.001f)

            // 3. EPUB 3 missing collection-type + group-position -> accepted; set-only fallback -> accepted
            val missingTypeOpf = """
                <package version="3.0" xmlns="http://www.idpf.org/2007/opf">
                  <metadata>
                    <meta property="belongs-to-collection" id="col1">Foundation</meta>
                    <meta refines="#col1" property="group-position">2</meta>
                  </metadata>
                </package>
            """.trimIndent()
            val parsedMissingType = EpubParser.parseOpfSeriesMetadata(missingTypeOpf)
            assertEquals("Foundation", parsedMissingType.seriesName)
            assertEquals(2f, parsedMissingType.seriesIndex!!, 0.001f)

            val setFallbackOpf = """
                <package version="3.0" xmlns="http://www.idpf.org/2007/opf">
                  <metadata>
                    <meta property="belongs-to-collection" id="s1">Cosmere</meta>
                    <meta refines="#s1" property="collection-type">set</meta>
                    <meta refines="#s1" property="group-position">1</meta>
                  </metadata>
                </package>
            """.trimIndent()
            val parsedSetFallback = EpubParser.parseOpfSeriesMetadata(setFallbackOpf)
            assertEquals("Cosmere", parsedSetFallback.seriesName)
            assertEquals(1f, parsedSetFallback.seriesIndex!!, 0.001f)

            // 4. Negative / NaN indices become null while keeping series name
            val negativeIdxOpf = """
                <package version="2.0" xmlns="http://www.idpf.org/2007/opf">
                  <metadata>
                    <meta name="calibre:series" content="Broken Index Series"/>
                    <meta name="calibre:series_index" content="-1"/>
                  </metadata>
                </package>
            """.trimIndent()
            val parsedNeg = EpubParser.parseOpfSeriesMetadata(negativeIdxOpf)
            assertEquals("Broken Index Series", parsedNeg.seriesName)
            assertNull(parsedNeg.seriesIndex)

            // 5. EPUB 3 unnumbered belongs-to-collection (no collection-type or group-position) and namespace-prefixed property
            val unnumberedEpub3Opf = """
                <package version="3.0" xmlns="http://www.idpf.org/2007/opf">
                  <metadata>
                    <meta property="belongs-to-collection">Earthsea Cycle</meta>
                  </metadata>
                </package>
            """.trimIndent()
            val parsedUnnumbered = EpubParser.parseOpfSeriesMetadata(unnumberedEpub3Opf)
            assertEquals("Earthsea Cycle", parsedUnnumbered.seriesName)
            assertNull(parsedUnnumbered.seriesIndex)

            val prefixedEpub3Opf = """
                <package version="3.0" xmlns="http://www.idpf.org/2007/opf" xmlns:dcterms="http://purl.org/dc/terms/">
                  <metadata>
                    <meta property="dcterms:belongs-to-collection" id="ns1">Culture</meta>
                    <meta refines="#ns1" property="dcterms:group-position">4</meta>
                  </metadata>
                </package>
            """.trimIndent()
            val parsedPrefixed = EpubParser.parseOpfSeriesMetadata(prefixedEpub3Opf)
            assertEquals("Culture", parsedPrefixed.seriesName)
            assertEquals(4f, parsedPrefixed.seriesIndex!!, 0.001f)

            val epub3File = File(tempRoot, "epub3_series.epub")
            ReaderTestFixtures.writeMinimalEpub(
                dest = epub3File,
                title = "The Final Empire",
                seriesName = "Mistborn Era 1",
                seriesIndex = 1f,
                useEpub3Series = true,
            )
            val extracted3 = EpubParser.extractSeriesMetadata(epub3File)
            assertEquals(EpubSeriesMetadata("Mistborn Era 1", 1f), extracted3)
        } finally {
            tempRoot.deleteRecursively()
        }
    }

    @Test
    fun `EpubRemoteOpfSniffer sniffs EPUB2 and EPUB3 via Range without auth leak and handles fallbacks safely`() = runTest {
        val baseEpub2 = ReaderTestFixtures.minimalEpubBytes(
            title = "Way of Kings",
            seriesName = "Stormlight Archive",
            seriesIndex = 1f,
            useEpub3Series = false,
        )
        // Patch non-zero ZIP EOCD comment at end of archive to verify EOCD backward scan
        val comment = "trailing-eocd-comment".toByteArray(StandardCharsets.UTF_8)
        val eocdOffset = baseEpub2.size - 22
        assertEquals(0x50.toByte(), baseEpub2[eocdOffset])
        assertEquals(0x4b.toByte(), baseEpub2[eocdOffset + 1])
        assertEquals(0x05.toByte(), baseEpub2[eocdOffset + 2])
        assertEquals(0x06.toByte(), baseEpub2[eocdOffset + 3])
        val epub2WithComment = baseEpub2.copyOf(baseEpub2.size + comment.size)
        epub2WithComment[eocdOffset + 20] = (comment.size and 0xFF).toByte()
        epub2WithComment[eocdOffset + 21] = ((comment.size ushr 8) and 0xFF).toByte()
        System.arraycopy(comment, 0, epub2WithComment, baseEpub2.size, comment.size)

        val epub3Bytes = ReaderTestFixtures.minimalEpubBytes(
            title = "Words of Radiance",
            seriesName = "Stormlight Archive",
            seriesIndex = 2f,
            useEpub3Series = true,
        )

        val url2 = "https://s3.example.com/books/epub2.epub"
        val url3 = "https://s3.example.com/books/epub3.epub"
        val corruptUrl = "https://s3.example.com/books/corrupt.epub"

        val downloader = FakeAssetDownloader(
            binaryAssets = mutableMapOf(
                url2 to epub2WithComment,
                url3 to epub3Bytes,
                corruptUrl to "not-a-zip-file".toByteArray(StandardCharsets.UTF_8),
            ),
            serveRangeFromBinaryAssets = true,
        )
        val sniffer = EpubRemoteOpfSniffer(downloader)

        val res2 = sniffer.sniffSeriesMetadata(url2)
        assertEquals(EpubSeriesMetadata("Stormlight Archive", 1f), res2)

        val res3 = sniffer.sniffSeriesMetadata(url3)
        assertEquals(EpubSeriesMetadata("Stormlight Archive", 2f), res3)

        assertTrue("Expected multiple Range requests", downloader.rangeRequests.size >= 4)
        assertTrue("Sniffer must NEVER include Readwise auth header on S3 range calls", downloader.rangeRequests.all { !it.third })

        // Corrupt zip returns null without crashing
        assertNull(sniffer.sniffSeriesMetadata(corruptUrl))

        // HTTP 200 small-file fallback (when server ignores Range and returns full body)
        val ok200Downloader = FakeAssetDownloader(
            fetchRangeHandler = { _, _, _, _, includeAuth ->
                assertFalse(includeAuth)
                RangeBytesResult(statusCode = 200, bytes = epub3Bytes, totalLength = epub3Bytes.size.toLong())
            },
        )
        assertEquals(
            EpubSeriesMetadata("Stormlight Archive", 2f),
            EpubRemoteOpfSniffer(ok200Downloader).sniffSeriesMetadata(url3),
        )

        // HTTP 403 propagates BackendException so ContentDownloadManager can refresh expired S3 URL once
        val err403Downloader = FakeAssetDownloader(
            fetchRangeHandler = { _, _, _, _, _ -> throw BackendException.PermanentProtocol(403, "Expired URL") },
        )
        val caught403 = runCatching {
            EpubRemoteOpfSniffer(err403Downloader).sniffSeriesMetadata(url3)
        }.exceptionOrNull() as? BackendException.PermanentProtocol
        assertNotNull(caught403)
        assertEquals(403, caught403!!.statusCode)
    }

    @Test
    fun `EpubRemoteOpfSniffer outcome distinguishes Found, PermanentNoMetadata, and TransientFailure`() = runTest {
        val epubBytes = ReaderTestFixtures.minimalEpubBytes(
            title = "Oathbringer",
            seriesName = "Stormlight Archive",
            seriesIndex = 3f,
            useEpub3Series = true,
        )
        val noOpfZipBytes = java.io.ByteArrayOutputStream().also { out ->
            ReaderTestFixtures.writeZip(out, mapOf("mimetype" to "application/epub+zip".toByteArray()))
        }.toByteArray()

        val validUrl = "https://s3.example.com/books/valid.epub"
        val corruptUrl = "https://s3.example.com/books/corrupt.epub"
        val noOpfUrl = "https://s3.example.com/books/noopf.epub"

        val sniffer = EpubRemoteOpfSniffer(
            FakeAssetDownloader(
                binaryAssets = mutableMapOf(
                    validUrl to epubBytes,
                    corruptUrl to "not-a-zip".toByteArray(StandardCharsets.UTF_8),
                    noOpfUrl to noOpfZipBytes,
                ),
                serveRangeFromBinaryAssets = true,
            ),
        )

        val found = sniffer.sniffSeriesMetadataOutcome(validUrl)
        assertTrue(found is EpubRemoteOpfSniffer.SeriesSniffOutcome.Found)
        assertEquals(EpubSeriesMetadata("Stormlight Archive", 3f), (found as EpubRemoteOpfSniffer.SeriesSniffOutcome.Found).metadata)

        assertTrue(sniffer.sniffSeriesMetadataOutcome("   ") is EpubRemoteOpfSniffer.SeriesSniffOutcome.PermanentNoMetadata)
        assertTrue(sniffer.sniffSeriesMetadataOutcome(corruptUrl) is EpubRemoteOpfSniffer.SeriesSniffOutcome.PermanentNoMetadata)
        assertTrue(sniffer.sniffSeriesMetadataOutcome(noOpfUrl) is EpubRemoteOpfSniffer.SeriesSniffOutcome.PermanentNoMetadata)

        // Null result (non-Range 200 > 1 MB or 416) -> PermanentNoMetadata
        val oversized200Sniffer = EpubRemoteOpfSniffer(
            FakeAssetDownloader(fetchRangeHandler = { _, _, _, _, _ -> null }),
        )
        assertTrue(oversized200Sniffer.sniffSeriesMetadataOutcome(validUrl) is EpubRemoteOpfSniffer.SeriesSniffOutcome.PermanentNoMetadata)

        // 404 / 410 / 413 -> PermanentNoMetadata
        for (code in listOf(404, 410, 413)) {
            val permSniffer = EpubRemoteOpfSniffer(
                FakeAssetDownloader(fetchRangeHandler = { _, _, _, _, _ -> throw BackendException.PermanentProtocol(code, "HTTP $code") }),
            )
            assertTrue(
                "Expected PermanentNoMetadata for $code",
                permSniffer.sniffSeriesMetadataOutcome(validUrl) is EpubRemoteOpfSniffer.SeriesSniffOutcome.PermanentNoMetadata,
            )
        }

        // 503, 429, 401, Network, IOException -> TransientFailure
        val transientExceptions = listOf(
            BackendException.TransientServer(503, "503"),
            BackendException.RateLimited(1_000L, "429"),
            BackendException.Unauthorized(401, "401"),
            BackendException.Network("Timeout"),
            IOException("Socket reset"),
        )
        for (ex in transientExceptions) {
            val transSniffer = EpubRemoteOpfSniffer(
                FakeAssetDownloader(fetchRangeHandler = { _, _, _, _, _ -> throw ex }),
            )
            assertTrue(
                "Expected TransientFailure for ${ex::class.simpleName}",
                transSniffer.sniffSeriesMetadataOutcome(validUrl) is EpubRemoteOpfSniffer.SeriesSniffOutcome.TransientFailure,
            )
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
        val tempDir = Files.createTempDirectory("cdm_backfill_src_test").toFile()
        try {
            val legacyDoc = com.epod.reader.data.ReaderDocumentEntity(
                id = "art_legacy",
                kind = com.epod.reader.data.DocumentKinds.ARTICLE,
                location = com.epod.reader.data.DocumentLocations.LATER,
                title = "Legacy Article",
                sourceUrl = null,
                isDownloaded = true,
            )
            val populatedDoc = com.epod.reader.data.ReaderDocumentEntity(
                id = "art_populated",
                kind = com.epod.reader.data.DocumentKinds.ARTICLE,
                location = com.epod.reader.data.DocumentLocations.LATER,
                title = "Populated Article",
                sourceUrl = "https://existing.example.com/post",
                isDownloaded = true,
            )
            val bookDoc = com.epod.reader.data.ReaderDocumentEntity(
                id = "book_legacy",
                kind = com.epod.reader.data.DocumentKinds.BOOK,
                location = com.epod.reader.data.DocumentLocations.LATER,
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
            val artwork = com.epod.reader.data.MonochromeArtworkRepository(File(tempDir, "covers"), downloader)
            val dm = com.epod.reader.data.ContentDownloadManager(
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
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun contentDownloadManager_backfillMissingSourceUrlAbortsOnGenerationChangeAndRethrowsCancellation() = runTest {
        val tempDir = Files.createTempDirectory("cdm_backfill_gen_cancel_test").toFile()
        try {
            val legacyDoc = com.epod.reader.data.ReaderDocumentEntity(
                id = "art_gen",
                kind = com.epod.reader.data.DocumentKinds.ARTICLE,
                location = com.epod.reader.data.DocumentLocations.LATER,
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
            val artwork = com.epod.reader.data.MonochromeArtworkRepository(File(tempDir, "covers"), downloader)
            val dm = com.epod.reader.data.ContentDownloadManager(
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
            val cancelDm = com.epod.reader.data.ContentDownloadManager(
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
        } finally {
            tempDir.deleteRecursively()
        }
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
    fun epubParser_extractsPiranesiCssAndPreservesInlineAndBlockStyles() {
        val tempDir = Files.createTempDirectory("epub_css_test").toFile()
        try {
            val epubFile = File(tempDir, "piranesi_styled.epub")
            val css = """
                body { font-size: 100%; text-align: left; margin-left: 1em; margin-right: 1em; color: #000; }
                p { font-size: 100%; margin-top: 0px; margin-bottom: 0px; text-indent: 1em; }
                p+p { font-size: 100%; margin-top: 0px; margin-bottom: 0px; text-indent: 1em; text-align: justify; }
                .small_caps { font-size: 75%; text-transform: uppercase; }
                .h1 { font-size: 120%; text-indent: 0em; margin-top: 1.25em; margin-bottom: 0.25em; text-align: left; font-weight: normal; }
                .noindentb { font-size: 100%; text-indent: 0em; margin-top: 0em; margin-bottom: 1em; text-align: justify; }
                .noindent { font-size: 100%; text-indent: 0em; margin-top: 0em; margin-bottom: 0em; text-align: justify; }
                .indent { font-size: 100%; text-indent: 1em; margin-top: 0em; margin-bottom: 0em; text-align: justify; }
                .extractb { font-size: 100%; text-indent: 0em; margin-left: 1em; margin-top: 0em; margin-bottom: 1em; text-align: justify; }
                .rightb { font-size: 100%; text-indent: 0em; margin-top: 0em; margin-bottom: 1em; text-align: right; }
                .part-num { font-size: 140%; text-indent: 0em; margin-top: 3em; margin-bottom: .5em; text-align: center; font-weight: normal; }
                .part-title { font-size: 160%; text-indent: 0em; margin-top: 1em; margin-bottom: 2.5em; text-align: center; font-weight: normal; }
                .hang_1 { font-size: 100%; text-indent: -1.0em; margin-left: 2em; margin-top: 0em; margin-bottom: 0em; text-align: justify; }
            """.trimIndent()
            val partXhtml = """
                <html xmlns="http://www.w3.org/1999/xhtml">
                <head><link href="../css/style.css" rel="stylesheet" type="text/css"/></head>
                <body>
                  <section>
                    <p class="part-num"><a href="toc.xhtml#pt1">PART 1</a></p>
                    <p class="part-title"><a href="toc.xhtml#pt1">PIRANESI</a></p>
                  </section>
                </body>
                </html>
            """.trimIndent()
            val ch1Xhtml = """
                <html xmlns="http://www.w3.org/1999/xhtml" xmlns:epub="http://www.idpf.org/2007/ops">
                <head>
                  <link href="../css/style.css" rel="stylesheet" type="text/css"/>
                  <style>.sc-variant { font-variant: small-caps; }</style>
                </head>
                <body>
                  <section>
                    <p class="h1"><a epub:type="pagebreak" id="page3"/>When the Moon rose in the Third Northern Hall I went to the Ninth Vestibule</p>
                    <p class="noindentb"><span class="small_caps">entry for the first day of the fifth month</span></p>
                    <p class="noindent">When the Moon rose in the Third Northern Hall.</p>
                    <p class="indent">The Ninth Vestibule is remarkable.</p>
                    <p class="extractb">Journal extract.</p>
                    <p class="rightb">C. S. Lewis</p>
                    <p class="hang_1">No. 4 Hanging item</p>
                    <p>Note <small>tiny</small> <span class="sc-variant">SmallCaps</span> H<sub>2</sub>O x<sup>2</sup> <s>old</s></p>
                  </section>
                </body>
                </html>
            """.trimIndent()
            val opf = """
                <?xml version="1.0" encoding="utf-8"?>
                <package xmlns="http://www.idpf.org/2007/opf" version="3.0">
                  <metadata xmlns:dc="http://purl.org/dc/elements/1.1/">
                    <dc:title>Piranesi</dc:title>
                    <dc:creator>Susanna Clarke</dc:creator>
                  </metadata>
                  <manifest>
                    <item id="css" href="css/style.css" media-type="text/css"/>
                    <item id="part01" href="xhtml/part01.xhtml" media-type="application/xhtml+xml"/>
                    <item id="ch01" href="xhtml/chapter01.xhtml" media-type="application/xhtml+xml"/>
                  </manifest>
                  <spine>
                    <itemref idref="part01"/>
                    <itemref idref="ch01"/>
                  </spine>
                </package>
            """.trimIndent()

            writeZip(
                epubFile,
                mapOf(
                    "META-INF/container.xml" to """<?xml version="1.0"?><container version="1.0" xmlns="urn:oasis:names:tc:opendocument:xmlns:container"><rootfiles><rootfile full-path="OEBPS/content.opf" media-type="application/oebps-package+xml"/></rootfiles></container>""".toByteArray(),
                    "OEBPS/content.opf" to opf.toByteArray(),
                    "OEBPS/css/style.css" to css.toByteArray(),
                    "OEBPS/xhtml/part01.xhtml" to partXhtml.toByteArray(),
                    "OEBPS/xhtml/chapter01.xhtml" to ch1Xhtml.toByteArray(),
                ),
            )

            val assetDir = File(tempDir, "assets")
            val parsed = EpubParser.parse(
                docId = "piranesi_test",
                epubFile = epubFile,
                assetCacheRootDir = assetDir,
            )
            val paragraphs = parsed.document.blocks.filterIsInstance<DocBlock.Paragraph>()

            // part01
            val partNum = paragraphs[0]
            assertEquals(BlockTextAlign.CENTER, partNum.publisherStyle?.textAlign)
            assertEquals(1.40f, partNum.publisherStyle?.fontSizeScale!!, 0.001f)
            assertEquals(EpubCssParser.MAX_VERTICAL_MARGIN_EM, partNum.publisherStyle?.marginTopEm!!, 0.001f) // 3em clamped to 2.5em
            val partTitle = paragraphs[1]
            assertEquals(BlockTextAlign.CENTER, partTitle.publisherStyle?.textAlign)
            assertEquals(1.60f, partTitle.publisherStyle?.fontSizeScale!!, 0.001f)

            // chapter01: .h1 title after self-closing pagebreak anchor
            val h1Para = paragraphs[2]
            assertTrue(h1Para.text.plainText.startsWith("When the Moon rose"))
            assertEquals(1.20f, h1Para.publisherStyle?.fontSizeScale!!, 0.001f)
            assertEquals(CssFontWeight.NORMAL, h1Para.publisherStyle?.fontWeight)
            assertEquals(1.25f, h1Para.publisherStyle?.marginTopEm!!, 0.001f)
            assertEquals(0.25f, h1Para.publisherStyle?.marginBottomEm!!, 0.001f)
            assertEquals(BlockTextAlign.LEFT, h1Para.publisherStyle?.textAlign)
            assertEquals(0f, h1Para.publisherStyle?.textIndentEm!!, 0.001f)
            // body margin-left/margin-right must NOT leak onto paragraphs
            assertNull(h1Para.publisherStyle?.marginLeftEm)

            // .noindentb + .small_caps
            val datePara = paragraphs[3]
            assertEquals("entry for the first day of the fifth month", datePara.text.plainText)
            assertEquals(1.0f, datePara.publisherStyle?.marginBottomEm!!, 0.001f)
            assertTrue(datePara.text.spans.any { it.style == InlineStyle.UPPERCASE && it.fromCss })
            assertTrue(datePara.text.spans.any { it.style == InlineStyle.FONT_SIZE && it.fromCss && kotlin.math.abs(it.sizeScale - 0.75f) < 0.001f })

            // .noindent vs .indent
            val noindentPara = paragraphs[4]
            assertEquals(0f, noindentPara.publisherStyle?.textIndentEm!!, 0.001f)
            assertEquals(0f, noindentPara.publisherStyle?.marginBottomEm!!, 0.001f)
            val indentPara = paragraphs[5]
            assertEquals(1.0f, indentPara.publisherStyle?.textIndentEm!!, 0.001f)
            assertEquals(0f, indentPara.publisherStyle?.marginTopEm!!, 0.001f)

            // .extractb, .rightb, .hang_1
            assertEquals(1.0f, paragraphs[6].publisherStyle?.marginLeftEm!!, 0.001f)
            assertEquals(BlockTextAlign.RIGHT, paragraphs[7].publisherStyle?.textAlign)
            assertEquals(2.0f, paragraphs[8].publisherStyle?.marginLeftEm!!, 0.001f)
            assertEquals(-1.0f, paragraphs[8].publisherStyle?.textIndentEm!!, 0.001f)

            // Semantic inline tags + <style> small-caps
            val inlinePara = paragraphs[9]
            assertTrue(inlinePara.text.spans.any { it.style == InlineStyle.FONT_SIZE && it.fromCss && kotlin.math.abs(it.sizeScale - 0.82f) < 0.001f })
            assertTrue(inlinePara.text.spans.any { it.style == InlineStyle.SMALL_CAPS && it.fromCss })
            assertTrue(inlinePara.text.spans.any { it.style == InlineStyle.SUBSCRIPT && !it.fromCss })
            assertTrue(inlinePara.text.spans.any { it.style == InlineStyle.SUPERSCRIPT && !it.fromCss })
            assertTrue(inlinePara.text.spans.any { it.style == InlineStyle.STRIKETHROUGH && !it.fromCss })
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun htmlBlockParser_ignoresCssWhenStylesheetIsNull_forArticles() {
        val html = """
            <style>.h1 { font-size: 160%; text-transform: uppercase; }</style>
            <p class="h1" style="text-align: center; font-weight: bold;">Article <s>old</s> H<sub>2</sub>O x<sup>2</sup></p>
        """.trimIndent()

        val parsed = HtmlBlockParser.parseBlocks(html)
        val para = parsed.blocks.single() as DocBlock.Paragraph
        assertNull(para.publisherStyle)
        assertFalse(para.text.spans.any { it.fromCss })
        assertTrue(para.text.spans.any { it.style == InlineStyle.STRIKETHROUGH && !it.fromCss })
        assertTrue(para.text.spans.any { it.style == InlineStyle.SUBSCRIPT && !it.fromCss })
        assertTrue(para.text.spans.any { it.style == InlineStyle.SUPERSCRIPT && !it.fromCss })
    }

    @Test
    fun epubParser_isolatesBodyFontSizeRejectsUnsafeCssLinksAndCapsTotalCssBytes() {
        val tempDir = Files.createTempDirectory("epub_css_caps_test").toFile()
        try {
            val epubFile = File(tempDir, "css_caps.epub")
            val chunkSize = 450_000 // < MAX_SINGLE_CSS_BYTES (512 KB); 4 * 450 KB = 1.8 MB < 2 MB, 5th exceeds 2 MB
            val entries = linkedMapOf<String, ByteArray>(
                "META-INF/container.xml" to """<?xml version="1.0"?><container version="1.0" xmlns="urn:oasis:names:tc:opendocument:xmlns:container"><rootfiles><rootfile full-path="OEBPS/content.opf" media-type="application/oebps-package+xml"/></rootfiles></container>""".toByteArray(),
            )
            val manifestItems = StringBuilder()
            val spineItems = StringBuilder()
            for (i in 1..5) {
                val bodyRule = if (i == 1) "body { font-size: 150%; margin-left: 2em; }\n" else ""
                val cssText = "${bodyRule}.ch$i { font-size: 130%; }\n".padEnd(chunkSize, ' ')
                entries["OEBPS/css/c$i.css"] = cssText.toByteArray()
                val unsafeLinks = if (i == 1) {
                    """
                    <link rel="stylesheet" href="https://evil.example.com/remote.css"/>
                    <link rel="stylesheet" href="http://evil.example.com/plain.css"/>
                    <link rel="stylesheet" href="data:text/css,.x%7Bfont-size:150%25%7D"/>
                    <link rel="stylesheet" href="../../../../outside.css"/>
                    """.trimIndent()
                } else {
                    ""
                }
                val extraPara = if (i == 1) """<p>Plain body text</p>""" else ""
                val xhtml = """
                    <html xmlns="http://www.w3.org/1999/xhtml">
                    <head>
                      $unsafeLinks
                      <link rel="stylesheet" href="../css/c$i.css"/>
                    </head>
                    <body>
                      $extraPara
                      <p class="ch$i">Styled chapter $i</p>
                    </body>
                    </html>
                """.trimIndent()
                entries["OEBPS/xhtml/ch$i.xhtml"] = xhtml.toByteArray()
                manifestItems.append("""<item id="css$i" href="css/c$i.css" media-type="text/css"/>""")
                manifestItems.append("""<item id="ch$i" href="xhtml/ch$i.xhtml" media-type="application/xhtml+xml"/>""")
                spineItems.append("""<itemref idref="ch$i"/>""")
            }
            entries["OEBPS/content.opf"] = """
                <?xml version="1.0" encoding="utf-8"?>
                <package xmlns="http://www.idpf.org/2007/opf" version="3.0">
                  <metadata xmlns:dc="http://purl.org/dc/elements/1.1/">
                    <dc:title>CSS Caps Book</dc:title>
                  </metadata>
                  <manifest>$manifestItems</manifest>
                  <spine>$spineItems</spine>
                </package>
            """.trimIndent().toByteArray()

            writeZip(epubFile, entries)
            val parsed = EpubParser.parse(
                docId = "css_caps_doc",
                epubFile = epubFile,
                assetCacheRootDir = File(tempDir, "assets"),
            )
            val paragraphs = parsed.document.blocks.filterIsInstance<DocBlock.Paragraph>()
            assertEquals(6, paragraphs.size)

            // body font-size and horizontal margin must NOT inherit/leak onto plain paragraphs
            val plainBody = paragraphs[0]
            assertNull(plainBody.publisherStyle?.fontSizeScale)
            assertNull(plainBody.publisherStyle?.marginLeftEm)

            // Chapters 1..4 fit within MAX_TOTAL_CSS_BYTES (2 MB), while chapter 5's 450 KB CSS exceeds remaining budget
            assertEquals(1.30f, paragraphs[1].publisherStyle?.fontSizeScale!!, 0.001f)
            assertEquals(1.30f, paragraphs[4].publisherStyle?.fontSizeScale!!, 0.001f)
            assertNull(paragraphs[5].publisherStyle?.fontSizeScale)
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun htmlBlockParser_preservesContainerCssSpansAcrossWhitespaceAndResetsWithoutBreakingSemanticTags() {
        val emptySheet = EpubCssStylesheet.EMPTY

        // #1: Container CSS inline spans carry over when leading whitespace precedes child block
        val containerHtml = """
            <html>
            <body style="font-variant: small-caps">
              <div style="text-transform: uppercase">
                <p>hello</p>
              </div>
              <blockquote style="text-transform: uppercase">
                <p>quoted</p>
              </blockquote>
            </body>
            </html>
        """.trimIndent()
        val containerBlocks = HtmlBlockParser.parseBlocks(containerHtml, cssStylesheet = emptySheet).blocks
        val firstPara = containerBlocks[0] as DocBlock.Paragraph
        assertEquals("hello", firstPara.text.plainText)
        assertTrue(firstPara.text.spans.any { it.style == InlineStyle.SMALL_CAPS && it.fromCss && it.start == 0 && it.end == 5 })
        assertTrue(firstPara.text.spans.any { it.style == InlineStyle.UPPERCASE && it.fromCss && it.start == 0 && it.end == 5 })

        val quoteBlock = containerBlocks[1] as DocBlock.Blockquote
        assertEquals("quoted", quoteBlock.text.plainText)
        assertTrue(quoteBlock.text.spans.any { it.style == InlineStyle.SMALL_CAPS && it.fromCss && it.start == 0 && it.end == 6 })
        assertTrue(quoteBlock.text.spans.any { it.style == InlineStyle.UPPERCASE && it.fromCss && it.start == 0 && it.end == 6 })

        // #3: Outer-to-inner transform precedence (shared start and equal bounds)
        val measurer = AndroidStaticLayoutMeasurer(context = null)
        val nestedTransformHtml = """
            <p style="text-transform: lowercase"><span style="text-transform: uppercase">hi</span> world</p>
            <p><span style="text-transform: lowercase"><span style="text-transform: uppercase">hi</span></span></p>
        """.trimIndent()
        val transformParas = HtmlBlockParser.parseBlocks(nestedTransformHtml, cssStylesheet = emptySheet).blocks
            .filterIsInstance<DocBlock.Paragraph>()
        assertEquals(
            "HI world",
            measurer.transformDisplayText(transformParas[0].text, applyPublisherTextTransform = true).first,
        )
        assertEquals(
            "HI",
            measurer.transformDisplayText(transformParas[1].text, applyPublisherTextTransform = true).first,
        )

        // #4: CSS none/normal resets suspend ancestor CSS spans inside child and resume after it, keeping semantic <u>/<s>
        val resetHtml = """
            <p style="text-transform: uppercase; font-variant: small-caps; text-decoration: underline line-through">A<span style="text-transform: none; font-variant: normal; text-decoration: none">b</span>C</p>
            <p style="text-decoration: underline"><u><span style="text-decoration: none">keepU</span></u><s><span style="text-decoration: none">keepS</span></s></p>
        """.trimIndent()
        val resetParas = HtmlBlockParser.parseBlocks(resetHtml, cssStylesheet = emptySheet).blocks
            .filterIsInstance<DocBlock.Paragraph>()
        val resetPara = resetParas[0]
        assertEquals("AbC", resetPara.text.plainText)
        assertEquals(
            "AbC",
            measurer.transformDisplayText(resetPara.text, applyPublisherTextTransform = true).first,
        )
        // Outer CSS underline & strikethrough apply to [0,1) and [2,3), skipping [1,2)
        assertFalse(resetPara.text.spans.any { it.fromCss && it.start <= 1 && it.end >= 2 })
        assertTrue(resetPara.text.spans.any { it.style == InlineStyle.UNDERLINE && it.fromCss && it.start == 0 && it.end == 1 })
        assertTrue(resetPara.text.spans.any { it.style == InlineStyle.UNDERLINE && it.fromCss && it.start == 2 && it.end == 3 })
        assertTrue(resetPara.text.spans.any { it.style == InlineStyle.STRIKETHROUGH && it.fromCss && it.start == 0 && it.end == 1 })
        assertTrue(resetPara.text.spans.any { it.style == InlineStyle.STRIKETHROUGH && it.fromCss && it.start == 2 && it.end == 3 })

        val semanticPara = resetParas[1]
        assertTrue(semanticPara.text.spans.any { it.style == InlineStyle.UNDERLINE && !it.fromCss && semanticPara.text.plainText.substring(it.start, it.end) == "keepU" })
        assertTrue(semanticPara.text.spans.any { it.style == InlineStyle.STRIKETHROUGH && !it.fromCss && semanticPara.text.plainText.substring(it.start, it.end) == "keepS" })

        // #6: Table cells preserve fromCss and sizeScale across flushTableRow()
        val tableHtml = """
            <table><tr><td><span style="font-size: 140%; text-transform: uppercase;">Cell</span></td></tr></table>
        """.trimIndent()
        val tablePara = HtmlBlockParser.parseBlocks(tableHtml, cssStylesheet = emptySheet).blocks
            .single() as DocBlock.Paragraph
        assertEquals("Cell", tablePara.text.plainText)
        assertTrue(
            tablePara.text.spans.any {
                it.style == InlineStyle.FONT_SIZE && it.fromCss && kotlin.math.abs(it.sizeScale - 1.40f) < 0.001f
            },
        )
        assertTrue(tablePara.text.spans.any { it.style == InlineStyle.UPPERCASE && it.fromCss })

        val structuredCssHtml = """
            <table><tr><td><span style="font-size: 140%; text-transform: uppercase;">Cell</span></td><td>Plain</td></tr></table>
        """.trimIndent()
        val structuredTable = HtmlBlockParser.parseBlocks(structuredCssHtml, cssStylesheet = emptySheet).blocks
            .single() as DocBlock.TableBlock
        val structuredCell = structuredTable.rows.single().cells[0].text
        assertEquals("Cell", structuredCell.plainText)
        assertTrue(
            structuredCell.spans.any {
                it.style == InlineStyle.FONT_SIZE && it.fromCss && kotlin.math.abs(it.sizeScale - 1.40f) < 0.001f
            },
        )
        assertTrue(structuredCell.spans.any { it.style == InlineStyle.UPPERCASE && it.fromCss })
    }

    @Test
    fun htmlBlockParser_boundsDeepUnclosedStacksAndHandlesMismatchedClosesQuickly() {
        val emptySheet = EpubCssStylesheet.EMPTY
        val unclosedSpans = "<span>".repeat(5_000) + "inner" + "</b>".repeat(5_000)
        val unclosedBolds = "<b>".repeat(5_000) + "inner" + "</b>".repeat(5_000)
        val unclosedDivs = "<div>".repeat(5_000) + "</section>".repeat(5_000) + "<p>after</p>"

        val spanBlocks = HtmlBlockParser.parseBlocks("<p>$unclosedSpans</p>", cssStylesheet = emptySheet).blocks
        val boldBlocks = HtmlBlockParser.parseBlocks("<p>$unclosedBolds</p>", cssStylesheet = emptySheet).blocks
        val divBlocks = HtmlBlockParser.parseBlocks(unclosedDivs, cssStylesheet = emptySheet).blocks

        val spanPara = spanBlocks.single() as DocBlock.Paragraph
        val boldPara = boldBlocks.single() as DocBlock.Paragraph
        val divPara = divBlocks.single() as DocBlock.Paragraph
        assertEquals("inner", spanPara.text.plainText)
        assertEquals("inner", boldPara.text.plainText)
        assertTrue(
            "Expected open inline spans to stay bounded by MAX_OPEN_INLINE_STACK_DEPTH=${HtmlBlockParser.MAX_OPEN_INLINE_STACK_DEPTH}, got ${boldPara.text.spans.size}",
            boldPara.text.spans.size <= HtmlBlockParser.MAX_OPEN_INLINE_STACK_DEPTH,
        )
        assertEquals("after", divPara.text.plainText)
        assertEquals(0, divPara.text.spans.size)
    }

    @Test
    fun htmlBlockParser_appliesNestedContainerInheritanceAndHeadingBlockquoteCss() {
        val sheet = EpubCssParser.parse(
            """
            h1 { font-weight: normal; font-style: italic; margin-top: 1em; margin-bottom: 0.5em; }
            blockquote { font-style: normal; margin-left: 1.5em; }
            """.trimIndent(),
        )
        val html = """
            <h1>Chapter Title</h1>
            <div style="font-size: 120%; margin-left: 1em;">
              <blockquote style="font-size: 110%; margin-left: 0.5em;">
                <p>Nested quote</p>
              </blockquote>
            </div>
            <p>Trailing plain</p>
        """.trimIndent()
        val blocks = HtmlBlockParser.parseBlocks(html, cssStylesheet = sheet).blocks

        val heading = blocks[0] as DocBlock.Heading
        assertEquals(CssFontWeight.NORMAL, heading.publisherStyle?.fontWeight)
        assertEquals(CssFontStyle.ITALIC, heading.publisherStyle?.fontStyle)
        assertEquals(1.0f, heading.publisherStyle?.marginTopEm!!, 0.001f)
        assertEquals(0.5f, heading.publisherStyle?.marginBottomEm!!, 0.001f)

        val quote = blocks[1] as DocBlock.Blockquote
        assertEquals(CssFontStyle.NORMAL, quote.publisherStyle?.fontStyle)
        assertEquals(1.32f, quote.publisherStyle?.fontSizeScale!!, 0.001f) // 1.20 * 1.10
        assertEquals(1.5f, quote.publisherStyle?.marginLeftEm!!, 0.001f) // div 1.0 + inline override 0.5 (replaces sheet 1.5)

        val trailing = blocks[2] as DocBlock.Paragraph
        assertNull(trailing.publisherStyle)
    }

    @Test
    fun epubParser_capsInlineStyleTotalBytesAndRulesAndReadsStyleAfterHead() {
        val tempDir = Files.createTempDirectory("epub_inline_style_caps").toFile()
        try {
            // 1. Repeated <style> blocks obey MAX_TOTAL_CSS_BYTES (2 MB) and <style> after </head> still applies
            val epubBytesCap = File(tempDir, "inline_bytes_cap.epub")
            val entries1 = linkedMapOf<String, ByteArray>(
                "META-INF/container.xml" to """<?xml version="1.0"?><container version="1.0" xmlns="urn:oasis:names:tc:opendocument:xmlns:container"><rootfiles><rootfile full-path="OEBPS/content.opf" media-type="application/oebps-package+xml"/></rootfiles></container>""".toByteArray(),
            )
            val pad = " ".repeat(450_000)
            val fiveInlineStyles = (1..5).joinToString("\n") { i ->
                if (i == 5) {
                    "<style>$pad\n.s5 { font-size: 135%; }</style>"
                } else {
                    "<style>.s$i { font-size: 135%; }$pad</style>"
                }
            }
            entries1["OEBPS/xhtml/ch1.xhtml"] = """
                <html xmlns="http://www.w3.org/1999/xhtml">
                <head><title>Cap</title></head>
                <body>
                  $fiveInlineStyles
                  <style>.after-head { font-size: 140%; }</style>
                  <p class="s1">One</p>
                  <p class="s4">Four</p>
                  <p class="s5">Five</p>
                  <p class="after-head">AfterHead</p>
                </body>
                </html>
            """.trimIndent().toByteArray()
            entries1["OEBPS/content.opf"] = """
                <?xml version="1.0" encoding="utf-8"?>
                <package xmlns="http://www.idpf.org/2007/opf" version="3.0">
                  <metadata xmlns:dc="http://purl.org/dc/elements/1.1/"><dc:title>Inline Caps</dc:title></metadata>
                  <manifest><item id="ch1" href="xhtml/ch1.xhtml" media-type="application/xhtml+xml"/></manifest>
                  <spine><itemref idref="ch1"/></spine>
                </package>
            """.trimIndent().toByteArray()
            writeZip(epubBytesCap, entries1)

            val parsedBytesCap = EpubParser.parse(
                docId = "inline_bytes_cap",
                epubFile = epubBytesCap,
                assetCacheRootDir = File(tempDir, "assets1"),
            )
            val paras1 = parsedBytesCap.document.blocks.filterIsInstance<DocBlock.Paragraph>()
            assertEquals(1.35f, paras1[0].publisherStyle?.fontSizeScale!!, 0.001f)
            assertEquals(1.35f, paras1[1].publisherStyle?.fontSizeScale!!, 0.001f)
            assertNull(paras1[2].publisherStyle?.fontSizeScale) // 5th <style> exceeds 2 MB budget
            assertNull(paras1[3].publisherStyle?.fontSizeScale) // <style> after budget exhaustion also skipped

            // Verify <style> after </head> IS applied when budget remains
            val epubAfterHead = File(tempDir, "style_after_head.epub")
            val entriesAfter = linkedMapOf<String, ByteArray>(
                "META-INF/container.xml" to entries1.getValue("META-INF/container.xml"),
                "OEBPS/content.opf" to entries1.getValue("OEBPS/content.opf"),
                "OEBPS/xhtml/ch1.xhtml" to """
                    <html xmlns="http://www.w3.org/1999/xhtml">
                    <head><title>After</title></head>
                    <body>
                      <style>.after-head { font-size: 140%; }</style>
                      <p class="after-head">AfterHead</p>
                    </body>
                    </html>
                """.trimIndent().toByteArray(),
            )
            writeZip(epubAfterHead, entriesAfter)
            val parsedAfter = EpubParser.parse(
                docId = "after_head",
                epubFile = epubAfterHead,
                assetCacheRootDir = File(tempDir, "assets_after"),
            )
            val afterPara = parsedAfter.document.blocks.filterIsInstance<DocBlock.Paragraph>().single()
            assertEquals(1.40f, afterPara.publisherStyle?.fontSizeScale!!, 0.001f)

            // 2. Mixed <link> + <style> stops accumulating at MAX_RULES_PER_STYLESHEET (8,192)
            val epubRulesCap = File(tempDir, "mixed_rules_cap.epub")
            val linkCss = (0 until 5_000).joinToString("") { ".lnk$it{font-size:120%;}" }
            val inlineCss = (0 until 4_000).joinToString("") { ".inl$it{font-size:130%;}" }
            val entries2 = linkedMapOf<String, ByteArray>(
                "META-INF/container.xml" to entries1.getValue("META-INF/container.xml"),
                "OEBPS/css/base.css" to linkCss.toByteArray(),
                "OEBPS/xhtml/ch1.xhtml" to """
                    <html xmlns="http://www.w3.org/1999/xhtml">
                    <head>
                      <link rel="stylesheet" href="../css/base.css"/>
                      <style>$inlineCss</style>
                    </head>
                    <body>
                      <p class="lnk0">L0</p>
                      <p class="inl0">I0</p>
                      <p class="inl3191">I3191</p>
                      <p class="inl3500">I3500</p>
                    </body>
                    </html>
                """.trimIndent().toByteArray(),
                "OEBPS/content.opf" to """
                    <?xml version="1.0" encoding="utf-8"?>
                    <package xmlns="http://www.idpf.org/2007/opf" version="3.0">
                      <metadata xmlns:dc="http://purl.org/dc/elements/1.1/"><dc:title>Rules Cap</dc:title></metadata>
                      <manifest>
                        <item id="css" href="css/base.css" media-type="text/css"/>
                        <item id="ch1" href="xhtml/ch1.xhtml" media-type="application/xhtml+xml"/>
                      </manifest>
                      <spine><itemref idref="ch1"/></spine>
                    </package>
                """.trimIndent().toByteArray(),
            )
            writeZip(epubRulesCap, entries2)
            val parsedRules = EpubParser.parse(
                docId = "mixed_rules_cap",
                epubFile = epubRulesCap,
                assetCacheRootDir = File(tempDir, "assets2"),
            )
            val paras2 = parsedRules.document.blocks.filterIsInstance<DocBlock.Paragraph>()
            assertEquals(1.20f, paras2[0].publisherStyle?.fontSizeScale!!, 0.001f)
            assertEquals(1.30f, paras2[1].publisherStyle?.fontSizeScale!!, 0.001f)
            assertEquals(1.30f, paras2[2].publisherStyle?.fontSizeScale!!, 0.001f)
            assertNull(paras2[3].publisherStyle?.fontSizeScale) // beyond 8,192 total rules
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun htmlBlockParser_extractsDaringFireballFootnotesStripsDuplicateLabelsAndBacklinksAndPreservesHeaderOffset() {
        val html = """
            <p>Things that are clickable should look clickable.<sup id="fnr1-2026"><a href="#fn1-2026">1</a></sup></p>
            <div class="footnotes">
              <hr/>
              <ol>
                <li id="fn1-2026">
                  <p>1. Yes, even <strong>Apple</strong> admits <a href="https://example.com/docs">this</a>.&nbsp;<a href="#fnr1-2026">&#8617;</a></p>
                </li>
              </ol>
            </div>
        """.trimIndent()

        val doc = HtmlBlockParser.parseDocument(
            docId = "df_fn",
            title = "DF Post",
            author = "John",
            html = html,
            baseUrl = "https://daringfireball.net/2026/05/test",
        )

        assertEquals(1, doc.footnotes.size)
        val def = doc.footnotes.getValue("fn1-2026")
        assertEquals("1", def.label)
        assertNotNull(def.targetBlockIndex)
        assertEquals(1, def.paragraphs.size)
        val notePara = def.paragraphs.single()
        assertEquals("Yes, even Apple admits this.", notePara.plainText)
        assertTrue(notePara.spans.any {
            it.style == InlineStyle.BOLD &&
                notePara.plainText.substring(it.start, it.end) == "Apple"
        })
        assertEquals(1, notePara.links.size)
        assertEquals("https://example.com/docs", notePara.links.single().url)
        assertEquals("this", notePara.plainText.substring(notePara.links.single().start, notePara.links.single().end))

        val bodyPara = doc.blocks[0] as DocBlock.Paragraph
        assertTrue(bodyPara.text.links.isEmpty())
        assertEquals(1, bodyPara.text.footnotes.size)
        val refSpan = bodyPara.text.footnotes.single()
        assertEquals("fn1-2026", refSpan.footnoteId)
        assertEquals("1", refSpan.label)
        assertEquals("1", bodyPara.text.plainText.substring(refSpan.start, refSpan.end))

        val targetNoteBlock = doc.blocks[def.targetBlockIndex!!] as DocBlock.ListItem
        assertEquals(1, targetNoteBlock.text.backlinks.size)
        val backlinkSpan = targetNoteBlock.text.backlinks.single()
        assertEquals(0, backlinkSpan.targetBlockIndex)
        assertEquals(refSpan.start, backlinkSpan.targetCharOffset)

        val withHeader = doc.withArticleHeader(
            title = "DF Post",
            metaLine = "Daring Fireball · 1 min",
            titleUrl = "https://daringfireball.net/2026/05/test",
        )
        val headerDef = withHeader.footnotes.getValue("fn1-2026")
        assertEquals(def.targetBlockIndex!! + 3, headerDef.targetBlockIndex)
        val shiftedNoteBlock = withHeader.blocks[headerDef.targetBlockIndex!!] as DocBlock.ListItem
        assertEquals(3, shiftedNoteBlock.text.backlinks.single().targetBlockIndex)
    }

    @Test
    fun htmlBlockParser_resolvesSameArticleFragmentUrlToFootnoteAndRestoresUnresolvedFragmentAsExternalLink() {
        val html = """
            <p>Claim<sup><a href="https://example.com/2026/05/post#fn1">1</a></sup>, <a href="https://example.com/2026/05/post#comments">read comments</a>, and <a href="#missing-local">skip</a>.</p>
            <div class="footnotes"><p id="fn1">Clarification here.</p></div>
        """.trimIndent()

        val doc = HtmlBlockParser.parseDocument(
            docId = "frag_doc",
            title = "Post",
            author = null,
            html = html,
            baseUrl = "https://example.com/2026/05/post",
        )

        assertEquals(1, doc.footnotes.size)
        val def = doc.footnotes.getValue("fn1")
        assertEquals("Clarification here.", def.paragraphs.single().plainText)

        val p0 = doc.blocks[0] as DocBlock.Paragraph
        assertEquals(1, p0.text.footnotes.size)
        assertEquals("fn1", p0.text.footnotes.single().footnoteId)
        assertEquals(1, p0.text.links.size)
        assertEquals("https://example.com/2026/05/post#comments", p0.text.links.single().url)
    }

    @Test
    fun htmlBlockParser_skipsHeadingTargetsSelfLinksAndEnforcesFootnoteCap() {
        val guardHtml = """
            <p>Jump <a href="#sec1">1</a> and self <span id="self_ref"><a href="#self_ref">2</a></span>.</p>
            <h2 id="sec1">Section One</h2>
            <p id="self_para">Self in same block <a href="#self_para">3</a></p>
        """.trimIndent()
        val guardDoc = HtmlBlockParser.parseDocument(
            docId = "guard_doc",
            title = "Guards",
            author = null,
            html = guardHtml,
        )
        assertTrue(guardDoc.footnotes.isEmpty())

        val capCount = HtmlFootnoteExtractor.MAX_FOOTNOTES_PER_DOC + 5
        val refs = (1..capCount).joinToString(" ") { idx -> "Item $idx<sup><a href=\"#fn$idx\">$idx</a></sup>" }
        val notes = (1..capCount).joinToString("") { idx -> "<li id=\"fn$idx\">Note $idx</li>" }
        val capHtml = "<p>$refs</p><ol class=\"footnotes\">$notes</ol>"
        val capDoc = HtmlBlockParser.parseDocument(
            docId = "cap_doc",
            title = "Cap",
            author = null,
            html = capHtml,
        )
        assertEquals(HtmlFootnoteExtractor.MAX_FOOTNOTES_PER_DOC, capDoc.footnotes.size)
    }

    @Test
    fun epubParser_extractsEpub3AsideAndEpub2LinearAndNonLinearFootnotes() {
        val tempDir = Files.createTempDirectory("epub_fn_test").toFile()
        try {
            val epubFile = File(tempDir, "footnotes.epub")
            val entries = linkedMapOf<String, ByteArray>(
                "META-INF/container.xml" to """
                    <?xml version="1.0" encoding="utf-8"?>
                    <container version="1.0" xmlns="urn:oasis:names:tc:opendocument:xmlns:container">
                      <rootfiles>
                        <rootfile full-path="OEBPS/content.opf" media-type="application/oebps-package+xml"/>
                      </rootfiles>
                    </container>
                """.trimIndent().toByteArray(),
                "OEBPS/content.opf" to """
                    <?xml version="1.0" encoding="utf-8"?>
                    <package xmlns="http://www.idpf.org/2007/opf" version="3.0" unique-identifier="uid">
                      <metadata xmlns:dc="http://purl.org/dc/elements/1.1/">
                        <dc:title>Footnotes Book</dc:title>
                        <dc:creator>Author</dc:creator>
                      </metadata>
                      <manifest>
                        <item id="ch1" href="xhtml/ch1.xhtml" media-type="application/xhtml+xml"/>
                        <item id="ch2" href="xhtml/ch2.xhtml" media-type="application/xhtml+xml"/>
                        <item id="notes" href="xhtml/notes.xhtml" media-type="application/xhtml+xml"/>
                      </manifest>
                      <spine>
                        <itemref idref="ch1"/>
                        <itemref idref="ch2"/>
                        <itemref idref="notes" linear="no"/>
                      </spine>
                    </package>
                """.trimIndent().toByteArray(),
                "OEBPS/xhtml/ch1.xhtml" to """
                    <html xmlns="http://www.w3.org/1999/xhtml" xmlns:epub="http://www.idpf.org/2007/ops">
                    <body>
                      <p>First ref<a epub:type="noteref" href="#aside1">1</a>, second ref<a epub:type="noteref" href="notes.xhtml#nonlin1">2</a>, linear ref<a id="ref_lin" href="ch2.xhtml#lin1">[3]</a>.</p>
                      <aside id="aside1" epub:type="footnote"><p>Hidden out-of-flow <em>aside</em> note.</p></aside>
                    </body>
                    </html>
                """.trimIndent().toByteArray(),
                "OEBPS/xhtml/ch2.xhtml" to """
                    <html xmlns="http://www.w3.org/1999/xhtml">
                    <body>
                      <h2>Endnotes</h2>
                      <ol class="footnotes">
                        <li id="lin1"><p>Linear endnote.&nbsp;<a href="ch1.xhtml#ref_lin">&#8617;</a></p></li>
                      </ol>
                    </body>
                    </html>
                """.trimIndent().toByteArray(),
                "OEBPS/xhtml/notes.xhtml" to """
                    <html xmlns="http://www.w3.org/1999/xhtml" xmlns:epub="http://www.idpf.org/2007/ops">
                    <body>
                      <aside id="nonlin1" epub:type="footnote"><p>Non-linear chapter note.</p></aside>
                    </body>
                    </html>
                """.trimIndent().toByteArray(),
            )
            writeZip(epubFile, entries)

            val parsed = EpubParser.parse(
                docId = "epub_fn",
                epubFile = epubFile,
                assetCacheRootDir = File(tempDir, "assets"),
            )
            val doc = parsed.document
            val allPlainText = doc.blocks.mapNotNull { blk ->
                when (blk) {
                    is DocBlock.Paragraph -> blk.text.plainText
                    is DocBlock.Heading -> blk.text.plainText
                    is DocBlock.ListItem -> blk.text.plainText
                    else -> null
                }
            }.joinToString("\n")
            assertFalse(allPlainText.contains("Hidden out-of-flow aside note."))
            assertFalse(allPlainText.contains("Non-linear chapter note."))
            assertTrue(allPlainText.contains("Linear endnote."))

            val asideDef = doc.footnotes.getValue("oebps/xhtml/ch1.xhtml#aside1")
            assertNull(asideDef.targetBlockIndex)
            assertEquals("1", asideDef.label)
            assertEquals("Hidden out-of-flow aside note.", asideDef.paragraphs.single().plainText)
            assertTrue(asideDef.paragraphs.single().spans.any { it.style == InlineStyle.ITALIC })

            val nonLinDef = doc.footnotes.getValue("oebps/xhtml/notes.xhtml#nonlin1")
            assertNull(nonLinDef.targetBlockIndex)
            assertEquals("2", nonLinDef.label)
            assertEquals("Non-linear chapter note.", nonLinDef.paragraphs.single().plainText)

            val linearDef = doc.footnotes.getValue("oebps/xhtml/ch2.xhtml#lin1")
            assertNotNull(linearDef.targetBlockIndex)
            assertEquals("3", linearDef.label)
            assertEquals("Linear endnote.", linearDef.paragraphs.single().plainText)

            val noteTargetBlock = doc.blocks[linearDef.targetBlockIndex!!] as DocBlock.ListItem
            assertEquals(1, noteTargetBlock.text.backlinks.size)
            val backlink = noteTargetBlock.text.backlinks.single()
            assertEquals(0, backlink.targetBlockIndex)

            val ch1Para = doc.blocks[0] as DocBlock.Paragraph
            assertEquals(3, ch1Para.text.footnotes.size)
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun htmlBlockParser_flushesPrecedingUnclosedTextBeforeAnchorDivAndExtractsMultiParagraphNote() {
        val html = """
            <p>Unclosed body paragraph with ref<a href="#fn_multi">[1]</a>
            <div id="fn_multi" class="footnote">
              <p>[1] First note paragraph.</p>
              <p>Second note paragraph.</p>
            </div>
        """.trimIndent()

        val doc = HtmlBlockParser.parseDocument(
            docId = "unclosed_div_fn",
            title = "Unclosed",
            author = null,
            html = html,
        )
        val def = doc.footnotes.getValue("fn_multi")
        assertEquals(1, def.targetBlockIndex)
        assertEquals(0, def.targetCharOffset)
        assertEquals(
            listOf("First note paragraph.", "Second note paragraph."),
            def.paragraphs.map { it.plainText },
        )
    }

    @Test
    fun epubParser_attachesNonSymbolCrossChapterBacklinkUsingSourceChapterPath() {
        val tempDir = Files.createTempDirectory("epub_cross_bl_test").toFile()
        try {
            val epubFile = File(tempDir, "cross_backlink.epub")
            val entries = linkedMapOf<String, ByteArray>(
                "META-INF/container.xml" to """
                    <?xml version="1.0" encoding="utf-8"?>
                    <container version="1.0" xmlns="urn:oasis:names:tc:opendocument:xmlns:container">
                      <rootfiles>
                        <rootfile full-path="OEBPS/content.opf" media-type="application/oebps-package+xml"/>
                      </rootfiles>
                    </container>
                """.trimIndent().toByteArray(),
                "OEBPS/content.opf" to """
                    <?xml version="1.0" encoding="utf-8"?>
                    <package xmlns="http://www.idpf.org/2007/opf" version="2.0" unique-identifier="uid">
                      <metadata xmlns:dc="http://purl.org/dc/elements/1.1/"><dc:title>Cross Backlink</dc:title></metadata>
                      <manifest>
                        <item id="ch1" href="xhtml/ch1.xhtml" media-type="application/xhtml+xml"/>
                        <item id="ch2" href="xhtml/ch2.xhtml" media-type="application/xhtml+xml"/>
                      </manifest>
                      <spine><itemref idref="ch1"/><itemref idref="ch2"/></spine>
                    </package>
                """.trimIndent().toByteArray(),
                "OEBPS/xhtml/ch1.xhtml" to """
                    <html xmlns="http://www.w3.org/1999/xhtml">
                    <body>
                      <p>Cross-chapter claim<a id="ref1" href="ch2.xhtml#n1">[1]</a>.</p>
                    </body>
                    </html>
                """.trimIndent().toByteArray(),
                "OEBPS/xhtml/ch2.xhtml" to """
                    <html xmlns="http://www.w3.org/1999/xhtml">
                    <body>
                      <div id="n1" class="footnote">
                        <p><a href="ch1.xhtml#ref1">1</a> Cross-chapter note first paragraph.</p>
                        <p>Cross-chapter note second paragraph.</p>
                      </div>
                    </body>
                    </html>
                """.trimIndent().toByteArray(),
            )
            writeZip(epubFile, entries)

            val doc = EpubParser.parse(
                docId = "epub_cross_bl",
                epubFile = epubFile,
                assetCacheRootDir = File(tempDir, "assets"),
            ).document

            assertEquals(1, doc.footnotes.size)
            val def = doc.footnotes.getValue("oebps/xhtml/ch2.xhtml#n1")
            assertEquals("1", def.label)
            assertEquals(
                listOf("Cross-chapter note first paragraph.", "Cross-chapter note second paragraph."),
                def.paragraphs.map { it.plainText },
            )
            val noteBlock = doc.blocks[def.targetBlockIndex!!] as DocBlock.Paragraph
            assertTrue(noteBlock.text.footnotes.isEmpty())
            assertEquals(1, noteBlock.text.backlinks.size)
            val backlink = noteBlock.text.backlinks.single()
            assertEquals(0, backlink.targetBlockIndex)
            assertEquals("1", noteBlock.text.plainText.substring(backlink.start, backlink.end))
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun htmlBlockParser_preservesBlockquoteGroupAndContextForQuotedListsAndHeadings() {
        val dfHtml = """
            <p>Intro</p>
            <blockquote>
              <p>Statement:</p>
              <ul>
                <li>Bullet 1</li>
                <li>Bullet 2</li>
              </ul>
            </blockquote>
            <p>After</p>
        """.trimIndent()
        val dfBlocks = HtmlBlockParser.parseBlocks(dfHtml).blocks
        assertEquals(5, dfBlocks.size)
        assertTrue(dfBlocks[0] is DocBlock.Paragraph)
        val leadQuote = dfBlocks[1] as DocBlock.Blockquote
        val b1 = dfBlocks[2] as DocBlock.ListItem
        val b2 = dfBlocks[3] as DocBlock.ListItem
        assertTrue(leadQuote.quoteGroupId > 0)
        assertEquals(leadQuote.quoteGroupId, b1.quoteGroupId)
        assertEquals(leadQuote.quoteGroupId, b2.quoteGroupId)
        assertEquals("•", b1.prefix)
        assertEquals(0, b1.depth)
        assertEquals("Bullet 1", b1.text.plainText)
        assertEquals("•", b2.prefix)
        assertEquals(0, b2.depth)
        assertEquals("Bullet 2", b2.text.plainText)
        assertTrue(dfBlocks[4] is DocBlock.Paragraph)

        val complexHtml = """
            <blockquote>
              <h2>Quoted Heading</h2>
              <p>Lead quote paragraph</p>
              <ul>
                <li>Outer bullet
                  <ul><li>Nested bullet</li></ul>
                </li>
              </ul>
              <ol start="3">
                <li>Number three</li>
              </ol>
            </blockquote>
            <blockquote>
              <ul><li>Second quote item</li></ul>
            </blockquote>
            <ul><li>Unquoted trailing item</li></ul>
        """.trimIndent()
        val blocks = HtmlBlockParser.parseBlocks(complexHtml).blocks
        val qHeading = blocks[0] as DocBlock.Heading
        val qPara = blocks[1] as DocBlock.Blockquote
        val qOuter = blocks[2] as DocBlock.ListItem
        val qNested = blocks[3] as DocBlock.ListItem
        val qOrdered = blocks[4] as DocBlock.ListItem
        val secondQuoteItem = blocks[5] as DocBlock.ListItem
        val unquotedItem = blocks[6] as DocBlock.ListItem

        assertTrue(qPara.quoteGroupId > 0)
        assertEquals(qPara.quoteGroupId, qHeading.quoteGroupId)
        assertEquals(qPara.quoteGroupId, qOuter.quoteGroupId)
        assertEquals(qPara.quoteGroupId, qNested.quoteGroupId)
        assertEquals(qPara.quoteGroupId, qOrdered.quoteGroupId)
        assertEquals(0, qOuter.depth)
        assertEquals(1, qNested.depth)
        assertEquals("3.", qOrdered.prefix)
        assertEquals(0, qOrdered.depth)

        assertTrue(secondQuoteItem.quoteGroupId > 0)
        assertFalse(secondQuoteItem.quoteGroupId == qPara.quoteGroupId)
        assertEquals(0, unquotedItem.quoteGroupId)
    }

    @Test
    fun htmlBlockParser_preservesReverseListBlockquoteNestingAndRecoversUnclosedQuotedLists() {
        val reverseHtml = """
            <ul>
              <li>Lead
                <blockquote>
                  <p>Inner quote</p>
                  <ul><li>Quoted bullet</li></ul>
                  <p>Inner end</p>
                </blockquote>
                After
              </li>
            </ul>
        """.trimIndent()
        val reverseBlocks = HtmlBlockParser.parseBlocks(reverseHtml).blocks
        assertEquals(5, reverseBlocks.size)
        val leadItem = reverseBlocks[0] as DocBlock.ListItem
        val innerStart = reverseBlocks[1] as DocBlock.Blockquote
        val innerBullet = reverseBlocks[2] as DocBlock.ListItem
        val innerEnd = reverseBlocks[3] as DocBlock.Blockquote
        val afterItem = reverseBlocks[4] as DocBlock.ListItem

        assertEquals("Lead", leadItem.text.plainText)
        assertEquals(0, leadItem.quoteGroupId)
        assertTrue(innerStart.quoteGroupId > 0)
        assertEquals("Inner quote", innerStart.text.plainText)
        assertEquals(innerStart.quoteGroupId, innerBullet.quoteGroupId)
        assertEquals(0, innerBullet.depth)
        assertEquals("Quoted bullet", innerBullet.text.plainText)
        assertEquals(innerStart.quoteGroupId, innerEnd.quoteGroupId)
        assertEquals("Inner end", innerEnd.text.plainText)
        assertEquals("After", afterItem.text.plainText)
        assertEquals(0, afterItem.quoteGroupId)

        val unclosedHtml = """
            <blockquote><ul><li>Unclosed</blockquote>
            <p>Outside</p>
        """.trimIndent()
        val unclosedBlocks = HtmlBlockParser.parseBlocks(unclosedHtml).blocks
        assertEquals(2, unclosedBlocks.size)
        val quotedUnclosed = unclosedBlocks[0] as DocBlock.ListItem
        val outside = unclosedBlocks[1] as DocBlock.Paragraph
        assertTrue(quotedUnclosed.quoteGroupId > 0)
        assertEquals("Unclosed", quotedUnclosed.text.plainText)
        assertEquals("Outside", outside.text.plainText)
    }

    @Test
    fun htmlBlockParser_propagatesBlockquoteCssToQuotedListItemsAndKeepsQuotedLeadingHeading() {
        val sheet = EpubCssParser.parse("blockquote { font-style: normal; font-size: 110%; }")
        val html = """
            <blockquote>
              <h1>Article Title</h1>
              <ul><li>Styled quoted bullet</li></ul>
            </blockquote>
        """.trimIndent()
        val parsedDoc = HtmlBlockParser.parseDocument(
            docId = "quoted_css_doc",
            title = "Article Title",
            author = null,
            html = html,
            cssStylesheet = sheet,
        )
        val rawBlocks = parsedDoc.blocks
        assertEquals(2, rawBlocks.size)
        val quotedListItem = rawBlocks[1] as DocBlock.ListItem
        assertTrue(quotedListItem.quoteGroupId > 0)
        assertEquals(CssFontStyle.NORMAL, quotedListItem.publisherStyle?.fontStyle)
        assertEquals(1.10f, quotedListItem.publisherStyle?.fontSizeScale!!, 0.001f)

        val withHeader = parsedDoc.withArticleHeader(title = "Article Title", metaLine = "Author")
        val quotedHeadings = withHeader.blocks.filterIsInstance<DocBlock.Heading>()
        assertEquals(2, quotedHeadings.size)
        assertEquals(0, quotedHeadings[0].quoteGroupId)
        assertTrue(quotedHeadings[1].quoteGroupId > 0)
        assertEquals("Article Title", quotedHeadings[1].text.plainText)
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
    fun htmlBlockParser_extractsCrossOriginNewsletterFootnotesWithAnchorlessBracketedEndnotes() {
        val html = """
            <p>Pump and dump wave.<sup><a href="https://www.bloomberg.com/opinion/newsletters/2026-12-08/example#footnote-1">[1]</a></sup> Another claim.<sup><a href="https://www.bloomberg.com/opinion/newsletters/2026-12-08/example#footnote-2">[2]</a></sup></p>
            <p>More details<sup><a href="https://www.bloomberg.com/opinion/newsletters/2026-12-08/example#footnote-3">[3]</a></sup> and <a href="https://other.com/a#footnote-1">see note</a>.</p>
            <p>[1] Overview based on <a href="https://example.com/net1">Network 1</a> and <em>Boustead</em>.</p>
            <p>[3] Third defined note.</p>
            <p>Follow Us</p>
        """.trimIndent()

        for (baseUrl in listOf(null, "https://readwise.io/reader/shared/123")) {
            val doc = HtmlBlockParser.parseDocument(
                docId = "newsletter_fn",
                title = "Newsletter",
                author = "Author",
                html = html,
                baseUrl = baseUrl,
            )

            assertEquals(2, doc.footnotes.size)
            val def1 = doc.footnotes.getValue("footnote-1")
            assertEquals("1", def1.label)
            assertEquals(2, def1.targetBlockIndex)
            assertEquals(0, def1.targetCharOffset)
            val para1 = def1.paragraphs.single()
            assertEquals("Overview based on Network 1 and Boustead.", para1.plainText)
            assertEquals(1, para1.links.size)
            assertEquals("https://example.com/net1", para1.links.single().url)
            assertEquals(
                "Network 1",
                para1.plainText.substring(para1.links.single().start, para1.links.single().end),
            )
            assertTrue(
                para1.spans.any {
                    it.style == InlineStyle.ITALIC &&
                        para1.plainText.substring(it.start, it.end) == "Boustead"
                },
            )

            val def3 = doc.footnotes.getValue("footnote-3")
            assertEquals("3", def3.label)
            assertEquals(3, def3.targetBlockIndex)
            assertEquals("Third defined note.", def3.paragraphs.single().plainText)

            val p0 = doc.blocks[0] as DocBlock.Paragraph
            assertEquals(1, p0.text.footnotes.size)
            assertEquals("footnote-1", p0.text.footnotes.single().footnoteId)
            assertEquals("1", p0.text.footnotes.single().label)
            // Missing [2] must NOT falsely match [3] and must restore its external URL
            assertEquals(1, p0.text.links.size)
            assertEquals(
                "https://www.bloomberg.com/opinion/newsletters/2026-12-08/example#footnote-2",
                p0.text.links.single().url,
            )
            assertEquals(
                "[2]",
                p0.text.plainText.substring(p0.text.links.single().start, p0.text.links.single().end),
            )

            val p1 = doc.blocks[1] as DocBlock.Paragraph
            assertEquals(1, p1.text.footnotes.size)
            assertEquals("footnote-3", p1.text.footnotes.single().footnoteId)
            // Prose link with #footnote-1 must remain a normal external link
            assertEquals(1, p1.text.links.size)
            assertEquals("https://other.com/a#footnote-1", p1.text.links.single().url)
            assertEquals(
                "see note",
                p1.text.plainText.substring(p1.text.links.single().start, p1.text.links.single().end),
            )
        }
    }

    @Test
    fun htmlBlockParser_rejectsFalsePositiveAnchorlessFootnotesAndBlockquotes() {
        // 1. Cross-origin [1] with no [1] definition stays external link
        val missingDefDoc = HtmlBlockParser.parseDocument(
            docId = "missing_anchorless",
            title = "Missing",
            author = null,
            html = """<p>Claim<sup><a href="https://other.com/a#footnote-1">[1]</a></sup>.</p>""",
        )
        assertTrue(missingDefDoc.footnotes.isEmpty())
        val missingP0 = missingDefDoc.blocks[0] as DocBlock.Paragraph
        assertEquals("https://other.com/a#footnote-1", missingP0.text.links.single().url)

        // 2. Blockquote [1] is NOT matched as an anchorless footnote definition
        val blockquoteDoc = HtmlBlockParser.parseDocument(
            docId = "blockquote_anchorless",
            title = "Blockquote",
            author = null,
            html = """
                <p>Claim<sup><a href="https://other.com/a#footnote-1">[1]</a></sup>.</p>
                <blockquote><p>[1] Quoted text should not be treated as an endnote.</p></blockquote>
            """.trimIndent(),
        )
        assertTrue(blockquoteDoc.footnotes.isEmpty())
        val bqP0 = blockquoteDoc.blocks[0] as DocBlock.Paragraph
        assertEquals("https://other.com/a#footnote-1", bqP0.text.links.single().url)

        // 3. Generic fragments (#notes, #section-1) do not trigger cross-origin footnote matching
        val genericFragDoc = HtmlBlockParser.parseDocument(
            docId = "generic_frag",
            title = "Generic",
            author = null,
            html = """
                <p>Claim<sup><a href="https://other.com/a#notes">[1]</a></sup> and<sup><a href="https://other.com/a#section-1">[2]</a></sup>.</p>
                <p>[1] Note one.</p>
                <p>[2] Note two.</p>
            """.trimIndent(),
        )
        assertTrue(genericFragDoc.footnotes.isEmpty())
        val genericP0 = genericFragDoc.blocks[0] as DocBlock.Paragraph
        assertEquals(2, genericP0.text.links.size)

        // 4. Out-of-order anchorless definitions are rejected if contradictory
        val outOfOrderDoc = HtmlBlockParser.parseDocument(
            docId = "out_of_order",
            title = "OutOfOrder",
            author = null,
            html = """
                <p>First<sup><a href="https://other.com/a#footnote-1">[1]</a></sup> and second<sup><a href="https://other.com/a#footnote-2">[2]</a></sup>.</p>
                <p>[2] Appears before 1.</p>
                <p>[1] Appears after 2.</p>
            """.trimIndent(),
        )
        assertTrue(outOfOrderDoc.footnotes.isEmpty())
    }

    @Test
    fun htmlBlockParser_extractsPlainTextBracketedNewsletterFootnotesWithoutLinksOrSup() {
        val html = """
            <p>The duty of a company is to pay its debts.[1] A company might also explain word [2] in a postscript.</p>
            <p>[1] This is a little loose, and if you look at say <a href="https://spglobal.com/ratings">S&amp;P Global Ratings' methodology</a>, you will see nuance.</p>
            <p>[2] One more explanation with <em>italic</em> detail.</p>
        """.trimIndent()

        val doc = HtmlBlockParser.parseDocument(
            docId = "plain_newsletter_fn",
            title = "Money Stuff",
            author = "Matt Levine",
            html = html,
        )

        assertEquals(2, doc.footnotes.size)
        val def1 = doc.footnotes.getValue("plain-footnote-1")
        assertEquals("1", def1.label)
        assertEquals(1, def1.targetBlockIndex)
        assertEquals(0, def1.targetCharOffset)
        val para1 = def1.paragraphs.single()
        assertEquals(
            "This is a little loose, and if you look at say S&P Global Ratings' methodology, you will see nuance.",
            para1.plainText,
        )
        assertEquals(1, para1.links.size)
        assertEquals("https://spglobal.com/ratings", para1.links.single().url)
        assertEquals(
            "S&P Global Ratings' methodology",
            para1.plainText.substring(para1.links.single().start, para1.links.single().end),
        )

        val def2 = doc.footnotes.getValue("plain-footnote-2")
        assertEquals("2", def2.label)
        assertEquals(2, def2.targetBlockIndex)
        val para2 = def2.paragraphs.single()
        assertEquals("One more explanation with italic detail.", para2.plainText)
        assertTrue(
            para2.spans.any {
                it.style == InlineStyle.ITALIC &&
                    para2.plainText.substring(it.start, it.end) == "italic"
            },
        )

        val p0 = doc.blocks[0] as DocBlock.Paragraph
        assertEquals(2, p0.text.footnotes.size)
        assertEquals("plain-footnote-1", p0.text.footnotes[0].footnoteId)
        assertEquals("1", p0.text.footnotes[0].label)
        assertEquals("[1]", p0.text.plainText.substring(p0.text.footnotes[0].start, p0.text.footnotes[0].end))
        assertEquals("plain-footnote-2", p0.text.footnotes[1].footnoteId)
        assertEquals("2", p0.text.footnotes[1].label)
        assertEquals("[2]", p0.text.plainText.substring(p0.text.footnotes[1].start, p0.text.footnotes[1].end))
    }

    @Test
    fun htmlBlockParser_rejectsFalsePositivePlainTextBracketedFootnotesAndSupportsMixedAndSinglePunct() {
        // 1. Negative cases: array indexing, inline code, pre block, markdown link, single bare-space [1]
        val negativeCases = listOf(
            "array_index" to """
                <p>Look up arr[1] and x_1[2] in memory.</p>
                <p>[1] Not an endnote.</p>
                <p>[2] Also not an endnote.</p>
            """.trimIndent(),
            "inline_code" to """
                <p>Use <code>foo [1]</code> and <code>bar [2]</code> in code.</p>
                <p>[1] Not an endnote.</p>
                <p>[2] Also not an endnote.</p>
            """.trimIndent(),
            "pre_code_block" to """
                <pre>arr[1] = 42;</pre>
                <p>[1] Not an endnote.</p>
            """.trimIndent(),
            "markdown_link" to """
                <p>See [1](https://example.com) and [2](https://example.org) for details.</p>
                <p>[1] Not an endnote.</p>
                <p>[2] Also not an endnote.</p>
            """.trimIndent(),
            "single_bare_space" to """
                <p>Just some word [1] in prose.</p>
                <p>[1] Single bare-space should not trigger.</p>
            """.trimIndent(),
            "out_of_order_plain" to """
                <p>First.[1] Second.[2]</p>
                <p>[2] Appears before one.</p>
                <p>[1] Appears after two.</p>
            """.trimIndent(),
        )
        for ((id, html) in negativeCases) {
            val doc = HtmlBlockParser.parseDocument(
                docId = id,
                title = id,
                author = null,
                html = html,
            )
            assertTrue("Expected zero footnotes for $id", doc.footnotes.isEmpty())
            doc.blocks.filterIsInstance<DocBlock.Paragraph>().forEach { p ->
                assertTrue("Expected zero footnote spans for $id", p.text.footnotes.isEmpty())
            }
        }

        // 2. Single-footnote with preceding punctuation IS converted
        val singlePunctDoc = HtmlBlockParser.parseDocument(
            docId = "single_punct",
            title = "Single Punct",
            author = null,
            html = """
                <p>A company must pay its debts.[1]</p>
                <p>[1] Punctuation precedes the single bracketed marker.</p>
            """.trimIndent(),
        )
        assertEquals(1, singlePunctDoc.footnotes.size)
        val singleDef = singlePunctDoc.footnotes.getValue("plain-footnote-1")
        assertEquals("1", singleDef.label)
        assertEquals("Punctuation precedes the single bracketed marker.", singleDef.paragraphs.single().plainText)
        val singleP0 = singlePunctDoc.blocks[0] as DocBlock.Paragraph
        assertEquals(1, singleP0.text.footnotes.size)
        assertEquals("plain-footnote-1", singleP0.text.footnotes.single().footnoteId)

        // 3. Mixed article: [1] via <a href="...#footnote-1"> and [2] as plain text .[2]
        val mixedDoc = HtmlBlockParser.parseDocument(
            docId = "mixed_linked_and_plain",
            title = "Mixed",
            author = null,
            html = """
                <p>First claim.<sup><a href="https://www.bloomberg.com/opinion/newsletters/2026-12-08/example#footnote-1">[1]</a></sup> Second claim.[2] Also see [1] again in prose.</p>
                <p>[1] First note via anchorless link.</p>
                <p>[2] Second note via plain text.</p>
            """.trimIndent(),
        )
        assertEquals(2, mixedDoc.footnotes.size)
        assertEquals("First note via anchorless link.", mixedDoc.footnotes.getValue("footnote-1").paragraphs.single().plainText)
        assertEquals("Second note via plain text.", mixedDoc.footnotes.getValue("plain-footnote-2").paragraphs.single().plainText)
        val mixedP0 = mixedDoc.blocks[0] as DocBlock.Paragraph
        assertEquals(2, mixedP0.text.footnotes.size)
        assertEquals("footnote-1", mixedP0.text.footnotes[0].footnoteId)
        assertEquals("plain-footnote-2", mixedP0.text.footnotes[1].footnoteId)
    }

    @Test
    fun htmlBlockParser_extractsPlainTextAsteriskAndSymbolFootnotes() {
        // 1. Real-world Atlantic pattern: inline `article*.` + `<hr/><p><small>*“...”` (no space after `*`)
        val atlanticHtml = """
            <p>It totals 630 words, but I wonder how many of you have the patience to get through even a mere excerpt, which I’ve put at the end of this article*. (Look at the length of that one sentence!)</p>
            <p>All that’s required to improve the status quo is plain language, common sense, and respect for the reader.</p>
            <hr/>
            <p><small>*“With very limited exceptions, California makes a person criminally liable for keeping any firearm.”</small></p>
        """.trimIndent()

        val atlanticDoc = HtmlBlockParser.parseDocument(
            docId = "atlantic_asterisk_fn",
            title = "Why Can't America's Public Schools Communicate in Simple Language?",
            author = "Conor Friedersdorf",
            html = atlanticHtml,
        )

        assertEquals(1, atlanticDoc.footnotes.size)
        val starDef = atlanticDoc.footnotes.getValue("plain-footnote-star")
        assertEquals("*", starDef.label)
        assertEquals(3, starDef.targetBlockIndex)
        assertEquals(0, starDef.targetCharOffset)
        assertEquals(
            "“With very limited exceptions, California makes a person criminally liable for keeping any firearm.”",
            starDef.paragraphs.single().plainText,
        )
        val atlanticP0 = atlanticDoc.blocks[0] as DocBlock.Paragraph
        assertEquals(1, atlanticP0.text.footnotes.size)
        val atlanticSpan = atlanticP0.text.footnotes.single()
        assertEquals("plain-footnote-star", atlanticSpan.footnoteId)
        assertEquals("*", atlanticSpan.label)
        assertEquals("*", atlanticP0.text.plainText.substring(atlanticSpan.start, atlanticSpan.end))

        // 2. Multi-symbol sequence (*, **, †, ‡), post-punctuation (.*), percentage (42%*), inline markdown *Dune* coexistence, and post-<hr> disambiguation over earlier manual bullets
        val multiHtml = """
            <p>* Earlier manual bullet one.</p>
            <p>* Earlier manual bullet two.</p>
            <p>I watched *Dune* and read a claim.* Another stat is 42%** and a third note† plus fourth‡.</p>
            <hr/>
            <p>* First endnote with <a href="https://example.com/source">source link</a>.</p>
            <p>** Second endnote.</p>
            <p>† Dagger note.</p>
            <p>‡ Double dagger note.</p>
        """.trimIndent()

        val multiDoc = HtmlBlockParser.parseDocument(
            docId = "multi_symbol_fn",
            title = "Multi Symbol",
            author = null,
            html = multiHtml,
        )

        assertEquals(4, multiDoc.footnotes.size)
        assertEquals("First endnote with source link.", multiDoc.footnotes.getValue("plain-footnote-star").paragraphs.single().plainText)
        assertEquals("https://example.com/source", multiDoc.footnotes.getValue("plain-footnote-star").paragraphs.single().links.single().url)
        assertEquals("Second endnote.", multiDoc.footnotes.getValue("plain-footnote-star2").paragraphs.single().plainText)
        assertEquals("Dagger note.", multiDoc.footnotes.getValue("plain-footnote-dagger").paragraphs.single().plainText)
        assertEquals("Double dagger note.", multiDoc.footnotes.getValue("plain-footnote-ddagger").paragraphs.single().plainText)

        val bodyPara = multiDoc.blocks[2] as DocBlock.Paragraph
        assertEquals(listOf("*", "**", "†", "‡"), bodyPara.text.footnotes.map { it.label })
        assertEquals(
            listOf("*", "**", "†", "‡"),
            bodyPara.text.footnotes.map { bodyPara.text.plainText.substring(it.start, it.end) },
        )
    }

    @Test
    fun htmlBlockParser_rejectsFalsePositivePlainTextSymbolFootnotesAndSuppressesInEpub() {
        val negativeCases = listOf(
            "markdown_emphasis_body_and_def" to """
                <p>I really enjoyed *Dune* and **Foundation** last week.</p>
                <p>*Correction:* We updated the title.</p>
                <p>**Update:** Another note.</p>
            """.trimIndent(),
            "manual_bullet_list" to """
                <p>Here is a claim*. Look at these items:</p>
                <p>* Bullet item one.</p>
                <p>* Bullet item two.</p>
            """.trimIndent(),
            "math_and_censored_and_scene_break" to """
                <p>Compute 2 * 3 and don't say f*ck or call foo*(bar) or use <code>ptr*</code>.</p>
                <p>* * *</p>
                <p>* Footnote text that has no valid body ref.</p>
            """.trimIndent(),
            "orphan_double_asterisk" to """
                <p>Only a double star claim** without single star.</p>
                <p>** Orphan double-asterisk note.</p>
            """.trimIndent(),
            "out_of_order_symbol_defs" to """
                <p>First claim*. Second claim**.</p>
                <p>** Appears before single star.</p>
                <p>* Appears after double star.</p>
            """.trimIndent(),
            "definition_before_reference" to """
                <p>* Definition appears before the body reference.</p>
                <p>Claim comes later*.</p>
            """.trimIndent(),
            "pre_code_block_asterisk" to """
                <pre>int* ptr = NULL;</pre>
                <p>* Not a footnote for code block.</p>
            """.trimIndent(),
        )

        for ((id, html) in negativeCases) {
            val doc = HtmlBlockParser.parseDocument(
                docId = id,
                title = id,
                author = null,
                html = html,
            )
            if (id == "out_of_order_symbol_defs") {
                // Single `*` is valid on its own, while out-of-order `**` before `*` must be dropped.
                assertEquals("Expected only single * footnote for $id", setOf("plain-footnote-star"), doc.footnotes.keys)
            } else {
                assertTrue("Expected zero footnotes for $id, got ${doc.footnotes.keys}", doc.footnotes.isEmpty())
                doc.blocks.filterIsInstance<DocBlock.Paragraph>().forEach { p ->
                    assertTrue("Expected zero footnote spans for $id", p.text.footnotes.isEmpty())
                }
            }
        }

        // EPUB mode suppresses plain-text symbol footnote fallback (allowAnchorlessFallback = false)
        val epubHtml = """
            <p>An EPUB sentence with an asterisk*.</p>
            <hr/>
            <p><small>*Not converted in EPUB mode.</small></p>
        """.trimIndent()
        val epubParsed = HtmlBlockParser.parseBlocks(epubHtml)
        val resolvedEpub = HtmlFootnoteExtractor.resolveEpubFootnotes(
            blocks = epubParsed.blocks,
            internalLinks = epubParsed.internalLinks,
            anchors = epubParsed.anchors,
            anchorScopes = epubParsed.anchorScopes,
            outOfFlowTargets = emptyMap(),
            footnoteContainerBlockIndices = epubParsed.footnoteContainerBlockIndices,
        )
        assertTrue(resolvedEpub.footnotes.isEmpty())
    }

    @Test
    fun htmlBlockParser_splitsDoubleBrIntoParagraphsAndOmitsContinuationListBullets() {
        // 1. Double <br> (including whitespace, &nbsp;, and 3+ <br>) splits paragraphs; single <br> stays soft newline
        val paraHtml = """
            <p>First para<br><br>Second para<br>
            <br>Third para<br>&nbsp;<br>Fourth para<br><br><br>Fifth para<br>soft line</p>
        """.trimIndent()
        val paraBlocks = HtmlBlockParser.parseBlocks(paraHtml).blocks
        assertEquals(5, paraBlocks.size)
        assertEquals("First para", (paraBlocks[0] as DocBlock.Paragraph).text.plainText)
        assertEquals("Second para", (paraBlocks[1] as DocBlock.Paragraph).text.plainText)
        assertEquals("Third para", (paraBlocks[2] as DocBlock.Paragraph).text.plainText)
        assertEquals("Fourth para", (paraBlocks[3] as DocBlock.Paragraph).text.plainText)
        assertEquals("Fifth para\nsoft line", (paraBlocks[4] as DocBlock.Paragraph).text.plainText)

        // 2. Multi-paragraph <li> via <br><br> and via nested <p> keeps bullet only on first paragraph
        val listHtml = """
            <ul>
              <li>Bullet one para A<br><br>Bullet one para B</li>
              <li><p>Bullet two para A</p><p>Bullet two para B</p></li>
            </ul>
            <ol>
              <li><p>Ordered para A</p><p>Ordered para B</p></li>
              <li>Ordered item two</li>
            </ol>
        """.trimIndent()
        val listBlocks = HtmlBlockParser.parseBlocks(listHtml).blocks.filterIsInstance<DocBlock.ListItem>()
        assertEquals(7, listBlocks.size)
        assertEquals("•" to "Bullet one para A", listBlocks[0].prefix to listBlocks[0].text.plainText)
        assertEquals("" to "Bullet one para B", listBlocks[1].prefix to listBlocks[1].text.plainText)
        assertEquals("•" to "Bullet two para A", listBlocks[2].prefix to listBlocks[2].text.plainText)
        assertEquals("" to "Bullet two para B", listBlocks[3].prefix to listBlocks[3].text.plainText)
        assertEquals("1." to "Ordered para A", listBlocks[4].prefix to listBlocks[4].text.plainText)
        assertEquals("" to "Ordered para B", listBlocks[5].prefix to listBlocks[5].text.plainText)
        assertEquals("2." to "Ordered item two", listBlocks[6].prefix to listBlocks[6].text.plainText)

        // 3. Double <br> inside <blockquote> keeps same quoteGroupId, preserves inline emphasis across break,
        //    and does not split <h2> headings
        val mixedHtml = """
            <blockquote><em>Quote one<br><br>Quote two</em></blockquote>
            <h2>Heading line 1<br><br>Heading line 2</h2>
        """.trimIndent()
        val mixedBlocks = HtmlBlockParser.parseBlocks(mixedHtml).blocks
        assertEquals(3, mixedBlocks.size)
        val q1 = mixedBlocks[0] as DocBlock.Blockquote
        val q2 = mixedBlocks[1] as DocBlock.Blockquote
        assertTrue(q1.quoteGroupId > 0)
        assertEquals(q1.quoteGroupId, q2.quoteGroupId)
        assertEquals("Quote one", q1.text.plainText)
        assertEquals("Quote two", q2.text.plainText)
        assertTrue(q1.text.spans.any { it.style == InlineStyle.ITALIC })
        assertTrue(q2.text.spans.any { it.style == InlineStyle.ITALIC })
        val h2 = mixedBlocks[2] as DocBlock.Heading
        assertEquals(2, h2.level)
        assertEquals("Heading line 1\nHeading line 2", h2.text.plainText)
    }

    @Test
    fun anchorlessFootnotes_sharingGenericFragmentKey_produceDistinctDefinitionsAndReuseRepeatedRef() {
        val html = """
            <p>First claim<a href="#footnote">[1]</a> and second claim<a href="#footnote">[2]</a> and repeat<a href="#footnote">[1]</a>.</p>
            <p>[1] First note body.</p>
            <p>[2] Second note body.</p>
        """.trimIndent()
        val parsed = HtmlBlockParser.parseDocument(docId = "fn_test", title = "T", author = null, html = html)
        val bodyPara = parsed.blocks.first() as DocBlock.Paragraph
        assertEquals(3, bodyPara.text.footnotes.size)

        val fn1 = bodyPara.text.footnotes[0]
        val fn2 = bodyPara.text.footnotes[1]
        val fn1Repeat = bodyPara.text.footnotes[2]

        assertFalse("Expected distinct footnoteId for [1] and [2]", fn1.footnoteId == fn2.footnoteId)
        assertEquals("Expected repeated [1] to reuse same footnoteId", fn1.footnoteId, fn1Repeat.footnoteId)

        val def1 = parsed.footnotes[fn1.footnoteId]
        val def2 = parsed.footnotes[fn2.footnoteId]
        assertNotNull(def1)
        assertNotNull(def2)
        assertTrue(def1!!.paragraphs.joinToString(" ") { it.plainText }.contains("First note body"))
        assertTrue(def2!!.paragraphs.joinToString(" ") { it.plainText }.contains("Second note body"))
        assertFalse(def1.targetBlockIndex == def2.targetBlockIndex)
    }

    @Test
    fun anchorlessFootnotes_supportListItemDefinitionsPartialLisRetentionRepeatedRefsAndEpubSuppression() {
        // 1. <li>[1] ...</li> endnote definitions + repeated anchorless ref to [1]
        val listEndnoteHtml = """
            <p>Claim one<a href="https://other.com/post#footnote-1">[1]</a>, claim two<a href="https://other.com/post#footnote-2">[2]</a>, and again<a href="https://other.com/post#footnote-1">[1]</a>.</p>
            <ol>
              <li>[1] First endnote inside list item.</li>
              <li>[2] Second endnote inside list item.</li>
            </ol>
        """.trimIndent()
        val listDoc = HtmlBlockParser.parseDocument(docId = "li_anchorless", title = "List Notes", author = null, html = listEndnoteHtml)
        val listPara = listDoc.blocks.first() as DocBlock.Paragraph
        assertEquals(3, listPara.text.footnotes.size)
        assertEquals(listPara.text.footnotes[0].footnoteId, listPara.text.footnotes[2].footnoteId)
        assertFalse(listPara.text.footnotes[0].footnoteId == listPara.text.footnotes[1].footnoteId)
        assertEquals("First endnote inside list item.", listDoc.footnotes.getValue(listPara.text.footnotes[0].footnoteId).paragraphs.single().plainText)
        assertEquals("Second endnote inside list item.", listDoc.footnotes.getValue(listPara.text.footnotes[1].footnoteId).paragraphs.single().plainText)

        // 2. Partial LIS retention: [1], [2], [3] refs where [1] and [3] are monotonic and [2] is out of order after [3]
        val partialLisHtml = """
            <p>One<a href="https://other.com/post#footnote-1">[1]</a>, two<a href="https://other.com/post#footnote-2">[2]</a>, three<a href="https://other.com/post#footnote-3">[3]</a>.</p>
            <p>[1] Endnote one.</p>
            <p>[3] Endnote three.</p>
            <p>[2] Out-of-order endnote two.</p>
        """.trimIndent()
        val partialDoc = HtmlBlockParser.parseDocument(docId = "partial_lis", title = "Partial LIS", author = null, html = partialLisHtml)
        val partialPara = partialDoc.blocks.first() as DocBlock.Paragraph
        assertEquals(2, partialPara.text.footnotes.size)
        assertEquals(listOf("1", "3"), partialPara.text.footnotes.map { it.label })
        assertEquals(1, partialPara.text.links.size)
        assertEquals("[2]", partialPara.text.plainText.substring(partialPara.text.links.single().start, partialPara.text.links.single().end))

        // 3. HtmlFootnoteExtractor.resolveEpubFootnotes suppresses anchorless fallback (allowAnchorlessFallback = false)
        val epubParsed = HtmlBlockParser.parseBlocks(
            """
            <p>EPUB claim<a href="https://other.com/post#footnote-1">[1]</a>.</p>
            <p>[1] Unanchored paragraph should not match in EPUB mode.</p>
            """.trimIndent(),
        )
        val resolvedEpub = HtmlFootnoteExtractor.resolveEpubFootnotes(
            blocks = epubParsed.blocks,
            internalLinks = epubParsed.internalLinks,
            anchors = epubParsed.anchors,
            anchorScopes = epubParsed.anchorScopes,
            outOfFlowTargets = emptyMap(),
            footnoteContainerBlockIndices = epubParsed.footnoteContainerBlockIndices,
        )
        assertTrue(resolvedEpub.footnotes.isEmpty())
    }

    @Test
    fun epubParser_honorsIsCancelledInSpineAndNonLinearEndnoteLoops() {
        val tempDir = Files.createTempDirectory("epub_cancel_test").toFile()
        try {
            val epubFile = File(tempDir, "cancel.epub")
            val cacheDir = File(tempDir, "cache").apply { mkdirs() }
            writeZip(
                epubFile,
                mapOf(
                    "META-INF/container.xml" to """
                        <?xml version="1.0"?>
                        <container version="1.0" xmlns="urn:oasis:names:tc:opendocument:xmlns:container">
                          <rootfiles><rootfile full-path="OEBPS/content.opf" media-type="application/oebps-package+xml"/></rootfiles>
                        </container>
                    """.trimIndent().toByteArray(),
                    "OEBPS/content.opf" to """
                        <?xml version="1.0" encoding="utf-8"?>
                        <package xmlns="http://www.idpf.org/2007/opf" version="2.0">
                          <metadata xmlns:dc="http://purl.org/dc/elements/1.1/">
                            <dc:title>Cancel Test</dc:title>
                          </metadata>
                          <manifest>
                            <item id="ch1" href="ch1.xhtml" media-type="application/xhtml+xml"/>
                            <item id="ch2" href="ch2.xhtml" media-type="application/xhtml+xml"/>
                            <item id="notes" href="notes.xhtml" media-type="application/xhtml+xml"/>
                          </manifest>
                          <spine>
                            <itemref idref="ch1"/>
                            <itemref idref="ch2"/>
                            <itemref idref="notes" linear="no"/>
                          </spine>
                        </package>
                    """.trimIndent().toByteArray(),
                    "OEBPS/ch1.xhtml" to """
                        <html><body><p>Chapter one with note<a href="notes.xhtml#n1">[1]</a>.</p></body></html>
                    """.trimIndent().toByteArray(),
                    "OEBPS/ch2.xhtml" to """
                        <html><body><p>Chapter two body.</p></body></html>
                    """.trimIndent().toByteArray(),
                    "OEBPS/notes.xhtml" to """
                        <html><body><p id="n1">Endnote one explanation.</p></body></html>
                    """.trimIndent().toByteArray(),
                ),
            )

            // 1. Cancel on 2nd spine item
            var spineChecks = 0
            val spineErr = runCatching {
                EpubParser.parse(
                    docId = "cancel_spine",
                    epubFile = epubFile,
                    assetCacheRootDir = cacheDir,
                    isCancelled = {
                        spineChecks++
                        spineChecks >= 2
                    },
                )
            }.exceptionOrNull()
            assertTrue("Expected CancellationException in spine loop, got $spineErr", spineErr is kotlinx.coroutines.CancellationException)
            assertEquals(2, spineChecks)

            // 2. Allow both spine items (checks 1 & 2), cancel on non-linear endnote loop (check 3)
            var endnoteChecks = 0
            val endnoteErr = runCatching {
                EpubParser.parse(
                    docId = "cancel_endnote",
                    epubFile = epubFile,
                    assetCacheRootDir = cacheDir,
                    isCancelled = {
                        endnoteChecks++
                        endnoteChecks >= 3
                    },
                )
            }.exceptionOrNull()
            assertTrue("Expected CancellationException in non-linear endnote loop, got $endnoteErr", endnoteErr is kotlinx.coroutines.CancellationException)
            assertEquals(3, endnoteChecks)
        } finally {
            tempDir.deleteRecursively()
        }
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
    fun epubParser_textOnlyModeProducesIdenticalBlocksOffsetsTotalCharsAndHashWithZeroImageExtraction() {
        val tempDir = Files.createTempDirectory("epub_text_only_test").toFile()
        try {
            val epubFile = File(tempDir, "book_with_css_and_images.epub")
            val cssBytes = """
                body { font-family: serif; }
                .shout { text-transform: uppercase; font-weight: bold; }
                p.lead { text-indent: 1.5em; margin-top: 1em; }
            """.trimIndent().toByteArray(StandardCharsets.UTF_8)
            writeZip(
                epubFile,
                ReaderTestFixtures.buildMinimalEpubEntries(
                    title = "Oathbringer Sample",
                    author = "Brandon Sanderson",
                    coverBytes = makeValidPngHeader(width = 320, height = 480),
                    extraAssets = mapOf(
                        "styles.css" to ("text/css" to cssBytes),
                        "fig1.png" to ("image/png" to makeValidPngHeader(width = 600, height = 400)),
                    ),
                    chapters = listOf(
                        "Chapter 1" to """
                            <html>
                              <head><link rel="stylesheet" href="styles.css"/></head>
                              <body>
                                <h1 class="shout">Chapter One</h1>
                                <p class="lead">Kaladin looked out across the storm.</p>
                                <img src="fig1.png" alt="Highstorm map"/>
                                <p>Bridge Four assembled at dawn.</p>
                              </body>
                            </html>
                        """.trimIndent(),
                        "Chapter 2" to """
                            <html>
                              <head><link rel="stylesheet" href="styles.css"/></head>
                              <body>
                                <h1>Chapter Two</h1>
                                <p>Shallan opened her sketchbook in Urithiru.</p>
                              </body>
                            </html>
                        """.trimIndent(),
                    ),
                ),
            )

            val fullCacheRoot = File(tempDir, "cache_full")
            val textOnlyCacheRoot = File(tempDir, "cache_text_only")

            val fullResult = EpubParser.parse(
                docId = "book_parity",
                epubFile = epubFile,
                assetCacheRootDir = fullCacheRoot,
                extractImages = true,
                parseCss = true,
            )
            val textOnlyResult = EpubParser.parse(
                docId = "book_parity",
                epubFile = epubFile,
                assetCacheRootDir = textOnlyCacheRoot,
                extractImages = false,
                parseCss = false,
            )

            // Zero image extraction in text-only mode
            assertNotNull(fullResult.extractedCoverFile)
            assertNull(textOnlyResult.extractedCoverFile)
            assertFalse("text-only parse must not create asset cache directory", textOnlyCacheRoot.exists())
            assertTrue(
                textOnlyResult.document.blocks
                    .filterIsInstance<DocBlock.ImageBlock>()
                    .all { it.localPath == null },
            )
            assertTrue(
                textOnlyResult.document.blocks
                    .filterIsInstance<DocBlock.Paragraph>()
                    .all { it.publisherStyle == null },
            )

            // Identical DocBlock sequence (by class, plain text, and charLength), offsets, totalChars, TOC, and contentHash
            assertEquals(fullResult.document.blocks.size, textOnlyResult.document.blocks.size)
            for (i in fullResult.document.blocks.indices) {
                val fb = fullResult.document.blocks[i]
                val tb = textOnlyResult.document.blocks[i]
                assertEquals("Block class mismatch at $i", fb::class, tb::class)
                assertEquals("Block charLength mismatch at $i", fb.charLength(), tb.charLength())
                assertEquals(
                    "Block text mismatch at $i",
                    XRayChunker.extractBlockPlainText(fb),
                    XRayChunker.extractBlockPlainText(tb),
                )
            }
            assertTrue(fullResult.document.blockStartOffsets.contentEquals(textOnlyResult.document.blockStartOffsets))
            assertEquals(fullResult.document.totalChars, textOnlyResult.document.totalChars)
            assertEquals(fullResult.document.toc, textOnlyResult.document.toc)
            assertEquals(
                XRayChunker.computeContentHash(fullResult.document),
                XRayChunker.computeContentHash(textOnlyResult.document),
            )
        } finally {
            tempDir.deleteRecursively()
        }
    }

    companion object {
        fun makeValidPngHeader(width: Int, height: Int): ByteArray =
            ReaderTestFixtures.makeValidPngHeader(width, height)

        fun writeZip(dest: File, entries: Map<String, ByteArray>) =
            ReaderTestFixtures.writeZip(dest, entries)
    }
}
