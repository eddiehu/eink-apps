package com.epod.reader.ui.screens

import android.graphics.Bitmap
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.EnterTransition
import androidx.compose.animation.ExitTransition
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.AnimationVector1D
import androidx.compose.animation.core.FastOutLinearInEasing
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.animate
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.calculateCentroid
import androidx.compose.foundation.gestures.calculatePan
import androidx.compose.foundation.gestures.calculateZoom
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.wrapContentWidth
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.isSpecified
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.nestedscroll.NestedScrollConnection
import androidx.compose.ui.input.nestedscroll.NestedScrollSource
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.positionChange
import androidx.compose.ui.input.pointer.positionChanged
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.Velocity
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.util.fastAny
import com.epod.eink.ui.components.eInkClickable
import com.epod.eink.ui.font.EInkFontFamily
import com.epod.eink.ui.font.EInkFontSelection
import com.epod.eink.ui.theme.EInkTheme
import com.epod.eink.ui.theme.EInkTypography
import com.epod.eink.ui.theme.LocalEInkAnimationsEnabled
import com.epod.reader.engine.model.DocBlock
import com.epod.reader.engine.model.ImageAltText
import com.epod.reader.engine.model.ReaderFormatting
import com.epod.reader.ui.state.ReaderImageLoadContext
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.coroutines.coroutineContext
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.roundToInt

private data class ZoomDetailTile(
    val localPath: String,
    val srcLeft: Int,
    val srcTop: Int,
    val srcWidth: Int,
    val srcHeight: Int,
    val bitmap: ImageBitmap,
)

@Composable
internal fun NonEInkImageViewerBody(
    image: DocBlock.ImageBlock,
    effectiveLocalPath: String?,
    title: String,
    intrinsicDims: Pair<Int, Int>?,
    altDisplay: ImageAltText?,
    topCutoutInset: Dp,
    horizontalCutoutInset: Dp,
    bottomCutoutInset: Dp,
    isExpanded: Boolean,
    formatting: ReaderFormatting,
    readingFontSelection: EInkFontSelection,
    userFonts: List<EInkFontFamily>,
    imageLoadContext: ReaderImageLoadContext = ReaderImageLoadContext(),
    peekViewerImageBitmap: (String) -> Bitmap?,
    loadViewerImageBitmap: suspend (String) -> Bitmap?,
    peekInlineImageRegionBitmap: (String, Int, Int, Int, Int, Int, Int, Int, Int) -> Bitmap?,
    loadInlineImageRegionBitmap: suspend (String, Int, Int, Int, Int, Int, Int, Int, Int) -> Bitmap?,
    onReportPageBounds: (Int, Int) -> Unit,
    onDismiss: () -> Unit,
) {
    val colors = EInkTheme.colors
    val density = LocalDensity.current
    val animationsEnabled = LocalEInkAnimationsEnabled.current
    val scope = rememberCoroutineScope()
    val latestOnDismiss by rememberUpdatedState(onDismiss)
    val latestAnimationsEnabled by rememberUpdatedState(animationsEnabled)

    LaunchedEffect(image) {
        onReportPageBounds(1, 1)
    }

    var scale by remember(image.src, image.localPath) { mutableFloatStateOf(1f) }
    var panOffset by remember(image.src, image.localPath) { mutableStateOf(Offset.Zero) }
    var zoomAnimJob by remember(image.src, image.localPath) { mutableStateOf<Job?>(null) }
    val latestScale by rememberUpdatedState(scale)

    fun cancelZoomAnimation() {
        zoomAnimJob?.cancel()
        zoomAnimJob = null
    }

    LaunchedEffect(image.src, image.localPath) {
        cancelZoomAnimation()
    }

    val dragOffsetY = remember(image.src, image.localPath) { Animatable(0f) }
    var isDismissing by remember(image.src, image.localPath) { mutableStateOf(false) }
    var containerHeightPx by remember { mutableIntStateOf(0) }
    var isNestedDragging by remember(image.src, image.localPath) { mutableStateOf(false) }
    var isPinchingActive by remember(image.src, image.localPath) { mutableStateOf(false) }
    val latestIsDismissing by rememberUpdatedState(isDismissing)

    val flingVelocityPx = with(density) { 420.dp.toPx() }
    val minFlingDragPx = with(density) { 24.dp.toPx() }
    val maxDismissThresholdPx = with(density) { 120.dp.toPx() }

    fun finishDismissDrag(velocityY: Float) {
        if (latestIsDismissing) return
        val effectiveHeight = containerHeightPx.toFloat().coerceAtLeast(with(density) { 240.dp.toPx() })
        val dismissThreshold = minOf(maxDismissThresholdPx, effectiveHeight * 0.20f)
        val currentOffset = dragOffsetY.value
        val committed = (currentOffset >= dismissThreshold && velocityY >= -flingVelocityPx * 0.5f) ||
            (velocityY >= flingVelocityPx && currentOffset > minFlingDragPx)
        if (committed) {
            isDismissing = true
            if (latestAnimationsEnabled) {
                scope.launch {
                    dragOffsetY.animateTo(
                        targetValue = effectiveHeight,
                        animationSpec = tween(durationMillis = 180, easing = FastOutLinearInEasing),
                    )
                    latestOnDismiss()
                }
            } else {
                latestOnDismiss()
            }
        } else {
            scope.launch {
                if (latestAnimationsEnabled) {
                    dragOffsetY.animateTo(
                        targetValue = 0f,
                        animationSpec = tween(durationMillis = 180, easing = FastOutSlowInEasing),
                    )
                } else {
                    dragOffsetY.snapTo(0f)
                }
            }
        }
    }

    val nestedScrollConnection = remember(image.src, image.localPath) {
        createImageViewerDismissNestedScroll(
            scope = scope,
            dragOffsetY = dragOffsetY,
            isDismissing = { latestIsDismissing },
            isPinchingActive = { isPinchingActive },
            currentScale = { latestScale },
            isNestedDragging = { isNestedDragging },
            setNestedDragging = { isNestedDragging = it },
            onFinishDismissDrag = ::finishDismissDrag,
        )
    }

    val headerDragModifier = Modifier.imageViewerHeaderDismissDrag(
        key1 = image.src,
        key2 = image.localPath,
        scope = scope,
        dragOffsetY = dragOffsetY,
        isDismissing = { latestIsDismissing },
        animationsEnabled = { latestAnimationsEnabled },
        onFinishDismissDrag = ::finishDismissDrag,
    )

    Box(
        modifier = Modifier
            .fillMaxSize()
            .onSizeChanged { containerHeightPx = it.height },
    ) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .graphicsLayer {
                    translationY = dragOffsetY.value
                }
                .background(colors.background),
        ) {
            ImageViewerHeaderBar(
                title = title,
                isTonal = true,
                topCutoutInset = topCutoutInset,
                horizontalCutoutInset = horizontalCutoutInset,
                isExpanded = isExpanded,
                onDismiss = onDismiss,
                headerModifier = headerDragModifier,
            )

            BoxWithConstraints(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth()
                    .padding(horizontal = horizontalCutoutInset)
                    .clipToBounds()
                    .testTag("image_viewer_viewport"),
            ) {
                val vpW = constraints.maxWidth.coerceAtLeast(1)
                val vpH = constraints.maxHeight.coerceAtLeast(1)
                val srcW = intrinsicDims?.first ?: vpW
                val srcH = intrinsicDims?.second ?: vpH
                val expectedSrcW = intrinsicDims?.first ?: 0
                val expectedSrcH = intrinsicDims?.second ?: 0
                val isTallStripScroll = (srcH.toFloat() / srcW.toFloat() >= 2.0f)
                val lazyListState = rememberLazyListState()
                val localPath = effectiveLocalPath
                val usesTallStripLazyColumn = isTallStripScroll && !localPath.isNullOrBlank()

                val curVpW by rememberUpdatedState(vpW)
                val curVpH by rememberUpdatedState(vpH)
                val curEffW by rememberUpdatedState(srcW)
                val curEffH by rememberUpdatedState(srcH)
                val curIsTallStripScroll by rememberUpdatedState(isTallStripScroll)
                val curUsesTallStripLazyColumn by rememberUpdatedState(usesTallStripLazyColumn)
                val curLazyListState by rememberUpdatedState(lazyListState)

                fun maxPanBounds(curScale: Float): Pair<Float, Float> {
                    if (curScale <= 1.01f) return 0f to 0f
                    val vw = curVpW.toFloat()
                    val vh = curVpH.toFloat()
                    val ew = curEffW.toFloat()
                    val eh = curEffH.toFloat()
                    val fitScale = minOf(vw / ew, vh / eh)
                    val drawnW = if (curIsTallStripScroll) vw else ew * fitScale
                    val drawnH = if (curIsTallStripScroll) vh else eh * fitScale
                    val maxPanX = ((drawnW * curScale - vw) * 0.5f).coerceAtLeast(0f)
                    val maxPanY = ((drawnH * curScale - vh) * 0.5f).coerceAtLeast(0f)
                    return maxPanX to maxPanY
                }

                fun animateZoomTo(targetScale: Float, targetPan: Offset) {
                    cancelZoomAnimation()
                    val clampedTargetPan = if (targetScale <= 1.01f) {
                        Offset.Zero
                    } else {
                        val (maxX, maxY) = maxPanBounds(targetScale)
                        Offset(
                            targetPan.x.coerceIn(-maxX, maxX),
                            targetPan.y.coerceIn(-maxY, maxY),
                        )
                    }
                    if (!latestAnimationsEnabled) {
                        scale = targetScale
                        panOffset = clampedTargetPan
                        return
                    }
                    val startScale = scale
                    val startPan = panOffset
                    zoomAnimJob = scope.launch {
                        val thisJob = coroutineContext[Job]
                        try {
                            animate(
                                initialValue = 0f,
                                targetValue = 1f,
                                animationSpec = tween(durationMillis = 220, easing = FastOutSlowInEasing),
                            ) { fraction, _ ->
                                val curScale = startScale + (targetScale - startScale) * fraction
                                scale = curScale
                                if (curScale <= 1.01f && targetScale <= 1.01f) {
                                    panOffset = Offset.Zero
                                } else {
                                    val rawPanX = startPan.x + (clampedTargetPan.x - startPan.x) * fraction
                                    val rawPanY = startPan.y + (clampedTargetPan.y - startPan.y) * fraction
                                    val (maxX, maxY) = maxPanBounds(curScale)
                                    panOffset = Offset(
                                        rawPanX.coerceIn(-maxX, maxX),
                                        rawPanY.coerceIn(-maxY, maxY),
                                    )
                                }
                            }
                        } finally {
                            if (zoomAnimJob === thisJob) {
                                zoomAnimJob = null
                            }
                        }
                    }
                }

                val gestureModifier = Modifier.imageViewerZoomAndPanGestures(
                    key1 = image.src,
                    key2 = image.localPath,
                    scope = scope,
                    dragOffsetY = dragOffsetY,
                    getScale = { scale },
                    setScale = { scale = it },
                    getPanOffset = { panOffset },
                    setPanOffset = { panOffset = it },
                    getVpW = { curVpW },
                    getVpH = { curVpH },
                    isTallStripScroll = { curIsTallStripScroll },
                    usesTallStripLazyColumn = { curUsesTallStripLazyColumn },
                    getLazyListState = { curLazyListState },
                    isNestedDragging = { isNestedDragging },
                    setNestedDragging = { isNestedDragging = it },
                    setPinchingActive = { isPinchingActive = it },
                    isDismissing = { latestIsDismissing },
                    animationsEnabled = { latestAnimationsEnabled },
                    maxPanBounds = ::maxPanBounds,
                    cancelZoomAnimation = ::cancelZoomAnimation,
                    animateZoomTo = ::animateZoomTo,
                    onFinishDismissDrag = ::finishDismissDrag,
                )

                val contentBottomInset = if (altDisplay != null) 0.dp else bottomCutoutInset
                if (usesTallStripLazyColumn && !localPath.isNullOrBlank()) {
                    TallStripImageViewport(
                        image = image,
                        localPath = localPath,
                        srcW = srcW,
                        srcH = srcH,
                        vpW = vpW,
                        expectedSrcW = expectedSrcW,
                        expectedSrcH = expectedSrcH,
                        scale = scale,
                        panOffset = panOffset,
                        lazyListState = lazyListState,
                        nestedScrollConnection = nestedScrollConnection,
                        gestureModifier = gestureModifier,
                        contentBottomInset = contentBottomInset,
                        imageLoadContext = imageLoadContext,
                        peekInlineImageRegionBitmap = peekInlineImageRegionBitmap,
                        loadInlineImageRegionBitmap = loadInlineImageRegionBitmap,
                    )
                } else {
                    ZoomableSingleImageViewport(
                        image = image,
                        localPath = localPath,
                        srcW = srcW,
                        srcH = srcH,
                        vpW = vpW,
                        vpH = vpH,
                        expectedSrcW = expectedSrcW,
                        expectedSrcH = expectedSrcH,
                        scale = scale,
                        panOffset = panOffset,
                        gestureModifier = gestureModifier,
                        imageLoadContext = imageLoadContext,
                        peekViewerImageBitmap = peekViewerImageBitmap,
                        loadViewerImageBitmap = loadViewerImageBitmap,
                        peekInlineImageRegionBitmap = peekInlineImageRegionBitmap,
                        loadInlineImageRegionBitmap = loadInlineImageRegionBitmap,
                    )
                }

                ImageViewerZoomPill(
                    scale = scale,
                    animationsEnabled = animationsEnabled,
                    contentBottomInset = contentBottomInset,
                    onResetZoom = { animateZoomTo(targetScale = 1f, targetPan = Offset.Zero) },
                )
            }

            if (altDisplay != null) {
                ImageViewerAltCard(
                    imageKey = image.src to image.localPath,
                    imageAlt = altDisplay,
                    isTonal = true,
                    horizontalCutoutInset = horizontalCutoutInset,
                    bottomCutoutInset = bottomCutoutInset,
                    formatting = formatting,
                    readingFontSelection = readingFontSelection,
                    userFonts = userFonts,
                )
            }
        }
    }
}

private fun createImageViewerDismissNestedScroll(
    scope: CoroutineScope,
    dragOffsetY: Animatable<Float, AnimationVector1D>,
    isDismissing: () -> Boolean,
    isPinchingActive: () -> Boolean,
    currentScale: () -> Float,
    isNestedDragging: () -> Boolean,
    setNestedDragging: (Boolean) -> Unit,
    onFinishDismissDrag: (Float) -> Unit,
): NestedScrollConnection = object : NestedScrollConnection {
    override fun onPreScroll(available: Offset, source: NestedScrollSource): Offset {
        if (source != NestedScrollSource.UserInput || isDismissing()) return Offset.Zero
        if (isNestedDragging() && dragOffsetY.value > 0f && available.y < 0f) {
            val currentDrag = dragOffsetY.value
            val nextDrag = (currentDrag + available.y).coerceAtLeast(0f)
            val consumedY = nextDrag - currentDrag
            if (nextDrag == 0f) {
                setNestedDragging(false)
            }
            scope.launch {
                if (!isDismissing()) dragOffsetY.snapTo(nextDrag)
            }
            return Offset(0f, consumedY)
        }
        return Offset.Zero
    }

    override fun onPostScroll(
        consumed: Offset,
        available: Offset,
        source: NestedScrollSource,
    ): Offset {
        if (source != NestedScrollSource.UserInput || isDismissing() || isPinchingActive()) {
            return Offset.Zero
        }
        if (currentScale() <= 1.01f && available.y > 0f && consumed.y == 0f) {
            setNestedDragging(true)
            val nextDrag = (dragOffsetY.value + available.y).coerceAtLeast(0f)
            scope.launch {
                if (!isDismissing()) dragOffsetY.snapTo(nextDrag)
            }
            return Offset(0f, available.y)
        }
        return Offset.Zero
    }

    override suspend fun onPreFling(available: Velocity): Velocity {
        if (isNestedDragging()) {
            setNestedDragging(false)
            onFinishDismissDrag(available.y)
            return Velocity(0f, available.y)
        }
        return Velocity.Zero
    }
}

private fun Modifier.imageViewerHeaderDismissDrag(
    key1: Any?,
    key2: Any?,
    scope: CoroutineScope,
    dragOffsetY: Animatable<Float, AnimationVector1D>,
    isDismissing: () -> Boolean,
    animationsEnabled: () -> Boolean,
    onFinishDismissDrag: (Float) -> Unit,
): Modifier = pointerInput(key1, key2) {
    val touchSlop = viewConfiguration.touchSlop
    awaitEachGesture {
        val down = awaitFirstDown(requireUnconsumed = false)
        if (isDismissing()) return@awaitEachGesture
        val pointerId = down.id
        var totalDx = 0f
        var totalDy = 0f
        var locked = false
        var cancelled = false
        var completedNormally = false
        var lastY = down.position.y
        var lastTimeMs = down.uptimeMillis
        var velocityY = 0f

        try {
            while (true) {
                val event = awaitPointerEvent()
                val change = event.changes.firstOrNull { it.id == pointerId }
                if (change == null) {
                    cancelled = true
                    break
                }
                if (!change.pressed) break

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
                        change.consume()
                        lastY = change.position.y
                        lastTimeMs = change.uptimeMillis
                        val targetDrag = totalDy.coerceAtLeast(0f)
                        scope.launch {
                            if (!isDismissing()) dragOffsetY.snapTo(targetDrag)
                        }
                    }
                } else {
                    val deltaY = change.positionChange().y
                    change.consume()
                    totalDy = (totalDy + deltaY).coerceAtLeast(0f)
                    if (change.position.y != lastY) {
                        val dtMs = (change.uptimeMillis - lastTimeMs).coerceAtLeast(1L)
                        velocityY = (change.position.y - lastY) / (dtMs / 1000f)
                        lastY = change.position.y
                        lastTimeMs = change.uptimeMillis
                    }
                    val targetDrag = totalDy
                    scope.launch {
                        if (!isDismissing()) dragOffsetY.snapTo(targetDrag)
                    }
                }
            }
            completedNormally = true
            if (locked) {
                if (cancelled) {
                    onFinishDismissDrag(0f)
                } else {
                    onFinishDismissDrag(velocityY)
                }
            }
        } finally {
            if (!completedNormally && locked && !isDismissing()) {
                scope.launch {
                    if (animationsEnabled()) {
                        dragOffsetY.animateTo(
                            targetValue = 0f,
                            animationSpec = tween(durationMillis = 180, easing = FastOutSlowInEasing),
                        )
                    } else {
                        dragOffsetY.snapTo(0f)
                    }
                }
            }
        }
    }
}

private fun Modifier.imageViewerZoomAndPanGestures(
    key1: Any?,
    key2: Any?,
    scope: CoroutineScope,
    dragOffsetY: Animatable<Float, AnimationVector1D>,
    getScale: () -> Float,
    setScale: (Float) -> Unit,
    getPanOffset: () -> Offset,
    setPanOffset: (Offset) -> Unit,
    getVpW: () -> Int,
    getVpH: () -> Int,
    isTallStripScroll: () -> Boolean,
    usesTallStripLazyColumn: () -> Boolean,
    getLazyListState: () -> LazyListState,
    isNestedDragging: () -> Boolean,
    setNestedDragging: (Boolean) -> Unit,
    setPinchingActive: (Boolean) -> Unit,
    isDismissing: () -> Boolean,
    animationsEnabled: () -> Boolean,
    maxPanBounds: (Float) -> Pair<Float, Float>,
    cancelZoomAnimation: () -> Unit,
    animateZoomTo: (Float, Offset) -> Unit,
    onFinishDismissDrag: (Float) -> Unit,
): Modifier = fillMaxSize()
    .pointerInput(key1, key2) {
        detectTapGestures(
            onDoubleTap = { tapOffset ->
                if (getScale() > 1.01f) {
                    animateZoomTo(1f, Offset.Zero)
                } else {
                    val targetScale = 2.5f
                    val focalOffset = Offset(getVpW() * 0.5f, getVpH() * 0.5f) - tapOffset
                    val rawTargetPan = focalOffset * (targetScale - 1f)
                    val (maxPanX, maxPanY) = maxPanBounds(targetScale)
                    val clampedTargetPan = Offset(
                        rawTargetPan.x.coerceIn(-maxPanX, maxPanX),
                        rawTargetPan.y.coerceIn(-maxPanY, maxPanY),
                    )
                    animateZoomTo(targetScale, clampedTargetPan)
                }
            },
        )
    }
    .pointerInput(key1, key2) {
        val touchSlop = viewConfiguration.touchSlop
        awaitEachGesture {
            val down = awaitFirstDown(
                requireUnconsumed = false,
                pass = PointerEventPass.Initial,
            )
            cancelZoomAnimation()
            var cumulativePan = Offset.Zero
            var pastTouchSlop = false
            var wasPinching = false
            var isViewportDragging = false
            var dragDismissCancelled = false
            var dragTotalDx = 0f
            var dragTotalDy = 0f
            var lastDragY = down.position.y
            var lastDragTimeMs = down.uptimeMillis
            var dragVelocityY = 0f
            var completedNormally = false

            try {
                while (true) {
                    val event = awaitPointerEvent(PointerEventPass.Initial)
                    val pressedCount = event.changes.count { it.pressed }
                    if (pressedCount == 0) break

                    if (pressedCount >= 2) {
                        cancelZoomAnimation()
                        wasPinching = true
                        setPinchingActive(true)
                        if (isViewportDragging || isNestedDragging() || dragOffsetY.value > 0f) {
                            isViewportDragging = false
                            setNestedDragging(false)
                            scope.launch {
                                if (!isDismissing()) dragOffsetY.snapTo(0f)
                            }
                        }
                        val zoom = event.calculateZoom()
                        val pan = event.calculatePan()
                        val oldScale = getScale()
                        val nextScale = (oldScale * zoom).coerceIn(1f, 4f)
                        val scaleRatio = if (oldScale > 0f) nextScale / oldScale else 1f
                        setScale(nextScale)
                        if (nextScale <= 1.01f) {
                            setPanOffset(Offset.Zero)
                        } else {
                            val centroid = event.calculateCentroid(useCurrent = true)
                            val centroidOffset = if (centroid.isSpecified) {
                                centroid - Offset(getVpW() * 0.5f, getVpH() * 0.5f)
                            } else {
                                Offset.Zero
                            }
                            val rawPan = (getPanOffset() - centroidOffset) * scaleRatio + centroidOffset + pan
                            val (maxPanX, maxPanY) = maxPanBounds(nextScale)
                            val clampedX = rawPan.x.coerceIn(-maxPanX, maxPanX)
                            val clampedY = rawPan.y.coerceIn(-maxPanY, maxPanY)
                            setPanOffset(Offset(clampedX, clampedY))
                            val overflowY = rawPan.y - clampedY
                            if (isTallStripScroll() && overflowY != 0f) {
                                getLazyListState().dispatchRawDelta(-overflowY / nextScale)
                            }
                        }
                        event.changes.forEach { change ->
                            if (change.positionChanged() || change.pressed) {
                                change.consume()
                            }
                        }
                    } else if (wasPinching) {
                        event.changes.forEach { change ->
                            if (change.positionChanged()) change.consume()
                        }
                    } else if (getScale() > 1.01f) {
                        val pan = event.calculatePan()
                        if (!pastTouchSlop) {
                            cumulativePan += pan
                            if (cumulativePan.getDistance() > touchSlop) {
                                pastTouchSlop = true
                            }
                        }
                        if (pastTouchSlop && pan != Offset.Zero) {
                            cancelZoomAnimation()
                            val curScale = getScale()
                            val (maxPanX, maxPanY) = maxPanBounds(curScale)
                            val curPan = getPanOffset()
                            val rawX = curPan.x + pan.x
                            val rawY = curPan.y + pan.y
                            val clampedX = rawX.coerceIn(-maxPanX, maxPanX)
                            val clampedY = rawY.coerceIn(-maxPanY, maxPanY)
                            setPanOffset(Offset(clampedX, clampedY))
                            val overflowY = rawY - clampedY
                            if (isTallStripScroll() && overflowY != 0f) {
                                getLazyListState().dispatchRawDelta(-overflowY / curScale)
                            }
                            event.changes.forEach { change ->
                                if (change.positionChanged()) change.consume()
                            }
                        }
                    } else if (!usesTallStripLazyColumn() && !dragDismissCancelled && !isDismissing()) {
                        val change = event.changes.firstOrNull { it.id == down.id }
                            ?: event.changes.firstOrNull()
                        if (change != null) {
                            val delta = change.positionChange()
                            if (!isViewportDragging) {
                                if (change.isConsumed) {
                                    dragDismissCancelled = true
                                } else {
                                    dragTotalDx += delta.x
                                    dragTotalDy += delta.y
                                    val absX = abs(dragTotalDx)
                                    val absY = abs(dragTotalDy)
                                    if (absX > touchSlop || absY > touchSlop) {
                                        if (absX >= absY || dragTotalDy <= 0f) {
                                            dragDismissCancelled = true
                                        } else {
                                            isViewportDragging = true
                                            change.consume()
                                            lastDragY = change.position.y
                                            lastDragTimeMs = change.uptimeMillis
                                            val targetDrag = dragTotalDy.coerceAtLeast(0f)
                                            scope.launch {
                                                if (!isDismissing()) dragOffsetY.snapTo(targetDrag)
                                            }
                                        }
                                    }
                                }
                            } else {
                                change.consume()
                                dragTotalDy = (dragTotalDy + delta.y).coerceAtLeast(0f)
                                if (change.position.y != lastDragY) {
                                    val dtMs = (change.uptimeMillis - lastDragTimeMs).coerceAtLeast(1L)
                                    dragVelocityY = (change.position.y - lastDragY) / (dtMs / 1000f)
                                    lastDragY = change.position.y
                                    lastDragTimeMs = change.uptimeMillis
                                }
                                val targetDrag = dragTotalDy
                                scope.launch {
                                    if (!isDismissing()) dragOffsetY.snapTo(targetDrag)
                                }
                            }
                        }
                    }
                }
                completedNormally = true
                setPinchingActive(false)
                if (isViewportDragging) {
                    onFinishDismissDrag(dragVelocityY)
                }
            } finally {
                setPinchingActive(false)
                if (!completedNormally && isViewportDragging && !isDismissing()) {
                    scope.launch {
                        if (animationsEnabled()) {
                            dragOffsetY.animateTo(
                                targetValue = 0f,
                                animationSpec = tween(durationMillis = 180, easing = FastOutSlowInEasing),
                            )
                        } else {
                            dragOffsetY.snapTo(0f)
                        }
                    }
                }
            }
        }
    }

@Composable
private fun TallStripImageViewport(
    image: DocBlock.ImageBlock,
    localPath: String,
    srcW: Int,
    srcH: Int,
    vpW: Int,
    expectedSrcW: Int,
    expectedSrcH: Int,
    scale: Float,
    panOffset: Offset,
    lazyListState: LazyListState,
    nestedScrollConnection: NestedScrollConnection,
    gestureModifier: Modifier,
    contentBottomInset: Dp,
    imageLoadContext: ReaderImageLoadContext,
    peekInlineImageRegionBitmap: (String, Int, Int, Int, Int, Int, Int, Int, Int) -> Bitmap?,
    loadInlineImageRegionBitmap: suspend (String, Int, Int, Int, Int, Int, Int, Int, Int) -> Bitmap?,
) {
    val colors = EInkTheme.colors
    val density = LocalDensity.current
    val strips = remember(srcW, srcH) {
        buildContinuousScrollImageStrips(
            intrinsicWidth = srcW,
            intrinsicHeight = srcH,
            rotated90 = false,
            maxStripSrcPx = 1600,
        )
    }
    val stripLoadResults = remember(image.src, image.localPath) {
        mutableStateMapOf<Int, Boolean>()
    }
    val allAttemptedStripsFailed = stripLoadResults.isNotEmpty() &&
        stripLoadResults.values.none { it }
    val itemWidthDp = with(density) { vpW.toDp() }
    Box(
        modifier = Modifier
            .fillMaxSize()
            .nestedScroll(nestedScrollConnection),
    ) {
        Box(
            modifier = gestureModifier.graphicsLayer {
                scaleX = scale
                scaleY = scale
                translationX = panOffset.x
                translationY = panOffset.y
            },
        ) {
            LazyColumn(
                state = lazyListState,
                userScrollEnabled = scale <= 1.01f,
                contentPadding = PaddingValues(bottom = contentBottomInset),
                modifier = Modifier.fillMaxSize(),
            ) {
                items(
                    items = strips,
                    key = { "strip_${it.rowIndex}" },
                ) { strip ->
                    val stripHeightDp = itemWidthDp * (strip.srcHeight.toFloat() / strip.srcWidth.toFloat().coerceAtLeast(1f))
                    val maxOutW = minOf(strip.srcWidth, vpW * 2).coerceIn(64, 2048)
                    val maxOutH = if (strip.srcWidth > 0) {
                        ((strip.srcHeight.toDouble() * maxOutW.toDouble()) / strip.srcWidth.toDouble())
                            .roundToInt()
                            .coerceIn(64, 2048)
                    } else {
                        strip.srcHeight.coerceIn(64, 2048)
                    }
                    val warmStrip = remember(
                        localPath,
                        strip,
                        maxOutW,
                        maxOutH,
                        expectedSrcW,
                        expectedSrcH,
                    ) {
                        peekInlineImageRegionBitmap(
                            localPath,
                            strip.srcLeft,
                            strip.srcTop,
                            strip.srcWidth,
                            strip.srcHeight,
                            maxOutW,
                            maxOutH,
                            expectedSrcW,
                            expectedSrcH,
                        )?.asImageBitmap()
                    }
                    val stripBmpState = remember(
                        image.src,
                        image.localPath,
                        strip.rowIndex,
                    ) {
                        mutableStateOf(warmStrip)
                    }
                    LaunchedEffect(
                        localPath,
                        strip,
                        maxOutW,
                        maxOutH,
                        expectedSrcW,
                        expectedSrcH,
                    ) {
                        if (warmStrip != null) {
                            stripLoadResults[strip.rowIndex] = true
                            stripBmpState.value = warmStrip
                        } else {
                            val loaded = withContext(Dispatchers.IO) {
                                loadInlineImageRegionBitmap(
                                    localPath,
                                    strip.srcLeft,
                                    strip.srcTop,
                                    strip.srcWidth,
                                    strip.srcHeight,
                                    maxOutW,
                                    maxOutH,
                                    expectedSrcW,
                                    expectedSrcH,
                                )?.asImageBitmap()
                            }
                            if (loaded != null) {
                                stripLoadResults[strip.rowIndex] = true
                                stripBmpState.value = loaded
                            } else if (stripBmpState.value == null) {
                                stripLoadResults[strip.rowIndex] = false
                            }
                        }
                    }
                    val stripBmp = stripBmpState.value
                    Canvas(
                        modifier = Modifier
                            .width(itemWidthDp)
                            .height(stripHeightDp),
                    ) {
                        val bmp = stripBmp
                        if (bmp != null) {
                            drawImage(
                                image = bmp,
                                dstOffset = IntOffset.Zero,
                                dstSize = IntSize(
                                    size.width.roundToInt().coerceAtLeast(1),
                                    size.height.roundToInt().coerceAtLeast(1),
                                ),
                            )
                        } else {
                            drawRect(color = colors.surfaceSubtle)
                        }
                    }
                }
            }
        }
        if (allAttemptedStripsFailed) {
            val placeholderText = resolveImagePlaceholderText(
                localPath = localPath,
                decodeState = DecodedBitmapState.Failed,
                unavailableReason = image.unavailableReason,
                isAnimated = image.isAnimated,
                alt = image.alt,
                title = image.title,
                loadContext = imageLoadContext,
                allowMultiline = true,
            )
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .background(colors.background),
                contentAlignment = Alignment.Center,
            ) {
                if (placeholderText != null) {
                    BasicText(
                        text = placeholderText,
                        style = EInkTypography.body.copy(
                            color = colors.inkSecondary,
                            textAlign = TextAlign.Center,
                        ),
                        maxLines = 6,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.padding(16.dp),
                    )
                }
            }
        }
    }
}

@Composable
private fun ZoomableSingleImageViewport(
    image: DocBlock.ImageBlock,
    localPath: String?,
    srcW: Int,
    srcH: Int,
    vpW: Int,
    vpH: Int,
    expectedSrcW: Int,
    expectedSrcH: Int,
    scale: Float,
    panOffset: Offset,
    gestureModifier: Modifier,
    imageLoadContext: ReaderImageLoadContext,
    peekViewerImageBitmap: (String) -> Bitmap?,
    loadViewerImageBitmap: suspend (String) -> Bitmap?,
    peekInlineImageRegionBitmap: (String, Int, Int, Int, Int, Int, Int, Int, Int) -> Bitmap?,
    loadInlineImageRegionBitmap: suspend (String, Int, Int, Int, Int, Int, Int, Int, Int) -> Bitmap?,
) {
    val colors = EInkTheme.colors
    val warmFull = remember(localPath, srcW, srcH, expectedSrcW, expectedSrcH) {
        if (localPath.isNullOrBlank()) {
            null
        } else {
            val bmp = peekViewerImageBitmap(localPath)
                ?: peekInlineImageRegionBitmap(
                    localPath,
                    0,
                    0,
                    srcW,
                    srcH,
                    srcW.coerceIn(64, 2048),
                    srcH.coerceIn(64, 2048),
                    expectedSrcW,
                    expectedSrcH,
                )
            bmp?.let { DecodedBitmapState.Loaded(it.asImageBitmap()) } ?: DecodedBitmapState.Loading
        }
    }
    val fullBmpState = remember(image.src, image.localPath) {
        mutableStateOf(warmFull)
    }
    LaunchedEffect(localPath, srcW, srcH, expectedSrcW, expectedSrcH) {
        if (localPath.isNullOrBlank()) {
            fullBmpState.value = null
        } else if (warmFull is DecodedBitmapState.Loaded) {
            fullBmpState.value = warmFull
        } else {
            if (fullBmpState.value !is DecodedBitmapState.Loaded) {
                fullBmpState.value = DecodedBitmapState.Loading
            }
            val loaded = withContext(Dispatchers.IO) {
                val bmp = loadViewerImageBitmap(localPath)
                    ?: loadInlineImageRegionBitmap(
                        localPath,
                        0,
                        0,
                        srcW,
                        srcH,
                        srcW.coerceIn(64, 2048),
                        srcH.coerceIn(64, 2048),
                        expectedSrcW,
                        expectedSrcH,
                    )
                bmp?.let { DecodedBitmapState.Loaded(it.asImageBitmap()) }
            }
            if (loaded != null) {
                fullBmpState.value = loaded
            } else if (fullBmpState.value !is DecodedBitmapState.Loaded) {
                fullBmpState.value = DecodedBitmapState.Failed
            }
        }
    }
    val fullBmp = fullBmpState.value
    val baseBmp = (fullBmp as? DecodedBitmapState.Loaded)?.bitmap
    var detailTile by remember(image.src, image.localPath) {
        mutableStateOf<ZoomDetailTile?>(null)
    }
    LaunchedEffect(scale) {
        if (scale <= 1.05f) {
            detailTile = null
        }
    }
    val needsZoomDetail = scale > 1.35f &&
        !localPath.isNullOrBlank() &&
        baseBmp != null &&
        (srcW > baseBmp.width || srcH > baseBmp.height)
    LaunchedEffect(
        localPath,
        srcW,
        srcH,
        vpW,
        vpH,
        scale,
        panOffset,
        needsZoomDetail,
    ) {
        if (!needsZoomDetail || localPath.isNullOrBlank()) {
            return@LaunchedEffect
        }
        delay(120L)
        val bmpW = baseBmp.width.coerceAtLeast(1)
        val bmpH = baseBmp.height.coerceAtLeast(1)
        val fitScale = minOf(
            vpW.toFloat() / bmpW.toFloat(),
            vpH.toFloat() / bmpH.toFloat(),
        )
        val dstEffW = (bmpW * fitScale).coerceAtLeast(1f)
        val dstEffH = (bmpH * fitScale).coerceAtLeast(1f)
        val cx = vpW * 0.5f
        val cy = vpH * 0.5f
        val visLocalLeft = cx + (-cx - panOffset.x) / scale
        val visLocalRight = cx + (vpW - cx - panOffset.x) / scale
        val visLocalTop = cy + (-cy - panOffset.y) / scale
        val visLocalBottom = cy + (vpH - cy - panOffset.y) / scale
        val imgLeft = cx - dstEffW * 0.5f
        val imgTop = cy - dstEffH * 0.5f
        val normEffLeft = ((visLocalLeft - imgLeft) / dstEffW).coerceIn(0f, 1f)
        val normEffRight = ((visLocalRight - imgLeft) / dstEffW).coerceIn(0f, 1f)
        val normEffTop = ((visLocalTop - imgTop) / dstEffH).coerceIn(0f, 1f)
        val normEffBottom = ((visLocalBottom - imgTop) / dstEffH).coerceIn(0f, 1f)
        if (normEffRight <= normEffLeft || normEffBottom <= normEffTop) {
            return@LaunchedEffect
        }
        val rectLeft = floor(normEffLeft * srcW).toInt().coerceIn(0, (srcW - 1).coerceAtLeast(0))
        val rectRight = ceil(normEffRight * srcW).toInt().coerceIn(rectLeft + 1, srcW)
        val rectTop = floor(normEffTop * srcH).toInt().coerceIn(0, (srcH - 1).coerceAtLeast(0))
        val rectBottom = ceil(normEffBottom * srcH).toInt().coerceIn(rectTop + 1, srcH)
        val rectW = (rectRight - rectLeft).coerceAtLeast(1)
        val rectH = (rectBottom - rectTop).coerceAtLeast(1)
        val maxOutW = rectW.coerceIn(64, 2048)
        val maxOutH = rectH.coerceIn(64, 2048)
        val decoded = withContext(Dispatchers.IO) {
            loadInlineImageRegionBitmap(
                localPath,
                rectLeft,
                rectTop,
                rectW,
                rectH,
                maxOutW,
                maxOutH,
                expectedSrcW,
                expectedSrcH,
            )
        }
        if (decoded != null) {
            detailTile = ZoomDetailTile(
                localPath = localPath,
                srcLeft = rectLeft,
                srcTop = rectTop,
                srcWidth = rectW,
                srcHeight = rectH,
                bitmap = decoded.asImageBitmap(),
            )
        }
    }

    Box(
        modifier = gestureModifier,
        contentAlignment = Alignment.Center,
    ) {
        val bmp = baseBmp
        if (bmp != null) {
            val activeDetail = detailTile?.takeIf {
                it.localPath == localPath && scale > 1.05f
            }
            Canvas(
                modifier = Modifier
                    .fillMaxSize()
                    .graphicsLayer {
                        scaleX = scale
                        scaleY = scale
                        translationX = panOffset.x
                        translationY = panOffset.y
                    },
            ) {
                val bmpW = bmp.width.coerceAtLeast(1)
                val bmpH = bmp.height.coerceAtLeast(1)
                val fitScale = minOf(
                    size.width / bmpW.toFloat(),
                    size.height / bmpH.toFloat(),
                )
                val dstEffW = (bmpW * fitScale).coerceAtLeast(1f)
                val dstEffH = (bmpH * fitScale).coerceAtLeast(1f)
                val cx = size.width * 0.5f
                val cy = size.height * 0.5f
                val safeSrcW = srcW.toFloat().coerceAtLeast(1f)
                val safeSrcH = srcH.toFloat().coerceAtLeast(1f)
                val imgLeft = cx - dstEffW * 0.5f
                val imgTop = cy - dstEffH * 0.5f
                drawImage(
                    image = bmp,
                    dstOffset = IntOffset(
                        imgLeft.roundToInt(),
                        imgTop.roundToInt(),
                    ),
                    dstSize = IntSize(
                        dstEffW.roundToInt().coerceAtLeast(1),
                        dstEffH.roundToInt().coerceAtLeast(1),
                    ),
                )
                if (activeDetail != null) {
                    val fL = (activeDetail.srcLeft / safeSrcW).coerceIn(0f, 1f)
                    val fT = (activeDetail.srcTop / safeSrcH).coerceIn(0f, 1f)
                    val fR = ((activeDetail.srcLeft + activeDetail.srcWidth) / safeSrcW).coerceIn(fL, 1f)
                    val fB = ((activeDetail.srcTop + activeDetail.srcHeight) / safeSrcH).coerceIn(fT, 1f)
                    val dL = imgLeft + fL * dstEffW
                    val dT = imgTop + fT * dstEffH
                    val dW = (fR - fL) * dstEffW
                    val dH = (fB - fT) * dstEffH
                    drawImage(
                        image = activeDetail.bitmap,
                        dstOffset = IntOffset(dL.roundToInt(), dT.roundToInt()),
                        dstSize = IntSize(
                            dW.roundToInt().coerceAtLeast(1),
                            dH.roundToInt().coerceAtLeast(1),
                        ),
                    )
                }
            }
        } else {
            val placeholderText = resolveImagePlaceholderText(
                localPath = localPath,
                decodeState = fullBmp,
                unavailableReason = image.unavailableReason,
                isAnimated = image.isAnimated,
                alt = image.alt,
                title = image.title,
                loadContext = imageLoadContext,
                allowMultiline = true,
            )
            if (placeholderText != null) {
                BasicText(
                    text = placeholderText,
                    style = EInkTypography.body.copy(
                        color = colors.inkSecondary,
                        textAlign = TextAlign.Center,
                    ),
                    maxLines = 6,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.padding(16.dp),
                )
            } else {
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .background(colors.surfaceSubtle),
                )
            }
        }
    }
}

@Composable
private fun BoxScope.ImageViewerZoomPill(
    scale: Float,
    animationsEnabled: Boolean,
    contentBottomInset: Dp,
    onResetZoom: () -> Unit,
) {
    val colors = EInkTheme.colors
    AnimatedVisibility(
        visible = scale > 1.01f,
        enter = if (animationsEnabled) fadeIn(tween(durationMillis = 150)) else EnterTransition.None,
        exit = if (animationsEnabled) fadeOut(tween(durationMillis = 150)) else ExitTransition.None,
        modifier = Modifier
            .align(Alignment.BottomCenter)
            .padding(
                start = 12.dp,
                end = 12.dp,
                bottom = 12.dp + contentBottomInset,
            ),
    ) {
        val pillShape = RoundedCornerShape(8.dp)
        Row(
            modifier = Modifier
                .wrapContentWidth()
                .clip(pillShape)
                .background(colors.surfaceElevated)
                .border(1.dp, colors.border, pillShape)
                .pointerInput(Unit) {
                    detectTapGestures { /* Consume taps on zoom pill. */ }
                }
                .pointerInput(Unit) {
                    detectDragGestures { change, _ -> change.consume() }
                }
                .padding(horizontal = 12.dp, vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            BasicText(
                text = "Zoom ${(scale * 100f).roundToInt()}%",
                style = EInkTypography.caption.copy(
                    color = colors.ink,
                    fontSize = 12.sp,
                    fontWeight = FontWeight.Medium,
                    fontFeatureSettings = "tnum",
                ),
            )
            Box(
                modifier = Modifier
                    .defaultMinSize(minWidth = 54.dp, minHeight = 32.dp)
                    .clip(RoundedCornerShape(6.dp))
                    .background(colors.background)
                    .border(1.dp, colors.border, RoundedCornerShape(6.dp))
                    .eInkClickable(
                        contentDescription = "Reset zoom",
                        onClick = onResetZoom,
                    )
                    .padding(horizontal = 10.dp, vertical = 4.dp),
                contentAlignment = Alignment.Center,
            ) {
                BasicText(
                    text = "Reset",
                    style = EInkTypography.caption.copy(
                        color = colors.ink,
                        fontSize = 11.sp,
                        fontWeight = FontWeight.SemiBold,
                    ),
                )
            }
        }
    }
}
