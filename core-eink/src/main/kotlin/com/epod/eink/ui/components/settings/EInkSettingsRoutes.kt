package com.epod.eink.ui.components

import android.net.Uri
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.epod.eink.preview.KompaktPreviewMode
import com.epod.eink.storage.EInkAppearanceState
import com.epod.eink.system.CutoutOverlayMode
import com.epod.eink.system.EInkApplication
import com.epod.eink.system.LauncherIconStyle
import com.epod.eink.system.MuditaDisplayMode
import com.epod.eink.system.MuditaDisplayModeController
import com.epod.eink.ui.font.EInkFontCatalog
import com.epod.eink.ui.font.EInkFontFamily
import com.epod.eink.ui.font.EInkFontSelection
import com.epod.eink.ui.theme.DarkColorTheme
import com.epod.eink.ui.theme.LightColorTheme
import com.epod.eink.ui.theme.NightModeSetting

/**
 * Shared route composables for `AppearanceSettings`, `UiFontPicker`, and `DevSettings`
 * across ePod apps.
 */
object EInkSettingsRoutes {
    @Composable
    fun Appearance(
        appearance: EInkAppearanceState,
        onBack: () -> Unit,
        onSetNightModeSetting: (NightModeSetting) -> Unit,
        onSetDarkAppIcon: (Boolean) -> Unit,
        onSetLauncherIconStyle: (LauncherIconStyle) -> Unit,
        onSetMuditaDisplayMode: (MuditaDisplayMode) -> Unit,
        onSetLightColorTheme: (LightColorTheme) -> Unit,
        onSetDarkColorTheme: (DarkColorTheme) -> Unit,
        appliedHorizontalCutoutDp: Dp = 0.dp,
    ) {
        EInkAppearanceScreen(
            nightModeSetting = appearance.nightModeSetting,
            onBack = onBack,
            onSetNightModeSetting = onSetNightModeSetting,
            darkAppIcon = appearance.darkAppIcon,
            onSetDarkAppIcon = onSetDarkAppIcon,
            launcherIconStyle = appearance.launcherIconStyle,
            onSetLauncherIconStyle = onSetLauncherIconStyle,
            nonEInkMode = appearance.nonEInkMode,
            muditaDisplayMode = appearance.muditaDisplayMode.takeIf { appearance.muditaKompaktMode },
            onSetMuditaDisplayMode = onSetMuditaDisplayMode,
            lightColorTheme = appearance.lightColorTheme,
            onSetLightColorTheme = onSetLightColorTheme,
            darkColorTheme = appearance.darkColorTheme,
            onSetDarkColorTheme = onSetDarkColorTheme,
            appliedHorizontalCutoutDp = appliedHorizontalCutoutDp,
        )
    }

    @Composable
    fun UiFontPicker(
        appearance: EInkAppearanceState,
        userFonts: List<EInkFontFamily>,
        customFontFolderName: String?,
        isScanningCustomFonts: Boolean,
        onBack: () -> Unit,
        onSelectUiFontSelection: (EInkFontSelection) -> Unit,
        onSelectUiFontScalePercent: (Int) -> Unit,
        onSelectCustomFontFolder: (Uri) -> Unit,
        onRescanCustomFontFolder: () -> Unit,
        onClearCustomFontFolder: () -> Unit,
        appliedHorizontalCutoutDp: Dp = 0.dp,
    ) {
        val pickCustomFontFolder = rememberCustomFontFolderLauncher(onSelectCustomFontFolder)
        EInkUiFontPickerScreen(
            selection = appearance.uiFontSelection,
            userFonts = userFonts,
            fallbackId = EInkFontCatalog.DEFAULT_UI_FONT_ID,
            nonEInkMode = appearance.nonEInkMode,
            uiFontScalePercent = appearance.uiFontScalePercent,
            onSelectUiFontScalePercent = onSelectUiFontScalePercent,
            onSelect = onSelectUiFontSelection,
            onBack = onBack,
            customFontFolderLabel = formatCustomFontFolderSubtitle(
                folderName = customFontFolderName,
                importedFamilyCount = userFonts.size,
            ),
            isScanningCustomFonts = isScanningCustomFonts,
            onPickCustomFontFolder = pickCustomFontFolder,
            onRescanCustomFontFolder = onRescanCustomFontFolder,
            onClearCustomFontFolder = onClearCustomFontFolder,
            appliedHorizontalCutoutDp = appliedHorizontalCutoutDp,
        )
    }

    @Composable
    fun DevSettings(
        appearance: EInkAppearanceState,
        storageSummary: String,
        muditaDisplayModeController: MuditaDisplayModeController,
        onBack: () -> Unit,
        onSetKompaktPreviewMode: (KompaktPreviewMode) -> Unit,
        onRefreshStorageStats: () -> Unit,
        onSetMuditaKompaktMode: (Boolean) -> Unit,
        coldStartMs: Long? = EInkApplication.coldStartFullyDrawnMs,
        onClearUnpinnedCache: (() -> Unit)? = null,
        cutoutOverlayMode: CutoutOverlayMode? = null,
        cutoutDiagnosticsSummary: String? = null,
        onSetCutoutOverlayMode: ((CutoutOverlayMode) -> Unit)? = null,
        appliedHorizontalCutoutDp: Dp = 0.dp,
        extraSections: (@Composable ColumnScope.() -> Unit)? = null,
    ) {
        val eInkDisplayDiagnosticsSummary by
            muditaDisplayModeController.diagnosticsSummaryFlow.collectAsStateWithLifecycle()
        EInkDevSettingsScreen(
            kompaktPreviewMode = appearance.kompaktPreviewMode,
            storageSummary = storageSummary,
            coldStartMs = coldStartMs,
            onBack = onBack,
            onSetKompaktPreviewMode = onSetKompaktPreviewMode,
            onRefreshStorageStats = onRefreshStorageStats,
            onClearUnpinnedCache = onClearUnpinnedCache,
            cutoutOverlayMode = cutoutOverlayMode,
            cutoutDiagnosticsSummary = cutoutDiagnosticsSummary,
            onSetCutoutOverlayMode = onSetCutoutOverlayMode,
            muditaKompaktMode = appearance.muditaKompaktMode,
            onSetMuditaKompaktMode = onSetMuditaKompaktMode,
            eInkDisplayDiagnosticsSummary = eInkDisplayDiagnosticsSummary,
            appliedHorizontalCutoutDp = appliedHorizontalCutoutDp,
            extraSections = extraSections,
        )
    }
}
