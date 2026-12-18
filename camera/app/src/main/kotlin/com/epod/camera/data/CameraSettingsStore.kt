package com.epod.camera.data

import android.content.Context
import android.content.SharedPreferences
import com.epod.camera.model.EvBias
import com.epod.camera.model.FilmStock
import com.epod.camera.model.FlashMode
import com.epod.camera.model.GrainLevel
import com.epod.camera.model.WbPreset
import com.epod.eink.storage.EInkAppearancePreferences
import com.epod.eink.storage.SharedPrefsEInkAppearancePreferences
import com.epod.eink.system.LauncherIconManager
import com.epod.eink.system.LauncherIconStyle
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

interface CameraPreferences : EInkAppearancePreferences {
    val stockFlow: StateFlow<FilmStock>
    val flashModeFlow: StateFlow<FlashMode>
    val evBiasFlow: StateFlow<EvBias>
    val grainLevelFlow: StateFlow<GrainLevel>
    val wbPresetFlow: StateFlow<WbPreset>
    val keepRawCapturesFlow: StateFlow<Boolean>

    fun setStock(stock: FilmStock)
    fun setFlashMode(mode: FlashMode)
    fun setEvBias(bias: EvBias)
    fun setGrainLevel(level: GrainLevel)
    fun setWbPreset(preset: WbPreset)
    fun setKeepRawCaptures(enabled: Boolean)
}

class CameraSettingsStore private constructor(
    private val prefs: SharedPreferences,
    private val appearancePrefs: EInkAppearancePreferences,
) : CameraPreferences, EInkAppearancePreferences by appearancePrefs {

    internal constructor(
        prefs: SharedPreferences,
        onLauncherIconStyleChanged: (LauncherIconStyle) -> Unit = {},
        defaultMuditaKompaktMode: Boolean = false,
    ) : this(
        prefs = prefs,
        appearancePrefs = SharedPrefsEInkAppearancePreferences(
            prefs = prefs,
            onApplyLauncherIconStyle = onLauncherIconStyleChanged,
            defaultMuditaKompaktMode = defaultMuditaKompaktMode,
        ),
    )

    constructor(context: Context) : this(
        prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE),
        appearancePrefs = SharedPrefsEInkAppearancePreferences(
            prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE),
            onApplyLauncherIconStyle = { style ->
                LauncherIconManager.scheduleApply(context.applicationContext, style)
            },
        ),
    )

    private val _stockFlow = MutableStateFlow(
        FilmStock.fromId(prefs.getString(KEY_STOCK, null)),
    )
    private val _flashModeFlow = MutableStateFlow(
        FlashMode.fromStorageKey(prefs.getString(KEY_FLASH_MODE, null)),
    )
    private val _evBiasFlow = MutableStateFlow(
        EvBias.fromStorageKey(prefs.getString(KEY_EV_BIAS, null)),
    )
    private val _grainLevelFlow = MutableStateFlow(
        GrainLevel.fromStorageKey(prefs.getString(KEY_GRAIN_LEVEL, null)),
    )
    private val _wbPresetFlow = MutableStateFlow(
        WbPreset.fromStorageKey(prefs.getString(KEY_WB_PRESET, null)),
    )
    private val _keepRawCapturesFlow = MutableStateFlow(
        prefs.getBoolean(KEY_KEEP_RAW_CAPTURES, false),
    )

    override val stockFlow: StateFlow<FilmStock> = _stockFlow.asStateFlow()
    override val flashModeFlow: StateFlow<FlashMode> = _flashModeFlow.asStateFlow()
    override val evBiasFlow: StateFlow<EvBias> = _evBiasFlow.asStateFlow()
    override val grainLevelFlow: StateFlow<GrainLevel> = _grainLevelFlow.asStateFlow()
    override val wbPresetFlow: StateFlow<WbPreset> = _wbPresetFlow.asStateFlow()
    override val keepRawCapturesFlow: StateFlow<Boolean> = _keepRawCapturesFlow.asStateFlow()

    override fun setStock(stock: FilmStock) {
        prefs.edit().putString(KEY_STOCK, stock.id).apply()
        _stockFlow.value = stock
    }

    override fun setFlashMode(mode: FlashMode) {
        prefs.edit().putString(KEY_FLASH_MODE, mode.storageKey).apply()
        _flashModeFlow.value = mode
    }

    override fun setEvBias(bias: EvBias) {
        prefs.edit().putString(KEY_EV_BIAS, bias.storageKey).apply()
        _evBiasFlow.value = bias
    }

    override fun setGrainLevel(level: GrainLevel) {
        prefs.edit().putString(KEY_GRAIN_LEVEL, level.storageKey).apply()
        _grainLevelFlow.value = level
    }

    override fun setWbPreset(preset: WbPreset) {
        prefs.edit().putString(KEY_WB_PRESET, preset.storageKey).apply()
        _wbPresetFlow.value = preset
    }

    override fun setKeepRawCaptures(enabled: Boolean) {
        prefs.edit().putBoolean(KEY_KEEP_RAW_CAPTURES, enabled).apply()
        _keepRawCapturesFlow.value = enabled
    }

    companion object {
        const val PREFS_NAME = "epod_camera_preferences"
        private const val KEY_STOCK = "film_stock"
        private const val KEY_FLASH_MODE = "flash_mode"
        private const val KEY_EV_BIAS = "ev_bias"
        private const val KEY_GRAIN_LEVEL = "grain_level"
        private const val KEY_WB_PRESET = "wb_preset"
        private const val KEY_KEEP_RAW_CAPTURES = "keep_raw_captures"
    }
}
