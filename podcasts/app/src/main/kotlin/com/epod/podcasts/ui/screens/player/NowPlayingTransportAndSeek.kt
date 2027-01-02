package com.epod.podcasts.ui.screens

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.RectangleShape
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.positionChange
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.zIndex
import com.epod.eink.ui.components.CheckmarkGlyph
import com.epod.eink.ui.components.EInkButton
import com.epod.eink.ui.components.EInkButtonShape
import com.epod.eink.ui.components.EInkCollapseTitle
import com.epod.eink.ui.components.EInkDivider
import com.epod.eink.ui.components.EInkIconButton
import com.epod.eink.ui.components.EInkSeekBar
import com.epod.eink.ui.components.PlayPauseGlyph
import com.epod.eink.ui.components.eInkClickable
import com.epod.eink.ui.components.eInkDirectionalSwipe
import com.epod.eink.ui.theme.EInkTheme
import com.epod.eink.ui.theme.EInkTypography
import com.epod.podcasts.data.db.AppPreferences
import com.epod.podcasts.ui.NowPlayingTopBarMode
import com.epod.podcasts.ui.components.EInkFormatters
import kotlin.math.abs

@Composable
internal fun NowPlayingTransportRow(
    isPlaying: Boolean,
    hasEpisode: Boolean,
    metrics: NowPlayingLayoutMetrics,
    expandedOuterPadDp: Dp,
    onSkipBack15s: () -> Unit,
    onTogglePlayPause: () -> Unit,
    onSkipForward30s: () -> Unit,
) {
    if (!metrics.isCompact) {
        val skipSize = metrics.skipButtonSizeDp.dp
        val skipFontSize = metrics.skipFontSizeSp.sp
        val playSize = metrics.playButtonSizeDp.dp
        val glyphSize = metrics.playGlyphSizeDp.dp
        val spacing = metrics.transportSpacingDp.dp

        Row(
            modifier = Modifier
                .padding(horizontal = expandedOuterPadDp)
                .widthIn(max = 520.dp)
                .fillMaxWidth()
                .padding(horizontal = 8.dp),
            horizontalArrangement = Arrangement.spacedBy(spacing, Alignment.CenterHorizontally),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            CircularSkipTransportButton(
                text = "-15s",
                enabled = hasEpisode,
                onClick = onSkipBack15s,
                size = skipSize,
                fontSize = skipFontSize,
            )

            PlayPauseTransportButton(
                isPlaying = isPlaying,
                enabled = hasEpisode,
                onClick = onTogglePlayPause,
                minHeight = playSize,
                glyphSize = glyphSize,
                shape = CircleShape,
                modifier = Modifier.size(playSize),
            )

            CircularSkipTransportButton(
                text = "+30s",
                enabled = hasEpisode,
                onClick = onSkipForward30s,
                size = skipSize,
                fontSize = skipFontSize,
            )
        }
    } else {
        Row(
            modifier = Modifier
                .padding(horizontal = expandedOuterPadDp)
                .widthIn(max = 520.dp)
                .fillMaxWidth()
                .padding(horizontal = 8.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            EInkButton(
                text = "-15s",
                onClick = onSkipBack15s,
                enabled = hasEpisode,
                minHeight = 44.dp,
                contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp),
                modifier = Modifier.weight(1f),
            )

            PlayPauseTransportButton(
                isPlaying = isPlaying,
                enabled = hasEpisode,
                onClick = onTogglePlayPause,
                minHeight = 44.dp,
                glyphSize = 18.dp,
                modifier = Modifier.weight(1f),
            )

            EInkButton(
                text = "+30s",
                onClick = onSkipForward30s,
                enabled = hasEpisode,
                minHeight = 44.dp,
                contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp),
                modifier = Modifier.weight(1f),
            )
        }
    }
}

@Composable
private fun CircularSkipTransportButton(
    text: String,
    enabled: Boolean,
    onClick: () -> Unit,
    size: Dp,
    fontSize: TextUnit,
    modifier: Modifier = Modifier,
) {
    val colors = EInkTheme.colors
    val style = EInkTheme.style
    val fillColor = if (style.isTonal && enabled) colors.surfaceElevated else Color.Transparent
    val textColor = if (enabled) colors.ink else colors.inkDisabled
    val borderWidth = if (enabled) style.controlBorderWidth else 1.dp
    val borderColor = if (enabled) colors.border else colors.borderDisabled

    Box(
        modifier = modifier
            .size(size)
            .clip(CircleShape)
            .background(fillColor, CircleShape)
            .border(width = borderWidth, color = borderColor, shape = CircleShape)
            .eInkClickable(
                enabled = enabled,
                contentDescription = text,
                onClick = onClick,
            ),
        contentAlignment = Alignment.Center,
    ) {
        BasicText(
            text = text,
            style = EInkTypography.button.copy(
                color = textColor,
                fontSize = fontSize,
                lineHeight = (fontSize.value + 4f).sp,
                fontFeatureSettings = "tnum",
            ),
            maxLines = 1,
            softWrap = false,
        )
    }
}

@Composable
internal fun NowPlayingSeekRow(
    positionMs: Long,
    durationMs: Long,
    leftSlotWidthDp: Dp,
    rightSlotWidthDp: Dp,
    enabled: Boolean,
    onSeekTo: (Long) -> Unit,
    onSeekInteractionChanged: ((Boolean) -> Unit)? = null,
    horizontalPadding: Dp = 8.dp,
    modifier: Modifier = Modifier,
) {
    val colors = EInkTheme.colors
    val captionStyle = EInkTypography.caption
    val timestampBaseStyle = remember(colors.inkSecondary, captionStyle) {
        captionStyle.copy(
            color = colors.inkSecondary,
            fontSize = 12.sp,
            lineHeight = 16.sp,
            fontFeatureSettings = "tnum",
        )
    }
    val latestOnSeekInteractionChanged by rememberUpdatedState(onSeekInteractionChanged)
    val pagerLockoutModifier = if (onSeekInteractionChanged != null) {
        Modifier
            .pointerInput(enabled) {
                if (!enabled) return@pointerInput
                awaitEachGesture {
                    awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
                    latestOnSeekInteractionChanged?.invoke(true)
                    try {
                        while (true) {
                            val event = awaitPointerEvent(PointerEventPass.Initial)
                            if (event.changes.none { it.pressed }) break
                        }
                    } finally {
                        latestOnSeekInteractionChanged?.invoke(false)
                    }
                }
            }
            .pointerInput(enabled) {
                if (!enabled) return@pointerInput
                awaitEachGesture {
                    val down = awaitFirstDown(requireUnconsumed = false)
                    val pointerId = down.id
                    while (true) {
                        val event = awaitPointerEvent()
                        val change = event.changes.firstOrNull { it.id == pointerId } ?: break
                        if (!change.pressed) break
                        val delta = change.positionChange()
                        if (!change.isConsumed && abs(delta.x) > abs(delta.y)) {
                            change.consume()
                        }
                    }
                }
            }
    } else {
        Modifier
    }

    Row(
        modifier = modifier
            .fillMaxWidth()
            .then(pagerLockoutModifier)
            .padding(horizontal = horizontalPadding),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(5.dp),
    ) {
        BasicText(
            text = EInkFormatters.formatClockTime(positionMs),
            style = timestampBaseStyle.copy(textAlign = TextAlign.Start),
            maxLines = 1,
            softWrap = false,
            modifier = Modifier.width(leftSlotWidthDp),
        )
        EInkSeekBar(
            positionMs = positionMs,
            durationMs = durationMs,
            onSeekTo = onSeekTo,
            enabled = enabled,
            touchHeight = 26.dp,
            modifier = Modifier.weight(1f),
        )
        BasicText(
            text = EInkFormatters.formatRemainingClockTime(positionMs, durationMs),
            style = timestampBaseStyle.copy(textAlign = TextAlign.End),
            maxLines = 1,
            softWrap = false,
            modifier = Modifier.width(rightSlotWidthDp),
        )
    }
}

@Composable
internal fun NowPlayingTopBar(
    mode: NowPlayingTopBarMode,
    playbackSpeed: Float,
    hasEpisode: Boolean,
    horizontalPadding: Dp = 10.dp,
    onOpenQueue: () -> Unit,
    onOpenChapters: () -> Unit,
    onOpenDescription: () -> Unit,
    onSpeedButtonClicked: () -> Unit,
    onSpeedSelected: (Float) -> Unit,
    onMarkPlayedClicked: () -> Unit,
    onConfirmMarkPlayed: () -> Unit,
    onCancelMarkPlayed: () -> Unit,
    enableDiscreteSwipes: Boolean = true,
) {
    val colors = EInkTheme.colors
    val style = EInkTheme.style
    val barBackground = if (style.isTonal) colors.surface else colors.background
    val shadowTint = colors.shadowTint()
    val barShadowModifier = if (style.barShadowElevation > 0.dp) {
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
    val compactLabelStyle = EInkTypography.caption.copy(
        fontWeight = FontWeight.Bold,
        fontFeatureSettings = "tnum",
    )
    val isDefaultMode = mode == NowPlayingTopBarMode.Default
    val fontScale = LocalDensity.current.fontScale
    val safeHorizPad = (horizontalPadding.value.takeIf { it.isFinite() } ?: 10f).coerceAtLeast(0f).dp

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .then(barShadowModifier)
            .background(barBackground),
    ) {
        BoxWithConstraints(
            modifier = Modifier
                .fillMaxWidth()
                .background(barBackground)
                .then(
                    if (enableDiscreteSwipes) {
                        Modifier.eInkDirectionalSwipe(
                            verticalThreshold = 36.dp,
                            onSwipeDown = if (isDefaultMode) onOpenQueue else null,
                            onSwipeLeft = if (isDefaultMode && hasEpisode) onOpenDescription else null,
                            onSwipeRight = if (isDefaultMode && hasEpisode) onOpenChapters else null,
                        )
                    } else {
                        Modifier
                    },
                ),
        ) {
            val wrapSpeedStrip = shouldWrapSpeedStrip(
                maxWidthDp = maxWidth.value,
                fontScale = fontScale,
            )
            if (mode == NowPlayingTopBarMode.SpeedStrip && wrapSpeedStrip) {
                val presets = AppPreferences.SPEED_PRESETS
                val firstRow = presets.take(3)
                val secondRow = presets.drop(3)
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = safeHorizPad, vertical = 6.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        firstRow.forEach { preset ->
                            val isSelected = abs(preset - playbackSpeed) < 0.05f
                            EInkButton(
                                text = EInkFormatters.formatPlaybackSpeed(preset),
                                onClick = { onSpeedSelected(preset) },
                                filled = isSelected,
                                minHeight = 32.dp,
                                contentPadding = PaddingValues(horizontal = 2.dp, vertical = 4.dp),
                                textStyle = compactLabelStyle,
                                modifier = Modifier.weight(1f),
                            )
                        }
                    }
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        secondRow.forEach { preset ->
                            val isSelected = abs(preset - playbackSpeed) < 0.05f
                            EInkButton(
                                text = EInkFormatters.formatPlaybackSpeed(preset),
                                onClick = { onSpeedSelected(preset) },
                                filled = isSelected,
                                minHeight = 32.dp,
                                contentPadding = PaddingValues(horizontal = 2.dp, vertical = 4.dp),
                                textStyle = compactLabelStyle,
                                modifier = Modifier.weight(1f),
                            )
                        }
                    }
                }
            } else {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .defaultMinSize(minHeight = 46.dp)
                        .padding(horizontal = safeHorizPad, vertical = 7.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = when (mode) {
                        NowPlayingTopBarMode.Default -> Arrangement.SpaceBetween
                        NowPlayingTopBarMode.SpeedStrip -> Arrangement.spacedBy(6.dp)
                        NowPlayingTopBarMode.ConfirmMarkPlayed -> Arrangement.spacedBy(8.dp)
                    },
                ) {
                    when (mode) {
                        NowPlayingTopBarMode.Default -> {
                            EInkCollapseTitle(
                                title = "Now Playing",
                                collapseContentDescription = "Collapse Now Playing to Up Next",
                                onCollapse = onOpenQueue,
                                modifier = Modifier.weight(1f),
                            )

                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                EInkButton(
                                    text = EInkFormatters.formatPlaybackSpeed(playbackSpeed),
                                    onClick = onSpeedButtonClicked,
                                    enabled = hasEpisode,
                                    minHeight = 32.dp,
                                    contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp),
                                    contentDescription = "Playback speed ${EInkFormatters.formatPlaybackSpeed(playbackSpeed)}",
                                    textStyle = compactLabelStyle,
                                )
                                EInkIconButton(
                                    contentDescription = "Mark episode played",
                                    onClick = onMarkPlayedClicked,
                                    enabled = hasEpisode,
                                    buttonSize = 32.dp,
                                    modifier = Modifier.size(32.dp),
                                ) { fgColor ->
                                    CheckmarkGlyph(
                                        color = fgColor,
                                        modifier = Modifier.size(16.dp),
                                    )
                                }
                            }
                        }

                        NowPlayingTopBarMode.SpeedStrip -> {
                            AppPreferences.SPEED_PRESETS.forEach { preset ->
                                val isSelected = abs(preset - playbackSpeed) < 0.05f
                                EInkButton(
                                    text = EInkFormatters.formatPlaybackSpeed(preset),
                                    onClick = { onSpeedSelected(preset) },
                                    filled = isSelected,
                                    minHeight = 32.dp,
                                    contentPadding = PaddingValues(horizontal = 2.dp, vertical = 4.dp),
                                    textStyle = compactLabelStyle,
                                    modifier = Modifier.weight(1f),
                                )
                            }
                        }

                        NowPlayingTopBarMode.ConfirmMarkPlayed -> {
                            BasicText(
                                text = "Mark Played?",
                                style = EInkTypography.headerTitle.copy(color = colors.ink),
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier
                                    .weight(1f)
                                    .padding(start = 2.dp),
                            )
                            EInkButton(
                                text = "Yes",
                                onClick = onConfirmMarkPlayed,
                                filled = true,
                                minHeight = 32.dp,
                                contentPadding = PaddingValues(horizontal = 12.dp, vertical = 4.dp),
                                textStyle = compactLabelStyle,
                                modifier = Modifier.defaultMinSize(minWidth = 56.dp),
                            )
                            EInkButton(
                                text = "No",
                                onClick = onCancelMarkPlayed,
                                filled = false,
                                minHeight = 32.dp,
                                contentPadding = PaddingValues(horizontal = 12.dp, vertical = 4.dp),
                                textStyle = compactLabelStyle,
                                modifier = Modifier.defaultMinSize(minWidth = 56.dp),
                            )
                        }
                    }
                }
            }
        }
        EInkDivider(thickness = style.barDividerWidth)
    }
}

internal fun shouldWrapSpeedStrip(
    maxWidthDp: Float,
    fontScale: Float,
): Boolean {
    val safeWidth = maxWidthDp.takeIf { it.isFinite() && it > 0f } ?: 320f
    val safeScale = (fontScale.takeIf { it.isFinite() } ?: 1f).coerceAtLeast(1f)
    return safeWidth < 360f && safeScale >= 1.4f
}

@Composable
private fun PlayPauseTransportButton(
    isPlaying: Boolean,
    enabled: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    minHeight: Dp = 40.dp,
    glyphSize: Dp = 18.dp,
    shape: Shape = EInkButtonShape,
) {
    val colors = EInkTheme.colors
    val style = EInkTheme.style
    val fill = if (enabled) colors.accent else Color.Transparent
    val glyphColor = if (enabled) colors.onAccent else colors.inkDisabled
    val borderWidth = if (enabled) style.controlBorderWidth else 1.dp
    val borderColor = if (enabled) colors.accent else colors.borderDisabled
    val shadowTint = colors.shadowTint()
    val shadowModifier = if (style.isTonal && enabled) {
        Modifier.shadow(
            elevation = 3.dp,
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
            .background(fill, shape)
            .border(width = borderWidth, color = borderColor, shape = shape)
            .eInkClickable(
                enabled = enabled,
                contentDescription = if (isPlaying) "Pause" else "Play",
                onClick = onClick,
            )
            .padding(horizontal = 10.dp, vertical = 4.dp),
        contentAlignment = Alignment.Center,
    ) {
        PlayPauseGlyph(
            isPlaying = isPlaying,
            color = glyphColor,
            modifier = Modifier.size(glyphSize),
        )
    }
}
