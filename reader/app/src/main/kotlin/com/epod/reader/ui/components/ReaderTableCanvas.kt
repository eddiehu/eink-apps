package com.epod.reader.ui.components

import android.graphics.Canvas as NativeCanvas
import android.text.TextPaint
import android.text.TextUtils
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.snapshots.SnapshotStateMap
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.epod.eink.preview.KompaktPreviewMode
import com.epod.eink.ui.components.KompaktPreviewContainer
import com.epod.eink.ui.components.eInkClickable
import com.epod.eink.ui.theme.EInkTheme
import com.epod.eink.ui.theme.NightModeSetting
import com.epod.reader.engine.AndroidStaticLayoutMeasurer
import com.epod.reader.engine.BlockAlignment
import com.epod.reader.engine.DocBlock
import com.epod.reader.engine.InlineBacklinkSpan
import com.epod.reader.engine.InlineFootnoteSpan
import com.epod.reader.engine.InlineLinkSpan
import com.epod.reader.engine.MeasureRequest
import com.epod.reader.engine.MeasuredParagraph
import com.epod.reader.engine.PageBuilder
import com.epod.reader.engine.PageSlice
import com.epod.reader.engine.ParagraphMeasurer
import com.epod.reader.engine.ReaderFormatting
import com.epod.reader.engine.RelativeRectPx
import com.epod.reader.engine.RenderedPage
import com.epod.reader.engine.RenderedTableCell
import com.epod.reader.engine.RenderedTableRow
import com.epod.reader.engine.RichText
import com.epod.reader.engine.TableCell
import com.epod.reader.engine.TableColumnAlign
import com.epod.reader.engine.TableLayoutEngine
import com.epod.reader.engine.TableRenderMode
import com.epod.reader.engine.TableRow
import com.epod.reader.engine.charLength
import kotlin.math.roundToInt

private const val DEFAULT_PREVIEW_LINE_PX = 18

internal data class RichTextSpansBundle(
    val links: List<InlineLinkSpan>,
    val footnotes: List<InlineFootnoteSpan>,
    val backlinks: List<InlineBacklinkSpan>,
)

internal fun extractRichTextSpans(text: RichText): RichTextSpansBundle = RichTextSpansBundle(
    links = text.links,
    footnotes = text.footnotes,
    backlinks = text.backlinks,
)

private fun RichText.hasInteractiveSpans(): Boolean =
    links.isNotEmpty() || footnotes.isNotEmpty() || backlinks.isNotEmpty()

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

internal fun findTableSliceTapHit(
    slice: PageSlice.TableSlice,
    tapX: Float,
    tapY: Float,
    horizontalScrollPx: Float = 0f,
    horizontalSlopPx: Float = 0f,
    verticalSlopPx: Float = 0f,
    footnoteHorizontalSlopPx: Float = horizontalSlopPx,
    footnoteVerticalSlopPx: Float = verticalSlopPx,
    includeFootnotesAndBacklinks: Boolean = true,
    includeExternalLinks: Boolean = true,
    includeTableViewer: Boolean = true,
    density: Float = 1.5f,
): PageTapHit? {
    val maxSlopH = maxOf(horizontalSlopPx, footnoteHorizontalSlopPx, 8f * density)
    val maxSlopV = maxOf(verticalSlopPx, footnoteVerticalSlopPx, 20f * density)
    if (tapX < slice.xPx - maxSlopH ||
        tapX > slice.xPx + slice.widthPx + maxSlopH ||
        tapY < slice.yPx - maxSlopV ||
        tapY > slice.yPx + slice.heightPx + maxSlopV
    ) {
        return null
    }

    val rect = slice.expandButtonRectPx
    if (includeTableViewer && rect != null) {
        val btnLeft = slice.xPx + rect.left.toFloat()
        val btnRight = slice.xPx + rect.right.toFloat()
        val btnTop = slice.yPx + rect.top.toFloat()
        val btnBottom = slice.yPx + rect.bottom.toFloat()
        val midY = (btnTop + btnBottom) * 0.5f
        val halfH = maxOf((btnBottom - btnTop) * 0.5f, 20f * density)
        val hSlop = 6f * density
        if (tapX in (btnLeft - hSlop)..(btnRight + hSlop) &&
            tapY in (midY - halfH)..(midY + halfH)
        ) {
            return PageTapHit.TableViewer(blockIndex = slice.blockIndex)
        }
    }

    if (!includeFootnotesAndBacklinks && !includeExternalLinks) return null

    var bestHit: PageTapHit? = null
    var bestDist = Float.POSITIVE_INFINITY
    var bestPriority = Int.MAX_VALUE

    fun consider(hit: PageTapHit, distSq: Float, priority: Int) {
        if (distSq < bestDist || (distSq == bestDist && priority < bestPriority)) {
            bestDist = distSq
            bestHit = hit
            bestPriority = priority
        }
    }

    fun scanMeasuredText(
        measured: MeasuredParagraph,
        text: RichText,
        firstLine: Int,
        lastLine: Int,
        xPx: Int,
        yPx: Int,
        widthPx: Int,
        heightPx: Int,
        queryX: Float,
        queryY: Float,
    ) {
        val spans = extractRichTextSpans(text)
        if (includeFootnotesAndBacklinks) {
            if (spans.footnotes.isNotEmpty()) {
                AndroidStaticLayoutMeasurer.findFootnoteMatchAt(
                    measuredParagraph = measured,
                    firstLine = firstLine,
                    lastLine = lastLine,
                    xPx = xPx,
                    yPx = yPx,
                    widthPx = widthPx,
                    heightPx = heightPx,
                    footnotes = spans.footnotes,
                    tapX = queryX,
                    tapY = queryY,
                    horizontalSlopPx = footnoteHorizontalSlopPx,
                    verticalSlopPx = footnoteVerticalSlopPx,
                )?.let { consider(PageTapHit.Footnote(it.footnoteId), it.distanceSq, 0) }
            }
            if (spans.backlinks.isNotEmpty()) {
                AndroidStaticLayoutMeasurer.findBacklinkMatchAt(
                    measuredParagraph = measured,
                    firstLine = firstLine,
                    lastLine = lastLine,
                    xPx = xPx,
                    yPx = yPx,
                    widthPx = widthPx,
                    heightPx = heightPx,
                    backlinks = spans.backlinks,
                    tapX = queryX,
                    tapY = queryY,
                    horizontalSlopPx = footnoteHorizontalSlopPx,
                    verticalSlopPx = footnoteVerticalSlopPx,
                )?.let {
                    consider(
                        PageTapHit.Backlink(it.targetBlockIndex, it.targetCharOffset),
                        it.distanceSq,
                        1,
                    )
                }
            }
        }
        if (includeExternalLinks && spans.links.isNotEmpty()) {
            AndroidStaticLayoutMeasurer.findLinkMatchAt(
                measuredParagraph = measured,
                firstLine = firstLine,
                lastLine = lastLine,
                xPx = xPx,
                yPx = yPx,
                widthPx = widthPx,
                heightPx = heightPx,
                links = spans.links,
                blockLinkUrl = null,
                tapX = queryX,
                tapY = queryY,
                horizontalSlopPx = horizontalSlopPx,
                verticalSlopPx = verticalSlopPx,
            )?.let { consider(PageTapHit.ExternalLink(it.url), it.distanceSq, 2) }
        }
    }

    val capMp = slice.captionMeasured
    val capText = slice.captionText
    if (capMp != null && capText != null && slice.captionHeightPx > 0) {
        scanMeasuredText(
            measured = capMp,
            text = capText,
            firstLine = 0,
            lastLine = capMp.lineCount - 1,
            xPx = slice.xPx,
            yPx = slice.yPx + slice.captionOffsetYPx,
            widthPx = slice.widthPx,
            heightPx = slice.captionHeightPx,
            queryX = tapX,
            queryY = tapY,
        )
    }

    val inGridViewport = slice.renderMode == TableRenderMode.STACKED_CARDS ||
        (tapX >= slice.xPx - horizontalSlopPx &&
            tapX <= slice.xPx + slice.widthPx + horizontalSlopPx &&
            tapY >= slice.yPx + slice.gridTopOffsetYPx - verticalSlopPx)
    if (inGridViewport) {
        val cellQueryX = if (slice.renderMode == TableRenderMode.STACKED_CARDS) {
            tapX
        } else {
            tapX + horizontalScrollPx
        }
        val cellPadHPx = (6f * density).roundToInt().coerceAtLeast(3)
        for (row in slice.rows) {
            val rowTop = slice.yPx + row.yOffsetPx
            if (tapY < rowTop - maxOf(verticalSlopPx, footnoteVerticalSlopPx) ||
                tapY > rowTop + row.heightPx + maxOf(verticalSlopPx, footnoteVerticalSlopPx)
            ) {
                continue
            }
            for (cell in row.cells) {
                val mp = cell.measured
                if (mp != null && cell.lastLine >= cell.firstLine && cell.text.hasInteractiveSpans()) {
                    val textH = (cell.boxHeightPx - cell.textPadTopPx).coerceAtLeast(1)
                    scanMeasuredText(
                        measured = mp,
                        text = cell.text,
                        firstLine = cell.firstLine,
                        lastLine = cell.lastLine,
                        xPx = slice.xPx + cell.xOffsetPx + cell.textPadLeftPx,
                        yPx = rowTop + cell.textPadTopPx,
                        widthPx = cell.textWidthPx,
                        heightPx = textH,
                        queryX = cellQueryX,
                        queryY = tapY,
                    )
                }
                val lblMp = cell.stackedLabelMeasured
                val lblText = cell.stackedLabelText
                if (slice.renderMode == TableRenderMode.STACKED_CARDS &&
                    lblMp != null &&
                    lblText != null &&
                    lblText.hasInteractiveSpans()
                ) {
                    val labelX = slice.xPx + cell.xOffsetPx + cellPadHPx
                    val labelH = (cell.boxHeightPx - cell.textPadTopPx).coerceAtLeast(1)
                    scanMeasuredText(
                        measured = lblMp,
                        text = lblText,
                        firstLine = 0,
                        lastLine = lblMp.lineCount - 1,
                        xPx = labelX,
                        yPx = rowTop + cell.textPadTopPx,
                        widthPx = cell.stackedLabelWidthPx,
                        heightPx = labelH,
                        queryX = tapX,
                        queryY = tapY,
                    )
                }
            }
        }
    }

    return bestHit
}

internal fun findTableGridCellTapHit(
    rows: List<RenderedTableRow>,
    originX: Float,
    originY: Float,
    tapX: Float,
    tapY: Float,
    rowOffsetBaseYPx: Int = 0,
    horizontalSlopPx: Float = 0f,
    verticalSlopPx: Float = 0f,
    footnoteHorizontalSlopPx: Float = horizontalSlopPx,
    footnoteVerticalSlopPx: Float = verticalSlopPx,
    includeFootnotesAndBacklinks: Boolean = true,
    includeExternalLinks: Boolean = true,
): PageTapHit? {
    var bestHit: PageTapHit? = null
    var bestDist = Float.POSITIVE_INFINITY
    var bestPriority = Int.MAX_VALUE

    fun consider(hit: PageTapHit, distSq: Float, priority: Int) {
        if (distSq < bestDist || (distSq == bestDist && priority < bestPriority)) {
            bestDist = distSq
            bestHit = hit
            bestPriority = priority
        }
    }

    val maxVSlop = maxOf(verticalSlopPx, footnoteVerticalSlopPx)
    for (row in rows) {
        val rowTop = (originY + (row.yOffsetPx - rowOffsetBaseYPx)).roundToInt()
        if (tapY < rowTop - maxVSlop || tapY > rowTop + row.heightPx + maxVSlop) continue
        for (cell in row.cells) {
            if (cell.isRowSpanPlaceholder || !cell.text.hasInteractiveSpans()) continue
            val mp = cell.measured ?: continue
            if (cell.lastLine < cell.firstLine) continue
            val spans = extractRichTextSpans(cell.text)
            val cx = (originX + cell.xOffsetPx + cell.textPadLeftPx).roundToInt()
            val cy = rowTop + cell.textPadTopPx
            val ch = (cell.boxHeightPx - cell.textPadTopPx).coerceAtLeast(1)
            if (includeFootnotesAndBacklinks) {
                if (spans.footnotes.isNotEmpty()) {
                    AndroidStaticLayoutMeasurer.findFootnoteMatchAt(
                        measuredParagraph = mp,
                        firstLine = cell.firstLine,
                        lastLine = cell.lastLine,
                        xPx = cx,
                        yPx = cy,
                        widthPx = cell.textWidthPx,
                        heightPx = ch,
                        footnotes = spans.footnotes,
                        tapX = tapX,
                        tapY = tapY,
                        horizontalSlopPx = footnoteHorizontalSlopPx,
                        verticalSlopPx = footnoteVerticalSlopPx,
                    )?.let { consider(PageTapHit.Footnote(it.footnoteId), it.distanceSq, 0) }
                }
                if (spans.backlinks.isNotEmpty()) {
                    AndroidStaticLayoutMeasurer.findBacklinkMatchAt(
                        measuredParagraph = mp,
                        firstLine = cell.firstLine,
                        lastLine = cell.lastLine,
                        xPx = cx,
                        yPx = cy,
                        widthPx = cell.textWidthPx,
                        heightPx = ch,
                        backlinks = spans.backlinks,
                        tapX = tapX,
                        tapY = tapY,
                        horizontalSlopPx = footnoteHorizontalSlopPx,
                        verticalSlopPx = footnoteVerticalSlopPx,
                    )?.let {
                        consider(
                            PageTapHit.Backlink(it.targetBlockIndex, it.targetCharOffset),
                            it.distanceSq,
                            1,
                        )
                    }
                }
            }
            if (includeExternalLinks && spans.links.isNotEmpty()) {
                AndroidStaticLayoutMeasurer.findLinkMatchAt(
                    measuredParagraph = mp,
                    firstLine = cell.firstLine,
                    lastLine = cell.lastLine,
                    xPx = cx,
                    yPx = cy,
                    widthPx = cell.textWidthPx,
                    heightPx = ch,
                    links = spans.links,
                    blockLinkUrl = null,
                    tapX = tapX,
                    tapY = tapY,
                    horizontalSlopPx = horizontalSlopPx,
                    verticalSlopPx = verticalSlopPx,
                )?.let { consider(PageTapHit.ExternalLink(it.url), it.distanceSq, 2) }
            }
        }
    }
    return bestHit
}

@Composable
internal fun WideTableHorizontalOverlay(
    slice: PageSlice.TableSlice,
    trimTopPx: Int,
    isScrollableMode: Boolean,
    paints: ReaderDrawPaints,
    canOpenExternalUrls: Boolean,
    allowLinkActionSheetWithoutBrowser: Boolean,
    showOverlay: Boolean,
    sharedHorizontalScrollOffsets: SnapshotStateMap<Int, Int>,
    onToggleOverlay: () -> Unit,
    onOpenTableViewer: (Int) -> Unit,
    onOpenFootnote: (String) -> Unit,
    onJumpToBacklink: (Int, Int) -> Unit,
    onOpenLink: (String) -> Unit,
) {
    val density = LocalDensity.current
    val colors = EInkTheme.colors
    val style = EInkTheme.style
    val scrollState: ScrollState = rememberScrollState(
        initial = sharedHorizontalScrollOffsets[slice.blockIndex] ?: 0,
    )

    val latestShowOverlay by rememberUpdatedState(showOverlay)
    val latestOnToggleOverlay by rememberUpdatedState(onToggleOverlay)
    val latestOnOpenTableViewer by rememberUpdatedState(onOpenTableViewer)
    val latestOnOpenFootnote by rememberUpdatedState(onOpenFootnote)
    val latestOnJumpToBacklink by rememberUpdatedState(onJumpToBacklink)
    val latestOnOpenLink by rememberUpdatedState(onOpenLink)
    val latestIncludeExternal by rememberUpdatedState(
        canOpenExternalUrls || allowLinkActionSheetWithoutBrowser,
    )

    LaunchedEffect(scrollState, slice.blockIndex) {
        snapshotFlow { scrollState.value }
            .collect { value ->
                if (sharedHorizontalScrollOffsets[slice.blockIndex] != value) {
                    sharedHorizontalScrollOffsets[slice.blockIndex] = value
                }
            }
    }

    LaunchedEffect(scrollState, slice.blockIndex) {
        snapshotFlow {
            (sharedHorizontalScrollOffsets[slice.blockIndex] ?: 0) to scrollState.maxValue
        }.collect { (target, maxVal) ->
            if (!scrollState.isScrollInProgress &&
                target in 0..maxVal &&
                scrollState.value != target
            ) {
                scrollState.scrollTo(target)
            }
        }
    }

    val barTopRelY = (slice.gridTopOffsetYPx - slice.expandBarHeightPx).coerceAtLeast(0)
    val rowsBottomRelY = slice.rows.lastOrNull()?.let { it.yOffsetPx + it.heightPx } ?: slice.gridTopOffsetYPx
    val overlayHeightPx = (rowsBottomRelY - barTopRelY).coerceAtLeast(0)
    if (overlayHeightPx <= 0 || slice.widthPx <= 0) return

    val gridHeightPx = (rowsBottomRelY - slice.gridTopOffsetYPx).coerceAtLeast(1)
    val isTrimmedCont = isScrollableMode && slice.isContinuation && trimTopPx > slice.yPx
    val horizSlopPx = with(density) { 10.dp.toPx() }
    val vertSlopPx = with(density) { 8.dp.toPx() }

    Column(
        modifier = Modifier
            .offset { IntOffset(slice.xPx, slice.yPx + barTopRelY - trimTopPx) }
            .size(
                width = with(density) { slice.widthPx.toDp() },
                height = with(density) { overlayHeightPx.toDp() },
            )
            .clipToBounds(),
    ) {
        if (slice.expandBarHeightPx > 0) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(with(density) { slice.expandBarHeightPx.toDp() }),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                BasicText(
                    text = slice.expandHeaderMetaText.orEmpty(),
                    style = TextStyle(
                        color = colors.inkSecondary,
                        fontSize = 11.sp,
                        fontFamily = FontFamily.SansSerif,
                        fontFeatureSettings = "tnum",
                    ),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier
                        .weight(1f)
                        .padding(end = 8.dp),
                )
                val pillShape = if (style.isTonal) RoundedCornerShape(6.dp) else RoundedCornerShape(0.dp)
                val pillBg = if (style.isTonal) colors.surfaceSubtle else colors.background
                val pillBorder = if (style.isTonal) colors.divider else colors.border
                Row(
                    modifier = Modifier
                        .clip(pillShape)
                        .background(pillBg)
                        .border(1.dp, pillBorder, pillShape)
                        .eInkClickable { latestOnOpenTableViewer(slice.blockIndex) }
                        .padding(horizontal = 8.dp, vertical = 4.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    BasicText(
                        text = slice.expandButtonLabel ?: "View table",
                        style = TextStyle(
                            color = colors.ink,
                            fontSize = 11.sp,
                            fontWeight = FontWeight.SemiBold,
                            fontFamily = FontFamily.SansSerif,
                            fontFeatureSettings = "tnum",
                        ),
                        maxLines = 1,
                    )
                    ExternalLinkGlyph(
                        color = if (style.isTonal) colors.accent else colors.ink,
                        modifier = Modifier.size(9.dp),
                    )
                }
            }
        }

        Box(
            modifier = Modifier
                .fillMaxWidth()
                .height(with(density) { gridHeightPx.toDp() })
                .pointerInput(slice, latestShowOverlay, latestIncludeExternal) {
                    detectTapGestures(
                        onTap = { tap ->
                            if (latestShowOverlay) {
                                latestOnToggleOverlay()
                                return@detectTapGestures
                            }
                            val pageTapX = slice.xPx + tap.x
                            val pageTapY = slice.yPx + slice.gridTopOffsetYPx + tap.y
                            val hit = findTableSliceTapHit(
                                slice = slice,
                                tapX = pageTapX,
                                tapY = pageTapY,
                                horizontalScrollPx = scrollState.value.toFloat(),
                                horizontalSlopPx = horizSlopPx,
                                verticalSlopPx = vertSlopPx,
                                footnoteHorizontalSlopPx = horizSlopPx * 1.4f,
                                footnoteVerticalSlopPx = vertSlopPx * 1.4f,
                                includeFootnotesAndBacklinks = true,
                                includeExternalLinks = latestIncludeExternal,
                                includeTableViewer = false,
                                density = density.density,
                            )
                            when (hit) {
                                is PageTapHit.Footnote -> latestOnOpenFootnote(hit.footnoteId)
                                is PageTapHit.Backlink -> latestOnJumpToBacklink(
                                    hit.targetBlockIndex,
                                    hit.targetCharOffset,
                                )
                                is PageTapHit.ExternalLink -> latestOnOpenLink(hit.url)
                                is PageTapHit.TableViewer -> latestOnOpenTableViewer(hit.blockIndex)
                                null -> latestOnToggleOverlay()
                            }
                        },
                    )
                },
        ) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .horizontalScroll(scrollState),
            ) {
                Canvas(
                    modifier = Modifier
                        .width(with(density) { slice.virtualWidthPx.coerceAtLeast(slice.widthPx).toDp() })
                        .height(with(density) { gridHeightPx.toDp() }),
                ) {
                    val leftVis = scrollState.value.toFloat()
                    val rightVis = leftVis + slice.widthPx.toFloat()
                    drawTableGridRows(
                        originX = 0f,
                        originY = 0f,
                        virtualWidthPx = slice.virtualWidthPx,
                        ruleWidthPx = slice.ruleWidthPx,
                        rows = slice.rows,
                        isTonal = style.isTonal,
                        surfaceSubtleColor = colors.surfaceSubtle,
                        borderColor = colors.border,
                        dividerColor = colors.divider,
                        inkArgb = paints.inkArgb,
                        linkColorArgb = paints.accentArgb,
                        footnotePillColors = paints.footnotePillColors,
                        fallbackCellPaint = paints.tableFallbackCellPaint,
                        fallbackHeaderPaint = paints.tableFallbackHeaderPaint,
                        skipTopRule = isTrimmedCont,
                        skipRepeatedHeaders = isTrimmedCont,
                        visibleLeftPx = leftVis,
                        visibleRightPx = rightVis,
                        rowOffsetBaseYPx = slice.gridTopOffsetYPx,
                    )
                }
            }

            if (scrollState.maxValue > 0) {
                val trackFraction = (slice.widthPx.toFloat() / slice.virtualWidthPx.coerceAtLeast(1).toFloat())
                    .coerceIn(0.12f, 1f)
                val scrollFraction = (scrollState.value.toFloat() / scrollState.maxValue.coerceAtLeast(1).toFloat())
                    .coerceIn(0f, 1f)
                Canvas(
                    modifier = Modifier
                        .align(Alignment.BottomStart)
                        .fillMaxWidth()
                        .height(2.dp),
                ) {
                    drawRect(
                        color = colors.divider,
                        topLeft = Offset.Zero,
                        size = size,
                    )
                    val thumbW = size.width * trackFraction
                    val thumbX = (size.width - thumbW) * scrollFraction
                    drawRect(
                        color = colors.inkSecondary,
                        topLeft = Offset(thumbX, 0f),
                        size = Size(thumbW, size.height),
                    )
                }
            }
        }
    }
}

private class PreviewSimpleMeasuredParagraph(
    private val textLength: Int,
    private val lineCountValue: Int = 1,
    private val lineHeightPx: Int = DEFAULT_PREVIEW_LINE_PX,
) : MeasuredParagraph {
    override val lineCount: Int = lineCountValue.coerceAtLeast(1)
    override val totalHeightPx: Int = lineCount * lineHeightPx
    override val lastLineTrailingExtraPx: Int = 0
    override val renderHandle: Any? = null

    override fun getLineTop(line: Int): Int = line * lineHeightPx
    override fun getLineBottom(line: Int): Int = (line + 1) * lineHeightPx
    override fun getLineCharStart(line: Int): Int = 0
    override fun getLineCharEnd(line: Int): Int = textLength
}

private class PreviewTableMeasurer(
    private val density: Float,
) : ParagraphMeasurer {
    private val charWidthPx: Float = (6.2f * density).coerceAtLeast(4f)
    private val lineHeightPx: Int = (15f * density).roundToInt().coerceAtLeast(14)

    override fun measure(request: MeasureRequest): MeasuredParagraph {
        val text = request.text.plainText
        val availW = request.maxWidthPx.coerceAtLeast(16)
        val charsPerLine = (availW / charWidthPx).toInt().coerceAtLeast(4)
        val rawLines = text.split('\n').sumOf { part ->
            val len = part.length.coerceAtLeast(1)
            ((len + charsPerLine - 1) / charsPerLine).coerceAtLeast(1)
        }
        return PreviewSimpleMeasuredParagraph(
            textLength = text.length,
            lineCountValue = rawLines.coerceAtLeast(1),
            lineHeightPx = lineHeightPx,
        )
    }

    override fun measureIntrinsicWidthPx(
        text: RichText,
        style: com.epod.reader.engine.BlockTextStyle,
    ): Int = (text.plainText.length * charWidthPx).roundToInt().coerceAtLeast(8)
}

@Preview(name = "Inline Table · Mudita Kompakt Day", widthDp = 320, heightDp = 533, showBackground = true)
@Composable
internal fun ReaderInlineTableKompaktPreview() {
    EInkTheme(nightModeSetting = NightModeSetting.OFF) {
        KompaktPreviewContainer(
            mode = KompaktPreviewMode.FIT_SCREEN,
            onExitPreview = {},
            modifier = Modifier
                .fillMaxSize()
                .background(EInkTheme.colors.background),
        ) {
            val density = LocalDensity.current
            val formatting = ReaderFormatting()
            val paints = rememberReaderDrawPaints(
                inkArgb = EInkTheme.colors.ink.toArgb(),
                secondaryInkArgb = EInkTheme.colors.inkSecondary.toArgb(),
                accentArgb = EInkTheme.colors.accent.toArgb(),
                formatting = formatting,
            )
            val measurer = PreviewTableMeasurer(density.density)
            val contentLeft = with(density) { 14.dp.roundToPx() }
            val contentWidth = with(density) { 292.dp.roundToPx() }
            val contentTop = with(density) { 16.dp.roundToPx() }
            val contentBottom = with(density) { 500.dp.roundToPx() }
            val sampleTable = DocBlock.TableBlock(
                caption = RichText.plain("Quarterly Hardware Metrics"),
                columnCount = 3,
                columnAlignments = listOf(
                    TableColumnAlign.START,
                    TableColumnAlign.END,
                    TableColumnAlign.END,
                ),
                hasExplicitHeader = true,
                rows = listOf(
                    TableRow(
                        isHeaderRow = true,
                        cells = listOf(
                            TableCell(RichText.plain("Device"), isHeader = true),
                            TableCell(RichText.plain("DPI"), isHeader = true),
                            TableCell(RichText.plain("Mass"), isHeader = true),
                        ),
                    ),
                    TableRow(
                        cells = listOf(
                            TableCell(RichText.plain("Kompakt")),
                            TableCell(RichText.plain("240")),
                            TableCell(RichText.plain("156 g")),
                        ),
                    ),
                    TableRow(
                        cells = listOf(
                            TableCell(RichText.plain("Palma 2")),
                            TableCell(RichText.plain("300")),
                            TableCell(RichText.plain("170 g")),
                        ),
                    ),
                ),
            )
            val wideTable = DocBlock.TableBlock(
                caption = RichText.plain("Wide Spec Matrix (Stacked Cards)"),
                columnCount = 6,
                columnAlignments = listOf(
                    TableColumnAlign.START,
                    TableColumnAlign.END,
                    TableColumnAlign.END,
                    TableColumnAlign.END,
                    TableColumnAlign.END,
                    TableColumnAlign.END,
                ),
                hasExplicitHeader = true,
                rows = listOf(
                    TableRow(
                        isHeaderRow = true,
                        cells = (1..6).map { TableCell(RichText.plain("Col $it"), isHeader = true) },
                    ),
                    TableRow(
                        cells = listOf(
                            TableCell(RichText.plain("Carta 1300")),
                            TableCell(RichText.plain("480")),
                            TableCell(RichText.plain("800")),
                            TableCell(RichText.plain("240")),
                            TableCell(RichText.plain("320")),
                            TableCell(RichText.plain("533")),
                        ),
                    ),
                ),
            )
            var pageBuilder = PageBuilder(initialTopPx = contentTop)
            pageBuilder = TableLayoutEngine.layoutTable(
                blockIndex = 0,
                table = sampleTable,
                blockGlobalStart = 0,
                blockGlobalEnd = sampleTable.charLength(),
                measurer = measurer,
                contentLeftPx = contentLeft,
                contentWidthPx = contentWidth,
                contentTopPx = contentTop,
                contentBottomLimitPx = contentBottom,
                enableWideTableHorizontalScroll = false,
                formatting = formatting,
                bodyTextSizePx = formatting.fontSizeSp * density.fontScale * density.density,
                paragraphGapPx = with(density) { 10.dp.roundToPx() },
                density = density.density,
                scaledDensity = density.fontScale * density.density,
                currentPage = pageBuilder,
                commitCurrentPageAndReset = { pageBuilder },
            )
            pageBuilder = TableLayoutEngine.layoutTable(
                blockIndex = 1,
                table = wideTable,
                blockGlobalStart = sampleTable.charLength() + 1,
                blockGlobalEnd = sampleTable.charLength() + 1 + wideTable.charLength(),
                measurer = measurer,
                contentLeftPx = contentLeft,
                contentWidthPx = contentWidth,
                contentTopPx = contentTop,
                contentBottomLimitPx = contentBottom,
                enableWideTableHorizontalScroll = false,
                formatting = formatting,
                bodyTextSizePx = formatting.fontSizeSp * density.fontScale * density.density,
                paragraphGapPx = with(density) { 10.dp.roundToPx() },
                density = density.density,
                scaledDensity = density.fontScale * density.density,
                currentPage = pageBuilder,
                commitCurrentPageAndReset = { pageBuilder },
            )
            val previewPage = RenderedPage(
                pageIndex = 0,
                items = pageBuilder.items,
                startCharOffset = 0,
                endCharOffset = 120,
                activeChapterTitle = null,
                isFinalPage = true,
                contentBottomPx = pageBuilder.contentBottomPx,
            )
            ReaderPageView(
                page = previewPage,
                trimTopPx = 0,
                nonEInkMode = false,
                shouldPlayAnimation = false,
                canOpenExternalUrls = true,
                paints = paints,
                peekInlineImageBitmap = { null },
                loadInlineImageBitmap = { null },
                loadAnimatedMediaFile = { _, _, _ -> null },
                modifier = Modifier
                    .fillMaxSize()
                    .background(EInkTheme.colors.background),
            )
        }
    }
}
