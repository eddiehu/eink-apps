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
import com.epod.reader.data.prefs.AndroidCredentialKeyValueStore
import com.epod.reader.data.prefs.AndroidLegacyReadwiseMigrationSource
import com.epod.reader.data.prefs.SharedPrefsAppPreferences
import com.epod.reader.data.xray.AndroidXRayCredentialStore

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

    @Test
    fun `AndroidXRayCredentialStore round-trips key, survives account sign-out, and recovers from corruption without plaintext fallback`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val accountStore = AndroidCredentialKeyValueStore(context)
        val xrayStore = AndroidXRayCredentialStore(context)

        accountStore.putString("acct_readwise", "rw_token_123")
        assertNull(xrayStore.getGeminiApiKey())
        assertFalse(xrayStore.hasGeminiApiKey())
        assertFalse(xrayStore.hasApiKeyFlow.value)

        // Save Gemini API key & verify round-trip + StateFlow
        xrayStore.setGeminiApiKey("  AIzaSyRobolectricTestKey1234567890  ")
        assertEquals("AIzaSyRobolectricTestKey1234567890", xrayStore.getGeminiApiKey())
        assertTrue(xrayStore.hasGeminiApiKey())
        assertTrue(xrayStore.hasApiKeyFlow.value)

        // Clearing backend account store must NOT clear isolated X-Ray API key store
        accountStore.putString("acct_readwise", null)
        assertNull(accountStore.getString("acct_readwise"))
        assertEquals("AIzaSyRobolectricTestKey1234567890", xrayStore.getGeminiApiKey())

        // Corruption / keystore failure fallback stays strictly in-memory (no plaintext prefs written)
        var createAttempts = 0
        val deletedFiles = ArrayList<String>()
        val corruptedStore = AndroidXRayCredentialStore(
            prefsProvider = {
                com.epod.eink.security.EncryptedSharedPreferencesFactory.openOrFallbackWithOps(
                    prefsFileName = "epod_reader_xray_corrupt_test",
                    legacyPlaintextPrefsFileName = null,
                    createEncrypted = {
                        createAttempts++
                        throw java.security.GeneralSecurityException("Simulated Keystore invalidation")
                    },
                    deletePrefs = { fileName ->
                        deletedFiles.add(fileName)
                        context.deleteSharedPreferences(fileName)
                    },
                )
            },
        )
        corruptedStore.setGeminiApiKey("AIzaSyEphemeralFallbackKey12345678")
        assertEquals(2, createAttempts)
        assertEquals(listOf("epod_reader_xray_corrupt_test"), deletedFiles)
        assertEquals("AIzaSyEphemeralFallbackKey12345678", corruptedStore.getGeminiApiKey())
        assertFalse(
            context.getSharedPreferences("epod_reader_xray_corrupt_test", Context.MODE_PRIVATE)
                .all.values.any { it.toString().contains("AIzaSy") },
        )
        assertFalse(
            context.getSharedPreferences(SharedPrefsAppPreferences.PREFS_NAME, Context.MODE_PRIVATE)
                .all.values.any { it.toString().contains("AIzaSy") },
        )

        // Invalid API key characters are rejected without echoing key or clobbering existing key
        var rejectedInvalid = false
        try {
            xrayStore.setGeminiApiKey("AIzaSyBad\u200BKey123456")
        } catch (err: IllegalArgumentException) {
            rejectedInvalid = true
            assertFalse(err.message.orEmpty().contains("AIzaSy"))
        }
        assertTrue(rejectedInvalid)
        assertEquals("AIzaSyRobolectricTestKey1234567890", xrayStore.getGeminiApiKey())

        // hasGeminiApiKey() reads cached StateFlow instead of re-reading prefs on every call
        var getStringCalls = 0
        val countingDelegate = com.epod.eink.security.EphemeralMemorySharedPreferences()
        val countingPrefs = object : android.content.SharedPreferences by countingDelegate {
            override fun getString(key: String?, defValue: String?): String? {
                getStringCalls++
                return countingDelegate.getString(key, defValue)
            }
        }
        val cachedStore = AndroidXRayCredentialStore(prefsProvider = { countingPrefs })
        assertFalse(cachedStore.hasGeminiApiKey())
        val callsAfterInit = getStringCalls
        assertFalse(cachedStore.hasGeminiApiKey())
        assertFalse(cachedStore.hasGeminiApiKey())
        assertEquals("hasGeminiApiKey() should not re-read prefs after init", callsAfterInit, getStringCalls)
        cachedStore.setGeminiApiKey("AIzaSyCachedCheckKey1234567890ABCD")
        assertTrue(cachedStore.hasGeminiApiKey())
        assertEquals(callsAfterInit, getStringCalls)

        // Explicit clear removes Gemini API key
        xrayStore.clearGeminiApiKey()
        assertNull(xrayStore.getGeminiApiKey())
        assertFalse(xrayStore.hasGeminiApiKey())
        assertFalse(xrayStore.hasApiKeyFlow.value)
    }
}
