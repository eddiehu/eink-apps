package com.epod.eink.ui.components

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.epod.eink.ui.theme.EInkColors
import com.epod.eink.ui.theme.EInkStyle
import com.epod.eink.ui.theme.EInkTheme
import com.epod.eink.ui.theme.EInkTypography

/**
 * Single action rendered inside [EInkInlineActionRow] when expanded via long-press.
 */
@Immutable
data class EInkInlineAction(
    val id: String,
    val label: String,
    val contentDescription: String = label,
    val tone: EInkButtonTone = EInkButtonTone.PRIMARY,
    val enabled: Boolean = true,
    val icon: (@Composable (Color, Modifier) -> Unit)? = null,
    val onClick: () -> Unit,
)

/**
 * Hoisted single-active-row state for a list of [EInkInlineActionRow] items.
 */
@Stable
class EInkInlineActionState {
    var activeKey by mutableStateOf<Any?>(null)
        private set

    val isAnyActive: Boolean
        get() = activeKey != null

    fun isActive(itemKey: Any): Boolean = activeKey == itemKey

    fun open(itemKey: Any) {
        activeKey = itemKey
    }

    fun toggle(itemKey: Any) {
        activeKey = if (activeKey == itemKey) null else itemKey
    }

    fun dismiss() {
        activeKey = null
    }
}

@Composable
fun rememberEInkInlineActionState(): EInkInlineActionState =
    remember { EInkInlineActionState() }

internal data class InlineActionGridSpec(
    val columns: Int,
    val rows: Int,
)

internal fun computeInlineActionGridSpec(
    actionCount: Int,
    availableWidthDp: Float,
    fontScale: Float,
    longestWordChars: Int,
    stripHorizontalPaddingDp: Float = 0f,
    frameOverheadDp: Float = 41f,
): InlineActionGridSpec {
    if (actionCount <= 0) return InlineActionGridSpec(columns = 1, rows = 1)
    val safeWidth = availableWidthDp.takeIf { it.isFinite() && it > 0f } ?: 320f
    val safeScale = (fontScale.takeIf { it.isFinite() } ?: 1f).coerceAtLeast(0.85f)
    val safePad = stripHorizontalPaddingDp.takeIf { it.isFinite() && it >= 0f } ?: 0f
    val safeOverhead = frameOverheadDp.takeIf { it.isFinite() && it >= 0f } ?: 41f
    val usableActionsWidthDp = (safeWidth - safePad - safeOverhead).coerceAtLeast(80f)
    val singleRowCellWidthDp =
        (usableActionsWidthDp - (actionCount - 1).coerceAtLeast(0)) / actionCount.toFloat()
    val estimatedWordWidthDp = longestWordChars.coerceAtLeast(1) * (8.5f * safeScale) + 12f
    val fitsSingleRow = actionCount <= 3 &&
        singleRowCellWidthDp >= maxOf(76f, estimatedWordWidthDp)
    val fitsWideSingleRow = actionCount == 4 &&
        usableActionsWidthDp >= 380f &&
        singleRowCellWidthDp >= maxOf(92f, estimatedWordWidthDp)
    return if (fitsSingleRow || fitsWideSingleRow) {
        InlineActionGridSpec(columns = actionCount, rows = 1)
    } else {
        val cols = 2.coerceAtMost(actionCount)
        val rows = (actionCount + cols - 1) / cols
        InlineActionGridSpec(columns = cols, rows = rows)
    }
}

private data class InlineActionTextStyleSpec(
    val color: Color,
    val fontWeight: FontWeight,
)

private fun resolveInlineActionTextStyleSpec(
    action: EInkInlineAction,
    colors: EInkColors,
    style: EInkStyle,
): InlineActionTextStyleSpec = when {
    !action.enabled -> InlineActionTextStyleSpec(
        color = colors.inkDisabled,
        fontWeight = FontWeight.Bold,
    )
    !style.isTonal -> InlineActionTextStyleSpec(
        color = colors.ink,
        fontWeight = FontWeight.Bold,
    )
    else -> when (action.tone) {
        EInkButtonTone.PRIMARY -> InlineActionTextStyleSpec(
            color = colors.accent,
            fontWeight = FontWeight.Bold,
        )
        EInkButtonTone.NEUTRAL -> InlineActionTextStyleSpec(
            color = colors.ink,
            fontWeight = FontWeight.SemiBold,
        )
        EInkButtonTone.DESTRUCTIVE -> InlineActionTextStyleSpec(
            color = colors.danger,
            fontWeight = FontWeight.Bold,
        )
    }
}

private val WHITESPACE_REGEX = Regex("\\s+")

/**
 * In-row replacement long-press action band container.
 *
 * Swaps [content] in place with a full-bleed vertical-divider action band inside the exact same
 * cell bounds in fixed-slot E-Ink mode, and sizes safely via `IntrinsicSize.Min` inside unbounded
 * vertical scroll containers (`LazyColumn`). [content] is rendered edge-to-edge with zero outer
 * padding; [stripPadding] defaults to `PaddingValues(0.dp)` so the expanded band spans the row.
 */
@Composable
fun EInkInlineActionRow(
    itemKey: Any,
    state: EInkInlineActionState,
    actions: List<EInkInlineAction>,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    stripPadding: PaddingValues = PaddingValues(0.dp),
    preserveNormalHeight: Boolean = true,
    normalContentDescription: String? = null,
    longClickLabel: String? = "More actions",
    onMenuOpened: (() -> Unit)? = null,
    leadingStrip: (@Composable BoxScope.() -> Unit)? = null,
    leadingStripWidthDp: Float = 0f,
    content: @Composable BoxScope.() -> Unit,
) {
    val isOpen = state.isActive(itemKey)
    val isAnyActive = state.isAnyActive
    val haptic = LocalHapticFeedback.current
    val normalHeightHolder = remember(itemKey) { IntArray(1) }

    if (!isOpen) {
        val closedClickableModifier = Modifier.eInkCombinedClickable(
            enabled = enabled || isAnyActive,
            contentDescription = normalContentDescription,
            onLongClickLabel = if (enabled && actions.isNotEmpty()) longClickLabel else null,
            onLongClick = if (enabled && actions.isNotEmpty()) {
                {
                    haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                    state.open(itemKey)
                    onMenuOpened?.invoke()
                }
            } else {
                null
            },
            onClick = {
                if (state.isAnyActive) {
                    state.dismiss()
                } else if (enabled) {
                    onClick()
                }
            },
        )
        Layout(
            modifier = modifier,
            content = {
                Box(modifier = closedClickableModifier, content = content)
            },
        ) { measurables, constraints ->
            val hasBoundedHeight = constraints.hasBoundedHeight
            val minWidth = if (constraints.hasBoundedWidth) constraints.maxWidth else constraints.minWidth
            val childConstraints = if (hasBoundedHeight) {
                constraints.copy(
                    minWidth = minWidth,
                    minHeight = constraints.maxHeight,
                )
            } else {
                constraints.copy(
                    minWidth = minWidth,
                )
            }
            val placeable = measurables[0].measure(childConstraints)
            layout(placeable.width, placeable.height) {
                if (!hasBoundedHeight) {
                    normalHeightHolder[0] = placeable.height
                }
                placeable.placeRelative(0, 0)
            }
        }
    } else {
        val normalHeightPx = normalHeightHolder[0]
        BoxWithConstraints(modifier = modifier) {
            val hasBoundedHeight = constraints.hasBoundedHeight
            val colors = EInkTheme.colors
            val style = EInkTheme.style
            BackHandler(enabled = LocalEInkRouteActive.current) { state.dismiss() }

            val density = LocalDensity.current
            val layoutDirection = LocalLayoutDirection.current
            val bandBg = if (style.isTonal) colors.surface else colors.background
            val closeGlyphColor = if (style.isTonal) colors.inkSecondary else colors.ink
            val horizPadSumDp = stripPadding.calculateLeftPadding(layoutDirection).value +
                stripPadding.calculateRightPadding(layoutDirection).value
            val vertPadSum = stripPadding.calculateTopPadding() + stripPadding.calculateBottomPadding()
            val availableWidthDp = if (maxWidth.value.isFinite()) maxWidth.value else 320f
            val longestWordChars = actions
                .maxOfOrNull { action ->
                    action.label.trim().split(WHITESPACE_REGEX).maxOfOrNull { it.length } ?: 0
                }
                ?.coerceAtLeast(1) ?: 1

            val safeLeadingWidthDp = if (leadingStrip != null && leadingStripWidthDp.isFinite() && leadingStripWidthDp > 0f) {
                leadingStripWidthDp
            } else {
                0f
            }
            val leadingOverheadDp = if (leadingStrip != null) safeLeadingWidthDp + 1f else 0f

            val gridSpec = computeInlineActionGridSpec(
                actionCount = actions.size,
                availableWidthDp = availableWidthDp,
                fontScale = density.fontScale,
                longestWordChars = longestWordChars,
                stripHorizontalPaddingDp = horizPadSumDp,
                frameOverheadDp = 41f + leadingOverheadDp,
            )

            val isMultiRow = gridSpec.rows > 1
            val hasAnyIcon = actions.any { it.icon != null }
            val safeFontScale = density.fontScale.coerceAtLeast(1f)
            val defaultMinStripHeightDp = when {
                isMultiRow -> (76f * safeFontScale).dp
                hasAnyIcon -> (60f * safeFontScale).dp
                else -> (48f * safeFontScale).dp
            }
            val normalHeightDp = if (preserveNormalHeight && normalHeightPx > 0) {
                with(density) { normalHeightPx.toDp() }
            } else {
                0.dp
            }
            val minStripHeightDp = maxOf(normalHeightDp, defaultMinStripHeightDp)
            val bandMinHeightDp = (minStripHeightDp - vertPadSum).coerceAtLeast(44.dp)
            val rowCount = gridSpec.rows.coerceAtLeast(1)
            val dividerCount = (rowCount - 1).coerceAtLeast(0)
            val unboundedRowMinHeightDp =
                ((bandMinHeightDp - dividerCount.dp) / rowCount)
                    .coerceAtLeast(32.dp)

            val gutterInteractionSource = remember { MutableInteractionSource() }
            val outerStripModifier = (if (hasBoundedHeight) Modifier.fillMaxSize() else Modifier.fillMaxWidth())
                .clickable(
                    interactionSource = gutterInteractionSource,
                    indication = null,
                    onClick = { state.dismiss() },
                )
                .padding(stripPadding)

            val eInkTopBottomBorderModifier = if (!style.isTonal) {
                val borderColor = colors.border
                Modifier.drawWithContent {
                    drawContent()
                    val strokePx = 1.dp.toPx()
                    drawLine(
                        color = borderColor,
                        start = Offset(0f, strokePx * 0.5f),
                        end = Offset(size.width, strokePx * 0.5f),
                        strokeWidth = strokePx,
                    )
                    drawLine(
                        color = borderColor,
                        start = Offset(0f, size.height - strokePx * 0.5f),
                        end = Offset(size.width, size.height - strokePx * 0.5f),
                        strokeWidth = strokePx,
                    )
                }
            } else {
                Modifier
            }
            val bandModifier = (if (hasBoundedHeight) {
                Modifier.fillMaxSize()
            } else {
                Modifier
                    .fillMaxWidth()
                    .defaultMinSize(minHeight = bandMinHeightDp)
                    .height(IntrinsicSize.Min)
            })
                .background(bandBg)
                .then(eInkTopBottomBorderModifier)

            val captionStyle = EInkTypography.caption
            val actionBaseStyle = if (isMultiRow) {
                captionStyle.copy(
                    fontSize = 12.sp,
                    lineHeight = 16.sp,
                    textAlign = TextAlign.Center,
                )
            } else {
                captionStyle.copy(textAlign = TextAlign.Center)
            }

            Box(
                modifier = outerStripModifier,
                contentAlignment = Alignment.Center,
            ) {
                Row(modifier = bandModifier) {
                    if (leadingStrip != null) {
                        Box(
                            modifier = Modifier
                                .then(if (safeLeadingWidthDp > 0f) Modifier.width(safeLeadingWidthDp.dp) else Modifier)
                                .fillMaxHeight(),
                            contentAlignment = Alignment.Center,
                            content = leadingStrip,
                        )
                        Box(
                            modifier = Modifier
                                .width(1.dp)
                                .fillMaxHeight()
                                .background(colors.divider),
                        )
                    }
                    if (actions.isEmpty()) {
                        Spacer(modifier = Modifier.weight(1f).fillMaxHeight())
                    } else {
                        Column(
                            modifier = Modifier
                                .weight(1f)
                                .fillMaxHeight(),
                        ) {
                            val actionRows = actions.chunked(gridSpec.columns)
                            actionRows.forEachIndexed { rowIndex, rowActions ->
                                if (rowIndex > 0) {
                                    EInkDivider(thickness = 1.dp)
                                }
                                val rowModifier = if (hasBoundedHeight) {
                                    Modifier
                                        .weight(1f)
                                        .fillMaxWidth()
                                } else {
                                    Modifier
                                        .fillMaxWidth()
                                        .defaultMinSize(minHeight = unboundedRowMinHeightDp)
                                        .height(IntrinsicSize.Min)
                                }
                                Row(modifier = rowModifier) {
                                    rowActions.forEachIndexed { colIndex, action ->
                                        if (colIndex > 0) {
                                            Box(
                                                modifier = Modifier
                                                    .width(1.dp)
                                                    .fillMaxHeight()
                                                    .background(colors.divider),
                                            )
                                        }
                                        val textSpec = resolveInlineActionTextStyleSpec(
                                            action = action,
                                            colors = colors,
                                            style = style,
                                        )
                                        Box(
                                            modifier = Modifier
                                                .weight(1f)
                                                .fillMaxHeight()
                                                .eInkClickable(
                                                    enabled = action.enabled,
                                                    role = Role.Button,
                                                    contentDescription = action.contentDescription,
                                                    onClick = {
                                                        state.dismiss()
                                                        action.onClick()
                                                    },
                                                )
                                                .padding(
                                                    horizontal = 6.dp,
                                                    vertical = if (isMultiRow) 2.dp else 4.dp,
                                                ),
                                            contentAlignment = Alignment.Center,
                                        ) {
                                            val actionIcon = action.icon
                                            if (actionIcon == null) {
                                                BasicText(
                                                    text = action.label,
                                                    style = actionBaseStyle.copy(
                                                        color = textSpec.color,
                                                        fontWeight = textSpec.fontWeight,
                                                    ),
                                                    maxLines = if (isMultiRow) 1 else 2,
                                                    overflow = TextOverflow.Ellipsis,
                                                )
                                            } else if (isMultiRow) {
                                                Row(
                                                    verticalAlignment = Alignment.CenterVertically,
                                                    horizontalArrangement = Arrangement.Center,
                                                ) {
                                                    actionIcon(textSpec.color, Modifier.size(14.dp))
                                                    Spacer(modifier = Modifier.width(5.dp))
                                                    BasicText(
                                                        text = action.label,
                                                        style = actionBaseStyle.copy(
                                                            color = textSpec.color,
                                                            fontWeight = textSpec.fontWeight,
                                                        ),
                                                        maxLines = 1,
                                                        overflow = TextOverflow.Ellipsis,
                                                    )
                                                }
                                            } else {
                                                Column(
                                                    horizontalAlignment = Alignment.CenterHorizontally,
                                                    verticalArrangement = Arrangement.Center,
                                                ) {
                                                    actionIcon(textSpec.color, Modifier.size(18.dp))
                                                    Spacer(modifier = Modifier.height(4.dp))
                                                    BasicText(
                                                        text = action.label,
                                                        style = actionBaseStyle.copy(
                                                            color = textSpec.color,
                                                            fontWeight = textSpec.fontWeight,
                                                        ),
                                                        maxLines = 2,
                                                        overflow = TextOverflow.Ellipsis,
                                                    )
                                                }
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    }
                    Box(
                        modifier = Modifier
                            .width(1.dp)
                            .fillMaxHeight()
                            .background(colors.divider),
                    )
                    Box(
                        modifier = Modifier
                            .width(40.dp)
                            .fillMaxHeight()
                            .eInkClickable(
                                role = Role.Button,
                                contentDescription = "Close actions",
                                onClick = { state.dismiss() },
                            ),
                        contentAlignment = Alignment.Center,
                    ) {
                        CloseCrossGlyph(
                            color = closeGlyphColor,
                            modifier = Modifier.size(15.dp),
                        )
                    }
                }
            }
        }
    }
}
