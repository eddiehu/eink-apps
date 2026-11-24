package com.epod.reader.ui.screens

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
import androidx.compose.foundation.text.BasicText
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.font.Font
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.epod.eink.ui.components.EInkActivePicker
import com.epod.eink.ui.components.EInkButton
import com.epod.eink.ui.components.EInkDivider
import com.epod.eink.ui.components.EInkIconSegmentedOption
import com.epod.eink.ui.components.EInkIconSegmentedToggle
import com.epod.eink.ui.components.EInkPickerItem
import com.epod.eink.ui.components.EInkSelectButton
import com.epod.eink.ui.components.EInkSwitch
import com.epod.eink.ui.components.LocalEInkPickerState
import com.epod.eink.ui.theme.EInkTheme
import com.epod.eink.ui.theme.EInkTypography
import com.epod.eink.ui.theme.NightModeSetting
import com.epod.reader.R
import com.epod.reader.engine.ReaderFontFamily
import com.epod.reader.engine.ReaderFormatting
import com.epod.reader.ui.components.AlignJustifyGlyph
import com.epod.reader.ui.components.AlignLeftGlyph
import com.epod.reader.ui.components.DualColumnGlyph
import com.epod.reader.ui.components.SingleColumnGlyph
import com.epod.reader.ui.components.ThemeAutoGlyph
import com.epod.reader.ui.components.ThemeDaySunGlyph
import com.epod.reader.ui.components.ThemeNightMoonGlyph

internal const val FORMATTING_FONT_DROPDOWN_MAX_WIDTH_DP = 96f
internal const val FORMATTING_STEPPER_MAX_WIDTH_DP = 120f
internal const val FORMATTING_TWO_GLYPH_TOGGLE_MAX_WIDTH_DP = 80f
internal const val FORMATTING_THREE_GLYPH_TOGGLE_MAX_WIDTH_DP = 120f

internal fun computeFormattingControlMaxWidthDp(
    baseMaxWidthDp: Float,
    fontScale: Float = 1f,
    scaleWithFont: Boolean = true,
): Float {
    val safeBase = baseMaxWidthDp.takeIf { it.isFinite() && it > 0f } ?: FORMATTING_STEPPER_MAX_WIDTH_DP
    if (!scaleWithFont) return safeBase
    val safeScale = (fontScale.takeIf { it.isFinite() } ?: 1f).coerceIn(1f, 1.35f)
    return safeBase * safeScale
}

@Composable
fun FormattingSheet(
    formatting: ReaderFormatting,
    nightModeSetting: NightModeSetting,
    nonEInkMode: Boolean = false,
    paginationEnabled: Boolean = true,
    supportsDualPane: Boolean = false,
    horizontalCutoutInset: Dp = 0.dp,
    onSetFontFamily: (ReaderFontFamily) -> Unit,
    onSetFontSizeSp: (Int) -> Unit,
    onSetLineHeightMultiplier: (Float) -> Unit,
    onSetHorizontalMarginDp: (Int) -> Unit,
    onSetVerticalMarginDp: (Int) -> Unit,
    onSetJustified: (Boolean) -> Unit,
    onSetDualPane: (Boolean) -> Unit = {},
    onSetNightModeSetting: (NightModeSetting) -> Unit,
    onSetPaginationEnabled: (Boolean) -> Unit = {},
    modifier: Modifier = Modifier,
) {
    val colors = EInkTheme.colors
    val pickerState = LocalEInkPickerState.current
    val showLayoutToggle = supportsDualPane && (!nonEInkMode || paginationEnabled)

    val serifFontFamily = remember {
        FontFamily(
            Font(R.font.reader_serif_regular, FontWeight.Normal),
            Font(R.font.reader_serif_regular, FontWeight.Medium),
            Font(R.font.reader_serif_bold, FontWeight.SemiBold),
            Font(R.font.reader_serif_bold, FontWeight.Bold),
        )
    }
    val sansFontFamily = remember {
        FontFamily(
            Font(R.font.reader_sans_regular, FontWeight.Normal),
            Font(R.font.reader_sans_regular, FontWeight.Medium),
            Font(R.font.reader_sans_bold, FontWeight.SemiBold),
            Font(R.font.reader_sans_bold, FontWeight.Bold),
        )
    }
    val monoFontFamily = remember {
        FontFamily(
            Font(R.font.reader_mono_regular, FontWeight.Normal),
            Font(R.font.reader_mono_regular, FontWeight.Medium),
            Font(R.font.reader_mono_bold, FontWeight.SemiBold),
            Font(R.font.reader_mono_bold, FontWeight.Bold),
        )
    }
    val fontFamilyFor: (ReaderFontFamily) -> FontFamily = { family ->
        when (family) {
            ReaderFontFamily.SERIF -> serifFontFamily
            ReaderFontFamily.SANS -> sansFontFamily
            ReaderFontFamily.MONO -> monoFontFamily
        }
    }

    Column(
        modifier = modifier
            .fillMaxWidth()
            .background(colors.background)
            .pointerInput(Unit) {
                detectTapGestures { /* Consume taps inside formatting sheet */ }
            },
    ) {
        EInkDivider(thickness = 2.dp)
        BoxWithConstraints(
            modifier = Modifier
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = horizontalCutoutInset),
            contentAlignment = Alignment.Center,
        ) {
            val sheetMaxWidth = maxWidth
            val useTwoColumns = sheetMaxWidth >= 600.dp
            val rowMinHeight = if (useTwoColumns) 32.dp else 30.dp
            val labelMinWidth = if (useTwoColumns) 76.dp else 78.dp
            val rowSpacing = if (useTwoColumns) 6.dp else 5.dp
            val verticalPadding = 8.dp
            val density = LocalDensity.current
            val fontScale = density.fontScale
            val fontControlMaxWidth = computeFormattingControlMaxWidthDp(
                FORMATTING_FONT_DROPDOWN_MAX_WIDTH_DP,
                fontScale,
                scaleWithFont = true,
            ).dp
            val stepperControlMaxWidth = computeFormattingControlMaxWidthDp(
                FORMATTING_STEPPER_MAX_WIDTH_DP,
                fontScale,
                scaleWithFont = true,
            ).dp
            val twoGlyphControlMaxWidth = computeFormattingControlMaxWidthDp(
                FORMATTING_TWO_GLYPH_TOGGLE_MAX_WIDTH_DP,
                fontScale,
                scaleWithFont = false,
            ).dp
            val threeGlyphControlMaxWidth = computeFormattingControlMaxWidthDp(
                FORMATTING_THREE_GLYPH_TOGGLE_MAX_WIDTH_DP,
                fontScale,
                scaleWithFont = false,
            ).dp

            val fontControl: @Composable (Boolean) -> Unit = { _ ->
                EInkSelectButton(
                    selectedLabel = formatting.fontFamily.displayName,
                    pickerId = "font",
                    isOpen = pickerState?.activePicker?.id == "font",
                    onClick = {
                        pickerState?.toggle(
                            EInkActivePicker(
                                id = "font",
                                title = "FONT",
                                items = ReaderFontFamily.entries.map { family ->
                                    EInkPickerItem(
                                        key = family.name,
                                        label = family.displayName,
                                        textStyleOverride = EInkTypography.button.copy(
                                            fontFamily = fontFamilyFor(family),
                                        ),
                                        trailingSampleText = "AaBb",
                                    )
                                },
                                selectedIndex = ReaderFontFamily.entries.indexOf(formatting.fontFamily),
                                onSelectIndex = { idx ->
                                    ReaderFontFamily.entries.getOrNull(idx)?.let(onSetFontFamily)
                                },
                            ),
                        )
                    },
                    minHeight = rowMinHeight,
                    textStyle = EInkTypography.caption.copy(
                        fontFamily = fontFamilyFor(formatting.fontFamily),
                        fontWeight = FontWeight.Bold,
                    ),
                    contentDescription = "Font family: ${formatting.fontFamily.displayName}",
                    modifier = Modifier.widthIn(max = fontControlMaxWidth).fillMaxWidth(),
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
                    modifier = Modifier.widthIn(max = stepperControlMaxWidth).fillMaxWidth(),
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
                    modifier = Modifier.widthIn(max = stepperControlMaxWidth).fillMaxWidth(),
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
                    modifier = Modifier.widthIn(max = stepperControlMaxWidth).fillMaxWidth(),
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
                    modifier = Modifier.widthIn(max = stepperControlMaxWidth).fillMaxWidth(),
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
                    minHeight = 30.dp,
                    modifier = Modifier.widthIn(max = twoGlyphControlMaxWidth).fillMaxWidth(),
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
                    minHeight = 30.dp,
                    modifier = Modifier.widthIn(max = threeGlyphControlMaxWidth).fillMaxWidth(),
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
                    minHeight = 30.dp,
                    modifier = Modifier.widthIn(max = twoGlyphControlMaxWidth).fillMaxWidth(),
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
                    add("THEME" to themeControl)
                    if (nonEInkMode) add("PAGINATION" to paginationControl)
                    if (showLayoutToggle) add("LAYOUT" to layoutControl)
                }
            }

            val textMeasurer = rememberTextMeasurer()
            val labelStyle = EInkTypography.sectionLabel
            val visibleLabels = activeItems.map { it.first }
            val measuredMaxLabelWidth = remember(visibleLabels, density.density, density.fontScale) {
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
                Column(
                    modifier = Modifier
                        .widthIn(max = 680.dp)
                        .fillMaxWidth()
                        .padding(horizontal = 12.dp, vertical = verticalPadding),
                    verticalArrangement = Arrangement.spacedBy(rowSpacing),
                ) {
                    for (pair in activeItems.chunked(2)) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(14.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            val (leftLabel, leftControl) = pair[0]
                            FormattingRow(
                                label = leftLabel,
                                labelWidth = uniformLabelWidth,
                                modifier = Modifier.weight(1f),
                                control = leftControl,
                            )
                            if (pair.size > 1) {
                                val (rightLabel, rightControl) = pair[1]
                                FormattingRow(
                                    label = rightLabel,
                                    labelWidth = uniformLabelWidth,
                                    modifier = Modifier.weight(1f),
                                    control = rightControl,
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
                        .padding(horizontal = 12.dp, vertical = verticalPadding),
                    verticalArrangement = Arrangement.spacedBy(rowSpacing),
                ) {
                    val availableControlWidth = sheetMaxWidth - 24.dp - 8.dp - uniformLabelWidth
                    val stackRows = shouldStackFormattingRow(availableControlWidth.value)
                    for ((label, control) in activeItems) {
                        FormattingRow(
                            label = label,
                            labelWidth = uniformLabelWidth,
                            stackVertically = stackRows,
                            control = control,
                        )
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
) {
    val colors = EInkTheme.colors
    Row(
        modifier = modifier,
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        EInkButton(
            text = "-",
            contentDescription = decrementDescription,
            onClick = onDecrement,
            enabled = canDecrement,
            minHeight = minHeight,
            borderWidth = 2.dp,
            contentPadding = PaddingValues(horizontal = 6.dp, vertical = 3.dp),
            modifier = Modifier.defaultMinSize(minWidth = 30.dp),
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
            borderWidth = 2.dp,
            contentPadding = PaddingValues(horizontal = 6.dp, vertical = 3.dp),
            modifier = Modifier.defaultMinSize(minWidth = 30.dp),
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
                style = EInkTypography.sectionLabel.copy(color = colors.ink),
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
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            BasicText(
                text = label,
                style = EInkTypography.sectionLabel.copy(color = colors.ink),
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
