package com.epod.reader.testutil

import com.epod.eink.preview.KompaktPreviewMode
import com.epod.eink.system.LauncherIconStyle
import com.epod.eink.system.NetworkMonitor
import com.epod.eink.system.NetworkState
import com.epod.eink.ui.font.EInkFontCatalog
import com.epod.eink.ui.font.EInkFontSelection
import com.epod.eink.ui.font.EInkFontWeight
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
import com.epod.reader.backends.common.isLocalOrPrivateHost
import com.epod.reader.backends.common.maskReadwiseToken
import com.epod.reader.backends.common.sanitizeReadwiseToken
import com.epod.reader.backends.common.sha256Hex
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
import com.epod.reader.data.AppPreferences
import com.epod.reader.data.BookSeriesMetadataUpdate
import com.epod.reader.data.BookShelfFilter
import com.epod.reader.data.BookSortOption
import com.epod.reader.data.BookStatus
import com.epod.reader.data.BookViewMode
import com.epod.reader.data.ContentDownloadManager
import com.epod.reader.data.DocumentKinds
import com.epod.reader.data.DocumentLocations
import com.epod.reader.data.HomeTabKey
import com.epod.reader.data.InlineHtmlUpdate
import com.epod.reader.data.LocalCoverUpdate
import com.epod.reader.data.MonochromeArtworkRepository
import com.epod.reader.data.OutboxDao
import com.epod.reader.data.OutboxMutationEntity
import com.epod.reader.data.ReaderDocumentDao
import com.epod.reader.data.ReaderDocumentEntity
import com.epod.reader.data.ReadingPaceTracker
import com.epod.reader.data.ReadingSessionTracker
import com.epod.reader.data.ResolvedTabBackend
import com.epod.reader.data.SyncCoordinator
import com.epod.reader.data.TabAccountPair
import com.epod.reader.data.TabOutboxCount
import com.epod.reader.engine.DisplayConfigBucket
import com.epod.reader.engine.MarginPreset
import com.epod.reader.engine.MeasureRequest
import com.epod.reader.engine.MeasuredParagraph
import com.epod.reader.engine.ParagraphMeasurer
import com.epod.reader.engine.ReaderFontFamily
import com.epod.reader.engine.ReaderFooterMetricMode
import com.epod.reader.engine.ReaderFormatting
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

class InMemoryAccountStore(
    initialSnapshot: AccountStoreSnapshot = readwiseLegacySnapshot(),
) : AccountStore {
    private val mutex = Mutex()
    private val _stateFlow = MutableStateFlow(normalizeTestSnapshot(initialSnapshot))
    override val stateFlow: StateFlow<AccountStoreSnapshot> = _stateFlow.asStateFlow()

    private val _accountsFlow = MutableStateFlow(_stateFlow.value.accounts)
    override val accountsFlow: StateFlow<List<AccountRecord>> = _accountsFlow.asStateFlow()

    private val _tabBindingsFlow = MutableStateFlow(_stateFlow.value.tabBindings)
    override val tabBindingsFlow: StateFlow<Map<TabSlot, AccountId?>> = _tabBindingsFlow.asStateFlow()

    val markNeedsReauthCalls = ArrayList<Pair<AccountId, Boolean>>()

    override fun bindingFor(tab: TabSlot): AccountId? =
        _stateFlow.value.tabBindings[tab]

    override fun accountFor(accountId: AccountId): AccountRecord? =
        _stateFlow.value.accounts.firstOrNull { it.id == accountId }

    override fun accountsForProvider(provider: ProviderType): List<AccountRecord> =
        _stateFlow.value.accounts.filter { it.provider == provider }

    override fun hasAnyConfiguredTab(): Boolean =
        _stateFlow.value.tabBindings.values.any { it != null }

    override fun hasPendingLegacyResidualWipe(): Boolean =
        _stateFlow.value.pendingLegacyResidualWipe

    override fun isLocalCleartextOriginAllowed(scheme: String, host: String, port: Int): Boolean =
        scheme.equals("http", ignoreCase = true) && isLocalOriginAllowed("http", host, port)

    override fun isLocalOriginAllowed(scheme: String, host: String, port: Int): Boolean {
        val normalizedScheme = scheme.trim().lowercase()
        if (normalizedScheme != "http" && normalizedScheme != "https") return false
        val normalizedHost = host.trim().trimStart('[').trimEnd(']').lowercase()
        if (!isLocalOrPrivateHost(normalizedHost)) return false
        return _stateFlow.value.accounts.any { record ->
            val creds = record.credentials as? AuthCredentials.GReaderAuth ?: return@any false
            val url = creds.serverBaseUrl.toHttpUrlOrNull() ?: return@any false
            url.scheme.equals(normalizedScheme, ignoreCase = true) &&
                url.host.equals(normalizedHost, ignoreCase = true) &&
                url.port == port
        }
    }

    override suspend fun initializeAndMigrate(legacySource: LegacyReadwiseMigrationSource?) {
        mutex.withLock {
            if (_stateFlow.value.legacyMigrationDone) return
            publish(_stateFlow.value.copy(legacyMigrationDone = true))
        }
    }

    override suspend fun clearPendingLegacyResidualWipe() {
        mutex.withLock {
            if (_stateFlow.value.pendingLegacyResidualWipe) {
                publish(_stateFlow.value.copy(pendingLegacyResidualWipe = false))
            }
        }
    }

    override suspend fun upsertAndBindAccount(
        account: AccountRecord,
        bindToTab: TabSlot?,
    ): AccountRecord = mutex.withLock {
        val current = _stateFlow.value
        val existing = current.accounts.firstOrNull { it.id == account.id }
        val normalizedCreds = normalizeCredentials(account.credentials)
        val saved = account.copy(
            credentials = normalizedCreds,
            useBareLocalIds = existing?.useBareLocalIds ?: account.useBareLocalIds,
        )
        val nextAccounts = if (existing != null) {
            current.accounts.map { if (it.id == saved.id) saved else it }
        } else {
            current.accounts + saved
        }
        val nextBindings = LinkedHashMap(current.tabBindings)
        if (bindToTab != null) {
            nextBindings[bindToTab] = saved.id
        }
        publish(
            current.copy(
                legacyMigrationDone = true,
                accounts = nextAccounts,
                tabBindings = nextBindings,
            ),
        )
        saved
    }

    override suspend fun bindTab(tab: TabSlot, accountId: AccountId) {
        mutex.withLock {
            val current = _stateFlow.value
            val account = current.accounts.firstOrNull { it.id == accountId }
                ?: throw IllegalArgumentException("Unknown account: ${accountId.value}")
            require(tab in account.provider.supportedTabs)
            val nextBindings = LinkedHashMap(current.tabBindings)
            nextBindings[tab] = accountId
            publish(current.copy(tabBindings = nextBindings))
        }
    }

    override suspend fun unbindTab(tab: TabSlot) {
        mutex.withLock {
            val current = _stateFlow.value
            if (current.tabBindings[tab] == null) return
            val nextBindings = LinkedHashMap(current.tabBindings)
            nextBindings[tab] = null
            publish(current.copy(tabBindings = nextBindings))
        }
    }

    override suspend fun removeAccount(accountId: AccountId): Set<TabSlot> = mutex.withLock {
        val current = _stateFlow.value
        val unbound = LinkedHashSet<TabSlot>()
        val nextBindings = LinkedHashMap(current.tabBindings)
        for ((tab, boundId) in current.tabBindings) {
            if (boundId == accountId) {
                nextBindings[tab] = null
                unbound.add(tab)
            }
        }
        val nextAccounts = current.accounts.filterNot { it.id == accountId }
        val nextExtras = current.accountExtras - accountId.value
        publish(
            current.copy(
                accounts = nextAccounts,
                tabBindings = nextBindings,
                accountExtras = nextExtras,
            ),
        )
        unbound
    }

    override suspend fun updateCredentials(accountId: AccountId, newCredentials: AuthCredentials) {
        mutex.withLock {
            val current = _stateFlow.value
            val normalized = normalizeCredentials(newCredentials)
            val nextAccounts = current.accounts.map { acc ->
                if (acc.id == accountId) {
                    acc.copy(credentials = normalized, needsReauth = false)
                } else {
                    acc
                }
            }
            publish(current.copy(accounts = nextAccounts))
        }
    }

    override suspend fun markNeedsReauth(accountId: AccountId, needsReauth: Boolean) {
        markNeedsReauthCalls.add(accountId to needsReauth)
        mutex.withLock {
            val current = _stateFlow.value
            val nextAccounts = current.accounts.map { acc ->
                if (acc.id == accountId) acc.copy(needsReauth = needsReauth) else acc
            }
            publish(current.copy(accounts = nextAccounts))
        }
    }

    override fun getAccountExtrasJson(accountId: AccountId): String =
        _stateFlow.value.accountExtras[accountId.value] ?: "{}"

    override suspend fun setAccountExtrasJson(accountId: AccountId, extrasJson: String) {
        mutex.withLock {
            val current = _stateFlow.value
            publish(current.copy(accountExtras = current.accountExtras + (accountId.value to extrasJson)))
        }
    }

    private fun publish(next: AccountStoreSnapshot) {
        val normalized = normalizeTestSnapshot(next)
        _stateFlow.value = normalized
        _accountsFlow.value = normalized.accounts
        _tabBindingsFlow.value = normalized.tabBindings
    }

    companion object {
        val LEGACY_ACCOUNT_ID = AccountId("readwise_legacy")

        fun readwiseLegacyRecord(
            token: String = "valid_token",
            id: AccountId = LEGACY_ACCOUNT_ID,
            needsReauth: Boolean = false,
            useBareLocalIds: Boolean = true,
        ): AccountRecord {
            val clean = sanitizeReadwiseToken(token)
            return AccountRecord(
                id = id,
                provider = ProviderType.READWISE,
                displayLabel = maskReadwiseToken(clean),
                credentials = AuthCredentials.ReadwiseToken(
                    token = clean,
                    tokenSha256 = sha256Hex(clean),
                ),
                needsReauth = needsReauth,
                useBareLocalIds = useBareLocalIds,
            )
        }

        fun readwiseLegacySnapshot(
            token: String = "valid_token",
            id: AccountId = LEGACY_ACCOUNT_ID,
        ): AccountStoreSnapshot {
            val record = readwiseLegacyRecord(token = token, id = id, useBareLocalIds = true)
            return AccountStoreSnapshot(
                version = 1,
                legacyMigrationDone = true,
                accounts = listOf(record),
                tabBindings = mapOf(
                    TabSlot.FEED to record.id,
                    TabSlot.LATER to record.id,
                    TabSlot.BOOKS to record.id,
                ),
            )
        }

        fun readwiseLegacy(
            token: String = "valid_token",
            id: AccountId = LEGACY_ACCOUNT_ID,
        ): InMemoryAccountStore = InMemoryAccountStore(readwiseLegacySnapshot(token, id))

        fun empty(): InMemoryAccountStore = InMemoryAccountStore(
            AccountStoreSnapshot(
                version = 1,
                legacyMigrationDone = true,
                accounts = emptyList(),
                tabBindings = TabSlot.entries.associateWith { null },
            ),
        )

        fun singleAccount(
            account: AccountRecord,
            vararg boundTabs: TabSlot,
        ): InMemoryAccountStore = InMemoryAccountStore(
            AccountStoreSnapshot(
                version = 1,
                legacyMigrationDone = true,
                accounts = listOf(account),
                tabBindings = TabSlot.entries.associateWith { tab ->
                    if (tab in boundTabs) account.id else null
                },
            ),
        )

        private fun normalizeCredentials(creds: AuthCredentials): AuthCredentials = when (creds) {
            is AuthCredentials.ReadwiseToken -> {
                val clean = sanitizeReadwiseToken(creds.token)
                creds.copy(
                    token = clean,
                    tokenSha256 = creds.tokenSha256.ifBlank { sha256Hex(clean) },
                )
            }
            else -> creds
        }

        private fun normalizeTestSnapshot(snap: AccountStoreSnapshot): AccountStoreSnapshot {
            val byId = snap.accounts.associateBy { it.id }
            val normalizedBindings = TabSlot.entries.associateWith { tab ->
                val candidate = snap.tabBindings[tab]
                if (candidate != null && byId[candidate]?.let { tab in it.provider.supportedTabs } == true) {
                    candidate
                } else {
                    null
                }
            }
            return snap.copy(tabBindings = normalizedBindings)
        }
    }
}

class FakeNetworkMonitor(
    initialState: NetworkState = NetworkState(isConnected = true, isUnmeteredWifi = true),
) : NetworkMonitor {
    private val _networkStateFlow = MutableStateFlow(initialState)
    override val networkStateFlow: StateFlow<NetworkState> = _networkStateFlow.asStateFlow()

    fun setState(isConnected: Boolean, isUnmeteredWifi: Boolean = isConnected) {
        _networkStateFlow.value = NetworkState(
            isConnected = isConnected,
            isUnmeteredWifi = isConnected && isUnmeteredWifi,
        )
    }
}

class InMemoryAppPreferences(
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
    readingFontSelections: Map<HomeTabKey, EInkFontSelection> = emptyMap(),
    fontFamily: ReaderFontFamily = ReaderFontFamily.SERIF,
    fontSizeSp: Int = AppPreferences.DEFAULT_FONT_SIZE_SP,
    lineHeightMultiplier: Float = AppPreferences.DEFAULT_LINE_HEIGHT,
    marginPreset: MarginPreset = MarginPreset.SMALL,
    justified: Boolean = ReaderFormatting.DEFAULT_JUSTIFIED,
    formattingByBucket: Map<DisplayConfigBucket, ReaderFormatting> = emptyMap(),
    footerMetricModes: Map<HomeTabKey, ReaderFooterMetricMode> = emptyMap(),
    footerMetricMode: ReaderFooterMetricMode = ReaderFooterMetricMode.PAGES_LEFT_IN_BOOK,
    readerPaginationEnabled: Map<HomeTabKey, Boolean> = emptyMap(),
    kompaktPreviewMode: KompaktPreviewMode = KompaktPreviewMode.OFF,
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
) : AppPreferences {

    private val _tabSyncStates = LinkedHashMap<TabSlot, TabSyncState>(tabSyncStates)

    private val clampedSize = fontSizeSp.coerceIn(AppPreferences.MIN_FONT_SIZE_SP, AppPreferences.MAX_FONT_SIZE_SP)
    private val clampedLineHeight = ReaderFormatting.normalizeLineHeight(lineHeightMultiplier)

    private val _nightModeSettingFlow = MutableStateFlow(nightModeSetting)
    private val _launcherIconStyleFlow = MutableStateFlow(launcherIconStyle)
    private val _darkAppIconFlow = MutableStateFlow(launcherIconStyle == LauncherIconStyle.BLACK)
    private val _wifiOnlyDownloadsFlow = MutableStateFlow(wifiOnlyDownloads)
    private val _postSessionsToFeedFlow = MutableStateFlow(postSessionsToFeed)
    private val _selectedHomeTabFlow = MutableStateFlow(selectedHomeTab)
    private val _nonEInkModeFlow = MutableStateFlow(nonEInkMode)
    private val _lightColorThemeFlow = MutableStateFlow(lightColorTheme)
    private val _darkColorThemeFlow = MutableStateFlow(darkColorTheme)
    private val _uiFontSelectionFlow = MutableStateFlow(uiFontSelection)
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
    private val _readerPaginationEnabledFlow = MutableStateFlow(
        HomeTabKey.entries.associateWith { tab -> readerPaginationEnabled[tab] ?: false },
    )
    private val _kompaktPreviewModeFlow = MutableStateFlow(kompaktPreviewMode)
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

    override val nightModeSettingFlow: StateFlow<NightModeSetting> = _nightModeSettingFlow.asStateFlow()
    override val darkAppIconFlow: StateFlow<Boolean> = _darkAppIconFlow.asStateFlow()
    override val launcherIconStyleFlow: StateFlow<LauncherIconStyle> = _launcherIconStyleFlow.asStateFlow()
    override val wifiOnlyDownloadsFlow: StateFlow<Boolean> = _wifiOnlyDownloadsFlow.asStateFlow()
    override val postSessionsToFeedFlow: StateFlow<Boolean> = _postSessionsToFeedFlow.asStateFlow()
    override val selectedHomeTabFlow: StateFlow<HomeTabKey> = _selectedHomeTabFlow.asStateFlow()
    override val nonEInkModeFlow: StateFlow<Boolean> = _nonEInkModeFlow.asStateFlow()
    override val lightColorThemeFlow: StateFlow<LightColorTheme> = _lightColorThemeFlow.asStateFlow()
    override val darkColorThemeFlow: StateFlow<DarkColorTheme> = _darkColorThemeFlow.asStateFlow()
    override val uiFontSelectionFlow: StateFlow<EInkFontSelection> = _uiFontSelectionFlow.asStateFlow()
    override val readingFontSelectionsFlow: StateFlow<Map<HomeTabKey, EInkFontSelection>> =
        _readingFontSelectionsFlow.asStateFlow()
    override val fontFamilyFlow: StateFlow<ReaderFontFamily> = _fontFamilyFlow.asStateFlow()
    override val formattingByBucketFlow: StateFlow<Map<DisplayConfigBucket, ReaderFormatting>> =
        _formattingByBucketFlow.asStateFlow()
    override val footerMetricModesFlow: StateFlow<Map<HomeTabKey, ReaderFooterMetricMode>> =
        _footerMetricModesFlow.asStateFlow()
    override val readerPaginationEnabledFlow: StateFlow<Map<HomeTabKey, Boolean>> =
        _readerPaginationEnabledFlow.asStateFlow()
    override val kompaktPreviewModeFlow: StateFlow<KompaktPreviewMode> = _kompaktPreviewModeFlow.asStateFlow()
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

    override fun setNightModeSetting(setting: NightModeSetting) {
        _nightModeSettingFlow.value = setting
    }

    override fun setDarkAppIcon(darkIcon: Boolean) {
        setLauncherIconStyle(if (darkIcon) LauncherIconStyle.BLACK else LauncherIconStyle.WHITE)
    }

    override fun setLauncherIconStyle(style: LauncherIconStyle) {
        _launcherIconStyleFlow.value = style
        _darkAppIconFlow.value = style == LauncherIconStyle.BLACK
    }

    override fun setWifiOnlyDownloads(wifiOnly: Boolean) {
        _wifiOnlyDownloadsFlow.value = wifiOnly
    }

    override fun setPostSessionsToFeed(postToFeed: Boolean) {
        _postSessionsToFeedFlow.value = postToFeed
    }

    override fun setSelectedHomeTab(tab: HomeTabKey) {
        _selectedHomeTabFlow.value = tab
    }

    override fun setNonEInkMode(enabled: Boolean) {
        _nonEInkModeFlow.value = enabled
    }

    override fun setLightColorTheme(theme: LightColorTheme) {
        _lightColorThemeFlow.value = theme
    }

    override fun setDarkColorTheme(theme: DarkColorTheme) {
        _darkColorThemeFlow.value = theme
    }

    override fun setUiFontSelection(selection: EInkFontSelection) {
        _uiFontSelectionFlow.value = selection.normalized(EInkFontCatalog.DEFAULT_UI_FONT_ID)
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

    override fun setReaderPaginationEnabled(itemType: HomeTabKey, enabled: Boolean) {
        _readerPaginationEnabledFlow.value = _readerPaginationEnabledFlow.value + (itemType to enabled)
    }

    override fun setKompaktPreviewMode(mode: KompaktPreviewMode) {
        _kompaktPreviewModeFlow.value = mode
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

    @Synchronized
    override fun resetSyncState() {
        _postSessionsToFeedFlow.value = false
        persistedBookSessionJson = null
        _tabSyncStates.clear()
        _lastSyncEpochMsFlow.value = null
        _lastReadBookIdFlow.value = null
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
            map.values
                .filter {
                    it.tabSlot == TabSlot.LATER.name &&
                        it.kind == DocumentKinds.ARTICLE &&
                        it.location == location
                }
                .sortedWith(
                    compareByDescending<ReaderDocumentEntity> { it.sortTimestampMs }
                        .thenBy { it.id },
                )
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

    open override suspend fun updateSeenStateBatch(ids: List<String>, isSeen: Boolean) {
        require(ids.size <= 999) { "SQLite bind variable limit exceeded (${ids.size} > 999)" }
        if (ids.isEmpty()) return
        val idSet = ids.toHashSet()
        state.update { current ->
            val next = LinkedHashMap(current)
            for (id in idSet) {
                val cur = next[id] ?: continue
                next[id] = cur.copy(isSeen = isSeen)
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
) : ParagraphMeasurer {
    val capturedRequests = ArrayList<MeasureRequest>()
    val callCount: Int get() = capturedRequests.size

    override fun measure(request: MeasureRequest): MeasuredParagraph {
        capturedRequests.add(request)
        return delegate.measure(request)
    }
}

class DeterministicTestMeasurer(
    private val averageCharWidthFactor: Float = 0.54f,
) : ParagraphMeasurer {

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

fun testGReaderAccount(
    id: String = "greader_1",
    needsReauth: Boolean = false,
    preset: GReaderPreset = GReaderPreset.FRESHRSS,
    username: String = "reader",
    authToken: String = "greader_tok",
): AccountRecord = AccountRecord(
    id = AccountId(id),
    provider = ProviderType.GREADER,
    displayLabel = "$username (${preset.label})",
    serverHost = "rss.example.com",
    credentials = AuthCredentials.GReaderAuth(
        preset = preset,
        serverBaseUrl = "https://rss.example.com",
        username = username,
        password = "secret",
        authToken = authToken,
    ),
    needsReauth = needsReauth,
    useBareLocalIds = false,
)

fun testNormalizedDocument(
    remoteId: String,
    tabSlot: TabSlot = TabSlot.LATER,
    location: NormalizedArticleLocation = when (tabSlot) {
        TabSlot.FEED -> NormalizedArticleLocation.FEED
        else -> NormalizedArticleLocation.LATER
    },
    title: String = "Test Document $remoteId",
    author: String = "",
    sourceName: String = "",
    summary: String = "",
    wordCount: Int = 100,
    readingMinutes: Int = 1,
    coverUrl: String? = null,
    sourceUrl: String? = "https://example.com/$remoteId",
    htmlContent: String? = null,
    isFullTextContent: Boolean = true,
    extractedContentUrl: String? = null,
    isSeen: Boolean = false,
    readingProgress: Float = 0f,
    isFavorite: Boolean = false,
    remoteUpdatedAtMs: Long = 0L,
    addedAtMs: Long = 0L,
    publishedAtMs: Long = 0L,
    lastMovedAtMs: Long = 0L,
    opaqueTagsJson: String = "[]",
    feedId: String? = null,
    feedHomeUrl: String? = null,
    sourceIconUrl: String? = null,
): NormalizedDocument = NormalizedDocument(
    remoteId = remoteId,
    tabSlot = tabSlot,
    location = location,
    title = title,
    author = author,
    sourceName = sourceName,
    summary = summary,
    wordCount = wordCount,
    readingMinutes = readingMinutes,
    coverUrl = coverUrl,
    sourceUrl = sourceUrl,
    htmlContent = htmlContent,
    isFullTextContent = isFullTextContent,
    extractedContentUrl = extractedContentUrl,
    isSeen = isSeen,
    readingProgress = readingProgress,
    isFavorite = isFavorite,
    remoteUpdatedAtMs = remoteUpdatedAtMs,
    addedAtMs = addedAtMs,
    publishedAtMs = publishedAtMs,
    lastMovedAtMs = lastMovedAtMs,
    opaqueTagsJson = opaqueTagsJson,
    feedId = feedId,
    feedHomeUrl = feedHomeUrl,
    sourceIconUrl = sourceIconUrl,
)

fun testNormalizedBook(
    remoteDocId: String,
    remoteBookId: String? = remoteDocId,
    shelf: NormalizedBookShelf? = NormalizedBookShelf.WANT_TO_READ,
    location: NormalizedArticleLocation = when (shelf) {
        NormalizedBookShelf.FINISHED,
        NormalizedBookShelf.DID_NOT_FINISH,
        -> NormalizedArticleLocation.ARCHIVE
        else -> NormalizedArticleLocation.LATER
    },
    title: String = "Book $remoteDocId",
    author: String = "",
    wordCount: Int = 10_000,
    readingMinutes: Int = 40,
    pageCount: Int = 100,
    coverUrl: String? = null,
    rawDownloadUrl: String? = null,
    readingProgress: Float = 0f,
    isFavorite: Boolean = false,
    remoteUpdatedAtMs: Long = 0L,
    addedAtMs: Long = 0L,
    lastActivityAtMs: Long = 0L,
    opaqueTagsJson: String = "[]",
): NormalizedBook = NormalizedBook(
    remoteDocId = remoteDocId,
    remoteBookId = remoteBookId,
    shelf = shelf,
    location = location,
    title = title,
    author = author,
    wordCount = wordCount,
    readingMinutes = readingMinutes,
    pageCount = pageCount,
    coverUrl = coverUrl,
    rawDownloadUrl = rawDownloadUrl,
    readingProgress = readingProgress,
    isFavorite = isFavorite,
    remoteUpdatedAtMs = remoteUpdatedAtMs,
    addedAtMs = addedAtMs,
    lastActivityAtMs = lastActivityAtMs,
    opaqueTagsJson = opaqueTagsJson,
)

class FakeAssetDownloader(
    val binaryAssets: MutableMap<String, ByteArray> = mutableMapOf(),
    val streamProviders: MutableMap<String, () -> InputStream> = mutableMapOf(),
    val failDownloadStatusByUrl: MutableMap<String, Int> = mutableMapOf(),
    var fetchRangeHandler: (suspend (url: String, rangeHeader: String, maxBytes: Int, account: AccountRecord?, includeAuth: Boolean) -> RangeBytesResult?)? = null,
    var serveRangeFromBinaryAssets: Boolean = false,
) : AssetDownloader {
    val lastFetchIncludeAuthByUrl = HashMap<String, Boolean>()
    val lastFetchAccountByUrl = HashMap<String, AccountRecord?>()
    val lastFetchAcceptHeaderByUrl = HashMap<String, String?>()
    val streamedBytesReadByUrl = HashMap<String, Long>()
    val rangeRequests = ArrayList<Triple<String, String, Boolean>>()

    private fun statusException(status: Int, url: String): BackendException = when (status) {
        401 -> BackendException.Unauthorized(401, "Unauthorized ($status): $url")
        429 -> BackendException.RateLimited(null, "Rate limited ($status): $url")
        400, 403, 404, 413 -> BackendException.PermanentProtocol(status, "Protocol error ($status): $url")
        else -> BackendException.TransientServer(status, "Server error ($status): $url")
    }

    override suspend fun fetchRawBytes(
        url: String,
        maxBytes: Int,
        account: AccountRecord?,
        includeAccountAuthIfSameOrigin: Boolean,
    ): ByteArray {
        lastFetchIncludeAuthByUrl[url] = includeAccountAuthIfSameOrigin
        lastFetchAccountByUrl[url] = account
        failDownloadStatusByUrl[url]?.let { status -> throw statusException(status, url) }
        return binaryAssets[url] ?: throw BackendException.PermanentProtocol(404, "Not found: $url")
    }

    override suspend fun fetchRangeBytes(
        url: String,
        rangeHeader: String,
        maxBytes: Int,
        account: AccountRecord?,
        includeAccountAuthIfSameOrigin: Boolean,
    ): RangeBytesResult? {
        rangeRequests.add(Triple(url, rangeHeader, includeAccountAuthIfSameOrigin))
        lastFetchIncludeAuthByUrl[url] = includeAccountAuthIfSameOrigin
        lastFetchAccountByUrl[url] = account
        fetchRangeHandler?.let { return it(url, rangeHeader, maxBytes, account, includeAccountAuthIfSameOrigin) }
        if (!serveRangeFromBinaryAssets) return null
        val bytes = binaryAssets[url] ?: throw BackendException.PermanentProtocol(404, "Not found: $url")
        val range = rangeHeader.removePrefix("bytes=").trim()
        val dash = range.indexOf('-')
        if (dash < 0) return null
        val startStr = range.substring(0, dash)
        val endStr = range.substring(dash + 1)
        val total = bytes.size
        val (start, endInclusive) = if (startStr.isEmpty()) {
            val suffix = endStr.toIntOrNull()?.coerceAtLeast(1) ?: return null
            maxOf(0, total - suffix) to (total - 1)
        } else {
            val s = startStr.toIntOrNull() ?: return null
            val e = if (endStr.isEmpty()) total - 1 else minOf(total - 1, endStr.toIntOrNull() ?: return null)
            s to e
        }
        if (start >= total || start > endInclusive) return null
        val slice = bytes.copyOfRange(start, endInclusive + 1)
        return if (slice.size > maxBytes) null else RangeBytesResult(206, slice, total.toLong())
    }

    override suspend fun <T> streamRemoteAsset(
        url: String,
        account: AccountRecord?,
        includeAccountAuthIfSameOrigin: Boolean,
        acceptHeader: String?,
        block: (InputStream) -> T,
    ): T {
        lastFetchIncludeAuthByUrl[url] = includeAccountAuthIfSameOrigin
        lastFetchAccountByUrl[url] = account
        lastFetchAcceptHeaderByUrl[url] = acceptHeader
        val rawStream = streamProviders[url]?.invoke()
            ?: binaryAssets[url]?.inputStream()
            ?: throw BackendException.PermanentProtocol(404, "Not found: $url")
        val counting = CountingInputStream(rawStream)
        return try {
            counting.use(block)
        } finally {
            streamedBytesReadByUrl[url] = counting.bytesRead
        }
    }

    override suspend fun downloadToFile(
        url: String,
        destFile: File,
        resumePartFile: File,
        maxBytes: Long,
        account: AccountRecord?,
        includeAccountAuthIfSameOrigin: Boolean,
        acceptHeader: String?,
    ): File {
        lastFetchIncludeAuthByUrl[url] = includeAccountAuthIfSameOrigin
        lastFetchAccountByUrl[url] = account
        lastFetchAcceptHeaderByUrl[url] = acceptHeader
        failDownloadStatusByUrl[url]?.let { status ->
            throw statusException(status, url)
        }
        val bytes = binaryAssets[url] ?: throw BackendException.PermanentProtocol(404, "Missing fixture: $url")
        if (bytes.size.toLong() > maxBytes) {
            resumePartFile.delete()
            throw java.io.IOException("Download exceeds maxBytes")
        }
        destFile.parentFile?.mkdirs()
        resumePartFile.parentFile?.mkdirs()
        resumePartFile.writeBytes(bytes)
        resumePartFile.copyTo(destFile, overwrite = true)
        resumePartFile.delete()
        return destFile
    }

    private class CountingInputStream(
        private val delegate: InputStream,
    ) : InputStream() {
        var bytesRead: Long = 0L
            private set

        override fun read(): Int {
            val v = delegate.read()
            if (v >= 0) bytesRead++
            return v
        }

        override fun read(b: ByteArray, off: Int, len: Int): Int {
            val n = delegate.read(b, off, len)
            if (n > 0) bytesRead += n
            return n
        }

        override fun close() {
            delegate.close()
        }
    }
}

internal fun paginateFakeNormalized(
    items: List<NormalizedDocument>,
    pageSize: Int,
    cursor: String?,
    invalidCursors: Map<String, Int> = emptyMap(),
): RemotePageBatch<NormalizedDocument> {
    if (cursor != null) {
        invalidCursors[cursor]?.let { status ->
            throw BackendException.PermanentProtocol(status, "Invalid cursor: $cursor")
        }
    }
    val effectivePageSize = pageSize.coerceAtLeast(1)
    val startIndex = if (cursor.isNullOrBlank()) {
        0
    } else if (cursor.startsWith("cursor_after_")) {
        val anchorId = cursor.removePrefix("cursor_after_")
        val idx = items.indexOfFirst { it.remoteId == anchorId }
        if (idx < 0) {
            throw BackendException.PermanentProtocol(400, "Stale cursor: $cursor")
        }
        idx + 1
    } else {
        throw BackendException.PermanentProtocol(400, "Malformed cursor: $cursor")
    }
    val slice = if (startIndex >= items.size) {
        emptyList()
    } else {
        items.subList(startIndex, minOf(items.size, startIndex + effectivePageSize))
    }
    val nextCursor = if (startIndex + slice.size < items.size && slice.isNotEmpty()) {
        "cursor_after_${slice.last().remoteId}"
    } else {
        null
    }
    return RemotePageBatch(
        items = slice,
        nextCursor = nextCursor,
        reportedTotal = items.size,
    )
}

val TEST_READWISE_FEED_CAPS = BackendCapabilities(
    supportsRemoteProgressSync = true,
    canMoveFromFeedInPlace = true,
    supportsManualFullTextFetch = false,
    supportsReadingSessions = false,
    supportsLoadMoreHistory = true,
    supportsArchive = true,
    supportsFavorites = true,
    supportsFavicons = false,
    supportsSaveUrl = false,
)

val TEST_READWISE_LATER_CAPS = BackendCapabilities(
    supportsRemoteProgressSync = true,
    canMoveFromFeedInPlace = true,
    supportsManualFullTextFetch = false,
    supportsReadingSessions = false,
    supportsLoadMoreHistory = true,
    supportsArchive = true,
    supportsFavorites = true,
    supportsFavicons = false,
    supportsSaveUrl = true,
)

val TEST_READWISE_BOOKS_CAPS = BackendCapabilities(
    supportsRemoteProgressSync = true,
    canMoveFromFeedInPlace = false,
    supportsManualFullTextFetch = false,
    supportsReadingSessions = true,
    supportsLoadMoreHistory = false,
    supportsArchive = true,
    supportsFavorites = true,
    supportsFavicons = false,
    supportsSaveUrl = false,
)

open class FakeFeedBackend(
    override val capabilities: BackendCapabilities = TEST_READWISE_FEED_CAPS,
    var feedDocs: List<NormalizedDocument> = emptyList(),
    val docById: MutableMap<String, NormalizedDocument> = mutableMapOf(),
    val fullArticleById: MutableMap<String, ExtractedArticleContent> = mutableMapOf(),
    val failFetchIds: MutableSet<String> = mutableSetOf(),
    val deletedRemoteIds: MutableSet<String> = mutableSetOf(),
    val invalidCursors: MutableMap<String, Int> = mutableMapOf(),
    var feedPageSize: Int = 100,
    var authoritativeFeedInResult: Boolean? = null,
    var deletedOrMovedOutIds: Set<String> = emptySet(),
    var nextSyncWatermark: String? = null,
    var failSyncException: Exception? = null,
    var failBulkException: Exception? = null,
    var bulkSetSeenHandler: (suspend (List<String>, Boolean) -> BulkMutationOutcome)? = null,
    var onSyncFeedHook: (suspend (AccountRecord, TabSyncState?, Boolean, Long) -> Unit)? = null,
    var onLoadMoreFeedHook: (suspend (TabSyncState, Int) -> Unit)? = null,
    var onFetchDocumentHook: (suspend (String) -> Unit)? = null,
) : FeedBackend {
    data class FeedSyncCall(
        val accountId: AccountId,
        val watermark: String?,
        val forceFullSync: Boolean,
        val feedWindowCutoffMs: Long,
        val syncCycleId: String?,
        val sharedMinWatermark: String?,
    )

    val syncCalls = ArrayList<FeedSyncCall>()
    val bulkSetSeenCalls = ArrayList<Pair<List<String>, Boolean>>()
    val favoriteCalls = ArrayList<Triple<String, Boolean, String>>()
    val progressUpdates = ArrayList<Pair<String, Float>>()
    val fetchFullArticleCalls = ArrayList<Pair<String, String?>>()

    override suspend fun syncFeed(
        account: AccountRecord,
        syncState: TabSyncState?,
        forceFullSync: Boolean,
        feedWindowCutoffMs: Long,
        syncCycleId: String?,
        sharedMinWatermark: String?,
        includeRawBookUrlsInDelta: Boolean,
        onProgress: ((loaded: Int, total: Int) -> Unit)?,
    ): BackendSyncResult<NormalizedDocument> {
        syncCalls.add(
            FeedSyncCall(
                accountId = account.id,
                watermark = syncState?.lastSyncWatermark,
                forceFullSync = forceFullSync,
                feedWindowCutoffMs = feedWindowCutoffMs,
                syncCycleId = syncCycleId,
                sharedMinWatermark = sharedMinWatermark,
            ),
        )
        onSyncFeedHook?.invoke(account, syncState, forceFullSync, feedWindowCutoffMs)
        failSyncException?.let { throw it }

        val updatedAfterMs = syncState?.lastSyncWatermark
            ?.takeIf { !forceFullSync }
            ?.let(IsoTimestamps::parseEpochMs) ?: 0L
        val filtered = if (updatedAfterMs <= 0L) {
            feedDocs
        } else {
            feedDocs.filter { it.remoteUpdatedAtMs <= 0L || it.remoteUpdatedAtMs >= updatedAfterMs }
        }
        val batch = if (updatedAfterMs <= 0L) {
            paginateFakeNormalized(filtered, feedPageSize, cursor = null, invalidCursors = invalidCursors)
        } else {
            RemotePageBatch(items = filtered, nextCursor = null, reportedTotal = filtered.size)
        }
        onProgress?.invoke(batch.items.size, batch.reportedTotal)
        val isAuthoritative = authoritativeFeedInResult ?: forceFullSync
        return BackendSyncResult(
            items = batch.items,
            deletedOrMovedOutRemoteIds = deletedOrMovedOutIds,
            authoritativeLocations = if (isAuthoritative) setOf(NormalizedArticleLocation.FEED) else emptySet(),
            nextHistoryCursor = batch.nextCursor,
            historyInitialized = (updatedAfterMs <= 0L),
            historyExhausted = (updatedAfterMs <= 0L && batch.nextCursor == null),
            syncWatermarkIsoOrMs = nextSyncWatermark,
        )
    }

    override suspend fun loadMoreFeedHistory(
        account: AccountRecord,
        syncState: TabSyncState,
        knownRemoteIds: Set<String>,
        localFeedCount: Int,
    ): RemotePageBatch<NormalizedDocument> {
        onLoadMoreFeedHook?.invoke(syncState, localFeedCount)
        failSyncException?.let { throw it }
        val batch = paginateFakeNormalized(
            items = feedDocs,
            pageSize = feedPageSize,
            cursor = syncState.historyCursor,
            invalidCursors = invalidCursors,
        )
        return batch.copy(
            items = batch.items.filter { it.remoteId !in knownRemoteIds },
        )
    }

    override suspend fun bulkSetSeen(
        account: AccountRecord,
        remoteIds: List<String>,
        seen: Boolean,
    ): BulkMutationOutcome {
        failBulkException?.let { throw it }
        bulkSetSeenCalls.add(remoteIds.toList() to seen)
        bulkSetSeenHandler?.let { return it(remoteIds, seen) }
        return BulkMutationOutcome(succeededRemoteIds = remoteIds.toSet())
    }

    override suspend fun setFavorite(
        account: AccountRecord,
        remoteId: String,
        isFavorite: Boolean,
        knownOpaqueTagsJson: String,
    ): String? {
        failBulkException?.let { throw it }
        favoriteCalls.add(Triple(remoteId, isFavorite, knownOpaqueTagsJson))
        return knownOpaqueTagsJson
    }

    override suspend fun updateProgress(
        account: AccountRecord,
        remoteId: String,
        progress: Float,
    ) {
        progressUpdates.add(remoteId to progress)
    }

    override suspend fun fetchArticleHtml(
        account: AccountRecord,
        remoteId: String,
    ): NormalizedDocument? {
        onFetchDocumentHook?.invoke(remoteId)
        if (remoteId in deletedRemoteIds) {
            throw BackendException.Deleted(remoteId, "Deleted: $remoteId")
        }
        if (remoteId in failFetchIds) {
            throw BackendException.TransientServer(503, "Offline")
        }
        return docById[remoteId] ?: feedDocs.firstOrNull { it.remoteId == remoteId }
    }

    override suspend fun fetchFullArticleHtml(
        account: AccountRecord,
        remoteId: String,
        cachedExtractedUrl: String?,
    ): ExtractedArticleContent? {
        fetchFullArticleCalls.add(remoteId to cachedExtractedUrl)
        onFetchDocumentHook?.invoke(remoteId)
        if (remoteId in failFetchIds) {
            throw BackendException.TransientServer(503, "Failed full text fetch")
        }
        return fullArticleById[remoteId]
    }
}

open class FakeLaterBackend(
    override val capabilities: BackendCapabilities = TEST_READWISE_LATER_CAPS,
    var laterDocs: List<NormalizedDocument> = emptyList(),
    var archiveDocs: List<NormalizedDocument> = emptyList(),
    val docById: MutableMap<String, NormalizedDocument> = mutableMapOf(),
    val fullArticleById: MutableMap<String, ExtractedArticleContent> = mutableMapOf(),
    val failFetchIds: MutableSet<String> = mutableSetOf(),
    val deletedRemoteIds: MutableSet<String> = mutableSetOf(),
    val invalidCursors: MutableMap<String, Int> = mutableMapOf(),
    var archivePageSize: Int = 100,
    var authoritativeLocationsOverride: Set<NormalizedArticleLocation>? = null,
    var nextSyncWatermark: String? = null,
    var failSyncException: Exception? = null,
    var failMoveOrArchiveException: Exception? = null,
    var failSaveUrlException: Exception? = null,
    var failBulkException: Exception? = null,
    var saveUrlHandler: (suspend (String) -> SavedRemoteDoc)? = null,
    var bulkSetSeenHandler: (suspend (List<String>, Boolean) -> BulkMutationOutcome)? = null,
    var onSyncLaterHook: (suspend (AccountRecord, TabSyncState?, Boolean, Boolean) -> Unit)? = null,
    var onLoadMoreArchiveHook: (suspend (TabSyncState) -> Unit)? = null,
    var onFetchDocumentHook: (suspend (String) -> Unit)? = null,
) : LaterBackend {
    data class LaterSyncCall(
        val accountId: AccountId,
        val watermark: String?,
        val forceFullSync: Boolean,
        val includeHtmlContent: Boolean,
        val syncCycleId: String?,
        val sharedMinWatermark: String?,
    )

    val syncCalls = ArrayList<LaterSyncCall>()
    val savedUrls = ArrayList<String>()
    val movedToLaterCalls = ArrayList<Pair<String, Boolean>>()
    val archivedCalls = ArrayList<String>()
    val bulkSetSeenCalls = ArrayList<Pair<List<String>, Boolean>>()
    val favoriteCalls = ArrayList<Triple<String, Boolean, String>>()
    val progressUpdates = ArrayList<Pair<String, Float>>()
    val fetchFullArticleCalls = ArrayList<Pair<String, String?>>()

    override suspend fun syncLaterAndArchive(
        account: AccountRecord,
        syncState: TabSyncState?,
        forceFullSync: Boolean,
        includeHtmlContent: Boolean,
        syncCycleId: String?,
        sharedMinWatermark: String?,
        includeRawBookUrlsInDelta: Boolean,
        onProgress: ((loaded: Int, total: Int) -> Unit)?,
    ): BackendSyncResult<NormalizedDocument> {
        syncCalls.add(
            LaterSyncCall(
                accountId = account.id,
                watermark = syncState?.lastSyncWatermark,
                forceFullSync = forceFullSync,
                includeHtmlContent = includeHtmlContent,
                syncCycleId = syncCycleId,
                sharedMinWatermark = sharedMinWatermark,
            ),
        )
        onSyncLaterHook?.invoke(account, syncState, forceFullSync, includeHtmlContent)
        failSyncException?.let { throw it }

        val updatedAfterMs = syncState?.lastSyncWatermark
            ?.takeIf { !forceFullSync }
            ?.let(IsoTimestamps::parseEpochMs) ?: 0L
        val combined = if (updatedAfterMs <= 0L) {
            val archBatch = paginateFakeNormalized(
                items = archiveDocs,
                pageSize = archivePageSize,
                cursor = null,
                invalidCursors = invalidCursors,
            )
            val all = (laterDocs + archBatch.items).distinctBy { it.remoteId }
            onProgress?.invoke(all.size, laterDocs.size + archBatch.reportedTotal)
            return BackendSyncResult(
                items = all,
                authoritativeLocations = authoritativeLocationsOverride ?: setOf(
                    NormalizedArticleLocation.LATER,
                    NormalizedArticleLocation.ARCHIVE,
                ),
                nextHistoryCursor = archBatch.nextCursor,
                historyInitialized = true,
                historyExhausted = (archBatch.nextCursor == null),
                syncWatermarkIsoOrMs = nextSyncWatermark,
            )
        } else {
            (laterDocs + archiveDocs)
                .distinctBy { it.remoteId }
                .filter { it.remoteUpdatedAtMs <= 0L || it.remoteUpdatedAtMs >= updatedAfterMs }
        }
        onProgress?.invoke(combined.size, combined.size)
        return BackendSyncResult(
            items = combined,
            authoritativeLocations = authoritativeLocationsOverride ?: emptySet(),
            historyInitialized = false,
            syncWatermarkIsoOrMs = nextSyncWatermark,
        )
    }

    override suspend fun loadMoreArchive(
        account: AccountRecord,
        syncState: TabSyncState,
    ): RemotePageBatch<NormalizedDocument> {
        onLoadMoreArchiveHook?.invoke(syncState)
        failSyncException?.let { throw it }
        return paginateFakeNormalized(
            items = archiveDocs,
            pageSize = archivePageSize,
            cursor = syncState.historyCursor,
            invalidCursors = invalidCursors,
        )
    }

    override suspend fun saveUrl(
        account: AccountRecord,
        url: String,
        syncState: TabSyncState?,
    ): SavedRemoteDoc {
        val cleanUrl = PlainTextSanitizer.sanitizeHttpUrl(url)
            ?.takeIf { it.toHttpUrlOrNull()?.host?.isNotBlank() == true }
            ?: throw IllegalArgumentException("Invalid http(s) URL")
        failSaveUrlException?.let { throw it }
        savedUrls.add(cleanUrl)
        saveUrlHandler?.let { return it(cleanUrl) }
        val existing = (laterDocs + archiveDocs + docById.values)
            .firstOrNull { it.sourceUrl == cleanUrl }
        val resolvedId = existing?.remoteId ?: "saved_doc_${savedUrls.size}"
        return SavedRemoteDoc(
            remoteId = resolvedId,
            canonicalUrl = "https://read.readwise.io/read/$resolvedId",
            document = existing,
        )
    }

    override suspend fun moveToLater(
        account: AccountRecord,
        remoteId: String,
        fromFeedInPlace: Boolean,
    ) {
        failMoveOrArchiveException?.let { throw it }
        movedToLaterCalls.add(remoteId to fromFeedInPlace)
    }

    override suspend fun archiveArticle(
        account: AccountRecord,
        remoteId: String,
    ) {
        failMoveOrArchiveException?.let { throw it }
        archivedCalls.add(remoteId)
    }

    override suspend fun bulkSetSeen(
        account: AccountRecord,
        remoteIds: List<String>,
        seen: Boolean,
    ): BulkMutationOutcome {
        failBulkException?.let { throw it }
        bulkSetSeenCalls.add(remoteIds.toList() to seen)
        bulkSetSeenHandler?.let { return it(remoteIds, seen) }
        return BulkMutationOutcome(succeededRemoteIds = remoteIds.toSet())
    }

    override suspend fun setFavorite(
        account: AccountRecord,
        remoteId: String,
        isFavorite: Boolean,
        knownOpaqueTagsJson: String,
    ): String? {
        failBulkException?.let { throw it }
        favoriteCalls.add(Triple(remoteId, isFavorite, knownOpaqueTagsJson))
        return knownOpaqueTagsJson
    }

    override suspend fun updateProgress(
        account: AccountRecord,
        remoteId: String,
        progress: Float,
    ) {
        failMoveOrArchiveException?.let { throw it }
        progressUpdates.add(remoteId to progress)
    }

    override suspend fun fetchArticleHtml(
        account: AccountRecord,
        remoteId: String,
    ): NormalizedDocument? {
        onFetchDocumentHook?.invoke(remoteId)
        if (remoteId in deletedRemoteIds) {
            throw BackendException.Deleted(remoteId, "Deleted: $remoteId")
        }
        if (remoteId in failFetchIds) {
            throw BackendException.TransientServer(503, "Offline")
        }
        return docById[remoteId] ?: (laterDocs + archiveDocs).firstOrNull { it.remoteId == remoteId }
    }

    override suspend fun fetchFullArticleHtml(
        account: AccountRecord,
        remoteId: String,
        cachedExtractedUrl: String?,
    ): ExtractedArticleContent? {
        fetchFullArticleCalls.add(remoteId to cachedExtractedUrl)
        onFetchDocumentHook?.invoke(remoteId)
        if (remoteId in failFetchIds) {
            throw BackendException.TransientServer(503, "Failed full text fetch")
        }
        return fullArticleById[remoteId]
    }
}

open class FakeBooksBackend(
    override val capabilities: BackendCapabilities = TEST_READWISE_BOOKS_CAPS,
    var books: List<NormalizedBook> = emptyList(),
    val docById: MutableMap<String, NormalizedDocument> = mutableMapOf(),
    val rawDownloadUrlByDocId: MutableMap<String, String?> = mutableMapOf(),
    val preloadedRawBookUrls: MutableMap<String, String> = mutableMapOf(),
    val failFetchIds: MutableSet<String> = mutableSetOf(),
    val deletedRemoteIds: MutableSet<String> = mutableSetOf(),
    var isAuthoritativeOverride: Boolean? = null,
    var includesAllRawBookUrlsOverride: Boolean? = null,
    var isTruncatedOverride: Boolean = false,
    var deletedOrMovedOutIds: Set<String> = emptySet(),
    var nextSyncWatermark: String? = null,
    var failSyncException: Exception? = null,
    var failSetStatusException: Exception? = null,
    var failUpdateProgressException: Exception? = null,
    var failCreateSessionException: Exception? = null,
    var failSetFavoriteException: Exception? = null,
    var onSyncBooksHook: (suspend (AccountRecord, TabSyncState?, Boolean) -> Unit)? = null,
    var onFetchDocumentHook: (suspend (String) -> Unit)? = null,
    var refreshUrlHandler: (suspend (String) -> String?)? = null,
) : BooksBackend {
    data class BookStatusCall(
        val remoteDocId: String,
        val remoteBookId: String?,
        val title: String,
        val author: String?,
        val shelf: NormalizedBookShelf,
        val targetProgress: Float?,
        val finishedAtIso: String?,
    )

    val syncCalls = ArrayList<Triple<AccountId, String?, Boolean>>()
    val setBookStatusCalls = ArrayList<BookStatusCall>()
    val progressUpdates = ArrayList<Pair<String, Float>>()
    val favoriteCalls = ArrayList<Triple<String, Boolean, String>>()
    val recordedSessions = ArrayList<BookSessionRecord>()
    val refreshedUrlDocIds = ArrayList<String>()
    val preloadCalls = ArrayList<AccountId>()
    val clearedSessionCacheAccounts = ArrayList<AccountId>()
    private var nextBookId = 500

    override suspend fun syncBooks(
        account: AccountRecord,
        syncState: TabSyncState?,
        forceFullSync: Boolean,
        syncCycleId: String?,
        sharedMinWatermark: String?,
        includeRawBookUrlsInDelta: Boolean,
        onProgress: ((loaded: Int, total: Int) -> Unit)?,
    ): BackendSyncResult<NormalizedBook> {
        syncCalls.add(Triple(account.id, syncState?.lastSyncWatermark, forceFullSync))
        onSyncBooksHook?.invoke(account, syncState, forceFullSync)
        failSyncException?.let { throw it }

        val updatedAfterMs = syncState?.lastSyncWatermark
            ?.takeIf { !forceFullSync }
            ?.let(IsoTimestamps::parseEpochMs) ?: 0L
        val filtered = if (updatedAfterMs <= 0L) {
            books
        } else {
            books.filter { it.remoteUpdatedAtMs <= 0L || it.remoteUpdatedAtMs >= updatedAfterMs }
        }
        onProgress?.invoke(filtered.size, filtered.size)
        return BackendSyncResult(
            items = filtered,
            deletedOrMovedOutRemoteIds = deletedOrMovedOutIds,
            isAuthoritativeBookSnapshot = isAuthoritativeOverride ?: forceFullSync,
            isTruncatedBookSnapshot = isTruncatedOverride,
            includesAllRawBookUrls = includesAllRawBookUrlsOverride ?: false,
            syncWatermarkIsoOrMs = nextSyncWatermark,
        )
    }

    override suspend fun fetchBookMetadata(
        account: AccountRecord,
        remoteDocId: String,
    ): NormalizedBook? {
        onFetchDocumentHook?.invoke(remoteDocId)
        if (remoteDocId in deletedRemoteIds) {
            throw BackendException.Deleted(remoteDocId, "Deleted: $remoteDocId")
        }
        if (remoteDocId in failFetchIds) {
            throw BackendException.TransientServer(503, "Offline")
        }
        books.firstOrNull { it.remoteDocId == remoteDocId }?.let { return it }
        val doc = docById[remoteDocId] ?: return null
        return NormalizedBook(
            remoteDocId = doc.remoteId,
            remoteBookId = doc.remoteId,
            shelf = if (doc.location == NormalizedArticleLocation.ARCHIVE) {
                NormalizedBookShelf.FINISHED
            } else {
                NormalizedBookShelf.WANT_TO_READ
            },
            location = doc.location,
            title = doc.title,
            author = doc.author,
            wordCount = doc.wordCount,
            readingMinutes = doc.readingMinutes,
            coverUrl = doc.coverUrl,
            rawDownloadUrl = rawDownloadUrlByDocId[remoteDocId] ?: doc.sourceUrl,
            readingProgress = doc.readingProgress,
            isFavorite = doc.isFavorite,
            remoteUpdatedAtMs = doc.remoteUpdatedAtMs,
            addedAtMs = doc.addedAtMs,
            lastActivityAtMs = doc.lastMovedAtMs,
            opaqueTagsJson = doc.opaqueTagsJson,
        )
    }

    override suspend fun refreshBookDownloadUrl(
        account: AccountRecord,
        remoteDocId: String,
    ): String? {
        refreshedUrlDocIds.add(remoteDocId)
        onFetchDocumentHook?.invoke(remoteDocId)
        refreshUrlHandler?.let { return it(remoteDocId) }
        if (remoteDocId in deletedRemoteIds) {
            throw BackendException.Deleted(remoteDocId, "Deleted: $remoteDocId")
        }
        if (remoteDocId in failFetchIds) {
            throw BackendException.TransientServer(503, "Offline")
        }
        if (remoteDocId in rawDownloadUrlByDocId) {
            return rawDownloadUrlByDocId[remoteDocId]?.takeIf { it.isNotBlank() }
        }
        return (books.firstOrNull { it.remoteDocId == remoteDocId }?.rawDownloadUrl
            ?: docById[remoteDocId]?.sourceUrl)?.takeIf { it.isNotBlank() }
    }

    override suspend fun preloadRawBookUrls(account: AccountRecord): Map<String, String> {
        preloadCalls.add(account.id)
        return preloadedRawBookUrls.toMap()
    }

    override suspend fun setBookStatus(
        account: AccountRecord,
        remoteDocId: String,
        remoteBookId: String?,
        title: String,
        author: String?,
        shelf: NormalizedBookShelf,
        targetProgress: Float?,
        finishedAtIso: String?,
    ): String? {
        failSetStatusException?.let { throw it }
        setBookStatusCalls.add(
            BookStatusCall(
                remoteDocId = remoteDocId,
                remoteBookId = remoteBookId,
                title = title,
                author = author,
                shelf = shelf,
                targetProgress = targetProgress,
                finishedAtIso = finishedAtIso,
            ),
        )
        return remoteBookId ?: "${nextBookId++}"
    }

    override suspend fun updateBookProgress(
        account: AccountRecord,
        remoteDocId: String,
        progress: Float,
    ) {
        failUpdateProgressException?.let { throw it }
        progressUpdates.add(remoteDocId to progress)
    }

    override suspend fun setFavorite(
        account: AccountRecord,
        remoteDocId: String,
        isFavorite: Boolean,
        knownOpaqueTagsJson: String,
    ): String? {
        failSetFavoriteException?.let { throw it }
        favoriteCalls.add(Triple(remoteDocId, isFavorite, knownOpaqueTagsJson))
        return knownOpaqueTagsJson
    }

    override suspend fun recordReadingSession(
        account: AccountRecord,
        session: BookSessionRecord,
    ): String? {
        failCreateSessionException?.let { throw it }
        recordedSessions.add(session)
        return session.remoteBookId ?: "${nextBookId++}"
    }

    override fun clearSessionCache(accountId: AccountId) {
        clearedSessionCacheAccounts.add(accountId)
    }
}

class FakeBackendProvider(
    override val descriptor: BackendDescriptor,
    private val feed: FeedBackend? = null,
    private val later: LaterBackend? = null,
    private val books: BooksBackend? = null,
    var authHandler: suspend (AuthSubmission) -> AuthVerificationResult = { sub ->
        when (sub) {
            is AuthSubmission.Token -> {
                val clean = sanitizeReadwiseToken(sub.rawToken)
                AuthVerificationResult.Success(
                    displayLabel = maskReadwiseToken(clean),
                    serverHost = null,
                    credentials = AuthCredentials.ReadwiseToken(clean, sha256Hex(clean)),
                )
            }
            is AuthSubmission.Basic -> AuthVerificationResult.Success(
                displayLabel = sub.email,
                serverHost = "api.feedbin.com",
                credentials = AuthCredentials.FeedbinBasic(sub.email, sub.password),
            )
            is AuthSubmission.GReader -> AuthVerificationResult.Success(
                displayLabel = "${sub.username} (${sub.preset.label})",
                serverHost = sub.serverUrl.toHttpUrlOrNull()?.host,
                credentials = AuthCredentials.GReaderAuth(
                    preset = sub.preset,
                    serverBaseUrl = sub.serverUrl,
                    username = sub.username,
                    password = sub.password,
                    authToken = "auth_tok",
                ),
            )
        }
    },
) : ReaderBackendProvider {
    override suspend fun authenticate(input: AuthSubmission): AuthVerificationResult = authHandler(input)
    override fun feedBackend(): FeedBackend? = feed
    override fun laterBackend(): LaterBackend? = later
    override fun booksBackend(): BooksBackend? = books
}

class FakeBackendRegistry(
    providers: List<ReaderBackendProvider>,
) : BackendRegistry {
    private val byType = providers.associateBy { it.descriptor.provider }.toMutableMap()

    fun register(provider: ReaderBackendProvider) {
        byType[provider.descriptor.provider] = provider
    }

    override fun allDescriptors(): List<BackendDescriptor> =
        byType.values.map { it.descriptor }

    override fun descriptorsForTab(tab: TabSlot): List<BackendDescriptor> =
        allDescriptors().filter { tab in it.supportedTabs }

    override fun providerFor(type: ProviderType): ReaderBackendProvider =
        byType[type] ?: throw IllegalArgumentException("Unregistered provider: $type")

    companion object {
        fun readwiseOnly(
            feedBackend: FeedBackend,
            laterBackend: LaterBackend,
            booksBackend: BooksBackend,
            authHandler: (suspend (AuthSubmission) -> AuthVerificationResult)? = null,
        ): FakeBackendRegistry {
            val desc = BackendDescriptor(
                provider = ProviderType.READWISE,
                displayName = ProviderType.READWISE.displayName,
                supportedTabs = ProviderType.READWISE.supportedTabs,
                authSpec = AuthSpec.TokenAuth(
                    tokenLabel = "ACCESS TOKEN",
                    helperText = "https://readwise.io/access_token",
                    allowPasteButton = true,
                ),
                capabilitiesByTab = mapOf(
                    TabSlot.FEED to feedBackend.capabilities,
                    TabSlot.LATER to laterBackend.capabilities,
                    TabSlot.BOOKS to booksBackend.capabilities,
                ),
            )
            val provider = if (authHandler != null) {
                FakeBackendProvider(desc, feedBackend, laterBackend, booksBackend, authHandler)
            } else {
                FakeBackendProvider(desc, feedBackend, laterBackend, booksBackend)
            }
            return FakeBackendRegistry(listOf(provider))
        }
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

class TestSyncHarness(
    tempDir: File,
    ioDispatcher: CoroutineDispatcher,
    val accountStore: InMemoryAccountStore = InMemoryAccountStore.readwiseLegacy("valid_token"),
    val documentDao: InMemoryReaderDocumentDao = InMemoryReaderDocumentDao(),
    val outboxDao: InMemoryOutboxDao = InMemoryOutboxDao(),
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
    )
}
