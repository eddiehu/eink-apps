package com.epod.eink.ui.components

import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.IndicationNodeFactory
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.gestures.detectVerticalDragGestures
import androidx.compose.foundation.interaction.InteractionSource
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.PressInteraction
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.ContentDrawScope
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.positionChange
import androidx.compose.ui.node.DelegatableNode
import androidx.compose.ui.node.DrawModifierNode
import androidx.compose.ui.node.invalidateDraw
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.epod.eink.ui.theme.EInkTheme
import kotlin.math.abs
import kotlinx.coroutines.launch

private class TonalPressIndication(
    private val pressOverlayColor: Color,
) : IndicationNodeFactory {
    override fun create(interactionSource: InteractionSource): DelegatableNode =
        TonalPressIndicationNode(interactionSource, pressOverlayColor)

    override fun equals(other: Any?): Boolean =
        other is TonalPressIndication && other.pressOverlayColor == pressOverlayColor

    override fun hashCode(): Int = pressOverlayColor.hashCode()
}

private class TonalPressIndicationNode(
    private val interactionSource: InteractionSource,
    private val pressOverlayColor: Color,
) : Modifier.Node(), DrawModifierNode {
    private var isPressed = false

    override fun onAttach() {
        coroutineScope.launch {
            var pressCount = 0
            interactionSource.interactions.collect { interaction ->
                when (interaction) {
                    is PressInteraction.Press -> pressCount++
                    is PressInteraction.Release, is PressInteraction.Cancel ->
                        pressCount = (pressCount - 1).coerceAtLeast(0)
                }
                val pressedNow = pressCount > 0
                if (pressedNow != isPressed) {
                    isPressed = pressedNow
                    invalidateDraw()
                }
            }
        }
    }

    override fun onDetach() {
        isPressed = false
    }

    override fun ContentDrawScope.draw() {
        drawContent()
        if (isPressed && pressOverlayColor.alpha > 0f) {
            drawRect(color = pressOverlayColor)
        }
    }
}

@Composable
private fun rememberTonalIndication(): TonalPressIndication? {
    val style = EInkTheme.style
    val colors = EInkTheme.colors
    return remember(style.usePressIndication, colors.pressOverlay) {
        if (style.usePressIndication) TonalPressIndication(colors.pressOverlay) else null
    }
}

@Composable
private fun Modifier.eInkSemanticsAndIndication(
    contentDescription: String?,
    applyClickable: Modifier.(MutableInteractionSource, TonalPressIndication?) -> Modifier,
): Modifier {
    val interactionSource = remember { MutableInteractionSource() }
    val indication = rememberTonalIndication()
    val semanticModifier = if (contentDescription != null) {
        this.semantics { this.contentDescription = contentDescription }
    } else {
        this
    }
    return semanticModifier.applyClickable(interactionSource, indication)
}

/**
 * Clickable modifier with zero indication on E-Ink and subtle tonal press feedback in Non E-Ink mode.
 */
@Composable
fun Modifier.eInkClickable(
    enabled: Boolean = true,
    role: Role? = Role.Button,
    contentDescription: String? = null,
    onClick: () -> Unit,
): Modifier = eInkSemanticsAndIndication(contentDescription) { interactionSource, indication ->
    clickable(
        interactionSource = interactionSource,
        indication = indication,
        enabled = enabled,
        role = role,
        onClick = onClick,
    )
}

/**
 * Combined clickable modifier with zero indication on E-Ink and subtle tonal press feedback in Non E-Ink mode.
 */
@OptIn(ExperimentalFoundationApi::class)
@Composable
fun Modifier.eInkCombinedClickable(
    enabled: Boolean = true,
    role: Role? = Role.Button,
    contentDescription: String? = null,
    onLongClickLabel: String? = null,
    onLongClick: (() -> Unit)? = null,
    onClick: () -> Unit,
): Modifier = eInkSemanticsAndIndication(contentDescription) { interactionSource, indication ->
    combinedClickable(
        interactionSource = interactionSource,
        indication = indication,
        enabled = enabled,
        role = role,
        onLongClickLabel = onLongClickLabel,
        onLongClick = onLongClick,
        onClick = onClick,
    )
}

/**
 * Shared E-Ink vertical swipe gesture modifier. Skips [pointerInput] when both callbacks are null.
 */
@Composable
fun Modifier.eInkVerticalSwipe(
    threshold: Dp = 56.dp,
    onSwipeUp: (() -> Unit)? = null,
    onSwipeDown: (() -> Unit)? = null,
): Modifier {
    if (onSwipeUp == null && onSwipeDown == null) return this
    val currentOnSwipeUp by rememberUpdatedState(onSwipeUp)
    val currentOnSwipeDown by rememberUpdatedState(onSwipeDown)
    return this.pointerInput(threshold, onSwipeUp != null, onSwipeDown != null) {
        var totalDragY = 0f
        val thresholdPx = threshold.toPx()
        detectVerticalDragGestures(
            onDragStart = { totalDragY = 0f },
            onVerticalDrag = { change, dragAmount ->
                change.consume()
                totalDragY += dragAmount
            },
            onDragCancel = { totalDragY = 0f },
            onDragEnd = {
                if (totalDragY <= -thresholdPx) {
                    currentOnSwipeUp?.invoke()
                } else if (totalDragY >= thresholdPx) {
                    currentOnSwipeDown?.invoke()
                }
                totalDragY = 0f
            },
        )
    }
}

/**
 * Shared E-Ink horizontal swipe gesture modifier. Skips [pointerInput] when both callbacks are null.
 */
@Composable
fun Modifier.eInkHorizontalSwipe(
    threshold: Dp = 64.dp,
    onSwipeLeft: (() -> Unit)? = null,
    onSwipeRight: (() -> Unit)? = null,
): Modifier {
    if (onSwipeLeft == null && onSwipeRight == null) return this
    val currentOnSwipeLeft by rememberUpdatedState(onSwipeLeft)
    val currentOnSwipeRight by rememberUpdatedState(onSwipeRight)
    return this.pointerInput(threshold, onSwipeLeft != null, onSwipeRight != null) {
        var totalDragX = 0f
        val thresholdPx = threshold.toPx()
        detectHorizontalDragGestures(
            onDragStart = { totalDragX = 0f },
            onHorizontalDrag = { change, dragAmount ->
                change.consume()
                totalDragX += dragAmount
            },
            onDragCancel = { totalDragX = 0f },
            onDragEnd = {
                if (totalDragX <= -thresholdPx) {
                    currentOnSwipeLeft?.invoke()
                } else if (totalDragX >= thresholdPx) {
                    currentOnSwipeRight?.invoke()
                }
                totalDragX = 0f
            },
        )
    }
}

/**
 * Mutually axis-locked 2D swipe modifier for surfaces supporting both vertical sheet collapse/expand
 * and horizontal pane switching. Locks onto either `HORIZONTAL` or `VERTICAL` once `touchSlop` is
 * exceeded so diagonal gestures invoke at most one callback.
 */
@Composable
fun Modifier.eInkDirectionalSwipe(
    verticalThreshold: Dp = 56.dp,
    horizontalThreshold: Dp = 64.dp,
    onSwipeUp: (() -> Unit)? = null,
    onSwipeDown: (() -> Unit)? = null,
    onSwipeLeft: (() -> Unit)? = null,
    onSwipeRight: (() -> Unit)? = null,
): Modifier {
    val hasVertical = onSwipeUp != null || onSwipeDown != null
    val hasHorizontal = onSwipeLeft != null || onSwipeRight != null
    if (!hasVertical && !hasHorizontal) return this

    val currentOnSwipeUp by rememberUpdatedState(onSwipeUp)
    val currentOnSwipeDown by rememberUpdatedState(onSwipeDown)
    val currentOnSwipeLeft by rememberUpdatedState(onSwipeLeft)
    val currentOnSwipeRight by rememberUpdatedState(onSwipeRight)

    return this.pointerInput(verticalThreshold, horizontalThreshold, hasVertical, hasHorizontal) {
        val vThresholdPx = verticalThreshold.toPx()
        val hThresholdPx = horizontalThreshold.toPx()
        val touchSlop = viewConfiguration.touchSlop

        awaitEachGesture {
            val down = awaitFirstDown(requireUnconsumed = false)
            val pointerId = down.id
            var totalDx = 0f
            var totalDy = 0f
            var lockedAxis = 0 // 0 = unlocked, 1 = horizontal, 2 = vertical
            var cancelled = false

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
                if (lockedAxis == 0 && change.isConsumed) {
                    cancelled = true
                    break
                }

                val delta = change.positionChange()
                totalDx += delta.x
                totalDy += delta.y

                if (lockedAxis == 0) {
                    val absX = abs(totalDx)
                    val absY = abs(totalDy)
                    if (absX > touchSlop || absY > touchSlop) {
                        lockedAxis = when {
                            hasHorizontal && hasVertical -> if (absX > absY) 1 else 2
                            hasHorizontal && absX > absY -> 1
                            hasVertical && absY >= absX -> 2
                            else -> 0
                        }
                    }
                }

                if (lockedAxis != 0) {
                    change.consume()
                }
            }

            if (!cancelled && lockedAxis != 0) {
                if (lockedAxis == 1) {
                    if (totalDx <= -hThresholdPx) {
                        currentOnSwipeLeft?.invoke()
                    } else if (totalDx >= hThresholdPx) {
                        currentOnSwipeRight?.invoke()
                    }
                } else if (lockedAxis == 2) {
                    if (totalDy <= -vThresholdPx) {
                        currentOnSwipeUp?.invoke()
                    } else if (totalDy >= vThresholdPx) {
                        currentOnSwipeDown?.invoke()
                    }
                }
            }
        }
    }
}
