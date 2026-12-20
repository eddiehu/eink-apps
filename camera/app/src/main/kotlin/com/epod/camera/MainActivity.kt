package com.epod.camera

import android.Manifest
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.graphics.SurfaceTexture
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import android.provider.Settings
import android.view.KeyEvent
import android.view.Surface
import android.view.TextureView
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.result.IntentSenderRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.displayCutout
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.union
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.repeatOnLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import com.epod.camera.camera.CameraConfigResolver
import com.epod.camera.ui.CameraPermissionState
import com.epod.camera.ui.CameraRawCaptureDevSection
import com.epod.camera.ui.CameraRoute
import com.epod.camera.ui.CameraSettingsScreen
import com.epod.camera.ui.CameraUiState
import com.epod.camera.ui.CameraViewModel
import com.epod.camera.ui.GalleryScreen
import com.epod.camera.ui.PhotoViewerScreen
import com.epod.camera.ui.StockPickerSheet
import com.epod.camera.ui.ViewfinderScreen
import com.epod.camera.ui.isCameraRootRoute
import com.epod.camera.ui.resolveCameraRouteParent
import com.epod.eink.preview.KompaktPreviewMode
import com.epod.eink.system.MuditaDisplayMode
import com.epod.eink.system.MuditaDisplayModeController
import com.epod.eink.ui.components.BindMuditaDisplayMode
import com.epod.eink.ui.components.EInkAppearanceScreen
import com.epod.eink.ui.components.EInkDevSettingsScreen
import com.epod.eink.ui.components.EInkPushNavigationHost
import com.epod.eink.ui.components.EInkUiFontPickerScreen
import com.epod.eink.ui.components.KompaktPreviewContainer
import com.epod.eink.ui.components.computeNonImmersiveCutoutInsetsPx
import com.epod.eink.ui.components.enableEInkEdgeToEdge
import com.epod.eink.ui.components.formatCustomFontFolderSubtitle
import com.epod.eink.ui.components.rememberCustomFontFolderLauncher
import com.epod.eink.ui.components.rememberDisplayCutoutState
import com.epod.eink.ui.components.rememberEInkShellCutoutInsets
import com.epod.eink.ui.components.rememberIsScreenInteractive
import com.epod.eink.ui.font.EInkFontCatalog
import com.epod.eink.ui.font.formatUiFontSelectionSummary
import com.epod.eink.ui.theme.EInkBootstrapSplash
import com.epod.eink.ui.theme.EInkTheme
import kotlinx.coroutines.awaitCancellation

class MainActivity : ComponentActivity() {

    private var muditaDisplayModeController: MuditaDisplayModeController? = null
    private var activeViewModel: CameraViewModel? = null
    private var isActivityResumed: Boolean = false

    private val permissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions(),
    ) { _ ->
        syncPermissionState()
        if (hasMediaReadPermission()) {
            activeViewModel?.refreshGalleryAfterConsent()
        }
    }

    private val deleteConsentLauncher = registerForActivityResult(
        ActivityResultContracts.StartIntentSenderForResult(),
    ) { result ->
        activeViewModel?.onDeleteConsentResult(result.resultCode == Activity.RESULT_OK)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        val activityCreateRealtimeMs = SystemClock.elapsedRealtime()
        super.onCreate(savedInstanceState)
        enableEInkEdgeToEdge()

        val container = (application as CameraApplication).container
        container.prewarmAsync()

        val displayModeController = MuditaDisplayModeController(
            activity = this,
            initialEnabled = !container.bootstrapNonEInkModeFlow.value,
            preferredMode = MuditaDisplayMode.SPEED,
            initialKompaktModeEnabled = container.bootstrapMuditaKompaktModeFlow.value,
        )
        muditaDisplayModeController = displayModeController
        val viewModelFactory = CameraViewModel.Factory(container)

        val applySystemBars: (Boolean, Int, Boolean) -> Unit = { nightMode, backgroundArgb, showStatusBar ->
            @Suppress("DEPRECATION")
            run {
                window.statusBarColor = android.graphics.Color.TRANSPARENT
                window.navigationBarColor = backgroundArgb
            }
            val controller = WindowInsetsControllerCompat(window, window.decorView)
            controller.isAppearanceLightStatusBars = !nightMode
            controller.isAppearanceLightNavigationBars = !nightMode
            controller.systemBarsBehavior =
                WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            if (showStatusBar) {
                controller.show(WindowInsetsCompat.Type.statusBars())
            } else {
                controller.hide(WindowInsetsCompat.Type.statusBars())
            }
        }

        setContent {
            val isCoreReady by container.isCoreReadyFlow.collectAsStateWithLifecycle()
            if (!isCoreReady) {
                val bootstrapNightMode by container.bootstrapNightModeFlow.collectAsStateWithLifecycle()
                val bootstrapNonEInkMode by container.bootstrapNonEInkModeFlow.collectAsStateWithLifecycle()
                val bootstrapMuditaKompaktMode by container.bootstrapMuditaKompaktModeFlow.collectAsStateWithLifecycle()
                val bootstrapLightTheme by container.bootstrapLightColorThemeFlow.collectAsStateWithLifecycle()
                val bootstrapDarkTheme by container.bootstrapDarkColorThemeFlow.collectAsStateWithLifecycle()
                LaunchedEffect(bootstrapNonEInkMode, bootstrapMuditaKompaktMode) {
                    displayModeController.setKompaktModeEnabled(bootstrapMuditaKompaktMode)
                    displayModeController.setEnabled(!bootstrapNonEInkMode)
                    displayModeController.setPreferredMode(MuditaDisplayMode.SPEED)
                }
                EInkBootstrapSplash(
                    nightModeSetting = bootstrapNightMode,
                    nonEInkMode = bootstrapNonEInkMode,
                    lightColorTheme = bootstrapLightTheme,
                    darkColorTheme = bootstrapDarkTheme,
                    onApplySystemBars = { nightMode, bgArgb -> applySystemBars(nightMode, bgArgb, false) },
                )
            } else {
                val viewModel: CameraViewModel = viewModel(factory = viewModelFactory)
                activeViewModel = viewModel

                LaunchedEffect(Unit) {
                    syncPermissionState()
                    if (!hasCameraPermission() && !wasCameraPermissionRequested()) {
                        requestRuntimePermissions()
                    }
                }

                LaunchedEffect(viewModel) {
                    viewModel.deleteConsentRequests.collect { intentSender ->
                        runCatching {
                            deleteConsentLauncher.launch(IntentSenderRequest.Builder(intentSender).build())
                        }.onFailure {
                            viewModel.onDeleteConsentResult(false)
                        }
                    }
                }

                CameraAppShell(
                    container = container,
                    viewModel = viewModel,
                    muditaDisplayModeController = displayModeController,
                    onFirstFrameDrawn = {
                        CameraApplication.recordColdStartFullyDrawn(activityCreateRealtimeMs)
                        runCatching { reportFullyDrawn() }
                    },
                    onRetryPermission = ::requestRuntimePermissions,
                    onOpenAppSettings = ::openAppSettings,
                    onApplySystemBars = applySystemBars,
                )
            }
        }
    }

    override fun onResume() {
        super.onResume()
        isActivityResumed = true
        syncPermissionState()
    }

    override fun onPause() {
        isActivityResumed = false
        val container = (application as CameraApplication).container
        container.cameraController.close()
        container.developCoordinator.onViewfinderPaused()
        super.onPause()
    }

    override fun onStop() {
        val container = (application as CameraApplication).container
        container.developCoordinator.onAppStopped()
        super.onStop()
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        muditaDisplayModeController?.onWindowFocusChanged(hasFocus)
        if (hasFocus && activeViewModel?.uiState?.value?.route == CameraRoute.Viewfinder) {
            val controller = WindowInsetsControllerCompat(window, window.decorView)
            controller.systemBarsBehavior =
                WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            controller.hide(WindowInsetsCompat.Type.statusBars())
        }
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        muditaDisplayModeController?.onConfigurationChanged()
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent?): Boolean {
        if (keyCode == KeyEvent.KEYCODE_VOLUME_UP || keyCode == KeyEvent.KEYCODE_VOLUME_DOWN) {
            val vm = activeViewModel
            val state = vm?.uiState?.value
            if (isActivityResumed &&
                vm != null &&
                state != null &&
                state.route == CameraRoute.Viewfinder &&
                !state.isStockPickerOpen &&
                state.permissionState == CameraPermissionState.GRANTED
            ) {
                if (event?.repeatCount == 0) {
                    vm.triggerCapture()
                }
                return true
            }
        }
        return super.onKeyDown(keyCode, event)
    }

    override fun onKeyUp(keyCode: Int, event: KeyEvent?): Boolean {
        if (keyCode == KeyEvent.KEYCODE_VOLUME_UP || keyCode == KeyEvent.KEYCODE_VOLUME_DOWN) {
            val state = activeViewModel?.uiState?.value
            if (isActivityResumed &&
                state != null &&
                state.route == CameraRoute.Viewfinder &&
                !state.isStockPickerOpen &&
                state.permissionState == CameraPermissionState.GRANTED
            ) {
                return true
            }
        }
        return super.onKeyUp(keyCode, event)
    }

    private fun hasCameraPermission(): Boolean =
        ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) ==
            PackageManager.PERMISSION_GRANTED

    private fun hasMediaReadPermission(): Boolean = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
        ContextCompat.checkSelfPermission(this, Manifest.permission.READ_MEDIA_IMAGES) ==
            PackageManager.PERMISSION_GRANTED
    } else {
        ContextCompat.checkSelfPermission(this, Manifest.permission.READ_EXTERNAL_STORAGE) ==
            PackageManager.PERMISSION_GRANTED
    }

    private fun syncPermissionState() {
        val vm = activeViewModel ?: return
        val next = when {
            hasCameraPermission() -> CameraPermissionState.GRANTED
            ActivityCompat.shouldShowRequestPermissionRationale(this, Manifest.permission.CAMERA) ->
                CameraPermissionState.DENIED
            wasCameraPermissionRequested() -> CameraPermissionState.PERMANENTLY_DENIED
            else -> CameraPermissionState.DENIED
        }
        vm.setPermissionState(next)
    }

    private fun requestRuntimePermissions() {
        markCameraPermissionRequested()
        val permissions = buildList {
            add(Manifest.permission.CAMERA)
            if (Build.VERSION.SDK_INT <= Build.VERSION_CODES.P) {
                add(Manifest.permission.WRITE_EXTERNAL_STORAGE)
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                add(Manifest.permission.READ_MEDIA_IMAGES)
            } else {
                add(Manifest.permission.READ_EXTERNAL_STORAGE)
            }
        }.distinct().toTypedArray()
        permissionLauncher.launch(permissions)
    }

    private fun openAppSettings() {
        val intent = Intent(
            Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
            Uri.fromParts("package", packageName, null),
        )
        runCatching { startActivity(intent) }
    }

    private fun runtimeFlagsPrefs() =
        getSharedPreferences(RUNTIME_FLAGS_PREFS, Context.MODE_PRIVATE)

    private fun wasCameraPermissionRequested(): Boolean =
        runtimeFlagsPrefs().getBoolean(KEY_CAMERA_PERMISSION_REQUESTED, false)

    private fun markCameraPermissionRequested() {
        runtimeFlagsPrefs().edit().putBoolean(KEY_CAMERA_PERMISSION_REQUESTED, true).apply()
    }

    companion object {
        private const val RUNTIME_FLAGS_PREFS = "epod_camera_runtime_flags"
        private const val KEY_CAMERA_PERMISSION_REQUESTED = "camera_permission_requested"
    }
}

@Composable
private fun CameraAppShell(
    container: AppContainer,
    viewModel: CameraViewModel,
    muditaDisplayModeController: MuditaDisplayModeController,
    onFirstFrameDrawn: () -> Unit,
    onRetryPermission: () -> Unit,
    onOpenAppSettings: () -> Unit,
    onApplySystemBars: (nightMode: Boolean, backgroundArgb: Int, showStatusBar: Boolean) -> Unit,
) {
    val state by viewModel.uiState.collectAsStateWithLifecycle()
    val previewSize by container.cameraController.selectedPreviewSizeFlow.collectAsStateWithLifecycle()
    val lifecycleOwner = LocalLifecycleOwner.current
    val isScreenInteractive = rememberIsScreenInteractive()
    val eInkDisplayDiagnosticsSummary by muditaDisplayModeController.diagnosticsSummaryFlow.collectAsStateWithLifecycle()
    val pickCustomFontFolder = rememberCustomFontFolderLauncher(viewModel::selectCustomFontFolder)

    var isResumed by remember {
        mutableStateOf(lifecycleOwner.lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED))
    }
    var surfaceTexture by remember { mutableStateOf<SurfaceTexture?>(null) }
    var textureViewRef by remember { mutableStateOf<TextureView?>(null) }

    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, _ ->
            isResumed = lifecycleOwner.lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    // Viewfinder uses MuditaDisplayMode.SPEED; all other routes honor user's Mudita display mode.
    val activeMuditaMode = if (state.route == CameraRoute.Viewfinder) {
        MuditaDisplayMode.SPEED
    } else {
        state.muditaDisplayMode
    }
    BindMuditaDisplayMode(
        controller = muditaDisplayModeController,
        nonEInkMode = state.nonEInkMode,
        isScreenInteractive = isScreenInteractive,
        preferredMode = activeMuditaMode,
        kompaktModeEnabled = state.muditaKompaktMode,
    )

    // Report Time-To-Full-Display after Frame 1 composition & layout
    LaunchedEffect(Unit) {
        withFrameNanos { }
        onFirstFrameDrawn()
    }

    // Lifecycle-gated MediaStore ContentObserver: RESUMED + interactive only (0 Hz screen-off)
    LaunchedEffect(lifecycleOwner, isScreenInteractive) {
        if (!isScreenInteractive) return@LaunchedEffect
        lifecycleOwner.lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            container.galleryRepository.startObserving()
            try {
                awaitCancellation()
            } finally {
                container.galleryRepository.stopObserving()
            }
        }
    }

    // Open/close Camera2 strictly when on Viewfinder + RESUMED + CAMERA granted + SurfaceTexture ready
    val shouldRunCamera = state.route == CameraRoute.Viewfinder &&
        isResumed &&
        isScreenInteractive &&
        state.permissionState == CameraPermissionState.GRANTED &&
        surfaceTexture != null

    LaunchedEffect(shouldRunCamera, surfaceTexture) {
        val st = surfaceTexture
        if (shouldRunCamera && st != null) {
            container.developCoordinator.onViewfinderResumed()
            container.cameraController.open(st, viewModel.currentCaptureParams())
        } else {
            container.cameraController.close()
            container.developCoordinator.onViewfinderPaused()
        }
    }

    // Keep preview TextureView aspect transform updated
    LaunchedEffect(textureViewRef, previewSize) {
        val tv = textureViewRef ?: return@LaunchedEffect
        if (tv.width > 0 && tv.height > 0) {
            applyTexturePreviewTransform(tv, previewSize.width, previewSize.height)
        }
    }

    EInkTheme(
        nightModeSetting = state.nightModeSetting,
        nonEInkMode = state.nonEInkMode,
        lightColorTheme = state.lightColorTheme,
        darkColorTheme = state.darkColorTheme,
        uiFontSelection = state.uiFontSelection,
        userFonts = state.userFonts,
        customFontGeneration = state.customFontGeneration,
        uiFontScalePercent = state.uiFontScalePercent,
    ) {
        val colors = EInkTheme.colors
        val bgArgb = colors.background.toArgb()
        val showStatusBar = state.route != CameraRoute.Viewfinder

        LaunchedEffect(colors.isNightMode, bgArgb, showStatusBar) {
            onApplySystemBars(colors.isNightMode, bgArgb, showStatusBar)
        }

        BackHandler(enabled = state.route != CameraRoute.Viewfinder || state.isStockPickerOpen) {
            viewModel.navigateBack()
        }

        val hostDensity = LocalDensity.current
        val cutoutState = rememberDisplayCutoutState()
        val nonImmersiveCutout = computeNonImmersiveCutoutInsetsPx(
            effectiveEdgeInsets = cutoutState.snapshot.effectiveEdgeInsets,
            bufferPx = with(hostDensity) { 6.dp.roundToPx() },
        )
        val appliedHorizontalCutoutDp = with(hostDensity) { nonImmersiveCutout.horizontalPx.toDp() }
        val shellCutoutInsets = rememberEInkShellCutoutInsets(cutoutState = cutoutState)
        val contentInsets = if (showStatusBar) {
            shellCutoutInsets
        } else {
            WindowInsets.navigationBars.union(WindowInsets.displayCutout)
        }
        val style = EInkTheme.style
        val statusBarTopPx = contentInsets.getTop(hostDensity)
        val paintStatusBarSurface = showStatusBar &&
            style.isTonal &&
            state.kompaktPreviewMode == KompaktPreviewMode.OFF &&
            statusBarTopPx > 0

        Box(
            modifier = Modifier
                .fillMaxSize()
                .drawBehind {
                    drawRect(colors.background)
                    if (paintStatusBarSurface) {
                        drawRect(
                            color = colors.surface,
                            size = Size(size.width, statusBarTopPx.toFloat()),
                        )
                    }
                },
        ) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .windowInsetsPadding(contentInsets)
                    .imePadding(),
            ) {
                KompaktPreviewContainer(
                    mode = state.kompaktPreviewMode,
                    onExitPreview = { viewModel.setKompaktPreviewMode(KompaktPreviewMode.OFF) },
                ) {
                    EInkPushNavigationHost(
                        currentKey = state.route,
                        parentKey = ::resolveCameraRouteParent,
                        isRootKey = ::isCameraRootRoute,
                        swipeBackEnabled = state.route != CameraRoute.Viewfinder,
                        onBack = { viewModel.navigateBack() },
                        modifier = Modifier.fillMaxSize(),
                    ) { route ->
                        when (route) {
                            CameraRoute.Viewfinder -> {
                                Box(modifier = Modifier.fillMaxSize()) {
                                    ViewfinderScreen(
                                        stock = state.stock,
                                        flashMode = state.flashMode,
                                        evBias = state.evBias,
                                        pendingCount = state.pendingCount,
                                        permissionState = state.permissionState,
                                        isCameraReady = state.cameraState == com.epod.camera.camera.CameraState.OPEN ||
                                            state.cameraState == com.epod.camera.camera.CameraState.CAPTURING,
                                        isCapturing = state.isCapturing,
                                        captureFlashCounter = state.captureFlashCounter,
                                        statusMessage = state.statusMessage,
                                        onCycleFlash = viewModel::cycleFlashMode,
                                        onCycleEv = viewModel::cycleEvBias,
                                        onOpenSettings = viewModel::openSettings,
                                        onOpenGallery = viewModel::openGallery,
                                        onShutterClick = viewModel::triggerCapture,
                                        onOpenStockPicker = viewModel::openStockPicker,
                                        onRetryPermission = onRetryPermission,
                                        onOpenAppSettings = onOpenAppSettings,
                                        isDeveloping = state.isDeveloping,
                                        onDevelopNow = viewModel::developNow,
                                        latestGalleryItem = state.galleryItems.firstOrNull(),
                                        cachedThumbnailLookup = { viewModel.peekCachedBitmapOrNull(it, isPreview = true) },
                                        thumbnailLoader = { viewModel.loadBitmap(it, isPreview = true) },
                                        previewContent = { previewMod ->
                                            AndroidView(
                                                modifier = previewMod,
                                                factory = { ctx ->
                                                    TextureView(ctx).apply {
                                                        surfaceTextureListener = object : TextureView.SurfaceTextureListener {
                                                            override fun onSurfaceTextureAvailable(
                                                                st: SurfaceTexture,
                                                                width: Int,
                                                                height: Int,
                                                            ) {
                                                                surfaceTexture = st
                                                                applyTexturePreviewTransform(
                                                                    this@apply,
                                                                    previewSize.width,
                                                                    previewSize.height,
                                                                )
                                                            }

                                                            override fun onSurfaceTextureSizeChanged(
                                                                st: SurfaceTexture,
                                                                width: Int,
                                                                height: Int,
                                                            ) {
                                                                applyTexturePreviewTransform(
                                                                    this@apply,
                                                                    previewSize.width,
                                                                    previewSize.height,
                                                                )
                                                            }

                                                            override fun onSurfaceTextureDestroyed(st: SurfaceTexture): Boolean {
                                                                if (surfaceTexture === st) {
                                                                    surfaceTexture = null
                                                                }
                                                                return true
                                                            }

                                                            override fun onSurfaceTextureUpdated(st: SurfaceTexture) = Unit
                                                        }
                                                    }.also { textureViewRef = it }
                                                },
                                                update = { tv ->
                                                    textureViewRef = tv
                                                    if (tv.width > 0 && tv.height > 0) {
                                                        applyTexturePreviewTransform(
                                                            tv,
                                                            previewSize.width,
                                                            previewSize.height,
                                                        )
                                                    }
                                                },
                                            )
                                        },
                                    )

                                    StockPickerSheet(
                                        visible = state.isStockPickerOpen,
                                        selectedStock = state.stock,
                                        onSelectStock = viewModel::selectStock,
                                        onDismiss = viewModel::dismissStockPicker,
                                    )
                                }
                            }

                            CameraRoute.Gallery -> {
                                GalleryScreen(
                                    items = state.galleryItems,
                                    nonEInkMode = state.nonEInkMode,
                                    cachedThumbnailLookup = { item ->
                                        viewModel.peekCachedBitmapOrNull(item, isPreview = true)
                                    },
                                    thumbnailLoader = { item ->
                                        viewModel.loadBitmap(item, isPreview = true)
                                    },
                                    onBack = { viewModel.navigateBack() },
                                    onSelectItem = viewModel::openPhotoViewer,
                                    appliedHorizontalCutoutDp = appliedHorizontalCutoutDp,
                                )
                            }

                            is CameraRoute.PhotoViewer -> {
                                val viewedItem = remember(state.galleryItems, route.itemId, route.expectedDisplayName) {
                                    state.galleryItems.firstOrNull { it.id == route.itemId }
                                        ?: route.expectedDisplayName?.let { expectedName ->
                                            state.galleryItems.firstOrNull {
                                                it is com.epod.camera.model.GalleryItem.Developed &&
                                                    it.displayName == expectedName
                                            }
                                        }
                                }
                                PhotoViewerScreen(
                                    item = viewedItem,
                                    cachedPreviewLookup = { item ->
                                        viewModel.peekCachedBitmapOrNull(item, isPreview = false)
                                    },
                                    previewLoader = { item ->
                                        viewModel.loadBitmap(item, isPreview = false)
                                    },
                                    stockLabelLoader = viewModel::loadStockLabel,
                                    onBack = { viewModel.navigateBack() },
                                    onDeleteConfirmed = viewModel::deleteGalleryItem,
                                    appliedHorizontalCutoutDp = appliedHorizontalCutoutDp,
                                )
                            }

                            is CameraRoute.Settings -> {
                                CameraSettingsContent(
                                    state = state,
                                    viewModel = viewModel,
                                    appliedHorizontalCutoutDp = appliedHorizontalCutoutDp,
                                )
                            }

                            is CameraRoute.AppearanceSettings -> {
                                EInkAppearanceScreen(
                                    nightModeSetting = state.nightModeSetting,
                                    onBack = { viewModel.navigateBack() },
                                    onSetNightModeSetting = viewModel::setNightModeSetting,
                                    darkAppIcon = state.darkAppIcon,
                                    onSetDarkAppIcon = viewModel::setDarkAppIcon,
                                    launcherIconStyle = state.launcherIconStyle,
                                    onSetLauncherIconStyle = viewModel::setLauncherIconStyle,
                                    nonEInkMode = state.nonEInkMode,
                                    muditaDisplayMode = state.muditaDisplayMode.takeIf { state.muditaKompaktMode },
                                    onSetMuditaDisplayMode = viewModel::setMuditaDisplayMode,
                                    lightColorTheme = state.lightColorTheme,
                                    onSetLightColorTheme = viewModel::setLightColorTheme,
                                    darkColorTheme = state.darkColorTheme,
                                    onSetDarkColorTheme = viewModel::setDarkColorTheme,
                                    appliedHorizontalCutoutDp = appliedHorizontalCutoutDp,
                                )
                            }

                            is CameraRoute.UiFontPicker -> {
                                EInkUiFontPickerScreen(
                                    selection = state.uiFontSelection,
                                    userFonts = state.userFonts,
                                    fallbackId = EInkFontCatalog.DEFAULT_UI_FONT_ID,
                                    nonEInkMode = state.nonEInkMode,
                                    uiFontScalePercent = state.uiFontScalePercent,
                                    onSelectUiFontScalePercent = viewModel::setUiFontScalePercent,
                                    onSelect = viewModel::setUiFontSelection,
                                    onBack = { viewModel.navigateBack() },
                                    customFontFolderLabel = formatCustomFontFolderSubtitle(
                                        folderName = state.customFontFolderName,
                                        importedFamilyCount = state.userFonts.size,
                                    ),
                                    isScanningCustomFonts = state.isScanningCustomFonts,
                                    onPickCustomFontFolder = pickCustomFontFolder,
                                    onRescanCustomFontFolder = viewModel::rescanCustomFontFolder,
                                    onClearCustomFontFolder = viewModel::clearCustomFontFolder,
                                )
                            }

                            is CameraRoute.DevSettings -> {
                                EInkDevSettingsScreen(
                                    kompaktPreviewMode = state.kompaktPreviewMode,
                                    storageSummary = state.storageSummary,
                                    coldStartMs = CameraApplication.coldStartFullyDrawnMs,
                                    onBack = { viewModel.navigateBack() },
                                    onSetKompaktPreviewMode = viewModel::setKompaktPreviewMode,
                                    onRefreshStorageStats = viewModel::refreshStorageStats,
                                    muditaKompaktMode = state.muditaKompaktMode,
                                    onSetMuditaKompaktMode = viewModel::setMuditaKompaktMode,
                                    eInkDisplayDiagnosticsSummary = eInkDisplayDiagnosticsSummary,
                                    extraSections = {
                                        CameraRawCaptureDevSection(
                                            keepRawCaptures = state.keepRawCaptures,
                                            rawCaptureSummary = state.rawCaptureSummary,
                                            rawCaptureCount = state.rawCaptureCount,
                                            rawCaptureTotalBytes = state.rawCaptureTotalBytes,
                                            onSetKeepRawCaptures = viewModel::setKeepRawCaptures,
                                            onClearRawCaptures = viewModel::clearRawCaptures,
                                        )
                                    },
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun CameraSettingsContent(
    state: CameraUiState,
    viewModel: CameraViewModel,
    appliedHorizontalCutoutDp: Dp,
) {
    CameraSettingsScreen(
        nightModeSetting = state.nightModeSetting,
        nonEInkMode = state.nonEInkMode,
        lightColorTheme = state.lightColorTheme,
        darkColorTheme = state.darkColorTheme,
        uiFontSummary = formatUiFontSelectionSummary(
            selection = state.uiFontSelection,
            uiFontScalePercent = state.uiFontScalePercent,
            userFonts = state.userFonts,
            fallbackId = EInkFontCatalog.DEFAULT_UI_FONT_ID,
        ),
        pendingCount = state.pendingCount,
        isDeveloping = state.isDeveloping,
        grainLevel = state.grainLevel,
        wbPreset = state.wbPreset,
        onBack = { viewModel.navigateBack() },
        onSetNonEInkMode = viewModel::setNonEInkMode,
        onOpenAppearance = viewModel::openAppearanceSettings,
        onOpenUiFontPicker = viewModel::openUiFontPicker,
        onDevelopNow = viewModel::developNow,
        onSetGrainLevel = viewModel::setGrainLevel,
        onSetWbPreset = viewModel::setWbPreset,
        onOpenDevSettings = viewModel::openDevSettings,
        appliedHorizontalCutoutDp = appliedHorizontalCutoutDp,
    )
}

private fun applyTexturePreviewTransform(
    textureView: TextureView,
    bufferWidth: Int,
    bufferHeight: Int,
) {
    val w = textureView.width
    val h = textureView.height
    if (w <= 0 || h <= 0 || bufferWidth <= 0 || bufferHeight <= 0) return
    val rotation = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
        textureView.display?.rotation ?: Surface.ROTATION_0
    } else {
        @Suppress("DEPRECATION")
        textureView.display?.rotation ?: Surface.ROTATION_0
    }
    val matrix = CameraConfigResolver.computePreviewTransform(
        viewWidth = w,
        viewHeight = h,
        bufferWidth = bufferWidth,
        bufferHeight = bufferHeight,
        displayRotation = rotation,
    )
    textureView.setTransform(matrix)
}
