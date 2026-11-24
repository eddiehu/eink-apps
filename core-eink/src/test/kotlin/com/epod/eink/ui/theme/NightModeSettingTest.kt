package com.epod.eink.ui.theme

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontFamily
import com.epod.eink.security.EphemeralMemorySharedPreferences
import com.epod.eink.ui.font.EInkFontCatalog
import com.epod.eink.ui.font.peekCachedComposeFontFamily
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
        // E-Ink mode (nonEInkMode = false): custom themes must be ignored
        assertEquals(
            DayEInkColors,
            resolveEInkColors(
                nightMode = false,
                nonEInkMode = false,
                lightTheme = LightColorTheme.SEPIA,
                darkTheme = DarkColorTheme.NAVY,
            ),
        )
        assertEquals(
            NightEInkColors,
            resolveEInkColors(
                nightMode = true,
                nonEInkMode = false,
                lightTheme = LightColorTheme.LIGHT_GRAY,
                darkTheme = DarkColorTheme.DARK_GRAY,
            ),
        )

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
        assertEquals(Color(0xFFF4ECD8), LightColorTheme.SEPIA.colors.background)
        assertEquals(Color(0xFF3B2E22), LightColorTheme.SEPIA.colors.ink)
        assertEquals(Color(0xFFE8E8E6), LightColorTheme.LIGHT_GRAY.colors.background)
        assertEquals(Color(0xFF1F2022), LightColorTheme.LIGHT_GRAY.colors.ink)
        assertEquals(Color(0xFF161618), DarkColorTheme.DARK_GRAY.colors.background)
        assertEquals(Color(0xFFE3E1DC), DarkColorTheme.DARK_GRAY.colors.ink)
        assertEquals(Color(0xFF0F1726), DarkColorTheme.NAVY.colors.background)
        assertEquals(Color(0xFFDDE5F2), DarkColorTheme.NAVY.colors.ink)
    }

    @Test
    fun `bootstrap splash palette resolves without non-system font builds`() {
        val systemSans = EInkFontCatalog.findById(EInkFontCatalog.DEFAULT_UI_FONT_ID)!!
        assertEquals(FontFamily.SansSerif, peekCachedComposeFontFamily(systemSans))
        assertEquals(FontFamily.SansSerif, DefaultEInkTypography.body.fontFamily)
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
}
