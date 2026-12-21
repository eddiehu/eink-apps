package com.epod.podcasts.ui.screens

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.epod.eink.ui.components.eInkClickable
import com.epod.eink.ui.theme.EInkTheme
import com.epod.eink.ui.theme.EInkTypography

@Composable
internal fun PlayerSheetPagerPill(
    selectedPage: Int,
    hasEpisode: Boolean,
    onSelectChapters: () -> Unit,
    onSelectPlayer: () -> Unit,
    onSelectDetails: () -> Unit,
    modifier: Modifier = Modifier,
    activePositionProvider: (() -> Float)? = null,
    topPaddingDp: Dp = 6.dp,
    bottomPaddingDp: Dp = 14.dp,
) {
    val colors = EInkTheme.colors
    val style = EInkTheme.style
    val pillShape = RoundedCornerShape(50)
    val pillBackground = if (style.isTonal) colors.surfaceElevated else colors.background
    val pillBorder = if (style.isTonal) colors.border.copy(alpha = 0.65f) else colors.border
    val shadowTint = colors.shadowTint()
    val pillShadowModifier = if (style.overlayShadowElevation > 0.dp) {
        Modifier.shadow(
            elevation = style.overlayShadowElevation,
            shape = pillShape,
            clip = false,
            ambientColor = shadowTint,
            spotColor = shadowTint,
        )
    } else {
        Modifier
    }

    Box(
        modifier = modifier
            .fillMaxWidth()
            .padding(top = topPaddingDp, bottom = bottomPaddingDp),
        contentAlignment = Alignment.Center,
    ) {
        Box(
            modifier = Modifier
                .widthIn(min = 248.dp, max = 276.dp)
                .height(38.dp)
                .then(pillShadowModifier)
                .clip(pillShape)
                .background(pillBackground, pillShape)
                .border(1.dp, pillBorder, pillShape)
                .drawBehind {
                    val trackPadPx = 4.dp.toPx()
                    val innerWidth = (size.width - 2f * trackPadPx).coerceAtLeast(0f)
                    val segmentWidth = innerWidth / 3f
                    val capsuleHeight = (size.height - 2f * trackPadPx).coerceAtLeast(0f)
                    if (segmentWidth > 0f && capsuleHeight > 0f) {
                        val fallbackPos = selectedPage.toFloat().takeIf { it.isFinite() }?.coerceIn(0f, 2f) ?: 1f
                        val activePos = activePositionProvider?.invoke()
                            ?.takeIf { it.isFinite() }
                            ?.coerceIn(0f, 2f)
                            ?: fallbackPos
                        val visualPos = if (layoutDirection == LayoutDirection.Rtl) 2f - activePos else activePos
                        val capsuleLeft = trackPadPx + visualPos * segmentWidth
                        val cornerRadius = CornerRadius(capsuleHeight / 2f, capsuleHeight / 2f)
                        if (style.isTonal) {
                            drawRoundRect(
                                color = colors.accent.copy(alpha = 0.20f),
                                topLeft = Offset(capsuleLeft, trackPadPx),
                                size = Size(segmentWidth, capsuleHeight),
                                cornerRadius = cornerRadius,
                            )
                            val strokeWidthPx = 1.dp.toPx()
                            val halfStroke = strokeWidthPx / 2f
                            drawRoundRect(
                                color = colors.accent.copy(alpha = 0.40f),
                                topLeft = Offset(capsuleLeft + halfStroke, trackPadPx + halfStroke),
                                size = Size(
                                    (segmentWidth - strokeWidthPx).coerceAtLeast(0f),
                                    (capsuleHeight - strokeWidthPx).coerceAtLeast(0f),
                                ),
                                cornerRadius = CornerRadius(
                                    (capsuleHeight / 2f - halfStroke).coerceAtLeast(0f),
                                    (capsuleHeight / 2f - halfStroke).coerceAtLeast(0f),
                                ),
                                style = Stroke(width = strokeWidthPx),
                            )
                        } else {
                            drawRoundRect(
                                color = colors.ink,
                                topLeft = Offset(capsuleLeft, trackPadPx),
                                size = Size(segmentWidth, capsuleHeight),
                                cornerRadius = cornerRadius,
                            )
                        }
                    }
                },
        ) {
            Row(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(horizontal = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                PagerPillSegment(
                    label = "Chapters",
                    isSelected = selectedPage == PLAYER_PAGE_CHAPTERS,
                    enabled = hasEpisode,
                    contentDescription = "Open Chapters",
                    onClick = onSelectChapters,
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxHeight(),
                )
                PagerPillSegment(
                    label = "Player",
                    isSelected = selectedPage == PLAYER_PAGE_NOW_PLAYING,
                    enabled = true,
                    contentDescription = "Open Player",
                    onClick = onSelectPlayer,
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxHeight(),
                )
                PagerPillSegment(
                    label = "Details",
                    isSelected = selectedPage == PLAYER_PAGE_DESCRIPTION,
                    enabled = hasEpisode,
                    contentDescription = "Open Details",
                    onClick = onSelectDetails,
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxHeight(),
                )
            }
        }
    }
}

@Composable
private fun PagerPillSegment(
    label: String,
    isSelected: Boolean,
    enabled: Boolean,
    contentDescription: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = EInkTheme.colors
    val style = EInkTheme.style
    val textColor = when {
        !enabled -> colors.inkDisabled
        isSelected && style.isTonal -> colors.ink
        isSelected -> colors.background
        style.isTonal -> colors.inkSecondary
        else -> colors.ink
    }
    val fontWeight = if (isSelected) FontWeight.SemiBold else FontWeight.Medium
    val textStyle = EInkTypography.caption.copy(
        color = textColor,
        fontSize = 12.sp,
        lineHeight = 16.sp,
        fontWeight = fontWeight,
    )

    Box(
        modifier = modifier
            .eInkClickable(
                enabled = enabled,
                contentDescription = contentDescription,
                onClick = onClick,
            )
            .padding(horizontal = 4.dp),
        contentAlignment = Alignment.Center,
    ) {
        BasicText(
            text = label,
            style = textStyle,
            maxLines = 1,
            softWrap = false,
            overflow = TextOverflow.Ellipsis,
        )
    }
}
