package com.epod.eink.ui.components

import android.app.Application
import android.content.Context
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.text.BasicText
import androidx.compose.foundation.text.input.rememberTextFieldState
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.compositeOver
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.getBoundsInRoot
import androidx.compose.ui.test.hasScrollAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isSelected
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performImeAction
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import com.epod.eink.preview.KompaktPreviewMode
import com.epod.eink.system.LauncherIconStyle
import com.epod.eink.system.MuditaDisplayMode
import com.epod.eink.test.createKompaktComposeRule
import com.epod.eink.ui.font.EInkFontCatalog
import com.epod.eink.ui.font.EInkFontCategory
import com.epod.eink.ui.font.EInkFontFamily
import com.epod.eink.ui.font.EInkFontSelection
import com.epod.eink.ui.font.EInkFontSource
import com.epod.eink.ui.font.EInkFontWeight
import com.epod.eink.ui.font.EInkFontWidthRange
import com.epod.eink.ui.font.EInkUiFontScale
import com.epod.eink.ui.font.clearComposeFontCacheForTest
import com.epod.eink.ui.font.peekCachedComposeFontFamily
import com.epod.eink.ui.font.rememberResolvedComposeFontFamily
import com.epod.eink.ui.theme.DarkColorTheme
import com.epod.eink.ui.theme.EInkTheme
import com.epod.eink.ui.theme.LightColorTheme
import com.epod.eink.ui.theme.LocalEInkAnimationsEnabled
import com.epod.eink.ui.theme.NightModeSetting
import kotlin.math.abs
import kotlin.math.pow
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w320dp-h533dp-hdpi", application = Application::class)
class CoreEInkComposeUiTest {

    @get:Rule
    val composeRule = createKompaktComposeRule()

    @Test
    fun `EInkSettingsScaffold toggles E-Ink mode, navigates Appearance and UI Font, confirms sign out, and opens Dev Settings`() {
        var nonEInkMode by mutableStateOf(false)
        var appearanceCount = 0
        var uiFontCount = 0
        var signOutCount = 0
        var devSettingsCount = 0

        composeRule.setContent {
            EInkTheme(nightModeSetting = NightModeSetting.AUTO, nonEInkMode = nonEInkMode) {
                EInkSettingsScaffold(
                    onBack = {},
                    nonEInkMode = nonEInkMode,
                    onSetNonEInkMode = { nonEInkMode = it },
                    appearanceSummary = if (nonEInkMode) "Auto \u00B7 Dark" else "Auto",
                    onOpenAppearance = { appearanceCount++ },
                    uiFontSummary = "Lato \u00B7 110%",
                    onOpenUiFontPicker = { uiFontCount++ },
                    onOpenDevSettings = { devSettingsCount++ },
                    onSignOut = { signOutCount++ },
                    accountSubtitle = "user@epod.dev",
                )
            }
        }

        // Top-level Settings keeps inline appearance controls out and exposes Appearance & UI Font rows
        assertTrue(composeRule.onAllNodesWithText("LIGHT THEME").fetchSemanticsNodes().isEmpty())
        assertTrue(composeRule.onAllNodesWithText("DARK THEME").fetchSemanticsNodes().isEmpty())
        assertTrue(composeRule.onAllNodesWithText("FONT FOLDER").fetchSemanticsNodes().isEmpty())

        composeRule.onNodeWithContentDescription("Appearance: Auto").performClick()
        assertEquals(1, appearanceCount)

        composeRule.onNodeWithContentDescription("UI Font: Lato \u00B7 110%").performClick()
        assertEquals(1, uiFontCount)

        // Toggling E-Ink Mode off enables Non-E-Ink mode and updates Appearance summary
        composeRule.onNodeWithContentDescription("E-Ink Mode").performClick()
        composeRule.waitForIdle()
        assertTrue(nonEInkMode)
        composeRule.onNodeWithContentDescription("Appearance: Auto \u00B7 Dark").assertIsDisplayed()

        // Two-step Sign Out confirmation: No cancels, Yes invokes onSignOut
        composeRule.onNodeWithText("Sign Out").performClick()
        composeRule.onNodeWithText("Sign Out?").assertIsDisplayed()
        composeRule.onNodeWithText("No").performClick()
        assertEquals(0, signOutCount)

        composeRule.onNodeWithText("Sign Out").performClick()
        composeRule.onNodeWithText("Yes").performClick()
        assertEquals(1, signOutCount)

        composeRule.onNodeWithContentDescription("Dev Settings").performClick()
        assertEquals(1, devSettingsCount)
    }

    @Test
    fun `EInkAppearanceScreen controls Theme, Display Mode, Theme cards, and App Icon tiles`() {
        var nonEInkMode by mutableStateOf(false)
        var nightModeSetting by mutableStateOf(NightModeSetting.AUTO)
        var muditaDisplayMode by mutableStateOf(MuditaDisplayMode.CLEAR)
        var lightTheme by mutableStateOf(com.epod.eink.ui.theme.LightColorTheme.WHITE)
        var darkTheme by mutableStateOf(com.epod.eink.ui.theme.DarkColorTheme.BLACK)
        var iconStyle by mutableStateOf(LauncherIconStyle.WHITE)
        var backClicks = 0

        composeRule.setContent {
            EInkTheme(
                nightModeSetting = nightModeSetting,
                nonEInkMode = nonEInkMode,
                lightColorTheme = lightTheme,
                darkColorTheme = darkTheme,
            ) {
                EInkAppearanceScreen(
                    nightModeSetting = nightModeSetting,
                    onBack = { backClicks++ },
                    onSetNightModeSetting = { nightModeSetting = it },
                    launcherIconStyle = iconStyle,
                    onSetLauncherIconStyle = { iconStyle = it },
                    nonEInkMode = nonEInkMode,
                    muditaDisplayMode = muditaDisplayMode,
                    onSetMuditaDisplayMode = { muditaDisplayMode = it },
                    lightColorTheme = lightTheme,
                    onSetLightColorTheme = { lightTheme = it },
                    darkColorTheme = darkTheme,
                    onSetDarkColorTheme = { darkTheme = it },
                )
            }
        }

        // Strict E-Ink: Theme segmented toggle, Display Mode shown, Light/Dark theme cards hidden, 2 App Icon tiles
        composeRule.onNodeWithText("THEME").assertIsDisplayed()
        composeRule.onNodeWithText("Dark").performClick()
        assertEquals(NightModeSetting.ON, nightModeSetting)
        composeRule.onNodeWithText("Light").performClick()
        assertEquals(NightModeSetting.OFF, nightModeSetting)
        composeRule.onAllNodesWithText("Auto")[0].performClick()
        assertEquals(NightModeSetting.AUTO, nightModeSetting)

        composeRule.onNodeWithText("DISPLAY MODE").assertIsDisplayed()
        composeRule.onNodeWithContentDescription("Display Mode: Speed").performClick()
        assertEquals(MuditaDisplayMode.SPEED, muditaDisplayMode)
        assertTrue(composeRule.onAllNodesWithText("LIGHT THEME").fetchSemanticsNodes().isEmpty())
        assertTrue(composeRule.onAllNodesWithText("DARK THEME").fetchSemanticsNodes().isEmpty())

        composeRule.onNodeWithContentDescription("App Icon: Black").performClick()
        assertEquals(LauncherIconStyle.BLACK, iconStyle)

        // Switch to Non-E-Ink Tonal: Display Mode hidden, Light + Dark theme preview cards & 6 icons shown
        nonEInkMode = true
        composeRule.waitForIdle()
        assertTrue(composeRule.onAllNodesWithText("DISPLAY MODE").fetchSemanticsNodes().isEmpty())
        composeRule.onNodeWithText("LIGHT THEME").assertIsDisplayed()
        composeRule.onNodeWithText("DARK THEME").assertIsDisplayed()

        composeRule.onNodeWithContentDescription("Light Theme: Sepia").performScrollTo().performClick()
        assertEquals(com.epod.eink.ui.theme.LightColorTheme.SEPIA, lightTheme)

        composeRule.onNodeWithContentDescription("Dark Theme: Navy").performScrollTo().performClick()
        assertEquals(com.epod.eink.ui.theme.DarkColorTheme.NAVY, darkTheme)

        composeRule.onNodeWithContentDescription("App Icon: Green").performScrollTo().performClick()
        assertEquals(LauncherIconStyle.GREEN, iconStyle)

        // Setting Theme = Dark hides Light Theme; Light hides Dark Theme
        composeRule.onNodeWithContentDescription("Theme: Dark").performScrollTo().performClick()
        composeRule.waitForIdle()
        assertEquals(NightModeSetting.ON, nightModeSetting)
        assertTrue(composeRule.onAllNodesWithText("LIGHT THEME").fetchSemanticsNodes().isEmpty())
        composeRule.onNodeWithText("DARK THEME").assertIsDisplayed()

        composeRule.onNodeWithContentDescription("Theme: Light").performScrollTo().performClick()
        composeRule.waitForIdle()
        assertEquals(NightModeSetting.OFF, nightModeSetting)
        composeRule.onNodeWithText("LIGHT THEME").assertIsDisplayed()
        assertTrue(composeRule.onAllNodesWithText("DARK THEME").fetchSemanticsNodes().isEmpty())

        composeRule.onNodeWithContentDescription("Back to Settings").performClick()
        assertEquals(1, backClicks)
    }

    @Test
    fun `EInkNavigationSettingRow renders title, value, subtitle and handles click and disabled states`() {
        var clicks = 0
        var enabled by mutableStateOf(true)

        composeRule.setContent {
            EInkTheme(nightMode = false) {
                EInkNavigationSettingRow(
                    title = "APPEARANCE",
                    value = "Auto \u00B7 Dark",
                    subtitle = "Themes & icon",
                    enabled = enabled,
                    onClick = { clicks++ },
                )
            }
        }

        composeRule.onNodeWithText("APPEARANCE").assertIsDisplayed()
        composeRule.onNodeWithText("Auto \u00B7 Dark").assertIsDisplayed()
        composeRule.onNodeWithText("Themes & icon").assertIsDisplayed()
        composeRule.onNodeWithContentDescription("APPEARANCE: Auto \u00B7 Dark").performClick()
        assertEquals(1, clicks)

        enabled = false
        composeRule.waitForIdle()
        composeRule.onNodeWithContentDescription("APPEARANCE: Auto \u00B7 Dark").assertIsNotEnabled()
    }

    @Test
    fun `EInkUiFontPickerScreen plus button picks unset folder and opens actions menu when configured`() {
        var folderLabel by mutableStateOf<String?>(null)
        var scanning by mutableStateOf(false)
        var pickCount = 0
        var rescanCount = 0
        var clearCount = 0

        composeRule.setContent {
            EInkTheme(nightMode = false) {
                EInkUiFontPickerScreen(
                    selection = EInkFontSelection(
                        fontId = EInkFontCatalog.DEFAULT_UI_FONT_ID,
                        weight = EInkFontWeight.REGULAR,
                    ),
                    userFonts = emptyList(),
                    onSelect = {},
                    onBack = {},
                    customFontFolderLabel = folderLabel,
                    isScanningCustomFonts = scanning,
                    onPickCustomFontFolder = { pickCount++ },
                    onRescanCustomFontFolder = { rescanCount++ },
                    onClearCustomFontFolder = {
                        clearCount++
                        folderLabel = null
                    },
                )
            }
        }

        // Unset folder: tapping '+' directly invokes picker
        composeRule.onNodeWithContentDescription("Add custom font folder").performClick()
        assertEquals(1, pickCount)

        // Configured folder: status strip visible and '+' opens anchored dropdown menu
        folderLabel = "Fonts \u00B7 3 fonts"
        composeRule.waitForIdle()
        composeRule.onNodeWithText("Folder: Fonts \u00B7 3 fonts").assertIsDisplayed()

        composeRule.onNodeWithContentDescription("Custom font folder: Fonts \u00B7 3 fonts").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithText("Rescan Folder").performClick()
        assertEquals(1, rescanCount)

        composeRule.onNodeWithContentDescription("Custom font folder: Fonts \u00B7 3 fonts").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithText("Change Folder").performClick()
        assertEquals(2, pickCount)

        composeRule.onNodeWithContentDescription("Custom font folder: Fonts \u00B7 3 fonts").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithText("Clear Folder").performClick()
        composeRule.waitForIdle()
        assertEquals(1, clearCount)

        // Scanning state disables '+' and shows scanning status
        scanning = true
        composeRule.waitForIdle()
        composeRule.onNodeWithText("Scanning font folder\u2026").assertIsDisplayed()
        composeRule.onNodeWithContentDescription("Scanning custom font folder").assertIsNotEnabled()
    }

    @Test
    fun `EInkDevSettingsScreen refreshes stats, clears cache, and changes preview mode`() {
        var previewMode by mutableStateOf(KompaktPreviewMode.OFF)
        var refreshCount = 0
        var clearCacheCount = 0
        var backCount = 0

        composeRule.setContent {
            EInkTheme(nightMode = false) {
                EInkDevSettingsScreen(
                    kompaktPreviewMode = previewMode,
                    storageSummary = "12.4 MB cached",
                    coldStartMs = 140L,
                    onBack = { backCount++ },
                    onSetKompaktPreviewMode = { previewMode = it },
                    onRefreshStorageStats = { refreshCount++ },
                    onClearUnpinnedCache = { clearCacheCount++ },
                    eInkDisplayDiagnosticsSummary = "Mudita Meink: Clear (mode 3) · active",
                )
            }
        }

        composeRule.waitForIdle()
        assertTrue(refreshCount >= 1)
        composeRule.onNodeWithText("E-INK DISPLAY").assertIsDisplayed()
        composeRule.onNodeWithText("Mudita Meink: Clear (mode 3) · active").assertIsDisplayed()
        assertTrue(composeRule.onAllNodesWithText("APP E-INK MODE").fetchSemanticsNodes().isEmpty())
        assertTrue(composeRule.onAllNodesWithText("READER E-INK MODE").fetchSemanticsNodes().isEmpty())
        assertTrue(composeRule.onAllNodesWithText("E-INK DISPLAY MODE").fetchSemanticsNodes().isEmpty())
        composeRule.onNodeWithText("12.4 MB cached").assertIsDisplayed()

        composeRule.onNodeWithText("Clear Unpinned Cache").performClick()
        assertEquals(1, clearCacheCount)

        composeRule.onNodeWithText("Refresh").performClick()
        composeRule.waitForIdle()
        assertTrue(refreshCount >= 2)

        // Open SMALL SCREEN PREVIEW picker and select Fit 3:5
        composeRule.onNodeWithContentDescription("SMALL SCREEN PREVIEW (480\u00D7800): Off").performClick()
        composeRule.onNodeWithText("Fit 3:5").performClick()
        assertEquals(KompaktPreviewMode.FIT_SCREEN, previewMode)

        composeRule.onNodeWithContentDescription("Back to Settings").performClick()
        assertEquals(1, backCount)
    }

    @Test
    fun `EInkDevSettingsScreen renders MUDITA KOMPAKT toggle and invokes callback`() {
        var kompaktMode by mutableStateOf(false)
        val callbackValues = mutableListOf<Boolean>()

        composeRule.setContent {
            EInkTheme(nightMode = false) {
                EInkDevSettingsScreen(
                    kompaktPreviewMode = KompaktPreviewMode.OFF,
                    storageSummary = "0 B cached",
                    coldStartMs = 100L,
                    onBack = {},
                    onSetKompaktPreviewMode = {},
                    onRefreshStorageStats = {},
                    muditaKompaktMode = kompaktMode,
                    onSetMuditaKompaktMode = { enabled ->
                        callbackValues += enabled
                        kompaktMode = enabled
                    },
                    eInkDisplayDiagnosticsSummary = if (kompaktMode) {
                        "Mudita Meink: Clear (mode 3) · active"
                    } else {
                        null
                    },
                )
            }
        }

        composeRule.waitForIdle()
        composeRule.onNodeWithText("MUDITA KOMPAKT").assertIsDisplayed()
        composeRule.onNodeWithText("Enable Mudita Kompakt features (E-Ink refresh mode).").assertIsDisplayed()
        assertTrue(composeRule.onAllNodesWithText("E-INK DISPLAY").fetchSemanticsNodes().isEmpty())

        composeRule.onNodeWithContentDescription("MUDITA KOMPAKT").performClick()
        composeRule.waitForIdle()
        assertEquals(listOf(true), callbackValues)
        assertTrue(kompaktMode)
        composeRule.onNodeWithText("Kompakt features enabled (E-Ink refresh mode).").assertIsDisplayed()
        composeRule.onNodeWithText("E-INK DISPLAY").assertIsDisplayed()
    }

    @Test
    fun `EInkDropdown opens modal picker, pages through options, and updates selection`() {
        val options = listOf("Alpha", "Beta", "Gamma", "Delta", "Epsilon", "Zeta", "Eta")
        var selected by mutableStateOf("Alpha")

        composeRule.setContent {
            EInkTheme(nightMode = false) {
                EInkPickerHost {
                    Column(modifier = Modifier.fillMaxSize()) {
                        EInkDropdownSettingRow(
                            pickerId = "sample_picker",
                            title = "SAMPLE PICKER",
                            pickerTitle = "SAMPLE PICKER",
                            options = options,
                            selectedOption = selected,
                            optionLabel = { it },
                            onSelectOption = { selected = it },
                            pageSize = 5,
                        )
                    }
                }
            }
        }

        composeRule.onNodeWithContentDescription("SAMPLE PICKER: Alpha").performClick()
        composeRule.onNodeWithText("1 / 2").assertIsDisplayed()
        composeRule.onNodeWithText("Next").performClick()
        composeRule.onNodeWithText("2 / 2").assertIsDisplayed()

        composeRule.onNodeWithText("Zeta").performClick()
        assertEquals("Zeta", selected)
        assertTrue(composeRule.onAllNodesWithText("2 / 2").fetchSemanticsNodes().isEmpty())
    }

    private fun assertTonalScrollableDropdown(
        pickerId: String,
        title: String,
        options: List<String>,
        columns: Int = 1,
        pageSize: Int,
        verifyReopenScroll: Boolean = false,
    ) {
        val first = options.first()
        val last = options.last()
        val expectedTotalPages = (options.size + pageSize - 1) / pageSize
        var selected by mutableStateOf(first)

        composeRule.setContent {
            EInkTheme(nightMode = false, nonEInkMode = true) {
                EInkPickerHost {
                    Column(modifier = Modifier.fillMaxSize()) {
                        EInkDropdownSettingRow(
                            pickerId = pickerId,
                            title = title,
                            pickerTitle = title,
                            options = options,
                            selectedOption = selected,
                            optionLabel = { it },
                            onSelectOption = { selected = it },
                            columns = columns,
                            pageSize = pageSize,
                        )
                    }
                }
            }
        }

        composeRule.onNodeWithContentDescription("$title: $first").performClick()
        composeRule.waitForIdle()
        assertTrue(composeRule.onAllNodesWithText("Prev").fetchSemanticsNodes().isEmpty())
        assertTrue(composeRule.onAllNodesWithText("Next").fetchSemanticsNodes().isEmpty())
        assertTrue(composeRule.onAllNodesWithText("1 / $expectedTotalPages").fetchSemanticsNodes().isEmpty())

        composeRule.onNode(hasScrollAction()).performScrollToNode(hasText(last))
        composeRule.onNodeWithText(last).assertIsDisplayed().performClick()
        composeRule.waitForIdle()
        assertEquals(last, selected)

        if (verifyReopenScroll) {
            composeRule.onNodeWithContentDescription("$title: $last").performClick()
            composeRule.waitForIdle()
            composeRule.onNode(hasText(last) and isSelected()).assertIsDisplayed()
            assertTrue(composeRule.onAllNodesWithText("Prev").fetchSemanticsNodes().isEmpty())
            assertTrue(composeRule.onAllNodesWithText("Next").fetchSemanticsNodes().isEmpty())
        }
    }

    @Test
    fun `EInkDropdown in Non-E-Ink mode uses scrollable list without pagination chrome and auto-scrolls to selection`() {
        assertTonalScrollableDropdown(
            pickerId = "tonal_scroll_picker",
            title = "TONAL PICKER",
            options = (1..20).map { "Model $it" },
            columns = 1,
            pageSize = 5,
            verifyReopenScroll = true,
        )
    }

    @Test
    fun `EInkDropdown in Non-E-Ink mode supports 2-column scrollable grid without pagination`() {
        assertTonalScrollableDropdown(
            pickerId = "tonal_grid_picker",
            title = "GRID PICKER",
            options = (1..18).map { "Grid $it" },
            columns = 2,
            pageSize = 6,
        )
    }

    @Test
    fun `EInkTextField accepts input and EInkPasswordFieldRow toggles password masking`() {
        lateinit var emailText: () -> String
        lateinit var passwordText: () -> String
        var submitted = 0

        composeRule.setContent {
            val emailState = rememberTextFieldState()
            val passwordState = rememberTextFieldState()
            emailText = { emailState.text.toString() }
            passwordText = { passwordState.text.toString() }

            EInkTheme(nightMode = false) {
                Column(modifier = Modifier.fillMaxWidth()) {
                    EInkTextField(
                        state = emailState,
                        contentDescription = "Email input",
                    )
                    EInkPasswordFieldRow(
                        state = passwordState,
                        contentDescription = "Password input",
                        onSubmit = { submitted++ },
                    )
                }
            }
        }

        composeRule.onNodeWithContentDescription("Email input").performTextInput("reader@epod.dev")
        assertEquals("reader@epod.dev", emailText())

        val passwordNode = composeRule.onNodeWithContentDescription("Password input")
        assertTrue(SemanticsProperties.Password in passwordNode.fetchSemanticsNode().config)
        passwordNode.performTextInput("s3cret")
        assertEquals("s3cret", passwordText())

        // Toggling Show password removes Password semantics and switches button to Hide password
        composeRule.onNodeWithContentDescription("Show password").performClick()
        assertFalse(
            SemanticsProperties.Password in
                composeRule.onNodeWithContentDescription("Password input").fetchSemanticsNode().config,
        )
        composeRule.onNodeWithContentDescription("Hide password").assertIsDisplayed()

        composeRule.onNodeWithContentDescription("Password input").performImeAction()
        assertEquals(1, submitted)
    }

    @Test
    fun uiFontPickerScreen_sizeStepperButtonsStepAndClampAtBounds() {
        var scalePercent by mutableIntStateOf(EInkUiFontScale.DEFAULT_PERCENT)
        composeRule.setContent {
            EInkTheme(nightMode = false, uiFontScalePercent = scalePercent) {
                EInkUiFontPickerScreen(
                    selection = EInkFontSelection(
                        fontId = EInkFontCatalog.DEFAULT_UI_FONT_ID,
                        weight = EInkFontWeight.REGULAR,
                    ),
                    userFonts = emptyList(),
                    uiFontScalePercent = scalePercent,
                    onSelectUiFontScalePercent = { scalePercent = it },
                    onSelect = {},
                    onBack = {},
                )
            }
        }
        composeRule.onNodeWithText("100%").assertExists()
        composeRule.onNodeWithContentDescription("Decrease UI font size").assertIsEnabled()
        composeRule.onNodeWithContentDescription("Increase UI font size").assertIsEnabled()

        val density = composeRule.density.density
        for (cd in listOf("Decrease UI font size", "Increase UI font size")) {
            val bounds = composeRule.onNodeWithContentDescription(cd).getBoundsInRoot()
            val widthPx = (bounds.right - bounds.left).value * density
            val heightPx = (bounds.bottom - bounds.top).value * density
            assertTrue(
                "Expected '$cd' stepper cell to be square: widthPx=$widthPx heightPx=$heightPx",
                abs(widthPx - heightPx) <= 2f,
            )
        }

        composeRule.onNodeWithContentDescription("Increase UI font size").performClick()
        composeRule.waitForIdle()
        assertEquals(105, scalePercent)
        composeRule.onNodeWithText("105%").assertExists()

        composeRule.onNodeWithContentDescription("Decrease UI font size").performClick()
        composeRule.onNodeWithContentDescription("Decrease UI font size").performClick()
        composeRule.waitForIdle()
        assertEquals(95, scalePercent)
        composeRule.onNodeWithText("95%").assertExists()

        scalePercent = EInkUiFontScale.MIN_PERCENT
        composeRule.waitForIdle()
        composeRule.onNodeWithText("85%").assertExists()
        composeRule.onNodeWithContentDescription("Decrease UI font size").assertIsNotEnabled()
        composeRule.onNodeWithContentDescription("Increase UI font size").assertIsEnabled()

        scalePercent = EInkUiFontScale.MAX_PERCENT
        composeRule.waitForIdle()
        composeRule.onNodeWithText("140%").assertExists()
        composeRule.onNodeWithContentDescription("Increase UI font size").assertIsNotEnabled()
        composeRule.onNodeWithContentDescription("Decrease UI font size").assertIsEnabled()
    }

    @Test
    fun uiFontPickerScreen_displaysGroupedSectionsAndSelectsSystemFonts() {
        var selected: EInkFontSelection? = null
        val userFont = EInkFontFamily(
            id = "user_custom_serif",
            displayName = "Custom Serif",
            category = EInkFontCategory.SERIF,
            isUserFont = true,
            supportsMedium = false,
            source = EInkFontSource.CustomFiles(java.io.File("/tmp/custom_serif.ttf")),
        )
        composeRule.setContent {
            EInkTheme(nightMode = false) {
                EInkUiFontPickerScreen(
                    selection = EInkFontSelection(
                        fontId = EInkFontCatalog.DEFAULT_UI_FONT_ID,
                        weight = EInkFontWeight.REGULAR,
                    ),
                    userFonts = listOf(userFont),
                    uiFontScalePercent = EInkUiFontScale.DEFAULT_PERCENT,
                    onSelectUiFontScalePercent = {},
                    onSelect = { selected = it },
                    onBack = {},
                )
            }
        }
        composeRule.waitForIdle()

        // [ Serif | Sans ] segmented toggle is gone; Mono bundled fonts are absent
        composeRule.onNodeWithText("Serif").assertDoesNotExist()
        composeRule.onNodeWithText("Sans").assertDoesNotExist()
        composeRule.onNodeWithText("Mono").assertDoesNotExist()
        composeRule.onNodeWithText("Hack").assertDoesNotExist()
        composeRule.onNodeWithText("System Mono").assertDoesNotExist()

        // SIZE and WIDTH sit on the same horizontal row, with N/A for Lato width
        val sizeBounds = composeRule.onNodeWithText("SIZE").assertIsDisplayed().getBoundsInRoot()
        val widthBounds = composeRule.onNodeWithText("WIDTH").assertIsDisplayed().getBoundsInRoot()
        assertTrue(
            "Expected SIZE and WIDTH on same horizontal row: size=$sizeBounds width=$widthBounds",
            sizeBounds.top < widthBounds.bottom && widthBounds.top < sizeBounds.bottom,
        )
        composeRule.onNodeWithText("N/A").assertIsDisplayed()
        composeRule.onNodeWithContentDescription("Font width: Not available").assertIsDisplayed()

        // Initial page lands on active font (Lato -> page 2, which also has System Serif at the top)
        composeRule.onNodeWithText("SANS").assertIsDisplayed()
        for (expectedSans in listOf("Atkinson Hyperlegible Next", "Inter", "Jost", "Lato", "Roboto", "System Sans")) {
            composeRule.onNodeWithText(expectedSans).assertExists()
        }
        for (removedSans in listOf("Atkinson Hyperlegible", "Fira Sans", "Noto Sans", "PT Sans", "Roboto Flex")) {
            composeRule.onNodeWithText(removedSans).assertDoesNotExist()
        }
        composeRule.onNodeWithContentDescription("System Serif").assertExists()

        // Flip back to page 1 -> USER and SERIF sections appear
        composeRule.onNodeWithText("Prev").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithText("USER").assertIsDisplayed()
        composeRule.onNodeWithContentDescription("Custom Serif").assertExists()
        composeRule.onNodeWithText("SERIF").assertIsDisplayed()
        for (expectedSerif in listOf("Bitter", "Literata", "Noto Serif", "PT Serif", "Vollkorn")) {
            composeRule.onNodeWithText(expectedSerif).assertExists()
        }
        for (removedSerif in listOf("Alegreya", "Gelasio", "Roboto Serif")) {
            composeRule.onNodeWithText(removedSerif).assertDoesNotExist()
        }
        composeRule.onNodeWithText("Next").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithContentDescription("System Serif").performClick()
        composeRule.waitForIdle()
        assertEquals(EInkFontSelection("system_serif", EInkFontWeight.REGULAR), selected)
    }

    @Test
    fun uiFontPickerScreen_widthStepperConditionalSteppingResetAndCarryOver() {
        var selection by mutableStateOf(
            EInkFontSelection(
                fontId = EInkFontCatalog.DEFAULT_UI_FONT_ID,
                weight = EInkFontWeight.REGULAR,
            ),
        )
        composeRule.setContent {
            EInkTheme(nightMode = false) {
                EInkUiFontPickerScreen(
                    selection = selection,
                    userFonts = emptyList(),
                    uiFontScalePercent = EInkUiFontScale.DEFAULT_PERCENT,
                    onSelectUiFontScalePercent = {},
                    onSelect = { selection = it },
                    onBack = {},
                )
            }
        }
        composeRule.waitForIdle()

        // Lato does not support wdth -> WIDTH label stays visible with disabled [-] N/A [+] stepper
        composeRule.onNodeWithText("WIDTH").assertIsDisplayed()
        composeRule.onNodeWithText("N/A").assertIsDisplayed().assertIsNotEnabled()
        composeRule.onNodeWithContentDescription("Font width: Not available").assertIsDisplayed().assertIsNotEnabled()
        composeRule.onNodeWithContentDescription("Decrease font width").assertIsDisplayed().assertIsNotEnabled()
        composeRule.onNodeWithContentDescription("Increase font width").assertIsDisplayed().assertIsNotEnabled()
        val widthLabelBottomNa = composeRule.onNodeWithText("WIDTH").getBoundsInRoot().bottom
        val naBounds = composeRule.onNodeWithContentDescription("Font width: Not available").getBoundsInRoot()

        // Select Roboto (75%..100%) -> WIDTH stepper appears at default 100% with same axis height
        composeRule.onNodeWithContentDescription("Roboto").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithText("WIDTH").assertIsDisplayed()
        composeRule.onNodeWithContentDescription("Font width: Not available").assertDoesNotExist()
        val widthStepperBounds = composeRule.onNodeWithContentDescription("Reset font width to 100%")
            .assertIsDisplayed()
            .assertIsNotEnabled()
            .getBoundsInRoot()
        assertTrue(
            "Expected WIDTH control slot height constant between N/A ($naBounds) and stepper ($widthStepperBounds)",
            abs((naBounds.bottom - naBounds.top).value - (widthStepperBounds.bottom - widthStepperBounds.top).value) <= 1f,
        )
        assertTrue(widthLabelBottomNa < widthStepperBounds.top)
        composeRule.onNodeWithContentDescription("Decrease font width").assertIsEnabled()
        composeRule.onNodeWithContentDescription("Increase font width").assertIsNotEnabled()

        // Step down to 75% minimum (5 steps from 100%)
        repeat(5) {
            composeRule.onNodeWithContentDescription("Decrease font width").performClick()
        }
        composeRule.waitForIdle()
        assertEquals(75, selection.widthPercent)
        composeRule.onNodeWithText("75%").assertIsDisplayed()
        composeRule.onNodeWithContentDescription("Decrease font width").assertIsNotEnabled()
        composeRule.onNodeWithContentDescription("Increase font width").assertIsEnabled()
        composeRule.onNodeWithContentDescription("Reset font width to 100%").assertIsEnabled()

        // Tapping % readout resets widthPercent back to null (100%)
        composeRule.onNodeWithContentDescription("Reset font width to 100%").performClick()
        composeRule.waitForIdle()
        assertNull(selection.widthPercent)
        composeRule.onNodeWithContentDescription("Reset font width to 100%").assertIsNotEnabled()

        // Step to 85% and switch to Lato -> WIDTH shows disabled [-] N/A [+] while widthPercent=85 carries over
        repeat(3) {
            composeRule.onNodeWithContentDescription("Decrease font width").performClick()
        }
        composeRule.waitForIdle()
        assertEquals(85, selection.widthPercent)
        composeRule.onNodeWithContentDescription("Lato").performClick()
        composeRule.waitForIdle()
        assertEquals(EInkFontSelection("lato", EInkFontWeight.REGULAR, widthPercent = 85), selection)
        composeRule.onNodeWithText("N/A").assertIsDisplayed().assertIsNotEnabled()
        composeRule.onNodeWithContentDescription("Font width: Not available").assertIsDisplayed().assertIsNotEnabled()
        composeRule.onNodeWithContentDescription("Decrease font width").assertIsDisplayed().assertIsNotEnabled()
        composeRule.onNodeWithContentDescription("Increase font width").assertIsDisplayed().assertIsNotEnabled()

        // Switch to page 1 (SERIF) and select Noto Serif (65%..100%) -> WIDTH reappears at carried-over 85%
        composeRule.onNodeWithText("Prev").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithContentDescription("Noto Serif").performClick()
        composeRule.waitForIdle()
        assertEquals(EInkFontSelection("noto_serif", EInkFontWeight.REGULAR, widthPercent = 85), selection)
        composeRule.onNodeWithText("WIDTH").assertIsDisplayed()
        composeRule.onNodeWithText("85%").assertIsDisplayed()
        repeat(4) {
            composeRule.onNodeWithContentDescription("Decrease font width").performClick()
        }
        composeRule.waitForIdle()
        assertEquals(65, selection.widthPercent)
        composeRule.onNodeWithContentDescription("Decrease font width").assertIsNotEnabled()
    }

    @Test
    fun eInkTheme_propagatesUiFontScaleWhilePreservingSystemFontScale() {
        var observedEffective = 0f
        var observedUiScale = 0f
        var observedSystemScale = 0f
        composeRule.setContent {
            val baseDensity = LocalDensity.current
            CompositionLocalProvider(LocalDensity provides Density(baseDensity.density, fontScale = 1.25f)) {
                EInkTheme(nightMode = false, uiFontScalePercent = 120) {
                    observedEffective = LocalDensity.current.fontScale
                    observedUiScale = EInkTheme.uiFontScale
                    observedSystemScale = EInkTheme.systemFontScale
                }
            }
        }
        composeRule.waitForIdle()
        assertEquals(1.5f, observedEffective, 0.0001f)
        assertEquals(1.2f, observedUiScale, 0.0001f)
        assertEquals(1.25f, observedSystemScale, 0.0001f)
    }

    @Test
    @Config(sdk = [34], qualifiers = "w411dp-h915dp-xxhdpi")
    fun kompaktPreviewContainer_preservesUiFontScaleAndPinsSystemFontScaleToOne() {
        var observedEffective = 0f
        var observedUiScale = 0f
        var observedSystemScale = 0f
        composeRule.setContent {
            val baseDensity = LocalDensity.current
            CompositionLocalProvider(LocalDensity provides Density(baseDensity.density, fontScale = 1.25f)) {
                EInkTheme(nightMode = false, uiFontScalePercent = 120) {
                    KompaktPreviewContainer(
                        mode = KompaktPreviewMode.PHYSICAL_4_3,
                        onExitPreview = {},
                    ) {
                        observedEffective = LocalDensity.current.fontScale
                        observedUiScale = EInkTheme.uiFontScale
                        observedSystemScale = EInkTheme.systemFontScale
                    }
                }
            }
        }
        composeRule.waitForIdle()
        assertEquals(1.2f, observedEffective, 0.0001f)
        assertEquals(1.2f, observedUiScale, 0.0001f)
        assertEquals(1.0f, observedSystemScale, 0.0001f)
    }

    @Test
    fun compactFontPickerSheet_axisBarShowsNaWhenUnsupportedAndPreservesMedAcrossFonts() {
        var selection by mutableStateOf(
            EInkFontSelection(fontId = "jost", weight = EInkFontWeight.MEDIUM),
        )
        composeRule.setContent {
            EInkTheme(nightMode = false) {
                EInkCompactFontPickerSheet(
                    title = "Font (Later)",
                    selection = selection,
                    userFonts = emptyList(),
                    onSelect = { selection = it },
                    onBack = {},
                )
            }
        }
        composeRule.waitForIdle()
        // Category tabs removed; WEIGHT and WIDTH share a single horizontal row
        composeRule.onNodeWithText("Serif").assertDoesNotExist()
        composeRule.onNodeWithText("Sans").assertDoesNotExist()
        composeRule.onNodeWithText("Mono").assertDoesNotExist()
        val weightLabelBounds = composeRule.onNodeWithText("WEIGHT").assertIsDisplayed().getBoundsInRoot()
        val widthLabelBounds = composeRule.onNodeWithText("WIDTH").assertIsDisplayed().getBoundsInRoot()
        assertTrue(
            "Expected WEIGHT and WIDTH on same horizontal row: weight=$weightLabelBounds width=$widthLabelBounds",
            weightLabelBounds.top < widthLabelBounds.bottom && widthLabelBounds.top < weightLabelBounds.bottom,
        )
        composeRule.onNodeWithText("N/A").assertIsDisplayed().assertIsNotEnabled()
        composeRule.onNodeWithContentDescription("Font width: Not available").assertIsDisplayed().assertIsNotEnabled()
        composeRule.onNodeWithContentDescription("Decrease font width").assertIsDisplayed().assertIsNotEnabled()
        composeRule.onNodeWithContentDescription("Increase font width").assertIsDisplayed().assertIsNotEnabled()
        composeRule.onNodeWithContentDescription("Weight: Regular").assertExists()
        composeRule.onNodeWithContentDescription("Weight: Medium").assertExists().assertIsSelected()
        composeRule.onNodeWithContentDescription("Weight: SemiBold").assertExists()

        val jostWeightBounds = composeRule.onNodeWithContentDescription("Weight: Regular").getBoundsInRoot()
        val jostNaWidthBounds = composeRule.onNodeWithContentDescription("Font width: Not available").getBoundsInRoot()
        val jostDecBounds = composeRule.onNodeWithContentDescription("Decrease font width").getBoundsInRoot()
        assertTrue(
            "Expected WEIGHT toggle ($jostWeightBounds) and WIDTH N/A ($jostNaWidthBounds) and [-] ($jostDecBounds) to have identical height",
            abs((jostWeightBounds.bottom - jostWeightBounds.top).value - (jostNaWidthBounds.bottom - jostNaWidthBounds.top).value) <= 1f &&
                abs((jostWeightBounds.bottom - jostWeightBounds.top).value - (jostDecBounds.bottom - jostDecBounds.top).value) <= 1f,
        )

        // Selecting SemiBold switches stored weight to SEMIBOLD
        composeRule.onNodeWithContentDescription("Weight: SemiBold").performClick()
        composeRule.waitForIdle()
        assertEquals(EInkFontWeight.SEMIBOLD, selection.weight)
        composeRule.onNodeWithContentDescription("Weight: SemiBold").assertIsSelected()

        // Selecting System Sans (supportsMedium=true, supportsSemiBold=false) shows 2 Aa segments and highlights Med without clobbering SEMIBOLD
        composeRule.onNodeWithText("System Sans").performClick()
        composeRule.waitForIdle()
        assertEquals("system_sans", selection.fontId)
        assertEquals(EInkFontWeight.SEMIBOLD, selection.weight)
        composeRule.onNodeWithText("WEIGHT").assertIsDisplayed()
        composeRule.onNodeWithText("WIDTH").assertIsDisplayed()
        composeRule.onNodeWithContentDescription("Weight: Regular").assertExists()
        composeRule.onNodeWithContentDescription("Weight: Medium").assertExists().assertIsSelected()
        composeRule.onNodeWithContentDescription("Weight: SemiBold").assertDoesNotExist()
        composeRule.onNodeWithContentDescription("Font width: Not available").assertIsDisplayed()

        // Selecting Lato (supportsMedium=false, supportsSemiBold=false, widthRange=null) shows disabled [Aa] and [-] N/A [+] without clobbering stored weight
        composeRule.onNodeWithText("Lato").performClick()
        composeRule.waitForIdle()
        assertEquals("lato", selection.fontId)
        assertEquals(EInkFontWeight.SEMIBOLD, selection.weight)
        composeRule.onNodeWithContentDescription("Font weight: Not available").assertIsDisplayed().assertIsNotEnabled()
        composeRule.onNodeWithText("Aa").assertIsDisplayed().assertIsNotEnabled()
        composeRule.onNodeWithContentDescription("Font width: Not available").assertIsDisplayed().assertIsNotEnabled()
        composeRule.onNodeWithText("N/A").assertIsDisplayed().assertIsNotEnabled()
        composeRule.onNodeWithContentDescription("Decrease font width").assertIsDisplayed().assertIsNotEnabled()
        composeRule.onNodeWithContentDescription("Increase font width").assertIsDisplayed().assertIsNotEnabled()
        composeRule.onNodeWithContentDescription("Weight: Regular").assertDoesNotExist()
        val latoNaWeightBounds = composeRule.onNodeWithContentDescription("Font weight: Not available").getBoundsInRoot()
        assertTrue(
            "Expected axis height to stay constant when switching from Jost to Lato",
            abs((latoNaWeightBounds.bottom - latoNaWeightBounds.top).value - (jostWeightBounds.bottom - jostWeightBounds.top).value) <= 1f,
        )

        // Switching to Inter (on page 2) restores WEIGHT (3 Aa segments) with SemiBold still selected
        composeRule.onNodeWithText("Prev").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithText("Inter").performClick()
        composeRule.waitForIdle()
        assertEquals("inter", selection.fontId)
        assertEquals(EInkFontWeight.SEMIBOLD, selection.weight)
        composeRule.onNodeWithContentDescription("Weight: Regular").assertExists()
        composeRule.onNodeWithContentDescription("Weight: Medium").assertExists()
        composeRule.onNodeWithContentDescription("Weight: SemiBold").assertExists().assertIsSelected()
        composeRule.onNodeWithContentDescription("Font width: Not available").assertIsDisplayed().assertIsNotEnabled()
        composeRule.onNodeWithContentDescription("Decrease font width").assertIsDisplayed().assertIsNotEnabled()
        composeRule.onNodeWithContentDescription("Increase font width").assertIsDisplayed().assertIsNotEnabled()

        // Switching to PT Serif (page 1, 400-only, no wdth) shows disabled [Aa] and [-] N/A [+]
        composeRule.onNodeWithText("Prev").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithText("PT Serif").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithContentDescription("Font weight: Not available").assertIsDisplayed().assertIsNotEnabled()
        composeRule.onNodeWithText("Aa").assertIsDisplayed().assertIsNotEnabled()
        composeRule.onNodeWithContentDescription("Font width: Not available").assertIsDisplayed().assertIsNotEnabled()
        composeRule.onNodeWithContentDescription("Decrease font width").assertIsDisplayed().assertIsNotEnabled()
        composeRule.onNodeWithContentDescription("Increase font width").assertIsDisplayed().assertIsNotEnabled()

        // Switching to Noto Serif reveals both WEIGHT and WIDTH; stepping width carries over to Roboto
        composeRule.onNodeWithText("Noto Serif").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithContentDescription("Weight: SemiBold").assertIsSelected()
        composeRule.onNodeWithContentDescription("Decrease font width").performClick()
        composeRule.waitForIdle()
        assertEquals(95, selection.widthPercent)
        composeRule.onNodeWithText("95%").assertIsDisplayed()

        composeRule.onNodeWithText("Next").performClick()
        composeRule.onNodeWithText("Next").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithText("Roboto").performClick()
        composeRule.waitForIdle()
        assertEquals(EInkFontSelection("roboto", EInkFontWeight.SEMIBOLD, widthPercent = 95), selection)
        composeRule.onNodeWithContentDescription("Weight: SemiBold").assertIsSelected()
        composeRule.onNodeWithText("95%").assertIsDisplayed()

        // Reset width readout restores null
        composeRule.onNodeWithContentDescription("Reset font width to 100%").performClick()
        composeRule.waitForIdle()
        assertNull(selection.widthPercent)
        composeRule.onNodeWithText("100%").assertIsDisplayed()
    }

    @Test
    fun compactFontPickerSheet_headerAndAxisBarFitAt140ScaleOn320dp() {
        var title by mutableStateOf("Font (Later)")
        var selection by mutableStateOf(
            EInkFontSelection(
                fontId = "roboto",
                weight = EInkFontWeight.SEMIBOLD,
                widthPercent = 100,
            ),
        )
        composeRule.setContent {
            EInkTheme(nightMode = false, uiFontScalePercent = 140) {
                EInkCompactFontPickerSheet(
                    title = title,
                    selection = selection,
                    userFonts = emptyList(),
                    onSelect = {},
                    onBack = {},
                )
            }
        }
        composeRule.waitForIdle()
        for (testTitle in listOf("Font (Later)", "Font (Books)", "Font (Reading)")) {
            title = testTitle
            composeRule.waitForIdle()
            val weightBounds = composeRule.onNodeWithText("WEIGHT").assertIsDisplayed().getBoundsInRoot()
            val widthBounds = composeRule.onNodeWithText("WIDTH").assertIsDisplayed().getBoundsInRoot()
            assertTrue(
                "Expected WEIGHT and WIDTH on same row at 140% scale",
                weightBounds.top < widthBounds.bottom && widthBounds.top < weightBounds.bottom,
            )
            for (label in listOf(testTitle, "WEIGHT", "WIDTH", "100%")) {
                val node = composeRule.onNodeWithText(label).assertIsDisplayed().fetchSemanticsNode()
                val results = mutableListOf<TextLayoutResult>()
                node.config[SemanticsActions.GetTextLayoutResult].action?.invoke(results)
                val layout = results.first()
                val maxW = layout.layoutInput.constraints.maxWidth.toFloat()
                val textW = layout.multiParagraph.maxIntrinsicWidth
                assertTrue(
                    "Text '$label' clipped at 140% scale: textW=$textW > maxW=$maxW (bounds=${node.boundsInRoot})",
                    textW <= maxW + 0.5f,
                )
            }
            for (weightCd in listOf("Weight: Regular", "Weight: Medium", "Weight: SemiBold")) {
                val node = composeRule.onNodeWithContentDescription(weightCd).assertIsDisplayed().fetchSemanticsNode()
                val results = mutableListOf<TextLayoutResult>()
                node.config[SemanticsActions.GetTextLayoutResult].action?.invoke(results)
                val layout = results.first()
                val maxW = layout.layoutInput.constraints.maxWidth.toFloat()
                val textW = layout.multiParagraph.maxIntrinsicWidth
                assertTrue(
                    "Text '$weightCd' clipped at 140% scale: textW=$textW > maxW=$maxW (bounds=${node.boundsInRoot})",
                    textW <= maxW + 0.5f,
                )
            }
        }
        // Disabled [Aa] and [-] N/A [+] controls also fit without clipping at 140% scale
        selection = EInkFontSelection(fontId = "lato", weight = EInkFontWeight.REGULAR)
        composeRule.waitForIdle()
        for (disabledCd in listOf("Font weight: Not available", "Font width: Not available")) {
            val node = composeRule.onNodeWithContentDescription(disabledCd)
                .assertIsDisplayed()
                .assertIsNotEnabled()
                .fetchSemanticsNode()
            val results = mutableListOf<TextLayoutResult>()
            node.config[SemanticsActions.GetTextLayoutResult].action?.invoke(results)
            val layout = results.first()
            val maxW = layout.layoutInput.constraints.maxWidth.toFloat()
            val textW = layout.multiParagraph.maxIntrinsicWidth
            assertTrue(
                "Text '$disabledCd' clipped at 140% scale: textW=$textW > maxW=$maxW (bounds=${node.boundsInRoot})",
                textW <= maxW + 0.5f,
            )
        }
    }

    @Test
    fun compactFontPickerSheet_legacyMonoFallsBackAndCustomWdthRangeAppliesBounds() {
        val customWdthFont = EInkFontFamily(
            id = "custom_wide",
            displayName = "Custom Wide",
            category = EInkFontCategory.SANS,
            isUserFont = true,
            supportsMedium = false,
            widthRange = EInkFontWidthRange(minPercent = 110, maxPercent = 140, defaultPercent = 110),
            source = EInkFontSource.CustomFiles(
                regularFile = java.io.File("/tmp/custom_wide.ttf"),
                uprightWidthRange = EInkFontWidthRange(minPercent = 110, maxPercent = 140, defaultPercent = 110),
                isVariableWdthUpright = true,
            ),
        )
        var selection by mutableStateOf(
            EInkFontSelection(
                fontId = "hack",
                weight = EInkFontWeight.MEDIUM,
                widthPercent = 85,
            ),
        )
        composeRule.setContent {
            EInkTheme(nightMode = false) {
                EInkCompactFontPickerSheet(
                    title = "Font (Feed)",
                    selection = selection,
                    userFonts = listOf(customWdthFont),
                    onSelect = { selection = it },
                    onBack = {},
                )
            }
        }
        composeRule.waitForIdle()

        // Legacy bundled Mono falls back to Literata (SERIF, page 1), showing WIDTH N/A while preserving selection fields until edited
        composeRule.onNodeWithText("Mono").assertDoesNotExist()
        composeRule.onNodeWithText("USER").assertIsDisplayed()
        composeRule.onNodeWithText("SERIF").assertIsDisplayed()
        composeRule.onNodeWithText("Literata").assertIsSelected()
        composeRule.onNodeWithContentDescription("Font width: Not available").assertIsDisplayed().assertIsNotEnabled()
        composeRule.onNodeWithContentDescription("Decrease font width").assertIsDisplayed().assertIsNotEnabled()
        composeRule.onNodeWithContentDescription("Increase font width").assertIsDisplayed().assertIsNotEnabled()

        // Switching to custom_wide in USER section shows WIDTH clamped to 110% (its default & min) with disabled [Aa] WEIGHT
        composeRule.onNodeWithText("Custom Wide").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithContentDescription("Font weight: Not available").assertIsDisplayed().assertIsNotEnabled()
        composeRule.onNodeWithText("WIDTH").assertIsDisplayed()
        composeRule.onNodeWithText("110%").assertIsDisplayed()
        composeRule.onNodeWithContentDescription("Decrease font width").assertIsNotEnabled()
        composeRule.onNodeWithContentDescription("Increase font width").assertIsEnabled().performClick()
        composeRule.waitForIdle()
        assertEquals(115, selection.widthPercent)
        composeRule.onNodeWithText("115%").assertIsDisplayed()
        composeRule.onNodeWithContentDescription("Reset font width to 110%").assertIsEnabled().performClick()
        composeRule.waitForIdle()
        assertNull(selection.widthPercent)
        composeRule.onNodeWithText("110%").assertIsDisplayed()
    }

    @Test
    fun `EInkBackButton omits blank label, applies labelAlpha, and SortDirectionGlyph composes both states`() {
        var label by mutableStateOf("")
        var labelAlpha by mutableStateOf(0f)
        var newestFirst by mutableStateOf(true)
        var backClicks = 0

        composeRule.setContent {
            EInkTheme(nightMode = false) {
                Column {
                    EInkBackButton(
                        label = label,
                        labelAlpha = labelAlpha,
                        contentDescription = null,
                        onClick = { backClicks++ },
                    )
                    SortDirectionGlyph(
                        newestFirst = newestFirst,
                        color = EInkTheme.colors.ink,
                    )
                }
            }
        }
        composeRule.waitForIdle()

        // Blank label omits text node and falls back to default "Back" content description
        composeRule.onNodeWithContentDescription("Back").assertIsDisplayed().performClick()
        assertEquals(1, backClicks)
        assertTrue(composeRule.onAllNodesWithText("Podcast").fetchSemanticsNodes().isEmpty())

        // Non-blank label renders for layout width at alpha < 0.5f but is excluded from semantics, then updates to 1f cleanly
        label = "Podcast"
        composeRule.waitForIdle()
        assertTrue(composeRule.onAllNodesWithText("Podcast").fetchSemanticsNodes().isEmpty())
        assertTrue(composeRule.onAllNodesWithText("Podcast", useUnmergedTree = true).fetchSemanticsNodes().isEmpty())
        composeRule.onNodeWithContentDescription("Back").assertIsDisplayed()

        labelAlpha = 0.49f
        composeRule.waitForIdle()
        assertTrue(composeRule.onAllNodesWithText("Podcast", useUnmergedTree = true).fetchSemanticsNodes().isEmpty())

        labelAlpha = 1f
        newestFirst = false
        composeRule.waitForIdle()
        composeRule.onNodeWithText("Podcast").assertIsDisplayed()
    }

    @Test
    fun `EInkScrollableList near-end fires once when isLoadingMore flips false without retry loop on unchanged itemCount`() {
        var isLoadingMore by mutableStateOf(true)
        var nearEndCalls = 0
        val items = (0 until 5).map { "Item $it" }

        composeRule.setContent {
            EInkTheme(nightMode = false) {
                EInkScrollableList(
                    items = items,
                    modifier = Modifier.fillMaxSize(),
                    nearEndThreshold = 2,
                    isLoadingMore = isLoadingMore,
                    onNearEnd = { nearEndCalls++ },
                ) { _, item ->
                    BasicText(
                        text = item,
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(40.dp),
                    )
                }
            }
        }
        composeRule.waitForIdle()
        // All 5 items are visible (near end), but isLoadingMore == true suppresses onNearEnd
        assertEquals(0, nearEndCalls)

        // When initial load completes (isLoadingMore -> false), near-end fires once
        isLoadingMore = false
        composeRule.waitForIdle()
        assertEquals(1, nearEndCalls)

        // Simulated failed load (isLoadingMore true -> false with unchanged itemCount) must NOT retry-loop
        isLoadingMore = true
        composeRule.waitForIdle()
        isLoadingMore = false
        composeRule.waitForIdle()
        assertEquals(1, nearEndCalls)
    }

    @Test
    fun `tonal bottom tab bar text-only and floating nav pill use colors_ink on selected label across all six themes`() {
        fun linearize(channel: Float): Double {
            val c = channel.toDouble()
            return if (c <= 0.03928) c / 12.92 else ((c + 0.055) / 1.055).pow(2.4)
        }
        fun contrast(fg: Color, bg: Color): Double {
            val l1 = 0.2126 * linearize(fg.red) + 0.7152 * linearize(fg.green) + 0.0722 * linearize(fg.blue)
            val l2 = 0.2126 * linearize(bg.red) + 0.7152 * linearize(bg.green) + 0.0722 * linearize(bg.blue)
            return (maxOf(l1, l2) + 0.05) / (minOf(l1, l2) + 0.05)
        }

        val allPalettes = LightColorTheme.entries.map { it.name to it.colors } +
            DarkColorTheme.entries.map { it.name to it.colors }
        for ((name, colors) in allPalettes) {
            val selectedPillLabel = resolveTonalTabLabelColor(colors, isSelected = true, insideTintedPill = true)
            assertEquals(colors.ink, selectedPillLabel)
            assertEquals(colors.inkSecondary, resolveTonalTabLabelColor(colors, isSelected = false, insideTintedPill = true))
            val pillTint = colors.accent.copy(alpha = if (colors.isNightMode) 0.24f else 0.14f)
            val dockedBg = pillTint.compositeOver(colors.surface)
            val pillBg = pillTint.compositeOver(colors.surfaceElevated)
            assertTrue(
                "$name docked pill contrast < 6.5 (${contrast(selectedPillLabel, dockedBg)})",
                contrast(selectedPillLabel, dockedBg) >= 6.5,
            )
            assertTrue(
                "$name floating pill contrast < 6.5 (${contrast(selectedPillLabel, pillBg)})",
                contrast(selectedPillLabel, pillBg) >= 6.5,
            )
        }

        var selectedTab by mutableStateOf("later")
        val textTabs = listOf(
            EInkBottomTabItem(key = "feed", label = "Feed"),
            EInkBottomTabItem(key = "later", label = "Later"),
        )
        val iconTabs = listOf(
            EInkBottomTabItem(
                key = "feed",
                label = "FeedPill",
                icon = { color, mod -> Box(modifier = mod) },
            ),
            EInkBottomTabItem(
                key = "later",
                label = "LaterPill",
                icon = { color, mod -> Box(modifier = mod) },
            ),
        )
        composeRule.setContent {
            EInkTheme(
                nightModeSetting = NightModeSetting.OFF,
                nonEInkMode = true,
                lightColorTheme = LightColorTheme.SEPIA,
            ) {
                Column {
                    EInkBottomTabBar(
                        tabs = textTabs,
                        selectedKey = selectedTab,
                        onSelectTab = { selectedTab = it },
                        viewportWidthDp = 320.dp,
                    )
                    EInkFloatingNavPill(
                        tabs = iconTabs,
                        selectedKey = selectedTab,
                        onSelectTab = { selectedTab = it },
                    )
                }
            }
        }
        composeRule.waitForIdle()

        fun resolvedTextColor(label: String): Color {
            val results = mutableListOf<TextLayoutResult>()
            val node = composeRule.onNodeWithText(label).fetchSemanticsNode()
            val action = node.config[SemanticsActions.GetTextLayoutResult]
            action.action?.invoke(results)
            return results.first().layoutInput.style.color
        }

        val sepia = LightColorTheme.SEPIA.colors
        assertEquals(sepia.ink, resolvedTextColor("Later"))
        assertEquals(sepia.inkSecondary, resolvedTextColor("Feed"))
        assertEquals(sepia.ink, resolvedTextColor("LaterPill"))
        assertEquals(sepia.inkSecondary, resolvedTextColor("FeedPill"))

        composeRule.onNodeWithText("Feed").performClick()
        composeRule.waitForIdle()
        assertEquals(sepia.ink, resolvedTextColor("Feed"))
        assertEquals(sepia.inkSecondary, resolvedTextColor("Later"))
        assertEquals(sepia.ink, resolvedTextColor("FeedPill"))
        assertEquals(sepia.inkSecondary, resolvedTextColor("LaterPill"))
    }

    @Test
    fun `EInkTopRefreshBar and rememberEInkScrollBarCollapseState skip frame loops when LocalEInkAnimationsEnabled is false`() {
        var isRefreshing by mutableStateOf(true)
        var collapseState: EInkScrollBarCollapseState? = null

        composeRule.setContent {
            EInkTheme(
                nightModeSetting = NightModeSetting.OFF,
                nonEInkMode = true,
            ) {
                CompositionLocalProvider(LocalEInkAnimationsEnabled provides false) {
                    val state = rememberEInkScrollBarCollapseState(
                        enabled = true,
                        canScroll = true,
                    )
                    collapseState = state
                    Column(modifier = Modifier.fillMaxWidth()) {
                        EInkTopRefreshBar(
                            pullProgress = 0f,
                            isRefreshing = isRefreshing,
                        )
                        Box(modifier = Modifier.size(100.dp))
                    }
                }
            }
        }
        composeRule.waitForIdle()

        val state = collapseState!!
        assertEquals(0f, state.collapseFraction, 0.0001f)
        composeRule.runOnIdle { state.collapse() }
        composeRule.waitForIdle()
        assertEquals(1f, state.collapseFraction, 0.0001f)

        composeRule.runOnIdle { state.expand() }
        composeRule.waitForIdle()
        assertEquals(0f, state.collapseFraction, 0.0001f)

        // Turning off refresh with animationsEnabled = false clears immediately without a fade-out frame loop
        isRefreshing = false
        composeRule.waitForIdle()
    }

    @Test
    fun `rememberResolvedComposeFontFamily drains before waitForIdle under Robolectric without IO ShadowFontBuilder race`() {
        clearComposeFontCacheForTest()
        val font = EInkFontCatalog.resolveOrFallback("newsreader")
        var resolvedFamily: FontFamily? = null
        var capturedContext: Context? = null

        composeRule.setContent {
            EInkTheme(nightMode = false) {
                capturedContext = LocalContext.current.applicationContext ?: LocalContext.current
                resolvedFamily = rememberResolvedComposeFontFamily(
                    family = font,
                    preferredWeight = EInkFontWeight.REGULAR,
                )
            }
        }
        composeRule.waitForIdle()

        val cached = peekCachedComposeFontFamily(
            family = font,
            preferredWeight = EInkFontWeight.REGULAR,
            context = capturedContext,
        )
        assertTrue(cached != null)
        assertEquals(cached, resolvedFamily)
    }

    @Test
    fun `EInkPagerBar keeps exact horizontal center across pages and avoids Prev-Next overlap at 140pct font scale`() {
        var currentPage by mutableIntStateOf(0)
        var totalPages by mutableIntStateOf(3)
        var uiFontScalePercent by mutableIntStateOf(100)

        composeRule.setContent {
            EInkTheme(nightMode = false, uiFontScalePercent = uiFontScalePercent) {
                Box(modifier = Modifier.width(320.dp)) {
                    EInkPagerBar(
                        currentPage = currentPage,
                        totalPages = totalPages,
                        onPrev = { if (currentPage > 0) currentPage-- },
                        onNext = { if (currentPage < totalPages - 1) currentPage++ },
                    )
                }
            }
        }
        composeRule.waitForIdle()

        // Page 0 (1 / 3): Prev absent, Next present
        assertTrue(composeRule.onAllNodesWithText("Prev").fetchSemanticsNodes().isEmpty())
        composeRule.onNodeWithText("Next").assertIsDisplayed()
        val page0Bounds = composeRule.onNodeWithText("1 / 3").assertIsDisplayed().getBoundsInRoot()
        val center0 = (page0Bounds.left.value + page0Bounds.right.value) / 2f
        assertTrue("Expected page 0 label centered near 160.dp, got $center0", abs(center0 - 160f) <= 1.5f)

        // Page 1 (2 / 3): Prev and Next both present; label keeps exact same horizontal center X
        currentPage = 1
        composeRule.waitForIdle()
        val prev1Bounds = composeRule.onNodeWithText("Prev").assertIsDisplayed().getBoundsInRoot()
        val page1Bounds = composeRule.onNodeWithText("2 / 3").assertIsDisplayed().getBoundsInRoot()
        val next1Bounds = composeRule.onNodeWithText("Next").assertIsDisplayed().getBoundsInRoot()
        val center1 = (page1Bounds.left.value + page1Bounds.right.value) / 2f
        assertTrue(
            "Expected page 1 center ($center1) to match page 0 center ($center0)",
            abs(center1 - center0) <= 0.5f,
        )
        assertTrue(prev1Bounds.right <= page1Bounds.left - 5.5.dp)
        assertTrue(page1Bounds.right <= next1Bounds.left - 5.5.dp)

        // Page 2 (3 / 3): Prev present, Next absent; label keeps exact same horizontal center X
        currentPage = 2
        composeRule.waitForIdle()
        composeRule.onNodeWithText("Prev").assertIsDisplayed()
        assertTrue(composeRule.onAllNodesWithText("Next").fetchSemanticsNodes().isEmpty())
        val page2Bounds = composeRule.onNodeWithText("3 / 3").assertIsDisplayed().getBoundsInRoot()
        val center2 = (page2Bounds.left.value + page2Bounds.right.value) / 2f
        assertTrue(
            "Expected page 2 center ($center2) to match page 0 center ($center0)",
            abs(center2 - center0) <= 0.5f,
        )

        // 140% font scale: label never overlaps Prev or Next even with wider multi-digit numbers
        uiFontScalePercent = 140
        currentPage = 1
        totalPages = 3
        composeRule.waitForIdle()
        val prev140 = composeRule.onNodeWithText("Prev").assertIsDisplayed().getBoundsInRoot()
        val label140 = composeRule.onNodeWithText("2 / 3").assertIsDisplayed().getBoundsInRoot()
        val next140 = composeRule.onNodeWithText("Next").assertIsDisplayed().getBoundsInRoot()
        assertTrue("Expected Prev/label 6dp gap at 140%, got ${label140.left - prev140.right}", prev140.right <= label140.left - 5.5.dp)
        assertTrue("Expected label/Next 6dp gap at 140%, got ${next140.left - label140.right}", label140.right <= next140.left - 5.5.dp)

        currentPage = 99
        totalPages = 999
        composeRule.waitForIdle()
        val prevWide140 = composeRule.onNodeWithText("Prev").assertIsDisplayed().getBoundsInRoot()
        val labelWide140 = composeRule.onNodeWithText("100 / 999").assertIsDisplayed().getBoundsInRoot()
        val nextWide140 = composeRule.onNodeWithText("Next").assertIsDisplayed().getBoundsInRoot()
        assertTrue(prevWide140.right <= labelWide140.left - 5.5.dp)
        assertTrue(labelWide140.right <= nextWide140.left - 5.5.dp)
    }

    @Test
    @Config(sdk = [34], qualifiers = "w412dp-h915dp-xxhdpi")
    fun fontPickerAxisRow_phone412dpCapsPillWidthAndAlignsOuterEdges() {
        composeRule.setContent {
            EInkTheme(nightMode = false) {
                EInkUiFontPickerScreen(
                    selection = EInkFontSelection(fontId = "roboto", weight = EInkFontWeight.REGULAR),
                    userFonts = emptyList(),
                    uiFontScalePercent = EInkUiFontScale.DEFAULT_PERCENT,
                    onSelectUiFontScalePercent = {},
                    onSelect = {},
                    onBack = {},
                )
            }
        }
        composeRule.waitForIdle()

        val sizeLabel = composeRule.onNodeWithText("SIZE").assertIsDisplayed().getBoundsInRoot()
        val widthLabel = composeRule.onNodeWithText("WIDTH").assertIsDisplayed().getBoundsInRoot()
        val sizeDec = composeRule.onNodeWithContentDescription("Decrease UI font size").assertIsDisplayed().getBoundsInRoot()
        val sizeInc = composeRule.onNodeWithContentDescription("Increase UI font size").assertIsDisplayed().getBoundsInRoot()
        val widthDec = composeRule.onNodeWithContentDescription("Decrease font width").assertIsDisplayed().getBoundsInRoot()
        val widthInc = composeRule.onNodeWithContentDescription("Increase font width").assertIsDisplayed().getBoundsInRoot()

        assertTrue("Expected stacked SIZE label above stepper on 412dp", sizeLabel.bottom <= sizeDec.top)
        assertTrue("Expected stacked WIDTH label above stepper on 412dp", widthLabel.bottom <= widthDec.top)
        assertTrue("Expected left pill outer-aligned near 14dp, got ${sizeDec.left}", abs(sizeDec.left.value - 14f) <= 2f)
        assertTrue("Expected right pill outer-aligned near 398dp, got ${widthInc.right}", abs(widthInc.right.value - 398f) <= 2f)
        val leftPillWidth = (sizeInc.right - sizeDec.left).value
        val rightPillWidth = (widthInc.right - widthDec.left).value
        assertTrue("Expected capped pill width <= 152dp, got left=$leftPillWidth right=$rightPillWidth", leftPillWidth <= 153f && rightPillWidth <= 153f)
        assertTrue("Expected SpaceBetween gap > 40dp on 412dp, got ${widthDec.left - sizeInc.right}", (widthDec.left - sizeInc.right).value > 40f)
    }

    @Test
    @Config(sdk = [34], qualifiers = "w600dp-h900dp-hdpi")
    fun fontPickerAxisRow_tablet600dpPlacesInlineLabelsAndCapsSingleColumnWidth() {
        var showSize by mutableStateOf(true)
        composeRule.setContent {
            EInkTheme(nightMode = false) {
                EInkUiFontPickerScreen(
                    selection = EInkFontSelection(fontId = "roboto", weight = EInkFontWeight.REGULAR),
                    userFonts = emptyList(),
                    uiFontScalePercent = EInkUiFontScale.DEFAULT_PERCENT,
                    onSelectUiFontScalePercent = if (showSize) { {} } else null,
                    onSelect = {},
                    onBack = {},
                )
            }
        }
        composeRule.waitForIdle()

        val sizeLabel = composeRule.onNodeWithText("SIZE").assertIsDisplayed().getBoundsInRoot()
        val widthLabel = composeRule.onNodeWithText("WIDTH").assertIsDisplayed().getBoundsInRoot()
        val sizeDec = composeRule.onNodeWithContentDescription("Decrease UI font size").assertIsDisplayed().getBoundsInRoot()
        val sizeInc = composeRule.onNodeWithContentDescription("Increase UI font size").assertIsDisplayed().getBoundsInRoot()
        val widthDec = composeRule.onNodeWithContentDescription("Decrease font width").assertIsDisplayed().getBoundsInRoot()
        val widthInc = composeRule.onNodeWithContentDescription("Increase font width").assertIsDisplayed().getBoundsInRoot()

        assertTrue("Expected inline SIZE label beside stepper", sizeLabel.top < sizeInc.bottom && sizeDec.top < sizeLabel.bottom && sizeLabel.right < sizeDec.left)
        assertTrue("Expected inline WIDTH label beside stepper", widthLabel.top < widthInc.bottom && widthDec.top < widthLabel.bottom && widthLabel.right < widthDec.left)
        assertTrue("Expected capped pill width <= 152dp on 600dp", (sizeInc.right - sizeDec.left).value <= 153f && (widthInc.right - widthDec.left).value <= 153f)
        assertTrue("Expected right pill within 600dp bounds", widthInc.right.value <= 588f)

        showSize = false
        composeRule.waitForIdle()
        val singleDec = composeRule.onNodeWithContentDescription("Decrease font width").assertIsDisplayed().getBoundsInRoot()
        val singleInc = composeRule.onNodeWithContentDescription("Increase font width").assertIsDisplayed().getBoundsInRoot()
        assertTrue("Expected single WIDTH column capped <= 152dp on 600dp, got ${singleInc.right - singleDec.left}", (singleInc.right - singleDec.left).value <= 153f)
    }
}
