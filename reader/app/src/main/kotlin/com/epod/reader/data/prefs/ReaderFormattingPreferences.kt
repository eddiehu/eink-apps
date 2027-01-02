package com.epod.reader.data.prefs

import android.content.SharedPreferences
import com.epod.eink.system.CutoutOverlayMode
import com.epod.eink.system.MuditaDisplayMode
import com.epod.eink.ui.font.EInkFontCatalog
import com.epod.eink.ui.font.EInkFontFamily
import com.epod.eink.ui.font.EInkFontSelection
import com.epod.eink.ui.font.EInkFontWeight
import com.epod.reader.backends.common.SharedJson
import com.epod.reader.engine.model.DisplayConfigBucket
import com.epod.reader.engine.model.MarginPreset
import com.epod.reader.engine.model.PublisherStyleOptions
import com.epod.reader.engine.model.ReaderFontFamily
import com.epod.reader.engine.model.ReaderFooterMetricMode
import com.epod.reader.engine.model.ReaderFormatting
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.Serializable

interface ReaderFormattingPreferences {
    val readingFontSelectionsFlow: StateFlow<Map<HomeTabKey, EInkFontSelection>>
    val fontFamilyFlow: StateFlow<ReaderFontFamily>
    val formattingByBucketFlow: StateFlow<Map<DisplayConfigBucket, ReaderFormatting>>
    val footerMetricModesFlow: StateFlow<Map<HomeTabKey, ReaderFooterMetricMode>>
    val compactBookFooterShowClockFlow: StateFlow<Boolean>
    val readerPaginationEnabledFlow: StateFlow<Map<HomeTabKey, Boolean>>
    val cutoutOverlayModeFlow: StateFlow<CutoutOverlayMode>
        get() = MutableStateFlow(CutoutOverlayMode.OFF)
    val readerMuditaDisplayModesFlow: StateFlow<Map<HomeTabKey, MuditaDisplayMode>>
        get() = MutableStateFlow(HomeTabKey.entries.associateWith { MuditaDisplayMode.READER_DEFAULT })
    val readingCharsPerMinuteByTabFlow: StateFlow<Map<HomeTabKey, Float>>
    val defaultBookPublisherStylesFlow: StateFlow<PublisherStyleOptions>
        get() = MutableStateFlow(PublisherStyleOptions.DEFAULT)
    val bookPublisherStyleOverridesFlow: StateFlow<Map<String, PublisherStyleOptions>>
        get() = MutableStateFlow(emptyMap())

    fun formattingFor(bucket: DisplayConfigBucket): ReaderFormatting =
        formattingByBucketFlow.value[bucket] ?: ReaderFormatting.defaultsFor(bucket, fontFamilyFlow.value)

    fun formattingFor(
        bucket: DisplayConfigBucket,
        tabKey: HomeTabKey,
        customFontGeneration: Long = 0L,
        userFonts: List<EInkFontFamily> = emptyList(),
        docId: String? = null,
        isBook: Boolean = false,
    ): ReaderFormatting {
        val base = formattingFor(bucket)
        val selection = readingFontSelectionFor(tabKey)
        val resolved = EInkFontCatalog.resolveSelectableOrFallback(
            fontId = selection.fontId,
            userFonts = userFonts,
            fallbackId = EInkFontCatalog.DEFAULT_READING_FONT_ID,
        )
        return base.copy(
            fontFamily = ReaderFontFamily.fromCategory(resolved.category),
            fontId = resolved.id,
            fontWeight = resolved.effectiveWeight(selection.weight),
            fontWidthPercent = resolved.effectiveWidthPercent(selection.widthPercent),
            customFontGeneration = customFontGeneration,
            publisherStyles = resolvedPublisherStylesFor(docId, isBook),
        )
    }

    fun setDefaultBookPublisherStyles(options: PublisherStyleOptions) {}
    fun setBookPublisherStyles(docId: String, options: PublisherStyleOptions) {}
    fun clearBookPublisherStyles(docId: String) {}
    fun hasBookPublisherStyleOverride(docId: String): Boolean =
        docId in bookPublisherStyleOverridesFlow.value

    fun resolvedPublisherStylesFor(docId: String?, isBook: Boolean): PublisherStyleOptions =
        if (!isBook || docId.isNullOrBlank()) {
            PublisherStyleOptions.ALL_OFF
        } else {
            bookPublisherStyleOverridesFlow.value[docId] ?: defaultBookPublisherStylesFlow.value
        }

    fun readingFontSelectionFor(tabKey: HomeTabKey): EInkFontSelection =
        readingFontSelectionsFlow.value[tabKey]
            ?: EInkFontSelection(EInkFontCatalog.DEFAULT_READING_FONT_ID, EInkFontWeight.REGULAR)

    fun setReadingFontSelection(tabKey: HomeTabKey, selection: EInkFontSelection)
    fun setFontFamily(family: ReaderFontFamily)
    fun setFontSizeSp(bucket: DisplayConfigBucket, sizeSp: Int)
    fun setLineHeightMultiplier(bucket: DisplayConfigBucket, multiplier: Float)
    fun setHorizontalMarginDp(bucket: DisplayConfigBucket, marginDp: Int)
    fun setVerticalMarginDp(bucket: DisplayConfigBucket, marginDp: Int)
    fun setJustified(bucket: DisplayConfigBucket, justified: Boolean)
    fun setDualPane(bucket: DisplayConfigBucket, enabled: Boolean)

    fun footerMetricMode(itemType: HomeTabKey): ReaderFooterMetricMode =
        (footerMetricModesFlow.value[itemType] ?: ReaderFooterMetricMode.PAGES_LEFT_IN_BOOK)
            .normalized(isBook = itemType == HomeTabKey.BOOKS)

    fun setFooterMetricMode(itemType: HomeTabKey, mode: ReaderFooterMetricMode)
    fun setCompactBookFooterShowClock(showClock: Boolean)

    fun isReaderPaginationEnabled(itemType: HomeTabKey): Boolean =
        readerPaginationEnabledFlow.value[itemType] ?: false

    fun setReaderPaginationEnabled(itemType: HomeTabKey, enabled: Boolean)
    fun setCutoutOverlayMode(mode: CutoutOverlayMode) {}

    fun readerMuditaDisplayModeFor(tabKey: HomeTabKey): MuditaDisplayMode =
        readerMuditaDisplayModesFlow.value[tabKey] ?: MuditaDisplayMode.READER_DEFAULT

    fun setReaderMuditaDisplayMode(tabKey: HomeTabKey, mode: MuditaDisplayMode) {}

    fun readingCharsPerMinute(itemType: HomeTabKey): Float =
        readingCharsPerMinuteByTabFlow.value[itemType.readingPaceBucket()]
            ?: ReadingPaceTracker.DEFAULT_CHARS_PER_MINUTE

    fun setReadingCharsPerMinute(itemType: HomeTabKey, charsPerMinute: Float)
}

internal class SharedPrefsReaderFormattingPreferences(
    private val prefs: SharedPreferences,
) : ReaderFormattingPreferences {
    private val _fontFamilyFlow = MutableStateFlow(
        ReaderFontFamily.fromStorageKey(prefs.getString(KEY_FONT_FAMILY, null)),
    )
    private val _readingFontSelectionsFlow by lazy {
        MutableStateFlow(loadReadingFontSelections(_fontFamilyFlow.value))
    }
    private val _formattingByBucketFlow by lazy {
        MutableStateFlow(loadFormattingByBucket(_fontFamilyFlow.value))
    }
    private val _footerMetricModesFlow by lazy { MutableStateFlow(loadFooterMetricModes()) }
    private val _compactBookFooterShowClockFlow = MutableStateFlow(
        prefs.getBoolean(KEY_COMPACT_BOOK_FOOTER_SHOW_CLOCK, false),
    )
    private val _readerPaginationEnabledFlow by lazy { MutableStateFlow(loadReaderPaginationEnabled()) }
    private val _cutoutOverlayModeFlow = MutableStateFlow(
        CutoutOverlayMode.fromStorageKey(prefs.getString(KEY_CUTOUT_OVERLAY_MODE, null)),
    )
    private val _readerMuditaDisplayModesFlow by lazy {
        MutableStateFlow(loadReaderMuditaDisplayModes())
    }
    private val _readingCharsPerMinuteByTabFlow by lazy {
        MutableStateFlow(loadReadingCharsPerMinuteByTab())
    }
    private val publisherStyleOverridesLock = Any()
    private val _defaultBookPublisherStylesFlow by lazy {
        MutableStateFlow(loadDefaultBookPublisherStyles())
    }
    private val _bookPublisherStyleOverridesMap by lazy {
        loadBookPublisherStyleOverridesMap()
    }
    private val _bookPublisherStyleOverridesFlow by lazy {
        MutableStateFlow(synchronized(publisherStyleOverridesLock) { _bookPublisherStyleOverridesMap.toMap() })
    }

    override val readingFontSelectionsFlow: StateFlow<Map<HomeTabKey, EInkFontSelection>> by lazy {
        _readingFontSelectionsFlow.asStateFlow()
    }
    override val fontFamilyFlow: StateFlow<ReaderFontFamily> = _fontFamilyFlow.asStateFlow()
    override val formattingByBucketFlow: StateFlow<Map<DisplayConfigBucket, ReaderFormatting>> by lazy {
        _formattingByBucketFlow.asStateFlow()
    }
    override val footerMetricModesFlow: StateFlow<Map<HomeTabKey, ReaderFooterMetricMode>> by lazy {
        _footerMetricModesFlow.asStateFlow()
    }
    override val compactBookFooterShowClockFlow: StateFlow<Boolean> =
        _compactBookFooterShowClockFlow.asStateFlow()
    override val readerPaginationEnabledFlow: StateFlow<Map<HomeTabKey, Boolean>> by lazy {
        _readerPaginationEnabledFlow.asStateFlow()
    }
    override val cutoutOverlayModeFlow: StateFlow<CutoutOverlayMode> = _cutoutOverlayModeFlow.asStateFlow()
    override val readerMuditaDisplayModesFlow: StateFlow<Map<HomeTabKey, MuditaDisplayMode>> by lazy {
        _readerMuditaDisplayModesFlow.asStateFlow()
    }
    override val readingCharsPerMinuteByTabFlow: StateFlow<Map<HomeTabKey, Float>> by lazy {
        _readingCharsPerMinuteByTabFlow.asStateFlow()
    }
    override val defaultBookPublisherStylesFlow: StateFlow<PublisherStyleOptions> by lazy {
        _defaultBookPublisherStylesFlow.asStateFlow()
    }
    override val bookPublisherStyleOverridesFlow: StateFlow<Map<String, PublisherStyleOptions>> by lazy {
        _bookPublisherStyleOverridesFlow.asStateFlow()
    }

    override fun setReadingFontSelection(tabKey: HomeTabKey, selection: EInkFontSelection) {
        val normalized = selection.normalized(EInkFontCatalog.DEFAULT_READING_FONT_ID)
        EInkFontSelection.writeToPrefs(
            prefs = prefs,
            selection = normalized,
            fontIdKey = readingFontIdPrefKey(tabKey),
            weightKey = readingFontWeightPrefKey(tabKey),
            defaultFontId = EInkFontCatalog.DEFAULT_READING_FONT_ID,
            widthKey = readingFontWidthPrefKey(tabKey),
        )
        _readingFontSelectionsFlow.value = _readingFontSelectionsFlow.value + (tabKey to normalized)
    }

    override fun setFontFamily(family: ReaderFontFamily) {
        prefs.edit().putString(KEY_FONT_FAMILY, family.name).apply()
        _fontFamilyFlow.value = family
        val mapped = EInkFontSelection(fontId = family.defaultFontId, weight = EInkFontWeight.REGULAR)
        val updatedTabs = HomeTabKey.entries.associateWith { tab ->
            EInkFontSelection.writeToPrefs(
                prefs = prefs,
                selection = mapped,
                fontIdKey = readingFontIdPrefKey(tab),
                weightKey = readingFontWeightPrefKey(tab),
                defaultFontId = EInkFontCatalog.DEFAULT_READING_FONT_ID,
                widthKey = readingFontWidthPrefKey(tab),
            )
            mapped
        }
        _readingFontSelectionsFlow.value = updatedTabs
        _formattingByBucketFlow.value = _formattingByBucketFlow.value.mapValues { (_, fmt) ->
            fmt.copy(fontFamily = family, fontId = family.defaultFontId, fontWidthPercent = null)
        }
    }

    override fun setFontSizeSp(bucket: DisplayConfigBucket, sizeSp: Int) {
        val clamped = sizeSp.coerceIn(AppPreferences.MIN_FONT_SIZE_SP, AppPreferences.MAX_FONT_SIZE_SP)
        prefs.edit().putInt(fontSizePrefKey(bucket), clamped).apply()
        updateBucketFormatting(bucket) { it.copy(fontSizeSp = clamped) }
    }

    override fun setLineHeightMultiplier(bucket: DisplayConfigBucket, multiplier: Float) {
        val normalized = ReaderFormatting.normalizeLineHeight(multiplier)
        prefs.edit().putFloat(lineHeightPrefKey(bucket), normalized).apply()
        updateBucketFormatting(bucket) { it.copy(lineHeightMultiplier = normalized) }
    }

    override fun setHorizontalMarginDp(bucket: DisplayConfigBucket, marginDp: Int) {
        val clamped = ReaderFormatting.clampHorizontalMarginDp(marginDp)
        prefs.edit().putInt(horizontalMarginPrefKey(bucket), clamped).apply()
        updateBucketFormatting(bucket) { it.copy(horizontalMarginDp = clamped) }
    }

    override fun setVerticalMarginDp(bucket: DisplayConfigBucket, marginDp: Int) {
        val clamped = ReaderFormatting.clampVerticalMarginDp(marginDp)
        prefs.edit().putInt(verticalMarginPrefKey(bucket), clamped).apply()
        updateBucketFormatting(bucket) { it.copy(verticalMarginDp = clamped) }
    }

    override fun setJustified(bucket: DisplayConfigBucket, justified: Boolean) {
        prefs.edit().putBoolean(justifiedPrefKey(bucket), justified).apply()
        updateBucketFormatting(bucket) { it.copy(justified = justified) }
    }

    override fun setDualPane(bucket: DisplayConfigBucket, enabled: Boolean) {
        val effective = enabled && bucket.supportsDualPane
        prefs.edit().putBoolean(dualPanePrefKey(bucket), effective).apply()
        updateBucketFormatting(bucket) { it.copy(dualPane = effective) }
    }

    override fun setFooterMetricMode(itemType: HomeTabKey, mode: ReaderFooterMetricMode) {
        val normalized = mode.normalized(isBook = itemType == HomeTabKey.BOOKS)
        prefs.edit().putString(footerMetricPrefKey(itemType), normalized.name).apply()
        _footerMetricModesFlow.value = _footerMetricModesFlow.value + (itemType to normalized)
    }

    override fun setCompactBookFooterShowClock(showClock: Boolean) {
        prefs.edit().putBoolean(KEY_COMPACT_BOOK_FOOTER_SHOW_CLOCK, showClock).apply()
        _compactBookFooterShowClockFlow.value = showClock
    }

    override fun setReaderPaginationEnabled(itemType: HomeTabKey, enabled: Boolean) {
        prefs.edit().putBoolean(readerPaginationPrefKey(itemType), enabled).apply()
        _readerPaginationEnabledFlow.value = _readerPaginationEnabledFlow.value + (itemType to enabled)
    }

    override fun setCutoutOverlayMode(mode: CutoutOverlayMode) {
        prefs.edit().putString(KEY_CUTOUT_OVERLAY_MODE, mode.storageKey).apply()
        _cutoutOverlayModeFlow.value = mode
    }

    override fun setReaderMuditaDisplayMode(tabKey: HomeTabKey, mode: MuditaDisplayMode) {
        MuditaDisplayMode.writeToPrefs(
            prefs = prefs,
            mode = mode,
            key = readerMuditaDisplayModePrefKey(tabKey),
        )
        _readerMuditaDisplayModesFlow.value = _readerMuditaDisplayModesFlow.value + (tabKey to mode)
    }

    override fun setReadingCharsPerMinute(itemType: HomeTabKey, charsPerMinute: Float) {
        if (itemType == HomeTabKey.FEED) return
        val clamped = sanitizeReadingCharsPerMinute(charsPerMinute)
        when (itemType) {
            HomeTabKey.FEED -> Unit
            HomeTabKey.LATER -> {
                prefs.edit().putFloat(KEY_READING_CHARS_PER_MINUTE_LATER, clamped).apply()
                _readingCharsPerMinuteByTabFlow.value = _readingCharsPerMinuteByTabFlow.value + mapOf(
                    HomeTabKey.LATER to clamped,
                    HomeTabKey.FEED to clamped,
                )
            }
            HomeTabKey.BOOKS -> {
                prefs.edit().putFloat(KEY_READING_CHARS_PER_MINUTE_BOOKS, clamped).apply()
                _readingCharsPerMinuteByTabFlow.value =
                    _readingCharsPerMinuteByTabFlow.value + (HomeTabKey.BOOKS to clamped)
            }
        }
    }

    override fun setDefaultBookPublisherStyles(options: PublisherStyleOptions) {
        val encoded = SharedJson.json.encodeToString(PublisherStyleOptions.serializer(), options)
        prefs.edit().putString(KEY_DEFAULT_BOOK_PUBLISHER_STYLES, encoded).apply()
        _defaultBookPublisherStylesFlow.value = options
    }

    override fun setBookPublisherStyles(docId: String, options: PublisherStyleOptions) {
        val cleanId = docId.trim()
        if (cleanId.isEmpty()) return
        val snapshot: Map<String, PublisherStyleOptions>
        val encoded: String
        synchronized(publisherStyleOverridesLock) {
            if (options == _defaultBookPublisherStylesFlow.value) {
                _bookPublisherStyleOverridesMap.remove(cleanId)
            } else {
                _bookPublisherStyleOverridesMap.remove(cleanId)
                _bookPublisherStyleOverridesMap[cleanId] = options
                while (_bookPublisherStyleOverridesMap.size > AppPreferences.MAX_BOOK_PUBLISHER_STYLE_OVERRIDES) {
                    val eldestKey = _bookPublisherStyleOverridesMap.keys.firstOrNull() ?: break
                    _bookPublisherStyleOverridesMap.remove(eldestKey)
                }
            }
            snapshot = _bookPublisherStyleOverridesMap.toMap()
            encoded = encodeBookStyleOverrides(snapshot)
        }
        prefs.edit().putString(KEY_BOOK_PUBLISHER_STYLE_OVERRIDES, encoded).apply()
        _bookPublisherStyleOverridesFlow.value = snapshot
    }

    override fun clearBookPublisherStyles(docId: String) {
        val cleanId = docId.trim()
        if (cleanId.isEmpty()) return
        val snapshot: Map<String, PublisherStyleOptions>
        val encoded: String
        synchronized(publisherStyleOverridesLock) {
            if (_bookPublisherStyleOverridesMap.remove(cleanId) == null) return
            snapshot = _bookPublisherStyleOverridesMap.toMap()
            encoded = encodeBookStyleOverrides(snapshot)
        }
        if (snapshot.isEmpty()) {
            prefs.edit().remove(KEY_BOOK_PUBLISHER_STYLE_OVERRIDES).apply()
        } else {
            prefs.edit().putString(KEY_BOOK_PUBLISHER_STYLE_OVERRIDES, encoded).apply()
        }
        _bookPublisherStyleOverridesFlow.value = snapshot
    }

    fun warmForStartup() {
        _readingFontSelectionsFlow.value
        _formattingByBucketFlow.value
        _footerMetricModesFlow.value
        _readerPaginationEnabledFlow.value
        _readerMuditaDisplayModesFlow.value
        _readingCharsPerMinuteByTabFlow.value
        _defaultBookPublisherStylesFlow.value
        _bookPublisherStyleOverridesFlow.value
    }

    private fun loadReadingFontSelections(
        legacyFontFamily: ReaderFontFamily,
    ): Map<HomeTabKey, EInkFontSelection> {
        val hasLegacy = prefs.contains(KEY_FONT_FAMILY)
        val defaultSelection = if (hasLegacy) {
            EInkFontSelection(fontId = legacyFontFamily.defaultFontId, weight = EInkFontWeight.REGULAR)
        } else {
            EInkFontSelection(fontId = EInkFontCatalog.DEFAULT_READING_FONT_ID, weight = EInkFontWeight.REGULAR)
        }
        return HomeTabKey.entries.associateWith { tab ->
            val idKey = readingFontIdPrefKey(tab)
            val weightKey = readingFontWeightPrefKey(tab)
            val widthKey = readingFontWidthPrefKey(tab)
            if (prefs.contains(idKey) || prefs.contains(weightKey) || prefs.contains(widthKey)) {
                EInkFontSelection.readFromPrefs(
                    prefs = prefs,
                    fontIdKey = idKey,
                    weightKey = weightKey,
                    defaultFontId = defaultSelection.fontId,
                    widthKey = widthKey,
                )
            } else {
                defaultSelection
            }
        }
    }

    private fun readingFontIdPrefKey(tab: HomeTabKey): String = when (tab) {
        HomeTabKey.FEED -> KEY_READING_FONT_ID_FEED
        HomeTabKey.LATER -> KEY_READING_FONT_ID_LATER
        HomeTabKey.BOOKS -> KEY_READING_FONT_ID_BOOKS
    }

    private fun readingFontWeightPrefKey(tab: HomeTabKey): String = when (tab) {
        HomeTabKey.FEED -> KEY_READING_FONT_WEIGHT_FEED
        HomeTabKey.LATER -> KEY_READING_FONT_WEIGHT_LATER
        HomeTabKey.BOOKS -> KEY_READING_FONT_WEIGHT_BOOKS
    }

    private fun readingFontWidthPrefKey(tab: HomeTabKey): String = when (tab) {
        HomeTabKey.FEED -> KEY_READING_FONT_WIDTH_FEED
        HomeTabKey.LATER -> KEY_READING_FONT_WIDTH_LATER
        HomeTabKey.BOOKS -> KEY_READING_FONT_WIDTH_BOOKS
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

    private fun loadReaderMuditaDisplayModes(): Map<HomeTabKey, MuditaDisplayMode> {
        val legacyFallback = MuditaDisplayMode.readFromPrefs(
            prefs = prefs,
            key = MuditaDisplayMode.READER_PREF_KEY,
            default = MuditaDisplayMode.READER_DEFAULT,
        )
        return HomeTabKey.entries.associateWith { tab ->
            val key = readerMuditaDisplayModePrefKey(tab)
            if (prefs.contains(key)) {
                MuditaDisplayMode.readFromPrefs(
                    prefs = prefs,
                    key = key,
                    default = MuditaDisplayMode.READER_DEFAULT,
                )
            } else {
                legacyFallback
            }
        }
    }

    private fun readerMuditaDisplayModePrefKey(tabKey: HomeTabKey): String = when (tabKey) {
        HomeTabKey.FEED -> KEY_READER_MUDITA_DISPLAY_MODE_FEED
        HomeTabKey.LATER -> KEY_READER_MUDITA_DISPLAY_MODE_LATER
        HomeTabKey.BOOKS -> KEY_READER_MUDITA_DISPLAY_MODE_BOOKS
    }

    private fun loadReadingCharsPerMinuteByTab(): Map<HomeTabKey, Float> {
        val legacyRate = if (prefs.contains(KEY_READING_CHARS_PER_MINUTE)) {
            sanitizeReadingCharsPerMinute(
                prefs.getFloat(KEY_READING_CHARS_PER_MINUTE, ReadingPaceTracker.DEFAULT_CHARS_PER_MINUTE),
            )
        } else {
            ReadingPaceTracker.DEFAULT_CHARS_PER_MINUTE
        }
        val laterRate = loadPaceForBucket(KEY_READING_CHARS_PER_MINUTE_LATER, legacyRate)
        val booksRate = loadPaceForBucket(KEY_READING_CHARS_PER_MINUTE_BOOKS, legacyRate)
        return mapOf(
            HomeTabKey.FEED to laterRate,
            HomeTabKey.LATER to laterRate,
            HomeTabKey.BOOKS to booksRate,
        )
    }

    private fun loadPaceForBucket(key: String, fallback: Float): Float =
        if (prefs.contains(key)) {
            sanitizeReadingCharsPerMinute(
                prefs.getFloat(key, ReadingPaceTracker.DEFAULT_CHARS_PER_MINUTE),
            )
        } else {
            fallback
        }

    private fun sanitizeReadingCharsPerMinute(value: Float): Float =
        (value.takeIf { it.isFinite() } ?: ReadingPaceTracker.DEFAULT_CHARS_PER_MINUTE)
            .coerceIn(ReadingPaceTracker.MIN_CHARS_PER_MINUTE, ReadingPaceTracker.MAX_CHARS_PER_MINUTE)

    private fun loadFormattingByBucket(
        globalFontFamily: ReaderFontFamily,
    ): Map<DisplayConfigBucket, ReaderFormatting> {
        return DisplayConfigBucket.entries.associateWith { bucket ->
            val defaults = ReaderFormatting.defaultsFor(bucket, globalFontFamily)
            val hasBucketKeys = prefs.contains(fontSizePrefKey(bucket)) ||
                prefs.contains(lineHeightPrefKey(bucket)) ||
                prefs.contains(horizontalMarginPrefKey(bucket)) ||
                prefs.contains(verticalMarginPrefKey(bucket)) ||
                prefs.contains(justifiedPrefKey(bucket)) ||
                prefs.contains(dualPanePrefKey(bucket))

            if (!hasBucketKeys && bucket == DisplayConfigBucket.COMPACT_PORTRAIT && hasLegacyFormattingKeys()) {
                val migratedPreset = if (prefs.contains(KEY_MARGIN_PRESET)) {
                    MarginPreset.fromStorageKey(prefs.getString(KEY_MARGIN_PRESET, null))
                } else {
                    null
                }
                val migrated = ReaderFormatting(
                    fontFamily = globalFontFamily,
                    fontSizeSp = if (prefs.contains(KEY_FONT_SIZE_SP)) {
                        prefs.getInt(KEY_FONT_SIZE_SP, defaults.fontSizeSp)
                            .coerceIn(AppPreferences.MIN_FONT_SIZE_SP, AppPreferences.MAX_FONT_SIZE_SP)
                    } else {
                        defaults.fontSizeSp
                    },
                    lineHeightMultiplier = if (prefs.contains(KEY_LINE_HEIGHT)) {
                        ReaderFormatting.normalizeLineHeight(
                            prefs.getFloat(KEY_LINE_HEIGHT, defaults.lineHeightMultiplier),
                        )
                    } else {
                        defaults.lineHeightMultiplier
                    },
                    horizontalMarginDp = ReaderFormatting.clampHorizontalMarginDp(
                        migratedPreset?.horizontalDp ?: defaults.horizontalMarginDp,
                    ),
                    verticalMarginDp = ReaderFormatting.clampVerticalMarginDp(
                        migratedPreset?.verticalDp ?: defaults.verticalMarginDp,
                    ),
                    justified = if (prefs.contains(KEY_JUSTIFIED)) {
                        prefs.getBoolean(KEY_JUSTIFIED, defaults.justified)
                    } else {
                        defaults.justified
                    },
                    dualPane = false,
                )
                prefs.edit()
                    .putInt(fontSizePrefKey(bucket), migrated.fontSizeSp)
                    .putFloat(lineHeightPrefKey(bucket), migrated.lineHeightMultiplier)
                    .putInt(horizontalMarginPrefKey(bucket), migrated.horizontalMarginDp)
                    .putInt(verticalMarginPrefKey(bucket), migrated.verticalMarginDp)
                    .putBoolean(justifiedPrefKey(bucket), migrated.justified)
                    .putBoolean(dualPanePrefKey(bucket), false)
                    .apply()
                migrated
            } else {
                ReaderFormatting(
                    fontFamily = globalFontFamily,
                    fontSizeSp = prefs.getInt(fontSizePrefKey(bucket), defaults.fontSizeSp)
                        .coerceIn(AppPreferences.MIN_FONT_SIZE_SP, AppPreferences.MAX_FONT_SIZE_SP),
                    lineHeightMultiplier = ReaderFormatting.normalizeLineHeight(
                        prefs.getFloat(lineHeightPrefKey(bucket), defaults.lineHeightMultiplier),
                    ),
                    horizontalMarginDp = ReaderFormatting.clampHorizontalMarginDp(
                        prefs.getInt(horizontalMarginPrefKey(bucket), defaults.horizontalMarginDp),
                    ),
                    verticalMarginDp = ReaderFormatting.clampVerticalMarginDp(
                        prefs.getInt(verticalMarginPrefKey(bucket), defaults.verticalMarginDp),
                    ),
                    justified = prefs.getBoolean(justifiedPrefKey(bucket), defaults.justified),
                    dualPane = bucket.supportsDualPane &&
                        prefs.getBoolean(dualPanePrefKey(bucket), defaults.dualPane),
                )
            }
        }
    }

    private fun hasLegacyFormattingKeys(): Boolean =
        prefs.contains(KEY_FONT_SIZE_SP) ||
            prefs.contains(KEY_LINE_HEIGHT) ||
            prefs.contains(KEY_MARGIN_PRESET) ||
            prefs.contains(KEY_JUSTIFIED)

    private fun updateBucketFormatting(
        bucket: DisplayConfigBucket,
        transform: (ReaderFormatting) -> ReaderFormatting,
    ) {
        val currentMap = _formattingByBucketFlow.value
        val current = currentMap[bucket] ?: ReaderFormatting.defaultsFor(bucket, _fontFamilyFlow.value)
        _formattingByBucketFlow.value = currentMap + (bucket to transform(current))
    }

    private fun fontSizePrefKey(bucket: DisplayConfigBucket): String =
        "fmt_${bucket.storageKey}_font_size_sp"

    private fun lineHeightPrefKey(bucket: DisplayConfigBucket): String =
        "fmt_${bucket.storageKey}_line_height"

    private fun horizontalMarginPrefKey(bucket: DisplayConfigBucket): String =
        "fmt_${bucket.storageKey}_h_margin_dp"

    private fun verticalMarginPrefKey(bucket: DisplayConfigBucket): String =
        "fmt_${bucket.storageKey}_v_margin_dp"

    private fun justifiedPrefKey(bucket: DisplayConfigBucket): String =
        "fmt_${bucket.storageKey}_justified"

    private fun dualPanePrefKey(bucket: DisplayConfigBucket): String =
        "fmt_${bucket.storageKey}_dual_pane"

    private fun loadDefaultBookPublisherStyles(): PublisherStyleOptions {
        val raw = prefs.getString(KEY_DEFAULT_BOOK_PUBLISHER_STYLES, null)?.trim()?.takeIf { it.isNotEmpty() }
            ?: return PublisherStyleOptions.DEFAULT
        return runCatching {
            SharedJson.json.decodeFromString(PublisherStyleOptions.serializer(), raw)
        }.getOrDefault(PublisherStyleOptions.DEFAULT)
    }

    private fun loadBookPublisherStyleOverridesMap(): LinkedHashMap<String, PublisherStyleOptions> {
        val out = LinkedHashMap<String, PublisherStyleOptions>()
        val raw = prefs.getString(KEY_BOOK_PUBLISHER_STYLE_OVERRIDES, null)?.trim()?.takeIf { it.isNotEmpty() }
            ?: return out
        val decoded = runCatching {
            SharedJson.json.decodeFromString(PersistedBookStyleOverrides.serializer(), raw)
        }.getOrNull() ?: return out
        for (entry in decoded.entries) {
            val id = entry.docId.trim()
            if (id.isNotEmpty()) {
                out.remove(id)
                out[id] = entry.options
                while (out.size > AppPreferences.MAX_BOOK_PUBLISHER_STYLE_OVERRIDES) {
                    val eldest = out.keys.firstOrNull() ?: break
                    out.remove(eldest)
                }
            }
        }
        return out
    }

    private fun encodeBookStyleOverrides(map: Map<String, PublisherStyleOptions>): String {
        val payload = PersistedBookStyleOverrides(
            entries = map.entries.map { (docId, options) ->
                PersistedBookStyleOverrideEntry(docId = docId, options = options)
            },
        )
        return SharedJson.json.encodeToString(PersistedBookStyleOverrides.serializer(), payload)
    }

    @Serializable
    private data class PersistedBookStyleOverrideEntry(
        val docId: String,
        val options: PublisherStyleOptions,
    )

    @Serializable
    private data class PersistedBookStyleOverrides(
        val entries: List<PersistedBookStyleOverrideEntry> = emptyList(),
    )

    companion object {
        private const val KEY_DEFAULT_BOOK_PUBLISHER_STYLES = "default_book_publisher_styles"
        private const val KEY_BOOK_PUBLISHER_STYLE_OVERRIDES = "book_publisher_style_overrides"
        private const val KEY_FONT_FAMILY = "font_family"
        private const val KEY_READING_FONT_ID_FEED = "reading_font_id_feed"
        private const val KEY_READING_FONT_WEIGHT_FEED = "reading_font_weight_feed"
        private const val KEY_READING_FONT_WIDTH_FEED = "reading_font_width_feed"
        private const val KEY_READING_FONT_ID_LATER = "reading_font_id_later"
        private const val KEY_READING_FONT_WEIGHT_LATER = "reading_font_weight_later"
        private const val KEY_READING_FONT_WIDTH_LATER = "reading_font_width_later"
        private const val KEY_READING_FONT_ID_BOOKS = "reading_font_id_books"
        private const val KEY_READING_FONT_WEIGHT_BOOKS = "reading_font_weight_books"
        private const val KEY_READING_FONT_WIDTH_BOOKS = "reading_font_width_books"
        private const val KEY_FONT_SIZE_SP = "font_size_sp"
        private const val KEY_LINE_HEIGHT = "line_height_multiplier"
        private const val KEY_MARGIN_PRESET = "margin_preset"
        private const val KEY_JUSTIFIED = "justified"
        private const val KEY_FOOTER_METRIC_MODE = "footer_metric_mode"
        private const val KEY_FOOTER_METRIC_MODE_FEED = "footer_metric_mode_feed"
        private const val KEY_FOOTER_METRIC_MODE_LATER = "footer_metric_mode_later"
        private const val KEY_FOOTER_METRIC_MODE_BOOKS = "footer_metric_mode_books"
        private const val KEY_COMPACT_BOOK_FOOTER_SHOW_CLOCK = "compact_book_footer_show_clock"
        private const val KEY_READER_PAGINATION_FEED = "reader_pagination_feed"
        private const val KEY_READER_PAGINATION_LATER = "reader_pagination_later"
        private const val KEY_READER_PAGINATION_BOOKS = "reader_pagination_books"
        private const val KEY_READER_MUDITA_DISPLAY_MODE_FEED = "reader_mudita_display_mode_feed"
        private const val KEY_READER_MUDITA_DISPLAY_MODE_LATER = "reader_mudita_display_mode_later"
        private const val KEY_READER_MUDITA_DISPLAY_MODE_BOOKS = "reader_mudita_display_mode_books"
        private const val KEY_CUTOUT_OVERLAY_MODE = "cutout_overlay_mode"
        private const val KEY_READING_CHARS_PER_MINUTE = "reading_chars_per_minute"
        private const val KEY_READING_CHARS_PER_MINUTE_LATER = "reading_chars_per_minute_later"
        private const val KEY_READING_CHARS_PER_MINUTE_BOOKS = "reading_chars_per_minute_books"
    }
}
