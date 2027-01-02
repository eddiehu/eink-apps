package com.epod.reader.ui.components

import android.graphics.Canvas as NativeCanvas
import android.text.TextPaint
import android.text.TextUtils
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.unit.dp
import com.epod.reader.engine.layout.AndroidStaticLayoutMeasurer
import com.epod.reader.engine.model.BlockAlignment
import com.epod.reader.engine.model.MeasuredParagraph
import com.epod.reader.engine.model.PageSlice
import com.epod.reader.engine.model.RelativeRectPx
import com.epod.reader.engine.model.RenderedTableCell
import com.epod.reader.engine.model.RenderedTableRow
import com.epod.reader.engine.model.TableRenderMode
import kotlin.math.roundToInt

internal fun DrawScope.drawTableSlice(
    slice: PageSlice.TableSlice,
    trimTopPx: Int,
    isScrollableMode: Boolean,
    isTonal: Boolean,
    backgroundColor: Color,
    surfaceSubtleColor: Color,
    borderColor: Color,
    dividerColor: Color,
    inkColor: Color,
    accentColor: Color,
    inkArgb: Int,
    secondaryInkArgb: Int,
    linkColorArgb: Int,
    footnotePillColors: AndroidStaticLayoutMeasurer.FootnotePillColors,
    metaPaint: TextPaint,
    expandButtonPaint: TextPaint,
    fallbackCellPaint: TextPaint,
    fallbackHeaderPaint: TextPaint,
    fallbackCaptionPaint: TextPaint,
    skipWideBodyAndStationaryHeader: Boolean = false,
) {
    val nativeCanvas = drawContext.canvas.nativeCanvas
    val isTrimmedCont = isScrollableMode && slice.isContinuation && trimTopPx > slice.yPx

    val captionMp = slice.captionMeasured
    if (captionMp != null && slice.captionHeightPx > 0) {
        drawMeasuredOrFallbackText(
            nativeCanvas = nativeCanvas,
            measured = captionMp,
            plainText = slice.captionText?.plainText.orEmpty(),
            firstLine = 0,
            xPx = slice.xPx,
            yPx = slice.yPx + slice.captionOffsetYPx,
            widthPx = slice.widthPx,
            heightPx = slice.captionHeightPx,
            textColorArgb = secondaryInkArgb,
            linkColorArgb = linkColorArgb,
            footnotePillColors = footnotePillColors,
            fallbackPaint = fallbackCaptionPaint,
        )
    }

    if (!skipWideBodyAndStationaryHeader && slice.expandBarHeightPx > 0 && slice.expandButtonRectPx != null) {
        drawExpandHeaderBar(
            slice = slice,
            isTonal = isTonal,
            backgroundColor = backgroundColor,
            surfaceSubtleColor = surfaceSubtleColor,
            borderColor = borderColor,
            dividerColor = dividerColor,
            inkColor = inkColor,
            accentColor = accentColor,
            metaPaint = metaPaint,
            expandButtonPaint = expandButtonPaint,
        )
    }

    if (!skipWideBodyAndStationaryHeader && slice.rows.isNotEmpty()) {
        when (slice.renderMode) {
            TableRenderMode.GRID,
            TableRenderMode.WIDE_SCROLL_GRID,
            -> {
                clipRect(
                    left = slice.xPx.toFloat(),
                    top = (slice.yPx + slice.gridTopOffsetYPx).toFloat(),
                    right = (slice.xPx + slice.widthPx).toFloat(),
                    bottom = (slice.yPx + slice.heightPx).toFloat(),
                ) {
                    drawTableGridRows(
                        originX = slice.xPx.toFloat(),
                        originY = (slice.yPx + slice.gridTopOffsetYPx).toFloat(),
                        virtualWidthPx = slice.virtualWidthPx,
                        ruleWidthPx = slice.ruleWidthPx,
                        rows = slice.rows,
                        isTonal = isTonal,
                        surfaceSubtleColor = surfaceSubtleColor,
                        borderColor = borderColor,
                        dividerColor = dividerColor,
                        inkArgb = inkArgb,
                        linkColorArgb = linkColorArgb,
                        footnotePillColors = footnotePillColors,
                        fallbackCellPaint = fallbackCellPaint,
                        fallbackHeaderPaint = fallbackHeaderPaint,
                        skipTopRule = isTrimmedCont,
                        skipRepeatedHeaders = isTrimmedCont,
                        visibleLeftPx = 0f,
                        visibleRightPx = slice.widthPx.toFloat(),
                        rowOffsetBaseYPx = slice.gridTopOffsetYPx,
                    )
                }
            }

            TableRenderMode.STACKED_CARDS -> {
                drawStackedCardRows(
                    slice = slice,
                    isTonal = isTonal,
                    surfaceSubtleColor = surfaceSubtleColor,
                    borderColor = borderColor,
                    dividerColor = dividerColor,
                    inkArgb = inkArgb,
                    linkColorArgb = linkColorArgb,
                    footnotePillColors = footnotePillColors,
                    fallbackCellPaint = fallbackCellPaint,
                    fallbackHeaderPaint = fallbackHeaderPaint,
                )
            }
        }
    }

    val noticeMp = slice.truncationNoticeMeasured
    if (noticeMp != null && slice.truncationNoticeHeightPx > 0) {
        drawMeasuredOrFallbackText(
            nativeCanvas = nativeCanvas,
            measured = noticeMp,
            plainText = slice.truncationNoticeText.orEmpty(),
            firstLine = 0,
            xPx = slice.xPx,
            yPx = slice.yPx + slice.truncationNoticeOffsetYPx,
            widthPx = slice.widthPx,
            heightPx = slice.truncationNoticeHeightPx,
            textColorArgb = secondaryInkArgb,
            linkColorArgb = linkColorArgb,
            footnotePillColors = footnotePillColors,
            fallbackPaint = fallbackCaptionPaint,
        )
    }
}

private fun DrawScope.drawExpandHeaderBar(
    slice: PageSlice.TableSlice,
    isTonal: Boolean,
    backgroundColor: Color,
    surfaceSubtleColor: Color,
    borderColor: Color,
    dividerColor: Color,
    inkColor: Color,
    accentColor: Color,
    metaPaint: TextPaint,
    expandButtonPaint: TextPaint,
) {
    val rect = slice.expandButtonRectPx ?: return
    val nativeCanvas = drawContext.canvas.nativeCanvas
    val barTopY = (slice.yPx + slice.gridTopOffsetYPx - slice.expandBarHeightPx).toFloat()
    val barCenterY = barTopY + slice.expandBarHeightPx * 0.5f

    val btnLeft = (slice.xPx + rect.left).toFloat()
    val btnTop = (slice.yPx + rect.top).toFloat()
    val btnW = (rect.right - rect.left).toFloat().coerceAtLeast(1f)
    val btnH = (rect.bottom - rect.top).toFloat().coerceAtLeast(1f)

    val metaText = slice.expandHeaderMetaText.orEmpty()
    if (metaText.isNotEmpty()) {
        val maxMetaW = (btnLeft - slice.xPx - 8.dp.toPx()).coerceAtLeast(0f)
        if (maxMetaW > 12f) {
            val ellipsized = TextUtils.ellipsize(metaText, metaPaint, maxMetaW, TextUtils.TruncateAt.END)
            val fm = metaPaint.fontMetrics
            val baselineY = barCenterY - (fm.ascent + fm.descent) * 0.5f
            nativeCanvas.drawText(ellipsized, 0, ellipsized.length, slice.xPx.toFloat(), baselineY, metaPaint)
        }
    }

    val strokePx = 1.dp.toPx()
    if (isTonal) {
        val cornerPx = 6.dp.toPx()
        drawRoundRect(
            color = surfaceSubtleColor,
            topLeft = Offset(btnLeft, btnTop),
            size = Size(btnW, btnH),
            cornerRadius = CornerRadius(cornerPx, cornerPx),
        )
        drawRoundRect(
            color = dividerColor,
            topLeft = Offset(btnLeft, btnTop),
            size = Size(btnW, btnH),
            cornerRadius = CornerRadius(cornerPx, cornerPx),
            style = Stroke(width = strokePx),
        )
    } else {
        drawRect(
            color = backgroundColor,
            topLeft = Offset(btnLeft, btnTop),
            size = Size(btnW, btnH),
        )
        drawRect(
            color = borderColor,
            topLeft = Offset(btnLeft, btnTop),
            size = Size(btnW, btnH),
            style = Stroke(width = strokePx),
        )
    }

    val arrowSize = 8.dp.toPx().coerceAtMost(btnH * 0.45f)
    val arrowGap = 4.dp.toPx()
    val hPad = 6.dp.toPx()
    val label = slice.expandButtonLabel ?: "View table"
    val maxTextW = (btnW - hPad * 2f - arrowSize - arrowGap).coerceAtLeast(8f)
    val ellipsizedLabel = TextUtils.ellipsize(label, expandButtonPaint, maxTextW, TextUtils.TruncateAt.END)
    val textW = expandButtonPaint.measureText(ellipsizedLabel, 0, ellipsizedLabel.length)
    val groupW = textW + arrowGap + arrowSize
    val startX = btnLeft + ((btnW - groupW) * 0.5f).coerceAtLeast(hPad)
    val btnMidY = btnTop + btnH * 0.5f
    val fm = expandButtonPaint.fontMetrics
    val labelBaseline = btnMidY - (fm.ascent + fm.descent) * 0.5f
    nativeCanvas.drawText(ellipsizedLabel, 0, ellipsizedLabel.length, startX, labelBaseline, expandButtonPaint)

    val arrowColor = if (isTonal) accentColor else inkColor
    drawDiagonalArrowGlyph(
        color = arrowColor,
        left = startX + textW + arrowGap,
        top = btnMidY - arrowSize * 0.5f,
        size = arrowSize,
        strokePx = (arrowSize * 0.16f).coerceAtLeast(1.35.dp.toPx()),
    )
}

internal fun DrawScope.drawDiagonalArrowGlyph(
    color: Color,
    left: Float,
    top: Float,
    size: Float,
    strokePx: Float,
) {
    val right = left + size
    val bottom = top + size
    drawLine(
        color = color,
        start = Offset(left + strokePx * 0.5f, bottom - strokePx * 0.5f),
        end = Offset(right, top),
        strokeWidth = strokePx,
        cap = StrokeCap.Square,
    )
    drawLine(
        color = color,
        start = Offset(right - size * 0.58f, top),
        end = Offset(right, top),
        strokeWidth = strokePx,
        cap = StrokeCap.Square,
    )
    drawLine(
        color = color,
        start = Offset(right, top),
        end = Offset(right, top + size * 0.58f),
        strokeWidth = strokePx,
        cap = StrokeCap.Square,
    )
}

internal fun DrawScope.drawTableGridRows(
    originX: Float,
    originY: Float,
    virtualWidthPx: Int,
    ruleWidthPx: Int,
    rows: List<RenderedTableRow>,
    isTonal: Boolean,
    surfaceSubtleColor: Color,
    borderColor: Color,
    dividerColor: Color,
    inkArgb: Int,
    linkColorArgb: Int,
    footnotePillColors: AndroidStaticLayoutMeasurer.FootnotePillColors,
    fallbackCellPaint: TextPaint,
    fallbackHeaderPaint: TextPaint,
    skipTopRule: Boolean = false,
    skipRepeatedHeaders: Boolean = false,
    visibleLeftPx: Float = 0f,
    visibleRightPx: Float = virtualWidthPx.toFloat(),
    rowOffsetBaseYPx: Int = 0,
) {
    if (rows.isEmpty()) return
    val visibleRows = if (skipRepeatedHeaders) rows.filterNot { it.isRepeatedHeader } else rows
    if (visibleRows.isEmpty()) return

    val nativeCanvas = drawContext.canvas.nativeCanvas
    val safeVirtualW = virtualWidthPx.coerceAtLeast(1)
    val safeRuleW = ruleWidthPx.coerceAtLeast(1).toFloat()
    val drawClippedLeft = maxOf(0f, visibleLeftPx)
    val drawClippedRight = minOf(safeVirtualW.toFloat(), visibleRightPx)
    val clipSpanW = (drawClippedRight - drawClippedLeft).coerceAtLeast(0f)

    if (!skipTopRule && clipSpanW > 0f) {
        drawRect(
            color = borderColor,
            topLeft = Offset(originX + drawClippedLeft, originY),
            size = Size(clipSpanW, safeRuleW),
        )
    }

    val firstRowTopY = originY + (visibleRows.first().yOffsetPx - rowOffsetBaseYPx)
    val gridTopBorderY = if (skipTopRule) firstRowTopY else originY
    val lastRow = visibleRows.last()
    val gridBottomY = originY + (lastRow.yOffsetPx - rowOffsetBaseYPx) + lastRow.heightPx
    val totalGridH = (gridBottomY - gridTopBorderY).coerceAtLeast(0f)

    if (totalGridH > 0f) {
        if (visibleLeftPx <= safeRuleW) {
            drawRect(
                color = borderColor,
                topLeft = Offset(originX, gridTopBorderY),
                size = Size(safeRuleW, totalGridH),
            )
        }
        val rightRuleX = safeVirtualW - safeRuleW
        if (visibleRightPx >= rightRuleX) {
            drawRect(
                color = borderColor,
                topLeft = Offset(originX + rightRuleX, gridTopBorderY),
                size = Size(safeRuleW, totalGridH),
            )
        }
    }

    for (rIdx in visibleRows.indices) {
        val row = visibleRows[rIdx]
        val rowTopY = originY + (row.yOffsetPx - rowOffsetBaseYPx).toFloat()
        val boxH = row.cells.firstOrNull()?.boxHeightPx ?: (row.heightPx - ruleWidthPx).coerceAtLeast(1)
        val bottomB = (row.heightPx - boxH).coerceAtLeast(ruleWidthPx)

        if (isTonal && row.isHeaderRow && clipSpanW > 0f) {
            val fillLeft = maxOf(safeRuleW, drawClippedLeft)
            val fillRight = minOf(safeVirtualW - safeRuleW, drawClippedRight)
            if (fillRight > fillLeft) {
                drawRect(
                    color = surfaceSubtleColor,
                    topLeft = Offset(originX + fillLeft, rowTopY),
                    size = Size(fillRight - fillLeft, boxH.toFloat()),
                )
            }
        }

        val innerRuleColor = if (isTonal) dividerColor else borderColor
        for (cell in row.cells) {
            val cellLeft = cell.xOffsetPx.toFloat()
            val cellRight = (cell.xOffsetPx + cell.boxWidthPx).toFloat()
            if (cellRight < visibleLeftPx - safeRuleW || cellLeft > visibleRightPx + safeRuleW) {
                continue
            }

            if (cell.colStart > 0) {
                val sepLeft = cellLeft - safeRuleW
                if (sepLeft + safeRuleW >= visibleLeftPx && sepLeft <= visibleRightPx) {
                    drawRect(
                        color = innerRuleColor,
                        topLeft = Offset(originX + sepLeft, rowTopY),
                        size = Size(safeRuleW, row.heightPx.toFloat()),
                    )
                }
            }

            if (!cell.isRowSpanPlaceholder && cell.text.plainText.isNotEmpty()) {
                drawCellText(
                    nativeCanvas = nativeCanvas,
                    cell = cell,
                    cellOriginX = originX + cellLeft,
                    cellOriginY = rowTopY,
                    inkArgb = inkArgb,
                    linkColorArgb = linkColorArgb,
                    footnotePillColors = footnotePillColors,
                    fallbackPaint = if (cell.isHeader) fallbackHeaderPaint else fallbackCellPaint,
                )
            }
        }

        val nextRow = visibleRows.getOrNull(rIdx + 1)
        val hRuleColor = if (bottomB > ruleWidthPx || !isTonal || nextRow == null) borderColor else dividerColor
        val hRuleY = rowTopY + boxH
        if (clipSpanW > 0f) {
            if (nextRow == null || bottomB > ruleWidthPx) {
                drawRect(
                    color = hRuleColor,
                    topLeft = Offset(originX + drawClippedLeft, hRuleY),
                    size = Size(clipSpanW, bottomB.toFloat()),
                )
            } else {
                drawSegmentedHorizontalBorder(
                    originX = originX,
                    y = hRuleY,
                    thickness = bottomB.toFloat(),
                    nextRow = nextRow,
                    virtualWidthPx = safeVirtualW,
                    ruleWidthPx = ruleWidthPx,
                    visibleLeftPx = drawClippedLeft,
                    visibleRightPx = drawClippedRight,
                    color = hRuleColor,
                )
            }
        }
    }
}

private fun DrawScope.drawSegmentedHorizontalBorder(
    originX: Float,
    y: Float,
    thickness: Float,
    nextRow: RenderedTableRow,
    virtualWidthPx: Int,
    ruleWidthPx: Int,
    visibleLeftPx: Float,
    visibleRightPx: Float,
    color: Color,
) {
    var segStart = -1f
    var segEnd = -1f

    fun flush() {
        if (segEnd > segStart) {
            val l = maxOf(segStart, visibleLeftPx)
            val r = minOf(segEnd, visibleRightPx)
            if (r > l) {
                drawRect(
                    color = color,
                    topLeft = Offset(originX + l, y),
                    size = Size(r - l, thickness),
                )
            }
        }
        segStart = -1f
        segEnd = -1f
    }

    for (cell in nextRow.cells) {
        if (!cell.hasTopRule) continue
        val left = (cell.xOffsetPx - ruleWidthPx).coerceAtLeast(0).toFloat()
        val right = (cell.xOffsetPx + cell.boxWidthPx + ruleWidthPx).coerceAtMost(virtualWidthPx).toFloat()
        if (segStart < 0f) {
            segStart = left
            segEnd = right
        } else if (left <= segEnd) {
            segEnd = maxOf(segEnd, right)
        } else {
            flush()
            segStart = left
            segEnd = right
        }
    }
    flush()
}

private fun DrawScope.drawStackedCardRows(
    slice: PageSlice.TableSlice,
    isTonal: Boolean,
    surfaceSubtleColor: Color,
    borderColor: Color,
    dividerColor: Color,
    inkArgb: Int,
    linkColorArgb: Int,
    footnotePillColors: AndroidStaticLayoutMeasurer.FootnotePillColors,
    fallbackCellPaint: TextPaint,
    fallbackHeaderPaint: TextPaint,
) {
    val rows = slice.rows
    if (rows.isEmpty()) return
    val nativeCanvas = drawContext.canvas.nativeCanvas
    val safeRuleW = slice.ruleWidthPx.coerceAtLeast(1).toFloat()
    val cardX = slice.xPx.toFloat()
    val cardW = slice.widthPx.toFloat().coerceAtLeast(1f)
    val cellPadHPx = (6f * density).roundToInt().coerceAtLeast(3)

    var groupStart = 0
    while (groupStart < rows.size) {
        var groupEnd = groupStart
        while (groupEnd + 1 < rows.size) {
            val cur = rows[groupEnd]
            val nxt = rows[groupEnd + 1]
            if (nxt.yOffsetPx == cur.yOffsetPx + cur.heightPx) {
                groupEnd++
            } else {
                break
            }
        }

        val firstRow = rows[groupStart]
        val lastRow = rows[groupEnd]
        val cardTopY = (slice.yPx + firstRow.yOffsetPx - slice.ruleWidthPx).toFloat()
        val cardBottomY = (slice.yPx + lastRow.yOffsetPx + lastRow.heightPx).toFloat()
        val cardH = (cardBottomY - cardTopY).coerceAtLeast(1f)

        // Top border + outer vertical frame for this card
        drawRect(
            color = borderColor,
            topLeft = Offset(cardX, cardTopY),
            size = Size(cardW, safeRuleW),
        )
        drawRect(
            color = borderColor,
            topLeft = Offset(cardX, cardTopY),
            size = Size(safeRuleW, cardH),
        )
        drawRect(
            color = borderColor,
            topLeft = Offset(cardX + cardW - safeRuleW, cardTopY),
            size = Size(safeRuleW, cardH),
        )

        for (idx in groupStart..groupEnd) {
            val row = rows[idx]
            val rowTopY = (slice.yPx + row.yOffsetPx).toFloat()
            val cell = row.cells.firstOrNull()
            val boxH = cell?.boxHeightPx ?: (row.heightPx - slice.ruleWidthPx).coerceAtLeast(1)
            val bottomB = (row.heightPx - boxH).coerceAtLeast(slice.ruleWidthPx)

            if (isTonal && cell?.isHeader == true) {
                drawRect(
                    color = surfaceSubtleColor,
                    topLeft = Offset(cardX + safeRuleW, rowTopY),
                    size = Size((cardW - 2f * safeRuleW).coerceAtLeast(1f), boxH.toFloat()),
                )
            }

            if (cell != null) {
                val lblMp = cell.stackedLabelMeasured
                if (lblMp != null && cell.stackedLabelWidthPx > 0) {
                    val labelX = slice.xPx + cell.xOffsetPx + cellPadHPx
                    val labelH = (boxH - cell.textPadTopPx).coerceAtLeast(1)
                    drawMeasuredOrFallbackText(
                        nativeCanvas = nativeCanvas,
                        measured = lblMp,
                        plainText = cell.stackedLabelText?.plainText.orEmpty(),
                        firstLine = 0,
                        xPx = labelX,
                        yPx = (rowTopY + cell.textPadTopPx).roundToInt(),
                        widthPx = cell.stackedLabelWidthPx,
                        heightPx = labelH,
                        textColorArgb = inkArgb,
                        linkColorArgb = linkColorArgb,
                        footnotePillColors = footnotePillColors,
                        fallbackPaint = fallbackHeaderPaint,
                    )
                }

                if (cell.text.plainText.isNotEmpty()) {
                    drawCellText(
                        nativeCanvas = nativeCanvas,
                        cell = cell,
                        cellOriginX = cardX + cell.xOffsetPx,
                        cellOriginY = rowTopY,
                        inkArgb = inkArgb,
                        linkColorArgb = linkColorArgb,
                        footnotePillColors = footnotePillColors,
                        fallbackPaint = if (cell.isHeader) fallbackHeaderPaint else fallbackCellPaint,
                    )
                }
            }

            val isLastRowOfCard = idx == groupEnd
            val divColor = if (isLastRowOfCard || !isTonal) borderColor else dividerColor
            drawRect(
                color = divColor,
                topLeft = Offset(cardX, rowTopY + boxH),
                size = Size(cardW, bottomB.toFloat()),
            )
        }

        groupStart = groupEnd + 1
    }
}

private fun drawCellText(
    nativeCanvas: NativeCanvas,
    cell: RenderedTableCell,
    cellOriginX: Float,
    cellOriginY: Float,
    inkArgb: Int,
    linkColorArgb: Int,
    footnotePillColors: AndroidStaticLayoutMeasurer.FootnotePillColors,
    fallbackPaint: TextPaint,
) {
    val mp = cell.measured ?: return
    val textH = if (cell.lastLine >= cell.firstLine && cell.firstLine >= 0 && cell.lastLine < mp.lineCount) {
        val trailing = if (cell.lastLine == mp.lineCount - 1) mp.lastLineTrailingExtraPx else 0
        minOf(
            (cell.boxHeightPx - cell.textPadTopPx).coerceAtLeast(1),
            (mp.getLineBottom(cell.lastLine) - mp.getLineTop(cell.firstLine) + trailing).coerceAtLeast(1),
        )
    } else {
        (cell.boxHeightPx - cell.textPadTopPx).coerceAtLeast(1)
    }
    drawMeasuredOrFallbackText(
        nativeCanvas = nativeCanvas,
        measured = mp,
        plainText = cell.text.plainText,
        firstLine = cell.firstLine.coerceAtLeast(0),
        xPx = (cellOriginX + cell.textPadLeftPx).roundToInt(),
        yPx = (cellOriginY + cell.textPadTopPx).roundToInt(),
        widthPx = cell.textWidthPx,
        heightPx = textH,
        textColorArgb = inkArgb,
        linkColorArgb = linkColorArgb,
        footnotePillColors = footnotePillColors,
        fallbackPaint = fallbackPaint,
        alignment = cell.align,
    )
}

private fun drawMeasuredOrFallbackText(
    nativeCanvas: NativeCanvas,
    measured: MeasuredParagraph,
    plainText: String,
    firstLine: Int,
    xPx: Int,
    yPx: Int,
    widthPx: Int,
    heightPx: Int,
    textColorArgb: Int,
    linkColorArgb: Int,
    footnotePillColors: AndroidStaticLayoutMeasurer.FootnotePillColors,
    fallbackPaint: TextPaint,
    alignment: BlockAlignment = BlockAlignment.NORMAL,
) {
    if (widthPx <= 0 || heightPx <= 0 || firstLine < 0 || firstLine >= measured.lineCount) return
    if (measured.renderHandle != null) {
        AndroidStaticLayoutMeasurer.drawMeasuredLines(
            canvas = nativeCanvas,
            measuredParagraph = measured,
            firstLine = firstLine,
            xPx = xPx,
            yPx = yPx,
            widthPx = widthPx,
            heightPx = heightPx,
            textColorArgb = textColorArgb,
            linkColorArgb = linkColorArgb,
            footnotePillColors = footnotePillColors,
        )
    } else if (plainText.isNotEmpty()) {
        val fm = fallbackPaint.fontMetrics
        val baselineY = yPx - fm.ascent
        val ellipsized = TextUtils.ellipsize(plainText, fallbackPaint, widthPx.toFloat(), TextUtils.TruncateAt.END)
        val measuredW = fallbackPaint.measureText(ellipsized, 0, ellipsized.length)
        val drawX = when (alignment) {
            BlockAlignment.NORMAL -> xPx.toFloat()
            BlockAlignment.CENTER -> xPx + ((widthPx - measuredW) * 0.5f).coerceAtLeast(0f)
            BlockAlignment.OPPOSITE -> xPx + (widthPx - measuredW).coerceAtLeast(0f)
        }
        nativeCanvas.drawText(ellipsized, 0, ellipsized.length, drawX, baselineY, fallbackPaint)
    }
}
