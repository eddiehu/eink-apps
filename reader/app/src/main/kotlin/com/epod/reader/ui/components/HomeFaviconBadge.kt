package com.epod.reader.ui.components

import android.graphics.Bitmap
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.RectangleShape
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.text.PlatformTextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.dp
import com.epod.eink.ui.theme.DarkColorTheme
import com.epod.eink.ui.theme.DayEInkColors
import com.epod.eink.ui.theme.EInkColors
import com.epod.eink.ui.theme.EInkTheme
import com.epod.eink.ui.theme.EInkTypography
import com.epod.eink.ui.theme.LightColorTheme
import com.epod.eink.ui.theme.NightModeSetting
import com.epod.reader.data.FaviconBitmap
import com.epod.reader.data.FaviconMonogram

internal const val FAVICON_BADGE_SIZE_DP_VALUE = 18f
internal val FAVICON_BADGE_SIZE_DP: Dp = FAVICON_BADGE_SIZE_DP_VALUE.dp

internal val FAVICON_BADGE_SHAPE_EINK: Shape = RectangleShape
internal val FAVICON_BADGE_SHAPE_TONAL: Shape = CircleShape

internal data class FaviconBadgeVisualSpec(
    val shape: Shape,
    val plateColor: Color?,
    val borderColor: Color?,
    val insetDp: Dp,
    val contentColor: Color,
    val contentScale: ContentScale,
)

internal fun resolveFaviconBadgeVisualSpec(
    hasBitmap: Boolean,
    needsLightPlateOnDark: Boolean = false,
    nonEInkMode: Boolean,
    colors: EInkColors,
): FaviconBadgeVisualSpec {
    val shape = if (nonEInkMode) FAVICON_BADGE_SHAPE_TONAL else FAVICON_BADGE_SHAPE_EINK
    if (hasBitmap) {
        return when {
            nonEInkMode && colors.isNightMode && needsLightPlateOnDark -> FaviconBadgeVisualSpec(
                shape = shape,
                plateColor = DayEInkColors.background,
                borderColor = null,
                insetDp = 2.dp,
                contentColor = colors.ink,
                contentScale = ContentScale.Fit,
            )

            nonEInkMode -> FaviconBadgeVisualSpec(
                shape = shape,
                plateColor = null,
                borderColor = null,
                insetDp = 0.dp,
                contentColor = colors.ink,
                contentScale = ContentScale.Crop,
            )

            else -> FaviconBadgeVisualSpec(
                shape = shape,
                plateColor = null,
                borderColor = null,
                insetDp = 0.dp,
                contentColor = colors.ink,
                contentScale = ContentScale.Fit,
            )
        }
    }
    val plateColor = when {
        nonEInkMode -> colors.surfaceSubtle
        colors.isNightMode -> colors.surface
        else -> colors.background
    }
    return FaviconBadgeVisualSpec(
        shape = shape,
        plateColor = plateColor,
        borderColor = colors.border,
        insetDp = 0.dp,
        contentColor = colors.ink,
        contentScale = ContentScale.Fit,
    )
}

internal fun resolveMonogramTypographyMetrics(density: Density): Pair<TextUnit, TextUnit> =
    with(density) { 12.dp.toSp() to 13.dp.toSp() }

@Composable
fun HomeFaviconBadge(
    favicon: FaviconBitmap?,
    monogram: FaviconMonogram,
    nonEInkMode: Boolean,
    modifier: Modifier = Modifier,
) {
    val bitmap = favicon?.bitmap
    val colors = EInkTheme.colors
    val spec = resolveFaviconBadgeVisualSpec(
        hasBitmap = bitmap != null,
        needsLightPlateOnDark = favicon?.needsLightPlateOnDark == true,
        nonEInkMode = nonEInkMode,
        colors = colors,
    )
    Box(
        modifier = modifier
            .size(FAVICON_BADGE_SIZE_DP)
            .clearAndSetSemantics {}
            .clip(spec.shape)
            .then(
                if (spec.plateColor != null) {
                    Modifier.background(spec.plateColor, spec.shape)
                } else {
                    Modifier
                },
            )
            .then(
                if (spec.borderColor != null) {
                    Modifier.border(1.dp, spec.borderColor, spec.shape)
                } else {
                    Modifier
                },
            )
            .padding(spec.insetDp),
        contentAlignment = Alignment.Center,
    ) {
        if (bitmap != null) {
            val imageBitmap = remember(bitmap) { bitmap.asImageBitmap() }
            Image(
                bitmap = imageBitmap,
                contentDescription = null,
                contentScale = spec.contentScale,
                modifier = Modifier.fillMaxSize(),
            )
        } else {
            val letter = monogram.letter
            if (letter != null) {
                val (monogramFontSize, monogramLineHeight) = resolveMonogramTypographyMetrics(LocalDensity.current)
                BasicText(
                    text = letter.toString(),
                    style = EInkTypography.caption.copy(
                        color = spec.contentColor,
                        fontSize = monogramFontSize,
                        lineHeight = monogramLineHeight,
                        fontWeight = FontWeight.Bold,
                        textAlign = TextAlign.Center,
                        platformStyle = PlatformTextStyle(includeFontPadding = false),
                    ),
                    maxLines = 1,
                    softWrap = false,
                )
            } else {
                Canvas(modifier = Modifier.fillMaxSize()) {
                    val w = size.width
                    val h = size.height
                    val strokePx = 1.25.dp.toPx()
                    drawRoundRect(
                        color = spec.contentColor,
                        topLeft = Offset(w * 0.18f, h * 0.14f),
                        size = Size(w * 0.64f, h * 0.72f),
                        cornerRadius = CornerRadius(w * 0.07f, h * 0.07f),
                        style = Stroke(width = strokePx, cap = StrokeCap.Round, join = StrokeJoin.Round),
                    )
                    drawLine(
                        color = spec.contentColor,
                        start = Offset(w * 0.32f, h * 0.39f),
                        end = Offset(w * 0.68f, h * 0.39f),
                        strokeWidth = strokePx,
                        cap = StrokeCap.Round,
                    )
                    drawLine(
                        color = spec.contentColor,
                        start = Offset(w * 0.32f, h * 0.57f),
                        end = Offset(w * 0.68f, h * 0.57f),
                        strokeWidth = strokePx,
                        cap = StrokeCap.Round,
                    )
                }
            }
        }
    }
}

@Composable
private fun FaviconBadgeSampleRow(nonEInkMode: Boolean) {
    val sampleBitmap = remember {
        Bitmap.createBitmap(16, 16, Bitmap.Config.ARGB_8888).apply {
            eraseColor(android.graphics.Color.rgb(210, 72, 42))
        }
    }
    val darkInkBitmap = remember {
        Bitmap.createBitmap(16, 16, Bitmap.Config.ARGB_8888).apply {
            for (y in 4 until 12) {
                for (x in 4 until 12) {
                    setPixel(x, y, android.graphics.Color.BLACK)
                }
            }
        }
    }
    Row(
        modifier = Modifier
            .background(EInkTheme.colors.background)
            .padding(8.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        HomeFaviconBadge(
            favicon = FaviconBitmap(sampleBitmap, needsLightPlateOnDark = false),
            monogram = FaviconMonogram('S'),
            nonEInkMode = nonEInkMode,
        )
        HomeFaviconBadge(
            favicon = FaviconBitmap(darkInkBitmap, needsLightPlateOnDark = true),
            monogram = FaviconMonogram('D'),
            nonEInkMode = nonEInkMode,
        )
        HomeFaviconBadge(
            favicon = null,
            monogram = FaviconMonogram('N'),
            nonEInkMode = nonEInkMode,
        )
        HomeFaviconBadge(
            favicon = null,
            monogram = FaviconMonogram(null),
            nonEInkMode = nonEInkMode,
        )
    }
}

@Preview(showBackground = true)
@Composable
private fun HomeFaviconBadgeEInkDayPreview() {
    EInkTheme(nightModeSetting = NightModeSetting.OFF, nonEInkMode = false) {
        FaviconBadgeSampleRow(nonEInkMode = false)
    }
}

@Preview(showBackground = true)
@Composable
private fun HomeFaviconBadgeEInkNightPreview() {
    EInkTheme(nightModeSetting = NightModeSetting.ON, nonEInkMode = false) {
        FaviconBadgeSampleRow(nonEInkMode = false)
    }
}

@Preview(showBackground = true)
@Composable
private fun HomeFaviconBadgeSepiaLargeFontPreview() {
    val baseDensity = LocalDensity.current
    CompositionLocalProvider(LocalDensity provides Density(baseDensity.density, fontScale = 1.35f)) {
        EInkTheme(
            nightModeSetting = NightModeSetting.OFF,
            nonEInkMode = true,
            lightColorTheme = LightColorTheme.SEPIA,
        ) {
            FaviconBadgeSampleRow(nonEInkMode = true)
        }
    }
}

@Preview(showBackground = true)
@Composable
private fun HomeFaviconBadgeNavyDarkPreview() {
    EInkTheme(
        nightModeSetting = NightModeSetting.ON,
        nonEInkMode = true,
        darkColorTheme = DarkColorTheme.NAVY,
    ) {
        FaviconBadgeSampleRow(nonEInkMode = true)
    }
}
