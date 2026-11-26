package com.epod.reader.data

import android.content.Context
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
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase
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

@Entity(
    tableName = "reader_documents",
    indices = [
        Index(value = ["kind", "location", "sortTimestampMs"]),
        Index(value = ["kind", "location", "feedPublishedAtMs", "id"]),
        Index(value = ["readwiseBookId"]),
    ],
)
data class ReaderDocumentEntity(
    @PrimaryKey val id: String,
    val kind: String,
    val location: String,
    val readwiseBookId: String? = null,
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
) {
    val isBook: Boolean
        get() = kind == DocumentKinds.BOOK

    val isArticle: Boolean
        get() = kind == DocumentKinds.ARTICLE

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
        Index(value = ["docId"]),
        Index(value = ["createdAtMs"]),
    ],
)
data class OutboxMutationEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0L,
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
        WHERE kind = 'ARTICLE' AND location = :location
        ORDER BY sortTimestampMs DESC, id ASC
        """,
    )
    fun observeArticles(location: String): Flow<List<ReaderDocumentEntity>>

    @Query(
        """
        SELECT * FROM reader_documents
        WHERE kind = 'ARTICLE' AND location = 'feed'
        ORDER BY feedPublishedAtMs ASC, id ASC
        """,
    )
    fun observeFeedArticles(): Flow<List<ReaderDocumentEntity>>

    @Query(
        """
        SELECT * FROM reader_documents
        WHERE kind = 'BOOK'
        ORDER BY sortTimestampMs DESC, id ASC
        """,
    )
    fun observeBooks(): Flow<List<ReaderDocumentEntity>>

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

    @Query("SELECT EXISTS(SELECT 1 FROM reader_documents LIMIT 1)")
    suspend fun hasAnyDocuments(): Boolean

    @Query(
        """
        SELECT id FROM reader_documents
        WHERE kind = 'BOOK'
        """,
    )
    suspend fun getAllBookIds(): List<String>

    @Query(
        """
        SELECT * FROM reader_documents
        WHERE (kind = 'ARTICLE' AND location = 'later' AND isDownloaded = 0)
           OR (kind = 'BOOK' AND (
                 (localCoverPath IS NULL AND coverUrl IS NOT NULL AND coverUrl != '')
                 OR (
                     location != 'archive'
                     AND (shelf IS NULL OR shelf NOT IN ('finished', 'did_not_finish'))
                     AND (shelf = 'currently_reading' OR (readingProgress > 0 AND (shelf IS NULL OR shelf != 'want_to_read')))
                     AND isDownloaded = 0
                 )
              ))
        """,
    )
    suspend fun getPendingAutoDownloadCandidates(): List<ReaderDocumentEntity>

    @Query(
        """
        SELECT * FROM reader_documents
        WHERE kind = 'BOOK' AND seriesMetadataScanned = 0
        """,
    )
    suspend fun getUnscannedBookCandidates(): List<ReaderDocumentEntity>

    @Query(
        """
        SELECT id FROM reader_documents
        WHERE kind = 'BOOK'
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

    @Query("UPDATE reader_documents SET isSeen = :isSeen WHERE id IN (:ids)")
    suspend fun updateSeenStateBatch(ids: List<String>, isSeen: Boolean)

    @Transaction
    suspend fun updateSeenState(ids: List<String>, isSeen: Boolean) {
        if (ids.isEmpty()) return
        ids.chunked(SQLITE_BIND_CHUNK_SIZE).forEach { updateSeenStateBatch(it, isSeen) }
    }

    @Query("UPDATE reader_documents SET isFavorite = :isFavorite, tagsJson = :tagsJson WHERE id = :id")
    suspend fun updateFavoriteState(id: String, isFavorite: Boolean, tagsJson: String)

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
}

@Dao
interface OutboxDao {
    @Query("SELECT * FROM sync_outbox ORDER BY createdAtMs ASC, id ASC")
    suspend fun getAllOrdered(): List<OutboxMutationEntity>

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

@Database(
    entities = [
        ReaderDocumentEntity::class,
        OutboxMutationEntity::class,
    ],
    version = 7,
    exportSchema = false,
)
abstract class ReaderDatabase : RoomDatabase() {
    abstract fun documentDao(): ReaderDocumentDao
    abstract fun outboxDao(): OutboxDao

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
                )
                .fallbackToDestructiveMigration()
                .build()
        }
    }
}
