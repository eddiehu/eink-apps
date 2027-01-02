package com.epod.reader.ui.screens

import android.content.Context
import android.graphics.Bitmap
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.NonRestartableComposable
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.RectangleShape
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.invisibleToUser
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.epod.eink.system.MuditaDisplayMode
import com.epod.eink.ui.components.EInkAnimatedBottomSheet
import com.epod.eink.ui.components.EInkCollapsibleChromeLayout
import com.epod.eink.ui.components.EInkPickerHost
import com.epod.eink.ui.components.LocalKompaktViewportSpec
import com.epod.eink.ui.components.rememberEInkPickerState
import com.epod.eink.ui.components.rememberEInkScrollBarCollapseState
import com.epod.eink.ui.font.EInkFontFamily
import com.epod.eink.ui.font.EInkFontSelection
import com.epod.eink.ui.theme.EInkTheme
import com.epod.eink.ui.theme.LocalEInkAnimationsEnabled
import com.epod.eink.ui.theme.NightModeSetting
import com.epod.reader.data.db.BookStatus
import com.epod.reader.data.db.ReaderDocumentEntity
import com.epod.reader.data.prefs.ReadingPaceTracker
import com.epod.reader.data.content.ViewerHighResImage
import com.epod.reader.engine.model.DisplayCutoutInsets
import com.epod.reader.engine.model.DocBlock
import com.epod.reader.engine.model.FootnoteDefinition
import com.epod.reader.engine.model.ImageAltText
import com.epod.reader.engine.layout.PARAGRAPH_GAP_EM
import com.epod.reader.engine.xray.PageWordHit
import com.epod.reader.engine.model.PaginatedDocument
import com.epod.reader.engine.model.ParsedDocument
import com.epod.reader.engine.model.PublisherStyleOptions
import com.epod.reader.engine.model.ReaderFooterMetricMode
import com.epod.reader.engine.model.ReaderFormatting
import com.epod.reader.ui.ConfirmAction
import com.epod.reader.ui.PendingExternalShareEvent
import com.epod.reader.ui.ReaderImageLoadContext
import com.epod.reader.ui.ReaderReturnAnchor
import com.epod.reader.ui.ReaderShareSheetState
import com.epod.reader.ui.RemoteProgressSyncSheetState
import com.epod.reader.ui.WordLookupSheetState
import com.epod.reader.ui.components.canResolveHttpViewIntent
import com.epod.reader.ui.components.tryShareArticleUrl
import java.io.File
import kotlin.math.roundToInt

@Immutable
private data class ReaderDocumentInputs(
    val doc: ReaderDocumentEntity?,
    val parsedDocument: ParsedDocument?,
    val paginatedDocument: PaginatedDocument?,
    val currentPage: Int,
    val readerJumpSeq: Long,
    val isDownloading: Boolean,
    val isLoading: Boolean,
    val loadError: String?,
    val showFetchFullArticle: Boolean,
    val isFetchingFullArticle: Boolean,
    val cutoutInsets: DisplayCutoutInsets,
    val supportsDualPane: Boolean,
    val isDualPane: Boolean,
    val canSharePublicLink: Boolean = false,
)

@Immutable
private data class ReaderFormattingInputs(
    val formatting: ReaderFormatting,
    val footerMetricMode: ReaderFooterMetricMode,
    val compactBookFooterShowClock: Boolean,
    val readingCharsPerMinute: Float,
    val nightModeSetting: NightModeSetting,
    val nonEInkMode: Boolean,
    val paginationEnabled: Boolean,
    val isScreenInteractive: Boolean,
    val readingFontSelection: EInkFontSelection,
    val userFonts: List<EInkFontFamily>,
    val readingTabDisplayName: String,
    val muditaDisplayMode: MuditaDisplayMode?,
    val hasBookStyleOverride: Boolean,
    val showFeedAutoFullText: Boolean,
    val feedAutoFullTextEnabled: Boolean,
    val feedAutoFullTextBusy: Boolean,
    val feedAutoFullTextSourceName: String,
    val onSetReadingFontSelection: (EInkFontSelection) -> Unit,
    val onSetFontSizeSp: (Int) -> Unit,
    val onSetLineHeightMultiplier: (Float) -> Unit,
    val onSetHorizontalMarginDp: (Int) -> Unit,
    val onSetVerticalMarginDp: (Int) -> Unit,
    val onSetJustified: (Boolean) -> Unit,
    val onSetDualPane: (Boolean) -> Unit,
    val onSetNightModeSetting: (NightModeSetting) -> Unit,
    val onSetPaginationEnabled: (Boolean) -> Unit,
    val onSetMuditaDisplayMode: ((MuditaDisplayMode) -> Unit)?,
    val onSetPublisherStyles: (PublisherStyleOptions) -> Unit,
    val onResetPublisherStyles: () -> Unit,
)

@Immutable
private data class ReaderOverlayInputs(
    val showOverlay: Boolean,
    val showFormattingSheet: Boolean,
    val confirmAction: ConfirmAction,
    val selectedLinkUrl: String?,
    val shareSheetState: ReaderShareSheetState?,
    val pendingExternalShare: PendingExternalShareEvent?,
    val activeFootnote: FootnoteDefinition?,
    val activeFootnotePage: Int,
    val activeTableBlockIndex: Int?,
    val activeTableTitle: String?,
    val activeTableColPage: Int,
    val activeTableRowPage: Int,
    val activeTablePinFirstColumn: Boolean,
    val activeImageBlockIndex: Int?,
    val activeImageTitle: String?,
    val activeImageColPage: Int,
    val activeImageRowPage: Int,
    val activeImageAlt: ImageAltText?,
    val wordLookupSheet: WordLookupSheetState?,
    val remoteProgressSyncSheet: RemoteProgressSyncSheetState?,
    val footnoteReturnAnchor: ReaderReturnAnchor?,
)

@Immutable
private data class ReaderMediaAndChromeInputs(
    val peekInlineImageBitmap: (String) -> Bitmap?,
    val loadInlineImageBitmap: suspend (String) -> Bitmap?,
    val peekInlineImageRegionBitmap: (String, Int, Int, Int, Int, Int, Int, Int, Int) -> Bitmap?,
    val loadInlineImageRegionBitmap: suspend (String, Int, Int, Int, Int, Int, Int, Int, Int) -> Bitmap?,
    val peekViewerImageBitmap: (String) -> Bitmap? = peekInlineImageBitmap,
    val loadViewerImageBitmap: suspend (String) -> Bitmap? = loadInlineImageBitmap,
    val loadViewerHighResImage: suspend (DocBlock.ImageBlock) -> ViewerHighResImage? = { null },
    val loadAnimatedMediaFile: suspend (String, String?, String?) -> File?,
    val imageLoadContext: ReaderImageLoadContext = ReaderImageLoadContext(),
    val toastMessage: String?,
    val overlayTopInset: Dp,
    val statusClockBatteryLabelOverride: String?,
)

@Immutable
private data class ReaderActionCallbacks(
    val onViewportMeasured: (
        widthPx: Int,
        heightPx: Int,
        density: Float,
        scaledDensity: Float,
        footerReservePx: Int,
        cutoutInsets: DisplayCutoutInsets,
    ) -> Unit,
    val onPrevPage: () -> Unit,
    val onNextPage: () -> Unit,
    val onPrevChapter: () -> Unit,
    val onNextChapter: () -> Unit,
    val onGoToPage: (Int) -> Unit,
    val onScrollPageChanged: (Int) -> Unit,
    val onToggleOverlay: () -> Unit,
    val onSetOverlayVisible: (Boolean) -> Unit,
    val onBack: () -> Unit,
    val onOpenToc: () -> Unit,
    val onOpenXRay: () -> Unit,
    val onToggleFormattingSheet: () -> Unit,
    val onOpenLinkActionSheet: (String) -> Unit,
    val onDismissLinkActionSheet: () -> Unit,
    val onOpenShareSheet: () -> Unit,
    val onDismissShareSheet: () -> Unit,
    val onShareActiveOriginalLink: () -> Unit,
    val onShareActivePublicLink: () -> Unit,
    val onRevokeActivePublicLink: () -> Unit,
    val onPublicShareLinkCopied: () -> Unit,
    val onConsumePendingExternalShare: (Long, Boolean) -> Unit,
    val onOpenFootnote: (String) -> Unit,
    val onDismissFootnote: () -> Unit,
    val onSetFootnotePage: (Int) -> Unit,
    val onSetFootnoteTotalPages: (Int) -> Unit,
    val onJumpToActiveFootnote: () -> Unit,
    val onOpenTableViewer: (Int) -> Unit,
    val onDismissTableViewer: () -> Unit,
    val onSetTableColPage: (Int) -> Unit,
    val onSetTableRowPage: (Int) -> Unit,
    val onToggleTablePinFirstColumn: () -> Unit,
    val onSetTableViewerPageBounds: (Int, Int) -> Unit,
    val onOpenImageViewer: (Int) -> Unit,
    val onDismissImageViewer: () -> Unit,
    val onSetImageColPage: (Int) -> Unit,
    val onSetImageRowPage: (Int) -> Unit,
    val onSetImageViewerPageBounds: (Int, Int) -> Unit,
    val onOpenImageAlt: ((ImageAltText) -> Unit)?,
    val onDismissImageAlt: (() -> Unit)?,
    val onBookWordLongPressed: (PageWordHit) -> Unit,
    val onExplainWordOnline: () -> Unit,
    val onDismissWordLookup: () -> Unit,
    val onJumpToRemoteProgress: () -> Unit,
    val onDismissRemoteProgressSyncSheet: () -> Unit,
    val onReturnFromFootnoteJump: () -> Unit,
    val onDismissFootnoteReturnAnchor: () -> Unit,
    val onJumpToBacklink: (Int, Int) -> Unit,
    val onSaveLinkToLater: (String) -> Unit,
    val onRequestConfirmAction: (ConfirmAction?) -> Unit,
    val onConfirmPendingAction: () -> Unit,
    val onCancelConfirmAction: () -> Unit,
    val onSaveFeedToLater: () -> Unit,
    val onMarkFeedUnseen: () -> Unit,
    val onToggleFavorite: () -> Unit,
    val onSetBookStatus: (BookStatus) -> Unit,
    val onRetryLoad: () -> Unit,
    val onCycleFooterMetricMode: () -> Unit,
    val onToggleCompactBookFooterShowClock: () -> Unit,
    val onFetchFullArticle: () -> Unit,
    val onSetFeedAutoFullText: (Boolean) -> Unit,
    val onDismissToast: () -> Unit,
    val onTopBarVisibleChanged: (Boolean) -> Unit,
)

@Composable
@NonRestartableComposable
fun ReaderScreen(
    doc: ReaderDocumentEntity?,
    parsedDocument: ParsedDocument?,
    paginatedDocument: PaginatedDocument?,
    currentPage: Int,
    formatting: ReaderFormatting,
    footerMetricMode: ReaderFooterMetricMode,
    compactBookFooterShowClock: Boolean = false,
    readingCharsPerMinute: Float = ReadingPaceTracker.DEFAULT_CHARS_PER_MINUTE,
    nightModeSetting: NightModeSetting,
    nonEInkMode: Boolean = false,
    paginationEnabled: Boolean = false,
    isScreenInteractive: Boolean = true,
    isDownloading: Boolean,
    isLoading: Boolean,
    loadError: String?,
    showOverlay: Boolean,
    showFormattingSheet: Boolean,
    confirmAction: ConfirmAction,
    selectedLinkUrl: String? = null,
    shareSheetState: ReaderShareSheetState? = null,
    pendingExternalShare: PendingExternalShareEvent? = null,
    activeFootnote: FootnoteDefinition? = null,
    activeFootnotePage: Int = 0,
    activeTableBlockIndex: Int? = null,
    activeTableTitle: String? = null,
    activeTableColPage: Int = 0,
    activeTableRowPage: Int = 0,
    activeTablePinFirstColumn: Boolean = true,
    activeImageBlockIndex: Int? = null,
    activeImageTitle: String? = null,
    activeImageColPage: Int = 0,
    activeImageRowPage: Int = 0,
    activeImageAlt: ImageAltText? = null,
    wordLookupSheet: WordLookupSheetState? = null,
    remoteProgressSyncSheet: RemoteProgressSyncSheetState? = null,
    footnoteReturnAnchor: ReaderReturnAnchor? = null,
    readerJumpSeq: Long = 0L,
    cutoutInsets: DisplayCutoutInsets = DisplayCutoutInsets.ZERO,
    supportsDualPane: Boolean = false,
    isDualPane: Boolean = false,
    canSharePublicLink: Boolean = false,
    onViewportMeasured: (
        widthPx: Int,
        heightPx: Int,
        density: Float,
        scaledDensity: Float,
        footerReservePx: Int,
        cutoutInsets: DisplayCutoutInsets,
    ) -> Unit,
    onPrevPage: () -> Unit,
    onNextPage: () -> Unit,
    onPrevChapter: () -> Unit = onPrevPage,
    onNextChapter: () -> Unit = onNextPage,
    onGoToPage: (Int) -> Unit = {},
    onScrollPageChanged: (Int) -> Unit = {},
    onToggleOverlay: () -> Unit,
    onSetOverlayVisible: (Boolean) -> Unit = {},
    onBack: () -> Unit,
    onOpenToc: () -> Unit,
    onOpenXRay: () -> Unit = {},
    onToggleFormattingSheet: () -> Unit,
    onOpenLinkActionSheet: (String) -> Unit = {},
    onDismissLinkActionSheet: () -> Unit = {},
    onOpenShareSheet: () -> Unit = {},
    onDismissShareSheet: () -> Unit = {},
    onShareActiveOriginalLink: () -> Unit = {},
    onShareActivePublicLink: () -> Unit = {},
    onRevokeActivePublicLink: () -> Unit = {},
    onPublicShareLinkCopied: () -> Unit = {},
    onConsumePendingExternalShare: (Long, Boolean) -> Unit = { _, _ -> },
    onOpenFootnote: (String) -> Unit = {},
    onDismissFootnote: () -> Unit = {},
    onSetFootnotePage: (Int) -> Unit = {},
    onSetFootnoteTotalPages: (Int) -> Unit = {},
    onJumpToActiveFootnote: () -> Unit = {},
    onOpenTableViewer: (Int) -> Unit = {},
    onDismissTableViewer: () -> Unit = {},
    onSetTableColPage: (Int) -> Unit = {},
    onSetTableRowPage: (Int) -> Unit = {},
    onToggleTablePinFirstColumn: () -> Unit = {},
    onSetTableViewerPageBounds: (Int, Int) -> Unit = { _, _ -> },
    onOpenImageViewer: (Int) -> Unit = {},
    onDismissImageViewer: () -> Unit = {},
    onSetImageColPage: (Int) -> Unit = {},
    onSetImageRowPage: (Int) -> Unit = {},
    onSetImageViewerPageBounds: (Int, Int) -> Unit = { _, _ -> },
    onOpenImageAlt: ((ImageAltText) -> Unit)? = null,
    onDismissImageAlt: (() -> Unit)? = null,
    onBookWordLongPressed: (PageWordHit) -> Unit = {},
    onExplainWordOnline: () -> Unit = {},
    onDismissWordLookup: () -> Unit = {},
    onJumpToRemoteProgress: () -> Unit = {},
    onDismissRemoteProgressSyncSheet: () -> Unit = {},
    onReturnFromFootnoteJump: () -> Unit = {},
    onDismissFootnoteReturnAnchor: () -> Unit = {},
    onJumpToBacklink: (Int, Int) -> Unit = { _, _ -> },
    onSaveLinkToLater: (String) -> Unit = {},
    onRequestConfirmAction: (ConfirmAction?) -> Unit,
    onConfirmPendingAction: () -> Unit,
    onCancelConfirmAction: () -> Unit,
    onSaveFeedToLater: () -> Unit = {},
    onMarkFeedUnseen: () -> Unit = {},
    onToggleFavorite: () -> Unit = {},
    onSetBookStatus: (BookStatus) -> Unit = {},
    onRetryLoad: () -> Unit,
    readingFontSelection: EInkFontSelection = EInkFontSelection(
        fontId = formatting.fontId,
        weight = formatting.fontWeight,
        widthPercent = formatting.fontWidthPercent,
    ),
    userFonts: List<EInkFontFamily> = emptyList(),
    readingTabDisplayName: String = "Feed",
    onSetReadingFontSelection: (EInkFontSelection) -> Unit = {},
    onSetFontSizeSp: (Int) -> Unit,
    onSetLineHeightMultiplier: (Float) -> Unit,
    onSetHorizontalMarginDp: (Int) -> Unit,
    onSetVerticalMarginDp: (Int) -> Unit,
    onSetJustified: (Boolean) -> Unit,
    onSetDualPane: (Boolean) -> Unit = {},
    onSetNightModeSetting: (NightModeSetting) -> Unit,
    onSetPaginationEnabled: (Boolean) -> Unit = {},
    muditaDisplayMode: MuditaDisplayMode? = null,
    onSetMuditaDisplayMode: ((MuditaDisplayMode) -> Unit)? = null,
    hasBookStyleOverride: Boolean = false,
    onSetPublisherStyles: (PublisherStyleOptions) -> Unit = {},
    onResetPublisherStyles: () -> Unit = {},
    onCycleFooterMetricMode: () -> Unit,
    onToggleCompactBookFooterShowClock: () -> Unit = {},
    peekInlineImageBitmap: (String) -> Bitmap?,
    loadInlineImageBitmap: suspend (String) -> Bitmap?,
    peekInlineImageRegionBitmap: (String, Int, Int, Int, Int, Int, Int, Int, Int) -> Bitmap? = { _, _, _, _, _, _, _, _, _ -> null },
    loadInlineImageRegionBitmap: suspend (String, Int, Int, Int, Int, Int, Int, Int, Int) -> Bitmap? = { _, _, _, _, _, _, _, _, _ -> null },
    peekViewerImageBitmap: (String) -> Bitmap? = peekInlineImageBitmap,
    loadViewerImageBitmap: suspend (String) -> Bitmap? = loadInlineImageBitmap,
    loadViewerHighResImage: suspend (DocBlock.ImageBlock) -> ViewerHighResImage? = { null },
    loadAnimatedMediaFile: suspend (String, String?, String?) -> File? = { _, _, _ -> null },
    imageLoadContext: ReaderImageLoadContext = ReaderImageLoadContext(),
    showFetchFullArticle: Boolean = false,
    isFetchingFullArticle: Boolean = false,
    onFetchFullArticle: () -> Unit = {},
    showFeedAutoFullText: Boolean = false,
    feedAutoFullTextEnabled: Boolean = false,
    feedAutoFullTextBusy: Boolean = false,
    feedAutoFullTextSourceName: String = "",
    onSetFeedAutoFullText: (Boolean) -> Unit = {},
    toastMessage: String? = null,
    onDismissToast: () -> Unit = {},
    onTopBarVisibleChanged: (Boolean) -> Unit = {},
    modifier: Modifier = Modifier,
    overlayTopInset: Dp = 0.dp,
    statusClockBatteryLabelOverride: String? = null,
) {
    ReaderScreenContent(
        docInputs = ReaderDocumentInputs(
            doc = doc,
            parsedDocument = parsedDocument,
            paginatedDocument = paginatedDocument,
            currentPage = currentPage,
            readerJumpSeq = readerJumpSeq,
            isDownloading = isDownloading,
            isLoading = isLoading,
            loadError = loadError,
            showFetchFullArticle = showFetchFullArticle,
            isFetchingFullArticle = isFetchingFullArticle,
            cutoutInsets = cutoutInsets,
            supportsDualPane = supportsDualPane,
            isDualPane = isDualPane,
            canSharePublicLink = canSharePublicLink,
        ),
        formattingInputs = ReaderFormattingInputs(
            formatting = formatting,
            footerMetricMode = footerMetricMode,
            compactBookFooterShowClock = compactBookFooterShowClock,
            readingCharsPerMinute = readingCharsPerMinute,
            nightModeSetting = nightModeSetting,
            nonEInkMode = nonEInkMode,
            paginationEnabled = paginationEnabled,
            isScreenInteractive = isScreenInteractive,
            readingFontSelection = readingFontSelection,
            userFonts = userFonts,
            readingTabDisplayName = readingTabDisplayName,
            muditaDisplayMode = muditaDisplayMode,
            hasBookStyleOverride = hasBookStyleOverride,
            showFeedAutoFullText = showFeedAutoFullText,
            feedAutoFullTextEnabled = feedAutoFullTextEnabled,
            feedAutoFullTextBusy = feedAutoFullTextBusy,
            feedAutoFullTextSourceName = feedAutoFullTextSourceName,
            onSetReadingFontSelection = onSetReadingFontSelection,
            onSetFontSizeSp = onSetFontSizeSp,
            onSetLineHeightMultiplier = onSetLineHeightMultiplier,
            onSetHorizontalMarginDp = onSetHorizontalMarginDp,
            onSetVerticalMarginDp = onSetVerticalMarginDp,
            onSetJustified = onSetJustified,
            onSetDualPane = onSetDualPane,
            onSetNightModeSetting = onSetNightModeSetting,
            onSetPaginationEnabled = onSetPaginationEnabled,
            onSetMuditaDisplayMode = onSetMuditaDisplayMode,
            onSetPublisherStyles = onSetPublisherStyles,
            onResetPublisherStyles = onResetPublisherStyles,
        ),
        overlayInputs = ReaderOverlayInputs(
            showOverlay = showOverlay,
            showFormattingSheet = showFormattingSheet,
            confirmAction = confirmAction,
            selectedLinkUrl = selectedLinkUrl,
            shareSheetState = shareSheetState,
            pendingExternalShare = pendingExternalShare,
            activeFootnote = activeFootnote,
            activeFootnotePage = activeFootnotePage,
            activeTableBlockIndex = activeTableBlockIndex,
            activeTableTitle = activeTableTitle,
            activeTableColPage = activeTableColPage,
            activeTableRowPage = activeTableRowPage,
            activeTablePinFirstColumn = activeTablePinFirstColumn,
            activeImageBlockIndex = activeImageBlockIndex,
            activeImageTitle = activeImageTitle,
            activeImageColPage = activeImageColPage,
            activeImageRowPage = activeImageRowPage,
            activeImageAlt = activeImageAlt,
            wordLookupSheet = wordLookupSheet,
            remoteProgressSyncSheet = remoteProgressSyncSheet,
            footnoteReturnAnchor = footnoteReturnAnchor,
        ),
        mediaInputs = ReaderMediaAndChromeInputs(
            peekInlineImageBitmap = peekInlineImageBitmap,
            loadInlineImageBitmap = loadInlineImageBitmap,
            peekInlineImageRegionBitmap = peekInlineImageRegionBitmap,
            loadInlineImageRegionBitmap = loadInlineImageRegionBitmap,
            peekViewerImageBitmap = peekViewerImageBitmap,
            loadViewerImageBitmap = loadViewerImageBitmap,
            loadViewerHighResImage = loadViewerHighResImage,
            loadAnimatedMediaFile = loadAnimatedMediaFile,
            imageLoadContext = imageLoadContext,
            toastMessage = toastMessage,
            overlayTopInset = overlayTopInset,
            statusClockBatteryLabelOverride = statusClockBatteryLabelOverride,
        ),
        callbacks = ReaderActionCallbacks(
            onViewportMeasured = onViewportMeasured,
            onPrevPage = onPrevPage,
            onNextPage = onNextPage,
            onPrevChapter = onPrevChapter,
            onNextChapter = onNextChapter,
            onGoToPage = onGoToPage,
            onScrollPageChanged = onScrollPageChanged,
            onToggleOverlay = onToggleOverlay,
            onSetOverlayVisible = onSetOverlayVisible,
            onBack = onBack,
            onOpenToc = onOpenToc,
            onOpenXRay = onOpenXRay,
            onToggleFormattingSheet = onToggleFormattingSheet,
            onOpenLinkActionSheet = onOpenLinkActionSheet,
            onDismissLinkActionSheet = onDismissLinkActionSheet,
            onOpenShareSheet = onOpenShareSheet,
            onDismissShareSheet = onDismissShareSheet,
            onShareActiveOriginalLink = onShareActiveOriginalLink,
            onShareActivePublicLink = onShareActivePublicLink,
            onRevokeActivePublicLink = onRevokeActivePublicLink,
            onPublicShareLinkCopied = onPublicShareLinkCopied,
            onConsumePendingExternalShare = onConsumePendingExternalShare,
            onOpenFootnote = onOpenFootnote,
            onDismissFootnote = onDismissFootnote,
            onSetFootnotePage = onSetFootnotePage,
            onSetFootnoteTotalPages = onSetFootnoteTotalPages,
            onJumpToActiveFootnote = onJumpToActiveFootnote,
            onOpenTableViewer = onOpenTableViewer,
            onDismissTableViewer = onDismissTableViewer,
            onSetTableColPage = onSetTableColPage,
            onSetTableRowPage = onSetTableRowPage,
            onToggleTablePinFirstColumn = onToggleTablePinFirstColumn,
            onSetTableViewerPageBounds = onSetTableViewerPageBounds,
            onOpenImageViewer = onOpenImageViewer,
            onDismissImageViewer = onDismissImageViewer,
            onSetImageColPage = onSetImageColPage,
            onSetImageRowPage = onSetImageRowPage,
            onSetImageViewerPageBounds = onSetImageViewerPageBounds,
            onOpenImageAlt = onOpenImageAlt,
            onDismissImageAlt = onDismissImageAlt,
            onBookWordLongPressed = onBookWordLongPressed,
            onExplainWordOnline = onExplainWordOnline,
            onDismissWordLookup = onDismissWordLookup,
            onJumpToRemoteProgress = onJumpToRemoteProgress,
            onDismissRemoteProgressSyncSheet = onDismissRemoteProgressSyncSheet,
            onReturnFromFootnoteJump = onReturnFromFootnoteJump,
            onDismissFootnoteReturnAnchor = onDismissFootnoteReturnAnchor,
            onJumpToBacklink = onJumpToBacklink,
            onSaveLinkToLater = onSaveLinkToLater,
            onRequestConfirmAction = onRequestConfirmAction,
            onConfirmPendingAction = onConfirmPendingAction,
            onCancelConfirmAction = onCancelConfirmAction,
            onSaveFeedToLater = onSaveFeedToLater,
            onMarkFeedUnseen = onMarkFeedUnseen,
            onToggleFavorite = onToggleFavorite,
            onSetBookStatus = onSetBookStatus,
            onRetryLoad = onRetryLoad,
            onCycleFooterMetricMode = onCycleFooterMetricMode,
            onToggleCompactBookFooterShowClock = onToggleCompactBookFooterShowClock,
            onFetchFullArticle = onFetchFullArticle,
            onSetFeedAutoFullText = onSetFeedAutoFullText,
            onDismissToast = onDismissToast,
            onTopBarVisibleChanged = onTopBarVisibleChanged,
        ),
        modifier = modifier,
    )
}

@Composable
private fun ReaderScreenContent(
    docInputs: ReaderDocumentInputs,
    formattingInputs: ReaderFormattingInputs,
    overlayInputs: ReaderOverlayInputs,
    mediaInputs: ReaderMediaAndChromeInputs,
    callbacks: ReaderActionCallbacks,
    modifier: Modifier = Modifier,
) {
    val colors = EInkTheme.colors
    val style = EInkTheme.style
    val context = LocalContext.current
    val density = LocalDensity.current
    val readingFontScale = EInkTheme.systemFontScale
    val isLifecycleResumed = rememberIsLifecycleResumed()
    val shouldPlayAnimation = formattingInputs.nonEInkMode &&
        isLifecycleResumed &&
        formattingInputs.isScreenInteractive
    val statusClockBatteryLabel = mediaInputs.statusClockBatteryLabelOverride
        ?: rememberReaderStatusClockBatteryLabel(
            isLifecycleResumed = isLifecycleResumed,
            isScreenInteractive = formattingInputs.isScreenInteractive,
            docId = docInputs.doc?.id,
            pageIndex = docInputs.currentPage,
            jumpSeq = docInputs.readerJumpSeq,
            compactBookFooterShowClock = formattingInputs.compactBookFooterShowClock,
        )
    val isPaginated = !formattingInputs.nonEInkMode || formattingInputs.paginationEnabled
    val isKompaktPreview = LocalKompaktViewportSpec.current?.isActive == true
    val effectiveCutoutInsets = if (isKompaktPreview) DisplayCutoutInsets.ZERO else docInputs.cutoutInsets
    val symHorizontalCutoutDp = with(density) {
        maxOf(effectiveCutoutInsets.leftPx, effectiveCutoutInsets.rightPx)
            .coerceAtLeast(0)
            .toDp()
    }
    val canOpenExternalUrls = remember(context, isLifecycleResumed) { canResolveHttpViewIntent(context) }
    val currentPageData = docInputs.paginatedDocument?.pages?.getOrNull(
        docInputs.currentPage.coerceIn(0, (docInputs.paginatedDocument.pageCount - 1).coerceAtLeast(0)),
    )
    val effectiveDualPane = isPaginated && (docInputs.paginatedDocument?.layoutMetrics?.dualPane ?: docInputs.isDualPane)
    val statusStripPage = resolveStatusStripPageIndex(
        currentPage = docInputs.currentPage,
        pageCount = docInputs.paginatedDocument?.pageCount ?: 0,
        dualPane = effectiveDualPane,
    )

    val pickerState = rememberEInkPickerState()
    var localActiveImageAlt by remember(docInputs.doc?.id) { mutableStateOf<ImageAltText?>(null) }
    val effectiveActiveImageAlt = if (callbacks.onOpenImageAlt != null) overlayInputs.activeImageAlt else localActiveImageAlt
    val latestActiveImageAlt by rememberUpdatedState(effectiveActiveImageAlt)
    val latestOnOpenImageAlt by rememberUpdatedState(callbacks.onOpenImageAlt)
    val latestOnDismissImageAlt by rememberUpdatedState(callbacks.onDismissImageAlt)
    val openImageAltHandler: (ImageAltText) -> Unit = { alt ->
        val callback = latestOnOpenImageAlt
        if (callback != null) {
            callback(alt)
        } else {
            localActiveImageAlt = alt
        }
    }
    val dismissImageAltHandler: () -> Unit = {
        val callback = latestOnDismissImageAlt
        if (callback != null) {
            callback()
        } else {
            localActiveImageAlt = null
        }
    }
    LaunchedEffect(overlayInputs.showOverlay) {
        if (!overlayInputs.showOverlay) {
            pickerState.dismiss()
        }
    }
    LaunchedEffect(overlayInputs.showFormattingSheet) {
        pickerState.dismiss()
    }
    LaunchedEffect(overlayInputs.selectedLinkUrl) {
        pickerState.dismiss()
    }
    LaunchedEffect(overlayInputs.shareSheetState) {
        if (overlayInputs.shareSheetState != null) {
            pickerState.dismiss()
        }
    }
    LaunchedEffect(overlayInputs.activeFootnote?.id) {
        pickerState.dismiss()
    }
    LaunchedEffect(overlayInputs.activeTableBlockIndex) {
        pickerState.dismiss()
    }
    LaunchedEffect(overlayInputs.activeImageBlockIndex) {
        pickerState.dismiss()
    }
    LaunchedEffect(overlayInputs.wordLookupSheet) {
        if (overlayInputs.wordLookupSheet != null) {
            pickerState.dismiss()
        }
    }
    LaunchedEffect(overlayInputs.remoteProgressSyncSheet) {
        if (overlayInputs.remoteProgressSyncSheet != null) {
            pickerState.dismiss()
        }
    }
    LaunchedEffect(effectiveActiveImageAlt) {
        if (effectiveActiveImageAlt != null) {
            pickerState.dismiss()
        }
    }
    LaunchedEffect(
        docInputs.currentPage,
        docInputs.readerJumpSeq,
        overlayInputs.showOverlay,
        overlayInputs.showFormattingSheet,
        overlayInputs.selectedLinkUrl,
        overlayInputs.shareSheetState != null,
        overlayInputs.activeFootnote?.id,
        overlayInputs.activeTableBlockIndex,
        overlayInputs.activeImageBlockIndex,
    ) {
        if (latestOnOpenImageAlt == null) {
            localActiveImageAlt = null
        }
    }

    val activeContinuousPaginated = if (
        !docInputs.isDownloading &&
        docInputs.loadError == null &&
        !docInputs.isLoading &&
        docInputs.paginatedDocument != null &&
        currentPageData != null &&
        !isPaginated
    ) {
        docInputs.paginatedDocument
    } else {
        null
    }
    val bodyTextSizePx = (formattingInputs.formatting.fontSizeSp * readingFontScale * density.density)
        .coerceAtLeast(10f)
    val paragraphGapPx = (bodyTextSizePx * PARAGRAPH_GAP_EM).roundToInt().coerceAtLeast(8)
    val userVerticalMarginPx = with(density) { formattingInputs.formatting.verticalMarginDp.dp.roundToPx() }
        .coerceAtLeast(0)
    val page0FirstSliceYPx = remember(activeContinuousPaginated) {
        activeContinuousPaginated?.pages?.firstOrNull()?.items?.minOfOrNull { it.yPx }
    }
    val continuousPageMetrics = remember(
        activeContinuousPaginated,
        paragraphGapPx,
        userVerticalMarginPx,
    ) {
        if (activeContinuousPaginated == null) {
            emptyList()
        } else {
            val page0CutoutTrimPx = computeContinuousScrollPage0CutoutTrimPx(
                outerVerticalMarginPx = activeContinuousPaginated.layoutMetrics.outerVerticalMarginPx,
                userVerticalMarginPx = userVerticalMarginPx,
                firstSliceYPx = page0FirstSliceYPx,
            )
            computeContinuousScrollPageMetrics(
                pages = activeContinuousPaginated.pages,
                outerVerticalMarginPx = activeContinuousPaginated.layoutMetrics.outerVerticalMarginPx,
                paragraphGapPx = paragraphGapPx,
                effectiveScrollTopCutoutPx = page0CutoutTrimPx,
            )
        }
    }
    val showIncompletePrevChapterButton = activeContinuousPaginated != null &&
        !activeContinuousPaginated.isComplete &&
        (activeContinuousPaginated.pages.firstOrNull()?.startCharOffset ?: 0) > 0
    val showIncompleteNextChapterButton = activeContinuousPaginated != null &&
        !activeContinuousPaginated.isComplete &&
        activeContinuousPaginated.pages.lastOrNull()?.isFinalPage == false
    val continuousPageIndexOffset = if (showIncompletePrevChapterButton) 1 else 0
    val continuousPageItemHeightsPx = remember(continuousPageMetrics) {
        IntArray(continuousPageMetrics.size) { index ->
            continuousPageMetrics[index].totalItemHeightPx
        }
    }
    val continuousListState: LazyListState? = if (activeContinuousPaginated != null) {
        val initialContinuousPageIndex = docInputs.currentPage.coerceIn(
            0,
            (activeContinuousPaginated.pageCount - 1).coerceAtLeast(0),
        )
        val initialContinuousItemIndex = if (initialContinuousPageIndex == 0) {
            0
        } else {
            initialContinuousPageIndex + continuousPageIndexOffset
        }
        key(activeContinuousPaginated.docId, activeContinuousPaginated.contentStamp, isPaginated) {
            rememberLazyListState(initialFirstVisibleItemIndex = initialContinuousItemIndex)
        }
    } else {
        null
    }
    val fallbackProgressFraction = resolveReaderBottomProgressFraction(
        doc = docInputs.doc,
        paginatedDocument = docInputs.paginatedDocument,
        statusStripPage = statusStripPage,
        dualPane = effectiveDualPane,
    )
    val latestFallbackProgressFraction by rememberUpdatedState(fallbackProgressFraction)
    val continuousProgressProvider: (() -> Float)? = remember(
        activeContinuousPaginated,
        continuousListState,
        continuousPageItemHeightsPx,
        continuousPageIndexOffset,
        docInputs.doc?.isBook,
    ) {
        if (activeContinuousPaginated == null ||
            continuousListState == null ||
            (docInputs.doc?.isBook == true && !activeContinuousPaginated.isComplete)
        ) {
            null
        } else {
            {
                val layoutInfo = continuousListState.layoutInfo
                val viewportHeightPx = (layoutInfo.viewportEndOffset - layoutInfo.viewportStartOffset)
                    .coerceAtLeast(0)
                if (layoutInfo.totalItemsCount <= 0 || viewportHeightPx <= 0) {
                    latestFallbackProgressFraction
                } else {
                    val rawFirstIdx = continuousListState.firstVisibleItemIndex
                    val rawFirstOffset = continuousListState.firstVisibleItemScrollOffset
                    computeContinuousScrollProgressFraction(
                        pageItemHeightsPx = continuousPageItemHeightsPx,
                        firstVisibleItemIndex = (rawFirstIdx - continuousPageIndexOffset).coerceAtLeast(0),
                        firstVisibleItemScrollOffsetPx = if (rawFirstIdx < continuousPageIndexOffset) 0 else rawFirstOffset,
                        viewportHeightPx = viewportHeightPx,
                        canScrollForward = continuousListState.canScrollForward,
                        canScrollBackward = continuousListState.canScrollBackward,
                        beforeContentPaddingPx = layoutInfo.beforeContentPadding,
                    )
                }
            }
        }
    }

    val isContinuousReader = !isPaginated && docInputs.loadError == null
    val isContinuousContentLoaded = activeContinuousPaginated != null
    val enableScrollOverlayChrome = !isPaginated && activeContinuousPaginated != null
    val continuousCanScroll = remember(continuousListState) {
        derivedStateOf {
            continuousListState != null &&
                (continuousListState.canScrollForward || continuousListState.canScrollBackward)
        }
    }.value
    val page0TopMarginPx = ((page0FirstSliceYPx ?: userVerticalMarginPx) -
        (continuousPageMetrics.firstOrNull()?.trimTopPx ?: 0)).coerceAtLeast(0)
    val latestCurrentPageForTopHeader by rememberUpdatedState(docInputs.currentPage)
    val isTopHeaderDocked = remember(
        isContinuousReader,
        continuousListState,
    ) {
        derivedStateOf {
            val layoutInfo = continuousListState?.layoutInfo
            val firstVisible = layoutInfo?.visibleItemsInfo?.firstOrNull()
            isContinuousReaderTopHeaderDocked(
                enableScrollOverlayChrome = isContinuousReader,
                firstVisibleItemIndex = firstVisible?.index,
                firstVisibleItemOffsetPx = firstVisible?.offset ?: 0,
                beforeContentPaddingPx = layoutInfo?.beforeContentPadding ?: 0,
                fallbackCurrentPage = latestCurrentPageForTopHeader,
            )
        }
    }.value
    val lockOverlayExpanded = overlayInputs.showFormattingSheet ||
        overlayInputs.confirmAction != ConfirmAction.NONE ||
        pickerState.activePicker != null
    val forceElevatedTopBarSurface = lockOverlayExpanded
    val showTopBarDivider = remember(
        isContinuousReader,
        isContinuousContentLoaded,
        continuousListState,
        page0TopMarginPx,
        forceElevatedTopBarSurface,
    ) {
        derivedStateOf {
            shouldShowContinuousTopBarDivider(
                enableScrollOverlayChrome = isContinuousReader,
                firstVisibleItemIndex = continuousListState?.firstVisibleItemIndex ?: 0,
                firstVisibleItemScrollOffsetPx = continuousListState?.firstVisibleItemScrollOffset ?: 0,
                page0TopMarginPx = page0TopMarginPx,
                isContentLoaded = isContinuousContentLoaded,
                forceElevatedSurface = forceElevatedTopBarSurface,
            )
        }
    }.value
    val showTopBar = shouldShowReaderTopBar(
        showOverlay = overlayInputs.showOverlay,
        isTopHeaderDocked = isTopHeaderDocked,
        lockOverlayExpanded = lockOverlayExpanded,
    )
    val latestOnSetOverlayVisible by rememberUpdatedState(callbacks.onSetOverlayVisible)
    val latestOnTopBarVisibleChanged by rememberUpdatedState(callbacks.onTopBarVisibleChanged)
    val latestIsTopHeaderDockedForCollapse by rememberUpdatedState(isTopHeaderDocked)
    val latestShowOverlayForCollapse by rememberUpdatedState(overlayInputs.showOverlay)
    val latestLockOverlayExpandedForCollapse by rememberUpdatedState(lockOverlayExpanded)
    val barCollapseState = rememberEInkScrollBarCollapseState(
        enabled = true,
        lockExpanded = lockOverlayExpanded,
        canScroll = if (enableScrollOverlayChrome) continuousCanScroll else false,
        isNearTop = { false },
        resetKey = listOf(docInputs.doc?.id, isPaginated),
        initialCollapsed = !overlayInputs.showOverlay,
        expandWhenCannotScroll = false,
        allowBoundaryOverscroll = enableScrollOverlayChrome && !isTopHeaderDocked,
        onScrollCollapseTargetChanged = { collapsed ->
            if (shouldPropagateReaderScrollOverlayChange(
                    collapsed = collapsed,
                    isTopHeaderDocked = latestIsTopHeaderDockedForCollapse,
                    showOverlay = latestShowOverlayForCollapse,
                    lockOverlayExpanded = latestLockOverlayExpandedForCollapse,
                )
            ) {
                latestOnSetOverlayVisible(!collapsed)
            }
        },
    )
    val topBarCollapseState = rememberEInkScrollBarCollapseState(
        enabled = true,
        lockExpanded = false,
        canScroll = false,
        isNearTop = { false },
        resetKey = listOf(docInputs.doc?.id, isPaginated),
        initialCollapsed = !showTopBar,
        expandWhenCannotScroll = false,
        allowBoundaryOverscroll = false,
    )
    LaunchedEffect(showTopBar) {
        if (!showTopBar) {
            pickerState.dismiss()
        }
    }
    LaunchedEffect(isTopHeaderDocked, lockOverlayExpanded, overlayInputs.showOverlay) {
        if (isTopHeaderDocked && overlayInputs.showOverlay && !lockOverlayExpanded) {
            latestOnSetOverlayVisible(false)
        }
    }
    LaunchedEffect(overlayInputs.showOverlay, style.isTonal) {
        if (overlayInputs.showOverlay) {
            if (style.isTonal) barCollapseState.expand() else barCollapseState.snapExpanded()
        } else {
            if (style.isTonal) barCollapseState.collapse() else barCollapseState.snapCollapsed()
        }
    }
    LaunchedEffect(showTopBar, style.isTonal) {
        if (showTopBar) {
            if (style.isTonal) topBarCollapseState.expand() else topBarCollapseState.snapExpanded()
        } else {
            if (style.isTonal) topBarCollapseState.collapse() else topBarCollapseState.snapCollapsed()
        }
    }
    LaunchedEffect(showTopBar) {
        latestOnTopBarVisibleChanged(showTopBar)
    }
    DisposableEffect(Unit) {
        onDispose {
            latestOnTopBarVisibleChanged(false)
        }
    }

    EInkPickerHost(
        pickerState = pickerState,
        modifier = modifier,
    ) {
        var isFormattingSheetMounted by remember { mutableStateOf(overlayInputs.showFormattingSheet) }
        var isFootnoteSheetMounted by remember { mutableStateOf(overlayInputs.activeFootnote != null) }
        var isTableModalMounted by remember { mutableStateOf(overlayInputs.activeTableBlockIndex != null) }
        var isImageModalMounted by remember { mutableStateOf(overlayInputs.activeImageBlockIndex != null) }
        var isWordLookupSheetMounted by remember { mutableStateOf(overlayInputs.wordLookupSheet != null) }
        var isShareSheetMounted by remember { mutableStateOf(overlayInputs.shareSheetState != null) }
        var isRemoteProgressSyncSheetMounted by remember { mutableStateOf(overlayInputs.remoteProgressSyncSheet != null) }
        var canSwipeDismissFormatting by remember { mutableStateOf(true) }
        if (overlayInputs.showFormattingSheet) isFormattingSheetMounted = true
        if (overlayInputs.activeFootnote != null) isFootnoteSheetMounted = true
        if (overlayInputs.activeTableBlockIndex != null) isTableModalMounted = true
        if (overlayInputs.activeImageBlockIndex != null) isImageModalMounted = true
        if (overlayInputs.wordLookupSheet != null) isWordLookupSheetMounted = true
        if (overlayInputs.shareSheetState != null) isShareSheetMounted = true
        if (overlayInputs.remoteProgressSyncSheet != null) isRemoteProgressSyncSheetMounted = true

        Box(
            modifier = Modifier
                .fillMaxSize()
                .background(colors.background),
        ) {
            @OptIn(ExperimentalComposeUiApi::class)
            EInkCollapsibleChromeLayout(
                overlayBars = true,
                collapseFraction = {
                    if (style.isTonal) topBarCollapseState.collapseFraction else if (showTopBar) 0f else 1f
                },
                modifier = Modifier
                    .fillMaxSize()
                    .background(colors.background)
                    .then(
                        if (overlayInputs.activeTableBlockIndex != null || overlayInputs.activeImageBlockIndex != null) {
                            Modifier.semantics { invisibleToUser() }
                        } else {
                            Modifier
                        },
                    )
                    .then(
                        if (enableScrollOverlayChrome) {
                            Modifier.nestedScroll(barCollapseState.nestedScrollConnection)
                        } else {
                            Modifier
                        },
                    ),
                topBar = {
                    val shareableArticleUrl = remember(docInputs.doc?.isBook, docInputs.doc?.sourceUrl) {
                        resolveShareableArticleUrl(doc = docInputs.doc)
                    }
                    val shareAction: (() -> Unit)? = when {
                        docInputs.canSharePublicLink -> callbacks.onOpenShareSheet
                        shareableArticleUrl != null -> {
                            {
                                tryShareArticleUrl(
                                    context = context,
                                    title = docInputs.doc?.title.orEmpty(),
                                    rawUrl = shareableArticleUrl,
                                )
                            }
                        }
                        else -> null
                    }
                    val effectiveOverlayTopInset = if (isKompaktPreview) 0.dp else mediaInputs.overlayTopInset
                    val topBarBg = if (showTopBarDivider) colors.surface else colors.background
                    val shadowTint = colors.shadowTint()
                    val topBarShadow = if (showTopBarDivider && style.barShadowElevation > 0.dp) {
                        Modifier.shadow(
                            elevation = style.barShadowElevation,
                            shape = RectangleShape,
                            clip = false,
                            ambientColor = shadowTint,
                            spotColor = shadowTint,
                        )
                    } else {
                        Modifier
                    }
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .then(topBarShadow)
                            .background(topBarBg),
                    ) {
                        if (effectiveOverlayTopInset > 0.dp) {
                            Spacer(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .height(effectiveOverlayTopInset),
                            )
                        }
                        ReaderTopOverlayBar(
                            doc = docInputs.doc,
                            hasToc = docInputs.doc?.isBook == true && !docInputs.parsedDocument?.toc.isNullOrEmpty(),
                            showFormattingSheet = overlayInputs.showFormattingSheet,
                            confirmAction = overlayInputs.confirmAction,
                            horizontalCutoutInset = symHorizontalCutoutDp,
                            showBottomDivider = showTopBarDivider,
                            onBack = callbacks.onBack,
                            onOpenToc = callbacks.onOpenToc,
                            onOpenXRay = callbacks.onOpenXRay,
                            onToggleFormatting = callbacks.onToggleFormattingSheet,
                            onRequestConfirm = {
                                if (!overlayInputs.showOverlay) {
                                    callbacks.onSetOverlayVisible(true)
                                }
                                callbacks.onRequestConfirmAction(null)
                            },
                            onConfirm = callbacks.onConfirmPendingAction,
                            onCancel = callbacks.onCancelConfirmAction,
                            onSaveFeedToLater = callbacks.onSaveFeedToLater,
                            onMarkFeedUnseen = callbacks.onMarkFeedUnseen,
                            onToggleFavorite = callbacks.onToggleFavorite,
                            onOpenBookStatusPicker = {
                                if (!overlayInputs.showOverlay) {
                                    callbacks.onSetOverlayVisible(true)
                                }
                            },
                            onSetBookStatus = callbacks.onSetBookStatus,
                            onShare = shareAction,
                        )
                    }
                },
            ) { chromePadding, _ ->
                Box(modifier = Modifier.fillMaxSize()) {
                    Column(
                        modifier = Modifier
                            .fillMaxSize()
                            .background(colors.background),
                    ) {
            BoxWithConstraints(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth()
                    .background(colors.background),
            ) {
                val showFinalFetchFullArticle = docInputs.showFetchFullArticle &&
                    docInputs.doc != null &&
                    !docInputs.doc.isBook
                val linkHorizontalSlopPx = with(density) { 8.dp.toPx() }
                val linkVerticalSlopPx = with(density) { 4.dp.toPx() }
                val footnoteHorizontalSlopPx = with(density) { 14.dp.toPx() }
                val footnoteVerticalSlopPx = with(density) { 8.dp.toPx() }
                val viewportWidthPx = constraints.maxWidth
                val viewportHeightPx = constraints.maxHeight
                val footerReservePx = with(density) {
                    resolveFinalPageFooterReserveDp(showFinalFetchFullArticle).dp.roundToPx()
                }

                LaunchedEffect(
                    docInputs.parsedDocument,
                    viewportWidthPx,
                    viewportHeightPx,
                    formattingInputs.formatting,
                    effectiveCutoutInsets,
                    isPaginated,
                    docInputs.isDualPane,
                    density.density,
                    readingFontScale,
                    footerReservePx,
                ) {
                    if (docInputs.parsedDocument != null && viewportWidthPx > 0 && viewportHeightPx > 0) {
                        callbacks.onViewportMeasured(
                            viewportWidthPx,
                            viewportHeightPx,
                            density.density,
                            readingFontScale * density.density,
                            footerReservePx,
                            effectiveCutoutInsets,
                        )
                    }
                }

                when {
                    docInputs.isDownloading -> {
                        ReaderStatusBox(
                            title = docInputs.doc?.title.orEmpty(),
                            message = "Downloading…",
                        )
                    }

                    docInputs.loadError != null -> {
                        ReaderErrorBox(
                            message = docInputs.loadError,
                            onRetry = callbacks.onRetryLoad,
                            onBack = callbacks.onBack,
                        )
                    }

                    docInputs.isLoading || docInputs.paginatedDocument == null || currentPageData == null -> {
                        ReaderStatusBox(
                            title = docInputs.doc?.title.orEmpty(),
                            message = "Formatting pages…",
                        )
                    }

                    isPaginated -> {
                        ReaderPaginatedViewport(
                            context = context,
                            density = density,
                            parsedDocument = docInputs.parsedDocument,
                            paginatedDocument = docInputs.paginatedDocument,
                            currentPage = docInputs.currentPage,
                            readerJumpSeq = docInputs.readerJumpSeq,
                            doc = docInputs.doc,
                            formatting = formattingInputs.formatting,
                            nonEInkMode = formattingInputs.nonEInkMode,
                            shouldPlayAnimation = shouldPlayAnimation,
                            canOpenExternalUrls = canOpenExternalUrls,
                            showOverlay = overlayInputs.showOverlay,
                            showFormattingSheet = overlayInputs.showFormattingSheet,
                            selectedLinkUrl = overlayInputs.selectedLinkUrl,
                            activeFootnote = overlayInputs.activeFootnote,
                            activeTableBlockIndex = overlayInputs.activeTableBlockIndex,
                            activeImageBlockIndex = overlayInputs.activeImageBlockIndex,
                            effectiveActiveImageAlt = effectiveActiveImageAlt,
                            wordLookupSheet = overlayInputs.wordLookupSheet,
                            hasRemoteProgressSyncSheet = overlayInputs.remoteProgressSyncSheet != null,
                            linkHorizontalSlopPx = linkHorizontalSlopPx,
                            linkVerticalSlopPx = linkVerticalSlopPx,
                            footnoteHorizontalSlopPx = footnoteHorizontalSlopPx,
                            footnoteVerticalSlopPx = footnoteVerticalSlopPx,
                            showFinalFetchFullArticle = showFinalFetchFullArticle,
                            isFetchingFullArticle = docInputs.isFetchingFullArticle,
                            symHorizontalCutoutDp = symHorizontalCutoutDp,
                            onGoToPage = callbacks.onGoToPage,
                            onPrevPage = callbacks.onPrevPage,
                            onNextPage = callbacks.onNextPage,
                            onToggleOverlay = callbacks.onToggleOverlay,
                            onOpenLinkActionSheet = callbacks.onOpenLinkActionSheet,
                            onDismissLinkActionSheet = callbacks.onDismissLinkActionSheet,
                            onOpenFootnote = callbacks.onOpenFootnote,
                            onDismissFootnote = callbacks.onDismissFootnote,
                            onJumpToBacklink = callbacks.onJumpToBacklink,
                            onOpenTableViewer = callbacks.onOpenTableViewer,
                            onDismissTableViewer = callbacks.onDismissTableViewer,
                            onOpenImageViewer = callbacks.onOpenImageViewer,
                            onDismissImageViewer = callbacks.onDismissImageViewer,
                            onOpenImageAlt = openImageAltHandler,
                            onDismissImageAlt = dismissImageAltHandler,
                            onBookWordLongPressed = callbacks.onBookWordLongPressed,
                            onDismissWordLookup = callbacks.onDismissWordLookup,
                            peekInlineImageBitmap = mediaInputs.peekInlineImageBitmap,
                            loadInlineImageBitmap = mediaInputs.loadInlineImageBitmap,
                            peekInlineImageRegionBitmap = mediaInputs.peekInlineImageRegionBitmap,
                            loadInlineImageRegionBitmap = mediaInputs.loadInlineImageRegionBitmap,
                            loadAnimatedMediaFile = mediaInputs.loadAnimatedMediaFile,
                            imageLoadContext = mediaInputs.imageLoadContext,
                            onConfirmPendingAction = callbacks.onConfirmPendingAction,
                            onMarkFeedUnseen = callbacks.onMarkFeedUnseen,
                            onToggleFavorite = callbacks.onToggleFavorite,
                            onFetchFullArticle = callbacks.onFetchFullArticle,
                        )
                    }

                    else -> {
                        ReaderContinuousViewport(
                            context = context,
                            density = density,
                            activePaginated = checkNotNull(activeContinuousPaginated),
                            listState = checkNotNull(continuousListState),
                            continuousPageMetrics = continuousPageMetrics,
                            continuousPageIndexOffset = continuousPageIndexOffset,
                            isPaginated = isPaginated,
                            currentPage = docInputs.currentPage,
                            readerJumpSeq = docInputs.readerJumpSeq,
                            doc = docInputs.doc,
                            parsedDocument = docInputs.parsedDocument,
                            formatting = formattingInputs.formatting,
                            nonEInkMode = formattingInputs.nonEInkMode,
                            shouldPlayAnimation = shouldPlayAnimation,
                            canOpenExternalUrls = canOpenExternalUrls,
                            showOverlay = overlayInputs.showOverlay,
                            showFormattingSheet = overlayInputs.showFormattingSheet,
                            selectedLinkUrl = overlayInputs.selectedLinkUrl,
                            activeFootnote = overlayInputs.activeFootnote,
                            activeTableBlockIndex = overlayInputs.activeTableBlockIndex,
                            activeImageBlockIndex = overlayInputs.activeImageBlockIndex,
                            effectiveActiveImageAlt = effectiveActiveImageAlt,
                            wordLookupSheet = overlayInputs.wordLookupSheet,
                            hasRemoteProgressSyncSheet = overlayInputs.remoteProgressSyncSheet != null,
                            isTopHeaderDocked = isTopHeaderDocked,
                            lockOverlayExpanded = lockOverlayExpanded,
                            showIncompletePrevChapterButton = showIncompletePrevChapterButton,
                            showIncompleteNextChapterButton = showIncompleteNextChapterButton,
                            showFinalFetchFullArticle = showFinalFetchFullArticle,
                            isFetchingFullArticle = docInputs.isFetchingFullArticle,
                            linkHorizontalSlopPx = linkHorizontalSlopPx,
                            linkVerticalSlopPx = linkVerticalSlopPx,
                            footnoteHorizontalSlopPx = footnoteHorizontalSlopPx,
                            footnoteVerticalSlopPx = footnoteVerticalSlopPx,
                            chromePadding = chromePadding,
                            symHorizontalCutoutDp = symHorizontalCutoutDp,
                            onScrollPageChanged = callbacks.onScrollPageChanged,
                            onToggleOverlay = callbacks.onToggleOverlay,
                            onOpenLinkActionSheet = callbacks.onOpenLinkActionSheet,
                            onOpenFootnote = callbacks.onOpenFootnote,
                            onJumpToBacklink = callbacks.onJumpToBacklink,
                            onOpenTableViewer = callbacks.onOpenTableViewer,
                            onOpenImageViewer = callbacks.onOpenImageViewer,
                            onOpenImageAlt = openImageAltHandler,
                            onDismissImageAlt = dismissImageAltHandler,
                            onBookWordLongPressed = callbacks.onBookWordLongPressed,
                            onDismissWordLookup = callbacks.onDismissWordLookup,
                            onPrevChapter = callbacks.onPrevChapter,
                            onNextChapter = callbacks.onNextChapter,
                            onConfirmPendingAction = callbacks.onConfirmPendingAction,
                            onMarkFeedUnseen = callbacks.onMarkFeedUnseen,
                            onToggleFavorite = callbacks.onToggleFavorite,
                            onFetchFullArticle = callbacks.onFetchFullArticle,
                            peekInlineImageBitmap = mediaInputs.peekInlineImageBitmap,
                            loadInlineImageBitmap = mediaInputs.loadInlineImageBitmap,
                            peekInlineImageRegionBitmap = mediaInputs.peekInlineImageRegionBitmap,
                            loadInlineImageRegionBitmap = mediaInputs.loadInlineImageRegionBitmap,
                            loadAnimatedMediaFile = mediaInputs.loadAnimatedMediaFile,
                            imageLoadContext = mediaInputs.imageLoadContext,
                        )
                    }
                }
            }

            if (continuousProgressProvider != null) {
                ReaderBottomProgressBar(progressProvider = continuousProgressProvider)
            } else {
                ReaderBottomProgressBar(progress = fallbackProgressFraction)
            }
            ReaderBottomStatusStrip(
                doc = docInputs.doc,
                paginatedDocument = docInputs.paginatedDocument,
                currentPage = statusStripPage,
                footerMetricMode = formattingInputs.footerMetricMode,
                readingCharsPerMinute = formattingInputs.readingCharsPerMinute,
                statusClockBatteryLabel = statusClockBatteryLabel,
                horizontalCutoutInset = symHorizontalCutoutDp,
                isPaginated = isPaginated,
                dualPane = effectiveDualPane,
                continuousProgressProvider = if (docInputs.doc?.isBook != true) continuousProgressProvider else null,
                compactBookFooterShowClock = formattingInputs.compactBookFooterShowClock,
                onToggleCompactBookFooterShowClock = callbacks.onToggleCompactBookFooterShowClock,
                onCycleMode = callbacks.onCycleFooterMetricMode,
            )
                    }

                    val showMiddleDismissScrim = shouldShowReaderOverlayDismissScrim(
                        showOverlay = overlayInputs.showOverlay,
                        showFormattingSheet = overlayInputs.showFormattingSheet,
                        confirmAction = overlayInputs.confirmAction,
                        isPaginated = isPaginated,
                        showTableViewer = overlayInputs.activeTableBlockIndex != null,
                        showImageViewer = overlayInputs.activeImageBlockIndex != null,
                    )
                    run {
                        val latestOverlayDismiss by rememberUpdatedState(callbacks.onToggleOverlay)
                        val latestShowFormattingSheet by rememberUpdatedState(overlayInputs.showFormattingSheet)
                        val latestOnToggleFormattingSheet by rememberUpdatedState(callbacks.onToggleFormattingSheet)
                        BoxWithConstraints(
                            modifier = Modifier
                                .fillMaxSize()
                                .padding(chromePadding),
                        ) {
                            val minExposedHeightDp = computeMinExposedReadingTextHeightDp(
                                availableMiddleHeightDp = maxHeight.value,
                                fontSizeSp = formattingInputs.formatting.fontSizeSp,
                                lineHeightMultiplier = formattingInputs.formatting.lineHeightMultiplier,
                                verticalMarginDp = formattingInputs.formatting.verticalMarginDp,
                                fontScale = readingFontScale,
                            )
                            val maxSheetHeight = (maxHeight - minExposedHeightDp.dp).coerceAtLeast(140.dp)

                            if (showMiddleDismissScrim) {
                                Box(
                                    modifier = Modifier
                                        .fillMaxSize()
                                        .pointerInput(Unit) {
                                            awaitEachGesture {
                                                val down = awaitFirstDown(requireUnconsumed = false)
                                                down.consume()
                                                val touchSlop = viewConfiguration.touchSlop
                                                var dismissed = false
                                                while (true) {
                                                    val event = awaitPointerEvent()
                                                    event.changes.forEach { it.consume() }
                                                    val change = event.changes.firstOrNull { it.id == down.id } ?: break
                                                    if (!change.pressed) {
                                                        if (!dismissed) {
                                                            latestOverlayDismiss()
                                                        }
                                                        break
                                                    }
                                                    if (!dismissed && (change.position - down.position).getDistance() > touchSlop) {
                                                        dismissed = true
                                                        latestOverlayDismiss()
                                                    }
                                                }
                                            }
                                        },
                                )
                            }

                            EInkAnimatedBottomSheet(
                                visible = overlayInputs.showFormattingSheet,
                                onDismiss = {
                                    if (latestShowFormattingSheet) {
                                        latestOnToggleFormattingSheet()
                                    }
                                },
                                scrimColor = Color.Transparent,
                                dismissOnScrimTap = false,
                                swipeDismissEnabled = canSwipeDismissFormatting,
                                canSwipeDismiss = { canSwipeDismissFormatting },
                                fullScreenOverlay = false,
                                applyWindowInsets = false,
                                onMountedChanged = { isFormattingSheetMounted = it },
                                modifier = Modifier
                                    .align(Alignment.BottomCenter)
                                    .fillMaxWidth()
                                    .heightIn(max = maxSheetHeight),
                            ) {
                                val sheetShape = if (style.isTonal) {
                                    RoundedCornerShape(topStart = 16.dp, topEnd = 16.dp)
                                } else {
                                    RectangleShape
                                }
                                val sheetBg = if (style.isTonal) colors.surfaceElevated else colors.surface
                                val sheetShadowTint = colors.shadowTint()
                                val sheetShadowModifier = if (style.overlayShadowElevation > 0.dp) {
                                    Modifier.shadow(
                                        elevation = style.overlayShadowElevation,
                                        shape = sheetShape,
                                        clip = false,
                                        ambientColor = sheetShadowTint,
                                        spotColor = sheetShadowTint,
                                    )
                                } else {
                                    Modifier
                                }
                                Column(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .heightIn(max = maxSheetHeight)
                                        .then(sheetShadowModifier)
                                        .background(sheetBg, sheetShape)
                                        .pointerInput(Unit) {
                                            detectTapGestures { /* Consume overlay taps */ }
                                        },
                                ) {
                                    FormattingSheet(
                                        formatting = formattingInputs.formatting,
                                        nightModeSetting = formattingInputs.nightModeSetting,
                                        nonEInkMode = formattingInputs.nonEInkMode,
                                        paginationEnabled = formattingInputs.paginationEnabled,
                                        supportsDualPane = docInputs.supportsDualPane,
                                        horizontalCutoutInset = symHorizontalCutoutDp,
                                        readingFontSelection = formattingInputs.readingFontSelection,
                                        userFonts = formattingInputs.userFonts,
                                        readingTabDisplayName = formattingInputs.readingTabDisplayName,
                                        onSetReadingFontSelection = formattingInputs.onSetReadingFontSelection,
                                        onSetFontSizeSp = formattingInputs.onSetFontSizeSp,
                                        onSetLineHeightMultiplier = formattingInputs.onSetLineHeightMultiplier,
                                        onSetHorizontalMarginDp = formattingInputs.onSetHorizontalMarginDp,
                                        onSetVerticalMarginDp = formattingInputs.onSetVerticalMarginDp,
                                        onSetJustified = formattingInputs.onSetJustified,
                                        onSetDualPane = formattingInputs.onSetDualPane,
                                        onSetNightModeSetting = formattingInputs.onSetNightModeSetting,
                                        onSetPaginationEnabled = formattingInputs.onSetPaginationEnabled,
                                        muditaDisplayMode = formattingInputs.muditaDisplayMode,
                                        onSetMuditaDisplayMode = formattingInputs.onSetMuditaDisplayMode,
                                        isBook = docInputs.doc?.isBook == true,
                                        hasBookStyleOverride = formattingInputs.hasBookStyleOverride,
                                        onSetPublisherStyles = formattingInputs.onSetPublisherStyles,
                                        onResetPublisherStyles = formattingInputs.onResetPublisherStyles,
                                        showFeedAutoFullText = formattingInputs.showFeedAutoFullText,
                                        feedAutoFullTextEnabled = formattingInputs.feedAutoFullTextEnabled,
                                        feedAutoFullTextBusy = formattingInputs.feedAutoFullTextBusy,
                                        feedAutoFullTextSourceName = formattingInputs.feedAutoFullTextSourceName,
                                        onSetFeedAutoFullText = callbacks.onSetFeedAutoFullText,
                                        fontPickerMaxSheetHeight = maxSheetHeight,
                                        hostedInSheet = true,
                                        onSwipeDismissAllowedChanged = { canSwipeDismissFormatting = it },
                                        modifier = Modifier.fillMaxWidth(),
                                    )
                                }
                            }
                        }
                    }
                }
            }

        val isFinalPageActionBarVisible = isPaginated && docInputs.doc != null && (
            currentPageData?.isFinalPage == true ||
                (
                    effectiveDualPane &&
                        docInputs.paginatedDocument?.pages?.getOrNull(
                            (docInputs.currentPage - (docInputs.currentPage % 2)) + 1,
                        )?.isFinalPage == true
                    )
            )

        ReaderOverlaysHost(
            context = context,
            density = density,
            parsedDocument = docInputs.parsedDocument,
            nonEInkMode = formattingInputs.nonEInkMode,
            formatting = formattingInputs.formatting,
            readingFontSelection = formattingInputs.readingFontSelection,
            userFonts = formattingInputs.userFonts,
            canOpenExternalUrls = canOpenExternalUrls,
            symHorizontalCutoutDp = symHorizontalCutoutDp,
            effectiveCutoutInsets = effectiveCutoutInsets,
            isFinalPageActionBarVisible = isFinalPageActionBarVisible,
            footnoteReturnAnchor = overlayInputs.footnoteReturnAnchor,
            activeFootnote = overlayInputs.activeFootnote,
            activeFootnotePage = overlayInputs.activeFootnotePage,
            effectiveActiveImageAlt = effectiveActiveImageAlt,
            activeTableBlockIndex = overlayInputs.activeTableBlockIndex,
            activeTableColPage = overlayInputs.activeTableColPage,
            activeTableRowPage = overlayInputs.activeTableRowPage,
            activeTablePinFirstColumn = overlayInputs.activeTablePinFirstColumn,
            activeTableTitle = overlayInputs.activeTableTitle,
            activeImageBlockIndex = overlayInputs.activeImageBlockIndex,
            activeImageColPage = overlayInputs.activeImageColPage,
            activeImageRowPage = overlayInputs.activeImageRowPage,
            activeImageTitle = overlayInputs.activeImageTitle,
            selectedLinkUrl = overlayInputs.selectedLinkUrl,
            shareSheetState = overlayInputs.shareSheetState,
            pendingExternalShare = overlayInputs.pendingExternalShare,
            wordLookupSheet = overlayInputs.wordLookupSheet,
            remoteProgressSyncSheet = overlayInputs.remoteProgressSyncSheet,
            toastMessage = mediaInputs.toastMessage,
            showFormattingSheet = overlayInputs.showFormattingSheet,
            isFormattingSheetMounted = isFormattingSheetMounted,
            isFootnoteSheetMounted = isFootnoteSheetMounted,
            isTableModalMounted = isTableModalMounted,
            isImageModalMounted = isImageModalMounted,
            isWordLookupSheetMounted = isWordLookupSheetMounted,
            isShareSheetMounted = isShareSheetMounted,
            isRemoteProgressSyncSheetMounted = isRemoteProgressSyncSheetMounted,
            onFootnoteSheetMountedChanged = { isFootnoteSheetMounted = it },
            onTableModalMountedChanged = { isTableModalMounted = it },
            onImageModalMountedChanged = { isImageModalMounted = it },
            onWordLookupSheetMountedChanged = { isWordLookupSheetMounted = it },
            onShareSheetMountedChanged = { isShareSheetMounted = it },
            onRemoteProgressSyncSheetMountedChanged = { isRemoteProgressSyncSheetMounted = it },
            onReturnFromFootnoteJump = callbacks.onReturnFromFootnoteJump,
            onDismissFootnoteReturnAnchor = callbacks.onDismissFootnoteReturnAnchor,
            onSetFootnotePage = callbacks.onSetFootnotePage,
            onSetFootnoteTotalPages = callbacks.onSetFootnoteTotalPages,
            onJumpToActiveFootnote = callbacks.onJumpToActiveFootnote,
            onOpenLinkActionSheet = callbacks.onOpenLinkActionSheet,
            onDismissLinkActionSheet = callbacks.onDismissLinkActionSheet,
            onSaveLinkToLater = callbacks.onSaveLinkToLater,
            onDismissShareSheet = callbacks.onDismissShareSheet,
            onShareActiveOriginalLink = callbacks.onShareActiveOriginalLink,
            onShareActivePublicLink = callbacks.onShareActivePublicLink,
            onRevokeActivePublicLink = callbacks.onRevokeActivePublicLink,
            onPublicShareLinkCopied = callbacks.onPublicShareLinkCopied,
            onConsumePendingExternalShare = callbacks.onConsumePendingExternalShare,
            onOpenFootnote = callbacks.onOpenFootnote,
            onDismissFootnote = callbacks.onDismissFootnote,
            onJumpToBacklink = callbacks.onJumpToBacklink,
            onSetTableColPage = callbacks.onSetTableColPage,
            onSetTableRowPage = callbacks.onSetTableRowPage,
            onToggleTablePinFirstColumn = callbacks.onToggleTablePinFirstColumn,
            onSetTableViewerPageBounds = callbacks.onSetTableViewerPageBounds,
            onDismissTableViewer = callbacks.onDismissTableViewer,
            onSetImageColPage = callbacks.onSetImageColPage,
            onSetImageRowPage = callbacks.onSetImageRowPage,
            onSetImageViewerPageBounds = callbacks.onSetImageViewerPageBounds,
            onDismissImageViewer = callbacks.onDismissImageViewer,
            peekInlineImageBitmap = mediaInputs.peekInlineImageBitmap,
            loadInlineImageBitmap = mediaInputs.loadInlineImageBitmap,
            peekInlineImageRegionBitmap = mediaInputs.peekInlineImageRegionBitmap,
            loadInlineImageRegionBitmap = mediaInputs.loadInlineImageRegionBitmap,
            peekViewerImageBitmap = mediaInputs.peekViewerImageBitmap,
            loadViewerImageBitmap = mediaInputs.loadViewerImageBitmap,
            loadViewerHighResImage = mediaInputs.loadViewerHighResImage,
            onDismissImageAlt = dismissImageAltHandler,
            onExplainWordOnline = callbacks.onExplainWordOnline,
            onDismissWordLookup = callbacks.onDismissWordLookup,
            onJumpToRemoteProgress = callbacks.onJumpToRemoteProgress,
            onDismissRemoteProgressSyncSheet = callbacks.onDismissRemoteProgressSyncSheet,
            onDismissToast = callbacks.onDismissToast,
            imageLoadContext = mediaInputs.imageLoadContext,
        )
    }
    }
}
