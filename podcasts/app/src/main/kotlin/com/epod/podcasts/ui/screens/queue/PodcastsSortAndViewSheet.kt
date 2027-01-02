package com.epod.podcasts.ui.screens

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.BasicText
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.epod.eink.ui.components.EInkActivePicker
import com.epod.eink.ui.components.EInkDropdownSettingRow
import com.epod.eink.ui.components.EInkPickerItem
import com.epod.eink.ui.components.EInkSegmentedToggle
import com.epod.eink.ui.components.EInkSelectButton
import com.epod.eink.ui.components.EInkSettingRow
import com.epod.eink.ui.components.EInkSwitchSettingRow
import com.epod.eink.ui.components.LocalEInkPickerState
import com.epod.eink.ui.theme.EInkTheme
import com.epod.eink.ui.theme.EInkTypography
import com.epod.podcasts.data.db.PodcastsLayoutMode
import com.epod.podcasts.data.db.PodcastsSortOrder

internal fun PodcastsSortOrder.displayLabel(): String = when (this) {
    PodcastsSortOrder.ALPHABETICAL -> "A–Z"
    PodcastsSortOrder.RECENTLY_UPDATED -> "Recently Updated"
}

internal fun PodcastsLayoutMode.displayLabel(): String = when (this) {
    PodcastsLayoutMode.GRID_3 -> "3 Cols"
    PodcastsLayoutMode.GRID_2 -> "2 Cols"
    PodcastsLayoutMode.LIST -> "List"
}

@Composable
internal fun PodcastsSortAndViewSheet(
    sortOrder: PodcastsSortOrder,
    layoutMode: PodcastsLayoutMode,
    showTitles: Boolean,
    onSelectSortOrder: (PodcastsSortOrder) -> Unit,
    onSelectLayoutMode: (PodcastsLayoutMode) -> Unit,
    onSetShowTitles: (Boolean) -> Unit,
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier,
    hostedInSheet: Boolean = false,
) {
    val colors = EInkTheme.colors
    if (!hostedInSheet) {
        BackHandler(enabled = true, onBack = onDismiss)
    }

    val sheetColumn: @Composable (Modifier) -> Unit = { colMod ->
        PodcastsBottomSheetFrame(
            closeContentDescription = "Close View & Sort",
            onDismiss = onDismiss,
            modifier = colMod,
            headerContent = {
                BasicText(
                    text = "View & Sort",
                    style = EInkTypography.headerTitle.copy(color = colors.ink),
                    maxLines = 1,
                )
            },
        ) {
            BoxWithConstraints(modifier = Modifier.fillMaxWidth()) {
                val stackSortAndLayout = maxWidth < 360.dp && LocalDensity.current.fontScale >= 1.15f
                val layoutOptions = PodcastsLayoutMode.entries.map { it.displayLabel() }
                val selectedLayoutIndex = PodcastsLayoutMode.entries.indexOf(layoutMode).coerceAtLeast(0)

                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .verticalScroll(rememberScrollState())
                        .padding(horizontal = 12.dp, vertical = 10.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    if (stackSortAndLayout) {
                        val pickerState = LocalEInkPickerState.current
                        val selectedSortIndex = PodcastsSortOrder.entries.indexOf(sortOrder).coerceAtLeast(0)
                        val selectedSortLabel = sortOrder.displayLabel()
                        val isPickerOpen = pickerState?.activePicker?.id == "podcasts_sort_order"
                        Column(
                            modifier = Modifier.fillMaxWidth(),
                            verticalArrangement = Arrangement.spacedBy(4.dp),
                        ) {
                            BasicText(
                                text = "SORT BY",
                                style = EInkTypography.sectionLabel.copy(color = colors.inkSecondary),
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                            EInkSelectButton(
                                selectedLabel = selectedSortLabel,
                                isOpen = isPickerOpen,
                                minHeight = 36.dp,
                                pickerId = "podcasts_sort_order",
                                contentDescription = "SORT BY: $selectedSortLabel",
                                onClick = {
                                    pickerState?.toggle(
                                        EInkActivePicker(
                                            id = "podcasts_sort_order",
                                            title = "Sort Podcasts",
                                            items = PodcastsSortOrder.entries.map { option ->
                                                EInkPickerItem(
                                                    key = option.displayLabel(),
                                                    label = option.displayLabel(),
                                                )
                                            },
                                            selectedIndex = selectedSortIndex,
                                            columns = 1,
                                            pageSize = PodcastsSortOrder.entries.size,
                                            onSelectIndex = { idx ->
                                                PodcastsSortOrder.entries.getOrNull(idx)?.let(onSelectSortOrder)
                                            },
                                        ),
                                    )
                                },
                                modifier = Modifier.fillMaxWidth(),
                            )
                        }

                        Column(
                            modifier = Modifier.fillMaxWidth(),
                            verticalArrangement = Arrangement.spacedBy(4.dp),
                        ) {
                            BasicText(
                                text = "LAYOUT",
                                style = EInkTypography.sectionLabel.copy(color = colors.inkSecondary),
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                            EInkSegmentedToggle(
                                options = layoutOptions,
                                selectedIndex = selectedLayoutIndex,
                                onSelect = { idx ->
                                    PodcastsLayoutMode.entries.getOrNull(idx)?.let(onSelectLayoutMode)
                                },
                                minHeight = 36.dp,
                                horizontalPadding = 4.dp,
                                maxLines = 1,
                                textStyle = EInkTypography.caption.copy(fontWeight = FontWeight.Bold),
                                modifier = Modifier.fillMaxWidth(),
                            )
                        }
                    } else {
                        EInkDropdownSettingRow(
                            pickerId = "podcasts_sort_order",
                            title = "SORT BY",
                            pickerTitle = "Sort Podcasts",
                            options = PodcastsSortOrder.entries,
                            selectedOption = sortOrder,
                            optionLabel = { it.displayLabel() },
                            onSelectOption = onSelectSortOrder,
                            pageSize = PodcastsSortOrder.entries.size,
                            minControlWidth = 168.dp,
                            maxControlWidth = 204.dp,
                        )

                        EInkSettingRow(
                            title = "LAYOUT",
                            minControlWidth = 168.dp,
                            maxControlWidth = 204.dp,
                        ) {
                            EInkSegmentedToggle(
                                options = layoutOptions,
                                selectedIndex = selectedLayoutIndex,
                                onSelect = { idx ->
                                    PodcastsLayoutMode.entries.getOrNull(idx)?.let(onSelectLayoutMode)
                                },
                                minHeight = 36.dp,
                                horizontalPadding = 4.dp,
                                maxLines = 1,
                                textStyle = EInkTypography.caption.copy(fontWeight = FontWeight.Bold),
                                modifier = Modifier.fillMaxWidth(),
                            )
                        }
                    }

                    EInkSwitchSettingRow(
                        title = "SHOW TITLES",
                        checked = showTitles,
                        onCheckedChange = onSetShowTitles,
                        enabled = layoutMode != PodcastsLayoutMode.LIST,
                        minHeight = 36.dp,
                        contentDescription = "Show Titles",
                    )
                }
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
