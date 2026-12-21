package com.epod.eink.storage

import com.epod.eink.preview.KompaktPreviewMode
import com.epod.eink.security.EphemeralMemorySharedPreferences
import com.epod.eink.system.LauncherIconStyle
import com.epod.eink.system.MuditaDisplayMode
import com.epod.eink.test.InMemoryAppearancePrefs
import com.epod.eink.ui.font.EInkFontSelection
import com.epod.eink.ui.font.EInkFontWeight
import com.epod.eink.ui.theme.DarkColorTheme
import com.epod.eink.ui.theme.LightColorTheme
import com.epod.eink.ui.theme.NightModeSetting
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class EInkAppearancePreferencesTest {
    @Test
    fun `shared prefs appearance delegate persists updates and syncs bootstrap snapshot`() {
        val backing = EphemeralMemorySharedPreferences()
        var appliedStyle: LauncherIconStyle? = null
        val prefs = SharedPrefsEInkAppearancePreferences(
            prefs = backing,
            onApplyLauncherIconStyle = { appliedStyle = it },
        )

        prefs.setNightModeSetting(NightModeSetting.ON)
        prefs.setDarkAppIcon(true)
        prefs.setNonEInkMode(true)
        prefs.setLightColorTheme(LightColorTheme.SEPIA)
        prefs.setDarkColorTheme(DarkColorTheme.NAVY)
        prefs.setUiFontSelection(EInkFontSelection("literata", EInkFontWeight.MEDIUM))
        prefs.setUiFontScalePercent(120)
        prefs.setWifiOnlyDownloads(false)
        prefs.setKompaktPreviewMode(KompaktPreviewMode.PHYSICAL_4_3)
        prefs.setMuditaDisplayMode(MuditaDisplayMode.QUALITY)

        assertEquals(LauncherIconStyle.BLACK, appliedStyle)
        assertTrue(prefs.darkAppIconFlow.value)
        assertEquals(NightModeSetting.ON, prefs.nightModeSettingFlow.value)
        assertTrue(prefs.nonEInkModeFlow.value)
        assertEquals(LightColorTheme.SEPIA, prefs.lightColorThemeFlow.value)
        assertEquals(DarkColorTheme.NAVY, prefs.darkColorThemeFlow.value)
        assertEquals(120, prefs.uiFontScalePercentFlow.value)
        assertFalse(prefs.wifiOnlyDownloadsFlow.value)
        assertEquals(KompaktPreviewMode.PHYSICAL_4_3, prefs.kompaktPreviewModeFlow.value)
        assertEquals(MuditaDisplayMode.QUALITY, prefs.muditaDisplayModeFlow.value)

        val bootstrap = EInkBootstrapAppearance()
        bootstrap.syncFrom(prefs)
        assertEquals(NightModeSetting.ON, bootstrap.nightModeFlow.value)
        assertTrue(bootstrap.nonEInkModeFlow.value)
        assertEquals(MuditaDisplayMode.QUALITY, bootstrap.muditaDisplayModeFlow.value)
        assertEquals(LightColorTheme.SEPIA, bootstrap.lightColorThemeFlow.value)
        assertEquals(DarkColorTheme.NAVY, bootstrap.darkColorThemeFlow.value)

        // Reloading from the same SharedPreferences preserves persisted values
        val reloaded = SharedPrefsEInkAppearancePreferences(backing)
        assertEquals(NightModeSetting.ON, reloaded.nightModeSettingFlow.value)
        assertEquals(LauncherIconStyle.BLACK, reloaded.launcherIconStyleFlow.value)
        assertTrue(reloaded.nonEInkModeFlow.value)
        assertFalse(reloaded.wifiOnlyDownloadsFlow.value)
        assertEquals(KompaktPreviewMode.PHYSICAL_4_3, reloaded.kompaktPreviewModeFlow.value)
        assertEquals(MuditaDisplayMode.QUALITY, reloaded.muditaDisplayModeFlow.value)
    }

    @Test
    fun `muditaKompaktMode defaults to device detector, persists explicit overrides across reload, and syncs bootstrap`() {
        val rawFalse = EphemeralMemorySharedPreferences()
        val prefsDefaultFalse = SharedPrefsEInkAppearancePreferences(
            prefs = rawFalse,
            defaultMuditaKompaktMode = false,
        )
        assertFalse(prefsDefaultFalse.muditaKompaktModeFlow.value)
        prefsDefaultFalse.setMuditaKompaktMode(true)
        assertTrue(prefsDefaultFalse.muditaKompaktModeFlow.value)

        val bootstrap = EInkBootstrapAppearance()
        bootstrap.syncFrom(prefsDefaultFalse)
        assertTrue(bootstrap.muditaKompaktModeFlow.value)

        val reloadedFalse = SharedPrefsEInkAppearancePreferences(
            prefs = rawFalse,
            defaultMuditaKompaktMode = false,
        )
        assertTrue(reloadedFalse.muditaKompaktModeFlow.value)

        val rawTrue = EphemeralMemorySharedPreferences()
        val prefsDefaultTrue = SharedPrefsEInkAppearancePreferences(
            prefs = rawTrue,
            defaultMuditaKompaktMode = true,
        )
        assertTrue(prefsDefaultTrue.muditaKompaktModeFlow.value)
        prefsDefaultTrue.setMuditaKompaktMode(false)
        assertFalse(prefsDefaultTrue.muditaKompaktModeFlow.value)

        bootstrap.syncFrom(prefsDefaultTrue)
        assertFalse(bootstrap.muditaKompaktModeFlow.value)

        val reloadedTrue = SharedPrefsEInkAppearancePreferences(
            prefs = rawTrue,
            defaultMuditaKompaktMode = true,
        )
        assertFalse(reloadedTrue.muditaKompaktModeFlow.value)
    }

    @Test
    fun `InMemoryAppearancePrefs updates flows and normalizes font and icon state`() {
        val prefs = InMemoryAppearancePrefs()
        prefs.setDarkAppIcon(true)
        assertEquals(LauncherIconStyle.BLACK, prefs.launcherIconStyleFlow.value)
        assertTrue(prefs.darkAppIconFlow.value)

        prefs.setLauncherIconStyle(LauncherIconStyle.WHITE)
        assertFalse(prefs.darkAppIconFlow.value)

        prefs.setUiFontScalePercent(999)
        assertEquals(140, prefs.uiFontScalePercentFlow.value)

        prefs.setUiFontSelection(EInkFontSelection("   ", EInkFontWeight.SEMIBOLD))
        assertEquals("lato", prefs.uiFontSelectionFlow.value.fontId)

        prefs.setNightModeSetting(NightModeSetting.ON)
        prefs.setNonEInkMode(true)
        prefs.setLightColorTheme(LightColorTheme.SEPIA)
        prefs.setDarkColorTheme(DarkColorTheme.NAVY)
        prefs.setWifiOnlyDownloads(false)
        prefs.setKompaktPreviewMode(KompaktPreviewMode.PHYSICAL_4_3)
        prefs.setMuditaDisplayMode(MuditaDisplayMode.CLEAR)
        prefs.setMuditaKompaktMode(true)

        val bootstrap = EInkBootstrapAppearance().apply { syncFrom(prefs) }
        assertEquals(NightModeSetting.ON, bootstrap.nightModeFlow.value)
        assertTrue(bootstrap.nonEInkModeFlow.value)
        assertEquals(LightColorTheme.SEPIA, bootstrap.lightColorThemeFlow.value)
        assertEquals(DarkColorTheme.NAVY, bootstrap.darkColorThemeFlow.value)
        assertEquals(MuditaDisplayMode.CLEAR, bootstrap.muditaDisplayModeFlow.value)
        assertTrue(bootstrap.muditaKompaktModeFlow.value)
    }
}
