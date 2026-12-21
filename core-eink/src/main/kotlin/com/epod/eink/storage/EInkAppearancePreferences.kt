package com.epod.eink.storage

import android.content.SharedPreferences
import com.epod.eink.preview.KompaktPreviewMode
import com.epod.eink.system.LauncherIconStyle
import com.epod.eink.system.MuditaDisplayMode
import com.epod.eink.system.isMuditaKompaktDevice
import com.epod.eink.ui.font.EInkFontCatalog
import com.epod.eink.ui.font.EInkFontSelection
import com.epod.eink.ui.font.EInkUiFontScale
import com.epod.eink.ui.font.readUiFontFromPrefs
import com.epod.eink.ui.font.readUiFontScalePercentFromPrefs
import com.epod.eink.ui.font.writeUiFontScalePercentToPrefs
import com.epod.eink.ui.font.writeUiFontToPrefs
import com.epod.eink.ui.theme.DarkColorTheme
import com.epod.eink.ui.theme.LightColorTheme
import com.epod.eink.ui.theme.NightModeSetting
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

/**
 * Immutable snapshot of all shared ePod appearance, display, font, and download-network preferences.
 */
data class EInkAppearanceState(
    val nightModeSetting: NightModeSetting = NightModeSetting.AUTO,
    val darkAppIcon: Boolean = false,
    val launcherIconStyle: LauncherIconStyle = LauncherIconStyle.WHITE,
    val nonEInkMode: Boolean = false,
    val lightColorTheme: LightColorTheme = LightColorTheme.WHITE,
    val darkColorTheme: DarkColorTheme = DarkColorTheme.BLACK,
    val uiFontSelection: EInkFontSelection = EInkFontSelection(),
    val uiFontScalePercent: Int = EInkUiFontScale.DEFAULT_PERCENT,
    val wifiOnlyDownloads: Boolean = true,
    val kompaktPreviewMode: KompaktPreviewMode = KompaktPreviewMode.OFF,
    val muditaDisplayMode: MuditaDisplayMode = MuditaDisplayMode.DEFAULT,
    val muditaKompaktMode: Boolean = false,
)

/**
 * Shared appearance, display, launcher icon, font, and download-network preferences
 * common to all ePod Android apps.
 */
interface EInkAppearancePreferences {
    val appearanceStateFlow: StateFlow<EInkAppearanceState>
    val nightModeSettingFlow: StateFlow<NightModeSetting>
    val darkAppIconFlow: StateFlow<Boolean>
    val launcherIconStyleFlow: StateFlow<LauncherIconStyle>
    val nonEInkModeFlow: StateFlow<Boolean>
    val lightColorThemeFlow: StateFlow<LightColorTheme>
    val darkColorThemeFlow: StateFlow<DarkColorTheme>
    val uiFontSelectionFlow: StateFlow<EInkFontSelection>
    val uiFontScalePercentFlow: StateFlow<Int>
    val wifiOnlyDownloadsFlow: StateFlow<Boolean>
    val kompaktPreviewModeFlow: StateFlow<KompaktPreviewMode>
    val muditaDisplayModeFlow: StateFlow<MuditaDisplayMode>
        get() = MutableStateFlow(MuditaDisplayMode.DEFAULT)
    val muditaKompaktModeFlow: StateFlow<Boolean>
        get() = MutableStateFlow(false)

    fun setNightModeSetting(setting: NightModeSetting)
    fun setDarkAppIcon(darkIcon: Boolean)
    fun setLauncherIconStyle(style: LauncherIconStyle)
    fun setNonEInkMode(enabled: Boolean)
    fun setLightColorTheme(theme: LightColorTheme)
    fun setDarkColorTheme(theme: DarkColorTheme)
    fun setUiFontSelection(selection: EInkFontSelection)
    fun setUiFontScalePercent(percent: Int)
    fun setWifiOnlyDownloads(wifiOnly: Boolean)
    fun setKompaktPreviewMode(mode: KompaktPreviewMode)
    fun setMuditaDisplayMode(mode: MuditaDisplayMode) {}
    fun setMuditaKompaktMode(enabled: Boolean) {}
}

class SharedPrefsEInkAppearancePreferences(
    private val prefs: SharedPreferences,
    private val onApplyLauncherIconStyle: (LauncherIconStyle) -> Unit = {},
    private val defaultMuditaKompaktMode: Boolean = isMuditaKompaktDevice(),
) : EInkAppearancePreferences {
    private val _nightModeSettingFlow = MutableStateFlow(NightModeSetting.readFromPrefs(prefs))
    private val _launcherIconStyleFlow = MutableStateFlow(LauncherIconStyle.readFromPrefs(prefs))
    private val _darkAppIconFlow = MutableStateFlow(_launcherIconStyleFlow.value == LauncherIconStyle.BLACK)
    private val _nonEInkModeFlow = MutableStateFlow(prefs.getBoolean(KEY_NON_EINK_MODE, false))
    private val _lightColorThemeFlow = MutableStateFlow(LightColorTheme.readFromPrefs(prefs))
    private val _darkColorThemeFlow = MutableStateFlow(DarkColorTheme.readFromPrefs(prefs))
    private val _uiFontSelectionFlow = MutableStateFlow(readUiFontFromPrefs(prefs))
    private val _uiFontScalePercentFlow = MutableStateFlow(readUiFontScalePercentFromPrefs(prefs))
    private val _wifiOnlyDownloadsFlow = MutableStateFlow(prefs.getBoolean(KEY_WIFI_ONLY, true))
    private val _kompaktPreviewModeFlow = MutableStateFlow(
        KompaktPreviewMode.fromStorageKey(prefs.getString(KEY_KOMPAKT_PREVIEW_MODE, null)),
    )
    private val _muditaDisplayModeFlow = MutableStateFlow(MuditaDisplayMode.readFromPrefs(prefs))
    private val _muditaKompaktModeFlow = MutableStateFlow(
        if (prefs.contains(KEY_MUDITA_KOMPAKT_MODE)) {
            prefs.getBoolean(KEY_MUDITA_KOMPAKT_MODE, defaultMuditaKompaktMode)
        } else {
            defaultMuditaKompaktMode
        },
    )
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
        NightModeSetting.writeToPrefs(prefs, setting)
        _nightModeSettingFlow.value = setting
        _appearanceStateFlow.update { it.copy(nightModeSetting = setting) }
    }

    override fun setDarkAppIcon(darkIcon: Boolean) {
        setLauncherIconStyle(if (darkIcon) LauncherIconStyle.BLACK else LauncherIconStyle.WHITE)
    }

    override fun setLauncherIconStyle(style: LauncherIconStyle) {
        val darkIcon = style == LauncherIconStyle.BLACK
        LauncherIconStyle.writeToPrefs(prefs, style)
        _launcherIconStyleFlow.value = style
        _darkAppIconFlow.value = darkIcon
        _appearanceStateFlow.update {
            it.copy(launcherIconStyle = style, darkAppIcon = darkIcon)
        }
        onApplyLauncherIconStyle(style)
    }

    override fun setNonEInkMode(enabled: Boolean) {
        prefs.edit().putBoolean(KEY_NON_EINK_MODE, enabled).apply()
        _nonEInkModeFlow.value = enabled
        _appearanceStateFlow.update { it.copy(nonEInkMode = enabled) }
    }

    override fun setLightColorTheme(theme: LightColorTheme) {
        LightColorTheme.writeToPrefs(prefs, theme)
        _lightColorThemeFlow.value = theme
        _appearanceStateFlow.update { it.copy(lightColorTheme = theme) }
    }

    override fun setDarkColorTheme(theme: DarkColorTheme) {
        DarkColorTheme.writeToPrefs(prefs, theme)
        _darkColorThemeFlow.value = theme
        _appearanceStateFlow.update { it.copy(darkColorTheme = theme) }
    }

    override fun setUiFontSelection(selection: EInkFontSelection) {
        val normalized = selection.normalized(EInkFontCatalog.DEFAULT_UI_FONT_ID)
        writeUiFontToPrefs(prefs, normalized)
        _uiFontSelectionFlow.value = normalized
        _appearanceStateFlow.update { it.copy(uiFontSelection = normalized) }
    }

    override fun setUiFontScalePercent(percent: Int) {
        val normalized = EInkUiFontScale.normalizePercent(percent)
        writeUiFontScalePercentToPrefs(prefs, normalized)
        _uiFontScalePercentFlow.value = normalized
        _appearanceStateFlow.update { it.copy(uiFontScalePercent = normalized) }
    }

    override fun setWifiOnlyDownloads(wifiOnly: Boolean) {
        prefs.edit().putBoolean(KEY_WIFI_ONLY, wifiOnly).apply()
        _wifiOnlyDownloadsFlow.value = wifiOnly
        _appearanceStateFlow.update { it.copy(wifiOnlyDownloads = wifiOnly) }
    }

    override fun setKompaktPreviewMode(mode: KompaktPreviewMode) {
        prefs.edit().putString(KEY_KOMPAKT_PREVIEW_MODE, mode.name).apply()
        _kompaktPreviewModeFlow.value = mode
        _appearanceStateFlow.update { it.copy(kompaktPreviewMode = mode) }
    }

    override fun setMuditaDisplayMode(mode: MuditaDisplayMode) {
        MuditaDisplayMode.writeToPrefs(prefs, mode)
        _muditaDisplayModeFlow.value = mode
        _appearanceStateFlow.update { it.copy(muditaDisplayMode = mode) }
    }

    override fun setMuditaKompaktMode(enabled: Boolean) {
        prefs.edit().putBoolean(KEY_MUDITA_KOMPAKT_MODE, enabled).apply()
        _muditaKompaktModeFlow.value = enabled
        _appearanceStateFlow.update { it.copy(muditaKompaktMode = enabled) }
    }

    companion object {
        const val KEY_NON_EINK_MODE = "non_eink_mode"
        const val KEY_WIFI_ONLY = "wifi_only_downloads"
        const val KEY_KOMPAKT_PREVIEW_MODE = "kompakt_preview_mode"
        const val KEY_MUDITA_KOMPAKT_MODE = "mudita_kompakt_mode"
    }
}

/**
 * Lightweight pre-warmed appearance snapshot holder for [com.epod.eink.ui.theme.EInkBootstrapSplash]
 * and early Mudita display mode setup before full app containers finish IO prewarming.
 */
class EInkBootstrapAppearance {
    private val _nightModeFlow = MutableStateFlow(NightModeSetting.AUTO)
    val nightModeFlow: StateFlow<NightModeSetting> = _nightModeFlow.asStateFlow()

    private val _nonEInkModeFlow = MutableStateFlow(false)
    val nonEInkModeFlow: StateFlow<Boolean> = _nonEInkModeFlow.asStateFlow()

    private val _muditaDisplayModeFlow = MutableStateFlow(MuditaDisplayMode.DEFAULT)
    val muditaDisplayModeFlow: StateFlow<MuditaDisplayMode> = _muditaDisplayModeFlow.asStateFlow()

    private val _muditaKompaktModeFlow = MutableStateFlow(isMuditaKompaktDevice())
    val muditaKompaktModeFlow: StateFlow<Boolean> = _muditaKompaktModeFlow.asStateFlow()

    private val _lightColorThemeFlow = MutableStateFlow(LightColorTheme.WHITE)
    val lightColorThemeFlow: StateFlow<LightColorTheme> = _lightColorThemeFlow.asStateFlow()

    private val _darkColorThemeFlow = MutableStateFlow(DarkColorTheme.BLACK)
    val darkColorThemeFlow: StateFlow<DarkColorTheme> = _darkColorThemeFlow.asStateFlow()

    fun syncFrom(prefs: EInkAppearancePreferences) {
        _nightModeFlow.value = prefs.nightModeSettingFlow.value
        _nonEInkModeFlow.value = prefs.nonEInkModeFlow.value
        _muditaDisplayModeFlow.value = prefs.muditaDisplayModeFlow.value
        _muditaKompaktModeFlow.value = prefs.muditaKompaktModeFlow.value
        _lightColorThemeFlow.value = prefs.lightColorThemeFlow.value
        _darkColorThemeFlow.value = prefs.darkColorThemeFlow.value
    }
}
