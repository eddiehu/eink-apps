package com.epod.camera.ui

import android.content.IntentSender
import android.graphics.Bitmap
import android.net.Uri
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import com.epod.camera.AppContainer
import com.epod.camera.camera.CameraCaptureGateway
import com.epod.camera.camera.CameraState
import com.epod.camera.camera.CaptureParams
import com.epod.camera.data.CameraPreferences
import com.epod.camera.data.CaptureQueueStore
import com.epod.camera.data.DeleteMediaResult
import com.epod.camera.data.GalleryArtworkLoader
import com.epod.camera.data.MediaStoreGalleryRepository
import com.epod.camera.data.RawCaptureArchiveStore
import com.epod.camera.model.EvBias
import com.epod.camera.model.FilmStock
import com.epod.camera.model.FlashMode
import com.epod.camera.model.GalleryItem
import com.epod.camera.model.GrainLevel
import com.epod.camera.model.WbPreset
import com.epod.camera.processing.DevelopCoordinator
import com.epod.eink.preview.KompaktPreviewMode
import com.epod.eink.system.LauncherIconStyle
import com.epod.eink.system.MuditaDisplayMode
import com.epod.eink.ui.font.CustomFontState
import com.epod.eink.ui.font.CustomFontStore
import com.epod.eink.ui.font.EInkFontFamily
import com.epod.eink.ui.font.EInkFontSelection
import com.epod.eink.ui.font.EInkUiFontScale
import com.epod.eink.ui.theme.DarkColorTheme
import com.epod.eink.ui.theme.LightColorTheme
import com.epod.eink.ui.theme.NightModeSetting
import java.io.File
import java.util.Locale
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

sealed interface CameraRoute {
    data object Viewfinder : CameraRoute
    data object Gallery : CameraRoute
    data class PhotoViewer(
        val itemId: String,
        val expectedDisplayName: String? = null,
    ) : CameraRoute

    data class Settings(val returnTo: CameraRoute = Viewfinder) : CameraRoute
    data class AppearanceSettings(val returnTo: CameraRoute = Viewfinder) : CameraRoute
    data class UiFontPicker(val returnTo: CameraRoute = Viewfinder) : CameraRoute
    data class DevSettings(val returnTo: CameraRoute = Viewfinder) : CameraRoute
}

fun resolveCameraRouteParent(route: CameraRoute): CameraRoute? = when (route) {
    CameraRoute.Viewfinder -> null
    CameraRoute.Gallery -> CameraRoute.Viewfinder
    is CameraRoute.PhotoViewer -> CameraRoute.Gallery
    is CameraRoute.Settings -> route.returnTo
    is CameraRoute.AppearanceSettings -> CameraRoute.Settings(route.returnTo)
    is CameraRoute.UiFontPicker -> CameraRoute.Settings(route.returnTo)
    is CameraRoute.DevSettings -> CameraRoute.Settings(route.returnTo)
}

fun isCameraRootRoute(route: CameraRoute): Boolean = route == CameraRoute.Viewfinder

data class CameraUiState(
    val route: CameraRoute = CameraRoute.Viewfinder,
    val isStockPickerOpen: Boolean = false,
    val permissionState: CameraPermissionState = CameraPermissionState.DENIED,
    val stock: FilmStock = FilmStock.DEFAULT,
    val flashMode: FlashMode = FlashMode.DEFAULT,
    val evBias: EvBias = EvBias.DEFAULT,
    val grainLevel: GrainLevel = GrainLevel.DEFAULT,
    val wbPreset: WbPreset = WbPreset.DEFAULT,
    val cameraState: CameraState = CameraState.CLOSED,
    val isCapturing: Boolean = false,
    val captureFlashCounter: Int = 0,
    val statusMessage: String? = null,
    val pendingCount: Int = 0,
    val isDeveloping: Boolean = false,
    val galleryItems: List<GalleryItem> = emptyList(),
    val storageSummary: String = "0 queued · 0.0 MB",
    val keepRawCaptures: Boolean = false,
    val rawCaptureCount: Int = 0,
    val rawCaptureTotalBytes: Long = 0L,
    val rawCaptureSummary: String = "0 saved · 0.0 MB",
    val nightModeSetting: NightModeSetting = NightModeSetting.AUTO,
    val nonEInkMode: Boolean = false,
    val lightColorTheme: LightColorTheme = LightColorTheme.WHITE,
    val darkColorTheme: DarkColorTheme = DarkColorTheme.BLACK,
    val darkAppIcon: Boolean = false,
    val launcherIconStyle: LauncherIconStyle = LauncherIconStyle.WHITE,
    val uiFontSelection: EInkFontSelection = EInkFontSelection(),
    val uiFontScalePercent: Int = EInkUiFontScale.DEFAULT_PERCENT,
    val userFonts: List<EInkFontFamily> = emptyList(),
    val customFontFolderName: String? = null,
    val customFontGeneration: Long = 0L,
    val isScanningCustomFonts: Boolean = false,
    val kompaktPreviewMode: KompaktPreviewMode = KompaktPreviewMode.OFF,
    val muditaDisplayMode: MuditaDisplayMode = MuditaDisplayMode.DEFAULT,
    val muditaKompaktMode: Boolean = false,
) {
    val activeCaptureParams: CaptureParams
        get() = CaptureParams(
            stock = stock,
            grainLevel = grainLevel,
            flashMode = flashMode,
            evBias = evBias,
            wbPreset = wbPreset,
        )
}

internal data class CameraLocalState(
    val route: CameraRoute = CameraRoute.Viewfinder,
    val isStockPickerOpen: Boolean = false,
    val permissionState: CameraPermissionState = CameraPermissionState.DENIED,
    val isCapturing: Boolean = false,
    val captureFlashCounter: Int = 0,
    val statusMessage: String? = null,
    val storageSummary: String = "0 queued · 0.0 MB",
    val rawCaptureCount: Int = 0,
    val rawCaptureTotalBytes: Long = 0L,
    val rawCaptureSummary: String = "0 saved · 0.0 MB",
)

private data class AppearancePartA(
    val nightModeSetting: NightModeSetting,
    val nonEInkMode: Boolean,
    val lightColorTheme: LightColorTheme,
    val darkColorTheme: DarkColorTheme,
    val darkAppIcon: Boolean,
)

private data class AppearancePartB(
    val launcherIconStyle: LauncherIconStyle,
    val uiFontSelection: EInkFontSelection,
    val uiFontScalePercent: Int,
    val kompaktPreviewMode: KompaktPreviewMode,
    val muditaDisplayMode: MuditaDisplayMode,
    val muditaKompaktMode: Boolean,
)

private data class AppearanceSnapshot(
    val nightModeSetting: NightModeSetting,
    val nonEInkMode: Boolean,
    val lightColorTheme: LightColorTheme,
    val darkColorTheme: DarkColorTheme,
    val darkAppIcon: Boolean,
    val launcherIconStyle: LauncherIconStyle,
    val uiFontSelection: EInkFontSelection,
    val uiFontScalePercent: Int,
    val kompaktPreviewMode: KompaktPreviewMode,
    val muditaDisplayMode: MuditaDisplayMode,
    val muditaKompaktMode: Boolean,
)

private data class CameraPrefsSnapshot(
    val stock: FilmStock,
    val flashMode: FlashMode,
    val evBias: EvBias,
    val grainLevel: GrainLevel,
    val wbPreset: WbPreset,
    val keepRawCaptures: Boolean,
)

class CameraViewModel(
    private val settings: CameraPreferences,
    private val queueStore: CaptureQueueStore,
    private val galleryRepository: MediaStoreGalleryRepository,
    private val developCoordinator: DevelopCoordinator,
    private val cameraGateway: CameraCaptureGateway,
    private val artworkLoader: GalleryArtworkLoader? = null,
    private val customFontStore: CustomFontStore? = null,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val rawCaptureArchiveStore: RawCaptureArchiveStore? = null,
) : ViewModel() {

    private val localState = MutableStateFlow(CameraLocalState())
    private val _deleteConsentRequests = MutableSharedFlow<IntentSender>(extraBufferCapacity = 4)
    val deleteConsentRequests: SharedFlow<IntentSender> = _deleteConsentRequests.asSharedFlow()

    @Volatile
    private var pendingDeleteUri: String? = null
    private var statusClearJob: Job? = null
    private var refreshStatsJob: Job? = null
    private val storageOpsMutex = Mutex()
    private val clearRequestedSeq = AtomicLong(0L)

    private val appearanceFlow = combine(
        combine(
            settings.nightModeSettingFlow,
            settings.nonEInkModeFlow,
            settings.lightColorThemeFlow,
            settings.darkColorThemeFlow,
            settings.darkAppIconFlow,
        ) { night, nonEInk, light, dark, darkIcon ->
            AppearancePartA(night, nonEInk, light, dark, darkIcon)
        },
        combine(
            combine(
                settings.launcherIconStyleFlow,
                settings.uiFontSelectionFlow,
                settings.uiFontScalePercentFlow,
            ) { iconStyle, fontSel, fontScale ->
                Triple(iconStyle, fontSel, fontScale)
            },
            combine(
                settings.kompaktPreviewModeFlow,
                settings.muditaDisplayModeFlow,
                settings.muditaKompaktModeFlow,
            ) { previewMode, displayMode, kompaktMode ->
                Triple(previewMode, displayMode, kompaktMode)
            },
        ) { (iconStyle, fontSel, fontScale), (previewMode, displayMode, kompaktMode) ->
            AppearancePartB(iconStyle, fontSel, fontScale, previewMode, displayMode, kompaktMode)
        },
    ) { a, b ->
        AppearanceSnapshot(
            nightModeSetting = a.nightModeSetting,
            nonEInkMode = a.nonEInkMode,
            lightColorTheme = a.lightColorTheme,
            darkColorTheme = a.darkColorTheme,
            darkAppIcon = a.darkAppIcon,
            launcherIconStyle = b.launcherIconStyle,
            uiFontSelection = b.uiFontSelection,
            uiFontScalePercent = b.uiFontScalePercent,
            kompaktPreviewMode = b.kompaktPreviewMode,
            muditaDisplayMode = b.muditaDisplayMode,
            muditaKompaktMode = b.muditaKompaktMode,
        )
    }

    private val cameraPrefsFlow = combine(
        combine(
            settings.stockFlow,
            settings.flashModeFlow,
            settings.evBiasFlow,
        ) { stock, flash, ev -> Triple(stock, flash, ev) },
        combine(
            settings.grainLevelFlow,
            settings.wbPresetFlow,
            settings.keepRawCapturesFlow,
        ) { grain, wb, keepRaw -> Triple(grain, wb, keepRaw) },
    ) { left, right ->
        CameraPrefsSnapshot(
            stock = left.first,
            flashMode = left.second,
            evBias = left.third,
            grainLevel = right.first,
            wbPreset = right.second,
            keepRawCaptures = right.third,
        )
    }

    private val fontStateFlow: StateFlow<CustomFontState> =
        customFontStore?.state ?: MutableStateFlow(CustomFontState())

    val uiState: StateFlow<CameraUiState> = combine(
        combine(localState, cameraPrefsFlow, appearanceFlow) { local, cam, app ->
            Triple(local, cam, app)
        },
        combine(
            galleryRepository.itemsFlow,
            queueStore.queueFlow,
            developCoordinator.isDevelopingFlow,
            cameraGateway.stateFlow,
            fontStateFlow,
        ) { items, queue, isDev, camState, fonts ->
            arrayOf<Any>(items, queue.size, isDev, camState, fonts)
        },
    ) { (local, cam, app), runtime ->
        @Suppress("UNCHECKED_CAST")
        val items = runtime[0] as List<GalleryItem>
        val pendingCount = runtime[1] as Int
        val isDev = runtime[2] as Boolean
        val camState = runtime[3] as CameraState
        val fonts = runtime[4] as CustomFontState

        CameraUiState(
            route = local.route,
            isStockPickerOpen = local.isStockPickerOpen,
            permissionState = local.permissionState,
            stock = cam.stock,
            flashMode = cam.flashMode,
            evBias = cam.evBias,
            grainLevel = cam.grainLevel,
            wbPreset = cam.wbPreset,
            cameraState = camState,
            isCapturing = local.isCapturing,
            captureFlashCounter = local.captureFlashCounter,
            statusMessage = local.statusMessage,
            pendingCount = pendingCount,
            isDeveloping = isDev,
            galleryItems = items,
            storageSummary = local.storageSummary,
            keepRawCaptures = cam.keepRawCaptures,
            rawCaptureCount = local.rawCaptureCount,
            rawCaptureTotalBytes = local.rawCaptureTotalBytes,
            rawCaptureSummary = local.rawCaptureSummary,
            nightModeSetting = app.nightModeSetting,
            nonEInkMode = app.nonEInkMode,
            lightColorTheme = app.lightColorTheme,
            darkColorTheme = app.darkColorTheme,
            darkAppIcon = app.darkAppIcon,
            launcherIconStyle = app.launcherIconStyle,
            uiFontSelection = app.uiFontSelection,
            uiFontScalePercent = app.uiFontScalePercent,
            userFonts = fonts.userFonts,
            customFontFolderName = fonts.folderName,
            customFontGeneration = fonts.generation,
            isScanningCustomFonts = fonts.isScanning,
            kompaktPreviewMode = app.kompaktPreviewMode,
            muditaDisplayMode = app.muditaDisplayMode,
            muditaKompaktMode = app.muditaKompaktMode,
        )
    }.stateIn(viewModelScope, SharingStarted.Eagerly, CameraUiState())

    init {
        viewModelScope.launch {
            galleryRepository.itemsFlow.collect { items ->
                reconcilePhotoViewerWithItems(items)
            }
        }
        viewModelScope.launch {
            combine(
                galleryRepository.itemsFlow,
                galleryRepository.hasLoadedDevelopedFlow,
                queueStore.hasLoadedFlow,
            ) { items, hasLoadedDeveloped, hasLoadedQueue ->
                Triple(items, hasLoadedDeveloped, hasLoadedQueue)
            }.collect { (items, hasLoadedDeveloped, hasLoadedQueue) ->
                if (hasLoadedDeveloped && hasLoadedQueue) {
                    artworkLoader?.pruneOrphanedFiles(items)
                }
            }
        }
        viewModelScope.launch {
            cameraGateway.lastErrorFlow.collect { err ->
                if (!err.isNullOrBlank()) {
                    showStatusMessage(err)
                }
            }
        }
    }

    private fun reconcilePhotoViewerWithItems(items: List<GalleryItem>) {
        val viewer = localState.value.route as? CameraRoute.PhotoViewer ?: return
        val exactMatch = items.firstOrNull { it.id == viewer.itemId }
        if (exactMatch != null) return

        val expectedName = viewer.expectedDisplayName
        val developedMatch = if (expectedName != null) {
            items.firstOrNull { it is GalleryItem.Developed && it.displayName == expectedName }
        } else {
            null
        }
        if (developedMatch != null) {
            localState.update {
                if (it.route == viewer) {
                    it.copy(route = CameraRoute.PhotoViewer(itemId = developedMatch.id, expectedDisplayName = null))
                } else {
                    it
                }
            }
        } else {
            localState.update {
                if (it.route == viewer) {
                    it.copy(route = CameraRoute.Gallery)
                } else {
                    it
                }
            }
        }
    }

    fun setPermissionState(permissionState: CameraPermissionState) {
        localState.update { it.copy(permissionState = permissionState) }
    }

    fun cycleFlashMode() {
        val next = settings.flashModeFlow.value.next()
        settings.setFlashMode(next)
        pushCameraPreviewParams()
    }

    fun cycleEvBias() {
        val next = settings.evBiasFlow.value.next()
        settings.setEvBias(next)
        pushCameraPreviewParams()
    }

    fun openStockPicker() {
        localState.update { it.copy(isStockPickerOpen = true) }
    }

    fun dismissStockPicker() {
        localState.update { it.copy(isStockPickerOpen = false) }
    }

    fun selectStock(stock: FilmStock) {
        settings.setStock(stock)
        localState.update { it.copy(isStockPickerOpen = false) }
    }

    fun currentCaptureParams(): CaptureParams = CaptureParams(
        stock = settings.stockFlow.value,
        grainLevel = settings.grainLevelFlow.value,
        flashMode = settings.flashModeFlow.value,
        evBias = settings.evBiasFlow.value,
        wbPreset = settings.wbPresetFlow.value,
    )

    fun triggerCapture() {
        var started = false
        localState.update { state ->
            if (state.route == CameraRoute.Viewfinder &&
                !state.isStockPickerOpen &&
                state.permissionState == CameraPermissionState.GRANTED &&
                !state.isCapturing &&
                cameraGateway.stateFlow.value == CameraState.OPEN
            ) {
                started = true
                state.copy(
                    isCapturing = true,
                    captureFlashCounter = state.captureFlashCounter + 1,
                )
            } else {
                started = false
                state
            }
        }
        if (!started) return
        viewModelScope.launch {
            try {
                val params = currentCaptureParams()
                val result = cameraGateway.captureStill(params)
                result.onFailure { err ->
                    showStatusMessage(err.message ?: "Capture failed")
                }
            } finally {
                localState.update { it.copy(isCapturing = false) }
            }
        }
    }

    fun openGallery() {
        localState.update {
            it.copy(route = CameraRoute.Gallery, isStockPickerOpen = false)
        }
        viewModelScope.launch { galleryRepository.refreshDeveloped() }
    }

    fun openPhotoViewer(item: GalleryItem) {
        val expectedName = (item as? GalleryItem.Queued)?.let {
            MediaStoreGalleryRepository.buildDisplayName(it.meta.timestampMs, it.meta.id)
        }
        localState.update {
            it.copy(
                route = CameraRoute.PhotoViewer(
                    itemId = item.id,
                    expectedDisplayName = expectedName,
                ),
            )
        }
    }

    fun deleteGalleryItem(item: GalleryItem) {
        viewModelScope.launch {
            when (item) {
                is GalleryItem.Queued -> {
                    withContext(ioDispatcher) {
                        developCoordinator.cancelAndDelete(item.meta.id)
                    }
                }
                is GalleryItem.Developed -> {
                    handleDevelopedDeleteResult(
                        contentUri = item.contentUri,
                        result = galleryRepository.deleteDeveloped(item.contentUri),
                    )
                }
            }
        }
    }

    fun onDeleteConsentResult(granted: Boolean) {
        val uri = pendingDeleteUri
        pendingDeleteUri = null
        if (!granted || uri == null) return
        viewModelScope.launch {
            val result = galleryRepository.deleteDeveloped(uri)
            if (result is DeleteMediaResult.Deleted) {
                galleryRepository.refreshDeveloped()
            } else {
                handleDevelopedDeleteResult(uri, result)
            }
        }
    }

    private fun handleDevelopedDeleteResult(contentUri: String, result: DeleteMediaResult) {
        when (result) {
            DeleteMediaResult.Deleted -> {
                if (pendingDeleteUri == contentUri) pendingDeleteUri = null
            }
            is DeleteMediaResult.RequiresUserConsent -> {
                pendingDeleteUri = contentUri
                _deleteConsentRequests.tryEmit(result.intentSender)
            }
            DeleteMediaResult.PermissionDenied -> {
                if (pendingDeleteUri == contentUri) pendingDeleteUri = null
                showStatusMessage("Storage permission required to delete")
            }
            is DeleteMediaResult.Failed -> {
                if (pendingDeleteUri == contentUri) pendingDeleteUri = null
                showStatusMessage(result.message)
            }
        }
    }

    fun refreshGalleryAfterConsent() {
        viewModelScope.launch { galleryRepository.refreshDeveloped() }
    }

    fun openSettings() {
        localState.update { state ->
            val current = state.route
            if (current is CameraRoute.Settings ||
                current is CameraRoute.AppearanceSettings ||
                current is CameraRoute.UiFontPicker ||
                current is CameraRoute.DevSettings
            ) {
                state
            } else {
                state.copy(
                    route = CameraRoute.Settings(returnTo = current),
                    isStockPickerOpen = false,
                )
            }
        }
    }

    fun openAppearanceSettings() {
        localState.update { state ->
            val returnTo = when (val r = state.route) {
                is CameraRoute.Settings -> r.returnTo
                is CameraRoute.AppearanceSettings -> r.returnTo
                is CameraRoute.UiFontPicker -> r.returnTo
                is CameraRoute.DevSettings -> r.returnTo
                else -> r
            }
            state.copy(route = CameraRoute.AppearanceSettings(returnTo = returnTo))
        }
    }

    fun openUiFontPicker() {
        localState.update { state ->
            val returnTo = when (val r = state.route) {
                is CameraRoute.Settings -> r.returnTo
                is CameraRoute.AppearanceSettings -> r.returnTo
                is CameraRoute.UiFontPicker -> r.returnTo
                is CameraRoute.DevSettings -> r.returnTo
                else -> r
            }
            state.copy(route = CameraRoute.UiFontPicker(returnTo = returnTo))
        }
    }

    fun openDevSettings() {
        localState.update { state ->
            val returnTo = when (val r = state.route) {
                is CameraRoute.Settings -> r.returnTo
                is CameraRoute.AppearanceSettings -> r.returnTo
                is CameraRoute.UiFontPicker -> r.returnTo
                is CameraRoute.DevSettings -> r.returnTo
                else -> r
            }
            state.copy(route = CameraRoute.DevSettings(returnTo = returnTo))
        }
    }

    fun navigateBack(): Boolean {
        val current = localState.value
        if (current.isStockPickerOpen) {
            localState.update { it.copy(isStockPickerOpen = false) }
            return true
        }
        val parent = resolveCameraRouteParent(current.route) ?: return false
        localState.update { it.copy(route = parent) }
        return true
    }

    fun developNow() {
        developCoordinator.developNow()
    }

    fun setGrainLevel(level: GrainLevel) {
        settings.setGrainLevel(level)
        pushCameraPreviewParams()
    }

    fun setWbPreset(preset: WbPreset) {
        settings.setWbPreset(preset)
        pushCameraPreviewParams()
    }

    fun setNightModeSetting(setting: NightModeSetting) = settings.setNightModeSetting(setting)
    fun setNonEInkMode(enabled: Boolean) = settings.setNonEInkMode(enabled)
    fun setMuditaDisplayMode(mode: MuditaDisplayMode) = settings.setMuditaDisplayMode(mode)
    fun setLightColorTheme(theme: LightColorTheme) = settings.setLightColorTheme(theme)
    fun setDarkColorTheme(theme: DarkColorTheme) = settings.setDarkColorTheme(theme)
    fun setDarkAppIcon(darkIcon: Boolean) = settings.setDarkAppIcon(darkIcon)
    fun setLauncherIconStyle(style: LauncherIconStyle) = settings.setLauncherIconStyle(style)
    fun setUiFontSelection(selection: EInkFontSelection) = settings.setUiFontSelection(selection)
    fun setUiFontScalePercent(percent: Int) = settings.setUiFontScalePercent(percent)
    fun setKompaktPreviewMode(mode: KompaktPreviewMode) = settings.setKompaktPreviewMode(mode)
    fun setMuditaKompaktMode(enabled: Boolean) = settings.setMuditaKompaktMode(enabled)
    fun setKeepRawCaptures(enabled: Boolean) = settings.setKeepRawCaptures(enabled)

    fun clearRawCaptures() {
        val store = rawCaptureArchiveStore ?: return
        clearRequestedSeq.incrementAndGet()
        refreshStatsJob?.cancel()
        viewModelScope.launch {
            storageOpsMutex.withLock {
                val stats = withContext(ioDispatcher) {
                    store.clearAll()
                    computeStorageStats()
                }
                applyStorageStats(stats)
            }
        }
    }

    fun selectCustomFontFolder(treeUri: Uri) {
        val store = customFontStore ?: return
        viewModelScope.launch { store.selectFolder(treeUri) }
    }

    fun rescanCustomFontFolder() {
        val store = customFontStore ?: return
        viewModelScope.launch { store.rescanFolder() }
    }

    fun clearCustomFontFolder() {
        val store = customFontStore ?: return
        viewModelScope.launch { store.clearFolder() }
    }

    fun refreshStorageStats() {
        val startClearSeq = clearRequestedSeq.get()
        refreshStatsJob?.cancel()
        refreshStatsJob = viewModelScope.launch {
            storageOpsMutex.withLock {
                val stats = withContext(ioDispatcher) {
                    computeStorageStats()
                }
                if (clearRequestedSeq.get() == startClearSeq) {
                    applyStorageStats(stats)
                }
            }
        }
    }

    private data class ComputedStorageStats(
        val storageSummary: String,
        val rawCount: Int,
        val rawTotalBytes: Long,
        val rawSummary: String,
    )

    private fun computeStorageStats(): ComputedStorageStats {
        val pending = queueStore.pendingCount
        val queueBytes = directorySizeBytes(queueStore.queueDir)
        val cacheBytes = artworkLoader?.totalDiskBytes() ?: 0L
        val totalMb = (queueBytes + cacheBytes).toDouble() / (1024.0 * 1024.0)
        val storageSummary = String.format(Locale.US, "%d queued · %.1f MB", pending, totalMb)
        val rawStats = rawCaptureArchiveStore?.stats()
        val rawCount = rawStats?.count ?: 0
        val rawTotalBytes = rawStats?.totalBytes ?: 0L
        val rawSummary = if (rawCaptureArchiveStore != null && rawStats != null) {
            rawCaptureArchiveStore.formatSummary(rawStats)
        } else {
            "0 saved · 0.0 MB"
        }
        return ComputedStorageStats(
            storageSummary = storageSummary,
            rawCount = rawCount,
            rawTotalBytes = rawTotalBytes,
            rawSummary = rawSummary,
        )
    }

    private fun applyStorageStats(stats: ComputedStorageStats) {
        localState.update {
            it.copy(
                storageSummary = stats.storageSummary,
                rawCaptureCount = stats.rawCount,
                rawCaptureTotalBytes = stats.rawTotalBytes,
                rawCaptureSummary = stats.rawSummary,
            )
        }
    }

    fun peekCachedBitmapOrNull(item: GalleryItem, isPreview: Boolean): Bitmap? =
        artworkLoader?.peekCachedBitmapOrNull(item, isPreview = isPreview)

    suspend fun loadBitmap(item: GalleryItem, isPreview: Boolean): Bitmap? =
        artworkLoader?.loadBitmap(item, isPreview = isPreview)

    suspend fun loadStockLabel(item: GalleryItem.Developed): String? =
        item.stockLabel ?: artworkLoader?.readStockLabel(item)

    private fun pushCameraPreviewParams() {
        cameraGateway.updatePreviewParams(currentCaptureParams())
    }

    private fun showStatusMessage(message: String) {
        localState.update { it.copy(statusMessage = message) }
        statusClearJob?.cancel()
        statusClearJob = viewModelScope.launch {
            delay(STATUS_AUTO_CLEAR_MS)
            localState.update { state ->
                if (state.statusMessage == message) state.copy(statusMessage = null) else state
            }
        }
    }

    private fun directorySizeBytes(dir: File): Long {
        if (!dir.isDirectory) return 0L
        return dir.listFiles()?.sumOf { if (it.isFile) it.length() else 0L } ?: 0L
    }

    class Factory(
        private val container: AppContainer,
    ) : ViewModelProvider.Factory {
        @Suppress("UNCHECKED_CAST")
        override fun <T : ViewModel> create(modelClass: Class<T>): T {
            return CameraViewModel(
                settings = container.settingsStore,
                queueStore = container.captureQueueStore,
                galleryRepository = container.galleryRepository,
                developCoordinator = container.developCoordinator,
                cameraGateway = container.cameraController,
                artworkLoader = container.artworkLoader,
                customFontStore = container.customFontStore,
                rawCaptureArchiveStore = container.rawCaptureArchiveStore,
            ) as T
        }
    }

    companion object {
        private const val STATUS_AUTO_CLEAR_MS = 2_400L
    }
}
