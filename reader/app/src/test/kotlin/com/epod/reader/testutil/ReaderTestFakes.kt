package com.epod.reader.testutil

import com.epod.eink.preview.KompaktPreviewMode
import com.epod.eink.storage.EInkAppearancePreferences
import com.epod.eink.system.LauncherIconStyle
import com.epod.eink.system.MuditaDisplayMode
import com.epod.eink.system.NetworkState
import com.epod.eink.test.InMemoryAppearancePrefs
import com.epod.eink.testutil.FakeNetworkMonitor
import com.epod.eink.ui.font.EInkFontCatalog
import com.epod.eink.ui.font.EInkFontSelection
import com.epod.eink.ui.font.EInkFontWeight
import com.epod.eink.ui.font.EInkUiFontScale
import com.epod.eink.ui.theme.DarkColorTheme
import com.epod.eink.ui.theme.LightColorTheme
import com.epod.eink.ui.theme.NightModeSetting
import com.epod.reader.backends.api.AccountCredentialsUpdater
import com.epod.reader.backends.api.AssetDownloader
import com.epod.reader.backends.api.AuthSubmission
import com.epod.reader.backends.api.AuthVerificationResult
import com.epod.reader.backends.api.BackendRegistry
import com.epod.reader.backends.api.BooksBackend
import com.epod.reader.backends.api.FeedBackend
import com.epod.reader.backends.api.LaterBackend
import com.epod.reader.backends.api.RangeBytesResult
import com.epod.reader.backends.api.ReaderBackendProvider
import com.epod.reader.backends.auth.AccountStore
import com.epod.reader.backends.auth.AccountStoreSnapshot
import com.epod.reader.backends.auth.LegacyReadwiseMigrationSource
import com.epod.reader.backends.common.IsoTimestamps
import com.epod.reader.backends.common.PlainTextSanitizer
import com.epod.common.isLocalOrPrivateHost
import com.epod.reader.backends.common.sanitizeToken
import com.epod.reader.backends.common.sha256Hex
import com.epod.reader.backends.readwise.maskReadwiseToken
import com.epod.reader.data.content.DeviceScreenMetricsPx
import com.epod.reader.backends.model.AccountId
import com.epod.reader.backends.model.AccountRecord
import com.epod.reader.backends.model.AuthCredentials
import com.epod.reader.backends.model.AuthSpec
import com.epod.reader.backends.model.BackendCapabilities
import com.epod.reader.backends.model.BackendDescriptor
import com.epod.reader.backends.model.BackendException
import com.epod.reader.backends.model.BackendSyncResult
import com.epod.reader.backends.model.BookSessionRecord
import com.epod.reader.backends.model.BulkMutationOutcome
import com.epod.reader.backends.model.ExtractedArticleContent
import com.epod.reader.backends.model.GReaderPreset
import com.epod.reader.backends.model.NormalizedArticleLocation
import com.epod.reader.backends.model.NormalizedBook
import com.epod.reader.backends.model.NormalizedBookShelf
import com.epod.reader.backends.model.NormalizedDocument
import com.epod.reader.backends.model.ProviderType
import com.epod.reader.backends.model.RemotePageBatch
import com.epod.reader.backends.model.SavedRemoteDoc
import com.epod.reader.backends.model.TabSlot
import com.epod.reader.backends.model.TabSyncState
import com.epod.reader.data.prefs.AppPreferences
import com.epod.reader.data.db.BookSeriesMetadataUpdate
import com.epod.reader.data.db.BookShelfFilter
import com.epod.reader.data.db.BookSortOption
import com.epod.reader.data.db.BookStatus
import com.epod.reader.data.db.BookViewMode
import com.epod.reader.data.content.ContentDownloadManager
import com.epod.reader.data.db.DocumentKinds
import com.epod.reader.data.db.DocumentLocations
import com.epod.reader.data.favicon.FaviconCacheRepository
import com.epod.reader.data.db.FeedDestination
import com.epod.reader.data.db.FeedDirectoryDao
import com.epod.reader.data.db.FeedFolderEntity
import com.epod.reader.data.db.FeedFolderMembershipEntity
import com.epod.reader.data.db.FeedSortOrder
import com.epod.reader.data.db.FeedSubscriptionEntity
import com.epod.reader.data.prefs.HomeTabKey
import com.epod.reader.data.db.InlineHtmlUpdate
import com.epod.reader.data.db.LocalCoverUpdate
import com.epod.reader.data.content.MonochromeArtworkRepository
import com.epod.reader.data.db.OutboxDao
import com.epod.reader.data.db.OutboxMutationEntity
import com.epod.reader.data.db.ReaderDocumentDao
import com.epod.reader.data.db.ReaderDocumentEntity
import com.epod.reader.data.prefs.ReadingPaceTracker
import com.epod.reader.data.db.ReadingSessionHistoryDao
import com.epod.reader.data.db.ReadingSessionHistoryEntity
import com.epod.reader.data.prefs.ReadingSessionTracker
import com.epod.reader.data.content.ResolvedTabBackend
import com.epod.reader.data.db.RssFeedBackfillRow
import com.epod.reader.data.sync.RssOfflineCacheConfig
import com.epod.reader.data.sync.SyncCoordinator
import com.epod.reader.data.db.TabAccountPair
import com.epod.reader.data.db.TabOutboxCount
import com.epod.reader.data.db.XRayAliasMergeRow
import com.epod.reader.data.xray.XRayApiKeyStore
import com.epod.reader.data.db.XRayBlockEntity
import com.epod.reader.data.xray.XRayAvailableModel
import com.epod.reader.data.db.XRayBookStateEntity
import com.epod.reader.data.db.XRayDao
import com.epod.reader.data.db.XRayEntityAliasRow
import com.epod.reader.data.db.XRayEntityDeltaRow
import com.epod.reader.data.db.XRayEntityRow
import com.epod.reader.data.xray.XRayIndexSchedulerPort
import com.epod.reader.data.xray.XRayLlmActiveEntitySeed
import com.epod.reader.data.xray.XRayLlmBlockResult
import com.epod.reader.data.xray.XRayLlmClient
import com.epod.reader.data.xray.XRayLlmCompactEntitySeed
import com.epod.reader.data.xray.XRayModelCatalog
import com.epod.reader.data.xray.XRayThinkingLevel
import com.epod.reader.data.xray.validateGeminiModelId
import com.epod.reader.engine.model.BlockTextStyle
import com.epod.reader.engine.model.DisplayConfigBucket
import com.epod.reader.engine.model.MarginPreset
import com.epod.reader.engine.model.MeasureRequest
import com.epod.reader.engine.model.MeasuredParagraph
import com.epod.reader.engine.model.ParagraphMeasurer
import com.epod.reader.engine.model.PublisherStyleOptions
import com.epod.reader.engine.model.ReaderFontFamily
import com.epod.reader.engine.model.ReaderFooterMetricMode
import com.epod.reader.engine.model.ReaderFormatting
import com.epod.reader.engine.model.RichText
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.nio.charset.StandardCharsets
import java.util.concurrent.atomic.AtomicLong
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlin.math.ceil
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull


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

open class InMemoryReaderDocumentDao(
    initial: List<ReaderDocumentEntity> = emptyList(),
) : ReaderDocumentDao {
    private val state = MutableStateFlow(initial.associateBy { it.id })

    override fun observeArticles(location: String): Flow<List<ReaderDocumentEntity>> =
        state.map { map ->
            val comparator = if (location == DocumentLocations.LATER) {
                compareByDescending<ReaderDocumentEntity> { it.addedAtMs }
                    .thenBy { it.id }
            } else {
                compareByDescending<ReaderDocumentEntity> { it.sortTimestampMs }
                    .thenBy { it.id }
            }
            map.values
                .filter {
                    it.tabSlot == TabSlot.LATER.name &&
                        it.kind == DocumentKinds.ARTICLE &&
                        it.location == location
                }
                .sortedWith(comparator)
        }

    override fun observeFeedArticles(): Flow<List<ReaderDocumentEntity>> =
        state.map { map ->
            map.values
                .filter {
                    it.tabSlot == TabSlot.FEED.name &&
                        it.kind == DocumentKinds.ARTICLE &&
                        it.location == DocumentLocations.FEED
                }
                .sortedWith(
                    compareBy<ReaderDocumentEntity> { it.feedPublishedAtMs }
                        .thenBy { it.id },
                )
        }

    override fun observeBooks(): Flow<List<ReaderDocumentEntity>> =
        state.map { map ->
            map.values
                .filter { it.tabSlot == TabSlot.BOOKS.name && it.kind == DocumentKinds.BOOK }
                .sortedWith(
                    compareByDescending<ReaderDocumentEntity> { it.sortTimestampMs }
                        .thenBy { it.id },
                )
        }

    override fun observeById(id: String): Flow<ReaderDocumentEntity?> =
        state.map { it[id] }

    override suspend fun getById(id: String): ReaderDocumentEntity? = state.value[id]

    override suspend fun getByIdsBatch(ids: List<String>): List<ReaderDocumentEntity> {
        require(ids.size <= 999) { "SQLite bind variable limit exceeded (${ids.size} > 999)" }
        if (ids.isEmpty()) return emptyList()
        val map = state.value
        return ids.mapNotNull { map[it] }
    }

    override suspend fun getAll(): List<ReaderDocumentEntity> = state.value.values.toList()

    override suspend fun getDownloadedOrLocalDocs(): List<ReaderDocumentEntity> =
        state.value.values.filter { it.isDownloaded || it.localContentPath != null }

    override suspend fun getPinnedDocIds(): List<String> =
        state.value.values
            .filter { doc ->
                (doc.kind == DocumentKinds.ARTICLE && doc.location == DocumentLocations.LATER) ||
                    (doc.kind == DocumentKinds.BOOK && doc.resolvedBookStatus == BookStatus.READING)
            }
            .map { it.id }

    override suspend fun getDistinctTabAccountPairs(): List<TabAccountPair> =
        state.value.values
            .map { TabAccountPair(tabSlot = it.tabSlot, accountId = it.accountId) }
            .distinct()

    override suspend fun getIdsByAccountId(accountId: String): List<String> =
        state.value.values.filter { it.accountId == accountId }.map { it.id }

    override suspend fun getIdsForTabNotMatchingAccount(
        tabSlot: String,
        expectedAccountId: String,
    ): List<String> =
        state.value.values
            .filter { it.tabSlot == tabSlot && it.accountId != expectedAccountId }
            .map { it.id }

    override suspend fun getByTab(tabSlot: String): List<ReaderDocumentEntity> =
        state.value.values.filter { it.tabSlot == tabSlot }

    override suspend fun getByTabAndAccount(tabSlot: String, accountId: String): List<ReaderDocumentEntity> =
        state.value.values.filter { it.tabSlot == tabSlot && it.accountId == accountId }

    override suspend fun getRemoteIdsForTabAndAccount(tabSlot: String, accountId: String): List<String> =
        state.value.values
            .filter { it.tabSlot == tabSlot && it.accountId == accountId }
            .map { it.remoteId }

    override suspend fun getRssFeedUnseenOrdered(tabSlot: String): List<ReaderDocumentEntity> =
        state.value.values
            .filter {
                it.tabSlot == tabSlot &&
                    it.kind == DocumentKinds.ARTICLE &&
                    it.location == DocumentLocations.FEED &&
                    it.providerId != ProviderType.READWISE.id &&
                    !it.isSeen
            }
            .sortedWith(
                compareByDescending<ReaderDocumentEntity> { it.isFullTextFetched }
                    .thenBy { it.feedPublishedAtMs }
                    .thenBy { it.id },
            )

    override suspend fun getRssFeedUnseenCandidatesByFullText(
        tabSlot: String,
        accountId: String,
        isFullTextFetched: Boolean,
        limit: Int,
    ): List<RssFeedBackfillRow> {
        if (limit <= 0) return emptyList()
        return state.value.values
            .asSequence()
            .filter {
                it.tabSlot == tabSlot &&
                    it.kind == DocumentKinds.ARTICLE &&
                    it.location == DocumentLocations.FEED &&
                    it.accountId == accountId &&
                    it.providerId != ProviderType.READWISE.id &&
                    !it.isSeen &&
                    it.isFullTextFetched == isFullTextFetched
            }
            .sortedWith(compareBy<ReaderDocumentEntity> { it.feedPublishedAtMs }.thenBy { it.id })
            .take(limit)
            .map {
                RssFeedBackfillRow(
                    id = it.id,
                    remoteId = it.remoteId,
                    sourceUrl = it.sourceUrl,
                    feedPublishedAtMs = it.feedPublishedAtMs,
                    isFullTextFetched = it.isFullTextFetched,
                    isDownloaded = it.isDownloaded,
                    localContentPath = it.localContentPath,
                )
            }
            .toList()
    }

    override suspend fun getRssFeedDownloadedUnseenCandidatesByFullText(
        tabSlot: String,
        accountId: String,
        isFullTextFetched: Boolean,
        limit: Int,
    ): List<RssFeedBackfillRow> {
        if (limit <= 0) return emptyList()
        return state.value.values
            .asSequence()
            .filter {
                it.tabSlot == tabSlot &&
                    it.kind == DocumentKinds.ARTICLE &&
                    it.location == DocumentLocations.FEED &&
                    it.accountId == accountId &&
                    it.providerId != ProviderType.READWISE.id &&
                    !it.isSeen &&
                    it.isDownloaded &&
                    it.localContentPath != null &&
                    it.isFullTextFetched == isFullTextFetched
            }
            .sortedWith(compareBy<ReaderDocumentEntity> { it.feedPublishedAtMs }.thenBy { it.id })
            .take(limit)
            .map {
                RssFeedBackfillRow(
                    id = it.id,
                    remoteId = it.remoteId,
                    sourceUrl = it.sourceUrl,
                    feedPublishedAtMs = it.feedPublishedAtMs,
                    isFullTextFetched = it.isFullTextFetched,
                    isDownloaded = it.isDownloaded,
                    localContentPath = it.localContentPath,
                )
            }
            .toList()
    }

    override suspend fun getIdsByTab(tabSlot: String): List<String> =
        state.value.values.filter { it.tabSlot == tabSlot }.map { it.id }

    override suspend fun hasAnyDocuments(): Boolean = state.value.isNotEmpty()

    override suspend fun hasAnyDocumentsInTab(tabSlot: String): Boolean =
        state.value.values.any { it.tabSlot == tabSlot }

    override suspend fun getAllBookIds(): List<String> =
        state.value.values
            .filter { it.tabSlot == TabSlot.BOOKS.name && it.kind == DocumentKinds.BOOK }
            .map { it.id }

    override suspend fun getPendingAutoDownloadCandidatesForTab(tabSlot: String): List<ReaderDocumentEntity> =
        state.value.values
            .filter { doc ->
                doc.tabSlot == tabSlot && (
                    (doc.kind == DocumentKinds.ARTICLE && doc.location == DocumentLocations.LATER && !doc.isDownloaded) ||
                        (
                            doc.kind == DocumentKinds.BOOK && (
                                (doc.localCoverPath == null && !doc.coverUrl.isNullOrEmpty()) ||
                                    (doc.resolvedBookStatus == BookStatus.READING && !doc.isDownloaded)
                                )
                            )
                    )
            }

    override suspend fun getUnscannedBookCandidates(): List<ReaderDocumentEntity> =
        state.value.values
            .filter { it.tabSlot == TabSlot.BOOKS.name && it.kind == DocumentKinds.BOOK && !it.seriesMetadataScanned }

    override suspend fun getTopBookIds(limit: Int): List<String> =
        state.value.values
            .filter { it.tabSlot == TabSlot.BOOKS.name && it.kind == DocumentKinds.BOOK }
            .sortedWith(
                compareByDescending<ReaderDocumentEntity> { it.sortTimestampMs }
                    .thenBy { it.id },
            )
            .take(limit)
            .map { it.id }

    override suspend fun upsert(entity: ReaderDocumentEntity) {
        state.update { current ->
            val next = LinkedHashMap(current)
            next[entity.id] = entity
            next
        }
    }

    override suspend fun upsertAll(entities: List<ReaderDocumentEntity>) {
        if (entities.isEmpty()) return
        state.update { current ->
            val next = LinkedHashMap(current)
            for (e in entities) {
                next[e.id] = e
            }
            next
        }
    }

    override suspend fun deleteByIdsBatch(ids: List<String>) {
        require(ids.size <= 999) { "SQLite bind variable limit exceeded (${ids.size} > 999)" }
        if (ids.isEmpty()) return
        state.update { current ->
            val next = LinkedHashMap(current)
            for (id in ids) {
                next.remove(id)
            }
            next
        }
    }

    override suspend fun deleteByIdsForTabBatch(tabSlot: String, ids: List<String>) {
        require(ids.size + 1 <= 999) { "SQLite bind variable limit exceeded (${ids.size + 1} > 999)" }
        if (ids.isEmpty()) return
        val idSet = ids.toHashSet()
        state.update { current ->
            val next = LinkedHashMap(current)
            val iter = next.entries.iterator()
            while (iter.hasNext()) {
                val entry = iter.next()
                if (entry.value.tabSlot == tabSlot && entry.key in idSet) {
                    iter.remove()
                }
            }
            next
        }
    }

    override suspend fun deleteByTab(tabSlot: String) {
        state.update { current ->
            current.filterValues { it.tabSlot != tabSlot }
        }
    }

    override suspend fun deleteNotInAccountIds(validAccountIds: List<String>) {
        val valid = validAccountIds.toHashSet()
        state.update { current ->
            current.filterValues { it.accountId in valid }
        }
    }

    override suspend fun clearAll() {
        state.value = emptyMap()
    }

    override suspend fun updateDownloadState(
        id: String,
        isDownloaded: Boolean,
        localContentPath: String?,
        localCoverPath: String?,
        clearCover: Boolean,
        charCount: Int,
    ) {
        state.update { current ->
            val cur = current[id] ?: return@update current
            val next = LinkedHashMap(current)
            next[id] = cur.copy(
                isDownloaded = isDownloaded,
                localContentPath = localContentPath,
                localCoverPath = if (clearCover) null else (localCoverPath ?: cur.localCoverPath),
                charCount = if (charCount > 0) charCount else cur.charCount,
            )
            next
        }
    }

    override suspend fun updateFullTextState(
        id: String,
        isFullTextFetched: Boolean,
        isDownloaded: Boolean,
        localContentPath: String?,
        charCount: Int,
        wordCount: Int,
        readingMinutes: Int,
        title: String?,
        author: String?,
        sourceUrl: String?,
    ) {
        state.update { current ->
            val cur = current[id] ?: return@update current
            val next = LinkedHashMap(current)
            next[id] = cur.copy(
                isFullTextFetched = isFullTextFetched,
                isDownloaded = isDownloaded,
                localContentPath = localContentPath,
                charCount = if (charCount > 0) charCount else cur.charCount,
                wordCount = if (wordCount > 0) wordCount else cur.wordCount,
                readingMinutes = if (readingMinutes > 0) readingMinutes else cur.readingMinutes,
                title = title ?: cur.title,
                author = author ?: cur.author,
                sourceUrl = sourceUrl ?: cur.sourceUrl,
            )
            next
        }
    }

    override suspend fun updateCharCount(id: String, charCount: Int) {
        state.update { current ->
            val cur = current[id] ?: return@update current
            val next = LinkedHashMap(current)
            next[id] = cur.copy(charCount = charCount)
            next
        }
    }

    override suspend fun updateSourceUrl(id: String, sourceUrl: String?) {
        state.update { current ->
            val cur = current[id] ?: return@update current
            val next = LinkedHashMap(current)
            next[id] = cur.copy(sourceUrl = sourceUrl)
            next
        }
    }

    override suspend fun updateLocalCoverPath(id: String, localCoverPath: String?) {
        state.update { current ->
            val cur = current[id] ?: return@update current
            val next = LinkedHashMap(current)
            next[id] = cur.copy(localCoverPath = localCoverPath)
            next
        }
    }

    override suspend fun updateLocalProgress(
        id: String,
        readingProgress: Float,
        lastReadAtMs: Long,
    ) {
        state.update { current ->
            val cur = current[id] ?: return@update current
            val next = LinkedHashMap(current)
            next[id] = cur.copy(
                readingProgress = readingProgress,
                lastReadAtMs = lastReadAtMs,
                sortTimestampMs = maxOf(lastReadAtMs, cur.addedAtMs),
            )
            next
        }
    }

    open override suspend fun updateSeenStateBatch(ids: List<String>, isSeen: Boolean, seenAtMs: Long) {
        require(ids.size <= 999) { "SQLite bind variable limit exceeded (${ids.size} > 999)" }
        if (ids.isEmpty()) return
        val idSet = ids.toHashSet()
        state.update { current ->
            val next = LinkedHashMap(current)
            for (id in idSet) {
                val cur = next[id] ?: continue
                val nextSeenAtMs = if (isSeen) {
                    if (cur.seenAtMs > 0L) cur.seenAtMs else seenAtMs
                } else {
                    0L
                }
                next[id] = cur.copy(isSeen = isSeen, seenAtMs = nextSeenAtMs)
            }
            next
        }
    }

    override suspend fun updateFavoriteState(id: String, isFavorite: Boolean, tagsJson: String) {
        state.update { current ->
            val cur = current[id] ?: return@update current
            val next = LinkedHashMap(current)
            next[id] = cur.copy(isFavorite = isFavorite, tagsJson = tagsJson)
            next
        }
    }

    override suspend fun updateSavedToLater(id: String, isSavedToLater: Boolean) {
        state.update { current ->
            val cur = current[id] ?: return@update current
            val next = LinkedHashMap(current)
            next[id] = cur.copy(isSavedToLater = isSavedToLater)
            next
        }
    }

    override suspend fun updateBookSeriesMetadata(
        id: String,
        seriesName: String,
        seriesIndex: Float?,
        seriesMetadataScanned: Boolean,
    ) {
        state.update { current ->
            val cur = current[id] ?: return@update current
            val next = LinkedHashMap(current)
            next[id] = cur.copy(
                seriesName = seriesName,
                seriesIndex = seriesIndex,
                seriesMetadataScanned = seriesMetadataScanned,
            )
            next
        }
    }

    override suspend fun resetUnpinnedDownloadStateBatch(ids: List<String>) {
        require(ids.size <= 999) { "SQLite bind variable limit exceeded (${ids.size} > 999)" }
        if (ids.isEmpty()) return
        val idSet = ids.toHashSet()
        state.update { current ->
            val next = LinkedHashMap(current)
            for (id in idSet) {
                val cur = next[id] ?: continue
                next[id] = cur.copy(isDownloaded = false, localContentPath = null)
            }
            next
        }
    }

    override suspend fun updateFullTextBatch(updates: List<InlineHtmlUpdate>) {
        if (updates.isEmpty()) return
        state.update { current ->
            val next = LinkedHashMap(current)
            for (u in updates) {
                val cur = next[u.id] ?: continue
                next[u.id] = cur.copy(
                    isFullTextFetched = u.isFullText,
                    isDownloaded = true,
                    localContentPath = u.localContentPath,
                    charCount = if (u.charCount > 0) u.charCount else cur.charCount,
                )
            }
            next
        }
    }

    override suspend fun updateLocalCoverPathsBatch(updates: List<LocalCoverUpdate>) {
        if (updates.isEmpty()) return
        state.update { current ->
            val next = LinkedHashMap(current)
            for (u in updates) {
                val cur = next[u.id] ?: continue
                next[u.id] = cur.copy(localCoverPath = u.localCoverPath)
            }
            next
        }
    }

    override suspend fun updateBookSeriesMetadataBatch(updates: List<BookSeriesMetadataUpdate>) {
        if (updates.isEmpty()) return
        state.update { current ->
            val next = LinkedHashMap(current)
            for (u in updates) {
                val cur = next[u.id] ?: continue
                next[u.id] = cur.copy(
                    seriesName = u.seriesName,
                    seriesIndex = u.seriesIndex,
                    seriesMetadataScanned = u.seriesMetadataScanned,
                )
            }
            next
        }
    }

    override suspend fun getFeedDocIdsByFeedId(accountId: String, feedId: String): List<String> =
        state.value.values
            .filter { it.tabSlot == TabSlot.FEED.name && it.accountId == accountId && it.feedId == feedId }
            .map { it.id }

    override suspend fun deleteFeedDocsByFeedId(accountId: String, feedId: String) {
        state.update { current ->
            current.filterValues {
                !(it.tabSlot == TabSlot.FEED.name && it.accountId == accountId && it.feedId == feedId)
            }
        }
    }

    override suspend fun updateFeedSourceName(accountId: String, feedId: String, sourceName: String) {
        state.update { current ->
            val next = LinkedHashMap(current)
            for ((id, doc) in current) {
                if (doc.tabSlot == TabSlot.FEED.name && doc.accountId == accountId && doc.feedId == feedId) {
                    next[id] = doc.copy(sourceName = sourceName)
                }
            }
            next
        }
    }
}

class InMemoryFeedDirectoryDao(
    initialFolders: List<FeedFolderEntity> = emptyList(),
    initialSubscriptions: List<FeedSubscriptionEntity> = emptyList(),
    initialMemberships: List<FeedFolderMembershipEntity> = emptyList(),
) : FeedDirectoryDao {
    private val foldersFlow = MutableStateFlow(initialFolders)
    private val subscriptionsFlow = MutableStateFlow(initialSubscriptions)
    private val membershipsFlow = MutableStateFlow(initialMemberships)

    override fun observeFolders(accountId: String): Flow<List<FeedFolderEntity>> =
        foldersFlow.map { list ->
            list.filter { it.accountId == accountId }
                .sortedWith(compareBy<FeedFolderEntity>({ it.title.lowercase() }, { it.folderId }))
        }

    override fun observeSubscriptions(accountId: String): Flow<List<FeedSubscriptionEntity>> =
        subscriptionsFlow.map { list ->
            list.filter { it.accountId == accountId }
                .sortedWith(compareBy<FeedSubscriptionEntity>({ it.title.lowercase() }, { it.feedId }))
        }

    override fun observeMemberships(accountId: String): Flow<List<FeedFolderMembershipEntity>> =
        membershipsFlow.map { list -> list.filter { it.accountId == accountId } }

    override suspend fun getFolders(accountId: String): List<FeedFolderEntity> =
        foldersFlow.value.filter { it.accountId == accountId }
            .sortedWith(compareBy<FeedFolderEntity>({ it.title.lowercase() }, { it.folderId }))

    override suspend fun getSubscriptions(accountId: String): List<FeedSubscriptionEntity> =
        subscriptionsFlow.value.filter { it.accountId == accountId }
            .sortedWith(compareBy<FeedSubscriptionEntity>({ it.title.lowercase() }, { it.feedId }))

    override suspend fun getAllSubscriptions(): List<FeedSubscriptionEntity> = subscriptionsFlow.value

    override suspend fun getMemberships(accountId: String): List<FeedFolderMembershipEntity> =
        membershipsFlow.value.filter { it.accountId == accountId }

    override suspend fun upsertFolders(folders: List<FeedFolderEntity>) {
        if (folders.isEmpty()) return
        foldersFlow.update { cur ->
            val map = LinkedHashMap<Pair<String, String>, FeedFolderEntity>()
            for (f in cur) map[f.accountId to f.folderId] = f
            for (f in folders) map[f.accountId to f.folderId] = f
            map.values.toList()
        }
    }

    override suspend fun upsertSubscriptions(subscriptions: List<FeedSubscriptionEntity>) {
        if (subscriptions.isEmpty()) return
        subscriptionsFlow.update { cur ->
            val map = LinkedHashMap<Pair<String, String>, FeedSubscriptionEntity>()
            for (s in cur) map[s.accountId to s.feedId] = s
            for (s in subscriptions) map[s.accountId to s.feedId] = s
            map.values.toList()
        }
    }

    override suspend fun upsertMemberships(memberships: List<FeedFolderMembershipEntity>) {
        if (memberships.isEmpty()) return
        membershipsFlow.update { cur ->
            val map = LinkedHashMap<Triple<String, String, String>, FeedFolderMembershipEntity>()
            for (m in cur) map[Triple(m.accountId, m.folderId, m.feedId)] = m
            for (m in memberships) map[Triple(m.accountId, m.folderId, m.feedId)] = m
            map.values.toList()
        }
    }

    override suspend fun deleteFoldersByAccount(accountId: String) {
        foldersFlow.update { cur -> cur.filterNot { it.accountId == accountId } }
    }

    override suspend fun deleteSubscriptionsByAccount(accountId: String) {
        subscriptionsFlow.update { cur -> cur.filterNot { it.accountId == accountId } }
    }

    override suspend fun deleteMembershipsByAccount(accountId: String) {
        membershipsFlow.update { cur -> cur.filterNot { it.accountId == accountId } }
    }

    override suspend fun deleteFoldersNotInAccounts(validAccountIds: List<String>) {
        val valid = validAccountIds.toHashSet()
        foldersFlow.update { cur -> cur.filter { it.accountId in valid } }
    }

    override suspend fun deleteSubscriptionsNotInAccounts(validAccountIds: List<String>) {
        val valid = validAccountIds.toHashSet()
        subscriptionsFlow.update { cur -> cur.filter { it.accountId in valid } }
    }

    override suspend fun deleteMembershipsNotInAccounts(validAccountIds: List<String>) {
        val valid = validAccountIds.toHashSet()
        membershipsFlow.update { cur -> cur.filter { it.accountId in valid } }
    }

    override suspend fun clearAllFolders() {
        foldersFlow.value = emptyList()
    }

    override suspend fun clearAllSubscriptions() {
        subscriptionsFlow.value = emptyList()
    }

    override suspend fun clearAllMemberships() {
        membershipsFlow.value = emptyList()
    }
}

class InMemoryOutboxDao : OutboxDao {
    private val nextId = AtomicLong(1L)
    private val state = MutableStateFlow<List<OutboxMutationEntity>>(emptyList())

    override suspend fun getAllOrdered(): List<OutboxMutationEntity> =
        state.value.sortedWith(compareBy<OutboxMutationEntity> { it.createdAtMs }.thenBy { it.id })

    override suspend fun getById(id: Long): OutboxMutationEntity? =
        state.value.firstOrNull { it.id == id }

    override suspend fun getOrderedForTab(tabSlot: String): List<OutboxMutationEntity> =
        state.value
            .filter { it.tabSlot == tabSlot }
            .sortedWith(compareBy<OutboxMutationEntity> { it.createdAtMs }.thenBy { it.id })

    override suspend fun hasNewerMutation(
        tabSlot: String,
        docId: String,
        mutationType: String,
        minId: Long,
    ): Boolean =
        state.value.any {
            it.tabSlot == tabSlot &&
                it.docId == docId &&
                it.mutationType == mutationType &&
                it.id > minId
        }

    override suspend fun getDistinctTabAccountPairs(): List<TabAccountPair> =
        state.value
            .map { TabAccountPair(tabSlot = it.tabSlot, accountId = it.accountId) }
            .distinct()

    override suspend fun getIdsForTabNotMatchingAccount(
        tabSlot: String,
        expectedAccountId: String,
    ): List<Long> =
        state.value
            .filter { it.tabSlot == tabSlot && it.accountId != expectedAccountId }
            .map { it.id }

    override suspend fun getByDocIdsBatch(docIds: List<String>): List<OutboxMutationEntity> {
        require(docIds.size <= 999) { "SQLite bind variable limit exceeded (${docIds.size} > 999)" }
        if (docIds.isEmpty()) return emptyList()
        val set = docIds.toHashSet()
        return state.value
            .filter { it.docId in set }
            .sortedWith(compareBy<OutboxMutationEntity> { it.createdAtMs }.thenBy { it.id })
    }

    override fun countByTab(): Flow<List<TabOutboxCount>> =
        state.map { list ->
            list.groupBy { it.tabSlot }
                .map { (slot, rows) -> TabOutboxCount(tabSlot = slot, count = rows.size) }
        }

    override suspend fun insert(mutation: OutboxMutationEntity): Long {
        val assignedId = if (mutation.id > 0L) mutation.id else nextId.getAndIncrement()
        val entry = mutation.copy(id = assignedId)
        state.update { current ->
            current.filterNot { it.id == assignedId } + entry
        }
        return assignedId
    }

    override suspend fun insertAll(mutations: List<OutboxMutationEntity>) {
        if (mutations.isEmpty()) return
        state.update { current ->
            val assigned = mutations.map { mutation ->
                val assignedId = if (mutation.id > 0L) mutation.id else nextId.getAndIncrement()
                mutation.copy(id = assignedId)
            }
            val replacedIds = assigned.mapTo(HashSet()) { it.id }
            current.filterNot { it.id in replacedIds } + assigned
        }
    }

    override suspend fun deleteByIdsBatch(ids: List<Long>) {
        require(ids.size <= 999) { "SQLite bind variable limit exceeded (${ids.size} > 999)" }
        if (ids.isEmpty()) return
        val set = ids.toHashSet()
        state.update { current -> current.filterNot { it.id in set } }
    }

    override suspend fun deleteByDocId(docId: String) {
        state.update { current ->
            current.filterNot { it.docId == docId }
        }
    }

    override suspend fun rebindDocTabAndAccount(docId: String, tabSlot: String, accountId: String) {
        state.update { current ->
            current.map { item ->
                if (item.docId == docId) {
                    item.copy(tabSlot = tabSlot, accountId = accountId)
                } else {
                    item
                }
            }
        }
    }

    override suspend fun deleteByDocAndTypes(docId: String, types: List<String>) {
        if (types.isEmpty()) return
        val typeSet = types.toHashSet()
        state.update { current ->
            current.filterNot { it.docId == docId && it.mutationType in typeSet }
        }
    }

    override suspend fun deleteByDocsAndTypesBatch(docIds: List<String>, types: List<String>) {
        require(docIds.size + types.size <= 999) {
            "SQLite bind variable limit exceeded (${docIds.size + types.size} > 999)"
        }
        if (docIds.isEmpty() || types.isEmpty()) return
        val docSet = docIds.toHashSet()
        val typeSet = types.toHashSet()
        state.update { current ->
            current.filterNot { it.docId in docSet && it.mutationType in typeSet }
        }
    }

    override suspend fun deleteByDocsAndTypesForTabBatch(
        tabSlot: String,
        docIds: List<String>,
        types: List<String>,
    ) {
        require(docIds.size + types.size + 1 <= 999) {
            "SQLite bind variable limit exceeded (${docIds.size + types.size + 1} > 999)"
        }
        if (docIds.isEmpty() || types.isEmpty()) return
        val docSet = docIds.toHashSet()
        val typeSet = types.toHashSet()
        state.update { current ->
            current.filterNot { it.tabSlot == tabSlot && it.docId in docSet && it.mutationType in typeSet }
        }
    }

    override suspend fun deleteByTab(tabSlot: String) {
        state.update { current ->
            current.filterNot { it.tabSlot == tabSlot }
        }
    }

    override suspend fun deleteNotInAccountIds(validAccountIds: List<String>) {
        val valid = validAccountIds.toHashSet()
        state.update { current ->
            current.filter { it.accountId in valid }
        }
    }

    override suspend fun incrementAttemptCountBatch(ids: List<Long>) {
        require(ids.size <= 999) { "SQLite bind variable limit exceeded (${ids.size} > 999)" }
        if (ids.isEmpty()) return
        val set = ids.toHashSet()
        state.update { current ->
            current.map { item ->
                if (item.id in set) item.copy(attemptCount = item.attemptCount + 1) else item
            }
        }
    }

    override suspend fun clearAll() {
        state.value = emptyList()
    }
}

class RecordingParagraphMeasurer(
    private val delegate: ParagraphMeasurer = DeterministicTestMeasurer(),
    private val onMeasure: ((request: MeasureRequest, callNumber: Int) -> Unit)? = null,
    private val passFactory: (() -> ParagraphMeasurer)? = null,
) : ParagraphMeasurer {
    val capturedRequests: MutableList<MeasureRequest> = java.util.Collections.synchronizedList(ArrayList())
    val callCount: Int get() = capturedRequests.size
    private val _forLayoutPassCalls = java.util.concurrent.atomic.AtomicInteger(0)
    private val _intrinsicCalls = java.util.concurrent.atomic.AtomicInteger(0)
    val forLayoutPassCalls: Int get() = _forLayoutPassCalls.get()
    val intrinsicCalls: Int get() = _intrinsicCalls.get()

    fun resetIntrinsicCalls() {
        _intrinsicCalls.set(0)
    }

    override fun measure(request: MeasureRequest): MeasuredParagraph {
        capturedRequests.add(request)
        onMeasure?.invoke(request, capturedRequests.size)
        return delegate.measure(request)
    }

    override fun forLayoutPass(): ParagraphMeasurer {
        _forLayoutPassCalls.incrementAndGet()
        passFactory?.let { return it() }
        val passDelegate = delegate.forLayoutPass()
        return object : ParagraphMeasurer {
            override fun measure(request: MeasureRequest): MeasuredParagraph {
                capturedRequests.add(request)
                onMeasure?.invoke(request, capturedRequests.size)
                return passDelegate.measure(request)
            }

            override fun measureIntrinsicWidthPx(text: RichText, style: BlockTextStyle): Int {
                _intrinsicCalls.incrementAndGet()
                return passDelegate.measureIntrinsicWidthPx(text, style)
            }
        }
    }

    override fun measureIntrinsicWidthPx(text: RichText, style: BlockTextStyle): Int {
        _intrinsicCalls.incrementAndGet()
        return delegate.measureIntrinsicWidthPx(text, style)
    }
}

class FixedMeasuredParagraph(
    private val lineTops: IntArray,
    private val lineBottoms: IntArray,
    private val lineStarts: IntArray,
    private val lineEnds: IntArray,
    override val lastLineTrailingExtraPx: Int = 0,
) : MeasuredParagraph {
    override val lineCount: Int = lineTops.size
    override val totalHeightPx: Int = lineBottoms.lastOrNull() ?: 0
    override val renderHandle: Any? = null
    override fun getLineTop(line: Int): Int = lineTops[line]
    override fun getLineBottom(line: Int): Int = lineBottoms[line]
    override fun getLineCharStart(line: Int): Int = lineStarts[line]
    override fun getLineCharEnd(line: Int): Int = lineEnds[line]
}

class ScriptedParagraphMeasurer(
    private val measureBlock: (MeasureRequest) -> MeasuredParagraph,
    private val intrinsicWidthBlock: (RichText, BlockTextStyle) -> Int = { _, _ -> 0 },
) : ParagraphMeasurer {
    override fun measure(request: MeasureRequest): MeasuredParagraph = measureBlock(request)
    override fun measureIntrinsicWidthPx(text: RichText, style: BlockTextStyle): Int =
        intrinsicWidthBlock(text, style)
}

class FixedNewlineParagraphMeasurer(
    private val lineHeightPx: Int = 20,
) : ParagraphMeasurer {
    override fun measure(request: MeasureRequest): MeasuredParagraph {
        val lines = request.text.plainText.split('\n')
        val starts = IntArray(lines.size)
        val ends = IntArray(lines.size)
        var pos = 0
        for (i in lines.indices) {
            starts[i] = pos
            ends[i] = pos + lines[i].length
            pos = ends[i] + 1
        }
        return FixedMeasuredParagraph(
            lineTops = IntArray(lines.size) { it * lineHeightPx },
            lineBottoms = IntArray(lines.size) { (it + 1) * lineHeightPx },
            lineStarts = starts,
            lineEnds = ends,
        )
    }
}

class WeightedCharParagraphMeasurer : ParagraphMeasurer {
    private fun charWidth(ch: Char): Int = when (ch) {
        'W', 'M' -> 16
        'i', 'l' -> 4
        ' ' -> 6
        else -> 10
    }

    override fun measureIntrinsicWidthPx(text: RichText, style: BlockTextStyle): Int =
        text.plainText.split('\n').maxOfOrNull { line -> line.sumOf(::charWidth) } ?: 0

    override fun measure(request: MeasureRequest): MeasuredParagraph {
        val raw = request.text.plainText
        val lineHeight = ceil(request.style.textSizePx * request.style.lineHeightMultiplier).toInt().coerceAtLeast(10)
        val words = raw.split(' ')
        val lines = ArrayList<IntRange>()
        var curStart = 0
        var curW = 0
        var idx = 0
        for ((wIdx, word) in words.withIndex()) {
            val wordW = word.sumOf(::charWidth)
            val spaceW = if (curW > 0) charWidth(' ') else 0
            if (curW > 0 && curW + spaceW + wordW > request.maxWidthPx) {
                lines.add(curStart until idx)
                curStart = idx
                curW = 0
            }
            if (wordW > request.maxWidthPx) {
                var subStart = idx
                var subW = 0
                for (cOffset in word.indices) {
                    val cw = charWidth(word[cOffset])
                    if (subW > 0 && subW + cw > request.maxWidthPx) {
                        lines.add(subStart until (idx + cOffset))
                        subStart = idx + cOffset
                        subW = cw
                    } else {
                        subW += cw
                    }
                }
                curStart = subStart
                curW = subW
            } else {
                curW += spaceW + wordW
            }
            idx += word.length + (if (wIdx < words.lastIndex) 1 else 0)
        }
        if (curStart < raw.length || lines.isEmpty()) {
            lines.add(curStart until raw.length.coerceAtLeast(curStart + 1))
        }
        return FixedMeasuredParagraph(
            lineTops = IntArray(lines.size) { it * lineHeight },
            lineBottoms = IntArray(lines.size) { (it + 1) * lineHeight },
            lineStarts = IntArray(lines.size) { lines[it].first.coerceAtMost(raw.length) },
            lineEnds = IntArray(lines.size) { (lines[it].last + 1).coerceAtMost(raw.length) },
        )
    }
}

class DeterministicTestMeasurer(
    private val averageCharWidthFactor: Float = 0.54f,
) : ParagraphMeasurer {

    override fun measureIntrinsicWidthPx(text: RichText, style: BlockTextStyle): Int {
        val raw = text.plainText
        if (raw.isEmpty()) return 0
        val charWidthPx = (style.textSizePx * averageCharWidthFactor).coerceAtLeast(4f)
        var maxLineChars = 0
        var cur = 0
        for (ch in raw) {
            if (ch == '\n') {
                if (cur > maxLineChars) maxLineChars = cur
                cur = 0
            } else {
                cur++
            }
        }
        if (cur > maxLineChars) maxLineChars = cur
        return ceil(maxLineChars * charWidthPx).toInt().coerceAtLeast(0)
    }

    override fun measure(request: MeasureRequest): MeasuredParagraph {
        val text = request.text.plainText
        val charWidthPx = (request.style.textSizePx * averageCharWidthFactor).coerceAtLeast(4f)
        val maxCharsPerLine = (request.maxWidthPx / charWidthPx).toInt().coerceAtLeast(6)
        val lineHeightPx = ceil(request.style.textSizePx * request.style.lineHeightMultiplier)
            .toInt()
            .coerceAtLeast(10)

        val lineRanges = ArrayList<IntRange>()
        if (text.isEmpty()) {
            lineRanges.add(0..0)
        } else {
            var pos = 0
            val len = text.length
            while (pos < len) {
                val nl = text.indexOf('\n', startIndex = pos)
                val hardLimit = minOf(len, pos + maxCharsPerLine)
                if (nl in pos until hardLimit) {
                    lineRanges.add(pos..(nl + 1))
                    pos = nl + 1
                    continue
                }
                if (hardLimit >= len) {
                    lineRanges.add(pos..len)
                    break
                }
                var breakAt = -1
                if (!request.style.isCodeBlock) {
                    for (k in hardLimit downTo (pos + 1)) {
                        if (text[k - 1] == ' ') {
                            breakAt = k
                            break
                        }
                    }
                }
                val end = if (breakAt > pos) breakAt else hardLimit
                lineRanges.add(pos..end)
                pos = end
            }
            if (lineRanges.isEmpty()) {
                lineRanges.add(0..len)
            }
        }

        return DeterministicMeasuredParagraph(
            ranges = lineRanges,
            lineHeightPx = lineHeightPx,
        )
    }

    private class DeterministicMeasuredParagraph(
        private val ranges: List<IntRange>,
        private val lineHeightPx: Int,
    ) : MeasuredParagraph {
        override val lineCount: Int = ranges.size
        override val totalHeightPx: Int = ranges.size * lineHeightPx
        override val renderHandle: Any? = null

        override fun getLineTop(line: Int): Int = line * lineHeightPx
        override fun getLineBottom(line: Int): Int = (line + 1) * lineHeightPx
        override fun getLineCharStart(line: Int): Int = ranges[line].first
        override fun getLineCharEnd(line: Int): Int = ranges[line].last
    }
}

object ReaderTestFixtures {
    fun makeValidPngHeader(width: Int, height: Int): ByteArray {
        val out = ByteArrayOutputStream()
        out.write(byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A))
        out.write(byteArrayOf(0x00, 0x00, 0x00, 0x0D))
        out.write("IHDR".toByteArray(StandardCharsets.US_ASCII))
        out.write(
            byteArrayOf(
                (width ushr 24).toByte(),
                (width ushr 16).toByte(),
                (width ushr 8).toByte(),
                width.toByte(),
                (height ushr 24).toByte(),
                (height ushr 16).toByte(),
                (height ushr 8).toByte(),
                height.toByte(),
            ),
        )
        out.write(byteArrayOf(8, 2, 0, 0, 0, 0, 0, 0, 0))
        return out.toByteArray()
    }

    fun makeValidGif89a(
        width: Int,
        height: Int,
        frameCount: Int = 2,
        includeNetscapeLoop: Boolean = frameCount > 1,
        extraFrame1PaddingSubBlocks: Int = 0,
    ): ByteArray {
        require(frameCount >= 1)
        val out = ByteArrayOutputStream()
        out.write("GIF89a".toByteArray(StandardCharsets.US_ASCII))
        // Logical Screen Descriptor: width LE, height LE, GCT flag (2 colors = 6 bytes), bg=0, aspect=0
        out.write(
            byteArrayOf(
                (width and 0xFF).toByte(),
                ((width ushr 8) and 0xFF).toByte(),
                (height and 0xFF).toByte(),
                ((height ushr 8) and 0xFF).toByte(),
                0x80.toByte(),
                0x00,
                0x00,
            ),
        )
        // Global Color Table (white, black)
        out.write(byteArrayOf(0xFF.toByte(), 0xFF.toByte(), 0xFF.toByte(), 0x00, 0x00, 0x00))
        if (includeNetscapeLoop) {
            out.write(byteArrayOf(0x21, 0xFF.toByte(), 0x0B))
            out.write("NETSCAPE2.0".toByteArray(StandardCharsets.US_ASCII))
            out.write(byteArrayOf(0x03, 0x01, 0x00, 0x00, 0x00))
        }
        val padBlock = ByteArray(255) { 0x55 }
        for (f in 0 until frameCount) {
            // Graphic Control Extension
            out.write(byteArrayOf(0x21, 0xF9.toByte(), 0x04, 0x00, 0x08, 0x00, 0x00, 0x00))
            // Image Descriptor
            out.write(
                byteArrayOf(
                    0x2C,
                    0x00,
                    0x00,
                    0x00,
                    0x00,
                    (width and 0xFF).toByte(),
                    ((width ushr 8) and 0xFF).toByte(),
                    (height and 0xFF).toByte(),
                    ((height ushr 8) and 0xFF).toByte(),
                    0x00,
                ),
            )
            // LZW min code size + minimal sub-block + optional padding on later frames + 0x00 terminator
            out.write(byteArrayOf(0x02, 0x02, 0x4C, 0x01))
            if (f >= 1 && extraFrame1PaddingSubBlocks > 0) {
                repeat(extraFrame1PaddingSubBlocks) {
                    out.write(255)
                    out.write(padBlock)
                }
            }
            out.write(0x00)
        }
        out.write(0x3B)
        return out.toByteArray()
    }

    fun openLargeMultiFrameGifStream(
        width: Int,
        height: Int,
        trailingBytes: Long,
    ): java.io.InputStream {
        // Build Frame 0 + Frame 1 header up to LZW sub-blocks, then stream `trailingBytes` without allocating 12 MB RAM
        val twoFrame = makeValidGif89a(width = width, height = height, frameCount = 2)
        // Strip final 0x00 + 0x3B from Frame 1 so virtual tail continues Frame 1 LZW sub-blocks
        val prefix = twoFrame.copyOf(twoFrame.size - 2)
        return object : java.io.InputStream() {
            private var prefixPos = 0
            private var tailRemaining = trailingBytes
            private var emittedTerminator = false
            private var emittedTrailer = false

            override fun read(): Int {
                if (prefixPos < prefix.size) {
                    return prefix[prefixPos++].toInt() and 0xFF
                }
                if (tailRemaining > 0L) {
                    tailRemaining--
                    return 0x42
                }
                if (!emittedTerminator) {
                    emittedTerminator = true
                    return 0x00
                }
                if (!emittedTrailer) {
                    emittedTrailer = true
                    return 0x3B
                }
                return -1
            }

            override fun read(b: ByteArray, off: Int, len: Int): Int {
                if (len == 0) return 0
                if (prefixPos < prefix.size) {
                    val n = minOf(len, prefix.size - prefixPos)
                    System.arraycopy(prefix, prefixPos, b, off, n)
                    prefixPos += n
                    return n
                }
                if (tailRemaining > 0L) {
                    val n = minOf(len.toLong(), tailRemaining).toInt()
                    java.util.Arrays.fill(b, off, off + n, 0x42.toByte())
                    tailRemaining -= n
                    return n
                }
                val single = read()
                if (single < 0) return -1
                b[off] = single.toByte()
                return 1
            }
        }
    }

    fun makeValidWebpVp8x(
        width: Int,
        height: Int,
        animated: Boolean,
    ): ByteArray {
        val bytes = ByteArray(30)
        "RIFF".toByteArray(StandardCharsets.US_ASCII).copyInto(bytes, 0)
        bytes[4] = 22
        "WEBP".toByteArray(StandardCharsets.US_ASCII).copyInto(bytes, 8)
        "VP8X".toByteArray(StandardCharsets.US_ASCII).copyInto(bytes, 12)
        bytes[16] = 10
        bytes[20] = if (animated) 0x02 else 0x00
        val wMinus1 = (width - 1).coerceAtLeast(0)
        val hMinus1 = (height - 1).coerceAtLeast(0)
        bytes[24] = (wMinus1 and 0xFF).toByte()
        bytes[25] = ((wMinus1 ushr 8) and 0xFF).toByte()
        bytes[26] = ((wMinus1 ushr 16) and 0xFF).toByte()
        bytes[27] = (hMinus1 and 0xFF).toByte()
        bytes[28] = ((hMinus1 ushr 8) and 0xFF).toByte()
        bytes[29] = ((hMinus1 ushr 16) and 0xFF).toByte()
        return bytes
    }

    fun writeZip(dest: File, entries: Map<String, ByteArray>) {
        dest.outputStream().use { out -> writeZip(out, entries) }
    }

    fun writeZip(dest: OutputStream, entries: Map<String, ByteArray>) {
        ZipOutputStream(dest).use { zos ->
            for ((name, bytes) in entries) {
                zos.putNextEntry(ZipEntry(name))
                zos.write(bytes)
                zos.closeEntry()
            }
        }
    }

    fun buildMinimalEpubEntries(
        title: String = "Test Book",
        author: String? = null,
        chapters: List<Pair<String, String>> = listOf("Chapter 1" to "<html><body><p>Body text.</p></body></html>"),
        includeNav: Boolean = chapters.size > 1,
        includeNcx: Boolean = false,
        coverBytes: ByteArray? = null,
        extraAssets: Map<String, Pair<String, ByteArray>> = emptyMap(),
        seriesName: String? = null,
        seriesIndex: Float? = null,
        useEpub3Series: Boolean = false,
    ): Map<String, ByteArray> {
        val entries = LinkedHashMap<String, ByteArray>()
        entries["META-INF/container.xml"] =
            """<container><rootfiles><rootfile full-path="content.opf"/></rootfiles></container>""".toByteArray()

        val manifestItems = ArrayList<String>()
        val spineRefs = ArrayList<String>()

        if (coverBytes != null) {
            manifestItems += """<item id="cov" href="cover.png" media-type="image/png" properties="cover-image"/>"""
            entries["cover.png"] = coverBytes
        }
        extraAssets.entries.forEachIndexed { idx, (path, mediaAndBytes) ->
            manifestItems += """<item id="asset_$idx" href="$path" media-type="${mediaAndBytes.first}"/>"""
            entries[path] = mediaAndBytes.second
        }
        if (includeNav) {
            manifestItems += """<item id="nav" href="nav.xhtml" media-type="application/xhtml+xml" properties="nav"/>"""
            val navItems = chapters.mapIndexed { idx, (chTitle, _) ->
                """<li><a href="ch${idx + 1}.xhtml">$chTitle</a></li>"""
            }.joinToString("")
            entries["nav.xhtml"] = """
                <html xmlns:epub="http://www.idpf.org/2007/ops"><body>
                  <nav epub:type="toc"><ol>$navItems</ol></nav>
                </body></html>
            """.trimIndent().toByteArray()
        }
        if (includeNcx) {
            manifestItems += """<item id="ncx" href="toc.ncx" media-type="application/x-dtbncx+xml"/>"""
            val navPoints = chapters.mapIndexed { idx, (chTitle, _) ->
                """<navPoint id="n${idx + 1}" playOrder="${idx + 1}"><navLabel><text>$chTitle</text></navLabel><content src="ch${idx + 1}.xhtml"/></navPoint>"""
            }.joinToString("")
            entries["toc.ncx"] = """<ncx><navMap>$navPoints</navMap></ncx>""".toByteArray()
        }

        chapters.forEachIndexed { idx, (_, xhtml) ->
            val id = "c${idx + 1}"
            val href = "ch${idx + 1}.xhtml"
            manifestItems += """<item id="$id" href="$href" media-type="application/xhtml+xml"/>"""
            spineRefs += """<itemref idref="$id"/>"""
            entries[href] = xhtml.toByteArray()
        }

        val authorXml = author?.let { "<dc:creator>$it</dc:creator>" } ?: ""
        val seriesXml = if (!seriesName.isNullOrBlank()) {
            if (useEpub3Series) {
                buildString {
                    append("""<meta property="belongs-to-collection" id="series_col">$seriesName</meta>""")
                    append("""<meta refines="#series_col" property="collection-type">series</meta>""")
                    if (seriesIndex != null) {
                        append("""<meta refines="#series_col" property="group-position">$seriesIndex</meta>""")
                    }
                }
            } else {
                buildString {
                    append("""<meta name="calibre:series" content="$seriesName"/>""")
                    if (seriesIndex != null) {
                        append("""<meta name="calibre:series_index" content="$seriesIndex"/>""")
                    }
                }
            }
        } else {
            ""
        }
        val spineAttr = if (includeNcx) """ toc="ncx"""" else ""
        entries["content.opf"] = """
            <package version="3.0">
              <metadata><dc:title>$title</dc:title>$authorXml$seriesXml</metadata>
              <manifest>${manifestItems.joinToString("\n")}</manifest>
              <spine$spineAttr>${spineRefs.joinToString("")}</spine>
            </package>
        """.trimIndent().toByteArray()

        return entries
    }

    fun writeMinimalEpub(
        dest: File,
        title: String = "Test Book",
        author: String? = null,
        chapters: List<Pair<String, String>> = listOf("Chapter 1" to "<html><body><p>Body text.</p></body></html>"),
        includeNav: Boolean = chapters.size > 1,
        includeNcx: Boolean = false,
        coverBytes: ByteArray? = null,
        extraAssets: Map<String, Pair<String, ByteArray>> = emptyMap(),
        seriesName: String? = null,
        seriesIndex: Float? = null,
        useEpub3Series: Boolean = false,
    ): File {
        writeZip(
            dest,
            buildMinimalEpubEntries(
                title = title,
                author = author,
                chapters = chapters,
                includeNav = includeNav,
                includeNcx = includeNcx,
                coverBytes = coverBytes,
                extraAssets = extraAssets,
                seriesName = seriesName,
                seriesIndex = seriesIndex,
                useEpub3Series = useEpub3Series,
            ),
        )
        return dest
    }

    fun minimalEpubBytes(
        title: String = "Test Book",
        author: String? = null,
        chapters: List<Pair<String, String>> = listOf("Chapter 1" to "<html><body><p>Body text.</p></body></html>"),
        includeNav: Boolean = chapters.size > 1,
        includeNcx: Boolean = false,
        coverBytes: ByteArray? = null,
        extraAssets: Map<String, Pair<String, ByteArray>> = emptyMap(),
        seriesName: String? = null,
        seriesIndex: Float? = null,
        useEpub3Series: Boolean = false,
    ): ByteArray {
        val out = ByteArrayOutputStream()
        writeZip(
            out,
            buildMinimalEpubEntries(
                title = title,
                author = author,
                chapters = chapters,
                includeNav = includeNav,
                includeNcx = includeNcx,
                coverBytes = coverBytes,
                extraAssets = extraAssets,
                seriesName = seriesName,
                seriesIndex = seriesIndex,
                useEpub3Series = useEpub3Series,
            ),
        )
        return out.toByteArray()
    }
}

const val DEFAULT_TEST_NOW_MS = 1_763_500_000_000L

val KOMPAKT_TEST_VIEWPORTS = listOf(
    650f,     // tall phone
    437.33f,  // KompaktPreview (533dp - header/footer)
    413.33f,  // Mudita Kompakt with status bar
    374.33f,  // Mudita Kompakt with sync banner
    365.33f,  // 3-button nav
)

internal class TestSyncHarness(
    tempDir: File,
    ioDispatcher: CoroutineDispatcher,
    val accountStore: InMemoryAccountStore = InMemoryAccountStore.readwiseLegacy("valid_token"),
    val documentDao: InMemoryReaderDocumentDao = InMemoryReaderDocumentDao(),
    val outboxDao: InMemoryOutboxDao = InMemoryOutboxDao(),
    val feedDirectoryDao: InMemoryFeedDirectoryDao = InMemoryFeedDirectoryDao(),
    val preferences: InMemoryAppPreferences = InMemoryAppPreferences(),
    val networkMonitor: FakeNetworkMonitor = FakeNetworkMonitor(
        NetworkState(isConnected = true, isUnmeteredWifi = true),
    ),
    val assetDownloader: FakeAssetDownloader = FakeAssetDownloader(),
    val feedBackend: FakeFeedBackend = FakeFeedBackend(),
    val laterBackend: FakeLaterBackend = FakeLaterBackend(docById = feedBackend.docById),
    val booksBackend: FakeBooksBackend = FakeBooksBackend(docById = feedBackend.docById),
    val backendRegistry: BackendRegistry = FakeBackendRegistry.readwiseOnly(
        feedBackend = feedBackend,
        laterBackend = laterBackend,
        booksBackend = booksBackend,
    ),
    val nowMs: () -> Long = { DEFAULT_TEST_NOW_MS },
    val sessionTracker: ReadingSessionTracker = ReadingSessionTracker(nowMs = nowMs),
    onAllTabsDisconnected: (() -> Unit)? = null,
    onFeedDisconnected: (() -> Unit)? = null,
    orphanCleanupScope: CoroutineScope? = null,
    val faviconCacheRepository: FaviconCacheRepository? = null,
    prefetchScope: CoroutineScope? = null,
    screenMetricsProvider: () -> DeviceScreenMetricsPx = { DeviceScreenMetricsPx.KOMPAKT_DEFAULT },
    canUpgradeFeedImagesOnWifi: () -> Boolean = {
        networkMonitor.networkStateFlow.value.let { it.isConnected && it.isUnmeteredWifi }
    },
    rssCacheConfig: RssOfflineCacheConfig = RssOfflineCacheConfig.DEFAULT,
    onOutboxPending: ((minLatencyMs: Long) -> Unit)? = null,
    onOutboxEmpty: (() -> Unit)? = null,
    onBooksDisconnected: (suspend () -> Unit)? = null,
    onBookPurged: (suspend (String) -> Unit)? = null,
    onPruneOrphanedBooks: (suspend (Set<String>) -> Unit)? = null,
    hasOrphanedBookSideData: (suspend () -> Boolean)? = null,
) {
    val filesDir: File = File(tempDir, "files").apply { mkdirs() }
    val cacheDir: File = File(tempDir, "cache").apply { mkdirs() }
    val coversDir: File = File(filesDir, "covers").apply { mkdirs() }

    val artworkRepository = MonochromeArtworkRepository(
        coversDir = coversDir,
        assetDownloader = assetDownloader,
        ioDispatcher = ioDispatcher,
        colorModeProvider = { preferences.nonEInkModeFlow.value },
    )
    val downloadManager = ContentDownloadManager(
        filesRootDir = filesDir,
        cacheRootDir = cacheDir,
        assetDownloader = assetDownloader,
        resolveBackend = { tab, accountId ->
            val account = accountStore.accountFor(accountId) ?: return@ContentDownloadManager null
            val provider = runCatching { backendRegistry.providerFor(account.provider) }.getOrNull()
                ?: return@ContentDownloadManager null
            ResolvedTabBackend(
                account = account,
                feedBackend = if (tab == TabSlot.FEED) provider.feedBackend() else null,
                laterBackend = if (tab == TabSlot.LATER) provider.laterBackend() else null,
                booksBackend = if (tab == TabSlot.BOOKS) provider.booksBackend() else null,
            )
        },
        documentDao = documentDao,
        artworkRepository = artworkRepository,
        ioDispatcher = ioDispatcher,
        nowMs = nowMs,
        faviconCacheRepository = faviconCacheRepository,
        screenMetricsProvider = screenMetricsProvider,
        canUpgradeFeedImagesOnWifi = canUpgradeFeedImagesOnWifi,
    )
    val syncCoordinator = SyncCoordinator(
        accountStore = accountStore,
        backendRegistry = backendRegistry,
        tabSyncStateStore = preferences,
        documentDao = documentDao,
        outboxDao = outboxDao,
        downloadManager = downloadManager,
        artworkRepository = artworkRepository,
        preferences = preferences,
        networkMonitor = networkMonitor,
        sessionTracker = sessionTracker,
        ioDispatcher = ioDispatcher,
        nowMs = nowMs,
        onAllTabsDisconnected = onAllTabsDisconnected,
        onFeedDisconnected = onFeedDisconnected,
        orphanCleanupScope = orphanCleanupScope,
        faviconCacheRepository = faviconCacheRepository,
        prefetchScope = prefetchScope,
        rssCacheConfig = rssCacheConfig,
        onOutboxPending = onOutboxPending,
        onOutboxEmpty = onOutboxEmpty,
        onBooksDisconnected = onBooksDisconnected,
        onBookPurged = onBookPurged,
        onPruneOrphanedBooks = onPruneOrphanedBooks,
        hasOrphanedBookSideData = hasOrphanedBookSideData,
        feedDirectoryDao = feedDirectoryDao,
    )
}

class InMemoryXRayApiKeyStore(initialKey: String? = null) : XRayApiKeyStore {
    @Volatile
    private var key: String? = initialKey?.trim()?.takeIf { it.isNotEmpty() }

    override fun getGeminiApiKey(): String? = key

    override fun setGeminiApiKey(apiKey: String?) {
        key = apiKey?.trim()?.takeIf { it.isNotEmpty() }
    }
}

class RecordingXRaySchedulerPort : XRayIndexSchedulerPort {
    data class ScheduleCall(val requiresUnmetered: Boolean, val requiresBatteryNotLow: Boolean)

    val scheduleCalls = ArrayList<ScheduleCall>()
    val cancelCalls = ArrayList<Boolean>()

    @Synchronized
    override fun schedule(requiresUnmetered: Boolean, requiresBatteryNotLow: Boolean) {
        scheduleCalls.add(ScheduleCall(requiresUnmetered, requiresBatteryNotLow))
    }

    @Synchronized
    override fun cancel(force: Boolean) {
        cancelCalls.add(force)
    }
}

class InMemoryXRayDao : XRayDao {
    private val lock = Any()
    private val bookStates = MutableStateFlow<Map<String, XRayBookStateEntity>>(emptyMap())
    private val blocks = LinkedHashMap<Pair<String, Int>, XRayBlockEntity>()
    private val entities = LinkedHashMap<Pair<String, String>, XRayEntityRow>()
    private val aliases = LinkedHashMap<Triple<String, String, String>, XRayEntityAliasRow>()
    private val deltas = LinkedHashMap<Triple<String, String, Int>, XRayEntityDeltaRow>()
    private val merges = LinkedHashMap<Triple<String, String, String>, XRayAliasMergeRow>()

    override fun observeBookState(docId: String): Flow<XRayBookStateEntity?> =
        bookStates.map { it[docId] }

    override fun observeAllBookStates(): Flow<List<XRayBookStateEntity>> =
        bookStates.map { map -> map.values.sortedByDescending { it.updatedAtMs } }

    override suspend fun getBookState(docId: String): XRayBookStateEntity? = synchronized(lock) {
        bookStates.value[docId]
    }

    override suspend fun getAllBookStates(): List<XRayBookStateEntity> = synchronized(lock) {
        bookStates.value.values.sortedByDescending { it.updatedAtMs }
    }

    override suspend fun getAllBookStateDocIds(): List<String> = synchronized(lock) {
        bookStates.value.keys.toList()
    }

    override suspend fun getPendingBookStates(): List<XRayBookStateEntity> = synchronized(lock) {
        bookStates.value.values
            .filter { it.status == "QUEUED" || it.status == "INDEXING" }
            .sortedWith(
                compareByDescending<XRayBookStateEntity> { it.requestedOnCellular }
                    .thenBy { it.updatedAtMs }
                    .thenBy { it.docId },
            )
    }

    override suspend fun hasAnyBookState(): Boolean = synchronized(lock) {
        bookStates.value.isNotEmpty()
    }

    override suspend fun insertBookStateIfAbsent(state: XRayBookStateEntity): Long = synchronized(lock) {
        if (bookStates.value.containsKey(state.docId)) return -1L
        bookStates.value = bookStates.value + (state.docId to state)
        1L
    }

    override suspend fun updateBookState(state: XRayBookStateEntity) = synchronized(lock) {
        if (bookStates.value.containsKey(state.docId)) {
            bookStates.value = bookStates.value + (state.docId to state)
        }
    }

    override suspend fun updateBookStatus(
        docId: String,
        status: String,
        lastError: String?,
        updatedAtMs: Long,
    ) = synchronized(lock) {
        val cur = bookStates.value[docId] ?: return
        bookStates.value = bookStates.value + (
            docId to cur.copy(status = status, lastError = lastError, updatedAtMs = updatedAtMs)
        )
    }

    override suspend fun updateBookQueueState(
        docId: String,
        status: String,
        modelId: String,
        requestedOnCellular: Boolean,
        targetBlocks: Int?,
        lastError: String?,
        updatedAtMs: Long,
    ) = synchronized(lock) {
        val cur = bookStates.value[docId] ?: return
        bookStates.value = bookStates.value + (
            docId to cur.copy(
                status = status,
                modelId = modelId,
                requestedOnCellular = requestedOnCellular,
                targetBlocks = targetBlocks,
                lastError = lastError,
                updatedAtMs = updatedAtMs,
            )
        )
    }

    override suspend fun updateBookTargetBlocks(
        docId: String,
        targetBlocks: Int?,
        updatedAtMs: Long,
    ) = synchronized(lock) {
        val cur = bookStates.value[docId] ?: return
        bookStates.value = bookStates.value + (
            docId to cur.copy(
                targetBlocks = targetBlocks,
                updatedAtMs = updatedAtMs,
            )
        )
    }

    override suspend fun updateBookProgress(
        docId: String,
        completedBlocks: Int,
        status: String,
        targetBlocks: Int?,
        lastError: String?,
        updatedAtMs: Long,
    ) = synchronized(lock) {
        val cur = bookStates.value[docId] ?: return
        bookStates.value = bookStates.value + (
            docId to cur.copy(
                completedBlocks = completedBlocks,
                status = status,
                targetBlocks = targetBlocks,
                lastError = lastError,
                updatedAtMs = updatedAtMs,
            )
        )
    }

    override suspend fun getBlocks(docId: String): List<XRayBlockEntity> = synchronized(lock) {
        blocks.values.filter { it.docId == docId }.sortedBy { it.blockIndex }
    }

    override suspend fun getCompletedBlocksUpTo(docId: String, cutoffExclusive: Int): List<XRayBlockEntity> =
        synchronized(lock) {
            blocks.values
                .filter { it.docId == docId && it.blockIndex < cutoffExclusive && it.blockSummary != null }
                .sortedBy { it.blockIndex }
        }

    override suspend fun insertBlocks(blocks: List<XRayBlockEntity>) = synchronized(lock) {
        for (b in blocks) {
            this.blocks[b.docId to b.blockIndex] = b
        }
    }

    override suspend fun updateBlockSummary(
        docId: String,
        blockIndex: Int,
        blockSummary: String,
        storySoFar: String?,
    ) = synchronized(lock) {
        val key = docId to blockIndex
        val cur = blocks[key] ?: return
        blocks[key] = cur.copy(blockSummary = blockSummary, storySoFar = storySoFar)
    }

    override suspend fun getEntities(docId: String): List<XRayEntityRow> = synchronized(lock) {
        entities.values
            .filter { it.docId == docId }
            .sortedWith(compareBy<XRayEntityRow> { it.firstBlockIndex }.thenBy { it.entityId })
    }

    override suspend fun getEntitiesUpTo(docId: String, cutoffExclusive: Int): List<XRayEntityRow> =
        getEntities(docId).filter { it.firstBlockIndex < cutoffExclusive }

    override suspend fun insertEntitiesIgnore(entities: List<XRayEntityRow>) = synchronized(lock) {
        for (e in entities) {
            this.entities.putIfAbsent(e.docId to e.entityId, e)
        }
    }

    override suspend fun getAliases(docId: String): List<XRayEntityAliasRow> = synchronized(lock) {
        aliases.values
            .filter { it.docId == docId }
            .sortedWith(compareBy<XRayEntityAliasRow> { it.firstBlockIndex }.thenBy { it.aliasLower })
    }

    override suspend fun getAliasesUpTo(docId: String, cutoffExclusive: Int): List<XRayEntityAliasRow> =
        getAliases(docId).filter { it.firstBlockIndex < cutoffExclusive }

    override suspend fun insertAliasesIgnore(aliases: List<XRayEntityAliasRow>) = synchronized(lock) {
        for (a in aliases) {
            this.aliases.putIfAbsent(Triple(a.docId, a.entityId, a.aliasLower), a)
        }
    }

    override suspend fun getDeltas(docId: String): List<XRayEntityDeltaRow> = synchronized(lock) {
        deltas.values
            .filter { it.docId == docId }
            .sortedWith(compareBy<XRayEntityDeltaRow> { it.blockIndex }.thenBy { it.entityId })
    }

    override suspend fun getDeltasUpTo(docId: String, cutoffExclusive: Int): List<XRayEntityDeltaRow> =
        getDeltas(docId).filter { it.blockIndex < cutoffExclusive }

    override suspend fun insertDeltas(deltas: List<XRayEntityDeltaRow>) = synchronized(lock) {
        for (d in deltas) {
            this.deltas[Triple(d.docId, d.entityId, d.blockIndex)] = d
        }
    }

    override suspend fun getAliasMerges(docId: String): List<XRayAliasMergeRow> = synchronized(lock) {
        merges.values
            .filter { it.docId == docId }
            .sortedWith(compareBy<XRayAliasMergeRow> { it.revealedAtBlock }.thenBy { it.sourceEntityId })
    }

    override suspend fun getAliasMergesUpTo(docId: String, cutoffExclusive: Int): List<XRayAliasMergeRow> =
        getAliasMerges(docId).filter { it.revealedAtBlock < cutoffExclusive }

    override suspend fun insertAliasMergesIgnore(merges: List<XRayAliasMergeRow>) = synchronized(lock) {
        for (m in merges) {
            this.merges.putIfAbsent(Triple(m.docId, m.sourceEntityId, m.targetEntityId), m)
        }
    }

    override suspend fun deleteAliasMergesForDoc(docId: String) = synchronized(lock) {
        merges.keys.removeIf { it.first == docId }
        Unit
    }

    override suspend fun deleteDeltasForDoc(docId: String) = synchronized(lock) {
        deltas.keys.removeIf { it.first == docId }
        Unit
    }

    override suspend fun deleteAliasesForDoc(docId: String) = synchronized(lock) {
        aliases.keys.removeIf { it.first == docId }
        Unit
    }

    override suspend fun deleteEntitiesForDoc(docId: String) = synchronized(lock) {
        entities.keys.removeIf { it.first == docId }
        Unit
    }

    override suspend fun deleteBlocksForDoc(docId: String) = synchronized(lock) {
        blocks.keys.removeIf { it.first == docId }
        Unit
    }

    override suspend fun deleteBookStateForDoc(docId: String) = synchronized(lock) {
        bookStates.value = bookStates.value - docId
    }

    override suspend fun clearAllAliasMerges() = synchronized(lock) {
        merges.clear()
    }

    override suspend fun clearAllDeltas() = synchronized(lock) {
        deltas.clear()
    }

    override suspend fun clearAllAliases() = synchronized(lock) {
        aliases.clear()
    }

    override suspend fun clearAllEntities() = synchronized(lock) {
        entities.clear()
    }

    override suspend fun clearAllBlocks() = synchronized(lock) {
        blocks.clear()
    }

    override suspend fun clearAllBookStates() = synchronized(lock) {
        bookStates.value = emptyMap()
    }

    override suspend fun getCompletedBlockCount(): Int = synchronized(lock) {
        blocks.values.count { it.blockSummary != null }
    }

    override suspend fun getTotalEntityCount(): Int = synchronized(lock) {
        entities.size
    }

    override suspend fun getEstimatedTextBytes(): Long = synchronized(lock) {
        val blockBytes = blocks.values.sumOf {
            it.title.toByteArray(StandardCharsets.UTF_8).size.toLong() +
                (it.blockSummary?.toByteArray(StandardCharsets.UTF_8)?.size ?: 0).toLong() +
                (it.storySoFar?.toByteArray(StandardCharsets.UTF_8)?.size ?: 0).toLong()
        }
        val entityBytes = entities.values.sumOf { it.canonicalName.toByteArray(StandardCharsets.UTF_8).size.toLong() }
        val aliasBytes = aliases.values.sumOf { it.alias.toByteArray(StandardCharsets.UTF_8).size.toLong() }
        val deltaBytes = deltas.values.sumOf {
            it.bioSnapshot.toByteArray(StandardCharsets.UTF_8).size.toLong() +
                it.eventInBlock.toByteArray(StandardCharsets.UTF_8).size.toLong()
        }
        blockBytes + entityBytes + aliasBytes + deltaBytes
    }
}

class InMemoryReadingSessionHistoryDao : ReadingSessionHistoryDao {
    private val lock = Any()
    private val nextId = AtomicLong(1L)
    private val rows = ArrayList<ReadingSessionHistoryEntity>()

    override suspend fun insert(session: ReadingSessionHistoryEntity): Long = synchronized(lock) {
        val assigned = if (session.id > 0L) session.id else nextId.getAndIncrement()
        rows.add(session.copy(id = assigned))
        assigned
    }

    override suspend fun getRecentForDoc(docId: String, limit: Int): List<ReadingSessionHistoryEntity> =
        synchronized(lock) {
            rows.filter { it.docId == docId }
                .sortedWith(compareByDescending<ReadingSessionHistoryEntity> { it.endTimeMs }.thenByDescending { it.id })
                .take(limit)
        }

    override suspend fun getDistinctDocIds(): List<String> = synchronized(lock) {
        rows.map { it.docId }.distinct()
    }

    override suspend fun hasAnySessions(): Boolean = synchronized(lock) {
        rows.isNotEmpty()
    }

    override suspend fun deleteByDocId(docId: String) = synchronized(lock) {
        rows.removeAll { it.docId == docId }
        Unit
    }

    override suspend fun deleteByDocIdsBatch(docIds: List<String>) = synchronized(lock) {
        val set = docIds.toSet()
        rows.removeAll { it.docId in set }
        Unit
    }

    override suspend fun clearAll() = synchronized(lock) {
        rows.clear()
    }
}

class FakeXRayLlmClient(
    var onTestConnection: suspend (apiKey: String, modelId: String) -> String = { _, modelId -> modelId },
    var onListModels: suspend (apiKey: String) -> List<XRayAvailableModel> = { emptyList() },
    var onIndexBlock: suspend (
        blockIndex: Int,
        blockTitle: String,
        blockText: String,
        priorSummaries: List<String>,
        priorStorySoFar: String?,
        activeEntities: List<XRayLlmActiveEntitySeed>,
    ) -> XRayLlmBlockResult = { blockIndex, blockTitle, _, _, _, _ ->
        XRayLlmBlockResult(
            blockSummary = "Summary of $blockTitle (#$blockIndex).",
            storySoFar = "Story through #$blockIndex.",
            entityDeltas = emptyList(),
            aliasMerges = emptyList(),
        )
    },
    var onRefineRecap: suspend (excerptLabel: String, excerptText: String) -> String = { label, _ ->
        "Refined recap for $label"
    },
    var onExplain: suspend (term: String, excerpts: List<String>) -> String = { term, _ ->
        "Explanation for $term"
    },
) : XRayLlmClient {
    val indexedBlockIndices = ArrayList<Int>()
    val observedPriorSummariesByBlock = LinkedHashMap<Int, List<String>>()
    val observedPriorStoryByBlock = LinkedHashMap<Int, String?>()
    val observedActiveSeedsByBlock = LinkedHashMap<Int, List<XRayLlmActiveEntitySeed>>()
    val observedCompactRosterByBlock = LinkedHashMap<Int, List<XRayLlmCompactEntitySeed>>()
    val observedIncludeStorySoFarByBlock = LinkedHashMap<Int, Boolean>()
    val observedPriorStoryThroughBlockByBlock = LinkedHashMap<Int, Int?>()
    val observedKnownEntityIdsByBlock = LinkedHashMap<Int, Set<String>>()
    val observedThinkingLevels = ArrayList<XRayThinkingLevel>()
    val observedApiKeys = ArrayList<String>()

    override suspend fun testConnection(
        apiKey: String,
        modelId: String,
        thinkingLevel: XRayThinkingLevel,
    ): String {
        observedThinkingLevels.add(thinkingLevel)
        return onTestConnection(apiKey, modelId)
    }

    override suspend fun listModels(apiKey: String): List<XRayAvailableModel> =
        onListModels(apiKey)

    override suspend fun indexBlock(
        apiKey: String,
        modelId: String,
        bookTitle: String,
        bookAuthor: String?,
        blockIndex: Int,
        totalBlocks: Int,
        blockTitle: String,
        blockText: String,
        priorBlockSummaries: List<String>,
        priorStorySoFar: String?,
        activeEntities: List<XRayLlmActiveEntitySeed>,
        deadlineEpochMs: Long?,
        compactEntityRoster: List<XRayLlmCompactEntitySeed>,
        includeStorySoFar: Boolean,
        knownEntityIds: Set<String>,
        thinkingLevel: XRayThinkingLevel,
        priorStorySoFarThroughBlockIndex: Int?,
    ): XRayLlmBlockResult {
        indexedBlockIndices.add(blockIndex)
        observedApiKeys.add(apiKey)
        observedPriorSummariesByBlock[blockIndex] = priorBlockSummaries
        observedPriorStoryByBlock[blockIndex] = priorStorySoFar
        observedActiveSeedsByBlock[blockIndex] = activeEntities
        observedCompactRosterByBlock[blockIndex] = compactEntityRoster
        observedIncludeStorySoFarByBlock[blockIndex] = includeStorySoFar
        observedPriorStoryThroughBlockByBlock[blockIndex] = priorStorySoFarThroughBlockIndex
        observedKnownEntityIdsByBlock[blockIndex] = knownEntityIds
        observedThinkingLevels.add(thinkingLevel)
        return onIndexBlock(blockIndex, blockTitle, blockText, priorBlockSummaries, priorStorySoFar, activeEntities)
    }

    override suspend fun refineRecap(
        apiKey: String,
        modelId: String,
        bookTitle: String,
        bookAuthor: String?,
        priorStorySoFar: String?,
        excerptLabel: String,
        excerptText: String,
        thinkingLevel: XRayThinkingLevel,
    ): String {
        observedThinkingLevels.add(thinkingLevel)
        return onRefineRecap(excerptLabel, excerptText)
    }

    override suspend fun explainFromExcerpts(
        apiKey: String,
        modelId: String,
        bookTitle: String,
        bookAuthor: String?,
        term: String,
        priorExcerpts: List<String>,
        currentPageContext: String?,
        thinkingLevel: XRayThinkingLevel,
    ): String {
        observedThinkingLevels.add(thinkingLevel)
        return onExplain(term, priorExcerpts)
    }
}
