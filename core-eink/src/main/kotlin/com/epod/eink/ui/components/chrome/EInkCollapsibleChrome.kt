package com.epod.eink.ui.components

import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.grid.LazyGridState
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
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.nestedscroll.NestedScrollConnection
import androidx.compose.ui.input.nestedscroll.NestedScrollSource
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.SubcomposeLayout
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.Velocity
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import com.epod.eink.ui.theme.EInkTheme
import com.epod.eink.ui.theme.LocalEInkAnimationsEnabled
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlin.math.roundToLong
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.isActive

internal const val BAR_HIDE_SCROLL_THRESHOLD_DP = 24f
internal const val BAR_SHOW_SCROLL_THRESHOLD_DP = 16f
internal const val BAR_FLING_VELOCITY_THRESHOLD_DP_PER_SEC = 250f
internal const val BAR_HIDE_DURATION_MS = 220L
internal const val BAR_SHOW_DURATION_MS = 180L

internal fun clampCollapseFraction(collapseFraction: Float): Float =
    if (collapseFraction.isFinite()) collapseFraction.coerceIn(0f, 1f) else 0f

internal fun isFirstItemExposingTopPadding(
    firstVisibleItemIndex: Int?,
    firstVisibleItemOffsetPx: Int,
    beforeContentPaddingPx: Int,
): Boolean {
    if (firstVisibleItemIndex == null) return true
    if (beforeContentPaddingPx <= 0) return false
    return firstVisibleItemIndex == 0 && (firstVisibleItemOffsetPx + beforeContentPaddingPx) > 0
}

/**
 * Returns whether [LazyListState] is still exposing the top `contentPadding` above item 0.
 */
fun LazyListState.isExposingTopContentPadding(): Boolean {
    val firstVisible = layoutInfo.visibleItemsInfo.firstOrNull()
    return isFirstItemExposingTopPadding(
        firstVisibleItemIndex = firstVisible?.index,
        firstVisibleItemOffsetPx = firstVisible?.offset ?: 0,
        beforeContentPaddingPx = layoutInfo.beforeContentPadding,
    )
}

/**
 * Returns whether [LazyGridState] is still exposing the top `contentPadding` above item 0.
 */
fun LazyGridState.isExposingTopContentPadding(): Boolean {
    val firstVisible = layoutInfo.visibleItemsInfo.firstOrNull()
    return isFirstItemExposingTopPadding(
        firstVisibleItemIndex = firstVisible?.index,
        firstVisibleItemOffsetPx = firstVisible?.offset?.y ?: 0,
        beforeContentPaddingPx = layoutInfo.beforeContentPadding,
    )
}

internal data class BarScrollDecision(
    val nextAccumulatedDeltaPx: Float,
    val nextTargetCollapsed: Boolean,
)

internal fun evaluateBarCollapseScrollStep(
    currentTargetCollapsed: Boolean,
    accumulatedDeltaPx: Float,
    scrollDeltaY: Float,
    hideThresholdPx: Float,
    showThresholdPx: Float,
    isNearTop: Boolean,
    enabled: Boolean,
    lockExpanded: Boolean,
): BarScrollDecision {
    if (!enabled || lockExpanded) {
        return BarScrollDecision(nextAccumulatedDeltaPx = 0f, nextTargetCollapsed = false)
    }
    val safeAccum = if (accumulatedDeltaPx.isFinite()) accumulatedDeltaPx else 0f
    if (!scrollDeltaY.isFinite() || scrollDeltaY == 0f) {
        return if (isNearTop && currentTargetCollapsed) {
            BarScrollDecision(nextAccumulatedDeltaPx = 0f, nextTargetCollapsed = false)
        } else {
            BarScrollDecision(nextAccumulatedDeltaPx = safeAccum, nextTargetCollapsed = currentTargetCollapsed)
        }
    }
    val safeHide = if (hideThresholdPx.isFinite()) hideThresholdPx.coerceAtLeast(1f) else 1f
    val safeShow = if (showThresholdPx.isFinite()) showThresholdPx.coerceAtLeast(1f) else 1f

    if (currentTargetCollapsed && scrollDeltaY < 0f) {
        return if (isNearTop) {
            BarScrollDecision(
                nextAccumulatedDeltaPx = scrollDeltaY.coerceIn(-safeHide * 2f, 0f),
                nextTargetCollapsed = false,
            )
        } else {
            BarScrollDecision(nextAccumulatedDeltaPx = 0f, nextTargetCollapsed = true)
        }
    }
    if (!currentTargetCollapsed && !isNearTop && scrollDeltaY > 0f) {
        return BarScrollDecision(nextAccumulatedDeltaPx = 0f, nextTargetCollapsed = false)
    }

    val rawNext = if ((scrollDeltaY < 0f && safeAccum > 0f) || (scrollDeltaY > 0f && safeAccum < 0f)) {
        scrollDeltaY
    } else {
        safeAccum + scrollDeltaY
    }
    val nextAccum = rawNext.coerceIn(-safeHide * 2f, safeShow * 2f)

    if (isNearTop) {
        return if (scrollDeltaY < 0f) {
            BarScrollDecision(nextAccumulatedDeltaPx = nextAccum, nextTargetCollapsed = false)
        } else {
            BarScrollDecision(nextAccumulatedDeltaPx = 0f, nextTargetCollapsed = false)
        }
    }

    return when {
        !currentTargetCollapsed && nextAccum <= -safeHide ->
            BarScrollDecision(nextAccumulatedDeltaPx = 0f, nextTargetCollapsed = true)
        currentTargetCollapsed && nextAccum >= safeShow ->
            BarScrollDecision(nextAccumulatedDeltaPx = 0f, nextTargetCollapsed = false)
        else ->
            BarScrollDecision(nextAccumulatedDeltaPx = nextAccum, nextTargetCollapsed = currentTargetCollapsed)
    }
}

internal data class BarFlingDecision(
    val nextTargetCollapsed: Boolean,
    val pendingHideAfterTopZone: Boolean,
)

internal fun evaluateBarCollapseFling(
    currentTargetCollapsed: Boolean,
    velocityY: Float,
    flingVelocityThresholdPx: Float,
    isNearTop: Boolean,
    enabled: Boolean,
    lockExpanded: Boolean,
): BarFlingDecision {
    if (!enabled || lockExpanded) {
        return BarFlingDecision(nextTargetCollapsed = false, pendingHideAfterTopZone = false)
    }
    val safeThreshold = if (flingVelocityThresholdPx.isFinite()) flingVelocityThresholdPx.coerceAtLeast(1f) else 1f
    val safeVelocity = if (velocityY.isFinite()) velocityY else 0f
    return when {
        safeVelocity <= -safeThreshold -> {
            if (isNearTop) {
                BarFlingDecision(nextTargetCollapsed = false, pendingHideAfterTopZone = true)
            } else {
                BarFlingDecision(nextTargetCollapsed = true, pendingHideAfterTopZone = false)
            }
        }
        safeVelocity >= safeThreshold -> {
            BarFlingDecision(nextTargetCollapsed = false, pendingHideAfterTopZone = false)
        }
        else -> {
            BarFlingDecision(
                nextTargetCollapsed = if (isNearTop) false else currentTargetCollapsed,
                pendingHideAfterTopZone = false,
            )
        }
    }
}

internal fun computeBarAnimationDurationMs(
    startFraction: Float,
    targetFraction: Float,
    baseDurationMs: Long,
): Long {
    val distance = abs(clampCollapseFraction(targetFraction) - clampCollapseFraction(startFraction))
    if (distance <= 0f || baseDurationMs <= 0L) return 0L
    return (baseDurationMs * distance).roundToLong().coerceAtLeast(16L)
}

internal fun interpolateBarCollapseFraction(
    startFraction: Float,
    targetFraction: Float,
    linearProgress: Float,
): Float {
    val safeStart = clampCollapseFraction(startFraction)
    val safeTarget = clampCollapseFraction(targetFraction)
    val t = if (linearProgress.isFinite()) linearProgress.coerceIn(0f, 1f) else 0f
    if (t <= 0f) return safeStart
    if (t >= 1f) return safeTarget
    return clampCollapseFraction(safeStart + (safeTarget - safeStart) * easeOutCubic(t))
}

internal data class OverlayBarOffsets(
    val topOffsetYPx: Int,
    val bottomOffsetYPx: Int,
    val visibleTopBarBottomPx: Int,
    val showTopBar: Boolean,
    val showBottomBar: Boolean,
)

internal fun computeOverlayBarOffsets(
    topBarHeightPx: Int,
    bottomBarHeightPx: Int,
    collapseFraction: Float,
    bottomCollapseFraction: Float = collapseFraction,
): OverlayBarOffsets {
    val safeTop = topBarHeightPx.coerceAtLeast(0)
    val safeBottom = bottomBarHeightPx.coerceAtLeast(0)
    val clampedTop = clampCollapseFraction(collapseFraction)
    val clampedBottom = clampCollapseFraction(bottomCollapseFraction)
    val topCollapsePx = (safeTop * clampedTop).roundToInt().coerceIn(0, safeTop)
    val bottomCollapsePx = (safeBottom * clampedBottom).roundToInt().coerceIn(0, safeBottom)
    val visibleTopBottom = (safeTop - topCollapsePx).coerceAtLeast(0)
    return OverlayBarOffsets(
        topOffsetYPx = -topCollapsePx,
        bottomOffsetYPx = bottomCollapsePx,
        visibleTopBarBottomPx = visibleTopBottom,
        showTopBar = safeTop > 0 && visibleTopBottom > 0,
        showBottomBar = safeBottom > 0 && bottomCollapsePx < safeBottom,
    )
}

internal fun resolveEffectiveBarScrollDeltaY(
    consumedY: Float,
    availableY: Float,
    currentTargetCollapsed: Boolean,
    isUserInput: Boolean,
    allowBoundaryOverscroll: Boolean,
): Float {
    val safeConsumed = if (consumedY.isFinite()) consumedY else 0f
    if (!allowBoundaryOverscroll || !isUserInput || !availableY.isFinite()) {
        return safeConsumed
    }
    val boundaryDelta = when {
        availableY > 0f && currentTargetCollapsed -> availableY
        availableY < 0f && !currentTargetCollapsed -> availableY
        else -> 0f
    }
    return safeConsumed + boundaryDelta
}

@Stable
class EInkScrollBarCollapseState internal constructor(
    private val hideThresholdPx: Float,
    private val showThresholdPx: Float,
    private val flingVelocityThresholdPx: Float,
    enabled: Boolean,
    lockExpanded: Boolean,
    canScroll: Boolean,
    isNearTopProvider: () -> Boolean = { false },
    initialCollapsed: Boolean = false,
    expandWhenCannotScroll: Boolean = true,
    allowBoundaryOverscroll: Boolean = false,
    onScrollCollapseTargetChanged: ((Boolean) -> Unit)? = null,
) {
    private var enabledState by mutableStateOf(enabled)
    private var lockExpandedState by mutableStateOf(lockExpanded)
    private var canScrollState by mutableStateOf(canScroll)
    private var isNearTopProviderState: () -> Boolean = isNearTopProvider
    private var expandWhenCannotScrollState: Boolean = expandWhenCannotScroll
    private var allowBoundaryOverscrollState: Boolean = allowBoundaryOverscroll
    private var onScrollCollapseTargetChangedState: ((Boolean) -> Unit)? = onScrollCollapseTargetChanged
    private var accumulatedDeltaPx: Float = 0f
    private var pendingHideFromFling: Boolean = false

    private val startCollapsed = enabled && !lockExpanded && initialCollapsed

    var targetCollapsed by mutableStateOf(startCollapsed)
        private set

    private var animatedFraction by mutableFloatStateOf(if (startCollapsed) 1f else 0f)

    internal var animationGeneration by mutableIntStateOf(0)
        private set

    val collapseFraction: Float
        get() = if (!enabledState) 0f else clampCollapseFraction(animatedFraction)

    private fun setTargetCollapsedFromScroll(collapsed: Boolean) {
        if (targetCollapsed != collapsed) {
            targetCollapsed = collapsed
            onScrollCollapseTargetChangedState?.invoke(collapsed)
        }
    }

    internal fun setAnimatedFraction(fraction: Float) {
        animatedFraction = clampCollapseFraction(fraction)
    }

    internal fun snapToTarget() {
        val target = if (enabledState && targetCollapsed) 1f else 0f
        if (animatedFraction != target) {
            animatedFraction = target
            animationGeneration++
        }
    }

    fun expand() {
        accumulatedDeltaPx = 0f
        pendingHideFromFling = false
        if (targetCollapsed) {
            targetCollapsed = false
        }
    }

    fun collapse() {
        accumulatedDeltaPx = 0f
        pendingHideFromFling = false
        if (enabledState && !lockExpandedState && !targetCollapsed) {
            targetCollapsed = true
        }
    }

    fun snapExpanded() {
        accumulatedDeltaPx = 0f
        pendingHideFromFling = false
        val changed = targetCollapsed || animatedFraction != 0f
        targetCollapsed = false
        animatedFraction = 0f
        if (changed) {
            animationGeneration++
        }
    }

    fun snapCollapsed() {
        accumulatedDeltaPx = 0f
        pendingHideFromFling = false
        if (!enabledState || lockExpandedState) return
        val changed = !targetCollapsed || animatedFraction != 1f
        targetCollapsed = true
        animatedFraction = 1f
        if (changed) {
            animationGeneration++
        }
    }

    internal fun updateConditions(
        enabled: Boolean,
        lockExpanded: Boolean,
        canScroll: Boolean,
        isNearTopProvider: () -> Boolean = isNearTopProviderState,
        expandWhenCannotScroll: Boolean = expandWhenCannotScrollState,
        allowBoundaryOverscroll: Boolean = allowBoundaryOverscrollState,
        onScrollCollapseTargetChanged: ((Boolean) -> Unit)? = onScrollCollapseTargetChangedState,
    ) {
        isNearTopProviderState = isNearTopProvider
        expandWhenCannotScrollState = expandWhenCannotScroll
        allowBoundaryOverscrollState = allowBoundaryOverscroll
        onScrollCollapseTargetChangedState = onScrollCollapseTargetChanged
        if (enabledState != enabled) enabledState = enabled
        if (lockExpandedState != lockExpanded) lockExpandedState = lockExpanded
        if (canScrollState != canScroll) canScrollState = canScroll
        if (!enabled) {
            snapExpanded()
        } else if (lockExpanded || (expandWhenCannotScroll && !canScroll)) {
            expand()
        }
    }

    internal fun onNearTopChanged(isNearTop: Boolean) {
        if (isNearTop) {
            pendingHideFromFling = false
            setTargetCollapsedFromScroll(false)
        } else if (enabledState && !lockExpandedState && canScrollState) {
            if (pendingHideFromFling) {
                setTargetCollapsedFromScroll(true)
                pendingHideFromFling = false
                accumulatedDeltaPx = 0f
            } else if (!targetCollapsed && accumulatedDeltaPx <= -hideThresholdPx) {
                setTargetCollapsedFromScroll(true)
                accumulatedDeltaPx = 0f
            }
        }
    }

    val nestedScrollConnection: NestedScrollConnection = object : NestedScrollConnection {
        override fun onPostScroll(
            consumed: Offset,
            available: Offset,
            source: NestedScrollSource,
        ): Offset {
            if (!enabledState || lockExpandedState || (!canScrollState && !allowBoundaryOverscrollState)) {
                return Offset.Zero
            }
            val nearTop = isNearTopProviderState()
            if (source == NestedScrollSource.UserInput) {
                pendingHideFromFling = false
                val effectiveDeltaY = resolveEffectiveBarScrollDeltaY(
                    consumedY = consumed.y,
                    availableY = available.y,
                    currentTargetCollapsed = targetCollapsed,
                    isUserInput = true,
                    allowBoundaryOverscroll = allowBoundaryOverscrollState,
                )
                val decision = evaluateBarCollapseScrollStep(
                    currentTargetCollapsed = targetCollapsed,
                    accumulatedDeltaPx = accumulatedDeltaPx,
                    scrollDeltaY = effectiveDeltaY,
                    hideThresholdPx = hideThresholdPx,
                    showThresholdPx = showThresholdPx,
                    isNearTop = nearTop,
                    enabled = enabledState,
                    lockExpanded = lockExpandedState,
                )
                accumulatedDeltaPx = decision.nextAccumulatedDeltaPx
                setTargetCollapsedFromScroll(decision.nextTargetCollapsed)
            } else {
                if (nearTop) {
                    pendingHideFromFling = false
                    setTargetCollapsedFromScroll(false)
                } else if (pendingHideFromFling && consumed.y < 0f) {
                    setTargetCollapsedFromScroll(true)
                    pendingHideFromFling = false
                    accumulatedDeltaPx = 0f
                }
            }
            return Offset.Zero
        }

        override suspend fun onPreFling(available: Velocity): Velocity {
            accumulatedDeltaPx = 0f
            if (!enabledState || lockExpandedState || (!canScrollState && !allowBoundaryOverscrollState)) {
                pendingHideFromFling = false
                return Velocity.Zero
            }
            val decision = evaluateBarCollapseFling(
                currentTargetCollapsed = targetCollapsed,
                velocityY = available.y,
                flingVelocityThresholdPx = flingVelocityThresholdPx,
                isNearTop = isNearTopProviderState(),
                enabled = enabledState,
                lockExpanded = lockExpandedState,
            )
            pendingHideFromFling = decision.pendingHideAfterTopZone
            setTargetCollapsedFromScroll(decision.nextTargetCollapsed)
            return Velocity.Zero
        }

        override suspend fun onPostFling(
            consumed: Velocity,
            available: Velocity,
        ): Velocity {
            accumulatedDeltaPx = 0f
            pendingHideFromFling = false
            if (isNearTopProviderState() && targetCollapsed) {
                setTargetCollapsedFromScroll(false)
            }
            return Velocity.Zero
        }
    }
}

/**
 * Remembers coordinated threshold-based scroll-collapse state for top and bottom chrome bars,
 * smoothly animating [EInkScrollBarCollapseState.collapseFraction] when tonal animations are active.
 */
@Composable
fun rememberEInkScrollBarCollapseState(
    enabled: Boolean,
    lockExpanded: Boolean = false,
    canScroll: Boolean = true,
    isNearTop: () -> Boolean = { false },
    resetKey: Any? = Unit,
    initialCollapsed: Boolean = false,
    expandWhenCannotScroll: Boolean = true,
    allowBoundaryOverscroll: Boolean = false,
    onScrollCollapseTargetChanged: ((Boolean) -> Unit)? = null,
): EInkScrollBarCollapseState {
    val density = LocalDensity.current
    val hideThresholdPx = with(density) { BAR_HIDE_SCROLL_THRESHOLD_DP.dp.toPx() }.coerceAtLeast(1f)
    val showThresholdPx = with(density) { BAR_SHOW_SCROLL_THRESHOLD_DP.dp.toPx() }.coerceAtLeast(1f)
    val flingVelocityThresholdPx = with(density) {
        BAR_FLING_VELOCITY_THRESHOLD_DP_PER_SEC.dp.toPx()
    }.coerceAtLeast(1f)
    val currentIsNearTop by rememberUpdatedState(isNearTop)
    val currentInitialCollapsed by rememberUpdatedState(initialCollapsed)
    val currentOnScrollCollapseTargetChanged by rememberUpdatedState(onScrollCollapseTargetChanged)

    val state = remember(hideThresholdPx, showThresholdPx, flingVelocityThresholdPx) {
        EInkScrollBarCollapseState(
            hideThresholdPx = hideThresholdPx,
            showThresholdPx = showThresholdPx,
            flingVelocityThresholdPx = flingVelocityThresholdPx,
            enabled = enabled,
            lockExpanded = lockExpanded,
            canScroll = canScroll,
            isNearTopProvider = { currentIsNearTop() },
            initialCollapsed = currentInitialCollapsed,
            expandWhenCannotScroll = expandWhenCannotScroll,
            allowBoundaryOverscroll = allowBoundaryOverscroll,
            onScrollCollapseTargetChanged = { collapsed ->
                currentOnScrollCollapseTargetChanged?.invoke(collapsed)
            },
        )
    }
    state.updateConditions(
        enabled = enabled,
        lockExpanded = lockExpanded,
        canScroll = canScroll,
        isNearTopProvider = { currentIsNearTop() },
        expandWhenCannotScroll = expandWhenCannotScroll,
        allowBoundaryOverscroll = allowBoundaryOverscroll,
        onScrollCollapseTargetChanged = { collapsed ->
            currentOnScrollCollapseTargetChanged?.invoke(collapsed)
        },
    )

    LaunchedEffect(resetKey) {
        if (currentInitialCollapsed && enabled && !lockExpanded) {
            state.snapCollapsed()
        } else {
            state.snapExpanded()
        }
    }

    LaunchedEffect(state, enabled) {
        if (!enabled) return@LaunchedEffect
        snapshotFlow { currentIsNearTop() }
            .distinctUntilChanged()
            .collect { nearTop ->
                state.onNearTopChanged(nearTop)
            }
    }

    val isTonal = EInkTheme.style.isTonal
    val isScreenInteractive = rememberIsScreenInteractive()
    val animationsEnabled = LocalEInkAnimationsEnabled.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val targetCollapsed = state.targetCollapsed
    val animationGeneration = state.animationGeneration

    LaunchedEffect(
        state,
        targetCollapsed,
        animationGeneration,
        isTonal,
        isScreenInteractive,
        animationsEnabled,
        lifecycleOwner,
    ) {
        val targetFraction = if (targetCollapsed) 1f else 0f
        if (!isTonal || !isScreenInteractive || !animationsEnabled) {
            state.snapToTarget()
            return@LaunchedEffect
        }
        if (state.collapseFraction == targetFraction) {
            return@LaunchedEffect
        }
        val baseDurationMs = if (targetCollapsed) BAR_HIDE_DURATION_MS else BAR_SHOW_DURATION_MS
        lifecycleOwner.lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            val startFraction = state.collapseFraction
            if (startFraction == targetFraction) return@repeatOnLifecycle
            val durationMs = computeBarAnimationDurationMs(
                startFraction = startFraction,
                targetFraction = targetFraction,
                baseDurationMs = baseDurationMs,
            )
            if (durationMs <= 0L) {
                state.setAnimatedFraction(targetFraction)
                return@repeatOnLifecycle
            }
            val durationNs = durationMs * 1_000_000f
            var startNanos = 0L
            var finished = false
            while (isActive && !finished) {
                withFrameNanos { frameTimeNanos ->
                    if (startNanos == 0L) {
                        startNanos = frameTimeNanos
                    }
                    val elapsedNs = (frameTimeNanos - startNanos).coerceAtLeast(0L)
                    val linearProgress = (elapsedNs.toFloat() / durationNs).coerceIn(0f, 1f)
                    state.setAnimatedFraction(
                        interpolateBarCollapseFraction(
                            startFraction = startFraction,
                            targetFraction = targetFraction,
                            linearProgress = linearProgress,
                        ),
                    )
                    if (linearProgress >= 1f) {
                        finished = true
                    }
                }
            }
        }
    }

    return state
}

private class CollapsibleChromeMeasurementHolder(
    var topBarHeightPx: Int = 0,
    var overlayBars: Boolean = false,
)

private enum class CollapsibleChromeSlot {
    CONTENT,
    TOP_BAR,
    BOTTOM_BAR,
}

/**
 * Lays out [topBar], [content], and optional [bottomBar]. When [overlayBars] is true, [content]
 * spans the full viewport at `(0, 0)` with [PaddingValues] matching the bars while the bars
 * translate smoothly off-screen during placement without shifting or re-measuring [content].
 * Passing [bottomCollapseFraction] allows the bottom chrome to collapse independently of [topBar].
 */
@Composable
fun EInkCollapsibleChromeLayout(
    overlayBars: Boolean,
    collapseFraction: () -> Float,
    topBar: @Composable () -> Unit,
    bottomBar: (@Composable () -> Unit)? = null,
    modifier: Modifier = Modifier,
    bottomCollapseFraction: () -> Float = collapseFraction,
    content: @Composable (contentPadding: PaddingValues, visibleTopBarBottomPx: () -> Int) -> Unit,
) {
    val currentCollapseFraction by rememberUpdatedState(collapseFraction)
    val currentBottomCollapseFraction by rememberUpdatedState(bottomCollapseFraction)
    val measurementHolder = remember { CollapsibleChromeMeasurementHolder() }
    val visibleTopBarBottomProvider = remember(measurementHolder) {
        {
            if (!measurementHolder.overlayBars) {
                0
            } else {
                computeOverlayBarOffsets(
                    topBarHeightPx = measurementHolder.topBarHeightPx,
                    bottomBarHeightPx = 0,
                    collapseFraction = currentCollapseFraction(),
                ).visibleTopBarBottomPx
            }
        }
    }

    SubcomposeLayout(
        modifier = modifier.clipToBounds(),
    ) { constraints ->
        val looseConstraints = constraints.copy(minWidth = 0, minHeight = 0)
        val topBarPlaceables = subcompose(CollapsibleChromeSlot.TOP_BAR) {
            if (overlayBars) {
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .pointerInput(Unit) { detectTapGestures {} },
                ) {
                    topBar()
                }
            } else {
                topBar()
            }
        }.map { it.measure(looseConstraints) }
        val topBarHeightPx = topBarPlaceables.maxOfOrNull { it.height } ?: 0

        val bottomBarPlaceables = if (bottomBar != null) {
            subcompose(CollapsibleChromeSlot.BOTTOM_BAR) {
                if (overlayBars) {
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .pointerInput(Unit) { detectTapGestures {} },
                    ) {
                        bottomBar()
                    }
                } else {
                    bottomBar()
                }
            }.map { it.measure(looseConstraints) }
        } else {
            emptyList()
        }
        val bottomBarHeightPx = bottomBarPlaceables.maxOfOrNull { it.height } ?: 0

        measurementHolder.topBarHeightPx = topBarHeightPx
        measurementHolder.overlayBars = overlayBars

        val contentPadding = if (overlayBars) {
            PaddingValues(
                top = topBarHeightPx.toDp(),
                bottom = bottomBarHeightPx.toDp(),
            )
        } else {
            PaddingValues(0.dp)
        }

        val contentConstraints = if (overlayBars) {
            constraints
        } else {
            val maxContentHeight = if (constraints.hasBoundedHeight) {
                (constraints.maxHeight - topBarHeightPx - bottomBarHeightPx).coerceAtLeast(0)
            } else {
                Constraints.Infinity
            }
            val minContentHeight = if (constraints.hasBoundedHeight) {
                (constraints.minHeight - topBarHeightPx - bottomBarHeightPx).coerceIn(0, maxContentHeight)
            } else {
                0
            }
            constraints.copy(minHeight = minContentHeight, maxHeight = maxContentHeight)
        }

        val contentPlaceables = subcompose(CollapsibleChromeSlot.CONTENT) {
            content(contentPadding, visibleTopBarBottomProvider)
        }.map { it.measure(contentConstraints) }

        val topBarWidth = topBarPlaceables.maxOfOrNull { it.width } ?: 0
        val bottomBarWidth = bottomBarPlaceables.maxOfOrNull { it.width } ?: 0
        val contentWidth = contentPlaceables.maxOfOrNull { it.width } ?: 0
        val contentHeight = contentPlaceables.maxOfOrNull { it.height } ?: 0

        val layoutWidth = if (constraints.hasBoundedWidth) {
            constraints.maxWidth
        } else {
            maxOf(constraints.minWidth, topBarWidth, bottomBarWidth, contentWidth)
        }
        val layoutHeight = if (constraints.hasBoundedHeight) {
            constraints.maxHeight
        } else {
            val totalHeight = if (overlayBars) {
                maxOf(contentHeight, topBarHeightPx + bottomBarHeightPx)
            } else {
                topBarHeightPx + contentHeight + bottomBarHeightPx
            }
            totalHeight.coerceAtLeast(constraints.minHeight)
        }

        layout(layoutWidth, layoutHeight) {
            if (!overlayBars) {
                contentPlaceables.forEach { it.placeRelative(0, topBarHeightPx) }
                topBarPlaceables.forEach { it.placeRelative(0, 0) }
                if (bottomBarHeightPx > 0) {
                    val bottomY = (layoutHeight - bottomBarHeightPx).coerceAtLeast(topBarHeightPx)
                    bottomBarPlaceables.forEach { it.placeRelative(0, bottomY) }
                }
            } else {
                contentPlaceables.forEach { it.placeRelative(0, 0) }
                val offsets = computeOverlayBarOffsets(
                    topBarHeightPx = topBarHeightPx,
                    bottomBarHeightPx = bottomBarHeightPx,
                    collapseFraction = currentCollapseFraction(),
                    bottomCollapseFraction = currentBottomCollapseFraction(),
                )
                if (offsets.showTopBar) {
                    topBarPlaceables.forEach { it.placeRelative(0, offsets.topOffsetYPx) }
                }
                if (offsets.showBottomBar) {
                    val bottomBaseY = layoutHeight - bottomBarHeightPx
                    bottomBarPlaceables.forEach {
                        it.placeRelative(0, bottomBaseY + offsets.bottomOffsetYPx)
                    }
                }
            }
        }
    }
}
