package com.epod.reader.backends.auth

import com.epod.reader.backends.common.sha256Hex
import com.epod.reader.backends.model.AccountId
import com.epod.reader.backends.model.AccountRecord
import com.epod.reader.backends.model.AuthCredentials
import com.epod.reader.backends.model.GReaderPreset
import com.epod.reader.backends.model.ProviderType
import com.epod.reader.backends.model.TabSlot
import com.epod.reader.backends.model.TabSyncState
import com.epod.reader.backends.model.buildLocalDocId
import com.epod.reader.backends.model.buildSaveUrlOutboxDocId
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

private class InMemoryCredentialKeyValueStore : CredentialKeyValueStore {
    val data = LinkedHashMap<String, String>()

    override fun getString(key: String): String? = data[key]

    override fun putString(key: String, value: String?) {
        if (value == null) {
            data.remove(key)
        } else {
            data[key] = value
        }
    }
}

private class FakeLegacyMigrationSource(
    var legacyData: LegacyReadwiseMigrationData,
) : LegacyReadwiseMigrationSource {
    var readCount = 0
    var writtenStates: Map<TabSlot, TabSyncState>? = null
    var clearedCount = 0

    override fun readLegacyData(): LegacyReadwiseMigrationData {
        readCount++
        return legacyData
    }

    override fun writeMigratedTabSyncStates(statesByTab: Map<TabSlot, TabSyncState>) {
        writtenStates = statesByTab
    }

    override fun clearLegacyAuthAndPreferences() {
        clearedCount++
    }
}

class AccountStoreTest {

    @Test
    fun `legacy migration with valid matching token migrates account, bindings, states, and clears legacy`() = runTest {
        val rawToken = "Token  rw_secret_token_9f4a  "
        val cleanToken = "rw_secret_token_9f4a"
        val expectedHash = sha256Hex(cleanToken)
        val kv = InMemoryCredentialKeyValueStore()
        val source = FakeLegacyMigrationSource(
            LegacyReadwiseMigrationData(
                rawToken = rawToken,
                sessionOwnerTokenHash = expectedHash,
                lastReaderSyncIso = "2026-10-01T12:00:00Z",
                lastFullSyncEpochMs = 1_759_000_000_000L,
                hasCompletedFeedBackfill = true,
                archiveNextPageCursor = "arch_cursor_2",
                archivePaginationInitialized = true,
                archiveHistoryExhausted = false,
                feedNextPageCursor = "feed_cursor_3",
                feedPaginationInitialized = true,
                feedHistoryExhausted = false,
                oldestLoadedFeedCutoffMs = 1_758_000_000_000L,
            ),
        )

        val store = DefaultAccountStore(kv, nowMs = { 123_456L })
        store.initializeAndMigrate(source)

        assertEquals(1, source.readCount)
        assertEquals(1, source.clearedCount)
        assertFalse(store.hasPendingLegacyResidualWipe())
        assertTrue(store.stateFlow.value.legacyMigrationDone)

        val migrated = store.accountFor(AccountId("readwise_legacy"))
        assertNotNull(migrated)
        migrated!!
        assertEquals(ProviderType.READWISE, migrated.provider)
        assertEquals("Token ••••9f4a", migrated.displayLabel)
        assertEquals("readwise.io", migrated.serverHost)
        assertTrue(migrated.useBareLocalIds)
        assertFalse(migrated.needsReauth)
        val creds = migrated.credentials as AuthCredentials.ReadwiseToken
        assertEquals(cleanToken, creds.token)
        assertEquals(expectedHash, creds.tokenSha256)

        assertEquals(migrated.id, store.bindingFor(TabSlot.FEED))
        assertEquals(migrated.id, store.bindingFor(TabSlot.LATER))
        assertEquals(migrated.id, store.bindingFor(TabSlot.BOOKS))
        assertTrue(store.hasAnyConfiguredTab())

        val states = source.writtenStates!!
        assertEquals("feed_cursor_3", states[TabSlot.FEED]?.historyCursor)
        assertEquals(1_758_000_000_000L, states[TabSlot.FEED]?.oldestFeedCutoffMs)
        assertTrue(states[TabSlot.FEED]?.backfillCompleted == true)
        assertEquals("arch_cursor_2", states[TabSlot.LATER]?.historyCursor)
        assertTrue(states[TabSlot.LATER]?.historyPaginationInitialized == true)
        assertEquals(1_759_000_000_000L, states[TabSlot.BOOKS]?.lastFullSyncEpochMs)

        // Second initialization reads persisted snapshot and does not re-run legacy migration
        val restarted = DefaultAccountStore(kv, nowMs = { 999_999L })
        restarted.initializeAndMigrate(source)
        assertEquals(1, source.readCount)
        assertEquals(1, source.clearedCount)
        assertEquals(migrated.id, restarted.bindingFor(TabSlot.LATER))
    }

    @Test
    fun `legacy migration with absent token leaves empty bindings and cleans up`() = runTest {
        val kv = InMemoryCredentialKeyValueStore()
        val source = FakeLegacyMigrationSource(
            LegacyReadwiseMigrationData(
                rawToken = "   ",
                sessionOwnerTokenHash = null,
                lastReaderSyncIso = null,
                lastFullSyncEpochMs = 0L,
                hasCompletedFeedBackfill = false,
                archiveNextPageCursor = null,
                archivePaginationInitialized = false,
                archiveHistoryExhausted = false,
                feedNextPageCursor = null,
                feedPaginationInitialized = false,
                feedHistoryExhausted = false,
                oldestLoadedFeedCutoffMs = 0L,
            ),
        )

        val store = DefaultAccountStore(kv)
        store.initializeAndMigrate(source)

        assertTrue(store.stateFlow.value.legacyMigrationDone)
        assertFalse(store.hasPendingLegacyResidualWipe())
        assertTrue(store.accountsFlow.value.isEmpty())
        assertFalse(store.hasAnyConfiguredTab())
        assertNull(source.writtenStates)
        assertEquals(1, source.clearedCount)
    }

    @Test
    fun `legacy migration with mismatched sessionOwnerTokenHash skips stale cursors and flags residual wipe`() = runTest {
        val kv = InMemoryCredentialKeyValueStore()
        val source = FakeLegacyMigrationSource(
            LegacyReadwiseMigrationData(
                rawToken = "new_token_1234",
                sessionOwnerTokenHash = sha256Hex("old_different_token"),
                lastReaderSyncIso = "2026-09-01T00:00:00Z",
                lastFullSyncEpochMs = 1_700_000_000_000L,
                hasCompletedFeedBackfill = true,
                archiveNextPageCursor = "stale_cursor",
                archivePaginationInitialized = true,
                archiveHistoryExhausted = false,
                feedNextPageCursor = "stale_feed_cursor",
                feedPaginationInitialized = true,
                feedHistoryExhausted = false,
                oldestLoadedFeedCutoffMs = 1_699_000_000_000L,
            ),
        )

        val store = DefaultAccountStore(kv)
        store.initializeAndMigrate(source)

        assertTrue(store.hasPendingLegacyResidualWipe())
        assertNull(source.writtenStates)
        assertNotNull(store.accountFor(AccountId("readwise_legacy")))
        assertEquals(AccountId("readwise_legacy"), store.bindingFor(TabSlot.FEED))

        store.clearPendingLegacyResidualWipe()
        assertFalse(store.hasPendingLegacyResidualWipe())
    }

    @Test
    fun `multi-account CRUD, tab binding, needsReauth, updateCredentials, and localId helpers`() = runTest {
        val kv = InMemoryCredentialKeyValueStore()
        val store = DefaultAccountStore(kv, nowMs = { 500L })
        store.initializeAndMigrate(null)

        val feedbin = AccountRecord(
            id = AccountId("feedbin_a1b2c3d4"),
            provider = ProviderType.FEEDBIN,
            displayLabel = "reader@example.com",
            serverHost = "api.feedbin.com",
            credentials = AuthCredentials.FeedbinBasic("reader@example.com", "secret1"),
            useBareLocalIds = false,
        )
        val greader = AccountRecord(
            id = AccountId("greader_11223344"),
            provider = ProviderType.GREADER,
            displayLabel = "alice",
            serverHost = "127.0.0.1",
            credentials = AuthCredentials.GReaderAuth(
                preset = GReaderPreset.FRESHRSS,
                serverBaseUrl = "http://127.0.0.1:8080/api/greader.php",
                username = "alice",
                password = "pw",
                authToken = "tok1",
            ),
            useBareLocalIds = false,
        )

        val savedFeedbin = store.upsertAndBindAccount(feedbin, TabSlot.LATER)
        store.upsertAndBindAccount(greader, TabSlot.FEED)

        assertEquals(feedbin.id, store.bindingFor(TabSlot.LATER))
        assertEquals(greader.id, store.bindingFor(TabSlot.FEED))
        assertNull(store.bindingFor(TabSlot.BOOKS))
        assertEquals(listOf(savedFeedbin), store.accountsForProvider(ProviderType.FEEDBIN))

        // GReader cannot bind to BOOKS
        val illegalBookBind = runCatching { store.bindTab(TabSlot.BOOKS, greader.id) }
        assertTrue(illegalBookBind.exceptionOrNull() is IllegalArgumentException)

        // Local cleartext origin allowed strictly for configured local GReader host/port
        assertTrue(store.isLocalCleartextOriginAllowed("http", "127.0.0.1", 8080))
        assertFalse(store.isLocalCleartextOriginAllowed("http", "127.0.0.1", 9090))
        assertFalse(store.isLocalCleartextOriginAllowed("http", "example.com", 80))

        // Reauth toggling & credential update
        store.markNeedsReauth(feedbin.id, true)
        assertTrue(store.accountFor(feedbin.id)?.needsReauth == true)
        store.updateCredentials(
            feedbin.id,
            AuthCredentials.FeedbinBasic("new@example.com", "secret2"),
        )
        assertFalse(store.accountFor(feedbin.id)?.needsReauth == true)
        assertEquals("new@example.com", store.accountFor(feedbin.id)?.displayLabel)

        // Account extras storage
        assertEquals("{}", store.getAccountExtrasJson(feedbin.id))
        store.setAccountExtrasJson(feedbin.id, """{"pagesFeedId":42}""")
        assertEquals("""{"pagesFeedId":42}""", store.getAccountExtrasJson(feedbin.id))

        // Unbind and remove account
        store.unbindTab(TabSlot.LATER)
        assertNull(store.bindingFor(TabSlot.LATER))
        val previouslyBound = store.removeAccount(greader.id)
        assertEquals(setOf(TabSlot.FEED), previouslyBound)
        assertNull(store.bindingFor(TabSlot.FEED))
        assertFalse(store.hasAnyConfiguredTab())

        // localId and save_url ID isolation
        val legacyAcc = AccountRecord(
            id = AccountId("readwise_legacy"),
            provider = ProviderType.READWISE,
            displayLabel = "Token ••••0000",
            credentials = AuthCredentials.ReadwiseToken("abc", "hash"),
            useBareLocalIds = true,
        )
        assertEquals("doc42", buildLocalDocId(legacyAcc, "doc42"))
        assertEquals("feedbin_a1b2c3d4:doc42", buildLocalDocId(feedbin, "doc42"))
        assertTrue(buildSaveUrlOutboxDocId(legacyAcc.id, "https://example.com").startsWith("save_url:"))
        assertFalse(buildSaveUrlOutboxDocId(legacyAcc.id, "https://example.com").contains("readwise_legacy"))
        assertTrue(
            buildSaveUrlOutboxDocId(feedbin.id, "https://example.com")
                .startsWith("save_url:feedbin_a1b2c3d4:"),
        )
    }
}
