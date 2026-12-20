package com.epod.camera.ui

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.epod.camera.model.GrainLevel
import com.epod.camera.model.WbPreset
import com.epod.eink.ui.components.EInkButton
import com.epod.eink.ui.components.EInkDropdownSettingRow
import com.epod.eink.ui.components.EInkSettingSection
import com.epod.eink.ui.components.EInkSettingsScaffold
import com.epod.eink.ui.components.EInkSwitchSettingRow
import com.epod.eink.ui.components.formatAppearanceSummary
import com.epod.eink.ui.theme.DarkColorTheme
import com.epod.eink.ui.theme.EInkTheme
import com.epod.eink.ui.theme.EInkTypography
import com.epod.eink.ui.theme.LightColorTheme
import com.epod.eink.ui.theme.NightModeSetting

internal const val CAMERA_SETTINGS_ESTIMATED_HEIGHT_DP = 286f
internal const val CAMERA_SETTINGS_GAP_COUNT = 7

@Composable
fun CameraSettingsScreen(
    nightModeSetting: NightModeSetting,
    nonEInkMode: Boolean,
    lightColorTheme: LightColorTheme,
    darkColorTheme: DarkColorTheme,
    uiFontSummary: String?,
    pendingCount: Int,
    isDeveloping: Boolean,
    grainLevel: GrainLevel,
    wbPreset: WbPreset,
    onBack: () -> Unit,
    onSetNonEInkMode: (Boolean) -> Unit,
    onOpenAppearance: () -> Unit = {},
    appearanceSummary: String? = null,
    onOpenUiFontPicker: () -> Unit,
    onDevelopNow: () -> Unit,
    onSetGrainLevel: (GrainLevel) -> Unit,
    onSetWbPreset: (WbPreset) -> Unit,
    onOpenDevSettings: () -> Unit,
    modifier: Modifier = Modifier,
    appliedHorizontalCutoutDp: Dp = 0.dp,
) {
    val colors = EInkTheme.colors
    val resolvedAppearanceSummary = appearanceSummary ?: formatAppearanceSummary(
        nightModeSetting = nightModeSetting,
        nonEInkMode = nonEInkMode,
        lightColorTheme = lightColorTheme,
        darkColorTheme = darkColorTheme,
        isSystemInDarkTheme = isSystemInDarkTheme(),
    )

    EInkSettingsScaffold(
        onBack = onBack,
        onOpenDevSettings = onOpenDevSettings,
        nonEInkMode = nonEInkMode,
        onSetNonEInkMode = onSetNonEInkMode,
        appearanceSummary = resolvedAppearanceSummary,
        onOpenAppearance = onOpenAppearance,
        uiFontSummary = uiFontSummary,
        onOpenUiFontPicker = onOpenUiFontPicker,
        showAccountSection = false,
        controlMinHeight = 36.dp,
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
                        minHeight = 36.dp,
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
                minHeight = 36.dp,
            )

            EInkDropdownSettingRow(
                pickerId = "white_balance",
                title = "WHITE BALANCE",
                pickerTitle = "WHITE BALANCE",
                options = WbPreset.entries,
                selectedOption = wbPreset,
                optionLabel = { it.label },
                onSelectOption = onSetWbPreset,
                minHeight = 36.dp,
            )
        },
    )
}

@Composable
fun CameraRawCaptureDevSection(
    keepRawCaptures: Boolean,
    rawCaptureSummary: String,
    rawCaptureCount: Int,
    onSetKeepRawCaptures: (Boolean) -> Unit,
    onClearRawCaptures: () -> Unit,
    modifier: Modifier = Modifier,
    rawCaptureTotalBytes: Long = 0L,
) {
    val colors = EInkTheme.colors
    EInkSettingSection(
        title = "RAW CAPTURES (.I420)",
        modifier = modifier.fillMaxWidth(),
    ) {
        EInkSwitchSettingRow(
            title = "KEEP RAW CAPTURES",
            checked = keepRawCaptures,
            onCheckedChange = onSetKeepRawCaptures,
            minHeight = 36.dp,
        )
        Spacer(modifier = Modifier.height(6.dp))
        BasicText(
            text = "Saves raw .i420 + .json in Android/data/com.epod.camera/files/raw_captures (~12 MB/shot).",
            style = EInkTypography.caption.copy(color = colors.inkSecondary),
        )
        Spacer(modifier = Modifier.height(8.dp))
        BasicText(
            text = rawCaptureSummary,
            style = EInkTypography.body.copy(
                color = colors.ink,
                fontFeatureSettings = "tnum",
            ),
        )
        Spacer(modifier = Modifier.height(8.dp))
        EInkButton(
            text = "Clear Raw Captures",
            onClick = onClearRawCaptures,
            enabled = rawCaptureCount > 0 || rawCaptureTotalBytes > 0L,
            minHeight = 40.dp,
            modifier = Modifier.fillMaxWidth(),
        )
    }
}
