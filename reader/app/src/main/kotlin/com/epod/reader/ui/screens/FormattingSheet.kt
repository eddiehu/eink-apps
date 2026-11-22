package com.epod.reader.ui.screens

import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import com.epod.reader.data.AppPreferences
import com.epod.reader.engine.MarginPreset
import com.epod.reader.engine.ReaderFontFamily
import com.epod.reader.engine.ReaderFormatting
import com.epod.eink.ui.components.EInkButton
import com.epod.eink.ui.components.EInkDivider
import com.epod.eink.ui.components.EInkSegmentedToggle
import com.epod.eink.ui.theme.EInkTheme
import com.epod.eink.ui.theme.EInkTypography
import com.epod.eink.ui.theme.NightModeSetting

@Composable
fun FormattingSheet(
    formatting: ReaderFormatting,
    nightModeSetting: NightModeSetting,
    nonEInkMode: Boolean = false,
    paginationEnabled: Boolean = true,
    onSetFontFamily: (ReaderFontFamily) -> Unit,
    onSetFontSizeSp: (Int) -> Unit,
    onSetLineHeightMultiplier: (Float) -> Unit,
    onSetMarginPreset: (MarginPreset) -> Unit,
    onSetJustified: (Boolean) -> Unit,
    onSetNightModeSetting: (NightModeSetting) -> Unit,
    onSetPaginationEnabled: (Boolean) -> Unit = {},
    modifier: Modifier = Modifier,
) {
    val colors = EInkTheme.colors

    Column(
        modifier = modifier
            .fillMaxWidth()
            .background(colors.background)
            .pointerInput(Unit) {
                detectTapGestures { /* Consume taps inside formatting sheet */ }
            },
    ) {
        EInkDivider(thickness = 2.dp)
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 12.dp, vertical = 10.dp),
            verticalArrangement = Arrangement.spacedBy(7.dp),
        ) {
            // Font family
            FormattingRow(label = "FONT") {
                EInkSegmentedToggle(
                    options = listOf("Serif", "Sans", "Mono"),
                    selectedIndex = when (formatting.fontFamily) {
                        ReaderFontFamily.SERIF -> 0
                        ReaderFontFamily.SANS -> 1
                        ReaderFontFamily.MONO -> 2
                    },
                    onSelect = { idx ->
                        onSetFontFamily(
                            when (idx) {
                                1 -> ReaderFontFamily.SANS
                                2 -> ReaderFontFamily.MONO
                                else -> ReaderFontFamily.SERIF
                            },
                        )
                    },
                    minHeight = 32.dp,
                    textStyle = EInkTypography.caption.copy(fontWeight = FontWeight.Bold),
                    modifier = Modifier.fillMaxWidth(),
                )
            }

            // Font size (14sp..26sp, step 2)
            FormattingRow(label = "SIZE") {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    EInkButton(
                        text = "-",
                        contentDescription = "Decrease font size",
                        onClick = { onSetFontSizeSp(formatting.fontSizeSp - 2) },
                        enabled = formatting.fontSizeSp > AppPreferences.MIN_FONT_SIZE_SP,
                        minHeight = 32.dp,
                        borderWidth = 2.dp,
                        contentPadding = PaddingValues(horizontal = 14.dp, vertical = 4.dp),
                        modifier = Modifier.defaultMinSize(minWidth = 48.dp),
                    )
                    BasicText(
                        text = "${formatting.fontSizeSp}sp",
                        style = EInkTypography.button.copy(
                            color = colors.ink,
                            textAlign = TextAlign.Center,
                            fontFeatureSettings = "tnum",
                        ),
                        modifier = Modifier.weight(1f),
                    )
                    EInkButton(
                        text = "+",
                        contentDescription = "Increase font size",
                        onClick = { onSetFontSizeSp(formatting.fontSizeSp + 2) },
                        enabled = formatting.fontSizeSp < AppPreferences.MAX_FONT_SIZE_SP,
                        minHeight = 32.dp,
                        borderWidth = 2.dp,
                        contentPadding = PaddingValues(horizontal = 14.dp, vertical = 4.dp),
                        modifier = Modifier.defaultMinSize(minWidth = 48.dp),
                    )
                }
            }

            // Line spacing (1.0x..2.0x, step 0.1x)
            FormattingRow(label = "SPACING") {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    EInkButton(
                        text = "-",
                        contentDescription = "Decrease line spacing",
                        onClick = {
                            onSetLineHeightMultiplier(
                                ReaderFormatting.stepLineHeight(formatting.lineHeightMultiplier, -1),
                            )
                        },
                        enabled = formatting.lineHeightMultiplier > AppPreferences.MIN_LINE_HEIGHT + 0.01f,
                        minHeight = 32.dp,
                        borderWidth = 2.dp,
                        contentPadding = PaddingValues(horizontal = 14.dp, vertical = 4.dp),
                        modifier = Modifier.defaultMinSize(minWidth = 48.dp),
                    )
                    BasicText(
                        text = ReaderFormatting.formatLineHeight(formatting.lineHeightMultiplier),
                        style = EInkTypography.button.copy(
                            color = colors.ink,
                            textAlign = TextAlign.Center,
                            fontFeatureSettings = "tnum",
                        ),
                        modifier = Modifier.weight(1f),
                    )
                    EInkButton(
                        text = "+",
                        contentDescription = "Increase line spacing",
                        onClick = {
                            onSetLineHeightMultiplier(
                                ReaderFormatting.stepLineHeight(formatting.lineHeightMultiplier, 1),
                            )
                        },
                        enabled = formatting.lineHeightMultiplier < AppPreferences.MAX_LINE_HEIGHT - 0.01f,
                        minHeight = 32.dp,
                        borderWidth = 2.dp,
                        contentPadding = PaddingValues(horizontal = 14.dp, vertical = 4.dp),
                        modifier = Modifier.defaultMinSize(minWidth = 48.dp),
                    )
                }
            }

            // Margins
            FormattingRow(label = "MARGINS") {
                EInkSegmentedToggle(
                    options = listOf("S", "M", "L"),
                    selectedIndex = when (formatting.marginPreset) {
                        MarginPreset.SMALL -> 0
                        MarginPreset.MEDIUM -> 1
                        MarginPreset.LARGE -> 2
                    },
                    onSelect = { idx ->
                        onSetMarginPreset(
                            when (idx) {
                                0 -> MarginPreset.SMALL
                                2 -> MarginPreset.LARGE
                                else -> MarginPreset.MEDIUM
                            },
                        )
                    },
                    minHeight = 32.dp,
                    textStyle = EInkTypography.caption.copy(fontWeight = FontWeight.Bold),
                    modifier = Modifier.fillMaxWidth(),
                )
            }

            // Alignment
            FormattingRow(label = "ALIGN") {
                EInkSegmentedToggle(
                    options = listOf("Justified", "Left"),
                    selectedIndex = if (formatting.justified) 0 else 1,
                    onSelect = { idx -> onSetJustified(idx == 0) },
                    minHeight = 32.dp,
                    textStyle = EInkTypography.caption.copy(fontWeight = FontWeight.Bold),
                    modifier = Modifier.fillMaxWidth(),
                )
            }

            // Theme
            FormattingRow(label = "THEME") {
                EInkSegmentedToggle(
                    options = listOf("Auto", "Day", "Night"),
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
                    minHeight = 32.dp,
                    textStyle = EInkTypography.caption.copy(fontWeight = FontWeight.Bold),
                    modifier = Modifier.fillMaxWidth(),
                )
            }

            if (nonEInkMode) {
                FormattingRow(label = "PAGINATION") {
                    EInkSegmentedToggle(
                        options = listOf("Off", "On"),
                        selectedIndex = if (paginationEnabled) 1 else 0,
                        onSelect = { idx -> onSetPaginationEnabled(idx == 1) },
                        minHeight = 32.dp,
                        textStyle = EInkTypography.caption.copy(fontWeight = FontWeight.Bold),
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
            }
        }
    }
}

@Composable
private fun FormattingRow(
    label: String,
    control: @Composable () -> Unit,
) {
    val colors = EInkTheme.colors
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        BasicText(
            text = label,
            style = EInkTypography.sectionLabel.copy(color = colors.ink),
            modifier = Modifier.defaultMinSize(minWidth = 78.dp),
        )
        Row(modifier = Modifier.weight(1f)) {
            control()
        }
    }
}
