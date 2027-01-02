package com.epod.reader.data.db

import androidx.room.ColumnInfo
import androidx.room.Entity
import androidx.room.Index
import androidx.room.PrimaryKey
import com.epod.reader.backends.model.TabSlot

internal const val SQLITE_BIND_CHUNK_SIZE = 500

object DocumentKinds {
    const val ARTICLE = "ARTICLE"
    const val BOOK = "BOOK"
}

object DocumentLocations {
    const val FEED = "feed"
    const val LATER = "later"
    const val ARCHIVE = "archive"
}

object MutationTypes {
    const val UPDATE_PROGRESS = "UPDATE_PROGRESS"
    const val ARCHIVE_ARTICLE = "ARCHIVE_ARTICLE"
    const val MOVE_TO_LATER = "MOVE_TO_LATER"
    const val MARK_SEEN = "MARK_SEEN"
    const val MARK_UNSEEN = "MARK_UNSEEN"
    const val FINISH_BOOK = "FINISH_BOOK"
    const val RESTART_BOOK = "RESTART_BOOK"
    const val SET_BOOK_STATUS = "SET_BOOK_STATUS"
    const val CREATE_BOOK_SESSION = "CREATE_BOOK_SESSION"
    const val SET_FAVORITE = "SET_FAVORITE"
    const val SAVE_URL_TO_LATER = "SAVE_URL_TO_LATER"
}

data class TabOutboxCount(
    val tabSlot: String,
    val count: Int,
)

data class TabAccountPair(
    val tabSlot: String,
    val accountId: String,
)

data class InlineHtmlUpdate(
    val id: String,
    val isFullText: Boolean,
    val localContentPath: String,
    val charCount: Int,
)

data class LocalCoverUpdate(
    val id: String,
    val localCoverPath: String,
)

data class BookSeriesMetadataUpdate(
    val id: String,
    val seriesName: String,
    val seriesIndex: Float?,
    val seriesMetadataScanned: Boolean,
)

data class RssFeedBackfillRow(
    val id: String,
    val remoteId: String,
    val sourceUrl: String?,
    val feedPublishedAtMs: Long,
    val isFullTextFetched: Boolean,
    val isDownloaded: Boolean,
    val localContentPath: String?,
)

@Entity(
    tableName = "reader_documents",
    indices = [
        Index(value = ["tabSlot", "kind", "location", "sortTimestampMs"]),
        Index(value = ["tabSlot", "kind", "location", "feedPublishedAtMs", "id"]),
        Index(value = ["tabSlot", "accountId"]),
        Index(value = ["readwiseBookId"]),
        Index(value = ["accountId", "remoteId"]),
    ],
)
data class ReaderDocumentEntity(
    @PrimaryKey val id: String,
    val tabSlot: String = "LATER",
    val providerId: String = "readwise",
    val accountId: String = "readwise_legacy",
    val remoteId: String = id,
    val kind: String,
    val location: String,
    @ColumnInfo(name = "readwiseBookId")
    val remoteBookId: String? = null,
    val shelf: String? = null,
    val title: String,
    val author: String = "",
    val sourceName: String = "",
    val summary: String = "",
    val wordCount: Int = 0,
    val readingMinutes: Int = 0,
    val pageCount: Int = 0,
    val charCount: Int = 0,
    val coverUrl: String? = null,
    val localCoverPath: String? = null,
    val localContentPath: String? = null,
    val isDownloaded: Boolean = false,
    val isSeen: Boolean = false,
    val seenAtMs: Long = 0L,
    val readingProgress: Float = 0f,
    val lastReadAtMs: Long = 0L,
    val remoteUpdatedAtMs: Long = 0L,
    val addedAtMs: Long = 0L,
    val feedPublishedAtMs: Long = 0L,
    val sortTimestampMs: Long = 0L,
    val sourceUrl: String? = null,
    val isFavorite: Boolean = false,
    val tagsJson: String = "[]",
    val seriesName: String = "",
    val seriesIndex: Float? = null,
    val seriesMetadataScanned: Boolean = false,
    val isFullTextFetched: Boolean = true,
    val extractedContentUrl: String? = null,
    val feedId: String? = null,
    val feedHomeUrl: String? = null,
    val sourceIconUrl: String? = null,
    val isSavedToLater: Boolean = false,
) {
    val resolvedTabSlot: TabSlot
        get() = TabSlot.entries.firstOrNull { it.name == tabSlot } ?: TabSlot.LATER

    val isBook: Boolean
        get() = kind == DocumentKinds.BOOK

    val isArticle: Boolean
        get() = kind == DocumentKinds.ARTICLE

    val isActiveLaterArticle: Boolean
        get() = isArticle && resolvedTabSlot == TabSlot.LATER && location == DocumentLocations.LATER

    val isFeed: Boolean
        get() = location == DocumentLocations.FEED

    val isArchived: Boolean
        get() = location == DocumentLocations.ARCHIVE

    val isDnfBook: Boolean
        get() = isBook && shelf == "did_not_finish"

    val isFinishedBook: Boolean
        get() = isBook && !isDnfBook && (shelf == "finished" || location == DocumentLocations.ARCHIVE)

    val isDoneBook: Boolean
        get() = isFinishedBook || isDnfBook

    val bookListProgress: Float
        get() = if (isFinishedBook) 1f else readingProgress.coerceIn(0f, 1f)

    val resolvedBookStatus: BookStatus
        get() = when {
            isDnfBook -> BookStatus.DID_NOT_FINISH
            isFinishedBook -> BookStatus.FINISHED
            shelf == "want_to_read" -> BookStatus.WANT_TO_READ
            shelf == "currently_reading" || readingProgress > 0f -> BookStatus.READING
            else -> BookStatus.WANT_TO_READ
        }
}

@Entity(
    tableName = "sync_outbox",
    indices = [
        Index(value = ["tabSlot", "createdAtMs"]),
        Index(value = ["docId"]),
        Index(value = ["createdAtMs"]),
    ],
)
data class OutboxMutationEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0L,
    val tabSlot: String = "LATER",
    val accountId: String = "readwise_legacy",
    val docId: String,
    val mutationType: String,
    val payloadJson: String,
    val createdAtMs: Long,
    val attemptCount: Int = 0,
)
