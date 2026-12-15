package com.epod.podcasts.ui.screens

import android.graphics.Bitmap
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectTapGestures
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
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.RectangleShape
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.epod.eink.ui.components.CloseCrossGlyph
import com.epod.eink.ui.components.EInkAnimatedBottomSheet
import com.epod.eink.ui.components.EInkBackButton
import com.epod.eink.ui.components.EInkButton
import com.epod.eink.ui.components.EInkButtonTone
import com.epod.eink.ui.components.EInkDivider
import com.epod.eink.ui.components.EInkIconButton
import com.epod.eink.ui.components.EInkInlineAction
import com.epod.eink.ui.components.EInkInlineActionRow
import com.epod.eink.ui.components.EInkInlineActionState
import com.epod.eink.ui.components.EInkSheetHandle
import com.epod.eink.ui.components.EInkSwipeActionRow
import com.epod.eink.ui.components.EInkSwipeActionSpec
import com.epod.eink.ui.components.EInkToastHost
import com.epod.eink.ui.components.EInkTopBar
import com.epod.eink.ui.components.EInkTopRefreshBar
import com.epod.eink.ui.components.InstantPageFlipContainer
import com.epod.eink.ui.components.LocalKompaktViewportSpec
import com.epod.eink.ui.components.PlayPauseGlyph
import com.epod.eink.ui.components.QueueLastGlyph
import com.epod.eink.ui.components.QueueNextGlyph
import com.epod.eink.ui.components.SettingsGearGlyph
import com.epod.eink.ui.components.eInkClickable
import com.epod.eink.ui.components.eInkPullToRefresh
import com.epod.eink.ui.components.eInkVerticalSwipe
import com.epod.eink.ui.components.rememberEInkInlineActionState
import com.epod.eink.ui.components.rememberResponsiveScreenPadding
import com.epod.eink.ui.theme.EInkTheme
import com.epod.eink.ui.theme.EInkTypography
import com.epod.eink.ui.theme.LocalEInkAnimationsEnabled
import com.epod.podcasts.data.PodcastDetailData
import com.epod.podcasts.data.PodcastDetailEpisode
import com.epod.podcasts.data.QueuedEpisodeEntity
import com.epod.podcasts.ui.PodcastDetailUiState
import com.epod.podcasts.ui.components.EInkFormatters
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow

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
    cachedThumbnailLookup: (String) -> Bitmap? = { null },
    thumbnailLoader: suspend (String, String?) -> Bitmap? = { _, _ -> null },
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
    var toastNonce by remember { mutableIntStateOf(0) }
    var toastMessage by remember { mutableStateOf<String?>(null) }

    LaunchedEffect(podcastUuid) {
        inlineActionState.dismiss()
        currentPage = 0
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

    val episodeUuids = remember(episodes) { episodes.mapTo(HashSet(episodes.size)) { it.uuid } }
    LaunchedEffect(episodeUuids) {
        val activeKey = inlineActionState.activeKey
        if (activeKey != null && activeKey !in episodeUuids) {
            inlineActionState.dismiss()
        }
    }

    val showTitle = detail?.title?.takeIf { it.isNotBlank() } ?: "Podcast"
    val safePage = currentPage.coerceIn(0, (totalPages - 1).coerceAtLeast(0))
    val nowEpochMs = nowEpochMsOverride ?: System.currentTimeMillis()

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
                    EInkBackButton(
                        label = showTitle,
                        onClick = onBack,
                    )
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
                                    toastMessage = "Refreshing…"
                                    toastNonce++
                                    onRefresh()
                                },
                            )
                        } else {
                            Modifier
                        },
                    ),
            ) {
                if (nonEInkMode) {
                    val listState = rememberLazyListState()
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
                                    cachedThumbnailLookup = cachedThumbnailLookup,
                                    thumbnailLoader = thumbnailLoader,
                                    onClickDescription = { showDescriptionSheet = true },
                                )
                                EInkDivider(thickness = 1.dp)
                            }
                            if (episodes.isEmpty()) {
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
                                            style = EInkTypography.body.copy(color = colors.inkSecondary),
                                        )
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
                                        val actions = buildPodcastDetailEpisodeActions(
                                            onPlayNow = { onPlayEpisodeNow(episode) },
                                            onPlayNext = { onPlayEpisodeNext(episode) },
                                            onPlayLast = { onPlayEpisodeLast(episode) },
                                        )
                                        EInkSwipeActionSpec(
                                            startPrimary = actions[1],
                                            startSecondary = actions[2],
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
                        cachedThumbnailLookup = cachedThumbnailLookup,
                        thumbnailLoader = thumbnailLoader,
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
                    message = toastMessage,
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

private fun buildPodcastDetailEpisodeActions(
    onPlayNow: () -> Unit,
    onPlayNext: () -> Unit,
    onPlayLast: () -> Unit,
): List<EInkInlineAction> = listOf(
    EInkInlineAction(
        id = "play_now",
        label = "Play Now",
        tone = EInkButtonTone.PRIMARY,
        icon = { color, mod -> PlayPauseGlyph(isPlaying = false, color = color, modifier = mod) },
        onClick = onPlayNow,
    ),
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

@Composable
private fun PagedPodcastDetailBody(
    podcastUuid: String,
    detail: PodcastDetailData?,
    episodes: List<PodcastDetailEpisode>,
    isLoading: Boolean,
    errorMessage: String?,
    nowPlayingUuid: String?,
    queuedByUuid: Map<String, QueuedEpisodeEntity>,
    nowEpochMs: Long,
    rowHorizPadDp: Dp,
    currentPage: Int,
    onPageChange: (Int) -> Unit,
    onTotalPagesChanged: (Int) -> Unit,
    inlineActionState: EInkInlineActionState,
    cachedThumbnailLookup: (String) -> Bitmap?,
    thumbnailLoader: suspend (String, String?) -> Bitmap?,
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
        val safeCellScale = density.fontScale.coerceAtLeast(1.0f)
        val minCellHeightDp = (57f * safeCellScale + 10.5f).dp
        val minCellHeightPx = with(density) { minCellHeightDp.roundToPx() }.coerceAtLeast(1)
        val dividerPx = with(density) { 1.dp.roundToPx() }.coerceAtLeast(1)

        val innerWidthPx = with(density) {
            (maxWidth - rowHorizPadDp * 2).coerceAtMost(680.dp).coerceAtLeast(1.dp).roundToPx()
        }
        val coverPx = with(density) { 56.dp.roundToPx() }
        val gapPx = with(density) { 10.dp.roundToPx() }
        val textColWidthPx = (innerWidthPx - coverPx - gapPx).coerceAtLeast(40)
        val showTitle = detail?.title?.takeIf { it.isNotBlank() } ?: "Podcast"
        val showAuthor = detail?.author.orEmpty()
        val showDesc = detail?.description.orEmpty()

        val titleH = textMeasurer.measure(
            text = AnnotatedString(showTitle),
            style = rowTitleStyle,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
            constraints = Constraints(maxWidth = textColWidthPx),
        ).size.height
        val authorH = if (showAuthor.isNotBlank()) {
            with(density) { 2.dp.roundToPx() } + textMeasurer.measure(
                text = AnnotatedString(showAuthor),
                style = captionStyle,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                constraints = Constraints(maxWidth = textColWidthPx),
            ).size.height
        } else {
            0
        }
        val topRowH = maxOf(coverPx, titleH + authorH)
        val descH = if (showDesc.isNotBlank()) {
            with(density) { 6.dp.roundToPx() } + textMeasurer.measure(
                text = AnnotatedString(showDesc),
                style = captionStyle,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
                constraints = Constraints(maxWidth = innerWidthPx),
            ).size.height
        } else {
            0
        }
        val headerHeightPx = topRowH + descH + with(density) { 20.dp.roundToPx() } + dividerPx

        val plan = computePodcastDetailPaginationPlan(
            episodeCount = episodes.size,
            totalHeightPx = constraints.maxHeight,
            headerHeightPx = headerHeightPx,
            minCellHeightPx = minCellHeightPx,
            dividerPx = dividerPx,
        )

        LaunchedEffect(plan.totalPages) {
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
            (maxHeight - with(density) { headerHeightPx.toDp() }).coerceAtLeast(minCellHeightDp)
        } else {
            maxHeight
        }
        val slotHeight = (listAvailHeightDp - (pageRows - 1).dp) / pageRows
        val textBlockHeight = with(density) { 58.sp.toDp() }
        val spareHeight = slotHeight - textBlockHeight
        val titleMaxLines = if (pageRows == 1 && spareHeight < 10.dp) 1 else 2
        val verticalPadding = when {
            spareHeight >= 15.dp -> 6.dp
            spareHeight >= 12.dp -> 5.dp
            else -> 4.dp
        }
        val rowGap = if (spareHeight >= 15.dp) 3.dp else 2.dp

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
                        cachedThumbnailLookup = cachedThumbnailLookup,
                        thumbnailLoader = thumbnailLoader,
                        onClickDescription = onClickDescription,
                    )
                    EInkDivider(thickness = 1.dp)
                }

                if (episodes.isEmpty()) {
                    val emptyMsg = when {
                        isLoading -> "Loading episodes…"
                        !errorMessage.isNullOrBlank() -> errorMessage
                        else -> "No episodes found."
                    }
                    Box(
                        modifier = Modifier
                            .weight(1f)
                            .fillMaxWidth()
                            .padding(24.dp),
                        contentAlignment = Alignment.Center,
                    ) {
                        BasicText(
                            text = emptyMsg,
                            style = EInkTypography.body.copy(color = colors.inkSecondary),
                        )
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
                                    buildPodcastDetailEpisodeActions(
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
                                        titleMaxLines = titleMaxLines,
                                        verticalPadding = verticalPadding,
                                        rowGap = rowGap,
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
    cachedThumbnailLookup: (String) -> Bitmap?,
    thumbnailLoader: suspend (String, String?) -> Bitmap?,
    onClickDescription: () -> Unit,
) {
    val colors = EInkTheme.colors
    val title = detail?.title?.takeIf { it.isNotBlank() } ?: "Podcast"
    val author = detail?.author.orEmpty()
    val description = detail?.description.orEmpty()

    Box(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = horizontalPadding, vertical = 10.dp),
        contentAlignment = Alignment.Center,
    ) {
        Column(
            modifier = Modifier
                .widthIn(max = 680.dp)
                .fillMaxWidth(),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                PodcastCoverThumbnail(
                    podcastUuid = podcastUuid,
                    podcastTitle = title,
                    fallbackUrl = detail?.artworkUrl,
                    nonEInkMode = nonEInkMode,
                    cachedThumbnailLookup = cachedThumbnailLookup,
                    thumbnailLoader = thumbnailLoader,
                    cornerRadius = if (EInkTheme.style.isTonal) 8.dp else 4.dp,
                    modifier = Modifier.size(56.dp),
                )
                Column(
                    modifier = Modifier.weight(1f),
                    verticalArrangement = Arrangement.spacedBy(2.dp),
                ) {
                    BasicText(
                        text = title,
                        style = EInkTypography.rowTitle.copy(color = colors.ink),
                        maxLines = 2,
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
            }
            if (description.isNotBlank()) {
                BasicText(
                    text = description,
                    style = EInkTypography.caption.copy(color = colors.inkSecondary),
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
    val style = EInkTheme.style
    val sheetShape = if (style.isTonal) RoundedCornerShape(topStart = 16.dp, topEnd = 16.dp) else RectangleShape
    val sheetBg = if (style.isTonal) colors.surfaceElevated else colors.surface
    val shadowTint = colors.shadowTint()
    val sheetShadowModifier = if (style.overlayShadowElevation > 0.dp) {
        Modifier.shadow(
            elevation = style.overlayShadowElevation,
            shape = sheetShape,
            clip = false,
            ambientColor = shadowTint,
            spotColor = shadowTint,
        )
    } else {
        Modifier
    }

    Column(
        modifier = Modifier
            .widthIn(max = 680.dp)
            .fillMaxWidth()
            .then(sheetShadowModifier)
            .background(sheetBg, sheetShape)
            .pointerInput(Unit) {
                detectTapGestures { /* Consume taps inside sheet */ }
            },
    ) {
        if (style.isTonal) {
            EInkSheetHandle()
        } else {
            EInkDivider(thickness = style.barDividerWidth)
        }
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(start = 12.dp, end = 8.dp, top = 6.dp, bottom = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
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
            EInkIconButton(
                contentDescription = "Close Description",
                onClick = onDismiss,
                buttonSize = 32.dp,
                modifier = Modifier.size(32.dp),
            ) { fgColor ->
                CloseCrossGlyph(
                    color = fgColor,
                    modifier = Modifier.size(14.dp),
                )
            }
        }
        EInkDivider(thickness = 1.dp)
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
