package com.epod.reader.engine

import com.epod.reader.testutil.ReaderTestFixtures
import java.io.File
import java.nio.file.Files
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class HtmlAndEpubParserTest {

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
        assertTrue(figCap.text.spans.any { it.style == InlineStyle.ITALIC })

        val tableHeader = blocks[9] as DocBlock.Paragraph
        val tableRow = blocks[10] as DocBlock.Paragraph
        assertEquals("Metric | Target", tableHeader.text.plainText)
        assertEquals("Cold Start | < 700 ms", tableRow.text.plainText)

        // Ensure script/nav/footer text was completely stripped
        val fullText = blocks.joinToString("\n") { it.toString() }
        assertTrue("Skip Nav" !in fullText)
        assertTrue("evil" !in fullText)
        assertTrue("Copyright ignored" !in fullText)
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

            assertEquals("Chapter 2: Optics", toc[1].title)
            assertEquals(3, toc[1].blockIndex)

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

        assertTrue("Expected linear SVG unwrap (<250ms), took ${elapsedMs}ms", elapsedMs < 250L)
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
            val deepOpen = "<div>".repeat(600)
            val deepClose = "</div>".repeat(600)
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

            // Deeply nested nav XML (>256 levels) parses without StackOverflowError
            val parsed = EpubParser.parse("doc_dot", epubFile, cacheRoot)
            assertEquals("Deep Nav Book", parsed.document.title)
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
