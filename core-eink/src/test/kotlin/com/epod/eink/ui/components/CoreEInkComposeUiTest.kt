package com.epod.eink.ui.components

import android.app.Application
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Typeface
import android.os.Build
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.text.BasicText
import androidx.compose.foundation.text.input.rememberTextFieldState
import androidx.compose.ui.unit.dp
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performImeAction
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.text.font.FontListFontFamily
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.font.LoadedFontFamily
import androidx.compose.ui.text.font.createFontFamilyResolver
import androidx.compose.ui.text.font.resolveAsTypeface
import androidx.compose.ui.unit.Density
import androidx.test.core.app.ApplicationProvider
import com.epod.eink.preview.KompaktPreviewMode
import com.epod.eink.system.LauncherIconStyle
import com.epod.eink.system.MuditaDisplayMode
import com.epod.eink.testutil.ComponentActivityTestWatcher
import com.epod.eink.ui.font.EInkFontCatalog
import com.epod.eink.ui.font.EInkFontCategory
import com.epod.eink.ui.font.EInkFontFamily
import com.epod.eink.ui.font.EInkFontSelection
import com.epod.eink.ui.font.EInkFontSource
import com.epod.eink.ui.font.EInkFontWeight
import com.epod.eink.ui.font.EInkUiFontScale
import com.epod.eink.ui.font.PlatformSlotComposeFont
import com.epod.eink.ui.theme.EInkTheme
import com.epod.eink.ui.theme.NightModeSetting
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.RuleChain
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w320dp-h533dp-hdpi", application = Application::class)
class CoreEInkComposeUiTest {

    private val composeRule = createComposeRule()

    @get:Rule
    val ruleChain: RuleChain = RuleChain
        .outerRule(ComponentActivityTestWatcher())
        .around(composeRule)

    @Test
    fun `EInkSettingsScaffold toggles E-Ink mode, confirms sign out, and opens Dev Settings`() {
        var nonEInkMode by mutableStateOf(false)
        var muditaDisplayMode by mutableStateOf(MuditaDisplayMode.CLEAR)
        var signOutCount = 0
        var devSettingsCount = 0

        composeRule.setContent {
            EInkTheme(nightModeSetting = NightModeSetting.AUTO, nonEInkMode = nonEInkMode) {
                EInkSettingsScaffold(
                    nightModeSetting = NightModeSetting.AUTO,
                    darkAppIcon = false,
                    onBack = {},
                    onSetNightModeSetting = {},
                    onSetDarkAppIcon = {},
                    launcherIconStyle = LauncherIconStyle.WHITE,
                    onSetLauncherIconStyle = {},
                    nonEInkMode = nonEInkMode,
                    onSetNonEInkMode = { nonEInkMode = it },
                    muditaDisplayMode = muditaDisplayMode,
                    onSetMuditaDisplayMode = { muditaDisplayMode = it },
                    onSetLightColorTheme = {},
                    onSetDarkColorTheme = {},
                    onOpenDevSettings = { devSettingsCount++ },
                    onSignOut = { signOutCount++ },
                    accountSubtitle = "user@epod.dev",
                )
            }
        }

        // In strict E-Ink mode, DISPLAY MODE is shown and LIGHT THEME / DARK THEME rows are hidden
        composeRule.onNodeWithText("DISPLAY MODE").assertIsDisplayed()
        composeRule.onNodeWithContentDescription("DISPLAY MODE: Clear").performClick()
        composeRule.onNodeWithText("Speed").performClick()
        composeRule.waitForIdle()
        assertEquals(MuditaDisplayMode.SPEED, muditaDisplayMode)
        assertTrue(composeRule.onAllNodesWithText("LIGHT THEME").fetchSemanticsNodes().isEmpty())
        assertTrue(composeRule.onAllNodesWithText("DARK THEME").fetchSemanticsNodes().isEmpty())

        // Toggling E-Ink Mode off enables Non-E-Ink mode, hides DISPLAY MODE, and reveals Light/Dark theme pickers
        composeRule.onNodeWithContentDescription("E-Ink Mode").performClick()
        composeRule.waitForIdle()
        assertTrue(nonEInkMode)
        assertTrue(composeRule.onAllNodesWithText("DISPLAY MODE").fetchSemanticsNodes().isEmpty())
        composeRule.onNodeWithText("LIGHT THEME").assertIsDisplayed()
        composeRule.onNodeWithText("DARK THEME").assertIsDisplayed()

        // Two-step Sign Out confirmation: No cancels, Yes invokes onSignOut
        composeRule.onNodeWithText("Sign Out").performClick()
        composeRule.onNodeWithText("Sign Out?").assertIsDisplayed()
        composeRule.onNodeWithText("No").performClick()
        assertEquals(0, signOutCount)

        composeRule.onNodeWithText("Sign Out").performClick()
        composeRule.onNodeWithText("Yes").performClick()
        assertEquals(1, signOutCount)

        composeRule.onNodeWithText("Dev Settings").performClick()
        assertEquals(1, devSettingsCount)
    }

    @Test
    fun `EInkSettingsScaffold dismisses open DISPLAY MODE picker when switching to Non-E-Ink mode`() {
        var nonEInkMode by mutableStateOf(false)
        var muditaDisplayMode by mutableStateOf(MuditaDisplayMode.CLEAR)

        composeRule.setContent {
            EInkTheme(nightModeSetting = NightModeSetting.AUTO, nonEInkMode = nonEInkMode) {
                EInkSettingsScaffold(
                    nightModeSetting = NightModeSetting.AUTO,
                    darkAppIcon = false,
                    onBack = {},
                    onSetNightModeSetting = {},
                    onSetDarkAppIcon = {},
                    launcherIconStyle = LauncherIconStyle.WHITE,
                    onSetLauncherIconStyle = {},
                    nonEInkMode = nonEInkMode,
                    onSetNonEInkMode = { nonEInkMode = it },
                    muditaDisplayMode = muditaDisplayMode,
                    onSetMuditaDisplayMode = { muditaDisplayMode = it },
                    onSetLightColorTheme = {},
                    onSetDarkColorTheme = {},
                    onOpenDevSettings = {},
                    onSignOut = {},
                    accountSubtitle = "user@epod.dev",
                )
            }
        }

        composeRule.onNodeWithContentDescription("DISPLAY MODE: Clear").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithText("Contrast").assertIsDisplayed()
        composeRule.onNodeWithText("Speed").assertIsDisplayed()

        nonEInkMode = true
        composeRule.waitForIdle()
        assertTrue(composeRule.onAllNodesWithText("Contrast").fetchSemanticsNodes().isEmpty())
        assertTrue(composeRule.onAllNodesWithText("Speed").fetchSemanticsNodes().isEmpty())
        assertTrue(composeRule.onAllNodesWithText("DISPLAY MODE").fetchSemanticsNodes().isEmpty())
        composeRule.onNodeWithText("LIGHT THEME").assertIsDisplayed()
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
    fun uiFontPickerScreen_displaysPrunedCategoriesAndSelectsSystemFonts() {
        var selected: EInkFontSelection? = null
        composeRule.setContent {
            EInkTheme(nightMode = false) {
                EInkUiFontPickerScreen(
                    selection = EInkFontSelection(
                        fontId = EInkFontCatalog.DEFAULT_UI_FONT_ID,
                        weight = EInkFontWeight.REGULAR,
                    ),
                    userFonts = emptyList(),
                    uiFontScalePercent = EInkUiFontScale.DEFAULT_PERCENT,
                    onSelectUiFontScalePercent = {},
                    onSelect = { selected = it },
                    onBack = {},
                )
            }
        }
        composeRule.waitForIdle()

        // Default active font is Lato (Sans)
        for (expectedSans in listOf("Atkinson Hyperlegible Next", "Inter", "Jost", "Lato", "System Sans")) {
            composeRule.onNodeWithText(expectedSans).assertExists()
        }
        for (removedSans in listOf("Atkinson Hyperlegible", "Fira Sans", "Noto Sans", "PT Sans", "Roboto Flex")) {
            composeRule.onNodeWithText(removedSans).assertDoesNotExist()
        }

        // Switch to Serif tab
        composeRule.onNodeWithText("Serif").performClick()
        composeRule.waitForIdle()
        for (expectedSerif in listOf("Bitter", "Literata", "PT Serif", "Vollkorn", "System Serif")) {
            composeRule.onNodeWithText(expectedSerif).assertExists()
        }
        for (removedSerif in listOf("Alegreya", "Gelasio")) {
            composeRule.onNodeWithText(removedSerif).assertDoesNotExist()
        }

        // Switch to Mono tab and select System Mono
        composeRule.onNodeWithText("Mono").performClick()
        composeRule.waitForIdle()
        for (expectedMono in listOf("Hack", "System Mono")) {
            composeRule.onNodeWithText(expectedMono).assertExists()
        }
        composeRule.onNodeWithContentDescription("System Mono").performClick()
        composeRule.waitForIdle()
        assertEquals(EInkFontSelection("system_mono", EInkFontWeight.REGULAR), selected)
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
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun variableBundledAndCustomFonts_resolveDistinctComposeWeightsAndItalicTypefaces() {
        assertTrue(Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q)
        val context = ApplicationProvider.getApplicationContext<Context>()
        val resolver = createFontFamilyResolver(context)

        for (fontId in listOf("atkinson_hyperlegible_next", "jost", "inter", "bitter", "literata", "vollkorn")) {
            val family = EInkFontCatalog.findById(fontId)!!
            val regCompose = family.toComposeFontFamily(EInkFontWeight.REGULAR, context)
            assertFalse("$fontId must not wrap into LoadedFontFamily", regCompose is LoadedFontFamily)
            assertTrue("$fontId should build FontListFontFamily", regCompose is FontListFontFamily)
            val regList = regCompose as FontListFontFamily
            assertTrue(regList.fonts.all { it is PlatformSlotComposeFont })

            val tfNormal = resolver.resolveAsTypeface(regCompose, FontWeight.Normal, FontStyle.Normal).value
            val tfMedium = resolver.resolveAsTypeface(regCompose, FontWeight.Medium, FontStyle.Normal).value
            val tfSemi = resolver.resolveAsTypeface(regCompose, FontWeight.SemiBold, FontStyle.Normal).value
            val tfBold = resolver.resolveAsTypeface(regCompose, FontWeight.Bold, FontStyle.Normal).value
            val tfItalic = resolver.resolveAsTypeface(regCompose, FontWeight.Normal, FontStyle.Italic).value
            val tfBoldItalic = resolver.resolveAsTypeface(regCompose, FontWeight.Bold, FontStyle.Italic).value

            assertEquals("$fontId Normal weight", 400, tfNormal.weight)
            assertFalse(tfNormal.isBold)
            assertFalse(tfNormal.isItalic)

            assertEquals("$fontId Medium weight", 500, tfMedium.weight)
            assertEquals("$fontId SemiBold weight", 600, tfSemi.weight)
            assertEquals("$fontId Bold weight", 700, tfBold.weight)
            assertTrue("$fontId Bold must report isBold", tfBold.isBold)
            assertFalse(tfBold.isItalic)

            assertTrue("$fontId Italic must report isItalic", tfItalic.isItalic)
            assertFalse(tfItalic.isBold)

            assertEquals("$fontId BoldItalic weight", 700, tfBoldItalic.weight)
            assertTrue("$fontId BoldItalic must report isBold", tfBoldItalic.isBold)
            assertTrue("$fontId BoldItalic must report isItalic", tfBoldItalic.isItalic)

            val medCompose = family.toComposeFontFamily(EInkFontWeight.MEDIUM, context) as FontListFontFamily
            val medBaseTf = resolver.resolveAsTypeface(medCompose, FontWeight.Normal, FontStyle.Normal).value
            val medBoldTf = resolver.resolveAsTypeface(medCompose, FontWeight.Bold, FontStyle.Normal).value
            assertEquals("$fontId Med-Normal slot weight matches Normal request", 400, medBaseTf.weight)
            assertEquals("$fontId Med-Bold weight", 700, medBoldTf.weight)
            assertTrue("$fontId Med-Bold must remain bold", medBoldTf.isBold)

            fun measureSampleInk(tf: Typeface): Long {
                val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                    color = Color.BLACK
                    textSize = 48f
                    typeface = tf
                }
                val bmp = Bitmap.createBitmap(240, 80, Bitmap.Config.ARGB_8888)
                bmp.eraseColor(Color.WHITE)
                Canvas(bmp).drawText("Heng", 12f, 58f, paint)
                var ink = 0L
                for (y in 0 until bmp.height) {
                    for (x in 0 until bmp.width) {
                        ink += (255 - Color.red(bmp.getPixel(x, y))).toLong()
                    }
                }
                bmp.recycle()
                return ink
            }
            val regInk = measureSampleInk(tfNormal)
            val medSlotInk = measureSampleInk(tfMedium)
            val medBaseInk = measureSampleInk(medBaseTf)
            val boldInk = measureSampleInk(tfBold)
            assertTrue("$fontId Med-Normal ink ($medBaseInk) must exceed Regular ink ($regInk)", medBaseInk > regInk)
            assertEquals("$fontId Med-Normal ink must match Regular->Medium slot ink", medSlotInk, medBaseInk)
            assertTrue("$fontId Bold ink ($boldInk) must exceed Med ink ($medSlotInk)", boldInk > medSlotInk)
        }

        // Verify native Skia/Minikin rasterization actually renders Jost Bold heavier than Jost Medium & Regular
        val jostCompose = EInkFontCatalog.findById("jost")!!.toComposeFontFamily(EInkFontWeight.REGULAR, context)
        fun sampleInkAndWidth(weight: FontWeight): Pair<Long, Float> {
            val tf = resolver.resolveAsTypeface(jostCompose, weight, FontStyle.Normal).value
            val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = Color.BLACK
                textSize = 48f
                typeface = tf
            }
            val bmp = Bitmap.createBitmap(240, 80, Bitmap.Config.ARGB_8888)
            bmp.eraseColor(Color.WHITE)
            Canvas(bmp).drawText("Heng", 12f, 58f, paint)
            var ink = 0L
            for (y in 0 until bmp.height) {
                for (x in 0 until bmp.width) {
                    ink += (255 - Color.red(bmp.getPixel(x, y))).toLong()
                }
            }
            bmp.recycle()
            return ink to paint.measureText("Heng")
        }
        val (ink400, w400) = sampleInkAndWidth(FontWeight.Normal)
        val (ink500, w500) = sampleInkAndWidth(FontWeight.Medium)
        val (ink700, w700) = sampleInkAndWidth(FontWeight.Bold)
        assertTrue("Expected Jost 500 ink ($ink500) > 400 ink ($ink400)", ink500 > ink400)
        assertTrue("Expected Jost 700 ink ($ink700) > 500 ink ($ink500)", ink700 > ink500)
        assertTrue("Expected Jost 700 advance ($w700) > 400 advance ($w400)", w700 > w400)

        // Also test CustomFiles (both variable VF files and multi-file static cuts)
        val resFontDir = listOf(File("src/main/res/font"), File("core-eink/src/main/res/font"))
            .firstOrNull { it.isDirectory }
        assertNotNull(resFontDir)
        val tempRoot = File(context.cacheDir, "custom_compose_font_test").apply {
            deleteRecursively()
            mkdirs()
        }
        try {
            val customVf = File(tempRoot, "CustomJost.ttf")
            File(resFontDir!!, "jost_vf.ttf").copyTo(customVf, overwrite = true)
            val customVfItal = File(tempRoot, "CustomJost-Italic.ttf")
            File(resFontDir, "jost_italic_vf.ttf").copyTo(customVfItal, overwrite = true)
            val customVfFamily = EInkFontFamily(
                id = "user_jost_vf",
                displayName = "User Jost",
                category = EInkFontCategory.SANS,
                isUserFont = true,
                supportsMedium = true,
                source = EInkFontSource.CustomFiles(
                    regularFile = customVf,
                    italicFile = customVfItal,
                    isVariableUpright = true,
                    isVariableItalic = true,
                    uprightMinWeight = 100,
                    uprightMaxWeight = 900,
                    italicMinWeight = 100,
                    italicMaxWeight = 900,
                    supportsMedium = true,
                    fileStamp = 1L,
                ),
            )
            val userVfCompose = customVfFamily.toComposeFontFamily(EInkFontWeight.REGULAR, context)
            assertFalse(userVfCompose is LoadedFontFamily)
            val userVfNormal = resolver.resolveAsTypeface(userVfCompose, FontWeight.Normal, FontStyle.Normal).value
            val userVfMedSlot = resolver.resolveAsTypeface(userVfCompose, FontWeight.Medium, FontStyle.Normal).value
            val userVfBold = resolver.resolveAsTypeface(userVfCompose, FontWeight.Bold, FontStyle.Normal).value
            val userVfItal = resolver.resolveAsTypeface(userVfCompose, FontWeight.Normal, FontStyle.Italic).value
            assertEquals(700, userVfBold.weight)
            assertTrue(userVfBold.isBold)
            assertTrue(userVfItal.isItalic)

            val userVfMedCompose = customVfFamily.toComposeFontFamily(EInkFontWeight.MEDIUM, context)
            val userVfMedNormal = resolver.resolveAsTypeface(userVfMedCompose, FontWeight.Normal, FontStyle.Normal).value
            assertEquals(400, userVfMedNormal.weight)

            fun measureCustomInk(tf: Typeface): Long {
                val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                    color = Color.BLACK
                    textSize = 48f
                    typeface = tf
                }
                val bmp = Bitmap.createBitmap(240, 80, Bitmap.Config.ARGB_8888)
                bmp.eraseColor(Color.WHITE)
                Canvas(bmp).drawText("Heng", 12f, 58f, paint)
                var ink = 0L
                for (y in 0 until bmp.height) {
                    for (x in 0 until bmp.width) {
                        ink += (255 - Color.red(bmp.getPixel(x, y))).toLong()
                    }
                }
                bmp.recycle()
                return ink
            }
            val userVfRegInk = measureCustomInk(userVfNormal)
            val userVfMedSlotInk = measureCustomInk(userVfMedSlot)
            val userVfMedNormalInk = measureCustomInk(userVfMedNormal)
            assertTrue("Custom VF Med Normal ink ($userVfMedNormalInk) > Regular ink ($userVfRegInk)", userVfMedNormalInk > userVfRegInk)
            assertEquals(userVfMedSlotInk, userVfMedNormalInk)

            val staticReg = File(tempRoot, "StaticLato-Regular.ttf")
            val staticMed = File(tempRoot, "StaticLato-Medium.ttf")
            val staticBold = File(tempRoot, "StaticLato-Bold.ttf")
            File(resFontDir, "lato_regular.ttf").copyTo(staticReg, overwrite = true)
            File(resFontDir, "lato_bold.ttf").copyTo(staticMed, overwrite = true)
            File(resFontDir, "lato_bold.ttf").copyTo(staticBold, overwrite = true)
            val customStaticFamily = EInkFontFamily(
                id = "user_lato_static",
                displayName = "User Lato",
                category = EInkFontCategory.SANS,
                isUserFont = true,
                supportsMedium = false,
                source = EInkFontSource.CustomFiles(
                    regularFile = staticReg,
                    boldFile = staticBold,
                    supportsMedium = false,
                    fileStamp = 2L,
                ),
            )
            val userStaticCompose = customStaticFamily.toComposeFontFamily(EInkFontWeight.REGULAR, context)
            assertFalse(userStaticCompose is LoadedFontFamily)
            val userStaticBold = resolver.resolveAsTypeface(userStaticCompose, FontWeight.Bold, FontStyle.Normal).value
            assertEquals(700, userStaticBold.weight)
            assertTrue(userStaticBold.isBold)

            val customStaticWithMedFamily = EInkFontFamily(
                id = "user_lato_static_med",
                displayName = "User Lato Med",
                category = EInkFontCategory.SANS,
                isUserFont = true,
                supportsMedium = true,
                source = EInkFontSource.CustomFiles(
                    regularFile = staticReg,
                    mediumFile = staticMed,
                    boldFile = staticBold,
                    supportsMedium = true,
                    fileStamp = 3L,
                ),
            )
            val userStaticRegCompose = customStaticWithMedFamily.toComposeFontFamily(EInkFontWeight.REGULAR, context)
            val userStaticMedCompose = customStaticWithMedFamily.toComposeFontFamily(EInkFontWeight.MEDIUM, context)
            val userStaticRegNormal = resolver.resolveAsTypeface(userStaticRegCompose, FontWeight.Normal, FontStyle.Normal).value
            val userStaticMedNormal = resolver.resolveAsTypeface(userStaticMedCompose, FontWeight.Normal, FontStyle.Normal).value
            val userStaticMedBold = resolver.resolveAsTypeface(userStaticMedCompose, FontWeight.Bold, FontStyle.Normal).value
            assertEquals(400, userStaticMedNormal.weight)
            assertEquals(700, userStaticMedBold.weight)
            assertTrue(userStaticMedBold.isBold)
            assertTrue(
                "Custom static Med Normal ink (${measureCustomInk(userStaticMedNormal)}) must exceed Regular ink (${measureCustomInk(userStaticRegNormal)})",
                measureCustomInk(userStaticMedNormal) > measureCustomInk(userStaticRegNormal),
            )
        } finally {
            tempRoot.deleteRecursively()
        }
    }

    @Test
    fun compactFontPickerSheet_hidesWeightToggleWhenUnsupportedAndPreservesMedAcrossFonts() {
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
        composeRule.onNodeWithText("Reg").assertExists()
        composeRule.onNodeWithText("Med").assertExists().assertIsSelected()

        // Selecting Lato (supportsMedium = false) hides Reg/Med without clobbering stored weight
        composeRule.onNodeWithText("Lato").performClick()
        composeRule.waitForIdle()
        assertEquals("lato", selection.fontId)
        assertEquals(EInkFontWeight.MEDIUM, selection.weight)
        composeRule.onNodeWithText("Reg").assertDoesNotExist()
        composeRule.onNodeWithText("Med").assertDoesNotExist()

        // Switching to Inter (supportsMedium = true) restores Reg/Med with Med still selected
        composeRule.onNodeWithText("Inter").performClick()
        composeRule.waitForIdle()
        assertEquals("inter", selection.fontId)
        assertEquals(EInkFontWeight.MEDIUM, selection.weight)
        composeRule.onNodeWithText("Reg").assertExists()
        composeRule.onNodeWithText("Med").assertExists().assertIsSelected()

        // Switching to Serif/Mono 400-only fonts hides Reg/Med
        composeRule.onNodeWithText("Serif").performClick()
        composeRule.onNodeWithText("PT Serif").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithText("Reg").assertDoesNotExist()
        composeRule.onNodeWithText("Med").assertDoesNotExist()

        composeRule.onNodeWithText("Mono").performClick()
        composeRule.onNodeWithText("Hack").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithText("Reg").assertDoesNotExist()
        composeRule.onNodeWithText("Med").assertDoesNotExist()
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
}
