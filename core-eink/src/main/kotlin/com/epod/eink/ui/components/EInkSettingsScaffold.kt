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
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.epod.eink.system.LauncherIconStyle
import com.epod.eink.system.MuditaDisplayMode
import com.epod.eink.ui.theme.DarkColorTheme
import com.epod.eink.ui.theme.EInkTheme
import com.epod.eink.ui.theme.EInkTypography
import com.epod.eink.ui.theme.LightColorTheme
import com.epod.eink.ui.theme.NightModeSetting

const val SETTINGS_ESTIMATED_CONTENT_HEIGHT_DP = 260f
const val SETTINGS_NON_EINK_THEME_ROW_HEIGHT_DP = 32f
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

fun shouldShowLightThemeSetting(
    nonEInkMode: Boolean?,
    nightModeSetting: NightModeSetting,
): Boolean = nonEInkMode == true && nightModeSetting != NightModeSetting.ON

fun shouldShowDarkThemeSetting(
    nonEInkMode: Boolean?,
    nightModeSetting: NightModeSetting,
): Boolean = nonEInkMode == true && nightModeSetting != NightModeSetting.OFF

fun computeVisibleNonEInkThemeRows(
    nonEInkMode: Boolean?,
    nightModeSetting: NightModeSetting,
    hasLightThemeCallback: Boolean = true,
    hasDarkThemeCallback: Boolean = true,
): Int = (if (shouldShowLightThemeSetting(nonEInkMode, nightModeSetting) && hasLightThemeCallback) 1 else 0) +
    (if (shouldShowDarkThemeSetting(nonEInkMode, nightModeSetting) && hasDarkThemeCallback) 1 else 0)

fun shouldShowExpandedAppIconPicker(
    nonEInkMode: Boolean?,
    hasStyleCallback: Boolean,
): Boolean = nonEInkMode == true && hasStyleCallback

fun shouldShowMuditaDisplayModeSetting(
    nonEInkMode: Boolean?,
    muditaDisplayMode: MuditaDisplayMode?,
    hasCallback: Boolean = true,
): Boolean = nonEInkMode != true && muditaDisplayMode != null && hasCallback

internal val NON_EINK_LAUNCHER_ICON_STYLES = listOf(
    LauncherIconStyle.LIGHT,
    LauncherIconStyle.DARK,
    LauncherIconStyle.BLUE,
    LauncherIconStyle.NAVY,
    LauncherIconStyle.RED,
    LauncherIconStyle.GREEN,
)

fun formatLauncherIconOptionLabel(
    style: LauncherIconStyle,
    nonEInkMode: Boolean,
): String = if (nonEInkMode) {
    when (style) {
        LauncherIconStyle.LIGHT -> "White"
        LauncherIconStyle.DARK -> "Black"
        else -> style.label
    }
} else {
    style.label
}

internal fun formatAutoDownloadOptionLabel(wifiOnly: Boolean): String =
    if (wifiOnly) "Wi-Fi" else "Any"

internal enum class SettingsAccountSectionMode {
    ACCOUNTS_NAV,
    INLINE_SIGN_OUT,
}

internal data class SettingsAccountSectionSpec(
    val mode: SettingsAccountSectionMode,
    val sectionTitle: String,
    val buttonLabel: String,
    val subtitle: String?,
)

internal fun resolveSettingsAccountSectionSpec(
    onOpenAccounts: (() -> Unit)?,
    accountsButtonLabel: String,
    accountSubtitle: String?,
): SettingsAccountSectionSpec {
    val visibleSubtitle = accountSubtitle?.takeIf { it.isNotBlank() }
    return if (onOpenAccounts != null) {
        SettingsAccountSectionSpec(
            mode = SettingsAccountSectionMode.ACCOUNTS_NAV,
            sectionTitle = "ACCOUNTS",
            buttonLabel = accountsButtonLabel.ifBlank { "Accounts" },
            subtitle = visibleSubtitle,
        )
    } else {
        SettingsAccountSectionSpec(
            mode = SettingsAccountSectionMode.INLINE_SIGN_OUT,
            sectionTitle = "ACCOUNT",
            buttonLabel = "Sign Out",
            subtitle = visibleSubtitle,
        )
    }
}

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
            style = EInkTypography.sectionLabel.copy(color = colors.inkSecondary),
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
    muditaDisplayMode: MuditaDisplayMode? = null,
    onSetMuditaDisplayMode: ((MuditaDisplayMode) -> Unit)? = null,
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
    onSignOut: () -> Unit = {},
    modifier: Modifier = Modifier,
    wifiOnlyDownloads: Boolean? = null,
    onSetWifiOnlyDownloads: ((Boolean) -> Unit)? = null,
    controlMinHeight: Dp = 40.dp,
    labelGap: Dp = 6.dp,
    useAdaptiveVerticalRhythm: Boolean = false,
    estimatedContentHeightDp: Float = SETTINGS_ESTIMATED_CONTENT_HEIGHT_DP,
    adaptiveGapCount: Int = 4,
    accountSubtitle: String? = null,
    appliedHorizontalCutoutDp: Dp = 0.dp,
    onOpenAccounts: (() -> Unit)? = null,
    accountsButtonLabel: String = "Accounts",
    showAccountSection: Boolean = true,
    appSpecificSections: (@Composable ColumnScope.() -> Unit)? = null,
) {
    val colors = EInkTheme.colors
    var confirmSignOut by remember { mutableStateOf(false) }
    val pickerState = rememberEInkPickerState()
    val iconStyleCallback = onSetLauncherIconStyle
    val showExpandedIconPicker = shouldShowExpandedAppIconPicker(
        nonEInkMode = nonEInkMode,
        hasStyleCallback = iconStyleCallback != null,
    )

    LaunchedEffect(nonEInkMode, nightModeSetting, muditaDisplayMode) {
        val openId = pickerState.activePicker?.id ?: return@LaunchedEffect
        val shouldDismiss = when (openId) {
            "mudita_display_mode" -> !shouldShowMuditaDisplayModeSetting(
                nonEInkMode,
                muditaDisplayMode,
                onSetMuditaDisplayMode != null,
            )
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
        BoxWithConstraints(
            modifier = Modifier
                .fillMaxSize()
                .background(colors.background),
        ) {
            val screenPadding = rememberResponsiveScreenPadding(
                viewportWidthDp = maxWidth,
                appliedHorizontalCutoutDp = appliedHorizontalCutoutDp,
                baseRowPaddingDp = 14.dp,
            )
            val topBarHorizPadDp = screenPadding.topBarHorizontalDp
            val contentHorizPadDp = screenPadding.rowHorizontalDp

            Column(
                modifier = Modifier.fillMaxSize(),
            ) {
                EInkTopBar(
                    horizontalPadding = topBarHorizPadDp,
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

                if (
                    shouldShowMuditaDisplayModeSetting(
                        nonEInkMode = nonEInkMode,
                        muditaDisplayMode = muditaDisplayMode,
                        hasCallback = onSetMuditaDisplayMode != null,
                    )
                ) {
                    EInkDropdownSettingRow(
                        pickerId = "mudita_display_mode",
                        title = "DISPLAY MODE",
                        pickerTitle = "DISPLAY MODE",
                        options = MuditaDisplayMode.entries,
                        selectedOption = muditaDisplayMode!!,
                        optionLabel = { it.label },
                        onSelectOption = onSetMuditaDisplayMode!!,
                        minHeight = controlMinHeight,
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
                    if (iconStyleCallback != null) {
                        iconStyleCallback(if (isBlack) LauncherIconStyle.BLACK else LauncherIconStyle.WHITE)
                    } else {
                        onSetDarkAppIcon(isBlack)
                    }
                }

                if (nonEInkMode == true && iconStyleCallback != null) {
                    EInkDropdownSettingRow(
                        pickerId = "app_icon",
                        title = "APP ICON",
                        pickerTitle = "APP ICON",
                        options = NON_EINK_LAUNCHER_ICON_STYLES,
                        selectedOption = launcherIconStyle,
                        optionLabel = { formatLauncherIconOptionLabel(it, nonEInkMode = true) },
                        onSelectOption = iconStyleCallback,
                        minHeight = controlMinHeight,
                        columns = 2,
                        pageSize = 10,
                        optionLeadingContent = { style, _ -> LauncherIconStyleSwatch(style) },
                        fallbackLabel = formatLauncherIconOptionLabel(launcherIconStyle, nonEInkMode = true),
                    )
                } else {
                    val compactSelectedStyle = if (iconStyleCallback != null) {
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

                if (onOpenUiFontPicker != null) {
                    val fontLabel = uiFontSummary?.takeIf { it.isNotBlank() } ?: "Lato"
                    EInkSettingRow(title = "UI FONT") {
                        EInkSelectButton(
                            selectedLabel = fontLabel,
                            isOpen = false,
                            trailingChevronSideways = true,
                            onClick = onOpenUiFontPicker,
                            minHeight = controlMinHeight,
                            contentDescription = "UI Font: $fontLabel",
                            modifier = Modifier.fillMaxWidth(),
                        )
                    }
                }

                if (onPickFontFolder != null) {
                    Column(
                        modifier = Modifier.fillMaxWidth(),
                        verticalArrangement = Arrangement.spacedBy(3.dp),
                    ) {
                        EInkSettingRow(title = "FONT FOLDER") {
                            val buttonLabel = if (isScanningCustomFonts) "Scanning…" else "Pick"
                            if (customFontFolderLabel == null) {
                                EInkButton(
                                    text = buttonLabel,
                                    onClick = onPickFontFolder,
                                    minHeight = controlMinHeight,
                                    contentPadding = buttonContentPadding,
                                    contentDescription = "Font Folder: $buttonLabel",
                                    modifier = Modifier.fillMaxWidth(),
                                )
                            } else {
                                val isOpen = pickerState.activePicker?.id == "font_folder"
                                EInkSelectButton(
                                    selectedLabel = buttonLabel,
                                    isOpen = isOpen,
                                    pickerId = "font_folder",
                                    minHeight = controlMinHeight,
                                    contentDescription = "Font Folder: $customFontFolderLabel",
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
                                                minWidthDp = 176f,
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
                                    modifier = Modifier.fillMaxWidth(),
                                )
                            }
                        }

                        val folderSubtitle = customFontFolderLabel?.trim()?.takeIf { it.isNotEmpty() }
                        if (folderSubtitle != null) {
                            BasicText(
                                text = folderSubtitle,
                                style = EInkTypography.caption.copy(
                                    color = colors.inkSecondary,
                                    fontFeatureSettings = "tnum",
                                ),
                                maxLines = 2,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.fillMaxWidth(),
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

                if (showAccountSection) {
                val accountSpec = resolveSettingsAccountSectionSpec(
                    onOpenAccounts = onOpenAccounts,
                    accountsButtonLabel = accountsButtonLabel,
                    accountSubtitle = accountSubtitle,
                )
                EInkSettingSection(title = accountSpec.sectionTitle, labelGap = labelGap) {
                    if (accountSpec.subtitle != null) {
                        BasicText(
                            text = accountSpec.subtitle,
                            style = EInkTypography.body.copy(color = colors.inkSecondary),
                        )
                        Spacer(modifier = Modifier.height(8.dp))
                    }
                    if (onOpenAccounts != null) {
                        EInkButton(
                            text = accountSpec.buttonLabel,
                            onClick = onOpenAccounts,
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
                    } else if (!confirmSignOut) {
                        EInkButton(
                            text = accountSpec.buttonLabel,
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
                                tone = EInkButtonTone.DESTRUCTIVE,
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
                            .padding(horizontal = contentHorizPadDp, vertical = vPad),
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
                        val visibleThemeRows = computeVisibleNonEInkThemeRows(
                            nonEInkMode = nonEInkMode,
                            nightModeSetting = nightModeSetting,
                            hasLightThemeCallback = onSetLightColorTheme != null,
                            hasDarkThemeCallback = onSetDarkColorTheme != null,
                        )
                        val visibleDisplayModeRows = if (
                            shouldShowMuditaDisplayModeSetting(
                                nonEInkMode = nonEInkMode,
                                muditaDisplayMode = muditaDisplayMode,
                                hasCallback = onSetMuditaDisplayMode != null,
                            )
                        ) {
                            1
                        } else {
                            0
                        }
                        val rhythm = computeSettingsVerticalRhythm(
                            availableHeightDp = maxHeight.value,
                            fontScale = LocalDensity.current.fontScale,
                            estimatedContentHeightDp = estimatedContentHeightDp +
                                (visibleThemeRows + visibleDisplayModeRows) * SETTINGS_NON_EINK_THEME_ROW_HEIGHT_DP,
                            gapCount = adaptiveGapCount + visibleThemeRows + visibleDisplayModeRows,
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
}
