package com.epod.reader.testutil

import com.epod.reader.backends.model.ProviderType
import com.epod.reader.backends.model.TabSlot
import com.epod.reader.data.db.BookSeriesMetadataUpdate
import com.epod.reader.data.db.BookStatus
import com.epod.reader.data.db.DocumentKinds
import com.epod.reader.data.db.DocumentLocations
import com.epod.reader.data.db.FeedDirectoryDao
import com.epod.reader.data.db.FeedFolderEntity
import com.epod.reader.data.db.FeedFolderMembershipEntity
import com.epod.reader.data.db.FeedSubscriptionEntity
import com.epod.reader.data.db.InlineHtmlUpdate
import com.epod.reader.data.db.LocalCoverUpdate
import com.epod.reader.data.db.OutboxDao
import com.epod.reader.data.db.OutboxMutationEntity
import com.epod.reader.data.db.ReaderDocumentDao
import com.epod.reader.data.db.ReaderDocumentEntity
import com.epod.reader.data.db.ReadingSessionHistoryDao
import com.epod.reader.data.db.ReadingSessionHistoryEntity
import com.epod.reader.data.db.RssFeedBackfillRow
import com.epod.reader.data.db.TabAccountPair
import com.epod.reader.data.db.TabOutboxCount
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update

open class InMemoryReaderDocumentDao(
    initial: List<ReaderDocumentEntity> = emptyList(),
) : ReaderDocumentDao {
    private val state = MutableStateFlow(initial.associateBy { it.id })

    override fun observeArticles(location: String): Flow<List<ReaderDocumentEntity>> =
        state.map { map ->
            val comparator = if (location == DocumentLocations.LATER) {
                compareByDescending<ReaderDocumentEntity> { it.addedAtMs }
                    .thenBy { it.id }
            } else {
                compareByDescending<ReaderDocumentEntity> { it.sortTimestampMs }
                    .thenBy { it.id }
            }
            map.values
                .filter {
                    it.tabSlot == TabSlot.LATER.name &&
                        it.kind == DocumentKinds.ARTICLE &&
                        it.location == location
                }
                .sortedWith(comparator)
        }

    override fun observeFeedArticles(): Flow<List<ReaderDocumentEntity>> =
        state.map { map ->
            map.values
                .filter {
                    it.tabSlot == TabSlot.FEED.name &&
                        it.kind == DocumentKinds.ARTICLE &&
                        it.location == DocumentLocations.FEED
                }
                .sortedWith(
                    compareBy<ReaderDocumentEntity> { it.feedPublishedAtMs }
                        .thenBy { it.id },
                )
        }

    override fun observeBooks(): Flow<List<ReaderDocumentEntity>> =
        state.map { map ->
            map.values
                .filter { it.tabSlot == TabSlot.BOOKS.name && it.kind == DocumentKinds.BOOK }
                .sortedWith(
                    compareByDescending<ReaderDocumentEntity> { it.sortTimestampMs }
                        .thenBy { it.id },
                )
        }

    override fun observeById(id: String): Flow<ReaderDocumentEntity?> =
        state.map { it[id] }

    override suspend fun getById(id: String): ReaderDocumentEntity? = state.value[id]

    override suspend fun getByIdsBatch(ids: List<String>): List<ReaderDocumentEntity> {
        require(ids.size <= 999) { "SQLite bind variable limit exceeded (${ids.size} > 999)" }
        if (ids.isEmpty()) return emptyList()
        val map = state.value
        return ids.mapNotNull { map[it] }
    }

    override suspend fun getAll(): List<ReaderDocumentEntity> = state.value.values.toList()

    override suspend fun getDownloadedOrLocalDocs(): List<ReaderDocumentEntity> =
        state.value.values.filter { it.isDownloaded || it.localContentPath != null }

    override suspend fun getPinnedDocIds(): List<String> =
        state.value.values
            .filter { doc ->
                (doc.kind == DocumentKinds.ARTICLE && doc.location == DocumentLocations.LATER) ||
                    (doc.kind == DocumentKinds.BOOK && doc.resolvedBookStatus == BookStatus.READING)
            }
            .map { it.id }

    override suspend fun getDistinctTabAccountPairs(): List<TabAccountPair> =
        state.value.values
            .map { TabAccountPair(tabSlot = it.tabSlot, accountId = it.accountId) }
            .distinct()

    override suspend fun getIdsByAccountId(accountId: String): List<String> =
        state.value.values.filter { it.accountId == accountId }.map { it.id }

    override suspend fun getIdsForTabNotMatchingAccount(
        tabSlot: String,
        expectedAccountId: String,
    ): List<String> =
        state.value.values
            .filter { it.tabSlot == tabSlot && it.accountId != expectedAccountId }
            .map { it.id }

    override suspend fun getByTab(tabSlot: String): List<ReaderDocumentEntity> =
        state.value.values.filter { it.tabSlot == tabSlot }

    override suspend fun getByTabAndAccount(tabSlot: String, accountId: String): List<ReaderDocumentEntity> =
        state.value.values.filter { it.tabSlot == tabSlot && it.accountId == accountId }

    override suspend fun getRemoteIdsForTabAndAccount(tabSlot: String, accountId: String): List<String> =
        state.value.values
            .filter { it.tabSlot == tabSlot && it.accountId == accountId }
            .map { it.remoteId }

    override suspend fun getRssFeedUnseenOrdered(tabSlot: String): List<ReaderDocumentEntity> =
        state.value.values
            .filter {
                it.tabSlot == tabSlot &&
                    it.kind == DocumentKinds.ARTICLE &&
                    it.location == DocumentLocations.FEED &&
                    it.providerId != ProviderType.READWISE.id &&
                    !it.isSeen
            }
            .sortedWith(
                compareByDescending<ReaderDocumentEntity> { it.isFullTextFetched }
                    .thenBy { it.feedPublishedAtMs }
                    .thenBy { it.id },
            )

    override suspend fun getRssFeedUnseenCandidatesByFullText(
        tabSlot: String,
        accountId: String,
        isFullTextFetched: Boolean,
        limit: Int,
    ): List<RssFeedBackfillRow> {
        if (limit <= 0) return emptyList()
        return state.value.values
            .asSequence()
            .filter {
                it.tabSlot == tabSlot &&
                    it.kind == DocumentKinds.ARTICLE &&
                    it.location == DocumentLocations.FEED &&
                    it.accountId == accountId &&
                    it.providerId != ProviderType.READWISE.id &&
                    !it.isSeen &&
                    it.isFullTextFetched == isFullTextFetched
            }
            .sortedWith(compareBy<ReaderDocumentEntity> { it.feedPublishedAtMs }.thenBy { it.id })
            .take(limit)
            .map {
                RssFeedBackfillRow(
                    id = it.id,
                    remoteId = it.remoteId,
                    sourceUrl = it.sourceUrl,
                    feedPublishedAtMs = it.feedPublishedAtMs,
                    isFullTextFetched = it.isFullTextFetched,
                    isDownloaded = it.isDownloaded,
                    localContentPath = it.localContentPath,
                )
            }
            .toList()
    }

    override suspend fun getRssFeedDownloadedUnseenCandidatesByFullText(
        tabSlot: String,
        accountId: String,
        isFullTextFetched: Boolean,
        limit: Int,
    ): List<RssFeedBackfillRow> {
        if (limit <= 0) return emptyList()
        return state.value.values
            .asSequence()
            .filter {
                it.tabSlot == tabSlot &&
                    it.kind == DocumentKinds.ARTICLE &&
                    it.location == DocumentLocations.FEED &&
                    it.accountId == accountId &&
                    it.providerId != ProviderType.READWISE.id &&
                    !it.isSeen &&
                    it.isDownloaded &&
                    it.localContentPath != null &&
                    it.isFullTextFetched == isFullTextFetched
            }
            .sortedWith(compareBy<ReaderDocumentEntity> { it.feedPublishedAtMs }.thenBy { it.id })
            .take(limit)
            .map {
                RssFeedBackfillRow(
                    id = it.id,
                    remoteId = it.remoteId,
                    sourceUrl = it.sourceUrl,
                    feedPublishedAtMs = it.feedPublishedAtMs,
                    isFullTextFetched = it.isFullTextFetched,
                    isDownloaded = it.isDownloaded,
                    localContentPath = it.localContentPath,
                )
            }
            .toList()
    }

    override suspend fun getIdsByTab(tabSlot: String): List<String> =
        state.value.values.filter { it.tabSlot == tabSlot }.map { it.id }

    override suspend fun hasAnyDocuments(): Boolean = state.value.isNotEmpty()

    override suspend fun hasAnyDocumentsInTab(tabSlot: String): Boolean =
        state.value.values.any { it.tabSlot == tabSlot }

    override suspend fun getAllBookIds(): List<String> =
        state.value.values
            .filter { it.tabSlot == TabSlot.BOOKS.name && it.kind == DocumentKinds.BOOK }
            .map { it.id }

    override suspend fun getPendingAutoDownloadCandidatesForTab(tabSlot: String): List<ReaderDocumentEntity> =
        state.value.values
            .filter { doc ->
                doc.tabSlot == tabSlot && (
                    (doc.kind == DocumentKinds.ARTICLE && doc.location == DocumentLocations.LATER && !doc.isDownloaded) ||
                        (
                            doc.kind == DocumentKinds.BOOK && (
                                (doc.localCoverPath == null && !doc.coverUrl.isNullOrEmpty()) ||
                                    (doc.resolvedBookStatus == BookStatus.READING && !doc.isDownloaded)
                                )
                            )
                    )
            }

    override suspend fun getUnscannedBookCandidates(): List<ReaderDocumentEntity> =
        state.value.values
            .filter { it.tabSlot == TabSlot.BOOKS.name && it.kind == DocumentKinds.BOOK && !it.seriesMetadataScanned }

    override suspend fun getTopBookIds(limit: Int): List<String> =
        state.value.values
            .filter { it.tabSlot == TabSlot.BOOKS.name && it.kind == DocumentKinds.BOOK }
            .sortedWith(
                compareByDescending<ReaderDocumentEntity> { it.sortTimestampMs }
                    .thenBy { it.id },
            )
            .take(limit)
            .map { it.id }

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

    override suspend fun deleteByIdsBatch(ids: List<String>) {
        require(ids.size <= 999) { "SQLite bind variable limit exceeded (${ids.size} > 999)" }
        if (ids.isEmpty()) return
        state.update { current ->
            val next = LinkedHashMap(current)
            for (id in ids) {
                next.remove(id)
            }
            next
        }
    }

    override suspend fun deleteByIdsForTabBatch(tabSlot: String, ids: List<String>) {
        require(ids.size + 1 <= 999) { "SQLite bind variable limit exceeded (${ids.size + 1} > 999)" }
        if (ids.isEmpty()) return
        val idSet = ids.toHashSet()
        state.update { current ->
            val next = LinkedHashMap(current)
            val iter = next.entries.iterator()
            while (iter.hasNext()) {
                val entry = iter.next()
                if (entry.value.tabSlot == tabSlot && entry.key in idSet) {
                    iter.remove()
                }
            }
            next
        }
    }

    override suspend fun deleteByTab(tabSlot: String) {
        state.update { current ->
            current.filterValues { it.tabSlot != tabSlot }
        }
    }

    override suspend fun deleteNotInAccountIds(validAccountIds: List<String>) {
        val valid = validAccountIds.toHashSet()
        state.update { current ->
            current.filterValues { it.accountId in valid }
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
        clearCover: Boolean,
        charCount: Int,
    ) {
        state.update { current ->
            val cur = current[id] ?: return@update current
            val next = LinkedHashMap(current)
            next[id] = cur.copy(
                isDownloaded = isDownloaded,
                localContentPath = localContentPath,
                localCoverPath = if (clearCover) null else (localCoverPath ?: cur.localCoverPath),
                charCount = if (charCount > 0) charCount else cur.charCount,
            )
            next
        }
    }

    override suspend fun updateFullTextState(
        id: String,
        isFullTextFetched: Boolean,
        isDownloaded: Boolean,
        localContentPath: String?,
        charCount: Int,
        wordCount: Int,
        readingMinutes: Int,
        title: String?,
        author: String?,
        sourceUrl: String?,
    ) {
        state.update { current ->
            val cur = current[id] ?: return@update current
            val next = LinkedHashMap(current)
            next[id] = cur.copy(
                isFullTextFetched = isFullTextFetched,
                isDownloaded = isDownloaded,
                localContentPath = localContentPath,
                charCount = if (charCount > 0) charCount else cur.charCount,
                wordCount = if (wordCount > 0) wordCount else cur.wordCount,
                readingMinutes = if (readingMinutes > 0) readingMinutes else cur.readingMinutes,
                title = title ?: cur.title,
                author = author ?: cur.author,
                sourceUrl = sourceUrl ?: cur.sourceUrl,
            )
            next
        }
    }

    override suspend fun updateCharCount(id: String, charCount: Int) {
        state.update { current ->
            val cur = current[id] ?: return@update current
            val next = LinkedHashMap(current)
            next[id] = cur.copy(charCount = charCount)
            next
        }
    }

    override suspend fun updateSourceUrl(id: String, sourceUrl: String?) {
        state.update { current ->
            val cur = current[id] ?: return@update current
            val next = LinkedHashMap(current)
            next[id] = cur.copy(sourceUrl = sourceUrl)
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
    ) {
        state.update { current ->
            val cur = current[id] ?: return@update current
            val next = LinkedHashMap(current)
            next[id] = cur.copy(
                readingProgress = readingProgress,
                lastReadAtMs = lastReadAtMs,
                sortTimestampMs = maxOf(lastReadAtMs, cur.addedAtMs),
            )
            next
        }
    }

    open override suspend fun updateSeenStateBatch(ids: List<String>, isSeen: Boolean, seenAtMs: Long) {
        require(ids.size <= 999) { "SQLite bind variable limit exceeded (${ids.size} > 999)" }
        if (ids.isEmpty()) return
        val idSet = ids.toHashSet()
        state.update { current ->
            val next = LinkedHashMap(current)
            for (id in idSet) {
                val cur = next[id] ?: continue
                val nextSeenAtMs = if (isSeen) {
                    if (cur.seenAtMs > 0L) cur.seenAtMs else seenAtMs
                } else {
                    0L
                }
                next[id] = cur.copy(isSeen = isSeen, seenAtMs = nextSeenAtMs)
            }
            next
        }
    }

    override suspend fun updateFavoriteState(id: String, isFavorite: Boolean, tagsJson: String) {
        state.update { current ->
            val cur = current[id] ?: return@update current
            val next = LinkedHashMap(current)
            next[id] = cur.copy(isFavorite = isFavorite, tagsJson = tagsJson)
            next
        }
    }

    override suspend fun updateSavedToLater(id: String, isSavedToLater: Boolean) {
        state.update { current ->
            val cur = current[id] ?: return@update current
            val next = LinkedHashMap(current)
            next[id] = cur.copy(isSavedToLater = isSavedToLater)
            next
        }
    }

    override suspend fun updateBookSeriesMetadata(
        id: String,
        seriesName: String,
        seriesIndex: Float?,
        seriesMetadataScanned: Boolean,
    ) {
        state.update { current ->
            val cur = current[id] ?: return@update current
            val next = LinkedHashMap(current)
            next[id] = cur.copy(
                seriesName = seriesName,
                seriesIndex = seriesIndex,
                seriesMetadataScanned = seriesMetadataScanned,
            )
            next
        }
    }

    override suspend fun resetUnpinnedDownloadStateBatch(ids: List<String>) {
        require(ids.size <= 999) { "SQLite bind variable limit exceeded (${ids.size} > 999)" }
        if (ids.isEmpty()) return
        val idSet = ids.toHashSet()
        state.update { current ->
            val next = LinkedHashMap(current)
            for (id in idSet) {
                val cur = next[id] ?: continue
                next[id] = cur.copy(isDownloaded = false, localContentPath = null)
            }
            next
        }
    }

    override suspend fun updateFullTextBatch(updates: List<InlineHtmlUpdate>) {
        if (updates.isEmpty()) return
        state.update { current ->
            val next = LinkedHashMap(current)
            for (u in updates) {
                val cur = next[u.id] ?: continue
                next[u.id] = cur.copy(
                    isFullTextFetched = u.isFullText,
                    isDownloaded = true,
                    localContentPath = u.localContentPath,
                    charCount = if (u.charCount > 0) u.charCount else cur.charCount,
                )
            }
            next
        }
    }

    override suspend fun updateLocalCoverPathsBatch(updates: List<LocalCoverUpdate>) {
        if (updates.isEmpty()) return
        state.update { current ->
            val next = LinkedHashMap(current)
            for (u in updates) {
                val cur = next[u.id] ?: continue
                next[u.id] = cur.copy(localCoverPath = u.localCoverPath)
            }
            next
        }
    }

    override suspend fun updateBookSeriesMetadataBatch(updates: List<BookSeriesMetadataUpdate>) {
        if (updates.isEmpty()) return
        state.update { current ->
            val next = LinkedHashMap(current)
            for (u in updates) {
                val cur = next[u.id] ?: continue
                next[u.id] = cur.copy(
                    seriesName = u.seriesName,
                    seriesIndex = u.seriesIndex,
                    seriesMetadataScanned = u.seriesMetadataScanned,
                )
            }
            next
        }
    }

    override suspend fun getFeedDocIdsByFeedId(accountId: String, feedId: String): List<String> =
        state.value.values
            .filter { it.tabSlot == TabSlot.FEED.name && it.accountId == accountId && it.feedId == feedId }
            .map { it.id }

    override suspend fun deleteFeedDocsByFeedId(accountId: String, feedId: String) {
        state.update { current ->
            current.filterValues {
                !(it.tabSlot == TabSlot.FEED.name && it.accountId == accountId && it.feedId == feedId)
            }
        }
    }

    override suspend fun updateFeedSourceName(accountId: String, feedId: String, sourceName: String) {
        state.update { current ->
            val next = LinkedHashMap(current)
            for ((id, doc) in current) {
                if (doc.tabSlot == TabSlot.FEED.name && doc.accountId == accountId && doc.feedId == feedId) {
                    next[id] = doc.copy(sourceName = sourceName)
                }
            }
            next
        }
    }
}

class InMemoryFeedDirectoryDao(
    initialFolders: List<FeedFolderEntity> = emptyList(),
    initialSubscriptions: List<FeedSubscriptionEntity> = emptyList(),
    initialMemberships: List<FeedFolderMembershipEntity> = emptyList(),
) : FeedDirectoryDao {
    private val foldersFlow = MutableStateFlow(initialFolders)
    private val subscriptionsFlow = MutableStateFlow(initialSubscriptions)
    private val membershipsFlow = MutableStateFlow(initialMemberships)

    override fun observeFolders(accountId: String): Flow<List<FeedFolderEntity>> =
        foldersFlow.map { list ->
            list.filter { it.accountId == accountId }
                .sortedWith(compareBy<FeedFolderEntity>({ it.title.lowercase() }, { it.folderId }))
        }

    override fun observeSubscriptions(accountId: String): Flow<List<FeedSubscriptionEntity>> =
        subscriptionsFlow.map { list ->
            list.filter { it.accountId == accountId }
                .sortedWith(compareBy<FeedSubscriptionEntity>({ it.title.lowercase() }, { it.feedId }))
        }

    override fun observeMemberships(accountId: String): Flow<List<FeedFolderMembershipEntity>> =
        membershipsFlow.map { list -> list.filter { it.accountId == accountId } }

    override suspend fun getFolders(accountId: String): List<FeedFolderEntity> =
        foldersFlow.value.filter { it.accountId == accountId }
            .sortedWith(compareBy<FeedFolderEntity>({ it.title.lowercase() }, { it.folderId }))

    override suspend fun getSubscriptions(accountId: String): List<FeedSubscriptionEntity> =
        subscriptionsFlow.value.filter { it.accountId == accountId }
            .sortedWith(compareBy<FeedSubscriptionEntity>({ it.title.lowercase() }, { it.feedId }))

    override suspend fun getAllSubscriptions(): List<FeedSubscriptionEntity> = subscriptionsFlow.value

    override suspend fun getMemberships(accountId: String): List<FeedFolderMembershipEntity> =
        membershipsFlow.value.filter { it.accountId == accountId }

    override suspend fun upsertFolders(folders: List<FeedFolderEntity>) {
        if (folders.isEmpty()) return
        foldersFlow.update { cur ->
            val map = LinkedHashMap<Pair<String, String>, FeedFolderEntity>()
            for (f in cur) map[f.accountId to f.folderId] = f
            for (f in folders) map[f.accountId to f.folderId] = f
            map.values.toList()
        }
    }

    override suspend fun upsertSubscriptions(subscriptions: List<FeedSubscriptionEntity>) {
        if (subscriptions.isEmpty()) return
        subscriptionsFlow.update { cur ->
            val map = LinkedHashMap<Pair<String, String>, FeedSubscriptionEntity>()
            for (s in cur) map[s.accountId to s.feedId] = s
            for (s in subscriptions) map[s.accountId to s.feedId] = s
            map.values.toList()
        }
    }

    override suspend fun upsertMemberships(memberships: List<FeedFolderMembershipEntity>) {
        if (memberships.isEmpty()) return
        membershipsFlow.update { cur ->
            val map = LinkedHashMap<Triple<String, String, String>, FeedFolderMembershipEntity>()
            for (m in cur) map[Triple(m.accountId, m.folderId, m.feedId)] = m
            for (m in memberships) map[Triple(m.accountId, m.folderId, m.feedId)] = m
            map.values.toList()
        }
    }

    override suspend fun deleteFoldersByAccount(accountId: String) {
        foldersFlow.update { cur -> cur.filterNot { it.accountId == accountId } }
    }

    override suspend fun deleteSubscriptionsByAccount(accountId: String) {
        subscriptionsFlow.update { cur -> cur.filterNot { it.accountId == accountId } }
    }

    override suspend fun deleteMembershipsByAccount(accountId: String) {
        membershipsFlow.update { cur -> cur.filterNot { it.accountId == accountId } }
    }

    override suspend fun deleteFoldersNotInAccounts(validAccountIds: List<String>) {
        val valid = validAccountIds.toHashSet()
        foldersFlow.update { cur -> cur.filter { it.accountId in valid } }
    }

    override suspend fun deleteSubscriptionsNotInAccounts(validAccountIds: List<String>) {
        val valid = validAccountIds.toHashSet()
        subscriptionsFlow.update { cur -> cur.filter { it.accountId in valid } }
    }

    override suspend fun deleteMembershipsNotInAccounts(validAccountIds: List<String>) {
        val valid = validAccountIds.toHashSet()
        membershipsFlow.update { cur -> cur.filter { it.accountId in valid } }
    }

    override suspend fun clearAllFolders() {
        foldersFlow.value = emptyList()
    }

    override suspend fun clearAllSubscriptions() {
        subscriptionsFlow.value = emptyList()
    }

    override suspend fun clearAllMemberships() {
        membershipsFlow.value = emptyList()
    }
}

class InMemoryOutboxDao : OutboxDao {
    private val nextId = AtomicLong(1L)
    private val state = MutableStateFlow<List<OutboxMutationEntity>>(emptyList())

    override suspend fun getAllOrdered(): List<OutboxMutationEntity> =
        state.value.sortedWith(compareBy<OutboxMutationEntity> { it.createdAtMs }.thenBy { it.id })

    override suspend fun getById(id: Long): OutboxMutationEntity? =
        state.value.firstOrNull { it.id == id }

    override suspend fun getOrderedForTab(tabSlot: String): List<OutboxMutationEntity> =
        state.value
            .filter { it.tabSlot == tabSlot }
            .sortedWith(compareBy<OutboxMutationEntity> { it.createdAtMs }.thenBy { it.id })

    override suspend fun hasNewerMutation(
        tabSlot: String,
        docId: String,
        mutationType: String,
        minId: Long,
    ): Boolean =
        state.value.any {
            it.tabSlot == tabSlot &&
                it.docId == docId &&
                it.mutationType == mutationType &&
                it.id > minId
        }

    override suspend fun getDistinctTabAccountPairs(): List<TabAccountPair> =
        state.value
            .map { TabAccountPair(tabSlot = it.tabSlot, accountId = it.accountId) }
            .distinct()

    override suspend fun getIdsForTabNotMatchingAccount(
        tabSlot: String,
        expectedAccountId: String,
    ): List<Long> =
        state.value
            .filter { it.tabSlot == tabSlot && it.accountId != expectedAccountId }
            .map { it.id }

    override suspend fun getByDocIdsBatch(docIds: List<String>): List<OutboxMutationEntity> {
        require(docIds.size <= 999) { "SQLite bind variable limit exceeded (${docIds.size} > 999)" }
        if (docIds.isEmpty()) return emptyList()
        val set = docIds.toHashSet()
        return state.value
            .filter { it.docId in set }
            .sortedWith(compareBy<OutboxMutationEntity> { it.createdAtMs }.thenBy { it.id })
    }

    override fun countByTab(): Flow<List<TabOutboxCount>> =
        state.map { list ->
            list.groupBy { it.tabSlot }
                .map { (slot, rows) -> TabOutboxCount(tabSlot = slot, count = rows.size) }
        }

    override suspend fun insert(mutation: OutboxMutationEntity): Long {
        val assignedId = if (mutation.id > 0L) mutation.id else nextId.getAndIncrement()
        val entry = mutation.copy(id = assignedId)
        state.update { current ->
            current.filterNot { it.id == assignedId } + entry
        }
        return assignedId
    }

    override suspend fun insertAll(mutations: List<OutboxMutationEntity>) {
        if (mutations.isEmpty()) return
        state.update { current ->
            val assigned = mutations.map { mutation ->
                val assignedId = if (mutation.id > 0L) mutation.id else nextId.getAndIncrement()
                mutation.copy(id = assignedId)
            }
            val replacedIds = assigned.mapTo(HashSet()) { it.id }
            current.filterNot { it.id in replacedIds } + assigned
        }
    }

    override suspend fun deleteByIdsBatch(ids: List<Long>) {
        require(ids.size <= 999) { "SQLite bind variable limit exceeded (${ids.size} > 999)" }
        if (ids.isEmpty()) return
        val set = ids.toHashSet()
        state.update { current -> current.filterNot { it.id in set } }
    }

    override suspend fun deleteByDocId(docId: String) {
        state.update { current ->
            current.filterNot { it.docId == docId }
        }
    }

    override suspend fun rebindDocTabAndAccount(docId: String, tabSlot: String, accountId: String) {
        state.update { current ->
            current.map { item ->
                if (item.docId == docId) {
                    item.copy(tabSlot = tabSlot, accountId = accountId)
                } else {
                    item
                }
            }
        }
    }

    override suspend fun deleteByDocAndTypes(docId: String, types: List<String>) {
        if (types.isEmpty()) return
        val typeSet = types.toHashSet()
        state.update { current ->
            current.filterNot { it.docId == docId && it.mutationType in typeSet }
        }
    }

    override suspend fun deleteByDocsAndTypesBatch(docIds: List<String>, types: List<String>) {
        require(docIds.size + types.size <= 999) {
            "SQLite bind variable limit exceeded (${docIds.size + types.size} > 999)"
        }
        if (docIds.isEmpty() || types.isEmpty()) return
        val docSet = docIds.toHashSet()
        val typeSet = types.toHashSet()
        state.update { current ->
            current.filterNot { it.docId in docSet && it.mutationType in typeSet }
        }
    }

    override suspend fun deleteByDocsAndTypesForTabBatch(
        tabSlot: String,
        docIds: List<String>,
        types: List<String>,
    ) {
        require(docIds.size + types.size + 1 <= 999) {
            "SQLite bind variable limit exceeded (${docIds.size + types.size + 1} > 999)"
        }
        if (docIds.isEmpty() || types.isEmpty()) return
        val docSet = docIds.toHashSet()
        val typeSet = types.toHashSet()
        state.update { current ->
            current.filterNot { it.tabSlot == tabSlot && it.docId in docSet && it.mutationType in typeSet }
        }
    }

    override suspend fun deleteByTab(tabSlot: String) {
        state.update { current ->
            current.filterNot { it.tabSlot == tabSlot }
        }
    }

    override suspend fun deleteNotInAccountIds(validAccountIds: List<String>) {
        val valid = validAccountIds.toHashSet()
        state.update { current ->
            current.filter { it.accountId in valid }
        }
    }

    override suspend fun incrementAttemptCountBatch(ids: List<Long>) {
        require(ids.size <= 999) { "SQLite bind variable limit exceeded (${ids.size} > 999)" }
        if (ids.isEmpty()) return
        val set = ids.toHashSet()
        state.update { current ->
            current.map { item ->
                if (item.id in set) item.copy(attemptCount = item.attemptCount + 1) else item
            }
        }
    }

    override suspend fun clearAll() {
        state.value = emptyList()
    }
}


class InMemoryReadingSessionHistoryDao : ReadingSessionHistoryDao {
    private val lock = Any()
    private val nextId = AtomicLong(1L)
    private val rows = ArrayList<ReadingSessionHistoryEntity>()

    override suspend fun insert(session: ReadingSessionHistoryEntity): Long = synchronized(lock) {
        val assigned = if (session.id > 0L) session.id else nextId.getAndIncrement()
        rows.add(session.copy(id = assigned))
        assigned
    }

    override suspend fun getRecentForDoc(docId: String, limit: Int): List<ReadingSessionHistoryEntity> =
        synchronized(lock) {
            rows.filter { it.docId == docId }
                .sortedWith(compareByDescending<ReadingSessionHistoryEntity> { it.endTimeMs }.thenByDescending { it.id })
                .take(limit)
        }

    override suspend fun getDistinctDocIds(): List<String> = synchronized(lock) {
        rows.map { it.docId }.distinct()
    }

    override suspend fun hasAnySessions(): Boolean = synchronized(lock) {
        rows.isNotEmpty()
    }

    override suspend fun deleteByDocId(docId: String) = synchronized(lock) {
        rows.removeAll { it.docId == docId }
        Unit
    }

    override suspend fun deleteByDocIdsBatch(docIds: List<String>) = synchronized(lock) {
        val set = docIds.toSet()
        rows.removeAll { it.docId in set }
        Unit
    }

    override suspend fun clearAll() = synchronized(lock) {
        rows.clear()
    }
}

