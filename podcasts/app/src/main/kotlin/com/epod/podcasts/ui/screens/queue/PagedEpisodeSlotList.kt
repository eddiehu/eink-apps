package com.epod.podcasts.ui.screens

import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.epod.eink.ui.components.EInkDivider
import com.epod.eink.ui.components.EInkInlineAction
import com.epod.eink.ui.components.EInkInlineActionRow
import com.epod.eink.ui.components.EInkInlineActionState
import com.epod.eink.ui.components.InstantPageFlipContainer
import com.epod.podcasts.ui.components.EInkFormatters

internal data class PagedRowCellConfig(
    val minCellHeightDp: Dp,
    val minCellHeightPx: Int,
    val dividerPx: Int,
)

internal fun computePagedRowCellConfig(density: Density): PagedRowCellConfig {
    val safeCellScale = density.fontScale.coerceAtLeast(1.0f)
    val minCellHeightDp = (57f * safeCellScale + 10.5f).dp
    val minCellHeightPx = with(density) { minCellHeightDp.roundToPx() }.coerceAtLeast(1)
    val dividerPx = with(density) { 1.dp.roundToPx() }.coerceAtLeast(1)
    return PagedRowCellConfig(
        minCellHeightDp = minCellHeightDp,
        minCellHeightPx = minCellHeightPx,
        dividerPx = dividerPx,
    )
}

internal data class PagedRowSlotMetrics(
    val titleMaxLines: Int,
    val verticalPadding: Dp,
    val rowGap: Dp,
)

internal fun computePagedRowSlotMetrics(
    maxHeight: Dp,
    rowsPerPage: Int,
    density: Density,
): PagedRowSlotMetrics {
    val slotHeight = (maxHeight - (rowsPerPage - 1).dp) / rowsPerPage
    val textBlockHeight = with(density) { 58.sp.toDp() }
    val spareHeight = slotHeight - textBlockHeight
    val titleMaxLines = if (rowsPerPage == 1 && spareHeight < 10.dp) 1 else 2
    val verticalPadding = when {
        spareHeight >= 15.dp -> 6.dp
        spareHeight >= 12.dp -> 5.dp
        else -> 4.dp
    }
    val rowGap = if (spareHeight >= 15.dp) 3.dp else 2.dp
    return PagedRowSlotMetrics(
        titleMaxLines = titleMaxLines,
        verticalPadding = verticalPadding,
        rowGap = rowGap,
    )
}

@Composable
internal fun <T> PagedEpisodeSlotList(
    items: List<T>,
    currentPage: Int,
    onPageChange: (Int) -> Unit,
    onTotalPagesChanged: (Int) -> Unit,
    inlineActionState: EInkInlineActionState,
    itemKey: (T) -> Any,
    actionsFor: @Composable (T) -> List<EInkInlineAction>,
    onClickItem: (T) -> Unit,
    onRowsPerPageChanged: ((Int) -> Unit)? = null,
    onUserPageFlip: ((Int) -> Unit)? = null,
    onSwipePastEnd: (() -> Unit)? = null,
    leadingStripWidthDp: Float = 0f,
    leadingStripFor: (@Composable BoxScope.(item: T, globalIdx: Int) -> Unit)? = null,
    rowContent: @Composable (
        item: T,
        globalIdx: Int,
        titleMaxLines: Int,
        verticalPadding: Dp,
        rowGap: Dp,
    ) -> Unit,
) {
    val density = LocalDensity.current
    BoxWithConstraints(modifier = Modifier.fillMaxSize()) {
        val cellConfig = computePagedRowCellConfig(density)
        val rowsPerPage = EInkFormatters.computeQueueRowsPerPage(
            availableHeightPx = constraints.maxHeight,
            minCellHeightPx = cellConfig.minCellHeightPx,
            dividerPx = cellConfig.dividerPx,
        )
        val computedTotalPages = EInkFormatters.computeUniformPageCount(
            itemCount = items.size,
            rowsPerPage = rowsPerPage,
        )

        LaunchedEffect(rowsPerPage) {
            onRowsPerPageChanged?.invoke(rowsPerPage)
        }
        LaunchedEffect(computedTotalPages) {
            onTotalPagesChanged(computedTotalPages)
        }
        val clampedPage = currentPage.coerceIn(0, computedTotalPages - 1)
        LaunchedEffect(currentPage, computedTotalPages) {
            if (clampedPage != currentPage) {
                onPageChange(clampedPage)
            }
        }

        val slotMetrics = computePagedRowSlotMetrics(
            maxHeight = maxHeight,
            rowsPerPage = rowsPerPage,
            density = density,
        )

        InstantPageFlipContainer(
            currentPage = clampedPage,
            totalPages = computedTotalPages,
            onPageChange = { nextPage ->
                onUserPageFlip?.invoke(nextPage)
                onPageChange(nextPage)
            },
            onSwipePastEnd = onSwipePastEnd,
            modifier = Modifier.fillMaxSize(),
        ) {
            val startIdx = clampedPage * rowsPerPage
            val pageItems = items.subList(
                startIdx,
                minOf(startIdx + rowsPerPage, items.size),
            )
            Column(modifier = Modifier.fillMaxSize()) {
                for (slot in 0 until rowsPerPage) {
                    if (slot > 0) {
                        if (slot <= pageItems.size) {
                            EInkDivider(thickness = 1.dp)
                        } else {
                            Spacer(modifier = Modifier.height(1.dp))
                        }
                    }
                    val item = pageItems.getOrNull(slot)
                    if (item != null) {
                        val globalIdx = startIdx + slot
                        val actions = actionsFor(item)
                        val onClick = remember(item, onClickItem) { { onClickItem(item) } }
                        val itemLeadingStrip: (@Composable BoxScope.() -> Unit)? = if (leadingStripFor != null) {
                            { leadingStripFor(item, globalIdx) }
                        } else {
                            null
                        }
                        EInkInlineActionRow(
                            itemKey = itemKey(item),
                            state = inlineActionState,
                            actions = actions,
                            onClick = onClick,
                            leadingStrip = itemLeadingStrip,
                            leadingStripWidthDp = if (itemLeadingStrip != null) leadingStripWidthDp else 0f,
                            modifier = Modifier
                                .weight(1f)
                                .fillMaxWidth(),
                        ) {
                            rowContent(item, globalIdx, slotMetrics.titleMaxLines, slotMetrics.verticalPadding, slotMetrics.rowGap)
                        }
                    } else {
                        val emptyModifier = Modifier
                            .weight(1f)
                            .fillMaxWidth()
                            .then(
                                if (inlineActionState.isAnyActive) {
                                    val interactionSource = remember { MutableInteractionSource() }
                                    Modifier.clickable(
                                        interactionSource = interactionSource,
                                        indication = null,
                                    ) { inlineActionState.dismiss() }
                                } else {
                                    Modifier
                                },
                            )
                        Spacer(modifier = emptyModifier)
                    }
                }
            }
        }
    }
}
