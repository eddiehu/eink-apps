package com.epod.reader.ui.screens

import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.BatteryManager
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.ProgressBarRangeInfo
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.progressBarRangeInfo
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.epod.eink.ui.components.eInkClickable
import com.epod.eink.ui.components.rememberResponsiveUiSpacing
import com.epod.eink.ui.theme.EInkTheme
import com.epod.eink.ui.theme.EInkTypography
import com.epod.reader.data.db.ReaderDocumentEntity
import com.epod.reader.engine.model.PaginatedDocument
import com.epod.reader.engine.model.ReaderFooterMetricMode
import com.epod.reader.ui.components.EInkFormatters
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.roundToInt

internal const val READER_SPARSE_PROGRESS_BUCKETS = 50
internal const val READER_SPARSE_BOOK_MIN_PAGES = 25
internal const val READER_SPARSE_ARTICLE_MIN_PAGES = 50

internal fun quantizeReaderProgressFraction(
    rawProgress: Float,
    sparse: Boolean,
): Float {
    val safe = (rawProgress.takeIf { it.isFinite() } ?: 0f).coerceIn(0f, 1f)
    if (!sparse) return safe
    if (safe <= 0f) return 0f
    if (safe >= 1f) return 1f
    val bucket = floor((safe + 1e-6f) * READER_SPARSE_PROGRESS_BUCKETS)
        .toInt()
        .coerceIn(0, READER_SPARSE_PROGRESS_BUCKETS - 1)
    return bucket.toFloat() / READER_SPARSE_PROGRESS_BUCKETS.toFloat()
}

internal fun resolveReaderBottomProgressFraction(
    doc: ReaderDocumentEntity?,
    paginatedDocument: PaginatedDocument?,
    statusStripPage: Int,
    dualPane: Boolean = false,
): Float {
    val pageCount = paginatedDocument?.pageCount ?: 0
    val isBook = doc?.isBook == true
    val rawProgress = if (paginatedDocument != null && pageCount > 0) {
        paginatedDocument.progressForPage(statusStripPage, dualPane = dualPane)
    } else {
        doc?.readingProgress ?: 0f
    }
    val effectivePageCount = paginatedDocument?.provisionalBookPageEstimate?.totalPages ?: pageCount
    val useSparseSteps = if (paginatedDocument != null && pageCount > 0) {
        if (isBook) effectivePageCount >= READER_SPARSE_BOOK_MIN_PAGES else effectivePageCount >= READER_SPARSE_ARTICLE_MIN_PAGES
    } else {
        isBook
    }
    return quantizeReaderProgressFraction(rawProgress = rawProgress, sparse = useSparseSteps)
}

@Composable
internal fun ReaderBottomProgressBar(
    progress: Float,
    modifier: Modifier = Modifier,
    barHeight: Dp = 4.dp,
) {
    ReaderBottomProgressBar(
        progressProvider = { progress },
        modifier = modifier,
        barHeight = barHeight,
    )
}

internal const val MAX_PROGRESS_BAR_SEGMENT_WIDTH_PX = 240f

/**
 * Emits contiguous integer-aligned horizontal segments for `[startX, startX + width)` capped
 * well below full-screen width so OEM E-Ink renderers (notably Onyx Boox OS) do not intercept a
 * single full-width thin `Canvas.drawRect` (including white unfilled tracks) and force it solid
 * black.
 */
internal inline fun forEachHorizontalBarSegment(
    startX: Float,
    width: Float,
    canvasWidth: Float,
    maxSegmentWidthPx: Float = MAX_PROGRESS_BAR_SEGMENT_WIDTH_PX,
    onSegment: (left: Float, segmentWidth: Float) -> Unit,
) {
    if (!startX.isFinite() || !width.isFinite() || !canvasWidth.isFinite() ||
        width <= 0f || canvasWidth <= 0f
    ) {
        return
    }
    val effectiveMax = minOf(maxSegmentWidthPx, canvasWidth * 0.25f).coerceAtLeast(1f)
    if (width <= effectiveMax) {
        onSegment(startX, width)
        return
    }
    val endX = startX + width
    val count = ceil(width / effectiveMax).toInt().coerceAtLeast(2)
    for (i in 0 until count) {
        val segLeft = if (i == 0) startX else floor(startX + (width * i) / count)
        val segRight = if (i == count - 1) endX else floor(startX + (width * (i + 1)) / count)
        val segWidth = segRight - segLeft
        if (segWidth > 0f) {
            onSegment(segLeft, segWidth)
        }
    }
}

private fun DrawScope.drawSegmentedHorizontalRect(
    color: Color,
    startX: Float,
    topY: Float,
    width: Float,
    height: Float,
    canvasWidth: Float,
) {
    if (width <= 0f || height <= 0f) return
    forEachHorizontalBarSegment(
        startX = startX,
        width = width,
        canvasWidth = canvasWidth,
    ) { segLeft, segWidth ->
        drawRect(
            color = color,
            topLeft = Offset(segLeft, topY),
            size = Size(segWidth, height),
        )
    }
}

@Composable
internal fun ReaderBottomProgressBar(
    progressProvider: () -> Float,
    modifier: Modifier = Modifier,
    barHeight: Dp = 4.dp,
) {
    val colors = EInkTheme.colors
    val style = EInkTheme.style
    val currentProgressProvider by rememberUpdatedState(progressProvider)

    Canvas(
        modifier = modifier
            .fillMaxWidth()
            .height(barHeight)
            .semantics {
                val raw = currentProgressProvider()
                val clamped = (raw.takeIf { it.isFinite() } ?: 0f).coerceIn(0f, 1f)
                val percent = EInkFormatters.formatProgressPercent(clamped)
                contentDescription = "Reading progress: $percent%"
                progressBarRangeInfo = ProgressBarRangeInfo(
                    current = clamped,
                    range = 0f..1f,
                )
            },
    ) {
        val w = size.width
        val h = size.height
        if (w <= 0f || h <= 0f) return@Canvas

        val raw = currentProgressProvider()
        val clamped = (raw.takeIf { it.isFinite() } ?: 0f).coerceIn(0f, 1f)

        val fillWidthPx = when {
            clamped <= 0f -> 0f
            clamped >= 1f -> w
            else -> (w * clamped).roundToInt().toFloat().coerceIn(1f, w)
        }

        val unfilledWidthPx = (w - fillWidthPx).coerceAtLeast(0f)
        if (unfilledWidthPx > 0f) {
            drawSegmentedHorizontalRect(
                color = colors.trackUnfilled,
                startX = fillWidthPx,
                topY = 0f,
                width = unfilledWidthPx,
                height = h,
                canvasWidth = w,
            )

            if (style.trackBorderWidth > 0.dp) {
                val borderPx = floor(1.dp.toPx()).coerceAtLeast(1f).coerceAtMost(h / 2f)
                // Top and bottom integer-snapped borders frame the unfilled portion as a crisp 2-token track.
                drawSegmentedHorizontalRect(
                    color = colors.border,
                    startX = fillWidthPx,
                    topY = 0f,
                    width = unfilledWidthPx,
                    height = borderPx,
                    canvasWidth = w,
                )
                drawSegmentedHorizontalRect(
                    color = colors.border,
                    startX = fillWidthPx,
                    topY = h - borderPx,
                    width = unfilledWidthPx,
                    height = borderPx,
                    canvasWidth = w,
                )
            }
        }

        if (fillWidthPx > 0f) {
            drawSegmentedHorizontalRect(
                color = colors.accent,
                startX = 0f,
                topY = 0f,
                width = fillWidthPx,
                height = h,
                canvasWidth = w,
            )
        }
    }
}

internal const val READER_FOOTER_WIDE_CENTER_CHAPTER_THRESHOLD_DP = 480

internal fun shouldUseCompactBookFooter(
    isBook: Boolean,
    stripWidthDp: Float,
): Boolean = isBook &&
    stripWidthDp.isFinite() &&
    stripWidthDp < READER_FOOTER_WIDE_CENTER_CHAPTER_THRESHOLD_DP

internal fun computeCompactBookFooterMaxRightDp(
    stripWidthDp: Float,
    horizontalCutoutInsetDp: Float = 0f,
): Float {
    val safeWidth = if (stripWidthDp.isFinite()) stripWidthDp.coerceAtLeast(0f) else 0f
    val safeCutout = if (horizontalCutoutInsetDp.isFinite()) horizontalCutoutInsetDp.coerceAtLeast(0f) else 0f
    val innerWidthDp = (safeWidth - (12f + safeCutout) * 2f).coerceAtLeast(0f)
    return (safeWidth * 0.46f)
        .coerceAtLeast(96f)
        .coerceAtMost(safeWidth * 0.55f)
        .coerceAtMost(innerWidthDp * 0.55f)
        .coerceAtLeast(0f)
}

@Composable
internal fun ReaderBottomStatusStrip(
    doc: ReaderDocumentEntity?,
    paginatedDocument: PaginatedDocument?,
    currentPage: Int,
    footerMetricMode: ReaderFooterMetricMode,
    readingCharsPerMinute: Float,
    statusClockBatteryLabel: String,
    horizontalCutoutInset: Dp = 0.dp,
    isPaginated: Boolean = true,
    dualPane: Boolean = false,
    continuousProgressOverride: Float? = null,
    continuousProgressProvider: (() -> Float)? = null,
    compactBookFooterShowClock: Boolean = false,
    onToggleCompactBookFooterShowClock: () -> Unit = {},
    onCycleMode: () -> Unit,
) {
    val colors = EInkTheme.colors
    val totalPages = paginatedDocument?.pageCount?.coerceAtLeast(1) ?: 1
    val safeIndex = currentPage.coerceIn(0, totalPages - 1)
    val pageData = paginatedDocument?.pages?.getOrNull(safeIndex)
    val isBook = doc?.isBook == true
    val chapterTitle = if (isBook) pageData?.activeChapterTitle.orEmpty() else ""
    val quantizedContinuousPercent by remember(
        continuousProgressOverride,
        continuousProgressProvider,
        isBook,
    ) {
        derivedStateOf {
            if (isBook) {
                null
            } else {
                val raw = continuousProgressOverride ?: continuousProgressProvider?.invoke()
                if (raw != null && raw.isFinite()) {
                    EInkFormatters.formatProgressPercent(raw)
                } else {
                    null
                }
            }
        }
    }
    val resolvedContinuousOverride = quantizedContinuousPercent?.let { it / 100f }
    val rightLabel = if (paginatedDocument != null) {
        EInkFormatters.formatReaderFooterRightLabel(
            doc = doc,
            paginated = paginatedDocument,
            pageIndex = safeIndex,
            mode = footerMetricMode,
            charsPerMinute = readingCharsPerMinute,
            continuousProgressOverride = resolvedContinuousOverride,
            isPaginated = isPaginated,
            dualPane = dualPane,
        )
    } else {
        "—"
    }
    val cycleHint = when {
        isPaginated -> "Tap to cycle page and time metrics."
        isBook -> "Tap to cycle book and chapter time metrics."
        else -> "Tap to cycle progress and time metrics."
    }

    BoxWithConstraints(modifier = Modifier.fillMaxWidth()) {
        val uiSpacing = rememberResponsiveUiSpacing(viewportWidthDp = maxWidth)
        val stripHorizPad = if (uiSpacing.isExpanded) uiSpacing.barHorizontalPaddingDp else 12.dp
        val stripVertPad = if (uiSpacing.isExpanded) 6.dp else 4.dp
        val stripMinHeight = if (uiSpacing.isExpanded) 32.dp else 28.dp
        val stripGap = if (uiSpacing.isExpanded) 12.dp else 8.dp
        val useCompactBookFooter = shouldUseCompactBookFooter(
            isBook = isBook,
            stripWidthDp = maxWidth.value,
        )
        if (useCompactBookFooter && chapterTitle.isNotBlank()) {
            val maxRightDp = computeCompactBookFooterMaxRightDp(
                stripWidthDp = maxWidth.value,
                horizontalCutoutInsetDp = horizontalCutoutInset.value,
            ).dp
            val leftText = if (compactBookFooterShowClock) statusClockBatteryLabel else chapterTitle
            val leftDescription = if (compactBookFooterShowClock) {
                "$statusClockBatteryLabel. Tap to show chapter title."
            } else {
                "Chapter: $chapterTitle. Tap to show time and battery."
            }
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .background(colors.background)
                    .padding(horizontal = stripHorizPad + horizontalCutoutInset),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Box(
                    modifier = Modifier
                        .weight(1f)
                        .defaultMinSize(minHeight = stripMinHeight)
                        .eInkClickable(
                            contentDescription = leftDescription,
                            onClick = onToggleCompactBookFooterShowClock,
                        )
                        .padding(vertical = stripVertPad),
                    contentAlignment = Alignment.CenterStart,
                ) {
                    BasicText(
                        text = leftText,
                        style = EInkTypography.caption.copy(
                            color = colors.inkSecondary,
                            fontSize = 11.sp,
                            lineHeight = 14.sp,
                            textAlign = TextAlign.Start,
                            fontFeatureSettings = if (compactBookFooterShowClock) "tnum" else null,
                        ),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                Spacer(Modifier.width(stripGap))
                Box(
                    modifier = Modifier
                        .widthIn(max = maxRightDp)
                        .defaultMinSize(minHeight = stripMinHeight)
                        .eInkClickable(
                            contentDescription = "Reading progress: $rightLabel. $cycleHint",
                            onClick = onCycleMode,
                        )
                        .padding(vertical = stripVertPad),
                    contentAlignment = Alignment.CenterEnd,
                ) {
                    BasicText(
                        text = rightLabel,
                        style = EInkTypography.caption.copy(
                            color = colors.inkSecondary,
                            fontSize = 11.sp,
                            lineHeight = 14.sp,
                            textAlign = TextAlign.End,
                            fontFeatureSettings = "tnum",
                        ),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
        } else {
            val showCenterChapter = isBook && !useCompactBookFooter && chapterTitle.isNotBlank()
            Layout(
                content = {
                    BasicText(
                        text = statusClockBatteryLabel,
                        style = EInkTypography.caption.copy(
                            color = colors.inkSecondary,
                            fontSize = 11.sp,
                            lineHeight = 14.sp,
                            fontFeatureSettings = "tnum",
                        ),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    BasicText(
                        text = rightLabel,
                        style = EInkTypography.caption.copy(
                            color = colors.inkSecondary,
                            fontSize = 11.sp,
                            lineHeight = 14.sp,
                            textAlign = TextAlign.End,
                            fontFeatureSettings = "tnum",
                        ),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    if (showCenterChapter) {
                        BasicText(
                            text = chapterTitle,
                            style = EInkTypography.caption.copy(
                                color = colors.inkSecondary,
                                fontSize = 11.sp,
                                lineHeight = 14.sp,
                                textAlign = TextAlign.Center,
                            ),
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                },
                modifier = Modifier
                    .fillMaxWidth()
                    .defaultMinSize(minHeight = stripMinHeight)
                    .background(colors.background)
                    .eInkClickable(
                        contentDescription = "Reading progress: $rightLabel. $cycleHint",
                        onClick = onCycleMode,
                    )
                    .padding(horizontal = stripHorizPad + horizontalCutoutInset, vertical = stripVertPad),
            ) { measurables, constraints ->
                val layoutWidth = if (constraints.hasBoundedWidth) constraints.maxWidth else constraints.minWidth
                val gapPx = stripGap.roundToPx()
                val (leftMaxPx, rightCapPx) = computeStatusStripSideMaxWidthsPx(
                    totalWidthPx = layoutWidth,
                    isBook = showCenterChapter,
                    minLeftPx = 72.dp.roundToPx(),
                    minRightPx = if (showCenterChapter) 96.dp.roundToPx() else 120.dp.roundToPx(),
                )
                val leftPlaceable = measurables[0].measure(
                    Constraints(maxWidth = leftMaxPx, maxHeight = constraints.maxHeight),
                )
                val effectiveRightMaxPx = rightCapPx.coerceAtMost(
                    (layoutWidth - leftPlaceable.width - gapPx).coerceAtLeast(0),
                )
                val rightPlaceable = measurables[1].measure(
                    Constraints(maxWidth = effectiveRightMaxPx, maxHeight = constraints.maxHeight),
                )
                val centerPlaceable = measurables.getOrNull(2)?.let { centerMeasurable ->
                    val centerMaxPx = computeCenteredStatusStripSlotWidthPx(
                        totalWidthPx = layoutWidth,
                        leftWidthPx = leftPlaceable.width,
                        rightWidthPx = rightPlaceable.width,
                        gapPx = gapPx,
                    )
                    centerMeasurable.measure(
                        Constraints(maxWidth = centerMaxPx, maxHeight = constraints.maxHeight),
                    )
                }
                val layoutHeight = maxOf(
                    constraints.minHeight,
                    leftPlaceable.height,
                    rightPlaceable.height,
                    centerPlaceable?.height ?: 0,
                )
                layout(layoutWidth, layoutHeight) {
                    leftPlaceable.placeRelative(
                        x = 0,
                        y = (layoutHeight - leftPlaceable.height) / 2,
                    )
                    centerPlaceable?.let { center ->
                        if (center.width > 0) {
                            center.placeRelative(
                                x = (layoutWidth - center.width) / 2,
                                y = (layoutHeight - center.height) / 2,
                            )
                        }
                    }
                    rightPlaceable.placeRelative(
                        x = (layoutWidth - rightPlaceable.width).coerceAtLeast(0),
                        y = (layoutHeight - rightPlaceable.height) / 2,
                    )
                }
            }
        }
    }
}

internal fun computeStatusStripSideMaxWidthsPx(
    totalWidthPx: Int,
    isBook: Boolean,
    minLeftPx: Int,
    minRightPx: Int,
): Pair<Int, Int> {
    val safeTotal = totalWidthPx.coerceAtLeast(0)
    val leftMax = (safeTotal * 0.34f).roundToInt()
        .coerceAtLeast(minLeftPx.coerceAtLeast(0))
        .coerceAtMost(safeTotal)
    val rightFraction = if (isBook) 0.44f else 0.62f
    val rightMax = (safeTotal * rightFraction).roundToInt()
        .coerceAtLeast(minRightPx.coerceAtLeast(0))
        .coerceAtMost(safeTotal)
    return leftMax to rightMax
}

internal fun computeCenteredStatusStripSlotWidthPx(
    totalWidthPx: Int,
    leftWidthPx: Int,
    rightWidthPx: Int,
    gapPx: Int,
): Int {
    val safeTotal = totalWidthPx.coerceAtLeast(0)
    val safeGap = gapPx.coerceAtLeast(0)
    val maxSidePx = maxOf(leftWidthPx.coerceAtLeast(0), rightWidthPx.coerceAtLeast(0))
    return (safeTotal - 2 * (maxSidePx + safeGap)).coerceAtLeast(0)
}

internal fun extractBatteryPercent(intent: Intent?): Int? {
    if (intent == null) return null
    val level = intent.getIntExtra(BatteryManager.EXTRA_LEVEL, -1)
    val scale = intent.getIntExtra(BatteryManager.EXTRA_SCALE, -1)
    return extractBatteryPercent(level = level, scale = scale)
}

internal fun extractBatteryPercent(level: Int, scale: Int): Int? {
    if (level < 0 || scale <= 0) return null
    return (level * 100f / scale).roundToInt().coerceIn(0, 100)
}

@Composable
internal fun rememberIsLifecycleResumed(): Boolean {
    val lifecycleOwner = LocalLifecycleOwner.current
    var isLifecycleResumed by remember(lifecycleOwner) {
        mutableStateOf(lifecycleOwner.lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED))
    }
    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_RESUME -> isLifecycleResumed = true
                Lifecycle.Event.ON_PAUSE,
                Lifecycle.Event.ON_STOP,
                Lifecycle.Event.ON_DESTROY,
                -> isLifecycleResumed = false
                else -> Unit
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }
    return isLifecycleResumed
}

internal data class ReaderStatusClockBatterySnapshot(
    val nowEpochMs: Long,
    val batteryPercent: Int?,
)

internal fun readStickyBatteryPercent(context: Context): Int? {
    val stickyBattery = runCatching {
        ContextCompat.registerReceiver(
            context,
            null,
            IntentFilter(Intent.ACTION_BATTERY_CHANGED),
            ContextCompat.RECEIVER_NOT_EXPORTED,
        )
    }.getOrNull()
    return extractBatteryPercent(stickyBattery)
}

internal class ReaderStatusClockBatteryState(
    private val nowMsProvider: () -> Long = System::currentTimeMillis,
    private val batteryPercentProvider: () -> Int?,
) {
    private var lastSampleKey: Triple<String?, Int, Long>? = null
    private var lastCompactBookFooterShowClock: Boolean = false
    private var lastSnapshot: ReaderStatusClockBatterySnapshot? = null

    fun sampleIfNeeded(
        isActive: Boolean,
        docId: String?,
        pageIndex: Int,
        jumpSeq: Long,
        compactBookFooterShowClock: Boolean = false,
    ): ReaderStatusClockBatterySnapshot {
        if (!isActive) {
            lastSampleKey = null
            lastCompactBookFooterShowClock = compactBookFooterShowClock
            return lastSnapshot ?: ReaderStatusClockBatterySnapshot(
                nowEpochMs = nowMsProvider(),
                batteryPercent = null,
            ).also { lastSnapshot = it }
        }
        val revealedClock = compactBookFooterShowClock && !lastCompactBookFooterShowClock
        val key = Triple(docId, pageIndex, jumpSeq)
        val existing = lastSnapshot
        if (existing != null && lastSampleKey == key && !revealedClock) {
            lastCompactBookFooterShowClock = compactBookFooterShowClock
            return existing
        }
        val sampled = ReaderStatusClockBatterySnapshot(
            nowEpochMs = nowMsProvider(),
            batteryPercent = batteryPercentProvider() ?: existing?.batteryPercent,
        )
        lastSampleKey = key
        lastCompactBookFooterShowClock = compactBookFooterShowClock
        lastSnapshot = sampled
        return sampled
    }
}

@Composable
internal fun rememberReaderStatusClockBatteryLabel(
    isLifecycleResumed: Boolean,
    isScreenInteractive: Boolean,
    docId: String?,
    pageIndex: Int,
    jumpSeq: Long,
    compactBookFooterShowClock: Boolean = false,
): String {
    val context = LocalContext.current
    val state = remember(context) {
        ReaderStatusClockBatteryState(
            batteryPercentProvider = { readStickyBatteryPercent(context) },
        )
    }
    val snapshot = state.sampleIfNeeded(
        isActive = isLifecycleResumed && isScreenInteractive,
        docId = docId,
        pageIndex = pageIndex,
        jumpSeq = jumpSeq,
        compactBookFooterShowClock = compactBookFooterShowClock,
    )
    return EInkFormatters.formatStatusClockAndBattery(
        nowEpochMs = snapshot.nowEpochMs,
        batteryPercent = snapshot.batteryPercent,
    )
}
