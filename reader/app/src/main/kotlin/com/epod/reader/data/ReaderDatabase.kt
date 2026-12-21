package com.epod.reader.data

import android.content.Context
import androidx.room.ColumnInfo
import androidx.room.Dao
import androidx.room.Database
import androidx.room.Entity
import androidx.room.Index
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.PrimaryKey
import androidx.room.Query
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.room.Transaction
import androidx.room.Update
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase
import com.epod.reader.backends.common.SharedJson
import com.epod.reader.backends.model.TabSlot
import com.epod.reader.engine.XRayAliasMergeRecord
import com.epod.reader.engine.XRayBlockSummary
import com.epod.reader.engine.XRayBookIndexStatus
import com.epod.reader.engine.XRayBookStateRecord
import com.epod.reader.engine.XRayEntityAliasRecord
import com.epod.reader.engine.XRayEntityCategory
import com.epod.reader.engine.XRayEntityDeltaRecord
import com.epod.reader.engine.XRayEntityRecord
import com.epod.reader.engine.XRayReadingSessionRecord
import kotlinx.coroutines.flow.Flow

private const val SQLITE_BIND_CHUNK_SIZE = 500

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

@Dao
interface ReaderDocumentDao {
    @Query(
        """
        SELECT * FROM reader_documents
        WHERE tabSlot = 'LATER' AND kind = 'ARTICLE' AND location = :location
        ORDER BY
            CASE WHEN :location = 'later' THEN addedAtMs ELSE sortTimestampMs END DESC,
            id ASC
        """,
    )
    fun observeArticles(location: String): Flow<List<ReaderDocumentEntity>>

    @Query(
        """
        SELECT * FROM reader_documents
        WHERE tabSlot = 'FEED' AND kind = 'ARTICLE' AND location = 'feed'
        ORDER BY feedPublishedAtMs ASC, id ASC
        """,
    )
    fun observeFeedArticles(): Flow<List<ReaderDocumentEntity>>

    @Query(
        """
        SELECT * FROM reader_documents
        WHERE tabSlot = 'BOOKS' AND kind = 'BOOK'
        ORDER BY sortTimestampMs DESC, id ASC
        """,
    )
    fun observeBooks(): Flow<List<ReaderDocumentEntity>>

    @Query("SELECT * FROM reader_documents WHERE id = :id LIMIT 1")
    fun observeById(id: String): Flow<ReaderDocumentEntity?>

    @Query("SELECT * FROM reader_documents WHERE id = :id LIMIT 1")
    suspend fun getById(id: String): ReaderDocumentEntity?

    @Query("SELECT * FROM reader_documents WHERE id IN (:ids)")
    suspend fun getByIdsBatch(ids: List<String>): List<ReaderDocumentEntity>

    @Transaction
    suspend fun getByIds(ids: List<String>): List<ReaderDocumentEntity> {
        if (ids.isEmpty()) return emptyList()
        val results = ArrayList<ReaderDocumentEntity>(ids.size)
        for (chunk in ids.distinct().chunked(SQLITE_BIND_CHUNK_SIZE)) {
            results.addAll(getByIdsBatch(chunk))
        }
        return results
    }

    @Query("SELECT * FROM reader_documents")
    suspend fun getAll(): List<ReaderDocumentEntity>

    @Query("SELECT * FROM reader_documents WHERE isDownloaded = 1 OR localContentPath IS NOT NULL")
    suspend fun getDownloadedOrLocalDocs(): List<ReaderDocumentEntity>

    @Query(
        """
        SELECT id FROM reader_documents
        WHERE (kind = 'ARTICLE' AND location = 'later')
           OR (
               kind = 'BOOK'
               AND location != 'archive'
               AND (shelf IS NULL OR shelf NOT IN ('finished', 'did_not_finish', 'want_to_read'))
               AND (shelf = 'currently_reading' OR readingProgress > 0)
           )
        """,
    )
    suspend fun getPinnedDocIds(): List<String>

    @Query("SELECT DISTINCT tabSlot, accountId FROM reader_documents")
    suspend fun getDistinctTabAccountPairs(): List<TabAccountPair>

    @Query("SELECT id FROM reader_documents WHERE accountId = :accountId")
    suspend fun getIdsByAccountId(accountId: String): List<String>

    @Query("SELECT id FROM reader_documents WHERE tabSlot = :tabSlot AND accountId != :expectedAccountId")
    suspend fun getIdsForTabNotMatchingAccount(tabSlot: String, expectedAccountId: String): List<String>

    @Query("SELECT * FROM reader_documents WHERE tabSlot = :tabSlot")
    suspend fun getByTab(tabSlot: String): List<ReaderDocumentEntity>

    @Query("SELECT * FROM reader_documents WHERE tabSlot = :tabSlot AND accountId = :accountId")
    suspend fun getByTabAndAccount(tabSlot: String, accountId: String): List<ReaderDocumentEntity>

    @Query("SELECT remoteId FROM reader_documents WHERE tabSlot = :tabSlot AND accountId = :accountId")
    suspend fun getRemoteIdsForTabAndAccount(tabSlot: String, accountId: String): List<String>

    @Query(
        """
        SELECT * FROM reader_documents
        WHERE tabSlot = :tabSlot
          AND kind = 'ARTICLE'
          AND location = 'feed'
          AND providerId != 'readwise'
          AND isSeen = 0
        ORDER BY isFullTextFetched DESC, feedPublishedAtMs ASC, id ASC
        """,
    )
    suspend fun getRssFeedUnseenOrdered(tabSlot: String = "FEED"): List<ReaderDocumentEntity>

    @Query(
        """
        SELECT id, remoteId, sourceUrl, feedPublishedAtMs, isFullTextFetched, isDownloaded, localContentPath
        FROM reader_documents
        WHERE tabSlot = :tabSlot
          AND kind = 'ARTICLE'
          AND location = 'feed'
          AND accountId = :accountId
          AND providerId != 'readwise'
          AND isSeen = 0
          AND isFullTextFetched = :isFullTextFetched
        ORDER BY feedPublishedAtMs ASC, id ASC
        LIMIT :limit
        """,
    )
    suspend fun getRssFeedUnseenCandidatesByFullText(
        tabSlot: String,
        accountId: String,
        isFullTextFetched: Boolean,
        limit: Int,
    ): List<RssFeedBackfillRow>

    @Transaction
    suspend fun getRssFeedUnseenCandidates(
        tabSlot: String,
        accountId: String,
        limit: Int,
    ): List<RssFeedBackfillRow> {
        if (limit <= 0) return emptyList()
        val fullText = getRssFeedUnseenCandidatesByFullText(
            tabSlot = tabSlot,
            accountId = accountId,
            isFullTextFetched = true,
            limit = limit,
        )
        val remaining = limit - fullText.size
        if (remaining <= 0) return fullText
        val nonFullText = getRssFeedUnseenCandidatesByFullText(
            tabSlot = tabSlot,
            accountId = accountId,
            isFullTextFetched = false,
            limit = remaining,
        )
        return fullText + nonFullText
    }

    @Query(
        """
        SELECT id, remoteId, sourceUrl, feedPublishedAtMs, isFullTextFetched, isDownloaded, localContentPath
        FROM reader_documents
        WHERE tabSlot = :tabSlot
          AND kind = 'ARTICLE'
          AND location = 'feed'
          AND accountId = :accountId
          AND providerId != 'readwise'
          AND isSeen = 0
          AND isDownloaded = 1
          AND localContentPath IS NOT NULL
          AND isFullTextFetched = :isFullTextFetched
        ORDER BY feedPublishedAtMs ASC, id ASC
        LIMIT :limit
        """,
    )
    suspend fun getRssFeedDownloadedUnseenCandidatesByFullText(
        tabSlot: String,
        accountId: String,
        isFullTextFetched: Boolean,
        limit: Int,
    ): List<RssFeedBackfillRow>

    @Transaction
    suspend fun getRssFeedDownloadedUnseenCandidates(
        tabSlot: String,
        accountId: String,
        limit: Int,
    ): List<RssFeedBackfillRow> {
        if (limit <= 0) return emptyList()
        val fullText = getRssFeedDownloadedUnseenCandidatesByFullText(
            tabSlot = tabSlot,
            accountId = accountId,
            isFullTextFetched = true,
            limit = limit,
        )
        val remaining = limit - fullText.size
        if (remaining <= 0) return fullText
        val nonFullText = getRssFeedDownloadedUnseenCandidatesByFullText(
            tabSlot = tabSlot,
            accountId = accountId,
            isFullTextFetched = false,
            limit = remaining,
        )
        return fullText + nonFullText
    }

    @Query("SELECT id FROM reader_documents WHERE tabSlot = :tabSlot")
    suspend fun getIdsByTab(tabSlot: String): List<String>

    @Query("SELECT EXISTS(SELECT 1 FROM reader_documents LIMIT 1)")
    suspend fun hasAnyDocuments(): Boolean

    @Query("SELECT EXISTS(SELECT 1 FROM reader_documents WHERE tabSlot = :tabSlot LIMIT 1)")
    suspend fun hasAnyDocumentsInTab(tabSlot: String): Boolean

    @Query(
        """
        SELECT id FROM reader_documents
        WHERE tabSlot = 'BOOKS' AND kind = 'BOOK'
        """,
    )
    suspend fun getAllBookIds(): List<String>

    @Query(
        """
        SELECT * FROM reader_documents
        WHERE tabSlot = :tabSlot AND (
            (kind = 'ARTICLE' AND location = 'later' AND isDownloaded = 0)
            OR (kind = 'BOOK' AND (
                (localCoverPath IS NULL AND coverUrl IS NOT NULL AND coverUrl != '')
                OR (
                    location != 'archive'
                    AND (shelf IS NULL OR shelf NOT IN ('finished', 'did_not_finish'))
                    AND (shelf = 'currently_reading' OR (readingProgress > 0 AND (shelf IS NULL OR shelf != 'want_to_read')))
                    AND isDownloaded = 0
                )
            ))
        )
        """,
    )
    suspend fun getPendingAutoDownloadCandidatesForTab(tabSlot: String): List<ReaderDocumentEntity>

    @Query(
        """
        SELECT * FROM reader_documents
        WHERE tabSlot = 'BOOKS' AND kind = 'BOOK' AND seriesMetadataScanned = 0
        """,
    )
    suspend fun getUnscannedBookCandidates(): List<ReaderDocumentEntity>

    @Query(
        """
        SELECT id FROM reader_documents
        WHERE tabSlot = 'BOOKS' AND kind = 'BOOK'
        ORDER BY sortTimestampMs DESC, id ASC
        LIMIT :limit
        """,
    )
    suspend fun getTopBookIds(limit: Int = 4): List<String>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(entity: ReaderDocumentEntity)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertAll(entities: List<ReaderDocumentEntity>)

    @Query("DELETE FROM reader_documents WHERE id IN (:ids)")
    suspend fun deleteByIdsBatch(ids: List<String>)

    @Transaction
    suspend fun deleteByIds(ids: List<String>) {
        if (ids.isEmpty()) return
        ids.chunked(SQLITE_BIND_CHUNK_SIZE).forEach { deleteByIdsBatch(it) }
    }

    @Query("DELETE FROM reader_documents WHERE tabSlot = :tabSlot AND id IN (:ids)")
    suspend fun deleteByIdsForTabBatch(tabSlot: String, ids: List<String>)

    @Transaction
    suspend fun deleteByIdsForTab(tabSlot: String, ids: List<String>) {
        if (ids.isEmpty()) return
        ids.distinct().chunked(SQLITE_BIND_CHUNK_SIZE - 1).forEach {
            deleteByIdsForTabBatch(tabSlot, it)
        }
    }

    @Query("DELETE FROM reader_documents WHERE tabSlot = :tabSlot")
    suspend fun deleteByTab(tabSlot: String)

    @Query("DELETE FROM reader_documents WHERE accountId NOT IN (:validAccountIds)")
    suspend fun deleteNotInAccountIds(validAccountIds: List<String>)

    @Transaction
    suspend fun deleteOrphanedAccountRows(validAccountIds: Set<String>) {
        if (validAccountIds.isEmpty()) {
            clearAll()
        } else {
            deleteNotInAccountIds(validAccountIds.toList())
        }
    }

    @Query("DELETE FROM reader_documents")
    suspend fun clearAll()

    @Query(
        """
        UPDATE reader_documents
        SET isDownloaded = :isDownloaded,
            localContentPath = :localContentPath,
            localCoverPath = CASE WHEN :clearCover THEN NULL ELSE COALESCE(:localCoverPath, localCoverPath) END,
            charCount = CASE WHEN :charCount > 0 THEN :charCount ELSE charCount END
        WHERE id = :id
        """,
    )
    suspend fun updateDownloadState(
        id: String,
        isDownloaded: Boolean,
        localContentPath: String?,
        localCoverPath: String?,
        clearCover: Boolean = false,
        charCount: Int = 0,
    )

    @Query(
        """
        UPDATE reader_documents
        SET isFullTextFetched = :isFullTextFetched,
            isDownloaded = :isDownloaded,
            localContentPath = :localContentPath,
            charCount = CASE WHEN :charCount > 0 THEN :charCount ELSE charCount END,
            wordCount = CASE WHEN :wordCount > 0 THEN :wordCount ELSE wordCount END,
            readingMinutes = CASE WHEN :readingMinutes > 0 THEN :readingMinutes ELSE readingMinutes END,
            title = COALESCE(:title, title),
            author = COALESCE(:author, author),
            sourceUrl = COALESCE(:sourceUrl, sourceUrl)
        WHERE id = :id
        """,
    )
    suspend fun updateFullTextState(
        id: String,
        isFullTextFetched: Boolean,
        isDownloaded: Boolean,
        localContentPath: String?,
        charCount: Int,
        wordCount: Int,
        readingMinutes: Int,
        title: String? = null,
        author: String? = null,
        sourceUrl: String? = null,
    )

    @Query("UPDATE reader_documents SET charCount = :charCount WHERE id = :id")
    suspend fun updateCharCount(id: String, charCount: Int)

    @Query("UPDATE reader_documents SET sourceUrl = :sourceUrl WHERE id = :id")
    suspend fun updateSourceUrl(id: String, sourceUrl: String?)

    @Query(
        """
        UPDATE reader_documents
        SET localCoverPath = :localCoverPath
        WHERE id = :id
        """,
    )
    suspend fun updateLocalCoverPath(id: String, localCoverPath: String?)

    @Query(
        """
        UPDATE reader_documents
        SET readingProgress = :readingProgress,
            lastReadAtMs = :lastReadAtMs,
            sortTimestampMs = MAX(:lastReadAtMs, addedAtMs)
        WHERE id = :id
        """,
    )
    suspend fun updateLocalProgress(
        id: String,
        readingProgress: Float,
        lastReadAtMs: Long,
    )

    @Query(
        """
        UPDATE reader_documents
        SET isSeen = :isSeen,
            seenAtMs = CASE
                WHEN :isSeen = 1 THEN CASE WHEN seenAtMs > 0 THEN seenAtMs ELSE :seenAtMs END
                ELSE 0
            END
        WHERE id IN (:ids)
        """,
    )
    suspend fun updateSeenStateBatch(ids: List<String>, isSeen: Boolean, seenAtMs: Long)

    @Transaction
    suspend fun updateSeenState(ids: List<String>, isSeen: Boolean, seenAtMs: Long = 0L) {
        if (ids.isEmpty()) return
        ids.chunked(SQLITE_BIND_CHUNK_SIZE).forEach { updateSeenStateBatch(it, isSeen, seenAtMs) }
    }

    @Query("UPDATE reader_documents SET isFavorite = :isFavorite, tagsJson = :tagsJson WHERE id = :id")
    suspend fun updateFavoriteState(id: String, isFavorite: Boolean, tagsJson: String)

    @Query("UPDATE reader_documents SET isSavedToLater = :isSavedToLater WHERE id = :id")
    suspend fun updateSavedToLater(id: String, isSavedToLater: Boolean)

    @Query(
        """
        UPDATE reader_documents
        SET seriesName = :seriesName,
            seriesIndex = :seriesIndex,
            seriesMetadataScanned = :seriesMetadataScanned
        WHERE id = :id
        """,
    )
    suspend fun updateBookSeriesMetadata(
        id: String,
        seriesName: String,
        seriesIndex: Float?,
        seriesMetadataScanned: Boolean,
    )

    @Query(
        """
        UPDATE reader_documents
        SET isDownloaded = 0,
            localContentPath = NULL
        WHERE id IN (:ids)
        """,
    )
    suspend fun resetUnpinnedDownloadStateBatch(ids: List<String>)

    @Transaction
    suspend fun resetUnpinnedDownloadStateByIds(ids: List<String>) {
        if (ids.isEmpty()) return
        ids.distinct().chunked(SQLITE_BIND_CHUNK_SIZE).forEach { resetUnpinnedDownloadStateBatch(it) }
    }

    @Transaction
    suspend fun updateFullTextBatch(updates: List<InlineHtmlUpdate>) {
        for (u in updates) {
            updateFullTextState(
                id = u.id,
                isFullTextFetched = u.isFullText,
                isDownloaded = true,
                localContentPath = u.localContentPath,
                charCount = u.charCount,
                wordCount = 0,
                readingMinutes = 0,
            )
        }
    }

    @Transaction
    suspend fun updateLocalCoverPathsBatch(updates: List<LocalCoverUpdate>) {
        for (u in updates) {
            updateLocalCoverPath(id = u.id, localCoverPath = u.localCoverPath)
        }
    }

    @Transaction
    suspend fun updateBookSeriesMetadataBatch(updates: List<BookSeriesMetadataUpdate>) {
        for (u in updates) {
            updateBookSeriesMetadata(
                id = u.id,
                seriesName = u.seriesName,
                seriesIndex = u.seriesIndex,
                seriesMetadataScanned = u.seriesMetadataScanned,
            )
        }
    }
}

@Dao
interface OutboxDao {
    @Query("SELECT * FROM sync_outbox ORDER BY createdAtMs ASC, id ASC")
    suspend fun getAllOrdered(): List<OutboxMutationEntity>

    @Query("SELECT * FROM sync_outbox WHERE id = :id LIMIT 1")
    suspend fun getById(id: Long): OutboxMutationEntity?

    @Query("SELECT * FROM sync_outbox WHERE tabSlot = :tabSlot ORDER BY createdAtMs ASC, id ASC")
    suspend fun getOrderedForTab(tabSlot: String): List<OutboxMutationEntity>

    @Query(
        """
        SELECT EXISTS(
            SELECT 1 FROM sync_outbox
            WHERE tabSlot = :tabSlot AND docId = :docId AND mutationType = :mutationType AND id > :minId
            LIMIT 1
        )
        """,
    )
    suspend fun hasNewerMutation(
        tabSlot: String,
        docId: String,
        mutationType: String,
        minId: Long,
    ): Boolean

    @Query("SELECT DISTINCT tabSlot, accountId FROM sync_outbox")
    suspend fun getDistinctTabAccountPairs(): List<TabAccountPair>

    @Query("SELECT id FROM sync_outbox WHERE tabSlot = :tabSlot AND accountId != :expectedAccountId")
    suspend fun getIdsForTabNotMatchingAccount(tabSlot: String, expectedAccountId: String): List<Long>

    @Query("SELECT * FROM sync_outbox WHERE docId IN (:docIds) ORDER BY createdAtMs ASC, id ASC")
    suspend fun getByDocIdsBatch(docIds: List<String>): List<OutboxMutationEntity>

    @Transaction
    suspend fun getByDocIds(docIds: List<String>): List<OutboxMutationEntity> {
        if (docIds.isEmpty()) return emptyList()
        val results = ArrayList<OutboxMutationEntity>()
        for (chunk in docIds.distinct().chunked(SQLITE_BIND_CHUNK_SIZE)) {
            results.addAll(getByDocIdsBatch(chunk))
        }
        return results
    }

    @Query("SELECT tabSlot, COUNT(*) AS count FROM sync_outbox GROUP BY tabSlot")
    fun countByTab(): Flow<List<TabOutboxCount>>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insert(mutation: OutboxMutationEntity): Long

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertAll(mutations: List<OutboxMutationEntity>)

    @Query("DELETE FROM sync_outbox WHERE id IN (:ids)")
    suspend fun deleteByIdsBatch(ids: List<Long>)

    @Transaction
    suspend fun deleteByIds(ids: List<Long>) {
        if (ids.isEmpty()) return
        ids.chunked(SQLITE_BIND_CHUNK_SIZE).forEach { deleteByIdsBatch(it) }
    }

    @Query("DELETE FROM sync_outbox WHERE docId = :docId")
    suspend fun deleteByDocId(docId: String)

    @Query("UPDATE sync_outbox SET tabSlot = :tabSlot, accountId = :accountId WHERE docId = :docId")
    suspend fun rebindDocTabAndAccount(docId: String, tabSlot: String, accountId: String)

    @Query("DELETE FROM sync_outbox WHERE docId = :docId AND mutationType IN (:types)")
    suspend fun deleteByDocAndTypes(docId: String, types: List<String>)

    @Query("DELETE FROM sync_outbox WHERE docId IN (:docIds) AND mutationType IN (:types)")
    suspend fun deleteByDocsAndTypesBatch(docIds: List<String>, types: List<String>)

    @Transaction
    suspend fun deleteByDocsAndTypes(docIds: List<String>, types: List<String>) {
        if (docIds.isEmpty() || types.isEmpty()) return
        val distinctTypes = types.distinct()
        val docChunkSize = (SQLITE_BIND_CHUNK_SIZE - distinctTypes.size).coerceAtLeast(1)
        docIds.distinct().chunked(docChunkSize).forEach { chunk ->
            deleteByDocsAndTypesBatch(chunk, distinctTypes)
        }
    }

    @Query("DELETE FROM sync_outbox WHERE tabSlot = :tabSlot AND docId IN (:docIds) AND mutationType IN (:types)")
    suspend fun deleteByDocsAndTypesForTabBatch(
        tabSlot: String,
        docIds: List<String>,
        types: List<String>,
    )

    @Transaction
    suspend fun deleteByDocsAndTypesForTab(
        tabSlot: String,
        docIds: List<String>,
        types: List<String>,
    ) {
        if (docIds.isEmpty() || types.isEmpty()) return
        val distinctTypes = types.distinct()
        val docChunkSize = (SQLITE_BIND_CHUNK_SIZE - distinctTypes.size - 1).coerceAtLeast(1)
        docIds.distinct().chunked(docChunkSize).forEach { chunk ->
            deleteByDocsAndTypesForTabBatch(tabSlot, chunk, distinctTypes)
        }
    }

    @Query("DELETE FROM sync_outbox WHERE tabSlot = :tabSlot")
    suspend fun deleteByTab(tabSlot: String)

    @Query("DELETE FROM sync_outbox WHERE accountId NOT IN (:validAccountIds)")
    suspend fun deleteNotInAccountIds(validAccountIds: List<String>)

    @Transaction
    suspend fun deleteOrphanedAccountMutations(validAccountIds: Set<String>) {
        if (validAccountIds.isEmpty()) {
            clearAll()
        } else {
            deleteNotInAccountIds(validAccountIds.toList())
        }
    }

    @Query("UPDATE sync_outbox SET attemptCount = attemptCount + 1 WHERE id IN (:ids)")
    suspend fun incrementAttemptCountBatch(ids: List<Long>)

    @Transaction
    suspend fun incrementAttemptCountByIds(ids: List<Long>) {
        if (ids.isEmpty()) return
        ids.chunked(SQLITE_BIND_CHUNK_SIZE).forEach { incrementAttemptCountBatch(it) }
    }

    @Query("DELETE FROM sync_outbox")
    suspend fun clearAll()
}

@Entity(
    tableName = "xray_book_state",
)
data class XRayBookStateEntity(
    @PrimaryKey val docId: String,
    val contentHash: String,
    val modelId: String,
    val status: String,
    val totalBlocks: Int,
    val completedBlocks: Int,
    val estimatedTokens: Int,
    val lastError: String? = null,
    val updatedAtMs: Long,
    val requestedOnCellular: Boolean = false,
    @ColumnInfo(defaultValue = "NULL") val targetBlocks: Int? = null,
) {
    val resolvedStatus: XRayBookIndexStatus
        get() = XRayBookIndexStatus.fromStorage(status)

    fun toRecord(): XRayBookStateRecord = XRayBookStateRecord(
        docId = docId,
        contentHash = contentHash,
        status = resolvedStatus,
        totalBlocks = totalBlocks,
        completedBlocks = completedBlocks,
        lastError = lastError,
        targetBlocks = targetBlocks,
    )
}

@Entity(
    tableName = "xray_blocks",
    primaryKeys = ["docId", "blockIndex"],
)
data class XRayBlockEntity(
    val docId: String,
    val blockIndex: Int,
    val title: String,
    val startCharOffset: Int,
    val endCharOffset: Int,
    val blockSummary: String? = null,
    val storySoFar: String? = null,
    val actIndex: Int = 0,
) {
    fun toSummary(): XRayBlockSummary = XRayBlockSummary(
        blockIndex = blockIndex,
        title = title,
        startCharOffset = startCharOffset,
        endCharOffset = endCharOffset,
        blockSummary = blockSummary,
        storySoFar = storySoFar,
        actIndex = actIndex,
    )
}

@Entity(
    tableName = "xray_entities",
    primaryKeys = ["docId", "entityId"],
    indices = [
        Index(value = ["docId", "firstBlockIndex", "entityId"]),
    ],
)
data class XRayEntityRow(
    val docId: String,
    val entityId: String,
    val category: String,
    val canonicalName: String,
    val firstBlockIndex: Int,
) {
    fun toRecord(): XRayEntityRecord = XRayEntityRecord(
        entityId = entityId,
        category = XRayEntityCategory.fromStorageOrDefault(category),
        canonicalName = canonicalName,
        firstBlockIndex = firstBlockIndex,
    )
}

@Entity(
    tableName = "xray_entity_aliases",
    primaryKeys = ["docId", "entityId", "aliasLower"],
    indices = [
        Index(value = ["docId", "firstBlockIndex"]),
    ],
)
data class XRayEntityAliasRow(
    val docId: String,
    val entityId: String,
    val aliasLower: String,
    val alias: String,
    val firstBlockIndex: Int,
) {
    fun toRecord(): XRayEntityAliasRecord = XRayEntityAliasRecord(
        entityId = entityId,
        alias = alias,
        firstBlockIndex = firstBlockIndex,
    )
}

@Entity(
    tableName = "xray_entity_deltas",
    primaryKeys = ["docId", "entityId", "blockIndex"],
    indices = [
        Index(value = ["docId", "blockIndex"]),
    ],
)
data class XRayEntityDeltaRow(
    val docId: String,
    val entityId: String,
    val blockIndex: Int,
    val bioSnapshot: String,
    val eventInBlock: String,
) {
    fun toRecord(): XRayEntityDeltaRecord = XRayEntityDeltaRecord(
        entityId = entityId,
        blockIndex = blockIndex,
        bioSnapshot = bioSnapshot,
        eventInBlock = eventInBlock,
    )
}

@Entity(
    tableName = "xray_alias_merges",
    primaryKeys = ["docId", "sourceEntityId", "targetEntityId"],
    indices = [
        Index(value = ["docId", "revealedAtBlock"]),
    ],
)
data class XRayAliasMergeRow(
    val docId: String,
    val sourceEntityId: String,
    val targetEntityId: String,
    val revealedAtBlock: Int,
) {
    fun toRecord(): XRayAliasMergeRecord = XRayAliasMergeRecord(
        sourceEntityId = sourceEntityId,
        targetEntityId = targetEntityId,
        revealedAtBlock = revealedAtBlock,
    )
}

@Entity(
    tableName = "reading_session_history",
    indices = [
        Index(value = ["docId", "endTimeMs"]),
    ],
)
data class ReadingSessionHistoryEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0L,
    val docId: String,
    val startTimeMs: Long,
    val endTimeMs: Long,
    val durationSeconds: Int,
    val startProgress: Float,
    val endProgress: Float,
    val startCharOffset: Int? = null,
    val endCharOffset: Int? = null,
) {
    fun toXRayRecord(): XRayReadingSessionRecord = XRayReadingSessionRecord(
        sessionId = id,
        startTimeMs = startTimeMs,
        endTimeMs = endTimeMs,
        durationSeconds = durationSeconds,
        startProgress = startProgress,
        endProgress = endProgress,
        startCharOffset = startCharOffset,
        endCharOffset = endCharOffset,
    )
}

@Dao
interface XRayDao {
    @Query("SELECT * FROM xray_book_state WHERE docId = :docId LIMIT 1")
    fun observeBookState(docId: String): Flow<XRayBookStateEntity?>

    @Query("SELECT * FROM xray_book_state ORDER BY updatedAtMs DESC")
    fun observeAllBookStates(): Flow<List<XRayBookStateEntity>>

    @Query("SELECT * FROM xray_book_state WHERE docId = :docId LIMIT 1")
    suspend fun getBookState(docId: String): XRayBookStateEntity?

    @Query("SELECT * FROM xray_book_state ORDER BY updatedAtMs DESC")
    suspend fun getAllBookStates(): List<XRayBookStateEntity>

    @Query("SELECT docId FROM xray_book_state")
    suspend fun getAllBookStateDocIds(): List<String>

    @Query(
        """
        SELECT * FROM xray_book_state
        WHERE status IN ('QUEUED', 'INDEXING')
        ORDER BY requestedOnCellular DESC, updatedAtMs ASC, docId ASC
        """,
    )
    suspend fun getPendingBookStates(): List<XRayBookStateEntity>

    @Query("SELECT EXISTS(SELECT 1 FROM xray_book_state LIMIT 1)")
    suspend fun hasAnyBookState(): Boolean

    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insertBookStateIfAbsent(state: XRayBookStateEntity): Long

    @Update
    suspend fun updateBookState(state: XRayBookStateEntity)

    @Transaction
    suspend fun upsertBookState(state: XRayBookStateEntity) {
        if (insertBookStateIfAbsent(state) == -1L) {
            updateBookState(state)
        }
    }

    @Query(
        """
        UPDATE xray_book_state
        SET status = :status,
            lastError = :lastError,
            updatedAtMs = :updatedAtMs
        WHERE docId = :docId
        """,
    )
    suspend fun updateBookStatus(
        docId: String,
        status: String,
        lastError: String?,
        updatedAtMs: Long,
    )

    @Query(
        """
        UPDATE xray_book_state
        SET status = :status,
            modelId = :modelId,
            requestedOnCellular = :requestedOnCellular,
            targetBlocks = :targetBlocks,
            lastError = :lastError,
            updatedAtMs = :updatedAtMs
        WHERE docId = :docId
        """,
    )
    suspend fun updateBookQueueState(
        docId: String,
        status: String,
        modelId: String,
        requestedOnCellular: Boolean,
        targetBlocks: Int?,
        lastError: String?,
        updatedAtMs: Long,
    )

    @Query(
        """
        UPDATE xray_book_state
        SET targetBlocks = :targetBlocks,
            updatedAtMs = :updatedAtMs
        WHERE docId = :docId
        """,
    )
    suspend fun updateBookTargetBlocks(
        docId: String,
        targetBlocks: Int?,
        updatedAtMs: Long,
    )

    @Query(
        """
        UPDATE xray_book_state
        SET completedBlocks = :completedBlocks,
            status = :status,
            targetBlocks = :targetBlocks,
            lastError = :lastError,
            updatedAtMs = :updatedAtMs
        WHERE docId = :docId
        """,
    )
    suspend fun updateBookProgress(
        docId: String,
        completedBlocks: Int,
        status: String,
        targetBlocks: Int?,
        lastError: String?,
        updatedAtMs: Long,
    )

    @Query("SELECT * FROM xray_blocks WHERE docId = :docId ORDER BY blockIndex ASC")
    suspend fun getBlocks(docId: String): List<XRayBlockEntity>

    @Query(
        """
        SELECT * FROM xray_blocks
        WHERE docId = :docId AND blockIndex < :cutoffExclusive AND blockSummary IS NOT NULL
        ORDER BY blockIndex ASC
        """,
    )
    suspend fun getCompletedBlocksUpTo(docId: String, cutoffExclusive: Int): List<XRayBlockEntity>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertBlocks(blocks: List<XRayBlockEntity>)

    @Query(
        """
        UPDATE xray_blocks
        SET blockSummary = :blockSummary,
            storySoFar = :storySoFar
        WHERE docId = :docId AND blockIndex = :blockIndex
        """,
    )
    suspend fun updateBlockSummary(
        docId: String,
        blockIndex: Int,
        blockSummary: String,
        storySoFar: String?,
    )

    @Query("SELECT * FROM xray_entities WHERE docId = :docId ORDER BY firstBlockIndex ASC, entityId ASC")
    suspend fun getEntities(docId: String): List<XRayEntityRow>

    @Query(
        """
        SELECT * FROM xray_entities
        WHERE docId = :docId AND firstBlockIndex < :cutoffExclusive
        ORDER BY firstBlockIndex ASC, entityId ASC
        """,
    )
    suspend fun getEntitiesUpTo(docId: String, cutoffExclusive: Int): List<XRayEntityRow>

    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insertEntitiesIgnore(entities: List<XRayEntityRow>)

    @Query("SELECT * FROM xray_entity_aliases WHERE docId = :docId ORDER BY firstBlockIndex ASC, aliasLower ASC")
    suspend fun getAliases(docId: String): List<XRayEntityAliasRow>

    @Query(
        """
        SELECT * FROM xray_entity_aliases
        WHERE docId = :docId AND firstBlockIndex < :cutoffExclusive
        ORDER BY firstBlockIndex ASC, aliasLower ASC
        """,
    )
    suspend fun getAliasesUpTo(docId: String, cutoffExclusive: Int): List<XRayEntityAliasRow>

    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insertAliasesIgnore(aliases: List<XRayEntityAliasRow>)

    @Query("SELECT * FROM xray_entity_deltas WHERE docId = :docId ORDER BY blockIndex ASC, entityId ASC")
    suspend fun getDeltas(docId: String): List<XRayEntityDeltaRow>

    @Query(
        """
        SELECT * FROM xray_entity_deltas
        WHERE docId = :docId AND blockIndex < :cutoffExclusive
        ORDER BY blockIndex ASC, entityId ASC
        """,
    )
    suspend fun getDeltasUpTo(docId: String, cutoffExclusive: Int): List<XRayEntityDeltaRow>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertDeltas(deltas: List<XRayEntityDeltaRow>)

    @Query("SELECT * FROM xray_alias_merges WHERE docId = :docId ORDER BY revealedAtBlock ASC, sourceEntityId ASC")
    suspend fun getAliasMerges(docId: String): List<XRayAliasMergeRow>

    @Query(
        """
        SELECT * FROM xray_alias_merges
        WHERE docId = :docId AND revealedAtBlock < :cutoffExclusive
        ORDER BY revealedAtBlock ASC, sourceEntityId ASC
        """,
    )
    suspend fun getAliasMergesUpTo(docId: String, cutoffExclusive: Int): List<XRayAliasMergeRow>

    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insertAliasMergesIgnore(merges: List<XRayAliasMergeRow>)

    @Query("DELETE FROM xray_alias_merges WHERE docId = :docId")
    suspend fun deleteAliasMergesForDoc(docId: String)

    @Query("DELETE FROM xray_entity_deltas WHERE docId = :docId")
    suspend fun deleteDeltasForDoc(docId: String)

    @Query("DELETE FROM xray_entity_aliases WHERE docId = :docId")
    suspend fun deleteAliasesForDoc(docId: String)

    @Query("DELETE FROM xray_entities WHERE docId = :docId")
    suspend fun deleteEntitiesForDoc(docId: String)

    @Query("DELETE FROM xray_blocks WHERE docId = :docId")
    suspend fun deleteBlocksForDoc(docId: String)

    @Query("DELETE FROM xray_book_state WHERE docId = :docId")
    suspend fun deleteBookStateForDoc(docId: String)

    @Transaction
    suspend fun deleteBookXRay(docId: String) {
        deleteAliasMergesForDoc(docId)
        deleteDeltasForDoc(docId)
        deleteAliasesForDoc(docId)
        deleteEntitiesForDoc(docId)
        deleteBlocksForDoc(docId)
        deleteBookStateForDoc(docId)
    }

    @Transaction
    suspend fun initializeBookIndex(
        state: XRayBookStateEntity,
        blocks: List<XRayBlockEntity>,
    ) {
        deleteBookXRay(state.docId)
        insertBookStateIfAbsent(state)
        if (blocks.isNotEmpty()) {
            insertBlocks(blocks)
        }
    }

    @Transaction
    suspend fun commitBlockResult(
        docId: String,
        blockIndex: Int,
        blockSummary: String,
        storySoFar: String?,
        newEntities: List<XRayEntityRow>,
        newAliases: List<XRayEntityAliasRow>,
        newDeltas: List<XRayEntityDeltaRow>,
        newMerges: List<XRayAliasMergeRow>,
        completedBlocks: Int,
        nextStatus: String,
        targetBlocks: Int?,
        updatedAtMs: Long,
    ) {
        updateBlockSummary(
            docId = docId,
            blockIndex = blockIndex,
            blockSummary = blockSummary,
            storySoFar = storySoFar,
        )
        if (newEntities.isNotEmpty()) {
            insertEntitiesIgnore(newEntities)
        }
        if (newAliases.isNotEmpty()) {
            insertAliasesIgnore(newAliases)
        }
        if (newDeltas.isNotEmpty()) {
            insertDeltas(newDeltas)
        }
        if (newMerges.isNotEmpty()) {
            insertAliasMergesIgnore(newMerges)
        }
        updateBookProgress(
            docId = docId,
            completedBlocks = completedBlocks,
            status = nextStatus,
            targetBlocks = targetBlocks,
            lastError = null,
            updatedAtMs = updatedAtMs,
        )
    }

    @Query("DELETE FROM xray_alias_merges")
    suspend fun clearAllAliasMerges()

    @Query("DELETE FROM xray_entity_deltas")
    suspend fun clearAllDeltas()

    @Query("DELETE FROM xray_entity_aliases")
    suspend fun clearAllAliases()

    @Query("DELETE FROM xray_entities")
    suspend fun clearAllEntities()

    @Query("DELETE FROM xray_blocks")
    suspend fun clearAllBlocks()

    @Query("DELETE FROM xray_book_state")
    suspend fun clearAllBookStates()

    @Transaction
    suspend fun clearAllXRay() {
        clearAllAliasMerges()
        clearAllDeltas()
        clearAllAliases()
        clearAllEntities()
        clearAllBlocks()
        clearAllBookStates()
    }

    @Query("SELECT COUNT(*) FROM xray_blocks WHERE blockSummary IS NOT NULL")
    suspend fun getCompletedBlockCount(): Int

    @Query("SELECT COUNT(*) FROM xray_entities")
    suspend fun getTotalEntityCount(): Int

    @Query(
        """
        SELECT (
            COALESCE((SELECT SUM(LENGTH(CAST(title AS BLOB)) + COALESCE(LENGTH(CAST(blockSummary AS BLOB)), 0) + COALESCE(LENGTH(CAST(storySoFar AS BLOB)), 0)) FROM xray_blocks), 0)
            + COALESCE((SELECT SUM(LENGTH(CAST(canonicalName AS BLOB))) FROM xray_entities), 0)
            + COALESCE((SELECT SUM(LENGTH(CAST(alias AS BLOB))) FROM xray_entity_aliases), 0)
            + COALESCE((SELECT SUM(LENGTH(CAST(bioSnapshot AS BLOB)) + LENGTH(CAST(eventInBlock AS BLOB))) FROM xray_entity_deltas), 0)
        )
        """,
    )
    suspend fun getEstimatedTextBytes(): Long
}

@Dao
interface ReadingSessionHistoryDao {
    @Insert
    suspend fun insert(session: ReadingSessionHistoryEntity): Long

    @Query(
        """
        SELECT * FROM reading_session_history
        WHERE docId = :docId
        ORDER BY endTimeMs DESC, id DESC
        LIMIT :limit
        """,
    )
    suspend fun getRecentForDoc(docId: String, limit: Int = 20): List<ReadingSessionHistoryEntity>

    @Query(
        """
        SELECT * FROM reading_session_history
        WHERE docId = :docId
        ORDER BY endTimeMs DESC, id DESC
        LIMIT 1
        """,
    )
    suspend fun getLatestForDoc(docId: String): ReadingSessionHistoryEntity?

    @Query("SELECT DISTINCT docId FROM reading_session_history")
    suspend fun getDistinctDocIds(): List<String>

    @Query("SELECT EXISTS(SELECT 1 FROM reading_session_history LIMIT 1)")
    suspend fun hasAnySessions(): Boolean

    @Query("DELETE FROM reading_session_history WHERE docId = :docId")
    suspend fun deleteByDocId(docId: String)

    @Query("DELETE FROM reading_session_history WHERE docId IN (:docIds)")
    suspend fun deleteByDocIdsBatch(docIds: List<String>)

    @Transaction
    suspend fun deleteByDocIds(docIds: List<String>) {
        if (docIds.isEmpty()) return
        docIds.distinct().chunked(SQLITE_BIND_CHUNK_SIZE).forEach { deleteByDocIdsBatch(it) }
    }

    @Query("DELETE FROM reading_session_history")
    suspend fun clearAll()
}

@Database(
    entities = [
        ReaderDocumentEntity::class,
        OutboxMutationEntity::class,
        XRayBookStateEntity::class,
        XRayBlockEntity::class,
        XRayEntityRow::class,
        XRayEntityAliasRow::class,
        XRayEntityDeltaRow::class,
        XRayAliasMergeRow::class,
        ReadingSessionHistoryEntity::class,
    ],
    version = 13,
    exportSchema = false,
)
abstract class ReaderDatabase : RoomDatabase() {
    abstract fun documentDao(): ReaderDocumentDao
    abstract fun outboxDao(): OutboxDao
    abstract fun xrayDao(): XRayDao
    abstract fun readingSessionHistoryDao(): ReadingSessionHistoryDao

    companion object {
        val MIGRATION_1_2 = object : Migration(1, 2) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE reader_documents ADD COLUMN charCount INTEGER NOT NULL DEFAULT 0")
            }
        }

        val MIGRATION_2_3 = object : Migration(2, 3) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE reader_documents ADD COLUMN summary TEXT NOT NULL DEFAULT ''")
                db.execSQL("ALTER TABLE reader_documents ADD COLUMN isSeen INTEGER NOT NULL DEFAULT 0")
                db.execSQL("ALTER TABLE reader_documents ADD COLUMN feedPublishedAtMs INTEGER NOT NULL DEFAULT 0")
                db.execSQL(
                    "CREATE INDEX IF NOT EXISTS index_reader_documents_kind_location_isSeen_feedPublishedAtMs " +
                        "ON reader_documents(kind, location, isSeen, feedPublishedAtMs)",
                )
            }
        }

        val MIGRATION_3_4 = object : Migration(3, 4) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("DROP INDEX IF EXISTS index_reader_documents_kind_location_isSeen_feedPublishedAtMs")
                db.execSQL(
                    "CREATE INDEX IF NOT EXISTS index_reader_documents_kind_location_feedPublishedAtMs_id " +
                        "ON reader_documents(kind, location, feedPublishedAtMs, id)",
                )
            }
        }

        val MIGRATION_4_5 = object : Migration(4, 5) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE reader_documents ADD COLUMN sourceUrl TEXT")
            }
        }

        val MIGRATION_5_6 = object : Migration(5, 6) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE reader_documents ADD COLUMN isFavorite INTEGER NOT NULL DEFAULT 0")
                db.execSQL("ALTER TABLE reader_documents ADD COLUMN tagsJson TEXT NOT NULL DEFAULT '[]'")
            }
        }

        val MIGRATION_6_7 = object : Migration(6, 7) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE reader_documents ADD COLUMN seriesName TEXT NOT NULL DEFAULT ''")
                db.execSQL("ALTER TABLE reader_documents ADD COLUMN seriesIndex REAL")
                db.execSQL("ALTER TABLE reader_documents ADD COLUMN seriesMetadataScanned INTEGER NOT NULL DEFAULT 0")
            }
        }

        val MIGRATION_7_8 = object : Migration(7, 8) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE reader_documents ADD COLUMN tabSlot TEXT NOT NULL DEFAULT 'LATER'")
                db.execSQL("ALTER TABLE reader_documents ADD COLUMN providerId TEXT NOT NULL DEFAULT 'readwise'")
                db.execSQL("ALTER TABLE reader_documents ADD COLUMN accountId TEXT NOT NULL DEFAULT 'readwise_legacy'")
                db.execSQL("ALTER TABLE reader_documents ADD COLUMN remoteId TEXT NOT NULL DEFAULT ''")
                db.execSQL("ALTER TABLE reader_documents ADD COLUMN isFullTextFetched INTEGER NOT NULL DEFAULT 1")
                db.execSQL("ALTER TABLE reader_documents ADD COLUMN extractedContentUrl TEXT")
                db.execSQL("ALTER TABLE reader_documents ADD COLUMN feedId TEXT")
                db.execSQL("ALTER TABLE reader_documents ADD COLUMN feedHomeUrl TEXT")
                db.execSQL("ALTER TABLE reader_documents ADD COLUMN sourceIconUrl TEXT")

                db.execSQL(
                    """
                    UPDATE reader_documents
                    SET tabSlot = CASE
                        WHEN kind = 'BOOK' THEN 'BOOKS'
                        WHEN location = 'feed' THEN 'FEED'
                        ELSE 'LATER'
                    END,
                    remoteId = id
                    """.trimIndent(),
                )

                db.execSQL("DROP INDEX IF EXISTS index_reader_documents_kind_location_sortTimestampMs")
                db.execSQL("DROP INDEX IF EXISTS index_reader_documents_kind_location_feedPublishedAtMs_id")
                db.execSQL(
                    "CREATE INDEX IF NOT EXISTS index_reader_documents_tabSlot_kind_location_sortTimestampMs " +
                        "ON reader_documents(tabSlot, kind, location, sortTimestampMs)",
                )
                db.execSQL(
                    "CREATE INDEX IF NOT EXISTS index_reader_documents_tabSlot_kind_location_feedPublishedAtMs_id " +
                        "ON reader_documents(tabSlot, kind, location, feedPublishedAtMs, id)",
                )
                db.execSQL(
                    "CREATE INDEX IF NOT EXISTS index_reader_documents_tabSlot_accountId " +
                        "ON reader_documents(tabSlot, accountId)",
                )
                db.execSQL(
                    "CREATE INDEX IF NOT EXISTS index_reader_documents_accountId_remoteId " +
                        "ON reader_documents(accountId, remoteId)",
                )

                db.execSQL("ALTER TABLE sync_outbox ADD COLUMN tabSlot TEXT NOT NULL DEFAULT 'LATER'")
                db.execSQL("ALTER TABLE sync_outbox ADD COLUMN accountId TEXT NOT NULL DEFAULT 'readwise_legacy'")
                db.execSQL(
                    """
                    UPDATE sync_outbox
                    SET tabSlot = COALESCE(
                        (SELECT d.tabSlot FROM reader_documents d WHERE d.id = sync_outbox.docId LIMIT 1),
                        CASE mutationType
                            WHEN 'MARK_SEEN' THEN 'FEED'
                            WHEN 'MARK_UNSEEN' THEN 'FEED'
                            WHEN 'FINISH_BOOK' THEN 'BOOKS'
                            WHEN 'RESTART_BOOK' THEN 'BOOKS'
                            WHEN 'SET_BOOK_STATUS' THEN 'BOOKS'
                            WHEN 'CREATE_BOOK_SESSION' THEN 'BOOKS'
                            WHEN 'MOVE_TO_LATER' THEN 'LATER'
                            WHEN 'ARCHIVE_ARTICLE' THEN 'LATER'
                            WHEN 'SAVE_URL_TO_LATER' THEN 'LATER'
                            ELSE 'LATER'
                        END
                    )
                    """.trimIndent(),
                )
                db.execSQL(
                    "CREATE INDEX IF NOT EXISTS index_sync_outbox_tabSlot_createdAtMs " +
                        "ON sync_outbox(tabSlot, createdAtMs)",
                )
            }
        }

        val MIGRATION_8_9 = object : Migration(8, 9) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE reader_documents ADD COLUMN seenAtMs INTEGER NOT NULL DEFAULT 0")
                db.execSQL(
                    """
                    UPDATE reader_documents
                    SET seenAtMs = CASE
                        WHEN isSeen = 1 THEN MAX(lastReadAtMs, addedAtMs, feedPublishedAtMs)
                        ELSE 0
                    END
                    """.trimIndent(),
                )
            }
        }

        val MIGRATION_9_10 = object : Migration(9, 10) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE reader_documents ADD COLUMN isSavedToLater INTEGER NOT NULL DEFAULT 0")
            }
        }

        val MIGRATION_10_11 = object : Migration(10, 11) {
            override fun migrate(db: SupportSQLiteDatabase) {
                val idsToMarkFavorite = ArrayList<String>()
                db.query(
                    """
                    SELECT id, tagsJson
                    FROM reader_documents
                    WHERE providerId = 'readwise'
                      AND isFavorite = 0
                      AND tagsJson != '[]'
                      AND tagsJson != ''
                      AND id NOT IN (SELECT docId FROM sync_outbox WHERE mutationType = 'SET_FAVORITE')
                    """.trimIndent(),
                ).use { cursor ->
                    val idIdx = cursor.getColumnIndexOrThrow("id")
                    val tagsIdx = cursor.getColumnIndexOrThrow("tagsJson")
                    while (cursor.moveToNext()) {
                        val id = cursor.getString(idIdx) ?: continue
                        val rawTags = cursor.getString(tagsIdx) ?: continue
                        val tags = runCatching {
                            SharedJson.json.decodeFromString<List<String>>(rawTags)
                        }.getOrNull() ?: continue
                        if (tags.any { it.trim().equals("favorite", ignoreCase = true) }) {
                            idsToMarkFavorite.add(id)
                        }
                    }
                }
                for (id in idsToMarkFavorite) {
                    db.execSQL("UPDATE reader_documents SET isFavorite = 1 WHERE id = ?", arrayOf(id))
                }
            }
        }

        val MIGRATION_11_12 = object : Migration(11, 12) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    """
                    CREATE TABLE IF NOT EXISTS `xray_book_state` (
                        `docId` TEXT NOT NULL,
                        `contentHash` TEXT NOT NULL,
                        `modelId` TEXT NOT NULL,
                        `status` TEXT NOT NULL,
                        `totalBlocks` INTEGER NOT NULL,
                        `completedBlocks` INTEGER NOT NULL,
                        `estimatedTokens` INTEGER NOT NULL,
                        `lastError` TEXT,
                        `updatedAtMs` INTEGER NOT NULL,
                        `requestedOnCellular` INTEGER NOT NULL,
                        PRIMARY KEY(`docId`)
                    )
                    """.trimIndent(),
                )
                db.execSQL(
                    """
                    CREATE TABLE IF NOT EXISTS `xray_blocks` (
                        `docId` TEXT NOT NULL,
                        `blockIndex` INTEGER NOT NULL,
                        `title` TEXT NOT NULL,
                        `startCharOffset` INTEGER NOT NULL,
                        `endCharOffset` INTEGER NOT NULL,
                        `blockSummary` TEXT,
                        `storySoFar` TEXT,
                        `actIndex` INTEGER NOT NULL,
                        PRIMARY KEY(`docId`, `blockIndex`)
                    )
                    """.trimIndent(),
                )
                db.execSQL(
                    """
                    CREATE TABLE IF NOT EXISTS `xray_entities` (
                        `docId` TEXT NOT NULL,
                        `entityId` TEXT NOT NULL,
                        `category` TEXT NOT NULL,
                        `canonicalName` TEXT NOT NULL,
                        `firstBlockIndex` INTEGER NOT NULL,
                        PRIMARY KEY(`docId`, `entityId`)
                    )
                    """.trimIndent(),
                )
                db.execSQL(
                    "CREATE INDEX IF NOT EXISTS `index_xray_entities_docId_firstBlockIndex_entityId` " +
                        "ON `xray_entities` (`docId`, `firstBlockIndex`, `entityId`)",
                )
                db.execSQL(
                    """
                    CREATE TABLE IF NOT EXISTS `xray_entity_aliases` (
                        `docId` TEXT NOT NULL,
                        `entityId` TEXT NOT NULL,
                        `aliasLower` TEXT NOT NULL,
                        `alias` TEXT NOT NULL,
                        `firstBlockIndex` INTEGER NOT NULL,
                        PRIMARY KEY(`docId`, `entityId`, `aliasLower`)
                    )
                    """.trimIndent(),
                )
                db.execSQL(
                    "CREATE INDEX IF NOT EXISTS `index_xray_entity_aliases_docId_firstBlockIndex` " +
                        "ON `xray_entity_aliases` (`docId`, `firstBlockIndex`)",
                )
                db.execSQL(
                    """
                    CREATE TABLE IF NOT EXISTS `xray_entity_deltas` (
                        `docId` TEXT NOT NULL,
                        `entityId` TEXT NOT NULL,
                        `blockIndex` INTEGER NOT NULL,
                        `bioSnapshot` TEXT NOT NULL,
                        `eventInBlock` TEXT NOT NULL,
                        PRIMARY KEY(`docId`, `entityId`, `blockIndex`)
                    )
                    """.trimIndent(),
                )
                db.execSQL(
                    "CREATE INDEX IF NOT EXISTS `index_xray_entity_deltas_docId_blockIndex` " +
                        "ON `xray_entity_deltas` (`docId`, `blockIndex`)",
                )
                db.execSQL(
                    """
                    CREATE TABLE IF NOT EXISTS `xray_alias_merges` (
                        `docId` TEXT NOT NULL,
                        `sourceEntityId` TEXT NOT NULL,
                        `targetEntityId` TEXT NOT NULL,
                        `revealedAtBlock` INTEGER NOT NULL,
                        PRIMARY KEY(`docId`, `sourceEntityId`, `targetEntityId`)
                    )
                    """.trimIndent(),
                )
                db.execSQL(
                    "CREATE INDEX IF NOT EXISTS `index_xray_alias_merges_docId_revealedAtBlock` " +
                        "ON `xray_alias_merges` (`docId`, `revealedAtBlock`)",
                )
                db.execSQL(
                    """
                    CREATE TABLE IF NOT EXISTS `reading_session_history` (
                        `id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL,
                        `docId` TEXT NOT NULL,
                        `startTimeMs` INTEGER NOT NULL,
                        `endTimeMs` INTEGER NOT NULL,
                        `durationSeconds` INTEGER NOT NULL,
                        `startProgress` REAL NOT NULL,
                        `endProgress` REAL NOT NULL,
                        `startCharOffset` INTEGER,
                        `endCharOffset` INTEGER
                    )
                    """.trimIndent(),
                )
                db.execSQL(
                    "CREATE INDEX IF NOT EXISTS `index_reading_session_history_docId_endTimeMs` " +
                        "ON `reading_session_history` (`docId`, `endTimeMs`)",
                )
            }
        }

        val MIGRATION_12_13 = object : Migration(12, 13) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE xray_book_state ADD COLUMN targetBlocks INTEGER DEFAULT NULL")
            }
        }

        fun build(context: Context): ReaderDatabase {
            return Room.databaseBuilder(
                context.applicationContext,
                ReaderDatabase::class.java,
                "epod_reader.db",
            )
                .addMigrations(
                    MIGRATION_1_2,
                    MIGRATION_2_3,
                    MIGRATION_3_4,
                    MIGRATION_4_5,
                    MIGRATION_5_6,
                    MIGRATION_6_7,
                    MIGRATION_7_8,
                    MIGRATION_8_9,
                    MIGRATION_9_10,
                    MIGRATION_10_11,
                    MIGRATION_11_12,
                    MIGRATION_12_13,
                )
                .fallbackToDestructiveMigration()
                .build()
        }
    }
}
