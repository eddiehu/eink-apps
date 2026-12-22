package com.epod.reader.backends.auth

import com.epod.reader.backends.common.IsoTimestamps
import com.epod.reader.backends.common.SharedJson
import com.epod.common.isAllowedLocalCleartextHost
import com.epod.common.isLocalOrPrivateHost
import com.epod.reader.backends.common.sanitizeToken
import com.epod.reader.backends.common.sha256Hex
import com.epod.reader.backends.model.AccountId
import com.epod.reader.backends.model.AccountRecord
import com.epod.reader.backends.model.AuthCredentials
import com.epod.reader.backends.model.ProviderType
import com.epod.reader.backends.model.TabSlot
import com.epod.reader.backends.model.TabSyncState
import com.epod.reader.backends.readwise.maskReadwiseToken
import java.util.Locale
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

class DefaultAccountStore(
    private val credentialStore: CredentialKeyValueStore,
    private val nowMs: () -> Long = System::currentTimeMillis,
) : AccountStore {
    private val mutex = Mutex()

    @Volatile
    private var currentSnapshot = AccountStoreSnapshot()

    private val _stateFlow = MutableStateFlow(currentSnapshot)
    override val stateFlow: StateFlow<AccountStoreSnapshot> = _stateFlow.asStateFlow()

    private val _accountsFlow = MutableStateFlow(currentSnapshot.accounts)
    override val accountsFlow: StateFlow<List<AccountRecord>> = _accountsFlow.asStateFlow()

    private val _tabBindingsFlow = MutableStateFlow(currentSnapshot.tabBindings)
    override val tabBindingsFlow: StateFlow<Map<TabSlot, AccountId?>> = _tabBindingsFlow.asStateFlow()

    override fun bindingFor(tab: TabSlot): AccountId? =
        currentSnapshot.tabBindings[tab]

    override fun accountFor(accountId: AccountId): AccountRecord? =
        currentSnapshot.accounts.firstOrNull { it.id == accountId }

    override fun accountsForProvider(provider: ProviderType): List<AccountRecord> =
        currentSnapshot.accounts.filter { it.provider == provider }

    override fun hasAnyConfiguredTab(): Boolean =
        currentSnapshot.tabBindings.values.any { it != null }

    override fun hasPendingLegacyResidualWipe(): Boolean =
        currentSnapshot.pendingLegacyResidualWipe

    override fun isLocalCleartextOriginAllowed(scheme: String, host: String, port: Int): Boolean =
        scheme.equals("http", ignoreCase = true) && isLocalOriginAllowed("http", host, port)

    override fun isLocalOriginAllowed(scheme: String, host: String, port: Int): Boolean {
        val normalizedScheme = scheme.trim().lowercase(Locale.US)
        if (normalizedScheme != "http" && normalizedScheme != "https") return false
        val normalizedHost = host.trim().trimStart('[').trimEnd(']').lowercase(Locale.US)
        val hostAllowed = if (normalizedScheme == "http") {
            isAllowedLocalCleartextHost(normalizedHost)
        } else {
            isLocalOrPrivateHost(normalizedHost)
        }
        if (!hostAllowed) return false
        return currentSnapshot.accounts.any { record ->
            val serverBaseUrl = when (val creds = record.credentials) {
                is AuthCredentials.GReaderAuth -> creds.serverBaseUrl
                is AuthCredentials.MinifluxAuth -> creds.serverBaseUrl
                else -> return@any false
            }
            val baseUrl = serverBaseUrl.toHttpUrlOrNull() ?: return@any false
            baseUrl.scheme.equals(normalizedScheme, ignoreCase = true) &&
                baseUrl.host.equals(normalizedHost, ignoreCase = true) &&
                baseUrl.port == port
        }
    }

    override suspend fun initializeAndMigrate(legacySource: LegacyReadwiseMigrationSource?) {
        mutex.withLock {
            val loaded = readSnapshotFromStore()
            if (loaded != null && loaded.legacyMigrationDone) {
                val repaired = normalizeSnapshot(loaded)
                if (repaired != loaded) {
                    commitLocked(repaired)
                } else {
                    publishLocked(repaired)
                }
                return
            }

            val base = loaded ?: AccountStoreSnapshot()
            if (legacySource == null) {
                val migrated = normalizeSnapshot(base.copy(legacyMigrationDone = true))
                commitLocked(migrated)
                return
            }

            val legacyData = legacySource.readLegacyData()
            val sanitizedToken = legacyData.rawToken
                ?.let(::sanitizeToken)
                ?.takeIf { it.isNotEmpty() }

            if (sanitizedToken == null) {
                val migrated = normalizeSnapshot(
                    base.copy(
                        legacyMigrationDone = true,
                        pendingLegacyResidualWipe = false,
                    ),
                )
                commitLocked(migrated)
                legacySource.clearLegacyAuthAndPreferences()
                return
            }

            val tokenHash = sha256Hex(sanitizedToken)
            val expectedOwner = legacyData.sessionOwnerTokenHash
                ?.trim()
                ?.takeIf { it.isNotEmpty() }
            val ownerMismatch = expectedOwner != null && !expectedOwner.equals(tokenHash, ignoreCase = true)

            val legacyAccountId = AccountId(LEGACY_READWISE_ACCOUNT_ID)
            val legacyAccount = AccountRecord(
                id = legacyAccountId,
                provider = ProviderType.READWISE,
                displayLabel = maskReadwiseToken(sanitizedToken),
                serverHost = READWISE_DEFAULT_HOST,
                credentials = AuthCredentials.ReadwiseToken(
                    token = sanitizedToken,
                    tokenSha256 = tokenHash,
                ),
                needsReauth = false,
                useBareLocalIds = true,
                createdAtMs = nowMs(),
            )

            val mergedAccounts = base.accounts.filterNot { it.id == legacyAccountId } + legacyAccount
            val mergedBindings = LinkedHashMap<TabSlot, AccountId?>(TabSlot.entries.size).apply {
                for (tab in TabSlot.entries) {
                    this[tab] = base.tabBindings[tab] ?: legacyAccountId
                }
            }

            if (!ownerMismatch) {
                val lastSyncEpochMs = IsoTimestamps.parseEpochMs(legacyData.lastReaderSyncIso)
                val migratedStates = mapOf(
                    TabSlot.FEED to TabSyncState(
                        accountId = legacyAccountId.value,
                        lastSyncEpochMs = lastSyncEpochMs,
                        lastFullSyncEpochMs = legacyData.lastFullSyncEpochMs,
                        lastSyncWatermark = legacyData.lastReaderSyncIso,
                        historyCursor = legacyData.feedNextPageCursor,
                        historyPaginationInitialized = legacyData.feedPaginationInitialized,
                        historyExhausted = legacyData.feedHistoryExhausted,
                        oldestFeedCutoffMs = legacyData.oldestLoadedFeedCutoffMs,
                        backfillCompleted = legacyData.hasCompletedFeedBackfill,
                    ),
                    TabSlot.LATER to TabSyncState(
                        accountId = legacyAccountId.value,
                        lastSyncEpochMs = lastSyncEpochMs,
                        lastFullSyncEpochMs = legacyData.lastFullSyncEpochMs,
                        lastSyncWatermark = legacyData.lastReaderSyncIso,
                        historyCursor = legacyData.archiveNextPageCursor,
                        historyPaginationInitialized = legacyData.archivePaginationInitialized,
                        historyExhausted = legacyData.archiveHistoryExhausted,
                        backfillCompleted = legacyData.lastReaderSyncIso != null,
                    ),
                    TabSlot.BOOKS to TabSyncState(
                        accountId = legacyAccountId.value,
                        lastSyncEpochMs = lastSyncEpochMs,
                        lastFullSyncEpochMs = legacyData.lastFullSyncEpochMs,
                        lastSyncWatermark = legacyData.lastReaderSyncIso,
                        backfillCompleted = legacyData.lastReaderSyncIso != null,
                    ),
                )
                legacySource.writeMigratedTabSyncStates(migratedStates)
            }

            val migrated = normalizeSnapshot(
                base.copy(
                    version = SNAPSHOT_VERSION,
                    legacyMigrationDone = true,
                    pendingLegacyResidualWipe = ownerMismatch,
                    accounts = mergedAccounts,
                    tabBindings = mergedBindings,
                ),
            )
            commitLocked(migrated)
            legacySource.clearLegacyAuthAndPreferences()
        }
    }

    override suspend fun clearPendingLegacyResidualWipe() {
        mutex.withLock {
            if (!currentSnapshot.pendingLegacyResidualWipe) return
            commitLocked(currentSnapshot.copy(pendingLegacyResidualWipe = false))
        }
    }

    override suspend fun upsertAndBindAccount(
        account: AccountRecord,
        bindToTab: TabSlot?,
    ): AccountRecord {
        if (bindToTab != null) {
            require(bindToTab in account.provider.supportedTabs) {
                "${account.provider.displayName} does not support tab $bindToTab"
            }
        }
        return mutex.withLock {
            val normalizedCredentials = ensureCredentialHashes(account.credentials)
            val existing = currentSnapshot.accounts.firstOrNull { it.id == account.id }
            val savedRecord = account.copy(
                credentials = normalizedCredentials,
                needsReauth = account.needsReauth,
                useBareLocalIds = existing?.useBareLocalIds ?: account.useBareLocalIds,
                createdAtMs = existing?.createdAtMs ?: account.createdAtMs.takeIf { it > 0L } ?: nowMs(),
            )
            val nextAccounts = if (existing != null) {
                currentSnapshot.accounts.map { if (it.id == savedRecord.id) savedRecord else it }
            } else {
                currentSnapshot.accounts + savedRecord
            }
            val nextBindings = LinkedHashMap(currentSnapshot.tabBindings)
            if (bindToTab != null) {
                nextBindings[bindToTab] = savedRecord.id
            }
            commitLocked(
                currentSnapshot.copy(
                    legacyMigrationDone = true,
                    accounts = nextAccounts,
                    tabBindings = nextBindings,
                ),
            )
            savedRecord
        }
    }

    override suspend fun updateExistingAccountIfPresent(
        account: AccountRecord,
        bindToTab: TabSlot?,
    ): Boolean {
        if (bindToTab != null) {
            require(bindToTab in account.provider.supportedTabs) {
                "${account.provider.displayName} does not support tab $bindToTab"
            }
        }
        return mutex.withLock {
            val existing = currentSnapshot.accounts.firstOrNull { it.id == account.id }
                ?: return@withLock false
            val normalizedCredentials = ensureCredentialHashes(account.credentials)
            val savedRecord = account.copy(
                credentials = normalizedCredentials,
                needsReauth = account.needsReauth,
                useBareLocalIds = existing.useBareLocalIds,
                createdAtMs = existing.createdAtMs,
            )
            val nextAccounts = currentSnapshot.accounts.map {
                if (it.id == savedRecord.id) savedRecord else it
            }
            val nextBindings = LinkedHashMap(currentSnapshot.tabBindings)
            if (bindToTab != null) {
                nextBindings[bindToTab] = savedRecord.id
            }
            commitLocked(
                currentSnapshot.copy(
                    legacyMigrationDone = true,
                    accounts = nextAccounts,
                    tabBindings = nextBindings,
                ),
            )
            true
        }
    }

    override suspend fun bindTab(tab: TabSlot, accountId: AccountId) {
        mutex.withLock {
            val account = currentSnapshot.accounts.firstOrNull { it.id == accountId }
                ?: throw IllegalArgumentException("Unknown accountId: ${accountId.value}")
            require(tab in account.provider.supportedTabs) {
                "${account.provider.displayName} does not support tab $tab"
            }
            val nextBindings = LinkedHashMap(currentSnapshot.tabBindings)
            nextBindings[tab] = accountId
            commitLocked(currentSnapshot.copy(tabBindings = nextBindings))
        }
    }

    override suspend fun unbindTab(tab: TabSlot) {
        mutex.withLock {
            if (currentSnapshot.tabBindings[tab] == null) return
            val nextBindings = LinkedHashMap(currentSnapshot.tabBindings)
            nextBindings[tab] = null
            commitLocked(currentSnapshot.copy(tabBindings = nextBindings))
        }
    }

    override suspend fun removeAccount(accountId: AccountId): Set<TabSlot> = mutex.withLock {
        val previouslyBound = currentSnapshot.tabBindings
            .filterValues { it == accountId }
            .keys
            .toSet()
        val nextAccounts = currentSnapshot.accounts.filterNot { it.id == accountId }
        val nextBindings = LinkedHashMap(currentSnapshot.tabBindings)
        for (tab in previouslyBound) {
            nextBindings[tab] = null
        }
        val nextExtras = currentSnapshot.accountExtras.toMutableMap().apply {
            remove(accountId.value)
        }
        commitLocked(
            currentSnapshot.copy(
                accounts = nextAccounts,
                tabBindings = nextBindings,
                accountExtras = nextExtras,
            ),
        )
        previouslyBound
    }

    override suspend fun updateCredentials(accountId: AccountId, newCredentials: AuthCredentials) {
        mutex.withLock {
            val existing = currentSnapshot.accounts.firstOrNull { it.id == accountId }
                ?: throw IllegalArgumentException("Unknown accountId: ${accountId.value}")
            applyCredentialsUpdateLocked(existing, newCredentials)
        }
    }

    override suspend fun updateRefreshedCredentials(
        accountId: AccountId,
        expectedPreviousCredentials: AuthCredentials,
        newCredentials: AuthCredentials,
    ): Boolean = mutex.withLock {
        val existing = currentSnapshot.accounts.firstOrNull { it.id == accountId }
            ?: return@withLock false
        val expectedNormalized = ensureCredentialHashes(expectedPreviousCredentials)
        if (existing.credentials != expectedNormalized) {
            return@withLock false
        }
        applyCredentialsUpdateLocked(existing, newCredentials)
        true
    }

    private fun applyCredentialsUpdateLocked(existing: AccountRecord, newCredentials: AuthCredentials) {
        val normalized = ensureCredentialHashes(newCredentials)
        val updatedLabel = when (normalized) {
            is AuthCredentials.ReadwiseToken -> maskReadwiseToken(normalized.token)
            is AuthCredentials.FeedbinBasic -> normalized.email.trim().ifEmpty { existing.displayLabel }
            is AuthCredentials.GReaderAuth -> normalized.username.trim().ifEmpty { existing.displayLabel }
            is AuthCredentials.MinifluxAuth -> normalized.username.trim().ifEmpty { existing.displayLabel }
        }
        val updatedHost = when (normalized) {
            is AuthCredentials.ReadwiseToken -> existing.serverHost ?: READWISE_DEFAULT_HOST
            is AuthCredentials.FeedbinBasic -> existing.serverHost ?: "api.feedbin.com"
            is AuthCredentials.GReaderAuth ->
                normalized.serverBaseUrl.toHttpUrlOrNull()?.host ?: existing.serverHost
            is AuthCredentials.MinifluxAuth ->
                normalized.serverBaseUrl.toHttpUrlOrNull()?.host ?: existing.serverHost
        }
        val nextAccounts = currentSnapshot.accounts.map { record ->
            if (record.id == existing.id) {
                record.copy(
                    displayLabel = updatedLabel,
                    serverHost = updatedHost,
                    credentials = normalized,
                    needsReauth = false,
                )
            } else {
                record
            }
        }
        commitLocked(currentSnapshot.copy(accounts = nextAccounts))
    }

    override suspend fun markNeedsReauth(accountId: AccountId, needsReauth: Boolean) {
        mutex.withLock {
            val target = currentSnapshot.accounts.firstOrNull { it.id == accountId } ?: return
            if (target.needsReauth == needsReauth) return
            val nextAccounts = currentSnapshot.accounts.map { record ->
                if (record.id == accountId) record.copy(needsReauth = needsReauth) else record
            }
            commitLocked(currentSnapshot.copy(accounts = nextAccounts))
        }
    }

    override fun getAccountExtrasJson(accountId: AccountId): String =
        currentSnapshot.accountExtras[accountId.value] ?: "{}"

    override suspend fun setAccountExtrasJson(accountId: AccountId, extrasJson: String) {
        mutex.withLock {
            if (currentSnapshot.accounts.none { it.id == accountId }) return
            val cleanJson = extrasJson.trim().ifEmpty { "{}" }
            if (currentSnapshot.accountExtras[accountId.value] == cleanJson) return
            val nextExtras = LinkedHashMap(currentSnapshot.accountExtras)
            nextExtras[accountId.value] = cleanJson
            commitLocked(currentSnapshot.copy(accountExtras = nextExtras))
        }
    }

    private fun readSnapshotFromStore(): AccountStoreSnapshot? {
        val raw = credentialStore.getString(SNAPSHOT_KEY)?.trim()?.takeIf { it.isNotEmpty() }
            ?: return null
        return runCatching {
            SharedJson.json.decodeFromString(AccountStoreSnapshot.serializer(), raw)
        }.getOrNull()
    }

    private fun normalizeSnapshot(snapshot: AccountStoreSnapshot): AccountStoreSnapshot {
        val validIds = snapshot.accounts.mapTo(HashSet()) { it.id }
        val normalizedAccounts = snapshot.accounts.map { record ->
            val fixedCreds = ensureCredentialHashes(record.credentials)
            val fixedHost = record.serverHost ?: when (record.provider) {
                ProviderType.READWISE -> READWISE_DEFAULT_HOST
                ProviderType.FEEDBIN -> "api.feedbin.com"
                ProviderType.GREADER -> (fixedCreds as? AuthCredentials.GReaderAuth)
                    ?.serverBaseUrl
                    ?.toHttpUrlOrNull()
                    ?.host
                ProviderType.MINIFLUX -> (fixedCreds as? AuthCredentials.MinifluxAuth)
                    ?.serverBaseUrl
                    ?.toHttpUrlOrNull()
                    ?.host
            }
            record.copy(credentials = fixedCreds, serverHost = fixedHost)
        }
        val normalizedBindings = LinkedHashMap<TabSlot, AccountId?>()
        for ((tab, accountId) in snapshot.tabBindings) {
            val boundRecord = normalizedAccounts.firstOrNull { it.id == accountId }
            normalizedBindings[tab] = if (boundRecord != null && tab in boundRecord.provider.supportedTabs) {
                accountId
            } else {
                null
            }
        }
        val normalizedExtras = snapshot.accountExtras.filterKeys { AccountId(it) in validIds }
        return snapshot.copy(
            accounts = normalizedAccounts,
            tabBindings = normalizedBindings,
            accountExtras = normalizedExtras,
        )
    }

    private fun ensureCredentialHashes(credentials: AuthCredentials): AuthCredentials =
        when (credentials) {
            is AuthCredentials.ReadwiseToken -> {
                val clean = sanitizeToken(credentials.token)
                val hash = credentials.tokenSha256.takeIf { it.isNotBlank() } ?: sha256Hex(clean)
                credentials.copy(token = clean, tokenSha256 = hash)
            }
            is AuthCredentials.FeedbinBasic -> credentials.copy(email = credentials.email.trim())
            is AuthCredentials.GReaderAuth -> credentials.copy(
                username = credentials.username.trim(),
                serverBaseUrl = credentials.serverBaseUrl.trim().trimEnd('/'),
            )
            is AuthCredentials.MinifluxAuth -> credentials.copy(
                serverBaseUrl = credentials.serverBaseUrl.trim().trimEnd('/'),
                username = credentials.username.trim(),
                apiToken = sanitizeToken(credentials.apiToken),
            )
        }

    private fun commitLocked(snapshot: AccountStoreSnapshot) {
        val encoded = SharedJson.json.encodeToString(AccountStoreSnapshot.serializer(), snapshot)
        credentialStore.putString(SNAPSHOT_KEY, encoded)
        publishLocked(snapshot)
    }

    private fun publishLocked(snapshot: AccountStoreSnapshot) {
        currentSnapshot = snapshot
        _stateFlow.value = snapshot
        _accountsFlow.value = snapshot.accounts
        _tabBindingsFlow.value = snapshot.tabBindings
    }

    companion object {
        const val SNAPSHOT_KEY = "accounts_snapshot_v1"
        const val LEGACY_READWISE_ACCOUNT_ID = com.epod.reader.backends.model.LEGACY_READWISE_ACCOUNT_ID
        private const val READWISE_DEFAULT_HOST = "readwise.io"
        private const val SNAPSHOT_VERSION = 1
    }
}
