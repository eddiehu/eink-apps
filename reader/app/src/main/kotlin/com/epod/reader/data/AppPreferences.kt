package com.epod.reader.data

import android.content.Context
import android.content.SharedPreferences
import androidx.annotation.FontRes
import com.epod.reader.R
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

enum class ReaderFontFamily(
    val displayName: String,
    @FontRes val familyResId: Int,
    @FontRes val regularResId: Int,
    @FontRes val boldResId: Int,
    @FontRes val italicResId: Int,
    @FontRes val boldItalicResId: Int,
) {
    SERIF(
        displayName = "Serif",
        familyResId = R.font.reader_serif,
        regularResId = R.font.reader_serif_regular,
        boldResId = R.font.reader_serif_bold,
        italicResId = R.font.reader_serif_italic,
        boldItalicResId = R.font.reader_serif_bold_italic,
    ),
    SANS(
        displayName = "Sans",
        familyResId = R.font.reader_sans,
        regularResId = R.font.reader_sans_regular,
        boldResId = R.font.reader_sans_regular,
        italicResId = R.font.reader_sans_regular,
        boldItalicResId = R.font.reader_sans_regular,
    ),
    MONO(
        displayName = "Mono",
        familyResId = R.font.reader_mono,
        regularResId = R.font.reader_mono_regular,
        boldResId = R.font.reader_mono_bold,
        italicResId = R.font.reader_mono_italic,
        boldItalicResId = R.font.reader_mono_bold_italic,
    );

    companion object {
        fun fromStorageKey(value: String?): ReaderFontFamily =
            entries.firstOrNull { it.name == value } ?: SERIF
    }
}

enum class MarginPreset(
    val shortLabel: String,
    val horizontalDp: Int,
    val verticalDp: Int,
) {
    SMALL(shortLabel = "S", horizontalDp = 14, verticalDp = 10),
    MEDIUM(shortLabel = "M", horizontalDp = 24, verticalDp = 14),
    LARGE(shortLabel = "L", horizontalDp = 36, verticalDp = 18);

    companion object {
        fun fromStorageKey(value: String?): MarginPreset =
            entries.firstOrNull { it.name == value } ?: MEDIUM
    }
}

enum class KompaktPreviewMode {
    OFF,
    PHYSICAL_4_3,
    FIT_SCREEN;

    companion object {
        fun fromStorageKey(value: String?): KompaktPreviewMode =
            entries.firstOrNull { it.name == value } ?: OFF
    }
}

data class ReaderFormatting(
    val fontFamily: ReaderFontFamily = ReaderFontFamily.SERIF,
    val fontSizeSp: Int = AppPreferences.DEFAULT_FONT_SIZE_SP,
    val lineHeightMultiplier: Float = AppPreferences.DEFAULT_LINE_HEIGHT,
    val marginPreset: MarginPreset = MarginPreset.MEDIUM,
    val justified: Boolean = true,
)

interface AppPreferences {
    val nightModeFlow: StateFlow<Boolean>
    val wifiOnlyDownloadsFlow: StateFlow<Boolean>
    val postSessionsToFeedFlow: StateFlow<Boolean>
    val fontFamilyFlow: StateFlow<ReaderFontFamily>
    val fontSizeSpFlow: StateFlow<Int>
    val lineHeightMultiplierFlow: StateFlow<Float>
    val marginPresetFlow: StateFlow<MarginPreset>
    val justifiedFlow: StateFlow<Boolean>
    val formattingFlow: StateFlow<ReaderFormatting>
    val kompaktPreviewModeFlow: StateFlow<KompaktPreviewMode>
    val lastSyncEpochMsFlow: StateFlow<Long?>

    var lastReaderSyncIso: String?

    fun setNightMode(enabled: Boolean)
    fun setWifiOnlyDownloads(wifiOnly: Boolean)
    fun setPostSessionsToFeed(postToFeed: Boolean)
    fun setFontFamily(family: ReaderFontFamily)
    fun setFontSizeSp(sizeSp: Int)
    fun setLineHeightMultiplier(multiplier: Float)
    fun setMarginPreset(preset: MarginPreset)
    fun setJustified(justified: Boolean)
    fun setKompaktPreviewMode(mode: KompaktPreviewMode)
    fun setLastSyncEpochMs(epochMs: Long?)
    fun resetSyncState()

    companion object {
        const val MIN_FONT_SIZE_SP = 14
        const val MAX_FONT_SIZE_SP = 26
        const val DEFAULT_FONT_SIZE_SP = 18

        const val MIN_LINE_HEIGHT = 1.2f
        const val MAX_LINE_HEIGHT = 1.8f
        const val DEFAULT_LINE_HEIGHT = 1.45f

        val FONT_SIZE_PRESETS: List<Int> = listOf(14, 16, 18, 20, 22, 24, 26)
        val LINE_HEIGHT_PRESETS: List<Float> = listOf(1.2f, 1.35f, 1.45f, 1.6f, 1.8f)
    }
}

class InMemoryAppPreferences(
    nightMode: Boolean = false,
    wifiOnlyDownloads: Boolean = true,
    postSessionsToFeed: Boolean = false,
    fontFamily: ReaderFontFamily = ReaderFontFamily.SERIF,
    fontSizeSp: Int = AppPreferences.DEFAULT_FONT_SIZE_SP,
    lineHeightMultiplier: Float = AppPreferences.DEFAULT_LINE_HEIGHT,
    marginPreset: MarginPreset = MarginPreset.MEDIUM,
    justified: Boolean = true,
    kompaktPreviewMode: KompaktPreviewMode = KompaktPreviewMode.OFF,
    lastSyncEpochMs: Long? = null,
    override var lastReaderSyncIso: String? = null,
) : AppPreferences {

    private val clampedSize = fontSizeSp.coerceIn(AppPreferences.MIN_FONT_SIZE_SP, AppPreferences.MAX_FONT_SIZE_SP)
    private val clampedLineHeight = lineHeightMultiplier.coerceIn(
        AppPreferences.MIN_LINE_HEIGHT,
        AppPreferences.MAX_LINE_HEIGHT,
    )

    private val _nightModeFlow = MutableStateFlow(nightMode)
    private val _wifiOnlyDownloadsFlow = MutableStateFlow(wifiOnlyDownloads)
    private val _postSessionsToFeedFlow = MutableStateFlow(postSessionsToFeed)
    private val _fontFamilyFlow = MutableStateFlow(fontFamily)
    private val _fontSizeSpFlow = MutableStateFlow(clampedSize)
    private val _lineHeightMultiplierFlow = MutableStateFlow(clampedLineHeight)
    private val _marginPresetFlow = MutableStateFlow(marginPreset)
    private val _justifiedFlow = MutableStateFlow(justified)
    private val _formattingFlow = MutableStateFlow(
        ReaderFormatting(
            fontFamily = fontFamily,
            fontSizeSp = clampedSize,
            lineHeightMultiplier = clampedLineHeight,
            marginPreset = marginPreset,
            justified = justified,
        ),
    )
    private val _kompaktPreviewModeFlow = MutableStateFlow(kompaktPreviewMode)
    private val _lastSyncEpochMsFlow = MutableStateFlow(lastSyncEpochMs)

    override val nightModeFlow: StateFlow<Boolean> = _nightModeFlow.asStateFlow()
    override val wifiOnlyDownloadsFlow: StateFlow<Boolean> = _wifiOnlyDownloadsFlow.asStateFlow()
    override val postSessionsToFeedFlow: StateFlow<Boolean> = _postSessionsToFeedFlow.asStateFlow()
    override val fontFamilyFlow: StateFlow<ReaderFontFamily> = _fontFamilyFlow.asStateFlow()
    override val fontSizeSpFlow: StateFlow<Int> = _fontSizeSpFlow.asStateFlow()
    override val lineHeightMultiplierFlow: StateFlow<Float> = _lineHeightMultiplierFlow.asStateFlow()
    override val marginPresetFlow: StateFlow<MarginPreset> = _marginPresetFlow.asStateFlow()
    override val justifiedFlow: StateFlow<Boolean> = _justifiedFlow.asStateFlow()
    override val formattingFlow: StateFlow<ReaderFormatting> = _formattingFlow.asStateFlow()
    override val kompaktPreviewModeFlow: StateFlow<KompaktPreviewMode> = _kompaktPreviewModeFlow.asStateFlow()
    override val lastSyncEpochMsFlow: StateFlow<Long?> = _lastSyncEpochMsFlow.asStateFlow()

    override fun setNightMode(enabled: Boolean) {
        _nightModeFlow.value = enabled
    }

    override fun setWifiOnlyDownloads(wifiOnly: Boolean) {
        _wifiOnlyDownloadsFlow.value = wifiOnly
    }

    override fun setPostSessionsToFeed(postToFeed: Boolean) {
        _postSessionsToFeedFlow.value = postToFeed
    }

    override fun setFontFamily(family: ReaderFontFamily) {
        _fontFamilyFlow.value = family
        rebuildFormatting()
    }

    override fun setFontSizeSp(sizeSp: Int) {
        _fontSizeSpFlow.value = sizeSp.coerceIn(AppPreferences.MIN_FONT_SIZE_SP, AppPreferences.MAX_FONT_SIZE_SP)
        rebuildFormatting()
    }

    override fun setLineHeightMultiplier(multiplier: Float) {
        _lineHeightMultiplierFlow.value = multiplier.coerceIn(
            AppPreferences.MIN_LINE_HEIGHT,
            AppPreferences.MAX_LINE_HEIGHT,
        )
        rebuildFormatting()
    }

    override fun setMarginPreset(preset: MarginPreset) {
        _marginPresetFlow.value = preset
        rebuildFormatting()
    }

    override fun setJustified(justified: Boolean) {
        _justifiedFlow.value = justified
        rebuildFormatting()
    }

    override fun setKompaktPreviewMode(mode: KompaktPreviewMode) {
        _kompaktPreviewModeFlow.value = mode
    }

    override fun setLastSyncEpochMs(epochMs: Long?) {
        _lastSyncEpochMsFlow.value = epochMs
    }

    override fun resetSyncState() {
        lastReaderSyncIso = null
        _lastSyncEpochMsFlow.value = null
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
}

class SharedPrefsAppPreferences(context: Context) : AppPreferences {
    private val prefs: SharedPreferences =
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    private val _nightModeFlow = MutableStateFlow(prefs.getBoolean(KEY_NIGHT_MODE, false))
    private val _wifiOnlyDownloadsFlow = MutableStateFlow(prefs.getBoolean(KEY_WIFI_ONLY, true))
    private val _postSessionsToFeedFlow = MutableStateFlow(prefs.getBoolean(KEY_POST_SESSIONS_TO_FEED, false))
    private val _fontFamilyFlow = MutableStateFlow(
        ReaderFontFamily.fromStorageKey(prefs.getString(KEY_FONT_FAMILY, null)),
    )
    private val _fontSizeSpFlow = MutableStateFlow(
        prefs.getInt(KEY_FONT_SIZE_SP, AppPreferences.DEFAULT_FONT_SIZE_SP)
            .coerceIn(AppPreferences.MIN_FONT_SIZE_SP, AppPreferences.MAX_FONT_SIZE_SP),
    )
    private val _lineHeightMultiplierFlow = MutableStateFlow(
        prefs.getFloat(KEY_LINE_HEIGHT, AppPreferences.DEFAULT_LINE_HEIGHT)
            .coerceIn(AppPreferences.MIN_LINE_HEIGHT, AppPreferences.MAX_LINE_HEIGHT),
    )
    private val _marginPresetFlow = MutableStateFlow(
        MarginPreset.fromStorageKey(prefs.getString(KEY_MARGIN_PRESET, null)),
    )
    private val _justifiedFlow = MutableStateFlow(prefs.getBoolean(KEY_JUSTIFIED, true))
    private val _formattingFlow = MutableStateFlow(
        ReaderFormatting(
            fontFamily = _fontFamilyFlow.value,
            fontSizeSp = _fontSizeSpFlow.value,
            lineHeightMultiplier = _lineHeightMultiplierFlow.value,
            marginPreset = _marginPresetFlow.value,
            justified = _justifiedFlow.value,
        ),
    )
    private val _kompaktPreviewModeFlow = MutableStateFlow(
        KompaktPreviewMode.fromStorageKey(prefs.getString(KEY_KOMPAKT_PREVIEW_MODE, null)),
    )
    private val _lastSyncEpochMsFlow = MutableStateFlow(
        prefs.getLong(KEY_LAST_SYNC_MS, -1L).takeIf { it > 0L },
    )

    override val nightModeFlow: StateFlow<Boolean> = _nightModeFlow.asStateFlow()
    override val wifiOnlyDownloadsFlow: StateFlow<Boolean> = _wifiOnlyDownloadsFlow.asStateFlow()
    override val postSessionsToFeedFlow: StateFlow<Boolean> = _postSessionsToFeedFlow.asStateFlow()
    override val fontFamilyFlow: StateFlow<ReaderFontFamily> = _fontFamilyFlow.asStateFlow()
    override val fontSizeSpFlow: StateFlow<Int> = _fontSizeSpFlow.asStateFlow()
    override val lineHeightMultiplierFlow: StateFlow<Float> = _lineHeightMultiplierFlow.asStateFlow()
    override val marginPresetFlow: StateFlow<MarginPreset> = _marginPresetFlow.asStateFlow()
    override val justifiedFlow: StateFlow<Boolean> = _justifiedFlow.asStateFlow()
    override val formattingFlow: StateFlow<ReaderFormatting> = _formattingFlow.asStateFlow()
    override val kompaktPreviewModeFlow: StateFlow<KompaktPreviewMode> = _kompaktPreviewModeFlow.asStateFlow()
    override val lastSyncEpochMsFlow: StateFlow<Long?> = _lastSyncEpochMsFlow.asStateFlow()

    override var lastReaderSyncIso: String?
        get() = prefs.getString(KEY_LAST_READER_SYNC_ISO, null)?.takeIf { it.isNotBlank() }
        set(value) {
            if (value.isNullOrBlank()) {
                prefs.edit().remove(KEY_LAST_READER_SYNC_ISO).apply()
            } else {
                prefs.edit().putString(KEY_LAST_READER_SYNC_ISO, value).apply()
            }
        }

    override fun setNightMode(enabled: Boolean) {
        prefs.edit().putBoolean(KEY_NIGHT_MODE, enabled).apply()
        _nightModeFlow.value = enabled
    }

    override fun setWifiOnlyDownloads(wifiOnly: Boolean) {
        prefs.edit().putBoolean(KEY_WIFI_ONLY, wifiOnly).apply()
        _wifiOnlyDownloadsFlow.value = wifiOnly
    }

    override fun setPostSessionsToFeed(postToFeed: Boolean) {
        prefs.edit().putBoolean(KEY_POST_SESSIONS_TO_FEED, postToFeed).apply()
        _postSessionsToFeedFlow.value = postToFeed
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
        val clamped = multiplier.coerceIn(AppPreferences.MIN_LINE_HEIGHT, AppPreferences.MAX_LINE_HEIGHT)
        prefs.edit().putFloat(KEY_LINE_HEIGHT, clamped).apply()
        _lineHeightMultiplierFlow.value = clamped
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

    override fun setKompaktPreviewMode(mode: KompaktPreviewMode) {
        prefs.edit().putString(KEY_KOMPAKT_PREVIEW_MODE, mode.name).apply()
        _kompaktPreviewModeFlow.value = mode
    }

    override fun setLastSyncEpochMs(epochMs: Long?) {
        prefs.edit().putLong(KEY_LAST_SYNC_MS, epochMs ?: -1L).apply()
        _lastSyncEpochMsFlow.value = epochMs
    }

    override fun resetSyncState() {
        prefs.edit()
            .remove(KEY_LAST_READER_SYNC_ISO)
            .remove(KEY_LAST_SYNC_MS)
            .apply()
        _lastSyncEpochMsFlow.value = null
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
        private const val KEY_NIGHT_MODE = "night_mode"
        private const val KEY_WIFI_ONLY = "wifi_only_downloads"
        private const val KEY_POST_SESSIONS_TO_FEED = "post_sessions_to_feed"
        private const val KEY_FONT_FAMILY = "font_family"
        private const val KEY_FONT_SIZE_SP = "font_size_sp"
        private const val KEY_LINE_HEIGHT = "line_height_multiplier"
        private const val KEY_MARGIN_PRESET = "margin_preset"
        private const val KEY_JUSTIFIED = "justified"
        private const val KEY_KOMPAKT_PREVIEW_MODE = "kompakt_preview_mode"
        private const val KEY_LAST_SYNC_MS = "last_sync_epoch_ms"
        private const val KEY_LAST_READER_SYNC_ISO = "last_reader_sync_iso"
    }
}
