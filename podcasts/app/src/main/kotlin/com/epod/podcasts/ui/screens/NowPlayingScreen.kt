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
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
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
import com.epod.podcasts.data.SyncStatus
import com.epod.podcasts.playback.PlaybackState
import com.epod.podcasts.ui.NowPlayingBottomBarMode
import com.epod.podcasts.ui.components.CheckmarkGlyph
import com.epod.podcasts.ui.components.EInkBackButton
import com.epod.podcasts.ui.components.EInkButton
import com.epod.podcasts.ui.components.EInkButtonShape
import com.epod.podcasts.ui.components.EInkDivider
import com.epod.podcasts.ui.components.EInkFormatters
import com.epod.podcasts.ui.components.EInkSeekBar
import com.epod.podcasts.ui.components.EInkTopBar
import com.epod.podcasts.ui.components.PlayPauseGlyph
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
        EInkTopBar(
            leftContent = {
                EInkBackButton(
                    label = "Queue",
                    onClick = onOpenQueue,
                    textStyle = EInkTypography.headerTitle,
                )
            },
            rightContent = {
                Box(
                    modifier = Modifier
                        .defaultMinSize(minHeight = 32.dp)
                        .eInkClickable(onClick = onSyncNow)
                        .padding(start = 10.dp, end = 2.dp),
                    contentAlignment = Alignment.CenterEnd,
                ) {
                    BasicText(
                        text = EInkFormatters.formatSyncLabel(syncStatus),
                        style = EInkTypography.headerTitle.copy(color = colors.ink),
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

            Spacer(modifier = Modifier.height(2.dp))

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

        // Primary Transport Row (matches NowPlayingBottomBar height, border, padding & 3-column grid)
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 10.dp),
            horizontalArrangement = Arrangement.spacedBy(10.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            EInkButton(
                text = "-15s",
                onClick = onSkipBack15s,
                enabled = hasEpisode,
                minHeight = 52.dp,
                borderWidth = 2.dp,
                modifier = Modifier.weight(1f),
            )

            PlayPauseTransportButton(
                isPlaying = playbackState.isPlaying,
                enabled = hasEpisode,
                onClick = onTogglePlayPause,
                modifier = Modifier.weight(1f),
            )

            EInkButton(
                text = "+30s",
                onClick = onSkipForward30s,
                enabled = hasEpisode,
                minHeight = 52.dp,
                borderWidth = 2.dp,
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
            .defaultMinSize(minHeight = 52.dp)
            .clip(EInkButtonShape)
            .background(fill, EInkButtonShape)
            .border(width = borderWidth, color = colors.ink, shape = EInkButtonShape)
            .eInkClickable(
                enabled = enabled,
                contentDescription = if (isPlaying) "Pause" else "Play",
                onClick = onClick,
            )
            .padding(horizontal = 10.dp, vertical = 8.dp),
        contentAlignment = Alignment.Center,
    ) {
        PlayPauseGlyph(
            isPlaying = isPlaying,
            color = glyphColor,
            modifier = Modifier.size(20.dp),
        )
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
    val spacing = if (mode == NowPlayingBottomBarMode.SpeedStrip) 6.dp else 10.dp
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .background(colors.background)
            .padding(horizontal = 16.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(spacing),
    ) {
        when (mode) {
            NowPlayingBottomBarMode.Default -> {
                EInkButton(
                    text = EInkFormatters.formatPlaybackSpeed(playbackSpeed),
                    onClick = onSpeedButtonClicked,
                    enabled = hasEpisode,
                    minHeight = 52.dp,
                    borderWidth = 2.dp,
                    modifier = Modifier.weight(1f),
                )
                EInkButton(
                    text = "Notes",
                    onClick = onNotesClicked,
                    enabled = hasEpisode,
                    minHeight = 52.dp,
                    borderWidth = 2.dp,
                    modifier = Modifier.weight(1f),
                )
                EInkButton(
                    text = "Played",
                    onClick = onMarkPlayedClicked,
                    enabled = hasEpisode,
                    minHeight = 52.dp,
                    borderWidth = 2.dp,
                    leadingIcon = { fg -> CheckmarkGlyph(color = fg) },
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
                        minHeight = 52.dp,
                        borderWidth = 2.dp,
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
                    minHeight = 52.dp,
                    borderWidth = 2.dp,
                    modifier = Modifier.defaultMinSize(minWidth = 72.dp),
                )
                EInkButton(
                    text = "No",
                    onClick = onCancelMarkPlayed,
                    filled = false,
                    minHeight = 52.dp,
                    borderWidth = 2.dp,
                    modifier = Modifier.defaultMinSize(minWidth = 72.dp),
                )
            }
        }
    }
}

private fun queryPowerInteractive(context: Context): Boolean {
    val pm = context.getSystemService(Context.POWER_SERVICE) as? PowerManager ?: return true
    return pm.isInteractive
}

private const val POSITION_POLL_INTERVAL_MS = 5_000L
