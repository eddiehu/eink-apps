package com.epod.eink.ui.components

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.layout.layoutId
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.epod.eink.ui.theme.EInkTheme
import com.epod.eink.ui.theme.EInkTypography
import kotlin.math.ceil
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

const val EINK_PAGER_BAR_RESERVE_DP = 47f

fun computePagerBarReserveDp(fontScale: Float): Float {
    val safeScale = (fontScale.takeIf { it.isFinite() } ?: 1f).coerceAtLeast(1f)
    return maxOf(EINK_PAGER_BAR_RESERVE_DP, ceil(24f + 18f * safeScale))
}

/**
 * Greedily packs variable-height items in order into pages without exceeding [availableHeightPx].
 * Always places at least 1 item per page even on tiny viewports, and returns `listOf(emptyList())`
 * only when [items] is empty. Stops early once [stopAfterPages] pages are formed.
 */
fun <T> paginateItemsByHeight(
    items: List<T>,
    availableHeightPx: Int,
    stopAfterPages: Int = Int.MAX_VALUE,
    measureItemHeightPx: (T) -> Int,
): List<List<T>> {
    if (items.isEmpty()) return listOf(emptyList())
    val maxPx = availableHeightPx.coerceAtLeast(1)
    val maxPages = stopAfterPages.coerceAtLeast(1)
    val hasPageLimit = stopAfterPages < Int.MAX_VALUE
    val pages = mutableListOf<List<T>>()
    var currentPage = mutableListOf<T>()
    var usedPx = 0

    for (item in items) {
        val itemHeightPx = measureItemHeightPx(item).coerceAtLeast(1)
        if (currentPage.isNotEmpty() && usedPx + itemHeightPx > maxPx) {
            pages.add(currentPage)
            if (hasPageLimit && pages.size >= maxPages) {
                return pages
            }
            currentPage = mutableListOf(item)
            usedPx = itemHeightPx
            if (hasPageLimit && pages.size + 1 >= maxPages) {
                pages.add(currentPage)
                return pages
            }
        } else {
            currentPage.add(item)
            usedPx += itemHeightPx
        }
    }
    if (currentPage.isNotEmpty() && (!hasPageLimit || pages.size < maxPages)) {
        pages.add(currentPage)
    }
    return pages
}

@Composable
fun EInkPagerBar(
    currentPage: Int,
    totalPages: Int,
    onPrev: () -> Unit,
    onNext: () -> Unit,
    modifier: Modifier = Modifier,
    horizontalPadding: Dp = Dp.Unspecified,
) {
    val colors = EInkTheme.colors
    val uiSpacing = rememberResponsiveUiSpacing()
    val safeTotal = totalPages.coerceAtLeast(1)
    val safePage = currentPage.coerceIn(0, safeTotal - 1)
    val hasPrev = safePage > 0
    val hasNext = safePage < safeTotal - 1

    Layout(
        modifier = modifier
            .fillMaxWidth()
            .defaultMinSize(minHeight = 46.dp)
            .padding(vertical = 7.dp),
        content = {
            if (hasPrev) {
                EInkButton(
                    text = "Prev",
                    onClick = onPrev,
                    minHeight = 32.dp,
                    contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp),
                    textStyle = EInkTypography.caption,
                    leadingIcon = { fg -> ChevronGlyph(color = fg, directionLeft = true, modifier = Modifier.size(12.dp)) },
                    modifier = Modifier.layoutId("prev"),
                )
            }
            BasicText(
                text = "${safePage + 1} / $safeTotal",
                style = EInkTypography.button.copy(
                    color = colors.ink,
                    fontFeatureSettings = "tnum",
                    textAlign = TextAlign.Center,
                ),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.layoutId("label"),
            )
            if (hasNext) {
                EInkButton(
                    text = "Next",
                    onClick = onNext,
                    minHeight = 32.dp,
                    contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp),
                    textStyle = EInkTypography.caption,
                    trailingIcon = { fg -> ChevronGlyph(color = fg, directionLeft = false, modifier = Modifier.size(12.dp)) },
                    modifier = Modifier.layoutId("next"),
                )
            }
        },
    ) { measurables, constraints ->
        val gapPx = 6.dp.roundToPx()
        val horizPadPx = when {
            horizontalPadding != Dp.Unspecified && horizontalPadding.value.isFinite() ->
                horizontalPadding.coerceAtLeast(0.dp).roundToPx()
            uiSpacing.isExpanded && constraints.hasBoundedWidth && constraints.maxWidth >= 500.dp.roundToPx() ->
                24.dp.roundToPx()
            else -> 10.dp.roundToPx()
        }
        val minContentHeightPx = maxOf(constraints.minHeight, 32.dp.roundToPx())
        val childConstraints = constraints.copy(minWidth = 0, minHeight = 0)
        val prevPlaceable = measurables.firstOrNull { it.layoutId == "prev" }?.measure(childConstraints)
        val nextPlaceable = measurables.firstOrNull { it.layoutId == "next" }?.measure(childConstraints)
        val labelMeasurable = measurables.first { it.layoutId == "label" }

        if (constraints.hasBoundedWidth) {
            val width = constraints.maxWidth
            val minLabelX = horizPadPx + if (prevPlaceable != null) prevPlaceable.width + gapPx else 0
            val maxLabelRight = (width - horizPadPx - if (nextPlaceable != null) nextPlaceable.width + gapPx else 0)
                .coerceAtLeast(minLabelX)
            val labelMaxWidth = (maxLabelRight - minLabelX).coerceAtLeast(1)
            val labelPlaceable = labelMeasurable.measure(childConstraints.copy(maxWidth = labelMaxWidth))
            val height = maxOf(
                minContentHeightPx,
                prevPlaceable?.height ?: 0,
                labelPlaceable.height,
                nextPlaceable?.height ?: 0,
            )
            val labelX = ((width - labelPlaceable.width) / 2).coerceIn(
                minLabelX,
                (maxLabelRight - labelPlaceable.width).coerceAtLeast(minLabelX),
            )
            layout(width, height) {
                prevPlaceable?.placeRelative(
                    x = horizPadPx,
                    y = (height - prevPlaceable.height) / 2,
                )
                labelPlaceable.placeRelative(
                    x = labelX,
                    y = (height - labelPlaceable.height) / 2,
                )
                nextPlaceable?.placeRelative(
                    x = (width - horizPadPx - nextPlaceable.width).coerceAtLeast(0),
                    y = (height - nextPlaceable.height) / 2,
                )
            }
        } else {
            val labelPlaceable = labelMeasurable.measure(childConstraints)
            val prevSlot = if (prevPlaceable != null) prevPlaceable.width + gapPx else 0
            val nextSlot = if (nextPlaceable != null) nextPlaceable.width + gapPx else 0
            val width = maxOf(constraints.minWidth, horizPadPx * 2 + prevSlot + labelPlaceable.width + nextSlot)
            val height = maxOf(
                minContentHeightPx,
                prevPlaceable?.height ?: 0,
                labelPlaceable.height,
                nextPlaceable?.height ?: 0,
            )
            val minLabelX = horizPadPx + prevSlot
            val maxLabelRight = (width - horizPadPx - nextSlot).coerceAtLeast(minLabelX)
            val labelX = ((width - labelPlaceable.width) / 2).coerceIn(
                minLabelX,
                (maxLabelRight - labelPlaceable.width).coerceAtLeast(minLabelX),
            )
            layout(width, height) {
                prevPlaceable?.placeRelative(
                    x = horizPadPx,
                    y = (height - prevPlaceable.height) / 2,
                )
                labelPlaceable.placeRelative(
                    x = labelX,
                    y = (height - labelPlaceable.height) / 2,
                )
                nextPlaceable?.placeRelative(
                    x = (width - horizPadPx - nextPlaceable.width).coerceAtLeast(0),
                    y = (height - nextPlaceable.height) / 2,
                )
            }
        }
    }
}

/**
 * Container that flips pages instantly when a horizontal swipe exceeds 64.dp on release.
 * Zero drag offset or scroll animation is rendered.
 */
@Composable
fun InstantPageFlipContainer(
    currentPage: Int,
    totalPages: Int,
    onPageChange: (Int) -> Unit,
    modifier: Modifier = Modifier,
    onSwipePastStart: (() -> Unit)? = null,
    onSwipePastEnd: (() -> Unit)? = null,
    content: @Composable BoxScope.() -> Unit,
) {
    val handleSwipeLeft: (() -> Unit)? = if (currentPage < totalPages - 1) {
        { onPageChange(currentPage + 1) }
    } else {
        onSwipePastEnd
    }
    val handleSwipeRight: (() -> Unit)? = if (currentPage > 0) {
        { onPageChange(currentPage - 1) }
    } else {
        onSwipePastStart
    }
    Box(
        modifier = modifier.eInkHorizontalSwipe(
            threshold = 64.dp,
            onSwipeLeft = handleSwipeLeft,
            onSwipeRight = handleSwipeRight,
        ),
        content = content,
    )
}

/**
 * Shared two-pass E-Ink pagination container with `BoxWithConstraints` as its outer root.
 * Runs pagination off `Dispatchers.Main` via `produceState` + `Dispatchers.Default` (keyed on
 * viewport constraints, density/fontScale, and [contentKey]). Checks whether content fits on 1 page
 * in full `maxHeight`; if multiple pages are needed, recomputes page slicing with a dynamic
 * font-scaled reserve for `1.dp` `EInkDivider` + `EInkPagerBar` so page items never clip at the bottom.
 */
@Composable
fun <P> EInkPagedContainer(
    currentPage: Int,
    onPageChange: (Int) -> Unit,
    paginate: ((availableWidth: Dp, availableHeight: Dp) -> List<P>)? = null,
    modifier: Modifier = Modifier,
    contentKey: Any? = Unit,
    showPagerBar: Boolean = true,
    swipeFlipsPages: Boolean = true,
    pagerReserveHeight: Dp? = null,
    onTotalPagesChanged: ((Int) -> Unit)? = null,
    onSwipePastStart: (() -> Unit)? = null,
    onSwipePastEnd: (() -> Unit)? = null,
    paginateWithLimit: ((availableWidth: Dp, availableHeight: Dp, stopAfterPages: Int) -> List<P>)? = null,
    pageContent: @Composable (page: P, pageIndex: Int, totalPages: Int) -> Unit,
) {
    BoxWithConstraints(modifier = modifier) {
        val density = LocalDensity.current
        val effectivePagerReserveHeight = pagerReserveHeight
            ?: computePagerBarReserveDp(density.fontScale).dp
        val latestPaginate by rememberUpdatedState(paginate)
        val latestPaginateWithLimit by rememberUpdatedState(paginateWithLimit)

        val pages by produceState<List<P>?>(
            initialValue = null,
            maxWidth,
            maxHeight,
            density.density,
            density.fontScale,
            showPagerBar,
            effectivePagerReserveHeight,
            contentKey,
        ) {
            value = withContext(Dispatchers.Default) {
                fun runPaginate(w: Dp, h: Dp, limit: Int): List<P> = when {
                    latestPaginateWithLimit != null -> latestPaginateWithLimit!!.invoke(w, h, limit)
                    latestPaginate != null -> latestPaginate!!.invoke(w, h)
                    else -> emptyList()
                }
                val pass1Limit = if (showPagerBar) 2 else Int.MAX_VALUE
                val fullPages = runPaginate(maxWidth, maxHeight, pass1Limit)
                if (showPagerBar && fullPages.size > 1) {
                    val availableContentHeight = (maxHeight - effectivePagerReserveHeight).coerceAtLeast(80.dp)
                    runPaginate(maxWidth, availableContentHeight, Int.MAX_VALUE)
                } else {
                    fullPages
                }
            }
        }

        val resolvedPages = pages
        if (resolvedPages == null) {
            Box(modifier = Modifier.fillMaxSize())
            return@BoxWithConstraints
        }

        val totalPages = resolvedPages.size.coerceAtLeast(1)

        LaunchedEffect(totalPages) {
            onTotalPagesChanged?.invoke(totalPages)
        }

        LaunchedEffect(currentPage, totalPages) {
            val clamped = currentPage.coerceIn(0, (totalPages - 1).coerceAtLeast(0))
            if (clamped != currentPage) {
                onPageChange(clamped)
            }
        }

        val clampedPage = currentPage.coerceIn(0, (totalPages - 1).coerceAtLeast(0))

        Column(modifier = Modifier.fillMaxSize()) {
            if (swipeFlipsPages) {
                InstantPageFlipContainer(
                    currentPage = clampedPage,
                    totalPages = totalPages,
                    onPageChange = onPageChange,
                    onSwipePastStart = onSwipePastStart,
                    onSwipePastEnd = onSwipePastEnd,
                    modifier = Modifier
                        .fillMaxWidth()
                        .weight(1f),
                ) {
                    val pageData = resolvedPages.getOrNull(clampedPage)
                    if (pageData != null) {
                        pageContent(pageData, clampedPage, totalPages)
                    }
                }
            } else {
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .weight(1f)
                        .eInkHorizontalSwipe(
                            threshold = 64.dp,
                            onSwipeLeft = onSwipePastEnd,
                            onSwipeRight = onSwipePastStart,
                        ),
                ) {
                    val pageData = resolvedPages.getOrNull(clampedPage)
                    if (pageData != null) {
                        pageContent(pageData, clampedPage, totalPages)
                    }
                }
            }

            if (showPagerBar && totalPages > 1) {
                EInkDivider(thickness = 1.dp)
                EInkPagerBar(
                    currentPage = clampedPage,
                    totalPages = totalPages,
                    onPrev = { if (clampedPage > 0) onPageChange(clampedPage - 1) },
                    onNext = { if (clampedPage < totalPages - 1) onPageChange(clampedPage + 1) },
                )
            }
        }
    }
}
