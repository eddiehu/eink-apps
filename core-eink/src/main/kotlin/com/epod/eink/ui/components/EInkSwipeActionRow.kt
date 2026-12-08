package com.epod.eink.ui.components

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.positionChange
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.util.fastAny
import com.epod.eink.ui.theme.EInkColors
import com.epod.eink.ui.theme.EInkTheme
import com.epod.eink.ui.theme.EInkTypography
import com.epod.eink.ui.theme.LocalEInkAnimationsEnabled
import kotlin.math.abs
import kotlinx.coroutines.launch

/**
 * Directional swipe action configuration for [EInkSwipeActionRow].
 * Start actions trigger on left-to-right swipe; end actions trigger on right-to-left swipe.
 */
@Immutable
data class EInkSwipeActionSpec(
    val startPrimary: EInkInlineAction? = null,
    val startSecondary: EInkInlineAction? = null,
    val endPrimary: EInkInlineAction? = null,
    val endSecondary: EInkInlineAction? = null,
)

internal enum class SwipeActionSide {
    NONE,
    START,
    END,
}

internal enum class SwipeActionStage {
    NONE,
    PRIMARY,
    SECONDARY,
}

internal data class SwipeActionThresholds(
    val primaryPx: Float,
    val secondaryPx: Float,
)

internal data class SwipeActionResolution(
    val side: SwipeActionSide,
    val stage: SwipeActionStage,
    val displayAction: EInkInlineAction?,
    val commitAction: EInkInlineAction?,
)

internal data class SwipeBackdropColors(
    val background: Color,
    val foreground: Color,
)

internal fun resolveEnabledSideActions(
    primary: EInkInlineAction?,
    secondary: EInkInlineAction?,
): Pair<EInkInlineAction?, EInkInlineAction?> {
    val enabledPrimary = primary?.takeIf { it.enabled }
    val enabledSecondary = secondary?.takeIf { it.enabled }
    return if (enabledPrimary != null) {
        enabledPrimary to enabledSecondary
    } else {
        enabledSecondary to null
    }
}

internal fun computeSwipeActionThresholds(
    widthPx: Float,
    minPrimaryPx: Float,
    maxPrimaryPx: Float,
    minSecondaryPx: Float,
    maxSecondaryPx: Float,
    minStageGapPx: Float,
): SwipeActionThresholds {
    val safeMinPrimary = minPrimaryPx.takeIf { it.isFinite() && it > 0f } ?: 1f
    val safeMaxPrimary = maxOf(safeMinPrimary, maxPrimaryPx.takeIf { it.isFinite() } ?: safeMinPrimary)
    val safeGap = minStageGapPx.takeIf { it.isFinite() && it >= 0f } ?: 0f
    val safeMinSecondary = maxOf(
        minSecondaryPx.takeIf { it.isFinite() && it > 0f } ?: (safeMinPrimary + safeGap),
        safeMinPrimary + safeGap,
    )
    val safeMaxSecondary = maxOf(safeMinSecondary, maxSecondaryPx.takeIf { it.isFinite() } ?: safeMinSecondary)
    val safeWidth = widthPx.takeIf { it.isFinite() && it > 0f } ?: 0f
    if (safeWidth <= 0f) {
        return SwipeActionThresholds(primaryPx = safeMinPrimary, secondaryPx = safeMinSecondary)
    }
    val primary = (safeWidth * 0.25f).coerceIn(safeMinPrimary, safeMaxPrimary)
    val rawSecondary = (safeWidth * 0.52f).coerceIn(safeMinSecondary, safeMaxSecondary)
    val secondary = maxOf(rawSecondary, primary + safeGap)
    return SwipeActionThresholds(primaryPx = primary, secondaryPx = secondary)
}

internal fun clampSwipeOffsetX(
    rawOffsetX: Float,
    hasStartActions: Boolean,
    hasEndActions: Boolean,
    maxDragPx: Float,
): Float {
    if (!rawOffsetX.isFinite() || !maxDragPx.isFinite() || maxDragPx <= 0f) return 0f
    val minX = if (hasEndActions) -maxDragPx else 0f
    val maxX = if (hasStartActions) maxDragPx else 0f
    return rawOffsetX.coerceIn(minX, maxX)
}

internal fun resolveSwipeAction(
    offsetX: Float,
    thresholds: SwipeActionThresholds,
    spec: EInkSwipeActionSpec,
): SwipeActionResolution {
    if (!offsetX.isFinite() || offsetX == 0f) {
        return SwipeActionResolution(
            side = SwipeActionSide.NONE,
            stage = SwipeActionStage.NONE,
            displayAction = null,
            commitAction = null,
        )
    }
    val isStart = offsetX > 0f
    val absOffset = abs(offsetX)
    val (primary, secondary) = if (isStart) {
        resolveEnabledSideActions(spec.startPrimary, spec.startSecondary)
    } else {
        resolveEnabledSideActions(spec.endPrimary, spec.endSecondary)
    }
    if (primary == null) {
        return SwipeActionResolution(
            side = SwipeActionSide.NONE,
            stage = SwipeActionStage.NONE,
            displayAction = null,
            commitAction = null,
        )
    }
    val side = if (isStart) SwipeActionSide.START else SwipeActionSide.END
    return when {
        secondary != null && absOffset >= thresholds.secondaryPx -> SwipeActionResolution(
            side = side,
            stage = SwipeActionStage.SECONDARY,
            displayAction = secondary,
            commitAction = secondary,
        )
        absOffset >= thresholds.primaryPx -> SwipeActionResolution(
            side = side,
            stage = SwipeActionStage.PRIMARY,
            displayAction = primary,
            commitAction = primary,
        )
        else -> SwipeActionResolution(
            side = side,
            stage = SwipeActionStage.NONE,
            displayAction = primary,
            commitAction = null,
        )
    }
}

internal fun collectEnabledSwipeActions(spec: EInkSwipeActionSpec): List<EInkInlineAction> =
    listOfNotNull(
        spec.startPrimary,
        spec.startSecondary,
        spec.endPrimary,
        spec.endSecondary,
    ).filter { it.enabled }

private fun resolveSwipeBackdropColors(
    tone: EInkButtonTone,
    stage: SwipeActionStage,
    colors: EInkColors,
): SwipeBackdropColors = when (stage) {
    SwipeActionStage.NONE -> SwipeBackdropColors(
        background = colors.surfaceSubtle,
        foreground = when (tone) {
            EInkButtonTone.DESTRUCTIVE -> colors.danger
            EInkButtonTone.PRIMARY -> colors.accent
            EInkButtonTone.NEUTRAL -> colors.inkSecondary
        },
    )
    SwipeActionStage.PRIMARY -> when (tone) {
        EInkButtonTone.DESTRUCTIVE -> SwipeBackdropColors(
            background = colors.danger,
            foreground = colors.onDanger,
        )
        EInkButtonTone.PRIMARY, EInkButtonTone.NEUTRAL -> SwipeBackdropColors(
            background = colors.accent,
            foreground = colors.onAccent,
        )
    }
    SwipeActionStage.SECONDARY -> when (tone) {
        EInkButtonTone.DESTRUCTIVE -> SwipeBackdropColors(
            background = colors.danger,
            foreground = colors.onDanger,
        )
        EInkButtonTone.PRIMARY, EInkButtonTone.NEUTRAL -> SwipeBackdropColors(
            background = colors.ink,
            foreground = colors.background,
        )
    }
}

/**
 * Finger-tracking horizontal swipe-commit row for Non-E-Ink mode.
 *
 * Supports short primary and optional deep secondary stages per side, emits haptic ticks when
 * crossing into armed stages, blocks dragging toward disabled/absent sides, exposes enabled
 * actions via TalkBack [customActions], and omits any long-press band.
 */
@Composable
fun EInkSwipeActionRow(
    actions: EInkSwipeActionSpec,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    contentDescription: String? = null,
    content: @Composable BoxScope.() -> Unit,
) {
    val colors = EInkTheme.colors
    val animationsEnabled = LocalEInkAnimationsEnabled.current
    val haptic = LocalHapticFeedback.current
    val density = LocalDensity.current
    val scope = rememberCoroutineScope()

    val latestActions by rememberUpdatedState(actions)
    val latestOnClick by rememberUpdatedState(onClick)
    val latestEnabled by rememberUpdatedState(enabled)
    val latestAnimationsEnabled by rememberUpdatedState(animationsEnabled)

    var rowWidthPx by remember { mutableIntStateOf(0) }
    val offsetAnim = remember { Animatable(0f) }

    val (startPrimary, _) = resolveEnabledSideActions(actions.startPrimary, actions.startSecondary)
    val (endPrimary, _) = resolveEnabledSideActions(actions.endPrimary, actions.endSecondary)
    val hasStartActions = enabled && startPrimary != null
    val hasEndActions = enabled && endPrimary != null
    val hasAnySwipeAction = hasStartActions || hasEndActions

    val minPrimaryPx = with(density) { 64.dp.toPx() }
    val maxPrimaryPx = with(density) { 112.dp.toPx() }
    val minSecondaryPx = with(density) { 148.dp.toPx() }
    val maxSecondaryPx = with(density) { 220.dp.toPx() }
    val minStageGapPx = with(density) { 56.dp.toPx() }
    val extraDragTailPx = with(density) { 24.dp.toPx() }
    val fallbackMaxDragPx = with(density) { 260.dp.toPx() }

    val thresholds = remember(
        rowWidthPx,
        minPrimaryPx,
        maxPrimaryPx,
        minSecondaryPx,
        maxSecondaryPx,
        minStageGapPx,
    ) {
        computeSwipeActionThresholds(
            widthPx = rowWidthPx.toFloat(),
            minPrimaryPx = minPrimaryPx,
            maxPrimaryPx = maxPrimaryPx,
            minSecondaryPx = minSecondaryPx,
            maxSecondaryPx = maxSecondaryPx,
            minStageGapPx = minStageGapPx,
        )
    }
    val maxDragPx = if (rowWidthPx > 0) {
        maxOf(rowWidthPx.toFloat() * 0.85f, thresholds.secondaryPx + extraDragTailPx)
    } else {
        fallbackMaxDragPx
    }

    val latestHasStartActions by rememberUpdatedState(hasStartActions)
    val latestHasEndActions by rememberUpdatedState(hasEndActions)
    val latestThresholds by rememberUpdatedState(thresholds)
    val latestMaxDragPx by rememberUpdatedState(maxDragPx)

    LaunchedEffect(hasAnySwipeAction) {
        if (!hasAnySwipeAction && offsetAnim.value != 0f) {
            offsetAnim.snapTo(0f)
        }
    }

    val swipeModifier = if (hasAnySwipeAction) {
        Modifier.pointerInput(Unit) {
            val touchSlop = viewConfiguration.touchSlop
            awaitEachGesture {
                val down = awaitFirstDown(requireUnconsumed = false)
                if (!latestEnabled) return@awaitEachGesture

                val pointerId = down.id
                var totalDx = 0f
                var totalDy = 0f
                var currentClampedX = 0f
                var locked = false
                var cancelled = false
                var completedNormally = false
                var lastStage = SwipeActionStage.NONE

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
                                if (absY >= absX) {
                                    cancelled = true
                                    break
                                }
                                val draggingTowardStart = totalDx > 0f
                                val directionAllowed = if (draggingTowardStart) {
                                    latestHasStartActions
                                } else {
                                    latestHasEndActions
                                }
                                if (!directionAllowed) {
                                    cancelled = true
                                    break
                                }
                                locked = true
                                change.consume()
                                currentClampedX = clampSwipeOffsetX(
                                    rawOffsetX = totalDx,
                                    hasStartActions = latestHasStartActions,
                                    hasEndActions = latestHasEndActions,
                                    maxDragPx = latestMaxDragPx,
                                )
                                val resolution = resolveSwipeAction(currentClampedX, latestThresholds, latestActions)
                                lastStage = resolution.stage
                                if (resolution.stage != SwipeActionStage.NONE) {
                                    haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                }
                                val targetX = currentClampedX
                                scope.launch { offsetAnim.snapTo(targetX) }
                            }
                        } else {
                            val deltaX = change.positionChange().x
                            change.consume()
                            totalDx += deltaX
                            currentClampedX = clampSwipeOffsetX(
                                rawOffsetX = totalDx,
                                hasStartActions = latestHasStartActions,
                                hasEndActions = latestHasEndActions,
                                maxDragPx = latestMaxDragPx,
                            )
                            val resolution = resolveSwipeAction(currentClampedX, latestThresholds, latestActions)
                            if (resolution.stage != lastStage) {
                                if (resolution.stage != SwipeActionStage.NONE) {
                                    haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                }
                                lastStage = resolution.stage
                            }
                            val targetX = currentClampedX
                            scope.launch { offsetAnim.snapTo(targetX) }
                        }
                    }

                    completedNormally = true
                    if (locked) {
                        val commitAction = if (!cancelled) {
                            resolveSwipeAction(currentClampedX, latestThresholds, latestActions).commitAction
                        } else {
                            null
                        }
                        if (commitAction != null && commitAction.enabled) {
                            commitAction.onClick()
                        }
                        scope.launch {
                            if (latestAnimationsEnabled) {
                                offsetAnim.animateTo(
                                    targetValue = 0f,
                                    animationSpec = tween(durationMillis = 180, easing = FastOutSlowInEasing),
                                )
                            } else {
                                offsetAnim.snapTo(0f)
                            }
                        }
                    }
                } finally {
                    if (!completedNormally && (locked || offsetAnim.value != 0f)) {
                        scope.launch { offsetAnim.snapTo(0f) }
                    }
                }
            }
        }
    } else {
        Modifier
    }

    val enabledCustomActions = collectEnabledSwipeActions(actions)
    val accessibilityModifier = if (enabled && enabledCustomActions.isNotEmpty()) {
        Modifier.semantics {
            customActions = enabledCustomActions.map { action ->
                CustomAccessibilityAction(label = action.contentDescription) {
                    action.onClick()
                    true
                }
            }
        }
    } else {
        Modifier
    }

    Box(
        modifier = modifier
            .fillMaxWidth()
            .clipToBounds()
            .onSizeChanged { rowWidthPx = it.width }
            .then(swipeModifier),
    ) {
        EInkSwipeActionBackdrop(
            offsetProvider = { offsetAnim.value },
            thresholds = thresholds,
            actions = actions,
            colors = colors,
        )

        Box(
            modifier = Modifier
                .fillMaxWidth()
                .graphicsLayer { translationX = offsetAnim.value }
                .background(colors.background)
                .then(accessibilityModifier)
                .eInkClickable(
                    enabled = enabled,
                    role = Role.Button,
                    contentDescription = contentDescription,
                    onClick = { latestOnClick() },
                ),
            content = content,
        )
    }
}

@Composable
private fun BoxScope.EInkSwipeActionBackdrop(
    offsetProvider: () -> Float,
    thresholds: SwipeActionThresholds,
    actions: EInkSwipeActionSpec,
    colors: EInkColors,
) {
    val latestThresholds by rememberUpdatedState(thresholds)
    val latestActions by rememberUpdatedState(actions)
    val resolution by remember {
        derivedStateOf {
            resolveSwipeAction(offsetProvider(), latestThresholds, latestActions)
        }
    }
    val displayAction = resolution.displayAction ?: return
    val palette = resolveSwipeBackdropColors(
        tone = displayAction.tone,
        stage = resolution.stage,
        colors = colors,
    )
    val isStartReveal = resolution.side == SwipeActionSide.START
    Box(
        modifier = Modifier
            .matchParentSize()
            .background(palette.background)
            .padding(horizontal = 16.dp),
        contentAlignment = if (isStartReveal) Alignment.CenterStart else Alignment.CenterEnd,
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            val iconComposable = displayAction.icon
            if (isStartReveal && iconComposable != null) {
                iconComposable(palette.foreground, Modifier.size(18.dp))
            }
            BasicText(
                text = displayAction.label,
                style = EInkTypography.caption.copy(
                    color = palette.foreground,
                    fontWeight = FontWeight.Bold,
                ),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            if (!isStartReveal && iconComposable != null) {
                iconComposable(palette.foreground, Modifier.size(18.dp))
            }
        }
    }
}
