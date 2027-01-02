package com.epod.reader.ui.components

import com.epod.reader.engine.layout.AndroidStaticLayoutMeasurer
import com.epod.reader.engine.model.InlineBacklinkSpan
import com.epod.reader.engine.model.InlineFootnoteSpan
import com.epod.reader.engine.model.InlineLinkSpan
import com.epod.reader.engine.model.MeasuredParagraph
import com.epod.reader.engine.model.PageSlice
import com.epod.reader.engine.model.RenderedTableRow
import com.epod.reader.engine.model.RichText
import com.epod.reader.engine.model.TableRenderMode
import kotlin.math.roundToInt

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
