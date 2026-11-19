package com.epod.reader.ui.screens

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.BasicText
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import com.epod.reader.PerformanceDiagnostics
import com.epod.reader.PerformanceSnapshot
import com.epod.reader.ReaderApplication
import com.epod.reader.data.KompaktPreviewMode
import com.epod.reader.data.StorageStats
import com.epod.reader.ui.components.EInkBackButton
import com.epod.reader.ui.components.EInkButton
import com.epod.reader.ui.components.EInkDivider
import com.epod.reader.ui.components.EInkFormatters
import com.epod.reader.ui.components.EInkSegmentedToggle
import com.epod.reader.ui.components.EInkTopBar
import com.epod.reader.ui.components.LocalKompaktViewportSpec
import com.epod.reader.ui.components.formatActiveKompaktViewportSummary
import com.epod.reader.ui.components.formatKompaktPreviewSummary
import com.epod.reader.ui.theme.EInkTheme
import com.epod.reader.ui.theme.EInkTypography
import java.util.Locale
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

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
                coldStartMs = ReaderApplication.coldStartFullyDrawnMs,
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

            SettingSection(title = "STORAGE") {
                BasicText(
                    text = EInkFormatters.formatStorageSummary(storageStats),
                    style = EInkTypography.body.copy(
                        color = colors.ink,
                        fontFeatureSettings = "tnum",
                    ),
                )
            }

            EInkDivider(thickness = 1.dp)

            SettingSection(title = "PERFORMANCE") {
                BasicText(
                    text = EInkFormatters.formatPerformanceSummary(
                        coldStartMs = perfSnapshot.coldStartMs,
                        totalPssMb = perfSnapshot.totalPssMb,
                        cpuTimeMs = perfSnapshot.cpuTimeMs,
                    ),
                    style = EInkTypography.body.copy(
                        color = colors.ink,
                        fontFeatureSettings = "tnum",
                    ),
                )
                Spacer(modifier = Modifier.height(4.dp))
                BasicText(
                    text = String.format(Locale.US, "Java heap: %.1f MB", perfSnapshot.javaHeapUsedMb),
                    style = EInkTypography.caption.copy(
                        color = colors.ink,
                        fontFeatureSettings = "tnum",
                    ),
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
