package com.epod.eink.ui.components

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyGridState
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.itemsIndexed as gridItemsIndexed
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.nestedscroll.NestedScrollConnection
import androidx.compose.ui.input.nestedscroll.NestedScrollSource
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.Velocity
import androidx.compose.ui.unit.dp
import com.epod.eink.ui.theme.EInkTheme
import kotlinx.coroutines.flow.distinctUntilChanged

const val NON_EINK_POLL_INTERVAL_MS = 1_000L

/**
 * Resolves UI polling cadence for E-Ink vs non-E-Ink displays, clamping to at least 100 ms.
 */
fun eInkPollIntervalMs(
    nonEInkMode: Boolean,
    eInkIntervalMs: Long,
    nonEInkIntervalMs: Long = NON_EINK_POLL_INTERVAL_MS,
): Long = if (nonEInkMode) {
    nonEInkIntervalMs.coerceAtLeast(100L)
} else {
    eInkIntervalMs.coerceAtLeast(100L)
}

internal fun accumulatePullOverscroll(
    currentOverscrollPx: Float,
    availableY: Float,
    isUserInput: Boolean,
): Float {
    if (!isUserInput) return currentOverscrollPx
    return when {
        availableY > 0f -> currentOverscrollPx + availableY
        availableY < 0f -> (currentOverscrollPx + availableY).coerceAtLeast(0f)
        else -> currentOverscrollPx
    }
}

internal fun computePullProgressFraction(
    overscrollPx: Float,
    thresholdPx: Float,
): Float {
    if (!overscrollPx.isFinite() || !thresholdPx.isFinite() || thresholdPx <= 0f) return 0f
    return (overscrollPx / thresholdPx).coerceIn(0f, 1f)
}

internal fun shouldTriggerPullToRefresh(
    overscrollPx: Float,
    thresholdPx: Float,
): Boolean = thresholdPx > 0f && overscrollPx >= thresholdPx

internal fun shouldTriggerNearEnd(
    lastVisibleItemIndex: Int?,
    itemCount: Int,
    nearEndThreshold: Int,
): Boolean {
    if (lastVisibleItemIndex == null || itemCount <= 0) return false
    val safeThreshold = nearEndThreshold.coerceAtLeast(0)
    return lastVisibleItemIndex >= (itemCount - 1) - safeThreshold
}

internal data class NearEndTriggerStep(
    val shouldFire: Boolean,
    val nextFiredForCurrentSize: Boolean,
)

internal fun evaluateNearEndTrigger(
    lastVisibleItemIndex: Int?,
    itemCount: Int,
    nearEndThreshold: Int,
    isLoadingMore: Boolean,
    firedForCurrentSize: Boolean,
): NearEndTriggerStep {
    if (itemCount <= 0) {
        return NearEndTriggerStep(shouldFire = false, nextFiredForCurrentSize = false)
    }
    val nearEnd = shouldTriggerNearEnd(
        lastVisibleItemIndex = lastVisibleItemIndex,
        itemCount = itemCount,
        nearEndThreshold = nearEndThreshold,
    )
    if (!nearEnd) {
        return NearEndTriggerStep(shouldFire = false, nextFiredForCurrentSize = false)
    }
    if (isLoadingMore || firedForCurrentSize) {
        return NearEndTriggerStep(shouldFire = false, nextFiredForCurrentSize = firedForCurrentSize)
    }
    return NearEndTriggerStep(shouldFire = true, nextFiredForCurrentSize = true)
}

/**
 * Pull-to-refresh modifier using [NestedScrollConnection] for scrollable containers, optionally
 * reporting normalized pull progress in `[0f, 1f]` for tonal Non E-Ink feedback.
 */
@Composable
fun Modifier.eInkPullToRefresh(
    enabled: Boolean = true,
    threshold: Dp = 56.dp,
    onPullProgress: ((Float) -> Unit)? = null,
    onRefresh: (() -> Unit)? = null,
): Modifier {
    if (!enabled || onRefresh == null) return this
    val density = LocalDensity.current
    val thresholdPx = with(density) { threshold.toPx() }
    val currentOnRefresh by rememberUpdatedState(onRefresh)
    val currentOnPullProgress by rememberUpdatedState(onPullProgress)

    val connection = remember(thresholdPx) {
        object : NestedScrollConnection {
            var accumulatedOverscrollPx = 0f
            var lastReportedProgress = 0f

            private fun updateOverscroll(nextOverscrollPx: Float) {
                accumulatedOverscrollPx = nextOverscrollPx
                val nextProgress = computePullProgressFraction(accumulatedOverscrollPx, thresholdPx)
                if (nextProgress != lastReportedProgress) {
                    lastReportedProgress = nextProgress
                    currentOnPullProgress?.invoke(nextProgress)
                }
            }

            override fun onPostScroll(
                consumed: Offset,
                available: Offset,
                source: NestedScrollSource,
            ): Offset {
                val next = if (consumed.y < 0f) {
                    0f
                } else {
                    accumulatePullOverscroll(
                        currentOverscrollPx = accumulatedOverscrollPx,
                        availableY = available.y,
                        isUserInput = source == NestedScrollSource.UserInput,
                    )
                }
                updateOverscroll(next)
                return Offset.Zero
            }

            override suspend fun onPreFling(available: Velocity): Velocity {
                val shouldTrigger = shouldTriggerPullToRefresh(accumulatedOverscrollPx, thresholdPx)
                updateOverscroll(0f)
                if (shouldTrigger) {
                    currentOnRefresh()
                }
                return Velocity.Zero
            }

            override suspend fun onPostFling(consumed: Velocity, available: Velocity): Velocity {
                updateOverscroll(0f)
                return Velocity.Zero
            }
        }
    }

    return this.nestedScroll(connection)
}

@Composable
private fun EInkPullToRefreshBox(
    modifier: Modifier,
    onPullToRefresh: (() -> Unit)?,
    content: @Composable (scrollModifier: Modifier) -> Unit,
) {
    val style = EInkTheme.style
    val colors = EInkTheme.colors
    if (style.isTonal && onPullToRefresh != null) {
        var pullProgress by remember(onPullToRefresh) { mutableFloatStateOf(0f) }
        Box(modifier = modifier) {
            content(
                Modifier
                    .fillMaxSize()
                    .eInkPullToRefresh(
                        enabled = true,
                        onPullProgress = { pullProgress = it },
                        onRefresh = onPullToRefresh,
                    ),
            )
            if (pullProgress > 0f) {
                Box(
                    modifier = Modifier
                        .align(Alignment.TopStart)
                        .fillMaxWidth(fraction = pullProgress.coerceIn(0f, 1f))
                        .height(2.dp)
                        .background(colors.accent),
                )
            }
        }
    } else {
        content(
            modifier.eInkPullToRefresh(
                enabled = onPullToRefresh != null,
                onRefresh = onPullToRefresh,
            ),
        )
    }
}

@Composable
private fun NearEndPaginationEffect(
    scrollStateKey: Any,
    itemCount: Int,
    nearEndThreshold: Int,
    isLoadingMore: Boolean,
    onNearEnd: (() -> Unit)?,
    lastVisibleIndexProvider: () -> Int?,
) {
    val currentOnNearEnd by rememberUpdatedState(onNearEnd)
    val currentLastVisibleIndex by rememberUpdatedState(lastVisibleIndexProvider)
    val currentIsLoadingMore by rememberUpdatedState(isLoadingMore)

    LaunchedEffect(scrollStateKey, itemCount, nearEndThreshold, onNearEnd != null) {
        if (onNearEnd == null || itemCount <= 0) return@LaunchedEffect
        var firedForCurrentSize = false
        snapshotFlow { currentLastVisibleIndex() }
            .distinctUntilChanged()
            .collect { lastVisible ->
                val step = evaluateNearEndTrigger(
                    lastVisibleItemIndex = lastVisible,
                    itemCount = itemCount,
                    nearEndThreshold = nearEndThreshold,
                    isLoadingMore = currentIsLoadingMore,
                    firedForCurrentSize = firedForCurrentSize,
                )
                firedForCurrentSize = step.nextFiredForCurrentSize
                if (step.shouldFire) {
                    currentOnNearEnd?.invoke()
                }
            }
    }
}

/**
 * Reusable zero-animation scrollable list with optional 1.dp dividers, pull-to-refresh,
 * debounced near-end pagination callback, and optional footer item.
 */
@Composable
fun <T> EInkScrollableList(
    items: List<T>,
    modifier: Modifier = Modifier,
    state: LazyListState = rememberLazyListState(),
    contentPadding: PaddingValues = PaddingValues(0.dp),
    showDividers: Boolean = true,
    key: ((index: Int, item: T) -> Any)? = null,
    onPullToRefresh: (() -> Unit)? = null,
    onNearEnd: (() -> Unit)? = null,
    nearEndThreshold: Int = 3,
    isLoadingMore: Boolean = false,
    footerContent: (@Composable () -> Unit)? = null,
    itemContent: @Composable (index: Int, item: T) -> Unit,
) {
    NearEndPaginationEffect(
        scrollStateKey = state,
        itemCount = items.size,
        nearEndThreshold = nearEndThreshold,
        isLoadingMore = isLoadingMore,
        onNearEnd = onNearEnd,
        lastVisibleIndexProvider = { state.layoutInfo.visibleItemsInfo.lastOrNull()?.index },
    )

    EInkPullToRefreshBox(
        modifier = modifier,
        onPullToRefresh = onPullToRefresh,
    ) { scrollModifier ->
        LazyColumn(
            state = state,
            contentPadding = contentPadding,
            modifier = scrollModifier,
        ) {
            itemsIndexed(
                items = items,
                key = key,
            ) { index, item ->
                Column(modifier = Modifier.fillMaxWidth()) {
                    if (showDividers && index > 0) {
                        EInkDivider(thickness = 1.dp)
                    }
                    itemContent(index, item)
                }
            }
            if (footerContent != null) {
                item(key = "__eink_list_footer__") {
                    footerContent()
                }
            }
        }
    }
}

/**
 * Reusable zero-animation scrollable grid with pull-to-refresh and debounced near-end callback.
 */
@Composable
fun <T> EInkScrollableGrid(
    items: List<T>,
    columns: Int,
    modifier: Modifier = Modifier,
    state: LazyGridState = rememberLazyGridState(),
    contentPadding: PaddingValues = PaddingValues(0.dp),
    horizontalArrangement: Arrangement.Horizontal = Arrangement.spacedBy(0.dp),
    verticalArrangement: Arrangement.Vertical = Arrangement.spacedBy(0.dp),
    key: ((index: Int, item: T) -> Any)? = null,
    onPullToRefresh: (() -> Unit)? = null,
    onNearEnd: (() -> Unit)? = null,
    nearEndThreshold: Int = 4,
    isLoadingMore: Boolean = false,
    itemContent: @Composable (index: Int, item: T) -> Unit,
) {
    NearEndPaginationEffect(
        scrollStateKey = state,
        itemCount = items.size,
        nearEndThreshold = nearEndThreshold,
        isLoadingMore = isLoadingMore,
        onNearEnd = onNearEnd,
        lastVisibleIndexProvider = { state.layoutInfo.visibleItemsInfo.lastOrNull()?.index },
    )

    EInkPullToRefreshBox(
        modifier = modifier,
        onPullToRefresh = onPullToRefresh,
    ) { scrollModifier ->
        LazyVerticalGrid(
            columns = GridCells.Fixed(columns.coerceAtLeast(1)),
            state = state,
            contentPadding = contentPadding,
            horizontalArrangement = horizontalArrangement,
            verticalArrangement = verticalArrangement,
            modifier = scrollModifier,
        ) {
            gridItemsIndexed(
                items = items,
                key = key,
            ) { index, item ->
                itemContent(index, item)
            }
        }
    }
}
