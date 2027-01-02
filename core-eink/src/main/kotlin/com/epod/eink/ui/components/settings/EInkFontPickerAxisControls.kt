package com.epod.eink.ui.components

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.disabled
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.epod.eink.ui.font.EInkFontCatalog
import com.epod.eink.ui.font.EInkFontSelection
import com.epod.eink.ui.font.EInkFontWeight
import com.epod.eink.ui.font.EInkFontWidth
import com.epod.eink.ui.font.EInkFontWidthRange
import com.epod.eink.ui.font.rememberResolvedComposeFontFamily
import com.epod.eink.ui.theme.EInkTheme
import com.epod.eink.ui.theme.EInkTypography
import kotlin.math.ceil

internal fun computeAxisControlMinHeightDp(
    baseMinHeightDp: Float,
    fontScale: Float,
): Float {
    val safeBase = baseMinHeightDp.takeIf { it.isFinite() && it > 0f } ?: 32f
    val safeScale = (fontScale.takeIf { it.isFinite() } ?: 1f).coerceIn(1f, 2.0f)
    return maxOf(safeBase, ceil(24f * safeScale + 8f))
}

internal fun computeFontPickerAxisControlMaxWidthDp(fontScale: Float): Float {
    val safeScale = (fontScale.takeIf { it.isFinite() } ?: 1f).coerceIn(1f, 2.0f)
    return minOf(ceil(152f * safeScale), 172f)
}

internal fun shouldUseInlineAxisLabels(
    availableWidthDp: Float,
    fontScale: Float,
): Boolean {
    val safeWidth = availableWidthDp.takeIf { it.isFinite() && it > 0f } ?: return false
    val safeScale = (fontScale.takeIf { it.isFinite() } ?: 1f).coerceIn(1f, 1.25f)
    return safeWidth >= ceil(480f * safeScale)
}

@Composable
internal fun FontPickerHeaderRow(
    title: String,
    onBack: () -> Unit,
    headerHeight: Dp,
    horizontalPadding: Dp,
    backTextStyle: TextStyle,
    minContentHeight: Dp = 32.dp,
    verticalPadding: Dp = 4.dp,
    itemSpacing: Dp = 8.dp,
    shrinkTitleOnLargeScale: Boolean = false,
    trailingContent: (@Composable () -> Unit)? = null,
) {
    val density = LocalDensity.current
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .defaultMinSize(minHeight = headerHeight)
            .padding(horizontal = horizontalPadding, vertical = verticalPadding),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(itemSpacing),
    ) {
        EInkBackButton(
            label = title,
            onClick = onBack,
            textStyle = if (shrinkTitleOnLargeScale && density.fontScale > 1.2f) {
                backTextStyle.copy(fontSize = minOf(backTextStyle.fontSize.value, 14f).sp)
            } else {
                backTextStyle
            },
            modifier = Modifier
                .weight(1f)
                .defaultMinSize(minHeight = minContentHeight),
        )
        if (trailingContent != null) {
            trailingContent()
        }
    }
}

@Composable
internal fun FontPickerAxisRow(
    leftLabel: String,
    rightLabel: String,
    leftControl: @Composable (minHeight: Dp) -> Unit,
    rightControl: @Composable (minHeight: Dp) -> Unit,
    modifier: Modifier = Modifier,
    baseControlMinHeightDp: Float = 30f,
    horizontalPadding: Dp = 12.dp,
    verticalPadding: Dp = 6.dp,
) {
    val fontScale = LocalDensity.current.fontScale
    val slotMinHeight = computeAxisControlMinHeightDp(baseControlMinHeightDp, fontScale).dp
    val controlMaxWidth = computeFontPickerAxisControlMaxWidthDp(fontScale).dp
    BoxWithConstraints(modifier = modifier.fillMaxWidth()) {
        val contentWidth = (maxWidth - horizontalPadding * 2).coerceAtLeast(0.dp)
        if (shouldUseInlineAxisLabels(maxWidth.value, fontScale)) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = horizontalPadding, vertical = verticalPadding),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                FontPickerInlineAxisGroup(
                    label = leftLabel,
                    minHeight = slotMinHeight,
                    controlWidth = controlMaxWidth,
                    control = leftControl,
                )
                FontPickerInlineAxisGroup(
                    label = rightLabel,
                    minHeight = slotMinHeight,
                    controlWidth = controlMaxWidth,
                    control = rightControl,
                )
            }
        } else {
            val colWidth = minOf(((contentWidth - 10.dp) / 2f).coerceAtLeast(0.dp), controlMaxWidth)
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(IntrinsicSize.Min)
                    .padding(horizontal = horizontalPadding, vertical = verticalPadding),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.Top,
            ) {
                FontPickerAxisColumn(
                    label = leftLabel,
                    minHeight = slotMinHeight,
                    modifier = Modifier.width(colWidth),
                    control = leftControl,
                )
                FontPickerAxisColumn(
                    label = rightLabel,
                    minHeight = slotMinHeight,
                    modifier = Modifier.width(colWidth),
                    control = rightControl,
                )
            }
        }
    }
}

@Composable
private fun FontPickerInlineAxisGroup(
    label: String,
    minHeight: Dp,
    controlWidth: Dp,
    control: @Composable (minHeight: Dp) -> Unit,
) {
    val colors = EInkTheme.colors
    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        BasicText(
            text = label,
            style = EInkTypography.sectionLabel.copy(color = colors.inkSecondary),
            maxLines = 1,
            softWrap = false,
        )
        Box(modifier = Modifier.width(controlWidth)) {
            control(minHeight)
        }
    }
}

@Composable
internal fun FontPickerAxisColumn(
    label: String,
    minHeight: Dp,
    modifier: Modifier = Modifier,
    control: @Composable (minHeight: Dp) -> Unit,
) {
    val colors = EInkTheme.colors
    Column(
        modifier = modifier,
        verticalArrangement = Arrangement.spacedBy(3.dp),
    ) {
        BasicText(
            text = label,
            style = EInkTypography.sectionLabel.copy(color = colors.inkSecondary),
            maxLines = 1,
            softWrap = false,
        )
        control(minHeight)
    }
}

@Composable
private fun rememberFontWeightAaFontFamily(): FontFamily? {
    val interFamily = remember { EInkFontCatalog.findById("inter") }
    return if (interFamily != null) {
        rememberResolvedComposeFontFamily(
            family = interFamily,
            preferredWeight = EInkFontWeight.REGULAR,
        )
    } else {
        EInkTypography.button.fontFamily
    }
}

@Composable
private fun FontWeightAaSampleText(
    fontFamily: FontFamily?,
    visualFontWeight: FontWeight,
    color: Color,
) {
    BasicText(
        text = "Aa",
        style = EInkTypography.button.copy(
            fontFamily = fontFamily,
            fontWeight = visualFontWeight,
            fontSize = 14.sp,
            lineHeight = 18.sp,
            color = color,
            textAlign = TextAlign.Center,
        ),
        maxLines = 1,
        softWrap = false,
    )
}

@Composable
internal fun FontWeightDisabledBox(
    contentDescription: String,
    minHeight: Dp,
    modifier: Modifier = Modifier,
) {
    val colors = EInkTheme.colors
    val aaFontFamily = rememberFontWeightAaFontFamily()
    Box(
        modifier = modifier
            .fillMaxWidth()
            .defaultMinSize(minHeight = minHeight)
            .clip(EInkButtonShape)
            .background(Color.Transparent, EInkButtonShape)
            .border(width = 1.dp, color = colors.borderDisabled, shape = EInkButtonShape)
            .semantics(mergeDescendants = true) {
                this.contentDescription = contentDescription
                disabled()
            }
            .padding(horizontal = 4.dp, vertical = 4.dp),
        contentAlignment = Alignment.Center,
    ) {
        FontWeightAaSampleText(
            fontFamily = aaFontFamily,
            visualFontWeight = FontWeight.Light,
            color = colors.inkDisabled,
        )
    }
}

private data class FontWeightAaOption(
    val weight: EInkFontWeight,
    val contentDescription: String,
    val visualFontWeight: FontWeight,
)

@Composable
internal fun FontWeightAaToggle(
    weight: EInkFontWeight,
    weightOptions: List<EInkFontWeight>,
    onToggleWeight: (EInkFontWeight) -> Unit,
    minHeight: Dp,
    modifier: Modifier = Modifier,
) {
    val aaFontFamily = rememberFontWeightAaFontFamily()
    val options = remember(weightOptions) {
        weightOptions.map { optionWeight ->
            val visualWeight = when (optionWeight) {
                EInkFontWeight.REGULAR -> FontWeight.Light
                EInkFontWeight.MEDIUM -> FontWeight.Medium
                EInkFontWeight.SEMIBOLD -> FontWeight.Bold
            }
            FontWeightAaOption(
                weight = optionWeight,
                contentDescription = "Weight: ${optionWeight.displayName}",
                visualFontWeight = visualWeight,
            )
        }
    }
    val selectedIndex = weightOptions.indexOf(weight).takeIf { it >= 0 } ?: 0
    EInkSegmentedToggleFrame(
        options = options,
        selectedIndex = selectedIndex,
        onSelect = { idx ->
            options.getOrNull(idx)?.let { onToggleWeight(it.weight) }
        },
        modifier = modifier.fillMaxWidth(),
        minHeight = minHeight,
        horizontalPadding = 2.dp,
        useEqualWeights = true,
        shape = EInkButtonShape,
        contentDescriptionFor = { it.contentDescription },
    ) { option, fgColor ->
        FontWeightAaSampleText(
            fontFamily = aaFontFamily,
            visualFontWeight = option.visualFontWeight,
            color = fgColor,
        )
    }
}

@Composable
internal fun FontWidthAxisControl(
    widthRange: EInkFontWidthRange?,
    selection: EInkFontSelection,
    onSelect: (EInkFontSelection) -> Unit,
    minHeight: Dp,
) {
    if (widthRange != null) {
        val effectivePercent = widthRange.effectivePercent(selection.widthPercent)
        val isAtDefault = effectivePercent == widthRange.defaultPercent
        FontCompactPercentStepper(
            valueText = EInkFontWidth.formatPercent(effectivePercent),
            decrementContentDescription = "Decrease font width",
            incrementContentDescription = "Increase font width",
            canDecrement = effectivePercent > widthRange.minPercent,
            canIncrement = effectivePercent < widthRange.maxPercent,
            onDecrement = {
                onSelect(
                    selection.copy(
                        widthPercent = widthRange.stepPercent(effectivePercent, -1),
                    ),
                )
            },
            onIncrement = {
                onSelect(
                    selection.copy(
                        widthPercent = widthRange.stepPercent(effectivePercent, 1),
                    ),
                )
            },
            minHeight = minHeight,
            resetContentDescription = "Reset font width to ${widthRange.defaultPercent}%",
            canReset = !isAtDefault,
            onReset = { onSelect(selection.copy(widthPercent = null)) },
        )
    } else {
        FontCompactPercentStepper(
            valueText = "N/A",
            decrementContentDescription = "Decrease font width",
            incrementContentDescription = "Increase font width",
            canDecrement = false,
            canIncrement = false,
            onDecrement = {},
            onIncrement = {},
            minHeight = minHeight,
            enabled = false,
            valueContentDescription = "Font width: Not available",
        )
    }
}

@Composable
internal fun FontCompactPercentStepper(
    valueText: String,
    decrementContentDescription: String,
    incrementContentDescription: String,
    canDecrement: Boolean,
    canIncrement: Boolean,
    onDecrement: () -> Unit,
    onIncrement: () -> Unit,
    minHeight: Dp,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    valueContentDescription: String? = null,
    resetContentDescription: String? = null,
    canReset: Boolean = false,
    onReset: (() -> Unit)? = null,
) {
    val colors = EInkTheme.colors
    val style = EInkTheme.style
    val borderWidth = if (enabled) style.controlBorderWidth else 1.dp
    val borderColor = if (enabled) colors.border else colors.borderDisabled
    val bg = if (enabled && style.isTonal) colors.surfaceElevated else Color.Transparent
    val dividerColor = when {
        !enabled -> colors.borderDisabled
        style.isTonal -> colors.divider
        else -> colors.border
    }

    Row(
        modifier = modifier
            .fillMaxWidth()
            .height(IntrinsicSize.Min)
            .defaultMinSize(minHeight = minHeight)
            .clip(EInkButtonShape)
            .background(bg, EInkButtonShape)
            .border(width = borderWidth, color = borderColor, shape = EInkButtonShape),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(
            modifier = Modifier
                .width(minHeight)
                .fillMaxHeight()
                .defaultMinSize(minWidth = minHeight, minHeight = minHeight)
                .eInkClickable(
                    enabled = enabled && canDecrement,
                    role = Role.Button,
                    contentDescription = decrementContentDescription,
                    onClick = onDecrement,
                ),
            contentAlignment = Alignment.Center,
        ) {
            BasicText(
                text = "-",
                style = EInkTypography.button.copy(
                    color = if (enabled && canDecrement) colors.ink else colors.inkDisabled,
                    textAlign = TextAlign.Center,
                ),
                maxLines = 1,
                softWrap = false,
            )
        }
        Box(
            modifier = Modifier
                .fillMaxHeight()
                .width(1.dp)
                .background(dividerColor),
        )
        val valueModifier = Modifier
            .weight(1f)
            .fillMaxHeight()
            .defaultMinSize(minHeight = minHeight)
            .let { base ->
                if (onReset != null && resetContentDescription != null) {
                    base.eInkClickable(
                        enabled = enabled && canReset,
                        role = Role.Button,
                        contentDescription = resetContentDescription,
                        onClick = onReset,
                    )
                } else if (valueContentDescription != null) {
                    base.semantics(mergeDescendants = true) {
                        this.contentDescription = valueContentDescription
                        if (!enabled) disabled()
                    }
                } else {
                    base
                }
            }
        Box(
            modifier = valueModifier,
            contentAlignment = Alignment.Center,
        ) {
            BasicText(
                text = valueText,
                style = EInkTypography.button.copy(
                    color = if (enabled) colors.ink else colors.inkDisabled,
                    textAlign = TextAlign.Center,
                    fontFeatureSettings = "tnum",
                ),
                maxLines = 1,
                softWrap = false,
            )
        }
        Box(
            modifier = Modifier
                .fillMaxHeight()
                .width(1.dp)
                .background(dividerColor),
        )
        Box(
            modifier = Modifier
                .width(minHeight)
                .fillMaxHeight()
                .defaultMinSize(minWidth = minHeight, minHeight = minHeight)
                .eInkClickable(
                    enabled = enabled && canIncrement,
                    role = Role.Button,
                    contentDescription = incrementContentDescription,
                    onClick = onIncrement,
                ),
            contentAlignment = Alignment.Center,
        ) {
            BasicText(
                text = "+",
                style = EInkTypography.button.copy(
                    color = if (enabled && canIncrement) colors.ink else colors.inkDisabled,
                    textAlign = TextAlign.Center,
                ),
                maxLines = 1,
                softWrap = false,
            )
        }
    }
}
