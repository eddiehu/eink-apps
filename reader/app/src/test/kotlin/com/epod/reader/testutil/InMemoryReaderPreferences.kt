package com.epod.reader.testutil

import com.epod.eink.preview.KompaktPreviewMode
import com.epod.eink.storage.EInkAppearancePreferences
import com.epod.eink.system.LauncherIconStyle
import com.epod.eink.system.MuditaDisplayMode
import com.epod.eink.test.InMemoryAppearancePrefs
import com.epod.eink.ui.font.EInkFontCatalog
import com.epod.eink.ui.font.EInkFontSelection
import com.epod.eink.ui.font.EInkFontWeight
import com.epod.eink.ui.font.EInkUiFontScale
import com.epod.eink.ui.theme.DarkColorTheme
import com.epod.eink.ui.theme.LightColorTheme
import com.epod.eink.ui.theme.NightModeSetting
import com.epod.reader.backends.model.TabSlot
import com.epod.reader.backends.model.TabSyncState
import com.epod.reader.data.prefs.AppPreferences
import com.epod.reader.data.db.BookShelfFilter
import com.epod.reader.data.db.BookSortOption
import com.epod.reader.data.db.BookViewMode
import com.epod.reader.data.db.FeedDestination
import com.epod.reader.data.db.FeedSortOrder
import com.epod.reader.data.prefs.HomeTabKey
import com.epod.reader.data.prefs.ReadingPaceTracker
import com.epod.reader.data.xray.XRayModelCatalog
import com.epod.reader.data.xray.XRayThinkingLevel
import com.epod.reader.data.xray.validateGeminiModelId
import com.epod.reader.engine.model.DisplayConfigBucket
import com.epod.reader.engine.model.MarginPreset
import com.epod.reader.engine.model.PublisherStyleOptions
import com.epod.reader.engine.model.ReaderFontFamily
import com.epod.reader.engine.model.ReaderFooterMetricMode
import com.epod.reader.engine.model.ReaderFormatting
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.map

class InMemoryAppPreferences private constructor(
    private val appearance: InMemoryAppearancePrefs,
    wifiOnlyDownloads: Boolean = true,
    postSessionsToFeed: Boolean = false,
    selectedHomeTab: HomeTabKey = HomeTabKey.FEED,
    readingFontSelections: Map<HomeTabKey, EInkFontSelection> = emptyMap(),
    fontFamily: ReaderFontFamily = ReaderFontFamily.SERIF,
    fontSizeSp: Int = AppPreferences.DEFAULT_FONT_SIZE_SP,
    lineHeightMultiplier: Float = AppPreferences.DEFAULT_LINE_HEIGHT,
    marginPreset: MarginPreset = MarginPreset.SMALL,
    justified: Boolean = ReaderFormatting.DEFAULT_JUSTIFIED,
    formattingByBucket: Map<DisplayConfigBucket, ReaderFormatting> = emptyMap(),
    footerMetricModes: Map<HomeTabKey, ReaderFooterMetricMode> = emptyMap(),
    footerMetricMode: ReaderFooterMetricMode = ReaderFooterMetricMode.PAGES_LEFT_IN_BOOK,
    compactBookFooterShowClock: Boolean = false,
    readerPaginationEnabled: Map<HomeTabKey, Boolean> = emptyMap(),
    readerMuditaDisplayModes: Map<HomeTabKey, MuditaDisplayMode> = emptyMap(),
    lastSyncEpochMs: Long? = null,
    readingCharsPerMinuteByTab: Map<HomeTabKey, Float> = emptyMap(),
    readingCharsPerMinute: Float = ReadingPaceTracker.DEFAULT_CHARS_PER_MINUTE,
    override var persistedBookSessionJson: String? = null,
    tabSyncStates: Map<TabSlot, TabSyncState> = emptyMap(),
    bookShelfFilter: BookShelfFilter = BookShelfFilter.ACTIVE,
    bookSortOption: BookSortOption = BookSortOption.RECENT_ACTIVITY,
    bookViewMode: BookViewMode = BookViewMode.GRID,
    bookPinReadingFirst: Boolean = true,
    bookStackSeries: Boolean = true,
    lastReadBookId: String? = null,
    lastReadLaterArticleId: String? = null,
    defaultBookPublisherStyles: PublisherStyleOptions = PublisherStyleOptions.DEFAULT,
    bookPublisherStyleOverrides: Map<String, PublisherStyleOptions> = emptyMap(),
    xrayModelId: String = XRayModelCatalog.DEFAULT_MODEL_ID,
    xrayThinkingLevel: XRayThinkingLevel = XRayThinkingLevel.AUTO,
    xrayAutoIndexOnWifi: Boolean = false,
) : AppPreferences, EInkAppearancePreferences by appearance {

    constructor(
        nightModeSetting: NightModeSetting = NightModeSetting.AUTO,
        darkAppIcon: Boolean = false,
        launcherIconStyle: LauncherIconStyle = if (darkAppIcon) LauncherIconStyle.BLACK else LauncherIconStyle.WHITE,
        wifiOnlyDownloads: Boolean = true,
        postSessionsToFeed: Boolean = false,
        selectedHomeTab: HomeTabKey = HomeTabKey.FEED,
        nonEInkMode: Boolean = false,
        lightColorTheme: LightColorTheme = LightColorTheme.WHITE,
        darkColorTheme: DarkColorTheme = DarkColorTheme.BLACK,
        uiFontSelection: EInkFontSelection = EInkFontSelection(),
        uiFontScalePercent: Int = EInkUiFontScale.DEFAULT_PERCENT,
        readingFontSelections: Map<HomeTabKey, EInkFontSelection> = emptyMap(),
        fontFamily: ReaderFontFamily = ReaderFontFamily.SERIF,
        fontSizeSp: Int = AppPreferences.DEFAULT_FONT_SIZE_SP,
        lineHeightMultiplier: Float = AppPreferences.DEFAULT_LINE_HEIGHT,
        marginPreset: MarginPreset = MarginPreset.SMALL,
        justified: Boolean = ReaderFormatting.DEFAULT_JUSTIFIED,
        formattingByBucket: Map<DisplayConfigBucket, ReaderFormatting> = emptyMap(),
        footerMetricModes: Map<HomeTabKey, ReaderFooterMetricMode> = emptyMap(),
        footerMetricMode: ReaderFooterMetricMode = ReaderFooterMetricMode.PAGES_LEFT_IN_BOOK,
        compactBookFooterShowClock: Boolean = false,
        readerPaginationEnabled: Map<HomeTabKey, Boolean> = emptyMap(),
        kompaktPreviewMode: KompaktPreviewMode = KompaktPreviewMode.OFF,
        muditaKompaktMode: Boolean = false,
        muditaDisplayMode: MuditaDisplayMode = MuditaDisplayMode.DEFAULT,
        readerMuditaDisplayModes: Map<HomeTabKey, MuditaDisplayMode> = emptyMap(),
        lastSyncEpochMs: Long? = null,
        readingCharsPerMinuteByTab: Map<HomeTabKey, Float> = emptyMap(),
        readingCharsPerMinute: Float = ReadingPaceTracker.DEFAULT_CHARS_PER_MINUTE,
        persistedBookSessionJson: String? = null,
        tabSyncStates: Map<TabSlot, TabSyncState> = emptyMap(),
        bookShelfFilter: BookShelfFilter = BookShelfFilter.ACTIVE,
        bookSortOption: BookSortOption = BookSortOption.RECENT_ACTIVITY,
        bookViewMode: BookViewMode = BookViewMode.GRID,
        bookPinReadingFirst: Boolean = true,
        bookStackSeries: Boolean = true,
        lastReadBookId: String? = null,
        lastReadLaterArticleId: String? = null,
        defaultBookPublisherStyles: PublisherStyleOptions = PublisherStyleOptions.DEFAULT,
        bookPublisherStyleOverrides: Map<String, PublisherStyleOptions> = emptyMap(),
        xrayModelId: String = XRayModelCatalog.DEFAULT_MODEL_ID,
        xrayThinkingLevel: XRayThinkingLevel = XRayThinkingLevel.AUTO,
        xrayAutoIndexOnWifi: Boolean = false,
    ) : this(
        appearance = InMemoryAppearancePrefs(
            nightModeSetting = nightModeSetting,
            darkAppIcon = darkAppIcon,
            launcherIconStyle = launcherIconStyle,
            nonEInkMode = nonEInkMode,
            lightColorTheme = lightColorTheme,
            darkColorTheme = darkColorTheme,
            uiFontSelection = uiFontSelection,
            uiFontScalePercent = uiFontScalePercent,
            wifiOnlyDownloads = wifiOnlyDownloads,
            kompaktPreviewMode = kompaktPreviewMode,
            muditaDisplayMode = muditaDisplayMode,
            muditaKompaktMode = muditaKompaktMode,
        ),
        wifiOnlyDownloads = wifiOnlyDownloads,
        postSessionsToFeed = postSessionsToFeed,
        selectedHomeTab = selectedHomeTab,
        readingFontSelections = readingFontSelections,
        fontFamily = fontFamily,
        fontSizeSp = fontSizeSp,
        lineHeightMultiplier = lineHeightMultiplier,
        marginPreset = marginPreset,
        justified = justified,
        formattingByBucket = formattingByBucket,
        footerMetricModes = footerMetricModes,
        footerMetricMode = footerMetricMode,
        compactBookFooterShowClock = compactBookFooterShowClock,
        readerPaginationEnabled = readerPaginationEnabled,
        readerMuditaDisplayModes = readerMuditaDisplayModes,
        lastSyncEpochMs = lastSyncEpochMs,
        readingCharsPerMinuteByTab = readingCharsPerMinuteByTab,
        readingCharsPerMinute = readingCharsPerMinute,
        persistedBookSessionJson = persistedBookSessionJson,
        tabSyncStates = tabSyncStates,
        bookShelfFilter = bookShelfFilter,
        bookSortOption = bookSortOption,
        bookViewMode = bookViewMode,
        bookPinReadingFirst = bookPinReadingFirst,
        bookStackSeries = bookStackSeries,
        lastReadBookId = lastReadBookId,
        lastReadLaterArticleId = lastReadLaterArticleId,
        defaultBookPublisherStyles = defaultBookPublisherStyles,
        bookPublisherStyleOverrides = bookPublisherStyleOverrides,
        xrayModelId = xrayModelId,
        xrayThinkingLevel = xrayThinkingLevel,
        xrayAutoIndexOnWifi = xrayAutoIndexOnWifi,
    )

    private val _tabSyncStates = LinkedHashMap<TabSlot, TabSyncState>(tabSyncStates)

    private val clampedSize = fontSizeSp.coerceIn(AppPreferences.MIN_FONT_SIZE_SP, AppPreferences.MAX_FONT_SIZE_SP)
    private val clampedLineHeight = ReaderFormatting.normalizeLineHeight(lineHeightMultiplier)

    private val _postSessionsToFeedFlow = MutableStateFlow(postSessionsToFeed)
    private val _selectedHomeTabFlow = MutableStateFlow(selectedHomeTab)
    private val _fontFamilyFlow = MutableStateFlow(fontFamily)
    private val _readingFontSelectionsFlow = MutableStateFlow(
        HomeTabKey.entries.associateWith { tab ->
            readingFontSelections[tab] ?: EInkFontSelection(fontFamily.defaultFontId, EInkFontWeight.REGULAR)
        },
    )
    private val _formattingByBucketFlow = MutableStateFlow(
        DisplayConfigBucket.entries.associateWith { bucket ->
            val explicit = formattingByBucket[bucket]
            when {
                explicit != null -> explicit.copy(fontFamily = fontFamily)
                bucket == DisplayConfigBucket.COMPACT_PORTRAIT -> ReaderFormatting(
                    fontFamily = fontFamily,
                    fontSizeSp = clampedSize,
                    lineHeightMultiplier = clampedLineHeight,
                    horizontalMarginDp = marginPreset.horizontalDp,
                    verticalMarginDp = marginPreset.verticalDp,
                    justified = justified,
                    dualPane = false,
                )
                else -> ReaderFormatting.defaultsFor(bucket, fontFamily)
            }
        },
    )
    private val _footerMetricModesFlow = MutableStateFlow(
        HomeTabKey.entries.associateWith { tab ->
            (footerMetricModes[tab] ?: footerMetricMode)
                .normalized(isBook = tab == HomeTabKey.BOOKS)
        },
    )
    private val _compactBookFooterShowClockFlow = MutableStateFlow(compactBookFooterShowClock)
    private val _readerPaginationEnabledFlow = MutableStateFlow(
        HomeTabKey.entries.associateWith { tab -> readerPaginationEnabled[tab] ?: false },
    )
    private val _readerMuditaDisplayModesFlow = MutableStateFlow(
        HomeTabKey.entries.associateWith { tab ->
            readerMuditaDisplayModes[tab] ?: MuditaDisplayMode.READER_DEFAULT
        },
    )
    private val _lastSyncEpochMsFlow = MutableStateFlow(lastSyncEpochMs)
    private val _readingCharsPerMinuteByTabFlow = MutableStateFlow(
        run {
            val laterRaw = readingCharsPerMinuteByTab[HomeTabKey.LATER] ?: readingCharsPerMinute
            val booksRaw = readingCharsPerMinuteByTab[HomeTabKey.BOOKS] ?: readingCharsPerMinute
            val laterClamped = (laterRaw.takeIf { it.isFinite() } ?: ReadingPaceTracker.DEFAULT_CHARS_PER_MINUTE)
                .coerceIn(ReadingPaceTracker.MIN_CHARS_PER_MINUTE, ReadingPaceTracker.MAX_CHARS_PER_MINUTE)
            val booksClamped = (booksRaw.takeIf { it.isFinite() } ?: ReadingPaceTracker.DEFAULT_CHARS_PER_MINUTE)
                .coerceIn(ReadingPaceTracker.MIN_CHARS_PER_MINUTE, ReadingPaceTracker.MAX_CHARS_PER_MINUTE)
            mapOf(
                HomeTabKey.FEED to laterClamped,
                HomeTabKey.LATER to laterClamped,
                HomeTabKey.BOOKS to booksClamped,
            )
        },
    )
    private val _canLoadMoreArchiveFlow = MutableStateFlow(computeCanLoadMoreArchive())
    private val _canLoadMoreFeedFlow = MutableStateFlow(computeCanLoadMoreFeed())
    private val _bookShelfFilterFlow = MutableStateFlow(bookShelfFilter)
    private val _bookSortOptionFlow = MutableStateFlow(bookSortOption)
    private val _bookViewModeFlow = MutableStateFlow(bookViewMode)
    private val _bookPinReadingFirstFlow = MutableStateFlow(bookPinReadingFirst)
    private val _bookStackSeriesFlow = MutableStateFlow(bookStackSeries)
    private val _lastReadBookIdFlow = MutableStateFlow(lastReadBookId?.trim()?.takeIf { it.isNotEmpty() })
    private val _lastReadLaterArticleIdFlow = MutableStateFlow(
        lastReadLaterArticleId?.trim()?.takeIf { it.isNotEmpty() },
    )
    private val _defaultBookPublisherStylesFlow = MutableStateFlow(defaultBookPublisherStyles)
    private val _bookPublisherStyleOverridesMap = LinkedHashMap<String, PublisherStyleOptions>().apply {
        for ((docId, opts) in bookPublisherStyleOverrides) {
            val cleanId = docId.trim()
            if (cleanId.isNotEmpty()) put(cleanId, opts)
        }
    }
    private val _bookPublisherStyleOverridesFlow = MutableStateFlow(_bookPublisherStyleOverridesMap.toMap())
    private val _xrayModelIdFlow = MutableStateFlow(XRayModelCatalog.resolveOrDefault(xrayModelId))
    private val _xrayThinkingLevelFlow = MutableStateFlow(xrayThinkingLevel)
    private val _xrayAutoIndexOnWifiFlow = MutableStateFlow(xrayAutoIndexOnWifi)
    private val _feedDestinationFlow = MutableStateFlow<FeedDestination>(FeedDestination.Directory)
    private val _feedShowReadFlow = MutableStateFlow(false)
    private val _feedSortOrderFlow = MutableStateFlow(FeedSortOrder.OLDEST_FIRST)
    private val _feedAutoMarkReadFlow = MutableStateFlow(true)
    private val _feedHideReadFeedsFlow = MutableStateFlow(false)
    private val _feedExpandedFolderIdsFlow = MutableStateFlow<Set<String>>(emptySet())
    private var _googleDefaultFaviconSha256: String? = null
    private var _googleDefaultFaviconCheckedAtMs: Long = 0L

    override val postSessionsToFeedFlow: StateFlow<Boolean> = _postSessionsToFeedFlow.asStateFlow()
    override val selectedHomeTabFlow: StateFlow<HomeTabKey> = _selectedHomeTabFlow.asStateFlow()
    override val readingFontSelectionsFlow: StateFlow<Map<HomeTabKey, EInkFontSelection>> =
        _readingFontSelectionsFlow.asStateFlow()
    override val fontFamilyFlow: StateFlow<ReaderFontFamily> = _fontFamilyFlow.asStateFlow()
    override val formattingByBucketFlow: StateFlow<Map<DisplayConfigBucket, ReaderFormatting>> =
        _formattingByBucketFlow.asStateFlow()
    override val footerMetricModesFlow: StateFlow<Map<HomeTabKey, ReaderFooterMetricMode>> =
        _footerMetricModesFlow.asStateFlow()
    override val compactBookFooterShowClockFlow: StateFlow<Boolean> =
        _compactBookFooterShowClockFlow.asStateFlow()
    override val readerPaginationEnabledFlow: StateFlow<Map<HomeTabKey, Boolean>> =
        _readerPaginationEnabledFlow.asStateFlow()
    override val readerMuditaDisplayModesFlow: StateFlow<Map<HomeTabKey, MuditaDisplayMode>> =
        _readerMuditaDisplayModesFlow.asStateFlow()
    override val lastSyncEpochMsFlow: StateFlow<Long?> = _lastSyncEpochMsFlow.asStateFlow()
    override val readingCharsPerMinuteByTabFlow: StateFlow<Map<HomeTabKey, Float>> =
        _readingCharsPerMinuteByTabFlow.asStateFlow()
    override val canLoadMoreArchiveFlow: StateFlow<Boolean> = _canLoadMoreArchiveFlow.asStateFlow()
    override val canLoadMoreFeedFlow: StateFlow<Boolean> = _canLoadMoreFeedFlow.asStateFlow()
    override val bookShelfFilterFlow: StateFlow<BookShelfFilter> = _bookShelfFilterFlow.asStateFlow()
    override val bookSortOptionFlow: StateFlow<BookSortOption> = _bookSortOptionFlow.asStateFlow()
    override val bookViewModeFlow: StateFlow<BookViewMode> = _bookViewModeFlow.asStateFlow()
    override val bookPinReadingFirstFlow: StateFlow<Boolean> = _bookPinReadingFirstFlow.asStateFlow()
    override val bookStackSeriesFlow: StateFlow<Boolean> = _bookStackSeriesFlow.asStateFlow()
    override val lastReadBookIdFlow: StateFlow<String?> = _lastReadBookIdFlow.asStateFlow()
    override val lastReadLaterArticleIdFlow: StateFlow<String?> = _lastReadLaterArticleIdFlow.asStateFlow()
    override val defaultBookPublisherStylesFlow: StateFlow<PublisherStyleOptions> =
        _defaultBookPublisherStylesFlow.asStateFlow()
    override val bookPublisherStyleOverridesFlow: StateFlow<Map<String, PublisherStyleOptions>> =
        _bookPublisherStyleOverridesFlow.asStateFlow()
    override val xrayModelIdFlow: StateFlow<String> = _xrayModelIdFlow.asStateFlow()
    override val xrayThinkingLevelFlow: StateFlow<XRayThinkingLevel> = _xrayThinkingLevelFlow.asStateFlow()
    override val xrayAutoIndexOnWifiFlow: StateFlow<Boolean> = _xrayAutoIndexOnWifiFlow.asStateFlow()
    override val feedDestinationFlow: StateFlow<FeedDestination> = _feedDestinationFlow.asStateFlow()
    override val feedShowReadFlow: StateFlow<Boolean> = _feedShowReadFlow.asStateFlow()
    override val feedSortOrderFlow: StateFlow<FeedSortOrder> = _feedSortOrderFlow.asStateFlow()
    override val feedAutoMarkReadFlow: StateFlow<Boolean> = _feedAutoMarkReadFlow.asStateFlow()
    override val feedHideReadFeedsFlow: StateFlow<Boolean> = _feedHideReadFeedsFlow.asStateFlow()
    override val feedExpandedFolderIdsFlow: StateFlow<Set<String>> = _feedExpandedFolderIdsFlow.asStateFlow()

    @Synchronized
    override fun get(tab: TabSlot): TabSyncState? = _tabSyncStates[tab]

    @Synchronized
    override fun save(tab: TabSlot, state: TabSyncState) {
        _tabSyncStates[tab] = state
        refreshPaginationFlows()
    }

    @Synchronized
    override fun clear(tab: TabSlot) {
        _tabSyncStates.remove(tab)
        refreshPaginationFlows()
    }

    @Synchronized
    override fun clearAll() {
        _tabSyncStates.clear()
        refreshPaginationFlows()
    }

    override fun setPostSessionsToFeed(postToFeed: Boolean) {
        _postSessionsToFeedFlow.value = postToFeed
    }

    override fun setSelectedHomeTab(tab: HomeTabKey) {
        _selectedHomeTabFlow.value = tab
    }

    override fun setReadingFontSelection(tabKey: HomeTabKey, selection: EInkFontSelection) {
        val normalized = selection.normalized(EInkFontCatalog.DEFAULT_READING_FONT_ID)
        _readingFontSelectionsFlow.value = _readingFontSelectionsFlow.value + (tabKey to normalized)
    }

    override fun setFontFamily(family: ReaderFontFamily) {
        _fontFamilyFlow.value = family
        val mapped = EInkFontSelection(family.defaultFontId, EInkFontWeight.REGULAR)
        _readingFontSelectionsFlow.value = HomeTabKey.entries.associateWith { mapped }
        _formattingByBucketFlow.value = _formattingByBucketFlow.value.mapValues { (_, fmt) ->
            fmt.copy(fontFamily = family, fontId = family.defaultFontId)
        }
    }

    override fun setFontSizeSp(bucket: DisplayConfigBucket, sizeSp: Int) {
        val clamped = sizeSp.coerceIn(AppPreferences.MIN_FONT_SIZE_SP, AppPreferences.MAX_FONT_SIZE_SP)
        updateBucket(bucket) { it.copy(fontSizeSp = clamped) }
    }

    override fun setLineHeightMultiplier(bucket: DisplayConfigBucket, multiplier: Float) {
        val normalized = ReaderFormatting.normalizeLineHeight(multiplier)
        updateBucket(bucket) { it.copy(lineHeightMultiplier = normalized) }
    }

    override fun setHorizontalMarginDp(bucket: DisplayConfigBucket, marginDp: Int) {
        val clamped = ReaderFormatting.clampHorizontalMarginDp(marginDp)
        updateBucket(bucket) { it.copy(horizontalMarginDp = clamped) }
    }

    override fun setVerticalMarginDp(bucket: DisplayConfigBucket, marginDp: Int) {
        val clamped = ReaderFormatting.clampVerticalMarginDp(marginDp)
        updateBucket(bucket) { it.copy(verticalMarginDp = clamped) }
    }

    override fun setJustified(bucket: DisplayConfigBucket, justified: Boolean) {
        updateBucket(bucket) { it.copy(justified = justified) }
    }

    override fun setDualPane(bucket: DisplayConfigBucket, enabled: Boolean) {
        val effective = enabled && bucket.supportsDualPane
        updateBucket(bucket) { it.copy(dualPane = effective) }
    }

    override fun setFooterMetricMode(itemType: HomeTabKey, mode: ReaderFooterMetricMode) {
        val normalized = mode.normalized(isBook = itemType == HomeTabKey.BOOKS)
        _footerMetricModesFlow.value = _footerMetricModesFlow.value + (itemType to normalized)
    }

    override fun setCompactBookFooterShowClock(showClock: Boolean) {
        _compactBookFooterShowClockFlow.value = showClock
    }

    override fun setReaderPaginationEnabled(itemType: HomeTabKey, enabled: Boolean) {
        _readerPaginationEnabledFlow.value = _readerPaginationEnabledFlow.value + (itemType to enabled)
    }

    override fun setReaderMuditaDisplayMode(tabKey: HomeTabKey, mode: MuditaDisplayMode) {
        _readerMuditaDisplayModesFlow.value = _readerMuditaDisplayModesFlow.value + (tabKey to mode)
    }

    override fun setLastSyncEpochMs(epochMs: Long?) {
        _lastSyncEpochMsFlow.value = epochMs
    }

    override fun setReadingCharsPerMinute(itemType: HomeTabKey, charsPerMinute: Float) {
        if (itemType == HomeTabKey.FEED) return
        val clamped = (charsPerMinute.takeIf { it.isFinite() } ?: ReadingPaceTracker.DEFAULT_CHARS_PER_MINUTE)
            .coerceIn(ReadingPaceTracker.MIN_CHARS_PER_MINUTE, ReadingPaceTracker.MAX_CHARS_PER_MINUTE)
        _readingCharsPerMinuteByTabFlow.value = when (itemType) {
            HomeTabKey.FEED -> _readingCharsPerMinuteByTabFlow.value
            HomeTabKey.LATER -> _readingCharsPerMinuteByTabFlow.value + mapOf(
                HomeTabKey.LATER to clamped,
                HomeTabKey.FEED to clamped,
            )
            HomeTabKey.BOOKS -> _readingCharsPerMinuteByTabFlow.value + (HomeTabKey.BOOKS to clamped)
        }
    }

    override fun setBookShelfFilter(filter: BookShelfFilter) {
        _bookShelfFilterFlow.value = filter
    }

    override fun setBookSortOption(option: BookSortOption) {
        _bookSortOptionFlow.value = option
    }

    override fun setBookViewMode(mode: BookViewMode) {
        _bookViewModeFlow.value = mode
    }

    override fun setBookPinReadingFirst(enabled: Boolean) {
        _bookPinReadingFirstFlow.value = enabled
    }

    override fun setBookStackSeries(enabled: Boolean) {
        _bookStackSeriesFlow.value = enabled
    }

    override fun setLastReadBookId(docId: String?) {
        _lastReadBookIdFlow.value = docId?.trim()?.takeIf { it.isNotEmpty() }
    }

    override fun setLastReadLaterArticleId(docId: String?) {
        _lastReadLaterArticleIdFlow.value = docId?.trim()?.takeIf { it.isNotEmpty() }
    }

    @Synchronized
    override fun setDefaultBookPublisherStyles(options: PublisherStyleOptions) {
        _defaultBookPublisherStylesFlow.value = options
    }

    @Synchronized
    override fun setBookPublisherStyles(docId: String, options: PublisherStyleOptions) {
        val cleanId = docId.trim()
        if (cleanId.isEmpty()) return
        if (options == _defaultBookPublisherStylesFlow.value) {
            _bookPublisherStyleOverridesMap.remove(cleanId)
        } else {
            _bookPublisherStyleOverridesMap.remove(cleanId)
            _bookPublisherStyleOverridesMap[cleanId] = options
            while (_bookPublisherStyleOverridesMap.size > AppPreferences.MAX_BOOK_PUBLISHER_STYLE_OVERRIDES) {
                val eldest = _bookPublisherStyleOverridesMap.keys.firstOrNull() ?: break
                _bookPublisherStyleOverridesMap.remove(eldest)
            }
        }
        _bookPublisherStyleOverridesFlow.value = _bookPublisherStyleOverridesMap.toMap()
    }

    @Synchronized
    override fun clearBookPublisherStyles(docId: String) {
        val cleanId = docId.trim()
        if (cleanId.isEmpty()) return
        if (_bookPublisherStyleOverridesMap.remove(cleanId) != null) {
            _bookPublisherStyleOverridesFlow.value = _bookPublisherStyleOverridesMap.toMap()
        }
    }

    @Synchronized
    override fun getGoogleDefaultFaviconSha256(): String? = _googleDefaultFaviconSha256

    @Synchronized
    override fun getGoogleDefaultFaviconCheckedAtMs(): Long = _googleDefaultFaviconCheckedAtMs

    @Synchronized
    override fun setGoogleDefaultFaviconCache(sha256: String?, checkedAtMs: Long) {
        _googleDefaultFaviconSha256 = sha256?.trim()?.takeIf { it.isNotEmpty() }
        _googleDefaultFaviconCheckedAtMs = if (checkedAtMs > 0L) checkedAtMs else 0L
    }

    override fun setXRayModelId(modelId: String) {
        val valid = validateGeminiModelId(modelId.trim()) ?: return
        _xrayModelIdFlow.value = valid
    }

    override fun setXRayThinkingLevel(level: XRayThinkingLevel) {
        _xrayThinkingLevelFlow.value = level
    }

    override fun setXRayAutoIndexOnWifi(enabled: Boolean) {
        _xrayAutoIndexOnWifiFlow.value = enabled
    }

    override fun setFeedDestination(destination: FeedDestination) {
        _feedDestinationFlow.value = destination
    }

    override fun setFeedShowRead(showRead: Boolean) {
        _feedShowReadFlow.value = showRead
    }

    override fun setFeedSortOrder(sortOrder: FeedSortOrder) {
        _feedSortOrderFlow.value = sortOrder
    }

    override fun setFeedAutoMarkRead(enabled: Boolean) {
        _feedAutoMarkReadFlow.value = enabled
    }

    override fun setFeedHideReadFeeds(hideRead: Boolean) {
        _feedHideReadFeedsFlow.value = hideRead
    }

    override fun setFeedExpandedFolderIds(folderIds: Set<String>) {
        _feedExpandedFolderIdsFlow.value = folderIds.map { it.trim() }.filter { it.isNotEmpty() }.toSet()
    }

    override fun clearFeedNavigationState() {
        _feedDestinationFlow.value = FeedDestination.Directory
        _feedShowReadFlow.value = false
        _feedExpandedFolderIdsFlow.value = emptySet()
    }

    @Synchronized
    override fun resetSyncState() {
        _postSessionsToFeedFlow.value = false
        persistedBookSessionJson = null
        _tabSyncStates.clear()
        _lastSyncEpochMsFlow.value = null
        _lastReadBookIdFlow.value = null
        _lastReadLaterArticleIdFlow.value = null
        clearFeedNavigationState()
        refreshPaginationFlows()
    }

    private fun computeCanLoadMoreArchive(): Boolean {
        val state = _tabSyncStates[TabSlot.LATER] ?: return false
        return (
            state.historyPaginationInitialized ||
                !state.lastSyncWatermark.isNullOrBlank() ||
                state.lastFullSyncEpochMs > 0L
            ) && !state.historyExhausted
    }

    private fun computeCanLoadMoreFeed(): Boolean =
        _tabSyncStates[TabSlot.FEED]?.historyExhausted != true

    private fun refreshPaginationFlows() {
        _canLoadMoreArchiveFlow.value = computeCanLoadMoreArchive()
        _canLoadMoreFeedFlow.value = computeCanLoadMoreFeed()
    }

    private fun updateBucket(
        bucket: DisplayConfigBucket,
        transform: (ReaderFormatting) -> ReaderFormatting,
    ) {
        val cur = _formattingByBucketFlow.value[bucket] ?: ReaderFormatting.defaultsFor(bucket, _fontFamilyFlow.value)
        _formattingByBucketFlow.value = _formattingByBucketFlow.value + (bucket to transform(cur))
    }
}

