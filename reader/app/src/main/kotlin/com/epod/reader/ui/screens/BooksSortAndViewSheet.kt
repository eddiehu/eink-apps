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
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import com.epod.eink.ui.components.EInkDivider
import com.epod.eink.ui.components.EInkDropdownSettingRow
import com.epod.eink.ui.components.EInkPickerHost
import com.epod.eink.ui.components.EInkSegmentedToggle
import com.epod.eink.ui.components.EInkSettingRow
import com.epod.eink.ui.components.EInkSwitchSettingRow
import com.epod.eink.ui.theme.EInkTheme
import com.epod.eink.ui.theme.EInkTypography
import com.epod.eink.ui.theme.NightModeSetting
import com.epod.reader.data.BookSortOption
import com.epod.reader.data.BookViewMode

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
    if (!hostedInSheet) {
        BackHandler(enabled = true, onBack = onDismiss)
    }

    val sheetColumn: @Composable (Modifier) -> Unit = { colMod ->
        Column(
            modifier = colMod
                .widthIn(max = 680.dp)
                .fillMaxWidth()
                .background(colors.surface)
                .pointerInput(Unit) {
                    detectTapGestures { /* Consume taps inside sheet */ }
                },
        ) {
            EInkDivider(thickness = style.barDividerWidth)
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .verticalScroll(rememberScrollState())
                    .padding(horizontal = 12.dp, vertical = 10.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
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
                    EInkSegmentedToggle(
                        options = BookViewMode.entries.map { it.label },
                        selectedIndex = BookViewMode.entries.indexOf(viewMode).coerceAtLeast(0),
                        onSelect = { idx ->
                            BookViewMode.entries.getOrNull(idx)?.let(onSelectViewMode)
                        },
                        minHeight = 36.dp,
                        maxLines = 1,
                        textStyle = EInkTypography.caption.copy(fontWeight = FontWeight.Bold),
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
