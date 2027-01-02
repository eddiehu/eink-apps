package com.epod.reader.ui.xray

import com.epod.eink.system.NetworkMonitor
import com.epod.reader.data.xray.AndroidXRayCredentialStore
import com.epod.reader.data.prefs.AppPreferences
import com.epod.reader.data.xray.XRayIndexRepository
import com.epod.reader.data.xray.XRayModelPresetKind
import com.epod.reader.data.xray.XRayThinkingLevel
import com.epod.reader.engine.xray.PageWordHit
import com.epod.reader.engine.xray.XRayEntityCard
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import com.epod.reader.ui.state.AppRoute
import com.epod.reader.ui.state.ReaderUiState
import com.epod.reader.ui.state.XRayTab

/**
 * Facade coordinating [XRayConfigController] (settings/API key/model selection) and
 * [XRayReaderController] (book viewer, offline Recap/Index, word lookup, Wi-Fi auto-indexing).
 */
internal class XRayController(
    private val scope: CoroutineScope,
    preferences: AppPreferences,
    private val networkMonitor: NetworkMonitor?,
    credentialStoreProvider: (() -> AndroidXRayCredentialStore?)? = null,
    repositoryProvider: (() -> XRayIndexRepository?)? = null,
    currentState: () -> ReaderUiState,
    private val updateState: ((ReaderUiState) -> ReaderUiState) -> Unit,
    ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    defaultDispatcher: CoroutineDispatcher = Dispatchers.Default,
    onBookVisibilityChanged: () -> Unit = {},
    showReaderToast: (String) -> Unit = {},
    showHomeToast: (String) -> Unit = {},
) {
    private val readerController = XRayReaderController(
        scope = scope,
        preferences = preferences,
        networkMonitor = networkMonitor,
        repositoryProvider = repositoryProvider,
        currentState = currentState,
        updateState = updateState,
        ioDispatcher = ioDispatcher,
        defaultDispatcher = defaultDispatcher,
        onBookVisibilityChanged = onBookVisibilityChanged,
        showReaderToast = showReaderToast,
        showHomeToast = showHomeToast,
    )

    private val configController = XRayConfigController(
        scope = scope,
        preferences = preferences,
        networkMonitor = networkMonitor,
        credentialStoreProvider = credentialStoreProvider,
        repositoryProvider = repositoryProvider,
        currentState = currentState,
        updateState = updateState,
        ioDispatcher = ioDispatcher,
        onResetAutoIndexTracking = readerController::resetAutoIndexTracking,
        onCancelBookJobsForKeyClear = readerController::cancelForApiKeyCleared,
        onCancelAutoIndexAndClearCaches = readerController::cancelAutoIndexAndClearCaches,
    )

    fun startObservingAfterCoreReady(isCoreReadyFlow: StateFlow<Boolean>) {
        scope.launch {
            isCoreReadyFlow.first { it }
            configController.observeConfigFlows(this)
            networkMonitor?.let { monitor ->
                launch {
                    monitor.networkStateFlow
                        .map { it.isConnected to it.isUnmeteredWifi }
                        .distinctUntilChanged()
                        .collect { (online, unmeteredWifi) ->
                            updateState { cur ->
                                cur.copy(
                                    xrayState = cur.xrayState.copy(
                                        isOnline = online,
                                        isUnmeteredWifi = online && unmeteredWifi,
                                    ),
                                    wordLookupSheet = cur.wordLookupSheet?.copy(isOnline = online),
                                )
                            }
                        }
                }
            }
            readerController.observeBookStates(this)
        }
    }

    fun openXRayConfig(returnRoute: AppRoute? = null) = configController.openXRayConfig(returnRoute)
    fun navigateBackFromXRayConfig() = configController.navigateBackFromXRayConfig()
    fun updateConfigDraftKey(key: String) = configController.updateConfigDraftKey(key)
    fun saveApiKey() = configController.saveApiKey()
    fun clearApiKey() = configController.clearApiKey()
    fun testApiKey() = configController.testApiKey()
    fun selectModelPreset(preset: XRayModelPresetKind) = configController.selectModelPreset(preset)
    fun selectModelId(rawModelId: String): Boolean = configController.selectModelId(rawModelId)
    fun selectThinkingLevel(level: XRayThinkingLevel) = configController.selectThinkingLevel(level)
    fun loadAvailableModels(forceRefresh: Boolean = false) = configController.loadAvailableModels(forceRefresh)
    fun setAutoIndexOnWifi(enabled: Boolean) = configController.setAutoIndexOnWifi(enabled)
    fun refreshCacheStats() = configController.refreshCacheStats()
    fun clearAllXRayData() = configController.clearAllXRayData()

    fun cancelActiveBookJobs() = readerController.cancelActiveBookJobs()
    fun openXRay(docId: String) = readerController.openXRay(docId)
    fun refreshActiveXRayData(docId: String) = readerController.refreshActiveXRayData(docId)
    fun selectXRayTab(tab: XRayTab) = readerController.selectXRayTab(tab)
    fun stepRecentBlock(delta: Int) = readerController.stepRecentBlock(delta)
    fun setRecapPage(page: Int) = readerController.setRecapPage(page)
    fun setRecapTotalPages(totalPages: Int) = readerController.setRecapTotalPages(totalPages)
    fun setEntitySearchQuery(query: String) = readerController.setEntitySearchQuery(query)
    fun setIndexPage(page: Int) = readerController.setIndexPage(page)
    fun setIndexTotalPages(totalPages: Int) = readerController.setIndexTotalPages(totalPages)
    fun openEntityCard(card: XRayEntityCard) = readerController.openEntityCard(card)
    fun dismissEntityCard() = readerController.dismissEntityCard()
    fun prepareOrResumeXRay(docId: String, allowCellular: Boolean? = null) =
        readerController.prepareOrResumeXRay(docId, allowCellular)
    fun indexFullBook(docId: String, allowCellular: Boolean? = null) =
        readerController.indexFullBook(docId, allowCellular)
    fun confirmCellular(docId: String, allowCellular: Boolean) =
        readerController.confirmCellular(docId, allowCellular)
    fun dismissCellularConfirm() = readerController.dismissCellularConfirm()
    fun pauseXRayIndexing(docId: String) = readerController.pauseXRayIndexing(docId)
    fun clearBookXRay(docId: String) = readerController.clearBookXRay(docId)
    fun refineCurrentChapterRecap() = readerController.refineCurrentChapterRecap()
    fun onBookWordLongPressed(hit: PageWordHit) = readerController.onBookWordLongPressed(hit)
    fun explainWordOnline() = readerController.explainWordOnline()
    fun dismissWordLookupSheet() = readerController.dismissWordLookupSheet()
    fun maybeCheckAutoIndex(docId: String, activeSessionElapsedMs: Long, sessionProgressDelta: Float) =
        readerController.maybeCheckAutoIndex(docId, activeSessionElapsedMs, sessionProgressDelta)

    fun onBooksTabDisconnected() {
        configController.cancelConfigJobsOnDisconnect()
        readerController.onBooksTabDisconnected()
    }
}
