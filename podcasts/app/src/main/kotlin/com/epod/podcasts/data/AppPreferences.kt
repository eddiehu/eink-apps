package com.epod.podcasts.data

import android.content.Context
import android.content.SharedPreferences
import com.epod.eink.preview.KompaktPreviewMode
import com.epod.eink.system.LauncherIconManager
import com.epod.eink.ui.theme.NightModeSetting
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

interface AppPreferences {
    val nightModeSettingFlow: StateFlow<NightModeSetting>
    val darkAppIconFlow: StateFlow<Boolean>
    val nonEInkModeFlow: StateFlow<Boolean>
    val wifiOnlyDownloadsFlow: StateFlow<Boolean>
    val playbackSpeedFlow: StateFlow<Float>
    val lastSyncEpochMsFlow: StateFlow<Long?>
    val kompaktPreviewModeFlow: StateFlow<KompaktPreviewMode>

    var upNextServerModified: Long

    fun getSessionOwnerUserUuid(): String?
    fun setSessionOwnerUserUuid(uuid: String?)
    fun setNightModeSetting(setting: NightModeSetting)
    fun setDarkAppIcon(darkIcon: Boolean)
    fun setNonEInkMode(enabled: Boolean)
    fun setWifiOnlyDownloads(wifiOnly: Boolean)
    fun setPlaybackSpeed(speed: Float)
    fun setLastSyncEpochMs(epochMs: Long?)
    fun setKompaktPreviewMode(mode: KompaktPreviewMode)
    fun resetSyncState()

    companion object {
        val SPEED_PRESETS: List<Float> = listOf(0.8f, 1.0f, 1.2f, 1.5f, 2.0f)
    }
}

class InMemoryAppPreferences(
    nightModeSetting: NightModeSetting = NightModeSetting.AUTO,
    darkAppIcon: Boolean = false,
    nonEInkMode: Boolean = false,
    wifiOnlyDownloads: Boolean = true,
    playbackSpeed: Float = 1.0f,
    override var upNextServerModified: Long = 0L,
    lastSyncEpochMs: Long? = null,
    kompaktPreviewMode: KompaktPreviewMode = KompaktPreviewMode.OFF,
    sessionOwnerUserUuid: String? = null,
) : AppPreferences {
    @Volatile
    private var sessionOwnerUuid: String? = sessionOwnerUserUuid?.takeIf { it.isNotBlank() }

    private val _nightModeSettingFlow = MutableStateFlow(nightModeSetting)
    private val _darkAppIconFlow = MutableStateFlow(darkAppIcon)
    private val _nonEInkModeFlow = MutableStateFlow(nonEInkMode)
    private val _wifiOnlyDownloadsFlow = MutableStateFlow(wifiOnlyDownloads)
    private val _playbackSpeedFlow = MutableStateFlow(playbackSpeed.coerceIn(0.5f, 3.0f))
    private val _lastSyncEpochMsFlow = MutableStateFlow(lastSyncEpochMs)
    private val _kompaktPreviewModeFlow = MutableStateFlow(kompaktPreviewMode)

    override val nightModeSettingFlow: StateFlow<NightModeSetting> = _nightModeSettingFlow.asStateFlow()
    override val darkAppIconFlow: StateFlow<Boolean> = _darkAppIconFlow.asStateFlow()
    override val nonEInkModeFlow: StateFlow<Boolean> = _nonEInkModeFlow.asStateFlow()
    override val wifiOnlyDownloadsFlow: StateFlow<Boolean> = _wifiOnlyDownloadsFlow.asStateFlow()
    override val playbackSpeedFlow: StateFlow<Float> = _playbackSpeedFlow.asStateFlow()
    override val lastSyncEpochMsFlow: StateFlow<Long?> = _lastSyncEpochMsFlow.asStateFlow()
    override val kompaktPreviewModeFlow: StateFlow<KompaktPreviewMode> =
        _kompaktPreviewModeFlow.asStateFlow()

    override fun getSessionOwnerUserUuid(): String? = sessionOwnerUuid

    override fun setSessionOwnerUserUuid(uuid: String?) {
        sessionOwnerUuid = uuid?.takeIf { it.isNotBlank() }
    }

    override fun setNightModeSetting(setting: NightModeSetting) {
        _nightModeSettingFlow.value = setting
    }

    override fun setDarkAppIcon(darkIcon: Boolean) {
        _darkAppIconFlow.value = darkIcon
    }

    override fun setNonEInkMode(enabled: Boolean) {
        _nonEInkModeFlow.value = enabled
    }

    override fun setWifiOnlyDownloads(wifiOnly: Boolean) {
        _wifiOnlyDownloadsFlow.value = wifiOnly
    }

    override fun setPlaybackSpeed(speed: Float) {
        _playbackSpeedFlow.value = speed.coerceIn(0.5f, 3.0f)
    }

    override fun setLastSyncEpochMs(epochMs: Long?) {
        _lastSyncEpochMsFlow.value = epochMs
    }

    override fun setKompaktPreviewMode(mode: KompaktPreviewMode) {
        _kompaktPreviewModeFlow.value = mode
    }

    override fun resetSyncState() {
        upNextServerModified = 0L
        _lastSyncEpochMsFlow.value = null
    }
}

class SharedPrefsAppPreferences(context: Context) : AppPreferences {
    private val appContext = context.applicationContext
    private val prefs: SharedPreferences =
        appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    private val _nightModeSettingFlow = MutableStateFlow(NightModeSetting.readFromPrefs(prefs))
    private val _darkAppIconFlow = MutableStateFlow(prefs.getBoolean(KEY_DARK_APP_ICON, false))
    private val _nonEInkModeFlow = MutableStateFlow(prefs.getBoolean(KEY_NON_EINK_MODE, false))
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

    override val nightModeSettingFlow: StateFlow<NightModeSetting> = _nightModeSettingFlow.asStateFlow()
    override val darkAppIconFlow: StateFlow<Boolean> = _darkAppIconFlow.asStateFlow()
    override val nonEInkModeFlow: StateFlow<Boolean> = _nonEInkModeFlow.asStateFlow()
    override val wifiOnlyDownloadsFlow: StateFlow<Boolean> = _wifiOnlyDownloadsFlow.asStateFlow()
    override val playbackSpeedFlow: StateFlow<Float> = _playbackSpeedFlow.asStateFlow()
    override val lastSyncEpochMsFlow: StateFlow<Long?> = _lastSyncEpochMsFlow.asStateFlow()
    override val kompaktPreviewModeFlow: StateFlow<KompaktPreviewMode> =
        _kompaktPreviewModeFlow.asStateFlow()

    override var upNextServerModified: Long
        get() = prefs.getLong(KEY_UP_NEXT_SERVER_MODIFIED, 0L)
        set(value) {
            prefs.edit().putLong(KEY_UP_NEXT_SERVER_MODIFIED, value).apply()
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
        prefs.edit().putBoolean(KEY_DARK_APP_ICON, darkIcon).apply()
        _darkAppIconFlow.value = darkIcon
        LauncherIconManager.apply(appContext, darkIcon)
    }

    override fun setNonEInkMode(enabled: Boolean) {
        prefs.edit().putBoolean(KEY_NON_EINK_MODE, enabled).apply()
        _nonEInkModeFlow.value = enabled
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

    override fun resetSyncState() {
        prefs.edit()
            .putLong(KEY_UP_NEXT_SERVER_MODIFIED, 0L)
            .remove(KEY_LAST_SYNC_MS)
            .apply()
        _lastSyncEpochMsFlow.value = null
    }

    companion object {
        private const val PREFS_NAME = "epod_podcasts_preferences"
        private const val KEY_DARK_APP_ICON = "dark_app_icon"
        private const val KEY_NON_EINK_MODE = "non_eink_mode"
        private const val KEY_WIFI_ONLY = "wifi_only_downloads"
        private const val KEY_PLAYBACK_SPEED = "playback_speed"
        private const val KEY_UP_NEXT_SERVER_MODIFIED = "up_next_server_modified"
        private const val KEY_LAST_SYNC_MS = "last_sync_epoch_ms"
        private const val KEY_KOMPAKT_PREVIEW_MODE = "kompakt_preview_mode"
        private const val KEY_SESSION_OWNER_USER_UUID = "session_owner_user_uuid"
    }
}
