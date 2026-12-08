package com.epod.podcasts.ui.components

import android.graphics.Bitmap
import androidx.compose.runtime.Immutable
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.lerp
import com.epod.eink.ui.theme.EInkColors
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow

@Immutable
internal data class FloatingPillColors(
    val surface: Color,
    val border: Color,
    val progressTrack: Color,
    val progressFill: Color,
    val playButtonBackground: Color,
    val playButtonForeground: Color,
)

internal object ArtworkTintExtractor {

    private const val SAMPLE_GRID = 16
    private const val HUE_BUCKETS = 24
    private const val MIN_CHROMATIC_RATIO = 0.04f
    private const val MIN_SATURATION = 0.18f
    private const val MIN_VALUE = 0.12f
    private const val MAX_VALUE = 0.96f

    private const val TARGET_BLEND_LIGHT = 0.15f
    private const val TARGET_BLEND_DARK = 0.22f
    private const val MIN_PRIMARY_TEXT_CONTRAST = 7.0
    private const val MIN_SECONDARY_TEXT_CONTRAST = 4.5
    private const val MIN_UI_COMPONENT_CONTRAST = 3.0

    fun resolveFloatingPillColors(
        artworkBitmap: Bitmap?,
        colors: EInkColors,
    ): FloatingPillColors {
        val seedColor = artworkBitmap?.let(::extractVibrantSeedColor)
        return resolveFloatingPillColorsFromSeed(seedColor = seedColor, colors = colors)
    }

    internal fun resolveFloatingPillColorsFromSeed(
        seedColor: Color?,
        colors: EInkColors,
    ): FloatingPillColors {
        if (seedColor == null) {
            return FloatingPillColors(
                surface = colors.surface,
                border = colors.divider.copy(alpha = 0.7f),
                progressTrack = colors.trackUnfilled,
                progressFill = colors.ink.copy(alpha = 0.65f),
                playButtonBackground = colors.ink,
                playButtonForeground = colors.surface,
            )
        }

        val maxBlend = if (colors.isNightMode) TARGET_BLEND_DARK else TARGET_BLEND_LIGHT
        var blend = maxBlend
        var tintedSurface = colors.surface
        while (blend > 0.005f) {
            val candidate = lerp(colors.surface, seedColor, blend)
            if (
                contrastRatio(colors.ink, candidate) >= MIN_PRIMARY_TEXT_CONTRAST &&
                contrastRatio(colors.inkSecondary, candidate) >= MIN_SECONDARY_TEXT_CONTRAST
            ) {
                tintedSurface = candidate
                break
            }
            blend -= 0.02f
        }

        var accentBlend = 0.45f
        var progressFill = colors.ink
        while (accentBlend >= 0f) {
            val candidate = lerp(colors.ink, seedColor, accentBlend)
            if (contrastRatio(candidate, tintedSurface) >= MIN_UI_COMPONENT_CONTRAST) {
                progressFill = candidate
                break
            }
            accentBlend -= 0.05f
        }

        val borderAlpha = if (colors.isNightMode) 0.16f else 0.10f
        val trackAlpha = if (colors.isNightMode) 0.18f else 0.12f

        return FloatingPillColors(
            surface = tintedSurface,
            border = colors.ink.copy(alpha = borderAlpha),
            progressTrack = colors.ink.copy(alpha = trackAlpha),
            progressFill = progressFill,
            playButtonBackground = colors.ink,
            playButtonForeground = tintedSurface,
        )
    }

    internal fun extractVibrantSeedColor(bitmap: Bitmap): Color? {
        val width = bitmap.width
        val height = bitmap.height
        if (width <= 0 || height <= 0) return null

        val pixels = IntArray(SAMPLE_GRID * SAMPLE_GRID)
        var count = 0
        val ok = runCatching {
            for (gy in 0 until SAMPLE_GRID) {
                val y = ((gy + 0.5f) * height / SAMPLE_GRID).toInt().coerceIn(0, height - 1)
                for (gx in 0 until SAMPLE_GRID) {
                    val x = ((gx + 0.5f) * width / SAMPLE_GRID).toInt().coerceIn(0, width - 1)
                    pixels[count++] = bitmap.getPixel(x, y)
                }
            }
        }.isSuccess
        if (!ok || count == 0) return null
        return extractVibrantSeedColorFromPixels(pixels, count)
    }

    internal fun extractVibrantSeedColorFromPixels(
        argbPixels: IntArray,
        count: Int = argbPixels.size,
    ): Color? {
        if (count <= 0) return null

        val bucketWeight = FloatArray(HUE_BUCKETS)
        val bucketHueSin = FloatArray(HUE_BUCKETS)
        val bucketHueCos = FloatArray(HUE_BUCKETS)
        val bucketSat = FloatArray(HUE_BUCKETS)
        var chromaticCount = 0

        for (i in 0 until count) {
            val argb = argbPixels[i]
            val alpha = (argb ushr 24) and 0xFF
            if (alpha < 128) continue

            val r = ((argb ushr 16) and 0xFF) / 255f
            val g = ((argb ushr 8) and 0xFF) / 255f
            val b = (argb and 0xFF) / 255f

            val maxC = max(r, max(g, b))
            val minC = min(r, min(g, b))
            val delta = maxC - minC
            val v = maxC
            val s = if (maxC > 0f) delta / maxC else 0f

            if (s < MIN_SATURATION || v < MIN_VALUE || v > MAX_VALUE || delta <= 0f) continue

            val rawHue = when (maxC) {
                r -> 60f * (((g - b) / delta) % 6f)
                g -> 60f * (((b - r) / delta) + 2f)
                else -> 60f * (((r - g) / delta) + 4f)
            }
            val hue = if (rawHue < 0f) rawHue + 360f else rawHue
            val bucket = ((hue / 360f) * HUE_BUCKETS).toInt().coerceIn(0, HUE_BUCKETS - 1)
            val weight = s * (0.4f + 0.6f * v)
            val radians = Math.toRadians(hue.toDouble())

            bucketWeight[bucket] += weight
            bucketHueSin[bucket] += (kotlin.math.sin(radians) * weight).toFloat()
            bucketHueCos[bucket] += (kotlin.math.cos(radians) * weight).toFloat()
            bucketSat[bucket] += s * weight
            chromaticCount++
        }

        if (chromaticCount.toFloat() / count.toFloat() < MIN_CHROMATIC_RATIO) {
            return null
        }

        var bestBucket = -1
        var bestWeight = 0f
        for (i in 0 until HUE_BUCKETS) {
            if (bucketWeight[i] > bestWeight) {
                bestWeight = bucketWeight[i]
                bestBucket = i
            }
        }
        if (bestBucket < 0 || bestWeight <= 0f) return null

        val avgAngleDeg = Math.toDegrees(
            kotlin.math.atan2(
                bucketHueSin[bestBucket].toDouble(),
                bucketHueCos[bestBucket].toDouble(),
            ),
        ).toFloat()
        val normalizedHue = if (avgAngleDeg < 0f) avgAngleDeg + 360f else avgAngleDeg
        val avgSat = (bucketSat[bestBucket] / bestWeight).coerceIn(0.45f, 0.78f)
        return hslToColor(hue = normalizedHue, saturation = avgSat, lightness = 0.48f)
    }

    internal fun contrastRatio(foreground: Color, background: Color): Double {
        val l1 = relativeLuminance(foreground)
        val l2 = relativeLuminance(background)
        val lighter = max(l1, l2)
        val darker = min(l1, l2)
        return (lighter + 0.05) / (darker + 0.05)
    }

    private fun relativeLuminance(color: Color): Double {
        fun linearize(channel: Float): Double {
            val c = channel.toDouble().coerceIn(0.0, 1.0)
            return if (c <= 0.03928) c / 12.92 else ((c + 0.055) / 1.055).pow(2.4)
        }
        return 0.2126 * linearize(color.red) +
            0.7152 * linearize(color.green) +
            0.0722 * linearize(color.blue)
    }

    private fun hslToColor(hue: Float, saturation: Float, lightness: Float): Color {
        val c = (1f - abs(2f * lightness - 1f)) * saturation
        val x = c * (1f - abs((hue / 60f) % 2f - 1f))
        val m = lightness - c / 2f
        val (r1, g1, b1) = when {
            hue < 60f -> Triple(c, x, 0f)
            hue < 120f -> Triple(x, c, 0f)
            hue < 180f -> Triple(0f, c, x)
            hue < 240f -> Triple(0f, x, c)
            hue < 300f -> Triple(x, 0f, c)
            else -> Triple(c, 0f, x)
        }
        return Color(
            red = (r1 + m).coerceIn(0f, 1f),
            green = (g1 + m).coerceIn(0f, 1f),
            blue = (b1 + m).coerceIn(0f, 1f),
            alpha = 1f,
        )
    }
}
