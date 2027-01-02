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
import com.epod.common.isLocalOrPrivateHost
import com.epod.reader.backends.common.sanitizeToken
import com.epod.reader.backends.common.sha256Hex
import com.epod.reader.backends.readwise.maskReadwiseToken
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
import com.epod.reader.backends.model.FeedDirectorySnapshot
import com.epod.reader.backends.model.GReaderPreset
import com.epod.reader.backends.model.NormalizedArticleLocation
import com.epod.reader.backends.model.NormalizedBook
import com.epod.reader.backends.model.NormalizedBookShelf
import com.epod.reader.backends.model.NormalizedDocument
import com.epod.reader.backends.model.NormalizedFeed
import com.epod.reader.backends.model.NormalizedFeedFolder
import com.epod.reader.backends.model.ProviderType
import com.epod.reader.backends.model.RemotePageBatch
import com.epod.reader.backends.model.RemoteProgressState
import com.epod.reader.backends.model.SaveUrlMetadata
import com.epod.reader.backends.model.SavedRemoteDoc
import com.epod.reader.backends.model.SubscribeFeedResult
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
import com.epod.reader.data.prefs.HomeTabKey
import com.epod.reader.data.db.InlineHtmlUpdate
import com.epod.reader.data.db.LocalCoverUpdate
import com.epod.reader.data.content.MonochromeArtworkRepository
import com.epod.reader.data.db.OutboxDao
import com.epod.reader.data.db.OutboxMutationEntity
import com.epod.reader.data.db.ReaderDocumentDao
import com.epod.reader.data.db.ReaderDocumentEntity
import com.epod.reader.data.prefs.ReadingPaceTracker
import com.epod.reader.data.prefs.ReadingSessionTracker
import com.epod.reader.data.content.ResolvedTabBackend
import com.epod.reader.data.sync.SyncCoordinator
import com.epod.reader.data.db.TabAccountPair
import com.epod.reader.data.db.TabOutboxCount
import com.epod.reader.engine.model.DisplayConfigBucket
import com.epod.reader.engine.model.MarginPreset
import com.epod.reader.engine.model.MeasureRequest
import com.epod.reader.engine.model.MeasuredParagraph
import com.epod.reader.engine.model.ParagraphMeasurer
import com.epod.reader.engine.model.ReaderFontFamily
import com.epod.reader.engine.model.ReaderFooterMetricMode
import com.epod.reader.engine.model.ReaderFormatting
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


open class InMemoryAccountStore(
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
            val serverBaseUrl = when (val creds = record.credentials) {
                is AuthCredentials.GReaderAuth -> creds.serverBaseUrl
                is AuthCredentials.MinifluxAuth -> creds.serverBaseUrl
                else -> return@any false
            }
            val url = serverBaseUrl.toHttpUrlOrNull() ?: return@any false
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

    override suspend fun updateExistingAccountIfPresent(
        account: AccountRecord,
        bindToTab: TabSlot?,
    ): Boolean = mutex.withLock {
        val current = _stateFlow.value
        val existing = current.accounts.firstOrNull { it.id == account.id }
            ?: return@withLock false
        if (bindToTab != null) {
            require(bindToTab in account.provider.supportedTabs)
        }
        val normalizedCreds = normalizeCredentials(account.credentials)
        val saved = account.copy(
            credentials = normalizedCreds,
            useBareLocalIds = existing.useBareLocalIds,
            createdAtMs = existing.createdAtMs,
        )
        val nextAccounts = current.accounts.map { if (it.id == saved.id) saved else it }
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
        true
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

    override suspend fun updateRefreshedCredentials(
        accountId: AccountId,
        expectedPreviousCredentials: AuthCredentials,
        newCredentials: AuthCredentials,
    ): Boolean = mutex.withLock {
        val current = _stateFlow.value
        val existing = current.accounts.firstOrNull { it.id == accountId } ?: return@withLock false
        val expectedNormalized = normalizeCredentials(expectedPreviousCredentials)
        if (existing.credentials != expectedNormalized) return@withLock false
        val normalized = normalizeCredentials(newCredentials)
        val nextAccounts = current.accounts.map { acc ->
            if (acc.id == accountId) {
                acc.copy(credentials = normalized, needsReauth = false)
            } else {
                acc
            }
        }
        publish(current.copy(accounts = nextAccounts))
        true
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
            val clean = sanitizeToken(token)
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
                val clean = sanitizeToken(creds.token)
                creds.copy(
                    token = clean,
                    tokenSha256 = creds.tokenSha256.ifBlank { sha256Hex(clean) },
                )
            }
            is AuthCredentials.MinifluxAuth -> creds.copy(
                serverBaseUrl = creds.serverBaseUrl.trim().trimEnd('/'),
                username = creds.username.trim(),
                apiToken = sanitizeToken(creds.apiToken),
            )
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

fun testMinifluxAccount(
    id: String = "miniflux_1",
    needsReauth: Boolean = false,
    serverBaseUrl: String = "https://reader.miniflux.app",
    username: String = "alice",
    apiToken: String = "mf_secret_token",
): AccountRecord = AccountRecord(
    id = AccountId(id),
    provider = ProviderType.MINIFLUX,
    displayLabel = username,
    serverHost = serverBaseUrl.toHttpUrlOrNull()?.host ?: "reader.miniflux.app",
    credentials = AuthCredentials.MinifluxAuth(
        serverBaseUrl = serverBaseUrl,
        username = username,
        apiToken = apiToken,
    ),
    needsReauth = needsReauth,
    useBareLocalIds = false,
)

fun testMinifluxFeedCapabilities(
    supportsPerFeedAutoFullText: Boolean = true,
    supportsPublicShareLink: Boolean = true,
): BackendCapabilities = BackendCapabilities(
    supportsManualFullTextFetch = true,
    supportsPerFeedAutoFullText = supportsPerFeedAutoFullText,
    supportsLoadMoreHistory = true,
    supportsFavorites = true,
    supportsFavicons = true,
    supportsPublicShareLink = supportsPublicShareLink,
)

fun testMinifluxDescriptor(
    capabilities: BackendCapabilities? = testMinifluxFeedCapabilities(),
): BackendDescriptor = BackendDescriptor(
    provider = ProviderType.MINIFLUX,
    displayName = ProviderType.MINIFLUX.displayName,
    supportedTabs = ProviderType.MINIFLUX.supportedTabs,
    authSpec = AuthSpec.ServerTokenAuth(
        defaultServerUrl = "https://reader.miniflux.app",
        serverLabel = "SERVER URL",
        tokenLabel = "API KEY",
        helperText = "Create an API key in Miniflux: Settings \u2192 API Keys",
        allowPasteButton = true,
    ),
    capabilitiesByTab = if (capabilities != null) mapOf(TabSlot.FEED to capabilities) else emptyMap(),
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
    seenAtMs: Long = 0L,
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
    seenAtMs = seenAtMs,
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

open class FakeAssetDownloader(
    val binaryAssets: MutableMap<String, ByteArray> = mutableMapOf(),
    val streamProviders: MutableMap<String, () -> InputStream> = mutableMapOf(),
    val failDownloadStatusByUrl: MutableMap<String, Int> = mutableMapOf(),
    var fetchRangeHandler: (suspend (url: String, rangeHeader: String, maxBytes: Int, account: AccountRecord?, includeAuth: Boolean) -> RangeBytesResult?)? = null,
    var serveRangeFromBinaryAssets: Boolean = false,
    var onStreamHook: (suspend (String) -> Unit)? = null,
) : AssetDownloader {
    val lastFetchIncludeAuthByUrl = HashMap<String, Boolean>()
    val lastFetchAccountByUrl = HashMap<String, AccountRecord?>()
    val lastFetchAcceptHeaderByUrl = HashMap<String, String?>()
    val streamedBytesReadByUrl = HashMap<String, Long>()
    val rangeRequests = ArrayList<Triple<String, String, Boolean>>()

    private fun statusException(status: Int, url: String): BackendException = when (status) {
        401 -> BackendException.Unauthorized(401, "Unauthorized ($status): $url")
        429 -> BackendException.RateLimited(null, "Rate limited ($status): $url")
        in 400..499 -> BackendException.PermanentProtocol(status, "Protocol error ($status): $url")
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
        onStreamHook?.invoke(url)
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
    var feedDirectorySnapshot: FeedDirectorySnapshot? = null,
    var subscribeFeedHandler: (suspend (String, List<String>, List<String>) -> SubscribeFeedResult)? = null,
    var unsubscribeFeedHandler: (suspend (String, String?) -> FeedDirectorySnapshot?)? = null,
    var updateFeedHandler: (suspend (String, String?, String?, List<String>?, List<String>) -> FeedDirectorySnapshot?)? = null,
    var createFolderHandler: (suspend (String) -> NormalizedFeedFolder)? = null,
    var renameFolderHandler: (suspend (String, String) -> FeedDirectorySnapshot?)? = null,
    var deleteFolderHandler: (suspend (String, String?) -> FeedDirectorySnapshot?)? = null,
) : FeedBackend {
    data class FeedSyncCall(
        val accountId: AccountId,
        val watermark: String?,
        val forceFullSync: Boolean,
        val feedWindowCutoffMs: Long,
        val syncCycleId: String?,
        val sharedMinWatermark: String?,
        val knownLocalFeedRemoteIds: Set<String> = emptySet(),
    )

    val syncCalls = ArrayList<FeedSyncCall>()
    val bulkSetSeenCalls = ArrayList<Pair<List<String>, Boolean>>()
    val favoriteCalls = ArrayList<Triple<String, Boolean, String>>()
    val progressUpdates = ArrayList<Pair<String, Float>>()
    val fetchFullArticleCalls = ArrayList<Pair<String, String?>>()
    val fetchArticlesByIdsCalls = ArrayList<List<String>>()
    var chunkSizeForOnHtmlChunk: Int = 100
    var filterKnownLocalUnread: Boolean = false

    override suspend fun syncFeed(
        account: AccountRecord,
        syncState: TabSyncState?,
        forceFullSync: Boolean,
        feedWindowCutoffMs: Long,
        syncCycleId: String?,
        sharedMinWatermark: String?,
        includeRawBookUrlsInDelta: Boolean,
        onProgress: ((loaded: Int, total: Int) -> Unit)?,
        knownLocalFeedRemoteIds: Set<String>,
        onHtmlChunk: (suspend (List<NormalizedDocument>) -> Unit)?,
    ): BackendSyncResult<NormalizedDocument> {
        syncCalls.add(
            FeedSyncCall(
                accountId = account.id,
                watermark = syncState?.lastSyncWatermark,
                forceFullSync = forceFullSync,
                feedWindowCutoffMs = feedWindowCutoffMs,
                syncCycleId = syncCycleId,
                sharedMinWatermark = sharedMinWatermark,
                knownLocalFeedRemoteIds = knownLocalFeedRemoteIds,
            ),
        )
        onSyncFeedHook?.invoke(account, syncState, forceFullSync, feedWindowCutoffMs)
        failSyncException?.let { throw it }

        val updatedAfterMs = syncState?.lastSyncWatermark
            ?.takeIf { !forceFullSync }
            ?.let(IsoTimestamps::parseEpochMs) ?: 0L
        val baseFiltered = if (updatedAfterMs <= 0L) {
            feedDocs
        } else {
            feedDocs.filter { it.remoteUpdatedAtMs <= 0L || it.remoteUpdatedAtMs >= updatedAfterMs }
        }
        val filtered = if (filterKnownLocalUnread && knownLocalFeedRemoteIds.isNotEmpty()) {
            baseFiltered.filterNot { !it.isSeen && it.remoteId in knownLocalFeedRemoteIds }
        } else {
            baseFiltered
        }
        val batch = if (updatedAfterMs <= 0L) {
            paginateFakeNormalized(filtered, feedPageSize, cursor = null, invalidCursors = invalidCursors)
        } else {
            RemotePageBatch(items = filtered, nextCursor = null, reportedTotal = filtered.size)
        }
        val returnedItems = if (onHtmlChunk != null) {
            for (chunk in batch.items.chunked(chunkSizeForOnHtmlChunk.coerceAtLeast(1))) {
                onHtmlChunk(chunk)
            }
            batch.items.map { if (it.htmlContent != null) it.copy(htmlContent = null) else it }
        } else {
            batch.items
        }
        onProgress?.invoke(batch.items.size, batch.reportedTotal)
        val isAuthoritative = authoritativeFeedInResult ?: forceFullSync
        return BackendSyncResult(
            items = returnedItems,
            deletedOrMovedOutRemoteIds = deletedOrMovedOutIds,
            authoritativeLocations = if (isAuthoritative) setOf(NormalizedArticleLocation.FEED) else emptySet(),
            nextHistoryCursor = batch.nextCursor,
            historyInitialized = (updatedAfterMs <= 0L),
            historyExhausted = (updatedAfterMs <= 0L && batch.nextCursor == null),
            syncWatermarkIsoOrMs = nextSyncWatermark,
            feedDirectory = feedDirectorySnapshot,
        )
    }

    override suspend fun fetchFeedDirectory(account: AccountRecord): FeedDirectorySnapshot? {
        failSyncException?.let { throw it }
        return feedDirectorySnapshot
    }

    override suspend fun subscribeFeed(
        account: AccountRecord,
        feedUrl: String,
        folderIds: List<String>,
        newFolderTitles: List<String>,
    ): SubscribeFeedResult {
        subscribeFeedHandler?.let { return it(feedUrl, folderIds, newFolderTitles) }
        return super.subscribeFeed(account, feedUrl, folderIds, newFolderTitles)
    }

    override suspend fun unsubscribeFeed(
        account: AccountRecord,
        feedId: String,
        subscriptionId: String?,
    ): FeedDirectorySnapshot? {
        unsubscribeFeedHandler?.let { return it(feedId, subscriptionId) }
        return super.unsubscribeFeed(account, feedId, subscriptionId)
    }

    override suspend fun updateFeed(
        account: AccountRecord,
        feedId: String,
        subscriptionId: String?,
        newTitle: String?,
        targetFolderIds: List<String>?,
        newFolderTitles: List<String>,
    ): FeedDirectorySnapshot? {
        updateFeedHandler?.let { return it(feedId, subscriptionId, newTitle, targetFolderIds, newFolderTitles) }
        return super.updateFeed(account, feedId, subscriptionId, newTitle, targetFolderIds, newFolderTitles)
    }

    override suspend fun createFolder(
        account: AccountRecord,
        title: String,
    ): NormalizedFeedFolder {
        createFolderHandler?.let { return it(title) }
        return super.createFolder(account, title)
    }

    override suspend fun renameFolder(
        account: AccountRecord,
        folderId: String,
        newTitle: String,
    ): FeedDirectorySnapshot? {
        renameFolderHandler?.let { return it(folderId, newTitle) }
        return super.renameFolder(account, folderId, newTitle)
    }

    override suspend fun deleteFolder(
        account: AccountRecord,
        folderId: String,
        moveFeedsToFolderId: String?,
    ): FeedDirectorySnapshot? {
        deleteFolderHandler?.let { return it(folderId, moveFeedsToFolderId) }
        return super.deleteFolder(account, folderId, moveFeedsToFolderId)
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

    var updateProgressHandler: ((remoteId: String, progress: Float, localUpdatedAtMs: Long) -> RemoteProgressState?)? = null

    override suspend fun updateProgress(
        account: AccountRecord,
        remoteId: String,
        progress: Float,
        localUpdatedAtMs: Long,
    ): RemoteProgressState? {
        progressUpdates.add(remoteId to progress)
        return updateProgressHandler?.invoke(remoteId, progress, localUpdatedAtMs)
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

    override suspend fun fetchArticlesHtmlByIds(
        account: AccountRecord,
        remoteIds: List<String>,
    ): List<NormalizedDocument> {
        fetchArticlesByIdsCalls.add(remoteIds.toList())
        return remoteIds.mapNotNull { remoteId ->
            if (remoteId in deletedRemoteIds || remoteId in failFetchIds) {
                null
            } else {
                docById[remoteId] ?: feedDocs.firstOrNull { it.remoteId == remoteId }
            }
        }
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

    val autoFullTextByFeedId: MutableMap<String, Boolean> = mutableMapOf()
    val setAutoFullTextCalls = ArrayList<Pair<String, Boolean>>()
    var setAutoFullTextHandler: (suspend (AccountRecord, String, Boolean) -> Boolean)? = null

    override fun isFeedAutoFullTextEnabled(
        account: AccountRecord,
        feedId: String,
    ): Boolean? = autoFullTextByFeedId[feedId]

    override suspend fun setFeedAutoFullText(
        account: AccountRecord,
        feedId: String,
        enabled: Boolean,
    ): Boolean {
        setAutoFullTextCalls.add(feedId to enabled)
        setAutoFullTextHandler?.let { return it(account, feedId, enabled) }
        autoFullTextByFeedId[feedId] = enabled
        return enabled
    }

    val publicShareLinkByRemoteId: MutableMap<String, String> = mutableMapOf()
    val createPublicShareCalls = ArrayList<String>()
    val revokePublicShareCalls = ArrayList<String>()
    var createPublicShareHandler: (suspend (AccountRecord, String) -> String?)? = null
    var revokePublicShareHandler: (suspend (AccountRecord, String) -> Boolean)? = null

    override fun cachedPublicShareLink(
        account: AccountRecord,
        remoteId: String,
    ): String? = publicShareLinkByRemoteId[remoteId]

    override suspend fun createPublicShareLink(
        account: AccountRecord,
        remoteId: String,
    ): String? {
        createPublicShareCalls.add(remoteId)
        createPublicShareHandler?.let { return it(account, remoteId) }
        val url = "https://reader.miniflux.app/share/code_$remoteId"
        publicShareLinkByRemoteId[remoteId] = url
        return url
    }

    override suspend fun revokePublicShareLink(
        account: AccountRecord,
        remoteId: String,
    ): Boolean {
        revokePublicShareCalls.add(remoteId)
        revokePublicShareHandler?.let { return it(account, remoteId) }
        publicShareLinkByRemoteId.remove(remoteId)
        return true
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

    data class SaveUrlCall(
        val url: String,
        val metadata: SaveUrlMetadata?,
    )

    val syncCalls = ArrayList<LaterSyncCall>()
    val savedUrls = ArrayList<String>()
    val saveUrlCalls = ArrayList<SaveUrlCall>()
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
        metadata: SaveUrlMetadata?,
    ): SavedRemoteDoc {
        val cleanUrl = PlainTextSanitizer.sanitizeHttpUrl(url)
            ?.takeIf { it.toHttpUrlOrNull()?.host?.isNotBlank() == true }
            ?: throw IllegalArgumentException("Invalid http(s) URL")
        failSaveUrlException?.let { throw it }
        savedUrls.add(cleanUrl)
        saveUrlCalls.add(SaveUrlCall(cleanUrl, metadata))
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

    var updateProgressHandler: ((remoteId: String, progress: Float, localUpdatedAtMs: Long) -> RemoteProgressState?)? = null

    override suspend fun updateProgress(
        account: AccountRecord,
        remoteId: String,
        progress: Float,
        localUpdatedAtMs: Long,
    ): RemoteProgressState? {
        failMoveOrArchiveException?.let { throw it }
        progressUpdates.add(remoteId to progress)
        return updateProgressHandler?.invoke(remoteId, progress, localUpdatedAtMs)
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

    var updateProgressHandler: ((remoteDocId: String, progress: Float, localUpdatedAtMs: Long) -> RemoteProgressState?)? = null

    override suspend fun updateBookProgress(
        account: AccountRecord,
        remoteDocId: String,
        progress: Float,
        localUpdatedAtMs: Long,
    ): RemoteProgressState? {
        failUpdateProgressException?.let { throw it }
        progressUpdates.add(remoteDocId to progress)
        return updateProgressHandler?.invoke(remoteDocId, progress, localUpdatedAtMs)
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
                val clean = sanitizeToken(sub.rawToken)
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
            is AuthSubmission.ServerToken -> {
                val clean = sanitizeToken(sub.rawToken)
                val host = sub.serverUrl.toHttpUrlOrNull()?.host
                AuthVerificationResult.Success(
                    displayLabel = host ?: "miniflux",
                    serverHost = host,
                    credentials = AuthCredentials.MinifluxAuth(
                        serverBaseUrl = sub.serverUrl.trim().trimEnd('/'),
                        username = "alice",
                        apiToken = clean,
                    ),
                )
            }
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
