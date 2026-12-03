package com.epod.eink.screenshot

import android.content.ComponentName
import android.content.Context
import androidx.activity.ComponentActivity
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.text.input.rememberTextFieldState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.unit.dp
import androidx.test.core.app.ApplicationProvider
import com.epod.eink.system.LauncherIconStyle
import com.epod.eink.ui.components.EInkButton
import com.epod.eink.ui.components.EInkButtonTone
import com.epod.eink.ui.components.EInkDivider
import com.epod.eink.ui.components.EInkSegmentedToggle
import com.epod.eink.ui.components.EInkSettingsScaffold
import com.epod.eink.ui.components.EInkSwitch
import com.epod.eink.ui.components.EInkTextField
import com.epod.eink.ui.components.EInkToastBanner
import com.epod.eink.ui.components.EInkUiFontPickerScreen
import com.epod.eink.ui.font.EInkFontCatalog
import com.epod.eink.ui.font.EInkFontSelection
import com.epod.eink.ui.font.EInkFontWeight
import com.epod.eink.ui.font.prewarmComposeFontFamily
import com.epod.eink.ui.theme.EInkTheme
import com.epod.eink.ui.theme.NightModeSetting
import com.github.takahirom.roborazzi.captureRoboImage
import java.util.Locale
import java.util.TimeZone
import org.junit.After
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
                    val activityInfo = context.packageManager.getActivityInfo(componentName, 0)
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
                    onSelect = {},
                    onBack = {},
                )
            }
        }
        composeRule.waitForIdle()
        composeRule.onRoot().captureRoboImage()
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
