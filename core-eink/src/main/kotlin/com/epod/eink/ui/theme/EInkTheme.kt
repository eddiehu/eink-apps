package com.epod.eink.ui.theme

import android.content.Context
import android.content.SharedPreferences
import android.provider.Settings
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.LocalOverscrollConfiguration
import androidx.compose.foundation.OverscrollConfiguration
import androidx.compose.foundation.background
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.text.selection.LocalTextSelectionColors
import androidx.compose.foundation.text.selection.TextSelectionColors
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalInspectionMode
import androidx.compose.ui.text.PlatformTextStyle
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.epod.eink.ui.font.EInkFontCatalog
import com.epod.eink.ui.font.EInkFontFamily
import com.epod.eink.ui.font.EInkFontSelection
import com.epod.eink.ui.font.EInkFontWeight
import com.epod.eink.ui.font.EInkUiFontScale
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
    val surface: Color = background,
    val surfaceSubtle: Color = background,
    val surfaceElevated: Color = surface,
    val edgeHighlight: Color = Color.Transparent,
    val inkSecondary: Color = ink,
    val inkDisabled: Color = ink,
    val divider: Color = ink,
    val border: Color = ink,
    val borderDisabled: Color = ink,
    val trackUnfilled: Color = background,
    val accent: Color = ink,
    val onAccent: Color = background,
    val danger: Color = ink,
    val onDanger: Color = background,
    val scrim: Color = Color.Transparent,
    val pressOverlay: Color = Color.Transparent,
) {
    fun shadowTint(): Color = Color.Black.copy(alpha = if (isNightMode) 0.65f else 0.18f)
}

fun resolveEInkShadowTint(colors: EInkColors): Color = colors.shadowTint()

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
    WHITE(
        storageKey = "white",
        label = "White",
        colors = EInkColors(
            background = Color(0xFFFFFFFF),
            ink = Color(0xFF141413),
            isNightMode = false,
            surface = Color(0xFFF6F5F3),
            surfaceSubtle = Color(0xFFECEAE6),
            surfaceElevated = Color(0xFFFFFFFF),
            edgeHighlight = Color(0xB3FFFFFF),
            inkSecondary = Color(0xFF595754),
            inkDisabled = Color(0xFF9B9893),
            divider = Color(0xFFE2E0DC),
            border = Color(0xFFC4C1BB),
            borderDisabled = Color(0xFFDEDCD8),
            trackUnfilled = Color(0xFFE4E2DE),
            accent = Color(0xFFB44C2E),
            onAccent = Color(0xFFFFFFFF),
            danger = Color(0xFFB83227),
            onDanger = Color(0xFFFFFFFF),
            scrim = Color(0x5C000000),
            pressOverlay = Color(0x1A141413),
        ),
    ),
    LIGHT_GRAY(
        storageKey = "light_gray",
        label = "Light",
        colors = EInkColors(
            background = Color(0xFFE8E8E6),
            ink = Color(0xFF1F2022),
            isNightMode = false,
            surface = Color(0xFFF2F2F0),
            surfaceSubtle = Color(0xFFDCDCD8),
            surfaceElevated = Color(0xFFFAFAF8),
            edgeHighlight = Color(0x8CFFFFFF),
            inkSecondary = Color(0xFF555659),
            inkDisabled = Color(0xFF8E8F91),
            divider = Color(0xFFCFCFCC),
            border = Color(0xFFADAEAA),
            borderDisabled = Color(0xFFC8C8C4),
            trackUnfilled = Color(0xFFD2D2CE),
            accent = Color(0xFFA64428),
            onAccent = Color(0xFFFFFFFF),
            danger = Color(0xFFAE2D24),
            onDanger = Color(0xFFFFFFFF),
            scrim = Color(0x5C000000),
            pressOverlay = Color(0x1A1F2022),
        ),
    ),
    SEPIA(
        storageKey = "sepia",
        label = "Sepia",
        colors = EInkColors(
            background = Color(0xFFF4ECD8),
            ink = Color(0xFF3B2E22),
            isNightMode = false,
            surface = Color(0xFFFBF5E6),
            surfaceSubtle = Color(0xFFE8DEC4),
            surfaceElevated = Color(0xFFFFFDF5),
            edgeHighlight = Color(0x99FFFFFF),
            inkSecondary = Color(0xFF6B5846),
            inkDisabled = Color(0xFFA08E7A),
            divider = Color(0xFFDDD1B5),
            border = Color(0xFFBFB08F),
            borderDisabled = Color(0xFFD7CAAF),
            trackUnfilled = Color(0xFFE1D6BC),
            accent = Color(0xFFA84924),
            onAccent = Color(0xFFFFFBF4),
            danger = Color(0xFFB23026),
            onDanger = Color(0xFFFFFBF4),
            scrim = Color(0x5C000000),
            pressOverlay = Color(0x1A3B2E22),
        ),
    );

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
    BLACK(
        storageKey = "black",
        label = "Black",
        colors = EInkColors(
            background = Color(0xFF000000),
            ink = Color(0xFFE0E0E0),
            isNightMode = true,
            surface = Color(0xFF121214),
            surfaceSubtle = Color(0xFF1E1E22),
            surfaceElevated = Color(0xFF1C1C20),
            edgeHighlight = Color(0x1AFFFFFF),
            inkSecondary = Color(0xFF9A9A9E),
            inkDisabled = Color(0xFF5E5E63),
            divider = Color(0xFF26262A),
            border = Color(0xFF3E3E44),
            borderDisabled = Color(0xFF2A2A2F),
            trackUnfilled = Color(0xFF28282D),
            accent = Color(0xFFDF5F42),
            onAccent = Color(0xFF160806),
            danger = Color(0xFFE56B63),
            onDanger = Color(0xFF180807),
            scrim = Color(0x8C000000),
            pressOverlay = Color(0x1FE0E0E0),
        ),
    ),
    DARK_GRAY(
        storageKey = "dark_gray",
        label = "Dark",
        colors = EInkColors(
            background = Color(0xFF161618),
            ink = Color(0xFFE3E1DC),
            isNightMode = true,
            surface = Color(0xFF212124),
            surfaceSubtle = Color(0xFF2C2C30),
            surfaceElevated = Color(0xFF2B2B30),
            edgeHighlight = Color(0x1AFFFFFF),
            inkSecondary = Color(0xFFA29F99),
            inkDisabled = Color(0xFF686662),
            divider = Color(0xFF2E2E32),
            border = Color(0xFF48484E),
            borderDisabled = Color(0xFF333338),
            trackUnfilled = Color(0xFF303036),
            accent = Color(0xFFCCA038),
            onAccent = Color(0xFF171206),
            danger = Color(0xFFE87068),
            onDanger = Color(0xFF190908),
            scrim = Color(0x8C000000),
            pressOverlay = Color(0x1FE3E1DC),
        ),
    ),
    NAVY(
        storageKey = "navy",
        label = "Navy",
        colors = EInkColors(
            background = Color(0xFF0F1726),
            ink = Color(0xFFDDE5F2),
            isNightMode = true,
            surface = Color(0xFF182338),
            surfaceSubtle = Color(0xFF22304A),
            surfaceElevated = Color(0xFF22314D),
            edgeHighlight = Color(0x1CDDE5F2),
            inkSecondary = Color(0xFF97A7C2),
            inkDisabled = Color(0xFF5D6D87),
            divider = Color(0xFF25344E),
            border = Color(0xFF3B4F72),
            borderDisabled = Color(0xFF2A3A56),
            trackUnfilled = Color(0xFF263652),
            accent = Color(0xFF6CB2F0),
            onAccent = Color(0xFF091524),
            danger = Color(0xFFEC7470),
            onDanger = Color(0xFF1C0A0A),
            scrim = Color(0x8C000000),
            pressOverlay = Color(0x1FDDE5F2),
        ),
    );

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

@Immutable
data class EInkStyle(
    val isTonal: Boolean,
    val controlBorderWidth: Dp,
    val subtleBorderWidth: Dp,
    val barDividerWidth: Dp,
    val trackBorderWidth: Dp,
    val dropdownHaloWidth: Dp,
    val barShadowElevation: Dp,
    val buttonShadowElevation: Dp,
    val overlayShadowElevation: Dp,
    val useNativeCursorBlink: Boolean,
    val usePressIndication: Boolean,
    val useOverscroll: Boolean,
    val useAnimations: Boolean = false,
) {
    val dropdownShadowElevation: Dp
        get() = overlayShadowElevation
}

val StrictEInkStyle = EInkStyle(
    isTonal = false,
    controlBorderWidth = 2.dp,
    subtleBorderWidth = 1.5.dp,
    barDividerWidth = 2.dp,
    trackBorderWidth = 1.5.dp,
    dropdownHaloWidth = 2.dp,
    barShadowElevation = 0.dp,
    buttonShadowElevation = 0.dp,
    overlayShadowElevation = 0.dp,
    useNativeCursorBlink = false,
    usePressIndication = false,
    useOverscroll = false,
    useAnimations = false,
)

val TonalNonEInkStyle = EInkStyle(
    isTonal = true,
    controlBorderWidth = 1.dp,
    subtleBorderWidth = 1.dp,
    barDividerWidth = 0.5.dp,
    trackBorderWidth = 0.dp,
    dropdownHaloWidth = 0.dp,
    barShadowElevation = 0.dp,
    buttonShadowElevation = 0.dp,
    overlayShadowElevation = 6.dp,
    useNativeCursorBlink = true,
    usePressIndication = true,
    useOverscroll = true,
    useAnimations = true,
)

fun resolveEInkStyle(nonEInkMode: Boolean): EInkStyle =
    if (nonEInkMode) TonalNonEInkStyle else StrictEInkStyle

val LocalEInkStyle = staticCompositionLocalOf { StrictEInkStyle }

val LocalEInkAnimationsEnabled = staticCompositionLocalOf { false }

internal fun resolveEInkAnimationsEnabled(
    useAnimations: Boolean,
    animatorDurationScale: Float,
): Boolean = useAnimations && animatorDurationScale > 0f

internal fun readAnimatorDurationScale(context: Context): Float =
    runCatching {
        Settings.Global.getFloat(
            context.contentResolver,
            Settings.Global.ANIMATOR_DURATION_SCALE,
            1f,
        )
    }.getOrDefault(1f)

@Composable
private fun rememberEInkAnimationsEnabled(useAnimations: Boolean): Boolean {
    if (!useAnimations) return false
    if (LocalInspectionMode.current) return true
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    var animatorScaleEnabled by remember(context) {
        mutableStateOf(readAnimatorDurationScale(context) > 0f)
    }
    DisposableEffect(lifecycleOwner, context) {
        animatorScaleEnabled = readAnimatorDurationScale(context) > 0f
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                animatorScaleEnabled = readAnimatorDurationScale(context) > 0f
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }
    return animatorScaleEnabled
}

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
    relaxedWeights: Boolean = false,
): EInkTypographySpec {
    val resolvedFamily = EInkFontCatalog.resolveSelectableOrFallback(
        fontId = selection.fontId,
        userFonts = userFonts,
        fallbackId = EInkFontCatalog.DEFAULT_UI_FONT_ID,
    )
    val composeFontFamily = resolvedFamily.toComposeFontFamily(
        preferredWeight = EInkFontWeight.REGULAR,
        context = context,
        preferredWidthPercent = selection.widthPercent,
    )
    return buildEInkTypography(composeFontFamily, relaxedWeights = relaxedWeights)
}

fun buildEInkTypography(
    composeFontFamily: FontFamily,
    relaxedWeights: Boolean = false,
): EInkTypographySpec {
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
            fontWeight = if (relaxedWeights) FontWeight.Normal else FontWeight.Medium,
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
            fontWeight = if (relaxedWeights) FontWeight.Medium else FontWeight.SemiBold,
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

const val MIN_EFFECTIVE_FONT_SCALE = 0.75f
const val MAX_EFFECTIVE_FONT_SCALE = 2.0f

fun computeEffectiveUiFontScale(
    systemFontScale: Float,
    uiFontScale: Float,
): Float {
    val safeSystem = systemFontScale.takeIf { it.isFinite() && it > 0f } ?: 1f
    val safeUi = uiFontScale.takeIf { it.isFinite() && it > 0f } ?: 1f
    return (safeSystem * safeUi).coerceIn(MIN_EFFECTIVE_FONT_SCALE, MAX_EFFECTIVE_FONT_SCALE)
}

val LocalUiFontScale = staticCompositionLocalOf { 1f }
val LocalSystemFontScale = staticCompositionLocalOf<Float?> { null }

object EInkTheme {
    val colors: EInkColors
        @Composable get() = LocalEInkColors.current

    val style: EInkStyle
        @Composable get() = LocalEInkStyle.current

    val animationsEnabled: Boolean
        @Composable get() = LocalEInkAnimationsEnabled.current

    val typography: EInkTypographySpec
        @Composable get() = LocalEInkTypography.current

    val uiFontScale: Float
        @Composable get() = LocalUiFontScale.current

    val systemFontScale: Float
        @Composable get() = LocalSystemFontScale.current ?: LocalDensity.current.fontScale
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
    uiFontScalePercent: Int? = null,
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
        uiFontScalePercent = uiFontScalePercent,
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
    uiFontScalePercent: Int? = null,
    content: @Composable () -> Unit,
) {
    val style = resolveEInkStyle(nonEInkMode)
    val animationsEnabled = rememberEInkAnimationsEnabled(style.useAnimations)
    val palette = resolveEInkColors(
        nightMode = nightMode,
        nonEInkMode = nonEInkMode,
        lightTheme = lightColorTheme,
        darkTheme = darkColorTheme,
    )
    val resolvedUiFamily = remember(uiFontSelection.fontId, userFonts, customFontGeneration) {
        EInkFontCatalog.resolveSelectableOrFallback(
            fontId = uiFontSelection.fontId,
            userFonts = userFonts,
            fallbackId = EInkFontCatalog.DEFAULT_UI_FONT_ID,
        )
    }
    val composeFontFamily = rememberResolvedComposeFontFamily(
        family = resolvedUiFamily,
        preferredWeight = EInkFontWeight.REGULAR,
        customFontGeneration = customFontGeneration,
        preferredWidthPercent = uiFontSelection.widthPercent,
    )
    val typographySpec = remember(composeFontFamily, nonEInkMode) {
        buildEInkTypography(composeFontFamily, relaxedWeights = nonEInkMode)
    }
    val selectionColors = remember(palette.accent) {
        TextSelectionColors(
            handleColor = palette.accent,
            backgroundColor = palette.accent.copy(alpha = 0.25f),
        )
    }
    val overscrollConfig = remember(style.useOverscroll, palette.inkSecondary) {
        if (style.useOverscroll) {
            OverscrollConfiguration(glowColor = palette.inkSecondary.copy(alpha = 0.25f))
        } else {
            null
        }
    }
    val currentDensity = LocalDensity.current
    val hostSystemFontScale = LocalSystemFontScale.current ?: currentDensity.fontScale
    val uiFontScale = uiFontScalePercent?.let(EInkUiFontScale::percentToScale) ?: LocalUiFontScale.current
    val effectiveFontScale = computeEffectiveUiFontScale(
        systemFontScale = hostSystemFontScale,
        uiFontScale = uiFontScale,
    )
    val scaledDensity = remember(currentDensity, effectiveFontScale) {
        if (effectiveFontScale == currentDensity.fontScale) {
            currentDensity
        } else {
            Density(density = currentDensity.density, fontScale = effectiveFontScale)
        }
    }
    CompositionLocalProvider(
        LocalEInkColors provides palette,
        LocalEInkStyle provides style,
        LocalEInkAnimationsEnabled provides animationsEnabled,
        LocalEInkTypography provides typographySpec,
        LocalTextSelectionColors provides selectionColors,
        LocalOverscrollConfiguration provides overscrollConfig,
        LocalDensity provides scaledDensity,
        LocalSystemFontScale provides hostSystemFontScale,
        LocalUiFontScale provides uiFontScale,
    ) {
        content()
    }
}
