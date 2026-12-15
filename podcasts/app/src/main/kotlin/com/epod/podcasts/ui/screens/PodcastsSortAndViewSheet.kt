package com.epod.podcasts.ui.screens

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.RectangleShape
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.epod.eink.ui.components.CloseCrossGlyph
import com.epod.eink.ui.components.EInkDivider
import com.epod.eink.ui.components.EInkDropdownSettingRow
import com.epod.eink.ui.components.EInkIconButton
import com.epod.eink.ui.components.EInkSegmentedToggle
import com.epod.eink.ui.components.EInkSettingRow
import com.epod.eink.ui.components.EInkSheetHandle
import com.epod.eink.ui.components.EInkSwitchSettingRow
import com.epod.eink.ui.theme.EInkTheme
import com.epod.eink.ui.theme.EInkTypography
import com.epod.podcasts.data.PodcastsLayoutMode
import com.epod.podcasts.data.PodcastsSortOrder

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
    val style = EInkTheme.style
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
                .widthIn(max = 680.dp)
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
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(start = 12.dp, end = 8.dp, top = 6.dp, bottom = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                BasicText(
                    text = "View & Sort",
                    style = EInkTypography.headerTitle.copy(color = colors.ink),
                    maxLines = 1,
                )
                EInkIconButton(
                    contentDescription = "Close View & Sort",
                    onClick = onDismiss,
                    buttonSize = 32.dp,
                    modifier = Modifier.size(32.dp),
                ) { fgColor ->
                    CloseCrossGlyph(
                        color = fgColor,
                        modifier = Modifier.size(14.dp),
                    )
                }
            }
            EInkDivider(thickness = 1.dp)
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .verticalScroll(rememberScrollState())
                    .padding(horizontal = 12.dp, vertical = 10.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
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
                        options = PodcastsLayoutMode.entries.map { it.displayLabel() },
                        selectedIndex = PodcastsLayoutMode.entries.indexOf(layoutMode).coerceAtLeast(0),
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
