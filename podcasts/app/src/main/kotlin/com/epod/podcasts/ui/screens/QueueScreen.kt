package com.epod.podcasts.ui.screens

import android.graphics.Bitmap
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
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
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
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
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.epod.eink.ui.components.EInkAnimatedBottomSheet
import com.epod.eink.ui.components.EInkBottomTabBar
import com.epod.eink.ui.components.EInkBottomTabItem
import com.epod.eink.ui.components.EInkButton
import com.epod.eink.ui.components.EInkCollapsibleChromeLayout
import com.epod.eink.ui.components.EInkDivider
import com.epod.eink.ui.components.EInkFloatingNavPill
import com.epod.eink.ui.components.EInkIconButton
import com.epod.eink.ui.components.EInkInlineAction
import com.epod.eink.ui.components.EInkInlineActionState
import com.epod.eink.ui.components.EInkPickerHost
import com.epod.eink.ui.components.EInkScrollableList
import com.epod.eink.ui.components.EInkSwipeActionRow
import com.epod.eink.ui.components.EInkSwipeActionSpec
import com.epod.eink.ui.components.EInkToastHost
import com.epod.eink.ui.components.EInkTopBar
import com.epod.eink.ui.components.EInkTopRefreshBar
import com.epod.eink.ui.components.FeedGlyph
import com.epod.eink.ui.components.LocalKompaktViewportSpec
import com.epod.eink.ui.components.PodcastsGlyph
import com.epod.eink.ui.components.SettingsGearGlyph
import com.epod.eink.ui.components.SlidersGlyph
import com.epod.eink.ui.components.UpNextQueueGlyph
import com.epod.eink.ui.components.VerticalChevronGlyph
import com.epod.eink.ui.components.eInkCombinedClickable
import com.epod.eink.ui.components.eInkVerticalSwipe
import com.epod.eink.ui.components.isExposingTopContentPadding
import com.epod.eink.ui.components.rememberEInkInlineActionState
import com.epod.eink.ui.components.rememberEInkPickerState
import com.epod.eink.ui.components.rememberEInkScrollBarCollapseState
import com.epod.eink.ui.components.rememberResponsiveScreenPadding
import com.epod.eink.ui.components.shouldUseFloatingBottomNavPill
import com.epod.eink.ui.theme.EInkTheme
import com.epod.eink.ui.theme.EInkTypography
import com.epod.eink.ui.theme.LocalEInkAnimationsEnabled
import com.epod.podcasts.data.FeedEpisodeEntity
import com.epod.podcasts.data.PodcastsLayoutMode
import com.epod.podcasts.data.PodcastsSortOrder
import com.epod.podcasts.data.QueuedEpisodeEntity
import com.epod.podcasts.data.SubscribedPodcastEntity
import com.epod.podcasts.ui.PodcastsHomeTab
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
    isFeedLoadingMore: Boolean = false,
    canLoadMoreFeed: Boolean = false,
    feedBackfillError: String? = null,
    subscribedPodcasts: List<SubscribedPodcastEntity> = emptyList(),
    isPodcastsSyncing: Boolean = false,
    podcastsLayoutMode: PodcastsLayoutMode = PodcastsLayoutMode.GRID_3,
    podcastsSortOrder: PodcastsSortOrder = PodcastsSortOrder.ALPHABETICAL,
    podcastsShowTitles: Boolean = true,
    nonEInkMode: Boolean = false,
    isSyncing: Boolean = false,
    artworkBitmap: Bitmap? = null,
    nowPlayingPodcastTitle: String = "",
    playbackPositionMs: Long = 0L,
    playbackDurationMs: Long = 0L,
    nowEpochMsOverride: Long? = null,
    actionToastEvents: Flow<String> = emptyFlow(),
    cachedThumbnailLookup: (String) -> Bitmap? = { null },
    thumbnailLoader: suspend (String, String?) -> Bitmap? = { _, _ -> null },
    artworkVersion: Long = 0L,
    onSelectTab: (PodcastsHomeTab) -> Unit = {},
    onSyncNow: () -> Unit,
    onOpenSettings: () -> Unit,
    onPodcastClicked: (SubscribedPodcastEntity) -> Unit = {},
    onSetPodcastsLayoutMode: (PodcastsLayoutMode) -> Unit = {},
    onSetPodcastsSortOrder: (PodcastsSortOrder) -> Unit = {},
    onSetPodcastsShowTitles: (Boolean) -> Unit = {},
    onEpisodeClicked: (QueuedEpisodeEntity) -> Unit,
    onFeedEpisodeClicked: (FeedEpisodeEntity) -> Unit = {},
    onLoadMoreFeed: () -> Unit = {},
    onRetryLoadMoreFeed: () -> Unit = {},
    onPlayQueueEpisodeNow: (QueuedEpisodeEntity) -> Unit = {},
    onPlayFeedEpisodeNow: (FeedEpisodeEntity) -> Unit = {},
    onPlayFeedNext: (FeedEpisodeEntity) -> Unit = {},
    onPlayFeedLast: (FeedEpisodeEntity) -> Unit = {},
    onPlayUpNextNext: (QueuedEpisodeEntity) -> Unit = {},
    onPlayUpNextLast: (QueuedEpisodeEntity) -> Unit = {},
    onRemoveFromUpNext: (QueuedEpisodeEntity) -> Unit = {},
    onMoveUpNextEpisodeBy: (QueuedEpisodeEntity, Int) -> Unit = { _, _ -> },
    onReorderUpNext: (orderedTailUuids: List<String>, expectedHeadUuid: String?) -> Unit = { _, _ -> },
    onOpenNowPlaying: () -> Unit,
    onTogglePlayPause: () -> Unit,
    modifier: Modifier = Modifier,
    appliedHorizontalCutoutDp: Dp = 0.dp,
    inlineActionState: EInkInlineActionState = rememberEInkInlineActionState(),
    pinnedBarModifier: Modifier = Modifier,
) {
    val colors = EInkTheme.colors
    val pickerState = rememberEInkPickerState()
    var showSortSheet by remember { mutableStateOf(false) }

    var podcastsPage by remember { mutableIntStateOf(0) }
    var feedPage by remember { mutableIntStateOf(0) }
    var queuePage by remember { mutableIntStateOf(0) }
    var podcastsTotalPages by remember { mutableIntStateOf(1) }
    var feedTotalPages by remember { mutableIntStateOf(1) }
    var queueTotalPages by remember { mutableIntStateOf(1) }
    var queueRowsPerPage by remember { mutableIntStateOf(5) }
    val toastState = rememberActionToastMessage(actionToastEvents)

    val nowPlaying = queue.firstOrNull()
    val upNextEpisodes = remember(queue) { if (queue.size > 1) queue.drop(1) else emptyList() }
    val queuedByUuid = remember(queue) { queue.associateBy { it.uuid } }
    val tabs = remember {
        listOf(
            EInkBottomTabItem(
                key = PodcastsHomeTab.PODCASTS,
                label = PodcastsHomeTab.PODCASTS.label,
                icon = { color, mod -> PodcastsGlyph(color = color, modifier = mod) },
            ),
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

    LaunchedEffect(showSortSheet) {
        if (!showSortSheet) {
            pickerState.dismiss()
        }
    }
    LaunchedEffect(selectedTab) {
        inlineActionState.dismiss()
        if (selectedTab != PodcastsHomeTab.PODCASTS) {
            showSortSheet = false
        }
    }
    LaunchedEffect(podcastsLayoutMode, podcastsSortOrder, podcastsShowTitles) {
        podcastsPage = 0
    }
    LaunchedEffect(subscribedPodcasts.isEmpty()) {
        if (subscribedPodcasts.isEmpty()) {
            podcastsTotalPages = 1
            podcastsPage = 0
        }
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
    LaunchedEffect(nonEInkMode, selectedTab, feedBackfillError) {
        if (!nonEInkMode && selectedTab == PodcastsHomeTab.FEED && !feedBackfillError.isNullOrBlank()) {
            toastState.show(feedBackfillError)
        }
    }

    val podcastsListState = rememberLazyListState()
    val podcastsGridState = rememberLazyGridState()
    val feedListState = rememberLazyListState()
    val queueListState = rememberLazyListState()

    val activeListNotEmpty = when (selectedTab) {
        PodcastsHomeTab.PODCASTS -> subscribedPodcasts.isNotEmpty()
        PodcastsHomeTab.FEED -> feedEpisodes.isNotEmpty()
        PodcastsHomeTab.UP_NEXT -> nowPlaying != null && upNextEpisodes.isNotEmpty()
    }
    val useScrollableList = nonEInkMode && activeListNotEmpty
    val isPodcastsGridActive = selectedTab == PodcastsHomeTab.PODCASTS && podcastsLayoutMode != PodcastsLayoutMode.LIST
    val activeListState: LazyListState = when (selectedTab) {
        PodcastsHomeTab.PODCASTS -> podcastsListState
        PodcastsHomeTab.FEED -> feedListState
        PodcastsHomeTab.UP_NEXT -> queueListState
    }
    val canScroll = remember(activeListState, podcastsGridState, isPodcastsGridActive, useScrollableList) {
        derivedStateOf {
            if (!useScrollableList) {
                false
            } else if (isPodcastsGridActive) {
                podcastsGridState.canScrollForward || podcastsGridState.canScrollBackward
            } else {
                activeListState.canScrollForward || activeListState.canScrollBackward
            }
        }
    }.value
    val activeIsNearTopState = remember(activeListState, podcastsGridState, isPodcastsGridActive, useScrollableList) {
        derivedStateOf {
            when {
                !useScrollableList -> true
                isPodcastsGridActive -> podcastsGridState.isExposingTopContentPadding()
                else -> activeListState.isExposingTopContentPadding()
            }
        }
    }
    val barCollapseState = rememberEInkScrollBarCollapseState(
        enabled = useScrollableList,
        lockExpanded = inlineActionState.isAnyActive,
        canScroll = canScroll,
        isNearTop = { activeIsNearTopState.value },
        resetKey = Triple(selectedTab, !activeListNotEmpty, podcastsLayoutMode),
    )

    val activePage = when (selectedTab) {
        PodcastsHomeTab.PODCASTS -> podcastsPage
        PodcastsHomeTab.FEED -> feedPage
        PodcastsHomeTab.UP_NEXT -> queuePage
    }
    val activeTotalPages = when (selectedTab) {
        PodcastsHomeTab.PODCASTS -> podcastsTotalPages
        PodcastsHomeTab.FEED -> feedTotalPages
        PodcastsHomeTab.UP_NEXT -> queueTotalPages
    }
    val activeSafePage = activePage.coerceIn(0, (activeTotalPages - 1).coerceAtLeast(0))

    val feedUuids = remember(feedEpisodes) { feedEpisodes.mapTo(HashSet(feedEpisodes.size)) { it.uuid } }
    val upNextUuids = remember(upNextEpisodes) { upNextEpisodes.mapTo(HashSet(upNextEpisodes.size)) { it.uuid } }
    val activeTabItemKeys = when (selectedTab) {
        PodcastsHomeTab.PODCASTS -> emptySet()
        PodcastsHomeTab.FEED -> feedUuids
        PodcastsHomeTab.UP_NEXT -> upNextUuids
    }

    // Keep open inline strip following its episode across pages when reordered via +/-1
    LaunchedEffect(selectedTab, upNextEpisodes, queueRowsPerPage, nonEInkMode) {
        if (selectedTab != PodcastsHomeTab.UP_NEXT || nonEInkMode) return@LaunchedEffect
        val activeUuid = inlineActionState.activeKey as? String ?: return@LaunchedEffect
        val activeIdx = upNextEpisodes.indexOfFirst { it.uuid == activeUuid }
        if (activeIdx >= 0) {
            val targetPage = activeIdx / queueRowsPerPage.coerceAtLeast(1)
            if (targetPage != queuePage) {
                queuePage = targetPage
            }
        }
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

    val dragState = rememberUpNextDragReorderState(
        nowPlayingUuid = nowPlaying?.uuid,
        upNextEpisodes = upNextEpisodes,
        nonEInkMode = nonEInkMode,
        selectedTab = selectedTab,
        queueListState = queueListState,
    )

    val effectiveUpNextOrder = dragState.workingOrderUuids ?: dragState.optimisticOrderUuids
    val displayedUpNextEpisodes = remember(upNextEpisodes, effectiveUpNextOrder) {
        if (effectiveUpNextOrder == null || effectiveUpNextOrder.size != upNextEpisodes.size) {
            upNextEpisodes
        } else {
            val byUuid = upNextEpisodes.associateBy { it.uuid }
            val reordered = effectiveUpNextOrder.mapNotNull { byUuid[it] }
            if (reordered.size == upNextEpisodes.size) reordered else upNextEpisodes
        }
    }

    EInkPickerHost(
        pickerState = pickerState,
        modifier = modifier.fillMaxSize(),
    ) {
        BoxWithConstraints(
            modifier = Modifier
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
                            PodcastsHomeTab.PODCASTS -> "Podcasts (${subscribedPodcasts.size})"
                            PodcastsHomeTab.FEED -> "Feed"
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
                                if (selectedTab == PodcastsHomeTab.PODCASTS) {
                                    EInkIconButton(
                                        contentDescription = "Podcasts View & Sort",
                                        onClick = { showSortSheet = true },
                                        buttonSize = 32.dp,
                                        modifier = Modifier.size(32.dp),
                                    ) { fgColor ->
                                        SlidersGlyph(
                                            color = fgColor,
                                            modifier = Modifier.size(17.dp),
                                        )
                                    }
                                }
                                if (!nonEInkMode && activeListNotEmpty && activeTotalPages > 1) {
                                    val isFeedTab = selectedTab == PodcastsHomeTab.FEED
                                    val pageText = if (isFeedTab) {
                                        "Page ${activeSafePage + 1}"
                                    } else {
                                        "${activeSafePage + 1} / $activeTotalPages"
                                    }
                                    val pageContentDesc = if (isFeedTab) {
                                        if (activeSafePage > 0) {
                                            "Page ${activeSafePage + 1}, tap to return to page 1"
                                        } else {
                                            "Page 1"
                                        }
                                    } else {
                                        if (activeSafePage > 0) {
                                            "Page ${activeSafePage + 1} of $activeTotalPages, tap to return to page 1"
                                        } else {
                                            "Page 1 of $activeTotalPages"
                                        }
                                    }
                                    EInkButton(
                                        text = pageText,
                                        onClick = {
                                            inlineActionState.dismiss()
                                            when (selectedTab) {
                                                PodcastsHomeTab.PODCASTS -> if (podcastsPage > 0) podcastsPage = 0
                                                PodcastsHomeTab.FEED -> if (feedPage > 0) feedPage = 0
                                                PodcastsHomeTab.UP_NEXT -> if (queuePage > 0) queuePage = 0
                                            }
                                        },
                                        minHeight = 32.dp,
                                        contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp),
                                        contentDescription = pageContentDesc,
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
                                                toastState.show("Refreshing…")
                                            }
                                            onSyncNow()
                                        },
                                    )
                                },
                            ),
                    ) {
                        val nowEpochMs = currentMinuteBucketEpochMs(nowEpochMsOverride)
                        when (selectedTab) {
                            PodcastsHomeTab.PODCASTS -> {
                                PodcastsGridTab(
                                    podcasts = subscribedPodcasts,
                                    layoutMode = podcastsLayoutMode,
                                    showTitles = podcastsShowTitles,
                                    nonEInkMode = nonEInkMode,
                                    isRefreshing = isPodcastsSyncing || isSyncing,
                                    listState = podcastsListState,
                                    gridState = podcastsGridState,
                                    chromePadding = chromePadding,
                                    visibleTopBarBottomPx = visibleTopBarBottomPx,
                                    rowHorizontalPadding = rowHorizPadDp,
                                    currentPage = podcastsPage,
                                    onPageChange = { podcastsPage = it },
                                    onTotalPagesChanged = { podcastsTotalPages = it },
                                    onSyncNow = onSyncNow,
                                    onPodcastClicked = onPodcastClicked,
                                    cachedThumbnailLookup = cachedThumbnailLookup,
                                    thumbnailLoader = thumbnailLoader,
                                    artworkVersion = artworkVersion,
                                )
                            }

                            PodcastsHomeTab.FEED -> {
                                if (feedEpisodes.isEmpty()) {
                                    val emptyText = if (isFeedLoading || isSyncing) {
                                        "Loading feed…"
                                    } else {
                                        "No recent episodes.\nPull down to refresh."
                                    }
                                    CenteredBodyMessage(emptyText)
                                } else {
                                    val feedFooterContent: (@Composable () -> Unit)? = when {
                                        isFeedLoadingMore -> {
                                            {
                                                Box(
                                                    modifier = Modifier
                                                        .fillMaxWidth()
                                                        .padding(horizontal = rowHorizPadDp, vertical = 14.dp),
                                                    contentAlignment = Alignment.Center,
                                                ) {
                                                    BasicText(
                                                        text = "Loading older episodes…",
                                                        style = EInkTypography.caption.copy(
                                                            color = colors.inkSecondary,
                                                            textAlign = TextAlign.Center,
                                                        ),
                                                    )
                                                }
                                            }
                                        }
                                        feedBackfillError != null -> {
                                            {
                                                Column(
                                                    modifier = Modifier
                                                        .fillMaxWidth()
                                                        .padding(horizontal = rowHorizPadDp, vertical = 12.dp),
                                                    horizontalAlignment = Alignment.CenterHorizontally,
                                                    verticalArrangement = Arrangement.spacedBy(8.dp),
                                                ) {
                                                    BasicText(
                                                        text = feedBackfillError,
                                                        style = EInkTypography.caption.copy(
                                                            color = colors.inkSecondary,
                                                            textAlign = TextAlign.Center,
                                                        ),
                                                    )
                                                    EInkButton(
                                                        text = "Retry",
                                                        onClick = onRetryLoadMoreFeed,
                                                        minHeight = 32.dp,
                                                        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 4.dp),
                                                    )
                                                }
                                            }
                                        }
                                        else -> null
                                    }
                                    val feedOnSwipePastEnd: (() -> Unit)? = if (!nonEInkMode && !isFeedLoadingMore) {
                                        when {
                                            feedBackfillError != null -> {
                                                {
                                                    inlineActionState.dismiss()
                                                    onRetryLoadMoreFeed()
                                                }
                                            }
                                            canLoadMoreFeed -> {
                                                {
                                                    inlineActionState.dismiss()
                                                    onLoadMoreFeed()
                                                }
                                            }
                                            else -> null
                                        }
                                    } else {
                                        null
                                    }
                                    HomeEpisodeTabList(
                                        items = feedEpisodes,
                                        nonEInkMode = nonEInkMode,
                                        listState = feedListState,
                                        chromePadding = chromePadding,
                                        isRefreshing = isSyncing || isFeedLoading,
                                        visibleTopBarBottomPx = visibleTopBarBottomPx,
                                        currentPage = feedPage,
                                        onPageChange = { feedPage = it },
                                        onUserPageFlip = { nextPage ->
                                            inlineActionState.dismiss()
                                            if (canLoadMoreFeed &&
                                                !isFeedLoadingMore &&
                                                feedBackfillError == null &&
                                                nextPage > feedPage &&
                                                nextPage >= (feedTotalPages - 2).coerceAtLeast(1)
                                            ) {
                                                onLoadMoreFeed()
                                            }
                                        },
                                        onSwipePastEnd = feedOnSwipePastEnd,
                                        onTotalPagesChanged = { feedTotalPages = it },
                                        inlineActionState = inlineActionState,
                                        onSyncNow = onSyncNow,
                                        onNearEnd = if (canLoadMoreFeed && !isFeedLoadingMore && feedBackfillError == null) {
                                            onLoadMoreFeed
                                        } else {
                                            null
                                        },
                                        nearEndThreshold = 5,
                                        isLoadingMore = isFeedLoadingMore,
                                        footerContent = feedFooterContent,
                                        itemKey = { it.uuid },
                                        actionsFor = { episode ->
                                            remember(episode, onPlayFeedEpisodeNow, onPlayFeedNext, onPlayFeedLast) {
                                                buildEpisodePlayActions(
                                                    onPlayNow = { onPlayFeedEpisodeNow(episode) },
                                                    onPlayNext = { onPlayFeedNext(episode) },
                                                    onPlayLast = { onPlayFeedLast(episode) },
                                                )
                                            }
                                        },
                                        swipeActionsFor = { episode ->
                                            remember(episode, onPlayFeedNext, onPlayFeedLast) {
                                                val actions = buildEpisodePlayActions(
                                                    onPlayNext = { onPlayFeedNext(episode) },
                                                    onPlayLast = { onPlayFeedLast(episode) },
                                                )
                                                EInkSwipeActionSpec(
                                                    startPrimary = actions[0],
                                                    startSecondary = actions[1],
                                                )
                                            }
                                        },
                                        onLongClickItem = { episode -> onPlayFeedEpisodeNow(episode) },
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
                                            nonEInkMode = nonEInkMode,
                                            cachedThumbnailLookup = cachedThumbnailLookup,
                                            thumbnailLoader = thumbnailLoader,
                                            artworkVersion = artworkVersion,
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
                                    val showDragHandles = nonEInkMode && displayedUpNextEpisodes.size >= 2

                                    HomeEpisodeTabList(
                                        items = displayedUpNextEpisodes,
                                        nonEInkMode = nonEInkMode,
                                        listState = queueListState,
                                        chromePadding = chromePadding,
                                        isRefreshing = isSyncing,
                                        visibleTopBarBottomPx = visibleTopBarBottomPx,
                                        currentPage = queuePage,
                                        onPageChange = { queuePage = it },
                                        onUserPageFlip = { inlineActionState.dismiss() },
                                        onTotalPagesChanged = { queueTotalPages = it },
                                        onRowsPerPageChanged = { queueRowsPerPage = it },
                                        inlineActionState = inlineActionState,
                                        onSyncNow = onSyncNow,
                                        itemKey = { it.uuid },
                                        itemModifier = if (nonEInkMode) {
                                            { _, episode ->
                                                upNextDraggingItemModifier(
                                                    episodeUuid = episode.uuid,
                                                    dragState = dragState,
                                                    queueListState = queueListState,
                                                )
                                            }
                                        } else {
                                            null
                                        },
                                        suppressItemAnimationForKey = if (nonEInkMode) {
                                            { key -> key == dragState.draggingUuid }
                                        } else {
                                            null
                                        },
                                        leadingStripWidthDp = 40f,
                                        leadingStripFor = { episode, globalIdx ->
                                            UpNextReorderLeadingStrip(
                                                canMoveUp = globalIdx > 0,
                                                canMoveDown = globalIdx < upNextEpisodes.lastIndex,
                                                onMoveUp = { onMoveUpNextEpisodeBy(episode, -1) },
                                                onMoveDown = { onMoveUpNextEpisodeBy(episode, 1) },
                                                onLongPressUp = {
                                                    inlineActionState.dismiss()
                                                    onPlayUpNextNext(episode)
                                                },
                                                onLongPressDown = {
                                                    inlineActionState.dismiss()
                                                    onPlayUpNextLast(episode)
                                                },
                                            )
                                        },
                                        actionsFor = { episode ->
                                            remember(
                                                episode,
                                                onPlayQueueEpisodeNow,
                                                onRemoveFromUpNext,
                                            ) {
                                                buildEpisodePlayActions(
                                                    onPlayNow = { onPlayQueueEpisodeNow(episode) },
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
                                                val actions = buildEpisodePlayActions(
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
                                        onLongClickItem = { episode -> onPlayQueueEpisodeNow(episode) },
                                        onClickItem = onEpisodeClicked,
                                    ) { episode, idx, titleMaxLines, verticalPadding, rowGap, rowModifier ->
                                        val isReorderPreview = dragState.draggingUuid != null ||
                                            dragState.optimisticOrderUuids != null
                                        val displayPosition = if (isReorderPreview) {
                                            idx + 1
                                        } else {
                                            episode.queuePosition.takeIf { it > 0 } ?: (idx + 1)
                                        }
                                        val dragHandle: (@Composable () -> Unit)? = if (showDragHandles) {
                                            {
                                                UpNextDragHandle(
                                                    episode = episode,
                                                    displayedUpNextEpisodes = displayedUpNextEpisodes,
                                                    nowPlayingUuid = nowPlaying.uuid,
                                                    dragState = dragState,
                                                    queueListState = queueListState,
                                                    onReorderUpNext = onReorderUpNext,
                                                    episodeIndex = idx,
                                                    onMoveUpNextEpisodeBy = onMoveUpNextEpisodeBy,
                                                )
                                            }
                                        } else {
                                            null
                                        }
                                        QueueEpisodeRow(
                                            episode = episode,
                                            displayPosition = displayPosition,
                                            titleMaxLines = titleMaxLines,
                                            verticalPadding = verticalPadding,
                                            rowGap = rowGap,
                                            horizontalPadding = rowHorizPadDp,
                                            dragHandleContent = dragHandle,
                                            modifier = rowModifier,
                                        )
                                    }
                                }
                            }
                        }

                        if (nonEInkMode &&
                            !useScrollableList &&
                            (isSyncing ||
                                (selectedTab == PodcastsHomeTab.FEED && isFeedLoading) ||
                                (selectedTab == PodcastsHomeTab.PODCASTS && isPodcastsSyncing))
                        ) {
                            EInkTopRefreshBar(
                                pullProgress = 0f,
                                isRefreshing = true,
                                modifier = Modifier.align(Alignment.TopCenter),
                            )
                        }

                        EInkToastHost(
                            message = toastState.message,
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

            EInkAnimatedBottomSheet(
                visible = showSortSheet && selectedTab == PodcastsHomeTab.PODCASTS,
                onDismiss = { showSortSheet = false },
            ) {
                PodcastsSortAndViewSheet(
                    sortOrder = podcastsSortOrder,
                    layoutMode = podcastsLayoutMode,
                    showTitles = podcastsShowTitles,
                    onSelectSortOrder = onSetPodcastsSortOrder,
                    onSelectLayoutMode = onSetPodcastsLayoutMode,
                    onSetShowTitles = onSetPodcastsShowTitles,
                    onDismiss = { showSortSheet = false },
                    hostedInSheet = true,
                )
            }
        }
    }
}

@Composable
private fun UpNextReorderLeadingStrip(
    canMoveUp: Boolean,
    canMoveDown: Boolean,
    onMoveUp: () -> Unit,
    onMoveDown: () -> Unit,
    onLongPressUp: () -> Unit,
    onLongPressDown: () -> Unit,
) {
    val colors = EInkTheme.colors
    val haptic = LocalHapticFeedback.current
    Column(modifier = Modifier.fillMaxSize()) {
        Box(
            modifier = Modifier
                .weight(1f)
                .fillMaxWidth()
                .eInkCombinedClickable(
                    enabled = canMoveUp,
                    contentDescription = "Move Up",
                    onLongClickLabel = if (canMoveUp) "Move to Play Next" else null,
                    onLongClick = if (canMoveUp) {
                        {
                            haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                            onLongPressUp()
                        }
                    } else {
                        null
                    },
                    onClick = onMoveUp,
                ),
            contentAlignment = Alignment.Center,
        ) {
            if (canMoveUp) {
                VerticalChevronGlyph(
                    color = colors.ink,
                    directionDown = false,
                    modifier = Modifier.size(14.dp),
                )
            }
        }
        EInkDivider(thickness = 1.dp)
        Box(
            modifier = Modifier
                .weight(1f)
                .fillMaxWidth()
                .eInkCombinedClickable(
                    enabled = canMoveDown,
                    contentDescription = "Move Down",
                    onLongClickLabel = if (canMoveDown) "Move to Play Last" else null,
                    onLongClick = if (canMoveDown) {
                        {
                            haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                            onLongPressDown()
                        }
                    } else {
                        null
                    },
                    onClick = onMoveDown,
                ),
            contentAlignment = Alignment.Center,
        ) {
            if (canMoveDown) {
                VerticalChevronGlyph(
                    color = colors.ink,
                    directionDown = true,
                    modifier = Modifier.size(14.dp),
                )
            }
        }
    }
}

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
    onUserPageFlip: (Int) -> Unit,
    onTotalPagesChanged: (Int) -> Unit,
    inlineActionState: EInkInlineActionState,
    onSyncNow: () -> Unit,
    itemKey: (T) -> Any,
    actionsFor: @Composable (T) -> List<EInkInlineAction>,
    swipeActionsFor: @Composable (T) -> EInkSwipeActionSpec,
    onLongClickItem: (T) -> Unit,
    onClickItem: (T) -> Unit,
    onRowsPerPageChanged: ((Int) -> Unit)? = null,
    onSwipePastEnd: (() -> Unit)? = null,
    itemModifier: ((index: Int, item: T) -> Modifier)? = null,
    suppressItemAnimationForKey: ((Any) -> Boolean)? = null,
    leadingStripWidthDp: Float = 0f,
    leadingStripFor: (@Composable BoxScope.(item: T, globalIdx: Int) -> Unit)? = null,
    onNearEnd: (() -> Unit)? = null,
    nearEndThreshold: Int = 5,
    isLoadingMore: Boolean = false,
    footerContent: (@Composable () -> Unit)? = null,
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
            itemModifier = itemModifier,
            suppressItemAnimationForKey = suppressItemAnimationForKey,
            onPullToRefresh = onSyncNow,
            isRefreshing = isRefreshing,
            refreshBarTopOffsetPx = visibleTopBarBottomPx,
            onNearEnd = onNearEnd,
            nearEndThreshold = nearEndThreshold,
            isLoadingMore = isLoadingMore,
            footerContent = footerContent,
            modifier = Modifier.fillMaxSize(),
        ) { index, item ->
            val swipeActions = swipeActionsFor(item)
            val onClick = remember(item, onClickItem) { { onClickItem(item) } }
            val onLongClick = remember(item, onLongClickItem) { { onLongClickItem(item) } }
            EInkSwipeActionRow(
                actions = swipeActions,
                onClick = onClick,
                onLongClick = onLongClick,
                onLongClickLabel = "Play Now",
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
            onUserPageFlip = onUserPageFlip,
            onTotalPagesChanged = onTotalPagesChanged,
            onRowsPerPageChanged = onRowsPerPageChanged,
            onSwipePastEnd = onSwipePastEnd,
            inlineActionState = inlineActionState,
            itemKey = itemKey,
            actionsFor = actionsFor,
            onClickItem = onClickItem,
            leadingStripWidthDp = leadingStripWidthDp,
            leadingStripFor = leadingStripFor,
        ) { item, globalIdx, titleMaxLines, verticalPadding, rowGap ->
            rowContent(item, globalIdx, titleMaxLines, verticalPadding, rowGap, Modifier.fillMaxSize())
        }
    }
}
