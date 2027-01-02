package com.epod.reader.engine.table

import java.util.Locale
import com.epod.reader.engine.epub.EpubCssParser
import com.epod.reader.engine.epub.EpubCssStylesheet
import com.epod.reader.engine.html.AnchorBlockScope
import com.epod.reader.engine.html.CssCascadeSnapshot
import com.epod.reader.engine.html.HtmlBlockParser
import com.epod.reader.engine.html.HtmlFootnoteExtractor
import com.epod.reader.engine.html.HtmlSocialAndMediaEmbedParser
import com.epod.reader.engine.html.OpenInlineSpan
import com.epod.reader.engine.html.OrderedInlineSpan
import com.epod.reader.engine.html.RawInternalLink
import com.epod.reader.engine.html.ResolvedImageAsset
import com.epod.reader.engine.model.AnchorPosition
import com.epod.reader.engine.model.BlockTextAlign
import com.epod.reader.engine.model.DocBlock
import com.epod.reader.engine.model.InlineLinkSpan
import com.epod.reader.engine.model.TableColumnAlign
import com.epod.reader.engine.model.TocEntry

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

        val normalized = HtmlTableCellAndMatrixHelper.normalizeRows(orderedRows, top.hasThead)
        val hasAnyRichStructure = orderedRows.any { row ->
            row.cells.any { cell -> HtmlTableCellAndMatrixHelper.isRichWrapperCell(cell) }
        }
        val captionResult = top.finalizedCaptionCell?.let {
            HtmlTableCellAndMatrixHelper.flattenCell(it, rowIndex = -2, cellIndex = 0)
        }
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
            HtmlTableCellAndMatrixHelper.emitLayoutTableBlocks(
                pendingTableAnchors = top.pendingTableAnchors,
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
                HtmlTableCellAndMatrixHelper.emitCaptionAsParagraph(
                    pendingTableAnchors = top.pendingTableAnchors,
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

        val columnAlignments = HtmlTableCellAndMatrixHelper.resolveColumnAlignments(
            rows = normalized.rows,
            columnCount = colCount,
            colDefaultAligns = top.colDefaultAligns,
        )

        if (nestedInsideOuterTable) {
            HtmlTableCellAndMatrixHelper.emitNestedDataTableAsParagraphs(
                pendingTableAnchors = top.pendingTableAnchors,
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

    companion object {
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
