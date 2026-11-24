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
import android.text.style.MetricAffectingSpan
import android.text.style.UnderlineSpan
import com.epod.eink.ui.font.EInkFontCatalog
import com.epod.eink.ui.font.EInkFontCategory
import com.epod.eink.ui.font.EInkFontFamily
import com.epod.eink.ui.font.EInkFontWeight

class AndroidStaticLayoutMeasurer(
    context: Context? = null,
    private val userFontsProvider: () -> List<EInkFontFamily> = { emptyList() },
) : ParagraphMeasurer {

    private val appContext = context?.applicationContext
    private val typefaceCache = HashMap<TypefaceKey, Typeface?>()
    private var lastSeenGeneration: Long = 0L

    private data class TypefaceKey(
        val fontId: String,
        val fontWeight: EInkFontWeight,
        val styleFlags: Int,
        val customFontGeneration: Long,
    )

    private data class PaintKey(
        val fontId: String,
        val fontWeight: EInkFontWeight,
        val styleFlags: Int,
        val textSizeBits: Int,
        val customFontGeneration: Long,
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

        val userFonts = userFontsProvider()
        val baseResolvedFont = EInkFontCatalog.resolveOrFallback(
            fontId = request.style.fontId,
            userFonts = userFonts,
            fallbackId = request.style.fontFamily.defaultFontId,
        )
        val (effectiveFontId, effectiveWeight) = if (request.style.isCodeBlock) {
            if (baseResolvedFont.category == EInkFontCategory.MONO) {
                baseResolvedFont.id to request.style.fontWeight
            } else {
                EInkFontCatalog.DEFAULT_READING_MONO_ID to EInkFontWeight.REGULAR
            }
        } else {
            baseResolvedFont.id to request.style.fontWeight
        }
        val generation = request.style.customFontGeneration

        val paint = if (paintPool != null) {
            val key = PaintKey(
                fontId = effectiveFontId,
                fontWeight = effectiveWeight,
                styleFlags = baseStyle,
                textSizeBits = request.style.textSizePx.toRawBits(),
                customFontGeneration = generation,
            )
            paintPool.getOrPut(key) {
                createTextPaint(effectiveFontId, effectiveWeight, baseStyle, request.style.textSizePx, generation)
            }
        } else {
            createTextPaint(effectiveFontId, effectiveWeight, baseStyle, request.style.textSizePx, generation)
        }

        val (codeFontId, codeFontWeight) = if (baseResolvedFont.category == EInkFontCategory.MONO) {
            baseResolvedFont.id to request.style.fontWeight
        } else {
            EInkFontCatalog.DEFAULT_READING_MONO_ID to EInkFontWeight.REGULAR
        }

        val spannable = buildSpannable(
            rich = request.text,
            baseFontId = effectiveFontId,
            baseFontWeight = effectiveWeight,
            baseStyle = baseStyle,
            codeFontId = codeFontId,
            codeFontWeight = codeFontWeight,
            customFontGeneration = generation,
        )
        val justify = request.style.justify && !request.style.isCodeBlock && !request.style.centerAlign

        val layout = StaticLayout.Builder
            .obtain(spannable, 0, spannable.length, paint, width)
            .setAlignment(
                if (request.style.centerAlign) {
                    Layout.Alignment.ALIGN_CENTER
                } else {
                    Layout.Alignment.ALIGN_NORMAL
                },
            )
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
        fontId: String,
        fontWeight: EInkFontWeight,
        baseStyle: Int,
        textSizePx: Float,
        customFontGeneration: Long,
    ): TextPaint = TextPaint(
        Paint.ANTI_ALIAS_FLAG or Paint.SUBPIXEL_TEXT_FLAG or Paint.LINEAR_TEXT_FLAG,
    ).apply {
        hinting = Paint.HINTING_OFF
        isElegantTextHeight = false
        fontFeatureSettings = "kern, liga"
        textSize = textSizePx
        typeface = resolveTypefaceOrNull(fontId, fontWeight, baseStyle, customFontGeneration)
    }

    @Synchronized
    internal fun resolveTypefaceOrNull(
        fontId: String,
        fontWeight: EInkFontWeight,
        style: Int,
        customFontGeneration: Long = 0L,
    ): Typeface? {
        if (customFontGeneration != lastSeenGeneration) {
            typefaceCache.clear()
            lastSeenGeneration = customFontGeneration
        }
        val key = TypefaceKey(
            fontId = fontId,
            fontWeight = fontWeight,
            styleFlags = style,
            customFontGeneration = customFontGeneration,
        )
        if (typefaceCache.containsKey(key)) {
            return typefaceCache[key]
        }

        val family = EInkFontCatalog.resolveOrFallback(
            fontId = fontId,
            userFonts = userFontsProvider(),
            fallbackId = EInkFontCatalog.DEFAULT_READING_FONT_ID,
        )
        val resolved = family.resolveAndroidTypefaceOrNull(
            context = appContext,
            preferredWeight = fontWeight,
            styleFlags = style,
        )
        typefaceCache[key] = resolved
        return resolved
    }

    internal fun cachedTypefaceCountForTest(): Int = synchronized(this) { typefaceCache.size }

    private fun buildSpannable(
        rich: RichText,
        baseFontId: String,
        baseFontWeight: EInkFontWeight,
        baseStyle: Int,
        codeFontId: String,
        codeFontWeight: EInkFontWeight,
        customFontGeneration: Long,
    ): SpannableStringBuilder {
        val ssb = SpannableStringBuilder(rich.plainText)
        val len = ssb.length
        for (span in rich.spans) {
            val s = span.start.coerceIn(0, len)
            val e = span.end.coerceIn(0, len)
            if (e <= s) continue
            when (span.style) {
                InlineStyle.UNDERLINE -> {
                    ssb.setSpan(UnderlineSpan(), s, e, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                }

                InlineStyle.CODE -> {
                    val monoTf = resolveTypefaceOrNull(
                        fontId = codeFontId,
                        fontWeight = codeFontWeight,
                        style = Typeface.NORMAL,
                        customFontGeneration = customFontGeneration,
                    )
                    ssb.setSpan(
                        ResolvedTypefaceSpan(monoTf, overrideFamily = true),
                        s,
                        e,
                        Spanned.SPAN_EXCLUSIVE_EXCLUSIVE,
                    )
                }

                InlineStyle.BOLD -> {
                    ssb.setSpan(
                        InlineWeightStyleSpan(
                            styleFlag = Typeface.BOLD,
                            baseFontId = baseFontId,
                            baseFontWeight = baseFontWeight,
                            baseStyle = baseStyle,
                            customFontGeneration = customFontGeneration,
                            resolver = ::resolveTypefaceOrNull,
                        ),
                        s,
                        e,
                        Spanned.SPAN_EXCLUSIVE_EXCLUSIVE,
                    )
                }

                InlineStyle.ITALIC -> {
                    ssb.setSpan(
                        InlineWeightStyleSpan(
                            styleFlag = Typeface.ITALIC,
                            baseFontId = baseFontId,
                            baseFontWeight = baseFontWeight,
                            baseStyle = baseStyle,
                            customFontGeneration = customFontGeneration,
                            resolver = ::resolveTypefaceOrNull,
                        ),
                        s,
                        e,
                        Spanned.SPAN_EXCLUSIVE_EXCLUSIVE,
                    )
                }
            }
        }
        for (link in rich.links) {
            val s = link.start.coerceIn(0, len)
            val e = link.end.coerceIn(0, len)
            if (e <= s) continue
            ssb.setSpan(UnderlineSpan(), s, e, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        }
        return ssb
    }

    private class ResolvedTypefaceSpan(
        private val typeface: Typeface?,
        private val overrideFamily: Boolean = false,
    ) : MetricAffectingSpan() {
        override fun updateDrawState(tp: TextPaint) = applyTypeface(tp)
        override fun updateMeasureState(tp: TextPaint) = applyTypeface(tp)
        private fun applyTypeface(tp: TextPaint) {
            if (typeface != null && (overrideFamily || tp.typeface == null)) {
                tp.typeface = typeface
            }
        }
    }

    private class InlineWeightStyleSpan(
        private val styleFlag: Int,
        private val baseFontId: String,
        private val baseFontWeight: EInkFontWeight,
        private val baseStyle: Int,
        private val customFontGeneration: Long,
        private val resolver: (String, EInkFontWeight, Int, Long) -> Typeface?,
    ) : MetricAffectingSpan() {
        override fun updateDrawState(tp: TextPaint) = applyStyle(tp)
        override fun updateMeasureState(tp: TextPaint) = applyStyle(tp)

        private fun applyStyle(tp: TextPaint) {
            val existingFlags = tp.typeface?.style ?: baseStyle
            val combinedFlags = (baseStyle or existingFlags or styleFlag) and Typeface.BOLD_ITALIC
            resolver(baseFontId, baseFontWeight, combinedFlags, customFontGeneration)?.let {
                tp.typeface = it
            }
        }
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

        fun findLinkUrlAt(
            slice: PageSlice.TextSlice,
            tapX: Float,
            tapY: Float,
        ): String? {
            if (tapX < slice.xPx || tapX > slice.xPx + slice.widthPx ||
                tapY < slice.yPx || tapY > slice.yPx + slice.heightPx
            ) {
                return null
            }
            if (slice.blockLinkUrl != null) return slice.blockLinkUrl
            if (slice.links.isEmpty()) return null
            val staticLayout = slice.measuredParagraph.renderHandle as? StaticLayout ?: return null
            val layoutX = tapX - slice.xPx
            val layoutY = (tapY - slice.yPx) + slice.measuredParagraph.getLineTop(slice.firstLine)
            val line = staticLayout.getLineForVertical(layoutY.toInt())
            if (line !in slice.firstLine..slice.lastLine) return null
            if (layoutX < staticLayout.getLineLeft(line) || layoutX > staticLayout.getLineRight(line)) {
                return null
            }
            val lineStart = staticLayout.getLineStart(line)
            val lineEnd = staticLayout.getLineEnd(line)
            val offset = staticLayout.getOffsetForHorizontal(line, layoutX)
            val textLen = staticLayout.text.length
            return matchLinkUrlAtOffset(
                links = slice.links,
                lineStart = lineStart,
                lineEnd = lineEnd,
                offset = offset,
                layoutX = layoutX,
            ) { charIdx ->
                val safeIdx = charIdx.coerceIn(0, textLen)
                if (safeIdx >= lineEnd && staticLayout.getLineForOffset(safeIdx) != line) {
                    staticLayout.getLineRight(line)
                } else {
                    staticLayout.getPrimaryHorizontal(safeIdx)
                }
            }
        }

        internal fun matchLinkUrlAtOffset(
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
}
