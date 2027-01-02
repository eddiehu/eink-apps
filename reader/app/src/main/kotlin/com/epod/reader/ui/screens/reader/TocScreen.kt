package com.epod.reader.ui.screens

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.RectangleShape
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.epod.reader.engine.model.ParsedDocument
import com.epod.reader.engine.model.TocEntry
import com.epod.eink.ui.components.EInkBackButton
import com.epod.eink.ui.components.EInkButton
import com.epod.eink.ui.components.EInkDivider
import com.epod.eink.ui.components.EInkPagedContainer
import com.epod.eink.ui.components.EInkSheetHandle
import com.epod.eink.ui.components.EInkTopBar
import com.epod.eink.ui.components.LocalKompaktViewportSpec
import com.epod.eink.ui.components.eInkClickable
import com.epod.eink.ui.components.paginateItemsByHeight
import com.epod.eink.ui.components.rememberEInkSelectionRowColors
import com.epod.eink.ui.components.rememberResponsiveScreenPadding
import com.epod.eink.ui.theme.EInkTheme
import com.epod.eink.ui.theme.EInkTypography

@Composable
fun TocScreen(
    toc: List<TocEntry>,
    parsedDocument: ParsedDocument?,
    currentCharOffset: Int,
    tocPage: Int,
    tocTotalPages: Int,
    onBack: () -> Unit,
    onTocPageChange: (Int) -> Unit,
    onTocTotalPagesChange: (Int) -> Unit,
    onSelectEntry: (TocEntry) -> Unit,
    modifier: Modifier = Modifier,
    appliedHorizontalCutoutDp: Dp = 0.dp,
    nonEInkMode: Boolean = EInkTheme.style.isTonal,
    hostedInSheet: Boolean = false,
) {
    val colors = EInkTheme.colors
    val style = EInkTheme.style
    val density = LocalDensity.current
    val isKompaktPreview = LocalKompaktViewportSpec.current?.isActive == true
    val textMeasurer = rememberTextMeasurer(cacheSize = 256)

    val activeTocIndex = remember(toc, parsedDocument, currentCharOffset) {
        resolveActiveTocIndex(toc, parsedDocument, currentCharOffset)
    }

    val rootModifier = if (hostedInSheet) {
        modifier
            .widthIn(max = 680.dp)
            .fillMaxWidth()
            .fillMaxHeight(0.86f)
    } else {
        modifier
            .fillMaxSize()
            .background(colors.background)
    }

    BoxWithConstraints(
        modifier = rootModifier,
    ) {
        val screenPadding = rememberResponsiveScreenPadding(
            viewportWidthDp = maxWidth,
            appliedHorizontalCutoutDp = appliedHorizontalCutoutDp,
            baseRowPaddingDp = 14.dp,
        )
        val topBarHorizPadDp = screenPadding.topBarHorizontalDp
        val tocRowHorizPadDp = screenPadding.rowHorizontalDp

        val columnModifier = if (hostedInSheet) {
            val sheetShape = if (style.isTonal) {
                RoundedCornerShape(topStart = 16.dp, topEnd = 16.dp)
            } else {
                RectangleShape
            }
            val sheetBg = if (style.isTonal) colors.surfaceElevated else colors.background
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
            Modifier
                .fillMaxSize()
                .then(sheetShadowModifier)
                .background(sheetBg, sheetShape)
                .then(if (!isKompaktPreview) Modifier.navigationBarsPadding() else Modifier)
        } else {
            Modifier.fillMaxSize()
        }

        Column(
            modifier = columnModifier,
        ) {
        if (hostedInSheet) {
            if (style.isTonal) {
                EInkSheetHandle()
            } else {
                EInkDivider(thickness = style.barDividerWidth)
            }
        }
        val isTonalSheet = hostedInSheet && style.isTonal
        EInkTopBar(
            horizontalPadding = topBarHorizPadDp,
            backgroundColor = if (isTonalSheet) Color.Transparent else null,
            showElevationShadow = !isTonalSheet,
            leftContent = {
                EInkBackButton(
                    label = formatTocHeaderTitle(toc.size),
                    onClick = onBack,
                    textStyle = EInkTypography.headerTitle.copy(
                        fontFeatureSettings = "tnum",
                    ),
                )
            },
            rightContent = {
                if (!nonEInkMode && toc.isNotEmpty() && tocTotalPages > 1) {
                    val safePage = tocPage.coerceIn(0, tocTotalPages - 1)
                    EInkButton(
                        text = "${safePage + 1} / $tocTotalPages",
                        onClick = { if (tocPage > 0) onTocPageChange(0) },
                        minHeight = 32.dp,
                        contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp),
                        textStyle = EInkTypography.caption.copy(
                            fontWeight = FontWeight.Bold,
                            fontFeatureSettings = "tnum",
                        ),
                    )
                }
            },
        )

        Box(
            modifier = Modifier
                .weight(1f)
                .fillMaxWidth(),
            contentAlignment = Alignment.TopCenter,
        ) {
            if (toc.isEmpty()) {
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .padding(24.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    BasicText(
                        text = "No table of contents available.",
                        style = EInkTypography.body.copy(
                            color = colors.inkSecondary,
                            textAlign = TextAlign.Center,
                        ),
                    )
                }
            } else if (nonEInkMode) {
                val listState = rememberLazyListState(
                    initialFirstVisibleItemIndex = activeTocIndex.coerceAtLeast(0),
                )
                LaunchedEffect(toc, activeTocIndex) {
                    if (activeTocIndex in toc.indices) {
                        val isVisible = listState.layoutInfo.visibleItemsInfo.any { it.index == activeTocIndex }
                        if (!isVisible) {
                            listState.scrollToItem(activeTocIndex)
                        }
                    }
                }
                LazyColumn(
                    state = listState,
                    modifier = Modifier.fillMaxSize(),
                ) {
                    itemsIndexed(
                        items = toc,
                        key = { idx, entry -> "${idx}_${entry.blockIndex}_${entry.charOffset}_${entry.title}" },
                    ) { index, entry ->
                        Column(modifier = Modifier.fillMaxWidth()) {
                            TocEntryRow(
                                entry = entry,
                                index = index,
                                isActive = index == activeTocIndex,
                                horizontalPadding = tocRowHorizPadDp,
                                onClick = { onSelectEntry(entry) },
                            )
                            EInkDivider(thickness = 1.dp)
                        }
                    }
                }
            } else {
                val rowTitleStyle = EInkTypography.rowTitle
                val heightCache = remember(toc, density.density, density.fontScale, rowTitleStyle, tocRowHorizPadDp) {
                    HashMap<Int, IntArray>()
                }
                EInkPagedContainer(
                    currentPage = tocPage,
                    onPageChange = onTocPageChange,
                    contentKey = Triple(toc, rowTitleStyle, tocRowHorizPadDp),
                    showPagerBar = false,
                    onTotalPagesChanged = onTocTotalPagesChange,
                    paginate = { availableWidth, availableHeight ->
                        val widthPx = with(density) { availableWidth.roundToPx() }
                        val heightPx = with(density) { availableHeight.roundToPx() }
                        val innerRowWidthPx = with(density) {
                            (availableWidth - tocRowHorizPadDp * 2).coerceAtMost(680.dp).roundToPx()
                        }
                        val verticalPadPx = with(density) { 2 * 10.dp.roundToPx() }
                        val minRowHeightPx = with(density) { 46.dp.roundToPx() }
                        val dividerPx = with(density) { 1.dp.roundToPx().coerceAtLeast(1) }
                        val minTextWidthPx = with(density) { 80.dp.roundToPx() }
                        val cachedHeights = synchronized(heightCache) {
                            heightCache.getOrPut(widthPx) { IntArray(toc.size) { -1 } }
                        }

                        paginateItemsByHeight(
                            items = toc.withIndex().toList(),
                            availableHeightPx = heightPx,
                        ) { indexed ->
                            val idx = indexed.index
                            val existing = cachedHeights[idx]
                            if (existing > 0) return@paginateItemsByHeight existing
                            val entry = indexed.value
                            val indentPx = with(density) { (entry.depth.coerceIn(0, 3) * 12).dp.roundToPx() }
                            val textWidthPx = (innerRowWidthPx - indentPx).coerceAtLeast(minTextWidthPx)
                            val titleHeight = textMeasurer.measure(
                                text = AnnotatedString(entry.title.ifBlank { "Chapter" }),
                                style = rowTitleStyle,
                                maxLines = 2,
                                overflow = TextOverflow.Ellipsis,
                                constraints = Constraints(maxWidth = textWidthPx),
                            ).size.height
                            val rowH = maxOf(minRowHeightPx, verticalPadPx + titleHeight) + dividerPx
                            cachedHeights[idx] = rowH
                            rowH
                        }
                    },
                    modifier = Modifier.fillMaxSize(),
                ) { pageItems, _, _ ->
                    Column(modifier = Modifier.fillMaxSize()) {
                        pageItems.forEach { indexed ->
                            val entry = indexed.value
                            TocEntryRow(
                                entry = entry,
                                index = indexed.index,
                                isActive = indexed.index == activeTocIndex,
                                horizontalPadding = tocRowHorizPadDp,
                                onClick = { onSelectEntry(entry) },
                            )
                            EInkDivider(thickness = 1.dp)
                        }
                    }
                }
            }
        }
        }
    }
}

@Composable
private fun TocEntryRow(
    entry: TocEntry,
    index: Int,
    isActive: Boolean,
    horizontalPadding: Dp,
    onClick: () -> Unit,
) {
    val indentDp = (entry.depth.coerceIn(0, 3) * 12).dp
    val rowColors = rememberEInkSelectionRowColors(selected = isActive)
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .defaultMinSize(minHeight = 46.dp)
            .background(rowColors.background)
            .semantics { selected = isActive }
            .eInkClickable(onClick = onClick)
            .padding(horizontal = horizontalPadding, vertical = 10.dp),
        contentAlignment = Alignment.Center,
    ) {
        Row(
            modifier = Modifier
                .widthIn(max = 680.dp)
                .fillMaxWidth()
                .padding(start = indentDp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            BasicText(
                text = entry.title.ifBlank { "Chapter ${index + 1}" },
                style = EInkTypography.rowTitle.copy(
                    color = rowColors.foreground,
                    fontWeight = FontWeight.Bold,
                ),
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f),
            )
        }
    }
}

internal fun formatTocHeaderTitle(entryCount: Int): String =
    "Contents (${entryCount.coerceAtLeast(0)})"

internal fun resolveActiveTocIndex(
    toc: List<TocEntry>,
    parsedDocument: ParsedDocument?,
    currentCharOffset: Int,
): Int {
    if (toc.isEmpty()) return -1
    val hit = toc.indexOfLast { entry ->
        val globalOffset = parsedDocument?.globalCharOffset(entry.blockIndex, entry.charOffset)
            ?: entry.charOffset
        globalOffset <= currentCharOffset
    }
    return if (hit >= 0) hit else 0
}
