package com.epod.reader.ui.screens

import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.Bitmap
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.input.nestedscroll.NestedScrollConnection
import androidx.compose.ui.input.nestedscroll.NestedScrollSource
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.Velocity
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.epod.eink.ui.components.EInkAnimatedBottomSheet
import com.epod.eink.ui.components.EInkAnimatedFullScreenModal
import com.epod.eink.ui.components.EInkToastHost
import com.epod.eink.ui.components.eInkHorizontalSwipe
import com.epod.eink.ui.components.eInkVerticalSwipe
import com.epod.eink.ui.font.EInkFontFamily
import com.epod.eink.ui.font.EInkFontSelection
import com.epod.eink.ui.theme.EInkTheme
import com.epod.eink.ui.theme.LocalEInkAnimationsEnabled
import com.epod.reader.data.ReaderDocumentEntity
import com.epod.reader.engine.DisplayCutoutInsets
import com.epod.reader.engine.DocBlock
import com.epod.reader.engine.FootnoteDefinition
import com.epod.reader.engine.ImageAltText
import com.epod.reader.engine.PageLayoutMetrics
import com.epod.reader.engine.PageSlice
import com.epod.reader.engine.PageWordHit
import com.epod.reader.engine.PaginatedDocument
import com.epod.reader.engine.ParsedDocument
import com.epod.reader.engine.ReaderFormatting
import com.epod.reader.engine.RenderedPage
import com.epod.reader.engine.TableRenderMode
import com.epod.reader.engine.XRayWordHitTester
import com.epod.reader.engine.charLength
import com.epod.reader.ui.ConfirmAction
import com.epod.reader.ui.ReaderReturnAnchor
import com.epod.reader.ui.WordLookupSheetState
import com.epod.reader.ui.components.EInkFormatters
import com.epod.reader.ui.components.PageTapHit
import com.epod.reader.ui.components.ReaderDrawPaints
import com.epod.reader.ui.components.ReaderPageView
import com.epod.reader.ui.components.findPageImageAltAt
import com.epod.reader.ui.components.findPageTapHit
import com.epod.reader.ui.components.rememberReaderDrawPaints
import com.epod.reader.ui.components.tryOpenExternalUrl
import java.io.File
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.launch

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

internal enum class ReaderTapAction {
    OPEN_FOOTNOTE,
    JUMP_BACKLINK,
    OPEN_LINK_OR_EMBED,
    OPEN_TABLE_VIEWER,
    PREV_PAGE,
    NEXT_PAGE,
    TOGGLE_OVERLAY,
}

internal data class ReaderTapDecision(
    val action: ReaderTapAction,
    val hitUrl: String? = null,
    val isArticleTitleLink: Boolean = false,
    val hitFootnoteId: String? = null,
    val backlinkBlockIndex: Int? = null,
    val backlinkCharOffset: Int = 0,
    val tableBlockIndex: Int? = null,
)

internal fun resolveReaderTapZoneAction(
    tapX: Float,
    viewportWidthPx: Int,
): ReaderTapAction {
    if (viewportWidthPx <= 0 || !tapX.isFinite()) return ReaderTapAction.TOGGLE_OVERLAY
    val third = viewportWidthPx / 3f
    return when {
        tapX < third -> ReaderTapAction.PREV_PAGE
        tapX > third * 2f -> ReaderTapAction.NEXT_PAGE
        else -> ReaderTapAction.TOGGLE_OVERLAY
    }
}

internal const val MIN_EXPOSED_READING_LINES = 5.5f

internal fun computeMinExposedReadingTextHeightDp(
    availableMiddleHeightDp: Float,
    fontSizeSp: Int,
    lineHeightMultiplier: Float,
    verticalMarginDp: Int,
    fontScale: Float = 1f,
): Float {
    val safeMiddle = (availableMiddleHeightDp.takeIf { it.isFinite() } ?: 320f).coerceAtLeast(160f)
    val safeFontSp = fontSizeSp.coerceIn(ReaderFormatting.MIN_FONT_SIZE_SP, ReaderFormatting.MAX_FONT_SIZE_SP)
    val safeLineHeight = (lineHeightMultiplier.takeIf { it.isFinite() } ?: 1.2f)
        .coerceIn(ReaderFormatting.MIN_LINE_HEIGHT, ReaderFormatting.MAX_LINE_HEIGHT)
    val safeScale = (fontScale.takeIf { it.isFinite() } ?: 1f).coerceIn(0.85f, 1.5f)
    val topMarginReserve = verticalMarginDp.coerceIn(8, 24).toFloat()
    val rawTargetDp = (safeFontSp * safeScale * safeLineHeight * MIN_EXPOSED_READING_LINES) + topMarginReserve
    val maxAllowedExposedDp = (safeMiddle - 160f).coerceAtLeast(56f)
    return rawTargetDp.coerceIn(minOf(96f, maxAllowedExposedDp), maxAllowedExposedDp)
}

internal fun resolvePaginatedReaderTapDecision(
    tapX: Float,
    tapY: Float,
    viewportWidthPx: Int,
    metrics: PageLayoutMetrics,
    leftPage: RenderedPage,
    rightPage: RenderedPage?,
    showOverlay: Boolean,
    canOpenExternalUrls: Boolean,
    showFormattingSheet: Boolean = false,
    showLinkActionSheet: Boolean = false,
    showFootnoteBox: Boolean = false,
    showTableViewer: Boolean = false,
    showImageAltBox: Boolean = false,
    showWordLookupSheet: Boolean = false,
    allowLinkActionSheetWithoutBrowser: Boolean = false,
    horizontalSlopPx: Float = 0f,
    verticalSlopPx: Float = 0f,
    footnoteHorizontalSlopPx: Float = horizontalSlopPx,
    footnoteVerticalSlopPx: Float = verticalSlopPx,
    density: Float = 1.5f,
): ReaderTapDecision {
    if (showOverlay ||
        showFormattingSheet ||
        showLinkActionSheet ||
        showFootnoteBox ||
        showTableViewer ||
        showImageAltBox ||
        showWordLookupSheet
    ) {
        return ReaderTapDecision(action = ReaderTapAction.TOGGLE_OVERLAY)
    }
    val includeExternal = canOpenExternalUrls || allowLinkActionSheetWithoutBrowser
    val hit = if (metrics.dualPane) {
        val target = resolveDualPaneTapTarget(
            tapX = tapX,
            metrics = metrics,
            hasRightPage = rightPage != null,
        )
        when (target?.paneIndex) {
            0 -> findPageTapHit(
                page = leftPage,
                tapX = target.localTapX,
                tapY = tapY,
                horizontalSlopPx = horizontalSlopPx,
                verticalSlopPx = verticalSlopPx,
                footnoteHorizontalSlopPx = footnoteHorizontalSlopPx,
                footnoteVerticalSlopPx = footnoteVerticalSlopPx,
                includeFootnotesAndBacklinks = true,
                includeExternalLinks = includeExternal,
                density = density,
            )
            1 -> rightPage?.let {
                findPageTapHit(
                    page = it,
                    tapX = target.localTapX,
                    tapY = tapY,
                    horizontalSlopPx = horizontalSlopPx,
                    verticalSlopPx = verticalSlopPx,
                    footnoteHorizontalSlopPx = footnoteHorizontalSlopPx,
                    footnoteVerticalSlopPx = footnoteVerticalSlopPx,
                    includeFootnotesAndBacklinks = true,
                    includeExternalLinks = includeExternal,
                    density = density,
                )
            }
            else -> null
        }
    } else {
        findPageTapHit(
            page = leftPage,
            tapX = tapX,
            tapY = tapY,
            horizontalSlopPx = horizontalSlopPx,
            verticalSlopPx = verticalSlopPx,
            footnoteHorizontalSlopPx = footnoteHorizontalSlopPx,
            footnoteVerticalSlopPx = footnoteVerticalSlopPx,
            includeFootnotesAndBacklinks = true,
            includeExternalLinks = includeExternal,
            density = density,
        )
    }
    when (hit) {
        is PageTapHit.Footnote -> return ReaderTapDecision(
            action = ReaderTapAction.OPEN_FOOTNOTE,
            hitFootnoteId = hit.footnoteId,
        )
        is PageTapHit.Backlink -> return ReaderTapDecision(
            action = ReaderTapAction.JUMP_BACKLINK,
            backlinkBlockIndex = hit.targetBlockIndex,
            backlinkCharOffset = hit.targetCharOffset,
        )
        is PageTapHit.TableViewer -> return ReaderTapDecision(
            action = ReaderTapAction.OPEN_TABLE_VIEWER,
            tableBlockIndex = hit.blockIndex,
        )
        is PageTapHit.ExternalLink -> {
            if (!(hit.isArticleTitleLink && !canOpenExternalUrls)) {
                return ReaderTapDecision(
                    action = ReaderTapAction.OPEN_LINK_OR_EMBED,
                    hitUrl = hit.url,
                    isArticleTitleLink = hit.isArticleTitleLink,
                )
            }
        }
        null -> Unit
    }
    return ReaderTapDecision(action = resolveReaderTapZoneAction(tapX, viewportWidthPx))
}

internal sealed interface PaginatedLongPressHit {
    data class ImageAlt(val imageAlt: ImageAltText) : PaginatedLongPressHit
    data class BookWord(val wordHit: PageWordHit) : PaginatedLongPressHit
}

internal fun resolvePaginatedReaderLongPressHit(
    tapX: Float,
    tapY: Float,
    metrics: PageLayoutMetrics,
    leftPage: RenderedPage,
    rightPage: RenderedPage?,
    parsedDoc: ParsedDocument?,
    isBook: Boolean,
    showOverlay: Boolean,
    showFormattingSheet: Boolean = false,
    showLinkActionSheet: Boolean = false,
    showFootnoteBox: Boolean = false,
    showTableViewer: Boolean = false,
    showImageAltBox: Boolean = false,
    showWordLookupSheet: Boolean = false,
): PaginatedLongPressHit? {
    if (showOverlay ||
        showFormattingSheet ||
        showLinkActionSheet ||
        showFootnoteBox ||
        showTableViewer ||
        showImageAltBox ||
        showWordLookupSheet
    ) {
        return null
    }
    val (targetPage, localTapX) = if (metrics.dualPane) {
        val target = resolveDualPaneTapTarget(
            tapX = tapX,
            metrics = metrics,
            hasRightPage = rightPage != null,
        ) ?: return null
        val page = when (target.paneIndex) {
            0 -> leftPage
            1 -> rightPage ?: return null
            else -> return null
        }
        page to target.localTapX
    } else {
        leftPage to tapX
    }
    findPageImageAltAt(
        page = targetPage,
        tapX = localTapX,
        tapY = tapY,
    )?.let { return PaginatedLongPressHit.ImageAlt(it) }

    if (isBook && parsedDoc != null) {
        XRayWordHitTester.findPageWordAt(
            page = targetPage,
            parsedDoc = parsedDoc,
            pageTapX = localTapX,
            pageTapY = tapY,
        )?.let { return PaginatedLongPressHit.BookWord(it) }
    }
    return null
}

internal fun resolvePaginatedReaderLongPressImageAlt(
    tapX: Float,
    tapY: Float,
    metrics: PageLayoutMetrics,
    leftPage: RenderedPage,
    rightPage: RenderedPage?,
    showOverlay: Boolean,
    showFormattingSheet: Boolean = false,
    showLinkActionSheet: Boolean = false,
    showFootnoteBox: Boolean = false,
    showTableViewer: Boolean = false,
    showImageAltBox: Boolean = false,
): ImageAltText? = (resolvePaginatedReaderLongPressHit(
    tapX = tapX,
    tapY = tapY,
    metrics = metrics,
    leftPage = leftPage,
    rightPage = rightPage,
    parsedDoc = null,
    isBook = false,
    showOverlay = showOverlay,
    showFormattingSheet = showFormattingSheet,
    showLinkActionSheet = showLinkActionSheet,
    showFootnoteBox = showFootnoteBox,
    showTableViewer = showTableViewer,
    showImageAltBox = showImageAltBox,
) as? PaginatedLongPressHit.ImageAlt)?.imageAlt

internal data class DualPaneTapTarget(
    val paneIndex: Int,
    val localTapX: Float,
)

internal fun resolveDualPaneTapTarget(
    tapX: Float,
    metrics: PageLayoutMetrics,
    hasRightPage: Boolean,
): DualPaneTapTarget? {
    if (!metrics.dualPane || !tapX.isFinite()) return null
    val leftStart = metrics.outerHorizontalMarginPx.toFloat()
    val leftEnd = leftStart + metrics.paneWidthPx.toFloat()
    if (tapX in leftStart..leftEnd) {
        return DualPaneTapTarget(paneIndex = 0, localTapX = tapX - leftStart)
    }
    if (!hasRightPage) return null
    val rightStart = leftEnd + metrics.centerGutterPx.toFloat()
    val rightEnd = rightStart + metrics.paneWidthPx.toFloat()
    if (tapX in rightStart..rightEnd) {
        return DualPaneTapTarget(paneIndex = 1, localTapX = tapX - rightStart)
    }
    return null
}

internal fun resolveStatusStripPageIndex(
    currentPage: Int,
    pageCount: Int,
    dualPane: Boolean,
): Int {
    if (pageCount <= 0) return 0
    val lastIdx = pageCount - 1
    if (!dualPane) return currentPage.coerceIn(0, lastIdx)
    val spreadStart = (currentPage.coerceIn(0, lastIdx)).let { it - (it % 2) }
    return minOf(spreadStart + 1, lastIdx)
}

internal fun resolveActiveReaderCharOffset(
    paginatedDocument: PaginatedDocument?,
    currentPage: Int,
    dualPane: Boolean,
): Int {
    val pages = paginatedDocument?.pages ?: return 0
    if (pages.isEmpty()) return 0
    val effectiveIdx = resolveStatusStripPageIndex(
        currentPage = currentPage,
        pageCount = pages.size,
        dualPane = dualPane,
    )
    val pageObj = pages.getOrNull(effectiveIdx) ?: return 0
    return (pageObj.endCharOffset - 1).coerceAtLeast(pageObj.startCharOffset)
}

internal data class VisiblePageItemBounds(
    val index: Int,
    val offset: Int,
    val size: Int,
)

internal fun computeVisibleReaderPageIndex(
    visibleItems: List<VisiblePageItemBounds>,
    viewportStartOffset: Int,
    viewportEndOffset: Int,
    canScrollForward: Boolean,
    pageCount: Int,
): Int? {
    if (pageCount <= 0 || visibleItems.isEmpty()) return null
    val maxPageIdx = pageCount - 1
    if (!canScrollForward && visibleItems.any { it.index >= maxPageIdx }) {
        return maxPageIdx
    }
    val viewportCenter = (viewportStartOffset + viewportEndOffset) / 2
    val centered = visibleItems.firstOrNull { item ->
        item.index <= maxPageIdx &&
            item.offset <= viewportCenter &&
            item.offset + item.size >= viewportCenter
    }
    return (centered ?: visibleItems.firstOrNull { it.index <= maxPageIdx })
        ?.index
        ?.coerceIn(0, maxPageIdx)
}

internal data class ContinuousScrollPageMetrics(
    val trimTopPx: Int,
    val topGapPx: Int,
    val contentHeightPx: Int,
) {
    val totalItemHeightPx: Int
        get() = topGapPx + contentHeightPx
}

internal fun computeContinuousScrollPageMetrics(
    pages: List<RenderedPage>,
    outerVerticalMarginPx: Int,
    paragraphGapPx: Int,
    effectiveScrollTopCutoutPx: Int = 0,
): List<ContinuousScrollPageMetrics> {
    if (pages.isEmpty()) return emptyList()
    val safeGap = paragraphGapPx.coerceAtLeast(0)
    val safeTopCutout = effectiveScrollTopCutoutPx.coerceAtLeast(0)
    return List(pages.size) { index ->
        val page = pages[index]
        if (page.items.isEmpty() && index > 0) {
            ContinuousScrollPageMetrics(
                trimTopPx = 0,
                topGapPx = 0,
                contentHeightPx = 0,
            )
        } else {
            val curFirstSlice = page.items.firstOrNull()
            val sameBlock = index > 0 && curFirstSlice != null &&
                pages[index - 1].items.lastOrNull()?.blockIndex == curFirstSlice.blockIndex
            val trimTopPx = if (index == 0) {
                safeTopCutout.coerceAtMost((page.contentBottomPx - 1).coerceAtLeast(0))
            } else if (sameBlock && curFirstSlice is PageSlice.TableSlice && curFirstSlice.isContinuation) {
                if (curFirstSlice.renderMode != TableRenderMode.STACKED_CARDS &&
                    curFirstSlice.repeatedHeaderRowCount > 0 &&
                    curFirstSlice.repeatedHeaderHeightPx > 0 &&
                    curFirstSlice.heightPx > curFirstSlice.repeatedHeaderHeightPx
                ) {
                    curFirstSlice.yPx + curFirstSlice.repeatedHeaderHeightPx
                } else if (curFirstSlice.renderMode != TableRenderMode.STACKED_CARDS &&
                    curFirstSlice.repeatedHeaderRowCount == 0 &&
                    curFirstSlice.expandBarHeightPx == 0 &&
                    curFirstSlice.heightPx > curFirstSlice.ruleWidthPx
                ) {
                    curFirstSlice.yPx + curFirstSlice.ruleWidthPx
                } else {
                    page.items.minOfOrNull { it.yPx } ?: outerVerticalMarginPx
                }
            } else {
                page.items.minOfOrNull { it.yPx } ?: outerVerticalMarginPx
            }
            val topGapPx = if (index > 0 && page.items.isNotEmpty() && !sameBlock) {
                safeGap
            } else {
                0
            }
            val contentHeightPx = if (page.items.isEmpty()) {
                page.contentBottomPx.coerceAtLeast(1)
            } else {
                (page.contentBottomPx - trimTopPx).coerceAtLeast(1)
            }
            ContinuousScrollPageMetrics(
                trimTopPx = trimTopPx,
                topGapPx = topGapPx,
                contentHeightPx = contentHeightPx,
            )
        }
    }
}

internal data class ContinuousScrollAnchor(
    val globalCharOffset: Int,
    val lineTopDeltaPx: Int = 0,
)

internal data class ContinuousScrollTarget(
    val pageIndex: Int,
    val scrollOffsetPx: Int,
)

internal fun captureContinuousScrollAnchor(
    parsed: ParsedDocument,
    paginated: PaginatedDocument,
    pageMetrics: List<ContinuousScrollPageMetrics>,
    firstVisibleItemIndex: Int,
    firstVisibleItemScrollOffsetPx: Int,
): ContinuousScrollAnchor {
    if (paginated.pages.isEmpty() || pageMetrics.size != paginated.pages.size) {
        return ContinuousScrollAnchor(0, 0)
    }
    if (firstVisibleItemIndex <= 0 && firstVisibleItemScrollOffsetPx <= 0) {
        val page0Start = paginated.pages.firstOrNull()?.startCharOffset
            ?.coerceIn(0, parsed.totalChars.coerceAtLeast(0))
            ?: 0
        return ContinuousScrollAnchor(page0Start, 0)
    }
    val safeTotalChars = parsed.totalChars.coerceAtLeast(0)
    if (firstVisibleItemIndex >= paginated.pages.size) {
        return ContinuousScrollAnchor(safeTotalChars, 0)
    }
    val pageIdx = firstVisibleItemIndex.coerceIn(0, paginated.pages.lastIndex)
    val page = paginated.pages[pageIdx]
    val metrics = pageMetrics[pageIdx]
    if (page.items.isEmpty()) {
        return ContinuousScrollAnchor(page.startCharOffset.coerceIn(0, safeTotalChars), 0)
    }
    val scrollYInItem = firstVisibleItemScrollOffsetPx
        .coerceIn(0, (metrics.totalItemHeightPx - 1).coerceAtLeast(0))
    val anchorPageY = (scrollYInItem - metrics.topGapPx) + metrics.trimTopPx
    val slice = page.items.firstOrNull { it.yPx + it.heightPx > anchorPageY } ?: page.items.last()
    if (slice is PageSlice.TextSlice) {
        val measured = slice.measuredParagraph
        val maxLineIdx = (measured.lineCount - 1).coerceAtLeast(0)
        val sliceFirstLine = slice.firstLine.coerceIn(0, maxLineIdx)
        val sliceLastLine = slice.lastLine.coerceIn(sliceFirstLine, maxLineIdx)
        val baseTop = measured.getLineTop(sliceFirstLine)
        var chosenLine = sliceLastLine
        for (line in sliceFirstLine..sliceLastLine) {
            val linePageBottom = slice.yPx + (measured.getLineBottom(line) - baseTop)
            if (linePageBottom > anchorPageY) {
                chosenLine = line
                break
            }
        }
        val linePageTop = slice.yPx + (measured.getLineTop(chosenLine) - baseTop)
        val linePageBottom = slice.yPx + (measured.getLineBottom(chosenLine) - baseTop)
        val lineHeight = (linePageBottom - linePageTop).coerceAtLeast(1)
        val lineItemLocalY = metrics.topGapPx + (linePageTop - metrics.trimTopPx)
        val maxDelta = maxOf(metrics.totalItemHeightPx, lineHeight)
        val delta = (lineItemLocalY - scrollYInItem).coerceIn(-lineHeight, maxDelta)
        val localChar = measured.getLineCharStart(chosenLine)
        val globalChar = parsed.globalCharOffset(slice.blockIndex, localChar)
        return ContinuousScrollAnchor(globalCharOffset = globalChar, lineTopDeltaPx = delta)
    }
    if (slice is PageSlice.TableSlice && slice.rows.isNotEmpty()) {
        val tableBlock = parsed.blocks.getOrNull(slice.blockIndex) as? DocBlock.TableBlock
        val dataRows = slice.rows.filterNot { it.isRepeatedHeader }.ifEmpty { slice.rows }
        val firstRowPageTop = slice.yPx + dataRows.first().yOffsetPx
        if (!slice.isContinuation && slice.captionMeasured != null && anchorPageY < firstRowPageTop) {
            val capPageTop = slice.yPx + slice.captionOffsetYPx
            val capHeight = slice.captionHeightPx.coerceAtLeast(1)
            val capItemLocalY = metrics.topGapPx + (capPageTop - metrics.trimTopPx)
            val maxDelta = maxOf(metrics.totalItemHeightPx, capHeight)
            val delta = (capItemLocalY - scrollYInItem).coerceIn(-capHeight, maxDelta)
            val localChar = tableBlock?.charOffsetForCell(-2, 0, 0) ?: 0
            val globalChar = parsed.globalCharOffset(slice.blockIndex, localChar)
            return ContinuousScrollAnchor(globalCharOffset = globalChar, lineTopDeltaPx = delta)
        }
        val chosenRow = dataRows.firstOrNull { row ->
            slice.yPx + row.yOffsetPx + row.heightPx > anchorPageY
        } ?: dataRows.last()
        val rowPageTop = slice.yPx + chosenRow.yOffsetPx
        val rowHeight = chosenRow.heightPx.coerceAtLeast(1)
        val rowItemLocalY = metrics.topGapPx + (rowPageTop - metrics.trimTopPx)
        val maxDelta = maxOf(metrics.totalItemHeightPx, rowHeight)
        val delta = (rowItemLocalY - scrollYInItem).coerceIn(-rowHeight, maxDelta)
        val localChar = if (tableBlock != null) {
            val splitCell = if (chosenRow.isRowSplitContinuation) {
                chosenRow.cells.firstOrNull { it.measured != null && it.lastLine >= it.firstLine }
            } else {
                null
            }
            if (splitCell != null) {
                val measured = checkNotNull(splitCell.measured)
                val lineIdx = splitCell.firstLine.coerceIn(0, (measured.lineCount - 1).coerceAtLeast(0))
                tableBlock.charOffsetForCell(
                    rowIndex = chosenRow.sourceRowIndex,
                    cellIndex = splitCell.cellIndex,
                    inCellOffset = measured.getLineCharStart(lineIdx),
                )
            } else {
                tableBlock.charOffsetForCell(chosenRow.sourceRowIndex, 0, 0)
            }
        } else {
            0
        }
        val globalChar = parsed.globalCharOffset(slice.blockIndex, localChar)
        return ContinuousScrollAnchor(globalCharOffset = globalChar, lineTopDeltaPx = delta)
    }
    val sliceItemLocalY = metrics.topGapPx + (slice.yPx - metrics.trimTopPx)
    val sliceHeight = slice.heightPx.coerceAtLeast(1)
    val maxDelta = maxOf(metrics.totalItemHeightPx, sliceHeight)
    val delta = (sliceItemLocalY - scrollYInItem).coerceIn(-sliceHeight, maxDelta)
    val globalChar = parsed.globalCharOffset(slice.blockIndex, 0)
    return ContinuousScrollAnchor(globalCharOffset = globalChar, lineTopDeltaPx = delta)
}

internal fun resolveContinuousScrollTarget(
    parsed: ParsedDocument,
    paginated: PaginatedDocument,
    pageMetrics: List<ContinuousScrollPageMetrics>,
    anchor: ContinuousScrollAnchor,
): ContinuousScrollTarget {
    if (paginated.pages.isEmpty() ||
        pageMetrics.size != paginated.pages.size ||
        (anchor.globalCharOffset <= 0 && anchor.lineTopDeltaPx == 0)
    ) {
        return ContinuousScrollTarget(0, 0)
    }
    val clampedCharOffset = anchor.globalCharOffset.coerceAtLeast(0)
    val rawPageIdx = paginated.pageIndexForCharOffset(clampedCharOffset)
        .coerceIn(0, paginated.pages.lastIndex)
    val blockPos = parsed.findBlockAndLocalOffset(clampedCharOffset)
    val candidatePages = buildList(3) {
        add(rawPageIdx)
        if (rawPageIdx + 1 <= paginated.pages.lastIndex) add(rawPageIdx + 1)
        if (rawPageIdx - 1 >= 0) add(rawPageIdx - 1)
    }

    var exactMatch: Pair<Int, Int>? = null
    var nearestBlockMatch: Pair<Int, Int>? = null
    var bestBlockCharDistance = Int.MAX_VALUE

    for (pIdx in candidatePages) {
        val page = paginated.pages[pIdx]
        val metrics = pageMetrics[pIdx]
        if (page.items.isEmpty()) continue
        for (slice in page.items) {
            if (slice.blockIndex != blockPos.blockIndex) continue
            if (slice is PageSlice.TextSlice) {
                val measured = slice.measuredParagraph
                val maxLineIdx = (measured.lineCount - 1).coerceAtLeast(0)
                val firstLine = slice.firstLine.coerceIn(0, maxLineIdx)
                val lastLine = slice.lastLine.coerceIn(firstLine, maxLineIdx)
                val baseTop = measured.getLineTop(firstLine)
                for (line in firstLine..lastLine) {
                    val lineStart = measured.getLineCharStart(line)
                    val lineEnd = measured.getLineCharEnd(line)
                    val linePageTop = slice.yPx + (measured.getLineTop(line) - baseTop)
                    val itemLocalY = metrics.topGapPx + (linePageTop - metrics.trimTopPx)
                    if (blockPos.charOffset >= lineStart && blockPos.charOffset < lineEnd) {
                        exactMatch = pIdx to itemLocalY
                        break
                    }
                    val dist = when {
                        blockPos.charOffset < lineStart -> lineStart - blockPos.charOffset
                        blockPos.charOffset >= lineEnd -> (blockPos.charOffset - lineEnd) + 1
                        else -> 0
                    }
                    if (dist < bestBlockCharDistance) {
                        bestBlockCharDistance = dist
                        nearestBlockMatch = pIdx to itemLocalY
                    }
                }
                if (exactMatch != null) break
            } else if (slice is PageSlice.TableSlice && slice.rows.isNotEmpty()) {
                val tableBlock = parsed.blocks.getOrNull(slice.blockIndex) as? DocBlock.TableBlock
                val captionLen = tableBlock?.caption?.plainText?.length ?: 0
                if (tableBlock == null) {
                    if (nearestBlockMatch == null) {
                        val itemLocalY = metrics.topGapPx + (slice.yPx - metrics.trimTopPx)
                        exactMatch = pIdx to itemLocalY
                        break
                    }
                } else if (!slice.isContinuation && captionLen > 0 && blockPos.charOffset < captionLen) {
                    val itemLocalY = metrics.topGapPx + ((slice.yPx + slice.captionOffsetYPx) - metrics.trimTopPx)
                    exactMatch = pIdx to itemLocalY
                    break
                } else {
                    val dataRows = slice.rows.filterNot { it.isRepeatedHeader }.ifEmpty { slice.rows }
                    for (row in dataRows) {
                        val rIdx = row.sourceRowIndex.coerceIn(0, (tableBlock.rows.size - 1).coerceAtLeast(0))
                        val rStart = tableBlock.charOffsetForCell(rIdx, 0, 0)
                        val rEnd = if (rIdx + 1 < tableBlock.rows.size) {
                            tableBlock.charOffsetForCell(rIdx + 1, 0, 0)
                        } else {
                            tableBlock.charLength()
                        }
                        val rowPageTop = slice.yPx + row.yOffsetPx
                        val itemLocalY = metrics.topGapPx + (rowPageTop - metrics.trimTopPx)
                        if (blockPos.charOffset >= rStart && blockPos.charOffset < rEnd) {
                            exactMatch = pIdx to itemLocalY
                            break
                        }
                        val dist = when {
                            blockPos.charOffset < rStart -> rStart - blockPos.charOffset
                            blockPos.charOffset >= rEnd -> (blockPos.charOffset - rEnd) + 1
                            else -> 0
                        }
                        if (dist < bestBlockCharDistance) {
                            bestBlockCharDistance = dist
                            nearestBlockMatch = pIdx to itemLocalY
                        }
                    }
                    if (exactMatch != null) break
                }
            } else if (nearestBlockMatch == null) {
                val itemLocalY = metrics.topGapPx + (slice.yPx - metrics.trimTopPx)
                exactMatch = pIdx to itemLocalY
                break
            }
        }
        if (exactMatch != null) break
    }

    val matched = exactMatch ?: nearestBlockMatch
    if (matched != null) {
        var resolvedPage = matched.first
        var desiredOffset = matched.second - anchor.lineTopDeltaPx
        while (desiredOffset < 0 && resolvedPage > 0) {
            resolvedPage--
            desiredOffset += pageMetrics[resolvedPage].totalItemHeightPx
        }
        while (resolvedPage < paginated.pages.lastIndex &&
            desiredOffset >= pageMetrics[resolvedPage].totalItemHeightPx
        ) {
            desiredOffset -= pageMetrics[resolvedPage].totalItemHeightPx
            resolvedPage++
        }
        val maxScroll = (pageMetrics[resolvedPage].totalItemHeightPx - 1).coerceAtLeast(0)
        return ContinuousScrollTarget(
            pageIndex = resolvedPage,
            scrollOffsetPx = desiredOffset.coerceIn(0, maxScroll),
        )
    }

    val rawPage = paginated.pages[rawPageIdx]
    val rawMetrics = pageMetrics[rawPageIdx]
    val fallbackSlice = rawPage.items.firstOrNull { it.blockIndex >= blockPos.blockIndex }
    return if (fallbackSlice != null) {
        val sliceItemLocalY = rawMetrics.topGapPx + (fallbackSlice.yPx - rawMetrics.trimTopPx)
        val maxScroll = (rawMetrics.totalItemHeightPx - 1).coerceAtLeast(0)
        ContinuousScrollTarget(
            pageIndex = rawPageIdx,
            scrollOffsetPx = sliceItemLocalY.coerceIn(0, maxScroll),
        )
    } else {
        ContinuousScrollTarget(rawPageIdx, 0)
    }
}

internal fun computeContinuousScrollProgressFraction(
    pageItemHeightsPx: IntArray,
    firstVisibleItemIndex: Int,
    firstVisibleItemScrollOffsetPx: Int,
    viewportHeightPx: Int,
    canScrollForward: Boolean,
    canScrollBackward: Boolean,
    beforeContentPaddingPx: Int = 0,
): Float {
    if (pageItemHeightsPx.isEmpty()) return 0f
    var totalContentPx = 0L
    for (heightPx in pageItemHeightsPx) {
        totalContentPx += heightPx.coerceAtLeast(0).toLong()
    }
    if (totalContentPx <= 0L) return 0f
    if (!canScrollForward) return 1f
    val safeViewportPx = viewportHeightPx.coerceAtLeast(0).toLong()
    val totalScrollableContentPx = totalContentPx + beforeContentPaddingPx.coerceAtLeast(0).toLong()
    if (totalScrollableContentPx <= safeViewportPx) return 1f
    if (!canScrollBackward && firstVisibleItemIndex <= 0 && firstVisibleItemScrollOffsetPx <= 0) {
        return 0f
    }
    val idx = firstVisibleItemIndex.coerceIn(0, pageItemHeightsPx.size)
    var scrolledPx = 0L
    for (i in 0 until idx) {
        scrolledPx += pageItemHeightsPx[i].coerceAtLeast(0).toLong()
    }
    if (idx < pageItemHeightsPx.size) {
        scrolledPx += firstVisibleItemScrollOffsetPx.coerceAtLeast(0).toLong()
    }
    val maxScrollablePx = (totalScrollableContentPx - safeViewportPx).coerceAtLeast(1L)
    return (scrolledPx.toDouble() / maxScrollablePx.toDouble()).toFloat().coerceIn(0f, 1f)
}

internal fun computeContinuousScrollPage0CutoutTrimPx(
    outerVerticalMarginPx: Int,
    userVerticalMarginPx: Int,
    firstSliceYPx: Int?,
): Int {
    val cutoutExtraPx = (outerVerticalMarginPx - userVerticalMarginPx.coerceAtLeast(0)).coerceAtLeast(0)
    val maxSafeTrimPx = firstSliceYPx?.coerceAtLeast(0) ?: Int.MAX_VALUE
    return cutoutExtraPx.coerceAtMost(maxSafeTrimPx)
}

internal fun isContinuousReaderTopHeaderDocked(
    enableScrollOverlayChrome: Boolean,
    firstVisibleItemIndex: Int?,
    firstVisibleItemOffsetPx: Int,
    beforeContentPaddingPx: Int,
    fallbackCurrentPage: Int,
): Boolean {
    if (!enableScrollOverlayChrome) return false
    if (firstVisibleItemIndex == null) return fallbackCurrentPage == 0
    if (beforeContentPaddingPx <= 0) return false
    return firstVisibleItemIndex == 0 && (firstVisibleItemOffsetPx + beforeContentPaddingPx) > 0
}

internal fun shouldShowContinuousTopBarDivider(
    enableScrollOverlayChrome: Boolean,
    firstVisibleItemIndex: Int,
    firstVisibleItemScrollOffsetPx: Int,
    page0TopMarginPx: Int,
    isContentLoaded: Boolean = true,
    forceElevatedSurface: Boolean = false,
): Boolean {
    if (!enableScrollOverlayChrome || forceElevatedSurface) return true
    if (!isContentLoaded) return false
    return firstVisibleItemIndex > 0 ||
        firstVisibleItemScrollOffsetPx > page0TopMarginPx.coerceAtLeast(0)
}

internal fun shouldShowReaderTopBar(
    showOverlay: Boolean,
    isTopHeaderDocked: Boolean,
    lockOverlayExpanded: Boolean = false,
): Boolean = showOverlay || isTopHeaderDocked || lockOverlayExpanded

internal fun shouldPropagateReaderScrollOverlayChange(
    collapsed: Boolean,
    isTopHeaderDocked: Boolean,
    showOverlay: Boolean,
    lockOverlayExpanded: Boolean,
): Boolean = !isTopHeaderDocked || collapsed || showOverlay || lockOverlayExpanded

internal fun shouldShowReaderOverlayDismissScrim(
    showOverlay: Boolean,
    showFormattingSheet: Boolean,
    confirmAction: ConfirmAction,
    isPaginated: Boolean,
    showTableViewer: Boolean = false,
): Boolean = !showTableViewer && (
    showFormattingSheet ||
        (showOverlay && (isPaginated || confirmAction != ConfirmAction.NONE))
)

internal fun computePaginatedSpreadCount(
    pageCount: Int,
    isSpreadMode: Boolean,
): Int {
    if (pageCount <= 0) return 0
    return if (isSpreadMode) (pageCount + 1) / 2 else pageCount
}

internal fun resolvePaginatedSpreadIndex(
    pageIndex: Int,
    pageCount: Int,
    isSpreadMode: Boolean,
): Int {
    val spreadCount = computePaginatedSpreadCount(pageCount, isSpreadMode)
    if (spreadCount <= 0) return 0
    val clampedPage = pageIndex.coerceIn(0, pageCount - 1)
    val rawSpread = if (isSpreadMode) clampedPage / 2 else clampedPage
    return rawSpread.coerceIn(0, spreadCount - 1)
}

internal fun resolvePageIndexForSpread(
    spreadIndex: Int,
    pageCount: Int,
    isSpreadMode: Boolean,
): Int {
    if (pageCount <= 0) return 0
    val spreadCount = computePaginatedSpreadCount(pageCount, isSpreadMode)
    val clampedSpread = spreadIndex.coerceIn(0, spreadCount - 1)
    val page = if (isSpreadMode) clampedSpread * 2 else clampedSpread
    return page.coerceIn(0, pageCount - 1)
}

internal enum class PaginatedPagerSyncAction {
    NONE,
    ANIMATE_TO_TARGET,
    SNAP_TO_TARGET,
}

internal fun resolvePaginatedPagerSyncAction(
    targetSpread: Int,
    currentPagerSpread: Int,
    lastSyncedSpread: Int,
    readerJumpSeq: Long,
    lastHandledJumpSeq: Long,
    isScrollInProgress: Boolean,
    repaginated: Boolean = false,
): PaginatedPagerSyncAction {
    val forceSnap = repaginated || readerJumpSeq != lastHandledJumpSeq
    if (forceSnap) {
        return if (currentPagerSpread != targetSpread || isScrollInProgress) {
            PaginatedPagerSyncAction.SNAP_TO_TARGET
        } else {
            PaginatedPagerSyncAction.NONE
        }
    }
    if (targetSpread == lastSyncedSpread) {
        return PaginatedPagerSyncAction.NONE
    }
    return if (currentPagerSpread != targetSpread) {
        PaginatedPagerSyncAction.ANIMATE_TO_TARGET
    } else {
        PaginatedPagerSyncAction.NONE
    }
}

@Composable
internal fun ReaderPaginatedViewport(
    context: Context,
    density: Density,
    parsedDocument: ParsedDocument? = null,
    paginatedDocument: PaginatedDocument,
    currentPage: Int,
    readerJumpSeq: Long,
    doc: ReaderDocumentEntity?,
    formatting: ReaderFormatting,
    nonEInkMode: Boolean,
    shouldPlayAnimation: Boolean,
    canOpenExternalUrls: Boolean,
    showOverlay: Boolean,
    showFormattingSheet: Boolean,
    selectedLinkUrl: String?,
    activeFootnote: FootnoteDefinition?,
    activeTableBlockIndex: Int?,
    effectiveActiveImageAlt: ImageAltText?,
    wordLookupSheet: WordLookupSheetState? = null,
    linkHorizontalSlopPx: Float,
    linkVerticalSlopPx: Float,
    footnoteHorizontalSlopPx: Float,
    footnoteVerticalSlopPx: Float,
    showFinalFetchFullArticle: Boolean,
    isFetchingFullArticle: Boolean,
    symHorizontalCutoutDp: Dp,
    onGoToPage: (Int) -> Unit,
    onPrevPage: () -> Unit,
    onNextPage: () -> Unit,
    onToggleOverlay: () -> Unit,
    onOpenLinkActionSheet: (String) -> Unit,
    onDismissLinkActionSheet: () -> Unit,
    onOpenFootnote: (String) -> Unit,
    onDismissFootnote: () -> Unit,
    onJumpToBacklink: (Int, Int) -> Unit,
    onOpenTableViewer: (Int) -> Unit,
    onDismissTableViewer: () -> Unit,
    onOpenImageAlt: (ImageAltText) -> Unit,
    onDismissImageAlt: () -> Unit,
    onBookWordLongPressed: (PageWordHit) -> Unit = {},
    onDismissWordLookup: () -> Unit = {},
    peekInlineImageBitmap: (String) -> Bitmap?,
    loadInlineImageBitmap: suspend (String) -> Bitmap?,
    loadAnimatedMediaFile: suspend (String, String?, String?) -> File?,
    onConfirmPendingAction: () -> Unit,
    onMarkFeedUnseen: () -> Unit,
    onToggleFavorite: () -> Unit,
    onFetchFullArticle: () -> Unit,
) {
    val colors = EInkTheme.colors
    val metrics = paginatedDocument.layoutMetrics
    val isSpreadMode = metrics.dualPane
    val animationsEnabled = LocalEInkAnimationsEnabled.current
    val latestOnGoToPage by rememberUpdatedState(onGoToPage)
    val latestOnPrevPage by rememberUpdatedState(onPrevPage)
    val latestOnNextPage by rememberUpdatedState(onNextPage)
    val paints = rememberReaderDrawPaints(
        inkArgb = colors.ink.toArgb(),
        secondaryInkArgb = colors.inkSecondary.toArgb(),
        accentArgb = colors.accent.toArgb(),
        formatting = formatting,
    )

    @Composable
    fun buildInputModifier(
        tapKey: Any,
        leftPage: RenderedPage,
        rightPage: RenderedPage?,
        enableDiscreteHorizontalSwipe: Boolean,
        onTapPrevPage: () -> Unit,
        onTapNextPage: () -> Unit,
    ): Modifier = paginatedReaderInputModifier(
        context = context,
        density = density,
        tapKey = tapKey,
        metrics = metrics,
        leftPage = leftPage,
        rightPage = rightPage,
        parsedDocument = parsedDocument,
        isBook = doc?.isBook == true,
        showOverlay = showOverlay,
        showFormattingSheet = showFormattingSheet,
        nonEInkMode = nonEInkMode,
        canOpenExternalUrls = canOpenExternalUrls,
        selectedLinkUrl = selectedLinkUrl,
        activeFootnote = activeFootnote,
        activeTableBlockIndex = activeTableBlockIndex,
        activeImageAlt = effectiveActiveImageAlt,
        wordLookupSheet = wordLookupSheet,
        linkHorizontalSlopPx = linkHorizontalSlopPx,
        linkVerticalSlopPx = linkVerticalSlopPx,
        footnoteHorizontalSlopPx = footnoteHorizontalSlopPx,
        footnoteVerticalSlopPx = footnoteVerticalSlopPx,
        enableDiscreteHorizontalSwipe = enableDiscreteHorizontalSwipe,
        onPrevPage = onPrevPage,
        onNextPage = onNextPage,
        onTapPrevPage = onTapPrevPage,
        onTapNextPage = onTapNextPage,
        onToggleOverlay = onToggleOverlay,
        onOpenLinkActionSheet = onOpenLinkActionSheet,
        onDismissLinkActionSheet = onDismissLinkActionSheet,
        onOpenFootnote = onOpenFootnote,
        onDismissFootnote = onDismissFootnote,
        onJumpToBacklink = onJumpToBacklink,
        onOpenTableViewer = onOpenTableViewer,
        onDismissTableViewer = onDismissTableViewer,
        onOpenImageAlt = onOpenImageAlt,
        onDismissImageAlt = onDismissImageAlt,
        onBookWordLongPressed = onBookWordLongPressed,
        onDismissWordLookup = onDismissWordLookup,
    )

    @Composable
    fun RenderSpread(leftPage: RenderedPage, rightPage: RenderedPage?) {
        ReaderPaginatedSpreadContent(
            isSpreadMode = isSpreadMode,
            metrics = metrics,
            leftPage = leftPage,
            rightPage = rightPage,
            doc = doc,
            nonEInkMode = nonEInkMode,
            shouldPlayAnimation = shouldPlayAnimation,
            canOpenExternalUrls = canOpenExternalUrls,
            paints = paints,
            peekInlineImageBitmap = peekInlineImageBitmap,
            loadInlineImageBitmap = loadInlineImageBitmap,
            loadAnimatedMediaFile = loadAnimatedMediaFile,
            onConfirmPendingAction = onConfirmPendingAction,
            onMarkFeedUnseen = onMarkFeedUnseen,
            onToggleFavorite = onToggleFavorite,
            showFinalFetchFullArticle = showFinalFetchFullArticle,
            isFetchingFullArticle = isFetchingFullArticle,
            onFetchFullArticle = onFetchFullArticle,
            symHorizontalCutoutDp = symHorizontalCutoutDp,
        )
    }

    if (animationsEnabled) {
        val spreadCount = computePaginatedSpreadCount(
            pageCount = paginatedDocument.pageCount,
            isSpreadMode = isSpreadMode,
        ).coerceAtLeast(1)
        val targetSpread = resolvePaginatedSpreadIndex(
            pageIndex = currentPage,
            pageCount = paginatedDocument.pageCount,
            isSpreadMode = isSpreadMode,
        )
        val latestSpreadCount by rememberUpdatedState(spreadCount)
        val latestPageCount by rememberUpdatedState(paginatedDocument.pageCount)
        val latestIsSpreadMode by rememberUpdatedState(isSpreadMode)
        val latestPaginatedDoc by rememberUpdatedState(paginatedDocument)
        val latestReaderJumpSeq by rememberUpdatedState(readerJumpSeq)
        val userScrollEnabled = !(
            showOverlay ||
                showFormattingSheet ||
                activeFootnote != null ||
                activeTableBlockIndex != null ||
                selectedLinkUrl != null ||
                effectiveActiveImageAlt != null ||
                wordLookupSheet != null
            )
        val latestUserScrollEnabled by rememberUpdatedState(userScrollEnabled)

        key(paginatedDocument.docId, paginatedDocument.contentStamp, isSpreadMode) {
            val pagerState = rememberPagerState(
                initialPage = targetSpread,
                pageCount = { latestSpreadCount },
            )
            val coroutineScope = rememberCoroutineScope()
            var lastSyncedSpread by remember { mutableIntStateOf(targetSpread) }
            var lastHandledJumpSeq by remember { mutableLongStateOf(readerJumpSeq) }
            var lastPaginatedDoc by remember { mutableStateOf(paginatedDocument) }
            var suppressPagerReport by remember { mutableStateOf(false) }
            val boundaryOverscrollThresholdPx = with(density) { 48.dp.toPx() }
            val boundaryOverscrollConnection = remember(pagerState, boundaryOverscrollThresholdPx) {
                object : NestedScrollConnection {
                    private var overscrollX = 0f
                    private var firedForGesture = false

                    override fun onPostScroll(
                        consumed: Offset,
                        available: Offset,
                        source: NestedScrollSource,
                    ): Offset {
                        if (source != NestedScrollSource.UserInput ||
                            latestPaginatedDoc.isComplete ||
                            !latestUserScrollEnabled ||
                            firedForGesture ||
                            consumed.x != 0f ||
                            available.x == 0f
                        ) {
                            if (consumed.x != 0f) {
                                overscrollX = 0f
                            }
                            return Offset.Zero
                        }
                        val maxSpread = (latestSpreadCount - 1).coerceAtLeast(0)
                        val canStepPrev = pagerState.settledPage <= 0 &&
                            (latestPaginatedDoc.pages.firstOrNull()?.startCharOffset ?: 0) > 0
                        val canStepNext = pagerState.settledPage >= maxSpread &&
                            latestPaginatedDoc.pages.lastOrNull()?.isFinalPage == false
                        when {
                            available.x > 0f && canStepPrev -> {
                                overscrollX = (if (overscrollX > 0f) overscrollX else 0f) + available.x
                                if (overscrollX >= boundaryOverscrollThresholdPx) {
                                    firedForGesture = true
                                    overscrollX = 0f
                                    latestOnPrevPage()
                                }
                            }
                            available.x < 0f && canStepNext -> {
                                overscrollX = (if (overscrollX < 0f) overscrollX else 0f) + available.x
                                if (overscrollX <= -boundaryOverscrollThresholdPx) {
                                    firedForGesture = true
                                    overscrollX = 0f
                                    latestOnNextPage()
                                }
                            }
                            else -> overscrollX = 0f
                        }
                        return Offset.Zero
                    }

                    override suspend fun onPreFling(available: Velocity): Velocity {
                        overscrollX = 0f
                        firedForGesture = false
                        return Velocity.Zero
                    }

                    override suspend fun onPostFling(consumed: Velocity, available: Velocity): Velocity {
                        overscrollX = 0f
                        firedForGesture = false
                        return Velocity.Zero
                    }
                }
            }

            LaunchedEffect(pagerState) {
                snapshotFlow {
                    Triple(
                        suppressPagerReport,
                        pagerState.settledPage,
                        pagerState.isScrollInProgress,
                    )
                }
                    .distinctUntilChanged()
                    .collect { (suppressed, settledSpread, isScrolling) ->
                        if (
                            !suppressed &&
                            !isScrolling &&
                            latestPaginatedDoc === lastPaginatedDoc &&
                            latestReaderJumpSeq == lastHandledJumpSeq &&
                            settledSpread != lastSyncedSpread
                        ) {
                            lastSyncedSpread = settledSpread
                            val targetPage = resolvePageIndexForSpread(
                                spreadIndex = settledSpread,
                                pageCount = latestPageCount,
                                isSpreadMode = latestIsSpreadMode,
                            )
                            latestOnGoToPage(targetPage)
                        }
                    }
            }
            LaunchedEffect(targetSpread, readerJumpSeq, paginatedDocument) {
                val repaginated = paginatedDocument !== lastPaginatedDoc
                val action = resolvePaginatedPagerSyncAction(
                    targetSpread = targetSpread,
                    currentPagerSpread = pagerState.currentPage,
                    lastSyncedSpread = lastSyncedSpread,
                    readerJumpSeq = readerJumpSeq,
                    lastHandledJumpSeq = lastHandledJumpSeq,
                    isScrollInProgress = pagerState.isScrollInProgress,
                    repaginated = repaginated,
                )
                when (action) {
                    PaginatedPagerSyncAction.SNAP_TO_TARGET -> {
                        suppressPagerReport = true
                        try {
                            lastHandledJumpSeq = readerJumpSeq
                            lastPaginatedDoc = paginatedDocument
                            lastSyncedSpread = targetSpread
                            pagerState.scrollToPage(targetSpread)
                        } finally {
                            suppressPagerReport = false
                        }
                    }
                    PaginatedPagerSyncAction.ANIMATE_TO_TARGET -> {
                        lastHandledJumpSeq = readerJumpSeq
                        lastPaginatedDoc = paginatedDocument
                        lastSyncedSpread = targetSpread
                        pagerState.animateScrollToPage(targetSpread)
                    }
                    PaginatedPagerSyncAction.NONE -> {
                        lastHandledJumpSeq = readerJumpSeq
                        lastPaginatedDoc = paginatedDocument
                        lastSyncedSpread = targetSpread
                    }
                }
            }

            val visibleSpread = pagerState.currentPage.coerceIn(0, spreadCount - 1)
            val visibleSpreadStart = resolvePageIndexForSpread(
                spreadIndex = visibleSpread,
                pageCount = paginatedDocument.pageCount,
                isSpreadMode = isSpreadMode,
            )
            val visibleLeftPage = paginatedDocument.pages[visibleSpreadStart]
            val visibleRightPage = if (isSpreadMode) {
                paginatedDocument.pages.getOrNull(visibleSpreadStart + 1)
            } else {
                null
            }
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .then(
                        if (!paginatedDocument.isComplete) {
                            Modifier.nestedScroll(boundaryOverscrollConnection)
                        } else {
                            Modifier
                        },
                    )
                    .then(
                        buildInputModifier(
                            tapKey = pagerState,
                            leftPage = visibleLeftPage,
                            rightPage = visibleRightPage,
                            enableDiscreteHorizontalSwipe = false,
                            onTapPrevPage = {
                                val prevSpread = (pagerState.targetPage - 1).coerceAtLeast(0)
                                if (prevSpread != pagerState.targetPage) {
                                    coroutineScope.launch {
                                        pagerState.animateScrollToPage(prevSpread)
                                    }
                                } else if (!latestPaginatedDoc.isComplete &&
                                    pagerState.settledPage <= 0 &&
                                    (latestPaginatedDoc.pages.firstOrNull()?.startCharOffset ?: 0) > 0
                                ) {
                                    latestOnPrevPage()
                                }
                            },
                            onTapNextPage = {
                                val maxSpread = (latestSpreadCount - 1).coerceAtLeast(0)
                                val nextSpread = (pagerState.targetPage + 1).coerceAtMost(maxSpread)
                                if (nextSpread != pagerState.targetPage) {
                                    coroutineScope.launch {
                                        pagerState.animateScrollToPage(nextSpread)
                                    }
                                } else if (!latestPaginatedDoc.isComplete &&
                                    pagerState.settledPage >= maxSpread &&
                                    latestPaginatedDoc.pages.lastOrNull()?.isFinalPage == false
                                ) {
                                    latestOnNextPage()
                                }
                            },
                        ),
                    ),
            ) {
                HorizontalPager(
                    state = pagerState,
                    beyondViewportPageCount = 1,
                    userScrollEnabled = userScrollEnabled,
                    modifier = Modifier
                        .fillMaxSize()
                        .testTag("reader_paginated_pager"),
                ) { spreadIdx ->
                    val pageSpreadStart = resolvePageIndexForSpread(
                        spreadIndex = spreadIdx,
                        pageCount = paginatedDocument.pageCount,
                        isSpreadMode = isSpreadMode,
                    )
                    val pageLeft = paginatedDocument.pages[pageSpreadStart]
                    val pageRight = if (isSpreadMode) {
                        paginatedDocument.pages.getOrNull(pageSpreadStart + 1)
                    } else {
                        null
                    }
                    RenderSpread(leftPage = pageLeft, rightPage = pageRight)
                }
            }
        }
    } else {
        val spreadStart = if (isSpreadMode) {
            (currentPage - (currentPage % 2))
                .coerceIn(0, (paginatedDocument.pageCount - 1).coerceAtLeast(0))
        } else {
            currentPage.coerceIn(0, (paginatedDocument.pageCount - 1).coerceAtLeast(0))
        }
        val leftPage = paginatedDocument.pages[spreadStart]
        val rightPage = if (isSpreadMode) {
            paginatedDocument.pages.getOrNull(spreadStart + 1)
        } else {
            null
        }
        Box(
            modifier = Modifier
                .fillMaxSize()
                .then(
                    buildInputModifier(
                        tapKey = Unit,
                        leftPage = leftPage,
                        rightPage = rightPage,
                        enableDiscreteHorizontalSwipe = true,
                        onTapPrevPage = onPrevPage,
                        onTapNextPage = onNextPage,
                    ),
                ),
        ) {
            RenderSpread(leftPage = leftPage, rightPage = rightPage)
        }
    }
}

@Composable
internal fun BoxScope.ReaderOverlaysHost(
    context: Context,
    density: Density,
    parsedDocument: ParsedDocument?,
    nonEInkMode: Boolean,
    formatting: ReaderFormatting,
    readingFontSelection: EInkFontSelection,
    userFonts: List<EInkFontFamily>,
    canOpenExternalUrls: Boolean,
    symHorizontalCutoutDp: Dp,
    effectiveCutoutInsets: DisplayCutoutInsets,
    isFinalPageActionBarVisible: Boolean,
    footnoteReturnAnchor: ReaderReturnAnchor?,
    activeFootnote: FootnoteDefinition?,
    activeFootnotePage: Int,
    effectiveActiveImageAlt: ImageAltText?,
    activeTableBlockIndex: Int?,
    activeTableColPage: Int,
    activeTableRowPage: Int,
    activeTablePinFirstColumn: Boolean,
    activeTableTitle: String?,
    selectedLinkUrl: String?,
    wordLookupSheet: WordLookupSheetState? = null,
    toastMessage: String?,
    showFormattingSheet: Boolean,
    isFormattingSheetMounted: Boolean,
    isFootnoteSheetMounted: Boolean,
    isTableModalMounted: Boolean,
    isWordLookupSheetMounted: Boolean = false,
    onFootnoteSheetMountedChanged: (Boolean) -> Unit,
    onTableModalMountedChanged: (Boolean) -> Unit,
    onWordLookupSheetMountedChanged: (Boolean) -> Unit = {},
    onReturnFromFootnoteJump: () -> Unit,
    onDismissFootnoteReturnAnchor: () -> Unit,
    onSetFootnotePage: (Int) -> Unit,
    onSetFootnoteTotalPages: (Int) -> Unit,
    onJumpToActiveFootnote: () -> Unit,
    onOpenLinkActionSheet: (String) -> Unit,
    onDismissLinkActionSheet: () -> Unit,
    onSaveLinkToLater: (String) -> Unit,
    onOpenFootnote: (String) -> Unit,
    onDismissFootnote: () -> Unit,
    onJumpToBacklink: (Int, Int) -> Unit,
    onSetTableColPage: (Int) -> Unit,
    onSetTableRowPage: (Int) -> Unit,
    onToggleTablePinFirstColumn: () -> Unit,
    onSetTableViewerPageBounds: (Int, Int) -> Unit,
    onDismissTableViewer: () -> Unit,
    onDismissImageAlt: () -> Unit,
    onExplainWordOnline: () -> Unit = {},
    onDismissWordLookup: () -> Unit = {},
    onDismissToast: () -> Unit,
) {
    if (footnoteReturnAnchor != null &&
        activeFootnote == null &&
        !isFootnoteSheetMounted &&
        activeTableBlockIndex == null &&
        !isTableModalMounted &&
        selectedLinkUrl == null &&
        effectiveActiveImageAlt == null &&
        wordLookupSheet == null &&
        !isWordLookupSheetMounted &&
        !showFormattingSheet &&
        !isFormattingSheetMounted
    ) {
        val returnPillBottomPad = when {
            !toastMessage.isNullOrBlank() -> if (isFinalPageActionBarVisible) 136.dp else 90.dp
            isFinalPageActionBarVisible -> 96.dp
            else -> 44.dp
        }
        ReaderFootnoteReturnPill(
            returnAnchor = footnoteReturnAnchor,
            onReturnToText = onReturnFromFootnoteJump,
            onDismissReturn = onDismissFootnoteReturnAnchor,
            modifier = Modifier
                .align(Alignment.BottomCenter)
                .padding(
                    start = 16.dp + symHorizontalCutoutDp,
                    end = 16.dp + symHorizontalCutoutDp,
                    bottom = returnPillBottomPad,
                ),
        )
    }

    EInkAnimatedBottomSheet(
        value = activeFootnote,
        onDismiss = onDismissFootnote,
        onMountedChanged = onFootnoteSheetMountedChanged,
    ) { footnote ->
        ReaderFootnoteBox(
            footnote = footnote,
            currentPage = activeFootnotePage,
            nonEInkMode = nonEInkMode,
            formatting = formatting,
            readingFontSelection = readingFontSelection,
            userFonts = userFonts,
            horizontalCutoutInset = symHorizontalCutoutDp,
            onPageChange = onSetFootnotePage,
            onTotalPagesChanged = onSetFootnoteTotalPages,
            onJumpToNote = onJumpToActiveFootnote,
            onClickExternalUrl = { url ->
                if (!nonEInkMode) {
                    onOpenLinkActionSheet(url)
                } else {
                    tryOpenExternalUrl(context, url)
                }
            },
            onDismiss = onDismissFootnote,
            hostedInSheet = true,
        )
    }

    val shownImageAlt = effectiveActiveImageAlt
    if (shownImageAlt != null) {
        ReaderImageAltBox(
            imageAlt = shownImageAlt,
            formatting = formatting,
            readingFontSelection = readingFontSelection,
            userFonts = userFonts,
            horizontalCutoutInset = symHorizontalCutoutDp,
            onDismiss = onDismissImageAlt,
        )
    }

    val activeTableIdx = activeTableBlockIndex
    val activeTableBlock = activeTableIdx?.let { idx ->
        parsedDocument?.blocks?.getOrNull(idx) as? DocBlock.TableBlock
    }
    val activeTableModalPayload = activeTableBlock?.let { tableBlock ->
        (activeTableIdx ?: 0) to tableBlock
    }
    EInkAnimatedFullScreenModal(
        value = activeTableModalPayload,
        onDismiss = onDismissTableViewer,
        onMountedChanged = onTableModalMountedChanged,
    ) { (_, tableBlock) ->
        ReaderTableViewerSheet(
            table = tableBlock,
            titleLabel = activeTableTitle,
            colPage = activeTableColPage,
            rowPage = activeTableRowPage,
            pinFirstColumn = activeTablePinFirstColumn,
            nonEInkMode = nonEInkMode,
            formatting = formatting,
            userFonts = userFonts,
            horizontalCutoutInset = symHorizontalCutoutDp,
            topCutoutInset = with(density) { effectiveCutoutInsets.topPx.toDp() },
            bottomCutoutInset = with(density) { effectiveCutoutInsets.bottomPx.toDp() },
            canOpenExternalUrls = canOpenExternalUrls,
            allowLinkActionSheetWithoutBrowser = !nonEInkMode,
            onColPageChange = onSetTableColPage,
            onRowPageChange = onSetTableRowPage,
            onTogglePinFirstColumn = onToggleTablePinFirstColumn,
            onReportPageBounds = onSetTableViewerPageBounds,
            onOpenFootnote = onOpenFootnote,
            onJumpToBacklink = onJumpToBacklink,
            onOpenLink = { url ->
                if (!nonEInkMode) {
                    onOpenLinkActionSheet(url)
                } else {
                    tryOpenExternalUrl(context, url)
                }
            },
            onDismiss = onDismissTableViewer,
            hostedInModal = true,
        )
    }

    EInkAnimatedBottomSheet(
        value = wordLookupSheet,
        onDismiss = onDismissWordLookup,
        onMountedChanged = onWordLookupSheetMountedChanged,
    ) { lookup ->
        WordLookupSheet(
            state = lookup,
            onExplainOnline = onExplainWordOnline,
            onDismiss = onDismissWordLookup,
            horizontalCutoutInset = symHorizontalCutoutDp,
            hostedInSheet = true,
        )
    }

    if (!nonEInkMode && selectedLinkUrl != null) {
        var linkBrowserError by remember(selectedLinkUrl) { mutableStateOf<String?>(null) }
        ReaderLinkActionSheet(
            url = selectedLinkUrl,
            horizontalCutoutInset = symHorizontalCutoutDp,
            browserErrorMessage = linkBrowserError,
            onSaveToLater = { onSaveLinkToLater(selectedLinkUrl) },
            onOpenInBrowser = {
                if (tryOpenExternalUrl(context, selectedLinkUrl)) {
                    onDismissLinkActionSheet()
                } else {
                    linkBrowserError = "No browser app found on this device."
                }
            },
            onDismiss = onDismissLinkActionSheet,
        )
    }

    val toastBottomPad = if (isFinalPageActionBarVisible) {
        96.dp
    } else {
        44.dp
    }
    EInkToastHost(
        message = toastMessage,
        maxLines = 2,
        onClick = onDismissToast,
        clickContentDescription = "Dismiss notification",
        modifier = Modifier
            .align(Alignment.BottomCenter)
            .padding(
                start = 16.dp + symHorizontalCutoutDp,
                end = 16.dp + symHorizontalCutoutDp,
                bottom = toastBottomPad,
            ),
    )
}

@Composable
private fun paginatedReaderInputModifier(
    context: Context,
    density: Density,
    tapKey: Any,
    metrics: PageLayoutMetrics,
    leftPage: RenderedPage,
    rightPage: RenderedPage?,
    parsedDocument: ParsedDocument?,
    isBook: Boolean,
    showOverlay: Boolean,
    showFormattingSheet: Boolean,
    nonEInkMode: Boolean,
    canOpenExternalUrls: Boolean,
    selectedLinkUrl: String?,
    activeFootnote: FootnoteDefinition?,
    activeTableBlockIndex: Int?,
    activeImageAlt: ImageAltText?,
    wordLookupSheet: WordLookupSheetState?,
    linkHorizontalSlopPx: Float,
    linkVerticalSlopPx: Float,
    footnoteHorizontalSlopPx: Float,
    footnoteVerticalSlopPx: Float,
    enableDiscreteHorizontalSwipe: Boolean,
    onPrevPage: () -> Unit,
    onNextPage: () -> Unit,
    onTapPrevPage: () -> Unit,
    onTapNextPage: () -> Unit,
    onToggleOverlay: () -> Unit,
    onOpenLinkActionSheet: (String) -> Unit,
    onDismissLinkActionSheet: () -> Unit,
    onOpenFootnote: (String) -> Unit,
    onDismissFootnote: () -> Unit,
    onJumpToBacklink: (Int, Int) -> Unit,
    onOpenTableViewer: (Int) -> Unit,
    onDismissTableViewer: () -> Unit,
    onOpenImageAlt: (ImageAltText) -> Unit,
    onDismissImageAlt: () -> Unit,
    onBookWordLongPressed: (PageWordHit) -> Unit,
    onDismissWordLookup: () -> Unit,
): Modifier {
    val latestMetrics by rememberUpdatedState(metrics)
    val latestLeftPage by rememberUpdatedState(leftPage)
    val latestRightPage by rememberUpdatedState(rightPage)
    val latestParsedDocument by rememberUpdatedState(parsedDocument)
    val latestIsBook by rememberUpdatedState(isBook)
    val latestLinkHorizontalSlopPx by rememberUpdatedState(linkHorizontalSlopPx)
    val latestLinkVerticalSlopPx by rememberUpdatedState(linkVerticalSlopPx)
    val latestFootnoteHorizontalSlopPx by rememberUpdatedState(footnoteHorizontalSlopPx)
    val latestFootnoteVerticalSlopPx by rememberUpdatedState(footnoteVerticalSlopPx)
    val latestShowOverlay by rememberUpdatedState(showOverlay)
    val latestShowFormattingSheet by rememberUpdatedState(showFormattingSheet)
    val latestNonEInkMode by rememberUpdatedState(nonEInkMode)
    val latestCanOpenExternalUrls by rememberUpdatedState(canOpenExternalUrls)
    val latestSelectedLinkUrl by rememberUpdatedState(selectedLinkUrl)
    val latestActiveFootnote by rememberUpdatedState(activeFootnote)
    val latestActiveTableBlockIndex by rememberUpdatedState(activeTableBlockIndex)
    val latestActiveImageAlt by rememberUpdatedState(activeImageAlt)
    val latestWordLookupSheet by rememberUpdatedState(wordLookupSheet)
    val latestOnPrevPage by rememberUpdatedState(onPrevPage)
    val latestOnNextPage by rememberUpdatedState(onNextPage)
    val latestOnTapPrevPage by rememberUpdatedState(onTapPrevPage)
    val latestOnTapNextPage by rememberUpdatedState(onTapNextPage)
    val latestOnToggleOverlay by rememberUpdatedState(onToggleOverlay)
    val latestOnOpenLinkActionSheet by rememberUpdatedState(onOpenLinkActionSheet)
    val latestOnDismissLinkActionSheet by rememberUpdatedState(onDismissLinkActionSheet)
    val latestOnOpenFootnote by rememberUpdatedState(onOpenFootnote)
    val latestOnDismissFootnote by rememberUpdatedState(onDismissFootnote)
    val latestOnJumpToBacklink by rememberUpdatedState(onJumpToBacklink)
    val latestOnOpenTableViewer by rememberUpdatedState(onOpenTableViewer)
    val latestOnDismissTableViewer by rememberUpdatedState(onDismissTableViewer)
    val latestOnOpenImageAlt by rememberUpdatedState(onOpenImageAlt)
    val latestOnDismissImageAlt by rememberUpdatedState(onDismissImageAlt)
    val latestOnBookWordLongPressed by rememberUpdatedState(onBookWordLongPressed)
    val latestOnDismissWordLookup by rememberUpdatedState(onDismissWordLookup)

    return Modifier
        .semantics {
            customActions = listOf(
                CustomAccessibilityAction("Next page") {
                    latestOnNextPage()
                    true
                },
                CustomAccessibilityAction("Previous page") {
                    latestOnPrevPage()
                    true
                },
                CustomAccessibilityAction("Toggle reader controls") {
                    latestOnToggleOverlay()
                    true
                },
            )
        }
        .then(
            if (enableDiscreteHorizontalSwipe) {
                Modifier.eInkHorizontalSwipe(
                    threshold = 64.dp,
                    onSwipeLeft = {
                        when {
                            latestActiveImageAlt != null -> latestOnDismissImageAlt()
                            latestActiveTableBlockIndex != null -> latestOnDismissTableViewer()
                            latestActiveFootnote != null -> latestOnDismissFootnote()
                            latestSelectedLinkUrl != null -> latestOnDismissLinkActionSheet()
                            latestWordLookupSheet != null -> latestOnDismissWordLookup()
                            latestShowOverlay || latestShowFormattingSheet -> latestOnToggleOverlay()
                            else -> latestOnNextPage()
                        }
                    },
                    onSwipeRight = {
                        when {
                            latestActiveImageAlt != null -> latestOnDismissImageAlt()
                            latestActiveTableBlockIndex != null -> latestOnDismissTableViewer()
                            latestActiveFootnote != null -> latestOnDismissFootnote()
                            latestSelectedLinkUrl != null -> latestOnDismissLinkActionSheet()
                            latestWordLookupSheet != null -> latestOnDismissWordLookup()
                            latestShowOverlay || latestShowFormattingSheet -> latestOnToggleOverlay()
                            else -> latestOnPrevPage()
                        }
                    },
                )
            } else {
                Modifier
            },
        )
        .eInkVerticalSwipe(
            threshold = 56.dp,
            onSwipeUp = {
                when {
                    latestActiveImageAlt != null -> latestOnDismissImageAlt()
                    latestActiveTableBlockIndex != null -> latestOnDismissTableViewer()
                    latestActiveFootnote != null -> latestOnDismissFootnote()
                    latestSelectedLinkUrl != null -> latestOnDismissLinkActionSheet()
                    latestWordLookupSheet != null -> latestOnDismissWordLookup()
                    latestShowOverlay -> latestOnToggleOverlay()
                }
            },
            onSwipeDown = {
                when {
                    latestActiveImageAlt != null -> latestOnDismissImageAlt()
                    latestActiveTableBlockIndex != null -> latestOnDismissTableViewer()
                    latestActiveFootnote != null -> latestOnDismissFootnote()
                    latestSelectedLinkUrl != null -> latestOnDismissLinkActionSheet()
                    latestWordLookupSheet != null -> latestOnDismissWordLookup()
                    else -> latestOnToggleOverlay()
                }
            },
        )
        .pointerInput(tapKey) {
            detectTapGestures(
                onLongPress = { offset ->
                    when (
                        val hit = resolvePaginatedReaderLongPressHit(
                            tapX = offset.x,
                            tapY = offset.y,
                            metrics = latestMetrics,
                            leftPage = latestLeftPage,
                            rightPage = latestRightPage,
                            parsedDoc = latestParsedDocument,
                            isBook = latestIsBook,
                            showOverlay = latestShowOverlay,
                            showFormattingSheet = latestShowFormattingSheet,
                            showLinkActionSheet = latestSelectedLinkUrl != null,
                            showFootnoteBox = latestActiveFootnote != null,
                            showTableViewer = latestActiveTableBlockIndex != null,
                            showImageAltBox = latestActiveImageAlt != null,
                            showWordLookupSheet = latestWordLookupSheet != null,
                        )
                    ) {
                        is PaginatedLongPressHit.ImageAlt -> latestOnOpenImageAlt(hit.imageAlt)
                        is PaginatedLongPressHit.BookWord -> latestOnBookWordLongPressed(hit.wordHit)
                        null -> Unit
                    }
                },
                onTap = { offset ->
                    val decision = resolvePaginatedReaderTapDecision(
                        tapX = offset.x,
                        tapY = offset.y,
                        viewportWidthPx = size.width,
                        metrics = latestMetrics,
                        leftPage = latestLeftPage,
                        rightPage = latestRightPage,
                        showOverlay = latestShowOverlay,
                        canOpenExternalUrls = latestCanOpenExternalUrls,
                        showFormattingSheet = latestShowFormattingSheet,
                        showLinkActionSheet = latestSelectedLinkUrl != null,
                        showFootnoteBox = latestActiveFootnote != null,
                        showTableViewer = latestActiveTableBlockIndex != null,
                        showImageAltBox = latestActiveImageAlt != null,
                        showWordLookupSheet = latestWordLookupSheet != null,
                        allowLinkActionSheetWithoutBrowser = !latestNonEInkMode,
                        horizontalSlopPx = latestLinkHorizontalSlopPx,
                        verticalSlopPx = latestLinkVerticalSlopPx,
                        footnoteHorizontalSlopPx = latestFootnoteHorizontalSlopPx,
                        footnoteVerticalSlopPx = latestFootnoteVerticalSlopPx,
                        density = density.density,
                    )
                    if (latestActiveImageAlt != null) {
                        latestOnDismissImageAlt()
                        return@detectTapGestures
                    }
                    if (latestActiveTableBlockIndex != null) {
                        latestOnDismissTableViewer()
                        return@detectTapGestures
                    }
                    if (latestActiveFootnote != null) {
                        latestOnDismissFootnote()
                        return@detectTapGestures
                    }
                    if (latestSelectedLinkUrl != null) {
                        latestOnDismissLinkActionSheet()
                        return@detectTapGestures
                    }
                    if (latestWordLookupSheet != null) {
                        latestOnDismissWordLookup()
                        return@detectTapGestures
                    }
                    if (decision.action == ReaderTapAction.OPEN_TABLE_VIEWER &&
                        decision.tableBlockIndex != null
                    ) {
                        latestOnOpenTableViewer(decision.tableBlockIndex)
                        return@detectTapGestures
                    }
                    if (decision.action == ReaderTapAction.OPEN_FOOTNOTE &&
                        decision.hitFootnoteId != null
                    ) {
                        latestOnOpenFootnote(decision.hitFootnoteId)
                        return@detectTapGestures
                    }
                    if (decision.action == ReaderTapAction.JUMP_BACKLINK &&
                        decision.backlinkBlockIndex != null
                    ) {
                        latestOnJumpToBacklink(
                            decision.backlinkBlockIndex,
                            decision.backlinkCharOffset,
                        )
                        return@detectTapGestures
                    }
                    if (decision.action == ReaderTapAction.OPEN_LINK_OR_EMBED &&
                        decision.hitUrl != null
                    ) {
                        if (!latestNonEInkMode && !decision.isArticleTitleLink) {
                            latestOnOpenLinkActionSheet(decision.hitUrl)
                            return@detectTapGestures
                        }
                        if (tryOpenExternalUrl(context, decision.hitUrl)) {
                            return@detectTapGestures
                        }
                    }
                    val action = if (decision.action == ReaderTapAction.OPEN_LINK_OR_EMBED) {
                        resolveReaderTapZoneAction(offset.x, size.width)
                    } else {
                        decision.action
                    }
                    when (action) {
                        ReaderTapAction.PREV_PAGE -> latestOnTapPrevPage()
                        ReaderTapAction.NEXT_PAGE -> latestOnTapNextPage()
                        ReaderTapAction.TOGGLE_OVERLAY,
                        ReaderTapAction.OPEN_LINK_OR_EMBED,
                        ReaderTapAction.OPEN_FOOTNOTE,
                        ReaderTapAction.JUMP_BACKLINK,
                        ReaderTapAction.OPEN_TABLE_VIEWER,
                        -> latestOnToggleOverlay()
                    }
                },
            )
        }
}

@Composable
private fun ReaderPaginatedSpreadContent(
    isSpreadMode: Boolean,
    metrics: PageLayoutMetrics,
    leftPage: RenderedPage,
    rightPage: RenderedPage?,
    doc: ReaderDocumentEntity?,
    nonEInkMode: Boolean,
    shouldPlayAnimation: Boolean,
    canOpenExternalUrls: Boolean,
    paints: ReaderDrawPaints,
    peekInlineImageBitmap: (String) -> Bitmap?,
    loadInlineImageBitmap: suspend (String) -> Bitmap?,
    loadAnimatedMediaFile: suspend (String, String?, String?) -> File?,
    onConfirmPendingAction: () -> Unit,
    onMarkFeedUnseen: () -> Unit,
    onToggleFavorite: () -> Unit,
    showFinalFetchFullArticle: Boolean,
    isFetchingFullArticle: Boolean,
    onFetchFullArticle: () -> Unit,
    symHorizontalCutoutDp: Dp,
) {
    val density = LocalDensity.current
    if (isSpreadMode) {
        val outerHorizontalMarginDp = with(density) { metrics.outerHorizontalMarginPx.toDp() }
        val paneWidthDp = with(density) { metrics.paneWidthPx.toDp() }
        val centerGutterDp = with(density) { metrics.centerGutterPx.toDp() }
        Row(
            modifier = Modifier
                .fillMaxSize()
                .padding(horizontal = outerHorizontalMarginDp),
        ) {
            ReaderPaneSlot(
                page = leftPage,
                doc = doc,
                nonEInkMode = nonEInkMode,
                shouldPlayAnimation = shouldPlayAnimation,
                canOpenExternalUrls = canOpenExternalUrls,
                paints = paints,
                peekInlineImageBitmap = peekInlineImageBitmap,
                loadInlineImageBitmap = loadInlineImageBitmap,
                loadAnimatedMediaFile = loadAnimatedMediaFile,
                onConfirmPendingAction = onConfirmPendingAction,
                onMarkFeedUnseen = onMarkFeedUnseen,
                onToggleFavorite = onToggleFavorite,
                showFetchFullArticle = showFinalFetchFullArticle,
                isFetchingFullArticle = isFetchingFullArticle,
                onFetchFullArticle = onFetchFullArticle,
                horizontalActionBarInset = 0.dp,
                modifier = Modifier
                    .width(paneWidthDp)
                    .fillMaxHeight(),
            )
            Spacer(modifier = Modifier.width(centerGutterDp))
            Box(
                modifier = Modifier
                    .width(paneWidthDp)
                    .fillMaxHeight(),
            ) {
                if (rightPage != null) {
                    ReaderPaneSlot(
                        page = rightPage,
                        doc = doc,
                        nonEInkMode = nonEInkMode,
                        shouldPlayAnimation = shouldPlayAnimation,
                        canOpenExternalUrls = canOpenExternalUrls,
                        paints = paints,
                        peekInlineImageBitmap = peekInlineImageBitmap,
                        loadInlineImageBitmap = loadInlineImageBitmap,
                        loadAnimatedMediaFile = loadAnimatedMediaFile,
                        onConfirmPendingAction = onConfirmPendingAction,
                        onMarkFeedUnseen = onMarkFeedUnseen,
                        onToggleFavorite = onToggleFavorite,
                        showFetchFullArticle = showFinalFetchFullArticle,
                        isFetchingFullArticle = isFetchingFullArticle,
                        onFetchFullArticle = onFetchFullArticle,
                        horizontalActionBarInset = 0.dp,
                        modifier = Modifier.fillMaxSize(),
                    )
                }
            }
        }
    } else {
        ReaderPaneSlot(
            page = leftPage,
            doc = doc,
            nonEInkMode = nonEInkMode,
            shouldPlayAnimation = shouldPlayAnimation,
            canOpenExternalUrls = canOpenExternalUrls,
            paints = paints,
            peekInlineImageBitmap = peekInlineImageBitmap,
            loadInlineImageBitmap = loadInlineImageBitmap,
            loadAnimatedMediaFile = loadAnimatedMediaFile,
            onConfirmPendingAction = onConfirmPendingAction,
            onMarkFeedUnseen = onMarkFeedUnseen,
            onToggleFavorite = onToggleFavorite,
            showFetchFullArticle = showFinalFetchFullArticle,
            isFetchingFullArticle = isFetchingFullArticle,
            onFetchFullArticle = onFetchFullArticle,
            horizontalActionBarInset = symHorizontalCutoutDp,
            modifier = Modifier.fillMaxSize(),
        )
    }
}

@Composable
private fun ReaderPaneSlot(
    page: RenderedPage,
    doc: ReaderDocumentEntity?,
    nonEInkMode: Boolean,
    shouldPlayAnimation: Boolean,
    canOpenExternalUrls: Boolean,
    paints: ReaderDrawPaints,
    peekInlineImageBitmap: (String) -> Bitmap?,
    loadInlineImageBitmap: suspend (String) -> Bitmap?,
    loadAnimatedMediaFile: suspend (String, String?, String?) -> File?,
    onConfirmPendingAction: () -> Unit,
    onMarkFeedUnseen: () -> Unit,
    onToggleFavorite: () -> Unit,
    showFetchFullArticle: Boolean,
    isFetchingFullArticle: Boolean,
    onFetchFullArticle: () -> Unit,
    horizontalActionBarInset: Dp,
    modifier: Modifier = Modifier,
) {
    Box(modifier = modifier) {
        ReaderPageView(
            page = page,
            trimTopPx = 0,
            nonEInkMode = nonEInkMode,
            shouldPlayAnimation = shouldPlayAnimation,
            canOpenExternalUrls = canOpenExternalUrls,
            paints = paints,
            peekInlineImageBitmap = peekInlineImageBitmap,
            loadInlineImageBitmap = loadInlineImageBitmap,
            loadAnimatedMediaFile = loadAnimatedMediaFile,
            modifier = Modifier.fillMaxSize(),
        )
        if (page.isFinalPage && doc != null) {
            FinalPageInlineActionBar(
                doc = doc,
                onCompleteAction = onConfirmPendingAction,
                onMarkFeedUnseen = onMarkFeedUnseen,
                onToggleFavorite = onToggleFavorite,
                showFetchFullArticle = showFetchFullArticle,
                isFetchingFullArticle = isFetchingFullArticle,
                onFetchFullArticle = onFetchFullArticle,
                modifier = Modifier
                    .align(Alignment.BottomCenter)
                    .fillMaxWidth()
                    .height(resolveFinalPageActionBarHeightDp(showFetchFullArticle).dp)
                    .padding(horizontal = 12.dp + horizontalActionBarInset, vertical = 4.dp),
            )
        }
    }
}
