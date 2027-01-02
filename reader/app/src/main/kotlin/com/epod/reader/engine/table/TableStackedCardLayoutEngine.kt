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

internal object TableStackedCardLayoutEngine {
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

    fun layoutStackedCards(
        blockIndex: Int,
        table: DocBlock.TableBlock,
        blockGlobalStart: Int,
        blockGlobalEnd: Int,
        measurer: ParagraphMeasurer,
        contentLeftPx: Int,
        contentWidthPx: Int,
        contentBottomLimitPx: Int,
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

        fun measureCardFieldRow(field: StackedCardField): Pair<RenderedTableRow, Int> {
            val valH = (field.valueMeasured.getLineBottom(field.valueMeasured.lineCount - 1) -
                field.valueMeasured.getLineTop(0) + field.valueMeasured.lastLineTrailingExtraPx)
                .coerceAtLeast(minSingleLinePx)
            val lblH = field.labelMeasured?.let {
                (it.getLineBottom(it.lineCount - 1) - it.getLineTop(0) + it.lastLineTrailingExtraPx)
                    .coerceAtLeast(minSingleLinePx)
            } ?: 0
            val boxH = maxOf(valH, lblH) + 2 * cellPadVPx
            val totalH = boxH + ruleWidthPx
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
        val firstCardFirstRowH = measureCardFieldRow(cards[0].fields[0]).second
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
                    for (field in card.fields) {
                        val (row, rowH) = measureCardFieldRow(field)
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
                    val (fullRow, fullRowH) = measureCardFieldRow(field)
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
                page = TableInlineLayoutEngine.appendStandaloneTruncationNoticeSlice(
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
