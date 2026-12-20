package com.epod.reader.ui.screens

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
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
import com.epod.eink.ui.components.EInkSegmentedToggle
import com.epod.eink.ui.components.EInkTextField
import com.epod.eink.ui.components.eInkClickable
import com.epod.eink.ui.components.paginateItemsByHeight
import com.epod.eink.ui.theme.EInkTheme
import com.epod.eink.ui.theme.EInkTypography
import com.epod.reader.engine.XRayBookIndexStatus
import com.epod.reader.engine.XRayEntityCard
import com.epod.reader.ui.XRayEntityFilter
import com.epod.reader.ui.XRayUiState
import java.util.Locale
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.drop

private const val MAX_ON_THIS_PAGE_CHIPS = 4
private const val SEARCH_DEBOUNCE_MS = 150L

internal fun filterXRayEntities(
    entities: List<XRayEntityCard>,
    filter: XRayEntityFilter,
    query: String,
): List<XRayEntityCard> {
    val cat = filter.category
    val needle = query.trim().lowercase(Locale.US)
    return entities.filter { card ->
        if (cat != null && card.category != cat) return@filter false
        if (needle.isEmpty()) return@filter true
        card.canonicalName.lowercase(Locale.US).contains(needle) ||
            card.aliases.any { it.lowercase(Locale.US).contains(needle) } ||
            card.latestBio.lowercase(Locale.US).contains(needle)
    }
}

@Composable
internal fun XRayIndexTabContent(
    xrayState: XRayUiState,
    status: XRayBookIndexStatus,
    horizontalPadding: Dp,
    nonEInkMode: Boolean,
    onSelectEntityFilter: (XRayEntityFilter) -> Unit,
    onSearchQueryChanged: (String) -> Unit,
    onIndexPageChange: (Int) -> Unit,
    onIndexTotalPagesChange: (Int) -> Unit,
    onOpenEntityCard: (XRayEntityCard) -> Unit,
) {
    val colors = EInkTheme.colors
    val style = EInkTheme.style
    val density = LocalDensity.current
    val textMeasurer = rememberTextMeasurer(cacheSize = 256)
    val imeVisible = WindowInsets.ime.getBottom(density) > 0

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

    val filtered = remember(
        xrayState.visibleEntities,
        xrayState.entityFilter,
        xrayState.entitySearchQuery,
    ) {
        filterXRayEntities(
            entities = xrayState.visibleEntities,
            filter = xrayState.entityFilter,
            query = xrayState.entitySearchQuery,
        )
    }

    val showOnThisPage = xrayState.onThisPageEntities.isNotEmpty() &&
        searchState.text.isBlank() &&
        xrayState.entitySearchQuery.isBlank() &&
        !imeVisible

    Column(modifier = Modifier.fillMaxSize()) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = horizontalPadding, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            if (showOnThisPage) {
                BasicText(
                    text = "ON THIS PAGE",
                    style = EInkTypography.sectionLabel.copy(color = colors.inkSecondary),
                )
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    xrayState.onThisPageEntities.take(MAX_ON_THIS_PAGE_CHIPS).forEach { card ->
                        Box(
                            modifier = Modifier
                                .clip(EInkButtonShape)
                                .background(colors.surface, EInkButtonShape)
                                .border(style.controlBorderWidth, colors.border, EInkButtonShape)
                                .eInkClickable(
                                    contentDescription = "On this page: ${card.canonicalName}",
                                    onClick = { onOpenEntityCard(card) },
                                )
                                .padding(horizontal = 8.dp, vertical = 5.dp),
                        ) {
                            BasicText(
                                text = card.canonicalName,
                                style = EInkTypography.caption.copy(
                                    color = colors.ink,
                                    fontWeight = FontWeight.Bold,
                                ),
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    }
                }
            }

            Box(contentAlignment = Alignment.CenterStart) {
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

            EInkSegmentedToggle(
                options = XRayEntityFilter.entries.map { it.label },
                selectedIndex = XRayEntityFilter.entries.indexOf(xrayState.entityFilter).coerceAtLeast(0),
                onSelect = { idx ->
                    XRayEntityFilter.entries.getOrNull(idx)?.let(onSelectEntityFilter)
                },
                minHeight = 34.dp,
                horizontalPadding = 4.dp,
                maxLines = 1,
                textStyle = EInkTypography.caption.copy(fontWeight = FontWeight.Bold),
                modifier = Modifier.fillMaxWidth(),
            )
        }

        EInkDivider(thickness = 1.dp)

        if (filtered.isEmpty()) {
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
                    items = filtered,
                    key = { it.entityId },
                ) { card ->
                    XRayEntityRow(
                        card = card,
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
                contentKey = Triple(filtered, horizontalPadding, density.fontScale),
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
                        items = filtered,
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
            XRayCategoryBadge(label = card.category.displayLabel)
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
