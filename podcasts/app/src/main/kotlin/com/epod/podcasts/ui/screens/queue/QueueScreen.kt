package com.epod.podcasts.ui.screens

import android.graphics.Bitmap
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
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
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.epod.eink.ui.components.EInkBottomTabBar
import com.epod.eink.ui.components.EInkBottomTabItem
import com.epod.eink.ui.components.EInkCollapsibleChromeLayout
import com.epod.eink.ui.components.EInkInlineActionState
import com.epod.eink.ui.components.EInkPickerHost
import com.epod.eink.ui.components.EInkToastHost
import com.epod.eink.ui.components.EInkTopRefreshBar
import com.epod.eink.ui.components.FeedGlyph
import com.epod.eink.ui.components.LocalKompaktViewportSpec
import com.epod.eink.ui.components.PodcastsGlyph
import com.epod.eink.ui.components.UpNextQueueGlyph
import com.epod.eink.ui.components.eInkVerticalSwipe
import com.epod.eink.ui.components.isExposingTopContentPadding
import com.epod.eink.ui.components.rememberEInkInlineActionState
import com.epod.eink.ui.components.rememberEInkPickerState
import com.epod.eink.ui.components.rememberEInkScrollBarCollapseState
import com.epod.eink.ui.components.rememberResponsiveScreenPadding
import com.epod.eink.ui.components.shouldUseFloatingBottomNavPill
import com.epod.eink.ui.theme.EInkTheme
import com.epod.eink.ui.theme.LocalEInkAnimationsEnabled
import com.epod.podcasts.data.db.FeedEpisodeEntity
import com.epod.podcasts.data.db.PodcastsLayoutMode
import com.epod.podcasts.data.db.PodcastsSortOrder
import com.epod.podcasts.data.db.QueuedEpisodeEntity
import com.epod.podcasts.data.db.SubscribedPodcastEntity
import com.epod.podcasts.ui.PodcastsHomeTab
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.emptyFlow

@Immutable
data class QueueScreenState(
    val queue: List<QueuedEpisodeEntity>,
    val nowPlayingTitle: String,
    val isPlaying: Boolean,
    val selectedTab: PodcastsHomeTab = PodcastsHomeTab.UP_NEXT,
    val feedEpisodes: List<FeedEpisodeEntity> = emptyList(),
    val isFeedLoading: Boolean = false,
    val isFeedLoadingMore: Boolean = false,
    val canLoadMoreFeed: Boolean = false,
    val feedBackfillError: String? = null,
    val subscribedPodcasts: List<SubscribedPodcastEntity> = emptyList(),
    val isPodcastsSyncing: Boolean = false,
    val podcastsLayoutMode: PodcastsLayoutMode = PodcastsLayoutMode.GRID_3,
    val podcastsSortOrder: PodcastsSortOrder = PodcastsSortOrder.ALPHABETICAL,
    val podcastsShowTitles: Boolean = true,
    val nonEInkMode: Boolean = false,
    val isSyncing: Boolean = false,
    val artworkBitmap: Bitmap? = null,
    val nowPlayingPodcastTitle: String = "",
    val playbackPositionMs: Long = 0L,
    val playbackDurationMs: Long = 0L,
    val nowEpochMsOverride: Long? = null,
    val artworkVersion: Long = 0L,
)

@Immutable
data class QueueScreenActions(
    val onSyncNow: () -> Unit = {},
    val onOpenSettings: () -> Unit = {},
    val onEpisodeClicked: (QueuedEpisodeEntity) -> Unit = {},
    val onOpenNowPlaying: () -> Unit = {},
    val onTogglePlayPause: () -> Unit = {},
    val onSelectTab: (PodcastsHomeTab) -> Unit = {},
    val onPodcastClicked: (SubscribedPodcastEntity) -> Unit = {},
    val onSetPodcastsLayoutMode: (PodcastsLayoutMode) -> Unit = {},
    val onSetPodcastsSortOrder: (PodcastsSortOrder) -> Unit = {},
    val onSetPodcastsShowTitles: (Boolean) -> Unit = {},
    val onFeedEpisodeClicked: (FeedEpisodeEntity) -> Unit = {},
    val onLoadMoreFeed: () -> Unit = {},
    val onRetryLoadMoreFeed: () -> Unit = {},
    val onPlayQueueEpisodeNow: (QueuedEpisodeEntity) -> Unit = {},
    val onPlayFeedEpisodeNow: (FeedEpisodeEntity) -> Unit = {},
    val onPlayFeedNext: (FeedEpisodeEntity) -> Unit = {},
    val onPlayFeedLast: (FeedEpisodeEntity) -> Unit = {},
    val onPlayUpNextNext: (QueuedEpisodeEntity) -> Unit = {},
    val onPlayUpNextLast: (QueuedEpisodeEntity) -> Unit = {},
    val onRemoveFromUpNext: (QueuedEpisodeEntity) -> Unit = {},
    val onMoveUpNextEpisodeBy: (QueuedEpisodeEntity, Int) -> Unit = { _, _ -> },
    val onReorderUpNext: (orderedTailUuids: List<String>, expectedHeadUuid: String?) -> Unit = { _, _ -> },
    val cachedThumbnailLookup: (String) -> Bitmap? = { null },
    val thumbnailLoader: suspend (String, String?) -> Bitmap? = { _, _ -> null },
)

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
    state: QueueScreenState,
    actions: QueueScreenActions,
    modifier: Modifier = Modifier,
    actionToastEvents: Flow<String> = emptyFlow(),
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

    val nowPlaying = state.queue.firstOrNull()
    val upNextEpisodes = remember(state.queue) { if (state.queue.size > 1) state.queue.drop(1) else emptyList() }
    val queuedByUuid = remember(state.queue) { state.queue.associateBy { it.uuid } }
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
        if (!showSortSheet) pickerState.dismiss()
    }
    LaunchedEffect(state.selectedTab) {
        inlineActionState.dismiss()
        if (state.selectedTab != PodcastsHomeTab.PODCASTS) showSortSheet = false
    }
    LaunchedEffect(state.podcastsLayoutMode, state.podcastsSortOrder, state.podcastsShowTitles) {
        podcastsPage = 0
    }
    LaunchedEffect(state.subscribedPodcasts.isEmpty()) {
        if (state.subscribedPodcasts.isEmpty()) {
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
    LaunchedEffect(state.feedEpisodes.isEmpty()) {
        if (state.feedEpisodes.isEmpty()) {
            feedTotalPages = 1
            feedPage = 0
        }
    }
    LaunchedEffect(state.nonEInkMode, state.selectedTab, state.feedBackfillError) {
        if (!state.nonEInkMode && state.selectedTab == PodcastsHomeTab.FEED && !state.feedBackfillError.isNullOrBlank()) {
            toastState.show(state.feedBackfillError)
        }
    }

    val podcastsListState = rememberLazyListState()
    val podcastsGridState = rememberLazyGridState()
    val feedListState = rememberLazyListState()
    val queueListState = rememberLazyListState()

    val activeListNotEmpty = when (state.selectedTab) {
        PodcastsHomeTab.PODCASTS -> state.subscribedPodcasts.isNotEmpty()
        PodcastsHomeTab.FEED -> state.feedEpisodes.isNotEmpty()
        PodcastsHomeTab.UP_NEXT -> nowPlaying != null && upNextEpisodes.isNotEmpty()
    }
    val useScrollableList = state.nonEInkMode && activeListNotEmpty
    val isPodcastsGridActive = state.selectedTab == PodcastsHomeTab.PODCASTS && state.podcastsLayoutMode != PodcastsLayoutMode.LIST
    val activeListState: LazyListState = when (state.selectedTab) {
        PodcastsHomeTab.PODCASTS -> podcastsListState
        PodcastsHomeTab.FEED -> feedListState
        PodcastsHomeTab.UP_NEXT -> queueListState
    }
    val canScroll = remember(activeListState, podcastsGridState, isPodcastsGridActive, useScrollableList) {
        derivedStateOf {
            when {
                !useScrollableList -> false
                isPodcastsGridActive -> podcastsGridState.canScrollForward || podcastsGridState.canScrollBackward
                else -> activeListState.canScrollForward || activeListState.canScrollBackward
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
        resetKey = Triple(state.selectedTab, !activeListNotEmpty, state.podcastsLayoutMode),
    )

    val activePage = when (state.selectedTab) {
        PodcastsHomeTab.PODCASTS -> podcastsPage
        PodcastsHomeTab.FEED -> feedPage
        PodcastsHomeTab.UP_NEXT -> queuePage
    }
    val activeTotalPages = when (state.selectedTab) {
        PodcastsHomeTab.PODCASTS -> podcastsTotalPages
        PodcastsHomeTab.FEED -> feedTotalPages
        PodcastsHomeTab.UP_NEXT -> queueTotalPages
    }
    val activeSafePage = activePage.coerceIn(0, (activeTotalPages - 1).coerceAtLeast(0))

    val feedUuids = remember(state.feedEpisodes) { state.feedEpisodes.mapTo(HashSet(state.feedEpisodes.size)) { it.uuid } }
    val upNextUuids = remember(upNextEpisodes) { upNextEpisodes.mapTo(HashSet(upNextEpisodes.size)) { it.uuid } }
    val activeTabItemKeys = when (state.selectedTab) {
        PodcastsHomeTab.PODCASTS -> emptySet()
        PodcastsHomeTab.FEED -> feedUuids
        PodcastsHomeTab.UP_NEXT -> upNextUuids
    }

    // Keep open inline strip following its episode across pages when reordered via +/-1
    LaunchedEffect(state.selectedTab, upNextEpisodes, queueRowsPerPage, state.nonEInkMode) {
        if (state.selectedTab != PodcastsHomeTab.UP_NEXT || state.nonEInkMode) return@LaunchedEffect
        val activeUuid = inlineActionState.activeKey as? String ?: return@LaunchedEffect
        val activeIdx = upNextEpisodes.indexOfFirst { it.uuid == activeUuid }
        if (activeIdx >= 0) {
            val targetPage = activeIdx / queueRowsPerPage.coerceAtLeast(1)
            if (targetPage != queuePage) queuePage = targetPage
        }
    }

    LaunchedEffect(activeListState) {
        snapshotFlow { activeListState.isScrollInProgress }
            .distinctUntilChanged()
            .collect { scrolling ->
                if (scrolling) inlineActionState.dismiss()
            }
    }
    LaunchedEffect(state.selectedTab, activeTabItemKeys) {
        val activeKey = inlineActionState.activeKey
        if (activeKey != null && activeKey !in activeTabItemKeys) {
            inlineActionState.dismiss()
        }
    }

    val dragState = rememberUpNextDragReorderState(
        nowPlayingUuid = nowPlaying?.uuid,
        upNextEpisodes = upNextEpisodes,
        nonEInkMode = state.nonEInkMode,
        selectedTab = state.selectedTab,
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

            Column(modifier = Modifier.fillMaxSize()) {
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
                                QueueSideBySideBottomPills(
                                    tabs = tabs,
                                    selectedTab = state.selectedTab,
                                    nowPlaying = nowPlaying,
                                    nowPlayingTitle = state.nowPlayingTitle,
                                    nowPlayingPodcastTitle = state.nowPlayingPodcastTitle,
                                    artworkBitmap = state.artworkBitmap,
                                    playbackPositionMs = state.playbackPositionMs,
                                    playbackDurationMs = state.playbackDurationMs,
                                    isPlaying = state.isPlaying,
                                    expandedMiniPlayerBar = expandedMiniPlayerBar,
                                    rowHorizPadDp = rowHorizPadDp,
                                    inlineActionState = inlineActionState,
                                    pinnedBarModifier = pinnedBarModifier,
                                    onSelectTab = actions.onSelectTab,
                                    onOpenNowPlaying = actions.onOpenNowPlaying,
                                    onTogglePlayPause = actions.onTogglePlayPause,
                                )
                            }
                        }

                        useFloatingNavPill -> {
                            {
                                EInkBottomTabBar(
                                    tabs = tabs,
                                    selectedKey = state.selectedTab,
                                    onSelectTab = { tab ->
                                        inlineActionState.dismiss()
                                        actions.onSelectTab(tab)
                                    },
                                    viewportWidthDp = viewportWidth,
                                )
                            }
                        }

                        floatingPinnedBar && nowPlaying != null -> {
                            {
                                PinnedNowPlayingBar(
                                    episodeTitle = state.nowPlayingTitle.ifBlank { nowPlaying.title },
                                    podcastTitle = state.nowPlayingPodcastTitle.ifBlank { nowPlaying.podcastTitle },
                                    artworkBitmap = state.artworkBitmap,
                                    playbackPositionMs = state.playbackPositionMs,
                                    playbackDurationMs = state.playbackDurationMs,
                                    isPlaying = state.isPlaying,
                                    expanded = expandedMiniPlayerBar,
                                    horizontalPadding = rowHorizPadDp,
                                    onOpenNowPlaying = actions.onOpenNowPlaying,
                                    onTogglePlayPause = actions.onTogglePlayPause,
                                    modifier = pinnedBarModifier,
                                )
                            }
                        }

                        else -> null
                    },
                    topBar = {
                        QueueScreenTopBar(
                            selectedTab = state.selectedTab,
                            subscribedPodcastsCount = state.subscribedPodcasts.size,
                            upNextCount = upNextEpisodes.size,
                            nonEInkMode = state.nonEInkMode,
                            activeListNotEmpty = activeListNotEmpty,
                            activeSafePage = activeSafePage,
                            activeTotalPages = activeTotalPages,
                            topBarHorizPadDp = topBarHorizPadDp,
                            onOpenSortSheet = { showSortSheet = true },
                            onResetActivePageToFirst = {
                                inlineActionState.dismiss()
                                when (state.selectedTab) {
                                    PodcastsHomeTab.PODCASTS -> if (podcastsPage > 0) podcastsPage = 0
                                    PodcastsHomeTab.FEED -> if (feedPage > 0) feedPage = 0
                                    PodcastsHomeTab.UP_NEXT -> if (queuePage > 0) queuePage = 0
                                }
                            },
                            onOpenSettings = actions.onOpenSettings,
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
                                        onSwipeUp = if (nowPlaying != null && !animationsEnabled) actions.onOpenNowPlaying else null,
                                        onSwipeDown = {
                                            if (!state.nonEInkMode) toastState.show("Refreshing…")
                                            actions.onSyncNow()
                                        },
                                    )
                                },
                            ),
                    ) {
                        val nowEpochMs = currentMinuteBucketEpochMs(state.nowEpochMsOverride)
                        when (state.selectedTab) {
                            PodcastsHomeTab.PODCASTS -> {
                                PodcastsGridTab(
                                    podcasts = state.subscribedPodcasts,
                                    layoutMode = state.podcastsLayoutMode,
                                    showTitles = state.podcastsShowTitles,
                                    nonEInkMode = state.nonEInkMode,
                                    isRefreshing = state.isPodcastsSyncing || state.isSyncing,
                                    listState = podcastsListState,
                                    gridState = podcastsGridState,
                                    chromePadding = chromePadding,
                                    visibleTopBarBottomPx = visibleTopBarBottomPx,
                                    rowHorizontalPadding = rowHorizPadDp,
                                    currentPage = podcastsPage,
                                    onPageChange = { podcastsPage = it },
                                    onTotalPagesChanged = { podcastsTotalPages = it },
                                    onSyncNow = actions.onSyncNow,
                                    onPodcastClicked = actions.onPodcastClicked,
                                    cachedThumbnailLookup = actions.cachedThumbnailLookup,
                                    thumbnailLoader = actions.thumbnailLoader,
                                    artworkVersion = state.artworkVersion,
                                )
                            }

                            PodcastsHomeTab.FEED -> {
                                QueueFeedTabBody(
                                    feedEpisodes = state.feedEpisodes,
                                    isFeedLoading = state.isFeedLoading,
                                    isSyncing = state.isSyncing,
                                    isFeedLoadingMore = state.isFeedLoadingMore,
                                    canLoadMoreFeed = state.canLoadMoreFeed,
                                    feedBackfillError = state.feedBackfillError,
                                    nonEInkMode = state.nonEInkMode,
                                    feedListState = feedListState,
                                    chromePadding = chromePadding,
                                    visibleTopBarBottomPx = visibleTopBarBottomPx,
                                    rowHorizontalPadding = rowHorizPadDp,
                                    feedPage = feedPage,
                                    feedTotalPages = feedTotalPages,
                                    onFeedPageChange = { feedPage = it },
                                    onFeedTotalPagesChanged = { feedTotalPages = it },
                                    inlineActionState = inlineActionState,
                                    nowPlayingUuid = nowPlaying?.uuid,
                                    queuedByUuid = queuedByUuid,
                                    nowEpochMs = nowEpochMs,
                                    cachedThumbnailLookup = actions.cachedThumbnailLookup,
                                    thumbnailLoader = actions.thumbnailLoader,
                                    artworkVersion = state.artworkVersion,
                                    onSyncNow = actions.onSyncNow,
                                    onLoadMoreFeed = actions.onLoadMoreFeed,
                                    onRetryLoadMoreFeed = actions.onRetryLoadMoreFeed,
                                    onPlayFeedEpisodeNow = actions.onPlayFeedEpisodeNow,
                                    onPlayFeedNext = actions.onPlayFeedNext,
                                    onPlayFeedLast = actions.onPlayFeedLast,
                                    onFeedEpisodeClicked = actions.onFeedEpisodeClicked,
                                )
                            }

                            PodcastsHomeTab.UP_NEXT -> {
                                QueueUpNextTabBody(
                                    nowPlaying = nowPlaying,
                                    upNextEpisodes = upNextEpisodes,
                                    displayedUpNextEpisodes = displayedUpNextEpisodes,
                                    nonEInkMode = state.nonEInkMode,
                                    queueListState = queueListState,
                                    dragState = dragState,
                                    chromePadding = chromePadding,
                                    isSyncing = state.isSyncing,
                                    visibleTopBarBottomPx = visibleTopBarBottomPx,
                                    rowHorizontalPadding = rowHorizPadDp,
                                    queuePage = queuePage,
                                    onQueuePageChange = { queuePage = it },
                                    onQueueTotalPagesChanged = { queueTotalPages = it },
                                    onQueueRowsPerPageChanged = { queueRowsPerPage = it },
                                    inlineActionState = inlineActionState,
                                    onSyncNow = actions.onSyncNow,
                                    onMoveUpNextEpisodeBy = actions.onMoveUpNextEpisodeBy,
                                    onReorderUpNext = actions.onReorderUpNext,
                                    onPlayUpNextNext = actions.onPlayUpNextNext,
                                    onPlayUpNextLast = actions.onPlayUpNextLast,
                                    onPlayQueueEpisodeNow = actions.onPlayQueueEpisodeNow,
                                    onRemoveFromUpNext = actions.onRemoveFromUpNext,
                                    onEpisodeClicked = actions.onEpisodeClicked,
                                )
                            }
                        }

                        if (state.nonEInkMode &&
                            !useScrollableList &&
                            (state.isSyncing ||
                                (state.selectedTab == PodcastsHomeTab.FEED && state.isFeedLoading) ||
                                (state.selectedTab == PodcastsHomeTab.PODCASTS && state.isPodcastsSyncing))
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

                QueueBottomDockedChrome(
                    useFloatingNavPill = useFloatingNavPill,
                    floatingPinnedBar = floatingPinnedBar,
                    nowPlaying = nowPlaying,
                    tabs = tabs,
                    selectedTab = state.selectedTab,
                    nowPlayingTitle = state.nowPlayingTitle,
                    nowPlayingPodcastTitle = state.nowPlayingPodcastTitle,
                    artworkBitmap = state.artworkBitmap,
                    playbackPositionMs = state.playbackPositionMs,
                    playbackDurationMs = state.playbackDurationMs,
                    isPlaying = state.isPlaying,
                    expandedMiniPlayerBar = expandedMiniPlayerBar,
                    rowHorizPadDp = rowHorizPadDp,
                    viewportWidth = viewportWidth,
                    inlineActionState = inlineActionState,
                    pinnedBarModifier = pinnedBarModifier,
                    onSelectTab = actions.onSelectTab,
                    onOpenNowPlaying = actions.onOpenNowPlaying,
                    onTogglePlayPause = actions.onTogglePlayPause,
                )
            }

            QueueSortBottomSheetHost(
                visible = showSortSheet && state.selectedTab == PodcastsHomeTab.PODCASTS,
                sortOrder = state.podcastsSortOrder,
                layoutMode = state.podcastsLayoutMode,
                showTitles = state.podcastsShowTitles,
                onSelectSortOrder = actions.onSetPodcastsSortOrder,
                onSelectLayoutMode = actions.onSetPodcastsLayoutMode,
                onSetShowTitles = actions.onSetPodcastsShowTitles,
                onDismiss = { showSortSheet = false },
            )
        }
    }
}
