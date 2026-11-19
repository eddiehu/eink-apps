package com.epod.reader.ui.screens

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.epod.eink.ui.components.EInkSegmentedToggle
import com.epod.eink.ui.components.EInkSettingSection
import com.epod.eink.ui.components.EInkSettingsScaffold

internal const val READER_SETTINGS_ESTIMATED_CONTENT_HEIGHT_DP = 316f
internal const val READER_SETTINGS_GAP_COUNT = 5

@Composable
fun SettingsScreen(
    nightMode: Boolean,
    wifiOnlyDownloads: Boolean,
    postSessionsToFeed: Boolean,
    feedMarkSeenOnFlip: Boolean = true,
    animateGifs: Boolean = false,
    onBack: () -> Unit,
    onSetNightMode: (Boolean) -> Unit,
    onSetWifiOnlyDownloads: (Boolean) -> Unit,
    onSetPostSessionsToFeed: (Boolean) -> Unit,
    onSetFeedMarkSeenOnFlip: (Boolean) -> Unit = {},
    onSetAnimateGifs: (Boolean) -> Unit = {},
    onOpenDevSettings: () -> Unit,
    onSignOut: () -> Unit,
    modifier: Modifier = Modifier,
    darkAppIcon: Boolean = false,
    onSetDarkAppIcon: (Boolean) -> Unit = {},
) {
    EInkSettingsScaffold(
        nightMode = nightMode,
        darkAppIcon = darkAppIcon,
        onBack = onBack,
        onSetNightMode = onSetNightMode,
        onSetDarkAppIcon = onSetDarkAppIcon,
        onOpenDevSettings = onOpenDevSettings,
        onSignOut = onSignOut,
        modifier = modifier,
        wifiOnlyDownloads = wifiOnlyDownloads,
        onSetWifiOnlyDownloads = onSetWifiOnlyDownloads,
        twoColumnAppearanceRow = true,
        controlMinHeight = 36.dp,
        labelGap = 4.dp,
        useAdaptiveVerticalRhythm = true,
        estimatedContentHeightDp = READER_SETTINGS_ESTIMATED_CONTENT_HEIGHT_DP,
        adaptiveGapCount = READER_SETTINGS_GAP_COUNT,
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

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                EInkSettingSection(
                    title = "MARK SEEN ON FLIP",
                    modifier = Modifier.weight(1f),
                    labelGap = 4.dp,
                ) {
                    EInkSegmentedToggle(
                        options = listOf("Off", "On"),
                        selectedIndex = if (feedMarkSeenOnFlip) 1 else 0,
                        onSelect = { idx -> onSetFeedMarkSeenOnFlip(idx == 1) },
                        minHeight = 36.dp,
                        modifier = Modifier.fillMaxWidth(),
                    )
                }

                EInkSettingSection(
                    title = "GIF PLAYBACK",
                    modifier = Modifier.weight(1f),
                    labelGap = 4.dp,
                ) {
                    EInkSegmentedToggle(
                        options = listOf("Static", "Play"),
                        selectedIndex = if (animateGifs) 1 else 0,
                        onSelect = { idx -> onSetAnimateGifs(idx == 1) },
                        minHeight = 36.dp,
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
            }
        },
    )
}
