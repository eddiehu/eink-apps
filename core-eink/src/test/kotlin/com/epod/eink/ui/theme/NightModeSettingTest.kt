package com.epod.eink.ui.theme

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.epod.eink.security.EphemeralMemorySharedPreferences
import com.epod.eink.ui.components.EInkButtonTone
import com.epod.eink.ui.components.EInkSelectionRowColors
import com.epod.eink.ui.components.resolveEInkButtonVisuals
import com.epod.eink.ui.components.resolveEInkSelectionRowColors
import com.epod.eink.ui.font.EInkFontCatalog
import com.epod.eink.ui.font.EInkFontWeight
import com.epod.eink.ui.font.categoryFallbackComposeFontFamily
import kotlin.math.pow
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class NightModeSettingTest {

    @Test
    fun `resolveNightMode follows system dark theme only for AUTO`() {
        assertFalse(NightModeSetting.AUTO.resolveNightMode(isSystemDarkTheme = false))
        assertTrue(NightModeSetting.AUTO.resolveNightMode(isSystemDarkTheme = true))

        assertFalse(NightModeSetting.OFF.resolveNightMode(isSystemDarkTheme = false))
        assertFalse(NightModeSetting.OFF.resolveNightMode(isSystemDarkTheme = true))

        assertTrue(NightModeSetting.ON.resolveNightMode(isSystemDarkTheme = false))
        assertTrue(NightModeSetting.ON.resolveNightMode(isSystemDarkTheme = true))
    }

    @Test
    fun `fromStorageKey parses canonical, legacy, whitespace, and fallback values`() {
        assertEquals(NightModeSetting.AUTO, NightModeSetting.fromStorageKey("auto"))
        assertEquals(NightModeSetting.AUTO, NightModeSetting.fromStorageKey(" AUTO "))

        assertEquals(NightModeSetting.OFF, NightModeSetting.fromStorageKey("off"))
        assertEquals(NightModeSetting.OFF, NightModeSetting.fromStorageKey("false"))
        assertEquals(NightModeSetting.OFF, NightModeSetting.fromStorageKey(" Day "))

        assertEquals(NightModeSetting.ON, NightModeSetting.fromStorageKey("on"))
        assertEquals(NightModeSetting.ON, NightModeSetting.fromStorageKey("TRUE"))
        assertEquals(NightModeSetting.ON, NightModeSetting.fromStorageKey(" night "))

        assertEquals(NightModeSetting.AUTO, NightModeSetting.fromStorageKey(""))
        assertEquals(NightModeSetting.AUTO, NightModeSetting.fromStorageKey("sepia"))
        assertEquals(NightModeSetting.AUTO, NightModeSetting.fromStorageKey(null))
    }

    @Test
    fun `readFromPrefs defaults to AUTO, migrates legacy boolean, and prefers explicit setting`() {
        val freshPrefs = EphemeralMemorySharedPreferences()
        assertEquals(NightModeSetting.AUTO, NightModeSetting.readFromPrefs(freshPrefs))

        val legacyTruePrefs = EphemeralMemorySharedPreferences().apply {
            edit().putBoolean(NightModeSetting.LEGACY_PREF_KEY, true).commit()
        }
        assertEquals(NightModeSetting.ON, NightModeSetting.readFromPrefs(legacyTruePrefs))

        val legacyFalsePrefs = EphemeralMemorySharedPreferences().apply {
            edit().putBoolean(NightModeSetting.LEGACY_PREF_KEY, false).commit()
        }
        assertEquals(NightModeSetting.OFF, NightModeSetting.readFromPrefs(legacyFalsePrefs))

        val overridePrefs = EphemeralMemorySharedPreferences().apply {
            edit()
                .putBoolean(NightModeSetting.LEGACY_PREF_KEY, true)
                .putString(NightModeSetting.DEFAULT_PREF_KEY, "auto")
                .commit()
        }
        assertEquals(NightModeSetting.AUTO, NightModeSetting.readFromPrefs(overridePrefs))

        val ignoredLegacyPrefs = EphemeralMemorySharedPreferences().apply {
            edit().putBoolean(NightModeSetting.LEGACY_PREF_KEY, true).commit()
        }
        assertEquals(
            NightModeSetting.AUTO,
            NightModeSetting.readFromPrefs(ignoredLegacyPrefs, legacyBoolKey = null),
        )
    }

    @Test
    fun `writeToPrefs persists storageKey and clears legacy boolean key`() {
        val prefs = EphemeralMemorySharedPreferences().apply {
            edit().putBoolean(NightModeSetting.LEGACY_PREF_KEY, true).commit()
        }

        NightModeSetting.writeToPrefs(prefs, NightModeSetting.OFF)
        assertEquals("off", prefs.getString(NightModeSetting.DEFAULT_PREF_KEY, null))
        assertFalse(prefs.contains(NightModeSetting.LEGACY_PREF_KEY))
        assertEquals(NightModeSetting.OFF, NightModeSetting.readFromPrefs(prefs))

        NightModeSetting.writeToPrefs(prefs, NightModeSetting.AUTO)
        assertEquals("auto", prefs.getString(NightModeSetting.DEFAULT_PREF_KEY, null))
        assertEquals(NightModeSetting.AUTO, NightModeSetting.readFromPrefs(prefs))

        val keepLegacyPrefs = EphemeralMemorySharedPreferences().apply {
            edit().putBoolean(NightModeSetting.LEGACY_PREF_KEY, true).commit()
        }
        NightModeSetting.writeToPrefs(keepLegacyPrefs, NightModeSetting.ON, legacyBoolKey = null)
        assertEquals("on", keepLegacyPrefs.getString(NightModeSetting.DEFAULT_PREF_KEY, null))
        assertTrue(keepLegacyPrefs.contains(NightModeSetting.LEGACY_PREF_KEY))
    }

    @Test
    fun `LightColorTheme and DarkColorTheme parse storage keys and persist to prefs`() {
        assertEquals(
            listOf(LightColorTheme.WHITE, LightColorTheme.LIGHT_GRAY, LightColorTheme.SEPIA),
            LightColorTheme.entries,
        )
        assertEquals("Light", LightColorTheme.LIGHT_GRAY.label)

        assertEquals(LightColorTheme.WHITE, LightColorTheme.fromStorageKey(null))
        assertEquals(LightColorTheme.WHITE, LightColorTheme.fromStorageKey(""))
        assertEquals(LightColorTheme.WHITE, LightColorTheme.fromStorageKey("unknown"))
        assertEquals(LightColorTheme.WHITE, LightColorTheme.fromStorageKey(" WHITE "))
        assertEquals(LightColorTheme.SEPIA, LightColorTheme.fromStorageKey("sepia"))
        assertEquals(LightColorTheme.LIGHT_GRAY, LightColorTheme.fromStorageKey("LIGHT_GRAY"))
        assertEquals(LightColorTheme.LIGHT_GRAY, LightColorTheme.fromStorageKey(" light "))

        assertEquals(DarkColorTheme.BLACK, DarkColorTheme.fromStorageKey(null))
        assertEquals(DarkColorTheme.BLACK, DarkColorTheme.fromStorageKey(""))
        assertEquals(DarkColorTheme.BLACK, DarkColorTheme.fromStorageKey("unknown"))
        assertEquals(DarkColorTheme.BLACK, DarkColorTheme.fromStorageKey(" black "))
        assertEquals(DarkColorTheme.DARK_GRAY, DarkColorTheme.fromStorageKey("DARK_GRAY"))
        assertEquals("Dark", DarkColorTheme.DARK_GRAY.label)
        assertEquals(DarkColorTheme.NAVY, DarkColorTheme.fromStorageKey(" navy "))

        val prefs = EphemeralMemorySharedPreferences()
        assertEquals(LightColorTheme.WHITE, LightColorTheme.readFromPrefs(prefs))
        assertEquals(DarkColorTheme.BLACK, DarkColorTheme.readFromPrefs(prefs))

        LightColorTheme.writeToPrefs(prefs, LightColorTheme.SEPIA)
        DarkColorTheme.writeToPrefs(prefs, DarkColorTheme.NAVY)
        assertEquals("sepia", prefs.getString(LightColorTheme.DEFAULT_PREF_KEY, null))
        assertEquals("navy", prefs.getString(DarkColorTheme.DEFAULT_PREF_KEY, null))
        assertEquals(LightColorTheme.SEPIA, LightColorTheme.readFromPrefs(prefs))
        assertEquals(DarkColorTheme.NAVY, DarkColorTheme.readFromPrefs(prefs))

        prefs.edit()
            .putString(LightColorTheme.DEFAULT_PREF_KEY, "invalid_light")
            .putString(DarkColorTheme.DEFAULT_PREF_KEY, "invalid_dark")
            .apply()
        assertEquals(LightColorTheme.WHITE, LightColorTheme.readFromPrefs(prefs))
        assertEquals(DarkColorTheme.BLACK, DarkColorTheme.readFromPrefs(prefs))
    }

    @Test
    fun `resolveEInkColors enforces pure B&W when nonEInkMode is false and applies themes when true`() {
        // E-Ink mode (nonEInkMode = false): custom themes must be ignored and all semantic tokens collapse to 2-token B&W
        val dayResolved = resolveEInkColors(
            nightMode = false,
            nonEInkMode = false,
            lightTheme = LightColorTheme.SEPIA,
            darkTheme = DarkColorTheme.NAVY,
        )
        assertEquals(DayEInkColors, dayResolved)
        assertEquals(dayResolved.background, dayResolved.surface)
        assertEquals(dayResolved.background, dayResolved.surfaceSubtle)
        assertEquals(dayResolved.ink, dayResolved.inkSecondary)
        assertEquals(dayResolved.ink, dayResolved.inkDisabled)
        assertEquals(dayResolved.ink, dayResolved.divider)
        assertEquals(dayResolved.ink, dayResolved.border)
        assertEquals(dayResolved.ink, dayResolved.borderDisabled)
        assertEquals(dayResolved.background, dayResolved.trackUnfilled)
        assertEquals(dayResolved.ink, dayResolved.accent)
        assertEquals(dayResolved.background, dayResolved.onAccent)
        assertEquals(dayResolved.ink, dayResolved.danger)
        assertEquals(dayResolved.background, dayResolved.onDanger)
        assertEquals(Color.Transparent, dayResolved.scrim)
        assertEquals(Color.Transparent, dayResolved.pressOverlay)

        val nightResolved = resolveEInkColors(
            nightMode = true,
            nonEInkMode = false,
            lightTheme = LightColorTheme.LIGHT_GRAY,
            darkTheme = DarkColorTheme.DARK_GRAY,
        )
        assertEquals(NightEInkColors, nightResolved)
        assertEquals(nightResolved.background, nightResolved.surface)
        assertEquals(nightResolved.background, nightResolved.surfaceSubtle)
        assertEquals(nightResolved.ink, nightResolved.inkSecondary)
        assertEquals(nightResolved.ink, nightResolved.inkDisabled)
        assertEquals(nightResolved.ink, nightResolved.divider)
        assertEquals(nightResolved.ink, nightResolved.border)
        assertEquals(nightResolved.ink, nightResolved.borderDisabled)
        assertEquals(nightResolved.background, nightResolved.trackUnfilled)
        assertEquals(nightResolved.ink, nightResolved.accent)
        assertEquals(nightResolved.background, nightResolved.onAccent)
        assertEquals(nightResolved.ink, nightResolved.danger)
        assertEquals(nightResolved.background, nightResolved.onDanger)
        assertEquals(Color.Transparent, nightResolved.scrim)
        assertEquals(Color.Transparent, nightResolved.pressOverlay)

        // Non E-Ink mode (nonEInkMode = true): resolves active light/dark theme
        for (lightTheme in LightColorTheme.entries) {
            val resolved = resolveEInkColors(
                nightMode = false,
                nonEInkMode = true,
                lightTheme = lightTheme,
                darkTheme = DarkColorTheme.NAVY,
            )
            assertEquals(lightTheme.colors, resolved)
            assertFalse(resolved.isNightMode)
        }
        for (darkTheme in DarkColorTheme.entries) {
            val resolved = resolveEInkColors(
                nightMode = true,
                nonEInkMode = true,
                lightTheme = LightColorTheme.SEPIA,
                darkTheme = darkTheme,
            )
            assertEquals(darkTheme.colors, resolved)
            assertTrue(resolved.isNightMode)
        }

        // Exact palette hex verification
        assertEquals(Color(0xFFFFFFFF), LightColorTheme.WHITE.colors.background)
        assertEquals(Color(0xFF141413), LightColorTheme.WHITE.colors.ink)
        assertEquals(Color(0xFFB44C2E), LightColorTheme.WHITE.colors.accent)
        assertEquals(Color(0xFFF4ECD8), LightColorTheme.SEPIA.colors.background)
        assertEquals(Color(0xFF3B2E22), LightColorTheme.SEPIA.colors.ink)
        assertEquals(Color(0xFFE8E8E6), LightColorTheme.LIGHT_GRAY.colors.background)
        assertEquals(Color(0xFF1F2022), LightColorTheme.LIGHT_GRAY.colors.ink)
        assertEquals(Color(0xFF000000), DarkColorTheme.BLACK.colors.background)
        assertEquals(Color(0xFFE0E0E0), DarkColorTheme.BLACK.colors.ink)
        assertEquals(Color(0xFFDF5F42), DarkColorTheme.BLACK.colors.accent)
        assertEquals(Color(0xFF160806), DarkColorTheme.BLACK.colors.onAccent)
        assertEquals(Color(0xFF161618), DarkColorTheme.DARK_GRAY.colors.background)
        assertEquals(Color(0xFFE3E1DC), DarkColorTheme.DARK_GRAY.colors.ink)
        assertEquals(Color(0xFFCCA038), DarkColorTheme.DARK_GRAY.colors.accent)
        assertEquals(Color(0xFF171206), DarkColorTheme.DARK_GRAY.colors.onAccent)
        assertEquals(Color(0xFF0F1726), DarkColorTheme.NAVY.colors.background)
        assertEquals(Color(0xFFDDE5F2), DarkColorTheme.NAVY.colors.ink)
        assertEquals(Color(0xFF6CB2F0), DarkColorTheme.NAVY.colors.accent)
    }

    @Test
    fun `resolveEInkStyle toggles strict E-Ink vs tonal Non E-Ink metrics and interactions`() {
        val strict = resolveEInkStyle(nonEInkMode = false)
        assertEquals(StrictEInkStyle, strict)
        assertFalse(strict.isTonal)
        assertEquals(2.dp, strict.controlBorderWidth)
        assertEquals(1.5.dp, strict.subtleBorderWidth)
        assertEquals(2.dp, strict.barDividerWidth)
        assertEquals(1.5.dp, strict.trackBorderWidth)
        assertEquals(2.dp, strict.dropdownHaloWidth)
        assertEquals(0.dp, strict.barShadowElevation)
        assertEquals(0.dp, strict.buttonShadowElevation)
        assertEquals(0.dp, strict.overlayShadowElevation)
        assertEquals(0.dp, strict.dropdownShadowElevation)
        assertFalse(strict.useNativeCursorBlink)
        assertFalse(strict.usePressIndication)
        assertFalse(strict.useOverscroll)

        val tonal = resolveEInkStyle(nonEInkMode = true)
        assertEquals(TonalNonEInkStyle, tonal)
        assertTrue(tonal.isTonal)
        assertEquals(1.dp, tonal.controlBorderWidth)
        assertEquals(1.dp, tonal.subtleBorderWidth)
        assertEquals(0.5.dp, tonal.barDividerWidth)
        assertEquals(0.dp, tonal.trackBorderWidth)
        assertEquals(0.dp, tonal.dropdownHaloWidth)
        assertEquals(4.dp, tonal.barShadowElevation)
        assertEquals(2.dp, tonal.buttonShadowElevation)
        assertEquals(10.dp, tonal.overlayShadowElevation)
        assertEquals(10.dp, tonal.dropdownShadowElevation)
        assertTrue(tonal.useNativeCursorBlink)
        assertTrue(tonal.usePressIndication)
        assertTrue(tonal.useOverscroll)
    }

    @Test
    fun `shadowTint uses black alpha 0_48 in day palettes and 0_85 in night palettes`() {
        val light = LightColorTheme.SEPIA.colors
        assertEquals(Color.Black.copy(alpha = 0.48f), light.shadowTint())
        assertEquals(light.shadowTint(), resolveEInkShadowTint(light))

        val dark = DarkColorTheme.NAVY.colors
        assertEquals(Color.Black.copy(alpha = 0.85f), dark.shadowTint())
        assertEquals(dark.shadowTint(), resolveEInkShadowTint(dark))
    }

    @Test
    fun `EInkColors exposes surfaceElevated and edgeHighlight tokens for all palettes`() {
        assertEquals(DayEInkColors.surface, DayEInkColors.surfaceElevated)
        assertEquals(Color.Transparent, DayEInkColors.edgeHighlight)
        assertEquals(NightEInkColors.surface, NightEInkColors.surfaceElevated)
        assertEquals(Color.Transparent, NightEInkColors.edgeHighlight)

        assertEquals(Color(0xFFFFFFFF), LightColorTheme.WHITE.colors.surfaceElevated)
        assertEquals(Color(0xB3FFFFFF), LightColorTheme.WHITE.colors.edgeHighlight)
        assertEquals(Color(0xFFFAFAF8), LightColorTheme.LIGHT_GRAY.colors.surfaceElevated)
        assertEquals(Color(0x8CFFFFFF), LightColorTheme.LIGHT_GRAY.colors.edgeHighlight)
        assertEquals(Color(0xFFFFFDF5), LightColorTheme.SEPIA.colors.surfaceElevated)
        assertEquals(Color(0x99FFFFFF), LightColorTheme.SEPIA.colors.edgeHighlight)

        assertEquals(Color(0xFF1C1C20), DarkColorTheme.BLACK.colors.surfaceElevated)
        assertEquals(Color(0x1AFFFFFF), DarkColorTheme.BLACK.colors.edgeHighlight)
        assertEquals(Color(0xFF2B2B30), DarkColorTheme.DARK_GRAY.colors.surfaceElevated)
        assertEquals(Color(0x1AFFFFFF), DarkColorTheme.DARK_GRAY.colors.edgeHighlight)
        assertEquals(Color(0xFF22314D), DarkColorTheme.NAVY.colors.surfaceElevated)
        assertEquals(Color(0x1CDDE5F2), DarkColorTheme.NAVY.colors.edgeHighlight)
    }

    @Test
    fun `buildEInkTypography relaxes body and caption weights when relaxedWeights is true`() {
        val strictFromSelection = buildEInkTypography(relaxedWeights = false)
        val tonalFromSelection = buildEInkTypography(relaxedWeights = true)
        assertEquals(FontWeight.Medium, strictFromSelection.body.fontWeight)
        assertEquals(FontWeight.SemiBold, strictFromSelection.caption.fontWeight)
        assertEquals(FontWeight.Normal, tonalFromSelection.body.fontWeight)
        assertEquals(FontWeight.Medium, tonalFromSelection.caption.fontWeight)
        assertEquals(strictFromSelection.body.fontSize, tonalFromSelection.body.fontSize)
        assertEquals(strictFromSelection.body.lineHeight, tonalFromSelection.body.lineHeight)
        assertEquals(strictFromSelection.caption.fontSize, tonalFromSelection.caption.fontSize)
        assertEquals(strictFromSelection.caption.lineHeight, tonalFromSelection.caption.lineHeight)

        val strictFromFamily = buildEInkTypography(FontFamily.SansSerif, relaxedWeights = false)
        val tonalFromFamily = buildEInkTypography(FontFamily.SansSerif, relaxedWeights = true)
        assertEquals(FontWeight.Medium, strictFromFamily.body.fontWeight)
        assertEquals(FontWeight.SemiBold, strictFromFamily.caption.fontWeight)
        assertEquals(FontWeight.Normal, tonalFromFamily.body.fontWeight)
        assertEquals(FontWeight.Medium, tonalFromFamily.caption.fontWeight)
    }

    @Test
    fun `all six Non E-Ink palettes meet WCAG 2_1 contrast thresholds`() {
        val allPalettes = LightColorTheme.entries.map { it.name to it.colors } +
            DarkColorTheme.entries.map { it.name to it.colors }
        for ((name, colors) in allPalettes) {
            assertTrue("$name ink/background < 7.0", wcagContrast(colors.ink, colors.background) >= 7.0)
            assertTrue("$name inkSecondary/background < 4.5", wcagContrast(colors.inkSecondary, colors.background) >= 4.5)
            assertTrue("$name inkSecondary/surface < 4.5", wcagContrast(colors.inkSecondary, colors.surface) >= 4.5)
            assertTrue("$name accent/background < 4.5", wcagContrast(colors.accent, colors.background) >= 4.5)
            assertTrue("$name accent/surface < 4.5", wcagContrast(colors.accent, colors.surface) >= 4.5)
            assertTrue("$name onAccent/accent < 4.5", wcagContrast(colors.onAccent, colors.accent) >= 4.5)
            assertTrue("$name danger/background < 4.5", wcagContrast(colors.danger, colors.background) >= 4.5)
            assertTrue("$name onDanger/danger < 4.5", wcagContrast(colors.onDanger, colors.danger) >= 4.5)
        }
    }

    @Test
    fun `resolveEInkButtonVisuals collapses in E-Ink mode and distinguishes tones in Non E-Ink mode`() {
        val eInkFilledPrimary = resolveEInkButtonVisuals(
            colors = DayEInkColors,
            filled = true,
            enabled = true,
            tone = EInkButtonTone.PRIMARY,
        )
        assertEquals(DayEInkColors.ink, eInkFilledPrimary.background)
        assertEquals(DayEInkColors.background, eInkFilledPrimary.foreground)
        assertEquals(DayEInkColors.ink, eInkFilledPrimary.border)

        val eInkFilledDestructive = resolveEInkButtonVisuals(
            colors = DayEInkColors,
            filled = true,
            enabled = true,
            tone = EInkButtonTone.DESTRUCTIVE,
        )
        assertEquals(eInkFilledPrimary, eInkFilledDestructive)

        val whiteColors = LightColorTheme.WHITE.colors
        val tonalPrimary = resolveEInkButtonVisuals(
            colors = whiteColors,
            filled = true,
            enabled = true,
            tone = EInkButtonTone.PRIMARY,
        )
        assertEquals(whiteColors.accent, tonalPrimary.background)
        assertEquals(whiteColors.onAccent, tonalPrimary.foreground)
        assertEquals(whiteColors.accent, tonalPrimary.border)

        val tonalNeutral = resolveEInkButtonVisuals(
            colors = whiteColors,
            filled = true,
            enabled = true,
            tone = EInkButtonTone.NEUTRAL,
        )
        assertEquals(whiteColors.ink, tonalNeutral.background)
        assertEquals(whiteColors.background, tonalNeutral.foreground)
        assertEquals(whiteColors.ink, tonalNeutral.border)

        val tonalDestructive = resolveEInkButtonVisuals(
            colors = whiteColors,
            filled = true,
            enabled = true,
            tone = EInkButtonTone.DESTRUCTIVE,
        )
        assertEquals(whiteColors.danger, tonalDestructive.background)
        assertEquals(whiteColors.onDanger, tonalDestructive.foreground)
        assertEquals(whiteColors.danger, tonalDestructive.border)

        val strictOutlinedDestructive = resolveEInkButtonVisuals(
            colors = whiteColors,
            filled = false,
            enabled = true,
            tone = EInkButtonTone.DESTRUCTIVE,
            isTonal = false,
        )
        assertEquals(Color.Transparent, strictOutlinedDestructive.background)
        assertEquals(whiteColors.danger, strictOutlinedDestructive.foreground)
        assertEquals(whiteColors.danger, strictOutlinedDestructive.border)

        val tonalOutlinedPrimary = resolveEInkButtonVisuals(
            colors = whiteColors,
            filled = false,
            enabled = true,
            tone = EInkButtonTone.PRIMARY,
            isTonal = true,
        )
        assertEquals(whiteColors.surfaceElevated, tonalOutlinedPrimary.background)
        assertEquals(whiteColors.ink, tonalOutlinedPrimary.foreground)
        assertEquals(whiteColors.border, tonalOutlinedPrimary.border)

        val tonalOutlinedDestructive = resolveEInkButtonVisuals(
            colors = whiteColors,
            filled = false,
            enabled = true,
            tone = EInkButtonTone.DESTRUCTIVE,
            isTonal = true,
        )
        assertEquals(whiteColors.surfaceElevated, tonalOutlinedDestructive.background)
        assertEquals(whiteColors.danger, tonalOutlinedDestructive.foreground)
        assertEquals(whiteColors.danger, tonalOutlinedDestructive.border)

        val tonalDisabled = resolveEInkButtonVisuals(
            colors = whiteColors,
            filled = true,
            enabled = false,
            tone = EInkButtonTone.PRIMARY,
            isTonal = true,
        )
        assertEquals(Color.Transparent, tonalDisabled.background)
        assertEquals(whiteColors.inkDisabled, tonalDisabled.foreground)
        assertEquals(whiteColors.borderDisabled, tonalDisabled.border)
    }

    @Test
    fun `resolveEInkSelectionRowColors distinguishes selected and unselected across E-Ink and Tonal modes`() {
        assertEquals(
            EInkSelectionRowColors(
                background = Color.Transparent,
                foreground = DayEInkColors.ink,
                secondaryForeground = DayEInkColors.inkSecondary,
            ),
            resolveEInkSelectionRowColors(selected = false, colors = DayEInkColors, style = StrictEInkStyle),
        )
        assertEquals(
            EInkSelectionRowColors(
                background = DayEInkColors.ink,
                foreground = DayEInkColors.background,
                secondaryForeground = DayEInkColors.background,
            ),
            resolveEInkSelectionRowColors(selected = true, colors = DayEInkColors, style = StrictEInkStyle),
        )

        val sepiaColors = LightColorTheme.SEPIA.colors
        assertEquals(
            EInkSelectionRowColors(
                background = Color.Transparent,
                foreground = sepiaColors.ink,
                secondaryForeground = sepiaColors.inkSecondary,
            ),
            resolveEInkSelectionRowColors(selected = false, colors = sepiaColors, style = TonalNonEInkStyle),
        )
        assertEquals(
            EInkSelectionRowColors(
                background = sepiaColors.surfaceSubtle,
                foreground = sepiaColors.accent,
                secondaryForeground = sepiaColors.inkSecondary,
            ),
            resolveEInkSelectionRowColors(selected = true, colors = sepiaColors, style = TonalNonEInkStyle),
        )
    }

    @Test
    fun `bootstrap splash palette resolves without custom font store reads and falls back to SansSerif`() {
        val defaultUiFont = EInkFontCatalog.findById(EInkFontCatalog.DEFAULT_UI_FONT_ID)!!
        assertEquals("lato", defaultUiFont.id)
        assertEquals(FontFamily.SansSerif, categoryFallbackComposeFontFamily(defaultUiFont.category))
        assertEquals(
            defaultUiFont.toComposeFontFamily(EInkFontWeight.REGULAR),
            DefaultEInkTypography.body.fontFamily,
        )
        assertEquals(
            LightColorTheme.SEPIA.colors,
            resolveEInkColors(
                nightMode = false,
                nonEInkMode = true,
                lightTheme = LightColorTheme.SEPIA,
                darkTheme = DarkColorTheme.NAVY,
            ),
        )
    }

    @Test
    fun `computeEffectiveUiFontScale multiplies system and ui scale and clamps safely`() {
        assertEquals(1.0f, computeEffectiveUiFontScale(1.0f, 1.0f), 0.0001f)
        assertEquals(1.2f, computeEffectiveUiFontScale(1.0f, 1.2f), 0.0001f)
        assertEquals(1.38f, computeEffectiveUiFontScale(1.15f, 1.2f), 0.0001f)
        assertEquals(MIN_EFFECTIVE_FONT_SCALE, computeEffectiveUiFontScale(0.75f, 0.85f), 0.0001f)
        assertEquals(MAX_EFFECTIVE_FONT_SCALE, computeEffectiveUiFontScale(1.8f, 1.4f), 0.0001f)
        assertEquals(1.2f, computeEffectiveUiFontScale(Float.NaN, 1.2f), 0.0001f)
        assertEquals(1.15f, computeEffectiveUiFontScale(1.15f, 0f), 0.0001f)
        assertEquals(1.0f, computeEffectiveUiFontScale(-1f, Float.POSITIVE_INFINITY), 0.0001f)
    }

    private fun wcagContrast(foreground: Color, background: Color): Double {
        val l1 = relativeLuminance(foreground)
        val l2 = relativeLuminance(background)
        val lighter = maxOf(l1, l2)
        val darker = minOf(l1, l2)
        return (lighter + 0.05) / (darker + 0.05)
    }

    private fun relativeLuminance(color: Color): Double {
        fun linearize(channel: Float): Double {
            val c = channel.toDouble()
            return if (c <= 0.03928) c / 12.92 else ((c + 0.055) / 1.055).pow(2.4)
        }
        return 0.2126 * linearize(color.red) +
            0.7152 * linearize(color.green) +
            0.0722 * linearize(color.blue)
    }
}
