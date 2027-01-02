package com.epod.podcasts.ui.screens

import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.scrollBy
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.positionChange
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.compose.ui.zIndex
import com.epod.eink.ui.components.DragHandleGlyph
import com.epod.eink.ui.theme.EInkTheme
import com.epod.podcasts.ui.PodcastsHomeTab
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.isActive
import com.epod.podcasts.data.db.QueuedEpisodeEntity

@Stable
internal class UpNextDragReorderState {
    var draggingUuid by mutableStateOf<String?>(null)
    var dragVisualCenterY by mutableFloatStateOf(0f)
    var workingOrderUuids by mutableStateOf<List<String>?>(null)
    var optimisticOrderUuids by mutableStateOf<List<String>?>(null)
    var dragStartHeadUuid by mutableStateOf<String?>(null)
    var dragStartTailSet by mutableStateOf<Set<String>>(emptySet())

    fun start(uuid: String, initialOrder: List<String>, headUuid: String?, initialCenterY: Float) {
        draggingUuid = uuid
        dragVisualCenterY = initialCenterY
        workingOrderUuids = initialOrder
        optimisticOrderUuids = null
        dragStartHeadUuid = headUuid
        dragStartTailSet = initialOrder.toHashSet()
    }

    fun abort() {
        draggingUuid = null
        dragVisualCenterY = 0f
        workingOrderUuids = null
        optimisticOrderUuids = null
    }

    fun finish(cancelled: Boolean, originalOrder: List<String>): List<String>? {
        val committed = if (!cancelled) workingOrderUuids else null
        draggingUuid = null
        dragVisualCenterY = 0f
        workingOrderUuids = null
        if (committed != null && committed != originalOrder) {
            optimisticOrderUuids = committed
            return committed
        }
        return null
    }
}

internal fun evaluateUpNextDragSwap(
    dragState: UpNextDragReorderState,
    queueListState: LazyListState,
): Boolean {
    val draggingId = dragState.draggingUuid ?: return false
    val order = dragState.workingOrderUuids ?: return false
    val currentIdx = order.indexOf(draggingId)
    val visibleItems = queueListState.layoutInfo.visibleItemsInfo
    val currentInfo = visibleItems.firstOrNull { it.key == draggingId }
    if (currentIdx < 0 || currentInfo == null) return false

    val visualCenter = dragState.dragVisualCenterY
    val nextUuid = order.getOrNull(currentIdx + 1)
    val nextInfo = nextUuid?.let { id -> visibleItems.firstOrNull { it.key == id } }
    val prevUuid = order.getOrNull(currentIdx - 1)
    val prevInfo = prevUuid?.let { id -> visibleItems.firstOrNull { it.key == id } }

    if (nextInfo != null &&
        nextInfo.offset > currentInfo.offset &&
        visualCenter > nextInfo.offset + nextInfo.size * 0.5f
    ) {
        val mutable = order.toMutableList()
        mutable[currentIdx] = nextUuid
        mutable[currentIdx + 1] = draggingId
        dragState.workingOrderUuids = mutable
        return true
    } else if (prevInfo != null &&
        prevInfo.offset < currentInfo.offset &&
        visualCenter < prevInfo.offset + prevInfo.size * 0.5f
    ) {
        val mutable = order.toMutableList()
        mutable[currentIdx] = prevUuid
        mutable[currentIdx - 1] = draggingId
        dragState.workingOrderUuids = mutable
        return true
    }
    return false
}

@Composable
internal fun rememberUpNextDragReorderState(
    nowPlayingUuid: String?,
    upNextEpisodes: List<QueuedEpisodeEntity>,
    nonEInkMode: Boolean,
    selectedTab: PodcastsHomeTab,
    queueListState: LazyListState,
): UpNextDragReorderState {
    val dragState = remember { UpNextDragReorderState() }
    val haptic = LocalHapticFeedback.current
    val density = LocalDensity.current

    // Keyed on ordered UUID list so Room confirming a same-set reorder clears optimisticOrderUuids immediately.
    val upNextOrderUuids = remember(upNextEpisodes) { upNextEpisodes.map { it.uuid } }
    val upNextUuidSet = remember(upNextOrderUuids) { upNextOrderUuids.toHashSet() }
    LaunchedEffect(nowPlayingUuid, upNextOrderUuids, nonEInkMode, selectedTab) {
        if (!nonEInkMode || selectedTab != PodcastsHomeTab.UP_NEXT) {
            dragState.abort()
            return@LaunchedEffect
        }
        if (dragState.draggingUuid != null) {
            if (nowPlayingUuid != dragState.dragStartHeadUuid || upNextUuidSet != dragState.dragStartTailSet) {
                dragState.abort()
            }
        } else if (dragState.optimisticOrderUuids != null) {
            if (upNextOrderUuids == dragState.optimisticOrderUuids ||
                nowPlayingUuid != dragState.dragStartHeadUuid ||
                upNextUuidSet != dragState.dragStartTailSet
            ) {
                dragState.optimisticOrderUuids = null
            }
        }
    }

    LaunchedEffect(dragState.optimisticOrderUuids) {
        if (dragState.optimisticOrderUuids != null) {
            delay(700L)
            dragState.optimisticOrderUuids = null
        }
    }

    LaunchedEffect(dragState.draggingUuid) {
        val activeDragUuid = dragState.draggingUuid ?: return@LaunchedEffect
        val edgeZonePx = with(density) { 48.dp.toPx() }
        val maxStepPx = with(density) { 10.dp.toPx() }
        snapshotFlow {
            val layoutInfo = queueListState.layoutInfo
            val currentInfo = layoutInfo.visibleItemsInfo.firstOrNull { it.key == activeDragUuid }
            if (currentInfo == null) {
                0f
            } else {
                val visualTop = dragState.dragVisualCenterY - currentInfo.size * 0.5f
                val visualBottom = dragState.dragVisualCenterY + currentInfo.size * 0.5f
                val vpStart = layoutInfo.viewportStartOffset + layoutInfo.beforeContentPadding
                val vpEnd = layoutInfo.viewportEndOffset - layoutInfo.afterContentPadding
                when {
                    visualTop < vpStart + edgeZonePx && queueListState.canScrollBackward -> -maxStepPx
                    visualBottom > vpEnd - edgeZonePx && queueListState.canScrollForward -> maxStepPx
                    else -> 0f
                }
            }
        }
            .distinctUntilChanged()
            .collectLatest { delta ->
                if (delta == 0f) return@collectLatest
                while (isActive && dragState.draggingUuid == activeDragUuid) {
                    withFrameNanos { }
                    val consumed = queueListState.scrollBy(delta)
                    if (consumed != 0f) {
                        if (evaluateUpNextDragSwap(dragState, queueListState)) {
                            haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                        }
                    } else {
                        break
                    }
                }
            }
    }

    return dragState
}

internal fun upNextDraggingItemModifier(
    episodeUuid: String,
    dragState: UpNextDragReorderState,
    queueListState: LazyListState,
): Modifier = if (dragState.draggingUuid == episodeUuid) {
    Modifier
        .zIndex(1f)
        .graphicsLayer {
            val info = queueListState.layoutInfo.visibleItemsInfo
                .firstOrNull { it.key == episodeUuid }
            translationY = if (info != null) {
                dragState.dragVisualCenterY - (info.offset + info.size * 0.5f)
            } else {
                0f
            }
        }
} else {
    Modifier
}

@Composable
internal fun UpNextDragHandle(
    episode: QueuedEpisodeEntity,
    displayedUpNextEpisodes: List<QueuedEpisodeEntity>,
    nowPlayingUuid: String?,
    dragState: UpNextDragReorderState,
    queueListState: LazyListState,
    onReorderUpNext: (orderedTailUuids: List<String>, expectedHeadUuid: String?) -> Unit,
    episodeIndex: Int = displayedUpNextEpisodes.indexOfFirst { it.uuid == episode.uuid },
    onMoveUpNextEpisodeBy: (QueuedEpisodeEntity, Int) -> Unit = { _, _ -> },
) {
    val colors = EInkTheme.colors
    val haptic = LocalHapticFeedback.current
    val latestDisplayedUpNext by rememberUpdatedState(displayedUpNextEpisodes)
    val latestNowPlayingUuid by rememberUpdatedState(nowPlayingUuid)
    val latestOnReorderUpNext by rememberUpdatedState(onReorderUpNext)
    val latestEpisode by rememberUpdatedState(episode)
    val latestOnMoveUpNextEpisodeBy by rememberUpdatedState(onMoveUpNextEpisodeBy)
    var handleCoords by remember { mutableStateOf<LayoutCoordinates?>(null) }

    Box(
        modifier = Modifier
            .defaultMinSize(minWidth = 36.dp, minHeight = 40.dp)
            .onGloballyPositioned { handleCoords = it }
            .semantics(mergeDescendants = true) {
                contentDescription = "Reorder ${episode.title}"
                val actions = ArrayList<CustomAccessibilityAction>(2)
                if (episodeIndex > 0) {
                    actions.add(
                        CustomAccessibilityAction("Move Up") {
                            latestOnMoveUpNextEpisodeBy(latestEpisode, -1)
                            true
                        },
                    )
                }
                if (episodeIndex in 0 until displayedUpNextEpisodes.lastIndex) {
                    actions.add(
                        CustomAccessibilityAction("Move Down") {
                            latestOnMoveUpNextEpisodeBy(latestEpisode, 1)
                            true
                        },
                    )
                }
                if (actions.isNotEmpty()) {
                    customActions = actions
                }
            }
            .pointerInput(episode.uuid) {
                awaitEachGesture {
                    val down = awaitFirstDown(requireUnconsumed = false)
                    down.consume()
                    val startOrder = latestDisplayedUpNext.map { it.uuid }
                    val headAtStart = latestNowPlayingUuid
                    val startCenterY = queueListState.layoutInfo.visibleItemsInfo
                        .firstOrNull { it.key == episode.uuid }
                        ?.let { it.offset + it.size * 0.5f }
                        ?: 0f
                    dragState.start(
                        uuid = episode.uuid,
                        initialOrder = startOrder,
                        headUuid = headAtStart,
                        initialCenterY = startCenterY,
                    )
                    var lastRootY = handleCoords
                        ?.takeIf { it.isAttached }
                        ?.localToRoot(down.position)
                        ?.y
                    haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                    var cancelled = false
                    var completedNormally = false
                    try {
                        while (true) {
                            val event = awaitPointerEvent()
                            val change = event.changes.firstOrNull { it.id == down.id }
                            if (change == null) {
                                cancelled = true
                                break
                            }
                            change.consume()
                            if (!change.pressed) break
                            if (dragState.draggingUuid != episode.uuid) {
                                cancelled = true
                                break
                            }
                            val currentRootY = handleCoords
                                ?.takeIf { it.isAttached }
                                ?.localToRoot(change.position)
                                ?.y
                            val dy = if (currentRootY != null && lastRootY != null) {
                                currentRootY - lastRootY
                            } else {
                                change.positionChange().y
                            }
                            if (currentRootY != null) {
                                lastRootY = currentRootY
                            }
                            if (dy != 0f) {
                                dragState.dragVisualCenterY += dy
                                if (evaluateUpNextDragSwap(dragState, queueListState)) {
                                    haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                }
                            }
                        }
                        completedNormally = true
                    } finally {
                        if (dragState.draggingUuid == episode.uuid) {
                            val finalOrder = dragState.finish(
                                cancelled = cancelled || !completedNormally,
                                originalOrder = startOrder,
                            )
                            if (finalOrder != null && finalOrder != startOrder) {
                                latestOnReorderUpNext(finalOrder, headAtStart)
                            }
                        }
                    }
                }
            },
        contentAlignment = Alignment.Center,
    ) {
        DragHandleGlyph(
            color = colors.inkSecondary,
            modifier = Modifier.size(18.dp),
        )
    }
}
