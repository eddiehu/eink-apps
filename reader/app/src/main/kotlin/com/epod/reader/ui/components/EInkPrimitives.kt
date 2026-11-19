package com.epod.reader.ui.components

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.gestures.detectVerticalDragGestures
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.epod.reader.ui.theme.EInkTheme
import com.epod.reader.ui.theme.EInkTypography

/**
 * Shared 8.dp rounded corner shape for interactive buttons, toggles, and input boxes,
 * contrasting against sharp 0.dp structural dividers and framed 2:3 book covers.
 */
val EInkButtonShape = RoundedCornerShape(8.dp)

@Composable
fun Modifier.eInkClickable(
    enabled: Boolean = true,
    role: Role? = Role.Button,
    contentDescription: String? = null,
    onClick: () -> Unit,
): Modifier {
    val interactionSource = remember { MutableInteractionSource() }
    val semanticModifier = if (contentDescription != null) {
        this.semantics { this.contentDescription = contentDescription }
    } else {
        this
    }
    return semanticModifier.clickable(
        interactionSource = interactionSource,
        indication = null,
        enabled = enabled,
        role = role,
        onClick = onClick,
    )
}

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
            .background(colors.ink),
    )
}

@Composable
fun EInkButton(
    text: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    filled: Boolean = false,
    enabled: Boolean = true,
    minHeight: Dp = 48.dp,
    borderWidth: Dp = 2.dp,
    shape: Shape = EInkButtonShape,
    contentPadding: PaddingValues = PaddingValues(horizontal = 10.dp, vertical = 8.dp),
    contentDescription: String? = null,
    textStyle: TextStyle = EInkTypography.button,
    leadingIcon: (@Composable (Color) -> Unit)? = null,
    trailingIcon: (@Composable (Color) -> Unit)? = null,
) {
    val colors = EInkTheme.colors
    val bgColor = when {
        !enabled -> colors.background
        filled -> colors.ink
        else -> colors.background
    }
    val fgColor = when {
        !enabled -> colors.ink
        filled -> colors.background
        else -> colors.ink
    }
    val effectiveBorderWidth = if (enabled) borderWidth else 1.dp

    Box(
        modifier = modifier
            .defaultMinSize(minHeight = minHeight)
            .clip(shape)
            .background(bgColor, shape)
            .border(width = effectiveBorderWidth, color = colors.ink, shape = shape)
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
                style = textStyle.copy(color = fgColor),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        } else {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                leadingIcon?.invoke(fgColor)
                BasicText(
                    text = text,
                    style = textStyle.copy(color = fgColor),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                trailingIcon?.invoke(fgColor)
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
    borderWidth: Dp = 2.dp,
    shape: Shape = EInkButtonShape,
    icon: @Composable (Color) -> Unit,
) {
    val colors = EInkTheme.colors
    val bgColor = when {
        !enabled -> colors.background
        filled -> colors.ink
        else -> colors.background
    }
    val fgColor = when {
        !enabled -> colors.ink
        filled -> colors.background
        else -> colors.ink
    }
    val effectiveBorderWidth = if (enabled) borderWidth else 1.dp

    Box(
        modifier = modifier
            .defaultMinSize(minWidth = buttonSize, minHeight = buttonSize)
            .clip(shape)
            .background(bgColor, shape)
            .border(width = effectiveBorderWidth, color = colors.ink, shape = shape)
            .eInkClickable(
                enabled = enabled,
                contentDescription = contentDescription,
                onClick = onClick,
            ),
        contentAlignment = Alignment.Center,
    ) {
        icon(fgColor)
    }
}

@Composable
fun EInkBackButton(
    label: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    textStyle: TextStyle = EInkTypography.headerTitle,
    contentDescription: String = "Back to $label",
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
    leftContent: @Composable RowScope.() -> Unit,
    rightContent: @Composable RowScope.() -> Unit,
) {
    val colors = EInkTheme.colors
    Row(
        modifier = modifier
            .fillMaxWidth()
            .defaultMinSize(minHeight = 46.dp)
            .background(colors.background)
            .padding(horizontal = 10.dp, vertical = 7.dp),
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
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            content = rightContent,
        )
    }
    EInkDivider(thickness = 2.dp)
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
    textStyle: TextStyle = EInkTypography.button,
    shape: Shape = EInkButtonShape,
) {
    val colors = EInkTheme.colors
    Row(
        modifier = modifier
            .height(IntrinsicSize.Min)
            .clip(shape)
            .border(width = 2.dp, color = colors.ink, shape = shape),
    ) {
        options.forEachIndexed { index, label ->
            if (index > 0) {
                Box(
                    modifier = Modifier
                        .width(1.5.dp)
                        .fillMaxHeight()
                        .background(colors.ink),
                )
            }
            val isSelected = index == selectedIndex
            val widthModifier = if (useEqualWeights) Modifier.weight(1f) else Modifier
            Box(
                modifier = widthModifier
                    .defaultMinSize(minHeight = minHeight)
                    .background(if (isSelected) colors.ink else colors.background)
                    .semantics { selected = isSelected }
                    .eInkClickable(role = Role.Tab) { onSelect(index) }
                    .padding(horizontal = horizontalPadding, vertical = 4.dp),
                contentAlignment = Alignment.Center,
            ) {
                BasicText(
                    text = label,
                    style = textStyle.copy(
                        color = if (isSelected) colors.background else colors.ink,
                    ),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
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

    Box(
        modifier = modifier
            .fillMaxWidth()
            .defaultMinSize(minHeight = 46.dp)
            .background(colors.background)
            .padding(horizontal = 10.dp, vertical = 7.dp),
    ) {
        if (hasPrev) {
            EInkButton(
                text = "Prev",
                onClick = onPrev,
                minHeight = 32.dp,
                borderWidth = 2.dp,
                contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp),
                textStyle = EInkTypography.caption,
                leadingIcon = { fg -> ChevronGlyph(color = fg, directionLeft = true, modifier = Modifier.size(12.dp)) },
                modifier = Modifier.align(Alignment.CenterStart),
            )
        }
        BasicText(
            text = "${safePage + 1} / $safeTotal",
            style = EInkTypography.button.copy(color = colors.ink),
            maxLines = 1,
            modifier = Modifier.align(Alignment.Center),
        )
        if (hasNext) {
            EInkButton(
                text = "Next",
                onClick = onNext,
                minHeight = 32.dp,
                borderWidth = 2.dp,
                contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp),
                textStyle = EInkTypography.caption,
                trailingIcon = { fg -> ChevronGlyph(color = fg, directionLeft = false, modifier = Modifier.size(12.dp)) },
                modifier = Modifier.align(Alignment.CenterEnd),
            )
        }
    }
}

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

@Composable
fun <P> EInkPagedContainer(
    currentPage: Int,
    onPageChange: (Int) -> Unit,
    paginate: @Composable (availableWidth: Dp, availableHeight: Dp) -> List<P>,
    modifier: Modifier = Modifier,
    showPagerBar: Boolean = true,
    swipeFlipsPages: Boolean = true,
    pagerReserveHeight: Dp = EInkFormatters.PAGER_BAR_RESERVE_DP.dp,
    onTotalPagesChanged: ((Int) -> Unit)? = null,
    onSwipePastStart: (() -> Unit)? = null,
    onSwipePastEnd: (() -> Unit)? = null,
    pageContent: @Composable (page: P, pageIndex: Int, totalPages: Int) -> Unit,
) {
    BoxWithConstraints(modifier = modifier) {
        val fullPages = paginate(maxWidth, maxHeight)
        val pages = if (showPagerBar && fullPages.size > 1) {
            val availableContentHeight = (maxHeight - pagerReserveHeight).coerceAtLeast(80.dp)
            paginate(maxWidth, availableContentHeight)
        } else {
            fullPages
        }
        val totalPages = pages.size.coerceAtLeast(1)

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
                    val pageData = pages.getOrNull(clampedPage)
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
                    val pageData = pages.getOrNull(clampedPage)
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
