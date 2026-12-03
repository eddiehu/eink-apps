package com.epod.reader.engine

import kotlin.math.ceil
import kotlin.math.roundToInt

internal data class TableViewerPageSlice(
    val visibleColumns: List<Int>,
    val columnWidthsPx: List<Int>,
    val columnOffsetsPx: List<Int>,
    val virtualWidthPx: Int,
    val ruleWidthPx: Int,
    val headerDividerHeightPx: Int,
    val repeatedHeaderRowCount: Int,
    val rows: List<RenderedTableRow>,
    val totalHeightPx: Int,
    val firstDataRowIndex: Int,
    val lastDataRowIndex: Int,
)

internal data class TableViewerPagedLayout(
    val columnWidthsPx: List<Int>,
    val colPages: List<List<Int>>,
    val canPinFirstColumn: Boolean,
    val effectivePinFirstColumn: Boolean,
    val headerRowCount: Int,
    val repeatedHeaderRowCount: Int,
    val ruleWidthPx: Int,
    val headerDividerHeightPx: Int,
    val minNoBreakColumnWidthsPx: List<Int> = emptyList(),
)

internal data class TableViewerGridModel(
    val columnWidthsPx: List<Int>,
    val columnOffsetsPx: List<Int>,
    val virtualWidthPx: Int,
    val ruleWidthPx: Int,
    val headerDividerHeightPx: Int,
    val headerRows: List<RenderedTableRow>,
    val headerHeightPx: Int,
    val bodyRows: List<RenderedTableRow>,
    val bodyHeightPx: Int,
    val canPinFirstColumn: Boolean,
    val truncationNoticeText: String?,
)

internal object TableLayoutEngine {

    private data class TokenCacheKey(
        val bold: Boolean,
        val textSizeBits: Int,
        val text: String,
    )

    private data class SpanningCellMetrics(
        val colStart: Int,
        val span: Int,
        val intrinsicPx: Int,
        val maxTokenPx: Int,
    )

    private data class GridCandidate(
        val cellPadHPx: Int,
        val compactFloorPx: Int,
        val preferredColPx: IntArray,
        val minNoBreakColPx: IntArray,
        val preferredSum: Int,
        val minNoBreakSum: Int,
    )

    private data class MeasuredTableRowData(
        val sourceRowIndex: Int,
        val isHeaderRow: Boolean,
        val isFooterRow: Boolean,
        val cellStarts: List<Int>,
        val cellMeasured: List<MeasuredParagraph?>,
        val cellStyles: List<BlockTextStyle>,
        val cellAligns: List<BlockAlignment>,
        val cellBoxWidths: List<Int>,
        val cellBoxHeights: Int,
        val bottomBorderPx: Int,
        val rowHeightPx: Int,
        val minLineHeightPx: Int,
    )

    private data class StackedCardField(
        val rowIndex: Int,
        val cellIndex: Int,
        val colStart: Int,
        val isLead: Boolean,
        val valueText: RichText,
        val valueMeasured: MeasuredParagraph,
        val valueAlign: BlockAlignment,
        val labelText: RichText?,
        val labelMeasured: MeasuredParagraph?,
        val labelWidthPx: Int,
        val valueOffsetX: Int,
        val valueWidthPx: Int,
        val bottomBorderPx: Int,
    )

    private data class StackedCardBlock(
        val sourceRowIndex: Int,
        val fields: List<StackedCardField>,
    )

    private data class ColumnSizingResult(
        val renderMode: TableRenderMode,
        val isWideTable: Boolean,
        val columnWidthsPx: IntArray,
        val preferredColPx: IntArray,
        val effectiveCellPadHPx: Int,
        val cellMaxTokenWidthsPx: Array<IntArray>,
    )

    internal fun TableColumnAlign.toBlockAlignment(): BlockAlignment = when (this) {
        TableColumnAlign.START -> BlockAlignment.NORMAL
        TableColumnAlign.CENTER -> BlockAlignment.CENTER
        TableColumnAlign.END -> BlockAlignment.OPPOSITE
    }

    fun layoutTable(
        blockIndex: Int,
        table: DocBlock.TableBlock,
        blockGlobalStart: Int,
        blockGlobalEnd: Int,
        measurer: ParagraphMeasurer,
        contentLeftPx: Int,
        contentWidthPx: Int,
        contentTopPx: Int,
        contentBottomLimitPx: Int,
        enableWideTableHorizontalScroll: Boolean,
        formatting: ReaderFormatting,
        bodyTextSizePx: Float,
        paragraphGapPx: Int,
        density: Float,
        scaledDensity: Float,
        currentPage: PageBuilder,
        commitCurrentPageAndReset: () -> PageBuilder,
    ): PageBuilder {
        if (table.rows.isEmpty() || table.columnCount <= 0) return currentPage

        var page = currentPage
        val fullPageBudgetPx = (contentBottomLimitPx - contentTopPx).coerceAtLeast(64)
        val tableTextSizePx = maxOf(bodyTextSizePx * 0.85f, 10.5f * scaledDensity)
        val captionTextSizePx = maxOf(bodyTextSizePx * 0.85f, 10.5f * scaledDensity)
        val cellPadHPx = (6f * density).roundToInt().coerceAtLeast(3)
        val cellPadVPx = (5f * density).roundToInt().coerceAtLeast(2)
        val ruleWidthPx = (1f * density).roundToInt().coerceAtLeast(1)
        val headerDividerHeightPx = 2 * ruleWidthPx
        val minColWidthPx = (48f * density).roundToInt().coerceAtLeast(32)
        val maxWideColWidthPx = (210f * density).roundToInt().coerceAtLeast(120)
        val outerTopGapPx = (paragraphGapPx * 0.6f).roundToInt().coerceAtLeast((8f * density).roundToInt())
        val outerBottomGapPx = outerTopGapPx
        val captionGapPx = (6f * density).roundToInt().coerceAtLeast(3)

        val baseCellStyle = resolveTextBlockStyle(
            formatting = formatting,
            textSizePx = tableTextSizePx,
            lineHeightMultiplier = 1.28f,
            bold = false,
            italic = false,
            tabularFigures = true,
        )
        val baseHeaderStyle = baseCellStyle.copy(bold = true)

        val sizing = computeColumnSizing(
            table = table,
            measurer = measurer,
            availableWidthPx = contentWidthPx,
            enableWideTableHorizontalScroll = enableWideTableHorizontalScroll,
            baseCellStyle = baseCellStyle,
            baseHeaderStyle = baseHeaderStyle,
            cellPadHPx = cellPadHPx,
            ruleWidthPx = ruleWidthPx,
            minColWidthPx = minColWidthPx,
            maxWideColWidthPx = maxWideColWidthPx,
            density = density,
        )

        val captionRich = table.caption?.takeUnless { it.isBlank() }
        val captionMeasured = captionRich?.let { cap ->
            val capStyle = resolveTextBlockStyle(
                formatting = formatting,
                textSizePx = captionTextSizePx,
                lineHeightMultiplier = 1.25f,
                italic = true,
                alignment = BlockAlignment.CENTER,
            )
            measurer.measure(MeasureRequest(cap, capStyle, contentWidthPx.coerceAtLeast(32)))
        }
        val captionHeightPx = captionMeasured?.let {
            (it.getLineBottom(it.lineCount - 1) - it.getLineTop(0) + it.lastLineTrailingExtraPx).coerceAtLeast(1)
        } ?: 0

        val truncationText = if (table.truncatedByCap) {
            "Showing first ${table.rows.size} rows · Table truncated"
        } else {
            null
        }
        val truncationMeasured = truncationText?.let { notice ->
            val noticeStyle = resolveTextBlockStyle(
                formatting = formatting,
                textSizePx = maxOf(bodyTextSizePx * 0.78f, 10f * scaledDensity),
                lineHeightMultiplier = 1.25f,
                italic = true,
                tabularFigures = true,
            )
            measurer.measure(MeasureRequest(RichText.plain(notice), noticeStyle, contentWidthPx.coerceAtLeast(32)))
        }
        val truncationNoticeHeightPx = truncationMeasured?.let {
            (it.getLineBottom(it.lineCount - 1) - it.getLineTop(0) + it.lastLineTrailingExtraPx).coerceAtLeast(1)
        } ?: 0
        val truncationNoticeGapPx = if (truncationMeasured != null) (6f * density).roundToInt().coerceAtLeast(3) else 0

        if (sizing.renderMode == TableRenderMode.STACKED_CARDS) {
            return layoutStackedCards(
                blockIndex = blockIndex,
                table = table,
                blockGlobalStart = blockGlobalStart,
                blockGlobalEnd = blockGlobalEnd,
                measurer = measurer,
                contentLeftPx = contentLeftPx,
                contentWidthPx = contentWidthPx,
                contentTopPx = contentTopPx,
                contentBottomLimitPx = contentBottomLimitPx,
                fullPageBudgetPx = fullPageBudgetPx,
                formatting = formatting,
                baseCellStyle = baseCellStyle,
                baseHeaderStyle = baseHeaderStyle,
                cellPadHPx = cellPadHPx,
                cellPadVPx = cellPadVPx,
                ruleWidthPx = ruleWidthPx,
                outerTopGapPx = outerTopGapPx,
                outerBottomGapPx = outerBottomGapPx,
                captionRich = captionRich,
                captionMeasured = captionMeasured,
                captionHeightPx = captionHeightPx,
                captionGapPx = captionGapPx,
                truncationText = truncationText,
                truncationMeasured = truncationMeasured,
                truncationNoticeHeightPx = truncationNoticeHeightPx,
                truncationNoticeGapPx = truncationNoticeGapPx,
                density = density,
                scaledDensity = scaledDensity,
                currentPage = page,
                commitCurrentPageAndReset = commitCurrentPageAndReset,
            )
        }

        // GRID or WIDE_SCROLL_GRID
        val colCount = table.columnCount
        val colWidths = sizing.columnWidthsPx
        val gridCellPadHPx = sizing.effectiveCellPadHPx
        val colOffsets = IntArray(colCount)
        var offsetAcc = ruleWidthPx
        for (c in 0 until colCount) {
            colOffsets[c] = offsetAcc
            offsetAcc += colWidths[c] + ruleWidthPx
        }
        val virtualWidthPx = offsetAcc
        val sliceWidthPx = if (sizing.renderMode == TableRenderMode.WIDE_SCROLL_GRID) {
            contentWidthPx
        } else {
            virtualWidthPx
        }

        val leadingHeaderRows = table.rows.takeWhile { it.isHeaderRow }.size.coerceAtMost(2)
        val headerRowCount = leadingHeaderRows
        val lastHeaderRowIdx = if (headerRowCount > 0) headerRowCount - 1 else -1

        val measuredRows = ArrayList<MeasuredTableRowData>(table.rows.size)
        val probeSingleLine = measurer.measure(MeasureRequest(RichText.plain("Ag"), baseCellStyle, 256))
        val minSingleLinePx = (probeSingleLine.getLineBottom(0) - probeSingleLine.getLineTop(0)).coerceAtLeast(10)

        for ((rIdx, row) in table.rows.withIndex()) {
            val cellStarts = ArrayList<Int>(row.cells.size)
            val cellMeasuredList = ArrayList<MeasuredParagraph?>(row.cells.size)
            val cellStyles = ArrayList<BlockTextStyle>(row.cells.size)
            val cellAligns = ArrayList<BlockAlignment>(row.cells.size)
            val cellBoxWidths = ArrayList<Int>(row.cells.size)
            var maxCellContentH = minSingleLinePx

            var col = 0
            for ((cIdx, cell) in row.cells.withIndex()) {
                cellStarts.add(col)
                val spanCols = cell.colSpan.coerceIn(1, (colCount - col).coerceAtLeast(1))
                val boxW = ((col until (col + spanCols)).sumOf { colWidths[it] } +
                    (spanCols - 1) * ruleWidthPx).coerceAtLeast(1)
                cellBoxWidths.add(boxW)

                val effectiveAlign = cell.align ?: if (spanCols == 1) {
                    table.columnAlignments.getOrElse(col) { TableColumnAlign.START }
                } else {
                    TableColumnAlign.START
                }
                val blockAlign = effectiveAlign.toBlockAlignment()
                cellAligns.add(blockAlign)
                val cellStyle = (if (cell.isHeader) baseHeaderStyle else baseCellStyle).copy(alignment = blockAlign)

                if (cell.isRowSpanPlaceholder || cell.text.plainText.isEmpty()) {
                    cellStyles.add(cellStyle)
                    cellMeasuredList.add(null)
                } else {
                    val textW = (boxW - 2 * gridCellPadHPx).coerceAtLeast(16)
                    val maxTokW = sizing.cellMaxTokenWidthsPx.getOrNull(rIdx)?.getOrNull(cIdx) ?: 0
                    val effectiveCellStyle = if (maxTokW > textW) {
                        cellStyle.copy(enableHyphenation = true)
                    } else {
                        cellStyle
                    }
                    cellStyles.add(effectiveCellStyle)
                    val mp = measurer.measure(MeasureRequest(cell.text, effectiveCellStyle, textW))
                    cellMeasuredList.add(mp)
                    val contentH = (mp.getLineBottom(mp.lineCount - 1) - mp.getLineTop(0) + mp.lastLineTrailingExtraPx)
                        .coerceAtLeast(minSingleLinePx)
                    if (contentH > maxCellContentH) {
                        maxCellContentH = contentH
                    }
                }
                col += spanCols
            }

            val bottomBorderPx = if (rIdx == lastHeaderRowIdx) headerDividerHeightPx else ruleWidthPx
            val boxH = maxCellContentH + 2 * cellPadVPx
            measuredRows.add(
                MeasuredTableRowData(
                    sourceRowIndex = rIdx,
                    isHeaderRow = row.isHeaderRow,
                    isFooterRow = row.isFooterRow,
                    cellStarts = cellStarts,
                    cellMeasured = cellMeasuredList,
                    cellStyles = cellStyles,
                    cellAligns = cellAligns,
                    cellBoxWidths = cellBoxWidths,
                    cellBoxHeights = boxH,
                    bottomBorderPx = bottomBorderPx,
                    rowHeightPx = boxH + bottomBorderPx,
                    minLineHeightPx = minSingleLinePx,
                ),
            )
        }

        // Determine repeatedHeaderRowCount capped at <= 35% of fullPageBudgetPx
        var repeatedHeaderRowCount = if (headerRowCount in 1 until table.rows.size) headerRowCount else 0
        while (repeatedHeaderRowCount > 0) {
            val hdrH = ruleWidthPx + (0 until repeatedHeaderRowCount).sumOf { measuredRows[it].rowHeightPx }
            if (hdrH <= (fullPageBudgetPx * 0.35f).roundToInt()) break
            repeatedHeaderRowCount--
        }
        val repeatedHeaderHeightPx = if (repeatedHeaderRowCount > 0) {
            ruleWidthPx + (0 until repeatedHeaderRowCount).sumOf { measuredRows[it].rowHeightPx }
        } else {
            0
        }

        val expandBarHeightPx = if (sizing.isWideTable && sizing.renderMode == TableRenderMode.WIDE_SCROLL_GRID) {
            (34f * density).roundToInt().coerceAtLeast(24)
        } else {
            0
        }
        val expandHeaderMetaText = if (expandBarHeightPx > 0) "${table.rows.size} rows · ${table.columnCount} cols" else null
        val expandButtonLabel = if (expandBarHeightPx > 0) "View table" else null

        // Caption + Orphan guard before starting table
        val firstRowMinH = minOf(measuredRows[0].rowHeightPx, minSingleLinePx + 2 * cellPadVPx + ruleWidthPx)
        val initialTopGap = if (page.items.isEmpty()) 0 else outerTopGapPx
        val minStartNeed = initialTopGap +
            (if (captionMeasured != null) captionHeightPx + captionGapPx else 0) +
            expandBarHeightPx +
            ruleWidthPx +
            firstRowMinH
        if (page.items.isNotEmpty() && page.cursorY + minStartNeed > contentBottomLimitPx) {
            page = commitCurrentPageAndReset()
        }

        var sliceIndex = 0
        var rIdx = 0
        val totalBlockChars = table.charLength()
        var lastEmittedEndOffset = blockGlobalStart
        var emittedExpandBarOnSlice0 = false

        fun buildRenderedRow(
            data: MeasuredTableRowData,
            yOffsetPx: Int,
            isRepeatedHeader: Boolean,
            isSplitCont: Boolean,
            lineStarts: IntArray? = null,
            lineEnds: IntArray? = null,
            customBoxHeight: Int? = null,
            customBottomBorder: Int? = null,
        ): RenderedTableRow {
            val rowH = (customBoxHeight ?: data.cellBoxHeights) + (customBottomBorder ?: data.bottomBorderPx)
            val boxH = customBoxHeight ?: data.cellBoxHeights
            val sourceRow = table.rows[data.sourceRowIndex]
            val renderedCells = ArrayList<RenderedTableCell>(sourceRow.cells.size)
            for (cIdx in sourceRow.cells.indices) {
                val cell = sourceRow.cells[cIdx]
                val colStart = data.cellStarts[cIdx]
                val boxW = data.cellBoxWidths[cIdx]
                val mp = data.cellMeasured[cIdx]
                val firstL = lineStarts?.get(cIdx) ?: 0
                val lastL = lineEnds?.get(cIdx) ?: ((mp?.lineCount ?: 0) - 1)
                renderedCells.add(
                    RenderedTableCell(
                        rowIndex = data.sourceRowIndex,
                        cellIndex = cIdx,
                        colStart = colStart,
                        colSpan = cell.colSpan,
                        isHeader = cell.isHeader,
                        isRowSpanPlaceholder = cell.isRowSpanPlaceholder,
                        align = data.cellAligns[cIdx],
                        xOffsetPx = colOffsets[colStart],
                        yOffsetPx = 0,
                        boxWidthPx = boxW,
                        boxHeightPx = boxH,
                        textPadLeftPx = gridCellPadHPx,
                        textPadTopPx = cellPadVPx,
                        textWidthPx = (boxW - 2 * gridCellPadHPx).coerceAtLeast(16),
                        text = cell.text,
                        measured = mp,
                        firstLine = firstL,
                        lastLine = if (mp == null || lastL < firstL) -1 else lastL,
                        hasTopRule = !cell.isRowSpanPlaceholder,
                    ),
                )
            }
            return RenderedTableRow(
                sourceRowIndex = data.sourceRowIndex,
                isHeaderRow = data.isHeaderRow,
                isFooterRow = data.isFooterRow,
                isRepeatedHeader = isRepeatedHeader,
                isRowSplitContinuation = isSplitCont,
                yOffsetPx = yOffsetPx,
                heightPx = rowH,
                cells = renderedCells,
            )
        }

        while (rIdx < measuredRows.size) {
            val isSlice0 = sliceIndex == 0
            val topGap = if (page.items.isEmpty()) 0 else outerTopGapPx
            val sliceStartY = page.cursorY + topGap
            val sliceCaptionH = if (isSlice0 && captionMeasured != null) captionHeightPx + captionGapPx else 0
            val sliceExpandBarH = if (isSlice0 && expandBarHeightPx > 0) expandBarHeightPx else 0
            val sliceExpandBarOffsetY = sliceCaptionH
            val sliceGridTopOffsetY = sliceCaptionH + sliceExpandBarH
            val sliceRepeatedHdrCount = if (!isSlice0 && repeatedHeaderRowCount > 0 && rIdx >= headerRowCount) {
                repeatedHeaderRowCount
            } else {
                0
            }

            var relCursorY = sliceGridTopOffsetY + ruleWidthPx
            val sliceRows = ArrayList<RenderedTableRow>()
            var sliceCharStart: Int? = null
            var sliceCharEnd: Int = lastEmittedEndOffset

            if (sliceRepeatedHdrCount > 0) {
                for (hIdx in 0 until sliceRepeatedHdrCount) {
                    val hdrData = measuredRows[hIdx]
                    sliceRows.add(
                        buildRenderedRow(
                            data = hdrData,
                            yOffsetPx = relCursorY,
                            isRepeatedHeader = true,
                            isSplitCont = false,
                        ),
                    )
                    relCursorY += hdrData.rowHeightPx
                }
            }

            val sliceRepeatedHeaderH = if (sliceRepeatedHdrCount > 0) {
                relCursorY - sliceGridTopOffsetY
            } else if (isSlice0) {
                0
            } else {
                0
            }

            var dataRowsOnSlice = 0
            while (rIdx < measuredRows.size) {
                val data = measuredRows[rIdx]
                val remainingBudget = contentBottomLimitPx - (sliceStartY + relCursorY)
                if (data.rowHeightPx <= remainingBudget) {
                    val rendered = buildRenderedRow(
                        data = data,
                        yOffsetPx = relCursorY,
                        isRepeatedHeader = false,
                        isSplitCont = false,
                    )
                    sliceRows.add(rendered)
                    relCursorY += data.rowHeightPx
                    dataRowsOnSlice++

                    val rowStartGlobal = rowStartGlobalOffset(table, blockGlobalStart, data.sourceRowIndex)
                    val rowEndGlobal = rowEndGlobalOffset(table, blockGlobalStart, blockGlobalEnd, data.sourceRowIndex)
                    if (sliceCharStart == null) {
                        sliceCharStart = if (isSlice0) blockGlobalStart else maxOf(lastEmittedEndOffset, rowStartGlobal)
                    }
                    sliceCharEnd = maxOf(sliceCharEnd, rowEndGlobal)
                    rIdx++
                } else if (dataRowsOnSlice > 0) {
                    // Commit current slice and continue on next page
                    break
                } else if (page.items.isNotEmpty()) {
                    // Nothing on this slice yet and page has prior items -> move to next fresh page
                    page = commitCurrentPageAndReset()
                    relCursorY = -1
                    break
                } else {
                    // Single-Tall-Row Guard: split row `rIdx` line-by-line across pages
                    val sourceRow = table.rows[data.sourceRowIndex]
                    val cellCount = sourceRow.cells.size
                    val cellLineStarts = IntArray(cellCount) { 0 }
                    val cellLineCounts = IntArray(cellCount) { c -> data.cellMeasured[c]?.lineCount ?: 0 }
                    var partIdx = 0

                    while (true) {
                        val hasRemainingLines = (0 until cellCount).any { c -> cellLineStarts[c] < cellLineCounts[c] }
                        if (!hasRemainingLines && partIdx > 0) break

                        val partSlice0 = isSlice0 && partIdx == 0
                        val partSliceStartY = if (partIdx == 0) sliceStartY else contentTopPx
                        val partCapH = if (partSlice0 && captionMeasured != null) captionHeightPx + captionGapPx else 0
                        val partExpandH = if (partSlice0 && expandBarHeightPx > 0) expandBarHeightPx else 0
                        val partGridTopY = partCapH + partExpandH
                        var partRelY = partGridTopY + ruleWidthPx
                        val partRows = ArrayList<RenderedTableRow>()

                        val partRepHdrCount = if (!(isSlice0 && partIdx == 0) && repeatedHeaderRowCount > 0 && rIdx >= headerRowCount) {
                            repeatedHeaderRowCount
                        } else {
                            0
                        }
                        if (partRepHdrCount > 0) {
                            for (hIdx in 0 until partRepHdrCount) {
                                val hdrData = measuredRows[hIdx]
                                partRows.add(
                                    buildRenderedRow(
                                        data = hdrData,
                                        yOffsetPx = partRelY,
                                        isRepeatedHeader = true,
                                        isSplitCont = false,
                                    ),
                                )
                                partRelY += hdrData.rowHeightPx
                            }
                        }
                        val partRepHdrH = if (partRepHdrCount > 0) partRelY - partGridTopY else 0

                        val availForPart = (contentBottomLimitPx - (partSliceStartY + partRelY))
                            .coerceAtLeast(data.minLineHeightPx + 2 * cellPadVPx + ruleWidthPx)
                        val availCellBudget = (availForPart - 2 * cellPadVPx - ruleWidthPx).coerceAtLeast(1)

                        val lineEnds = IntArray(cellCount) { -1 }
                        var maxPartContentH = data.minLineHeightPx
                        var anyMoreAfter = false

                        for (c in 0 until cellCount) {
                            val mp = data.cellMeasured[c]
                            val startL = cellLineStarts[c]
                            val totalL = cellLineCounts[c]
                            if (mp == null || startL >= totalL) {
                                lineEnds[c] = -1
                                continue
                            }
                            val top0 = mp.getLineTop(startL)
                            var endL = startL
                            while (endL + 1 < totalL) {
                                if (mp.getLineBottom(endL + 1) - top0 <= availCellBudget) {
                                    endL++
                                } else {
                                    break
                                }
                            }
                            lineEnds[c] = endL
                            val trailingExtra = if (endL == totalL - 1) mp.lastLineTrailingExtraPx else 0
                            val h = (mp.getLineBottom(endL) - top0 + trailingExtra).coerceAtLeast(data.minLineHeightPx)
                            if (h > maxPartContentH) maxPartContentH = h
                            if (endL + 1 < totalL) anyMoreAfter = true
                        }

                        val partBottomBorder = if (!anyMoreAfter && data.sourceRowIndex == lastHeaderRowIdx) {
                            headerDividerHeightPx
                        } else {
                            ruleWidthPx
                        }
                        val partBoxH = maxPartContentH + 2 * cellPadVPx
                        val partRowH = partBoxH + partBottomBorder
                        partRows.add(
                            buildRenderedRow(
                                data = data,
                                yOffsetPx = partRelY,
                                isRepeatedHeader = false,
                                isSplitCont = partIdx > 0,
                                lineStarts = cellLineStarts,
                                lineEnds = lineEnds,
                                customBoxHeight = partBoxH,
                                customBottomBorder = partBottomBorder,
                            ),
                        )
                        partRelY += partRowH

                        val isVeryLastRowOfTable = !anyMoreAfter && (rIdx == measuredRows.lastIndex)
                        var partNoticeOffsetY = 0
                        var partNoticeH = 0
                        var attachedNotice = false
                        if (isVeryLastRowOfTable && truncationMeasured != null) {
                            val noticeNeed = truncationNoticeGapPx + truncationNoticeHeightPx
                            if (partSliceStartY + partRelY + noticeNeed <= contentBottomLimitPx) {
                                partNoticeOffsetY = partRelY + truncationNoticeGapPx
                                partNoticeH = truncationNoticeHeightPx
                                partRelY = partNoticeOffsetY + partNoticeH
                                attachedNotice = true
                            }
                        }

                        val expandRect = if (partSlice0 && expandBarHeightPx > 0) {
                            buildExpandButtonRect(contentWidthPx, partCapH, expandBarHeightPx, density)
                        } else {
                            null
                        }

                        val rowStartOff = if (partSlice0) {
                            blockGlobalStart
                        } else {
                            rowPartGlobalOffset(table, blockGlobalStart, data.sourceRowIndex, data, cellLineStarts)
                        }
                        val rowEndOff = if (!anyMoreAfter) {
                            rowEndGlobalOffset(table, blockGlobalStart, blockGlobalEnd, data.sourceRowIndex)
                        } else {
                            val nextStarts = IntArray(cellCount) { c ->
                                if (lineEnds[c] >= 0) lineEnds[c] + 1 else cellLineStarts[c]
                            }
                            rowPartGlobalOffset(table, blockGlobalStart, data.sourceRowIndex, data, nextStarts)
                                .coerceIn(rowStartOff, blockGlobalEnd)
                        }
                        val effectiveStart = maxOf(lastEmittedEndOffset, rowStartOff).coerceAtMost(blockGlobalEnd)
                        val effectiveEnd = maxOf(effectiveStart, rowEndOff).coerceAtMost(blockGlobalEnd)
                        lastEmittedEndOffset = effectiveEnd

                        val nextY = partSliceStartY + partRelY + (if (isVeryLastRowOfTable && attachedNotice) outerBottomGapPx else 0)
                        page.addSlice(
                            slice = PageSlice.TableSlice(
                                blockIndex = blockIndex,
                                xPx = contentLeftPx,
                                yPx = partSliceStartY,
                                widthPx = sliceWidthPx,
                                heightPx = partRelY,
                                renderMode = sizing.renderMode,
                                virtualWidthPx = virtualWidthPx,
                                columnCount = colCount,
                                columnWidthsPx = colWidths.toList(),
                                columnOffsetsPx = colOffsets.toList(),
                                ruleWidthPx = ruleWidthPx,
                                headerDividerHeightPx = headerDividerHeightPx,
                                isWideTable = sizing.isWideTable,
                                isContinuation = !(isSlice0 && partIdx == 0),
                                repeatedHeaderRowCount = if (isSlice0 && partIdx == 0) repeatedHeaderRowCount else partRepHdrCount,
                                repeatedHeaderHeightPx = partRepHdrH,
                                captionText = if (partSlice0) captionRich else null,
                                captionMeasured = if (partSlice0) captionMeasured else null,
                                captionOffsetYPx = 0,
                                captionHeightPx = if (partSlice0) captionHeightPx else 0,
                                gridTopOffsetYPx = partGridTopY,
                                rows = partRows,
                                truncationNoticeText = if (attachedNotice) truncationText else null,
                                truncationNoticeMeasured = if (attachedNotice) truncationMeasured else null,
                                truncationNoticeOffsetYPx = partNoticeOffsetY,
                                truncationNoticeHeightPx = partNoticeH,
                                expandButtonRectPx = expandRect,
                                expandBarHeightPx = if (partSlice0) expandBarHeightPx else 0,
                                expandButtonLabel = if (partSlice0) expandButtonLabel else null,
                                expandHeaderMetaText = if (partSlice0) expandHeaderMetaText else null,
                            ),
                            charStart = effectiveStart,
                            charEnd = effectiveEnd,
                            nextCursorY = nextY,
                        )
                        if (partSlice0) emittedExpandBarOnSlice0 = true
                        sliceIndex++

                        for (c in 0 until cellCount) {
                            if (lineEnds[c] >= 0) {
                                cellLineStarts[c] = lineEnds[c] + 1
                            }
                        }
                        if (!anyMoreAfter) {
                            rIdx++
                            if (isVeryLastRowOfTable && truncationMeasured != null && !attachedNotice) {
                                page = commitCurrentPageAndReset()
                                page = appendStandaloneTruncationNoticeSlice(
                                    blockIndex = blockIndex,
                                    contentLeftPx = contentLeftPx,
                                    sliceWidthPx = sliceWidthPx,
                                    virtualWidthPx = virtualWidthPx,
                                    colCount = colCount,
                                    colWidths = colWidths.toList(),
                                    colOffsets = colOffsets.toList(),
                                    ruleWidthPx = ruleWidthPx,
                                    headerDividerHeightPx = headerDividerHeightPx,
                                    renderMode = sizing.renderMode,
                                    isWideTable = sizing.isWideTable,
                                    truncationText = truncationText!!,
                                    truncationMeasured = truncationMeasured,
                                    truncationNoticeHeightPx = truncationNoticeHeightPx,
                                    outerBottomGapPx = outerBottomGapPx,
                                    charOffset = lastEmittedEndOffset,
                                    page = page,
                                )
                            }
                            break
                        } else {
                            page = commitCurrentPageAndReset()
                        }
                        partIdx++
                    }
                    // Continue outer while(rIdx < measuredRows.size) with fresh slice/page state
                    if (rIdx < measuredRows.size && page.items.isNotEmpty()) {
                        // Tall row finished mid-page or at bottom: see if next rows fit on same page!
                        val rem = contentBottomLimitPx - page.cursorY
                        if (measuredRows[rIdx].rowHeightPx > rem) {
                            page = commitCurrentPageAndReset()
                        }
                    }
                    relCursorY = -1
                    break
                }
            }

            if (relCursorY < 0) {
                // Handled by page-reset or tall-row guard above
                continue
            }

            val isFinalTableSlice = rIdx >= measuredRows.size
            var noticeOffsetY = 0
            var noticeH = 0
            var attachedNotice = false
            if (isFinalTableSlice && truncationMeasured != null) {
                val noticeNeed = truncationNoticeGapPx + truncationNoticeHeightPx
                if (sliceStartY + relCursorY + noticeNeed <= contentBottomLimitPx) {
                    noticeOffsetY = relCursorY + truncationNoticeGapPx
                    noticeH = truncationNoticeHeightPx
                    relCursorY = noticeOffsetY + noticeH
                    attachedNotice = true
                }
            }

            val expandRect = if (isSlice0 && expandBarHeightPx > 0 && !emittedExpandBarOnSlice0) {
                buildExpandButtonRect(contentWidthPx, sliceExpandBarOffsetY, expandBarHeightPx, density)
            } else {
                null
            }

            val effectiveStart = (sliceCharStart ?: lastEmittedEndOffset).coerceIn(blockGlobalStart, blockGlobalEnd)
            val effectiveEnd = maxOf(effectiveStart, if (isFinalTableSlice) blockGlobalEnd else sliceCharEnd)
                .coerceIn(effectiveStart, blockGlobalEnd)
            lastEmittedEndOffset = effectiveEnd

            val nextCursorY = sliceStartY + relCursorY + (if (isFinalTableSlice && attachedNotice) outerBottomGapPx else outerBottomGapPx)
            page.addSlice(
                slice = PageSlice.TableSlice(
                    blockIndex = blockIndex,
                    xPx = contentLeftPx,
                    yPx = sliceStartY,
                    widthPx = sliceWidthPx,
                    heightPx = relCursorY,
                    renderMode = sizing.renderMode,
                    virtualWidthPx = virtualWidthPx,
                    columnCount = colCount,
                    columnWidthsPx = colWidths.toList(),
                    columnOffsetsPx = colOffsets.toList(),
                    ruleWidthPx = ruleWidthPx,
                    headerDividerHeightPx = headerDividerHeightPx,
                    isWideTable = sizing.isWideTable,
                    isContinuation = !isSlice0,
                    repeatedHeaderRowCount = if (isSlice0) repeatedHeaderRowCount else sliceRepeatedHdrCount,
                    repeatedHeaderHeightPx = sliceRepeatedHeaderH,
                    captionText = if (isSlice0) captionRich else null,
                    captionMeasured = if (isSlice0) captionMeasured else null,
                    captionOffsetYPx = 0,
                    captionHeightPx = if (isSlice0) captionHeightPx else 0,
                    gridTopOffsetYPx = sliceGridTopOffsetY,
                    rows = sliceRows,
                    truncationNoticeText = if (attachedNotice) truncationText else null,
                    truncationNoticeMeasured = if (attachedNotice) truncationMeasured else null,
                    truncationNoticeOffsetYPx = noticeOffsetY,
                    truncationNoticeHeightPx = noticeH,
                    expandButtonRectPx = expandRect,
                    expandBarHeightPx = if (isSlice0) expandBarHeightPx else 0,
                    expandButtonLabel = if (isSlice0) expandButtonLabel else null,
                    expandHeaderMetaText = if (isSlice0) expandHeaderMetaText else null,
                ),
                charStart = effectiveStart,
                charEnd = effectiveEnd,
                nextCursorY = nextCursorY,
            )
            page.lastCssBottomGapPx = 0
            sliceIndex++

            if (isFinalTableSlice && truncationMeasured != null && !attachedNotice) {
                page = commitCurrentPageAndReset()
                page = appendStandaloneTruncationNoticeSlice(
                    blockIndex = blockIndex,
                    contentLeftPx = contentLeftPx,
                    sliceWidthPx = sliceWidthPx,
                    virtualWidthPx = virtualWidthPx,
                    colCount = colCount,
                    colWidths = colWidths.toList(),
                    colOffsets = colOffsets.toList(),
                    ruleWidthPx = ruleWidthPx,
                    headerDividerHeightPx = headerDividerHeightPx,
                    renderMode = sizing.renderMode,
                    isWideTable = sizing.isWideTable,
                    truncationText = truncationText!!,
                    truncationMeasured = truncationMeasured,
                    truncationNoticeHeightPx = truncationNoticeHeightPx,
                    outerBottomGapPx = outerBottomGapPx,
                    charOffset = blockGlobalEnd,
                    page = page,
                )
            } else if (!isFinalTableSlice) {
                page = commitCurrentPageAndReset()
            }
        }

        return page
    }

    private fun appendStandaloneTruncationNoticeSlice(
        blockIndex: Int,
        contentLeftPx: Int,
        sliceWidthPx: Int,
        virtualWidthPx: Int,
        colCount: Int,
        colWidths: List<Int>,
        colOffsets: List<Int>,
        ruleWidthPx: Int,
        headerDividerHeightPx: Int,
        renderMode: TableRenderMode,
        isWideTable: Boolean,
        truncationText: String,
        truncationMeasured: MeasuredParagraph,
        truncationNoticeHeightPx: Int,
        outerBottomGapPx: Int,
        charOffset: Int,
        page: PageBuilder,
    ): PageBuilder {
        val y = page.cursorY
        page.addSlice(
            slice = PageSlice.TableSlice(
                blockIndex = blockIndex,
                xPx = contentLeftPx,
                yPx = y,
                widthPx = sliceWidthPx,
                heightPx = truncationNoticeHeightPx,
                renderMode = renderMode,
                virtualWidthPx = virtualWidthPx,
                columnCount = colCount,
                columnWidthsPx = colWidths,
                columnOffsetsPx = colOffsets,
                ruleWidthPx = ruleWidthPx,
                headerDividerHeightPx = headerDividerHeightPx,
                isWideTable = isWideTable,
                isContinuation = true,
                repeatedHeaderRowCount = 0,
                repeatedHeaderHeightPx = 0,
                rows = emptyList(),
                truncationNoticeText = truncationText,
                truncationNoticeMeasured = truncationMeasured,
                truncationNoticeOffsetYPx = 0,
                truncationNoticeHeightPx = truncationNoticeHeightPx,
            ),
            charStart = charOffset,
            charEnd = charOffset,
            nextCursorY = y + truncationNoticeHeightPx + outerBottomGapPx,
        )
        page.lastCssBottomGapPx = 0
        return page
    }

    private fun layoutStackedCards(
        blockIndex: Int,
        table: DocBlock.TableBlock,
        blockGlobalStart: Int,
        blockGlobalEnd: Int,
        measurer: ParagraphMeasurer,
        contentLeftPx: Int,
        contentWidthPx: Int,
        contentTopPx: Int,
        contentBottomLimitPx: Int,
        fullPageBudgetPx: Int,
        formatting: ReaderFormatting,
        baseCellStyle: BlockTextStyle,
        baseHeaderStyle: BlockTextStyle,
        cellPadHPx: Int,
        cellPadVPx: Int,
        ruleWidthPx: Int,
        outerTopGapPx: Int,
        outerBottomGapPx: Int,
        captionRich: RichText?,
        captionMeasured: MeasuredParagraph?,
        captionHeightPx: Int,
        captionGapPx: Int,
        truncationText: String?,
        truncationMeasured: MeasuredParagraph?,
        truncationNoticeHeightPx: Int,
        truncationNoticeGapPx: Int,
        density: Float,
        scaledDensity: Float,
        currentPage: PageBuilder,
        commitCurrentPageAndReset: () -> PageBuilder,
    ): PageBuilder {
        var page = currentPage
        val colCount = table.columnCount
        val leadingHeaderRows = table.rows.takeWhile { it.isHeaderRow }.size.coerceAtMost(2)
        val hasSeparateDataRows = leadingHeaderRows < table.rows.size
        val dataRowRange = if (hasSeparateDataRows) leadingHeaderRows until table.rows.size else table.rows.indices

        // Resolve column header labels from last leading header row (expanding colSpan)
        val headerLabels = arrayOfNulls<RichText>(colCount)
        if (leadingHeaderRows > 0) {
            val hdrRow = table.rows[leadingHeaderRows - 1]
            var col = 0
            for (cell in hdrRow.cells) {
                if (!cell.isRowSpanPlaceholder && cell.text.plainText.isNotBlank()) {
                    for (c in col until (col + cell.colSpan).coerceAtMost(colCount)) {
                        headerLabels[c] = cell.text
                    }
                }
                col += cell.colSpan
            }
        }
        val labelStyle = baseHeaderStyle.copy(
            textSizePx = maxOf(baseCellStyle.textSizePx * 0.92f, 10f * scaledDensity),
            alignment = BlockAlignment.NORMAL,
        )
        val leadStyle = baseHeaderStyle.copy(alignment = BlockAlignment.NORMAL)
        val cardInnerW = (contentWidthPx - 2 * ruleWidthPx - 2 * cellPadHPx).coerceAtLeast(64)
        val labelMaxW = minOf((132f * density).roundToInt(), (cardInnerW * 0.36f).roundToInt()).coerceAtLeast(32)
        val labelGapPx = (8f * density).roundToInt().coerceAtLeast(4)
        val cardGapPx = (8f * density).roundToInt().coerceAtLeast(4)
        val measureSafetyPx = maxOf(2, (1.5f * density).roundToInt())
        val expandBarHeightPx = (34f * density).roundToInt().coerceAtLeast(24)
        val expandMeta = "${table.rows.size} rows · ${table.columnCount} cols"
        val expandLabel = "View table"

        // Pre-measure label paragraphs once per column
        val tokenCache = HashMap<TokenCacheKey, Int>(64)
        val resolvedLabels = Array(colCount) { c ->
            headerLabels[c] ?: RichText.plain("Col ${c + 1}")
        }
        val measuredLabels = Array(colCount) { c ->
            val lbl = resolvedLabels[c]
            val intrinsicW = measurer.measureIntrinsicWidthPx(lbl, labelStyle)
            val maxTokW = measureCellMaxTokenWidthPx(lbl, labelStyle, intrinsicW, measurer, tokenCache)
            val width = (intrinsicW + measureSafetyPx).coerceIn(16, labelMaxW)
            val effectiveLblStyle = if (maxTokW > width) labelStyle.copy(enableHyphenation = true) else labelStyle
            val mp = measurer.measure(MeasureRequest(lbl, effectiveLblStyle, width))
            mp to width
        }

        val probeSingle = measurer.measure(MeasureRequest(RichText.plain("Ag"), baseCellStyle, 256))
        val minSingleLinePx = (probeSingle.getLineBottom(0) - probeSingle.getLineTop(0)).coerceAtLeast(10)

        // Build per-data-row cards
        var lastNonPlaceholderLead: RichText? = null
        val cards = ArrayList<StackedCardBlock>(dataRowRange.count())
        for (rIdx in dataRowRange) {
            val row = table.rows[rIdx]
            val fields = ArrayList<StackedCardField>(row.cells.size)
            var col = 0
            for ((cIdx, cell) in row.cells.withIndex()) {
                val span = cell.colSpan.coerceIn(1, (colCount - col).coerceAtLeast(1))
                if (col == 0) {
                    val leadRich = if (cell.isRowSpanPlaceholder) {
                        val base = lastNonPlaceholderLead
                        if (base != null) {
                            RichText(plainText = base.plainText, spans = base.spans)
                        } else {
                            RichText.plain("Row ${rIdx + 1}")
                        }
                    } else {
                        lastNonPlaceholderLead = cell.text
                        cell.text.takeUnless { it.isBlank() } ?: RichText.plain("Row ${rIdx + 1}")
                    }
                    val leadIntrinsic = measurer.measureIntrinsicWidthPx(leadRich, leadStyle)
                    val leadMaxTok = measureCellMaxTokenWidthPx(leadRich, leadStyle, leadIntrinsic, measurer, tokenCache)
                    val effectiveLeadStyle = if (leadMaxTok > cardInnerW) {
                        leadStyle.copy(enableHyphenation = true)
                    } else {
                        leadStyle
                    }
                    val mp = measurer.measure(MeasureRequest(leadRich, effectiveLeadStyle, cardInnerW))
                    fields.add(
                        StackedCardField(
                            rowIndex = rIdx,
                            cellIndex = if (cell.isRowSpanPlaceholder) -1 else cIdx,
                            colStart = 0,
                            isLead = true,
                            valueText = leadRich,
                            valueMeasured = mp,
                            valueAlign = BlockAlignment.NORMAL,
                            labelText = null,
                            labelMeasured = null,
                            labelWidthPx = 0,
                            valueOffsetX = ruleWidthPx + cellPadHPx,
                            valueWidthPx = cardInnerW,
                            bottomBorderPx = ruleWidthPx,
                        ),
                    )
                } else if (!cell.isRowSpanPlaceholder && cell.text.plainText.isNotBlank()) {
                    val (lblMp, lblW) = measuredLabels[col]
                    val valOffsetX = ruleWidthPx + cellPadHPx + lblW + labelGapPx
                    val valW = (contentWidthPx - ruleWidthPx - cellPadHPx - valOffsetX).coerceAtLeast(48)
                    val align = (cell.align ?: table.columnAlignments.getOrElse(col) { TableColumnAlign.START })
                        .toBlockAlignment()
                    val valStyleBase = baseCellStyle.copy(alignment = align)
                    val valIntrinsic = measurer.measureIntrinsicWidthPx(cell.text, valStyleBase)
                    val valMaxTok = measureCellMaxTokenWidthPx(cell.text, valStyleBase, valIntrinsic, measurer, tokenCache)
                    val valStyle = if (valMaxTok > valW) {
                        valStyleBase.copy(enableHyphenation = true)
                    } else {
                        valStyleBase
                    }
                    val mp = measurer.measure(MeasureRequest(cell.text, valStyle, valW))
                    fields.add(
                        StackedCardField(
                            rowIndex = rIdx,
                            cellIndex = cIdx,
                            colStart = col,
                            isLead = false,
                            valueText = cell.text,
                            valueMeasured = mp,
                            valueAlign = align,
                            labelText = resolvedLabels[col],
                            labelMeasured = lblMp,
                            labelWidthPx = lblW,
                            valueOffsetX = valOffsetX,
                            valueWidthPx = valW,
                            bottomBorderPx = ruleWidthPx,
                        ),
                    )
                }
                col += span
            }
            if (fields.isNotEmpty()) {
                cards.add(StackedCardBlock(sourceRowIndex = rIdx, fields = fields))
            }
        }

        if (cards.isEmpty()) return page

        fun measureCardFieldRow(field: StackedCardField, isLastFieldInCard: Boolean): Pair<RenderedTableRow, Int> {
            val valH = (field.valueMeasured.getLineBottom(field.valueMeasured.lineCount - 1) -
                field.valueMeasured.getLineTop(0) + field.valueMeasured.lastLineTrailingExtraPx)
                .coerceAtLeast(minSingleLinePx)
            val lblH = field.labelMeasured?.let {
                (it.getLineBottom(it.lineCount - 1) - it.getLineTop(0) + it.lastLineTrailingExtraPx)
                    .coerceAtLeast(minSingleLinePx)
            } ?: 0
            val boxH = maxOf(valH, lblH) + 2 * cellPadVPx
            val bottomB = if (isLastFieldInCard) ruleWidthPx else ruleWidthPx
            val totalH = boxH + bottomB
            val cell = RenderedTableCell(
                rowIndex = field.rowIndex,
                cellIndex = field.cellIndex,
                colStart = field.colStart,
                colSpan = 1,
                isHeader = field.isLead,
                isRowSpanPlaceholder = field.cellIndex < 0,
                align = field.valueAlign,
                xOffsetPx = ruleWidthPx,
                yOffsetPx = 0,
                boxWidthPx = contentWidthPx - 2 * ruleWidthPx,
                boxHeightPx = boxH,
                textPadLeftPx = field.valueOffsetX - ruleWidthPx,
                textPadTopPx = cellPadVPx,
                textWidthPx = field.valueWidthPx,
                text = field.valueText,
                measured = field.valueMeasured,
                firstLine = 0,
                lastLine = field.valueMeasured.lineCount - 1,
                hasTopRule = true,
                stackedLabelText = field.labelText,
                stackedLabelMeasured = field.labelMeasured,
                stackedLabelWidthPx = field.labelWidthPx,
                stackedValueOffsetX = field.valueOffsetX,
            )
            return RenderedTableRow(
                sourceRowIndex = field.rowIndex,
                isHeaderRow = false,
                isFooterRow = false,
                isRepeatedHeader = false,
                isRowSplitContinuation = false,
                yOffsetPx = 0,
                heightPx = totalH,
                cells = listOf(cell),
            ) to totalH
        }

        // Check caption + expandBar + first card fit
        val firstCardFirstRowH = measureCardFieldRow(cards[0].fields[0], cards[0].fields.size == 1).second
        val initGap = if (page.items.isEmpty()) 0 else outerTopGapPx
        val minStartNeed = initGap +
            (if (captionMeasured != null) captionHeightPx + captionGapPx else 0) +
            expandBarHeightPx +
            ruleWidthPx +
            firstCardFirstRowH
        if (page.items.isNotEmpty() && page.cursorY + minStartNeed > contentBottomLimitPx) {
            page = commitCurrentPageAndReset()
        }

        var cardIdx = 0
        var activeCardFieldIdx = 0
        var activeFieldLineStart = 0
        var sliceIndex = 0
        var lastEmittedOffset = blockGlobalStart

        while (cardIdx < cards.size) {
            val isSlice0 = sliceIndex == 0
            val topGap = if (page.items.isEmpty()) 0 else outerTopGapPx
            val sliceStartY = page.cursorY + topGap
            val sliceCaptionH = if (isSlice0 && captionMeasured != null) captionHeightPx + captionGapPx else 0
            val expandBarOffsetY = sliceCaptionH
            val sliceGridTopY = sliceCaptionH + expandBarHeightPx
            var relCursorY = sliceGridTopY
            val sliceRows = ArrayList<RenderedTableRow>()
            var sliceCharStart: Int? = null
            var sliceCharEnd: Int = lastEmittedOffset
            var cardsOnSlice = 0

            while (cardIdx < cards.size) {
                val card = cards[cardIdx]
                if (activeCardFieldIdx == 0 && activeFieldLineStart == 0) {
                    val cardRows = ArrayList<RenderedTableRow>(card.fields.size)
                    var cardTotalH = ruleWidthPx // card top border
                    var fieldOffsetY = ruleWidthPx
                    for ((fIdx, field) in card.fields.withIndex()) {
                        val (row, rowH) = measureCardFieldRow(field, fIdx == card.fields.lastIndex)
                        cardRows.add(row.copy(yOffsetPx = relCursorY + fieldOffsetY))
                        fieldOffsetY += rowH
                        cardTotalH += rowH
                    }

                    val interCardGap = if (cardsOnSlice > 0) cardGapPx else 0
                    val avail = contentBottomLimitPx - (sliceStartY + relCursorY + interCardGap)
                    if (cardTotalH <= avail) {
                        if (interCardGap > 0) {
                            for (i in cardRows.indices) {
                                cardRows[i] = cardRows[i].copy(yOffsetPx = cardRows[i].yOffsetPx + interCardGap)
                            }
                            relCursorY += interCardGap
                        }
                        sliceRows.addAll(cardRows)
                        relCursorY += cardTotalH
                        cardsOnSlice++

                        val rStart = rowStartGlobalOffset(table, blockGlobalStart, card.sourceRowIndex)
                        val rEnd = rowEndGlobalOffset(table, blockGlobalStart, blockGlobalEnd, card.sourceRowIndex)
                        if (sliceCharStart == null) {
                            sliceCharStart = if (isSlice0) blockGlobalStart else maxOf(lastEmittedOffset, rStart)
                        }
                        sliceCharEnd = maxOf(sliceCharEnd, rEnd)
                        cardIdx++
                        continue
                    } else if (cardsOnSlice > 0) {
                        break
                    } else if (page.items.isNotEmpty()) {
                        page = commitCurrentPageAndReset()
                        relCursorY = -1
                        break
                    }
                } else if (page.items.isNotEmpty()) {
                    page = commitCurrentPageAndReset()
                    relCursorY = -1
                    break
                }

                // Single giant card across one or more empty-start slices
                val rStart = rowStartGlobalOffset(table, blockGlobalStart, card.sourceRowIndex)
                val rEnd = rowEndGlobalOffset(table, blockGlobalStart, blockGlobalEnd, card.sourceRowIndex)
                if (sliceCharStart == null) {
                    sliceCharStart = if (isSlice0) blockGlobalStart else maxOf(lastEmittedOffset, rStart)
                }

                while (activeCardFieldIdx < card.fields.size) {
                    val field = card.fields[activeCardFieldIdx]
                    val (fullRow, fullRowH) = measureCardFieldRow(field, activeCardFieldIdx == card.fields.lastIndex)
                    val curAvail = contentBottomLimitPx - (sliceStartY + relCursorY + (if (sliceRows.isEmpty()) ruleWidthPx else 0))

                    if (activeFieldLineStart == 0 && fullRowH <= curAvail) {
                        if (sliceRows.isEmpty()) relCursorY += ruleWidthPx
                        sliceRows.add(fullRow.copy(yOffsetPx = relCursorY))
                        relCursorY += fullRowH
                        activeCardFieldIdx++
                    } else {
                        val mp = field.valueMeasured
                        val startL = activeFieldLineStart.coerceIn(0, mp.lineCount - 1)
                        val topStart = mp.getLineTop(startL)
                        val remValH = (mp.getLineBottom(mp.lineCount - 1) - topStart + mp.lastLineTrailingExtraPx)
                            .coerceAtLeast(minSingleLinePx)
                        val lblH = if (startL == 0) {
                            field.labelMeasured?.let {
                                (it.getLineBottom(it.lineCount - 1) - it.getLineTop(0) + it.lastLineTrailingExtraPx)
                                    .coerceAtLeast(minSingleLinePx)
                            } ?: 0
                        } else {
                            0
                        }
                        val remBoxH = maxOf(remValH, lblH) + 2 * cellPadVPx
                        val remRowH = remBoxH + ruleWidthPx

                        if (remRowH <= curAvail) {
                            if (sliceRows.isEmpty()) relCursorY += ruleWidthPx
                            val baseCell = fullRow.cells[0]
                            sliceRows.add(
                                fullRow.copy(
                                    yOffsetPx = relCursorY,
                                    heightPx = remRowH,
                                    isRowSplitContinuation = startL > 0,
                                    cells = listOf(
                                        baseCell.copy(
                                            boxHeightPx = remBoxH,
                                            firstLine = startL,
                                            lastLine = mp.lineCount - 1,
                                            stackedLabelText = if (startL == 0) baseCell.stackedLabelText else null,
                                            stackedLabelMeasured = if (startL == 0) baseCell.stackedLabelMeasured else null,
                                            stackedLabelWidthPx = if (startL == 0) baseCell.stackedLabelWidthPx else 0,
                                        ),
                                    ),
                                ),
                            )
                            relCursorY += remRowH
                            activeCardFieldIdx++
                            activeFieldLineStart = 0
                        } else if (sliceRows.isNotEmpty()) {
                            break
                        } else {
                            val lineBudget = (curAvail - 2 * cellPadVPx - ruleWidthPx).coerceAtLeast(minSingleLinePx)
                            var endL = startL
                            while (endL + 1 < mp.lineCount && mp.getLineBottom(endL + 1) - topStart <= lineBudget) {
                                endL++
                            }
                            val trailing = if (endL == mp.lineCount - 1) mp.lastLineTrailingExtraPx else 0
                            val partValH = (mp.getLineBottom(endL) - topStart + trailing).coerceAtLeast(minSingleLinePx)
                            val partBoxH = maxOf(partValH, lblH) + 2 * cellPadVPx
                            val partRowH = partBoxH + ruleWidthPx
                            relCursorY += ruleWidthPx
                            val baseCell = fullRow.cells[0]
                            sliceRows.add(
                                fullRow.copy(
                                    yOffsetPx = relCursorY,
                                    heightPx = partRowH,
                                    isRowSplitContinuation = startL > 0,
                                    cells = listOf(
                                        baseCell.copy(
                                            boxHeightPx = partBoxH,
                                            firstLine = startL,
                                            lastLine = endL,
                                            stackedLabelText = if (startL == 0) baseCell.stackedLabelText else null,
                                            stackedLabelMeasured = if (startL == 0) baseCell.stackedLabelMeasured else null,
                                            stackedLabelWidthPx = if (startL == 0) baseCell.stackedLabelWidthPx else 0,
                                        ),
                                    ),
                                ),
                            )
                            relCursorY += partRowH
                            if (endL + 1 < mp.lineCount) {
                                activeFieldLineStart = endL + 1
                            } else {
                                activeCardFieldIdx++
                                activeFieldLineStart = 0
                            }
                            break
                        }
                    }
                }

                if (activeCardFieldIdx >= card.fields.size) {
                    sliceCharEnd = maxOf(sliceCharEnd, rEnd)
                    activeCardFieldIdx = 0
                    activeFieldLineStart = 0
                    cardIdx++
                    break
                } else {
                    sliceCharEnd = maxOf(sliceCharEnd, rStart)
                    break
                }
            }

            if (relCursorY < 0) continue

            val isFinalSlice = cardIdx >= cards.size
            var noticeOffsetY = 0
            var noticeH = 0
            var attachedNotice = false
            if (isFinalSlice && truncationMeasured != null) {
                val noticeNeed = truncationNoticeGapPx + truncationNoticeHeightPx
                if (sliceStartY + relCursorY + noticeNeed <= contentBottomLimitPx) {
                    noticeOffsetY = relCursorY + truncationNoticeGapPx
                    noticeH = truncationNoticeHeightPx
                    relCursorY = noticeOffsetY + noticeH
                    attachedNotice = true
                }
            }

            val expandRect = buildExpandButtonRect(contentWidthPx, expandBarOffsetY, expandBarHeightPx, density)
            val effectiveStart = (sliceCharStart ?: lastEmittedOffset).coerceIn(blockGlobalStart, blockGlobalEnd)
            val effectiveEnd = maxOf(effectiveStart, if (isFinalSlice) blockGlobalEnd else sliceCharEnd)
                .coerceIn(effectiveStart, blockGlobalEnd)
            lastEmittedOffset = effectiveEnd

            page.addSlice(
                slice = PageSlice.TableSlice(
                    blockIndex = blockIndex,
                    xPx = contentLeftPx,
                    yPx = sliceStartY,
                    widthPx = contentWidthPx,
                    heightPx = relCursorY,
                    renderMode = TableRenderMode.STACKED_CARDS,
                    virtualWidthPx = contentWidthPx,
                    columnCount = colCount,
                    columnWidthsPx = listOf(contentWidthPx),
                    columnOffsetsPx = listOf(0),
                    ruleWidthPx = ruleWidthPx,
                    headerDividerHeightPx = ruleWidthPx,
                    isWideTable = true,
                    isContinuation = !isSlice0,
                    repeatedHeaderRowCount = 0,
                    repeatedHeaderHeightPx = expandBarHeightPx,
                    captionText = if (isSlice0) captionRich else null,
                    captionMeasured = if (isSlice0) captionMeasured else null,
                    captionOffsetYPx = 0,
                    captionHeightPx = if (isSlice0) captionHeightPx else 0,
                    gridTopOffsetYPx = sliceGridTopY,
                    rows = sliceRows,
                    truncationNoticeText = if (attachedNotice) truncationText else null,
                    truncationNoticeMeasured = if (attachedNotice) truncationMeasured else null,
                    truncationNoticeOffsetYPx = noticeOffsetY,
                    truncationNoticeHeightPx = noticeH,
                    expandButtonRectPx = expandRect,
                    expandBarHeightPx = expandBarHeightPx,
                    expandButtonLabel = expandLabel,
                    expandHeaderMetaText = expandMeta,
                ),
                charStart = effectiveStart,
                charEnd = effectiveEnd,
                nextCursorY = sliceStartY + relCursorY + outerBottomGapPx,
            )
            page.lastCssBottomGapPx = 0
            sliceIndex++

            if (isFinalSlice && truncationMeasured != null && !attachedNotice) {
                page = commitCurrentPageAndReset()
                page = appendStandaloneTruncationNoticeSlice(
                    blockIndex = blockIndex,
                    contentLeftPx = contentLeftPx,
                    sliceWidthPx = contentWidthPx,
                    virtualWidthPx = contentWidthPx,
                    colCount = colCount,
                    colWidths = listOf(contentWidthPx),
                    colOffsets = listOf(0),
                    ruleWidthPx = ruleWidthPx,
                    headerDividerHeightPx = ruleWidthPx,
                    renderMode = TableRenderMode.STACKED_CARDS,
                    isWideTable = true,
                    truncationText = truncationText!!,
                    truncationMeasured = truncationMeasured,
                    truncationNoticeHeightPx = truncationNoticeHeightPx,
                    outerBottomGapPx = outerBottomGapPx,
                    charOffset = blockGlobalEnd,
                    page = page,
                )
            } else if (!isFinalSlice) {
                page = commitCurrentPageAndReset()
            }
        }
        return page
    }

    private fun computeColumnSizing(
        table: DocBlock.TableBlock,
        measurer: ParagraphMeasurer,
        availableWidthPx: Int,
        enableWideTableHorizontalScroll: Boolean,
        baseCellStyle: BlockTextStyle,
        baseHeaderStyle: BlockTextStyle,
        cellPadHPx: Int,
        ruleWidthPx: Int,
        minColWidthPx: Int,
        maxWideColWidthPx: Int,
        density: Float,
    ): ColumnSizingResult {
        val colCount = table.columnCount
        val measureSafetyPx = maxOf(2, (1.5f * density).roundToInt())
        val compactCellPadHPx = (4f * density).roundToInt().coerceAtLeast(2)
        val tokenCache = HashMap<TokenCacheKey, Int>(64)

        val rawColPrefPx = IntArray(colCount)
        val rawColMaxTokenPx = IntArray(colCount)
        val spanningCells = ArrayList<SpanningCellMetrics>()
        val cellMaxTokenWidthsPx = Array(table.rows.size) { rIdx -> IntArray(table.rows[rIdx].cells.size) }

        for ((rIdx, row) in table.rows.withIndex()) {
            var col = 0
            for ((cIdx, cell) in row.cells.withIndex()) {
                val span = cell.colSpan.coerceIn(1, (colCount - col).coerceAtLeast(1))
                if (!cell.isRowSpanPlaceholder && cell.text.plainText.isNotEmpty()) {
                    val align = (cell.align ?: if (span == 1) {
                        table.columnAlignments.getOrElse(col) { TableColumnAlign.START }
                    } else {
                        TableColumnAlign.START
                    }).toBlockAlignment()
                    val style = (if (cell.isHeader) baseHeaderStyle else baseCellStyle).copy(alignment = align)
                    val intrinsic = measurer.measureIntrinsicWidthPx(cell.text, style)
                    val maxTok = measureCellMaxTokenWidthPx(cell.text, style, intrinsic, measurer, tokenCache)
                    cellMaxTokenWidthsPx[rIdx][cIdx] = maxTok
                    if (span == 1) {
                        if (intrinsic > rawColPrefPx[col]) rawColPrefPx[col] = intrinsic
                        if (maxTok > rawColMaxTokenPx[col]) rawColMaxTokenPx[col] = maxTok
                    } else {
                        spanningCells.add(
                            SpanningCellMetrics(
                                colStart = col,
                                span = span,
                                intrinsicPx = intrinsic,
                                maxTokenPx = maxTok,
                            ),
                        )
                    }
                }
                col += span
            }
        }

        val totalBordersPx = (colCount + 1) * ruleWidthPx
        val availableInnerPx = (availableWidthPx - totalBordersPx).coerceAtLeast(1)
        val hardMinTotalPx = colCount * minColWidthPx + totalBordersPx

        fun evaluateGridCandidate(padHPx: Int): GridCandidate {
            val minBoxForLayoutPx = 32 + 2 * padHPx
            val compactFloorPx = maxOf((32f * density).roundToInt(), minBoxForLayoutPx)
            val preferredColPx = IntArray(colCount) { c ->
                if (rawColPrefPx[c] > 0) {
                    maxOf(rawColPrefPx[c] + 2 * padHPx + measureSafetyPx, compactFloorPx)
                } else {
                    compactFloorPx
                }
            }
            val rawTokenBoxPx = IntArray(colCount) { c ->
                if (rawColMaxTokenPx[c] > 0) {
                    maxOf(rawColMaxTokenPx[c] + 2 * padHPx + measureSafetyPx, compactFloorPx)
                } else {
                    compactFloorPx
                }
            }
            for (sc in spanningCells) {
                val endCol = (sc.colStart + sc.span).coerceAtMost(colCount)
                val borderSpan = ((endCol - sc.colStart - 1).coerceAtLeast(0)) * ruleWidthPx
                if (sc.intrinsicPx > 0) {
                    val neededPref = maxOf(sc.intrinsicPx + 2 * padHPx + measureSafetyPx, compactFloorPx)
                    val currentPrefSpan = (sc.colStart until endCol).sumOf { preferredColPx[it] } + borderSpan
                    if (neededPref > currentPrefSpan) {
                        distributeProportional(
                            target = preferredColPx,
                            startCol = sc.colStart,
                            endColExclusive = endCol,
                            extra = neededPref - currentPrefSpan,
                        )
                    }
                }
                if (sc.maxTokenPx > 0) {
                    val neededTok = maxOf(sc.maxTokenPx + 2 * padHPx + measureSafetyPx, compactFloorPx)
                    val currentTokSpan = (sc.colStart until endCol).sumOf { rawTokenBoxPx[it] } + borderSpan
                    if (neededTok > currentTokSpan) {
                        distributeProportional(
                            target = rawTokenBoxPx,
                            startCol = sc.colStart,
                            endColExclusive = endCol,
                            extra = neededTok - currentTokSpan,
                        )
                    }
                }
            }
            val unbreakableWordCapPx = when (colCount) {
                1 -> availableInnerPx.coerceAtLeast(compactFloorPx)
                2 -> minOf((128f * density).roundToInt(), (availableInnerPx * 0.48f).roundToInt())
                    .coerceAtLeast(compactFloorPx)
                else -> minOf((128f * density).roundToInt(), (availableInnerPx * 0.50f).roundToInt())
                    .coerceAtLeast(compactFloorPx)
            }
            val minNoBreakColPx = IntArray(colCount) { c ->
                minOf(preferredColPx[c], rawTokenBoxPx[c].coerceIn(compactFloorPx, unbreakableWordCapPx))
            }
            return GridCandidate(
                cellPadHPx = padHPx,
                compactFloorPx = compactFloorPx,
                preferredColPx = preferredColPx,
                minNoBreakColPx = minNoBreakColPx,
                preferredSum = preferredColPx.sum(),
                minNoBreakSum = minNoBreakColPx.sum(),
            )
        }

        fun expandSurplusForFittingGrid(cand: GridCandidate): IntArray {
            val alloc = cand.preferredColPx.copyOf()
            val wideThreshold = (420f * density).roundToInt()
            val surplus = (availableInnerPx - cand.preferredSum).coerceAtLeast(0)
            if (surplus > 0) {
                if (availableWidthPx <= wideThreshold || cand.preferredSum >= (availableInnerPx * 0.72f).roundToInt()) {
                    distributeProportional(alloc, 0, colCount, surplus)
                } else {
                    val capExtra = (32f * density).roundToInt().coerceAtLeast(0)
                    for (c in 0 until colCount) {
                        val share = ((surplus.toLong() * cand.preferredColPx[c]) / cand.preferredSum.coerceAtLeast(1)).toInt()
                        alloc[c] += minOf(share, capExtra)
                    }
                }
            }
            return alloc
        }

        val std = evaluateGridCandidate(cellPadHPx)
        if (colCount == 1) {
            val cols = if (std.preferredSum <= availableInnerPx) {
                expandSurplusForFittingGrid(std)
            } else {
                intArrayOf(availableInnerPx.coerceAtLeast(std.compactFloorPx))
            }
            return ColumnSizingResult(
                renderMode = TableRenderMode.GRID,
                isWideTable = false,
                columnWidthsPx = cols,
                preferredColPx = std.preferredColPx,
                effectiveCellPadHPx = cellPadHPx,
                cellMaxTokenWidthsPx = cellMaxTokenWidthsPx,
            )
        }

        fun tryFitGrid(cand: GridCandidate): ColumnSizingResult? {
            if (hardMinTotalPx > availableWidthPx) return null
            if (cand.preferredSum <= availableInnerPx) {
                return ColumnSizingResult(
                    renderMode = TableRenderMode.GRID,
                    isWideTable = false,
                    columnWidthsPx = expandSurplusForFittingGrid(cand),
                    preferredColPx = cand.preferredColPx,
                    effectiveCellPadHPx = cand.cellPadHPx,
                    cellMaxTokenWidthsPx = cellMaxTokenWidthsPx,
                )
            }
            if (cand.minNoBreakSum <= availableInnerPx) {
                val gridAlloc = cand.minNoBreakColPx.copyOf()
                val surplus = availableInnerPx - cand.minNoBreakSum
                if (surplus > 0) {
                    val needs = IntArray(colCount) { c -> (cand.preferredColPx[c] - gridAlloc[c]).coerceAtLeast(0) }
                    val totalNeed = needs.sum()
                    if (totalNeed > 0) {
                        var added = 0
                        for (c in 0 until colCount) {
                            val need = needs[c]
                            if (need > 0) {
                                val delta = minOf(need, ((surplus.toLong() * need) / totalNeed).toInt())
                                gridAlloc[c] += delta
                                added += delta
                            }
                        }
                        var rem = surplus - added
                        var c = 0
                        while (rem > 0 && c < colCount) {
                            if (gridAlloc[c] < cand.preferredColPx[c]) {
                                gridAlloc[c]++
                                rem--
                            }
                            c++
                        }
                        if (rem > 0) {
                            distributeProportional(gridAlloc, 0, colCount, rem)
                        }
                    } else {
                        distributeProportional(gridAlloc, 0, colCount, surplus)
                    }
                }
                val avgCompression = cand.preferredColPx.indices
                    .map { cand.preferredColPx[it].toFloat() / gridAlloc[it].coerceAtLeast(1) }
                    .average()
                if (colCount >= 4 && avgCompression > 3.0) {
                    return null
                }
                return ColumnSizingResult(
                    renderMode = TableRenderMode.GRID,
                    isWideTable = false,
                    columnWidthsPx = gridAlloc,
                    preferredColPx = cand.preferredColPx,
                    effectiveCellPadHPx = cand.cellPadHPx,
                    cellMaxTokenWidthsPx = cellMaxTokenWidthsPx,
                )
            }
            return null
        }

        tryFitGrid(std)?.let { return it }
        if (hardMinTotalPx <= availableWidthPx && compactCellPadHPx < cellPadHPx) {
            val cmp = evaluateGridCandidate(compactCellPadHPx)
            tryFitGrid(cmp)?.let { return it }
        }

        if (colCount == 2 && hardMinTotalPx <= availableWidthPx) {
            val floor2 = minOf(std.compactFloorPx, availableInnerPx / 2).coerceAtLeast(1)
            val alloc = IntArray(2) { c ->
                val share = ((availableInnerPx.toLong() * std.minNoBreakColPx[c]) /
                    std.minNoBreakSum.coerceAtLeast(1)).toInt()
                share.coerceAtLeast(floor2)
            }
            val excess = alloc.sum() - availableInnerPx
            if (excess > 0) {
                shrinkViewerWidths(alloc, 0, 2, excess, floorPx = floor2)
            } else if (excess < 0) {
                distributeProportional(alloc, 0, 2, -excess)
            }
            return ColumnSizingResult(
                renderMode = TableRenderMode.GRID,
                isWideTable = false,
                columnWidthsPx = alloc,
                preferredColPx = std.preferredColPx,
                effectiveCellPadHPx = compactCellPadHPx,
                cellMaxTokenWidthsPx = cellMaxTokenWidthsPx,
            )
        }

        return if (enableWideTableHorizontalScroll) {
            val wideFloorPx = if (hardMinTotalPx > availableWidthPx) minColWidthPx else std.compactFloorPx
            val wideCols = IntArray(colCount) { c ->
                maxOf(std.minNoBreakColPx[c], std.preferredColPx[c].coerceAtMost(maxWideColWidthPx))
                    .coerceAtLeast(wideFloorPx)
            }
            val wideSum = wideCols.sum()
            if (wideSum <= availableInnerPx) {
                if (wideSum < availableInnerPx) {
                    distributeProportional(wideCols, 0, colCount, availableInnerPx - wideSum)
                }
                ColumnSizingResult(
                    renderMode = TableRenderMode.GRID,
                    isWideTable = false,
                    columnWidthsPx = wideCols,
                    preferredColPx = std.preferredColPx,
                    effectiveCellPadHPx = cellPadHPx,
                    cellMaxTokenWidthsPx = cellMaxTokenWidthsPx,
                )
            } else {
                ColumnSizingResult(
                    renderMode = TableRenderMode.WIDE_SCROLL_GRID,
                    isWideTable = true,
                    columnWidthsPx = wideCols,
                    preferredColPx = std.preferredColPx,
                    effectiveCellPadHPx = cellPadHPx,
                    cellMaxTokenWidthsPx = cellMaxTokenWidthsPx,
                )
            }
        } else {
            ColumnSizingResult(
                renderMode = TableRenderMode.STACKED_CARDS,
                isWideTable = true,
                columnWidthsPx = std.minNoBreakColPx,
                preferredColPx = std.preferredColPx,
                effectiveCellPadHPx = cellPadHPx,
                cellMaxTokenWidthsPx = cellMaxTokenWidthsPx,
            )
        }
    }

    private fun distributeProportional(
        target: IntArray,
        startCol: Int,
        endColExclusive: Int,
        extra: Int,
    ) {
        if (extra <= 0 || endColExclusive <= startCol) return
        val sum = (startCol until endColExclusive).sumOf { target[it] }
        if (sum <= 0) {
            val count = endColExclusive - startCol
            val each = extra / count
            var rem = extra % count
            for (c in startCol until endColExclusive) {
                target[c] += each + if (rem > 0) { rem--; 1 } else 0
            }
            return
        }
        var added = 0
        for (c in startCol until endColExclusive) {
            val share = ((extra.toLong() * target[c]) / sum).toInt()
            target[c] += share
            added += share
        }
        var rem = extra - added
        var c = endColExclusive - 1
        while (rem > 0 && c >= startCol) {
            target[c]++
            rem--
            c--
        }
    }

    internal fun extractUnbreakableTokenRanges(text: String): List<IntRange> {
        val len = text.length
        if (len == 0) return emptyList()
        val ranges = ArrayList<IntRange>()
        var i = 0
        while (i < len) {
            while (i < len && text[i].isWhitespace()) i++
            if (i >= len) break
            val runStart = i
            while (i < len && !text[i].isWhitespace()) i++
            val runEnd = i

            var segStart = runStart
            var idx = runStart
            while (idx < runEnd) {
                val ch = text[idx]
                when {
                    ch.isCjkBreakable() -> {
                        if (segStart < idx) {
                            ranges.add(IntRange(segStart, idx - 1))
                        }
                        ranges.add(IntRange(idx, idx))
                        segStart = idx + 1
                    }
                    ch == '\u00AD' || ch == '\u200B' -> {
                        ranges.add(IntRange(segStart, idx))
                        segStart = idx + 1
                    }
                    ch == '-' || ch == '/' || ch == '\u2013' || ch == '\u2014' -> {
                        if (idx - segStart >= 2 &&
                            text[idx - 1].isLetterOrDigit() &&
                            idx + 2 < runEnd &&
                            text[idx + 1].isLetterOrDigit()
                        ) {
                            ranges.add(IntRange(segStart, idx))
                            segStart = idx + 1
                        }
                    }
                }
                idx++
            }
            if (segStart < runEnd) {
                ranges.add(IntRange(segStart, runEnd - 1))
            }
        }
        return ranges
    }

    private fun Char.isCjkBreakable(): Boolean =
        this in '\u3040'..'\u30FF' ||
            this in '\u3400'..'\u4DBF' ||
            this in '\u4E00'..'\u9FFF' ||
            this in '\uAC00'..'\uD7AF' ||
            this in '\uF900'..'\uFAFF'

    private fun sliceRichText(
        rich: RichText,
        start: Int,
        endExclusive: Int,
    ): RichText {
        val sub = rich.plainText.substring(start, endExclusive)
        val subLen = sub.length
        val slicedSpans = if (rich.spans.isEmpty()) {
            emptyList()
        } else {
            rich.spans.mapNotNull { span ->
                val s = (maxOf(span.start, start) - start).coerceIn(0, subLen)
                val e = (minOf(span.end, endExclusive) - start).coerceIn(0, subLen)
                if (e > s) span.copy(start = s, end = e) else null
            }
        }
        val slicedFootnotes = if (rich.footnotes.isEmpty()) {
            emptyList()
        } else {
            rich.footnotes.mapNotNull { fn ->
                if (fn.start < endExclusive && fn.end > start) {
                    val s = (maxOf(fn.start, start) - start).coerceIn(0, subLen)
                    val e = (minOf(fn.end, endExclusive) - start).coerceIn(0, subLen)
                    if (e > s) fn.copy(start = s, end = e) else null
                } else {
                    null
                }
            }
        }
        return RichText(
            plainText = sub,
            spans = slicedSpans,
            footnotes = slicedFootnotes,
        )
    }

    private fun RichText.hasWidthAffectingSpans(): Boolean =
        footnotes.isNotEmpty() ||
            spans.any { it.style != InlineStyle.UNDERLINE && it.style != InlineStyle.STRIKETHROUGH }

    private fun measureCellMaxTokenWidthPx(
        text: RichText,
        style: BlockTextStyle,
        intrinsicWidthPx: Int,
        measurer: ParagraphMeasurer,
        cache: MutableMap<TokenCacheKey, Int>,
    ): Int {
        if (text.plainText.isEmpty() || intrinsicWidthPx <= 0) return 0
        val ranges = extractUnbreakableTokenRanges(text.plainText)
        if (ranges.isEmpty()) return 0
        if (ranges.size == 1 && ranges[0].first == 0 && ranges[0].last == text.plainText.lastIndex) {
            return intrinsicWidthPx
        }
        val hasSpans = text.hasWidthAffectingSpans()
        val textSizeBits = style.textSizePx.toRawBits()
        var maxW = 0
        for (r in ranges) {
            val endExclusive = r.last + 1
            val w = if (!hasSpans) {
                val seg = text.plainText.substring(r.first, endExclusive)
                cache.getOrPut(TokenCacheKey(style.bold, textSizeBits, seg)) {
                    measurer.measureIntrinsicWidthPx(RichText.plain(seg), style)
                }
            } else {
                measurer.measureIntrinsicWidthPx(sliceRichText(text, r.first, endExclusive), style)
            }
            if (w > maxW) maxW = w
        }
        return minOf(maxW, intrinsicWidthPx)
    }

    internal fun buildExpandButtonRect(
        sliceWidthPx: Int,
        barTopYPx: Int,
        barHeightPx: Int,
        density: Float,
    ): RelativeRectPx {
        val btnW = minOf((104f * density).roundToInt(), (sliceWidthPx * 0.45f).roundToInt()).coerceAtLeast(48)
        val btnH = (26f * density).roundToInt().coerceIn(18, barHeightPx.coerceAtLeast(18))
        val top = barTopYPx + ((barHeightPx - btnH) / 2).coerceAtLeast(0)
        val right = sliceWidthPx.coerceAtLeast(btnW)
        val left = (right - btnW).coerceAtLeast(0)
        return RelativeRectPx(left = left, top = top, right = right, bottom = top + btnH)
    }

    private fun rowStartGlobalOffset(
        table: DocBlock.TableBlock,
        blockGlobalStart: Int,
        rowIndex: Int,
    ): Int {
        val row = table.rows.getOrNull(rowIndex) ?: return blockGlobalStart
        val firstCellIdx = row.cells.indexOfFirst { !it.isRowSpanPlaceholder }.takeIf { it >= 0 } ?: 0
        return blockGlobalStart + table.charOffsetForCell(rowIndex, firstCellIdx, 0)
    }

    private fun rowEndGlobalOffset(
        table: DocBlock.TableBlock,
        blockGlobalStart: Int,
        blockGlobalEnd: Int,
        rowIndex: Int,
    ): Int {
        val row = table.rows.getOrNull(rowIndex) ?: return blockGlobalEnd
        val lastIdx = row.cells.lastIndex
        val lastLen = if (lastIdx >= 0) row.cells[lastIdx].text.plainText.length else 0
        val off = blockGlobalStart + table.charOffsetForCell(rowIndex, lastIdx.coerceAtLeast(0), lastLen)
        return off.coerceIn(blockGlobalStart, blockGlobalEnd)
    }

    private fun rowPartGlobalOffset(
        table: DocBlock.TableBlock,
        blockGlobalStart: Int,
        rowIndex: Int,
        data: MeasuredTableRowData,
        cellLineStarts: IntArray,
    ): Int {
        val row = table.rows.getOrNull(rowIndex) ?: return blockGlobalStart
        var minCellStart = Int.MAX_VALUE
        for (cIdx in row.cells.indices) {
            val mp = data.cellMeasured[cIdx] ?: continue
            val line = cellLineStarts[cIdx].coerceIn(0, (mp.lineCount - 1).coerceAtLeast(0))
            val localInCell = mp.getLineCharStart(line).coerceIn(0, row.cells[cIdx].text.plainText.length)
            val off = table.charOffsetForCell(rowIndex, cIdx, localInCell)
            if (off < minCellStart) minCellStart = off
        }
        return if (minCellStart == Int.MAX_VALUE) {
            rowStartGlobalOffset(table, blockGlobalStart, rowIndex)
        } else {
            blockGlobalStart + minCellStart
        }
    }

    fun buildViewerLayout(
        table: DocBlock.TableBlock,
        measurer: ParagraphMeasurer,
        formatting: ReaderFormatting,
        bodyAreaWidthPx: Int,
        density: Float,
        scaledDensity: Float,
        pinFirstColumn: Boolean,
    ): TableViewerPagedLayout {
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
        val preferred = IntArray(colCount) { minColWidthPx }
        val minNoBreak = IntArray(colCount) { minColWidthPx }
        for (row in table.rows) {
            var col = 0
            for (cell in row.cells) {
                val span = cell.colSpan.coerceIn(1, (colCount - col).coerceAtLeast(1))
                if (!cell.isRowSpanPlaceholder && span == 1 && cell.text.plainText.isNotEmpty()) {
                    val style = if (cell.isHeader) baseHeaderStyle else baseCellStyle
                    val intrinsic = measurer.measureIntrinsicWidthPx(cell.text, style)
                    val maxTok = measureCellMaxTokenWidthPx(cell.text, style, intrinsic, measurer, tokenCache)
                    val w = (intrinsic + 2 * cellPadHPx + measureSafetyPx).coerceIn(minColWidthPx, maxColW)
                    val minTokW = minOf(w, (maxTok + 2 * cellPadHPx + measureSafetyPx).coerceIn(minColWidthPx, maxColW))
                    if (w > preferred[col]) preferred[col] = w
                    if (minTokW > minNoBreak[col]) minNoBreak[col] = minTokW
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
                distributeProportional(preferred, 0, colCount, innerAvail - sum)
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
        val probeSingle = measurer.measure(MeasureRequest(RichText.plain("Ag"), baseCellStyle, 256))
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
                excess = shrinkViewerWidthsToFloors(rawPageWidths, 1, rawPageWidths.size, excess, pageMinNoBreak)
                if (excess > 0) {
                    val floor24 = IntArray(rawPageWidths.size) { 24 }
                    excess = shrinkViewerWidthsToFloors(rawPageWidths, 1, rawPageWidths.size, excess, floor24)
                }
            } else {
                excess = shrinkViewerWidthsToFloors(rawPageWidths, 0, rawPageWidths.size, excess, pageMinNoBreak)
            }
            if (excess > 0) {
                val floor = minOf(24, (maxPageInnerW / visibleCols.size).coerceAtLeast(1))
                shrinkViewerWidths(rawPageWidths, 0, rawPageWidths.size, excess, floorPx = floor)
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
                        val intrinsic = measurer.measureIntrinsicWidthPx(cell.text, style)
                        val maxTok = measureCellMaxTokenWidthPx(cell.text, style, intrinsic, measurer, tokenCache)
                        val effectiveStyle = if (maxTok > textW) style.copy(enableHyphenation = true) else style
                        val m = measurer.measure(MeasureRequest(cell.text, effectiveStyle, textW))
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
        val colWidths = IntArray(colCount) { minColWidthPx }
        for (row in table.rows) {
            var col = 0
            for (cell in row.cells) {
                val span = cell.colSpan.coerceIn(1, (colCount - col).coerceAtLeast(1))
                if (!cell.isRowSpanPlaceholder && span == 1 && cell.text.plainText.isNotEmpty()) {
                    val style = if (cell.isHeader) baseHeaderStyle else baseCellStyle
                    val w = (measurer.measureIntrinsicWidthPx(cell.text, style) + 2 * cellPadHPx + measureSafetyPx)
                        .coerceIn(minColWidthPx, maxWideColWidthPx)
                    if (w > colWidths[col]) colWidths[col] = w
                }
                col += span
            }
        }
        val borders = (colCount + 1) * ruleWidthPx
        val safeW = viewportWidthPx.coerceAtLeast(96)
        val innerAvail = (safeW - borders).coerceAtLeast(minColWidthPx)
        val sumW = colWidths.sum()
        if (sumW < innerAvail) {
            distributeProportional(colWidths, 0, colCount, innerAvail - sumW)
        }

        val colOffsets = IntArray(colCount)
        var xCur = ruleWidthPx
        for (c in 0 until colCount) {
            colOffsets[c] = xCur
            xCur += colWidths[c] + ruleWidthPx
        }
        val virtualW = xCur

        val probeSingle = measurer.measure(MeasureRequest(RichText.plain("Ag"), baseCellStyle, 256))
        val minSingleLinePx = (probeSingle.getLineBottom(0) - probeSingle.getLineTop(0)).coerceAtLeast(10)

        val leadingHeaders = table.rows.takeWhile { it.isHeaderRow }.size.coerceAtMost(2)
        val lastHeaderRowIdx = if (leadingHeaders in 1 until table.rows.size) leadingHeaders - 1 else -1

        val tokenCache = HashMap<TokenCacheKey, Int>(64)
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

            for (cell in row.cells) {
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
                    val intrinsic = measurer.measureIntrinsicWidthPx(cell.text, style)
                    val maxTok = measureCellMaxTokenWidthPx(cell.text, style, intrinsic, measurer, tokenCache)
                    val effectiveStyle = if (maxTok > textW) style.copy(enableHyphenation = true) else style
                    val m = measurer.measure(MeasureRequest(cell.text, effectiveStyle, textW))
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

    private fun shrinkViewerWidthsToFloors(
        widths: IntArray,
        startIdx: Int,
        endExclusive: Int,
        amount: Int,
        floors: IntArray,
    ): Int {
        if (amount <= 0 || endExclusive <= startIdx) return amount.coerceAtLeast(0)
        val totalSlack = (startIdx until endExclusive).sumOf { (widths[it] - floors[it]).coerceAtLeast(0) }
        if (totalSlack <= 0) return amount
        var remaining = amount
        for (i in startIdx until endExclusive) {
            val slack = (widths[i] - floors[i]).coerceAtLeast(0)
            if (slack <= 0) continue
            val cut = minOf(slack, ((amount.toLong() * slack) / totalSlack).toInt())
            widths[i] -= cut
            remaining -= cut
        }
        while (remaining > 0) {
            var widestIdx = -1
            var widestSlack = 0
            for (i in startIdx until endExclusive) {
                val slack = (widths[i] - floors[i]).coerceAtLeast(0)
                if (slack > widestSlack) {
                    widestSlack = slack
                    widestIdx = i
                }
            }
            if (widestIdx < 0) break
            widths[widestIdx]--
            remaining--
        }
        return remaining
    }

    private fun shrinkViewerWidths(
        widths: IntArray,
        startIdx: Int,
        endExclusive: Int,
        amount: Int,
        floorPx: Int,
    ) {
        if (amount <= 0 || endExclusive <= startIdx) return
        val floors = IntArray(widths.size) { floorPx }
        var remaining = shrinkViewerWidthsToFloors(widths, startIdx, endExclusive, amount, floors)
        while (remaining > 0) {
            var widestIdx = -1
            var widestVal = 1
            for (i in startIdx until endExclusive) {
                if (widths[i] > widestVal) {
                    widestVal = widths[i]
                    widestIdx = i
                }
            }
            if (widestIdx < 0) break
            widths[widestIdx]--
            remaining--
        }
    }
}
