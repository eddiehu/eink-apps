package com.epod.camera.data

import com.epod.camera.model.EvBias
import com.epod.camera.model.FilmStock
import com.epod.camera.model.FlashMode
import com.epod.camera.model.GrainLevel
import com.epod.camera.model.WbPreset
import com.epod.eink.security.EphemeralMemorySharedPreferences
import com.epod.eink.system.LauncherIconStyle
import com.epod.eink.ui.theme.NightModeSetting
import org.junit.Assert.assertEquals
import org.junit.Test

class CameraSettingsStoreTest {

    @Test
    fun `defaults and persistence across reload including appearance prefs`() {
        val prefs = EphemeralMemorySharedPreferences()
        var lastIconStyle: LauncherIconStyle? = null
        val store = CameraSettingsStore(
            prefs = prefs,
            onLauncherIconStyleChanged = { lastIconStyle = it },
        )

        assertEquals(FilmStock.DEFAULT, store.stockFlow.value)
        assertEquals(FlashMode.OFF, store.flashModeFlow.value)
        assertEquals(EvBias.ZERO, store.evBiasFlow.value)
        assertEquals(GrainLevel.NORMAL, store.grainLevelFlow.value)
        assertEquals(WbPreset.AUTO, store.wbPresetFlow.value)
        assertEquals(false, store.keepRawCapturesFlow.value)

        store.setStock(FilmStock.TRIX_400)
        store.setFlashMode(FlashMode.AUTO)
        store.setEvBias(EvBias.PLUS_HALF)
        store.setGrainLevel(GrainLevel.STRONG)
        store.setWbPreset(WbPreset.TUNGSTEN)
        store.setKeepRawCaptures(true)
        store.setNightModeSetting(NightModeSetting.ON)
        store.setLauncherIconStyle(LauncherIconStyle.BLACK)
        assertEquals(LauncherIconStyle.BLACK, lastIconStyle)

        val reloaded = CameraSettingsStore(prefs = prefs)
        assertEquals(FilmStock.TRIX_400, reloaded.stockFlow.value)
        assertEquals(FlashMode.AUTO, reloaded.flashModeFlow.value)
        assertEquals(EvBias.PLUS_HALF, reloaded.evBiasFlow.value)
        assertEquals(GrainLevel.STRONG, reloaded.grainLevelFlow.value)
        assertEquals(WbPreset.TUNGSTEN, reloaded.wbPresetFlow.value)
        assertEquals(true, reloaded.keepRawCapturesFlow.value)
        assertEquals(NightModeSetting.ON, reloaded.nightModeSettingFlow.value)
        assertEquals(LauncherIconStyle.BLACK, reloaded.launcherIconStyleFlow.value)
    }

    @Test
    fun `legacy EV storage keys migrate cleanly to half-stop presets`() {
        assertEquals(EvBias.MINUS_HALF, EvBias.fromStorageKey("-1"))
        assertEquals(EvBias.MINUS_HALF, EvBias.fromStorageKey("minus_one"))
        assertEquals(EvBias.PLUS_HALF, EvBias.fromStorageKey("+1"))
        assertEquals(EvBias.PLUS_HALF, EvBias.fromStorageKey("PLUS_ONE"))
        assertEquals(EvBias.MINUS_HALF, EvBias.fromStorageKey("-0.5"))
        assertEquals(EvBias.PLUS_HALF, EvBias.fromStorageKey("+0.5"))
        assertEquals(EvBias.ZERO, EvBias.fromStorageKey("unknown"))

        val prefs = EphemeralMemorySharedPreferences()
        prefs.edit().putString("ev_bias", "minus_one").putBoolean("grid_enabled", true).apply()
        val store = CameraSettingsStore(prefs = prefs)
        assertEquals(EvBias.MINUS_HALF, store.evBiasFlow.value)
    }
}
