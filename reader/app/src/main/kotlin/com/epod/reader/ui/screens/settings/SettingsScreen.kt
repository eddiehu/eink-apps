package com.epod.reader.ui.screens

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.epod.eink.ui.components.EInkNavigationSettingRow
import com.epod.eink.ui.components.EInkSettingsScaffold
import com.epod.eink.ui.components.EInkSwitchSettingRow
import com.epod.eink.ui.components.formatAppearanceSummary
import com.epod.eink.ui.theme.DarkColorTheme
import com.epod.eink.ui.theme.LightColorTheme
import com.epod.eink.ui.theme.NightModeSetting

internal const val READER_SETTINGS_ESTIMATED_CONTENT_HEIGHT_DP = 290f
internal const val READER_SETTINGS_GAP_COUNT = 9

internal fun computeReaderSettingsEstimatedContentHeightDp(showPostToFeed: Boolean): Float =
    if (showPostToFeed) READER_SETTINGS_ESTIMATED_CONTENT_HEIGHT_DP else 254f

internal fun computeReaderSettingsGapCount(showPostToFeed: Boolean): Int =
    if (showPostToFeed) READER_SETTINGS_GAP_COUNT else 8

@Composable
fun SettingsScreen(
    nightModeSetting: NightModeSetting,
    wifiOnlyDownloads: Boolean,
    postSessionsToFeed: Boolean,
    nonEInkMode: Boolean = false,
    lightColorTheme: LightColorTheme = LightColorTheme.WHITE,
    darkColorTheme: DarkColorTheme = DarkColorTheme.BLACK,
    onBack: () -> Unit,
    onSetWifiOnlyDownloads: (Boolean) -> Unit,
    onSetPostSessionsToFeed: (Boolean) -> Unit,
    onSetNonEInkMode: (Boolean) -> Unit = {},
    appearanceSummary: String? = null,
    onOpenAppearance: () -> Unit = {},
    uiFontSummary: String? = null,
    onOpenUiFontPicker: (() -> Unit)? = null,
    onOpenDevSettings: () -> Unit,
    onOpenAccounts: () -> Unit = {},
    accountsButtonLabel: String = "Accounts",
    xRaySummary: String = "Not Set",
    onOpenXRayConfig: () -> Unit = {},
    showPostToFeed: Boolean = true,
    modifier: Modifier = Modifier,
    appliedHorizontalCutoutDp: Dp = 0.dp,
) {
    val resolvedAppearanceSummary = appearanceSummary ?: formatAppearanceSummary(
        nightModeSetting = nightModeSetting,
        nonEInkMode = nonEInkMode,
        lightColorTheme = lightColorTheme,
        darkColorTheme = darkColorTheme,
        isSystemInDarkTheme = isSystemInDarkTheme(),
    )
    val resolvedXRaySummary = xRaySummary.ifBlank { "Not Set" }

    EInkSettingsScaffold(
        onBack = onBack,
        onOpenDevSettings = onOpenDevSettings,
        modifier = modifier,
        nonEInkMode = nonEInkMode,
        onSetNonEInkMode = onSetNonEInkMode,
        appearanceSummary = resolvedAppearanceSummary,
        onOpenAppearance = onOpenAppearance,
        uiFontSummary = uiFontSummary,
        onOpenUiFontPicker = onOpenUiFontPicker,
        wifiOnlyDownloads = wifiOnlyDownloads,
        onSetWifiOnlyDownloads = onSetWifiOnlyDownloads,
        controlMinHeight = 36.dp,
        labelGap = 4.dp,
        useAdaptiveVerticalRhythm = true,
        estimatedContentHeightDp = computeReaderSettingsEstimatedContentHeightDp(showPostToFeed),
        adaptiveGapCount = computeReaderSettingsGapCount(showPostToFeed),
        accountSubtitle = null,
        appliedHorizontalCutoutDp = appliedHorizontalCutoutDp,
        onOpenAccounts = onOpenAccounts,
        accountsButtonLabel = accountsButtonLabel,
        appSpecificSections = {
            if (showPostToFeed) {
                EInkSwitchSettingRow(
                    title = "POST TO FEED",
                    checked = postSessionsToFeed,
                    onCheckedChange = onSetPostSessionsToFeed,
                    minHeight = 36.dp,
                    contentDescription = "Post to Feed",
                )
            }
            EInkNavigationSettingRow(
                title = "AI X-RAY",
                value = resolvedXRaySummary,
                onClick = onOpenXRayConfig,
                minHeight = 36.dp,
                contentDescription = "AI X-Ray: $resolvedXRaySummary",
            )
        },
    )
}
