package com.epod.reader.ui.xray

import com.epod.eink.system.NetworkMonitor
import com.epod.reader.data.prefs.AppPreferences
import com.epod.reader.data.xray.XRayEnqueueResult
import com.epod.reader.data.xray.XRayIndexRepository
import com.epod.reader.engine.model.PageSlice
import com.epod.reader.engine.xray.PageWordHit
import com.epod.reader.engine.model.ParsedDocument
import com.epod.reader.engine.xray.XRayBookIndexStatus
import com.epod.reader.engine.xray.XRayChunker
import com.epod.reader.engine.xray.XRayEntityCard
import com.epod.reader.engine.xray.XRayEntityCategory
import com.epod.reader.engine.xray.XRayIndexingEstimate
import com.epod.reader.engine.xray.XRayLocalSearch
import com.epod.reader.ui.screens.resolveStatusStripPageIndex
import java.lang.ref.WeakReference
import java.util.Collections
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import com.epod.reader.ui.state.AppRoute
import com.epod.reader.ui.state.ReaderUiState
import com.epod.reader.ui.state.WordLookupSheetState
import com.epod.reader.ui.state.XRayTab
import com.epod.reader.ui.state.XRayUiState

/**
 * Manages book-level AI X-Ray viewer state, offline Recap & Index queries, online chapter
 * refinement, long-press word lookup, and opt-in Wi-Fi auto-indexing.
 */
internal class XRayReaderController(
    private val scope: CoroutineScope,
    private val preferences: AppPreferences,
    private val networkMonitor: NetworkMonitor?,
    private val repositoryProvider: (() -> XRayIndexRepository?)? = null,
    private val currentState: () -> ReaderUiState,
    private val updateState: ((ReaderUiState) -> ReaderUiState) -> Unit,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val defaultDispatcher: CoroutineDispatcher = Dispatchers.Default,
    private val onBookVisibilityChanged: () -> Unit = {},
    private val showReaderToast: (String) -> Unit = {},
    private val showHomeToast: (String) -> Unit = {},
) {
    private var refreshJob: Job? = null
    private var refineChapterJob: Job? = null
    private var wordLookupJob: Job? = null
    private var explainWordJob: Job? = null
    private var autoIndexJob: Job? = null
    private var rollingTopUpJob: Job? = null

    private val contentHashLock = Any()
    private var cachedContentHashDoc: WeakReference<ParsedDocument>? = null
    private var cachedContentHash: String? = null

    private val estimateLock = Any()
    private var cachedEstimateKey: Pair<String, Int>? = null
    private var cachedEstimate: XRayIndexingEstimate? = null

    private data class RollingTopUpAttempt(
        val completedBlocks: Int,
        val charOffset: Int,
        val triggered: Boolean,
    )

    private val autoIndexAttemptedDocIds: MutableSet<String> =
        Collections.synchronizedSet(HashSet())
    private val rollingTopUpAttempts: MutableMap<String, RollingTopUpAttempt> =
        ConcurrentHashMap()

    fun observeBookStates(observerScope: CoroutineScope) {
        observerScope.launch {
            val repo = withContext(ioDispatcher) { repositoryProvider?.invoke() }
            repo?.observeAllBookStates()?.collect { states ->
                val byId = states.associateBy { it.docId }
                val prevById = currentState().xrayState.bookStatesByDocId
                if (byId != prevById) {
                    updateState { cur ->
                        cur.copy(xrayState = cur.xrayState.copy(bookStatesByDocId = byId))
                    }
                }
                val route = currentState().route
                if (route is AppRoute.XRay && byId[route.docId] != prevById[route.docId]) {
                    refreshActiveXRayData(route.docId)
                }
            }
        }
    }

    fun resetAutoIndexTracking() {
        autoIndexAttemptedDocIds.clear()
        rollingTopUpAttempts.clear()
    }

    fun cancelForApiKeyCleared() {
        refineChapterJob?.cancel()
        explainWordJob?.cancel()
        autoIndexJob?.cancel()
        rollingTopUpJob?.cancel()
    }

    fun cancelAutoIndexAndClearCaches() {
        autoIndexJob?.cancel()
        rollingTopUpJob?.cancel()
        resetAutoIndexTracking()
        clearCachedHashesAndEstimates()
    }

    fun cancelActiveBookJobs() {
        refreshJob?.cancel()
        rollingTopUpJob?.cancel()
        refineChapterJob?.cancel()
        wordLookupJob?.cancel()
        explainWordJob?.cancel()
    }

    fun openXRay(docId: String) {
        val doc = currentState().activeDoc
        if (doc == null || doc.id != docId || !doc.isBook) return
        val charOffset = resolveLeftStartCharOffset(currentState())
        updateState { cur ->
            cur.clearReaderOverlays(showOverlay = false, showFormattingSheet = false).copy(
                route = AppRoute.XRay(docId),
                xrayState = cur.xrayState.copy(
                    activeTab = XRayTab.CHAPTERS,
                    isOnline = isNetworkOnline(),
                    isUnmeteredWifi = isNetworkUnmeteredWifi(),
                    recapPage = 0,
                    indexPage = 0,
                    selectedRecentBlockIndex = null,
                    entitySearchQuery = "",
                    selectedEntityCard = null,
                    cellularConfirmDocId = null,
                    cellularConfirmIsFullBook = false,
                    currentChapterRefineError = null,
                ),
            )
        }
        onBookVisibilityChanged()
        refreshActiveXRayData(docId)

        val bookState = currentState().xrayState.bookStatesByDocId[docId]
        val net = networkMonitor?.networkStateFlow?.value
        val canTopUpNetwork = net == null || (net.isConnected && (net.isUnmeteredWifi || bookState?.requestedOnCellular == true))
        rollingTopUpJob?.cancel()
        if (bookState != null &&
            bookState.resolvedStatus == XRayBookIndexStatus.READY &&
            bookState.targetBlocks != null &&
            bookState.completedBlocks < bookState.totalBlocks &&
            canTopUpNetwork
        ) {
            rollingTopUpJob = scope.launch {
                val repo = withContext(ioDispatcher) { repositoryProvider?.invoke() } ?: return@launch
                repo.maybeTopUpRollingWindow(
                    docId = docId,
                    currentCharOffset = charOffset,
                    allowCellular = bookState.requestedOnCellular,
                    requireAutoIndexPref = false,
                )
            }
        }
    }

    fun refreshActiveXRayData(docId: String) {
        val state = currentState()
        if (state.activeDoc?.id != docId) return
        val parsed = state.parsedDocument
        val leftStartCharOffset = resolveLeftStartCharOffset(state)
        val totalChars = parsed?.totalChars ?: state.activeDoc.charCount
        val isFinishedBook = state.activeDoc.isDoneBook
        val pageText = extractCurrentSpreadText(state)

        refreshJob?.cancel()
        refreshJob = scope.launch {
            val repo = withContext(ioDispatcher) { repositoryProvider?.invoke() } ?: return@launch
            val currentContentHash = parsed?.let { getOrComputeContentHash(it) }
            val bundle = repo.getBookXRayBundle(
                docId = docId,
                leftPageStartCharOffset = leftStartCharOffset,
                totalDocChars = totalChars,
                isFinishedBook = isFinishedBook,
                currentContentHash = currentContentHash,
            )
            val recap = bundle.recapSnapshot
            val entities = bundle.visibleEntities
            val onPage = withContext(defaultDispatcher) {
                XRayLocalSearch.matchEntitiesOnPage(
                    pageText = pageText,
                    visibleEntities = entities,
                )
            }
            val estimate = if (parsed != null &&
                recap.status == XRayBookIndexStatus.NOT_INDEXED
            ) {
                getOrComputeEstimate(repo, docId, parsed)
            } else {
                null
            }
            updateState { cur ->
                if (cur.activeDoc?.id != docId) {
                    cur
                } else {
                    val recentBlocks = recap.recentBlocks
                    val prevSelected = cur.xrayState.selectedRecentBlockIndex
                    val clampedRecent = if (recentBlocks.isEmpty()) {
                        null
                    } else if (prevSelected != null && recentBlocks.any { it.blockIndex == prevSelected }) {
                        prevSelected
                    } else {
                        recentBlocks.last().blockIndex
                    }
                    val updatedCard = cur.xrayState.selectedEntityCard?.let { openCard ->
                        entities.firstOrNull { it.entityId == openCard.entityId }
                    }
                    cur.copy(
                        xrayState = cur.xrayState.copy(
                            recapSnapshot = recap,
                            visibleEntities = entities,
                            onThisPageEntities = onPage,
                            selectedRecentBlockIndex = clampedRecent,
                            selectedEntityCard = updatedCard,
                            indexingEstimate = estimate,
                        ),
                    )
                }
            }
        }
    }

    fun selectXRayTab(tab: XRayTab) {
        updateState { cur ->
            val switched = tab != cur.xrayState.activeTab
            cur.copy(
                xrayState = cur.xrayState.copy(
                    activeTab = tab,
                    recapPage = if (switched && tab != XRayTab.INDEX) 0 else cur.xrayState.recapPage,
                    indexPage = if (switched && tab == XRayTab.INDEX) 0 else cur.xrayState.indexPage,
                ),
            )
        }
    }

    fun stepRecentBlock(delta: Int) {
        updateState { cur ->
            val blocks = cur.xrayState.recapSnapshot?.recentBlocks.orEmpty()
            if (blocks.isEmpty()) return@updateState cur
            val currentIdx = cur.xrayState.selectedRecentBlockIndex?.let { sel ->
                blocks.indexOfFirst { it.blockIndex == sel }
            }?.takeIf { it >= 0 } ?: blocks.lastIndex
            val nextIdx = (currentIdx + delta).coerceIn(0, blocks.lastIndex)
            cur.copy(
                xrayState = cur.xrayState.copy(
                    selectedRecentBlockIndex = blocks[nextIdx].blockIndex,
                    recapPage = 0,
                ),
            )
        }
    }

    fun setRecapPage(page: Int) {
        updateState { cur ->
            val maxPage = (cur.xrayState.recapTotalPages - 1).coerceAtLeast(0)
            cur.copy(xrayState = cur.xrayState.copy(recapPage = page.coerceIn(0, maxPage)))
        }
    }

    fun setRecapTotalPages(totalPages: Int) {
        val safe = totalPages.coerceAtLeast(1)
        updateState { cur ->
            cur.copy(
                xrayState = cur.xrayState.copy(
                    recapTotalPages = safe,
                    recapPage = cur.xrayState.recapPage.coerceIn(0, safe - 1),
                ),
            )
        }
    }

    fun setEntitySearchQuery(query: String) {
        updateState { cur ->
            cur.copy(
                xrayState = cur.xrayState.copy(
                    entitySearchQuery = query,
                    indexPage = 0,
                ),
            )
        }
    }

    fun setIndexPage(page: Int) {
        updateState { cur ->
            val maxPage = (cur.xrayState.indexTotalPages - 1).coerceAtLeast(0)
            cur.copy(xrayState = cur.xrayState.copy(indexPage = page.coerceIn(0, maxPage)))
        }
    }

    fun setIndexTotalPages(totalPages: Int) {
        val safe = totalPages.coerceAtLeast(1)
        updateState { cur ->
            cur.copy(
                xrayState = cur.xrayState.copy(
                    indexTotalPages = safe,
                    indexPage = cur.xrayState.indexPage.coerceIn(0, safe - 1),
                ),
            )
        }
    }

    fun openEntityCard(card: XRayEntityCard) {
        updateState { cur ->
            cur.copy(xrayState = cur.xrayState.copy(selectedEntityCard = card))
        }
    }

    fun dismissEntityCard() {
        updateState { cur ->
            cur.copy(xrayState = cur.xrayState.copy(selectedEntityCard = null))
        }
    }

    fun prepareOrResumeXRay(
        docId: String,
        allowCellular: Boolean? = null,
    ) = enqueueXRayIndexing(
        docId = docId,
        allowCellular = allowCellular,
        isFullBook = false,
    )

    fun indexFullBook(
        docId: String,
        allowCellular: Boolean? = null,
    ) = enqueueXRayIndexing(
        docId = docId,
        allowCellular = allowCellular,
        isFullBook = true,
    )

    fun confirmCellular(
        docId: String,
        allowCellular: Boolean,
    ) {
        val isFullBook = currentState().xrayState.cellularConfirmDocId == docId &&
            currentState().xrayState.cellularConfirmIsFullBook
        if (isFullBook) {
            indexFullBook(docId, allowCellular = allowCellular)
        } else {
            prepareOrResumeXRay(docId, allowCellular = allowCellular)
        }
    }

    private fun enqueueXRayIndexing(
        docId: String,
        allowCellular: Boolean?,
        isFullBook: Boolean,
    ) {
        val state = currentState()
        val hasKey = state.xrayState.hasApiKey
        if (!hasKey) {
            val toast = "Add a Gemini API key in Settings \u2192 AI X-Ray"
            if (state.route is AppRoute.Home) showHomeToast(toast) else showReaderToast(toast)
            return
        }
        val bookState = state.xrayState.bookStatesByDocId[docId]
        val alreadyCellularApproved = bookState?.requestedOnCellular == true
        val net = networkMonitor?.networkStateFlow?.value
        if (allowCellular == null && !(isFullBook && alreadyCellularApproved) && net != null && !net.isUnmeteredWifi) {
            updateState { cur ->
                cur.copy(
                    xrayState = cur.xrayState.copy(
                        cellularConfirmDocId = docId,
                        cellularConfirmIsFullBook = isFullBook,
                    ),
                )
            }
            return
        }
        updateState { cur ->
            cur.copy(
                xrayState = cur.xrayState.copy(
                    cellularConfirmDocId = null,
                    cellularConfirmIsFullBook = false,
                ),
            )
        }
        val recapSnapshot = state.xrayState.recapSnapshot
        val forceReindex = (bookState?.resolvedStatus == XRayBookIndexStatus.STALE) ||
            (recapSnapshot?.let { it.docId == docId && it.isStale } == true)
        val activeParsed = state.parsedDocument?.takeIf { state.activeDoc?.id == docId }
        val useCellular = (allowCellular == true) || (isFullBook && allowCellular == null && alreadyCellularApproved)
        val rollingCharOffset = if (isFullBook) {
            null
        } else if (state.activeDoc?.id == docId) {
            resolveLeftStartCharOffset(state)
        } else {
            0
        }
        scope.launch {
            val repo = withContext(ioDispatcher) { repositoryProvider?.invoke() } ?: return@launch
            val currentContentHash = activeParsed?.let { getOrComputeContentHash(it) }
            when (
                repo.enqueueBookIndex(
                    docId = docId,
                    allowCellular = useCellular,
                    forceReindex = forceReindex,
                    scheduleJob = true,
                    currentContentHash = currentContentHash,
                    targetBlocks = null,
                    rollingFromCharOffset = rollingCharOffset,
                )
            ) {
                is XRayEnqueueResult.Queued -> {
                    val msg = when {
                        isFullBook && useCellular -> "Full book X-Ray indexing queued"
                        isFullBook -> "Full book X-Ray queued for Wi-Fi"
                        useCellular -> "X-Ray indexing queued"
                        else -> "X-Ray queued for Wi-Fi"
                    }
                    if (currentState().route is AppRoute.Home) showHomeToast(msg) else showReaderToast(msg)
                    if (currentState().route is AppRoute.XRay) {
                        refreshActiveXRayData(docId)
                    }
                }
                is XRayEnqueueResult.AlreadyReady -> {
                    if (currentState().route is AppRoute.XRay) {
                        refreshActiveXRayData(docId)
                    }
                }
                XRayEnqueueResult.MissingApiKey -> {
                    val msg = "Add a Gemini API key in Settings \u2192 AI X-Ray"
                    if (currentState().route is AppRoute.Home) showHomeToast(msg) else showReaderToast(msg)
                }
                XRayEnqueueResult.BookNotFound -> Unit
            }
        }
    }

    fun dismissCellularConfirm() {
        updateState { cur ->
            cur.copy(
                xrayState = cur.xrayState.copy(
                    cellularConfirmDocId = null,
                    cellularConfirmIsFullBook = false,
                ),
            )
        }
    }

    fun pauseXRayIndexing(docId: String) {
        rollingTopUpJob?.cancel()
        scope.launch {
            val repo = withContext(ioDispatcher) { repositoryProvider?.invoke() } ?: return@launch
            repo.pauseIndexing(docId)
            if (currentState().route is AppRoute.XRay) {
                refreshActiveXRayData(docId)
            }
        }
    }

    fun clearBookXRay(docId: String) {
        rollingTopUpJob?.cancel()
        scope.launch {
            val repo = withContext(ioDispatcher) { repositoryProvider?.invoke() } ?: return@launch
            repo.clearBookXRay(docId)
            autoIndexAttemptedDocIds.remove(docId)
            rollingTopUpAttempts.remove(docId)
            synchronized(estimateLock) {
                if (cachedEstimateKey?.first == docId) {
                    cachedEstimateKey = null
                    cachedEstimate = null
                }
            }
            updateState { cur ->
                cur.copy(
                    xrayState = cur.xrayState.withoutActiveBookTransientState(),
                )
            }
            if (currentState().route is AppRoute.XRay) {
                refreshActiveXRayData(docId)
            }
        }
    }

    fun refineCurrentChapterRecap() {
        val state = currentState()
        val doc = state.activeDoc ?: return
        val parsed = state.parsedDocument ?: return
        val recap = state.xrayState.recapSnapshot ?: return
        val anchorOffset = resolveLeftStartCharOffset(state)

        val currentToc = parsed.toc.lastOrNull { entry ->
            parsed.globalCharOffset(entry.blockIndex, entry.charOffset) <= anchorOffset
        }
        val tocStart = currentToc?.let { parsed.globalCharOffset(it.blockIndex, it.charOffset) }
        val lastCompletedBlockEndOffset = recap.recentBlocks.lastOrNull()?.endCharOffset ?: 0
        val activeBlockStartOffset = recap.currentChapterStartCharOffset
        val chapterStartOffset = if (tocStart != null) {
            maxOf(tocStart, lastCompletedBlockEndOffset)
        } else {
            activeBlockStartOffset ?: lastCompletedBlockEndOffset
        }.coerceIn(0, anchorOffset)
        val chapterTitle = currentToc?.title ?: recap.currentChapterTitle

        refineChapterJob?.cancel()
        refineChapterJob = launchOnlineAction(
            docId = doc.id,
            offlineError = "Offline — connect to refine online.",
            fallbackError = "Failed to refine chapter",
            setError = { xray, msg ->
                xray.copy(
                    isRefiningCurrentChapter = false,
                    currentChapterRefineError = msg,
                )
            },
            setLoading = { xray ->
                xray.copy(
                    isRefiningCurrentChapter = true,
                    currentChapterRefineError = null,
                )
            },
            onSuccess = { xray, text ->
                xray.copy(
                    isRefiningCurrentChapter = false,
                    currentChapterRefinedText = text,
                    currentChapterRefinedDocId = doc.id,
                    currentChapterRefinedCutoff = recap.effectiveCutoff,
                    currentChapterRefinedCharOffset = anchorOffset,
                    currentChapterRefineError = null,
                )
            },
        ) { repo ->
            repo.refineCurrentChapterRecap(
                doc = doc,
                parsedDoc = parsed,
                currentCharOffset = anchorOffset,
                priorStorySoFar = recap.storySoFar,
                chapterStartCharOffset = chapterStartOffset,
                chapterTitle = chapterTitle,
            )
        }
    }

    private inline fun launchOnlineAction(
        docId: String,
        offlineError: String,
        fallbackError: String,
        crossinline setError: (XRayUiState, String) -> XRayUiState,
        crossinline setLoading: (XRayUiState) -> XRayUiState,
        crossinline onSuccess: (XRayUiState, String) -> XRayUiState,
        crossinline call: suspend (XRayIndexRepository) -> Result<String>,
    ): Job? {
        if (!isNetworkOnline()) {
            updateState { cur ->
                if (cur.activeDoc?.id != docId) cur else cur.copy(xrayState = setError(cur.xrayState, offlineError))
            }
            return null
        }
        updateState { cur ->
            if (cur.activeDoc?.id != docId) cur else cur.copy(xrayState = setLoading(cur.xrayState))
        }
        return scope.launch {
            val repo = withContext(ioDispatcher) { repositoryProvider?.invoke() }
            if (repo == null) {
                updateState { cur ->
                    if (cur.activeDoc?.id != docId) {
                        cur
                    } else {
                        cur.copy(xrayState = setError(cur.xrayState, "X-Ray unavailable"))
                    }
                }
                return@launch
            }
            val result = call(repo)
            updateState { cur ->
                if (cur.activeDoc?.id != docId) return@updateState cur
                val nextXray = result.fold(
                    onSuccess = { text -> onSuccess(cur.xrayState, text) },
                    onFailure = { err -> setError(cur.xrayState, err.message ?: fallbackError) },
                )
                cur.copy(xrayState = nextXray)
            }
        }
    }

    fun onBookWordLongPressed(hit: PageWordHit) {
        val state = currentState()
        val doc = state.activeDoc ?: return
        val parsed = state.parsedDocument ?: return
        if (!doc.isBook) return
        val leftStartCharOffset = resolveLeftStartCharOffset(state)

        wordLookupJob?.cancel()
        explainWordJob?.cancel()
        wordLookupJob = scope.launch {
            val repo = withContext(ioDispatcher) { repositoryProvider?.invoke() }
            val currentContentHash = getOrComputeContentHash(parsed)
            val visibleEntities = repo?.getVisibleEntities(
                docId = doc.id,
                leftPageStartCharOffset = leftStartCharOffset,
                isFinishedBook = doc.isDoneBook,
                currentContentHash = currentContentHash,
            ).orEmpty()

            val (matchedEntities, excerpts) = withContext(defaultDispatcher) {
                var matches = XRayLocalSearch.findEntityMatchesForPhrase(
                    tappedWord = hit.tappedWord,
                    expandedPhrase = hit.expandedPhrase,
                    visibleEntities = visibleEntities,
                )
                val needsPriorForCharacterMatch = hit.expandedPhrase != hit.tappedWord &&
                    visibleEntities.isNotEmpty() &&
                    (matches.isEmpty() || matches.none { it.category == XRayEntityCategory.CHARACTER })
                var tappedMentions = if (needsPriorForCharacterMatch) {
                    XRayLocalSearch.extractPriorMentions(
                        parsedDoc = parsed,
                        query = hit.tappedWord,
                        anchorGlobalCharOffset = hit.globalCharOffset,
                    )
                } else {
                    emptyList()
                }
                if (tappedMentions.isNotEmpty()) {
                    matches = XRayLocalSearch.findEntityMatchesForPhrase(
                        tappedWord = hit.tappedWord,
                        expandedPhrase = hit.expandedPhrase,
                        visibleEntities = visibleEntities,
                        priorMentionsForTappedWord = tappedMentions,
                    )
                }
                val prior = if (matches.isEmpty()) {
                    val primary = XRayLocalSearch.extractPriorMentions(
                        parsedDoc = parsed,
                        query = hit.expandedPhrase,
                        anchorGlobalCharOffset = hit.globalCharOffset,
                    )
                    if (primary.isNotEmpty() || hit.expandedPhrase == hit.tappedWord) {
                        primary
                    } else {
                        if (!needsPriorForCharacterMatch) {
                            tappedMentions = XRayLocalSearch.extractPriorMentions(
                                parsedDoc = parsed,
                                query = hit.tappedWord,
                                anchorGlobalCharOffset = hit.globalCharOffset,
                            )
                        }
                        tappedMentions
                    }
                } else {
                    emptyList()
                }
                matches to prior
            }

            updateState { cur ->
                if (cur.activeDoc?.id != doc.id) {
                    cur
                } else {
                    cur.clearReaderOverlays(clearFootnoteReturnAnchor = false).copy(
                        wordLookupSheet = WordLookupSheetState(
                            docId = doc.id,
                            tappedWord = hit.tappedWord,
                            expandedPhrase = hit.expandedPhrase,
                            globalCharOffset = hit.globalCharOffset,
                            matchedEntity = matchedEntities.firstOrNull(),
                            matchedEntities = matchedEntities,
                            priorExcerpts = excerpts,
                            hasApiKey = cur.xrayState.hasApiKey,
                            isOnline = isNetworkOnline(),
                        ),
                    )
                }
            }
            onBookVisibilityChanged()
        }
    }

    fun explainWordOnline() {
        val state = currentState()
        val sheet = state.wordLookupSheet ?: return
        val doc = state.activeDoc?.takeIf { it.id == sheet.docId } ?: return
        val parsed = state.parsedDocument ?: return
        if (!isNetworkOnline()) {
            updateState { cur ->
                cur.copy(
                    wordLookupSheet = cur.wordLookupSheet?.copy(
                        onlineError = "Offline — connect to explain online.",
                        isOnline = false,
                    ),
                )
            }
            return
        }

        explainWordJob?.cancel()
        updateState { cur ->
            cur.copy(
                wordLookupSheet = cur.wordLookupSheet?.copy(
                    isExplainingOnline = true,
                    onlineError = null,
                    isOnline = true,
                ),
            )
        }
        explainWordJob = scope.launch {
            val repo = withContext(ioDispatcher) { repositoryProvider?.invoke() }
            if (repo == null) {
                updateState { cur ->
                    cur.copy(
                        wordLookupSheet = cur.wordLookupSheet?.copy(
                            isExplainingOnline = false,
                            onlineError = "X-Ray unavailable",
                        ),
                    )
                }
                return@launch
            }
            val result = repo.explainTermOnline(
                doc = doc,
                parsedDoc = parsed,
                term = sheet.expandedPhrase.ifBlank { sheet.tappedWord },
                anchorGlobalCharOffset = sheet.globalCharOffset,
                precomputedExcerpts = sheet.priorExcerpts,
            )
            updateState { cur ->
                val curSheet = cur.wordLookupSheet ?: return@updateState cur
                if (curSheet.docId != sheet.docId || curSheet.globalCharOffset != sheet.globalCharOffset) {
                    return@updateState cur
                }
                val updated = result.fold(
                    onSuccess = { explanation ->
                        curSheet.copy(
                            isExplainingOnline = false,
                            onlineExplanation = explanation,
                            onlineError = null,
                        )
                    },
                    onFailure = { err ->
                        curSheet.copy(
                            isExplainingOnline = false,
                            onlineError = err.message ?: "Explanation failed",
                        )
                    },
                )
                cur.copy(wordLookupSheet = updated)
            }
        }
    }

    fun dismissWordLookupSheet() {
        wordLookupJob?.cancel()
        explainWordJob?.cancel()
        if (currentState().wordLookupSheet == null) return
        updateState { cur -> cur.copy(wordLookupSheet = null) }
        onBookVisibilityChanged()
    }

    fun maybeCheckAutoIndex(
        docId: String,
        activeSessionElapsedMs: Long,
        sessionProgressDelta: Float,
    ) {
        if (!preferences.xrayAutoIndexOnWifiFlow.value) return
        if (networkMonitor?.networkStateFlow?.value?.isUnmeteredWifi != true) return
        val state = currentState()
        val existing = state.xrayState.bookStatesByDocId[docId]
        val isPartialRollingReady = existing != null &&
            existing.resolvedStatus == XRayBookIndexStatus.READY &&
            existing.targetBlocks != null &&
            existing.completedBlocks < existing.totalBlocks
        val charOffset = if (state.activeDoc?.id == docId) {
            resolveLeftStartCharOffset(state)
        } else {
            0
        }

        if (isPartialRollingReady) {
            val completed = existing!!.completedBlocks
            val totalBlocks = existing.totalBlocks.coerceAtLeast(1)
            val last = rollingTopUpAttempts[docId]
            if (last != null && last.completedBlocks == completed) {
                if (last.triggered) return
                val totalChars = state.parsedDocument?.takeIf { state.activeDoc?.id == docId }?.totalChars
                    ?: state.activeDoc?.takeIf { it.id == docId }?.charCount
                    ?: 0
                val minAdvanceChars = if (totalChars > 0) {
                    (totalChars / (totalBlocks * 4)).coerceAtLeast(1)
                } else {
                    1
                }
                if (charOffset < last.charOffset + minAdvanceChars) {
                    return
                }
            }
            rollingTopUpAttempts[docId] = RollingTopUpAttempt(
                completedBlocks = completed,
                charOffset = charOffset,
                triggered = false,
            )
            autoIndexJob?.cancel()
            autoIndexJob = scope.launch {
                val repo = withContext(ioDispatcher) { repositoryProvider?.invoke() } ?: return@launch
                val triggered = repo.maybeTriggerAutoIndex(
                    docId = docId,
                    activeSessionElapsedMs = activeSessionElapsedMs,
                    sessionProgressDelta = sessionProgressDelta,
                    currentCharOffset = charOffset,
                )
                if (triggered) {
                    rollingTopUpAttempts[docId] = RollingTopUpAttempt(
                        completedBlocks = completed,
                        charOffset = charOffset,
                        triggered = true,
                    )
                }
            }
            return
        }

        if (activeSessionElapsedMs < XRayIndexRepository.AUTO_INDEX_MIN_SESSION_MS &&
            sessionProgressDelta < XRayIndexRepository.AUTO_INDEX_MIN_PROGRESS_DELTA
        ) {
            return
        }
        if (!autoIndexAttemptedDocIds.add(docId)) return
        autoIndexJob?.cancel()
        autoIndexJob = scope.launch {
            val repo = withContext(ioDispatcher) { repositoryProvider?.invoke() } ?: return@launch
            repo.maybeTriggerAutoIndex(
                docId = docId,
                activeSessionElapsedMs = activeSessionElapsedMs,
                sessionProgressDelta = sessionProgressDelta,
                currentCharOffset = charOffset,
            )
        }
    }

    fun onBooksTabDisconnected() {
        cancelActiveBookJobs()
        cancelAutoIndexAndClearCaches()
        updateState { cur ->
            cur.copy(
                wordLookupSheet = null,
                xrayState = cur.xrayState.withoutActiveBookTransientState().copy(
                    bookStatesByDocId = emptyMap(),
                    availableModels = emptyList(),
                    isLoadingModels = false,
                    modelsLoadError = null,
                ),
            )
        }
    }

    private suspend fun getOrComputeContentHash(parsedDoc: ParsedDocument): String {
        synchronized(contentHashLock) {
            if (cachedContentHashDoc?.get() === parsedDoc) {
                cachedContentHash?.let { return it }
            }
        }
        val computed = withContext(defaultDispatcher) {
            XRayChunker.computeContentHash(parsedDoc)
        }
        synchronized(contentHashLock) {
            cachedContentHashDoc = WeakReference(parsedDoc)
            cachedContentHash = computed
        }
        return computed
    }

    private suspend fun getOrComputeEstimate(
        repo: XRayIndexRepository,
        docId: String,
        parsedDoc: ParsedDocument,
    ): XRayIndexingEstimate? {
        val key = docId to parsedDoc.totalChars
        synchronized(estimateLock) {
            if (cachedEstimateKey == key) {
                cachedEstimate?.let { return it }
            }
        }
        val estimate = runCatching { repo.estimateIndexing(parsedDoc) }.getOrNull() ?: return null
        synchronized(estimateLock) {
            cachedEstimateKey = key
            cachedEstimate = estimate
        }
        return estimate
    }

    private fun clearCachedHashesAndEstimates() {
        synchronized(contentHashLock) {
            cachedContentHashDoc = null
            cachedContentHash = null
        }
        synchronized(estimateLock) {
            cachedEstimateKey = null
            cachedEstimate = null
        }
    }

    private fun isNetworkOnline(): Boolean =
        networkMonitor?.isOnline ?: true

    private fun isNetworkUnmeteredWifi(): Boolean =
        networkMonitor?.networkStateFlow?.value?.let { it.isConnected && it.isUnmeteredWifi } ?: true

    private fun resolveLeftStartCharOffset(state: ReaderUiState): Int {
        val pages = state.paginatedDocument?.pages
        if (!pages.isNullOrEmpty()) {
            val idx = state.currentReaderPage.coerceIn(0, pages.lastIndex)
            return pages[idx].startCharOffset.coerceAtLeast(0)
        }
        val doc = state.activeDoc ?: return 0
        val total = state.parsedDocument?.totalChars ?: doc.charCount
        return (doc.readingProgress.coerceIn(0f, 1f) * total.coerceAtLeast(0)).toInt()
    }

    private fun extractCurrentSpreadText(state: ReaderUiState): String {
        val paginated = state.paginatedDocument ?: return ""
        val parsed = state.parsedDocument ?: return ""
        if (paginated.pages.isEmpty()) return ""
        val pages = paginated.pages
        val spreadStart = if (state.isEffectiveDualPane) {
            (state.currentReaderPage - (state.currentReaderPage % 2)).coerceIn(0, pages.lastIndex)
        } else {
            state.currentReaderPage.coerceIn(0, pages.lastIndex)
        }
        val rightIdx = resolveStatusStripPageIndex(
            currentPage = state.currentReaderPage,
            pageCount = pages.size,
            dualPane = state.isEffectiveDualPane,
        )
        val firstStart = pages[spreadStart].startCharOffset
        val lastEnd = pages[rightIdx].endCharOffset
        if (lastEnd > firstStart) {
            val rangeText = XRayLocalSearch.extractTextRange(
                parsedDoc = parsed,
                startGlobalCharOffset = firstStart,
                endGlobalCharOffsetExclusive = lastEnd,
            )
            if (rangeText.isNotBlank()) return rangeText
        }
        return buildString {
            for (idx in spreadStart..rightIdx) {
                for (slice in pages[idx].items) {
                    if (slice is PageSlice.TextSlice) {
                        val block = parsed.blocks.getOrNull(slice.blockIndex) ?: continue
                        val txt = XRayLocalSearch.blockSourceTextForOffsets(block)
                        if (txt.isNotBlank()) {
                            append(txt).append(' ')
                        }
                    }
                }
            }
        }
    }
}
