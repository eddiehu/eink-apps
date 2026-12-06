package com.epod.reader.data

import android.app.Application
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.epod.reader.backends.auth.TabSyncStateStore
import com.epod.reader.backends.model.TabSlot
import com.epod.reader.backends.model.TabSyncState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class AndroidEncryptedStoresRobolectricTest {

    @Test
    fun `AndroidCredentialKeyValueStore deletes legacy plaintext prefs and persists credential updates`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        context.getSharedPreferences(
            AndroidCredentialKeyValueStore.ACCOUNTS_LEGACY_FALLBACK_PREFS_FILE,
            Context.MODE_PRIVATE,
        ).edit()
            .putString("legacy_cred", "plaintext")
            .commit()

        val store = AndroidCredentialKeyValueStore(context)
        assertNull(store.getString("acct_readwise"))

        // Legacy plaintext file was wiped on lazy open
        assertFalse(
            context.getSharedPreferences(
                AndroidCredentialKeyValueStore.ACCOUNTS_LEGACY_FALLBACK_PREFS_FILE,
                Context.MODE_PRIVATE,
            ).contains("legacy_cred"),
        )

        store.putString("acct_readwise", "rw_token_abc")
        assertEquals("rw_token_abc", store.getString("acct_readwise"))

        store.putString("acct_readwise", null)
        assertNull(store.getString("acct_readwise"))
    }

    @Test
    fun `AndroidLegacyReadwiseMigrationSource reads prefs, writes tab states, and clears legacy keys`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        context.getSharedPreferences(
            AndroidLegacyReadwiseMigrationSource.LEGACY_AUTH_FALLBACK_PREFS_FILE,
            Context.MODE_PRIVATE,
        ).edit()
            .putString(AndroidLegacyReadwiseMigrationSource.LEGACY_KEY_ACCESS_TOKEN, "stale-plaintext-tok")
            .commit()

        context.getSharedPreferences(SharedPrefsAppPreferences.PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putString(SharedPrefsAppPreferences.KEY_SESSION_OWNER_TOKEN_HASH, "sha256_abc")
            .putString(SharedPrefsAppPreferences.KEY_LAST_READER_SYNC_ISO, "2026-12-01T10:00:00Z")
            .putLong(SharedPrefsAppPreferences.KEY_LAST_FULL_SYNC_MS, 1_796_000_000_000L)
            .putBoolean(SharedPrefsAppPreferences.KEY_FEED_BACKFILL_V3, true)
            .putString(SharedPrefsAppPreferences.KEY_ARCHIVE_NEXT_PAGE_CURSOR, "arch_cursor_2")
            .putBoolean(SharedPrefsAppPreferences.KEY_ARCHIVE_PAGINATION_INITIALIZED, true)
            .putBoolean(SharedPrefsAppPreferences.KEY_ARCHIVE_HISTORY_EXHAUSTED, false)
            .putString(SharedPrefsAppPreferences.KEY_FEED_NEXT_PAGE_CURSOR, "feed_cursor_5")
            .putBoolean(SharedPrefsAppPreferences.KEY_FEED_PAGINATION_INITIALIZED, true)
            .putBoolean(SharedPrefsAppPreferences.KEY_FEED_HISTORY_EXHAUSTED, true)
            .putLong(SharedPrefsAppPreferences.KEY_OLDEST_LOADED_FEED_CUTOFF_MS, 1_795_000_000_000L)
            .commit()

        val savedTabStates = linkedMapOf<TabSlot, TabSyncState>()
        val tabSyncStateStore = object : TabSyncStateStore {
            override fun get(tab: TabSlot): TabSyncState? = savedTabStates[tab]
            override fun save(tab: TabSlot, state: TabSyncState) {
                savedTabStates[tab] = state
            }
            override fun clear(tab: TabSlot) {
                savedTabStates.remove(tab)
            }
            override fun clearAll() {
                savedTabStates.clear()
            }
        }

        val source = AndroidLegacyReadwiseMigrationSource(
            context = context,
            tabSyncStateStore = tabSyncStateStore,
        )

        val legacy = source.readLegacyData()
        assertFalse(
            context.getSharedPreferences(
                AndroidLegacyReadwiseMigrationSource.LEGACY_AUTH_FALLBACK_PREFS_FILE,
                Context.MODE_PRIVATE,
            ).contains(AndroidLegacyReadwiseMigrationSource.LEGACY_KEY_ACCESS_TOKEN),
        )
        assertEquals("sha256_abc", legacy.sessionOwnerTokenHash)
        assertEquals("2026-12-01T10:00:00Z", legacy.lastReaderSyncIso)
        assertEquals(1_796_000_000_000L, legacy.lastFullSyncEpochMs)
        assertTrue(legacy.hasCompletedFeedBackfill)
        assertEquals("arch_cursor_2", legacy.archiveNextPageCursor)
        assertTrue(legacy.archivePaginationInitialized)
        assertFalse(legacy.archiveHistoryExhausted)
        assertEquals("feed_cursor_5", legacy.feedNextPageCursor)
        assertTrue(legacy.feedPaginationInitialized)
        assertTrue(legacy.feedHistoryExhausted)
        assertEquals(1_795_000_000_000L, legacy.oldestLoadedFeedCutoffMs)

        val feedState = TabSyncState(accountId = "readwise_legacy", backfillCompleted = true)
        val laterState = TabSyncState(accountId = "readwise_legacy", historyCursor = "arch_cursor_2")
        source.writeMigratedTabSyncStates(mapOf(TabSlot.FEED to feedState, TabSlot.LATER to laterState))
        assertEquals(feedState, savedTabStates[TabSlot.FEED])
        assertEquals(laterState, savedTabStates[TabSlot.LATER])

        source.clearLegacyAuthAndPreferences()
        val appPrefs = context.getSharedPreferences(SharedPrefsAppPreferences.PREFS_NAME, Context.MODE_PRIVATE)
        for (legacyKey in SharedPrefsAppPreferences.ALL_LEGACY_READWISE_PREF_KEYS) {
            assertFalse("Expected $legacyKey to be cleared", appPrefs.contains(legacyKey))
        }
    }
}
