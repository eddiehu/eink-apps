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
import okhttp3.HttpUrl.Companion.toHttpUrl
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

    @Test
    fun `corrupted snapshot JSON recovers via re-migration or clean empty state`() = runTest {
        val kv = InMemoryCredentialKeyValueStore()
        kv.putString(DefaultAccountStore.SNAPSHOT_KEY, "{corrupted-json-payload")
        val source = FakeLegacyMigrationSource(
            LegacyReadwiseMigrationData(
                rawToken = "Bearer rw_recovered_4321",
                sessionOwnerTokenHash = sha256Hex("rw_recovered_4321"),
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

        assertEquals(1, source.readCount)
        assertEquals(1, source.clearedCount)
        assertTrue(store.stateFlow.value.legacyMigrationDone)
        assertNotNull(store.accountFor(AccountId("readwise_legacy")))
        assertEquals(AccountId("readwise_legacy"), store.bindingFor(TabSlot.FEED))

        // Corrupted snapshot without legacy source resets cleanly to empty migrated snapshot
        val kv2 = InMemoryCredentialKeyValueStore()
        kv2.putString(DefaultAccountStore.SNAPSHOT_KEY, "not json at all")
        val store2 = DefaultAccountStore(kv2)
        store2.initializeAndMigrate(null)
        assertTrue(store2.stateFlow.value.legacyMigrationDone)
        assertTrue(store2.accountsFlow.value.isEmpty())
        assertFalse(store2.hasAnyConfiguredTab())
    }

    @Test
    fun `normalizeSnapshot repairs missing hosts, blank hashes, invalid tabBindings, and orphaned extras`() = runTest {
        val kv = InMemoryCredentialKeyValueStore()
        val rwId = AccountId("rw_norm")
        val fbId = AccountId("fb_norm")
        val grId = AccountId("gr_norm")
        val rawSnapshot = """
            {
              "version": 1,
              "legacyMigrationDone": true,
              "accounts": [
                {
                  "id": "rw_norm",
                  "provider": "READWISE",
                  "displayLabel": "Token ••••abcd",
                  "serverHost": null,
                  "credentials": {
                    "type": "com.epod.reader.backends.model.AuthCredentials.ReadwiseToken",
                    "token": "Token  rw_tok_abcd ",
                    "tokenSha256": ""
                  }
                },
                {
                  "id": "fb_norm",
                  "provider": "FEEDBIN",
                  "displayLabel": "user@example.com",
                  "serverHost": null,
                  "credentials": {
                    "type": "com.epod.reader.backends.model.AuthCredentials.FeedbinBasic",
                    "email": "  user@example.com ",
                    "password": "pw"
                  }
                },
                {
                  "id": "gr_norm",
                  "provider": "GREADER",
                  "displayLabel": "bob",
                  "serverHost": null,
                  "credentials": {
                    "type": "com.epod.reader.backends.model.AuthCredentials.GReaderAuth",
                    "preset": "FRESHRSS",
                    "serverBaseUrl": " https://rss.example.com/ ",
                    "username": " bob ",
                    "password": "pw",
                    "authToken": "tok"
                  }
                }
              ],
              "tabBindings": {
                "FEED": "gr_norm",
                "LATER": "ghost_missing",
                "BOOKS": "gr_norm"
              },
              "accountExtras": {
                "fb_norm": "{\"pagesFeedId\":7}",
                "ghost_missing": "{\"stale\":true}"
              }
            }
        """.trimIndent()
        kv.putString(DefaultAccountStore.SNAPSHOT_KEY, rawSnapshot)

        val store = DefaultAccountStore(kv)
        store.initializeAndMigrate(null)

        val rw = store.accountFor(rwId)!!
        assertEquals("readwise.io", rw.serverHost)
        val rwCreds = rw.credentials as AuthCredentials.ReadwiseToken
        assertEquals("rw_tok_abcd", rwCreds.token)
        assertEquals(sha256Hex("rw_tok_abcd"), rwCreds.tokenSha256)

        val fb = store.accountFor(fbId)!!
        assertEquals("api.feedbin.com", fb.serverHost)
        assertEquals("user@example.com", (fb.credentials as AuthCredentials.FeedbinBasic).email)

        val gr = store.accountFor(grId)!!
        assertEquals("rss.example.com", gr.serverHost)
        val grCreds = gr.credentials as AuthCredentials.GReaderAuth
        assertEquals("https://rss.example.com", grCreds.serverBaseUrl)
        assertEquals("bob", grCreds.username)

        // Valid FEED binding preserved; ghost LATER & unsupported BOOKS->GReader cleared to null
        assertEquals(grId, store.bindingFor(TabSlot.FEED))
        assertNull(store.bindingFor(TabSlot.LATER))
        assertNull(store.bindingFor(TabSlot.BOOKS))

        // Orphaned extras removed while valid account extras preserved
        assertEquals("""{"pagesFeedId":7}""", store.getAccountExtrasJson(fbId))
        assertFalse("ghost_missing" in store.stateFlow.value.accountExtras)
    }

    @Test
    fun `mutation guards reject unsupported tab binds and unknown accounts without partial state updates`() = runTest {
        val kv = InMemoryCredentialKeyValueStore()
        val store = DefaultAccountStore(kv)
        store.initializeAndMigrate(null)

        val greader = AccountRecord(
            id = AccountId("gr_guard"),
            provider = ProviderType.GREADER,
            displayLabel = "alice",
            serverHost = "rss.example.com",
            credentials = AuthCredentials.GReaderAuth(
                preset = GReaderPreset.FRESHRSS,
                serverBaseUrl = "https://rss.example.com",
                username = "alice",
                password = "pw",
                authToken = "tok1",
            ),
        )

        // upsertAndBindAccount rejects unsupported tab before mutating accounts or bindings
        val badUpsert = runCatching { store.upsertAndBindAccount(greader, TabSlot.BOOKS) }
        assertTrue(badUpsert.exceptionOrNull() is IllegalArgumentException)
        assertTrue(store.accountsFlow.value.isEmpty())
        assertNull(store.bindingFor(TabSlot.BOOKS))

        // bindTab and updateCredentials throw IllegalArgumentException for unknown accountId
        assertTrue(runCatching { store.bindTab(TabSlot.FEED, AccountId("unknown_id")) }.exceptionOrNull() is IllegalArgumentException)
        assertTrue(
            runCatching {
                store.updateCredentials(
                    AccountId("unknown_id"),
                    AuthCredentials.ReadwiseToken("abc", sha256Hex("abc")),
                )
            }.exceptionOrNull() is IllegalArgumentException,
        )

        // updateCredentials updates GReaderAuth label, host, credentials, and clears needsReauth
        store.upsertAndBindAccount(greader.copy(needsReauth = true), TabSlot.FEED)
        store.updateCredentials(
            greader.id,
            AuthCredentials.GReaderAuth(
                preset = GReaderPreset.CUSTOM,
                serverBaseUrl = "https://news.newdomain.org/api/greader.php",
                username = "alice_new",
                password = "pw2",
                authToken = "tok2",
            ),
        )
        val updated = store.accountFor(greader.id)!!
        assertFalse(updated.needsReauth)
        assertEquals("alice_new", updated.displayLabel)
        assertEquals("news.newdomain.org", updated.serverHost)
        assertEquals("tok2", (updated.credentials as AuthCredentials.GReaderAuth).authToken)

        // updateRefreshedCredentials CAS succeeds only when expectedPreviousCredentials matches,
        // and returns false without mutating or throwing on mismatch or missing account.
        val currentCreds = updated.credentials
        val casOk = store.updateRefreshedCredentials(
            accountId = greader.id,
            expectedPreviousCredentials = currentCreds,
            newCredentials = (currentCreds as AuthCredentials.GReaderAuth).copy(authToken = "tok3"),
        )
        assertTrue(casOk)
        assertEquals("tok3", (store.accountFor(greader.id)!!.credentials as AuthCredentials.GReaderAuth).authToken)

        val casStale = store.updateRefreshedCredentials(
            accountId = greader.id,
            expectedPreviousCredentials = currentCreds, // stale tok2
            newCredentials = currentCreds.copy(authToken = "tok_stale_overwrite"),
        )
        assertFalse(casStale)
        assertEquals("tok3", (store.accountFor(greader.id)!!.credentials as AuthCredentials.GReaderAuth).authToken)

        store.removeAccount(greader.id)
        val casRemoved = store.updateRefreshedCredentials(
            accountId = greader.id,
            expectedPreviousCredentials = currentCreds.copy(authToken = "tok3"),
            newCredentials = currentCreds.copy(authToken = "tok_zombie"),
        )
        assertFalse(casRemoved)
        assertNull(store.accountFor(greader.id))
    }

    @Test
    fun `isLocalCleartextOriginAllowed permits local and tailscale origins while rejecting public and unspecified hosts`() = runTest {
        val kv = InMemoryCredentialKeyValueStore()
        val store = DefaultAccountStore(kv)
        store.initializeAndMigrate(null)

        val localOriginConfigs = listOf(
            "http://freshrss.lan:8080",
            "http://rss.home.arpa",
            "http://100.64.12.34:8080",
            "http://[::1]:8080",
        )
        localOriginConfigs.forEachIndexed { idx, baseUrl ->
            val host = baseUrl.toHttpUrl().host
            store.upsertAndBindAccount(
                AccountRecord(
                    id = AccountId("gr_local_$idx"),
                    provider = ProviderType.GREADER,
                    displayLabel = "u$idx",
                    serverHost = host,
                    credentials = AuthCredentials.GReaderAuth(
                        preset = GReaderPreset.CUSTOM,
                        serverBaseUrl = baseUrl,
                        username = "u$idx",
                        password = "pw",
                        authToken = "t$idx",
                    ),
                ),
                TabSlot.FEED,
            )
        }

        assertTrue(store.isLocalCleartextOriginAllowed("http", "freshrss.lan", 8080))
        assertTrue(store.isLocalCleartextOriginAllowed("http", "rss.home.arpa", 80))
        assertTrue(store.isLocalCleartextOriginAllowed("http", "100.64.12.34", 8080))
        assertTrue(store.isLocalCleartextOriginAllowed("http", "::1", 8080))
        assertFalse(store.isLocalCleartextOriginAllowed("https", "freshrss.lan", 8080))
        assertFalse(store.isLocalCleartextOriginAllowed("http", "freshrss.lan", 9090))
        assertFalse(store.isLocalCleartextOriginAllowed("http", "0.0.0.0", 80))
        assertFalse(store.isLocalCleartextOriginAllowed("http", "::", 80))

        // isLocalOriginAllowed supports configured local/private HTTPS GReader servers strictly by (scheme, host, port)
        store.upsertAndBindAccount(
            AccountRecord(
                id = AccountId("gr_local_https"),
                provider = ProviderType.GREADER,
                displayLabel = "u_https",
                serverHost = "freshrss.lan",
                credentials = AuthCredentials.GReaderAuth(
                    preset = GReaderPreset.CUSTOM,
                    serverBaseUrl = "https://freshrss.lan:8443/api/greader.php",
                    username = "u_https",
                    password = "pw",
                    authToken = "t_https",
                ),
            ),
            TabSlot.FEED,
        )
        assertTrue(store.isLocalOriginAllowed("https", "freshrss.lan", 8443))
        assertFalse(store.isLocalOriginAllowed("http", "freshrss.lan", 8443))
        assertFalse(store.isLocalOriginAllowed("https", "freshrss.lan", 443))
        assertFalse(store.isLocalOriginAllowed("https", "127.0.0.1", 443))
    }

    @Test
    fun `isLocalOriginAllowed covers MinifluxAuth for exact scheme, host, and port and rejects public HTTP`() = runTest {
        val kv = InMemoryCredentialKeyValueStore()
        val store = DefaultAccountStore(kv)
        store.initializeAndMigrate(null)

        val lanHttpAcc = AccountRecord(
            id = AccountId("mf_lan_http"),
            provider = ProviderType.MINIFLUX,
            displayLabel = "alice",
            serverHost = "miniflux.lan",
            credentials = AuthCredentials.MinifluxAuth(
                serverBaseUrl = "http://miniflux.lan:8080/",
                username = "alice",
                apiToken = "  key_1  ",
            ),
        )
        store.upsertAndBindAccount(lanHttpAcc, TabSlot.FEED)

        assertTrue(store.isLocalOriginAllowed("http", "miniflux.lan", 8080))
        assertTrue(store.isLocalCleartextOriginAllowed("http", "miniflux.lan", 8080))
        assertFalse(store.isLocalOriginAllowed("https", "miniflux.lan", 8080))
        assertFalse(store.isLocalOriginAllowed("http", "miniflux.lan", 8081))
        assertFalse(store.isLocalOriginAllowed("http", "reader.miniflux.app", 80))

        val lanHttpsAcc = AccountRecord(
            id = AccountId("mf_lan_https"),
            provider = ProviderType.MINIFLUX,
            displayLabel = "bob",
            serverHost = "192.168.1.50",
            credentials = AuthCredentials.MinifluxAuth(
                serverBaseUrl = "https://192.168.1.50:8443",
                username = "bob",
                apiToken = "key_2",
            ),
        )
        store.upsertAndBindAccount(lanHttpsAcc, null)

        assertTrue(store.isLocalOriginAllowed("https", "192.168.1.50", 8443))
        assertFalse(store.isLocalOriginAllowed("http", "192.168.1.50", 8443))

        // Verify credential normalization + identity matching
        val stored = store.accountFor(AccountId("mf_lan_http"))!!
        val creds = stored.credentials as AuthCredentials.MinifluxAuth
        assertEquals("http://miniflux.lan:8080", creds.serverBaseUrl)
        assertEquals("key_1", creds.apiToken)
        assertTrue(
            creds.matchesAccountIdentity(
                AuthCredentials.MinifluxAuth("HTTP://MINIFLUX.LAN:8080/", " alice ", "different_key"),
            ),
        )
        assertFalse(
            creds.matchesAccountIdentity(
                AuthCredentials.MinifluxAuth("http://miniflux.lan:8080", "bob", "key_1"),
            ),
        )
    }

    @Test
    fun `updateExistingAccountIfPresent updates existing account atomically and never resurrects removed account`() = runTest {
        val kv = InMemoryCredentialKeyValueStore()
        val store = DefaultAccountStore(kv)
        store.initializeAndMigrate(null)

        val accId = AccountId("rw_reauth_guard")
        val initial = AccountRecord(
            id = accId,
            provider = ProviderType.READWISE,
            displayLabel = "Token ••••1111",
            serverHost = "readwise.io",
            credentials = AuthCredentials.ReadwiseToken("tok_1111", sha256Hex("tok_1111")),
            needsReauth = true,
            useBareLocalIds = true,
            createdAtMs = 1_234L,
        )
        store.upsertAndBindAccount(initial, bindToTab = TabSlot.LATER)

        // Updating an existing account succeeds, preserves useBareLocalIds/createdAtMs, and optionally binds a tab
        val updatedOk = store.updateExistingAccountIfPresent(
            account = initial.copy(
                displayLabel = "Token ••••2222",
                credentials = AuthCredentials.ReadwiseToken("tok_2222", ""),
                needsReauth = false,
                useBareLocalIds = false,
                createdAtMs = 9_999L,
            ),
            bindToTab = TabSlot.BOOKS,
        )
        assertTrue(updatedOk)
        val afterUpdate = store.accountFor(accId)!!
        assertEquals("Token ••••2222", afterUpdate.displayLabel)
        assertFalse(afterUpdate.needsReauth)
        assertTrue(afterUpdate.useBareLocalIds)
        assertEquals(1_234L, afterUpdate.createdAtMs)
        assertEquals(accId, store.bindingFor(TabSlot.BOOKS))

        // Removing the account then calling updateExistingAccountIfPresent returns false and does NOT resurrect it
        val removedTabs = store.removeAccount(accId)
        assertEquals(setOf(TabSlot.LATER, TabSlot.BOOKS), removedTabs)
        assertNull(store.accountFor(accId))

        val resurrectAttempt = store.updateExistingAccountIfPresent(
            account = initial.copy(
                displayLabel = "Token ••••3333",
                credentials = AuthCredentials.ReadwiseToken("tok_3333", ""),
                needsReauth = false,
            ),
            bindToTab = TabSlot.LATER,
        )
        assertFalse(resurrectAttempt)
        assertNull(store.accountFor(accId))
        assertNull(store.bindingFor(TabSlot.LATER))
    }
}
