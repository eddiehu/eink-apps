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
        prefs.setUiFontSelection(EInkFontSelection("noto_serif", EInkFontWeight.MEDIUM, widthPercent = 87))
        assertEquals(
            EInkFontSelection("noto_serif", EInkFontWeight.MEDIUM, widthPercent = 85),
            prefs.uiFontSelectionFlow.value,
        )
        assertEquals(85, backing.getInt(EInkFontSelection.KEY_UI_FONT_WIDTH, -1))
        val reloadedWidth = SharedPrefsEInkAppearancePreferences(backing)
        assertEquals(
            EInkFontSelection("noto_serif", EInkFontWeight.MEDIUM, widthPercent = 85),
            reloadedWidth.uiFontSelectionFlow.value,
        )
        reloadedWidth.setUiFontSelection(EInkFontSelection("literata", EInkFontWeight.MEDIUM, widthPercent = null))
        assertFalse(backing.contains(EInkFontSelection.KEY_UI_FONT_WIDTH))
        assertEquals(
            EInkFontSelection("literata", EInkFontWeight.MEDIUM, widthPercent = null),
            SharedPrefsEInkAppearancePreferences(backing).uiFontSelectionFlow.value,
        )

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

    @Test
    fun `appearanceStateFlow updates synchronously on every setter and keeps launcherIconStyle and darkAppIcon atomic`() {
        val backing = EphemeralMemorySharedPreferences()
        val prefs = SharedPrefsEInkAppearancePreferences(
            prefs = backing,
            defaultMuditaKompaktMode = false,
        )

        assertEquals(EInkAppearanceState(), prefs.appearanceStateFlow.value)

        prefs.setNightModeSetting(NightModeSetting.ON)
        assertEquals(NightModeSetting.ON, prefs.appearanceStateFlow.value.nightModeSetting)

        prefs.setLauncherIconStyle(LauncherIconStyle.BLACK)
        assertEquals(LauncherIconStyle.BLACK, prefs.appearanceStateFlow.value.launcherIconStyle)
        assertTrue(prefs.appearanceStateFlow.value.darkAppIcon)

        prefs.setLauncherIconStyle(LauncherIconStyle.NAVY)
        assertEquals(LauncherIconStyle.NAVY, prefs.appearanceStateFlow.value.launcherIconStyle)
        assertFalse(prefs.appearanceStateFlow.value.darkAppIcon)

        prefs.setDarkAppIcon(true)
        assertEquals(LauncherIconStyle.BLACK, prefs.appearanceStateFlow.value.launcherIconStyle)
        assertTrue(prefs.appearanceStateFlow.value.darkAppIcon)

        prefs.setDarkAppIcon(false)
        assertEquals(LauncherIconStyle.WHITE, prefs.appearanceStateFlow.value.launcherIconStyle)
        assertFalse(prefs.appearanceStateFlow.value.darkAppIcon)

        prefs.setNonEInkMode(true)
        assertTrue(prefs.appearanceStateFlow.value.nonEInkMode)

        prefs.setLightColorTheme(LightColorTheme.SEPIA)
        assertEquals(LightColorTheme.SEPIA, prefs.appearanceStateFlow.value.lightColorTheme)

        prefs.setDarkColorTheme(DarkColorTheme.NAVY)
        assertEquals(DarkColorTheme.NAVY, prefs.appearanceStateFlow.value.darkColorTheme)

        prefs.setUiFontSelection(EInkFontSelection("literata", EInkFontWeight.MEDIUM))
        assertEquals(
            EInkFontSelection("literata", EInkFontWeight.MEDIUM),
            prefs.appearanceStateFlow.value.uiFontSelection,
        )

        prefs.setUiFontScalePercent(125)
        assertEquals(125, prefs.appearanceStateFlow.value.uiFontScalePercent)

        prefs.setWifiOnlyDownloads(false)
        assertFalse(prefs.appearanceStateFlow.value.wifiOnlyDownloads)

        prefs.setKompaktPreviewMode(KompaktPreviewMode.FIT_SCREEN)
        assertEquals(KompaktPreviewMode.FIT_SCREEN, prefs.appearanceStateFlow.value.kompaktPreviewMode)

        prefs.setMuditaDisplayMode(MuditaDisplayMode.QUALITY)
        assertEquals(MuditaDisplayMode.QUALITY, prefs.appearanceStateFlow.value.muditaDisplayMode)

        prefs.setMuditaKompaktMode(true)
        assertTrue(prefs.appearanceStateFlow.value.muditaKompaktMode)

        val reloaded = SharedPrefsEInkAppearancePreferences(
            prefs = backing,
            defaultMuditaKompaktMode = false,
        )
        assertEquals(prefs.appearanceStateFlow.value, reloaded.appearanceStateFlow.value)
    }

    @Test
    fun `InMemoryAppearancePrefs appearanceStateFlow stays in sync with SharedPrefsEInkAppearancePreferences`() {
        val memory = InMemoryAppearancePrefs()
        val shared = SharedPrefsEInkAppearancePreferences(
            prefs = EphemeralMemorySharedPreferences(),
            defaultMuditaKompaktMode = false,
        )
        assertEquals(shared.appearanceStateFlow.value, memory.appearanceStateFlow.value)

        fun applyAll(target: EInkAppearancePreferences) {
            target.setNightModeSetting(NightModeSetting.OFF)
            target.setLauncherIconStyle(LauncherIconStyle.BLACK)
            target.setNonEInkMode(true)
            target.setLightColorTheme(LightColorTheme.LIGHT_GRAY)
            target.setDarkColorTheme(DarkColorTheme.DARK_GRAY)
            target.setUiFontSelection(EInkFontSelection("  ", EInkFontWeight.SEMIBOLD))
            target.setUiFontScalePercent(999)
            target.setWifiOnlyDownloads(false)
            target.setKompaktPreviewMode(KompaktPreviewMode.PHYSICAL_4_3)
            target.setMuditaDisplayMode(MuditaDisplayMode.SPEED)
            target.setMuditaKompaktMode(true)
        }

        applyAll(memory)
        applyAll(shared)

        assertEquals(shared.appearanceStateFlow.value, memory.appearanceStateFlow.value)
        assertEquals(140, memory.appearanceStateFlow.value.uiFontScalePercent)
        assertEquals("lato", memory.appearanceStateFlow.value.uiFontSelection.fontId)
        assertTrue(memory.appearanceStateFlow.value.darkAppIcon)

        memory.setDarkAppIcon(false)
        shared.setDarkAppIcon(false)
        assertEquals(shared.appearanceStateFlow.value, memory.appearanceStateFlow.value)
        assertEquals(LauncherIconStyle.WHITE, memory.appearanceStateFlow.value.launcherIconStyle)
        assertFalse(memory.appearanceStateFlow.value.darkAppIcon)
    }

    @Test
    fun `corrupt and out-of-range persisted uiFont width values recover safely`() {
        val corruptBacking = EphemeralMemorySharedPreferences()
        corruptBacking.edit()
            .putString(EInkFontSelection.KEY_UI_FONT_ID, "roboto")
            .putString(EInkFontSelection.KEY_UI_FONT_WIDTH, "not-an-int")
            .apply()
        val corruptPrefs = SharedPrefsEInkAppearancePreferences(
            prefs = corruptBacking,
            defaultMuditaKompaktMode = false,
        )
        assertEquals(
            EInkFontSelection("roboto", EInkFontWeight.REGULAR, widthPercent = null),
            corruptPrefs.uiFontSelectionFlow.value,
        )

        val lowBacking = EphemeralMemorySharedPreferences()
        lowBacking.edit()
            .putString(EInkFontSelection.KEY_UI_FONT_ID, "roboto")
            .putInt(EInkFontSelection.KEY_UI_FONT_WIDTH, -10)
            .apply()
        val lowPrefs = SharedPrefsEInkAppearancePreferences(
            prefs = lowBacking,
            defaultMuditaKompaktMode = false,
        )
        assertEquals(25, lowPrefs.uiFontSelectionFlow.value.widthPercent)

        val highBacking = EphemeralMemorySharedPreferences()
        highBacking.edit()
            .putString(EInkFontSelection.KEY_UI_FONT_ID, "roboto")
            .putInt(EInkFontSelection.KEY_UI_FONT_WIDTH, 500)
            .apply()
        val highPrefs = SharedPrefsEInkAppearancePreferences(
            prefs = highBacking,
            defaultMuditaKompaktMode = false,
        )
        assertEquals(200, highPrefs.uiFontSelectionFlow.value.widthPercent)
    }
}
