package com.epod.reader.data

import com.epod.reader.api.BookSessionPayload
import com.epod.reader.api.BooksMcpApi
import com.epod.reader.api.ReaderApi
import com.epod.reader.api.ReaderBulkUpdateItem
import com.epod.reader.api.ReadwiseApiException
import com.epod.reader.api.ReadwiseBook
import com.epod.reader.api.ReadwiseJson
import com.epod.reader.api.ReadwiseMcpException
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
    private val nowMs: () -> Long,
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

    suspend fun flushOutbox(): OutboxFlushOutcome = outboxMutex.withLock {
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
        if (rawQueue.isEmpty()) return@withLock OutboxFlushOutcome(allSucceeded = true, lastErrorMessage = null)

        // Deduplicate superseded UPDATE_PROGRESS and MARK_SEEN/MARK_UNSEEN rows per docId before sending
        val latestProgressIdByDoc = HashMap<String, Long>()
        val latestSeenIdByDoc = HashMap<String, Long>()
        val docsWithTerminalStatusChange = HashSet<String>()
        for (item in rawQueue) {
            when (item.mutationType) {
                MutationTypes.UPDATE_PROGRESS -> latestProgressIdByDoc[item.docId] = item.id
                MutationTypes.MARK_SEEN, MutationTypes.MARK_UNSEEN -> latestSeenIdByDoc[item.docId] = item.id
                MutationTypes.ARCHIVE_ARTICLE, MutationTypes.FINISH_BOOK -> {
                    docsWithTerminalStatusChange.add(item.docId)
                }
            }
        }

        val supersededIds = ArrayList<Long>()
        val activeQueue = ArrayList<OutboxMutationEntity>(rawQueue.size)
        for (item in rawQueue) {
            when (item.mutationType) {
                MutationTypes.UPDATE_PROGRESS -> {
                    val supersededByNewerProgress = latestProgressIdByDoc[item.docId] != item.id
                    val supersededByArchiveOrFinish = item.docId in docsWithTerminalStatusChange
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
            }
            activeQueue.add(item)
        }
        if (supersededIds.isNotEmpty()) {
            outboxDao.deleteByIds(supersededIds)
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

        if (seenMutations.isNotEmpty()) {
            try {
                val bulkUpdates = seenMutations.map { m ->
                    ReaderBulkUpdateItem(
                        id = m.docId,
                        seen = m.mutationType == MutationTypes.MARK_SEEN,
                    )
                }
                readerApi.bulkUpdateDocuments(bulkUpdates)
                outboxDao.deleteByIds(seenMutations.map { it.id })
            } catch (err: Exception) {
                val failure = handleOutboxFailure(
                    mutations = seenMutations,
                    err = err,
                    logLabel = "Outbox bulk_update",
                    defaultMessage = "Outbox bulk seen sync failed",
                )
                lastOutboxErrorMessage = failure.errorMessage
                if (failure.hadDroppedFailure) hadDroppedFailure = true
                allSucceeded = false
            }
        }

        for (item in otherMutations) {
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
                        val localDoc = documentDao.getById(item.docId)
                        val resolvedBookId = resolveOrCreateReadwiseBookId(
                            docId = item.docId,
                            explicitBookId = payload.readwiseBookId ?: localDoc?.readwiseBookId,
                            title = payload.title.ifBlank { localDoc?.title.orEmpty() },
                            author = payload.author.ifBlank { localDoc?.author.orEmpty() },
                            mcpBooksLoader = ::getOrLoadMcpBooks,
                        )
                        if (resolvedBookId.isNullOrBlank()) {
                            throw ReadwiseMcpException(-1, "Could not resolve Readwise Book ID for ${item.docId}")
                        }
                        booksMcpApi.updateBook(
                            bookId = resolvedBookId,
                            shelf = "finished",
                            pageCount = null,
                        )
                    }

                    MutationTypes.CREATE_BOOK_SESSION -> {
                        val session = ReadwiseJson.decodeFromString(
                            CompletedBookSession.serializer(),
                            item.payloadJson,
                        )
                        val localDoc = documentDao.getById(session.docId)
                        val resolvedBookId = resolveOrCreateReadwiseBookId(
                            docId = session.docId,
                            explicitBookId = session.readwiseBookId ?: localDoc?.readwiseBookId,
                            title = localDoc?.title ?: "Untitled Book",
                            author = localDoc?.author,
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
                }
                outboxDao.deleteByIds(listOf(item.id))
            } catch (err: Exception) {
                val failure = handleOutboxFailure(
                    mutations = listOf(item),
                    err = err,
                    logLabel = "Outbox ${item.mutationType}",
                    defaultMessage = "Outbox sync failed",
                )
                lastOutboxErrorMessage = failure.errorMessage
                if (failure.hadDroppedFailure) hadDroppedFailure = true
                allSucceeded = false
            }
        }
        OutboxFlushOutcome(
            allSucceeded = allSucceeded,
            lastErrorMessage = lastOutboxErrorMessage,
            hadDroppedFailure = hadDroppedFailure,
        )
    }

    private suspend fun handleOutboxFailure(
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
        val isPermanentHttpError = (err as? ReadwiseApiException)?.statusCode in PERMANENT_HTTP_CODES
        val isTransientError = err is IOException ||
            ((err as? ReadwiseApiException)?.statusCode?.let { it == 429 || it >= 500 } == true)
        val idsToDrop = ArrayList<Long>()
        val idsToIncrement = ArrayList<Long>()
        for (m in mutations) {
            val shouldDrop = isPermanentHttpError ||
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
            documentDao.getById(docId)?.let { existing ->
                documentDao.upsert(existing.copy(readwiseBookId = resolvedId))
            }
            if (sessionTracker.activeDocId == docId) {
                sessionTracker.updateBookMetadata(resolvedId, null)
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
