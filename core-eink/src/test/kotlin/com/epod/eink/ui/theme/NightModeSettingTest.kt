package com.epod.eink.ui.theme

import com.epod.eink.security.EphemeralMemorySharedPreferences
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
}
