package com.epod.reader.testutil

import com.epod.reader.engine.model.BlockTextStyle
import com.epod.reader.engine.model.MeasureRequest
import com.epod.reader.engine.model.MeasuredParagraph
import com.epod.reader.engine.model.ParagraphMeasurer
import com.epod.reader.engine.model.RichText
import kotlin.math.ceil

class RecordingParagraphMeasurer(
    private val delegate: ParagraphMeasurer = DeterministicTestMeasurer(),
    private val onMeasure: ((request: MeasureRequest, callNumber: Int) -> Unit)? = null,
    private val passFactory: (() -> ParagraphMeasurer)? = null,
) : ParagraphMeasurer {
    val capturedRequests: MutableList<MeasureRequest> = java.util.Collections.synchronizedList(ArrayList())
    val callCount: Int get() = capturedRequests.size
    private val _forLayoutPassCalls = java.util.concurrent.atomic.AtomicInteger(0)
    private val _intrinsicCalls = java.util.concurrent.atomic.AtomicInteger(0)
    val forLayoutPassCalls: Int get() = _forLayoutPassCalls.get()
    val intrinsicCalls: Int get() = _intrinsicCalls.get()

    fun resetIntrinsicCalls() {
        _intrinsicCalls.set(0)
    }

    override fun measure(request: MeasureRequest): MeasuredParagraph {
        capturedRequests.add(request)
        onMeasure?.invoke(request, capturedRequests.size)
        return delegate.measure(request)
    }

    override fun forLayoutPass(): ParagraphMeasurer {
        _forLayoutPassCalls.incrementAndGet()
        passFactory?.let { return it() }
        val passDelegate = delegate.forLayoutPass()
        return object : ParagraphMeasurer {
            override fun measure(request: MeasureRequest): MeasuredParagraph {
                capturedRequests.add(request)
                onMeasure?.invoke(request, capturedRequests.size)
                return passDelegate.measure(request)
            }

            override fun measureIntrinsicWidthPx(text: RichText, style: BlockTextStyle): Int {
                _intrinsicCalls.incrementAndGet()
                return passDelegate.measureIntrinsicWidthPx(text, style)
            }
        }
    }

    override fun measureIntrinsicWidthPx(text: RichText, style: BlockTextStyle): Int {
        _intrinsicCalls.incrementAndGet()
        return delegate.measureIntrinsicWidthPx(text, style)
    }
}

class FixedMeasuredParagraph(
    private val lineTops: IntArray,
    private val lineBottoms: IntArray,
    private val lineStarts: IntArray,
    private val lineEnds: IntArray,
    override val lastLineTrailingExtraPx: Int = 0,
) : MeasuredParagraph {
    override val lineCount: Int = lineTops.size
    override val totalHeightPx: Int = lineBottoms.lastOrNull() ?: 0
    override val renderHandle: Any? = null
    override fun getLineTop(line: Int): Int = lineTops[line]
    override fun getLineBottom(line: Int): Int = lineBottoms[line]
    override fun getLineCharStart(line: Int): Int = lineStarts[line]
    override fun getLineCharEnd(line: Int): Int = lineEnds[line]
}

class ScriptedParagraphMeasurer(
    private val measureBlock: (MeasureRequest) -> MeasuredParagraph,
    private val intrinsicWidthBlock: (RichText, BlockTextStyle) -> Int = { _, _ -> 0 },
) : ParagraphMeasurer {
    override fun measure(request: MeasureRequest): MeasuredParagraph = measureBlock(request)
    override fun measureIntrinsicWidthPx(text: RichText, style: BlockTextStyle): Int =
        intrinsicWidthBlock(text, style)
}

class FixedNewlineParagraphMeasurer(
    private val lineHeightPx: Int = 20,
) : ParagraphMeasurer {
    override fun measure(request: MeasureRequest): MeasuredParagraph {
        val lines = request.text.plainText.split('\n')
        val starts = IntArray(lines.size)
        val ends = IntArray(lines.size)
        var pos = 0
        for (i in lines.indices) {
            starts[i] = pos
            ends[i] = pos + lines[i].length
            pos = ends[i] + 1
        }
        return FixedMeasuredParagraph(
            lineTops = IntArray(lines.size) { it * lineHeightPx },
            lineBottoms = IntArray(lines.size) { (it + 1) * lineHeightPx },
            lineStarts = starts,
            lineEnds = ends,
        )
    }
}

class WeightedCharParagraphMeasurer : ParagraphMeasurer {
    private fun charWidth(ch: Char): Int = when (ch) {
        'W', 'M' -> 16
        'i', 'l' -> 4
        ' ' -> 6
        else -> 10
    }

    override fun measureIntrinsicWidthPx(text: RichText, style: BlockTextStyle): Int =
        text.plainText.split('\n').maxOfOrNull { line -> line.sumOf(::charWidth) } ?: 0

    override fun measure(request: MeasureRequest): MeasuredParagraph {
        val raw = request.text.plainText
        val lineHeight = ceil(request.style.textSizePx * request.style.lineHeightMultiplier).toInt().coerceAtLeast(10)
        val words = raw.split(' ')
        val lines = ArrayList<IntRange>()
        var curStart = 0
        var curW = 0
        var idx = 0
        for ((wIdx, word) in words.withIndex()) {
            val wordW = word.sumOf(::charWidth)
            val spaceW = if (curW > 0) charWidth(' ') else 0
            if (curW > 0 && curW + spaceW + wordW > request.maxWidthPx) {
                lines.add(curStart until idx)
                curStart = idx
                curW = 0
            }
            if (wordW > request.maxWidthPx) {
                var subStart = idx
                var subW = 0
                for (cOffset in word.indices) {
                    val cw = charWidth(word[cOffset])
                    if (subW > 0 && subW + cw > request.maxWidthPx) {
                        lines.add(subStart until (idx + cOffset))
                        subStart = idx + cOffset
                        subW = cw
                    } else {
                        subW += cw
                    }
                }
                curStart = subStart
                curW = subW
            } else {
                curW += spaceW + wordW
            }
            idx += word.length + (if (wIdx < words.lastIndex) 1 else 0)
        }
        if (curStart < raw.length || lines.isEmpty()) {
            lines.add(curStart until raw.length.coerceAtLeast(curStart + 1))
        }
        return FixedMeasuredParagraph(
            lineTops = IntArray(lines.size) { it * lineHeight },
            lineBottoms = IntArray(lines.size) { (it + 1) * lineHeight },
            lineStarts = IntArray(lines.size) { lines[it].first.coerceAtMost(raw.length) },
            lineEnds = IntArray(lines.size) { (lines[it].last + 1).coerceAtMost(raw.length) },
        )
    }
}

class DeterministicTestMeasurer(
    private val averageCharWidthFactor: Float = 0.54f,
) : ParagraphMeasurer {

    override fun measureIntrinsicWidthPx(text: RichText, style: BlockTextStyle): Int {
        val raw = text.plainText
        if (raw.isEmpty()) return 0
        val charWidthPx = (style.textSizePx * averageCharWidthFactor).coerceAtLeast(4f)
        var maxLineChars = 0
        var cur = 0
        for (ch in raw) {
            if (ch == '\n') {
                if (cur > maxLineChars) maxLineChars = cur
                cur = 0
            } else {
                cur++
            }
        }
        if (cur > maxLineChars) maxLineChars = cur
        return ceil(maxLineChars * charWidthPx).toInt().coerceAtLeast(0)
    }

    override fun measure(request: MeasureRequest): MeasuredParagraph {
        val text = request.text.plainText
        val charWidthPx = (request.style.textSizePx * averageCharWidthFactor).coerceAtLeast(4f)
        val maxCharsPerLine = (request.maxWidthPx / charWidthPx).toInt().coerceAtLeast(6)
        val lineHeightPx = ceil(request.style.textSizePx * request.style.lineHeightMultiplier)
            .toInt()
            .coerceAtLeast(10)

        val lineRanges = ArrayList<IntRange>()
        if (text.isEmpty()) {
            lineRanges.add(0..0)
        } else {
            var pos = 0
            val len = text.length
            while (pos < len) {
                val nl = text.indexOf('\n', startIndex = pos)
                val hardLimit = minOf(len, pos + maxCharsPerLine)
                if (nl in pos until hardLimit) {
                    lineRanges.add(pos..(nl + 1))
                    pos = nl + 1
                    continue
                }
                if (hardLimit >= len) {
                    lineRanges.add(pos..len)
                    break
                }
                var breakAt = -1
                if (!request.style.isCodeBlock) {
                    for (k in hardLimit downTo (pos + 1)) {
                        if (text[k - 1] == ' ') {
                            breakAt = k
                            break
                        }
                    }
                }
                val end = if (breakAt > pos) breakAt else hardLimit
                lineRanges.add(pos..end)
                pos = end
            }
            if (lineRanges.isEmpty()) {
                lineRanges.add(0..len)
            }
        }

        return DeterministicMeasuredParagraph(
            ranges = lineRanges,
            lineHeightPx = lineHeightPx,
        )
    }

    private class DeterministicMeasuredParagraph(
        private val ranges: List<IntRange>,
        private val lineHeightPx: Int,
    ) : MeasuredParagraph {
        override val lineCount: Int = ranges.size
        override val totalHeightPx: Int = ranges.size * lineHeightPx
        override val renderHandle: Any? = null

        override fun getLineTop(line: Int): Int = line * lineHeightPx
        override fun getLineBottom(line: Int): Int = (line + 1) * lineHeightPx
        override fun getLineCharStart(line: Int): Int = ranges[line].first
        override fun getLineCharEnd(line: Int): Int = ranges[line].last
    }
}

