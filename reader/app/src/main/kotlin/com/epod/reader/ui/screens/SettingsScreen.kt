package com.epod.reader.ui.screens

import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.epod.eink.system.LauncherIconStyle
import com.epod.eink.ui.components.EInkSegmentedToggle
import com.epod.eink.ui.components.EInkSettingSection
import com.epod.eink.ui.components.EInkSettingsScaffold
import com.epod.eink.ui.components.shouldShowDarkThemeSetting
import com.epod.eink.ui.components.shouldShowLightThemeSetting
import com.epod.eink.ui.theme.DarkColorTheme
import com.epod.eink.ui.theme.LightColorTheme
import com.epod.eink.ui.theme.NightModeSetting

internal const val READER_SETTINGS_ESTIMATED_CONTENT_HEIGHT_DP = 316f
internal const val READER_SETTINGS_GAP_COUNT = 5
private const val READER_SETTINGS_THEME_ROW_HEIGHT_DP = 56f
private const val READER_SETTINGS_EXPANDED_ICON_EXTRA_HEIGHT_DP = 96f

@Composable
fun SettingsScreen(
    nightModeSetting: NightModeSetting,
    wifiOnlyDownloads: Boolean,
    postSessionsToFeed: Boolean,
    nonEInkMode: Boolean = false,
    lightColorTheme: LightColorTheme = LightColorTheme.WHITE,
    darkColorTheme: DarkColorTheme = DarkColorTheme.BLACK,
    onBack: () -> Unit,
    onSetNightModeSetting: (NightModeSetting) -> Unit,
    onSetWifiOnlyDownloads: (Boolean) -> Unit,
    onSetPostSessionsToFeed: (Boolean) -> Unit,
    onSetNonEInkMode: (Boolean) -> Unit = {},
    onSetLightColorTheme: (LightColorTheme) -> Unit = {},
    onSetDarkColorTheme: (DarkColorTheme) -> Unit = {},
    onOpenDevSettings: () -> Unit,
    onSignOut: () -> Unit,
    modifier: Modifier = Modifier,
    darkAppIcon: Boolean = false,
    onSetDarkAppIcon: (Boolean) -> Unit = {},
    launcherIconStyle: LauncherIconStyle = if (darkAppIcon) LauncherIconStyle.BLACK else LauncherIconStyle.WHITE,
    onSetLauncherIconStyle: (LauncherIconStyle) -> Unit = {},
) {
    val visibleThemeRows = (if (shouldShowLightThemeSetting(nonEInkMode, nightModeSetting)) 1 else 0) +
        (if (shouldShowDarkThemeSetting(nonEInkMode, nightModeSetting)) 1 else 0)
    EInkSettingsScaffold(
        nightModeSetting = nightModeSetting,
        darkAppIcon = darkAppIcon,
        onBack = onBack,
        onSetNightModeSetting = onSetNightModeSetting,
        onSetDarkAppIcon = onSetDarkAppIcon,
        launcherIconStyle = launcherIconStyle,
        onSetLauncherIconStyle = onSetLauncherIconStyle,
        nonEInkMode = nonEInkMode,
        onSetNonEInkMode = onSetNonEInkMode,
        lightColorTheme = lightColorTheme,
        onSetLightColorTheme = onSetLightColorTheme,
        darkColorTheme = darkColorTheme,
        onSetDarkColorTheme = onSetDarkColorTheme,
        onOpenDevSettings = onOpenDevSettings,
        onSignOut = onSignOut,
        modifier = modifier,
        wifiOnlyDownloads = wifiOnlyDownloads,
        onSetWifiOnlyDownloads = onSetWifiOnlyDownloads,
        twoColumnAppearanceRow = true,
        controlMinHeight = 36.dp,
        labelGap = 4.dp,
        useAdaptiveVerticalRhythm = true,
        estimatedContentHeightDp = READER_SETTINGS_ESTIMATED_CONTENT_HEIGHT_DP +
            visibleThemeRows * READER_SETTINGS_THEME_ROW_HEIGHT_DP +
            (if (nonEInkMode) READER_SETTINGS_EXPANDED_ICON_EXTRA_HEIGHT_DP else 0f),
        adaptiveGapCount = READER_SETTINGS_GAP_COUNT + visibleThemeRows + (if (nonEInkMode) 1 else 0),
        appSpecificSections = {
            EInkSettingSection(title = "READWISE BOOKS FEED", labelGap = 4.dp) {
                EInkSegmentedToggle(
                    options = listOf("Private", "Post to Feed"),
                    selectedIndex = if (postSessionsToFeed) 1 else 0,
                    onSelect = { idx -> onSetPostSessionsToFeed(idx == 1) },
                    minHeight = 36.dp,
                    modifier = Modifier.fillMaxWidth(),
                )
            }
        },
    )
}
