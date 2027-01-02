package com.epod.reader.ui.reader

import android.net.Uri
import com.epod.eink.preview.KompaktPreviewMode
import com.epod.eink.system.CutoutOverlayMode
import com.epod.eink.system.LauncherIconStyle
import com.epod.eink.system.MuditaDisplayMode
import com.epod.eink.ui.font.EInkFontSelection
import com.epod.eink.ui.theme.DarkColorTheme
import com.epod.eink.ui.theme.LightColorTheme
import com.epod.eink.ui.theme.NightModeSetting
import com.epod.reader.data.prefs.AppPreferences
import com.epod.reader.data.prefs.HomeTabKey
import com.epod.reader.data.sync.SyncCoordinator
import com.epod.reader.engine.model.PublisherStyleOptions
import com.epod.reader.engine.model.ReaderFontFamily
import com.epod.reader.ui.state.ReaderUiState
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update

/**
 * Cohesive facade for theme, typography, layout formatting, display-mode, and app-level
 * preference mutations exposed by [com.epod.reader.ui.ReaderViewModel].
 */
internal class ReaderAppearanceActions(
    private val scope: CoroutineScope,
    private val preferences: AppPreferences,
    private val appearanceCoordinator: ReaderAppearanceCoordinator,
    private val sessionController: ReaderSessionController,
    private val syncCoordinator: SyncCoordinator,
    private val uiState: MutableStateFlow<ReaderUiState>,
    private val resolveReaderModes: (ReaderUiState) -> ReaderUiState,
    private val repaginateLastViewportIfOpen: () -> Unit,
    private val reloadActiveDocumentImagesIfOpen: () -> Unit,
) {
    fun cycleFooterMetricMode() {
        appearanceCoordinator.cycleFooterMetricMode(uiState.value)
        uiState.update(resolveReaderModes)
    }

    fun toggleCompactBookFooterShowClock() {
        appearanceCoordinator.toggleCompactBookFooterShowClock(uiState.value)
        uiState.update(resolveReaderModes)
    }

    fun setReaderPaginationEnabled(enabled: Boolean) {
        appearanceCoordinator.setReaderPaginationEnabled(uiState.value, enabled)
        uiState.update(resolveReaderModes)
        repaginateLastViewportIfOpen()
    }

    fun setNightModeSetting(setting: NightModeSetting) = preferences.setNightModeSetting(setting)
    fun setDarkAppIcon(darkIcon: Boolean) = preferences.setDarkAppIcon(darkIcon)
    fun setLauncherIconStyle(style: LauncherIconStyle) = preferences.setLauncherIconStyle(style)
    fun setLightColorTheme(theme: LightColorTheme) = preferences.setLightColorTheme(theme)
    fun setDarkColorTheme(theme: DarkColorTheme) = preferences.setDarkColorTheme(theme)
    fun setUiFontSelection(selection: EInkFontSelection) = preferences.setUiFontSelection(selection)
    fun setUiFontScalePercent(percent: Int) = preferences.setUiFontScalePercent(percent)
    fun setReadingFontSelection(selection: EInkFontSelection) =
        appearanceCoordinator.setReadingFontSelection(uiState.value, selection)
    fun setReadingFontSelection(tabKey: HomeTabKey, selection: EInkFontSelection) =
        appearanceCoordinator.setReadingFontSelection(tabKey, selection)
    fun selectCustomFontFolder(treeUri: Uri) =
        appearanceCoordinator.selectCustomFontFolder(scope, treeUri)
    fun rescanCustomFontFolder() =
        appearanceCoordinator.rescanCustomFontFolder(scope)
    fun clearCustomFontFolder() =
        appearanceCoordinator.clearCustomFontFolder(scope)
    fun setWifiOnlyDownloads(wifiOnly: Boolean) = preferences.setWifiOnlyDownloads(wifiOnly)
    fun setPostSessionsToFeed(postToFeed: Boolean) = preferences.setPostSessionsToFeed(postToFeed)
    fun setFontFamily(family: ReaderFontFamily) = preferences.setFontFamily(family)
    fun setFontSizeSp(sizeSp: Int) = preferences.setFontSizeSp(uiState.value.activeConfigBucket, sizeSp)
    fun setLineHeightMultiplier(multiplier: Float) =
        preferences.setLineHeightMultiplier(uiState.value.activeConfigBucket, multiplier)
    fun setHorizontalMarginDp(marginDp: Int) =
        preferences.setHorizontalMarginDp(uiState.value.activeConfigBucket, marginDp)
    fun setVerticalMarginDp(marginDp: Int) =
        preferences.setVerticalMarginDp(uiState.value.activeConfigBucket, marginDp)
    fun setJustified(justified: Boolean) = preferences.setJustified(uiState.value.activeConfigBucket, justified)
    fun setDualPane(enabled: Boolean) = preferences.setDualPane(uiState.value.activeConfigBucket, enabled)
    fun setActiveBookPublisherStyles(options: PublisherStyleOptions) {
        val doc = uiState.value.activeDoc?.takeIf { it.isBook } ?: return
        preferences.setBookPublisherStyles(doc.id, options)
    }

    fun resetActiveBookPublisherStyles() {
        val doc = uiState.value.activeDoc?.takeIf { it.isBook } ?: return
        preferences.clearBookPublisherStyles(doc.id)
    }

    fun setKompaktPreviewMode(mode: KompaktPreviewMode) = preferences.setKompaktPreviewMode(mode)
    fun setCutoutOverlayMode(mode: CutoutOverlayMode) = preferences.setCutoutOverlayMode(mode)
    fun setMuditaKompaktMode(enabled: Boolean) = preferences.setMuditaKompaktMode(enabled)
    fun setMuditaDisplayMode(mode: MuditaDisplayMode) = preferences.setMuditaDisplayMode(mode)
    fun setActiveReaderMuditaDisplayMode(mode: MuditaDisplayMode) =
        appearanceCoordinator.setReaderMuditaDisplayMode(uiState.value, mode)
    fun setReaderMuditaDisplayMode(tabKey: HomeTabKey, mode: MuditaDisplayMode) =
        appearanceCoordinator.setReaderMuditaDisplayMode(tabKey, mode)

    fun setNonEInkMode(enabled: Boolean) {
        if (appearanceCoordinator.setNonEInkMode(enabled)) {
            uiState.update { cur ->
                cur.clearReaderOverlays(
                    showOverlay = cur.showOverlay,
                    showFormattingSheet = cur.showFormattingSheet,
                    confirmAction = cur.confirmAction,
                    clearSelectedLink = enabled,
                ).copy(nonEInkMode = enabled)
            }
            sessionController.notifyReaderVisibilityChanged(uiState.value)
            repaginateLastViewportIfOpen()
            reloadActiveDocumentImagesIfOpen()
            syncCoordinator.onColorModeChanged()
        }
    }
}
