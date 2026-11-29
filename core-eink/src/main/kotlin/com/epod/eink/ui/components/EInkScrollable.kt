package com.epod.eink.ui.components

import androidx.compose.foundation.Canvas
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
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.input.nestedscroll.NestedScrollConnection
import androidx.compose.ui.input.nestedscroll.NestedScrollSource
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.Velocity
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import com.epod.eink.ui.theme.EInkTheme
import kotlin.math.roundToInt
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.isActive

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

internal data class PullPreScrollResult(
    val nextOverscrollPx: Float,
    val consumedY: Float,
)

internal fun unwindPullOverscrollOnPreScroll(
    currentOverscrollPx: Float,
    availableY: Float,
    isUserInput: Boolean,
): PullPreScrollResult {
    val safeCurrent = if (currentOverscrollPx.isFinite()) currentOverscrollPx.coerceAtLeast(0f) else 0f
    if (!isUserInput || safeCurrent <= 0f || !availableY.isFinite() || availableY >= 0f) {
        return PullPreScrollResult(nextOverscrollPx = safeCurrent, consumedY = 0f)
    }
    val next = (safeCurrent + availableY).coerceAtLeast(0f)
    return PullPreScrollResult(
        nextOverscrollPx = next,
        consumedY = next - safeCurrent,
    )
}

internal const val PULL_REFRESH_SWEEP_PERIOD_MS = 1_150L
internal const val PULL_REFRESH_FADE_OUT_MS = 160L
internal const val PULL_REFRESH_HOLD_MS = 450L

internal data class IndeterminateBarSpan(
    val startFraction: Float,
    val endFraction: Float,
)

private fun easeOutCubic(t: Float): Float {
    val inv = 1f - t
    return 1f - inv * inv * inv
}

private fun easeInOutCubic(t: Float): Float = if (t < 0.5f) {
    4f * t * t * t
} else {
    val k = -2f * t + 2f
    1f - (k * k * k) / 2f
}

internal fun computeIndeterminateSweepSpan(phase: Float): IndeterminateBarSpan {
    val p = if (!phase.isFinite()) {
        0f
    } else {
        val raw = phase % 1f
        if (raw < 0f) raw + 1f else raw
    }
    val head = easeOutCubic((p / 0.72f).coerceIn(0f, 1f))
    val tail = easeInOutCubic(((p - 0.22f) / 0.78f).coerceIn(0f, 1f))
    val start = tail.coerceIn(0f, 1f)
    val end = head.coerceIn(start, 1f)
    return IndeterminateBarSpan(startFraction = start, endFraction = end)
}

internal fun computePullBarVisibleFraction(
    pullProgress: Float,
    isRefreshing: Boolean,
    holdActive: Boolean,
): Float = if (isRefreshing || holdActive) {
    1f
} else if (pullProgress.isFinite()) {
    pullProgress.coerceIn(0f, 1f)
} else {
    0f
}

/**
 * Animated 2.dp top pull/indeterminate sweep refresh bar for tonal Non E-Ink mode.
 * No-ops completely in strict E-Ink mode and gates animation frames to `RESUMED` + interactive screen.
 */
@Composable
fun EInkTopRefreshBar(
    pullProgress: Float,
    isRefreshing: Boolean,
    holdActive: Boolean = false,
    modifier: Modifier = Modifier,
) {
    if (!EInkTheme.style.isTonal) return

    val lifecycleOwner = LocalLifecycleOwner.current
    val isScreenInteractive = rememberIsScreenInteractive()
    var sweepPhase by remember { mutableFloatStateOf(0f) }
    var fadeAlpha by remember { mutableFloatStateOf(0f) }
    var isFadingOut by remember { mutableStateOf(false) }
    var hadActiveSweep by remember { mutableStateOf(false) }

    val isSweeping = isRefreshing || holdActive
    val isPulling = !isSweeping && pullProgress.isFinite() && pullProgress > 0f

    LaunchedEffect(isSweeping, isPulling, isScreenInteractive, lifecycleOwner) {
        when {
            isSweeping -> {
                hadActiveSweep = true
                isFadingOut = false
                fadeAlpha = 1f
                if (!isScreenInteractive) return@LaunchedEffect
                lifecycleOwner.lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
                    var lastNanos = 0L
                    val periodNs = PULL_REFRESH_SWEEP_PERIOD_MS * 1_000_000f
                    while (isActive) {
                        withFrameNanos { frameTimeNanos ->
                            if (lastNanos != 0L) {
                                val dtNs = (frameTimeNanos - lastNanos).coerceAtLeast(0L)
                                sweepPhase = (sweepPhase + dtNs.toFloat() / periodNs) % 1f
                            }
                            lastNanos = frameTimeNanos
                        }
                    }
                }
            }

            isPulling -> {
                hadActiveSweep = false
                isFadingOut = false
                fadeAlpha = 1f
                sweepPhase = 0f
            }

            else -> {
                if (!hadActiveSweep) {
                    isFadingOut = false
                    fadeAlpha = 0f
                    sweepPhase = 0f
                    return@LaunchedEffect
                }
                if (!isScreenInteractive) {
                    hadActiveSweep = false
                    isFadingOut = false
                    fadeAlpha = 0f
                    sweepPhase = 0f
                    return@LaunchedEffect
                }
                isFadingOut = true
                fadeAlpha = 1f
                val fadeDurationNs = PULL_REFRESH_FADE_OUT_MS * 1_000_000f
                val periodNs = PULL_REFRESH_SWEEP_PERIOD_MS * 1_000_000f
                lifecycleOwner.lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
                    var startNanos = 0L
                    var lastNanos = 0L
                    var finished = false
                    while (isActive && !finished) {
                        withFrameNanos { frameTimeNanos ->
                            if (startNanos == 0L) {
                                startNanos = frameTimeNanos
                                lastNanos = frameTimeNanos
                            }
                            val dtNs = (frameTimeNanos - lastNanos).coerceAtLeast(0L)
                            lastNanos = frameTimeNanos
                            sweepPhase = (sweepPhase + dtNs.toFloat() / periodNs) % 1f
                            val elapsedNs = (frameTimeNanos - startNanos).coerceAtLeast(0L)
                            if (elapsedNs >= fadeDurationNs) {
                                fadeAlpha = 0f
                                finished = true
                            } else {
                                fadeAlpha = (1f - elapsedNs.toFloat() / fadeDurationNs).coerceIn(0f, 1f)
                            }
                        }
                    }
                    if (finished) {
                        isFadingOut = false
                        hadActiveSweep = false
                        sweepPhase = 0f
                    }
                }
            }
        }
    }

    if (isSweeping || isPulling || isFadingOut) {
        val colors = EInkTheme.colors
        val currentPullProgress by rememberUpdatedState(pullProgress)
        Canvas(
            modifier = modifier
                .fillMaxWidth()
                .height(2.dp),
        ) {
            val pull = currentPullProgress
            if (!isSweeping && !isFadingOut && pull.isFinite() && pull > 0f) {
                val clamped = pull.coerceIn(0f, 1f)
                val barWidth = size.width * clamped
                val left = (size.width - barWidth) * 0.5f
                if (barWidth > 0f) {
                    drawRect(
                        color = colors.accent,
                        topLeft = Offset(left, 0f),
                        size = Size(barWidth, size.height),
                    )
                }
            } else {
                val alpha = fadeAlpha.coerceIn(0f, 1f)
                if (alpha <= 0f) return@Canvas
                drawRect(
                    color = colors.trackUnfilled.copy(alpha = colors.trackUnfilled.alpha * alpha),
                    topLeft = Offset.Zero,
                    size = size,
                )
                val span = computeIndeterminateSweepSpan(sweepPhase)
                val spanWidth = (span.endFraction - span.startFraction).coerceAtLeast(0f) * size.width
                if (spanWidth > 0f) {
                    drawRect(
                        color = colors.accent.copy(alpha = colors.accent.alpha * alpha),
                        topLeft = Offset(span.startFraction * size.width, 0f),
                        size = Size(spanWidth, size.height),
                    )
                }
            }
        }
    }
}

private const val COLLAPSE_FLING_VELOCITY_THRESHOLD_PX_PER_SEC = 150f

/**
 * Advances bar collapse offset in pixels for a user scroll delta, where negative [scrollDeltaY]
 * (content scrolling down) collapses bars toward [maxCollapsePx] and positive expands toward `0f`.
 */
fun stepBarCollapsePx(
    currentPx: Float,
    scrollDeltaY: Float,
    maxCollapsePx: Float,
    enabled: Boolean = true,
    lockExpanded: Boolean = false,
): Float {
    if (!enabled || lockExpanded || !maxCollapsePx.isFinite() || maxCollapsePx <= 0f) return 0f
    val safeCurrent = if (currentPx.isFinite()) currentPx.coerceIn(0f, maxCollapsePx) else 0f
    if (!scrollDeltaY.isFinite() || scrollDeltaY == 0f) return safeCurrent
    return (safeCurrent - scrollDeltaY).coerceIn(0f, maxCollapsePx)
}

/**
 * Snaps bar collapse offset cleanly to `0f` or [maxCollapsePx] on fling end based on [velocityY]
 * and halfway threshold so collapsible chrome never lingers partway open.
 */
fun snapBarCollapsePx(
    currentPx: Float,
    maxCollapsePx: Float,
    velocityY: Float,
): Float {
    if (!maxCollapsePx.isFinite() || maxCollapsePx <= 0f) return 0f
    val safeCurrent = if (currentPx.isFinite()) currentPx.coerceIn(0f, maxCollapsePx) else 0f
    val safeVelocity = if (velocityY.isFinite()) velocityY else 0f
    return when {
        safeVelocity <= -COLLAPSE_FLING_VELOCITY_THRESHOLD_PX_PER_SEC -> maxCollapsePx
        safeVelocity >= COLLAPSE_FLING_VELOCITY_THRESHOLD_PX_PER_SEC -> 0f
        safeCurrent >= maxCollapsePx * 0.5f -> maxCollapsePx
        else -> 0f
    }
}

internal data class CollapsibleBarMetrics(
    val visibleHeightPx: Int,
    val offsetYPx: Int,
)

internal fun clampCollapseFraction(collapseFraction: Float): Float =
    if (collapseFraction.isFinite()) collapseFraction.coerceIn(0f, 1f) else 0f

internal fun computeCollapsibleBarMetrics(
    fullHeightPx: Int,
    collapseFraction: Float,
    collapseTowardTop: Boolean,
): CollapsibleBarMetrics {
    val safeHeight = fullHeightPx.coerceAtLeast(0)
    val clamped = clampCollapseFraction(collapseFraction)
    if (clamped <= 0f || safeHeight == 0) {
        return CollapsibleBarMetrics(visibleHeightPx = safeHeight, offsetYPx = 0)
    }
    val visibleHeight = ((1f - clamped) * safeHeight).roundToInt().coerceIn(0, safeHeight)
    val offsetY = if (collapseTowardTop) -(safeHeight - visibleHeight) else 0
    return CollapsibleBarMetrics(visibleHeightPx = visibleHeight, offsetYPx = offsetY)
}

@Stable
class EInkScrollBarCollapseState internal constructor(
    private val maxCollapsePx: Float,
    enabled: Boolean,
    lockExpanded: Boolean,
    canScroll: Boolean,
) {
    private var enabledState by mutableStateOf(enabled)
    private var lockExpandedState by mutableStateOf(lockExpanded)
    private var canScrollState by mutableStateOf(canScroll)
    private var preserveCollapseWhenFitsState by mutableStateOf(false)
    private var collapsePx by mutableFloatStateOf(0f)

    private fun canAcceptOrMaintainCollapse(): Boolean =
        canScrollState || (preserveCollapseWhenFitsState && collapsePx > 0f)

    val collapseFraction: Float
        get() = if (!enabledState || lockExpandedState || !canAcceptOrMaintainCollapse() || maxCollapsePx <= 0f) {
            0f
        } else {
            (collapsePx / maxCollapsePx).coerceIn(0f, 1f)
        }

    internal fun updateConditions(
        enabled: Boolean,
        lockExpanded: Boolean,
        canScroll: Boolean,
        preserveCollapseWhenContentFits: Boolean = false,
    ) {
        if (enabledState != enabled) enabledState = enabled
        if (lockExpandedState != lockExpanded) lockExpandedState = lockExpanded
        if (canScrollState != canScroll) canScrollState = canScroll
        if (preserveCollapseWhenFitsState != preserveCollapseWhenContentFits) {
            preserveCollapseWhenFitsState = preserveCollapseWhenContentFits
        }
        val shouldResetForScrollability = !canScroll && !(preserveCollapseWhenContentFits && collapsePx > 0f)
        if ((!enabled || lockExpanded || shouldResetForScrollability) && collapsePx != 0f) {
            collapsePx = 0f
        }
    }

    fun expand() {
        collapsePx = 0f
    }

    val nestedScrollConnection: NestedScrollConnection = object : NestedScrollConnection {
        override fun onPreScroll(
            available: Offset,
            source: NestedScrollSource,
        ): Offset {
            if (!enabledState || lockExpandedState || !canAcceptOrMaintainCollapse() || source != NestedScrollSource.UserInput) {
                return Offset.Zero
            }
            collapsePx = stepBarCollapsePx(
                currentPx = collapsePx,
                scrollDeltaY = available.y,
                maxCollapsePx = maxCollapsePx,
                enabled = enabledState,
                lockExpanded = lockExpandedState,
            )
            return Offset.Zero
        }

        override suspend fun onPostFling(
            consumed: Velocity,
            available: Velocity,
        ): Velocity {
            if (!enabledState || lockExpandedState || !canAcceptOrMaintainCollapse()) {
                return Velocity.Zero
            }
            collapsePx = snapBarCollapsePx(
                currentPx = collapsePx,
                maxCollapsePx = maxCollapsePx,
                velocityY = consumed.y + available.y,
            )
            return Velocity.Zero
        }
    }
}

/**
 * Remembers coordinated scroll-collapse state for top and bottom chrome bars.
 */
@Composable
fun rememberEInkScrollBarCollapseState(
    enabled: Boolean,
    lockExpanded: Boolean = false,
    canScroll: Boolean = true,
    resetKey: Any? = Unit,
    preserveCollapseWhenContentFits: Boolean = true,
): EInkScrollBarCollapseState {
    val density = LocalDensity.current
    val maxCollapsePx = with(density) { 56.dp.toPx() }.coerceAtLeast(1f)
    val state = remember(maxCollapsePx) {
        EInkScrollBarCollapseState(
            maxCollapsePx = maxCollapsePx,
            enabled = enabled,
            lockExpanded = lockExpanded,
            canScroll = canScroll,
        )
    }
    state.updateConditions(
        enabled = enabled,
        lockExpanded = lockExpanded,
        canScroll = canScroll,
        preserveCollapseWhenContentFits = preserveCollapseWhenContentFits,
    )
    LaunchedEffect(enabled, lockExpanded, resetKey) {
        state.expand()
    }
    if (!preserveCollapseWhenContentFits) {
        LaunchedEffect(canScroll) {
            state.expand()
        }
    }
    return state
}

/**
 * Wraps a top or bottom bar so it clips and slides cleanly out of the viewport as [collapseFraction]
 * moves from `0f` to `1f`.
 */
@Composable
fun EInkCollapsibleBar(
    collapseFraction: () -> Float,
    collapseTowardTop: Boolean,
    modifier: Modifier = Modifier,
    content: @Composable () -> Unit,
) {
    Layout(
        content = content,
        modifier = modifier.clipToBounds(),
    ) { measurables, constraints ->
        if (measurables.isEmpty()) {
            return@Layout layout(constraints.minWidth, constraints.minHeight) {}
        }
        val clamped = clampCollapseFraction(collapseFraction())
        val childConstraints = if (clamped <= 0f) constraints else constraints.copy(minHeight = 0)
        val placeables = measurables.map { it.measure(childConstraints) }
        val fullWidth = placeables.maxOf { it.width }.coerceIn(
            constraints.minWidth,
            if (constraints.hasBoundedWidth) constraints.maxWidth else Int.MAX_VALUE,
        )
        val fullHeight = placeables.maxOf { it.height }
        if (clamped <= 0f) {
            val passHeight = fullHeight.coerceIn(
                constraints.minHeight,
                if (constraints.hasBoundedHeight) constraints.maxHeight else Int.MAX_VALUE,
            )
            layout(fullWidth, passHeight) {
                placeables.forEach { it.placeRelative(0, 0) }
            }
        } else {
            val metrics = computeCollapsibleBarMetrics(
                fullHeightPx = fullHeight,
                collapseFraction = clamped,
                collapseTowardTop = collapseTowardTop,
            )
            layout(fullWidth, metrics.visibleHeightPx) {
                if (metrics.visibleHeightPx > 0) {
                    placeables.forEach { it.placeRelative(0, metrics.offsetYPx) }
                }
            }
        }
    }
}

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
    consumeTopOverscroll: Boolean = false,
    onPullProgress: ((Float) -> Unit)? = null,
    onRefresh: (() -> Unit)? = null,
): Modifier {
    if (!enabled || onRefresh == null) return this
    val density = LocalDensity.current
    val thresholdPx = with(density) { threshold.toPx() }
    val currentOnRefresh by rememberUpdatedState(onRefresh)
    val currentOnPullProgress by rememberUpdatedState(onPullProgress)
    val currentConsumeTopOverscroll by rememberUpdatedState(consumeTopOverscroll)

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

            override fun onPreScroll(
                available: Offset,
                source: NestedScrollSource,
            ): Offset {
                val result = unwindPullOverscrollOnPreScroll(
                    currentOverscrollPx = accumulatedOverscrollPx,
                    availableY = available.y,
                    isUserInput = source == NestedScrollSource.UserInput,
                )
                if (result.nextOverscrollPx != accumulatedOverscrollPx) {
                    updateOverscroll(result.nextOverscrollPx)
                }
                return Offset(0f, result.consumedY)
            }

            override fun onPostScroll(
                consumed: Offset,
                available: Offset,
                source: NestedScrollSource,
            ): Offset {
                if (source == NestedScrollSource.UserInput && available.y > 0f) {
                    val next = accumulatePullOverscroll(
                        currentOverscrollPx = accumulatedOverscrollPx,
                        availableY = available.y,
                        isUserInput = true,
                    )
                    updateOverscroll(next)
                    return if (currentConsumeTopOverscroll) Offset(0f, available.y) else Offset.Zero
                }
                if (consumed.y < 0f && accumulatedOverscrollPx > 0f) {
                    updateOverscroll(0f)
                }
                return Offset.Zero
            }

            override suspend fun onPreFling(available: Velocity): Velocity {
                val shouldTrigger = shouldTriggerPullToRefresh(accumulatedOverscrollPx, thresholdPx)
                if (shouldTrigger) {
                    currentOnRefresh()
                }
                updateOverscroll(0f)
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
    isRefreshing: Boolean,
    content: @Composable (scrollModifier: Modifier) -> Unit,
) {
    val style = EInkTheme.style
    if (style.isTonal && (onPullToRefresh != null || isRefreshing)) {
        var pullProgress by remember { mutableFloatStateOf(0f) }
        var holdTrigger by remember { mutableIntStateOf(0) }
        var holdActive by remember { mutableStateOf(false) }
        val currentOnPullToRefresh by rememberUpdatedState(onPullToRefresh)

        LaunchedEffect(onPullToRefresh != null) {
            if (onPullToRefresh == null) {
                pullProgress = 0f
            }
        }

        LaunchedEffect(holdTrigger) {
            if (holdTrigger > 0) {
                holdActive = true
                delay(PULL_REFRESH_HOLD_MS)
                holdActive = false
            }
        }

        Box(modifier = modifier) {
            content(
                Modifier
                    .fillMaxSize()
                    .eInkPullToRefresh(
                        enabled = onPullToRefresh != null,
                        consumeTopOverscroll = true,
                        onPullProgress = { pullProgress = it },
                        onRefresh = {
                            holdActive = true
                            holdTrigger++
                            currentOnPullToRefresh?.invoke()
                        },
                    ),
            )
            EInkTopRefreshBar(
                pullProgress = pullProgress,
                isRefreshing = isRefreshing,
                holdActive = holdActive,
                modifier = Modifier.align(Alignment.TopCenter),
            )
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
    isRefreshing: Boolean = false,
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
        isRefreshing = isRefreshing,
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
    isRefreshing: Boolean = false,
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
        isRefreshing = isRefreshing,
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
