package com.epod.reader.ui.xray

import com.epod.eink.system.NetworkMonitor
import com.epod.reader.data.xray.AndroidXRayCredentialStore
import com.epod.reader.data.prefs.AppPreferences
import com.epod.reader.data.xray.XRayIndexRepository
import com.epod.reader.data.xray.XRayModelCatalog
import com.epod.reader.data.xray.XRayModelPresetKind
import com.epod.reader.data.xray.XRayThinkingLevel
import com.epod.reader.data.xray.redactApiKey
import com.epod.reader.data.xray.validateGeminiApiKey
import com.epod.reader.data.xray.validateGeminiModelId
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import com.epod.reader.ui.state.AppRoute
import com.epod.reader.ui.state.ReaderUiState
import com.epod.reader.ui.state.XRayConfigTestStatus

/**
 * Manages AI X-Ray configuration state: Gemini API key validation/storage, connection testing,
 * model/thinking-level selection, Wi-Fi auto-index toggle, and cache management.
 */
internal class XRayConfigController(
    private val scope: CoroutineScope,
    private val preferences: AppPreferences,
    private val networkMonitor: NetworkMonitor?,
    private val credentialStoreProvider: (() -> AndroidXRayCredentialStore?)? = null,
    private val repositoryProvider: (() -> XRayIndexRepository?)? = null,
    private val currentState: () -> ReaderUiState,
    private val updateState: ((ReaderUiState) -> ReaderUiState) -> Unit,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val onResetAutoIndexTracking: () -> Unit = {},
    private val onCancelBookJobsForKeyClear: () -> Unit = {},
    private val onCancelAutoIndexAndClearCaches: () -> Unit = {},
) {
    private var saveKeyJob: Job? = null
    private var clearKeyJob: Job? = null
    private var testKeyJob: Job? = null
    private var loadModelsJob: Job? = null
    private var clearAllJob: Job? = null
    private val apiKeyGeneration = AtomicLong(0L)

    fun observeConfigFlows(observerScope: CoroutineScope) {
        observerScope.launch {
            preferences.xrayModelIdFlow.collect { modelId ->
                updateState { cur ->
                    cur.copy(xrayState = cur.xrayState.copy(modelId = modelId))
                }
            }
        }
        observerScope.launch {
            preferences.xrayThinkingLevelFlow.collect { level ->
                updateState { cur ->
                    cur.copy(xrayState = cur.xrayState.copy(thinkingLevel = level))
                }
            }
        }
        observerScope.launch {
            preferences.xrayAutoIndexOnWifiFlow.collect { autoWifi ->
                if (autoWifi) {
                    onResetAutoIndexTracking()
                }
                updateState { cur ->
                    cur.copy(xrayState = cur.xrayState.copy(autoIndexOnWifi = autoWifi))
                }
            }
        }
        observerScope.launch {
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
    }

    fun cancelConfigJobsOnDisconnect() {
        loadModelsJob?.cancel()
        testKeyJob?.cancel()
        apiKeyGeneration.incrementAndGet()
    }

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
            onResetAutoIndexTracking()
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
        onCancelBookJobsForKeyClear()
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
            onResetAutoIndexTracking()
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
        onCancelAutoIndexAndClearCaches()
        updateState { cur ->
            cur.copy(xrayState = cur.xrayState.copy(isClearingAllData = true))
        }
        clearAllJob = scope.launch {
            try {
                val repo = withContext(ioDispatcher) { repositoryProvider?.invoke() }
                repo?.clearAllXRayData()
                val stats = repo?.getCacheStats()
                onCancelAutoIndexAndClearCaches()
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

    private fun isNetworkOnline(): Boolean =
        networkMonitor?.isOnline ?: true
}
