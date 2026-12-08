package com.epod.eink.ui.components

import androidx.activity.compose.BackHandler
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.FastOutLinearInEasing
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.nestedscroll.NestedScrollConnection
import androidx.compose.ui.input.nestedscroll.NestedScrollSource
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.positionChange
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.invisibleToUser
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Velocity
import androidx.compose.ui.unit.dp
import androidx.compose.ui.util.fastAny
import com.epod.eink.ui.theme.EInkTheme
import com.epod.eink.ui.theme.LocalEInkAnimationsEnabled
import kotlin.math.abs
import kotlinx.coroutines.launch

/**
 * Indicates whether the enclosing route or sheet is currently the active top destination.
 * Background routes during push/swipe-back transitions and exiting sheets receive `false`
 * so inner [BackHandler]s and [EInkPickerHost]s deactivate immediately.
 */
val LocalEInkRouteActive = compositionLocalOf { true }

private const val NULL_SAVEABLE_KEY = "__eink_null_route__"

private const val PUSH_ENTER_MS = 220
private const val PUSH_EXIT_MS = 180
private const val SHEET_ENTER_MS = 220
private const val SHEET_EXIT_MS = 180
private const val MODAL_ENTER_MS = 200
private const val MODAL_EXIT_MS = 160
private const val TOAST_ENTER_MS = 180
private const val TOAST_EXIT_MS = 150
private const val SWIPE_BACK_COMMIT_FRACTION = 0.32f
private const val SHEET_DISMISS_COMMIT_FRACTION = 0.25f

/**
 * Push/pop navigation container with Non-E-Ink slide transitions and full-width left-to-right
 * finger-tracking swipe-back.
 *
 * When [LocalEInkAnimationsEnabled] is `false`, renders only [currentKey] directly with zero
 * background composition and zero gesture/animation overhead.
 */
@Composable
fun <T> EInkPushNavigationHost(
    currentKey: T,
    parentKey: (T) -> T?,
    onBack: () -> Unit,
    modifier: Modifier = Modifier,
    swipeBackEnabled: Boolean = true,
    isRootKey: (T) -> Boolean = { parentKey(it) == null },
    content: @Composable (key: T) -> Unit,
) {
    val animationsEnabled = LocalEInkAnimationsEnabled.current
    if (!animationsEnabled) {
        Box(modifier = modifier) {
            content(currentKey)
        }
        return
    }

    val saveableStateHolder = rememberSaveableStateHolder()
    val scope = rememberCoroutineScope()
    val density = LocalDensity.current
    val latestCurrentKey by rememberUpdatedState(currentKey)
    val latestParentKey by rememberUpdatedState(parentKey)
    val latestIsRootKey by rememberUpdatedState(isRootKey)
    val latestOnBack by rememberUpdatedState(onBack)
    val latestSwipeBackEnabled by rememberUpdatedState(swipeBackEnabled)

    var settledKey by remember { mutableStateOf(currentKey) }
    var activeForegroundKey by remember { mutableStateOf(currentKey) }
    var activeBackgroundKey by remember { mutableStateOf<T?>(null) }
    var hasActiveBackground by remember { mutableStateOf(false) }
    var isDraggingBack by remember { mutableStateOf(false) }
    var containerWidthPx by remember { mutableIntStateOf(0) }
    val progress = remember { Animatable(1f) }

    LaunchedEffect(currentKey) {
        val oldKey = settledKey
        if (currentKey == oldKey) {
            if (!isDraggingBack && hasActiveBackground) {
                hasActiveBackground = false
                activeBackgroundKey = null
                activeForegroundKey = currentKey
                progress.snapTo(1f)
            }
            return@LaunchedEffect
        }

        val isPush = !latestIsRootKey(currentKey) && latestParentKey(currentKey) == oldKey
        val isPop = !latestIsRootKey(oldKey) && latestParentKey(oldKey) == currentKey

        when {
            isPush -> {
                isDraggingBack = false
                activeBackgroundKey = oldKey
                hasActiveBackground = true
                activeForegroundKey = currentKey
                progress.snapTo(0f)
                progress.animateTo(
                    targetValue = 1f,
                    animationSpec = tween(durationMillis = PUSH_ENTER_MS, easing = FastOutSlowInEasing),
                )
                settledKey = currentKey
                hasActiveBackground = false
                activeBackgroundKey = null
            }

            isPop -> {
                val fromDrag = isDraggingBack
                isDraggingBack = false
                activeBackgroundKey = currentKey
                hasActiveBackground = true
                activeForegroundKey = oldKey
                if (!fromDrag && progress.value <= 0f) {
                    progress.snapTo(1f)
                }
                progress.animateTo(
                    targetValue = 0f,
                    animationSpec = tween(durationMillis = PUSH_EXIT_MS, easing = FastOutSlowInEasing),
                )
                saveableStateHolder.removeState(oldKey?.toString() ?: NULL_SAVEABLE_KEY)
                settledKey = currentKey
                activeForegroundKey = currentKey
                hasActiveBackground = false
                activeBackgroundKey = null
                progress.snapTo(1f)
            }

            else -> {
                // Root switches (e.g. Login <-> Queue, signOut -> Login) or non-parent jumps snap cleanly.
                isDraggingBack = false
                hasActiveBackground = false
                activeBackgroundKey = null
                saveableStateHolder.removeState(oldKey?.toString() ?: NULL_SAVEABLE_KEY)
                activeForegroundKey = currentKey
                settledKey = currentKey
                progress.snapTo(1f)
            }
        }
    }

    val canAttachSwipeDetector = !isRootKey(activeForegroundKey)
    val swipeModifier = if (canAttachSwipeDetector) {
        Modifier.pointerInput(activeForegroundKey) {
            val touchSlop = viewConfiguration.touchSlop
            val flingVelocityPx = with(density) { 450.dp.toPx() }
            val cancelVelocityPx = with(density) { 250.dp.toPx() }

            awaitEachGesture {
                val down = awaitFirstDown(requireUnconsumed = false)
                if (!latestSwipeBackEnabled || latestIsRootKey(settledKey)) return@awaitEachGesture
                if (!isDraggingBack && hasActiveBackground) return@awaitEachGesture

                val pointerId = down.id
                var totalDx = 0f
                var totalDy = 0f
                var locked = false
                var dragCancelled = false
                var completedNormally = false
                var lastX = down.position.x
                var lastTimeMs = down.uptimeMillis
                var velocityX = 0f
                var latestProgress = 1f

                try {
                    while (true) {
                        val event = awaitPointerEvent()
                        val change = event.changes.firstOrNull { it.id == pointerId }
                        if (change == null) {
                            dragCancelled = true
                            break
                        }
                        if (!change.pressed) {
                            break
                        }

                        if (!locked) {
                            if (change.isConsumed || event.changes.fastAny { it.isConsumed }) {
                                dragCancelled = true
                                break
                            }
                            val delta = change.positionChange()
                            totalDx += delta.x
                            totalDy += delta.y
                            val absX = abs(totalDx)
                            val absY = abs(totalDy)
                            if (absX > touchSlop || absY > touchSlop) {
                                if (absY >= absX || totalDx <= 0f) {
                                    dragCancelled = true
                                    break
                                }
                                locked = true
                                change.consume()
                                activeBackgroundKey = latestParentKey(settledKey)
                                hasActiveBackground = true
                                activeForegroundKey = settledKey
                                isDraggingBack = true
                                lastX = change.position.x
                                lastTimeMs = change.uptimeMillis
                                val widthPx = containerWidthPx.toFloat().coerceAtLeast(1f)
                                latestProgress = (1f - (totalDx / widthPx)).coerceIn(0f, 1f)
                                val targetProgress = latestProgress
                                scope.launch { progress.snapTo(targetProgress) }
                            }
                        } else {
                            val deltaX = change.positionChange().x
                            change.consume()
                            totalDx = (totalDx + deltaX).coerceAtLeast(0f)
                            val dtMs = (change.uptimeMillis - lastTimeMs).coerceAtLeast(1L)
                            velocityX = (change.position.x - lastX) / (dtMs / 1000f)
                            lastX = change.position.x
                            lastTimeMs = change.uptimeMillis
                            val widthPx = containerWidthPx.toFloat().coerceAtLeast(1f)
                            latestProgress = (1f - (totalDx / widthPx)).coerceIn(0f, 1f)
                            val targetProgress = latestProgress
                            scope.launch { progress.snapTo(targetProgress) }
                        }
                    }

                    completedNormally = true
                    if (locked) {
                        val dragFraction = 1f - latestProgress
                        val committed = !dragCancelled && (
                            (dragFraction >= SWIPE_BACK_COMMIT_FRACTION && velocityX >= -cancelVelocityPx) ||
                                (velocityX >= flingVelocityPx && dragFraction > 0.08f)
                            )
                        if (committed) {
                            val keyBeforeBack = settledKey
                            latestOnBack()
                            scope.launch {
                                withFrameNanos { }
                                if (latestCurrentKey == keyBeforeBack) {
                                    isDraggingBack = false
                                    try {
                                        progress.animateTo(
                                            targetValue = 1f,
                                            animationSpec = tween(durationMillis = PUSH_EXIT_MS, easing = FastOutSlowInEasing),
                                        )
                                    } finally {
                                        if (latestCurrentKey == keyBeforeBack && !isDraggingBack) {
                                            hasActiveBackground = false
                                            activeBackgroundKey = null
                                        }
                                    }
                                }
                            }
                        } else {
                            val keyAtLift = settledKey
                            isDraggingBack = false
                            scope.launch {
                                try {
                                    progress.animateTo(
                                        targetValue = 1f,
                                        animationSpec = tween(durationMillis = PUSH_EXIT_MS, easing = FastOutSlowInEasing),
                                    )
                                } finally {
                                    if (latestCurrentKey == keyAtLift && !isDraggingBack) {
                                        hasActiveBackground = false
                                        activeBackgroundKey = null
                                    }
                                }
                            }
                        }
                    }
                } finally {
                    if (!completedNormally && locked) {
                        val keyAtCancel = settledKey
                        isDraggingBack = false
                        scope.launch {
                            try {
                                if (latestCurrentKey == keyAtCancel) {
                                    progress.animateTo(
                                        targetValue = 1f,
                                        animationSpec = tween(durationMillis = PUSH_EXIT_MS, easing = FastOutSlowInEasing),
                                    )
                                }
                            } finally {
                                if (latestCurrentKey == keyAtCancel && !isDraggingBack) {
                                    hasActiveBackground = false
                                    activeBackgroundKey = null
                                }
                            }
                        }
                    }
                }
            }
        }
    } else {
        Modifier
    }

    val parentRouteActive = LocalEInkRouteActive.current
    val isTransitioning = hasActiveBackground
    val foregroundActive = parentRouteActive && !isTransitioning && activeForegroundKey == currentKey

    Box(
        modifier = modifier.onSizeChanged { containerWidthPx = it.width },
    ) {
        if (hasActiveBackground) {
            @Suppress("UNCHECKED_CAST")
            val bgKey = activeBackgroundKey as T
            @OptIn(ExperimentalComposeUiApi::class)
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .then(
                        if (!isDraggingBack) {
                            Modifier.semantics { invisibleToUser() }
                        } else {
                            Modifier
                        },
                    )
                    .graphicsLayer {
                        val w = if (size.width > 0f) size.width else containerWidthPx.toFloat()
                        translationX = -0.25f * w * progress.value
                    },
            ) {
                CompositionLocalProvider(LocalEInkRouteActive provides false) {
                    saveableStateHolder.SaveableStateProvider(bgKey?.toString() ?: NULL_SAVEABLE_KEY) {
                        content(bgKey)
                    }
                }
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .drawBehind {
                            drawRect(Color.Black, alpha = (0.14f * progress.value).coerceIn(0f, 1f))
                        }
                        .pointerInput(bgKey) {
                            awaitEachGesture {
                                awaitFirstDown(requireUnconsumed = false).consume()
                            }
                        },
                )
            }
        }

        Box(
            modifier = Modifier
                .fillMaxSize()
                .then(swipeModifier)
                .graphicsLayer {
                    val w = if (size.width > 0f) size.width else containerWidthPx.toFloat()
                    translationX = (1f - progress.value) * w
                },
        ) {
            CompositionLocalProvider(LocalEInkRouteActive provides foregroundActive) {
                saveableStateHolder.SaveableStateProvider(activeForegroundKey?.toString() ?: NULL_SAVEABLE_KEY) {
                    content(activeForegroundKey)
                }
            }
        }
    }
}

/**
 * Animated bottom sheet host with scrim fade, [BackHandler], optional swipe-down-to-dismiss
 * (including nested-scroll top-of-scroll handoff), and Frame-1 settled initial visibility.
 */
@Composable
fun EInkAnimatedBottomSheet(
    visible: Boolean,
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier,
    scrimColor: Color = EInkTheme.colors.scrim,
    dismissOnScrimTap: Boolean = true,
    swipeDismissEnabled: Boolean = true,
    canSwipeDismiss: () -> Boolean = { true },
    fullScreenOverlay: Boolean = true,
    applyWindowInsets: Boolean = fullScreenOverlay,
    onMountedChanged: ((Boolean) -> Unit)? = null,
    content: @Composable () -> Unit,
) {
    val animationsEnabled = LocalEInkAnimationsEnabled.current
    val parentRouteActive = LocalEInkRouteActive.current
    val latestOnDismiss by rememberUpdatedState(onDismiss)

    if (!animationsEnabled) {
        SideEffect { onMountedChanged?.invoke(visible) }
        if (!visible) return
        BackHandler(enabled = parentRouteActive) { latestOnDismiss() }
        val sheetContent = @Composable {
            CompositionLocalProvider(LocalEInkRouteActive provides parentRouteActive) {
                content()
            }
        }
        if (fullScreenOverlay) {
            Box(
                modifier = modifier
                    .fillMaxSize()
                    .background(scrimColor)
                    .then(
                        if (dismissOnScrimTap) {
                            Modifier.pointerInput(Unit) {
                                detectTapGestures { latestOnDismiss() }
                            }
                        } else {
                            Modifier
                        },
                    )
                    .then(if (applyWindowInsets) Modifier.statusBarsPadding().imePadding() else Modifier),
                contentAlignment = Alignment.BottomCenter,
            ) {
                sheetContent()
            }
        } else {
            Box(
                modifier = modifier,
                contentAlignment = Alignment.BottomCenter,
            ) {
                sheetContent()
            }
        }
        return
    }

    val scope = rememberCoroutineScope()
    val density = LocalDensity.current
    val progress = remember { Animatable(if (visible) 1f else 0f) }
    var isMounted by remember { mutableStateOf(visible) }
    var isNestedDragging by remember { mutableStateOf(false) }
    var sheetHeightPx by remember { mutableIntStateOf(0) }
    val latestVisible by rememberUpdatedState(visible)
    val latestSwipeDismissEnabled by rememberUpdatedState(swipeDismissEnabled)
    val latestCanSwipeDismiss by rememberUpdatedState(canSwipeDismiss)

    if (visible) {
        isMounted = true
    }

    LaunchedEffect(visible) {
        isNestedDragging = false
        if (visible) {
            progress.animateTo(
                targetValue = 1f,
                animationSpec = tween(durationMillis = SHEET_ENTER_MS, easing = FastOutSlowInEasing),
            )
        } else {
            progress.animateTo(
                targetValue = 0f,
                animationSpec = tween(durationMillis = SHEET_EXIT_MS, easing = FastOutLinearInEasing),
            )
            isMounted = false
        }
    }

    SideEffect { onMountedChanged?.invoke(isMounted) }

    if (!isMounted) return

    BackHandler(enabled = visible && parentRouteActive) {
        latestOnDismiss()
    }

    val flingVelocityPx = with(density) { 420.dp.toPx() }
    val effectiveHeightPx = { sheetHeightPx.toFloat().coerceAtLeast(with(density) { 180.dp.toPx() }) }

    fun finishDrag(velocityY: Float, currentProgress: Float = progress.value) {
        val dragFraction = 1f - currentProgress
        val committed = (dragFraction >= SHEET_DISMISS_COMMIT_FRACTION && velocityY >= -flingVelocityPx * 0.5f) ||
            (velocityY >= flingVelocityPx && dragFraction > 0.05f)
        if (committed) {
            latestOnDismiss()
            scope.launch {
                withFrameNanos { }
                if (latestVisible) {
                    progress.animateTo(
                        targetValue = 1f,
                        animationSpec = tween(durationMillis = SHEET_EXIT_MS, easing = FastOutSlowInEasing),
                    )
                }
            }
        } else {
            scope.launch {
                progress.animateTo(
                    targetValue = 1f,
                    animationSpec = tween(durationMillis = SHEET_EXIT_MS, easing = FastOutSlowInEasing),
                )
            }
        }
    }

    val nestedScrollConnection = remember {
        object : NestedScrollConnection {
            override fun onPreScroll(available: Offset, source: NestedScrollSource): Offset {
                if (source != NestedScrollSource.UserInput) return Offset.Zero
                if (isNestedDragging && progress.value < 1f && available.y < 0f) {
                    val h = effectiveHeightPx()
                    val currentDrag = (1f - progress.value) * h
                    val nextDrag = (currentDrag + available.y).coerceAtLeast(0f)
                    val consumedY = nextDrag - currentDrag
                    if (nextDrag == 0f) {
                        isNestedDragging = false
                    }
                    scope.launch { progress.snapTo((1f - nextDrag / h).coerceIn(0f, 1f)) }
                    return Offset(0f, consumedY)
                }
                return Offset.Zero
            }

            override fun onPostScroll(
                consumed: Offset,
                available: Offset,
                source: NestedScrollSource,
            ): Offset {
                if (source != NestedScrollSource.UserInput) return Offset.Zero
                if (latestSwipeDismissEnabled && latestCanSwipeDismiss() && available.y > 0f && consumed.y == 0f) {
                    isNestedDragging = true
                    val h = effectiveHeightPx()
                    val currentDrag = (1f - progress.value) * h
                    val nextDrag = (currentDrag + available.y).coerceAtLeast(0f)
                    scope.launch { progress.snapTo((1f - nextDrag / h).coerceIn(0f, 1f)) }
                    return Offset(0f, available.y)
                }
                return Offset.Zero
            }

            override suspend fun onPreFling(available: Velocity): Velocity {
                if (isNestedDragging) {
                    isNestedDragging = false
                    finishDrag(available.y)
                    return Velocity(0f, available.y)
                }
                return Velocity.Zero
            }
        }
    }

    val sheetDragModifier = Modifier
        .nestedScroll(nestedScrollConnection)
        .pointerInput(Unit) {
            val touchSlop = viewConfiguration.touchSlop
            awaitEachGesture {
                val down = awaitFirstDown(requireUnconsumed = false)
                if (!latestSwipeDismissEnabled || !latestCanSwipeDismiss()) return@awaitEachGesture
                val pointerId = down.id
                var totalDx = 0f
                var totalDy = 0f
                var locked = false
                var cancelled = false
                var completedNormally = false
                var lastY = down.position.y
                var lastTimeMs = down.uptimeMillis
                var velocityY = 0f
                var latestProgress = progress.value

                try {
                    while (true) {
                        val event = awaitPointerEvent()
                        val change = event.changes.firstOrNull { it.id == pointerId }
                        if (change == null) {
                            cancelled = true
                            break
                        }
                        if (!change.pressed) {
                            break
                        }

                        if (!locked) {
                            if (change.isConsumed || event.changes.fastAny { it.isConsumed }) {
                                cancelled = true
                                break
                            }
                            val delta = change.positionChange()
                            totalDx += delta.x
                            totalDy += delta.y
                            val absX = abs(totalDx)
                            val absY = abs(totalDy)
                            if (absX > touchSlop || absY > touchSlop) {
                                if (absX >= absY || totalDy <= 0f || !latestCanSwipeDismiss()) {
                                    cancelled = true
                                    break
                                }
                                locked = true
                                change.consume()
                                lastY = change.position.y
                                lastTimeMs = change.uptimeMillis
                                val h = effectiveHeightPx()
                                latestProgress = (1f - totalDy / h).coerceIn(0f, 1f)
                                val targetProgress = latestProgress
                                scope.launch { progress.snapTo(targetProgress) }
                            }
                        } else {
                            val deltaY = change.positionChange().y
                            change.consume()
                            totalDy = (totalDy + deltaY).coerceAtLeast(0f)
                            val dtMs = (change.uptimeMillis - lastTimeMs).coerceAtLeast(1L)
                            velocityY = (change.position.y - lastY) / (dtMs / 1000f)
                            lastY = change.position.y
                            lastTimeMs = change.uptimeMillis
                            val h = effectiveHeightPx()
                            latestProgress = (1f - totalDy / h).coerceIn(0f, 1f)
                            val targetProgress = latestProgress
                            scope.launch { progress.snapTo(targetProgress) }
                        }
                    }

                    completedNormally = true
                    if (locked) {
                        if (cancelled) {
                            scope.launch {
                                if (latestVisible) {
                                    progress.animateTo(
                                        targetValue = 1f,
                                        animationSpec = tween(durationMillis = SHEET_EXIT_MS, easing = FastOutSlowInEasing),
                                    )
                                }
                            }
                        } else {
                            finishDrag(velocityY, latestProgress)
                        }
                    }
                } finally {
                    if (!completedNormally && locked) {
                        scope.launch {
                            if (latestVisible) {
                                progress.animateTo(
                                    targetValue = 1f,
                                    animationSpec = tween(durationMillis = SHEET_EXIT_MS, easing = FastOutSlowInEasing),
                                )
                            }
                        }
                    }
                }
            }
        }

    val sheetCard: @Composable (Modifier) -> Unit = { extraMod ->
        Box(
            modifier = extraMod
                .onSizeChanged { sheetHeightPx = it.height }
                .then(sheetDragModifier)
                .graphicsLayer {
                    val p = progress.value
                    if (sheetHeightPx == 0 && p < 1f) {
                        alpha = 0f
                    } else {
                        val h = if (sheetHeightPx > 0) sheetHeightPx.toFloat() else size.height
                        translationY = (1f - p) * h
                    }
                },
            contentAlignment = Alignment.BottomCenter,
        ) {
            CompositionLocalProvider(LocalEInkRouteActive provides (visible && parentRouteActive)) {
                content()
            }
        }
    }

    if (fullScreenOverlay) {
        Box(
            modifier = modifier.fillMaxSize(),
            contentAlignment = Alignment.BottomCenter,
        ) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .graphicsLayer { alpha = progress.value }
                    .background(scrimColor)
                    .then(
                        if (dismissOnScrimTap && visible) {
                            Modifier.pointerInput(Unit) {
                                detectTapGestures { latestOnDismiss() }
                            }
                        } else {
                            Modifier
                        },
                    ),
            )
            val insetBoxModifier = if (applyWindowInsets) {
                Modifier
                    .fillMaxSize()
                    .statusBarsPadding()
                    .imePadding()
            } else {
                Modifier.fillMaxSize()
            }
            Box(
                modifier = insetBoxModifier,
                contentAlignment = Alignment.BottomCenter,
            ) {
                sheetCard(Modifier.fillMaxWidth())
            }
        }
    } else {
        sheetCard(modifier)
    }
}

/**
 * Convenience overload of [EInkAnimatedBottomSheet] that retains the last non-null [value]
 * until the exit animation completes.
 */
@Composable
fun <T : Any> EInkAnimatedBottomSheet(
    value: T?,
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier,
    scrimColor: Color = EInkTheme.colors.scrim,
    dismissOnScrimTap: Boolean = true,
    swipeDismissEnabled: Boolean = true,
    canSwipeDismiss: () -> Boolean = { true },
    fullScreenOverlay: Boolean = true,
    applyWindowInsets: Boolean = fullScreenOverlay,
    onMountedChanged: ((Boolean) -> Unit)? = null,
    content: @Composable (T) -> Unit,
) {
    var retainedValue by remember { mutableStateOf(value) }
    var isMounted by remember { mutableStateOf(value != null) }
    if (value != null) {
        retainedValue = value
        isMounted = true
    }

    EInkAnimatedBottomSheet(
        visible = value != null,
        onDismiss = onDismiss,
        modifier = modifier,
        scrimColor = scrimColor,
        dismissOnScrimTap = dismissOnScrimTap,
        swipeDismissEnabled = swipeDismissEnabled,
        canSwipeDismiss = canSwipeDismiss,
        fullScreenOverlay = fullScreenOverlay,
        applyWindowInsets = applyWindowInsets,
        onMountedChanged = { mounted ->
            isMounted = mounted
            if (!mounted && value == null) {
                retainedValue = null
            }
            onMountedChanged?.invoke(mounted)
        },
    ) {
        val activeValue = value ?: retainedValue
        if (activeValue != null && isMounted) {
            content(activeValue)
        }
    }
}

/**
 * Slide/fade full-screen modal transition without body swipe-down dismiss
 * (suitable for 2D panning surfaces like `ReaderTableViewerSheet`).
 */
@Composable
fun EInkAnimatedFullScreenModal(
    visible: Boolean,
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier,
    onMountedChanged: ((Boolean) -> Unit)? = null,
    content: @Composable () -> Unit,
) {
    val animationsEnabled = LocalEInkAnimationsEnabled.current
    val parentRouteActive = LocalEInkRouteActive.current
    val latestOnDismiss by rememberUpdatedState(onDismiss)

    if (!animationsEnabled) {
        SideEffect { onMountedChanged?.invoke(visible) }
        if (!visible) return
        BackHandler(enabled = parentRouteActive) { latestOnDismiss() }
        Box(modifier = modifier.fillMaxSize()) {
            CompositionLocalProvider(LocalEInkRouteActive provides parentRouteActive) {
                content()
            }
        }
        return
    }

    val progress = remember { Animatable(if (visible) 1f else 0f) }
    var isMounted by remember { mutableStateOf(visible) }
    if (visible) {
        isMounted = true
    }

    LaunchedEffect(visible) {
        if (visible) {
            progress.animateTo(
                targetValue = 1f,
                animationSpec = tween(durationMillis = MODAL_ENTER_MS, easing = FastOutSlowInEasing),
            )
        } else {
            progress.animateTo(
                targetValue = 0f,
                animationSpec = tween(durationMillis = MODAL_EXIT_MS, easing = FastOutLinearInEasing),
            )
            isMounted = false
        }
    }

    SideEffect { onMountedChanged?.invoke(isMounted) }

    if (!isMounted) return

    BackHandler(enabled = visible && parentRouteActive) {
        latestOnDismiss()
    }

    @OptIn(ExperimentalComposeUiApi::class)
    Box(
        modifier = modifier
            .fillMaxSize()
            .then(
                if (!visible) {
                    Modifier.semantics { invisibleToUser() }
                } else {
                    Modifier
                },
            )
            .graphicsLayer {
                val p = progress.value
                alpha = p
                translationY = (1f - p) * (size.height * 0.12f)
            },
    ) {
        CompositionLocalProvider(LocalEInkRouteActive provides (visible && parentRouteActive)) {
            content()
        }
    }
}

/**
 * Value-retaining overload of [EInkAnimatedFullScreenModal].
 */
@Composable
fun <T : Any> EInkAnimatedFullScreenModal(
    value: T?,
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier,
    onMountedChanged: ((Boolean) -> Unit)? = null,
    content: @Composable (T) -> Unit,
) {
    var retainedValue by remember { mutableStateOf(value) }
    var isMounted by remember { mutableStateOf(value != null) }
    if (value != null) {
        retainedValue = value
        isMounted = true
    }

    EInkAnimatedFullScreenModal(
        visible = value != null,
        onDismiss = onDismiss,
        modifier = modifier,
        onMountedChanged = { mounted ->
            isMounted = mounted
            if (!mounted && value == null) {
                retainedValue = null
            }
            onMountedChanged?.invoke(mounted)
        },
    ) {
        val activeValue = value ?: retainedValue
        if (activeValue != null && isMounted) {
            content(activeValue)
        }
    }
}

/**
 * Animated toast host wrapping [EInkToastBanner]. Retains the last non-null text during
 * fade/slide-out and starts settled when initially non-null.
 */
@Composable
fun EInkToastHost(
    message: String?,
    modifier: Modifier = Modifier,
    maxLines: Int = 1,
    textAlign: TextAlign = TextAlign.Center,
    onClick: (() -> Unit)? = null,
    clickContentDescription: String? = null,
) {
    val visible = !message.isNullOrBlank()
    val animationsEnabled = LocalEInkAnimationsEnabled.current

    if (!animationsEnabled) {
        if (!visible) return
        val bannerModifier = if (onClick != null) {
            modifier.eInkClickable(
                contentDescription = clickContentDescription,
                onClick = onClick,
            )
        } else {
            modifier
        }
        EInkToastBanner(
            text = message!!,
            maxLines = maxLines,
            textAlign = textAlign,
            modifier = bannerModifier,
        )
        return
    }

    var retainedMessage by remember { mutableStateOf(message?.takeIf { it.isNotBlank() }) }
    var isMounted by remember { mutableStateOf(visible) }
    val progress = remember { Animatable(if (visible) 1f else 0f) }

    if (visible) {
        retainedMessage = message
        isMounted = true
    }

    LaunchedEffect(visible) {
        if (visible) {
            progress.animateTo(
                targetValue = 1f,
                animationSpec = tween(durationMillis = TOAST_ENTER_MS, easing = FastOutSlowInEasing),
            )
        } else {
            progress.animateTo(
                targetValue = 0f,
                animationSpec = tween(durationMillis = TOAST_EXIT_MS, easing = FastOutLinearInEasing),
            )
            isMounted = false
            retainedMessage = null
        }
    }

    val activeText = retainedMessage
    if (!isMounted || activeText == null) return

    val bannerModifier = if (onClick != null && visible) {
        modifier
            .graphicsLayer {
                val p = progress.value
                alpha = p
                translationY = (1f - p) * 12.dp.toPx()
            }
            .eInkClickable(
                contentDescription = clickContentDescription,
                onClick = onClick,
            )
    } else {
        modifier.graphicsLayer {
            val p = progress.value
            alpha = p
            translationY = (1f - p) * 12.dp.toPx()
        }
    }

    EInkToastBanner(
        text = activeText,
        maxLines = maxLines,
        textAlign = textAlign,
        modifier = bannerModifier,
    )
}
