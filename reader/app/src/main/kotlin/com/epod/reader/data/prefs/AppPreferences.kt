package com.epod.reader.data

import android.content.Context
import android.content.SharedPreferences
import com.epod.eink.preview.KompaktPreviewMode
import com.epod.eink.storage.EInkAppearancePreferences
import com.epod.eink.storage.SafeKey
import com.epod.eink.storage.SharedPrefsEInkAppearancePreferences
import com.epod.eink.system.CutoutOverlayMode
import com.epod.eink.system.LauncherIconManager
import com.epod.eink.system.LauncherIconStyle
import com.epod.eink.system.MuditaDisplayMode
import com.epod.eink.ui.font.EInkFontCatalog
import com.epod.eink.ui.font.EInkFontFamily
import com.epod.eink.ui.font.EInkFontSelection
import com.epod.eink.ui.font.EInkFontWeight
import com.epod.eink.ui.font.EInkUiFontScale
import com.epod.eink.ui.font.readUiFontFromPrefs
import com.epod.eink.ui.font.readUiFontScalePercentFromPrefs
import com.epod.eink.ui.font.writeUiFontScalePercentToPrefs
import com.epod.eink.ui.font.writeUiFontToPrefs
import com.epod.eink.ui.theme.DarkColorTheme
import com.epod.eink.ui.theme.LightColorTheme
import com.epod.eink.ui.theme.NightModeSetting
import com.epod.reader.backends.auth.TabSyncStateStore
import com.epod.reader.backends.common.SharedJson
import com.epod.reader.backends.model.TabSlot
import com.epod.reader.backends.model.TabSyncState
import com.epod.reader.engine.DisplayConfigBucket
import com.epod.reader.engine.MarginPreset
import com.epod.reader.engine.PublisherStyleOptions
import com.epod.reader.engine.ReaderFontFamily
import com.epod.reader.engine.ReaderFooterMetricMode
import com.epod.reader.engine.ReaderFormatting
import java.io.File
import java.nio.charset.StandardCharsets
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString

enum class HomeTabKey {
    FEED,
    LATER,
    BOOKS;

    fun readingPaceBucket(): HomeTabKey = when (this) {
        FEED, LATER -> LATER
        BOOKS -> BOOKS
    }

    companion object {
        fun fromStorageKey(value: String?): HomeTabKey = when (value?.trim()?.uppercase()) {
            "FEED" -> FEED
            "LATER", "ARTICLES" -> LATER
            "BOOKS" -> BOOKS
            else -> FEED
        }
    }
}

interface AppPreferences : EInkAppearancePreferences, TabSyncStateStore {
    val postSessionsToFeedFlow: StateFlow<Boolean>
    val selectedHomeTabFlow: StateFlow<HomeTabKey>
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
    val lastSyncEpochMsFlow: StateFlow<Long?>
    val readingCharsPerMinuteByTabFlow: StateFlow<Map<HomeTabKey, Float>>
    val canLoadMoreArchiveFlow: StateFlow<Boolean>
    val canLoadMoreFeedFlow: StateFlow<Boolean>
    val bookShelfFilterFlow: StateFlow<BookShelfFilter>
    val bookSortOptionFlow: StateFlow<BookSortOption>
    val bookViewModeFlow: StateFlow<BookViewMode>
    val bookPinReadingFirstFlow: StateFlow<Boolean>
    val bookStackSeriesFlow: StateFlow<Boolean>
    val lastReadBookIdFlow: StateFlow<String?>
    val lastReadLaterArticleIdFlow: StateFlow<String?>
    val defaultBookPublisherStylesFlow: StateFlow<PublisherStyleOptions>
        get() = MutableStateFlow(PublisherStyleOptions.DEFAULT)
    val bookPublisherStyleOverridesFlow: StateFlow<Map<String, PublisherStyleOptions>>
        get() = MutableStateFlow(emptyMap())
    val xrayModelIdFlow: StateFlow<String>
        get() = MutableStateFlow(XRayModelCatalog.DEFAULT_MODEL_ID)
    val xrayThinkingLevelFlow: StateFlow<XRayThinkingLevel>
        get() = MutableStateFlow(XRayThinkingLevel.AUTO)
    val xrayAutoIndexOnWifiFlow: StateFlow<Boolean>
        get() = MutableStateFlow(false)
    val feedDestinationFlow: StateFlow<FeedDestination>
        get() = MutableStateFlow(FeedDestination.Directory)
    val feedShowReadFlow: StateFlow<Boolean>
        get() = MutableStateFlow(false)
    val feedSortOrderFlow: StateFlow<FeedSortOrder>
        get() = MutableStateFlow(FeedSortOrder.OLDEST_FIRST)
    val feedAutoMarkReadFlow: StateFlow<Boolean>
        get() = MutableStateFlow(true)
    val feedHideReadFeedsFlow: StateFlow<Boolean>
        get() = MutableStateFlow(false)
    val feedExpandedFolderIdsFlow: StateFlow<Set<String>>
        get() = MutableStateFlow(emptySet())

    var persistedBookSessionJson: String?

    fun setPostSessionsToFeed(postToFeed: Boolean)
    fun setSelectedHomeTab(tab: HomeTabKey)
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
    fun setLastSyncEpochMs(epochMs: Long?)
    fun readingCharsPerMinute(itemType: HomeTabKey): Float =
        readingCharsPerMinuteByTabFlow.value[itemType.readingPaceBucket()]
            ?: ReadingPaceTracker.DEFAULT_CHARS_PER_MINUTE
    fun setReadingCharsPerMinute(itemType: HomeTabKey, charsPerMinute: Float)
    fun setBookShelfFilter(filter: BookShelfFilter)
    fun setBookSortOption(option: BookSortOption)
    fun setBookViewMode(mode: BookViewMode)
    fun setBookPinReadingFirst(enabled: Boolean)
    fun setBookStackSeries(enabled: Boolean)
    fun setLastReadBookId(docId: String?)
    fun setLastReadLaterArticleId(docId: String?)
    fun getGoogleDefaultFaviconSha256(): String? = null
    fun getGoogleDefaultFaviconCheckedAtMs(): Long = 0L
    fun setGoogleDefaultFaviconCache(sha256: String?, checkedAtMs: Long) {}
    fun setXRayModelId(modelId: String) {}
    fun setXRayThinkingLevel(level: XRayThinkingLevel) {}
    fun setXRayAutoIndexOnWifi(enabled: Boolean) {}
    fun setFeedDestination(destination: FeedDestination) {}
    fun setFeedShowRead(showRead: Boolean) {}
    fun setFeedSortOrder(sortOrder: FeedSortOrder) {}
    fun setFeedAutoMarkRead(enabled: Boolean) {}
    fun setFeedHideReadFeeds(hideRead: Boolean) {}
    fun setFeedExpandedFolderIds(folderIds: Set<String>) {}
    fun clearFeedNavigationState() {}
    fun resetSyncState()
    fun warmForStartup() {}

    companion object {
        const val MIN_FONT_SIZE_SP = ReaderFormatting.MIN_FONT_SIZE_SP
        const val MAX_FONT_SIZE_SP = ReaderFormatting.MAX_FONT_SIZE_SP
        const val DEFAULT_FONT_SIZE_SP = ReaderFormatting.DEFAULT_FONT_SIZE_SP

        const val MIN_LINE_HEIGHT = ReaderFormatting.MIN_LINE_HEIGHT
        const val MAX_LINE_HEIGHT = ReaderFormatting.MAX_LINE_HEIGHT
        const val LINE_HEIGHT_STEP = ReaderFormatting.LINE_HEIGHT_STEP
        const val DEFAULT_LINE_HEIGHT = ReaderFormatting.DEFAULT_LINE_HEIGHT
        const val MAX_BOOK_PUBLISHER_STYLE_OVERRIDES = 500
    }
}

class SharedPrefsAppPreferences private constructor(
    private val prefs: SharedPreferences,
    private val tabSyncStateDir: File?,
    private val appearancePrefs: EInkAppearancePreferences,
) : AppPreferences, EInkAppearancePreferences by appearancePrefs {
    internal constructor(
        prefs: SharedPreferences,
        tabSyncStateDir: File? = null,
        onApplyLauncherIconStyle: (LauncherIconStyle) -> Unit = {},
    ) : this(
        prefs = prefs,
        tabSyncStateDir = tabSyncStateDir,
        appearancePrefs = SharedPrefsEInkAppearancePreferences(
            prefs = prefs,
            onApplyLauncherIconStyle = onApplyLauncherIconStyle,
        ),
    )

    constructor(context: Context) : this(
        prefs = createSharedPrefs(context.applicationContext),
        onApplyLauncherIconStyle = { style ->
            LauncherIconManager.scheduleApply(context.applicationContext, style)
        },
        tabSyncStateDir = File(context.applicationContext.filesDir, TAB_SYNC_STATE_DIR_NAME),
    )

    private val tabSyncStateLock = Any()

    private val _postSessionsToFeedFlow = MutableStateFlow(prefs.getBoolean(KEY_POST_SESSIONS_TO_FEED, false))
    private val _selectedHomeTabFlow = MutableStateFlow(
        HomeTabKey.fromStorageKey(prefs.getString(KEY_SELECTED_HOME_TAB, null)),
    )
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
    private val _lastSyncEpochMsFlow = MutableStateFlow(
        prefs.getLong(KEY_LAST_SYNC_MS, -1L).takeIf { it > 0L },
    )
    private val _readingCharsPerMinuteByTabFlow by lazy {
        MutableStateFlow(loadReadingCharsPerMinuteByTab())
    }
    private val paginationFlowLock = Any()
    @Volatile
    private var archiveCanLoadMoreInitialized = false
    @Volatile
    private var feedCanLoadMoreInitialized = false
    private val _canLoadMoreArchiveFlow = MutableStateFlow(false)
    private val _canLoadMoreFeedFlow = MutableStateFlow(true)
    private val _canLoadMoreArchiveReadOnly by lazy { _canLoadMoreArchiveFlow.asStateFlow() }
    private val _canLoadMoreFeedReadOnly by lazy { _canLoadMoreFeedFlow.asStateFlow() }
    private val _bookShelfFilterFlow = MutableStateFlow(
        BookShelfFilter.fromStorageKey(prefs.getString(KEY_BOOK_SHELF_FILTER, null)),
    )
    private val _bookSortOptionFlow = MutableStateFlow(
        BookSortOption.fromStorageKey(prefs.getString(KEY_BOOK_SORT_OPTION, null)),
    )
    private val _bookViewModeFlow = MutableStateFlow(
        BookViewMode.fromStorageKey(prefs.getString(KEY_BOOK_VIEW_MODE, null)),
    )
    private val _bookPinReadingFirstFlow = MutableStateFlow(
        prefs.getBoolean(KEY_BOOK_PIN_READING_FIRST, true),
    )
    private val _bookStackSeriesFlow = MutableStateFlow(
        prefs.getBoolean(KEY_BOOK_STACK_SERIES, true),
    )
    private val _lastReadBookIdFlow = MutableStateFlow(
        prefs.getString(KEY_LAST_READ_BOOK_ID, null)?.trim()?.takeIf { it.isNotEmpty() },
    )
    private val _lastReadLaterArticleIdFlow = MutableStateFlow(
        prefs.getString(KEY_LAST_READ_LATER_ARTICLE_ID, null)?.trim()?.takeIf { it.isNotEmpty() },
    )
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
    private val _xrayModelIdFlow by lazy {
        MutableStateFlow(loadXRayModelId())
    }
    private val _xrayThinkingLevelFlow by lazy {
        MutableStateFlow(XRayThinkingLevel.fromStorage(prefs.getString(KEY_XRAY_THINKING_LEVEL, null)))
    }
    private val _xrayAutoIndexOnWifiFlow by lazy {
        MutableStateFlow(prefs.getBoolean(KEY_XRAY_AUTO_INDEX_ON_WIFI, false))
    }
    private val _feedDestinationFlow = MutableStateFlow(
        FeedDestination.fromStorageKey(prefs.getString(KEY_FEED_DESTINATION, null)),
    )
    private val _feedShowReadFlow = MutableStateFlow(
        prefs.getBoolean(KEY_FEED_SHOW_READ, false),
    )
    private val _feedSortOrderFlow = MutableStateFlow(
        FeedSortOrder.fromStorageKey(prefs.getString(KEY_FEED_SORT_ORDER, null)),
    )
    private val _feedAutoMarkReadFlow = MutableStateFlow(
        prefs.getBoolean(KEY_FEED_AUTO_MARK_READ, true),
    )
    private val _feedHideReadFeedsFlow = MutableStateFlow(
        prefs.getBoolean(KEY_FEED_HIDE_READ_FEEDS, false),
    )
    private val _feedExpandedFolderIdsFlow = MutableStateFlow(loadFeedExpandedFolderIds())

    override val postSessionsToFeedFlow: StateFlow<Boolean> = _postSessionsToFeedFlow.asStateFlow()
    override val selectedHomeTabFlow: StateFlow<HomeTabKey> = _selectedHomeTabFlow.asStateFlow()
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
    override val lastSyncEpochMsFlow: StateFlow<Long?> = _lastSyncEpochMsFlow.asStateFlow()
    override val readingCharsPerMinuteByTabFlow: StateFlow<Map<HomeTabKey, Float>> by lazy {
        _readingCharsPerMinuteByTabFlow.asStateFlow()
    }
    override val canLoadMoreArchiveFlow: StateFlow<Boolean>
        get() {
            ensureArchivePaginationFlowInitialized()
            return _canLoadMoreArchiveReadOnly
        }
    override val canLoadMoreFeedFlow: StateFlow<Boolean>
        get() {
            ensureFeedPaginationFlowInitialized()
            return _canLoadMoreFeedReadOnly
        }
    override val bookShelfFilterFlow: StateFlow<BookShelfFilter> = _bookShelfFilterFlow.asStateFlow()
    override val bookSortOptionFlow: StateFlow<BookSortOption> = _bookSortOptionFlow.asStateFlow()
    override val bookViewModeFlow: StateFlow<BookViewMode> = _bookViewModeFlow.asStateFlow()
    override val bookPinReadingFirstFlow: StateFlow<Boolean> = _bookPinReadingFirstFlow.asStateFlow()
    override val bookStackSeriesFlow: StateFlow<Boolean> = _bookStackSeriesFlow.asStateFlow()
    override val lastReadBookIdFlow: StateFlow<String?> = _lastReadBookIdFlow.asStateFlow()
    override val lastReadLaterArticleIdFlow: StateFlow<String?> = _lastReadLaterArticleIdFlow.asStateFlow()
    override val defaultBookPublisherStylesFlow: StateFlow<PublisherStyleOptions> by lazy {
        _defaultBookPublisherStylesFlow.asStateFlow()
    }
    override val bookPublisherStyleOverridesFlow: StateFlow<Map<String, PublisherStyleOptions>> by lazy {
        _bookPublisherStyleOverridesFlow.asStateFlow()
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
    override val feedDestinationFlow: StateFlow<FeedDestination> = _feedDestinationFlow.asStateFlow()
    override val feedShowReadFlow: StateFlow<Boolean> = _feedShowReadFlow.asStateFlow()
    override val feedSortOrderFlow: StateFlow<FeedSortOrder> = _feedSortOrderFlow.asStateFlow()
    override val feedAutoMarkReadFlow: StateFlow<Boolean> = _feedAutoMarkReadFlow.asStateFlow()
    override val feedHideReadFeedsFlow: StateFlow<Boolean> = _feedHideReadFeedsFlow.asStateFlow()
    override val feedExpandedFolderIdsFlow: StateFlow<Set<String>> = _feedExpandedFolderIdsFlow.asStateFlow()

    override var persistedBookSessionJson: String?
        get() = prefs.getString(KEY_PERSISTED_BOOK_SESSION_JSON, null)?.takeIf { it.isNotBlank() }
        set(value) {
            if (value.isNullOrBlank()) {
                prefs.edit().remove(KEY_PERSISTED_BOOK_SESSION_JSON).apply()
            } else {
                prefs.edit().putString(KEY_PERSISTED_BOOK_SESSION_JSON, value).apply()
            }
        }

    override fun get(tab: TabSlot): TabSyncState? = synchronized(tabSyncStateLock) {
        val stateFile = tabSyncStateFile(tab)
        if (stateFile != null) {
            if (stateFile.exists() && stateFile.isFile) {
                val rawFile = runCatching { stateFile.readText(StandardCharsets.UTF_8).trim() }.getOrNull()
                    ?.takeIf { it.isNotEmpty() }
                if (rawFile != null) {
                    val decoded = runCatching {
                        SharedJson.json.decodeFromString(TabSyncState.serializer(), rawFile)
                    }.getOrNull()
                    if (prefs.contains(tabSyncStateKey(tab))) {
                        prefs.edit().remove(tabSyncStateKey(tab)).apply()
                    }
                    return decoded
                }
            }
            val legacyRaw = prefs.getString(tabSyncStateKey(tab), null)?.trim()?.takeIf { it.isNotEmpty() }
                ?: return null
            val decoded = runCatching {
                SharedJson.json.decodeFromString(TabSyncState.serializer(), legacyRaw)
            }.getOrNull()
            if (decoded != null) {
                val encoded = SharedJson.json.encodeToString(TabSyncState.serializer(), decoded)
                runCatching {
                    SafeKey.writeTextAtomically(stateFile, encoded, syncFd = false)
                }.onSuccess {
                    val editor = prefs.edit().remove(tabSyncStateKey(tab))
                    persistCanLoadMoreFlag(editor, tab, decoded)
                    editor.apply()
                }
            } else {
                prefs.edit().remove(tabSyncStateKey(tab)).apply()
            }
            return decoded
        }
        val raw = prefs.getString(tabSyncStateKey(tab), null)?.trim()?.takeIf { it.isNotEmpty() }
            ?: return null
        return runCatching {
            SharedJson.json.decodeFromString(TabSyncState.serializer(), raw)
        }.getOrNull()
    }

    override fun save(tab: TabSlot, state: TabSyncState) = synchronized(tabSyncStateLock) {
        val encoded = SharedJson.json.encodeToString(TabSyncState.serializer(), state)
        val stateFile = tabSyncStateFile(tab)
        val editor = prefs.edit()
        if (stateFile != null) {
            SafeKey.writeTextAtomically(stateFile, encoded, syncFd = false)
            editor.remove(tabSyncStateKey(tab))
        } else {
            editor.putString(tabSyncStateKey(tab), encoded)
        }
        persistCanLoadMoreFlag(editor, tab, state)
        editor.apply()
        updatePaginationFlow(tab, state)
    }

    override fun clear(tab: TabSlot) = synchronized(tabSyncStateLock) {
        tabSyncStateFile(tab)?.let { file ->
            runCatching { file.delete() }
            runCatching { File(file.parentFile, "${file.name}.tmp").delete() }
        }
        prefs.edit()
            .remove(tabSyncStateKey(tab))
            .remove(canLoadMoreKey(tab))
            .apply()
        updatePaginationFlow(tab, null)
    }

    override fun clearAll() = synchronized(tabSyncStateLock) {
        val editor = prefs.edit()
        for (tab in TabSlot.entries) {
            tabSyncStateFile(tab)?.let { file ->
                runCatching { file.delete() }
                runCatching { File(file.parentFile, "${file.name}.tmp").delete() }
            }
            editor.remove(tabSyncStateKey(tab))
            editor.remove(canLoadMoreKey(tab))
        }
        editor.apply()
        synchronized(paginationFlowLock) {
            _canLoadMoreArchiveFlow.value = computeCanLoadMoreArchive(null)
            _canLoadMoreFeedFlow.value = computeCanLoadMoreFeed(null)
            archiveCanLoadMoreInitialized = true
            feedCanLoadMoreInitialized = true
        }
    }

    override fun setPostSessionsToFeed(postToFeed: Boolean) {
        prefs.edit().putBoolean(KEY_POST_SESSIONS_TO_FEED, postToFeed).apply()
        _postSessionsToFeedFlow.value = postToFeed
    }

    override fun setSelectedHomeTab(tab: HomeTabKey) {
        prefs.edit().putString(KEY_SELECTED_HOME_TAB, tab.name).apply()
        _selectedHomeTabFlow.value = tab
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

    override fun setLastSyncEpochMs(epochMs: Long?) {
        prefs.edit().putLong(KEY_LAST_SYNC_MS, epochMs ?: -1L).apply()
        _lastSyncEpochMsFlow.value = epochMs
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

    override fun setBookShelfFilter(filter: BookShelfFilter) {
        prefs.edit().putString(KEY_BOOK_SHELF_FILTER, filter.name).apply()
        _bookShelfFilterFlow.value = filter
    }

    override fun setBookSortOption(option: BookSortOption) {
        prefs.edit().putString(KEY_BOOK_SORT_OPTION, option.name).apply()
        _bookSortOptionFlow.value = option
    }

    override fun setBookViewMode(mode: BookViewMode) {
        prefs.edit().putString(KEY_BOOK_VIEW_MODE, mode.name).apply()
        _bookViewModeFlow.value = mode
    }

    override fun setBookPinReadingFirst(enabled: Boolean) {
        prefs.edit().putBoolean(KEY_BOOK_PIN_READING_FIRST, enabled).apply()
        _bookPinReadingFirstFlow.value = enabled
    }

    override fun setBookStackSeries(enabled: Boolean) {
        prefs.edit().putBoolean(KEY_BOOK_STACK_SERIES, enabled).apply()
        _bookStackSeriesFlow.value = enabled
    }

    override fun setLastReadBookId(docId: String?) {
        val cleaned = docId?.trim()?.takeIf { it.isNotEmpty() }
        if (cleaned == null) {
            prefs.edit().remove(KEY_LAST_READ_BOOK_ID).apply()
        } else {
            prefs.edit().putString(KEY_LAST_READ_BOOK_ID, cleaned).apply()
        }
        _lastReadBookIdFlow.value = cleaned
    }

    override fun setLastReadLaterArticleId(docId: String?) {
        val cleaned = docId?.trim()?.takeIf { it.isNotEmpty() }
        if (cleaned == null) {
            prefs.edit().remove(KEY_LAST_READ_LATER_ARTICLE_ID).apply()
        } else {
            prefs.edit().putString(KEY_LAST_READ_LATER_ARTICLE_ID, cleaned).apply()
        }
        _lastReadLaterArticleIdFlow.value = cleaned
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
                while (_bookPublisherStyleOverridesMap.size > MAX_BOOK_PUBLISHER_STYLE_OVERRIDES) {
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

    override fun getGoogleDefaultFaviconSha256(): String? =
        prefs.getString(KEY_GOOGLE_DEFAULT_FAVICON_SHA256, null)?.trim()?.takeIf { it.isNotEmpty() }

    override fun getGoogleDefaultFaviconCheckedAtMs(): Long =
        prefs.getLong(KEY_GOOGLE_DEFAULT_FAVICON_CHECKED_AT_MS, 0L)

    override fun setGoogleDefaultFaviconCache(sha256: String?, checkedAtMs: Long) {
        val cleaned = sha256?.trim()?.takeIf { it.isNotEmpty() }
        val editor = prefs.edit()
        if (cleaned == null) {
            editor.remove(KEY_GOOGLE_DEFAULT_FAVICON_SHA256)
        } else {
            editor.putString(KEY_GOOGLE_DEFAULT_FAVICON_SHA256, cleaned)
        }
        if (checkedAtMs > 0L) {
            editor.putLong(KEY_GOOGLE_DEFAULT_FAVICON_CHECKED_AT_MS, checkedAtMs)
        } else {
            editor.remove(KEY_GOOGLE_DEFAULT_FAVICON_CHECKED_AT_MS)
        }
        editor.apply()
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

    override fun setXRayAutoIndexOnWifi(enabled: Boolean) {
        prefs.edit().putBoolean(KEY_XRAY_AUTO_INDEX_ON_WIFI, enabled).apply()
        _xrayAutoIndexOnWifiFlow.value = enabled
    }

    override fun setFeedDestination(destination: FeedDestination) {
        prefs.edit().putString(KEY_FEED_DESTINATION, destination.toStorageKey()).apply()
        _feedDestinationFlow.value = destination
    }

    override fun setFeedShowRead(showRead: Boolean) {
        prefs.edit().putBoolean(KEY_FEED_SHOW_READ, showRead).apply()
        _feedShowReadFlow.value = showRead
    }

    override fun setFeedSortOrder(sortOrder: FeedSortOrder) {
        prefs.edit().putString(KEY_FEED_SORT_ORDER, sortOrder.name).apply()
        _feedSortOrderFlow.value = sortOrder
    }

    override fun setFeedAutoMarkRead(enabled: Boolean) {
        prefs.edit().putBoolean(KEY_FEED_AUTO_MARK_READ, enabled).apply()
        _feedAutoMarkReadFlow.value = enabled
    }

    override fun setFeedHideReadFeeds(hideRead: Boolean) {
        prefs.edit().putBoolean(KEY_FEED_HIDE_READ_FEEDS, hideRead).apply()
        _feedHideReadFeedsFlow.value = hideRead
    }

    override fun setFeedExpandedFolderIds(folderIds: Set<String>) {
        val cleaned = folderIds.asSequence()
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .sorted()
            .toList()
        if (cleaned.isEmpty()) {
            prefs.edit().remove(KEY_FEED_EXPANDED_FOLDER_IDS).apply()
            _feedExpandedFolderIdsFlow.value = emptySet()
        } else {
            val encoded = SharedJson.json.encodeToString(cleaned)
            prefs.edit().putString(KEY_FEED_EXPANDED_FOLDER_IDS, encoded).apply()
            _feedExpandedFolderIdsFlow.value = cleaned.toSet()
        }
    }

    override fun clearFeedNavigationState() {
        prefs.edit()
            .remove(KEY_FEED_DESTINATION)
            .remove(KEY_FEED_SHOW_READ)
            .remove(KEY_FEED_EXPANDED_FOLDER_IDS)
            .apply()
        _feedDestinationFlow.value = FeedDestination.Directory
        _feedShowReadFlow.value = false
        _feedExpandedFolderIdsFlow.value = emptySet()
    }

    private fun loadFeedExpandedFolderIds(): Set<String> {
        val raw = prefs.getString(KEY_FEED_EXPANDED_FOLDER_IDS, null)?.trim()
        if (raw.isNullOrEmpty()) return emptySet()
        return runCatching {
            SharedJson.json.decodeFromString<List<String>>(raw)
                .asSequence()
                .map { it.trim() }
                .filter { it.isNotEmpty() }
                .toSet()
        }.getOrDefault(emptySet())
    }

    override fun resetSyncState() {
        synchronized(tabSyncStateLock) {
            val editor = prefs.edit()
                .remove(KEY_POST_SESSIONS_TO_FEED)
                .remove(KEY_LAST_SYNC_MS)
                .remove(KEY_PERSISTED_BOOK_SESSION_JSON)
                .remove(KEY_LAST_READ_BOOK_ID)
                .remove(KEY_LAST_READ_LATER_ARTICLE_ID)
                .remove(KEY_FEED_DESTINATION)
                .remove(KEY_FEED_SHOW_READ)
                .remove(KEY_FEED_EXPANDED_FOLDER_IDS)
            for (tab in TabSlot.entries) {
                tabSyncStateFile(tab)?.let { file ->
                    runCatching { file.delete() }
                    runCatching { File(file.parentFile, "${file.name}.tmp").delete() }
                }
                editor.remove(tabSyncStateKey(tab))
                editor.remove(canLoadMoreKey(tab))
            }
            for (legacyKey in ALL_LEGACY_READWISE_PREF_KEYS) {
                editor.remove(legacyKey)
            }
            editor.apply()
            _postSessionsToFeedFlow.value = false
            _lastSyncEpochMsFlow.value = null
            _lastReadBookIdFlow.value = null
            _lastReadLaterArticleIdFlow.value = null
            _feedDestinationFlow.value = FeedDestination.Directory
            _feedShowReadFlow.value = false
            _feedExpandedFolderIdsFlow.value = emptySet()
            synchronized(paginationFlowLock) {
                _canLoadMoreArchiveFlow.value = computeCanLoadMoreArchive(null)
                _canLoadMoreFeedFlow.value = computeCanLoadMoreFeed(null)
                archiveCanLoadMoreInitialized = true
                feedCanLoadMoreInitialized = true
            }
        }
    }

    override fun warmForStartup() {
        _readingFontSelectionsFlow.value
        _formattingByBucketFlow.value
        _footerMetricModesFlow.value
        _readerPaginationEnabledFlow.value
        _readerMuditaDisplayModesFlow.value
        _readingCharsPerMinuteByTabFlow.value
        _defaultBookPublisherStylesFlow.value
        _bookPublisherStyleOverridesFlow.value
        ensureArchivePaginationFlowInitialized()
        ensureFeedPaginationFlowInitialized()
    }

    private fun ensureArchivePaginationFlowInitialized() {
        if (archiveCanLoadMoreInitialized) return
        synchronized(tabSyncStateLock) {
            synchronized(paginationFlowLock) {
                if (!archiveCanLoadMoreInitialized) {
                    val key = canLoadMoreKey(TabSlot.LATER)
                    val resolved = if (prefs.contains(key)) {
                        prefs.getBoolean(key, false)
                    } else {
                        val stateFile = tabSyncStateFile(TabSlot.LATER)
                        val hasStoredState = (stateFile != null && stateFile.exists()) ||
                            prefs.contains(tabSyncStateKey(TabSlot.LATER))
                        if (hasStoredState) {
                            val computed = computeCanLoadMoreArchive(get(TabSlot.LATER))
                            prefs.edit().putBoolean(key, computed).apply()
                            computed
                        } else {
                            computeCanLoadMoreArchive(null)
                        }
                    }
                    _canLoadMoreArchiveFlow.value = resolved
                    archiveCanLoadMoreInitialized = true
                }
            }
        }
    }

    private fun ensureFeedPaginationFlowInitialized() {
        if (feedCanLoadMoreInitialized) return
        synchronized(tabSyncStateLock) {
            synchronized(paginationFlowLock) {
                if (!feedCanLoadMoreInitialized) {
                    val key = canLoadMoreKey(TabSlot.FEED)
                    val resolved = if (prefs.contains(key)) {
                        prefs.getBoolean(key, true)
                    } else {
                        val stateFile = tabSyncStateFile(TabSlot.FEED)
                        val hasStoredState = (stateFile != null && stateFile.exists()) ||
                            prefs.contains(tabSyncStateKey(TabSlot.FEED))
                        if (hasStoredState) {
                            val computed = computeCanLoadMoreFeed(get(TabSlot.FEED))
                            prefs.edit().putBoolean(key, computed).apply()
                            computed
                        } else {
                            computeCanLoadMoreFeed(null)
                        }
                    }
                    _canLoadMoreFeedFlow.value = resolved
                    feedCanLoadMoreInitialized = true
                }
            }
        }
    }

    private fun computeCanLoadMoreArchive(laterState: TabSyncState?): Boolean =
        laterState != null &&
            (
                laterState.historyPaginationInitialized ||
                    !laterState.lastSyncWatermark.isNullOrBlank() ||
                    laterState.lastFullSyncEpochMs > 0L
                ) &&
            !laterState.historyExhausted

    private fun computeCanLoadMoreFeed(feedState: TabSyncState?): Boolean =
        !(feedState?.historyExhausted ?: false)

    private fun updatePaginationFlow(tab: TabSlot, state: TabSyncState?) {
        synchronized(paginationFlowLock) {
            when (tab) {
                TabSlot.LATER -> {
                    _canLoadMoreArchiveFlow.value = computeCanLoadMoreArchive(state)
                    archiveCanLoadMoreInitialized = true
                }
                TabSlot.FEED -> {
                    _canLoadMoreFeedFlow.value = computeCanLoadMoreFeed(state)
                    feedCanLoadMoreInitialized = true
                }
                TabSlot.BOOKS -> Unit
            }
        }
    }

    private fun tabSyncStateKey(tab: TabSlot): String = "tab_sync_state_${tab.name}"

    private fun canLoadMoreKey(tab: TabSlot): String = "can_load_more_${tab.name}"

    private fun tabSyncStateFile(tab: TabSlot): File? =
        tabSyncStateDir?.let { dir -> File(dir, "${tab.name}.json") }

    private fun persistCanLoadMoreFlag(
        editor: SharedPreferences.Editor,
        tab: TabSlot,
        state: TabSyncState?,
    ) {
        when (tab) {
            TabSlot.LATER -> editor.putBoolean(canLoadMoreKey(tab), computeCanLoadMoreArchive(state))
            TabSlot.FEED -> editor.putBoolean(canLoadMoreKey(tab), computeCanLoadMoreFeed(state))
            TabSlot.BOOKS -> Unit
        }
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
                while (out.size > MAX_BOOK_PUBLISHER_STYLE_OVERRIDES) {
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

    private fun dualPanePrefKey(bucket: DisplayConfigBucket): String =
        "fmt_${bucket.storageKey}_dual_pane"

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
        const val PREFS_NAME = "epod_reader_preferences"
        const val TAB_SYNC_STATE_DIR_NAME = "tab_sync_state"
        const val MAX_BOOK_PUBLISHER_STYLE_OVERRIDES = AppPreferences.MAX_BOOK_PUBLISHER_STYLE_OVERRIDES
        private const val KEY_DEFAULT_BOOK_PUBLISHER_STYLES = "default_book_publisher_styles"
        private const val KEY_BOOK_PUBLISHER_STYLE_OVERRIDES = "book_publisher_style_overrides"
        private const val KEY_POST_SESSIONS_TO_FEED = "post_sessions_to_feed"
        private const val KEY_SELECTED_HOME_TAB = "selected_home_tab"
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
        private const val KEY_LAST_SYNC_MS = "last_sync_epoch_ms"
        const val KEY_LAST_READER_SYNC_ISO = "last_reader_sync_iso"
        const val KEY_LAST_FULL_SYNC_MS = "last_full_sync_epoch_ms"
        const val KEY_FEED_BACKFILL_V3 = "feed_backfill_v3_done"
        const val KEY_TAGS_BACKFILL_V6 = "tags_backfill_v6_done"
        private const val KEY_READING_CHARS_PER_MINUTE = "reading_chars_per_minute"
        private const val KEY_READING_CHARS_PER_MINUTE_LATER = "reading_chars_per_minute_later"
        private const val KEY_READING_CHARS_PER_MINUTE_BOOKS = "reading_chars_per_minute_books"
        private const val KEY_PERSISTED_BOOK_SESSION_JSON = "persisted_active_book_session_json"
        const val KEY_ARCHIVE_NEXT_PAGE_CURSOR = "archive_next_page_cursor"
        const val KEY_ARCHIVE_PAGINATION_INITIALIZED = "archive_pagination_initialized"
        const val KEY_ARCHIVE_HISTORY_EXHAUSTED = "archive_history_exhausted"
        const val KEY_FEED_NEXT_PAGE_CURSOR = "feed_next_page_cursor"
        const val KEY_FEED_PAGINATION_INITIALIZED = "feed_pagination_initialized"
        const val KEY_FEED_HISTORY_EXHAUSTED = "feed_history_exhausted"
        const val KEY_OLDEST_LOADED_FEED_CUTOFF_MS = "oldest_loaded_feed_cutoff_ms"
        const val KEY_SESSION_OWNER_TOKEN_HASH = "session_owner_token_hash"
        private const val KEY_BOOK_SHELF_FILTER = "book_shelf_filter"
        private const val KEY_BOOK_SORT_OPTION = "book_sort_option"
        private const val KEY_BOOK_VIEW_MODE = "book_view_mode"
        private const val KEY_BOOK_PIN_READING_FIRST = "book_pin_reading_first"
        private const val KEY_BOOK_STACK_SERIES = "book_stack_series"
        private const val KEY_LAST_READ_BOOK_ID = "last_read_book_id"
        private const val KEY_LAST_READ_LATER_ARTICLE_ID = "last_read_later_article_id"
        private const val KEY_GOOGLE_DEFAULT_FAVICON_SHA256 = "google_default_favicon_sha256"
        private const val KEY_GOOGLE_DEFAULT_FAVICON_CHECKED_AT_MS = "google_default_favicon_checked_at_ms"
        private const val KEY_XRAY_MODEL_ID = "xray_model_id"
        private const val KEY_XRAY_MODEL_MIGRATED_LATEST_V1 = "xray_model_migrated_latest_v1"
        private const val KEY_XRAY_MODEL_MIGRATED_G4_V2 = "xray_model_migrated_g4_v2"
        private const val KEY_XRAY_THINKING_LEVEL = "xray_thinking_level"
        private const val KEY_XRAY_AUTO_INDEX_ON_WIFI = "xray_auto_index_on_wifi"
        private const val KEY_FEED_DESTINATION = "feed_destination"
        private const val KEY_FEED_SHOW_READ = "feed_show_read"
        private const val KEY_FEED_SORT_ORDER = "feed_sort_order"
        private const val KEY_FEED_AUTO_MARK_READ = "feed_auto_mark_read"
        private const val KEY_FEED_HIDE_READ_FEEDS = "feed_hide_read_feeds"
        private const val KEY_FEED_EXPANDED_FOLDER_IDS = "feed_expanded_folder_ids"

        val ALL_LEGACY_READWISE_PREF_KEYS: List<String> = listOf(
            KEY_SESSION_OWNER_TOKEN_HASH,
            KEY_LAST_READER_SYNC_ISO,
            KEY_LAST_FULL_SYNC_MS,
            KEY_FEED_BACKFILL_V3,
            KEY_TAGS_BACKFILL_V6,
            KEY_ARCHIVE_NEXT_PAGE_CURSOR,
            KEY_ARCHIVE_PAGINATION_INITIALIZED,
            KEY_ARCHIVE_HISTORY_EXHAUSTED,
            KEY_FEED_NEXT_PAGE_CURSOR,
            KEY_FEED_PAGINATION_INITIALIZED,
            KEY_FEED_HISTORY_EXHAUSTED,
            KEY_OLDEST_LOADED_FEED_CUTOFF_MS,
        )

        private fun createSharedPrefs(appContext: Context): SharedPreferences =
            appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    }
}
