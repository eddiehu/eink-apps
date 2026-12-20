package com.epod.reader.data

import com.epod.eink.system.NetworkMonitor
import com.epod.reader.engine.ParsedDocument
import com.epod.reader.engine.XRayBookIndexStatus
import com.epod.reader.engine.XRayChunkedBook
import com.epod.reader.engine.XRayChunker
import com.epod.reader.engine.XRayLocalSearch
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
            val activeSeeds: List<XRayLlmActiveEntitySeed>,
        ) : BlockContextOrDefer

        data object Deferred : BlockContextOrDefer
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

            var requestedOnCellular = plan.requestedOnCellular
            for (blockIndex in plan.startBlockIndex until plan.chunked.chunks.size) {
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

                // Re-check live state & build causal context strictly < blockIndex
                val blockContext = mutexFor(cleanId).withLock {
                    if (clearEpoch.get() != startEpoch) return@withLock null
                    val live = xrayDao.getBookState(cleanId)
                    if (live == null ||
                        live.resolvedStatus == XRayBookIndexStatus.PAUSED ||
                        live.contentHash != plan.chunked.contentHash
                    ) {
                        return@withLock null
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

                // HTTP call strictly OUTSIDE per-docId mutex and bulkClearMutex
                val llmResult = try {
                    llmClient.indexBlock(
                        apiKey = blockApiKey,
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
                        deadlineEpochMs = deadlineEpochMs,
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

                // Re-check epoch, doc existence, and status != PAUSED under per-docId + bulkClear mutexes before commit
                val committed = mutexFor(cleanId).withLock {
                    bulkClearMutex.withLock {
                        if (!isEpochAndDocValid(cleanId, startEpoch)) {
                            return@withLock false
                        }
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
    }

    companion object {
        internal const val MAX_PROMPT_ACTIVE_ENTITIES = 60
        internal const val ACT_GROUPING_THRESHOLD_BLOCKS = 25
        internal const val RECENT_INDIVIDUAL_BLOCKS_WHEN_ACT_GROUPED = 10

        internal fun buildPriorBlockSummaryContext(
            completedBlocks: List<XRayBlockEntity>,
        ): List<String> {
            val withSummary = completedBlocks
                .filter { !it.blockSummary.isNullOrBlank() }
                .sortedBy { it.blockIndex }
            if (withSummary.isEmpty()) return emptyList()
            if (withSummary.size <= ACT_GROUPING_THRESHOLD_BLOCKS) {
                return withSummary.map { b ->
                    "Section ${b.blockIndex + 1} (${sanitizeSingleLine(b.title)}): ${sanitizeSingleLine(b.blockSummary!!)}"
                }
            }
            val splitIdx = (withSummary.size - RECENT_INDIVIDUAL_BLOCKS_WHEN_ACT_GROUPED).coerceAtLeast(1)
            val older = withSummary.subList(0, splitIdx)
            val recent = withSummary.subList(splitIdx, withSummary.size)

            val groupedOlder = older.groupBy { it.actIndex }.entries
                .sortedBy { it.key }
                .map { (actIdx, blocksInAct) ->
                    val rangeLabel = if (blocksInAct.size == 1) {
                        sanitizeSingleLine(blocksInAct.first().title)
                    } else {
                        "${sanitizeSingleLine(blocksInAct.first().title)} – ${sanitizeSingleLine(blocksInAct.last().title)}"
                    }
                    val condensed = blocksInAct
                        .map { firstSentence(sanitizeSingleLine(it.blockSummary.orEmpty())) }
                        .filter { it.isNotEmpty() }
                        .joinToString(" ")
                        .take(360)
                    "Act ${actIdx + 1} ($rangeLabel): $condensed"
                }

            val recentLines = recent.map { b ->
                "Section ${b.blockIndex + 1} (${sanitizeSingleLine(b.title)}): ${sanitizeSingleLine(b.blockSummary!!)}"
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

        private fun sanitizeSingleLine(raw: String): String =
            raw.replace('\r', ' ').replace('\n', ' ').trim()
    }
}
