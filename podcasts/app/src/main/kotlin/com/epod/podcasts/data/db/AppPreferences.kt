package com.epod.podcasts.data.db

import android.content.Context
import android.content.SharedPreferences
import com.epod.eink.storage.EInkAppearancePreferences
import com.epod.eink.storage.SharedPrefsEInkAppearancePreferences
import com.epod.eink.system.LauncherIconManager
import com.epod.eink.system.LauncherIconStyle
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

enum class PodcastsLayoutMode(val prefValue: String) {
    GRID_3("grid_3"),
    GRID_2("grid_2"),
    LIST("list"),
    ;

    companion object {
        fun fromPrefValue(raw: String?): PodcastsLayoutMode =
            entries.firstOrNull { it.prefValue == raw } ?: GRID_3
    }
}

enum class PodcastsSortOrder(val prefValue: String) {
    ALPHABETICAL("alphabetical"),
    RECENTLY_UPDATED("recently_updated"),
    ;

    companion object {
        fun fromPrefValue(raw: String?): PodcastsSortOrder =
            entries.firstOrNull { it.prefValue == raw } ?: ALPHABETICAL
    }
}

interface AppPreferences : EInkAppearancePreferences {
    val playbackSpeedFlow: StateFlow<Float>
    val lastSyncEpochMsFlow: StateFlow<Long?>
    val podcastsLayoutModeFlow: StateFlow<PodcastsLayoutMode>
    val podcastsSortOrderFlow: StateFlow<PodcastsSortOrder>
    val podcastsShowTitlesFlow: StateFlow<Boolean>

    var upNextServerModified: Long
    var lastLocalInteractionEpochMs: Long

    fun getSessionOwnerUserUuid(): String?
    fun setSessionOwnerUserUuid(uuid: String?)
    fun setPlaybackSpeed(speed: Float)
    fun setLastSyncEpochMs(epochMs: Long?)
    fun setPodcastsLayoutMode(mode: PodcastsLayoutMode)
    fun setPodcastsSortOrder(order: PodcastsSortOrder)
    fun setPodcastsShowTitles(show: Boolean)
    fun resetSyncState()

    companion object {
        val SPEED_PRESETS: List<Float> = listOf(0.8f, 1.0f, 1.2f, 1.5f, 2.0f)
    }
}

class SharedPrefsAppPreferences private constructor(
    private val prefs: SharedPreferences,
    private val appearancePrefs: EInkAppearancePreferences,
) : AppPreferences, EInkAppearancePreferences by appearancePrefs {

    internal constructor(
        prefs: SharedPreferences,
        onLauncherIconStyleChanged: (LauncherIconStyle) -> Unit = {},
    ) : this(
        prefs = prefs,
        appearancePrefs = SharedPrefsEInkAppearancePreferences(
            prefs = prefs,
            onApplyLauncherIconStyle = onLauncherIconStyleChanged,
        ),
    )

    constructor(context: Context) : this(
        prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE),
        onLauncherIconStyleChanged = { style ->
            LauncherIconManager.scheduleApply(context.applicationContext, style)
        },
    )

    private val _playbackSpeedFlow = MutableStateFlow(
        prefs.getFloat(KEY_PLAYBACK_SPEED, 1.0f).coerceIn(0.5f, 3.0f),
    )
    private val _lastSyncEpochMsFlow = MutableStateFlow(
        prefs.getLong(KEY_LAST_SYNC_MS, -1L).takeIf { it > 0L },
    )
    private val _podcastsLayoutModeFlow = MutableStateFlow(
        PodcastsLayoutMode.fromPrefValue(prefs.getString(KEY_PODCASTS_LAYOUT_MODE, null)),
    )
    private val _podcastsSortOrderFlow = MutableStateFlow(
        PodcastsSortOrder.fromPrefValue(prefs.getString(KEY_PODCASTS_SORT_ORDER, null)),
    )
    private val _podcastsShowTitlesFlow = MutableStateFlow(
        prefs.getBoolean(KEY_PODCASTS_SHOW_TITLES, true),
    )

    override val playbackSpeedFlow: StateFlow<Float> = _playbackSpeedFlow.asStateFlow()
    override val lastSyncEpochMsFlow: StateFlow<Long?> = _lastSyncEpochMsFlow.asStateFlow()
    override val podcastsLayoutModeFlow: StateFlow<PodcastsLayoutMode> = _podcastsLayoutModeFlow.asStateFlow()
    override val podcastsSortOrderFlow: StateFlow<PodcastsSortOrder> = _podcastsSortOrderFlow.asStateFlow()
    override val podcastsShowTitlesFlow: StateFlow<Boolean> = _podcastsShowTitlesFlow.asStateFlow()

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

    override fun setPlaybackSpeed(speed: Float) {
        val clamped = speed.coerceIn(0.5f, 3.0f)
        prefs.edit().putFloat(KEY_PLAYBACK_SPEED, clamped).apply()
        _playbackSpeedFlow.value = clamped
    }

    override fun setLastSyncEpochMs(epochMs: Long?) {
        prefs.edit().putLong(KEY_LAST_SYNC_MS, epochMs ?: -1L).apply()
        _lastSyncEpochMsFlow.value = epochMs
    }

    override fun setPodcastsLayoutMode(mode: PodcastsLayoutMode) {
        prefs.edit().putString(KEY_PODCASTS_LAYOUT_MODE, mode.prefValue).apply()
        _podcastsLayoutModeFlow.value = mode
    }

    override fun setPodcastsSortOrder(order: PodcastsSortOrder) {
        prefs.edit().putString(KEY_PODCASTS_SORT_ORDER, order.prefValue).apply()
        _podcastsSortOrderFlow.value = order
    }

    override fun setPodcastsShowTitles(show: Boolean) {
        prefs.edit().putBoolean(KEY_PODCASTS_SHOW_TITLES, show).apply()
        _podcastsShowTitlesFlow.value = show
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
        private const val KEY_PLAYBACK_SPEED = "playback_speed"
        private const val KEY_UP_NEXT_SERVER_MODIFIED = "up_next_server_modified"
        private const val KEY_LAST_LOCAL_INTERACTION_MS = "last_local_interaction_epoch_ms"
        private const val KEY_LAST_SYNC_MS = "last_sync_epoch_ms"
        private const val KEY_SESSION_OWNER_USER_UUID = "session_owner_user_uuid"
        private const val KEY_PODCASTS_LAYOUT_MODE = "podcasts_layout_mode"
        private const val KEY_PODCASTS_SORT_ORDER = "podcasts_sort_order"
        private const val KEY_PODCASTS_SHOW_TITLES = "podcasts_show_titles"
    }
}
