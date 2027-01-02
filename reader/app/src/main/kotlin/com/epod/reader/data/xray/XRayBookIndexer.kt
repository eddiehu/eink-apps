package com.epod.reader.data.xray

import com.epod.eink.system.NetworkMonitor
import com.epod.reader.engine.model.ParsedDocument
import com.epod.reader.engine.xray.XRayBookIndexStatus
import com.epod.reader.engine.xray.XRayChunkedBook
import com.epod.reader.engine.xray.XRayChunker
import com.epod.reader.engine.xray.XRayEntityCard
import com.epod.reader.engine.xray.XRayLocalSearch
import java.io.FileNotFoundException
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import com.epod.reader.data.db.ReaderDocumentDao
import com.epod.reader.data.db.ReaderDocumentEntity
import com.epod.reader.data.db.XRayAliasMergeRow
import com.epod.reader.data.db.XRayBlockEntity
import com.epod.reader.data.db.XRayBookStateEntity
import com.epod.reader.data.db.XRayDao
import com.epod.reader.data.db.XRayEntityAliasRow
import com.epod.reader.data.db.XRayEntityDeltaRow
import com.epod.reader.data.db.XRayEntityRow
import com.epod.reader.data.prefs.AppPreferences

/**
 * Runs causal 1 -> N book X-Ray indexing with per-book cancellation isolation, per-block API key
 * re-verification, atomic Room commits guarded by [clearEpoch] + [bulkClearMutex], and merge
 * cycle validation.
 */
internal class XRayBookIndexer(
    private val documentDao: ReaderDocumentDao,
    private val xrayDao: XRayDao,
    private val credentialStore: XRayApiKeyStore,
    private val preferences: AppPreferences,
    private val llmClient: XRayLlmClient,
    private val networkMonitor: NetworkMonitor,
    private val parseBookTextOnly: suspend (ReaderDocumentEntity) -> ParsedDocument?,
    private val ioDispatcher: CoroutineDispatcher,
    private val nowMs: () -> Long,
    private val mutexFor: (String) -> Mutex,
    private val bulkClearMutex: Mutex,
    private val clearEpoch: AtomicLong,
    private val activeIndexingJobs: ConcurrentHashMap<String, Job>,
) {
    internal enum class BookIndexOutcome {
        Completed,
        PausedOrSkipped,
        SoftDeadline,
        DeferredToUnmetered,
        TransientFailure,
        PermanentFailure,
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
            val priorStorySoFarThroughBlockIndex: Int?,
            val activeSeeds: List<XRayLlmActiveEntitySeed>,
            val compactRoster: List<XRayLlmCompactEntitySeed>,
            val knownEntityIds: Set<String>,
            val includeStorySoFar: Boolean,
        ) : BlockContextOrDefer

        data object Deferred : BlockContextOrDefer

        data object ReachedTarget : BlockContextOrDefer
    }

    private enum class CommitOutcome {
        CONTINUE,
        COMPLETED_WINDOW_OR_BOOK,
        ABORTED,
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
        val parentJob = currentCoroutineContext()[Job]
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

            var outcome = BookIndexOutcome.PausedOrSkipped
            // Isolate each book in a child Job so pausing/clearing bookA cancels only bookA
            // and never strands queued bookB in the same batch run.
            val bookJob = launch(ioDispatcher) {
                outcome = try {
                    indexBook(
                        docId = state.docId,
                        deadlineEpochMs = deadlineEpochMs,
                        isUnmeteredNetwork = isUnmeteredNetwork,
                        isConnected = isConnected,
                    )
                } catch (ce: CancellationException) {
                    if (parentJob != null && !parentJob.isActive) {
                        throw ce
                    }
                    BookIndexOutcome.PausedOrSkipped
                }
            }
            bookJob.join()
            if (parentJob != null && !parentJob.isActive) {
                currentCoroutineContext().ensureActive()
            }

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

    internal suspend fun indexBook(
        docId: String,
        deadlineEpochMs: Long? = null,
        isUnmeteredNetwork: () -> Boolean = { networkMonitor.networkStateFlow.value.let { it.isConnected && it.isUnmeteredWifi } },
        isConnected: () -> Boolean = { networkMonitor.isOnline },
    ): BookIndexOutcome = withContext(ioDispatcher) {
        val cleanId = docId.trim()
        if (cleanId.isEmpty()) return@withContext BookIndexOutcome.PausedOrSkipped
        val startEpoch = clearEpoch.get()
        val currentJob = currentCoroutineContext()[Job]
        // Register active job BEFORE prepareChunksForIndexing so clear/pause/disconnect can cancel & join it
        if (currentJob != null) {
            activeIndexingJobs[cleanId] = currentJob
        }
        try {
            val initialApiKey = credentialStore.getGeminiApiKey()
            if (initialApiKey.isNullOrBlank()) {
                pauseForMissingApiKey(cleanId, startEpoch)
                return@withContext BookIndexOutcome.PermanentFailure
            }

            val modelId = XRayModelCatalog.resolveOrDefault(preferences.xrayModelIdFlow.value)

            // Phase A: Parse & chunk under per-docId mutex, then drop ParsedDocument immediately before HTTP
            val prepared = prepareChunksForIndexing(cleanId, modelId, startEpoch)
            val plan = when (prepared) {
                is PrepareResult.Ready -> prepared
                is PrepareResult.Abort -> return@withContext prepared.outcome
            }

            val totalBlocks = plan.chunked.chunks.size
            var requestedOnCellular = plan.requestedOnCellular
            for (blockIndex in plan.startBlockIndex until totalBlocks) {
                currentCoroutineContext().ensureActive()
                // Re-read API key before every block so clearing or rotating the key takes effect immediately
                val blockApiKey = credentialStore.getGeminiApiKey()
                if (blockApiKey.isNullOrBlank()) {
                    pauseForMissingApiKey(cleanId, startEpoch)
                    return@withContext BookIndexOutcome.PermanentFailure
                }
                if (deadlineEpochMs != null && nowMs() >= deadlineEpochMs) {
                    return@withContext BookIndexOutcome.SoftDeadline
                }
                if (!isConnected()) {
                    mutexFor(cleanId).withLock {
                        bulkClearMutex.withLock {
                            if (isEpochAndDocValid(cleanId, startEpoch)) {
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
                        }
                    }
                    return@withContext BookIndexOutcome.TransientFailure
                }

                val chunk = plan.chunked.chunks[blockIndex]

                // Re-check live state, rolling window target & build causal context strictly < blockIndex
                val blockContext = mutexFor(cleanId).withLock {
                    if (clearEpoch.get() != startEpoch) return@withLock null
                    val live = xrayDao.getBookState(cleanId)
                    if (live == null ||
                        live.resolvedStatus == XRayBookIndexStatus.PAUSED ||
                        live.contentHash != plan.chunked.contentHash
                    ) {
                        return@withLock null
                    }
                    val normalizedTarget = normalizeTargetBlocks(live.targetBlocks, totalBlocks)
                    val effectiveEndExclusive = (normalizedTarget ?: totalBlocks).coerceIn(0, totalBlocks)
                    if (blockIndex >= effectiveEndExclusive) {
                        bulkClearMutex.withLock {
                            if (isEpochAndDocValid(cleanId, startEpoch)) {
                                val finalCompleted = live.completedBlocks.coerceIn(0, totalBlocks)
                                val finalTarget = if (finalCompleted >= totalBlocks) null else normalizedTarget
                                xrayDao.updateBookProgress(
                                    docId = cleanId,
                                    completedBlocks = finalCompleted,
                                    status = XRayBookIndexStatus.READY.name,
                                    targetBlocks = finalTarget,
                                    lastError = null,
                                    updatedAtMs = nowMs(),
                                )
                            }
                        }
                        return@withLock BlockContextOrDefer.ReachedTarget
                    }
                    requestedOnCellular = live.requestedOnCellular
                    if (!requestedOnCellular && !isUnmeteredNetwork()) {
                        bulkClearMutex.withLock {
                            if (isEpochAndDocValid(cleanId, startEpoch)) {
                                xrayDao.updateBookStatus(
                                    docId = cleanId,
                                    status = XRayBookIndexStatus.QUEUED.name,
                                    lastError = null,
                                    updatedAtMs = nowMs(),
                                )
                            }
                        }
                        return@withLock BlockContextOrDefer.Deferred
                    }
                    val priorBlocks = xrayDao.getCompletedBlocksUpTo(cleanId, blockIndex)
                    val priorBlockMap = priorBlocks.associate { it.blockIndex to it.toSummary() }
                    val priorEntities = xrayDao.getEntitiesUpTo(cleanId, blockIndex).map { it.toRecord() }
                    val priorAliases = xrayDao.getAliasesUpTo(cleanId, blockIndex).map { it.toRecord() }
                    val priorDeltas = xrayDao.getDeltasUpTo(cleanId, blockIndex).map { it.toRecord() }
                    val priorMerges = xrayDao.getAliasMergesUpTo(cleanId, blockIndex).map { it.toRecord() }
                    val visibleCards = XRayLocalSearch.resolveVisibleEntities(
                        entities = priorEntities,
                        aliases = priorAliases,
                        deltas = priorDeltas,
                        aliasMerges = priorMerges,
                        blocksByIndex = priorBlockMap,
                        effectiveCutoff = blockIndex,
                    )
                    val (activeSeeds, compactRoster) = selectEntitySeedsForBlock(
                        visibleCards = visibleCards,
                        blockText = chunk.text,
                    )
                    val lastRolledUpBlock = priorBlocks
                        .lastOrNull { !it.storySoFar.isNullOrBlank() }
                    val priorStorySoFar = lastRolledUpBlock?.storySoFar
                    val knownEntityIds = priorEntities.mapTo(HashSet(priorEntities.size)) { it.entityId }
                    BlockContextOrDefer.Ready(
                        priorSummaries = buildPriorBlockSummaryContext(priorBlocks),
                        priorStorySoFar = priorStorySoFar,
                        priorStorySoFarThroughBlockIndex = lastRolledUpBlock?.blockIndex,
                        activeSeeds = activeSeeds,
                        compactRoster = compactRoster,
                        knownEntityIds = knownEntityIds,
                        includeStorySoFar = shouldRollUpStorySoFar(blockIndex, totalBlocks),
                    )
                } ?: return@withContext BookIndexOutcome.PausedOrSkipped

                when (blockContext) {
                    BlockContextOrDefer.Deferred -> return@withContext BookIndexOutcome.DeferredToUnmetered
                    BlockContextOrDefer.ReachedTarget -> return@withContext BookIndexOutcome.Completed
                    is BlockContextOrDefer.Ready -> Unit
                }
                val readyCtx = blockContext as BlockContextOrDefer.Ready
                val effectiveThinkingLevel = XRayModelCatalog.effectiveThinkingLevel(
                    modelId = modelId,
                    preferred = preferences.xrayThinkingLevelFlow.value,
                )

                // HTTP call strictly OUTSIDE per-docId mutex and bulkClearMutex
                val llmResult = try {
                    llmClient.indexBlock(
                        apiKey = blockApiKey,
                        modelId = modelId,
                        bookTitle = plan.bookTitle,
                        bookAuthor = plan.bookAuthor,
                        blockIndex = blockIndex,
                        totalBlocks = totalBlocks,
                        blockTitle = chunk.title,
                        blockText = chunk.text,
                        priorBlockSummaries = readyCtx.priorSummaries,
                        priorStorySoFar = readyCtx.priorStorySoFar,
                        activeEntities = readyCtx.activeSeeds,
                        deadlineEpochMs = deadlineEpochMs,
                        compactEntityRoster = readyCtx.compactRoster,
                        includeStorySoFar = readyCtx.includeStorySoFar,
                        knownEntityIds = readyCtx.knownEntityIds,
                        thinkingLevel = effectiveThinkingLevel,
                        priorStorySoFarThroughBlockIndex = readyCtx.priorStorySoFarThroughBlockIndex,
                    )
                } catch (err: CancellationException) {
                    throw err
                } catch (err: XRayError) {
                    val safeMsg = redactApiKey(err.message, blockApiKey)
                    val isPermanent = err.isPermanent ||
                        err is XRayError.ResponseTruncated ||
                        err is XRayError.MalformedResponse
                    mutexFor(cleanId).withLock {
                        bulkClearMutex.withLock {
                            if (isEpochAndDocValid(cleanId, startEpoch)) {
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
                        }
                    }
                    return@withContext if (isPermanent) {
                        BookIndexOutcome.PermanentFailure
                    } else {
                        BookIndexOutcome.TransientFailure
                    }
                }

                // Re-check epoch, doc existence, live targetBlocks, and status != PAUSED under per-docId + bulkClear mutexes before commit
                val commitOutcome = mutexFor(cleanId).withLock {
                    bulkClearMutex.withLock {
                        if (!isEpochAndDocValid(cleanId, startEpoch)) {
                            return@withLock CommitOutcome.ABORTED
                        }
                        val live = xrayDao.getBookState(cleanId)
                        if (live == null ||
                            live.resolvedStatus == XRayBookIndexStatus.PAUSED ||
                            live.contentHash != plan.chunked.contentHash
                        ) {
                            return@withLock CommitOutcome.ABORTED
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
                        val normalizedTarget = normalizeTargetBlocks(live.targetBlocks, totalBlocks)
                        val effectiveEndExclusive = (normalizedTarget ?: totalBlocks).coerceIn(0, totalBlocks)
                        val reachedFullBook = nextCompleted >= totalBlocks
                        val reachedWindowCeiling = !reachedFullBook && nextCompleted >= effectiveEndExclusive
                        val nextStatus = if (reachedFullBook || reachedWindowCeiling) {
                            XRayBookIndexStatus.READY
                        } else {
                            XRayBookIndexStatus.INDEXING
                        }
                        val nextTargetBlocks = if (reachedFullBook) null else normalizedTarget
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
                            targetBlocks = nextTargetBlocks,
                            updatedAtMs = nowMs(),
                        )
                        if (reachedFullBook || reachedWindowCeiling) {
                            CommitOutcome.COMPLETED_WINDOW_OR_BOOK
                        } else {
                            CommitOutcome.CONTINUE
                        }
                    }
                }
                when (commitOutcome) {
                    CommitOutcome.ABORTED -> return@withContext BookIndexOutcome.PausedOrSkipped
                    CommitOutcome.COMPLETED_WINDOW_OR_BOOK -> return@withContext BookIndexOutcome.Completed
                    CommitOutcome.CONTINUE -> Unit
                }
            }
            BookIndexOutcome.Completed
        } finally {
            if (currentJob != null) {
                activeIndexingJobs.remove(cleanId, currentJob)
            }
        }
    }

    private suspend fun pauseForMissingApiKey(docId: String, startEpoch: Long) {
        mutexFor(docId).withLock {
            bulkClearMutex.withLock {
                if (!isEpochAndDocValid(docId, startEpoch)) return@withLock
                if (xrayDao.getBookState(docId) != null) {
                    xrayDao.updateBookStatus(
                        docId = docId,
                        status = XRayBookIndexStatus.PAUSED.name,
                        lastError = XRayError.MissingApiKey().message,
                        updatedAtMs = nowMs(),
                    )
                }
            }
        }
    }

    private suspend fun isEpochAndDocValid(docId: String, startEpoch: Long): Boolean =
        clearEpoch.get() == startEpoch && documentDao.getById(docId) != null

    private suspend fun prepareChunksForIndexing(
        docId: String,
        modelId: String,
        startEpoch: Long,
    ): PrepareResult = mutexFor(docId).withLock {
        val initialCheck = bulkClearMutex.withLock {
            if (clearEpoch.get() != startEpoch) {
                return@withLock null
            }
            val state = xrayDao.getBookState(docId) ?: return@withLock null
            if (state.resolvedStatus == XRayBookIndexStatus.PAUSED ||
                state.resolvedStatus == XRayBookIndexStatus.READY
            ) {
                return@withLock null
            }
            val doc = documentDao.getById(docId)
            if (doc == null || !doc.isBook) {
                xrayDao.deleteBookXRay(docId)
                return@withLock null
            }
            state to doc
        } ?: return@withLock PrepareResult.Abort(BookIndexOutcome.PausedOrSkipped)

        val (_, doc) = initialCheck

        // Parse & immediately chunk outside bulkClearMutex so bulk clears are never blocked on I/O
        val chunked = try {
            val parsedDoc = parseBookTextOnly(doc)
                ?: throw FileNotFoundException("Local EPUB unavailable for $docId")
            XRayChunker.chunk(parsedDoc)
        } catch (err: CancellationException) {
            throw err
        } catch (_: FileNotFoundException) {
            bulkClearMutex.withLock {
                if (isEpochAndDocValid(docId, startEpoch) && xrayDao.getBookState(docId) != null) {
                    xrayDao.updateBookStatus(
                        docId = docId,
                        status = XRayBookIndexStatus.PAUSED.name,
                        lastError = XRayIndexRepository.ERROR_REDOWNLOAD_TO_RESUME,
                        updatedAtMs = nowMs(),
                    )
                }
            }
            return@withLock PrepareResult.Abort(BookIndexOutcome.PermanentFailure)
        } catch (err: Throwable) {
            val safeMsg = redactApiKey(err.message ?: "Failed to read EPUB", null)
            bulkClearMutex.withLock {
                if (isEpochAndDocValid(docId, startEpoch) && xrayDao.getBookState(docId) != null) {
                    xrayDao.updateBookStatus(
                        docId = docId,
                        status = XRayBookIndexStatus.FAILED.name,
                        lastError = safeMsg,
                        updatedAtMs = nowMs(),
                    )
                }
            }
            return@withLock PrepareResult.Abort(BookIndexOutcome.PermanentFailure)
        }

        // Re-check epoch, doc existence, and live state under bulkClearMutex right before Room writes
        bulkClearMutex.withLock {
            if (!isEpochAndDocValid(docId, startEpoch)) {
                return@withLock PrepareResult.Abort(BookIndexOutcome.PausedOrSkipped)
            }
            val state = xrayDao.getBookState(docId)
                ?: return@withLock PrepareResult.Abort(BookIndexOutcome.PausedOrSkipped)
            if (state.resolvedStatus == XRayBookIndexStatus.PAUSED ||
                state.resolvedStatus == XRayBookIndexStatus.READY
            ) {
                return@withLock PrepareResult.Abort(BookIndexOutcome.PausedOrSkipped)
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

            val totalChunks = chunked.chunks.size
            val normalizedTarget = normalizeTargetBlocks(state.targetBlocks, totalChunks)
            val existingBlocks = xrayDao.getBlocks(docId)
            val sameContent = state.contentHash.isNotEmpty() &&
                state.contentHash == chunked.contentHash &&
                state.totalBlocks == totalChunks &&
                existingBlocks.size == totalChunks

            val startBlockIndex = if (sameContent) {
                val completed = state.completedBlocks.coerceIn(0, totalChunks)
                val effectiveEndExclusive = (normalizedTarget ?: totalChunks).coerceIn(0, totalChunks)
                if (completed >= effectiveEndExclusive) {
                    val finalTarget = if (completed >= totalChunks) null else normalizedTarget
                    xrayDao.updateBookProgress(
                        docId = docId,
                        completedBlocks = completed,
                        status = XRayBookIndexStatus.READY.name,
                        targetBlocks = finalTarget,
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
                    targetBlocks = normalizedTarget,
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
                    totalBlocks = totalChunks,
                    completedBlocks = 0,
                    estimatedTokens = chunked.estimate.estimatedTotalTokens,
                    lastError = null,
                    updatedAtMs = nowMs(),
                    requestedOnCellular = state.requestedOnCellular,
                    targetBlocks = normalizedTarget,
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
    }

    companion object {
        internal const val STORY_SO_FAR_ROLLUP_INTERVAL = 3
        internal const val MAX_PROMPT_ACTIVE_ENTITIES = 40
        internal const val MAX_PROMPT_COMPACT_ROSTER = 120
        internal const val ROLLING_WINDOW_AHEAD_BLOCKS = 8
        internal const val ROLLING_WINDOW_TOPUP_THRESHOLD = 3
        internal const val MIN_RECENT_PRIOR_BLOCK_SUMMARIES = 4
        internal const val MAX_RECENT_PRIOR_BLOCK_SUMMARIES = 6

        private val GENERIC_LEXICAL_STOP_TERMS = setOf(
            "man", "woman", "boy", "girl", "child", "kid", "stranger", "guard", "soldier",
            "captain", "commander", "general", "lord", "lady", "king", "queen", "prince", "princess",
            "doctor", "professor", "father", "mother", "brother", "sister", "son", "daughter",
            "husband", "wife", "master", "servant", "narrator", "author", "detective", "inspector",
            "investigator", "agent", "officer", "warden",
            "the man", "the woman", "the boy", "the girl", "the king", "the queen", "the captain",
            "the stranger", "the detective", "the investigator", "the narrator", "the doctor",
        )

        internal fun shouldRollUpStorySoFar(blockIndex: Int, totalBlocks: Int): Boolean =
            ((blockIndex + 1) % STORY_SO_FAR_ROLLUP_INTERVAL == 0) || (blockIndex == totalBlocks - 1)

        internal fun normalizeTargetBlocks(targetBlocks: Int?, totalBlocks: Int): Int? {
            if (targetBlocks == null) return null
            if (totalBlocks > 0 && targetBlocks >= totalBlocks) return null
            return targetBlocks.coerceAtLeast(1)
        }

        /**
         * Selects up to [MAX_PROMPT_ACTIVE_ENTITIES] (40) detailed entity seeds by lexically
         * pre-matching [visibleCards] against [blockText] (honoring the short-alias case-sensitive
         * guard in [XRayLocalSearch]), filling remaining slots with most recently seen unmatched
         * cards, and placing up to [MAX_PROMPT_COMPACT_ROSTER] (120) remaining cards in a compact
         * ID roster—both sorted stably by `(firstBlockIndex, entityId)`.
         */
        internal fun selectEntitySeedsForBlock(
            visibleCards: List<XRayEntityCard>,
            blockText: String,
        ): Pair<List<XRayLlmActiveEntitySeed>, List<XRayLlmCompactEntitySeed>> {
            if (visibleCards.isEmpty()) return emptyList<XRayLlmActiveEntitySeed>() to emptyList()
            val lowerText = blockText.lowercase(Locale.US)
            val matchedCards = ArrayList<XRayEntityCard>()
            val unmatchedCards = ArrayList<XRayEntityCard>()

            for (card in visibleCards) {
                var hit = false
                if (isLexicalMatchCandidate(card.canonicalName) &&
                    XRayLocalSearch.matchesTermInText(
                        text = blockText,
                        lowerText = lowerText,
                        rawTerm = card.canonicalName,
                        minTermLength = 3,
                    )
                ) {
                    hit = true
                }
                if (!hit) {
                    for (alias in card.aliases) {
                        if (isLexicalMatchCandidate(alias) &&
                            XRayLocalSearch.matchesTermInText(
                                text = blockText,
                                lowerText = lowerText,
                                rawTerm = alias,
                                minTermLength = 3,
                            )
                        ) {
                            hit = true
                            break
                        }
                    }
                }
                if (hit) {
                    matchedCards.add(card)
                } else {
                    unmatchedCards.add(card)
                }
            }

            val selectedCards = ArrayList<XRayEntityCard>(MAX_PROMPT_ACTIVE_ENTITIES)
            for (card in matchedCards) {
                if (selectedCards.size >= MAX_PROMPT_ACTIVE_ENTITIES) break
                selectedCards.add(card)
            }
            if (selectedCards.size < MAX_PROMPT_ACTIVE_ENTITIES) {
                for (card in unmatchedCards) {
                    if (selectedCards.size >= MAX_PROMPT_ACTIVE_ENTITIES) break
                    selectedCards.add(card)
                }
            }
            val selectedIds = selectedCards.mapTo(HashSet(selectedCards.size)) { it.entityId }
            val stableOrder = compareBy<XRayEntityCard> { it.firstBlockIndex }.thenBy { it.entityId }

            val activeSeeds = selectedCards
                .sortedWith(stableOrder)
                .map { card ->
                    XRayLlmActiveEntitySeed(
                        entityId = card.entityId,
                        canonicalName = card.canonicalName,
                        category = card.category,
                        aliases = card.aliases,
                        latestBio = card.latestBio,
                    )
                }
            val compactRoster = visibleCards
                .filter { it.entityId !in selectedIds }
                .take(MAX_PROMPT_COMPACT_ROSTER)
                .sortedWith(stableOrder)
                .map { card ->
                    XRayLlmCompactEntitySeed(
                        entityId = card.entityId,
                        canonicalName = card.canonicalName,
                        category = card.category,
                        aliases = card.aliases,
                    )
                }
            return activeSeeds to compactRoster
        }

        private fun isLexicalMatchCandidate(rawTerm: String): Boolean {
            val normalized = XRayLocalSearch.normalizeTerm(rawTerm)
            return normalized.length >= 3 && normalized !in GENERIC_LEXICAL_STOP_TERMS
        }

        internal fun buildPriorBlockSummaryContext(
            completedBlocks: List<XRayBlockEntity>,
        ): List<String> {
            val withSummary = completedBlocks
                .filter { !it.blockSummary.isNullOrBlank() }
                .sortedBy { it.blockIndex }
            if (withSummary.isEmpty()) return emptyList()
            val lastRolledUpIndex = withSummary
                .lastOrNull { !it.storySoFar.isNullOrBlank() }
                ?.blockIndex ?: -1
            val unrolledCount = withSummary.count { it.blockIndex > lastRolledUpIndex }
            val windowSize = maxOf(unrolledCount, MIN_RECENT_PRIOR_BLOCK_SUMMARIES)
                .coerceAtMost(MAX_RECENT_PRIOR_BLOCK_SUMMARIES)
            return withSummary.takeLast(windowSize).map { b ->
                "Section ${b.blockIndex + 1} (${sanitizeSingleLine(b.title)}): ${sanitizeSingleLine(b.blockSummary!!)}"
            }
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

        private fun sanitizeSingleLine(raw: String): String =
            raw.replace('\r', ' ').replace('\n', ' ').trim()
    }
}
