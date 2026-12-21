package com.epod.reader.ui.screens

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.epod.eink.preview.KompaktPreviewMode
import com.epod.eink.ui.components.ChevronGlyph
import com.epod.eink.ui.components.CloseCrossGlyph
import com.epod.eink.ui.components.EInkDivider
import com.epod.eink.ui.components.EInkIconButton
import com.epod.eink.ui.components.KompaktPreviewContainer
import com.epod.eink.ui.components.eInkClickable
import com.epod.eink.ui.components.eInkDirectionalSwipe
import com.epod.eink.ui.font.EInkFontFamily
import com.epod.eink.ui.theme.EInkTheme
import com.epod.eink.ui.theme.EInkTypography
import com.epod.eink.ui.theme.NightModeSetting
import com.epod.reader.engine.AndroidStaticLayoutMeasurer
import com.epod.reader.engine.BlockTextStyle
import com.epod.reader.engine.DocBlock
import com.epod.reader.engine.MeasureRequest
import com.epod.reader.engine.MeasuredParagraph
import com.epod.reader.engine.ParagraphMeasurer
import com.epod.reader.engine.ReaderFormatting
import com.epod.reader.engine.RichText
import com.epod.reader.engine.TableCell
import com.epod.reader.engine.TableColumnAlign
import com.epod.reader.engine.TableLayoutEngine
import com.epod.reader.engine.TableRow
import com.epod.reader.engine.TableViewerGridModel
import com.epod.reader.engine.TableViewerPageSlice
import com.epod.reader.engine.TableViewerPagedLayout
import com.epod.reader.ui.components.PageTapHit
import com.epod.reader.ui.components.ReaderDrawPaints
import com.epod.reader.ui.components.drawTableGridRows
import com.epod.reader.ui.components.findTableGridCellTapHit
import com.epod.reader.ui.components.rememberReaderDrawPaints
import kotlin.math.roundToInt
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

internal val LocalReaderParagraphMeasurer = staticCompositionLocalOf<ParagraphMeasurer?> { null }

@Composable
internal fun ReaderTableViewerSheet(
    table: DocBlock.TableBlock,
    titleLabel: String?,
    colPage: Int,
    rowPage: Int,
    pinFirstColumn: Boolean,
    nonEInkMode: Boolean,
    formatting: ReaderFormatting,
    userFonts: List<EInkFontFamily>,
    horizontalCutoutInset: Dp,
    canOpenExternalUrls: Boolean,
    allowLinkActionSheetWithoutBrowser: Boolean,
    onColPageChange: (Int) -> Unit,
    onRowPageChange: (Int) -> Unit,
    onTogglePinFirstColumn: () -> Unit,
    onReportPageBounds: (colPages: Int, rowPages: Int) -> Unit,
    onOpenFootnote: (String) -> Unit,
    onJumpToBacklink: (Int, Int) -> Unit,
    onOpenLink: (String) -> Unit,
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier,
    topCutoutInset: Dp = 0.dp,
    bottomCutoutInset: Dp = 0.dp,
    measurerOverride: ParagraphMeasurer? = null,
    hostedInModal: Boolean = false,
    computeLayoutAsync: Boolean = hostedInModal && measurerOverride == null,
) {
    val context = LocalContext.current
    val density = LocalDensity.current
    val colors = EInkTheme.colors
    val style = EInkTheme.style

    val latestUserFonts by rememberUpdatedState(userFonts)
    val latestOnDismiss by rememberUpdatedState(onDismiss)
    val latestOnColPageChange by rememberUpdatedState(onColPageChange)
    val latestOnRowPageChange by rememberUpdatedState(onRowPageChange)
    val latestOnTogglePin by rememberUpdatedState(onTogglePinFirstColumn)
    val latestOnReportBounds by rememberUpdatedState(onReportPageBounds)
    val latestOnOpenFootnote by rememberUpdatedState(onOpenFootnote)
    val latestOnJumpToBacklink by rememberUpdatedState(onJumpToBacklink)
    val latestOnOpenLink by rememberUpdatedState(onOpenLink)
    val latestIncludeExternal by rememberUpdatedState(
        canOpenExternalUrls || allowLinkActionSheetWithoutBrowser,
    )

    if (!hostedInModal) {
        BackHandler(enabled = true) {
            latestOnDismiss()
        }
    }

    val sharedMeasurer = LocalReaderParagraphMeasurer.current
    val measurer = remember<ParagraphMeasurer>(measurerOverride, sharedMeasurer, context) {
        measurerOverride ?: sharedMeasurer ?: AndroidStaticLayoutMeasurer(
            context = context,
            userFontsProvider = { latestUserFonts },
        )
    }
    val paints = rememberReaderDrawPaints(
        inkArgb = colors.ink.toArgb(),
        secondaryInkArgb = colors.inkSecondary.toArgb(),
        accentArgb = colors.accent.toArgb(),
        formatting = formatting,
    )

    val resolvedTitle = remember(titleLabel, table) {
        titleLabel?.trim()?.takeIf { it.isNotEmpty() }
            ?: table.caption?.plainText?.trim()?.takeIf { it.isNotEmpty() }
            ?: "Table"
    }

    Box(
        modifier = modifier
            .fillMaxSize()
            .background(colors.background)
            .pointerInput(Unit) {
                detectTapGestures { /* Consume background taps cleanly. */ }
            }
            .pointerInput(Unit) {
                detectDragGestures { change, _ -> change.consume() }
            }
            .padding(
                start = horizontalCutoutInset,
                end = horizontalCutoutInset,
                top = topCutoutInset,
                bottom = bottomCutoutInset,
            ),
    ) {
        if (!nonEInkMode || !style.isTonal) {
            EInkTableViewerBody(
                table = table,
                title = resolvedTitle,
                colPage = colPage,
                rowPage = rowPage,
                pinFirstColumn = pinFirstColumn,
                formatting = formatting,
                userFonts = userFonts,
                measurer = measurer,
                paints = paints,
                includeExternalLinks = latestIncludeExternal,
                computeLayoutAsync = computeLayoutAsync,
                onColPageChange = latestOnColPageChange,
                onRowPageChange = latestOnRowPageChange,
                onTogglePinFirstColumn = latestOnTogglePin,
                onReportPageBounds = latestOnReportBounds,
                onOpenFootnote = latestOnOpenFootnote,
                onJumpToBacklink = latestOnJumpToBacklink,
                onOpenLink = latestOnOpenLink,
                onDismiss = latestOnDismiss,
            )
        } else {
            NonEInkTableViewerBody(
                table = table,
                title = resolvedTitle,
                pinFirstColumn = pinFirstColumn,
                formatting = formatting,
                userFonts = userFonts,
                measurer = measurer,
                paints = paints,
                includeExternalLinks = latestIncludeExternal,
                computeLayoutAsync = computeLayoutAsync,
                onTogglePinFirstColumn = latestOnTogglePin,
                onReportPageBounds = latestOnReportBounds,
                onOpenFootnote = latestOnOpenFootnote,
                onJumpToBacklink = latestOnJumpToBacklink,
                onOpenLink = latestOnOpenLink,
                onDismiss = latestOnDismiss,
            )
        }
    }
}

@Composable
private fun TableViewerHeaderBar(
    title: String,
    canPinFirstColumn: Boolean,
    pinFirstColumn: Boolean,
    isTonal: Boolean,
    onTogglePin: () -> Unit,
    onDismiss: () -> Unit,
) {
    val colors = EInkTheme.colors
    val headerBg = if (isTonal) colors.surfaceSubtle else colors.background
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .background(headerBg)
            .padding(horizontal = 8.dp, vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        BasicText(
            text = title,
            style = EInkTypography.body.copy(
                color = colors.ink,
                fontSize = 14.sp,
                fontWeight = FontWeight.SemiBold,
            ),
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier
                .weight(1f)
                .padding(end = 6.dp),
        )

        if (canPinFirstColumn) {
            val pinShape = if (isTonal) RoundedCornerShape(6.dp) else RoundedCornerShape(0.dp)
            val pinBg = when {
                pinFirstColumn && isTonal -> colors.accent
                pinFirstColumn -> colors.ink
                else -> colors.background
            }
            val pinText = when {
                pinFirstColumn && isTonal -> colors.onAccent
                pinFirstColumn -> colors.background
                else -> colors.ink
            }
            val pinBorder = when {
                pinFirstColumn && isTonal -> colors.accent
                else -> colors.border
            }
            Box(
                modifier = Modifier
                    .defaultMinSize(minWidth = 48.dp, minHeight = 36.dp)
                    .clip(pinShape)
                    .background(pinBg)
                    .border(1.dp, pinBorder, pinShape)
                    .eInkClickable(
                        contentDescription = if (pinFirstColumn) "Unpin column 1" else "Pin column 1",
                        onClick = onTogglePin,
                    )
                    .padding(horizontal = 7.dp, vertical = 5.dp),
                contentAlignment = Alignment.Center,
            ) {
                BasicText(
                    text = if (pinFirstColumn) "Pinned" else "Pin 1",
                    style = EInkTypography.caption.copy(
                        color = pinText,
                        fontSize = 11.sp,
                        fontWeight = FontWeight.SemiBold,
                        fontFeatureSettings = "tnum",
                    ),
                    maxLines = 1,
                )
            }
            Spacer(modifier = Modifier.width(6.dp))
        }

        EInkIconButton(
            contentDescription = "Close table viewer",
            onClick = onDismiss,
            buttonSize = 36.dp,
            borderWidth = 1.dp,
            shape = if (isTonal) RoundedCornerShape(6.dp) else RoundedCornerShape(0.dp),
        ) {
            CloseCrossGlyph(
                color = colors.ink,
                strokeWidth = null,
                insetFraction = 0.20f,
                modifier = Modifier.size(13.dp),
            )
        }
    }
    EInkDivider(thickness = 1.dp)
}

@Composable
private fun TableViewerOptionalBanners(
    table: DocBlock.TableBlock,
    title: String,
    isTonal: Boolean,
) {
    val colors = EInkTheme.colors
    val capText = table.caption?.plainText?.trim()?.takeIf { it.isNotEmpty() && it != title }
    if (capText != null) {
        BasicText(
            text = capText,
            style = EInkTypography.caption.copy(
                color = colors.inkSecondary,
                fontSize = 12.sp,
            ),
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier
                .fillMaxWidth()
                .background(if (isTonal) colors.surface else colors.background)
                .padding(horizontal = 10.dp, vertical = 4.dp),
        )
        EInkDivider(thickness = 1.dp)
    }
    if (table.truncatedByCap) {
        BasicText(
            text = "Showing first ${table.rows.size} rows \u00B7 Table truncated",
            style = EInkTypography.caption.copy(
                color = colors.inkSecondary,
                fontSize = 11.sp,
                fontFeatureSettings = "tnum",
            ),
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 10.dp, vertical = 3.dp),
        )
        EInkDivider(thickness = 1.dp)
    }
}

internal fun computeTableViewerHeaderReserveDp(
    fontScale: Float = 1f,
): Float {
    val safeScale = (fontScale.takeIf { it.isFinite() } ?: 1f).coerceAtLeast(1f)
    val extraScale = (safeScale - 1f).coerceAtLeast(0f)
    return 52f + 24f * extraScale
}

internal fun computeTableViewerBannerReserveDp(
    hasCaption: Boolean,
    isTruncated: Boolean,
    fontScale: Float = 1f,
): Float {
    val safeScale = (fontScale.takeIf { it.isFinite() } ?: 1f).coerceAtLeast(1f)
    val extraScale = (safeScale - 1f).coerceAtLeast(0f)
    var reserve = 0f
    if (hasCaption) reserve += 34f + 44f * extraScale
    if (isTruncated) reserve += 24f + 18f * extraScale
    return reserve
}

@Composable
private fun EInkTableViewerBody(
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
            val outerHPadPx = with(density) { 8.dp.roundToPx() }
            val outerVPadPx = with(density) { 6.dp.roundToPx() }
            val headerReservePx = with(density) {
                computeTableViewerHeaderReserveDp(fontScale = density.fontScale).dp.roundToPx()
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
                                    is PageTapHit.TableViewer, null -> Unit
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

@Composable
private fun NonEInkTableViewerBody(
    table: DocBlock.TableBlock,
    title: String,
    pinFirstColumn: Boolean,
    formatting: ReaderFormatting,
    userFonts: List<EInkFontFamily>,
    measurer: ParagraphMeasurer,
    paints: ReaderDrawPaints,
    includeExternalLinks: Boolean,
    computeLayoutAsync: Boolean,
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
    val horizState = rememberScrollState()
    val vertState = rememberScrollState()

    LaunchedEffect(table) {
        onReportPageBounds(1, 1)
    }

    BoxWithConstraints(modifier = Modifier.fillMaxSize()) {
        val outerHPadPx = with(density) { 8.dp.roundToPx() }
        val viewportWidthPx = (constraints.maxWidth - outerHPadPx * 2).coerceAtLeast(120)

        val gridModel: TableViewerGridModel? = if (computeLayoutAsync) {
            produceState<TableViewerGridModel?>(
                initialValue = null,
                table,
                viewportWidthPx,
                formatting,
                density.density,
                readingFontScale,
                userFonts,
                measurer,
            ) {
                value = withContext(Dispatchers.Default) {
                    TableLayoutEngine.buildViewerGrid(
                        table = table,
                        measurer = measurer,
                        formatting = formatting,
                        viewportWidthPx = viewportWidthPx,
                        density = density.density,
                        scaledDensity = readingFontScale * density.density,
                    )
                }
            }.value
        } else {
            remember(
                table,
                viewportWidthPx,
                formatting,
                density.density,
                readingFontScale,
                userFonts,
                measurer,
            ) {
                TableLayoutEngine.buildViewerGrid(
                    table = table,
                    measurer = measurer,
                    formatting = formatting,
                    viewportWidthPx = viewportWidthPx,
                    density = density.density,
                    scaledDensity = readingFontScale * density.density,
                )
            }
        }

        if (gridModel == null) {
            Column(modifier = Modifier.fillMaxSize()) {
                TableViewerHeaderBar(
                    title = title,
                    canPinFirstColumn = false,
                    pinFirstColumn = pinFirstColumn,
                    isTonal = true,
                    onTogglePin = {},
                    onDismiss = onDismiss,
                )
                TableViewerOptionalBanners(
                    table = table,
                    title = title,
                    isTonal = true,
                )
            }
            return@BoxWithConstraints
        }

        val effectivePin = pinFirstColumn && gridModel.canPinFirstColumn && gridModel.columnWidthsPx.size >= 2
        val horizSlopPx = with(density) { 10.dp.toPx() }
        val vertSlopPx = with(density) { 8.dp.toPx() }

        fun dispatchGridTap(
            rows: List<com.epod.reader.engine.RenderedTableRow>,
            gridTapX: Float,
            gridTapY: Float,
        ) {
            val hit = findTableGridCellTapHit(
                rows = rows,
                originX = 0f,
                originY = 0f,
                tapX = gridTapX,
                tapY = gridTapY,
                horizontalSlopPx = horizSlopPx,
                verticalSlopPx = vertSlopPx,
                footnoteHorizontalSlopPx = horizSlopPx * 1.4f,
                footnoteVerticalSlopPx = vertSlopPx * 1.4f,
                includeFootnotesAndBacklinks = true,
                includeExternalLinks = includeExternalLinks,
            )
            when (hit) {
                is PageTapHit.Footnote -> onOpenFootnote(hit.footnoteId)
                is PageTapHit.Backlink -> onJumpToBacklink(hit.targetBlockIndex, hit.targetCharOffset)
                is PageTapHit.ExternalLink -> onOpenLink(hit.url)
                is PageTapHit.TableViewer, null -> Unit
            }
        }

        Column(modifier = Modifier.fillMaxSize()) {
            TableViewerHeaderBar(
                title = title,
                canPinFirstColumn = gridModel.canPinFirstColumn,
                pinFirstColumn = effectivePin,
                isTonal = true,
                onTogglePin = onTogglePinFirstColumn,
                onDismiss = onDismiss,
            )
            TableViewerOptionalBanners(
                table = table,
                title = title,
                isTonal = true,
            )

            Column(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth()
                    .padding(horizontal = 8.dp, vertical = 6.dp),
            ) {
                val pinnedWidthPx = if (effectivePin) {
                    (gridModel.ruleWidthPx * 2 + gridModel.columnWidthsPx[0]).coerceAtLeast(1)
                } else {
                    0
                }
                val rightVirtualWidthPx = (gridModel.virtualWidthPx - pinnedWidthPx).coerceAtLeast(1)
                val hasStickyHeader = gridModel.headerRows.isNotEmpty() && gridModel.headerHeightPx > 0

                if (hasStickyHeader) {
                    val hdrHeightDp = with(density) { gridModel.headerHeightPx.toDp() }
                    if (effectivePin) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(hdrHeightDp),
                        ) {
                            Canvas(
                                modifier = Modifier
                                    .width(with(density) { pinnedWidthPx.toDp() })
                                    .height(hdrHeightDp)
                                    .clipToBounds()
                                    .pointerInput(gridModel, includeExternalLinks) {
                                        detectTapGestures { tap ->
                                            dispatchGridTap(gridModel.headerRows, tap.x, tap.y)
                                        }
                                    },
                            ) {
                                drawTableGridRows(
                                    originX = 0f,
                                    originY = 0f,
                                    virtualWidthPx = gridModel.virtualWidthPx,
                                    ruleWidthPx = gridModel.ruleWidthPx,
                                    rows = gridModel.headerRows,
                                    isTonal = true,
                                    surfaceSubtleColor = colors.surfaceSubtle,
                                    borderColor = colors.border,
                                    dividerColor = colors.divider,
                                    inkArgb = paints.inkArgb,
                                    linkColorArgb = paints.accentArgb,
                                    footnotePillColors = paints.footnotePillColors,
                                    fallbackCellPaint = paints.tableFallbackCellPaint,
                                    fallbackHeaderPaint = paints.tableFallbackHeaderPaint,
                                    visibleLeftPx = 0f,
                                    visibleRightPx = pinnedWidthPx.toFloat(),
                                )
                                drawRect(
                                    color = colors.border,
                                    topLeft = Offset((pinnedWidthPx - gridModel.ruleWidthPx).toFloat(), 0f),
                                    size = Size(gridModel.ruleWidthPx.toFloat(), size.height),
                                )
                            }
                            Box(
                                modifier = Modifier
                                    .weight(1f)
                                    .height(hdrHeightDp)
                                    .clipToBounds()
                                    .pointerInput(gridModel, pinnedWidthPx, includeExternalLinks) {
                                        detectTapGestures { tap ->
                                            val gridX = pinnedWidthPx + horizState.value + tap.x
                                            dispatchGridTap(gridModel.headerRows, gridX, tap.y)
                                        }
                                    },
                            ) {
                                val rightViewportW = (viewportWidthPx - pinnedWidthPx).coerceAtLeast(1)
                                Box(
                                    modifier = Modifier
                                        .fillMaxSize()
                                        .horizontalScroll(horizState),
                                ) {
                                    Canvas(
                                        modifier = Modifier
                                            .width(with(density) { rightVirtualWidthPx.coerceAtLeast(rightViewportW).toDp() })
                                            .height(hdrHeightDp),
                                    ) {
                                        val visLeft = (pinnedWidthPx + horizState.value).toFloat()
                                        val visRight = visLeft + rightViewportW
                                        drawTableGridRows(
                                            originX = -pinnedWidthPx.toFloat(),
                                            originY = 0f,
                                            virtualWidthPx = gridModel.virtualWidthPx,
                                            ruleWidthPx = gridModel.ruleWidthPx,
                                            rows = gridModel.headerRows,
                                            isTonal = true,
                                            surfaceSubtleColor = colors.surfaceSubtle,
                                            borderColor = colors.border,
                                            dividerColor = colors.divider,
                                            inkArgb = paints.inkArgb,
                                            linkColorArgb = paints.accentArgb,
                                            footnotePillColors = paints.footnotePillColors,
                                            fallbackCellPaint = paints.tableFallbackCellPaint,
                                            fallbackHeaderPaint = paints.tableFallbackHeaderPaint,
                                            visibleLeftPx = visLeft,
                                            visibleRightPx = visRight,
                                        )
                                    }
                                }
                            }
                        }
                    } else {
                        Box(
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(hdrHeightDp)
                                .clipToBounds()
                                .pointerInput(gridModel, includeExternalLinks) {
                                    detectTapGestures { tap ->
                                        dispatchGridTap(gridModel.headerRows, horizState.value + tap.x, tap.y)
                                    }
                                },
                        ) {
                            Box(
                                modifier = Modifier
                                    .fillMaxSize()
                                    .horizontalScroll(horizState),
                            ) {
                                Canvas(
                                    modifier = Modifier
                                        .width(with(density) { gridModel.virtualWidthPx.coerceAtLeast(viewportWidthPx).toDp() })
                                        .height(hdrHeightDp),
                                ) {
                                    val visLeft = horizState.value.toFloat()
                                    val visRight = visLeft + viewportWidthPx
                                    drawTableGridRows(
                                        originX = 0f,
                                        originY = 0f,
                                        virtualWidthPx = gridModel.virtualWidthPx,
                                        ruleWidthPx = gridModel.ruleWidthPx,
                                        rows = gridModel.headerRows,
                                        isTonal = true,
                                        surfaceSubtleColor = colors.surfaceSubtle,
                                        borderColor = colors.border,
                                        dividerColor = colors.divider,
                                        inkArgb = paints.inkArgb,
                                        linkColorArgb = paints.accentArgb,
                                        footnotePillColors = paints.footnotePillColors,
                                        fallbackCellPaint = paints.tableFallbackCellPaint,
                                        fallbackHeaderPaint = paints.tableFallbackHeaderPaint,
                                        visibleLeftPx = visLeft,
                                        visibleRightPx = visRight,
                                    )
                                }
                            }
                        }
                    }
                }

                if (gridModel.bodyRows.isNotEmpty() && gridModel.bodyHeightPx > 0) {
                    val bodyHeightDp = with(density) { gridModel.bodyHeightPx.toDp() }
                    Box(
                        modifier = Modifier
                            .weight(1f)
                            .fillMaxWidth()
                            .verticalScroll(vertState),
                    ) {
                        if (effectivePin) {
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .height(bodyHeightDp),
                            ) {
                                Canvas(
                                    modifier = Modifier
                                        .width(with(density) { pinnedWidthPx.toDp() })
                                        .height(bodyHeightDp)
                                        .clipToBounds()
                                        .pointerInput(gridModel, includeExternalLinks) {
                                            detectTapGestures { tap ->
                                                dispatchGridTap(gridModel.bodyRows, tap.x, tap.y)
                                            }
                                        },
                                ) {
                                    drawTableGridRows(
                                        originX = 0f,
                                        originY = 0f,
                                        virtualWidthPx = gridModel.virtualWidthPx,
                                        ruleWidthPx = gridModel.ruleWidthPx,
                                        rows = gridModel.bodyRows,
                                        isTonal = true,
                                        surfaceSubtleColor = colors.surfaceSubtle,
                                        borderColor = colors.border,
                                        dividerColor = colors.divider,
                                        inkArgb = paints.inkArgb,
                                        linkColorArgb = paints.accentArgb,
                                        footnotePillColors = paints.footnotePillColors,
                                        fallbackCellPaint = paints.tableFallbackCellPaint,
                                        fallbackHeaderPaint = paints.tableFallbackHeaderPaint,
                                        skipTopRule = hasStickyHeader,
                                        visibleLeftPx = 0f,
                                        visibleRightPx = pinnedWidthPx.toFloat(),
                                    )
                                    drawRect(
                                        color = colors.border,
                                        topLeft = Offset((pinnedWidthPx - gridModel.ruleWidthPx).toFloat(), 0f),
                                        size = Size(gridModel.ruleWidthPx.toFloat(), size.height),
                                    )
                                }
                                val rightViewportW = (viewportWidthPx - pinnedWidthPx).coerceAtLeast(1)
                                Box(
                                    modifier = Modifier
                                        .weight(1f)
                                        .height(bodyHeightDp)
                                        .clipToBounds()
                                        .pointerInput(gridModel, pinnedWidthPx, includeExternalLinks) {
                                            detectTapGestures { tap ->
                                                val gridX = pinnedWidthPx + horizState.value + tap.x
                                                dispatchGridTap(gridModel.bodyRows, gridX, tap.y)
                                            }
                                        },
                                ) {
                                    Box(
                                        modifier = Modifier
                                            .fillMaxSize()
                                            .horizontalScroll(horizState),
                                    ) {
                                        Canvas(
                                            modifier = Modifier
                                                .width(with(density) { rightVirtualWidthPx.coerceAtLeast(rightViewportW).toDp() })
                                                .height(bodyHeightDp),
                                        ) {
                                            val visLeft = (pinnedWidthPx + horizState.value).toFloat()
                                            val visRight = visLeft + rightViewportW
                                            drawTableGridRows(
                                                originX = -pinnedWidthPx.toFloat(),
                                                originY = 0f,
                                                virtualWidthPx = gridModel.virtualWidthPx,
                                                ruleWidthPx = gridModel.ruleWidthPx,
                                                rows = gridModel.bodyRows,
                                                isTonal = true,
                                                surfaceSubtleColor = colors.surfaceSubtle,
                                                borderColor = colors.border,
                                                dividerColor = colors.divider,
                                                inkArgb = paints.inkArgb,
                                                linkColorArgb = paints.accentArgb,
                                                footnotePillColors = paints.footnotePillColors,
                                                fallbackCellPaint = paints.tableFallbackCellPaint,
                                                fallbackHeaderPaint = paints.tableFallbackHeaderPaint,
                                                skipTopRule = hasStickyHeader,
                                                visibleLeftPx = visLeft,
                                                visibleRightPx = visRight,
                                            )
                                        }
                                    }
                                }
                            }
                        } else {
                            Box(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .height(bodyHeightDp)
                                    .clipToBounds()
                                    .pointerInput(gridModel, includeExternalLinks) {
                                        detectTapGestures { tap ->
                                            dispatchGridTap(gridModel.bodyRows, horizState.value + tap.x, tap.y)
                                        }
                                    },
                            ) {
                                Box(
                                    modifier = Modifier
                                        .fillMaxSize()
                                        .horizontalScroll(horizState),
                                ) {
                                    Canvas(
                                        modifier = Modifier
                                            .width(with(density) { gridModel.virtualWidthPx.coerceAtLeast(viewportWidthPx).toDp() })
                                            .height(bodyHeightDp),
                                    ) {
                                        val visLeft = horizState.value.toFloat()
                                        val visRight = visLeft + viewportWidthPx
                                        drawTableGridRows(
                                            originX = 0f,
                                            originY = 0f,
                                            virtualWidthPx = gridModel.virtualWidthPx,
                                            ruleWidthPx = gridModel.ruleWidthPx,
                                            rows = gridModel.bodyRows,
                                            isTonal = true,
                                            surfaceSubtleColor = colors.surfaceSubtle,
                                            borderColor = colors.border,
                                            dividerColor = colors.divider,
                                            inkArgb = paints.inkArgb,
                                            linkColorArgb = paints.accentArgb,
                                            footnotePillColors = paints.footnotePillColors,
                                            fallbackCellPaint = paints.tableFallbackCellPaint,
                                            fallbackHeaderPaint = paints.tableFallbackHeaderPaint,
                                            skipTopRule = hasStickyHeader,
                                            visibleLeftPx = visLeft,
                                            visibleRightPx = visRight,
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
            }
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

private class PreviewViewerMeasuredParagraph(
    private val textLength: Int,
    private val lineCountValue: Int = 1,
    private val lineHeightPx: Int = 18,
) : MeasuredParagraph {
    override val lineCount: Int = lineCountValue.coerceAtLeast(1)
    override val totalHeightPx: Int = lineCount * lineHeightPx
    override val lastLineTrailingExtraPx: Int = 0
    override val renderHandle: Any? = null

    override fun getLineTop(line: Int): Int = line * lineHeightPx
    override fun getLineBottom(line: Int): Int = (line + 1) * lineHeightPx
    override fun getLineCharStart(line: Int): Int = 0
    override fun getLineCharEnd(line: Int): Int = textLength
}

private class PreviewViewerMeasurer(
    density: Float,
) : ParagraphMeasurer {
    private val charW = (6.2f * density).coerceAtLeast(4f)
    private val lineH = (15f * density).roundToInt().coerceAtLeast(14)

    override fun measure(request: MeasureRequest): MeasuredParagraph {
        val avail = request.maxWidthPx.coerceAtLeast(16)
        val cpl = (avail / charW).toInt().coerceAtLeast(4)
        val lines = request.text.plainText.split('\n').sumOf { part ->
            ((part.length.coerceAtLeast(1) + cpl - 1) / cpl).coerceAtLeast(1)
        }
        return PreviewViewerMeasuredParagraph(request.text.plainText.length, lines.coerceAtLeast(1), lineH)
    }

    override fun measureIntrinsicWidthPx(text: RichText, style: BlockTextStyle): Int =
        (text.plainText.length * charW).roundToInt().coerceAtLeast(8)
}

private fun buildPreviewWideTable(): DocBlock.TableBlock = DocBlock.TableBlock(
    caption = RichText.plain("E-Ink Benchmark Matrix"),
    columnCount = 6,
    columnAlignments = listOf(
        TableColumnAlign.START,
        TableColumnAlign.END,
        TableColumnAlign.END,
        TableColumnAlign.END,
        TableColumnAlign.END,
        TableColumnAlign.END,
    ),
    hasExplicitHeader = true,
    rows = listOf(
        TableRow(
            isHeaderRow = true,
            cells = listOf("Model", "PPI", "Width", "Height", "RAM", "Mass").map {
                TableCell(RichText.plain(it), isHeader = true)
            },
        ),
        TableRow(
            cells = listOf("Kompakt", "240", "480", "800", "3 GB", "156 g").map { TableCell(RichText.plain(it)) },
        ),
        TableRow(
            cells = listOf("Palma 2", "300", "824", "1648", "6 GB", "170 g").map { TableCell(RichText.plain(it)) },
        ),
        TableRow(
            cells = listOf("Go Color 7", "300", "1264", "1680", "4 GB", "195 g").map { TableCell(RichText.plain(it)) },
        ),
    ),
)

@Preview(name = "Table Viewer · Mudita Kompakt Day E-Ink", widthDp = 320, heightDp = 533, showBackground = true)
@Composable
internal fun ReaderTableViewerDayEInkPreview() {
    EInkTheme(nightModeSetting = NightModeSetting.OFF) {
        KompaktPreviewContainer(
            mode = KompaktPreviewMode.FIT_SCREEN,
            onExitPreview = {},
            modifier = Modifier
                .fillMaxSize()
                .background(EInkTheme.colors.background),
        ) {
            val density = LocalDensity.current
            ReaderTableViewerSheet(
                table = buildPreviewWideTable(),
                titleLabel = "E-Ink Benchmark Matrix",
                colPage = 0,
                rowPage = 0,
                pinFirstColumn = true,
                nonEInkMode = false,
                formatting = ReaderFormatting(),
                userFonts = emptyList(),
                horizontalCutoutInset = 0.dp,
                canOpenExternalUrls = true,
                allowLinkActionSheetWithoutBrowser = true,
                onColPageChange = {},
                onRowPageChange = {},
                onTogglePinFirstColumn = {},
                onReportPageBounds = { _, _ -> },
                onOpenFootnote = {},
                onJumpToBacklink = { _, _ -> },
                onOpenLink = {},
                onDismiss = {},
                measurerOverride = PreviewViewerMeasurer(density.density),
            )
        }
    }
}

@Preview(name = "Table Viewer · Non-E-Ink Dark", widthDp = 320, heightDp = 533, showBackground = true)
@Composable
internal fun ReaderTableViewerNonEInkDarkPreview() {
    EInkTheme(nightModeSetting = NightModeSetting.ON, nonEInkMode = true) {
        KompaktPreviewContainer(
            mode = KompaktPreviewMode.FIT_SCREEN,
            onExitPreview = {},
            modifier = Modifier
                .fillMaxSize()
                .background(EInkTheme.colors.background),
        ) {
            val density = LocalDensity.current
            ReaderTableViewerSheet(
                table = buildPreviewWideTable(),
                titleLabel = "E-Ink Benchmark Matrix",
                colPage = 0,
                rowPage = 0,
                pinFirstColumn = true,
                nonEInkMode = true,
                formatting = ReaderFormatting(),
                userFonts = emptyList(),
                horizontalCutoutInset = 0.dp,
                canOpenExternalUrls = true,
                allowLinkActionSheetWithoutBrowser = true,
                onColPageChange = {},
                onRowPageChange = {},
                onTogglePinFirstColumn = {},
                onReportPageBounds = { _, _ -> },
                onOpenFootnote = {},
                onJumpToBacklink = { _, _ -> },
                onOpenLink = {},
                onDismiss = {},
                measurerOverride = PreviewViewerMeasurer(density.density),
            )
        }
    }
}
