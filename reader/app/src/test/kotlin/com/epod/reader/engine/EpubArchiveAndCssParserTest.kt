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
import com.epod.reader.engine.epub.EpubCssParser
import com.epod.reader.engine.epub.EpubCssStylesheet
import com.epod.reader.engine.epub.EpubParser
import com.epod.reader.engine.epub.EpubRemoteOpfSniffer
import com.epod.reader.engine.epub.EpubSeriesMetadata
import com.epod.reader.engine.epub.ZipEntryIndex
import com.epod.reader.engine.html.HtmlBlockParser
import com.epod.reader.engine.layout.AndroidStaticLayoutMeasurer
import com.epod.reader.engine.model.BlockTextAlign
import com.epod.reader.engine.model.CssFontStyle
import com.epod.reader.engine.model.CssFontWeight
import com.epod.reader.engine.model.DocBlock
import com.epod.reader.engine.model.ImageUnavailableReason
import com.epod.reader.engine.model.InlineStyle
import com.epod.reader.engine.model.charLength
import com.epod.reader.engine.xray.XRayChunker


class EpubArchiveAndCssParserTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun epubParser_parsesEpub3NavTocRelativeAssetsCoverAndIsbn() {
        val tempDir = tempFolder.newFolder("epub3_test")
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
    }

    @Test
    fun epubParser_parsesEpub2NcxAndSvgWrappedCoverAndBlocksZipSlip() {
        val tempDir = tempFolder.newFolder("epub2_test")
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
        val tempDir = tempFolder.newFolder("epub_bounds_test")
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
    }

    @Test
    fun epubParser_marksAnimatedGifAndWebpBlocksAndRetainsSiblingForPlayback() {
        val tempDir = tempFolder.newFolder("epub_anim_test")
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
        val repo = com.epod.reader.data.content.MonochromeArtworkRepository(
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
    }

    @Test
    fun `EpubParser skips overlong entry names, finds OPF via ZipEntryIndex, and rejects archives over 25k entries`() {
        val tempRoot = tempFolder.newFolder("epub_bounds_test")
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
    }

    @Test
    fun `EpubParser parses Calibre EPUB2 and EPUB3 series metadata including prequels, entity decoding, and bounds`() {
        val tempRoot = tempFolder.newFolder("epub_series_parse_test")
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
    fun epubParser_extractsPiranesiCssAndPreservesInlineAndBlockStyles() {
        val tempDir = tempFolder.newFolder("epub_css_test")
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
        val tempDir = tempFolder.newFolder("epub_css_caps_test")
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
        val tempDir = tempFolder.newFolder("epub_inline_style_caps")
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
    }

    @Test
    fun epubParser_extractsEpub3AsideAndEpub2LinearAndNonLinearFootnotes() {
        val tempDir = tempFolder.newFolder("epub_fn_test")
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
    }

    @Test
    fun epubParser_attachesNonSymbolCrossChapterBacklinkUsingSourceChapterPath() {
        val tempDir = tempFolder.newFolder("epub_cross_bl_test")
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
    }

    @Test
    fun epubParser_honorsIsCancelledInSpineAndNonLinearEndnoteLoops() {
        val tempDir = tempFolder.newFolder("epub_cancel_test")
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
    }

    @Test
    fun epubParser_textOnlyModeProducesIdenticalBlocksOffsetsTotalCharsAndHashWithZeroImageExtraction() {
        val tempDir = tempFolder.newFolder("epub_text_only_test")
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
    }

    @Test
    fun epubParser_marksMissingImageAssetsAsUnavailable() {
        val tempDir = tempFolder.newFolder("epub_missing_img")
        val epubFile = File(tempDir, "missing_img.epub")
        writeZip(
            dest = epubFile,
            entries = mapOf(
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
                    <package version="3.0" xmlns="http://www.idpf.org/2007/opf">
                      <metadata xmlns:dc="http://purl.org/dc/elements/1.1/">
                        <dc:title>Missing Asset Book</dc:title>
                      </metadata>
                      <manifest>
                        <item id="ch1" href="ch1.xhtml" media-type="application/xhtml+xml"/>
                      </manifest>
                      <spine><itemref idref="ch1"/></spine>
                    </package>
                """.trimIndent().toByteArray(),
                "OEBPS/ch1.xhtml" to """
                    <html xmlns="http://www.w3.org/1999/xhtml">
                      <body>
                        <img src="images/nonexistent.png" alt="Missing figure"/>
                        <img src="images/missing_anim.gif" alt="Missing animation"/>
                      </body>
                    </html>
                """.trimIndent().toByteArray(),
            ),
        )

        val result = EpubParser.parse(
            docId = "book_missing_img",
            epubFile = epubFile,
            assetCacheRootDir = File(tempDir, "cache"),
        )
        val images = result.document.blocks.filterIsInstance<DocBlock.ImageBlock>()
        assertEquals(2, images.size)
        assertTrue(images.all { it.localPath == null })
        assertTrue(images.all { it.unavailableReason == ImageUnavailableReason.UNAVAILABLE })
        assertFalse(images[0].isAnimated)
        assertTrue(images[1].isAnimated)
    }

    companion object {
        fun makeValidPngHeader(width: Int, height: Int): ByteArray =
            ReaderTestFixtures.makeValidPngHeader(width, height)

        fun writeZip(dest: File, entries: Map<String, ByteArray>) =
            ReaderTestFixtures.writeZip(dest, entries)
    }
}
