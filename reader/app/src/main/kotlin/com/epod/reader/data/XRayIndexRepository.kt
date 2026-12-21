package com.epod.reader.data

import com.epod.eink.system.NetworkMonitor
import com.epod.reader.engine.EpubParser
import com.epod.reader.engine.ParsedDocument
import com.epod.reader.engine.XRayBlockChunk
import com.epod.reader.engine.XRayBookIndexStatus
import com.epod.reader.engine.XRayChunker
import com.epod.reader.engine.XRayEntityCard
import com.epod.reader.engine.XRayIndexingEstimate
import com.epod.reader.engine.XRayLocalSearch
import com.epod.reader.engine.XRayMentionExcerpt
import com.epod.reader.engine.XRayRecapSnapshot
import com.epod.reader.engine.XRaySessionRecapRange
import java.io.File
import java.io.FileNotFoundException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.roundToInt
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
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

data class XRayBookQueryBundle(
    val recapSnapshot: XRayRecapSnapshot,
    val visibleEntities: List<XRayEntityCard>,
)

/**
 * Coordinates causal 1 -> N book X-Ray indexing (via [XRayBookIndexer]), per-docId serialization,
 * resumable Room checkpoints, spoiler-safe offline queries, on-demand online refinement, and
 * epoch-guarded lifecycle cleanup.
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
    private val bulkClearMutex = Mutex()
    private val clearEpoch = AtomicLong(0L)

    private val indexer = XRayBookIndexer(
        documentDao = documentDao,
        xrayDao = xrayDao,
        credentialStore = credentialStore,
        preferences = preferences,
        llmClient = llmClient,
        networkMonitor = networkMonitor,
        parseBookTextOnly = parseBookTextOnly,
        ioDispatcher = ioDispatcher,
        nowMs = nowMs,
        mutexFor = ::mutexFor,
        bulkClearMutex = bulkClearMutex,
        clearEpoch = clearEpoch,
        activeIndexingJobs = activeIndexingJobs,
    )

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
        thinkingLevel: XRayThinkingLevel = preferences.xrayThinkingLevelFlow.value,
    ): Result<String> = runOnlineLlmCall(
        apiKeyOverride = apiKey,
        modelIdOverride = modelId,
        fallbackErrorMessage = "Connection failed",
    ) { resolvedKey, resolvedModel ->
        val effectiveThinking = XRayModelCatalog.effectiveThinkingLevel(resolvedModel, thinkingLevel)
        llmClient.testConnection(
            apiKey = resolvedKey,
            modelId = resolvedModel,
            thinkingLevel = effectiveThinking,
        )
    }

    suspend fun listAvailableModels(
        apiKey: String = credentialStore.getGeminiApiKey().orEmpty(),
    ): Result<List<XRayAvailableModel>> = runOnlineLlmCall(
        apiKeyOverride = apiKey,
        modelIdOverride = XRayModelCatalog.DEFAULT_MODEL_ID,
        fallbackErrorMessage = "Failed to load models",
    ) { resolvedKey, _ ->
        llmClient.listModels(apiKey = resolvedKey)
    }

    suspend fun estimateIndexing(parsedDoc: ParsedDocument): XRayIndexingEstimate =
        withContext(ioDispatcher) {
            XRayChunker.estimate(parsedDoc)
        }

    suspend fun enqueueBookIndex(
        docId: String,
        allowCellular: Boolean,
        forceReindex: Boolean = false,
        scheduleJob: Boolean = true,
        currentContentHash: String? = null,
        targetBlocks: Int? = null,
        rollingFromCharOffset: Int? = null,
    ): XRayEnqueueResult = withContext(ioDispatcher) {
        val cleanId = docId.trim()
        if (cleanId.isEmpty()) return@withContext XRayEnqueueResult.BookNotFound
        if (!credentialStore.hasGeminiApiKey()) return@withContext XRayEnqueueResult.MissingApiKey

        val startEpoch = clearEpoch.get()
        if (forceReindex) {
            cancelAndJoinBookJob(cleanId)
        }

        // Resolve rolling window target OUTSIDE mutexes if EPUB parsing is needed
        val requestedTargetBlocks: Int? = if (targetBlocks != null) {
            targetBlocks.coerceAtLeast(1)
        } else if (rollingFromCharOffset != null) {
            resolveRollingTargetBlocksOutsideLocks(
                docId = cleanId,
                rollingFromCharOffset = rollingFromCharOffset,
                forceReindex = forceReindex,
                currentContentHash = currentContentHash,
            )
        } else {
            null
        }

        val result = mutexFor(cleanId).withLock {
            bulkClearMutex.withLock {
                if (clearEpoch.get() != startEpoch) {
                    return@withLock XRayEnqueueResult.BookNotFound
                }
                val doc = documentDao.getById(cleanId)
                if (doc == null || !doc.isBook) {
                    return@withLock XRayEnqueueResult.BookNotFound
                }
                val modelId = XRayModelCatalog.resolveOrDefault(preferences.xrayModelIdFlow.value)
                val existing = xrayDao.getBookState(cleanId)
                val isStaleOrMismatched = existing != null && (
                    existing.resolvedStatus == XRayBookIndexStatus.STALE ||
                        (
                            currentContentHash != null &&
                                existing.contentHash.isNotEmpty() &&
                                existing.contentHash != currentContentHash
                            )
                    )
                val shouldReset = forceReindex || isStaleOrMismatched
                val now = nowMs()

                val nextState = if (existing != null && !shouldReset) {
                    val normalizedRequested = XRayBookIndexer.normalizeTargetBlocks(
                        targetBlocks = requestedTargetBlocks,
                        totalBlocks = existing.totalBlocks,
                    )
                    // Never shrink an existing full-book target (null) or higher rolling window ceiling
                    val mergedTarget: Int? = when {
                        existing.targetBlocks == null || normalizedRequested == null -> null
                        else -> XRayBookIndexer.normalizeTargetBlocks(
                            targetBlocks = maxOf(existing.targetBlocks, normalizedRequested),
                            totalBlocks = existing.totalBlocks,
                        )
                    }
                    if (existing.resolvedStatus == XRayBookIndexStatus.READY) {
                        val isFullBookReady = existing.totalBlocks > 0 && existing.completedBlocks >= existing.totalBlocks
                        val needsExpansion = !isFullBookReady &&
                            (mergedTarget == null || mergedTarget > existing.completedBlocks)
                        if (!needsExpansion) {
                            return@withLock XRayEnqueueResult.AlreadyReady(existing)
                        }
                    }
                    val preservedStatus = if (existing.resolvedStatus == XRayBookIndexStatus.INDEXING) {
                        XRayBookIndexStatus.INDEXING.name
                    } else {
                        XRayBookIndexStatus.QUEUED.name
                    }
                    existing.copy(
                        modelId = modelId,
                        status = preservedStatus,
                        lastError = null,
                        updatedAtMs = now,
                        requestedOnCellular = existing.requestedOnCellular || allowCellular,
                        targetBlocks = mergedTarget,
                    ).also {
                        xrayDao.updateBookQueueState(
                            docId = cleanId,
                            status = it.status,
                            modelId = it.modelId,
                            requestedOnCellular = it.requestedOnCellular,
                            targetBlocks = it.targetBlocks,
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
                        targetBlocks = requestedTargetBlocks,
                    )
                    if (existing != null) {
                        xrayDao.deleteBookXRay(cleanId)
                    }
                    xrayDao.upsertBookState(fresh)
                    fresh
                }
                XRayEnqueueResult.Queued(nextState)
            }
        }

        if (scheduleJob && result is XRayEnqueueResult.Queued && clearEpoch.get() == startEpoch) {
            reconcileSchedule()
        }
        result
    }

    private suspend fun resolveRollingTargetBlocksOutsideLocks(
        docId: String,
        rollingFromCharOffset: Int,
        forceReindex: Boolean,
        currentContentHash: String?,
    ): Int? {
        val explicitOffset = rollingFromCharOffset.coerceAtLeast(0)
        var cachedDoc: ReaderDocumentEntity? = null
        var docLoaded = false
        suspend fun loadDoc(): ReaderDocumentEntity? {
            if (!docLoaded) {
                cachedDoc = documentDao.getById(docId)
                docLoaded = true
            }
            return cachedDoc
        }
        val savedProgress = if (explicitOffset <= 0) {
            loadDoc()?.readingProgress?.coerceIn(0f, 1f) ?: 0f
        } else {
            0f
        }
        if (!forceReindex) {
            val existing = xrayDao.getBookState(docId)
            val hashMatches = existing != null &&
                existing.resolvedStatus != XRayBookIndexStatus.STALE &&
                (currentContentHash == null || existing.contentHash.isEmpty() || existing.contentHash == currentContentHash)
            if (hashMatches) {
                val existingBlocks = xrayDao.getBlocks(docId)
                if (existingBlocks.isNotEmpty()) {
                    val safeOffset = if (explicitOffset > 0) {
                        explicitOffset
                    } else if (savedProgress > 0f) {
                        val totalEnd = existingBlocks.last().endCharOffset.coerceAtLeast(0)
                        (totalEnd * savedProgress).roundToInt()
                    } else {
                        0
                    }
                    val curBlockIdx = resolveCurrentBlockIndex(existingBlocks, safeOffset)
                    val rawTarget = curBlockIdx + ROLLING_WINDOW_AHEAD_BLOCKS
                    return if (rawTarget >= existingBlocks.size) null else rawTarget
                }
            }
        }
        if (explicitOffset <= 0 && savedProgress <= 0f) {
            return ROLLING_WINDOW_AHEAD_BLOCKS
        }
        val doc = loadDoc()
        if (doc == null || !doc.isBook) {
            return ROLLING_WINDOW_AHEAD_BLOCKS
        }
        val parsed = try {
            parseBookTextOnly(doc)
        } catch (ce: CancellationException) {
            throw ce
        } catch (_: Throwable) {
            null
        } ?: return ROLLING_WINDOW_AHEAD_BLOCKS
        val chunked = XRayChunker.chunk(parsed)
        if (chunked.chunks.isEmpty()) return ROLLING_WINDOW_AHEAD_BLOCKS
        val safeOffset = if (explicitOffset > 0) {
            explicitOffset
        } else {
            (parsed.totalChars.coerceAtLeast(0) * savedProgress).roundToInt()
        }
        val curBlockIdx = resolveCurrentChunkIndex(chunked.chunks, safeOffset)
        val rawTarget = curBlockIdx + ROLLING_WINDOW_AHEAD_BLOCKS
        return if (rawTarget >= chunked.chunks.size) null else rawTarget
    }

    /**
     * Extends an active partial rolling-window X-Ray index when the reader advances within
     * [ROLLING_WINDOW_TOPUP_THRESHOLD] blocks of `completedBlocks`.
     */
    suspend fun maybeTopUpRollingWindow(
        docId: String,
        currentCharOffset: Int,
        allowCellular: Boolean = false,
        requireAutoIndexPref: Boolean = true,
    ): Boolean = withContext(ioDispatcher) {
        val startEpoch = clearEpoch.get()
        val cleanId = docId.trim()
        if (cleanId.isEmpty()) return@withContext false
        if (requireAutoIndexPref && !preferences.xrayAutoIndexOnWifiFlow.value) {
            return@withContext false
        }
        if (!credentialStore.hasGeminiApiKey()) return@withContext false

        val net = networkMonitor.networkStateFlow.value
        if (!net.isConnected) return@withContext false
        if (!allowCellular && !net.isUnmeteredWifi) return@withContext false

        val queued = mutexFor(cleanId).withLock {
            bulkClearMutex.withLock {
                if (clearEpoch.get() != startEpoch) return@withLock false
                val doc = documentDao.getById(cleanId) ?: return@withLock false
                if (!doc.isBook || !doc.isDownloaded) return@withLock false

                val existing = xrayDao.getBookState(cleanId) ?: return@withLock false
                if (existing.resolvedStatus != XRayBookIndexStatus.READY) return@withLock false
                if (existing.targetBlocks == null) return@withLock false
                if (existing.totalBlocks <= 0 || existing.completedBlocks >= existing.totalBlocks) {
                    return@withLock false
                }

                val blocks = xrayDao.getBlocks(cleanId)
                if (blocks.isEmpty()) return@withLock false
                val currentBlockIndex = resolveCurrentBlockIndex(blocks, currentCharOffset)
                if (currentBlockIndex + ROLLING_WINDOW_TOPUP_THRESHOLD < existing.completedBlocks) {
                    return@withLock false
                }

                val desiredTarget = minOf(existing.totalBlocks, currentBlockIndex + ROLLING_WINDOW_AHEAD_BLOCKS)
                if (desiredTarget <= existing.completedBlocks) return@withLock false
                val nextTarget = XRayBookIndexer.normalizeTargetBlocks(
                    targetBlocks = maxOf(existing.targetBlocks, desiredTarget),
                    totalBlocks = existing.totalBlocks,
                )
                if (nextTarget != null && nextTarget <= existing.completedBlocks) {
                    return@withLock false
                }

                val modelId = XRayModelCatalog.resolveOrDefault(preferences.xrayModelIdFlow.value)
                xrayDao.updateBookQueueState(
                    docId = cleanId,
                    status = XRayBookIndexStatus.QUEUED.name,
                    modelId = modelId,
                    requestedOnCellular = allowCellular,
                    targetBlocks = nextTarget,
                    lastError = null,
                    updatedAtMs = nowMs(),
                )
                true
            }
        }

        if (queued && clearEpoch.get() == startEpoch) {
            reconcileSchedule()
        }
        queued
    }

    /**
     * Opt-in Wi-Fi auto-index trigger once user is actively reading a downloaded book
     * (`activeSessionElapsedMs >= 2m` or `sessionProgressDelta >= 1%`), using an 8-block rolling
     * window for unindexed books and seamlessly topping up partially-indexed rolling windows when
     * the reader advances within 3 blocks of `completedBlocks`.
     */
    suspend fun maybeTriggerAutoIndex(
        docId: String,
        activeSessionElapsedMs: Long,
        sessionProgressDelta: Float,
        currentCharOffset: Int = 0,
    ): Boolean = withContext(ioDispatcher) {
        if (!preferences.xrayAutoIndexOnWifiFlow.value) {
            return@withContext false
        }
        if (!credentialStore.hasGeminiApiKey()) return@withContext false

        val cleanId = docId.trim()
        if (cleanId.isEmpty()) return@withContext false
        val doc = documentDao.getById(cleanId) ?: return@withContext false
        if (!doc.isBook || !doc.isDownloaded) return@withContext false

        val existing = xrayDao.getBookState(cleanId)
        if (existing != null && existing.resolvedStatus == XRayBookIndexStatus.READY) {
            if (existing.targetBlocks != null && existing.completedBlocks < existing.totalBlocks) {
                return@withContext maybeTopUpRollingWindow(
                    docId = cleanId,
                    currentCharOffset = currentCharOffset,
                    allowCellular = false,
                    requireAutoIndexPref = true,
                )
            }
            return@withContext false
        }

        val metEngagementThreshold = activeSessionElapsedMs >= AUTO_INDEX_MIN_SESSION_MS ||
            sessionProgressDelta >= AUTO_INDEX_MIN_PROGRESS_DELTA
        if (!metEngagementThreshold) return@withContext false

        val net = networkMonitor.networkStateFlow.value
        if (!net.isConnected || !net.isUnmeteredWifi) return@withContext false

        if (existing != null && existing.resolvedStatus != XRayBookIndexStatus.NOT_INDEXED) {
            return@withContext false
        }
        enqueueBookIndex(
            docId = cleanId,
            allowCellular = false,
            forceReindex = false,
            scheduleJob = true,
            rollingFromCharOffset = currentCharOffset,
        ) is XRayEnqueueResult.Queued
    }

    suspend fun pauseIndexing(docId: String) = withContext(ioDispatcher) {
        val cleanId = docId.trim()
        if (cleanId.isEmpty()) return@withContext
        cancelAndJoinBookJob(cleanId)
        mutexFor(cleanId).withLock {
            bulkClearMutex.withLock {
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
        }
        reconcileSchedule()
    }

    /**
     * Cancels and joins all active indexing jobs, force-cancels the background scheduler, and
     * transitions any `QUEUED`/`INDEXING` books to `PAUSED` when the user clears their API key.
     */
    suspend fun cancelForApiKeyCleared() = withContext(ioDispatcher) {
        cancelAndJoinAllIndexingJobs()
        bulkClearMutex.withLock {
            scheduler.cancel(force = true)
            val pending = xrayDao.getPendingBookStates()
            val now = nowMs()
            val msg = XRayError.MissingApiKey().message
            for (state in pending) {
                xrayDao.updateBookStatus(
                    docId = state.docId,
                    status = XRayBookIndexStatus.PAUSED.name,
                    lastError = msg,
                    updatedAtMs = now,
                )
            }
        }
        cancelAndJoinAllIndexingJobs()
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
    ): XRayBatchRunOutcome = indexer.processPendingBooks(
        deadlineEpochMs = deadlineEpochMs,
        isUnmeteredNetwork = isUnmeteredNetwork,
        isConnected = isConnected,
    )

    internal suspend fun indexBook(
        docId: String,
        deadlineEpochMs: Long? = null,
        isUnmeteredNetwork: () -> Boolean = { networkMonitor.networkStateFlow.value.let { it.isConnected && it.isUnmeteredWifi } },
        isConnected: () -> Boolean = { networkMonitor.isOnline },
    ): XRayBookIndexer.BookIndexOutcome = indexer.indexBook(
        docId = docId,
        deadlineEpochMs = deadlineEpochMs,
        isUnmeteredNetwork = isUnmeteredNetwork,
        isConnected = isConnected,
    )

    // ---- Offline Query APIs ----

    /**
     * Fetches the book's X-Ray recap snapshot and visible spoiler-safe entities in a single DB
     * pass, avoiding duplicate `bookState`/`blocks` queries on UI refresh.
     */
    suspend fun getBookXRayBundle(
        docId: String,
        leftPageStartCharOffset: Int,
        totalDocChars: Int,
        isFinishedBook: Boolean,
        currentContentHash: String? = null,
    ): XRayBookQueryBundle = withContext(ioDispatcher) {
        val state = xrayDao.getBookState(docId)
        val blocks = xrayDao.getBlocks(docId).map { it.toSummary() }
        val latestSession = sessionHistoryDao.getLatestForDoc(docId)
        val snapshot = XRayLocalSearch.buildRecapSnapshot(
            docId = docId,
            bookState = state?.toRecord(),
            blocks = blocks,
            latestSession = latestSession?.toXRayRecord(),
            leftPageStartCharOffset = leftPageStartCharOffset,
            totalDocChars = totalDocChars,
            isFinishedBook = isFinishedBook,
            currentContentHash = currentContentHash,
        )
        val visibleEntities = if (state == null || snapshot.isStale || snapshot.effectiveCutoff <= 0) {
            emptyList()
        } else {
            val entities = xrayDao.getEntitiesUpTo(docId, snapshot.effectiveCutoff).map { it.toRecord() }
            val aliases = xrayDao.getAliasesUpTo(docId, snapshot.effectiveCutoff).map { it.toRecord() }
            val deltas = xrayDao.getDeltasUpTo(docId, snapshot.effectiveCutoff).map { it.toRecord() }
            val merges = xrayDao.getAliasMergesUpTo(docId, snapshot.effectiveCutoff).map { it.toRecord() }
            XRayLocalSearch.resolveVisibleEntities(
                entities = entities,
                aliases = aliases,
                deltas = deltas,
                aliasMerges = merges,
                blocksByIndex = blocks.associateBy { it.blockIndex },
                effectiveCutoff = snapshot.effectiveCutoff,
            )
        }
        XRayBookQueryBundle(
            recapSnapshot = snapshot,
            visibleEntities = visibleEntities,
        )
    }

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
            bookState = state?.toRecord(),
            blocks = blocks,
            latestSession = latestSession?.toXRayRecord(),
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

        val entities = xrayDao.getEntitiesUpTo(docId, effectiveCutoff).map { it.toRecord() }
        val aliases = xrayDao.getAliasesUpTo(docId, effectiveCutoff).map { it.toRecord() }
        val deltas = xrayDao.getDeltasUpTo(docId, effectiveCutoff).map { it.toRecord() }
        val merges = xrayDao.getAliasMergesUpTo(docId, effectiveCutoff).map { it.toRecord() }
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
            totalTrackedBookCount = states.size,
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
    ): Result<String> = runOnlineLlmCall(
        fallbackErrorMessage = "Recap refinement failed",
    ) { apiKey, modelId ->
        val excerpt = XRayLocalSearch.extractTextRange(
            parsedDoc = parsedDoc,
            startGlobalCharOffset = chapterStartCharOffset,
            endGlobalCharOffsetExclusive = currentCharOffset,
        )
        if (excerpt.isBlank()) {
            throw XRayError.MalformedResponse("No text read in current chapter yet")
        }
        val effectiveThinking = XRayModelCatalog.effectiveThinkingLevel(
            modelId = modelId,
            preferred = preferences.xrayThinkingLevelFlow.value,
        )
        llmClient.refineRecap(
            apiKey = apiKey,
            modelId = modelId,
            bookTitle = doc.title,
            bookAuthor = doc.author.takeIf { it.isNotBlank() },
            priorStorySoFar = priorStorySoFar,
            excerptLabel = chapterTitle?.takeIf { it.isNotBlank() } ?: "Current chapter so far",
            excerptText = excerpt,
            thinkingLevel = effectiveThinking,
        )
    }

    suspend fun refineExactSessionRecap(
        doc: ReaderDocumentEntity,
        parsedDoc: ParsedDocument,
        session: XRaySessionRecapRange,
        currentCharOffset: Int,
        priorStorySoFar: String?,
    ): Result<String> = runOnlineLlmCall(
        fallbackErrorMessage = "Session refinement failed",
    ) { apiKey, modelId ->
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
            throw XRayError.MalformedResponse("No readable excerpt for last session")
        }
        val effectiveThinking = XRayModelCatalog.effectiveThinkingLevel(
            modelId = modelId,
            preferred = preferences.xrayThinkingLevelFlow.value,
        )
        llmClient.refineRecap(
            apiKey = apiKey,
            modelId = modelId,
            bookTitle = doc.title,
            bookAuthor = doc.author.takeIf { it.isNotBlank() },
            priorStorySoFar = priorStorySoFar,
            excerptLabel = "Last reading session",
            excerptText = excerpt,
            thinkingLevel = effectiveThinking,
        )
    }

    suspend fun explainTermOnline(
        doc: ReaderDocumentEntity,
        parsedDoc: ParsedDocument,
        term: String,
        anchorGlobalCharOffset: Int,
        precomputedExcerpts: List<XRayMentionExcerpt>? = null,
    ): Result<String> = runOnlineLlmCall(
        fallbackErrorMessage = "Explanation failed",
    ) { apiKey, modelId ->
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

        val effectiveThinking = XRayModelCatalog.effectiveThinkingLevel(
            modelId = modelId,
            preferred = preferences.xrayThinkingLevelFlow.value,
        )
        llmClient.explainFromExcerpts(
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
            thinkingLevel = effectiveThinking,
        )
    }

    private suspend fun <T> runOnlineLlmCall(
        apiKeyOverride: String? = null,
        modelIdOverride: String? = null,
        fallbackErrorMessage: String,
        block: suspend (apiKey: String, modelId: String) -> T,
    ): Result<T> = withContext(ioDispatcher) {
        val apiKey = apiKeyOverride ?: credentialStore.getGeminiApiKey()
        if (apiKey == null) {
            return@withContext Result.failure(XRayError.MissingApiKey())
        }
        if (apiKeyOverride == null && apiKey.isBlank()) {
            return@withContext Result.failure(XRayError.MissingApiKey())
        }
        val modelId = modelIdOverride ?: XRayModelCatalog.resolveOrDefault(preferences.xrayModelIdFlow.value)
        try {
            Result.success(block(apiKey, modelId))
        } catch (err: CancellationException) {
            throw err
        } catch (err: XRayError) {
            Result.failure(redactXRayError(err, apiKey))
        } catch (err: Throwable) {
            Result.failure(
                XRayError.Network(
                    redactApiKey(err.message ?: fallbackErrorMessage, apiKey),
                ),
            )
        }
    }

    private fun redactXRayError(err: XRayError, apiKey: String?): XRayError {
        val safeMsg = redactApiKey(err.message, apiKey)
        if (err !is XRayError.ContentFiltered && err.message == safeMsg && err.cause == null) {
            return err
        }
        return when (err) {
            is XRayError.MissingApiKey -> XRayError.MissingApiKey(safeMsg)
            is XRayError.InvalidModelId -> XRayError.InvalidModelId(safeMsg)
            is XRayError.Unauthorized -> XRayError.Unauthorized(err.statusCode, safeMsg)
            is XRayError.RateLimited -> XRayError.RateLimited(err.retryAfterMs, safeMsg)
            is XRayError.ContentFiltered -> XRayError.ContentFiltered(
                reason = redactApiKey(err.reason, apiKey, maxLength = 64),
                message = safeMsg,
            )
            is XRayError.ResponseTruncated -> XRayError.ResponseTruncated(safeMsg)
            is XRayError.MalformedResponse -> XRayError.MalformedResponse(safeMsg)
            is XRayError.Network -> XRayError.Network(safeMsg)
            is XRayError.TransientServer -> XRayError.TransientServer(err.statusCode, safeMsg)
            is XRayError.PermanentProtocol -> XRayError.PermanentProtocol(err.statusCode, safeMsg)
        }
    }

    // ---- Session History & Lifecycle Cleanup APIs ----

    /**
     * Persists a completed book reading session into `reading_session_history` strictly under the
     * bulk-clear / Books-disconnect barrier, skipping insert if the book has already been purged.
     */
    suspend fun persistCompletedBookSessionIfPresent(session: CompletedBookSession): Long? =
        withContext(ioDispatcher) {
            bulkClearMutex.withLock {
                val doc = documentDao.getById(session.docId)
                if (doc == null || !doc.isBook) return@withLock null
                persistCompletedBookSessionHistory(sessionHistoryDao, session)
            }
        }

    suspend fun clearBookXRay(docId: String) = withContext(ioDispatcher) {
        val cleanId = docId.trim()
        if (cleanId.isEmpty()) return@withContext
        cancelAndJoinBookJob(cleanId)
        mutexFor(cleanId).withLock {
            bulkClearMutex.withLock {
                xrayDao.deleteBookXRay(cleanId)
            }
        }
        reconcileSchedule()
    }

    suspend fun clearAllXRayData() = withContext(ioDispatcher) {
        clearEpoch.incrementAndGet()
        cancelAndJoinAllIndexingJobs()
        bulkClearMutex.withLock {
            clearEpoch.incrementAndGet()
            scheduler.cancel(force = true)
            xrayDao.clearAllXRay()
        }
        cancelAndJoinAllIndexingJobs()
    }

    /**
     * Cancels active indexing and purges X-Ray + session history for a remotely deleted book.
     */
    suspend fun cancelAndClearDoc(docId: String) = withContext(ioDispatcher) {
        val cleanId = docId.trim()
        if (cleanId.isEmpty()) return@withContext
        cancelAndJoinBookJob(cleanId)
        mutexFor(cleanId).withLock {
            bulkClearMutex.withLock {
                xrayDao.deleteBookXRay(cleanId)
                sessionHistoryDao.deleteByDocId(cleanId)
            }
        }
        reconcileSchedule()
    }

    /**
     * Cancels Job 4103 and wipes all book X-Ray rows and reading session history when the Books tab
     * is disconnected. Preserves the user's BYOK Gemini API key in [XRayCredentialStore].
     */
    suspend fun cancelAndClearForBooksDisconnect() = withContext(ioDispatcher) {
        clearEpoch.incrementAndGet()
        cancelAndJoinAllIndexingJobs()
        bulkClearMutex.withLock {
            clearEpoch.incrementAndGet()
            scheduler.cancel(force = true)
            xrayDao.clearAllXRay()
            sessionHistoryDao.clearAll()
        }
        cancelAndJoinAllIndexingJobs()
    }

    /**
     * Prunes any X-Ray or session history rows referencing books no longer present in [validBookIds].
     */
    suspend fun pruneOrphanedBooks(validBookIds: Set<String>) = withContext(ioDispatcher) {
        val xrayDocIds = xrayDao.getAllBookStateDocIds()
        val orphanXRayIds = xrayDocIds.filter { it !in validBookIds }
        for (docId in orphanXRayIds) {
            cancelAndJoinBookJob(docId)
            mutexFor(docId).withLock {
                bulkClearMutex.withLock {
                    xrayDao.deleteBookXRay(docId)
                }
            }
        }
        val sessionDocIds = sessionHistoryDao.getDistinctDocIds()
        val orphanSessionIds = sessionDocIds.filter { it !in validBookIds }
        if (orphanSessionIds.isNotEmpty()) {
            bulkClearMutex.withLock {
                sessionHistoryDao.deleteByDocIds(orphanSessionIds)
            }
        }
        if (orphanXRayIds.isNotEmpty()) {
            reconcileSchedule()
        }
    }

    private suspend fun cancelAndJoinBookJob(docId: String) {
        val job = activeIndexingJobs.remove(docId) ?: return
        job.cancel()
        job.join()
    }

    private suspend fun cancelAndJoinAllIndexingJobs() {
        while (true) {
            val entries = activeIndexingJobs.entries.toList()
            if (entries.isEmpty()) break
            for ((id, job) in entries) {
                activeIndexingJobs.remove(id, job)
                job.cancel()
            }
            for ((_, job) in entries) {
                job.join()
            }
        }
    }

    companion object {
        const val AUTO_INDEX_MIN_SESSION_MS = 2 * 60_000L
        const val AUTO_INDEX_MIN_PROGRESS_DELTA = 0.01f
        const val ROLLING_WINDOW_AHEAD_BLOCKS = XRayBookIndexer.ROLLING_WINDOW_AHEAD_BLOCKS
        const val ROLLING_WINDOW_TOPUP_THRESHOLD = XRayBookIndexer.ROLLING_WINDOW_TOPUP_THRESHOLD
        const val STORY_SO_FAR_ROLLUP_INTERVAL = XRayBookIndexer.STORY_SO_FAR_ROLLUP_INTERVAL
        const val ERROR_REDOWNLOAD_TO_RESUME = "Re-download book to resume"

        internal fun resolveCurrentBlockIndex(
            blocks: List<XRayBlockEntity>,
            charOffset: Int,
        ): Int {
            if (blocks.isEmpty()) return 0
            val safeOffset = charOffset.coerceAtLeast(0)
            blocks.firstOrNull { safeOffset in it.startCharOffset until it.endCharOffset }?.let {
                return it.blockIndex
            }
            val passedCount = blocks.count { it.endCharOffset <= safeOffset }
            return passedCount.coerceIn(0, blocks.lastIndex)
        }

        internal fun resolveCurrentChunkIndex(
            chunks: List<XRayBlockChunk>,
            charOffset: Int,
        ): Int {
            if (chunks.isEmpty()) return 0
            val safeOffset = charOffset.coerceAtLeast(0)
            chunks.firstOrNull { safeOffset in it.startCharOffset until it.endCharOffset }?.let {
                return it.blockIndex
            }
            val passedCount = chunks.count { it.endCharOffset <= safeOffset }
            return passedCount.coerceIn(0, chunks.lastIndex)
        }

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
        ): List<String> = XRayBookIndexer.buildPriorBlockSummaryContext(completedBlocks)

        internal fun validateNewAliasMerges(
            knownEntityIds: Set<String>,
            existingMerges: List<XRayAliasMergeRow>,
            proposedMerges: List<XRayLlmAliasMerge>,
            docId: String,
            blockIndex: Int,
        ): List<XRayAliasMergeRow> = XRayBookIndexer.validateNewAliasMerges(
            knownEntityIds = knownEntityIds,
            existingMerges = existingMerges,
            proposedMerges = proposedMerges,
            docId = docId,
            blockIndex = blockIndex,
        )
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
