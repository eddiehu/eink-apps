package com.epod.podcasts.data

import android.content.Context
import android.content.SharedPreferences
import com.epod.eink.preview.KompaktPreviewMode
import com.epod.eink.system.LauncherIconManager
import com.epod.eink.system.LauncherIconStyle
import com.epod.eink.system.MuditaDisplayMode
import com.epod.eink.ui.font.EInkFontCatalog
import com.epod.eink.ui.font.EInkFontSelection
import com.epod.eink.ui.font.EInkUiFontScale
import com.epod.eink.ui.font.readUiFontFromPrefs
import com.epod.eink.ui.font.readUiFontScalePercentFromPrefs
import com.epod.eink.ui.font.writeUiFontScalePercentToPrefs
import com.epod.eink.ui.font.writeUiFontToPrefs
import com.epod.eink.ui.theme.DarkColorTheme
import com.epod.eink.ui.theme.LightColorTheme
import com.epod.eink.ui.theme.NightModeSetting
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

interface AppPreferences {
    val nightModeSettingFlow: StateFlow<NightModeSetting>
    val darkAppIconFlow: StateFlow<Boolean>
    val launcherIconStyleFlow: StateFlow<LauncherIconStyle>
    val nonEInkModeFlow: StateFlow<Boolean>
    val lightColorThemeFlow: StateFlow<LightColorTheme>
    val darkColorThemeFlow: StateFlow<DarkColorTheme>
    val uiFontSelectionFlow: StateFlow<EInkFontSelection>
    val uiFontScalePercentFlow: StateFlow<Int>
    val wifiOnlyDownloadsFlow: StateFlow<Boolean>
    val playbackSpeedFlow: StateFlow<Float>
    val lastSyncEpochMsFlow: StateFlow<Long?>
    val kompaktPreviewModeFlow: StateFlow<KompaktPreviewMode>
    val muditaDisplayModeFlow: StateFlow<MuditaDisplayMode>
        get() = MutableStateFlow(MuditaDisplayMode.DEFAULT)

    var upNextServerModified: Long
    var lastLocalInteractionEpochMs: Long

    fun getSessionOwnerUserUuid(): String?
    fun setSessionOwnerUserUuid(uuid: String?)
    fun setNightModeSetting(setting: NightModeSetting)
    fun setDarkAppIcon(darkIcon: Boolean)
    fun setLauncherIconStyle(style: LauncherIconStyle)
    fun setNonEInkMode(enabled: Boolean)
    fun setLightColorTheme(theme: LightColorTheme)
    fun setDarkColorTheme(theme: DarkColorTheme)
    fun setUiFontSelection(selection: EInkFontSelection)
    fun setUiFontScalePercent(percent: Int)
    fun setWifiOnlyDownloads(wifiOnly: Boolean)
    fun setPlaybackSpeed(speed: Float)
    fun setLastSyncEpochMs(epochMs: Long?)
    fun setKompaktPreviewMode(mode: KompaktPreviewMode)
    fun setMuditaDisplayMode(mode: MuditaDisplayMode) {}
    fun resetSyncState()

    companion object {
        val SPEED_PRESETS: List<Float> = listOf(0.8f, 1.0f, 1.2f, 1.5f, 2.0f)
    }
}

class SharedPrefsAppPreferences internal constructor(
    private val prefs: SharedPreferences,
    private val onLauncherIconStyleChanged: (LauncherIconStyle) -> Unit = {},
) : AppPreferences {

    constructor(context: Context) : this(
        prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE),
        onLauncherIconStyleChanged = { style ->
            LauncherIconManager.scheduleApply(context.applicationContext, style)
        },
    )

    private val _nightModeSettingFlow = MutableStateFlow(NightModeSetting.readFromPrefs(prefs))
    private val _launcherIconStyleFlow = MutableStateFlow(LauncherIconStyle.readFromPrefs(prefs))
    private val _darkAppIconFlow = MutableStateFlow(_launcherIconStyleFlow.value == LauncherIconStyle.BLACK)
    private val _nonEInkModeFlow = MutableStateFlow(prefs.getBoolean(KEY_NON_EINK_MODE, false))
    private val _lightColorThemeFlow = MutableStateFlow(LightColorTheme.readFromPrefs(prefs))
    private val _darkColorThemeFlow = MutableStateFlow(DarkColorTheme.readFromPrefs(prefs))
    private val _uiFontSelectionFlow = MutableStateFlow(readUiFontFromPrefs(prefs))
    private val _uiFontScalePercentFlow = MutableStateFlow(readUiFontScalePercentFromPrefs(prefs))
    private val _wifiOnlyDownloadsFlow = MutableStateFlow(prefs.getBoolean(KEY_WIFI_ONLY, true))
    private val _playbackSpeedFlow = MutableStateFlow(
        prefs.getFloat(KEY_PLAYBACK_SPEED, 1.0f).coerceIn(0.5f, 3.0f),
    )
    private val _lastSyncEpochMsFlow = MutableStateFlow(
        prefs.getLong(KEY_LAST_SYNC_MS, -1L).takeIf { it > 0L },
    )
    private val _kompaktPreviewModeFlow = MutableStateFlow(
        KompaktPreviewMode.fromStorageKey(prefs.getString(KEY_KOMPAKT_PREVIEW_MODE, null)),
    )
    private val _muditaDisplayModeFlow = MutableStateFlow(
        MuditaDisplayMode.readFromPrefs(prefs),
    )

    override val nightModeSettingFlow: StateFlow<NightModeSetting> = _nightModeSettingFlow.asStateFlow()
    override val darkAppIconFlow: StateFlow<Boolean> = _darkAppIconFlow.asStateFlow()
    override val launcherIconStyleFlow: StateFlow<LauncherIconStyle> = _launcherIconStyleFlow.asStateFlow()
    override val nonEInkModeFlow: StateFlow<Boolean> = _nonEInkModeFlow.asStateFlow()
    override val lightColorThemeFlow: StateFlow<LightColorTheme> = _lightColorThemeFlow.asStateFlow()
    override val darkColorThemeFlow: StateFlow<DarkColorTheme> = _darkColorThemeFlow.asStateFlow()
    override val uiFontSelectionFlow: StateFlow<EInkFontSelection> = _uiFontSelectionFlow.asStateFlow()
    override val uiFontScalePercentFlow: StateFlow<Int> = _uiFontScalePercentFlow.asStateFlow()
    override val wifiOnlyDownloadsFlow: StateFlow<Boolean> = _wifiOnlyDownloadsFlow.asStateFlow()
    override val playbackSpeedFlow: StateFlow<Float> = _playbackSpeedFlow.asStateFlow()
    override val lastSyncEpochMsFlow: StateFlow<Long?> = _lastSyncEpochMsFlow.asStateFlow()
    override val kompaktPreviewModeFlow: StateFlow<KompaktPreviewMode> =
        _kompaktPreviewModeFlow.asStateFlow()
    override val muditaDisplayModeFlow: StateFlow<MuditaDisplayMode> =
        _muditaDisplayModeFlow.asStateFlow()

    override var upNextServerModified: Long
        get() = prefs.getLong(KEY_UP_NEXT_SERVER_MODIFIED, 0L)
        set(value) {
            prefs.edit().putLong(KEY_UP_NEXT_SERVER_MODIFIED, value).apply()
        }

    override var lastLocalInteractionEpochMs: Long
        get() = prefs.getLong(KEY_LAST_LOCAL_INTERACTION_MS, 0L)
        set(value) {
            prefs.edit().putLong(KEY_LAST_LOCAL_INTERACTION_MS, value).apply()
        }

    override fun getSessionOwnerUserUuid(): String? =
        prefs.getString(KEY_SESSION_OWNER_USER_UUID, null)?.takeIf { it.isNotBlank() }

    override fun setSessionOwnerUserUuid(uuid: String?) {
        val normalized = uuid?.takeIf { it.isNotBlank() }
        if (normalized == null) {
            prefs.edit().remove(KEY_SESSION_OWNER_USER_UUID).apply()
        } else {
            prefs.edit().putString(KEY_SESSION_OWNER_USER_UUID, normalized).apply()
        }
    }

    override fun setNightModeSetting(setting: NightModeSetting) {
        NightModeSetting.writeToPrefs(prefs, setting)
        _nightModeSettingFlow.value = setting
    }

    override fun setDarkAppIcon(darkIcon: Boolean) {
        setLauncherIconStyle(if (darkIcon) LauncherIconStyle.BLACK else LauncherIconStyle.WHITE)
    }

    override fun setLauncherIconStyle(style: LauncherIconStyle) {
        LauncherIconStyle.writeToPrefs(prefs, style)
        _launcherIconStyleFlow.value = style
        _darkAppIconFlow.value = style == LauncherIconStyle.BLACK
        onLauncherIconStyleChanged(style)
    }

    override fun setNonEInkMode(enabled: Boolean) {
        prefs.edit().putBoolean(KEY_NON_EINK_MODE, enabled).apply()
        _nonEInkModeFlow.value = enabled
    }

    override fun setLightColorTheme(theme: LightColorTheme) {
        LightColorTheme.writeToPrefs(prefs, theme)
        _lightColorThemeFlow.value = theme
    }

    override fun setDarkColorTheme(theme: DarkColorTheme) {
        DarkColorTheme.writeToPrefs(prefs, theme)
        _darkColorThemeFlow.value = theme
    }

    override fun setUiFontSelection(selection: EInkFontSelection) {
        val normalized = selection.normalized(EInkFontCatalog.DEFAULT_UI_FONT_ID)
        writeUiFontToPrefs(prefs, normalized)
        _uiFontSelectionFlow.value = normalized
    }

    override fun setUiFontScalePercent(percent: Int) {
        val normalized = EInkUiFontScale.normalizePercent(percent)
        writeUiFontScalePercentToPrefs(prefs, normalized)
        _uiFontScalePercentFlow.value = normalized
    }

    override fun setWifiOnlyDownloads(wifiOnly: Boolean) {
        prefs.edit().putBoolean(KEY_WIFI_ONLY, wifiOnly).apply()
        _wifiOnlyDownloadsFlow.value = wifiOnly
    }

    override fun setPlaybackSpeed(speed: Float) {
        val clamped = speed.coerceIn(0.5f, 3.0f)
        prefs.edit().putFloat(KEY_PLAYBACK_SPEED, clamped).apply()
        _playbackSpeedFlow.value = clamped
    }

    override fun setLastSyncEpochMs(epochMs: Long?) {
        prefs.edit().putLong(KEY_LAST_SYNC_MS, epochMs ?: -1L).apply()
        _lastSyncEpochMsFlow.value = epochMs
    }

    override fun setKompaktPreviewMode(mode: KompaktPreviewMode) {
        prefs.edit().putString(KEY_KOMPAKT_PREVIEW_MODE, mode.name).apply()
        _kompaktPreviewModeFlow.value = mode
    }

    override fun setMuditaDisplayMode(mode: MuditaDisplayMode) {
        MuditaDisplayMode.writeToPrefs(prefs, mode)
        _muditaDisplayModeFlow.value = mode
    }

    override fun resetSyncState() {
        prefs.edit()
            .putLong(KEY_UP_NEXT_SERVER_MODIFIED, 0L)
            .putLong(KEY_LAST_LOCAL_INTERACTION_MS, 0L)
            .remove(KEY_LAST_SYNC_MS)
            .apply()
        _lastSyncEpochMsFlow.value = null
    }

    companion object {
        private const val PREFS_NAME = "epod_podcasts_preferences"
        private const val KEY_NON_EINK_MODE = "non_eink_mode"
        private const val KEY_WIFI_ONLY = "wifi_only_downloads"
        private const val KEY_PLAYBACK_SPEED = "playback_speed"
        private const val KEY_UP_NEXT_SERVER_MODIFIED = "up_next_server_modified"
        private const val KEY_LAST_LOCAL_INTERACTION_MS = "last_local_interaction_epoch_ms"
        private const val KEY_LAST_SYNC_MS = "last_sync_epoch_ms"
        private const val KEY_KOMPAKT_PREVIEW_MODE = "kompakt_preview_mode"
        private const val KEY_SESSION_OWNER_USER_UUID = "session_owner_user_uuid"
    }
}
