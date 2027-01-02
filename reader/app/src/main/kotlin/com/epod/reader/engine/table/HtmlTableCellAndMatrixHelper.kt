package com.epod.reader.engine.table

import com.epod.reader.engine.html.AnchorBlockScope
import com.epod.reader.engine.html.GifFirstFrameExtractor
import com.epod.reader.engine.html.HtmlBlockParser
import com.epod.reader.engine.html.HtmlFootnoteExtractor
import com.epod.reader.engine.html.HtmlSocialAndMediaEmbedParser
import com.epod.reader.engine.html.RawInternalLink
import com.epod.reader.engine.html.ResolvedImageAsset
import com.epod.reader.engine.model.AnchorPosition
import com.epod.reader.engine.model.CssFontStyle
import com.epod.reader.engine.model.CssFontWeight
import com.epod.reader.engine.model.DocBlock
import com.epod.reader.engine.model.InlineLinkSpan
import com.epod.reader.engine.model.InlineStyle
import com.epod.reader.engine.model.InlineStyleSpan
import com.epod.reader.engine.model.PublisherBlockStyle
import com.epod.reader.engine.model.RichText
import com.epod.reader.engine.model.TableCell
import com.epod.reader.engine.model.TableColumnAlign
import com.epod.reader.engine.model.TableRow
import com.epod.reader.engine.model.TocEntry

internal class BufferedTableCell(
    val isHeader: Boolean,
    val colSpan: Int,
    val rowSpan: Int,
    val explicitAlign: TableColumnAlign?,
    val snapshot: CellParseSnapshot,
    val blocks: ArrayList<DocBlock> = ArrayList(),
    val anchors: LinkedHashMap<String, AnchorPosition> = LinkedHashMap(),
    val openAnchorScopes: ArrayList<HtmlBlockParser.OpenAnchorScope> = ArrayList(),
    val anchorScopes: LinkedHashMap<String, AnchorBlockScope> = LinkedHashMap(),
    val internalLinks: ArrayList<RawInternalLink> = ArrayList(),
    val tocEntries: ArrayList<TocEntry> = ArrayList(),
)

internal class BufferedTableRow(
    val section: TableSectionKind,
    val cells: ArrayList<BufferedTableCell> = ArrayList(),
    val pendingRowAnchors: ArrayList<String> = ArrayList(),
)

internal data class FlattenedCellResult(
    val cell: TableCell,
    val links: List<RawInternalLink>,
    val anchors: Map<String, Int>,
    val blockAnchoredIds: List<String>,
    val rawAlign: TableColumnAlign?,
    val hasRichWrapperStructure: Boolean,
)

internal data class NormalizedRowRecord(
    val row: TableRow,
    val cellsWithMeta: List<FlattenedCellResult>,
)

internal data class TableNormalizationOutput(
    val rows: List<NormalizedRowRecord>,
    val columnCount: Int,
    val truncatedByCap: Boolean,
)

internal object HtmlTableCellAndMatrixHelper {
    private data class PendingSpanSlot(
        var remainingRows: Int,
        val isHeader: Boolean,
        val align: TableColumnAlign?,
    )

    private val NUMERIC_CELL_REGEX = Regex(
        """^(?:[+\-−~≈<>≤≥]?\s*(?:[$€£¥₹]|CHF|USD)?\s*\d[\d,]*(?:\.\d+)?\s*(?:%|B|M|K|T|ms|s|m|h|dp|px|pt|KB|MB|GB|TB|Hz|kHz|×|x)?|N/?A|—|-)$""",
    )

    internal fun isRichWrapperCell(cell: BufferedTableCell): Boolean {
        var paraCount = 0
        for (blk in cell.blocks) {
            when (blk) {
                is DocBlock.ImageBlock,
                is DocBlock.Heading,
                is DocBlock.ListItem,
                is DocBlock.Blockquote,
                is DocBlock.CodeBlock,
                is DocBlock.TableBlock,
                is DocBlock.EmbedBlock,
                -> return true
                is DocBlock.Paragraph -> {
                    paraCount++
                    if (paraCount >= 2) return true
                }
                else -> Unit
            }
        }
        return false
    }

    internal fun normalizeRows(
        orderedRows: List<BufferedTableRow>,
        hasThead: Boolean,
    ): TableNormalizationOutput {
        val pendingRowSpans = arrayOfNulls<PendingSpanSlot>(MAX_TABLE_COLS)
        var prevSection: TableSectionKind? = null
        val records = ArrayList<NormalizedRowRecord>(orderedRows.size)
        var maxCols = 0
        var truncatedByCap = false
        var seenTbodyRowIdx = 0

        fun countFreeSpan(startCol: Int): Int {
            var count = 0
            var c = startCol
            while (c < MAX_TABLE_COLS && pendingRowSpans[c] == null) {
                count++
                c++
            }
            return count.coerceAtLeast(1)
        }

        for (rawRow in orderedRows) {
            if (prevSection != null && rawRow.section != prevSection) {
                pendingRowSpans.fill(null)
            }
            prevSection = rawRow.section

            val hasPendingSpan = pendingRowSpans.any { it != null }
            if (rawRow.cells.isEmpty() && !hasPendingSpan && rawRow.pendingRowAnchors.isEmpty()) {
                continue
            }

            val rowIdx = records.size
            val isHeaderRow = when (rawRow.section) {
                TableSectionKind.THEAD -> true
                TableSectionKind.TBODY -> {
                    val tbodyIdx = seenTbodyRowIdx++
                    !hasThead && tbodyIdx == 0 && rawRow.cells.isNotEmpty() && rawRow.cells.all { it.isHeader }
                }
                TableSectionKind.TFOOT -> false
            }
            val isFooterRow = rawRow.section == TableSectionKind.TFOOT

            val rowCells = ArrayList<TableCell>(rawRow.cells.size + 4)
            val rowMetas = ArrayList<FlattenedCellResult>(rawRow.cells.size + 4)
            var col = 0

            fun drainPendingSpans() {
                while (col < MAX_TABLE_COLS) {
                    val slot = pendingRowSpans[col] ?: break
                    val placeholder = TableCell(
                        text = RichText.plain(""),
                        isHeader = slot.isHeader,
                        colSpan = 1,
                        align = slot.align,
                        isRowSpanPlaceholder = true,
                    )
                    rowCells.add(placeholder)
                    rowMetas.add(
                        FlattenedCellResult(
                            cell = placeholder,
                            links = emptyList(),
                            anchors = emptyMap(),
                            blockAnchoredIds = emptyList(),
                            rawAlign = slot.align,
                            hasRichWrapperStructure = false,
                        ),
                    )
                    slot.remainingRows--
                    if (slot.remainingRows <= 0) {
                        pendingRowSpans[col] = null
                    }
                    col++
                }
            }

            for ((rawIdx, rawCell) in rawRow.cells.withIndex()) {
                drainPendingSpans()
                if (col >= MAX_TABLE_COLS) {
                    truncatedByCap = true
                    break
                }
                val freeCols = countFreeSpan(col)
                val effectiveColSpan = rawCell.colSpan.coerceIn(1, freeCols)
                val cellIndexInRow = rowCells.size
                val flattened = flattenCell(
                    raw = rawCell,
                    rowIndex = rowIdx,
                    cellIndex = cellIndexInRow,
                    extraPendingAnchors = if (rawIdx == 0) rawRow.pendingRowAnchors else emptyList(),
                )
                val finalCell = flattened.cell.copy(colSpan = effectiveColSpan)
                val finalMeta = flattened.copy(cell = finalCell)
                rowCells.add(finalCell)
                rowMetas.add(finalMeta)

                if (rawCell.rowSpan > 1) {
                    val spanRows = (rawCell.rowSpan - 1).coerceIn(1, MAX_ROWSPAN - 1)
                    for (c in col until (col + effectiveColSpan)) {
                        pendingRowSpans[c] = PendingSpanSlot(
                            remainingRows = spanRows,
                            isHeader = rawCell.isHeader,
                            align = finalCell.align,
                        )
                    }
                }
                col += effectiveColSpan
            }
            drainPendingSpans()

            if (rowCells.isEmpty() && rawRow.pendingRowAnchors.isNotEmpty()) {
                val emptyAnchored = TableCell(text = RichText.plain(""), colSpan = 1)
                val anchorsMap = rawRow.pendingRowAnchors.associateWith { 0 }
                rowCells.add(emptyAnchored)
                rowMetas.add(
                    FlattenedCellResult(
                        cell = emptyAnchored,
                        links = emptyList(),
                        anchors = anchorsMap,
                        blockAnchoredIds = emptyList(),
                        rawAlign = null,
                        hasRichWrapperStructure = false,
                    ),
                )
                col = 1
            }

            if (rowCells.isNotEmpty()) {
                maxCols = maxOf(maxCols, col)
                records.add(
                    NormalizedRowRecord(
                        row = TableRow(
                            cells = rowCells,
                            isHeaderRow = isHeaderRow,
                            isFooterRow = isFooterRow,
                        ),
                        cellsWithMeta = rowMetas,
                    ),
                )
            }
        }

        // Drop trailing completely empty rows (where every cell has empty plainText and !isRowSpanPlaceholder)
        while (records.isNotEmpty()) {
            val lastRow = records.last().row
            val isTrailingEmpty = lastRow.cells.all {
                it.text.plainText.isEmpty() && !it.isRowSpanPlaceholder
            }
            if (isTrailingEmpty) {
                records.removeAt(records.lastIndex)
            } else {
                break
            }
        }

        if (records.isEmpty()) {
            return TableNormalizationOutput(emptyList(), 1, truncatedByCap)
        }

        val finalCols = maxCols.coerceAtLeast(1)
        val padded = records.map { rec ->
            val currentWidth = rec.row.cells.sumOf { it.colSpan }
            if (currentWidth >= finalCols) {
                rec
            } else {
                val padCount = finalCols - currentWidth
                val newCells = ArrayList(rec.row.cells)
                val newMetas = ArrayList(rec.cellsWithMeta)
                repeat(padCount) {
                    val blank = TableCell(text = RichText.plain(""), colSpan = 1)
                    newCells.add(blank)
                    newMetas.add(
                        FlattenedCellResult(
                            cell = blank,
                            links = emptyList(),
                            anchors = emptyMap(),
                            blockAnchoredIds = emptyList(),
                            rawAlign = null,
                            hasRichWrapperStructure = false,
                        ),
                    )
                }
                NormalizedRowRecord(
                    row = rec.row.copy(cells = newCells),
                    cellsWithMeta = newMetas,
                )
            }
        }
        return TableNormalizationOutput(padded, finalCols, truncatedByCap)
    }

    internal fun flattenCell(
        raw: BufferedTableCell,
        rowIndex: Int,
        cellIndex: Int,
        extraPendingAnchors: List<String> = emptyList(),
    ): FlattenedCellResult {
        val sb = StringBuilder()
        val spans = ArrayList<InlineStyleSpan>()
        val links = ArrayList<InlineLinkSpan>()
        val blockTextStartOffsets = IntArray(raw.blocks.size)
        var inferredBlockAlign: TableColumnAlign? = raw.explicitAlign

        for ((bIdx, blk) in raw.blocks.withIndex()) {
            val blockTextOffsetStart: Int
            when (blk) {
                is DocBlock.Heading -> {
                    if (sb.isNotEmpty()) sb.append('\n')
                    val start = sb.length
                    blockTextOffsetStart = start
                    val t = blk.text
                    sb.append(t.plainText)
                    val end = sb.length
                    if (end > start) {
                        spans.add(InlineStyleSpan(start, end, InlineStyle.BOLD))
                        blk.linkUrl?.let { url -> links.add(InlineLinkSpan(start, end, url)) }
                    }
                    appendShiftedRichSpansAndLinks(t, start, spans, links)
                    applyPublisherStyleToRange(blk.publisherStyle, start, end, spans)
                    if (inferredBlockAlign == null) {
                        inferredBlockAlign = HtmlTableParser.blockTextAlignToColumnAlign(blk.publisherStyle?.textAlign)
                    }
                }
                is DocBlock.Paragraph -> {
                    if (sb.isNotEmpty()) sb.append('\n')
                    val start = sb.length
                    blockTextOffsetStart = start
                    val t = blk.text
                    sb.append(t.plainText)
                    val end = sb.length
                    appendShiftedRichSpansAndLinks(t, start, spans, links)
                    applyPublisherStyleToRange(blk.publisherStyle, start, end, spans)
                    if (inferredBlockAlign == null) {
                        inferredBlockAlign = HtmlTableParser.blockTextAlignToColumnAlign(blk.publisherStyle?.textAlign)
                    }
                }
                is DocBlock.ListItem -> {
                    if (sb.isNotEmpty()) sb.append('\n')
                    if (blk.prefix.isNotEmpty()) {
                        sb.append(blk.prefix).append(' ')
                    }
                    val start = sb.length
                    blockTextOffsetStart = start
                    val t = blk.text
                    sb.append(t.plainText)
                    val end = sb.length
                    if (blk.quoteGroupId > 0 && end > start) {
                        spans.add(InlineStyleSpan(start, end, InlineStyle.ITALIC))
                    }
                    appendShiftedRichSpansAndLinks(t, start, spans, links)
                    if (blk.quoteGroupId > 0) {
                        applyPublisherStyleToRange(blk.publisherStyle, start, end, spans)
                    }
                }
                is DocBlock.Blockquote -> {
                    if (sb.isNotEmpty()) sb.append('\n')
                    val start = sb.length
                    blockTextOffsetStart = start
                    val t = blk.text
                    sb.append(t.plainText)
                    val end = sb.length
                    if (end > start) {
                        spans.add(InlineStyleSpan(start, end, InlineStyle.ITALIC))
                    }
                    appendShiftedRichSpansAndLinks(t, start, spans, links)
                    applyPublisherStyleToRange(blk.publisherStyle, start, end, spans)
                    if (inferredBlockAlign == null) {
                        inferredBlockAlign = HtmlTableParser.blockTextAlignToColumnAlign(blk.publisherStyle?.textAlign)
                    }
                }
                is DocBlock.CodeBlock -> {
                    if (sb.isNotEmpty()) sb.append('\n')
                    val start = sb.length
                    blockTextOffsetStart = start
                    sb.append(blk.code)
                    val end = sb.length
                    if (end > start) {
                        spans.add(InlineStyleSpan(start, end, InlineStyle.CODE))
                    }
                }
                is DocBlock.ImageBlock -> {
                    if (sb.isNotEmpty()) sb.append('\n')
                    val start = sb.length
                    blockTextOffsetStart = start
                    val label = blk.alt?.trim()?.takeIf { it.isNotEmpty() }?.let { "[$it]" } ?: "[Image]"
                    sb.append(label)
                    val end = sb.length
                    blk.linkUrl?.let { url -> links.add(InlineLinkSpan(start, end, url)) }
                }
                is DocBlock.EmbedBlock -> {
                    if (sb.isNotEmpty()) sb.append('\n')
                    val start = sb.length
                    blockTextOffsetStart = start
                    val label = "[${blk.providerLabel}: ${blk.title ?: blk.displayUrl}]"
                    sb.append(label)
                    val end = sb.length
                    links.add(InlineLinkSpan(start, end, blk.url))
                }
                is DocBlock.ArticleMeta -> {
                    if (sb.isNotEmpty()) sb.append('\n')
                    val start = sb.length
                    blockTextOffsetStart = start
                    sb.append(blk.text.plainText)
                    appendShiftedRichSpansAndLinks(blk.text, start, spans, links)
                }
                is DocBlock.TableBlock -> {
                    if (sb.isNotEmpty()) sb.append('\n')
                    val start = sb.length
                    blockTextOffsetStart = start
                    for ((nrIdx, nr) in blk.rows.withIndex()) {
                        if (nrIdx > 0) sb.append('\n')
                        val rowText = nr.cells.filter { !it.isRowSpanPlaceholder }.joinToString(" | ") { it.text.plainText }
                        sb.append(rowText)
                    }
                }
                DocBlock.HorizontalRule,
                DocBlock.ArticleHeaderRule,
                DocBlock.PageBreak,
                -> {
                    blockTextOffsetStart = sb.length
                }
            }
            blockTextStartOffsets[bIdx] = blockTextOffsetStart
        }

        val finalPlain = sb.toString()
        val rich = RichText(
            plainText = finalPlain,
            spans = HtmlSocialAndMediaEmbedParser.mergeAdjacentSpans(spans),
            links = HtmlSocialAndMediaEmbedParser.mergeAdjacentLinks(links),
        )

        val remappedLinks = raw.internalLinks.mapNotNull { lk ->
            val shift = if (lk.blockIndex in raw.blocks.indices) blockTextStartOffsets[lk.blockIndex] else 0
            val s = (shift + lk.start).coerceIn(0, finalPlain.length)
            val e = (shift + lk.end).coerceIn(s, finalPlain.length)
            if (e > s) {
                lk.copy(
                    blockIndex = 0,
                    start = s,
                    end = e,
                    tableRowIndex = rowIndex,
                    tableCellIndex = cellIndex,
                )
            } else {
                null
            }
        }

        val remappedAnchors = LinkedHashMap<String, Int>(raw.anchors.size + extraPendingAnchors.size)
        for (id in extraPendingAnchors) {
            remappedAnchors.putIfAbsent(id, 0)
        }
        for ((id, pos) in raw.anchors) {
            val base = if (pos.blockIndex in raw.blocks.indices) blockTextStartOffsets[pos.blockIndex] else finalPlain.length
            val off = (base + pos.charOffset).coerceIn(0, finalPlain.length)
            remappedAnchors.putIfAbsent(id, off)
        }

        val scopeIds = raw.anchorScopes.keys.toList()
        return FlattenedCellResult(
            cell = TableCell(
                text = rich,
                isHeader = raw.isHeader,
                colSpan = raw.colSpan,
                align = raw.explicitAlign ?: inferredBlockAlign,
                isRowSpanPlaceholder = false,
            ),
            links = remappedLinks,
            anchors = remappedAnchors,
            blockAnchoredIds = scopeIds,
            rawAlign = raw.explicitAlign ?: inferredBlockAlign,
            hasRichWrapperStructure = isRichWrapperCell(raw),
        )
    }

    internal fun resolveColumnAlignments(
        rows: List<NormalizedRowRecord>,
        columnCount: Int,
        colDefaultAligns: List<TableColumnAlign?>,
    ): List<TableColumnAlign> {
        val result = MutableList(columnCount) { c ->
            colDefaultAligns.getOrNull(c) ?: TableColumnAlign.START
        }
        for (c in 0 until columnCount) {
            if (colDefaultAligns.getOrNull(c) != null) continue
            var nonEmptyDataCount = 0
            var numericMatchCount = 0
            var digitNumericCount = 0
            for (rec in rows) {
                if (rec.row.isHeaderRow) continue
                var colCursor = 0
                for (cell in rec.row.cells) {
                    if (colCursor == c) {
                        if (!cell.isRowSpanPlaceholder && cell.colSpan == 1) {
                            val trimmed = cell.text.plainText.trim()
                            if (trimmed.isNotEmpty()) {
                                nonEmptyDataCount++
                                val isCol0Year = c == 0 &&
                                    trimmed.length == 4 &&
                                    trimmed.all { it.isDigit() } &&
                                    (trimmed.toIntOrNull() ?: 0) in 1800..2199
                                if (!isCol0Year && NUMERIC_CELL_REGEX.matches(trimmed)) {
                                    numericMatchCount++
                                    if (trimmed.any { it.isDigit() }) {
                                        digitNumericCount++
                                    }
                                }
                            }
                        }
                        break
                    }
                    colCursor += cell.colSpan
                    if (colCursor > c) break
                }
            }
            if (nonEmptyDataCount >= 2 &&
                digitNumericCount >= 2 &&
                numericMatchCount.toFloat() / nonEmptyDataCount.toFloat() >= 0.85f
            ) {
                result[c] = TableColumnAlign.END
            }
        }
        return result
    }

    internal fun emitLayoutTableBlocks(
        pendingTableAnchors: List<String>,
        orderedRows: List<BufferedTableRow>,
        captionCell: BufferedTableCell?,
        outerBlocks: ArrayList<DocBlock>,
        outerAnchors: LinkedHashMap<String, AnchorPosition>,
        outerAnchorScopes: LinkedHashMap<String, AnchorBlockScope>,
        outerInternalLinks: ArrayList<RawInternalLink>,
        outerTocEntries: ArrayList<TocEntry>,
        outerFootnoteContainerBlockIndices: HashSet<Int>,
        nestedInsideOuterTable: Boolean,
        isInsideAsideCapture: Boolean,
        isInsideFootnotesContainer: Boolean,
        imageResolver: ((String) -> ResolvedImageAsset?)?,
    ) {
        val startOuterIdx = outerBlocks.size
        for (id in pendingTableAnchors) {
            outerAnchors.putIfAbsent(id, AnchorPosition(startOuterIdx, 0))
        }

        fun appendCellBlocks(cell: BufferedTableCell, extraAnchors: List<String> = emptyList()) {
            val baseIdx = outerBlocks.size
            for (id in extraAnchors) {
                outerAnchors.putIfAbsent(id, AnchorPosition(baseIdx, 0))
            }
            val blockCap = when {
                isInsideAsideCapture -> HtmlFootnoteExtractor.MAX_ASIDE_CAPTURE_BLOCKS
                nestedInsideOuterTable -> MAX_BLOCKS_PER_CELL
                else -> Int.MAX_VALUE
            }
            var emittedCount = 0
            for (blk in cell.blocks) {
                if (outerBlocks.size >= blockCap) break
                val resolvedBlk = if (!nestedInsideOuterTable && blk is DocBlock.ImageBlock && blk.localPath == null && imageResolver != null) {
                    val resolved = imageResolver.invoke(blk.src)
                    val hasAnimatedLinkUrl = blk.linkUrl != null && GifFirstFrameExtractor.isLikelyAnimatedUrl(blk.linkUrl)
                    if (resolved != null) {
                        val finalSrc = resolved.resolvedSrc ?: blk.src
                        val isAnimated = hasAnimatedLinkUrl || if (resolved.localPath != null) {
                            resolved.isAnimated
                        } else {
                            resolved.isAnimated ||
                                GifFirstFrameExtractor.isLikelyAnimatedUrl(finalSrc) ||
                                GifFirstFrameExtractor.isLikelyAnimatedUrl(blk.src)
                        }
                        blk.copy(
                            src = finalSrc,
                            localPath = resolved.localPath,
                            intrinsicWidth = if (resolved.intrinsicWidth > 0) resolved.intrinsicWidth else blk.intrinsicWidth,
                            intrinsicHeight = if (resolved.intrinsicHeight > 0) resolved.intrinsicHeight else blk.intrinsicHeight,
                            isAnimated = isAnimated,
                            unavailableReason = resolved.unavailableReason,
                        )
                    } else if (hasAnimatedLinkUrl && !blk.isAnimated) {
                        blk.copy(isAnimated = true)
                    } else {
                        blk
                    }
                } else {
                    blk
                }
                val idx = outerBlocks.size
                outerBlocks.add(resolvedBlk)
                emittedCount++
                if (!nestedInsideOuterTable && !isInsideAsideCapture && isInsideFootnotesContainer) {
                    outerFootnoteContainerBlockIndices.add(idx)
                }
            }
            val maxRelIdx = (emittedCount - 1).coerceAtLeast(0)
            for ((id, pos) in cell.anchors) {
                val rel = pos.blockIndex.coerceIn(0, maxRelIdx)
                outerAnchors.putIfAbsent(id, AnchorPosition(baseIdx + rel, pos.charOffset))
            }
            for ((id, scope) in cell.anchorScopes) {
                val s = baseIdx + scope.startBlockIndex.coerceIn(0, emittedCount)
                val e = baseIdx + scope.endBlockIndexExclusive.coerceIn(0, emittedCount)
                outerAnchorScopes.putIfAbsent(
                    id,
                    scope.copy(startBlockIndex = s, endBlockIndexExclusive = e),
                )
            }
            for (lk in cell.internalLinks) {
                if (lk.blockIndex in 0 until emittedCount) {
                    outerInternalLinks.add(lk.copy(blockIndex = baseIdx + lk.blockIndex))
                }
            }
            if (!nestedInsideOuterTable && !isInsideAsideCapture) {
                for (entry in cell.tocEntries) {
                    if (entry.blockIndex in 0 until emittedCount) {
                        outerTocEntries.add(entry.copy(blockIndex = baseIdx + entry.blockIndex))
                    }
                }
            }
        }

        if (captionCell != null) {
            appendCellBlocks(captionCell)
        }
        for (row in orderedRows) {
            for ((cIdx, cell) in row.cells.withIndex()) {
                appendCellBlocks(
                    cell = cell,
                    extraAnchors = if (cIdx == 0) row.pendingRowAnchors else emptyList(),
                )
            }
        }
    }

    internal fun emitCaptionAsParagraph(
        pendingTableAnchors: List<String>,
        captionRich: RichText,
        captionResult: FlattenedCellResult,
        captionCell: BufferedTableCell,
        outerBlocks: ArrayList<DocBlock>,
        outerAnchors: LinkedHashMap<String, AnchorPosition>,
        outerAnchorScopes: LinkedHashMap<String, AnchorBlockScope>,
        outerInternalLinks: ArrayList<RawInternalLink>,
        outerFootnoteContainerBlockIndices: HashSet<Int>,
        nestedInsideOuterTable: Boolean,
        isInsideAsideCapture: Boolean,
        isInsideFootnotesContainer: Boolean,
    ) {
        val blockCap = when {
            isInsideAsideCapture -> HtmlFootnoteExtractor.MAX_ASIDE_CAPTURE_BLOCKS
            nestedInsideOuterTable -> MAX_BLOCKS_PER_CELL
            else -> Int.MAX_VALUE
        }
        if (outerBlocks.size >= blockCap) return
        val emitIdx = outerBlocks.size
        outerBlocks.add(DocBlock.Paragraph(text = captionRich, isCaption = true))
        if (!nestedInsideOuterTable && !isInsideAsideCapture && isInsideFootnotesContainer) {
            outerFootnoteContainerBlockIndices.add(emitIdx)
        }
        for (id in pendingTableAnchors) {
            outerAnchors.putIfAbsent(id, AnchorPosition(emitIdx, 0))
        }
        for ((id, off) in captionResult.anchors) {
            outerAnchors.putIfAbsent(id, AnchorPosition(emitIdx, off))
        }
        for ((id, scope) in captionCell.anchorScopes) {
            outerAnchorScopes.putIfAbsent(
                id,
                scope.copy(startBlockIndex = emitIdx, endBlockIndexExclusive = emitIdx + 1),
            )
        }
        for (lk in captionResult.links) {
            outerInternalLinks.add(
                lk.copy(
                    blockIndex = emitIdx,
                    tableRowIndex = -1,
                    tableCellIndex = -1,
                ),
            )
        }
    }

    internal fun emitNestedDataTableAsParagraphs(
        pendingTableAnchors: List<String>,
        normalizedRows: List<NormalizedRowRecord>,
        captionRich: RichText?,
        captionResult: FlattenedCellResult?,
        outerBlocks: ArrayList<DocBlock>,
        outerAnchors: LinkedHashMap<String, AnchorPosition>,
        outerAnchorScopes: LinkedHashMap<String, AnchorBlockScope>,
        outerInternalLinks: ArrayList<RawInternalLink>,
    ) {
        val startIdx = outerBlocks.size
        for (id in pendingTableAnchors) {
            outerAnchors.putIfAbsent(id, AnchorPosition(startIdx, 0))
        }
        if (captionRich != null && captionResult != null && outerBlocks.size < MAX_BLOCKS_PER_CELL) {
            val capIdx = outerBlocks.size
            outerBlocks.add(DocBlock.Paragraph(text = captionRich, isCaption = true))
            for ((id, off) in captionResult.anchors) {
                outerAnchors.putIfAbsent(id, AnchorPosition(capIdx, off))
            }
            for (lk in captionResult.links) {
                outerInternalLinks.add(lk.copy(blockIndex = capIdx, tableRowIndex = -1, tableCellIndex = -1))
            }
        }
        for (rec in normalizedRows) {
            if (outerBlocks.size >= MAX_BLOCKS_PER_CELL) break
            val sb = StringBuilder()
            val spans = ArrayList<InlineStyleSpan>()
            val links = ArrayList<InlineLinkSpan>()
            val rowLinks = ArrayList<RawInternalLink>()
            val rowAnchors = LinkedHashMap<String, Int>()
            val rowScopes = ArrayList<String>()
            var appendedAny = false
            for (meta in rec.cellsWithMeta) {
                val cell = meta.cell
                if (cell.isRowSpanPlaceholder) continue
                if (appendedAny) sb.append(" | ")
                appendedAny = true
                val offset = sb.length
                val flatText = cell.text.plainText.replace('\n', ' ')
                sb.append(flatText)
                for (sp in cell.text.spans) {
                    spans.add(sp.copy(start = offset + sp.start, end = offset + sp.end))
                }
                for (lk in cell.text.links) {
                    links.add(InlineLinkSpan(offset + lk.start, offset + lk.end, lk.url))
                }
                for (lk in meta.links) {
                    rowLinks.add(
                        lk.copy(
                            start = offset + lk.start,
                            end = offset + lk.end,
                            tableRowIndex = -1,
                            tableCellIndex = -1,
                        ),
                    )
                }
                for ((id, localOff) in meta.anchors) {
                    rowAnchors.putIfAbsent(id, offset + localOff)
                }
                rowScopes.addAll(meta.blockAnchoredIds)
            }
            if (sb.isNotBlank()) {
                val rowIdx = outerBlocks.size
                outerBlocks.add(
                    DocBlock.Paragraph(
                        RichText(
                            plainText = sb.toString(),
                            spans = HtmlSocialAndMediaEmbedParser.mergeAdjacentSpans(spans),
                            links = HtmlSocialAndMediaEmbedParser.mergeAdjacentLinks(links),
                        ),
                    ),
                )
                for ((id, off) in rowAnchors) {
                    outerAnchors.putIfAbsent(id, AnchorPosition(rowIdx, off))
                }
                for (lk in rowLinks) {
                    outerInternalLinks.add(lk.copy(blockIndex = rowIdx))
                }
                for (id in rowScopes) {
                    outerAnchorScopes.putIfAbsent(
                        id,
                        AnchorBlockScope(rowIdx, rowIdx + 1, "td"),
                    )
                }
            }
        }
    }

    private fun appendShiftedRichSpansAndLinks(
        rich: RichText,
        offset: Int,
        outSpans: MutableList<InlineStyleSpan>,
        outLinks: MutableList<InlineLinkSpan>,
    ) {
        for (sp in rich.spans) {
            if (sp.end > sp.start) {
                outSpans.add(sp.copy(start = offset + sp.start, end = offset + sp.end))
            }
        }
        for (lk in rich.links) {
            if (lk.end > lk.start) {
                outLinks.add(InlineLinkSpan(offset + lk.start, offset + lk.end, lk.url))
            }
        }
    }

    private fun applyPublisherStyleToRange(
        ps: PublisherBlockStyle?,
        start: Int,
        end: Int,
        outSpans: MutableList<InlineStyleSpan>,
    ) {
        if (ps == null || end <= start) return
        if (ps.fontWeight == CssFontWeight.BOLD) {
            outSpans.add(InlineStyleSpan(start, end, InlineStyle.BOLD, fromCss = true))
        }
        if (ps.fontStyle == CssFontStyle.ITALIC) {
            outSpans.add(InlineStyleSpan(start, end, InlineStyle.ITALIC, fromCss = true))
        }
        val scale = ps.fontSizeScale
        if (scale != null && scale !in 0.97f..1.03f) {
            outSpans.add(InlineStyleSpan(start, end, InlineStyle.FONT_SIZE, fromCss = true, sizeScale = scale))
        }
    }
}
