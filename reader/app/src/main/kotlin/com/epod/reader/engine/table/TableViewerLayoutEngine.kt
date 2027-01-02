package com.epod.reader.engine.table

import com.epod.reader.engine.table.TableSizingHelpers.toBlockAlignment
import kotlin.math.roundToInt
import com.epod.reader.engine.model.BlockAlignment
import com.epod.reader.engine.model.DocBlock
import com.epod.reader.engine.model.MeasureRequest
import com.epod.reader.engine.model.MeasuredParagraph
import com.epod.reader.engine.model.ParagraphMeasurer
import com.epod.reader.engine.model.ReaderFormatting
import com.epod.reader.engine.model.RenderedTableCell
import com.epod.reader.engine.model.RenderedTableRow
import com.epod.reader.engine.model.RichText
import com.epod.reader.engine.model.TableCell
import com.epod.reader.engine.model.TableColumnAlign
import com.epod.reader.engine.model.resolveTextBlockStyle

internal object TableViewerLayoutEngine {
    private fun cellScanKey(rowIndex: Int, cellIndex: Int): Long =
        (rowIndex.toLong() shl 32) or (cellIndex.toLong() and 0xFFFFFFFFL)

    fun buildViewerLayout(
        table: DocBlock.TableBlock,
        measurer: ParagraphMeasurer,
        formatting: ReaderFormatting,
        bodyAreaWidthPx: Int,
        density: Float,
        scaledDensity: Float,
        pinFirstColumn: Boolean,
    ): TableViewerPagedLayout {
        val passMeasurer = measurer.forLayoutPass()
        val safeW = bodyAreaWidthPx.coerceAtLeast(96)
        val colCount = table.columnCount.coerceAtLeast(1)
        val tableTextSizePx = maxOf(formatting.fontSizeSp * scaledDensity * 0.85f, 10.5f * scaledDensity)
        val cellPadHPx = (6f * density).roundToInt().coerceAtLeast(3)
        val ruleWidthPx = (1f * density).roundToInt().coerceAtLeast(1)
        val headerDividerHeightPx = 2 * ruleWidthPx
        val minColWidthPx = (48f * density).roundToInt().coerceAtLeast(32)
        val maxColW = (safeW * 0.72f).roundToInt().coerceAtLeast(minColWidthPx)

        val baseCellStyle = resolveTextBlockStyle(
            formatting = formatting,
            textSizePx = tableTextSizePx,
            lineHeightMultiplier = 1.28f,
            tabularFigures = true,
        )
        val baseHeaderStyle = baseCellStyle.copy(bold = true)

        val measureSafetyPx = maxOf(2, (1.5f * density).roundToInt())
        val tokenCache = HashMap<TokenCacheKey, Int>(64)
        val cellScanMetrics = HashMap<Long, TableCellScanMetrics>(table.rows.size * colCount)
        val preferred = IntArray(colCount) { minColWidthPx }
        val minNoBreak = IntArray(colCount) { minColWidthPx }
        for ((rIdx, row) in table.rows.withIndex()) {
            var col = 0
            for ((cIdx, cell) in row.cells.withIndex()) {
                val span = cell.colSpan.coerceIn(1, (colCount - col).coerceAtLeast(1))
                if (!cell.isRowSpanPlaceholder && cell.text.plainText.isNotEmpty()) {
                    val style = if (cell.isHeader) baseHeaderStyle else baseCellStyle
                    val intrinsic = passMeasurer.measureIntrinsicWidthPx(cell.text, style)
                    val maxTok = TableSizingHelpers.measureCellMaxTokenWidthPx(cell.text, style, intrinsic, passMeasurer, tokenCache)
                    cellScanMetrics[cellScanKey(rIdx, cIdx)] = TableCellScanMetrics(
                        intrinsicWidthPx = intrinsic,
                        maxTokenWidthPx = maxTok,
                    )
                    if (span == 1) {
                        val w = (intrinsic + 2 * cellPadHPx + measureSafetyPx).coerceIn(minColWidthPx, maxColW)
                        val minTokW = minOf(w, (maxTok + 2 * cellPadHPx + measureSafetyPx).coerceIn(minColWidthPx, maxColW))
                        if (w > preferred[col]) preferred[col] = w
                        if (minTokW > minNoBreak[col]) minNoBreak[col] = minTokW
                    }
                }
                col += span
            }
        }

        val canPinCol0 = colCount >= 3 && preferred[0] <= (safeW * 0.42f).roundToInt()
        val effectivePin = pinFirstColumn && canPinCol0

        val colPages = ArrayList<List<Int>>()
        if (!effectivePin) {
            var cursor = 0
            while (cursor < colCount) {
                val pageCols = ArrayList<Int>()
                var usedW = ruleWidthPx
                while (cursor < colCount) {
                    val nextW = preferred[cursor] + ruleWidthPx
                    if (pageCols.isNotEmpty() && usedW + nextW > safeW) break
                    pageCols.add(cursor)
                    usedW += nextW
                    cursor++
                }
                colPages.add(pageCols)
            }
        } else {
            val pinnedW = preferred[0] + ruleWidthPx
            var cursor = 1
            while (cursor < colCount) {
                val pageCols = ArrayList<Int>().apply { add(0) }
                var usedW = ruleWidthPx + pinnedW
                while (cursor < colCount) {
                    val nextW = preferred[cursor] + ruleWidthPx
                    if (pageCols.size > 1 && usedW + nextW > safeW) break
                    pageCols.add(cursor)
                    usedW += nextW
                    cursor++
                }
                colPages.add(pageCols)
            }
        }
        if (colPages.isEmpty()) {
            colPages.add((0 until colCount).toList())
        }

        // If single page fits inside safeW with room to spare, expand proportionally to fill safeW cleanly
        if (colPages.size == 1) {
            val borders = (colCount + 1) * ruleWidthPx
            val sum = preferred.sum()
            val innerAvail = (safeW - borders).coerceAtLeast(minColWidthPx)
            if (sum < innerAvail) {
                TableSizingHelpers.distributeProportional(preferred, 0, colCount, innerAvail - sum)
            }
        }

        val leadingHeaders = table.rows.takeWhile { it.isHeaderRow }.size.coerceAtMost(2)
        val repHdrCount = if (leadingHeaders in 1 until table.rows.size) leadingHeaders else 0

        return TableViewerPagedLayout(
            columnWidthsPx = preferred.toList(),
            colPages = colPages,
            canPinFirstColumn = canPinCol0,
            effectivePinFirstColumn = effectivePin,
            headerRowCount = leadingHeaders,
            repeatedHeaderRowCount = repHdrCount,
            ruleWidthPx = ruleWidthPx,
            headerDividerHeightPx = headerDividerHeightPx,
            minNoBreakColumnWidthsPx = minNoBreak.toList(),
            cellScanMetrics = cellScanMetrics,
        )
    }

    fun buildViewerRowPagesForColPage(
        table: DocBlock.TableBlock,
        layout: TableViewerPagedLayout,
        colPageIndex: Int,
        measurer: ParagraphMeasurer,
        formatting: ReaderFormatting,
        bodyAreaWidthPx: Int,
        bodyAreaHeightPx: Int,
        density: Float,
        scaledDensity: Float,
    ): List<TableViewerPageSlice> {
        val passMeasurer = measurer.forLayoutPass()
        val safeW = bodyAreaWidthPx.coerceAtLeast(96)
        val safeH = bodyAreaHeightPx.coerceAtLeast(64)
        val safeColPage = colPageIndex.coerceIn(0, (layout.colPages.size - 1).coerceAtLeast(0))
        val visibleCols = layout.colPages[safeColPage]
        val visibleSet = visibleCols.toSet()

        val tableTextSizePx = maxOf(formatting.fontSizeSp * scaledDensity * 0.85f, 10.5f * scaledDensity)
        val cellPadHPx = (6f * density).roundToInt().coerceAtLeast(3)
        val cellPadVPx = (5f * density).roundToInt().coerceAtLeast(2)
        val ruleWidthPx = layout.ruleWidthPx
        val headerDividerHeightPx = layout.headerDividerHeightPx

        val baseCellStyle = resolveTextBlockStyle(
            formatting = formatting,
            textSizePx = tableTextSizePx,
            lineHeightMultiplier = 1.28f,
            tabularFigures = true,
        )
        val baseHeaderStyle = baseCellStyle.copy(bold = true)
        val probeSingle = passMeasurer.measure(MeasureRequest(RichText.plain("Ag"), baseCellStyle, 256))
        val minSingleLinePx = (probeSingle.getLineBottom(0) - probeSingle.getLineTop(0)).coerceAtLeast(10)

        // Clamp combined visible column widths so virtualW <= safeW even when Col 0 is pinned
        val maxPageInnerW = (safeW - (visibleCols.size + 1) * ruleWidthPx).coerceAtLeast(visibleCols.size)
        val rawPageWidths = IntArray(visibleCols.size) { i ->
            layout.columnWidthsPx[visibleCols[i]].coerceAtMost(maxPageInnerW)
        }
        val pageMinNoBreak = IntArray(visibleCols.size) { i ->
            val colIdx = visibleCols[i]
            val targetFloor = layout.minNoBreakColumnWidthsPx.getOrNull(colIdx) ?: 24
            targetFloor.coerceIn(24, rawPageWidths[i].coerceAtLeast(24))
        }
        var excess = rawPageWidths.sum() - maxPageInnerW
        if (excess > 0) {
            if (layout.effectivePinFirstColumn && visibleCols.size >= 2 && visibleCols[0] == 0) {
                excess = TableSizingHelpers.shrinkViewerWidthsToFloors(rawPageWidths, 1, rawPageWidths.size, excess, pageMinNoBreak)
                if (excess > 0) {
                    val floor24 = IntArray(rawPageWidths.size) { 24 }
                    excess = TableSizingHelpers.shrinkViewerWidthsToFloors(rawPageWidths, 1, rawPageWidths.size, excess, floor24)
                }
            } else {
                excess = TableSizingHelpers.shrinkViewerWidthsToFloors(rawPageWidths, 0, rawPageWidths.size, excess, pageMinNoBreak)
            }
            if (excess > 0) {
                val floor = minOf(24, (maxPageInnerW / visibleCols.size).coerceAtLeast(1))
                TableSizingHelpers.shrinkViewerWidths(rawPageWidths, 0, rawPageWidths.size, excess, floorPx = floor)
            }
        }
        val pageColWidths = rawPageWidths.toList()
        val pageColOffsets = IntArray(visibleCols.size)
        val colToLocalIdx = HashMap<Int, Int>(visibleCols.size * 2)
        var xCursor = ruleWidthPx
        for (i in visibleCols.indices) {
            colToLocalIdx[visibleCols[i]] = i
            pageColOffsets[i] = xCursor
            xCursor += pageColWidths[i] + ruleWidthPx
        }
        val virtualW = xCursor

        val lastHeaderRowIdx = if (layout.headerRowCount > 0) layout.headerRowCount - 1 else -1

        data class ViewerRowEntry(
            val sourceRowIndex: Int,
            val isHeaderRow: Boolean,
            val isFooterRow: Boolean,
            val cellMeta: List<Pair<Int, TableCell>>, // (localColStart, cell) paired with boxWidthPx
            val cellBoxWidths: List<Int>,
            val cellMeasured: List<MeasuredParagraph?>,
            val cellAligns: List<BlockAlignment>,
            val boxHeightPx: Int,
            val bottomBorderPx: Int,
            val rowHeightPx: Int,
        )

        val tokenCache = HashMap<TokenCacheKey, Int>(64)
        val measuredEntries = ArrayList<ViewerRowEntry>(table.rows.size)
        for ((rIdx, row) in table.rows.withIndex()) {
            val visibleCells = ArrayList<Pair<Int, TableCell>>()
            val boxWidths = ArrayList<Int>()
            val measuredList = ArrayList<MeasuredParagraph?>()
            val aligns = ArrayList<BlockAlignment>()
            var maxContentH = minSingleLinePx

            var col = 0
            for ((cIdx, cell) in row.cells.withIndex()) {
                val span = cell.colSpan.coerceIn(1, (table.columnCount - col).coerceAtLeast(1))
                val matchingCols = (col until (col + span)).filter { it in visibleSet }
                if (matchingCols.isNotEmpty()) {
                    val firstLocal = colToLocalIdx[matchingCols.first()]!!
                    val lastLocal = colToLocalIdx[matchingCols.last()]!!
                    val boxW = ((firstLocal..lastLocal).sumOf { pageColWidths[it] } +
                        (lastLocal - firstLocal) * ruleWidthPx).coerceAtLeast(24)
                    val align = (cell.align ?: if (span == 1) {
                        table.columnAlignments.getOrElse(col) { TableColumnAlign.START }
                    } else {
                        TableColumnAlign.START
                    }).toBlockAlignment()
                    val style = (if (cell.isHeader) baseHeaderStyle else baseCellStyle).copy(alignment = align)
                    val mp = if (cell.isRowSpanPlaceholder || cell.text.plainText.isEmpty()) {
                        null
                    } else {
                        val textW = (boxW - 2 * cellPadHPx).coerceAtLeast(16)
                        val cachedMetrics = layout.cellScanMetrics[cellScanKey(rIdx, cIdx)]
                        val maxTok = cachedMetrics?.maxTokenWidthPx ?: run {
                            val intrinsic = passMeasurer.measureIntrinsicWidthPx(cell.text, style)
                            TableSizingHelpers.measureCellMaxTokenWidthPx(cell.text, style, intrinsic, passMeasurer, tokenCache)
                        }
                        val effectiveStyle = if (maxTok > textW) style.copy(enableHyphenation = true) else style
                        val m = passMeasurer.measure(MeasureRequest(cell.text, effectiveStyle, textW))
                        val h = (m.getLineBottom(m.lineCount - 1) - m.getLineTop(0) + m.lastLineTrailingExtraPx)
                            .coerceAtLeast(minSingleLinePx)
                        if (h > maxContentH) maxContentH = h
                        m
                    }
                    visibleCells.add(cIdx to cell)
                    boxWidths.add(boxW)
                    measuredList.add(mp)
                    aligns.add(align)
                }
                col += span
            }

            val boxH = maxContentH + 2 * cellPadVPx
            val bottomB = if (rIdx == lastHeaderRowIdx) headerDividerHeightPx else ruleWidthPx
            measuredEntries.add(
                ViewerRowEntry(
                    sourceRowIndex = rIdx,
                    isHeaderRow = row.isHeaderRow,
                    isFooterRow = row.isFooterRow,
                    cellMeta = visibleCells,
                    cellBoxWidths = boxWidths,
                    cellMeasured = measuredList,
                    cellAligns = aligns,
                    boxHeightPx = boxH,
                    bottomBorderPx = bottomB,
                    rowHeightPx = boxH + bottomB,
                ),
            )
        }

        var repHdrCount = layout.repeatedHeaderRowCount
        while (repHdrCount > 0) {
            val hdrH = ruleWidthPx + (0 until repHdrCount).sumOf { measuredEntries[it].rowHeightPx }
            if (hdrH <= (safeH * 0.40f).roundToInt()) break
            repHdrCount--
        }

        fun buildViewerRow(
            entry: ViewerRowEntry,
            yOffsetPx: Int,
            isRepeatedHeader: Boolean,
            isSplitCont: Boolean,
            lineStarts: IntArray? = null,
            lineEnds: IntArray? = null,
            customBoxHeight: Int? = null,
            customBottomBorder: Int? = null,
        ): RenderedTableRow {
            val boxH = customBoxHeight ?: entry.boxHeightPx
            val rowH = boxH + (customBottomBorder ?: entry.bottomBorderPx)
            val row = table.rows[entry.sourceRowIndex]
            // Recompute local col positions for visible cells
            val cells = ArrayList<RenderedTableCell>(entry.cellMeta.size)
            var localCursor = 0
            for (i in entry.cellMeta.indices) {
                val (cIdx, cell) = entry.cellMeta[i]
                val mp = entry.cellMeasured[i]
                val boxW = entry.cellBoxWidths[i]
                val xOff = pageColOffsets.getOrElse(localCursor) { ruleWidthPx }
                // Advance localCursor by number of visible cols covered by this cell
                var rawCol = 0
                for (prevIdx in 0 until cIdx) {
                    rawCol += row.cells[prevIdx].colSpan
                }
                val visibleCovered = (rawCol until (rawCol + cell.colSpan)).count { it in visibleSet }.coerceAtLeast(1)
                val firstL = lineStarts?.get(i) ?: 0
                val lastL = lineEnds?.get(i) ?: ((mp?.lineCount ?: 0) - 1)
                cells.add(
                    RenderedTableCell(
                        rowIndex = entry.sourceRowIndex,
                        cellIndex = cIdx,
                        colStart = visibleCols.getOrElse(localCursor) { 0 },
                        colSpan = visibleCovered,
                        isHeader = cell.isHeader,
                        isRowSpanPlaceholder = cell.isRowSpanPlaceholder,
                        align = entry.cellAligns[i],
                        xOffsetPx = xOff,
                        yOffsetPx = 0,
                        boxWidthPx = boxW,
                        boxHeightPx = boxH,
                        textPadLeftPx = cellPadHPx,
                        textPadTopPx = cellPadVPx,
                        textWidthPx = (boxW - 2 * cellPadHPx).coerceAtLeast(16),
                        text = cell.text,
                        measured = mp,
                        firstLine = firstL,
                        lastLine = if (mp == null || lastL < firstL) -1 else lastL,
                        hasTopRule = !cell.isRowSpanPlaceholder,
                    ),
                )
                localCursor += visibleCovered
            }
            return RenderedTableRow(
                sourceRowIndex = entry.sourceRowIndex,
                isHeaderRow = entry.isHeaderRow,
                isFooterRow = entry.isFooterRow,
                isRepeatedHeader = isRepeatedHeader,
                isRowSplitContinuation = isSplitCont,
                yOffsetPx = yOffsetPx,
                heightPx = rowH,
                cells = cells,
            )
        }

        val pages = ArrayList<TableViewerPageSlice>()
        var rIdx = 0
        var pageIdx = 0
        while (rIdx < measuredEntries.size) {
            val isPage0 = pageIdx == 0
            val rows = ArrayList<RenderedTableRow>()
            var curY = ruleWidthPx
            val activeRepHdrs = if (!isPage0 && repHdrCount > 0 && rIdx >= layout.headerRowCount) repHdrCount else 0
            for (hIdx in 0 until activeRepHdrs) {
                val hdr = measuredEntries[hIdx]
                rows.add(buildViewerRow(hdr, curY, isRepeatedHeader = true, isSplitCont = false))
                curY += hdr.rowHeightPx
            }
            var firstDataIdx = Int.MAX_VALUE
            var lastDataIdx = -1
            var dataAdded = 0

            while (rIdx < measuredEntries.size) {
                val entry = measuredEntries[rIdx]
                val avail = safeH - curY
                if (entry.rowHeightPx <= avail) {
                    rows.add(buildViewerRow(entry, curY, isRepeatedHeader = false, isSplitCont = false))
                    curY += entry.rowHeightPx
                    firstDataIdx = minOf(firstDataIdx, entry.sourceRowIndex)
                    lastDataIdx = maxOf(lastDataIdx, entry.sourceRowIndex)
                    dataAdded++
                    rIdx++
                } else if (dataAdded > 0) {
                    break
                } else {
                    // Split single oversized viewer row across row pages
                    val cellCount = entry.cellMeta.size
                    val lineStarts = IntArray(cellCount) { 0 }
                    val lineCounts = IntArray(cellCount) { i -> entry.cellMeasured[i]?.lineCount ?: 0 }
                    var partIdx = 0
                    while (true) {
                        val anyRem = (0 until cellCount).any { i -> lineStarts[i] < lineCounts[i] }
                        if (!anyRem && partIdx > 0) break

                        val partRows = ArrayList<RenderedTableRow>()
                        var partY = ruleWidthPx
                        val partRepHdrs = if (!(isPage0 && partIdx == 0) && repHdrCount > 0 && rIdx >= layout.headerRowCount) {
                            repHdrCount
                        } else {
                            0
                        }
                        for (hIdx in 0 until partRepHdrs) {
                            val hdr = measuredEntries[hIdx]
                            partRows.add(buildViewerRow(hdr, partY, isRepeatedHeader = true, isSplitCont = false))
                            partY += hdr.rowHeightPx
                        }
                        val partAvail = (safeH - partY).coerceAtLeast(minSingleLinePx + 2 * cellPadVPx + ruleWidthPx)
                        val cellBudget = (partAvail - 2 * cellPadVPx - ruleWidthPx).coerceAtLeast(1)
                        val lineEnds = IntArray(cellCount) { -1 }
                        var maxPartContentH = minSingleLinePx
                        var anyMoreAfter = false

                        for (i in 0 until cellCount) {
                            val mp = entry.cellMeasured[i]
                            val sL = lineStarts[i]
                            val tL = lineCounts[i]
                            if (mp == null || sL >= tL) {
                                lineEnds[i] = -1
                                continue
                            }
                            val top0 = mp.getLineTop(sL)
                            var eL = sL
                            while (eL + 1 < tL && mp.getLineBottom(eL + 1) - top0 <= cellBudget) {
                                eL++
                            }
                            lineEnds[i] = eL
                            val extra = if (eL == tL - 1) mp.lastLineTrailingExtraPx else 0
                            val h = (mp.getLineBottom(eL) - top0 + extra).coerceAtLeast(minSingleLinePx)
                            if (h > maxPartContentH) maxPartContentH = h
                            if (eL + 1 < tL) anyMoreAfter = true
                        }
                        val partBottomB = if (!anyMoreAfter && entry.sourceRowIndex == lastHeaderRowIdx) {
                            headerDividerHeightPx
                        } else {
                            ruleWidthPx
                        }
                        val partBoxH = maxPartContentH + 2 * cellPadVPx
                        val partRowH = partBoxH + partBottomB
                        partRows.add(
                            buildViewerRow(
                                entry = entry,
                                yOffsetPx = partY,
                                isRepeatedHeader = false,
                                isSplitCont = partIdx > 0,
                                lineStarts = lineStarts,
                                lineEnds = lineEnds,
                                customBoxHeight = partBoxH,
                                customBottomBorder = partBottomB,
                            ),
                        )
                        partY += partRowH
                        pages.add(
                            TableViewerPageSlice(
                                visibleColumns = visibleCols,
                                columnWidthsPx = pageColWidths,
                                columnOffsetsPx = pageColOffsets.toList(),
                                virtualWidthPx = virtualW,
                                ruleWidthPx = ruleWidthPx,
                                headerDividerHeightPx = headerDividerHeightPx,
                                repeatedHeaderRowCount = partRepHdrs,
                                rows = partRows,
                                totalHeightPx = partY,
                                firstDataRowIndex = entry.sourceRowIndex,
                                lastDataRowIndex = entry.sourceRowIndex,
                            ),
                        )
                        pageIdx++
                        for (i in 0 until cellCount) {
                            if (lineEnds[i] >= 0) lineStarts[i] = lineEnds[i] + 1
                        }
                        if (!anyMoreAfter) {
                            rIdx++
                            break
                        }
                        partIdx++
                    }
                    dataAdded = -1
                    break
                }
            }
            if (dataAdded >= 0) {
                pages.add(
                    TableViewerPageSlice(
                        visibleColumns = visibleCols,
                        columnWidthsPx = pageColWidths,
                        columnOffsetsPx = pageColOffsets.toList(),
                        virtualWidthPx = virtualW,
                        ruleWidthPx = ruleWidthPx,
                        headerDividerHeightPx = headerDividerHeightPx,
                        repeatedHeaderRowCount = activeRepHdrs,
                        rows = rows,
                        totalHeightPx = curY,
                        firstDataRowIndex = if (firstDataIdx == Int.MAX_VALUE) 0 else firstDataIdx,
                        lastDataRowIndex = maxOf(0, lastDataIdx),
                    ),
                )
                pageIdx++
            }
        }
        return pages.ifEmpty {
            listOf(
                TableViewerPageSlice(
                    visibleColumns = visibleCols,
                    columnWidthsPx = pageColWidths,
                    columnOffsetsPx = pageColOffsets.toList(),
                    virtualWidthPx = virtualW,
                    ruleWidthPx = ruleWidthPx,
                    headerDividerHeightPx = headerDividerHeightPx,
                    repeatedHeaderRowCount = 0,
                    rows = emptyList(),
                    totalHeightPx = ruleWidthPx,
                    firstDataRowIndex = 0,
                    lastDataRowIndex = 0,
                ),
            )
        }
    }

    fun buildViewerGrid(
        table: DocBlock.TableBlock,
        measurer: ParagraphMeasurer,
        formatting: ReaderFormatting,
        viewportWidthPx: Int,
        density: Float,
        scaledDensity: Float,
    ): TableViewerGridModel {
        val passMeasurer = measurer.forLayoutPass()
        val colCount = table.columnCount.coerceAtLeast(1)
        val tableTextSizePx = maxOf(formatting.fontSizeSp * scaledDensity * 0.85f, 10.5f * scaledDensity)
        val cellPadHPx = (6f * density).roundToInt().coerceAtLeast(3)
        val cellPadVPx = (5f * density).roundToInt().coerceAtLeast(2)
        val ruleWidthPx = (1f * density).roundToInt().coerceAtLeast(1)
        val headerDividerHeightPx = 2 * ruleWidthPx
        val minColWidthPx = (48f * density).roundToInt().coerceAtLeast(32)
        val maxWideColWidthPx = (210f * density).roundToInt().coerceAtLeast(120)

        val baseCellStyle = resolveTextBlockStyle(
            formatting = formatting,
            textSizePx = tableTextSizePx,
            lineHeightMultiplier = 1.28f,
            tabularFigures = true,
        )
        val baseHeaderStyle = baseCellStyle.copy(bold = true)

        val measureSafetyPx = maxOf(2, (1.5f * density).roundToInt())
        val tokenCache = HashMap<TokenCacheKey, Int>(64)
        val cellScanMetrics = HashMap<Long, TableCellScanMetrics>(table.rows.size * colCount)
        val colWidths = IntArray(colCount) { minColWidthPx }
        for ((rIdx, row) in table.rows.withIndex()) {
            var col = 0
            for ((cIdx, cell) in row.cells.withIndex()) {
                val span = cell.colSpan.coerceIn(1, (colCount - col).coerceAtLeast(1))
                if (!cell.isRowSpanPlaceholder && cell.text.plainText.isNotEmpty()) {
                    val style = if (cell.isHeader) baseHeaderStyle else baseCellStyle
                    val intrinsic = passMeasurer.measureIntrinsicWidthPx(cell.text, style)
                    val maxTok = TableSizingHelpers.measureCellMaxTokenWidthPx(cell.text, style, intrinsic, passMeasurer, tokenCache)
                    cellScanMetrics[cellScanKey(rIdx, cIdx)] = TableCellScanMetrics(
                        intrinsicWidthPx = intrinsic,
                        maxTokenWidthPx = maxTok,
                    )
                    if (span == 1) {
                        val w = (intrinsic + 2 * cellPadHPx + measureSafetyPx)
                            .coerceIn(minColWidthPx, maxWideColWidthPx)
                        if (w > colWidths[col]) colWidths[col] = w
                    }
                }
                col += span
            }
        }
        val borders = (colCount + 1) * ruleWidthPx
        val safeW = viewportWidthPx.coerceAtLeast(96)
        val innerAvail = (safeW - borders).coerceAtLeast(minColWidthPx)
        val sumW = colWidths.sum()
        if (sumW < innerAvail) {
            TableSizingHelpers.distributeProportional(colWidths, 0, colCount, innerAvail - sumW)
        }

        val colOffsets = IntArray(colCount)
        var xCur = ruleWidthPx
        for (c in 0 until colCount) {
            colOffsets[c] = xCur
            xCur += colWidths[c] + ruleWidthPx
        }
        val virtualW = xCur

        val probeSingle = passMeasurer.measure(MeasureRequest(RichText.plain("Ag"), baseCellStyle, 256))
        val minSingleLinePx = (probeSingle.getLineBottom(0) - probeSingle.getLineTop(0)).coerceAtLeast(10)

        val leadingHeaders = table.rows.takeWhile { it.isHeaderRow }.size.coerceAtMost(2)
        val lastHeaderRowIdx = if (leadingHeaders in 1 until table.rows.size) leadingHeaders - 1 else -1

        val headerRows = ArrayList<RenderedTableRow>(leadingHeaders)
        val bodyRows = ArrayList<RenderedTableRow>(table.rows.size)
        var hdrY = ruleWidthPx
        var bodyY = if (lastHeaderRowIdx >= 0) 0 else ruleWidthPx

        for ((rIdx, row) in table.rows.withIndex()) {
            val isInStickyHeader = lastHeaderRowIdx >= 0 && rIdx <= lastHeaderRowIdx
            val cells = ArrayList<RenderedTableCell>(row.cells.size)
            var maxH = minSingleLinePx
            var col = 0
            val mps = ArrayList<MeasuredParagraph?>(row.cells.size)
            val aligns = ArrayList<BlockAlignment>(row.cells.size)
            val boxWs = ArrayList<Int>(row.cells.size)
            val starts = ArrayList<Int>(row.cells.size)

            for ((cIdx, cell) in row.cells.withIndex()) {
                val span = cell.colSpan.coerceIn(1, (colCount - col).coerceAtLeast(1))
                val boxW = ((col until (col + span)).sumOf { colWidths[it] } + (span - 1) * ruleWidthPx)
                    .coerceAtLeast(minColWidthPx)
                val align = (cell.align ?: if (span == 1) {
                    table.columnAlignments.getOrElse(col) { TableColumnAlign.START }
                } else {
                    TableColumnAlign.START
                }).toBlockAlignment()
                val style = (if (cell.isHeader) baseHeaderStyle else baseCellStyle).copy(alignment = align)
                val mp = if (cell.isRowSpanPlaceholder || cell.text.plainText.isEmpty()) {
                    null
                } else {
                    val textW = (boxW - 2 * cellPadHPx).coerceAtLeast(16)
                    val cachedMetrics = cellScanMetrics[cellScanKey(rIdx, cIdx)]
                    val maxTok = cachedMetrics?.maxTokenWidthPx ?: run {
                        val intrinsic = passMeasurer.measureIntrinsicWidthPx(cell.text, style)
                        TableSizingHelpers.measureCellMaxTokenWidthPx(cell.text, style, intrinsic, passMeasurer, tokenCache)
                    }
                    val effectiveStyle = if (maxTok > textW) style.copy(enableHyphenation = true) else style
                    val m = passMeasurer.measure(MeasureRequest(cell.text, effectiveStyle, textW))
                    val h = (m.getLineBottom(m.lineCount - 1) - m.getLineTop(0) + m.lastLineTrailingExtraPx)
                        .coerceAtLeast(minSingleLinePx)
                    if (h > maxH) maxH = h
                    m
                }
                starts.add(col)
                boxWs.add(boxW)
                mps.add(mp)
                aligns.add(align)
                col += span
            }

            val boxH = maxH + 2 * cellPadVPx
            val bottomB = if (rIdx == lastHeaderRowIdx) headerDividerHeightPx else ruleWidthPx
            val rowH = boxH + bottomB
            val rowY = if (isInStickyHeader) hdrY else bodyY
            for (i in row.cells.indices) {
                val cell = row.cells[i]
                val colStart = starts[i]
                val mp = mps[i]
                cells.add(
                    RenderedTableCell(
                        rowIndex = rIdx,
                        cellIndex = i,
                        colStart = colStart,
                        colSpan = cell.colSpan,
                        isHeader = cell.isHeader,
                        isRowSpanPlaceholder = cell.isRowSpanPlaceholder,
                        align = aligns[i],
                        xOffsetPx = colOffsets[colStart],
                        yOffsetPx = 0,
                        boxWidthPx = boxWs[i],
                        boxHeightPx = boxH,
                        textPadLeftPx = cellPadHPx,
                        textPadTopPx = cellPadVPx,
                        textWidthPx = (boxWs[i] - 2 * cellPadHPx).coerceAtLeast(16),
                        text = cell.text,
                        measured = mp,
                        firstLine = 0,
                        lastLine = if (mp != null) mp.lineCount - 1 else -1,
                        hasTopRule = !cell.isRowSpanPlaceholder,
                    ),
                )
            }
            val renderedRow = RenderedTableRow(
                sourceRowIndex = rIdx,
                isHeaderRow = row.isHeaderRow,
                isFooterRow = row.isFooterRow,
                isRepeatedHeader = false,
                isRowSplitContinuation = false,
                yOffsetPx = rowY,
                heightPx = rowH,
                cells = cells,
            )
            if (isInStickyHeader) {
                headerRows.add(renderedRow)
                hdrY += rowH
            } else {
                bodyRows.add(renderedRow)
                bodyY += rowH
            }
        }

        val canPinCol0 = colCount >= 2 && colWidths[0] <= (safeW * 0.48f).roundToInt()
        val notice = if (table.truncatedByCap) {
            "Showing first ${table.rows.size} rows · Table truncated"
        } else {
            null
        }
        return TableViewerGridModel(
            columnWidthsPx = colWidths.toList(),
            columnOffsetsPx = colOffsets.toList(),
            virtualWidthPx = virtualW,
            ruleWidthPx = ruleWidthPx,
            headerDividerHeightPx = headerDividerHeightPx,
            headerRows = headerRows,
            headerHeightPx = if (headerRows.isNotEmpty()) hdrY else 0,
            bodyRows = bodyRows,
            bodyHeightPx = bodyY,
            canPinFirstColumn = canPinCol0,
            truncationNoticeText = notice,
        )
    }
}
