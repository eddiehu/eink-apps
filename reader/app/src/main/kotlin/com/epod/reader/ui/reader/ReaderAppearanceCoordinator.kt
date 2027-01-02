package com.epod.reader.ui.reader

import android.net.Uri
import com.epod.eink.preview.KompaktPreviewMode
import com.epod.eink.system.CutoutOverlayMode
import com.epod.eink.system.LauncherIconStyle
import com.epod.eink.system.MuditaDisplayMode
import com.epod.eink.ui.font.CustomFontState
import com.epod.eink.ui.font.CustomFontStore
import com.epod.eink.ui.font.EInkFontCatalog
import com.epod.eink.ui.font.EInkFontFamily
import com.epod.eink.ui.font.EInkFontSelection
import com.epod.eink.ui.font.EInkUiFontScale
import com.epod.eink.ui.theme.DarkColorTheme
import com.epod.eink.ui.theme.LightColorTheme
import com.epod.eink.ui.theme.NightModeSetting
import com.epod.reader.data.prefs.AppPreferences
import com.epod.reader.data.prefs.HomeTabKey
import com.epod.reader.data.db.ReaderDocumentEntity
import com.epod.reader.data.prefs.ReadingPaceTracker
import com.epod.reader.engine.model.DisplayConfigBucket
import com.epod.reader.engine.model.PublisherStyleOptions
import com.epod.reader.engine.model.ReaderFontFamily
import com.epod.reader.engine.model.ReaderFooterMetricMode
import com.epod.reader.engine.model.ReaderFormatting
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch
import com.epod.reader.ui.ReaderViewModel
import com.epod.reader.ui.home.toPreferenceKey
import com.epod.reader.ui.state.HomeTab
import com.epod.reader.ui.state.ReaderUiState
import com.epod.reader.ui.state.footerItemType

/**
 * Coordinates reader/UI appearance preferences, per-tab reading typography, custom font store
 * updates, and display-mode resolution for [ReaderViewModel].
 */
internal class ReaderAppearanceCoordinator(
    private val preferences: AppPreferences,
    private val customFontStore: CustomFontStore? = null,
) {
    fun currentCustomFontState(): CustomFontState =
        customFontStore?.state?.value ?: CustomFontState()

    fun observePreferences(
        scope: CoroutineScope,
        updateState: ((ReaderUiState) -> ReaderUiState) -> Unit,
        onFormattingChanged: () -> Unit,
    ) {
        scope.launch {
            combine(
                preferences.nightModeSettingFlow,
                preferences.wifiOnlyDownloadsFlow,
                preferences.postSessionsToFeedFlow,
                preferences.kompaktPreviewModeFlow,
                preferences.formattingByBucketFlow,
            ) { nightSetting, wifi, postFeed, preview, formattingByBucket ->
                PrefSnapshot(nightSetting, wifi, postFeed, preview, formattingByBucket)
            }.collect { prefs ->
                var formattingChanged = false
                updateState { cur ->
                    val bucketFmt = prefs.formattingByBucket[cur.activeConfigBucket]
                        ?: preferences.formattingFor(cur.activeConfigBucket)
                    val resolvedFormatting = resolveFormatting(
                        bucketFormatting = bucketFmt,
                        tabKey = resolveTabKey(cur.activeDoc, cur.selectedTab),
                        readingFonts = preferences.readingFontSelectionsFlow.value,
                        customFontGeneration = cur.customFontGeneration,
                        userFonts = cur.userFonts,
                        docId = cur.activeDoc?.id,
                        isBook = cur.activeDoc?.isBook == true,
                    )
                    formattingChanged = resolvedFormatting != cur.formatting
                    cur.copy(
                        nightModeSetting = prefs.nightModeSetting,
                        wifiOnlyDownloads = prefs.wifiOnlyDownloads,
                        postSessionsToFeed = prefs.postSessionsToFeed,
                        kompaktPreviewMode = prefs.kompaktPreviewMode,
                        formatting = resolvedFormatting,
                    )
                }
                if (formattingChanged) {
                    onFormattingChanged()
                }
            }
        }
        scope.launch {
            combine(
                preferences.defaultBookPublisherStylesFlow,
                preferences.bookPublisherStyleOverridesFlow,
            ) { defaultStyles, overrides ->
                defaultStyles to overrides
            }.collect { (defaultStyles, overrides) ->
                var formattingChanged = false
                updateState { cur ->
                    val resolved = applyResolvedReaderModes(
                        state = cur,
                        defaultPublisherStyles = defaultStyles,
                        bookStyleOverrides = overrides,
                    )
                    formattingChanged = resolved.formatting != cur.formatting
                    resolved
                }
                if (formattingChanged) {
                    onFormattingChanged()
                }
            }
        }
        scope.launch {
            combine(
                preferences.darkAppIconFlow,
                preferences.footerMetricModesFlow,
                preferences.readerPaginationEnabledFlow,
                preferences.readingCharsPerMinuteByTabFlow,
                preferences.nonEInkModeFlow,
            ) { darkIcon, footerModes, paginationModes, cpmByTab, nonEInkMode ->
                SecondaryPrefSnapshot(darkIcon, footerModes, paginationModes, cpmByTab, nonEInkMode)
            }.collect { prefs ->
                var needsRelayout = false
                updateState { cur ->
                    val prevPaginated = cur.isEffectiveReaderPaginated
                    val resolved = applyResolvedReaderModes(
                        state = cur.copy(
                            darkAppIcon = prefs.darkAppIcon,
                            nonEInkMode = prefs.nonEInkMode,
                        ),
                        footerModes = prefs.footerMetricModes,
                        paginationModes = prefs.readerPaginationModes,
                        readingRates = prefs.readingCharsPerMinuteByTab,
                    )
                    if (resolved.isEffectiveReaderPaginated != prevPaginated ||
                        resolved.formatting != cur.formatting
                    ) {
                        needsRelayout = true
                    }
                    resolved
                }
                if (needsRelayout) {
                    onFormattingChanged()
                }
            }
        }
        scope.launch {
            combine(
                preferences.lightColorThemeFlow,
                preferences.darkColorThemeFlow,
                preferences.launcherIconStyleFlow,
                preferences.cutoutOverlayModeFlow,
            ) { lightTheme, darkTheme, iconStyle, cutoutOverlayMode ->
                ThemeAndCutoutSnapshot(lightTheme, darkTheme, iconStyle, cutoutOverlayMode)
            }.collect { snap ->
                updateState { cur ->
                    cur.copy(
                        lightColorTheme = snap.lightTheme,
                        darkColorTheme = snap.darkTheme,
                        launcherIconStyle = snap.iconStyle,
                        darkAppIcon = snap.iconStyle == LauncherIconStyle.BLACK,
                        cutoutOverlayMode = snap.cutoutOverlayMode,
                    )
                }
            }
        }
        scope.launch {
            combine(
                preferences.muditaDisplayModeFlow,
                preferences.readerMuditaDisplayModesFlow,
                preferences.compactBookFooterShowClockFlow,
                preferences.muditaKompaktModeFlow,
            ) { appDisplayMode, readerDisplayModes, compactBookFooterShowClock, muditaKompaktMode ->
                MuditaAndFooterSnapshot(
                    appDisplayMode = appDisplayMode,
                    readerDisplayModes = readerDisplayModes,
                    compactBookFooterShowClock = compactBookFooterShowClock,
                    muditaKompaktMode = muditaKompaktMode,
                )
            }.collect { snap ->
                updateState { cur ->
                    val tabKey = resolveTabKey(cur.activeDoc, cur.selectedTab)
                    cur.copy(
                        muditaDisplayMode = snap.appDisplayMode,
                        readerMuditaDisplayModes = snap.readerDisplayModes,
                        activeReaderMuditaDisplayMode = snap.readerDisplayModes[tabKey]
                            ?: MuditaDisplayMode.READER_DEFAULT,
                        compactBookFooterShowClock = snap.compactBookFooterShowClock,
                        muditaKompaktMode = snap.muditaKompaktMode,
                    )
                }
            }
        }
        val fontStateFlow: StateFlow<CustomFontState> =
            customFontStore?.state ?: MutableStateFlow(currentCustomFontState())
        scope.launch {
            combine(
                preferences.uiFontSelectionFlow,
                preferences.uiFontScalePercentFlow,
                preferences.readingFontSelectionsFlow,
                fontStateFlow,
            ) { uiFont, uiFontScalePercent, readingFonts, customFontState ->
                FontPrefSnapshot(uiFont, uiFontScalePercent, readingFonts, customFontState)
            }.collect { snap ->
                var formattingChanged = false
                updateState { cur ->
                    val resolved = applyResolvedReaderModes(
                        state = cur.copy(
                            uiFontSelection = snap.uiFont,
                            uiFontScalePercent = snap.uiFontScalePercent,
                            userFonts = snap.customFontState.userFonts,
                            customFontGeneration = snap.customFontState.generation,
                            customFontFolderName = snap.customFontState.folderName,
                            isScanningCustomFonts = snap.customFontState.isScanning,
                        ),
                        readingFonts = snap.readingFonts,
                        customFontGeneration = snap.customFontState.generation,
                        userFonts = snap.customFontState.userFonts,
                    )
                    formattingChanged = resolved.formatting != cur.formatting
                    resolved
                }
                if (formattingChanged) {
                    onFormattingChanged()
                }
            }
        }
    }

    fun resolveTabKey(activeDoc: ReaderDocumentEntity?, selectedTab: HomeTab): HomeTabKey =
        activeDoc?.footerItemType() ?: selectedTab.toPreferenceKey()

    fun applyResolvedReaderModes(
        state: ReaderUiState,
        footerModes: Map<HomeTabKey, ReaderFooterMetricMode> = preferences.footerMetricModesFlow.value,
        paginationModes: Map<HomeTabKey, Boolean> = preferences.readerPaginationEnabledFlow.value,
        readingRates: Map<HomeTabKey, Float> = preferences.readingCharsPerMinuteByTabFlow.value,
        readingFonts: Map<HomeTabKey, EInkFontSelection> = preferences.readingFontSelectionsFlow.value,
        customFontGeneration: Long = state.customFontGeneration,
        userFonts: List<EInkFontFamily> = state.userFonts,
        defaultPublisherStyles: PublisherStyleOptions = preferences.defaultBookPublisherStylesFlow.value,
        bookStyleOverrides: Map<String, PublisherStyleOptions> = preferences.bookPublisherStyleOverridesFlow.value,
        readerDisplayModes: Map<HomeTabKey, MuditaDisplayMode> = preferences.readerMuditaDisplayModesFlow.value,
    ): ReaderUiState {
        val tabKey = resolveTabKey(state.activeDoc, state.selectedTab)
        val bucketFmt = preferences.formattingByBucketFlow.value[state.activeConfigBucket]
            ?: preferences.formattingFor(state.activeConfigBucket)
        val activeSelection = readingFonts[tabKey]
            ?: EInkFontSelection(EInkFontCatalog.DEFAULT_READING_FONT_ID)
        val docId = state.activeDoc?.id
        val isBook = state.activeDoc?.isBook == true
        val hasOverride = isBook && docId != null && docId in bookStyleOverrides
        return state.copy(
            activeReadingTabKey = tabKey,
            activeReadingFontSelection = activeSelection,
            readerMuditaDisplayModes = readerDisplayModes,
            activeReaderMuditaDisplayMode = readerDisplayModes[tabKey]
                ?: MuditaDisplayMode.READER_DEFAULT,
            formatting = resolveFormatting(
                bucketFormatting = bucketFmt,
                tabKey = tabKey,
                readingFonts = readingFonts,
                customFontGeneration = customFontGeneration,
                userFonts = userFonts,
                docId = docId,
                isBook = isBook,
                defaultPublisherStyles = defaultPublisherStyles,
                bookStyleOverrides = bookStyleOverrides,
            ),
            hasActiveBookStyleOverride = hasOverride,
            footerMetricMode = resolveFooterMetricMode(
                activeDoc = state.activeDoc,
                selectedTab = state.selectedTab,
                modes = footerModes,
            ),
            compactBookFooterShowClock = preferences.compactBookFooterShowClockFlow.value,
            readerPaginationEnabled = resolveReaderPaginationEnabled(
                activeDoc = state.activeDoc,
                selectedTab = state.selectedTab,
                modes = paginationModes,
            ),
            readingCharsPerMinuteByTab = readingRates,
            readingCharsPerMinute = resolveReadingCharsPerMinute(
                activeDoc = state.activeDoc,
                selectedTab = state.selectedTab,
                rates = readingRates,
            ),
        )
    }

    fun resolveFormatting(
        bucketFormatting: ReaderFormatting,
        tabKey: HomeTabKey,
        readingFonts: Map<HomeTabKey, EInkFontSelection>,
        customFontGeneration: Long,
        userFonts: List<EInkFontFamily>,
        docId: String? = null,
        isBook: Boolean = false,
        defaultPublisherStyles: PublisherStyleOptions = preferences.defaultBookPublisherStylesFlow.value,
        bookStyleOverrides: Map<String, PublisherStyleOptions> = preferences.bookPublisherStyleOverridesFlow.value,
    ): ReaderFormatting {
        val selection = readingFonts[tabKey]
            ?: EInkFontSelection(EInkFontCatalog.DEFAULT_READING_FONT_ID)
        val resolved = EInkFontCatalog.resolveSelectableOrFallback(
            fontId = selection.fontId,
            userFonts = userFonts,
            fallbackId = EInkFontCatalog.DEFAULT_READING_FONT_ID,
        )
        val resolvedPublisherStyles = if (!isBook || docId.isNullOrBlank()) {
            PublisherStyleOptions.ALL_OFF
        } else {
            bookStyleOverrides[docId] ?: defaultPublisherStyles
        }
        return bucketFormatting.copy(
            fontFamily = ReaderFontFamily.fromCategory(resolved.category),
            fontId = resolved.id,
            fontWeight = resolved.effectiveWeight(selection.weight),
            fontWidthPercent = resolved.effectiveWidthPercent(selection.widthPercent),
            customFontGeneration = customFontGeneration,
            publisherStyles = resolvedPublisherStyles,
        )
    }

    fun resolveFooterMetricMode(
        activeDoc: ReaderDocumentEntity?,
        selectedTab: HomeTab,
        modes: Map<HomeTabKey, ReaderFooterMetricMode>,
    ): ReaderFooterMetricMode {
        val itemType = resolveTabKey(activeDoc, selectedTab)
        return (modes[itemType] ?: ReaderFooterMetricMode.PAGES_LEFT_IN_BOOK)
            .normalized(isBook = itemType == HomeTabKey.BOOKS)
    }

    fun resolveReaderPaginationEnabled(
        activeDoc: ReaderDocumentEntity?,
        selectedTab: HomeTab,
        modes: Map<HomeTabKey, Boolean>,
    ): Boolean {
        val itemType = resolveTabKey(activeDoc, selectedTab)
        return modes[itemType] ?: false
    }

    fun resolveReadingCharsPerMinute(
        activeDoc: ReaderDocumentEntity?,
        selectedTab: HomeTab,
        rates: Map<HomeTabKey, Float>,
    ): Float {
        val paceBucket = resolveTabKey(activeDoc, selectedTab).readingPaceBucket()
        return rates[paceBucket] ?: ReadingPaceTracker.DEFAULT_CHARS_PER_MINUTE
    }

    fun cycleFooterMetricMode(state: ReaderUiState) {
        val itemType = resolveTabKey(state.activeDoc, state.selectedTab)
        val next = state.footerMetricMode.next(
            isBook = itemType == HomeTabKey.BOOKS,
            isPaginated = state.isEffectiveReaderPaginated,
        )
        preferences.setFooterMetricMode(itemType, next)
    }

    fun toggleCompactBookFooterShowClock(state: ReaderUiState) {
        preferences.setCompactBookFooterShowClock(!state.compactBookFooterShowClock)
    }

    fun setReaderPaginationEnabled(state: ReaderUiState, enabled: Boolean) {
        val itemType = resolveTabKey(state.activeDoc, state.selectedTab)
        preferences.setReaderPaginationEnabled(itemType, enabled)
    }

    fun setReadingFontSelection(state: ReaderUiState, selection: EInkFontSelection) {
        val tabKey = resolveTabKey(state.activeDoc, state.selectedTab)
        preferences.setReadingFontSelection(tabKey, selection)
    }

    fun setReadingFontSelection(tabKey: HomeTabKey, selection: EInkFontSelection) {
        preferences.setReadingFontSelection(tabKey, selection)
    }

    fun setReaderMuditaDisplayMode(state: ReaderUiState, mode: MuditaDisplayMode) {
        val tabKey = resolveTabKey(state.activeDoc, state.selectedTab)
        preferences.setReaderMuditaDisplayMode(tabKey, mode)
    }

    fun setReaderMuditaDisplayMode(tabKey: HomeTabKey, mode: MuditaDisplayMode) {
        preferences.setReaderMuditaDisplayMode(tabKey, mode)
    }

    fun selectCustomFontFolder(scope: CoroutineScope, treeUri: Uri) {
        val store = customFontStore ?: return
        scope.launch { store.selectFolder(treeUri) }
    }

    fun rescanCustomFontFolder(scope: CoroutineScope) {
        val store = customFontStore ?: return
        scope.launch { store.rescanFolder() }
    }

    fun clearCustomFontFolder(scope: CoroutineScope) {
        val store = customFontStore ?: return
        scope.launch { store.clearFolder() }
    }

    fun setNonEInkMode(enabled: Boolean): Boolean {
        val prev = preferences.nonEInkModeFlow.value
        preferences.setNonEInkMode(enabled)
        return prev != enabled
    }

    private data class PrefSnapshot(
        val nightModeSetting: NightModeSetting,
        val wifiOnlyDownloads: Boolean,
        val postSessionsToFeed: Boolean,
        val kompaktPreviewMode: KompaktPreviewMode,
        val formattingByBucket: Map<DisplayConfigBucket, ReaderFormatting>,
    )

    private data class SecondaryPrefSnapshot(
        val darkAppIcon: Boolean,
        val footerMetricModes: Map<HomeTabKey, ReaderFooterMetricMode>,
        val readerPaginationModes: Map<HomeTabKey, Boolean>,
        val readingCharsPerMinuteByTab: Map<HomeTabKey, Float>,
        val nonEInkMode: Boolean,
    )

    private data class ThemeAndCutoutSnapshot(
        val lightTheme: LightColorTheme,
        val darkTheme: DarkColorTheme,
        val iconStyle: LauncherIconStyle,
        val cutoutOverlayMode: CutoutOverlayMode,
    )

    private data class FontPrefSnapshot(
        val uiFont: EInkFontSelection,
        val uiFontScalePercent: Int,
        val readingFonts: Map<HomeTabKey, EInkFontSelection>,
        val customFontState: CustomFontState,
    )

    private data class MuditaAndFooterSnapshot(
        val appDisplayMode: MuditaDisplayMode,
        val readerDisplayModes: Map<HomeTabKey, MuditaDisplayMode>,
        val compactBookFooterShowClock: Boolean,
        val muditaKompaktMode: Boolean,
    )
}
