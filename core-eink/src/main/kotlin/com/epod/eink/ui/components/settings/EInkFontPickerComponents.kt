package com.epod.eink.ui.components

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.epod.eink.ui.font.EInkFontCategory
import com.epod.eink.ui.font.EInkFontFamily
import com.epod.eink.ui.font.EInkFontSource
import com.epod.eink.ui.font.EInkFontWeight
import com.epod.eink.ui.font.rememberResolvedComposeFontFamily
import com.epod.eink.ui.theme.EInkTheme
import com.epod.eink.ui.theme.EInkTypography
import kotlin.math.ceil

private const val ROW_SAMPLE_TEXT = "AaBb 123"
internal const val COMPACT_PICKER_ROWS_PER_PAGE = 5
internal const val COMPACT_PICKER_ROW_HEIGHT_DP = 32f
internal const val FONT_PICKER_WEIGHT_TOGGLE_BASE_WIDTH_DP = 92f
internal const val FONT_PICKER_THREE_WEIGHT_TOGGLE_BASE_WIDTH_DP = 144f

internal fun computeScaledFontPickerRowHeightDp(
    baseRowHeightDp: Float,
    fontScale: Float,
): Float {
    val safeBase = baseRowHeightDp.takeIf { it.isFinite() && it > 0f } ?: COMPACT_PICKER_ROW_HEIGHT_DP
    val safeScale = (fontScale.takeIf { it.isFinite() } ?: 1f).coerceIn(1f, 2.0f)
    return maxOf(safeBase, ceil(22f * safeScale + 8f))
}

internal fun computeFontPickerWeightToggleMinWidthDp(
    fontScale: Float,
    optionCount: Int = 2,
): Float {
    val safeScale = (fontScale.takeIf { it.isFinite() } ?: 1f).coerceIn(1f, 1.5f)
    return if (optionCount >= 3) {
        minOf(ceil(FONT_PICKER_THREE_WEIGHT_TOGGLE_BASE_WIDTH_DP * safeScale), 160f)
    } else {
        ceil(FONT_PICKER_WEIGHT_TOGGLE_BASE_WIDTH_DP * safeScale)
    }
}

internal fun computeFontPickerRowsPerPage(
    availableHeightDp: Float,
    pagerReserveDp: Float,
    itemCount: Int,
    targetRowHeightDp: Float = 38f,
    minRowsPerPage: Int = 3,
): Int {
    val safeMin = minRowsPerPage.coerceAtLeast(1)
    val safeTarget = targetRowHeightDp.takeIf { it.isFinite() && it > 0f } ?: 38f
    val safeHeight = availableHeightDp.takeIf { it.isFinite() && it > 0f } ?: (safeTarget * safeMin.toFloat())
    val safeReserve = pagerReserveDp.takeIf { it.isFinite() && it >= 0f } ?: EINK_PAGER_BAR_RESERVE_DP
    val maxWithoutPager = (safeHeight / safeTarget).toInt().coerceAtLeast(safeMin)
    if (itemCount <= maxWithoutPager) return maxWithoutPager
    return ((safeHeight - safeReserve) / safeTarget).toInt().coerceAtLeast(safeMin)
}

internal fun shouldUseFontPickerScrollFallback(
    availableHeightDp: Float,
    pagerReserveDp: Float,
    totalPages: Int,
    targetRowHeightDp: Float,
    minRowsPerPage: Int,
): Boolean {
    if (minRowsPerPage > 1) return false
    val safeTarget = targetRowHeightDp.takeIf { it.isFinite() && it > 0f } ?: 34f
    val safeHeight = availableHeightDp.takeIf { it.isFinite() && it > 0f } ?: return false
    val safeReserve = pagerReserveDp.takeIf { it.isFinite() && it >= 0f } ?: EINK_PAGER_BAR_RESERVE_DP
    val usableHeight = if (totalPages > 1) safeHeight - safeReserve else safeHeight
    return usableHeight < safeTarget
}

internal fun computeFontPickerRowHeightDp(
    availableHeightDp: Float,
    pagerReserveDp: Float,
    totalPages: Int,
    rowsPerPage: Int,
    targetRowHeightDp: Float,
    hasDividerOnPage: Boolean,
): Float {
    val safeTarget = targetRowHeightDp.takeIf { it.isFinite() && it > 0f } ?: 34f
    val safeRows = rowsPerPage.coerceAtLeast(1)
    val safeHeight = availableHeightDp.takeIf { it.isFinite() && it > 0f } ?: (safeTarget * safeRows)
    val safeReserve = pagerReserveDp.takeIf { it.isFinite() && it >= 0f } ?: EINK_PAGER_BAR_RESERVE_DP
    val listHeightDp = if (totalPages > 1) {
        (safeHeight - safeReserve).coerceAtLeast(0f)
    } else {
        safeHeight
    }
    val dividerDp = if (hasDividerOnPage) 1f else 0f
    return minOf(
        safeTarget,
        (listHeightDp - dividerDp).coerceAtLeast(0f) / safeRows.toFloat(),
    )
}

internal fun computeCompactPagedFontListHeightDp(
    availableHeightDp: Float,
    pagerReserveDp: Float,
    rowsPerPage: Int,
    rowHeightDp: Float,
    hasUserBundledDivider: Boolean,
): Float {
    val safeRows = rowsPerPage.coerceAtLeast(1)
    val safeRowHeight = rowHeightDp.takeIf { it.isFinite() && it >= 0f } ?: 0f
    val dividerDp = if (hasUserBundledDivider) 1f else 0f
    val desiredDp = (safeRows * safeRowHeight + dividerDp).coerceAtLeast(0f)
    val safeHeight = availableHeightDp.takeIf { it.isFinite() && it >= 0f } ?: return desiredDp
    val safeReserve = pagerReserveDp.takeIf { it.isFinite() && it >= 0f } ?: EINK_PAGER_BAR_RESERVE_DP
    val maxListDp = (safeHeight - safeReserve).coerceAtLeast(0f)
    return minOf(desiredDp, maxListDp).coerceAtLeast(0f)
}

/**
 * Returns the index of the first bundled font (`!isUserFont`) ONLY when [pageItems] contains
 * at least one user font (`isUserFont`) followed by a bundled font (`!isUserFont`) on the same page.
 */
fun computeUserBundledDividerIndex(pageItems: List<EInkFontFamily>): Int? {
    var seenUserFont = false
    pageItems.forEachIndexed { index, font ->
        if (font.isUserFont) {
            seenUserFont = true
        } else if (seenUserFont) {
            return index
        }
    }
    return null
}

@Composable
internal fun FontPickerCategoryList(
    categoryFonts: List<EInkFontFamily>,
    selectedCategory: EInkFontCategory,
    activeFontId: String,
    hasSwitchedCategory: Boolean,
    preferredWeight: EInkFontWeight,
    nonEInkMode: Boolean,
    useViewportConstraints: Boolean,
    basePagedRowHeightDp: Float,
    baseScrollRowHeightDp: Float,
    minRowsPerPage: Int,
    onSelectFont: (EInkFontFamily) -> Unit,
    modifier: Modifier = Modifier,
    fillAvailableHeight: Boolean = true,
    unconstrainedScrollMaxHeight: Dp = Dp.Unspecified,
) {
    val density = LocalDensity.current
    val scaledScrollRowHeight = computeScaledFontPickerRowHeightDp(baseScrollRowHeightDp, density.fontScale).dp
    val scaledPagedRowHeightDp = computeScaledFontPickerRowHeightDp(basePagedRowHeightDp, density.fontScale)

    if (nonEInkMode) {
        val scrollModifier = if (unconstrainedScrollMaxHeight != Dp.Unspecified) {
            modifier.heightIn(max = unconstrainedScrollMaxHeight)
        } else {
            modifier
        }
        ScrollableFontLazyList(
            categoryFonts = categoryFonts,
            selectedCategory = selectedCategory,
            activeFontId = activeFontId,
            preferredWeight = preferredWeight,
            rowHeight = scaledScrollRowHeight,
            onSelectFont = onSelectFont,
            modifier = scrollModifier,
        )
    } else if (useViewportConstraints) {
        BoxWithConstraints(modifier = modifier) {
            val pagerReserveDp = computePagerBarReserveDp(density.fontScale)
            val rowsPerPage = computeFontPickerRowsPerPage(
                availableHeightDp = maxHeight.value,
                pagerReserveDp = pagerReserveDp,
                itemCount = categoryFonts.size,
                targetRowHeightDp = scaledPagedRowHeightDp,
                minRowsPerPage = minRowsPerPage,
            )
            val totalPages = computePickerPageCount(categoryFonts.size, rowsPerPage)
            val useScrollFallback = shouldUseFontPickerScrollFallback(
                availableHeightDp = maxHeight.value,
                pagerReserveDp = pagerReserveDp,
                totalPages = totalPages,
                targetRowHeightDp = scaledPagedRowHeightDp,
                minRowsPerPage = minRowsPerPage,
            )
            if (useScrollFallback) {
                ScrollableFontLazyList(
                    categoryFonts = categoryFonts,
                    selectedCategory = selectedCategory,
                    activeFontId = activeFontId,
                    preferredWeight = preferredWeight,
                    rowHeight = scaledScrollRowHeight,
                    onSelectFont = onSelectFont,
                    modifier = if (fillAvailableHeight) {
                        Modifier.fillMaxSize()
                    } else {
                        Modifier
                            .fillMaxWidth()
                            .heightIn(max = maxHeight)
                    },
                )
            } else {
                var currentPage by remember(selectedCategory, rowsPerPage) {
                    val initialPage = if (!hasSwitchedCategory) {
                        val idx = categoryFonts.indexOfFirst { it.id == activeFontId }
                        computeInitialPickerPage(idx, categoryFonts.size, rowsPerPage)
                    } else {
                        0
                    }
                    mutableIntStateOf(initialPage)
                }
                val clampedPage = currentPage.coerceIn(0, (totalPages - 1).coerceAtLeast(0))
                val startIndex = clampedPage * rowsPerPage
                val endIndex = (startIndex + rowsPerPage).coerceAtMost(categoryFonts.size)
                val pageItems = if (startIndex < endIndex) {
                    categoryFonts.subList(startIndex, endIndex)
                } else {
                    emptyList()
                }
                val hasDividerOnPage = if (!fillAvailableHeight && totalPages > 1) {
                    computeUserBundledDividerIndex(categoryFonts) != null
                } else {
                    computeUserBundledDividerIndex(pageItems) != null
                }
                val rowHeight = computeFontPickerRowHeightDp(
                    availableHeightDp = maxHeight.value,
                    pagerReserveDp = pagerReserveDp,
                    totalPages = totalPages,
                    rowsPerPage = rowsPerPage,
                    targetRowHeightDp = scaledPagedRowHeightDp,
                    hasDividerOnPage = hasDividerOnPage,
                ).dp

                if (fillAvailableHeight) {
                    Column(modifier = Modifier.fillMaxSize()) {
                        InstantPageFlipContainer(
                            currentPage = clampedPage,
                            totalPages = totalPages,
                            onPageChange = { nextPage ->
                                currentPage = nextPage.coerceIn(0, (totalPages - 1).coerceAtLeast(0))
                            },
                            modifier = Modifier
                                .weight(1f)
                                .fillMaxWidth(),
                        ) {
                            FontPageList(
                                pageItems = pageItems,
                                activeFontId = activeFontId,
                                preferredWeight = preferredWeight,
                                rowHeight = rowHeight,
                                onSelectFont = onSelectFont,
                                modifier = Modifier.fillMaxSize(),
                            )
                        }
                        if (totalPages > 1) {
                            EInkDivider(thickness = 1.dp)
                            EInkPagerBar(
                                currentPage = clampedPage,
                                totalPages = totalPages,
                                onPrev = { if (clampedPage > 0) currentPage = clampedPage - 1 },
                                onNext = { if (clampedPage < totalPages - 1) currentPage = clampedPage + 1 },
                            )
                        }
                    }
                } else if (totalPages <= 1) {
                    FontPageList(
                        pageItems = pageItems,
                        activeFontId = activeFontId,
                        preferredWeight = preferredWeight,
                        rowHeight = rowHeight,
                        onSelectFont = onSelectFont,
                        modifier = Modifier.fillMaxWidth(),
                    )
                } else {
                    val pagerListHeightDp = computeCompactPagedFontListHeightDp(
                        availableHeightDp = maxHeight.value,
                        pagerReserveDp = pagerReserveDp,
                        rowsPerPage = rowsPerPage,
                        rowHeightDp = rowHeight.value,
                        hasUserBundledDivider = hasDividerOnPage,
                    )
                    Column(modifier = Modifier.fillMaxWidth()) {
                        InstantPageFlipContainer(
                            currentPage = clampedPage,
                            totalPages = totalPages,
                            onPageChange = { nextPage ->
                                currentPage = nextPage.coerceIn(0, (totalPages - 1).coerceAtLeast(0))
                            },
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(pagerListHeightDp.dp),
                        ) {
                            FontPageList(
                                pageItems = pageItems,
                                activeFontId = activeFontId,
                                preferredWeight = preferredWeight,
                                rowHeight = rowHeight,
                                onSelectFont = onSelectFont,
                                modifier = Modifier.fillMaxSize(),
                            )
                        }
                        EInkDivider(thickness = 1.dp)
                        EInkPagerBar(
                            currentPage = clampedPage,
                            totalPages = totalPages,
                            onPrev = { if (clampedPage > 0) currentPage = clampedPage - 1 },
                            onNext = { if (clampedPage < totalPages - 1) currentPage = clampedPage + 1 },
                        )
                    }
                }
            }
        }
    } else {
        val totalPages = computePickerPageCount(categoryFonts.size, COMPACT_PICKER_ROWS_PER_PAGE)
        var currentPage by remember(selectedCategory) {
            val initialPage = if (!hasSwitchedCategory) {
                val idx = categoryFonts.indexOfFirst { it.id == activeFontId }
                computeInitialPickerPage(idx, categoryFonts.size, COMPACT_PICKER_ROWS_PER_PAGE)
            } else {
                0
            }
            mutableIntStateOf(initialPage)
        }
        val clampedPage = currentPage.coerceIn(0, (totalPages - 1).coerceAtLeast(0))
        val startIndex = clampedPage * COMPACT_PICKER_ROWS_PER_PAGE
        val endIndex = (startIndex + COMPACT_PICKER_ROWS_PER_PAGE).coerceAtMost(categoryFonts.size)
        val pageItems = if (startIndex < endIndex) {
            categoryFonts.subList(startIndex, endIndex)
        } else {
            emptyList()
        }
        val scaledRowHeight = scaledPagedRowHeightDp.dp
        // Fixed 5-row height (+ 1.dp divider reserve) prevents sheet height jumps across pages
        val fixedRowsHeight = scaledRowHeight * COMPACT_PICKER_ROWS_PER_PAGE + 1.dp
        Column(modifier = modifier) {
            InstantPageFlipContainer(
                currentPage = clampedPage,
                totalPages = totalPages,
                onPageChange = { nextPage ->
                    currentPage = nextPage.coerceIn(0, (totalPages - 1).coerceAtLeast(0))
                },
                modifier = Modifier
                    .fillMaxWidth()
                    .height(fixedRowsHeight),
            ) {
                FontPageList(
                    pageItems = pageItems,
                    activeFontId = activeFontId,
                    preferredWeight = preferredWeight,
                    rowHeight = scaledRowHeight,
                    onSelectFont = onSelectFont,
                    modifier = Modifier.fillMaxSize(),
                )
            }

            if (totalPages > 1) {
                EInkDivider(thickness = 1.dp)
                EInkPagerBar(
                    currentPage = clampedPage,
                    totalPages = totalPages,
                    onPrev = { if (clampedPage > 0) currentPage = clampedPage - 1 },
                    onNext = { if (clampedPage < totalPages - 1) currentPage = clampedPage + 1 },
                )
            }
        }
    }
}

@Composable
private fun ScrollableFontLazyList(
    categoryFonts: List<EInkFontFamily>,
    selectedCategory: EInkFontCategory,
    activeFontId: String,
    preferredWeight: EInkFontWeight,
    rowHeight: Dp,
    onSelectFont: (EInkFontFamily) -> Unit,
    modifier: Modifier = Modifier,
) {
    val listState = rememberLazyListState()
    LaunchedEffect(selectedCategory) {
        listState.scrollToItem(0)
    }
    val dividerIndex = computeUserBundledDividerIndex(categoryFonts)
    LazyColumn(
        state = listState,
        modifier = modifier.fillMaxWidth(),
    ) {
        itemsIndexed(
            items = categoryFonts,
            key = { _, font -> font.id },
        ) { localIdx, font ->
            if (dividerIndex == localIdx) {
                EInkDivider(thickness = 1.dp)
            }
            FontPickerRow(
                font = font,
                isActive = font.id == activeFontId,
                preferredWeight = preferredWeight,
                rowHeight = rowHeight,
                onClick = { onSelectFont(font) },
            )
        }
    }
}

@Composable
internal fun FontPickerHeaderRow(
    title: String,
    weight: EInkFontWeight,
    onBack: () -> Unit,
    onToggleWeight: (EInkFontWeight) -> Unit,
    headerHeight: Dp,
    toggleMinHeight: Dp,
    horizontalPadding: Dp,
    backTextStyle: TextStyle,
    weightOptions: List<EInkFontWeight> = listOf(EInkFontWeight.REGULAR, EInkFontWeight.MEDIUM),
    showWeightToggle: Boolean = true,
    trailingContent: (@Composable () -> Unit)? = null,
) {
    val density = LocalDensity.current
    val toggleMinWidth = computeFontPickerWeightToggleMinWidthDp(
        fontScale = density.fontScale,
        optionCount = weightOptions.size,
    ).dp
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .defaultMinSize(minHeight = headerHeight)
            .padding(horizontal = horizontalPadding, vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(
            if (weightOptions.size >= 3 && density.fontScale > 1.2f) 6.dp else 8.dp,
        ),
    ) {
        EInkBackButton(
            label = title,
            onClick = onBack,
            textStyle = if (weightOptions.size >= 3 && density.fontScale > 1.2f) {
                backTextStyle.copy(fontSize = minOf(backTextStyle.fontSize.value, 14f).sp)
            } else {
                backTextStyle
            },
            modifier = Modifier
                .weight(1f)
                .defaultMinSize(minHeight = toggleMinHeight),
        )
        if (showWeightToggle && weightOptions.size > 1) {
            val selectedIndex = weightOptions.indexOf(weight).takeIf { it >= 0 } ?: 0
            val threeOptions = weightOptions.size >= 3
            val toggleTextStyle = if (threeOptions) {
                EInkTypography.caption.copy(fontSize = 12.sp, lineHeight = 16.sp)
            } else {
                EInkTypography.caption
            }
            EInkSegmentedToggle(
                options = weightOptions.map { it.shortLabel },
                selectedIndex = selectedIndex,
                onSelect = { idx ->
                    weightOptions.getOrNull(idx)?.let(onToggleWeight)
                },
                minHeight = toggleMinHeight,
                horizontalPadding = if (threeOptions) {
                    if (density.fontScale > 1.2f) 6.dp else 10.dp
                } else {
                    8.dp
                },
                useEqualWeights = true,
                maxLines = 1,
                textStyle = toggleTextStyle,
                modifier = Modifier
                    .widthIn(min = toggleMinWidth)
                    .width(IntrinsicSize.Max),
            )
        } else if (trailingContent != null) {
            trailingContent()
        }
    }
}

@Composable
internal fun FontCategoryToggle(
    selectedCategory: EInkFontCategory,
    onSelectCategory: (EInkFontCategory) -> Unit,
    minHeight: Dp,
) {
    val categories = EInkFontCategory.entries
    EInkSegmentedToggle(
        options = categories.map { it.displayName },
        selectedIndex = categories.indexOf(selectedCategory).coerceAtLeast(0),
        onSelect = { idx ->
            categories.getOrNull(idx)?.let(onSelectCategory)
        },
        minHeight = minHeight,
        horizontalPadding = 6.dp,
        maxLines = 1,
        textStyle = EInkTypography.caption,
        modifier = Modifier.fillMaxWidth(),
    )
}

@Composable
private fun FontPageList(
    pageItems: List<EInkFontFamily>,
    activeFontId: String,
    preferredWeight: EInkFontWeight,
    rowHeight: Dp,
    onSelectFont: (EInkFontFamily) -> Unit,
    modifier: Modifier = Modifier,
) {
    val dividerIndex = computeUserBundledDividerIndex(pageItems)
    Column(
        modifier = modifier.fillMaxWidth(),
    ) {
        pageItems.forEachIndexed { localIdx, font ->
            if (dividerIndex == localIdx) {
                EInkDivider(thickness = 1.dp)
            }
            FontPickerRow(
                font = font,
                isActive = font.id == activeFontId,
                preferredWeight = preferredWeight,
                rowHeight = rowHeight,
                onClick = { onSelectFont(font) },
            )
        }
    }
}

@Composable
private fun FontPickerRow(
    font: EInkFontFamily,
    isActive: Boolean,
    preferredWeight: EInkFontWeight,
    rowHeight: Dp,
    onClick: () -> Unit,
) {
    val colors = EInkTheme.colors
    val style = EInkTheme.style
    val previewFamily = rememberResolvedComposeFontFamily(
        family = font,
        preferredWeight = preferredWeight,
    )
    val previewWeight = if (
        font.source is EInkFontSource.System &&
        font.effectiveWeight(preferredWeight) == EInkFontWeight.MEDIUM
    ) {
        FontWeight.Medium
    } else {
        FontWeight.Normal
    }
    val rowBg = if (isActive && style.isTonal) colors.surfaceSubtle else Color.Transparent
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .defaultMinSize(minHeight = rowHeight)
            .background(rowBg)
            .semantics { selected = isActive }
            .eInkClickable(
                role = Role.RadioButton,
                contentDescription = font.displayName,
                onClick = onClick,
            )
            .padding(horizontal = 14.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        BasicText(
            text = font.displayName,
            style = EInkTypography.body.copy(
                color = colors.ink,
                fontFamily = previewFamily,
                fontWeight = previewWeight,
            ),
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f),
        )
        BasicText(
            text = ROW_SAMPLE_TEXT,
            style = EInkTypography.caption.copy(
                color = colors.inkSecondary,
                fontFamily = previewFamily,
                fontWeight = previewWeight,
                fontFeatureSettings = "tnum",
                textAlign = TextAlign.End,
            ),
            maxLines = 1,
            softWrap = false,
        )
        if (isActive) {
            CheckmarkGlyph(
                color = colors.accent,
                modifier = Modifier.size(15.dp),
            )
        } else {
            Spacer(modifier = Modifier.size(15.dp))
        }
    }
}
