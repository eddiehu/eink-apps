package com.epod.camera.ui

import android.app.Application
import android.graphics.Bitmap
import android.graphics.Color
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipeLeft
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.hapticfeedback.HapticFeedback
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.runtime.CompositionLocalProvider
import com.epod.camera.model.EvBias
import com.epod.camera.model.FilmStock
import com.epod.camera.model.FlashMode
import com.epod.camera.model.GalleryItem
import com.epod.camera.model.GrainLevel
import com.epod.camera.model.WbPreset
import com.epod.eink.system.LauncherIconStyle
import com.epod.eink.system.MuditaDisplayMode
import com.epod.eink.testutil.ComponentActivityTestWatcher
import com.epod.eink.ui.theme.DarkColorTheme
import com.epod.eink.ui.theme.EInkTheme
import com.epod.eink.ui.theme.LightColorTheme
import com.epod.eink.ui.theme.NightModeSetting
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Rule
import org.junit.Test
import org.junit.rules.RuleChain
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w320dp-h533dp-hdpi", application = Application::class)
class CameraUiTest {

    private val composeRule = createComposeRule()

    @get:Rule
    val ruleChain: RuleChain = RuleChain
        .outerRule(ComponentActivityTestWatcher())
        .around(composeRule)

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
                        gridEnabled = false,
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

        composeRule.onNodeWithText("GOLD 200").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithText("FILM STOCK").assertIsDisplayed()
        composeRule.onNodeWithText("Tri-X 400").performClick()
        composeRule.waitForIdle()

        assertEquals(FilmStock.TRIX_400, stock)
        assertFalse(pickerOpen)
        composeRule.onNodeWithText("TRI-X").assertIsDisplayed()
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
        var pending by mutableStateOf(3)

        composeRule.setContent {
            EInkTheme(nightMode = false) {
                CameraSettingsScreen(
                    nightModeSetting = NightModeSetting.OFF,
                    nonEInkMode = false,
                    lightColorTheme = LightColorTheme.WHITE,
                    darkColorTheme = DarkColorTheme.BLACK,
                    muditaDisplayMode = MuditaDisplayMode.CLEAR,
                    darkAppIcon = false,
                    launcherIconStyle = LauncherIconStyle.WHITE,
                    uiFontSummary = "Lato",
                    customFontFolderLabel = null,
                    isScanningCustomFonts = false,
                    pendingCount = pending,
                    isDeveloping = false,
                    grainLevel = GrainLevel.NORMAL,
                    wbPreset = WbPreset.AUTO,
                    gridEnabled = false,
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
                    onDevelopNow = { developCalls++ },
                    onSetGrainLevel = {},
                    onSetWbPreset = {},
                    onSetGridEnabled = {},
                    onOpenDevSettings = {},
                )
            }
        }

        composeRule.onNodeWithText("ACCOUNT").assertDoesNotExist()
        composeRule.onNodeWithText("Sign Out").assertDoesNotExist()
        composeRule.onNodeWithText("3 pending").assertIsDisplayed()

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
                            gridEnabled = false,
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
}
