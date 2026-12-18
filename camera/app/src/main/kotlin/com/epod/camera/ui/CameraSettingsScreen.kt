package com.epod.camera.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.epod.camera.model.GrainLevel
import com.epod.camera.model.WbPreset
import com.epod.eink.system.LauncherIconStyle
import com.epod.eink.system.MuditaDisplayMode
import com.epod.eink.ui.components.EInkButton
import com.epod.eink.ui.components.EInkDropdownSettingRow
import com.epod.eink.ui.components.EInkSettingSection
import com.epod.eink.ui.components.EInkSettingsScaffold
import com.epod.eink.ui.components.EInkSwitchSettingRow
import com.epod.eink.ui.theme.DarkColorTheme
import com.epod.eink.ui.theme.EInkTheme
import com.epod.eink.ui.theme.EInkTypography
import com.epod.eink.ui.theme.LightColorTheme
import com.epod.eink.ui.theme.NightModeSetting

internal const val CAMERA_SETTINGS_ESTIMATED_HEIGHT_DP = 404f
internal const val CAMERA_SETTINGS_GAP_COUNT = 10

@Composable
fun CameraSettingsScreen(
    nightModeSetting: NightModeSetting,
    nonEInkMode: Boolean,
    lightColorTheme: LightColorTheme,
    darkColorTheme: DarkColorTheme,
    muditaDisplayMode: MuditaDisplayMode?,
    darkAppIcon: Boolean,
    launcherIconStyle: LauncherIconStyle,
    uiFontSummary: String?,
    customFontFolderLabel: String?,
    isScanningCustomFonts: Boolean,
    pendingCount: Int,
    isDeveloping: Boolean,
    grainLevel: GrainLevel,
    wbPreset: WbPreset,
    gridEnabled: Boolean,
    onBack: () -> Unit,
    onSetNightModeSetting: (NightModeSetting) -> Unit,
    onSetNonEInkMode: (Boolean) -> Unit,
    onSetMuditaDisplayMode: ((MuditaDisplayMode) -> Unit)?,
    onSetLightColorTheme: (LightColorTheme) -> Unit,
    onSetDarkColorTheme: (DarkColorTheme) -> Unit,
    onSetDarkAppIcon: (Boolean) -> Unit,
    onSetLauncherIconStyle: (LauncherIconStyle) -> Unit,
    onOpenUiFontPicker: () -> Unit,
    onPickFontFolder: () -> Unit,
    onRescanFontFolder: () -> Unit,
    onClearFontFolder: () -> Unit,
    onDevelopNow: () -> Unit,
    onSetGrainLevel: (GrainLevel) -> Unit,
    onSetWbPreset: (WbPreset) -> Unit,
    onSetGridEnabled: (Boolean) -> Unit,
    onOpenDevSettings: () -> Unit,
    modifier: Modifier = Modifier,
    appliedHorizontalCutoutDp: Dp = 0.dp,
) {
    val colors = EInkTheme.colors

    EInkSettingsScaffold(
        nightModeSetting = nightModeSetting,
        darkAppIcon = darkAppIcon,
        onBack = onBack,
        onSetNightModeSetting = onSetNightModeSetting,
        onSetDarkAppIcon = onSetDarkAppIcon,
        launcherIconStyle = launcherIconStyle,
        onSetLauncherIconStyle = onSetLauncherIconStyle,
        nonEInkMode = nonEInkMode,
        onSetNonEInkMode = onSetNonEInkMode,
        muditaDisplayMode = muditaDisplayMode,
        onSetMuditaDisplayMode = onSetMuditaDisplayMode,
        lightColorTheme = lightColorTheme,
        onSetLightColorTheme = onSetLightColorTheme,
        darkColorTheme = darkColorTheme,
        onSetDarkColorTheme = onSetDarkColorTheme,
        uiFontSummary = uiFontSummary,
        onOpenUiFontPicker = onOpenUiFontPicker,
        customFontFolderLabel = customFontFolderLabel,
        isScanningCustomFonts = isScanningCustomFonts,
        onPickFontFolder = onPickFontFolder,
        onRescanFontFolder = onRescanFontFolder,
        onClearFontFolder = onClearFontFolder,
        onOpenDevSettings = onOpenDevSettings,
        showAccountSection = false,
        controlMinHeight = 32.dp,
        labelGap = 4.dp,
        useAdaptiveVerticalRhythm = true,
        estimatedContentHeightDp = CAMERA_SETTINGS_ESTIMATED_HEIGHT_DP,
        adaptiveGapCount = CAMERA_SETTINGS_GAP_COUNT,
        appliedHorizontalCutoutDp = appliedHorizontalCutoutDp,
        modifier = modifier,
        appSpecificSections = {
            EInkSettingSection(title = "PENDING QUEUE", labelGap = 4.dp) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    BasicText(
                        text = if (isDeveloping) {
                            "Developing… ($pendingCount pending)"
                        } else {
                            "$pendingCount pending"
                        },
                        style = EInkTypography.body.copy(
                            color = colors.inkSecondary,
                            fontFeatureSettings = "tnum",
                        ),
                        modifier = Modifier.weight(1f),
                    )
                    EInkButton(
                        text = "Develop now",
                        onClick = onDevelopNow,
                        filled = pendingCount > 0 && !isDeveloping,
                        enabled = pendingCount > 0 && !isDeveloping,
                        minHeight = 32.dp,
                        contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp),
                        modifier = Modifier.defaultMinSize(minWidth = 104.dp),
                    )
                }
            }

            EInkDropdownSettingRow(
                pickerId = "grain_intensity",
                title = "GRAIN INTENSITY",
                pickerTitle = "GRAIN INTENSITY",
                options = GrainLevel.entries,
                selectedOption = grainLevel,
                optionLabel = { it.label },
                onSelectOption = onSetGrainLevel,
                minHeight = 32.dp,
            )

            EInkDropdownSettingRow(
                pickerId = "white_balance",
                title = "WHITE BALANCE",
                pickerTitle = "WHITE BALANCE",
                options = WbPreset.entries,
                selectedOption = wbPreset,
                optionLabel = { it.label },
                onSelectOption = onSetWbPreset,
                minHeight = 32.dp,
            )

            EInkSwitchSettingRow(
                title = "RULE-OF-THIRDS GRID",
                checked = gridEnabled,
                onCheckedChange = onSetGridEnabled,
                minHeight = 32.dp,
                contentDescription = "Rule-of-Thirds Grid",
            )
        },
    )
}
