package com.epod.podcasts.ui.screens

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.Bitmap
import android.os.PowerManager
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.gestures.detectVerticalDragGestures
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
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import com.epod.podcasts.data.AppPreferences
import com.epod.podcasts.data.QueuedEpisodeEntity
import com.epod.podcasts.playback.PlaybackState
import com.epod.podcasts.ui.NowPlayingBottomBarMode
import com.epod.podcasts.ui.components.CheckmarkGlyph
import com.epod.podcasts.ui.components.EInkButton
import com.epod.podcasts.ui.components.EInkButtonShape
import com.epod.podcasts.ui.components.EInkDivider
import com.epod.podcasts.ui.components.EInkFormatters
import com.epod.podcasts.ui.components.EInkIconButton
import com.epod.podcasts.ui.components.EInkSeekBar
import com.epod.podcasts.ui.components.PlayPauseGlyph
import com.epod.podcasts.ui.components.VerticalChevronGlyph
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
    bottomBarMode: NowPlayingBottomBarMode,
    artworkBitmap: Bitmap?,
    onOpenQueue: () -> Unit,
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
                    Intent.ACTION_SCREEN_ON -> true
                    else -> queryPowerInteractive(context)
                }
            }
        }
        val filter = IntentFilter().apply {
            addAction(Intent.ACTION_SCREEN_ON)
            addAction(Intent.ACTION_SCREEN_OFF)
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

    // 5-second awake-only progress ticker (0 Hz when paused, backgrounded, or screen is off)
    val currentOnRefreshPosition by rememberUpdatedState(onRefreshPosition)
    LaunchedEffect(lifecycleOwner, playbackState.isPlaying, isScreenInteractive, playbackState.episodeUuid) {
        if (!isScreenInteractive) return@LaunchedEffect
        lifecycleOwner.lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            currentOnRefreshPosition()
            if (!playbackState.isPlaying) return@repeatOnLifecycle
            while (isActive) {
                delay(POSITION_POLL_INTERVAL_MS)
                currentOnRefreshPosition()
            }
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
        NowPlayingTopBar(
            mode = bottomBarMode,
            playbackSpeed = playbackSpeed,
            hasEpisode = hasEpisode,
            onOpenQueue = onOpenQueue,
            onSpeedButtonClicked = onSpeedButtonClicked,
            onSpeedSelected = onSpeedSelected,
            onMarkPlayedClicked = onMarkPlayedClicked,
            onConfirmMarkPlayed = onConfirmMarkPlayed,
            onCancelMarkPlayed = onCancelMarkPlayed,
        )

        // Main non-scrolling artwork + metadata + seek bar body
        Column(
            modifier = Modifier
                .weight(1f)
                .fillMaxWidth()
                .padding(horizontal = 12.dp, vertical = 6.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            // Instant E-Ink vertical swipe zone: down -> Queue, up -> Show Notes (excludes seek bar)
            Column(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth()
                    .pointerInput(onOpenQueue, onNotesClicked, hasEpisode) {
                        var totalDragY = 0f
                        val downThresholdPx = 56.dp.toPx()
                        val upThresholdPx = 56.dp.toPx()
                        detectVerticalDragGestures(
                            onDragStart = { totalDragY = 0f },
                            onVerticalDrag = { change, dragAmount ->
                                change.consume()
                                totalDragY += dragAmount
                            },
                            onDragCancel = { totalDragY = 0f },
                            onDragEnd = {
                                if (totalDragY >= downThresholdPx) {
                                    onOpenQueue()
                                } else if (hasEpisode && totalDragY <= -upThresholdPx) {
                                    onNotesClicked()
                                }
                                totalDragY = 0f
                            },
                        )
                    },
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                // Flexible 1:1 artwork slot that expands cleanly on 480×800 and larger screens
                BoxWithConstraints(
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxWidth()
                        .padding(vertical = 2.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    val maxSquare = minOf(maxWidth, maxHeight)
                    val targetSide = maxSquare.coerceAtMost(420.dp)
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
                // Always reserve a fixed 19.dp slot so transient "Buffering…" or error messages
                // never shift title coordinates or resize the weighted 1:1 album art container.
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(19.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    if (statusNote != null) {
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
                }
            }

            Spacer(modifier = Modifier.height(2.dp))

            EInkSeekBar(
                positionMs = positionMs,
                durationMs = durationMs,
                onSeekTo = onSeekTo,
                enabled = hasEpisode && durationMs > 0L,
            )

            Box(
                modifier = Modifier.fillMaxWidth(),
            ) {
                BasicText(
                    text = EInkFormatters.formatClockTime(positionMs),
                    style = EInkTypography.caption.copy(color = colors.ink),
                    maxLines = 1,
                    modifier = Modifier.align(Alignment.CenterStart),
                )
                if (hasEpisode) {
                    Row(
                        modifier = Modifier
                            .align(Alignment.Center)
                            .eInkClickable(
                                contentDescription = "Open episode details",
                                onClick = onNotesClicked,
                            )
                            .pointerInput(onNotesClicked) {
                                var totalDragY = 0f
                                val swipeThresholdPx = 28.dp.toPx()
                                detectVerticalDragGestures(
                                    onDragStart = { totalDragY = 0f },
                                    onVerticalDrag = { change, dragAmount ->
                                        change.consume()
                                        totalDragY += dragAmount
                                    },
                                    onDragCancel = { totalDragY = 0f },
                                    onDragEnd = {
                                        if (totalDragY <= -swipeThresholdPx) {
                                            onNotesClicked()
                                        }
                                        totalDragY = 0f
                                    },
                                )
                            }
                            .padding(horizontal = 10.dp, vertical = 1.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        VerticalChevronGlyph(
                            color = colors.ink,
                            directionDown = false,
                            modifier = Modifier.size(12.dp),
                        )
                        BasicText(
                            text = "Details",
                            style = EInkTypography.caption.copy(color = colors.ink),
                            maxLines = 1,
                        )
                    }
                }
                BasicText(
                    text = EInkFormatters.formatRemainingClockTime(positionMs, durationMs),
                    style = EInkTypography.caption.copy(color = colors.ink),
                    maxLines = 1,
                    modifier = Modifier.align(Alignment.CenterEnd),
                )
            }
        }

        EInkDivider(thickness = 1.dp)

        // Single Bottom Primary Transport Row (-15s, Play/Pause, +30s)
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 10.dp, vertical = 8.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            EInkButton(
                text = "-15s",
                onClick = onSkipBack15s,
                enabled = hasEpisode,
                minHeight = 46.dp,
                borderWidth = 2.dp,
                modifier = Modifier.weight(1f),
            )

            PlayPauseTransportButton(
                isPlaying = playbackState.isPlaying || playbackState.isBuffering,
                enabled = hasEpisode,
                onClick = onTogglePlayPause,
                modifier = Modifier.weight(1f),
            )

            EInkButton(
                text = "+30s",
                onClick = onSkipForward30s,
                enabled = hasEpisode,
                minHeight = 46.dp,
                borderWidth = 2.dp,
                modifier = Modifier.weight(1f),
            )
        }
    }
}

@Composable
private fun NowPlayingTopBar(
    mode: NowPlayingBottomBarMode,
    playbackSpeed: Float,
    hasEpisode: Boolean,
    onOpenQueue: () -> Unit,
    onSpeedButtonClicked: () -> Unit,
    onSpeedSelected: (Float) -> Unit,
    onMarkPlayedClicked: () -> Unit,
    onConfirmMarkPlayed: () -> Unit,
    onCancelMarkPlayed: () -> Unit,
) {
    val colors = EInkTheme.colors
    val compactLabelStyle = EInkTypography.caption.copy(fontWeight = FontWeight.Bold)

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .defaultMinSize(minHeight = 46.dp)
            .background(colors.background)
            .then(
                if (mode == NowPlayingBottomBarMode.Default) {
                    Modifier.pointerInput(onOpenQueue) {
                        var totalDragY = 0f
                        val swipeThresholdPx = 36.dp.toPx()
                        detectVerticalDragGestures(
                            onDragStart = { totalDragY = 0f },
                            onVerticalDrag = { change, dragAmount ->
                                change.consume()
                                totalDragY += dragAmount
                            },
                            onDragCancel = { totalDragY = 0f },
                            onDragEnd = {
                                if (totalDragY >= swipeThresholdPx) {
                                    onOpenQueue()
                                }
                                totalDragY = 0f
                            },
                        )
                    }
                } else {
                    Modifier
                },
            )
            .padding(horizontal = 10.dp, vertical = 7.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = when (mode) {
            NowPlayingBottomBarMode.Default -> Arrangement.SpaceBetween
            NowPlayingBottomBarMode.SpeedStrip -> Arrangement.spacedBy(6.dp)
            NowPlayingBottomBarMode.ConfirmMarkPlayed -> Arrangement.spacedBy(8.dp)
        },
    ) {
        when (mode) {
            NowPlayingBottomBarMode.Default -> {
                Row(
                    modifier = Modifier
                        .weight(1f)
                        .defaultMinSize(minHeight = 32.dp)
                        .eInkClickable(
                            contentDescription = "Collapse Now Playing to Up Next",
                            onClick = onOpenQueue,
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
                        text = "Now Playing",
                        style = EInkTypography.headerTitle.copy(color = colors.ink),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }

                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    EInkButton(
                        text = EInkFormatters.formatPlaybackSpeed(playbackSpeed),
                        onClick = onSpeedButtonClicked,
                        enabled = hasEpisode,
                        minHeight = 32.dp,
                        borderWidth = 2.dp,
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

            NowPlayingBottomBarMode.SpeedStrip -> {
                AppPreferences.SPEED_PRESETS.forEach { preset ->
                    val isSelected = abs(preset - playbackSpeed) < 0.05f
                    EInkButton(
                        text = EInkFormatters.formatPlaybackSpeed(preset),
                        onClick = { onSpeedSelected(preset) },
                        filled = isSelected,
                        minHeight = 32.dp,
                        borderWidth = 2.dp,
                        contentPadding = PaddingValues(horizontal = 4.dp, vertical = 4.dp),
                        textStyle = compactLabelStyle,
                        modifier = Modifier.weight(1f),
                    )
                }
            }

            NowPlayingBottomBarMode.ConfirmMarkPlayed -> {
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
                    borderWidth = 2.dp,
                    contentPadding = PaddingValues(horizontal = 12.dp, vertical = 4.dp),
                    textStyle = compactLabelStyle,
                    modifier = Modifier.defaultMinSize(minWidth = 56.dp),
                )
                EInkButton(
                    text = "No",
                    onClick = onCancelMarkPlayed,
                    filled = false,
                    minHeight = 32.dp,
                    borderWidth = 2.dp,
                    contentPadding = PaddingValues(horizontal = 12.dp, vertical = 4.dp),
                    textStyle = compactLabelStyle,
                    modifier = Modifier.defaultMinSize(minWidth = 56.dp),
                )
            }
        }
    }
    EInkDivider(thickness = 2.dp)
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
            .defaultMinSize(minHeight = 46.dp)
            .clip(EInkButtonShape)
            .background(fill, EInkButtonShape)
            .border(width = borderWidth, color = colors.ink, shape = EInkButtonShape)
            .eInkClickable(
                enabled = enabled,
                contentDescription = if (isPlaying) "Pause" else "Play",
                onClick = onClick,
            )
            .padding(horizontal = 10.dp, vertical = 6.dp),
        contentAlignment = Alignment.Center,
    ) {
        PlayPauseGlyph(
            isPlaying = isPlaying,
            color = glyphColor,
            modifier = Modifier.size(19.dp),
        )
    }
}

private fun queryPowerInteractive(context: Context): Boolean {
    val pm = context.getSystemService(Context.POWER_SERVICE) as? PowerManager ?: return true
    return pm.isInteractive
}

private const val POSITION_POLL_INTERVAL_MS = 5_000L
