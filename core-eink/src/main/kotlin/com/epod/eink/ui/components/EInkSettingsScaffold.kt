package com.epod.eink.ui.components

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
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
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.epod.eink.preview.KompaktPreviewMode
import com.epod.eink.preview.formatActiveKompaktViewportSummary
import com.epod.eink.preview.formatKompaktPreviewSummary
import com.epod.eink.system.LauncherIconStyle
import com.epod.eink.system.PerformanceDiagnostics
import com.epod.eink.system.PerformanceSnapshot
import com.epod.eink.ui.theme.DarkColorTheme
import com.epod.eink.ui.theme.EInkTheme
import com.epod.eink.ui.theme.EInkTypography
import com.epod.eink.ui.theme.LightColorTheme
import com.epod.eink.ui.theme.NightModeSetting
import java.util.Locale
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

const val SETTINGS_ESTIMATED_CONTENT_HEIGHT_DP = 260f
const val SETTINGS_MIN_SECTION_SPACING_DP = 8f
const val SETTINGS_MAX_SECTION_SPACING_DP = 16f

data class SettingsVerticalRhythm(
    val verticalPaddingDp: Float,
    val sectionSpacingDp: Float,
)

fun computeSettingsVerticalRhythm(
    availableHeightDp: Float,
    fontScale: Float = 1f,
    estimatedContentHeightDp: Float = SETTINGS_ESTIMATED_CONTENT_HEIGHT_DP,
    gapCount: Int = 4,
): SettingsVerticalRhythm {
    val safeHeight = availableHeightDp.takeIf { it.isFinite() && it > 0f } ?: 480f
    val safeScale = (fontScale.takeIf { it.isFinite() } ?: 1f).coerceAtLeast(1f)
    val safeEstimatedContent = estimatedContentHeightDp.takeIf { it.isFinite() && it > 0f }
        ?: SETTINGS_ESTIMATED_CONTENT_HEIGHT_DP
    val safeGapCount = gapCount.coerceAtLeast(1)
    val verticalPad = if (safeHeight < 430f) 8f else 12f
    val estimatedItemsHeight = safeEstimatedContent * safeScale
    val gap = ((safeHeight - verticalPad * 2f - estimatedItemsHeight) / safeGapCount.toFloat())
        .coerceIn(SETTINGS_MIN_SECTION_SPACING_DP, SETTINGS_MAX_SECTION_SPACING_DP)
    return SettingsVerticalRhythm(
        verticalPaddingDp = verticalPad,
        sectionSpacingDp = gap,
    )
}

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

fun shouldStackAppearanceRow(
    maxWidthDp: Float,
    fontScale: Float,
): Boolean {
    val safeWidth = maxWidthDp.takeIf { it.isFinite() && it > 0f } ?: 320f
    val safeScale = (fontScale.takeIf { it.isFinite() } ?: 1f).coerceAtLeast(1f)
    return safeWidth < 360f && safeScale >= 1.35f
}

fun shouldShowLightThemeSetting(
    nonEInkMode: Boolean?,
    nightModeSetting: NightModeSetting,
): Boolean = nonEInkMode == true && nightModeSetting != NightModeSetting.ON

fun shouldShowDarkThemeSetting(
    nonEInkMode: Boolean?,
    nightModeSetting: NightModeSetting,
): Boolean = nonEInkMode == true && nightModeSetting != NightModeSetting.OFF

fun shouldShowExpandedAppIconPicker(
    nonEInkMode: Boolean?,
    hasStyleCallback: Boolean,
): Boolean = nonEInkMode == true && hasStyleCallback

@Composable
fun EInkSettingSection(
    title: String,
    modifier: Modifier = Modifier.fillMaxWidth(),
    labelGap: Dp = 6.dp,
    content: @Composable ColumnScope.() -> Unit,
) {
    val colors = EInkTheme.colors
    Column(modifier = modifier) {
        BasicText(
            text = title,
            style = EInkTypography.sectionLabel.copy(color = colors.ink),
        )
        Spacer(modifier = Modifier.height(labelGap))
        content()
    }
}

/**
 * Shared E-Ink Settings shell with zero horizontal section dividers and Dev Settings pinned last.
 */
@Composable
fun EInkSettingsScaffold(
    nightModeSetting: NightModeSetting,
    darkAppIcon: Boolean,
    onBack: () -> Unit,
    onSetNightModeSetting: (NightModeSetting) -> Unit,
    onSetDarkAppIcon: (Boolean) -> Unit,
    launcherIconStyle: LauncherIconStyle = if (darkAppIcon) LauncherIconStyle.BLACK else LauncherIconStyle.WHITE,
    onSetLauncherIconStyle: ((LauncherIconStyle) -> Unit)? = null,
    nonEInkMode: Boolean? = null,
    onSetNonEInkMode: ((Boolean) -> Unit)? = null,
    lightColorTheme: LightColorTheme = LightColorTheme.WHITE,
    onSetLightColorTheme: ((LightColorTheme) -> Unit)? = null,
    darkColorTheme: DarkColorTheme = DarkColorTheme.BLACK,
    onSetDarkColorTheme: ((DarkColorTheme) -> Unit)? = null,
    onOpenDevSettings: () -> Unit,
    onSignOut: () -> Unit,
    modifier: Modifier = Modifier,
    wifiOnlyDownloads: Boolean? = null,
    onSetWifiOnlyDownloads: ((Boolean) -> Unit)? = null,
    twoColumnAppearanceRow: Boolean = true,
    controlMinHeight: Dp = 40.dp,
    labelGap: Dp = 6.dp,
    useAdaptiveVerticalRhythm: Boolean = false,
    estimatedContentHeightDp: Float = SETTINGS_ESTIMATED_CONTENT_HEIGHT_DP,
    adaptiveGapCount: Int = 4,
    accountSubtitle: String? = null,
    appSpecificSections: (@Composable ColumnScope.() -> Unit)? = null,
) {
    val colors = EInkTheme.colors
    var confirmSignOut by remember { mutableStateOf(false) }
    val buttonContentPadding = if (controlMinHeight < 40.dp) {
        PaddingValues(horizontal = 10.dp, vertical = 6.dp)
    } else {
        PaddingValues(horizontal = 10.dp, vertical = 8.dp)
    }
    val confirmMinWidth = if (controlMinHeight < 40.dp) 64.dp else 68.dp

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
                    overflow = TextOverflow.Ellipsis,
                )
            },
        )

        val renderSections: @Composable ColumnScope.() -> Unit = {
            EInkSettingSection(title = "NIGHT MODE", labelGap = labelGap) {
                EInkSegmentedToggle(
                    options = listOf("Auto", "Off", "On"),
                    selectedIndex = when (nightModeSetting) {
                        NightModeSetting.AUTO -> 0
                        NightModeSetting.OFF -> 1
                        NightModeSetting.ON -> 2
                    },
                    onSelect = { idx ->
                        onSetNightModeSetting(
                            when (idx) {
                                0 -> NightModeSetting.AUTO
                                1 -> NightModeSetting.OFF
                                else -> NightModeSetting.ON
                            },
                        )
                    },
                    minHeight = controlMinHeight,
                    modifier = Modifier.fillMaxWidth(),
                )
            }

            val showExpandedIconPicker = shouldShowExpandedAppIconPicker(
                nonEInkMode = nonEInkMode,
                hasStyleCallback = onSetLauncherIconStyle != null,
            )
            val compactSelectedIndex = if (onSetLauncherIconStyle != null) {
                when (launcherIconStyle) {
                    LauncherIconStyle.WHITE -> 0
                    LauncherIconStyle.BLACK -> 1
                    else -> -1
                }
            } else {
                if (darkAppIcon) 1 else 0
            }
            val effectiveSelectCompactIcon: (Boolean) -> Unit = { isBlack ->
                if (onSetLauncherIconStyle != null) {
                    onSetLauncherIconStyle(if (isBlack) LauncherIconStyle.BLACK else LauncherIconStyle.WHITE)
                } else {
                    onSetDarkAppIcon(isBlack)
                }
            }

            if (showExpandedIconPicker) {
                if (onSetNonEInkMode != null) {
                    NonEInkModeSettingSection(
                        nonEInkMode = true,
                        onSetNonEInkMode = onSetNonEInkMode,
                        labelGap = labelGap,
                        controlMinHeight = controlMinHeight,
                    )
                }
                if (shouldShowLightThemeSetting(nonEInkMode, nightModeSetting) && onSetLightColorTheme != null) {
                    val lightThemes = LightColorTheme.entries
                    EInkSettingSection(title = "LIGHT THEME", labelGap = labelGap) {
                        EInkSegmentedToggle(
                            options = lightThemes.map { it.label },
                            selectedIndex = lightThemes.indexOf(lightColorTheme).coerceAtLeast(0),
                            onSelect = { idx -> onSetLightColorTheme(lightThemes[idx]) },
                            minHeight = controlMinHeight,
                            modifier = Modifier.fillMaxWidth(),
                        )
                    }
                }
                if (shouldShowDarkThemeSetting(nonEInkMode, nightModeSetting) && onSetDarkColorTheme != null) {
                    val darkThemes = DarkColorTheme.entries
                    EInkSettingSection(title = "DARK THEME", labelGap = labelGap) {
                        EInkSegmentedToggle(
                            options = darkThemes.map { it.label },
                            selectedIndex = darkThemes.indexOf(darkColorTheme).coerceAtLeast(0),
                            onSelect = { idx -> onSetDarkColorTheme(darkThemes[idx]) },
                            minHeight = controlMinHeight,
                            modifier = Modifier.fillMaxWidth(),
                        )
                    }
                }
                AppIconGridSettingSection(
                    selectedStyle = launcherIconStyle,
                    onSelectStyle = onSetLauncherIconStyle!!,
                    labelGap = labelGap,
                    controlMinHeight = controlMinHeight,
                )
            } else {
                if (twoColumnAppearanceRow && nonEInkMode != null && onSetNonEInkMode != null) {
                    BoxWithConstraints(modifier = Modifier.fillMaxWidth()) {
                        val stackAppearance = shouldStackAppearanceRow(
                            maxWidthDp = maxWidth.value,
                            fontScale = LocalDensity.current.fontScale,
                        )
                        if (stackAppearance) {
                            Column(
                                modifier = Modifier.fillMaxWidth(),
                                verticalArrangement = Arrangement.spacedBy(10.dp),
                            ) {
                                AppIconSettingSection(
                                    selectedIndex = compactSelectedIndex,
                                    onSelectDarkIcon = effectiveSelectCompactIcon,
                                    labelGap = labelGap,
                                    controlMinHeight = controlMinHeight,
                                )
                                NonEInkModeSettingSection(
                                    nonEInkMode = nonEInkMode,
                                    onSetNonEInkMode = onSetNonEInkMode,
                                    labelGap = labelGap,
                                    controlMinHeight = controlMinHeight,
                                )
                            }
                        } else {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(10.dp),
                            ) {
                                AppIconSettingSection(
                                    selectedIndex = compactSelectedIndex,
                                    onSelectDarkIcon = effectiveSelectCompactIcon,
                                    labelGap = labelGap,
                                    controlMinHeight = controlMinHeight,
                                    horizontalPadding = 4.dp,
                                    modifier = Modifier.weight(1f),
                                )
                                NonEInkModeSettingSection(
                                    nonEInkMode = nonEInkMode,
                                    onSetNonEInkMode = onSetNonEInkMode,
                                    labelGap = labelGap,
                                    controlMinHeight = controlMinHeight,
                                    horizontalPadding = 4.dp,
                                    modifier = Modifier.weight(1f),
                                )
                            }
                        }
                    }
                } else {
                    AppIconSettingSection(
                        selectedIndex = compactSelectedIndex,
                        onSelectDarkIcon = effectiveSelectCompactIcon,
                        labelGap = labelGap,
                        controlMinHeight = controlMinHeight,
                    )
                    if (nonEInkMode != null && onSetNonEInkMode != null) {
                        NonEInkModeSettingSection(
                            nonEInkMode = nonEInkMode,
                            onSetNonEInkMode = onSetNonEInkMode,
                            labelGap = labelGap,
                            controlMinHeight = controlMinHeight,
                        )
                    }
                }

                if (shouldShowLightThemeSetting(nonEInkMode, nightModeSetting) && onSetLightColorTheme != null) {
                    val lightThemes = LightColorTheme.entries
                    EInkSettingSection(title = "LIGHT THEME", labelGap = labelGap) {
                        EInkSegmentedToggle(
                            options = lightThemes.map { it.label },
                            selectedIndex = lightThemes.indexOf(lightColorTheme).coerceAtLeast(0),
                            onSelect = { idx -> onSetLightColorTheme(lightThemes[idx]) },
                            minHeight = controlMinHeight,
                            modifier = Modifier.fillMaxWidth(),
                        )
                    }
                }

                if (shouldShowDarkThemeSetting(nonEInkMode, nightModeSetting) && onSetDarkColorTheme != null) {
                    val darkThemes = DarkColorTheme.entries
                    EInkSettingSection(title = "DARK THEME", labelGap = labelGap) {
                        EInkSegmentedToggle(
                            options = darkThemes.map { it.label },
                            selectedIndex = darkThemes.indexOf(darkColorTheme).coerceAtLeast(0),
                            onSelect = { idx -> onSetDarkColorTheme(darkThemes[idx]) },
                            minHeight = controlMinHeight,
                            modifier = Modifier.fillMaxWidth(),
                        )
                    }
                }
            }

            if (wifiOnlyDownloads != null && onSetWifiOnlyDownloads != null) {
                EInkSettingSection(title = "AUTO-DOWNLOAD", labelGap = labelGap) {
                    EInkSegmentedToggle(
                        options = listOf("Wi-Fi Only", "Any Network"),
                        selectedIndex = if (wifiOnlyDownloads) 0 else 1,
                        onSelect = { idx -> onSetWifiOnlyDownloads(idx == 0) },
                        minHeight = controlMinHeight,
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
            }

            appSpecificSections?.invoke(this)

            EInkSettingSection(title = "ACCOUNT", labelGap = labelGap) {
                if (accountSubtitle != null) {
                    BasicText(
                        text = accountSubtitle,
                        style = EInkTypography.body.copy(color = colors.ink),
                    )
                    Spacer(modifier = Modifier.height(8.dp))
                }
                if (!confirmSignOut) {
                    EInkButton(
                        text = "Sign Out",
                        onClick = { confirmSignOut = true },
                        minHeight = controlMinHeight,
                        contentPadding = buttonContentPadding,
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
                            minHeight = controlMinHeight,
                            contentPadding = buttonContentPadding,
                            modifier = Modifier.defaultMinSize(minWidth = confirmMinWidth),
                        )
                        EInkButton(
                            text = "No",
                            onClick = { confirmSignOut = false },
                            filled = false,
                            minHeight = controlMinHeight,
                            contentPadding = buttonContentPadding,
                            modifier = Modifier.defaultMinSize(minWidth = confirmMinWidth),
                        )
                    }
                }
            }

            // Always pinned last at the bottom of Settings
            EInkButton(
                text = "Dev Settings",
                onClick = onOpenDevSettings,
                filled = false,
                minHeight = controlMinHeight,
                contentPadding = buttonContentPadding,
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

        val renderScrollColumn: @Composable (Dp, Dp) -> Unit = { vPad, sGap ->
            Column(
                modifier = Modifier
                    .widthIn(max = 600.dp)
                    .fillMaxWidth()
                    .verticalScroll(rememberScrollState())
                    .padding(horizontal = 14.dp, vertical = vPad),
                verticalArrangement = Arrangement.spacedBy(sGap),
                content = renderSections,
            )
        }

        if (useAdaptiveVerticalRhythm) {
            BoxWithConstraints(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth(),
                contentAlignment = Alignment.TopCenter,
            ) {
                val rhythm = computeSettingsVerticalRhythm(
                    availableHeightDp = maxHeight.value,
                    fontScale = LocalDensity.current.fontScale,
                    estimatedContentHeightDp = estimatedContentHeightDp,
                    gapCount = adaptiveGapCount,
                )
                renderScrollColumn(rhythm.verticalPaddingDp.dp, rhythm.sectionSpacingDp.dp)
            }
        } else {
            Box(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth(),
                contentAlignment = Alignment.TopCenter,
            ) {
                renderScrollColumn(12.dp, 14.dp)
            }
        }
    }
}

@Composable
private fun AppIconSettingSection(
    selectedIndex: Int,
    onSelectDarkIcon: (Boolean) -> Unit,
    labelGap: Dp,
    controlMinHeight: Dp,
    horizontalPadding: Dp = 8.dp,
    modifier: Modifier = Modifier.fillMaxWidth(),
) {
    EInkSettingSection(
        title = "APP ICON",
        modifier = modifier,
        labelGap = labelGap,
    ) {
        EInkSegmentedToggle(
            options = listOf("White", "Black"),
            selectedIndex = selectedIndex,
            onSelect = { idx -> onSelectDarkIcon(idx == 1) },
            minHeight = controlMinHeight,
            horizontalPadding = horizontalPadding,
            modifier = Modifier.fillMaxWidth(),
        )
    }
}

@Composable
private fun AppIconGridSettingSection(
    selectedStyle: LauncherIconStyle,
    onSelectStyle: (LauncherIconStyle) -> Unit,
    labelGap: Dp,
    controlMinHeight: Dp,
    modifier: Modifier = Modifier.fillMaxWidth(),
) {
    val colors = EInkTheme.colors
    val rows = remember {
        listOf(
            listOf(LauncherIconStyle.WHITE, LauncherIconStyle.LIGHT, LauncherIconStyle.SEPIA),
            listOf(LauncherIconStyle.BLACK, LauncherIconStyle.DARK, LauncherIconStyle.NAVY),
        )
    }
    EInkSettingSection(
        title = "APP ICON",
        modifier = modifier,
        labelGap = labelGap,
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .clip(EInkButtonShape)
                .border(width = 2.dp, color = colors.ink, shape = EInkButtonShape),
        ) {
            rows.forEachIndexed { rowIndex, rowStyles ->
                if (rowIndex > 0) {
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(1.5.dp)
                            .background(colors.ink),
                    )
                }
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(IntrinsicSize.Min),
                ) {
                    rowStyles.forEachIndexed { colIndex, style ->
                        if (colIndex > 0) {
                            Box(
                                modifier = Modifier
                                    .width(1.5.dp)
                                    .fillMaxHeight()
                                    .background(colors.ink),
                            )
                        }
                        val isSelected = style == selectedStyle
                        Box(
                            modifier = Modifier
                                .weight(1f)
                                .defaultMinSize(minHeight = controlMinHeight)
                                .background(if (isSelected) colors.ink else colors.background)
                                .semantics { selected = isSelected }
                                .eInkClickable(role = Role.Tab) { onSelectStyle(style) }
                                .padding(horizontal = 4.dp, vertical = 4.dp),
                            contentAlignment = Alignment.Center,
                        ) {
                            BasicText(
                                text = style.label,
                                style = EInkTypography.button.copy(
                                    color = if (isSelected) colors.background else colors.ink,
                                    textAlign = TextAlign.Center,
                                ),
                                maxLines = 2,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun NonEInkModeSettingSection(
    nonEInkMode: Boolean,
    onSetNonEInkMode: (Boolean) -> Unit,
    labelGap: Dp,
    controlMinHeight: Dp,
    horizontalPadding: Dp = 8.dp,
    modifier: Modifier = Modifier.fillMaxWidth(),
) {
    EInkSettingSection(
        title = "NON E-INK MODE",
        modifier = modifier,
        labelGap = labelGap,
    ) {
        EInkSegmentedToggle(
            options = listOf("Off", "On"),
            selectedIndex = if (nonEInkMode) 1 else 0,
            onSelect = { idx -> onSetNonEInkMode(idx == 1) },
            minHeight = controlMinHeight,
            horizontalPadding = horizontalPadding,
            modifier = Modifier.fillMaxWidth(),
        )
    }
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
                    overflow = TextOverflow.Ellipsis,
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
            EInkSettingSection(title = "SMALL SCREEN PREVIEW (480\u00D7800)") {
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
