package com.epod.reader.data.prefs

import android.content.Context
import android.content.SharedPreferences
import com.epod.eink.storage.EInkAppearancePreferences
import com.epod.eink.storage.SafeKey
import com.epod.eink.storage.SharedPrefsEInkAppearancePreferences
import com.epod.eink.system.LauncherIconManager
import com.epod.eink.system.LauncherIconStyle
import com.epod.reader.backends.auth.TabSyncStateStore
import com.epod.reader.backends.common.SharedJson
import com.epod.reader.backends.model.TabSlot
import com.epod.reader.backends.model.TabSyncState
import com.epod.reader.engine.model.ReaderFormatting
import java.io.File
import java.nio.charset.StandardCharsets
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

enum class HomeTabKey {
    FEED,
    LATER,
    BOOKS;

    fun readingPaceBucket(): HomeTabKey = when (this) {
        FEED, LATER -> LATER
        BOOKS -> BOOKS
    }

    companion object {
        fun fromStorageKey(value: String?): HomeTabKey = when (value?.trim()?.uppercase()) {
            "FEED" -> FEED
            "LATER", "ARTICLES" -> LATER
            "BOOKS" -> BOOKS
            else -> FEED
        }
    }
}

interface AppPreferences :
    EInkAppearancePreferences,
    TabSyncStateStore,
    ReaderFormattingPreferences,
    FeedNavigationPreferences,
    BookLibraryPreferences,
    XRayPreferences {
    val postSessionsToFeedFlow: StateFlow<Boolean>
    val selectedHomeTabFlow: StateFlow<HomeTabKey>
    val lastSyncEpochMsFlow: StateFlow<Long?>
    val canLoadMoreArchiveFlow: StateFlow<Boolean>
    val canLoadMoreFeedFlow: StateFlow<Boolean>

    fun setPostSessionsToFeed(postToFeed: Boolean)
    fun setSelectedHomeTab(tab: HomeTabKey)
    fun setLastSyncEpochMs(epochMs: Long?)
    fun getGoogleDefaultFaviconSha256(): String? = null
    fun getGoogleDefaultFaviconCheckedAtMs(): Long = 0L
    fun setGoogleDefaultFaviconCache(sha256: String?, checkedAtMs: Long) {}
    fun resetSyncState()
    fun warmForStartup() {}

    companion object {
        const val MIN_FONT_SIZE_SP = ReaderFormatting.MIN_FONT_SIZE_SP
        const val MAX_FONT_SIZE_SP = ReaderFormatting.MAX_FONT_SIZE_SP
        const val DEFAULT_FONT_SIZE_SP = ReaderFormatting.DEFAULT_FONT_SIZE_SP

        const val MIN_LINE_HEIGHT = ReaderFormatting.MIN_LINE_HEIGHT
        const val MAX_LINE_HEIGHT = ReaderFormatting.MAX_LINE_HEIGHT
        const val LINE_HEIGHT_STEP = ReaderFormatting.LINE_HEIGHT_STEP
        const val DEFAULT_LINE_HEIGHT = ReaderFormatting.DEFAULT_LINE_HEIGHT
        const val MAX_BOOK_PUBLISHER_STYLE_OVERRIDES = 500
    }
}

class SharedPrefsAppPreferences private constructor(
    private val prefs: SharedPreferences,
    private val tabSyncStateDir: File?,
    private val appearancePrefs: EInkAppearancePreferences,
    private val formattingPrefs: SharedPrefsReaderFormattingPreferences,
    private val feedNavPrefs: SharedPrefsFeedNavigationPreferences,
    private val bookLibraryPrefs: SharedPrefsBookLibraryPreferences,
    private val xrayPrefs: SharedPrefsXRayPreferences,
) : AppPreferences,
    EInkAppearancePreferences by appearancePrefs,
    ReaderFormattingPreferences by formattingPrefs,
    FeedNavigationPreferences by feedNavPrefs,
    BookLibraryPreferences by bookLibraryPrefs,
    XRayPreferences by xrayPrefs {

    internal constructor(
        prefs: SharedPreferences,
        tabSyncStateDir: File? = null,
        onApplyLauncherIconStyle: (LauncherIconStyle) -> Unit = {},
    ) : this(
        prefs = prefs,
        tabSyncStateDir = tabSyncStateDir,
        appearancePrefs = SharedPrefsEInkAppearancePreferences(
            prefs = prefs,
            onApplyLauncherIconStyle = onApplyLauncherIconStyle,
        ),
        formattingPrefs = SharedPrefsReaderFormattingPreferences(prefs),
        feedNavPrefs = SharedPrefsFeedNavigationPreferences(prefs),
        bookLibraryPrefs = SharedPrefsBookLibraryPreferences(prefs),
        xrayPrefs = SharedPrefsXRayPreferences(prefs),
    )

    constructor(context: Context) : this(
        prefs = createSharedPrefs(context.applicationContext),
        onApplyLauncherIconStyle = { style ->
            LauncherIconManager.scheduleApply(context.applicationContext, style)
        },
        tabSyncStateDir = File(context.applicationContext.filesDir, TAB_SYNC_STATE_DIR_NAME),
    )

    private val tabSyncStateLock = Any()

    private val _postSessionsToFeedFlow = MutableStateFlow(prefs.getBoolean(KEY_POST_SESSIONS_TO_FEED, false))
    private val _selectedHomeTabFlow = MutableStateFlow(
        HomeTabKey.fromStorageKey(prefs.getString(KEY_SELECTED_HOME_TAB, null)),
    )
    private val _lastSyncEpochMsFlow = MutableStateFlow(
        prefs.getLong(KEY_LAST_SYNC_MS, -1L).takeIf { it > 0L },
    )
    private val paginationFlowLock = Any()
    @Volatile
    private var archiveCanLoadMoreInitialized = false
    @Volatile
    private var feedCanLoadMoreInitialized = false
    private val _canLoadMoreArchiveFlow = MutableStateFlow(false)
    private val _canLoadMoreFeedFlow = MutableStateFlow(true)
    private val _canLoadMoreArchiveReadOnly by lazy { _canLoadMoreArchiveFlow.asStateFlow() }
    private val _canLoadMoreFeedReadOnly by lazy { _canLoadMoreFeedFlow.asStateFlow() }

    override val postSessionsToFeedFlow: StateFlow<Boolean> = _postSessionsToFeedFlow.asStateFlow()
    override val selectedHomeTabFlow: StateFlow<HomeTabKey> = _selectedHomeTabFlow.asStateFlow()
    override val lastSyncEpochMsFlow: StateFlow<Long?> = _lastSyncEpochMsFlow.asStateFlow()
    override val canLoadMoreArchiveFlow: StateFlow<Boolean>
        get() {
            ensureArchivePaginationFlowInitialized()
            return _canLoadMoreArchiveReadOnly
        }
    override val canLoadMoreFeedFlow: StateFlow<Boolean>
        get() {
            ensureFeedPaginationFlowInitialized()
            return _canLoadMoreFeedReadOnly
        }

    override fun get(tab: TabSlot): TabSyncState? = synchronized(tabSyncStateLock) {
        val stateFile = tabSyncStateFile(tab)
        if (stateFile != null) {
            if (stateFile.exists() && stateFile.isFile) {
                val rawFile = runCatching { stateFile.readText(StandardCharsets.UTF_8).trim() }.getOrNull()
                    ?.takeIf { it.isNotEmpty() }
                if (rawFile != null) {
                    val decoded = runCatching {
                        SharedJson.json.decodeFromString(TabSyncState.serializer(), rawFile)
                    }.getOrNull()
                    if (prefs.contains(tabSyncStateKey(tab))) {
                        prefs.edit().remove(tabSyncStateKey(tab)).apply()
                    }
                    return decoded
                }
            }
            val legacyRaw = prefs.getString(tabSyncStateKey(tab), null)?.trim()?.takeIf { it.isNotEmpty() }
                ?: return null
            val decoded = runCatching {
                SharedJson.json.decodeFromString(TabSyncState.serializer(), legacyRaw)
            }.getOrNull()
            if (decoded != null) {
                val encoded = SharedJson.json.encodeToString(TabSyncState.serializer(), decoded)
                runCatching {
                    SafeKey.writeTextAtomically(stateFile, encoded, syncFd = false)
                }.onSuccess {
                    val editor = prefs.edit().remove(tabSyncStateKey(tab))
                    persistCanLoadMoreFlag(editor, tab, decoded)
                    editor.apply()
                }
            } else {
                prefs.edit().remove(tabSyncStateKey(tab)).apply()
            }
            return decoded
        }
        val raw = prefs.getString(tabSyncStateKey(tab), null)?.trim()?.takeIf { it.isNotEmpty() }
            ?: return null
        return runCatching {
            SharedJson.json.decodeFromString(TabSyncState.serializer(), raw)
        }.getOrNull()
    }

    override fun save(tab: TabSlot, state: TabSyncState) = synchronized(tabSyncStateLock) {
        val encoded = SharedJson.json.encodeToString(TabSyncState.serializer(), state)
        val stateFile = tabSyncStateFile(tab)
        val editor = prefs.edit()
        if (stateFile != null) {
            SafeKey.writeTextAtomically(stateFile, encoded, syncFd = false)
            editor.remove(tabSyncStateKey(tab))
        } else {
            editor.putString(tabSyncStateKey(tab), encoded)
        }
        persistCanLoadMoreFlag(editor, tab, state)
        editor.apply()
        updatePaginationFlow(tab, state)
    }

    override fun clear(tab: TabSlot) = synchronized(tabSyncStateLock) {
        tabSyncStateFile(tab)?.let { file ->
            runCatching { file.delete() }
            runCatching { File(file.parentFile, "${file.name}.tmp").delete() }
        }
        prefs.edit()
            .remove(tabSyncStateKey(tab))
            .remove(canLoadMoreKey(tab))
            .apply()
        updatePaginationFlow(tab, null)
    }

    override fun clearAll() = synchronized(tabSyncStateLock) {
        val editor = prefs.edit()
        for (tab in TabSlot.entries) {
            tabSyncStateFile(tab)?.let { file ->
                runCatching { file.delete() }
                runCatching { File(file.parentFile, "${file.name}.tmp").delete() }
            }
            editor.remove(tabSyncStateKey(tab))
            editor.remove(canLoadMoreKey(tab))
        }
        editor.apply()
        synchronized(paginationFlowLock) {
            _canLoadMoreArchiveFlow.value = computeCanLoadMoreArchive(null)
            _canLoadMoreFeedFlow.value = computeCanLoadMoreFeed(null)
            archiveCanLoadMoreInitialized = true
            feedCanLoadMoreInitialized = true
        }
    }

    override fun setPostSessionsToFeed(postToFeed: Boolean) {
        prefs.edit().putBoolean(KEY_POST_SESSIONS_TO_FEED, postToFeed).apply()
        _postSessionsToFeedFlow.value = postToFeed
    }

    override fun setSelectedHomeTab(tab: HomeTabKey) {
        prefs.edit().putString(KEY_SELECTED_HOME_TAB, tab.name).apply()
        _selectedHomeTabFlow.value = tab
    }

    override fun setLastSyncEpochMs(epochMs: Long?) {
        prefs.edit().putLong(KEY_LAST_SYNC_MS, epochMs ?: -1L).apply()
        _lastSyncEpochMsFlow.value = epochMs
    }

    override fun getGoogleDefaultFaviconSha256(): String? =
        prefs.getString(KEY_GOOGLE_DEFAULT_FAVICON_SHA256, null)?.trim()?.takeIf { it.isNotEmpty() }

    override fun getGoogleDefaultFaviconCheckedAtMs(): Long =
        prefs.getLong(KEY_GOOGLE_DEFAULT_FAVICON_CHECKED_AT_MS, 0L)

    override fun setGoogleDefaultFaviconCache(sha256: String?, checkedAtMs: Long) {
        val cleaned = sha256?.trim()?.takeIf { it.isNotEmpty() }
        val editor = prefs.edit()
        if (cleaned == null) {
            editor.remove(KEY_GOOGLE_DEFAULT_FAVICON_SHA256)
        } else {
            editor.putString(KEY_GOOGLE_DEFAULT_FAVICON_SHA256, cleaned)
        }
        if (checkedAtMs > 0L) {
            editor.putLong(KEY_GOOGLE_DEFAULT_FAVICON_CHECKED_AT_MS, checkedAtMs)
        } else {
            editor.remove(KEY_GOOGLE_DEFAULT_FAVICON_CHECKED_AT_MS)
        }
        editor.apply()
    }

    override fun resetSyncState() {
        synchronized(tabSyncStateLock) {
            val editor = prefs.edit()
                .remove(KEY_POST_SESSIONS_TO_FEED)
                .remove(KEY_LAST_SYNC_MS)
            bookLibraryPrefs.removeSyncResetKeys(editor)
            feedNavPrefs.removeSyncResetKeys(editor)
            for (tab in TabSlot.entries) {
                tabSyncStateFile(tab)?.let { file ->
                    runCatching { file.delete() }
                    runCatching { File(file.parentFile, "${file.name}.tmp").delete() }
                }
                editor.remove(tabSyncStateKey(tab))
                editor.remove(canLoadMoreKey(tab))
            }
            for (legacyKey in ALL_LEGACY_READWISE_PREF_KEYS) {
                editor.remove(legacyKey)
            }
            editor.apply()
            _postSessionsToFeedFlow.value = false
            _lastSyncEpochMsFlow.value = null
            bookLibraryPrefs.resetSyncFlows()
            feedNavPrefs.resetSyncFlows()
            synchronized(paginationFlowLock) {
                _canLoadMoreArchiveFlow.value = computeCanLoadMoreArchive(null)
                _canLoadMoreFeedFlow.value = computeCanLoadMoreFeed(null)
                archiveCanLoadMoreInitialized = true
                feedCanLoadMoreInitialized = true
            }
        }
    }

    override fun warmForStartup() {
        formattingPrefs.warmForStartup()
        ensureArchivePaginationFlowInitialized()
        ensureFeedPaginationFlowInitialized()
    }

    private fun ensureArchivePaginationFlowInitialized() {
        if (archiveCanLoadMoreInitialized) return
        synchronized(tabSyncStateLock) {
            synchronized(paginationFlowLock) {
                if (!archiveCanLoadMoreInitialized) {
                    val key = canLoadMoreKey(TabSlot.LATER)
                    val resolved = if (prefs.contains(key)) {
                        prefs.getBoolean(key, false)
                    } else {
                        val stateFile = tabSyncStateFile(TabSlot.LATER)
                        val hasStoredState = (stateFile != null && stateFile.exists()) ||
                            prefs.contains(tabSyncStateKey(TabSlot.LATER))
                        if (hasStoredState) {
                            val computed = computeCanLoadMoreArchive(get(TabSlot.LATER))
                            prefs.edit().putBoolean(key, computed).apply()
                            computed
                        } else {
                            computeCanLoadMoreArchive(null)
                        }
                    }
                    _canLoadMoreArchiveFlow.value = resolved
                    archiveCanLoadMoreInitialized = true
                }
            }
        }
    }

    private fun ensureFeedPaginationFlowInitialized() {
        if (feedCanLoadMoreInitialized) return
        synchronized(tabSyncStateLock) {
            synchronized(paginationFlowLock) {
                if (!feedCanLoadMoreInitialized) {
                    val key = canLoadMoreKey(TabSlot.FEED)
                    val resolved = if (prefs.contains(key)) {
                        prefs.getBoolean(key, true)
                    } else {
                        val stateFile = tabSyncStateFile(TabSlot.FEED)
                        val hasStoredState = (stateFile != null && stateFile.exists()) ||
                            prefs.contains(tabSyncStateKey(TabSlot.FEED))
                        if (hasStoredState) {
                            val computed = computeCanLoadMoreFeed(get(TabSlot.FEED))
                            prefs.edit().putBoolean(key, computed).apply()
                            computed
                        } else {
                            computeCanLoadMoreFeed(null)
                        }
                    }
                    _canLoadMoreFeedFlow.value = resolved
                    feedCanLoadMoreInitialized = true
                }
            }
        }
    }

    private fun computeCanLoadMoreArchive(laterState: TabSyncState?): Boolean =
        laterState != null &&
            (
                laterState.historyPaginationInitialized ||
                    !laterState.lastSyncWatermark.isNullOrBlank() ||
                    laterState.lastFullSyncEpochMs > 0L
                ) &&
            !laterState.historyExhausted

    private fun computeCanLoadMoreFeed(feedState: TabSyncState?): Boolean =
        !(feedState?.historyExhausted ?: false)

    private fun updatePaginationFlow(tab: TabSlot, state: TabSyncState?) {
        synchronized(paginationFlowLock) {
            when (tab) {
                TabSlot.LATER -> {
                    _canLoadMoreArchiveFlow.value = computeCanLoadMoreArchive(state)
                    archiveCanLoadMoreInitialized = true
                }
                TabSlot.FEED -> {
                    _canLoadMoreFeedFlow.value = computeCanLoadMoreFeed(state)
                    feedCanLoadMoreInitialized = true
                }
                TabSlot.BOOKS -> Unit
            }
        }
    }

    private fun tabSyncStateKey(tab: TabSlot): String = "tab_sync_state_${tab.name}"

    private fun canLoadMoreKey(tab: TabSlot): String = "can_load_more_${tab.name}"

    private fun tabSyncStateFile(tab: TabSlot): File? =
        tabSyncStateDir?.let { dir -> File(dir, "${tab.name}.json") }

    private fun persistCanLoadMoreFlag(
        editor: SharedPreferences.Editor,
        tab: TabSlot,
        state: TabSyncState?,
    ) {
        when (tab) {
            TabSlot.LATER -> editor.putBoolean(canLoadMoreKey(tab), computeCanLoadMoreArchive(state))
            TabSlot.FEED -> editor.putBoolean(canLoadMoreKey(tab), computeCanLoadMoreFeed(state))
            TabSlot.BOOKS -> Unit
        }
    }

    companion object {
        const val PREFS_NAME = "epod_reader_preferences"
        const val TAB_SYNC_STATE_DIR_NAME = "tab_sync_state"
        const val MAX_BOOK_PUBLISHER_STYLE_OVERRIDES = AppPreferences.MAX_BOOK_PUBLISHER_STYLE_OVERRIDES
        private const val KEY_POST_SESSIONS_TO_FEED = "post_sessions_to_feed"
        private const val KEY_SELECTED_HOME_TAB = "selected_home_tab"
        private const val KEY_LAST_SYNC_MS = "last_sync_epoch_ms"
        const val KEY_LAST_READER_SYNC_ISO = "last_reader_sync_iso"
        const val KEY_LAST_FULL_SYNC_MS = "last_full_sync_epoch_ms"
        const val KEY_FEED_BACKFILL_V3 = "feed_backfill_v3_done"
        const val KEY_TAGS_BACKFILL_V6 = "tags_backfill_v6_done"
        const val KEY_ARCHIVE_NEXT_PAGE_CURSOR = "archive_next_page_cursor"
        const val KEY_ARCHIVE_PAGINATION_INITIALIZED = "archive_pagination_initialized"
        const val KEY_ARCHIVE_HISTORY_EXHAUSTED = "archive_history_exhausted"
        const val KEY_FEED_NEXT_PAGE_CURSOR = "feed_next_page_cursor"
        const val KEY_FEED_PAGINATION_INITIALIZED = "feed_pagination_initialized"
        const val KEY_FEED_HISTORY_EXHAUSTED = "feed_history_exhausted"
        const val KEY_OLDEST_LOADED_FEED_CUTOFF_MS = "oldest_loaded_feed_cutoff_ms"
        const val KEY_SESSION_OWNER_TOKEN_HASH = "session_owner_token_hash"
        private const val KEY_GOOGLE_DEFAULT_FAVICON_SHA256 = "google_default_favicon_sha256"
        private const val KEY_GOOGLE_DEFAULT_FAVICON_CHECKED_AT_MS = "google_default_favicon_checked_at_ms"

        val ALL_LEGACY_READWISE_PREF_KEYS: List<String> = listOf(
            KEY_SESSION_OWNER_TOKEN_HASH,
            KEY_LAST_READER_SYNC_ISO,
            KEY_LAST_FULL_SYNC_MS,
            KEY_FEED_BACKFILL_V3,
            KEY_TAGS_BACKFILL_V6,
            KEY_ARCHIVE_NEXT_PAGE_CURSOR,
            KEY_ARCHIVE_PAGINATION_INITIALIZED,
            KEY_ARCHIVE_HISTORY_EXHAUSTED,
            KEY_FEED_NEXT_PAGE_CURSOR,
            KEY_FEED_PAGINATION_INITIALIZED,
            KEY_FEED_HISTORY_EXHAUSTED,
            KEY_OLDEST_LOADED_FEED_CUTOFF_MS,
        )

        private fun createSharedPrefs(appContext: Context): SharedPreferences =
            appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    }
}
