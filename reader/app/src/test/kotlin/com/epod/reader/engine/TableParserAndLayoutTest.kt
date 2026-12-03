package com.epod.reader.engine

import com.epod.reader.testutil.DeterministicTestMeasurer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class TableParserAndLayoutTest {

    @Test
    fun htmlTableParser_normalizesSectionsColspanRowspanCaptionAndNumericAlignment() {
        val html = """
            <html><body>
              <table>
                <caption>Q4 Operating Summary</caption>
                <tfoot>
                  <tr><th scope="row">Total</th><td style="text-align: center;">-</td><td>$9,400.00</td><td>+12.4%</td></tr>
                </tfoot>
                <thead>
                  <tr><th>Year</th><th colspan="2">Revenue Breakdown</th><th>YoY</th></tr>
                </thead>
                <tbody>
                  <tr><td>2023</td><td rowspan="2">Hardware</td><td>$4,100.00</td><td>8.1%</td></tr>
                  <tr><td>2024</td><td>$5,300.00</td><td>N/A</td></tr>
                </tbody>
              </table>
            </body></html>
        """.trimIndent()

        val parsed = HtmlBlockParser.parseBlocks(html)
        val table = parsed.blocks.single() as DocBlock.TableBlock

        assertEquals("Q4 Operating Summary", table.caption?.plainText)
        assertEquals(4, table.columnCount)
        assertTrue(table.hasExplicitHeader)
        assertEquals(4, table.rows.size)

        // Section ordering: thead -> tbody -> tfoot
        assertTrue(table.rows[0].isHeaderRow)
        assertFalse(table.rows[1].isHeaderRow)
        assertFalse(table.rows[2].isHeaderRow)
        assertTrue(table.rows[3].isFooterRow)

        // Header colspan
        assertEquals("Revenue Breakdown", table.rows[0].cells[1].text.plainText)
        assertEquals(2, table.rows[0].cells[1].colSpan)

        // Rowspan inserts placeholder in column 1 of row 2
        assertEquals("Hardware", table.rows[1].cells[1].text.plainText)
        assertTrue(table.rows[2].cells[1].isRowSpanPlaceholder)
        assertEquals("", table.rows[2].cells[1].text.plainText)
        assertEquals("$5,300.00", table.rows[2].cells[2].text.plainText)

        // Footer row alignment preserved from CSS; Col 0 years stay START; numeric cols 2 & 3 infer END
        assertEquals(TableColumnAlign.START, table.columnAlignments[0])
        assertEquals(TableColumnAlign.END, table.columnAlignments[2])
        assertEquals(TableColumnAlign.END, table.columnAlignments[3])
        assertEquals(TableColumnAlign.CENTER, table.rows[3].cells[1].align)
    }

    @Test
    fun htmlTableParser_flattensLayoutTablesAndPreservesDeferredImages() {
        val html = """
            <html><body>
              <table role="presentation">
                <tr><td><p>Hero paragraph</p><img src="/img/hero.png" alt="Hero" width="300" height="200"></td></tr>
              </table>
              <p>Following body</p>
            </body></html>
        """.trimIndent()

        val resolved = HtmlBlockParser.parseBlocks(
            html = html,
            imageResolver = { src ->
                ResolvedImageAsset(localPath = "/cache/$src", intrinsicWidth = 300, intrinsicHeight = 200)
            },
        )
        assertFalse(resolved.blocks.any { it is DocBlock.TableBlock })
        assertTrue(resolved.blocks.any { it is DocBlock.Paragraph && it.text.plainText == "Hero paragraph" })
        val img = resolved.blocks.filterIsInstance<DocBlock.ImageBlock>().single()
        assertEquals("/cache//img/hero.png", img.localPath)
        assertEquals("Following body", (resolved.blocks.last() as DocBlock.Paragraph).text.plainText)
    }

    @Test
    fun htmlTableParser_enforcesRowCapCleanly() {
        val rowsHtml = (1..220).joinToString("") { idx ->
            "<tr><td>Item $idx</td><td>${idx * 10}</td></tr>"
        }
        val html = "<table><tr><th>Name</th><th>Score</th></tr>$rowsHtml</table>"

        val table = HtmlBlockParser.parseBlocks(html).blocks.single() as DocBlock.TableBlock
        assertEquals(200, table.rows.size)
        assertTrue(table.truncatedByCap)
    }

    @Test
    fun htmlFootnoteExtractor_resolvesCellFootnotesAnchorsAndBacklinks() {
        val html = """
            <html><body>
              <table>
                <tr><th>Metric</th><th>Value</th></tr>
                <tr id="target-row"><td>Latency<a id="ref-lat" href="#fn-1">[1]</a></td><td>42 ms <a id="ref-aside" href="#fn-2">[2]</a></td></tr>
              </table>
              <section class="footnotes">
                <ol>
                  <li id="fn-1"><p>Measured on Carta 1300 <a href="#ref-lat">&#8617;</a></p></li>
                </ol>
              </section>
              <aside id="fn-2" epub:type="footnote"><p>Second out-of-flow note inside cell.</p></aside>
            </body></html>
        """.trimIndent()

        val parsedRaw = HtmlBlockParser.parseBlocks(html)
        val rawTable = parsedRaw.blocks[0] as DocBlock.TableBlock
        assertEquals(AnchorPosition(blockIndex = 0, charOffset = rawTable.charOffsetForCell(1, 0, 0)), parsedRaw.anchors["target-row"])

        val doc = HtmlBlockParser.parseDocument(docId = "tbl_fn", title = "T", author = null, html = html)
        val table = doc.blocks[0] as DocBlock.TableBlock

        val cellWithFn = table.rows[1].cells[0].text
        assertTrue(cellWithFn.footnotes.any { it.footnoteId == "fn-1" })
        val cellWithAsideFn = table.rows[1].cells[1].text
        assertTrue(cellWithAsideFn.footnotes.any { it.footnoteId == "fn-2" })

        val fnDef = doc.footnotes["fn-1"]
        assertNotNull(fnDef)
        assertEquals(1, fnDef!!.targetBlockIndex)
        assertEquals(0, fnDef.targetCharOffset)
        assertEquals("Measured on Carta 1300", fnDef.paragraphs.first().plainText)
        val noteBlockText = when (val b = doc.blocks[1]) {
            is DocBlock.ListItem -> b.text
            is DocBlock.Paragraph -> b.text
            else -> error("Expected ListItem or Paragraph footnote block, got $b")
        }
        val backlinkSpan = noteBlockText.backlinks.single()
        assertEquals(0, backlinkSpan.targetBlockIndex)
        assertEquals(table.charOffsetForCell(1, 0, 7), backlinkSpan.targetCharOffset)
        assertNotNull(doc.footnotes["fn-2"])
    }

    @Test
    fun tableLayoutEngine_selectsGridWideScrollAndStackedCardsByModeAndWidth() {
        val measurer = DeterministicTestMeasurer()
        val engine = PageLayoutEngine(measurer = measurer)

        val narrowTable = DocBlock.TableBlock(
            caption = null,
            columnCount = 2,
            columnAlignments = listOf(TableColumnAlign.START, TableColumnAlign.END),
            hasExplicitHeader = true,
            rows = listOf(
                TableRow(
                    isHeaderRow = true,
                    cells = listOf(TableCell(RichText.plain("Key"), isHeader = true), TableCell(RichText.plain("Val"), isHeader = true)),
                ),
                TableRow(cells = listOf(TableCell(RichText.plain("A")), TableCell(RichText.plain("10")))),
            ),
        )
        val narrowDoc = ParsedDocument(
            docId = "narrow_tbl",
            title = "Narrow",
            author = null,
            blocks = listOf(narrowTable),
            toc = emptyList(),
            totalChars = narrowTable.charLength(),
        )
        val narrowPaginated = engine.paginate(
            doc = narrowDoc,
            viewportWidthPx = 480,
            viewportHeightPx = 800,
            formatting = ReaderFormatting(),
            density = 1.5f,
            scaledDensity = 1.5f,
            enableWideTableHorizontalScroll = false,
        )
        val narrowSlice = narrowPaginated.pages.first().items.filterIsInstance<PageSlice.TableSlice>().single()
        assertEquals(TableRenderMode.GRID, narrowSlice.renderMode)
        assertFalse(narrowSlice.isWideTable)

        val wideTable = DocBlock.TableBlock(
            caption = RichText.plain("Wide Matrix"),
            columnCount = 6,
            columnAlignments = List(6) { TableColumnAlign.START },
            hasExplicitHeader = true,
            rows = listOf(
                TableRow(
                    isHeaderRow = true,
                    cells = (1..6).map { TableCell(RichText.plain("HeaderColumn$it"), isHeader = true) },
                ),
                TableRow(
                    cells = (1..6).map { TableCell(RichText.plain("LongCellValue-$it")) },
                ),
                TableRow(
                    cells = (1..6).map { TableCell(RichText.plain("AnotherLongValue-$it")) },
                ),
            ),
        )
        val wideDoc = ParsedDocument(
            docId = "wide_tbl",
            title = "Wide",
            author = null,
            blocks = listOf(wideTable),
            toc = emptyList(),
            totalChars = wideTable.charLength(),
        )

        val einkPaginated = engine.paginate(
            doc = wideDoc,
            viewportWidthPx = 480,
            viewportHeightPx = 800,
            formatting = ReaderFormatting(),
            density = 1.5f,
            scaledDensity = 1.5f,
            enableWideTableHorizontalScroll = false,
        )
        val stackedSlice = einkPaginated.pages.first().items.filterIsInstance<PageSlice.TableSlice>().single()
        assertEquals(TableRenderMode.STACKED_CARDS, stackedSlice.renderMode)
        assertTrue(stackedSlice.isWideTable)
        assertNotNull(stackedSlice.expandButtonRectPx)

        val scrollPaginated = engine.paginate(
            doc = wideDoc,
            viewportWidthPx = 480,
            viewportHeightPx = 800,
            formatting = ReaderFormatting(),
            density = 1.5f,
            scaledDensity = 1.5f,
            enableWideTableHorizontalScroll = true,
        )
        val wideGridSlice = scrollPaginated.pages.first().items.filterIsInstance<PageSlice.TableSlice>().single()
        assertEquals(TableRenderMode.WIDE_SCROLL_GRID, wideGridSlice.renderMode)
        assertTrue(wideGridSlice.isWideTable)
        assertTrue(wideGridSlice.virtualWidthPx > wideGridSlice.widthPx)
        assertNotNull(wideGridSlice.expandButtonRectPx)
    }

    @Test
    fun tableLayoutEngine_paginatesHeadersSplitsGiantRowsAndRespectsFinalFooterReserve() {
        val measurer = DeterministicTestMeasurer()
        val engine = PageLayoutEngine(measurer = measurer)

        val longWords = (1..60).joinToString(" ") { "token$it" }
        val table = DocBlock.TableBlock(
            caption = RichText.plain("Long Multi-Page Table"),
            columnCount = 2,
            columnAlignments = listOf(TableColumnAlign.START, TableColumnAlign.START),
            hasExplicitHeader = true,
            rows = buildList {
                add(
                    TableRow(
                        isHeaderRow = true,
                        cells = listOf(TableCell(RichText.plain("ID"), isHeader = true), TableCell(RichText.plain("Details"), isHeader = true)),
                    ),
                )
                add(TableRow(cells = listOf(TableCell(RichText.plain("R0")), TableCell(RichText.plain(longWords)))))
                for (i in 1..16) {
                    add(TableRow(cells = listOf(TableCell(RichText.plain("R$i")), TableCell(RichText.plain("Row summary line $i")))))
                }
            },
        )
        val doc = ParsedDocument(
            docId = "split_tbl",
            title = "Split",
            author = null,
            blocks = listOf(table),
            toc = emptyList(),
            totalChars = table.charLength(),
        )

        val footerReservePx = 90
        val viewportH = 600
        val paginated = engine.paginate(
            doc = doc,
            viewportWidthPx = 480,
            viewportHeightPx = viewportH,
            formatting = ReaderFormatting(),
            density = 1.5f,
            scaledDensity = 1.5f,
            finalPageFooterReservePx = footerReservePx,
            enableWideTableHorizontalScroll = false,
        )

        assertTrue("Expected multi-page table pagination", paginated.pageCount >= 2)
        val contSlice = paginated.pages[1].items.filterIsInstance<PageSlice.TableSlice>().first()
        assertTrue(contSlice.isContinuation)
        assertTrue(contSlice.repeatedHeaderRowCount >= 1)
        assertTrue(contSlice.rows.any { it.isRepeatedHeader })

        // Final page footer reserve honored
        val lastPage = paginated.pages.last()
        assertTrue(lastPage.isFinalPage)
        assertTrue(
            "Expected contentBottomPx (${lastPage.contentBottomPx}) <= limit (${viewportH - footerReservePx})",
            lastPage.contentBottomPx <= viewportH - footerReservePx,
        )

        // Monotonic non-decreasing page char offsets
        var prevEnd = 0
        for (page in paginated.pages) {
            assertTrue(page.startCharOffset <= page.endCharOffset)
            assertTrue(page.startCharOffset >= prevEnd)
            prevEnd = page.endCharOffset
        }
    }

    @Test
    fun tableLayoutEngine_viewerLayoutAndGridModelSupportColPinningAndTruncation() {
        val measurer = DeterministicTestMeasurer()
        val table = DocBlock.TableBlock(
            caption = RichText.plain("Specs"),
            columnCount = 5,
            columnAlignments = listOf(
                TableColumnAlign.START,
                TableColumnAlign.END,
                TableColumnAlign.END,
                TableColumnAlign.END,
                TableColumnAlign.END,
            ),
            hasExplicitHeader = true,
            truncatedByCap = true,
            rows = listOf(
                TableRow(
                    isHeaderRow = true,
                    cells = listOf("Model", "Width", "Height", "DPI", "Mass").map {
                        TableCell(RichText.plain(it), isHeader = true)
                    },
                ),
                TableRow(
                    cells = listOf("Kompakt", "480", "800", "240", "156g").map { TableCell(RichText.plain(it)) },
                ),
                TableRow(
                    cells = listOf("Palma 2", "824", "1648", "300", "170g").map { TableCell(RichText.plain(it)) },
                ),
            ),
        )

        val pinnedLayout = TableLayoutEngine.buildViewerLayout(
            table = table,
            measurer = measurer,
            formatting = ReaderFormatting(),
            bodyAreaWidthPx = 280,
            density = 1.5f,
            scaledDensity = 1.5f,
            pinFirstColumn = true,
        )
        assertTrue(pinnedLayout.canPinFirstColumn)
        assertTrue(pinnedLayout.colPages.size >= 2)
        assertEquals(0, pinnedLayout.colPages[1].first())

        val unpinnedLayout = TableLayoutEngine.buildViewerLayout(
            table = table,
            measurer = measurer,
            formatting = ReaderFormatting(),
            bodyAreaWidthPx = 280,
            density = 1.5f,
            scaledDensity = 1.5f,
            pinFirstColumn = false,
        )
        assertFalse(unpinnedLayout.effectivePinFirstColumn)
        assertFalse(unpinnedLayout.colPages[1].contains(0))

        val rowPages = TableLayoutEngine.buildViewerRowPagesForColPage(
            table = table,
            layout = pinnedLayout,
            colPageIndex = 1,
            measurer = measurer,
            formatting = ReaderFormatting(),
            bodyAreaWidthPx = 280,
            bodyAreaHeightPx = 300,
            density = 1.5f,
            scaledDensity = 1.5f,
        )
        assertTrue(rowPages.isNotEmpty())
        assertTrue(rowPages.first().rows.any { it.isHeaderRow })

        val gridModel = TableLayoutEngine.buildViewerGrid(
            table = table,
            measurer = measurer,
            formatting = ReaderFormatting(),
            viewportWidthPx = 300,
            density = 1.5f,
            scaledDensity = 1.5f,
        )
        assertEquals(1, gridModel.headerRows.size)
        assertEquals(2, gridModel.bodyRows.size)
        assertTrue(gridModel.truncationNoticeText?.contains("Table truncated") == true)
    }
}
