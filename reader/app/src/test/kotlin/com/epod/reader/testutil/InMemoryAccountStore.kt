package com.epod.reader.testutil

import com.epod.reader.backends.auth.AccountStore
import com.epod.reader.backends.auth.AccountStoreSnapshot
import com.epod.reader.backends.auth.LegacyReadwiseMigrationSource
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
import com.epod.reader.backends.model.GReaderPreset
import com.epod.reader.backends.model.NormalizedArticleLocation
import com.epod.reader.backends.model.NormalizedBook
import com.epod.reader.backends.model.NormalizedBookShelf
import com.epod.reader.backends.model.NormalizedDocument
import com.epod.reader.backends.model.ProviderType
import com.epod.reader.backends.model.TabSlot
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.map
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

