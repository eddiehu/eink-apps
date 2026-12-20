package com.epod.reader.data

import com.epod.eink.system.NetworkMonitor
import com.epod.reader.engine.EpubParser
import com.epod.reader.engine.ParsedDocument
import com.epod.reader.engine.XRayChunker
import com.epod.reader.engine.XRayLocalSearch
import java.io.File
import java.io.FileNotFoundException
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

sealed interface XRayEnqueueResult {
    data class Queued(val state: XRayBookStateEntity) : XRayEnqueueResult
    data class AlreadyReady(val state: XRayBookStateEntity) : XRayEnqueueResult
    data object MissingApiKey : XRayEnqueueResult
    data object BookNotFound : XRayEnqueueResult
}

/**
 * Coordinates causal 1 -> N book X-Ray indexing, per-docId serialization, resumable Room
 * checkpoints, spoiler-safe offline queries, on-demand online refinement, and lifecycle cleanup.
 */
class XRayIndexRepository internal constructor(
    private val documentDao: ReaderDocumentDao,
    private val xrayDao: XRayDao,
    private val sessionHistoryDao: ReadingSessionHistoryDao,
    private val credentialStore: XRayApiKeyStore,
    private val preferences: AppPreferences,
    private val llmClient: XRayLlmClient,
    private val networkMonitor: NetworkMonitor,
    private val scheduler: XRayIndexSchedulerPort,
    private val parseBookTextOnly: suspend (ReaderDocumentEntity) -> ParsedDocument?,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val nowMs: () -> Long = System::currentTimeMillis,
) {
    constructor(
        documentDao: ReaderDocumentDao,
        xrayDao: XRayDao,
        sessionHistoryDao: ReadingSessionHistoryDao,
        credentialStore: XRayApiKeyStore,
        preferences: AppPreferences,
        llmClient: XRayLlmClient,
        contentDownloadManager: ContentDownloadManager,
        networkMonitor: NetworkMonitor,
        scheduler: XRayIndexSchedulerPort,
        ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
        nowMs: () -> Long = System::currentTimeMillis,
    ) : this(
        documentDao = documentDao,
        xrayDao = xrayDao,
        sessionHistoryDao = sessionHistoryDao,
        credentialStore = credentialStore,
        preferences = preferences,
        llmClient = llmClient,
        networkMonitor = networkMonitor,
        scheduler = scheduler,
        parseBookTextOnly = { doc ->
            parseLocalBookTextOnly(doc, contentDownloadManager)
        },
        ioDispatcher = ioDispatcher,
        nowMs = nowMs,
    )

    private val docMutexes = ConcurrentHashMap<String, Mutex>()
    private val activeIndexingJobs = ConcurrentHashMap<String, Job>()

    private fun mutexFor(docId: String): Mutex =
        docMutexes.computeIfAbsent(docId) { Mutex() }

    fun observeBookState(docId: String): Flow<XRayBookStateEntity?> =
        xrayDao.observeBookState(docId)

    fun observeAllBookStates(): Flow<List<XRayBookStateEntity>> =
        xrayDao.observeAllBookStates()

    suspend fun getBookState(docId: String): XRayBookStateEntity? = withContext(ioDispatcher) {
        xrayDao.getBookState(docId)
    }

    suspend fun testConnection(
        apiKey: String = credentialStore.getGeminiApiKey().orEmpty(),
        modelId: String = preferences.xrayModelIdFlow.value,
    ): Result<Unit> = withContext(ioDispatcher) {
        try {
            llmClient.testConnection(apiKey = apiKey, modelId = modelId)
            Result.success(Unit)
        } catch (err: CancellationException) {
            throw err
        } catch (err: XRayError) {
            Result.failure(err)
        } catch (err: Throwable) {
            Result.failure(XRayError.Network(redactApiKey(err.message ?: "Connection failed", apiKey), err))
        }
    }

    suspend fun estimateIndexing(parsedDoc: ParsedDocument): XRayIndexingEstimate =
        withContext(ioDispatcher) {
            XRayChunker.chunk(parsedDoc).estimate
        }

    suspend fun enqueueBookIndex(
        docId: String,
        allowCellular: Boolean,
        forceReindex: Boolean = false,
        scheduleJob: Boolean = true,
    ): XRayEnqueueResult = withContext(ioDispatcher) {
        val cleanId = docId.trim()
        if (cleanId.isEmpty()) return@withContext XRayEnqueueResult.BookNotFound
        if (!credentialStore.hasGeminiApiKey()) return@withContext XRayEnqueueResult.MissingApiKey

        val result = mutexFor(cleanId).withLock {
            val doc = documentDao.getById(cleanId)
            if (doc == null || !doc.isBook) {
                return@withLock XRayEnqueueResult.BookNotFound
            }
            val modelId = XRayModelCatalog.resolveOrDefault(preferences.xrayModelIdFlow.value)
            val existing = xrayDao.getBookState(cleanId)
            if (existing != null &&
                !forceReindex &&
                existing.resolvedStatus == XRayBookIndexStatus.READY
            ) {
                return@withLock XRayEnqueueResult.AlreadyReady(existing)
            }

            val now = nowMs()
            val nextState = if (existing != null && !forceReindex) {
                existing.copy(
                    modelId = modelId,
                    status = XRayBookIndexStatus.QUEUED.name,
                    lastError = null,
                    updatedAtMs = now,
                    requestedOnCellular = existing.requestedOnCellular || allowCellular,
                ).also {
                    xrayDao.updateBookQueueState(
                        docId = cleanId,
                        status = it.status,
                        modelId = it.modelId,
                        requestedOnCellular = it.requestedOnCellular,
                        lastError = null,
                        updatedAtMs = now,
                    )
                }
            } else {
                val fresh = XRayBookStateEntity(
                    docId = cleanId,
                    contentHash = "",
                    modelId = modelId,
                    status = XRayBookIndexStatus.QUEUED.name,
                    totalBlocks = 0,
                    completedBlocks = 0,
                    estimatedTokens = 0,
                    lastError = null,
                    updatedAtMs = now,
                    requestedOnCellular = allowCellular,
                )
                if (forceReindex) {
                    xrayDao.deleteBookXRay(cleanId)
                }
                xrayDao.upsertBookState(fresh)
                fresh
            }
            XRayEnqueueResult.Queued(nextState)
        }

        if (scheduleJob && result is XRayEnqueueResult.Queued) {
            reconcileSchedule()
        }
        result
    }

    /**
     * Opt-in Wi-Fi auto-index trigger once user is actively reading a downloaded book
     * (`activeSessionElapsedMs >= 2m` or `sessionProgressDelta >= 1%`).
     */
    suspend fun maybeTriggerAutoIndex(
        docId: String,
        activeSessionElapsedMs: Long,
        sessionProgressDelta: Float,
    ): Boolean = withContext(ioDispatcher) {
        if (!preferences.xrayEnabledFlow.value || !preferences.xrayAutoIndexOnWifiFlow.value) {
            return@withContext false
        }
        if (!credentialStore.hasGeminiApiKey()) return@withContext false
        val metEngagementThreshold = activeSessionElapsedMs >= AUTO_INDEX_MIN_SESSION_MS ||
            sessionProgressDelta >= AUTO_INDEX_MIN_PROGRESS_DELTA
        if (!metEngagementThreshold) return@withContext false

        val net = networkMonitor.networkStateFlow.value
        if (!net.isConnected || !net.isUnmeteredWifi) return@withContext false

        val cleanId = docId.trim()
        if (cleanId.isEmpty()) return@withContext false
        val doc = documentDao.getById(cleanId) ?: return@withContext false
        if (!doc.isBook || !doc.isDownloaded) return@withContext false

        val existing = xrayDao.getBookState(cleanId)
        if (existing != null && existing.resolvedStatus != XRayBookIndexStatus.NOT_INDEXED) {
            return@withContext false
        }
        enqueueBookIndex(
            docId = cleanId,
            allowCellular = false,
            forceReindex = false,
            scheduleJob = true,
        ) is XRayEnqueueResult.Queued
    }

    suspend fun pauseIndexing(docId: String) = withContext(ioDispatcher) {
        val cleanId = docId.trim()
        if (cleanId.isEmpty()) return@withContext
        activeIndexingJobs.remove(cleanId)?.cancel()
        mutexFor(cleanId).withLock {
            val existing = xrayDao.getBookState(cleanId) ?: return@withLock
            if (existing.resolvedStatus.isActiveOrPending) {
                xrayDao.updateBookStatus(
                    docId = cleanId,
                    status = XRayBookIndexStatus.PAUSED.name,
                    lastError = null,
                    updatedAtMs = nowMs(),
                )
            }
        }
        reconcileSchedule()
    }

    suspend fun computePendingScheduleTarget(): XRayPendingScheduleTarget = withContext(ioDispatcher) {
        if (!credentialStore.hasGeminiApiKey()) {
            return@withContext XRayPendingScheduleTarget(
                hasPendingWork = false,
                requiresUnmetered = true,
                requiresBatteryNotLow = true,
            )
        }
        val pending = xrayDao.getPendingBookStates()
        if (pending.isEmpty()) {
            return@withContext XRayPendingScheduleTarget(
                hasPendingWork = false,
                requiresUnmetered = true,
                requiresBatteryNotLow = true,
            )
        }
        val hasCellularApproved = pending.any { it.requestedOnCellular }
        XRayPendingScheduleTarget(
            hasPendingWork = true,
            requiresUnmetered = !hasCellularApproved,
            requiresBatteryNotLow = !hasCellularApproved,
        )
    }

    suspend fun reconcileSchedule() {
        val target = computePendingScheduleTarget()
        if (!target.hasPendingWork) {
            scheduler.cancel(force = false)
        } else {
            scheduler.schedule(
                requiresUnmetered = target.requiresUnmetered,
                requiresBatteryNotLow = target.requiresBatteryNotLow,
            )
        }
    }

    suspend fun processPendingBooks(
        deadlineEpochMs: Long? = null,
        isUnmeteredNetwork: () -> Boolean = { networkMonitor.networkStateFlow.value.let { it.isConnected && it.isUnmeteredWifi } },
        isConnected: () -> Boolean = { networkMonitor.isOnline },
    ): XRayBatchRunOutcome = withContext(ioDispatcher) {
        var processedAny = false
        var hitTransient = false
        var hitPermanent = false
        var hitDeadline = false
        var skippedMetered = false

        val pending = xrayDao.getPendingBookStates()
        for (state in pending) {
            currentCoroutineContext().ensureActive()
            if (deadlineEpochMs != null && nowMs() >= deadlineEpochMs) {
                hitDeadline = true
                break
            }
            if (!isConnected()) {
                hitTransient = true
                break
            }
            if (!state.requestedOnCellular && !isUnmeteredNetwork()) {
                skippedMetered = true
                continue
            }
            val outcome = indexBook(
                docId = state.docId,
                deadlineEpochMs = deadlineEpochMs,
                isUnmeteredNetwork = isUnmeteredNetwork,
                isConnected = isConnected,
            )
            when (outcome) {
                BookIndexOutcome.Completed -> processedAny = true
                BookIndexOutcome.PausedOrSkipped -> Unit
                BookIndexOutcome.SoftDeadline -> {
                    processedAny = true
                    hitDeadline = true
                    break
                }
                BookIndexOutcome.DeferredToUnmetered -> {
                    skippedMetered = true
                }
                BookIndexOutcome.TransientFailure -> {
                    hitTransient = true
                }
                BookIndexOutcome.PermanentFailure -> {
                    hitPermanent = true
                }
            }
        }

        XRayBatchRunOutcome(
            processedAny = processedAny,
            hitTransientFailure = hitTransient,
            hitPermanentFailure = hitPermanent,
            hitSoftDeadline = hitDeadline,
            skippedDueToMeteredNetwork = skippedMetered,
        )
    }

    internal enum class BookIndexOutcome {
        Completed,
        PausedOrSkipped,
        SoftDeadline,
        DeferredToUnmetered,
        TransientFailure,
        PermanentFailure,
    }

    internal suspend fun indexBook(
        docId: String,
        deadlineEpochMs: Long? = null,
        isUnmeteredNetwork: () -> Boolean = { networkMonitor.networkStateFlow.value.let { it.isConnected && it.isUnmeteredWifi } },
        isConnected: () -> Boolean = { networkMonitor.isOnline },
    ): BookIndexOutcome = withContext(ioDispatcher) {
        val cleanId = docId.trim()
        val apiKey = credentialStore.getGeminiApiKey()
        if (apiKey.isNullOrBlank()) {
            mutexFor(cleanId).withLock {
                if (xrayDao.getBookState(cleanId) != null) {
                    xrayDao.updateBookStatus(
                        docId = cleanId,
                        status = XRayBookIndexStatus.PAUSED.name,
                        lastError = "Add a Gemini API key in AI X-Ray settings",
                        updatedAtMs = nowMs(),
                    )
                }
            }
            return@withContext BookIndexOutcome.PermanentFailure
        }

        val modelId = XRayModelCatalog.resolveOrDefault(preferences.xrayModelIdFlow.value)

        // Phase A: Parse & chunk under per-docId mutex, then drop ParsedDocument immediately before HTTP
        val prepared = prepareChunksForIndexing(cleanId, modelId)
        val plan = when (prepared) {
            is PrepareResult.Ready -> prepared
            is PrepareResult.Abort -> return@withContext prepared.outcome
        }

        val currentJob = currentCoroutineContext()[Job]
        if (currentJob != null) {
            activeIndexingJobs[cleanId] = currentJob
        }
        try {
            var requestedOnCellular = plan.requestedOnCellular
            for (blockIndex in plan.startBlockIndex until plan.chunked.chunks.size) {
                currentCoroutineContext().ensureActive()
                if (deadlineEpochMs != null && nowMs() >= deadlineEpochMs) {
                    return@withContext BookIndexOutcome.SoftDeadline
                }
                if (!isConnected()) {
                    mutexFor(cleanId).withLock {
                        val live = xrayDao.getBookState(cleanId)
                        if (live != null && live.resolvedStatus == XRayBookIndexStatus.INDEXING) {
                            xrayDao.updateBookStatus(
                                docId = cleanId,
                                status = XRayBookIndexStatus.QUEUED.name,
                                lastError = null,
                                updatedAtMs = nowMs(),
                            )
                        }
                    }
                    return@withContext BookIndexOutcome.TransientFailure
                }

                // Re-check live state & build causal context strictly < blockIndex
                val blockContext = mutexFor(cleanId).withLock {
                    val live = xrayDao.getBookState(cleanId)
                    if (live == null ||
                        live.resolvedStatus == XRayBookIndexStatus.PAUSED ||
                        live.contentHash != plan.chunked.contentHash
                    ) {
                        return@withLock null
                    }
                    requestedOnCellular = live.requestedOnCellular
                    if (!requestedOnCellular && !isUnmeteredNetwork()) {
                        xrayDao.updateBookStatus(
                            docId = cleanId,
                            status = XRayBookIndexStatus.QUEUED.name,
                            lastError = null,
                            updatedAtMs = nowMs(),
                        )
                        return@withLock BlockContextOrDefer.Deferred
                    }
                    val priorBlocks = xrayDao.getCompletedBlocksUpTo(cleanId, blockIndex)
                    val priorBlockMap = priorBlocks.associate { it.blockIndex to it.toSummary() }
                    val priorEntities = xrayDao.getEntitiesUpTo(cleanId, blockIndex)
                    val priorAliases = xrayDao.getAliasesUpTo(cleanId, blockIndex)
                    val priorDeltas = xrayDao.getDeltasUpTo(cleanId, blockIndex)
                    val priorMerges = xrayDao.getAliasMergesUpTo(cleanId, blockIndex)
                    val visibleCards = XRayLocalSearch.resolveVisibleEntities(
                        entities = priorEntities,
                        aliases = priorAliases,
                        deltas = priorDeltas,
                        aliasMerges = priorMerges,
                        blocksByIndex = priorBlockMap,
                        effectiveCutoff = blockIndex,
                    )
                    val activeSeeds = visibleCards
                        .take(MAX_PROMPT_ACTIVE_ENTITIES)
                        .map { card ->
                            XRayLlmActiveEntitySeed(
                                entityId = card.entityId,
                                canonicalName = card.canonicalName,
                                category = card.category,
                                aliases = card.aliases,
                                latestBio = card.latestBio,
                            )
                        }
                    BlockContextOrDefer.Ready(
                        priorSummaries = buildPriorBlockSummaryContext(priorBlocks),
                        priorStorySoFar = priorBlocks.lastOrNull()?.storySoFar,
                        activeSeeds = activeSeeds,
                    )
                } ?: return@withContext BookIndexOutcome.PausedOrSkipped

                if (blockContext is BlockContextOrDefer.Deferred) {
                    return@withContext BookIndexOutcome.DeferredToUnmetered
                }
                val readyCtx = blockContext as BlockContextOrDefer.Ready
                val chunk = plan.chunked.chunks[blockIndex]

                // HTTP call strictly OUTSIDE per-docId mutex
                val llmResult = try {
                    llmClient.indexBlock(
                        apiKey = apiKey,
                        modelId = modelId,
                        bookTitle = plan.bookTitle,
                        bookAuthor = plan.bookAuthor,
                        blockIndex = blockIndex,
                        totalBlocks = plan.chunked.chunks.size,
                        blockTitle = chunk.title,
                        blockText = chunk.text,
                        priorBlockSummaries = readyCtx.priorSummaries,
                        priorStorySoFar = readyCtx.priorStorySoFar,
                        activeEntities = readyCtx.activeSeeds,
                    )
                } catch (err: CancellationException) {
                    throw err
                } catch (err: XRayError) {
                    val safeMsg = redactApiKey(err.message, apiKey)
                    val isPermanent = err.isPermanent ||
                        err is XRayError.ResponseTruncated ||
                        err is XRayError.MalformedResponse
                    mutexFor(cleanId).withLock {
                        val live = xrayDao.getBookState(cleanId)
                        if (live != null &&
                            live.resolvedStatus != XRayBookIndexStatus.PAUSED &&
                            live.contentHash == plan.chunked.contentHash
                        ) {
                            xrayDao.updateBookStatus(
                                docId = cleanId,
                                status = if (isPermanent) {
                                    XRayBookIndexStatus.FAILED.name
                                } else {
                                    XRayBookIndexStatus.QUEUED.name
                                },
                                lastError = safeMsg,
                                updatedAtMs = nowMs(),
                            )
                        }
                    }
                    return@withContext if (isPermanent) {
                        BookIndexOutcome.PermanentFailure
                    } else {
                        BookIndexOutcome.TransientFailure
                    }
                }

                // Re-check status != PAUSED under per-docId mutex immediately before atomic Room commit
                val committed = mutexFor(cleanId).withLock {
                    val live = xrayDao.getBookState(cleanId)
                    if (live == null ||
                        live.resolvedStatus == XRayBookIndexStatus.PAUSED ||
                        live.contentHash != plan.chunked.contentHash
                    ) {
                        return@withLock false
                    }
                    val existingEntityIds = xrayDao.getEntities(cleanId).mapTo(HashSet()) { it.entityId }
                    val newEntities = ArrayList<XRayEntityRow>(llmResult.entityDeltas.size)
                    val newAliases = ArrayList<XRayEntityAliasRow>()
                    val newDeltas = ArrayList<XRayEntityDeltaRow>(llmResult.entityDeltas.size)
                    val knownEntityIds = HashSet<String>(existingEntityIds)

                    for (delta in llmResult.entityDeltas) {
                        knownEntityIds.add(delta.entityId)
                        newEntities.add(
                            XRayEntityRow(
                                docId = cleanId,
                                entityId = delta.entityId,
                                category = delta.category.name,
                                canonicalName = delta.name,
                                firstBlockIndex = blockIndex,
                            ),
                        )
                        // Record the name as a block-scoped alias as well (INSERT OR IGNORE) so if
                        // an existing entity acquires a newly revealed title/name at blockIndex, it
                        // never overwrites canonicalName and never leaks before blockIndex.
                        val nameLower = delta.name.trim().lowercase(Locale.US)
                        if (nameLower.isNotEmpty()) {
                            newAliases.add(
                                XRayEntityAliasRow(
                                    docId = cleanId,
                                    entityId = delta.entityId,
                                    aliasLower = nameLower,
                                    alias = delta.name.trim(),
                                    firstBlockIndex = blockIndex,
                                ),
                            )
                        }
                        for (alias in delta.aliases) {
                            val cleanAlias = alias.trim()
                            val aliasLower = cleanAlias.lowercase(Locale.US)
                            if (cleanAlias.length >= 2) {
                                newAliases.add(
                                    XRayEntityAliasRow(
                                        docId = cleanId,
                                        entityId = delta.entityId,
                                        aliasLower = aliasLower,
                                        alias = cleanAlias,
                                        firstBlockIndex = blockIndex,
                                    ),
                                )
                            }
                        }
                        newDeltas.add(
                            XRayEntityDeltaRow(
                                docId = cleanId,
                                entityId = delta.entityId,
                                blockIndex = blockIndex,
                                bioSnapshot = delta.bioSnapshot,
                                eventInBlock = delta.eventInBlock,
                            ),
                        )
                    }

                    val existingMerges = xrayDao.getAliasMerges(cleanId)
                    val validatedMerges = validateNewAliasMerges(
                        knownEntityIds = knownEntityIds,
                        existingMerges = existingMerges,
                        proposedMerges = llmResult.aliasMerges,
                        docId = cleanId,
                        blockIndex = blockIndex,
                    )

                    val nextCompleted = blockIndex + 1
                    val nextStatus = if (nextCompleted >= plan.chunked.chunks.size) {
                        XRayBookIndexStatus.READY
                    } else {
                        XRayBookIndexStatus.INDEXING
                    }
                    xrayDao.commitBlockResult(
                        docId = cleanId,
                        blockIndex = blockIndex,
                        blockSummary = llmResult.blockSummary,
                        storySoFar = llmResult.storySoFar,
                        newEntities = newEntities,
                        newAliases = newAliases,
                        newDeltas = newDeltas,
                        newMerges = validatedMerges,
                        completedBlocks = nextCompleted,
                        nextStatus = nextStatus.name,
                        updatedAtMs = nowMs(),
                    )
                    true
                }
                if (!committed) {
                    return@withContext BookIndexOutcome.PausedOrSkipped
                }
            }
            BookIndexOutcome.Completed
        } finally {
            if (currentJob != null) {
                activeIndexingJobs.remove(cleanId, currentJob)
            }
        }
    }

    private sealed interface PrepareResult {
        data class Ready(
            val bookTitle: String,
            val bookAuthor: String?,
            val chunked: XRayChunkedBook,
            val startBlockIndex: Int,
            val requestedOnCellular: Boolean,
        ) : PrepareResult

        data class Abort(val outcome: BookIndexOutcome) : PrepareResult
    }

    private sealed interface BlockContextOrDefer {
        data class Ready(
            val priorSummaries: List<String>,
            val priorStorySoFar: String?,
            val activeSeeds: List<XRayLlmActiveEntitySeed>,
        ) : BlockContextOrDefer

        data object Deferred : BlockContextOrDefer
    }

    private suspend fun prepareChunksForIndexing(
        docId: String,
        modelId: String,
    ): PrepareResult = mutexFor(docId).withLock {
        val state = xrayDao.getBookState(docId)
            ?: return@withLock PrepareResult.Abort(BookIndexOutcome.PausedOrSkipped)
        if (state.resolvedStatus == XRayBookIndexStatus.PAUSED ||
            state.resolvedStatus == XRayBookIndexStatus.READY
        ) {
            return@withLock PrepareResult.Abort(BookIndexOutcome.PausedOrSkipped)
        }
        val doc = documentDao.getById(docId)
        if (doc == null || !doc.isBook) {
            xrayDao.deleteBookXRay(docId)
            return@withLock PrepareResult.Abort(BookIndexOutcome.PausedOrSkipped)
        }

        // Parse & immediately chunk so ParsedDocument reference does not outlive this block
        val chunked = try {
            val parsedDoc = parseBookTextOnly(doc)
                ?: throw FileNotFoundException("Local EPUB unavailable for $docId")
            XRayChunker.chunk(parsedDoc)
        } catch (err: CancellationException) {
            throw err
        } catch (_: FileNotFoundException) {
            xrayDao.updateBookStatus(
                docId = docId,
                status = XRayBookIndexStatus.PAUSED.name,
                lastError = ERROR_REDOWNLOAD_TO_RESUME,
                updatedAtMs = nowMs(),
            )
            return@withLock PrepareResult.Abort(BookIndexOutcome.PermanentFailure)
        } catch (err: Throwable) {
            val safeMsg = redactApiKey(err.message ?: "Failed to read EPUB", null)
            xrayDao.updateBookStatus(
                docId = docId,
                status = XRayBookIndexStatus.FAILED.name,
                lastError = safeMsg,
                updatedAtMs = nowMs(),
            )
            return@withLock PrepareResult.Abort(BookIndexOutcome.PermanentFailure)
        }

        if (chunked.chunks.isEmpty()) {
            xrayDao.updateBookStatus(
                docId = docId,
                status = XRayBookIndexStatus.FAILED.name,
                lastError = "No readable text found in book",
                updatedAtMs = nowMs(),
            )
            return@withLock PrepareResult.Abort(BookIndexOutcome.PermanentFailure)
        }

        val existingBlocks = xrayDao.getBlocks(docId)
        val sameContent = state.contentHash.isNotEmpty() &&
            state.contentHash == chunked.contentHash &&
            state.totalBlocks == chunked.chunks.size &&
            existingBlocks.size == chunked.chunks.size

        val startBlockIndex = if (sameContent) {
            val completed = state.completedBlocks.coerceIn(0, chunked.chunks.size)
            if (completed >= chunked.chunks.size) {
                xrayDao.updateBookProgress(
                    docId = docId,
                    completedBlocks = chunked.chunks.size,
                    status = XRayBookIndexStatus.READY.name,
                    lastError = null,
                    updatedAtMs = nowMs(),
                )
                return@withLock PrepareResult.Abort(BookIndexOutcome.Completed)
            }
            xrayDao.updateBookQueueState(
                docId = docId,
                status = XRayBookIndexStatus.INDEXING.name,
                modelId = modelId,
                requestedOnCellular = state.requestedOnCellular,
                lastError = null,
                updatedAtMs = nowMs(),
            )
            completed
        } else {
            // Content hash changed or fresh start: atomically wipe old rows and restart at block 0
            val initialState = XRayBookStateEntity(
                docId = docId,
                contentHash = chunked.contentHash,
                modelId = modelId,
                status = XRayBookIndexStatus.INDEXING.name,
                totalBlocks = chunked.chunks.size,
                completedBlocks = 0,
                estimatedTokens = chunked.estimate.estimatedTotalTokens,
                lastError = null,
                updatedAtMs = nowMs(),
                requestedOnCellular = state.requestedOnCellular,
            )
            val initialBlocks = chunked.chunks.map { c ->
                XRayBlockEntity(
                    docId = docId,
                    blockIndex = c.blockIndex,
                    title = c.title,
                    startCharOffset = c.startCharOffset,
                    endCharOffset = c.endCharOffset,
                    blockSummary = null,
                    storySoFar = null,
                    actIndex = c.actIndex,
                )
            }
            xrayDao.initializeBookIndex(initialState, initialBlocks)
            0
        }

        PrepareResult.Ready(
            bookTitle = doc.title,
            bookAuthor = doc.author.takeIf { it.isNotBlank() },
            chunked = chunked,
            startBlockIndex = startBlockIndex,
            requestedOnCellular = state.requestedOnCellular,
        )
    }

    // ---- Offline Query APIs (for Phase 2 UI) ----

    suspend fun getRecapSnapshot(
        docId: String,
        leftPageStartCharOffset: Int,
        totalDocChars: Int,
        isFinishedBook: Boolean,
        currentContentHash: String? = null,
    ): XRayRecapSnapshot = withContext(ioDispatcher) {
        val state = xrayDao.getBookState(docId)
        val blocks = xrayDao.getBlocks(docId).map { it.toSummary() }
        val latestSession = sessionHistoryDao.getLatestForDoc(docId)
        XRayLocalSearch.buildRecapSnapshot(
            docId = docId,
            bookState = state,
            blocks = blocks,
            latestSession = latestSession,
            leftPageStartCharOffset = leftPageStartCharOffset,
            totalDocChars = totalDocChars,
            isFinishedBook = isFinishedBook,
            currentContentHash = currentContentHash,
        )
    }

    suspend fun getVisibleEntities(
        docId: String,
        leftPageStartCharOffset: Int,
        isFinishedBook: Boolean,
        currentContentHash: String? = null,
    ): List<XRayEntityCard> = withContext(ioDispatcher) {
        val state = xrayDao.getBookState(docId) ?: return@withContext emptyList()
        if (state.resolvedStatus == XRayBookIndexStatus.STALE) return@withContext emptyList()
        if (currentContentHash != null &&
            state.contentHash.isNotEmpty() &&
            state.contentHash != currentContentHash
        ) {
            return@withContext emptyList()
        }
        val blocks = xrayDao.getBlocks(docId).map { it.toSummary() }
        val cutoffExclusive = XRayLocalSearch.computeCutoffBlockExclusive(
            blocks = blocks,
            leftPageStartCharOffset = leftPageStartCharOffset,
            isFinishedBook = isFinishedBook,
        )
        val effectiveCutoff = XRayLocalSearch.computeEffectiveCutoff(
            cutoffBlockExclusive = cutoffExclusive,
            completedBlocks = state.completedBlocks,
        )
        if (effectiveCutoff <= 0) return@withContext emptyList()

        val entities = xrayDao.getEntitiesUpTo(docId, effectiveCutoff)
        val aliases = xrayDao.getAliasesUpTo(docId, effectiveCutoff)
        val deltas = xrayDao.getDeltasUpTo(docId, effectiveCutoff)
        val merges = xrayDao.getAliasMergesUpTo(docId, effectiveCutoff)
        XRayLocalSearch.resolveVisibleEntities(
            entities = entities,
            aliases = aliases,
            deltas = deltas,
            aliasMerges = merges,
            blocksByIndex = blocks.associateBy { it.blockIndex },
            effectiveCutoff = effectiveCutoff,
        )
    }

    suspend fun getCacheStats(): XRayCacheStats = withContext(ioDispatcher) {
        val states = xrayDao.getAllBookStates()
        val indexedCount = states.count { it.completedBlocks > 0 || it.resolvedStatus == XRayBookIndexStatus.READY }
        val readyCount = states.count { it.resolvedStatus == XRayBookIndexStatus.READY }
        val blockCount = xrayDao.getCompletedBlockCount()
        val entityCount = xrayDao.getTotalEntityCount()
        val estimatedBytes = xrayDao.getEstimatedTextBytes()
        XRayCacheStats(
            indexedBookCount = indexedCount,
            readyBookCount = readyCount,
            totalBlockCount = blockCount,
            totalEntityCount = entityCount,
            estimatedBytes = estimatedBytes,
        )
    }

    // ---- On-Demand Online Refinement APIs (strictly < anchor offset) ----

    suspend fun refineCurrentChapterRecap(
        doc: ReaderDocumentEntity,
        parsedDoc: ParsedDocument,
        currentCharOffset: Int,
        priorStorySoFar: String?,
        chapterStartCharOffset: Int,
        chapterTitle: String?,
    ): Result<String> = withContext(ioDispatcher) {
        val apiKey = credentialStore.getGeminiApiKey()
            ?: return@withContext Result.failure(XRayError.MissingApiKey())
        val modelId = XRayModelCatalog.resolveOrDefault(preferences.xrayModelIdFlow.value)
        val excerpt = XRayLocalSearch.extractTextRange(
            parsedDoc = parsedDoc,
            startGlobalCharOffset = chapterStartCharOffset,
            endGlobalCharOffsetExclusive = currentCharOffset,
        )
        if (excerpt.isBlank()) {
            return@withContext Result.failure(XRayError.MalformedResponse("No text read in current chapter yet"))
        }
        try {
            val summary = llmClient.refineRecap(
                apiKey = apiKey,
                modelId = modelId,
                bookTitle = doc.title,
                bookAuthor = doc.author.takeIf { it.isNotBlank() },
                priorStorySoFar = priorStorySoFar,
                excerptLabel = chapterTitle?.takeIf { it.isNotBlank() } ?: "Current chapter so far",
                excerptText = excerpt,
            )
            Result.success(summary)
        } catch (err: CancellationException) {
            throw err
        } catch (err: XRayError) {
            Result.failure(err)
        } catch (err: Throwable) {
            Result.failure(XRayError.Network(redactApiKey(err.message ?: "Recap refinement failed", apiKey), err))
        }
    }

    suspend fun refineExactSessionRecap(
        doc: ReaderDocumentEntity,
        parsedDoc: ParsedDocument,
        session: XRaySessionRecapRange,
        currentCharOffset: Int,
        priorStorySoFar: String?,
    ): Result<String> = withContext(ioDispatcher) {
        val apiKey = credentialStore.getGeminiApiKey()
            ?: return@withContext Result.failure(XRayError.MissingApiKey())
        val modelId = XRayModelCatalog.resolveOrDefault(preferences.xrayModelIdFlow.value)
        val rawStart = session.startCharOffset
            ?: (session.startProgress.coerceIn(0f, 1f) * parsedDoc.totalChars).toInt()
        val rawEnd = session.endCharOffset
            ?: (session.endProgress.coerceIn(0f, 1f) * parsedDoc.totalChars).toInt()
        val safeEnd = minOf(rawEnd, currentCharOffset).coerceIn(0, parsedDoc.totalChars)
        val safeStart = rawStart.coerceIn(0, safeEnd)
        val excerpt = XRayLocalSearch.extractTextRange(
            parsedDoc = parsedDoc,
            startGlobalCharOffset = safeStart,
            endGlobalCharOffsetExclusive = safeEnd,
        )
        if (excerpt.isBlank()) {
            return@withContext Result.failure(XRayError.MalformedResponse("No readable excerpt for last session"))
        }
        try {
            val summary = llmClient.refineRecap(
                apiKey = apiKey,
                modelId = modelId,
                bookTitle = doc.title,
                bookAuthor = doc.author.takeIf { it.isNotBlank() },
                priorStorySoFar = priorStorySoFar,
                excerptLabel = "Last reading session",
                excerptText = excerpt,
            )
            Result.success(summary)
        } catch (err: CancellationException) {
            throw err
        } catch (err: XRayError) {
            Result.failure(err)
        } catch (err: Throwable) {
            Result.failure(XRayError.Network(redactApiKey(err.message ?: "Session refinement failed", apiKey), err))
        }
    }

    suspend fun explainTermOnline(
        doc: ReaderDocumentEntity,
        parsedDoc: ParsedDocument,
        term: String,
        anchorGlobalCharOffset: Int,
        precomputedExcerpts: List<XRayMentionExcerpt>? = null,
    ): Result<String> = withContext(ioDispatcher) {
        val apiKey = credentialStore.getGeminiApiKey()
            ?: return@withContext Result.failure(XRayError.MissingApiKey())
        val modelId = XRayModelCatalog.resolveOrDefault(preferences.xrayModelIdFlow.value)
        val excerpts = precomputedExcerpts ?: XRayLocalSearch.extractPriorMentions(
            parsedDoc = parsedDoc,
            query = term,
            anchorGlobalCharOffset = anchorGlobalCharOffset,
        )
        val currentContext = XRayLocalSearch.extractTextRange(
            parsedDoc = parsedDoc,
            startGlobalCharOffset = (anchorGlobalCharOffset - 400).coerceAtLeast(0),
            endGlobalCharOffsetExclusive = anchorGlobalCharOffset,
            maxChars = 500,
        ).takeIf { it.isNotBlank() }

        try {
            val explanation = llmClient.explainFromExcerpts(
                apiKey = apiKey,
                modelId = modelId,
                bookTitle = doc.title,
                bookAuthor = doc.author.takeIf { it.isNotBlank() },
                term = term,
                priorExcerpts = excerpts.map { ex ->
                    val prefix = ex.chapterTitle?.let { "($it) " }.orEmpty()
                    "$prefix${ex.snippet}"
                },
                currentPageContext = currentContext,
            )
            Result.success(explanation)
        } catch (err: CancellationException) {
            throw err
        } catch (err: XRayError) {
            Result.failure(err)
        } catch (err: Throwable) {
            Result.failure(XRayError.Network(redactApiKey(err.message ?: "Explanation failed", apiKey), err))
        }
    }

    // ---- Lifecycle & Cleanup APIs ----

    suspend fun clearBookXRay(docId: String) = withContext(ioDispatcher) {
        val cleanId = docId.trim()
        if (cleanId.isEmpty()) return@withContext
        activeIndexingJobs.remove(cleanId)?.cancel()
        mutexFor(cleanId).withLock {
            xrayDao.deleteBookXRay(cleanId)
        }
        reconcileSchedule()
    }

    suspend fun clearAllXRayData() = withContext(ioDispatcher) {
        val jobs = activeIndexingJobs.values.toList()
        activeIndexingJobs.clear()
        jobs.forEach { it.cancel() }
        scheduler.cancel(force = true)
        xrayDao.clearAllXRay()
    }

    /**
     * Cancels active indexing and purges X-Ray + session history for a remotely deleted book.
     */
    suspend fun cancelAndClearDoc(docId: String) = withContext(ioDispatcher) {
        val cleanId = docId.trim()
        if (cleanId.isEmpty()) return@withContext
        activeIndexingJobs.remove(cleanId)?.cancel()
        mutexFor(cleanId).withLock {
            xrayDao.deleteBookXRay(cleanId)
            sessionHistoryDao.deleteByDocId(cleanId)
        }
        reconcileSchedule()
    }

    /**
     * Cancels Job 4103 and wipes all book X-Ray rows and reading session history when the Books tab
     * is disconnected. Preserves the user's BYOK Gemini API key in [XRayCredentialStore].
     */
    suspend fun cancelAndClearForBooksDisconnect() = withContext(ioDispatcher) {
        val jobs = activeIndexingJobs.values.toList()
        activeIndexingJobs.clear()
        jobs.forEach { it.cancel() }
        scheduler.cancel(force = true)
        xrayDao.clearAllXRay()
        sessionHistoryDao.clearAll()
    }

    /**
     * Prunes any X-Ray or session history rows referencing books no longer present in [validBookIds].
     */
    suspend fun pruneOrphanedBooks(validBookIds: Set<String>) = withContext(ioDispatcher) {
        val xrayDocIds = xrayDao.getAllBookStateDocIds()
        val orphanXRayIds = xrayDocIds.filter { it !in validBookIds }
        for (docId in orphanXRayIds) {
            activeIndexingJobs.remove(docId)?.cancel()
            mutexFor(docId).withLock {
                xrayDao.deleteBookXRay(docId)
            }
        }
        val sessionDocIds = sessionHistoryDao.getDistinctDocIds()
        val orphanSessionIds = sessionDocIds.filter { it !in validBookIds }
        if (orphanSessionIds.isNotEmpty()) {
            sessionHistoryDao.deleteByDocIds(orphanSessionIds)
        }
        if (orphanXRayIds.isNotEmpty()) {
            reconcileSchedule()
        }
    }

    companion object {
        const val AUTO_INDEX_MIN_SESSION_MS = 2 * 60_000L
        const val AUTO_INDEX_MIN_PROGRESS_DELTA = 0.01f
        const val ERROR_REDOWNLOAD_TO_RESUME = "Re-download book to resume"

        internal const val MAX_PROMPT_ACTIVE_ENTITIES = 60
        internal const val ACT_GROUPING_THRESHOLD_BLOCKS = 25
        internal const val RECENT_INDIVIDUAL_BLOCKS_WHEN_ACT_GROUPED = 10

        internal fun resolveLocalEpubFile(
            doc: ReaderDocumentEntity,
            downloadManager: ContentDownloadManager,
        ): File? {
            val fromDoc = doc.localContentPath?.takeIf { it.isNotBlank() }?.let(::File)
                ?.takeIf { it.exists() && it.isFile && it.length() > 0L }
            if (fromDoc != null) return fromDoc
            val fromBooksDir = downloadManager.bookEpubFile(doc.id)
            return fromBooksDir.takeIf { it.exists() && it.isFile && it.length() > 0L }
        }

        internal fun buildPriorBlockSummaryContext(
            completedBlocks: List<XRayBlockEntity>,
        ): List<String> {
            val withSummary = completedBlocks
                .filter { !it.blockSummary.isNullOrBlank() }
                .sortedBy { it.blockIndex }
            if (withSummary.isEmpty()) return emptyList()
            if (withSummary.size <= ACT_GROUPING_THRESHOLD_BLOCKS) {
                return withSummary.map { b ->
                    "Section ${b.blockIndex + 1} (${b.title}): ${b.blockSummary!!.trim()}"
                }
            }
            val splitIdx = (withSummary.size - RECENT_INDIVIDUAL_BLOCKS_WHEN_ACT_GROUPED).coerceAtLeast(1)
            val older = withSummary.subList(0, splitIdx)
            val recent = withSummary.subList(splitIdx, withSummary.size)

            val groupedOlder = older.groupBy { it.actIndex }.entries
                .sortedBy { it.key }
                .map { (actIdx, blocksInAct) ->
                    val rangeLabel = if (blocksInAct.size == 1) {
                        blocksInAct.first().title
                    } else {
                        "${blocksInAct.first().title} – ${blocksInAct.last().title}"
                    }
                    val condensed = blocksInAct
                        .map { firstSentence(it.blockSummary.orEmpty()) }
                        .filter { it.isNotEmpty() }
                        .joinToString(" ")
                        .take(360)
                    "Act ${actIdx + 1} ($rangeLabel): $condensed"
                }

            val recentLines = recent.map { b ->
                "Section ${b.blockIndex + 1} (${b.title}): ${b.blockSummary!!.trim()}"
            }
            return groupedOlder + recentLines
        }

        internal fun validateNewAliasMerges(
            knownEntityIds: Set<String>,
            existingMerges: List<XRayAliasMergeRow>,
            proposedMerges: List<XRayLlmAliasMerge>,
            docId: String,
            blockIndex: Int,
        ): List<XRayAliasMergeRow> {
            if (proposedMerges.isEmpty()) return emptyList()
            val parentMap = HashMap<String, String>(existingMerges.size + proposedMerges.size)
            for (existing in existingMerges.sortedBy { it.revealedAtBlock }) {
                if (existing.sourceEntityId != existing.targetEntityId) {
                    parentMap.putIfAbsent(existing.sourceEntityId, existing.targetEntityId)
                }
            }
            val accepted = ArrayList<XRayAliasMergeRow>()
            for (proposed in proposedMerges) {
                val src = proposed.sourceEntityId.trim()
                val dst = proposed.targetEntityId.trim()
                if (src.isEmpty() || dst.isEmpty() || src == dst) continue
                if (src !in knownEntityIds || dst !in knownEntityIds) continue
                if (parentMap.containsKey(src)) continue
                if (wouldCreateCycle(parentMap, src, dst)) continue

                parentMap[src] = dst
                accepted.add(
                    XRayAliasMergeRow(
                        docId = docId,
                        sourceEntityId = src,
                        targetEntityId = dst,
                        revealedAtBlock = blockIndex,
                    ),
                )
            }
            return accepted
        }

        private fun wouldCreateCycle(
            parentMap: Map<String, String>,
            sourceId: String,
            targetId: String,
        ): Boolean {
            val visited = HashSet<String>()
            var cur: String? = targetId
            while (cur != null) {
                if (cur == sourceId) return true
                if (!visited.add(cur)) return true
                cur = parentMap[cur]
            }
            return false
        }

        private fun firstSentence(text: String): String {
            val trimmed = text.trim()
            if (trimmed.isEmpty()) return ""
            val dot = trimmed.indexOf('.')
            return if (dot in 1..200) {
                trimmed.substring(0, dot + 1)
            } else {
                trimmed.take(140)
            }
        }
    }
}

private suspend fun parseLocalBookTextOnly(
    doc: ReaderDocumentEntity,
    contentDownloadManager: ContentDownloadManager,
): ParsedDocument {
    contentDownloadManager.peekCachedParsedBook(doc)?.let { return it }
    val epubFile = XRayIndexRepository.resolveLocalEpubFile(doc, contentDownloadManager)
        ?: throw FileNotFoundException("Local EPUB missing for ${doc.id}")
    return contentDownloadManager.mutexFor(doc.id).withLock {
        if (!epubFile.exists() || !epubFile.isFile || epubFile.length() <= 0L) {
            throw FileNotFoundException("Local EPUB missing for ${doc.id}")
        }
        val callContext = currentCoroutineContext()
        EpubParser.parse(
            docId = doc.id,
            epubFile = epubFile,
            assetCacheRootDir = contentDownloadManager.epubAssetsCacheDir,
            fallbackTitle = doc.title,
            fallbackAuthor = doc.author.takeIf { it.isNotBlank() },
            isCancelled = { !callContext.isActive },
            extractImages = false,
            parseCss = false,
        ).document
    }
}
