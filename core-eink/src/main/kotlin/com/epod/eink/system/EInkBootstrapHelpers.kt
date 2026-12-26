package com.epod.eink.system

import android.content.Context
import com.epod.eink.storage.EInkAppearancePreferences
import com.epod.eink.storage.EInkBootstrapAppearance
import com.epod.eink.ui.font.CustomFontStore
import com.epod.eink.ui.font.EInkFontCatalog
import com.epod.eink.ui.font.EInkFontWeight
import com.epod.eink.ui.font.prewarmComposeFontFamily
import com.epod.eink.ui.theme.DarkColorTheme
import com.epod.eink.ui.theme.LightColorTheme
import com.epod.eink.ui.theme.NightModeSetting
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Shared container holder exposing pre-warmed bootstrap appearance flows and [isCoreReadyFlow]
 * without serializing each app's concurrent IO warmup jobs.
 */
class EInkBootstrapAppearanceHolder {
    private val bootstrapAppearance = EInkBootstrapAppearance()
    private val _isCoreReadyFlow = MutableStateFlow(false)
    val isCoreReadyFlow: StateFlow<Boolean> = _isCoreReadyFlow.asStateFlow()

    val bootstrapNightModeFlow: StateFlow<NightModeSetting> = bootstrapAppearance.nightModeFlow
    val bootstrapNonEInkModeFlow: StateFlow<Boolean> = bootstrapAppearance.nonEInkModeFlow
    val bootstrapMuditaDisplayModeFlow: StateFlow<MuditaDisplayMode> =
        bootstrapAppearance.muditaDisplayModeFlow
    val bootstrapMuditaKompaktModeFlow: StateFlow<Boolean> =
        bootstrapAppearance.muditaKompaktModeFlow
    val bootstrapLightColorThemeFlow: StateFlow<LightColorTheme> =
        bootstrapAppearance.lightColorThemeFlow
    val bootstrapDarkColorThemeFlow: StateFlow<DarkColorTheme> =
        bootstrapAppearance.darkColorThemeFlow

    fun syncFrom(prefs: EInkAppearancePreferences) {
        bootstrapAppearance.syncFrom(prefs)
    }

    fun markCoreReady() {
        _isCoreReadyFlow.value = true
    }
}

/**
 * Synchronizes [bootstrap], reconciles launcher icon aliases on startup, awaits any concurrent
 * [beforeUiFontPrewarm] and [fontsWarm] jobs, and pre-warms the selected UI font family off Main.
 */
suspend fun syncBootstrapAndPrewarmUiFont(
    bootstrap: EInkBootstrapAppearanceHolder,
    prefs: EInkAppearancePreferences,
    customFontStore: CustomFontStore,
    appContext: Context,
    fontsWarm: Job? = null,
    beforeUiFontPrewarm: (suspend () -> Unit)? = null,
) {
    bootstrap.syncFrom(prefs)
    LauncherIconManager.reconcileOnStartup(appContext, prefs.launcherIconStyleFlow.value)
    beforeUiFontPrewarm?.invoke()
    fontsWarm?.join()
    val uiSel = prefs.uiFontSelectionFlow.value
    val uiFamily = EInkFontCatalog.resolveSelectableOrFallback(
        fontId = uiSel.fontId,
        userFonts = customFontStore.state.value.userFonts,
        fallbackId = EInkFontCatalog.DEFAULT_UI_FONT_ID,
    )
    prewarmComposeFontFamily(
        family = uiFamily,
        preferredWeight = EInkFontWeight.REGULAR,
        context = appContext,
        preferredWidthPercent = uiSel.widthPercent,
    )
}
