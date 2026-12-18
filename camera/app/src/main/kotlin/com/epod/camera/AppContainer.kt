package com.epod.camera

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import com.epod.camera.camera.KompaktCameraController
import com.epod.camera.data.AndroidMediaStoreGateway
import com.epod.camera.data.CameraSettingsStore
import com.epod.camera.data.CaptureQueueStore
import com.epod.camera.data.GalleryArtworkLoader
import com.epod.camera.data.MediaStoreGalleryRepository
import com.epod.camera.data.RawCaptureArchiveStore
import com.epod.camera.processing.AndroidDevelopJobScheduler
import com.epod.camera.processing.DevelopCoordinator
import com.epod.camera.processing.FilmDevelopEngine
import com.epod.camera.processing.ForegroundViewfinderGuard
import com.epod.eink.artwork.MonochromeArtworkCache
import com.epod.eink.storage.EInkBootstrapAppearance
import com.epod.eink.system.LauncherIconManager
import com.epod.eink.system.MuditaDisplayMode
import com.epod.eink.ui.font.CustomFontStore
import com.epod.eink.ui.font.EInkFontCatalog
import com.epod.eink.ui.font.EInkFontWeight
import com.epod.eink.ui.font.prewarmComposeFontFamily
import com.epod.eink.ui.theme.DarkColorTheme
import com.epod.eink.ui.theme.LightColorTheme
import com.epod.eink.ui.theme.NightModeSetting
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

class AppContainer(context: Context) {
    private val appContext = context.applicationContext
    val appScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    private val prewarmStarted = AtomicBoolean(false)
    private val _isCoreReadyFlow = MutableStateFlow(false)
    val isCoreReadyFlow: StateFlow<Boolean> = _isCoreReadyFlow.asStateFlow()

    private val bootstrapAppearance = EInkBootstrapAppearance()
    val bootstrapNightModeFlow: StateFlow<NightModeSetting> = bootstrapAppearance.nightModeFlow
    val bootstrapNonEInkModeFlow: StateFlow<Boolean> = bootstrapAppearance.nonEInkModeFlow
    val bootstrapMuditaDisplayModeFlow: StateFlow<MuditaDisplayMode> =
        bootstrapAppearance.muditaDisplayModeFlow
    val bootstrapMuditaKompaktModeFlow: StateFlow<Boolean> =
        bootstrapAppearance.muditaKompaktModeFlow
    val bootstrapLightColorThemeFlow: StateFlow<LightColorTheme> = bootstrapAppearance.lightColorThemeFlow
    val bootstrapDarkColorThemeFlow: StateFlow<DarkColorTheme> = bootstrapAppearance.darkColorThemeFlow

    val settingsStore: CameraSettingsStore by lazy { CameraSettingsStore(appContext) }
    val customFontStore: CustomFontStore by lazy { CustomFontStore(appContext) }

    val captureQueueStore: CaptureQueueStore by lazy {
        CaptureQueueStore(queueDir = File(appContext.filesDir, "queue"))
    }

    val rawCaptureArchiveStore: RawCaptureArchiveStore by lazy {
        RawCaptureArchiveStore(
            rawDirProvider = {
                appContext.getExternalFilesDir("raw_captures")
                    ?: File(appContext.filesDir, "raw_captures")
            },
        )
    }

    val artworkCache: MonochromeArtworkCache by lazy {
        MonochromeArtworkCache(
            cacheDir = File(appContext.cacheDir, "gallery_artwork"),
            colorModeProvider = { settingsStore.nonEInkModeFlow.value },
            bitmapDecoder = { bytes ->
                val opts = BitmapFactory.Options().apply { inPreferredConfig = Bitmap.Config.RGB_565 }
                BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts)
            },
        )
    }

    val artworkLoader: GalleryArtworkLoader by lazy {
        GalleryArtworkLoader(
            context = appContext,
            cache = artworkCache,
        )
    }

    val galleryRepository: MediaStoreGalleryRepository by lazy {
        MediaStoreGalleryRepository(
            queueStore = captureQueueStore,
            gateway = AndroidMediaStoreGateway(appContext),
            scope = appScope,
        )
    }

    val developEngine: FilmDevelopEngine by lazy { FilmDevelopEngine(appContext) }
    val viewfinderGuard: ForegroundViewfinderGuard = ForegroundViewfinderGuard()

    val developCoordinator: DevelopCoordinator by lazy {
        DevelopCoordinator(
            queueStore = captureQueueStore,
            galleryRepository = galleryRepository,
            developer = developEngine,
            viewfinderGuard = viewfinderGuard,
            jobScheduler = AndroidDevelopJobScheduler(appContext),
            scope = appScope,
            shouldArchiveRaw = { settingsStore.keepRawCapturesFlow.value },
            onArchiveRaw = { meta, file -> rawCaptureArchiveStore.archive(meta, file) },
        )
    }

    val cameraController: KompaktCameraController by lazy {
        KompaktCameraController(
            context = appContext,
            queueStore = captureQueueStore,
        )
    }

    fun trimMemory(level: Int) {
        if (!isCoreReadyFlow.value) return
        artworkCache.trimMemory(level)
    }

    /**
     * Pre-warms preferences, launcher icon reconciliation, fonts, and capture queue recovery on
     * [Dispatchers.IO] so `Application.onCreate()` and Frame 1 never block on Main.
     */
    fun prewarmAsync() {
        if (!prewarmStarted.compareAndSet(false, true)) return
        appScope.launch(Dispatchers.IO) {
            try {
                val fontsWarm = launch { customFontStore.warmFromCache() }
                val queueWarm = launch { runCatching { captureQueueStore.recoverAndRefresh() } }
                settingsStore
                bootstrapAppearance.syncFrom(settingsStore)
                LauncherIconManager.reconcileOnStartup(appContext, settingsStore.launcherIconStyleFlow.value)
                fontsWarm.join()
                val uiSel = settingsStore.uiFontSelectionFlow.value
                val uiFamily = EInkFontCatalog.resolveOrFallback(
                    fontId = uiSel.fontId,
                    userFonts = customFontStore.state.value.userFonts,
                    fallbackId = EInkFontCatalog.DEFAULT_UI_FONT_ID,
                )
                prewarmComposeFontFamily(
                    family = uiFamily,
                    preferredWeight = EInkFontWeight.REGULAR,
                    context = appContext,
                )
                queueWarm.join()
                artworkCache
                galleryRepository
                developCoordinator
            } finally {
                _isCoreReadyFlow.value = true
            }
        }
    }
}
