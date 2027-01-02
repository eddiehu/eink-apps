package com.epod.reader.engine.layout

import android.text.StaticLayout
import com.epod.reader.engine.layout.AndroidStaticLayoutMeasurer.BacklinkHitMatch
import com.epod.reader.engine.layout.AndroidStaticLayoutMeasurer.FootnoteHitMatch
import com.epod.reader.engine.layout.AndroidStaticLayoutMeasurer.LinkHitLayout
import com.epod.reader.engine.layout.AndroidStaticLayoutMeasurer.LinkHitMatch
import com.epod.reader.engine.model.InlineBacklinkSpan
import com.epod.reader.engine.model.InlineFootnoteSpan
import com.epod.reader.engine.model.InlineLinkSpan
import com.epod.reader.engine.model.MeasuredParagraph

internal object StaticLayoutSpanHitTester {

    private class StaticLayoutLinkHitLayout(
        private val layout: StaticLayout,
    ) : LinkHitLayout {
        override val textLength: Int get() = layout.text.length
        override fun getLineForVertical(vertical: Int): Int = layout.getLineForVertical(vertical)
        override fun getLineTop(line: Int): Int = layout.getLineTop(line)
        override fun getLineBottom(line: Int): Int = layout.getLineBottom(line)
        override fun getLineLeft(line: Int): Float = layout.getLineLeft(line)
        override fun getLineRight(line: Int): Float = layout.getLineRight(line)
        override fun getLineStart(line: Int): Int = layout.getLineStart(line)
        override fun getLineEnd(line: Int): Int = layout.getLineEnd(line)
        override fun charAt(index: Int): Char = layout.text[index]
        override fun getLineForOffset(offset: Int): Int = layout.getLineForOffset(offset)
        override fun getParagraphDirection(line: Int): Int = layout.getParagraphDirection(line)
        override fun getPrimaryHorizontal(offset: Int): Float = layout.getPrimaryHorizontal(offset)
    }

    private data class SpanHitMatch<T>(
        val item: T,
        val distanceSq: Float,
    )

    fun findFootnoteMatchAt(
        measuredParagraph: MeasuredParagraph,
        firstLine: Int,
        lastLine: Int,
        xPx: Int,
        yPx: Int,
        widthPx: Int,
        heightPx: Int,
        footnotes: List<InlineFootnoteSpan>,
        tapX: Float,
        tapY: Float,
        horizontalSlopPx: Float = 1f,
        verticalSlopPx: Float = 0f,
    ): FootnoteHitMatch? {
        if (footnotes.isEmpty()) return null
        val match = findClosestSpanMatchAt(
            measuredParagraph = measuredParagraph,
            firstLine = firstLine,
            lastLine = lastLine,
            xPx = xPx,
            yPx = yPx,
            widthPx = widthPx,
            heightPx = heightPx,
            items = footnotes,
            itemRange = { it.start to it.end },
            tapX = tapX,
            tapY = tapY,
            horizontalSlopPx = horizontalSlopPx,
            verticalSlopPx = verticalSlopPx,
        ) ?: return null
        return FootnoteHitMatch(footnoteId = match.item.footnoteId, distanceSq = match.distanceSq)
    }

    fun findBacklinkMatchAt(
        measuredParagraph: MeasuredParagraph,
        firstLine: Int,
        lastLine: Int,
        xPx: Int,
        yPx: Int,
        widthPx: Int,
        heightPx: Int,
        backlinks: List<InlineBacklinkSpan>,
        tapX: Float,
        tapY: Float,
        horizontalSlopPx: Float = 1f,
        verticalSlopPx: Float = 0f,
    ): BacklinkHitMatch? {
        if (backlinks.isEmpty()) return null
        val match = findClosestSpanMatchAt(
            measuredParagraph = measuredParagraph,
            firstLine = firstLine,
            lastLine = lastLine,
            xPx = xPx,
            yPx = yPx,
            widthPx = widthPx,
            heightPx = heightPx,
            items = backlinks,
            itemRange = { it.start to it.end },
            tapX = tapX,
            tapY = tapY,
            horizontalSlopPx = horizontalSlopPx,
            verticalSlopPx = verticalSlopPx,
        ) ?: return null
        return BacklinkHitMatch(
            targetBlockIndex = match.item.targetBlockIndex,
            targetCharOffset = match.item.targetCharOffset,
            distanceSq = match.distanceSq,
        )
    }

    fun findLinkMatchAt(
        measuredParagraph: MeasuredParagraph,
        firstLine: Int,
        lastLine: Int,
        xPx: Int,
        yPx: Int,
        widthPx: Int,
        heightPx: Int,
        links: List<InlineLinkSpan>,
        blockLinkUrl: String?,
        tapX: Float,
        tapY: Float,
        horizontalSlopPx: Float = 1f,
        verticalSlopPx: Float = 0f,
    ): LinkHitMatch? {
        if (!tapX.isFinite() || !tapY.isFinite() ||
            !horizontalSlopPx.isFinite() || !verticalSlopPx.isFinite()
        ) {
            return null
        }
        val safeVSlop = verticalSlopPx.coerceAtLeast(0f)

        if (blockLinkUrl != null) {
            if (tapX < xPx.toFloat() || tapX > (xPx + widthPx).toFloat()) {
                return null
            }
            val top = yPx.toFloat()
            val bottom = (yPx + heightPx).toFloat()
            val dy = when {
                tapY < top -> top - tapY
                tapY > bottom -> tapY - bottom
                else -> 0f
            }
            return if (dy <= safeVSlop) {
                LinkHitMatch(
                    url = blockLinkUrl,
                    distanceSq = dy * dy,
                    isBlockLink = true,
                )
            } else {
                null
            }
        }
        val match = findClosestSpanMatchAt(
            measuredParagraph = measuredParagraph,
            firstLine = firstLine,
            lastLine = lastLine,
            xPx = xPx,
            yPx = yPx,
            widthPx = widthPx,
            heightPx = heightPx,
            items = links,
            itemRange = { it.start to it.end },
            tapX = tapX,
            tapY = tapY,
            horizontalSlopPx = horizontalSlopPx,
            verticalSlopPx = verticalSlopPx,
        ) ?: return null
        return LinkHitMatch(url = match.item.url, distanceSq = match.distanceSq)
    }

    private fun <T> findClosestSpanMatchAt(
        measuredParagraph: MeasuredParagraph,
        firstLine: Int,
        lastLine: Int,
        xPx: Int,
        yPx: Int,
        widthPx: Int,
        heightPx: Int,
        items: List<T>,
        itemRange: (T) -> Pair<Int, Int>,
        tapX: Float,
        tapY: Float,
        horizontalSlopPx: Float = 1f,
        verticalSlopPx: Float = 0f,
    ): SpanHitMatch<T>? {
        if (!tapX.isFinite() || !tapY.isFinite() ||
            !horizontalSlopPx.isFinite() || !verticalSlopPx.isFinite()
        ) {
            return null
        }
        val safeHSlop = horizontalSlopPx.coerceAtLeast(0f)
        val safeVSlop = verticalSlopPx.coerceAtLeast(0f)
        if (items.isEmpty() ||
            widthPx <= 0 ||
            heightPx <= 0 ||
            firstLine < 0 ||
            lastLine < firstLine ||
            lastLine >= measuredParagraph.lineCount
        ) {
            return null
        }
        if (tapX < xPx - safeHSlop || tapX > xPx + widthPx + safeHSlop ||
            tapY < yPx - safeVSlop || tapY > yPx + heightPx + safeVSlop
        ) {
            return null
        }

        val hitLayout: LinkHitLayout = when (val handle = measuredParagraph.renderHandle) {
            is StaticLayout -> StaticLayoutLinkHitLayout(handle)
            is LinkHitLayout -> handle
            else -> return null
        }
        val layoutX = tapX - xPx
        val sliceTop = measuredParagraph.getLineTop(firstLine)
        val sliceBottom = measuredParagraph.getLineBottom(lastLine)
        val layoutY = (tapY - yPx) + sliceTop
        val probeY = layoutY.toInt().coerceIn(sliceTop, (sliceBottom - 1).coerceAtLeast(sliceTop))
        val primaryLine = hitLayout.getLineForVertical(probeY).coerceIn(firstLine, lastLine)
        val minLine = (primaryLine - 1).coerceAtLeast(firstLine)
        val maxLine = (primaryLine + 1).coerceAtMost(lastLine)
        val textLen = hitLayout.textLength

        var bestMatch: SpanHitMatch<T>? = null
        for (line in minLine..maxLine) {
            val lineTop = hitLayout.getLineTop(line).toFloat()
            val lineBottom = hitLayout.getLineBottom(line).toFloat()
            val dy = when {
                layoutY < lineTop -> lineTop - layoutY
                layoutY > lineBottom -> layoutY - lineBottom
                else -> 0f
            }
            if (dy > safeVSlop) continue
            if (layoutX < hitLayout.getLineLeft(line) - safeHSlop ||
                layoutX > hitLayout.getLineRight(line) + safeHSlop
            ) {
                continue
            }
            val lineStart = hitLayout.getLineStart(line)
            val rawLineEnd = hitLayout.getLineEnd(line)
            val lineEnd = if (rawLineEnd > lineStart && hitLayout.charAt(rawLineEnd - 1) == '\n') {
                rawLineEnd - 1
            } else {
                rawLineEnd
            }
            val match = findClosestSpanOnLine(
                items = items,
                itemRange = itemRange,
                lineStart = lineStart,
                lineEnd = lineEnd,
                layoutX = layoutX,
                verticalDistPx = dy,
                horizontalSlopPx = safeHSlop,
            ) { charIdx ->
                val safeIdx = charIdx.coerceIn(0, textLen)
                if (safeIdx >= rawLineEnd && hitLayout.getLineForOffset(safeIdx) != line) {
                    if (hitLayout.getParagraphDirection(line) < 0) {
                        hitLayout.getLineLeft(line)
                    } else {
                        hitLayout.getLineRight(line)
                    }
                } else {
                    hitLayout.getPrimaryHorizontal(safeIdx)
                }
            }
            if (match != null && (bestMatch == null || match.distanceSq < bestMatch.distanceSq)) {
                bestMatch = match
            }
        }
        return bestMatch
    }

    private fun <T> findClosestSpanOnLine(
        items: List<T>,
        itemRange: (T) -> Pair<Int, Int>,
        lineStart: Int,
        lineEnd: Int,
        layoutX: Float,
        verticalDistPx: Float = 0f,
        horizontalSlopPx: Float = 1f,
        horizontalAtOffset: (Int) -> Float,
    ): SpanHitMatch<T>? {
        if (lineEnd <= lineStart ||
            !layoutX.isFinite() ||
            !verticalDistPx.isFinite() ||
            !horizontalSlopPx.isFinite()
        ) {
            return null
        }
        val safeSlop = horizontalSlopPx.coerceAtLeast(0f)
        var bestMatch: SpanHitMatch<T>? = null
        for (item in items) {
            val (rawStart, rawEnd) = itemRange(item)
            if (rawEnd <= lineStart || rawStart >= lineEnd) continue
            val segStart = maxOf(rawStart, lineStart)
            val segEnd = minOf(rawEnd, lineEnd)
            if (segEnd <= segStart) continue
            val x1 = horizontalAtOffset(segStart)
            val x2 = horizontalAtOffset(segEnd)
            if (!x1.isFinite() || !x2.isFinite()) continue
            val segLeft = minOf(x1, x2)
            val segRight = maxOf(x1, x2)
            val dx = when {
                layoutX < segLeft -> segLeft - layoutX
                layoutX > segRight -> layoutX - segRight
                else -> 0f
            }
            if (dx <= safeSlop) {
                val distSq = dx * dx + verticalDistPx * verticalDistPx
                if (bestMatch == null || distSq < bestMatch.distanceSq) {
                    bestMatch = SpanHitMatch(item = item, distanceSq = distSq)
                }
            }
        }
        return bestMatch
    }

    fun findClosestLinkMatchOnLine(
        links: List<InlineLinkSpan>,
        lineStart: Int,
        lineEnd: Int,
        layoutX: Float,
        verticalDistPx: Float = 0f,
        horizontalSlopPx: Float = 1f,
        horizontalAtOffset: (Int) -> Float,
    ): LinkHitMatch? = findClosestSpanOnLine(
        items = links,
        itemRange = { it.start to it.end },
        lineStart = lineStart,
        lineEnd = lineEnd,
        layoutX = layoutX,
        verticalDistPx = verticalDistPx,
        horizontalSlopPx = horizontalSlopPx,
        horizontalAtOffset = horizontalAtOffset,
    )?.let { LinkHitMatch(url = it.item.url, distanceSq = it.distanceSq) }

    fun matchLinkUrlAtOffset(
        links: List<InlineLinkSpan>,
        lineStart: Int,
        lineEnd: Int,
        offset: Int,
        layoutX: Float,
        horizontalAtOffset: (Int) -> Float,
    ): String? {
        if (lineEnd <= lineStart) return null
        val lineLinks = links.filter { it.end > lineStart && it.start < lineEnd }
        if (lineLinks.isEmpty()) return null
        for (link in lineLinks) {
            if (offset > link.start && offset < link.end) {
                return link.url
            }
            if (offset == link.start && layoutX >= horizontalAtOffset(link.start) - 1f) {
                return link.url
            }
        }
        for (link in lineLinks) {
            if (offset == link.end && layoutX <= horizontalAtOffset(link.end) + 1f) {
                return link.url
            }
        }
        return null
    }
}
