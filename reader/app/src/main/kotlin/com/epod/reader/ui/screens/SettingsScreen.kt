package com.epod.reader.ui.screens

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.epod.reader.data.StorageStats
import com.epod.reader.ui.components.ChevronGlyph
import com.epod.reader.ui.components.EInkBackButton
import com.epod.reader.ui.components.EInkButton
import com.epod.reader.ui.components.EInkDivider
import com.epod.reader.ui.components.EInkFormatters
import com.epod.reader.ui.components.EInkSegmentedToggle
import com.epod.reader.ui.components.EInkTopBar
import com.epod.reader.ui.theme.EInkTheme
import com.epod.reader.ui.theme.EInkTypography

@Composable
fun SettingsScreen(
    nightMode: Boolean,
    wifiOnlyDownloads: Boolean,
    postSessionsToFeed: Boolean,
    storageStats: StorageStats,
    onBack: () -> Unit,
    onSetNightMode: (Boolean) -> Unit,
    onSetWifiOnlyDownloads: (Boolean) -> Unit,
    onSetPostSessionsToFeed: (Boolean) -> Unit,
    onRefreshStorageStats: () -> Unit,
    onClearUnpinnedCache: () -> Unit,
    onOpenDevSettings: () -> Unit,
    onSignOut: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = EInkTheme.colors
    var confirmSignOut by remember { mutableStateOf(false) }

    LaunchedEffect(Unit) {
        onRefreshStorageStats()
    }

    Column(
        modifier = modifier
            .fillMaxSize()
            .background(colors.background),
    ) {
        EInkTopBar(
            leftContent = {
                EInkBackButton(
                    label = "Back",
                    onClick = onBack,
                    textStyle = EInkTypography.headerTitle,
                )
            },
            rightContent = {
                BasicText(
                    text = "Settings",
                    style = EInkTypography.headerTitle.copy(color = colors.ink),
                    maxLines = 1,
                )
            },
        )

        Column(
            modifier = Modifier
                .weight(1f)
                .fillMaxWidth()
                .padding(horizontal = 14.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.SpaceBetween,
        ) {
            SettingSection(title = "NIGHT MODE") {
                EInkSegmentedToggle(
                    options = listOf("Off", "On"),
                    selectedIndex = if (nightMode) 1 else 0,
                    onSelect = { idx -> onSetNightMode(idx == 1) },
                    minHeight = 36.dp,
                    modifier = Modifier.fillMaxWidth(),
                )
            }

            EInkDivider(thickness = 1.dp)

            SettingSection(title = "AUTO-DOWNLOAD") {
                EInkSegmentedToggle(
                    options = listOf("Wi-Fi Only", "Any Network"),
                    selectedIndex = if (wifiOnlyDownloads) 0 else 1,
                    onSelect = { idx -> onSetWifiOnlyDownloads(idx == 0) },
                    minHeight = 36.dp,
                    modifier = Modifier.fillMaxWidth(),
                )
            }

            EInkDivider(thickness = 1.dp)

            SettingSection(title = "READWISE BOOKS FEED") {
                EInkSegmentedToggle(
                    options = listOf("Private", "Post to Feed"),
                    selectedIndex = if (postSessionsToFeed) 1 else 0,
                    onSelect = { idx -> onSetPostSessionsToFeed(idx == 1) },
                    minHeight = 36.dp,
                    modifier = Modifier.fillMaxWidth(),
                )
            }

            EInkDivider(thickness = 1.dp)

            Column(modifier = Modifier.fillMaxWidth()) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    BasicText(
                        text = "STORAGE",
                        style = EInkTypography.sectionLabel.copy(color = colors.ink),
                        maxLines = 1,
                    )
                    BasicText(
                        text = EInkFormatters.formatCompactStorageSummary(storageStats),
                        style = EInkTypography.caption.copy(
                            color = colors.ink,
                            fontFeatureSettings = "tnum",
                        ),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.padding(start = 8.dp),
                    )
                }
                Spacer(modifier = Modifier.height(4.dp))
                EInkButton(
                    text = "Clear Unpinned Cache",
                    onClick = onClearUnpinnedCache,
                    minHeight = 36.dp,
                    contentPadding = PaddingValues(horizontal = 10.dp, vertical = 6.dp),
                    modifier = Modifier.fillMaxWidth(),
                )
            }

            EInkDivider(thickness = 1.dp)

            EInkButton(
                text = "Dev Settings",
                onClick = onOpenDevSettings,
                filled = false,
                minHeight = 36.dp,
                contentPadding = PaddingValues(horizontal = 10.dp, vertical = 6.dp),
                trailingIcon = { fg ->
                    ChevronGlyph(
                        color = fg,
                        directionLeft = false,
                        modifier = Modifier.size(13.dp),
                    )
                },
                modifier = Modifier.fillMaxWidth(),
            )

            EInkDivider(thickness = 1.dp)

            SettingSection(title = "ACCOUNT") {
                if (!confirmSignOut) {
                    EInkButton(
                        text = "Sign Out",
                        onClick = { confirmSignOut = true },
                        minHeight = 36.dp,
                        contentPadding = PaddingValues(horizontal = 10.dp, vertical = 6.dp),
                        modifier = Modifier.fillMaxWidth(),
                    )
                } else {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        BasicText(
                            text = "Sign Out?",
                            style = EInkTypography.button.copy(color = colors.ink),
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f),
                        )
                        EInkButton(
                            text = "Yes",
                            onClick = {
                                confirmSignOut = false
                                onSignOut()
                            },
                            filled = true,
                            minHeight = 36.dp,
                            contentPadding = PaddingValues(horizontal = 10.dp, vertical = 6.dp),
                            modifier = Modifier.defaultMinSize(minWidth = 64.dp),
                        )
                        EInkButton(
                            text = "No",
                            onClick = { confirmSignOut = false },
                            filled = false,
                            minHeight = 36.dp,
                            contentPadding = PaddingValues(horizontal = 10.dp, vertical = 6.dp),
                            modifier = Modifier.defaultMinSize(minWidth = 64.dp),
                        )
                    }
                }
            }
        }
    }
}

@Composable
internal fun SettingSection(
    title: String,
    content: @Composable () -> Unit,
) {
    val colors = EInkTheme.colors
    Column(modifier = Modifier.fillMaxWidth()) {
        BasicText(
            text = title,
            style = EInkTypography.sectionLabel.copy(color = colors.ink),
        )
        Spacer(modifier = Modifier.height(4.dp))
        content()
    }
}
