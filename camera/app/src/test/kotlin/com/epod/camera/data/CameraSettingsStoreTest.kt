package com.epod.camera.data

import android.content.SharedPreferences
import com.epod.camera.model.EvBias
import com.epod.camera.model.FilmStock
import com.epod.camera.model.FlashMode
import com.epod.camera.model.GrainLevel
import com.epod.camera.model.WbPreset
import com.epod.eink.system.LauncherIconStyle
import com.epod.eink.ui.theme.NightModeSetting
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CameraSettingsStoreTest {

    private class InMemoryPrefs : SharedPreferences {
        val map = LinkedHashMap<String, Any?>()
        override fun getAll(): MutableMap<String, *> = HashMap(map)
        override fun getString(key: String, defValue: String?): String? = map[key] as? String ?: defValue
        @Suppress("UNCHECKED_CAST")
        override fun getStringSet(key: String, defValues: MutableSet<String>?): MutableSet<String>? =
            map[key] as? MutableSet<String> ?: defValues
        override fun getInt(key: String, defValue: Int): Int = map[key] as? Int ?: defValue
        override fun getLong(key: String, defValue: Long): Long = map[key] as? Long ?: defValue
        override fun getFloat(key: String, defValue: Float): Float = map[key] as? Float ?: defValue
        override fun getBoolean(key: String, defValue: Boolean): Boolean = map[key] as? Boolean ?: defValue
        override fun contains(key: String): Boolean = map.containsKey(key)
        override fun edit(): SharedPreferences.Editor = object : SharedPreferences.Editor {
            private val pending = LinkedHashMap<String, Any?>()
            private var clear = false
            override fun putString(k: String, v: String?) = apply { pending[k] = v }
            override fun putStringSet(k: String, v: MutableSet<String>?) = apply { pending[k] = v }
            override fun putInt(k: String, v: Int) = apply { pending[k] = v }
            override fun putLong(k: String, v: Long) = apply { pending[k] = v }
            override fun putFloat(k: String, v: Float) = apply { pending[k] = v }
            override fun putBoolean(k: String, v: Boolean) = apply { pending[k] = v }
            override fun remove(k: String) = apply { pending[k] = null }
            override fun clear() = apply { clear = true }
            override fun commit(): Boolean { apply(); return true }
            override fun apply() {
                if (clear) map.clear()
                for ((k, v) in pending) {
                    if (v == null) map.remove(k) else map[k] = v
                }
            }
        }
        override fun registerOnSharedPreferenceChangeListener(l: SharedPreferences.OnSharedPreferenceChangeListener?) = Unit
        override fun unregisterOnSharedPreferenceChangeListener(l: SharedPreferences.OnSharedPreferenceChangeListener?) = Unit
    }

    @Test
    fun `defaults and persistence across reload including appearance prefs`() {
        val prefs = InMemoryPrefs()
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
        assertFalse(store.gridEnabledFlow.value)

        store.setStock(FilmStock.TRIX_400)
        store.setFlashMode(FlashMode.AUTO)
        store.setEvBias(EvBias.PLUS_HALF)
        store.setGrainLevel(GrainLevel.STRONG)
        store.setWbPreset(WbPreset.TUNGSTEN)
        store.setGridEnabled(true)
        store.setNightModeSetting(NightModeSetting.ON)
        store.setLauncherIconStyle(LauncherIconStyle.BLACK)
        assertEquals(LauncherIconStyle.BLACK, lastIconStyle)

        val reloaded = CameraSettingsStore(prefs = prefs)
        assertEquals(FilmStock.TRIX_400, reloaded.stockFlow.value)
        assertEquals(FlashMode.AUTO, reloaded.flashModeFlow.value)
        assertEquals(EvBias.PLUS_HALF, reloaded.evBiasFlow.value)
        assertEquals(GrainLevel.STRONG, reloaded.grainLevelFlow.value)
        assertEquals(WbPreset.TUNGSTEN, reloaded.wbPresetFlow.value)
        assertTrue(reloaded.gridEnabledFlow.value)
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

        val prefs = InMemoryPrefs()
        prefs.edit().putString("ev_bias", "minus_one").apply()
        val store = CameraSettingsStore(prefs = prefs)
        assertEquals(EvBias.MINUS_HALF, store.evBiasFlow.value)
    }
}
