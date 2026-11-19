package com.epod.eink.ui.theme

import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.LocalOverscrollConfiguration
import androidx.compose.foundation.text.selection.LocalTextSelectionColors
import androidx.compose.foundation.text.selection.TextSelectionColors
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.remember
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.PlatformTextStyle
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.sp

@Immutable
data class EInkColors(
    val background: Color,
    val ink: Color,
    val isNightMode: Boolean,
)

val DayEInkColors = EInkColors(
    background = Color(0xFFFFFFFF),
    ink = Color(0xFF000000),
    isNightMode = false,
)

val NightEInkColors = EInkColors(
    background = Color(0xFF000000),
    ink = Color(0xFFFFFFFF),
    isNightMode = true,
)

val LocalEInkColors = staticCompositionLocalOf { DayEInkColors }

/**
 * High-legibility typography tuned for 217 PPI E Ink Carta 1300 panels.
 * Uses Medium / SemiBold / Bold weights so thin strokes never drop out.
 */
object EInkTypography {
    private val noFontPadding = PlatformTextStyle(includeFontPadding = false)

    val headerTitle = TextStyle(
        fontFamily = FontFamily.SansSerif,
        fontWeight = FontWeight.Bold,
        fontSize = 16.sp,
        lineHeight = 20.sp,
        letterSpacing = 0.sp,
        platformStyle = noFontPadding,
    )

    val sectionLabel = TextStyle(
        fontFamily = FontFamily.SansSerif,
        fontWeight = FontWeight.Bold,
        fontSize = 12.sp,
        lineHeight = 16.sp,
        letterSpacing = 0.8.sp,
        platformStyle = noFontPadding,
    )

    val podcastLabel = sectionLabel

    val episodeTitle = TextStyle(
        fontFamily = FontFamily.SansSerif,
        fontWeight = FontWeight.Bold,
        fontSize = 18.sp,
        lineHeight = 23.sp,
        platformStyle = noFontPadding,
    )

    val heading = TextStyle(
        fontFamily = FontFamily.SansSerif,
        fontWeight = FontWeight.Bold,
        fontSize = 17.sp,
        lineHeight = 22.sp,
        platformStyle = noFontPadding,
    )

    val rowTitle = TextStyle(
        fontFamily = FontFamily.SansSerif,
        fontWeight = FontWeight.Bold,
        fontSize = 16.sp,
        lineHeight = 20.sp,
        platformStyle = noFontPadding,
    )

    val body = TextStyle(
        fontFamily = FontFamily.SansSerif,
        fontWeight = FontWeight.Medium,
        fontSize = 15.sp,
        lineHeight = 21.sp,
        platformStyle = noFontPadding,
    )

    val button = TextStyle(
        fontFamily = FontFamily.SansSerif,
        fontWeight = FontWeight.Bold,
        fontSize = 15.sp,
        lineHeight = 19.sp,
        platformStyle = noFontPadding,
    )

    val caption = TextStyle(
        fontFamily = FontFamily.SansSerif,
        fontWeight = FontWeight.SemiBold,
        fontSize = 13.sp,
        lineHeight = 17.sp,
        platformStyle = noFontPadding,
    )

    val heroTitle = TextStyle(
        fontFamily = FontFamily.SansSerif,
        fontWeight = FontWeight.Bold,
        fontSize = 26.sp,
        lineHeight = 32.sp,
        letterSpacing = 2.sp,
        platformStyle = noFontPadding,
    )
}

object EInkTheme {
    val colors: EInkColors
        @Composable get() = LocalEInkColors.current
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
fun EInkTheme(
    nightMode: Boolean,
    content: @Composable () -> Unit,
) {
    val palette = if (nightMode) NightEInkColors else DayEInkColors
    val selectionColors = remember(palette.ink) {
        TextSelectionColors(
            handleColor = palette.ink,
            backgroundColor = palette.ink.copy(alpha = 0.25f),
        )
    }
    CompositionLocalProvider(
        LocalEInkColors provides palette,
        LocalTextSelectionColors provides selectionColors,
        LocalOverscrollConfiguration provides null,
    ) {
        content()
    }
}
