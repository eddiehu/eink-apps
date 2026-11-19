package com.epod.podcasts.ui.screens

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.BasicText
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.epod.podcasts.PerformanceDiagnostics
import com.epod.podcasts.PerformanceSnapshot
import com.epod.podcasts.PodcastsApplication
import com.epod.podcasts.data.KompaktPreviewMode
import com.epod.podcasts.data.StorageStats
import com.epod.podcasts.playback.BatteryOptimizationHelper
import com.epod.podcasts.ui.components.ChevronGlyph
import com.epod.podcasts.ui.components.EInkBackButton
import com.epod.podcasts.ui.components.EInkButton
import com.epod.podcasts.ui.components.EInkDivider
import com.epod.podcasts.ui.components.EInkFormatters
import com.epod.podcasts.ui.components.EInkSegmentedToggle
import com.epod.podcasts.ui.components.EInkTopBar
import com.epod.podcasts.ui.components.LocalKompaktViewportSpec
import com.epod.podcasts.ui.components.formatActiveKompaktViewportSummary
import com.epod.podcasts.ui.components.formatKompaktPreviewSummary
import com.epod.podcasts.ui.theme.EInkTheme
import com.epod.podcasts.ui.theme.EInkTypography
import java.util.Locale
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@Composable
fun SettingsScreen(
    nightMode: Boolean,
    wifiOnlyDownloads: Boolean,
    accountEmail: String,
    onBack: () -> Unit,
    onSetNightMode: (Boolean) -> Unit,
    onSetWifiOnlyDownloads: (Boolean) -> Unit,
    onOpenDevSettings: () -> Unit,
    onSignOut: () -> Unit,
    modifier: Modifier = Modifier,
    darkAppIcon: Boolean = false,
    onSetDarkAppIcon: (Boolean) -> Unit = {},
) {
    val colors = EInkTheme.colors
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current

    var isUnrestrictedBattery by remember {
        mutableStateOf(BatteryOptimizationHelper.isIgnoringBatteryOptimizations(context))
    }
    var confirmSignOut by remember { mutableStateOf(false) }

    DisposableEffect(lifecycleOwner, context) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                isUnrestrictedBattery = BatteryOptimizationHelper.isIgnoringBatteryOptimizations(context)
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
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
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 14.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            // Night Mode
            SettingSection(title = "NIGHT MODE") {
                EInkSegmentedToggle(
                    options = listOf("Off", "On"),
                    selectedIndex = if (nightMode) 1 else 0,
                    onSelect = { idx -> onSetNightMode(idx == 1) },
                    minHeight = 40.dp,
                    modifier = Modifier.fillMaxWidth(),
                )
            }

            EInkDivider(thickness = 1.dp)

            // App Icon
            SettingSection(title = "APP ICON") {
                EInkSegmentedToggle(
                    options = listOf("White", "Black"),
                    selectedIndex = if (darkAppIcon) 1 else 0,
                    onSelect = { idx -> onSetDarkAppIcon(idx == 1) },
                    minHeight = 40.dp,
                    modifier = Modifier.fillMaxWidth(),
                )
            }

            EInkDivider(thickness = 1.dp)

            // Auto-Download Network
            SettingSection(title = "AUTO-DOWNLOAD") {
                EInkSegmentedToggle(
                    options = listOf("Wi-Fi Only", "Any Network"),
                    selectedIndex = if (wifiOnlyDownloads) 0 else 1,
                    onSelect = { idx -> onSetWifiOnlyDownloads(idx == 0) },
                    minHeight = 40.dp,
                    modifier = Modifier.fillMaxWidth(),
                )
            }

            EInkDivider(thickness = 1.dp)

            // Background Activity
            SettingSection(title = "BACKGROUND ACTIVITY") {
                BasicText(
                    text = if (isUnrestrictedBattery) "Status: Unrestricted ✓" else "Status: Restricted",
                    style = EInkTypography.body.copy(color = colors.ink),
                )
                if (!isUnrestrictedBattery) {
                    Spacer(modifier = Modifier.height(6.dp))
                    EInkButton(
                        text = "Allow Background Activity",
                        onClick = {
                            val launched = runCatching {
                                context.startActivity(
                                    BatteryOptimizationHelper.createRequestIgnoreBatteryOptimizationsIntent(context),
                                )
                            }.isSuccess
                            if (!launched) {
                                runCatching {
                                    context.startActivity(
                                        BatteryOptimizationHelper.createBatteryOptimizationSettingsFallbackIntent(),
                                    )
                                }
                            }
                        },
                        filled = false,
                        minHeight = 40.dp,
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
            }

            EInkDivider(thickness = 1.dp)

            // Account
            SettingSection(title = "ACCOUNT") {
                BasicText(
                    text = accountEmail.ifBlank { "Signed in" },
                    style = EInkTypography.body.copy(color = colors.ink),
                )
                Spacer(modifier = Modifier.height(8.dp))
                if (!confirmSignOut) {
                    EInkButton(
                        text = "Sign Out",
                        onClick = { confirmSignOut = true },
                        minHeight = 40.dp,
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
                            modifier = Modifier.weight(1f),
                        )
                        EInkButton(
                            text = "Yes",
                            onClick = {
                                confirmSignOut = false
                                onSignOut()
                            },
                            filled = true,
                            minHeight = 40.dp,
                            modifier = Modifier.defaultMinSize(minWidth = 68.dp),
                        )
                        EInkButton(
                            text = "No",
                            onClick = { confirmSignOut = false },
                            filled = false,
                            minHeight = 40.dp,
                            modifier = Modifier.defaultMinSize(minWidth = 68.dp),
                        )
                    }
                }
            }

            EInkDivider(thickness = 1.dp)

            // Dev Settings subpage entry
            EInkButton(
                text = "Dev Settings",
                onClick = onOpenDevSettings,
                filled = false,
                minHeight = 40.dp,
                trailingIcon = { fg ->
                    ChevronGlyph(
                        color = fg,
                        directionLeft = false,
                        modifier = Modifier.size(13.dp),
                    )
                },
                modifier = Modifier.fillMaxWidth(),
            )
        }
    }
}

@Composable
fun DevSettingsScreen(
    kompaktPreviewMode: KompaktPreviewMode,
    storageStats: StorageStats,
    onBack: () -> Unit,
    onSetKompaktPreviewMode: (KompaktPreviewMode) -> Unit,
    onRefreshStorageStats: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = EInkTheme.colors
    val context = LocalContext.current
    val coroutineScope = rememberCoroutineScope()
    var perfSnapshot by remember {
        mutableStateOf(
            PerformanceSnapshot(
                coldStartMs = PodcastsApplication.coldStartFullyDrawnMs,
                totalPssMb = 0f,
                javaHeapUsedMb = 0f,
                cpuTimeMs = 0L,
            ),
        )
    }

    LaunchedEffect(Unit) {
        onRefreshStorageStats()
        perfSnapshot = withContext(Dispatchers.IO) {
            PerformanceDiagnostics.sampleSnapshot()
        }
    }

    Column(
        modifier = modifier
            .fillMaxSize()
            .background(colors.background),
    ) {
        EInkTopBar(
            leftContent = {
                EInkBackButton(
                    label = "Settings",
                    onClick = onBack,
                    textStyle = EInkTypography.headerTitle,
                )
            },
            rightContent = {
                BasicText(
                    text = "Dev Settings",
                    style = EInkTypography.headerTitle.copy(color = colors.ink),
                    maxLines = 1,
                )
            },
        )

        Column(
            modifier = Modifier
                .weight(1f)
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 14.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            // Small Screen Preview (480x800)
            SettingSection(title = "SMALL SCREEN PREVIEW (480\u00D7800)") {
                EInkSegmentedToggle(
                    options = listOf("Off", "4.3\" Real", "Fit 3:5"),
                    selectedIndex = when (kompaktPreviewMode) {
                        KompaktPreviewMode.OFF -> 0
                        KompaktPreviewMode.PHYSICAL_4_3 -> 1
                        KompaktPreviewMode.FIT_SCREEN -> 2
                    },
                    onSelect = { idx ->
                        val nextMode = when (idx) {
                            1 -> KompaktPreviewMode.PHYSICAL_4_3
                            2 -> KompaktPreviewMode.FIT_SCREEN
                            else -> KompaktPreviewMode.OFF
                        }
                        onSetKompaktPreviewMode(nextMode)
                    },
                    minHeight = 40.dp,
                    horizontalPadding = 4.dp,
                    modifier = Modifier.fillMaxWidth(),
                )
                Spacer(modifier = Modifier.height(6.dp))
                val activeViewportSpec = LocalKompaktViewportSpec.current
                val previewSummary = if (activeViewportSpec != null && kompaktPreviewMode != KompaktPreviewMode.OFF) {
                    formatActiveKompaktViewportSummary(kompaktPreviewMode, activeViewportSpec)
                } else {
                    formatKompaktPreviewSummary(
                        mode = kompaktPreviewMode,
                        displayMetrics = context.resources.displayMetrics,
                    )
                }
                BasicText(
                    text = previewSummary,
                    style = EInkTypography.caption.copy(color = colors.ink),
                )
            }

            EInkDivider(thickness = 1.dp)

            // Storage
            SettingSection(title = "STORAGE") {
                BasicText(
                    text = EInkFormatters.formatStorageSummary(
                        episodeCount = storageStats.downloadedEpisodeCount,
                        totalMegabytes = storageStats.totalMegabytes,
                    ),
                    style = EInkTypography.body.copy(color = colors.ink),
                )
            }

            EInkDivider(thickness = 1.dp)

            // On-Device Runtime Performance Diagnostics (zero background polling)
            SettingSection(title = "PERFORMANCE") {
                BasicText(
                    text = EInkFormatters.formatPerformanceSummary(
                        coldStartMs = perfSnapshot.coldStartMs,
                        totalPssMb = perfSnapshot.totalPssMb,
                        cpuTimeMs = perfSnapshot.cpuTimeMs,
                    ),
                    style = EInkTypography.body.copy(color = colors.ink),
                )
                Spacer(modifier = Modifier.height(4.dp))
                BasicText(
                    text = String.format(Locale.US, "Java heap: %.1f MB", perfSnapshot.javaHeapUsedMb),
                    style = EInkTypography.caption.copy(color = colors.ink),
                )
                Spacer(modifier = Modifier.height(8.dp))
                EInkButton(
                    text = "Refresh",
                    onClick = {
                        onRefreshStorageStats()
                        coroutineScope.launch {
                            perfSnapshot = withContext(Dispatchers.IO) {
                                PerformanceDiagnostics.sampleSnapshot()
                            }
                        }
                    },
                    minHeight = 40.dp,
                    modifier = Modifier.fillMaxWidth(),
                )
            }
        }
    }
}

@Composable
private fun SettingSection(
    title: String,
    content: @Composable () -> Unit,
) {
    val colors = EInkTheme.colors
    Column(modifier = Modifier.fillMaxWidth()) {
        BasicText(
            text = title,
            style = EInkTypography.podcastLabel.copy(color = colors.ink),
        )
        Spacer(modifier = Modifier.height(6.dp))
        content()
    }
}
