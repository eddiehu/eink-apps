package com.epod.reader.ui

import com.epod.eink.system.NetworkMonitor
import com.epod.reader.data.AndroidXRayCredentialStore
import com.epod.reader.data.AppPreferences
import com.epod.reader.data.XRayEnqueueResult
import com.epod.reader.data.XRayIndexRepository
import com.epod.reader.data.XRayModelCatalog
import com.epod.reader.data.XRayModelPresetKind
import com.epod.reader.data.XRayThinkingLevel
import com.epod.reader.data.redactApiKey
import com.epod.reader.data.validateGeminiApiKey
import com.epod.reader.data.validateGeminiModelId
import com.epod.reader.engine.PageSlice
import com.epod.reader.engine.PageWordHit
import com.epod.reader.engine.ParsedDocument
import com.epod.reader.engine.XRayBookIndexStatus
import com.epod.reader.engine.XRayChunker
import com.epod.reader.engine.XRayEntityCard
import com.epod.reader.engine.XRayIndexingEstimate
import com.epod.reader.engine.XRayLocalSearch
import com.epod.reader.ui.screens.resolveStatusStripPageIndex
import java.lang.ref.WeakReference
import java.util.Collections
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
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
    private var saveKeyJob: Job? = null
    private var clearKeyJob: Job? = null
    private var testKeyJob: Job? = null
    private var loadModelsJob: Job? = null
    private var clearAllJob: Job? = null
    private var autoIndexJob: Job? = null
    private var rollingTopUpJob: Job? = null
    private val apiKeyGeneration = AtomicLong(0L)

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
                preferences.xrayThinkingLevelFlow.collect { level ->
                    updateState { cur ->
                        cur.copy(xrayState = cur.xrayState.copy(thinkingLevel = level))
                    }
                }
            }
            launch {
                preferences.xrayAutoIndexOnWifiFlow.collect { autoWifi ->
                    if (autoWifi) {
                        autoIndexAttemptedDocIds.clear()
                        rollingTopUpAttempts.clear()
                    }
                    updateState { cur ->
                        cur.copy(xrayState = cur.xrayState.copy(autoIndexOnWifi = autoWifi))
                    }
                }
            }
            launch {
                val hasKeyFlow = withContext(ioDispatcher) {
                    credentialStoreProvider?.invoke()?.hasApiKeyFlow
                }
                hasKeyFlow?.collect { hasKey ->
                    if (!hasKey) {
                        if (clearKeyJob?.isActive != true && saveKeyJob?.isActive != true) {
                            apiKeyGeneration.incrementAndGet()
                        }
                        loadModelsJob?.cancel()
                        testKeyJob?.cancel()
                    }
                    updateState { cur ->
                        cur.copy(
                            xrayState = cur.xrayState.copy(
                                hasApiKey = hasKey,
                                availableModels = if (hasKey) cur.xrayState.availableModels else emptyList(),
                                isLoadingModels = if (hasKey) cur.xrayState.isLoadingModels else false,
                                modelsLoadError = if (hasKey) cur.xrayState.modelsLoadError else null,
                            ),
                            wordLookupSheet = cur.wordLookupSheet?.copy(hasApiKey = hasKey),
                        )
                    }
                }
            }
            networkMonitor?.let { monitor ->
                launch {
                    monitor.networkStateFlow
                        .map { it.isConnected }
                        .distinctUntilChanged()
                        .collect { online ->
                            updateState { cur ->
                                cur.copy(
                                    xrayState = cur.xrayState.copy(isOnline = online),
                                    wordLookupSheet = cur.wordLookupSheet?.copy(isOnline = online),
                                )
                            }
                        }
                }
            }
            launch {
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
    }

    // ---- Config Screen ----

    fun openXRayConfig(returnRoute: AppRoute? = null) {
        updateState { cur ->
            val resolvedReturn = returnRoute ?: (cur.route as? AppRoute.XRayConfig)?.returnRoute ?: cur.route
            cur.copy(
                route = AppRoute.XRayConfig(returnRoute = resolvedReturn),
                xrayState = cur.xrayState.copy(
                    configDraftKey = "",
                    configTestStatus = XRayConfigTestStatus.Idle,
                    modelsLoadError = null,
                    isClearingAllData = false,
                ),
            )
        }
        refreshCacheStats()
    }

    fun navigateBackFromXRayConfig() {
        testKeyJob?.cancel()
        loadModelsJob?.cancel()
        updateState { cur ->
            val configRoute = cur.route as? AppRoute.XRayConfig ?: return@updateState cur
            cur.copy(
                route = configRoute.returnRoute,
                xrayState = cur.xrayState.copy(
                    configDraftKey = "",
                    configTestStatus = XRayConfigTestStatus.Idle,
                    isLoadingModels = false,
                    modelsLoadError = null,
                ),
            )
        }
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
        val raw = currentState().xrayState.configDraftKey.trim(' ')
        if (raw.isEmpty()) {
            updateState { cur ->
                cur.copy(
                    xrayState = cur.xrayState.copy(
                        configTestStatus = XRayConfigTestStatus.Error("Enter a Gemini API key first."),
                    ),
                )
            }
            return
        }
        val validated = validateGeminiApiKey(raw)
        if (validated == null) {
            updateState { cur ->
                cur.copy(
                    xrayState = cur.xrayState.copy(
                        configTestStatus = XRayConfigTestStatus.Error("Gemini API key contains invalid characters."),
                    ),
                )
            }
            return
        }
        saveKeyJob?.cancel()
        clearKeyJob?.cancel()
        loadModelsJob?.cancel()
        testKeyJob?.cancel()
        val requestGen = apiKeyGeneration.incrementAndGet()
        updateState { cur ->
            cur.copy(
                xrayState = cur.xrayState.copy(
                    isLoadingModels = false,
                ),
            )
        }
        saveKeyJob = scope.launch {
            val store = withContext(ioDispatcher) { credentialStoreProvider?.invoke() }
            if (store == null) {
                updateState { cur ->
                    if (requestGen != apiKeyGeneration.get()) {
                        cur
                    } else {
                        cur.copy(
                            xrayState = cur.xrayState.copy(
                                isLoadingModels = false,
                                configTestStatus = XRayConfigTestStatus.Error("Credential store unavailable."),
                            ),
                        )
                    }
                }
                return@launch
            }
            withContext(ioDispatcher) {
                if (requestGen != apiKeyGeneration.get()) return@withContext
                store.setGeminiApiKey(validated)
            }
            if (requestGen != apiKeyGeneration.get()) return@launch
            autoIndexAttemptedDocIds.clear()
            rollingTopUpAttempts.clear()
            updateState { cur ->
                if (requestGen != apiKeyGeneration.get()) {
                    cur
                } else {
                    cur.copy(
                        xrayState = cur.xrayState.copy(
                            hasApiKey = true,
                            configDraftKey = "",
                            availableModels = emptyList(),
                            isLoadingModels = false,
                            modelsLoadError = null,
                            configTestStatus = XRayConfigTestStatus.Success("API key saved"),
                        ),
                    )
                }
            }
        }
    }

    fun clearApiKey() {
        clearKeyJob?.cancel()
        testKeyJob?.cancel()
        saveKeyJob?.cancel()
        loadModelsJob?.cancel()
        refineChapterJob?.cancel()
        refineSessionJob?.cancel()
        explainWordJob?.cancel()
        autoIndexJob?.cancel()
        rollingTopUpJob?.cancel()
        val requestGen = apiKeyGeneration.incrementAndGet()
        updateState { cur ->
            cur.copy(
                xrayState = cur.xrayState.copy(
                    isLoadingModels = false,
                ),
            )
        }
        clearKeyJob = scope.launch {
            val store = withContext(ioDispatcher) { credentialStoreProvider?.invoke() }
            val repo = withContext(ioDispatcher) { repositoryProvider?.invoke() }
            withContext(ioDispatcher) {
                if (requestGen != apiKeyGeneration.get()) return@withContext
                store?.clearGeminiApiKey()
                repo?.cancelForApiKeyCleared()
            }
            updateState { cur ->
                if (requestGen != apiKeyGeneration.get()) {
                    cur
                } else {
                    cur.copy(
                        xrayState = cur.xrayState.copy(
                            hasApiKey = false,
                            configDraftKey = "",
                            availableModels = emptyList(),
                            isLoadingModels = false,
                            modelsLoadError = null,
                            isRefiningCurrentChapter = false,
                            isRefiningExactSession = false,
                            configTestStatus = XRayConfigTestStatus.Success("API key cleared"),
                        ),
                        wordLookupSheet = cur.wordLookupSheet?.copy(
                            hasApiKey = false,
                            isExplainingOnline = false,
                        ),
                    )
                }
            }
        }
    }

    fun testApiKey() {
        val state = currentState().xrayState
        val draft = state.configDraftKey.trim(' ')
        if (draft.isNotEmpty() && validateGeminiApiKey(draft) == null) {
            updateState { cur ->
                cur.copy(
                    xrayState = cur.xrayState.copy(
                        configTestStatus = XRayConfigTestStatus.Error("Gemini API key contains invalid characters."),
                    ),
                )
            }
            return
        }
        val modelId = state.modelId
        val thinkingLevel = state.thinkingLevel
        val requestGen = apiKeyGeneration.get()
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
                    if (requestGen != apiKeyGeneration.get() ||
                        cur.xrayState.modelId != modelId ||
                        cur.xrayState.thinkingLevel != thinkingLevel
                    ) {
                        cur
                    } else {
                        cur.copy(
                            xrayState = cur.xrayState.copy(
                                configTestStatus = XRayConfigTestStatus.Error("Add a Gemini API key first."),
                            ),
                        )
                    }
                }
                return@launch
            }
            if (repo == null) {
                updateState { cur ->
                    if (requestGen != apiKeyGeneration.get() ||
                        cur.xrayState.modelId != modelId ||
                        cur.xrayState.thinkingLevel != thinkingLevel
                    ) {
                        cur
                    } else {
                        cur.copy(
                            xrayState = cur.xrayState.copy(
                                configTestStatus = XRayConfigTestStatus.Error("X-Ray service unavailable."),
                            ),
                        )
                    }
                }
                return@launch
            }
            val result = repo.testConnection(
                apiKey = keyToTest,
                modelId = modelId,
                thinkingLevel = thinkingLevel,
            )
            updateState { cur ->
                if (requestGen != apiKeyGeneration.get() ||
                    cur.xrayState.modelId != modelId ||
                    cur.xrayState.thinkingLevel != thinkingLevel
                ) {
                    return@updateState cur
                }
                val status = result.fold(
                    onSuccess = { resolvedModel ->
                        val label = resolvedModel.trim().ifEmpty { modelId }
                        XRayConfigTestStatus.Success("Verified \u00B7 $label")
                    },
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
            XRayModelPresetKind.SELECTED -> return
        }
        testKeyJob?.cancel()
        preferences.setXRayModelId(nextId)
        updateState { cur ->
            cur.copy(
                xrayState = cur.xrayState.copy(
                    modelId = nextId,
                    modelsLoadError = null,
                    configTestStatus = XRayConfigTestStatus.Idle,
                ),
            )
        }
    }

    fun selectModelId(rawModelId: String): Boolean {
        val valid = validateGeminiModelId(rawModelId.trim()) ?: return false
        testKeyJob?.cancel()
        preferences.setXRayModelId(valid)
        updateState { cur ->
            cur.copy(
                xrayState = cur.xrayState.copy(
                    modelId = valid,
                    modelsLoadError = null,
                    configTestStatus = XRayConfigTestStatus.Idle,
                ),
            )
        }
        return true
    }

    fun selectThinkingLevel(level: XRayThinkingLevel) {
        testKeyJob?.cancel()
        preferences.setXRayThinkingLevel(level)
        updateState { cur ->
            cur.copy(
                xrayState = cur.xrayState.copy(
                    thinkingLevel = level,
                    configTestStatus = XRayConfigTestStatus.Idle,
                ),
            )
        }
    }

    fun loadAvailableModels(forceRefresh: Boolean = false) {
        val state = currentState().xrayState
        if (state.isLoadingModels) return
        if (!forceRefresh && state.availableModels.isNotEmpty() && state.hasApiKey) {
            return
        }
        if (!state.hasApiKey) {
            val msg = if (state.configDraftKey.isNotBlank()) {
                "Save your API key first to load models."
            } else {
                "Add and save a Gemini API key first to load models."
            }
            updateState { cur ->
                cur.copy(
                    xrayState = cur.xrayState.copy(
                        availableModels = emptyList(),
                        isLoadingModels = false,
                        modelsLoadError = msg,
                    ),
                )
            }
            return
        }
        if (!isNetworkOnline()) {
            updateState { cur ->
                cur.copy(
                    xrayState = cur.xrayState.copy(
                        isLoadingModels = false,
                        modelsLoadError = "Offline — connect to load models.",
                    ),
                )
            }
            return
        }
        loadModelsJob?.cancel()
        val requestGen = apiKeyGeneration.get()
        updateState { cur ->
            cur.copy(
                xrayState = cur.xrayState.copy(
                    isLoadingModels = true,
                    modelsLoadError = null,
                ),
            )
        }
        loadModelsJob = scope.launch {
            val currentJob = coroutineContext[Job]
            val store = withContext(ioDispatcher) { credentialStoreProvider?.invoke() }
            val repo = withContext(ioDispatcher) { repositoryProvider?.invoke() }
            val savedKey = withContext(ioDispatcher) { store?.getGeminiApiKey().orEmpty() }
            if (savedKey.isEmpty()) {
                updateState { cur ->
                    if (requestGen != apiKeyGeneration.get() || !cur.xrayState.hasApiKey) {
                        if (loadModelsJob === currentJob) {
                            cur.copy(xrayState = cur.xrayState.copy(isLoadingModels = false))
                        } else {
                            cur
                        }
                    } else {
                        cur.copy(
                            xrayState = cur.xrayState.copy(
                                availableModels = emptyList(),
                                isLoadingModels = false,
                                modelsLoadError = "Save your API key first to load models.",
                            ),
                        )
                    }
                }
                return@launch
            }
            if (repo == null) {
                updateState { cur ->
                    if (requestGen != apiKeyGeneration.get() || !cur.xrayState.hasApiKey) {
                        if (loadModelsJob === currentJob) {
                            cur.copy(xrayState = cur.xrayState.copy(isLoadingModels = false))
                        } else {
                            cur
                        }
                    } else {
                        cur.copy(
                            xrayState = cur.xrayState.copy(
                                isLoadingModels = false,
                                modelsLoadError = "X-Ray service unavailable.",
                            ),
                        )
                    }
                }
                return@launch
            }
            val result = repo.listAvailableModels(apiKey = savedKey)
            updateState { cur ->
                if (requestGen != apiKeyGeneration.get() || !cur.xrayState.hasApiKey) {
                    return@updateState if (loadModelsJob === currentJob) {
                        cur.copy(xrayState = cur.xrayState.copy(isLoadingModels = false))
                    } else {
                        cur
                    }
                }
                result.fold(
                    onSuccess = { models ->
                        if (models.isEmpty()) {
                            cur.copy(
                                xrayState = cur.xrayState.copy(
                                    availableModels = emptyList(),
                                    isLoadingModels = false,
                                    modelsLoadError = "No compatible Gemini models found.",
                                ),
                            )
                        } else {
                            cur.copy(
                                xrayState = cur.xrayState.copy(
                                    availableModels = models,
                                    isLoadingModels = false,
                                    modelsLoadError = null,
                                ),
                            )
                        }
                    },
                    onFailure = { err ->
                        cur.copy(
                            xrayState = cur.xrayState.copy(
                                isLoadingModels = false,
                                modelsLoadError = redactApiKey(
                                    err.message ?: "Failed to load models",
                                    savedKey,
                                ),
                            ),
                        )
                    },
                )
            }
        }
    }

    fun setAutoIndexOnWifi(enabled: Boolean) {
        preferences.setXRayAutoIndexOnWifi(enabled)
        if (enabled) {
            autoIndexAttemptedDocIds.clear()
            rollingTopUpAttempts.clear()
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
        autoIndexJob?.cancel()
        rollingTopUpJob?.cancel()
        updateState { cur ->
            cur.copy(xrayState = cur.xrayState.copy(isClearingAllData = true))
        }
        clearAllJob = scope.launch {
            try {
                val repo = withContext(ioDispatcher) { repositoryProvider?.invoke() }
                repo?.clearAllXRayData()
                val stats = repo?.getCacheStats()
                autoIndexAttemptedDocIds.clear()
                rollingTopUpAttempts.clear()
                clearCachedHashesAndEstimates()
                updateState { cur ->
                    cur.copy(
                        xrayState = cur.xrayState.withoutActiveBookTransientState().copy(
                            isClearingAllData = false,
                            configCacheStats = stats,
                            bookStatesByDocId = emptyMap(),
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

    fun cancelActiveBookJobs() {
        refreshJob?.cancel()
        rollingTopUpJob?.cancel()
        refineChapterJob?.cancel()
        refineSessionJob?.cancel()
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
                    isOnline = isNetworkOnline(),
                    recapPage = 0,
                    indexPage = 0,
                    selectedRecentBlockIndex = null,
                    entitySearchQuery = "",
                    selectedEntityCard = null,
                    cellularConfirmDocId = null,
                    cellularConfirmIsFullBook = false,
                    currentChapterRefineError = null,
                    exactSessionRefineError = null,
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

    fun refineExactSessionRecap() {
        val state = currentState()
        val doc = state.activeDoc ?: return
        val parsed = state.parsedDocument ?: return
        val recap = state.xrayState.recapSnapshot ?: return
        val session = recap.lastSession ?: return
        val anchorOffset = resolveLeftStartCharOffset(state)

        refineSessionJob?.cancel()
        refineSessionJob = launchOnlineAction(
            docId = doc.id,
            offlineError = "Offline — connect to refine online.",
            fallbackError = "Failed to refine session",
            setError = { xray, msg ->
                xray.copy(
                    isRefiningExactSession = false,
                    exactSessionRefineError = msg,
                )
            },
            setLoading = { xray ->
                xray.copy(
                    isRefiningExactSession = true,
                    exactSessionRefineError = null,
                )
            },
            onSuccess = { xray, text ->
                xray.copy(
                    isRefiningExactSession = false,
                    exactSessionRefinedText = text,
                    exactSessionRefinedDocId = doc.id,
                    exactSessionRefinedSessionId = session.sessionId,
                    exactSessionRefineError = null,
                )
            },
        ) { repo ->
            repo.refineExactSessionRecap(
                doc = doc,
                parsedDoc = parsed,
                session = session,
                currentCharOffset = anchorOffset,
                priorStorySoFar = recap.storySoFar,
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
            val currentContentHash = getOrComputeContentHash(parsed)
            val visibleEntities = repo?.getVisibleEntities(
                docId = doc.id,
                leftPageStartCharOffset = leftStartCharOffset,
                isFinishedBook = doc.isDoneBook,
                currentContentHash = currentContentHash,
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
        loadModelsJob?.cancel()
        testKeyJob?.cancel()
        autoIndexJob?.cancel()
        apiKeyGeneration.incrementAndGet()
        autoIndexAttemptedDocIds.clear()
        rollingTopUpAttempts.clear()
        clearCachedHashesAndEstimates()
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
