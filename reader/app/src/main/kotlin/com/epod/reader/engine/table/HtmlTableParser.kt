package com.epod.reader.engine

import java.util.Locale

internal const val MAX_TABLE_NESTING_DEPTH = 3
internal const val MAX_TABLE_ROWS = 200
internal const val MAX_TABLE_COLS = 24
internal const val MAX_TABLE_CELLS = 2_400
internal const val MAX_TABLE_CHARS = 80_000
internal const val MAX_COLSPAN = 24
internal const val MAX_ROWSPAN = 50
internal const val MAX_BLOCKS_PER_CELL = 64

internal enum class TableSectionKind {
    THEAD,
    TBODY,
    TFOOT,
}

internal class CellParseSnapshot(
    val activeText: String,
    val openInlineStack: List<OpenInlineSpan>,
    val closedSpans: List<OrderedInlineSpan>,
    val openLinkStack: List<HtmlBlockParser.OpenLinkSpan>,
    val closedLinks: List<InlineLinkSpan>,
    val openInternalLinkStack: List<HtmlBlockParser.OpenInternalLinkSpan>,
    val closedInternalLinks: List<HtmlBlockParser.PendingInternalLink>,
    val openInlineAnchorStack: List<Pair<String, String>>,
    val activeBlockKind: HtmlBlockParser.ActiveBlockKind,
    val activeHeadingLevel: Int,
    val listStack: List<HtmlBlockParser.ListContext>,
    val blockquoteDepth: Int,
    val currentQuoteGroupId: Int,
    val preDepth: Int,
    val preBuffer: String,
    val figureDepth: Int,
    val figcaptionDepth: Int,
    val pictureDepth: Int = 0,
    val pendingPictureSrc: String? = null,
    val captionTagStack: List<Pair<String, Boolean>>,
    val captionTagCounts: Map<String, Int>,
    val footnoteContainerStack: List<Pair<String, Boolean>>,
    val cssSnapshot: CssCascadeSnapshot,
)

internal class HtmlTableParser {

    private class BufferedTableCell(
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

    private class BufferedTableRow(
        val section: TableSectionKind,
        val cells: ArrayList<BufferedTableCell> = ArrayList(),
        val pendingRowAnchors: ArrayList<String> = ArrayList(),
    )

    private class TableAccumulator(
        val role: String?,
        val hasExplicitCaptionId: Boolean = false,
    ) {
        var currentSection: TableSectionKind = TableSectionKind.TBODY
        var hasThead: Boolean = false
        var hasAnyTh: Boolean = false
        val colDefaultAligns: ArrayList<TableColumnAlign?> = ArrayList()
        val rows: ArrayList<BufferedTableRow> = ArrayList()
        var currentRow: BufferedTableRow? = null
        var activeCell: BufferedTableCell? = null
        var inCaption: Boolean = false
        var activeCaptionCell: BufferedTableCell? = null
        var finalizedCaptionCell: BufferedTableCell? = null
        var totalCellsCount: Int = 0
        var totalCharsCount: Int = 0
        var truncatedByCap: Boolean = false
        var isDroppingRow: Boolean = false
        var isDiscardingCell: Boolean = false
        var discardedNestedTableDepth: Int = 0
        val pendingTableAnchors: ArrayList<String> = ArrayList()
    }

    private data class PendingSpanSlot(
        var remainingRows: Int,
        val isHeader: Boolean,
        val align: TableColumnAlign?,
    )

    private data class FlattenedCellResult(
        val cell: TableCell,
        val links: List<RawInternalLink>,
        val anchors: Map<String, Int>,
        val blockAnchoredIds: List<String>,
        val rawAlign: TableColumnAlign?,
        val hasRichWrapperStructure: Boolean,
    )

    private data class NormalizedRowRecord(
        val row: TableRow,
        val cellsWithMeta: List<FlattenedCellResult>,
    )

    private val tableStack = ArrayList<TableAccumulator>()
    var ignoredNestedTableDepth: Int = 0
        private set

    val isInsideTable: Boolean
        get() = tableStack.isNotEmpty()

    val isInsideAcceptedTableStructure: Boolean
        get() = tableStack.isNotEmpty() &&
            ignoredNestedTableDepth == 0 &&
            tableStack.last().discardedNestedTableDepth == 0

    val hasActiveCell: Boolean
        get() {
            val top = tableStack.lastOrNull() ?: return false
            return !top.isDiscardingCell && (top.activeCell != null || top.inCaption)
        }

    val isInsideNonCellTableGap: Boolean
        get() = isInsideTable && !hasActiveCell

    private fun currentCellBuffer(): BufferedTableCell? {
        val top = tableStack.lastOrNull() ?: return null
        if (top.isDiscardingCell) return null
        return if (top.inCaption) top.activeCaptionCell else top.activeCell
    }

    fun activeCellBlocks(): ArrayList<DocBlock>? = currentCellBuffer()?.blocks

    fun activeCellAnchors(): LinkedHashMap<String, AnchorPosition>? = currentCellBuffer()?.anchors

    fun activeCellOpenAnchorScopes(): ArrayList<HtmlBlockParser.OpenAnchorScope>? =
        currentCellBuffer()?.openAnchorScopes

    fun activeCellAnchorScopes(): LinkedHashMap<String, AnchorBlockScope>? =
        currentCellBuffer()?.anchorScopes

    fun activeCellInternalLinks(): ArrayList<RawInternalLink>? = currentCellBuffer()?.internalLinks

    fun activeCellTocEntries(): ArrayList<TocEntry>? = currentCellBuffer()?.tocEntries

    fun remainingCharBudget(): Int {
        val top = tableStack.lastOrNull() ?: return Int.MAX_VALUE
        return (MAX_TABLE_CHARS - top.totalCharsCount).coerceAtLeast(0)
    }

    fun canAddBlockToActiveCell(): Boolean {
        val cell = currentCellBuffer() ?: return false
        val top = tableStack.lastOrNull() ?: return false
        if (top.totalCharsCount >= MAX_TABLE_CHARS) {
            top.truncatedByCap = true
            return false
        }
        return cell.blocks.size < MAX_BLOCKS_PER_CELL
    }

    fun recordCellBlockChars(addedLen: Int) {
        val top = tableStack.lastOrNull() ?: return
        if (addedLen <= 0) return
        top.totalCharsCount = (top.totalCharsCount + addedLen).coerceAtMost(MAX_TABLE_CHARS + 1)
        if (top.totalCharsCount >= MAX_TABLE_CHARS) {
            top.truncatedByCap = true
        }
    }

    fun recordGapAnchor(id: String?) {
        if (ignoredNestedTableDepth > 0) return
        val clean = id?.trim()?.takeIf { it.isNotEmpty() } ?: return
        val top = tableStack.lastOrNull() ?: return
        if (top.discardedNestedTableDepth > 0) return
        val row = top.currentRow
        if (row != null) {
            row.pendingRowAnchors.add(clean)
        } else {
            top.pendingTableAnchors.add(clean)
        }
    }

    fun openTable(attrs: Map<String, String>): Boolean {
        if (ignoredNestedTableDepth > 0 || tableStack.size >= MAX_TABLE_NESTING_DEPTH) {
            ignoredNestedTableDepth++
            return false
        }
        val top = tableStack.lastOrNull()
        if (top != null && (top.isDiscardingCell || top.isDroppingRow)) {
            top.discardedNestedTableDepth++
            return false
        }
        val role = attrs["role"]?.trim()?.lowercase(Locale.US)?.takeIf { it.isNotEmpty() }
        tableStack.add(TableAccumulator(role = role))
        return true
    }

    fun cancelLastIgnoredOrDiscardedTable() {
        if (ignoredNestedTableDepth > 0) {
            ignoredNestedTableDepth--
            return
        }
        val top = tableStack.lastOrNull() ?: return
        if (top.discardedNestedTableDepth > 0) {
            top.discardedNestedTableDepth--
        }
    }

    fun handleColGroupOpen(attrs: Map<String, String>) {
        if (ignoredNestedTableDepth > 0) return
        // Explicit <col> tags inside <colgroup> declare individual column alignments; keep container CSS clean.
        val align = parseAlignAttr(attrs["align"]) ?: parseInlineCssAlign(attrs["style"], null, null, null)
        if (align != null) {
            val top = tableStack.lastOrNull() ?: return
            if (top.discardedNestedTableDepth > 0) return
            if (top.colDefaultAligns.isEmpty()) {
                top.colDefaultAligns.add(align)
            }
        }
    }

    fun handleColTag(
        attrs: Map<String, String>,
        cssStylesheet: EpubCssStylesheet?,
    ) {
        if (ignoredNestedTableDepth > 0) return
        val top = tableStack.lastOrNull() ?: return
        if (top.discardedNestedTableDepth > 0) return
        val remaining = (MAX_TABLE_COLS - top.colDefaultAligns.size).coerceAtLeast(0)
        if (remaining <= 0) return
        val span = (attrs["span"]?.trim()?.toIntOrNull() ?: 1).coerceIn(1, remaining)
        val align = parseAlignAttr(attrs["align"])
            ?: parseInlineCssAlign(attrs["style"], "col", attrs, cssStylesheet)
        repeat(span) {
            top.colDefaultAligns.add(align)
        }
    }

    fun openSection(
        section: TableSectionKind,
        flushActiveCellContent: () -> Unit,
        restoreSnapshot: (CellParseSnapshot) -> Unit,
    ) {
        if (ignoredNestedTableDepth > 0) return
        val top = tableStack.lastOrNull() ?: return
        if (top.discardedNestedTableDepth > 0) return
        closeRow(flushActiveCellContent, restoreSnapshot)
        top.currentSection = section
        if (section == TableSectionKind.THEAD) {
            top.hasThead = true
        }
    }

    fun closeSection(
        flushActiveCellContent: () -> Unit,
        restoreSnapshot: (CellParseSnapshot) -> Unit,
    ) {
        if (ignoredNestedTableDepth > 0) return
        val top = tableStack.lastOrNull() ?: return
        if (top.discardedNestedTableDepth > 0) return
        closeRow(flushActiveCellContent, restoreSnapshot)
        top.currentSection = TableSectionKind.TBODY
    }

    fun openRow(
        flushActiveCellContent: () -> Unit,
        restoreSnapshot: (CellParseSnapshot) -> Unit,
    ) {
        if (ignoredNestedTableDepth > 0) return
        val top = tableStack.lastOrNull() ?: return
        if (top.discardedNestedTableDepth > 0) return
        closeRow(flushActiveCellContent, restoreSnapshot)
        if (top.rows.size >= MAX_TABLE_ROWS ||
            top.totalCellsCount >= MAX_TABLE_CELLS ||
            top.totalCharsCount >= MAX_TABLE_CHARS
        ) {
            top.truncatedByCap = true
            top.isDroppingRow = true
            return
        }
        val row = BufferedTableRow(section = top.currentSection)
        top.rows.add(row)
        top.currentRow = row
        top.isDroppingRow = false
    }

    fun closeRow(
        flushActiveCellContent: () -> Unit,
        restoreSnapshot: (CellParseSnapshot) -> Unit,
    ) {
        if (ignoredNestedTableDepth > 0) return
        val top = tableStack.lastOrNull() ?: return
        if (top.discardedNestedTableDepth > 0) return
        closeActiveCellOrCaption(flushActiveCellContent, restoreSnapshot)
        top.currentRow = null
        top.isDroppingRow = false
        top.isDiscardingCell = false
    }

    fun openCaption(
        captureSnapshot: () -> CellParseSnapshot,
        flushActiveCellContent: () -> Unit,
        restoreSnapshot: (CellParseSnapshot) -> Unit,
    ): Boolean {
        if (ignoredNestedTableDepth > 0) return false
        val top = tableStack.lastOrNull() ?: return false
        if (top.discardedNestedTableDepth > 0) return false
        closeRow(flushActiveCellContent, restoreSnapshot)
        if (top.finalizedCaptionCell != null || top.totalCharsCount >= MAX_TABLE_CHARS) {
            top.isDiscardingCell = true
            return false
        }
        val snapshot = captureSnapshot()
        val capCell = BufferedTableCell(
            isHeader = false,
            colSpan = 1,
            rowSpan = 1,
            explicitAlign = TableColumnAlign.CENTER,
            snapshot = snapshot,
        )
        top.inCaption = true
        top.activeCaptionCell = capCell
        top.isDiscardingCell = false
        return true
    }

    fun closeCaption(
        flushActiveCellContent: () -> Unit,
        restoreSnapshot: (CellParseSnapshot) -> Unit,
    ) {
        if (ignoredNestedTableDepth > 0) return
        val top = tableStack.lastOrNull() ?: return
        if (top.discardedNestedTableDepth > 0) return
        if (top.isDiscardingCell) {
            top.isDiscardingCell = false
            return
        }
        if (!top.inCaption) return
        closeActiveCellInternal(top, flushActiveCellContent, restoreSnapshot)
    }

    fun openCell(
        isHeader: Boolean,
        attrs: Map<String, String>,
        cssStylesheet: EpubCssStylesheet?,
        captureSnapshot: () -> CellParseSnapshot,
        flushActiveCellContent: () -> Unit,
        restoreSnapshot: (CellParseSnapshot) -> Unit,
    ): Boolean {
        if (ignoredNestedTableDepth > 0) return false
        val top = tableStack.lastOrNull() ?: return false
        if (top.discardedNestedTableDepth > 0) return false
        closeActiveCellOrCaption(flushActiveCellContent, restoreSnapshot)

        if (top.currentRow == null && !top.isDroppingRow) {
            if (top.rows.size >= MAX_TABLE_ROWS ||
                top.totalCellsCount >= MAX_TABLE_CELLS ||
                top.totalCharsCount >= MAX_TABLE_CHARS
            ) {
                top.truncatedByCap = true
                top.isDroppingRow = true
            } else {
                val synthesized = BufferedTableRow(section = top.currentSection)
                top.rows.add(synthesized)
                top.currentRow = synthesized
            }
        }

        if (top.isDroppingRow ||
            top.totalCellsCount >= MAX_TABLE_CELLS ||
            top.totalCharsCount >= MAX_TABLE_CHARS
        ) {
            top.truncatedByCap = true
            top.isDiscardingCell = true
            return false
        }

        val row = top.currentRow ?: return false
        top.totalCellsCount++
        if (isHeader) {
            top.hasAnyTh = true
        }
        val colSpan = (attrs["colspan"]?.trim()?.toIntOrNull() ?: 1).coerceIn(1, MAX_COLSPAN)
        val rowSpan = (attrs["rowspan"]?.trim()?.toIntOrNull() ?: 1).coerceIn(1, MAX_ROWSPAN)
        val tagName = if (isHeader) "th" else "td"
        val explicitAlign = parseAlignAttr(attrs["align"])
            ?: parseInlineCssAlign(attrs["style"], tagName, attrs, cssStylesheet)
        val snapshot = captureSnapshot()
        val cell = BufferedTableCell(
            isHeader = isHeader,
            colSpan = colSpan,
            rowSpan = rowSpan,
            explicitAlign = explicitAlign,
            snapshot = snapshot,
        )
        row.cells.add(cell)
        top.activeCell = cell
        top.isDiscardingCell = false
        return true
    }

    fun closeCell(
        flushActiveCellContent: () -> Unit,
        restoreSnapshot: (CellParseSnapshot) -> Unit,
    ) {
        if (ignoredNestedTableDepth > 0) return
        val top = tableStack.lastOrNull() ?: return
        if (top.discardedNestedTableDepth > 0) return
        if (top.isDiscardingCell) {
            top.isDiscardingCell = false
            return
        }
        if (top.activeCell != null) {
            closeActiveCellInternal(top, flushActiveCellContent, restoreSnapshot)
        }
    }

    fun closeActiveCellOrCaption(
        flushActiveCellContent: () -> Unit,
        restoreSnapshot: (CellParseSnapshot) -> Unit,
    ) {
        if (ignoredNestedTableDepth > 0) return
        val top = tableStack.lastOrNull() ?: return
        if (top.isDiscardingCell) {
            top.isDiscardingCell = false
            return
        }
        if (top.activeCell != null || top.inCaption) {
            closeActiveCellInternal(top, flushActiveCellContent, restoreSnapshot)
        }
    }

    private fun closeActiveCellInternal(
        top: TableAccumulator,
        flushActiveCellContent: () -> Unit,
        restoreSnapshot: (CellParseSnapshot) -> Unit,
    ) {
        val cell = (if (top.inCaption) top.activeCaptionCell else top.activeCell) ?: return
        flushActiveCellContent()
        finalizeOpenCellScopes(cell)
        val snap = cell.snapshot
        if (top.inCaption) {
            top.inCaption = false
            top.activeCaptionCell = null
            if (top.finalizedCaptionCell == null && cell.blocks.isNotEmpty()) {
                top.finalizedCaptionCell = cell
            }
        } else {
            top.activeCell = null
        }
        restoreSnapshot(snap)
    }

    private fun finalizeOpenCellScopes(cell: BufferedTableCell) {
        if (cell.openAnchorScopes.isEmpty()) return
        val endIdx = cell.blocks.size
        while (cell.openAnchorScopes.isNotEmpty()) {
            val popped = cell.openAnchorScopes.removeAt(cell.openAnchorScopes.lastIndex)
            if (!cell.anchorScopes.containsKey(popped.id)) {
                cell.anchorScopes[popped.id] = AnchorBlockScope(
                    startBlockIndex = popped.startBlockIndex,
                    endBlockIndexExclusive = endIdx,
                    tag = popped.tag,
                    isExplicitFootnote = popped.isExplicitFootnote,
                    insideFootnotesContainer = popped.insideFootnotesContainer,
                )
            }
        }
    }

    /**
     * Closes the active table and emits either unwrapped layout blocks or a structured
     * [DocBlock.TableBlock] into [outerBlocks] (or flattens into an outer table cell).
     * Returns `true` if a table frame was popped from [tableStack], `false` if only an
     * ignored/discarded nested table closed.
     */
    fun closeTable(
        flushActiveCellContent: () -> Unit,
        restoreSnapshot: (CellParseSnapshot) -> Unit,
        fallbackOuterBlocks: ArrayList<DocBlock>,
        fallbackOuterAnchors: LinkedHashMap<String, AnchorPosition>,
        fallbackOuterAnchorScopes: LinkedHashMap<String, AnchorBlockScope>,
        fallbackOuterInternalLinks: ArrayList<RawInternalLink>,
        fallbackOuterTocEntries: ArrayList<TocEntry>,
        outerFootnoteContainerBlockIndices: HashSet<Int>,
        isInsideAsideCapture: Boolean,
        isInsideFootnotesContainer: Boolean,
        imageResolver: ((String) -> ResolvedImageAsset?)?,
        forceAtEof: Boolean = false,
    ): Boolean {
        val top = tableStack.lastOrNull() ?: return false
        if (forceAtEof) {
            ignoredNestedTableDepth = 0
            top.discardedNestedTableDepth = 0
        } else {
            if (ignoredNestedTableDepth > 0) {
                ignoredNestedTableDepth--
                return false
            }
            if (top.discardedNestedTableDepth > 0) {
                top.discardedNestedTableDepth--
                return false
            }
        }

        closeRow(flushActiveCellContent, restoreSnapshot)
        tableStack.removeAt(tableStack.lastIndex)

        val outerBlocks = activeCellBlocks() ?: fallbackOuterBlocks
        val outerAnchors = activeCellAnchors() ?: fallbackOuterAnchors
        val outerAnchorScopes = activeCellAnchorScopes() ?: fallbackOuterAnchorScopes
        val outerInternalLinks = activeCellInternalLinks() ?: fallbackOuterInternalLinks
        val outerTocEntries = activeCellTocEntries() ?: fallbackOuterTocEntries
        val nestedInsideOuterTable = tableStack.isNotEmpty()
        val orderedRows = ArrayList<BufferedTableRow>(top.rows.size)
        for (r in top.rows) {
            if (r.section == TableSectionKind.THEAD) orderedRows.add(r)
        }
        for (r in top.rows) {
            if (r.section == TableSectionKind.TBODY) orderedRows.add(r)
        }
        for (r in top.rows) {
            if (r.section == TableSectionKind.TFOOT) orderedRows.add(r)
        }

        val normalized = normalizeRows(orderedRows, top.hasThead)
        val hasAnyRichStructure = orderedRows.any { row ->
            row.cells.any { cell -> isRichWrapperCell(cell) }
        }
        val captionResult = top.finalizedCaptionCell?.let { flattenCell(it, rowIndex = -2, cellIndex = 0) }
        val captionRich = captionResult?.cell?.text?.takeUnless { it.isBlank() }
        val hasCaption = captionRich != null
        val hasHeaderTag = top.hasAnyTh || top.hasThead

        val nonEmptyCellCount = normalized.rows.sumOf { rec ->
            rec.row.cells.count { !it.isRowSpanPlaceholder && it.text.plainText.isNotBlank() }
        }
        val colCount = normalized.columnCount
        val rowCount = normalized.rows.size

        val isLayoutTable = when {
            (top.role == "presentation" || top.role == "none") && !hasHeaderTag && !hasCaption -> true
            rowCount <= 1 && colCount <= 1 && !hasHeaderTag && !hasCaption -> true
            colCount == 1 && !hasHeaderTag && !hasCaption && (rowCount >= 2 || hasAnyRichStructure) -> true
            !hasHeaderTag && !hasCaption && rowCount <= 2 && hasAnyRichStructure -> true
            nonEmptyCellCount == 0 && !hasCaption && !hasAnyRichStructure -> true
            else -> false
        }

        if (isLayoutTable) {
            emitLayoutTableBlocks(
                table = top,
                orderedRows = orderedRows,
                captionCell = top.finalizedCaptionCell,
                outerBlocks = outerBlocks,
                outerAnchors = outerAnchors,
                outerAnchorScopes = outerAnchorScopes,
                outerInternalLinks = outerInternalLinks,
                outerTocEntries = outerTocEntries,
                outerFootnoteContainerBlockIndices = outerFootnoteContainerBlockIndices,
                nestedInsideOuterTable = nestedInsideOuterTable,
                isInsideAsideCapture = isInsideAsideCapture,
                isInsideFootnotesContainer = isInsideFootnotesContainer,
                imageResolver = imageResolver,
            )
            return true
        }

        // Empty-row caption table unwraps to DocBlock.Paragraph(caption, isCaption = true)
        if (normalized.rows.isEmpty()) {
            val finalizedCapCell = top.finalizedCaptionCell
            if (captionRich != null && finalizedCapCell != null) {
                emitCaptionAsParagraph(
                    table = top,
                    captionRich = captionRich,
                    captionResult = captionResult,
                    captionCell = finalizedCapCell,
                    outerBlocks = outerBlocks,
                    outerAnchors = outerAnchors,
                    outerAnchorScopes = outerAnchorScopes,
                    outerInternalLinks = outerInternalLinks,
                    outerFootnoteContainerBlockIndices = outerFootnoteContainerBlockIndices,
                    nestedInsideOuterTable = nestedInsideOuterTable,
                    isInsideAsideCapture = isInsideAsideCapture,
                    isInsideFootnotesContainer = isInsideFootnotesContainer,
                )
            }
            return true
        }

        val columnAlignments = resolveColumnAlignments(
            rows = normalized.rows,
            columnCount = colCount,
            colDefaultAligns = top.colDefaultAligns,
        )

        if (nestedInsideOuterTable) {
            emitNestedDataTableAsParagraphs(
                table = top,
                normalizedRows = normalized.rows,
                captionRich = captionRich,
                captionResult = captionResult,
                outerBlocks = outerBlocks,
                outerAnchors = outerAnchors,
                outerAnchorScopes = outerAnchorScopes,
                outerInternalLinks = outerInternalLinks,
            )
            return true
        }

        val tableBlock = DocBlock.TableBlock(
            caption = captionRich,
            rows = normalized.rows.map { it.row },
            columnCount = colCount,
            columnAlignments = columnAlignments,
            hasExplicitHeader = hasHeaderTag || normalized.rows.firstOrNull()?.row?.isHeaderRow == true,
            truncatedByCap = top.truncatedByCap || normalized.truncatedByCap,
        )

        if (isInsideAsideCapture && outerBlocks.size >= HtmlFootnoteExtractor.MAX_ASIDE_CAPTURE_BLOCKS) {
            return true
        }
        val emitIdx = outerBlocks.size
        outerBlocks.add(tableBlock)
        if (!isInsideAsideCapture && isInsideFootnotesContainer) {
            outerFootnoteContainerBlockIndices.add(emitIdx)
        }

        // Pending table-level anchors map to start of TableBlock
        for (id in top.pendingTableAnchors) {
            outerAnchors.putIfAbsent(id, AnchorPosition(emitIdx, 0))
        }

        // Caption anchors/links/scopes
        if (captionResult != null && captionRich != null) {
            for ((id, localOff) in captionResult.anchors) {
                outerAnchors.putIfAbsent(
                    id,
                    AnchorPosition(emitIdx, tableBlock.charOffsetForCell(-2, 0, localOff)),
                )
            }
            for (lk in captionResult.links) {
                outerInternalLinks.add(lk.copy(blockIndex = emitIdx, tableRowIndex = -2, tableCellIndex = 0))
            }
            for (scopeId in captionResult.blockAnchoredIds) {
                outerAnchorScopes.putIfAbsent(
                    scopeId,
                    AnchorBlockScope(
                        startBlockIndex = emitIdx,
                        endBlockIndexExclusive = emitIdx + 1,
                        tag = "caption",
                    ),
                )
            }
        }

        // Cell anchors/links/scopes
        for ((rIdx, rec) in normalized.rows.withIndex()) {
            for ((cIdx, meta) in rec.cellsWithMeta.withIndex()) {
                for ((id, localOff) in meta.anchors) {
                    outerAnchors.putIfAbsent(
                        id,
                        AnchorPosition(emitIdx, tableBlock.charOffsetForCell(rIdx, cIdx, localOff)),
                    )
                }
                for (lk in meta.links) {
                    outerInternalLinks.add(
                        lk.copy(blockIndex = emitIdx, tableRowIndex = rIdx, tableCellIndex = cIdx),
                    )
                }
                for (scopeId in meta.blockAnchoredIds) {
                    outerAnchorScopes.putIfAbsent(
                        scopeId,
                        AnchorBlockScope(
                            startBlockIndex = emitIdx,
                            endBlockIndexExclusive = emitIdx + 1,
                            tag = "td",
                        ),
                    )
                }
            }
        }
        return true
    }

    private fun isRichWrapperCell(cell: BufferedTableCell): Boolean {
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

    private data class NormalizationOutput(
        val rows: List<NormalizedRowRecord>,
        val columnCount: Int,
        val truncatedByCap: Boolean,
    )

    private fun normalizeRows(
        orderedRows: List<BufferedTableRow>,
        hasThead: Boolean,
    ): NormalizationOutput {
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
            return NormalizationOutput(emptyList(), 1, truncatedByCap)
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
        return NormalizationOutput(padded, finalCols, truncatedByCap)
    }

    private fun flattenCell(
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
                        inferredBlockAlign = blockTextAlignToColumnAlign(blk.publisherStyle?.textAlign)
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
                        inferredBlockAlign = blockTextAlignToColumnAlign(blk.publisherStyle?.textAlign)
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
                        inferredBlockAlign = blockTextAlignToColumnAlign(blk.publisherStyle?.textAlign)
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

    private fun resolveColumnAlignments(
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

    private fun emitLayoutTableBlocks(
        table: TableAccumulator,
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
        for (id in table.pendingTableAnchors) {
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

    private fun emitCaptionAsParagraph(
        table: TableAccumulator,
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
        for (id in table.pendingTableAnchors) {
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

    private fun emitNestedDataTableAsParagraphs(
        table: TableAccumulator,
        normalizedRows: List<NormalizedRowRecord>,
        captionRich: RichText?,
        captionResult: FlattenedCellResult?,
        outerBlocks: ArrayList<DocBlock>,
        outerAnchors: LinkedHashMap<String, AnchorPosition>,
        outerAnchorScopes: LinkedHashMap<String, AnchorBlockScope>,
        outerInternalLinks: ArrayList<RawInternalLink>,
    ) {
        val startIdx = outerBlocks.size
        for (id in table.pendingTableAnchors) {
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

    companion object {
        private val NUMERIC_CELL_REGEX = Regex(
            """^(?:[+\-−~≈<>≤≥]?\s*(?:[$€£¥₹]|CHF|USD)?\s*\d[\d,]*(?:\.\d+)?\s*(?:%|B|M|K|T|ms|s|m|h|dp|px|pt|KB|MB|GB|TB|Hz|kHz|×|x)?|N/?A|—|-)$""",
        )

        private fun parseAlignAttr(rawAlign: String?): TableColumnAlign? =
            when (rawAlign?.trim()?.lowercase(Locale.US)) {
                "left", "start" -> TableColumnAlign.START
                "center", "middle" -> TableColumnAlign.CENTER
                "right", "end" -> TableColumnAlign.END
                else -> null
            }

        private fun parseInlineCssAlign(
            inlineStyle: String?,
            tagName: String?,
            attrs: Map<String, String>?,
            cssStylesheet: EpubCssStylesheet?,
        ): TableColumnAlign? {
            if (cssStylesheet != null && tagName != null && attrs != null) {
                val classes = HtmlSocialAndMediaEmbedParser.splitClassTokens(attrs["class"])
                val computed = cssStylesheet.resolve(
                    tag = tagName,
                    classes = classes,
                    id = attrs["id"],
                    inlineStyle = inlineStyle,
                    prevSiblingTag = null,
                )
                return blockTextAlignToColumnAlign(computed.textAlign)
            }
            if (inlineStyle.isNullOrBlank()) return null
            val decls = EpubCssParser.parseDeclarations(inlineStyle)
            return blockTextAlignToColumnAlign(decls.textAlign)
        }

        internal fun blockTextAlignToColumnAlign(align: BlockTextAlign?): TableColumnAlign? = when (align) {
            BlockTextAlign.LEFT -> TableColumnAlign.START
            BlockTextAlign.CENTER -> TableColumnAlign.CENTER
            BlockTextAlign.RIGHT -> TableColumnAlign.END
            BlockTextAlign.JUSTIFY, null -> null
        }
    }
}
