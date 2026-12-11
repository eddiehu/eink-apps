package com.epod.reader.ui.screens

import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.epod.eink.system.LauncherIconStyle
import com.epod.eink.system.MuditaDisplayMode
import com.epod.eink.ui.components.EInkSettingsScaffold
import com.epod.eink.ui.components.EInkSwitchSettingRow
import com.epod.eink.ui.theme.DarkColorTheme
import com.epod.eink.ui.theme.LightColorTheme
import com.epod.eink.ui.theme.NightModeSetting

internal const val READER_SETTINGS_ESTIMATED_CONTENT_HEIGHT_DP = 310f
internal const val READER_SETTINGS_GAP_COUNT = 10

internal fun computeReaderSettingsEstimatedContentHeightDp(showPostToFeed: Boolean): Float =
    if (showPostToFeed) READER_SETTINGS_ESTIMATED_CONTENT_HEIGHT_DP else 274f

internal fun computeReaderSettingsGapCount(showPostToFeed: Boolean): Int =
    if (showPostToFeed) READER_SETTINGS_GAP_COUNT else 9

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
    muditaDisplayMode: MuditaDisplayMode? = null,
    onSetMuditaDisplayMode: ((MuditaDisplayMode) -> Unit)? = null,
    onSetLightColorTheme: (LightColorTheme) -> Unit = {},
    onSetDarkColorTheme: (DarkColorTheme) -> Unit = {},
    uiFontSummary: String? = null,
    onOpenUiFontPicker: (() -> Unit)? = null,
    customFontFolderLabel: String? = null,
    isScanningCustomFonts: Boolean = false,
    onPickFontFolder: (() -> Unit)? = null,
    onRescanFontFolder: (() -> Unit)? = null,
    onClearFontFolder: (() -> Unit)? = null,
    onOpenDevSettings: () -> Unit,
    onOpenAccounts: () -> Unit = {},
    accountsButtonLabel: String = "Accounts",
    showPostToFeed: Boolean = true,
    modifier: Modifier = Modifier,
    darkAppIcon: Boolean = false,
    onSetDarkAppIcon: (Boolean) -> Unit = {},
    launcherIconStyle: LauncherIconStyle = if (darkAppIcon) LauncherIconStyle.BLACK else LauncherIconStyle.WHITE,
    onSetLauncherIconStyle: (LauncherIconStyle) -> Unit = {},
    appliedHorizontalCutoutDp: Dp = 0.dp,
) {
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
        muditaDisplayMode = muditaDisplayMode,
        onSetMuditaDisplayMode = onSetMuditaDisplayMode,
        lightColorTheme = lightColorTheme,
        onSetLightColorTheme = onSetLightColorTheme,
        darkColorTheme = darkColorTheme,
        onSetDarkColorTheme = onSetDarkColorTheme,
        uiFontSummary = uiFontSummary,
        onOpenUiFontPicker = onOpenUiFontPicker,
        customFontFolderLabel = customFontFolderLabel,
        isScanningCustomFonts = isScanningCustomFonts,
        onPickFontFolder = onPickFontFolder,
        onRescanFontFolder = onRescanFontFolder,
        onClearFontFolder = onClearFontFolder,
        onOpenDevSettings = onOpenDevSettings,
        modifier = modifier,
        wifiOnlyDownloads = wifiOnlyDownloads,
        onSetWifiOnlyDownloads = onSetWifiOnlyDownloads,
        controlMinHeight = 32.dp,
        labelGap = 4.dp,
        useAdaptiveVerticalRhythm = true,
        estimatedContentHeightDp = computeReaderSettingsEstimatedContentHeightDp(showPostToFeed),
        adaptiveGapCount = computeReaderSettingsGapCount(showPostToFeed),
        accountSubtitle = null,
        appliedHorizontalCutoutDp = appliedHorizontalCutoutDp,
        onOpenAccounts = onOpenAccounts,
        accountsButtonLabel = accountsButtonLabel,
        appSpecificSections = if (showPostToFeed) {
            {
                EInkSwitchSettingRow(
                    title = "POST TO FEED",
                    checked = postSessionsToFeed,
                    onCheckedChange = onSetPostSessionsToFeed,
                    minHeight = 32.dp,
                    contentDescription = "Post to Feed",
                )
            }
        } else {
            null
        },
    )
}
