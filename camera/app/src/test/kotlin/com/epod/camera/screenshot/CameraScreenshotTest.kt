package com.epod.camera.screenshot

import android.app.Application
import android.graphics.Bitmap
import android.graphics.Color
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import com.epod.camera.model.EvBias
import com.epod.camera.model.FilmStock
import com.epod.camera.model.FlashMode
import com.epod.camera.model.GalleryItem
import com.epod.camera.model.GrainLevel
import com.epod.camera.model.QueuedShotMeta
import com.epod.camera.model.WbPreset
import com.epod.camera.ui.CameraPermissionState
import com.epod.camera.ui.CameraSettingsScreen
import com.epod.camera.ui.GalleryScreen
import com.epod.camera.ui.PhotoViewerScreen
import com.epod.camera.ui.StockPickerSheet
import com.epod.camera.ui.ViewfinderScreen
import com.epod.eink.system.LauncherIconStyle
import com.epod.eink.system.MuditaDisplayMode
import com.epod.eink.testutil.ComponentActivityTestWatcher
import com.epod.eink.testutil.prewarmBundledEInkFontsOnce
import com.epod.eink.ui.theme.DarkColorTheme
import com.epod.eink.ui.theme.EInkTheme
import com.epod.eink.ui.theme.LightColorTheme
import com.epod.eink.ui.theme.NightModeSetting
import com.github.takahirom.roborazzi.captureRoboImage
import java.util.Locale
import java.util.TimeZone
import org.junit.After
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.RuleChain
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], qualifiers = "w320dp-h533dp-hdpi", application = Application::class)
class CameraScreenshotTest {

    private val composeRule = createComposeRule()

    @get:Rule
    val ruleChain: RuleChain = RuleChain
        .outerRule(ComponentActivityTestWatcher())
        .around(composeRule)

    private lateinit var previousLocale: Locale
    private lateinit var previousTimeZone: TimeZone

    @Before
    fun setUp() {
        previousLocale = Locale.getDefault()
        previousTimeZone = TimeZone.getDefault()
        Locale.setDefault(Locale.US)
        TimeZone.setDefault(TimeZone.getTimeZone("UTC"))
        prewarmBundledEInkFontsOnce()
    }

    @After
    fun tearDown() {
        Locale.setDefault(previousLocale)
        TimeZone.setDefault(previousTimeZone)
    }

    private fun deterministicSampleBitmap(seed: Int, width: Int = 200, height: Int = 200): Bitmap {
        val bmp = Bitmap.createBitmap(width, height, Bitmap.Config.RGB_565)
        val pixels = IntArray(width * height)
        for (y in 0 until height) {
            for (x in 0 until width) {
                val v = ((x * 2 + y * 3 + seed * 47) % 200 + 30).coerceIn(0, 255)
                pixels[y * width + x] = Color.rgb(v, v, v)
            }
        }
        bmp.setPixels(pixels, 0, width, 0, 0, width, height)
        return bmp
    }

    private fun sampleGalleryItems(count: Int = 15): List<GalleryItem> {
        val baseTs = 1_797_552_000_000L
        return (0 until count).map { idx ->
            if (idx == 0) {
                GalleryItem.Queued(
                    meta = QueuedShotMeta(
                        id = "shot-0",
                        stockId = FilmStock.TRIX_400.id,
                        grainLevel = GrainLevel.NORMAL.storageKey,
                        width = 640,
                        height = 480,
                        i420Bytes = 460_800L,
                        tonemapLogApplied = true,
                        iso = 400,
                        exposureNs = 10_000_000L,
                        rotationDeg = 90,
                        timestampMs = baseTs,
                        wbMode = WbPreset.AUTO.storageKey,
                    ),
                    thumbPath = null,
                )
            } else {
                GalleryItem.Developed(
                    id = "media:$idx",
                    contentUri = "content://media/external/images/media/$idx",
                    displayName = "FILM_20261218_00000${idx}.jpg",
                    timestampMs = baseTs - idx * 60_000L,
                    width = 2448,
                    height = 3264,
                    stockLabel = FilmStock.entries[idx % FilmStock.entries.size].displayName,
                )
            }
        }
    }

    private fun renderViewfinder(
        nightMode: Boolean = false,
        nonEInkMode: Boolean = false,
        uiFontScalePercent: Int = 100,
        pendingCount: Int = 0,
        isDeveloping: Boolean = false,
        permissionState: CameraPermissionState = CameraPermissionState.GRANTED,
        stock: FilmStock = FilmStock.GOLD_200,
        flashMode: FlashMode = FlashMode.OFF,
        evBias: EvBias = EvBias.ZERO,
        latestGalleryItem: GalleryItem? = null,
        thumbnailBitmap: Bitmap? = null,
    ) {
        composeRule.setContent {
            EInkTheme(
                nightMode = nightMode,
                nonEInkMode = nonEInkMode,
                uiFontScalePercent = uiFontScalePercent,
            ) {
                ViewfinderScreen(
                    stock = stock,
                    flashMode = flashMode,
                    evBias = evBias,
                    pendingCount = pendingCount,
                    permissionState = permissionState,
                    isCameraReady = permissionState == CameraPermissionState.GRANTED,
                    isCapturing = false,
                    captureFlashCounter = 0,
                    statusMessage = null,
                    onCycleFlash = {},
                    onCycleEv = {},
                    onOpenSettings = {},
                    onOpenGallery = {},
                    onShutterClick = {},
                    onOpenStockPicker = {},
                    onRetryPermission = {},
                    onOpenAppSettings = {},
                    isDeveloping = isDeveloping,
                    latestGalleryItem = latestGalleryItem,
                    cachedThumbnailLookup = { thumbnailBitmap },
                    thumbnailLoader = { thumbnailBitmap },
                    previewContent = { mod ->
                        Box(modifier = mod.background(androidx.compose.ui.graphics.Color(0xFF3A3A3A)))
                    },
                )
            }
        }
        composeRule.waitForIdle()
    }

    @Test
    fun viewfinder_einkDay() {
        renderViewfinder()
        composeRule.onRoot().captureRoboImage()
    }

    @Test
    fun viewfinder_einkNight() {
        renderViewfinder(nightMode = true)
        composeRule.onRoot().captureRoboImage()
    }

    @Test
    fun viewfinder_tonalDay() {
        renderViewfinder(nonEInkMode = true)
        composeRule.onRoot().captureRoboImage()
    }

    @Test
    fun viewfinder_largeScale140_einkDay() {
        val sampleItem = sampleGalleryItems(2)[1]
        val thumb = deterministicSampleBitmap(5)
        renderViewfinder(
            uiFontScalePercent = 140,
            pendingCount = 3,
            flashMode = FlashMode.AUTO,
            evBias = EvBias.PLUS_HALF,
            latestGalleryItem = sampleItem,
            thumbnailBitmap = thumb,
        )
        composeRule.onRoot().captureRoboImage()
    }

    @Test
    fun viewfinder_pendingAndThumbnail_einkDay() {
        val sampleItem = sampleGalleryItems(2)[1]
        val thumb = deterministicSampleBitmap(2)
        renderViewfinder(
            pendingCount = 4,
            flashMode = FlashMode.AUTO,
            evBias = EvBias.PLUS_HALF,
            stock = FilmStock.CLASSIC_CHROME,
            latestGalleryItem = sampleItem,
            thumbnailBitmap = thumb,
        )
        composeRule.onRoot().captureRoboImage()
    }

    @Test
    fun viewfinder_permissionDenied_einkDay() {
        renderViewfinder(permissionState = CameraPermissionState.DENIED)
        composeRule.onRoot().captureRoboImage()
    }

    @Test
    fun viewfinder_permissionPermanentlyDenied_einkDay() {
        renderViewfinder(permissionState = CameraPermissionState.PERMANENTLY_DENIED)
        composeRule.onRoot().captureRoboImage()
    }

    @Test
    fun stockPicker_einkDay() {
        composeRule.setContent {
            EInkTheme(nightMode = false) {
                Box(modifier = Modifier.fillMaxSize()) {
                    ViewfinderScreen(
                        stock = FilmStock.GOLD_200,
                        flashMode = FlashMode.OFF,
                        evBias = EvBias.ZERO,
                        pendingCount = 1,
                        permissionState = CameraPermissionState.GRANTED,
                        isCameraReady = true,
                        isCapturing = false,
                        captureFlashCounter = 0,
                        statusMessage = null,
                        onCycleFlash = {},
                        onCycleEv = {},
                        onOpenSettings = {},
                        onOpenGallery = {},
                        onShutterClick = {},
                        onOpenStockPicker = {},
                        onRetryPermission = {},
                        onOpenAppSettings = {},
                    )
                    StockPickerSheet(
                        visible = true,
                        selectedStock = FilmStock.GOLD_200,
                        onSelectStock = {},
                        onDismiss = {},
                    )
                }
            }
        }
        composeRule.waitForIdle()
        composeRule.onRoot().captureRoboImage()
    }

    @Test
    fun stockPicker_tonalDay() {
        composeRule.setContent {
            EInkTheme(nightMode = false, nonEInkMode = true) {
                Box(modifier = Modifier.fillMaxSize()) {
                    StockPickerSheet(
                        visible = true,
                        selectedStock = FilmStock.CLASSIC_CHROME,
                        onSelectStock = {},
                        onDismiss = {},
                    )
                }
            }
        }
        composeRule.waitForIdle()
        composeRule.onRoot().captureRoboImage()
    }

    @Test
    fun stockPicker_largeScale140_einkDay() {
        composeRule.setContent {
            EInkTheme(nightMode = false, uiFontScalePercent = 140) {
                Box(modifier = Modifier.fillMaxSize()) {
                    StockPickerSheet(
                        visible = true,
                        selectedStock = FilmStock.TRIX_400,
                        onSelectStock = {},
                        onDismiss = {},
                    )
                }
            }
        }
        composeRule.waitForIdle()
        composeRule.onRoot().captureRoboImage()
    }

    @Test
    fun gallery_empty_einkDay() {
        composeRule.setContent {
            EInkTheme(nightMode = false) {
                GalleryScreen(
                    items = emptyList(),
                    nonEInkMode = false,
                    cachedThumbnailLookup = { null },
                    thumbnailLoader = { null },
                    onBack = {},
                    onSelectItem = {},
                )
            }
        }
        composeRule.waitForIdle()
        composeRule.onRoot().captureRoboImage()
    }

    @Test
    fun gallery_multiPageAndQueued_einkDay() {
        val items = sampleGalleryItems(15)
        val thumbs = items.mapIndexed { idx, item -> item.id to deterministicSampleBitmap(idx + 1) }.toMap()
        composeRule.setContent {
            EInkTheme(nightMode = false) {
                GalleryScreen(
                    items = items,
                    nonEInkMode = false,
                    cachedThumbnailLookup = { thumbs[it.id] },
                    thumbnailLoader = { thumbs[it.id] },
                    onBack = {},
                    onSelectItem = {},
                )
            }
        }
        composeRule.waitForIdle()
        composeRule.onRoot().captureRoboImage()
    }

    @Test
    fun gallery_einkNight() {
        val items = sampleGalleryItems(6)
        val thumbs = items.mapIndexed { idx, item -> item.id to deterministicSampleBitmap(idx + 1) }.toMap()
        composeRule.setContent {
            EInkTheme(nightMode = true) {
                GalleryScreen(
                    items = items,
                    nonEInkMode = false,
                    cachedThumbnailLookup = { thumbs[it.id] },
                    thumbnailLoader = { thumbs[it.id] },
                    onBack = {},
                    onSelectItem = {},
                )
            }
        }
        composeRule.waitForIdle()
        composeRule.onRoot().captureRoboImage()
    }

    @Test
    fun gallery_tonalDay() {
        val items = sampleGalleryItems(9)
        val thumbs = items.mapIndexed { idx, item -> item.id to deterministicSampleBitmap(idx + 1) }.toMap()
        composeRule.setContent {
            EInkTheme(nightMode = false, nonEInkMode = true) {
                GalleryScreen(
                    items = items,
                    nonEInkMode = true,
                    cachedThumbnailLookup = { thumbs[it.id] },
                    thumbnailLoader = { thumbs[it.id] },
                    onBack = {},
                    onSelectItem = {},
                )
            }
        }
        composeRule.waitForIdle()
        composeRule.onRoot().captureRoboImage()
    }

    @Test
    fun gallery_largeScale140_einkDay() {
        val items = sampleGalleryItems(14)
        val thumbs = items.mapIndexed { idx, item -> item.id to deterministicSampleBitmap(idx + 1) }.toMap()
        composeRule.setContent {
            EInkTheme(nightMode = false, uiFontScalePercent = 140) {
                GalleryScreen(
                    items = items,
                    nonEInkMode = false,
                    cachedThumbnailLookup = { thumbs[it.id] },
                    thumbnailLoader = { thumbs[it.id] },
                    onBack = {},
                    onSelectItem = {},
                )
            }
        }
        composeRule.waitForIdle()
        composeRule.onRoot().captureRoboImage()
    }

    @Test
    fun photoViewer_einkDay() {
        val item = sampleGalleryItems(2)[1]
        val preview = deterministicSampleBitmap(7, 360, 480)
        composeRule.setContent {
            EInkTheme(nightMode = false) {
                PhotoViewerScreen(
                    item = item,
                    cachedPreviewLookup = { preview },
                    previewLoader = { preview },
                    onBack = {},
                    onDeleteConfirmed = {},
                )
            }
        }
        composeRule.waitForIdle()
        composeRule.onRoot().captureRoboImage()
    }

    @Test
    fun photoViewer_deleteConfirm_einkDay() {
        val item = sampleGalleryItems(2)[1]
        val preview = deterministicSampleBitmap(7, 360, 480)
        composeRule.setContent {
            EInkTheme(nightMode = false) {
                PhotoViewerScreen(
                    item = item,
                    cachedPreviewLookup = { preview },
                    previewLoader = { preview },
                    onBack = {},
                    onDeleteConfirmed = {},
                )
            }
        }
        composeRule.waitForIdle()
        composeRule.onNodeWithContentDescription("Delete photo").performClick()
        composeRule.waitForIdle()
        composeRule.onRoot().captureRoboImage()
    }

    @Test
    fun photoViewer_largeScale140_einkDay() {
        val item = sampleGalleryItems(1).first()
        val preview = deterministicSampleBitmap(3, 360, 480)
        composeRule.setContent {
            EInkTheme(nightMode = false, uiFontScalePercent = 140) {
                PhotoViewerScreen(
                    item = item,
                    cachedPreviewLookup = { preview },
                    previewLoader = { preview },
                    onBack = {},
                    onDeleteConfirmed = {},
                )
            }
        }
        composeRule.waitForIdle()
        composeRule.onRoot().captureRoboImage()
    }

    @Test
    fun settings_einkDay() {
        renderSettings(nightMode = false, pendingCount = 0)
        composeRule.onNodeWithText("ACCOUNT").assertDoesNotExist()
        composeRule.onNodeWithText("Sign Out").assertDoesNotExist()
        composeRule.onRoot().captureRoboImage()
    }

    @Test
    fun settings_einkNight() {
        renderSettings(nightMode = true, pendingCount = 2)
        composeRule.onRoot().captureRoboImage()
    }

    @Test
    fun settings_pendingQueue_einkDay() {
        renderSettings(nightMode = false, pendingCount = 5)
        composeRule.onRoot().captureRoboImage()
    }

    @Test
    fun settings_largeScale140_einkDay() {
        renderSettings(nightMode = false, uiFontScalePercent = 140, pendingCount = 2)
        composeRule.onRoot().captureRoboImage()
    }

    @Test
    fun settings_tonalDay() {
        renderSettings(nightMode = false, nonEInkMode = true, pendingCount = 1)
        composeRule.onRoot().captureRoboImage()
    }

    private fun renderSettings(
        nightMode: Boolean,
        nonEInkMode: Boolean = false,
        uiFontScalePercent: Int = 100,
        pendingCount: Int = 0,
    ) {
        composeRule.setContent {
            EInkTheme(
                nightMode = nightMode,
                nonEInkMode = nonEInkMode,
                uiFontScalePercent = uiFontScalePercent,
            ) {
                CameraSettingsScreen(
                    nightModeSetting = if (nightMode) NightModeSetting.ON else NightModeSetting.OFF,
                    nonEInkMode = nonEInkMode,
                    lightColorTheme = LightColorTheme.WHITE,
                    darkColorTheme = DarkColorTheme.BLACK,
                    muditaDisplayMode = MuditaDisplayMode.CLEAR,
                    darkAppIcon = false,
                    launcherIconStyle = LauncherIconStyle.WHITE,
                    uiFontSummary = "Lato",
                    customFontFolderLabel = null,
                    isScanningCustomFonts = false,
                    pendingCount = pendingCount,
                    isDeveloping = false,
                    grainLevel = GrainLevel.NORMAL,
                    wbPreset = WbPreset.AUTO,
                    onBack = {},
                    onSetNightModeSetting = {},
                    onSetNonEInkMode = {},
                    onSetMuditaDisplayMode = {},
                    onSetLightColorTheme = {},
                    onSetDarkColorTheme = {},
                    onSetDarkAppIcon = {},
                    onSetLauncherIconStyle = {},
                    onOpenUiFontPicker = {},
                    onPickFontFolder = {},
                    onRescanFontFolder = {},
                    onClearFontFolder = {},
                    onDevelopNow = {},
                    onSetGrainLevel = {},
                    onSetWbPreset = {},
                    onOpenDevSettings = {},
                )
            }
        }
        composeRule.waitForIdle()
    }
}
