package com.epod.reader.engine

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.Typeface
import android.text.Layout
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.StaticLayout
import android.text.TextPaint
import android.text.style.CharacterStyle
import android.text.style.LeadingMarginSpan
import android.text.style.MetricAffectingSpan
import android.text.style.RelativeSizeSpan
import android.text.style.ReplacementSpan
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

internal class ScaledTextSizeSpan(val scale: Float) : RelativeSizeSpan(scale)

internal class ReaderLeadingMarginSpan(
    val firstLinePx: Int,
    val restLinesPx: Int,
) : LeadingMarginSpan.Standard(firstLinePx, restLinesPx)

internal class LinkAccentSpan : CharacterStyle() {
    @Volatile
    var colorArgb: Int = 0

    override fun updateDrawState(tp: TextPaint) {
        val c = colorArgb
        if (c != 0) {
            tp.color = c
        }
    }
}

internal class FootnotePillSpan(val label: String) : ReplacementSpan() {
    internal enum class SymbolGlyph {
        ASTERISK,
        DOUBLE_ASTERISK,
        TRIPLE_ASTERISK,
        DAGGER,
        DOUBLE_DAGGER,
        HASH,
    }

    @Volatile var isTonal: Boolean = false
    @Volatile var textColorArgb: Int = 0
    @Volatile var fillColorArgb: Int = 0
    @Volatile var borderColorArgb: Int = 0
    @Volatile var pillStrokeWidthPx: Float = 0f

    internal val symbolGlyph: SymbolGlyph? = resolveSymbolGlyph(label)

    private val pillPaint = TextPaint().apply {
        isAntiAlias = true
        textAlign = Paint.Align.LEFT
    }
    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }
    private val borderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
    }
    private val glyphPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }
    private val textBounds = Rect()
    private var hasCachedMetrics = false
    private var cachedSourceTypeface: Typeface? = null
    private var cachedSourceTextSize: Float = Float.NaN
    private var cachedBoldTypeface: Typeface? = null
    private var cachedPillHeight: Float = 0f
    private var cachedPillWidth: Float = 0f
    private var cachedLeadingGap: Float = 0f
    private var cachedTrailingGap: Float = 0f
    private var cachedHasInkBounds: Boolean = false
    private var cachedTextOffsetX: Float = 0f
    private var cachedTextOffsetY: Float = 0f
    internal var metricsComputationCount: Int = 0
        private set

    private fun ensurePillMetrics(sourcePaint: Paint) {
        val srcTf = sourcePaint.typeface
        val srcSize = sourcePaint.textSize
        if (hasCachedMetrics && cachedSourceTypeface === srcTf && cachedSourceTextSize == srcSize) {
            return
        }
        metricsComputationCount++
        val baseSize = srcSize.coerceAtLeast(10f)
        val pillHeight = (baseSize * PILL_HEIGHT_SCALE).coerceAtLeast(12f)
        val innerHPad = (baseSize * PILL_INNER_HPAD_SCALE).coerceAtLeast(4f)
        val leadingGap = (baseSize * PILL_LEADING_GAP_SCALE).coerceAtLeast(2f)
        val trailingGap = (baseSize * PILL_TRAILING_GAP_SCALE).coerceAtLeast(1f)

        val pillWidth = when (symbolGlyph) {
            SymbolGlyph.ASTERISK,
            SymbolGlyph.DAGGER,
            SymbolGlyph.DOUBLE_DAGGER,
            SymbolGlyph.HASH,
            -> pillHeight
            SymbolGlyph.DOUBLE_ASTERISK,
            SymbolGlyph.TRIPLE_ASTERISK,
            -> {
                val count = if (symbolGlyph == SymbolGlyph.DOUBLE_ASTERISK) 2 else 3
                val r = pillHeight * MULTI_ASTERISK_RADIUS_RATIO
                val strokeW = (pillHeight * MULTI_ASTERISK_STROKE_RATIO).coerceAtLeast(1.2f)
                val step = pillHeight * MULTI_ASTERISK_STEP_RATIO
                val contentWidth = (count - 1) * step + 2f * (r + strokeW * 0.5f)
                maxOf(contentWidth + 2f * innerHPad, pillHeight)
            }
            null -> {
                val boldTf = if (hasCachedMetrics && cachedSourceTypeface === srcTf && cachedBoldTypeface != null) {
                    cachedBoldTypeface
                } else if (srcTf != null) {
                    Typeface.create(srcTf, Typeface.BOLD)
                } else {
                    Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
                }
                pillPaint.set(sourcePaint)
                pillPaint.isAntiAlias = true
                pillPaint.textSize = (baseSize * PILL_TEXT_SCALE).coerceAtLeast(9f)
                pillPaint.typeface = boldTf
                pillPaint.textAlign = Paint.Align.LEFT
                cachedBoldTypeface = boldTf

                textBounds.setEmpty()
                pillPaint.getTextBounds(label, 0, label.length, textBounds)
                val hasInkBounds = textBounds.width() > 0 && textBounds.height() > 0
                cachedHasInkBounds = hasInkBounds
                if (hasInkBounds) {
                    cachedTextOffsetX = -(textBounds.left + textBounds.right) * 0.5f
                    cachedTextOffsetY = -(textBounds.top + textBounds.bottom) * 0.5f
                } else {
                    val fm: Paint.FontMetrics? = pillPaint.fontMetrics
                    cachedTextOffsetX = 0f
                    cachedTextOffsetY = if (fm != null) -(fm.ascent + fm.descent) * 0.5f else 0f
                }

                val measuredWidth = pillPaint.measureText(label)
                val labelWidth = if (hasInkBounds) {
                    maxOf(measuredWidth, textBounds.width().toFloat())
                } else {
                    measuredWidth
                }
                maxOf(labelWidth + 2f * innerHPad, pillHeight)
            }
        }

        cachedSourceTypeface = srcTf
        cachedSourceTextSize = srcSize
        cachedPillHeight = pillHeight
        cachedPillWidth = pillWidth
        cachedLeadingGap = leadingGap
        cachedTrailingGap = trailingGap
        hasCachedMetrics = true
    }

    override fun getSize(
        paint: Paint,
        text: CharSequence?,
        start: Int,
        end: Int,
        fm: Paint.FontMetricsInt?,
    ): Int {
        // Leave fm untouched so lines keep uniform vertical rhythm around inline pills.
        ensurePillMetrics(paint)
        return (cachedLeadingGap + cachedPillWidth + cachedTrailingGap).roundToInt().coerceAtLeast(1)
    }

    override fun draw(
        canvas: Canvas,
        text: CharSequence?,
        start: Int,
        end: Int,
        x: Float,
        top: Int,
        y: Int,
        bottom: Int,
        paint: Paint,
    ) {
        ensurePillMetrics(paint)
        val baseFm: Paint.FontMetrics? = paint.fontMetrics
        val lineCenterY = if (baseFm != null) {
            y + (baseFm.ascent + baseFm.descent) * 0.5f
        } else {
            (top + bottom) * 0.5f
        }
        val pillTop = lineCenterY - cachedPillHeight * 0.5f
        val pillBottom = pillTop + cachedPillHeight
        val pillLeft = x + cachedLeadingGap
        val pillRight = pillLeft + cachedPillWidth
        val radius = cachedPillHeight * 0.5f

        val resolvedTextArgb = textColorArgb.takeIf { it != 0 } ?: paint.color
        val resolvedBorderArgb = borderColorArgb.takeIf { it != 0 } ?: resolvedTextArgb
        val strokePx = pillStrokeWidthPx.takeIf { it > 0f } ?: if (isTonal) 1f else 1.5f

        if (fillColorArgb != 0) {
            fillPaint.color = fillColorArgb
            canvas.drawRoundRect(pillLeft, pillTop, pillRight, pillBottom, radius, radius, fillPaint)
        }

        borderPaint.color = resolvedBorderArgb
        borderPaint.strokeWidth = strokePx
        val halfStroke = strokePx * 0.5f
        val borderRadius = (radius - halfStroke).coerceAtLeast(0f)
        canvas.drawRoundRect(
            pillLeft + halfStroke,
            pillTop + halfStroke,
            pillRight - halfStroke,
            pillBottom - halfStroke,
            borderRadius,
            borderRadius,
            borderPaint,
        )

        val centerX = (pillLeft + pillRight) * 0.5f
        val centerY = (pillTop + pillBottom) * 0.5f
        val glyph = symbolGlyph
        if (glyph != null) {
            glyphPaint.color = resolvedTextArgb
            drawSymbolGlyph(canvas, glyph, centerX, centerY, cachedPillHeight)
        } else {
            pillPaint.color = resolvedTextArgb
            if (cachedHasInkBounds) {
                pillPaint.textAlign = Paint.Align.LEFT
                canvas.drawText(label, centerX + cachedTextOffsetX, centerY + cachedTextOffsetY, pillPaint)
            } else {
                pillPaint.textAlign = Paint.Align.CENTER
                canvas.drawText(label, centerX, centerY + cachedTextOffsetY, pillPaint)
            }
        }
    }

    private fun drawSymbolGlyph(
        canvas: Canvas,
        glyph: SymbolGlyph,
        centerX: Float,
        centerY: Float,
        pillHeight: Float,
    ) {
        when (glyph) {
            SymbolGlyph.ASTERISK -> {
                glyphPaint.strokeWidth = (pillHeight * SINGLE_ASTERISK_STROKE_RATIO).coerceAtLeast(1.35f)
                drawSixPointAsterisk(canvas, centerX, centerY, pillHeight * SINGLE_ASTERISK_RADIUS_RATIO)
            }
            SymbolGlyph.DOUBLE_ASTERISK,
            SymbolGlyph.TRIPLE_ASTERISK,
            -> {
                val count = if (glyph == SymbolGlyph.DOUBLE_ASTERISK) 2 else 3
                val r = pillHeight * MULTI_ASTERISK_RADIUS_RATIO
                val step = pillHeight * MULTI_ASTERISK_STEP_RATIO
                glyphPaint.strokeWidth = (pillHeight * MULTI_ASTERISK_STROKE_RATIO).coerceAtLeast(1.2f)
                val halfSpan = (count - 1) * 0.5f
                for (idx in 0 until count) {
                    drawSixPointAsterisk(canvas, centerX + (idx - halfSpan) * step, centerY, r)
                }
            }
            SymbolGlyph.DAGGER -> {
                val halfH = pillHeight * 0.255f
                val armHalfW = pillHeight * 0.165f
                val crossY = centerY - halfH * 0.28f
                glyphPaint.strokeWidth = (pillHeight * 0.095f).coerceAtLeast(1.3f)
                canvas.drawLine(centerX, centerY - halfH, centerX, centerY + halfH, glyphPaint)
                canvas.drawLine(centerX - armHalfW, crossY, centerX + armHalfW, crossY, glyphPaint)
            }
            SymbolGlyph.DOUBLE_DAGGER -> {
                val halfH = pillHeight * 0.26f
                val armHalfW = pillHeight * 0.16f
                val crossOffset = halfH * 0.36f
                glyphPaint.strokeWidth = (pillHeight * 0.090f).coerceAtLeast(1.25f)
                canvas.drawLine(centerX, centerY - halfH, centerX, centerY + halfH, glyphPaint)
                canvas.drawLine(
                    centerX - armHalfW,
                    centerY - crossOffset,
                    centerX + armHalfW,
                    centerY - crossOffset,
                    glyphPaint,
                )
                canvas.drawLine(
                    centerX - armHalfW,
                    centerY + crossOffset,
                    centerX + armHalfW,
                    centerY + crossOffset,
                    glyphPaint,
                )
            }
            SymbolGlyph.HASH -> {
                val half = pillHeight * 0.22f
                val barOffset = pillHeight * 0.092f
                val slant = pillHeight * 0.032f
                glyphPaint.strokeWidth = (pillHeight * 0.088f).coerceAtLeast(1.2f)
                canvas.drawLine(centerX - barOffset + slant, centerY - half, centerX - barOffset - slant, centerY + half, glyphPaint)
                canvas.drawLine(centerX + barOffset + slant, centerY - half, centerX + barOffset - slant, centerY + half, glyphPaint)
                canvas.drawLine(centerX - half, centerY - barOffset, centerX + half, centerY - barOffset, glyphPaint)
                canvas.drawLine(centerX - half, centerY + barOffset, centerX + half, centerY + barOffset, glyphPaint)
            }
        }
    }

    private fun drawSixPointAsterisk(
        canvas: Canvas,
        cx: Float,
        cy: Float,
        radius: Float,
    ) {
        val dx = radius * COS_30
        val dy = radius * 0.5f
        canvas.drawLine(cx, cy - radius, cx, cy + radius, glyphPaint)
        canvas.drawLine(cx - dx, cy - dy, cx + dx, cy + dy, glyphPaint)
        canvas.drawLine(cx - dx, cy + dy, cx + dx, cy - dy, glyphPaint)
    }

    companion object {
        private const val PILL_TEXT_SCALE = 0.68f
        private const val PILL_HEIGHT_SCALE = 0.92f
        private const val PILL_INNER_HPAD_SCALE = 0.24f
        private const val PILL_LEADING_GAP_SCALE = 0.14f
        private const val PILL_TRAILING_GAP_SCALE = 0.08f
        private const val SINGLE_ASTERISK_RADIUS_RATIO = 0.225f
        private const val SINGLE_ASTERISK_STROKE_RATIO = 0.092f
        private const val MULTI_ASTERISK_RADIUS_RATIO = 0.19f
        private const val MULTI_ASTERISK_STROKE_RATIO = 0.084f
        private const val MULTI_ASTERISK_STEP_RATIO = 0.45f
        private const val COS_30 = 0.8660254f

        internal fun resolveSymbolGlyph(label: String): SymbolGlyph? = when (label.trim()) {
            "*" -> SymbolGlyph.ASTERISK
            "**" -> SymbolGlyph.DOUBLE_ASTERISK
            "***" -> SymbolGlyph.TRIPLE_ASTERISK
            "†" -> SymbolGlyph.DAGGER
            "‡" -> SymbolGlyph.DOUBLE_DAGGER
            "#" -> SymbolGlyph.HASH
            else -> null
        }
    }
}

class AndroidStaticLayoutMeasurer internal constructor(
    context: Context? = null,
    private val userFontsProvider: () -> List<EInkFontFamily> = { emptyList() },
    private val typefaceLoader: (EInkFontFamily, EInkFontWeight, Int) -> Typeface?,
) : ParagraphMeasurer {

    constructor(
        context: Context? = null,
        userFontsProvider: () -> List<EInkFontFamily> = { emptyList() },
    ) : this(
        context = context,
        userFontsProvider = userFontsProvider,
        typefaceLoader = { family, weight, style ->
            family.resolveAndroidTypefaceOrNull(
                context = context?.applicationContext ?: context,
                preferredWeight = weight,
                styleFlags = style,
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
        val styleFlags: Int,
        val isUserFont: Boolean,
        val customFontGeneration: Long,
    )

    internal data class PaintKey(
        val fontId: String,
        val fontWeight: EInkFontWeight,
        val styleFlags: Int,
        val textSizeBits: Int,
        val customFontGeneration: Long,
        val tabularFigures: Boolean = false,
    )

    internal data class ResolvedMeasurementStyle(
        val baseStyle: Int,
        val effectiveFontId: String,
        val effectiveWeight: EInkFontWeight,
        val codeFontId: String,
        val codeFontWeight: EInkFontWeight,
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
        return ResolvedMeasurementStyle(
            baseStyle = baseStyle,
            effectiveFontId = effectiveFontId,
            effectiveWeight = effectiveWeight,
            codeFontId = codeFontId,
            codeFontWeight = codeFontWeight,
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
            styleFlags = resolvedStyle.baseStyle,
            textSizeBits = textSizePx.toRawBits(),
            customFontGeneration = resolvedStyle.generation,
            tabularFigures = tabularFigures,
        )
        return paintPool.getOrPut(key) {
            createTextPaint(
                fontId = resolvedStyle.effectiveFontId,
                fontWeight = resolvedStyle.effectiveWeight,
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
        typeface = resolveTypefaceOrNull(fontId, fontWeight, baseStyle, customFontGeneration, userFontsOverride)
    }

    internal fun resolveTypefaceOrNull(
        fontId: String,
        fontWeight: EInkFontWeight,
        style: Int,
        customFontGeneration: Long = 0L,
        userFontsOverride: List<EInkFontFamily>? = null,
    ): Typeface? {
        val family = EInkFontCatalog.resolveOrFallback(
            fontId = fontId,
            userFonts = userFontsOverride ?: userFontsProvider(),
            fallbackId = EInkFontCatalog.DEFAULT_READING_FONT_ID,
        )
        val effectiveGen = if (family.isUserFont) customFontGeneration else 0L
        val key = TypefaceKey(
            fontId = family.id,
            fontWeight = fontWeight,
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

        val resolved = typefaceLoader(family, fontWeight, style)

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
    ): Boolean = synchronized(cacheLock) {
        val key = TypefaceKey(
            fontId = fontId,
            fontWeight = fontWeight,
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

        private data class SpanHitMatch<T>(
            val item: T,
            val distanceSq: Float,
        )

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
        ): FootnoteHitMatch? = findFootnoteMatchAt(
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

        internal fun findBacklinkMatchAt(
            slice: PageSlice.TextSlice,
            tapX: Float,
            tapY: Float,
            horizontalSlopPx: Float = 1f,
            verticalSlopPx: Float = 0f,
        ): BacklinkHitMatch? = findBacklinkMatchAt(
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

        internal fun findLinkMatchAt(
            slice: PageSlice.TextSlice,
            tapX: Float,
            tapY: Float,
            horizontalSlopPx: Float = 1f,
            verticalSlopPx: Float = 0f,
        ): LinkHitMatch? = findLinkMatchAt(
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

        internal fun findClosestLinkMatchOnLine(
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
