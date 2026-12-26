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
import android.text.style.StrikethroughSpan
import android.text.style.SubscriptSpan
import android.text.style.SuperscriptSpan
import android.text.style.UnderlineSpan
import com.epod.eink.ui.font.EInkFontCatalog
import com.epod.eink.ui.font.EInkFontCategory
import com.epod.eink.ui.font.EInkFontFamily
import com.epod.eink.ui.font.EInkFontWeight
import java.util.Locale
import kotlin.math.roundToInt

class AndroidStaticLayoutMeasurer internal constructor(
    context: Context? = null,
    private val userFontsProvider: () -> List<EInkFontFamily> = { emptyList() },
    private val typefaceLoader: (EInkFontFamily, EInkFontWeight, Int?, Int) -> Typeface?,
) : ParagraphMeasurer {

    constructor(
        context: Context? = null,
        userFontsProvider: () -> List<EInkFontFamily> = { emptyList() },
    ) : this(
        context = context,
        userFontsProvider = userFontsProvider,
        typefaceLoader = { family, weight, widthPercent, style ->
            family.resolveAndroidTypefaceOrNull(
                context = context?.applicationContext ?: context,
                preferredWeight = weight,
                styleFlags = style,
                preferredWidthPercent = widthPercent,
            )
        },
    )

    private val cacheLock = Any()
    private val typefaceCache = object : LinkedHashMap<TypefaceKey, Typeface?>(
        MAX_TYPEFACE_CACHE_ENTRIES + 1,
        0.75f,
        true,
    ) {
        override fun removeEldestEntry(
            eldest: MutableMap.MutableEntry<TypefaceKey, Typeface?>?,
        ): Boolean = size > MAX_TYPEFACE_CACHE_ENTRIES
    }
    private var newestGeneration: Long = 0L

    private data class TypefaceKey(
        val fontId: String,
        val fontWeight: EInkFontWeight,
        val fontWidthPercent: Int? = null,
        val styleFlags: Int,
        val isUserFont: Boolean,
        val customFontGeneration: Long,
    )

    internal data class PaintKey(
        val fontId: String,
        val fontWeight: EInkFontWeight,
        val fontWidthPercent: Int? = null,
        val styleFlags: Int,
        val textSizeBits: Int,
        val customFontGeneration: Long,
        val tabularFigures: Boolean = false,
    )

    internal data class ResolvedMeasurementStyle(
        val baseStyle: Int,
        val effectiveFontId: String,
        val effectiveWeight: EInkFontWeight,
        val effectiveWidthPercent: Int? = null,
        val codeFontId: String,
        val codeFontWeight: EInkFontWeight,
        val codeFontWidthPercent: Int? = null,
        val generation: Long,
    )

    override fun forLayoutPass(): ParagraphMeasurer {
        val passPaintPool = HashMap<PaintKey, TextPaint>()
        val passUserFonts = userFontsProvider()
        return object : ParagraphMeasurer {
            override fun measure(request: MeasureRequest): MeasuredParagraph =
                measureInternal(request, passPaintPool, passUserFonts)

            override fun measureIntrinsicWidthPx(text: RichText, style: BlockTextStyle): Int =
                measureIntrinsicWidthPxInternal(text, style, passPaintPool, passUserFonts)
        }
    }

    override fun measure(request: MeasureRequest): MeasuredParagraph =
        measureInternal(request, paintPool = null, userFontsOverride = null)

    override fun measureIntrinsicWidthPx(text: RichText, style: BlockTextStyle): Int =
        measureIntrinsicWidthPxInternal(text, style, paintPool = null, userFontsOverride = null)

    internal fun resolveMeasurementStyle(
        request: MeasureRequest,
        userFontsOverride: List<EInkFontFamily>? = null,
    ): ResolvedMeasurementStyle = resolveMeasurementStyle(
        style = request.style,
        userFontsOverride = userFontsOverride,
    )

    internal fun resolveMeasurementStyle(
        style: BlockTextStyle,
        userFontsOverride: List<EInkFontFamily>? = null,
    ): ResolvedMeasurementStyle {
        val baseStyle = when {
            style.bold && style.italic -> Typeface.BOLD_ITALIC
            style.bold -> Typeface.BOLD
            style.italic -> Typeface.ITALIC
            else -> Typeface.NORMAL
        }
        val userFonts = userFontsOverride ?: userFontsProvider()
        val baseResolvedFont = EInkFontCatalog.resolveOrFallback(
            fontId = style.fontId,
            userFonts = userFonts,
            fallbackId = style.fontFamily.defaultFontId,
        )
        val (effectiveFontId, effectiveWeight) = if (style.isCodeBlock) {
            if (baseResolvedFont.category == EInkFontCategory.MONO) {
                baseResolvedFont.id to style.fontWeight
            } else {
                EInkFontCatalog.DEFAULT_READING_MONO_ID to EInkFontWeight.REGULAR
            }
        } else {
            baseResolvedFont.id to style.fontWeight
        }
        val (codeFontId, codeFontWeight) = if (baseResolvedFont.category == EInkFontCategory.MONO) {
            baseResolvedFont.id to style.fontWeight
        } else {
            EInkFontCatalog.DEFAULT_READING_MONO_ID to EInkFontWeight.REGULAR
        }
        val effectiveWidthPercent = if (style.isCodeBlock) null else style.fontWidthPercent
        return ResolvedMeasurementStyle(
            baseStyle = baseStyle,
            effectiveFontId = effectiveFontId,
            effectiveWeight = effectiveWeight,
            effectiveWidthPercent = effectiveWidthPercent,
            codeFontId = codeFontId,
            codeFontWeight = codeFontWeight,
            codeFontWidthPercent = null,
            generation = style.customFontGeneration,
        )
    }

    internal fun obtainTextPaint(
        resolvedStyle: ResolvedMeasurementStyle,
        textSizePx: Float,
        paintPool: MutableMap<PaintKey, TextPaint>?,
        tabularFigures: Boolean = false,
        userFontsOverride: List<EInkFontFamily>? = null,
    ): TextPaint {
        if (paintPool == null) {
            return createTextPaint(
                fontId = resolvedStyle.effectiveFontId,
                fontWeight = resolvedStyle.effectiveWeight,
                fontWidthPercent = resolvedStyle.effectiveWidthPercent,
                baseStyle = resolvedStyle.baseStyle,
                textSizePx = textSizePx,
                customFontGeneration = resolvedStyle.generation,
                tabularFigures = tabularFigures,
                userFontsOverride = userFontsOverride,
            )
        }
        val key = PaintKey(
            fontId = resolvedStyle.effectiveFontId,
            fontWeight = resolvedStyle.effectiveWeight,
            fontWidthPercent = resolvedStyle.effectiveWidthPercent,
            styleFlags = resolvedStyle.baseStyle,
            textSizeBits = textSizePx.toRawBits(),
            customFontGeneration = resolvedStyle.generation,
            tabularFigures = tabularFigures,
        )
        return paintPool.getOrPut(key) {
            createTextPaint(
                fontId = resolvedStyle.effectiveFontId,
                fontWeight = resolvedStyle.effectiveWeight,
                fontWidthPercent = resolvedStyle.effectiveWidthPercent,
                baseStyle = resolvedStyle.baseStyle,
                textSizePx = textSizePx,
                customFontGeneration = resolvedStyle.generation,
                tabularFigures = tabularFigures,
                userFontsOverride = userFontsOverride,
            )
        }
    }

    private fun measureIntrinsicWidthPxInternal(
        text: RichText,
        style: BlockTextStyle,
        paintPool: MutableMap<PaintKey, TextPaint>?,
        userFontsOverride: List<EInkFontFamily>?,
    ): Int {
        if (text.plainText.isEmpty()) return 0
        val resolvedStyle = resolveMeasurementStyle(style = style, userFontsOverride = userFontsOverride)
        val paint = obtainTextPaint(
            resolvedStyle = resolvedStyle,
            textSizePx = style.textSizePx,
            paintPool = paintPool,
            tabularFigures = style.tabularFigures,
            userFontsOverride = userFontsOverride,
        )
        val spannable = buildSpannable(
            rich = text,
            baseFontId = resolvedStyle.effectiveFontId,
            baseFontWeight = resolvedStyle.effectiveWeight,
            baseStyle = resolvedStyle.baseStyle,
            codeFontId = resolvedStyle.codeFontId,
            codeFontWeight = resolvedStyle.codeFontWeight,
            customFontGeneration = resolvedStyle.generation,
            firstLineIndentPx = 0,
            hangingIndentPx = 0,
            applyPublisherTextSizing = style.applyPublisherTextSizing,
            applyPublisherTextTransform = style.applyPublisherTextTransform,
            applyPublisherTextDecorations = style.applyPublisherTextDecorations,
            userFontsOverride = userFontsOverride,
            baseFontWidthPercent = resolvedStyle.effectiveWidthPercent,
            codeFontWidthPercent = resolvedStyle.codeFontWidthPercent,
        )
        val len = spannable.length
        if (len == 0) return 0
        var maxW = 0
        var start = 0
        while (start < len) {
            val nl = spannable.indexOf('\n', startIndex = start)
            val end = if (nl < 0) len else nl
            if (end > start) {
                val lineW = kotlin.math.ceil(Layout.getDesiredWidth(spannable, start, end, paint).toDouble())
                    .toInt()
                    .coerceAtLeast(0)
                if (lineW > maxW) maxW = lineW
            }
            if (nl < 0) break
            start = nl + 1
        }
        return maxW
    }

    private fun measureInternal(
        request: MeasureRequest,
        paintPool: MutableMap<PaintKey, TextPaint>?,
        userFontsOverride: List<EInkFontFamily>? = null,
    ): MeasuredParagraph {
        val width = request.maxWidthPx.coerceAtLeast(32)
        val resolvedStyle = resolveMeasurementStyle(request, userFontsOverride = userFontsOverride)
        val paint = obtainTextPaint(
            resolvedStyle = resolvedStyle,
            textSizePx = request.style.textSizePx,
            paintPool = paintPool,
            tabularFigures = request.style.tabularFigures,
            userFontsOverride = userFontsOverride,
        )

        val spannable = buildSpannable(
            rich = request.text,
            baseFontId = resolvedStyle.effectiveFontId,
            baseFontWeight = resolvedStyle.effectiveWeight,
            baseStyle = resolvedStyle.baseStyle,
            codeFontId = resolvedStyle.codeFontId,
            codeFontWeight = resolvedStyle.codeFontWeight,
            customFontGeneration = resolvedStyle.generation,
            firstLineIndentPx = request.style.firstLineIndentPx,
            hangingIndentPx = request.style.hangingIndentPx,
            applyPublisherTextSizing = request.style.applyPublisherTextSizing,
            applyPublisherTextTransform = request.style.applyPublisherTextTransform,
            applyPublisherTextDecorations = request.style.applyPublisherTextDecorations,
            userFontsOverride = userFontsOverride,
            baseFontWidthPercent = resolvedStyle.effectiveWidthPercent,
            codeFontWidthPercent = resolvedStyle.codeFontWidthPercent,
        )
        val effectiveAlignment = request.style.alignment
        val justify = request.style.justify &&
            !request.style.isCodeBlock &&
            effectiveAlignment == BlockAlignment.NORMAL

        val layout = StaticLayout.Builder
            .obtain(spannable, 0, spannable.length, paint, width)
            .setAlignment(
                when (effectiveAlignment) {
                    BlockAlignment.CENTER -> Layout.Alignment.ALIGN_CENTER
                    BlockAlignment.OPPOSITE -> Layout.Alignment.ALIGN_OPPOSITE
                    BlockAlignment.NORMAL -> Layout.Alignment.ALIGN_NORMAL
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
                if (justify || request.style.enableHyphenation) {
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
        fontWidthPercent: Int? = null,
        baseStyle: Int,
        textSizePx: Float,
        customFontGeneration: Long,
        tabularFigures: Boolean = false,
        userFontsOverride: List<EInkFontFamily>? = null,
    ): TextPaint = TextPaint(
        Paint.ANTI_ALIAS_FLAG or Paint.SUBPIXEL_TEXT_FLAG or Paint.LINEAR_TEXT_FLAG,
    ).apply {
        hinting = Paint.HINTING_OFF
        isElegantTextHeight = false
        fontFeatureSettings = if (tabularFigures) "kern, liga, tnum" else "kern, liga"
        textSize = textSizePx
        typeface = resolveTypefaceOrNull(
            fontId = fontId,
            fontWeight = fontWeight,
            style = baseStyle,
            customFontGeneration = customFontGeneration,
            userFontsOverride = userFontsOverride,
            fontWidthPercent = fontWidthPercent,
        )
    }

    internal fun resolveTypefaceOrNull(
        fontId: String,
        fontWeight: EInkFontWeight,
        style: Int,
        customFontGeneration: Long = 0L,
        userFontsOverride: List<EInkFontFamily>? = null,
        fontWidthPercent: Int? = null,
    ): Typeface? {
        val family = EInkFontCatalog.resolveOrFallback(
            fontId = fontId,
            userFonts = userFontsOverride ?: userFontsProvider(),
            fallbackId = EInkFontCatalog.DEFAULT_READING_FONT_ID,
        )
        val effectiveWidth = family.effectiveWidthPercent(fontWidthPercent)
        val effectiveGen = if (family.isUserFont) customFontGeneration else 0L
        val key = TypefaceKey(
            fontId = family.id,
            fontWeight = fontWeight,
            fontWidthPercent = effectiveWidth,
            styleFlags = style,
            isUserFont = family.isUserFont,
            customFontGeneration = effectiveGen,
        )

        synchronized(cacheLock) {
            if (customFontGeneration > newestGeneration) {
                newestGeneration = customFontGeneration
                val iter = typefaceCache.entries.iterator()
                while (iter.hasNext()) {
                    val entry = iter.next()
                    if (entry.key.isUserFont && entry.key.customFontGeneration < newestGeneration) {
                        iter.remove()
                    }
                }
            }
            if (typefaceCache.containsKey(key)) {
                return typefaceCache[key]
            }
        }

        val resolved = typefaceLoader(family, fontWeight, effectiveWidth, style)

        synchronized(cacheLock) {
            if (!family.isUserFont || customFontGeneration >= newestGeneration) {
                if (typefaceCache.containsKey(key)) {
                    return typefaceCache[key]
                }
                typefaceCache[key] = resolved
            }
        }
        return resolved
    }

    internal fun cachedTypefaceCountForTest(): Int = synchronized(cacheLock) { typefaceCache.size }

    internal fun isTypefaceCachedForTest(
        fontId: String,
        fontWeight: EInkFontWeight,
        style: Int,
        isUserFont: Boolean,
        customFontGeneration: Long = 0L,
        fontWidthPercent: Int? = null,
    ): Boolean = synchronized(cacheLock) {
        val key = TypefaceKey(
            fontId = fontId,
            fontWeight = fontWeight,
            fontWidthPercent = fontWidthPercent,
            styleFlags = style,
            isUserFont = isUserFont,
            customFontGeneration = if (isUserFont) customFontGeneration else 0L,
        )
        typefaceCache.containsKey(key)
    }

    data class FootnotePillColors(
        val isTonal: Boolean,
        val textColorArgb: Int,
        val fillColorArgb: Int,
        val borderColorArgb: Int,
        val strokeWidthPx: Float,
    )

    internal fun transformDisplayText(
        rich: RichText,
        applyPublisherTextTransform: Boolean,
    ): Pair<String, List<IntRange>> = Companion.transformDisplayText(
        rich = rich,
        applyPublisherTextTransform = applyPublisherTextTransform,
    )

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
    ): SpannableStringBuilder {
        val hasBold = rich.spans.any {
            it.style == InlineStyle.BOLD && (!it.fromCss || applyPublisherTextDecorations)
        }
        val hasItalic = rich.spans.any {
            it.style == InlineStyle.ITALIC && (!it.fromCss || applyPublisherTextDecorations)
        }
        val boldTf = if (hasBold) {
            resolveTypefaceOrNull(
                fontId = baseFontId,
                fontWeight = baseFontWeight,
                style = (baseStyle or Typeface.BOLD) and Typeface.BOLD_ITALIC,
                customFontGeneration = customFontGeneration,
                userFontsOverride = userFontsOverride,
                fontWidthPercent = baseFontWidthPercent,
            )
        } else {
            null
        }
        val italicTf = if (hasItalic) {
            resolveTypefaceOrNull(
                fontId = baseFontId,
                fontWeight = baseFontWeight,
                style = (baseStyle or Typeface.ITALIC) and Typeface.BOLD_ITALIC,
                customFontGeneration = customFontGeneration,
                userFontsOverride = userFontsOverride,
                fontWidthPercent = baseFontWidthPercent,
            )
        } else {
            null
        }
        val boldItalicTf = if (hasBold && hasItalic) {
            resolveTypefaceOrNull(
                fontId = baseFontId,
                fontWeight = baseFontWeight,
                style = Typeface.BOLD_ITALIC,
                customFontGeneration = customFontGeneration,
                userFontsOverride = userFontsOverride,
                fontWidthPercent = baseFontWidthPercent,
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
                    addSpan(ScaledTextSizeSpan(SMALL_CAPS_SCALE), rs, re)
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
                    val monoTf = resolveTypefaceOrNull(
                        fontId = codeFontId,
                        fontWeight = codeFontWeight,
                        style = Typeface.NORMAL,
                        customFontGeneration = customFontGeneration,
                        userFontsOverride = userFontsOverride,
                        fontWidthPercent = codeFontWidthPercent,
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
                        addSpan(ScaledTextSizeSpan(SUP_SUB_SCALE), segStart, segEnd)
                    }
                }

                InlineStyle.SUBSCRIPT -> {
                    forEachRangeOutsidePills(s, e) { segStart, segEnd ->
                        addSpan(SubscriptSpan(), segStart, segEnd)
                        addSpan(ScaledTextSizeSpan(SUP_SUB_SCALE), segStart, segEnd)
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

    private class StaticLayoutParagraph(
        private val layout: StaticLayout,
    ) : MeasuredParagraph {
        override val lineCount: Int
            get() = layout.lineCount.coerceAtLeast(1)
        override val totalHeightPx: Int
            get() = layout.height
        override val renderHandle: Any
            get() = layout
        override val lastLineTrailingExtraPx: Int
            get() {
                val count = layout.lineCount
                if (count <= 0) return 0
                val last = count - 1
                val lastH = (layout.getLineBottom(last) - layout.getLineTop(last)).coerceAtLeast(0)
                return computeStaticLayoutTrailingLineExtraPx(
                    lastLineHeightPx = lastH,
                    topPaddingPx = layout.topPadding,
                    bottomPaddingPx = layout.bottomPadding,
                    lineCount = count,
                    lineHeightMultiplier = layout.spacingMultiplier,
                )
            }

        override fun getLineTop(line: Int): Int = layout.getLineTop(line)
        override fun getLineBottom(line: Int): Int = layout.getLineBottom(line)
        override fun getLineCharStart(line: Int): Int = layout.getLineStart(line)
        override fun getLineCharEnd(line: Int): Int = layout.getLineEnd(line)
    }

    internal interface LinkHitLayout {
        val textLength: Int
        fun getLineForVertical(vertical: Int): Int
        fun getLineTop(line: Int): Int
        fun getLineBottom(line: Int): Int
        fun getLineLeft(line: Int): Float
        fun getLineRight(line: Int): Float
        fun getLineStart(line: Int): Int
        fun getLineEnd(line: Int): Int
        fun charAt(index: Int): Char
        fun getLineForOffset(offset: Int): Int
        fun getParagraphDirection(line: Int): Int
        fun getPrimaryHorizontal(offset: Int): Float
    }

    internal data class LinkHitMatch(
        val url: String,
        val distanceSq: Float,
        val isBlockLink: Boolean = false,
    )

    internal data class FootnoteHitMatch(
        val footnoteId: String,
        val distanceSq: Float,
    )

    internal data class BacklinkHitMatch(
        val targetBlockIndex: Int,
        val targetCharOffset: Int,
        val distanceSq: Float,
    )

    companion object {
        internal const val MAX_TYPEFACE_CACHE_ENTRIES = 48
        internal const val SMALL_CAPS_SCALE = 0.78f
        internal const val SUP_SUB_SCALE = 0.72f

        /**
         * Android `StaticLayout` omits spacing-multiplier extra on the last line and, with
         * `setIncludePad(true)`, replaces the first line's ascent with `fm.top` (`topPadding = top - ascent`)
         * and the last line's descent with `fm.bottom` (`bottomPadding = bottom - descent`). Fonts whose
         * `head` bbox is tighter than `hhea`/`OS/2` ascent/descent (e.g. Vollkorn, Literata, Alegreya)
         * yield inverted padding signs (`topPadding > 0` and/or `bottomPadding < 0`), shrinking the
         * zero-gap boundary step `belowLast + aboveFirst = raw + bottomPadding - topPadding`. Restores
         * the exact missing pixels so consecutive zero-margin paragraphs match intra-paragraph baseline
         * rhythm (`raw + round(raw * (mult - 1))`) across all fonts and multipliers >= 1.0x.
         */
        internal fun computeStaticLayoutTrailingLineExtraPx(
            lastLineHeightPx: Int,
            topPaddingPx: Int,
            bottomPaddingPx: Int,
            lineCount: Int,
            lineHeightMultiplier: Float,
        ): Int {
            if (!lineHeightMultiplier.isFinite() ||
                lineHeightMultiplier < 1.0f ||
                lineCount <= 0 ||
                lastLineHeightPx <= 0
            ) {
                return 0
            }
            val rawLastLineHeight = (
                lastLineHeightPx - bottomPaddingPx + (if (lineCount == 1) topPaddingPx else 0)
            ).coerceAtLeast(0)
            val missingExtra = if (lineHeightMultiplier > 1.0f) {
                (rawLastLineHeight * (lineHeightMultiplier - 1.0f)).roundToInt()
            } else {
                0
            }
            return (missingExtra - bottomPaddingPx + topPaddingPx).coerceAtLeast(0)
        }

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

        internal fun applyLinkColorToSpanned(
            spanned: Spanned?,
            linkColorArgb: Int,
        ) {
            if (spanned == null) return
            val linkSpans = spanned.getSpans(0, spanned.length, LinkAccentSpan::class.java) ?: return
            for (span in linkSpans) {
                span.colorArgb = linkColorArgb
            }
        }

        internal fun applyFootnotePillStyleToSpanned(
            spanned: Spanned?,
            pillColors: FootnotePillColors?,
        ) {
            if (spanned == null || pillColors == null) return
            val pillSpans = spanned.getSpans(0, spanned.length, FootnotePillSpan::class.java) ?: return
            for (span in pillSpans) {
                span.isTonal = pillColors.isTonal
                span.textColorArgb = pillColors.textColorArgb
                span.fillColorArgb = pillColors.fillColorArgb
                span.borderColorArgb = pillColors.borderColorArgb
                span.pillStrokeWidthPx = pillColors.strokeWidthPx
            }
        }

        fun drawTextSlice(
            canvas: Canvas,
            slice: PageSlice.TextSlice,
            textColorArgb: Int,
            linkColorArgb: Int = textColorArgb,
            footnotePillColors: FootnotePillColors? = null,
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

            drawMeasuredLines(
                canvas = canvas,
                measuredParagraph = slice.measuredParagraph,
                firstLine = slice.firstLine,
                xPx = slice.xPx,
                yPx = slice.yPx,
                widthPx = slice.widthPx,
                heightPx = slice.heightPx,
                textColorArgb = textColorArgb,
                linkColorArgb = linkColorArgb,
                footnotePillColors = footnotePillColors,
            )
        }

        fun drawMeasuredLines(
            canvas: Canvas,
            measuredParagraph: MeasuredParagraph,
            firstLine: Int,
            xPx: Int,
            yPx: Int,
            widthPx: Int,
            heightPx: Int,
            textColorArgb: Int,
            linkColorArgb: Int = textColorArgb,
            footnotePillColors: FootnotePillColors? = null,
        ) {
            if (widthPx <= 0 || heightPx <= 0 || firstLine < 0 || firstLine >= measuredParagraph.lineCount) {
                return
            }
            val staticLayout = measuredParagraph.renderHandle as? StaticLayout ?: return
            staticLayout.paint.color = textColorArgb
            val spanned = staticLayout.text as? Spanned
            applyLinkColorToSpanned(spanned, linkColorArgb)
            applyFootnotePillStyleToSpanned(spanned, footnotePillColors)
            val sliceTop = measuredParagraph.getLineTop(firstLine)
            canvas.save()
            canvas.clipRect(
                xPx,
                yPx,
                xPx + widthPx,
                yPx + heightPx,
            )
            canvas.translate(xPx.toFloat(), (yPx - sliceTop).toFloat())
            staticLayout.draw(canvas)
            canvas.restore()
        }

        fun findLinkUrlAt(
            slice: PageSlice.TextSlice,
            tapX: Float,
            tapY: Float,
            horizontalSlopPx: Float = 1f,
            verticalSlopPx: Float = 0f,
        ): String? = findLinkMatchAt(
            slice = slice,
            tapX = tapX,
            tapY = tapY,
            horizontalSlopPx = horizontalSlopPx,
            verticalSlopPx = verticalSlopPx,
        )?.url

        internal fun findFootnoteMatchAt(
            slice: PageSlice.TextSlice,
            tapX: Float,
            tapY: Float,
            horizontalSlopPx: Float = 1f,
            verticalSlopPx: Float = 0f,
        ): FootnoteHitMatch? = StaticLayoutSpanHitTester.findFootnoteMatchAt(
            measuredParagraph = slice.measuredParagraph,
            firstLine = slice.firstLine,
            lastLine = slice.lastLine,
            xPx = slice.xPx,
            yPx = slice.yPx,
            widthPx = slice.widthPx,
            heightPx = slice.heightPx,
            footnotes = slice.footnotes,
            tapX = tapX,
            tapY = tapY,
            horizontalSlopPx = horizontalSlopPx,
            verticalSlopPx = verticalSlopPx,
        )

        internal fun findFootnoteMatchAt(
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
        ): FootnoteHitMatch? = StaticLayoutSpanHitTester.findFootnoteMatchAt(
            measuredParagraph = measuredParagraph,
            firstLine = firstLine,
            lastLine = lastLine,
            xPx = xPx,
            yPx = yPx,
            widthPx = widthPx,
            heightPx = heightPx,
            footnotes = footnotes,
            tapX = tapX,
            tapY = tapY,
            horizontalSlopPx = horizontalSlopPx,
            verticalSlopPx = verticalSlopPx,
        )

        internal fun findBacklinkMatchAt(
            slice: PageSlice.TextSlice,
            tapX: Float,
            tapY: Float,
            horizontalSlopPx: Float = 1f,
            verticalSlopPx: Float = 0f,
        ): BacklinkHitMatch? = StaticLayoutSpanHitTester.findBacklinkMatchAt(
            measuredParagraph = slice.measuredParagraph,
            firstLine = slice.firstLine,
            lastLine = slice.lastLine,
            xPx = slice.xPx,
            yPx = slice.yPx,
            widthPx = slice.widthPx,
            heightPx = slice.heightPx,
            backlinks = slice.backlinks,
            tapX = tapX,
            tapY = tapY,
            horizontalSlopPx = horizontalSlopPx,
            verticalSlopPx = verticalSlopPx,
        )

        internal fun findBacklinkMatchAt(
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
        ): BacklinkHitMatch? = StaticLayoutSpanHitTester.findBacklinkMatchAt(
            measuredParagraph = measuredParagraph,
            firstLine = firstLine,
            lastLine = lastLine,
            xPx = xPx,
            yPx = yPx,
            widthPx = widthPx,
            heightPx = heightPx,
            backlinks = backlinks,
            tapX = tapX,
            tapY = tapY,
            horizontalSlopPx = horizontalSlopPx,
            verticalSlopPx = verticalSlopPx,
        )

        internal fun findLinkMatchAt(
            slice: PageSlice.TextSlice,
            tapX: Float,
            tapY: Float,
            horizontalSlopPx: Float = 1f,
            verticalSlopPx: Float = 0f,
        ): LinkHitMatch? = StaticLayoutSpanHitTester.findLinkMatchAt(
            measuredParagraph = slice.measuredParagraph,
            firstLine = slice.firstLine,
            lastLine = slice.lastLine,
            xPx = slice.xPx,
            yPx = slice.yPx,
            widthPx = slice.widthPx,
            heightPx = slice.heightPx,
            links = slice.links,
            blockLinkUrl = slice.blockLinkUrl,
            tapX = tapX,
            tapY = tapY,
            horizontalSlopPx = horizontalSlopPx,
            verticalSlopPx = verticalSlopPx,
        )

        internal fun findLinkMatchAt(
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
        ): LinkHitMatch? = StaticLayoutSpanHitTester.findLinkMatchAt(
            measuredParagraph = measuredParagraph,
            firstLine = firstLine,
            lastLine = lastLine,
            xPx = xPx,
            yPx = yPx,
            widthPx = widthPx,
            heightPx = heightPx,
            links = links,
            blockLinkUrl = blockLinkUrl,
            tapX = tapX,
            tapY = tapY,
            horizontalSlopPx = horizontalSlopPx,
            verticalSlopPx = verticalSlopPx,
        )

        internal fun findClosestLinkMatchOnLine(
            links: List<InlineLinkSpan>,
            lineStart: Int,
            lineEnd: Int,
            layoutX: Float,
            verticalDistPx: Float = 0f,
            horizontalSlopPx: Float = 1f,
            horizontalAtOffset: (Int) -> Float,
        ): LinkHitMatch? = StaticLayoutSpanHitTester.findClosestLinkMatchOnLine(
            links = links,
            lineStart = lineStart,
            lineEnd = lineEnd,
            layoutX = layoutX,
            verticalDistPx = verticalDistPx,
            horizontalSlopPx = horizontalSlopPx,
            horizontalAtOffset = horizontalAtOffset,
        )

        internal fun matchLinkUrlAtOffset(
            links: List<InlineLinkSpan>,
            lineStart: Int,
            lineEnd: Int,
            offset: Int,
            layoutX: Float,
            horizontalAtOffset: (Int) -> Float,
        ): String? = StaticLayoutSpanHitTester.matchLinkUrlAtOffset(
            links = links,
            lineStart = lineStart,
            lineEnd = lineEnd,
            offset = offset,
            layoutX = layoutX,
            horizontalAtOffset = horizontalAtOffset,
        )
    }
}
