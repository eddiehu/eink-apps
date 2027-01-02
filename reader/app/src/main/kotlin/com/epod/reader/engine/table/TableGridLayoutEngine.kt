package com.epod.reader.engine.table

import com.epod.reader.engine.table.TableSizingHelpers.toBlockAlignment
import kotlin.math.roundToInt
import com.epod.reader.engine.layout.PageBuilder
import com.epod.reader.engine.model.BlockAlignment
import com.epod.reader.engine.model.BlockTextStyle
import com.epod.reader.engine.model.DocBlock
import com.epod.reader.engine.model.MeasureRequest
import com.epod.reader.engine.model.MeasuredParagraph
import com.epod.reader.engine.model.PageSlice
import com.epod.reader.engine.model.ParagraphMeasurer
import com.epod.reader.engine.model.RenderedTableCell
import com.epod.reader.engine.model.RenderedTableRow
import com.epod.reader.engine.model.RichText
import com.epod.reader.engine.model.TableColumnAlign
import com.epod.reader.engine.model.TableRenderMode

internal object TableGridLayoutEngine {
    fun layoutGrid(
        blockIndex: Int,
        table: DocBlock.TableBlock,
        blockGlobalStart: Int,
        blockGlobalEnd: Int,
        measurer: ParagraphMeasurer,
        sizing: ColumnSizingResult,
        contentLeftPx: Int,
        contentWidthPx: Int,
        contentTopPx: Int,
        contentBottomLimitPx: Int,
        fullPageBudgetPx: Int,
        baseCellStyle: BlockTextStyle,
        baseHeaderStyle: BlockTextStyle,
        cellPadVPx: Int,
        ruleWidthPx: Int,
        headerDividerHeightPx: Int,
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
        currentPage: PageBuilder,
        commitCurrentPageAndReset: () -> PageBuilder,
    ): PageBuilder {
        var page = currentPage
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

                    val rowStartGlobal = TableSizingHelpers.rowStartGlobalOffset(table, blockGlobalStart, data.sourceRowIndex)
                    val rowEndGlobal = TableSizingHelpers.rowEndGlobalOffset(table, blockGlobalStart, blockGlobalEnd, data.sourceRowIndex)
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
                            TableSizingHelpers.buildExpandButtonRect(contentWidthPx, partCapH, expandBarHeightPx, density)
                        } else {
                            null
                        }

                        val rowStartOff = if (partSlice0) {
                            blockGlobalStart
                        } else {
                            TableSizingHelpers.rowPartGlobalOffset(table, blockGlobalStart, data.sourceRowIndex, data, cellLineStarts)
                        }
                        val rowEndOff = if (!anyMoreAfter) {
                            TableSizingHelpers.rowEndGlobalOffset(table, blockGlobalStart, blockGlobalEnd, data.sourceRowIndex)
                        } else {
                            val nextStarts = IntArray(cellCount) { c ->
                                if (lineEnds[c] >= 0) lineEnds[c] + 1 else cellLineStarts[c]
                            }
                            TableSizingHelpers.rowPartGlobalOffset(table, blockGlobalStart, data.sourceRowIndex, data, nextStarts)
                                .coerceIn(rowStartOff, blockGlobalEnd)
                        }
                        val effectiveStart = maxOf(lastEmittedEndOffset, rowStartOff).coerceAtMost(blockGlobalEnd)
                        val effectiveEnd = maxOf(effectiveStart, rowEndOff).coerceAtMost(blockGlobalEnd)
                        lastEmittedEndOffset = effectiveEnd

                        val nextY = partSliceStartY + partRelY + (if (isVeryLastRowOfTable && (truncationMeasured == null || attachedNotice)) outerBottomGapPx else 0)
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
                                page = TableInlineLayoutEngine.appendStandaloneTruncationNoticeSlice(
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
                        // Always start the next slice on a fresh page so outerTopGapPx and repeated
                        // headers are never emitted mid-page after a split tall row.
                        page = commitCurrentPageAndReset()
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
                TableSizingHelpers.buildExpandButtonRect(contentWidthPx, sliceExpandBarOffsetY, expandBarHeightPx, density)
            } else {
                null
            }

            val effectiveStart = (sliceCharStart ?: lastEmittedEndOffset).coerceIn(blockGlobalStart, blockGlobalEnd)
            val effectiveEnd = maxOf(effectiveStart, if (isFinalTableSlice) blockGlobalEnd else sliceCharEnd)
                .coerceIn(effectiveStart, blockGlobalEnd)
            lastEmittedEndOffset = effectiveEnd

            val nextCursorY = sliceStartY + relCursorY + outerBottomGapPx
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
                page = TableInlineLayoutEngine.appendStandaloneTruncationNoticeSlice(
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
}
