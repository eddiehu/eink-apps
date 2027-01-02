package com.epod.reader.data.db

import androidx.annotation.VisibleForTesting
import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Transaction
import kotlinx.coroutines.flow.Flow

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

    @VisibleForTesting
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

    @Query("SELECT id FROM reader_documents WHERE tabSlot = 'FEED' AND accountId = :accountId AND feedId = :feedId")
    suspend fun getFeedDocIdsByFeedId(accountId: String, feedId: String): List<String>

    @Query("DELETE FROM reader_documents WHERE tabSlot = 'FEED' AND accountId = :accountId AND feedId = :feedId")
    suspend fun deleteFeedDocsByFeedId(accountId: String, feedId: String)

    @Query("UPDATE reader_documents SET sourceName = :sourceName WHERE tabSlot = 'FEED' AND accountId = :accountId AND feedId = :feedId")
    suspend fun updateFeedSourceName(accountId: String, feedId: String, sourceName: String)

    @VisibleForTesting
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

    @VisibleForTesting
    @Query("DELETE FROM sync_outbox WHERE docId IN (:docIds) AND mutationType IN (:types)")
    suspend fun deleteByDocsAndTypesBatch(docIds: List<String>, types: List<String>)

    @VisibleForTesting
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
