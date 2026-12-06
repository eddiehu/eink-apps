package com.epod.eink.screenshot

import android.content.ComponentName
import android.content.Context
import android.content.pm.ActivityInfo
import android.content.pm.PackageManager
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
import com.epod.eink.ui.theme.EInkTheme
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
import org.junit.rules.TestWatcher
import org.junit.runner.Description
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows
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
        .outerRule(
            object : TestWatcher() {
                override fun starting(description: Description) {
                    val context = ApplicationProvider.getApplicationContext<Context>()
                    val componentName = ComponentName(context, ComponentActivity::class.java)
                    val activityInfo = try {
                        context.packageManager.getActivityInfo(componentName, 0)
                    } catch (_: PackageManager.NameNotFoundException) {
                        ActivityInfo().apply {
                            name = ComponentActivity::class.java.name
                            packageName = context.packageName
                            applicationInfo = context.applicationInfo
                            exported = true
                        }
                    }
                    activityInfo.theme = android.R.style.Theme_DeviceDefault_NoActionBar
                    Shadows.shadowOf(context.packageManager).addOrUpdateActivity(activityInfo)
                }
            },
        )
        .around(composeRule)

    private lateinit var previousLocale: Locale
    private lateinit var previousTimeZone: TimeZone

    @Before
    fun setUp() {
        previousLocale = Locale.getDefault()
        previousTimeZone = TimeZone.getDefault()
        Locale.setDefault(Locale.US)
        TimeZone.setDefault(TimeZone.getTimeZone("UTC"))

        val context = ApplicationProvider.getApplicationContext<Context>()
        for (font in EInkFontCatalog.bundledFonts) {
            prewarmComposeFontFamily(
                family = font,
                preferredWeight = EInkFontWeight.REGULAR,
                context = context,
            )
            if (font.supportsMedium) {
                prewarmComposeFontFamily(
                    family = font,
                    preferredWeight = EInkFontWeight.MEDIUM,
                    context = context,
                )
            }
        }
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
        for (expectedSans in listOf("Inter", "Jost", "Lato", "System Sans")) {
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
