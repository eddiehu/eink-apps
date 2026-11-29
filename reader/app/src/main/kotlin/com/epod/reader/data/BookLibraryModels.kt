package com.epod.reader.data

import com.epod.reader.backends.model.NormalizedBookShelf

enum class BookStatus(
    val label: String,
    val shortLabel: String,
    val mcpShelf: String,
) {
    WANT_TO_READ("Want to Read", "WTR", "want_to_read"),
    READING("Reading", "Reading", "currently_reading"),
    FINISHED("Finished", "Finished", "finished"),
    DID_NOT_FINISH("Did Not Finish", "DNF", "did_not_finish");

    val targetLocation: String
        get() = when (this) {
            WANT_TO_READ, READING -> DocumentLocations.LATER
            FINISHED, DID_NOT_FINISH -> DocumentLocations.ARCHIVE
        }

    fun toNormalizedShelf(): NormalizedBookShelf = when (this) {
        WANT_TO_READ -> NormalizedBookShelf.WANT_TO_READ
        READING -> NormalizedBookShelf.CURRENTLY_READING
        FINISHED -> NormalizedBookShelf.FINISHED
        DID_NOT_FINISH -> NormalizedBookShelf.DID_NOT_FINISH
    }

    internal val sortRank: Int
        get() = when (this) {
            READING -> 0
            WANT_TO_READ -> 1
            FINISHED -> 2
            DID_NOT_FINISH -> 3
        }

    companion object {
        fun fromStorageKey(raw: String?): BookStatus? {
            val cleaned = raw?.trim()?.takeIf { it.isNotEmpty() } ?: return null
            val norm = cleaned.lowercase().replace('-', '_').replace(' ', '_')
            return when (norm) {
                "want_to_read", "to_read", "unsorted", "wtr" -> WANT_TO_READ
                "currently_reading", "reading", "in_progress" -> READING
                "finished", "read", "completed" -> FINISHED
                "did_not_finish", "dnf", "abandoned" -> DID_NOT_FINISH
                else -> entries.firstOrNull { it.name.equals(cleaned, ignoreCase = true) }
            }
        }

        fun fromNormalizedShelf(shelf: NormalizedBookShelf?): BookStatus? = when (shelf) {
            NormalizedBookShelf.WANT_TO_READ -> WANT_TO_READ
            NormalizedBookShelf.CURRENTLY_READING -> READING
            NormalizedBookShelf.FINISHED -> FINISHED
            NormalizedBookShelf.DID_NOT_FINISH -> DID_NOT_FINISH
            null -> null
        }
    }
}

fun NormalizedBookShelf.toDbShelf(): String = when (this) {
    NormalizedBookShelf.WANT_TO_READ -> BookStatus.WANT_TO_READ.mcpShelf
    NormalizedBookShelf.CURRENTLY_READING -> BookStatus.READING.mcpShelf
    NormalizedBookShelf.FINISHED -> BookStatus.FINISHED.mcpShelf
    NormalizedBookShelf.DID_NOT_FINISH -> BookStatus.DID_NOT_FINISH.mcpShelf
}

enum class BookShelfFilter(val label: String) {
    ALL("All"),
    ACTIVE("Active"),
    DONE("Done");

    companion object {
        fun fromStorageKey(raw: String?): BookShelfFilter = when (raw?.trim()?.uppercase()) {
            "ALL" -> ALL
            "ACTIVE", "READING", "WANT_TO_READ" -> ACTIVE
            "DONE" -> DONE
            else -> ACTIVE
        }
    }
}

enum class BookSortOption(val label: String) {
    RECENT_ACTIVITY("Recent Activity"),
    TITLE("Title (A\u2013Z)"),
    AUTHOR("Author (A\u2013Z)"),
    SERIES("Series (A\u2013Z)"),
    DATE_ADDED("Date Added"),
    STATUS("Status");

    companion object {
        fun fromStorageKey(raw: String?): BookSortOption =
            entries.firstOrNull { it.name.equals(raw?.trim(), ignoreCase = true) } ?: RECENT_ACTIVITY
    }
}

enum class BookViewMode(val label: String) {
    GRID("Grid"),
    LIST("List");

    companion object {
        fun fromStorageKey(raw: String?): BookViewMode =
            entries.firstOrNull { it.name.equals(raw?.trim(), ignoreCase = true) } ?: GRID
    }
}

sealed interface BookLibraryItem {
    val stableKey: String
    val activityTimestampMs: Long
    val addedAtMs: Long

    data class SingleBook(
        val book: ReaderDocumentEntity,
        val seriesKey: String = "",
    ) : BookLibraryItem {
        override val stableKey: String get() = "book:${book.id}"
        override val activityTimestampMs: Long get() = maxOf(book.lastReadAtMs, book.addedAtMs)
        override val addedAtMs: Long get() = book.addedAtMs
    }

    data class SeriesStack(
        val seriesKey: String,
        val seriesName: String,
        val books: List<ReaderDocumentEntity>,
        val representativeBook: ReaderDocumentEntity,
        val totalCount: Int,
        val doneCount: Int,
        val readingCount: Int,
        val hasReadingBook: Boolean,
        override val activityTimestampMs: Long,
        override val addedAtMs: Long,
    ) : BookLibraryItem {
        override val stableKey: String get() = "series:$seriesKey"

        val nextBook: ReaderDocumentEntity?
            get() = books.firstOrNull { it.resolvedBookStatus == BookStatus.READING }
                ?: books.firstOrNull { it.resolvedBookStatus == BookStatus.WANT_TO_READ }

        val primaryAuthor: String
            get() = representativeBook.author.ifBlank {
                books.firstOrNull { it.author.isNotBlank() }?.author.orEmpty()
            }
    }
}
