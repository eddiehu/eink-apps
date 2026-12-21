package com.epod.eink.test

import com.epod.eink.preview.KompaktPreviewMode
import com.epod.eink.storage.EInkAppearancePreferences
import com.epod.eink.storage.EInkAppearanceState
import com.epod.eink.system.LauncherIconStyle
import com.epod.eink.system.MuditaDisplayMode
import com.epod.eink.ui.font.EInkFontCatalog
import com.epod.eink.ui.font.EInkFontSelection
import com.epod.eink.ui.font.EInkUiFontScale
import com.epod.eink.ui.theme.DarkColorTheme
import com.epod.eink.ui.theme.LightColorTheme
import com.epod.eink.ui.theme.NightModeSetting
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

/**
 * Shared in-memory [EInkAppearancePreferences] implementation and delegation target for tests
 * across `core-eink`, `reader`, `podcasts`, and `camera`.
 */
open class InMemoryAppearancePrefs(
    nightModeSetting: NightModeSetting = NightModeSetting.AUTO,
    darkAppIcon: Boolean = false,
    launcherIconStyle: LauncherIconStyle = if (darkAppIcon) LauncherIconStyle.BLACK else LauncherIconStyle.WHITE,
    nonEInkMode: Boolean = false,
    lightColorTheme: LightColorTheme = LightColorTheme.WHITE,
    darkColorTheme: DarkColorTheme = DarkColorTheme.BLACK,
    uiFontSelection: EInkFontSelection = EInkFontSelection(),
    uiFontScalePercent: Int = EInkUiFontScale.DEFAULT_PERCENT,
    wifiOnlyDownloads: Boolean = true,
    kompaktPreviewMode: KompaktPreviewMode = KompaktPreviewMode.OFF,
    muditaDisplayMode: MuditaDisplayMode = MuditaDisplayMode.DEFAULT,
    muditaKompaktMode: Boolean = false,
) : EInkAppearancePreferences {
    private val _nightModeSettingFlow = MutableStateFlow(nightModeSetting)
    private val _launcherIconStyleFlow = MutableStateFlow(launcherIconStyle)
    private val _darkAppIconFlow = MutableStateFlow(launcherIconStyle == LauncherIconStyle.BLACK)
    private val _nonEInkModeFlow = MutableStateFlow(nonEInkMode)
    private val _lightColorThemeFlow = MutableStateFlow(lightColorTheme)
    private val _darkColorThemeFlow = MutableStateFlow(darkColorTheme)
    private val _uiFontSelectionFlow = MutableStateFlow(uiFontSelection)
    private val _uiFontScalePercentFlow = MutableStateFlow(
        EInkUiFontScale.normalizePercent(uiFontScalePercent),
    )
    private val _wifiOnlyDownloadsFlow = MutableStateFlow(wifiOnlyDownloads)
    private val _kompaktPreviewModeFlow = MutableStateFlow(kompaktPreviewMode)
    private val _muditaDisplayModeFlow = MutableStateFlow(muditaDisplayMode)
    private val _muditaKompaktModeFlow = MutableStateFlow(muditaKompaktMode)
    private val _appearanceStateFlow = MutableStateFlow(
        EInkAppearanceState(
            nightModeSetting = _nightModeSettingFlow.value,
            darkAppIcon = _darkAppIconFlow.value,
            launcherIconStyle = _launcherIconStyleFlow.value,
            nonEInkMode = _nonEInkModeFlow.value,
            lightColorTheme = _lightColorThemeFlow.value,
            darkColorTheme = _darkColorThemeFlow.value,
            uiFontSelection = _uiFontSelectionFlow.value,
            uiFontScalePercent = _uiFontScalePercentFlow.value,
            wifiOnlyDownloads = _wifiOnlyDownloadsFlow.value,
            kompaktPreviewMode = _kompaktPreviewModeFlow.value,
            muditaDisplayMode = _muditaDisplayModeFlow.value,
            muditaKompaktMode = _muditaKompaktModeFlow.value,
        ),
    )

    override val appearanceStateFlow: StateFlow<EInkAppearanceState> = _appearanceStateFlow.asStateFlow()
    override val nightModeSettingFlow: StateFlow<NightModeSetting> = _nightModeSettingFlow.asStateFlow()
    override val darkAppIconFlow: StateFlow<Boolean> = _darkAppIconFlow.asStateFlow()
    override val launcherIconStyleFlow: StateFlow<LauncherIconStyle> = _launcherIconStyleFlow.asStateFlow()
    override val nonEInkModeFlow: StateFlow<Boolean> = _nonEInkModeFlow.asStateFlow()
    override val lightColorThemeFlow: StateFlow<LightColorTheme> = _lightColorThemeFlow.asStateFlow()
    override val darkColorThemeFlow: StateFlow<DarkColorTheme> = _darkColorThemeFlow.asStateFlow()
    override val uiFontSelectionFlow: StateFlow<EInkFontSelection> = _uiFontSelectionFlow.asStateFlow()
    override val uiFontScalePercentFlow: StateFlow<Int> = _uiFontScalePercentFlow.asStateFlow()
    override val wifiOnlyDownloadsFlow: StateFlow<Boolean> = _wifiOnlyDownloadsFlow.asStateFlow()
    override val kompaktPreviewModeFlow: StateFlow<KompaktPreviewMode> = _kompaktPreviewModeFlow.asStateFlow()
    override val muditaDisplayModeFlow: StateFlow<MuditaDisplayMode> = _muditaDisplayModeFlow.asStateFlow()
    override val muditaKompaktModeFlow: StateFlow<Boolean> = _muditaKompaktModeFlow.asStateFlow()

    override fun setNightModeSetting(setting: NightModeSetting) {
        _nightModeSettingFlow.value = setting
        _appearanceStateFlow.update { it.copy(nightModeSetting = setting) }
    }

    override fun setDarkAppIcon(darkIcon: Boolean) {
        setLauncherIconStyle(if (darkIcon) LauncherIconStyle.BLACK else LauncherIconStyle.WHITE)
    }

    override fun setLauncherIconStyle(style: LauncherIconStyle) {
        val darkIcon = style == LauncherIconStyle.BLACK
        _launcherIconStyleFlow.value = style
        _darkAppIconFlow.value = darkIcon
        _appearanceStateFlow.update {
            it.copy(launcherIconStyle = style, darkAppIcon = darkIcon)
        }
    }

    override fun setNonEInkMode(enabled: Boolean) {
        _nonEInkModeFlow.value = enabled
        _appearanceStateFlow.update { it.copy(nonEInkMode = enabled) }
    }

    override fun setLightColorTheme(theme: LightColorTheme) {
        _lightColorThemeFlow.value = theme
        _appearanceStateFlow.update { it.copy(lightColorTheme = theme) }
    }

    override fun setDarkColorTheme(theme: DarkColorTheme) {
        _darkColorThemeFlow.value = theme
        _appearanceStateFlow.update { it.copy(darkColorTheme = theme) }
    }

    override fun setUiFontSelection(selection: EInkFontSelection) {
        val normalized = selection.normalized(EInkFontCatalog.DEFAULT_UI_FONT_ID)
        _uiFontSelectionFlow.value = normalized
        _appearanceStateFlow.update { it.copy(uiFontSelection = normalized) }
    }

    override fun setUiFontScalePercent(percent: Int) {
        val normalized = EInkUiFontScale.normalizePercent(percent)
        _uiFontScalePercentFlow.value = normalized
        _appearanceStateFlow.update { it.copy(uiFontScalePercent = normalized) }
    }

    override fun setWifiOnlyDownloads(wifiOnly: Boolean) {
        _wifiOnlyDownloadsFlow.value = wifiOnly
        _appearanceStateFlow.update { it.copy(wifiOnlyDownloads = wifiOnly) }
    }

    override fun setKompaktPreviewMode(mode: KompaktPreviewMode) {
        _kompaktPreviewModeFlow.value = mode
        _appearanceStateFlow.update { it.copy(kompaktPreviewMode = mode) }
    }

    override fun setMuditaDisplayMode(mode: MuditaDisplayMode) {
        _muditaDisplayModeFlow.value = mode
        _appearanceStateFlow.update { it.copy(muditaDisplayMode = mode) }
    }

    override fun setMuditaKompaktMode(enabled: Boolean) {
        _muditaKompaktModeFlow.value = enabled
        _appearanceStateFlow.update { it.copy(muditaKompaktMode = enabled) }
    }
}
