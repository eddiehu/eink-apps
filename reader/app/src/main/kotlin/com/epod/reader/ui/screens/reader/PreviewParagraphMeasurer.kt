package com.epod.reader.ui.screens

import com.epod.reader.engine.model.BlockTextStyle
import com.epod.reader.engine.model.MeasureRequest
import com.epod.reader.engine.model.MeasuredParagraph
import com.epod.reader.engine.model.ParagraphMeasurer
import com.epod.reader.engine.model.RichText
import kotlin.math.roundToInt

private const val DEFAULT_PREVIEW_LINE_PX = 18

private class PreviewMeasuredParagraph(
    private val textLength: Int,
    lineCountValue: Int = 1,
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

internal class PreviewParagraphMeasurer(
    density: Float,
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
        return PreviewMeasuredParagraph(
            textLength = text.length,
            lineCountValue = rawLines.coerceAtLeast(1),
            lineHeightPx = lineHeightPx,
        )
    }

    override fun measureIntrinsicWidthPx(
        text: RichText,
        style: BlockTextStyle,
    ): Int = (text.plainText.length * charWidthPx).roundToInt().coerceAtLeast(8)
}
