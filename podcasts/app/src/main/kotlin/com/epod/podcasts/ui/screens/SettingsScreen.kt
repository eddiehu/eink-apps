package com.epod.podcasts.ui.screens

import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.epod.eink.ui.components.EInkButton
import com.epod.eink.ui.components.EInkSettingSection
import com.epod.eink.ui.components.EInkSettingsScaffold
import com.epod.eink.ui.theme.EInkTheme
import com.epod.eink.ui.theme.EInkTypography
import com.epod.podcasts.playback.BatteryOptimizationHelper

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
        nightMode = nightMode,
        darkAppIcon = darkAppIcon,
        onBack = onBack,
        onSetNightMode = onSetNightMode,
        onSetDarkAppIcon = onSetDarkAppIcon,
        onOpenDevSettings = onOpenDevSettings,
        onSignOut = onSignOut,
        modifier = modifier,
        wifiOnlyDownloads = wifiOnlyDownloads,
        onSetWifiOnlyDownloads = onSetWifiOnlyDownloads,
        twoColumnAppearanceRow = false,
        controlMinHeight = 40.dp,
        labelGap = 6.dp,
        useAdaptiveVerticalRhythm = false,
        accountSubtitle = accountEmail.ifBlank { "Signed in" },
        appSpecificSections = {
            EInkSettingSection(title = "BACKGROUND ACTIVITY", labelGap = 6.dp) {
                BasicText(
                    text = if (isUnrestrictedBattery) "Status: Unrestricted \u2713" else "Status: Restricted",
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
        },
    )
}
