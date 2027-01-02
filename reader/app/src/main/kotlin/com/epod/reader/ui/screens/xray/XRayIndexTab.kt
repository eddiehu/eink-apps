package com.epod.reader.ui.screens

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.text.BasicText
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.foundation.text.input.setTextAndPlaceCursorAtEnd
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.epod.eink.ui.components.EInkButtonShape
import com.epod.eink.ui.components.EInkDivider
import com.epod.eink.ui.components.EInkPagedContainer
import com.epod.eink.ui.components.EInkTextField
import com.epod.eink.ui.components.eInkClickable
import com.epod.eink.ui.components.paginateItemsByHeight
import com.epod.eink.ui.theme.EInkTheme
import com.epod.eink.ui.theme.EInkTypography
import com.epod.reader.engine.xray.XRayBookIndexStatus
import com.epod.reader.engine.xray.XRayEntityCard
import com.epod.reader.engine.xray.XRayLocalSearch
import com.epod.reader.ui.state.XRayUiState
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.drop

private const val SEARCH_DEBOUNCE_MS = 150L

@Composable
internal fun XRayIndexTabContent(
    xrayState: XRayUiState,
    status: XRayBookIndexStatus,
    horizontalPadding: Dp,
    nonEInkMode: Boolean,
    onSearchQueryChanged: (String) -> Unit,
    onIndexPageChange: (Int) -> Unit,
    onIndexTotalPagesChange: (Int) -> Unit,
    onOpenEntityCard: (XRayEntityCard) -> Unit,
) {
    val colors = EInkTheme.colors
    val density = LocalDensity.current
    val textMeasurer = rememberTextMeasurer(cacheSize = 256)

    val searchState = remember { TextFieldState(initialText = xrayState.entitySearchQuery) }
    LaunchedEffect(xrayState.entitySearchQuery) {
        if (searchState.text.toString() != xrayState.entitySearchQuery) {
            searchState.setTextAndPlaceCursorAtEnd(xrayState.entitySearchQuery)
        }
    }
    LaunchedEffect(searchState) {
        snapshotFlow { searchState.text.toString() }
            .drop(1)
            .collectLatest { query ->
                if (query.isNotEmpty()) {
                    delay(SEARCH_DEBOUNCE_MS)
                }
                onSearchQueryChanged(query)
            }
    }

    val onThisPageIds = remember(xrayState.onThisPageEntities) {
        xrayState.onThisPageEntities.mapTo(HashSet()) { it.entityId }
    }
    val effectiveCutoff = xrayState.recapSnapshot?.effectiveCutoff ?: 0
    val ranked = remember(
        xrayState.visibleEntities,
        onThisPageIds,
        effectiveCutoff,
        xrayState.entitySearchQuery,
    ) {
        XRayLocalSearch.rankEntitiesForIndex(
            entities = xrayState.visibleEntities,
            onThisPageEntityIds = onThisPageIds,
            effectiveCutoff = effectiveCutoff,
            query = xrayState.entitySearchQuery,
        )
    }

    Column(modifier = Modifier.fillMaxSize()) {
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = horizontalPadding, vertical = 6.dp),
            contentAlignment = Alignment.CenterStart,
        ) {
            EInkTextField(
                state = searchState,
                contentDescription = "Search X-Ray index",
                keyboardOptions = KeyboardOptions(
                    autoCorrectEnabled = false,
                    imeAction = ImeAction.Search,
                ),
                autofillTypes = emptyList(),
                modifier = Modifier.fillMaxWidth(),
            )
            if (searchState.text.isEmpty()) {
                BasicText(
                    text = "Search people, lore, places…",
                    style = EInkTypography.body.copy(color = colors.inkSecondary),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.padding(horizontal = 13.dp),
                )
            }
        }

        EInkDivider(thickness = 1.dp)

        if (ranked.isEmpty()) {
            Box(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth()
                    .padding(24.dp),
                contentAlignment = Alignment.Center,
            ) {
                val emptyMessage = when {
                    status == XRayBookIndexStatus.STALE ->
                        "Book updated \u2014 re-index to browse entries."
                    xrayState.visibleEntities.isEmpty() ->
                        "No entries before your current page yet."
                    else ->
                        "No matching X-Ray entries."
                }
                BasicText(
                    text = emptyMessage,
                    style = EInkTypography.body.copy(
                        color = colors.inkSecondary,
                        textAlign = TextAlign.Center,
                    ),
                )
            }
        } else if (nonEInkMode) {
            LazyColumn(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth(),
            ) {
                items(
                    items = ranked,
                    key = { it.entityId },
                ) { card ->
                    XRayEntityRow(
                        card = card,
                        isOnPage = card.entityId in onThisPageIds,
                        horizontalPadding = horizontalPadding,
                        onClick = { onOpenEntityCard(card) },
                    )
                    EInkDivider(thickness = 1.dp)
                }
            }
        } else {
            val titleStyle = EInkTypography.rowTitle.copy(fontWeight = FontWeight.Bold)
            val captionStyle = EInkTypography.caption
            val rowHeightCache = remember(
                xrayState.visibleEntities,
                onThisPageIds,
                effectiveCutoff,
                density.density,
                density.fontScale,
                titleStyle,
                captionStyle,
                horizontalPadding,
            ) {
                HashMap<Pair<String, Int>, Int>()
            }
            val fixedTitleHeightByWidth = remember(
                density.density,
                density.fontScale,
                titleStyle,
                horizontalPadding,
            ) {
                HashMap<Int, Int>()
            }
            EInkPagedContainer(
                currentPage = xrayState.indexPage,
                onPageChange = onIndexPageChange,
                contentKey = Triple(ranked, horizontalPadding, density.fontScale),
                showPagerBar = true,
                onTotalPagesChanged = onIndexTotalPagesChange,
                paginateWithLimit = { availableWidth, availableHeight, stopAfterPages ->
                    val widthPx = with(density) { availableWidth.roundToPx() }
                    val innerWidthPx = with(density) {
                        (availableWidth - horizontalPadding * 2).coerceAtLeast(80.dp).roundToPx()
                    }
                    val heightPx = with(density) { availableHeight.roundToPx() }
                    val vPadPx = with(density) { 18.dp.roundToPx() }
                    val minRowHeightPx = with(density) { 52.dp.roundToPx() }
                    val bioGapPx = with(density) { 3.dp.roundToPx() }
                    val dividerPx = with(density) { 1.dp.roundToPx().coerceAtLeast(1) }

                    val fixedTitleHeight = synchronized(fixedTitleHeightByWidth) {
                        fixedTitleHeightByWidth[widthPx] ?: textMeasurer.measure(
                            text = AnnotatedString("Sample Entity \u00B7 People"),
                            style = titleStyle,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            constraints = Constraints(maxWidth = innerWidthPx),
                        ).size.height.also { fixedTitleHeightByWidth[widthPx] = it }
                    }

                    paginateItemsByHeight(
                        items = ranked,
                        availableHeightPx = heightPx,
                        stopAfterPages = stopAfterPages,
                    ) { card ->
                        val cacheKey = card.entityId to widthPx
                        val cached = synchronized(rowHeightCache) { rowHeightCache[cacheKey] }
                        if (cached != null) return@paginateItemsByHeight cached

                        val bioH = if (card.latestBio.isNotBlank()) {
                            textMeasurer.measure(
                                text = AnnotatedString(card.latestBio),
                                style = captionStyle,
                                maxLines = 2,
                                overflow = TextOverflow.Ellipsis,
                                constraints = Constraints(maxWidth = innerWidthPx),
                            ).size.height + bioGapPx
                        } else {
                            0
                        }
                        val rowH = maxOf(minRowHeightPx, vPadPx + fixedTitleHeight + bioH) + dividerPx
                        synchronized(rowHeightCache) {
                            rowHeightCache[cacheKey] = rowH
                        }
                        rowH
                    }
                },
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth(),
            ) { pageItems, _, _ ->
                Column(modifier = Modifier.fillMaxSize()) {
                    pageItems.forEach { card ->
                        XRayEntityRow(
                            card = card,
                            isOnPage = card.entityId in onThisPageIds,
                            horizontalPadding = horizontalPadding,
                            onClick = { onOpenEntityCard(card) },
                        )
                        EInkDivider(thickness = 1.dp)
                    }
                }
            }
        }
    }
}

@Composable
private fun XRayEntityRow(
    card: XRayEntityCard,
    isOnPage: Boolean,
    horizontalPadding: Dp,
    onClick: () -> Unit,
) {
    val colors = EInkTheme.colors
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .defaultMinSize(minHeight = 52.dp)
            .eInkClickable(
                contentDescription = "X-Ray entry: ${card.canonicalName}",
                onClick = onClick,
            )
            .padding(horizontal = horizontalPadding, vertical = 9.dp),
        verticalArrangement = Arrangement.spacedBy(3.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            BasicText(
                text = card.canonicalName,
                style = EInkTypography.rowTitle.copy(
                    color = colors.ink,
                    fontWeight = FontWeight.Bold,
                ),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f),
            )
            if (isOnPage) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    XRayOnPageBadge()
                    XRayCategoryBadge(label = card.category.displayLabel)
                }
            } else {
                XRayCategoryBadge(label = card.category.displayLabel)
            }
        }
        if (card.latestBio.isNotBlank()) {
            BasicText(
                text = card.latestBio,
                style = EInkTypography.caption.copy(color = colors.inkSecondary),
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

@Composable
private fun XRayOnPageBadge(
    modifier: Modifier = Modifier,
) {
    val colors = EInkTheme.colors
    val style = EInkTheme.style
    val fillColor = if (style.isTonal) colors.accent else colors.ink
    val textColor = if (style.isTonal) colors.onAccent else colors.background
    Box(
        modifier = modifier
            .clip(EInkButtonShape)
            .background(fillColor, EInkButtonShape)
            .padding(horizontal = 5.dp, vertical = 2.dp),
    ) {
        BasicText(
            text = "ON PAGE",
            style = EInkTypography.caption.copy(
                color = textColor,
                fontWeight = FontWeight.Bold,
            ),
            maxLines = 1,
        )
    }
}
