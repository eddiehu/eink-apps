package com.epod.reader.engine.layout

import android.graphics.Typeface
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.TextPaint
import android.text.style.MetricAffectingSpan
import android.text.style.StrikethroughSpan
import android.text.style.SubscriptSpan
import android.text.style.SuperscriptSpan
import android.text.style.UnderlineSpan
import com.epod.eink.ui.font.EInkFontFamily
import com.epod.eink.ui.font.EInkFontWeight
import java.util.Locale
import com.epod.reader.engine.html.HtmlFootnoteExtractor
import com.epod.reader.engine.model.InlineStyle
import com.epod.reader.engine.model.RichText

internal class InlineWeightStyleSpan(
    private val styleFlag: Int,
    private val baseStyle: Int,
    private val boldTypeface: Typeface?,
    private val italicTypeface: Typeface?,
    private val boldItalicTypeface: Typeface?,
) : MetricAffectingSpan() {
    override fun updateDrawState(tp: TextPaint) = applyStyle(tp)
    override fun updateMeasureState(tp: TextPaint) = applyStyle(tp)

    private fun applyStyle(tp: TextPaint) {
        val existingFlags = tp.typeface?.style ?: baseStyle
        selectTypefaceFor(
            baseStyle = baseStyle,
            existingStyleFlags = existingFlags,
            styleFlag = styleFlag,
            boldTypeface = boldTypeface,
            italicTypeface = italicTypeface,
            boldItalicTypeface = boldItalicTypeface,
        )?.let { tp.typeface = it }
    }

    companion object {
        internal fun mergeStyleFlags(
            baseStyle: Int,
            existingStyleFlags: Int,
            styleFlag: Int,
        ): Int = (baseStyle or existingStyleFlags or styleFlag) and Typeface.BOLD_ITALIC

        internal fun selectTypefaceFor(
            baseStyle: Int,
            existingStyleFlags: Int,
            styleFlag: Int,
            boldTypeface: Typeface?,
            italicTypeface: Typeface?,
            boldItalicTypeface: Typeface?,
        ): Typeface? = when (mergeStyleFlags(baseStyle, existingStyleFlags, styleFlag)) {
            Typeface.BOLD -> boldTypeface
            Typeface.ITALIC -> italicTypeface
            Typeface.BOLD_ITALIC -> boldItalicTypeface
                ?: if (styleFlag == Typeface.BOLD) boldTypeface else italicTypeface
            else -> null
        }
    }
}

internal object StaticLayoutSpannableBuilder {
    internal fun transformCharSameLength(ch: Char, toUpper: Boolean): Char {
        val converted = if (toUpper) {
            ch.toString().uppercase(Locale.US)
        } else {
            ch.toString().lowercase(Locale.US)
        }
        return if (converted.length == 1) converted[0] else ch
    }

    internal fun transformDisplayText(
        rich: RichText,
        applyPublisherTextTransform: Boolean,
    ): Pair<String, List<IntRange>> {
        val raw = rich.plainText
        val hasTransformSpan = rich.spans.any {
            it.style == InlineStyle.UPPERCASE ||
                it.style == InlineStyle.LOWERCASE ||
                it.style == InlineStyle.CAPITALIZE ||
                it.style == InlineStyle.SMALL_CAPS
        }
        if (!hasTransformSpan || raw.isEmpty()) {
            return raw to emptyList()
        }
        val chars = raw.toCharArray()
        val smallCapsLowercased = BooleanArray(chars.size)
        for (span in rich.spans) {
            if (span.fromCss && !applyPublisherTextTransform) continue
            val s = span.start.coerceIn(0, chars.size)
            val e = span.end.coerceIn(0, chars.size)
            if (e <= s) continue
            when (span.style) {
                InlineStyle.UPPERCASE -> {
                    for (i in s until e) {
                        chars[i] = transformCharSameLength(chars[i], toUpper = true)
                        smallCapsLowercased[i] = false
                    }
                }
                InlineStyle.LOWERCASE -> {
                    for (i in s until e) {
                        chars[i] = transformCharSameLength(chars[i], toUpper = false)
                        smallCapsLowercased[i] = false
                    }
                }
                InlineStyle.CAPITALIZE -> {
                    var atWordStart = (s == 0) || !chars[s - 1].isLetterOrDigit()
                    for (i in s until e) {
                        val ch = chars[i]
                        if (ch.isLetter()) {
                            if (atWordStart) {
                                chars[i] = transformCharSameLength(ch, toUpper = true)
                            }
                            smallCapsLowercased[i] = false
                            atWordStart = false
                        } else if (ch.isDigit()) {
                            atWordStart = false
                        } else {
                            atWordStart = true
                        }
                    }
                }
                InlineStyle.SMALL_CAPS -> {
                    for (i in s until e) {
                        val ch = chars[i]
                        if (ch.isLowerCase()) {
                            val upper = transformCharSameLength(ch, toUpper = true)
                            if (upper != ch) {
                                chars[i] = upper
                                smallCapsLowercased[i] = true
                            }
                        }
                    }
                }
                else -> Unit
            }
        }
        val ranges = ArrayList<IntRange>()
        var runStart = -1
        for (i in smallCapsLowercased.indices) {
            if (smallCapsLowercased[i]) {
                if (runStart < 0) runStart = i
            } else if (runStart >= 0) {
                ranges.add(runStart until i)
                runStart = -1
            }
        }
        if (runStart >= 0) {
            ranges.add(runStart until smallCapsLowercased.size)
        }
        return String(chars) to ranges
    }

    internal fun buildSpannable(
        rich: RichText,
        baseFontId: String,
        baseFontWeight: EInkFontWeight,
        baseStyle: Int,
        codeFontId: String,
        codeFontWeight: EInkFontWeight,
        customFontGeneration: Long,
        firstLineIndentPx: Int = 0,
        hangingIndentPx: Int = 0,
        applyPublisherTextSizing: Boolean = false,
        applyPublisherTextTransform: Boolean = false,
        applyPublisherTextDecorations: Boolean = false,
        onSpanAdded: ((Any, Int, Int) -> Unit)? = null,
        userFontsOverride: List<EInkFontFamily>? = null,
        baseFontWidthPercent: Int? = null,
        codeFontWidthPercent: Int? = null,
        resolveTypeface: (
            fontId: String,
            fontWeight: EInkFontWeight,
            style: Int,
            customFontGeneration: Long,
            userFontsOverride: List<EInkFontFamily>?,
            fontWidthPercent: Int?,
        ) -> Typeface?,
    ): SpannableStringBuilder {
        val hasBold = rich.spans.any {
            it.style == InlineStyle.BOLD && (!it.fromCss || applyPublisherTextDecorations)
        }
        val hasItalic = rich.spans.any {
            it.style == InlineStyle.ITALIC && (!it.fromCss || applyPublisherTextDecorations)
        }
        val boldTf = if (hasBold) {
            resolveTypeface(
                baseFontId,
                baseFontWeight,
                (baseStyle or Typeface.BOLD) and Typeface.BOLD_ITALIC,
                customFontGeneration,
                userFontsOverride,
                baseFontWidthPercent,
            )
        } else {
            null
        }
        val italicTf = if (hasItalic) {
            resolveTypeface(
                baseFontId,
                baseFontWeight,
                (baseStyle or Typeface.ITALIC) and Typeface.BOLD_ITALIC,
                customFontGeneration,
                userFontsOverride,
                baseFontWidthPercent,
            )
        } else {
            null
        }
        val boldItalicTf = if (hasBold && hasItalic) {
            resolveTypeface(
                baseFontId,
                baseFontWeight,
                Typeface.BOLD_ITALIC,
                customFontGeneration,
                userFontsOverride,
                baseFontWidthPercent,
            )
        } else {
            null
        }

        val (displayText, smallCapsRanges) = transformDisplayText(
            rich = rich,
            applyPublisherTextTransform = applyPublisherTextTransform,
        )
        val ssb = SpannableStringBuilder(displayText)
        val len = displayText.length
        fun addSpan(span: Any, start: Int, end: Int) {
            ssb.setSpan(span, start, end, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            onSpanAdded?.invoke(span, start, end)
        }
        if ((firstLineIndentPx > 0 || hangingIndentPx > 0) && len > 0) {
            addSpan(
                ReaderLeadingMarginSpan(
                    firstLinePx = firstLineIndentPx.coerceAtLeast(0),
                    restLinesPx = hangingIndentPx.coerceAtLeast(0),
                ),
                0,
                len,
            )
        }
        if (applyPublisherTextSizing) {
            for (range in smallCapsRanges) {
                val rs = range.first.coerceIn(0, len)
                val re = (range.last + 1).coerceIn(0, len)
                if (re > rs) {
                    addSpan(ScaledTextSizeSpan(AndroidStaticLayoutMeasurer.SMALL_CAPS_SCALE), rs, re)
                }
            }
        }
        val pillRanges = rich.footnotes
            .asSequence()
            .filter { it.label.length <= HtmlFootnoteExtractor.MAX_PILL_LABEL_CHARS && it.end > it.start }
            .map { it.start.coerceIn(0, len) until it.end.coerceIn(0, len) }
            .filter { !it.isEmpty() }
            .sortedWith(compareBy<IntRange> { it.first }.thenBy { it.last })
            .toList()

        fun forEachRangeOutsidePills(start: Int, end: Int, onSegment: (Int, Int) -> Unit) {
            if (end <= start) return
            if (pillRanges.isEmpty()) {
                onSegment(start, end)
                return
            }
            var cursor = start
            for (pill in pillRanges) {
                val pStart = pill.first
                val pEnd = pill.last + 1
                if (pEnd <= cursor) continue
                if (pStart >= end) break
                if (pStart > cursor) {
                    onSegment(cursor, pStart)
                }
                if (pEnd > cursor) {
                    cursor = pEnd
                }
                if (cursor >= end) break
            }
            if (cursor < end) {
                onSegment(cursor, end)
            }
        }

        for (span in rich.spans) {
            val s = span.start.coerceIn(0, len)
            val e = span.end.coerceIn(0, len)
            if (e <= s) continue
            when (span.style) {
                InlineStyle.UNDERLINE -> {
                    if (span.fromCss && !applyPublisherTextDecorations) continue
                    forEachRangeOutsidePills(s, e) { segStart, segEnd ->
                        addSpan(UnderlineSpan(), segStart, segEnd)
                    }
                }

                InlineStyle.STRIKETHROUGH -> {
                    if (span.fromCss && !applyPublisherTextDecorations) continue
                    addSpan(StrikethroughSpan(), s, e)
                }

                InlineStyle.CODE -> {
                    val monoTf = resolveTypeface(
                        codeFontId,
                        codeFontWeight,
                        Typeface.NORMAL,
                        customFontGeneration,
                        userFontsOverride,
                        codeFontWidthPercent,
                    )
                    addSpan(ResolvedTypefaceSpan(monoTf, overrideFamily = true), s, e)
                }

                InlineStyle.BOLD -> {
                    if (span.fromCss && !applyPublisherTextDecorations) continue
                    addSpan(
                        InlineWeightStyleSpan(
                            styleFlag = Typeface.BOLD,
                            baseStyle = baseStyle,
                            boldTypeface = boldTf,
                            italicTypeface = italicTf,
                            boldItalicTypeface = boldItalicTf,
                        ),
                        s,
                        e,
                    )
                }

                InlineStyle.ITALIC -> {
                    if (span.fromCss && !applyPublisherTextDecorations) continue
                    addSpan(
                        InlineWeightStyleSpan(
                            styleFlag = Typeface.ITALIC,
                            baseStyle = baseStyle,
                            boldTypeface = boldTf,
                            italicTypeface = italicTf,
                            boldItalicTypeface = boldItalicTf,
                        ),
                        s,
                        e,
                    )
                }

                InlineStyle.FONT_SIZE -> {
                    if (span.fromCss && !applyPublisherTextSizing) continue
                    val clampedScale = span.sizeScale.takeIf { it.isFinite() && it > 0f }
                        ?.coerceIn(0.65f, 1.65f)
                        ?: continue
                    forEachRangeOutsidePills(s, e) { segStart, segEnd ->
                        addSpan(ScaledTextSizeSpan(clampedScale), segStart, segEnd)
                    }
                }

                InlineStyle.SUPERSCRIPT -> {
                    forEachRangeOutsidePills(s, e) { segStart, segEnd ->
                        addSpan(SuperscriptSpan(), segStart, segEnd)
                        addSpan(ScaledTextSizeSpan(AndroidStaticLayoutMeasurer.SUP_SUB_SCALE), segStart, segEnd)
                    }
                }

                InlineStyle.SUBSCRIPT -> {
                    forEachRangeOutsidePills(s, e) { segStart, segEnd ->
                        addSpan(SubscriptSpan(), segStart, segEnd)
                        addSpan(ScaledTextSizeSpan(AndroidStaticLayoutMeasurer.SUP_SUB_SCALE), segStart, segEnd)
                    }
                }

                InlineStyle.UPPERCASE,
                InlineStyle.LOWERCASE,
                InlineStyle.CAPITALIZE,
                InlineStyle.SMALL_CAPS,
                -> Unit
            }
        }
        for (link in rich.links) {
            val s = link.start.coerceIn(0, len)
            val e = link.end.coerceIn(0, len)
            if (e <= s) continue
            addSpan(UnderlineSpan(), s, e)
            addSpan(LinkAccentSpan(), s, e)
        }
        for (fn in rich.footnotes) {
            val s = fn.start.coerceIn(0, len)
            val e = fn.end.coerceIn(0, len)
            if (e <= s) continue
            if (fn.label.length <= HtmlFootnoteExtractor.MAX_PILL_LABEL_CHARS) {
                addSpan(FootnotePillSpan(fn.label), s, e)
            } else {
                addSpan(UnderlineSpan(), s, e)
                addSpan(LinkAccentSpan(), s, e)
            }
        }
        for (bl in rich.backlinks) {
            val s = bl.start.coerceIn(0, len)
            val e = bl.end.coerceIn(0, len)
            if (e <= s) continue
            addSpan(UnderlineSpan(), s, e)
            addSpan(LinkAccentSpan(), s, e)
        }
        return ssb
    }
}
