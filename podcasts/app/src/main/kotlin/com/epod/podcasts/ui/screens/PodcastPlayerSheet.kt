package com.epod.podcasts.ui.screens

import android.graphics.Bitmap
import androidx.activity.compose.BackHandler
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.FastOutLinearInEasing
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.nestedscroll.NestedScrollConnection
import androidx.compose.ui.input.nestedscroll.NestedScrollSource
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.positionChange
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.Velocity
import androidx.compose.ui.unit.dp
import androidx.compose.ui.util.fastAny
import com.epod.eink.ui.components.LocalEInkRouteActive
import com.epod.eink.ui.components.eInkClickable
import com.epod.eink.ui.theme.EInkTheme
import com.epod.podcasts.data.ChapterExtractor
import com.epod.podcasts.data.QueuedEpisodeEntity
import com.epod.podcasts.playback.PlaybackState
import com.epod.podcasts.ui.AppRoute
import com.epod.podcasts.ui.NotesChaptersUiState
import com.epod.podcasts.ui.NowPlayingTopBarMode
import com.epod.podcasts.ui.sanitizePodcastsReturnRoute
import kotlin.math.abs
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.launch

internal const val PLAYER_PAGE_CHAPTERS = 0
internal const val PLAYER_PAGE_NOW_PLAYING = 1
internal const val PLAYER_PAGE_DESCRIPTION = 2
internal const val PLAYER_PAGE_COUNT = 3

private const val SHEET_EXPAND_MS = 240
private const val SHEET_COLLAPSE_MS = 200
private const val SHEET_EXPAND_COMMIT_FRACTION = 0.22f
private const val SHEET_COLLAPSE_COMMIT_FRACTION = 0.25f

internal fun routeToPlayerPage(route: AppRoute): Int = when (route) {
    is AppRoute.Chapters -> PLAYER_PAGE_CHAPTERS
    AppRoute.NowPlaying -> PLAYER_PAGE_NOW_PLAYING
    is AppRoute.Description -> PLAYER_PAGE_DESCRIPTION
    else -> PLAYER_PAGE_NOW_PLAYING
}

internal fun isPlayerSheetRoute(route: AppRoute): Boolean = when (route) {
    AppRoute.NowPlaying,
    is AppRoute.Chapters,
    is AppRoute.Description -> true
    else -> false
}

internal fun resolveEffectivePlayerRoute(route: AppRoute): AppRoute = when (route) {
    is AppRoute.Settings -> sanitizePodcastsReturnRoute(route.returnTo)
    is AppRoute.UiFontPicker -> sanitizePodcastsReturnRoute(route.returnTo)
    is AppRoute.DevSettings -> sanitizePodcastsReturnRoute(route.returnTo)
    else -> route
}

internal fun isPlayerPagerScrollEnabled(
    hasEpisode: Boolean,
    topBarMode: NowPlayingTopBarMode,
    isSeekBarInteracting: Boolean,
): Boolean = hasEpisode &&
    topBarMode == NowPlayingTopBarMode.Default &&
    !isSeekBarInteracting

internal fun shouldCommitSheetExpand(
    progress: Float,
    velocityY: Float,
    flingVelocityPx: Float,
    cancelVelocityPx: Float,
): Boolean = (progress >= SHEET_EXPAND_COMMIT_FRACTION && velocityY <= cancelVelocityPx) ||
    (velocityY <= -flingVelocityPx && progress > 0.04f)

internal fun shouldCommitSheetCollapse(
    progress: Float,
    velocityY: Float,
    flingVelocityPx: Float,
    cancelVelocityPx: Float,
): Boolean {
    val dragFraction = 1f - progress
    return (dragFraction >= SHEET_COLLAPSE_COMMIT_FRACTION && velocityY >= -cancelVelocityPx) ||
        (velocityY >= flingVelocityPx && dragFraction > 0.05f)
}

/**
 * Non-E-Ink animated Podcasts player sheet host. Keeps [baseContent] (`QueueScreen`) mounted
 * underneath, supports 1:1 finger-tracking drag up from `PinnedNowPlayingBar` and drag down
 * from `NowPlaying`, top bar, top-of-scroll in `Chapters`/`Description`, or empty states,
 * and hosts `Chapters <-> Now Playing <-> Description` in a 3-pane [HorizontalPager].
 */
@Composable
fun PodcastPlayerSheetHost(
    route: AppRoute,
    playbackState: PlaybackState,
    nowPlayingEpisode: QueuedEpisodeEntity?,
    notesState: NotesChaptersUiState,
    isLoggedIn: Boolean,
    playbackSpeed: Float,
    topBarMode: NowPlayingTopBarMode,
    artworkBitmap: Bitmap?,
    onExpandToNowPlaying: () -> Unit,
    onCollapseToQueue: () -> Unit,
    onOpenChapters: () -> Unit,
    onOpenDescription: () -> Unit,
    onPreloadNotesAndChapters: () -> Unit,
    onResetTopBarMode: () -> Unit,
    onChapterOrTimestampClick: (Long) -> Unit,
    onTogglePlayPause: () -> Unit,
    onSkipBack15s: () -> Unit,
    onSkipForward30s: () -> Unit,
    onPreviousChapter: () -> Unit,
    onNextChapter: () -> Unit,
    onSeekTo: (Long) -> Unit,
    onSpeedButtonClicked: () -> Unit,
    onSpeedSelected: (Float) -> Unit,
    onMarkPlayedClicked: () -> Unit,
    onConfirmMarkPlayed: () -> Unit,
    onCancelMarkPlayed: () -> Unit,
    modifier: Modifier = Modifier,
    appliedHorizontalCutoutDp: Dp = 0.dp,
    nonEInkMode: Boolean = true,
    baseContent: @Composable (miniPlayerDragModifier: Modifier) -> Unit,
) {
    val colors = EInkTheme.colors
    val scope = rememberCoroutineScope()
    val density = LocalDensity.current
    val parentRouteActive = LocalEInkRouteActive.current

    val effectivePlayerRoute = resolveEffectivePlayerRoute(route)
    val isExpandedRoute = isPlayerSheetRoute(effectivePlayerRoute)
    val activeEpisodeUuid = playbackState.episodeUuid ?: nowPlayingEpisode?.uuid
    val hasEpisode = activeEpisodeUuid != null

    val latestIsExpandedRoute by rememberUpdatedState(isExpandedRoute)
    val latestEffectivePlayerRoute by rememberUpdatedState(effectivePlayerRoute)
    val latestHasEpisode by rememberUpdatedState(hasEpisode)
    val latestTopBarMode by rememberUpdatedState(topBarMode)
    val latestOnExpandToNowPlaying by rememberUpdatedState(onExpandToNowPlaying)
    val latestOnCollapseToQueue by rememberUpdatedState(onCollapseToQueue)
    val latestOnOpenChapters by rememberUpdatedState(onOpenChapters)
    val latestOnOpenDescription by rememberUpdatedState(onOpenDescription)
    val latestOnPreloadNotesAndChapters by rememberUpdatedState(onPreloadNotesAndChapters)
    val latestOnResetTopBarMode by rememberUpdatedState(onResetTopBarMode)

    // Starts settled on Frame 1 (1f for cold-start NowPlaying/Chapters/Description, 0f for Queue).
    val sheetProgress = remember { Animatable(if (isExpandedRoute) 1f else 0f) }
    var isSheetMounted by remember { mutableStateOf(isExpandedRoute) }
    var isDraggingSheet by remember { mutableStateOf(false) }
    var isNestedDragging by remember { mutableStateOf(false) }
    var containerHeightPx by remember { mutableIntStateOf(0) }
    var isSeekBarInteracting by remember { mutableStateOf(false) }

    if (isExpandedRoute) {
        isSheetMounted = true
    }

    val pagerState = rememberPagerState(
        initialPage = routeToPlayerPage(effectivePlayerRoute),
        pageCount = { PLAYER_PAGE_COUNT },
    )

    val flingVelocityPx = with(density) { 420.dp.toPx() }
    val cancelVelocityPx = with(density) { 220.dp.toPx() }
    val effectiveHeightPx = {
        containerHeightPx.toFloat().coerceAtLeast(with(density) { 400.dp.toPx() })
    }

    val triggerCollapse: () -> Unit = {
        latestOnResetTopBarMode()
        latestOnCollapseToQueue()
    }

    // Sync sheet open/close with route changes (tap mini-player, tap collapse chevron, BackHandler).
    LaunchedEffect(isExpandedRoute) {
        isNestedDragging = false
        if (isExpandedRoute) {
            isSheetMounted = true
            latestOnPreloadNotesAndChapters()
            if (!isDraggingSheet) {
                sheetProgress.animateTo(
                    targetValue = 1f,
                    animationSpec = tween(durationMillis = SHEET_EXPAND_MS, easing = FastOutSlowInEasing),
                )
            }
        } else {
            isSeekBarInteracting = false
            if (!isDraggingSheet) {
                sheetProgress.animateTo(
                    targetValue = 0f,
                    animationSpec = tween(durationMillis = SHEET_COLLAPSE_MS, easing = FastOutLinearInEasing),
                )
                if (!latestIsExpandedRoute && !isDraggingSheet) {
                    isSheetMounted = false
                }
            }
        }
    }

    // Preload notes/chapters if active episode changes while expanded.
    LaunchedEffect(isExpandedRoute, activeEpisodeUuid) {
        if (isExpandedRoute && activeEpisodeUuid != null) {
            latestOnPreloadNotesAndChapters()
        }
    }

    // Sync route -> pagerState (snap when expanding from Queue, smooth animate while expanded).
    var wasExpanded by remember { mutableStateOf(isExpandedRoute) }
    LaunchedEffect(isExpandedRoute, effectivePlayerRoute) {
        if (!isExpandedRoute) {
            wasExpanded = false
            return@LaunchedEffect
        }
        val targetPage = routeToPlayerPage(effectivePlayerRoute)
        if (!wasExpanded) {
            wasExpanded = true
            if (pagerState.currentPage != targetPage) {
                pagerState.scrollToPage(targetPage)
            }
        } else if (pagerState.currentPage != targetPage) {
            pagerState.animateScrollToPage(targetPage)
        }
    }

    // Sync user pager swipes -> route without ping-pong loops.
    LaunchedEffect(pagerState) {
        snapshotFlow { pagerState.settledPage to pagerState.isScrollInProgress }
            .distinctUntilChanged()
            .collect { (settled, scrolling) ->
                if (scrolling || !latestIsExpandedRoute) return@collect
                val routePage = routeToPlayerPage(latestEffectivePlayerRoute)
                if (settled != routePage) {
                    when (settled) {
                        PLAYER_PAGE_CHAPTERS -> if (latestHasEpisode) latestOnOpenChapters()
                        PLAYER_PAGE_NOW_PLAYING -> latestOnExpandToNowPlaying()
                        PLAYER_PAGE_DESCRIPTION -> if (latestHasEpisode) latestOnOpenDescription()
                    }
                }
            }
    }

    // BackHandler precedence: topBarMode reset -> Chapters/Description back to NowPlaying -> collapse to Queue.
    BackHandler(enabled = parentRouteActive && isExpandedRoute) {
        when {
            latestTopBarMode != NowPlayingTopBarMode.Default -> {
                latestOnResetTopBarMode()
            }
            pagerState.currentPage != PLAYER_PAGE_NOW_PLAYING -> {
                latestOnExpandToNowPlaying()
            }
            else -> {
                triggerCollapse()
            }
        }
    }

    val finishExpandDrag: (cancelled: Boolean, velocityY: Float) -> Unit = { cancelled, velocityY ->
        isDraggingSheet = false
        val committed = !cancelled && shouldCommitSheetExpand(
            progress = sheetProgress.value,
            velocityY = velocityY,
            flingVelocityPx = flingVelocityPx,
            cancelVelocityPx = cancelVelocityPx,
        )
        if (committed) {
            latestOnExpandToNowPlaying()
            scope.launch {
                sheetProgress.animateTo(
                    targetValue = 1f,
                    animationSpec = tween(durationMillis = SHEET_EXPAND_MS, easing = FastOutSlowInEasing),
                )
                withFrameNanos { }
                if (!latestIsExpandedRoute && !isDraggingSheet) {
                    sheetProgress.animateTo(
                        targetValue = 0f,
                        animationSpec = tween(durationMillis = SHEET_COLLAPSE_MS, easing = FastOutLinearInEasing),
                    )
                    if (!latestIsExpandedRoute && !isDraggingSheet) {
                        isSheetMounted = false
                    }
                }
            }
        } else {
            scope.launch {
                sheetProgress.animateTo(
                    targetValue = 0f,
                    animationSpec = tween(durationMillis = SHEET_COLLAPSE_MS, easing = FastOutSlowInEasing),
                )
                if (!latestIsExpandedRoute && !isDraggingSheet) {
                    isSheetMounted = false
                }
            }
        }
    }

    val finishCollapseDrag: (cancelled: Boolean, velocityY: Float) -> Unit = { cancelled, velocityY ->
        isDraggingSheet = false
        val committed = !cancelled && shouldCommitSheetCollapse(
            progress = sheetProgress.value,
            velocityY = velocityY,
            flingVelocityPx = flingVelocityPx,
            cancelVelocityPx = cancelVelocityPx,
        )
        if (committed) {
            triggerCollapse()
            scope.launch {
                sheetProgress.animateTo(
                    targetValue = 0f,
                    animationSpec = tween(durationMillis = SHEET_COLLAPSE_MS, easing = FastOutLinearInEasing),
                )
                withFrameNanos { }
                if (!latestIsExpandedRoute && !isDraggingSheet) {
                    isSheetMounted = false
                } else if (latestIsExpandedRoute && !isDraggingSheet) {
                    sheetProgress.animateTo(
                        targetValue = 1f,
                        animationSpec = tween(durationMillis = SHEET_EXPAND_MS, easing = FastOutSlowInEasing),
                    )
                }
            }
        } else {
            scope.launch {
                sheetProgress.animateTo(
                    targetValue = 1f,
                    animationSpec = tween(durationMillis = SHEET_EXPAND_MS, easing = FastOutSlowInEasing),
                )
            }
        }
    }

    val miniPlayerDragModifier = if (hasEpisode) {
        Modifier.pointerInput(Unit) {
            val touchSlop = viewConfiguration.touchSlop
            awaitEachGesture {
                val down = awaitFirstDown(requireUnconsumed = false)
                if (!latestHasEpisode || latestIsExpandedRoute) return@awaitEachGesture
                val pointerId = down.id
                var totalDx = 0f
                var totalDy = 0f
                var locked = false
                var cancelled = false
                var lastY = down.position.y
                var lastTimeMs = down.uptimeMillis
                var velocityY = 0f

                while (true) {
                    val event = awaitPointerEvent()
                    val change = event.changes.firstOrNull { it.id == pointerId }
                    if (change == null) {
                        cancelled = true
                        break
                    }
                    if (!change.pressed) {
                        break
                    }

                    if (!locked) {
                        if (change.isConsumed || event.changes.fastAny { it.isConsumed }) {
                            cancelled = true
                            break
                        }
                        val delta = change.positionChange()
                        totalDx += delta.x
                        totalDy += delta.y
                        val absX = abs(totalDx)
                        val absY = abs(totalDy)
                        if (absX > touchSlop || absY > touchSlop) {
                            if (absX >= absY || totalDy >= 0f) {
                                cancelled = true
                                break
                            }
                            locked = true
                            isDraggingSheet = true
                            isSheetMounted = true
                            latestOnPreloadNotesAndChapters()
                            scope.launch {
                                if (pagerState.currentPage != PLAYER_PAGE_NOW_PLAYING) {
                                    pagerState.scrollToPage(PLAYER_PAGE_NOW_PLAYING)
                                }
                            }
                            change.consume()
                            lastY = change.position.y
                            lastTimeMs = change.uptimeMillis
                            val h = effectiveHeightPx()
                            val nextProgress = (-totalDy / h).coerceIn(0f, 1f)
                            scope.launch { sheetProgress.snapTo(nextProgress) }
                        }
                    } else {
                        change.consume()
                        val deltaY = change.positionChange().y
                        totalDy = (totalDy + deltaY).coerceAtMost(0f)
                        val dtMs = (change.uptimeMillis - lastTimeMs).coerceAtLeast(1L)
                        velocityY = (change.position.y - lastY) / (dtMs / 1000f)
                        lastY = change.position.y
                        lastTimeMs = change.uptimeMillis
                        val h = effectiveHeightPx()
                        val nextProgress = (-totalDy / h).coerceIn(0f, 1f)
                        scope.launch { sheetProgress.snapTo(nextProgress) }
                    }
                }

                if (locked) {
                    finishExpandDrag(cancelled, velocityY)
                }
            }
        }
    } else {
        Modifier
    }

    val collapseNestedScrollConnection = remember {
        object : NestedScrollConnection {
            override fun onPreScroll(available: Offset, source: NestedScrollSource): Offset {
                if (source != NestedScrollSource.UserInput) return Offset.Zero
                if (isNestedDragging && sheetProgress.value < 1f && available.y < 0f) {
                    val h = effectiveHeightPx()
                    val currentDrag = (1f - sheetProgress.value) * h
                    val nextDrag = (currentDrag + available.y).coerceAtLeast(0f)
                    val consumedY = nextDrag - currentDrag
                    if (nextDrag == 0f) {
                        isNestedDragging = false
                        isDraggingSheet = false
                    }
                    scope.launch { sheetProgress.snapTo((1f - nextDrag / h).coerceIn(0f, 1f)) }
                    return Offset(0f, consumedY)
                }
                return Offset.Zero
            }

            override fun onPostScroll(
                consumed: Offset,
                available: Offset,
                source: NestedScrollSource,
            ): Offset {
                if (source != NestedScrollSource.UserInput) return Offset.Zero
                if (latestIsExpandedRoute && available.y > 0f && consumed.y == 0f) {
                    isNestedDragging = true
                    isDraggingSheet = true
                    val h = effectiveHeightPx()
                    val currentDrag = (1f - sheetProgress.value) * h
                    val nextDrag = (currentDrag + available.y).coerceAtLeast(0f)
                    scope.launch { sheetProgress.snapTo((1f - nextDrag / h).coerceIn(0f, 1f)) }
                    return Offset(0f, available.y)
                }
                return Offset.Zero
            }

            override suspend fun onPreFling(available: Velocity): Velocity {
                if (isNestedDragging) {
                    isNestedDragging = false
                    finishCollapseDrag(false, available.y)
                    return Velocity(0f, available.y)
                }
                return Velocity.Zero
            }
        }
    }

    val sheetCollapseDragModifier = Modifier
        .nestedScroll(collapseNestedScrollConnection)
        .pointerInput(Unit) {
            val touchSlop = viewConfiguration.touchSlop
            awaitEachGesture {
                val down = awaitFirstDown(requireUnconsumed = false)
                if (!latestIsExpandedRoute) return@awaitEachGesture
                val pointerId = down.id
                var totalDx = 0f
                var totalDy = 0f
                var locked = false
                var cancelled = false
                var lastY = down.position.y
                var lastTimeMs = down.uptimeMillis
                var velocityY = 0f

                while (true) {
                    val event = awaitPointerEvent()
                    val change = event.changes.firstOrNull { it.id == pointerId }
                    if (change == null) {
                        cancelled = true
                        break
                    }
                    if (!change.pressed) {
                        break
                    }

                    if (!locked) {
                        if (change.isConsumed || event.changes.fastAny { it.isConsumed }) {
                            cancelled = true
                            break
                        }
                        val delta = change.positionChange()
                        totalDx += delta.x
                        totalDy += delta.y
                        val absX = abs(totalDx)
                        val absY = abs(totalDy)
                        if (absX > touchSlop || absY > touchSlop) {
                            if (absX >= absY || totalDy <= 0f) {
                                cancelled = true
                                break
                            }
                            locked = true
                            isDraggingSheet = true
                            change.consume()
                            lastY = change.position.y
                            lastTimeMs = change.uptimeMillis
                            val h = effectiveHeightPx()
                            val nextProgress = (1f - totalDy / h).coerceIn(0f, 1f)
                            scope.launch { sheetProgress.snapTo(nextProgress) }
                        }
                    } else {
                        change.consume()
                        val deltaY = change.positionChange().y
                        totalDy = (totalDy + deltaY).coerceAtLeast(0f)
                        val dtMs = (change.uptimeMillis - lastTimeMs).coerceAtLeast(1L)
                        velocityY = (change.position.y - lastY) / (dtMs / 1000f)
                        lastY = change.position.y
                        lastTimeMs = change.uptimeMillis
                        val h = effectiveHeightPx()
                        val nextProgress = (1f - totalDy / h).coerceIn(0f, 1f)
                        scope.launch { sheetProgress.snapTo(nextProgress) }
                    }
                }

                if (locked) {
                    finishCollapseDrag(cancelled, velocityY)
                }
            }
        }

    Box(
        modifier = modifier
            .fillMaxSize()
            .onSizeChanged { containerHeightPx = it.height },
    ) {
        // Base QueueScreen stays mounted underneath with subtle scale parallax while sheet is open.
        Box(
            modifier = Modifier
                .fillMaxSize()
                .graphicsLayer {
                    if (isSheetMounted) {
                        val p = sheetProgress.value
                        val scale = 1f - (0.03f * p)
                        scaleX = scale
                        scaleY = scale
                    }
                },
        ) {
            CompositionLocalProvider(LocalEInkRouteActive provides (parentRouteActive && !isExpandedRoute)) {
                baseContent(miniPlayerDragModifier)
            }
        }

        if (isSheetMounted) {
            // Subtle dimming scrim blocking touch pass-through to QueueScreen.
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .graphicsLayer { alpha = sheetProgress.value }
                    .background(Color.Black.copy(alpha = 0.32f))
                    .pointerInput(Unit) {
                        awaitEachGesture {
                            awaitFirstDown(requireUnconsumed = false).consume()
                        }
                    },
            )

            // Sliding player sheet with 3-dot indicator and 3-pane HorizontalPager.
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .graphicsLayer {
                        val h = if (containerHeightPx > 0) containerHeightPx.toFloat() else size.height
                        translationY = (1f - sheetProgress.value) * h
                    }
                    .background(colors.background)
                    .then(sheetCollapseDragModifier),
            ) {
                CompositionLocalProvider(LocalEInkRouteActive provides (parentRouteActive && isExpandedRoute)) {
                    PlayerPaneDotIndicator(
                        currentPage = pagerState.currentPage,
                        canSelectSiblingPanes = hasEpisode && topBarMode == NowPlayingTopBarMode.Default,
                        onSelectPage = { page ->
                            when (page) {
                                PLAYER_PAGE_CHAPTERS -> if (hasEpisode) onOpenChapters()
                                PLAYER_PAGE_NOW_PLAYING -> onExpandToNowPlaying()
                                PLAYER_PAGE_DESCRIPTION -> if (hasEpisode) onOpenDescription()
                            }
                        },
                    )

                    val matchingNotes = notesState.takeIf {
                        activeEpisodeUuid != null && it.episodeUuid == activeEpisodeUuid
                    }
                    val activeChapters = matchingNotes?.chapters.orEmpty()
                    val activeChapterIndex = ChapterExtractor.activeChapterIndexAt(
                        activeChapters,
                        playbackState.positionMs,
                    )
                    val descriptionNotesState = matchingNotes ?: NotesChaptersUiState(
                        episodeUuid = activeEpisodeUuid,
                        isLoading = isLoggedIn && activeEpisodeUuid != null,
                    )
                    val fallbackPodcastTitle = playbackState.podcastTitle
                        .ifBlank { nowPlayingEpisode?.podcastTitle.orEmpty() }
                    val fallbackEpisodeTitle = playbackState.episodeTitle
                        .ifBlank { nowPlayingEpisode?.title.orEmpty() }

                    HorizontalPager(
                        state = pagerState,
                        beyondViewportPageCount = 1,
                        userScrollEnabled = isPlayerPagerScrollEnabled(
                            hasEpisode = hasEpisode,
                            topBarMode = topBarMode,
                            isSeekBarInteracting = isSeekBarInteracting,
                        ),
                        modifier = Modifier
                            .weight(1f)
                            .fillMaxWidth(),
                    ) { page ->
                        when (page) {
                            PLAYER_PAGE_CHAPTERS -> {
                                ChaptersScreen(
                                    chapters = activeChapters,
                                    episodeUuid = matchingNotes?.episodeUuid ?: activeEpisodeUuid,
                                    isLoading = matchingNotes?.isLoading ?: false,
                                    activeChapterIndex = activeChapterIndex,
                                    onCollapseToQueue = triggerCollapse,
                                    onSwipeToNowPlaying = onExpandToNowPlaying,
                                    onChapterClick = onChapterOrTimestampClick,
                                    appliedHorizontalCutoutDp = appliedHorizontalCutoutDp,
                                    nonEInkMode = nonEInkMode,
                                    enableDiscreteSwipes = false,
                                )
                            }

                            PLAYER_PAGE_NOW_PLAYING -> {
                                NowPlayingScreen(
                                    playbackState = playbackState,
                                    nowPlayingEpisode = nowPlayingEpisode,
                                    chapters = activeChapters,
                                    playbackSpeed = playbackSpeed,
                                    topBarMode = topBarMode,
                                    artworkBitmap = artworkBitmap,
                                    onOpenQueue = triggerCollapse,
                                    onOpenChapters = onOpenChapters,
                                    onOpenDescription = onOpenDescription,
                                    onTogglePlayPause = onTogglePlayPause,
                                    onSkipBack15s = onSkipBack15s,
                                    onSkipForward30s = onSkipForward30s,
                                    onPreviousChapter = onPreviousChapter,
                                    onNextChapter = onNextChapter,
                                    onSeekTo = onSeekTo,
                                    onSpeedButtonClicked = onSpeedButtonClicked,
                                    onSpeedSelected = onSpeedSelected,
                                    onMarkPlayedClicked = onMarkPlayedClicked,
                                    onConfirmMarkPlayed = onConfirmMarkPlayed,
                                    onCancelMarkPlayed = onCancelMarkPlayed,
                                    appliedHorizontalCutoutDp = appliedHorizontalCutoutDp,
                                    enableDiscreteSwipes = false,
                                    onSeekInteractionChanged = { interacting ->
                                        isSeekBarInteracting = interacting
                                    },
                                )
                            }

                            else -> {
                                DescriptionScreen(
                                    notesState = descriptionNotesState,
                                    fallbackPodcastTitle = fallbackPodcastTitle,
                                    fallbackEpisodeTitle = fallbackEpisodeTitle,
                                    onCollapseToQueue = triggerCollapse,
                                    onSwipeToNowPlaying = onExpandToNowPlaying,
                                    onTimestampClick = onChapterOrTimestampClick,
                                    appliedHorizontalCutoutDp = appliedHorizontalCutoutDp,
                                    nonEInkMode = nonEInkMode,
                                    enableDiscreteSwipes = false,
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
private fun PlayerPaneDotIndicator(
    currentPage: Int,
    canSelectSiblingPanes: Boolean,
    onSelectPage: (Int) -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = EInkTheme.colors
    val labels = remember { listOf("Chapters", "Now Playing", "Description") }

    Row(
        modifier = modifier
            .fillMaxWidth()
            .background(colors.background)
            .padding(top = 6.dp, bottom = 2.dp)
            .semantics {
                contentDescription = "Player page ${currentPage + 1} of $PLAYER_PAGE_COUNT"
            },
        horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.CenterHorizontally),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        for (page in 0 until PLAYER_PAGE_COUNT) {
            val isSelected = page == currentPage
            val enabled = page == PLAYER_PAGE_NOW_PLAYING || canSelectSiblingPanes
            val dotColor = when {
                isSelected -> colors.ink
                enabled -> colors.border
                else -> colors.borderDisabled
            }
            Box(
                modifier = Modifier
                    .height(14.dp)
                    .semantics { selected = isSelected }
                    .eInkClickable(
                        enabled = enabled,
                        contentDescription = labels[page],
                        onClick = { onSelectPage(page) },
                    )
                    .padding(horizontal = 4.dp),
                contentAlignment = Alignment.Center,
            ) {
                Canvas(
                    modifier = Modifier.size(
                        width = if (isSelected) 14.dp else 6.dp,
                        height = 6.dp,
                    ),
                ) {
                    val radius = size.height / 2f
                    drawRoundRect(
                        color = dotColor,
                        topLeft = Offset.Zero,
                        size = Size(size.width, size.height),
                        cornerRadius = CornerRadius(radius, radius),
                    )
                }
            }
        }
    }
}
