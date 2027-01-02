package com.epod.reader.data.prefs

import android.content.Context
import com.epod.eink.security.EncryptedSharedPreferencesFactory
import com.epod.reader.backends.auth.LegacyReadwiseMigrationData
import com.epod.reader.backends.auth.LegacyReadwiseMigrationSource
import com.epod.reader.backends.auth.TabSyncStateStore
import com.epod.reader.backends.model.TabSlot
import com.epod.reader.backends.model.TabSyncState

class AndroidLegacyReadwiseMigrationSource(
    context: Context,
    private val tabSyncStateStore: TabSyncStateStore,
) : LegacyReadwiseMigrationSource {
    private val appContext = context.applicationContext

    private fun openLegacyAuthPrefs() = runCatching {
        EncryptedSharedPreferencesFactory.openOrFallback(
            context = appContext,
            prefsFileName = LEGACY_AUTH_PREFS_FILE,
            legacyPlaintextPrefsFileName = LEGACY_AUTH_FALLBACK_PREFS_FILE,
        )
    }.getOrNull()

    private fun openAppPrefs() =
        appContext.getSharedPreferences(SharedPrefsAppPreferences.PREFS_NAME, Context.MODE_PRIVATE)

    override fun readLegacyData(): LegacyReadwiseMigrationData {
        val rawToken = openLegacyAuthPrefs()?.getString(LEGACY_KEY_ACCESS_TOKEN, null)
        val appPrefs = openAppPrefs()
        return LegacyReadwiseMigrationData(
            rawToken = rawToken,
            sessionOwnerTokenHash = appPrefs.getString(SharedPrefsAppPreferences.KEY_SESSION_OWNER_TOKEN_HASH, null),
            lastReaderSyncIso = appPrefs.getString(SharedPrefsAppPreferences.KEY_LAST_READER_SYNC_ISO, null),
            lastFullSyncEpochMs = appPrefs.getLong(SharedPrefsAppPreferences.KEY_LAST_FULL_SYNC_MS, 0L).coerceAtLeast(0L),
            hasCompletedFeedBackfill = appPrefs.getBoolean(SharedPrefsAppPreferences.KEY_FEED_BACKFILL_V3, false),
            archiveNextPageCursor = appPrefs.getString(SharedPrefsAppPreferences.KEY_ARCHIVE_NEXT_PAGE_CURSOR, null),
            archivePaginationInitialized = appPrefs.getBoolean(SharedPrefsAppPreferences.KEY_ARCHIVE_PAGINATION_INITIALIZED, false),
            archiveHistoryExhausted = appPrefs.getBoolean(SharedPrefsAppPreferences.KEY_ARCHIVE_HISTORY_EXHAUSTED, false),
            feedNextPageCursor = appPrefs.getString(SharedPrefsAppPreferences.KEY_FEED_NEXT_PAGE_CURSOR, null),
            feedPaginationInitialized = appPrefs.getBoolean(SharedPrefsAppPreferences.KEY_FEED_PAGINATION_INITIALIZED, false),
            feedHistoryExhausted = appPrefs.getBoolean(SharedPrefsAppPreferences.KEY_FEED_HISTORY_EXHAUSTED, false),
            oldestLoadedFeedCutoffMs = appPrefs.getLong(SharedPrefsAppPreferences.KEY_OLDEST_LOADED_FEED_CUTOFF_MS, 0L).coerceAtLeast(0L),
        )
    }

    override fun writeMigratedTabSyncStates(statesByTab: Map<TabSlot, TabSyncState>) {
        statesByTab.forEach { (tab, state) ->
            tabSyncStateStore.save(tab, state)
        }
    }

    override fun clearLegacyAuthAndPreferences() {
        openLegacyAuthPrefs()?.edit()?.remove(LEGACY_KEY_ACCESS_TOKEN)?.commit()
        val editor = openAppPrefs().edit()
        for (key in SharedPrefsAppPreferences.ALL_LEGACY_READWISE_PREF_KEYS) {
            editor.remove(key)
        }
        editor.commit()
    }

    companion object {
        const val LEGACY_AUTH_PREFS_FILE = "epod_reader_auth_encrypted"
        const val LEGACY_AUTH_FALLBACK_PREFS_FILE = "epod_reader_auth_private"
        const val LEGACY_KEY_ACCESS_TOKEN = "readwise_access_token"
    }
}
