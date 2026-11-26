package com.epod.reader.data

import com.epod.reader.api.PlainTextSanitizer
import com.epod.reader.api.ReaderApiDocument
import com.epod.reader.api.ReadwiseBook
import com.epod.reader.api.ReadwiseJson
import com.epod.reader.api.ReadwiseTags
import com.epod.reader.api.ReadwiseTimestamps
import java.net.URI

internal class CatalogReconciler(
    private val downloadManager: ContentDownloadManager,
    private val nowMs: () -> Long,
) {
    data class BatchReconcileResult(
        val upserts: MutableList<ReaderDocumentEntity>,
        val remoteIdsSeen: MutableSet<String>,
        val expiredFeedIds: MutableSet<String>,
        val usedBookIds: MutableSet<String>,
    )

    data class ReconcileOutcome(
        val existingById: Map<String, ReaderDocumentEntity>,
        val upserts: List<ReaderDocumentEntity>,
        val removedIds: List<String>,
        val hasExpiredFeedItems: Boolean = false,
    )

    fun isEpubCandidate(doc: ReaderApiDocument): Boolean =
        doc.id.isNotBlank() && doc.category?.equals("epub", ignoreCase = true) == true

    fun isArticleCandidate(doc: ReaderApiDocument): Boolean {
        if (doc.id.isBlank()) return false
        val cat = doc.category?.trim()?.lowercase()
        return cat != "epub" && cat != "highlight" && cat != "note"
    }

    fun isExpiredFeedArticle(entity: ReaderDocumentEntity, cutoffMs: Long): Boolean {
        if (!entity.isArticle || entity.location != DocumentLocations.FEED) return false
        if (cutoffMs <= 0L) return false
        return entity.feedPublishedAtMs < cutoffMs && entity.addedAtMs < cutoffMs
    }

    fun reconcileCatalogBatch(
        remoteArticles: Collection<ReaderApiDocument>,
        remoteEpubs: Collection<ReaderApiDocument>,
        mcpBooks: List<ReadwiseBook>?,
        existingById: Map<String, ReaderDocumentEntity>,
        pendingMutationsByDoc: Map<String, List<OutboxMutationEntity>>,
        feedCutoffMs: Long,
    ): BatchReconcileResult {
        val upserts = ArrayList<ReaderDocumentEntity>(remoteArticles.size + remoteEpubs.size)
        val remoteIdsSeen = HashSet<String>()
        val expiredFeedIds = HashSet<String>()
        val usedBookIds = HashSet<String>()

        for (remoteDoc in remoteArticles) {
            val local = existingById[remoteDoc.id]
            val pending = pendingMutationsByDoc[remoteDoc.id].orEmpty()
            val reconciled = reconcileArticleEntity(remoteDoc, local, pending)
            if (isExpiredFeedArticle(reconciled, feedCutoffMs)) {
                expiredFeedIds.add(remoteDoc.id)
                continue
            }
            remoteIdsSeen.add(remoteDoc.id)
            upserts.add(reconciled)
        }

        for (remoteEpub in remoteEpubs) {
            remoteIdsSeen.add(remoteEpub.id)
            val local = existingById[remoteEpub.id]
            val pending = pendingMutationsByDoc[remoteEpub.id].orEmpty()
            val matchedBook = mcpBooks?.let { matchReadwiseBook(remoteEpub, local, it, usedBookIds) }
            if (matchedBook != null) {
                usedBookIds.add(matchedBook.id)
            }
            upserts.add(reconcileBookEntity(remoteEpub, matchedBook, local, pending))
        }

        return BatchReconcileResult(
            upserts = upserts,
            remoteIdsSeen = remoteIdsSeen,
            expiredFeedIds = expiredFeedIds,
            usedBookIds = usedBookIds,
        )
    }

    suspend fun reconcileIntoDatabase(
        documentDao: ReaderDocumentDao,
        outboxDao: OutboxDao,
        isFullSync: Boolean,
        feedCutoffMs: Long,
        mergedRemoteArticles: Map<String, ReaderApiDocument>,
        mergedRemoteEpubs: Map<String, ReaderApiDocument>,
        movedOutArticleIds: Set<String>,
        mcpBooks: List<ReadwiseBook>?,
        archiveHeadTruncated: Boolean = false,
        fullSyncFeedQueryCutoffMs: Long? = null,
        feedAndArchiveIncrementalOnly: Boolean = false,
        reconcileAllBooks: Boolean = isFullSync,
        booksCatalogTruncated: Boolean = false,
    ): ReconcileOutcome {
        val existingById = documentDao.getAll().associateBy { it.id }
        val remainingOutbox = outboxDao.getAllOrdered()
        val pendingMutationsByDoc = remainingOutbox.groupBy { it.docId }

        val batch = reconcileCatalogBatch(
            remoteArticles = mergedRemoteArticles.values,
            remoteEpubs = mergedRemoteEpubs.values,
            mcpBooks = mcpBooks,
            existingById = existingById,
            pendingMutationsByDoc = pendingMutationsByDoc,
            feedCutoffMs = feedCutoffMs,
        )
        val upserts = batch.upserts
        val remoteIdsSeen = batch.remoteIdsSeen
        val expiredFeedIds = batch.expiredFeedIds
        val usedBookIds = batch.usedBookIds

        // On delta-only or truncated syncs, also apply MCP book updates (e.g. shelf -> finished) whose Reader EPUB wasn't swept
        if (!isFullSync && (!reconcileAllBooks || booksCatalogTruncated) && !mcpBooks.isNullOrEmpty()) {
            val unmatchedMcpBooks = mcpBooks.filter { it.id !in usedBookIds }
            if (unmatchedMcpBooks.isNotEmpty()) {
                for (localBook in existingById.values) {
                    if (!localBook.isBook || localBook.id in remoteIdsSeen) continue
                    val syntheticEpub = ReaderApiDocument(
                        id = localBook.id,
                        title = localBook.title,
                        author = localBook.author,
                        category = "epub",
                        location = localBook.location,
                        wordCount = localBook.wordCount,
                        readingProgress = localBook.readingProgress,
                        imageUrl = localBook.coverUrl,
                        savedAt = ReadwiseTimestamps.formatEpochMs(localBook.addedAtMs),
                        updatedAt = if (localBook.remoteUpdatedAtMs > 0L) {
                            ReadwiseTimestamps.formatEpochMs(localBook.remoteUpdatedAtMs)
                        } else {
                            null
                        },
                    )
                    val matchedBook = matchReadwiseBook(
                        syntheticEpub,
                        localBook,
                        unmatchedMcpBooks,
                        usedBookIds,
                    ) ?: continue
                    usedBookIds.add(matchedBook.id)
                    remoteIdsSeen.add(localBook.id)
                    val resolvedShelf = resolveMatchedBookShelf(matchedBook)
                    val resolvedSyntheticEpub = syntheticEpub.copy(
                        location = BookStatus.fromStorageKey(resolvedShelf)?.targetLocation ?: localBook.location,
                    )
                    val pending = pendingMutationsByDoc[localBook.id].orEmpty()
                    upserts.add(reconcileBookEntity(resolvedSyntheticEpub, matchedBook, localBook, pending))
                }
            }
        }

        val removedIds = if (isFullSync) {
            existingById.entries.mapNotNull { (id, local) ->
                val incrementalExpiredFeed = feedAndArchiveIncrementalOnly &&
                    local.isArticle &&
                    local.location == DocumentLocations.FEED &&
                    id !in remoteIdsSeen &&
                    isExpiredFeedArticle(local, feedCutoffMs)
                if (incrementalExpiredFeed) {
                    expiredFeedIds.add(id)
                }
                val preserveIncrementalArchiveOrFeed = feedAndArchiveIncrementalOnly &&
                    local.isArticle &&
                    (local.location == DocumentLocations.ARCHIVE || local.location == DocumentLocations.FEED) &&
                    !incrementalExpiredFeed &&
                    id !in expiredFeedIds &&
                    id !in movedOutArticleIds
                val preserveTruncatedArchive = archiveHeadTruncated &&
                    local.isArticle &&
                    local.location == DocumentLocations.ARCHIVE &&
                    id !in expiredFeedIds &&
                    id !in movedOutArticleIds
                val preserveTruncatedBooks = (booksCatalogTruncated || !reconcileAllBooks) && local.isBook
                val outsideFullSyncFeedWindow = fullSyncFeedQueryCutoffMs != null && (
                    if (local.remoteUpdatedAtMs > 0L) {
                        local.remoteUpdatedAtMs < fullSyncFeedQueryCutoffMs
                    } else {
                        local.feedPublishedAtMs < fullSyncFeedQueryCutoffMs &&
                            local.addedAtMs < fullSyncFeedQueryCutoffMs
                    }
                    )
                val preserveOlderFeedHistory = outsideFullSyncFeedWindow &&
                    local.isArticle &&
                    local.location == DocumentLocations.FEED &&
                    !isExpiredFeedArticle(local, feedCutoffMs) &&
                    id !in expiredFeedIds &&
                    id !in movedOutArticleIds
                if (id !in remoteIdsSeen &&
                    !preserveIncrementalArchiveOrFeed &&
                    !preserveTruncatedArchive &&
                    !preserveTruncatedBooks &&
                    !preserveOlderFeedHistory &&
                    pendingMutationsByDoc[id].isNullOrEmpty()
                ) {
                    id
                } else {
                    null
                }
            }
        } else {
            for (local in existingById.values) {
                if (local.id !in remoteIdsSeen && isExpiredFeedArticle(local, feedCutoffMs)) {
                    expiredFeedIds.add(local.id)
                }
            }
            val removedArticles = (movedOutArticleIds + expiredFeedIds).filter { id ->
                existingById[id]?.isArticle == true && pendingMutationsByDoc[id].isNullOrEmpty()
            }
            val removedBooks = if (reconcileAllBooks && !booksCatalogTruncated) {
                existingById.values.mapNotNull { local ->
                    if (local.isBook &&
                        local.id !in remoteIdsSeen &&
                        pendingMutationsByDoc[local.id].isNullOrEmpty()
                    ) {
                        local.id
                    } else {
                        null
                    }
                }
            } else {
                emptyList()
            }
            removedArticles + removedBooks
        }
        if (removedIds.isNotEmpty()) {
            documentDao.deleteByIds(removedIds)
        }

        val changedUpserts = upserts.filter { entity -> existingById[entity.id] != entity }
        if (changedUpserts.isNotEmpty()) {
            documentDao.upsertAll(changedUpserts)
        }

        return ReconcileOutcome(
            existingById = existingById,
            upserts = upserts,
            removedIds = removedIds,
            hasExpiredFeedItems = expiredFeedIds.isNotEmpty(),
        )
    }

    private fun reconcileArticleEntity(
        remote: ReaderApiDocument,
        local: ReaderDocumentEntity?,
        pending: List<OutboxMutationEntity>,
    ): ReaderDocumentEntity {
        val pendingTypes = pending.mapTo(HashSet()) { it.mutationType }
        val remoteLoc = remote.location?.trim()?.lowercase()
        val location = when {
            MutationTypes.ARCHIVE_ARTICLE in pendingTypes -> DocumentLocations.ARCHIVE
            MutationTypes.MOVE_TO_LATER in pendingTypes -> DocumentLocations.LATER
            remoteLoc == DocumentLocations.FEED -> DocumentLocations.FEED
            remoteLoc == DocumentLocations.ARCHIVE -> DocumentLocations.ARCHIVE
            else -> DocumentLocations.LATER
        }

        val remoteUpdatedMs = ReadwiseTimestamps.parseEpochMs(remote.updatedAt)
        val hasPendingProgress = MutationTypes.UPDATE_PROGRESS in pendingTypes ||
            MutationTypes.ARCHIVE_ARTICLE in pendingTypes

        val resolvedProgress = when {
            MutationTypes.ARCHIVE_ARTICLE in pendingTypes -> 1f
            hasPendingProgress && local != null -> local.readingProgress
            local == null || remoteUpdatedAtBeatsLocal(remoteUpdatedMs, local) -> {
                remote.readingProgress.coerceIn(0f, 1f)
            }
            else -> local.readingProgress
        }

        val latestSeenMutation = pending.lastOrNull {
            it.mutationType == MutationTypes.MARK_SEEN || it.mutationType == MutationTypes.MARK_UNSEEN
        }?.mutationType
        val remoteSeen = !remote.firstOpenedAt.isNullOrBlank()
        val resolvedSeen = when {
            latestSeenMutation == MutationTypes.MARK_SEEN -> true
            latestSeenMutation == MutationTypes.MARK_UNSEEN -> false
            MutationTypes.ARCHIVE_ARTICLE in pendingTypes -> true
            local == null || remoteUpdatedAtBeatsLocal(remoteUpdatedMs, local) -> remoteSeen
            else -> local.isSeen
        }

        val addedMs = ReadwiseTimestamps.parseEpochMs(remote.savedAt ?: remote.createdAt)
            .takeIf { it > 0L }
            ?: local?.addedAtMs?.takeIf { it > 0L }
            ?: nowMs()

        val feedPublishedMs = remote.resolvedPublishedAtMs().takeIf { it > 0L }
            ?: local?.feedPublishedAtMs?.takeIf { it > 0L }
            ?: addedMs

        val resolvedSummary = remote.normalizedSummary()
            .ifEmpty { PlainTextSanitizer.sanitizeSummary(local?.summary) }

        val lastMovedMs = ReadwiseTimestamps.parseEpochMs(remote.lastMovedAt)
        val lastReadMs = maxOf(
            local?.lastReadAtMs ?: 0L,
            if (resolvedProgress > 0f) lastMovedMs else 0L,
        )
        val sortTs = maxOf(lastReadMs, addedMs)

        val transitionedToArchive = local != null &&
            local.location != DocumentLocations.ARCHIVE &&
            location == DocumentLocations.ARCHIVE
        val keepLocalContent = local != null &&
            !transitionedToArchive &&
            downloadManager.hasValidLocalContent(local)

        val sanitizedTitle = PlainTextSanitizer.sanitizeTitle(remote.title)
            .ifEmpty { PlainTextSanitizer.sanitizeTitle(local?.title) }
            .ifEmpty { "Untitled Article" }
        val sanitizedAuthor = PlainTextSanitizer.sanitizeAuthor(remote.author)
        val sanitizedCoverUrl = PlainTextSanitizer.sanitizeHttpUrl(remote.imageUrl)
        val sanitizedSourceUrl = PlainTextSanitizer.sanitizeHttpUrl(remote.sourceUrl)
            ?: PlainTextSanitizer.sanitizeHttpUrl(local?.sourceUrl)
            ?: PlainTextSanitizer.sanitizeHttpUrl(remote.url)
        val (resolvedFavorite, resolvedTagsJson) = resolveTagsAndFavorite(remote, local, pending)

        return ReaderDocumentEntity(
            id = remote.id,
            kind = DocumentKinds.ARTICLE,
            location = location,
            readwiseBookId = null,
            shelf = null,
            title = sanitizedTitle,
            author = sanitizedAuthor,
            sourceName = extractSourceName(remote, sanitizedAuthor),
            summary = resolvedSummary,
            wordCount = remote.wordCount ?: local?.wordCount ?: 0,
            readingMinutes = remote.estimatedReadingMinutes().takeIf { it > 0 } ?: local?.readingMinutes ?: 1,
            pageCount = 0,
            charCount = if (keepLocalContent) (local?.charCount ?: 0) else 0,
            coverUrl = sanitizedCoverUrl,
            localCoverPath = local?.localCoverPath,
            localContentPath = if (keepLocalContent) local?.localContentPath else null,
            isDownloaded = keepLocalContent,
            isSeen = resolvedSeen,
            readingProgress = resolvedProgress,
            lastReadAtMs = lastReadMs,
            remoteUpdatedAtMs = maxOf(remoteUpdatedMs, local?.remoteUpdatedAtMs ?: 0L),
            addedAtMs = addedMs,
            feedPublishedAtMs = feedPublishedMs,
            sortTimestampMs = sortTs,
            sourceUrl = sanitizedSourceUrl,
            isFavorite = resolvedFavorite,
            tagsJson = resolvedTagsJson,
        )
    }

    private fun reconcileBookEntity(
        remote: ReaderApiDocument,
        matchedBook: ReadwiseBook?,
        local: ReaderDocumentEntity?,
        pending: List<OutboxMutationEntity>,
    ): ReaderDocumentEntity {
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
                    ReadwiseJson.decodeFromString(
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
            matchedBook != null -> resolveMatchedBookShelf(matchedBook)
            else -> local?.shelf
        }

        val epubUpdatedMs = ReadwiseTimestamps.parseEpochMs(remote.updatedAt)
        val bookUpdatedMs = ReadwiseTimestamps.parseEpochMs(matchedBook?.updatedAt)
        val mcpStatus = if (matchedBook != null) BookStatus.fromStorageKey(normalizedBookShelf) else null
        val location = when {
            pendingStatus != null -> pendingStatus.targetLocation
            mcpStatus != null && bookUpdatedMs > 0L && bookUpdatedMs > epubUpdatedMs -> mcpStatus.targetLocation
            remote.location == DocumentLocations.ARCHIVE -> DocumentLocations.ARCHIVE
            else -> DocumentLocations.LATER
        }

        val remoteUpdatedMs = maxOf(epubUpdatedMs, bookUpdatedMs)
        val hasPendingProgress = MutationTypes.UPDATE_PROGRESS in pendingTypes || pendingStatus != null
        val isDnfBook = normalizedBookShelf == BookStatus.DID_NOT_FINISH.mcpShelf
        val isFinishedBook = !isDnfBook && (location == DocumentLocations.ARCHIVE || normalizedBookShelf == BookStatus.FINISHED.mcpShelf)
        val isDoneBook = isFinishedBook || isDnfBook

        val remoteProgress = run {
            val epubProgress = remote.readingProgress.coerceIn(0f, 1f)
            val mcpProgress = matchedBook?.progress
                ?.takeIf { it.isFinite() }
                ?.coerceIn(0f, 1f)
                ?.takeUnless { !isFinishedBook && it >= 1f && epubProgress < 1f }
            when {
                mcpProgress == null -> epubProgress
                bookUpdatedMs > 0L && bookUpdatedMs >= epubUpdatedMs -> mcpProgress
                epubUpdatedMs > bookUpdatedMs -> epubProgress
                else -> maxOf(epubProgress, mcpProgress)
            }
        }

        val latestProgressMutationId = pending
            .lastOrNull { it.mutationType == MutationTypes.UPDATE_PROGRESS }
            ?.id ?: Long.MIN_VALUE
        val hasNewerPendingUpdateProgress = MutationTypes.UPDATE_PROGRESS in pendingTypes &&
            latestProgressMutationId > (latestBookMutation?.id ?: Long.MIN_VALUE)
        val resolvedProgress = when {
            pendingStatus == BookStatus.FINISHED -> 1f
            hasNewerPendingUpdateProgress && local != null -> local.readingProgress
            pendingStatus != null && hasPendingReset -> pendingStatusPayload?.targetProgress?.coerceIn(0f, 1f) ?: 0f
            pendingStatus != null -> local?.readingProgress
                ?: pendingStatusPayload?.targetProgress?.coerceIn(0f, 1f)
                ?: remoteProgress
            isDnfBook -> when {
                MutationTypes.UPDATE_PROGRESS in pendingTypes && local != null -> local.readingProgress
                local == null || remoteUpdatedAtBeatsLocal(remoteUpdatedMs, local) -> remoteProgress
                else -> local.readingProgress
            }
            isFinishedBook && MutationTypes.UPDATE_PROGRESS !in pendingTypes -> {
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

        val addedMs = ReadwiseTimestamps.parseEpochMs(remote.savedAt ?: remote.createdAt)
            .takeIf { it > 0L }
            ?: local?.addedAtMs?.takeIf { it > 0L }
            ?: nowMs()

        val remoteActivityMs = if (isDoneBook || resolvedProgress > 0f || normalizedBookShelf == "currently_reading") {
            maxOf(
                ReadwiseTimestamps.parseEpochMs(remote.lastMovedAt),
                ReadwiseTimestamps.parseEpochMs(remote.lastOpenedAt),
                ReadwiseTimestamps.parseEpochMs(matchedBook?.updatedAt),
                ReadwiseTimestamps.parseEpochMs(remote.updatedAt),
            )
        } else {
            0L
        }
        val lastReadMs = maxOf(local?.lastReadAtMs ?: 0L, remoteActivityMs)
        val sortTs = maxOf(lastReadMs, addedMs)

        val coverUrl = PlainTextSanitizer.sanitizeHttpUrl(matchedBook?.coverUrl)
            ?: PlainTextSanitizer.sanitizeHttpUrl(remote.imageUrl)
            ?: PlainTextSanitizer.sanitizeHttpUrl(local?.coverUrl)
        val transitionedToDone = local != null && !local.isDoneBook && isDoneBook
        val validLocalContent = local != null &&
            !transitionedToDone &&
            downloadManager.hasValidLocalContent(local)

        val sanitizedTitle = PlainTextSanitizer.sanitizeTitle(remote.title)
            .ifEmpty { PlainTextSanitizer.sanitizeTitle(matchedBook?.title) }
            .ifEmpty { PlainTextSanitizer.sanitizeTitle(local?.title) }
            .ifEmpty { "Untitled Book" }
        val sanitizedAuthor = PlainTextSanitizer.sanitizeAuthor(remote.author)
            .ifEmpty { PlainTextSanitizer.sanitizeAuthor(matchedBook?.author) }
            .ifEmpty { PlainTextSanitizer.sanitizeAuthor(local?.author) }
        val (resolvedFavorite, resolvedTagsJson) = resolveTagsAndFavorite(remote, local, pending)

        return ReaderDocumentEntity(
            id = remote.id,
            kind = DocumentKinds.BOOK,
            location = location,
            readwiseBookId = matchedBook?.id ?: local?.readwiseBookId,
            shelf = normalizedBookShelf,
            title = sanitizedTitle,
            author = sanitizedAuthor,
            sourceName = "Book",
            wordCount = remote.wordCount ?: local?.wordCount ?: 0,
            readingMinutes = remote.estimatedReadingMinutes(),
            pageCount = matchedBook?.pageCount?.takeIf { it > 0 } ?: local?.pageCount ?: 0,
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

    private fun resolveMatchedBookShelf(book: ReadwiseBook): String? = when {
        book.isDidNotFinish -> BookStatus.DID_NOT_FINISH.mcpShelf
        book.isFinished -> BookStatus.FINISHED.mcpShelf
        book.isCurrentlyReading -> BookStatus.READING.mcpShelf
        else -> book.normalizedShelf
    }

    private fun resolveTagsAndFavorite(
        remote: ReaderApiDocument,
        local: ReaderDocumentEntity?,
        pending: List<OutboxMutationEntity>,
    ): Pair<Boolean, String> {
        val baseTags = if (remote.tags != null) {
            remote.parsedTagNames()
        } else {
            ReadwiseTags.decodeTagsJson(local?.tagsJson)
        }
        val pendingFav = pending.lastOrNull { it.mutationType == MutationTypes.SET_FAVORITE }
        val finalTags = if (pendingFav != null) {
            val payload = runCatching {
                ReadwiseJson.decodeFromString(SetFavoriteMutationPayload.serializer(), pendingFav.payloadJson)
            }.getOrNull()
            ReadwiseTags.withFavoriteTag(baseTags, payload?.isFavorite ?: (local?.isFavorite ?: false))
        } else {
            baseTags
        }
        val isFavorite = if (remote.tags == null && pendingFav == null) {
            local?.isFavorite ?: ReadwiseTags.hasFavoriteTag(finalTags)
        } else {
            ReadwiseTags.hasFavoriteTag(finalTags)
        }
        return isFavorite to ReadwiseTags.encodeTagsJson(finalTags)
    }

    private fun remoteUpdatedAtBeatsLocal(remoteMs: Long, local: ReaderDocumentEntity): Boolean {
        val localBaselineMs = maxOf(local.remoteUpdatedAtMs, local.lastReadAtMs)
        if (localBaselineMs <= 0L) return remoteMs > 0L
        return remoteMs > localBaselineMs
    }

    private fun matchReadwiseBook(
        epub: ReaderApiDocument,
        local: ReaderDocumentEntity?,
        books: List<ReadwiseBook>,
        usedBookIds: Set<String>,
    ): ReadwiseBook? {
        val available = books.filter { it.id !in usedBookIds }
        if (available.isEmpty()) return null

        // 1. Direct readerDocId link or previously linked readwiseBookId
        available.firstOrNull { it.readerDocId == epub.id }?.let { return it }
        if (!local?.readwiseBookId.isNullOrBlank()) {
            available.firstOrNull { it.id == local?.readwiseBookId }?.let { return it }
        }

        // 2. Normalized Title + Author match
        val epubTitle = epub.title.orEmpty()
        val epubAuthor = epub.author.orEmpty()
        if (epubTitle.isNotBlank()) {
            available.firstOrNull { b ->
                titlesMatch(b.title, epubTitle) && authorsCompatible(b.author, epubAuthor)
            }?.let { return it }
        }

        return null
    }

    private fun extractSourceName(doc: ReaderApiDocument, sanitizedAuthor: String): String {
        PlainTextSanitizer.sanitizeSourceName(doc.siteName).takeIf { it.isNotEmpty() }?.let { return it }
        val candidateUrl = doc.sourceUrl?.takeIf { it.isNotBlank() } ?: doc.url
        val host = runCatching { URI(candidateUrl).host }.getOrNull()
            ?.removePrefix("www.")
            ?.let(PlainTextSanitizer::sanitizeSourceName)
        if (!host.isNullOrEmpty() && !host.contains("readwise.io")) {
            return host
        }
        PlainTextSanitizer.sanitizeSourceName(sanitizedAuthor).takeIf { it.isNotEmpty() }?.let { return it }
        return "Article"
    }

    companion object {
        private val NON_ALNUM_REGEX = Regex("[^a-z0-9]+")
        private val MULTI_SPACE_REGEX = Regex("\\s+")

        private fun normalizeCompareKey(raw: String?): String {
            if (raw.isNullOrBlank()) return ""
            return raw.lowercase()
                .substringBefore(':')
                .substringBefore(" - ")
                .replace(NON_ALNUM_REGEX, " ")
                .trim()
                .replace(MULTI_SPACE_REGEX, " ")
        }

        fun titlesMatch(a: String?, b: String?): Boolean {
            val na = normalizeCompareKey(a)
            val nb = normalizeCompareKey(b)
            if (na.isEmpty() || nb.isEmpty()) return false
            return na == nb
        }

        fun authorsCompatible(a: String?, b: String?): Boolean {
            val na = normalizeCompareKey(a)
            val nb = normalizeCompareKey(b)
            if (na.isEmpty() || nb.isEmpty()) return true
            return na == nb || na.contains(nb) || nb.contains(na)
        }
    }
}
