package com.epod.eink.ui.components

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.RectangleShape
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.epod.eink.ui.font.EInkFontCatalog
import com.epod.eink.ui.font.EInkFontFamily
import com.epod.eink.ui.font.EInkFontSelection
import com.epod.eink.ui.font.EInkFontWeight
import com.epod.eink.ui.theme.EInkTheme
import com.epod.eink.ui.theme.EInkTypography

fun formatReaderFontTitle(tabName: String): String {
    val cleaned = tabName.trim().ifEmpty { "Reading" }
    return "Font ($cleaned)"
}

internal fun availableCompactFontWeights(activeFont: EInkFontFamily): List<EInkFontWeight> = buildList(3) {
    add(EInkFontWeight.REGULAR)
    if (activeFont.supportsMedium) add(EInkFontWeight.MEDIUM)
    if (activeFont.supportsSemiBold) add(EInkFontWeight.SEMIBOLD)
}

internal fun shouldShowCompactFontWeightToggle(activeFont: EInkFontFamily): Boolean =
    availableCompactFontWeights(activeFont).size > 1

/**
 * Compact in-place Reader font picker sheet (`FormattingSheet -> FONT`), wrapping content height
 * up to [maxSheetHeight] so live reading text remains visible above.
 */
@Composable
fun EInkCompactFontPickerSheet(
    title: String,
    selection: EInkFontSelection,
    userFonts: List<EInkFontFamily>,
    onSelect: (EInkFontSelection) -> Unit,
    onBack: () -> Unit,
    modifier: Modifier = Modifier,
    fallbackId: String = EInkFontCatalog.DEFAULT_READING_FONT_ID,
    horizontalCutoutInset: Dp = 0.dp,
    nonEInkMode: Boolean = EInkTheme.style.isTonal,
    maxSheetHeight: Dp? = null,
    hostedInSheet: Boolean = false,
) {
    val colors = EInkTheme.colors
    val style = EInkTheme.style
    val sheetShape = if (style.isTonal) RoundedCornerShape(topStart = 16.dp, topEnd = 16.dp) else RectangleShape
    val sheetBg = if (style.isTonal) colors.surfaceElevated else colors.surface
    val shadowTint = colors.shadowTint()
    val sheetShadowModifier = if (style.overlayShadowElevation > 0.dp) {
        Modifier.shadow(
            elevation = style.overlayShadowElevation,
            shape = sheetShape,
            clip = false,
            ambientColor = shadowTint,
            spotColor = shadowTint,
        )
    } else {
        Modifier
    }
    BackHandler(enabled = LocalEInkRouteActive.current, onBack = onBack)

    val resolvedActiveFont = remember(selection.fontId, userFonts, fallbackId) {
        EInkFontCatalog.resolveSelectableOrFallback(
            fontId = selection.fontId,
            userFonts = userFonts,
            fallbackId = fallbackId,
        )
    }

    val baseModifier = if (maxSheetHeight != null) {
        modifier
            .fillMaxWidth()
            .heightIn(max = maxSheetHeight)
    } else {
        modifier.fillMaxWidth()
    }
    val sheetMaxWidth = if (hostedInSheet) {
        modifier.fillMaxWidth()
    } else {
        baseModifier
            .then(sheetShadowModifier)
            .background(sheetBg, sheetShape)
    }

    BoxWithConstraints(
        modifier = if (hostedInSheet) baseModifier else sheetMaxWidth,
        contentAlignment = Alignment.TopCenter,
    ) {
        val effectiveWidth = (maxWidth - horizontalCutoutInset * 2).coerceAtLeast(0.dp)
        val uiSpacing = rememberResponsiveUiSpacing(viewportWidthDp = effectiveWidth)
        val sheetHorizPad = if (uiSpacing.isExpanded) uiSpacing.sheetHorizontalPaddingDp else 12.dp
        val headerHorizPad = if (uiSpacing.isExpanded) uiSpacing.sheetHorizontalPaddingDp else 10.dp
        val rowHorizPad = if (uiSpacing.isExpanded) uiSpacing.sheetHorizontalPaddingDp else 14.dp
        val contentMaxWidth = if (uiSpacing.isExpanded) 720.dp else 680.dp

        Column(
            modifier = Modifier.fillMaxWidth(),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            if (style.isTonal) {
                EInkSheetHandle()
            } else {
                EInkDivider(thickness = style.barDividerWidth)
            }
            Column(
                modifier = Modifier
                    .widthIn(max = contentMaxWidth)
                    .fillMaxWidth()
                    .padding(horizontal = horizontalCutoutInset),
            ) {
                FontPickerHeaderRow(
                    title = title,
                    onBack = onBack,
                    headerHeight = if (uiSpacing.isExpanded) 44.dp else 36.dp,
                    minContentHeight = if (uiSpacing.isExpanded) 36.dp else 30.dp,
                    horizontalPadding = headerHorizPad,
                    verticalPadding = if (uiSpacing.isExpanded) 6.dp else 4.dp,
                    itemSpacing = uiSpacing.buttonSpacingDp,
                    backTextStyle = EInkTypography.button,
                    shrinkTitleOnLargeScale = true,
                )
                EInkDivider(thickness = 1.dp)

                val weightOptions = availableCompactFontWeights(resolvedActiveFont)
                val widthRange = resolvedActiveFont.widthRange
                FontPickerAxisRow(
                    leftLabel = "WEIGHT",
                    rightLabel = "WIDTH",
                    baseControlMinHeightDp = if (uiSpacing.isExpanded) 36f else 32f,
                    horizontalPadding = sheetHorizPad,
                    verticalPadding = if (uiSpacing.isExpanded) 10.dp else 6.dp,
                    leftControl = { minHeight ->
                        if (weightOptions.size > 1) {
                            FontWeightAaToggle(
                                weight = resolvedActiveFont.effectiveWeight(selection.weight),
                                weightOptions = weightOptions,
                                onToggleWeight = { nextWeight ->
                                    onSelect(selection.copy(weight = nextWeight))
                                },
                                minHeight = minHeight,
                            )
                        } else {
                            FontWeightDisabledBox(
                                contentDescription = "Font weight: Not available",
                                minHeight = minHeight,
                            )
                        }
                    },
                    rightControl = { minHeight ->
                        FontWidthAxisControl(
                            widthRange = widthRange,
                            selection = selection,
                            onSelect = onSelect,
                            minHeight = minHeight,
                        )
                    },
                )
                EInkDivider(thickness = 1.dp)

                if (maxSheetHeight != null) {
                    FontPickerGroupedList(
                        userFonts = userFonts,
                        activeFontId = resolvedActiveFont.id,
                        preferredWeight = selection.weight,
                        preferredWidthPercent = selection.widthPercent,
                        nonEInkMode = nonEInkMode,
                        useViewportConstraints = true,
                        basePagedRowHeightDp = if (uiSpacing.isExpanded) 38f else 34f,
                        baseScrollRowHeightDp = if (uiSpacing.isExpanded) 42f else 38f,
                        minRowsPerPage = 1,
                        rowHorizontalPadding = rowHorizPad,
                        onSelectFont = { font ->
                            onSelect(selection.copy(fontId = font.id))
                        },
                        modifier = Modifier
                            .weight(1f, fill = false)
                            .fillMaxWidth(),
                        fillAvailableHeight = false,
                    )
                } else {
                    FontPickerGroupedList(
                        userFonts = userFonts,
                        activeFontId = resolvedActiveFont.id,
                        preferredWeight = selection.weight,
                        preferredWidthPercent = selection.widthPercent,
                        nonEInkMode = nonEInkMode,
                        useViewportConstraints = false,
                        basePagedRowHeightDp = COMPACT_PICKER_ROW_HEIGHT_DP,
                        baseScrollRowHeightDp = 36f,
                        minRowsPerPage = COMPACT_PICKER_ROWS_PER_PAGE,
                        rowHorizontalPadding = rowHorizPad,
                        onSelectFont = { font ->
                            onSelect(selection.copy(fontId = font.id))
                        },
                        unconstrainedScrollMaxHeight = 200.dp,
                        modifier = Modifier.fillMaxWidth(),
                        fillAvailableHeight = false,
                    )
                }
            }
        }
    }
}
