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
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.BasicText
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.font.Font
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.epod.eink.ui.components.EInkActivePicker
import com.epod.eink.ui.components.EInkBackButton
import com.epod.eink.ui.components.EInkButton
import com.epod.eink.ui.components.EInkDivider
import com.epod.eink.ui.components.EInkPickerBody
import com.epod.eink.ui.components.EInkPickerItem
import com.epod.eink.ui.components.EInkSelectButton
import com.epod.eink.ui.components.EInkSwitch
import com.epod.eink.ui.theme.EInkTheme
import com.epod.eink.ui.theme.EInkTypography
import com.epod.eink.ui.theme.NightModeSetting
import com.epod.reader.R
import com.epod.reader.engine.ReaderFontFamily
import com.epod.reader.engine.ReaderFormatting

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
    val showLayoutToggle = supportsDualPane && (!nonEInkMode || paginationEnabled)
    var activePickerKey by remember { mutableStateOf<String?>(null) }

    LaunchedEffect(showLayoutToggle) {
        if (!showLayoutToggle && activePickerKey == "layout") {
            activePickerKey = null
        }
    }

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

    val activePicker: EInkActivePicker? = when (activePickerKey) {
        "font" -> EInkActivePicker(
            id = "font",
            title = "SELECT FONT",
            items = ReaderFontFamily.entries.map { family ->
                EInkPickerItem(
                    key = family.name,
                    label = family.displayName,
                    textStyleOverride = EInkTypography.button.copy(fontFamily = fontFamilyFor(family)),
                    trailingSampleText = "AaBb",
                )
            },
            selectedIndex = ReaderFontFamily.entries.indexOf(formatting.fontFamily),
            onSelectIndex = { idx ->
                ReaderFontFamily.entries.getOrNull(idx)?.let(onSetFontFamily)
            },
        )
        "align" -> EInkActivePicker(
            id = "align",
            title = "TEXT ALIGNMENT",
            items = listOf(
                EInkPickerItem(key = "justified", label = "Justified"),
                EInkPickerItem(key = "left", label = "Left"),
            ),
            selectedIndex = if (formatting.justified) 0 else 1,
            onSelectIndex = { idx -> onSetJustified(idx == 0) },
        )
        "theme" -> EInkActivePicker(
            id = "theme",
            title = "THEME",
            items = listOf(
                EInkPickerItem(key = "auto", label = "Auto"),
                EInkPickerItem(key = "day", label = "Day"),
                EInkPickerItem(key = "night", label = "Night"),
            ),
            selectedIndex = when (nightModeSetting) {
                NightModeSetting.AUTO -> 0
                NightModeSetting.OFF -> 1
                NightModeSetting.ON -> 2
            },
            onSelectIndex = { idx ->
                onSetNightModeSetting(
                    when (idx) {
                        0 -> NightModeSetting.AUTO
                        1 -> NightModeSetting.OFF
                        else -> NightModeSetting.ON
                    },
                )
            },
        )
        "layout" -> if (showLayoutToggle) {
            EInkActivePicker(
                id = "layout",
                title = "PAGE LAYOUT",
                items = listOf(
                    EInkPickerItem(key = "single", label = "Single"),
                    EInkPickerItem(key = "dual", label = "Dual"),
                ),
                selectedIndex = if (formatting.dualPane) 1 else 0,
                onSelectIndex = { idx -> onSetDualPane(idx == 1) },
            )
        } else {
            null
        }
        else -> null
    }

    BackHandler(enabled = activePicker != null) {
        activePickerKey = null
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
        if (activePicker != null) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = horizontalCutoutInset),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                Column(
                    modifier = Modifier
                        .widthIn(max = 680.dp)
                        .fillMaxWidth(),
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .defaultMinSize(minHeight = 40.dp)
                            .padding(horizontal = 12.dp, vertical = 4.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        EInkBackButton(
                            label = "Formatting",
                            onClick = { activePickerKey = null },
                            textStyle = EInkTypography.button,
                        )
                        Spacer(modifier = Modifier.weight(1f))
                        BasicText(
                            text = activePicker.title,
                            style = EInkTypography.sectionLabel.copy(color = colors.ink),
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(1.5.dp)
                            .background(colors.ink),
                    )
                    EInkPickerBody(
                        items = activePicker.items,
                        selectedIndex = activePicker.selectedIndex,
                        onSelectIndex = { idx ->
                            activePicker.onSelectIndex(idx)
                            activePickerKey = null
                        },
                        rowMinHeight = 38.dp,
                    )
                }
            }
        } else {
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

                val fontControl: @Composable (Boolean) -> Unit = { _ ->
                    EInkSelectButton(
                        selectedLabel = formatting.fontFamily.displayName,
                        onClick = { activePickerKey = "font" },
                        minHeight = rowMinHeight,
                        textStyle = EInkTypography.caption.copy(
                            fontFamily = fontFamilyFor(formatting.fontFamily),
                            fontWeight = FontWeight.Bold,
                        ),
                        contentDescription = "Font family: ${formatting.fontFamily.displayName}",
                        modifier = Modifier.fillMaxWidth(),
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
                    )
                }

                val alignLabel = if (formatting.justified) "Justified" else "Left"
                val alignControl: @Composable (Boolean) -> Unit = { _ ->
                    EInkSelectButton(
                        selectedLabel = alignLabel,
                        onClick = { activePickerKey = "align" },
                        minHeight = rowMinHeight,
                        textStyle = EInkTypography.caption.copy(fontWeight = FontWeight.Bold),
                        contentDescription = "Text alignment: $alignLabel",
                        modifier = Modifier.fillMaxWidth(),
                    )
                }

                val themeLabel = when (nightModeSetting) {
                    NightModeSetting.AUTO -> "Auto"
                    NightModeSetting.OFF -> "Day"
                    NightModeSetting.ON -> "Night"
                }
                val themeControl: @Composable (Boolean) -> Unit = { _ ->
                    EInkSelectButton(
                        selectedLabel = themeLabel,
                        onClick = { activePickerKey = "theme" },
                        minHeight = rowMinHeight,
                        textStyle = EInkTypography.caption.copy(fontWeight = FontWeight.Bold),
                        contentDescription = "Theme: $themeLabel",
                        modifier = Modifier.fillMaxWidth(),
                    )
                }

                val paginationControl: @Composable (Boolean) -> Unit = { isStacked ->
                    Box(
                        modifier = Modifier.fillMaxWidth(),
                        contentAlignment = if (isStacked) Alignment.CenterStart else Alignment.CenterEnd,
                    ) {
                        EInkSwitch(
                            checked = paginationEnabled,
                            onCheckedChange = onSetPaginationEnabled,
                            minHeight = rowMinHeight,
                            contentDescription = "Pagination",
                        )
                    }
                }

                val layoutLabel = if (formatting.dualPane) "Dual" else "Single"
                val layoutControl: @Composable (Boolean) -> Unit = { _ ->
                    EInkSelectButton(
                        selectedLabel = layoutLabel,
                        onClick = { activePickerKey = "layout" },
                        minHeight = rowMinHeight,
                        textStyle = EInkTypography.caption.copy(fontWeight = FontWeight.Bold),
                        contentDescription = "Page layout: $layoutLabel",
                        modifier = Modifier.fillMaxWidth(),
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

                val density = LocalDensity.current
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
) {
    val colors = EInkTheme.colors
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        EInkButton(
            text = "-",
            contentDescription = decrementDescription,
            onClick = onDecrement,
            enabled = canDecrement,
            minHeight = minHeight,
            borderWidth = 2.dp,
            contentPadding = PaddingValues(horizontal = 8.dp, vertical = 3.dp),
            modifier = Modifier.defaultMinSize(minWidth = 36.dp),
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
            contentPadding = PaddingValues(horizontal = 8.dp, vertical = 3.dp),
            modifier = Modifier.defaultMinSize(minWidth = 36.dp),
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
            Box(modifier = Modifier.fillMaxWidth()) {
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
            Row(modifier = Modifier.weight(1f)) {
                control(false)
            }
        }
    }
}
