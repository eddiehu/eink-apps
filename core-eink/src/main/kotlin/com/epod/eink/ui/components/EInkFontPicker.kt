package com.epod.eink.ui.components

import android.net.Uri
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.PaddingValues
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
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.RectangleShape
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.zIndex
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.epod.eink.ui.font.EInkFontCatalog
import com.epod.eink.ui.font.EInkFontCategory
import com.epod.eink.ui.font.EInkFontFamily
import com.epod.eink.ui.font.EInkFontSelection
import com.epod.eink.ui.font.EInkFontSource
import com.epod.eink.ui.font.EInkFontWeight
import com.epod.eink.ui.font.EInkUiFontScale
import com.epod.eink.ui.font.rememberResolvedComposeFontFamily
import com.epod.eink.ui.theme.EInkTheme
import com.epod.eink.ui.theme.EInkTypography
import kotlin.math.ceil

internal const val UI_FONT_SAMPLE_TEXT = "The quick brown fox jumps over the lazy dog"
private const val ROW_SAMPLE_TEXT = "AaBb 123"
private const val COMPACT_PICKER_ROWS_PER_PAGE = 5
private const val COMPACT_PICKER_ROW_HEIGHT_DP = 32f
internal const val FONT_PICKER_WEIGHT_TOGGLE_BASE_WIDTH_DP = 92f
internal const val FONT_PICKER_THREE_WEIGHT_TOGGLE_BASE_WIDTH_DP = 144f
internal const val UI_FONT_SIZE_STEPPER_BASE_WIDTH_DP = 136f

/**
 * Wraps `ActivityResultContracts.OpenDocumentTree()` so Reader and Podcasts share the same
 * SAF folder-picker launcher lifecycle.
 */
@Composable
fun rememberCustomFontFolderLauncher(
    onSelectFolder: (Uri) -> Unit,
): () -> Unit {
    val currentOnSelect by rememberUpdatedState(onSelectFolder)
    val launcher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocumentTree(),
    ) { uri ->
        if (uri != null) {
            currentOnSelect(uri)
        }
    }
    return remember(launcher) { { launcher.launch(null) } }
}

fun formatCustomFontFolderSubtitle(
    folderName: String?,
    importedFamilyCount: Int,
): String? {
    val cleaned = folderName?.trim()?.takeIf { it.isNotEmpty() } ?: return null
    val safeCount = importedFamilyCount.coerceAtLeast(0)
    val noun = if (safeCount == 1) "font" else "fonts"
    return "$cleaned · $safeCount $noun"
}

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

internal fun computeUiFontSizeStepperWidthDp(fontScale: Float): Float {
    val safeScale = (fontScale.takeIf { it.isFinite() } ?: 1f).coerceIn(1f, 2.0f)
    return maxOf(UI_FONT_SIZE_STEPPER_BASE_WIDTH_DP, ceil(76f + 52f * safeScale))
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

fun formatReaderFontTitle(tabName: String): String {
    val cleaned = tabName.trim().ifEmpty { "Reading" }
    return "Font ($cleaned)"
}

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
    nonEInkMode: Boolean = EInkTheme.style.isTonal,
    uiFontScalePercent: Int = EInkUiFontScale.DEFAULT_PERCENT,
    onSelectUiFontScalePercent: ((Int) -> Unit)? = null,
    customFontFolderLabel: String? = null,
    isScanningCustomFonts: Boolean = false,
    onPickCustomFontFolder: (() -> Unit)? = null,
    onRescanCustomFontFolder: (() -> Unit)? = null,
    onClearCustomFontFolder: (() -> Unit)? = null,
) {
    val colors = EInkTheme.colors
    val style = EInkTheme.style
    val pickerState = rememberEInkPickerState()
    val trimmedFolderLabel = customFontFolderLabel?.trim()?.takeIf { it.isNotEmpty() }
    val barBackground = if (style.isTonal) colors.surface else colors.background
    val shadowTint = colors.shadowTint()
    val barShadowModifier = if (style.barShadowElevation > 0.dp) {
        Modifier
            .zIndex(1f)
            .shadow(
                elevation = style.barShadowElevation,
                shape = RectangleShape,
                clip = false,
                ambientColor = shadowTint,
                spotColor = shadowTint,
            )
    } else {
        Modifier
    }
    BackHandler(enabled = LocalEInkRouteActive.current, onBack = onBack)

    LaunchedEffect(trimmedFolderLabel) {
        if (trimmedFolderLabel == null && pickerState.activePicker?.id == "custom_font_folder") {
            pickerState.dismiss()
        }
    }

    val openFolderActionsOrPick: () -> Unit = {
        if (onPickCustomFontFolder != null) {
            if (trimmedFolderLabel == null) {
                onPickCustomFontFolder()
            } else {
                pickerState.toggle(
                    EInkActivePicker(
                        id = "custom_font_folder",
                        title = "FONT FOLDER",
                        items = listOf(
                            EInkPickerItem(key = "rescan", label = "Rescan Folder"),
                            EInkPickerItem(key = "change", label = "Change Folder"),
                            EInkPickerItem(key = "clear", label = "Clear Folder"),
                        ),
                        selectedIndex = -1,
                        minWidthDp = 176f,
                        onSelectIndex = { idx ->
                            when (idx) {
                                0 -> onRescanCustomFontFolder?.invoke()
                                1 -> onPickCustomFontFolder()
                                2 -> onClearCustomFontFolder?.invoke()
                            }
                        },
                    ),
                )
            }
        }
    }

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

    EInkPickerHost(
        pickerState = pickerState,
        modifier = modifier,
    ) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .background(colors.background),
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .then(barShadowModifier)
                    .background(barBackground),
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
                    trailingContent = if (onPickCustomFontFolder != null) {
                        {
                            val plusDescription = when {
                                isScanningCustomFonts -> "Scanning custom font folder"
                                trimmedFolderLabel != null -> "Custom font folder: $trimmedFolderLabel"
                                else -> "Add custom font folder"
                            }
                            EInkIconButton(
                                contentDescription = plusDescription,
                                onClick = openFolderActionsOrPick,
                                enabled = !isScanningCustomFonts,
                                buttonSize = 36.dp,
                                modifier = Modifier.eInkPickerAnchor("custom_font_folder"),
                            ) { fg ->
                                PlusGlyph(
                                    color = fg,
                                    modifier = Modifier.size(16.dp),
                                )
                            }
                        }
                    } else {
                        null
                    },
                )
                EInkDivider(thickness = style.barDividerWidth)
            }

            // Full pangram sample strip for active UI font (UI weight is determined by EInkTypography)
            val sampleFontFamily = rememberResolvedComposeFontFamily(
                family = resolvedActiveFont,
                preferredWeight = EInkFontWeight.REGULAR,
            )
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .background(colors.background)
                    .padding(horizontal = 14.dp, vertical = 8.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp),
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
                val folderStatusText = when {
                    isScanningCustomFonts -> "Scanning font folder\u2026"
                    trimmedFolderLabel != null -> "Folder: $trimmedFolderLabel"
                    else -> null
                }
                if (folderStatusText != null) {
                    BasicText(
                        text = folderStatusText,
                        style = EInkTypography.caption.copy(
                            color = colors.inkSecondary,
                            fontFeatureSettings = "tnum",
                        ),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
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
                    if (onSelectUiFontScalePercent != null) {
                        UiFontSizeStepperRow(
                            scalePercent = uiFontScalePercent,
                            onSelectScalePercent = onSelectUiFontScalePercent,
                        )
                    }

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

                    FontPickerCategoryList(
                        categoryFonts = categoryFonts,
                        selectedCategory = selectedCategory,
                        activeFontId = resolvedActiveFont.id,
                        hasSwitchedCategory = hasSwitchedCategory,
                        preferredWeight = EInkFontWeight.REGULAR,
                        nonEInkMode = nonEInkMode,
                        useViewportConstraints = true,
                        basePagedRowHeightDp = 38f,
                        baseScrollRowHeightDp = 40f,
                        minRowsPerPage = 3,
                        onSelectFont = { font ->
                            onSelect(EInkFontSelection(fontId = font.id, weight = EInkFontWeight.REGULAR))
                        },
                        modifier = Modifier
                            .weight(1f)
                            .fillMaxWidth(),
                        fillAvailableHeight = true,
                    )
                }
            }
        }
    }
}

internal fun availableCompactFontWeights(activeFont: EInkFontFamily): List<EInkFontWeight> = buildList(3) {
    add(EInkFontWeight.REGULAR)
    if (activeFont.supportsMedium) add(EInkFontWeight.MEDIUM)
    if (activeFont.supportsSemiBold) add(EInkFontWeight.SEMIBOLD)
}

internal fun shouldShowCompactFontWeightToggle(activeFont: EInkFontFamily): Boolean =
    availableCompactFontWeights(activeFont).size > 1

/**
 * Compact in-place Reader font picker sheet (`FormattingSheet -> FONT`), wrapping content height
 * up to [maxSheetHeight] so live reading text remains visible above.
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
    nonEInkMode: Boolean = EInkTheme.style.isTonal,
    maxSheetHeight: Dp? = null,
    hostedInSheet: Boolean = false,
) {
    val colors = EInkTheme.colors
    val style = EInkTheme.style
    val sheetShape = if (style.isTonal) RoundedCornerShape(topStart = 16.dp, topEnd = 16.dp) else RectangleShape
    val sheetBg = if (style.isTonal) colors.surfaceElevated else colors.surface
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
    BackHandler(enabled = LocalEInkRouteActive.current, onBack = onBack)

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

    val baseModifier = if (maxSheetHeight != null) {
        modifier
            .fillMaxWidth()
            .heightIn(max = maxSheetHeight)
    } else {
        modifier.fillMaxWidth()
    }
    val outerModifier = if (hostedInSheet) {
        baseModifier
    } else {
        baseModifier
            .then(sheetShadowModifier)
            .background(sheetBg, sheetShape)
    }

    Column(
        modifier = outerModifier,
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        if (style.isTonal) {
            EInkSheetHandle()
        } else {
            EInkDivider(thickness = style.barDividerWidth)
        }
        Column(
            modifier = Modifier
                .widthIn(max = 680.dp)
                .fillMaxWidth()
                .padding(horizontal = horizontalCutoutInset),
        ) {
            val weightOptions = availableCompactFontWeights(resolvedActiveFont)
            FontPickerHeaderRow(
                title = title,
                weight = resolvedActiveFont.effectiveWeight(selection.weight),
                weightOptions = weightOptions,
                showWeightToggle = weightOptions.size > 1,
                onBack = onBack,
                onToggleWeight = { nextWeight ->
                    onSelect(selection.copy(weight = nextWeight))
                },
                headerHeight = 36.dp,
                toggleMinHeight = 30.dp,
                horizontalPadding = if (weightOptions.size >= 3) 8.dp else 10.dp,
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

            if (maxSheetHeight != null) {
                FontPickerCategoryList(
                    categoryFonts = categoryFonts,
                    selectedCategory = selectedCategory,
                    activeFontId = resolvedActiveFont.id,
                    hasSwitchedCategory = hasSwitchedCategory,
                    preferredWeight = selection.weight,
                    nonEInkMode = nonEInkMode,
                    useViewportConstraints = true,
                    basePagedRowHeightDp = 34f,
                    baseScrollRowHeightDp = 38f,
                    minRowsPerPage = 1,
                    onSelectFont = { font ->
                        onSelect(selection.copy(fontId = font.id))
                    },
                    modifier = Modifier
                        .weight(1f, fill = false)
                        .fillMaxWidth(),
                    fillAvailableHeight = false,
                )
            } else {
                FontPickerCategoryList(
                    categoryFonts = categoryFonts,
                    selectedCategory = selectedCategory,
                    activeFontId = resolvedActiveFont.id,
                    hasSwitchedCategory = hasSwitchedCategory,
                    preferredWeight = selection.weight,
                    nonEInkMode = nonEInkMode,
                    useViewportConstraints = false,
                    basePagedRowHeightDp = COMPACT_PICKER_ROW_HEIGHT_DP,
                    baseScrollRowHeightDp = 36f,
                    minRowsPerPage = COMPACT_PICKER_ROWS_PER_PAGE,
                    onSelectFont = { font ->
                        onSelect(selection.copy(fontId = font.id))
                    },
                    unconstrainedScrollMaxHeight = 196.dp,
                    modifier = Modifier.fillMaxWidth(),
                    fillAvailableHeight = false,
                )
            }
        }
    }
}

@Composable
private fun FontPickerCategoryList(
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
private fun FontPickerHeaderRow(
    title: String,
    weight: EInkFontWeight,
    onBack: () -> Unit,
    onToggleWeight: (EInkFontWeight) -> Unit,
    headerHeight: Dp,
    toggleMinHeight: Dp,
    horizontalPadding: Dp,
    backTextStyle: androidx.compose.ui.text.TextStyle,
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
private fun UiFontSizeStepperRow(
    scalePercent: Int,
    onSelectScalePercent: (Int) -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = EInkTheme.colors
    val fontScale = LocalDensity.current.fontScale
    val normalizedPercent = EInkUiFontScale.normalizePercent(scalePercent)
    val stepperWidth = computeUiFontSizeStepperWidthDp(fontScale).dp

    Row(
        modifier = modifier
            .fillMaxWidth()
            .padding(start = 14.dp, end = 14.dp, top = 8.dp, bottom = 2.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        BasicText(
            text = "SIZE",
            style = EInkTypography.sectionLabel.copy(color = colors.inkSecondary),
            maxLines = 1,
            softWrap = false,
            modifier = Modifier.weight(1f),
        )
        Row(
            modifier = Modifier.width(stepperWidth),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            EInkButton(
                text = "-",
                contentDescription = "Decrease UI font size",
                enabled = normalizedPercent > EInkUiFontScale.MIN_PERCENT,
                onClick = { onSelectScalePercent(EInkUiFontScale.stepPercent(normalizedPercent, -1)) },
                minHeight = 32.dp,
                contentPadding = PaddingValues(horizontal = 6.dp, vertical = 3.dp),
                modifier = Modifier.defaultMinSize(minWidth = 34.dp),
            )
            BasicText(
                text = EInkUiFontScale.formatPercent(normalizedPercent),
                style = EInkTypography.button.copy(
                    color = colors.ink,
                    textAlign = TextAlign.Center,
                    fontFeatureSettings = "tnum",
                ),
                maxLines = 1,
                softWrap = false,
                modifier = Modifier.weight(1f),
            )
            EInkButton(
                text = "+",
                contentDescription = "Increase UI font size",
                enabled = normalizedPercent < EInkUiFontScale.MAX_PERCENT,
                onClick = { onSelectScalePercent(EInkUiFontScale.stepPercent(normalizedPercent, 1)) },
                minHeight = 32.dp,
                contentPadding = PaddingValues(horizontal = 6.dp, vertical = 3.dp),
                modifier = Modifier.defaultMinSize(minWidth = 34.dp),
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
