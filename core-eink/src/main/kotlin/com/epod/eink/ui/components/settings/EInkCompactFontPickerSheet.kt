package com.epod.eink.ui.components

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.RectangleShape
import androidx.compose.ui.platform.LocalDensity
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
    var selectedCategory by remember {
        mutableStateOf(EInkFontCatalog.selectableCategoryFor(resolvedActiveFont))
    }
    var hasSwitchedCategory by remember { mutableStateOf(false) }

    val categoryFonts = remember(selectedCategory, userFonts) {
        EInkFontCatalog.fontsForCategory(selectedCategory, userFonts)
    }

    val baseModifier = if (maxSheetHeight != null) {
        modifier
            .fillMaxWidth()
            .heightIn(max = maxSheetHeight)
    } else {
        modifier.fillMaxWidth()
    }
    val outerModifier = if (hostedInSheet) {
        baseModifier
    } else {
        baseModifier
            .then(sheetShadowModifier)
            .background(sheetBg, sheetShape)
    }

    Column(
        modifier = outerModifier,
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        if (style.isTonal) {
            EInkSheetHandle()
        } else {
            EInkDivider(thickness = style.barDividerWidth)
        }
        Column(
            modifier = Modifier
                .widthIn(max = 680.dp)
                .fillMaxWidth()
                .padding(horizontal = horizontalCutoutInset),
        ) {
            val density = LocalDensity.current
            val headerToggleMinWidth = computeFontPickerWeightToggleMinWidthDp(
                fontScale = density.fontScale,
                optionCount = EInkFontCatalog.selectableCategories.size,
            ).dp
            FontPickerHeaderRow(
                title = title,
                onBack = onBack,
                headerHeight = 36.dp,
                minContentHeight = 30.dp,
                horizontalPadding = 10.dp,
                backTextStyle = EInkTypography.button,
                shrinkTitleOnLargeScale = true,
                trailingContent = {
                    FontCategoryToggle(
                        selectedCategory = selectedCategory,
                        onSelectCategory = { nextCategory ->
                            if (nextCategory != selectedCategory) {
                                hasSwitchedCategory = true
                                selectedCategory = nextCategory
                            }
                        },
                        minHeight = 30.dp,
                        horizontalPadding = 8.dp,
                        useEqualWeights = true,
                        textStyle = EInkTypography.caption,
                        modifier = Modifier
                            .widthIn(min = headerToggleMinWidth)
                            .width(IntrinsicSize.Max),
                    )
                },
            )
            EInkDivider(thickness = 1.dp)

            val weightOptions = availableCompactFontWeights(resolvedActiveFont)
            val showWeightRow = weightOptions.size > 1
            val widthRange = resolvedActiveFont.widthRange
            if (showWeightRow || widthRange != null) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 12.dp, vertical = 4.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    if (showWeightRow) {
                        FontWeightToggleRow(
                            weight = resolvedActiveFont.effectiveWeight(selection.weight),
                            weightOptions = weightOptions,
                            onToggleWeight = { nextWeight ->
                                onSelect(selection.copy(weight = nextWeight))
                            },
                            minHeight = 30.dp,
                        )
                    }
                    if (widthRange != null) {
                        FontWidthStepperRow(
                            widthRange = widthRange,
                            widthPercent = selection.widthPercent,
                            onSelectWidthPercent = { nextWidth ->
                                onSelect(selection.copy(widthPercent = nextWidth))
                            },
                            minHeight = 30.dp,
                        )
                    }
                }
                EInkDivider(thickness = 1.dp)
            }

            if (maxSheetHeight != null) {
                FontPickerCategoryList(
                    categoryFonts = categoryFonts,
                    selectedCategory = selectedCategory,
                    activeFontId = resolvedActiveFont.id,
                    hasSwitchedCategory = hasSwitchedCategory,
                    preferredWeight = selection.weight,
                    preferredWidthPercent = selection.widthPercent,
                    nonEInkMode = nonEInkMode,
                    useViewportConstraints = true,
                    basePagedRowHeightDp = 34f,
                    baseScrollRowHeightDp = 38f,
                    minRowsPerPage = 1,
                    onSelectFont = { font ->
                        onSelect(selection.copy(fontId = font.id))
                    },
                    modifier = Modifier
                        .weight(1f, fill = false)
                        .fillMaxWidth(),
                    fillAvailableHeight = false,
                )
            } else {
                FontPickerCategoryList(
                    categoryFonts = categoryFonts,
                    selectedCategory = selectedCategory,
                    activeFontId = resolvedActiveFont.id,
                    hasSwitchedCategory = hasSwitchedCategory,
                    preferredWeight = selection.weight,
                    preferredWidthPercent = selection.widthPercent,
                    nonEInkMode = nonEInkMode,
                    useViewportConstraints = false,
                    basePagedRowHeightDp = COMPACT_PICKER_ROW_HEIGHT_DP,
                    baseScrollRowHeightDp = 36f,
                    minRowsPerPage = COMPACT_PICKER_ROWS_PER_PAGE,
                    onSelectFont = { font ->
                        onSelect(selection.copy(fontId = font.id))
                    },
                    unconstrainedScrollMaxHeight = 196.dp,
                    modifier = Modifier.fillMaxWidth(),
                    fillAvailableHeight = false,
                )
            }
        }
    }
}
