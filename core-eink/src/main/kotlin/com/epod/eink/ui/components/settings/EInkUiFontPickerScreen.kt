package com.epod.eink.ui.components

import android.net.Uri
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.RectangleShape
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.zIndex
import com.epod.eink.ui.font.EInkFontCatalog
import com.epod.eink.ui.font.EInkFontFamily
import com.epod.eink.ui.font.EInkFontSelection
import com.epod.eink.ui.font.EInkFontWeight
import com.epod.eink.ui.font.EInkUiFontScale
import com.epod.eink.ui.font.rememberResolvedComposeFontFamily
import com.epod.eink.ui.theme.EInkTheme
import com.epod.eink.ui.theme.EInkTypography
import kotlin.math.ceil

internal const val UI_FONT_SAMPLE_TEXT = "The quick brown fox jumps over the lazy dog"
internal const val UI_FONT_SIZE_STEPPER_BASE_WIDTH_DP = 136f

/**
 * Wraps `ActivityResultContracts.OpenDocumentTree()` so Reader, Podcasts, and Camera share the same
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

internal fun computeUiFontSizeStepperWidthDp(fontScale: Float): Float {
    val safeScale = (fontScale.takeIf { it.isFinite() } ?: 1f).coerceIn(1f, 2.0f)
    return maxOf(UI_FONT_SIZE_STEPPER_BASE_WIDTH_DP, ceil(76f + 52f * safeScale))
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
        EInkFontCatalog.resolveSelectableOrFallback(
            fontId = selection.fontId,
            userFonts = userFonts,
            fallbackId = fallbackId,
        )
    }
    var selectedCategory by remember {
        mutableStateOf(EInkFontCatalog.selectableCategoryFor(resolvedActiveFont))
    }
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
                    onBack = onBack,
                    headerHeight = 44.dp,
                    minContentHeight = 30.dp,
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
                preferredWidthPercent = selection.widthPercent,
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
                    val activeWidthRange = resolvedActiveFont.widthRange
                    if (activeWidthRange != null) {
                        FontWidthStepperRow(
                            widthRange = activeWidthRange,
                            widthPercent = selection.widthPercent,
                            onSelectWidthPercent = { nextWidth ->
                                onSelect(selection.copy(widthPercent = nextWidth))
                            },
                            minHeight = 32.dp,
                            modifier = Modifier.padding(
                                start = 14.dp,
                                end = 14.dp,
                                top = if (onSelectUiFontScalePercent != null) 4.dp else 8.dp,
                                bottom = 2.dp,
                            ),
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
                            modifier = Modifier.fillMaxWidth(),
                        )
                    }

                    FontPickerCategoryList(
                        categoryFonts = categoryFonts,
                        selectedCategory = selectedCategory,
                        activeFontId = resolvedActiveFont.id,
                        hasSwitchedCategory = hasSwitchedCategory,
                        preferredWeight = EInkFontWeight.REGULAR,
                        preferredWidthPercent = selection.widthPercent,
                        nonEInkMode = nonEInkMode,
                        useViewportConstraints = true,
                        basePagedRowHeightDp = 38f,
                        baseScrollRowHeightDp = 40f,
                        minRowsPerPage = 3,
                        onSelectFont = { font ->
                            onSelect(selection.copy(fontId = font.id, weight = EInkFontWeight.REGULAR))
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
