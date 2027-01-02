package com.epod.reader.ui.components

import com.epod.reader.engine.layout.AndroidStaticLayoutMeasurer
import com.epod.reader.engine.model.MeasuredParagraph

internal class NoOpMeasuredParagraph(
    override val totalHeightPx: Int = 40,
    override val lineCount: Int = 1,
) : MeasuredParagraph {
    override val renderHandle: Any? = null
    override fun getLineTop(line: Int): Int = 0
    override fun getLineBottom(line: Int): Int = totalHeightPx
    override fun getLineCharStart(line: Int): Int = 0
    override fun getLineCharEnd(line: Int): Int = 20
}


internal fun fakeSingleLineLayout(text: String, charWidthPx: Float = 10f): Pair<AndroidStaticLayoutMeasurer.LinkHitLayout, MeasuredParagraph> {
    val hitLayout = object : AndroidStaticLayoutMeasurer.LinkHitLayout {
        override val textLength: Int = text.length
        override fun getLineForVertical(vertical: Int): Int = 0
        override fun getLineTop(line: Int): Int = 0
        override fun getLineBottom(line: Int): Int = 24
        override fun getLineLeft(line: Int): Float = 0f
        override fun getLineRight(line: Int): Float = text.length * charWidthPx
        override fun getLineStart(line: Int): Int = 0
        override fun getLineEnd(line: Int): Int = text.length
        override fun charAt(index: Int): Char = text[index]
        override fun getLineForOffset(offset: Int): Int = 0
        override fun getParagraphDirection(line: Int): Int = 1
        override fun getPrimaryHorizontal(offset: Int): Float = offset * charWidthPx
    }
    val mp = object : MeasuredParagraph {
        override val lineCount: Int = 1
        override val totalHeightPx: Int = 24
        override val renderHandle: Any = hitLayout
        override fun getLineTop(line: Int): Int = 0
        override fun getLineBottom(line: Int): Int = 24
        override fun getLineCharStart(line: Int): Int = 0
        override fun getLineCharEnd(line: Int): Int = text.length
    }
    return hitLayout to mp
}

