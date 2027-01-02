package com.epod.reader.ui.screens

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.epod.eink.ui.components.BackArrowGlyph
import com.epod.eink.ui.components.CheckmarkGlyph
import com.epod.eink.ui.components.EInkActivePicker
import com.epod.eink.ui.components.EInkButton
import com.epod.eink.ui.components.EInkDivider
import com.epod.eink.ui.components.EInkIconButton
import com.epod.eink.ui.components.EInkPickerItem
import com.epod.eink.ui.components.EInkSelectButton
import com.epod.eink.ui.components.LocalEInkPickerState
import com.epod.eink.ui.components.eInkClickable
import com.epod.eink.ui.components.rememberResponsiveUiSpacing
import com.epod.eink.ui.theme.EInkTheme
import com.epod.eink.ui.theme.EInkTypography
import com.epod.reader.backends.common.resolveExternalHttpUrl
import com.epod.reader.backends.model.BackendCapabilities
import com.epod.reader.data.db.BookStatus
import com.epod.reader.data.db.ReaderDocumentEntity
import com.epod.reader.ui.state.ConfirmAction
import com.epod.reader.ui.components.BookmarkGlyph
import com.epod.reader.ui.components.EyeOffGlyph
import com.epod.reader.ui.components.HeartGlyph
import com.epod.reader.ui.components.ShareGlyph
import com.epod.reader.ui.components.TocListGlyph
import com.epod.reader.ui.components.XRayGlyph

internal const val READER_TOP_BAR_BUTTON_SIZE_DP = 36

internal fun shouldShowFetchFullArticle(
    doc: ReaderDocumentEntity?,
    capabilities: BackendCapabilities,
): Boolean = doc != null &&
    !doc.isBook &&
    capabilities.supportsManualFullTextFetch

internal fun resolveShareableArticleUrl(
    doc: ReaderDocumentEntity?,
): String? = if (doc != null && !doc.isBook) {
    resolveExternalHttpUrl(doc.sourceUrl)
} else {
    null
}

internal fun countReaderTopBarActions(
    hasToc: Boolean,
    isFeedDoc: Boolean,
    isBook: Boolean,
    showShare: Boolean = false,
): Int {
    var count = 2 // "Aa" + Heart
    if (hasToc) count++
    if (isBook) count++ // X-Ray
    if (isFeedDoc) {
        count += 2 // Save to Later + Mark Unseen
    } else {
        count += 1 // BookStatus or Archive/Move-to-Later
    }
    if (!isBook && showShare) {
        count++
    }
    return count
}

internal data class ReaderTopBarLayoutMetrics(
    val horizontalPaddingDp: Int,
    val verticalPaddingDp: Int,
    val backSpacerWidthDp: Int,
    val buttonSizeDp: Int,
    val buttonSpacingDp: Int,
)

internal fun resolveReaderTopBarActionSpacingDp(
    visibleActionCount: Int,
    isExpanded: Boolean = false,
): Int = when {
    isExpanded -> 12
    visibleActionCount >= 5 -> 4
    else -> 8
}

internal fun resolveReaderTopBarLayoutMetrics(
    visibleActionCount: Int,
    isBookDoc: Boolean,
    isExpanded: Boolean = false,
): ReaderTopBarLayoutMetrics {
    if (isExpanded) {
        return ReaderTopBarLayoutMetrics(
            horizontalPaddingDp = 28,
            verticalPaddingDp = 10,
            backSpacerWidthDp = 12,
            buttonSizeDp = 40,
            buttonSpacingDp = resolveReaderTopBarActionSpacingDp(visibleActionCount, isExpanded = true),
        )
    }
    val isCompactBookBar = isBookDoc && visibleActionCount >= 5
    return ReaderTopBarLayoutMetrics(
        horizontalPaddingDp = if (isCompactBookBar) 6 else 10,
        verticalPaddingDp = 6,
        backSpacerWidthDp = if (isCompactBookBar) 2 else 6,
        buttonSizeDp = READER_TOP_BAR_BUTTON_SIZE_DP,
        buttonSpacingDp = resolveReaderTopBarActionSpacingDp(visibleActionCount, isExpanded = false),
    )
}

@Composable
internal fun ReaderTopOverlayBar(
    doc: ReaderDocumentEntity?,
    hasToc: Boolean,
    showFormattingSheet: Boolean,
    confirmAction: ConfirmAction,
    horizontalCutoutInset: Dp = 0.dp,
    showBottomDivider: Boolean = true,
    onBack: () -> Unit,
    onOpenToc: () -> Unit = {},
    onOpenXRay: () -> Unit = {},
    onToggleFormatting: () -> Unit = {},
    onRequestConfirm: () -> Unit = {},
    onConfirm: () -> Unit = {},
    onCancel: () -> Unit = {},
    onSaveFeedToLater: () -> Unit = {},
    onMarkFeedUnseen: () -> Unit = {},
    onToggleFavorite: () -> Unit = {},
    onOpenBookStatusPicker: () -> Unit = {},
    onSetBookStatus: (BookStatus) -> Unit = {},
    onShare: (() -> Unit)? = null,
) {
    val colors = EInkTheme.colors
    val style = EInkTheme.style
    val barBackground = if (showBottomDivider) colors.surface else colors.background
    val isFeedDoc = doc?.isFeed == true
    val isBookDoc = doc?.isBook == true
    val showShareButton = doc != null && !isBookDoc && onShare != null
    val visibleActionCount = countReaderTopBarActions(
        hasToc = hasToc,
        isFeedDoc = isFeedDoc,
        isBook = isBookDoc,
        showShare = showShareButton,
    )
    BoxWithConstraints(modifier = Modifier.fillMaxWidth()) {
        val uiSpacing = rememberResponsiveUiSpacing(viewportWidthDp = maxWidth)
        val metrics = resolveReaderTopBarLayoutMetrics(
            visibleActionCount = visibleActionCount,
            isBookDoc = isBookDoc,
            isExpanded = uiSpacing.isExpanded,
        )
        val buttonSize = metrics.buttonSizeDp.dp
        val barHorizPad = metrics.horizontalPaddingDp.dp
        val barVertPad = metrics.verticalPaddingDp.dp
        val backSpacerWidth = metrics.backSpacerWidthDp.dp
        val minRowContentHeightDp = maxOf(
            buttonSize,
            with(LocalDensity.current) { EInkTypography.headerTitle.lineHeight.toDp() },
        )
        val buttonSpacing = metrics.buttonSpacingDp.dp
        val confirmHorizPad = if (uiSpacing.isExpanded) barHorizPad else 10.dp
        val confirmSpacing = if (uiSpacing.isExpanded) 12.dp else 8.dp

        Column(modifier = Modifier.fillMaxWidth()) {
            if (!isFeedDoc && confirmAction != ConfirmAction.NONE && doc != null) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .defaultMinSize(minHeight = minRowContentHeightDp + barVertPad * 2)
                        .background(barBackground)
                        .padding(horizontal = confirmHorizPad + horizontalCutoutInset, vertical = barVertPad),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(confirmSpacing),
                ) {
                    val buttonTextStyle = EInkTypography.caption.copy(fontWeight = FontWeight.Bold)
                    val buttonPadding = PaddingValues(horizontal = 12.dp, vertical = 4.dp)
                    BasicText(
                        text = confirmPromptLabel(doc, confirmAction),
                        style = EInkTypography.headerTitle.copy(color = colors.ink),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier
                            .padding(start = 2.dp)
                            .weight(1f),
                    )
                    EInkButton(
                        text = "Yes",
                        onClick = onConfirm,
                        filled = true,
                        minHeight = buttonSize,
                        contentPadding = buttonPadding,
                        textStyle = buttonTextStyle,
                        modifier = Modifier.defaultMinSize(minWidth = 56.dp),
                    )
                    EInkButton(
                        text = "No",
                        onClick = onCancel,
                        filled = false,
                        minHeight = buttonSize,
                        contentPadding = buttonPadding,
                        textStyle = buttonTextStyle,
                        modifier = Modifier.defaultMinSize(minWidth = 56.dp),
                    )
                }
            } else {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .defaultMinSize(minHeight = minRowContentHeightDp + barVertPad * 2)
                        .background(barBackground)
                        .padding(horizontal = barHorizPad + horizontalCutoutInset, vertical = barVertPad),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Box(
                        modifier = Modifier
                            .size(buttonSize)
                            .eInkClickable(
                                contentDescription = "Back",
                                onClick = onBack,
                            ),
                        contentAlignment = Alignment.Center,
                    ) {
                        BackArrowGlyph(
                            color = colors.ink,
                            modifier = Modifier.size(16.dp),
                        )
                    }
                    Spacer(modifier = Modifier.width(backSpacerWidth))
                    Row(
                        modifier = Modifier.weight(1f),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(buttonSpacing, Alignment.End),
                    ) {
                        if (hasToc) {
                            EInkIconButton(
                                contentDescription = "Table of contents",
                                onClick = onOpenToc,
                                buttonSize = buttonSize,
                                modifier = Modifier.size(buttonSize),
                            ) { fgColor ->
                                TocListGlyph(
                                    color = fgColor,
                                    modifier = Modifier.size(16.dp),
                                )
                            }
                        }
                        if (isBookDoc) {
                            EInkIconButton(
                                contentDescription = "AI X-Ray",
                                onClick = onOpenXRay,
                                buttonSize = buttonSize,
                                modifier = Modifier.size(buttonSize),
                            ) { fgColor ->
                                XRayGlyph(
                                    color = fgColor,
                                    modifier = Modifier.size(16.dp),
                                )
                            }
                        }
                        val aaContentPadding = if (LocalDensity.current.fontScale > 1.05f) {
                            PaddingValues(horizontal = 6.dp, vertical = 2.dp)
                        } else {
                            PaddingValues(0.dp)
                        }
                        EInkButton(
                            text = "Aa",
                            contentDescription = "Formatting options",
                            onClick = onToggleFormatting,
                            filled = showFormattingSheet,
                            minHeight = buttonSize,
                            contentPadding = aaContentPadding,
                            textStyle = EInkTypography.button.copy(fontWeight = FontWeight.Bold),
                            modifier = Modifier.defaultMinSize(minWidth = buttonSize, minHeight = buttonSize),
                        )
                        EInkIconButton(
                            contentDescription = if (doc?.isFavorite == true) "Remove from favorites" else "Add to favorites",
                            onClick = onToggleFavorite,
                            enabled = doc != null,
                            buttonSize = buttonSize,
                            modifier = Modifier.size(buttonSize),
                        ) { fgColor ->
                            HeartGlyph(
                                filled = doc?.isFavorite == true,
                                color = if (doc?.isFavorite == true) colors.accent else fgColor,
                                modifier = Modifier.size(16.dp),
                            )
                        }
                        if (isFeedDoc) {
                            val isSavedToLater = doc?.isSavedToLater == true
                            EInkIconButton(
                                contentDescription = if (isSavedToLater) "Saved" else "Save",
                                onClick = onSaveFeedToLater,
                                buttonSize = buttonSize,
                                modifier = Modifier.size(buttonSize),
                            ) { fgColor ->
                                BookmarkGlyph(
                                    filled = isSavedToLater,
                                    color = if (isSavedToLater) colors.accent else fgColor,
                                    modifier = Modifier.size(16.dp),
                                )
                            }
                            EInkIconButton(
                                contentDescription = "Mark Unread",
                                onClick = onMarkFeedUnseen,
                                buttonSize = buttonSize,
                                modifier = Modifier.size(buttonSize),
                            ) { fgColor ->
                                EyeOffGlyph(
                                    color = fgColor,
                                    modifier = Modifier.size(16.dp),
                                )
                            }
                        } else if (doc?.isBook == true) {
                            val pickerState = LocalEInkPickerState.current
                            val currentStatus = doc.resolvedBookStatus
                            val pickerId = "reader_book_status"
                            val isOpen = pickerState?.activePicker?.id == pickerId
                            EInkSelectButton(
                                selectedLabel = currentStatus.shortLabel,
                                isOpen = isOpen,
                                minHeight = buttonSize,
                                textStyle = EInkTypography.caption.copy(fontWeight = FontWeight.Bold),
                                pickerId = pickerId,
                                contentDescription = "Book status: ${currentStatus.label}",
                                modifier = Modifier.weight(1f, fill = false),
                                onClick = {
                                    if (!isOpen) {
                                        onOpenBookStatusPicker()
                                    }
                                    val statuses = BookStatus.entries
                                    pickerState?.toggle(
                                        EInkActivePicker(
                                            id = pickerId,
                                            title = "Book Status",
                                            items = statuses.map { status ->
                                                EInkPickerItem(
                                                    key = status.name,
                                                    label = status.label,
                                                    trailingSampleText = "",
                                                )
                                            },
                                            selectedIndex = statuses.indexOf(currentStatus).coerceAtLeast(0),
                                            columns = 1,
                                            pageSize = statuses.size,
                                            onSelectIndex = { idx ->
                                                statuses.getOrNull(idx)?.let(onSetBookStatus)
                                            },
                                        ),
                                    )
                                },
                            )
                        } else {
                            EInkIconButton(
                                contentDescription = when {
                                    doc?.isArchived == true -> "Move article to Saved"
                                    else -> "Archive article"
                                },
                                onClick = onRequestConfirm,
                                enabled = doc != null,
                                buttonSize = buttonSize,
                                modifier = Modifier.size(buttonSize),
                            ) { fgColor ->
                                if (doc?.isArchived == true) {
                                    BookmarkGlyph(
                                        color = fgColor,
                                        modifier = Modifier.size(16.dp),
                                    )
                                } else {
                                    CheckmarkGlyph(
                                        color = fgColor,
                                        modifier = Modifier.size(16.dp),
                                    )
                                }
                            }
                        }
                        if (showShareButton) {
                            EInkIconButton(
                                contentDescription = "Share article",
                                onClick = { onShare?.invoke() },
                                buttonSize = buttonSize,
                                modifier = Modifier.size(buttonSize),
                            ) { fgColor ->
                                ShareGlyph(
                                    color = fgColor,
                                    modifier = Modifier.size(16.dp),
                                )
                            }
                        }
                    }
                }
            }
            if (showBottomDivider) {
                EInkDivider(thickness = style.barDividerWidth)
            } else {
                Spacer(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(style.barDividerWidth)
                        .background(colors.background),
                )
            }
        }
    }
}

private fun confirmPromptLabel(
    doc: ReaderDocumentEntity,
    action: ConfirmAction,
): String = when (action) {
    ConfirmAction.ARCHIVE_ARTICLE -> "Archive?"
    ConfirmAction.MOVE_TO_LATER -> "Move to Saved?"
    ConfirmAction.FINISH_BOOK -> "Mark Finished?"
    ConfirmAction.READ_BOOK_AGAIN -> "Read Again?"
    ConfirmAction.NONE -> when {
        doc.isDoneBook -> "Read Again?"
        doc.isBook -> "Mark Finished?"
        doc.isArchived -> "Move to Saved?"
        else -> "Archive?"
    }
}
