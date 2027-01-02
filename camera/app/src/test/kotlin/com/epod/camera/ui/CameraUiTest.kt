package com.epod.camera.ui

import android.app.Application
import android.graphics.Bitmap
import android.graphics.Color
import android.view.Surface
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.hapticfeedback.HapticFeedback
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipeLeft
import com.epod.camera.camera.CameraConfigResolver
import com.epod.camera.model.EvBias
import com.epod.camera.model.FilmStock
import com.epod.camera.model.FlashMode
import com.epod.camera.model.GalleryItem
import com.epod.camera.model.GrainLevel
import com.epod.camera.model.WbPreset
import com.epod.eink.preview.KompaktPreviewMode
import com.epod.eink.system.LauncherIconStyle
import com.epod.eink.system.MuditaDisplayMode
import com.epod.eink.test.createKompaktComposeRule
import com.epod.eink.ui.components.EInkDevSettingsScreen
import com.epod.eink.ui.theme.DarkColorTheme
import com.epod.eink.ui.theme.EInkTheme
import com.epod.eink.ui.theme.LightColorTheme
import com.epod.eink.ui.theme.NightModeSetting
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w320dp-h533dp-hdpi", application = Application::class)
class CameraUiTest {

    @get:Rule
    val composeRule = createKompaktComposeRule()

    @Test
    fun `viewfinder cycles flash and EV and selects stock via StockPickerSheet`() {
        var flash by mutableStateOf(FlashMode.OFF)
        var ev by mutableStateOf(EvBias.ZERO)
        var stock by mutableStateOf(FilmStock.GOLD_200)
        var pickerOpen by mutableStateOf(false)

        composeRule.setContent {
            EInkTheme(nightMode = false) {
                Box(modifier = Modifier.fillMaxSize()) {
                    ViewfinderScreen(
                        stock = stock,
                        flashMode = flash,
                        evBias = ev,
                        pendingCount = 2,
                        permissionState = CameraPermissionState.GRANTED,
                        isCameraReady = true,
                        isCapturing = false,
                        captureFlashCounter = 0,
                        statusMessage = null,
                        onCycleFlash = { flash = flash.next() },
                        onCycleEv = { ev = ev.next() },
                        onOpenSettings = {},
                        onOpenGallery = {},
                        onShutterClick = {},
                        onOpenStockPicker = { pickerOpen = true },
                        onRetryPermission = {},
                        onOpenAppSettings = {},
                    )
                    StockPickerSheet(
                        visible = pickerOpen,
                        selectedStock = stock,
                        onSelectStock = {
                            stock = it
                            pickerOpen = false
                        },
                        onDismiss = { pickerOpen = false },
                    )
                }
            }
        }

        composeRule.onNodeWithText("OFF").performClick()
        composeRule.waitForIdle()
        assertEquals(FlashMode.AUTO, flash)

        composeRule.onNodeWithText("AUTO").performClick()
        composeRule.waitForIdle()
        assertEquals(FlashMode.ON, flash)

        composeRule.onNodeWithText("0 EV").performClick()
        composeRule.waitForIdle()
        assertEquals(EvBias.PLUS_HALF, ev)
        composeRule.onNodeWithText("+0.5 EV").assertIsDisplayed()

        composeRule.onNodeWithText("GLD").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithText("FILM STOCK").assertIsDisplayed()
        composeRule.onNodeWithText("TX4").assertIsDisplayed()
        composeRule.onNodeWithText("Tri-X 400").performClick()
        composeRule.waitForIdle()

        assertEquals(FilmStock.TRIX_400, stock)
        assertFalse(pickerOpen)
        composeRule.onNodeWithText("TX4").assertIsDisplayed()
    }

    @Test
    fun `gallery flips pages and clamps page index cleanly after item deletion`() {
        val sampleBmp = Bitmap.createBitmap(16, 16, Bitmap.Config.RGB_565).apply {
            eraseColor(Color.GRAY)
        }
        var items by mutableStateOf(
            (1..13).map { idx ->
                GalleryItem.Developed(
                    id = "media:$idx",
                    contentUri = "content://media/$idx",
                    displayName = "FILM_$idx.jpg",
                    timestampMs = 1_797_552_000_000L - idx * 1000L,
                    width = 640,
                    height = 480,
                    stockLabel = "Photo $idx",
                )
            },
        )

        composeRule.setContent {
            EInkTheme(nightMode = false) {
                GalleryScreen(
                    items = items,
                    nonEInkMode = false,
                    cachedThumbnailLookup = { sampleBmp },
                    thumbnailLoader = { sampleBmp },
                    onBack = {},
                    onSelectItem = {},
                )
            }
        }

        composeRule.onNodeWithText("1 / 2").assertIsDisplayed()
        composeRule.onNodeWithText("Next").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithText("2 / 2").assertIsDisplayed()

        // Deleting the 13th item shrinks totalPages from 2 to 1 and hides pager cleanly
        items = items.dropLast(1)
        composeRule.waitForIdle()
        composeRule.onNodeWithText("2 / 2").assertDoesNotExist()
        composeRule.onNodeWithText("1 / 2").assertDoesNotExist()
        composeRule.onNodeWithContentDescription("Photo 1").assertIsDisplayed()

        // Re-adding 13th item allows swipeLeft flip to page 2
        items = items + GalleryItem.Developed(
            id = "media:13",
            contentUri = "content://media/13",
            displayName = "FILM_13.jpg",
            timestampMs = 1_797_551_000_000L,
            width = 640,
            height = 480,
            stockLabel = "Photo 13",
        )
        composeRule.waitForIdle()
        composeRule.onNodeWithText("1 / 2").assertIsDisplayed()
        composeRule.onNodeWithContentDescription("Photo 1").performTouchInput { swipeLeft() }
        composeRule.waitForIdle()
        composeRule.onNodeWithText("2 / 2").assertIsDisplayed()
    }

    @Test
    fun `photo viewer requires 1-step confirm before deleting`() {
        val sampleBmp = Bitmap.createBitmap(16, 16, Bitmap.Config.RGB_565).apply {
            eraseColor(Color.DKGRAY)
        }
        val item = GalleryItem.Developed(
            id = "media:1",
            contentUri = "content://media/1",
            displayName = "FILM_1.jpg",
            timestampMs = 1_797_552_000_000L,
            width = 640,
            height = 480,
            stockLabel = "Gold 200",
        )
        var deletedItem: GalleryItem? = null

        composeRule.setContent {
            EInkTheme(nightMode = false) {
                PhotoViewerScreen(
                    item = item,
                    cachedPreviewLookup = { sampleBmp },
                    previewLoader = { sampleBmp },
                    onBack = {},
                    onDeleteConfirmed = { deletedItem = it },
                )
            }
        }

        composeRule.onNodeWithContentDescription("Delete photo").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithText("Delete photo?").assertIsDisplayed()

        composeRule.onNodeWithText("No").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithText("Delete photo?").assertDoesNotExist()
        assertEquals(null, deletedItem)

        composeRule.onNodeWithContentDescription("Delete photo").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithText("Yes").performClick()
        composeRule.waitForIdle()
        assertEquals(item, deletedItem)
    }

    @Test
    fun `settings omits Account section and triggers Develop now when pending`() {
        var developCalls = 0
        var appearanceCalls = 0
        var pending by mutableStateOf(3)

        composeRule.setContent {
            EInkTheme(nightMode = false) {
                CameraSettingsScreen(
                    nightModeSetting = NightModeSetting.OFF,
                    nonEInkMode = false,
                    lightColorTheme = LightColorTheme.WHITE,
                    darkColorTheme = DarkColorTheme.BLACK,
                    uiFontSummary = "Lato",
                    pendingCount = pending,
                    isDeveloping = false,
                    grainLevel = GrainLevel.NORMAL,
                    wbPreset = WbPreset.AUTO,
                    onBack = {},
                    onSetNonEInkMode = {},
                    onOpenAppearance = { appearanceCalls++ },
                    onOpenUiFontPicker = {},
                    onDevelopNow = { developCalls++ },
                    onSetGrainLevel = {},
                    onSetWbPreset = {},
                    onOpenDevSettings = {},
                )
            }
        }

        composeRule.onNodeWithText("ACCOUNT").assertDoesNotExist()
        composeRule.onNodeWithText("Sign Out").assertDoesNotExist()
        composeRule.onNodeWithText("RULE-OF-THIRDS GRID").assertDoesNotExist()
        composeRule.onNodeWithText("3 pending").assertIsDisplayed()

        composeRule.onNodeWithContentDescription("Appearance: Light").performClick()
        assertEquals(1, appearanceCalls)

        composeRule.onNodeWithText("Develop now").performClick()
        composeRule.waitForIdle()
        assertEquals(1, developCalls)

        pending = 0
        composeRule.waitForIdle()
        composeRule.onNodeWithText("Develop now").assertIsNotEnabled()
    }

    @Test
    fun `viewfinder does not refire capture flash or haptic on remount with nonzero counter`() {
        var hapticCalls = 0
        val fakeHaptic = object : HapticFeedback {
            override fun performHapticFeedback(hapticFeedbackType: HapticFeedbackType) {
                hapticCalls++
            }
        }
        var showViewfinder by mutableStateOf(true)
        var counter by mutableStateOf(2)

        composeRule.setContent {
            CompositionLocalProvider(LocalHapticFeedback provides fakeHaptic) {
                EInkTheme(nightMode = false) {
                    if (showViewfinder) {
                        ViewfinderScreen(
                            stock = FilmStock.GOLD_200,
                            flashMode = FlashMode.OFF,
                            evBias = EvBias.ZERO,
                            pendingCount = 0,
                            permissionState = CameraPermissionState.GRANTED,
                            isCameraReady = true,
                            isCapturing = false,
                            captureFlashCounter = counter,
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
                    }
                }
            }
        }
        composeRule.waitForIdle()
        // Initial mount at counter=2 must NOT fire haptic
        assertEquals(0, hapticCalls)

        // Incrementing while mounted fires once
        counter = 3
        composeRule.waitForIdle()
        assertEquals(1, hapticCalls)

        // Unmount and remount at counter=3 must NOT re-fire
        showViewfinder = false
        composeRule.waitForIdle()
        showViewfinder = true
        composeRule.waitForIdle()
        assertEquals(1, hapticCalls)
    }

    @Test
    fun `viewfinder queue button triggers onDevelopNow and decrements while developing`() {
        var developCalls = 0
        var isDeveloping by mutableStateOf(false)
        var pending by mutableIntStateOf(3)

        composeRule.setContent {
            EInkTheme(nightMode = false) {
                ViewfinderScreen(
                    stock = FilmStock.GOLD_200,
                    flashMode = FlashMode.OFF,
                    evBias = EvBias.ZERO,
                    pendingCount = pending,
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
                    isDeveloping = isDeveloping,
                    onDevelopNow = { developCalls++ },
                )
            }
        }

        composeRule.onNodeWithText("\u20223").assertIsDisplayed()
        composeRule.onNodeWithContentDescription("Develop 3 queued photos").performClick()
        composeRule.waitForIdle()
        assertEquals(1, developCalls)

        isDeveloping = true
        composeRule.waitForIdle()
        composeRule.onNodeWithText("3").assertIsDisplayed()
        composeRule.onNodeWithContentDescription("Developing 3 queued photos").assertIsNotEnabled()

        pending = 2
        composeRule.waitForIdle()
        composeRule.onNodeWithText("2").assertIsDisplayed()
        composeRule.onNodeWithContentDescription("Developing 2 queued photos").assertIsNotEnabled()
    }

    @Test
    fun `resolveDisplayedQueueCount steps every 5 above 10 and every 1 at or below 10`() {
        assertEquals(17, resolveDisplayedQueueCount(17, isDeveloping = true, previousDisplayed = null))
        assertEquals(17, resolveDisplayedQueueCount(16, isDeveloping = true, previousDisplayed = 17))
        assertEquals(15, resolveDisplayedQueueCount(15, isDeveloping = true, previousDisplayed = 17))
        assertEquals(15, resolveDisplayedQueueCount(11, isDeveloping = true, previousDisplayed = 15))
        assertEquals(10, resolveDisplayedQueueCount(10, isDeveloping = true, previousDisplayed = 15))
        assertEquals(9, resolveDisplayedQueueCount(9, isDeveloping = true, previousDisplayed = 10))
        // Skipped frames still step down cleanly to the crossed multiple of 5
        assertEquals(20, resolveDisplayedQueueCount(18, isDeveloping = true, previousDisplayed = 23))
        // New shot taken mid-develop surfaces immediately
        assertEquals(18, resolveDisplayedQueueCount(18, isDeveloping = true, previousDisplayed = 17))
        // Idle always shows exact count
        assertEquals(16, resolveDisplayedQueueCount(16, isDeveloping = false, previousDisplayed = 17))
    }

    @Test
    fun `viewfinder flash and EV buttons retain equal width across modes`() {
        var flash by mutableStateOf(FlashMode.OFF)
        var ev by mutableStateOf(EvBias.MINUS_HALF)

        composeRule.setContent {
            EInkTheme(nightMode = false) {
                ViewfinderScreen(
                    stock = FilmStock.GOLD_200,
                    flashMode = flash,
                    evBias = ev,
                    pendingCount = 0,
                    permissionState = CameraPermissionState.GRANTED,
                    isCameraReady = true,
                    isCapturing = false,
                    captureFlashCounter = 0,
                    statusMessage = null,
                    onCycleFlash = { flash = flash.next() },
                    onCycleEv = { ev = ev.next() },
                    onOpenSettings = {},
                    onOpenGallery = {},
                    onShutterClick = {},
                    onOpenStockPicker = {},
                    onRetryPermission = {},
                    onOpenAppSettings = {},
                )
            }
        }

        val flashWidths = FlashMode.entries.map { mode ->
            flash = mode
            composeRule.waitForIdle()
            composeRule.onNodeWithContentDescription("Flash: ${mode.label}").fetchSemanticsNode().size.width
        }
        assertEquals(flashWidths.first(), flashWidths[1])
        assertEquals(flashWidths.first(), flashWidths[2])

        val evWidths = EvBias.entries.map { bias ->
            ev = bias
            composeRule.waitForIdle()
            composeRule.onNodeWithContentDescription("Exposure: ${bias.label}").fetchSemanticsNode().size.width
        }
        assertEquals(evWidths.first(), evWidths[1])
        assertEquals(evWidths.first(), evWidths[2])
    }

    @Test
    fun `viewfinder gallery button shows thumbnail bitmap when provided and falls back when null`() {
        val sampleBmp = Bitmap.createBitmap(16, 16, Bitmap.Config.RGB_565).apply {
            eraseColor(Color.GRAY)
        }
        val item = GalleryItem.Developed(
            id = "media:1",
            contentUri = "content://media/1",
            displayName = "FILM_1.jpg",
            timestampMs = 1_797_552_000_000L,
            width = 640,
            height = 480,
            stockLabel = "Gold 200",
        )
        var latestItem by mutableStateOf<GalleryItem?>(null)

        composeRule.setContent {
            EInkTheme(nightMode = false) {
                ViewfinderScreen(
                    stock = FilmStock.GOLD_200,
                    flashMode = FlashMode.OFF,
                    evBias = EvBias.ZERO,
                    pendingCount = 0,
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
                    latestGalleryItem = latestItem,
                    cachedThumbnailLookup = { sampleBmp },
                    thumbnailLoader = { sampleBmp },
                )
            }
        }

        composeRule.waitForIdle()
        composeRule.onNodeWithTag("gallery_thumbnail_image", useUnmergedTree = true).assertDoesNotExist()

        latestItem = item
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("gallery_thumbnail_image", useUnmergedTree = true).assertExists()
    }

    @Test
    fun `viewfinder capture flash overlay renders when captureFlashCounter increments`() {
        var hapticCalls = 0
        val fakeHaptic = object : HapticFeedback {
            override fun performHapticFeedback(hapticFeedbackType: HapticFeedbackType) {
                hapticCalls++
            }
        }
        var counter by mutableStateOf(0)

        composeRule.setContent {
            CompositionLocalProvider(LocalHapticFeedback provides fakeHaptic) {
                EInkTheme(nightMode = false) {
                    ViewfinderScreen(
                        stock = FilmStock.GOLD_200,
                        flashMode = FlashMode.OFF,
                        evBias = EvBias.ZERO,
                        pendingCount = 0,
                        permissionState = CameraPermissionState.GRANTED,
                        isCameraReady = true,
                        isCapturing = false,
                        captureFlashCounter = counter,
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
                }
            }
        }

        composeRule.waitForIdle()
        composeRule.onNodeWithTag("capture_flash_overlay").assertDoesNotExist()

        composeRule.mainClock.autoAdvance = false
        Snapshot.withMutableSnapshot { counter = 1 }
        composeRule.mainClock.advanceTimeByFrame()
        composeRule.waitForIdle()
        assertEquals(1, hapticCalls)
        composeRule.mainClock.advanceTimeByFrame()
        composeRule.onNodeWithTag("capture_flash_overlay", useUnmergedTree = true).assertExists()

        composeRule.mainClock.advanceTimeBy(250L)
        composeRule.mainClock.autoAdvance = true
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("capture_flash_overlay", useUnmergedTree = true).assertDoesNotExist()
    }

    @Test
    fun `dev settings raw capture section toggles switch and gates Clear Raw Captures`() {
        var keepRaw by mutableStateOf(false)
        var rawCount by mutableIntStateOf(0)
        var rawTotalBytes by mutableStateOf(0L)
        var clearCalls = 0

        composeRule.setContent {
            EInkTheme(nightMode = false) {
                EInkDevSettingsScreen(
                    kompaktPreviewMode = KompaktPreviewMode.OFF,
                    storageSummary = "0 queued · 0.0 MB",
                    coldStartMs = 120L,
                    onBack = {},
                    onSetKompaktPreviewMode = {},
                    onRefreshStorageStats = {},
                    extraSections = {
                        CameraRawCaptureDevSection(
                            keepRawCaptures = keepRaw,
                            rawCaptureSummary = "$rawCount saved · ${if (rawTotalBytes == 0L) "0.0" else "12.0"} MB",
                            rawCaptureCount = rawCount,
                            rawCaptureTotalBytes = rawTotalBytes,
                            onSetKeepRawCaptures = { keepRaw = it },
                            onClearRawCaptures = {
                                clearCalls++
                                rawCount = 0
                                rawTotalBytes = 0L
                            },
                        )
                    },
                )
            }
        }

        composeRule.onNodeWithText("RAW CAPTURES (.I420)").performScrollTo().assertIsDisplayed()
        composeRule.onNodeWithText("0 saved · 0.0 MB").performScrollTo().assertIsDisplayed()
        composeRule.onNodeWithText("Clear Raw Captures").performScrollTo().assertIsNotEnabled()

        composeRule.onNodeWithContentDescription("KEEP RAW CAPTURES").performScrollTo().performClick()
        composeRule.waitForIdle()
        assertEquals(true, keepRaw)

        // Even with rawCount == 0 (e.g. leftover .tmp/.json files), nonzero rawTotalBytes enables Clear
        rawTotalBytes = 1024L
        composeRule.waitForIdle()
        composeRule.onNodeWithText("Clear Raw Captures").performScrollTo().assertIsEnabled()

        rawCount = 1
        composeRule.waitForIdle()
        composeRule.onNodeWithText("1 saved · 12.0 MB").performScrollTo().assertIsDisplayed()
        composeRule.onNodeWithText("Clear Raw Captures").performScrollTo().assertIsEnabled().performClick()
        composeRule.waitForIdle()
        assertEquals(1, clearCalls)
        assertEquals(0, rawCount)
        assertEquals(0L, rawTotalBytes)
        composeRule.onNodeWithText("Clear Raw Captures").performScrollTo().assertIsNotEnabled()
    }

    @Test
    fun `computePreviewTransform handles rotations 0 90 180 270 and zero-size guard`() {
        assertTrue(CameraConfigResolver.computePreviewTransform(0, 480, 640, 480, Surface.ROTATION_0).isIdentity)
        assertTrue(CameraConfigResolver.computePreviewTransform(320, 0, 640, 480, Surface.ROTATION_90).isIdentity)
        assertTrue(CameraConfigResolver.computePreviewTransform(320, 426, 0, 480, Surface.ROTATION_0).isIdentity)

        for (rot in listOf(Surface.ROTATION_0, Surface.ROTATION_90, Surface.ROTATION_180, Surface.ROTATION_270)) {
            val matrix = CameraConfigResolver.computePreviewTransform(320, 426, 640, 480, rot)
            val values = FloatArray(9)
            matrix.getValues(values)
            assertTrue("Non-finite matrix values for rotation=$rot", values.all { it.isFinite() })
            if (rot == Surface.ROTATION_180) {
                assertTrue("Expected negative scale on ROTATION_180", values[android.graphics.Matrix.MSCALE_X] < 0f)
            }
        }
    }
}
