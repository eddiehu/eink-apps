package com.epod.camera.ui

import android.util.Size
import com.epod.camera.camera.CameraCaptureGateway
import com.epod.camera.camera.CameraState
import com.epod.camera.camera.CaptureParams
import com.epod.camera.data.CameraPreferences
import com.epod.camera.data.CaptureQueueStore
import com.epod.camera.data.DeleteMediaResult
import com.epod.camera.data.ExistingMediaRow
import com.epod.camera.data.MediaStoreGalleryRepository
import com.epod.camera.data.MediaStoreGateway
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
        private val _grid = MutableStateFlow(false)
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

        override val stockFlow = _stock.asStateFlow()
        override val flashModeFlow = _flash.asStateFlow()
        override val evBiasFlow = _ev.asStateFlow()
        override val grainLevelFlow = _grain.asStateFlow()
        override val wbPresetFlow = _wb.asStateFlow()
        override val gridEnabledFlow = _grid.asStateFlow()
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
        override fun setGridEnabled(enabled: Boolean) { _grid.value = enabled }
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
    }

    private class FakeCameraGateway : CameraCaptureGateway {
        private val _state = MutableStateFlow(CameraState.OPEN)
        private val _size = MutableStateFlow(Size(640, 480))
        private val _err = MutableStateFlow<String?>(null)
        override val stateFlow: StateFlow<CameraState> = _state.asStateFlow()
        override val selectedPreviewSizeFlow: StateFlow<Size> = _size.asStateFlow()
        override val lastErrorFlow: StateFlow<String?> = _err.asStateFlow()
        override fun updatePreviewParams(params: CaptureParams) = Unit
        override suspend fun captureStill(params: CaptureParams): Result<QueuedShotMeta> =
            Result.failure(IllegalStateException("unused"))
    }

    private class FakeMediaGateway(private val legacyDir: File) : MediaStoreGateway {
        override val sdkInt: Int = 31
        val developed = mutableListOf<GalleryItem.Developed>()
        override fun queryDeveloped(): List<GalleryItem.Developed> = developed.toList()
        override fun findByDisplayName(displayName: String): List<ExistingMediaRow> = emptyList()
        override fun insertPendingJpeg(displayName: String, timestampMs: Long, width: Int, height: Int): String =
            "content://media/$displayName"
        override fun openOutputStream(uri: String): OutputStream = ByteArrayOutputStream()
        override fun markNotPending(uri: String, sizeBytes: Long) = Unit
        override fun deleteByUri(uri: String): DeleteMediaResult = DeleteMediaResult.Deleted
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
}
