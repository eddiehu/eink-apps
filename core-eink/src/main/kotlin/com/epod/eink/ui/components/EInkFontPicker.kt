package com.epod.eink.ui.components

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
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
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.BasicText
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.epod.eink.ui.font.EInkFontCatalog
import com.epod.eink.ui.font.EInkFontCategory
import com.epod.eink.ui.font.EInkFontFamily
import com.epod.eink.ui.font.EInkFontSelection
import com.epod.eink.ui.font.EInkFontSource
import com.epod.eink.ui.font.EInkFontWeight
import com.epod.eink.ui.font.formatSelectionSummary
import com.epod.eink.ui.font.rememberResolvedComposeFontFamily
import com.epod.eink.ui.theme.EInkTheme
import com.epod.eink.ui.theme.EInkTypography

internal const val UI_FONT_SAMPLE_TEXT = "The quick brown fox jumps over the lazy dog"
private const val ROW_SAMPLE_TEXT = "AaBb 123"
private const val COMPACT_PICKER_ROWS_PER_PAGE = 5
private val COMPACT_PICKER_ROW_HEIGHT = 32.dp

fun formatCustomFontFolderSubtitle(
    folderName: String?,
    importedFamilyCount: Int,
): String? {
    val cleaned = folderName?.trim()?.takeIf { it.isNotEmpty() } ?: return null
    val safeCount = importedFamilyCount.coerceAtLeast(0)
    val noun = if (safeCount == 1) "font" else "fonts"
    return "$cleaned · $safeCount $noun"
}

internal fun computeFontPickerRowsPerPage(
    availableHeightDp: Float,
    pagerReserveDp: Float,
    itemCount: Int,
    targetRowHeightDp: Float = 38f,
): Int {
    val safeTarget = targetRowHeightDp.takeIf { it.isFinite() && it > 0f } ?: 38f
    val safeHeight = availableHeightDp.takeIf { it.isFinite() && it > 0f } ?: (safeTarget * 3f)
    val safeReserve = pagerReserveDp.takeIf { it.isFinite() && it >= 0f } ?: EINK_PAGER_BAR_RESERVE_DP
    val maxWithoutPager = (safeHeight / safeTarget).toInt().coerceAtLeast(3)
    if (itemCount <= maxWithoutPager) return maxWithoutPager
    return ((safeHeight - safeReserve) / safeTarget).toInt().coerceAtLeast(3)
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

fun formatReaderFontTitle(tabName: String): String {
    val cleaned = tabName.trim().ifEmpty { "Reading" }
    return "Font ($cleaned)"
}

fun formatFontSelectionSummary(
    selection: EInkFontSelection,
    userFonts: List<EInkFontFamily> = emptyList(),
    fallbackId: String = EInkFontCatalog.DEFAULT_UI_FONT_ID,
): String = formatSelectionSummary(
    selection = selection,
    userFonts = userFonts,
    fallbackId = fallbackId,
)

/**
 * Full-page E-Ink UI font picker (`Settings -> UI Font`).
 */
@Composable
fun EInkUiFontPickerScreen(
    selection: EInkFontSelection,
    userFonts: List<EInkFontFamily>,
    onSelect: (EInkFontSelection) -> Unit,
    onBack: () -> Unit,
    modifier: Modifier = Modifier,
    fallbackId: String = EInkFontCatalog.DEFAULT_UI_FONT_ID,
    title: String = "UI Font",
    nonEInkMode: Boolean = false,
) {
    val colors = EInkTheme.colors
    BackHandler(onBack = onBack)

    val resolvedActiveFont = remember(selection.fontId, userFonts, fallbackId) {
        EInkFontCatalog.resolveOrFallback(
            fontId = selection.fontId,
            userFonts = userFonts,
            fallbackId = fallbackId,
        )
    }
    var selectedCategory by remember { mutableStateOf(resolvedActiveFont.category) }
    var hasSwitchedCategory by remember { mutableStateOf(false) }

    val categoryFonts = remember(selectedCategory, userFonts) {
        EInkFontCatalog.fontsForCategory(selectedCategory, userFonts)
    }

    Column(
        modifier = modifier
            .fillMaxSize()
            .background(colors.background),
    ) {
        FontPickerHeaderRow(
            title = title,
            weight = EInkFontWeight.REGULAR,
            showWeightToggle = false,
            onBack = onBack,
            onToggleWeight = {},
            headerHeight = 44.dp,
            toggleMinHeight = 30.dp,
            horizontalPadding = 10.dp,
            backTextStyle = EInkTypography.headerTitle,
        )
        EInkDivider(thickness = 2.dp)

        // Full pangram sample strip for active UI font (UI weight is determined by EInkTypography)
        val sampleFontFamily = rememberResolvedComposeFontFamily(
            family = resolvedActiveFont,
            preferredWeight = EInkFontWeight.REGULAR,
        )
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .background(colors.background)
                .padding(horizontal = 14.dp, vertical = 8.dp),
            contentAlignment = Alignment.CenterStart,
        ) {
            BasicText(
                text = UI_FONT_SAMPLE_TEXT,
                style = EInkTypography.body.copy(
                    color = colors.ink,
                    fontFamily = sampleFontFamily,
                ),
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.fillMaxWidth(),
            )
        }
        EInkDivider(thickness = 1.dp)

        Box(
            modifier = Modifier
                .weight(1f)
                .fillMaxWidth(),
            contentAlignment = Alignment.TopCenter,
        ) {
            Column(
                modifier = Modifier
                    .widthIn(max = 600.dp)
                    .fillMaxSize(),
            ) {
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 14.dp, vertical = 6.dp),
                ) {
                    FontCategoryToggle(
                        selectedCategory = selectedCategory,
                        onSelectCategory = { nextCategory ->
                            if (nextCategory != selectedCategory) {
                                hasSwitchedCategory = true
                                selectedCategory = nextCategory
                            }
                        },
                        minHeight = 32.dp,
                    )
                }

                if (nonEInkMode) {
                    val scrollState = rememberScrollState()
                    LaunchedEffect(selectedCategory) {
                        scrollState.scrollTo(0)
                    }
                    FontPageList(
                        pageItems = categoryFonts,
                        activeFontId = resolvedActiveFont.id,
                        preferredWeight = EInkFontWeight.REGULAR,
                        rowHeight = 40.dp,
                        onSelectFont = { font ->
                            onSelect(EInkFontSelection(fontId = font.id, weight = EInkFontWeight.REGULAR))
                        },
                        modifier = Modifier
                            .weight(1f)
                            .fillMaxWidth()
                            .verticalScroll(scrollState),
                    )
                } else {
                    BoxWithConstraints(
                        modifier = Modifier
                            .weight(1f)
                            .fillMaxWidth(),
                    ) {
                        val density = LocalDensity.current
                        val pagerReserveDp = computePagerBarReserveDp(density.fontScale)
                        val rowsPerPage = computeFontPickerRowsPerPage(
                            availableHeightDp = maxHeight.value,
                            pagerReserveDp = pagerReserveDp,
                            itemCount = categoryFonts.size,
                        )
                        val totalPages = computePickerPageCount(categoryFonts.size, rowsPerPage)
                        var currentPage by remember(selectedCategory, rowsPerPage) {
                            val initialPage = if (!hasSwitchedCategory) {
                                val idx = categoryFonts.indexOfFirst { it.id == resolvedActiveFont.id }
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
                        val listHeightDp = if (totalPages > 1) {
                            (maxHeight.value - pagerReserveDp).coerceAtLeast(100f)
                        } else {
                            maxHeight.value
                        }
                        val hasDividerOnPage = computeUserBundledDividerIndex(pageItems) != null
                        val dividerDp = if (hasDividerOnPage) 1f else 0f
                        val rowHeight = minOf(
                            38f,
                            (listHeightDp - dividerDp).coerceAtLeast(96f) / rowsPerPage.toFloat(),
                        ).dp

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
                                    activeFontId = resolvedActiveFont.id,
                                    preferredWeight = EInkFontWeight.REGULAR,
                                    rowHeight = rowHeight,
                                    onSelectFont = { font ->
                                        onSelect(EInkFontSelection(fontId = font.id, weight = EInkFontWeight.REGULAR))
                                    },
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
            }
        }
    }
}

/**
 * Compact in-place Reader font picker sheet (`FormattingSheet -> FONT`), sized to ~255-265dp
 * on 320x533dp so live reading text remains visible above.
 */
@Composable
fun EInkCompactFontPickerSheet(
    title: String,
    selection: EInkFontSelection,
    userFonts: List<EInkFontFamily>,
    onSelect: (EInkFontSelection) -> Unit,
    onBack: () -> Unit,
    modifier: Modifier = Modifier,
    fallbackId: String = EInkFontCatalog.DEFAULT_READING_FONT_ID,
    horizontalCutoutInset: Dp = 0.dp,
    nonEInkMode: Boolean = false,
    sheetHeight: Dp? = null,
) {
    val colors = EInkTheme.colors
    BackHandler(onBack = onBack)

    val resolvedActiveFont = remember(selection.fontId, userFonts, fallbackId) {
        EInkFontCatalog.resolveOrFallback(
            fontId = selection.fontId,
            userFonts = userFonts,
            fallbackId = fallbackId,
        )
    }
    var selectedCategory by remember { mutableStateOf(resolvedActiveFont.category) }
    var hasSwitchedCategory by remember { mutableStateOf(false) }

    val categoryFonts = remember(selectedCategory, userFonts) {
        EInkFontCatalog.fontsForCategory(selectedCategory, userFonts)
    }

    val outerModifier = if (sheetHeight != null) {
        modifier
            .fillMaxWidth()
            .height(sheetHeight)
            .background(colors.background)
    } else {
        modifier
            .fillMaxWidth()
            .background(colors.background)
    }

    Column(
        modifier = outerModifier,
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        EInkDivider(thickness = 2.dp)
        Column(
            modifier = (if (sheetHeight != null) Modifier.weight(1f) else Modifier)
                .widthIn(max = 680.dp)
                .fillMaxWidth()
                .padding(horizontal = horizontalCutoutInset),
        ) {
            FontPickerHeaderRow(
                title = title,
                weight = selection.weight,
                onBack = onBack,
                onToggleWeight = { nextWeight ->
                    onSelect(selection.copy(weight = nextWeight))
                },
                headerHeight = 32.dp,
                toggleMinHeight = 28.dp,
                horizontalPadding = 10.dp,
                backTextStyle = EInkTypography.button,
            )
            EInkDivider(thickness = 1.dp)

            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 12.dp, vertical = 4.dp),
            ) {
                FontCategoryToggle(
                    selectedCategory = selectedCategory,
                    onSelectCategory = { nextCategory ->
                        if (nextCategory != selectedCategory) {
                            hasSwitchedCategory = true
                            selectedCategory = nextCategory
                        }
                    },
                    minHeight = 30.dp,
                )
            }

            if (sheetHeight != null) {
                BoxWithConstraints(
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxWidth(),
                ) {
                    if (nonEInkMode) {
                        val scrollState = rememberScrollState()
                        LaunchedEffect(selectedCategory) {
                            scrollState.scrollTo(0)
                        }
                        FontPageList(
                            pageItems = categoryFonts,
                            activeFontId = resolvedActiveFont.id,
                            preferredWeight = selection.weight,
                            rowHeight = 38.dp,
                            onSelectFont = { font ->
                                onSelect(selection.copy(fontId = font.id))
                            },
                            modifier = Modifier
                                .fillMaxSize()
                                .verticalScroll(scrollState),
                        )
                    } else {
                        val density = LocalDensity.current
                        val pagerReserveDp = computePagerBarReserveDp(density.fontScale)
                        val rowsPerPage = computeFontPickerRowsPerPage(
                            availableHeightDp = maxHeight.value,
                            pagerReserveDp = pagerReserveDp,
                            itemCount = categoryFonts.size,
                            targetRowHeightDp = 34f,
                        )
                        val totalPages = computePickerPageCount(categoryFonts.size, rowsPerPage)
                        var currentPage by remember(selectedCategory, rowsPerPage) {
                            val initialPage = if (!hasSwitchedCategory) {
                                val idx = categoryFonts.indexOfFirst { it.id == resolvedActiveFont.id }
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
                        val listHeightDp = if (totalPages > 1) {
                            (maxHeight.value - pagerReserveDp).coerceAtLeast(68f)
                        } else {
                            maxHeight.value
                        }
                        val hasDividerOnPage = computeUserBundledDividerIndex(pageItems) != null
                        val dividerDp = if (hasDividerOnPage) 1f else 0f
                        val rowHeight = minOf(
                            34f,
                            (listHeightDp - dividerDp).coerceAtLeast(60f) / rowsPerPage.toFloat(),
                        ).dp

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
                                    activeFontId = resolvedActiveFont.id,
                                    preferredWeight = selection.weight,
                                    rowHeight = rowHeight,
                                    onSelectFont = { font ->
                                        onSelect(selection.copy(fontId = font.id))
                                    },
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
            } else if (nonEInkMode) {
                val scrollState = rememberScrollState()
                LaunchedEffect(selectedCategory) {
                    scrollState.scrollTo(0)
                }
                FontPageList(
                    pageItems = categoryFonts,
                    activeFontId = resolvedActiveFont.id,
                    preferredWeight = selection.weight,
                    rowHeight = 36.dp,
                    onSelectFont = { font ->
                        onSelect(selection.copy(fontId = font.id))
                    },
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(max = 196.dp)
                        .verticalScroll(scrollState),
                )
            } else {
                val totalPages = computePickerPageCount(categoryFonts.size, COMPACT_PICKER_ROWS_PER_PAGE)
                var currentPage by remember(selectedCategory) {
                    val initialPage = if (!hasSwitchedCategory) {
                        val idx = categoryFonts.indexOfFirst { it.id == resolvedActiveFont.id }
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
                // Fixed 5-row height (+ 1.dp divider reserve) prevents sheet height jumps across pages
                val fixedRowsHeight = COMPACT_PICKER_ROW_HEIGHT * COMPACT_PICKER_ROWS_PER_PAGE + 1.dp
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
                        activeFontId = resolvedActiveFont.id,
                        preferredWeight = selection.weight,
                        rowHeight = COMPACT_PICKER_ROW_HEIGHT,
                        onSelectFont = { font ->
                            onSelect(selection.copy(fontId = font.id))
                        },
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
}

@Composable
private fun FontPickerHeaderRow(
    title: String,
    weight: EInkFontWeight,
    onBack: () -> Unit,
    onToggleWeight: (EInkFontWeight) -> Unit,
    headerHeight: Dp,
    toggleMinHeight: Dp,
    horizontalPadding: Dp,
    backTextStyle: androidx.compose.ui.text.TextStyle,
    showWeightToggle: Boolean = true,
) {
    val colors = EInkTheme.colors
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .defaultMinSize(minHeight = headerHeight)
            .background(colors.background)
            .padding(horizontal = horizontalPadding, vertical = 2.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        EInkBackButton(
            label = title,
            onClick = onBack,
            textStyle = backTextStyle,
            modifier = Modifier
                .weight(1f)
                .defaultMinSize(minHeight = toggleMinHeight),
        )
        if (showWeightToggle) {
            EInkSegmentedToggle(
                options = listOf(EInkFontWeight.REGULAR.shortLabel, EInkFontWeight.MEDIUM.shortLabel),
                selectedIndex = if (weight == EInkFontWeight.MEDIUM) 1 else 0,
                onSelect = { idx ->
                    onToggleWeight(if (idx == 1) EInkFontWeight.MEDIUM else EInkFontWeight.REGULAR)
                },
                minHeight = toggleMinHeight,
                horizontalPadding = 4.dp,
                maxLines = 1,
                textStyle = EInkTypography.caption,
                modifier = Modifier.width(92.dp),
            )
        }
    }
}

@Composable
private fun FontCategoryToggle(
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
    val colors = EInkTheme.colors
    val dividerIndex = computeUserBundledDividerIndex(pageItems)
    Column(
        modifier = modifier
            .fillMaxWidth()
            .background(colors.background),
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
    val previewFamily = rememberResolvedComposeFontFamily(
        family = font,
        preferredWeight = preferredWeight,
    )
    val previewWeight = resolvePreviewFontWeight(font, preferredWeight)
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .height(rowHeight)
            .background(colors.background)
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
                color = colors.ink,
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
                color = colors.ink,
                modifier = Modifier.size(15.dp),
            )
        } else {
            Spacer(modifier = Modifier.size(15.dp))
        }
    }
}

internal fun resolvePreviewFontWeight(
    font: EInkFontFamily,
    preferredWeight: EInkFontWeight,
): FontWeight = if (
    font.source is EInkFontSource.SystemSans &&
    preferredWeight == EInkFontWeight.MEDIUM &&
    font.supportsMedium
) {
    FontWeight.Medium
} else {
    FontWeight.Normal
}
