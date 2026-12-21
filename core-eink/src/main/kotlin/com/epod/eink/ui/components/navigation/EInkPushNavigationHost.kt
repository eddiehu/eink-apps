package com.epod.eink.ui.components

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.tween
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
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
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.positionChange
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.invisibleToUser
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.compose.ui.util.fastAny
import com.epod.eink.ui.theme.LocalEInkAnimationsEnabled
import kotlin.math.abs
import kotlinx.coroutines.launch

/**
 * Indicates whether the enclosing route or sheet is currently the active top destination.
 * Background routes during push/swipe-back transitions and exiting sheets receive `false`
 * so inner [androidx.activity.compose.BackHandler]s and [EInkPickerHost]s deactivate immediately.
 */
val LocalEInkRouteActive = compositionLocalOf { true }

private const val NULL_SAVEABLE_KEY = "__eink_null_route__"
private const val PUSH_ENTER_MS = 220
private const val PUSH_EXIT_MS = 180
private const val SWIPE_BACK_COMMIT_FRACTION = 0.32f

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
