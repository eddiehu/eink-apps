package com.epod.eink.ui.components

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.disabled
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.epod.eink.ui.font.EInkFontCatalog
import com.epod.eink.ui.font.EInkFontFamily
import com.epod.eink.ui.font.EInkFontSelection
import com.epod.eink.ui.font.EInkFontSource
import com.epod.eink.ui.font.EInkFontWeight
import com.epod.eink.ui.font.EInkFontWidth
import com.epod.eink.ui.font.EInkFontWidthRange
import com.epod.eink.ui.font.rememberResolvedComposeFontFamily
import com.epod.eink.ui.theme.EInkTheme
import com.epod.eink.ui.theme.EInkTypography
import kotlin.math.ceil

private const val ROW_SAMPLE_TEXT = "AaBb 123"
internal const val COMPACT_PICKER_ROWS_PER_PAGE = 5
internal const val COMPACT_PICKER_ROW_HEIGHT_DP = 32f

sealed interface FontPickerListItem {
    data class SectionHeader(val title: String) : FontPickerListItem
    data class FontEntry(val font: EInkFontFamily) : FontPickerListItem
}

fun buildGroupedFontPickerItems(
    userFonts: List<EInkFontFamily>,
): List<FontPickerListItem> {
    val sections = EInkFontCatalog.groupedSelectableFontSections(userFonts)
    return buildList {
        for (section in sections) {
            add(FontPickerListItem.SectionHeader(section.title))
            for (font in section.fonts) {
                add(FontPickerListItem.FontEntry(font))
            }
        }
    }
}

/**
 * Packs grouped [FontPickerListItem] entries into pages of at most [rowsPerPage] items while
 * preventing orphan [FontPickerListItem.SectionHeader] rows at the bottom of a page when
 * `rowsPerPage > 1`.
 */
fun paginateGroupedFontItems(
    items: List<FontPickerListItem>,
    rowsPerPage: Int,
): List<List<FontPickerListItem>> {
    if (items.isEmpty()) return listOf(emptyList())
    val safeRows = rowsPerPage.coerceAtLeast(1)
    val pages = mutableListOf<List<FontPickerListItem>>()
    var currentPage = mutableListOf<FontPickerListItem>()

    for (index in items.indices) {
        val item = items[index]
        val isOrphanHeader =
            item is FontPickerListItem.SectionHeader &&
                safeRows > 1 &&
                currentPage.isNotEmpty() &&
                currentPage.size + 1 >= safeRows &&
                index < items.lastIndex
        if (currentPage.size >= safeRows || isOrphanHeader) {
            pages.add(currentPage)
            currentPage = mutableListOf()
        }
        currentPage.add(item)
    }
    if (currentPage.isNotEmpty()) {
        pages.add(currentPage)
    }
    return pages
}

fun computeInitialGroupedFontPage(
    pages: List<List<FontPickerListItem>>,
    activeFontId: String,
): Int {
    val index = pages.indexOfFirst { page ->
        page.any { item -> item is FontPickerListItem.FontEntry && item.font.id == activeFontId }
    }
    return if (index >= 0) index else 0
}

internal fun computeScaledFontPickerRowHeightDp(
    baseRowHeightDp: Float,
    fontScale: Float,
): Float {
    val safeBase = baseRowHeightDp.takeIf { it.isFinite() && it > 0f } ?: COMPACT_PICKER_ROW_HEIGHT_DP
    val safeScale = (fontScale.takeIf { it.isFinite() } ?: 1f).coerceIn(1f, 2.0f)
    return maxOf(safeBase, ceil(22f * safeScale + 8f))
}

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

internal fun computeFontPickerRowsPerPage(
    availableHeightDp: Float,
    pagerReserveDp: Float,
    itemCount: Int,
    targetRowHeightDp: Float = 38f,
    minRowsPerPage: Int = 3,
): Int {
    val safeMin = minRowsPerPage.coerceAtLeast(1)
    val safeTarget = targetRowHeightDp.takeIf { it.isFinite() && it > 0f } ?: 38f
    val safeHeight = availableHeightDp.takeIf { it.isFinite() && it > 0f } ?: (safeTarget * safeMin.toFloat())
    val safeReserve = pagerReserveDp.takeIf { it.isFinite() && it >= 0f } ?: EINK_PAGER_BAR_RESERVE_DP
    val maxWithoutPager = (safeHeight / safeTarget).toInt().coerceAtLeast(safeMin)
    if (itemCount <= maxWithoutPager) return maxWithoutPager
    return ((safeHeight - safeReserve) / safeTarget).toInt().coerceAtLeast(safeMin)
}

internal fun shouldUseFontPickerScrollFallback(
    availableHeightDp: Float,
    pagerReserveDp: Float,
    totalPages: Int,
    targetRowHeightDp: Float,
    minRowsPerPage: Int,
): Boolean {
    if (minRowsPerPage > 1) return false
    val safeTarget = targetRowHeightDp.takeIf { it.isFinite() && it > 0f } ?: 34f
    val safeHeight = availableHeightDp.takeIf { it.isFinite() && it > 0f } ?: return false
    val safeReserve = pagerReserveDp.takeIf { it.isFinite() && it >= 0f } ?: EINK_PAGER_BAR_RESERVE_DP
    val usableHeight = if (totalPages > 1) safeHeight - safeReserve else safeHeight
    return usableHeight < safeTarget
}

internal fun computeFontPickerRowHeightDp(
    availableHeightDp: Float,
    pagerReserveDp: Float,
    totalPages: Int,
    rowsPerPage: Int,
    targetRowHeightDp: Float,
): Float {
    val safeTarget = targetRowHeightDp.takeIf { it.isFinite() && it > 0f } ?: 34f
    val safeRows = rowsPerPage.coerceAtLeast(1)
    val safeHeight = availableHeightDp.takeIf { it.isFinite() && it > 0f } ?: (safeTarget * safeRows)
    val safeReserve = pagerReserveDp.takeIf { it.isFinite() && it >= 0f } ?: EINK_PAGER_BAR_RESERVE_DP
    val listHeightDp = if (totalPages > 1) {
        (safeHeight - safeReserve).coerceAtLeast(0f)
    } else {
        safeHeight
    }
    return minOf(
        safeTarget,
        listHeightDp.coerceAtLeast(0f) / safeRows.toFloat(),
    )
}

internal fun computeCompactPagedFontListHeightDp(
    availableHeightDp: Float,
    pagerReserveDp: Float,
    rowsPerPage: Int,
    rowHeightDp: Float,
): Float {
    val safeRows = rowsPerPage.coerceAtLeast(1)
    val safeRowHeight = rowHeightDp.takeIf { it.isFinite() && it >= 0f } ?: 0f
    val desiredDp = (safeRows * safeRowHeight).coerceAtLeast(0f)
    val safeHeight = availableHeightDp.takeIf { it.isFinite() && it >= 0f } ?: return desiredDp
    val safeReserve = pagerReserveDp.takeIf { it.isFinite() && it >= 0f } ?: EINK_PAGER_BAR_RESERVE_DP
    val maxListDp = (safeHeight - safeReserve).coerceAtLeast(0f)
    return minOf(desiredDp, maxListDp).coerceAtLeast(0f)
}

@Composable
internal fun FontPickerGroupedList(
    userFonts: List<EInkFontFamily>,
    activeFontId: String,
    preferredWeight: EInkFontWeight,
    nonEInkMode: Boolean,
    useViewportConstraints: Boolean,
    basePagedRowHeightDp: Float,
    baseScrollRowHeightDp: Float,
    minRowsPerPage: Int,
    onSelectFont: (EInkFontFamily) -> Unit,
    modifier: Modifier = Modifier,
    preferredWidthPercent: Int? = null,
    fillAvailableHeight: Boolean = true,
    unconstrainedScrollMaxHeight: Dp = Dp.Unspecified,
    rowHorizontalPadding: Dp = 14.dp,
) {
    val density = LocalDensity.current
    val groupedItems = remember(userFonts) { buildGroupedFontPickerItems(userFonts) }
    val scaledScrollRowHeight = computeScaledFontPickerRowHeightDp(baseScrollRowHeightDp, density.fontScale).dp
    val scaledPagedRowHeightDp = computeScaledFontPickerRowHeightDp(basePagedRowHeightDp, density.fontScale)

    if (nonEInkMode) {
        val scrollModifier = if (unconstrainedScrollMaxHeight != Dp.Unspecified) {
            modifier.heightIn(max = unconstrainedScrollMaxHeight)
        } else {
            modifier
        }
        ScrollableGroupedFontLazyList(
            items = groupedItems,
            activeFontId = activeFontId,
            preferredWeight = preferredWeight,
            preferredWidthPercent = preferredWidthPercent,
            rowHeight = scaledScrollRowHeight,
            rowHorizontalPadding = rowHorizontalPadding,
            onSelectFont = onSelectFont,
            modifier = scrollModifier,
        )
    } else if (useViewportConstraints) {
        BoxWithConstraints(modifier = modifier) {
            val pagerReserveDp = computePagerBarReserveDp(density.fontScale)
            var rowsPerPage = computeFontPickerRowsPerPage(
                availableHeightDp = maxHeight.value,
                pagerReserveDp = pagerReserveDp,
                itemCount = groupedItems.size,
                targetRowHeightDp = scaledPagedRowHeightDp,
                minRowsPerPage = minRowsPerPage,
            )
            var pages = remember(groupedItems, rowsPerPage) {
                paginateGroupedFontItems(groupedItems, rowsPerPage)
            }
            if (pages.size > 1 && groupedItems.size <= rowsPerPage) {
                val adjustedRows = ((maxHeight.value - pagerReserveDp) / scaledPagedRowHeightDp)
                    .toInt()
                    .coerceAtLeast(minRowsPerPage)
                if (adjustedRows != rowsPerPage) {
                    rowsPerPage = adjustedRows
                    pages = paginateGroupedFontItems(groupedItems, rowsPerPage)
                }
            }
            val totalPages = pages.size.coerceAtLeast(1)
            val useScrollFallback = shouldUseFontPickerScrollFallback(
                availableHeightDp = maxHeight.value,
                pagerReserveDp = pagerReserveDp,
                totalPages = totalPages,
                targetRowHeightDp = scaledPagedRowHeightDp,
                minRowsPerPage = minRowsPerPage,
            )
            if (useScrollFallback) {
                ScrollableGroupedFontLazyList(
                    items = groupedItems,
                    activeFontId = activeFontId,
                    preferredWeight = preferredWeight,
                    preferredWidthPercent = preferredWidthPercent,
                    rowHeight = scaledScrollRowHeight,
                    rowHorizontalPadding = rowHorizontalPadding,
                    onSelectFont = onSelectFont,
                    modifier = if (fillAvailableHeight) {
                        Modifier.fillMaxSize()
                    } else {
                        Modifier
                            .fillMaxWidth()
                            .heightIn(max = maxHeight)
                    },
                )
            } else {
                var currentPage by remember(pages) {
                    mutableIntStateOf(computeInitialGroupedFontPage(pages, activeFontId))
                }
                val clampedPage = currentPage.coerceIn(0, (totalPages - 1).coerceAtLeast(0))
                val pageItems = pages.getOrElse(clampedPage) { emptyList() }
                val rowHeight = computeFontPickerRowHeightDp(
                    availableHeightDp = maxHeight.value,
                    pagerReserveDp = pagerReserveDp,
                    totalPages = totalPages,
                    rowsPerPage = rowsPerPage,
                    targetRowHeightDp = scaledPagedRowHeightDp,
                ).dp

                if (fillAvailableHeight) {
                    Column(modifier = Modifier.fillMaxSize()) {
                        InstantPageFlipContainer(
                            currentPage = clampedPage,
                            totalPages = totalPages,
                            onPageChange = { nextPage ->
                                currentPage = nextPage.coerceIn(0, (totalPages - 1).coerceAtLeast(0))
                            },
                            modifier = Modifier
                                .weight(1f)
                                .fillMaxWidth(),
                        ) {
                            GroupedFontPageList(
                                pageItems = pageItems,
                                activeFontId = activeFontId,
                                preferredWeight = preferredWeight,
                                preferredWidthPercent = preferredWidthPercent,
                                rowHeight = rowHeight,
                                rowHorizontalPadding = rowHorizontalPadding,
                                onSelectFont = onSelectFont,
                                modifier = Modifier.fillMaxSize(),
                            )
                        }
                        if (totalPages > 1) {
                            EInkDivider(thickness = 1.dp)
                            EInkPagerBar(
                                currentPage = clampedPage,
                                totalPages = totalPages,
                                onPrev = { if (clampedPage > 0) currentPage = clampedPage - 1 },
                                onNext = { if (clampedPage < totalPages - 1) currentPage = clampedPage + 1 },
                            )
                        }
                    }
                } else if (totalPages <= 1) {
                    GroupedFontPageList(
                        pageItems = pageItems,
                        activeFontId = activeFontId,
                        preferredWeight = preferredWeight,
                        preferredWidthPercent = preferredWidthPercent,
                        rowHeight = rowHeight,
                        rowHorizontalPadding = rowHorizontalPadding,
                        onSelectFont = onSelectFont,
                        modifier = Modifier.fillMaxWidth(),
                    )
                } else {
                    val pagerListHeightDp = computeCompactPagedFontListHeightDp(
                        availableHeightDp = maxHeight.value,
                        pagerReserveDp = pagerReserveDp,
                        rowsPerPage = rowsPerPage,
                        rowHeightDp = rowHeight.value,
                    )
                    Column(modifier = Modifier.fillMaxWidth()) {
                        InstantPageFlipContainer(
                            currentPage = clampedPage,
                            totalPages = totalPages,
                            onPageChange = { nextPage ->
                                currentPage = nextPage.coerceIn(0, (totalPages - 1).coerceAtLeast(0))
                            },
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(pagerListHeightDp.dp),
                        ) {
                            GroupedFontPageList(
                                pageItems = pageItems,
                                activeFontId = activeFontId,
                                preferredWeight = preferredWeight,
                                preferredWidthPercent = preferredWidthPercent,
                                rowHeight = rowHeight,
                                rowHorizontalPadding = rowHorizontalPadding,
                                onSelectFont = onSelectFont,
                                modifier = Modifier.fillMaxSize(),
                            )
                        }
                        EInkDivider(thickness = 1.dp)
                        EInkPagerBar(
                            currentPage = clampedPage,
                            totalPages = totalPages,
                            onPrev = { if (clampedPage > 0) currentPage = clampedPage - 1 },
                            onNext = { if (clampedPage < totalPages - 1) currentPage = clampedPage + 1 },
                        )
                    }
                }
            }
        }
    } else {
        val pages = remember(groupedItems) {
            paginateGroupedFontItems(groupedItems, COMPACT_PICKER_ROWS_PER_PAGE)
        }
        val totalPages = pages.size.coerceAtLeast(1)
        var currentPage by remember(pages) {
            mutableIntStateOf(computeInitialGroupedFontPage(pages, activeFontId))
        }
        val clampedPage = currentPage.coerceIn(0, (totalPages - 1).coerceAtLeast(0))
        val pageItems = pages.getOrElse(clampedPage) { emptyList() }
        val scaledRowHeight = scaledPagedRowHeightDp.dp
        val fixedRowsHeight = scaledRowHeight * COMPACT_PICKER_ROWS_PER_PAGE
        Column(modifier = modifier) {
            InstantPageFlipContainer(
                currentPage = clampedPage,
                totalPages = totalPages,
                onPageChange = { nextPage ->
                    currentPage = nextPage.coerceIn(0, (totalPages - 1).coerceAtLeast(0))
                },
                modifier = Modifier
                    .fillMaxWidth()
                    .height(fixedRowsHeight),
            ) {
                GroupedFontPageList(
                    pageItems = pageItems,
                    activeFontId = activeFontId,
                    preferredWeight = preferredWeight,
                    preferredWidthPercent = preferredWidthPercent,
                    rowHeight = scaledRowHeight,
                    rowHorizontalPadding = rowHorizontalPadding,
                    onSelectFont = onSelectFont,
                    modifier = Modifier.fillMaxSize(),
                )
            }

            if (totalPages > 1) {
                EInkDivider(thickness = 1.dp)
                EInkPagerBar(
                    currentPage = clampedPage,
                    totalPages = totalPages,
                    onPrev = { if (clampedPage > 0) currentPage = clampedPage - 1 },
                    onNext = { if (clampedPage < totalPages - 1) currentPage = clampedPage + 1 },
                )
            }
        }
    }
}

@Composable
private fun ScrollableGroupedFontLazyList(
    items: List<FontPickerListItem>,
    activeFontId: String,
    preferredWeight: EInkFontWeight,
    rowHeight: Dp,
    onSelectFont: (EInkFontFamily) -> Unit,
    modifier: Modifier = Modifier,
    preferredWidthPercent: Int? = null,
    rowHorizontalPadding: Dp = 14.dp,
) {
    val listState = rememberLazyListState()
    LaunchedEffect(Unit) {
        val activeIndex = items.indexOfFirst {
            it is FontPickerListItem.FontEntry && it.font.id == activeFontId
        }
        if (activeIndex > 4) {
            listState.scrollToItem((activeIndex - 2).coerceAtLeast(0))
        }
    }
    LazyColumn(
        state = listState,
        modifier = modifier.fillMaxWidth(),
    ) {
        itemsIndexed(
            items = items,
            key = { _, item ->
                when (item) {
                    is FontPickerListItem.SectionHeader -> "header_${item.title}"
                    is FontPickerListItem.FontEntry -> "font_${item.font.id}"
                }
            },
        ) { index, item ->
            when (item) {
                is FontPickerListItem.SectionHeader -> FontPickerSectionHeader(
                    title = item.title,
                    isFirstOnPage = index == 0,
                    horizontalPadding = rowHorizontalPadding,
                )
                is FontPickerListItem.FontEntry -> FontPickerRow(
                    font = item.font,
                    isActive = item.font.id == activeFontId,
                    preferredWeight = preferredWeight,
                    preferredWidthPercent = preferredWidthPercent,
                    rowHeight = rowHeight,
                    horizontalPadding = rowHorizontalPadding,
                    onClick = { onSelectFont(item.font) },
                )
            }
        }
    }
}

@Composable
private fun GroupedFontPageList(
    pageItems: List<FontPickerListItem>,
    activeFontId: String,
    preferredWeight: EInkFontWeight,
    rowHeight: Dp,
    onSelectFont: (EInkFontFamily) -> Unit,
    modifier: Modifier = Modifier,
    preferredWidthPercent: Int? = null,
    rowHorizontalPadding: Dp = 14.dp,
) {
    Column(
        modifier = modifier.fillMaxWidth(),
    ) {
        pageItems.forEachIndexed { index, item ->
            when (item) {
                is FontPickerListItem.SectionHeader -> FontPickerSectionHeader(
                    title = item.title,
                    isFirstOnPage = index == 0,
                    horizontalPadding = rowHorizontalPadding,
                )
                is FontPickerListItem.FontEntry -> FontPickerRow(
                    font = item.font,
                    isActive = item.font.id == activeFontId,
                    preferredWeight = preferredWeight,
                    preferredWidthPercent = preferredWidthPercent,
                    rowHeight = rowHeight,
                    horizontalPadding = rowHorizontalPadding,
                    onClick = { onSelectFont(item.font) },
                )
            }
        }
    }
}

@Composable
private fun FontPickerSectionHeader(
    title: String,
    isFirstOnPage: Boolean,
    modifier: Modifier = Modifier,
    horizontalPadding: Dp = 14.dp,
) {
    val colors = EInkTheme.colors
    Box(
        modifier = modifier
            .fillMaxWidth()
            .padding(
                start = horizontalPadding,
                end = horizontalPadding,
                top = if (isFirstOnPage) 4.dp else 8.dp,
                bottom = 2.dp,
            ),
        contentAlignment = Alignment.CenterStart,
    ) {
        BasicText(
            text = title,
            style = EInkTypography.sectionLabel.copy(color = colors.inkSecondary),
            maxLines = 1,
            softWrap = false,
        )
    }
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

@Composable
private fun FontPickerRow(
    font: EInkFontFamily,
    isActive: Boolean,
    preferredWeight: EInkFontWeight,
    rowHeight: Dp,
    onClick: () -> Unit,
    preferredWidthPercent: Int? = null,
    horizontalPadding: Dp = 14.dp,
) {
    val colors = EInkTheme.colors
    val style = EInkTheme.style
    val previewFamily = rememberResolvedComposeFontFamily(
        family = font,
        preferredWeight = preferredWeight,
        preferredWidthPercent = preferredWidthPercent,
    )
    val previewWeight = if (
        font.source is EInkFontSource.System &&
        font.effectiveWeight(preferredWeight) == EInkFontWeight.MEDIUM
    ) {
        FontWeight.Medium
    } else {
        FontWeight.Normal
    }
    val rowBg = if (isActive && style.isTonal) colors.surfaceSubtle else Color.Transparent
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .defaultMinSize(minHeight = rowHeight)
            .background(rowBg)
            .semantics { selected = isActive }
            .eInkClickable(
                role = Role.RadioButton,
                contentDescription = font.displayName,
                onClick = onClick,
            )
            .padding(horizontal = horizontalPadding),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        BasicText(
            text = font.displayName,
            style = EInkTypography.body.copy(
                color = colors.ink,
                fontFamily = previewFamily,
                fontWeight = previewWeight,
            ),
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f),
        )
        BasicText(
            text = ROW_SAMPLE_TEXT,
            style = EInkTypography.caption.copy(
                color = colors.inkSecondary,
                fontFamily = previewFamily,
                fontWeight = previewWeight,
                fontFeatureSettings = "tnum",
                textAlign = TextAlign.End,
            ),
            maxLines = 1,
            softWrap = false,
        )
        if (isActive) {
            CheckmarkGlyph(
                color = colors.accent,
                modifier = Modifier.size(15.dp),
            )
        } else {
            Spacer(modifier = Modifier.size(15.dp))
        }
    }
}
