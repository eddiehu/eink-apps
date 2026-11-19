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
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update

object DocumentKinds {
    const val ARTICLE = "ARTICLE"
    const val BOOK = "BOOK"
}

object DocumentLocations {
    const val LATER = "later"
    const val ARCHIVE = "archive"
}

object MutationTypes {
    const val UPDATE_PROGRESS = "UPDATE_PROGRESS"
    const val ARCHIVE_ARTICLE = "ARCHIVE_ARTICLE"
    const val MOVE_TO_LATER = "MOVE_TO_LATER"
    const val FINISH_BOOK = "FINISH_BOOK"
    const val CREATE_BOOK_SESSION = "CREATE_BOOK_SESSION"
}

@Entity(
    tableName = "reader_documents",
    indices = [
        Index(value = ["kind", "location", "sortTimestampMs"]),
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
    val wordCount: Int = 0,
    val readingMinutes: Int = 0,
    val pageCount: Int = 0,
    val coverUrl: String? = null,
    val localCoverPath: String? = null,
    val localContentPath: String? = null,
    val isDownloaded: Boolean = false,
    val readingProgress: Float = 0f,
    val lastReadAtMs: Long = 0L,
    val remoteUpdatedAtMs: Long = 0L,
    val addedAtMs: Long = 0L,
    val sortTimestampMs: Long = 0L,
) {
    val isBook: Boolean
        get() = kind == DocumentKinds.BOOK

    val isArticle: Boolean
        get() = kind == DocumentKinds.ARTICLE

    val isArchived: Boolean
        get() = location == DocumentLocations.ARCHIVE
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
        WHERE kind = 'BOOK'
          AND location != 'archive'
          AND (shelf IS NULL OR shelf != 'finished')
        ORDER BY sortTimestampMs DESC, id ASC
        """,
    )
    fun observeActiveBooks(): Flow<List<ReaderDocumentEntity>>

    @Query("SELECT * FROM reader_documents WHERE id = :id LIMIT 1")
    fun observeById(id: String): Flow<ReaderDocumentEntity?>

    @Query("SELECT * FROM reader_documents WHERE id = :id LIMIT 1")
    suspend fun getById(id: String): ReaderDocumentEntity?

    @Query("SELECT * FROM reader_documents")
    suspend fun getAll(): List<ReaderDocumentEntity>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(entity: ReaderDocumentEntity)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertAll(entities: List<ReaderDocumentEntity>)

    @Query("DELETE FROM reader_documents WHERE id IN (:ids)")
    suspend fun deleteByIds(ids: List<String>)

    @Query("DELETE FROM reader_documents")
    suspend fun clearAll()

    @Query(
        """
        UPDATE reader_documents
        SET isDownloaded = :isDownloaded,
            localContentPath = :localContentPath,
            localCoverPath = COALESCE(:localCoverPath, localCoverPath)
        WHERE id = :id
        """,
    )
    suspend fun updateDownloadState(
        id: String,
        isDownloaded: Boolean,
        localContentPath: String?,
        localCoverPath: String?,
    )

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
            sortTimestampMs = :sortTimestampMs
        WHERE id = :id
        """,
    )
    suspend fun updateLocalProgress(
        id: String,
        readingProgress: Float,
        lastReadAtMs: Long,
        sortTimestampMs: Long,
    )
}

@Dao
interface OutboxDao {
    @Query("SELECT COUNT(*) FROM sync_outbox")
    fun observePendingCount(): Flow<Int>

    @Query("SELECT * FROM sync_outbox ORDER BY createdAtMs ASC, id ASC")
    suspend fun getAllOrdered(): List<OutboxMutationEntity>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insert(mutation: OutboxMutationEntity): Long

    @Query("DELETE FROM sync_outbox WHERE id IN (:ids)")
    suspend fun deleteByIds(ids: List<Long>)

    @Query("DELETE FROM sync_outbox WHERE docId = :docId AND mutationType IN (:types)")
    suspend fun deleteByDocAndTypes(docId: String, types: List<String>)

    @Query("UPDATE sync_outbox SET attemptCount = attemptCount + 1 WHERE id = :id")
    suspend fun incrementAttemptCount(id: Long)

    @Query("DELETE FROM sync_outbox")
    suspend fun clearAll()
}

@Database(
    entities = [
        ReaderDocumentEntity::class,
        OutboxMutationEntity::class,
    ],
    version = 1,
    exportSchema = false,
)
abstract class ReaderDatabase : RoomDatabase() {
    abstract fun documentDao(): ReaderDocumentDao
    abstract fun outboxDao(): OutboxDao

    companion object {
        fun build(context: Context): ReaderDatabase {
            return Room.databaseBuilder(
                context.applicationContext,
                ReaderDatabase::class.java,
                "epod_reader.db",
            )
                .fallbackToDestructiveMigration()
                .build()
        }
    }
}

class InMemoryReaderDocumentDao(
    initial: List<ReaderDocumentEntity> = emptyList(),
) : ReaderDocumentDao {
    private val state = MutableStateFlow(initial.associateBy { it.id })

    override fun observeArticles(location: String): Flow<List<ReaderDocumentEntity>> =
        state.map { map ->
            map.values
                .filter { it.kind == DocumentKinds.ARTICLE && it.location == location }
                .sortedWith(
                    compareByDescending<ReaderDocumentEntity> { it.sortTimestampMs }
                        .thenBy { it.id },
                )
        }

    override fun observeActiveBooks(): Flow<List<ReaderDocumentEntity>> =
        state.map { map ->
            map.values
                .filter {
                    it.kind == DocumentKinds.BOOK &&
                        it.location != DocumentLocations.ARCHIVE &&
                        (it.shelf == null || it.shelf != "finished")
                }
                .sortedWith(
                    compareByDescending<ReaderDocumentEntity> { it.sortTimestampMs }
                        .thenBy { it.id },
                )
        }

    override fun observeById(id: String): Flow<ReaderDocumentEntity?> =
        state.map { it[id] }

    override suspend fun getById(id: String): ReaderDocumentEntity? = state.value[id]

    override suspend fun getAll(): List<ReaderDocumentEntity> = state.value.values.toList()

    override suspend fun upsert(entity: ReaderDocumentEntity) {
        state.update { current ->
            val next = LinkedHashMap(current)
            next[entity.id] = entity
            next
        }
    }

    override suspend fun upsertAll(entities: List<ReaderDocumentEntity>) {
        if (entities.isEmpty()) return
        state.update { current ->
            val next = LinkedHashMap(current)
            for (e in entities) {
                next[e.id] = e
            }
            next
        }
    }

    override suspend fun deleteByIds(ids: List<String>) {
        if (ids.isEmpty()) return
        state.update { current ->
            val next = LinkedHashMap(current)
            for (id in ids) {
                next.remove(id)
            }
            next
        }
    }

    override suspend fun clearAll() {
        state.value = emptyMap()
    }

    override suspend fun updateDownloadState(
        id: String,
        isDownloaded: Boolean,
        localContentPath: String?,
        localCoverPath: String?,
    ) {
        state.update { current ->
            val cur = current[id] ?: return@update current
            val next = LinkedHashMap(current)
            next[id] = cur.copy(
                isDownloaded = isDownloaded,
                localContentPath = localContentPath,
                localCoverPath = localCoverPath ?: cur.localCoverPath,
            )
            next
        }
    }

    override suspend fun updateLocalCoverPath(id: String, localCoverPath: String?) {
        state.update { current ->
            val cur = current[id] ?: return@update current
            val next = LinkedHashMap(current)
            next[id] = cur.copy(localCoverPath = localCoverPath)
            next
        }
    }

    override suspend fun updateLocalProgress(
        id: String,
        readingProgress: Float,
        lastReadAtMs: Long,
        sortTimestampMs: Long,
    ) {
        state.update { current ->
            val cur = current[id] ?: return@update current
            val next = LinkedHashMap(current)
            next[id] = cur.copy(
                readingProgress = readingProgress,
                lastReadAtMs = lastReadAtMs,
                sortTimestampMs = sortTimestampMs,
            )
            next
        }
    }
}

class InMemoryOutboxDao : OutboxDao {
    private val nextId = AtomicLong(1L)
    private val state = MutableStateFlow<List<OutboxMutationEntity>>(emptyList())

    override fun observePendingCount(): Flow<Int> = state.map { it.size }

    override suspend fun getAllOrdered(): List<OutboxMutationEntity> =
        state.value.sortedWith(compareBy<OutboxMutationEntity> { it.createdAtMs }.thenBy { it.id })

    override suspend fun insert(mutation: OutboxMutationEntity): Long {
        val assignedId = if (mutation.id > 0L) mutation.id else nextId.getAndIncrement()
        val entry = mutation.copy(id = assignedId)
        state.update { current ->
            current.filterNot { it.id == assignedId } + entry
        }
        return assignedId
    }

    override suspend fun deleteByIds(ids: List<Long>) {
        if (ids.isEmpty()) return
        val set = ids.toHashSet()
        state.update { current -> current.filterNot { it.id in set } }
    }

    override suspend fun deleteByDocAndTypes(docId: String, types: List<String>) {
        if (types.isEmpty()) return
        val typeSet = types.toHashSet()
        state.update { current ->
            current.filterNot { it.docId == docId && it.mutationType in typeSet }
        }
    }

    override suspend fun incrementAttemptCount(id: Long) {
        state.update { current ->
            current.map { item ->
                if (item.id == id) item.copy(attemptCount = item.attemptCount + 1) else item
            }
        }
    }

    override suspend fun clearAll() {
        state.value = emptyList()
    }
}
