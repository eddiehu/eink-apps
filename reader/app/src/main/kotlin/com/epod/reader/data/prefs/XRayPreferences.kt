package com.epod.reader.data.prefs

import android.content.SharedPreferences
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import com.epod.reader.data.xray.XRayModelCatalog
import com.epod.reader.data.xray.XRayThinkingLevel
import com.epod.reader.data.xray.validateGeminiModelId

interface XRayPreferences {
    val xrayModelIdFlow: StateFlow<String>
        get() = MutableStateFlow(XRayModelCatalog.DEFAULT_MODEL_ID)
    val xrayThinkingLevelFlow: StateFlow<XRayThinkingLevel>
        get() = MutableStateFlow(XRayThinkingLevel.AUTO)
    val xrayAutoIndexOnWifiFlow: StateFlow<Boolean>
        get() = MutableStateFlow(false)

    fun setXRayModelId(modelId: String) {}
    fun setXRayThinkingLevel(level: XRayThinkingLevel) {}
    fun setXRayAutoIndexOnWifi(enabled: Boolean) {}
}

internal class SharedPrefsXRayPreferences(
    private val prefs: SharedPreferences,
) : XRayPreferences {
    private val _xrayModelIdFlow by lazy {
        MutableStateFlow(loadXRayModelId())
    }
    private val _xrayThinkingLevelFlow by lazy {
        MutableStateFlow(XRayThinkingLevel.fromStorage(prefs.getString(KEY_XRAY_THINKING_LEVEL, null)))
    }
    private val _xrayAutoIndexOnWifiFlow by lazy {
        MutableStateFlow(prefs.getBoolean(KEY_XRAY_AUTO_INDEX_ON_WIFI, false))
    }

    override val xrayModelIdFlow: StateFlow<String> by lazy {
        _xrayModelIdFlow.asStateFlow()
    }
    override val xrayThinkingLevelFlow: StateFlow<XRayThinkingLevel> by lazy {
        _xrayThinkingLevelFlow.asStateFlow()
    }
    override val xrayAutoIndexOnWifiFlow: StateFlow<Boolean> by lazy {
        _xrayAutoIndexOnWifiFlow.asStateFlow()
    }

    override fun setXRayModelId(modelId: String) {
        val valid = validateGeminiModelId(modelId.trim()) ?: return
        prefs.edit()
            .putString(KEY_XRAY_MODEL_ID, valid)
            .putBoolean(KEY_XRAY_MODEL_MIGRATED_LATEST_V1, true)
            .putBoolean(KEY_XRAY_MODEL_MIGRATED_G4_V2, true)
            .apply()
        _xrayModelIdFlow.value = valid
    }

    override fun setXRayThinkingLevel(level: XRayThinkingLevel) {
        prefs.edit().putString(KEY_XRAY_THINKING_LEVEL, level.name).apply()
        _xrayThinkingLevelFlow.value = level
    }

    override fun setXRayAutoIndexOnWifi(enabled: Boolean) {
        prefs.edit().putBoolean(KEY_XRAY_AUTO_INDEX_ON_WIFI, enabled).apply()
        _xrayAutoIndexOnWifiFlow.value = enabled
    }

    private fun loadXRayModelId(): String {
        val raw = prefs.getString(KEY_XRAY_MODEL_ID, null)
        if (!prefs.getBoolean(KEY_XRAY_MODEL_MIGRATED_G4_V2, false)) {
            val migrated = raw?.trim()?.let(XRayModelCatalog::migrateLegacyModelId)
            val resolved = XRayModelCatalog.resolveOrDefault(migrated)
            if (raw != null) {
                val editor = prefs.edit()
                    .putBoolean(KEY_XRAY_MODEL_MIGRATED_LATEST_V1, true)
                    .putBoolean(KEY_XRAY_MODEL_MIGRATED_G4_V2, true)
                if (resolved != raw) {
                    editor.putString(KEY_XRAY_MODEL_ID, resolved)
                }
                editor.apply()
            }
            return resolved
        }
        return XRayModelCatalog.resolveOrDefault(raw)
    }

    companion object {
        private const val KEY_XRAY_MODEL_ID = "xray_model_id"
        private const val KEY_XRAY_MODEL_MIGRATED_LATEST_V1 = "xray_model_migrated_latest_v1"
        private const val KEY_XRAY_MODEL_MIGRATED_G4_V2 = "xray_model_migrated_g4_v2"
        private const val KEY_XRAY_THINKING_LEVEL = "xray_thinking_level"
        private const val KEY_XRAY_AUTO_INDEX_ON_WIFI = "xray_auto_index_on_wifi"
    }
}
