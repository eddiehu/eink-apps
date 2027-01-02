package com.epod.reader.ui.screens

import android.graphics.Bitmap
import androidx.compose.runtime.Immutable
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.epod.eink.system.MuditaDisplayMode
import com.epod.eink.ui.font.EInkFontFamily
import com.epod.eink.ui.font.EInkFontSelection
import com.epod.eink.ui.theme.NightModeSetting
import com.epod.reader.data.content.ViewerHighResImage
import com.epod.reader.data.db.BookStatus
import com.epod.reader.data.db.ReaderDocumentEntity
import com.epod.reader.data.prefs.ReadingPaceTracker
import com.epod.reader.engine.model.DisplayCutoutInsets
import com.epod.reader.engine.model.DocBlock
import com.epod.reader.engine.model.FootnoteDefinition
import com.epod.reader.engine.model.ImageAltText
import com.epod.reader.engine.model.PaginatedDocument
import com.epod.reader.engine.model.ParsedDocument
import com.epod.reader.engine.model.PublisherStyleOptions
import com.epod.reader.engine.model.ReaderFooterMetricMode
import com.epod.reader.engine.model.ReaderFormatting
import com.epod.reader.engine.xray.PageWordHit
import com.epod.reader.ui.state.ConfirmAction
import com.epod.reader.ui.state.PendingExternalShareEvent
import com.epod.reader.ui.state.ReaderImageLoadContext
import com.epod.reader.ui.state.ReaderReturnAnchor
import com.epod.reader.ui.state.ReaderShareSheetState
import com.epod.reader.ui.state.RemoteProgressSyncSheetState
import com.epod.reader.ui.state.WordLookupSheetState
import java.io.File

@Immutable
data class ReaderDocumentInputs(
    val doc: ReaderDocumentEntity? = null,
    val parsedDocument: ParsedDocument? = null,
    val paginatedDocument: PaginatedDocument? = null,
    val currentPage: Int = 0,
    val readerJumpSeq: Long = 0L,
    val isDownloading: Boolean = false,
    val isLoading: Boolean = false,
    val loadError: String? = null,
    val showFetchFullArticle: Boolean = false,
    val isFetchingFullArticle: Boolean = false,
    val cutoutInsets: DisplayCutoutInsets = DisplayCutoutInsets.ZERO,
    val supportsDualPane: Boolean = false,
    val isDualPane: Boolean = false,
    val canSharePublicLink: Boolean = false,
)

@Immutable
data class ReaderFormattingInputs(
    val formatting: ReaderFormatting = ReaderFormatting(),
    val footerMetricMode: ReaderFooterMetricMode = ReaderFooterMetricMode.PAGES_LEFT_IN_BOOK,
    val compactBookFooterShowClock: Boolean = false,
    val readingCharsPerMinute: Float = ReadingPaceTracker.DEFAULT_CHARS_PER_MINUTE,
    val nightModeSetting: NightModeSetting = NightModeSetting.OFF,
    val nonEInkMode: Boolean = false,
    val paginationEnabled: Boolean = false,
    val isScreenInteractive: Boolean = true,
    val readingFontSelection: EInkFontSelection = EInkFontSelection(
        fontId = formatting.fontId,
        weight = formatting.fontWeight,
        widthPercent = formatting.fontWidthPercent,
    ),
    val userFonts: List<EInkFontFamily> = emptyList(),
    val readingTabDisplayName: String = "Feed",
    val muditaDisplayMode: MuditaDisplayMode? = null,
    val hasBookStyleOverride: Boolean = false,
    val showFeedAutoFullText: Boolean = false,
    val feedAutoFullTextEnabled: Boolean = false,
    val feedAutoFullTextBusy: Boolean = false,
    val feedAutoFullTextSourceName: String = "",
    val onSetReadingFontSelection: (EInkFontSelection) -> Unit = {},
    val onSetFontSizeSp: (Int) -> Unit = {},
    val onSetLineHeightMultiplier: (Float) -> Unit = {},
    val onSetHorizontalMarginDp: (Int) -> Unit = {},
    val onSetVerticalMarginDp: (Int) -> Unit = {},
    val onSetJustified: (Boolean) -> Unit = {},
    val onSetDualPane: (Boolean) -> Unit = {},
    val onSetNightModeSetting: (NightModeSetting) -> Unit = {},
    val onSetPaginationEnabled: (Boolean) -> Unit = {},
    val onSetMuditaDisplayMode: ((MuditaDisplayMode) -> Unit)? = null,
    val onSetPublisherStyles: (PublisherStyleOptions) -> Unit = {},
    val onResetPublisherStyles: () -> Unit = {},
)

@Immutable
data class ReaderOverlayInputs(
    val showOverlay: Boolean = false,
    val showFormattingSheet: Boolean = false,
    val confirmAction: ConfirmAction = ConfirmAction.NONE,
    val selectedLinkUrl: String? = null,
    val shareSheetState: ReaderShareSheetState? = null,
    val pendingExternalShare: PendingExternalShareEvent? = null,
    val activeFootnote: FootnoteDefinition? = null,
    val activeFootnotePage: Int = 0,
    val activeTableBlockIndex: Int? = null,
    val activeTableTitle: String? = null,
    val activeTableColPage: Int = 0,
    val activeTableRowPage: Int = 0,
    val activeTablePinFirstColumn: Boolean = true,
    val activeImageBlockIndex: Int? = null,
    val activeImageTitle: String? = null,
    val activeImageColPage: Int = 0,
    val activeImageRowPage: Int = 0,
    val activeImageAlt: ImageAltText? = null,
    val wordLookupSheet: WordLookupSheetState? = null,
    val remoteProgressSyncSheet: RemoteProgressSyncSheetState? = null,
    val footnoteReturnAnchor: ReaderReturnAnchor? = null,
)

@Immutable
data class ReaderMediaAndChromeInputs(
    val peekInlineImageBitmap: (String) -> Bitmap? = { null },
    val loadInlineImageBitmap: suspend (String) -> Bitmap? = { null },
    val peekInlineImageRegionBitmap: (String, Int, Int, Int, Int, Int, Int, Int, Int) -> Bitmap? = { _, _, _, _, _, _, _, _, _ -> null },
    val loadInlineImageRegionBitmap: suspend (String, Int, Int, Int, Int, Int, Int, Int, Int) -> Bitmap? = { _, _, _, _, _, _, _, _, _ -> null },
    val peekViewerImageBitmap: (String) -> Bitmap? = peekInlineImageBitmap,
    val loadViewerImageBitmap: suspend (String) -> Bitmap? = loadInlineImageBitmap,
    val loadViewerHighResImage: suspend (DocBlock.ImageBlock) -> ViewerHighResImage? = { null },
    val loadAnimatedMediaFile: suspend (String, String?, String?) -> File? = { _, _, _ -> null },
    val imageLoadContext: ReaderImageLoadContext = ReaderImageLoadContext(),
    val toastMessage: String? = null,
    val overlayTopInset: Dp = 0.dp,
    val statusClockBatteryLabelOverride: String? = null,
)

@Immutable
data class ReaderActionCallbacks(
    val onViewportMeasured: (
        widthPx: Int,
        heightPx: Int,
        density: Float,
        scaledDensity: Float,
        footerReservePx: Int,
        cutoutInsets: DisplayCutoutInsets,
    ) -> Unit = { _, _, _, _, _, _ -> },
    val onPrevPage: () -> Unit = {},
    val onNextPage: () -> Unit = {},
    val onPrevChapter: () -> Unit = onPrevPage,
    val onNextChapter: () -> Unit = onNextPage,
    val onGoToPage: (Int) -> Unit = {},
    val onScrollPageChanged: (Int) -> Unit = {},
    val onToggleOverlay: () -> Unit = {},
    val onSetOverlayVisible: (Boolean) -> Unit = {},
    val onBack: () -> Unit = {},
    val onOpenToc: () -> Unit = {},
    val onOpenXRay: () -> Unit = {},
    val onToggleFormattingSheet: () -> Unit = {},
    val onOpenLinkActionSheet: (String) -> Unit = {},
    val onDismissLinkActionSheet: () -> Unit = {},
    val onOpenShareSheet: () -> Unit = {},
    val onDismissShareSheet: () -> Unit = {},
    val onShareActiveOriginalLink: () -> Unit = {},
    val onShareActivePublicLink: () -> Unit = {},
    val onRevokeActivePublicLink: () -> Unit = {},
    val onPublicShareLinkCopied: () -> Unit = {},
    val onConsumePendingExternalShare: (Long, Boolean) -> Unit = { _, _ -> },
    val onOpenFootnote: (String) -> Unit = {},
    val onDismissFootnote: () -> Unit = {},
    val onSetFootnotePage: (Int) -> Unit = {},
    val onSetFootnoteTotalPages: (Int) -> Unit = {},
    val onJumpToActiveFootnote: () -> Unit = {},
    val onOpenTableViewer: (Int) -> Unit = {},
    val onDismissTableViewer: () -> Unit = {},
    val onSetTableColPage: (Int) -> Unit = {},
    val onSetTableRowPage: (Int) -> Unit = {},
    val onToggleTablePinFirstColumn: () -> Unit = {},
    val onSetTableViewerPageBounds: (Int, Int) -> Unit = { _, _ -> },
    val onOpenImageViewer: (Int) -> Unit = {},
    val onDismissImageViewer: () -> Unit = {},
    val onSetImageColPage: (Int) -> Unit = {},
    val onSetImageRowPage: (Int) -> Unit = {},
    val onSetImageViewerPageBounds: (Int, Int) -> Unit = { _, _ -> },
    val onOpenImageAlt: ((ImageAltText) -> Unit)? = null,
    val onDismissImageAlt: (() -> Unit)? = null,
    val onBookWordLongPressed: (PageWordHit) -> Unit = {},
    val onExplainWordOnline: () -> Unit = {},
    val onDismissWordLookup: () -> Unit = {},
    val onJumpToRemoteProgress: () -> Unit = {},
    val onDismissRemoteProgressSyncSheet: () -> Unit = {},
    val onReturnFromFootnoteJump: () -> Unit = {},
    val onDismissFootnoteReturnAnchor: () -> Unit = {},
    val onJumpToBacklink: (Int, Int) -> Unit = { _, _ -> },
    val onSaveLinkToLater: (String) -> Unit = {},
    val onRequestConfirmAction: (ConfirmAction?) -> Unit = {},
    val onConfirmPendingAction: () -> Unit = {},
    val onCancelConfirmAction: () -> Unit = {},
    val onSaveFeedToLater: () -> Unit = {},
    val onMarkFeedUnseen: () -> Unit = {},
    val onToggleFavorite: () -> Unit = {},
    val onSetBookStatus: (BookStatus) -> Unit = {},
    val onRetryLoad: () -> Unit = {},
    val onCycleFooterMetricMode: () -> Unit = {},
    val onToggleCompactBookFooterShowClock: () -> Unit = {},
    val onFetchFullArticle: () -> Unit = {},
    val onSetFeedAutoFullText: (Boolean) -> Unit = {},
    val onDismissToast: () -> Unit = {},
    val onTopBarVisibleChanged: (Boolean) -> Unit = {},
)

@Immutable
internal data class ReaderHitSlopPx(
    val linkHorizontalPx: Float,
    val linkVerticalPx: Float,
    val footnoteHorizontalPx: Float,
    val footnoteVerticalPx: Float,
)

@Immutable
internal data class ReaderOverlaysMountedState(
    val isFormattingSheetMounted: Boolean,
    val isFootnoteSheetMounted: Boolean,
    val isTableModalMounted: Boolean,
    val isImageModalMounted: Boolean,
    val isWordLookupSheetMounted: Boolean,
    val isShareSheetMounted: Boolean,
    val isRemoteProgressSyncSheetMounted: Boolean,
    val onFootnoteSheetMountedChanged: (Boolean) -> Unit,
    val onTableModalMountedChanged: (Boolean) -> Unit,
    val onImageModalMountedChanged: (Boolean) -> Unit,
    val onWordLookupSheetMountedChanged: (Boolean) -> Unit,
    val onShareSheetMountedChanged: (Boolean) -> Unit,
    val onRemoteProgressSyncSheetMountedChanged: (Boolean) -> Unit,
)
