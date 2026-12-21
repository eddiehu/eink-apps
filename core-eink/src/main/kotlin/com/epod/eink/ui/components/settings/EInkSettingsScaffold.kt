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
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.BasicText
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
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
import com.epod.eink.ui.theme.EInkTheme
import com.epod.eink.ui.theme.EInkTypography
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

private val ACCOUNTS_COUNT_REGEX = Regex("""\(\s*(\d+)\s*\)$""")

internal fun resolveAccountsNavigationValue(
    accountsSummary: String?,
    accountsButtonLabel: String,
): String? {
    val explicit = accountsSummary?.trim()?.takeIf { it.isNotEmpty() }
    if (explicit != null) return explicit
    val trimmedLabel = accountsButtonLabel.trim()
    val match = ACCOUNTS_COUNT_REGEX.find(trimmedLabel)
    if (match != null) return match.groupValues[1]
    if (trimmedLabel.equals("Accounts", ignoreCase = true) || trimmedLabel.isEmpty()) {
        return "None"
    }
    return trimmedLabel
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
 * Shared E-Ink Settings shell with 3 groups (Display/Appearance/Font, Sync/App, Account/Dev)
 * separated by `1.dp` horizontal `EInkDivider`s and Dev Settings pinned last.
 */
@Composable
fun EInkSettingsScaffold(
    onBack: () -> Unit,
    onOpenDevSettings: () -> Unit,
    modifier: Modifier = Modifier,
    nonEInkMode: Boolean? = null,
    onSetNonEInkMode: ((Boolean) -> Unit)? = null,
    appearanceSummary: String? = null,
    onOpenAppearance: (() -> Unit)? = null,
    uiFontSummary: String? = null,
    onOpenUiFontPicker: (() -> Unit)? = null,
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
    accountsSummary: String? = null,
    onSignOut: () -> Unit = {},
    showAccountSection: Boolean = true,
    appSpecificSections: (@Composable ColumnScope.() -> Unit)? = null,
) {
    val colors = EInkTheme.colors
    var confirmSignOut by remember { mutableStateOf(false) }
    val pickerState = rememberEInkPickerState()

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

                    if (onOpenAppearance != null) {
                        val trimmedAppearance = appearanceSummary?.trim()?.takeIf { it.isNotEmpty() }
                        EInkNavigationSettingRow(
                            title = "APPEARANCE",
                            value = trimmedAppearance,
                            onClick = onOpenAppearance,
                            minHeight = controlMinHeight,
                            contentDescription = if (trimmedAppearance != null) {
                                "Appearance: $trimmedAppearance"
                            } else {
                                "Appearance"
                            },
                        )
                    }

                    if (onOpenUiFontPicker != null) {
                        val fontLabel = uiFontSummary?.takeIf { it.isNotBlank() } ?: "Lato"
                        EInkNavigationSettingRow(
                            title = "UI FONT",
                            value = fontLabel,
                            onClick = onOpenUiFontPicker,
                            minHeight = controlMinHeight,
                            contentDescription = "UI Font: $fontLabel",
                        )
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
                        if (onOpenAccounts != null) {
                            val accountsValue = resolveAccountsNavigationValue(
                                accountsSummary = accountsSummary,
                                accountsButtonLabel = accountsButtonLabel,
                            )
                            EInkNavigationSettingRow(
                                title = accountSpec.sectionTitle,
                                value = accountsValue,
                                subtitle = accountSpec.subtitle,
                                onClick = onOpenAccounts,
                                minHeight = controlMinHeight,
                                contentDescription = if (accountsValue != null) {
                                    "Accounts: $accountsValue"
                                } else {
                                    "Accounts"
                                },
                            )
                        } else {
                            EInkSettingSection(title = accountSpec.sectionTitle, labelGap = labelGap) {
                                if (accountSpec.subtitle != null) {
                                    BasicText(
                                        text = accountSpec.subtitle,
                                        style = EInkTypography.body.copy(color = colors.inkSecondary),
                                    )
                                    Spacer(modifier = Modifier.height(8.dp))
                                }
                                if (!confirmSignOut) {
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
                    }

                    // Always pinned last at the bottom of Settings
                    EInkNavigationSettingRow(
                        title = "DEV SETTINGS",
                        onClick = onOpenDevSettings,
                        minHeight = controlMinHeight,
                        contentDescription = "Dev Settings",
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
}
