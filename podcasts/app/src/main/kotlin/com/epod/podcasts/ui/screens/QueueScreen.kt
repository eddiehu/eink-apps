package com.epod.podcasts.ui.screens

import android.graphics.Bitmap
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.rememberLazyListState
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
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.epod.eink.ui.components.EInkBottomTabBar
import com.epod.eink.ui.components.EInkBottomTabItem
import com.epod.eink.ui.components.EInkButton
import com.epod.eink.ui.components.EInkButtonTone
import com.epod.eink.ui.components.EInkCollapsibleChromeLayout
import com.epod.eink.ui.components.EInkFloatingNavPill
import com.epod.eink.ui.components.EInkIconButton
import com.epod.eink.ui.components.EInkInlineAction
import com.epod.eink.ui.components.EInkInlineActionState
import com.epod.eink.ui.components.EInkScrollableList
import com.epod.eink.ui.components.EInkSwipeActionRow
import com.epod.eink.ui.components.EInkSwipeActionSpec
import com.epod.eink.ui.components.EInkToastHost
import com.epod.eink.ui.components.EInkTopBar
import com.epod.eink.ui.components.EInkTopRefreshBar
import com.epod.eink.ui.components.FeedGlyph
import com.epod.eink.ui.components.LocalKompaktViewportSpec
import com.epod.eink.ui.components.QueueLastGlyph
import com.epod.eink.ui.components.QueueNextGlyph
import com.epod.eink.ui.components.SettingsGearGlyph
import com.epod.eink.ui.components.TrashGlyph
import com.epod.eink.ui.components.UpNextQueueGlyph
import com.epod.eink.ui.components.eInkVerticalSwipe
import com.epod.eink.ui.components.isExposingTopContentPadding
import com.epod.eink.ui.components.rememberEInkInlineActionState
import com.epod.eink.ui.components.rememberEInkScrollBarCollapseState
import com.epod.eink.ui.components.rememberResponsiveScreenPadding
import com.epod.eink.ui.components.shouldUseFloatingBottomNavPill
import com.epod.eink.ui.theme.EInkTheme
import com.epod.eink.ui.theme.EInkTypography
import com.epod.eink.ui.theme.LocalEInkAnimationsEnabled
import com.epod.podcasts.data.FeedEpisodeEntity
import com.epod.podcasts.data.QueuedEpisodeEntity
import com.epod.podcasts.ui.PodcastsHomeTab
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

internal fun shouldUseSideBySideBottomPills(
    viewportWidthDp: Float,
    isTonal: Boolean,
    isKompaktPreview: Boolean,
    hasNowPlaying: Boolean,
): Boolean = hasNowPlaying && shouldUseFloatingBottomNavPill(
    viewportWidthDp = viewportWidthDp,
    isTonal = isTonal,
    isKompaktPreview = isKompaktPreview,
)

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
    pinnedBarModifier: Modifier = Modifier,
) {
    val colors = EInkTheme.colors
    var feedPage by remember { mutableIntStateOf(0) }
    var queuePage by remember { mutableIntStateOf(0) }
    var feedTotalPages by remember { mutableIntStateOf(1) }
    var queueTotalPages by remember { mutableIntStateOf(1) }
    var toastNonce by remember { mutableIntStateOf(0) }
    var toastMessage by remember { mutableStateOf<String?>(null) }

    val nowPlaying = queue.firstOrNull()
    val upNextEpisodes = remember(queue) { if (queue.size > 1) queue.drop(1) else emptyList() }
    val queuedByUuid = remember(queue) { queue.associateBy { it.uuid } }
    val tabs = remember {
        listOf(
            EInkBottomTabItem(
                key = PodcastsHomeTab.FEED,
                label = PodcastsHomeTab.FEED.label,
                icon = { color, mod -> FeedGlyph(color = color, modifier = mod) },
            ),
            EInkBottomTabItem(
                key = PodcastsHomeTab.UP_NEXT,
                label = PodcastsHomeTab.UP_NEXT.label,
                icon = { color, mod -> UpNextQueueGlyph(color = color, modifier = mod) },
            ),
        )
    }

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
        val style = EInkTheme.style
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

        val useFloatingNavPill = shouldUseFloatingBottomNavPill(
            viewportWidthDp = viewportWidth.value,
            isTonal = style.isTonal,
            isKompaktPreview = isKompaktPreview,
        )
        val useSideBySideBottomPills = shouldUseSideBySideBottomPills(
            viewportWidthDp = viewportWidth.value,
            isTonal = style.isTonal,
            isKompaktPreview = isKompaktPreview,
            hasNowPlaying = nowPlaying != null,
        )
        val floatingPinnedBar = style.isTonal && nowPlaying != null && !useSideBySideBottomPills

        Column(
            modifier = Modifier.fillMaxSize(),
        ) {
            EInkCollapsibleChromeLayout(
                overlayBars = useScrollableList,
                collapseFraction = { barCollapseState.collapseFraction },
                bottomCollapseFraction = { 0f },
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth()
                    .nestedScroll(barCollapseState.nestedScrollConnection),
                bottomBar = when {
                    useSideBySideBottomPills && nowPlaying != null -> {
                        {
                            Box(
                                modifier = Modifier.fillMaxWidth(),
                                contentAlignment = Alignment.Center,
                            ) {
                                Row(
                                    modifier = Modifier
                                        .widthIn(max = 680.dp)
                                        .fillMaxWidth()
                                        .padding(horizontal = rowHorizPadDp, vertical = 10.dp),
                                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                ) {
                                    EInkFloatingNavPill(
                                        tabs = tabs,
                                        selectedKey = selectedTab,
                                        onSelectTab = { tab ->
                                            inlineActionState.dismiss()
                                            onSelectTab(tab)
                                        },
                                    )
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
                                        compactPillSideBySide = true,
                                        modifier = Modifier
                                            .weight(1f)
                                            .then(pinnedBarModifier),
                                    )
                                }
                            }
                        }
                    }

                    useFloatingNavPill -> {
                        {
                            EInkBottomTabBar(
                                tabs = tabs,
                                selectedKey = selectedTab,
                                onSelectTab = { tab ->
                                    inlineActionState.dismiss()
                                    onSelectTab(tab)
                                },
                                viewportWidthDp = viewportWidth,
                            )
                        }
                    }

                    floatingPinnedBar && nowPlaying != null -> {
                        {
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
                                modifier = pinnedBarModifier,
                            )
                        }
                    }

                    else -> null
                },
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
                val animationsEnabled = LocalEInkAnimationsEnabled.current
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .then(
                            if (useScrollableList) {
                                Modifier
                            } else {
                                Modifier.eInkVerticalSwipe(
                                    onSwipeUp = if (nowPlaying != null && !animationsEnabled) onOpenNowPlaying else null,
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
                            } else {
                                HomeEpisodeTabList(
                                    items = feedEpisodes,
                                    nonEInkMode = nonEInkMode,
                                    listState = feedListState,
                                    chromePadding = chromePadding,
                                    isRefreshing = isSyncing || isFeedLoading,
                                    visibleTopBarBottomPx = visibleTopBarBottomPx,
                                    currentPage = feedPage,
                                    onPageChange = { feedPage = it },
                                    onTotalPagesChanged = { feedTotalPages = it },
                                    inlineActionState = inlineActionState,
                                    onSyncNow = onSyncNow,
                                    itemKey = { it.uuid },
                                    actionsFor = { episode ->
                                        remember(episode, onPlayFeedNext, onPlayFeedLast) {
                                            buildFeedEpisodeActions(
                                                onPlayNext = { onPlayFeedNext(episode) },
                                                onPlayLast = { onPlayFeedLast(episode) },
                                            )
                                        }
                                    },
                                    swipeActionsFor = { episode ->
                                        remember(episode, onPlayFeedNext, onPlayFeedLast) {
                                            val actions = buildFeedEpisodeActions(
                                                onPlayNext = { onPlayFeedNext(episode) },
                                                onPlayLast = { onPlayFeedLast(episode) },
                                            )
                                            EInkSwipeActionSpec(
                                                startPrimary = actions[0],
                                                startSecondary = actions[1],
                                            )
                                        }
                                    },
                                    onClickItem = onFeedEpisodeClicked,
                                ) { episode, _, titleMaxLines, verticalPadding, rowGap, rowModifier ->
                                    val feedDisplay = remember(episode, nowPlaying?.uuid, queuedByUuid) {
                                        episode.withQueuedOverlay(nowPlaying?.uuid, queuedByUuid)
                                    }
                                    FeedEpisodeRow(
                                        episode = feedDisplay.effectiveEpisode,
                                        nowEpochMs = nowEpochMs,
                                        isNowPlaying = feedDisplay.isNowPlaying,
                                        isQueued = feedDisplay.isQueued,
                                        titleMaxLines = titleMaxLines,
                                        verticalPadding = verticalPadding,
                                        rowGap = rowGap,
                                        horizontalPadding = rowHorizPadDp,
                                        modifier = rowModifier,
                                    )
                                }
                            }
                        }

                        PodcastsHomeTab.UP_NEXT -> {
                            if (nowPlaying == null) {
                                CenteredBodyMessage("Your Up Next queue is empty.")
                            } else if (upNextEpisodes.isEmpty()) {
                                CenteredBodyMessage("No more episodes up next.")
                            } else {
                                HomeEpisodeTabList(
                                    items = upNextEpisodes,
                                    nonEInkMode = nonEInkMode,
                                    listState = queueListState,
                                    chromePadding = chromePadding,
                                    isRefreshing = isSyncing,
                                    visibleTopBarBottomPx = visibleTopBarBottomPx,
                                    currentPage = queuePage,
                                    onPageChange = { queuePage = it },
                                    onTotalPagesChanged = { queueTotalPages = it },
                                    inlineActionState = inlineActionState,
                                    onSyncNow = onSyncNow,
                                    itemKey = { it.uuid },
                                    actionsFor = { episode ->
                                        remember(
                                            episode,
                                            onPlayUpNextNext,
                                            onPlayUpNextLast,
                                            onRemoveFromUpNext,
                                        ) {
                                            buildUpNextEpisodeActions(
                                                onPlayNext = { onPlayUpNextNext(episode) },
                                                onPlayLast = { onPlayUpNextLast(episode) },
                                                onRemove = { onRemoveFromUpNext(episode) },
                                            )
                                        }
                                    },
                                    swipeActionsFor = { episode ->
                                        remember(
                                            episode,
                                            onPlayUpNextNext,
                                            onPlayUpNextLast,
                                            onRemoveFromUpNext,
                                        ) {
                                            val actions = buildUpNextEpisodeActions(
                                                onPlayNext = { onPlayUpNextNext(episode) },
                                                onPlayLast = { onPlayUpNextLast(episode) },
                                                onRemove = { onRemoveFromUpNext(episode) },
                                            )
                                            EInkSwipeActionSpec(
                                                startPrimary = actions[0],
                                                startSecondary = actions[1],
                                                endPrimary = actions[2],
                                            )
                                        }
                                    },
                                    onClickItem = onEpisodeClicked,
                                ) { episode, idx, titleMaxLines, verticalPadding, rowGap, rowModifier ->
                                    val displayPosition = episode.queuePosition.takeIf { it > 0 } ?: (idx + 1)
                                    QueueEpisodeRow(
                                        episode = episode,
                                        displayPosition = displayPosition,
                                        titleMaxLines = titleMaxLines,
                                        verticalPadding = verticalPadding,
                                        rowGap = rowGap,
                                        horizontalPadding = rowHorizPadDp,
                                        modifier = rowModifier,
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

                    EInkToastHost(
                        message = toastMessage,
                        modifier = Modifier
                            .align(Alignment.BottomCenter)
                            .padding(bottom = chromePadding.calculateBottomPadding() + 12.dp),
                    )
                }
            }

            if (!useFloatingNavPill && !floatingPinnedBar && nowPlaying != null) {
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
                    modifier = pinnedBarModifier,
                )
            }

            if (!useFloatingNavPill) {
                EInkBottomTabBar(
                    tabs = tabs,
                    selectedKey = selectedTab,
                    onSelectTab = { tab ->
                        inlineActionState.dismiss()
                        onSelectTab(tab)
                    },
                    viewportWidthDp = viewportWidth,
                )
            }
        }
    }
}

private fun buildFeedEpisodeActions(
    onPlayNext: () -> Unit,
    onPlayLast: () -> Unit,
): List<EInkInlineAction> = listOf(
    EInkInlineAction(
        id = "play_next",
        label = "Play Next",
        tone = EInkButtonTone.NEUTRAL,
        icon = { color, mod -> QueueNextGlyph(color = color, modifier = mod) },
        onClick = onPlayNext,
    ),
    EInkInlineAction(
        id = "play_last",
        label = "Play Last",
        tone = EInkButtonTone.NEUTRAL,
        icon = { color, mod -> QueueLastGlyph(color = color, modifier = mod) },
        onClick = onPlayLast,
    ),
)

private fun buildUpNextEpisodeActions(
    onPlayNext: () -> Unit,
    onPlayLast: () -> Unit,
    onRemove: () -> Unit,
): List<EInkInlineAction> = buildFeedEpisodeActions(
    onPlayNext = onPlayNext,
    onPlayLast = onPlayLast,
) + EInkInlineAction(
    id = "remove",
    label = "Remove",
    tone = EInkButtonTone.DESTRUCTIVE,
    icon = { color, mod -> TrashGlyph(color = color, modifier = mod) },
    onClick = onRemove,
)

@Composable
private fun <T> HomeEpisodeTabList(
    items: List<T>,
    nonEInkMode: Boolean,
    listState: LazyListState,
    chromePadding: PaddingValues,
    isRefreshing: Boolean,
    visibleTopBarBottomPx: () -> Int,
    currentPage: Int,
    onPageChange: (Int) -> Unit,
    onTotalPagesChanged: (Int) -> Unit,
    inlineActionState: EInkInlineActionState,
    onSyncNow: () -> Unit,
    itemKey: (T) -> Any,
    actionsFor: @Composable (T) -> List<EInkInlineAction>,
    swipeActionsFor: @Composable (T) -> EInkSwipeActionSpec,
    onClickItem: (T) -> Unit,
    rowContent: @Composable (
        item: T,
        index: Int,
        titleMaxLines: Int,
        verticalPadding: Dp,
        rowGap: Dp,
        rowModifier: Modifier,
    ) -> Unit,
) {
    if (nonEInkMode) {
        EInkScrollableList(
            items = items,
            state = listState,
            contentPadding = chromePadding,
            animateItems = true,
            key = { _, item -> itemKey(item) },
            onPullToRefresh = onSyncNow,
            isRefreshing = isRefreshing,
            refreshBarTopOffsetPx = visibleTopBarBottomPx,
            modifier = Modifier.fillMaxSize(),
        ) { index, item ->
            val swipeActions = swipeActionsFor(item)
            val onClick = remember(item, onClickItem) { { onClickItem(item) } }
            EInkSwipeActionRow(
                actions = swipeActions,
                onClick = onClick,
                modifier = Modifier.fillMaxWidth(),
            ) {
                rowContent(item, index, 2, 10.dp, 3.dp, Modifier.fillMaxWidth())
            }
        }
    } else {
        PagedEpisodeSlotList(
            items = items,
            currentPage = currentPage,
            onPageChange = onPageChange,
            onTotalPagesChanged = onTotalPagesChanged,
            inlineActionState = inlineActionState,
            itemKey = itemKey,
            actionsFor = actionsFor,
            onClickItem = onClickItem,
        ) { item, globalIdx, titleMaxLines, verticalPadding, rowGap ->
            rowContent(item, globalIdx, titleMaxLines, verticalPadding, rowGap, Modifier.fillMaxSize())
        }
    }
}
