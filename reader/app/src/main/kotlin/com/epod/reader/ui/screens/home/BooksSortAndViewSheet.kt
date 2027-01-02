package com.epod.reader.ui.screens

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.RectangleShape
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import com.epod.eink.ui.components.EInkDivider
import com.epod.eink.ui.components.EInkDropdownSettingRow
import com.epod.eink.ui.components.EInkIconSegmentedOption
import com.epod.eink.ui.components.EInkIconSegmentedToggle
import com.epod.eink.ui.components.EInkPickerHost
import com.epod.eink.ui.components.EInkSettingRow
import com.epod.eink.ui.components.EInkSheetHandle
import com.epod.eink.ui.components.EInkSwitchSettingRow
import com.epod.eink.ui.components.rememberResponsiveUiSpacing
import com.epod.eink.ui.theme.EInkTheme
import com.epod.eink.ui.theme.NightModeSetting
import com.epod.reader.data.db.BookSortOption
import com.epod.reader.data.db.BookViewMode
import com.epod.reader.ui.components.CompactGridViewGlyph
import com.epod.reader.ui.components.LargeGridViewGlyph
import com.epod.reader.ui.components.ListViewGlyph

@Composable
internal fun BooksSortAndViewSheet(
    sortOption: BookSortOption,
    viewMode: BookViewMode,
    pinReadingFirst: Boolean,
    stackSeries: Boolean,
    onSelectSortOption: (BookSortOption) -> Unit,
    onSelectViewMode: (BookViewMode) -> Unit,
    onSetPinReadingFirst: (Boolean) -> Unit,
    onSetStackSeries: (Boolean) -> Unit,
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier,
    hostedInSheet: Boolean = false,
) {
    val colors = EInkTheme.colors
    val style = EInkTheme.style
    val uiSpacing = rememberResponsiveUiSpacing()
    if (!hostedInSheet) {
        BackHandler(enabled = true, onBack = onDismiss)
    }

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
    val sheetColumn: @Composable (Modifier) -> Unit = { colMod ->
        Column(
            modifier = colMod
                .widthIn(max = if (uiSpacing.isExpanded) 720.dp else 680.dp)
                .fillMaxWidth()
                .then(sheetShadowModifier)
                .background(sheetBg, sheetShape)
                .pointerInput(Unit) {
                    detectTapGestures { /* Consume taps inside sheet */ }
                },
        ) {
            if (style.isTonal) {
                EInkSheetHandle()
            } else {
                EInkDivider(thickness = style.barDividerWidth)
            }
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .verticalScroll(rememberScrollState())
                    .padding(
                        horizontal = uiSpacing.sheetHorizontalPaddingDp,
                        vertical = uiSpacing.sheetVerticalPaddingDp,
                    ),
                verticalArrangement = Arrangement.spacedBy(uiSpacing.sectionSpacingDp),
            ) {
                EInkDropdownSettingRow(
                    pickerId = "books_sort_option",
                    title = "SORT BY",
                    pickerTitle = "Sort Books",
                    options = BookSortOption.entries,
                    selectedOption = sortOption,
                    optionLabel = { it.label },
                    onSelectOption = onSelectSortOption,
                    pageSize = BookSortOption.entries.size,
                    minControlWidth = 132.dp,
                    maxControlWidth = 172.dp,
                )

                EInkSettingRow(
                    title = "VIEW",
                    minControlWidth = 132.dp,
                    maxControlWidth = 172.dp,
                ) {
                    EInkIconSegmentedToggle(
                        options = BookViewMode.entries.map { mode ->
                            EInkIconSegmentedOption(
                                contentDescription = mode.label,
                                icon = { fgColor ->
                                    when (mode) {
                                        BookViewMode.GRID_3 -> CompactGridViewGlyph(color = fgColor)
                                        BookViewMode.GRID -> LargeGridViewGlyph(color = fgColor)
                                        BookViewMode.LIST -> ListViewGlyph(color = fgColor)
                                    }
                                },
                            )
                        },
                        selectedIndex = BookViewMode.entries.indexOf(viewMode).coerceAtLeast(0),
                        onSelect = { idx ->
                            BookViewMode.entries.getOrNull(idx)?.let(onSelectViewMode)
                        },
                        minHeight = 36.dp,
                        modifier = Modifier.fillMaxWidth(),
                    )
                }

                EInkSwitchSettingRow(
                    title = "PIN READING FIRST",
                    checked = pinReadingFirst,
                    onCheckedChange = onSetPinReadingFirst,
                    minHeight = 36.dp,
                    contentDescription = "Pin Reading First",
                )

                EInkSwitchSettingRow(
                    title = "STACK SERIES",
                    checked = stackSeries,
                    onCheckedChange = onSetStackSeries,
                    minHeight = 36.dp,
                    contentDescription = "Stack Series",
                )
            }
        }
    }

    if (hostedInSheet) {
        sheetColumn(modifier)
    } else {
        Box(
            modifier = modifier
                .fillMaxSize()
                .background(colors.scrim)
                .pointerInput(Unit) {
                    detectTapGestures { onDismiss() }
                },
            contentAlignment = Alignment.BottomCenter,
        ) {
            sheetColumn(Modifier)
        }
    }
}

@Preview(widthDp = 320, heightDp = 533, showBackground = true)
@Composable
internal fun BooksSortAndViewSheetKompaktPreview() {
    EInkTheme(nightModeSetting = NightModeSetting.OFF) {
        EInkPickerHost {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .background(EInkTheme.colors.background),
            ) {
                BooksSortAndViewSheet(
                    sortOption = BookSortOption.RECENT_ACTIVITY,
                    viewMode = BookViewMode.GRID,
                    pinReadingFirst = true,
                    stackSeries = true,
                    onSelectSortOption = {},
                    onSelectViewMode = {},
                    onSetPinReadingFirst = {},
                    onSetStackSeries = {},
                    onDismiss = {},
                )
            }
        }
    }
}
