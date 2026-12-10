package com.epod.eink.ui.components

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.PowerManager
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.IndicationNodeFactory
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.detectVerticalDragGestures
import androidx.compose.foundation.interaction.InteractionSource
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.PressInteraction
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.RectangleShape
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.zIndex
import androidx.compose.ui.graphics.drawscope.ContentDrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.positionChange
import androidx.compose.ui.node.DelegatableNode
import androidx.compose.ui.node.DrawModifierNode
import androidx.compose.ui.node.invalidateDraw
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.ProgressBarRangeInfo
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.progressBarRangeInfo
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.setProgress
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.epod.eink.system.MuditaDisplayMode
import com.epod.eink.system.MuditaDisplayModeController
import com.epod.eink.ui.theme.EInkColors
import com.epod.eink.ui.theme.EInkStyle
import com.epod.eink.ui.theme.EInkTheme
import com.epod.eink.ui.theme.EInkTypography
import kotlin.math.abs
import kotlin.math.ceil
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Shared 8.dp rounded corner shape for interactive buttons, toggles, and input boxes,
 * contrasting against sharp 0.dp structural dividers and framed artwork.
 */
val EInkButtonShape = RoundedCornerShape(8.dp)

const val EINK_PAGER_BAR_RESERVE_DP = 47f

fun computePagerBarReserveDp(fontScale: Float): Float {
    val safeScale = (fontScale.takeIf { it.isFinite() } ?: 1f).coerceAtLeast(1f)
    return maxOf(EINK_PAGER_BAR_RESERVE_DP, ceil(24f + 18f * safeScale))
}

/**
 * Tracks whether the physical E-Ink display is interactive (`ACTION_SCREEN_ON`, `ACTION_USER_PRESENT`,
 * `ACTION_SCREEN_OFF` + `Lifecycle.Event.ON_RESUME` re-check) so UI polling loops drop to `0 Hz` when sleeping.
 */
@Composable
fun rememberIsScreenInteractive(): Boolean {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current

    var isScreenInteractive by remember {
        mutableStateOf(queryPowerInteractive(context))
    }

    DisposableEffect(lifecycleOwner, context) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                isScreenInteractive = queryPowerInteractive(context)
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    DisposableEffect(context) {
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(ctx: Context?, intent: Intent?) {
                isScreenInteractive = when (intent?.action) {
                    Intent.ACTION_SCREEN_OFF -> false
                    Intent.ACTION_SCREEN_ON, Intent.ACTION_USER_PRESENT -> true
                    else -> queryPowerInteractive(context)
                }
            }
        }
        val filter = IntentFilter().apply {
            addAction(Intent.ACTION_SCREEN_ON)
            addAction(Intent.ACTION_SCREEN_OFF)
            addAction(Intent.ACTION_USER_PRESENT)
        }
        runCatching {
            ContextCompat.registerReceiver(
                context,
                receiver,
                filter,
                ContextCompat.RECEIVER_NOT_EXPORTED,
            )
        }
        onDispose { runCatching { context.unregisterReceiver(receiver) } }
    }

    return isScreenInteractive
}

private fun queryPowerInteractive(context: Context): Boolean {
    val pm = context.getSystemService(Context.POWER_SERVICE) as? PowerManager ?: return true
    return pm.isInteractive
}

/**
 * Binds Compose-observed E-Ink mode (`!nonEInkMode`), preferred display mode ([preferredMode]),
 * interactive screen state, and soft keyboard visibility (`WindowInsets.ime`) to [controller].
 */
@Composable
fun BindMuditaDisplayMode(
    controller: MuditaDisplayModeController,
    nonEInkMode: Boolean,
    isScreenInteractive: Boolean,
    preferredMode: MuditaDisplayMode = MuditaDisplayMode.DEFAULT,
) {
    val density = LocalDensity.current
    val imeVisible = WindowInsets.ime.getBottom(density) > 0

    LaunchedEffect(controller, nonEInkMode) {
        controller.setEnabled(!nonEInkMode)
    }
    LaunchedEffect(controller, preferredMode) {
        controller.setPreferredMode(preferredMode)
    }
    LaunchedEffect(controller, isScreenInteractive) {
        controller.onScreenInteractiveChanged(isScreenInteractive)
    }
    LaunchedEffect(controller, imeVisible) {
        controller.setImeVisible(imeVisible)
    }
}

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

enum class EInkButtonTone {
    PRIMARY,
    NEUTRAL,
    DESTRUCTIVE,
}

internal data class EInkButtonVisuals(
    val background: Color,
    val foreground: Color,
    val border: Color,
)

internal fun resolveEInkButtonVisuals(
    colors: EInkColors,
    filled: Boolean,
    enabled: Boolean,
    tone: EInkButtonTone,
    isTonal: Boolean = false,
): EInkButtonVisuals = when {
    !enabled -> EInkButtonVisuals(
        background = Color.Transparent,
        foreground = colors.inkDisabled,
        border = colors.borderDisabled,
    )
    filled -> when (tone) {
        EInkButtonTone.PRIMARY -> EInkButtonVisuals(
            background = colors.accent,
            foreground = colors.onAccent,
            border = colors.accent,
        )
        EInkButtonTone.NEUTRAL -> EInkButtonVisuals(
            background = colors.ink,
            foreground = colors.background,
            border = colors.ink,
        )
        EInkButtonTone.DESTRUCTIVE -> EInkButtonVisuals(
            background = colors.danger,
            foreground = colors.onDanger,
            border = colors.danger,
        )
    }
    else -> {
        val bg = if (isTonal) colors.surfaceElevated else Color.Transparent
        when (tone) {
            EInkButtonTone.PRIMARY, EInkButtonTone.NEUTRAL -> EInkButtonVisuals(
                background = bg,
                foreground = colors.ink,
                border = colors.border,
            )
            EInkButtonTone.DESTRUCTIVE -> EInkButtonVisuals(
                background = bg,
                foreground = colors.danger,
                border = colors.danger,
            )
        }
    }
}

@Composable
fun EInkEdgeFadeShadow(
    isTopEdge: Boolean,
    height: Dp = 6.dp,
    modifier: Modifier = Modifier,
) {
    if (!EInkTheme.style.isTonal) return
    val alpha = if (EInkTheme.colors.isNightMode) 0.28f else 0.08f
    val shadowColor = Color.Black.copy(alpha = alpha)
    val brush = if (isTopEdge) {
        Brush.verticalGradient(colors = listOf(Color.Transparent, shadowColor))
    } else {
        Brush.verticalGradient(colors = listOf(shadowColor, Color.Transparent))
    }
    Box(
        modifier = modifier
            .fillMaxWidth()
            .height(height)
            .background(brush),
    )
}

internal fun Modifier.eInkEdgeFadeShadowOverlay(
    isTopEdge: Boolean,
    height: Dp = 6.dp,
    enabled: Boolean,
    isNightMode: Boolean,
): Modifier = if (!enabled) {
    this
} else {
    drawWithContent {
        drawContent()
        val fadeHeightPx = height.toPx().coerceAtLeast(0f)
        if (size.width > 0f && fadeHeightPx > 0f) {
            val topY = if (isTopEdge) -fadeHeightPx else size.height
            val alpha = if (isNightMode) 0.28f else 0.08f
            val shadowColor = Color.Black.copy(alpha = alpha)
            val brush = if (isTopEdge) {
                Brush.verticalGradient(
                    colors = listOf(Color.Transparent, shadowColor),
                    startY = topY,
                    endY = topY + fadeHeightPx,
                )
            } else {
                Brush.verticalGradient(
                    colors = listOf(shadowColor, Color.Transparent),
                    startY = topY,
                    endY = topY + fadeHeightPx,
                )
            }
            drawRect(
                brush = brush,
                topLeft = Offset(0f, topY),
                size = Size(size.width, fadeHeightPx),
            )
        }
    }
}

@Composable
fun EInkSheetHandle(modifier: Modifier = Modifier) {
    if (!EInkTheme.style.isTonal) return
    val colors = EInkTheme.colors
    Box(
        modifier = modifier
            .fillMaxWidth()
            .padding(top = 8.dp, bottom = 6.dp),
        contentAlignment = Alignment.Center,
    ) {
        Box(
            modifier = Modifier
                .size(width = 32.dp, height = 4.dp)
                .clip(RoundedCornerShape(2.dp))
                .background(colors.divider),
        )
    }
}

fun Modifier.eInkTopEdgeHighlight(
    color: Color,
    enabled: Boolean,
    topInset: Dp = 0.dp,
    horizontalInset: Dp = 0.dp,
): Modifier = if (!enabled || color.alpha <= 0f) {
    this
} else {
    drawWithContent {
        drawContent()
        val strokePx = 1.dp.toPx()
        val insetPx = topInset.toPx().coerceAtLeast(0f)
        val horizInsetPx = horizontalInset.toPx().coerceAtLeast(0f)
        val drawWidth = size.width - horizInsetPx * 2f
        if (drawWidth > 0f && strokePx > 0f && insetPx < size.height) {
            drawRect(
                color = color,
                topLeft = Offset(horizInsetPx, insetPx),
                size = Size(drawWidth, strokePx.coerceAtMost(size.height - insetPx)),
            )
        }
    }
}

@Composable
fun EInkDivider(
    modifier: Modifier = Modifier,
    thickness: Dp = 1.dp,
) {
    val colors = EInkTheme.colors
    Box(
        modifier = modifier
            .fillMaxWidth()
            .height(thickness)
            .background(colors.divider),
    )
}

data class EInkSelectionRowColors(
    val background: Color,
    val foreground: Color,
    val secondaryForeground: Color,
)

fun resolveEInkSelectionRowColors(
    selected: Boolean,
    colors: EInkColors,
    style: EInkStyle,
): EInkSelectionRowColors = when {
    !selected -> EInkSelectionRowColors(
        background = Color.Transparent,
        foreground = colors.ink,
        secondaryForeground = colors.inkSecondary,
    )
    style.isTonal -> EInkSelectionRowColors(
        background = colors.surfaceSubtle,
        foreground = colors.accent,
        secondaryForeground = colors.inkSecondary,
    )
    else -> EInkSelectionRowColors(
        background = colors.ink,
        foreground = colors.background,
        secondaryForeground = colors.background,
    )
}

@Composable
fun rememberEInkSelectionRowColors(selected: Boolean): EInkSelectionRowColors =
    resolveEInkSelectionRowColors(
        selected = selected,
        colors = EInkTheme.colors,
        style = EInkTheme.style,
    )

@Composable
fun EInkToastBanner(
    text: String,
    modifier: Modifier = Modifier,
    maxLines: Int = 1,
    textAlign: TextAlign = TextAlign.Center,
) {
    val colors = EInkTheme.colors
    val style = EInkTheme.style
    val toastBg = if (style.isTonal) colors.surfaceElevated else colors.ink
    val toastFg = if (style.isTonal) colors.ink else colors.background
    val shadowTint = colors.shadowTint()
    val shadowModifier = if (style.overlayShadowElevation > 0.dp) {
        Modifier.shadow(
            elevation = style.overlayShadowElevation,
            shape = EInkButtonShape,
            clip = false,
            ambientColor = shadowTint,
            spotColor = shadowTint,
        )
    } else {
        Modifier
    }
    Box(
        modifier = modifier
            .then(shadowModifier)
            .clip(EInkButtonShape)
            .background(toastBg, EInkButtonShape)
            .then(
                if (style.isTonal) {
                    Modifier.border(1.dp, colors.border, EInkButtonShape)
                } else {
                    Modifier
                },
            )
            .padding(horizontal = 14.dp, vertical = 7.dp),
        contentAlignment = Alignment.Center,
    ) {
        BasicText(
            text = text,
            style = EInkTypography.caption.copy(
                color = toastFg,
                fontWeight = FontWeight.Bold,
                textAlign = textAlign,
            ),
            maxLines = maxLines.coerceAtLeast(1),
            overflow = TextOverflow.Ellipsis,
        )
    }
}

@Composable
fun EInkButton(
    text: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    filled: Boolean = false,
    enabled: Boolean = true,
    minHeight: Dp = 48.dp,
    borderWidth: Dp = EInkTheme.style.controlBorderWidth,
    shape: Shape = EInkButtonShape,
    contentPadding: PaddingValues = PaddingValues(horizontal = 10.dp, vertical = 8.dp),
    contentDescription: String? = null,
    textStyle: TextStyle = EInkTypography.button,
    leadingIcon: (@Composable (Color) -> Unit)? = null,
    trailingIcon: (@Composable (Color) -> Unit)? = null,
    tone: EInkButtonTone = EInkButtonTone.PRIMARY,
) {
    val colors = EInkTheme.colors
    val style = EInkTheme.style
    val visuals = resolveEInkButtonVisuals(
        colors = colors,
        filled = filled,
        enabled = enabled,
        tone = tone,
        isTonal = style.isTonal,
    )
    val effectiveBorderWidth = if (enabled) borderWidth else 1.dp
    val shadowTint = colors.shadowTint()
    val shadowModifier = if (enabled && style.buttonShadowElevation > 0.dp) {
        Modifier.shadow(
            elevation = style.buttonShadowElevation,
            shape = shape,
            clip = false,
            ambientColor = shadowTint,
            spotColor = shadowTint,
        )
    } else {
        Modifier
    }

    Box(
        modifier = modifier
            .defaultMinSize(minHeight = minHeight)
            .then(shadowModifier)
            .clip(shape)
            .background(visuals.background, shape)
            .eInkTopEdgeHighlight(
                color = colors.edgeHighlight,
                enabled = enabled && style.isTonal,
                topInset = effectiveBorderWidth,
            )
            .border(width = effectiveBorderWidth, color = visuals.border, shape = shape)
            .eInkClickable(
                enabled = enabled,
                contentDescription = contentDescription,
                onClick = onClick,
            )
            .padding(contentPadding),
        contentAlignment = Alignment.Center,
    ) {
        if (leadingIcon == null && trailingIcon == null) {
            BasicText(
                text = text,
                style = textStyle.copy(color = visuals.foreground),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        } else {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                leadingIcon?.invoke(visuals.foreground)
                BasicText(
                    text = text,
                    style = textStyle.copy(color = visuals.foreground),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                trailingIcon?.invoke(visuals.foreground)
            }
        }
    }
}

@Composable
fun EInkIconButton(
    contentDescription: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    filled: Boolean = false,
    enabled: Boolean = true,
    buttonSize: Dp = 48.dp,
    borderWidth: Dp = EInkTheme.style.controlBorderWidth,
    shape: Shape = EInkButtonShape,
    tone: EInkButtonTone = EInkButtonTone.PRIMARY,
    icon: @Composable (Color) -> Unit,
) {
    val colors = EInkTheme.colors
    val style = EInkTheme.style
    val visuals = resolveEInkButtonVisuals(
        colors = colors,
        filled = filled,
        enabled = enabled,
        tone = tone,
        isTonal = style.isTonal,
    )
    val effectiveBorderWidth = if (enabled) borderWidth else 1.dp
    val shadowTint = colors.shadowTint()
    val shadowModifier = if (enabled && style.buttonShadowElevation > 0.dp) {
        Modifier.shadow(
            elevation = style.buttonShadowElevation,
            shape = shape,
            clip = false,
            ambientColor = shadowTint,
            spotColor = shadowTint,
        )
    } else {
        Modifier
    }

    Box(
        modifier = modifier
            .defaultMinSize(minWidth = buttonSize, minHeight = buttonSize)
            .then(shadowModifier)
            .clip(shape)
            .background(visuals.background, shape)
            .eInkTopEdgeHighlight(
                color = colors.edgeHighlight,
                enabled = enabled && style.isTonal,
                topInset = effectiveBorderWidth,
            )
            .border(width = effectiveBorderWidth, color = visuals.border, shape = shape)
            .eInkClickable(
                enabled = enabled,
                contentDescription = contentDescription,
                onClick = onClick,
            ),
        contentAlignment = Alignment.Center,
    ) {
        icon(visuals.foreground)
    }
}

internal const val DEFAULT_BACK_BUTTON_CONTENT_DESCRIPTION = "Back"

@Composable
fun EInkBackButton(
    label: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    textStyle: TextStyle = EInkTypography.headerTitle,
    contentDescription: String = DEFAULT_BACK_BUTTON_CONTENT_DESCRIPTION,
    leadingIcon: @Composable (Color) -> Unit = { fg ->
        BackArrowGlyph(
            color = fg,
            modifier = Modifier.size(16.dp),
        )
    },
) {
    val colors = EInkTheme.colors
    Row(
        modifier = modifier
            .defaultMinSize(minHeight = 32.dp)
            .eInkClickable(
                contentDescription = contentDescription,
                onClick = onClick,
            )
            .padding(start = 2.dp, end = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        leadingIcon(colors.ink)
        BasicText(
            text = label,
            style = textStyle.copy(color = colors.ink),
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

@Composable
fun EInkTopBar(
    modifier: Modifier = Modifier,
    horizontalPadding: Dp = 10.dp,
    backgroundColor: Color? = null,
    showElevationShadow: Boolean = true,
    leftContent: @Composable RowScope.() -> Unit,
    rightContent: @Composable RowScope.() -> Unit = {},
) {
    val colors = EInkTheme.colors
    val style = EInkTheme.style
    val barBackground = backgroundColor ?: if (style.isTonal) colors.surface else colors.background
    val shadowTint = colors.shadowTint()
    val shadowModifier = if (showElevationShadow && style.barShadowElevation > 0.dp) {
        Modifier
            .zIndex(1f)
            .shadow(
                elevation = style.barShadowElevation,
                shape = RectangleShape,
                clip = false,
                ambientColor = shadowTint,
                spotColor = shadowTint,
            )
    } else {
        Modifier
    }
    BoxWithConstraints(
        modifier = modifier
            .fillMaxWidth()
            .then(shadowModifier)
            .eInkEdgeFadeShadowOverlay(
                isTopEdge = false,
                height = 5.dp,
                enabled = showElevationShadow && style.isTonal,
                isNightMode = colors.isNightMode,
            )
            .background(barBackground),
    ) {
        val safeHorizPad = horizontalPadding.coerceAtLeast(0.dp)
        val rightMaxWidth = ((maxWidth - safeHorizPad * 2 - 8.dp).coerceAtLeast(120.dp)) * 0.56f
        Column(modifier = Modifier.fillMaxWidth()) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .defaultMinSize(minHeight = 46.dp)
                    .padding(horizontal = safeHorizPad, vertical = 7.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Row(
                    modifier = Modifier
                        .weight(1f, fill = false)
                        .padding(end = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    content = leftContent,
                )
                Row(
                    modifier = Modifier.widthIn(max = rightMaxWidth),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    content = rightContent,
                )
            }
            EInkDivider(thickness = style.barDividerWidth)
        }
    }
}

@Composable
fun EInkCollapseTitle(
    title: String,
    collapseContentDescription: String,
    onCollapse: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = EInkTheme.colors
    Row(
        modifier = modifier
            .defaultMinSize(minHeight = 32.dp)
            .eInkClickable(
                contentDescription = collapseContentDescription,
                onClick = onCollapse,
            )
            .padding(start = 2.dp, end = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        VerticalChevronGlyph(
            color = colors.ink,
            directionDown = true,
            modifier = Modifier.size(16.dp),
        )
        BasicText(
            text = title,
            style = EInkTypography.headerTitle.copy(color = colors.ink),
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

@Composable
fun EInkCollapseTopBar(
    title: String,
    collapseContentDescription: String,
    onCollapse: () -> Unit,
    modifier: Modifier = Modifier,
    onSwipeLeft: (() -> Unit)? = null,
    onSwipeRight: (() -> Unit)? = null,
    horizontalPadding: Dp = 10.dp,
    enableSwipeGestures: Boolean = true,
) {
    val colors = EInkTheme.colors
    val style = EInkTheme.style
    val barBackground = if (style.isTonal) colors.surface else colors.background
    val shadowTint = colors.shadowTint()
    val shadowModifier = if (style.barShadowElevation > 0.dp) {
        Modifier
            .zIndex(1f)
            .shadow(
                elevation = style.barShadowElevation,
                shape = RectangleShape,
                clip = false,
                ambientColor = shadowTint,
                spotColor = shadowTint,
            )
    } else {
        Modifier
    }
    val safeHorizPad = (horizontalPadding.value.takeIf { it.isFinite() } ?: 10f).coerceAtLeast(0f).dp
    Column(
        modifier = modifier
            .fillMaxWidth()
            .then(shadowModifier)
            .eInkEdgeFadeShadowOverlay(
                isTopEdge = false,
                height = 5.dp,
                enabled = style.isTonal,
                isNightMode = colors.isNightMode,
            )
            .background(barBackground),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .defaultMinSize(minHeight = 46.dp)
                .then(
                    if (enableSwipeGestures) {
                        Modifier.eInkDirectionalSwipe(
                            verticalThreshold = 36.dp,
                            onSwipeDown = onCollapse,
                            onSwipeLeft = onSwipeLeft,
                            onSwipeRight = onSwipeRight,
                        )
                    } else {
                        Modifier
                    },
                )
                .padding(horizontal = safeHorizPad, vertical = 7.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            EInkCollapseTitle(
                title = title,
                collapseContentDescription = collapseContentDescription,
                onCollapse = onCollapse,
                modifier = Modifier.weight(1f),
            )
        }
        EInkDivider(thickness = style.barDividerWidth)
    }
}

@Composable
fun EInkSegmentedToggle(
    options: List<String>,
    selectedIndex: Int,
    onSelect: (Int) -> Unit,
    modifier: Modifier = Modifier,
    minHeight: Dp = 48.dp,
    horizontalPadding: Dp = 8.dp,
    useEqualWeights: Boolean = true,
    maxLines: Int = 2,
    textStyle: TextStyle = EInkTypography.button,
    shape: Shape = EInkButtonShape,
) {
    EInkSegmentedToggleFrame(
        options = options,
        selectedIndex = selectedIndex,
        onSelect = onSelect,
        modifier = modifier,
        minHeight = minHeight,
        horizontalPadding = horizontalPadding,
        useEqualWeights = useEqualWeights,
        shape = shape,
    ) { label, fgColor ->
        BasicText(
            text = label,
            style = textStyle.copy(
                color = fgColor,
                textAlign = TextAlign.Center,
            ),
            maxLines = maxLines,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

data class EInkIconSegmentedOption(
    val contentDescription: String,
    val icon: @Composable (Color) -> Unit,
)

@Composable
fun EInkIconSegmentedToggle(
    options: List<EInkIconSegmentedOption>,
    selectedIndex: Int,
    onSelect: (Int) -> Unit,
    modifier: Modifier = Modifier,
    minHeight: Dp = 48.dp,
    horizontalPadding: Dp = 4.dp,
    useEqualWeights: Boolean = true,
    shape: Shape = EInkButtonShape,
) {
    EInkSegmentedToggleFrame(
        options = options,
        selectedIndex = selectedIndex,
        onSelect = onSelect,
        modifier = modifier,
        minHeight = minHeight,
        horizontalPadding = horizontalPadding,
        useEqualWeights = useEqualWeights,
        shape = shape,
        contentDescriptionFor = { it.contentDescription },
    ) { option, fgColor ->
        option.icon(fgColor)
    }
}

@Composable
private fun <T> EInkSegmentedToggleFrame(
    options: List<T>,
    selectedIndex: Int,
    onSelect: (Int) -> Unit,
    modifier: Modifier,
    minHeight: Dp,
    horizontalPadding: Dp,
    useEqualWeights: Boolean,
    shape: Shape,
    contentDescriptionFor: (T) -> String? = { null },
    segmentContent: @Composable (option: T, fgColor: Color) -> Unit,
) {
    val colors = EInkTheme.colors
    val style = EInkTheme.style
    val innerRuleWidth = style.subtleBorderWidth
    val shadowTint = colors.shadowTint()
    val shadowModifier = if (style.buttonShadowElevation > 0.dp) {
        Modifier.shadow(
            elevation = style.buttonShadowElevation,
            shape = shape,
            clip = false,
            ambientColor = shadowTint,
            spotColor = shadowTint,
        )
    } else {
        Modifier
    }
    Row(
        modifier = modifier
            .height(IntrinsicSize.Min)
            .then(shadowModifier)
            .clip(shape)
            .background(if (style.isTonal) colors.surfaceElevated else Color.Transparent, shape)
            .eInkTopEdgeHighlight(
                color = colors.edgeHighlight,
                enabled = style.isTonal,
                topInset = style.controlBorderWidth,
            )
            .border(width = style.controlBorderWidth, color = colors.border, shape = shape),
    ) {
        options.forEachIndexed { index, option ->
            if (index > 0) {
                Box(
                    modifier = Modifier
                        .width(innerRuleWidth)
                        .fillMaxHeight()
                        .background(colors.divider),
                )
            }
            val isSelected = index == selectedIndex
            val widthModifier = if (useEqualWeights) Modifier.weight(1f) else Modifier
            Box(
                modifier = widthModifier
                    .defaultMinSize(minHeight = minHeight)
                    .background(if (isSelected) colors.accent else Color.Transparent)
                    .semantics { selected = isSelected }
                    .eInkClickable(
                        role = Role.Tab,
                        contentDescription = contentDescriptionFor(option),
                    ) { onSelect(index) }
                    .padding(horizontal = horizontalPadding, vertical = 4.dp),
                contentAlignment = Alignment.Center,
            ) {
                segmentContent(option, if (isSelected) colors.onAccent else colors.ink)
            }
        }
    }
}

@Composable
fun EInkPagerBar(
    currentPage: Int,
    totalPages: Int,
    onPrev: () -> Unit,
    onNext: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = EInkTheme.colors
    val safeTotal = totalPages.coerceAtLeast(1)
    val safePage = currentPage.coerceIn(0, safeTotal - 1)
    val hasPrev = safePage > 0
    val hasNext = safePage < safeTotal - 1

    Row(
        modifier = modifier
            .fillMaxWidth()
            .defaultMinSize(minHeight = 46.dp)
            .padding(horizontal = 10.dp, vertical = 7.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        if (hasPrev) {
            EInkButton(
                text = "Prev",
                onClick = onPrev,
                minHeight = 32.dp,
                contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp),
                textStyle = EInkTypography.caption,
                leadingIcon = { fg -> ChevronGlyph(color = fg, directionLeft = true, modifier = Modifier.size(12.dp)) },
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
            modifier = Modifier.weight(1f),
        )
        if (hasNext) {
            EInkButton(
                text = "Next",
                onClick = onNext,
                minHeight = 32.dp,
                contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp),
                textStyle = EInkTypography.caption,
                trailingIcon = { fg -> ChevronGlyph(color = fg, directionLeft = false, modifier = Modifier.size(12.dp)) },
            )
        }
    }
}

/**
 * High-contrast E-Ink seek bar supporting both tap-to-seek and horizontal drag-to-seek.
 * Draws a 6dp outlined/filled bar and a 16dp solid thumb inside a configurable touch target.
 */
@Composable
fun EInkSeekBar(
    positionMs: Long,
    durationMs: Long,
    onSeekTo: (Long) -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = durationMs > 0L,
    touchHeight: Dp = 28.dp,
) {
    val colors = EInkTheme.colors
    val style = EInkTheme.style
    var dragFraction by remember(durationMs) { mutableStateOf<Float?>(null) }

    val committedFraction = if (durationMs > 0L) {
        (positionMs.toFloat() / durationMs.toFloat()).coerceIn(0f, 1f)
    } else {
        0f
    }
    val activeFraction = dragFraction ?: committedFraction

    Box(
        modifier = modifier
            .fillMaxWidth()
            .height(touchHeight)
            .semantics(mergeDescendants = true) {
                contentDescription = "Playback position"
                progressBarRangeInfo = ProgressBarRangeInfo(
                    current = if (durationMs > 0L) positionMs.coerceIn(0L, durationMs).toFloat() else 0f,
                    range = 0f..(durationMs.coerceAtLeast(1L).toFloat()),
                )
                if (enabled && durationMs > 0L) {
                    setProgress { targetValue ->
                        onSeekTo(targetValue.toLong().coerceIn(0L, durationMs))
                        true
                    }
                }
            }
            .pointerInput(durationMs, enabled) {
                if (!enabled || durationMs <= 0L) return@pointerInput
                detectTapGestures { offset ->
                    val width = size.width.toFloat().coerceAtLeast(1f)
                    val fraction = (offset.x / width).coerceIn(0f, 1f)
                    onSeekTo((fraction * durationMs).toLong())
                }
            }
            .pointerInput(durationMs, enabled) {
                if (!enabled || durationMs <= 0L) return@pointerInput
                detectHorizontalDragGestures(
                    onDragStart = { offset ->
                        val width = size.width.toFloat().coerceAtLeast(1f)
                        dragFraction = (offset.x / width).coerceIn(0f, 1f)
                    },
                    onHorizontalDrag = { change, _ ->
                        change.consume()
                        val width = size.width.toFloat().coerceAtLeast(1f)
                        dragFraction = (change.position.x / width).coerceIn(0f, 1f)
                    },
                    onDragEnd = {
                        val finalFrac = dragFraction
                        dragFraction = null
                        if (finalFrac != null) {
                            onSeekTo((finalFrac * durationMs).toLong())
                        }
                    },
                    onDragCancel = {
                        dragFraction = null
                    },
                )
            },
        contentAlignment = Alignment.Center,
    ) {
        Canvas(
            modifier = Modifier
                .fillMaxWidth()
                .height(24.dp),
        ) {
            val trackHeight = 6.dp.toPx()
            val thumbRadius = 8.dp.toPx()
            val usableWidth = (size.width - thumbRadius * 2f).coerceAtLeast(1f)
            val trackTop = (size.height - trackHeight) / 2f
            val thumbX = thumbRadius + activeFraction * usableWidth
            val activeColor = if (enabled) colors.accent else colors.inkDisabled
            val trackCorner = if (style.isTonal) CornerRadius(trackHeight / 2f, trackHeight / 2f) else CornerRadius.Zero

            // Unfilled track background (+ border only when trackBorderWidth > 0.dp)
            drawRoundRect(
                color = colors.trackUnfilled,
                topLeft = Offset(thumbRadius, trackTop),
                size = Size(usableWidth, trackHeight),
                cornerRadius = trackCorner,
            )
            if (style.trackBorderWidth > 0.dp) {
                drawRoundRect(
                    color = if (enabled) colors.border else colors.borderDisabled,
                    topLeft = Offset(thumbRadius, trackTop),
                    size = Size(usableWidth, trackHeight),
                    cornerRadius = trackCorner,
                    style = Stroke(width = style.trackBorderWidth.toPx()),
                )
            }

            // Filled progress bar
            val fillWidth = (thumbX - thumbRadius).coerceAtLeast(0f)
            if (fillWidth > 0f) {
                drawRoundRect(
                    color = activeColor,
                    topLeft = Offset(thumbRadius, trackTop),
                    size = Size(fillWidth, trackHeight),
                    cornerRadius = trackCorner,
                )
            }

            // Contrast ring around thumb in strict E-Ink mode so it stays visible over solid ink fill
            if (!style.isTonal) {
                drawCircle(
                    color = colors.background,
                    radius = thumbRadius + 1.5.dp.toPx(),
                    center = Offset(thumbX, size.height / 2f),
                )
            }
            drawCircle(
                color = activeColor,
                radius = thumbRadius,
                center = Offset(thumbX, size.height / 2f),
            )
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
