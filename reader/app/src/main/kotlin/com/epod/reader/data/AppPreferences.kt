package com.epod.reader.data

import android.content.Context
import android.content.SharedPreferences
import com.epod.eink.preview.KompaktPreviewMode
import com.epod.eink.system.LauncherIconManager
import com.epod.eink.ui.theme.NightModeSetting
import com.epod.reader.engine.MarginPreset
import com.epod.reader.engine.ReaderFontFamily
import com.epod.reader.engine.ReaderFooterMetricMode
import com.epod.reader.engine.ReaderFormatting
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

enum class HomeTabKey {
    FEED,
    LATER,
    BOOKS;

    companion object {
        fun fromStorageKey(value: String?): HomeTabKey = when (value?.trim()?.uppercase()) {
            "FEED" -> FEED
            "LATER", "ARTICLES" -> LATER
            "BOOKS" -> BOOKS
            else -> FEED
        }
    }
}

interface AppPreferences {
    val nightModeSettingFlow: StateFlow<NightModeSetting>
    val darkAppIconFlow: StateFlow<Boolean>
    val wifiOnlyDownloadsFlow: StateFlow<Boolean>
    val postSessionsToFeedFlow: StateFlow<Boolean>
    val selectedHomeTabFlow: StateFlow<HomeTabKey>
    val nonEInkModeFlow: StateFlow<Boolean>
    val fontFamilyFlow: StateFlow<ReaderFontFamily>
    val fontSizeSpFlow: StateFlow<Int>
    val lineHeightMultiplierFlow: StateFlow<Float>
    val marginPresetFlow: StateFlow<MarginPreset>
    val justifiedFlow: StateFlow<Boolean>
    val formattingFlow: StateFlow<ReaderFormatting>
    val footerMetricModesFlow: StateFlow<Map<HomeTabKey, ReaderFooterMetricMode>>
    val readerPaginationEnabledFlow: StateFlow<Map<HomeTabKey, Boolean>>
    val kompaktPreviewModeFlow: StateFlow<KompaktPreviewMode>
    val lastSyncEpochMsFlow: StateFlow<Long?>
    val readingCharsPerMinuteFlow: StateFlow<Float>
    val canLoadMoreArchiveFlow: StateFlow<Boolean>
    val canLoadMoreFeedFlow: StateFlow<Boolean>

    var lastReaderSyncIso: String?
    var lastFullSyncEpochMs: Long
    var hasCompletedFeedBackfill: Boolean
    var hasCompletedTagsBackfill: Boolean
    var persistedBookSessionJson: String?
    var archiveNextPageCursor: String?
    var archivePaginationInitialized: Boolean
    var archiveHistoryExhausted: Boolean
    var feedNextPageCursor: String?
    var feedPaginationInitialized: Boolean
    var feedHistoryExhausted: Boolean
    var oldestLoadedFeedCutoffMs: Long

    fun updateArchivePaginationState(
        nextPageCursor: String?,
        initialized: Boolean,
        exhausted: Boolean,
    ) {
        archiveNextPageCursor = nextPageCursor
        archivePaginationInitialized = initialized
        archiveHistoryExhausted = exhausted
    }

    fun updateFeedPaginationState(
        nextPageCursor: String?,
        initialized: Boolean,
        exhausted: Boolean,
    ) {
        feedNextPageCursor = nextPageCursor
        feedPaginationInitialized = initialized
        feedHistoryExhausted = exhausted
    }

    fun setNightModeSetting(setting: NightModeSetting)
    fun setDarkAppIcon(darkIcon: Boolean)
    fun setWifiOnlyDownloads(wifiOnly: Boolean)
    fun setPostSessionsToFeed(postToFeed: Boolean)
    fun setSelectedHomeTab(tab: HomeTabKey)
    fun setNonEInkMode(enabled: Boolean)
    fun setFontFamily(family: ReaderFontFamily)
    fun setFontSizeSp(sizeSp: Int)
    fun setLineHeightMultiplier(multiplier: Float)
    fun setMarginPreset(preset: MarginPreset)
    fun setJustified(justified: Boolean)
    fun footerMetricMode(itemType: HomeTabKey): ReaderFooterMetricMode =
        (footerMetricModesFlow.value[itemType] ?: ReaderFooterMetricMode.PAGES_LEFT_IN_BOOK)
            .normalized(isBook = itemType == HomeTabKey.BOOKS)
    fun setFooterMetricMode(itemType: HomeTabKey, mode: ReaderFooterMetricMode)
    fun isReaderPaginationEnabled(itemType: HomeTabKey): Boolean =
        readerPaginationEnabledFlow.value[itemType] ?: false
    fun setReaderPaginationEnabled(itemType: HomeTabKey, enabled: Boolean)
    fun setKompaktPreviewMode(mode: KompaktPreviewMode)
    fun setLastSyncEpochMs(epochMs: Long?)
    fun setReadingCharsPerMinute(charsPerMinute: Float)
    fun resetSyncState()

    companion object {
        const val MIN_FONT_SIZE_SP = ReaderFormatting.MIN_FONT_SIZE_SP
        const val MAX_FONT_SIZE_SP = ReaderFormatting.MAX_FONT_SIZE_SP
        const val DEFAULT_FONT_SIZE_SP = ReaderFormatting.DEFAULT_FONT_SIZE_SP

        const val MIN_LINE_HEIGHT = ReaderFormatting.MIN_LINE_HEIGHT
        const val MAX_LINE_HEIGHT = ReaderFormatting.MAX_LINE_HEIGHT
        const val LINE_HEIGHT_STEP = ReaderFormatting.LINE_HEIGHT_STEP
        const val DEFAULT_LINE_HEIGHT = ReaderFormatting.DEFAULT_LINE_HEIGHT
    }
}

class SharedPrefsAppPreferences internal constructor(
    private val prefs: SharedPreferences,
    private val onApplyDarkAppIcon: (Boolean) -> Unit = {},
) : AppPreferences {
    constructor(context: Context) : this(
        prefs = createSharedPrefs(context.applicationContext),
        onApplyDarkAppIcon = { darkIcon ->
            LauncherIconManager.apply(context.applicationContext, darkIcon)
        },
    )

    init {
        if (!prefs.getBoolean(KEY_FORMATTING_DEFAULTS_V2, false)) {
            prefs.edit()
                .putInt(KEY_FONT_SIZE_SP, ReaderFormatting.DEFAULT_FONT_SIZE_SP)
                .putFloat(KEY_LINE_HEIGHT, ReaderFormatting.DEFAULT_LINE_HEIGHT)
                .putString(KEY_MARGIN_PRESET, MarginPreset.SMALL.name)
                .putBoolean(KEY_JUSTIFIED, ReaderFormatting.DEFAULT_JUSTIFIED)
                .putBoolean(KEY_FORMATTING_DEFAULTS_V2, true)
                .apply()
        }
    }

    private val _nightModeSettingFlow = MutableStateFlow(NightModeSetting.readFromPrefs(prefs))
    private val _darkAppIconFlow = MutableStateFlow(prefs.getBoolean(KEY_DARK_APP_ICON, false))
    private val _wifiOnlyDownloadsFlow = MutableStateFlow(prefs.getBoolean(KEY_WIFI_ONLY, true))
    private val _postSessionsToFeedFlow = MutableStateFlow(prefs.getBoolean(KEY_POST_SESSIONS_TO_FEED, false))
    private val _selectedHomeTabFlow = MutableStateFlow(
        HomeTabKey.fromStorageKey(prefs.getString(KEY_SELECTED_HOME_TAB, null)),
    )
    private val _nonEInkModeFlow = MutableStateFlow(
        prefs.getBoolean(KEY_NON_EINK_MODE, false),
    )
    private val _fontFamilyFlow = MutableStateFlow(
        ReaderFontFamily.fromStorageKey(prefs.getString(KEY_FONT_FAMILY, null)),
    )
    private val _fontSizeSpFlow = MutableStateFlow(
        prefs.getInt(KEY_FONT_SIZE_SP, AppPreferences.DEFAULT_FONT_SIZE_SP)
            .coerceIn(AppPreferences.MIN_FONT_SIZE_SP, AppPreferences.MAX_FONT_SIZE_SP),
    )
    private val _lineHeightMultiplierFlow = MutableStateFlow(
        ReaderFormatting.normalizeLineHeight(
            prefs.getFloat(KEY_LINE_HEIGHT, AppPreferences.DEFAULT_LINE_HEIGHT),
        ),
    )
    private val _marginPresetFlow = MutableStateFlow(
        MarginPreset.fromStorageKey(prefs.getString(KEY_MARGIN_PRESET, null)),
    )
    private val _justifiedFlow = MutableStateFlow(
        prefs.getBoolean(KEY_JUSTIFIED, ReaderFormatting.DEFAULT_JUSTIFIED),
    )
    private val _formattingFlow = MutableStateFlow(
        ReaderFormatting(
            fontFamily = _fontFamilyFlow.value,
            fontSizeSp = _fontSizeSpFlow.value,
            lineHeightMultiplier = _lineHeightMultiplierFlow.value,
            marginPreset = _marginPresetFlow.value,
            justified = _justifiedFlow.value,
        ),
    )
    private val _footerMetricModesFlow = MutableStateFlow(loadFooterMetricModes())
    private val _readerPaginationEnabledFlow = MutableStateFlow(loadReaderPaginationEnabled())
    private val _kompaktPreviewModeFlow = MutableStateFlow(
        KompaktPreviewMode.fromStorageKey(prefs.getString(KEY_KOMPAKT_PREVIEW_MODE, null)),
    )
    private val _lastSyncEpochMsFlow = MutableStateFlow(
        prefs.getLong(KEY_LAST_SYNC_MS, -1L).takeIf { it > 0L },
    )
    private val _readingCharsPerMinuteFlow = MutableStateFlow(
        (prefs.getFloat(KEY_READING_CHARS_PER_MINUTE, ReadingPaceTracker.DEFAULT_CHARS_PER_MINUTE)
            .takeIf { it.isFinite() } ?: ReadingPaceTracker.DEFAULT_CHARS_PER_MINUTE)
            .coerceIn(ReadingPaceTracker.MIN_CHARS_PER_MINUTE, ReadingPaceTracker.MAX_CHARS_PER_MINUTE),
    )
    private val _canLoadMoreArchiveFlow = MutableStateFlow(
        (
            prefs.getBoolean(KEY_ARCHIVE_PAGINATION_INITIALIZED, false) ||
                !prefs.getString(KEY_LAST_READER_SYNC_ISO, null).isNullOrBlank() ||
                prefs.getLong(KEY_LAST_FULL_SYNC_MS, 0L) > 0L
            ) && !prefs.getBoolean(KEY_ARCHIVE_HISTORY_EXHAUSTED, false),
    )
    private val _canLoadMoreFeedFlow = MutableStateFlow(
        !prefs.getBoolean(KEY_FEED_HISTORY_EXHAUSTED, false),
    )

    override val nightModeSettingFlow: StateFlow<NightModeSetting> = _nightModeSettingFlow.asStateFlow()
    override val darkAppIconFlow: StateFlow<Boolean> = _darkAppIconFlow.asStateFlow()
    override val wifiOnlyDownloadsFlow: StateFlow<Boolean> = _wifiOnlyDownloadsFlow.asStateFlow()
    override val postSessionsToFeedFlow: StateFlow<Boolean> = _postSessionsToFeedFlow.asStateFlow()
    override val selectedHomeTabFlow: StateFlow<HomeTabKey> = _selectedHomeTabFlow.asStateFlow()
    override val nonEInkModeFlow: StateFlow<Boolean> = _nonEInkModeFlow.asStateFlow()
    override val fontFamilyFlow: StateFlow<ReaderFontFamily> = _fontFamilyFlow.asStateFlow()
    override val fontSizeSpFlow: StateFlow<Int> = _fontSizeSpFlow.asStateFlow()
    override val lineHeightMultiplierFlow: StateFlow<Float> = _lineHeightMultiplierFlow.asStateFlow()
    override val marginPresetFlow: StateFlow<MarginPreset> = _marginPresetFlow.asStateFlow()
    override val justifiedFlow: StateFlow<Boolean> = _justifiedFlow.asStateFlow()
    override val formattingFlow: StateFlow<ReaderFormatting> = _formattingFlow.asStateFlow()
    override val footerMetricModesFlow: StateFlow<Map<HomeTabKey, ReaderFooterMetricMode>> =
        _footerMetricModesFlow.asStateFlow()
    override val readerPaginationEnabledFlow: StateFlow<Map<HomeTabKey, Boolean>> =
        _readerPaginationEnabledFlow.asStateFlow()
    override val kompaktPreviewModeFlow: StateFlow<KompaktPreviewMode> = _kompaktPreviewModeFlow.asStateFlow()
    override val lastSyncEpochMsFlow: StateFlow<Long?> = _lastSyncEpochMsFlow.asStateFlow()
    override val readingCharsPerMinuteFlow: StateFlow<Float> = _readingCharsPerMinuteFlow.asStateFlow()
    override val canLoadMoreArchiveFlow: StateFlow<Boolean> = _canLoadMoreArchiveFlow.asStateFlow()
    override val canLoadMoreFeedFlow: StateFlow<Boolean> = _canLoadMoreFeedFlow.asStateFlow()

    override var lastReaderSyncIso: String?
        get() = prefs.getString(KEY_LAST_READER_SYNC_ISO, null)?.takeIf { it.isNotBlank() }
        set(value) {
            if (value.isNullOrBlank()) {
                prefs.edit().remove(KEY_LAST_READER_SYNC_ISO).apply()
            } else {
                prefs.edit().putString(KEY_LAST_READER_SYNC_ISO, value).apply()
            }
            refreshPaginationFlows()
        }

    override var lastFullSyncEpochMs: Long
        get() = prefs.getLong(KEY_LAST_FULL_SYNC_MS, 0L).coerceAtLeast(0L)
        set(value) {
            if (value <= 0L) {
                prefs.edit().remove(KEY_LAST_FULL_SYNC_MS).apply()
            } else {
                prefs.edit().putLong(KEY_LAST_FULL_SYNC_MS, value).apply()
            }
            refreshPaginationFlows()
        }

    override var hasCompletedFeedBackfill: Boolean
        get() = prefs.getBoolean(KEY_FEED_BACKFILL_V3, false)
        set(value) {
            prefs.edit().putBoolean(KEY_FEED_BACKFILL_V3, value).apply()
        }

    override var hasCompletedTagsBackfill: Boolean
        get() = prefs.getBoolean(KEY_TAGS_BACKFILL_V6, false)
        set(value) {
            prefs.edit().putBoolean(KEY_TAGS_BACKFILL_V6, value).apply()
        }

    override var persistedBookSessionJson: String?
        get() = prefs.getString(KEY_PERSISTED_BOOK_SESSION_JSON, null)?.takeIf { it.isNotBlank() }
        set(value) {
            if (value.isNullOrBlank()) {
                prefs.edit().remove(KEY_PERSISTED_BOOK_SESSION_JSON).apply()
            } else {
                prefs.edit().putString(KEY_PERSISTED_BOOK_SESSION_JSON, value).apply()
            }
        }

    override var archiveNextPageCursor: String?
        get() = prefs.getString(KEY_ARCHIVE_NEXT_PAGE_CURSOR, null)?.trim()?.takeIf { it.isNotEmpty() }
        set(value) {
            val cleaned = value?.trim()?.takeIf { it.isNotEmpty() }
            if (cleaned == null) {
                prefs.edit().remove(KEY_ARCHIVE_NEXT_PAGE_CURSOR).apply()
            } else {
                prefs.edit().putString(KEY_ARCHIVE_NEXT_PAGE_CURSOR, cleaned).apply()
            }
            refreshPaginationFlows()
        }

    override var archivePaginationInitialized: Boolean
        get() = prefs.getBoolean(KEY_ARCHIVE_PAGINATION_INITIALIZED, false)
        set(value) {
            prefs.edit().putBoolean(KEY_ARCHIVE_PAGINATION_INITIALIZED, value).apply()
            refreshPaginationFlows()
        }

    override var archiveHistoryExhausted: Boolean
        get() = prefs.getBoolean(KEY_ARCHIVE_HISTORY_EXHAUSTED, false)
        set(value) {
            prefs.edit().putBoolean(KEY_ARCHIVE_HISTORY_EXHAUSTED, value).apply()
            refreshPaginationFlows()
        }

    override var feedNextPageCursor: String?
        get() = prefs.getString(KEY_FEED_NEXT_PAGE_CURSOR, null)?.trim()?.takeIf { it.isNotEmpty() }
        set(value) {
            val cleaned = value?.trim()?.takeIf { it.isNotEmpty() }
            if (cleaned == null) {
                prefs.edit().remove(KEY_FEED_NEXT_PAGE_CURSOR).apply()
            } else {
                prefs.edit().putString(KEY_FEED_NEXT_PAGE_CURSOR, cleaned).apply()
            }
            refreshPaginationFlows()
        }

    override var feedPaginationInitialized: Boolean
        get() = prefs.getBoolean(KEY_FEED_PAGINATION_INITIALIZED, false)
        set(value) {
            prefs.edit().putBoolean(KEY_FEED_PAGINATION_INITIALIZED, value).apply()
            refreshPaginationFlows()
        }

    override var feedHistoryExhausted: Boolean
        get() = prefs.getBoolean(KEY_FEED_HISTORY_EXHAUSTED, false)
        set(value) {
            prefs.edit().putBoolean(KEY_FEED_HISTORY_EXHAUSTED, value).apply()
            refreshPaginationFlows()
        }

    override var oldestLoadedFeedCutoffMs: Long
        get() = prefs.getLong(KEY_OLDEST_LOADED_FEED_CUTOFF_MS, 0L).coerceAtLeast(0L)
        set(value) {
            if (value <= 0L) {
                prefs.edit().remove(KEY_OLDEST_LOADED_FEED_CUTOFF_MS).apply()
            } else {
                prefs.edit().putLong(KEY_OLDEST_LOADED_FEED_CUTOFF_MS, value).apply()
            }
        }

    override fun updateArchivePaginationState(
        nextPageCursor: String?,
        initialized: Boolean,
        exhausted: Boolean,
    ) {
        val cleaned = nextPageCursor?.trim()?.takeIf { it.isNotEmpty() }
        val editor = prefs.edit()
            .putBoolean(KEY_ARCHIVE_PAGINATION_INITIALIZED, initialized)
            .putBoolean(KEY_ARCHIVE_HISTORY_EXHAUSTED, exhausted)
        if (cleaned == null) {
            editor.remove(KEY_ARCHIVE_NEXT_PAGE_CURSOR)
        } else {
            editor.putString(KEY_ARCHIVE_NEXT_PAGE_CURSOR, cleaned)
        }
        editor.apply()
        refreshPaginationFlows()
    }

    override fun updateFeedPaginationState(
        nextPageCursor: String?,
        initialized: Boolean,
        exhausted: Boolean,
    ) {
        val cleaned = nextPageCursor?.trim()?.takeIf { it.isNotEmpty() }
        val editor = prefs.edit()
            .putBoolean(KEY_FEED_PAGINATION_INITIALIZED, initialized)
            .putBoolean(KEY_FEED_HISTORY_EXHAUSTED, exhausted)
        if (cleaned == null) {
            editor.remove(KEY_FEED_NEXT_PAGE_CURSOR)
        } else {
            editor.putString(KEY_FEED_NEXT_PAGE_CURSOR, cleaned)
        }
        editor.apply()
        refreshPaginationFlows()
    }

    override fun setNightModeSetting(setting: NightModeSetting) {
        NightModeSetting.writeToPrefs(prefs, setting)
        _nightModeSettingFlow.value = setting
    }

    override fun setDarkAppIcon(darkIcon: Boolean) {
        prefs.edit().putBoolean(KEY_DARK_APP_ICON, darkIcon).apply()
        _darkAppIconFlow.value = darkIcon
        onApplyDarkAppIcon(darkIcon)
    }

    override fun setWifiOnlyDownloads(wifiOnly: Boolean) {
        prefs.edit().putBoolean(KEY_WIFI_ONLY, wifiOnly).apply()
        _wifiOnlyDownloadsFlow.value = wifiOnly
    }

    override fun setPostSessionsToFeed(postToFeed: Boolean) {
        prefs.edit().putBoolean(KEY_POST_SESSIONS_TO_FEED, postToFeed).apply()
        _postSessionsToFeedFlow.value = postToFeed
    }

    override fun setSelectedHomeTab(tab: HomeTabKey) {
        prefs.edit().putString(KEY_SELECTED_HOME_TAB, tab.name).apply()
        _selectedHomeTabFlow.value = tab
    }

    override fun setNonEInkMode(enabled: Boolean) {
        prefs.edit().putBoolean(KEY_NON_EINK_MODE, enabled).apply()
        _nonEInkModeFlow.value = enabled
    }

    override fun setFontFamily(family: ReaderFontFamily) {
        prefs.edit().putString(KEY_FONT_FAMILY, family.name).apply()
        _fontFamilyFlow.value = family
        rebuildFormatting()
    }

    override fun setFontSizeSp(sizeSp: Int) {
        val clamped = sizeSp.coerceIn(AppPreferences.MIN_FONT_SIZE_SP, AppPreferences.MAX_FONT_SIZE_SP)
        prefs.edit().putInt(KEY_FONT_SIZE_SP, clamped).apply()
        _fontSizeSpFlow.value = clamped
        rebuildFormatting()
    }

    override fun setLineHeightMultiplier(multiplier: Float) {
        val normalized = ReaderFormatting.normalizeLineHeight(multiplier)
        prefs.edit().putFloat(KEY_LINE_HEIGHT, normalized).apply()
        _lineHeightMultiplierFlow.value = normalized
        rebuildFormatting()
    }

    override fun setMarginPreset(preset: MarginPreset) {
        prefs.edit().putString(KEY_MARGIN_PRESET, preset.name).apply()
        _marginPresetFlow.value = preset
        rebuildFormatting()
    }

    override fun setJustified(justified: Boolean) {
        prefs.edit().putBoolean(KEY_JUSTIFIED, justified).apply()
        _justifiedFlow.value = justified
        rebuildFormatting()
    }

    override fun setFooterMetricMode(itemType: HomeTabKey, mode: ReaderFooterMetricMode) {
        val normalized = mode.normalized(isBook = itemType == HomeTabKey.BOOKS)
        prefs.edit().putString(footerMetricPrefKey(itemType), normalized.name).apply()
        _footerMetricModesFlow.value = _footerMetricModesFlow.value + (itemType to normalized)
    }

    override fun setReaderPaginationEnabled(itemType: HomeTabKey, enabled: Boolean) {
        prefs.edit().putBoolean(readerPaginationPrefKey(itemType), enabled).apply()
        _readerPaginationEnabledFlow.value = _readerPaginationEnabledFlow.value + (itemType to enabled)
    }

    override fun setKompaktPreviewMode(mode: KompaktPreviewMode) {
        prefs.edit().putString(KEY_KOMPAKT_PREVIEW_MODE, mode.name).apply()
        _kompaktPreviewModeFlow.value = mode
    }

    override fun setLastSyncEpochMs(epochMs: Long?) {
        prefs.edit().putLong(KEY_LAST_SYNC_MS, epochMs ?: -1L).apply()
        _lastSyncEpochMsFlow.value = epochMs
    }

    override fun setReadingCharsPerMinute(charsPerMinute: Float) {
        val clamped = (charsPerMinute.takeIf { it.isFinite() } ?: ReadingPaceTracker.DEFAULT_CHARS_PER_MINUTE)
            .coerceIn(ReadingPaceTracker.MIN_CHARS_PER_MINUTE, ReadingPaceTracker.MAX_CHARS_PER_MINUTE)
        prefs.edit().putFloat(KEY_READING_CHARS_PER_MINUTE, clamped).apply()
        _readingCharsPerMinuteFlow.value = clamped
    }

    override fun resetSyncState() {
        prefs.edit()
            .remove(KEY_LAST_READER_SYNC_ISO)
            .remove(KEY_LAST_FULL_SYNC_MS)
            .remove(KEY_FEED_BACKFILL_V3)
            .remove(KEY_TAGS_BACKFILL_V6)
            .remove(KEY_LAST_SYNC_MS)
            .remove(KEY_PERSISTED_BOOK_SESSION_JSON)
            .remove(KEY_ARCHIVE_NEXT_PAGE_CURSOR)
            .remove(KEY_ARCHIVE_PAGINATION_INITIALIZED)
            .remove(KEY_ARCHIVE_HISTORY_EXHAUSTED)
            .remove(KEY_FEED_NEXT_PAGE_CURSOR)
            .remove(KEY_FEED_PAGINATION_INITIALIZED)
            .remove(KEY_FEED_HISTORY_EXHAUSTED)
            .remove(KEY_OLDEST_LOADED_FEED_CUTOFF_MS)
            .apply()
        _lastSyncEpochMsFlow.value = null
        refreshPaginationFlows()
    }

    private fun refreshPaginationFlows() {
        _canLoadMoreArchiveFlow.value = (
            archivePaginationInitialized ||
                !lastReaderSyncIso.isNullOrBlank() ||
                lastFullSyncEpochMs > 0L
            ) && !archiveHistoryExhausted
        _canLoadMoreFeedFlow.value = !feedHistoryExhausted
    }

    private fun loadFooterMetricModes(): Map<HomeTabKey, ReaderFooterMetricMode> {
        val legacyRaw = prefs.getString(KEY_FOOTER_METRIC_MODE, null)
        return HomeTabKey.entries.associateWith { tab ->
            val raw = prefs.getString(footerMetricPrefKey(tab), null) ?: legacyRaw
            ReaderFooterMetricMode.fromStorageKey(raw)
                .normalized(isBook = tab == HomeTabKey.BOOKS)
        }
    }

    private fun footerMetricPrefKey(itemType: HomeTabKey): String = when (itemType) {
        HomeTabKey.FEED -> KEY_FOOTER_METRIC_MODE_FEED
        HomeTabKey.LATER -> KEY_FOOTER_METRIC_MODE_LATER
        HomeTabKey.BOOKS -> KEY_FOOTER_METRIC_MODE_BOOKS
    }

    private fun loadReaderPaginationEnabled(): Map<HomeTabKey, Boolean> =
        HomeTabKey.entries.associateWith { tab ->
            prefs.getBoolean(readerPaginationPrefKey(tab), false)
        }

    private fun readerPaginationPrefKey(itemType: HomeTabKey): String = when (itemType) {
        HomeTabKey.FEED -> KEY_READER_PAGINATION_FEED
        HomeTabKey.LATER -> KEY_READER_PAGINATION_LATER
        HomeTabKey.BOOKS -> KEY_READER_PAGINATION_BOOKS
    }

    private fun rebuildFormatting() {
        _formattingFlow.value = ReaderFormatting(
            fontFamily = _fontFamilyFlow.value,
            fontSizeSp = _fontSizeSpFlow.value,
            lineHeightMultiplier = _lineHeightMultiplierFlow.value,
            marginPreset = _marginPresetFlow.value,
            justified = _justifiedFlow.value,
        )
    }

    companion object {
        private const val PREFS_NAME = "epod_reader_preferences"
        private const val KEY_DARK_APP_ICON = "dark_app_icon"
        private const val KEY_WIFI_ONLY = "wifi_only_downloads"
        private const val KEY_POST_SESSIONS_TO_FEED = "post_sessions_to_feed"
        private const val KEY_SELECTED_HOME_TAB = "selected_home_tab"
        private const val KEY_NON_EINK_MODE = "non_eink_mode"
        private const val KEY_FONT_FAMILY = "font_family"
        private const val KEY_FONT_SIZE_SP = "font_size_sp"
        private const val KEY_LINE_HEIGHT = "line_height_multiplier"
        private const val KEY_MARGIN_PRESET = "margin_preset"
        private const val KEY_JUSTIFIED = "justified"
        private const val KEY_FORMATTING_DEFAULTS_V2 = "formatting_defaults_v2"
        private const val KEY_FOOTER_METRIC_MODE = "footer_metric_mode"
        private const val KEY_FOOTER_METRIC_MODE_FEED = "footer_metric_mode_feed"
        private const val KEY_FOOTER_METRIC_MODE_LATER = "footer_metric_mode_later"
        private const val KEY_FOOTER_METRIC_MODE_BOOKS = "footer_metric_mode_books"
        private const val KEY_READER_PAGINATION_FEED = "reader_pagination_feed"
        private const val KEY_READER_PAGINATION_LATER = "reader_pagination_later"
        private const val KEY_READER_PAGINATION_BOOKS = "reader_pagination_books"
        private const val KEY_KOMPAKT_PREVIEW_MODE = "kompakt_preview_mode"
        private const val KEY_LAST_SYNC_MS = "last_sync_epoch_ms"
        private const val KEY_LAST_READER_SYNC_ISO = "last_reader_sync_iso"
        private const val KEY_LAST_FULL_SYNC_MS = "last_full_sync_epoch_ms"
        private const val KEY_FEED_BACKFILL_V3 = "feed_backfill_v3_done"
        private const val KEY_TAGS_BACKFILL_V6 = "tags_backfill_v6_done"
        private const val KEY_READING_CHARS_PER_MINUTE = "reading_chars_per_minute"
        private const val KEY_PERSISTED_BOOK_SESSION_JSON = "persisted_active_book_session_json"
        private const val KEY_ARCHIVE_NEXT_PAGE_CURSOR = "archive_next_page_cursor"
        private const val KEY_ARCHIVE_PAGINATION_INITIALIZED = "archive_pagination_initialized"
        private const val KEY_ARCHIVE_HISTORY_EXHAUSTED = "archive_history_exhausted"
        private const val KEY_FEED_NEXT_PAGE_CURSOR = "feed_next_page_cursor"
        private const val KEY_FEED_PAGINATION_INITIALIZED = "feed_pagination_initialized"
        private const val KEY_FEED_HISTORY_EXHAUSTED = "feed_history_exhausted"
        private const val KEY_OLDEST_LOADED_FEED_CUTOFF_MS = "oldest_loaded_feed_cutoff_ms"

        private fun createSharedPrefs(appContext: Context): SharedPreferences =
            appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    }
}
