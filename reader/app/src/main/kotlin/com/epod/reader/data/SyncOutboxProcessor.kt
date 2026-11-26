package com.epod.reader.data

import com.epod.reader.api.BookSessionPayload
import com.epod.reader.api.BooksMcpApi
import com.epod.reader.api.ReaderApi
import com.epod.reader.api.ReaderBulkUpdateItem
import com.epod.reader.api.ReadwiseApiException
import com.epod.reader.api.ReadwiseBook
import com.epod.reader.api.ReadwiseJson
import com.epod.reader.api.ReadwiseMcpException
import com.epod.reader.api.ReadwiseTags
import com.epod.reader.api.ReadwiseTimestamps
import java.io.IOException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.Serializable

@Serializable
internal data class ProgressMutationPayload(
    val readingProgress: Float,
)

@Serializable
internal data class FinishBookMutationPayload(
    val readwiseBookId: String? = null,
    val title: String = "",
    val author: String = "",
    val pageCount: Int = 0,
)

@Serializable
internal data class RestartBookMutationPayload(
    val readwiseBookId: String? = null,
    val title: String = "",
    val author: String = "",
)

@Serializable
internal data class SetBookStatusMutationPayload(
    val status: BookStatus,
    val targetProgress: Float? = null,
    val resetProgress: Boolean = false,
    val readwiseBookId: String? = null,
    val title: String = "",
    val author: String = "",
    val pageCount: Int = 0,
)

@Serializable
internal data class SetFavoriteMutationPayload(
    val isFavorite: Boolean,
    val fallbackTags: List<String> = emptyList(),
)

@Serializable
internal data class SaveUrlMutationPayload(
    val url: String,
)

internal data class OutboxFlushOutcome(
    val allSucceeded: Boolean,
    val lastErrorMessage: String?,
    val hadDroppedFailure: Boolean = false,
)

internal class SyncOutboxProcessor(
    private val readerApi: ReaderApi,
    private val booksMcpApi: BooksMcpApi,
    private val documentDao: ReaderDocumentDao,
    private val outboxDao: OutboxDao,
    private val preferences: AppPreferences,
    private val sessionTracker: ReadingSessionTracker,
    private val outboxMutex: Mutex,
    private val flushMutex: Mutex,
    private val currentSessionEpoch: () -> Long,
    private val isSessionValid: (Long) -> Boolean,
    private val nowMs: () -> Long,
    private val onDocumentSavedToLater: (suspend (docId: String, callerEpoch: Long) -> Unit)? = null,
) {
    suspend fun enqueueMutationLocked(
        docId: String,
        replaceTypes: List<String>,
        mutationType: String,
        payloadJson: String = "{}",
        createdAtMs: Long = nowMs(),
    ) {
        if (replaceTypes.isNotEmpty()) {
            outboxDao.deleteByDocAndTypes(docId, replaceTypes)
        }
        outboxDao.insert(
            OutboxMutationEntity(
                docId = docId,
                mutationType = mutationType,
                payloadJson = payloadJson,
                createdAtMs = createdAtMs,
            ),
        )
    }

    suspend fun flushOutbox(): OutboxFlushOutcome = flushMutex.withLock {
        val callerEpoch = currentSessionEpoch()
        if (!isSessionValid(callerEpoch)) {
            return@withLock OutboxFlushOutcome(allSucceeded = false, lastErrorMessage = null)
        }

        // Phase 1: Snapshot & deduplicate pending outbox rows briefly under outboxMutex
        val activeQueue = outboxMutex.withLock {
            if (!isSessionValid(callerEpoch)) return@withLock emptyList()

            val drainedSession = sessionTracker.drainRestoredOrExpiredSession()
            if (drainedSession != null) {
                enqueueMutationLocked(
                    docId = drainedSession.docId,
                    replaceTypes = emptyList(),
                    mutationType = MutationTypes.CREATE_BOOK_SESSION,
                    payloadJson = ReadwiseJson.encodeToString(CompletedBookSession.serializer(), drainedSession),
                )
            }

            val rawQueue = outboxDao.getAllOrdered()
            if (rawQueue.isEmpty()) return@withLock emptyList()

            val latestProgressIdByDoc = HashMap<String, Long>()
            val latestSeenIdByDoc = HashMap<String, Long>()
            val latestFavoriteIdByDoc = HashMap<String, Long>()
            val latestSaveUrlIdByDoc = HashMap<String, Long>()
            val latestBookStatusIdByDoc = HashMap<String, Long>()
            val latestTerminalStatusIdByDoc = HashMap<String, Long>()
            for (item in rawQueue) {
                when (item.mutationType) {
                    MutationTypes.UPDATE_PROGRESS -> latestProgressIdByDoc[item.docId] = item.id
                    MutationTypes.MARK_SEEN, MutationTypes.MARK_UNSEEN -> latestSeenIdByDoc[item.docId] = item.id
                    MutationTypes.SET_FAVORITE -> latestFavoriteIdByDoc[item.docId] = item.id
                    MutationTypes.SAVE_URL_TO_LATER -> latestSaveUrlIdByDoc[item.docId] = item.id
                    MutationTypes.SET_BOOK_STATUS, MutationTypes.FINISH_BOOK, MutationTypes.RESTART_BOOK -> {
                        val prevBookId = latestBookStatusIdByDoc[item.docId]
                        if (prevBookId == null || item.id > prevBookId) {
                            latestBookStatusIdByDoc[item.docId] = item.id
                        }
                        val isTerminalResetOrFinish = when (item.mutationType) {
                            MutationTypes.FINISH_BOOK, MutationTypes.RESTART_BOOK -> true
                            MutationTypes.SET_BOOK_STATUS -> {
                                val payload = runCatching {
                                    ReadwiseJson.decodeFromString(
                                        SetBookStatusMutationPayload.serializer(),
                                        item.payloadJson,
                                    )
                                }.getOrNull()
                                payload?.status == BookStatus.FINISHED || payload?.resetProgress == true
                            }
                            else -> false
                        }
                        if (isTerminalResetOrFinish) {
                            val prevTermId = latestTerminalStatusIdByDoc[item.docId]
                            if (prevTermId == null || item.id > prevTermId) {
                                latestTerminalStatusIdByDoc[item.docId] = item.id
                            }
                        }
                    }
                    MutationTypes.ARCHIVE_ARTICLE -> {
                        val prevId = latestTerminalStatusIdByDoc[item.docId]
                        if (prevId == null || item.id > prevId) {
                            latestTerminalStatusIdByDoc[item.docId] = item.id
                        }
                    }
                }
            }

            val supersededIds = ArrayList<Long>()
            val snapshot = ArrayList<OutboxMutationEntity>(rawQueue.size)
            for (item in rawQueue) {
                when (item.mutationType) {
                    MutationTypes.UPDATE_PROGRESS -> {
                        val supersededByNewerProgress = latestProgressIdByDoc[item.docId] != item.id
                        val supersededByArchiveOrFinish =
                            (latestTerminalStatusIdByDoc[item.docId] ?: Long.MIN_VALUE) > item.id
                        if (supersededByNewerProgress || supersededByArchiveOrFinish) {
                            supersededIds.add(item.id)
                            continue
                        }
                    }
                    MutationTypes.MARK_SEEN, MutationTypes.MARK_UNSEEN -> {
                        if (latestSeenIdByDoc[item.docId] != item.id) {
                            supersededIds.add(item.id)
                            continue
                        }
                    }
                    MutationTypes.SET_FAVORITE -> {
                        if (latestFavoriteIdByDoc[item.docId] != item.id) {
                            supersededIds.add(item.id)
                            continue
                        }
                    }
                    MutationTypes.SAVE_URL_TO_LATER -> {
                        if (latestSaveUrlIdByDoc[item.docId] != item.id) {
                            supersededIds.add(item.id)
                            continue
                        }
                    }
                    MutationTypes.SET_BOOK_STATUS, MutationTypes.FINISH_BOOK, MutationTypes.RESTART_BOOK -> {
                        if (latestBookStatusIdByDoc[item.docId] != item.id) {
                            supersededIds.add(item.id)
                            continue
                        }
                    }
                }
                snapshot.add(item)
            }
            if (supersededIds.isNotEmpty()) {
                outboxDao.deleteByIds(supersededIds)
            }
            snapshot
        }

        if (activeQueue.isEmpty()) {
            return@withLock OutboxFlushOutcome(allSucceeded = true, lastErrorMessage = null)
        }

        var cachedMcpBooks: List<ReadwiseBook>? = null
        suspend fun getOrLoadMcpBooks(): List<ReadwiseBook> {
            cachedMcpBooks?.let { return it }
            val loaded = booksMcpApi.listBooks()
            cachedMcpBooks = loaded
            return loaded
        }

        var allSucceeded = true
        var lastOutboxErrorMessage: String? = null
        var hadDroppedFailure = false

        val seenMutations = activeQueue.filter {
            it.mutationType == MutationTypes.MARK_SEEN || it.mutationType == MutationTypes.MARK_UNSEEN
        }
        val otherMutations = activeQueue.filterNot {
            it.mutationType == MutationTypes.MARK_SEEN || it.mutationType == MutationTypes.MARK_UNSEEN
        }

        // Phase 2a: Send seen/unseen batch OUTSIDE outboxMutex, then apply outcomes by exact row ID
        if (seenMutations.isNotEmpty() && isSessionValid(callerEpoch)) {
            try {
                val bulkUpdates = seenMutations.map { m ->
                    ReaderBulkUpdateItem(
                        id = m.docId,
                        seen = m.mutationType == MutationTypes.MARK_SEEN,
                    )
                }
                val outcome = readerApi.bulkUpdateDocuments(bulkUpdates)
                val idsToDelete = ArrayList<Long>()
                val idsToIncrement = ArrayList<Long>()

                if (outcome.permanentFailedIds.isNotEmpty()) {
                    hadDroppedFailure = true
                    allSucceeded = false
                    lastOutboxErrorMessage =
                        "Outbox bulk_update dropped ${outcome.permanentFailedIds.size} permanently failed item(s)"
                }
                if (outcome.transientFailedIds.isNotEmpty()) {
                    allSucceeded = false
                    lastOutboxErrorMessage =
                        "Outbox bulk_update failed transiently for ${outcome.transientFailedIds.size} item(s)"
                }

                for (m in seenMutations) {
                    val cleanDocId = m.docId.trim()
                    when {
                        cleanDocId.isEmpty() || cleanDocId in outcome.succeededIds || cleanDocId in outcome.permanentFailedIds -> {
                            idsToDelete.add(m.id)
                        }
                        else -> {
                            allSucceeded = false
                            if (lastOutboxErrorMessage == null) {
                                lastOutboxErrorMessage = "Outbox bulk seen sync failed"
                            }
                            if (m.attemptCount + 1 >= MAX_OUTBOX_ATTEMPTS) {
                                idsToDelete.add(m.id)
                                hadDroppedFailure = true
                            } else {
                                idsToIncrement.add(m.id)
                            }
                        }
                    }
                }

                outboxMutex.withLock {
                    if (isSessionValid(callerEpoch)) {
                        if (idsToDelete.isNotEmpty()) {
                            outboxDao.deleteByIds(idsToDelete)
                        }
                        if (idsToIncrement.isNotEmpty()) {
                            outboxDao.incrementAttemptCountByIds(idsToIncrement)
                        }
                    }
                }
            } catch (err: Exception) {
                if (err is CancellationException) throw err
                val failure = outboxMutex.withLock {
                    if (!isSessionValid(callerEpoch)) {
                        null
                    } else {
                        handleOutboxFailureLocked(
                            mutations = seenMutations,
                            err = err,
                            logLabel = "Outbox bulk_update",
                            defaultMessage = "Outbox bulk seen sync failed",
                        )
                    }
                }
                if (failure != null) {
                    lastOutboxErrorMessage = failure.errorMessage
                    if (failure.hadDroppedFailure) hadDroppedFailure = true
                    allSucceeded = false
                }
            }
        }

        // Phase 2b: Send non-seen mutations OUTSIDE outboxMutex, re-checking row liveness by exact ID
        for (snapshotItem in otherMutations) {
            if (!isSessionValid(callerEpoch)) break
            val item = outboxMutex.withLock {
                if (!isSessionValid(callerEpoch)) {
                    null
                } else {
                    outboxDao.getAllOrdered().firstOrNull { it.id == snapshotItem.id }
                }
            } ?: continue

            try {
                when (item.mutationType) {
                    MutationTypes.UPDATE_PROGRESS -> {
                        val payload = ReadwiseJson.decodeFromString(
                            ProgressMutationPayload.serializer(),
                            item.payloadJson,
                        )
                        readerApi.updateDocument(
                            docId = item.docId,
                            readingProgress = payload.readingProgress.coerceIn(0f, 1f),
                        )
                    }

                    MutationTypes.ARCHIVE_ARTICLE -> {
                        readerApi.updateDocument(
                            docId = item.docId,
                            readingProgress = 1f,
                            location = DocumentLocations.ARCHIVE,
                        )
                    }

                    MutationTypes.MOVE_TO_LATER -> {
                        readerApi.updateDocument(
                            docId = item.docId,
                            location = DocumentLocations.LATER,
                        )
                    }

                    MutationTypes.SAVE_URL_TO_LATER -> {
                        val payload = runCatching {
                            ReadwiseJson.decodeFromString(
                                SaveUrlMutationPayload.serializer(),
                                item.payloadJson,
                            )
                        }.getOrNull()
                        val targetUrl = payload?.url?.trim().orEmpty()
                        if (targetUrl.isNotEmpty()) {
                            val saved = readerApi.saveDocumentUrl(
                                url = targetUrl,
                                location = DocumentLocations.LATER,
                            )
                            outboxMutex.withLock {
                                if (isSessionValid(callerEpoch)) {
                                    outboxDao.deleteByIds(listOf(item.id))
                                }
                            }
                            if (saved.id.isNotBlank() && isSessionValid(callerEpoch)) {
                                runCatching {
                                    onDocumentSavedToLater?.invoke(saved.id, callerEpoch)
                                }.onFailure { if (it is CancellationException) throw it }
                            }
                            continue
                        }
                    }

                    MutationTypes.SET_BOOK_STATUS -> {
                        val payload = ReadwiseJson.decodeFromString(
                            SetBookStatusMutationPayload.serializer(),
                            item.payloadJson,
                        )
                        val localDoc = outboxMutex.withLock { documentDao.getById(item.docId) }
                        val targetProgress = when {
                            payload.status == BookStatus.FINISHED -> 1f
                            payload.resetProgress -> payload.targetProgress?.takeIf { it.isFinite() }?.coerceIn(0f, 1f) ?: 0f
                            else -> (localDoc?.readingProgress?.takeIf { it.isFinite() }
                                ?: payload.targetProgress?.takeIf { it.isFinite() })?.coerceIn(0f, 1f)
                        }
                        readerApi.updateDocument(
                            docId = item.docId,
                            readingProgress = targetProgress,
                            location = payload.status.targetLocation,
                        )
                        val resolvedBookId = resolveOrCreateReadwiseBookId(
                            docId = item.docId,
                            explicitBookId = payload.readwiseBookId ?: localDoc?.readwiseBookId,
                            title = payload.title.ifBlank { localDoc?.title.orEmpty() },
                            author = payload.author.ifBlank { localDoc?.author.orEmpty() },
                            callerEpoch = callerEpoch,
                            mcpBooksLoader = ::getOrLoadMcpBooks,
                        )
                        if (resolvedBookId.isNullOrBlank()) {
                            throw ReadwiseMcpException(-1, "Could not resolve Readwise Book ID for ${item.docId}")
                        }
                        booksMcpApi.updateBook(
                            bookId = resolvedBookId,
                            shelf = payload.status.mcpShelf,
                            pageCount = null,
                            finishedReadingAt = if (payload.status == BookStatus.FINISHED) {
                                item.createdAtMs.takeIf { it > 0L }?.let(ReadwiseTimestamps::formatEpochMs)
                            } else {
                                null
                            },
                        )
                    }

                    MutationTypes.FINISH_BOOK -> {
                        readerApi.updateDocument(
                            docId = item.docId,
                            readingProgress = 1f,
                            location = DocumentLocations.ARCHIVE,
                        )
                        val payload = runCatching {
                            ReadwiseJson.decodeFromString(
                                FinishBookMutationPayload.serializer(),
                                item.payloadJson,
                            )
                        }.getOrDefault(FinishBookMutationPayload())
                        val localDoc = outboxMutex.withLock { documentDao.getById(item.docId) }
                        val resolvedBookId = resolveOrCreateReadwiseBookId(
                            docId = item.docId,
                            explicitBookId = payload.readwiseBookId ?: localDoc?.readwiseBookId,
                            title = payload.title.ifBlank { localDoc?.title.orEmpty() },
                            author = payload.author.ifBlank { localDoc?.author.orEmpty() },
                            callerEpoch = callerEpoch,
                            mcpBooksLoader = ::getOrLoadMcpBooks,
                        )
                        if (resolvedBookId.isNullOrBlank()) {
                            throw ReadwiseMcpException(-1, "Could not resolve Readwise Book ID for ${item.docId}")
                        }
                        booksMcpApi.updateBook(
                            bookId = resolvedBookId,
                            shelf = "finished",
                            pageCount = null,
                            finishedReadingAt = item.createdAtMs.takeIf { it > 0L }?.let(ReadwiseTimestamps::formatEpochMs),
                        )
                    }

                    MutationTypes.RESTART_BOOK -> {
                        readerApi.updateDocument(
                            docId = item.docId,
                            readingProgress = 0f,
                            location = DocumentLocations.LATER,
                        )
                        val payload = runCatching {
                            ReadwiseJson.decodeFromString(
                                RestartBookMutationPayload.serializer(),
                                item.payloadJson,
                            )
                        }.getOrDefault(RestartBookMutationPayload())
                        val localDoc = outboxMutex.withLock { documentDao.getById(item.docId) }
                        val resolvedBookId = resolveOrCreateReadwiseBookId(
                            docId = item.docId,
                            explicitBookId = payload.readwiseBookId ?: localDoc?.readwiseBookId,
                            title = payload.title.ifBlank { localDoc?.title.orEmpty() },
                            author = payload.author.ifBlank { localDoc?.author.orEmpty() },
                            callerEpoch = callerEpoch,
                            mcpBooksLoader = ::getOrLoadMcpBooks,
                        )
                        if (resolvedBookId.isNullOrBlank()) {
                            throw ReadwiseMcpException(-1, "Could not resolve Readwise Book ID for ${item.docId}")
                        }
                        booksMcpApi.updateBook(
                            bookId = resolvedBookId,
                            shelf = "currently_reading",
                            pageCount = null,
                        )
                    }

                    MutationTypes.CREATE_BOOK_SESSION -> {
                        val session = ReadwiseJson.decodeFromString(
                            CompletedBookSession.serializer(),
                            item.payloadJson,
                        )
                        val localDoc = outboxMutex.withLock { documentDao.getById(session.docId) }
                        val resolvedBookId = resolveOrCreateReadwiseBookId(
                            docId = session.docId,
                            explicitBookId = session.readwiseBookId ?: localDoc?.readwiseBookId,
                            title = localDoc?.title ?: "Untitled Book",
                            author = localDoc?.author,
                            callerEpoch = callerEpoch,
                            mcpBooksLoader = ::getOrLoadMcpBooks,
                        ) ?: throw IllegalStateException("Could not resolve Readwise Book ID for ${session.docId}")

                        booksMcpApi.createSession(
                            BookSessionPayload(
                                bookId = resolvedBookId,
                                startTimeIso = session.startTimeIso,
                                endTimeIso = session.endTimeIso,
                                durationSeconds = session.durationSeconds,
                                startProgress = session.startProgress,
                                endProgress = session.endProgress,
                                postToFeed = preferences.postSessionsToFeedFlow.value,
                            ),
                        )
                    }

                    MutationTypes.SET_FAVORITE -> {
                        val payload = ReadwiseJson.decodeFromString(
                            SetFavoriteMutationPayload.serializer(),
                            item.payloadJson,
                        )
                        val remoteDoc = readerApi.fetchDocumentById(
                            docId = item.docId,
                            withHtmlContent = false,
                            withRawSourceUrl = false,
                        )
                        val baseTags = if (remoteDoc?.tags != null) {
                            remoteDoc.parsedTagNames()
                        } else {
                            val localDoc = outboxMutex.withLock { documentDao.getById(item.docId) }
                            val localTags = ReadwiseTags.decodeTagsJson(localDoc?.tagsJson)
                            if (localTags.isNotEmpty()) localTags else payload.fallbackTags
                        }
                        val targetTags = ReadwiseTags.withFavoriteTag(baseTags, payload.isFavorite)
                        readerApi.updateDocument(
                            docId = item.docId,
                            tags = targetTags,
                        )
                        outboxMutex.withLock {
                            if (isSessionValid(callerEpoch)) {
                                val hasNewerFavorite = outboxDao.getAllOrdered().any {
                                    it.docId == item.docId &&
                                        it.mutationType == MutationTypes.SET_FAVORITE &&
                                        it.id != item.id
                                }
                                if (!hasNewerFavorite) {
                                    documentDao.updateFavoriteState(
                                        id = item.docId,
                                        isFavorite = payload.isFavorite,
                                        tagsJson = ReadwiseTags.encodeTagsJson(targetTags),
                                    )
                                }
                            }
                        }
                    }
                }
                outboxMutex.withLock {
                    if (isSessionValid(callerEpoch)) {
                        outboxDao.deleteByIds(listOf(item.id))
                    }
                }
            } catch (err: Exception) {
                if (err is CancellationException) throw err
                val failure = outboxMutex.withLock {
                    if (!isSessionValid(callerEpoch)) {
                        null
                    } else {
                        handleOutboxFailureLocked(
                            mutations = listOf(item),
                            err = err,
                            logLabel = "Outbox ${item.mutationType}",
                            defaultMessage = "Outbox sync failed",
                        )
                    }
                }
                if (failure != null) {
                    lastOutboxErrorMessage = failure.errorMessage
                    if (failure.hadDroppedFailure) hadDroppedFailure = true
                    allSucceeded = false
                }
            }
        }
        OutboxFlushOutcome(
            allSucceeded = allSucceeded,
            lastErrorMessage = lastOutboxErrorMessage,
            hadDroppedFailure = hadDroppedFailure,
        )
    }

    private suspend fun handleOutboxFailureLocked(
        mutations: List<OutboxMutationEntity>,
        err: Exception,
        logLabel: String,
        defaultMessage: String,
    ): FailureOutcome {
        if (err is CancellationException) throw err
        val errMsg = err.message ?: defaultMessage
        runCatching {
            android.util.Log.w("SyncCoordinator", "$logLabel failed: $errMsg")
        }
        val isPermanentError = err is IllegalArgumentException ||
            (err as? ReadwiseApiException)?.statusCode in PERMANENT_HTTP_CODES
        val isTransientError = err is IOException ||
            ((err as? ReadwiseApiException)?.statusCode?.let { it == 429 || it >= 500 } == true)
        val idsToDrop = ArrayList<Long>()
        val idsToIncrement = ArrayList<Long>()
        for (m in mutations) {
            val shouldDrop = isPermanentError ||
                (!isTransientError && m.attemptCount + 1 >= MAX_OUTBOX_ATTEMPTS)
            if (shouldDrop) {
                idsToDrop.add(m.id)
            } else {
                idsToIncrement.add(m.id)
            }
        }
        if (idsToDrop.isNotEmpty()) {
            outboxDao.deleteByIds(idsToDrop)
        }
        if (idsToIncrement.isNotEmpty()) {
            outboxDao.incrementAttemptCountByIds(idsToIncrement)
        }
        return FailureOutcome(
            errorMessage = errMsg,
            hadDroppedFailure = idsToDrop.isNotEmpty(),
        )
    }

    private suspend fun resolveOrCreateReadwiseBookId(
        docId: String,
        explicitBookId: String?,
        title: String,
        author: String?,
        callerEpoch: Long,
        mcpBooksLoader: suspend () -> List<ReadwiseBook>,
    ): String? {
        if (!explicitBookId.isNullOrBlank()) return explicitBookId

        val books = mcpBooksLoader()
        val matched = books.firstOrNull { it.readerDocId == docId }
            ?: books.firstOrNull { book ->
                CatalogReconciler.titlesMatch(book.title, title) &&
                    CatalogReconciler.authorsCompatible(book.author, author)
            }
        val cleanTitle = title.trim().ifEmpty { "Untitled Book" }
        val resolvedId = matched?.id ?: booksMcpApi.createBook(
            title = cleanTitle,
            author = author?.takeIf { it.isNotBlank() },
        ).id

        if (!resolvedId.isNullOrBlank()) {
            outboxMutex.withLock {
                if (isSessionValid(callerEpoch)) {
                    documentDao.getById(docId)?.let { existing ->
                        documentDao.upsert(existing.copy(readwiseBookId = resolvedId))
                    }
                    if (sessionTracker.activeDocId == docId) {
                        sessionTracker.updateBookMetadata(resolvedId, null)
                    }
                }
            }
        }
        return resolvedId
    }

    private data class FailureOutcome(
        val errorMessage: String,
        val hadDroppedFailure: Boolean,
    )

    companion object {
        private const val MAX_OUTBOX_ATTEMPTS = 10
        private val PERMANENT_HTTP_CODES = setOf(400, 404, 410, 422)
    }
}
