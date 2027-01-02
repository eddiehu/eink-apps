package com.epod.reader.data.prefs

import android.content.SharedPreferences
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import com.epod.reader.data.db.BookShelfFilter
import com.epod.reader.data.db.BookSortOption
import com.epod.reader.data.db.BookViewMode

interface BookLibraryPreferences {
    val bookShelfFilterFlow: StateFlow<BookShelfFilter>
    val bookSortOptionFlow: StateFlow<BookSortOption>
    val bookViewModeFlow: StateFlow<BookViewMode>
    val bookPinReadingFirstFlow: StateFlow<Boolean>
    val bookStackSeriesFlow: StateFlow<Boolean>
    val lastReadBookIdFlow: StateFlow<String?>
    val lastReadLaterArticleIdFlow: StateFlow<String?>
    var persistedBookSessionJson: String?

    fun setBookShelfFilter(filter: BookShelfFilter)
    fun setBookSortOption(option: BookSortOption)
    fun setBookViewMode(mode: BookViewMode)
    fun setBookPinReadingFirst(enabled: Boolean)
    fun setBookStackSeries(enabled: Boolean)
    fun setLastReadBookId(docId: String?)
    fun setLastReadLaterArticleId(docId: String?)
}

internal class SharedPrefsBookLibraryPreferences(
    private val prefs: SharedPreferences,
) : BookLibraryPreferences {
    private val _bookShelfFilterFlow = MutableStateFlow(
        BookShelfFilter.fromStorageKey(prefs.getString(KEY_BOOK_SHELF_FILTER, null)),
    )
    private val _bookSortOptionFlow = MutableStateFlow(
        BookSortOption.fromStorageKey(prefs.getString(KEY_BOOK_SORT_OPTION, null)),
    )
    private val _bookViewModeFlow = MutableStateFlow(
        BookViewMode.fromStorageKey(prefs.getString(KEY_BOOK_VIEW_MODE, null)),
    )
    private val _bookPinReadingFirstFlow = MutableStateFlow(
        prefs.getBoolean(KEY_BOOK_PIN_READING_FIRST, true),
    )
    private val _bookStackSeriesFlow = MutableStateFlow(
        prefs.getBoolean(KEY_BOOK_STACK_SERIES, true),
    )
    private val _lastReadBookIdFlow = MutableStateFlow(
        prefs.getString(KEY_LAST_READ_BOOK_ID, null)?.trim()?.takeIf { it.isNotEmpty() },
    )
    private val _lastReadLaterArticleIdFlow = MutableStateFlow(
        prefs.getString(KEY_LAST_READ_LATER_ARTICLE_ID, null)?.trim()?.takeIf { it.isNotEmpty() },
    )

    override val bookShelfFilterFlow: StateFlow<BookShelfFilter> = _bookShelfFilterFlow.asStateFlow()
    override val bookSortOptionFlow: StateFlow<BookSortOption> = _bookSortOptionFlow.asStateFlow()
    override val bookViewModeFlow: StateFlow<BookViewMode> = _bookViewModeFlow.asStateFlow()
    override val bookPinReadingFirstFlow: StateFlow<Boolean> = _bookPinReadingFirstFlow.asStateFlow()
    override val bookStackSeriesFlow: StateFlow<Boolean> = _bookStackSeriesFlow.asStateFlow()
    override val lastReadBookIdFlow: StateFlow<String?> = _lastReadBookIdFlow.asStateFlow()
    override val lastReadLaterArticleIdFlow: StateFlow<String?> = _lastReadLaterArticleIdFlow.asStateFlow()

    override var persistedBookSessionJson: String?
        get() = prefs.getString(KEY_PERSISTED_BOOK_SESSION_JSON, null)?.takeIf { it.isNotBlank() }
        set(value) {
            if (value.isNullOrBlank()) {
                prefs.edit().remove(KEY_PERSISTED_BOOK_SESSION_JSON).apply()
            } else {
                prefs.edit().putString(KEY_PERSISTED_BOOK_SESSION_JSON, value).apply()
            }
        }

    override fun setBookShelfFilter(filter: BookShelfFilter) {
        prefs.edit().putString(KEY_BOOK_SHELF_FILTER, filter.name).apply()
        _bookShelfFilterFlow.value = filter
    }

    override fun setBookSortOption(option: BookSortOption) {
        prefs.edit().putString(KEY_BOOK_SORT_OPTION, option.name).apply()
        _bookSortOptionFlow.value = option
    }

    override fun setBookViewMode(mode: BookViewMode) {
        prefs.edit().putString(KEY_BOOK_VIEW_MODE, mode.name).apply()
        _bookViewModeFlow.value = mode
    }

    override fun setBookPinReadingFirst(enabled: Boolean) {
        prefs.edit().putBoolean(KEY_BOOK_PIN_READING_FIRST, enabled).apply()
        _bookPinReadingFirstFlow.value = enabled
    }

    override fun setBookStackSeries(enabled: Boolean) {
        prefs.edit().putBoolean(KEY_BOOK_STACK_SERIES, enabled).apply()
        _bookStackSeriesFlow.value = enabled
    }

    override fun setLastReadBookId(docId: String?) {
        val cleaned = docId?.trim()?.takeIf { it.isNotEmpty() }
        if (cleaned == null) {
            prefs.edit().remove(KEY_LAST_READ_BOOK_ID).apply()
        } else {
            prefs.edit().putString(KEY_LAST_READ_BOOK_ID, cleaned).apply()
        }
        _lastReadBookIdFlow.value = cleaned
    }

    override fun setLastReadLaterArticleId(docId: String?) {
        val cleaned = docId?.trim()?.takeIf { it.isNotEmpty() }
        if (cleaned == null) {
            prefs.edit().remove(KEY_LAST_READ_LATER_ARTICLE_ID).apply()
        } else {
            prefs.edit().putString(KEY_LAST_READ_LATER_ARTICLE_ID, cleaned).apply()
        }
        _lastReadLaterArticleIdFlow.value = cleaned
    }

    fun removeSyncResetKeys(editor: SharedPreferences.Editor) {
        editor
            .remove(KEY_PERSISTED_BOOK_SESSION_JSON)
            .remove(KEY_LAST_READ_BOOK_ID)
            .remove(KEY_LAST_READ_LATER_ARTICLE_ID)
    }

    fun resetSyncFlows() {
        _lastReadBookIdFlow.value = null
        _lastReadLaterArticleIdFlow.value = null
    }

    companion object {
        private const val KEY_PERSISTED_BOOK_SESSION_JSON = "persisted_active_book_session_json"
        private const val KEY_BOOK_SHELF_FILTER = "book_shelf_filter"
        private const val KEY_BOOK_SORT_OPTION = "book_sort_option"
        private const val KEY_BOOK_VIEW_MODE = "book_view_mode"
        private const val KEY_BOOK_PIN_READING_FIRST = "book_pin_reading_first"
        private const val KEY_BOOK_STACK_SERIES = "book_stack_series"
        private const val KEY_LAST_READ_BOOK_ID = "last_read_book_id"
        private const val KEY_LAST_READ_LATER_ARTICLE_ID = "last_read_later_article_id"
    }
}
