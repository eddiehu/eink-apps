package com.epod.podcasts.ui.screens

import android.graphics.Bitmap
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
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
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.epod.eink.ui.components.CheckmarkGlyph
import com.epod.eink.ui.components.DownloadArrowGlyph
import com.epod.eink.ui.components.EInkBottomTabBar
import com.epod.eink.ui.components.EInkBottomTabItem
import com.epod.eink.ui.components.EInkButton
import com.epod.eink.ui.components.EInkButtonTone
import com.epod.eink.ui.components.EInkCollapsibleChromeLayout
import com.epod.eink.ui.components.EInkDivider
import com.epod.eink.ui.components.EInkIconButton
import com.epod.eink.ui.components.EInkInlineAction
import com.epod.eink.ui.components.EInkInlineActionRow
import com.epod.eink.ui.components.EInkInlineActionState
import com.epod.eink.ui.components.EInkScrollableList
import com.epod.eink.ui.components.EInkToastBanner
import com.epod.eink.ui.components.EInkTopBar
import com.epod.eink.ui.components.EInkTopRefreshBar
import com.epod.eink.ui.components.InstantPageFlipContainer
import com.epod.eink.ui.components.LocalKompaktViewportSpec
import com.epod.eink.ui.components.PendingCircleGlyph
import com.epod.eink.ui.components.PlayPauseGlyph
import com.epod.eink.ui.components.SettingsGearGlyph
import com.epod.eink.ui.components.VerticalChevronGlyph
import com.epod.eink.ui.components.eInkClickable
import com.epod.eink.ui.components.eInkVerticalSwipe
import com.epod.eink.ui.components.isExposingTopContentPadding
import com.epod.eink.ui.components.rememberEInkInlineActionState
import com.epod.eink.ui.components.rememberEInkScrollBarCollapseState
import com.epod.eink.ui.components.rememberResponsiveScreenPadding
import com.epod.eink.ui.theme.EInkTheme
import com.epod.eink.ui.theme.EInkTypography
import com.epod.podcasts.data.DownloadStatus
import com.epod.podcasts.data.FeedEpisodeEntity
import com.epod.podcasts.data.QueuedEpisodeEntity
import com.epod.podcasts.ui.PodcastsHomeTab
import com.epod.podcasts.ui.components.EInkFormatters
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.emptyFlow

internal fun shouldUseExpandedMiniPlayerBar(
    maxWidthDp: Float,
    maxHeightDp: Float,
    isKompaktPreview: Boolean,
): Boolean {
    if (isKompaktPreview) return false
    val safeW = maxWidthDp.takeIf { it.isFinite() && it > 0f } ?: 0f
    val safeH = maxHeightDp.takeIf { it.isFinite() && it > 0f } ?: 0f
    return safeW >= 420f || safeH >= 700f
}

@Composable
fun QueueScreen(
    queue: List<QueuedEpisodeEntity>,
    nowPlayingTitle: String,
    isPlaying: Boolean,
    selectedTab: PodcastsHomeTab = PodcastsHomeTab.UP_NEXT,
    feedEpisodes: List<FeedEpisodeEntity> = emptyList(),
    isFeedLoading: Boolean = false,
    nonEInkMode: Boolean = false,
    isSyncing: Boolean = false,
    artworkBitmap: Bitmap? = null,
    nowPlayingPodcastTitle: String = "",
    playbackPositionMs: Long = 0L,
    playbackDurationMs: Long = 0L,
    nowEpochMsOverride: Long? = null,
    actionToastEvents: Flow<String> = emptyFlow(),
    onSelectTab: (PodcastsHomeTab) -> Unit = {},
    onSyncNow: () -> Unit,
    onOpenSettings: () -> Unit,
    onEpisodeClicked: (QueuedEpisodeEntity) -> Unit,
    onFeedEpisodeClicked: (FeedEpisodeEntity) -> Unit = {},
    onPlayFeedNext: (FeedEpisodeEntity) -> Unit = {},
    onPlayFeedLast: (FeedEpisodeEntity) -> Unit = {},
    onPlayUpNextNext: (QueuedEpisodeEntity) -> Unit = {},
    onPlayUpNextLast: (QueuedEpisodeEntity) -> Unit = {},
    onRemoveFromUpNext: (QueuedEpisodeEntity) -> Unit = {},
    onOpenNowPlaying: () -> Unit,
    onTogglePlayPause: () -> Unit,
    modifier: Modifier = Modifier,
    appliedHorizontalCutoutDp: Dp = 0.dp,
    inlineActionState: EInkInlineActionState = rememberEInkInlineActionState(),
) {
    val colors = EInkTheme.colors
    var feedPage by remember { mutableIntStateOf(0) }
    var queuePage by remember { mutableIntStateOf(0) }
    var feedTotalPages by remember { mutableIntStateOf(1) }
    var queueTotalPages by remember { mutableIntStateOf(1) }
    var toastNonce by remember { mutableIntStateOf(0) }
    var toastMessage by remember { mutableStateOf<String?>(null) }

    val nowPlaying = queue.firstOrNull()
    val upNextEpisodes = if (queue.size > 1) queue.drop(1) else emptyList()
    val queuedByUuid = remember(queue) { queue.associateBy { it.uuid } }

    LaunchedEffect(upNextEpisodes.isEmpty()) {
        if (upNextEpisodes.isEmpty()) {
            queueTotalPages = 1
            queuePage = 0
        }
    }
    LaunchedEffect(feedEpisodes.isEmpty()) {
        if (feedEpisodes.isEmpty()) {
            feedTotalPages = 1
            feedPage = 0
        }
    }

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

    val feedListState = rememberLazyListState()
    val queueListState = rememberLazyListState()
    val activeListNotEmpty = when (selectedTab) {
        PodcastsHomeTab.FEED -> feedEpisodes.isNotEmpty()
        PodcastsHomeTab.UP_NEXT -> nowPlaying != null && upNextEpisodes.isNotEmpty()
    }
    val useScrollableList = nonEInkMode && activeListNotEmpty
    val activeListState = if (selectedTab == PodcastsHomeTab.FEED) feedListState else queueListState
    val canScroll = remember(activeListState, useScrollableList) {
        derivedStateOf {
            useScrollableList && (activeListState.canScrollForward || activeListState.canScrollBackward)
        }
    }.value
    val activeIsNearTopState = remember(activeListState, useScrollableList) {
        derivedStateOf {
            !useScrollableList || activeListState.isExposingTopContentPadding()
        }
    }
    val barCollapseState = rememberEInkScrollBarCollapseState(
        enabled = useScrollableList,
        lockExpanded = inlineActionState.isAnyActive,
        canScroll = canScroll,
        isNearTop = { activeIsNearTopState.value },
        resetKey = selectedTab to !activeListNotEmpty,
    )

    val activePage = if (selectedTab == PodcastsHomeTab.FEED) feedPage else queuePage
    val activeTotalPages = if (selectedTab == PodcastsHomeTab.FEED) feedTotalPages else queueTotalPages
    val activeSafePage = activePage.coerceIn(0, (activeTotalPages - 1).coerceAtLeast(0))

    val feedUuids = remember(feedEpisodes) { feedEpisodes.mapTo(HashSet(feedEpisodes.size)) { it.uuid } }
    val upNextUuids = remember(upNextEpisodes) { upNextEpisodes.mapTo(HashSet(upNextEpisodes.size)) { it.uuid } }
    val activeTabItemKeys = if (selectedTab == PodcastsHomeTab.FEED) feedUuids else upNextUuids

    LaunchedEffect(selectedTab) {
        inlineActionState.dismiss()
    }
    LaunchedEffect(activeSafePage) {
        inlineActionState.dismiss()
    }
    LaunchedEffect(activeListState) {
        snapshotFlow { activeListState.isScrollInProgress }
            .distinctUntilChanged()
            .collect { scrolling ->
                if (scrolling) {
                    inlineActionState.dismiss()
                }
            }
    }
    LaunchedEffect(selectedTab, activeTabItemKeys) {
        val activeKey = inlineActionState.activeKey
        if (activeKey != null && activeKey !in activeTabItemKeys) {
            inlineActionState.dismiss()
        }
    }

    BoxWithConstraints(
        modifier = modifier
            .fillMaxSize()
            .background(colors.background),
    ) {
        val isKompaktPreview = LocalKompaktViewportSpec.current?.isActive == true
        val screenPadding = rememberResponsiveScreenPadding(
            viewportWidthDp = maxWidth,
            appliedHorizontalCutoutDp = appliedHorizontalCutoutDp,
        )
        val topBarHorizPadDp = screenPadding.topBarHorizontalDp
        val rowHorizPadDp = screenPadding.rowHorizontalDp
        val expandedMiniPlayerBar = shouldUseExpandedMiniPlayerBar(
            maxWidthDp = maxWidth.value,
            maxHeightDp = maxHeight.value,
            isKompaktPreview = isKompaktPreview,
        )

        val feedActionsFor: (FeedEpisodeEntity) -> List<EInkInlineAction> = { ep ->
            listOf(
                EInkInlineAction(
                    id = "play_now",
                    label = "Play Now",
                    tone = EInkButtonTone.PRIMARY,
                    onClick = { onFeedEpisodeClicked(ep) },
                ),
                EInkInlineAction(
                    id = "play_next",
                    label = "Play Next",
                    tone = EInkButtonTone.NEUTRAL,
                    onClick = { onPlayFeedNext(ep) },
                ),
                EInkInlineAction(
                    id = "play_last",
                    label = "Play Last",
                    tone = EInkButtonTone.NEUTRAL,
                    onClick = { onPlayFeedLast(ep) },
                ),
            )
        }

        val upNextActionsFor: (QueuedEpisodeEntity) -> List<EInkInlineAction> = { ep ->
            listOf(
                EInkInlineAction(
                    id = "play_now",
                    label = "Play Now",
                    tone = EInkButtonTone.PRIMARY,
                    onClick = { onEpisodeClicked(ep) },
                ),
                EInkInlineAction(
                    id = "play_next",
                    label = "Play Next",
                    tone = EInkButtonTone.NEUTRAL,
                    onClick = { onPlayUpNextNext(ep) },
                ),
                EInkInlineAction(
                    id = "play_last",
                    label = "Play Last",
                    tone = EInkButtonTone.NEUTRAL,
                    onClick = { onPlayUpNextLast(ep) },
                ),
                EInkInlineAction(
                    id = "remove",
                    label = "Remove",
                    tone = EInkButtonTone.DESTRUCTIVE,
                    onClick = { onRemoveFromUpNext(ep) },
                ),
            )
        }

        Column(
            modifier = Modifier.fillMaxSize(),
        ) {
            EInkCollapsibleChromeLayout(
                overlayBars = useScrollableList,
                collapseFraction = { barCollapseState.collapseFraction },
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth()
                    .nestedScroll(barCollapseState.nestedScrollConnection),
                topBar = {
                    val headerText = when (selectedTab) {
                        PodcastsHomeTab.FEED -> "Feed (${feedEpisodes.size})"
                        PodcastsHomeTab.UP_NEXT -> "Up Next (${upNextEpisodes.size})"
                    }
                    EInkTopBar(
                        horizontalPadding = topBarHorizPadDp,
                        leftContent = {
                            BasicText(
                                text = headerText,
                                style = EInkTypography.headerTitle.copy(
                                    color = colors.ink,
                                    fontFeatureSettings = "tnum",
                                ),
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.padding(start = 2.dp),
                            )
                        },
                        rightContent = {
                            if (!nonEInkMode && activeListNotEmpty && activeTotalPages > 1) {
                                EInkButton(
                                    text = "${activeSafePage + 1} / $activeTotalPages",
                                    onClick = {
                                        inlineActionState.dismiss()
                                        if (selectedTab == PodcastsHomeTab.FEED) {
                                            if (feedPage > 0) feedPage = 0
                                        } else {
                                            if (queuePage > 0) queuePage = 0
                                        }
                                    },
                                    minHeight = 32.dp,
                                    contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp),
                                    contentDescription = if (activeSafePage > 0) {
                                        "Page ${activeSafePage + 1} of $activeTotalPages, tap to return to page 1"
                                    } else {
                                        "Page 1 of $activeTotalPages"
                                    },
                                    textStyle = EInkTypography.caption.copy(
                                        fontWeight = FontWeight.Bold,
                                        fontFeatureSettings = "tnum",
                                    ),
                                )
                            }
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
                },
            ) { chromePadding, visibleTopBarBottomPx ->
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .then(
                            if (useScrollableList) {
                                Modifier
                            } else {
                                Modifier.eInkVerticalSwipe(
                                    onSwipeUp = if (nowPlaying != null) onOpenNowPlaying else null,
                                    onSwipeDown = {
                                        if (!nonEInkMode) {
                                            toastMessage = "Refreshing…"
                                            toastNonce++
                                        }
                                        onSyncNow()
                                    },
                                )
                            },
                        ),
                ) {
                    val nowEpochMs = nowEpochMsOverride ?: System.currentTimeMillis()
                    when (selectedTab) {
                        PodcastsHomeTab.FEED -> {
                            if (feedEpisodes.isEmpty()) {
                                val emptyText = if (isFeedLoading || isSyncing) {
                                    "Loading feed…"
                                } else {
                                    "No recent episodes.\nPull down to refresh."
                                }
                                CenteredBodyMessage(emptyText)
                            } else if (nonEInkMode) {
                                EInkScrollableList(
                                    items = feedEpisodes,
                                    state = feedListState,
                                    contentPadding = chromePadding,
                                    key = { _, ep -> ep.uuid },
                                    onPullToRefresh = onSyncNow,
                                    isRefreshing = isSyncing || isFeedLoading,
                                    refreshBarTopOffsetPx = visibleTopBarBottomPx,
                                    modifier = Modifier.fillMaxSize(),
                                ) { _, episode ->
                                    val isEpNowPlaying = nowPlaying?.uuid == episode.uuid
                                    val queuedMatch = queuedByUuid[episode.uuid]?.takeIf { !isEpNowPlaying }
                                    val isQueued = queuedMatch != null
                                    val effectiveEp = if (queuedMatch != null) {
                                        episode.copy(
                                            playedUpToMs = queuedMatch.playedUpToMs,
                                            durationSec = queuedMatch.durationSec.takeIf { it > 0L } ?: episode.durationSec,
                                            playingStatus = queuedMatch.playingStatus,
                                        )
                                    } else {
                                        episode
                                    }
                                    EInkInlineActionRow(
                                        itemKey = episode.uuid,
                                        state = inlineActionState,
                                        actions = feedActionsFor(episode),
                                        onClick = { onFeedEpisodeClicked(episode) },
                                        stripPadding = PaddingValues(horizontal = rowHorizPadDp, vertical = 3.dp),
                                        modifier = Modifier.fillMaxWidth(),
                                    ) {
                                        FeedEpisodeRow(
                                            episode = effectiveEp,
                                            nowEpochMs = nowEpochMs,
                                            isNowPlaying = isEpNowPlaying,
                                            isQueued = isQueued,
                                            titleMaxLines = 2,
                                            verticalPadding = 10.dp,
                                            rowGap = 3.dp,
                                            horizontalPadding = rowHorizPadDp,
                                            modifier = Modifier.fillMaxWidth(),
                                        )
                                    }
                                }
                            } else {
                                PagedEpisodeSlotList(
                                    items = feedEpisodes,
                                    currentPage = feedPage,
                                    onPageChange = { feedPage = it },
                                    onTotalPagesChanged = { feedTotalPages = it },
                                    inlineActionState = inlineActionState,
                                    rowHorizPadDp = rowHorizPadDp,
                                    itemKey = { it.uuid },
                                    actionsFor = feedActionsFor,
                                    onClickItem = onFeedEpisodeClicked,
                                ) { episode, _, titleMaxLines, verticalPadding, rowGap ->
                                    val isEpNowPlaying = nowPlaying?.uuid == episode.uuid
                                    val queuedMatch = queuedByUuid[episode.uuid]?.takeIf { !isEpNowPlaying }
                                    val isQueued = queuedMatch != null
                                    val effectiveEp = if (queuedMatch != null) {
                                        episode.copy(
                                            playedUpToMs = queuedMatch.playedUpToMs,
                                            durationSec = queuedMatch.durationSec.takeIf { it > 0L } ?: episode.durationSec,
                                            playingStatus = queuedMatch.playingStatus,
                                        )
                                    } else {
                                        episode
                                    }
                                    FeedEpisodeRow(
                                        episode = effectiveEp,
                                        nowEpochMs = nowEpochMs,
                                        isNowPlaying = isEpNowPlaying,
                                        isQueued = isQueued,
                                        titleMaxLines = titleMaxLines,
                                        verticalPadding = verticalPadding,
                                        rowGap = rowGap,
                                        horizontalPadding = rowHorizPadDp,
                                        modifier = Modifier.fillMaxSize(),
                                    )
                                }
                            }
                        }

                        PodcastsHomeTab.UP_NEXT -> {
                            if (nowPlaying == null) {
                                CenteredBodyMessage("Your Up Next queue is empty.")
                            } else if (upNextEpisodes.isEmpty()) {
                                CenteredBodyMessage("No more episodes up next.")
                            } else if (nonEInkMode) {
                                EInkScrollableList(
                                    items = upNextEpisodes,
                                    state = queueListState,
                                    contentPadding = chromePadding,
                                    key = { _, ep -> ep.uuid },
                                    onPullToRefresh = onSyncNow,
                                    isRefreshing = isSyncing,
                                    refreshBarTopOffsetPx = visibleTopBarBottomPx,
                                    modifier = Modifier.fillMaxSize(),
                                ) { index, episode ->
                                    val displayPosition = episode.queuePosition.takeIf { it > 0 } ?: (index + 1)
                                    EInkInlineActionRow(
                                        itemKey = episode.uuid,
                                        state = inlineActionState,
                                        actions = upNextActionsFor(episode),
                                        onClick = { onEpisodeClicked(episode) },
                                        stripPadding = PaddingValues(horizontal = rowHorizPadDp, vertical = 3.dp),
                                        modifier = Modifier.fillMaxWidth(),
                                    ) {
                                        QueueEpisodeRow(
                                            episode = episode,
                                            displayPosition = displayPosition,
                                            titleMaxLines = 2,
                                            verticalPadding = 10.dp,
                                            rowGap = 3.dp,
                                            horizontalPadding = rowHorizPadDp,
                                            modifier = Modifier.fillMaxWidth(),
                                        )
                                    }
                                }
                            } else {
                                PagedEpisodeSlotList(
                                    items = upNextEpisodes,
                                    currentPage = queuePage,
                                    onPageChange = { queuePage = it },
                                    onTotalPagesChanged = { queueTotalPages = it },
                                    inlineActionState = inlineActionState,
                                    rowHorizPadDp = rowHorizPadDp,
                                    itemKey = { it.uuid },
                                    actionsFor = upNextActionsFor,
                                    onClickItem = onEpisodeClicked,
                                ) { episode, globalIdx, titleMaxLines, verticalPadding, rowGap ->
                                    val displayPosition = episode.queuePosition.takeIf { it > 0 } ?: (globalIdx + 1)
                                    QueueEpisodeRow(
                                        episode = episode,
                                        displayPosition = displayPosition,
                                        titleMaxLines = titleMaxLines,
                                        verticalPadding = verticalPadding,
                                        rowGap = rowGap,
                                        horizontalPadding = rowHorizPadDp,
                                        modifier = Modifier.fillMaxSize(),
                                    )
                                }
                            }
                        }
                    }

                    if (nonEInkMode && !useScrollableList && (isSyncing || (selectedTab == PodcastsHomeTab.FEED && isFeedLoading))) {
                        EInkTopRefreshBar(
                            pullProgress = 0f,
                            isRefreshing = true,
                            modifier = Modifier.align(Alignment.TopCenter),
                        )
                    }

                    val activeToast = toastMessage
                    if (activeToast != null) {
                        EInkToastBanner(
                            text = activeToast,
                            modifier = Modifier
                                .align(Alignment.BottomCenter)
                                .padding(bottom = 12.dp),
                        )
                    }
                }
            }

            if (nowPlaying != null) {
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
                )
            }

            EInkBottomTabBar(
                tabs = listOf(
                    EInkBottomTabItem(PodcastsHomeTab.FEED, PodcastsHomeTab.FEED.label),
                    EInkBottomTabItem(PodcastsHomeTab.UP_NEXT, PodcastsHomeTab.UP_NEXT.label),
                ),
                selectedKey = selectedTab,
                onSelectTab = { tab ->
                    inlineActionState.dismiss()
                    onSelectTab(tab)
                },
            )
        }
    }
}

@Composable
private fun CenteredBodyMessage(text: String) {
    val colors = EInkTheme.colors
    Box(
        modifier = Modifier
            .fillMaxSize()
            .padding(24.dp),
        contentAlignment = Alignment.Center,
    ) {
        BasicText(
            text = text,
            style = EInkTypography.body.copy(
                color = colors.inkSecondary,
                textAlign = TextAlign.Center,
            ),
        )
    }
}

@Composable
private fun <T> PagedEpisodeSlotList(
    items: List<T>,
    currentPage: Int,
    onPageChange: (Int) -> Unit,
    onTotalPagesChanged: (Int) -> Unit,
    inlineActionState: EInkInlineActionState,
    rowHorizPadDp: Dp,
    itemKey: (T) -> Any,
    actionsFor: (T) -> List<EInkInlineAction>,
    onClickItem: (T) -> Unit,
    rowContent: @Composable (
        item: T,
        globalIdx: Int,
        titleMaxLines: Int,
        verticalPadding: Dp,
        rowGap: Dp,
    ) -> Unit,
) {
    val density = LocalDensity.current
    BoxWithConstraints(modifier = Modifier.fillMaxSize()) {
        val safeCellScale = density.fontScale.coerceAtLeast(1.0f)
        val minCellHeightDp = (57f * safeCellScale + 10.5f).dp
        val minCellHeightPx = with(density) { minCellHeightDp.roundToPx() }.coerceAtLeast(1)
        val dividerPx = with(density) { 1.dp.roundToPx() }.coerceAtLeast(1)
        val rowsPerPage = EInkFormatters.computeQueueRowsPerPage(
            availableHeightPx = constraints.maxHeight,
            minCellHeightPx = minCellHeightPx,
            dividerPx = dividerPx,
        )
        val computedTotalPages = EInkFormatters.computeUniformPageCount(
            itemCount = items.size,
            rowsPerPage = rowsPerPage,
        )

        LaunchedEffect(computedTotalPages) {
            onTotalPagesChanged(computedTotalPages)
        }
        val clampedPage = currentPage.coerceIn(0, computedTotalPages - 1)
        LaunchedEffect(currentPage, computedTotalPages) {
            if (clampedPage != currentPage) {
                onPageChange(clampedPage)
            }
        }

        val slotHeight = (maxHeight - (rowsPerPage - 1).dp) / rowsPerPage
        val textBlockHeight = with(density) { 58.sp.toDp() }
        val spareHeight = slotHeight - textBlockHeight
        val titleMaxLines = if (rowsPerPage == 1 && spareHeight < 10.dp) 1 else 2
        val verticalPadding = when {
            spareHeight >= 15.dp -> 6.dp
            spareHeight >= 12.dp -> 5.dp
            else -> 4.dp
        }
        val rowGap = if (spareHeight >= 15.dp) 3.dp else 2.dp

        InstantPageFlipContainer(
            currentPage = clampedPage,
            totalPages = computedTotalPages,
            onPageChange = onPageChange,
            modifier = Modifier.fillMaxSize(),
        ) {
            val startIdx = clampedPage * rowsPerPage
            val pageItems = items.subList(
                startIdx,
                minOf(startIdx + rowsPerPage, items.size),
            )
            Column(modifier = Modifier.fillMaxSize()) {
                for (slot in 0 until rowsPerPage) {
                    if (slot > 0) {
                        if (slot <= pageItems.size) {
                            EInkDivider(thickness = 1.dp)
                        } else {
                            Spacer(modifier = Modifier.height(1.dp))
                        }
                    }
                    val item = pageItems.getOrNull(slot)
                    if (item != null) {
                        val globalIdx = startIdx + slot
                        EInkInlineActionRow(
                            itemKey = itemKey(item),
                            state = inlineActionState,
                            actions = actionsFor(item),
                            onClick = { onClickItem(item) },
                            stripPadding = PaddingValues(horizontal = rowHorizPadDp, vertical = 3.dp),
                            modifier = Modifier
                                .weight(1f)
                                .fillMaxWidth(),
                        ) {
                            rowContent(item, globalIdx, titleMaxLines, verticalPadding, rowGap)
                        }
                    } else {
                        val emptyModifier = Modifier
                            .weight(1f)
                            .fillMaxWidth()
                            .then(
                                if (inlineActionState.isAnyActive) {
                                    val interactionSource = remember { MutableInteractionSource() }
                                    Modifier.clickable(
                                        interactionSource = interactionSource,
                                        indication = null,
                                    ) { inlineActionState.dismiss() }
                                } else {
                                    Modifier
                                },
                            )
                        Spacer(modifier = emptyModifier)
                    }
                }
            }
        }
    }
}

@Composable
private fun QueueEpisodeRow(
    episode: QueuedEpisodeEntity,
    displayPosition: Int,
    titleMaxLines: Int,
    verticalPadding: Dp,
    rowGap: Dp,
    modifier: Modifier = Modifier,
    horizontalPadding: Dp = 12.dp,
) {
    val colors = EInkTheme.colors
    val podcastLabel = episode.podcastTitle.ifBlank { "Podcast" }
    val sourceLine = "$displayPosition. $podcastLabel"

    Box(
        modifier = modifier
            .padding(horizontal = horizontalPadding, vertical = verticalPadding),
        contentAlignment = Alignment.Center,
    ) {
        Column(
            modifier = Modifier
                .widthIn(max = 680.dp)
                .fillMaxWidth(),
            verticalArrangement = Arrangement.spacedBy(rowGap, Alignment.CenterVertically),
        ) {
            BasicText(
                text = episode.title.ifBlank { "Untitled Episode" },
                style = EInkTypography.rowTitle.copy(color = colors.ink),
                maxLines = titleMaxLines,
                overflow = TextOverflow.Ellipsis,
            )
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                BasicText(
                    text = sourceLine,
                    style = EInkTypography.caption.copy(
                        color = colors.inkSecondary,
                        fontFeatureSettings = "tnum",
                    ),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    BasicText(
                        text = EInkFormatters.formatQueueEpisodeMeta(episode),
                        style = EInkTypography.caption.copy(
                            color = colors.inkSecondary,
                            fontFeatureSettings = "tnum",
                        ),
                        maxLines = 1,
                    )
                    when (episode.downloadStatus) {
                        DownloadStatus.DOWNLOADED -> CheckmarkGlyph(
                            color = colors.accent,
                            modifier = Modifier.size(11.dp),
                        )
                        DownloadStatus.DOWNLOADING -> DownloadArrowGlyph(
                            color = colors.inkSecondary,
                            modifier = Modifier.size(11.dp),
                        )
                        DownloadStatus.PENDING -> PendingCircleGlyph(
                            color = colors.inkSecondary,
                            modifier = Modifier.size(10.dp),
                        )
                        DownloadStatus.FAILED -> Unit
                    }
                }
            }
        }
    }
}

@Composable
private fun FeedEpisodeRow(
    episode: FeedEpisodeEntity,
    nowEpochMs: Long,
    isNowPlaying: Boolean,
    isQueued: Boolean,
    titleMaxLines: Int,
    verticalPadding: Dp,
    rowGap: Dp,
    modifier: Modifier = Modifier,
    horizontalPadding: Dp = 12.dp,
) {
    val colors = EInkTheme.colors
    val podcastLabel = episode.podcastTitle.ifBlank { "Podcast" }
    val metaText = EInkFormatters.formatFeedEpisodeMeta(
        episode = episode,
        nowEpochMs = nowEpochMs,
        isNowPlaying = isNowPlaying,
        isQueued = isQueued,
    )
    val metaStyle = EInkTypography.caption.copy(
        color = colors.inkSecondary,
        fontFeatureSettings = "tnum",
    )

    Box(
        modifier = modifier
            .padding(horizontal = horizontalPadding, vertical = verticalPadding),
        contentAlignment = Alignment.Center,
    ) {
        Column(
            modifier = Modifier
                .widthIn(max = 680.dp)
                .fillMaxWidth(),
            verticalArrangement = Arrangement.spacedBy(rowGap, Alignment.CenterVertically),
        ) {
            BasicText(
                text = episode.title.ifBlank { "Untitled Episode" },
                style = EInkTypography.rowTitle.copy(color = colors.ink),
                maxLines = titleMaxLines,
                overflow = TextOverflow.Ellipsis,
            )
            SourceAndMetaRow(
                source = podcastLabel,
                meta = metaText,
                style = metaStyle,
                modifier = Modifier.fillMaxWidth(),
            )
        }
    }
}

@Composable
private fun SourceAndMetaRow(
    source: String,
    meta: String,
    style: TextStyle,
    modifier: Modifier = Modifier,
) {
    val gapPx = with(LocalDensity.current) { 8.dp.roundToPx() }
    Layout(
        modifier = modifier,
        content = {
            BasicText(
                text = source,
                style = style,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            BasicText(
                text = meta,
                style = style,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        },
    ) { measurables, constraints ->
        val maxWidth = if (constraints.hasBoundedWidth) constraints.maxWidth else Int.MAX_VALUE
        val sourceMeasurable = measurables[0]
        val detailMeasurable = measurables[1]
        val detailMaxWidth = if (maxWidth == Int.MAX_VALUE) {
            Int.MAX_VALUE
        } else {
            val desiredSource = sourceMeasurable.maxIntrinsicWidth(constraints.maxHeight)
            val desiredDetail = detailMeasurable.maxIntrinsicWidth(constraints.maxHeight)
            if (desiredSource.toLong() + gapPx.toLong() + desiredDetail.toLong() <= maxWidth.toLong()) {
                (maxWidth - gapPx).coerceAtLeast(0)
            } else {
                val minSourceShare = minOf(desiredSource, (maxWidth * 0.42f).toInt())
                (maxWidth - minSourceShare - gapPx).coerceAtLeast(0)
            }
        }
        val detailPlaceable = detailMeasurable.measure(
            constraints.copy(minWidth = 0, maxWidth = detailMaxWidth),
        )
        val sourceMaxWidth = if (maxWidth == Int.MAX_VALUE) {
            Int.MAX_VALUE
        } else {
            (maxWidth - detailPlaceable.width - gapPx).coerceAtLeast(0)
        }
        val sourcePlaceable = sourceMeasurable.measure(
            constraints.copy(minWidth = 0, maxWidth = sourceMaxWidth),
        )
        val width = if (maxWidth == Int.MAX_VALUE) {
            (sourcePlaceable.width + gapPx + detailPlaceable.width).coerceAtLeast(constraints.minWidth)
        } else {
            maxWidth.coerceIn(constraints.minWidth, maxWidth)
        }
        val height = maxOf(sourcePlaceable.height, detailPlaceable.height).coerceIn(
            constraints.minHeight,
            constraints.maxHeight,
        )
        layout(width, height) {
            sourcePlaceable.placeRelative(0, (height - sourcePlaceable.height) / 2)
            val detailX = (width - detailPlaceable.width).coerceAtLeast(sourcePlaceable.width + gapPx)
            detailPlaceable.placeRelative(detailX, (height - detailPlaceable.height) / 2)
        }
    }
}

@Composable
private fun PinnedNowPlayingBar(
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
) {
    val colors = EInkTheme.colors
    val style = EInkTheme.style
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .background(colors.surface)
            .eInkVerticalSwipe(
                threshold = 36.dp,
                onSwipeUp = onOpenNowPlaying,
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
