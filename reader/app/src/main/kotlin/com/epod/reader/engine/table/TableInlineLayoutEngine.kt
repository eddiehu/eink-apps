package com.epod.reader.engine

import com.epod.reader.engine.TableSizingHelpers.toBlockAlignment
import kotlin.math.roundToInt

internal object TableInlineLayoutEngine {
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

        val sizing = TableSizingHelpers.computeColumnSizing(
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
            val maxTokW = TableSizingHelpers.measureCellMaxTokenWidthPx(lbl, labelStyle, intrinsicW, measurer, tokenCache)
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
                    val leadMaxTok = TableSizingHelpers.measureCellMaxTokenWidthPx(leadRich, leadStyle, leadIntrinsic, measurer, tokenCache)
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
                    val valMaxTok = TableSizingHelpers.measureCellMaxTokenWidthPx(cell.text, valStyleBase, valIntrinsic, measurer, tokenCache)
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

                        val rStart = TableSizingHelpers.rowStartGlobalOffset(table, blockGlobalStart, card.sourceRowIndex)
                        val rEnd = TableSizingHelpers.rowEndGlobalOffset(table, blockGlobalStart, blockGlobalEnd, card.sourceRowIndex)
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
                val rStart = TableSizingHelpers.rowStartGlobalOffset(table, blockGlobalStart, card.sourceRowIndex)
                val rEnd = TableSizingHelpers.rowEndGlobalOffset(table, blockGlobalStart, blockGlobalEnd, card.sourceRowIndex)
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

            val expandRect = TableSizingHelpers.buildExpandButtonRect(contentWidthPx, expandBarOffsetY, expandBarHeightPx, density)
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

}
