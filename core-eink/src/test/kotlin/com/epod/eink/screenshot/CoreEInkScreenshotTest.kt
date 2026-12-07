package com.epod.eink.screenshot

import android.content.ComponentName
import android.content.Context
import android.content.pm.ActivityInfo
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Typeface
import android.os.Build
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.text.font.FontListFontFamily
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.font.LoadedFontFamily
import androidx.compose.ui.text.font.createFontFamilyResolver
import androidx.compose.ui.text.font.resolveAsTypeface
import com.epod.eink.testutil.ComponentActivityTestWatcher
import com.epod.eink.testutil.prewarmBundledEInkFontsOnce
import com.epod.eink.ui.components.EInkCompactFontPickerSheet
import com.epod.eink.ui.font.EInkFontCategory
import com.epod.eink.ui.font.EInkFontFamily
import com.epod.eink.ui.font.EInkFontSource
import com.epod.eink.ui.font.PlatformSlotComposeFont
import java.io.File
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import androidx.activity.ComponentActivity
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.text.BasicText
import androidx.compose.foundation.text.input.rememberTextFieldState
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.test.core.app.ApplicationProvider
import com.epod.eink.preview.KompaktPreviewMode
import com.epod.eink.system.LauncherIconStyle
import com.epod.eink.ui.components.EInkBottomTabBar
import com.epod.eink.ui.components.EInkBottomTabItem
import com.epod.eink.ui.components.EInkButton
import com.epod.eink.ui.components.EInkButtonTone
import com.epod.eink.ui.components.EInkDivider
import com.epod.eink.ui.components.EInkInlineAction
import com.epod.eink.ui.components.EInkInlineActionRow
import com.epod.eink.ui.components.EInkInlineActionState
import com.epod.eink.ui.components.EInkSegmentedToggle
import com.epod.eink.ui.components.EInkSettingsScaffold
import com.epod.eink.ui.components.EInkSwitch
import com.epod.eink.ui.components.EInkTextField
import com.epod.eink.ui.components.EInkToastBanner
import com.epod.eink.ui.components.EInkTopBar
import com.epod.eink.ui.components.EInkUiFontPickerScreen
import com.epod.eink.ui.components.KompaktPreviewContainer
import com.epod.eink.ui.components.PlayPauseGlyph
import com.epod.eink.ui.components.QueueLastGlyph
import com.epod.eink.ui.components.QueueNextGlyph
import com.epod.eink.ui.components.TrashGlyph
import com.epod.eink.ui.theme.EInkTypography
import com.epod.eink.ui.font.EInkFontCatalog
import com.epod.eink.ui.font.EInkFontSelection
import com.epod.eink.ui.font.EInkFontWeight
import com.epod.eink.ui.font.EInkUiFontScale
import com.epod.eink.ui.font.prewarmComposeFontFamily
import com.epod.eink.ui.theme.DarkColorTheme
import com.epod.eink.ui.theme.EInkTheme
import com.epod.eink.ui.theme.LightColorTheme
import com.epod.eink.ui.theme.NightModeSetting
import com.github.takahirom.roborazzi.captureRoboImage
import java.util.Locale
import java.util.TimeZone
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.RuleChain
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * Pixel-exact Roborazzi screenshot tests for `core-eink` at Mudita Kompakt dimensions (320x533 dp).
 *
 * Note: `EInkDevSettingsScreen` is intentionally omitted because its `LaunchedEffect(Unit)` invokes
 * `PerformanceDiagnostics.sampleSnapshot`, which renders live process RAM (`totalPssMb`,
 * `javaHeapUsedMb`) and CPU time (`cpuTimeMs`) that vary across JVM test runs.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], qualifiers = "w320dp-h533dp-hdpi")
class CoreEInkScreenshotTest {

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

    @Test
    fun settingsScaffold_einkDay() {
        composeRule.setContent {
            EInkTheme(nightMode = false) {
                EInkSettingsScaffold(
                    nightModeSetting = NightModeSetting.OFF,
                    darkAppIcon = false,
                    onBack = {},
                    onSetNightModeSetting = {},
                    onSetDarkAppIcon = {},
                    launcherIconStyle = LauncherIconStyle.WHITE,
                    onSetLauncherIconStyle = {},
                    nonEInkMode = false,
                    onSetNonEInkMode = {},
                    uiFontSummary = "Lato",
                    onOpenUiFontPicker = {},
                    customFontFolderLabel = "Fonts \u00B7 3 fonts",
                    onPickFontFolder = {},
                    onRescanFontFolder = {},
                    onClearFontFolder = {},
                    onOpenDevSettings = {},
                    onSignOut = {},
                    wifiOnlyDownloads = true,
                    onSetWifiOnlyDownloads = {},
                    accountSubtitle = "reader@example.com",
                )
            }
        }
        composeRule.waitForIdle()
        composeRule.onRoot().captureRoboImage()
    }

    @Test
    fun settingsScaffold_einkNight() {
        composeRule.setContent {
            EInkTheme(nightMode = true) {
                EInkSettingsScaffold(
                    nightModeSetting = NightModeSetting.ON,
                    darkAppIcon = true,
                    onBack = {},
                    onSetNightModeSetting = {},
                    onSetDarkAppIcon = {},
                    launcherIconStyle = LauncherIconStyle.BLACK,
                    onSetLauncherIconStyle = {},
                    nonEInkMode = false,
                    onSetNonEInkMode = {},
                    uiFontSummary = "Lato",
                    onOpenUiFontPicker = {},
                    customFontFolderLabel = "Fonts \u00B7 3 fonts",
                    onPickFontFolder = {},
                    onRescanFontFolder = {},
                    onClearFontFolder = {},
                    onOpenDevSettings = {},
                    onSignOut = {},
                    wifiOnlyDownloads = true,
                    onSetWifiOnlyDownloads = {},
                    accountSubtitle = "reader@example.com",
                )
            }
        }
        composeRule.waitForIdle()
        composeRule.onRoot().captureRoboImage()
    }

    @Test
    fun primitivesShowcase_einkDay() {
        composeRule.setContent {
            EInkTheme(nightMode = false) {
                PrimitivesShowcaseContent()
            }
        }
        composeRule.waitForIdle()
        composeRule.onRoot().captureRoboImage()
    }

    @Test
    fun primitivesShowcase_einkNight() {
        composeRule.setContent {
            EInkTheme(nightMode = true) {
                PrimitivesShowcaseContent()
            }
        }
        composeRule.waitForIdle()
        composeRule.onRoot().captureRoboImage()
    }

    @Test
    fun uiFontPickerScreen_einkDay() {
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
                    onSelect = {},
                    onBack = {},
                )
            }
        }
        composeRule.waitForIdle()
        composeRule.onRoot().captureRoboImage()
    }

    @Test
    fun uiFontPickerScreen_largeScale_einkDay() {
        composeRule.setContent {
            EInkTheme(nightMode = false, uiFontScalePercent = 120) {
                EInkUiFontPickerScreen(
                    selection = EInkFontSelection(
                        fontId = EInkFontCatalog.DEFAULT_UI_FONT_ID,
                        weight = EInkFontWeight.REGULAR,
                    ),
                    userFonts = emptyList(),
                    uiFontScalePercent = 120,
                    onSelectUiFontScalePercent = {},
                    onSelect = {},
                    onBack = {},
                )
            }
        }
        composeRule.waitForIdle()
        composeRule.onRoot().captureRoboImage()
    }

    @Test
    fun settingsScaffold_largeUiFont_einkDay() {
        composeRule.setContent {
            EInkTheme(nightMode = false, uiFontScalePercent = 120) {
                EInkSettingsScaffold(
                    nightModeSetting = NightModeSetting.OFF,
                    darkAppIcon = false,
                    onBack = {},
                    onSetNightModeSetting = {},
                    onSetDarkAppIcon = {},
                    launcherIconStyle = LauncherIconStyle.WHITE,
                    onSetLauncherIconStyle = {},
                    nonEInkMode = false,
                    onSetNonEInkMode = {},
                    uiFontSummary = "Lato \u00B7 120%",
                    onOpenUiFontPicker = {},
                    customFontFolderLabel = "Fonts \u00B7 3 fonts",
                    onPickFontFolder = {},
                    onRescanFontFolder = {},
                    onClearFontFolder = {},
                    onOpenDevSettings = {},
                    onSignOut = {},
                    wifiOnlyDownloads = true,
                    onSetWifiOnlyDownloads = {},
                    accountSubtitle = "reader@example.com",
                )
            }
        }
        composeRule.waitForIdle()
        composeRule.onRoot().captureRoboImage()
    }

    @Test
    fun inlineActionRow_einkDay() {
        composeRule.setContent {
            EInkTheme(nightMode = false) {
                InlineActionRowShowcaseContent(slotHeightDp = 77)
            }
        }
        composeRule.waitForIdle()
        composeRule.onRoot().captureRoboImage()
    }

    @Test
    fun inlineActionRow_einkNight() {
        composeRule.setContent {
            EInkTheme(nightMode = true) {
                InlineActionRowShowcaseContent(slotHeightDp = 77)
            }
        }
        composeRule.waitForIdle()
        composeRule.onRoot().captureRoboImage()
    }

    @Test
    fun settingsScaffold_nonEInkTonal_sepia() {
        composeRule.setContent {
            EInkTheme(
                nightMode = false,
                nonEInkMode = true,
                lightColorTheme = LightColorTheme.SEPIA,
            ) {
                EInkSettingsScaffold(
                    nightModeSetting = NightModeSetting.OFF,
                    darkAppIcon = false,
                    onBack = {},
                    onSetNightModeSetting = {},
                    onSetDarkAppIcon = {},
                    launcherIconStyle = LauncherIconStyle.BLUE,
                    onSetLauncherIconStyle = {},
                    nonEInkMode = true,
                    onSetNonEInkMode = {},
                    lightColorTheme = LightColorTheme.SEPIA,
                    onSetLightColorTheme = {},
                    uiFontSummary = "Lato",
                    onOpenUiFontPicker = {},
                    customFontFolderLabel = "Fonts \u00B7 3 fonts",
                    onPickFontFolder = {},
                    onRescanFontFolder = {},
                    onClearFontFolder = {},
                    onOpenDevSettings = {},
                    onSignOut = {},
                    wifiOnlyDownloads = true,
                    onSetWifiOnlyDownloads = {},
                    accountSubtitle = "reader@example.com",
                )
            }
        }
        composeRule.waitForIdle()
        composeRule.onRoot().captureRoboImage()
    }

    @Test
    fun settingsScaffold_nonEInkTonal_navyDark_largeScale() {
        composeRule.setContent {
            EInkTheme(
                nightMode = true,
                nonEInkMode = true,
                darkColorTheme = DarkColorTheme.NAVY,
                uiFontScalePercent = 140,
            ) {
                EInkSettingsScaffold(
                    nightModeSetting = NightModeSetting.ON,
                    darkAppIcon = true,
                    onBack = {},
                    onSetNightModeSetting = {},
                    onSetDarkAppIcon = {},
                    launcherIconStyle = LauncherIconStyle.NAVY,
                    onSetLauncherIconStyle = {},
                    nonEInkMode = true,
                    onSetNonEInkMode = {},
                    darkColorTheme = DarkColorTheme.NAVY,
                    onSetDarkColorTheme = {},
                    uiFontSummary = "Lato \u00B7 140%",
                    onOpenUiFontPicker = {},
                    customFontFolderLabel = "Fonts \u00B7 3 fonts",
                    onPickFontFolder = {},
                    onRescanFontFolder = {},
                    onClearFontFolder = {},
                    onOpenDevSettings = {},
                    onSignOut = {},
                    wifiOnlyDownloads = true,
                    onSetWifiOnlyDownloads = {},
                    accountSubtitle = "reader@example.com",
                )
            }
        }
        composeRule.waitForIdle()
        composeRule.onRoot().captureRoboImage()
    }

    @Test
    fun primitivesShowcase_nonEInkTonal() {
        composeRule.setContent {
            EInkTheme(
                nightMode = false,
                nonEInkMode = true,
                lightColorTheme = LightColorTheme.SEPIA,
            ) {
                PrimitivesShowcaseContent()
            }
        }
        composeRule.waitForIdle()
        composeRule.onRoot().captureRoboImage()
    }

    @Test
    fun inlineActionRow_nonEInkTonal() {
        composeRule.setContent {
            EInkTheme(
                nightMode = false,
                nonEInkMode = true,
                lightColorTheme = LightColorTheme.SEPIA,
            ) {
                InlineActionRowShowcaseContent(slotHeightDp = 77)
            }
        }
        composeRule.waitForIdle()
        composeRule.onRoot().captureRoboImage()
    }

    @Test
    fun inlineActionRow_largeScale_einkDay() {
        composeRule.setContent {
            EInkTheme(nightMode = false, uiFontScalePercent = 140) {
                InlineActionRowShowcaseContent(slotHeightDp = 97)
            }
        }
        composeRule.waitForIdle()
        composeRule.onRoot().captureRoboImage()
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
    @Config(qualifiers = "w411dp-h915dp-xxhdpi")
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
}

@androidx.compose.runtime.Composable
private fun PrimitivesShowcaseContent() {
    val textFieldState = rememberTextFieldState(initialText = "reader@example.com")
    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(EInkTheme.colors.background)
            .padding(14.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            EInkButton(
                text = "Primary Filled",
                onClick = {},
                filled = true,
                modifier = Modifier.weight(1f),
            )
            EInkButton(
                text = "Outlined",
                onClick = {},
                filled = false,
                modifier = Modifier.weight(1f),
            )
        }
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            EInkButton(
                text = "Delete",
                onClick = {},
                filled = true,
                tone = EInkButtonTone.DESTRUCTIVE,
                modifier = Modifier.weight(1f),
            )
            EInkButton(
                text = "Disabled",
                onClick = {},
                enabled = false,
                modifier = Modifier.weight(1f),
            )
        }
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(16.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            EInkSwitch(
                checked = true,
                onCheckedChange = {},
                contentDescription = "Enabled switch",
            )
            EInkSwitch(
                checked = false,
                onCheckedChange = {},
                contentDescription = "Disabled switch",
            )
        }
        EInkSegmentedToggle(
            options = listOf("Feed", "Later", "Books"),
            selectedIndex = 1,
            onSelect = {},
            modifier = Modifier.fillMaxWidth(),
        )
        EInkTextField(
            state = textFieldState,
            contentDescription = "Email",
            modifier = Modifier.fillMaxWidth(),
        )
        EInkDivider(thickness = 1.dp)
        EInkToastBanner(
            text = "Saved to Later",
            modifier = Modifier.align(Alignment.CenterHorizontally),
        )
    }
}

@androidx.compose.runtime.Composable
private fun InlineActionRowShowcaseContent(slotHeightDp: Int) {
    val colors = EInkTheme.colors
    val threeActionState = androidx.compose.runtime.remember {
        EInkInlineActionState().apply { open("three") }
    }
    val fourActionState = androidx.compose.runtime.remember {
        EInkInlineActionState().apply { open("four") }
    }
    val closedState = androidx.compose.runtime.remember { EInkInlineActionState() }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(colors.background),
    ) {
        EInkTopBar(
            leftContent = {
                BasicText(
                    text = "Inline Actions",
                    style = EInkTypography.headerTitle.copy(color = colors.ink),
                )
            },
        )
        Box(modifier = Modifier.fillMaxWidth().height(slotHeightDp.dp)) {
            EInkInlineActionRow(
                itemKey = "closed-top",
                state = closedState,
                actions = emptyList(),
                onClick = {},
                modifier = Modifier.fillMaxSize(),
            ) {
                Column(
                    modifier = Modifier
                        .fillMaxSize()
                        .padding(horizontal = 12.dp, vertical = 6.dp),
                    verticalArrangement = Arrangement.Center,
                ) {
                    BasicText(
                        text = "Closed Sample Row",
                        style = EInkTypography.rowTitle.copy(color = colors.ink),
                        maxLines = 1,
                    )
                    BasicText(
                        text = "Today · 34m · Queued",
                        style = EInkTypography.caption.copy(color = colors.inkSecondary),
                        maxLines = 1,
                    )
                }
            }
        }
        EInkDivider(thickness = 1.dp)
        Box(modifier = Modifier.fillMaxWidth().height(slotHeightDp.dp)) {
            EInkInlineActionRow(
                itemKey = "three",
                state = threeActionState,
                actions = listOf(
                    EInkInlineAction(
                        id = "now",
                        label = "Play Now",
                        tone = EInkButtonTone.PRIMARY,
                        icon = { c, m -> PlayPauseGlyph(isPlaying = false, color = c, modifier = m) },
                    ) {},
                    EInkInlineAction(
                        id = "next",
                        label = "Play Next",
                        tone = EInkButtonTone.NEUTRAL,
                        icon = { c, m -> QueueNextGlyph(color = c, modifier = m) },
                    ) {},
                    EInkInlineAction(
                        id = "last",
                        label = "Play Last",
                        tone = EInkButtonTone.NEUTRAL,
                        icon = { c, m -> QueueLastGlyph(color = c, modifier = m) },
                    ) {},
                ),
                onClick = {},
                modifier = Modifier.fillMaxSize(),
            ) {}
        }
        EInkDivider(thickness = 1.dp)
        Box(modifier = Modifier.fillMaxWidth().height(slotHeightDp.dp)) {
            EInkInlineActionRow(
                itemKey = "four",
                state = fourActionState,
                actions = listOf(
                    EInkInlineAction(
                        id = "now",
                        label = "Play Now",
                        tone = EInkButtonTone.PRIMARY,
                        icon = { c, m -> PlayPauseGlyph(isPlaying = false, color = c, modifier = m) },
                    ) {},
                    EInkInlineAction(
                        id = "next",
                        label = "Play Next",
                        tone = EInkButtonTone.NEUTRAL,
                        icon = { c, m -> QueueNextGlyph(color = c, modifier = m) },
                    ) {},
                    EInkInlineAction(
                        id = "last",
                        label = "Play Last",
                        tone = EInkButtonTone.NEUTRAL,
                        icon = { c, m -> QueueLastGlyph(color = c, modifier = m) },
                    ) {},
                    EInkInlineAction(
                        id = "rm",
                        label = "Remove",
                        tone = EInkButtonTone.DESTRUCTIVE,
                        icon = { c, m -> TrashGlyph(color = c, modifier = m) },
                    ) {},
                ),
                onClick = {},
                modifier = Modifier.fillMaxSize(),
            ) {}
        }
        EInkDivider(thickness = 1.dp)
        Spacer(modifier = Modifier.weight(1f))
        EInkBottomTabBar(
            tabs = listOf(
                EInkBottomTabItem("feed", "Feed"),
                EInkBottomTabItem("up_next", "Up Next"),
            ),
            selectedKey = "feed",
            onSelectTab = {},
        )
    }
}
