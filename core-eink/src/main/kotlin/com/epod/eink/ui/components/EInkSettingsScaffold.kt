package com.epod.eink.ui.components

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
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
import androidx.compose.ui.platform.LocalDensity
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

internal fun formatAutoDownloadOptionLabel(wifiOnly: Boolean): String =
    if (wifiOnly) "Wi-Fi" else "Any"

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
 * Shared E-Ink Settings shell with 3 groups (Appearance, Sync/App, Account/Dev) separated by `1.dp`
 * horizontal `EInkDivider`s and Dev Settings pinned last.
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
    uiFontSummary: String? = null,
    onOpenUiFontPicker: (() -> Unit)? = null,
    customFontFolderLabel: String? = null,
    isScanningCustomFonts: Boolean = false,
    onPickFontFolder: (() -> Unit)? = null,
    onRescanFontFolder: (() -> Unit)? = null,
    onClearFontFolder: (() -> Unit)? = null,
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
    val pickerState = rememberEInkPickerState()
    val showExpandedIconPicker = shouldShowExpandedAppIconPicker(
        nonEInkMode = nonEInkMode,
        hasStyleCallback = onSetLauncherIconStyle != null,
    )

    LaunchedEffect(nonEInkMode, nightModeSetting) {
        val openId = pickerState.activePicker?.id ?: return@LaunchedEffect
        val shouldDismiss = when (openId) {
            "light_theme" -> !shouldShowLightThemeSetting(nonEInkMode, nightModeSetting) || onSetLightColorTheme == null
            "dark_theme" -> !shouldShowDarkThemeSetting(nonEInkMode, nightModeSetting) || onSetDarkColorTheme == null
            else -> false
        }
        if (shouldDismiss) {
            pickerState.dismiss()
        }
    }

    LaunchedEffect(showExpandedIconPicker) {
        if (pickerState.activePicker?.id == "app_icon") {
            pickerState.dismiss()
        }
    }

    LaunchedEffect(customFontFolderLabel) {
        if (customFontFolderLabel == null && pickerState.activePicker?.id == "font_folder") {
            pickerState.dismiss()
        }
    }

    val buttonContentPadding = when {
        controlMinHeight < 34.dp -> PaddingValues(horizontal = 10.dp, vertical = 4.dp)
        controlMinHeight < 40.dp -> PaddingValues(horizontal = 10.dp, vertical = 6.dp)
        else -> PaddingValues(horizontal = 10.dp, vertical = 8.dp)
    }
    val confirmMinWidth = if (controlMinHeight < 40.dp) 64.dp else 68.dp

    EInkPickerHost(
        pickerState = pickerState,
        modifier = modifier,
    ) {
        Column(
            modifier = Modifier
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
            )

            val renderSections: @Composable ColumnScope.() -> Unit = {
                if (nonEInkMode != null && onSetNonEInkMode != null) {
                    val eInkMode = !nonEInkMode
                    EInkSwitchSettingRow(
                        title = "E-INK MODE",
                        checked = eInkMode,
                        onCheckedChange = { enabled -> onSetNonEInkMode(!enabled) },
                        minHeight = controlMinHeight,
                        contentDescription = "E-Ink Mode",
                    )
                }

                EInkDropdownSettingRow(
                    pickerId = "dark_mode",
                    title = "DARK MODE",
                    pickerTitle = "DARK MODE",
                    options = NightModeSetting.entries,
                    selectedOption = nightModeSetting,
                    optionLabel = { setting ->
                        when (setting) {
                            NightModeSetting.AUTO -> "Auto"
                            NightModeSetting.OFF -> "Off"
                            NightModeSetting.ON -> "On"
                        }
                    },
                    onSelectOption = onSetNightModeSetting,
                    minHeight = controlMinHeight,
                )

                if (shouldShowLightThemeSetting(nonEInkMode, nightModeSetting) && onSetLightColorTheme != null) {
                    EInkDropdownSettingRow(
                        pickerId = "light_theme",
                        title = "LIGHT THEME",
                        pickerTitle = "LIGHT THEME",
                        options = LightColorTheme.entries,
                        selectedOption = lightColorTheme,
                        optionLabel = { it.label },
                        onSelectOption = onSetLightColorTheme,
                        minHeight = controlMinHeight,
                    )
                }

                if (shouldShowDarkThemeSetting(nonEInkMode, nightModeSetting) && onSetDarkColorTheme != null) {
                    EInkDropdownSettingRow(
                        pickerId = "dark_theme",
                        title = "DARK THEME",
                        pickerTitle = "DARK THEME",
                        options = DarkColorTheme.entries,
                        selectedOption = darkColorTheme,
                        optionLabel = { it.label },
                        onSelectOption = onSetDarkColorTheme,
                        minHeight = controlMinHeight,
                    )
                }

                val effectiveSelectCompactIcon: (Boolean) -> Unit = { isBlack ->
                    if (onSetLauncherIconStyle != null) {
                        onSetLauncherIconStyle(if (isBlack) LauncherIconStyle.BLACK else LauncherIconStyle.WHITE)
                    } else {
                        onSetDarkAppIcon(isBlack)
                    }
                }

                if (showExpandedIconPicker) {
                    val orderedIconStyles = listOf(
                        LauncherIconStyle.WHITE,
                        LauncherIconStyle.BLACK,
                        LauncherIconStyle.LIGHT,
                        LauncherIconStyle.DARK,
                        LauncherIconStyle.SEPIA,
                        LauncherIconStyle.NAVY,
                    )
                    EInkDropdownSettingRow(
                        pickerId = "app_icon",
                        title = "APP ICON",
                        pickerTitle = "APP ICON",
                        options = orderedIconStyles,
                        selectedOption = launcherIconStyle,
                        optionLabel = { it.label },
                        onSelectOption = onSetLauncherIconStyle!!,
                        minHeight = controlMinHeight,
                        columns = 2,
                        optionLeadingContent = { style, _ -> LauncherIconStyleSwatch(style) },
                    )
                } else {
                    val compactSelectedStyle = if (onSetLauncherIconStyle != null) {
                        launcherIconStyle
                    } else if (darkAppIcon) {
                        LauncherIconStyle.BLACK
                    } else {
                        LauncherIconStyle.WHITE
                    }
                    EInkDropdownSettingRow(
                        pickerId = "app_icon",
                        title = "APP ICON",
                        pickerTitle = "APP ICON",
                        options = listOf(LauncherIconStyle.WHITE, LauncherIconStyle.BLACK),
                        selectedOption = compactSelectedStyle,
                        optionLabel = { it.label },
                        onSelectOption = { style -> effectiveSelectCompactIcon(style == LauncherIconStyle.BLACK) },
                        minHeight = controlMinHeight,
                        fallbackLabel = compactSelectedStyle.label,
                    )
                }

                val fontScale = LocalDensity.current.fontScale
                val minFontControlWidth = computeSettingControlWidthDp(DEFAULT_SETTING_MAX_CONTROL_WIDTH_DP, fontScale).dp
                val maxFontControlWidth = maxOf(minFontControlWidth, 168.dp)

                if (onOpenUiFontPicker != null) {
                    val fontLabel = uiFontSummary?.takeIf { it.isNotBlank() } ?: "System Sans"
                    EInkSettingRow(
                        title = "UI FONT",
                        minControlWidth = DEFAULT_SETTING_MAX_CONTROL_WIDTH_DP.dp,
                        maxControlWidth = 168.dp,
                    ) { isStacked ->
                        EInkButton(
                            text = fontLabel,
                            onClick = onOpenUiFontPicker,
                            minHeight = controlMinHeight,
                            contentPadding = buttonContentPadding,
                            contentDescription = "UI Font: $fontLabel",
                            modifier = if (isStacked) {
                                Modifier.fillMaxWidth()
                            } else {
                                Modifier.widthIn(min = minFontControlWidth, max = maxFontControlWidth)
                            },
                        )
                    }
                }

                if (onPickFontFolder != null) {
                    EInkSettingRow(
                        title = "FONT FOLDER",
                        minControlWidth = DEFAULT_SETTING_MAX_CONTROL_WIDTH_DP.dp,
                        maxControlWidth = 168.dp,
                    ) { isStacked ->
                        val controlModifier = if (isStacked) {
                            Modifier.fillMaxWidth()
                        } else {
                            Modifier.widthIn(min = minFontControlWidth, max = maxFontControlWidth)
                        }
                        if (customFontFolderLabel == null) {
                            val chooseLabel = if (isScanningCustomFonts) "Scanning..." else "Choose..."
                            EInkButton(
                                text = chooseLabel,
                                onClick = onPickFontFolder,
                                minHeight = controlMinHeight,
                                contentPadding = buttonContentPadding,
                                contentDescription = "Font Folder: $chooseLabel",
                                modifier = controlModifier,
                            )
                        } else {
                            val displayLabel = if (isScanningCustomFonts) "Scanning..." else customFontFolderLabel
                            val isOpen = pickerState.activePicker?.id == "font_folder"
                            EInkSelectButton(
                                selectedLabel = displayLabel,
                                isOpen = isOpen,
                                pickerId = "font_folder",
                                minHeight = controlMinHeight,
                                contentDescription = "Font Folder: $displayLabel",
                                onClick = {
                                    pickerState.toggle(
                                        EInkActivePicker(
                                            id = "font_folder",
                                            title = "FONT FOLDER",
                                            items = listOf(
                                                EInkPickerItem(key = "rescan", label = "Rescan Folder"),
                                                EInkPickerItem(key = "change", label = "Change Folder"),
                                                EInkPickerItem(key = "clear", label = "Clear Folder"),
                                            ),
                                            selectedIndex = -1,
                                            onSelectIndex = { idx ->
                                                when (idx) {
                                                    0 -> onRescanFontFolder?.invoke()
                                                    1 -> onPickFontFolder()
                                                    2 -> onClearFontFolder?.invoke()
                                                }
                                            },
                                        ),
                                    )
                                },
                                modifier = controlModifier,
                            )
                        }
                    }
                }

                val hasSyncOrAppSections = (wifiOnlyDownloads != null && onSetWifiOnlyDownloads != null) ||
                    appSpecificSections != null
                if (hasSyncOrAppSections) {
                    EInkDivider(thickness = 1.dp)
                }

                if (wifiOnlyDownloads != null && onSetWifiOnlyDownloads != null) {
                    EInkDropdownSettingRow(
                        pickerId = "auto_download",
                        title = "AUTO-DOWNLOAD",
                        pickerTitle = "AUTO-DOWNLOAD",
                        options = listOf(true, false),
                        selectedOption = wifiOnlyDownloads,
                        optionLabel = ::formatAutoDownloadOptionLabel,
                        onSelectOption = onSetWifiOnlyDownloads,
                        minHeight = controlMinHeight,
                    )
                }

                appSpecificSections?.invoke(this)

                EInkDivider(thickness = 1.dp)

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
}
