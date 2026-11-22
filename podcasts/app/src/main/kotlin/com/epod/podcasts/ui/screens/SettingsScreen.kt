package com.epod.podcasts.ui.screens

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.epod.eink.ui.components.CheckmarkGlyph
import com.epod.eink.ui.components.EInkButton
import com.epod.eink.ui.components.EInkSettingSection
import com.epod.eink.ui.components.EInkSettingsScaffold
import com.epod.eink.ui.theme.EInkTheme
import com.epod.eink.ui.theme.EInkTypography
import com.epod.eink.ui.theme.NightModeSetting
import com.epod.podcasts.playback.BatteryOptimizationHelper

@Composable
fun SettingsScreen(
    nightModeSetting: NightModeSetting,
    wifiOnlyDownloads: Boolean,
    accountEmail: String,
    nonEInkMode: Boolean = false,
    onBack: () -> Unit,
    onSetNightModeSetting: (NightModeSetting) -> Unit,
    onSetWifiOnlyDownloads: (Boolean) -> Unit,
    onSetNonEInkMode: (Boolean) -> Unit = {},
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

    DisposableEffect(lifecycleOwner, context) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                isUnrestrictedBattery = BatteryOptimizationHelper.isIgnoringBatteryOptimizations(context)
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    EInkSettingsScaffold(
        nightModeSetting = nightModeSetting,
        darkAppIcon = darkAppIcon,
        onBack = onBack,
        onSetNightModeSetting = onSetNightModeSetting,
        onSetDarkAppIcon = onSetDarkAppIcon,
        nonEInkMode = nonEInkMode,
        onSetNonEInkMode = onSetNonEInkMode,
        onOpenDevSettings = onOpenDevSettings,
        onSignOut = onSignOut,
        modifier = modifier,
        wifiOnlyDownloads = wifiOnlyDownloads,
        onSetWifiOnlyDownloads = onSetWifiOnlyDownloads,
        twoColumnAppearanceRow = true,
        controlMinHeight = 36.dp,
        labelGap = 4.dp,
        useAdaptiveVerticalRhythm = true,
        estimatedContentHeightDp = if (isUnrestrictedBattery) 340f else 382f,
        adaptiveGapCount = 5,
        accountSubtitle = accountEmail.ifBlank { "Signed in" },
        appSpecificSections = {
            EInkSettingSection(title = "BACKGROUND ACTIVITY", labelGap = 4.dp) {
                if (isUnrestrictedBattery) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        BasicText(
                            text = "Status: Unrestricted",
                            style = EInkTypography.body.copy(color = colors.ink),
                        )
                        CheckmarkGlyph(
                            color = colors.ink,
                            modifier = Modifier.size(14.dp),
                        )
                    }
                } else {
                    BasicText(
                        text = "Status: Restricted",
                        style = EInkTypography.body.copy(color = colors.ink),
                    )
                }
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
                        minHeight = 36.dp,
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
            }
        },
    )
}
