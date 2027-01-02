package com.epod.podcasts.ui.screens

import android.graphics.Bitmap
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.epod.eink.ui.components.EInkButton
import com.epod.eink.ui.components.EInkDivider
import com.epod.eink.ui.components.EInkInlineAction
import com.epod.eink.ui.components.EInkInlineActionState
import com.epod.eink.ui.components.EInkScrollableList
import com.epod.eink.ui.components.EInkSwipeActionRow
import com.epod.eink.ui.components.EInkSwipeActionSpec
import com.epod.eink.ui.components.VerticalChevronGlyph
import com.epod.eink.ui.components.eInkCombinedClickable
import com.epod.eink.ui.theme.EInkTheme
import com.epod.eink.ui.theme.EInkTypography
import com.epod.podcasts.data.db.FeedEpisodeEntity
import com.epod.podcasts.data.db.QueuedEpisodeEntity

@Composable
internal fun QueueFeedTabBody(
    feedEpisodes: List<FeedEpisodeEntity>,
    isFeedLoading: Boolean,
    isSyncing: Boolean,
    isFeedLoadingMore: Boolean,
    canLoadMoreFeed: Boolean,
    feedBackfillError: String?,
    nonEInkMode: Boolean,
    feedListState: LazyListState,
    chromePadding: PaddingValues,
    visibleTopBarBottomPx: () -> Int,
    rowHorizontalPadding: Dp,
    feedPage: Int,
    feedTotalPages: Int,
    onFeedPageChange: (Int) -> Unit,
    onFeedTotalPagesChanged: (Int) -> Unit,
    inlineActionState: EInkInlineActionState,
    nowPlayingUuid: String?,
    queuedByUuid: Map<String, QueuedEpisodeEntity>,
    nowEpochMs: Long,
    cachedThumbnailLookup: (String) -> Bitmap?,
    thumbnailLoader: suspend (String, String?) -> Bitmap?,
    artworkVersion: Long,
    onSyncNow: () -> Unit,
    onLoadMoreFeed: () -> Unit,
    onRetryLoadMoreFeed: () -> Unit,
    onPlayFeedEpisodeNow: (FeedEpisodeEntity) -> Unit,
    onPlayFeedNext: (FeedEpisodeEntity) -> Unit,
    onPlayFeedLast: (FeedEpisodeEntity) -> Unit,
    onFeedEpisodeClicked: (FeedEpisodeEntity) -> Unit,
) {
    val colors = EInkTheme.colors
    if (feedEpisodes.isEmpty()) {
        val emptyText = if (isFeedLoading || isSyncing) {
            "Loading feed…"
        } else {
            "No recent episodes.\nPull down to refresh."
        }
        CenteredBodyMessage(emptyText)
        return
    }
    val feedFooterContent: (@Composable () -> Unit)? = when {
        isFeedLoadingMore -> {
            {
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = rowHorizontalPadding, vertical = 14.dp),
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
                        .padding(horizontal = rowHorizontalPadding, vertical = 12.dp),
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
        onPageChange = onFeedPageChange,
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
        onTotalPagesChanged = onFeedTotalPagesChanged,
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
        val feedDisplay = remember(episode, nowPlayingUuid, queuedByUuid) {
            episode.withQueuedOverlay(nowPlayingUuid, queuedByUuid)
        }
        FeedEpisodeRow(
            episode = feedDisplay.effectiveEpisode,
            nowEpochMs = nowEpochMs,
            isNowPlaying = feedDisplay.isNowPlaying,
            isQueued = feedDisplay.isQueued,
            titleMaxLines = titleMaxLines,
            verticalPadding = verticalPadding,
            rowGap = rowGap,
            horizontalPadding = rowHorizontalPadding,
            nonEInkMode = nonEInkMode,
            cachedThumbnailLookup = cachedThumbnailLookup,
            thumbnailLoader = thumbnailLoader,
            artworkVersion = artworkVersion,
            modifier = rowModifier,
        )
    }
}

@Composable
internal fun QueueUpNextTabBody(
    nowPlaying: QueuedEpisodeEntity?,
    upNextEpisodes: List<QueuedEpisodeEntity>,
    displayedUpNextEpisodes: List<QueuedEpisodeEntity>,
    nonEInkMode: Boolean,
    queueListState: LazyListState,
    dragState: UpNextDragReorderState,
    chromePadding: PaddingValues,
    isSyncing: Boolean,
    visibleTopBarBottomPx: () -> Int,
    rowHorizontalPadding: Dp,
    queuePage: Int,
    onQueuePageChange: (Int) -> Unit,
    onQueueTotalPagesChanged: (Int) -> Unit,
    onQueueRowsPerPageChanged: (Int) -> Unit,
    inlineActionState: EInkInlineActionState,
    onSyncNow: () -> Unit,
    onMoveUpNextEpisodeBy: (QueuedEpisodeEntity, Int) -> Unit,
    onReorderUpNext: (orderedTailUuids: List<String>, expectedHeadUuid: String?) -> Unit,
    onPlayUpNextNext: (QueuedEpisodeEntity) -> Unit,
    onPlayUpNextLast: (QueuedEpisodeEntity) -> Unit,
    onPlayQueueEpisodeNow: (QueuedEpisodeEntity) -> Unit,
    onRemoveFromUpNext: (QueuedEpisodeEntity) -> Unit,
    onEpisodeClicked: (QueuedEpisodeEntity) -> Unit,
) {
    if (nowPlaying == null) {
        CenteredBodyMessage("Your Up Next queue is empty.")
        return
    }
    if (upNextEpisodes.isEmpty()) {
        CenteredBodyMessage("No more episodes up next.")
        return
    }
    val showDragHandles = nonEInkMode && displayedUpNextEpisodes.size >= 2

    HomeEpisodeTabList(
        items = displayedUpNextEpisodes,
        nonEInkMode = nonEInkMode,
        listState = queueListState,
        chromePadding = chromePadding,
        isRefreshing = isSyncing,
        visibleTopBarBottomPx = visibleTopBarBottomPx,
        currentPage = queuePage,
        onPageChange = onQueuePageChange,
        onUserPageFlip = { inlineActionState.dismiss() },
        onTotalPagesChanged = onQueueTotalPagesChanged,
        onRowsPerPageChanged = onQueueRowsPerPageChanged,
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
            horizontalPadding = rowHorizontalPadding,
            dragHandleContent = dragHandle,
            modifier = rowModifier,
        )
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
