package com.epod.eink.ui.theme

import android.content.Context
import android.content.SharedPreferences
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.LocalOverscrollConfiguration
import androidx.compose.foundation.background
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.text.selection.LocalTextSelectionColors
import androidx.compose.foundation.text.selection.TextSelectionColors
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.text.PlatformTextStyle
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.sp
import com.epod.eink.ui.font.EInkFontCatalog
import com.epod.eink.ui.font.EInkFontFamily
import com.epod.eink.ui.font.EInkFontSelection
import com.epod.eink.ui.font.EInkFontWeight
import com.epod.eink.ui.font.rememberResolvedComposeFontFamily
import java.util.Locale

enum class NightModeSetting(val storageKey: String) {
    AUTO("auto"),
    OFF("off"),
    ON("on");

    fun resolveNightMode(isSystemDarkTheme: Boolean): Boolean = when (this) {
        AUTO -> isSystemDarkTheme
        OFF -> false
        ON -> true
    }

    companion object {
        const val DEFAULT_PREF_KEY = "night_mode_setting"
        const val LEGACY_PREF_KEY = "night_mode"

        fun fromStorageKey(value: String?): NightModeSetting =
            when (value?.trim()?.lowercase(Locale.US)) {
                "auto" -> AUTO
                "off", "false", "day" -> OFF
                "on", "true", "night" -> ON
                else -> AUTO
            }

        fun readFromPrefs(
            prefs: SharedPreferences,
            settingKey: String = DEFAULT_PREF_KEY,
            legacyBoolKey: String? = LEGACY_PREF_KEY,
        ): NightModeSetting {
            val stored = prefs.getString(settingKey, null)
            if (stored != null) {
                return fromStorageKey(stored)
            }
            if (legacyBoolKey != null && prefs.contains(legacyBoolKey)) {
                return if (prefs.getBoolean(legacyBoolKey, false)) ON else OFF
            }
            return AUTO
        }

        fun writeToPrefs(
            prefs: SharedPreferences,
            setting: NightModeSetting,
            settingKey: String = DEFAULT_PREF_KEY,
            legacyBoolKey: String? = LEGACY_PREF_KEY,
        ) {
            val editor = prefs.edit().putString(settingKey, setting.storageKey)
            if (legacyBoolKey != null) {
                editor.remove(legacyBoolKey)
            }
            editor.apply()
        }
    }
}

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

enum class LightColorTheme(
    val storageKey: String,
    val label: String,
    val colors: EInkColors,
) {
    WHITE("white", "White", DayEInkColors),
    LIGHT_GRAY("light_gray", "Light", EInkColors(Color(0xFFE8E8E6), Color(0xFF1F2022), isNightMode = false)),
    SEPIA("sepia", "Sepia", EInkColors(Color(0xFFF4ECD8), Color(0xFF3B2E22), isNightMode = false));

    companion object {
        const val DEFAULT_PREF_KEY = "light_color_theme"

        fun fromStorageKey(value: String?): LightColorTheme =
            when (value?.trim()?.lowercase(Locale.US)) {
                "white" -> WHITE
                "light_gray", "light" -> LIGHT_GRAY
                "sepia" -> SEPIA
                else -> WHITE
            }

        fun readFromPrefs(
            prefs: SharedPreferences,
            key: String = DEFAULT_PREF_KEY,
        ): LightColorTheme = fromStorageKey(prefs.getString(key, null))

        fun writeToPrefs(
            prefs: SharedPreferences,
            theme: LightColorTheme,
            key: String = DEFAULT_PREF_KEY,
        ) {
            prefs.edit().putString(key, theme.storageKey).apply()
        }
    }
}

enum class DarkColorTheme(
    val storageKey: String,
    val label: String,
    val colors: EInkColors,
) {
    BLACK("black", "Black", NightEInkColors),
    DARK_GRAY("dark_gray", "Dark", EInkColors(Color(0xFF161618), Color(0xFFE3E1DC), isNightMode = true)),
    NAVY("navy", "Navy", EInkColors(Color(0xFF0F1726), Color(0xFFDDE5F2), isNightMode = true));

    companion object {
        const val DEFAULT_PREF_KEY = "dark_color_theme"

        fun fromStorageKey(value: String?): DarkColorTheme =
            when (value?.trim()?.lowercase(Locale.US)) {
                "black" -> BLACK
                "dark_gray" -> DARK_GRAY
                "navy" -> NAVY
                else -> BLACK
            }

        fun readFromPrefs(
            prefs: SharedPreferences,
            key: String = DEFAULT_PREF_KEY,
        ): DarkColorTheme = fromStorageKey(prefs.getString(key, null))

        fun writeToPrefs(
            prefs: SharedPreferences,
            theme: DarkColorTheme,
            key: String = DEFAULT_PREF_KEY,
        ) {
            prefs.edit().putString(key, theme.storageKey).apply()
        }
    }
}

fun resolveEInkColors(
    nightMode: Boolean,
    nonEInkMode: Boolean = false,
    lightTheme: LightColorTheme = LightColorTheme.WHITE,
    darkTheme: DarkColorTheme = DarkColorTheme.BLACK,
): EInkColors = if (!nonEInkMode) {
    if (nightMode) NightEInkColors else DayEInkColors
} else {
    if (nightMode) darkTheme.colors else lightTheme.colors
}

val LocalEInkColors = staticCompositionLocalOf { DayEInkColors }

/**
 * High-legibility typography tuned for 217 PPI E Ink Carta 1300 panels.
 * Uses Medium / SemiBold / Bold weights so thin strokes never drop out.
 */
@Immutable
data class EInkTypographySpec(
    val headerTitle: TextStyle,
    val sectionLabel: TextStyle,
    val episodeTitle: TextStyle,
    val heading: TextStyle,
    val rowTitle: TextStyle,
    val body: TextStyle,
    val button: TextStyle,
    val caption: TextStyle,
    val heroTitle: TextStyle,
)

fun buildEInkTypography(
    selection: EInkFontSelection = EInkFontSelection(),
    userFonts: List<EInkFontFamily> = emptyList(),
    context: Context? = null,
): EInkTypographySpec {
    val resolvedFamily = EInkFontCatalog.resolveOrFallback(
        fontId = selection.fontId,
        userFonts = userFonts,
        fallbackId = EInkFontCatalog.DEFAULT_UI_FONT_ID,
    )
    val composeFontFamily = resolvedFamily.toComposeFontFamily(
        preferredWeight = EInkFontWeight.REGULAR,
        context = context,
    )
    return buildEInkTypography(composeFontFamily)
}

fun buildEInkTypography(composeFontFamily: FontFamily): EInkTypographySpec {
    val noFontPadding = PlatformTextStyle(includeFontPadding = false)

    return EInkTypographySpec(
        headerTitle = TextStyle(
            fontFamily = composeFontFamily,
            fontWeight = FontWeight.Bold,
            fontSize = 16.sp,
            lineHeight = 20.sp,
            letterSpacing = 0.sp,
            platformStyle = noFontPadding,
        ),
        sectionLabel = TextStyle(
            fontFamily = composeFontFamily,
            fontWeight = FontWeight.Bold,
            fontSize = 12.sp,
            lineHeight = 16.sp,
            letterSpacing = 0.8.sp,
            platformStyle = noFontPadding,
        ),
        episodeTitle = TextStyle(
            fontFamily = composeFontFamily,
            fontWeight = FontWeight.Bold,
            fontSize = 18.sp,
            lineHeight = 23.sp,
            platformStyle = noFontPadding,
        ),
        heading = TextStyle(
            fontFamily = composeFontFamily,
            fontWeight = FontWeight.Bold,
            fontSize = 17.sp,
            lineHeight = 22.sp,
            platformStyle = noFontPadding,
        ),
        rowTitle = TextStyle(
            fontFamily = composeFontFamily,
            fontWeight = FontWeight.Bold,
            fontSize = 16.sp,
            lineHeight = 20.sp,
            platformStyle = noFontPadding,
        ),
        body = TextStyle(
            fontFamily = composeFontFamily,
            fontWeight = FontWeight.Medium,
            fontSize = 15.sp,
            lineHeight = 21.sp,
            platformStyle = noFontPadding,
        ),
        button = TextStyle(
            fontFamily = composeFontFamily,
            fontWeight = FontWeight.Bold,
            fontSize = 15.sp,
            lineHeight = 19.sp,
            platformStyle = noFontPadding,
        ),
        caption = TextStyle(
            fontFamily = composeFontFamily,
            fontWeight = FontWeight.SemiBold,
            fontSize = 13.sp,
            lineHeight = 17.sp,
            platformStyle = noFontPadding,
        ),
        heroTitle = TextStyle(
            fontFamily = composeFontFamily,
            fontWeight = FontWeight.Bold,
            fontSize = 26.sp,
            lineHeight = 32.sp,
            letterSpacing = 2.sp,
            platformStyle = noFontPadding,
        ),
    )
}

val DefaultEInkTypography = buildEInkTypography(EInkFontSelection())

val LocalEInkTypography = staticCompositionLocalOf { DefaultEInkTypography }

object EInkTypography {
    val headerTitle: TextStyle
        @Composable get() = LocalEInkTypography.current.headerTitle

    val sectionLabel: TextStyle
        @Composable get() = LocalEInkTypography.current.sectionLabel

    val episodeTitle: TextStyle
        @Composable get() = LocalEInkTypography.current.episodeTitle

    val heading: TextStyle
        @Composable get() = LocalEInkTypography.current.heading

    val rowTitle: TextStyle
        @Composable get() = LocalEInkTypography.current.rowTitle

    val body: TextStyle
        @Composable get() = LocalEInkTypography.current.body

    val button: TextStyle
        @Composable get() = LocalEInkTypography.current.button

    val caption: TextStyle
        @Composable get() = LocalEInkTypography.current.caption

    val heroTitle: TextStyle
        @Composable get() = LocalEInkTypography.current.heroTitle
}

object EInkTheme {
    val colors: EInkColors
        @Composable get() = LocalEInkColors.current

    val typography: EInkTypographySpec
        @Composable get() = LocalEInkTypography.current
}

@Composable
fun rememberIsNightMode(setting: NightModeSetting): Boolean =
    setting.resolveNightMode(isSystemInDarkTheme())

/**
 * Lightweight pre-ready splash surface that resolves palette colors directly without reading
 * `CustomFontStore` or building `EInkTypography` on the Main thread during Frame 1.
 */
@Composable
fun EInkBootstrapSplash(
    nightModeSetting: NightModeSetting,
    nonEInkMode: Boolean,
    lightColorTheme: LightColorTheme,
    darkColorTheme: DarkColorTheme,
    onApplySystemBars: (nightMode: Boolean, backgroundArgb: Int) -> Unit = { _, _ -> },
    modifier: Modifier = Modifier,
) {
    val colors = resolveEInkColors(
        nightMode = rememberIsNightMode(nightModeSetting),
        nonEInkMode = nonEInkMode,
        lightTheme = lightColorTheme,
        darkTheme = darkColorTheme,
    )
    val bgArgb = colors.background.toArgb()
    LaunchedEffect(colors.isNightMode, bgArgb) {
        onApplySystemBars(colors.isNightMode, bgArgb)
    }
    Box(
        modifier = modifier
            .fillMaxSize()
            .background(colors.background),
    )
}

@Composable
fun EInkTheme(
    nightModeSetting: NightModeSetting,
    nonEInkMode: Boolean = false,
    lightColorTheme: LightColorTheme = LightColorTheme.WHITE,
    darkColorTheme: DarkColorTheme = DarkColorTheme.BLACK,
    uiFontSelection: EInkFontSelection = EInkFontSelection(),
    userFonts: List<EInkFontFamily> = emptyList(),
    customFontGeneration: Long = 0L,
    content: @Composable () -> Unit,
) {
    EInkTheme(
        nightMode = rememberIsNightMode(nightModeSetting),
        nonEInkMode = nonEInkMode,
        lightColorTheme = lightColorTheme,
        darkColorTheme = darkColorTheme,
        uiFontSelection = uiFontSelection,
        userFonts = userFonts,
        customFontGeneration = customFontGeneration,
        content = content,
    )
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
fun EInkTheme(
    nightMode: Boolean,
    nonEInkMode: Boolean = false,
    lightColorTheme: LightColorTheme = LightColorTheme.WHITE,
    darkColorTheme: DarkColorTheme = DarkColorTheme.BLACK,
    uiFontSelection: EInkFontSelection = EInkFontSelection(),
    userFonts: List<EInkFontFamily> = emptyList(),
    customFontGeneration: Long = 0L,
    content: @Composable () -> Unit,
) {
    val palette = resolveEInkColors(
        nightMode = nightMode,
        nonEInkMode = nonEInkMode,
        lightTheme = lightColorTheme,
        darkTheme = darkColorTheme,
    )
    val resolvedUiFamily = remember(uiFontSelection.fontId, userFonts, customFontGeneration) {
        EInkFontCatalog.resolveOrFallback(
            fontId = uiFontSelection.fontId,
            userFonts = userFonts,
            fallbackId = EInkFontCatalog.DEFAULT_UI_FONT_ID,
        )
    }
    val composeFontFamily = rememberResolvedComposeFontFamily(
        family = resolvedUiFamily,
        preferredWeight = EInkFontWeight.REGULAR,
        customFontGeneration = customFontGeneration,
    )
    val typographySpec = remember(composeFontFamily) {
        buildEInkTypography(composeFontFamily)
    }
    val selectionColors = remember(palette.ink) {
        TextSelectionColors(
            handleColor = palette.ink,
            backgroundColor = palette.ink.copy(alpha = 0.25f),
        )
    }
    CompositionLocalProvider(
        LocalEInkColors provides palette,
        LocalEInkTypography provides typographySpec,
        LocalTextSelectionColors provides selectionColors,
        LocalOverscrollConfiguration provides null,
    ) {
        content()
    }
}
