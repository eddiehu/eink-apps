package com.epod.podcasts.ui.screens

import android.graphics.Bitmap
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.epod.eink.ui.components.ChevronGlyph
import com.epod.eink.ui.components.EInkBackButton
import com.epod.eink.ui.components.EInkButton
import com.epod.eink.ui.components.EInkButtonTone
import com.epod.eink.ui.components.EInkDivider
import com.epod.eink.ui.components.EInkIconButton
import com.epod.eink.ui.components.EInkSegmentedToggle
import com.epod.eink.ui.components.EInkToastHost
import com.epod.eink.ui.components.EInkTopBar
import com.epod.eink.ui.components.LocalKompaktViewportSpec
import com.epod.eink.ui.components.PlayPauseGlyph
import com.epod.eink.ui.components.SettingsGearGlyph
import com.epod.eink.ui.components.eInkClickable
import com.epod.eink.ui.components.rememberResponsiveScreenPadding
import com.epod.eink.ui.theme.EInkTheme
import com.epod.eink.ui.theme.EInkTypography
import com.epod.podcasts.api.EpisodePlayingStatus
import com.epod.podcasts.data.ChapterExtractor
import com.epod.podcasts.data.QueuedEpisodeEntity
import com.epod.podcasts.ui.EpisodeDetailUiState
import com.epod.podcasts.ui.components.EInkFormatters
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow

enum class EpisodeDetailSubTab {
    SHOW_NOTES,
    CHAPTERS,
}

@Composable
fun EpisodeDetailScreen(
    episodeState: EpisodeDetailUiState,
    queue: List<QueuedEpisodeEntity>,
    nowPlayingTitle: String,
    nowPlayingPodcastTitle: String,
    isPlaying: Boolean,
    nonEInkMode: Boolean,
    artworkBitmap: Bitmap?,
    playbackPositionMs: Long,
    playbackDurationMs: Long,
    onBack: () -> Unit,
    onOpenSettings: () -> Unit,
    onOpenPodcast: (podcastUuid: String) -> Unit,
    onPlay: () -> Unit,
    onPause: () -> Unit,
    onPlayNext: () -> Unit,
    onPlayLast: () -> Unit,
    onRemoveFromUpNext: () -> Unit,
    onMarkPlayed: () -> Unit,
    onMarkUnplayed: () -> Unit,
    onChapterOrTimestampClick: (Long) -> Unit,
    onOpenNowPlaying: () -> Unit,
    onTogglePlayPause: () -> Unit,
    actionToastEvents: Flow<String> = emptyFlow(),
    nowEpochMsOverride: Long? = null,
    appliedHorizontalCutoutDp: Dp = 0.dp,
    pinnedBarModifier: Modifier = Modifier,
    modifier: Modifier = Modifier,
) {
    val colors = EInkTheme.colors
    val style = EInkTheme.style
    val density = LocalDensity.current
    val episodeUuid = episodeState.episodeUuid.orEmpty()
    val nowPlaying = queue.firstOrNull()
    val nowEpochMs = nowEpochMsOverride ?: System.currentTimeMillis()

    var selectedSubTab by remember(episodeUuid) { mutableStateOf(EpisodeDetailSubTab.SHOW_NOTES) }
    var notesPage by remember(episodeUuid) { mutableIntStateOf(0) }
    var chaptersPage by remember(episodeUuid) { mutableIntStateOf(0) }
    var toastNonce by remember { mutableIntStateOf(0) }
    var toastMessage by remember { mutableStateOf<String?>(null) }

    LaunchedEffect(actionToastEvents) {
        actionToastEvents.collect { msg ->
            if (msg.isNotBlank()) {
                toastMessage = msg
                toastNonce++
            }
        }
    }

    LaunchedEffect(toastNonce) {
        if (toastNonce == 0) return@LaunchedEffect
        delay(1_400L)
        toastMessage = null
    }

    val activeChapterIndex = if (episodeState.isActiveEpisode) {
        ChapterExtractor.activeChapterIndexAt(episodeState.chapters, playbackPositionMs)
    } else {
        -1
    }

    BoxWithConstraints(
        modifier = modifier
            .fillMaxSize()
            .background(colors.background),
    ) {
        val viewportWidth = maxWidth
        val isKompaktPreview = LocalKompaktViewportSpec.current?.isActive == true
        val screenPadding = rememberResponsiveScreenPadding(
            viewportWidthDp = viewportWidth,
            appliedHorizontalCutoutDp = appliedHorizontalCutoutDp,
        )
        val topBarHorizPadDp = screenPadding.topBarHorizontalDp
        val rowHorizPadDp = screenPadding.rowHorizontalDp
        val expandedMiniPlayerBar = shouldUseExpandedMiniPlayerBar(
            maxWidthDp = viewportWidth.value,
            maxHeightDp = maxHeight.value,
            isKompaktPreview = isKompaktPreview,
        )
        val floatingPinnedBar = style.isTonal && nowPlaying != null

        Column(modifier = Modifier.fillMaxSize()) {
            EInkTopBar(
                horizontalPadding = topBarHorizPadDp,
                leftContent = {
                    EInkBackButton(
                        label = "Episode",
                        onClick = onBack,
                    )
                },
                rightContent = {
                    EInkIconButton(
                        contentDescription = "Settings",
                        onClick = onOpenSettings,
                        buttonSize = 32.dp,
                        modifier = Modifier.size(32.dp),
                    ) { fgColor ->
                        SettingsGearGlyph(
                            color = fgColor,
                            modifier = Modifier.size(17.dp),
                        )
                    }
                },
            )

            Box(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth(),
            ) {
                if (nonEInkMode) {
                    val listState = rememberLazyListState()
                    LaunchedEffect(episodeUuid) {
                        listState.scrollToItem(0)
                    }
                    val bottomSpacerDp = if (floatingPinnedBar) {
                        if (expandedMiniPlayerBar) 88.dp else 72.dp
                    } else {
                        16.dp
                    }
                    val headingStyle = EInkTypography.heading.copy(color = colors.ink)
                    val bodyStyle = EInkTypography.body.copy(color = colors.ink)

                    LazyColumn(
                        state = listState,
                        contentPadding = PaddingValues(bottom = bottomSpacerDp),
                        verticalArrangement = Arrangement.spacedBy(10.dp),
                        horizontalAlignment = Alignment.CenterHorizontally,
                        modifier = Modifier.fillMaxSize(),
                    ) {
                        item(key = "__ep_detail_header__") {
                            Column(
                                modifier = Modifier
                                    .padding(horizontal = rowHorizPadDp)
                                    .padding(top = 12.dp)
                                    .widthIn(max = 680.dp)
                                    .fillMaxWidth(),
                                verticalArrangement = Arrangement.spacedBy(10.dp),
                            ) {
                                EpisodeDetailHeaderBlock(
                                    episodeState = episodeState,
                                    nowEpochMs = nowEpochMs,
                                    isTonal = true,
                                    compactHeader = false,
                                    onOpenPodcast = onOpenPodcast,
                                )
                                EpisodeDetailActionStrip(
                                    episodeState = episodeState,
                                    stackRemoveRow = viewportWidth.value < 360f && density.fontScale >= 1.25f,
                                    onPlay = onPlay,
                                    onPause = onPause,
                                    onPlayNext = onPlayNext,
                                    onPlayLast = onPlayLast,
                                    onRemoveFromUpNext = onRemoveFromUpNext,
                                    onMarkPlayed = onMarkPlayed,
                                    onMarkUnplayed = onMarkUnplayed,
                                )
                                EpisodeDetailSubTabToggle(
                                    selectedSubTab = selectedSubTab,
                                    chapterCount = episodeState.chapters.size,
                                    onSelectSubTab = { selectedSubTab = it },
                                )
                            }
                            Spacer(modifier = Modifier.height(6.dp))
                            EInkDivider(thickness = 1.dp)
                        }

                        when (selectedSubTab) {
                            EpisodeDetailSubTab.SHOW_NOTES -> {
                                val blocks = episodeState.showNotes.blocks
                                if (blocks.isEmpty()) {
                                    item(key = "__ep_detail_notes_empty__") {
                                        Box(
                                            modifier = Modifier
                                                .fillMaxWidth()
                                                .padding(horizontal = rowHorizPadDp, vertical = 32.dp),
                                            contentAlignment = Alignment.Center,
                                        ) {
                                            val msg = if (episodeState.isLoadingNotes) {
                                                "Loading description…"
                                            } else {
                                                "No description available for this episode."
                                            }
                                            BasicText(
                                                text = msg,
                                                style = EInkTypography.body.copy(color = colors.inkSecondary),
                                            )
                                        }
                                    }
                                } else {
                                    emitShowNotesBlocks(
                                        blocks = blocks,
                                        headingStyle = headingStyle,
                                        bodyStyle = bodyStyle,
                                        horizontalPadding = rowHorizPadDp,
                                        onTimestampClick = onChapterOrTimestampClick,
                                        keyPrefix = "__ep_detail_note_",
                                    )
                                }
                            }

                            EpisodeDetailSubTab.CHAPTERS -> {
                                val chapters = episodeState.chapters
                                if (chapters.isEmpty()) {
                                    item(key = "__ep_detail_chapters_empty__") {
                                        Box(
                                            modifier = Modifier
                                                .fillMaxWidth()
                                                .padding(horizontal = rowHorizPadDp, vertical = 32.dp),
                                            contentAlignment = Alignment.Center,
                                        ) {
                                            val msg = if (episodeState.isLoadingNotes) {
                                                "Loading chapters…"
                                            } else {
                                                "No chapters found for this episode."
                                            }
                                            BasicText(
                                                text = msg,
                                                style = EInkTypography.body.copy(color = colors.inkSecondary),
                                            )
                                        }
                                    }
                                } else {
                                    emitChapterRows(
                                        chapters = chapters,
                                        activeChapterIndex = activeChapterIndex,
                                        horizontalPadding = rowHorizPadDp,
                                        onChapterClick = onChapterOrTimestampClick,
                                        keyPrefix = "__ep_detail_chapter_",
                                    )
                                }
                            }
                        }
                    }
                } else {
                    Column(
                        modifier = Modifier.fillMaxSize(),
                        horizontalAlignment = Alignment.CenterHorizontally,
                    ) {
                        Column(
                            modifier = Modifier
                                .padding(horizontal = rowHorizPadDp, vertical = 8.dp)
                                .widthIn(max = 680.dp)
                                .fillMaxWidth(),
                            verticalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            EpisodeDetailHeaderBlock(
                                episodeState = episodeState,
                                nowEpochMs = nowEpochMs,
                                isTonal = false,
                                compactHeader = true,
                                onOpenPodcast = onOpenPodcast,
                            )
                            EpisodeDetailActionStrip(
                                episodeState = episodeState,
                                stackRemoveRow = viewportWidth.value < 360f && density.fontScale >= 1.25f,
                                onPlay = onPlay,
                                onPause = onPause,
                                onPlayNext = onPlayNext,
                                onPlayLast = onPlayLast,
                                onRemoveFromUpNext = onRemoveFromUpNext,
                                onMarkPlayed = onMarkPlayed,
                                onMarkUnplayed = onMarkUnplayed,
                            )
                            EpisodeDetailSubTabToggle(
                                selectedSubTab = selectedSubTab,
                                chapterCount = episodeState.chapters.size,
                                onSelectSubTab = { selectedSubTab = it },
                            )
                        }
                        EInkDivider(thickness = 1.dp)

                        Box(
                            modifier = Modifier
                                .weight(1f)
                                .fillMaxWidth(),
                        ) {
                            when (selectedSubTab) {
                                EpisodeDetailSubTab.SHOW_NOTES -> {
                                    val blocks = episodeState.showNotes.blocks
                                    if (blocks.isEmpty()) {
                                        CenteredBodyMessage(
                                            if (episodeState.isLoadingNotes) {
                                                "Loading description…"
                                            } else {
                                                "No description available for this episode."
                                            },
                                        )
                                    } else {
                                        ShowNotesPagedBody(
                                            blocks = blocks,
                                            showEpisodeHeader = false,
                                            currentPage = notesPage,
                                            horizontalPadding = rowHorizPadDp,
                                            onPageChange = { notesPage = it },
                                            onTimestampClick = onChapterOrTimestampClick,
                                            modifier = Modifier.fillMaxSize(),
                                        )
                                    }
                                }

                                EpisodeDetailSubTab.CHAPTERS -> {
                                    val chapters = episodeState.chapters
                                    if (chapters.isEmpty()) {
                                        CenteredBodyMessage(
                                            if (episodeState.isLoadingNotes) {
                                                "Loading chapters…"
                                            } else {
                                                "No chapters found for this episode."
                                            },
                                        )
                                    } else {
                                        ChaptersPagedBody(
                                            chapters = chapters,
                                            activeChapterIndex = activeChapterIndex,
                                            currentPage = chaptersPage,
                                            rowHorizPadDp = rowHorizPadDp,
                                            onPageChange = { chaptersPage = it },
                                            onChapterClick = onChapterOrTimestampClick,
                                            modifier = Modifier.fillMaxSize(),
                                        )
                                    }
                                }
                            }
                        }
                    }
                }

                if (floatingPinnedBar && nowPlaying != null) {
                    PinnedNowPlayingBar(
                        episodeTitle = nowPlayingTitle.ifBlank { nowPlaying.title },
                        podcastTitle = nowPlayingPodcastTitle.ifBlank { nowPlaying.podcastTitle },
                        artworkBitmap = artworkBitmap,
                        playbackPositionMs = playbackPositionMs,
                        playbackDurationMs = playbackDurationMs,
                        isPlaying = isPlaying,
                        expanded = expandedMiniPlayerBar,
                        horizontalPadding = rowHorizPadDp,
                        onOpenNowPlaying = onOpenNowPlaying,
                        onTogglePlayPause = onTogglePlayPause,
                        modifier = Modifier
                            .align(Alignment.BottomCenter)
                            .then(pinnedBarModifier),
                    )
                }

                val toastBottomPadding = if (floatingPinnedBar) {
                    if (expandedMiniPlayerBar) 92.dp else 74.dp
                } else {
                    12.dp
                }
                EInkToastHost(
                    message = toastMessage,
                    modifier = Modifier
                        .align(Alignment.BottomCenter)
                        .padding(bottom = toastBottomPadding),
                )
            }
        }
    }
}

@Composable
private fun EpisodeDetailHeaderBlock(
    episodeState: EpisodeDetailUiState,
    nowEpochMs: Long,
    isTonal: Boolean,
    compactHeader: Boolean,
    onOpenPodcast: (podcastUuid: String) -> Unit,
) {
    val colors = EInkTheme.colors
    val podcastLabel = episodeState.podcastTitle.ifBlank { "Podcast" }
    val episodeTitle = episodeState.episodeTitle.ifBlank { "Untitled Episode" }
    val hasPodcastTarget = episodeState.podcastUuid.isNotBlank()
    val podcastColor = if (isTonal && hasPodcastTarget) colors.accent else colors.inkSecondary

    val metaText = EInkFormatters.formatEpisodeMetaLine(
        publishedEpochMs = episodeState.publishedEpochMs,
        durationSec = episodeState.durationSec,
        playedUpToMs = episodeState.playedUpToMs,
        playingStatus = episodeState.playingStatus,
        nowEpochMs = nowEpochMs,
        isNowPlaying = episodeState.isActiveEpisode,
        isQueued = episodeState.isQueued,
        showRemainingWhenNowPlaying = true,
    )

    Column(
        modifier = Modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(4.dp),
            modifier = Modifier
                .fillMaxWidth()
                .then(
                    if (hasPodcastTarget) {
                        Modifier.eInkClickable(
                            role = Role.Button,
                            contentDescription = "Open podcast: $podcastLabel",
                            onClick = { onOpenPodcast(episodeState.podcastUuid) },
                        )
                    } else {
                        Modifier
                    },
                ),
        ) {
            BasicText(
                text = podcastLabel.uppercase(),
                style = EInkTypography.sectionLabel.copy(color = podcastColor),
                maxLines = if (compactHeader) 1 else 2,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f, fill = false),
            )
            if (hasPodcastTarget) {
                ChevronGlyph(
                    color = podcastColor,
                    directionLeft = false,
                    modifier = Modifier.size(10.dp),
                )
            }
        }
        BasicText(
            text = episodeTitle,
            style = EInkTypography.episodeTitle.copy(color = colors.ink),
            maxLines = if (compactHeader) 2 else 4,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.fillMaxWidth(),
        )
        BasicText(
            text = metaText,
            style = EInkTypography.caption.copy(
                color = colors.inkSecondary,
                fontFeatureSettings = "tnum",
            ),
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

@Composable
private fun EpisodeDetailActionStrip(
    episodeState: EpisodeDetailUiState,
    stackRemoveRow: Boolean,
    onPlay: () -> Unit,
    onPause: () -> Unit,
    onPlayNext: () -> Unit,
    onPlayLast: () -> Unit,
    onRemoveFromUpNext: () -> Unit,
    onMarkPlayed: () -> Unit,
    onMarkUnplayed: () -> Unit,
) {
    val isActivelyPlaying = episodeState.isActiveEpisode && episodeState.isPlaying
    val isCompleted = episodeState.playingStatus == EpisodePlayingStatus.COMPLETED.code
    val buttonStyle = EInkTypography.caption.copy(fontWeight = FontWeight.Bold)
    val btnPadding = PaddingValues(horizontal = 6.dp, vertical = 5.dp)

    Column(
        modifier = Modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            EInkButton(
                text = if (isActivelyPlaying) "Pause" else "Play",
                onClick = if (isActivelyPlaying) onPause else onPlay,
                filled = true,
                minHeight = 34.dp,
                contentPadding = btnPadding,
                textStyle = buttonStyle,
                leadingIcon = { fg ->
                    PlayPauseGlyph(
                        isPlaying = isActivelyPlaying,
                        color = fg,
                        modifier = Modifier.size(12.dp),
                    )
                },
                modifier = Modifier.weight(1f),
            )
            EInkButton(
                text = if (isCompleted) "Mark Unplayed" else "Mark Played",
                onClick = if (isCompleted) onMarkUnplayed else onMarkPlayed,
                tone = EInkButtonTone.NEUTRAL,
                minHeight = 34.dp,
                contentPadding = btnPadding,
                textStyle = buttonStyle,
                modifier = Modifier.weight(1f),
            )
        }

        if (episodeState.isQueued && stackRemoveRow) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                EInkButton(
                    text = "Play Next",
                    onClick = onPlayNext,
                    enabled = !episodeState.isActiveEpisode,
                    tone = EInkButtonTone.NEUTRAL,
                    minHeight = 34.dp,
                    contentPadding = btnPadding,
                    textStyle = buttonStyle,
                    modifier = Modifier.weight(1f),
                )
                EInkButton(
                    text = "Play Last",
                    onClick = onPlayLast,
                    enabled = !episodeState.isActiveEpisode,
                    tone = EInkButtonTone.NEUTRAL,
                    minHeight = 34.dp,
                    contentPadding = btnPadding,
                    textStyle = buttonStyle,
                    modifier = Modifier.weight(1f),
                )
            }
            EInkButton(
                text = "Remove",
                onClick = onRemoveFromUpNext,
                tone = EInkButtonTone.DESTRUCTIVE,
                minHeight = 34.dp,
                contentPadding = btnPadding,
                textStyle = buttonStyle,
                modifier = Modifier.fillMaxWidth(),
            )
        } else {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                EInkButton(
                    text = "Play Next",
                    onClick = onPlayNext,
                    enabled = !episodeState.isActiveEpisode,
                    tone = EInkButtonTone.NEUTRAL,
                    minHeight = 34.dp,
                    contentPadding = btnPadding,
                    textStyle = buttonStyle,
                    modifier = Modifier.weight(1f),
                )
                EInkButton(
                    text = "Play Last",
                    onClick = onPlayLast,
                    enabled = !episodeState.isActiveEpisode,
                    tone = EInkButtonTone.NEUTRAL,
                    minHeight = 34.dp,
                    contentPadding = btnPadding,
                    textStyle = buttonStyle,
                    modifier = Modifier.weight(1f),
                )
                if (episodeState.isQueued) {
                    EInkButton(
                        text = "Remove",
                        onClick = onRemoveFromUpNext,
                        tone = EInkButtonTone.DESTRUCTIVE,
                        minHeight = 34.dp,
                        contentPadding = btnPadding,
                        textStyle = buttonStyle,
                        modifier = Modifier.weight(1f),
                    )
                }
            }
        }
    }
}

@Composable
private fun EpisodeDetailSubTabToggle(
    selectedSubTab: EpisodeDetailSubTab,
    chapterCount: Int,
    onSelectSubTab: (EpisodeDetailSubTab) -> Unit,
) {
    EInkSegmentedToggle(
        options = listOf("Show Notes", "Chapters ($chapterCount)"),
        selectedIndex = if (selectedSubTab == EpisodeDetailSubTab.SHOW_NOTES) 0 else 1,
        onSelect = { idx ->
            onSelectSubTab(
                if (idx == 0) EpisodeDetailSubTab.SHOW_NOTES else EpisodeDetailSubTab.CHAPTERS,
            )
        },
        minHeight = 34.dp,
        horizontalPadding = 4.dp,
        maxLines = 1,
        textStyle = EInkTypography.caption.copy(
            fontWeight = FontWeight.Bold,
            fontFeatureSettings = "tnum",
        ),
        modifier = Modifier.fillMaxWidth(),
    )
}
