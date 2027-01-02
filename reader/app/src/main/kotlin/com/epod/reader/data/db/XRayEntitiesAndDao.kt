package com.epod.reader.data.db

import androidx.annotation.VisibleForTesting
import androidx.room.ColumnInfo
import androidx.room.Dao
import androidx.room.Entity
import androidx.room.Index
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.PrimaryKey
import androidx.room.Query
import androidx.room.Transaction
import androidx.room.Update
import com.epod.reader.engine.xray.XRayAliasMergeRecord
import com.epod.reader.engine.xray.XRayBlockSummary
import com.epod.reader.engine.xray.XRayBookIndexStatus
import com.epod.reader.engine.xray.XRayBookStateRecord
import com.epod.reader.engine.xray.XRayEntityAliasRecord
import com.epod.reader.engine.xray.XRayEntityCategory
import com.epod.reader.engine.xray.XRayEntityDeltaRecord
import com.epod.reader.engine.xray.XRayEntityRecord
import kotlinx.coroutines.flow.Flow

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
)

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

    @VisibleForTesting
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

    @VisibleForTesting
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

    @VisibleForTesting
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

    @VisibleForTesting
    @Query(
        """
        SELECT * FROM reading_session_history
        WHERE docId = :docId
        ORDER BY endTimeMs DESC, id DESC
        LIMIT :limit
        """,
    )
    suspend fun getRecentForDoc(docId: String, limit: Int = 20): List<ReadingSessionHistoryEntity>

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
