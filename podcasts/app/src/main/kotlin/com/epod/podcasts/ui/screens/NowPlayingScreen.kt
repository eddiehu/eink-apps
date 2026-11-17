package com.epod.podcasts.ui.screens

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.Bitmap
import android.os.PowerManager
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.epod.podcasts.data.AppPreferences
import com.epod.podcasts.data.QueuedEpisodeEntity
import com.epod.podcasts.data.SyncStatus
import com.epod.podcasts.playback.PlaybackState
import com.epod.podcasts.ui.NowPlayingBottomBarMode
import com.epod.podcasts.ui.components.EInkButton
import com.epod.podcasts.ui.components.EInkDivider
import com.epod.podcasts.ui.components.EInkFormatters
import com.epod.podcasts.ui.components.EInkSeekBar
import com.epod.podcasts.ui.components.EInkTopBar
import com.epod.podcasts.ui.components.eInkClickable
import com.epod.podcasts.ui.theme.EInkTheme
import com.epod.podcasts.ui.theme.EInkTypography
import kotlin.math.abs
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive

@Composable
fun NowPlayingScreen(
    playbackState: PlaybackState,
    nowPlayingEpisode: QueuedEpisodeEntity?,
    playbackSpeed: Float,
    syncStatus: SyncStatus,
    bottomBarMode: NowPlayingBottomBarMode,
    artworkBitmap: Bitmap?,
    onOpenQueue: () -> Unit,
    onSyncNow: () -> Unit,
    onTogglePlayPause: () -> Unit,
    onSkipBack15s: () -> Unit,
    onSkipForward30s: () -> Unit,
    onSeekTo: (Long) -> Unit,
    onRefreshPosition: () -> Unit,
    onSpeedButtonClicked: () -> Unit,
    onSpeedSelected: (Float) -> Unit,
    onNotesClicked: () -> Unit,
    onMarkPlayedClicked: () -> Unit,
    onConfirmMarkPlayed: () -> Unit,
    onCancelMarkPlayed: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = EInkTheme.colors
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current

    var isResumed by remember {
        mutableStateOf(lifecycleOwner.lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED))
    }
    var isScreenInteractive by remember {
        mutableStateOf(queryPowerInteractive(context))
    }

    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_RESUME -> isResumed = true
                Lifecycle.Event.ON_PAUSE -> isResumed = false
                else -> Unit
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
                    Intent.ACTION_SCREEN_ON -> true
                    else -> queryPowerInteractive(context)
                }
            }
        }
        val filter = IntentFilter().apply {
            addAction(Intent.ACTION_SCREEN_ON)
            addAction(Intent.ACTION_SCREEN_OFF)
        }
        runCatching { context.registerReceiver(receiver, filter) }
        onDispose { runCatching { context.unregisterReceiver(receiver) } }
    }

    // 15-second awake-only progress ticker (0 Hz when paused or screen is off)
    LaunchedEffect(playbackState.isPlaying, isResumed, isScreenInteractive, playbackState.episodeUuid) {
        if (isResumed && isScreenInteractive) {
            onRefreshPosition()
        }
        while (isActive && playbackState.isPlaying && isResumed && isScreenInteractive) {
            delay(POSITION_POLL_INTERVAL_MS)
            onRefreshPosition()
        }
    }

    val episodeTitle = playbackState.episodeTitle
        .ifBlank { nowPlayingEpisode?.title.orEmpty() }
        .ifBlank { "No Episode Selected" }
    val podcastTitle = playbackState.podcastTitle
        .ifBlank { nowPlayingEpisode?.podcastTitle.orEmpty() }
        .ifBlank { "UP NEXT" }
    val durationMs = playbackState.durationMs.takeIf { it > 0L }
        ?: ((nowPlayingEpisode?.durationSec ?: 0L) * 1000L)
    val positionMs = playbackState.positionMs.coerceAtLeast(0L)
    val hasEpisode = (playbackState.episodeUuid ?: nowPlayingEpisode?.uuid) != null
    val imageBitmap = remember(artworkBitmap) { artworkBitmap?.asImageBitmap() }

    Column(
        modifier = modifier
            .fillMaxSize()
            .background(colors.background),
    ) {
        EInkTopBar(
            leftContent = {
                Box(
                    modifier = Modifier
                        .defaultMinSize(minHeight = 48.dp)
                        .eInkClickable(onClick = onOpenQueue)
                        .padding(end = 12.dp),
                    contentAlignment = Alignment.CenterStart,
                ) {
                    BasicText(
                        text = "← Queue",
                        style = EInkTypography.headerTitle.copy(color = colors.ink),
                        maxLines = 1,
                    )
                }
            },
            rightContent = {
                Box(
                    modifier = Modifier
                        .defaultMinSize(minHeight = 48.dp)
                        .eInkClickable(onClick = onSyncNow)
                        .padding(start = 12.dp),
                    contentAlignment = Alignment.CenterEnd,
                ) {
                    BasicText(
                        text = EInkFormatters.formatSyncLabel(syncStatus),
                        style = EInkTypography.caption.copy(color = colors.ink),
                        maxLines = 1,
                    )
                }
            },
        )

        // Main non-scrolling artwork + metadata + seek bar body
        Column(
            modifier = Modifier
                .weight(1f)
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 8.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            // Flexible 1:1 artwork slot that expands cleanly on large screens and never overflows 480×800
            BoxWithConstraints(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth()
                    .padding(vertical = 4.dp),
                contentAlignment = Alignment.Center,
            ) {
                val maxSquare = minOf(maxWidth, maxHeight)
                val targetSide = maxSquare.coerceAtMost(380.dp)
                    .coerceAtLeast(minOf(140.dp, maxSquare))

                Box(
                    modifier = Modifier
                        .size(targetSide)
                        .aspectRatio(1f)
                        .background(colors.background)
                        .border(width = 2.dp, color = colors.ink),
                    contentAlignment = Alignment.Center,
                ) {
                    if (imageBitmap != null) {
                        // Monochrome Carta 1300 bitmap is NEVER color-inverted in Night Mode
                        Image(
                            bitmap = imageBitmap,
                            contentDescription = podcastTitle,
                            contentScale = ContentScale.Crop,
                            modifier = Modifier.fillMaxSize(),
                        )
                    } else {
                        BasicText(
                            text = EInkFormatters.podcastMonogram(podcastTitle),
                            style = EInkTypography.heroTitle.copy(color = colors.ink),
                            maxLines = 1,
                        )
                    }
                }
            }

            Spacer(modifier = Modifier.height(6.dp))

            BasicText(
                text = podcastTitle.uppercase(),
                style = EInkTypography.podcastLabel.copy(
                    color = colors.ink,
                    textAlign = TextAlign.Center,
                ),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.fillMaxWidth(),
            )

            Spacer(modifier = Modifier.height(4.dp))

            BasicText(
                text = episodeTitle,
                style = EInkTypography.episodeTitle.copy(
                    color = colors.ink,
                    textAlign = TextAlign.Center,
                ),
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.fillMaxWidth(),
            )

            val statusNote = when {
                !playbackState.errorMessage.isNullOrBlank() -> playbackState.errorMessage
                playbackState.isBuffering -> "Buffering…"
                else -> null
            }
            if (statusNote != null) {
                Spacer(modifier = Modifier.height(2.dp))
                BasicText(
                    text = statusNote,
                    style = EInkTypography.caption.copy(
                        color = colors.ink,
                        textAlign = TextAlign.Center,
                    ),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.fillMaxWidth(),
                )
            }

            Spacer(modifier = Modifier.height(4.dp))

            EInkSeekBar(
                positionMs = positionMs,
                durationMs = durationMs,
                onSeekTo = onSeekTo,
                enabled = hasEpisode && durationMs > 0L,
            )

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                BasicText(
                    text = EInkFormatters.formatClockTime(positionMs),
                    style = EInkTypography.caption.copy(color = colors.ink),
                    maxLines = 1,
                )
                BasicText(
                    text = EInkFormatters.formatRemainingClockTime(positionMs, durationMs),
                    style = EInkTypography.caption.copy(color = colors.ink),
                    maxLines = 1,
                )
            }
        }

        EInkDivider(thickness = 1.dp)

        // Primary Transport Row
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 8.dp),
            horizontalArrangement = Arrangement.spacedBy(10.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            EInkButton(
                text = "-15s",
                onClick = onSkipBack15s,
                enabled = hasEpisode,
                minHeight = 52.dp,
                modifier = Modifier.weight(1f),
            )

            PlayPauseTransportButton(
                isPlaying = playbackState.isPlaying,
                enabled = hasEpisode,
                onClick = onTogglePlayPause,
                modifier = Modifier.weight(1.3f),
            )

            EInkButton(
                text = "+30s",
                onClick = onSkipForward30s,
                enabled = hasEpisode,
                minHeight = 52.dp,
                modifier = Modifier.weight(1f),
            )
        }

        EInkDivider(thickness = 1.dp)

        // 3-State In-Place Bottom Bar
        NowPlayingBottomBar(
            mode = bottomBarMode,
            playbackSpeed = playbackSpeed,
            hasEpisode = hasEpisode,
            onSpeedButtonClicked = onSpeedButtonClicked,
            onSpeedSelected = onSpeedSelected,
            onNotesClicked = onNotesClicked,
            onMarkPlayedClicked = onMarkPlayedClicked,
            onConfirmMarkPlayed = onConfirmMarkPlayed,
            onCancelMarkPlayed = onCancelMarkPlayed,
        )
    }
}

@Composable
private fun PlayPauseTransportButton(
    isPlaying: Boolean,
    enabled: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = EInkTheme.colors
    val fill = if (enabled) colors.ink else colors.background
    val glyphColor = if (enabled) colors.background else colors.ink
    val borderWidth = if (enabled) 2.dp else 1.dp

    Box(
        modifier = modifier
            .defaultMinSize(minHeight = 54.dp)
            .background(fill)
            .border(width = borderWidth, color = colors.ink)
            .eInkClickable(
                enabled = enabled,
                contentDescription = if (isPlaying) "Pause" else "Play",
                onClick = onClick,
            ),
        contentAlignment = Alignment.Center,
    ) {
        PlayPauseGlyph(
            isPlaying = isPlaying,
            color = glyphColor,
            modifier = Modifier.size(22.dp),
        )
    }
}

@Composable
fun PlayPauseGlyph(
    isPlaying: Boolean,
    color: Color,
    modifier: Modifier = Modifier,
) {
    Canvas(modifier = modifier) {
        if (isPlaying) {
            val barWidth = size.width * 0.26f
            val gap = size.width * 0.22f
            val totalWidth = barWidth * 2f + gap
            val startX = (size.width - totalWidth) / 2f
            val topY = size.height * 0.1f
            val barHeight = size.height * 0.8f
            drawRect(
                color = color,
                topLeft = Offset(startX, topY),
                size = Size(barWidth, barHeight),
            )
            drawRect(
                color = color,
                topLeft = Offset(startX + barWidth + gap, topY),
                size = Size(barWidth, barHeight),
            )
        } else {
            val path = Path().apply {
                moveTo(size.width * 0.2f, size.height * 0.1f)
                lineTo(size.width * 0.88f, size.height * 0.5f)
                lineTo(size.width * 0.2f, size.height * 0.9f)
                close()
            }
            drawPath(path = path, color = color)
        }
    }
}

@Composable
private fun NowPlayingBottomBar(
    mode: NowPlayingBottomBarMode,
    playbackSpeed: Float,
    hasEpisode: Boolean,
    onSpeedButtonClicked: () -> Unit,
    onSpeedSelected: (Float) -> Unit,
    onNotesClicked: () -> Unit,
    onMarkPlayedClicked: () -> Unit,
    onConfirmMarkPlayed: () -> Unit,
    onCancelMarkPlayed: () -> Unit,
) {
    val colors = EInkTheme.colors
    val spacing = if (mode == NowPlayingBottomBarMode.SpeedStrip) 6.dp else 8.dp
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .defaultMinSize(minHeight = 60.dp)
            .background(colors.background)
            .padding(horizontal = 12.dp, vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(spacing),
    ) {
        when (mode) {
            NowPlayingBottomBarMode.Default -> {
                EInkButton(
                    text = EInkFormatters.formatPlaybackSpeed(playbackSpeed),
                    onClick = onSpeedButtonClicked,
                    enabled = hasEpisode,
                    minHeight = 48.dp,
                    borderWidth = 1.5.dp,
                    modifier = Modifier.weight(1f),
                )
                EInkButton(
                    text = "Notes",
                    onClick = onNotesClicked,
                    enabled = hasEpisode,
                    minHeight = 48.dp,
                    borderWidth = 1.5.dp,
                    modifier = Modifier.weight(1f),
                )
                EInkButton(
                    text = "✓ Played",
                    onClick = onMarkPlayedClicked,
                    enabled = hasEpisode,
                    minHeight = 48.dp,
                    borderWidth = 1.5.dp,
                    modifier = Modifier.weight(1f),
                )
            }

            NowPlayingBottomBarMode.SpeedStrip -> {
                AppPreferences.SPEED_PRESETS.forEach { preset ->
                    val isSelected = abs(preset - playbackSpeed) < 0.05f
                    EInkButton(
                        text = EInkFormatters.formatPlaybackSpeed(preset),
                        onClick = { onSpeedSelected(preset) },
                        filled = isSelected,
                        minHeight = 48.dp,
                        borderWidth = 1.5.dp,
                        contentPadding = PaddingValues(horizontal = 4.dp, vertical = 8.dp),
                        modifier = Modifier.weight(1f),
                    )
                }
            }

            NowPlayingBottomBarMode.ConfirmMarkPlayed -> {
                BasicText(
                    text = "Mark Played?",
                    style = EInkTypography.button.copy(color = colors.ink),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
                EInkButton(
                    text = "Yes",
                    onClick = onConfirmMarkPlayed,
                    filled = true,
                    minHeight = 48.dp,
                    modifier = Modifier.defaultMinSize(minWidth = 68.dp),
                )
                EInkButton(
                    text = "No",
                    onClick = onCancelMarkPlayed,
                    filled = false,
                    minHeight = 48.dp,
                    modifier = Modifier.defaultMinSize(minWidth = 68.dp),
                )
            }
        }
    }
}

private fun queryPowerInteractive(context: Context): Boolean {
    val pm = context.getSystemService(Context.POWER_SERVICE) as? PowerManager ?: return true
    return pm.isInteractive
}

private const val POSITION_POLL_INTERVAL_MS = 15_000L
