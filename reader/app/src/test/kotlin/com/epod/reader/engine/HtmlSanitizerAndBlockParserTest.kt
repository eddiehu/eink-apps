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
import com.epod.reader.engine.html.HtmlBlockParser
import com.epod.reader.engine.html.HtmlFootnoteExtractor
import com.epod.reader.engine.model.AnchorPosition
import com.epod.reader.engine.model.CssFontStyle
import com.epod.reader.engine.model.DocBlock
import com.epod.reader.engine.model.InlineLinkSpan
import com.epod.reader.engine.model.InlineStyle
import com.epod.reader.engine.model.InlineStyleSpan
import com.epod.reader.engine.model.ParsedDocument
import com.epod.reader.engine.model.RichText


class HtmlSanitizerAndBlockParserTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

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
        val tempDir = tempFolder.newFolder("cdm_header_chars_test")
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
        val bodyText = "Word ".repeat(1_280).trim() // ~6,399 chars
        val htmlFile = File(tempDir, "zero_char_count.html").apply {
            writeText("<p>$bodyText</p>")
        }
        val doc = com.epod.reader.data.db.ReaderDocumentEntity(
            id = "art_zero_chars",
            kind = com.epod.reader.data.db.DocumentKinds.ARTICLE,
            location = com.epod.reader.data.db.DocumentLocations.FEED,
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
        val tempDir = tempFolder.newFolder("cdm_links_test")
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
        val htmlFile = File(tempDir, "linked_article.html").apply {
            writeText("<p>Visit <a href=\"/docs\">docs</a>.</p>")
        }
        val doc = com.epod.reader.data.db.ReaderDocumentEntity(
            id = "art_src_url",
            kind = com.epod.reader.data.db.DocumentKinds.ARTICLE,
            location = com.epod.reader.data.db.DocumentLocations.LATER,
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
}
