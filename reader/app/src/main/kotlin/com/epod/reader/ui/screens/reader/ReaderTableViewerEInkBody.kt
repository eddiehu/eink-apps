package com.epod.reader.ui.screens

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.epod.eink.ui.components.ChevronGlyph
import com.epod.eink.ui.components.EInkDivider
import com.epod.eink.ui.components.EInkIconButton
import com.epod.eink.ui.components.eInkDirectionalSwipe
import com.epod.eink.ui.components.rememberResponsiveUiSpacing
import com.epod.eink.ui.font.EInkFontFamily
import com.epod.eink.ui.theme.EInkTheme
import com.epod.eink.ui.theme.EInkTypography
import com.epod.reader.engine.model.DocBlock
import com.epod.reader.engine.model.ParagraphMeasurer
import com.epod.reader.engine.model.ReaderFormatting
import com.epod.reader.engine.table.TableLayoutEngine
import com.epod.reader.engine.table.TableViewerPageSlice
import com.epod.reader.engine.table.TableViewerPagedLayout
import com.epod.reader.ui.components.PageTapHit
import com.epod.reader.ui.components.ReaderDrawPaints
import com.epod.reader.ui.components.drawTableGridRows
import com.epod.reader.ui.components.findTableGridCellTapHit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

@Composable
internal fun EInkTableViewerBody(
    table: DocBlock.TableBlock,
    title: String,
    colPage: Int,
    rowPage: Int,
    pinFirstColumn: Boolean,
    formatting: ReaderFormatting,
    userFonts: List<EInkFontFamily>,
    measurer: ParagraphMeasurer,
    paints: ReaderDrawPaints,
    includeExternalLinks: Boolean,
    computeLayoutAsync: Boolean,
    onColPageChange: (Int) -> Unit,
    onRowPageChange: (Int) -> Unit,
    onTogglePinFirstColumn: () -> Unit,
    onReportPageBounds: (Int, Int) -> Unit,
    onOpenFootnote: (String) -> Unit,
    onJumpToBacklink: (Int, Int) -> Unit,
    onOpenLink: (String) -> Unit,
    onDismiss: () -> Unit,
) {
    val density = LocalDensity.current
    val readingFontScale = EInkTheme.systemFontScale
    val colors = EInkTheme.colors

    Column(modifier = Modifier.fillMaxSize()) {
        BoxWithConstraints(
            modifier = Modifier
                .weight(1f)
                .fillMaxWidth(),
        ) {
            val uiSpacing = rememberResponsiveUiSpacing(viewportWidthDp = maxWidth)
            val outerHPadPx = with(density) { 8.dp.roundToPx() }
            val outerVPadPx = with(density) { 6.dp.roundToPx() }
            val headerReservePx = with(density) {
                computeTableViewerHeaderReserveDp(
                    fontScale = density.fontScale,
                    isExpanded = uiSpacing.isExpanded,
                ).dp.roundToPx()
            }
            val hasCaption = !table.caption?.plainText?.trim()?.takeIf { it.isNotEmpty() && it != title }.isNullOrEmpty()
            val bannerReservePx = with(density) {
                computeTableViewerBannerReserveDp(
                    hasCaption = hasCaption,
                    isTruncated = table.truncatedByCap,
                    fontScale = density.fontScale,
                ).dp.roundToPx()
            }
            val pagerReservePx = with(density) { 74.dp.roundToPx() }

            val bodyWidthPx = (constraints.maxWidth - outerHPadPx * 2).coerceAtLeast(120)
            val bodyHeightPx = (constraints.maxHeight - headerReservePx - bannerReservePx - pagerReservePx - outerVPadPx * 2)
                .coerceAtLeast(120)

            val pagedLayout: TableViewerPagedLayout? = if (computeLayoutAsync) {
                produceState<TableViewerPagedLayout?>(
                    initialValue = null,
                    table,
                    bodyWidthPx,
                    pinFirstColumn,
                    formatting,
                    density.density,
                    readingFontScale,
                    userFonts,
                    measurer,
                ) {
                    value = withContext(Dispatchers.Default) {
                        TableLayoutEngine.buildViewerLayout(
                            table = table,
                            measurer = measurer,
                            formatting = formatting,
                            bodyAreaWidthPx = bodyWidthPx,
                            density = density.density,
                            scaledDensity = readingFontScale * density.density,
                            pinFirstColumn = pinFirstColumn,
                        )
                    }
                }.value
            } else {
                remember(
                    table,
                    bodyWidthPx,
                    pinFirstColumn,
                    formatting,
                    density.density,
                    readingFontScale,
                    userFonts,
                    measurer,
                ) {
                    TableLayoutEngine.buildViewerLayout(
                        table = table,
                        measurer = measurer,
                        formatting = formatting,
                        bodyAreaWidthPx = bodyWidthPx,
                        density = density.density,
                        scaledDensity = readingFontScale * density.density,
                        pinFirstColumn = pinFirstColumn,
                    )
                }
            }

            if (pagedLayout == null) {
                Column(modifier = Modifier.fillMaxSize()) {
                    TableViewerHeaderBar(
                        title = title,
                        canPinFirstColumn = false,
                        pinFirstColumn = pinFirstColumn,
                        isTonal = false,
                        isExpanded = uiSpacing.isExpanded,
                        onTogglePin = {},
                        onDismiss = onDismiss,
                    )
                    TableViewerOptionalBanners(
                        table = table,
                        title = title,
                        isTonal = false,
                    )
                }
                return@BoxWithConstraints
            }

            val totalColPages = pagedLayout.colPages.size.coerceAtLeast(1)
            val safeColPage = colPage.coerceIn(0, totalColPages - 1)
            val rowPages: List<TableViewerPageSlice>? = if (computeLayoutAsync) {
                produceState<List<TableViewerPageSlice>?>(
                    initialValue = null,
                    table,
                    pagedLayout,
                    safeColPage,
                    bodyWidthPx,
                    bodyHeightPx,
                    formatting,
                    density.density,
                    readingFontScale,
                    userFonts,
                    measurer,
                ) {
                    value = withContext(Dispatchers.Default) {
                        TableLayoutEngine.buildViewerRowPagesForColPage(
                            table = table,
                            layout = pagedLayout,
                            colPageIndex = safeColPage,
                            measurer = measurer,
                            formatting = formatting,
                            bodyAreaWidthPx = bodyWidthPx,
                            bodyAreaHeightPx = bodyHeightPx,
                            density = density.density,
                            scaledDensity = readingFontScale * density.density,
                        )
                    }
                }.value
            } else {
                remember(
                    table,
                    pagedLayout,
                    safeColPage,
                    bodyWidthPx,
                    bodyHeightPx,
                    formatting,
                    density.density,
                    readingFontScale,
                    userFonts,
                    measurer,
                ) {
                    TableLayoutEngine.buildViewerRowPagesForColPage(
                        table = table,
                        layout = pagedLayout,
                        colPageIndex = safeColPage,
                        measurer = measurer,
                        formatting = formatting,
                        bodyAreaWidthPx = bodyWidthPx,
                        bodyAreaHeightPx = bodyHeightPx,
                        density = density.density,
                        scaledDensity = readingFontScale * density.density,
                    )
                }
            }

            if (rowPages == null) {
                Column(modifier = Modifier.fillMaxSize()) {
                    TableViewerHeaderBar(
                        title = title,
                        canPinFirstColumn = pagedLayout.canPinFirstColumn,
                        pinFirstColumn = pagedLayout.effectivePinFirstColumn,
                        isTonal = false,
                        isExpanded = uiSpacing.isExpanded,
                        onTogglePin = onTogglePinFirstColumn,
                        onDismiss = onDismiss,
                    )
                    TableViewerOptionalBanners(
                        table = table,
                        title = title,
                        isTonal = false,
                    )
                }
                return@BoxWithConstraints
            }

            val totalRowPages = rowPages.size.coerceAtLeast(1)
            val safeRowPage = rowPage.coerceIn(0, totalRowPages - 1)
            val activeSlice: TableViewerPageSlice = rowPages[safeRowPage]

            LaunchedEffect(totalColPages, totalRowPages) {
                onReportPageBounds(totalColPages, totalRowPages)
            }

            Column(modifier = Modifier.fillMaxSize()) {
                TableViewerHeaderBar(
                    title = title,
                    canPinFirstColumn = pagedLayout.canPinFirstColumn,
                    pinFirstColumn = pagedLayout.effectivePinFirstColumn,
                    isTonal = false,
                    isExpanded = uiSpacing.isExpanded,
                    onTogglePin = onTogglePinFirstColumn,
                    onDismiss = onDismiss,
                )
                TableViewerOptionalBanners(
                    table = table,
                    title = title,
                    isTonal = false,
                )

                val horizSlopPx = with(density) { 10.dp.toPx() }
                val vertSlopPx = with(density) { 8.dp.toPx() }
                val sliceAccessibility = remember(activeSlice) {
                    buildString {
                        append("Table page ")
                        append("rows ${activeSlice.firstDataRowIndex + 1} to ${activeSlice.lastDataRowIndex + 1}, ")
                        append("columns ${activeSlice.visibleColumns.firstOrNull()?.plus(1) ?: 1} to ${(activeSlice.visibleColumns.lastOrNull() ?: 0) + 1}")
                    }
                }

                Box(
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxWidth()
                        .padding(horizontal = 8.dp, vertical = 6.dp)
                        .clipToBounds()
                        .eInkDirectionalSwipe(
                            onSwipeLeft = if (safeColPage + 1 < totalColPages) {
                                { onColPageChange(safeColPage + 1) }
                            } else {
                                {}
                            },
                            onSwipeRight = if (safeColPage > 0) {
                                { onColPageChange(safeColPage - 1) }
                            } else {
                                {}
                            },
                            onSwipeUp = if (safeRowPage + 1 < totalRowPages) {
                                { onRowPageChange(safeRowPage + 1) }
                            } else {
                                {}
                            },
                            onSwipeDown = if (safeRowPage > 0) {
                                { onRowPageChange(safeRowPage - 1) }
                            } else {
                                {}
                            },
                        )
                        .pointerInput(activeSlice, includeExternalLinks) {
                            detectTapGestures { tap ->
                                val hit = findTableGridCellTapHit(
                                    rows = activeSlice.rows,
                                    originX = 0f,
                                    originY = 0f,
                                    tapX = tap.x,
                                    tapY = tap.y,
                                    horizontalSlopPx = horizSlopPx,
                                    verticalSlopPx = vertSlopPx,
                                    footnoteHorizontalSlopPx = horizSlopPx * 1.4f,
                                    footnoteVerticalSlopPx = vertSlopPx * 1.4f,
                                    includeFootnotesAndBacklinks = true,
                                    includeExternalLinks = includeExternalLinks,
                                )
                                when (hit) {
                                    is PageTapHit.Footnote -> onOpenFootnote(hit.footnoteId)
                                    is PageTapHit.Backlink -> onJumpToBacklink(
                                        hit.targetBlockIndex,
                                        hit.targetCharOffset,
                                    )
                                    is PageTapHit.ExternalLink -> onOpenLink(hit.url)
                                    is PageTapHit.TableViewer, is PageTapHit.ImageViewer, null -> Unit
                                }
                            }
                        },
                ) {
                    Canvas(
                        modifier = Modifier
                            .fillMaxSize()
                            .semantics { contentDescription = sliceAccessibility },
                    ) {
                        drawTableGridRows(
                            originX = 0f,
                            originY = 0f,
                            virtualWidthPx = activeSlice.virtualWidthPx,
                            ruleWidthPx = activeSlice.ruleWidthPx,
                            rows = activeSlice.rows,
                            isTonal = false,
                            surfaceSubtleColor = colors.surfaceSubtle,
                            borderColor = colors.border,
                            dividerColor = colors.divider,
                            inkArgb = paints.inkArgb,
                            linkColorArgb = paints.accentArgb,
                            footnotePillColors = paints.footnotePillColors,
                            fallbackCellPaint = paints.tableFallbackCellPaint,
                            fallbackHeaderPaint = paints.tableFallbackHeaderPaint,
                        )
                        if (pagedLayout.effectivePinFirstColumn &&
                            safeColPage > 0 &&
                            activeSlice.visibleColumns.size >= 2 &&
                            activeSlice.columnOffsetsPx.size >= 2
                        ) {
                            val sepX = (activeSlice.columnOffsetsPx[1] - activeSlice.ruleWidthPx).toFloat()
                            val sepW = (activeSlice.ruleWidthPx * 2).toFloat()
                            val totalH = activeSlice.totalHeightPx.toFloat().coerceAtMost(size.height)
                            drawRect(
                                color = colors.border,
                                topLeft = Offset(sepX, 0f),
                                size = Size(sepW, totalH),
                            )
                        }
                    }
                }

                if (totalColPages > 1 || totalRowPages > 1) {
                    EInkDivider(thickness = 1.dp)
                }

                if (totalColPages > 1) {
                    val colLabel = formatViewerColumnLabel(
                        visibleColumns = activeSlice.visibleColumns,
                        isPinnedFirstCol = pagedLayout.effectivePinFirstColumn && safeColPage > 0,
                        colPage = safeColPage,
                        totalColPages = totalColPages,
                    )
                    TableViewerPagerBar(
                        label = colLabel,
                        prevContentDescription = "Previous columns",
                        nextContentDescription = "Next columns",
                        canGoPrev = safeColPage > 0,
                        canGoNext = safeColPage + 1 < totalColPages,
                        onPrev = { onColPageChange((safeColPage - 1).coerceAtLeast(0)) },
                        onNext = { onColPageChange((safeColPage + 1).coerceAtMost(totalColPages - 1)) },
                    )
                    if (totalRowPages > 1) {
                        EInkDivider(thickness = 1.dp)
                    }
                }

                if (totalRowPages > 1) {
                    val rowLabel = "Rows ${activeSlice.firstDataRowIndex + 1}\u2013" +
                        "${activeSlice.lastDataRowIndex + 1} \u00B7 ${safeRowPage + 1}/$totalRowPages"
                    TableViewerPagerBar(
                        label = rowLabel,
                        prevContentDescription = "Previous table rows",
                        nextContentDescription = "Next table rows",
                        canGoPrev = safeRowPage > 0,
                        canGoNext = safeRowPage + 1 < totalRowPages,
                        onPrev = { onRowPageChange((safeRowPage - 1).coerceAtLeast(0)) },
                        onNext = { onRowPageChange((safeRowPage + 1).coerceAtMost(totalRowPages - 1)) },
                    )
                }
            }
        }
    }
}

@Composable
private fun TableViewerPagerBar(
    label: String,
    prevContentDescription: String,
    nextContentDescription: String,
    canGoPrev: Boolean,
    canGoNext: Boolean,
    onPrev: () -> Unit,
    onNext: () -> Unit,
) {
    val colors = EInkTheme.colors
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .height(36.dp)
            .padding(horizontal = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween,
    ) {
        EInkIconButton(
            contentDescription = prevContentDescription,
            onClick = onPrev,
            enabled = canGoPrev,
            buttonSize = 32.dp,
            borderWidth = 1.dp,
        ) {
            ChevronGlyph(
                color = if (canGoPrev) colors.ink else colors.inkDisabled,
                directionLeft = true,
                modifier = Modifier.size(12.dp),
            )
        }
        BasicText(
            text = label,
            style = EInkTypography.caption.copy(
                color = colors.ink,
                fontSize = 12.sp,
                fontWeight = FontWeight.Medium,
                fontFeatureSettings = "tnum",
                textAlign = TextAlign.Center,
            ),
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier
                .weight(1f)
                .padding(horizontal = 8.dp),
        )
        EInkIconButton(
            contentDescription = nextContentDescription,
            onClick = onNext,
            enabled = canGoNext,
            buttonSize = 32.dp,
            borderWidth = 1.dp,
        ) {
            ChevronGlyph(
                color = if (canGoNext) colors.ink else colors.inkDisabled,
                directionLeft = false,
                modifier = Modifier.size(12.dp),
            )
        }
    }
}

internal fun formatViewerColumnLabel(
    visibleColumns: List<Int>,
    isPinnedFirstCol: Boolean,
    colPage: Int,
    totalColPages: Int,
): String {
    if (visibleColumns.isEmpty()) return "Cols \u00B7 ${colPage + 1}/$totalColPages"
    val suffix = "${colPage + 1}/$totalColPages"
    return if (isPinnedFirstCol && visibleColumns.size >= 2 && visibleColumns[0] == 0) {
        val extraStart = visibleColumns[1] + 1
        val extraEnd = visibleColumns.last() + 1
        val range = if (extraStart == extraEnd) "$extraStart" else "$extraStart\u2013$extraEnd"
        "Cols 1+$range \u00B7 $suffix"
    } else {
        val first = visibleColumns.first() + 1
        val last = visibleColumns.last() + 1
        val range = if (first == last) "$first" else "$first\u2013$last"
        "Cols $range \u00B7 $suffix"
    }
}
