package com.epod.reader.engine

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Typeface
import android.text.Layout
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.StaticLayout
import android.text.TextPaint
import android.text.style.StyleSpan
import android.text.style.TypefaceSpan
import android.text.style.UnderlineSpan
import androidx.annotation.FontRes
import androidx.core.content.res.ResourcesCompat
import com.epod.reader.R

class AndroidStaticLayoutMeasurer(
    context: Context? = null,
) : ParagraphMeasurer {

    private val appContext = context?.applicationContext
    private val typefaceCache = HashMap<Pair<ReaderFontFamily, Int>, Typeface>()

    private data class PaintKey(
        val family: ReaderFontFamily,
        val styleFlags: Int,
        val textSizeBits: Int,
    )

    override fun forLayoutPass(): ParagraphMeasurer {
        val passPaintPool = HashMap<PaintKey, TextPaint>()
        return object : ParagraphMeasurer {
            override fun measure(request: MeasureRequest): MeasuredParagraph =
                measureInternal(request, passPaintPool)
        }
    }

    override fun measure(request: MeasureRequest): MeasuredParagraph =
        measureInternal(request, paintPool = null)

    private fun measureInternal(
        request: MeasureRequest,
        paintPool: MutableMap<PaintKey, TextPaint>?,
    ): MeasuredParagraph {
        val width = request.maxWidthPx.coerceAtLeast(32)
        val baseStyle = when {
            request.style.bold && request.style.italic -> Typeface.BOLD_ITALIC
            request.style.bold -> Typeface.BOLD
            request.style.italic -> Typeface.ITALIC
            else -> Typeface.NORMAL
        }
        val effectiveFamily = if (request.style.isCodeBlock) {
            ReaderFontFamily.MONO
        } else {
            request.style.fontFamily
        }

        val paint = if (paintPool != null) {
            val key = PaintKey(
                family = effectiveFamily,
                styleFlags = baseStyle,
                textSizeBits = request.style.textSizePx.toRawBits(),
            )
            paintPool.getOrPut(key) {
                createTextPaint(effectiveFamily, baseStyle, request.style.textSizePx)
            }
        } else {
            createTextPaint(effectiveFamily, baseStyle, request.style.textSizePx)
        }

        val spannable = buildSpannable(request.text)
        val justify = request.style.justify && !request.style.isCodeBlock

        val layout = StaticLayout.Builder
            .obtain(spannable, 0, spannable.length, paint, width)
            .setAlignment(Layout.Alignment.ALIGN_NORMAL)
            .setLineSpacing(0f, request.style.lineHeightMultiplier)
            .setIncludePad(true)
            .setBreakStrategy(
                if (request.style.isCodeBlock) {
                    Layout.BREAK_STRATEGY_SIMPLE
                } else {
                    Layout.BREAK_STRATEGY_HIGH_QUALITY
                },
            )
            .setJustificationMode(
                if (justify) {
                    Layout.JUSTIFICATION_MODE_INTER_WORD
                } else {
                    Layout.JUSTIFICATION_MODE_NONE
                },
            )
            .setHyphenationFrequency(
                if (justify) {
                    Layout.HYPHENATION_FREQUENCY_NORMAL
                } else {
                    Layout.HYPHENATION_FREQUENCY_NONE
                },
            )
            .build()

        return StaticLayoutParagraph(layout)
    }

    private fun createTextPaint(
        family: ReaderFontFamily,
        baseStyle: Int,
        textSizePx: Float,
    ): TextPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
        isSubpixelText = false
        textSize = textSizePx
        typeface = resolveTypeface(family, baseStyle)
    }

    @Synchronized
    private fun resolveTypeface(family: ReaderFontFamily, style: Int): Typeface {
        val key = family to style
        typefaceCache[key]?.let { return it }

        val loaded = appContext?.let { ctx ->
            val resId = fontResIdFor(family, style)
            runCatching { ResourcesCompat.getFont(ctx, resId) }.getOrNull()
        }

        val fallbackBase = when (family) {
            ReaderFontFamily.SERIF -> Typeface.SERIF
            ReaderFontFamily.SANS -> Typeface.SANS_SERIF
            ReaderFontFamily.MONO -> Typeface.MONOSPACE
        }
        val resolved = if (loaded != null) {
            if (family == ReaderFontFamily.SANS && style != Typeface.NORMAL) {
                Typeface.create(loaded, style)
            } else {
                loaded
            }
        } else {
            Typeface.create(fallbackBase, style)
        }
        typefaceCache[key] = resolved
        return resolved
    }

    @FontRes
    private fun fontResIdFor(family: ReaderFontFamily, style: Int): Int = when (family) {
        ReaderFontFamily.SERIF -> when (style) {
            Typeface.BOLD -> R.font.reader_serif_bold
            Typeface.ITALIC -> R.font.reader_serif_italic
            Typeface.BOLD_ITALIC -> R.font.reader_serif_bold_italic
            else -> R.font.reader_serif_regular
        }

        ReaderFontFamily.SANS -> R.font.reader_sans_regular

        ReaderFontFamily.MONO -> when (style) {
            Typeface.BOLD -> R.font.reader_mono_bold
            Typeface.ITALIC -> R.font.reader_mono_italic
            Typeface.BOLD_ITALIC -> R.font.reader_mono_bold_italic
            else -> R.font.reader_mono_regular
        }
    }

    private fun buildSpannable(rich: RichText): SpannableStringBuilder {
        val ssb = SpannableStringBuilder(rich.plainText)
        val len = ssb.length
        for (span in rich.spans) {
            val s = span.start.coerceIn(0, len)
            val e = span.end.coerceIn(0, len)
            if (e <= s) continue
            val androidSpan: Any = when (span.style) {
                InlineStyle.BOLD -> StyleSpan(Typeface.BOLD)
                InlineStyle.ITALIC -> StyleSpan(Typeface.ITALIC)
                InlineStyle.UNDERLINE -> UnderlineSpan()
                InlineStyle.CODE -> TypefaceSpan("monospace")
            }
            ssb.setSpan(androidSpan, s, e, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        }
        return ssb
    }

    private class StaticLayoutParagraph(
        private val layout: StaticLayout,
    ) : MeasuredParagraph {
        override val lineCount: Int
            get() = layout.lineCount.coerceAtLeast(1)
        override val totalHeightPx: Int
            get() = layout.height
        override val renderHandle: Any
            get() = layout

        override fun getLineTop(line: Int): Int = layout.getLineTop(line)
        override fun getLineBottom(line: Int): Int = layout.getLineBottom(line)
        override fun getLineCharStart(line: Int): Int = layout.getLineStart(line)
        override fun getLineCharEnd(line: Int): Int = layout.getLineEnd(line)
    }

    companion object {
        fun drawTextSlice(
            canvas: Canvas,
            slice: PageSlice.TextSlice,
            textColorArgb: Int,
        ) {
            val staticLayout = slice.measuredParagraph.renderHandle as? StaticLayout ?: return
            staticLayout.paint.color = textColorArgb

            if (slice.quoteBarWidthPx > 0) {
                val barPaint = staticLayout.paint
                canvas.drawRect(
                    slice.quoteBarX.toFloat(),
                    slice.yPx.toFloat(),
                    (slice.quoteBarX + slice.quoteBarWidthPx).toFloat(),
                    (slice.yPx + slice.heightPx).toFloat(),
                    barPaint,
                )
            }

            if (!slice.listPrefix.isNullOrEmpty()) {
                val baselineOffset = staticLayout.getLineBaseline(slice.firstLine) -
                    staticLayout.getLineTop(slice.firstLine)
                canvas.drawText(
                    slice.listPrefix,
                    slice.listPrefixX.toFloat(),
                    (slice.yPx + baselineOffset).toFloat(),
                    staticLayout.paint,
                )
            }

            val sliceTop = slice.measuredParagraph.getLineTop(slice.firstLine)
            canvas.save()
            canvas.clipRect(
                slice.xPx,
                slice.yPx,
                slice.xPx + slice.widthPx,
                slice.yPx + slice.heightPx,
            )
            canvas.translate(slice.xPx.toFloat(), (slice.yPx - sliceTop).toFloat())
            staticLayout.draw(canvas)
            canvas.restore()
        }
    }
}
