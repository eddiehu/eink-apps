package com.epod.reader.ui

import com.epod.eink.system.NetworkMonitor
import com.epod.reader.data.AndroidXRayCredentialStore
import com.epod.reader.data.AppPreferences
import com.epod.reader.data.XRayBookIndexStatus
import com.epod.reader.data.XRayEnqueueResult
import com.epod.reader.data.XRayEntityCard
import com.epod.reader.data.XRayIndexRepository
import com.epod.reader.data.XRayModelCatalog
import com.epod.reader.data.XRayModelPresetKind
import com.epod.reader.data.redactApiKey
import com.epod.reader.data.validateGeminiModelId
import com.epod.reader.engine.PageSlice
import com.epod.reader.engine.PageWordHit
import com.epod.reader.engine.ParsedDocument
import com.epod.reader.engine.XRayLocalSearch
import com.epod.reader.ui.screens.resolveActiveReaderCharOffset
import com.epod.reader.ui.screens.resolveStatusStripPageIndex
import java.util.Collections
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Coordinates AI X-Ray UI state, lazy credential/repository initialization, offline Recap & Index
 * queries, on-demand online refinement, long-press word lookup, and opt-in Wi-Fi auto-indexing.
 */
internal class XRayController(
    private val scope: CoroutineScope,
    private val preferences: AppPreferences,
    private val networkMonitor: NetworkMonitor?,
    private val credentialStoreProvider: (() -> AndroidXRayCredentialStore?)? = null,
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
    private var refineSessionJob: Job? = null
    private var wordLookupJob: Job? = null
    private var explainWordJob: Job? = null
    private var testKeyJob: Job? = null
    private var clearAllJob: Job? = null
    private var autoIndexJob: Job? = null

    private val autoIndexAttemptedDocIds: MutableSet<String> =
        Collections.synchronizedSet(HashSet())

    fun startObservingAfterCoreReady(isCoreReadyFlow: StateFlow<Boolean>) {
        scope.launch {
            isCoreReadyFlow.first { it }
            launch {
                preferences.xrayModelIdFlow.collect { modelId ->
                    updateState { cur ->
                        cur.copy(xrayState = cur.xrayState.copy(modelId = modelId))
                    }
                }
            }
            launch {
                preferences.xrayAutoIndexOnWifiFlow.collect { autoWifi ->
                    if (autoWifi) {
                        autoIndexAttemptedDocIds.clear()
                    }
                    updateState { cur ->
                        cur.copy(xrayState = cur.xrayState.copy(autoIndexOnWifi = autoWifi))
                    }
                }
            }
            launch {
                preferences.xrayEnabledFlow.collect { enabled ->
                    updateState { cur ->
                        cur.copy(xrayState = cur.xrayState.copy(xrayEnabled = enabled))
                    }
                }
            }
            launch {
                val store = withContext(ioDispatcher) { credentialStoreProvider?.invoke() }
                store?.hasApiKeyFlow?.collect { hasKey ->
                    updateState { cur ->
                        cur.copy(
                            xrayState = cur.xrayState.copy(hasApiKey = hasKey),
                            wordLookupSheet = cur.wordLookupSheet?.copy(hasApiKey = hasKey),
                        )
                    }
                }
            }
            launch {
                val repo = withContext(ioDispatcher) { repositoryProvider?.invoke() }
                repo?.observeAllBookStates()?.collect { states ->
                    val byId = states.associateBy { it.docId }
                    updateState { cur ->
                        cur.copy(xrayState = cur.xrayState.copy(bookStatesByDocId = byId))
                    }
                    val route = currentState().route
                    if (route is AppRoute.XRay) {
                        refreshActiveXRayData(route.docId)
                    }
                }
            }
        }
    }

    // ---- Config Screen ----

    fun openXRayConfig() {
        updateState { cur ->
            cur.copy(
                route = AppRoute.XRayConfig,
                xrayState = cur.xrayState.copy(
                    configTestStatus = XRayConfigTestStatus.Idle,
                    isClearingAllData = false,
                ),
            )
        }
        refreshCacheStats()
    }

    fun updateConfigDraftKey(key: String) {
        updateState { cur ->
            cur.copy(
                xrayState = cur.xrayState.copy(
                    configDraftKey = key,
                    configTestStatus = if (cur.xrayState.configTestStatus is XRayConfigTestStatus.Testing) {
                        cur.xrayState.configTestStatus
                    } else {
                        XRayConfigTestStatus.Idle
                    },
                ),
            )
        }
    }

    fun saveApiKey() {
        val draft = currentState().xrayState.configDraftKey.trim()
        if (draft.isEmpty()) {
            updateState { cur ->
                cur.copy(
                    xrayState = cur.xrayState.copy(
                        configTestStatus = XRayConfigTestStatus.Error("Enter a Gemini API key first."),
                    ),
                )
            }
            return
        }
        scope.launch {
            val store = withContext(ioDispatcher) { credentialStoreProvider?.invoke() }
            if (store == null) {
                updateState { cur ->
                    cur.copy(
                        xrayState = cur.xrayState.copy(
                            configTestStatus = XRayConfigTestStatus.Error("Credential store unavailable."),
                        ),
                    )
                }
                return@launch
            }
            withContext(ioDispatcher) {
                store.setGeminiApiKey(draft)
            }
            autoIndexAttemptedDocIds.clear()
            updateState { cur ->
                cur.copy(
                    xrayState = cur.xrayState.copy(
                        hasApiKey = true,
                        configTestStatus = XRayConfigTestStatus.Success("API key saved"),
                    ),
                )
            }
        }
    }

    fun clearApiKey() {
        testKeyJob?.cancel()
        scope.launch {
            val store = withContext(ioDispatcher) { credentialStoreProvider?.invoke() }
            withContext(ioDispatcher) {
                store?.clearGeminiApiKey()
            }
            updateState { cur ->
                cur.copy(
                    xrayState = cur.xrayState.copy(
                        hasApiKey = false,
                        configDraftKey = "",
                        configTestStatus = XRayConfigTestStatus.Success("API key cleared"),
                    ),
                )
            }
        }
    }

    fun testApiKey() {
        val state = currentState().xrayState
        val draft = state.configDraftKey.trim()
        val modelId = state.modelId
        testKeyJob?.cancel()
        updateState { cur ->
            cur.copy(
                xrayState = cur.xrayState.copy(
                    configTestStatus = XRayConfigTestStatus.Testing,
                ),
            )
        }
        testKeyJob = scope.launch {
            val store = withContext(ioDispatcher) { credentialStoreProvider?.invoke() }
            val repo = withContext(ioDispatcher) { repositoryProvider?.invoke() }
            val keyToTest = draft.ifEmpty {
                withContext(ioDispatcher) { store?.getGeminiApiKey().orEmpty() }
            }
            if (keyToTest.isEmpty()) {
                updateState { cur ->
                    cur.copy(
                        xrayState = cur.xrayState.copy(
                            configTestStatus = XRayConfigTestStatus.Error("Add a Gemini API key first."),
                        ),
                    )
                }
                return@launch
            }
            if (repo == null) {
                updateState { cur ->
                    cur.copy(
                        xrayState = cur.xrayState.copy(
                            configTestStatus = XRayConfigTestStatus.Error("X-Ray service unavailable."),
                        ),
                    )
                }
                return@launch
            }
            val result = repo.testConnection(apiKey = keyToTest, modelId = modelId)
            updateState { cur ->
                val status = result.fold(
                    onSuccess = { XRayConfigTestStatus.Success("Connection verified") },
                    onFailure = { err ->
                        XRayConfigTestStatus.Error(
                            redactApiKey(err.message ?: "Connection failed", keyToTest),
                        )
                    },
                )
                cur.copy(xrayState = cur.xrayState.copy(configTestStatus = status))
            }
        }
    }

    fun selectModelPreset(preset: XRayModelPresetKind) {
        val nextId = when (preset) {
            XRayModelPresetKind.FLASH -> XRayModelCatalog.FLASH_MODEL_ID
            XRayModelPresetKind.PRO -> XRayModelCatalog.PRO_MODEL_ID
            XRayModelPresetKind.CUSTOM -> return
        }
        preferences.setXRayModelId(nextId)
        updateState { cur ->
            cur.copy(
                xrayState = cur.xrayState.copy(
                    modelId = nextId,
                    configTestStatus = XRayConfigTestStatus.Idle,
                ),
            )
        }
    }

    fun applyCustomModelId(rawModelId: String): Boolean {
        val valid = validateGeminiModelId(rawModelId.trim())
        if (valid == null) {
            updateState { cur ->
                cur.copy(
                    xrayState = cur.xrayState.copy(
                        configTestStatus = XRayConfigTestStatus.Error(
                            "Invalid model ID. Use 1–64 letters, digits, ., _, or -.",
                        ),
                    ),
                )
            }
            return false
        }
        preferences.setXRayModelId(valid)
        updateState { cur ->
            cur.copy(
                xrayState = cur.xrayState.copy(
                    modelId = valid,
                    configTestStatus = XRayConfigTestStatus.Success("Model set to $valid"),
                ),
            )
        }
        return true
    }

    fun setAutoIndexOnWifi(enabled: Boolean) {
        preferences.setXRayAutoIndexOnWifi(enabled)
        if (enabled) {
            autoIndexAttemptedDocIds.clear()
        }
        updateState { cur ->
            cur.copy(xrayState = cur.xrayState.copy(autoIndexOnWifi = enabled))
        }
    }

    fun refreshCacheStats() {
        scope.launch {
            val repo = withContext(ioDispatcher) { repositoryProvider?.invoke() } ?: return@launch
            val stats = repo.getCacheStats()
            updateState { cur ->
                cur.copy(xrayState = cur.xrayState.copy(configCacheStats = stats))
            }
        }
    }

    fun clearAllXRayData() {
        if (currentState().xrayState.isClearingAllData) return
        clearAllJob?.cancel()
        updateState { cur ->
            cur.copy(xrayState = cur.xrayState.copy(isClearingAllData = true))
        }
        clearAllJob = scope.launch {
            try {
                val repo = withContext(ioDispatcher) { repositoryProvider?.invoke() }
                repo?.clearAllXRayData()
                val stats = repo?.getCacheStats()
                autoIndexAttemptedDocIds.clear()
                updateState { cur ->
                    cur.copy(
                        xrayState = cur.xrayState.copy(
                            isClearingAllData = false,
                            configCacheStats = stats,
                            bookStatesByDocId = emptyMap(),
                            recapSnapshot = null,
                            visibleEntities = emptyList(),
                            onThisPageEntities = emptyList(),
                            selectedEntityCard = null,
                            currentChapterRefinedText = null,
                            exactSessionRefinedText = null,
                            configTestStatus = XRayConfigTestStatus.Success("Cleared all X-Ray data"),
                        ),
                    )
                }
            } catch (err: CancellationException) {
                throw err
            } catch (err: Throwable) {
                updateState { cur ->
                    cur.copy(
                        xrayState = cur.xrayState.copy(
                            isClearingAllData = false,
                            configTestStatus = XRayConfigTestStatus.Error(
                                err.message ?: "Failed to clear X-Ray data",
                            ),
                        ),
                    )
                }
            }
        }
    }

    // ---- X-Ray Screen ----

    fun openXRay(docId: String) {
        val doc = currentState().activeDoc
        if (doc == null || doc.id != docId || !doc.isBook) return
        updateState { cur ->
            cur.clearReaderOverlays(showOverlay = false, showFormattingSheet = false).copy(
                route = AppRoute.XRay(docId),
                xrayState = cur.xrayState.copy(
                    recapPage = 0,
                    indexPage = 0,
                    selectedRecentBlockIndex = null,
                    entitySearchQuery = "",
                    selectedEntityCard = null,
                    cellularConfirmDocId = null,
                    currentChapterRefineError = null,
                    exactSessionRefineError = null,
                    isLoadingXRayData = true,
                ),
            )
        }
        onBookVisibilityChanged()
        refreshActiveXRayData(docId)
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
            val repo = withContext(ioDispatcher) { repositoryProvider?.invoke() }
            if (repo == null) {
                updateState { cur ->
                    cur.copy(xrayState = cur.xrayState.copy(isLoadingXRayData = false))
                }
                return@launch
            }
            val recap = repo.getRecapSnapshot(
                docId = docId,
                leftPageStartCharOffset = leftStartCharOffset,
                totalDocChars = totalChars,
                isFinishedBook = isFinishedBook,
            )
            val entities = repo.getVisibleEntities(
                docId = docId,
                leftPageStartCharOffset = leftStartCharOffset,
                isFinishedBook = isFinishedBook,
            )
            val onPage = withContext(defaultDispatcher) {
                XRayLocalSearch.matchEntitiesOnPage(
                    pageText = pageText,
                    visibleEntities = entities,
                )
            }
            val estimate = if (parsed != null &&
                recap.status == XRayBookIndexStatus.NOT_INDEXED
            ) {
                runCatching { repo.estimateIndexing(parsed) }.getOrNull()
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
                            isLoadingXRayData = false,
                        ),
                    )
                }
            }
        }
    }

    fun selectXRayTab(tab: XRayTab) {
        updateState { cur ->
            cur.copy(
                xrayState = cur.xrayState.copy(
                    activeTab = tab,
                ),
            )
        }
    }

    fun selectRecapMode(mode: XRayRecapMode) {
        updateState { cur ->
            cur.copy(
                xrayState = cur.xrayState.copy(
                    recapMode = mode,
                    recapPage = 0,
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

    fun setEntityFilter(filter: XRayEntityFilter) {
        updateState { cur ->
            cur.copy(
                xrayState = cur.xrayState.copy(
                    entityFilter = filter,
                    indexPage = 0,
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
    ) {
        val state = currentState()
        val hasKey = state.xrayState.hasApiKey
        if (!hasKey) {
            val toast = "Add a Gemini API key in Settings \u2192 AI X-Ray"
            if (state.route is AppRoute.Home) showHomeToast(toast) else showReaderToast(toast)
            return
        }
        val net = networkMonitor?.networkStateFlow?.value
        if (allowCellular == null && net != null && !net.isUnmeteredWifi) {
            updateState { cur ->
                cur.copy(xrayState = cur.xrayState.copy(cellularConfirmDocId = docId))
            }
            return
        }
        updateState { cur ->
            cur.copy(xrayState = cur.xrayState.copy(cellularConfirmDocId = null))
        }
        val forceReindex = state.xrayState.bookStatesByDocId[docId]?.resolvedStatus ==
            XRayBookIndexStatus.STALE
        val useCellular = allowCellular == true
        scope.launch {
            val repo = withContext(ioDispatcher) { repositoryProvider?.invoke() } ?: return@launch
            when (
                repo.enqueueBookIndex(
                    docId = docId,
                    allowCellular = useCellular,
                    forceReindex = forceReindex,
                    scheduleJob = true,
                )
            ) {
                is XRayEnqueueResult.Queued -> {
                    val msg = if (useCellular) "X-Ray indexing queued" else "X-Ray queued for Wi-Fi"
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
            cur.copy(xrayState = cur.xrayState.copy(cellularConfirmDocId = null))
        }
    }

    fun pauseXRayIndexing(docId: String) {
        scope.launch {
            val repo = withContext(ioDispatcher) { repositoryProvider?.invoke() } ?: return@launch
            repo.pauseIndexing(docId)
            if (currentState().route is AppRoute.XRay) {
                refreshActiveXRayData(docId)
            }
        }
    }

    fun clearBookXRay(docId: String) {
        scope.launch {
            val repo = withContext(ioDispatcher) { repositoryProvider?.invoke() } ?: return@launch
            repo.clearBookXRay(docId)
            autoIndexAttemptedDocIds.remove(docId)
            updateState { cur ->
                cur.copy(
                    xrayState = cur.xrayState.copy(
                        recapSnapshot = null,
                        visibleEntities = emptyList(),
                        onThisPageEntities = emptyList(),
                        selectedEntityCard = null,
                        currentChapterRefinedText = null,
                        exactSessionRefinedText = null,
                    ),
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
        if (!isNetworkOnline()) {
            updateState { cur ->
                cur.copy(
                    xrayState = cur.xrayState.copy(
                        currentChapterRefineError = "Offline — connect to refine online.",
                    ),
                )
            }
            return
        }
        val currentCharOffset = resolveActiveReaderCharOffset(
            paginatedDocument = state.paginatedDocument,
            currentPage = state.currentReaderPage,
            dualPane = state.isEffectiveDualPane,
        ).coerceAtLeast(resolveLeftStartCharOffset(state))

        val currentToc = parsed.toc.lastOrNull { entry ->
            parsed.globalCharOffset(entry.blockIndex, entry.charOffset) <= currentCharOffset
        }
        val chapterStartOffset = currentToc?.let {
            parsed.globalCharOffset(it.blockIndex, it.charOffset)
        } ?: 0
        val chapterTitle = currentToc?.title ?: recap.currentChapterTitle

        refineChapterJob?.cancel()
        updateState { cur ->
            cur.copy(
                xrayState = cur.xrayState.copy(
                    isRefiningCurrentChapter = true,
                    currentChapterRefineError = null,
                ),
            )
        }
        refineChapterJob = scope.launch {
            val repo = withContext(ioDispatcher) { repositoryProvider?.invoke() }
            if (repo == null) {
                updateState { cur ->
                    cur.copy(
                        xrayState = cur.xrayState.copy(
                            isRefiningCurrentChapter = false,
                            currentChapterRefineError = "X-Ray unavailable",
                        ),
                    )
                }
                return@launch
            }
            val result = repo.refineCurrentChapterRecap(
                doc = doc,
                parsedDoc = parsed,
                currentCharOffset = currentCharOffset,
                priorStorySoFar = recap.storySoFar,
                chapterStartCharOffset = chapterStartOffset,
                chapterTitle = chapterTitle,
            )
            updateState { cur ->
                result.fold(
                    onSuccess = { text ->
                        cur.copy(
                            xrayState = cur.xrayState.copy(
                                isRefiningCurrentChapter = false,
                                currentChapterRefinedText = text,
                                currentChapterRefinedCutoff = recap.effectiveCutoff,
                                currentChapterRefineError = null,
                            ),
                        )
                    },
                    onFailure = { err ->
                        cur.copy(
                            xrayState = cur.xrayState.copy(
                                isRefiningCurrentChapter = false,
                                currentChapterRefineError = err.message ?: "Failed to refine chapter",
                            ),
                        )
                    },
                )
            }
        }
    }

    fun refineExactSessionRecap() {
        val state = currentState()
        val doc = state.activeDoc ?: return
        val parsed = state.parsedDocument ?: return
        val recap = state.xrayState.recapSnapshot ?: return
        val session = recap.lastSession ?: return
        if (!isNetworkOnline()) {
            updateState { cur ->
                cur.copy(
                    xrayState = cur.xrayState.copy(
                        exactSessionRefineError = "Offline — connect to refine online.",
                    ),
                )
            }
            return
        }
        val currentCharOffset = resolveActiveReaderCharOffset(
            paginatedDocument = state.paginatedDocument,
            currentPage = state.currentReaderPage,
            dualPane = state.isEffectiveDualPane,
        ).coerceAtLeast(resolveLeftStartCharOffset(state))

        refineSessionJob?.cancel()
        updateState { cur ->
            cur.copy(
                xrayState = cur.xrayState.copy(
                    isRefiningExactSession = true,
                    exactSessionRefineError = null,
                ),
            )
        }
        refineSessionJob = scope.launch {
            val repo = withContext(ioDispatcher) { repositoryProvider?.invoke() }
            if (repo == null) {
                updateState { cur ->
                    cur.copy(
                        xrayState = cur.xrayState.copy(
                            isRefiningExactSession = false,
                            exactSessionRefineError = "X-Ray unavailable",
                        ),
                    )
                }
                return@launch
            }
            val result = repo.refineExactSessionRecap(
                doc = doc,
                parsedDoc = parsed,
                session = session,
                currentCharOffset = currentCharOffset,
                priorStorySoFar = recap.storySoFar,
            )
            updateState { cur ->
                result.fold(
                    onSuccess = { text ->
                        cur.copy(
                            xrayState = cur.xrayState.copy(
                                isRefiningExactSession = false,
                                exactSessionRefinedText = text,
                                exactSessionRefinedSessionId = session.sessionId,
                                exactSessionRefineError = null,
                            ),
                        )
                    },
                    onFailure = { err ->
                        cur.copy(
                            xrayState = cur.xrayState.copy(
                                isRefiningExactSession = false,
                                exactSessionRefineError = err.message ?: "Failed to refine session",
                            ),
                        )
                    },
                )
            }
        }
    }

    // ---- Word Long-Press Lookup ----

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
            val visibleEntities = repo?.getVisibleEntities(
                docId = doc.id,
                leftPageStartCharOffset = leftStartCharOffset,
                isFinishedBook = doc.isDoneBook,
            ).orEmpty()

            val (matchedEntity, excerpts) = withContext(defaultDispatcher) {
                val match = XRayLocalSearch.findBestEntityMatchForPhrase(
                    tappedWord = hit.tappedWord,
                    expandedPhrase = hit.expandedPhrase,
                    visibleEntities = visibleEntities,
                )
                val prior = if (match == null) {
                    val primary = XRayLocalSearch.extractPriorMentions(
                        parsedDoc = parsed,
                        query = hit.expandedPhrase,
                        anchorGlobalCharOffset = hit.globalCharOffset,
                    )
                    if (primary.isNotEmpty() || hit.expandedPhrase == hit.tappedWord) {
                        primary
                    } else {
                        XRayLocalSearch.extractPriorMentions(
                            parsedDoc = parsed,
                            query = hit.tappedWord,
                            anchorGlobalCharOffset = hit.globalCharOffset,
                        )
                    }
                } else {
                    emptyList()
                }
                match to prior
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
                            matchedEntity = matchedEntity,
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

    // ---- Opt-In Wi-Fi Auto-Index ----

    fun maybeCheckAutoIndex(
        docId: String,
        activeSessionElapsedMs: Long,
        sessionProgressDelta: Float,
    ) {
        if (!preferences.xrayEnabledFlow.value || !preferences.xrayAutoIndexOnWifiFlow.value) return
        if (networkMonitor?.networkStateFlow?.value?.isUnmeteredWifi != true) return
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
            )
        }
    }

    fun onBooksTabDisconnected() {
        refreshJob?.cancel()
        refineChapterJob?.cancel()
        refineSessionJob?.cancel()
        wordLookupJob?.cancel()
        explainWordJob?.cancel()
        autoIndexJob?.cancel()
        autoIndexAttemptedDocIds.clear()
        updateState { cur ->
            cur.copy(
                wordLookupSheet = null,
                xrayState = cur.xrayState.copy(
                    bookStatesByDocId = emptyMap(),
                    recapSnapshot = null,
                    visibleEntities = emptyList(),
                    onThisPageEntities = emptyList(),
                    selectedEntityCard = null,
                    cellularConfirmDocId = null,
                    currentChapterRefinedText = null,
                    exactSessionRefinedText = null,
                ),
            )
        }
    }

    private fun isNetworkOnline(): Boolean =
        networkMonitor?.isOnline ?: true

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
