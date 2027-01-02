package com.epod.reader.data.sync

import com.epod.reader.backends.api.BackendRegistry
import com.epod.reader.backends.api.capabilitiesFor
import com.epod.reader.backends.auth.AccountStore
import com.epod.reader.backends.auth.TabSyncStateStore
import com.epod.reader.backends.common.IsoTimestamps
import com.epod.reader.backends.common.SharedJson
import com.epod.reader.backends.model.AccountId
import com.epod.reader.backends.model.AccountRecord
import com.epod.reader.backends.model.BackendException
import com.epod.reader.backends.model.BookSessionRecord
import com.epod.reader.backends.model.NormalizedBookShelf
import com.epod.reader.backends.model.NormalizedDocument
import com.epod.reader.backends.model.SaveUrlMetadata
import com.epod.reader.backends.model.TabSlot
import java.io.File
import java.io.IOException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.JsonNames
import com.epod.reader.data.content.ContentDownloadManager
import com.epod.reader.data.db.BookStatus
import com.epod.reader.data.db.DocumentLocations
import com.epod.reader.data.db.MutationTypes
import com.epod.reader.data.db.OutboxDao
import com.epod.reader.data.db.OutboxMutationEntity
import com.epod.reader.data.db.ReaderDocumentDao
import com.epod.reader.data.prefs.AppPreferences
import com.epod.reader.data.prefs.CompletedBookSession
import com.epod.reader.data.prefs.ReadingSessionTracker

@Serializable
internal data class ProgressMutationPayload(
    val readingProgress: Float,
)

@OptIn(ExperimentalSerializationApi::class)
@Serializable
internal data class FinishBookMutationPayload(
    @JsonNames("readwiseBookId")
    val remoteBookId: String? = null,
    val title: String = "",
    val author: String = "",
    val pageCount: Int = 0,
)

@OptIn(ExperimentalSerializationApi::class)
@Serializable
internal data class RestartBookMutationPayload(
    @JsonNames("readwiseBookId")
    val remoteBookId: String? = null,
    val title: String = "",
    val author: String = "",
)

@OptIn(ExperimentalSerializationApi::class)
@Serializable
internal data class SetBookStatusMutationPayload(
    val status: BookStatus,
    val targetProgress: Float? = null,
    val resetProgress: Boolean = false,
    @JsonNames("readwiseBookId")
    val remoteBookId: String? = null,
    val title: String = "",
    val author: String = "",
    val pageCount: Int = 0,
)

@Serializable
internal data class SetFavoriteMutationPayload(
    val isFavorite: Boolean,
    val opaqueTagsJson: String? = null,
    val fallbackTags: List<String> = emptyList(),
)

@Serializable
internal data class SaveUrlMutationPayload(
    val url: String,
    val sourceDocId: String? = null,
    val title: String? = null,
    val author: String? = null,
    val publishedAtMs: Long? = null,
    val imageUrl: String? = null,
)

internal data class OutboxFlushOutcome(
    val allSucceeded: Boolean,
    val lastErrorMessage: String?,
    val hadDroppedFailure: Boolean = false,
    val unauthorized: Boolean = false,
)

internal class SyncOutboxProcessor(
    private val accountStore: AccountStore,
    private val backendRegistry: BackendRegistry,
    private val tabSyncStateStore: TabSyncStateStore,
    private val documentDao: ReaderDocumentDao,
    private val outboxDao: OutboxDao,
    private val preferences: AppPreferences,
    private val sessionTracker: ReadingSessionTracker,
    private val outboxDbMutex: Mutex,
    private val tabFlushMutexes: Map<TabSlot, Mutex>,
    private val currentTabEpoch: (TabSlot) -> Long,
    private val isTabValid: (TabSlot, Long, AccountId) -> Boolean,
    private val isTabBoundToAccount: (TabSlot, Long, AccountId) -> Boolean = isTabValid,
    private val markNeedsReauthIfCurrent: suspend (TabSlot, Long, AccountRecord) -> Boolean = { tab, epoch, acc ->
        if (isTabBoundToAccount(tab, epoch, acc.id) &&
            accountStore.accountFor(acc.id)?.credentials == acc.credentials
        ) {
            accountStore.markNeedsReauth(acc.id, true)
            true
        } else {
            false
        }
    },
    private val nowMs: () -> Long,
    private val downloadManager: ContentDownloadManager? = null,
    private val onDocumentSavedToLater: (
        suspend (
            savedRemoteId: String,
            savedDoc: NormalizedDocument?,
            account: AccountRecord,
            callerEpoch: Long,
        ) -> Unit
    )? = null,
) {
    suspend fun enqueueMutationLocked(
        tabSlot: TabSlot,
        accountId: AccountId,
        docId: String,
        replaceTypes: List<String>,
        mutationType: String,
        payloadJson: String = "{}",
        createdAtMs: Long = nowMs(),
    ) {
        if (replaceTypes.isNotEmpty()) {
            outboxDao.deleteByDocsAndTypesForTab(tabSlot.name, listOf(docId), replaceTypes)
        }
        outboxDao.insert(
            OutboxMutationEntity(
                tabSlot = tabSlot.name,
                accountId = accountId.value,
                docId = docId,
                mutationType = mutationType,
                payloadJson = payloadJson,
                createdAtMs = createdAtMs,
            ),
        )
    }

    suspend fun flushPendingOutboxForTab(tab: TabSlot): OutboxFlushOutcome =
        tabFlushMutexes.getValue(tab).withLock {
            val boundAccountId = accountStore.bindingFor(tab)
                ?: return@withLock OutboxFlushOutcome(allSucceeded = true, lastErrorMessage = null)
            val account = accountStore.accountFor(boundAccountId)
                ?: return@withLock OutboxFlushOutcome(allSucceeded = true, lastErrorMessage = null)
            if (account.needsReauth) {
                return@withLock OutboxFlushOutcome(
                    allSucceeded = false,
                    lastErrorMessage = "${account.provider.displayName} sign-in required",
                    unauthorized = true,
                )
            }
            val callerEpoch = currentTabEpoch(tab)
            if (!isTabValid(tab, callerEpoch, account.id)) {
                return@withLock OutboxFlushOutcome(allSucceeded = false, lastErrorMessage = null)
            }

            val provider = runCatching { backendRegistry.providerFor(account.provider) }.getOrNull()
                ?: return@withLock OutboxFlushOutcome(allSucceeded = true, lastErrorMessage = null)
            val feedBackend = provider.feedBackend()
            val laterBackend = provider.laterBackend()
            val booksBackend = provider.booksBackend()
            val booksSupportsSessions =
                backendRegistry.capabilitiesFor(account, TabSlot.BOOKS).supportsReadingSessions

            // Phase 1: Snapshot & deduplicate pending outbox rows briefly under outboxDbMutex
            val activeQueue = outboxDbMutex.withLock {
                if (!isTabValid(tab, callerEpoch, account.id)) return@withLock emptyList()

                if (tab == TabSlot.BOOKS) {
                    val drainedSession = sessionTracker.drainRestoredOrExpiredSession()
                    if (booksSupportsSessions && drainedSession != null) {
                        enqueueMutationLocked(
                            tabSlot = TabSlot.BOOKS,
                            accountId = account.id,
                            docId = drainedSession.docId,
                            replaceTypes = emptyList(),
                            mutationType = MutationTypes.CREATE_BOOK_SESSION,
                            payloadJson = SharedJson.json.encodeToString(
                                CompletedBookSession.serializer(),
                                drainedSession,
                            ),
                        )
                    }
                }

                val rawQueue = outboxDao.getOrderedForTab(tab.name)
                    .filter { it.accountId == account.id.value }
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
                        MutationTypes.MARK_SEEN, MutationTypes.MARK_UNSEEN ->
                            latestSeenIdByDoc[item.docId] = item.id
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
                                        SharedJson.json.decodeFromString(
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

            var allSucceeded = true
            var lastOutboxErrorMessage: String? = null
            var hadDroppedFailure = false

            val seenMutations = activeQueue.filter {
                it.mutationType == MutationTypes.MARK_SEEN || it.mutationType == MutationTypes.MARK_UNSEEN
            }
            val otherMutations = activeQueue.filterNot {
                it.mutationType == MutationTypes.MARK_SEEN || it.mutationType == MutationTypes.MARK_UNSEEN
            }

            val remoteIdByDocId = outboxDbMutex.withLock {
                val docIds = activeQueue.map { it.docId }.distinct()
                documentDao.getByIds(docIds).associate { it.id to it.remoteId }
            }

            fun resolveRemoteId(docId: String): String =
                remoteIdByDocId[docId] ?: extractRemoteIdFallback(account, docId)

            // Phase 2a: Send seen/unseen batch OUTSIDE outboxDbMutex
            if (seenMutations.isNotEmpty() && isTabValid(tab, callerEpoch, account.id)) {
                try {
                    val markSeenList = seenMutations.filter { it.mutationType == MutationTypes.MARK_SEEN }
                    val markUnseenList = seenMutations.filter { it.mutationType == MutationTypes.MARK_UNSEEN }
                    val succeededRemoteIds = HashSet<String>()
                    val permanentFailedRemoteIds = HashSet<String>()
                    val transientFailedRemoteIds = HashSet<String>()

                    suspend fun dispatchSeenBatch(batch: List<OutboxMutationEntity>, seen: Boolean) {
                        if (batch.isEmpty()) return
                        val remoteIds = batch.map { resolveRemoteId(it.docId) }
                        val outcome = when (tab) {
                            TabSlot.FEED -> feedBackend?.bulkSetSeen(account, remoteIds, seen)
                            TabSlot.LATER -> laterBackend?.bulkSetSeen(account, remoteIds, seen)
                            TabSlot.BOOKS -> null
                        }
                        if (outcome == null) {
                            succeededRemoteIds.addAll(remoteIds)
                        } else {
                            succeededRemoteIds.addAll(outcome.succeededRemoteIds)
                            permanentFailedRemoteIds.addAll(outcome.permanentFailedRemoteIds)
                            transientFailedRemoteIds.addAll(outcome.transientFailedRemoteIds)
                        }
                    }

                    dispatchSeenBatch(markSeenList, seen = true)
                    dispatchSeenBatch(markUnseenList, seen = false)

                    val idsToDelete = ArrayList<Long>()
                    val idsToIncrement = ArrayList<Long>()

                    if (permanentFailedRemoteIds.isNotEmpty()) {
                        hadDroppedFailure = true
                        allSucceeded = false
                        lastOutboxErrorMessage =
                            "Outbox bulk_update dropped ${permanentFailedRemoteIds.size} permanently failed item(s)"
                    }
                    if (transientFailedRemoteIds.isNotEmpty()) {
                        allSucceeded = false
                        lastOutboxErrorMessage =
                            "Outbox bulk_update failed transiently for ${transientFailedRemoteIds.size} item(s)"
                    }

                    for (m in seenMutations) {
                        val remoteId = resolveRemoteId(m.docId).trim()
                        when {
                            remoteId.isEmpty() ||
                                remoteId in succeededRemoteIds ||
                                remoteId in permanentFailedRemoteIds -> {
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

                    outboxDbMutex.withLock {
                        if (isTabValid(tab, callerEpoch, account.id)) {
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
                    if (err is BackendException.Unauthorized) {
                        val markedReauth = markNeedsReauthIfCurrent(tab, callerEpoch, account)
                        return@withLock OutboxFlushOutcome(
                            allSucceeded = false,
                            lastErrorMessage = if (markedReauth) err.message else null,
                            hadDroppedFailure = false,
                            unauthorized = markedReauth,
                        )
                    }
                    val failure = outboxDbMutex.withLock {
                        if (!isTabValid(tab, callerEpoch, account.id)) {
                            null
                        } else {
                            handleOutboxFailureLocked(
                                mutations = seenMutations,
                                err = err,
                                logLabel = "Outbox bulk_update [$tab]",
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

            // Phase 2b: Send non-seen mutations OUTSIDE outboxDbMutex and batch succeeded deletes
            val succeededIdsToDelete = ArrayList<Long>()
            try {
                for (snapshotItem in otherMutations) {
                    if (!isTabValid(tab, callerEpoch, account.id)) break
                    val item = outboxDbMutex.withLock {
                        if (!isTabValid(tab, callerEpoch, account.id)) {
                            null
                        } else {
                            outboxDao.getById(snapshotItem.id)
                        }
                    } ?: continue

                    try {
                        val remoteId = resolveRemoteId(item.docId)
                        when (item.mutationType) {
                            MutationTypes.UPDATE_PROGRESS -> {
                                val payload = SharedJson.json.decodeFromString(
                                    ProgressMutationPayload.serializer(),
                                    item.payloadJson,
                                )
                                val clamped = payload.readingProgress.coerceIn(0f, 1f)
                                val newerRemote = when (tab) {
                                    TabSlot.FEED -> feedBackend?.updateProgress(
                                        account = account,
                                        remoteId = remoteId,
                                        progress = clamped,
                                        localUpdatedAtMs = item.createdAtMs,
                                    )
                                    TabSlot.LATER -> laterBackend?.updateProgress(
                                        account = account,
                                        remoteId = remoteId,
                                        progress = clamped,
                                        localUpdatedAtMs = item.createdAtMs,
                                    )
                                    TabSlot.BOOKS -> booksBackend?.updateBookProgress(
                                        account = account,
                                        remoteDocId = remoteId,
                                        progress = clamped,
                                        localUpdatedAtMs = item.createdAtMs,
                                    )
                                }
                                if (newerRemote != null) {
                                    outboxDbMutex.withLock {
                                        if (isTabValid(tab, callerEpoch, account.id)) {
                                            val hasNewerConflict =
                                                outboxDao.hasNewerMutation(
                                                    tabSlot = tab.name,
                                                    docId = item.docId,
                                                    mutationType = MutationTypes.UPDATE_PROGRESS,
                                                    minId = item.id,
                                                ) ||
                                                outboxDao.hasNewerMutation(
                                                    tabSlot = tab.name,
                                                    docId = item.docId,
                                                    mutationType = MutationTypes.ARCHIVE_ARTICLE,
                                                    minId = item.id,
                                                ) ||
                                                outboxDao.hasNewerMutation(
                                                    tabSlot = tab.name,
                                                    docId = item.docId,
                                                    mutationType = MutationTypes.MARK_UNSEEN,
                                                    minId = item.id,
                                                ) ||
                                                outboxDao.hasNewerMutation(
                                                    tabSlot = tab.name,
                                                    docId = item.docId,
                                                    mutationType = MutationTypes.SET_BOOK_STATUS,
                                                    minId = item.id,
                                                )
                                            if (!hasNewerConflict) {
                                                val local = documentDao.getById(item.docId)
                                                val remoteTs = newerRemote.remoteUpdatedAtMs
                                                val isArchivedArticle = local != null &&
                                                    local.isArticle &&
                                                    local.location == DocumentLocations.ARCHIVE
                                                if (local != null &&
                                                    !local.isDoneBook &&
                                                    !isArchivedArticle &&
                                                    remoteTs > local.lastReadAtMs
                                                ) {
                                                    val adoptedProgress = newerRemote.readingProgress
                                                        .takeIf { it.isFinite() }
                                                        ?.coerceIn(0f, 1f)
                                                        ?: local.readingProgress
                                                    documentDao.upsert(
                                                        local.copy(
                                                            readingProgress = adoptedProgress,
                                                            remoteUpdatedAtMs = maxOf(local.remoteUpdatedAtMs, remoteTs),
                                                            lastReadAtMs = maxOf(local.lastReadAtMs, remoteTs),
                                                            sortTimestampMs = maxOf(local.sortTimestampMs, remoteTs),
                                                        ),
                                                    )
                                                }
                                            }
                                        }
                                    }
                                }
                            }

                            MutationTypes.ARCHIVE_ARTICLE -> {
                                laterBackend?.archiveArticle(account, remoteId)
                            }

                            MutationTypes.MOVE_TO_LATER -> {
                                laterBackend?.moveToLater(account, remoteId, fromFeedInPlace = true)
                            }

                            MutationTypes.SAVE_URL_TO_LATER -> {
                                val payload = runCatching {
                                    SharedJson.json.decodeFromString(
                                        SaveUrlMutationPayload.serializer(),
                                        item.payloadJson,
                                    )
                                }.getOrNull()
                                val targetUrl = payload?.url?.trim().orEmpty()
                                if (payload != null && targetUrl.isNotEmpty() && laterBackend != null) {
                                    val metadata = buildSaveUrlMetadata(payload)
                                    val saved = laterBackend.saveUrl(
                                        account = account,
                                        url = targetUrl,
                                        syncState = tabSyncStateStore.get(TabSlot.LATER),
                                        metadata = metadata,
                                    )
                                    outboxDbMutex.withLock {
                                        if (isTabBoundToAccount(tab, callerEpoch, account.id)) {
                                            outboxDao.deleteByIds(listOf(item.id))
                                        }
                                    }
                                    if (saved.remoteId.isNotBlank() && isTabValid(tab, callerEpoch, account.id)) {
                                        runCatching {
                                            onDocumentSavedToLater?.invoke(
                                                saved.remoteId,
                                                saved.document,
                                                account,
                                                callerEpoch,
                                            )
                                        }.onFailure { if (it is CancellationException) throw it }
                                    }
                                    continue
                                }
                            }

                        MutationTypes.SET_BOOK_STATUS -> {
                            val payload = SharedJson.json.decodeFromString(
                                SetBookStatusMutationPayload.serializer(),
                                item.payloadJson,
                            )
                            val localDoc = outboxDbMutex.withLock { documentDao.getById(item.docId) }
                            val targetProgress = when {
                                payload.status == BookStatus.FINISHED -> 1f
                                payload.resetProgress ->
                                    payload.targetProgress?.takeIf { it.isFinite() }?.coerceIn(0f, 1f) ?: 0f
                                else -> (localDoc?.readingProgress?.takeIf { it.isFinite() }
                                    ?: payload.targetProgress?.takeIf { it.isFinite() })?.coerceIn(0f, 1f)
                            }
                            val finishedAtIso = if (payload.status == BookStatus.FINISHED) {
                                item.createdAtMs.takeIf { it > 0L }?.let(IsoTimestamps::formatEpochMs)
                            } else {
                                null
                            }
                            val resolvedBookId = booksBackend?.setBookStatus(
                                account = account,
                                remoteDocId = remoteId,
                                remoteBookId = payload.remoteBookId ?: localDoc?.remoteBookId,
                                title = payload.title.ifBlank { localDoc?.title.orEmpty() },
                                author = payload.author.ifBlank { localDoc?.author.orEmpty() }.takeIf { it.isNotBlank() },
                                shelf = payload.status.toNormalizedShelf(),
                                targetProgress = targetProgress,
                                finishedAtIso = finishedAtIso,
                            )
                            persistResolvedBookId(item.docId, resolvedBookId, tab, account.id, callerEpoch)
                        }

                        MutationTypes.FINISH_BOOK -> {
                            val payload = runCatching {
                                SharedJson.json.decodeFromString(
                                    FinishBookMutationPayload.serializer(),
                                    item.payloadJson,
                                )
                            }.getOrDefault(FinishBookMutationPayload())
                            val localDoc = outboxDbMutex.withLock { documentDao.getById(item.docId) }
                            val finishedAtIso =
                                item.createdAtMs.takeIf { it > 0L }?.let(IsoTimestamps::formatEpochMs)
                            val resolvedBookId = booksBackend?.setBookStatus(
                                account = account,
                                remoteDocId = remoteId,
                                remoteBookId = payload.remoteBookId ?: localDoc?.remoteBookId,
                                title = payload.title.ifBlank { localDoc?.title.orEmpty() },
                                author = payload.author.ifBlank { localDoc?.author.orEmpty() }.takeIf { it.isNotBlank() },
                                shelf = NormalizedBookShelf.FINISHED,
                                targetProgress = 1f,
                                finishedAtIso = finishedAtIso,
                            )
                            persistResolvedBookId(item.docId, resolvedBookId, tab, account.id, callerEpoch)
                        }

                        MutationTypes.RESTART_BOOK -> {
                            val payload = runCatching {
                                SharedJson.json.decodeFromString(
                                    RestartBookMutationPayload.serializer(),
                                    item.payloadJson,
                                )
                            }.getOrDefault(RestartBookMutationPayload())
                            val localDoc = outboxDbMutex.withLock { documentDao.getById(item.docId) }
                            val resolvedBookId = booksBackend?.setBookStatus(
                                account = account,
                                remoteDocId = remoteId,
                                remoteBookId = payload.remoteBookId ?: localDoc?.remoteBookId,
                                title = payload.title.ifBlank { localDoc?.title.orEmpty() },
                                author = payload.author.ifBlank { localDoc?.author.orEmpty() }.takeIf { it.isNotBlank() },
                                shelf = NormalizedBookShelf.CURRENTLY_READING,
                                targetProgress = 0f,
                                finishedAtIso = null,
                            )
                            persistResolvedBookId(item.docId, resolvedBookId, tab, account.id, callerEpoch)
                        }

                        MutationTypes.CREATE_BOOK_SESSION -> {
                            if (booksBackend != null && booksSupportsSessions) {
                                val session = SharedJson.json.decodeFromString(
                                    CompletedBookSession.serializer(),
                                    item.payloadJson,
                                )
                                val localDoc = outboxDbMutex.withLock { documentDao.getById(session.docId) }
                                val sessionRemoteId = localDoc?.remoteId ?: extractRemoteIdFallback(account, session.docId)
                                val resolvedBookId = booksBackend.recordReadingSession(
                                    account = account,
                                    session = BookSessionRecord(
                                        remoteDocId = sessionRemoteId,
                                        remoteBookId = session.remoteBookId ?: localDoc?.remoteBookId,
                                        title = localDoc?.title ?: "Untitled Book",
                                        author = localDoc?.author,
                                        startTimeIso = session.startTimeIso,
                                        endTimeIso = session.endTimeIso,
                                        durationSeconds = session.durationSeconds,
                                        startProgress = session.startProgress,
                                        endProgress = session.endProgress,
                                        postToFeed = preferences.postSessionsToFeedFlow.value,
                                    ),
                                )
                                persistResolvedBookId(session.docId, resolvedBookId, tab, account.id, callerEpoch)
                            }
                        }

                        MutationTypes.SET_FAVORITE -> {
                            val payload = SharedJson.json.decodeFromString(
                                SetFavoriteMutationPayload.serializer(),
                                item.payloadJson,
                            )
                            val localDoc = outboxDbMutex.withLock { documentDao.getById(item.docId) }
                            val knownOpaqueTagsJson = payload.opaqueTagsJson?.takeIf { it.isNotBlank() }
                                ?: localDoc?.tagsJson?.takeIf { it.isNotBlank() && it != "[]" }
                                ?: SharedJson.json.encodeToString(payload.fallbackTags)
                            val updatedOpaqueTagsJson = when (tab) {
                                TabSlot.FEED -> feedBackend?.setFavorite(
                                    account = account,
                                    remoteId = remoteId,
                                    isFavorite = payload.isFavorite,
                                    knownOpaqueTagsJson = knownOpaqueTagsJson,
                                )
                                TabSlot.LATER -> laterBackend?.setFavorite(
                                    account = account,
                                    remoteId = remoteId,
                                    isFavorite = payload.isFavorite,
                                    knownOpaqueTagsJson = knownOpaqueTagsJson,
                                )
                                TabSlot.BOOKS -> booksBackend?.setFavorite(
                                    account = account,
                                    remoteDocId = remoteId,
                                    isFavorite = payload.isFavorite,
                                    knownOpaqueTagsJson = knownOpaqueTagsJson,
                                )
                            }
                            outboxDbMutex.withLock {
                                if (isTabValid(tab, callerEpoch, account.id)) {
                                    val hasNewerFavorite = outboxDao.hasNewerMutation(
                                        tabSlot = tab.name,
                                        docId = item.docId,
                                        mutationType = MutationTypes.SET_FAVORITE,
                                        minId = item.id,
                                    )
                                    if (!hasNewerFavorite) {
                                        documentDao.updateFavoriteState(
                                            id = item.docId,
                                            isFavorite = payload.isFavorite,
                                            tagsJson = updatedOpaqueTagsJson ?: knownOpaqueTagsJson,
                                        )
                                    }
                                }
                            }
                        }
                    }

                        succeededIdsToDelete.add(item.id)
                    } catch (err: Exception) {
                        if (err is CancellationException) throw err
                        // Short-circuit immediately on 401/Unauthorized without incrementing attempts or dropping rows
                        if (err is BackendException.Unauthorized) {
                            val markedReauth = markNeedsReauthIfCurrent(tab, callerEpoch, account)
                            return@withLock OutboxFlushOutcome(
                                allSucceeded = false,
                                lastErrorMessage = if (markedReauth) err.message else null,
                                hadDroppedFailure = false,
                                unauthorized = markedReauth,
                            )
                        }
                        val failure = outboxDbMutex.withLock {
                            if (!isTabValid(tab, callerEpoch, account.id)) {
                                null
                            } else {
                                handleOutboxFailureLocked(
                                    mutations = listOf(item),
                                    err = err,
                                    logLabel = "Outbox ${item.mutationType} [$tab]",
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
            } finally {
                if (succeededIdsToDelete.isNotEmpty()) {
                    withContext(NonCancellable) {
                        outboxDbMutex.withLock {
                            if (isTabBoundToAccount(tab, callerEpoch, account.id)) {
                                outboxDao.deleteByIds(succeededIdsToDelete)
                            }
                        }
                    }
                }
            }

            OutboxFlushOutcome(
                allSucceeded = allSucceeded,
                lastErrorMessage = lastOutboxErrorMessage,
                hadDroppedFailure = hadDroppedFailure,
                unauthorized = false,
            )
        }

    private suspend fun persistResolvedBookId(
        docId: String,
        resolvedBookId: String?,
        tab: TabSlot,
        accountId: AccountId,
        callerEpoch: Long,
    ) {
        if (resolvedBookId.isNullOrBlank()) return
        outboxDbMutex.withLock {
            if (isTabValid(tab, callerEpoch, accountId)) {
                documentDao.getById(docId)?.let { existing ->
                    if (existing.remoteBookId != resolvedBookId) {
                        documentDao.upsert(existing.copy(remoteBookId = resolvedBookId))
                    }
                }
                if (sessionTracker.activeDocId == docId) {
                    sessionTracker.updateBookMetadata(resolvedBookId, null)
                }
            }
        }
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
            err is BackendException.PermanentProtocol ||
            err is BackendException.Deleted
        val isTransientError = err is IOException ||
            err is BackendException.Network ||
            err is BackendException.RateLimited ||
            err is BackendException.TransientServer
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

    private suspend fun buildSaveUrlMetadata(payload: SaveUrlMutationPayload): SaveUrlMetadata? {
        val title = payload.title?.trim()?.takeIf { it.isNotEmpty() }
        val author = payload.author?.trim()?.takeIf { it.isNotEmpty() }
        val publishedAtMs = payload.publishedAtMs?.takeIf { it > 0L }
        val imageUrl = payload.imageUrl?.trim()?.takeIf { it.isNotEmpty() }
        val sourceDocId = payload.sourceDocId?.trim()?.takeIf { it.isNotEmpty() }
        var html: String? = null
        var shouldCleanHtml = false
        if (sourceDocId != null && downloadManager != null) {
            val sourceDoc = outboxDbMutex.withLock { documentDao.getById(sourceDocId) }
            if (sourceDoc != null &&
                sourceDoc.isFullTextFetched &&
                downloadManager.hasValidLocalContent(sourceDoc)
            ) {
                val localPath = sourceDoc.localContentPath
                val readHtml = if (localPath != null) {
                    val file = File(localPath)
                    if (file.exists() && file.isFile && file.length() in 1L..MAX_SAVE_URL_HTML_BYTES.toLong()) {
                        runCatching {
                            ContentDownloadManager.readBoundedHtmlFile(file, MAX_SAVE_URL_HTML_BYTES)
                                .takeIf { it.isNotBlank() }
                        }.onFailure { if (it is CancellationException) throw it }
                            .getOrNull()
                    } else {
                        null
                    }
                } else {
                    null
                }
                if (readHtml != null) {
                    html = readHtml
                    shouldCleanHtml = true
                }
            }
        }
        if (title == null && author == null && publishedAtMs == null && imageUrl == null && html == null) {
            return null
        }
        return SaveUrlMetadata(
            title = title,
            author = author,
            publishedAtMs = publishedAtMs,
            imageUrl = imageUrl,
            html = html,
            shouldCleanHtml = shouldCleanHtml,
        )
    }

    private fun extractRemoteIdFallback(account: AccountRecord, docId: String): String {
        if (account.useBareLocalIds) return docId
        val prefix = "${account.id.value}:"
        return if (docId.startsWith(prefix)) docId.removePrefix(prefix) else docId
    }

    private data class FailureOutcome(
        val errorMessage: String,
        val hadDroppedFailure: Boolean,
    )

    companion object {
        private const val MAX_OUTBOX_ATTEMPTS = 10
        private const val MAX_SAVE_URL_HTML_BYTES = 2_000_000
    }
}
