package com.epod.podcasts.ui.screens

import android.graphics.Bitmap
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.epod.eink.ui.components.EInkButtonShape
import com.epod.eink.ui.components.EInkDivider
import com.epod.eink.ui.components.EInkIconButton
import com.epod.eink.ui.components.PlayPauseGlyph
import com.epod.eink.ui.components.VerticalChevronGlyph
import com.epod.eink.ui.components.eInkClickable
import com.epod.eink.ui.components.eInkTopEdgeHighlight
import com.epod.eink.ui.components.eInkVerticalSwipe
import com.epod.eink.ui.theme.EInkTheme
import com.epod.eink.ui.theme.EInkTypography
import com.epod.eink.ui.theme.LocalEInkAnimationsEnabled
import com.epod.podcasts.ui.components.ArtworkTintExtractor
import com.epod.podcasts.ui.components.EInkFormatters

@Composable
internal fun PinnedNowPlayingBar(
    episodeTitle: String,
    podcastTitle: String,
    artworkBitmap: Bitmap?,
    playbackPositionMs: Long,
    playbackDurationMs: Long,
    isPlaying: Boolean,
    expanded: Boolean,
    horizontalPadding: Dp = 12.dp,
    onOpenNowPlaying: () -> Unit,
    onTogglePlayPause: () -> Unit,
    modifier: Modifier = Modifier,
    enableDiscreteSwipe: Boolean = !LocalEInkAnimationsEnabled.current,
    compactPillSideBySide: Boolean = false,
) {
    val colors = EInkTheme.colors
    val style = EInkTheme.style
    val isFloatingPill = style.isTonal
    val progressFraction = if (playbackDurationMs > 0L) {
        (playbackPositionMs.toFloat() / playbackDurationMs.toFloat()).coerceIn(0f, 1f)
    } else {
        0f
    }
    val discreteSwipeModifier = if (enableDiscreteSwipe) {
        Modifier.eInkVerticalSwipe(
            threshold = 36.dp,
            onSwipeUp = onOpenNowPlaying,
        )
    } else {
        Modifier
    }

    if (isFloatingPill) {
        val pillShape = RoundedCornerShape(if (compactPillSideBySide) 28.dp else 12.dp)
        val outerPadding = if (compactPillSideBySide) {
            PaddingValues(0.dp)
        } else {
            PaddingValues(horizontal = maxOf(10.dp, horizontalPadding - 2.dp), vertical = 6.dp)
        }
        val pillColors = remember(artworkBitmap, colors) {
            ArtworkTintExtractor.resolveFloatingPillColors(
                artworkBitmap = artworkBitmap,
                colors = colors,
            )
        }
        val shadowTint = colors.shadowTint()
        val pillElevation = if (compactPillSideBySide) style.overlayShadowElevation else style.barShadowElevation
        val pillShadowModifier = if (pillElevation > 0.dp) {
            Modifier.shadow(
                elevation = pillElevation,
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
                .padding(outerPadding)
                .then(discreteSwipeModifier),
            contentAlignment = Alignment.Center,
        ) {
            val hasTrack = expanded || playbackDurationMs > 0L
            Column(
                modifier = Modifier
                    .then(if (compactPillSideBySide) Modifier else Modifier.widthIn(max = 680.dp))
                    .fillMaxWidth()
                    .then(if (compactPillSideBySide) Modifier.defaultMinSize(minHeight = 56.dp) else Modifier)
                    .then(pillShadowModifier)
                    .clip(pillShape)
                    .background(pillColors.surface, pillShape)
                    .eInkTopEdgeHighlight(
                        color = colors.edgeHighlight,
                        enabled = true,
                        topInset = 0.5.dp,
                    )
                    .border(0.5.dp, pillColors.border, pillShape),
            ) {
                if (!expanded) {
                    CompactNowPlayingRow(
                        episodeTitle = episodeTitle,
                        isPlaying = isPlaying,
                        minHeight = if (compactPillSideBySide) {
                            if (hasTrack) 54.dp else 56.dp
                        } else {
                            44.dp
                        },
                        verticalPadding = 6.dp,
                        playButtonBg = pillColors.playButtonBackground,
                        playButtonFg = pillColors.playButtonForeground,
                        onOpenNowPlaying = onOpenNowPlaying,
                        onTogglePlayPause = onTogglePlayPause,
                    )
                } else {
                    ExpandedNowPlayingRow(
                        episodeTitle = episodeTitle,
                        podcastTitle = podcastTitle,
                        artworkBitmap = artworkBitmap,
                        isPlaying = isPlaying,
                        horizontalPadding = if (compactPillSideBySide) 14.dp else 10.dp,
                        minHeight = if (compactPillSideBySide) 54.dp else 56.dp,
                        verticalPadding = if (compactPillSideBySide) 7.dp else 8.dp,
                        playButtonBg = pillColors.playButtonBackground,
                        playButtonFg = pillColors.playButtonForeground,
                        onOpenNowPlaying = onOpenNowPlaying,
                        onTogglePlayPause = onTogglePlayPause,
                    )
                }

                if (hasTrack) {
                    NowPlayingProgressTrack(
                        progressFraction = progressFraction,
                        trackColor = pillColors.progressTrack,
                        fillColor = pillColors.progressFill,
                    )
                }
            }
        }
        return
    }

    Column(
        modifier = modifier
            .fillMaxWidth()
            .background(colors.background)
            .then(discreteSwipeModifier),
    ) {
        EInkDivider(thickness = style.barDividerWidth)
        if (!expanded) {
            CompactNowPlayingRow(
                episodeTitle = episodeTitle,
                isPlaying = isPlaying,
                minHeight = 46.dp,
                verticalPadding = 7.dp,
                onOpenNowPlaying = onOpenNowPlaying,
                onTogglePlayPause = onTogglePlayPause,
            )
        } else {
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(1.dp)
                    .background(colors.background),
            )
            NowPlayingProgressTrack(progressFraction = progressFraction)

            Box(
                modifier = Modifier.fillMaxWidth(),
                contentAlignment = Alignment.Center,
            ) {
                ExpandedNowPlayingRow(
                    episodeTitle = episodeTitle,
                    podcastTitle = podcastTitle,
                    artworkBitmap = artworkBitmap,
                    isPlaying = isPlaying,
                    horizontalPadding = maxOf(14.dp, horizontalPadding),
                    onOpenNowPlaying = onOpenNowPlaying,
                    onTogglePlayPause = onTogglePlayPause,
                    modifier = Modifier.widthIn(max = 680.dp),
                )
            }
        }
    }
}

@Composable
private fun CompactNowPlayingRow(
    episodeTitle: String,
    isPlaying: Boolean,
    minHeight: Dp,
    verticalPadding: Dp,
    onOpenNowPlaying: () -> Unit,
    onTogglePlayPause: () -> Unit,
    playButtonBg: Color? = null,
    playButtonFg: Color? = null,
) {
    val colors = EInkTheme.colors
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .defaultMinSize(minHeight = minHeight)
            .padding(horizontal = 10.dp, vertical = verticalPadding),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Row(
            modifier = Modifier
                .weight(1f)
                .defaultMinSize(minHeight = 32.dp)
                .eInkClickable(
                    contentDescription = "Expand Now Playing",
                    onClick = onOpenNowPlaying,
                )
                .padding(start = 2.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            VerticalChevronGlyph(
                color = colors.ink,
                directionDown = false,
                modifier = Modifier.size(16.dp),
            )
            BasicText(
                text = "Now: $episodeTitle",
                style = EInkTypography.rowTitle.copy(color = colors.ink),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }

        if (playButtonBg != null && playButtonFg != null) {
            Box(
                modifier = Modifier
                    .size(width = 36.dp, height = 32.dp)
                    .clip(EInkButtonShape)
                    .background(playButtonBg, EInkButtonShape)
                    .eInkClickable(
                        contentDescription = if (isPlaying) "Pause" else "Play",
                        onClick = onTogglePlayPause,
                    ),
                contentAlignment = Alignment.Center,
            ) {
                PlayPauseGlyph(
                    isPlaying = isPlaying,
                    color = playButtonFg,
                    modifier = Modifier.size(15.dp),
                )
            }
        } else {
            EInkIconButton(
                contentDescription = if (isPlaying) "Pause" else "Play",
                onClick = onTogglePlayPause,
                filled = true,
                buttonSize = 32.dp,
                modifier = Modifier.size(width = 36.dp, height = 32.dp),
            ) { fgColor ->
                PlayPauseGlyph(
                    isPlaying = isPlaying,
                    color = fgColor,
                    modifier = Modifier.size(15.dp),
                )
            }
        }
    }
}

@Composable
private fun ExpandedNowPlayingRow(
    episodeTitle: String,
    podcastTitle: String,
    artworkBitmap: Bitmap?,
    isPlaying: Boolean,
    horizontalPadding: Dp,
    onOpenNowPlaying: () -> Unit,
    onTogglePlayPause: () -> Unit,
    modifier: Modifier = Modifier,
    minHeight: Dp = 56.dp,
    verticalPadding: Dp = 8.dp,
    playButtonBg: Color? = null,
    playButtonFg: Color? = null,
) {
    val colors = EInkTheme.colors
    val style = EInkTheme.style
    val artworkImageBitmap = remember(artworkBitmap) { artworkBitmap?.asImageBitmap() }
    val artworkShape = RoundedCornerShape(6.dp)
    val artworkBorderWidth = if (style.isTonal) 0.5.dp else 1.dp
    val artworkBorderColor = if (style.isTonal) colors.divider else colors.border

    Row(
        modifier = modifier
            .fillMaxWidth()
            .defaultMinSize(minHeight = minHeight)
            .padding(horizontal = horizontalPadding, vertical = verticalPadding),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Row(
            modifier = Modifier
                .weight(1f)
                .eInkClickable(
                    contentDescription = "Expand Now Playing",
                    onClick = onOpenNowPlaying,
                ),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            if (artworkImageBitmap != null) {
                Image(
                    bitmap = artworkImageBitmap,
                    contentDescription = null,
                    contentScale = ContentScale.Crop,
                    modifier = Modifier
                        .size(40.dp)
                        .clip(artworkShape)
                        .border(artworkBorderWidth, artworkBorderColor, artworkShape),
                )
            } else {
                Box(
                    modifier = Modifier
                        .size(40.dp)
                        .clip(artworkShape)
                        .background(colors.surfaceSubtle, artworkShape)
                        .border(artworkBorderWidth, artworkBorderColor, artworkShape),
                    contentAlignment = Alignment.Center,
                ) {
                    BasicText(
                        text = EInkFormatters.podcastMonogram(podcastTitle),
                        style = EInkTypography.caption.copy(
                            color = colors.ink,
                            fontWeight = FontWeight.Bold,
                        ),
                        maxLines = 1,
                    )
                }
            }

            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(1.dp),
            ) {
                BasicText(
                    text = episodeTitle.ifBlank { "Now Playing" },
                    style = EInkTypography.rowTitle.copy(color = colors.ink),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                BasicText(
                    text = podcastTitle.ifBlank { "Now Playing" },
                    style = EInkTypography.caption.copy(color = colors.inkSecondary),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }

        if (playButtonBg != null && playButtonFg != null) {
            Box(
                modifier = Modifier
                    .size(38.dp)
                    .clip(EInkButtonShape)
                    .background(playButtonBg, EInkButtonShape)
                    .eInkClickable(
                        contentDescription = if (isPlaying) "Pause" else "Play",
                        onClick = onTogglePlayPause,
                    ),
                contentAlignment = Alignment.Center,
            ) {
                PlayPauseGlyph(
                    isPlaying = isPlaying,
                    color = playButtonFg,
                    modifier = Modifier.size(16.dp),
                )
            }
        } else {
            EInkIconButton(
                contentDescription = if (isPlaying) "Pause" else "Play",
                onClick = onTogglePlayPause,
                filled = true,
                buttonSize = 38.dp,
                modifier = Modifier.size(38.dp),
            ) { fgColor ->
                PlayPauseGlyph(
                    isPlaying = isPlaying,
                    color = fgColor,
                    modifier = Modifier.size(16.dp),
                )
            }
        }
    }
}

@Composable
private fun NowPlayingProgressTrack(
    progressFraction: Float,
    trackColor: Color = EInkTheme.colors.trackUnfilled,
    fillColor: Color = EInkTheme.colors.accent,
) {
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .height(2.dp)
            .background(trackColor),
    ) {
        if (progressFraction > 0f) {
            Box(
                modifier = Modifier
                    .fillMaxWidth(fraction = progressFraction)
                    .fillMaxHeight()
                    .background(fillColor),
            )
        }
    }
}
