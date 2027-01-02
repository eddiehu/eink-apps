package com.epod.reader.engine

import com.epod.reader.testutil.ReaderTestFixtures.writeZip
import java.io.File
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
import com.epod.reader.engine.html.HtmlBlockParser
import com.epod.reader.engine.layout.AndroidStaticLayoutMeasurer
import com.epod.reader.engine.model.BlockTextAlign
import com.epod.reader.engine.model.CssFontStyle
import com.epod.reader.engine.model.CssFontWeight
import com.epod.reader.engine.model.DocBlock
import com.epod.reader.engine.model.InlineStyle

class EpubCssAndFootnotesParserTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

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

}
