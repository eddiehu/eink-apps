package com.epod.reader.data.prefs

import android.content.SharedPreferences
import com.epod.reader.backends.common.SharedJson
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.encodeToString
import com.epod.reader.data.db.FeedDestination
import com.epod.reader.data.db.FeedSortOrder

interface FeedNavigationPreferences {
    val feedDestinationFlow: StateFlow<FeedDestination>
        get() = MutableStateFlow(FeedDestination.Directory)
    val feedShowReadFlow: StateFlow<Boolean>
        get() = MutableStateFlow(false)
    val feedSortOrderFlow: StateFlow<FeedSortOrder>
        get() = MutableStateFlow(FeedSortOrder.OLDEST_FIRST)
    val feedAutoMarkReadFlow: StateFlow<Boolean>
        get() = MutableStateFlow(true)
    val feedHideReadFeedsFlow: StateFlow<Boolean>
        get() = MutableStateFlow(false)
    val feedExpandedFolderIdsFlow: StateFlow<Set<String>>
        get() = MutableStateFlow(emptySet())

    fun setFeedDestination(destination: FeedDestination) {}
    fun setFeedShowRead(showRead: Boolean) {}
    fun setFeedSortOrder(sortOrder: FeedSortOrder) {}
    fun setFeedAutoMarkRead(enabled: Boolean) {}
    fun setFeedHideReadFeeds(hideRead: Boolean) {}
    fun setFeedExpandedFolderIds(folderIds: Set<String>) {}
    fun clearFeedNavigationState() {}
}

internal class SharedPrefsFeedNavigationPreferences(
    private val prefs: SharedPreferences,
) : FeedNavigationPreferences {
    private val _feedDestinationFlow = MutableStateFlow(
        FeedDestination.fromStorageKey(prefs.getString(KEY_FEED_DESTINATION, null)),
    )
    private val _feedShowReadFlow = MutableStateFlow(
        prefs.getBoolean(KEY_FEED_SHOW_READ, false),
    )
    private val _feedSortOrderFlow = MutableStateFlow(
        FeedSortOrder.fromStorageKey(prefs.getString(KEY_FEED_SORT_ORDER, null)),
    )
    private val _feedAutoMarkReadFlow = MutableStateFlow(
        prefs.getBoolean(KEY_FEED_AUTO_MARK_READ, true),
    )
    private val _feedHideReadFeedsFlow = MutableStateFlow(
        prefs.getBoolean(KEY_FEED_HIDE_READ_FEEDS, false),
    )
    private val _feedExpandedFolderIdsFlow = MutableStateFlow(loadFeedExpandedFolderIds())

    override val feedDestinationFlow: StateFlow<FeedDestination> = _feedDestinationFlow.asStateFlow()
    override val feedShowReadFlow: StateFlow<Boolean> = _feedShowReadFlow.asStateFlow()
    override val feedSortOrderFlow: StateFlow<FeedSortOrder> = _feedSortOrderFlow.asStateFlow()
    override val feedAutoMarkReadFlow: StateFlow<Boolean> = _feedAutoMarkReadFlow.asStateFlow()
    override val feedHideReadFeedsFlow: StateFlow<Boolean> = _feedHideReadFeedsFlow.asStateFlow()
    override val feedExpandedFolderIdsFlow: StateFlow<Set<String>> = _feedExpandedFolderIdsFlow.asStateFlow()

    override fun setFeedDestination(destination: FeedDestination) {
        prefs.edit().putString(KEY_FEED_DESTINATION, destination.toStorageKey()).apply()
        _feedDestinationFlow.value = destination
    }

    override fun setFeedShowRead(showRead: Boolean) {
        prefs.edit().putBoolean(KEY_FEED_SHOW_READ, showRead).apply()
        _feedShowReadFlow.value = showRead
    }

    override fun setFeedSortOrder(sortOrder: FeedSortOrder) {
        prefs.edit().putString(KEY_FEED_SORT_ORDER, sortOrder.name).apply()
        _feedSortOrderFlow.value = sortOrder
    }

    override fun setFeedAutoMarkRead(enabled: Boolean) {
        prefs.edit().putBoolean(KEY_FEED_AUTO_MARK_READ, enabled).apply()
        _feedAutoMarkReadFlow.value = enabled
    }

    override fun setFeedHideReadFeeds(hideRead: Boolean) {
        prefs.edit().putBoolean(KEY_FEED_HIDE_READ_FEEDS, hideRead).apply()
        _feedHideReadFeedsFlow.value = hideRead
    }

    override fun setFeedExpandedFolderIds(folderIds: Set<String>) {
        val cleaned = folderIds.asSequence()
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .sorted()
            .toList()
        if (cleaned.isEmpty()) {
            prefs.edit().remove(KEY_FEED_EXPANDED_FOLDER_IDS).apply()
            _feedExpandedFolderIdsFlow.value = emptySet()
        } else {
            val encoded = SharedJson.json.encodeToString(cleaned)
            prefs.edit().putString(KEY_FEED_EXPANDED_FOLDER_IDS, encoded).apply()
            _feedExpandedFolderIdsFlow.value = cleaned.toSet()
        }
    }

    override fun clearFeedNavigationState() {
        val editor = prefs.edit()
        removeSyncResetKeys(editor)
        editor.apply()
        resetSyncFlows()
    }

    fun removeSyncResetKeys(editor: SharedPreferences.Editor) {
        editor
            .remove(KEY_FEED_DESTINATION)
            .remove(KEY_FEED_SHOW_READ)
            .remove(KEY_FEED_EXPANDED_FOLDER_IDS)
    }

    fun resetSyncFlows() {
        _feedDestinationFlow.value = FeedDestination.Directory
        _feedShowReadFlow.value = false
        _feedExpandedFolderIdsFlow.value = emptySet()
    }

    private fun loadFeedExpandedFolderIds(): Set<String> {
        val raw = prefs.getString(KEY_FEED_EXPANDED_FOLDER_IDS, null)?.trim()
        if (raw.isNullOrEmpty()) return emptySet()
        return runCatching {
            SharedJson.json.decodeFromString<List<String>>(raw)
                .asSequence()
                .map { it.trim() }
                .filter { it.isNotEmpty() }
                .toSet()
        }.getOrDefault(emptySet())
    }

    companion object {
        private const val KEY_FEED_DESTINATION = "feed_destination"
        private const val KEY_FEED_SHOW_READ = "feed_show_read"
        private const val KEY_FEED_SORT_ORDER = "feed_sort_order"
        private const val KEY_FEED_AUTO_MARK_READ = "feed_auto_mark_read"
        private const val KEY_FEED_HIDE_READ_FEEDS = "feed_hide_read_feeds"
        private const val KEY_FEED_EXPANDED_FOLDER_IDS = "feed_expanded_folder_ids"
    }
}
