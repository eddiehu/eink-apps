package com.epod.reader.ui.screens

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.RectangleShape
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.epod.eink.system.MuditaDisplayMode
import com.epod.eink.ui.components.EInkActivePicker
import com.epod.eink.ui.components.EInkBackButton
import com.epod.eink.ui.components.EInkButton
import com.epod.eink.ui.components.EInkCompactFontPickerSheet
import com.epod.eink.ui.components.EInkDivider
import com.epod.eink.ui.components.EInkIconSegmentedOption
import com.epod.eink.ui.components.EInkIconSegmentedToggle
import com.epod.eink.ui.components.EInkPickerItem
import com.epod.eink.ui.components.EInkSelectButton
import com.epod.eink.ui.components.EInkSheetHandle
import com.epod.eink.ui.components.EInkSwitch
import com.epod.eink.ui.components.EInkSwitchSettingRow
import com.epod.eink.ui.components.LocalEInkPickerState
import com.epod.eink.ui.components.LocalEInkRouteActive
import com.epod.eink.ui.components.formatReaderFontTitle
import com.epod.eink.ui.components.rememberResponsiveUiSpacing
import com.epod.eink.ui.font.EInkFontCatalog
import com.epod.eink.ui.font.EInkFontFamily
import com.epod.eink.ui.font.EInkFontSelection
import com.epod.eink.ui.font.formatFontSelectionSummary
import com.epod.eink.ui.font.rememberResolvedComposeFontFamily
import com.epod.eink.ui.theme.EInkTheme
import com.epod.eink.ui.theme.EInkTypography
import com.epod.eink.ui.theme.NightModeSetting
import com.epod.reader.engine.model.PublisherStyleOptions
import com.epod.reader.engine.model.ReaderFormatting
import com.epod.reader.ui.components.AlignJustifyGlyph
import com.epod.reader.ui.components.AlignLeftGlyph
import com.epod.reader.ui.components.DualColumnGlyph
import com.epod.reader.ui.components.SingleColumnGlyph
import com.epod.reader.ui.components.ThemeAutoGlyph
import com.epod.reader.ui.components.ThemeDaySunGlyph
import com.epod.reader.ui.components.ThemeNightMoonGlyph

internal const val FORMATTING_CONTROL_MAX_WIDTH_DP = 120f
internal const val FORMATTING_EXPANDED_CONTROL_MAX_WIDTH_DP = 136f

internal data class FormattingSheetLayoutMetrics(
    val useTwoColumns: Boolean,
    val maxContentWidthDp: Float,
    val horizontalPaddingDp: Float,
    val verticalPaddingDp: Float,
    val rowSpacingDp: Float,
    val columnGapDp: Float,
    val labelToControlGapDp: Float,
    val rowMinHeightDp: Float,
    val segmentedToggleMinHeightDp: Float,
    val labelMinWidthDp: Float,
    val controlMaxWidthDp: Float,
    val stepperSpacingDp: Float,
    val stepperButtonMinWidthDp: Float,
)

internal fun computeFormattingControlMaxWidthDp(
    baseMaxWidthDp: Float = FORMATTING_CONTROL_MAX_WIDTH_DP,
    fontScale: Float = 1f,
): Float {
    val safeBase = baseMaxWidthDp.takeIf { it.isFinite() && it > 0f } ?: FORMATTING_CONTROL_MAX_WIDTH_DP
    val safeScale = (fontScale.takeIf { it.isFinite() } ?: 1f).coerceIn(1f, 1.35f)
    return safeBase * safeScale
}

internal fun computeFormattingSheetLayoutMetrics(
    sheetMaxWidthDp: Float,
    isExpanded: Boolean,
    fontScale: Float = 1f,
): FormattingSheetLayoutMetrics {
    val safeWidth = sheetMaxWidthDp.takeIf { it.isFinite() && it > 0f } ?: 320f
    val safeScale = (fontScale.takeIf { it.isFinite() } ?: 1f).coerceAtLeast(1f)
    val useTwoColumns = safeWidth >= 600f
    val tightenHorizontalForLargeScale = safeScale > 1.2f && safeWidth < 720f
    return when {
        useTwoColumns && isExpanded && tightenHorizontalForLargeScale -> FormattingSheetLayoutMetrics(
            useTwoColumns = true,
            maxContentWidthDp = 720f,
            horizontalPaddingDp = 18f,
            verticalPaddingDp = 16f,
            rowSpacingDp = 12f,
            columnGapDp = 16f,
            labelToControlGapDp = 8f,
            rowMinHeightDp = 36f,
            segmentedToggleMinHeightDp = 36f,
            labelMinWidthDp = 76f,
            controlMaxWidthDp = computeFormattingControlMaxWidthDp(FORMATTING_CONTROL_MAX_WIDTH_DP, safeScale),
            stepperSpacingDp = 4f,
            stepperButtonMinWidthDp = 30f,
        )
        useTwoColumns && isExpanded -> FormattingSheetLayoutMetrics(
            useTwoColumns = true,
            maxContentWidthDp = 720f,
            horizontalPaddingDp = 28f,
            verticalPaddingDp = 16f,
            rowSpacingDp = 12f,
            columnGapDp = 28f,
            labelToControlGapDp = 12f,
            rowMinHeightDp = 36f,
            segmentedToggleMinHeightDp = 36f,
            labelMinWidthDp = 76f,
            controlMaxWidthDp = computeFormattingControlMaxWidthDp(FORMATTING_EXPANDED_CONTROL_MAX_WIDTH_DP, safeScale),
            stepperSpacingDp = 8f,
            stepperButtonMinWidthDp = 36f,
        )
        useTwoColumns -> FormattingSheetLayoutMetrics(
            useTwoColumns = true,
            maxContentWidthDp = 680f,
            horizontalPaddingDp = 12f,
            verticalPaddingDp = 8f,
            rowSpacingDp = 6f,
            columnGapDp = 14f,
            labelToControlGapDp = 8f,
            rowMinHeightDp = 32f,
            segmentedToggleMinHeightDp = 30f,
            labelMinWidthDp = 76f,
            controlMaxWidthDp = computeFormattingControlMaxWidthDp(FORMATTING_CONTROL_MAX_WIDTH_DP, safeScale),
            stepperSpacingDp = 4f,
            stepperButtonMinWidthDp = 30f,
        )
        else -> FormattingSheetLayoutMetrics(
            useTwoColumns = false,
            maxContentWidthDp = 680f,
            horizontalPaddingDp = 12f,
            verticalPaddingDp = 8f,
            rowSpacingDp = 5f,
            columnGapDp = 14f,
            labelToControlGapDp = 8f,
            rowMinHeightDp = 30f,
            segmentedToggleMinHeightDp = 30f,
            labelMinWidthDp = 78f,
            controlMaxWidthDp = computeFormattingControlMaxWidthDp(FORMATTING_CONTROL_MAX_WIDTH_DP, safeScale),
            stepperSpacingDp = 4f,
            stepperButtonMinWidthDp = 30f,
        )
    }
}

@Composable
fun FormattingSheet(
    formatting: ReaderFormatting,
    nightModeSetting: NightModeSetting,
    nonEInkMode: Boolean = false,
    paginationEnabled: Boolean = true,
    supportsDualPane: Boolean = false,
    horizontalCutoutInset: Dp = 0.dp,
    readingFontSelection: EInkFontSelection = EInkFontSelection(
        fontId = formatting.fontId,
        weight = formatting.fontWeight,
        widthPercent = formatting.fontWidthPercent,
    ),
    userFonts: List<EInkFontFamily> = emptyList(),
    readingTabDisplayName: String = "Feed",
    onSetReadingFontSelection: (EInkFontSelection) -> Unit = {},
    onSetFontSizeSp: (Int) -> Unit,
    onSetLineHeightMultiplier: (Float) -> Unit,
    onSetHorizontalMarginDp: (Int) -> Unit,
    onSetVerticalMarginDp: (Int) -> Unit,
    onSetJustified: (Boolean) -> Unit,
    onSetDualPane: (Boolean) -> Unit = {},
    onSetNightModeSetting: (NightModeSetting) -> Unit,
    onSetPaginationEnabled: (Boolean) -> Unit = {},
    muditaDisplayMode: MuditaDisplayMode? = null,
    onSetMuditaDisplayMode: ((MuditaDisplayMode) -> Unit)? = null,
    isBook: Boolean = false,
    hasBookStyleOverride: Boolean = false,
    onSetPublisherStyles: (PublisherStyleOptions) -> Unit = {},
    onResetPublisherStyles: () -> Unit = {},
    showFeedAutoFullText: Boolean = false,
    feedAutoFullTextEnabled: Boolean = false,
    feedAutoFullTextBusy: Boolean = false,
    feedAutoFullTextSourceName: String = "",
    onSetFeedAutoFullText: (Boolean) -> Unit = {},
    fontPickerMaxSheetHeight: Dp? = null,
    modifier: Modifier = Modifier,
    hostedInSheet: Boolean = false,
    onSwipeDismissAllowedChanged: ((Boolean) -> Unit)? = null,
) {
    val colors = EInkTheme.colors
    val style = EInkTheme.style
    val pickerState = LocalEInkPickerState.current
    val isRouteActive = LocalEInkRouteActive.current
    val showLayoutToggle = supportsDualPane && (!nonEInkMode || paginationEnabled)
    val showMuditaDisplayMode = !nonEInkMode && muditaDisplayMode != null && onSetMuditaDisplayMode != null
    var showFontPicker by remember { mutableStateOf(false) }
    var showPublisherStyles by remember { mutableStateOf(false) }
    val scrollState = rememberScrollState()

    LaunchedEffect(isBook) {
        if (!isBook) showPublisherStyles = false
    }

    LaunchedEffect(showMuditaDisplayMode) {
        if (!showMuditaDisplayMode && pickerState?.activePicker?.id == "reader_mudita_display_mode") {
            pickerState.dismiss()
        }
    }

    DisposableEffect(Unit) {
        onDispose {
            if (pickerState?.activePicker?.id == "reader_mudita_display_mode") {
                pickerState.dismiss()
            }
        }
    }

    val isSubSheetOpen = showFontPicker || (showPublisherStyles && isBook)
    SideEffect {
        onSwipeDismissAllowedChanged?.invoke(!isSubSheetOpen && scrollState.value == 0)
    }

    BackHandler(enabled = isRouteActive && isSubSheetOpen) {
        if (showFontPicker) {
            showFontPicker = false
        } else {
            showPublisherStyles = false
        }
    }

    val sheetShape = if (style.isTonal) RoundedCornerShape(topStart = 16.dp, topEnd = 16.dp) else RectangleShape
    val sheetBg = if (style.isTonal) colors.surfaceElevated else colors.surface
    val containerModifier = if (hostedInSheet) {
        modifier.fillMaxWidth()
    } else {
        modifier
            .fillMaxWidth()
            .background(sheetBg, sheetShape)
    }
    Column(
        modifier = containerModifier.pointerInput(Unit) {
            detectTapGestures { /* Consume taps inside formatting sheet */ }
        },
    ) {
        if (showFontPicker) {
            EInkCompactFontPickerSheet(
                title = formatReaderFontTitle(readingTabDisplayName),
                selection = readingFontSelection,
                userFonts = userFonts,
                fallbackId = EInkFontCatalog.DEFAULT_READING_FONT_ID,
                horizontalCutoutInset = horizontalCutoutInset,
                nonEInkMode = nonEInkMode,
                maxSheetHeight = fontPickerMaxSheetHeight,
                hostedInSheet = true,
                onSelect = onSetReadingFontSelection,
                onBack = { showFontPicker = false },
            )
        } else if (showPublisherStyles && isBook) {
            BookPublisherStylesSubSheet(
                options = formatting.publisherStyles,
                hasBookStyleOverride = hasBookStyleOverride,
                horizontalCutoutInset = horizontalCutoutInset,
                onChange = onSetPublisherStyles,
                onReset = onResetPublisherStyles,
                onBack = { showPublisherStyles = false },
            )
        } else {
            if (style.isTonal) {
                EInkSheetHandle()
            } else {
                EInkDivider(thickness = style.barDividerWidth)
            }
            BoxWithConstraints(
                modifier = Modifier
                    .fillMaxWidth()
                    .verticalScroll(scrollState)
                    .padding(horizontal = horizontalCutoutInset),
                contentAlignment = Alignment.Center,
            ) {
                val sheetMaxWidth = maxWidth
                val uiSpacing = rememberResponsiveUiSpacing(viewportWidthDp = sheetMaxWidth)
                val density = LocalDensity.current
                val fontScale = density.fontScale
                val layoutMetrics = computeFormattingSheetLayoutMetrics(
                    sheetMaxWidthDp = sheetMaxWidth.value,
                    isExpanded = uiSpacing.isExpanded,
                    fontScale = fontScale,
                )
                val useTwoColumns = layoutMetrics.useTwoColumns
                val rowMinHeight = layoutMetrics.rowMinHeightDp.dp
                val segmentedToggleMinHeight = layoutMetrics.segmentedToggleMinHeightDp.dp
                val labelMinWidth = layoutMetrics.labelMinWidthDp.dp
                val rowSpacing = layoutMetrics.rowSpacingDp.dp
                val verticalPadding = layoutMetrics.verticalPaddingDp.dp
                val horizontalPadding = layoutMetrics.horizontalPaddingDp.dp
                val columnGap = layoutMetrics.columnGapDp.dp
                val labelToControlGap = layoutMetrics.labelToControlGapDp.dp
                val stepperSpacing = layoutMetrics.stepperSpacingDp.dp
                val stepperButtonMinWidth = layoutMetrics.stepperButtonMinWidthDp.dp
                val controlMaxWidth = layoutMetrics.controlMaxWidthDp.dp

                val fontSummary = formatFontSelectionSummary(
                    selection = readingFontSelection,
                    userFonts = userFonts,
                    fallbackId = EInkFontCatalog.DEFAULT_READING_FONT_ID,
                )
                val resolvedReadingFont = remember(readingFontSelection.fontId, userFonts) {
                    EInkFontCatalog.resolveSelectableOrFallback(
                        fontId = readingFontSelection.fontId,
                        userFonts = userFonts,
                        fallbackId = EInkFontCatalog.DEFAULT_READING_FONT_ID,
                    )
                }
                val readingFontFamily = rememberResolvedComposeFontFamily(
                    family = resolvedReadingFont,
                    preferredWeight = readingFontSelection.weight,
                    preferredWidthPercent = readingFontSelection.widthPercent,
                    customFontGeneration = formatting.customFontGeneration,
                )
                val fontControl: @Composable (Boolean) -> Unit = { _ ->
                    EInkSelectButton(
                        selectedLabel = fontSummary,
                        isOpen = false,
                        trailingChevronSideways = true,
                        onClick = {
                            pickerState?.dismiss()
                            showFontPicker = true
                        },
                        minHeight = rowMinHeight,
                        textStyle = EInkTypography.caption.copy(
                            fontFamily = readingFontFamily,
                            fontWeight = FontWeight.Bold,
                        ),
                        contentDescription = "Font: $fontSummary",
                        modifier = Modifier.widthIn(max = controlMaxWidth).fillMaxWidth(),
                    )
                }

                val sizeControl: @Composable (Boolean) -> Unit = { _ ->
                    FormattingStepper(
                        valueText = "${formatting.fontSizeSp}sp",
                        decrementDescription = "Decrease font size",
                        incrementDescription = "Increase font size",
                        canDecrement = formatting.fontSizeSp > ReaderFormatting.MIN_FONT_SIZE_SP,
                        canIncrement = formatting.fontSizeSp < ReaderFormatting.MAX_FONT_SIZE_SP,
                        onDecrement = { onSetFontSizeSp(formatting.fontSizeSp - 2) },
                        onIncrement = { onSetFontSizeSp(formatting.fontSizeSp + 2) },
                        minHeight = rowMinHeight,
                        buttonSpacing = stepperSpacing,
                        buttonMinWidth = stepperButtonMinWidth,
                        modifier = Modifier.widthIn(max = controlMaxWidth).fillMaxWidth(),
                    )
                }

                val spacingControl: @Composable (Boolean) -> Unit = { _ ->
                    FormattingStepper(
                        valueText = ReaderFormatting.formatLineHeight(formatting.lineHeightMultiplier),
                        decrementDescription = "Decrease line spacing",
                        incrementDescription = "Increase line spacing",
                        canDecrement = formatting.lineHeightMultiplier > ReaderFormatting.MIN_LINE_HEIGHT + 0.01f,
                        canIncrement = formatting.lineHeightMultiplier < ReaderFormatting.MAX_LINE_HEIGHT - 0.01f,
                        onDecrement = {
                            onSetLineHeightMultiplier(
                                ReaderFormatting.stepLineHeight(formatting.lineHeightMultiplier, -1),
                            )
                        },
                        onIncrement = {
                            onSetLineHeightMultiplier(
                                ReaderFormatting.stepLineHeight(formatting.lineHeightMultiplier, 1),
                            )
                        },
                        minHeight = rowMinHeight,
                        buttonSpacing = stepperSpacing,
                        buttonMinWidth = stepperButtonMinWidth,
                        modifier = Modifier.widthIn(max = controlMaxWidth).fillMaxWidth(),
                    )
                }

                val hMarginControl: @Composable (Boolean) -> Unit = { _ ->
                    FormattingStepper(
                        valueText = "${formatting.horizontalMarginDp}dp",
                        decrementDescription = "Decrease width",
                        incrementDescription = "Increase width",
                        canDecrement = formatting.horizontalMarginDp > ReaderFormatting.MIN_HORIZONTAL_MARGIN_DP,
                        canIncrement = formatting.horizontalMarginDp < ReaderFormatting.MAX_HORIZONTAL_MARGIN_DP,
                        onDecrement = {
                            onSetHorizontalMarginDp(
                                ReaderFormatting.stepHorizontalMarginDp(formatting.horizontalMarginDp, -1),
                            )
                        },
                        onIncrement = {
                            onSetHorizontalMarginDp(
                                ReaderFormatting.stepHorizontalMarginDp(formatting.horizontalMarginDp, 1),
                            )
                        },
                        minHeight = rowMinHeight,
                        buttonSpacing = stepperSpacing,
                        buttonMinWidth = stepperButtonMinWidth,
                        modifier = Modifier.widthIn(max = controlMaxWidth).fillMaxWidth(),
                    )
                }

                val vMarginControl: @Composable (Boolean) -> Unit = { _ ->
                    FormattingStepper(
                        valueText = "${formatting.verticalMarginDp}dp",
                        decrementDescription = "Decrease height",
                        incrementDescription = "Increase height",
                        canDecrement = formatting.verticalMarginDp > ReaderFormatting.MIN_VERTICAL_MARGIN_DP,
                        canIncrement = formatting.verticalMarginDp < ReaderFormatting.MAX_VERTICAL_MARGIN_DP,
                        onDecrement = {
                            onSetVerticalMarginDp(
                                ReaderFormatting.stepVerticalMarginDp(formatting.verticalMarginDp, -1),
                            )
                        },
                        onIncrement = {
                            onSetVerticalMarginDp(
                                ReaderFormatting.stepVerticalMarginDp(formatting.verticalMarginDp, 1),
                            )
                        },
                        minHeight = rowMinHeight,
                        buttonSpacing = stepperSpacing,
                        buttonMinWidth = stepperButtonMinWidth,
                        modifier = Modifier.widthIn(max = controlMaxWidth).fillMaxWidth(),
                    )
                }

                val alignControl: @Composable (Boolean) -> Unit = { _ ->
                    EInkIconSegmentedToggle(
                        options = listOf(
                            EInkIconSegmentedOption(
                                contentDescription = "Align left",
                                icon = { fg -> AlignLeftGlyph(color = fg) },
                            ),
                            EInkIconSegmentedOption(
                                contentDescription = "Justify",
                                icon = { fg -> AlignJustifyGlyph(color = fg) },
                            ),
                        ),
                        selectedIndex = if (formatting.justified) 1 else 0,
                        onSelect = { idx -> onSetJustified(idx == 1) },
                        minHeight = segmentedToggleMinHeight,
                        modifier = Modifier.widthIn(max = controlMaxWidth).fillMaxWidth(),
                    )
                }

                val themeControl: @Composable (Boolean) -> Unit = { _ ->
                    EInkIconSegmentedToggle(
                        options = listOf(
                            EInkIconSegmentedOption(
                                contentDescription = "Auto theme",
                                icon = { fg -> ThemeAutoGlyph(color = fg) },
                            ),
                            EInkIconSegmentedOption(
                                contentDescription = "Day theme",
                                icon = { fg -> ThemeDaySunGlyph(color = fg) },
                            ),
                            EInkIconSegmentedOption(
                                contentDescription = "Night theme",
                                icon = { fg -> ThemeNightMoonGlyph(color = fg) },
                            ),
                        ),
                        selectedIndex = when (nightModeSetting) {
                            NightModeSetting.AUTO -> 0
                            NightModeSetting.OFF -> 1
                            NightModeSetting.ON -> 2
                        },
                        onSelect = { idx ->
                            onSetNightModeSetting(
                                when (idx) {
                                    0 -> NightModeSetting.AUTO
                                    1 -> NightModeSetting.OFF
                                    else -> NightModeSetting.ON
                                },
                            )
                        },
                        minHeight = segmentedToggleMinHeight,
                        modifier = Modifier.widthIn(max = controlMaxWidth).fillMaxWidth(),
                    )
                }

                val paginationControl: @Composable (Boolean) -> Unit = { _ ->
                    EInkSwitch(
                        checked = paginationEnabled,
                        onCheckedChange = onSetPaginationEnabled,
                        minHeight = rowMinHeight,
                        contentDescription = "Pagination",
                    )
                }

                val displayModeControl: @Composable (Boolean) -> Unit = { _ ->
                    val currentMode = muditaDisplayMode ?: MuditaDisplayMode.READER_DEFAULT
                    val isOpen = pickerState?.activePicker?.id == "reader_mudita_display_mode"
                    EInkSelectButton(
                        selectedLabel = currentMode.label,
                        isOpen = isOpen,
                        pickerId = "reader_mudita_display_mode",
                        onClick = {
                            val modes = MuditaDisplayMode.entries
                            pickerState?.toggle(
                                EInkActivePicker(
                                    id = "reader_mudita_display_mode",
                                    title = "DISPLAY MODE",
                                    items = modes.map { EInkPickerItem(key = it.storageKey, label = it.label) },
                                    selectedIndex = modes.indexOf(currentMode).coerceAtLeast(0),
                                    onSelectIndex = { idx ->
                                        modes.getOrNull(idx)?.let { selected ->
                                            onSetMuditaDisplayMode?.invoke(selected)
                                        }
                                    },
                                ),
                            )
                        },
                        minHeight = rowMinHeight,
                        textStyle = EInkTypography.caption.copy(fontWeight = FontWeight.Bold),
                        contentDescription = "Display mode: ${currentMode.label}",
                        modifier = Modifier.widthIn(max = controlMaxWidth).fillMaxWidth(),
                    )
                }

                val layoutControl: @Composable (Boolean) -> Unit = { _ ->
                    EInkIconSegmentedToggle(
                        options = listOf(
                            EInkIconSegmentedOption(
                                contentDescription = "Single column",
                                icon = { fg -> SingleColumnGlyph(color = fg) },
                            ),
                            EInkIconSegmentedOption(
                                contentDescription = "Two columns",
                                icon = { fg -> DualColumnGlyph(color = fg) },
                            ),
                        ),
                        selectedIndex = if (formatting.dualPane) 1 else 0,
                        onSelect = { idx -> onSetDualPane(idx == 1) },
                        minHeight = segmentedToggleMinHeight,
                        modifier = Modifier.widthIn(max = controlMaxWidth).fillMaxWidth(),
                    )
                }

                val stylesSummary = formatting.publisherStyles.summaryLabel()
                val stylesControl: @Composable (Boolean) -> Unit = { _ ->
                    EInkSelectButton(
                        selectedLabel = "Configure",
                        isOpen = false,
                        trailingChevronSideways = true,
                        onClick = {
                            pickerState?.dismiss()
                            showPublisherStyles = true
                        },
                        minHeight = rowMinHeight,
                        textStyle = EInkTypography.caption.copy(fontWeight = FontWeight.Bold),
                        contentDescription = "Book styles: $stylesSummary",
                        modifier = Modifier.widthIn(max = controlMaxWidth).fillMaxWidth(),
                    )
                }

                val activeItems = if (useTwoColumns) {
                    // Reorder into balanced 2-column pairs so related controls sit side-by-side.
                    buildList<Pair<String, @Composable (Boolean) -> Unit>> {
                        add("FONT" to fontControl)
                        add("SIZE" to sizeControl)
                        add("SPACING" to spacingControl)
                        add("ALIGN" to alignControl)
                        add("WIDTH" to hMarginControl)
                        add("HEIGHT" to vMarginControl)
                        add("THEME" to themeControl)
                        if (showMuditaDisplayMode) add("DISPLAY" to displayModeControl)
                        if (isBook) add("STYLES" to stylesControl)
                        if (nonEInkMode) add("PAGINATION" to paginationControl)
                        if (showLayoutToggle) add("LAYOUT" to layoutControl)
                    }
                } else {
                    buildList<Pair<String, @Composable (Boolean) -> Unit>> {
                        add("FONT" to fontControl)
                        add("SIZE" to sizeControl)
                        add("SPACING" to spacingControl)
                        add("WIDTH" to hMarginControl)
                        add("HEIGHT" to vMarginControl)
                        add("ALIGN" to alignControl)
                        if (isBook) add("STYLES" to stylesControl)
                        add("THEME" to themeControl)
                        if (showMuditaDisplayMode) add("DISPLAY" to displayModeControl)
                        if (nonEInkMode) add("PAGINATION" to paginationControl)
                        if (showLayoutToggle) add("LAYOUT" to layoutControl)
                    }
                }

                val textMeasurer = rememberTextMeasurer()
                val labelStyle = EInkTypography.sectionLabel
                val visibleLabels = activeItems.map { it.first }
                val measuredMaxLabelWidth = remember(visibleLabels, labelStyle, density.density, density.fontScale) {
                    val maxPx = visibleLabels.maxOfOrNull { label ->
                        textMeasurer.measure(
                            text = label,
                            style = labelStyle,
                            maxLines = 1,
                            softWrap = false,
                        ).size.width
                    } ?: 0
                    with(density) { maxPx.toDp() } + 2.dp
                }
                val uniformLabelWidth = maxOf(measuredMaxLabelWidth, labelMinWidth)

                if (useTwoColumns) {
                    val effectiveTwoColWidth = minOf(sheetMaxWidth, layoutMetrics.maxContentWidthDp.dp)
                    val perColumnWidth = (effectiveTwoColWidth - horizontalPadding * 2 - columnGap) / 2f
                    val availableTwoColControl = perColumnWidth - uniformLabelWidth - labelToControlGap
                    val stackTwoColRows = availableTwoColControl < 132.dp
                    Column(
                        modifier = Modifier
                            .widthIn(max = layoutMetrics.maxContentWidthDp.dp)
                            .fillMaxWidth()
                            .padding(horizontal = horizontalPadding, vertical = verticalPadding),
                        verticalArrangement = Arrangement.spacedBy(rowSpacing),
                    ) {
                        for (pair in activeItems.chunked(2)) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(columnGap),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                val (leftLabel, leftControl) = pair[0]
                                FormattingRow(
                                    label = leftLabel,
                                    labelWidth = uniformLabelWidth,
                                    labelToControlGap = labelToControlGap,
                                    stackVertically = stackTwoColRows,
                                    modifier = Modifier.weight(1f),
                                    control = leftControl,
                                )
                                if (pair.size > 1) {
                                    val (rightLabel, rightControl) = pair[1]
                                    FormattingRow(
                                        label = rightLabel,
                                        labelWidth = uniformLabelWidth,
                                        labelToControlGap = labelToControlGap,
                                        stackVertically = stackTwoColRows,
                                        modifier = Modifier.weight(1f),
                                        control = rightControl,
                                    )
                                } else {
                                    Spacer(modifier = Modifier.weight(1f))
                                }
                            }
                        }
                        if (showFeedAutoFullText && !isBook) {
                            FeedAutoFullTextRow(
                                sourceName = feedAutoFullTextSourceName,
                                checked = feedAutoFullTextEnabled,
                                busy = feedAutoFullTextBusy,
                                minHeight = rowMinHeight,
                                onCheckedChange = onSetFeedAutoFullText,
                            )
                        }
                    }
                } else {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = horizontalPadding, vertical = verticalPadding),
                        verticalArrangement = Arrangement.spacedBy(rowSpacing),
                    ) {
                        val availableControlWidth = sheetMaxWidth - horizontalPadding * 2 - labelToControlGap - uniformLabelWidth
                        val stackRows = shouldStackFormattingRow(availableControlWidth.value)
                        for ((label, control) in activeItems) {
                            FormattingRow(
                                label = label,
                                labelWidth = uniformLabelWidth,
                                labelToControlGap = labelToControlGap,
                                stackVertically = stackRows,
                                control = control,
                            )
                        }
                        if (showFeedAutoFullText && !isBook) {
                            FeedAutoFullTextRow(
                                sourceName = feedAutoFullTextSourceName,
                                checked = feedAutoFullTextEnabled,
                                busy = feedAutoFullTextBusy,
                                minHeight = rowMinHeight,
                                onCheckedChange = onSetFeedAutoFullText,
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun FormattingStepper(
    valueText: String,
    decrementDescription: String,
    incrementDescription: String,
    canDecrement: Boolean,
    canIncrement: Boolean,
    onDecrement: () -> Unit,
    onIncrement: () -> Unit,
    minHeight: Dp,
    modifier: Modifier = Modifier,
    buttonSpacing: Dp = 4.dp,
    buttonMinWidth: Dp = 30.dp,
) {
    val colors = EInkTheme.colors
    Row(
        modifier = modifier,
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(buttonSpacing),
    ) {
        EInkButton(
            text = "-",
            contentDescription = decrementDescription,
            onClick = onDecrement,
            enabled = canDecrement,
            minHeight = minHeight,
            contentPadding = PaddingValues(horizontal = 6.dp, vertical = 3.dp),
            modifier = Modifier.defaultMinSize(minWidth = buttonMinWidth),
        )
        BasicText(
            text = valueText,
            style = EInkTypography.button.copy(
                color = colors.ink,
                textAlign = TextAlign.Center,
                fontFeatureSettings = "tnum",
            ),
            maxLines = 1,
            modifier = Modifier.weight(1f),
        )
        EInkButton(
            text = "+",
            contentDescription = incrementDescription,
            onClick = onIncrement,
            enabled = canIncrement,
            minHeight = minHeight,
            contentPadding = PaddingValues(horizontal = 6.dp, vertical = 3.dp),
            modifier = Modifier.defaultMinSize(minWidth = buttonMinWidth),
        )
    }
}

internal fun shouldStackFormattingRow(availableControlWidthDp: Float): Boolean =
    availableControlWidthDp < 185f

@Composable
private fun FormattingRow(
    label: String,
    labelWidth: Dp,
    modifier: Modifier = Modifier,
    labelToControlGap: Dp = 8.dp,
    stackVertically: Boolean = false,
    control: @Composable (isStacked: Boolean) -> Unit,
) {
    val colors = EInkTheme.colors
    if (stackVertically) {
        Column(
            modifier = modifier.fillMaxWidth(),
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            BasicText(
                text = label,
                style = EInkTypography.sectionLabel.copy(color = colors.inkSecondary),
                maxLines = 1,
                softWrap = false,
            )
            Box(
                modifier = Modifier.fillMaxWidth(),
                contentAlignment = Alignment.CenterStart,
            ) {
                control(true)
            }
        }
    } else {
        Row(
            modifier = modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(labelToControlGap),
        ) {
            BasicText(
                text = label,
                style = EInkTypography.sectionLabel.copy(color = colors.inkSecondary),
                maxLines = 1,
                softWrap = false,
                modifier = Modifier.width(labelWidth),
            )
            Box(
                modifier = Modifier.weight(1f),
                contentAlignment = Alignment.CenterEnd,
            ) {
                control(false)
            }
        }
    }
}

@Composable
private fun FeedAutoFullTextRow(
    sourceName: String,
    checked: Boolean,
    busy: Boolean,
    minHeight: Dp,
    onCheckedChange: (Boolean) -> Unit,
) {
    val colors = EInkTheme.colors
    val trimmedSource = sourceName.trim()
    val sourceLabel = trimmedSource.ifBlank { "this source" }
    val labelColor = if (busy) colors.inkDisabled else colors.ink
    val captionColor = if (busy) colors.inkDisabled else colors.inkSecondary
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .defaultMinSize(minHeight = minHeight),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Column(
            modifier = Modifier.weight(1f),
            verticalArrangement = Arrangement.spacedBy(1.dp),
        ) {
            BasicText(
                text = "Auto Full Text",
                style = EInkTypography.sectionLabel.copy(color = labelColor),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            if (trimmedSource.isNotEmpty()) {
                BasicText(
                    text = trimmedSource,
                    style = EInkTypography.caption.copy(color = captionColor),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
        EInkSwitch(
            checked = checked,
            onCheckedChange = onCheckedChange,
            enabled = !busy,
            minHeight = minHeight,
            contentDescription = "Always fetch full text for $sourceLabel",
        )
    }
}

@Composable
private fun BookPublisherStylesSubSheet(
    options: PublisherStyleOptions,
    hasBookStyleOverride: Boolean,
    horizontalCutoutInset: Dp,
    onChange: (PublisherStyleOptions) -> Unit,
    onReset: () -> Unit,
    onBack: () -> Unit,
) {
    val style = EInkTheme.style
    val toggleItems = listOf<Triple<String, Boolean, (Boolean) -> Unit>>(
        Triple("Text sizing", options.textSizing) { onChange(options.copy(textSizing = it)) },
        Triple("Text case", options.textTransform) { onChange(options.copy(textTransform = it)) },
        Triple("Decorations", options.textDecorations) { onChange(options.copy(textDecorations = it)) },
        Triple("Alignment", options.alignment) { onChange(options.copy(alignment = it)) },
        Triple("Paragraph spacing", options.paragraphSpacing) { onChange(options.copy(paragraphSpacing = it)) },
        Triple("Paragraph indents", options.firstLineIndent) { onChange(options.copy(firstLineIndent = it)) },
        Triple("Block indents", options.blockIndents) { onChange(options.copy(blockIndents = it)) },
        Triple("Image sizing", options.imageSizing) { onChange(options.copy(imageSizing = it)) },
    )

    BoxWithConstraints(modifier = Modifier.fillMaxWidth()) {
        val effectiveWidth = (maxWidth - horizontalCutoutInset * 2).coerceAtLeast(0.dp)
        val uiSpacing = rememberResponsiveUiSpacing(viewportWidthDp = effectiveWidth)
        val useTwoColumns = effectiveWidth >= 600.dp
        val isExpandedLayout = useTwoColumns && uiSpacing.isExpanded
        val headerHorizPad = if (isExpandedLayout) uiSpacing.sheetHorizontalPaddingDp else 10.dp
        val headerVertPad = if (isExpandedLayout) 8.dp else 4.dp
        val headerMinHeight = if (isExpandedLayout) 44.dp else 36.dp
        val headerActionSpacing = if (isExpandedLayout) 12.dp else 6.dp
        val headerBtnMinHeight = if (isExpandedLayout) 32.dp else 28.dp
        val bodyHorizPad = if (isExpandedLayout) uiSpacing.sheetHorizontalPaddingDp else 12.dp
        val bodyVertPad = if (isExpandedLayout) uiSpacing.sheetVerticalPaddingDp else 8.dp
        val bodyRowGap = if (isExpandedLayout) 12.dp else if (useTwoColumns) 6.dp else 5.dp
        val bodyColGap = if (isExpandedLayout) uiSpacing.columnGapDp else 14.dp
        val toggleMinHeight = if (isExpandedLayout) 36.dp else 30.dp
        val bodyMaxWidth = if (isExpandedLayout) 720.dp else 680.dp

        Column(modifier = Modifier.fillMaxWidth()) {
            if (style.isTonal) {
                EInkSheetHandle()
            } else {
                EInkDivider(thickness = style.barDividerWidth)
            }
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .defaultMinSize(minHeight = headerMinHeight)
                    .padding(horizontal = headerHorizPad + horizontalCutoutInset, vertical = headerVertPad),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(headerActionSpacing),
            ) {
                EInkBackButton(
                    label = "Book Styles",
                    onClick = onBack,
                    textStyle = EInkTypography.button,
                    modifier = Modifier.weight(1f),
                )
                if (hasBookStyleOverride) {
                    EInkButton(
                        text = "Reset",
                        onClick = onReset,
                        minHeight = headerBtnMinHeight,
                        contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp),
                    )
                }
                EInkButton(
                    text = if (options.allDisabled) "All On" else "All Off",
                    onClick = {
                        onChange(
                            if (options.allDisabled) PublisherStyleOptions.ALL_ON else PublisherStyleOptions.ALL_OFF,
                        )
                    },
                    minHeight = headerBtnMinHeight,
                    contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp),
                )
            }
            EInkDivider(thickness = 1.dp)

            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .verticalScroll(rememberScrollState())
                    .padding(horizontal = horizontalCutoutInset),
                contentAlignment = Alignment.Center,
            ) {
                if (useTwoColumns) {
                    Column(
                        modifier = Modifier
                            .widthIn(max = bodyMaxWidth)
                            .fillMaxWidth()
                            .padding(horizontal = bodyHorizPad, vertical = bodyVertPad),
                        verticalArrangement = Arrangement.spacedBy(bodyRowGap),
                    ) {
                        for (pair in toggleItems.chunked(2)) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(bodyColGap),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                val (leftTitle, leftChecked, leftToggle) = pair[0]
                                EInkSwitchSettingRow(
                                    title = leftTitle,
                                    checked = leftChecked,
                                    onCheckedChange = leftToggle,
                                    minHeight = toggleMinHeight,
                                    modifier = Modifier.weight(1f),
                                )
                                if (pair.size > 1) {
                                    val (rightTitle, rightChecked, rightToggle) = pair[1]
                                    EInkSwitchSettingRow(
                                        title = rightTitle,
                                        checked = rightChecked,
                                        onCheckedChange = rightToggle,
                                        minHeight = toggleMinHeight,
                                        modifier = Modifier.weight(1f),
                                    )
                                } else {
                                    Spacer(modifier = Modifier.weight(1f))
                                }
                            }
                        }
                    }
                } else {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = bodyHorizPad, vertical = bodyVertPad),
                        verticalArrangement = Arrangement.spacedBy(bodyRowGap),
                    ) {
                        for ((title, checked, onToggle) in toggleItems) {
                            EInkSwitchSettingRow(
                                title = title,
                                checked = checked,
                                onCheckedChange = onToggle,
                                minHeight = toggleMinHeight,
                            )
                        }
                    }
                }
            }
        }
    }
}
