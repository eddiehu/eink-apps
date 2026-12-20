package com.epod.camera.ui

import android.app.Application
import android.app.PendingIntent
import android.content.Intent
import android.util.Size
import androidx.test.core.app.ApplicationProvider
import com.epod.camera.camera.CameraCaptureGateway
import com.epod.camera.camera.CameraState
import com.epod.camera.camera.CaptureParams
import com.epod.camera.data.CameraPreferences
import com.epod.camera.data.CaptureQueueStore
import com.epod.camera.data.DeleteMediaResult
import com.epod.camera.data.ExistingMediaRow
import com.epod.camera.data.MediaStoreGalleryRepository
import com.epod.camera.data.MediaStoreGateway
import com.epod.camera.data.RawCaptureArchiveStore
import com.epod.camera.data.YuvPlaneInput
import com.epod.camera.model.EvBias
import com.epod.camera.model.FilmStock
import com.epod.camera.model.FlashMode
import com.epod.camera.model.GalleryItem
import com.epod.camera.model.GrainLevel
import com.epod.camera.model.QueuedShotMeta
import com.epod.camera.model.WbPreset
import com.epod.camera.processing.DevelopCoordinator
import com.epod.camera.processing.DevelopJobScheduler
import com.epod.camera.processing.ForegroundViewfinderGuard
import com.epod.camera.processing.ShotDeveloper
import com.epod.eink.preview.KompaktPreviewMode
import com.epod.eink.system.LauncherIconStyle
import com.epod.eink.ui.font.EInkFontSelection
import com.epod.eink.ui.font.EInkUiFontScale
import com.epod.eink.ui.theme.DarkColorTheme
import com.epod.eink.ui.theme.LightColorTheme
import com.epod.eink.ui.theme.NightModeSetting
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.OutputStream
import java.nio.ByteBuffer
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
@OptIn(ExperimentalCoroutinesApi::class)
class CameraViewModelTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private val testDispatcher = StandardTestDispatcher()

    @Before
    fun setUp() {
        Dispatchers.setMain(testDispatcher)
    }

    @After
    fun tearDown() {
        Dispatchers.resetMain()
    }

    private class FakeCameraPrefs : CameraPreferences {
        private val _stock = MutableStateFlow(FilmStock.DEFAULT)
        private val _flash = MutableStateFlow(FlashMode.DEFAULT)
        private val _ev = MutableStateFlow(EvBias.DEFAULT)
        private val _grain = MutableStateFlow(GrainLevel.DEFAULT)
        private val _wb = MutableStateFlow(WbPreset.DEFAULT)
        private val _night = MutableStateFlow(NightModeSetting.AUTO)
        private val _darkIcon = MutableStateFlow(false)
        private val _iconStyle = MutableStateFlow(LauncherIconStyle.WHITE)
        private val _nonEInk = MutableStateFlow(false)
        private val _light = MutableStateFlow(LightColorTheme.WHITE)
        private val _dark = MutableStateFlow(DarkColorTheme.BLACK)
        private val _fontSel = MutableStateFlow(EInkFontSelection())
        private val _fontScale = MutableStateFlow(EInkUiFontScale.DEFAULT_PERCENT)
        private val _wifi = MutableStateFlow(true)
        private val _preview = MutableStateFlow(KompaktPreviewMode.OFF)
        private val _keepRaw = MutableStateFlow(false)

        override val stockFlow = _stock.asStateFlow()
        override val flashModeFlow = _flash.asStateFlow()
        override val evBiasFlow = _ev.asStateFlow()
        override val grainLevelFlow = _grain.asStateFlow()
        override val wbPresetFlow = _wb.asStateFlow()
        override val keepRawCapturesFlow = _keepRaw.asStateFlow()
        override val nightModeSettingFlow = _night.asStateFlow()
        override val darkAppIconFlow = _darkIcon.asStateFlow()
        override val launcherIconStyleFlow = _iconStyle.asStateFlow()
        override val nonEInkModeFlow = _nonEInk.asStateFlow()
        override val lightColorThemeFlow = _light.asStateFlow()
        override val darkColorThemeFlow = _dark.asStateFlow()
        override val uiFontSelectionFlow = _fontSel.asStateFlow()
        override val uiFontScalePercentFlow = _fontScale.asStateFlow()
        override val wifiOnlyDownloadsFlow = _wifi.asStateFlow()
        override val kompaktPreviewModeFlow = _preview.asStateFlow()

        override fun setStock(stock: FilmStock) { _stock.value = stock }
        override fun setFlashMode(mode: FlashMode) { _flash.value = mode }
        override fun setEvBias(bias: EvBias) { _ev.value = bias }
        override fun setGrainLevel(level: GrainLevel) { _grain.value = level }
        override fun setWbPreset(preset: WbPreset) { _wb.value = preset }
        override fun setNightModeSetting(setting: NightModeSetting) { _night.value = setting }
        override fun setDarkAppIcon(darkIcon: Boolean) { _darkIcon.value = darkIcon }
        override fun setLauncherIconStyle(style: LauncherIconStyle) { _iconStyle.value = style }
        override fun setNonEInkMode(enabled: Boolean) { _nonEInk.value = enabled }
        override fun setLightColorTheme(theme: LightColorTheme) { _light.value = theme }
        override fun setDarkColorTheme(theme: DarkColorTheme) { _dark.value = theme }
        override fun setUiFontSelection(selection: EInkFontSelection) { _fontSel.value = selection }
        override fun setUiFontScalePercent(percent: Int) { _fontScale.value = percent }
        override fun setWifiOnlyDownloads(wifiOnly: Boolean) { _wifi.value = wifiOnly }
        override fun setKompaktPreviewMode(mode: KompaktPreviewMode) { _preview.value = mode }
        override fun setKeepRawCaptures(enabled: Boolean) { _keepRaw.value = enabled }
    }

    private class FakeCameraGateway : CameraCaptureGateway {
        val _state = MutableStateFlow(CameraState.OPEN)
        private val _size = MutableStateFlow(Size(640, 480))
        private val _err = MutableStateFlow<String?>(null)
        val previewParamUpdates = mutableListOf<CaptureParams>()
        var captureCalls = 0
        var captureResult: Result<QueuedShotMeta> = Result.failure(IllegalStateException("unused"))
        override val stateFlow: StateFlow<CameraState> = _state.asStateFlow()
        override val selectedPreviewSizeFlow: StateFlow<Size> = _size.asStateFlow()
        override val lastErrorFlow: StateFlow<String?> = _err.asStateFlow()
        override fun updatePreviewParams(params: CaptureParams) {
            previewParamUpdates.add(params)
        }
        override suspend fun captureStill(params: CaptureParams): Result<QueuedShotMeta> {
            captureCalls++
            return captureResult
        }
    }

    private class FakeMediaGateway(private val legacyDir: File) : MediaStoreGateway {
        override val sdkInt: Int = 31
        val developed = mutableListOf<GalleryItem.Developed>()
        var deleteResultProvider: (String) -> DeleteMediaResult = { DeleteMediaResult.Deleted }
        val deletedUris = mutableListOf<String>()
        override fun queryDeveloped(): List<GalleryItem.Developed> = developed.toList()
        override fun findByDisplayName(displayName: String): List<ExistingMediaRow> = emptyList()
        override fun insertPendingJpeg(displayName: String, timestampMs: Long, width: Int, height: Int): String =
            "content://media/$displayName"
        override fun openOutputStream(uri: String): OutputStream = ByteArrayOutputStream()
        override fun markNotPending(uri: String, sizeBytes: Long) = Unit
        override fun deleteByUri(uri: String): DeleteMediaResult {
            deletedUris.add(uri)
            return deleteResultProvider(uri)
        }
        override fun legacyDcimFilmDir(): File = legacyDir
        override fun scanLegacyFile(file: File) = Unit
        override fun registerObserver(onChange: () -> Unit): () -> Unit = {}
    }

    @Test
    fun `photo viewer transitions seamlessly when viewed queued item finishes developing or is deleted`() = runTest(testDispatcher) {
        val repoScope = CoroutineScope(SupervisorJob() + testDispatcher)
        try {
            val queueStore = CaptureQueueStore(File(tmp.root, "queue"), availableBytesProvider = { 128L * 1024 * 1024 })
            val shotMeta = QueuedShotMeta(
                id = "shot-abc123",
                stockId = FilmStock.GOLD_200.id,
                grainLevel = GrainLevel.NORMAL.storageKey,
                width = 4,
                height = 4,
                i420Bytes = 24L,
                tonemapLogApplied = false,
                iso = 100,
                exposureNs = 1_000_000L,
                rotationDeg = 90,
                timestampMs = 1_797_552_000_000L,
                wbMode = WbPreset.AUTO.storageKey,
            )
            queueStore.enqueueYuv(
                shotMeta,
                YuvPlaneInput(ByteBuffer.allocate(16), 4, 1),
                YuvPlaneInput(ByteBuffer.allocate(4), 2, 1),
                YuvPlaneInput(ByteBuffer.allocate(4), 2, 1),
            )
            val mediaGateway = FakeMediaGateway(File(tmp.root, "dcim"))
            val galleryRepo = MediaStoreGalleryRepository(queueStore, mediaGateway, repoScope, testDispatcher)
            val coordinator = DevelopCoordinator(
                queueStore = queueStore,
                galleryRepository = galleryRepo,
                developer = object : ShotDeveloper {
                    override suspend fun developToTempJpeg(meta: QueuedShotMeta, i420File: File): File =
                        File(tmp.root, "dev.jpg").apply { writeBytes(byteArrayOf(1, 2, 3)) }
                },
                viewfinderGuard = ForegroundViewfinderGuard(),
                jobScheduler = object : DevelopJobScheduler {
                    override fun schedule() = Unit
                    override fun cancel() = Unit
                },
                scope = repoScope,
                ioDispatcher = testDispatcher,
            )
            val vm = CameraViewModel(
                settings = FakeCameraPrefs(),
                queueStore = queueStore,
                galleryRepository = galleryRepo,
                developCoordinator = coordinator,
                cameraGateway = FakeCameraGateway(),
                ioDispatcher = testDispatcher,
            )

            advanceUntilIdle()
            val queuedItem = vm.uiState.value.galleryItems.single() as GalleryItem.Queued
            vm.openGallery()
            vm.openPhotoViewer(queuedItem)
            advanceUntilIdle()

            assertEquals(CameraRoute.PhotoViewer(queuedItem.id, MediaStoreGalleryRepository.buildDisplayName(shotMeta.timestampMs, shotMeta.id)), vm.uiState.value.route)

            // Simulate development completing: MediaStore gains the developed row and queue deletes raw shot
            val developedName = MediaStoreGalleryRepository.buildDisplayName(shotMeta.timestampMs, shotMeta.id)
            mediaGateway.developed.add(
                GalleryItem.Developed(
                    id = "media:99",
                    contentUri = "content://media/99",
                    displayName = developedName,
                    timestampMs = shotMeta.timestampMs,
                    width = 4,
                    height = 4,
                    stockLabel = "Gold 200",
                ),
            )
            galleryRepo.refreshDeveloped()
            queueStore.deleteShot(shotMeta.id)
            advanceUntilIdle()

            assertEquals(CameraRoute.PhotoViewer("media:99", null), vm.uiState.value.route)

            // Deleting developed item pops PhotoViewer cleanly back to Gallery
            vm.deleteGalleryItem(vm.uiState.value.galleryItems.single())
            advanceUntilIdle()
            assertEquals(CameraRoute.Gallery, vm.uiState.value.route)
        } finally {
            repoScope.cancel()
        }
    }

    @Test
    fun `navigateBack closes stock picker before popping routes`() = runTest(testDispatcher) {
        val repoScope = CoroutineScope(SupervisorJob() + testDispatcher)
        try {
            val queueStore = CaptureQueueStore(File(tmp.root, "queue2"), availableBytesProvider = { 128L * 1024 * 1024 })
            val galleryRepo = MediaStoreGalleryRepository(queueStore, FakeMediaGateway(File(tmp.root, "dcim")), repoScope, testDispatcher)
            val coordinator = DevelopCoordinator(
                queueStore = queueStore,
                galleryRepository = galleryRepo,
                developer = object : ShotDeveloper {
                    override suspend fun developToTempJpeg(meta: QueuedShotMeta, i420File: File): File = File(tmp.root, "x.jpg")
                },
                viewfinderGuard = ForegroundViewfinderGuard(),
                jobScheduler = object : DevelopJobScheduler {
                    override fun schedule() = Unit
                    override fun cancel() = Unit
                },
                scope = repoScope,
                ioDispatcher = testDispatcher,
            )
            val vm = CameraViewModel(
                settings = FakeCameraPrefs(),
                queueStore = queueStore,
                galleryRepository = galleryRepo,
                developCoordinator = coordinator,
                cameraGateway = FakeCameraGateway(),
                ioDispatcher = testDispatcher,
            )

            vm.openStockPicker()
            advanceUntilIdle()
            assertTrue(vm.uiState.value.isStockPickerOpen)
            assertTrue(vm.navigateBack())
            advanceUntilIdle()
            assertFalse(vm.uiState.value.isStockPickerOpen)
            assertEquals(CameraRoute.Viewfinder, vm.uiState.value.route)
            assertFalse(vm.navigateBack())
        } finally {
            repoScope.cancel()
        }
    }

    @Test
    fun `capture guards block unready states and failure message auto-clears`() = runTest(testDispatcher) {
        val repoScope = CoroutineScope(SupervisorJob() + testDispatcher)
        try {
            val queueStore = CaptureQueueStore(File(tmp.root, "q_cap"), availableBytesProvider = { 128L * 1024 * 1024 })
            val galleryRepo = MediaStoreGalleryRepository(queueStore, FakeMediaGateway(File(tmp.root, "dcim_cap")), repoScope, testDispatcher)
            val coordinator = DevelopCoordinator(
                queueStore = queueStore,
                galleryRepository = galleryRepo,
                developer = object : ShotDeveloper {
                    override suspend fun developToTempJpeg(meta: QueuedShotMeta, i420File: File): File = File(tmp.root, "x.jpg")
                },
                viewfinderGuard = ForegroundViewfinderGuard(),
                jobScheduler = object : DevelopJobScheduler {
                    override fun schedule() = Unit
                    override fun cancel() = Unit
                },
                scope = repoScope,
                ioDispatcher = testDispatcher,
            )
            val gateway = FakeCameraGateway()
            gateway.captureResult = Result.failure(IllegalStateException("Sensor busy"))
            val vm = CameraViewModel(
                settings = FakeCameraPrefs(),
                queueStore = queueStore,
                galleryRepository = galleryRepo,
                developCoordinator = coordinator,
                cameraGateway = gateway,
                ioDispatcher = testDispatcher,
            )

            // 1. Permission DENIED blocks capture
            vm.triggerCapture()
            advanceUntilIdle()
            assertEquals(0, gateway.captureCalls)
            assertEquals(0, vm.uiState.value.captureFlashCounter)

            // 2. Camera CLOSED blocks capture even when permission GRANTED
            vm.setPermissionState(CameraPermissionState.GRANTED)
            gateway._state.value = CameraState.CLOSED
            vm.triggerCapture()
            advanceUntilIdle()
            assertEquals(0, gateway.captureCalls)

            // 3. Stock picker open blocks capture
            gateway._state.value = CameraState.OPEN
            vm.openStockPicker()
            vm.triggerCapture()
            advanceUntilIdle()
            assertEquals(0, gateway.captureCalls)
            vm.dismissStockPicker()

            // 4. Non-Viewfinder route blocks capture
            vm.openGallery()
            vm.triggerCapture()
            advanceUntilIdle()
            assertEquals(0, gateway.captureCalls)
            vm.navigateBack()

            // 5. Ready on Viewfinder fires capture, increments counter, shows failure and auto-clears
            vm.triggerCapture()
            testDispatcher.scheduler.runCurrent()
            assertEquals(1, vm.uiState.value.captureFlashCounter)
            assertEquals(1, gateway.captureCalls)
            assertEquals("Sensor busy", vm.uiState.value.statusMessage)

            advanceTimeBy(2_500L)
            testDispatcher.scheduler.runCurrent()
            assertEquals(null, vm.uiState.value.statusMessage)
        } finally {
            repoScope.cancel()
        }
    }

    @Test
    fun `parameter setters immediately push non-stale params to cameraGateway`() = runTest(testDispatcher) {
        val repoScope = CoroutineScope(SupervisorJob() + testDispatcher)
        try {
            val queueStore = CaptureQueueStore(File(tmp.root, "q_params"), availableBytesProvider = { 128L * 1024 * 1024 })
            val galleryRepo = MediaStoreGalleryRepository(queueStore, FakeMediaGateway(File(tmp.root, "dcim_params")), repoScope, testDispatcher)
            val coordinator = DevelopCoordinator(
                queueStore = queueStore,
                galleryRepository = galleryRepo,
                developer = object : ShotDeveloper {
                    override suspend fun developToTempJpeg(meta: QueuedShotMeta, i420File: File): File = File(tmp.root, "x.jpg")
                },
                viewfinderGuard = ForegroundViewfinderGuard(),
                jobScheduler = object : DevelopJobScheduler {
                    override fun schedule() = Unit
                    override fun cancel() = Unit
                },
                scope = repoScope,
                ioDispatcher = testDispatcher,
            )
            val gateway = FakeCameraGateway()
            val vm = CameraViewModel(
                settings = FakeCameraPrefs(),
                queueStore = queueStore,
                galleryRepository = galleryRepo,
                developCoordinator = coordinator,
                cameraGateway = gateway,
                ioDispatcher = testDispatcher,
            )

            // Do NOT advance coroutines between updates — verify fresh values come straight from settings flows
            vm.cycleFlashMode()
            vm.cycleEvBias()
            vm.setGrainLevel(GrainLevel.STRONG)
            vm.setWbPreset(WbPreset.TUNGSTEN)

            assertEquals(4, gateway.previewParamUpdates.size)
            assertEquals(FlashMode.AUTO, gateway.previewParamUpdates[0].flashMode)
            assertEquals(EvBias.PLUS_HALF, gateway.previewParamUpdates[1].evBias)
            assertEquals(GrainLevel.STRONG, gateway.previewParamUpdates[2].grainLevel)
            assertEquals(WbPreset.TUNGSTEN, gateway.previewParamUpdates[3].wbPreset)
            assertEquals(FlashMode.AUTO, gateway.previewParamUpdates[3].flashMode)
            assertEquals(EvBias.PLUS_HALF, gateway.previewParamUpdates[3].evBias)
        } finally {
            repoScope.cancel()
        }
    }

    @Test
    fun `deleteGalleryItem handles Queued and Developed consent retry PermissionDenied and Failed`() = runTest(testDispatcher) {
        val repoScope = CoroutineScope(SupervisorJob() + testDispatcher)
        try {
            val queueStore = CaptureQueueStore(File(tmp.root, "q_delvm"), availableBytesProvider = { 128L * 1024 * 1024 })
            val mediaGateway = FakeMediaGateway(File(tmp.root, "dcim_delvm"))
            val galleryRepo = MediaStoreGalleryRepository(queueStore, mediaGateway, repoScope, testDispatcher)
            val coordinator = DevelopCoordinator(
                queueStore = queueStore,
                galleryRepository = galleryRepo,
                developer = object : ShotDeveloper {
                    override suspend fun developToTempJpeg(meta: QueuedShotMeta, i420File: File): File = File(tmp.root, "x.jpg")
                },
                viewfinderGuard = ForegroundViewfinderGuard(),
                jobScheduler = object : DevelopJobScheduler {
                    override fun schedule() = Unit
                    override fun cancel() = Unit
                },
                scope = repoScope,
                ioDispatcher = testDispatcher,
            )
            val vm = CameraViewModel(
                settings = FakeCameraPrefs(),
                queueStore = queueStore,
                galleryRepository = galleryRepo,
                developCoordinator = coordinator,
                cameraGateway = FakeCameraGateway(),
                ioDispatcher = testDispatcher,
            )

            val meta = QueuedShotMeta("q-1", "gold200", "normal", 4, 4, 24L, false, 100, 1000L, 0, 1000L, "auto")
            queueStore.enqueueYuv(
                meta,
                YuvPlaneInput(ByteBuffer.allocate(16), 4, 1),
                YuvPlaneInput(ByteBuffer.allocate(4), 2, 1),
                YuvPlaneInput(ByteBuffer.allocate(4), 2, 1),
            )
            advanceUntilIdle()
            val queued = vm.uiState.value.galleryItems.filterIsInstance<GalleryItem.Queued>().single()
            vm.deleteGalleryItem(queued)
            advanceUntilIdle()
            assertEquals(0, queueStore.pendingCount)

            val dev = GalleryItem.Developed("media:10", "content://media/10", "FILM_10.jpg", 2000L, 4, 4)
            mediaGateway.developed.add(dev)
            galleryRepo.refreshDeveloped()
            advanceUntilIdle()

            // RequiresUserConsent -> granted retries delete and succeeds
            val appCtx = ApplicationProvider.getApplicationContext<Application>()
            val sender = PendingIntent.getActivity(appCtx, 0, Intent(), PendingIntent.FLAG_IMMUTABLE).intentSender
            var attempts = 0
            mediaGateway.deleteResultProvider = {
                attempts++
                if (attempts == 1) DeleteMediaResult.RequiresUserConsent(sender) else DeleteMediaResult.Deleted
            }
            vm.deleteGalleryItem(dev)
            testDispatcher.scheduler.runCurrent()
            vm.onDeleteConsentResult(granted = true)
            testDispatcher.scheduler.runCurrent()
            assertEquals(2, attempts)
            assertEquals(listOf("content://media/10", "content://media/10"), mediaGateway.deletedUris)

            // PermissionDenied shows status message
            mediaGateway.deleteResultProvider = { DeleteMediaResult.PermissionDenied }
            vm.deleteGalleryItem(dev)
            testDispatcher.scheduler.runCurrent()
            assertEquals("Storage permission required to delete", vm.uiState.value.statusMessage)

            // Failed shows error message
            mediaGateway.deleteResultProvider = { DeleteMediaResult.Failed("I/O error") }
            vm.deleteGalleryItem(dev)
            testDispatcher.scheduler.runCurrent()
            assertEquals("I/O error", vm.uiState.value.statusMessage)
        } finally {
            repoScope.cancel()
        }
    }

    @Test
    fun `nested settings returnTo preserves origin route through font picker and dev settings`() = runTest(testDispatcher) {
        val repoScope = CoroutineScope(SupervisorJob() + testDispatcher)
        try {
            val queueStore = CaptureQueueStore(File(tmp.root, "q_nav"), availableBytesProvider = { 128L * 1024 * 1024 })
            val galleryRepo = MediaStoreGalleryRepository(queueStore, FakeMediaGateway(File(tmp.root, "dcim_nav")), repoScope, testDispatcher)
            val coordinator = DevelopCoordinator(
                queueStore = queueStore,
                galleryRepository = galleryRepo,
                developer = object : ShotDeveloper {
                    override suspend fun developToTempJpeg(meta: QueuedShotMeta, i420File: File): File = File(tmp.root, "x.jpg")
                },
                viewfinderGuard = ForegroundViewfinderGuard(),
                jobScheduler = object : DevelopJobScheduler {
                    override fun schedule() = Unit
                    override fun cancel() = Unit
                },
                scope = repoScope,
                ioDispatcher = testDispatcher,
            )
            val vm = CameraViewModel(
                settings = FakeCameraPrefs(),
                queueStore = queueStore,
                galleryRepository = galleryRepo,
                developCoordinator = coordinator,
                cameraGateway = FakeCameraGateway(),
                ioDispatcher = testDispatcher,
            )

            vm.openGallery()
            vm.openSettings()
            testDispatcher.scheduler.runCurrent()
            assertEquals(CameraRoute.Settings(CameraRoute.Gallery), vm.uiState.value.route)

            vm.openAppearanceSettings()
            testDispatcher.scheduler.runCurrent()
            assertEquals(CameraRoute.AppearanceSettings(CameraRoute.Gallery), vm.uiState.value.route)
            assertEquals(
                CameraRoute.Settings(CameraRoute.Gallery),
                resolveCameraRouteParent(CameraRoute.AppearanceSettings(CameraRoute.Gallery)),
            )
            assertTrue(vm.navigateBack())
            testDispatcher.scheduler.runCurrent()
            assertEquals(CameraRoute.Settings(CameraRoute.Gallery), vm.uiState.value.route)

            vm.openUiFontPicker()
            testDispatcher.scheduler.runCurrent()
            assertEquals(CameraRoute.UiFontPicker(CameraRoute.Gallery), vm.uiState.value.route)
            assertTrue(vm.navigateBack())
            testDispatcher.scheduler.runCurrent()
            assertEquals(CameraRoute.Settings(CameraRoute.Gallery), vm.uiState.value.route)

            vm.openDevSettings()
            testDispatcher.scheduler.runCurrent()
            assertEquals(CameraRoute.DevSettings(CameraRoute.Gallery), vm.uiState.value.route)
            assertTrue(vm.navigateBack())
            testDispatcher.scheduler.runCurrent()
            assertEquals(CameraRoute.Settings(CameraRoute.Gallery), vm.uiState.value.route)

            assertTrue(vm.navigateBack())
            testDispatcher.scheduler.runCurrent()
            assertEquals(CameraRoute.Gallery, vm.uiState.value.route)
        } finally {
            repoScope.cancel()
        }
    }

    @Test
    fun `raw capture toggle, storage stats refresh, and clearRawCaptures update state`() = runTest(testDispatcher) {
        val repoScope = CoroutineScope(SupervisorJob() + testDispatcher)
        try {
            val queueStore = CaptureQueueStore(File(tmp.root, "q_rawvm"), availableBytesProvider = { 128L * 1024 * 1024 })
            val galleryRepo = MediaStoreGalleryRepository(queueStore, FakeMediaGateway(File(tmp.root, "dcim_rawvm")), repoScope, testDispatcher)
            val rawStore = RawCaptureArchiveStore(
                rawDir = File(tmp.root, "raw_vm"),
                availableBytesProvider = { 128L * 1024 * 1024 },
            )
            val srcFile = File(tmp.root, "shot.i420").apply { writeBytes(ByteArray(24) { 4 }) }
            val meta = QueuedShotMeta("raw-vm-1", "gold200", "normal", 4, 4, 24L, true, 100, 1000L, 0, 1_797_552_000_000L, "auto")
            assertTrue(rawStore.archive(meta, srcFile))

            val coordinator = DevelopCoordinator(
                queueStore = queueStore,
                galleryRepository = galleryRepo,
                developer = object : ShotDeveloper {
                    override suspend fun developToTempJpeg(meta: QueuedShotMeta, i420File: File): File = File(tmp.root, "x.jpg")
                },
                viewfinderGuard = ForegroundViewfinderGuard(),
                jobScheduler = object : DevelopJobScheduler {
                    override fun schedule() = Unit
                    override fun cancel() = Unit
                },
                scope = repoScope,
                ioDispatcher = testDispatcher,
            )
            val vm = CameraViewModel(
                settings = FakeCameraPrefs(),
                queueStore = queueStore,
                galleryRepository = galleryRepo,
                developCoordinator = coordinator,
                cameraGateway = FakeCameraGateway(),
                ioDispatcher = testDispatcher,
                rawCaptureArchiveStore = rawStore,
            )

            assertFalse(vm.uiState.value.keepRawCaptures)
            vm.setKeepRawCaptures(true)
            advanceUntilIdle()
            assertTrue(vm.uiState.value.keepRawCaptures)

            vm.setKeepRawCaptures(false)
            advanceUntilIdle()
            assertFalse(vm.uiState.value.keepRawCaptures)

            vm.refreshStorageStats()
            advanceUntilIdle()
            assertEquals(1, vm.uiState.value.rawCaptureCount)
            assertTrue(vm.uiState.value.rawCaptureTotalBytes > 0L)
            assertTrue(vm.uiState.value.rawCaptureSummary.startsWith("1 saved · "))

            // Overlap refreshStorageStats() and clearRawCaptures(): clear must win cleanly
            vm.refreshStorageStats()
            vm.clearRawCaptures()
            advanceUntilIdle()
            assertEquals(0, vm.uiState.value.rawCaptureCount)
            assertEquals(0L, vm.uiState.value.rawCaptureTotalBytes)
            assertEquals("0 saved · 0.0 MB", vm.uiState.value.rawCaptureSummary)

            // Verify null rawCaptureArchiveStore stays safe on refresh & clear
            val vmNoRaw = CameraViewModel(
                settings = FakeCameraPrefs(),
                queueStore = queueStore,
                galleryRepository = galleryRepo,
                developCoordinator = coordinator,
                cameraGateway = FakeCameraGateway(),
                ioDispatcher = testDispatcher,
                rawCaptureArchiveStore = null,
            )
            vmNoRaw.refreshStorageStats()
            vmNoRaw.clearRawCaptures()
            advanceUntilIdle()
            assertEquals(0, vmNoRaw.uiState.value.rawCaptureCount)
            assertEquals(0L, vmNoRaw.uiState.value.rawCaptureTotalBytes)
            assertEquals("0 saved · 0.0 MB", vmNoRaw.uiState.value.rawCaptureSummary)
        } finally {
            repoScope.cancel()
        }
    }
}
