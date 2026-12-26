package com.epod.eink.screenshot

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
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.unit.dp
import com.epod.eink.system.LauncherIconStyle
import com.epod.eink.system.MuditaDisplayMode
import com.epod.eink.test.createKompaktComposeRule
import com.epod.eink.ui.components.EInkAppearanceScreen
import com.epod.eink.ui.components.EInkBottomTabBar
import com.epod.eink.ui.components.EInkBottomTabItem
import com.epod.eink.ui.components.EInkButton
import com.epod.eink.ui.components.EInkButtonTone
import com.epod.eink.ui.components.EInkCompactFontPickerSheet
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
import com.epod.eink.ui.components.PlayPauseGlyph
import com.epod.eink.ui.components.QueueLastGlyph
import com.epod.eink.ui.components.QueueNextGlyph
import com.epod.eink.ui.components.TrashGlyph
import com.epod.eink.ui.font.EInkFontCatalog
import com.epod.eink.ui.font.EInkFontSelection
import com.epod.eink.ui.font.EInkFontWeight
import com.epod.eink.ui.font.EInkUiFontScale
import com.epod.eink.ui.theme.DarkColorTheme
import com.epod.eink.ui.theme.EInkTheme
import com.epod.eink.ui.theme.EInkTypography
import com.epod.eink.ui.theme.LightColorTheme
import com.epod.eink.ui.theme.NightModeSetting
import com.github.takahirom.roborazzi.captureRoboImage
import org.junit.Rule
import org.junit.Test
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

    @get:Rule
    val composeRule = createKompaktComposeRule(
        prewarmFonts = true,
        fixedLocaleUtc = true,
    )

    @Test
    fun settingsScaffold_einkDay() {
        composeRule.setContent {
            EInkTheme(nightMode = false) {
                EInkSettingsScaffold(
                    onBack = {},
                    nonEInkMode = false,
                    onSetNonEInkMode = {},
                    appearanceSummary = "Light",
                    onOpenAppearance = {},
                    uiFontSummary = "Lato",
                    onOpenUiFontPicker = {},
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
                    onBack = {},
                    nonEInkMode = false,
                    onSetNonEInkMode = {},
                    appearanceSummary = "Dark",
                    onOpenAppearance = {},
                    uiFontSummary = "Lato",
                    onOpenUiFontPicker = {},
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
                    customFontFolderLabel = "Fonts \u00B7 3 fonts",
                    onPickCustomFontFolder = {},
                    onRescanCustomFontFolder = {},
                    onClearCustomFontFolder = {},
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
    fun settingsScaffold_nonEInkTonal_sepia() {
        composeRule.setContent {
            EInkTheme(
                nightMode = false,
                nonEInkMode = true,
                lightColorTheme = LightColorTheme.SEPIA,
            ) {
                EInkSettingsScaffold(
                    onBack = {},
                    nonEInkMode = true,
                    onSetNonEInkMode = {},
                    appearanceSummary = "Sepia",
                    onOpenAppearance = {},
                    uiFontSummary = "Lato",
                    onOpenUiFontPicker = {},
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
                    onBack = {},
                    nonEInkMode = true,
                    onSetNonEInkMode = {},
                    appearanceSummary = "Navy",
                    onOpenAppearance = {},
                    uiFontSummary = "Lato \u00B7 140%",
                    onOpenUiFontPicker = {},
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
    fun appearanceScreen_einkDay() {
        composeRule.setContent {
            EInkTheme(nightMode = false) {
                EInkAppearanceScreen(
                    nightModeSetting = NightModeSetting.OFF,
                    onBack = {},
                    onSetNightModeSetting = {},
                    launcherIconStyle = LauncherIconStyle.WHITE,
                    onSetLauncherIconStyle = {},
                    nonEInkMode = false,
                    muditaDisplayMode = MuditaDisplayMode.CLEAR,
                    onSetMuditaDisplayMode = {},
                )
            }
        }
        composeRule.waitForIdle()
        composeRule.onRoot().captureRoboImage()
    }

    @Test
    fun appearanceScreen_einkNight() {
        composeRule.setContent {
            EInkTheme(nightMode = true) {
                EInkAppearanceScreen(
                    nightModeSetting = NightModeSetting.ON,
                    onBack = {},
                    onSetNightModeSetting = {},
                    launcherIconStyle = LauncherIconStyle.BLACK,
                    onSetLauncherIconStyle = {},
                    nonEInkMode = false,
                    muditaDisplayMode = MuditaDisplayMode.QUALITY,
                    onSetMuditaDisplayMode = {},
                )
            }
        }
        composeRule.waitForIdle()
        composeRule.onRoot().captureRoboImage()
    }

    @Test
    fun appearanceScreen_nonEInkTonal_sepia() {
        composeRule.setContent {
            EInkTheme(
                nightMode = false,
                nonEInkMode = true,
                lightColorTheme = LightColorTheme.SEPIA,
            ) {
                EInkAppearanceScreen(
                    nightModeSetting = NightModeSetting.AUTO,
                    onBack = {},
                    onSetNightModeSetting = {},
                    launcherIconStyle = LauncherIconStyle.BLUE,
                    onSetLauncherIconStyle = {},
                    nonEInkMode = true,
                    lightColorTheme = LightColorTheme.SEPIA,
                    onSetLightColorTheme = {},
                    darkColorTheme = DarkColorTheme.DARK_GRAY,
                    onSetDarkColorTheme = {},
                )
            }
        }
        composeRule.waitForIdle()
        composeRule.onRoot().captureRoboImage()
    }

    @Test
    fun appearanceScreen_nonEInkTonal_navyDark_140Scale() {
        composeRule.setContent {
            EInkTheme(
                nightMode = true,
                nonEInkMode = true,
                darkColorTheme = DarkColorTheme.NAVY,
                uiFontScalePercent = 140,
            ) {
                EInkAppearanceScreen(
                    nightModeSetting = NightModeSetting.ON,
                    onBack = {},
                    onSetNightModeSetting = {},
                    launcherIconStyle = LauncherIconStyle.NAVY,
                    onSetLauncherIconStyle = {},
                    nonEInkMode = true,
                    lightColorTheme = LightColorTheme.WHITE,
                    onSetLightColorTheme = {},
                    darkColorTheme = DarkColorTheme.NAVY,
                    onSetDarkColorTheme = {},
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
    fun uiFontPickerScreen_140Scale_einkDay() {
        composeRule.setContent {
            EInkTheme(nightMode = false, uiFontScalePercent = 140) {
                EInkUiFontPickerScreen(
                    selection = EInkFontSelection(
                        fontId = EInkFontCatalog.DEFAULT_UI_FONT_ID,
                        weight = EInkFontWeight.REGULAR,
                    ),
                    userFonts = emptyList(),
                    uiFontScalePercent = 140,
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
    fun uiFontPickerScreen_widthAdjusted_einkDay() {
        composeRule.setContent {
            EInkTheme(nightMode = false) {
                EInkUiFontPickerScreen(
                    selection = EInkFontSelection(
                        fontId = "roboto",
                        weight = EInkFontWeight.REGULAR,
                        widthPercent = 85,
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
    fun compactFontPickerSheet_einkDay() {
        composeRule.setContent {
            EInkTheme(nightMode = false) {
                EInkCompactFontPickerSheet(
                    title = "Font (Later)",
                    selection = EInkFontSelection(
                        fontId = "jost",
                        weight = EInkFontWeight.MEDIUM,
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

    @Test
    fun compactFontPickerSheet_weightAndWidth_einkDay() {
        composeRule.setContent {
            EInkTheme(nightMode = false) {
                EInkCompactFontPickerSheet(
                    title = "Font (Later)",
                    selection = EInkFontSelection(
                        fontId = "noto_serif",
                        weight = EInkFontWeight.SEMIBOLD,
                        widthPercent = 85,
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

    @Test
    fun compactFontPickerSheet_einkDay_semibold_140Scale() {
        composeRule.setContent {
            EInkTheme(nightMode = false, uiFontScalePercent = 140) {
                EInkCompactFontPickerSheet(
                    title = "Font (Later)",
                    selection = EInkFontSelection(
                        fontId = "noto_serif",
                        weight = EInkFontWeight.SEMIBOLD,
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

    @Test
    fun compactFontPickerSheet_weightAndWidth_nonEInkTonal() {
        composeRule.setContent {
            EInkTheme(
                nightMode = false,
                nonEInkMode = true,
                lightColorTheme = LightColorTheme.SEPIA,
            ) {
                EInkCompactFontPickerSheet(
                    title = "Font (Later)",
                    selection = EInkFontSelection(
                        fontId = "noto_serif",
                        weight = EInkFontWeight.SEMIBOLD,
                        widthPercent = 85,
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

    @Test
    fun compactFontPickerSheet_disabledAxes_nonEInkTonal() {
        composeRule.setContent {
            EInkTheme(
                nightMode = false,
                nonEInkMode = true,
                lightColorTheme = LightColorTheme.SEPIA,
            ) {
                EInkCompactFontPickerSheet(
                    title = "Font (Later)",
                    selection = EInkFontSelection(
                        fontId = "lato",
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
