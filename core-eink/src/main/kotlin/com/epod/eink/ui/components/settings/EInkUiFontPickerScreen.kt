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
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.RectangleShape
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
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

internal const val UI_FONT_SAMPLE_TEXT = "The quick brown fox jumps over the lazy dog"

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
    appliedHorizontalCutoutDp: Dp = 0.dp,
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

    EInkPickerHost(
        pickerState = pickerState,
        modifier = modifier,
    ) {
        BoxWithConstraints(
            modifier = Modifier
                .fillMaxSize()
                .background(colors.background),
        ) {
            val screenPadding = rememberResponsiveScreenPadding(
                viewportWidthDp = maxWidth,
                appliedHorizontalCutoutDp = appliedHorizontalCutoutDp,
                baseRowPaddingDp = 14.dp,
            )
            val uiSpacing = rememberResponsiveUiSpacing(viewportWidthDp = maxWidth)
            val bodyRowHorizPad = if (uiSpacing.isExpanded) uiSpacing.sheetHorizontalPaddingDp else 14.dp

            Column(
                modifier = Modifier.fillMaxSize(),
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
                        headerHeight = if (uiSpacing.isExpanded) uiSpacing.barMinHeightDp else 44.dp,
                        minContentHeight = if (uiSpacing.isExpanded) 36.dp else 30.dp,
                        horizontalPadding = screenPadding.topBarHorizontalDp,
                        verticalPadding = if (uiSpacing.isExpanded) 8.dp else 4.dp,
                        itemSpacing = uiSpacing.buttonSpacingDp,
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
                        .padding(
                            horizontal = screenPadding.rowHorizontalDp,
                            vertical = if (uiSpacing.isExpanded) 12.dp else 8.dp,
                        ),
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
                        val activeWidthRange = resolvedActiveFont.widthRange
                        val renderWidthControl: @Composable (androidx.compose.ui.unit.Dp) -> Unit = { minHeight ->
                            FontWidthAxisControl(
                                widthRange = activeWidthRange,
                                selection = selection,
                                onSelect = onSelect,
                                minHeight = minHeight,
                            )
                        }

                        if (onSelectUiFontScalePercent != null) {
                            val normalizedScalePercent = EInkUiFontScale.normalizePercent(uiFontScalePercent)
                            FontPickerAxisRow(
                                leftLabel = "SIZE",
                                rightLabel = "WIDTH",
                                baseControlMinHeightDp = if (uiSpacing.isExpanded) 36f else 32f,
                                horizontalPadding = bodyRowHorizPad,
                                verticalPadding = if (uiSpacing.isExpanded) 10.dp else 6.dp,
                                leftControl = { minHeight ->
                                    FontCompactPercentStepper(
                                        valueText = EInkUiFontScale.formatPercent(normalizedScalePercent),
                                        decrementContentDescription = "Decrease UI font size",
                                        incrementContentDescription = "Increase UI font size",
                                        canDecrement = normalizedScalePercent > EInkUiFontScale.MIN_PERCENT,
                                        canIncrement = normalizedScalePercent < EInkUiFontScale.MAX_PERCENT,
                                        onDecrement = {
                                            onSelectUiFontScalePercent(
                                                EInkUiFontScale.stepPercent(normalizedScalePercent, -1),
                                            )
                                        },
                                        onIncrement = {
                                            onSelectUiFontScalePercent(
                                                EInkUiFontScale.stepPercent(normalizedScalePercent, 1),
                                            )
                                        },
                                        minHeight = minHeight,
                                    )
                                },
                                rightControl = renderWidthControl,
                            )
                        } else {
                            val fontScale = LocalDensity.current.fontScale
                            val slotMinHeight = computeAxisControlMinHeightDp(
                                if (uiSpacing.isExpanded) 36f else 32f,
                                fontScale,
                            ).dp
                            val controlMaxWidth = computeFontPickerAxisControlMaxWidthDp(fontScale).dp
                            FontPickerAxisColumn(
                                label = "WIDTH",
                                minHeight = slotMinHeight,
                                modifier = Modifier
                                    .padding(
                                        horizontal = bodyRowHorizPad,
                                        vertical = if (uiSpacing.isExpanded) 10.dp else 6.dp,
                                    )
                                    .widthIn(max = controlMaxWidth)
                                    .fillMaxWidth(),
                                control = renderWidthControl,
                            )
                        }
                        EInkDivider(thickness = 1.dp)

                        FontPickerGroupedList(
                            userFonts = userFonts,
                            activeFontId = resolvedActiveFont.id,
                            preferredWeight = EInkFontWeight.REGULAR,
                            preferredWidthPercent = selection.widthPercent,
                            nonEInkMode = nonEInkMode,
                            useViewportConstraints = true,
                            basePagedRowHeightDp = 38f,
                            baseScrollRowHeightDp = 40f,
                            minRowsPerPage = 3,
                            rowHorizontalPadding = bodyRowHorizPad,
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
}
