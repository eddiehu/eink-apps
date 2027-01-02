package com.epod.reader.data.sync

import com.epod.reader.backends.common.PlainTextSanitizer
import com.epod.reader.backends.common.SharedJson
import com.epod.reader.backends.model.AccountRecord
import com.epod.reader.backends.model.BackendSyncResult
import com.epod.reader.backends.model.NormalizedArticleLocation
import com.epod.reader.backends.model.NormalizedBook
import com.epod.reader.backends.model.NormalizedBookShelf
import com.epod.reader.backends.model.NormalizedDocument
import com.epod.reader.backends.model.TabSlot
import com.epod.reader.backends.model.buildLocalDocId
import kotlin.math.roundToInt
import com.epod.reader.data.content.ContentDownloadManager
import com.epod.reader.data.db.BookStatus
import com.epod.reader.data.db.DocumentKinds
import com.epod.reader.data.db.DocumentLocations
import com.epod.reader.data.db.MutationTypes
import com.epod.reader.data.db.OutboxDao
import com.epod.reader.data.db.OutboxMutationEntity
import com.epod.reader.data.db.ReaderDocumentDao
import com.epod.reader.data.db.ReaderDocumentEntity
import com.epod.reader.data.db.toDbShelf

internal class CatalogReconciler(
    private val downloadManager: ContentDownloadManager,
    private val nowMs: () -> Long,
) {
    data class ReconcileOutcome(
        val existingById: Map<String, ReaderDocumentEntity>,
        val upserts: List<ReaderDocumentEntity>,
        val removedIds: List<String>,
        val prunedContentDocIds: List<String> = emptyList(),
        val skippedCrossTabDocIds: Set<String> = emptySet(),
        val hasExpiredFeedItems: Boolean = false,
    )

    fun isExpiredFeedArticle(entity: ReaderDocumentEntity, cutoffMs: Long): Boolean {
        if (!entity.isArticle || entity.location != DocumentLocations.FEED) return false
        if (!entity.isSeen) return false
        if (cutoffMs <= 0L) return false
        return entity.feedPublishedAtMs < cutoffMs && entity.addedAtMs < cutoffMs
    }

    suspend fun reconcileArticlesForTab(
        documentDao: ReaderDocumentDao,
        outboxDao: OutboxDao,
        tabSlot: TabSlot,
        account: AccountRecord,
        syncResult: BackendSyncResult<NormalizedDocument>,
        feedCutoffMs: Long,
        fullSyncFeedQueryCutoffMs: Long? = null,
        supportsRemoteProgressSync: Boolean = true,
        supportsManualFullTextFetch: Boolean = false,
        streamedHtmlFullTextById: Map<String, Boolean> = emptyMap(),
    ): ReconcileOutcome {
        require(tabSlot == TabSlot.FEED || tabSlot == TabSlot.LATER) {
            "reconcileArticlesForTab requires FEED or LATER, got $tabSlot"
        }

        val existingTabDocs = documentDao.getByTab(tabSlot.name).associateBy { it.id }
        val pendingByDoc = outboxDao.getOrderedForTab(tabSlot.name).groupBy { it.docId }

        // Cross-tab MOVE_TO_LATER preservation guard during FEED reconciliation
        val existingAnyTab: Map<String, ReaderDocumentEntity>
        val pendingAnyTab: Map<String, List<OutboxMutationEntity>>
        if (tabSlot == TabSlot.FEED && syncResult.items.isNotEmpty()) {
            val candidateIds = syncResult.items.map { buildLocalDocId(account, it.remoteId) }
            existingAnyTab = documentDao.getByIds(candidateIds).associateBy { it.id }
            pendingAnyTab = outboxDao.getByDocIds(candidateIds).groupBy { it.docId }
        } else {
            existingAnyTab = emptyMap()
            pendingAnyTab = emptyMap()
        }

        val authUnread = syncResult.authoritativeUnreadRemoteIds
        val authStarred = syncResult.authoritativeStarredRemoteIds
        val upserts = ArrayList<ReaderDocumentEntity>(syncResult.items.size)
        val remoteIdsSeen = HashSet<String>(syncResult.items.size)
        val expiredFeedIds = HashSet<String>()
        val skippedCrossTabDocIds = HashSet<String>()
        val prunedContentDocIds = ArrayList<String>()

        for (remoteDoc in syncResult.items) {
            val localId = buildLocalDocId(account, remoteDoc.remoteId)
            if (tabSlot == TabSlot.FEED) {
                val anyTabExisting = existingAnyTab[localId]
                val anyTabPending = pendingAnyTab[localId].orEmpty()
                val movedLocallyToLater = anyTabExisting?.tabSlot == TabSlot.LATER.name ||
                    anyTabPending.any { it.mutationType == MutationTypes.MOVE_TO_LATER }
                if (movedLocallyToLater) {
                    skippedCrossTabDocIds.add(localId)
                    continue
                }
            }

            val local = existingTabDocs[localId]
            val pending = pendingByDoc[localId].orEmpty()
            val entity = reconcileArticleEntity(
                account = account,
                tabSlot = tabSlot,
                remote = remoteDoc,
                local = local,
                pending = pending,
                supportsRemoteProgressSync = supportsRemoteProgressSync,
                supportsManualFullTextFetch = supportsManualFullTextFetch,
                authoritativeUnreadRemoteIds = authUnread,
                authoritativeStarredRemoteIds = authStarred,
                streamedHtmlFullTextById = streamedHtmlFullTextById,
            )
            if (tabSlot == TabSlot.FEED && isExpiredFeedArticle(entity, feedCutoffMs)) {
                expiredFeedIds.add(localId)
                continue
            }
            if (tabSlot == TabSlot.LATER &&
                local != null &&
                (
                    (local.location != DocumentLocations.ARCHIVE && entity.location == DocumentLocations.ARCHIVE) ||
                        (!local.localContentPath.isNullOrBlank() && entity.localContentPath == null)
                    )
            ) {
                prunedContentDocIds.add(localId)
            }
            remoteIdsSeen.add(localId)
            upserts.add(entity)
        }

        val movedOutLocalIds = syncResult.deletedOrMovedOutRemoteIds
            .mapTo(HashSet()) { buildLocalDocId(account, it) }

        if (tabSlot == TabSlot.FEED && NormalizedArticleLocation.FEED !in syncResult.authoritativeLocations) {
            for (local in existingTabDocs.values) {
                if (local.id !in remoteIdsSeen && isExpiredFeedArticle(local, feedCutoffMs)) {
                    expiredFeedIds.add(local.id)
                }
            }
        }

        val removedIds = existingTabDocs.entries.mapNotNull { (id, local) ->
            if (!pendingByDoc[id].isNullOrEmpty() || id in skippedCrossTabDocIds) {
                return@mapNotNull null
            }
            if (local.accountId != account.id.value) {
                return@mapNotNull id
            }
            if (id in movedOutLocalIds || id in expiredFeedIds) {
                return@mapNotNull id
            }
            val localLocation = when (local.location) {
                DocumentLocations.FEED -> NormalizedArticleLocation.FEED
                DocumentLocations.ARCHIVE -> NormalizedArticleLocation.ARCHIVE
                else -> NormalizedArticleLocation.LATER
            }
            if (localLocation !in syncResult.authoritativeLocations ||
                localLocation in syncResult.truncatedLocations
            ) {
                return@mapNotNull null
            }
            if (id in remoteIdsSeen) {
                return@mapNotNull null
            }
            if (tabSlot == TabSlot.FEED && authUnread != null && local.remoteId in authUnread) {
                return@mapNotNull null
            }
            if (tabSlot == TabSlot.FEED &&
                fullSyncFeedQueryCutoffMs != null &&
                localLocation == NormalizedArticleLocation.FEED
            ) {
                val outsideFullSyncFeedWindow = if (local.remoteUpdatedAtMs > 0L) {
                    local.remoteUpdatedAtMs < fullSyncFeedQueryCutoffMs
                } else {
                    local.feedPublishedAtMs < fullSyncFeedQueryCutoffMs &&
                        local.addedAtMs < fullSyncFeedQueryCutoffMs
                }
                if (outsideFullSyncFeedWindow && !isExpiredFeedArticle(local, feedCutoffMs)) {
                    return@mapNotNull null
                }
            }
            id
        }

        if (authUnread != null || authStarred != null) {
            val removedSet = removedIds.toHashSet()
            for ((id, local) in existingTabDocs) {
                if (id in remoteIdsSeen || id in removedSet || id in skippedCrossTabDocIds) continue
                if (local.accountId != account.id.value || !local.isArticle) continue
                val pending = pendingByDoc[id].orEmpty()
                val pendingTypes = pending.mapTo(HashSet()) { it.mutationType }
                val hasPendingLocationMutation = MutationTypes.ARCHIVE_ARTICLE in pendingTypes ||
                    MutationTypes.MOVE_TO_LATER in pendingTypes
                val resolvedLocation = if (tabSlot == TabSlot.LATER &&
                    authUnread != null &&
                    !hasPendingLocationMutation
                ) {
                    if (local.remoteId in authUnread) DocumentLocations.LATER else DocumentLocations.ARCHIVE
                } else {
                    local.location
                }
                val transitionedToArchive = local.location != DocumentLocations.ARCHIVE &&
                    resolvedLocation == DocumentLocations.ARCHIVE
                val latestSeenMutation = pending.lastOrNull {
                    it.mutationType == MutationTypes.MARK_SEEN || it.mutationType == MutationTypes.MARK_UNSEEN
                }?.mutationType
                val resolvedSeen = when {
                    latestSeenMutation == MutationTypes.MARK_SEEN -> true
                    latestSeenMutation == MutationTypes.MARK_UNSEEN -> false
                    MutationTypes.ARCHIVE_ARTICLE in pendingTypes -> true
                    tabSlot == TabSlot.LATER && authUnread != null && MutationTypes.MOVE_TO_LATER in pendingTypes -> false
                    authUnread != null -> local.remoteId !in authUnread
                    else -> local.isSeen
                }
                val pendingFav = pending.lastOrNull { it.mutationType == MutationTypes.SET_FAVORITE }
                val resolvedFavorite = when {
                    pendingFav != null -> {
                        val payload = runCatching {
                            SharedJson.json.decodeFromString(
                                SetFavoriteMutationPayload.serializer(),
                                pendingFav.payloadJson,
                            )
                        }.getOrNull()
                        payload?.isFavorite ?: local.isFavorite
                    }
                    authStarred != null -> local.remoteId in authStarred
                    else -> local.isFavorite
                }
                val resolvedSeenAtMs = when {
                    !resolvedSeen -> 0L
                    local.isSeen && local.seenAtMs > 0L -> local.seenAtMs
                    !local.isSeen -> nowMs()
                    else -> maxOf(local.feedPublishedAtMs, local.addedAtMs)
                }
                if (transitionedToArchive) {
                    prunedContentDocIds.add(id)
                }
                if (resolvedSeen != local.isSeen ||
                    resolvedSeenAtMs != local.seenAtMs ||
                    resolvedFavorite != local.isFavorite ||
                    resolvedLocation != local.location
                ) {
                    upserts.add(
                        local.copy(
                            location = resolvedLocation,
                            isSeen = resolvedSeen,
                            seenAtMs = resolvedSeenAtMs,
                            isFavorite = resolvedFavorite,
                            isDownloaded = if (transitionedToArchive) false else local.isDownloaded,
                            localContentPath = if (transitionedToArchive) null else local.localContentPath,
                            charCount = if (transitionedToArchive) 0 else local.charCount,
                            isFullTextFetched = if (transitionedToArchive && supportsManualFullTextFetch) {
                                false
                            } else {
                                local.isFullTextFetched
                            },
                        ),
                    )
                }
            }
        }

        if (removedIds.isNotEmpty()) {
            documentDao.deleteByIdsForTab(tabSlot.name, removedIds)
        }
        val changedUpserts = upserts.filter { entity -> existingTabDocs[entity.id] != entity }
        if (changedUpserts.isNotEmpty()) {
            documentDao.upsertAll(changedUpserts)
        }

        return ReconcileOutcome(
            existingById = existingTabDocs,
            upserts = upserts,
            removedIds = removedIds,
            prunedContentDocIds = prunedContentDocIds,
            skippedCrossTabDocIds = skippedCrossTabDocIds,
            hasExpiredFeedItems = expiredFeedIds.isNotEmpty(),
        )
    }

    suspend fun reconcileBooks(
        documentDao: ReaderDocumentDao,
        outboxDao: OutboxDao,
        account: AccountRecord,
        syncResult: BackendSyncResult<NormalizedBook>,
    ): ReconcileOutcome {
        val existingTabDocs = documentDao.getByTab(TabSlot.BOOKS.name).associateBy { it.id }
        val pendingByDoc = outboxDao.getOrderedForTab(TabSlot.BOOKS.name).groupBy { it.docId }

        val upserts = ArrayList<ReaderDocumentEntity>(syncResult.items.size)
        val remoteIdsSeen = HashSet<String>(syncResult.items.size)

        for (remoteBook in syncResult.items) {
            val localId = buildLocalDocId(account, remoteBook.remoteDocId)
            remoteIdsSeen.add(localId)
            val local = existingTabDocs[localId]
            val pending = pendingByDoc[localId].orEmpty()
            upserts.add(
                reconcileBookEntity(
                    account = account,
                    remote = remoteBook,
                    local = local,
                    pending = pending,
                ),
            )
        }

        val movedOutLocalIds = syncResult.deletedOrMovedOutRemoteIds
            .mapTo(HashSet()) { buildLocalDocId(account, it) }

        val isAuthoritativeUntruncated = syncResult.isAuthoritativeBookSnapshot &&
            !syncResult.isTruncatedBookSnapshot

        val removedIds = existingTabDocs.entries.mapNotNull { (id, local) ->
            if (!pendingByDoc[id].isNullOrEmpty()) return@mapNotNull null
            if (local.accountId != account.id.value) return@mapNotNull id
            if (id in movedOutLocalIds) return@mapNotNull id
            if (isAuthoritativeUntruncated && id !in remoteIdsSeen) id else null
        }

        if (removedIds.isNotEmpty()) {
            documentDao.deleteByIdsForTab(TabSlot.BOOKS.name, removedIds)
        }
        val changedUpserts = upserts.filter { entity -> existingTabDocs[entity.id] != entity }
        if (changedUpserts.isNotEmpty()) {
            documentDao.upsertAll(changedUpserts)
        }

        return ReconcileOutcome(
            existingById = existingTabDocs,
            upserts = upserts,
            removedIds = removedIds,
        )
    }

    fun reconcileSingleArticle(
        account: AccountRecord,
        tabSlot: TabSlot,
        remote: NormalizedDocument,
        local: ReaderDocumentEntity?,
        pending: List<OutboxMutationEntity> = emptyList(),
        supportsRemoteProgressSync: Boolean = true,
        supportsManualFullTextFetch: Boolean = false,
    ): ReaderDocumentEntity = reconcileArticleEntity(
        account = account,
        tabSlot = tabSlot,
        remote = remote,
        local = local,
        pending = pending,
        supportsRemoteProgressSync = supportsRemoteProgressSync,
        supportsManualFullTextFetch = supportsManualFullTextFetch,
    )

    private fun reconcileArticleEntity(
        account: AccountRecord,
        tabSlot: TabSlot,
        remote: NormalizedDocument,
        local: ReaderDocumentEntity?,
        pending: List<OutboxMutationEntity>,
        supportsRemoteProgressSync: Boolean = true,
        supportsManualFullTextFetch: Boolean = false,
        authoritativeUnreadRemoteIds: Set<String>? = null,
        authoritativeStarredRemoteIds: Set<String>? = null,
        streamedHtmlFullTextById: Map<String, Boolean> = emptyMap(),
    ): ReaderDocumentEntity {
        val localId = buildLocalDocId(account, remote.remoteId)
        val pendingTypes = pending.mapTo(HashSet()) { it.mutationType }
        val location = when {
            MutationTypes.ARCHIVE_ARTICLE in pendingTypes -> DocumentLocations.ARCHIVE
            MutationTypes.MOVE_TO_LATER in pendingTypes -> DocumentLocations.LATER
            else -> remote.location.toDbLocation()
        }

        val remoteUpdatedMs = remote.remoteUpdatedAtMs
        val latestProgressMutation = pending.lastOrNull { it.mutationType == MutationTypes.UPDATE_PROGRESS }
        val pendingProgressBeatsRemote = latestProgressMutation != null &&
            (remoteUpdatedMs <= 0L || latestProgressMutation.createdAtMs >= remoteUpdatedMs)

        val resolvedProgress = when {
            MutationTypes.ARCHIVE_ARTICLE in pendingTypes -> 1f
            !supportsRemoteProgressSync -> local?.readingProgress ?: 0f
            pendingProgressBeatsRemote && local != null -> local.readingProgress
            local == null || remoteUpdatedAtBeatsLocal(remoteUpdatedMs, local) -> {
                remote.readingProgress.takeIf { it.isFinite() }?.coerceIn(0f, 1f) ?: 0f
            }
            else -> local.readingProgress
        }

        val latestSeenMutation = pending.lastOrNull {
            it.mutationType == MutationTypes.MARK_SEEN || it.mutationType == MutationTypes.MARK_UNSEEN
        }?.mutationType
        val resolvedSeen = when {
            latestSeenMutation == MutationTypes.MARK_SEEN -> true
            latestSeenMutation == MutationTypes.MARK_UNSEEN -> false
            MutationTypes.ARCHIVE_ARTICLE in pendingTypes -> true
            authoritativeUnreadRemoteIds != null -> remote.remoteId !in authoritativeUnreadRemoteIds
            local == null || remoteUpdatedAtBeatsLocal(remoteUpdatedMs, local) -> remote.isSeen
            else -> local.isSeen
        }

        val addedMs = remote.addedAtMs.takeIf { it > 0L }
            ?: local?.addedAtMs?.takeIf { it > 0L }
            ?: nowMs()

        val feedPublishedMs = remote.publishedAtMs.takeIf { it > 0L }
            ?: local?.feedPublishedAtMs?.takeIf { it > 0L }
            ?: addedMs

        val resolvedSeenAtMs = when {
            !resolvedSeen -> 0L
            local != null && local.isSeen && local.seenAtMs > 0L -> local.seenAtMs
            remote.seenAtMs > 0L -> remote.seenAtMs
            local != null && !local.isSeen -> nowMs()
            else -> maxOf(feedPublishedMs, addedMs)
        }

        val resolvedSummary = PlainTextSanitizer.sanitizeSummary(remote.summary)
            .ifEmpty { PlainTextSanitizer.sanitizeSummary(local?.summary) }

        val lastMovedMs = remote.lastMovedAtMs
        val lastReadMs = maxOf(
            local?.lastReadAtMs ?: 0L,
            if (supportsRemoteProgressSync && resolvedProgress > 0f) lastMovedMs else 0L,
        )
        val sortTs = maxOf(lastReadMs, addedMs)

        val transitionedToArchive = local != null &&
            local.location != DocumentLocations.ARCHIVE &&
            location == DocumentLocations.ARCHIVE

        val sanitizedTitle = PlainTextSanitizer.sanitizeTitle(remote.title)
            .ifEmpty { PlainTextSanitizer.sanitizeTitle(local?.title) }
            .ifEmpty { "Untitled Article" }
        val sanitizedAuthor = PlainTextSanitizer.sanitizeAuthor(remote.author)
            .ifEmpty { PlainTextSanitizer.sanitizeAuthor(local?.author) }
        val sanitizedSourceName = PlainTextSanitizer.sanitizeSourceName(remote.sourceName)
            .ifEmpty { PlainTextSanitizer.sanitizeSourceName(local?.sourceName) }
            .ifEmpty { "Article" }
        val sanitizedCoverUrl = PlainTextSanitizer.sanitizeHttpUrl(remote.coverUrl)
            ?: PlainTextSanitizer.sanitizeHttpUrl(local?.coverUrl)
        val sanitizedSourceUrl = PlainTextSanitizer.sanitizeHttpUrl(remote.sourceUrl)
            ?: PlainTextSanitizer.sanitizeHttpUrl(local?.sourceUrl)

        val contentMetadataChanged = !supportsManualFullTextFetch &&
            local != null &&
            !transitionedToArchive &&
            hasRemoteContentMateriallyChanged(local, remote, sanitizedTitle)
        val keepLocalContent = local != null &&
            !transitionedToArchive &&
            !contentMetadataChanged &&
            downloadManager.hasValidLocalContent(local)

        // Never regress already-fetched full-text HTML back to an RSS feed excerpt on routine sync
        val streamedFullTextFlag = streamedHtmlFullTextById[localId]
        val hadRemoteHtml = remote.htmlContent != null || streamedFullTextFlag != null
        val remoteIsFullText = remote.isFullTextContent || (streamedFullTextFlag == true)
        val preserveFullText = supportsManualFullTextFetch &&
            local?.isFullTextFetched == true &&
            !remoteIsFullText &&
            !transitionedToArchive
        val resolvedIsFullText = when {
            remoteIsFullText -> true
            local?.isFullTextFetched == true && !transitionedToArchive -> true
            hadRemoteHtml -> false
            transitionedToArchive -> !supportsManualFullTextFetch
            else -> local?.isFullTextFetched ?: !supportsManualFullTextFetch
        }

        val (resolvedFavorite, resolvedTagsJson) = resolveFavoriteAndTags(
            remoteRemoteId = remote.remoteId,
            remoteFavorite = remote.isFavorite,
            remoteOpaqueTagsJson = remote.opaqueTagsJson,
            remoteUpdatedAtMs = remoteUpdatedMs,
            local = local,
            pending = pending,
            authoritativeStarredRemoteIds = authoritativeStarredRemoteIds,
        )

        val resolvedWordCount = when {
            preserveFullText && (local?.wordCount ?: 0) > 0 -> local!!.wordCount
            remote.wordCount > 0 -> remote.wordCount
            else -> local?.wordCount ?: 0
        }
        val resolvedMinutes = when {
            preserveFullText && (local?.readingMinutes ?: 0) > 0 -> local!!.readingMinutes
            remote.readingMinutes > 0 -> remote.readingMinutes
            resolvedWordCount > 0 -> (resolvedWordCount / 220.0).roundToInt().coerceAtLeast(1)
            else -> local?.readingMinutes ?: 1
        }

        return ReaderDocumentEntity(
            id = localId,
            tabSlot = tabSlot.name,
            providerId = account.provider.id,
            accountId = account.id.value,
            remoteId = remote.remoteId,
            kind = DocumentKinds.ARTICLE,
            location = location,
            remoteBookId = null,
            shelf = null,
            title = if (preserveFullText && !local?.title.isNullOrBlank()) local!!.title else sanitizedTitle,
            author = if (preserveFullText && !local?.author.isNullOrBlank()) local!!.author else sanitizedAuthor,
            sourceName = sanitizedSourceName,
            summary = resolvedSummary,
            wordCount = resolvedWordCount,
            readingMinutes = resolvedMinutes,
            pageCount = 0,
            charCount = if (keepLocalContent) (local?.charCount ?: 0) else 0,
            coverUrl = sanitizedCoverUrl,
            localCoverPath = local?.localCoverPath,
            localContentPath = if (keepLocalContent) local?.localContentPath else null,
            isDownloaded = keepLocalContent,
            isSeen = resolvedSeen,
            seenAtMs = resolvedSeenAtMs,
            readingProgress = resolvedProgress,
            lastReadAtMs = lastReadMs,
            remoteUpdatedAtMs = maxOf(remoteUpdatedMs, local?.remoteUpdatedAtMs ?: 0L),
            addedAtMs = addedMs,
            feedPublishedAtMs = feedPublishedMs,
            sortTimestampMs = sortTs,
            sourceUrl = sanitizedSourceUrl,
            isFavorite = resolvedFavorite,
            tagsJson = resolvedTagsJson,
            isFullTextFetched = resolvedIsFullText,
            extractedContentUrl = remote.extractedContentUrl ?: local?.extractedContentUrl,
            feedId = remote.feedId ?: local?.feedId,
            feedHomeUrl = remote.feedHomeUrl ?: local?.feedHomeUrl,
            sourceIconUrl = remote.sourceIconUrl ?: local?.sourceIconUrl,
            isSavedToLater = local?.isSavedToLater ?: false,
        )
    }

    private fun reconcileBookEntity(
        account: AccountRecord,
        remote: NormalizedBook,
        local: ReaderDocumentEntity?,
        pending: List<OutboxMutationEntity>,
    ): ReaderDocumentEntity {
        val localId = buildLocalDocId(account, remote.remoteDocId)
        val pendingTypes = pending.mapTo(HashSet()) { it.mutationType }
        val latestBookMutation = pending.lastOrNull {
            it.mutationType == MutationTypes.SET_BOOK_STATUS ||
                it.mutationType == MutationTypes.FINISH_BOOK ||
                it.mutationType == MutationTypes.RESTART_BOOK
        }
        val pendingStatusPayload = latestBookMutation
            ?.takeIf { it.mutationType == MutationTypes.SET_BOOK_STATUS }
            ?.let { mutation ->
                runCatching {
                    SharedJson.json.decodeFromString(
                        SetBookStatusMutationPayload.serializer(),
                        mutation.payloadJson,
                    )
                }.getOrNull()
            }
        val pendingStatus: BookStatus? = when (latestBookMutation?.mutationType) {
            MutationTypes.SET_BOOK_STATUS -> pendingStatusPayload?.status
            MutationTypes.FINISH_BOOK -> BookStatus.FINISHED
            MutationTypes.RESTART_BOOK -> BookStatus.READING
            else -> if (MutationTypes.ARCHIVE_ARTICLE in pendingTypes) BookStatus.FINISHED else null
        }
        val hasPendingReset = latestBookMutation?.mutationType == MutationTypes.RESTART_BOOK ||
            pendingStatusPayload?.resetProgress == true

        val normalizedBookShelf = when {
            pendingStatus != null -> pendingStatus.mcpShelf
            remote.shelf != null -> remote.shelf!!.toDbShelf()
            else -> local?.shelf
        }

        val remoteUpdatedMs = remote.remoteUpdatedAtMs
        val location = when {
            pendingStatus != null -> pendingStatus.targetLocation
            else -> remote.location.toDbLocation()
        }

        val latestProgressMutation = pending.lastOrNull { it.mutationType == MutationTypes.UPDATE_PROGRESS }
        val pendingProgressBeatsRemote = latestProgressMutation != null &&
            (remoteUpdatedMs <= 0L || latestProgressMutation.createdAtMs >= remoteUpdatedMs)
        val hasPendingProgress = pendingProgressBeatsRemote || pendingStatus != null
        val isDnfBook = normalizedBookShelf == BookStatus.DID_NOT_FINISH.mcpShelf
        val isFinishedBook = !isDnfBook && (location == DocumentLocations.ARCHIVE || normalizedBookShelf == BookStatus.FINISHED.mcpShelf)
        val isDoneBook = isFinishedBook || isDnfBook

        val remoteProgress = remote.readingProgress.takeIf { it.isFinite() }?.coerceIn(0f, 1f) ?: 0f
        val latestProgressMutationId = latestProgressMutation?.id ?: Long.MIN_VALUE
        val hasNewerPendingUpdateProgress = pendingProgressBeatsRemote &&
            latestProgressMutationId > (latestBookMutation?.id ?: Long.MIN_VALUE)
        val resolvedProgress = when {
            pendingStatus == BookStatus.FINISHED -> 1f
            hasNewerPendingUpdateProgress && local != null -> local.readingProgress
            pendingStatus != null && hasPendingReset -> pendingStatusPayload?.targetProgress?.coerceIn(0f, 1f) ?: 0f
            pendingStatus != null -> local?.readingProgress
                ?: pendingStatusPayload?.targetProgress?.coerceIn(0f, 1f)
                ?: remoteProgress
            isDnfBook -> when {
                pendingProgressBeatsRemote && local != null -> local.readingProgress
                local == null || remoteUpdatedAtBeatsLocal(remoteUpdatedMs, local) -> remoteProgress
                else -> local.readingProgress
            }
            isFinishedBook && !pendingProgressBeatsRemote -> {
                if (local != null && local.isFinishedBook && !remoteUpdatedAtBeatsLocal(remoteUpdatedMs, local)) {
                    local.readingProgress
                } else {
                    1f
                }
            }
            hasPendingProgress && local != null -> local.readingProgress
            local == null || remoteUpdatedAtBeatsLocal(remoteUpdatedMs, local) -> remoteProgress
            else -> local.readingProgress
        }

        val addedMs = remote.addedAtMs.takeIf { it > 0L }
            ?: local?.addedAtMs?.takeIf { it > 0L }
            ?: nowMs()

        val remoteActivityMs = if (isDoneBook || resolvedProgress > 0f || remote.shelf == NormalizedBookShelf.CURRENTLY_READING) {
            remote.lastActivityAtMs.takeIf { it > 0L } ?: remoteUpdatedMs
        } else {
            0L
        }
        val lastReadMs = maxOf(local?.lastReadAtMs ?: 0L, remoteActivityMs)
        val sortTs = maxOf(lastReadMs, addedMs)

        val coverUrl = PlainTextSanitizer.sanitizeHttpUrl(remote.coverUrl)
            ?: PlainTextSanitizer.sanitizeHttpUrl(local?.coverUrl)
        val transitionedToDone = local != null && !local.isDoneBook && isDoneBook
        val validLocalContent = local != null &&
            !transitionedToDone &&
            downloadManager.hasValidLocalContent(local)

        val sanitizedTitle = PlainTextSanitizer.sanitizeTitle(remote.title)
            .ifEmpty { PlainTextSanitizer.sanitizeTitle(local?.title) }
            .ifEmpty { "Untitled Book" }
        val sanitizedAuthor = PlainTextSanitizer.sanitizeAuthor(remote.author)
            .ifEmpty { PlainTextSanitizer.sanitizeAuthor(local?.author) }
        val (resolvedFavorite, resolvedTagsJson) = resolveFavoriteAndTags(
            remoteRemoteId = remote.remoteDocId,
            remoteFavorite = remote.isFavorite,
            remoteOpaqueTagsJson = remote.opaqueTagsJson,
            remoteUpdatedAtMs = remoteUpdatedMs,
            local = local,
            pending = pending,
        )

        return ReaderDocumentEntity(
            id = localId,
            tabSlot = TabSlot.BOOKS.name,
            providerId = account.provider.id,
            accountId = account.id.value,
            remoteId = remote.remoteDocId,
            kind = DocumentKinds.BOOK,
            location = location,
            remoteBookId = remote.remoteBookId ?: local?.remoteBookId,
            shelf = normalizedBookShelf,
            title = sanitizedTitle,
            author = sanitizedAuthor,
            sourceName = "Book",
            wordCount = remote.wordCount.takeIf { it > 0 } ?: local?.wordCount ?: 0,
            readingMinutes = remote.readingMinutes.takeIf { it > 0 } ?: local?.readingMinutes ?: 0,
            pageCount = remote.pageCount.takeIf { it > 0 } ?: local?.pageCount ?: 0,
            charCount = if (validLocalContent) (local?.charCount ?: 0) else 0,
            coverUrl = coverUrl,
            localCoverPath = local?.localCoverPath,
            localContentPath = if (validLocalContent) local?.localContentPath else null,
            isDownloaded = validLocalContent,
            readingProgress = resolvedProgress,
            lastReadAtMs = lastReadMs,
            remoteUpdatedAtMs = maxOf(remoteUpdatedMs, local?.remoteUpdatedAtMs ?: 0L),
            addedAtMs = addedMs,
            sortTimestampMs = sortTs,
            isFavorite = resolvedFavorite,
            tagsJson = resolvedTagsJson,
            seriesName = local?.seriesName.orEmpty(),
            seriesIndex = local?.seriesIndex,
            seriesMetadataScanned = local?.seriesMetadataScanned ?: false,
        )
    }

    private fun resolveFavoriteAndTags(
        remoteRemoteId: String,
        remoteFavorite: Boolean,
        remoteOpaqueTagsJson: String,
        remoteUpdatedAtMs: Long,
        local: ReaderDocumentEntity?,
        pending: List<OutboxMutationEntity>,
        authoritativeStarredRemoteIds: Set<String>? = null,
    ): Pair<Boolean, String> {
        val pendingFav = pending.lastOrNull { it.mutationType == MutationTypes.SET_FAVORITE }
        val tagsJson = if (remoteOpaqueTagsJson.isNotBlank() && remoteOpaqueTagsJson != "[]") {
            remoteOpaqueTagsJson
        } else {
            local?.tagsJson ?: "[]"
        }
        val resolvedFavorite = when {
            pendingFav != null -> {
                val payload = runCatching {
                    SharedJson.json.decodeFromString(
                        SetFavoriteMutationPayload.serializer(),
                        pendingFav.payloadJson,
                    )
                }.getOrNull()
                payload?.isFavorite ?: local?.isFavorite ?: remoteFavorite
            }
            authoritativeStarredRemoteIds != null -> remoteRemoteId in authoritativeStarredRemoteIds
            local == null || remoteUpdatedAtBeatsLocal(remoteUpdatedAtMs, local) -> remoteFavorite
            else -> local.isFavorite
        }
        return resolvedFavorite to tagsJson
    }

    internal fun hasRemoteContentMateriallyChanged(
        local: ReaderDocumentEntity,
        remote: NormalizedDocument,
        sanitizedTitle: String,
    ): Boolean {
        if (local.title.equals("Untitled Article", ignoreCase = true) &&
            !sanitizedTitle.equals("Untitled Article", ignoreCase = true)
        ) {
            return true
        }
        if (remote.wordCount > 0 && local.wordCount != remote.wordCount) {
            if (local.wordCount <= 0) return true
            val threshold = maxOf(25, (local.wordCount * 0.10).toInt())
            if (kotlin.math.abs(remote.wordCount - local.wordCount) >= threshold) {
                return true
            }
        }
        return false
    }

    private fun remoteUpdatedAtBeatsLocal(remoteMs: Long, local: ReaderDocumentEntity): Boolean {
        val localBaselineMs = maxOf(local.remoteUpdatedAtMs, local.lastReadAtMs)
        if (localBaselineMs <= 0L) return remoteMs > 0L
        return remoteMs > localBaselineMs
    }
}
