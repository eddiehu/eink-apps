package com.epod.reader.backends.auth

import com.epod.reader.backends.model.AccountId
import com.epod.reader.backends.model.AccountRecord
import com.epod.reader.backends.model.AuthCredentials
import com.epod.reader.backends.model.ProviderType
import com.epod.reader.backends.model.TabSlot
import com.epod.reader.backends.model.TabSyncState
import kotlinx.coroutines.flow.StateFlow
import kotlinx.serialization.Serializable

interface CredentialKeyValueStore {
    fun getString(key: String): String?
    fun putString(key: String, value: String?)
}

data class LegacyReadwiseMigrationData(
    val rawToken: String?,
    val sessionOwnerTokenHash: String?,
    val lastReaderSyncIso: String?,
    val lastFullSyncEpochMs: Long,
    val hasCompletedFeedBackfill: Boolean,
    val archiveNextPageCursor: String?,
    val archivePaginationInitialized: Boolean,
    val archiveHistoryExhausted: Boolean,
    val feedNextPageCursor: String?,
    val feedPaginationInitialized: Boolean,
    val feedHistoryExhausted: Boolean,
    val oldestLoadedFeedCutoffMs: Long,
)

interface LegacyReadwiseMigrationSource {
    fun readLegacyData(): LegacyReadwiseMigrationData
    fun writeMigratedTabSyncStates(statesByTab: Map<TabSlot, TabSyncState>)
    fun clearLegacyAuthAndPreferences()
}

interface TabSyncStateStore {
    fun get(tab: TabSlot): TabSyncState?
    fun save(tab: TabSlot, state: TabSyncState)
    fun clear(tab: TabSlot)
    fun clearAll()
}

interface AccountExtrasReader {
    fun getAccountExtrasJson(accountId: AccountId): String
    suspend fun setAccountExtrasJson(accountId: AccountId, extrasJson: String)
}

@Serializable
data class AccountStoreSnapshot(
    val version: Int = 1,
    val legacyMigrationDone: Boolean = false,
    val pendingLegacyResidualWipe: Boolean = false,
    val accounts: List<AccountRecord> = emptyList(),
    val tabBindings: Map<TabSlot, AccountId?> = emptyMap(),
    val accountExtras: Map<String, String> = emptyMap(),
)

interface AccountStore : AccountExtrasReader {
    val stateFlow: StateFlow<AccountStoreSnapshot>
    val accountsFlow: StateFlow<List<AccountRecord>>
    val tabBindingsFlow: StateFlow<Map<TabSlot, AccountId?>>

    fun bindingFor(tab: TabSlot): AccountId?
    fun accountFor(accountId: AccountId): AccountRecord?
    fun accountsForProvider(provider: ProviderType): List<AccountRecord>
    fun hasAnyConfiguredTab(): Boolean
    fun isLocalCleartextOriginAllowed(scheme: String, host: String, port: Int): Boolean
    fun isLocalOriginAllowed(scheme: String, host: String, port: Int): Boolean =
        isLocalCleartextOriginAllowed(scheme, host, port)
    fun hasPendingLegacyResidualWipe(): Boolean

    suspend fun initializeAndMigrate(legacySource: LegacyReadwiseMigrationSource?)
    suspend fun clearPendingLegacyResidualWipe()
    suspend fun upsertAndBindAccount(
        account: AccountRecord,
        bindToTab: TabSlot?,
    ): AccountRecord
    suspend fun updateExistingAccountIfPresent(
        account: AccountRecord,
        bindToTab: TabSlot? = null,
    ): Boolean
    suspend fun bindTab(tab: TabSlot, accountId: AccountId)
    suspend fun unbindTab(tab: TabSlot)
    suspend fun removeAccount(accountId: AccountId): Set<TabSlot>
    suspend fun updateCredentials(accountId: AccountId, newCredentials: AuthCredentials)
    suspend fun updateRefreshedCredentials(
        accountId: AccountId,
        expectedPreviousCredentials: AuthCredentials,
        newCredentials: AuthCredentials,
    ): Boolean
    suspend fun markNeedsReauth(accountId: AccountId, needsReauth: Boolean)
}
