package com.epod.podcasts.ui.screens

import android.graphics.Bitmap
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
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
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.epod.eink.ui.components.EInkDivider
import com.epod.eink.ui.components.EInkIconButton
import com.epod.eink.ui.components.PlayPauseGlyph
import com.epod.eink.ui.components.VerticalChevronGlyph
import com.epod.eink.ui.components.eInkClickable
import com.epod.eink.ui.components.eInkVerticalSwipe
import com.epod.eink.ui.theme.EInkTheme
import com.epod.eink.ui.theme.EInkTypography
import com.epod.eink.ui.theme.LocalEInkAnimationsEnabled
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
) {
    val colors = EInkTheme.colors
    val style = EInkTheme.style
    Column(
        modifier = modifier
            .fillMaxWidth()
            .background(colors.background)
            .then(
                if (enableDiscreteSwipe) {
                    Modifier.eInkVerticalSwipe(
                        threshold = 36.dp,
                        onSwipeUp = onOpenNowPlaying,
                    )
                } else {
                    Modifier
                },
            ),
    ) {
        EInkDivider(thickness = style.barDividerWidth)
        if (!expanded) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .defaultMinSize(minHeight = 46.dp)
                    .padding(horizontal = 10.dp, vertical = 7.dp),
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
        } else {
            val progressFraction = if (playbackDurationMs > 0L) {
                (playbackPositionMs.toFloat() / playbackDurationMs.toFloat()).coerceIn(0f, 1f)
            } else {
                0f
            }
            if (!style.isTonal) {
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(1.dp)
                        .background(colors.background),
                )
            }
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(2.dp)
                    .background(colors.trackUnfilled),
            ) {
                if (progressFraction > 0f) {
                    Box(
                        modifier = Modifier
                            .fillMaxWidth(fraction = progressFraction)
                            .fillMaxHeight()
                            .background(colors.accent),
                    )
                }
            }

            val artworkImageBitmap = remember(artworkBitmap) { artworkBitmap?.asImageBitmap() }
            val artworkShape = RoundedCornerShape(6.dp)

            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .defaultMinSize(minHeight = 72.dp)
                    .padding(horizontal = maxOf(14.dp, horizontalPadding), vertical = 10.dp),
                contentAlignment = Alignment.Center,
            ) {
                Row(
                    modifier = Modifier
                        .widthIn(max = 680.dp)
                        .fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    Row(
                        modifier = Modifier
                            .weight(1f)
                            .eInkClickable(
                                contentDescription = "Expand Now Playing",
                                onClick = onOpenNowPlaying,
                            ),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        if (artworkImageBitmap != null) {
                            Image(
                                bitmap = artworkImageBitmap,
                                contentDescription = null,
                                contentScale = ContentScale.Crop,
                                modifier = Modifier
                                    .size(50.dp)
                                    .clip(artworkShape)
                                    .border(1.dp, colors.border, artworkShape),
                            )
                        } else {
                            Box(
                                modifier = Modifier
                                    .size(50.dp)
                                    .clip(artworkShape)
                                    .background(colors.surfaceSubtle, artworkShape)
                                    .border(1.dp, colors.border, artworkShape),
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
                            verticalArrangement = Arrangement.spacedBy(2.dp),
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

                    EInkIconButton(
                        contentDescription = if (isPlaying) "Pause" else "Play",
                        onClick = onTogglePlayPause,
                        filled = true,
                        buttonSize = 44.dp,
                        modifier = Modifier.size(44.dp),
                    ) { fgColor ->
                        PlayPauseGlyph(
                            isPlaying = isPlaying,
                            color = fgColor,
                            modifier = Modifier.size(18.dp),
                        )
                    }
                }
            }
        }
    }
}
