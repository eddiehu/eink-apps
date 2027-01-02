package com.epod.reader.ui.components

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.snapshots.SnapshotStateMap
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.epod.eink.ui.components.eInkClickable
import com.epod.eink.ui.theme.EInkTheme
import com.epod.eink.ui.theme.EInkTypography
import com.epod.reader.engine.model.PageSlice

@Composable
internal fun WideTableHorizontalOverlay(
    slice: PageSlice.TableSlice,
    trimTopPx: Int,
    isScrollableMode: Boolean,
    paints: ReaderDrawPaints,
    canOpenExternalUrls: Boolean,
    allowLinkActionSheetWithoutBrowser: Boolean,
    showOverlay: Boolean,
    sharedHorizontalScrollOffsets: SnapshotStateMap<Int, Int>,
    onToggleOverlay: () -> Unit,
    onOpenTableViewer: (Int) -> Unit,
    onOpenFootnote: (String) -> Unit,
    onJumpToBacklink: (Int, Int) -> Unit,
    onOpenLink: (String) -> Unit,
) {
    val density = LocalDensity.current
    val colors = EInkTheme.colors
    val style = EInkTheme.style
    val scrollState: ScrollState = rememberScrollState(
        initial = sharedHorizontalScrollOffsets[slice.blockIndex] ?: 0,
    )

    val latestShowOverlay by rememberUpdatedState(showOverlay)
    val latestOnToggleOverlay by rememberUpdatedState(onToggleOverlay)
    val latestOnOpenTableViewer by rememberUpdatedState(onOpenTableViewer)
    val latestOnOpenFootnote by rememberUpdatedState(onOpenFootnote)
    val latestOnJumpToBacklink by rememberUpdatedState(onJumpToBacklink)
    val latestOnOpenLink by rememberUpdatedState(onOpenLink)
    val latestIncludeExternal by rememberUpdatedState(
        canOpenExternalUrls || allowLinkActionSheetWithoutBrowser,
    )

    LaunchedEffect(scrollState, slice.blockIndex) {
        snapshotFlow { scrollState.value }
            .collect { value ->
                if (sharedHorizontalScrollOffsets[slice.blockIndex] != value) {
                    sharedHorizontalScrollOffsets[slice.blockIndex] = value
                }
            }
    }

    LaunchedEffect(scrollState, slice.blockIndex) {
        snapshotFlow {
            (sharedHorizontalScrollOffsets[slice.blockIndex] ?: 0) to scrollState.maxValue
        }.collect { (target, maxVal) ->
            if (!scrollState.isScrollInProgress &&
                target in 0..maxVal &&
                scrollState.value != target
            ) {
                scrollState.scrollTo(target)
            }
        }
    }

    val barTopRelY = (slice.gridTopOffsetYPx - slice.expandBarHeightPx).coerceAtLeast(0)
    val rowsBottomRelY = slice.rows.lastOrNull()?.let { it.yOffsetPx + it.heightPx } ?: slice.gridTopOffsetYPx
    val overlayHeightPx = (rowsBottomRelY - barTopRelY).coerceAtLeast(0)
    if (overlayHeightPx <= 0 || slice.widthPx <= 0) return

    val gridHeightPx = (rowsBottomRelY - slice.gridTopOffsetYPx).coerceAtLeast(1)
    val isTrimmedCont = isScrollableMode && slice.isContinuation && trimTopPx > slice.yPx
    val horizSlopPx = with(density) { 10.dp.toPx() }
    val vertSlopPx = with(density) { 8.dp.toPx() }

    Column(
        modifier = Modifier
            .offset { IntOffset(slice.xPx, slice.yPx + barTopRelY - trimTopPx) }
            .size(
                width = with(density) { slice.widthPx.toDp() },
                height = with(density) { overlayHeightPx.toDp() },
            )
            .clipToBounds(),
    ) {
        if (slice.expandBarHeightPx > 0) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(with(density) { slice.expandBarHeightPx.toDp() }),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                BasicText(
                    text = slice.expandHeaderMetaText.orEmpty(),
                    style = EInkTypography.caption.copy(
                        color = colors.inkSecondary,
                        fontSize = 11.sp,
                        fontFeatureSettings = "tnum",
                    ),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier
                        .weight(1f)
                        .padding(end = 8.dp),
                )
                val pillShape = if (style.isTonal) RoundedCornerShape(6.dp) else RoundedCornerShape(0.dp)
                val pillBg = if (style.isTonal) colors.surfaceSubtle else colors.background
                val pillBorder = if (style.isTonal) colors.divider else colors.border
                Row(
                    modifier = Modifier
                        .clip(pillShape)
                        .background(pillBg)
                        .border(1.dp, pillBorder, pillShape)
                        .eInkClickable { latestOnOpenTableViewer(slice.blockIndex) }
                        .padding(horizontal = 8.dp, vertical = 4.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    BasicText(
                        text = slice.expandButtonLabel ?: "View table",
                        style = EInkTypography.caption.copy(
                            color = colors.ink,
                            fontSize = 11.sp,
                            fontWeight = FontWeight.SemiBold,
                            fontFeatureSettings = "tnum",
                        ),
                        maxLines = 1,
                    )
                    ExternalLinkGlyph(
                        color = if (style.isTonal) colors.accent else colors.ink,
                        modifier = Modifier.size(9.dp),
                    )
                }
            }
        }

        Box(
            modifier = Modifier
                .fillMaxWidth()
                .height(with(density) { gridHeightPx.toDp() })
                .pointerInput(slice, latestShowOverlay, latestIncludeExternal) {
                    detectTapGestures(
                        onTap = { tap ->
                            if (latestShowOverlay) {
                                latestOnToggleOverlay()
                                return@detectTapGestures
                            }
                            val pageTapX = slice.xPx + tap.x
                            val pageTapY = slice.yPx + slice.gridTopOffsetYPx + tap.y
                            val hit = findTableSliceTapHit(
                                slice = slice,
                                tapX = pageTapX,
                                tapY = pageTapY,
                                horizontalScrollPx = scrollState.value.toFloat(),
                                horizontalSlopPx = horizSlopPx,
                                verticalSlopPx = vertSlopPx,
                                footnoteHorizontalSlopPx = horizSlopPx * 1.4f,
                                footnoteVerticalSlopPx = vertSlopPx * 1.4f,
                                includeFootnotesAndBacklinks = true,
                                includeExternalLinks = latestIncludeExternal,
                                includeTableViewer = false,
                                density = density.density,
                            )
                            when (hit) {
                                is PageTapHit.Footnote -> latestOnOpenFootnote(hit.footnoteId)
                                is PageTapHit.Backlink -> latestOnJumpToBacklink(
                                    hit.targetBlockIndex,
                                    hit.targetCharOffset,
                                )
                                is PageTapHit.ExternalLink -> latestOnOpenLink(hit.url)
                                is PageTapHit.TableViewer -> latestOnOpenTableViewer(hit.blockIndex)
                                is PageTapHit.ImageViewer, null -> latestOnToggleOverlay()
                            }
                        },
                    )
                },
        ) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .horizontalScroll(scrollState),
            ) {
                Canvas(
                    modifier = Modifier
                        .width(with(density) { slice.virtualWidthPx.coerceAtLeast(slice.widthPx).toDp() })
                        .height(with(density) { gridHeightPx.toDp() }),
                ) {
                    val leftVis = scrollState.value.toFloat()
                    val rightVis = leftVis + slice.widthPx.toFloat()
                    drawTableGridRows(
                        originX = 0f,
                        originY = 0f,
                        virtualWidthPx = slice.virtualWidthPx,
                        ruleWidthPx = slice.ruleWidthPx,
                        rows = slice.rows,
                        isTonal = style.isTonal,
                        surfaceSubtleColor = colors.surfaceSubtle,
                        borderColor = colors.border,
                        dividerColor = colors.divider,
                        inkArgb = paints.inkArgb,
                        linkColorArgb = paints.accentArgb,
                        footnotePillColors = paints.footnotePillColors,
                        fallbackCellPaint = paints.tableFallbackCellPaint,
                        fallbackHeaderPaint = paints.tableFallbackHeaderPaint,
                        skipTopRule = isTrimmedCont,
                        skipRepeatedHeaders = isTrimmedCont,
                        visibleLeftPx = leftVis,
                        visibleRightPx = rightVis,
                        rowOffsetBaseYPx = slice.gridTopOffsetYPx,
                    )
                }
            }

            if (scrollState.maxValue > 0) {
                val trackFraction = (slice.widthPx.toFloat() / slice.virtualWidthPx.coerceAtLeast(1).toFloat())
                    .coerceIn(0.12f, 1f)
                val scrollFraction = (scrollState.value.toFloat() / scrollState.maxValue.coerceAtLeast(1).toFloat())
                    .coerceIn(0f, 1f)
                Canvas(
                    modifier = Modifier
                        .align(Alignment.BottomStart)
                        .fillMaxWidth()
                        .height(2.dp),
                ) {
                    drawRect(
                        color = colors.divider,
                        topLeft = Offset.Zero,
                        size = size,
                    )
                    val thumbW = size.width * trackFraction
                    val thumbX = (size.width - thumbW) * scrollFraction
                    drawRect(
                        color = colors.inkSecondary,
                        topLeft = Offset(thumbX, 0f),
                        size = Size(thumbW, size.height),
                    )
                }
            }
        }
    }
}
