package com.epod.reader.engine.layout

import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.Typeface
import android.text.TextPaint
import android.text.style.CharacterStyle
import android.text.style.LeadingMarginSpan
import android.text.style.MetricAffectingSpan
import android.text.style.RelativeSizeSpan
import android.text.style.ReplacementSpan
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

internal class ResolvedTypefaceSpan(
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
