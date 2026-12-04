package com.epod.eink.ui.components

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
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
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import com.epod.eink.preview.KompaktPreviewMode
import com.epod.eink.preview.formatActiveKompaktViewportSummary
import com.epod.eink.preview.formatKompaktPreviewSummary
import com.epod.eink.system.CutoutOverlayMode
import com.epod.eink.system.MuditaDisplayMode
import com.epod.eink.system.PerformanceDiagnostics
import com.epod.eink.system.PerformanceSnapshot
import com.epod.eink.ui.theme.EInkTheme
import com.epod.eink.ui.theme.EInkTypography
import java.util.Locale
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

fun formatPerformanceSummary(
    coldStartMs: Long?,
    totalPssMb: Float,
    cpuTimeMs: Long,
): String {
    val startupPart = if (coldStartMs != null && coldStartMs > 0L) {
        "Startup: ${coldStartMs} ms"
    } else {
        "Startup: —"
    }
    val ramPart = String.format(Locale.US, "RAM: %.1f MB PSS", totalPssMb.coerceAtLeast(0f))
    val cpuPart = String.format(Locale.US, "CPU: %.2fs", cpuTimeMs.coerceAtLeast(0L) / 1000f)
    return "$startupPart · $ramPart · $cpuPart"
}

/**
 * Shared E-Ink Dev Settings screen with Small Screen Preview (480x800), Storage summary,
 * and zero-polling on-demand Performance diagnostics.
 */
@Composable
fun EInkDevSettingsScreen(
    kompaktPreviewMode: KompaktPreviewMode,
    storageSummary: String,
    coldStartMs: Long?,
    onBack: () -> Unit,
    onSetKompaktPreviewMode: (KompaktPreviewMode) -> Unit,
    onRefreshStorageStats: () -> Unit,
    modifier: Modifier = Modifier,
    onClearUnpinnedCache: (() -> Unit)? = null,
    cutoutOverlayMode: CutoutOverlayMode? = null,
    cutoutDiagnosticsSummary: String? = null,
    onSetCutoutOverlayMode: ((CutoutOverlayMode) -> Unit)? = null,
    eInkDisplayDiagnosticsSummary: String? = null,
    muditaDisplayMode: MuditaDisplayMode? = null,
    onSetMuditaDisplayMode: ((MuditaDisplayMode) -> Unit)? = null,
    readerMuditaDisplayMode: MuditaDisplayMode? = null,
    onSetReaderMuditaDisplayMode: ((MuditaDisplayMode) -> Unit)? = null,
) {
    val colors = EInkTheme.colors
    val context = LocalContext.current
    val coroutineScope = rememberCoroutineScope()
    var perfSnapshot by remember {
        mutableStateOf(
            PerformanceSnapshot(
                coldStartMs = coldStartMs,
                totalPssMb = 0f,
                javaHeapUsedMb = 0f,
                cpuTimeMs = 0L,
            ),
        )
    }

    LaunchedEffect(Unit) {
        onRefreshStorageStats()
        perfSnapshot = withContext(Dispatchers.IO) {
            PerformanceDiagnostics.sampleSnapshot(coldStartMs)
        }
    }

    EInkPickerHost(modifier = modifier) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .background(colors.background),
        ) {
            EInkTopBar(
                leftContent = {
                    EInkBackButton(
                        label = "Dev Settings",
                        onClick = onBack,
                        textStyle = EInkTypography.headerTitle,
                        contentDescription = "Back to Settings",
                    )
                },
            )

            Box(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth(),
                contentAlignment = Alignment.TopCenter,
            ) {
                Column(
                    modifier = Modifier
                        .widthIn(max = 600.dp)
                        .fillMaxWidth()
                        .verticalScroll(rememberScrollState())
                        .padding(horizontal = 14.dp, vertical = 12.dp),
                    verticalArrangement = Arrangement.spacedBy(16.dp),
                ) {
                    Column(modifier = Modifier.fillMaxWidth()) {
                        EInkDropdownSettingRow(
                            pickerId = "kompakt_preview",
                            title = "SMALL SCREEN PREVIEW (480\u00D7800)",
                            pickerTitle = "SMALL SCREEN PREVIEW",
                            options = KompaktPreviewMode.entries,
                            selectedOption = kompaktPreviewMode,
                            optionLabel = { mode ->
                                when (mode) {
                                    KompaktPreviewMode.OFF -> "Off"
                                    KompaktPreviewMode.PHYSICAL_4_3 -> "4.3\" Real"
                                    KompaktPreviewMode.FIT_SCREEN -> "Fit 3:5"
                                }
                            },
                            onSelectOption = onSetKompaktPreviewMode,
                            minHeight = 36.dp,
                            minControlWidth = 108.dp,
                            maxControlWidth = 124.dp,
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
                            style = EInkTypography.caption.copy(color = colors.inkSecondary),
                        )
                    }

                    if (cutoutOverlayMode != null && onSetCutoutOverlayMode != null) {
                        Column(modifier = Modifier.fillMaxWidth()) {
                            EInkDropdownSettingRow(
                                pickerId = "cutout_overlay_mode",
                                title = "CAMERA CUTOUT",
                                pickerTitle = "CAMERA CUTOUT",
                                options = CutoutOverlayMode.entries,
                                selectedOption = cutoutOverlayMode,
                                optionLabel = { it.label },
                                onSelectOption = onSetCutoutOverlayMode,
                                minHeight = 36.dp,
                                minControlWidth = 108.dp,
                                maxControlWidth = 140.dp,
                            )
                            if (!cutoutDiagnosticsSummary.isNullOrBlank()) {
                                Spacer(modifier = Modifier.height(6.dp))
                                BasicText(
                                    text = cutoutDiagnosticsSummary,
                                    style = EInkTypography.caption.copy(
                                        color = colors.inkSecondary,
                                        fontFeatureSettings = "tnum",
                                    ),
                                )
                            }
                        }
                    }

                    if (!eInkDisplayDiagnosticsSummary.isNullOrBlank()) {
                        if (muditaDisplayMode != null && onSetMuditaDisplayMode != null) {
                            val hasReaderMode =
                                readerMuditaDisplayMode != null && onSetReaderMuditaDisplayMode != null
                            val primaryModeTitle =
                                if (hasReaderMode) "APP E-INK MODE" else "E-INK DISPLAY MODE"
                            Column(modifier = Modifier.fillMaxWidth()) {
                                EInkDropdownSettingRow(
                                    pickerId = "mudita_display_mode",
                                    title = primaryModeTitle,
                                    pickerTitle = primaryModeTitle,
                                    options = MuditaDisplayMode.entries,
                                    selectedOption = muditaDisplayMode,
                                    optionLabel = { it.pickerLabel },
                                    onSelectOption = onSetMuditaDisplayMode,
                                    minHeight = 36.dp,
                                    minControlWidth = 108.dp,
                                    maxControlWidth = 140.dp,
                                )
                                if (hasReaderMode) {
                                    Spacer(modifier = Modifier.height(10.dp))
                                    EInkDropdownSettingRow(
                                        pickerId = "reader_mudita_display_mode",
                                        title = "READER E-INK MODE",
                                        pickerTitle = "READER E-INK MODE",
                                        options = MuditaDisplayMode.entries,
                                        selectedOption = readerMuditaDisplayMode!!,
                                        optionLabel = { it.pickerLabel },
                                        onSelectOption = onSetReaderMuditaDisplayMode!!,
                                        minHeight = 36.dp,
                                        minControlWidth = 108.dp,
                                        maxControlWidth = 140.dp,
                                    )
                                }
                                Spacer(modifier = Modifier.height(6.dp))
                                BasicText(
                                    text = eInkDisplayDiagnosticsSummary,
                                    style = EInkTypography.caption.copy(
                                        color = colors.inkSecondary,
                                        fontFeatureSettings = "tnum",
                                    ),
                                )
                            }
                        } else {
                            EInkSettingSection(title = "E-INK DISPLAY") {
                                BasicText(
                                    text = eInkDisplayDiagnosticsSummary,
                                    style = EInkTypography.caption.copy(
                                        color = colors.inkSecondary,
                                        fontFeatureSettings = "tnum",
                                    ),
                                )
                            }
                        }
                    }

                    EInkSettingSection(title = "STORAGE") {
                        BasicText(
                            text = storageSummary,
                            style = EInkTypography.body.copy(
                                color = colors.ink,
                                fontFeatureSettings = "tnum",
                            ),
                        )
                        if (onClearUnpinnedCache != null) {
                            Spacer(modifier = Modifier.height(8.dp))
                            EInkButton(
                                text = "Clear Unpinned Cache",
                                onClick = onClearUnpinnedCache,
                                minHeight = 40.dp,
                                modifier = Modifier.fillMaxWidth(),
                            )
                        }
                    }

                    EInkSettingSection(title = "PERFORMANCE") {
                        BasicText(
                            text = formatPerformanceSummary(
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
                                color = colors.inkSecondary,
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
                                        PerformanceDiagnostics.sampleSnapshot(coldStartMs)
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
    }
}
