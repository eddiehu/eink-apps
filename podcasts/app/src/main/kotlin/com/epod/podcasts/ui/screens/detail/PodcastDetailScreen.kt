package com.epod.podcasts.ui.screens

import android.graphics.Bitmap
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.BasicText
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.epod.eink.ui.components.EInkAnimatedBottomSheet
import com.epod.eink.ui.components.EInkBackButton
import com.epod.eink.ui.components.EInkButton
import com.epod.eink.ui.components.EInkDivider
import com.epod.eink.ui.components.EInkIconButton
import com.epod.eink.ui.components.EInkInlineActionRow
import com.epod.eink.ui.components.EInkInlineActionState
import com.epod.eink.ui.components.EInkSwipeActionRow
import com.epod.eink.ui.components.EInkSwipeActionSpec
import com.epod.eink.ui.components.EInkToastHost
import com.epod.eink.ui.components.EInkTopBar
import com.epod.eink.ui.components.EInkTopRefreshBar
import com.epod.eink.ui.components.InstantPageFlipContainer
import com.epod.eink.ui.components.LocalKompaktViewportSpec
import com.epod.eink.ui.components.SettingsGearGlyph
import com.epod.eink.ui.components.SortDirectionGlyph
import com.epod.eink.ui.components.eInkClickable
import com.epod.eink.ui.components.eInkPullToRefresh
import com.epod.eink.ui.components.eInkVerticalSwipe
import com.epod.eink.ui.components.rememberEInkInlineActionState
import com.epod.eink.ui.components.rememberResponsiveScreenPadding
import com.epod.eink.ui.theme.EInkTheme
import com.epod.eink.ui.theme.EInkTypography
import com.epod.eink.ui.theme.LocalEInkAnimationsEnabled
import com.epod.podcasts.ui.PodcastDetailUiState
import com.epod.podcasts.ui.components.EInkFormatters
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow
import com.epod.podcasts.data.db.PodcastDetailData
import com.epod.podcasts.data.db.PodcastDetailEpisode
import com.epod.podcasts.data.db.QueuedEpisodeEntity

internal data class PodcastDetailPaginationPlan(
    val page1Rows: Int,
    val otherPageRows: Int,
    val totalPages: Int,
)

internal fun computePodcastDetailPaginationPlan(
    episodeCount: Int,
    totalHeightPx: Int,
    headerHeightPx: Int,
    minCellHeightPx: Int,
    dividerPx: Int,
): PodcastDetailPaginationPlan {
    val safeTotal = totalHeightPx.coerceAtLeast(1)
    val safeHeader = headerHeightPx.coerceIn(0, (safeTotal - minCellHeightPx).coerceAtLeast(0))
    val page1Avail = (safeTotal - safeHeader).coerceAtLeast(minCellHeightPx)
    val page1Rows = EInkFormatters.computeQueueRowsPerPage(
        availableHeightPx = page1Avail,
        minCellHeightPx = minCellHeightPx,
        dividerPx = dividerPx,
    )
    val otherPageRows = EInkFormatters.computeQueueRowsPerPage(
        availableHeightPx = safeTotal,
        minCellHeightPx = minCellHeightPx,
        dividerPx = dividerPx,
    )
    val totalPages = if (episodeCount <= page1Rows) {
        1
    } else {
        1 + EInkFormatters.computeUniformPageCount(
            itemCount = episodeCount - page1Rows,
            rowsPerPage = otherPageRows,
        )
    }
    return PodcastDetailPaginationPlan(
        page1Rows = page1Rows,
        otherPageRows = otherPageRows,
        totalPages = totalPages,
    )
}

internal fun computePodcastDetailTopBarTitleAlpha(
    firstVisibleItemIndex: Int,
    firstVisibleItemScrollOffset: Int,
    headerItemHeightPx: Int,
): Float {
    if (firstVisibleItemIndex > 0) return 1f
    if (headerItemHeightPx <= 0 || firstVisibleItemScrollOffset <= 0) return 0f
    val fadeStartPx = headerItemHeightPx * 0.55f
    val fadeEndPx = headerItemHeightPx * 0.90f
    if (fadeEndPx <= fadeStartPx) return if (firstVisibleItemScrollOffset > 0) 1f else 0f
    return ((firstVisibleItemScrollOffset - fadeStartPx) / (fadeEndPx - fadeStartPx)).coerceIn(0f, 1f)
}

@Composable
fun PodcastDetailScreen(
    podcastUuid: String,
    detailState: PodcastDetailUiState,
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
    onRefresh: () -> Unit,
    onEpisodeClicked: (PodcastDetailEpisode) -> Unit,
    onPlayEpisodeNow: (PodcastDetailEpisode) -> Unit,
    onPlayEpisodeNext: (PodcastDetailEpisode) -> Unit,
    onPlayEpisodeLast: (PodcastDetailEpisode) -> Unit,
    onOpenNowPlaying: () -> Unit,
    onTogglePlayPause: () -> Unit,
    onToggleSortOrder: () -> Unit = {},
    cachedThumbnailLookup: (String) -> Bitmap? = { null },
    thumbnailLoader: suspend (String, String?) -> Bitmap? = { _, _ -> null },
    cachedArtworkLookup: (String) -> Bitmap? = cachedThumbnailLookup,
    artworkLoader: suspend (String, String?) -> Bitmap? = thumbnailLoader,
    artworkVersion: Long = 0L,
    actionToastEvents: Flow<String> = emptyFlow(),
    nowEpochMsOverride: Long? = null,
    appliedHorizontalCutoutDp: Dp = 0.dp,
    inlineActionState: EInkInlineActionState = rememberEInkInlineActionState(),
    pinnedBarModifier: Modifier = Modifier,
    modifier: Modifier = Modifier,
) {
    val colors = EInkTheme.colors
    val detail = detailState.detail?.takeIf { it.podcastUuid == podcastUuid }
    val episodes = detail?.episodes.orEmpty()
    val nowPlaying = queue.firstOrNull()
    val queuedByUuid = remember(queue) { queue.associateBy { it.uuid } }

    var currentPage by remember(podcastUuid) { mutableIntStateOf(0) }
    var totalPages by remember(podcastUuid) { mutableIntStateOf(1) }
    var showDescriptionSheet by remember(podcastUuid) { mutableStateOf(false) }
    val toastState = rememberActionToastMessage(actionToastEvents)
    val listState = rememberLazyListState()

    var previousNewestFirst by remember(podcastUuid) { mutableStateOf(detailState.newestFirst) }
    LaunchedEffect(podcastUuid) {
        inlineActionState.dismiss()
        currentPage = 0
        if (nonEInkMode) {
            listState.scrollToItem(0)
        }
    }
    LaunchedEffect(podcastUuid, detailState.newestFirst, nonEInkMode) {
        if (previousNewestFirst != detailState.newestFirst) {
            previousNewestFirst = detailState.newestFirst
            inlineActionState.dismiss()
            currentPage = 0
            if (nonEInkMode) {
                listState.scrollToItem(0)
            }
        }
    }

    val episodeUuids = remember(episodes) { episodes.mapTo(HashSet(episodes.size)) { it.uuid } }
    LaunchedEffect(episodeUuids) {
        val activeKey = inlineActionState.activeKey
        if (activeKey != null && activeKey !in episodeUuids) {
            inlineActionState.dismiss()
        }
    }

    val showTitle = detail?.title?.takeIf { it.isNotBlank() } ?: "Podcast"
    val safePage = currentPage.coerceIn(0, (totalPages - 1).coerceAtLeast(0))
    val nowEpochMs = currentMinuteBucketEpochMs(nowEpochMsOverride)

    val headerTitleAlpha by remember(listState) {
        derivedStateOf {
            val headerItemHeightPx = listState.layoutInfo.visibleItemsInfo
                .firstOrNull { it.index == 0 }
                ?.size
                ?: 0
            computePodcastDetailTopBarTitleAlpha(
                firstVisibleItemIndex = listState.firstVisibleItemIndex,
                firstVisibleItemScrollOffset = listState.firstVisibleItemScrollOffset,
                headerItemHeightPx = headerItemHeightPx,
            )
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
        val animationsEnabled = LocalEInkAnimationsEnabled.current
        val floatingPinnedBar = style.isTonal && nowPlaying != null

        Column(modifier = Modifier.fillMaxSize()) {
            EInkTopBar(
                horizontalPadding = topBarHorizPadDp,
                leftContent = {
                    if (nonEInkMode) {
                        EInkBackButton(
                            label = showTitle,
                            labelAlpha = headerTitleAlpha,
                            contentDescription = if (headerTitleAlpha < 0.5f) "Back" else "Back from $showTitle",
                            onClick = onBack,
                        )
                    } else if (safePage == 0) {
                        EInkBackButton(
                            label = "",
                            contentDescription = "Back",
                            onClick = onBack,
                        )
                    } else {
                        EInkBackButton(
                            label = showTitle,
                            contentDescription = "Back from $showTitle",
                            onClick = onBack,
                        )
                    }
                },
                rightContent = {
                    if (!nonEInkMode && episodes.isNotEmpty() && totalPages > 1) {
                        EInkButton(
                            text = "${safePage + 1} / $totalPages",
                            onClick = {
                                inlineActionState.dismiss()
                                if (currentPage > 0) currentPage = 0
                            },
                            minHeight = 32.dp,
                            contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp),
                            contentDescription = if (safePage > 0) {
                                "Page ${safePage + 1} of $totalPages, tap to return to page 1"
                            } else {
                                "Page 1 of $totalPages"
                            },
                            textStyle = EInkTypography.caption.copy(
                                fontWeight = FontWeight.Bold,
                                fontFeatureSettings = "tnum",
                            ),
                        )
                    }
                    EInkIconButton(
                        contentDescription = if (detailState.newestFirst) {
                            "Sorted newest first, tap for oldest first"
                        } else {
                            "Sorted oldest first, tap for newest first"
                        },
                        onClick = onToggleSortOrder,
                        buttonSize = 32.dp,
                        modifier = Modifier.size(32.dp),
                    ) { fgColor ->
                        SortDirectionGlyph(
                            newestFirst = detailState.newestFirst,
                            color = fgColor,
                            modifier = Modifier.size(17.dp),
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

            Box(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth()
                    .then(
                        if (!nonEInkMode) {
                            Modifier.eInkVerticalSwipe(
                                onSwipeUp = if (nowPlaying != null && !animationsEnabled) onOpenNowPlaying else null,
                                onSwipeDown = {
                                    toastState.show("Refreshing…")
                                    onRefresh()
                                },
                            )
                        } else {
                            Modifier
                        },
                    ),
            ) {
                if (nonEInkMode) {
                    var pullProgress by remember { mutableFloatStateOf(0f) }
                    val bottomSpacerDp = if (floatingPinnedBar) {
                        if (expandedMiniPlayerBar) 88.dp else 72.dp
                    } else {
                        12.dp
                    }
                    Box(modifier = Modifier.fillMaxSize()) {
                        LazyColumn(
                            state = listState,
                            contentPadding = PaddingValues(bottom = bottomSpacerDp),
                            modifier = Modifier
                                .fillMaxSize()
                                .eInkPullToRefresh(
                                    enabled = true,
                                    consumeTopOverscroll = true,
                                    onPullProgress = { pullProgress = it },
                                    onRefresh = onRefresh,
                                ),
                        ) {
                            item(key = "__podcast_detail_header__") {
                                PodcastDetailShowHeader(
                                    podcastUuid = podcastUuid,
                                    detail = detail,
                                    nonEInkMode = true,
                                    horizontalPadding = rowHorizPadDp,
                                    cachedArtworkLookup = cachedArtworkLookup,
                                    artworkLoader = artworkLoader,
                                    artworkVersion = artworkVersion,
                                    onClickDescription = { showDescriptionSheet = true },
                                )
                                EInkDivider(thickness = 1.dp)
                            }
                            if (episodes.isEmpty()) {
                                if (!detailState.isResolvingInitialDetail) {
                                    item(key = "__podcast_detail_empty__") {
                                        Box(
                                            modifier = Modifier
                                                .fillMaxWidth()
                                                .padding(horizontal = rowHorizPadDp, vertical = 32.dp),
                                            contentAlignment = Alignment.Center,
                                        ) {
                                            val msg = when {
                                                detailState.isLoading -> "Loading episodes…"
                                                !detailState.errorMessage.isNullOrBlank() -> detailState.errorMessage
                                                else -> "No episodes found."
                                            }
                                            BasicText(
                                                text = msg,
                                                style = EInkTypography.body.copy(
                                                    color = colors.inkSecondary,
                                                    textAlign = TextAlign.Center,
                                                ),
                                            )
                                        }
                                    }
                                }
                            } else {
                                itemsIndexed(
                                    items = episodes,
                                    key = { _, ep -> ep.uuid },
                                ) { idx, episode ->
                                    if (idx > 0) {
                                        EInkDivider(thickness = 1.dp)
                                    }
                                    val swipeActions = remember(episode, onPlayEpisodeNext, onPlayEpisodeLast) {
                                        val actions = buildEpisodePlayActions(
                                            onPlayNext = { onPlayEpisodeNext(episode) },
                                            onPlayLast = { onPlayEpisodeLast(episode) },
                                        )
                                        EInkSwipeActionSpec(
                                            startPrimary = actions[0],
                                            startSecondary = actions[1],
                                        )
                                    }
                                    val displayState = remember(episode, nowPlaying?.uuid, queuedByUuid) {
                                        episode.withQueuedOverlay(nowPlaying?.uuid, queuedByUuid)
                                    }
                                    EInkSwipeActionRow(
                                        actions = swipeActions,
                                        onClick = { onEpisodeClicked(episode) },
                                        onLongClick = { onPlayEpisodeNow(episode) },
                                        onLongClickLabel = "Play Now",
                                        modifier = Modifier.fillMaxWidth(),
                                    ) {
                                        PodcastDetailEpisodeRow(
                                            episode = displayState.effectiveEpisode,
                                            nowEpochMs = nowEpochMs,
                                            isNowPlaying = displayState.isNowPlaying,
                                            isQueued = displayState.isQueued,
                                            titleMaxLines = 2,
                                            verticalPadding = 10.dp,
                                            rowGap = 3.dp,
                                            horizontalPadding = rowHorizPadDp,
                                            modifier = Modifier.fillMaxWidth(),
                                        )
                                    }
                                }
                            }
                        }
                        EInkTopRefreshBar(
                            pullProgress = pullProgress,
                            isRefreshing = detailState.isLoading,
                            modifier = Modifier.align(Alignment.TopCenter),
                        )
                    }
                } else {
                    PagedPodcastDetailBody(
                        podcastUuid = podcastUuid,
                        detail = detail,
                        episodes = episodes,
                        isLoading = detailState.isLoading,
                        isResolvingInitialDetail = detailState.isResolvingInitialDetail,
                        errorMessage = detailState.errorMessage,
                        nowPlayingUuid = nowPlaying?.uuid,
                        queuedByUuid = queuedByUuid,
                        nowEpochMs = nowEpochMs,
                        rowHorizPadDp = rowHorizPadDp,
                        currentPage = currentPage,
                        onPageChange = { next ->
                            inlineActionState.dismiss()
                            currentPage = next
                        },
                        onTotalPagesChanged = { totalPages = it },
                        inlineActionState = inlineActionState,
                        cachedArtworkLookup = cachedArtworkLookup,
                        artworkLoader = artworkLoader,
                        artworkVersion = artworkVersion,
                        onClickDescription = { showDescriptionSheet = true },
                        onEpisodeClicked = onEpisodeClicked,
                        onPlayEpisodeNow = onPlayEpisodeNow,
                        onPlayEpisodeNext = onPlayEpisodeNext,
                        onPlayEpisodeLast = onPlayEpisodeLast,
                    )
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
                    message = toastState.message,
                    modifier = Modifier
                        .align(Alignment.BottomCenter)
                        .padding(bottom = toastBottomPadding),
                )
            }

            if (!nonEInkMode && nowPlaying != null) {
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

        EInkAnimatedBottomSheet(
            visible = showDescriptionSheet && !detail?.description.isNullOrBlank(),
            onDismiss = { showDescriptionSheet = false },
        ) {
            PodcastDescriptionSheet(
                title = showTitle,
                author = detail?.author.orEmpty(),
                description = detail?.description.orEmpty(),
                onDismiss = { showDescriptionSheet = false },
            )
        }
    }
}

@Composable
private fun PagedPodcastDetailBody(
    podcastUuid: String,
    detail: PodcastDetailData?,
    episodes: List<PodcastDetailEpisode>,
    isLoading: Boolean,
    isResolvingInitialDetail: Boolean,
    errorMessage: String?,
    nowPlayingUuid: String?,
    queuedByUuid: Map<String, QueuedEpisodeEntity>,
    nowEpochMs: Long,
    rowHorizPadDp: Dp,
    currentPage: Int,
    onPageChange: (Int) -> Unit,
    onTotalPagesChanged: (Int) -> Unit,
    inlineActionState: EInkInlineActionState,
    cachedArtworkLookup: (String) -> Bitmap?,
    artworkLoader: suspend (String, String?) -> Bitmap?,
    artworkVersion: Long = 0L,
    onClickDescription: () -> Unit,
    onEpisodeClicked: (PodcastDetailEpisode) -> Unit,
    onPlayEpisodeNow: (PodcastDetailEpisode) -> Unit,
    onPlayEpisodeNext: (PodcastDetailEpisode) -> Unit,
    onPlayEpisodeLast: (PodcastDetailEpisode) -> Unit,
) {
    val colors = EInkTheme.colors
    val density = LocalDensity.current
    val textMeasurer = rememberTextMeasurer(cacheSize = 64)
    val rowTitleStyle = EInkTypography.rowTitle
    val captionStyle = EInkTypography.caption

    BoxWithConstraints(modifier = Modifier.fillMaxSize()) {
        val cellConfig = computePagedRowCellConfig(density)

        val innerWidthPx = with(density) {
            (maxWidth - rowHorizPadDp * 2).coerceAtMost(680.dp).coerceAtLeast(1.dp).roundToPx()
        }
        val verticalPadPx = with(density) { 16.dp.roundToPx() }
        val coverPx = with(density) { 88.dp.roundToPx() }
        val gapPx = with(density) { 4.dp.roundToPx() }
        val showTitle = detail?.title?.takeIf { it.isNotBlank() } ?: "Podcast"
        val showAuthor = detail?.author.orEmpty()
        val showDesc = detail?.description.orEmpty()

        val titleH = textMeasurer.measure(
            text = AnnotatedString(showTitle),
            style = rowTitleStyle,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
            constraints = Constraints(maxWidth = innerWidthPx),
        ).size.height
        var textBlockH = titleH
        if (showAuthor.isNotBlank()) {
            textBlockH += gapPx + textMeasurer.measure(
                text = AnnotatedString(showAuthor),
                style = captionStyle,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                constraints = Constraints(maxWidth = innerWidthPx),
            ).size.height
        }
        if (showDesc.isNotBlank()) {
            textBlockH += gapPx + textMeasurer.measure(
                text = AnnotatedString(showDesc),
                style = captionStyle,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
                constraints = Constraints(maxWidth = innerWidthPx),
            ).size.height
        }
        val headerHeightPx = verticalPadPx + coverPx + gapPx + textBlockH + cellConfig.dividerPx

        val plan = computePodcastDetailPaginationPlan(
            episodeCount = episodes.size,
            totalHeightPx = constraints.maxHeight,
            headerHeightPx = headerHeightPx,
            minCellHeightPx = cellConfig.minCellHeightPx,
            dividerPx = cellConfig.dividerPx,
        )

        LaunchedEffect(podcastUuid, plan.totalPages) {
            onTotalPagesChanged(plan.totalPages)
        }
        val clampedPage = currentPage.coerceIn(0, plan.totalPages - 1)
        LaunchedEffect(currentPage, plan.totalPages) {
            if (clampedPage != currentPage) {
                onPageChange(clampedPage)
            }
        }

        val pageRows = if (clampedPage == 0) plan.page1Rows else plan.otherPageRows
        val startIdx = if (clampedPage == 0) 0 else plan.page1Rows + (clampedPage - 1) * plan.otherPageRows
        val pageItems = if (startIdx < episodes.size) {
            episodes.subList(startIdx, minOf(startIdx + pageRows, episodes.size))
        } else {
            emptyList()
        }

        val listAvailHeightDp = if (clampedPage == 0) {
            (maxHeight - with(density) { headerHeightPx.toDp() }).coerceAtLeast(cellConfig.minCellHeightDp)
        } else {
            maxHeight
        }
        val slotMetrics = computePagedRowSlotMetrics(
            maxHeight = listAvailHeightDp,
            rowsPerPage = pageRows,
            density = density,
        )

        InstantPageFlipContainer(
            currentPage = clampedPage,
            totalPages = plan.totalPages,
            onPageChange = onPageChange,
            modifier = Modifier.fillMaxSize(),
        ) {
            Column(modifier = Modifier.fillMaxSize()) {
                if (clampedPage == 0) {
                    PodcastDetailShowHeader(
                        podcastUuid = podcastUuid,
                        detail = detail,
                        nonEInkMode = false,
                        horizontalPadding = rowHorizPadDp,
                        cachedArtworkLookup = cachedArtworkLookup,
                        artworkLoader = artworkLoader,
                        artworkVersion = artworkVersion,
                        onClickDescription = onClickDescription,
                    )
                    EInkDivider(thickness = 1.dp)
                }

                if (episodes.isEmpty()) {
                    Box(
                        modifier = Modifier
                            .weight(1f)
                            .fillMaxWidth()
                            .padding(24.dp),
                        contentAlignment = Alignment.Center,
                    ) {
                        if (!isResolvingInitialDetail) {
                            val emptyMsg = when {
                                isLoading -> "Loading episodes…"
                                !errorMessage.isNullOrBlank() -> errorMessage
                                else -> "No episodes found."
                            }
                            BasicText(
                                text = emptyMsg,
                                style = EInkTypography.body.copy(
                                    color = colors.inkSecondary,
                                    textAlign = TextAlign.Center,
                                ),
                            )
                        }
                    }
                } else {
                    Column(
                        modifier = Modifier
                            .weight(1f)
                            .fillMaxWidth(),
                    ) {
                        for (slot in 0 until pageRows) {
                            if (slot > 0) {
                                if (slot <= pageItems.size) {
                                    EInkDivider(thickness = 1.dp)
                                } else {
                                    Spacer(modifier = Modifier.height(1.dp))
                                }
                            }
                            val item = pageItems.getOrNull(slot)
                            if (item != null) {
                                val actions = remember(item, onPlayEpisodeNow, onPlayEpisodeNext, onPlayEpisodeLast) {
                                    buildEpisodePlayActions(
                                        onPlayNow = { onPlayEpisodeNow(item) },
                                        onPlayNext = { onPlayEpisodeNext(item) },
                                        onPlayLast = { onPlayEpisodeLast(item) },
                                    )
                                }
                                val onClick = remember(item, onEpisodeClicked) { { onEpisodeClicked(item) } }
                                val displayState = remember(item, nowPlayingUuid, queuedByUuid) {
                                    item.withQueuedOverlay(nowPlayingUuid, queuedByUuid)
                                }
                                EInkInlineActionRow(
                                    itemKey = item.uuid,
                                    state = inlineActionState,
                                    actions = actions,
                                    onClick = onClick,
                                    modifier = Modifier
                                        .weight(1f)
                                        .fillMaxWidth(),
                                ) {
                                    PodcastDetailEpisodeRow(
                                        episode = displayState.effectiveEpisode,
                                        nowEpochMs = nowEpochMs,
                                        isNowPlaying = displayState.isNowPlaying,
                                        isQueued = displayState.isQueued,
                                        titleMaxLines = slotMetrics.titleMaxLines,
                                        verticalPadding = slotMetrics.verticalPadding,
                                        rowGap = slotMetrics.rowGap,
                                        horizontalPadding = rowHorizPadDp,
                                        modifier = Modifier.fillMaxSize(),
                                    )
                                }
                            } else {
                                Spacer(
                                    modifier = Modifier
                                        .weight(1f)
                                        .fillMaxWidth(),
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun PodcastDetailShowHeader(
    podcastUuid: String,
    detail: PodcastDetailData?,
    nonEInkMode: Boolean,
    horizontalPadding: Dp,
    cachedArtworkLookup: (String) -> Bitmap?,
    artworkLoader: suspend (String, String?) -> Bitmap?,
    artworkVersion: Long = 0L,
    onClickDescription: () -> Unit,
) {
    val colors = EInkTheme.colors
    val title = detail?.title?.takeIf { it.isNotBlank() } ?: "Podcast"
    val author = detail?.author.orEmpty()
    val description = detail?.description.orEmpty()
    val coverSize = if (nonEInkMode) 168.dp else 88.dp
    val cornerRadius = if (nonEInkMode) 12.dp else 6.dp
    val verticalPadding = if (nonEInkMode) 14.dp else 8.dp
    val itemSpacing = if (nonEInkMode) 6.dp else 4.dp
    val titleStyle = if (nonEInkMode) EInkTypography.episodeTitle else EInkTypography.rowTitle

    Box(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = horizontalPadding, vertical = verticalPadding),
        contentAlignment = Alignment.Center,
    ) {
        Column(
            modifier = Modifier
                .widthIn(max = 680.dp)
                .fillMaxWidth(),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(itemSpacing),
        ) {
            PodcastCoverThumbnail(
                podcastUuid = podcastUuid,
                podcastTitle = title,
                fallbackUrl = detail?.artworkUrl,
                nonEInkMode = nonEInkMode,
                cachedThumbnailLookup = cachedArtworkLookup,
                thumbnailLoader = artworkLoader,
                cornerRadius = cornerRadius,
                preferLoaderUpgrade = true,
                artworkVersion = artworkVersion,
                modifier = Modifier.size(coverSize),
            )
            if (nonEInkMode) {
                Spacer(modifier = Modifier.height(2.dp))
            }
            BasicText(
                text = title,
                style = titleStyle.copy(
                    color = colors.ink,
                    textAlign = TextAlign.Center,
                ),
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.fillMaxWidth(),
            )
            if (author.isNotBlank()) {
                BasicText(
                    text = author,
                    style = EInkTypography.caption.copy(
                        color = colors.inkSecondary,
                        textAlign = TextAlign.Center,
                    ),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.fillMaxWidth(),
                )
            }
            if (description.isNotBlank()) {
                BasicText(
                    text = description,
                    style = EInkTypography.caption.copy(
                        color = colors.inkSecondary,
                        textAlign = TextAlign.Center,
                    ),
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier
                        .fillMaxWidth()
                        .eInkClickable(
                            role = Role.Button,
                            contentDescription = "Read full show description",
                            onClick = onClickDescription,
                        ),
                )
            }
        }
    }
}

@Composable
private fun PodcastDescriptionSheet(
    title: String,
    author: String,
    description: String,
    onDismiss: () -> Unit,
) {
    val colors = EInkTheme.colors
    PodcastsBottomSheetFrame(
        closeContentDescription = "Close Description",
        onDismiss = onDismiss,
        headerContent = {
            Column(modifier = Modifier.weight(1f)) {
                BasicText(
                    text = title,
                    style = EInkTypography.headerTitle.copy(color = colors.ink),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                if (author.isNotBlank()) {
                    BasicText(
                        text = author,
                        style = EInkTypography.caption.copy(color = colors.inkSecondary),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
        },
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 14.dp, vertical = 12.dp),
        ) {
            BasicText(
                text = description,
                style = EInkTypography.body.copy(color = colors.ink),
            )
        }
    }
}
